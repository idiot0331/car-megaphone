package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.car.talk.link.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * USB 外接声卡车外音频通道（适用于原车车外系统加密或无车外通道的车型，如坦克 500、25 款坦克 300）。
 *
 * 原理：
 *  1. 枚举 Android AudioManager 中已插入的 USB 音频输出设备（TYPE_USB_DEVICE / TYPE_USB_HEADSET / TYPE_USB_ACCESSORY）；
 *  2. 统一以 48 kHz 立体声通过 {@link LocalSpeaker#openUsb} 创建 AudioTrack 并 setPreferredDevice 指定到 USB 声卡；
 *  3. 不申请车内媒体焦点（不走 CabinAudio），车内音乐尽量不被打断；
 *  4. 监听热插拔（AudioDeviceCallback），拔出后界面即时提示，插入后自动恢复就绪。
 */
final class UsbSpeaker {
    private static final String TAG = "UsbSpeaker";
    static final String K_WAY = "out_way", K_DEV = "usb_dev";
    static final String WAY_QNX = "qnx", WAY_USB = "usb";
    static final int USB_RATE = 48000;

    private static volatile UsbSpeaker I;
    static volatile Runnable onChanged;

    static synchronized UsbSpeaker get(Context c) {
        if (I == null) I = new UsbSpeaker(c.getApplicationContext());
        return I;
    }

    static UsbSpeaker peek() { return I; }

    /** 车主是否选择了 USB 外接声卡作为车外输出通道 */
    static boolean isUsbEnabled() {
        UsbSpeaker u = I;
        return u != null && u.enabled;
    }

    /** USB 通道已启用且当前确实检测到可用的 USB 输出声卡 */
    static boolean isUsbReady() {
        UsbSpeaker u = I;
        return u != null && u.enabled && u.device() != null;
    }

    /** 现在往车外送的声音记在哪一笔上：原车喇叭，还是车主接在 USB 声卡上的喇叭 */
    static Fuse fuse() { return isUsbReady() ? Fuse.USB : Fuse.CAR; }

    static AudioDeviceInfo activeDevice() {
        UsbSpeaker u = I;
        return u != null && u.enabled ? u.device() : null;
    }

    /** 人声只走一路。有伴奏时跟着伴奏，USB 设备已变就先静音，等放歌那边处理完。 */
    enum VoiceRoute {
        MIX, ROAD, USB, WAIT;
        boolean keepUsb(int oldId, int deviceId) { return this == USB && oldId == deviceId; }
    }

    static VoiceRoute voiceRoute(boolean qnxSong, boolean usbSong, int songId, int deviceId) {
        if (usbSong && (qnxSong || songId < 0 || songId != deviceId)) return VoiceRoute.WAIT;
        if (qnxSong) return VoiceRoute.MIX;
        return deviceId < 0 ? VoiceRoute.ROAD : VoiceRoute.USB;
    }

    /** 跟唱的人声正从哪块声卡出来。没放歌时它拔了、换了，就要关麦，不能自己转到别的喇叭。 */
    static final class VoiceCard {
        /** -1 = 没走声卡 */
        private int id = -1;

        /** 每次换路之前问一次。放着歌的由放歌那边关，这里只接着记，歌和声卡一起停掉时才不会漏。
         *  @param song 正放着歌
         *  @param far 有话筒正往车外唱 */
        boolean lost(VoiceRoute route, boolean song, boolean far, int deviceId) {
            boolean lost = far && !song && id >= 0 && id != deviceId;
            if (lost) id = -1;
            else if (route != VoiceRoute.WAIT) id = far && route == VoiceRoute.USB ? deviceId : -1;
            return lost;
        }
    }

    static boolean isUsbType(int type) {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    static String kindName(int type) {
        if (type == AudioDeviceInfo.TYPE_USB_HEADSET) return "USB 耳机/声卡";
        if (type == AudioDeviceInfo.TYPE_USB_ACCESSORY) return "USB 配件音频";
        return "USB 声卡";
    }

    /** 供诊断/指纹上报用的单行状态 */
    static String summary(Context c) {
        UsbSpeaker u = get(c);
        List<AudioDeviceInfo> list = u.sinks();
        AudioDeviceInfo cur = u.pickFrom(list);
        if (u.enabled) {
            return cur != null ? "已开启，已连接「" + labelOf(cur) + "」（共 " + list.size() + " 个 USB 输出）"
                    : "已开启，但未检测到 USB 声卡";
        }
        return "未开启（当前检测到 " + list.size() + " 个 USB 音频输出" + (cur == null ? "" : "：" + labelOf(cur)) + "）";
    }

    private final Context app;
    private final SharedPreferences sp;
    private final AudioManager am;
    private volatile boolean enabled;
    private volatile String picked = "";

    private UsbSpeaker(Context c) {
        app = c;
        sp = c.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        reload();
        registerHotplug();
    }

    void reload() {
        enabled = WAY_USB.equals(sp.getString(K_WAY, WAY_QNX));
        picked = sp.getString(K_DEV, "");
    }

    private void registerHotplug() {
        if (am == null) return;
        try {
            am.registerAudioDeviceCallback(new AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { notifyIfUsb(added); }
                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { notifyIfUsb(removed); }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            Log.w(TAG, "注册 USB 音频热插拔回调失败: " + t.getClass().getSimpleName());
        }
    }

    private void notifyIfUsb(AudioDeviceInfo[] devs) {
        if (devs == null) return;
        for (AudioDeviceInfo d : devs) {
            if (d != null && d.isSink() && isUsbType(d.getType())) {
                Log.i(TAG, "USB 音频设备变动：" + summary(app));
                Runnable r = onChanged;
                if (r != null) r.run();
                return;
            }
        }
    }

    void setEnabled(boolean on) {
        enabled = on;
        sp.edit().putString(K_WAY, on ? WAY_USB : WAY_QNX).apply();
        Log.i(TAG, "输出通道切换为 " + (on ? "USB 外接声卡" : "原车通道"));
    }

    void setPicked(String key) {
        picked = key == null ? "" : key.trim();
        sp.edit().putString(K_DEV, picked).apply();
    }

    void reset() {
        enabled = false;
        picked = "";
        sp.edit().remove(K_WAY).remove(K_DEV).apply();
    }

    List<AudioDeviceInfo> sinks() {
        List<AudioDeviceInfo> out = new ArrayList<AudioDeviceInfo>();
        if (am == null) return out;
        try {
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (d != null && d.isSink() && isUsbType(d.getType())) out.add(d);
            }
        } catch (RuntimeException ignore) { }
        return out;
    }

    AudioDeviceInfo device() { return pickFrom(sinks()); }

    private AudioDeviceInfo pickFrom(List<AudioDeviceInfo> list) {
        if (list.isEmpty()) return null;
        if (picked.length() > 0) {
            for (AudioDeviceInfo d : list) if (keyOf(d).equals(picked)) return d;
        }
        return list.get(0);
    }

    static String keyOf(AudioDeviceInfo d) {
        if (d == null) return "";
        String name = labelOf(d);
        return d.getType() + ":" + name;
    }

    static String labelOf(AudioDeviceInfo d) {
        if (d == null) return "";
        CharSequence p = d.getProductName();
        String s = p == null ? "" : p.toString().trim();
        return s.isEmpty() ? kindName(d.getType()) + " #" + d.getId() : s;
    }

    /** 给前端设置页的 JSON（不含任何硬件序列号） */
    JSONObject json() {
        JSONObject o = new JSONObject();
        try {
            List<AudioDeviceInfo> list = sinks();
            AudioDeviceInfo cur = pickFrom(list);
            o.put("on", enabled);
            o.put("ready", enabled && cur != null);
            o.put("count", list.size());
            o.put("picked", cur == null ? picked : keyOf(cur));
            o.put("name", cur == null ? "" : labelOf(cur));
            JSONArray a = new JSONArray();
            for (AudioDeviceInfo d : list) {
                int[] rs = d.getSampleRates();
                a.put(new JSONObject()
                        .put("id", keyOf(d))
                        .put("name", labelOf(d))
                        .put("kind", kindName(d.getType()))
                        .put("rates", rs == null || rs.length == 0 ? "自动" : Arrays.toString(rs)));
            }
            o.put("list", a);
        } catch (Exception ignore) { }
        return o;
    }

    // ---------------------------------------------------------------- 整段与流式播放

    /** 整段单声道 PCM 播到 USB 声卡（音效、场景音、松手播出、测试音） */
    static boolean playOnce(byte[] pcm, int rate, LocalSpeaker.CancelCheck cancel) {
        AudioDeviceInfo dev = activeDevice();
        if (dev == null) {
            UsbSpeaker u = I;
            if (u != null) dev = u.device();
        }
        return playOnDevice(dev, pcm, rate, cancel);
    }

    /** 测试音可指定还没启用的声卡，和普通音效一样随时能停。 */
    static boolean playOnDevice(AudioDeviceInfo dev, byte[] pcm, int rate, LocalSpeaker.CancelCheck cancel) {
        if (dev == null || pcm == null || pcm.length < 2 || (cancel != null && cancel.isCancelled())) return false;
        Stream s = null;
        try {
            s = new Stream(dev, rate, 140);
            byte[] part = new byte[Math.min(2048, Math.max(2, (rate / 40) * 2))];
            for (int off = 0; off + 1 < pcm.length; ) {
                if (cancel != null && cancel.isCancelled()) return true;
                int size = Math.min(part.length, (pcm.length - off) & ~1);
                if (size < part.length) part = new byte[size];
                System.arraycopy(pcm, off, part, 0, size);
                s.write(part);
                off += size;
            }
            s.drain(cancel);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "USB 声卡播放失败: " + e.getClass().getSimpleName());
            return false;
        } finally {
            if (s != null) s.stop();
        }
    }

    /** 打开一路实时流式 USB 输出（供实时喊话 BallTalk 使用），失败抛 RuntimeException */
    static Stream openStream(int inRate, int bufMs) {
        AudioDeviceInfo dev = activeDevice();
        if (dev == null) throw new IllegalStateException("未检测到 USB 声卡，请检查 USB 数据口连接");
        return new Stream(dev, inRate, bufMs);
    }

    /** 单声道实时流转 48 kHz 立体声直出 USB 声卡（不抢车内音乐焦点） */
    static final class Stream {
        private final AudioTrack track;
        private final RateStream convert;
        private final AudioDeviceInfo target;
        private volatile boolean stopped;
        private long wrote;
        private int peak;

        Stream(AudioDeviceInfo dev, int inRate, int ms) {
            target = dev;
            convert = inRate == USB_RATE ? null : new RateStream(inRate, 1, USB_RATE, false);
            track = LocalSpeaker.openUsb(USB_RATE, AudioFormat.CHANNEL_OUT_STEREO, ms, dev);
            try {
                track.play();
            } catch (RuntimeException e) {
                track.release();
                throw e;
            }
        }

        void write(byte[] mono) {
            if (mono == null || mono.length == 0 || stopped) return;
            send(convert == null ? mono : convert.feed(mono, mono.length));
        }

        /** 现在写进去的，过多少毫秒才响；读不到返回 -1 */
        int late() { return LocalSpeaker.late(track, new android.media.AudioTimestamp(), wrote); }

        int deviceId() { return target.getId(); }

        private void send(byte[] mono) {
            if (mono == null || mono.length < 2) return;
            for (int i = 1; i < mono.length; i += 2) {
                peak = Math.max(peak, Math.abs((short) ((mono[i] << 8) | (mono[i - 1] & 255))));
            }
            byte[] stereo = LocalSpeaker.stereo(mono);
            int off = 0;
            while (off < stereo.length && !stopped) {
                int n = track.write(stereo, off, Math.min(4096, stereo.length - off));
                if (n <= 0) {
                    if (!stopped) Log.w(TAG, "USB 声卡写入中断 " + n);
                    break;
                }
                off += n;
                wrote += n / 4;
            }
        }

        void drain(LocalSpeaker.CancelCheck cancel) {
            if (convert != null) send(convert.flush());
            long sound = wrote;
            int buffer = track.getBufferSizeInFrames();
            long need = LocalSpeaker.pad(sound, buffer);
            if (need > 0 && need <= USB_RATE) send(new byte[(int) need * 2]);
            long until = SystemClock.elapsedRealtime() + Math.min(2000, 450 + buffer * 1000L / USB_RATE);
            while (!stopped && (track.getPlaybackHeadPosition() & 0xffffffffL) < sound && SystemClock.elapsedRealtime() < until) {
                if (cancel != null && cancel.isCancelled()) return;
                SystemClock.sleep(15);
            }
        }

        void finish(boolean drop) {
            try { if (!drop && !stopped && wrote > 0) drain(null); }
            catch (RuntimeException e) { Log.w(TAG, "USB 声卡收尾失败: " + e.getClass().getSimpleName()); }
            finally { stop(); }
        }

        synchronized void stop() {
            if (stopped) return;
            stopped = true;
            try {
                String routed = HeadUnit.name(track.getRoutedDevice());
                Log.w(TAG, "USB 目标「" + labelOf(target) + "」，实际路由「" + routed + "」，峰值 " + peak
                        + "，已播帧/写入帧 " + (track.getPlaybackHeadPosition() & 0xffffffffL) + "/" + wrote);
            } catch (RuntimeException ignore) { }
            try { track.pause(); track.flush(); } catch (RuntimeException ignore) { }
            try { track.release(); } catch (RuntimeException ignore) { }
        }
    }
}
