package com.car.talk;

import com.car.talk.link.Log;

import java.io.IOException;

/**
 * 没在放歌时的低延迟：一段空的声音在车外一直放着，说的话、唱的歌现写进去（见 {@link ExtStream#live}）。
 * 半秒左右就响，一句话中间没有接缝。安静了几秒就停下来，把喇叭让出去；再有声音，叫醒喇叭接着放。
 */
final class Flow implements ExtStream.Voice {
    private static final String TAG = "Flow";
    /** 一段最多放这么久，快到头了趁停顿换一段；安静这么久就停 */
    private static final int LONG_MS = 100000, REST_MS = 6000;
    private static final int BLK = QnxClient.BLOCK;

    /** 说的话从 {@link #push} 来；唱歌的从这里取 */
    private final ExtStream.Voice from;
    private final Said said = new Said();
    private final Fuse.Stream sound = new Fuse.Stream(Fuse.CAR);
    private final long born = System.currentTimeMillis();
    private volatile ExtStream s;
    private volatile boolean over;
    private volatile IOException bad;
    private volatile long spoke = born, ends, first = -1;
    private volatile int blocks;
    /** 开始放的时候喇叭歇着，前面先垫一段低音 */
    private volatile boolean asleep;
    private boolean hot;
    /** 声浪：一直响，晚了就跳到最新的 */
    boolean latest;
    private Thread keeper;

    /** @param from 声音从哪来；空 = 用 push 送 */
    Flow(ExtStream.Voice from) { this.from = from; }

    static boolean ok() { Integer f = ExtStream.flow; return f != null && f > 0; }

    /** 开始放。@throws IOException 这台车现在用不了，改用一片一片的 */
    void open() throws IOException {
        keeper = new Thread(new Runnable() { @Override public void run() { keep(); } }, "flow");
        keeper.start();
        for (ExtStream x; ((x = s) == null || x.launchAt() == 0) && bad == null && !over; ) sleep(2);
        if (bad != null) throw bad;
    }

    /** 提前备一段空的，按下去马上能放。没人用喇叭的时候叫 */
    static void prepare(QnxClient w) { if (ok()) ExtStream.prepare(w, LONG_MS); }

    static boolean prepared() { return !ok() || ExtStream.prepared(LONG_MS); }

    /** @return false = 坏了，放不了 */
    boolean push(byte[] pcm, boolean voice) {
        if (bad != null || over) return false;
        if (voice) spoke = System.currentTimeMillis();
        if (s == null && !voice) return true;
        if (latest) said.latest(pcm, System.currentTimeMillis()); else said.put(pcm, voice, System.currentTimeMillis());
        return true;
    }

    /** 第一句话开始响，离打开过了多少毫秒；-1 = 还没响 */
    long firstPlayMs() { return first < 0 || System.currentTimeMillis() < first ? -1 : first - born; }
    /** 坏了以后，还没放的 */
    byte[] rest() { return said.rest(); }
    /** 放了几块有声音的 */
    int played() { return blocks; }
    /** 从话筒到车外响，这一头占多少毫秒 */
    int lateness() { ExtStream x = s; return x == null ? 0 : x.lateness() + said.ms(); }

    private boolean want() { return said.ms() > 0 || from != null && from.on() || System.currentTimeMillis() - spoke < REST_MS; }

    private void keep() {
        int fails = 0;
        long check = 0;
        while (!over) {
            ExtStream x = s;
            if (x == null) {
                if (!want()) { sleep(10); continue; }
                asleep = !Outside.awake();
                x = ExtStream.blank(LONG_MS);
                try {
                    x.live(this);
                    x.open();
                    s = x;
                    if (!over) x.launch();
                    if (over) { s = null; x.stop(); return; }
                    check = System.currentTimeMillis() + 2000;
                } catch (IOException e) {
                    s = null;
                    x.stop();
                    Log.w(TAG, "低延迟没放起来: " + e.getMessage());
                    if (++fails >= 2) { bad = e; return; }
                }
                continue;
            }
            sleep(20);
            long now = System.currentTimeMillis();
            boolean dead = !x.quick();
            if (!dead && now > check) { check = now + 2000; dead = !x.checkAlive(); }
            if (dead && ++fails >= 3) { bad = new IOException("车外播放中断"); s = null; x.stop(); return; }
            if (now - x.launchAt() > 30000) fails = 0;
            int left = x.leftMs();
            if (dead || left < 1500 || left < LONG_MS / 2 && !said.on() && (from == null || !from.on()) && now - spoke > 1000 || !want()) {
                s = null;
                x.stop();
            }
        }
    }

    @Override public boolean on() { return true; }
    @Override public boolean duck() { return false; }

    @Override public byte[] next(long heard) {
        ExtStream x = s;
        if (x == null || asleep && heard < x.launchAt() + Outside.wakeMs) return null;      // 喇叭还没醒，放了也听不见
        long now = System.currentTimeMillis();
        byte[] b = from != null ? from.on() ? from.next(heard) : null : said.take(BLK, now);
        if (b == null || !LiveTalk.heard(b)) return b;
        long t = Fuse.now();
        if (Fuse.CAR.blocked(t)) {
            if (!hot) Log.w(TAG, "车外响得太多，不放");
            hot = true;
            return null;
        }
        hot = false;
        sound.ring(ExtStream.BLK_MS, t);
        spoke = now;
        ends = heard + ExtStream.BLK_MS;
        if (first < 0) first = heard;
        blocks++;
        return b;
    }

    /** @param drop 还没放的不要了 */
    void stop(boolean drop) {
        long end = System.currentTimeMillis() + 4000;
        if (!drop) while (bad == null && System.currentTimeMillis() < end && (said.on() || System.currentTimeMillis() < ends + 300)) sleep(10);
        over = true;
        if (keeper != null && keeper != Thread.currentThread()) try { keeper.join(6000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        ExtStream x = s;
        s = null;
        if (x != null) x.stop();
        Log.w(TAG, "低延迟喊话结束 有声音的 " + blocks * ExtStream.BLK_MS + "ms，等待补包 " + said.cuts() + " 次，第一句 " + (first < 0 ? "没有" : first - born + "ms"));
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
