package com.car.talk;

import com.car.talk.link.Log;
import com.car.talk.link.MorphSet;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * 变声的检查：在本机开一个假的火山引擎，识别和合成都照真服务的格式收发。念好的、账号不对的、没开通的、额度用完的、断开的、不回话的都过一遍。不连外面任何服务。
 * 用法: java -cp <classes>;<android-json> com.car.talk.MorphCheck <自签证书 k.p12>
 */
public class MorphCheck {
    static int fails = 0;
    static final String APPID = "1234567890", TOKEN = "tok-0123456789abcdefWXYZ";

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  通过  " : "  失败  ") + what);
        if (!ok) fails++;
    }

    public static void main(String[] a) throws Exception {
        Thread.currentThread().setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() { @Override public void uncaughtException(Thread t, Throwable e) { e.printStackTrace(); System.exit(1); } });
        File dir = Files.createTempDirectory("ctmorph").toFile();
        Log.start(new File(dir, "log"), 200000);
        serve(a[0]);
        line();
        for (String b : new String[]{PLAIN, SAFE}) turn(b);
        refused();
        broken();
        set(dir);
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        Log.flush(1000);
        Log.copy(log);
        String l = log.toString("UTF-8");
        check(l.length() > 0 && !l.contains(TOKEN) && !l.contains(APPID) && !l.contains(TEXT.substring(0, 4)), "日志里没有 APP ID、Token，也没有说的话");
        int left = 1;
        for (int i = 0; i < 20 && left > 0; i++) {          // 正在连的那一步停不下来，等它到时间
            nap(100);
            left = 0;
            for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("morph") || t.getName().equals("ws-read")) left++;
        }
        check(left == 0, "用完的线程都收了，剩 " + left + " 条");
        System.out.println(fails == 0 ? "全部通过" : fails + " 项失败");
        System.exit(fails == 0 ? 0 : 1);
    }

    static void nap(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignore) { } }

    // ---------------------------------------------------------------- 假的火山引擎

    static String PLAIN, SAFE, OTHER;
    /** 听成这句 */
    static final String TEXT = "前面的车，麻烦让一让，谢谢。";
    /** 每条连接收到的：请求头、第一条 JSON、声音 */
    static final class Got {
        volatile String head = "", json = "";
        final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        /** 每块多长，最后一块记成负的 */
        final List<Integer> bits = Collections.synchronizedList(new ArrayList<Integer>());
        volatile int pongs;
        volatile boolean closed;
        String head(String k) { return head.contains("\r\n" + k + ": ") ? head.replaceAll("(?s).*\r\n" + k + ": ([^\r]*)\r.*", "$1") : ""; }
        boolean ear() { return head.contains("/sauc/"); }
    }
    static final List<Got> got = Collections.synchronizedList(new ArrayList<Got>());
    /** 倒数第几条识别 / 合成的连接 */
    static Got last(boolean ear, int back) {
        synchronized (got) { for (int i = got.size() - 1; i >= 0; i--) if (got.get(i).ear() == ear && back-- == 0) return got.get(i); }
        return new Got();
    }
    static Got ear() { return last(true, 0); }
    static Got mouth() { return last(false, 0); }
    /** 换一种假服务，数目从头数 */
    static void use(String b) { Volc.base = b; synchronized (got) { got.clear(); } }
    static int count(boolean ear) { int n = 0; synchronized (got) { for (Got g : got) if (g.ear() == ear) n++; } return n; }

    static void serve(String p12) throws Exception {
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(p12)) { k.load(in, "changeit".toCharArray()); }
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(k, "changeit".toCharArray());
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore t = KeyStore.getInstance("PKCS12");
        t.load(null, null);
        t.setCertificateEntry("a", k.getCertificate("a"));
        tm.init(t);
        SSLContext c = SSLContext.getInstance("TLS");
        c.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        SSLContext.setDefault(c);
        PLAIN = "ws://127.0.0.1:" + listen(new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")));
        SAFE = "wss://127.0.0.1:" + listen(c.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")));
        OTHER = "wss://127.0.0.2:" + listen(c.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.2")));
    }

    static int listen(final ServerSocket ss) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    final Socket s;
                    try { s = ss.accept(); } catch (IOException e) { return; }
                    Thread x = new Thread(new Runnable() { @Override public void run() { Got g = new Got(); try { one(s, g); } catch (Exception ignore) { } finally { g.closed = true; try { s.close(); } catch (IOException ignore) { } } } });
                    x.setDaemon(true);
                    x.start();
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return ss.getLocalPort();
    }

    static void one(Socket s, Got g) throws Exception {
        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream o = s.getOutputStream();
        StringBuilder h = new StringBuilder();
        while (h.indexOf("\r\n\r\n") < 0) { int c = in.read(); if (c < 0) return; h.append((char) c); }
        g.head = h.toString();
        got.add(g);
        String kind = g.head.split("[ ?]")[1].split("/")[1], key = g.head("Sec-WebSocket-Key"), res = g.head("X-Api-Resource-Id");
        boolean first = count(g.ear()) == 1;
        if (kind.equals("mute")) { nap(4000); return; }
        String no = kind.equals("grant") ? "401 {\"error\":\"load grant: requested grant not found in SaaS storage " + TOKEN + "\"}" : kind.equals("key") ? "401 {\"header\":{\"reqid\":\"x\",\"code\":45000010,\"message\":\"Invalid X-Api-Key\"}}"
                : kind.equals("old") && res.equals("volc.seedasr.sauc.duration") || kind.equals("noear") && g.ear() || kind.equals("nomouth") && !g.ear() ? "403 {\"error\":\"[resource_id=" + res + "] requested resource not granted\"}" : "";
        if (no.length() > 0) { o.write(("HTTP/1.1 " + no.substring(0, 3) + " No\r\nContent-Length: " + (no.length() - 4) + "\r\n\r\n" + no.substring(4)).getBytes("UTF-8")); o.flush(); nap(200); return; }
        o.write(("HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nConnection: Upgrade\r\nSec-Websocket-Accept: " + (kind.equals("fake") ? "AAAA" : Ws.accept(key)) + "\r\n\r\n").getBytes("UTF-8"));
        o.flush();
        if (kind.equals("echo")) { for (byte[] m; (m = read(in, o, g)) != null; ) put(o, 2, m, true); return; }

        put(o, 9, "hi".getBytes(), true);          // 连上就问一句还在不在
        if (kind.equals("drop") && !g.ear() && first) { nap(200); put(o, 8, new byte[]{3, (byte) 0xe8}, true); return; }
        byte[] m = read(in, o, g);
        if (m == null) return;
        g.json = new String(m, 8, m.length - 8, "UTF-8");
        if (g.ear()) hear(in, o, g, kind, first); else say(o, g, kind, first);
        while (read(in, o, g) != null) ;
    }

    static void hear(DataInputStream in, OutputStream o, Got g, String kind, boolean first) throws IOException {
        put(o, 2, answer(0, 0, "", false), true);
        for (int no = 1; ; no++) {
            byte[] m = read(in, o, g);
            if (m == null) return;
            boolean end = (m[1] & 2) != 0;
            int n = ByteBuffer.wrap(m).getInt(4);
            g.bits.add(end ? -n : n);
            g.pcm.write(m, 8, n);
            if (kind.equals("quota")) { put(o, 2, error(45000000, "{\"error\":\"quota exceeded for types: duration\"}", true), true); return; }
            if ((kind.equals("cut") && first || kind.equals("cutall")) && no == 2) throw new IOException("断开");
            if (kind.equals("slow") && end) { nap(3000); return; }
            byte[] f = answer(end ? 3 : 1, no, kind.equals("silent") ? "" : kind.equals("mark") ? "……。" : end ? TEXT : TEXT.substring(0, Math.min(no, 5)), no % 3 == 0);
            if (no % 2 == 0) { put(o, 9, new byte[0], true); put(o, 2, Arrays.copyOf(f, 30), false); put(o, 0, Arrays.copyOfRange(f, 30, f.length), true); }          // 一条拆成两帧，中间夹一句别的
            else put(o, 2, f, true);
            if (end) return;
        }
    }

    static void say(OutputStream o, Got g, String kind, boolean first) throws Exception {
        if (kind.equals("voice")) { put(o, 2, error(55000000, "{\"error\":\"resource ID is mismatched with speaker related resource\"}", false), true); return; }
        if (kind.equals("busy") && first) { put(o, 2, error(55000001, "{\"error\":\"server busy\"}", false), true); return; }
        put(o, 2, event(350, "{\"text\":\"x\"}".getBytes("UTF-8"), false), true);
        byte[] p = voice(new JSONObject(g.json).getJSONObject("req_params").getString("text"));
        for (int at = 0; !kind.equals("empty") && at < p.length; at += 5000) put(o, 2, event(352, Arrays.copyOfRange(p, at, Math.min(p.length, at + 5000)), true), true);
        put(o, 2, event(351, "{}".getBytes("UTF-8"), false), true);
        put(o, 2, event(152, "{\"status_code\":20000000,\"message\":\"ok\"}".getBytes("UTF-8"), false), true);
    }
    /** 假的声音：一个字 0.1 秒，每个字节都不一样，接错了看得出来 */
    static byte[] voice(String text) { byte[] p = new byte[text.length() * Volc.OUT / 5]; for (int i = 0; i < p.length; i++) p[i] = (byte) (i * 31 >> 3); return p; }

    /** @param flags 1 = 带序号，3 = 带序号的最后一条 */
    static byte[] answer(int flags, int no, String text, boolean zip) throws IOException {
        byte[] t = ("{\"audio_info\":{\"duration\":1},\"result\":{\"additions\":{\"log_id\":\"x\"},\"text\":\"" + text + "\"}}").getBytes("UTF-8");
        if (zip) t = gzip(t);
        ByteBuffer b = ByteBuffer.allocate(12 + t.length).put(new byte[]{0x11, (byte) (0x90 | flags), (byte) (zip ? 0x11 : 0x10), 0});
        if (flags != 0) b.putInt(no);
        return Arrays.copyOf(b.putInt(t.length).put(t).array(), b.position());
    }
    static byte[] event(int no, byte[] p, boolean sound) { return ByteBuffer.allocate(52 + p.length).put(new byte[]{0x11, (byte) (sound ? 0xb4 : 0x94), (byte) (sound ? 0 : 0x10), 0}).putInt(no).putInt(36).put(new byte[36]).putInt(p.length).put(p).array(); }
    static byte[] error(int code, String text, boolean zip) throws IOException {
        byte[] t = zip ? gzip(text.getBytes("UTF-8")) : text.getBytes("UTF-8");
        return ByteBuffer.allocate(12 + t.length).put(new byte[]{0x11, (byte) 0xf0, (byte) (zip ? 0x11 : 0x10), 0}).putInt(code).putInt(t.length).put(t).array();
    }
    static byte[] gzip(byte[] t) throws IOException { ByteArrayOutputStream z = new ByteArrayOutputStream(); try (GZIPOutputStream g = new GZIPOutputStream(z)) { g.write(t); } return z.toByteArray(); }
    /** 服务发的帧不加掩码 */
    static void put(OutputStream o, int op, byte[] p, boolean fin) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(10 + p.length);
        b.put((byte) ((fin ? 128 : 0) | op));
        if (p.length < 126) b.put((byte) p.length); else if (p.length < 65536) b.put((byte) 126).putShort((short) p.length); else b.put((byte) 127).putLong(p.length);
        b.put(p);
        synchronized (o) { o.write(b.array(), 0, b.position()); o.flush(); }
    }
    /** 收一条。软件发的必须加掩码 */
    static byte[] read(DataInputStream in, OutputStream o, Got g) throws IOException {
        while (true) {
            int a = in.read(), b = in.read();
            if (b < 0) return null;
            if ((b & 128) == 0) throw new IOException("没有掩码");
            long n = b & 127;
            if (n == 126) n = in.readUnsignedShort(); else if (n == 127) n = in.readLong();
            byte[] k = new byte[4], p = new byte[(int) n];
            in.readFully(k);
            in.readFully(p);
            for (int i = 0; i < p.length; i++) p[i] ^= k[i & 3];
            if ((a & 15) == 10) { g.pongs++; continue; }
            if ((a & 15) == 8) return null;
            return p;
        }
    }

    // ---------------------------------------------------------------- 检查

    static void line() throws Exception {
        System.out.println("== 连接");
        check(Ws.accept("dGhlIHNhbXBsZSBub25jZQ==").equals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), "回答的校验和标准里的例子一致");
        for (String base : new String[]{PLAIN, SAFE}) {
            Ws w = Ws.open(base + "/echo", "A: b", 3000);
            boolean same = true;
            for (int n : new int[]{0, 5, 125, 126, 65535, 65536, 200000}) {
                byte[] p = new byte[n];
                for (int i = 0; i < n; i++) p[i] = (byte) (i * 31 >> 3);
                w.send(p);
                same &= Arrays.equals(p, w.next(3000));
            }
            check(same, base.split(":")[0] + "：长长短短的消息，发出去和收回来一样");
            w.close();
            boolean shut = false;
            try { w.next(1000); } catch (IOException e) { shut = !(e instanceof java.net.SocketTimeoutException); }
            check(shut, "自己关掉以后，等着的马上知道");
        }
        String why = "";
        try { Ws.open(OTHER + "/echo", "A: b", 3000).close(); } catch (IOException e) { why = e.toString(); }
        check(why.length() > 0, "证书不是这个网站的，不连（" + why.replaceAll("(?s)^[\\w.]*\\.|: .*", "") + "）");
        why = "";
        try { Ws.open(PLAIN + "/fake", "A: b", 3000).close(); } catch (IOException e) { why = e.getMessage(); }
        check(why.contains("回答不对"), "校验不对的不认");
        long t0 = System.currentTimeMillis();
        try { Ws.open(PLAIN + "/mute", "A: b", 500).close(); why = ""; } catch (IOException e) { why = e.toString(); }
        check(why.contains("Timeout") && System.currentTimeMillis() - t0 < 1500, "连上了不回话，到时间就不等了");
    }

    /** 一秒多的声音，数目不是半秒的整数倍 */
    static byte[] speech(int ms) { byte[] p = new byte[ms * 32]; for (int i = 0; i < p.length / 2; i++) { int v = (int) (9000 * Math.sin(i * 0.13)); p[i * 2] = (byte) v; p[i * 2 + 1] = (byte) (v >> 8); } return p; }
    static final MorphJob.Stop GO = new MorphJob.Stop() { @Override public boolean now() { return false; } };
    static Volc.Site site(String voice) { return new Volc.Site(APPID, TOKEN, voice); }
    static MorphJob job() { return new MorphJob(site("male_sunwukong"), ""); }
    /** 边说边送，一次 20 毫秒。@param live 照说话的快慢 */
    static void talk(MorphJob j, byte[] p, boolean live) { for (int i = 0; i < p.length; i += 640) { j.feed(Arrays.copyOfRange(p, i, Math.min(p.length, i + 640)), Math.min(640, p.length - i)); if (live) nap(20); } }

    static void turn(String b) throws Exception {
        System.out.println("== 变一句，" + b.split(":")[0]);
        use(b + "/good");
        byte[] in = speech(1730);
        MorphJob j = job();
        talk(j, in, true);
        nap(100);
        check(ear().pcm.size() >= 6400 * 7 && mouth().head.length() > 0 && mouth().json.length() == 0, "没松手就边说边送去识别，合成也先连好了：已送 " + ear().pcm.size() + " 字节");
        byte[] out = j.turn(GO);
        Got g = ear(), v = mouth();
        check(out != null && Arrays.equals(out, voice(TEXT)), "念好了，一块一块拼起来没有错：" + (out == null ? j.why() : out.length + " 字节"));
        check(j.text().equals(TEXT), "听到的文字拿得到：" + j.text());
        check(Arrays.equals(in, g.pcm.toByteArray()), "它收到的声音一个字节不差");
        check(g.bits.toString().equals("[6400, 6400, 6400, 6400, 6400, 6400, 6400, 6400, -4160]"), "每块 0.2 秒，最后一块有记号：" + g.bits);
        for (int i = 0; i < 20 && g.pongs * v.pongs == 0; i++) nap(20);
        check(g.pongs > 2 && v.pongs == 1, "它问还在不在，都应了：" + g.pongs + "、" + v.pongs + " 次");
        check(g.head.startsWith("GET /good/api/v3/sauc/bigmodel_async HTTP/1.1") && g.head("X-Api-App-Key").equals(APPID) && g.head("X-Api-Access-Key").equals(TOKEN) && g.head("X-Api-Resource-Id").equals("volc.seedasr.sauc.duration") && g.head("X-Api-Request-Id").length() == 36, "识别的请求头");
        check(v.head.startsWith("GET /good/api/v3/tts/unidirectional/stream HTTP/1.1") && v.head("X-Api-App-Id").equals(APPID) && v.head("X-Api-Access-Key").equals(TOKEN) && v.head("X-Api-Resource-Id").equals("seed-tts-2.0"), "合成的请求头");
        JSONObject a = new JSONObject(g.json).getJSONObject("audio"), r = new JSONObject(g.json).getJSONObject("request"), q = new JSONObject(v.json).getJSONObject("req_params"), w = q.getJSONObject("audio_params");
        check(a.getString("format").equals("pcm") && a.getInt("rate") == 16000 && a.getInt("bits") == 16 && a.getInt("channel") == 1 && r.getString("model_name").equals("bigmodel") && r.getBoolean("enable_punc") && !r.getBoolean("enable_itn"), "识别：声音是什么格式，要标点，数字照说的写");
        check(q.getString("text").equals(TEXT) && q.getString("speaker").equals("zh_male_sunwukong_uranus_bigtts") && !q.has("additions") && w.getString("format").equals("pcm") && w.getInt("sample_rate") == 24000, "合成：念哪句、谁来念");
        String id = g.head("X-Api-Request-Id");

        use(b + "/good");
        j = new MorphJob(new Volc.Site("", TOKEN, "female_xiaohe:sichuan"), "");
        talk(j, speech(500), false);
        out = j.turn(GO);
        check(out != null && ear().head("X-Api-Key").equals(TOKEN) && mouth().head("X-Api-Key").equals(TOKEN) && !(ear().head + mouth().head).contains("Access-Key") && !ear().head("X-Api-Request-Id").equals(id), "只有 API Key 的换一种请求头；每句的编号都不一样");
        q = new JSONObject(mouth().json).getJSONObject("req_params");
        check(q.getString("speaker").equals("zh_female_xiaohe_uranus_bigtts") && new JSONObject(q.getString("additions")).getString("explicit_dialect").equals("sichuan"), "方言：" + q.getString("additions"));
        use(b + "/good");
        out = new MorphJob(site("female_vv"), "您好").turn(GO);
        check(out != null && Arrays.equals(out, voice("您好")) && count(true) == 0, "试听只合成，不用识别");
    }

    static String fail(String kind) {
        use(PLAIN + "/" + kind);
        MorphJob j = job();
        talk(j, speech(1200), false);
        byte[] p = j.turn(GO);
        return p == null ? j.why() : Arrays.equals(p, voice(TEXT)) ? "好了" : "声音不对";
    }

    static void refused() throws Exception {
        System.out.println("== 它不肯");
        check(fail("old").equals("好了") && count(true) == 2 && ear().head("X-Api-Resource-Id").equals("volc.bigasr.sauc.duration"), "只开通了第一代识别的，换过去用");
        check(fail("old").equals("好了") && count(true) == 1, "下一句直接用第一代");
        check(fail("good").equals("好了") && count(true) == 1, "两代都能用的，不来回换");
        String[][] t = {{"grant", "APP ID 或 Access Token 不对"}, {"key", "API Key 不对。如果填的是 Access Token，还要填 APP ID"}, {"noear", "没有开通「流式语音识别」"}, {"nomouth", "没有开通「语音合成 2.0」"}, {"quota", "「流式语音识别」的额度已用完"}, {"voice", "这个音色不能用，请换一个"}, {"silent", "没有听清说的话"}, {"mark", "没有听清说的话"}, {"empty", "没有返回声音"}};
        for (String[] x : t) { String f = fail(x[0]); check(f.equals(x[1]), x[0] + "：" + f); }
        check(fail("voice").length() > 0 && count(false) == 1 && fail("quota").length() > 0 && count(true) == 1, "再试也一样的，不重试");
        check(fail("silent").length() > 0 && mouth().json.length() == 0, "没听出来就不合成");
        check(fail("busy").equals("好了") && count(false) == 2, "它说忙，再试一次就好了");
        String[][] w = {{"45000000", "quota exceeded for types: concurrency", "人太多"}, {"401", "request and grant appid mismatch", "APP ID 或 Access Token 不对"}, {"45002001", "No readable text!", "没有听清"}, {"45000081", "", "繁忙"}, {"55000031", "", "繁忙"}, {"502", "", "繁忙"}, {"999", "what is this", "报错 999：what is this"}};
        for (String[] x : w) check(Volc.why(Integer.parseInt(x[0]), x[1], "x").contains(x[2]), x[0] + " " + x[1] + " → " + Volc.why(Integer.parseInt(x[0]), x[1], "x"));
    }

    static void broken() throws Exception {
        System.out.println("== 网络不好、叫停");
        byte[] in = speech(1200);
        use(PLAIN + "/cut");
        MorphJob j = job();
        talk(j, in, true);
        byte[] p = j.turn(GO);
        check(p != null && count(true) == 2 && Arrays.equals(in, ear().pcm.toByteArray()) && ear().head.contains("/bigmodel_nostream "), "说到一半断开：重新连一次，从头再送，照样念好");
        check(fail("cutall").equals("网络中断") && count(true) == 2, "再连还是断开，就算了");
        use(PLAIN + "/drop");
        j = job();
        nap(500);
        talk(j, in, false);
        p = j.turn(GO);
        check(p != null && count(false) == 2, "合成那条等的时候断开：重新连一次");
        ServerSocket none = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int port = none.getLocalPort();
        none.close();
        for (String b : new String[]{"ws://127.0.0.1:" + port, "ws://no-such-host.invalid"}) {
            use(b);
            j = job();
            talk(j, in, false);
            check(j.turn(GO) == null && j.why().equals("车机没有联网"), b.replaceAll(":\\d+$", "") + " 连不上：" + j.why());
        }

        MorphJob.QUIET_MS = 700;
        MorphJob.OPEN_MS = 300;
        use(PLAIN + "/slow");
        j = job();
        talk(j, in, true);          // 说话比那个上限还长，不能一松手就算它太慢
        long t0 = System.currentTimeMillis();
        check(j.turn(GO) == null && j.why().equals("网络太慢"), "收了不回话：" + j.why());
        long ms = System.currentTimeMillis() - t0;
        check(ms > 600 && ms < 1300, "从松手算起等够了才放弃：" + ms + " 毫秒");
        use(PLAIN + "/mute");
        Volc.STEP_MS = 1200;
        j = job();
        nap(600);
        t0 = System.currentTimeMillis();
        check(j.turn(GO) == null && System.currentTimeMillis() - t0 < 700, "松手时还没连上，不多等：" + (System.currentTimeMillis() - t0) + " 毫秒，" + j.why());
        MorphJob.QUIET_MS = 6000;
        Volc.STEP_MS = 5000;

        use(PLAIN + "/slow");
        j = job();
        talk(j, in, false);
        final long at = System.currentTimeMillis() + 300;
        t0 = System.currentTimeMillis();
        p = j.turn(new MorphJob.Stop() { @Override public boolean now() { return System.currentTimeMillis() > at; } });
        check(p == null && j.why().equals("已停止") && System.currentTimeMillis() - t0 < 500, "叫停马上就停：" + (System.currentTimeMillis() - t0) + " 毫秒");
        use(PLAIN + "/good");
        j = job();
        talk(j, in, true);
        j.cancel();
        nap(300);
        check(ear().closed && mouth().closed && mouth().json.length() == 0, "录了又不播的：两条连接都断开，没有去合成");
    }

    static void set(File dir) throws Exception {
        System.out.println("== 账号和音色");
        File f = new File(dir, "a/morph.json");
        MorphSet s = new MorphSet(f);
        check(!s.has() && s.save(new JSONObject()).contains("请填写 Access Token") && s.save(new JSONObject().put("appid", APPID)).contains("请填写 Access Token") && !f.exists(), "没填的不存，说清楚缺哪一样");
        check(s.save(new JSONObject().put("appid", "").put("token", "ab12cd34-0000-1111-2222-abcdef012345")).length() == 0 && s.has() && s.appid().length() == 0, "只有一个 API Key 也能存");
        check(s.save(new JSONObject().put("appid", " 123 456\u30007890\n").put("token", "Bearer;" + TOKEN + " ")).length() == 0 && s.appid().equals(APPID) && s.token().equals(TOKEN), "多余的空格、前缀去掉");
        check(s.save(new JSONObject().put("voice", "female_xiaohe:sichuan")).length() == 0 && s.voice().equals("female_xiaohe:sichuan") && s.token().equals(TOKEN), "只换音色，账号不变");
        check(s.save(new JSONObject().put("appid", APPID).put("token", "").put("voice", "male_m191")).length() == 0 && s.token().equals(TOKEN) && s.voice().equals("male_m191"), "Token 空着就是不改");
        check(s.save(new JSONObject().put("appid", "99887766").put("token", "")).contains("Access Token") && s.appid().equals(APPID), "换了 APP ID，要重新填 Token");
        check(s.save(new JSONObject().put("token", "中文密钥不行的")).contains("格式不对") && s.save(new JSONObject().put("appid", "a/b").put("token", TOKEN)).contains("格式不对") && s.save(new JSONObject().put("voice", "../x")).contains("没有这个音色"), "不像的不收");
        String j = s.json().toString();
        check(!j.contains(TOKEN) && j.contains("WXYZ") && j.contains(APPID), "给界面的只有 Token 末尾四位：" + j);
        MorphSet again = new MorphSet(f);
        check(again.has() && again.voice().equals("male_m191") && again.at() == s.at(), "重新打开还在");
        s.drop();
        check(!s.has() && !f.exists() && !new MorphSet(f).has() && !s.json().toString().contains("WXYZ"), "删掉就没有了");
    }
}
