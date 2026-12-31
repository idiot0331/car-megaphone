package com.car.talk;

import com.car.talk.link.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 实时车外喊话会话（纯自研，只做「车内麦克风 → QNX 车外喇叭」）。
 *
 * 形态：按住期间分片连续送，约 1 秒后车外开始同步播，按住期间持续，松手收尾即停。
 *
 * 与上一版「单连接逐片串行」的根本区别——**双连接并行**：
 *   连接 U（上传）：stty raw; dd 收 hex; awk 还原; echo 完成标记  ← 一条命令搞定
 *   连接 P（播放）：wave live_N.wav; rm; echo 完成标记
 * 上传第 N+1 片与播放第 N 片同时进行，单片周期从
 *   「传输 + 还原 + 播放」降为 max(传输+还原, 播放)，才可能跟上 400ms 的分片节奏。
 * 若 QNX telnetd 不接受第二个并发连接，自动退回单连接串行（仍能正常工作，只是间隙大些）。
 *
 * 同步一律用 QNX 侧 echo 出的唯一标记，不靠固定 sleep 猜时间。
 * 标记写成 shell 引号拼接（CT""OK_""3），命令行回显里不会出现完整标记串，避免 waitFor 假阳性。
 *
 * 编码策略：
 *   HEX    —— 已实车验证 100% 保真（WAV→十六进制文本→QNX awk 还原），默认
 *   ESCAPE —— 紧凑 telnet 转义（FF→FF FF、0D→0D 00），数据量约 1.2x，
 *             **尚未实车验证**，由 USE_FAST_ESCAPE 开关控制，start() 先探针自检，
 *             不通过自动保持 HEX。
 *
 * 手机的话筒声音稳、没有回声，不用整片处理，所以先试低延迟（{@link Flow}）：一条声音从头开到尾，说的话现写进去。
 * 这台车用不了、中途断了，再像上面那样一片一片放。
 */
public class LiveTalk {
    private static final String TAG = "LiveTalk";

    // ====== 可调参数（改天实车按 实时喊话设计.md 第 1 组量测后调整）======
    /** 紧凑转义开关：探针自检通过才真正启用，未验证前保持 false */
    public static final boolean USE_FAST_ESCAPE = false;
    /**
     * 采集/播放采样率。页面（WebView 录音）固定按 16 kHz 编码分片，
     * 原生 AudioRecord 也跟这个常量走。8 kHz 是上一版实车验证过的值，
     * 若上车发现 16 kHz 的 WAV 不出声，改回 8000 即可（其余代码不用动）。
     */
    /** 实车验证：wave 收 16kHz 文件车外无声，8kHz 清晰。推流统一 8kHz。 */
    public static final int SAMPLE_RATE = 8000;
    /**
     * 分片时长上界，必须同时满足两件事：
     *  1. 是 wave `-f 768`（48ms）缓冲周期的整数倍 —— 960 = 20 × 48；
     *  2. 不要短到让「每片一次 wave 启停」的固定开销占比过大。
     * 喊话固定 480ms；较长的音频仍用 960ms 作为上界。
     * 这里存最长的一档，只用于超时与队列等待的上界计算。
     */
    public static final int CHUNK_MS = 960;
    static final int VOICE_MS = 480;
    /** 给启动后的抖动留一小段余量。喇叭唤醒已有这段等待时，不再叠加。 */
    static final int CUSHION_MS = 72;
    /** 流水线队列上界，积压时丢最旧分片（保实时、不越拖越久） */
    public static final int MAX_QUEUE = 3;
    private static final int PAD = 128;
    private static final String DIR = QnxClient.SHARE_DIR;
    private static final Integer END = -1;
    /**
     * 播放队列元素。必须带上本片的真实音频时长：
     * 无缝模式下靠它推进「下一片该在什么时刻发出播放命令」的时间表，
     * 首片 480ms、后续 960ms 不一样，不能用一个常量代替。
     */
    private static final class Piece {
        final int n, durMs;
        final byte[] pcm;
        /** 里面有人说话。没有的，喇叭还没醒、或者已经落后太多时，就不放了 */
        final boolean voice;
        Piece(int n, int durMs, byte[] pcm, boolean voice) { this.n = n; this.durMs = durMs; this.pcm = pcm; this.voice = voice; }
    }
    private static final Piece END_PIECE = new Piece(END, 0, null, true);
    /** 不是声音，是让播放线程先把喇叭叫醒 */
    private static final Piece ROUSE = new Piece(0, 0, null, false);
    /** 落后了这么多，没人说话的那片就不放，追上来 */
    private static final int LAG_MS = 900;
    /** 松手以后，还没放的话最多再放这么久 */
    private static final int LEFT_MS = 4000;
    /** 收尾清理命令的回执标记，拆字写以免命令行回显造成假阳性 */
    private static final String OK_IDLE = "CTIDLE";
    // ====================================================================

    public static final int MODE_LIVE_HEX = 1;
    public static final int MODE_LIVE_ESCAPE = 2;

    // ===== 连接池 =====
    // 实车量到：建一条 telnet 连接要 1.4~2.7 秒，而喊话要三条（1 上传 + 2 播放轮流）。
    // 所以连接跨会话复用：后台一直备着，按下去只花一次探活。
    // 车外能同时登录的数量有限（QNX 默认 8 个终端，别的软件也要用），所以这里总共只开三条：
    // 借出去还没还的，不再补建。
    private static final Object POOL = new Object();
    private static final QnxClient[] pool = new QnxClient[3];
    private static final QnxClient[] lent = new QnxClient[3];
    /** 上次确认能用的时刻；刚确认过的不再探活 */
    private static final long[] okAt = new long[3];
    private static final long FRESH_MS = 3000;
    private static Thread warmThread;
    /** 这一条在这个时刻之前不再去连：刚失败过，别让用户按一次等一轮 */
    private static final long[] waitUntil = new long[3];
    private static IOException failed = new IOException("连不上车外系统");

    /** 通道地址或认证变更时清空，下次使用自动连到新地址 */
    public static void invalidatePool() {
        for (int i = 0; i < 3; i++) {
            QnxClient c;
            synchronized (POOL) { c = pool[i]; pool[i] = null; }
            if (c != null) c.close();
        }
        synchronized (POOL) { java.util.Arrays.fill(waitUntil, 0); }
    }

    /**
     * 三条一起探活，断了的一起重连：并行只要一条的时间，一条条来要三倍。
     * 后台待命时定时调用（TalkHost.standby），要用三条连接的地方开头也调用；take() 会等它做完。
     */
    static void warmup() {
        synchronized (POOL) {
            if (warmThread != null && warmThread.isAlive()) return;
            long now = System.currentTimeMillis();
            boolean good = true;
            for (int i = 0; i < 3; i++) good &= pool[i] == null ? !missing(i) : now - okAt[i] < FRESH_MS;
            if (good) return;
            final QnxClient[] old = pool.clone();
            java.util.Arrays.fill(pool, null);
            warmThread = new Thread(new Runnable() {
                @Override public void run() {
                    long t0 = System.currentTimeMillis();
                    final int[] made = new int[1];
                    Thread[] ts = new Thread[3];
                    for (int i = 0; i < 3; i++) {
                        final int k = i;
                        ts[i] = new Thread(new Runnable() {
                            @Override public void run() { if (check(old[k], k)) synchronized (made) { made[0]++; } }
                        }, "cartalk-warm-" + i);
                        ts[i].start();
                    }
                    for (Thread t : ts) joinQuiet(t, 9000);
                    if (made[0] > 0) Log.w(TAG, "备好 " + made[0] + " 条新连接，用时 " + (System.currentTimeMillis() - t0) + "ms");
                }
            }, "cartalk-warmup");
            warmThread.start();
        }
    }

    /** 这个位置的连接正借出去用着。持有 POOL 锁时调用 */
    private static boolean out(int kind) { return lent[kind] != null && lent[kind].isOpen(); }

    /** 这个位置要不要现在去连一条。持有 POOL 锁时调用 */
    private static boolean missing(int kind) { return !out(kind) && System.currentTimeMillis() >= waitUntil[kind]; }

    /** 这一条还活着就放回去，否则重连。返回是不是新连的 */
    private static boolean check(QnxClient c, int kind) {
        if (c != null && ping(c)) { put(c, kind, true); return false; }
        if (c != null) c.close();
        synchronized (POOL) { if (!missing(kind)) return false; }
        QnxClient n = new QnxClient();
        try {
            n.connect();
            n.drainInput();
            put(n, kind, true);
            return true;
        } catch (IOException e) {
            synchronized (POOL) {
                failed = e;
                /* 地址通却登不进去，多半是车外同时登录的数量满了，过一会儿再来 */
                waitUntil[kind] = System.currentTimeMillis() + (n.reached() ? 60000 : 3000);
                POOL.notifyAll();
            }
            return false;
        }
    }

    /** 取一条连接：kind 0=上传 1=播放A 2=播放B。开不出新的就拿别的位置上备着的顶 */
    static QnxClient take(int kind) throws IOException {
        QnxClient c = pick(kind);
        synchronized (POOL) { lent[kind] = c; }
        return c;
    }

    private static QnxClient pick(int kind) throws IOException {
        QnxClient c;
        boolean fresh, tryNew;
        IOException why;
        synchronized (POOL) {
            long t0 = System.currentTimeMillis();
            while (pool[kind] == null) {
                long waited = System.currentTimeMillis() - t0;
                if (out(kind)) {
                    /* 松手马上又按：上一段正在收尾，连接这就还回来，喇叭也要等它放完才空得出来。
                       等了 3 秒还没还就不指望了，重新开三条 */
                    ExtStream.hurry = true;          // 多半是车外自检借走了，催它还
                    if (waited > 3000) { java.util.Arrays.fill(lent, null); warmup(); }
                } else if (warmThread == null || !warmThread.isAlive() || !missing(kind) || waited > 12500) {
                    break;
                }
                /* 预热正在跑：等自己这一条好了就走，别自己也去握手 */
                try { POOL.wait(50); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            c = pool[kind];
            pool[kind] = null;
            if (c != null) lent[kind] = c;
            fresh = System.currentTimeMillis() - okAt[kind] < FRESH_MS;
            tryNew = System.currentTimeMillis() >= waitUntil[kind];
            why = failed;
        }
        if (c != null) {
            if (fresh || ping(c)) return c;
            c.close();
        }
        if (tryNew) {
            QnxClient n = new QnxClient();
            try {
                n.connect();
                n.drainInput();
                return n;
            } catch (IOException e) { why = e; }
        }
        QnxClient s = spare();
        if (s == null) throw why;
        return s;
    }

    /** 车外同时登录的数量有限，实在开不出新的就从备着的里面拿一条；没有返回 null */
    static QnxClient spare() {
        long end = System.currentTimeMillis() + 2500;
        while (true) {
            QnxClient c = null;
            synchronized (POOL) {
                for (int k = 2; k >= 0 && c == null; k--) { c = pool[k]; pool[k] = null; }
                if (c == null) {
                    /* 预热线程可能正拿着它们探活，等它放回来 */
                    if (warmThread == null || !warmThread.isAlive() || System.currentTimeMillis() > end) return null;
                    try { POOL.wait(50); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
                    continue;
                }
            }
            if (ping(c)) return c;
            c.close();
        }
    }

    /** 还回池里，下次按下就不用再握手。状态脏的连接由调用方直接 close，不走这里 */
    static void giveBack(QnxClient c, int kind) { if (c != null) put(c, kind, false); }

    private static void put(QnxClient c, int kind, boolean verified) {
        synchronized (POOL) {
            if (lent[kind] == c) lent[kind] = null;
            if (pool[kind] == null && c.current()) {
                pool[kind] = c;
                okAt[kind] = verified ? System.currentTimeMillis() : 0;
                POOL.notifyAll();
                return;
            }
        }
        c.close();                    // 已经有一条备着了，或者通道地址改过
    }

    /** 探活：标记拆成 CTW""ARM，命令行回显里不会出现完整串，只认真实输出。
     *  超时压到 600ms：QNX 本地回环的 echo 正常几十毫秒就回，
     *  超时只代表连接真死了，没必要再等 1.2 秒拖慢起播。 */
    private static boolean ping(QnxClient c) {
        try {
            c.resetInput();
            c.sendLine("echo CTW\"\"ARM");
            boolean ok = c.waitFor("CTWARM", 600);
            c.resetInput();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    /** 单个分片的 PCM 字节数（16bit 单声道） */
    public static int chunkBytes() {
        return SAMPLE_RATE * CHUNK_MS / 1000 * 2;
    }

    /** 放歌、放长声音也借这条通道，它们另外有地方计时 */
    private final boolean counted;
    /** 声音是一小片一小片来的（手机） */
    private final boolean small;
    private volatile Flow flow;
    /** 低延迟用不了，小片先攒成大片 */
    private final Packets packets = new Packets() {
        @Override void send(byte[] b, int rate, boolean voice) throws IOException { piece(b, rate, voice); }
    };
    private int skipped, worstGap, pauses;
    private volatile boolean cancel;
    /** 放的是声浪，见 {@link Said#latest} */
    boolean latest;
    LiveTalk() { this(true, false); }
    LiveTalk(boolean counted) { this(counted, false); }
    LiveTalk(boolean counted, boolean small) { this.counted = counted; this.small = small; }

    private volatile QnxClient up;        // 上传 + 还原
    private volatile QnxClient pl;        // 播放连接 A（时间表模式：两条轮转）
    private volatile QnxClient pl2;       // 播放连接 B
    private volatile boolean seamless = false;   // 双播放连接时间表预启动是否生效
    /** 下一片应该「发出播放命令」的绝对时刻（收尾清理时用来估算最后一片播完的时刻） */
    private volatile long nextLaunchAt = 0;
    /**
     * 上一片播放命令**真正发出的时刻**与它的音频时长。
     *
     * 时间表按理想节奏推进，但分片会因上传抖动而晚到（实车实测晚 300~500ms）。
     * 一旦落后，原来「wait<0 就直接发、落后量原封不动传给下一片」会让后面连续
     * 几片都按「实际到达间隔」发出 —— 实测掉到 873ms，比音频 960ms 短 87ms，
     * 两个后台 wave 在 QNX 上叠着播，就是用户说的「紧贴着叠一下 / 重复」。
     * 这两个值给相邻命令间隔兜底，物理上杜绝重叠。
     */
    private volatile long lastLaunchAt = 0;
    private volatile int lastDurMs = 0;
    private volatile int plTurn = 0;
    private volatile BlockingQueue<Piece> ready;
    private volatile Thread playThread;
    private volatile boolean stopped = false;      // stop() 幂等保护
    private volatile boolean forceStop = false;    // 仅 join 超时后才强制中断播放线程
    /** 连接状态是否已被弄脏（dd 卡在 raw 模式等），脏了就丢弃，绝不复用 */
    private volatile boolean dirty = false;
    private volatile boolean twoLinks = false;
    private volatile int mode = MODE_LIVE_HEX;
    private volatile int seq = 0;
    /** 垫的低音在车外的位置，见 Outside；空 = 不垫。humAt = 从什么时候开始垫的，0 = 没在垫 */
    private volatile String hum;
    private volatile long humAt = 0;
    private volatile Sent sent;

    /** 一片声音真的发去放了 */
    interface Sent { void sent(byte[] pcm, long at); }
    void onSent(Sent s) { sent = s; }

    private volatile long startMs;
    private volatile long firstPlayMs = -1;
    private volatile long lastPushMs = 0;
    private volatile long lastPlayMs = 0;
    private volatile long sumPlayMs = 0;
    private volatile int playedCount = 0;

    /**
     * 建立会话。返回实际生效的编码模式。
     * 上传连接失败会抛 IOException，由调用方降级到批量链路。
     */
    public int start() throws IOException {
        startMs = System.currentTimeMillis();
        if (small && Flow.ok()) {
            Flow f = flow = new Flow(null);
            f.latest = latest;
            try { f.open(); Log.w(TAG, "低延迟喊话，准备用了 " + (System.currentTimeMillis() - startMs) + "ms"); return MODE_LIVE_HEX; }
            catch (IOException e) { flow = null; f.stop(true); }
        }
        return pieces();
    }

    private int pieces() throws IOException {
        long t0 = System.currentTimeMillis();

        warmup();
        up = take(0);
        long tUp = System.currentTimeMillis() - t0;
        if (up == null) throw new IOException("上传连接不可用");

        // 播放连接是「可选加速」：QNX telnetd 若不允许多连接，退回单连接串行
        try {
            pl = take(1);
            twoLinks = pl != null;
        } catch (Exception e) {
            Log.w(TAG, "播放连接不可用，改单连接串行: " + e.getMessage());
            pl = null;
            twoLinks = false;
        }
        // 第二条播放连接：无缝排程要用它轮转，让上一条 wave 还没退出时下一条就能发出去
        if (twoLinks) {
            try {
                pl2 = take(2);
                seamless = pl2 != null;
            } catch (Exception e) {
                Log.w(TAG, "第二条播放连接不可用，改逐片串行播放: " + e.getMessage());
                pl2 = null;
                seamless = false;
            }
        }
        long tAll = System.currentTimeMillis() - t0;
        Log.w(TAG, "连接就绪 上传=" + tUp + "ms 总=" + tAll + "ms"
                + (seamless ? " 无缝排程(2路播放)" : twoLinks ? " 双连接(逐片串行播放)" : " 单连接"));

        mode = (USE_FAST_ESCAPE && probeEscape()) ? MODE_LIVE_ESCAPE : MODE_LIVE_HEX;
        if (twoLinks) {
            ready = new ArrayBlockingQueue<Piece>(MAX_QUEUE + 2);
            playThread = new Thread(new Runnable() {
                @Override public void run() { playLoop(); }
            }, "cartalk-play");
            playThread.start();
        }
        Log.w(TAG, "实时会话建立 mode=" + (mode == MODE_LIVE_HEX ? "HEX" : "ESCAPE")
                + " 双连接=" + twoLinks + " chunk=" + CHUNK_MS + "ms/" + chunkBytes() + "B");
        return mode;
    }

    public int mode() { return mode; }
    public boolean twoLinks() { return twoLinks; }
    public int playedCount() { Flow f = flow; return f != null ? f.played() / 20 : playedCount; }
    public long firstPlayMs() { Flow f = flow; return f != null ? f.firstPlayMs() : firstPlayMs; }
    /** 低延迟的：从收到声音到车外响，大约多少毫秒；0 = 不是低延迟 */
    int lateness() { Flow f = flow; return f == null ? 0 : f.lateness(); }
    public long lastPushMs() { return lastPushMs; }

    /** 给状态栏看的实时量测摘要，改天调参全靠它 */
    public String stats() {
        return "上传" + lastPushMs + "ms · 起播"
                + (firstPlayMs < 0 ? "—" : firstPlayMs + "ms") + " · 已播" + playedCount + "片"
                + (twoLinks ? " · 双连接" : " · 单连接");
    }

    /**
     * 推送一个分片。双连接模式下只负责「上传 + 还原」，把序号交给播放线程后立即返回；
     * 单连接模式下就地播完再返回（由外层流水线自然串行）。
     */
    public void push(byte[] pcm) throws IOException {
        push(pcm, SAMPLE_RATE);
    }

    /**
     * 指定采样率推片。数据量是实时性的第一瓶颈：QNX 侧 awk 逐字符还原，
     * 16 kHz 一片 400ms 要还原 12844 字节（hex 25688 字符），8 kHz 只要一半。
     * 喊话用 8 kHz 已实车验证「很清晰」，所以留这个入口给上车后的调参。
     */
    public void push(byte[] pcm, int rate) throws IOException { push(pcm, rate, true); }

    /** @param voice 里面有人说话 */
    void push(byte[] pcm, int rate, boolean voice) throws IOException {
        if (!small) { piece(pcm, rate, voice); return; }
        Flow f = flow;
        if (f != null) {
            if (f.push(pcm, voice)) return;
            Log.w(TAG, "低延迟断了，改成一片一片放");
            flow = null;
            byte[] left = f.rest();
            f.stop(true);
            pieces();
            rouse(ExtPlayer.get().humReady());
            packets.put(left, rate, true);
        }
        packets.put(pcm, rate, voice);
    }

    /**
     * 重采样后每包可能差十几个采样。只取足一片的字节，多出来的留给下一片。
     * 只有一句话真的结束，才在末尾补到 48ms 的播放周期，不能每次向上补整整半秒。
     */
    abstract static class Packets {
        private final ByteArrayOutputStream acc = new ByteArrayOutputStream();
        private int hz = SAMPLE_RATE;
        private boolean voiced;

        abstract void send(byte[] pcm, int rate, boolean voice) throws IOException;

        void put(byte[] pcm, int rate, boolean voice) throws IOException {
            if (rate != hz) { flush(); hz = rate; }
            int size = hz * VOICE_MS / 1000 * 2;
            if (size < 2) throw new IOException("无效的采样率");
            for (int off = 0; off < pcm.length;) {
                int n = Math.min(size - acc.size(), pcm.length - off);
                acc.write(pcm, off, n);
                off += n;
                voiced |= voice;
                if (acc.size() == size) flush();
            }
        }

        void flush() throws IOException {
            if (acc.size() == 0) return;
            int block = Math.max(2, hz * 48 / 1000 * 2);
            byte[] pcm = acc.toByteArray();
            if (pcm.length % block != 0) pcm = Arrays.copyOf(pcm, ((pcm.length + block - 1) / block) * block);
            boolean v = voiced;
            acc.reset();
            voiced = false;
            send(pcm, hz, v);
        }
    }
    void flush() throws IOException { packets.flush(); }
    void gap() throws IOException { flush(); }

    private void piece(byte[] pcm, int rate, boolean voice) throws IOException {
        byte[] wav = WavUtil.pcmToWav(voice ? pcm : Outside.under(pcm, rate), rate);
        /* 编号只用到 99：三位数会让上传命令超过终端一行的上限。放过的片会随手删掉，不会撞名 */
        final int n = seq++ % 99 + 1;
        long t0 = System.currentTimeMillis();
        try {
            uploadChunk(wav, n);
        } catch (IOException e) {
            Log.w(TAG, "push[" + n + "] 失败，重建上传连接重发: " + e.getMessage());
            dirty = true;
            up.close();
            up = new QnxClient();
            up.connect();
            up.drainInput();
            uploadChunk(wav, n);
        }
        lastPushMs = System.currentTimeMillis() - t0;
        Log.w(TAG, "push[" + n + "] 上传+还原=" + lastPushMs + "ms / 分片=" + Math.round(pcm.length * 500.0 / rate) + "ms");

        if (twoLinks) {
            // 时长按真实字节数算：首片 480ms、后续 960ms 不同，排程全靠这个数推进
            int durMs = (int) Math.round(pcm.length / (double) (rate * 2) * 1000);
            Piece pc = new Piece(n, durMs, pcm, voice);
            while (!ready.offer(pc)) {
                Piece old = ready.poll();
                if (old != null && old.n > 0) skipped += old.durMs;
            }
        } else {
            playOn(up, new Piece(n, (int) Math.round(pcm.length / (double) (rate * 2) * 1000), pcm, voice));
        }
    }

    /**
     * 这一片要不要拦下来。上面各种情况都会自己关麦（见 AutoOff），这里是最后一道：
     * 不管哪里出了错，车外连着响到头了就不再放。放得出去的记上一笔，没人说话、也没多大声的不算。
     */
    private boolean full(Piece p) {
        if (!counted) return false;
        long now = Fuse.now();
        if (Fuse.heat(now) >= Fuse.MOST_MS) {
            Log.w(TAG, "play[" + p.n + "] 车外连着响太久，不放");
            return true;
        }
        if (heard(p.pcm)) Fuse.ring(p.durMs, now);
        return false;
    }

    /** 有 -38 dB 以上，车外听得见 */
    static boolean heard(byte[] pcm) {
        double s = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            s += (double) v * v;
        }
        return s > 412.0 * 412 * (pcm.length / 2);
    }

    /** 同上，已经拆成 16 位的（USB 声卡直出时用） */
    static boolean heard(short[] pcm) {
        double s = 0;
        for (short v : pcm) s += (double) v * v;
        return s > 412.0 * 412 * pcm.length;
    }

    /**
     * 马上有声音要放：车外安静了一阵的话，先垫着低音把喇叭叫醒。排给播放线程去做，马上返回。
     * @param file 那段低音在车外的位置（ExtPlayer.humReady），空 = 还没传好，不垫
     */
    void rouse(String file) {
        if (file == null || !seamless || Outside.awake()) return;
        hum = file;
        ready.offer(ROUSE);
    }

    private void wake() throws IOException {
        if (humAt > 0 || Outside.awake()) return;
        if ((plTurn & 1) != 0) plTurn++;             // 下一片也从这条连接发，才等得到低音那个进程退出
        String args = ChannelConfig.waveArgs();
        pl.resetInput();
        pl.sendLine(buildHum(args, hum));
        humAt = System.currentTimeMillis();
        Log.w(TAG, "先叫醒喇叭，要 " + Outside.wakeMs + "ms");
    }

    static String buildHum(String args, String file) {
        return "f=" + file + ";if [ -s $f ]; then /bin/wave " + args + " $f > /dev/null 2>&1 & W=$!; fi";
    }
    /** 垫的低音停掉，等它把喇叭空出来 */
    static final String END_HUM = "{ kill $W;wait $W;} 2>/dev/null";

    /**
     * 构造「一条命令串」：切 raw → dd 精确收字节 → awk 还原 → 恢复 tty → 输出完成标记。
     * 抽成 public static 是为了离线自检能做 sh -n 语法检查（见 test/OfflineCheck.java）。
     *
     * @param ddCount dd 的 count：HEX 模式是 hex 文本长度，ESCAPE 模式是还原后的 WAV 长度
     */
    public static String buildSetup(int ddCount, String remote, int n, boolean escapeMode) {
        String stty = "stty raw -echo -isig -icanon -icrnl -onlcr -osflow -opost -isflow; ";
        String tail = " 2>/dev/null; stty -icanon; echo CT\"\"OK_\"\"" + n;
        if (escapeMode) {
            return stty + "dd bs=1 count=" + ddCount + " of=" + remote + tail;
        }
        // 不让 dd 做接收：dd bs=1 是「每字节一次 read」，12989 字符实测要 650ms，
        // 而 400ms 分片只给 400ms 预算，必然追不上、车外断续。
        // 改成 awk 直接从 stdin 读行（内部按块缓冲，read 次数降到几十次），
        // 收到 CTEND 行就退出。hex 只含 0-9a-f 与换行，raw 模式下逐字节透明。
        String awk = "awk '/^CTEND$/{exit} {gsub(/[^0-9a-fA-F]/,\"\"); "
                   + "for(i=1;i<=length($0);i+=2) printf \"%c\", "
                   + "strtonum(\"0x\" substr($0,i,2))}' > " + remote;
        return stty + awk + "; stty -icanon; echo CT\"\"OK_\"\"" + n;
    }

    /** 数据流结束标记：awk 见到这一行就退出，不需要精确字节数 */
    public static final String HEXEND = QnxClient.HEX_END;

    /** 播放命令：播完即删该分片，再输出完成标记。参数见 ChannelConfig.waveArgs */
    public static String buildPlayCommand(int n) {
        String f = ChannelConfig.shareDir() + "live_" + n + ".wav";
        String args = ChannelConfig.waveArgs();
        return "/bin/wave " + args + " " + f + "; rm -f " + f
                + "; echo CT\"\"PLAY_\"\"" + n;
    }

    /**
     * 无缝排程用的播放命令：wave 放后台跑，命令立刻返回，方便预先下发下一条。
     * 输出全部丢弃，否则 wave 的 "Using card ..." 会混进 telnet 输入流。
     * 这里**不删文件**：wave 还在读它，删了虽然 Unix 语义上仍可读，
     * 但 NFS 上依赖 unlink 后继续读不划算，统一在收尾时清。
     */
    public static String buildPlayCommandBg(int n) {
        String f = ChannelConfig.shareDir() + "live_" + n + ".wav";
        String args = ChannelConfig.waveArgs();
        return "/bin/wave " + args + " " + f
                + " > /dev/null 2>&1 & echo CT\"\"PLAY_\"\"" + n;
    }

    public static String okMark(int n) { return "CTOK_" + n; }
    public static String playMark(int n) { return "CTPLAY_" + n; }

    /**
     * 无缝排程的时刻计算（纯函数，抽出来是为了离线自检能验证「相邻片不重叠」）。
     *
     * 规则只有一条：**相邻两条播放命令的间隔，不小于上一片的真实音频时长**。
     *   · 本片早到 → 等到「上一片发出时刻 + 上一片时长」再发（原时间表的作用）
     *   · 本片晚到 → 立即发，绝不补发一串，也不把落后量传给下一片
     * 这样两个后台 wave 不可能同时在播，也就不会有「紧贴着叠一下」的重复。
     *
     * @param lastSentAt 上一片命令真正发出的时刻（<=0 表示首片）
     * @param lastDurMs  上一片的真实音频时长（首片/后续片不同，不能用常量）
     * @param arriveAt   本片到达播放线程的时刻
     */
    public static long nextLaunchTime(long lastSentAt, int lastDurMs, long arriveAt) {
        if (lastSentAt <= 0) return arriveAt;
        long earliest = lastSentAt + lastDurMs;
        return arriveAt < earliest ? earliest : arriveAt;
    }

    /** 一条 shell 命令串起 stty/dd/awk/完成标记，App 写完数据只等这一个标记 */
    private void uploadChunk(byte[] wav, int n) throws IOException {
        long t0 = System.currentTimeMillis();
        String remote = ChannelConfig.shareDir() + "live_" + n + ".wav";
        boolean esc = mode == MODE_LIVE_ESCAPE;
        byte[] payload = esc ? escape(wav) : QnxClient.toHex(wav);
        String setup = buildSetup(esc ? wav.length : payload.length, remote, n, esc);
        String mark = okMark(n);

        up.resetInput();
        up.sendLine(setup);
        long t1 = System.currentTimeMillis();
        sleep(200);                              // 等 stty raw 生效、dd 启动

        // 分块 + 微节流：tty 输入队列有限，一次性灌入会丢字节（实车验证过）
        for (int i = 0; i < payload.length; i += 2048) {
            up.writeRaw(payload, i, Math.min(2048, payload.length - i));
            sleep(3);
        }
        byte[] pad = new byte[PAD];
        Arrays.fill(pad, (byte) 0x20);
        up.writeRaw(pad, 0, pad.length);
        up.writeRaw(new byte[]{'\n'}, 0, 1);
        // awk 靠这一行收尾，不用 count 精确对字节（空格行会被 gsub 清空，不产生输出）
        if (!esc) {
            byte[] endMark = (HEXEND + "\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            up.writeRaw(endMark, 0, endMark.length);
        }
        long t2 = System.currentTimeMillis();

        /* 正常几百毫秒就好；等到 3 秒还没好就是连接卡住了，早点重连少丢几句 */
        if (!up.waitFor(mark, Math.max(3000, payload.length / 10))) {
            dirty = true;
            throw new IOException("分片上传/还原超时 (mark=" + mark + ")");
        }
        long t3 = System.currentTimeMillis();
        up.resetInput();
        // 分段耗时：启动(命令下发+stty) / 写入 / 等 dd+awk 完成。调参只看得懂这行就够了。
        Log.w(TAG, "push[" + n + "] 启动=" + (t1 - t0) + "ms 写=" + (t2 - t1 - 200)
                + "ms 等标记=" + (t3 - t2) + "ms 共=" + (t3 - t0) + "ms/" + payload.length + "B");
    }

    /** 播放一个已就绪的分片，等到 wave 真正退出才返回 */
    private void playOn(QnxClient c, Piece p) throws IOException {
        if (full(p)) return;
        int n = p.n;
        String mark = playMark(n);
        if (firstPlayMs < 0) {
            firstPlayMs = System.currentTimeMillis() - startMs;
            Log.w(TAG, "首片起播延迟=" + firstPlayMs + "ms");
        }
        long t0 = System.currentTimeMillis();
        c.resetInput();
        c.sendLine(buildPlayCommand(n));
        if (!c.waitFor(mark, CHUNK_MS + 4000))
            throw new IOException("wave 播放超时 (mark=" + mark + ")");
        lastPlayMs = System.currentTimeMillis() - t0;
        sumPlayMs += lastPlayMs;
        playedCount++;
        // 这段音频只有 CHUNK_MS 长，多出来的就是 wave 启停设备的固定开销。
        // 只要 开销 > 0，播放就永远追不上推流，队列必然丢片 → 车外断续。
        Log.w(TAG, "play[" + n + "] wave占用=" + lastPlayMs + "ms / 音频=" + CHUNK_MS
                + "ms 开销=" + (lastPlayMs - CHUNK_MS) + "ms");
        c.resetInput();
    }

    private void playLoop() {
        // 只由队尾 END 哨兵结束，不能因为 stop() 置位就提前退出：
        // 否则松手前已入队的分片会被切掉，最后半句丢失。
        while (true) {
            Piece p;
            try { p = ready.poll(200, TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { break; }
            if (p == null) { if (forceStop) break; continue; }
            if (p.n < 0) break;                  // END 哨兵：前面已入队的片都发完了
            try {
                if (p == ROUSE) wake();
                else if (seamless) launch(p);
                else playOn(pl, p);
            } catch (Exception e) {
                Log.w(TAG, "播放[" + p.n + "] 失败: " + e.getMessage());
                try { recoverPlayLinks(); }
                catch (Exception ce) { Log.w(TAG, "播放连接重建失败，停止: " + ce.getMessage()); break; }
            }
        }
        if (humAt > 0) {                         // 一句话没说就松手了
            humAt = 0;
            try { pl.sendLine(END_HUM); } catch (IOException e) { dirty = true; }
        }
    }

    /**
     * 无缝排程：把播放命令按「上一片真实发出时刻 + 上一片音频时长」发出去，
     * 不在这里等 wave 退出。
     *
     * 为什么用「硬下限」而不是原来那样累加理想时间表：wave 每片有约 55ms 的固定
     * 启停开销，逐片串行时这段就是车外听到的空洞，所以两路连接轮流预下发。但
     * 分片会因上传抖动晚到 300~500ms，原逻辑 `wait<0` 就直接发、且把落后量
     * 原封不动累加到 nextLaunchAt —— 结果后面连续几片都按「实际到达间隔」发，
     * 实测 873ms 比音频 960ms 短 87ms，两个后台 wave 叠着播，听感就是「重复」。
     * 现在晚到就立即发、并按真实发出时刻重新锚定，落后量绝不传递。
     */
    private void launch(Piece p) throws IOException {
        long arriveAt = System.currentTimeMillis();
        long sendAt = nextLaunchTime(lastLaunchAt, lastDurMs, arriveAt);
        if (counted && !latest && p.voice && lastLaunchAt == 0) sendAt = Math.max(sendAt, arriveAt + CUSHION_MS);
        if (humAt > 0) sendAt = Math.max(sendAt, humAt + Outside.wakeMs);
        if (!p.voice && sendAt - arriveAt > (humAt > 0 ? 0 : LAG_MS)) {
            Log.w(TAG, "play[" + p.n + "] 没人说话，" + (humAt > 0 ? "喇叭也还没醒" : "已经落后 " + (sendAt - arriveAt) + "ms") + "，不放");
            return;
        }
        long wait = sendAt - System.currentTimeMillis();
        if (wait > 0) sleep(wait);
        if (cancel || full(p)) return;

        if (firstPlayMs < 0) {
            firstPlayMs = System.currentTimeMillis() - startMs;
            Log.w(TAG, "首片起播延迟=" + firstPlayMs + "ms");
        }
        QnxClient c = ((plTurn++ & 1) == 0) ? pl : pl2;
        c.resetInput();
        c.sendLine((humAt > 0 ? END_HUM + ";" : "") + buildPlayCommandBg(p.n));
        long sentAt = System.currentTimeMillis();
        humAt = 0;
        Outside.sounds(sentAt + p.durMs);
        Sent s = sent;
        if (s != null) s.sent(p.pcm, sentAt);
        long gap = lastLaunchAt > 0 ? sentAt - lastLaunchAt : 0;
        int prevDur = lastDurMs;
        boolean overlap = lastLaunchAt > 0 && gap < prevDur;
        if (lastLaunchAt > 0 && gap - prevDur > 30) {
            pauses++;
            worstGap = Math.max(worstGap, (int) (gap - prevDur));
        }
        lastLaunchAt = sentAt;
        lastDurMs = p.durMs;
        /* 按真实发出时刻重新锚定，任何落后/抖动都不累积到下一片 */
        nextLaunchAt = sentAt + p.durMs;
        playedCount++;
        lastPlayMs = p.durMs;
        sumPlayMs += p.durMs;
        Log.w(TAG, "play[" + p.n + "] 排程 音频=" + p.durMs + "ms 上片间隔=" + gap
                + "ms 下限=" + prevDur + "ms" + (overlap ? " 重叠!" : "")
                + " 连接=" + ((plTurn & 1) == 0 ? "B" : "A"));
    }

    /** 播放连接出错时重建两条，时间表同步复位 */
    private void recoverPlayLinks() throws IOException {
        nextLaunchAt = 0;
        lastLaunchAt = 0;          // 连接重建后重新起算，别拿旧时刻继续等
        lastDurMs = 0;
        humAt = 0;
        if (pl != null) pl.close();
        if (pl2 != null) pl2.close();
        QnxClient a = new QnxClient();
        a.connect();
        a.drainInput();
        pl = a;
        try {
            QnxClient b = new QnxClient();
            b.connect();
            b.drainInput();
            pl2 = b;
        } catch (Exception e) {
            Log.w(TAG, "第二条播放连接重建失败，降级为逐片串行: " + e.getMessage());
            seamless = false;
        }
    }

    /**
     * 结束会话。
     *
     * 还没播的：有人说话的照样播完（最多 LEFT_MS），没人说话的清掉，不拖时间。
     * 等待有上界，超时就中断播放线程——绝不能让页面卡在「正在收尾」。
     * 连接不关，还回池里给下一次按下复用。
     */
    public void stop() { stop(false); }

    /** @param drop 没播的都不要了 */
    synchronized void stop(boolean drop) {
        if (stopped) return;                     // pipelineLoop 与 finishSession 可能各调一次
        stopped = true;
        cancel = drop;
        Flow f = flow;
        if (f != null) { f.stop(drop); return; }
        if (!drop) try { flush(); } catch (IOException e) { Log.w(TAG, "最后一片没送出去: " + e.getMessage()); }
        if (playThread != null && ready != null) {
            java.util.ArrayDeque<Piece> left = new java.util.ArrayDeque<Piece>();
            int ms = 0;
            for (Piece x; (x = ready.poll()) != null; ) if (x.n > 0 && x.voice) { left.add(x); ms += x.durMs; }
            for (; ms > (drop ? 0 : LEFT_MS); ms -= left.poll().durMs) { }
            for (Piece x : left) ready.offer(x);
            ready.offer(END_PIECE);
            joinQuiet(playThread, CHUNK_MS + 4500L);
            if (playThread.isAlive()) { forceStop = true; playThread.interrupt(); }
        }
        // 无缝排程是「发出去就不管」，播放线程退出时后台 wave 可能还在响。
        // 等到时间表走完（最后一片的出声时刻 + 一点余量）再清理，别把结尾切掉。
        if (seamless && lastLaunchAt > 0) {
            long wait = (lastLaunchAt + lastDurMs + 260) - System.currentTimeMillis();
            if (wait > 0 && wait < 4000) sleep(wait);
        }
        try {
            if (up != null && !dirty) {
                String d = ChannelConfig.shareDir();
                up.resetInput();
                up.sendLine("rm -f " + d + "live_*.wav " + d + "live.hex; echo CT\"\"IDLE");
                sleep(120);                      // 让 shell 先吃掉这条命令再复用
                if (!up.waitFor(OK_IDLE, 600)) dirty = true;
                up.resetInput();
            }
        } catch (Exception ignore) { dirty = true; }

        if (dirty) {
            if (pl != null) pl.close();
            if (pl2 != null) pl2.close();
            if (up != null) up.close();
        } else {
            giveBack(pl, 1);
            giveBack(pl2, 2);
            giveBack(up, 0);
        }
        pl = null;
        pl2 = null;
        up = null;
        Log.w(TAG, "实时会话结束 推送=" + seq + " 播放=" + playedCount
                + " 平均播放=" + (playedCount > 0 ? sumPlayMs / playedCount : 0) + "ms"
                + " 首片起播=" + firstPlayMs + "ms 末片上传=" + lastPushMs + "ms"
                + " 排队丢失=" + skipped + "ms 间隔超时=" + pauses + "次 最长=" + worstGap + "ms"
                + (dirty ? " 连接已丢弃" : " 连接已归池"));
    }

    /**
     * 紧凑 telnet 转义（待实车验证）。
     * 0xFF 是 IAC 必须双写；标准 NVT 里裸 CR(0x0D) 也特殊，用 CR NUL 表示一个真实 CR。
     */
    private static byte[] escape(byte[] src) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(src.length + src.length / 4 + 16);
        for (byte b : src) {
            int v = b & 0xFF;
            if (v == 0xFF) { o.write(0xFF); o.write(0xFF); }
            else if (v == 0x0D) { o.write(0x0D); o.write(0x00); }
            else o.write(v);
        }
        return o.toByteArray();
    }

    /** ESCAPE 自检：上传 0x00~0xFF 的 1024 字节探针，比对 QNX 侧 cksum */
    private boolean probeEscape() {
        QnxClient t = new QnxClient();
        try {
            t.connect();
            t.drainInput();
            byte[] probe = new byte[1024];
            for (int i = 0; i < probe.length; i++) probe[i] = (byte) i;
            byte[] enc = escape(probe);
            String path = DIR + "ct_probe.bin";
            t.beginRaw(probe.length, path);
            t.writeRaw(enc, 0, enc.length);
            t.endRaw(800);
            long actual = t.remoteCksum(path);
            long expected = QnxClient.posixCksum(probe);
            Log.w(TAG, "ESCAPE 探针 期望=" + expected + " 实际=" + actual);
            t.sendLine("rm -f " + path);
            return actual == expected;
        } catch (Exception e) {
            Log.w(TAG, "ESCAPE 探针失败，保持 HEX: " + e.getMessage());
            return false;
        } finally {
            t.close();       // 探针若让 dd 卡住，这个连接直接丢弃，不影响主链路
        }
    }

    private static void joinQuiet(Thread t, long ms) {
        if (t == null) return;
        try { t.join(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
