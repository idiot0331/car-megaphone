package com.car.talk;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;

import com.car.talk.link.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 伴奏曲库：把车机里能直接打开的歌找出来。
 *
 * 来源依次是：手机传来的（CarTalk/music）、系统媒体库、U 盘、常见下载目录。MV 也算歌，电影和行车记录仪的录像不算。
 * QQ 音乐等软件的加密缓存（.mflac/.qmc 等）打不开，不会列出来。
 */
final class MusicLib {
    private static final String TAG = "MusicLib";
    private static final int MAX = 2000;
    static final String CAMP = "bgm_camp", POP = "bgm_pop";
    /** 自己特意传来的，不管叫什么、多长都列出来 */
    private static final String MINE = "手机传来";

    static final class Track {
        String id, path, title, artist = "", from;
        /** 0 = 还没读过，-1 = 读不出来 */
        volatile int durMs;
        /** 有画面 */
        boolean film;
        /** 歌名、歌手的拼音首字母 */
        private String py;
        private void name(String t, String a) { title = t; artist = a; py = null; }
        JSONObject json() throws Exception {
            String p = py;
            if (p == null) py = p = Initials.of(title) + " " + Initials.of(artist);
            return new JSONObject().put("id", id).put("title", title).put("artist", artist).put("py", p)
                    .put("dur", Math.max(0, durMs)).put("from", from).put("film", film);
        }
    }

    private final Context app;
    private volatile List<Track> tracks = new ArrayList<Track>();
    private volatile boolean scanning;
    private volatile long scannedAt;

    MusicLib(Context c) { app = c.getApplicationContext(); }

    static File uploadDir(Context c) {
        try {
            File d = new File(Environment.getExternalStorageDirectory(), "CarTalk/music");
            if ((d.isDirectory() || d.mkdirs()) && d.canWrite()) return d;
        } catch (Throwable ignore) { }
        File d = c.getExternalFilesDir("music");
        if (d == null) d = new File(c.getFilesDir(), "music");
        d.mkdirs();
        return d;
    }

    /** 手机传来的歌按原文件边收边存，车内听到的是原音质。车机放不了的当场说，不留着 */
    static File receive(Context c, String name, InputStream in, long len) throws IOException {
        String n = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").replaceAll("^[. ]+", "").trim();
        boolean words = words(n);
        String no = words ? len > Lyrics.MOST ? "歌词文件太大" : "" : Formats.no(n);
        if (no.length() > 0) throw new IOException(no);
        int dot = n.lastIndexOf('.');
        String base = n.substring(0, Math.min(dot, 80)), ext = n.substring(dot);
        File dir = uploadDir(c);
        if (dir.getUsableSpace() < len + 50L * 1024 * 1024) throw new IOException("车机存储空间不足");
        File part = new File(dir, "." + System.nanoTime() + ".part"), f = new File(dir, base + ext);
        try {
            FileOutputStream o = new FileOutputStream(part);
            try {
                byte[] buf = new byte[65536];
                long left = len;
                while (left > 0) {
                    int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (r < 0) throw new IOException("传输中断，请重试");
                    o.write(buf, 0, r);
                    left -= r;
                }
            } finally { o.close(); }
            if (words) {                                        // 歌词跟歌同名才找得到，有旧的就换掉
                f.delete();
                if (!part.renameTo(f)) throw new IOException("保存失败");
                return f;
            }
            /* AIFF 之类播放器不认、我们读得了的，换成 WAV 存 */
            File wav = new File(dir, part.getName() + ".wav");
            try {
                if (PcmFile.toWav(part, wav)) {
                    ext = ".wav";
                    len = wav.length();
                    f = new File(dir, base + ext);
                    if (!wav.renameTo(part)) throw new IOException("保存失败");
                }
            } finally { wav.delete(); }
            /* 同名但不是同一个文件时另起一个名字，不覆盖 */
            for (int i = 2; f.isFile() && f.length() != len; i++) f = new File(dir, base + " " + i + ext);
            f.delete();
            if (!part.renameTo(f)) throw new IOException("保存失败");
            try { AudioDecoder.check(f.getPath()); } catch (IOException e) { f.delete(); throw e; }
        } finally {
            part.delete();
        }
        return f;
    }

    static boolean words(String name) { return name.toLowerCase(java.util.Locale.US).endsWith(".lrc"); }
    /** 删歌，旁边的歌词一起删 */
    static boolean delete(File f) {
        File w = Lyrics.beside(f);
        if (w != null && w.getParentFile().equals(f.getParentFile())) w.delete();
        return f.delete();
    }

    boolean scanning() { return scanning; }
    boolean everScanned() { return scannedAt > 0; }
    long scanSeq() { return scannedAt; }

    Track find(String id) {
        for (Track t : tracks) if (t.id.equals(id)) return t;
        for (Track t : builtins()) if (t.id.equals(id)) return t;
        return null;
    }

    /** 列表里的上一首 / 下一首；到头绕回 */
    Track step(String id, int d) {
        List<Track> all = all();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id.equals(id)) return all.get((i + d + all.size()) % all.size());
        }
        return all.isEmpty() ? null : all.get(0);
    }

    List<Track> all() {
        List<Track> a = new ArrayList<Track>(tracks);
        a.addAll(builtins());
        return a;
    }

    JSONArray json() {
        JSONArray a = new JSONArray();
        for (Track t : all()) try { a.put(t.json()); } catch (Exception ignore) { }
        return a;
    }

    /** 插着哪些盘 */
    private volatile String disks = "";
    private volatile long looked;
    private static String disks() {
        StringBuilder b = new StringBuilder();
        for (File d : UploadServer.disks()) { String[] in = d.list(); b.append(d.getPath()).append(':').append(in == null ? -1 : in.length).append(' '); }
        return b.toString();
    }
    /** 看着歌单时常来问：还没找过、U 盘插上或拔掉了，就找一遍 */
    void look() {
        long now = SystemClock.elapsedRealtime();
        if (scanning || everScanned() && now - looked < 3000) return;
        looked = now;
        if (!everScanned() || !disks().equals(disks)) scanAsync();
    }

    /** 正在拔的盘：读到一半也别再开上面的文件，见 {@link MusicEngine} */
    private volatile String leaving = "";
    void leave(String disk) { leaving = disk; looked = 0; }
    /** 这个文件在不在这个盘上。同一个盘可能挂在别的地方，认名字 */
    static boolean on(String disk, String path) { return path.startsWith(disk + "/") || path.contains("/" + new File(disk).getName() + "/"); }

    void scanAsync() {
        synchronized (this) {
            if (scanning) return;
            scanning = true;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try { tracks = scan(); }
                catch (Throwable t) { Log.w(TAG, "找歌失败: " + t); }
                finally {
                    scannedAt = Math.max(scannedAt + 1, System.currentTimeMillis());
                    scanning = false;
                }
            }
        }, "music-scan").start();
    }

    /** 先把名字都列出来，歌名、歌手、多长慢慢读：一盘几百个 MV，读完要一两分钟 */
    private List<Track> scan() throws Exception {
        disks = disks();
        leaving = "";
        Map<String, Track> known = fromMediaStore();
        List<Track> out = new ArrayList<Track>();
        Set<String> seen = new HashSet<String>();
        File sd = Environment.getExternalStorageDirectory();
        addDir(out, seen, known, uploadDir(app), 1, MINE);
        JSONArray usb = new JSONArray();
        UploadServer.scanUsb(4, usb, TUNE);
        addJson(out, seen, known, usb, "U 盘");
        String[] dirs = {"Music", "Download", "netease/cloudmusic/Music", "qqmusic/song", "kgmusic/download", "kuwo/music", "Movies"};
        for (String d : dirs) addDir(out, seen, known, new File(sd, d), 3, "车机本地");
        for (Track t : known.values()) {
            if (out.size() >= MAX) break;
            if (t.path.contains("/CarTalk/sounds/")) continue;
            if (seen.add(canon(t.path))) out.add(t);
        }
        recall(out);
        tracks = songs(out);
        for (Track t : out) if (t.durMs == 0 && (leaving.isEmpty() || !on(leaving, t.path))) readTags(t);
        remember(out);
        List<Track> songs = songs(out);
        Log.w(TAG, "找到 " + songs.size() + " 首歌");
        return songs;
    }

    /** 音效、提示音这类很短的不算歌，电影太长也不算 */
    private static List<Track> songs(List<Track> all) {
        List<Track> a = new ArrayList<Track>();
        for (Track t : all) if ((t.durMs <= 0 || t.durMs >= 30000) && (MINE.equals(t.from) || !Formats.movie(t.path, Math.max(0, t.durMs), new File(t.path).length()))) a.add(t);
        return a;
    }

    /* 读过的歌名、歌手、多长记在文件里，下次不用再读。一行一首：路径、大小和时间、多长、歌名、歌手 */
    private File book() { return new File(app.getCacheDir(), "songs.txt"); }
    private static String stamp(File f) { return f.length() + "." + f.lastModified(); }

    private void recall(List<Track> all) {
        Map<String, String[]> m = new HashMap<String, String[]>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(book()), "UTF-8"))) {
            for (String s; (s = r.readLine()) != null; ) { String[] a = s.split("\t", -1); if (a.length == 5) m.put(a[0], a); }
        } catch (IOException ignore) { }
        for (Track t : all) {
            String[] a = t.durMs == 0 ? m.get(t.path) : null;
            if (a == null || !a[1].equals(stamp(new File(t.path)))) continue;
            try { t.durMs = Integer.parseInt(a[2]); t.name(a[3], a[4]); } catch (NumberFormatException ignore) { }
        }
    }
    private void remember(List<Track> all) {
        StringBuilder b = new StringBuilder();
        for (Track t : all) if (t.path.indexOf('\t') < 0) b.append(t.path).append('\t').append(stamp(new File(t.path))).append('\t').append(t.durMs).append('\t').append(t.title.replaceAll("\\s", " ")).append('\t').append(t.artist.replaceAll("\\s", " ")).append('\n');
        try (FileOutputStream o = new FileOutputStream(book())) { o.write(b.toString().getBytes("UTF-8")); } catch (IOException ignore) { }
    }

    private static final UploadServer.Want TUNE = new UploadServer.Want() { @Override public boolean ok(String n) { return Formats.tune(n); } };

    private Map<String, Track> fromMediaStore() {
        Map<String, Track> m = new HashMap<String, Track>();
        Cursor c = null;
        try {
            c = app.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.TITLE,
                            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION},
                    null, null, MediaStore.Audio.Media.TITLE);
            while (c != null && c.moveToNext()) {
                String p = c.getString(0);
                if (p == null || !new File(p).isFile()) continue;
                Track t = make(p, "车机本地");
                String ar = c.getString(2);
                t.name(c.getString(1) != null ? c.getString(1) : t.title, ar != null && !"<unknown>".equals(ar) ? ar : "");
                t.durMs = c.getInt(3);
                m.put(canon(p), t);
            }
        } catch (Throwable t) {
            Log.w(TAG, "读系统媒体库失败（可能没有存储权限）: " + t);
        } finally {
            if (c != null) c.close();
        }
        return m;
    }

    private void addDir(List<Track> out, Set<String> seen, Map<String, Track> known, File dir, int depth, String from) {
        JSONArray a = new JSONArray();
        if (dir != null && dir.isDirectory()) UploadServer.walk(dir, 0, depth, a, TUNE);
        addJson(out, seen, known, a, from);
    }

    private void addJson(List<Track> out, Set<String> seen, Map<String, Track> known, JSONArray a, String from) {
        for (int i = 0; i < a.length() && out.size() < MAX; i++) {
            String p = a.optJSONObject(i) == null ? "" : a.optJSONObject(i).optString("path", "");
            /* 不到 60 KB 的装不下一首歌：没下完的、改了后缀的都在这里滤掉 */
            if (p.length() == 0 || a.optJSONObject(i).optLong("size") < 60000 || p.contains("/CarTalk/sounds/") || !MINE.equals(from) && Formats.dashcam(p) || !seen.add(canon(p))) continue;
            Track t = known.get(canon(p));
            if (t == null) t = make(p, from);
            t.from = from;
            out.add(t);
        }
    }

    private static Track make(String path, String from) {
        Track t = new Track();
        t.path = path;
        t.film = Formats.film(path);
        t.id = "m" + Integer.toHexString(path.hashCode());
        String n = new File(path).getName();
        int dot = n.lastIndexOf('.');
        t.title = dot > 0 ? n.substring(0, dot) : n;
        t.from = from;
        return t;
    }

    /** 读不出多长的记成 -1，免得每次都再读 */
    private static void readTags(Track t) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        int ms = -1;
        try {
            r.setDataSource(t.path);
            String n = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE), a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                    s = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            /* 视频里写的名字多半是软件自己加的，还是文件名准 */
            t.name(n != null && n.trim().length() > 0 && !t.film ? n.trim() : t.title, a == null ? t.artist : a.trim());
            if (s != null && Integer.parseInt(s) > 0) ms = Integer.parseInt(s);
        } catch (Throwable ignore) {
        } finally {
            t.durMs = ms;
            try { r.release(); } catch (Throwable ignore) { }
        }
    }

    private static String canon(String p) {
        try { return new File(p).getCanonicalPath(); } catch (IOException e) { return p; }
    }

    // ---------------------------------------------------------------- 自带节拍

    private List<Track> builtins() {
        List<Track> a = new ArrayList<Track>();
        a.add(builtin(CAMP, "露营节拍"));
        a.add(builtin(POP, "慢歌和弦"));
        return a;
    }

    private Track builtin(String id, String title) {
        Track t = new Track();
        t.id = id;
        t.title = title;
        t.from = "自带";
        t.durMs = 176000;
        t.path = new File(app.getCacheDir(), id + "_v2.wav").getAbsolutePath();
        return t;
    }

    /** 自带节拍第一次用时才生成文件（8 秒一段循环 22 遍） */
    static void materialize(Track t) throws IOException {
        if (!t.id.startsWith("bgm_")) return;
        File f = new File(t.path);
        int rate = 22050;
        byte[] loop = null;
        long want = 44L + 22L * 8 * rate * 2;
        if (f.length() == want) return;
        loop = BuiltinSounds.bgmLoopPcm(t.id, rate);
        FileOutputStream o = new FileOutputStream(f);
        try {
            o.write(WavUtil.wavHeader(22 * 8 * rate * 2, rate));
            for (int i = 0; i < 22; i++) o.write(loop, 0, 8 * rate * 2);
        } finally { o.close(); }
    }
}
