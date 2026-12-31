package com.car.talk.link;

import android.content.Context;
import android.content.pm.PackageManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 上报问题：把日志包传给作者，换回一个编号。只在用户点了「发送」以后才发。
 *
 * 收件的地址和上传凭证不写在源码里，打包时放进安装包（assets/tell，见 tools/pack.py）。
 * 凭证只能添新文件，看不到、改不了、删不掉里面的任何东西，一份最大 8 MB。
 * 用别的签名打的包没有地址，或者有也打不开，界面上改成把日志包发给别人。
 */
public final class Tell {
    /** 收件的地址和上传凭证。空着 = 不能直接上报 */
    static volatile String to = "", pass = "";
    /** 再大多半不是日志了。凭证里写的也是这个数 */
    static final long MOST = 8 << 20;
    /** 没有容易看混的字，念得出来、抄得下来 */
    private static final String ABC = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    private Tell() { }

    public static boolean on() { return to.length() > 0; }

    /** 打开软件时叫一次，取出地址和凭证 */
    public static void load(Context c) {
        try {
            byte[] cert = c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES).signatures[0].toByteArray();
            String[] s = open(Own.bytes("tell"), cert).split("\n");
            if (s.length == 2) { to = s[0]; pass = s[1]; }
        } catch (Exception e) { Log.w("Tell", "不能直接上报: " + e); }
    }

    /** 和 tools/pack.py 的 seal 是一对。@param secret 签名证书的全部内容。@return 打不开是空的 */
    static String open(byte[] box, byte[] secret) throws GeneralSecurityException {
        if (box.length < 32) return "";
        byte[] body = Arrays.copyOfRange(box, 32, box.length), key = mac(Arrays.copyOf(box, 16), secret);
        if (!MessageDigest.isEqual(Arrays.copyOfRange(box, 16, 32), Arrays.copyOf(mac(key, new byte[]{'2'}, body), 16))) return "";
        for (int i = 0; i < body.length; i += 32) {
            byte[] pad = mac(key, new byte[]{'1'}, ByteBuffer.allocate(4).putInt(i / 32).array());
            for (int k = i; k < body.length && k < i + 32; k++) body[k] ^= pad[k - i];
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    private static byte[] mac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) m.update(p);
        return m.doFinal();
    }

    /** 上报中途用户点了取消：马上停，不再传 */
    public static final class Cancel {
        private volatile boolean stop;
        private volatile HttpURLConnection conn;
        /** 正在传的话把连接断开，卡在发送或等回答上也停得下来 */
        public void cancel() { stop = true; HttpURLConnection c = conn; if (c != null) c.disconnect(); }
        boolean stopped() { return stop; }
    }

    /** @return 编号，像 R1228-7KQM，用户拿它来问 */
    public static String send(final File zip) throws IOException { return send(zip, null); }

    /** @param cancel 传的过程中可以取消；空 = 不能取消 */
    public static String send(final File zip, final Cancel cancel) throws IOException {
        if (!on()) throw new IOException("暂不支持直接上报，可以把日志包发给别人");
        if (zip == null || !zip.isFile()) throw new IOException("日志包不存在，请重新打包");
        if (zip.length() > MOST) throw new IOException("日志包太大，请用「发给别人」");
        /* 文件被截断时开头仍像 zip，先让系统读一遍末尾的目录，避免拿到一个没法分析的报告编号。 */
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(zip)) {
            if (z.size() == 0) throw new IOException();
        } catch (IOException e) { throw new IOException("日志包不完整，请重新打包"); }
        for (int i = 0; i < 3; i++) {
            if (cancel != null && cancel.stopped()) throw new IOException("已取消");
            Date now = new Date();
            final String id = "R" + new SimpleDateFormat("MMdd", Locale.US).format(now) + "-" + four(), key = "r/" + new SimpleDateFormat("yyyyMMdd", Locale.US).format(now) + "/" + id + ".zip";
            if (Net.run(new Net.Job<Boolean>() { @Override public Boolean run() throws IOException { return put(zip, id, key, cancel); } })) return id;
        }
        throw new IOException("服务器拒收，请稍后再试");
    }

    private static String four() {
        SecureRandom r = new SecureRandom();
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 4; i++) s.append(ABC.charAt(r.nextInt(ABC.length())));
        return s.toString();
    }

    /** @return false = 这个编号有人用了，换一个 */
    private static boolean put(File zip, String id, String key, final Cancel cancel) throws IOException {
        String cut = "----carmegaphone" + id;
        byte[] head = (field(cut, "key", key) + field(cut, "token", pass) + "--" + cut + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + id + ".zip\"\r\nContent-Type: application/zip\r\n\r\n").getBytes("UTF-8");
        byte[] tail = ("\r\n--" + cut + "--\r\n").getBytes("UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(to).openConnection();
        if (cancel != null) { cancel.conn = c; if (cancel.stopped()) { c.disconnect(); throw new IOException("已取消"); } }
        int code;
        String key2, why;
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setDoOutput(true);
            c.setInstanceFollowRedirects(false);
            c.setFixedLengthStreamingMode(head.length + zip.length() + tail.length);
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + cut);
            c.setRequestProperty("User-Agent", "car-megaphone");
            try (OutputStream o = c.getOutputStream(); InputStream in = new FileInputStream(zip)) {
                byte[] b = new byte[16384];
                o.write(head);
                for (int n; (n = in.read(b)) > 0; ) {
                    if (cancel != null && cancel.stopped()) throw new IOException("已取消");
                    o.write(b, 0, n);
                }
                o.write(tail);
            } catch (IOException e) {
                if (cancel != null && cancel.stopped()) throw new IOException("已取消");
                Log.w("Tell", "没传完: " + why(e));           // 那边没等传完就回绝了，下面看它说什么
            }
            code = c.getResponseCode();
            JSONObject r = read(code < 400 ? c.getInputStream() : c.getErrorStream());
            key2 = r.optString("key");
            why = r.optString("error");
        } catch (javax.net.ssl.SSLException e) {
            if (cancel != null && cancel.stopped()) throw new IOException("已取消");
            Log.w("Tell", "没连上: " + why(e));
            throw new IOException("连接失败，请检查日期时间或换个网络");
        } catch (IOException e) {
            if (cancel != null && cancel.stopped()) throw new IOException("已取消");
            Log.w("Tell", "没传上去: " + why(e));
            throw new IOException("上传失败，请换个网络");
        } finally {
            c.disconnect();
            if (cancel != null && cancel.conn == c) cancel.conn = null;
        }
        if (code == 200 && key2.equals(key)) return true;          // 被 Wi-Fi 登录页拦住也是 200，要看它是不是真收下了
        Log.w("Tell", "没收下: " + code + " " + why);
        if (code == 614) return false;
        throw new IOException(code == 401 ? "上报凭证已过期，请先更新软件" : code == 413 ? "日志包太大，请用「发给别人」" : "服务器拒收（" + code + "），请稍后再试");
    }

    /** 出错的原因，不带收件的地址：日志会交到别人手里 */
    static String why(IOException e) { return e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage()).replaceAll("[\\w-]+(\\.[\\w-]+)+(/[0-9a-fA-F.:]+)?(:\\d+)?", "…"); }

    private static String field(String cut, String name, String v) { return "--" + cut + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + v + "\r\n"; }

    private static JSONObject read(InputStream in) throws IOException {
        if (in == null) return new JSONObject();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        for (int n; o.size() < 65536 && (n = in.read(b)) > 0; ) o.write(b, 0, n);
        in.close();
        try { return new JSONObject(o.toString("UTF-8")); } catch (JSONException e) { return new JSONObject(); }
    }
}
