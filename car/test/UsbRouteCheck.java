package com.car.talk;

import com.car.talk.UsbSpeaker.VoiceRoute;

/** 模拟唱到一半插拔声卡，以及伴奏和声卡热插拔回调先后到达。 */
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
        System.out.println("USB 人声路由检查全部通过");
    }
}
