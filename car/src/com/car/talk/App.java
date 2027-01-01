package com.car.talk;

import android.app.Application;
import android.os.Build;
import android.os.SystemClock;

import com.car.talk.link.AppVersion;
import com.car.talk.link.Log;
import com.car.talk.link.Update;

import java.io.File;

/** 不管是界面、悬浮球服务还是开机广播把软件拉起来的，都先把运行记录打开 */
public final class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        /* 车机睡着的时候也要走：睡了一夜，昨晚响过多久就不该再算 */
        Fuse.clock = new Fuse.Clock() { @Override public long ms() { return SystemClock.elapsedRealtime(); } };
        Log.open(new File(getFilesDir(), "log"), "==== 车机端 " + AppVersion.TEXT + " 启动，" + Build.MANUFACTURER + " " + Build.MODEL + "，Android " + Build.VERSION.RELEASE + "，系统 " + Build.DISPLAY);
        Log.i("更新", Update.about(this));
    }
}
