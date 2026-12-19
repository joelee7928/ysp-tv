package com.ysp.tv;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 启动崩溃兜底与诊断。
 *
 * <p>遇到的问题：部分机型（16KB 内存页 / 新版 Android）在加载内置 Node 原生库时
 * 会直接 SIGSEGV，进程被内核杀掉，Java 层什么异常都收不到，用户看到的就是
 * 「打开就闪退，没有任何提示」。
 *
 * <p>这里做三件事：
 * <ol>
 *   <li>捕获所有未处理异常，把堆栈写到 filesDir/crash-last.txt；</li>
 *   <li>用一个 boot 标记文件判断「上次启动是否中途死掉」——原生崩溃同样能被识别；</li>
 *   <li>下次启动时把上一次的崩溃原因显示出来，方便定位。</li>
 * </ol>
 */
public final class CrashGuard {

    private static final String TAG = "ysp-crash";
    private static final String CRASH_FILE = "crash-last.txt";
    private static final String BOOT_FILE = "boot-pending.txt";

    private static volatile boolean installed;

    private CrashGuard() {}

    /**
     * 日志目录：优先外部存储的应用专属目录（/sdcard/Android/data/com.ysp.tv/files/），
     * 用户用手机自带文件管理器就能直接拿到崩溃日志；拿不到再退回内部目录。
     */
    private static File logDir(Context ctx) {
        File ext = ctx.getExternalFilesDir(null);
        return ext != null ? ext : ctx.getFilesDir();
    }

    /** 在 Application / Activity 最早期调用一次即可。 */
    public static void install(Context ctx) {
        if (installed) return;
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev =
                Thread.getDefaultUncaughtExceptionHandler();

        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    writeText(app, CRASH_FILE, describe(t, e));
                } catch (Throwable ignored) {
                }
                Log.e(TAG, "uncaught on " + t.getName(), e);
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    /**
     * 标记本次启动开始。
     *
     * @return true = 上一次启动没有正常走完（Java 崩溃或原生崩溃都可能）
     */
    public static boolean beginBoot(Context ctx) {
        Context app = ctx.getApplicationContext();
        File dir = logDir(app);
        boolean dirty = new File(dir, BOOT_FILE).exists();
        try {
            // 把系统记录的退出原因落一份到日志目录：就算接下来继续闪退、
            // 界面上的弹窗根本来不及看，用户也能用文件管理器直接打开这个文件
            String exit = lastExitInfo(app);
            if (exit.isEmpty()) exit = "（本机 Android 版本过低，无退出记录）";
            writeText(app, "exit-info.txt",
                    describeHeader() + "\n退出记录：\n" + exit);
        } catch (Throwable ignored) {
        }
        try {
            writeText(app, BOOT_FILE,
                    new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                            .format(new Date()));
        } catch (Throwable ignored) {
        }
        return dirty;
    }

    /** 界面已经正常显示，标记本次启动成功。 */
    public static void endBoot(Context ctx) {
        try {
            new File(logDir(ctx.getApplicationContext()), BOOT_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    /** 手工记录一次致命错误（onCreate 里 catch 到 Throwable 时用）。 */
    public static void recordFatal(Context ctx, Throwable t) {
        try {
            writeText(ctx.getApplicationContext(), CRASH_FILE,
                    describe(Thread.currentThread(), t));
        } catch (Throwable ignored) {
        }
    }

    /** 上次崩溃的堆栈，没有则返回空串。 */
    public static String lastCrash(Context ctx) {
        try {
            File f = new File(logDir(ctx.getApplicationContext()), CRASH_FILE);
            if (!f.exists()) return "";
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    public static void clearCrash(Context ctx) {
        try {
            new File(logDir(ctx.getApplicationContext()), CRASH_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 查询系统记录的最近几次进程退出原因。
     *
     * <p>这是定位「无提示闪退」的关键：即使是 native 崩溃（SIGSEGV 等，
     * Java 的 UncaughtExceptionHandler 抓不到），Android 也会记录，
     * 且能通过 {@link android.app.ApplicationExitInfo#getTraceInputStream()}
     * 拿到 tombstone 堆栈片段。API 30+ 可用，低版本返回空串。
     */
    public static String lastExitInfo(Context ctx) {
        if (android.os.Build.VERSION.SDK_INT < 30) return "";
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    ctx.getSystemService(Context.ACTIVITY_SERVICE);
            java.util.List<android.app.ApplicationExitInfo> list =
                    am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 5);
            if (list == null || list.isEmpty()) return "系统暂无退出记录";
            StringBuilder sb = new StringBuilder();
            boolean traceDone = false;
            for (android.app.ApplicationExitInfo e : list) {
                sb.append("· ").append(exitReasonText(e.getReason()))
                  .append("（状态码 ").append(e.getStatus()).append("，")
                  .append(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
                          .format(new Date(e.getTimestamp())))
                  .append("）\n");
                // Java / native 崩溃：导出最近一次的 trace 片段即可
                int r = e.getReason();
                boolean crashy = r == android.app.ApplicationExitInfo.REASON_CRASH
                        || r == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
                        || r == android.app.ApplicationExitInfo.REASON_ANR
                        || r == android.app.ApplicationExitInfo.REASON_SIGNALED
                        || r == android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE;
                if (crashy && !traceDone) {
                    try {
                        java.io.InputStream in = e.getTraceInputStream();
                        if (in != null) {
                            java.io.ByteArrayOutputStream bos =
                                    new java.io.ByteArrayOutputStream();
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) > 0 && bos.size() < 400000)
                                bos.write(buf, 0, n);
                            in.close();
                            if (bos.size() > 0) {
                                sb.append("  —— 崩溃堆栈片段 ——\n  ")
                                  .append(printableStrings(bos.toByteArray()))
                                  .append("\n");
                                traceDone = true;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "查询退出记录失败：" + t;
        }
    }

    /** tombstone trace 是 protobuf 二进制，提取其中可打印字符串（含堆栈函数名）。 */
    private static String printableStrings(byte[] data) {
        StringBuilder out = new StringBuilder();
        StringBuilder cur = new StringBuilder();
        for (byte b : data) {
            int c = b & 0xFF;
            if (c >= 32 && c < 127) {
                cur.append((char) c);
            } else {
                if (cur.length() >= 4) {
                    String line = cur.toString();
                    // 只留关键行：崩溃信号 + 我们自己的库/V8/libuv 帧
                    if (line.contains("SIGSEGV") || line.contains("SEGV_")
                            || line.contains("null pointer")
                            || line.contains("libnode") || line.contains("nodejs-bridge")
                            || line.contains("libc++") || line.contains("v8::")
                            || line.contains("node::") || line.contains("uv_")
                            || line.contains("ysp-") || line.contains("com.ysp")
                            || line.contains("fault") || line.contains("Abort")) {
                        out.append(line).append("\n  ");
                    }
                }
                cur.setLength(0);
                if (out.length() > 30000) break;
            }
        }
        if (cur.length() >= 4) out.append(cur);
        return out.toString();
    }

    private static String exitReasonText(int reason) {
        switch (reason) {
            case android.app.ApplicationExitInfo.REASON_CRASH:
                return "Java 崩溃（未捕获异常）";
            case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE:
                return "Native 崩溃（SIGSEGV/SIGABRT 等信号）";
            case android.app.ApplicationExitInfo.REASON_ANR:
                return "应用无响应（ANR 被杀）";
            case android.app.ApplicationExitInfo.REASON_LOW_MEMORY:
                return "系统内存不足被杀";
            case android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                return "资源占用过高被系统终止";
            case android.app.ApplicationExitInfo.REASON_USER_REQUESTED:
            case android.app.ApplicationExitInfo.REASON_USER_STOPPED:
                return "用户主动退出";
            case android.app.ApplicationExitInfo.REASON_EXIT_SELF:
                return "应用自行退出";
            case android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return "初始化失败";
            case android.app.ApplicationExitInfo.REASON_SIGNALED:
                return "被系统信号终止";
            case android.app.ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE:
            case android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED:
                return "应用包状态变化被终止";
            case android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED:
                return "依赖的进程死亡被终止";
            case android.app.ApplicationExitInfo.REASON_FREEZER:
                return "被系统冻结后终止";
            case android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE:
                return "权限变化被终止";
            default:
                return "其他原因（code=" + reason + "）";
        }
    }

    // ===================== 内部 =====================

    private static String describeHeader() {
        return "device: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE
                + " (API " + android.os.Build.VERSION.SDK_INT + ")"
                + " / abi: " + android.os.Build.SUPPORTED_ABIS[0];
    }

    private static String describe(Thread t, Throwable e) {
        StringWriter sw = new StringWriter();
        sw.write("time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(new Date()) + "\n");
        sw.write("thread: " + (t == null ? "?" : t.getName()) + "\n");
        sw.write(describeHeader() + "\n\n");
        PrintWriter pw = new PrintWriter(sw);
        e.printStackTrace(pw);
        pw.flush();
        return sw.toString();
    }

    private static void writeText(Context app, String name, String text) throws Exception {
        FileOutputStream o = new FileOutputStream(new File(logDir(app), name));
        try {
            o.write(text.getBytes("UTF-8"));
            o.flush();
        } finally {
            o.close();
        }
    }
}
