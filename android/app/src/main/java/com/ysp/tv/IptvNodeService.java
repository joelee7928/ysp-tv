package com.ysp.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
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
        // 前台服务：部分厂商 ROM(vivo OriginOS 等)会回收普通后台服务进程，
        // :iptv 进程被杀就表现为「内置服务启动不了/开了又关」。
        // 挂一条低调的常驻通知换取进程存活，服务停止时通知随之消失。
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        "iptv_service", "内置直播源服务",
                        NotificationManager.IMPORTANCE_LOW));
            }
            Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, "iptv_service")
                    : new Notification.Builder(this);
            Notification n = b.setContentTitle("内置直播源服务运行中")
                    .setContentText("聚合直播源在本机运行，关闭开关即可停止")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setOngoing(true)
                    .build();
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                startForeground(1905, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1905, n);
            }
            writeResult(app, "fg-ok", "node-fg.txt");
        } catch (Throwable t) {
            // 前台化失败不阻断服务本身，退回普通后台服务；原因落盘供设置页查看
            writeResult(app, "fg-fail: " + t, "node-fg.txt");
        }
        // 每次启动清空 Node 日志，设置页「查看内置服务日志」看的就是这一轮
        try { new FileOutputStream(new File(app.getFilesDir(), "node.log")).close(); }
        catch (Throwable ignored) {}
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    getSystemService(POWER_SERVICE);
            if (pm != null) {
                android.os.PowerManager.WakeLock wl = pm.newWakeLock(
                        android.os.PowerManager.PARTIAL_WAKE_LOCK, "ysp:iptv");
                wl.setReferenceCounted(false);
                wl.acquire();
            }
        } catch (Throwable ignored) {}
        // 心跳：每 5 秒写时间戳，设置页可判断 :iptv 进程是否被冻结/杀掉
        new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    writeResult(app, String.valueOf(System.currentTimeMillis()),
                            "node-heartbeat.txt");
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                }
            }
        }, "ysp-heartbeat").start();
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
        writeResult(app, text, RESULT_FILE);
    }

    private static void writeResult(Context app, String text, String name) {
        try {
            FileOutputStream o = new FileOutputStream(new File(app.getFilesDir(), name));
            o.write(text.getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {
        }
    }
}
