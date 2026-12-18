package com.ysp.tv;

import android.content.Context;
import android.util.Log;

/**
 * 内置 Node 直播源服务的开关与设备兼容性判断。
 *
 * <p>背景：内置服务依赖 nodejs-mobile 提供的预编译 {@code libnode.so}，
 * 那个库是按 <b>4KB 内存页</b>链接的（PT_LOAD 的 p_align = 0x1000）。
 * Android 15 起有设备把内存页配成 16KB，此时这种 .so 的段偏移
 * 无法满足 {@code p_offset ≡ p_vaddr (mod 16384)}，dlopen 会直接
 * SIGSEGV/SIGBUS —— 进程当场被内核杀掉，Java 层连异常都收不到。
 *
 * <p>所以这里先查设备页大小，不兼容就彻底不去碰原生库，只在界面上说明原因，
 * 避免用户看到「打开就闪退、毫无提示」。
 *
 * <p>默认关闭：v1.3 之前是启动即自动解压 43MB 并加载原生库，任何不兼容
 * 都会变成启动闪退。现在改成显式开启，内置 48 个央视频道不受影响。
 */
public final class BuiltinService {

    private static final String TAG = "ysp-builtin";
    private static final String PREFS = "ysp_tv_prefs";
    private static final String KEY_ENABLED = "builtin_node_enabled";

    private BuiltinService() {}

    /** 用户是否开启了内置服务（默认关）。 */
    public static boolean enabled(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context ctx, boolean on) {
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply();
    }

    /** 设备内存页大小（字节）。取不到时按 4096 计。 */
    public static int pageSize() {
        int cached = pageCache;
        if (cached > 0) return cached;
        int v = 0;
        try {
            v = (int) android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
        } catch (Throwable t) {
            Log.w(TAG, "sysconf(_SC_PAGESIZE) failed", t);
        }
        if (v <= 0) {
            // 兜底：走 toybox 的 getconf
            try {
                java.lang.Process p = Runtime.getRuntime().exec(new String[]{
                        "/system/bin/getconf", "PAGESIZE"});
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                String line = r.readLine();
                r.close();
                p.destroy();
                if (line != null) v = Integer.parseInt(line.trim());
            } catch (Throwable t) {
                Log.w(TAG, "getconf PAGESIZE failed", t);
            }
        }
        if (v <= 0) v = 4096;
        pageCache = v;
        return v;
    }

    private static volatile int pageCache = 0;

    /**
     * 内置 Node 运行时能否在本机加载。
     *
     * <p>libnode.so 只按 4KB 页链接，页大小 > 4KB 的设备（16KB 页）无法加载。
     */
    public static boolean runtimeCompatible() {
        return pageSize() <= 4096;
    }

    /** 给设置界面看的一段设备信息。 */
    public static String deviceReport(Context ctx) {
        int ps = pageSize();
        StringBuilder sb = new StringBuilder();
        sb.append("机型：").append(android.os.Build.MANUFACTURER).append(' ')
          .append(android.os.Build.MODEL).append('\n');
        sb.append("系统：Android ").append(android.os.Build.VERSION.RELEASE)
          .append("（API ").append(android.os.Build.VERSION.SDK_INT).append("）\n");
        sb.append("内存页：").append(ps / 1024).append(" KB\n");
        sb.append("内置服务：").append(runtimeCompatible()
                ? "可用" : "本机不兼容（需要 4KB 页）");
        return sb.toString();
    }
}
