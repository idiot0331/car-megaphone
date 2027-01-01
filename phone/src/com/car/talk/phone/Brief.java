package com.car.talk.phone;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;

import com.car.talk.link.AppVersion;
import com.car.talk.link.Log;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 「现在的情况」手机这一半，问 AI 时跟着问题一起发出去；车机那一半由车机端的 Brief 写。手机叫什么、文件名、打过的字都不写 */
final class Brief {
    private Brief() { }

    private static final String LIKE = "(?:CarLink|Finder|Talker|Singer|MicService|Update|Files|Voice|Ai|Mind|Morph|Book|页面|闪退): ";

    static String text(Context c, Hub h) {
        StringBuilder s = new StringBuilder("用户正在用：手机端\n\n== 手机\n");
        CarLink l = h.link;
        SharedPreferences sp = c.getSharedPreferences("phone", Context.MODE_PRIVATE);
        s.append("手机端 ").append(AppVersion.TEXT).append("，").append(Build.MANUFACTURER).append(" 手机，Android ").append(Build.VERSION.RELEASE).append("，现在是 ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        s.append("和车机：").append(l.on() ? "连着，车机端 " + AppVersion.show(l.version) : "没连着，" + (CarLink.PAIR.equals(l.phase) ? "正在等车机上点允许" : CarLink.PICK.equals(l.phase) ? "找到了车，等用户点" : l.why.length() > 0 ? l.why : CarLink.NONE.equals(l.phase) ? "没找到车机" : "正在找") + (Finder.anyLan(c) ? "" : "，手机现在没连 Wi-Fi 也没开热点")).append('\n');
        s.append("麦克风权限").append(c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ? "有" : "没有").append("，话筒").append(h.talker.always() ? "一直开着" : "open".equals(sp.getString("mode", "hold")) ? "设成点一下一直开着，现在没开" : "按住才说")
                .append("，喊话页选的是从车").append("in".equals(sp.getString("to", "out")) ? "内" : "外").append("出声").append(h.singer.on() ? "，正在当 K 歌话筒" : "")
                .append("，").append(sp.getBoolean("defer", false) ? "说完再播" : "边说边播").append("，一直开着时听").append(new String[]{"近的", "不远不近的", "远的"}[Math.max(0, Math.min(2, sp.getInt("sense", 1)))])
                .append("，手机降噪").append(on(sp.getBoolean("nr", true))).append("，屏幕常亮").append(on(sp.getBoolean("awake", true))).append('\n');
        PowerManager p = c.getSystemService(PowerManager.class);
        s.append("手机省电模式").append(on(p.isPowerSaveMode())).append(p.isIgnoringBatteryOptimizations(c.getPackageName()) ? "，后台不受限" : "，后台按系统默认的来").append('\n');
        JSONObject u = h.mine.json(AppVersion.NAME);
        s.append("手机端更新：").append(u.optString("ver").length() == 0 ? "没有新版" : "有新版 " + u.optString("ver") + (u.optBoolean("fell") ? "，更新失败，已退回" : "")).append(u.optString("why").length() == 0 ? "" : "，" + u.optString("why")).append('\n');
        String log = Log.tail(12, LIKE);
        s.append("手机最近的提醒和错误：").append(log.length() == 0 ? "没有\n" : "\n" + log);
        return s.append("\n== 车机\n").append(h.twin.facts()).toString();
    }

    private static String on(boolean b) { return b ? "开着" : "关着"; }
}
