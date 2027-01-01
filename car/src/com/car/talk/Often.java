package com.car.talk;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景音是不是响得太勤。信号认错了、接触不好时会来回跳，跳一下响一下，没完没了。两道关：
 *   同一个场景，5 分钟里响到 12 次（转向、挂挡的 20 次）就先不响，头一次歇 10 分钟，再犯歇得更久；
 *   所有场景加起来，10 分钟里最多响 3 分钟。在设置里改了车外喇叭的累计上限，这里跟着变。
 * 人不会这样开关门。只做计算，时间都从外面传进来，可以单独测试。
 */
final class Often {
    static final int TIMES = 12, BUSY = 20, WITHIN_MS = 300000;
    static final int SUM_WITHIN_MS = 600000;
    /** 所有场景加起来，10 分钟里最多响多久，0 = 不限 */
    volatile long most = Fuse.SUM_MS;
    /** 开着车本来就会常常响的 */
    private static final List<String> MOVING = Arrays.asList("left", "right", "reverse", "drive", "park", "neutral");
    /** 头一次歇 10 分钟，再犯 1 小时，还犯 6 小时 */
    private static final long[] MUTE_MS = {600000, 3600000, 21600000};

    private final Map<String, ArrayDeque<Long>> rang = new HashMap<String, ArrayDeque<Long>>();
    private final Map<String, Long> until = new HashMap<String, Long>();
    private final Map<String, Integer> caught = new HashMap<String, Integer>();
    /** 响过的每一段：{什么时候, 多久} */
    private final ArrayDeque<long[]> loud = new ArrayDeque<long[]>();
    private boolean full;

    /** 又要响了。@return 空 = 可以响；「-」= 还在歇着，不用再说一遍；别的是为什么先不响，要告诉人 */
    synchronized String ring(String key, long now) {
        Long u = until.get(key);
        if (u != null) {
            if (now < u) return "-";
            until.remove(key);
        }
        long all = most;
        if (all > 0 && sum(now) >= all) {
            boolean told = full;
            full = true;
            return told ? "-" : "所有场景音 10 分钟内共响了 " + Fuse.span(all);
        }
        full = false;
        ArrayDeque<Long> l = rang.get(key);
        if (l == null) rang.put(key, l = new ArrayDeque<Long>());
        while (!l.isEmpty() && now - l.peek() > WITHIN_MS) l.poll();
        int most = MOVING.contains(key) ? BUSY : TIMES;
        if (l.size() < most) { l.add(now); return ""; }
        l.clear();
        int n = caught.containsKey(key) ? caught.get(key) : 0;
        caught.put(key, n + 1);
        long rest = MUTE_MS[Math.min(n, MUTE_MS.length - 1)];
        until.put(key, now + rest);
        return "5 分钟内响了 " + most + " 次，暂停 " + (rest < 3600000 ? rest / 60000 + " 分钟" : rest / 3600000 + " 小时");
    }

    /** 刚才在车外响了这么久 */
    synchronized void loud(long ms, long now) { if (ms > 0) loud.add(new long[]{now, ms}); }

    private long sum(long now) {
        while (!loud.isEmpty() && now - loud.peek()[0] > SUM_WITHIN_MS) loud.poll();
        long s = 0;
        for (long[] x : loud) s += x[1];
        return s;
    }

    /** 重新打开了这个场景，或者重新识别过信号：从头数 */
    synchronized void clear(String key) { rang.remove(key); until.remove(key); caught.remove(key); }
    synchronized void clear() { rang.clear(); until.clear(); caught.clear(); }
}
