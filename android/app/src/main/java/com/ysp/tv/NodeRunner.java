package com.ysp.tv;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import com.janeasystems.rn_nodejs_mobile.RNNodeJsMobileModule;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 内置 Node.js 运行时 + iptv 服务启动器。
 *
 * <p>assets/iptv.zip 里是 akiralereal/iptv 的完整运行代码（含纯 JS 依赖）。
 * 首次启动解压到 filesDir/iptv；数据目录固定在 filesDir/iptv-data（通过
 * mdataDir 环境变量注入，见 bootstrap.mjs），服务代码更新不会碰用户配置。
 *
 * <p>更新流程（Updater.java）只替换 filesDir/iptv，节点进程内无法热重启，
 * 更新后提示用户重启应用生效。
 */
public final class NodeRunner {

    private static final String TAG = "ysp-node";
    private static final String CODE_DIR = "iptv";
    private static final String DATA_DIR = "iptv-data";
    /** 记录已解压代码对应的 App versionCode，升级 App 后强制重新解压。 */
    private static final String MARKER = ".installed-version";

    private static final AtomicBoolean started = new AtomicBoolean(false);
    private static volatile boolean ready = false;

    /** 解压完成（node 可能还没起）的回调。 */
    public interface ExtractCallback {
        void onExtracted(boolean ok, String error);
    }

    private NodeRunner() {}

    public static File codeDir(Context ctx) {
        return new File(ctx.getFilesDir(), CODE_DIR);
    }

    public static File dataDir(Context ctx) {
        return new File(ctx.getFilesDir(), DATA_DIR);
    }

    public static boolean isStarted() { return started.get(); }
    public static boolean isReady() { return ready; }

    /**
     * 启动整条链：解压（如需）→ 起 Node 线程跑 iptv 服务。
     * 幂等；解压在调用线程执行（建议后台线程）。
     */
    public static synchronized void start(final Context ctx, final ExtractCallback cb) {
        final Context app = ctx.getApplicationContext();
        if (started.getAndSet(true)) {
            if (cb != null) cb.onExtracted(true, null);
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    extractIfNeeded(app);
                    launchNode(app);
                } catch (Throwable t) {
                    Log.e(TAG, "node start failed", t);
                    err = String.valueOf(t);
                }
                final String fe = err;
                if (cb != null) cb.onExtracted(fe == null, fe);
            }
        }, "ysp-node-extract").start();
    }

    /**
     * 同步执行整条启动链（供独立进程的 {@link IptvNodeService} 调用）。
     * 返回 null = 成功（Node 已在起跑，就绪要靠 HTTP 轮询）；否则为错误描述。
     */
    static void bootLog(Context ctx, String msg) {
        try {
            FileOutputStream o = new FileOutputStream(
                    new File(ctx.getFilesDir(), "node.log"), true);
            o.write(("[boot] " + msg + "\n").getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {}
    }

    public static String startSync(Context ctx) {
        final Context app = ctx.getApplicationContext();
        bootLog(app, "startSync pid=" + android.os.Process.myPid());
        if (started.getAndSet(true)) { bootLog(app, "already started"); return null; }
        try {
            bootLog(app, "extractIfNeeded begin");
            extractIfNeeded(app);
            bootLog(app, "extractIfNeeded done, launchNode");
            launchNode(app);
            bootLog(app, "launchNode returned");
            return null;
        } catch (Throwable t) {
            bootLog(app, "startSync failed: " + t);
            Log.e(TAG, "node start failed", t);
            started.set(false);
            return String.valueOf(t);
        }
    }

    // ===================== 解压 =====================

    private static void extractIfNeeded(Context ctx) throws Exception {
        File dst = codeDir(ctx);
        File marker = new File(dst, MARKER);
        int vc = versionCode(ctx);
        boolean need = true;
        if (marker.exists()) {
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.FileReader(marker));
                String v = r.readLine();
                r.close();
                need = !("app" + vc + "-node").equals(v)
                        && !("app" + vc + "-node-upd").equals(v);
            } catch (Throwable ignored) {}
        }
        if (!need && (!new File(dst, "bootstrap.mjs").exists()
                || !new File(dst, "app.js").exists()
                || !new File(dst, "node_modules").isDirectory())) {
            bootLog(ctx, "code dir incomplete despite marker, re-extract");
            need = true;
        }
        if (!need) { validateDataDir(ctx); return; }

        // 清掉旧代码目录（数据目录不动）
        deleteRecursively(dst);
        dst.mkdirs();

        InputStream in = ctx.getAssets().open("iptv.zip");
        try {
            unzip(in, dst);
        } finally {
            in.close();
        }
        writeMarker(marker, "app" + vc + "-node");
        Log.i(TAG, "iptv extracted to " + dst);
    }

    /** 服务端代码更新（Updater 下载新版本）后调用：不重解压内置 zip，只打标记。 */
    public static void markUpdatedCode(Context ctx, String suffix) {
        try {
            File marker = new File(codeDir(ctx), MARKER);
            int vc = versionCode(ctx);
            writeMarker(marker, "app" + vc + "-node" + (suffix == null ? "" : suffix));
        } catch (Throwable ignored) {}
    }

    /** 判断是否需要重新解压内置代码（升级 App 后）。 */
    public static boolean needsExtract(Context ctx) {
        File marker = new File(codeDir(ctx), MARKER);
        if (!marker.exists()) return true;
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader(marker));
            String v = r.readLine();
            r.close();
            return v == null || !v.startsWith("app" + versionCode(ctx) + "-node");
        } catch (Throwable t) {
            return true;
        }
    }

    private static void writeMarker(File f, String v) throws IOException {
        FileOutputStream o = new FileOutputStream(f);
        o.write(v.getBytes("UTF-8"));
        o.close();
    }

    private static int versionCode(Context ctx) {
        try {
            PackageInfo p = ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), 0);
            return p.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] cs = f.listFiles();
        if (cs != null) {
            for (File c : cs) deleteRecursively(c);
        }
        f.delete();
    }

    private static void unzip(InputStream in, File dst) throws IOException {
        ZipInputStream z = new ZipInputStream(in);
        byte[] buf = new byte[65536];
        try {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File out = new File(dst, sanitize(e.getName()));
                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("mkdirs failed: " + parent);
                }
                FileOutputStream o = new FileOutputStream(out);
                try {
                    int k;
                    while ((k = z.read(buf)) > 0) o.write(buf, 0, k);
                } finally {
                    o.close();
                }
                z.closeEntry();
            }
        } finally {
            z.close();
        }
    }

    /** 防 zip 路径穿越（../）。 */
    private static String sanitize(String name) {
        String n = name.replace('\\', '/');
        while (n.startsWith("/") || n.startsWith("../") || n.contains("/../")) {
            n = n.startsWith("/") ? n.substring(1)
                    : n.replace("../", "").replace("/../", "/");
        }
        return n;
    }

    /** 数据目录里损坏的 JSON 会让 app.js 启动即抛错退出(rc=1)。逐个校验顶层
     *  .json，损坏的改名 .bak 保留现场，服务用默认配置重建。 */
    static void validateDataDir(Context ctx) {
        File data = dataDir(ctx);
        File[] fs = data.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (!f.isFile() || !f.getName().endsWith(".json") || f.length() == 0) continue;
            try {
                byte[] buf = new byte[(int) Math.min(f.length(), 4 * 1024 * 1024)];
                FileInputStream in = new FileInputStream(f);
                int off = 0, n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
                in.close();
                new org.json.JSONTokener(new String(buf, 0, off, "UTF-8")).nextValue();
            } catch (Throwable e) {
                File bak = new File(data, f.getName() + ".bak-" + System.currentTimeMillis());
                bootLog(ctx, "corrupt data file " + f.getName() + " -> " + bak.getName() + " (" + e + ")");
                if (!f.renameTo(bak)) f.delete();
            }
        }
    }

    /** Node 退出后 :iptv 进程必须跟着死，否则主进程永远等在 40%。
     *  首次快速失败：备份整个数据目录、清空、写重试标记后自杀，
     *  主进程收到断开后自动重启服务一次（干净数据重试）。 */
    static void onNodeExit(Context ctx, int rc, long uptimeMs) {
        bootLog(ctx, "node exited rc=" + rc + " uptimeMs=" + uptimeMs);
        File retried = new File(ctx.getFilesDir(), "node-retried.txt");
        if (rc != 0 && uptimeMs < 180000 && !retried.exists()) {
            try {
                writeMarker(retried, String.valueOf(System.currentTimeMillis()));
                File data = dataDir(ctx);
                File bak = new File(ctx.getFilesDir(),
                        "iptv-data-bak-" + System.currentTimeMillis());
                if (data.exists() && !data.renameTo(bak)) deleteRecursively(data);
                // 代码目录也强制重解压，排除解压损坏
                new File(codeDir(ctx), MARKER).delete();
                writeMarker(new File(ctx.getFilesDir(), "node-retry-pending.txt"), "1");
                bootLog(ctx, "first failure: data backed up to " + bak.getName()
                        + ", requesting one clean retry");
            } catch (Throwable e) {
                bootLog(ctx, "retry prep failed: " + e);
            }
        }
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    // ===================== 启动 Node =====================

    private static void launchNode(Context ctx) {
        final Context app = ctx.getApplicationContext();
        File code = codeDir(app);
        File data = dataDir(app);
        data.mkdirs();
        validateDataDir(app);

        final RNNodeJsMobileModule mod = new RNNodeJsMobileModule();
        try {
            mod.registerNodeDataDirPath(data.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "registerNodeDataDirPath failed", t);
        }

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // bootstrap.mjs 先设 mdataDir/process.chdir，再动态 import app.js
                    String[] args = {
                            "node",
                            // --jitless：关掉 V8 JIT。JIT 需要匿名可执行内存
                            // (execmem)，Android 16/17 与部分厂商 ROM(vivo 等)
                            // 即使 targetSdk 28 也不再放行，进程会被 SELinux
                            // 直接杀掉，表现为「内置服务启动不了」。iptv 服务
                            // 是 I/O 型负载，无 JIT 性能足够。
//                            "--jitless",
                            // 电视盒子内存有限，给服务端进程设个堆上限
                            "--max-old-space-size=384",
                            new File(code, "bootstrap.mjs").getAbsolutePath(),
                            "--data-dir", data.getAbsolutePath(),
                    };
                    String modulesPath = new File(code, "node_modules").getAbsolutePath();
                    try {
                        android.system.Os.setenv("YSP_NODE_LOG",
                                new File(app.getFilesDir(), "node.log").getAbsolutePath(), true);
                    } catch (Throwable ignored) {}
                    bootLog(app, "calling startNodeWithArguments");
                    long t0 = System.currentTimeMillis();
                    int rc = mod.startNodeWithArguments(args, modulesPath, true);
                    Log.w(TAG, "node exited with " + rc);
                    onNodeExit(app, rc, System.currentTimeMillis() - t0);
                } catch (Throwable t) {
                    bootLog(app, "node crash: " + t);
                    Log.e(TAG, "node crash", t);
                }
            }
        }, "ysp-node-main").start();
    }
}
