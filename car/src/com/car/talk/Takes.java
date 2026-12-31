package com.car.talk;

import android.content.Context;

import com.car.talk.link.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 最近说过的 10 句。车机说的、手机说的，松手播出、边说边播、录音试听都算；第 11 句进来，最早的那句就没了。
 * 挑中哪句，点一下就存进行车语。只放在软件自己的目录里，不进日志包。
 */
final class Takes {
    static final int KEEP = 10;
    private static final String TAG = "Takes";
    /** 老录音的编号只有时间和序号。新录音带上采样率，丢了清单也能按原速播放。 */
    private static final Pattern ID = Pattern.compile("t(\\d{1,18})_(\\d{1,9})(?:_(\\d{4,5}))?");

    private static Takes I;
    static synchronized Takes get(Context c) {
        if (I == null) I = new Takes(new File(c.getFilesDir(), "takes"));
        return I;
    }

    private static final class One {
        String id, from, name;
        long at;
        int ms, rate, order;
        JSONArray wave;
    }

    private final File dir;
    /** 新的在前 */
    private final List<One> list = new ArrayList<One>();
    /** 变一次加一，界面靠它知道该重拉了 */
    private volatile int seq;

    Takes(File dir) {
        this.dir = dir;
        dir.mkdirs();
        boolean damaged = false;
        try {
            JSONArray a = new JSONArray(new String(read(new File(dir, "index.json")), "UTF-8"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null || !load(o.optString("id"), o)) damaged = true;
            }
        } catch (Exception e) { damaged = true; }
        File[] all = dir.listFiles();
        if (all == null) return;
        if (damaged) {
            for (File f : all) {
                String name = f.getName();
                if (name.endsWith(".pcm")) load(name.substring(0, name.length() - 4), new JSONObject());
            }
            if (list.isEmpty()) return;
            Collections.sort(list, new Comparator<One>() {
                @Override public int compare(One a, One b) {
                    return a.at == b.at ? Integer.compare(b.order, a.order) : Long.compare(b.at, a.at);
                }
            });
            trim();
            save();
        } else {
            // 完好的清单（包括主动清空后的 []）为准，存到一半断电的文件才清掉。
            trim();
            for (File f : all) if (f.getName().endsWith(".pcm") && byId(f.getName().replace(".pcm", "")) == null) f.delete();
        }
    }

    /** 能读的都留下，返回清单里这一项是否完整。老的裸 PCM 无法推断采样率，沿用车机录音默认值。 */
    private boolean load(String id, JSONObject o) {
        Matcher m = ID.matcher(id);
        if (!m.matches() || byId(id) != null) return false;
        File f = file(id);
        long bytes = f.length();
        // 16 位单声道，最长是手机传来的 5 分钟（AudioDecoder）。
        if (!f.isFile() || bytes == 0 || bytes % 2 != 0 || bytes > 300L * Clip.MASTER * 2) return false;
        One t = new One();
        t.id = id;
        t.at = Long.parseLong(m.group(1));
        t.order = Integer.parseInt(m.group(2));
        t.rate = m.group(3) == null ? o.optInt("rate") : Integer.parseInt(m.group(3));
        t.from = o.optString("from", "找回的录音");
        if (t.rate < 8000 || t.rate > 48000) {
            t.rate = Mic.RATE;
            t.from = "找回的录音（按 16 kHz）";
        }
        t.ms = (int) (bytes * 500 / t.rate);
        t.name = o.optString("name");
        t.wave = o.optJSONArray("wave");
        boolean intact = t.rate == o.optInt("rate") && t.at == o.optLong("at")
                && t.ms == o.optInt("ms", -1) && t.wave != null && t.wave.length() == 64;
        if (!intact) {
            try { t.wave = SoundLib.envelope(read(f), 64); }
            catch (IOException e) { Log.w(TAG, "暂时读不出录音波形: " + e); }
        }
        list.add(t);
        return intact;
    }

    int seq() { return seq; }
    synchronized int size() { return list.size(); }

    /**
     * 收一句。
     * @param from 哪台手机说的，空 = 车里
     */
    synchronized void add(Clip c, String from) {
        One t = new One();
        t.at = System.currentTimeMillis();
        int n = seq;
        do { t.id = "t" + t.at + "_" + n++ + "_" + c.rate; } while (file(t.id).exists());
        t.ms = c.ms();
        t.rate = c.rate;
        t.from = from;
        t.name = "";
        t.wave = SoundLib.envelope(c.pcm, 64);
        try { write(file(t.id), c.pcm); }
        catch (IOException e) { Log.w(TAG, "这一句没留下来: " + e); return; }
        list.add(0, t);
        trim();
        save();
    }

    private void trim() {
        while (list.size() > KEEP) file(list.remove(list.size() - 1).id).delete();
    }

    synchronized Clip clip(String id) {
        One t = byId(id);
        if (t == null) return null;
        try { return new Clip(read(file(id)), t.rate, true); }
        catch (IOException e) { Log.w(TAG, "读不出这一句: " + e); return null; }
    }

    /** 已经存进行车语了，叫什么名字 */
    synchronized void saved(String id, String name) {
        One t = byId(id);
        if (t == null) return;
        t.name = name;
        save();
    }

    /** @param id 空 = 全部清掉 */
    synchronized void drop(String id) {
        if (id.length() == 0) {
            list.clear();
            File[] all = dir.listFiles();
            if (all != null) for (File f : all) if (f.getName().endsWith(".pcm")) f.delete();
        } else {
            One t = byId(id);
            if (t != null) { list.remove(t); file(t.id).delete(); }
        }
        save();
    }

    synchronized JSONArray json() throws Exception {
        JSONArray a = new JSONArray();
        for (One t : list) a.put(new JSONObject().put("id", t.id).put("at", t.at).put("dur", t.ms).put("from", t.from).put("name", t.name).put("wave", t.wave));
        return a;
    }

    private One byId(String id) {
        for (One t : list) if (t.id.equals(id)) return t;
        return null;
    }

    private File file(String id) { return new File(dir, id.replaceAll("[^\\w]", "") + ".pcm"); }

    /** 先写临时文件再改名：车机随时可能断电 */
    private void save() {
        seq++;
        try {
            JSONArray a = new JSONArray();
            for (One t : list) a.put(new JSONObject().put("id", t.id).put("at", t.at).put("ms", t.ms).put("rate", t.rate).put("from", t.from).put("name", t.name).put("wave", t.wave));
            File tmp = new File(dir, "index.tmp");
            write(tmp, a.toString().getBytes("UTF-8"));
            File to = new File(dir, "index.json");
            /* 安卓改名会盖掉旧的，Windows 上跑测试时不会，要先删 */
            if (!tmp.renameTo(to) && !(to.delete() && tmp.renameTo(to))) throw new IOException("改名失败");
        } catch (Exception e) { Log.w(TAG, "清单没存上: " + e); }
    }

    private static void write(File f, byte[] b) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); }
    }

    private static byte[] read(File f) throws IOException {
        byte[] b = new byte[(int) f.length()];
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) { in.readFully(b); }
        return b;
    }
}
