package com.car.talk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** 什么时候算「锁车」「倒车」……只做判断，不碰系统，可以单独测试 */
final class SceneLogic {
    static final class Snap {
        /** P / R / N / D；- 是既不是 P 也不是 R，说不准是哪个；读不到是空 */
        String gear = "";
        float kmh = 0;
        /** 电源状态：1/2 = 已断电，3 = ACC，4/5 = 通电；读不到是 -1 */
        int ignition = -1;
        /** null = 这台车读不到。belted 是主驾的安全带 */
        Boolean locked, door, charge, hazard, belted;
        /** 防盗：设着 / 解除了，null = 没听到过；最近一次听到是什么时候 */
        Boolean guard;
        long guardAt;
        /** 两边的转向灯最近一次一起亮起来是什么时候，0 = 没见过 */
        long flashAt;
        /** 现在开着的是哪几处（{@link Topic#PARTS}）；分不出是哪个门的车写 door */
        List<String> open = Collections.emptyList();
        /** 电量百分之几，-1 读不到 */
        int battery = -1;
        /** -1 读不到，0 没打，1 右转，2 左转 */
        int turn = -1;
        boolean screen = true;
        /** 车机刚开机：第一次读到通电就算启动 */
        boolean fresh;
        long now;
        /** 这个变化是多久以前的事（毫秒）。刚接上时补听到的不是 0 */
        long old;
    }

    /** 比这快就算车在走 */
    private static final float MOVING_KMH = 3;
    /** 熄屏后这么久内断了电也算锁车 */
    private static final long OFF_WAIT = 60000;
    /** 挂上挡、没系安全带，过这么久才提醒；读不到安全带时，挂上挡过一下就提醒 */
    private static final long BELT_WAIT = 4000, BELT_BLIND = 1000;
    /** 安全带再怎么也不会比这更勤地提醒 */
    private static final long BELT_GAP = 20000;
    /** 车门要关着这么久，再开才算一次：仪表的警告灯刷新时会灭一下又亮 */
    private static final long SHUT_MS = 1500;
    /** 刚断电时仪表可能先停报，独立门开关仍会报告。只在本次下电的短时间内补第一条。 */
    private static final long EXIT_MS = 10000;
    private long exitUntil;
    /** 这么久没人来看过车的样子，手里的就不作数了 */
    private static final long STALE = 4000;
    /** 在 N 挡停这么久才算空挡：换挡时会路过它 */
    private static final long NEUTRAL_MS = 600;
    /** 开机以后这么久内，头一次开门替刚才那次解锁补响；门开了这么久以上，人已经坐进去了，不补 */
    static final long LATE_FOR = 180000, LATE_MOST = 5000;
    /** 充电枪报「已插」满这么久才算插上：实车上拔枪那一下会先抖出 0.2 秒的「已插」 */
    private static final long PLUG_MS = 2000;
    /** 车机睡醒后这么久以内报的充电枪，是把现在的样子重新说一遍，不是刚插上 */
    private static final long WOKE_MS = 20000;
    /** 转向、双闪的声音停掉以后，灯要灭满这么久才能再响 */
    private static final long DARK_MS = 10000;
    private static final String[] LAMPS = {"left", "right", "hazard"};

    /**
     * 锁车时还有没关好的，等这么久再看：人可能先按了锁再关门，后备箱正在往下落。车型配置里可以改。
     * 只有车窗没关的，车照样锁得上，先响锁车音；不少车锁车后会自己升窗，所以多等一会儿。
     */
    static final long AJAR = 2500, GLASS = 8000;
    /** 没关好时锁上，这么久以内又开了，算车自己弹开的 */
    private static final long BOUNCE = 1500;
    long ajar = AJAR;

    /** 这样开头的不是场景：车门锁动了，但不是人在车外锁车、解锁。只拿去记一笔，原因在 {@link #why} */
    static final String AUTO = "auto:";

    /** 这台车报得出车门锁，屏幕亮灭不再当锁车看 */
    volatile boolean explicitLock;
    /** 这台车断没断电说得准。说不准的（一直报通着电）不能拿它判断是谁上的锁 */
    volatile boolean powerSure;
    /** 电量剩百分之几算低 */
    volatile int low = 20;
    /** 最近一次解锁音是开机以后补的 */
    volatile boolean filled;
    /** 「没关好」这个场景开着：没关好时不响锁车音，改响它 */
    volatile boolean watch;

    private Snap prev;
    /** 车辆服务短暂中断时，等下一次有效读数再看是否通断电。 */
    private int lastIgnition = -1;
    /** 断电以后冒出来的挡位，空 = 没有。见 {@link #trust} */
    private String ghost = "";
    /** 什么时候挂的 N，0 = 不在 N，或者已经响过了 */
    private long neutralAt;
    private long darkAt = 0, goAt = 0;
    /** 这一趟提醒过没有；读到过挡位没有 */
    private boolean beltTold, lowTold, known;
    private long offAt = 0, parkedAt = 0;
    private boolean offPending, lockedByScreen;
    /** 解锁音补到什么时候为止，0 = 没有；车门是什么时候关上的 */
    private long lateUntil, shutAt;
    /** 关机前车是锁着的 */
    private boolean wasLocked;
    /** 锁车时有门没关、有窗没关，从什么时候开始等，0 = 没有；锁车音是不是还压着没响 */
    private long ajarAt, glassAt;
    private boolean held;
    /** 断电以前就报门开着，之后没再报过：多半是仪表跟着断了电，信不过 */
    private boolean stale;
    /** 充电枪什么时候插上的，还没满时间，0 = 没有；车机什么时候睡醒的 */
    private long plugAt, wokeAt;
    /** 停掉的那几盏灯，最近一次还亮着是什么时候 */
    private final Map<String, Long> muted = new HashMap<String, Long>();
    /** 最近一次提醒的是哪几处 */
    private volatile List<String> left = Collections.emptyList();
    private final LockRule rule = new LockRule();
    private final Map<String, Long> fired = new HashMap<String, Long>();

    /** 这款车的快慢，见 {@link CarFile#ask} */
    void timing(long ask, long flash, long ajar) { rule.ask = ask; rule.flash = flash; this.ajar = ajar; }

    /** 刚接上，这是现在的样子，不当成变化 */
    synchronized void settle(Snap s) {
        exitUntil = 0;
        trust(s, prev);
        prev = s;
        lastIgnition = s.ignition;
        rule.settle(s);
        if (Boolean.TRUE.equals(s.door) || seated(s)) lateUntil = 0;
    }

    /**
     * 车机刚开机。锁得久了整台车都断电，解锁那一刻没有程序醒着，解锁音响不了；
     * 等开好机，人多半正走到车边，所以头一次开门时补响。没有开门就一声不响：半夜自己醒来的（充电、升级）不能吵人。
     * @param locked 关机前车是锁着的。现在锁开了、防盗解除了、也通了电，那就是刚解的锁，不用等开门
     */
    synchronized void boot(long now, boolean locked) {
        lateUntil = now + LATE_FOR;
        wasLocked = locked;
    }
    /** 还欠着一次解锁音没补 */
    synchronized boolean owing() { return lateUntil > 0; }

    /** 人已经坐在车里了 */
    private static boolean seated(Snap s) { return s.kmh > MOVING_KMH || "D".equals(s.gear) || "R".equals(s.gear) || Boolean.FALSE.equals(s.belted) && !Boolean.TRUE.equals(s.door); }

    /** @return 要不要替开机前的那次解锁补响 */
    private boolean late(Snap s, Snap p, List<String> hits) {
        if (lateUntil == 0) return false;
        boolean owed = s.now <= lateUntil && !hits.contains("unlock") && !hits.contains("lock");
        boolean near = wasLocked && Boolean.FALSE.equals(s.locked) && Boolean.FALSE.equals(s.guard) && s.ignition >= 4;
        if (owed && !Boolean.TRUE.equals(s.door) && !seated(s)) {
            if (!near) return false;                                                // 还没等到，接着等
            lateUntil = 0;
            return filled = true;
        }
        lateUntil = 0;
        return filled = owed && rose(s.door, p.door) && s.old <= LATE_MOST;
    }

    /** 车外日志只在变的那一刻打一行：头一回听到，说明上一刻是反的。只补还不知道的那几项 */
    synchronized void before(Boolean locked, int ignition, Boolean charge) {
        if (prev == null) return;
        if (prev.locked == null) prev.locked = locked;
        if (prev.ignition < 0) prev.ignition = ignition;
        if (prev.charge == null) prev.charge = charge;
    }

    /** 车机睡了一觉刚醒 */
    synchronized void woke(long now) {
        wokeAt = now;
        plugAt = 0;
    }

    /** 插上充电枪。充满以后去拔枪，车机正好醒过来、重新报一遍「已插」，拔的那一下还会抖：都不算 */
    private boolean plugged(Snap s, Snap p) {
        long at = s.now - s.old;
        if (!Boolean.TRUE.equals(s.charge)) plugAt = 0;
        else if (rose(s.charge, p.charge) && (wokeAt == 0 || Math.abs(at - wokeAt) >= WOKE_MS)) plugAt = at;
        if (plugAt > s.now) plugAt = s.now;                                          // 系统时间往回改了
        if (plugAt == 0 || s.now - plugAt < PLUG_MS) return false;
        plugAt = 0;
        return true;
    }

    /** 转向、双闪的声音停掉了（人按的停止，或者响满了时间）：灯还亮着也不再响，灭满 10 秒才恢复。@param ringing 正在响的那个场景 */
    synchronized void mute(String ringing, long now) {
        for (String k : LAMPS) if (k.equals(ringing) || prev != null && lit(prev, k)) muted.put(k, now);
    }
    private static boolean lit(Snap s, String lamp) {
        return "hazard".equals(lamp) ? Boolean.TRUE.equals(s.hazard) : s.turn == ("left".equals(lamp) ? 2 : 1);
    }
    private void dark(Snap s) {
        for (Iterator<Map.Entry<String, Long>> i = muted.entrySet().iterator(); i.hasNext(); ) {
            Map.Entry<String, Long> e = i.next();
            if (Math.abs(s.now - e.getValue()) >= DARK_MS) i.remove();
            else if (lit(s, e.getKey())) e.setValue(s.now);
        }
    }
    /** 灯的声音响不响：断了电、设了防的不响，那是锁车、充电时在闪；刚停掉的也不响 */
    private boolean lamp(Snap s, String key) { return lit(s, key) && !off(s) && !Boolean.TRUE.equals(s.guard) && !muted.containsKey(key); }

    /** 肯定断了电 */
    private boolean off(Snap s) { return powerSure && s.ignition >= 0 && s.ignition < 3; }

    /**
     * 断了电的车只会停在 P：这时报出来的别的挡，是信号没了。实车上熄火 10 秒后，学来的那个信号会变成像 D 的数字，
     * 当真的话，接着锁车就成了「车在走」，一声不响。重新通电以后还是那个数字的，也不算，等它变了再说。
     */
    private void trust(Snap s, Snap p) {
        if (off(s)) ghost = "P".equals(s.gear) ? "" : s.gear;
        else if (s.gear.length() > 0 && !s.gear.equals(ghost)) ghost = "";
        if (s.gear.length() == 0 || s.gear.equals(ghost)) s.gear = p == null ? "" : p.gear;
    }

    static final class Hits extends ArrayList<String> {
        /** 自动播放要知道每次通断电，只有场景提示音需要防重。null 表示没有变化。 */
        Boolean power;
        @Override public boolean add(String k) { return k != null && super.add(k); }
    }

    /** 送入一次读数，返回这一刻触发的场景，要紧的在前 */
    synchronized Hits step(Snap s) {
        Hits hits = new Hits();
        Snap p = prev;
        int before = p != null && p.ignition >= 0 ? p.ignition : lastIgnition;
        if (s.ignition >= 0) lastIgnition = s.ignition;
        trust(s, p);
        prev = s;
        remind(s, p, hits);
        if (p == null) {
            if ("P".equals(s.gear)) parkedAt = s.now;
            if (s.fresh && s.ignition >= 4) power(hits, true, s.now);
            return hits;
        }
        shut(s, p, s.locked != null || s.guard != null || explicitLock ? ring(rule.step(s, p, going(), live(), !explicitLock), s.now) : byScreen(s, p), hits);
        filled &= !hits.contains("unlock");
        if (late(s, p, hits)) hits.add(once("unlock", s.now, 3500));
        boolean moved = !s.gear.equals(p.gear);
        if (moved && "P".equals(s.gear)) parkedAt = s.now;
        if (moved && "R".equals(s.gear)) hits.add(once("reverse", s.now, 800));
        if (moved && "D".equals(s.gear) && "P".equals(p.gear) && s.now - parkedAt > 5000) hits.add(once("drive", s.now, 20000));
        if (moved && "P".equals(s.gear) && p.gear.length() > 0) hits.add(once("park", s.now, 10000));
        if (plugged(s, p)) hits.add(once("charge", s.now, 6000));
        if (s.ignition >= 4) exitUntil = 0;
        else if (off(s) && p.ignition >= 3 && s.old <= LATE_MOST) exitUntil = s.now + EXIT_MS - s.old;
        // 总门灯断电后可能保持旧值。只认车门从全关到有一扇开的边沿，排除后备箱、车窗、故障重连的历史状态。
        boolean opened = doors(s) && !doors(p);
        boolean leaving = off(s) && exitUntil > 0 && s.now <= exitUntil && s.old <= LATE_MOST;
        if ((rose(s.door, p.door) || opened && (leaving || Boolean.FALSE.equals(p.door)))
                && (shutAt == 0 || s.now - shutAt >= SHUT_MS || leaving && opened)
                && (off(s) || s.kmh <= 3.5f || "P".equals(s.gear))) {
            hits.add(once("door", s.now, 5000));
            exitUntil = 0;
        }
        if (Boolean.TRUE.equals(p.door) && !Boolean.TRUE.equals(s.door)) shutAt = s.now;
        dark(s);
        String turn = s.turn == 2 ? "left" : "right";
        if (s.turn > 0 && s.turn != p.turn && p.turn >= 0 && lamp(s, turn)) hits.add(once(turn, s.now, 1000));
        if (rose(s.hazard, p.hazard) && lamp(s, "hazard")) hits.add(once("hazard", s.now, 3000));
        if (moved) neutralAt = "N".equals(s.gear) ? s.now : 0;
        if (neutralAt > 0 && s.now - neutralAt >= NEUTRAL_MS) {
            neutralAt = 0;
            hits.add(once("neutral", s.now, 3000));
        }
        if (before >= 0 && s.ignition >= 0 && (before >= 4) != (s.ignition >= 4)) power(hits, s.ignition >= 4, s.now);
        return hits;
    }

    private void power(Hits hits, boolean on, long now) {
        hits.power = on;
        hits.add(on ? once("start", now, 60000) : once("off", now, 10000));
    }

    /**
     * 锁车的时候有没有没关好的。门、后备箱开着：先不响锁车音，等一会儿关上了就补响，还没关上就改成提醒。
     * 门没关好时，有的车锁上又马上弹开，防盗不设、灯也不闪，认不出是人在锁车；所以断了电、车门锁落下过也算。
     * @param r 车门锁判断出来的：lock、unlock、{@link #AUTO} 开头的，或者没有
     */
    private void shut(Snap s, Snap p, String r, List<String> hits) {
        if (off(s) && !off(p)) stale = Boolean.TRUE.equals(s.door);
        if (s.door != null && !s.door.equals(p.door)) stale = false;
        List<String> open = new ArrayList<String>(s.open);
        if (stale) open.remove("door");
        boolean lock = "lock".equals(r), body = false;
        for (String k : open) body |= !Topic.glass(k);
        /* 锁上又马上弹开，是车自己开的，人还没按解锁 */
        if ("unlock".equals(r) && body && ajarAt > 0 && s.now - ajarAt < BOUNCE) { r = null; held = false; }
        if (!watch || "unlock".equals(r) || going()) {
            ajarAt = glassAt = 0;
            held = false;
            hits.add(r);
            return;
        }
        if (body && ajarAt == 0 && (lock || off(s) && Boolean.TRUE.equals(s.locked) && Boolean.FALSE.equals(p.locked))) {
            ajarAt = s.now;
            glassAt = 0;
        }
        if (lock && ajarAt > 0) { held = true; r = null; }
        else if (lock) glassAt = open.isEmpty() ? 0 : s.now;
        if (ajarAt > 0 && !body) {                                                   // 都关上了
            ajarAt = 0;
            if (held) {
                r = "lock";
                glassAt = open.isEmpty() ? 0 : s.now;
            }
            held = false;
        }
        hits.add(r);
        if (ajarAt > 0 && s.now - ajarAt >= ajar || glassAt > 0 && s.now - glassAt >= GLASS) {
            ajarAt = glassAt = 0;
            held = false;
            if (open.isEmpty()) return;
            left = open;
            hits.add(once("ajar", s.now, 3500));
        }
    }

    /** 最近一次提醒的是哪几处 */
    List<String> left() { return left; }

    /** 安全带、低电量：不看变化的那一下，看现在的样子，一趟提醒一次 */
    private void remind(Snap s, Snap p, List<String> hits) {
        /* 挂着 P 就是停了。车速可能还是半分钟前报的，拿它当真的话，没系安全带会一秒提醒一次 */
        boolean go = !off(s) && ("D".equals(s.gear) || "R".equals(s.gear) || !"P".equals(s.gear) && s.kmh > MOVING_KMH);
        if (p != null && p.screen && !s.screen) darkAt = s.now;
        /* 新的一趟：重新通电；读不到电源就看停着的时候中控是不是黑过一分钟 */
        if (p != null && (s.ignition >= 4 && p.ignition >= 0 && p.ignition < 4 || s.ignition < 0 && !go && s.screen && !p.screen && s.now - darkAt >= 60000)) beltTold = lowTold = false;
        /* 头一次读到挡位就已经在开了：软件是半路重启的，这一趟不再提醒 */
        if (!known && s.gear.length() > 0) {
            known = true;
            if (go && !s.fresh) beltTold = lowTold = true;
        }

        if (!go || Boolean.TRUE.equals(s.belted)) goAt = 0;
        else if (goAt == 0) goAt = s.now;
        /* 读得到安全带的，系上过、停过车就重新算；读不到的，一趟只提醒头一回 */
        if (s.belted != null && (s.belted || "P".equals(s.gear))) beltTold = false;
        if (goAt > 0 && !beltTold && s.now - goAt >= (s.belted == null ? BELT_BLIND : BELT_WAIT)) {
            beltTold = true;
            hits.add(once("belt", s.now, BELT_GAP));
        }

        if (s.battery < 0) return;
        if (s.battery > low + 4) lowTold = false;
        else if (s.battery <= low && !lowTold && s.screen && !Boolean.TRUE.equals(s.charge)) {      // 中控黑着 = 车里没人
            lowTold = true;
            hits.add("low");
        }
    }

    /** 读不到车门锁时的办法：驻车、断电、中控熄屏 = 锁车；熄屏一阵又亮 = 解锁 */
    private String byScreen(Snap s, Snap p) {
        if (p.screen && !s.screen) { offAt = s.now; offPending = true; }
        if (!s.screen && offPending) {
            if (s.now - offAt > OFF_WAIT) offPending = false;
            boolean parked = s.gear.length() == 0 || "P".equals(s.gear);
            /* 还通着电就熄屏，多半是人在车里手动关屏，不算锁车 */
            if (offPending && parked && s.kmh <= 1.5f && s.ignition != 4 && s.ignition != 5) {
                offPending = false;
                lockedByScreen = true;
                return ring(rule.old(true, going(), live(), s.now), s.now);
            }
        }
        if (!p.screen && s.screen) {
            boolean was = lockedByScreen;
            lockedByScreen = false;
            offPending = false;
            if (was && s.now - offAt >= 5000) return ring(rule.old(false, going(), live(), s.now), s.now);
        }
        return null;
    }

    /** 肯定断了电的车不会在走；挡位和车速可能还是半分钟前的 */
    private boolean going() {
        boolean off = powerSure && prev.ignition >= 0 && prev.ignition < 4;
        return !off && (prev.kmh > MOVING_KMH || "D".equals(prev.gear) || "R".equals(prev.gear));
    }
    private boolean live() { return powerSure && prev.ignition >= 4; }

    /** 现在算是哪个挡：断电以后冒出来的不算。空 = 还不知道 */
    synchronized String gear() { return prev == null ? "" : prev.gear; }
    /** 在 N 挡、充电枪刚插上，还没到时候；锁车时有没关好的，正等着：过一会儿再来看 */
    synchronized boolean soon() { return neutralAt > 0 || plugAt > 0 || waiting(); }
    /** 正等着看关没关好 */
    synchronized boolean waiting() { return ajarAt > 0 || glassAt > 0; }

    /** 这台车报得出防盗 */
    void guarded(boolean b) { rule.guarded = b; }
    /** 最近一次车门锁动了却没响，是为什么 */
    String why() { return rule.why; }

    /** 判断出来的结果：该响的，几秒内重复的只算一次；不该响的照原样交出去 */
    private String ring(String r, long now) { return r == null || r.startsWith(AUTO) ? r : once(r, now, 3500); }

    /** 持续响的场景还要不要继续。@param now 现在几点：很久没人来看过车的样子（出错了、卡住了），就当条件没了，不能一直响下去 */
    synchronized boolean holds(String key, long now) {
        if (prev == null || Math.abs(now - prev.now) > STALE) return false;
        if ("reverse".equals(key)) return "R".equals(prev.gear) && !off(prev);
        if (Arrays.asList(LAMPS).contains(key)) return lamp(prev, key);
        if ("belt".equals(key)) return goAt > 0 && Boolean.FALSE.equals(prev.belted);
        return true;
    }

    /**
     * 电量换成百分数。标准写的是「还有多少 Wh」和「一共多少 Wh」，也有车机直接给百分数。
     * 一辆车不会只剩 100 Wh 还在走，所以总量是几万时，不到 100 的读数就是百分数。
     */
    static int percent(float level, float full) {
        if (!(level > 0)) return -1;
        if (level <= 100 && !(full > 0 && full <= 1000 && level <= full)) return Math.round(level);
        return full > 0 && level <= full * 1.1f ? Math.min(100, Math.round(level * 100 / full)) : -1;
    }

    private String once(String key, long now, long gap) {
        Long last = fired.get(key);
        if (last != null && now - last < gap) return null;
        fired.put(key, now);
        return key;
    }

    private static boolean rose(Boolean now, Boolean before) {
        return Boolean.TRUE.equals(now) && Boolean.FALSE.equals(before);
    }

    private static boolean doors(Snap s) {
        for (String k : s.open) if (k.startsWith("door") && !"door".equals(k)) return true;
        return false;
    }
}
