package com.car.talk;

/**
 * 车外喇叭的保险丝。
 *
 * 那个喇叭是放提示音用的，一直响会发热、烧坏。循环播放、倒车和转向的提示、一直开着的麦克风都没有尽头，
 * 只要停的那个信号丢了（手指松开没收到、转向灯的信号卡住了、手机和喇叭离得太近绕成一圈），就会没人管地响下去。
 *
 * 所以往车外送的声音都在这里记一笔：响一秒记一秒，安静两秒抵掉一秒。不问是谁放的，记满了就停：
 *   没有尽头的   响到 1 分钟就停，要人再点一次；
 *   有头有尾的   让它放完；放不下了就先不放，说清楚还要歇几秒。
 * 放歌不记在这里，它有自己的时长（见 MusicEngine）。
 *
 * 只做计算，时间都从外面传进来，可以单独测试。
 */
final class Fuse {
    /** 没有尽头的声音，从头一声算起这么久就停，中间的停顿也算 */
    static int LOOP_MS = 60000;
    /** 加上有头有尾的，最多连着响这么久 */
    static int MOST_MS = 90000;
    /** 场景音一直重复的：头这么久一遍接一遍，之后放一遍、歇两遍的工夫 */
    static int FULL_MS = 20000;
    /**
     * 场景音没有人在按，信号卡住了也没有人知道，所以管得最严：
     * 一段声音最长放这么久（自己选了一首歌也一样）；倒车时重复到这么久；转向灯、安全带重复到这么久。
     */
    static int ONE_MS = 20000, REVERSE_MS = 90000, REPEAT_MS = 20000;
    /** 响一秒，要安静这么多秒才抵得掉 */
    private static final int REST = 2;

    static final String HOT = "车外喇叭连续响太久，已停止";

    private static double heat;
    /** 算到了哪一刻；要响到哪一刻 */
    private static long at, until;

    private Fuse() {}

    /** 只会往前走的钟。车机联网、收到卫星后会改系统时间，拿那个计时，该关的可能永远不关 */
    static long now() { return System.nanoTime() / 1000000; }

    /** 从现在起车外要响 ms 毫秒。接着上一段放的，取晚停的那个 */
    static synchronized void ring(long ms, long now) {
        settle(now);
        until = Math.max(until, now + ms);
    }

    /** 同一路 PCM 先后播放。声卡可能一次收下好几块，把它们排在这一路的队尾。
     *  只把队尾交给总保险丝，两路同时响仍然只算一遍。每次打开音轨用一个。 */
    static final class Stream {
        private long end;

        void ring(int ms, long now) {
            end = Math.max(end, now) + ms;
            Fuse.ring(end - now, now);
        }
    }

    /** 车外停了，后面没响的不算 */
    static synchronized void quiet(long now) {
        settle(now);
        until = Math.min(until, now);
    }

    /** 现在记着多少毫秒 */
    static synchronized long heat(long now) {
        settle(now);
        return Math.round(heat);
    }

    /** 还要歇多少毫秒，才放得下 ms 这么长的一段。0 = 现在就能放。比 LOOP_MS 还长的，歇够了让它开始，放到 MOST_MS 再停 */
    static long rest(long ms, long now) { return Math.max(0, heat(now) + Math.min(ms, LOOP_MS) - MOST_MS) * REST; }

    /** 开着麦克风、不知道要说多久的：还要歇多少毫秒才让开。0 = 现在就能开 */
    static long restOpen(long now) { return Math.max(0, heat(now) - LOOP_MS / 2) * REST; }

    private static void settle(long now) {
        if (now <= at) return;
        long loud = Math.max(0, Math.min(now, until) - at);
        heat = Math.max(0, heat + loud - (now - at - loud) / (double) REST);
        at = now;
    }

    /**
     * 循环播放，这一遍放完了，隔多久放下一遍。-1 = 响得够久，不再放了。
     * @param most 场景音最多重复到多久；0 = 不是场景音，照 LOOP_MS
     * @param rang 一共响了多久，不算停顿
     * @param past 从头一遍开始响到现在多久
     * @param dur  一遍多长
     * @param gap  本来隔多久
     */
    static long gap(long most, long rang, long past, long dur, long gap) {
        if (most <= 0) return past + gap + dur > LOOP_MS ? -1 : gap;
        long g = sceneGap(rang, dur, gap);
        return past + g + dur > most ? -1 : g;
    }

    /** 双闪有新读数时可继续重复。跟倒车一样，累计响够 20 秒以后每遍歇足两遍，不再积热。 */
    static long sceneGap(long rang, long dur, long gap) {
        return rang < FULL_MS ? gap : Math.max(gap, dur * REST);
    }

    /** 说给人听的：要歇几秒 */
    static String later(long ms) { return "车外喇叭连续响太久，请 " + (ms + 999) / 1000 + " 秒后再放"; }

    /** 测试用：从头记起 */
    static synchronized void reset() { heat = 0; at = until = 0; }
}
