package com.car.talk;

/** 原车和 USB 车外放歌共用一只钟。短暂停顿算在连续播放里，歇满两分钟才重新计时。
 *  由播放控制线程更新，QNX 连接就绪时也会查询剩余冷却时间。时间取自 Fuse.now()。 */
final class MusicLimit {
    static final int MOST_MS = 30 * 60000, REST_MS = 2 * 60000;
    private long began = -1, stopped = -1;

    /** 开始或继续之前，还要等多久。反复点播放不会推迟解禁。 */
    synchronized long rest(long now) {
        if (stopped < 0 || now - began < MOST_MS) return 0;
        return Math.max(0, stopped + REST_MS - now);
    }

    /** 真正开始外放时调用，返回这一轮还能放多久。换歌、换通道都接着算。 */
    synchronized long start(long now) {
        if (began < 0 || stopped >= 0 && now - stopped >= REST_MS) began = now;
        stopped = -1;
        return Math.max(0, began + MOST_MS - now);
    }

    synchronized void stop(long now) {
        if (began >= 0 && stopped < 0) stopped = now;
    }
}
