package com.car.talk.link;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** 上报问题：在本机开一个假的收件服务，看发出去的对不对、那边说不行的时候怎么说 */
public class TellCheck {
    static int bad;
    static final String BOX = "AAECAwQFBgcICQoLDA0OD9QPeFKzPB1TXazdpElK/akegp5dQlT7nb9Q0nWBKCZ8Cli/fP2vYiHKI5/pUoPYtak7oM0GFK7/8wM3uZ2Yten9+HKxklwODeMZMCZoXU2l283gTwUTecfMUeUuglEycas/REcOpoFVF4zzLh3uNjCqv/3O5lJ/OM9S/5LmOSzVfbFGuHA8NTcXk+c9l0YoPpj1awq8OlJKChU6uV5rPz2umrM=";
    static void check(boolean ok, String name) { if (!ok) bad++; System.out.println((ok ? "  通过  " : "  失败  ") + name); }

    /** 照着回什么。@ = 收下了，回的 key 就是送来的那个 */
    static final List<String> replies = new ArrayList<String>();
    static final List<Map<String, byte[]>> got = new ArrayList<Map<String, byte[]>>();
    static volatile Map<String, List<String>> head;
    static volatile String line = "";
    /** 不为空时，收到请求先卡住不回，用来试「传的过程中取消」 */
    static volatile java.util.concurrent.CountDownLatch hold, arrived;

    static void pack(File f, byte[] data) throws IOException {
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new FileOutputStream(f))) {
            z.putNextEntry(new java.util.zip.ZipEntry("车机/运行记录.txt"));
            z.write(data);
        }
    }
    static String send(File f) { try { return "编号 " + Tell.send(f); } catch (IOException e) { return e.getMessage(); } }
    static String send(File f, String... say) { replies.clear(); replies.addAll(Arrays.asList(say)); got.clear(); return send(f); }

    /** 照表单的规矩拆开：每一段的名字和内容 */
    static Map<String, byte[]> parts(byte[] b, String cut) throws IOException {
        Map<String, byte[]> r = new HashMap<String, byte[]>();
        String s = new String(b, "ISO-8859-1");
        if (!s.endsWith("\r\n--" + cut + "--\r\n")) return r;
        for (String p : s.substring(0, s.length() - cut.length() - 8).split("\r\n?--" + cut + "\r\n|^--" + cut + "\r\n")) {
            int i = p.indexOf("\r\n\r\n");
            if (i < 0) continue;
            String h = p.substring(0, i);
            r.put(h.replaceAll("(?s).*; name=\"([^\"]*)\".*", "$1"), p.substring(i + 4).getBytes("ISO-8859-1"));
            if (h.contains("filename=")) r.put("filename", h.replaceAll("(?s).*filename=\"([^\"]*)\".*", "$1").getBytes("UTF-8"));
        }
        return r;
    }

    public static void main(String[] a) throws Exception {
        /* 中途抛了异常，假服务的线程还在，不退出就一直挂着 */
        Thread.currentThread().setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() { @Override public void uncaughtException(Thread t, Throwable e) { e.printStackTrace(); System.exit(1); } });
        System.out.println("== 上报问题");
        File zip = File.createTempFile("tell", ".zip"), big = File.createTempFile("tell", ".zip");
        byte[] x = new byte[300000];
        new Random(5).nextBytes(x);
        pack(zip, x);
        x = java.nio.file.Files.readAllBytes(zip.toPath());

        /* tools/pack.py 加密的，软件里解得开。这一份是 seal(bytes(range(256)) * 3, 内容, bytes(range(16))) 出来的，tools/pack_test.py 会核对 */
        check(!Tell.on() && send(zip).contains("不支持直接上报"), "没有地址：不发，说清楚");
        byte[] box = Base64.getDecoder().decode(BOX), secret = new byte[768];
        for (int i = 0; i < secret.length; i++) secret[i] = (byte) i;
        String in = Tell.open(box, secret);
        check(in.startsWith("https://box.example/\n凭证:abc_-=:") && in.endsWith("凭证:abc_-=:") && in.length() == 21 + 10 * 9, "安装包里的地址和凭证，用自己的签名解得开");
        secret[5]++;
        check(Tell.open(box, secret).isEmpty(), "换了签名的包解不开");
        secret[5]--;
        box[40]++;
        check(Tell.open(box, secret).isEmpty() && Tell.open(new byte[31], secret).isEmpty() && Tell.open(new byte[0], secret).isEmpty(), "坏了的不用");

        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", new HttpHandler() {
            @Override public void handle(HttpExchange e) throws IOException {
                java.util.concurrent.CountDownLatch h = hold;
                if (h != null) {
                    arrived.countDown();
                    try { h.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignore) { }
                }
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                InputStream in = e.getRequestBody();
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
                head = e.getRequestHeaders();
                line = e.getRequestMethod() + " " + e.getRequestURI();
                Map<String, byte[]> m = parts(o.toByteArray(), head.get("Content-type").get(0).replaceAll(".*boundary=", ""));
                got.add(m);
                String r = replies.size() > 1 ? replies.remove(0) : replies.get(0);
                int code = Integer.parseInt(r.substring(0, 3));
                byte[] t = r.substring(3).trim().replace("@", "{\"hash\":\"Fh8xVqod2MQ1mocfI4S4KpRL6D98\",\"key\":\"" + new String(m.get("key"), "UTF-8") + "\"}").getBytes("UTF-8");
                if (code == 302) e.getResponseHeaders().add("Location", "http://127.0.0.1:1/");
                e.sendResponseHeaders(code, t.length == 0 ? -1 : t.length);
                if (t.length > 0) e.getResponseBody().write(t);
                e.close();
            }
        });
        s.start();
        Tell.to = "http://127.0.0.1:" + s.getAddress().getPort() + "/";
        Tell.pass = "ak:sign_-=:policy==";

        String no = send(zip, "200 @").replace("编号 ", "");
        Map<String, byte[]> m = got.get(0);
        check(no.matches("R\\d{4}-[A-Z2-9]{4}"), "收下了，拿到编号 " + no);
        check(line.equals("POST /") && Arrays.equals(m.get("file"), x) && new String(m.get("filename")).equals(no + ".zip"), "日志包一个字节都不差");
        check(new String(m.get("key")).matches("r/20\\d{6}/" + no + "\\.zip") && new String(m.get("token")).equals("ak:sign_-=:policy=="), "放在当天的文件夹里，文件名就是编号，带着上传凭证");
        check(head.get("User-agent").get(0).equals("car-megaphone") && head.get("Authorization") == null, "请求头里不带机型");

        no = send(zip, "614 {\"error\":\"file exists\"}", "200 @");
        check(no.startsWith("编号") && got.size() == 2 && !Arrays.equals(got.get(0).get("key"), got.get(1).get("key")), "编号撞上了：换一个再传");
        check(send(zip, "614 {\"error\":\"file exists\"}").contains("拒收") && got.size() == 3, "老是撞上：试三次就算了");
        check(send(zip, "401 {\"error\":\"token out of date\"}").contains("更新软件") && got.size() == 1, "凭证过期：叫人更新软件，不冒英文");
        check(send(zip, "413 {\"error\":\"request entity too large\"}").contains("太大"), "那边嫌大：照着说");
        check(send(zip, "502 <html>bad gateway</html>").contains("502"), "那边坏了：说拒收");
        check(send(zip, "200 <html>请先登录 Wi-Fi</html>").contains("拒收"), "被 Wi-Fi 登录页拦住，不会当成发出去了");
        check(send(zip, "200 {\"key\":\"r/别的.zip\"}").contains("拒收"), "回的不是这一份，不当真");
        check(send(zip, "302 ").contains("302"), "叫去别的地址：不跟着走，日志不会送到别处");
        /* 取消：还没开始传就取消，一个请求都不发；传的过程中取消，马上停，说「已取消」 */
        Tell.Cancel early = new Tell.Cancel();
        early.cancel();
        int before = got.size();
        String cut0;
        try { cut0 = "编号 " + Tell.send(zip, early); } catch (IOException e) { cut0 = e.getMessage(); }
        check(cut0.equals("已取消") && got.size() == before, "还没开始传就取消了：一个请求都不发");
        hold = new java.util.concurrent.CountDownLatch(1);
        arrived = new java.util.concurrent.CountDownLatch(1);
        final Tell.Cancel stop = new Tell.Cancel();
        final String[] res = new String[1];
        Thread up = new Thread(new Runnable() { @Override public void run() {
            try { res[0] = "编号 " + Tell.send(zip, stop); } catch (IOException e) { res[0] = e.getMessage(); }
        } });
        up.start();
        boolean at = arrived.await(5, java.util.concurrent.TimeUnit.SECONDS);
        Thread.sleep(150);
        stop.cancel();
        up.join(5000);
        hold.countDown();
        hold = null;
        check(at && res[0].equals("已取消") && !up.isAlive(), "传的过程中点了取消：马上停，说已取消：" + res[0]);
        s.stop(0);
        check(send(zip).contains("换个网络"), "连不上：叫人换个网络");
        String why = Tell.why(new java.net.UnknownHostException("Unable to resolve host \"up.box.example\": No address")) + Tell.why(new java.net.ConnectException("Failed to connect to up.box.example/115.1.2.3:443")) + Tell.why(new IOException("unexpected end of stream on https://up.box.example/...")) + Tell.why(new IOException());
        check(!why.matches("(?s).*(box|example|115|443).*") && why.contains("UnknownHostException Unable to resolve host") && why.contains("ConnectException Failed to connect to …"), "运行记录里不写收件的地址：" + why);

        /* 不等传完就回绝、直接断开 */
        final ServerSocket ss = new ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() { @Override public void run() {
            try { while (true) try (Socket c = ss.accept()) {
                c.getInputStream().read(new byte[2000]);
                c.setSoLinger(true, 0);
            } } catch (IOException ignore) { }
        } });
        t.setDaemon(true);
        t.start();
        Tell.to = "http://127.0.0.1:" + ss.getLocalPort() + "/";
        try (FileOutputStream o = new FileOutputStream(big)) { o.write(x, 0, 4340); }
        check(send(big).contains("不完整"), "压缩包中途被截断，发送前要求重新打包");
        byte[] large = new byte[7 << 20];
        new Random(123).nextBytes(large);
        pack(big, large);
        check(send(big).contains("换个网络"), "传到一半断了：说中文，不冒英文");
        try (RandomAccessFile r = new RandomAccessFile(big, "rw")) { r.setLength((8 << 20) + 1); }
        check(send(big).contains("太大"), "超过 8 MB 不发");
        big.delete();
        check(send(big).contains("不存在"), "日志包已经清掉了：叫人重新打包");
        zip.delete();

        System.out.println("== 背景落盘与动态视频重试");
        File root = java.nio.file.Files.createTempDirectory("backdrop-test").toFile();
        try {
            File now = new File(root, "now"), fresh = new File(root, "new"), old = new File(root, "old");
            now.mkdirs();
            try (FileOutputStream o = new FileOutputStream(new File(now, "vid.mp4"))) { o.write(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'}); }
            JSONObject bm = new JSONObject().put("kind", "vid").put("file", "vid.mp4").put("w", 1920).put("h", 1080).put("name", "live.mp4");
            Backdrop.write(now, bm);
            check(new File(now, "meta.json").length() > 0 && new File(now, "meta.bak").length() > 0, "背景配置同时写盘并生成 meta.bak 备份");
            JSONObject gotMeta = Backdrop.read(now);
            check(gotMeta != null && "vid".equals(gotMeta.optString("kind")), "正常读取动态背景配置");

            /* 模拟断电导致 meta.json 变成 0 字节，应从 meta.bak 自动恢复并修好 meta.json */
            try (FileOutputStream o = new FileOutputStream(new File(now, "meta.json"))) { /* truncate to 0 */ }
            gotMeta = Backdrop.read(now);
            check(gotMeta != null && "vid.mp4".equals(gotMeta.optString("file")) && new File(now, "meta.json").length() > 0, "meta.json 截断为 0 字节时可从 meta.bak 自动恢复并修复");

            /* 模拟视频文件断电截断为 0 字节，不把坏文件当有效背景 */
            try (FileOutputStream o = new FileOutputStream(new File(now, "vid.mp4"))) { /* truncate to 0 */ }
            check(Backdrop.read(now) == null, "视频文件为空（0 字节）时拒绝误认");

            /* 模拟切换背景中途断电：now 丢失但 old 完好，启动 recover 自动还原 old */
            old.mkdirs();
            try (FileOutputStream o = new FileOutputStream(new File(old, "vid.mp4"))) { o.write(new byte[]{1, 2, 3, 4}); }
            Backdrop.write(old, new JSONObject().put("kind", "vid").put("file", "vid.mp4").put("w", 1280).put("h", 720).put("name", "prev.mp4"));
            gotMeta = Backdrop.recover(now, old);
            check(gotMeta != null && "prev.mp4".equals(gotMeta.optString("name")) && !old.exists() && new File(now, "vid.mp4").length() == 4, "切换中途断电时从 old 目录自动恢复原背景");

            /* 正常 swapDir 原子切换 */
            fresh.mkdirs();
            try (FileOutputStream o = new FileOutputStream(new File(fresh, "vid.mp4"))) { o.write(new byte[]{9, 8, 7, 6, 5}); }
            Backdrop.write(fresh, new JSONObject().put("kind", "vid").put("file", "vid.mp4").put("w", 1920).put("h", 1080).put("name", "next.mp4"));
            Backdrop.swapDir(fresh, now, old);
            gotMeta = Backdrop.read(now);
            check(gotMeta != null && "next.mp4".equals(gotMeta.optString("name")) && !fresh.exists() && !old.exists(), "swapDir 完整切入新背景并清理旧目录");

            /* 动态视频失败退避重试间隔 */
            check(Backdrop.nextRetryDelay(0) == 1500L && Backdrop.nextRetryDelay(1) == 3000L
                    && Backdrop.nextRetryDelay(2) == 6000L && Backdrop.nextRetryDelay(3) == 12000L
                    && Backdrop.nextRetryDelay(4) == -1L, "动态视频播放失败按 1.5s→3s→6s→12s 退避重试且有上限");
        } finally {
            for (File sub : new File[]{new File(root, "now"), new File(root, "new"), new File(root, "old")}) {
                File[] fs = sub.listFiles();
                if (fs != null) for (File f : fs) f.delete();
                sub.delete();
            }
            root.delete();
        }

        System.out.println(bad == 0 ? "全部通过" : bad + " 项失败");
        System.exit(bad == 0 ? 0 : 1);
    }
}
