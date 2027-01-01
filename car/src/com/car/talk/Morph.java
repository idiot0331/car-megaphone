package com.car.talk;

import android.content.Context;

import com.car.talk.link.Log;
import com.car.talk.link.MorphSet;
import com.car.talk.link.Trim;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 变声：松手播出的话先请火山引擎认成文字，用选好的音色念出来，再播给车外。车里的麦克风、手机话筒、悬浮球、方向盘键都一样。
 * 实时喊话和录音试听不变。没成的播原声，并说一声为什么。
 *
 * 用的是车主自己的账号，存法见 {@link MorphSet}。说的话会发给火山引擎，界面上写明了。
 */
final class Morph {
    private static final String TAG = "Morph";

    private static Morph I;
    static synchronized Morph get(Context c) {
        if (I == null) I = new Morph(c.getApplicationContext());
        return I;
    }

    private final Context app;
    private final MorphSet set;
    /** 试听时念的 */
    private static final String SAMPLE = "您好，麻烦把车挪一下，谢谢。";
    /** 说完了正在换的那一句，车外还没有声音 */
    private static volatile MorphJob now;
    private static final AtomicInteger GONE = new AtomicInteger(), HEARD = new AtomicInteger();
    /** 上次测试连接的结果 */
    private volatile String say = "";
    private volatile boolean fine;
    /** 上一句听成了什么。只在这里放着，不存、不写进日志 */
    private volatile String heard = "";
    /** 正在换的是第几次试听，0 = 没有 */
    private volatile int hearing;

    private Morph(Context c) {
        app = c;
        set = new MorphSet(new File(c.getNoBackupFilesDir(), "morph.json"));
    }

    boolean on() { return set.has() && set.voice().length() > 0; }
    static boolean busy() { return now != null; }
    /** 又点了别的声音：等着的那句不播了 */
    static void drop() { GONE.incrementAndGet(); }

    /** @param voice 空 = 只是试试账号，随便用一个 */
    private Volc.Site site(String voice) { return new Volc.Site(set.appid(), set.token(), voice.length() == 0 ? "female_vv" : voice); }

    // ---------------------------------------------------------------- 一句话

    /** 开始说了，先连上。没打开变声返回 null */
    MorphJob begin() { return on() ? new MorphJob(site(set.voice()), "") : null; }

    /** 松手了，这一句要换。从这时起 busy()，到 over() 为止 */
    static void hold(MorphJob j) { now = j; }

    /**
     * 换成选好的声音，最多等几秒。
     * @param halts 松手的时候 ExtPlayer 喊停过几次
     * @return 没换成就是原来那段；null = 等的时候有人喊停，或者又放了别的，这句不播了
     */
    Clip turn(MorphJob j, Clip c, final int halts) {
        final int gone = GONE.get();
        MorphJob.Stop stop = new MorphJob.Stop() {
            @Override public boolean now() { return ExtPlayer.halts() != halts || GONE.get() != gone || BallTalk.isLive(); }
        };
        byte[] p = j.turn(stop);
        heard = j.text();
        if (stop.now()) {
            Log.i(TAG, "等的时候停掉了，这句不播");
            return null;
        }
        if (p != null) return new Clip(Trim.orAll(p, Volc.OUT), Volc.OUT, true);
        TalkHost.get(app).notice("变声没成功，播的是原声。" + j.why());
        return c;
    }

    /** @param out 交给播放器了：等它接住再算完，免得界面闪一下「空闲」，手机的话筒以为能听了 */
    static void over(MorphJob j, boolean out) {
        for (int i = 0; out && i < 40 && !ExtPlayer.get().busy(); i++) try { Thread.sleep(10); } catch (InterruptedException e) { break; }
        if (now == j) now = null;
    }

    // ---------------------------------------------------------------- 设置

    /**
     * op: 空 = 看看 / save 存账号、音色，再连一次看看对不对；at 是手机上什么时候填的，车机后来又填过的就不要了，答 late / voice 换音色，空 = 不变声 /
     *     hear 在车里念一句，再来一次是停；go = 正在放的不要了，重新来 / off 删掉账号
     */
    JSONObject call(JSONObject b) throws JSONException {
        String op = b.optString("op"), why = "";
        if (op.equals("save")) {
            if (b.has("at") && b.optLong("at") < set.at()) return json().put("late", true);
            why = save(b);
        }
        else if (op.equals("voice")) why = set.has() ? set.save(new JSONObject().put("voice", b.optString("voice"))) : "请先填写账号";
        else if (op.equals("hear")) why = hear(b.optBoolean("go"));
        else if (op.equals("off")) { set.drop(); say = heard = ""; }
        return why.length() > 0 ? TalkHost.errObj(why) : json();
    }

    private String save(JSONObject b) {
        String why = set.save(b);
        if (why.length() > 0) return why;
        /* 两项服务都要能用 */
        Volc.Line[] two = {new Volc.Ear(site(""), true), new Volc.Mouth(site(""))};
        for (Volc.Line x : two) x.early();
        why = "";
        for (Volc.Line x : two) {
            try { x.ready(); }
            catch (IOException e) {
                Log.w(TAG, "测试连接: " + e);
                String w = Volc.say(e);
                if (!why.contains(w)) why += (why.length() > 0 ? "，" : "") + w;
            } finally { x.stop(); }
        }
        fine = why.length() == 0;
        say = fine ? "已连接火山引擎" : "已保存，但连接失败：" + why;
        return "";
    }

    private String hear(boolean go) {
        TalkHost h = TalkHost.get(app);
        boolean was = h.uncabin("morph") || hearing > 0;
        final int no = HEARD.incrementAndGet();
        hearing = 0;
        if (was && !go) return "";
        if (!on()) return set.has() ? "请先选择音色" : "请先填写账号";
        MorphJob j = new MorphJob(site(set.voice()), SAMPLE);
        long t0 = Fuse.now();
        hearing = no;
        byte[] p = j.turn(new MorphJob.Stop() { @Override public boolean now() { return HEARD.get() != no; } });
        if (HEARD.get() != no) return "";
        hearing = 0;
        fine = p != null;
        say = fine ? "合成成功，用了 " + String.format(java.util.Locale.US, "%.1f", (Fuse.now() - t0) / 1000.0) + " 秒" : "";
        if (p == null) return j.why();
        h.cabin("morph", new Clip(Trim.orAll(p, Volc.OUT), Volc.OUT, true));
        return "";
    }

    /** 恢复默认设置：不变声了，账号留着 */
    void reset() {
        try { if (on()) set.save(new JSONObject().put("voice", "")); } catch (JSONException ignore) { }
    }

    private JSONObject json() throws JSONException { return set.json().put("ok", true).put("say", say).put("fine", fine).put("heard", heard); }

    /** 放在状态里，界面一直看着的 */
    JSONObject brief() throws JSONException { return new JSONObject().put("has", set.has()).put("voice", set.has() ? set.voice() : "").put("busy", busy()); }
    /** 检查结果里用的一句话，没有账号 */
    String about() { return on() ? "开着，音色 " + set.voice() : set.has() ? "填了账号，没有选音色" : "没有设置"; }
}
