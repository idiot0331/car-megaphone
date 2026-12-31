package com.car.talk.phone;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import com.car.talk.link.Log;
import com.car.talk.link.Trim;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 录一句存起来、打字念出来：都在手机上做好，再交给车机 */
final class Voice {
    private static final String TAG = "Voice";
    private final Context app;
    private byte[] take = new byte[0];
    private AudioTrack track;
    private final Object ttsLock = new Object();
    private TextToSpeech tts;

    Voice(Context c) { app = c; }

    // ---------------------------------------------------------------- 录一句

    void keep(byte[] pcm) {
        hush();
        byte[] p = Trim.speech(pcm, Talker.RATE);
        take = p == null ? new byte[0] : p;
    }
    int ms() { return take.length / 2 * 1000 / Talker.RATE; }
    byte[] wav() { return wav(take, Talker.RATE); }
    int[] outline() { return Meter.outline(take, 90); }

    synchronized void listen() {
        hush();
        if (take.length == 0) return;
        track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(Talker.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(take.length).build();
        track.write(take, 0, take.length);
        track.play();
    }
    synchronized void hush() { if (track != null) { track.release(); track = null; } }

    static byte[] wav(byte[] pcm, int rate) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + pcm.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(pcm.length).put(pcm);
        return b.array();
    }

    // ---------------------------------------------------------------- 打字念出来

    /** 用手机自带的朗读引擎合成。要一两秒，别在界面线程调 */
    byte[] speak(String text) throws IOException {
        // 合成共用一个引擎和临时文件。退到后台时主线程要能随时停止试听。
        synchronized (ttsLock) { return synthesize(text); }
    }

    private byte[] synthesize(String text) throws IOException {
        if (tts == null) {
            final CountDownLatch up = new CountDownLatch(1);
            final int[] st = {TextToSpeech.ERROR};
            TextToSpeech t = new TextToSpeech(app, new TextToSpeech.OnInitListener() { @Override public void onInit(int s) { st[0] = s; up.countDown(); } });
            try { up.await(8, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException("已取消"); }
            if (st[0] != TextToSpeech.SUCCESS) { t.shutdown(); throw new IOException("手机没有语音引擎，请在系统设置里安装"); }
            int l = t.setLanguage(Locale.CHINA);
            if (l == TextToSpeech.LANG_MISSING_DATA || l == TextToSpeech.LANG_NOT_SUPPORTED) { t.shutdown(); throw new IOException("手机语音引擎不支持中文，请在系统设置里更换"); }
            tts = t;
        }
        File f = new File(app.getCacheDir(), "say.wav");
        final CountDownLatch end = new CountDownLatch(1);
        final boolean[] ok = new boolean[1];
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { ok[0] = true; end.countDown(); }
            @Override public void onError(String id) { end.countDown(); }
        });
        try {
            if (tts.synthesizeToFile(text, new Bundle(), f, "say") != TextToSpeech.SUCCESS || !end.await(20, TimeUnit.SECONDS) || !ok[0]) throw new IOException("语音合成失败");
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            try (FileInputStream in = new FileInputStream(f)) { byte[] b = new byte[8192]; for (int k; (k = in.read(b)) > 0; ) o.write(b, 0, k); }
            return o.toByteArray();
        } catch (InterruptedException e) { throw new IOException("已取消"); }
        finally { if (!f.delete()) Log.w(TAG, "临时文件没删掉"); }
    }
}
