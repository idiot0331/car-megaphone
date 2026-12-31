package com.car.talk;

import android.content.Context;

import com.car.talk.link.Log;

import org.json.JSONException;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 排查问题用的一包，手机来取、上报问题时才现做：
 * 车上各处的状态、车辆信号的流水、车外系统的日志、软件的操作记录和运行记录、检查结果、车机情况、车型配置、信号记忆库、黑匣子。
 */
final class LogPack {
    /** 上报最多收 8 MB，手机还要加上它自己的。黑匣子从新到旧放，放到这么大为止 */
    private static final long ROOM = 6500 << 10;

    private LogPack() { }

    /** 要二三十秒，车外系统要一条条问；翻车外日志另开一条连接，同时做。@param say 上报问题时写的哪里不对，没有就是空 */
    static synchronized File make(Context c, String say) throws IOException {
        /* 车机直接上报和手机导出可能同时进行。给每次发送单独的文件，前一份读完以后由调用方删除。 */
        File f = File.createTempFile("report-", ".zip", c.getCacheDir());
        CarState car = Scenes.get(c).car();
        final Context app = c.getApplicationContext();
        FutureTask<String> dump = new FutureTask<String>(new Callable<String>() { @Override public String call() { return CarDump.text(); } });
        FutureTask<String> deep = new FutureTask<String>(new Callable<String>() { @Override public String call() { return CarProbe.deepReport(app, VehicleMonitor.vendorSummary()); } });
        new Thread(dump, "car-dump").start();
        new Thread(deep, "car-probe").start();
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f))) {
            if (say.length() > 0) put(z, "哪里不对.txt", say + "\n");
            put(z, "车机/车辆状态.txt", car.parts());
            z.putNextEntry(new ZipEntry("车机/操作记录.txt"));
            Log.copyActs(z);
            z.putNextEntry(new ZipEntry("车机/运行记录.txt"));
            Log.copy(z);
            put(z, "车机/检查结果.txt", Diag.text(c));
            put(z, "车机/车机情况.txt", HeadUnit.text(c));
            put(z, "车机/车机指纹.json", CarProbe.fingerprintJson(c, Cars.now(c).id, VehicleMonitor.discoveredCount(), VehicleMonitor.toy()));
            try { put(z, "车机/深度探测.txt", deep.get(12, TimeUnit.SECONDS)); }
            catch (TimeoutException e) { deep.cancel(true); put(z, "车机/深度探测.txt", "深度探测超时未完成（12s）\n"); }
            catch (InterruptedException | ExecutionException e) { Log.w("LogPack", "深度探测没放进去: " + e); }
            for (Map.Entry<String, String> e : HeadUnit.sounds().entrySet()) put(z, "车机/声音配置/" + e.getKey(), e.getValue());
            z.putNextEntry(new ZipEntry("车机/车辆信号记录.txt"));
            CarState.copyFlow(z);
            try { put(z, "车机/车外系统日志.txt", dump.get(30, TimeUnit.SECONDS)); }
            catch (TimeoutException e) { dump.cancel(true); put(z, "车机/车外系统日志.txt", "车外系统日志读取超时未完成（30s）\n"); }
            catch (InterruptedException | ExecutionException e) { Log.w("LogPack", "车外系统的日志没放进去: " + e); }
            try { put(z, "车机/车型配置.json", Cars.export(c, Cars.now(c).name, car.learned()).json().toString(1)); }
            catch (JSONException | IOException e) { Log.w("LogPack", "车型配置没放进去: " + e); }
            put(z, "车机/信号记忆库.json", Scenes.get(c).book().text());
            List<File> all = new ArrayList<File>();
            for (String k : new String[]{BlackBox.LEARN, BlackBox.TRIAL, BlackBox.BOOT, BlackBox.LOCK}) all.addAll(BlackBox.list(k));
            Collections.sort(all, new Comparator<File>() { @Override public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); } });
            for (File s : all) {
                z.closeEntry();
                if (f.length() > ROOM) break;
                z.putNextEntry(new ZipEntry("车机/" + s.getName()));
                InputStream in = new FileInputStream(s);
                try { byte[] b = new byte[16384]; for (int k; (k = in.read(b)) > 0; ) z.write(b, 0, k); } finally { in.close(); }
            }
        } catch (IOException | RuntimeException e) { f.delete(); throw e; }
        return f;
    }

    private static void put(ZipOutputStream z, String name, String text) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes("UTF-8"));
    }
}
