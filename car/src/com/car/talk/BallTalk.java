package com.car.talk;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

import com.car.talk.link.Log;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 实时喊话：页面、悬浮球、方向盘语音键、连着的手机共用这一条通道。
 *
 * 声音从 {@link Mic} 来：车机的麦克风由原生直接采集（悬浮球喊话时 App 在后台，网页拿不到麦克风），
 * 或者是手机从网络传来的。都是 16 kHz，推给车外前降到 8 kHz。
 *
 * 声音有三个去处：
 *   · 松手播出：先整段录着，松手才处理、播放。播的时候麦克风是关的，没有回声，所以能开到最响；
 *   · 实时，车外没在放歌：LiveTalk 推过去，手机的话筒半秒左右车外出声，车机的话筒一秒左右；
 *   · 车外正在放歌：交给 MusicEngine 叠到歌里，歌压低，不断。
 *
 * 不管从哪里打开的，没人来关也会自己关，见 {@link AutoOff}。
 */
final class BallTalk {

    private static final String TAG = "BallTalk";

    private static final int REC_RATE = Mic.RATE;
    private static final int OUT_RATE = LiveTalk.SAMPLE_RATE;

    /** 一直按同一节拍交给播放器，避免第 3 片突然多等半秒。 */
    private static final int STD_MS = LiveTalk.VOICE_MS;
    /** 手机的话筒：处理是连着的，切小片不影响声音，车外能早点响 */
    private static final int NEAR_MS = 96;

    /** 当前正在进行的会话（同一时刻只允许一条） */
    static volatile BallTalk CURRENT;

    /** 按住说，松手停 */
    static final int HOLD = AutoOff.HOLD;
    /** 点一下开麦，再点一下关；一直没人说话会自己关 */
    static final int LATCH = AutoOff.LATCH;
    /** 跟着歌唱：歌不压低，停顿也不关麦 */
    static final int SING = AutoOff.SING;

    /** 状态回调。talking=true 表示已经真的开始推流 */
    interface Listener {
        void onTalkState(boolean talking, String msg);
    }

    /** 处理好、等着送出去的一片 */
    private static final class Out {
        final byte[] pcm;
        final boolean voice;
        Out(byte[] pcm, boolean voice) { this.pcm = pcm; this.voice = voice; }
    }
    private static final Out END = new Out(new byte[0], false), GAP = new Out(new byte[0], false);
    /** 还没接通时先攒着，最多攒这么多片（七秒多）：第一次连车外要一两秒，丢了就是开头几个字 */
    private static final int WAITING = 9, NEAR = STD_MS / NEAR_MS;

    private final Context app;
    /** 什么时候该自己关 */
    private final AutoOff off;
    /** 从哪里开始的：page / ball / key / phone */
    private final String src;
    /** 不为空 = 用这个手机话筒，不开车机的 */
    private final PhoneMic phone;
    /** 不为空 = 松手播出，录到的都先存在这里 */
    private final ByteArrayOutputStream take;
    /** 要变声的，边说边送去识别。空 = 不变声 */
    private volatile MorphJob morph;
    private volatile Listener listener;
    private final BlockingQueue<Out> queue = new ArrayBlockingQueue<Out>(WAITING * NEAR + 1);

    private final AtomicBoolean stopping = new AtomicBoolean();
    private volatile boolean stopFlag;
    private volatile boolean started;
    private volatile StreamDsp dsp;
    private volatile VoiceFx fx;
    private volatile int fxMode;
    private volatile LiveTalk live;
    private volatile LocalSpeaker local;
    private volatile UsbSpeaker.Stream usb;
    private final Fuse.Stream card = new Fuse.Stream(Fuse.USB);
    private volatile String fail = "";

    private final Talking talking = new Talking(REC_RATE);
    /** 不是人关的：为什么关了，见 AutoOff */
    private volatile int why = AutoOff.NO;
    /** 录了又不想播了 */
    private volatile boolean dropped;
    private int lostMs;
    /** 边说边播的也留一份，说完能存下来（见 Takes） */
    private final Spoken tap = new Spoken(new Spoken.Ear() {
        @Override public void one(final byte[] raw) {
            new Thread(new Runnable() {
                @Override public void run() { keep(RecShout.tidy(raw)); }
            }, "ball-keep").start();
        }
    });

    private Thread recThread, startThread, pipeThread;

    private BallTalk(Context c, Listener l, int kind, String src, PhoneMic phone, boolean defer) {
        this.app = c.getApplicationContext();
        this.listener = l;
        this.src = src;
        this.phone = phone;
        take = defer ? new ByteArrayOutputStream(REC_RATE * 2 * 12) : null;
        off = new AutoOff(kind, defer, "key".equals(src), HardKeyBinderMonitor.isReady() || VrKeyUpMonitor.isOnline(), Fuse.now());
    }

    /** 从 Receiver 等外部收尾当前会话（没有实例引用时用） */
    static void endCurrent() {
        BallTalk t = CURRENT;
        if (t != null) t.end();
    }

    /** 停掉当前会话；松手播出时录到一半的不播 */
    static void dropCurrent() {
        BallTalk t = CURRENT;
        if (t == null) return;
        t.dropped = true;
        t.end();
    }

    /** 手机那边说完了：只停它自己开的那一场。车里的人可能刚接过去，正在说 */
    static void endPhone(PhoneMic mic, boolean drop) {
        BallTalk t = CURRENT;
        if (t == null || t.phone != mic) return;
        if (drop) t.dropped = true;
        t.end();
    }

    /** 方向盘键按着的时候一直在报「还按着」 */
    static void beat() {
        BallTalk t = CURRENT;
        if (t != null && "key".equals(t.src)) t.off.beat(Fuse.now());
    }

    /** 是否真在喊话中。松手收尾是异步的（队列推完约几百毫秒），期间 CURRENT
     *  还没清空但 stopFlag 已置位——外部判断「再按一次=结束还是新开」必须看
     *  这个，看 CURRENT != null 会把收尾中的旧会话误判成正在喊话。 */
    static boolean isLive() {
        BallTalk t = CURRENT;
        return t != null && !t.stopFlag;
    }

    int kind() { return off.kind; }
    String src() { return src; }
    /** 松手播出：现在只是在录，车外还没有声音 */
    boolean deferred() { return take != null; }
    long elapsedMs() { return Fuse.now() - off.down; }
    /** 车外真的响起来了。在这之前麦克风已经在录，第一句不会丢 */
    boolean isStarted() {
        LiveTalk l = live;
        return started && (l == null || l.firstPlayMs() >= 0);
    }

    /** 说的话这一刻正从车外出来；开着麦没说话不算 */
    boolean speaking() { return take == null && isStarted() && off.still(Fuse.now()) < 1200; }

    /**
     * 检查前置条件并开一条会话；失败会把原因交给 listener，不假装成功。
     * @param phone 手机话筒；空 = 用车机的
     * @param defer 松手播出：先录，松手才播
     */
    static synchronized BallTalk begin(Context c, Listener l, int kind, String src, PhoneMic phone, boolean defer) {
        BallTalk old = CURRENT;
        /* 手机正说着，车里的人按下来：换成车里的人说 */
        if (old != null && !old.stopFlag && old.phone != phone) old.end();
        /* 上一轮如果已经在收尾（松手后还要把队列推完，约几百毫秒），
           再按住必须开新的会话，否则新声音会被旧会话的 stopFlag 直接吃掉 */
        if (old != null && !old.stopFlag) {
            /* 复用正在跑的会话时，让这一次的回调接管状态（旧 listener 会被
               FloatBallService 的代次校验挡掉，不更新它就会永远显示喊话中）。 */
            old.listener = l;
            old.off.kind = kind;
            return old;
        }
        if (phone == null && c.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            l.onTalkState(false, "没有麦克风权限");
            return null;
        }
        if (WavUtil.effectiveLiveLevel() <= 0) {
            l.onTalkState(false, "喊话音量为 0，请先调大");
            return null;
        }
        boolean song = song() != null, record = defer && kind != SING && !song;
        if (!record && !song && !TalkHost.isSandbox()) {
            /* 按住说的最多说到松手，还放得下几秒就让说；点开就不管的，要歇得差不多才让开 */
            Fuse f = UsbSpeaker.fuse();
            String no = kind == HOLD ? f.refuse(5000, Fuse.now()) : f.refuseOpen(Fuse.now());
            if (no.length() > 0) {
                l.onTalkState(false, no);
                return null;
            }
        }
        RecShout.interrupt();
        /* 方向盘键软件启动时就接好了（HardKeyBinderMonitor.early），这里管的是那时没接上的：再接一次，
           还不行才回退老的 adb logcat 流。那会弹授权框，所以只在真的按住说话时才试。没打开方向盘键的用不着。 */
        if (kind == HOLD && phone == null && VrKeyReceiver.isEnabled(c)) HardKeyBinderMonitor.start(c.getApplicationContext());
        BallTalk t = new BallTalk(c, l, kind, src, phone, record);
        CURRENT = t;
        Log.did("软件", "开麦：" + src + (kind == HOLD ? "，按住说" : kind == SING ? "，唱歌" : "，一直开着") + (record ? "，松手播出" : ""));
        t.go();
        return t;
    }

    private static MusicEngine song() {
        MusicEngine m = MusicEngine.peek();
        return m != null && m.claims() ? m : null;
    }

    private void go() {
        SharedPreferences sp = app.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        StreamDsp.NR_ON = sp.getBoolean("nr", false);
        StreamDsp.VB_ON = sp.getBoolean("vb", false);
        if (phone == null) {
            dsp = new StreamDsp(OUT_RATE);
            loud = new LiveLoud(OUT_RATE);
        } else {
            near = new Loud(OUT_RATE, 30, kind() == SING ? 1.5 : Loud.push(WavUtil.effectiveLiveLevel()));
        }
        setFx(kind() == SING && WavUtil.voiceMode == WavUtil.VOICE_NORMAL ? WavUtil.VOICE_KTV : WavUtil.voiceMode);
        if (take != null) morph = Morph.get(app).begin();

        /* 录音不等连接：连接要 1~2 秒，等它就会丢掉开口第一句 */
        recThread = new Thread(new Runnable() {
            @Override public void run() { recordLoop(); }
        }, "ball-rec");
        recThread.start();
        pipeThread = new Thread(new Runnable() {
            @Override public void run() { pipeLoop(); }
        }, "ball-pipe");
        pipeThread.start();

        /* 喊话优先：正在放的音效、场景音先停 */
        startThread = new Thread(new Runnable() {
            @Override public void run() {
                Howl.free();
                ExtPlayer.get().stop(400);
                if (take != null) {
                    /* 录着的时候就把车外喇叭叫醒，松手马上能放，开头也不缺（USB 声卡无需预热） */
                    if (!TalkHost.isSandbox() && !UsbSpeaker.isUsbReady() && !stopFlag) ExtPlayer.get().rouse();
                    started = true;
                    listener.onTalkState(true, "正在录，松手播出");
                } else if (song() != null) {
                    started = true;
                    listener.onTalkState(true, "正在跟唱");
                } else {
                    connect();
                }
            }
        }, "ball-start");
        startThread.start();

        /* 没人来关的，到时候自己关。录音卡住、一片都不来的时候也管得到，所以单开一条线程看着 */
        new Thread(new Runnable() {
            @Override public void run() {
                while (!stopFlag) {
                    check(false);
                    try { Thread.sleep(200); } catch (InterruptedException e) { return; }
                }
            }
        }, "ball-off").start();
    }

    /** 该不该自己关了。@param piece 刚听完一小片 */
    private void check(boolean piece) {
        long now = Fuse.now();
        Fuse f = fuse();
        int w = off.look(now, piece, song() != null, kind() == HOLD ? f.full(now) : f.fullOpen(now));
        if (w != AutoOff.NO) end(w);
    }

    /** 这一场从哪个喇叭响 */
    private Fuse fuse() { return usb != null ? Fuse.USB : Fuse.CAR; }

    private void setFx(int mode) {
        fxMode = mode;
        fx = new VoiceFx(OUT_RATE, mode);
    }

    /** 接通车外（或演练时的车内喇叭）。已经接通就直接返回 */
    private synchronized boolean connect() {
        if (live != null || local != null || usb != null) return true;
        if (fail.length() > 0) return false;
        try {
            if (TalkHost.isSandbox()) {
                local = new LocalSpeaker(OUT_RATE, phone != null ? 180 : 560);
            } else if (UsbSpeaker.isUsbReady()) {
                usb = UsbSpeaker.openStream(OUT_RATE, phone != null ? 140 : 240);
            } else {
                LiveTalk s = new LiveTalk(true, phone != null);
                s.start();
                s.onSent(new LiveTalk.Sent() {
                    @Override public void sent(byte[] pcm, long at) { LiveGain g = gain; if (g != null) g.played(pcm, at); }
                });
                s.rouse(ExtPlayer.get().humReady());
                /* 连接期间用户可能已经松手：第一句还在队列里，照样推完再停 */
                live = s;
            }
            started = true;
            listener.onTalkState(true, local != null ? TalkHost.dry() + "，只在车里响" : "车外正在响");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "实时通道不可用: " + e.getMessage());
            fail = e instanceof QnxClient.Full ? e.getMessage() : "连不上车外喇叭";
            LiveTalk s = live;
            live = null;
            if (s != null) s.stop();
            return false;
        }
    }

    private synchronized void disconnect() {
        LiveTalk s = live;
        live = null;
        if (s != null) s.stop(dropped);
        LocalSpeaker spk = local;
        local = null;
        if (spk != null) spk.finish(dropped);
        UsbSpeaker.Stream u = usb;
        usb = null;
        if (u != null) u.finish(dropped);
    }

    // ---------------------------------------------------------------- 采集

    /** 车机麦克风实时喊话的第一级，把说话声拉到正常大小。上一场学到的，下一场接着用 */
    private volatile LiveGain gain;
    private static volatile LiveGain learned;
    private RateStream songConv, nearConv;
    private LiveLoud loud;
    private Loud near;

    private void recordLoop() {
        Mic mic = phone;
        try {
            if (mic == null) mic = new CarMic();
            /* 一次读 20ms：音波才跟得上嘴，不会一顿一顿 */
            byte[] buf = new byte[REC_RATE / 50 * 2];
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            long frames = 0;          // 已经读到的采样数
            boolean gap = false;

            /* 手机松手时，路上还有几包声音，收完再停 */
            while (!stopFlag || phone != null && !phone.drained()) {
                int n = mic.read(buf);
                if (n == Mic.GAP) {   // 手机那边一句说完了：把手里不满一片的先送出去，下一句重新从短片开始
                    if (acc.size() > 2) emit(tail(acc), frames - acc.size() / 2, mic, frames);
                    if (kind() != HOLD) tap.cut();
                    acc.reset();
                    gap = true;
                    while (queue.size() > WAITING * NEAR - 1) queue.poll();
                    queue.offer(GAP);
                    continue;
                }
                if (n == 0) continue;
                if (gap) {            // 又开口了：车外安静了一阵，先把喇叭叫醒
                    gap = false;
                    LiveTalk l = live;
                    if (l != null) l.rouse(ExtPlayer.get().humReady());
                }
                LiveMeter.push(buf, n, REC_RATE);
                MorphJob m = morph;
                if (m != null) m.feed(buf, n);
                acc.write(buf, 0, n);
                frames += n / 2;

                int need = pieceBytes();
                while (acc.size() >= need) {
                    byte[] all = acc.toByteArray();
                    byte[] chunk = Arrays.copyOf(all, need);
                    acc.reset();
                    if (all.length > need) acc.write(all, need, all.length - need);
                    emit(chunk, frames - all.length / 2, mic, frames);
                }
            }

            if (take != null) take.write(acc.toByteArray(), 0, acc.size());
            else if (acc.size() > 2) emit(tail(acc), frames - acc.size() / 2, mic, frames);
        } catch (Exception e) {
            Log.w(TAG, "录音异常 " + e);
            fail = TalkHost.plain(e, "录音出错");
            end();
        } finally {
            if (mic != null) mic.close();
            tap.cut();
            learn();
        }
    }

    /** 放进「最近说过的」 */
    private void keep(Clip c) {
        if (c != null) Takes.get(app).add(c, "phone".equals(src) ? PhoneLink.get(app).peer() : "");
    }

    /** 这场学到的说话声有多大、车外传回来多少，留给下一场，一开口就准 */
    private void learn() {
        LiveGain g = gain;
        if (g == null || g.voice() <= 0) return;
        learned = g;
        app.getSharedPreferences("cartalk", Context.MODE_PRIVATE).edit().putFloat("mic_voice", (float) g.voice()).apply();
    }

    /** 开着窗，车外的声音传回来太多，已经自动收小了 */
    boolean leaky() { LiveGain g = gain; return g != null && !stopFlag && g.leaky(); }

    /** 第 frame 个采样进麦克风的时刻，和 System.currentTimeMillis() 同一个钟 */
    private static long when(Mic mic, long frame, long read) {
        long now = System.currentTimeMillis(), guess = now - (read - frame) * 1000 / REC_RATE;
        long at = now - (System.nanoTime() - mic.nano(frame, read)) / 1000000;
        return Math.abs(at - guess) < 300 ? at : guess;
    }

    private int pieceBytes() { return REC_RATE * (phone != null ? NEAR_MS : STD_MS) / 1000 * 2; }

    /** 尾片补静音成完整片：不补的话最后半句会被丢掉 */
    private byte[] tail(ByteArrayOutputStream acc) {
        return Arrays.copyOf(acc.toByteArray(), Math.max(pieceBytes(), acc.size()));
    }

    /**
     * 降采样 → 去噪、自动增益 → 声音效果 → 音量 → 送出
     * @param first 这一片第一个采样的序号；read = 目前总共读到多少采样
     */
    private void emit(byte[] pcm16k, long first, Mic mic, long read) {
        boolean spoke = talking.feed(pcm16k, pcm16k.length);
        if (take != null) {
            take.write(pcm16k, 0, pcm16k.length);
            heard(spoke);
            return;
        }
        MusicEngine m = song();
        byte[] raw;
        if (m != null) {
            /* 叠到歌上的人声要一片接一片没有缝，用能跨片衔接的转换器 */
            if (songConv == null) {
                songConv = new RateStream(REC_RATE, 1, OUT_RATE, false);
                m.voiceStart();
            }
            raw = songConv.feed(pcm16k, pcm16k.length);
        } else {
            songConv = null;
            if (phone == null) raw = TalkHost.resample(pcm16k, REC_RATE, OUT_RATE);
            else {
                if (nearConv == null) nearConv = new RateStream(REC_RATE, 1, OUT_RATE, false);
                raw = nearConv.feed(pcm16k, pcm16k.length);
            }
        }
        int n = ++emitted;

        int pRaw = peak(raw);
        String how = "";
        if (phone == null && m == null && !TalkHost.isSandbox() && !UsbSpeaker.isUsbReady()) {
            if (gain == null) {
                gain = new LiveGain(OUT_RATE, app.getSharedPreferences("cartalk", Context.MODE_PRIVATE).getFloat("mic_voice", 0), learned);
                dsp.setCleaned(true);
            }
            long at = when(mic, first, read);
            raw = gain.process(raw, at);
            dsp.rescale(gain.changed());
            spoke = gain.spokeAt() > at;
            how = " " + gain.note();
        } else if (gain != null) {              // 说到一半开始放歌：叠到歌上的走老路，那边听到的主要是歌
            learn();
            dsp.rescale(1 / gain.up());
            dsp.setCleaned(false);
            gain = null;
        }

        /* 说话中途换了声音效果，从下一片起生效 */
        int want = kind() == SING && WavUtil.voiceMode == WavUtil.VOICE_NORMAL ? WavUtil.VOICE_KTV : WavUtil.voiceMode;
        if (want != fxMode) setFx(want);
        byte[] out;
        if (phone != null) {
            /* 手机贴着嘴：说话声比车外传回来的响十几分贝，没人说话时手机又不发声音，所以能和录音一样推到最响 */
            double[] x = Rates.doubles(fx.process(raw));
            if (kind() != SING) near.drive(Loud.push(WavUtil.effectiveLiveLevel()));
            near.feed(x, x.length);
            double g = Render.gain(WavUtil.effectiveLiveLevel());
            for (int i = 0; i < x.length; i++) x[i] *= g;
            out = Rates.bytes(x);
        } else {
            dsp.setMusicMode(kind() == SING || want == WavUtil.VOICE_KTV);
            dsp.setContinuous(m != null || TalkHost.isSandbox() || UsbSpeaker.isUsbReady());
            byte[] y = fx.process(dsp.process(raw));
            /* 叠在歌上的、带混响的不压平：那是唱歌，要留住轻重 */
            out = m == null && want != WavUtil.VOICE_KTV
                    ? loud.process(y, WavUtil.effectiveLiveLevel()) : WavUtil.applyOutputVolume(y);
        }

        /* 逐片电平：采集是「进麦克风多少」，输出是「送去车外多少」。
           回声/啸叫在这两列上会表现为持续上升，门受压则表现为门值掉到 0.1 附近。 */
        if (phone == null || n % NEAR == 1) Log.w(TAG, "片" + n + " 采集=" + TalkHost.dbfs(pRaw) + " 输出=" + TalkHost.dbfs(peak(out))
                + (dsp == null ? " 手机" : " 门=" + String.format(java.util.Locale.US, "%.2f", dsp.gate())) + (m != null ? " 叠到歌上" : "") + how);

        if (m != null) m.voice(out, spoke, kind() != SING);
        else {
            tap.feed(pcm16k, spoke, kind() == HOLD);
            /* 接通以后队列满了丢最旧，保实时不越拖越久；还没接通时先都留着 */
            for (int most = (live != null || local != null || usb != null ? LiveTalk.MAX_QUEUE : WAITING) * (phone != null ? NEAR : 1); queue.size() >= most; ) {
                Out old = queue.poll();
                if (old != null && old.pcm != null) lostMs += old.pcm.length * 500 / OUT_RATE;
            }
            queue.offer(new Out(out, spoke));
        }

        heard(spoke);
    }

    /** @param spoke 刚才这一片里有没有人说话 */
    private void heard(boolean spoke) {
        if (spoke) off.loud(Fuse.now());
        check(true);
    }

    private int emitted;

    private static int peak(byte[] pcm) {
        int p = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            if (v < 0) v = -v;
            if (v > p) p = v;
        }
        return p;
    }

    // ---------------------------------------------------------------- 送出

    private void pipeLoop() {
        while (true) {
            Out c;
            try { c = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { return; }
            if (c == null) {
                /* 说到一半开始放歌：之后都叠到歌上，把这条通道让出来 */
                if (live != null && song() != null) disconnect();
                continue;
            }
            if (c == END) return;
            try {
                if (!connect()) { end(); return; }
                LiveTalk s = live;
                LocalSpeaker spk = local;
                UsbSpeaker.Stream u = usb;
                if (c == GAP) { if (s != null) s.gap(); }
                else if (s != null) s.push(c.pcm, OUT_RATE, c.voice);
                else if (u != null) send(u, c.pcm);
                else if (spk != null) spk.write(c.pcm);
            } catch (Exception e) {
                Log.w(TAG, "推流中断: " + e.getMessage());
                fail = "车外连接断开";
                end();
                return;
            }
        }
    }

    /** 从 USB 声卡放一片。和原车喇叭一样记时长，见 {@link LiveTalk} 里的 full()：响到头会自己关麦，这里是最后一道 */
    private void send(UsbSpeaker.Stream u, byte[] pcm) {
        long now = Fuse.now();
        if (Fuse.USB.blocked(now)) return;
        if (LiveTalk.heard(pcm)) card.ring(pcm.length * 500 / OUT_RATE, now);
        u.write(pcm);
    }

    /** 松手：不再收新片，但已入队的推完再停（保住最后半句） */
    void end() { end(AutoOff.NO); }

    /** @param w 不是人关的：为什么关了 */
    private void end(int w) {
        /* 不能和 connect() 抢同一把锁：连接要一两秒，松手会卡住界面 */
        if (!stopping.compareAndSet(false, true)) return;
        why = w;
        stopFlag = true;
        if (w != AutoOff.NO) Log.w(TAG, "自动关麦：" + AutoOff.NAMES[w] + "，开了 " + elapsedMs() / 1000 + " 秒，" + off.still(Fuse.now()) / 1000 + " 秒没人说话，车外连着响了 " + fuse().heat(Fuse.now()) / 1000 + " 秒");
        /* 手机一直开着的话，这边关了它下一句又会打开，让它也停下来 */
        if (phone != null && (w == AutoOff.HOT || w == AutoOff.LONG && kind() != HOLD)) PhoneLink.get(app).pause(off.say(w, false));
        if (phone != null) phone.close();       // 已经收到的照样送完，后面来的不要了
        new Thread(new Runnable() {
            @Override public void run() {
                joinQuiet(recThread, 3000);
                if (take != null) { sendTake(); return; }
                joinQuiet(startThread, 6000);
                if (dropped) queue.clear();
                while (!queue.offer(END)) queue.poll();
                joinQuiet(pipeThread, 20000);
                LiveTalk s = live;
                String tail = s != null ? "已播" + s.playedCount() + "片 · 首片起播" + s.firstPlayMs() + "ms"
                        : usb != null ? "USB 外接喇叭" : local != null ? "只在车里响" : fail.length() > 0 ? fail : "叠在歌上";
                disconnect();
                Log.w(TAG, "喊话结束 " + String.format(java.util.Locale.US, "%.1f", elapsedMs() / 1000.0) + "s · "
                        + tail + " · 采集排队丢失 " + lostMs + "ms" + (why == AutoOff.NO ? "" : " · 自动关麦"));
                Log.did("软件", "关麦：" + String.format(java.util.Locale.US, "%.1f", elapsedMs() / 1000.0) + " 秒" + (why == AutoOff.NO ? "" : "，自己关的，" + AutoOff.NAMES[why]) + (fail.length() > 0 ? "，" + fail : ""));
                /* 只清自己：收尾期间用户可能已经开了新会话，不能把新的顶掉 */
                if (CURRENT == BallTalk.this) CURRENT = null;
                listener.onTalkState(false, fail.length() > 0 ? fail : off.say(why, false));
            }
        }, "ball-finish").start();
    }

    /** 松手播出：录完了，整段处理好交给车外。没松手、自己停下来的不播，留在「最近说过的」里 */
    private void sendTake() {
        while (!queue.offer(END)) queue.poll();
        joinQuiet(startThread, 3000);          // 它会把正在放的停掉，那一下不能算成「别播这句」
        int halts = ExtPlayer.halts();
        long t0 = System.currentTimeMillis();
        Clip c = dropped ? null : RecShout.tidy(take.toByteArray());
        /* 手机中途断线的，已经收到的照样播 */
        if (c != null) fail = "";
        String say = off.say(why, c != null);
        if (c == null && !dropped && fail.length() == 0 && say.length() == 0) fail = RecShout.TOO_SHORT;
        boolean play = c != null && AutoOff.plays(why);
        String no = play ? UsbSpeaker.fuse().refuse(c.ms(), Fuse.now()) : "";
        MorphJob m = morph;
        boolean turn = m != null && play && no.length() == 0;
        if (turn) Morph.hold(m); else if (m != null) m.cancel();
        if (CURRENT == this) CURRENT = null;
        Log.did("软件", "关麦：" + (c == null ? "没有录到" : "录了 " + c.ms() / 100 / 10.0 + " 秒" + (turn ? "，变声后播给车外" : play ? "，播给车外" : "，没有播")) + (why == AutoOff.NO ? "" : "，自己关的，" + AutoOff.NAMES[why]));
        if (c != null) Log.w(TAG, "松手播出 录了 " + take.size() / (REC_RATE / 500) + "ms，掐头去尾剩 " + c.ms() + "ms，处理用了 " + (System.currentTimeMillis() - t0) + "ms" + (play ? "" : "，没松手，不播"));
        /* 手机一直开着、周围又吵，一段接一段播到放不下了：让手机也歇一会儿 */
        if (no.length() > 0 && phone != null) PhoneLink.get(app).pause(no);
        if (turn) {
            listener.onTalkState(false, say);          // 换好要几秒，先告诉界面和手机已经松手了
            boolean out = false;
            try {
                Clip x = Morph.get(app).turn(m, c, halts);
                out = x != null;
                if (out) TalkHost.get(app).sendClip(c = x, halts);
                else if (CURRENT == null && !ExtPlayer.get().busy()) ExtPlayer.get().hush();          // 垫着的低音，又在说的、又在放的接着用
            } finally { Morph.over(m, out); }
            keep(c);
            return;
        }
        if (play) TalkHost.get(app).sendClip(c, halts);
        else ExtPlayer.get().hush();
        listener.onTalkState(false, fail.length() > 0 ? fail : say);
        keep(c);
    }

    private static void joinQuiet(Thread t, long ms) {
        if (t == null || t == Thread.currentThread()) return;
        try { t.join(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
