package com.car.talk.phone;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.NoiseSuppressor;
import android.net.wifi.WifiManager;
import android.os.Build;

import com.car.talk.link.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 手机当话筒。两种用法：
 *   按住说    松手就停；
 *   一直开着  {@link Gate} 听到有人说话才送，说完自动停，不用碰手机。
 * 声音怎么播也有两种：边说边播，车外比嘴晚一两秒；说完再播，车机整段处理过，最响，也不会有回声。
 *
 * 车外正在放歌时按「唱歌」送：话筒一直开着，车机把人声叠到歌里。
 *
 * 一直开着的有两道保险：忘了关会自己关（{@link Idle}）；手机离车外喇叭太近、放出来的又被听见送出去，
 * 绕成一圈停不下来，认出来就换成说完再播（{@link Round}）——那样车外响的时候手机不听，绕不起来；认不出来就关掉。
 */
final class Talker {
    private static final String TAG = "Talker";
    static final int RATE = 16000;
    /** 一直开着时，这么久没人说话就把车外那条通道还回去 */
    private static final int IDLE_FRAMES = 5000 / 20;
    /** 存一句，最长多久 */
    private static final int PHRASE_MAX = 60 * RATE * 2;

    interface Ear { void changed(); void toast(String text); void warn(String text); }

    private final Context app;
    private final CarLink link;
    private final Ear ear;
    private final SharedPreferences sp;

    private volatile boolean hold, always, dropped;
    /** 车机那边开着一场；第几场 */
    private volatile boolean session;
    private volatile int no;
    /** 说完再播：刚交出去的这句马上要响，先别听 */
    private volatile long soon;
    /** 这一场是车机叫停的，等这句说完再开下一场 */
    private volatile boolean refused;
    private volatile boolean speaking;
    private volatile ByteArrayOutputStream phrase;
    private Thread mic;
    private long since;
    private volatile Idle idle = new Idle();
    private final Round round = new Round();
    /** 上一次因为车外在响、不听的时候 */
    private long shut;

    Talker(Context c, CarLink link, Ear ear) {
        app = c;
        this.link = link;
        this.ear = ear;
        sp = c.getSharedPreferences("phone", Context.MODE_PRIVATE);
    }

    boolean allowed() { return app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }
    boolean always() { return always; }
    boolean recording() { return phrase != null; }
    boolean on() { return hold || always; }
    long since() { return since; }

    /** 1 麦克风开着 / 2 有人在说 / 4 车机收着 / 8 车外在响，先不听 / 16 正在存一句 */
    int bits() {
        return (on() ? 1 : 0) | (speaking ? 2 : 0) | (session ? 4 : 0) | (on() && deaf() ? 8 : 0) | (phrase != null ? 16 : 0);
    }

    // ---------------------------------------------------------------- 开和关

    /** @return 没开成的原因 */
    synchronized String hold(boolean on, boolean drop) {
        if (!on) {
            dropped = drop;
            hold = false;
            return null;
        }
        if (!link.on()) return "没连上车机";
        if (!allowed()) return "没有麦克风权限";
        if (link.own) return "车里有人在说话";
        phrase = null;
        dropped = false;
        hold = true;
        since = System.currentTimeMillis();
        go();
        return null;
    }

    synchronized String always(boolean on) {
        if (on == always) return null;
        if (on) {
            if (!link.on()) return "没连上车机";
            if (!allowed()) return "没有麦克风权限";
            phrase = null;
            idle = new Idle();
            always = true;
            since = System.currentTimeMillis();
            MicService.start(app);
            go();
        } else {
            always = false;
            MicService.stop(app);
        }
        tellAlways();
        ear.changed();
        return null;
    }

    /** 车机上也看得到手机的麦克风是不是常开着 */
    void tellAlways() {
        try { link.send(new JSONObject().put("t", "always").put("on", always)); } catch (JSONException ignore) { }
    }

    /** 车机说第 n 场结束了；-1 = 连接断了 */
    void over(int n, String why) {
        if (session && (n < 0 || n == no)) {
            Log.i(TAG, "车机那边第 " + no + " 场结束了" + (n < 0 ? "，连接断了" : why.length() == 0 ? "" : "：" + why));
            session = false;
            refused = n >= 0;
        }
        if (why.length() > 0) ear.toast(why);
        ear.changed();
    }

    // ---------------------------------------------------------------- 存一句

    synchronized String phraseStart() {
        if (!allowed()) return "没有麦克风权限";
        if (on()) return "请先停止喊话";
        phrase = new ByteArrayOutputStream(RATE * 2 * 8);
        since = System.currentTimeMillis();
        go();
        return null;
    }
    /** @return 录到的声音，16 kHz */
    synchronized byte[] phraseStop() {
        ByteArrayOutputStream p = phrase;
        phrase = null;
        return p == null ? new byte[0] : p.toByteArray();
    }

    // ---------------------------------------------------------------- 麦克风

    private synchronized void go() {
        if (mic != null) return;
        mic = new Thread(new Runnable() { @Override public void run() { loop(); } }, "mic");
        mic.setPriority(Thread.MAX_PRIORITY);
        mic.start();
        ear.changed();
    }

    private boolean deaf() { return link.deaf() || System.currentTimeMillis() < soon; }
    private boolean defer() { return sp.getBoolean("defer", false); }

    /** 正在做什么，变了就收尾、重来 */
    private String want() {
        if (phrase != null) return "phrase";
        if (hold) return link.song ? "sing" : "hold";
        if (always) return link.song ? "sing" : defer() ? "each" : "open";
        return "";
    }

    /** 说话的时候 Wi-Fi 不打盹，不然声音攒在手里一阵一阵地发 */
    private WifiManager.WifiLock awake() {
        try {
            WifiManager.WifiLock l = ((WifiManager) app.getSystemService(Context.WIFI_SERVICE)).createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "cartalk-talk");
            l.acquire();
            return l;
        } catch (RuntimeException e) { Log.w(TAG, "Wi-Fi 省电关不掉: " + e); return null; }
    }

    private void loop() {
        WifiManager.WifiLock wifi = awake();
        AudioRecord r = null;
        NoiseSuppressor ns = null;
        String kind = "";
        Gate g = null;
        byte[] b = new byte[Gate.FRAME * 2];
        int quiet = 0, zeros = 0;
        boolean told = false;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            /* 「语音识别」这一路手机不做通话压缩，声音最完整 */
            r = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(Math.max(min, RATE * 2 * 3 / 10)).build();
            if (r.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("麦克风打不开");
            if (sp.getBoolean("nr", true) && NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(r.getAudioSessionId());
                if (ns != null) ns.setEnabled(true);
            }
            r.startRecording();
            Log.i(TAG, "麦克风开了，" + want() + "，手机降噪" + (ns != null && ns.getEnabled() ? "开着" : "没开"));
            while (true) {
                String now = want();
                if (now.length() == 0 || !now.equals(kind)) {
                    end(kind, g);
                    synchronized (this) {
                        now = want();
                        if (now.length() == 0) { mic = null; return; }
                    }
                    kind = now;
                    quiet = 0;
                    refused = false;
                    round.reset();
                    round.tail(9999);
                    int sense = sp.getInt("sense", 1);
                    g = "hold".equals(kind) ? new Gate(Gate.HOLD, sense, !defer(), 800) : "sing".equals(kind) ? new Gate(Gate.SING, sense, true, 800)
                            : new Gate(Gate.AUTO, sense, "open".equals(kind), "each".equals(kind) ? 1000 : 800);
                    if ("hold".equals(kind) || "sing".equals(kind)) begin("hold".equals(kind) ? "hold" : "sing", "hold".equals(kind) && defer());
                }
                for (int n = 0; n < b.length; ) {
                    int k = r.read(b, n, b.length - n);
                    if (k <= 0) throw new IOException("麦克风被其他软件占用");
                    n += k;
                }
                Meter.push(b, b.length);
                /* 正在打电话之类的时候，系统给的是全静音 */
                boolean dead = true;
                for (int i = 0; dead && i < b.length; i += 16) dead = b[i] == 0;
                zeros = dead ? zeros + 1 : 0;
                if (zeros == 150 && !told) { told = true; ear.toast("麦克风没有声音，可能被电话或其他软件占用"); }

                if ("phrase".equals(kind)) {
                    ByteArrayOutputStream p = phrase;
                    if (p != null && p.size() < PHRASE_MAX) p.write(b, 0, b.length);
                    continue;
                }
                feed(kind, g, b);
                if ("open".equals(kind)) {
                    quiet = speaking ? 0 : quiet + 1;
                    if (session && quiet > IDLE_FRAMES) finish(false);
                }
                if (always && !hold) {
                    String why = idle.step(speaking);
                    if (why != null) { ear.toast(why); always(false); }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "麦克风: " + e);
            ear.toast(e instanceof IOException ? e.getMessage() : "麦克风打不开");
            finish(false);
            synchronized (this) {
                mic = null;
                hold = false;
                phrase = null;
            }
            always(false);
        } finally {
            speaking = false;
            if (ns != null) ns.release();
            if (r != null) { try { r.stop(); } catch (Exception ignore) { } r.release(); }
            if (wifi != null) wifi.release();
            ear.changed();
        }
    }

    private void feed(String kind, Gate g, byte[] b) {
        boolean hand = "hold".equals(kind) || "sing".equals(kind);
        /* 车外在放别的、车里的人在说：先不听。自己按住的不管 */
        if (!hand && deaf()) {
            if (speaking || session) { finish(false); speaking = false; ear.changed(); }
            g.step(b, true);
            g.mute();
            round.reset();
            shut = System.currentTimeMillis();
            return;
        }
        int s = g.step(b, !defer() && link.echo());
        if ("open".equals(kind)) {
            boolean out = s == Gate.BEGIN || s == Gate.TALK;
            if (round.step(b, g.level, g.noise(), out)) { around(); return; }
            if (round.busy(out && session)) { enough("车外已连续响 30 秒"); return; }
        }
        if (hand) {
            speaking = true;
            if (!session && !refused) begin(kind, "hold".equals(kind) && defer());      // 刚才断线又连上了
        } else if (s == Gate.BEGIN) {
            if ("each".equals(kind) && round.tail(System.currentTimeMillis() - shut)) { enough("车外反复响起"); return; }
            speaking = true;
            refused = false;
            if (!session) begin("open", "each".equals(kind));
            ear.changed();
        }
        if (session) link.voice(g.out());
        if (s == Gate.END) {
            speaking = false;
            if ("each".equals(kind)) { finish(false); soon = System.currentTimeMillis() + 1500; }
            else if (session) try { link.send(new JSONObject().put("t", "gap")); } catch (JSONException ignore) { }
            ear.changed();
        }
    }

    /** 绕起圈来了：手里这场不要了，换成说完再播。车外还剩一点没响完，这几秒也别听 */
    private void around() {
        Log.w(TAG, String.format(java.util.Locale.US, "话筒听到的就是刚才送出去的，绕起圈来了，像 %.2f", round.same));
        finish(true);
        speaking = false;
        soon = System.currentTimeMillis() + 3000;
        sp.edit().putBoolean("defer", true).apply();
        ear.warn("检测到回声，已换成「说完再播」。请让手机离车外喇叭远一点");
        ear.changed();
    }

    /** 说不准是绕圈，还是旁边一直有声音，反正不能由着车外这么响下去：关掉最保险 */
    private void enough(String why) {
        Log.w(TAG, why + "，关掉一直开着");
        finish(true);
        speaking = false;
        soon = System.currentTimeMillis() + 3000;
        ear.warn(why + "，「一直开着」已关闭。可能是手机离喇叭太近，或旁边一直有声音");
        always(false);
    }

    private void end(String kind, Gate g) {
        if (g != null && session) link.voice(g.flush());
        if (kind.length() > 0) finish(dropped);
        speaking = false;
        dropped = false;
    }

    private void begin(String kind, boolean defer) {
        try { session = link.send(new JSONObject().put("t", "talk").put("on", true).put("n", ++no).put("kind", kind).put("defer", defer)); }
        catch (JSONException ignore) { }
        Log.did("手机", "开始说，" + kind + (defer ? "，松手播出" : ""));
        Log.i(TAG, "第 " + no + " 场开始，" + kind + (defer ? "，说完再播" : "") + (session ? "" : "，没发出去"));
        ear.changed();
    }

    private void finish(boolean drop) {
        if (!session) return;
        session = false;
        Log.i(TAG, "第 " + no + " 场说完了" + (drop ? "，不播" : ""));
        Log.did("手机", "说完了" + (drop ? "，不播" : ""));
        try { link.send(new JSONObject().put("t", "talk").put("on", false).put("drop", drop)); } catch (JSONException ignore) { }
        ear.changed();
    }
}
