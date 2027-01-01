package com.car.talk;

import java.util.ArrayDeque;

/**
 * 车外喇叭的保险丝。
 *
 * 那个喇叭是放提示音用的，一直响会发热、烧坏。循环播放、倒车和转向的提示、一直开着的麦克风都没有尽头，
 * 只要停的那个信号丢了（手指松开没收到、转向灯的信号卡住了、手机和喇叭离得太近绕成一圈），就会没人管地响下去。
 *
 * 所以往车外送的声音都在这里记一笔，不问是谁放的。两道上限，记满就停：
 *   连续响    响一秒记一秒，安静两秒抵掉一秒，安静满 2 分钟清零。默认 30 秒；
 *   累计响    任意 10 分钟里加起来。默认 3 分钟。
 * 停了以后，有头有尾的放得下就能再放；开着就不管的（一直开着的麦克风、声浪、放歌）要多歇一会儿，不然一开又停。
 *
 * 原车喇叭用 {@link #CAR}，上限可以在设置里改。接 USB 声卡的，响的是车主自己装的喇叭，用 {@link #USB}，上限固定。
 * 只做计算，时间都从外面传进来，可以单独测试。
 */
final class Fuse {
    /** 原车喇叭的默认上限：连续响、10 分钟内累计响 */
    static final int MOST_MS = 30000, SUM_MS = 180000;
    /** 累计是看多长一段时间；安静多久就从头记 */
    static final int WITHIN_MS = 600000, COOL_MS = 120000;
    /** 场景音一直重复的：头这么久一遍接一遍，之后放一遍、歇两遍的工夫 */
    static int FULL_MS = 20000;
    /**
     * 场景音没有人在按，信号卡住了也没有人知道，所以另外管着：
     * 一段声音最长放这么久（自己选了一首歌也一样）；倒车、双闪和转向、安全带各重复到这么久。
     */
    static int ONE_MS = 20000, REVERSE_MS = 90000, BLINK_MS = 180000, REPEAT_MS = 20000;
    /** 响一秒，要安静这么多秒才抵得掉 */
    private static final int REST = 2;
    /** 开着就不管的，至少还能响这么久才让开 */
    private static final int OPEN_MS = 5000;
    /** 正好这么长的一段要放得完，不算响到头 */
    private static final int SLACK_MS = 200;
    /** 最底下那一层的关口放宽这么多：平常由上面的先停，这里只防上面的出错 */
    private static final int LAST_MS = 3000;

    static final Fuse CAR = new Fuse(MOST_MS, MOST_MS, SUM_MS, true), USB = new Fuse(60000, 90000, 0, false);

    interface Clock { long ms(); }
    /** 正式用的是车机睡着时也走的钟，见 {@link App} */
    static volatile Clock clock = new Clock() { @Override public long ms() { return System.nanoTime() / 1000000; } };
    /** 只会往前走的钟。车机联网、收到卫星后会改系统时间，拿那个计时，该关的可能永远不关 */
    static long now() { return clock.ms(); }

    /** 上限能在设置里改 */
    private final boolean mine;
    /** 没有尽头的声音，连着响到这么久就停；有头有尾的也算上，最多连着响这么久；10 分钟内加起来最多这么久，0 = 不限 */
    private long loop, most, sum;
    private double heat;
    /** 算到了哪一刻；正在响的这一段从哪一刻到哪一刻 */
    private long at, from, until;
    /** 响过的每一段 {从, 到}，只留 10 分钟内的 */
    private final ArrayDeque<long[]> rang = new ArrayDeque<long[]>();
    /** 响到过头，还没歇够：连续的、累计的 */
    private boolean hot, crowded;

    private Fuse(long loop, long most, long sum, boolean mine) {
        this.loop = loop;
        this.most = most;
        this.sum = sum;
        this.mine = mine;
    }

    /** 改上限，正在响的马上照新的来。@param most 最多连续响多少毫秒 @param sum 10 分钟内最多响多少毫秒，0 = 不限 */
    synchronized void limit(long most, long sum) {
        loop = this.most = most;
        this.sum = sum;
        hot = crowded = false;
    }
    synchronized long most() { return most; }
    synchronized long sum() { return sum; }
    /** 没有尽头的声音最多连着响多久 */
    synchronized long loop() { return loop; }

    // ---------------------------------------------------------------- 记

    /** 从现在起车外要响 ms 毫秒。接着上一段放的，取晚停的那个 */
    void ring(long ms, long now) { ring(ms, now, now); }

    /** @param start 从哪一刻开始响，可以是过一会儿：前面垫的那段低音不算在响 */
    synchronized void ring(long ms, long start, long now) {
        settle(now);
        start = Math.max(start, now);
        if (until <= now) { from = start; until = start + ms; }
        else { from = Math.min(from, start); until = Math.max(until, start + ms); }
    }

    /** 同一路 PCM 先后播放。一下子收到好几块的，把它们排在这一路的队尾。
     *  只把队尾交给总保险丝，两路同时响仍然只算一遍。每次打开音轨用一个。 */
    static final class Stream {
        private final Fuse fuse;
        private long end;

        Stream(Fuse f) { fuse = f; }

        void ring(int ms, long now) {
            end = Math.max(end, now) + ms;
            fuse.ring(end - now, now);
        }
    }

    /** 车外停了，后面没响的不算 */
    synchronized void quiet(long now) {
        settle(now);
        until = Math.min(until, now);
    }

    private void settle(long now) {
        if (now <= at) return;
        long a = Math.min(now, Math.max(at, from)), b = Math.max(a, Math.min(now, until));
        heat = Math.max(0, heat - (a - at) / (double) REST) + b - a;
        heat = Math.max(0, heat - (now - b) / (double) REST);
        if (b > a) {
            long[] x = rang.peekLast();
            if (x != null && x[1] == a) x[1] = b; else rang.add(new long[]{a, b});
        }
        at = now;
        if (silent(now) >= COOL_MS) heat = 0;
        while (!rang.isEmpty() && rang.peek()[1] <= now - WITHIN_MS) rang.poll();
        hot = heat >= loop || hot && heat > loop / 2;
        long u = used(now);
        crowded = sum > 0 && (u >= sum || crowded && u > sum - sum / 3);
    }

    /** 安静了多久 */
    private long silent(long now) { return rang.isEmpty() ? COOL_MS : now - rang.peekLast()[1]; }

    /** 最近 10 分钟内加起来响了多久 */
    private long used(long now) {
        long n = 0;
        for (long[] x : rang) n += x[1] - Math.max(x[0], now - WITHIN_MS);
        return n;
    }

    /** 现在连续响了多少毫秒 */
    synchronized long heat(long now) {
        settle(now);
        return Math.round(heat);
    }
    /** 最近 10 分钟内响了多少毫秒 */
    synchronized long total(long now) {
        settle(now);
        return used(now);
    }

    // ---------------------------------------------------------------- 能不能放

    /** 一段声音要腾出多少：放得完的，要放得完；本来就放不完的，有三分之二就让它开始，响到头再停 */
    private static long need(long ms, long cap) { return ms <= cap ? ms : cap * 2 / 3; }

    /** 还要安静多久，连续响的才降到 to */
    private long cool(long to, long now) { return heat <= to ? 0 : Math.min((long) Math.ceil((heat - to) * REST), COOL_MS - silent(now)); }

    /** 还要等多久，10 分钟内的才腾得出 ms 这么多 */
    private long room(long ms, long now) {
        long over = sum <= 0 ? 0 : used(now) + ms - sum;
        if (over <= 0) return 0;
        for (long[] x : rang) {
            long a = Math.max(x[0], now - WITHIN_MS);
            if (over <= x[1] - a) return a + over + WITHIN_MS - now;
            over -= x[1] - a;
        }
        return WITHIN_MS;
    }

    /** 还要歇多少毫秒，才放得下 ms 这么长的一段。0 = 现在就能放 */
    synchronized long rest(long ms, long now) {
        settle(now);
        return Math.max(cool(most - need(ms, most), now), room(need(ms, sum), now));
    }
    /** 放不下 ms 这么长的一段：为什么、要等多久，给人看的。空 = 放得下 */
    synchronized String refuse(long ms, long now) {
        settle(now);
        return later(cool(most - need(ms, most), now), room(need(ms, sum), now));
    }

    /** 开着就不管的（一直开着的麦克风、声浪、放歌）：还要歇多少毫秒才让开。响到过头的，要歇到一半 */
    synchronized long restOpen(long now) {
        settle(now);
        return Math.max(coolOpen(now), roomOpen(now));
    }
    synchronized String refuseOpen(long now) {
        settle(now);
        return later(coolOpen(now), roomOpen(now));
    }
    private long coolOpen(long now) { return cool(hot ? loop / 2 : loop - OPEN_MS, now); }
    private long roomOpen(long now) { return room(crowded ? sum / 3 : OPEN_MS, now); }

    private String later(long cool, long room) {
        long ms = Math.max(cool, room);
        if (ms <= 0) return "";
        return (room > cool ? "车外喇叭 10 分钟内最多响 " + span(sum) : "车外喇叭连续响太久") + "，请 " + (ms < 100000 ? (ms + 999) / 1000 + " 秒" : (ms + 59999) / 60000 + " 分钟") + "后再放";
    }

    // ---------------------------------------------------------------- 响到头了没有

    /** 响到头了就是为什么停，直接给人看；空 = 还能响 */
    synchronized String full(long now) { return full(most, SLACK_MS, now); }
    /** 同上，没有尽头的声音用 */
    synchronized String fullOpen(long now) { return full(loop, SLACK_MS, now); }
    /** 最后一道：不管上面哪里出了错，到这里就不再往外送 */
    synchronized boolean blocked(long now) { return full(most, LAST_MS, now).length() > 0; }

    private String full(long cap, int slack, long now) {
        settle(now);
        return heat >= cap + slack ? stop(false) : sum > 0 && used(now) >= sum + slack ? stop(true) : "";
    }

    /** 后面几遍放不下了，为什么停 */
    synchronized String why(long ms, long now) {
        settle(now);
        return stop(room(need(ms, sum), now) > cool(most - need(ms, most), now));
    }

    private String stop(boolean crowd) {
        return (crowd ? "车外喇叭 10 分钟内已响 " + span(sum) : mine ? "车外喇叭已连续响 " + span(most) : "车外喇叭连续响太久") + STOP + hint();
    }
    private static final String STOP = "，自动停止";
    /** 上限能改的，说一声在哪改 */
    String hint() { return mine ? "。上限可在车机「设置 → 车外喇叭」调整" : ""; }
    /** 停的是麦克风 */
    static String mic(String why) { return why.replace(STOP, "，麦克风已关闭"); }
    /** 这句话说的是响到头了 */
    static boolean told(String s) { return s.startsWith("车外喇叭") && (s.contains(STOP) || s.contains("，麦克风已关闭")); }

    /** 30 秒、3 分钟 */
    static String span(long ms) { return ms >= 60000 && ms % 60000 == 0 ? ms / 60000 + " 分钟" : (ms + 999) / 1000 + " 秒"; }

    // ---------------------------------------------------------------- 循环播放

    /**
     * 循环播放，这一遍放完了，隔多久放下一遍。-1 = 响得够久，不再放了。
     * @param cap  场景音最多重复到多久；0 = 不是场景音，照连续响的上限
     * @param rang 一共响了多久，不算停顿
     * @param past 从头一遍开始响到现在多久
     * @param dur  一遍多长
     * @param gap  本来隔多久
     */
    synchronized long gap(long cap, long rang, long past, long dur, long gap) {
        long g = cap > 0 ? sceneGap(rang, dur, gap) : gap;
        return past + g + dur > (cap > 0 ? cap : loop) ? -1 : g;
    }

    /** 循环的停了，说给人听的 */
    synchronized String looped() { return "已循环 " + span(loop) + STOP + hint(); }

    /** 倒车、双闪和转向累计响够 20 秒以后，每遍歇足两遍，不再积热 */
    static long sceneGap(long rang, long dur, long gap) {
        return rang < FULL_MS ? gap : Math.max(gap, dur * REST);
    }

    /** 测试用：从头记起，上限不动 */
    synchronized void reset() {
        heat = 0;
        at = from = until = 0;
        rang.clear();
        hot = crowded = false;
    }
}
