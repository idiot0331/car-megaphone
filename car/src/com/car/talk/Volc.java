package com.car.talk;

import com.car.talk.link.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLException;

/**
 * 火山引擎的豆包语音。变声用它的两项服务：「流式语音识别」把说的话变成文字，「语音合成 2.0」用选好的音色念出来。
 * 它直接换音色的那项服务（音色转换）已经停了，所以语气、笑声留不住。
 *
 * 文档：https://docs.volcengine.com/docs/zh/doubao-voice/bidirectional-streaming-automatic-speech-recognition-websocket
 * 和 https://docs.volcengine.com/docs/zh/doubao-voice/websocket-unidirectional-streaming-v3 。
 * 两项都走 WebSocket。每条消息前面四个字节的头，后面是编号、长度、内容，数都是高位在前。
 * 账号只发给它，不写进日志；它报错时说的话里要是带着账号，也抹掉。认出来的文字也不写进日志。
 */
final class Volc {
    private static final String TAG = "Volc";
    /** 检查时换成本机的假服务 */
    static String base = "wss://openspeech.bytedance.com";
    /** 识别只收 16 kHz；合成的音色本来就是 24 kHz */
    static final int IN = 16000, OUT = Clip.MASTER;
    /** 连接、等它答应，每一步最多等多久 */
    static int STEP_MS = 5000;

    static final class Site {
        final String appid, token, voice;
        /** @param appid 空 = token 是新版控制台的 API Key
         *  @param voice 音色表里的编号去掉头尾，例如 male_sunwukong；要说方言的后面带上，例如 female_xiaohe:sichuan */
        Site(String appid, String token, String voice) { this.appid = appid; this.token = token; this.voice = voice; }
    }

    /** 它自己说的原因，能直接给人看 */
    static final class Bad extends IOException {
        /** 它那边忙，再试一次可能就好。账号、额度、音色不对的，再试也一样 */
        final boolean again;
        Bad(String s, boolean again) { super(s); this.again = again; }
    }

    /** 一条连接，用一次。都会卡住等网络，不能在主线程上用；stop() 谁都可以叫 */
    abstract static class Line {
        final Site site;
        /** 哪一项服务，报错时用 */
        final String name;
        private volatile Ws ws;
        private volatile boolean off;
        private volatile IOException fail;
        private final CountDownLatch up = new CountDownLatch(1);
        /** 最近一次有进展是什么时候：连上了、发出去一块、收回来一块 */
        volatile long moved = Fuse.now();

        Line(Site s, String name) { site = s; this.name = name; }

        abstract void open() throws IOException;

        void stop() {
            off = true;
            Ws w = ws;
            if (w != null) w.close();
        }

        /** 在旁边先连着，要用的时候 ready() */
        void early() {
            new Thread(new Runnable() {
                @Override public void run() {
                    try { open(); }
                    catch (IOException e) { fail = e; }
                    catch (RuntimeException e) { fail = new IOException(e); }
                    finally { up.countDown(); }
                }
            }, "morph").start();
        }
        void ready() throws IOException {
            try { up.await(); } catch (InterruptedException e) { throw new IOException("被打断"); }
            if (fail != null) throw fail;
        }

        /** @param id 旧版控制台的 APP ID 放在哪一行，两项服务不一样 */
        final void dial(String path, String id, String kind) throws IOException {
            moved = Fuse.now();
            String who = site.appid.length() == 0 ? "X-Api-Key: " + site.token : id + ": " + site.appid + "\r\nX-Api-Access-Key: " + site.token;
            Ws w = ws = Ws.open(base + path, who + "\r\nX-Api-Resource-Id: " + kind + "\r\nX-Api-Request-Id: " + UUID.randomUUID(), STEP_MS);
            if (off) { w.close(); throw new IOException("已停止"); }
            moved = Fuse.now();
        }

        /** 第一条：要什么 */
        final void ask(JSONObject j) throws IOException { send(0x10, 0x10, j.toString().getBytes("UTF-8")); }

        final void send(int kind, int form, byte[] p) throws IOException {
            byte[] b = new byte[8 + p.length];
            b[0] = 0x11;
            b[1] = (byte) kind;
            b[2] = (byte) form;
            for (int q = 0; q < 4; q++) b[4 + q] = (byte) (p.length >> 24 - q * 8);
            System.arraycopy(p, 0, b, 8, p.length);
            try { ws.send(b); }
            catch (IOException e) {
                /* 它不要了才断开的，原因在断开之前已经说了 */
                try { while (true) next(200); } catch (Bad x) { throw x; } catch (IOException ignore) { }
                throw e;
            }
            moved = Fuse.now();
        }

        /** 等它的下一条。报错的抛出来 */
        final byte[] next(long ms) throws IOException {
            byte[] m = ws.next(ms);
            if (m.length < 8) throw new IOException("回答不对");
            if (kind(m) == 15) throw bad(this, int4(m, 4), new String(body(m, 8), "UTF-8"));
            moved = Fuse.now();
            return m;
        }
    }

    // ---------------------------------------------------------------- 识别

    /** 边说边发，说完要文字 */
    static final class Ear extends Line {
        /** 这项服务有两代，开通了哪代用哪代：新用户只能开第二代 */
        private static final String[] KINDS = {"volc.seedasr.sauc.duration", "volc.bigasr.sauc.duration"};
        private static volatile int last;
        private final String path;

        /** @param live true = 边说边认，松手马上有文字；false = 一整段一起认，说完的用这个快 */
        Ear(Site s, boolean live) { super(s, "流式语音识别"); path = "/api/v3/sauc/" + (live ? "bigmodel_async" : "bigmodel_nostream"); }

        @Override void open() throws IOException {
            int k = last;
            try { dial(path, "X-Api-App-Key", KINDS[k]); }
            catch (Ws.Refused e) {
                if (e.code != 403) throw bad(this, e.code, e.getMessage());
                try { dial(path, "X-Api-App-Key", KINDS[k = 1 - k]); }
                catch (Ws.Refused x) { throw bad(this, x.code, x.getMessage()); }
                last = k;
            }
            try {
                /* 数字照说的写：要再念出来的 */
                ask(new JSONObject().put("user", new JSONObject().put("uid", "car"))
                        .put("audio", new JSONObject().put("format", "pcm").put("rate", IN).put("bits", 16).put("channel", 1))
                        .put("request", new JSONObject().put("model_name", "bigmodel").put("enable_punc", true).put("enable_itn", false)));
            } catch (JSONException e) { throw new IOException(e); }
            next(STEP_MS);          // 第一句不是答应就是原因
        }

        /** @param pcm 16 kHz 16 位单声道
         *  @param end 说完了，这是最后一块 */
        void send(byte[] pcm, boolean end) throws IOException { send(end ? 0x22 : 0x20, 0, pcm); }

        /** 最后一块发出去了，等它把字定下来。一句也没听出来是空的 */
        String text() throws IOException {
            byte[] m;
            do m = next(60000); while ((m[1] & 2) == 0);          // 前面的是说到一半时认的
            try { return new JSONObject(new String(body(m, (m[1] & 1) == 0 ? 4 : 8), "UTF-8")).getJSONObject("result").optString("text").trim(); }
            catch (JSONException e) { return ""; }
        }
    }

    // ---------------------------------------------------------------- 合成

    /** 给文字，要声音 */
    static final class Mouth extends Line {
        Mouth(Site s) { super(s, "语音合成 2.0"); }

        @Override void open() throws IOException {
            try { dial("/api/v3/tts/unidirectional/stream", "X-Api-App-Id", "seed-tts-2.0"); }
            catch (Ws.Refused e) { throw bad(this, e.code, e.getMessage()); }
        }

        /** @return 16 位单声道，采样率是 OUT */
        byte[] say(String text) throws IOException {
            String[] v = site.voice.split(":");
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            try {
                JSONObject r = new JSONObject().put("text", text).put("speaker", "zh_" + v[0] + "_uranus_bigtts").put("audio_params", new JSONObject().put("format", "pcm").put("sample_rate", OUT));
                if (v.length > 1) r.put("additions", new JSONObject().put("explicit_dialect", v[1]).toString());
                ask(new JSONObject().put("user", new JSONObject().put("uid", "car")).put("req_params", r));
            } catch (JSONException e) { throw new IOException(e); }
            while (true) {
                byte[] m = next(60000);
                if (int4(m, 4) == 152) break;          // 念完了
                if (kind(m) != 11) continue;
                byte[] p = m.length < 12 ? new byte[0] : body(m, 12 + int4(m, 8));
                all.write(p, 0, p.length);
            }
            if (all.size() < OUT / 10) throw new Bad("没有返回声音", true);
            return all.toByteArray();
        }
    }

    // ---------------------------------------------------------------- 拆它的消息

    private static int kind(byte[] m) { return (m[1] & 255) >> 4; }
    private static int int4(byte[] b, int i) { return (b[i] & 255) << 24 | (b[i + 1] & 255) << 16 | (b[i + 2] & 255) << 8 | b[i + 3] & 255; }
    /** 从第 at 个字节起是长度，后面是内容，可能压缩过 */
    private static byte[] body(byte[] m, int at) throws IOException {
        int n = at < 4 || at + 4 > m.length ? -1 : int4(m, at);
        if (n < 0 || n > m.length - at - 4) throw new IOException("回答不对");
        byte[] p = Arrays.copyOfRange(m, at + 4, at + 4 + n);
        if ((m[2] & 15) != 1) return p;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(p))) {
            byte[] b = new byte[4096];
            for (int c; (c = in.read(b)) > 0 && o.size() < 4 << 20; ) o.write(b, 0, c);
        }
        return o.toByteArray();
    }

    // ---------------------------------------------------------------- 没成的原因

    /** 它报错的写法有三种：{"error":""}、{"message":""}、{"header":{"message":""}} */
    private static Bad bad(Line l, int code, String text) {
        String m = text;
        try {
            JSONObject j = new JSONObject(text), h = j.optJSONObject("header");
            if (h != null) { j = h; code = h.optInt("code", code); }
            m = j.optString("error", j.optString("message", text));
        } catch (JSONException ignore) { }
        m = m.replaceAll("\\s+", " ").trim();
        for (String k : new String[]{l.site.token, l.site.appid}) if (k.length() > 3) m = m.replace(k, "…");
        Log.w(TAG, l.name + "报错 " + code + "：" + m);
        return new Bad(why(code, m, l.name), code == 45000081 || code >= 50000000 && !m.contains("speaker") || code >= 500 && code < 600);
    }

    /** 它的话是英文的，挑常见的几种说清楚 */
    static String why(int code, String m, String name) {
        String l = m.toLowerCase(Locale.US);
        if (l.contains("concurrency") || code == 429) return "同时使用的人太多，请稍候再试";
        if (l.contains("quota") || l.contains("lifetime") || l.contains("overdue") || l.contains("arrears") || l.contains("balance") || code == 402) return "「" + name + "」的额度已用完";
        if (l.contains("x-api-key")) return "API Key 不对。如果填的是 Access Token，还要填 APP ID";
        if (l.contains("grant not found") || l.contains("appid mismatch") || code == 401) return "APP ID 或 Access Token 不对";
        if (l.contains("not granted") || code == 403) return "没有开通「" + name + "」";
        if (l.contains("speaker")) return "这个音色不能用，请换一个";
        if (l.contains("readable text") || code == 45000002) return NOTHING;
        if (code == 45000081 || code >= 50000000 || code >= 500 && code < 600) return "火山引擎繁忙，请重试";
        return "火山引擎报错 " + code + (m.length() == 0 ? "" : "：" + (m.length() > 60 ? m.substring(0, 60) + "…" : m));
    }
    static final String NOTHING = "没有听清说的话";

    /** 能给人看的原因 */
    static String say(Throwable e) {
        if (e instanceof Bad) return e.getMessage();
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException || t instanceof java.net.NoRouteToHostException) return "车机没有联网";
            if (t instanceof SocketTimeoutException) return "网络太慢";
            if (t instanceof SSLException) return "加密连接失败，请检查车机的日期时间";
        }
        return "网络中断";
    }
}
