package com.car.talk.link;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 变声的账号和音色，两个 App 共用。车机上是正在用的那份；手机上是没连车机时先填好、等连上再送过去的那份。
 *
 * 火山引擎的账号有两种：旧版控制台的 APP ID 加 Access Token，新版控制台的一个 API Key。只有一个 Key 的，APP ID 空着。
 * 账号只存在本机不备份的目录里，只发给火山引擎。界面拿到的只有 APP ID 和 Token 的末尾四位，日志和导出的包里都没有。
 */
public final class MorphSet {
    private final File file;
    /** {appid, token, voice 音色编号、空 = 不变声, at 账号是什么时候填的} */
    private volatile JSONObject now = new JSONObject();

    public MorphSet(File file) {
        this.file = file;
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            now = new JSONObject(o.toString("UTF-8"));
        } catch (IOException | JSONException ignore) { }          // 还没填过
    }

    public String appid() { return now.optString("appid"); }
    public String token() { return now.optString("token"); }
    /** 写法见车机端的 Volc.Site，例如 male_sunwukong */
    public String voice() { return now.optString("voice"); }
    public long at() { return now.optLong("at"); }
    /** 账号填过了 */
    public boolean has() { return token().length() > 0; }

    /**
     * 改账号、换音色，没带的照旧。APP ID 没换、token 空着，就还用原来那个。
     * @return 哪里不对，空 = 存好了
     */
    public synchronized String save(JSONObject b) {
        JSONObject n = new JSONObject();
        try {
            String id = clean(b.optString("appid", appid())), token = clean(b.optString("token")).replaceFirst("(?i)^bearer;?", ""), voice = b.optString("voice", voice());
            if (token.length() == 0 && id.equals(appid())) token = token();
            if (token.length() == 0) return "请填写 Access Token";
            if (!id.matches("[\\w-]{0,64}")) return "APP ID 格式不对，请重新复制";
            if (!token.matches("[!-~]{6,400}")) return "Access Token 格式不对，请重新复制";
            if (!voice.matches("((fe)?male_[a-z0-9]{2,40}(:[a-z]{2,20})?)?")) return "没有这个音色";
            boolean same = id.equals(appid()) && token.equals(token());
            n.put("appid", id).put("token", token).put("voice", voice).put("at", b.optLong("at", same ? at() : System.currentTimeMillis()));
        } catch (JSONException e) { return "保存失败，请重试"; }
        return keep(n);
    }

    private static String clean(String s) { return s.replaceAll("[\\s\\u3000]+", ""); }

    private String keep(JSONObject n) {
        try {
            if (file.getParentFile() != null) file.getParentFile().mkdirs();
            try (FileOutputStream o = new FileOutputStream(file)) { o.write(n.toString().getBytes("UTF-8")); }
        } catch (IOException e) {
            Log.w("Morph", "变声设置存不下来: " + e);
            return "保存失败，存储空间可能已满";
        }
        now = n;
        return "";
    }

    /** 账号、音色都删掉 */
    public synchronized void drop() {
        now = new JSONObject();
        if (file.exists() && !file.delete()) keep(now);
    }

    /** 整份，带 token。只在手机把自己这份送给车机时用 */
    public JSONObject whole() { return now; }

    /** 给界面看的，没有 token */
    public JSONObject json() throws JSONException {
        String t = token();
        return new JSONObject().put("has", has()).put("appid", appid()).put("tail", t.length() > 8 ? t.substring(t.length() - 4) : "").put("voice", voice());
    }
}
