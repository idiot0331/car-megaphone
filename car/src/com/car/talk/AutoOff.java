package com.car.talk;

/**
 * 麦克风开着的时候，什么情况要自己关掉；关掉以后，录到的那段还播不播。只做判断，可以单独测试。
 *
 * 正常都是人来关：松手、再点一下。这里管的是人没关成的：松手的信号丢了、点开以后忘了、
 * 车里放着广播一直有声音、跟着唱的歌早就停了。原则是宁可少播一段，也不能没人管地一直响。
 */
final class AutoOff {
    /** 按住说，松手停 / 点一下开着，再点一下关 / 跟着歌唱 */
    static final int HOLD = 0, LATCH = 1, SING = 2;

    /** 没到时候 / 停下来不说了，当作松手 / 按键早就不报「还按着」了，当作松手 / 一直没人说话 / 到时长上限 / 车外响太久 / 跟着唱的歌没了 */
    static final int NO = 0, PAUSE = 1, LOST = 2, IDLE = 3, LONG = 4, HOT = 5, NOSONG = 6;
    /** 写进运行记录的 */
    static final String[] NAMES = {"", "停下来不说了，松手收不到", "按键早就松开了", "一直没人说话", "到时长上限", "车外响太久", "歌停了"};

    /** 按住说、点一下开着、跟着歌唱，最多各开多久 */
    static final long[] MOST_MS = {60000, 600000, 1800000};
    /** 先录后播的，最多录多久 */
    static final long TAKE_MS = Spoken.MOST_MS;
    /** 点一下开着的，这么久没人说话就关 */
    static final long IDLE_MS = 25000;
    /** 歌停了这么久，才算真的没在放：换歌中间会空一下 */
    private static final long SONG_MS = 5000;

    /** 方向盘键按着的时候大约每 80 毫秒报一次。这么久没报，就不敢说还按着 */
    private static final long BEAT_MS = 1200;
    /** 这么久没报，就是松开了，只是松开那一下没收到。留得宽一点：说不定有的车按久了就不报了，人还在说 */
    private static final long GONE_MS = 8000;
    /** 分不清还按没按着：安静这么久就当说完了。本来收得到松手的，多等一会儿 */
    private static final long STILL_MS = 1600, STILL_SURE_MS = 6000;

    /** 会从「按住」变成「点一下开着」 */
    volatile int kind;
    final long down;
    private final boolean defer, key, sure;
    private volatile long loudAt, beatAt, songAt;
    private volatile int beats;
    /** 车外响到头了，为什么，见 Fuse */
    private volatile String hot = "";

    /**
     * @param key  方向盘键按的
     * @param sure 按下的时候，松手收得到
     */
    AutoOff(int kind, boolean defer, boolean key, boolean sure, long now) {
        this.kind = kind;
        this.defer = defer;
        this.key = key;
        this.sure = sure;
        down = loudAt = now;
    }

    /** 听到有人说话 */
    void loud(long now) { loudAt = now; }
    /** 多久没人说话了 */
    long still(long now) { return now - loudAt; }

    /** 方向盘键报了一次「还按着」 */
    void beat(long now) { beatAt = now; beats++; }

    long most() { return defer ? TAKE_MS : MOST_MS[kind]; }

    /**
     * 隔一会儿来看一次。
     * @param piece 刚听完一小片（0.5～1 秒）。只有这时候才判断「停下来不说了」，不然正说着的这一片还没算进来
     * @param song  车外正在放歌
     * @param full  车外喇叭响到头了就是为什么，空 = 还能响，见 {@link Fuse#full}
     */
    int look(long now, boolean piece, boolean song, String full) {
        long ms = now - down, still = now - loudAt;
        if (song) songAt = now;
        if (ms >= most()) return LONG;
        /* 叠在歌上的跟着歌走；先录后播的，录的时候车外没响 */
        if (!song && !defer && full.length() > 0) { hot = full; return HOT; }
        if (kind == SING && songAt > 0 && now - songAt > SONG_MS) return NOSONG;
        if (kind != HOLD && !song && still > IDLE_MS) return IDLE;
        if (!key || ms < BEAT_MS) return NO;
        boolean told = beats >= 3;
        if (told && now - beatAt < BEAT_MS) return NO;
        if (told && now - beatAt > GONE_MS) return LOST;
        return piece && still > (sure && !told ? STILL_SURE_MS : STILL_MS) ? PAUSE : NO;
    }

    /** 先录后播的，这样关掉以后还播不播。只有等于松手的才播：没松手就关了，录到的多半不是要说给外面听的 */
    static boolean plays(int why) { return why == NO || why == PAUSE || why == LOST; }

    /** 要跟人说一声的；空 = 不用说。@param kept 先录后播的，说过的话留着，还能播 */
    String say(int why, boolean kept) {
        String there = defer && kept ? "。录音未播放，已存到「最近说过的」" : "";
        switch (why) {
            case LONG: return (defer ? "录满 1 分钟，已自动停止" : "麦克风已打开 " + MOST_MS[kind] / 60000 + " 分钟，自动关闭") + there;
            case IDLE: return "长时间没人说话，麦克风已关闭" + there;
            case HOT: return Fuse.mic(hot);
            case NOSONG: return "歌曲已停止，麦克风已关闭";
            default: return "";
        }
    }
}
