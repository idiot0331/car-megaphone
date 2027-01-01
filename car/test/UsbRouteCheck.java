package com.car.talk;

import com.car.talk.UsbSpeaker.VoiceRoute;

import java.io.IOException;

/** 模拟唱到一半插拔声卡，以及伴奏和声卡热插拔回调先后到达；从声卡放的整段声音响到头会停。 */
public class UsbRouteCheck {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    /** 和 Sing.route 每一轮问的一样 */
    private static boolean lost(UsbSpeaker.VoiceCard c, boolean usbSong, int songId, int deviceId, boolean far) {
        return c.lost(UsbSpeaker.voiceRoute(false, usbSong, songId, deviceId), usbSong, far, deviceId);
    }

    private static void unplug(int a, int b) {
        UsbSpeaker.VoiceCard c = new UsbSpeaker.VoiceCard();
        check(!lost(c, false, -1, a, true) && !lost(c, false, -1, a, true), "没放歌，声卡没动，话筒照开");
        check(lost(c, false, -1, -1, true), "没放歌时拔卡要关麦");
        check(!lost(c, false, -1, -1, true), "关过以后重新开麦，从原车喇叭出来，不再关");
        check(!lost(c, false, -1, a, true), "唱到一半插上声卡，不关麦");
        check(lost(c, false, -1, b, true), "拔掉一块、自动换到另一块，也要关麦");

        c = new UsbSpeaker.VoiceCard();
        check(!lost(c, true, a, a, true) && !lost(c, false, -1, a, true), "歌暂停，声卡还在，话筒照开");
        check(lost(c, false, -1, -1, true), "歌暂停着拔卡，也要关麦");

        c = new UsbSpeaker.VoiceCard();
        check(!lost(c, true, a, a, true) && !lost(c, true, a, -1, true), "放着歌拔卡，由放歌那边关");
        check(!lost(c, false, -1, -1, false), "放歌那边关过了，不再提示一遍");

        c = new UsbSpeaker.VoiceCard();
        check(!lost(c, true, a, a, true) && !lost(c, true, a, -1, true) && lost(c, false, -1, -1, true), "拔卡时歌正好因为别的停了，这里补关");

        c = new UsbSpeaker.VoiceCard();
        check(!lost(c, false, -1, a, false) && !lost(c, false, -1, -1, false), "只在车内唱的，拔卡不受影响");

        c = new UsbSpeaker.VoiceCard();
        check(!lost(c, false, -1, a, true) && !c.lost(UsbSpeaker.voiceRoute(true, false, -1, -1), true, true, -1) && !lost(c, false, -1, -1, true),
                "人声已经跟着原车放的歌走，不算拔卡");
    }

    // ---------------------------------------------------------------- 时长上限

    /** 假的钟：喇叭放多久，它就走多久，几分钟的声音一下子放完 */
    private static long clock = 1000000;

    /** 一段这么长的声音，从假的 USB 喇叭放。@return 放不下时说的那句话，空 = 放了 */
    private static String play(ExtPlayer.Job j, final int ms) {
        try {
            ExtPlayer.get().play(j, new ExtPlayer.Pcm() {
                @Override public int ms() { return ms; }
                @Override public byte[] get(int rate) { return new byte[(int) (ms * (long) rate / 500)]; }
            });
            return "";
        } catch (IOException e) { return e.getMessage(); }
    }

    private static ExtPlayer.Job job(int rounds) {
        ExtPlayer.Job j = new ExtPlayer.Job(ExtPlayer.CLIP, "t", "");
        j.rounds = rounds;
        return j;
    }

    /** 歇够了，从头记起 */
    private static ExtPlayer.Job fresh(int rounds) {
        clock += 200000;
        Fuse.USB.reset();
        return job(rounds);
    }
    /** 从头记起以后一共响了这么久 */
    private static boolean rang(long want) { return Math.abs(Fuse.USB.total(clock) - want) <= 400; }

    private static void limits() {
        Fuse.clock = new Fuse.Clock() { @Override public long ms() { return clock; } };
        final Runnable[] half = {null};
        ExtPlayer.route = new ExtPlayer.Route() {
            @Override public boolean play(ExtPlayer.Job j, ExtPlayer.Pcm src) throws IOException {
                ExtPlayer.get().other(j, Fuse.USB, src, Clip.MASTER, new ExtPlayer.Speaker() {
                    @Override public void play(byte[] pcm, ExtPlayer.Hold on) {
                        long from = clock, end = from + pcm.length * 500L / Clip.MASTER;
                        for (; clock < end && on.ok(); clock += 20) if (half[0] != null && clock - from >= 1000) { half[0].run(); half[0] = null; }
                    }
                });
                return true;
            }
        };
        ExtPlayer.Job j = fresh(1);
        check(play(j, 30000).isEmpty() && j.over.isEmpty() && rang(30000), "USB：30 秒的放得完");
        j = fresh(1);
        check(play(j, 300000).isEmpty() && rang(90000) && j.over.equals("车外喇叭连续响太久，自动停止"), "USB：5 分钟的响 90 秒停，并说明原因：" + j.over);
        check(play(job(1), 30000).matches("车外喇叭连续响太久，请 \\d+ 秒后再放") && rang(90000), "USB：刚响满，马上再放要等");
        j = fresh(0);
        check(play(j, 3000).isEmpty() && rang(60000) && j.over.equals("已循环 1 分钟，自动停止"), "USB：循环播放 1 分钟停：" + j.over);
        j = fresh(10);
        check(play(j, 20000).isEmpty() && rang(80000) && j.round == 4 && j.over.equals("车外喇叭连续响太久，自动停止"), "USB：重复 10 遍、每遍 20 秒的，放得下几遍放几遍：" + j.round);
        half[0] = new Runnable() { @Override public void run() { ExtPlayer.get().halt(); } };
        j = fresh(0);
        check(play(j, 60000).isEmpty() && rang(1000) && j.stop && j.over.isEmpty() && j.round == 1, "USB：喊停马上停，不再重复");
        final boolean[] on = {true};
        half[0] = new Runnable() { @Override public void run() { on[0] = false; } };
        j = fresh(0);
        j.hold = new ExtPlayer.Hold() { @Override public boolean ok() { return on[0]; } };
        check(play(j, 60000).isEmpty() && rang(1000) && j.over.isEmpty() && j.round == 1, "USB：等的条件没了马上停");
        check(Fuse.CAR.total(clock) == 0 && Fuse.CAR.heat(clock) == 0 && !ExtPlayer.get().busy(), "USB：响的不记在原车喇叭上");
    }

    public static void main(String[] args) {
        int a = 10, b = 21;
        VoiceRoute road = UsbSpeaker.voiceRoute(false, false, -1, -1);
        check(road == VoiceRoute.ROAD && !road.keepUsb(a, -1), "独唱拔掉声卡后关闭 USB");
        VoiceRoute solo = UsbSpeaker.voiceRoute(false, false, -1, a);
        check(solo == VoiceRoute.USB && solo.keepUsb(a, a), "独唱插入声卡后只走 USB");
        check(!UsbSpeaker.voiceRoute(false, false, -1, b).keepUsb(a, b), "独唱换卡时丢掉旧音轨");
        VoiceRoute mix = UsbSpeaker.voiceRoute(true, false, -1, a);
        check(mix == VoiceRoute.MIX && !mix.keepUsb(a, a), "原车伴奏时插入声卡仍然跟歌走");
        check(UsbSpeaker.voiceRoute(false, true, a, a) == VoiceRoute.USB, "人声和伴奏用同一块声卡");
        check(UsbSpeaker.voiceRoute(false, true, a, -1) == VoiceRoute.WAIT, "伴奏声卡拔掉时不转到原车喇叭");
        check(UsbSpeaker.voiceRoute(false, true, a, b) == VoiceRoute.WAIT, "等伴奏换卡再送人声");
        check(UsbSpeaker.voiceRoute(false, true, -1, -1) == VoiceRoute.WAIT, "伴奏设备还没就绪");
        check(UsbSpeaker.voiceRoute(false, true, b, b) == VoiceRoute.USB, "伴奏换卡后恢复人声");
        unplug(a, b);
        limits();
        System.out.println("USB 人声路由和时长上限检查全部通过");
    }
}
