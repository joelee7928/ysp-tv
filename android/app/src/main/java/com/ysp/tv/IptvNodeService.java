package com.ysp.tv;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 内置 Node 服务的宿主，运行在独立进程（manifest 声明 android:process=":iptv"）。
 *
 * <p>libnode.so 一旦 native 崩溃（V8 JIT / 内存页不兼容 / SELinux 限制等），
 * 死的只是这个进程——主界面进程持有 ServiceConnection，会在
 * onServiceDisconnected 里收到通知并自动关闭开关，App 不再整体闪退。
 * 主进程通过 filesDir/node-result.txt 感知启动成败（跨进程共享）。
 */
public class IptvNodeService extends Service {

    private static final String RESULT_FILE = "node-result.txt";

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                String err = NodeRunner.startSync(app);
                writeResult(app, err == null ? "ok" : "error: " + err);
            }
        }, "ysp-node-boot").start();
        // NOT_STICKY：崩了不要让系统静默重启重跑，由用户在设置里重新开启
        return START_NOT_STICKY;
    }

    /** 结果文件（主进程读取）。 */
    static File resultFile(Context c) {
        return new File(c.getFilesDir(), RESULT_FILE);
    }

    private static void writeResult(Context app, String text) {
        try {
            FileOutputStream o = new FileOutputStream(resultFile(app));
            o.write(text.getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {
        }
    }
}
