package com.car.talk;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;

import com.car.talk.link.AppVersion;
import com.car.talk.link.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 放歌。车里响或者车外响，二选一，不同时响：两边传过去的快慢差两秒多，一起响谁也唱不准。
 *   车里：解出来直接给车内音响（{@link Deck}）；
 *   车外：解成 8 kHz 一段一段写过去（{@link ExtStream}），喊话、唱歌的声音现写进去。
 * 去原唱、升降调、已点的歌都归这里管；话筒见 {@link Sing}，画面见 {@link Stage}。
 */
final class MusicEngine {
    private static final String TAG = "MusicEngine";
    private static final int B = MixTrack.BYTES_PER_MS;
    private static volatile MusicEngine I;

    static MusicEngine get(Context c) {
        synchronized (MusicEngine.class) {
            if (I == null) I = new MusicEngine(c.getApplicationContext());
            return I;
        }
    }
    static MusicEngine peek() { return I; }

    final MusicLib lib;
    private final Context app;
    private final SharedPreferences sp;
    private final Handler h;
    private final AudioManager am;
    private Object focusReq;
    private boolean pausedByFocus;
    /** 在车里放时，车机的麦克风一开就先停住，说完接着放 */
    private boolean hush;

    private volatile MusicLib.Track track;
    private volatile Deck deck;
    private volatile MusicOut out;
    private volatile boolean playing, loading, outOn;
    /** 这一首在车外放；usbMode 表示走 USB 外接声卡而非 QNX */
    private volatile boolean outside, usbMode;
    private volatile int pausedMs, durMs;
    private volatile String error = "", outError = "";
    /** 每次换歌、暂停、拖动加一；旧的车外任务发现号码变了就自己收尾 */
    private volatile int gen = 0;
    private final Object outLock = new Object();

    /** 只在 h 上开始和停止计时，避免上一个通道收尾时改掉新歌的时间。 */
    private final MusicLimit limit = new MusicLimit();

    private volatile int level;
    private volatile Thread probing;
    /** 第一次在车外放，先试一下喇叭，歌等着 */
    private volatile boolean testing;
    /** 低延迟以前试过几次没成 */
    private volatile int tried;

    private MusicEngine(Context c) {
        app = c;
        sp = c.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        lib = new MusicLib(c);
        load();
        HandlerThread t = new HandlerThread("music");
        t.start();
        h = new Handler(t.getLooper());
        IntentFilter f = new IntentFilter(Intent.ACTION_MEDIA_EJECT);
        f.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        f.addDataScheme("file");
        c.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) { if (i.getData() != null) gone(i.getData().getPath()); }
        }, f, null, h);
    }

    void load() {
        level = sp.getInt("music_level", WavUtil.VOLUME_DEFAULT);
        cut = sp.getBoolean("song_cut", false);
        way = sp.getInt("song_way", CUT);
    }

    // ---------------------------------------------------------------- 对外

    boolean playing() { return playing; }
    /** 正在放的有没有画面 */
    boolean film() { Deck d = deck; return d != null && d.film; }

    /** 车外这会儿归歌用：走 QNX 通道时喊话、音效要叠到歌上；走 USB 声卡时系统自动混音，无需叠轨 */
    boolean claims() { return outside && !usbMode && (playing || loading) && !TalkHost.isSandbox(); }

    /** 这首仍在用 USB。拔卡后即使已没有车外通道，跟唱也得等播放线程处理完再换路。 */
    boolean usb() { return outside && usbMode && (playing || loading); }

    int usbDeviceId() {
        Deck d = deck;
        return d == null || d.usbOut == null ? -1 : d.usbOut.getId();
    }

    void usbChanged() {
        h.post(new Runnable() { @Override public void run() { pauseIfUsbChanged(); } });
    }

    /** 解码报错、放完和拔卡回调可能前后脚到。先关跟唱麦，再停伴奏，避免人声自动转到别的喇叭。 */
    private boolean pauseIfUsbChanged() {
        if (!usb()) return false;
        android.media.AudioDeviceInfo device = UsbSpeaker.activeDevice();
        if (device != null && device.getId() == usbDeviceId()) return false;
        Sing.get(app).stopFollowing(Sing.CARD_GONE);
        pausedByFocus = hush = false;
        pausedMs = posMs();
        drop();
        playing = loading = false;
        error = "USB 声卡已变更，请确认输出设备后继续播放";
        return true;
    }

    void play(final String id) {
        h.post(new Runnable() {
            @Override public void run() {
                MusicLib.Track t = lib.find(id);
                if (t == null) { error = "歌曲不在列表里，请重新扫描"; return; }
                wait.remove(id);
                open(t, 0);
            }
        });
    }

    void toggle() {
        h.post(new Runnable() {
            @Override public void run() {
                pausedByFocus = false;
                if (playing || loading) doPause();
                else if (track != null) resume();
                else {
                    MusicLib.Track t = next(null);
                    if (t == null) t = lib.find(sp.getString("music_last", ""));
                    if (t == null && !lib.all().isEmpty()) t = lib.all().get(0);
                    if (t != null) open(t, 0);
                }
            }
        });
    }

    void pause() {
        h.post(new Runnable() { @Override public void run() { pausedByFocus = hush = false; if (playing || loading) doPause(); } });
    }

    void step(final int d) {
        h.post(new Runnable() {
            @Override public void run() {
                MusicLib.Track t = track;
                /* 放了一会儿再点上一首，先回到这首开头，和一般播放器一样 */
                if (d < 0 && t != null && posMs() > 4000) { jump(0, true); return; }
                t = d > 0 ? next(t) : lib.step(t == null ? "" : t.id, d);
                if (t != null) open(t, 0);
            }
        });
    }

    /** 从头再来 */
    void again() { h.post(new Runnable() { @Override public void run() { jump(0, true); } }); }
    void seek(final int ms) { h.post(new Runnable() { @Override public void run() { jump(ms, false); } }); }

    private void jump(int ms, boolean go) {
        if (track == null) return;
        int to = Math.max(0, Math.min(Math.max(0, durMs - 1500), ms));
        Deck d = deck;
        if (d != null && (!outside || usbMode)) { d.seek(to); pausedMs = to; if (go && !playing) resume(); }
        else if (playing || loading || go) open(track, to);
        else pausedMs = to;
    }

    /** 在车里放还是在车外放，改了以后叫：正放着的，从这里接着在那边放 */
    void moved() {
        h.post(new Runnable() {
            @Override public void run() {
                if (track == null || outside == wide()) return;
                if (playing || loading) open(track, posMs());
                else { pausedMs = posMs(); drop(); }
            }
        });
    }

    int level() { return level; }
    void setLevel(int lv) {
        level = Math.max(0, Math.min(10, lv));
        sp.edit().putInt("music_level", level).apply();
        MusicOut o = out;
        if (o != null) o.setGain(gain());
        Deck d = deck;
        if (d != null && usbMode) d.volume(usbGain());
    }
    private float usbGain() { return Math.max(0f, Math.min(1f, level / 10f)); }

    int posMs() {
        Deck d = deck;
        MusicOut o = out;
        if (d == null) return pausedMs;
        if (outside && !usbMode) return outOn && o != null ? o.heardByte() / B : pausedMs;
        return (int) (d.us() / 1000);
    }
    /** 听到第几微秒了，给画面用；-1 = 没在放 */
    long clock() {
        Deck d = deck;
        MusicOut o = out;
        if (d == null) return -1;
        return outside && !usbMode ? outOn && o != null ? o.heardByte() * 1000L / B : -1 : d.us();
    }

    JSONObject json() {
        JSONObject o = new JSONObject();
        try {
            MusicLib.Track t = track;
            Deck d = deck;
            if (t == null) t = lib.find(sp.getString("music_last", ""));
            o.put("track", t == null ? JSONObject.NULL : t.json());
            o.put("playing", playing);
            o.put("loading", loading);
            o.put("pos", posMs());
            o.put("dur", durMs > 0 ? durMs : t == null ? 0 : Math.max(0, t.durMs));
            o.put("error", error);
            o.put("out", !sp.getBoolean("music_on", false) ? "in" : TalkHost.isSandbox() ? "sandbox" : outError.length() > 0 ? "error"
                    : outOn || usbMode && playing ? "on" : loading ? "opening" : "off");
            o.put("out_error", outError);
            o.put("level", level);
            o.put("scanning", lib.scanning());
            o.put("film", d != null ? d.film : t != null && t.film);
            o.put("cut", cut).put("way", way(d)).put("voices", d == null ? 1 : d.voices).put("mono", d != null && d.mono()).put("key", key);
            o.put("lyric", words != null).put("wait", waiting()).put("testing", testing);
        } catch (Exception ignore) { }
        return o;
    }

    // ---------------------------------------------------------------- 已点

    private static final int WAIT_MOST = 100;
    private final List<String> wait = java.util.Collections.synchronizedList(new ArrayList<String>());

    /** @param op add 加到最后 / top 下一首就唱 / drop 不唱了 / clear 都不唱了 @return 没做成的原因 */
    String queue(String op, String id) {
        if ("clear".equals(op)) { wait.clear(); return null; }
        if ("drop".equals(op)) { wait.remove(id); return null; }
        if (lib.find(id) == null) return "歌曲不在列表里，请重新扫描";
        boolean top = "top".equals(op);
        if (!top && wait.contains(id)) return "已经点过了";
        wait.remove(id);
        if (wait.size() >= WAIT_MOST) return "最多点 " + WAIT_MOST + " 首";
        if (top) wait.add(0, id); else wait.add(id);
        /* 没在放歌，点了就唱 */
        h.post(new Runnable() {
            @Override public void run() {
                if (deck != null || loading || pausedMs > 0) return;
                MusicLib.Track t = next(null);
                if (t != null) open(t, 0);
            }
        });
        return null;
    }
    private JSONArray waiting() throws JSONException {
        JSONArray a = new JSONArray();
        for (String id : wait.toArray(new String[0])) { MusicLib.Track t = lib.find(id); if (t != null) a.put(new JSONObject().put("id", id).put("title", t.title).put("artist", t.artist)); }
        return a;
    }
    /** 下一首：先放点了的，没有就按列表往下 */
    private MusicLib.Track next(MusicLib.Track now) {
        while (!wait.isEmpty()) { MusicLib.Track t = lib.find(wait.remove(0)); if (t != null) return t; }
        return now == null ? null : now.id.startsWith("bgm_") ? now : lib.step(now.id, 1);
    }

    // ---------------------------------------------------------------- 原唱、伴奏、升降调

    /** 哪一种是伴奏：消掉人声、左声道、右声道、第 2 条声音、第 1 条声音 */
    static final int CUT = 0, LEFT = 1, RIGHT = 2, SECOND = 3, FIRST = 4;
    /** 现在放伴奏；上次选的哪一种；这首歌升降几个半音 */
    private volatile boolean cut;
    private volatile int way, key;
    /** 这首歌单独选过的，-1 = 没选过 */
    private volatile int own = -1;

    private int way(Deck d) {
        int w = own >= 0 ? own : way;
        if (d == null) return w;
        /* 有两条声音的，多半一条原唱一条伴奏；只有一条的，选不了第几条 */
        return d.voices > 1 ? own >= 0 || w >= SECOND ? w : SECOND : w >= SECOND ? CUT : w;
    }

    /** 原唱还是伴奏 */
    void cut(final boolean on) {
        h.post(new Runnable() { @Override public void run() { cut = on; sp.edit().putBoolean("song_cut", on).apply(); tone(); } });
    }
    void way(final int w) {
        h.post(new Runnable() {
            @Override public void run() {
                way = own = Math.max(CUT, Math.min(FIRST, w));
                cut = true;
                sp.edit().putInt("song_way", way).putBoolean("song_cut", true).apply();
                keep();
                tone();
            }
        });
    }
    void key(final int half) {
        h.post(new Runnable() { @Override public void run() { key = Math.max(-KeyShift.MOST, Math.min(KeyShift.MOST, half)); keep(); tone(); } });
    }

    private void tone() {
        Deck d = deck;
        if (d == null) return;
        int w = way(d), mode = w == CUT ? cut ? NoVoice.CUT : NoVoice.ALL : w == LEFT || w == RIGHT ? (w == LEFT) == cut ? NoVoice.LEFT : NoVoice.RIGHT : NoVoice.ALL;
        MusicOut o = out;
        /* 从头解过来要一会儿，留点时间 */
        d.tone(mode, key, w >= SECOND && (w == SECOND) == cut ? 1 : 0, !outside || usbMode ? 0 : outOn && o != null ? o.earliestByte() + 900 * B & ~1 : pausedMs * B);
    }

    /** 每首歌选过的伴奏、调，记着 */
    private void keep() {
        MusicLib.Track t = track;
        if (t == null) return;
        try {
            JSONObject all = tones();
            all.remove(t.id);
            if (own >= 0 || key != 0) all.put(t.id, new JSONArray().put(own).put(key));
            for (Iterator<String> i = all.keys(); all.length() > 300 && i.hasNext(); ) { i.next(); i.remove(); }
            sp.edit().putString("song_tone", all.toString()).apply();
        } catch (JSONException ignore) { }
    }
    private JSONObject tones() {
        try { return new JSONObject(sp.getString("song_tone", "{}")); } catch (JSONException e) { return new JSONObject(); }
    }

    /** 这首歌的歌词，没有就是空 */
    private volatile Lyrics words;
    JSONObject lyrics() throws JSONException {
        MusicLib.Track t = track;
        Lyrics l = words;
        return new JSONObject().put("ok", true).put("id", t == null ? "" : t.id).put("timed", l != null && l.timed).put("lines", l == null ? new JSONArray() : l.json());
    }

    // ---------------------------------------------------------------- 开始、停下

    /** 歌在车外放 */
    boolean wide() { return sp.getBoolean("music_on", false) && !TalkHost.isSandbox(); }

    /** 在车里放时，伴奏的音量自己调；走 USB 车外时跟车外音量档走 */
    void trim() { Deck d = deck; if (d != null) d.volume(usbMode ? usbGain() : Sing.get(app).songGain()); }

    private final Deck.Ear ear = new Deck.Ear() {
        @Override public void redo(Deck d, int at) { MusicOut o = out; if (d == deck && o != null) o.redo(at); }
        @Override public void over(final Deck d) { h.post(new Runnable() { @Override public void run() { if (d == deck && playing) songEnd(); } }); }
        @Override public void bad(final Deck d, final String why) {
            h.post(new Runnable() { @Override public void run() {
                if (d != deck || pauseIfUsbChanged()) return;
                pausedMs = posMs();
                drop();
                playing = loading = false;
                error = why;
            } });
        }
    };

    /** U 盘在拔了：盘上的文件马上关掉。系统只等几秒，谁还开着就把谁整个结束掉 */
    private void gone(String disk) {
        if (disk == null || disk.length() < 2) return;
        lib.leave(disk);
        MusicLib.Track t = track;
        if (t == null || deck == null || !MusicLib.on(disk, t.path)) return;
        Log.w(TAG, "U 盘拔出，停下");
        pausedMs = posMs();
        drop();
        playing = loading = hush = false;
        error = "U 盘已拔出";
    }

    /** 收掉正在放的 */
    private void drop() {
        stopClock();
        gen++;
        Deck d = deck;
        deck = null;
        if (d != null) d.close();
        Stage.get().song(null);
    }

    private void open(final MusicLib.Track t, int fromMs) {
        drop();
        hush = false;
        outside = wide();
        android.media.AudioDeviceInfo usbDev = outside ? UsbSpeaker.activeDevice() : null;
        usbMode = usbDev != null;
        playing = loading = false;
        error = outError = "";
        if (cooling(Fuse.now())) return;
        loading = true;
        if (track == null || !t.id.equals(track.id)) {
            words = null;
            JSONArray was = tones().optJSONArray(t.id);
            own = was == null ? -1 : was.optInt(0, -1);
            key = was == null ? 0 : was.optInt(1);
        }
        track = t;
        pausedMs = fromMs;
        final int g = gen;
        try {
            MusicLib.materialize(t);
            Deck d = new Deck(t.path, outside, usbDev, fromMs, Math.max(0, t.durMs), ear);
            deck = d;
            durMs = d.durMs;
            tone();
            trim();
            sp.edit().putString("music_last", t.id).apply();
            if (!usbMode) requestFocus();
            d.start();
            if (outside && !usbMode) out(g, d);
            else {
                if (usbMode) {
                    // 找文件、打开解码器期间可能已经到点或换卡。出声前再核对一次。
                    if (pauseIfUsbChanged()) return;
                    long now = Fuse.now();
                    if (cooling(now)) { drop(); loading = false; return; }
                    startClock(now);
                }
                d.play();
                h.removeCallbacks(polite);
                if (!usbMode) h.postDelayed(polite, 300);
            }
            if (!outside || usbMode) h.post(new Runnable() {
                @Override public void run() {
                    if (g != gen || !loading) return;
                    if (deck.filled()) { loading = false; playing = true; } else h.postDelayed(this, 20);
                }
            });
            if (d.film) Stage.get().song(t.path);
        } catch (Exception e) {
            Log.w(TAG, "打不开 " + t.path + ": " + e);
            drop();
            loading = false;
            error = e instanceof IOException && e.getMessage() != null ? e.getMessage() : Formats.bad(t.path);
            return;
        }
        if (words == null) new Thread(new Runnable() {
            @Override public void run() {
                Lyrics l = t.id.startsWith("bgm_") ? null : Lyrics.of(new File(t.path));
                if (track == t) words = l;
            }
        }, "music-words").start();
    }

    private void resume() {
        Deck d = deck;
        android.media.AudioDeviceInfo usbDev = outside ? UsbSpeaker.activeDevice() : null;
        /* 歇着的时候 USB 声卡换了、拔了或关了，接着放要按现在的声卡重开 */
        if (d == null || outside != wide() || outside && (!usbMode || usbDev == null || usbDeviceId() != usbDev.getId())) { open(track, pausedMs); return; }
        long now = Fuse.now();
        if (cooling(now)) return;
        error = "";
        if (usbMode) startClock(now); else requestFocus();
        d.play();
        playing = true;
        hush = false;
        h.removeCallbacks(polite);
        if (!usbMode) h.postDelayed(polite, 300);
    }

    private final Runnable polite = new Runnable() {
        @Override public void run() {
            if (outside || !playing && !hush) return;
            boolean mic = TalkHost.get(app).micBusy();
            if (mic && playing) { doPause(); hush = true; }
            else if (!mic && hush) { resume(); return; }
            h.postDelayed(this, 300);
        }
    };

    private void doPause() {
        if (pauseIfUsbChanged()) return;
        pausedMs = posMs();
        if (outside && !usbMode || loading) drop();
        else {
            Deck d = deck;
            if (d != null) d.pause();
            stopClock();
        }
        playing = false;
        loading = false;
    }

    private void songEnd() {
        if (pauseIfUsbChanged()) return;
        playing = false;
        pausedMs = 0;
        MusicLib.Track n = next(track);
        if (n != null) open(n, 0); else drop();
    }

    private static String restMessage(long rest) {
        return "连续播放太久，请 " + (rest + 999) / 1000 + " 秒后再放";
    }

    /** 重开和原地续播都先过这一关，车内播放不受限制。 */
    private boolean cooling(long now) {
        String no = outside ? tired(now) : "";
        if (no.length() == 0) return false;
        error = no;
        return true;
    }

    /** 车外这会儿还不能放歌，为什么；空 = 能放。原车喇叭和别的声音一起算，USB 声卡只看放歌的时长 */
    private String tired(long now) {
        long rest = limit.rest(now);
        return rest > 0 ? restMessage(rest) : usbMode ? "" : Fuse.CAR.refuseOpen(now);
    }

    private final Runnable cutoff = new Runnable() {
        @Override public void run() {
            if (outside && (playing || loading)) enough("已连续放歌 " + MusicLimit.MOST_MS / 60000 + " 分钟，自动停止。请过一会儿再放");
        }
    };

    /** 车外放到头了：停在这里，不接着放下一首 */
    private void enough(String why) {
        pausedByFocus = hush = false;
        doPause();
        Log.w(TAG, "车外放歌到头了，停");
        TalkHost.get(app).warn(why);
    }

    private void startClock(long at) {
        h.removeCallbacks(cutoff);
        h.postDelayed(cutoff, Math.max(0, limit.start(at) - (Fuse.now() - at)));
    }

    private void stopClock() {
        h.removeCallbacks(cutoff);
        limit.stop(Fuse.now());
    }

    private void requestFocus() {
        if (focusReq != null) return;
        AudioManager.OnAudioFocusChangeListener l = new AudioManager.OnAudioFocusChangeListener() {
            @Override public void onAudioFocusChange(int c) {
                /* 在车外放着，车里换别的听：各放各的，下次放歌再要 */
                if (outside && c == AudioManager.AUDIOFOCUS_LOSS) { focusReq = null; return; }
                if (c == AudioManager.AUDIOFOCUS_GAIN) {
                    if (pausedByFocus && track != null && !playing) resume();
                    pausedByFocus = false;
                } else if (c == AudioManager.AUDIOFOCUS_LOSS || c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    boolean was = playing;
                    if (was) doPause();
                    pausedByFocus = was && c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
                    if (c == AudioManager.AUDIOFOCUS_LOSS) focusReq = null;            // 被别的软件拿走了，下次放的时候再要
                }
            }
        };
        if (Build.VERSION.SDK_INT >= 26) {
            AudioFocusRequest r = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener(l, h).build();
            am.requestAudioFocus(r);
            focusReq = r;
        } else {
            am.requestAudioFocus(l, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            focusReq = l;
        }
    }

    // ---------------------------------------------------------------- 车外

    private double gain() { return level * 0.16; }

    private void out(final int g, final Deck d) {
        outOn = false;
        new Thread(new Runnable() { @Override public void run() { session(g, d, new MixTrack(d.ring, gain()), pausedMs * B & ~1); } }, "music-out").start();
    }

    /** 一次车外播放从连接到收尾都在这一条线程里，不会和下一次交错 */
    private void session(final int g, Deck d, MixTrack m, int at) {
        Howl.free();
        synchronized (outLock) {
            for (int tries = 0; g == gen; tries++) {
                MusicOut o = null;
                long up = 0;
                try {
                    waitProbe(g);
                    if (g != gen) break;
                    out = o = Boolean.FALSE.equals(ExtStream.rewriteOk) ? new PieceOut(m, at) : new ExtStream(m, at);
                    o.open();
                    if (g != gen) break;
                    final long launchAt = Fuse.now();
                    String no = tired(launchAt);
                    if (no.length() > 0) { fail(g, no); return; }
                    o.launch();
                    up = System.currentTimeMillis();
                    outOn = true;
                    h.post(new Runnable() { @Override public void run() {
                        if (g != gen) return;
                        loading = false;
                        playing = true;
                        startClock(launchAt);
                    } });
                    boolean over = watch(g, o, m, d);
                    at = o.heardByte();
                    if (over) return;
                    Log.w(TAG, "车外播放中断，重开");
                    if (o instanceof ExtStream && ((ExtStream) o).full()) ExtStream.rewriteOk = Boolean.FALSE;
                } catch (IOException e) {
                    Log.w(TAG, "车外放歌失败: " + e.getMessage());
                    /* 整首放不下就一片一片放，每片只占几十 KB */
                    if (e instanceof QnxClient.NotWritten && !Boolean.FALSE.equals(ExtStream.rewriteOk)) ExtStream.rewriteOk = Boolean.FALSE;
                    else if (g == gen && tries >= 1) { fail(g, "车外没有声音：" + TalkHost.plain(e, "连接断开")); return; }
                } finally {
                    if (outOn && g == gen) pausedMs = at / B;
                    outOn = false;
                    out = null;
                    if (o != null) o.stop();
                }
                if (g != gen) return;
                /* 连着断三次就不再试 */
                if (up > 0 && System.currentTimeMillis() - up > 30000) tries = 0;
                if (tries >= 3) { fail(g, "车外喇叭被占用，请稍后再放"); return; }
                m = new MixTrack(d.ring, gain());
            }
        }
    }

    private void fail(final int g, final String why) {
        h.post(new Runnable() { @Override public void run() { if (g != gen) return; drop(); playing = loading = false; outError = why; } });
    }

    /** 盯着播放进程；正常放完或被换掉返回 true，需要重开返回 false */
    private boolean watch(final int g, MusicOut o, MixTrack m, Deck d) {
        if (o instanceof ExtStream) ((ExtStream) o).live(live);
        long check = System.currentTimeMillis() + 1000;
        while (g == gen) {
            sleep(20);
            long now = Fuse.now();
            Fuse.CAR.ring(60, now);
            final String full = Fuse.CAR.fullOpen(now);
            if (full.length() > 0) {
                h.post(new Runnable() { @Override public void run() { if (g == gen) enough(full); } });
                return true;
            }
            d.heard(o.heardByte());
            if (o.heardByte() >= m.bytes()) {
                sleep(300);
                h.post(new Runnable() { @Override public void run() { if (g == gen) songEnd(); } });
                return true;
            }
            if (System.currentTimeMillis() < check) continue;
            check = System.currentTimeMillis() + 4000;
            if (!o.checkAlive() && g == gen) return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- 自检：能不能边放边改，低延迟行不行

    /** 要用低延迟了（手机连上了、打开了唱歌页），提前把连接和自检做掉。车外正用着就不去添乱 */
    void warm() { if (!UsbSpeaker.isUsbEnabled() && !TalkHost.isSandbox() && !claims() && BallTalk.CURRENT == null && !ExtPlayer.get().busy() && !ExtStream.using()) probe(); }

    /** 低延迟正试着，还不知道行不行 */
    boolean trying() { return probing != null && ExtStream.flow == null; }

    /** 声浪放车外之前：低延迟没试过的，等它试完。头一回要七八秒，以后都记着；试不成的不多等 */
    void settle(Howl.Far f) {
        long from = Fuse.now(), t = from;
        for (boolean ran = false; ExtStream.flow == null && !f.over && t - from < 15000; t = Fuse.now()) {
            if (trying()) ran = true;
            else if (ran || t - from > 1000) return;
            else warm();
            sleep(20);
        }
    }

    /** 低延迟试出来的结果：同一版软件、同一条通道，记着就行，不用每次开机都试 */
    private String same() { return AppVersion.CODE + "|" + ChannelConfig.host() + ":" + ChannelConfig.port() + ChannelConfig.shareDir() + "|" + ChannelConfig.waveArgs(); }

    private void probe() {
        LiveTalk.warmup();
        if (ExtStream.flow == null) {
            String[] was = sp.getString("flow_ok", "").split("#");
            int n = was.length == 2 && was[0].equals(same()) ? Integer.parseInt(was[1]) : 0;
            tried = Math.max(0, -n);
            if (n > 0) ExtStream.shortBuffer = Boolean.TRUE;
            if (n > 0 || n <= -3) ExtStream.flow = n;                    // 试过三次都不成，就不再试
        }
        synchronized (this) {
            if (probing != null || TalkHost.isSandbox() || ExtStream.rewriteOk != null && ExtStream.flow != null && Flow.prepared()) return;
            ExtStream.hurry = false;
            probing = new Thread(new Runnable() {
                @Override public void run() {
                    QnxClient q = null, c = null;
                    try {
                        q = LiveTalk.take(0);
                        if (ExtStream.rewriteOk == null) ExtStream.rewriteOk = ExtStream.selfTest(q);
                        if (ExtStream.flow == null) {
                            if (!ExtStream.rewriteOk) ExtStream.flow = -1;
                            else if (quiet()) {
                                c = LiveTalk.take(2);
                                int lead = ExtStream.probeShortBuffer(q) ? ExtStream.tryFlow(c, q) : -1;
                                if (lead < 0 && ExtStream.hurry) throw new IOException("有人要用喇叭");          // 撞上了，不能算这台车不行
                                sp.edit().putString("flow_ok", same() + "#" + (lead > 0 ? lead : -++tried)).apply();
                                ExtStream.flow = lead;
                            }
                        }
                        Flow.prepare(q);
                    } catch (QnxClient.NotWritten e) {
                        ExtStream.rewriteOk = Boolean.FALSE;
                    } catch (IOException e) {
                        Log.w(TAG, "车外自检没做成，以后再说: " + e.getMessage());
                    } finally {
                        LiveTalk.giveBack(c, 2);
                        LiveTalk.giveBack(q, 0);
                        probing = null;
                    }
                }
            }, "music-probe");
            probing.start();
        }
    }
    private boolean quiet() { return !ExtPlayer.get().busy() && !BallTalk.isLive() && !ExtStream.hurry; }

    /** 放歌之前：能不能边放边改一定要先知道；低延迟没试过的等它试完，这一版只等这一回，试过不成的就催它停下 */
    private void waitProbe(int g) {
        if (ExtStream.rewriteOk == null || ExtStream.flow == null) probe();
        Thread t = probing;
        if (t == null) return;
        boolean first = tried == 0;
        testing = first && ExtStream.flow == null;
        for (int i = 0; i < 25000 && t.isAlive() && g == gen; i += 20) { if (!first && ExtStream.rewriteOk != null) ExtStream.hurry = true; sleep(20); }
        testing = false;
    }

    /** 换了车外通道：之前的自检结论作废 */
    void channelChanged() {
        ExtStream.hurry = true;
        ExtStream.rewriteOk = null;
        ExtStream.shortBuffer = null;
        ExtStream.flow = null;
        pause();
    }

    // ---------------------------------------------------------------- 人声

    private final Said said = new Said();
    private volatile boolean press;
    private final ByteArrayOutputStream acc = new ByteArrayOutputStream();
    private int after;

    /** 现写进歌里的：喊的话，和往车外唱的话筒 */
    private final ExtStream.Voice live = new ExtStream.Voice() {
        @Override public boolean on() { return said.on() || Sing.get(app).out(); }
        @Override public boolean duck() { return press && said.on(); }
        @Override public byte[] next(long heard) {
            byte[] a = said.take(QnxClient.BLOCK, System.currentTimeMillis()), b = Sing.get(app).next();
            if (a == null || b == null) return a == null ? b : a;
            for (int i = 0; i < a.length; i += 2) {
                int v = MixTrack.limit((short) (a[i] & 255 | a[i + 1] << 8) + (short) (b[i] & 255 | b[i + 1] << 8));
                a[i] = (byte) v;
                a[i + 1] = (byte) (v >> 8);
            }
            return a;
        }
    };
    /** 话筒的声音交出去，多久以后从车外响 */
    int lateness() { MusicOut o = out; return o instanceof ExtStream ? ((ExtStream) o).lateness() : 1200; }
    /** 车外放着歌，话筒的声音能现写进去 */
    boolean quick() { MusicOut o = out; return outOn && o instanceof ExtStream && ((ExtStream) o).quick(); }

    /** 开始往歌上叠一段新的 */
    void voiceStart() { after = 0; synchronized (acc) { acc.reset(); } said.clear(); }

    /**
     * 叠到车外正放着的歌上。
     * @param pcm 处理好的 8 kHz 声音 @param voice 里面有人说话 @param duck 喊话时把歌压低；唱歌不压
     */
    void voice(byte[] pcm, boolean voice, boolean duck) {
        MusicOut o = out;
        if (o == null || !outOn) return;
        if (quick()) { press = duck; said.put(pcm, voice, System.currentTimeMillis()); return; }
        /* 低延迟用不了：攒够半秒，叠到来得及的最早的地方 */
        byte[] b;
        synchronized (acc) {
            acc.write(pcm, 0, pcm.length);
            if (acc.size() < 480 * B) return;
            b = acc.toByteArray();
            acc.reset();
        }
        int first = o.earliestByte() + 40 * B, at = after >= first && after < first + 900 * B ? after : first;
        after = at + b.length;
        o.overlay(b, at, duck);
    }

    // ---------------------------------------------------------------- 音效叠在歌上

    /** 歌在车外响着的时候，音效和场景音叠在歌上放，歌自动压低。返回 false 表示歌没在放 */
    boolean playOver(ExtPlayer.Job j, byte[] clip) {
        for (int i = 0; i < 200 && claims() && !outOn && !j.stop; i++) sleep(20);
        MusicOut o = out;
        if (!claims() || o == null || !outOn) return false;
        int at = o.earliestByte() + 40 * B;
        o.overlay(clip, at, true);
        j.startAt = System.currentTimeMillis() + Math.max(0, at - o.heardByte()) / B;
        j.sounding = true;
        long end = j.startAt + j.durMs + 60;
        while (!j.stop && System.currentTimeMillis() < end && out == o) {
            if (j.hold != null && !j.hold.ok()) j.stop = true;
            else sleep(20);
        }
        if (System.currentTimeMillis() < end && out == o) o.clearOverlay();
        return true;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
