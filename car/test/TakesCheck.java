package com.car.talk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** 直接使用车机录音目录的读写路径，重新构造 Takes 模拟重启。 */
public class TakesCheck {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        System.out.println("  通过  " + what);
    }

    private static void index(File dir, String text) throws Exception {
        Files.write(new File(dir, "index.json").toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static void run(File dir) throws Exception {
        byte[] pcm = new byte[32000];
        pcm[1] = 55;
        String old = "t1700000000000_0";
        Files.write(new File(dir, old + ".pcm").toPath(), pcm);
        index(dir, "");
        Takes t = new Takes(dir);
        JSONObject row = t.json().getJSONObject(0);
        check(t.size() == 1 && t.clip(old).rate == 16000 && row.getInt("dur") == 1000
                && row.getJSONArray("wave").length() == 64 && row.getString("from").contains("16 kHz"),
                "零字节清单仍能找回旧录音，重算时长和波形并说明假定的采样率");
        t.add(new Clip(pcm, Clip.MASTER, true), "手机");
        String fresh = t.json().getJSONObject(0).getString("id");
        t = new Takes(dir);
        check(t.size() == 2 && Arrays.equals(t.clip(old).pcm, pcm) && t.clip(fresh).rate == Clip.MASTER,
                "找回后再录一句，重启仍能播放两句");
        index(dir, "[{\"id\":");
        t = new Takes(dir);
        check(t.size() == 2 && t.clip(fresh).rate == Clip.MASTER && t.json().getJSONObject(0).getString("id").equals(fresh)
                && new JSONArray(new String(Files.readAllBytes(new File(dir, "index.json").toPath()), StandardCharsets.UTF_8)).length() == 2,
                "清单被截断后按原采样率找回新录音，按时间排列并立即写回");
        t.saved(old, "问候");
        JSONArray a = new JSONArray(new String(Files.readAllBytes(new File(dir, "index.json").toPath()), StandardCharsets.UTF_8));
        JSONObject legacy = a.getJSONObject(1).put("rate", 8000).put("from", "手机");
        legacy.remove("wave");
        index(dir, new JSONArray().put(123).put(legacy).put(legacy).toString());
        t = new Takes(dir);
        check(t.size() == 2 && t.clip(fresh) != null && "问候".equals(t.json().getJSONObject(1).getString("name")),
                "部分条目损坏时保留好条目、消除重复并找回遗漏的录音");
        check(t.clip(old).rate == 8000 && t.json().getJSONObject(1).getInt("dur") == 2000
                && t.json().getJSONObject(1).getJSONArray("wave").length() == 64,
                "旧清单只丢了波形时按留下来的采样率恢复");
        t.drop(old);
        Files.delete(new File(dir, "index.json").toPath());
        t = new Takes(dir);
        check(t.size() == 1 && t.clip(old) == null && t.clip(fresh) != null, "单独删除的录音不会因清单丢失而回来");
        index(dir, "[]");
        check(new Takes(dir).size() == 0 && !new File(dir, fresh + ".pcm").exists(), "清空后的有效空清单优先");

        for (int i = 0; i < 12; i++) Files.write(new File(dir, "t" + (1000 + i) + "_0.pcm").toPath(), pcm);
        Files.write(new File(dir, "t1012_0.pcm").toPath(), new byte[1]);
        Files.write(new File(dir, "other.pcm").toPath(), pcm);
        index(dir, "broken");
        t = new Takes(dir);
        check(t.size() == Takes.KEEP && t.clip("t1002_0") != null && t.clip("t1011_0") != null
                && !new File(dir, "t1001_0.pcm").exists(), "仅找回完整的最近十句，忽略不相关文件");
        t.drop("");
        index(dir, "");
        check(new Takes(dir).size() == 0 && dir.listFiles().length == 1, "全部删除时连损坏清单遗漏的录音也清掉");
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("takes-").toFile();
        try { run(dir); }
        finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }
}
