package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * App 整包自更新（发布模式参考 cqshushu/iptv-player）。
 *
 * <p>从 GitHub Release 查最新版本，按设备类型（TV / 手机）挑对应 APK，
 * 下载到应用缓存后调系统安装器安装。这是「App 升级」；内置 iptv 服务端
 * 的代码热更新仍走 {@link Updater}，两者互不干扰。
 *
 * <p>Release 约定（与参考项目一致）：
 * <ul>
 *   <li>tag 用 {@code v<版本>}，版本号递增；</li>
 *   <li>APK 附件名含 {@code -tv} 或 {@code -mobile} 关键词，用于按设备选包；</li>
 *   <li>Release 正文（body）会显示在更新弹窗里。</li>
 * </ul>
 */
public final class AppUpdater {

    public interface Listener {
        /** 主线程回调：发现新版本。 */
        void onUpdateAvailable(String current, String latest, String body, String apkName);

        /** 主线程回调：检查/下载结果。ok=true 表示已触发安装。 */
        void onDone(boolean ok, String message);
    }

    private static final String TAG = "ysp-appupd";
    private static final String PREFS = "ysp_tv_prefs";
    private static final String KEY_LAST_APP_CHECK = "app_upd_last";
    private static final String KEY_SKIP_APP = "app_upd_skip";
    private static final String KEY_DOWNLOAD_MIRROR = "app_upd_mirror";
    private static final String KEY_AUTO_DISABLED = "app_upd_auto_disabled";

    /**
     * 下载线路：空前缀 = 直连 GitHub 官方地址；其余为第三方加速镜像
     * （在官方下载地址前加前缀）。直连在国内常很慢甚至不通，故在升级
     * 弹窗里让用户选，选加速时下载失败会自动回退直连重试一次。
     */
    private static final String[] MIRROR_LABELS = {
            "直连 GitHub（官方）",
            "第三方加速（gh-proxy.com）",
    };
    private static final String[] MIRROR_PREFIXES = {
            "",
            "https://gh-proxy.com/",
    };

    private static final String RELEASES_API =
            "https://api.github.com/repos/joelee7928/ysp-tv/releases/latest";

    private static final long CHECK_INTERVAL_MS = 30 * 60 * 1000L; // 30min, was 12h causing missed same-day releases
    private static final int TIMEOUT_MS = 30_000;

    private static final ExecutorService pool = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean busy = new AtomicBoolean(false);

    private AppUpdater() {}

    /** 是否电视形态（依据 Leanback / UI 模式判断）。 */
    private static boolean isTv(Context ctx) {
        android.content.pm.PackageManager pm = ctx.getPackageManager();
        return pm.hasSystemFeature("android.software.leanback")
                || ctx.getResources().getConfiguration().uiMode
                == (ctx.getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_TYPE_TELEVISION);
    }

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 静默检查（限频）。 */
    public static void checkSilently(final Activity act, final Listener l) {
        final Context ctx = act.getApplicationContext();
        // 用户在升级弹窗点过「取消」后不再自动检查弹出，后续手动检查
        if (prefs(ctx).getBoolean(KEY_AUTO_DISABLED, false)) return;
        long last = prefs(ctx).getLong(KEY_LAST_APP_CHECK, 0);
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return;
        check(act, l, true);
    }

    /** 手动检查。 */
    public static void check(final Activity act, final Listener l, final boolean silent) {
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                String latest = null, body = "", apkName = null, err = null;
                try {
                    String json;
                    try { json = httpGet(RELEASES_API); }
                    catch (Throwable e1) {
                        // 直连 api.github.com 国内常不通，失败改走第三方加速再试
                        json = httpGet("https://gh-proxy.com/" + RELEASES_API);
                    }
                    prefs(act.getApplicationContext()).edit()
                            .putLong(KEY_LAST_APP_CHECK, System.currentTimeMillis()).apply();
                    latest = jsonField(json, "tag_name");
                    body = jsonField(json, "body");
                    apkName = pickApk(json, isTv(act.getApplicationContext()));
                    if (latest != null) latest = latest.replaceFirst("^v", "");
                } catch (Throwable t) {
                    Log.w(TAG, "release api failed", t);
                    err = "网络不通（直连 GitHub 可能较慢）";
                }
                final String fLatest = latest, fBody = body, fApk = apkName, fErr = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l == null) return;
                        if (fLatest == null) {
                            if (!silent) l.onDone(false, fErr);
                            return;
                        }
                        // 注意：不能拿 versionCode（30 这类小整数）与解析出的
                        // 语义版本（2.0.0→2000000）比，否则已是最新版也会反复提示。
                        int cur = versionCodeOf(versionNameOf(act.getApplicationContext()));
                        if (cur >= versionCodeOf(fLatest)
                                || fLatest.equals(prefs(act.getApplicationContext())
                                        .getString(KEY_SKIP_APP, ""))) {
                            if (!silent) l.onDone(true, "已是最新版本 " + versionNameOf(act));
                            return;
                        }
                        l.onUpdateAvailable(versionNameOf(act), fLatest, fBody, fApk);
                    }
                });
            }
        });
    }

    /** 上次选择的下载线路下标（默认直连）。 */
    private static int savedMirrorIndex(Context ctx) {
        int i = prefs(ctx).getInt(KEY_DOWNLOAD_MIRROR, 0);
        return (i >= 0 && i < MIRROR_PREFIXES.length) ? i : 0;
    }

    /** 下载 APK 并调起系统安装器（用上次选择的线路）。 */
    public static void downloadAndInstall(final Activity act, final String version,
                                          final String apkName, final Listener l) {
        downloadAndInstall(act, version, apkName,
                savedMirrorIndex(act.getApplicationContext()), l);
    }

    /**
     * 下载 APK 并调起系统安装器。apkName 来自 check 阶段解析出的真实附件名；
     * mirrorIndex 选下载线路（0=直连，其余为第三方加速镜像），加速失败
     * 自动回退直连重试一次。
     */
    public static void downloadAndInstall(final Activity act, final String version,
                                          final String apkName, final int mirrorIndex,
                                          final Listener l) {
        if (!busy.compareAndSet(false, true)) return;
        prefs(act.getApplicationContext())
                .edit().putInt(KEY_DOWNLOAD_MIRROR, mirrorIndex).apply();
        pool.execute(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                String msg;
                try {
                    String name = isOwnApk(apkName) ? apkName : ownApkName(version);
                    String directUrl =
                            "https://github.com/joelee7928/ysp-tv/releases/download/v"
                                    + version + "/" + name;
                    String prefix = (mirrorIndex > 0
                            && mirrorIndex < MIRROR_PREFIXES.length)
                            ? MIRROR_PREFIXES[mirrorIndex] : "";
                    File out;
                    try {
                        out = downloadToCache(act.getApplicationContext(),
                                prefix + directUrl, name);
                    } catch (Throwable t) {
                        if (prefix.isEmpty()) throw t;
                        Log.w(TAG, "mirror download failed, retry direct", t);
                        toast(act, "加速线路下载失败，改直连重试…");
                        out = downloadToCache(act.getApplicationContext(),
                                directUrl, name);
                    }
                    installApk(act, out);
                    ok = true;
                    msg = "已准备安装 " + name;
                } catch (Throwable t) {
                    Log.e(TAG, "download/install failed", t);
                    msg = String.valueOf(t.getMessage());
                }
                final boolean fok = ok;
                final String fmsg = msg;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l != null) l.onDone(fok, fmsg);
                    }
                });
            }
        });
    }

    public static void skip(Context ctx, String version) {
        prefs(ctx).edit().putString(KEY_SKIP_APP, version).apply();
    }

    /** 标准更新弹窗：立即更新 / 忽略此版本 / 取消。 */
    public static void showUpdateDialog(final Activity act, final String current,
                                        final String latest, final String body,
                                        final String apkName) {
        StringBuilder sb = new StringBuilder();
        sb.append("发现新版本\n\n")
          .append("当前：v").append(current).append('\n')
          .append("最新：v").append(latest).append('\n');
        if (apkName != null && !apkName.isEmpty()) {
            sb.append("安装包：").append(apkName).append('\n');
        }
        if (body != null && !body.isEmpty()) {
            sb.append('\n').append(body).append('\n');
        }
        sb.append("\n下载完成后会打开系统安装界面，点「安装」即可完成升级。");
        sb.append("\n\n提示：点「取消」后将不再自动检查弹出更新，后续可在直播源设置里手动检查更新。");
        sb.append("\n\n选择下载线路（直连较慢时可换第三方加速，加速失败会自动改直连）：");

        // 自定义视图：说明文字 + 下载线路单选（记住上次选择）
        float density = act.getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad, pad, pad);
        TextView text = new TextView(act);
        text.setText(sb.toString());
        text.setTextSize(15);
        layout.addView(text, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        final RadioGroup group = new RadioGroup(act);
        group.setOrientation(RadioGroup.VERTICAL);
        for (int i = 0; i < MIRROR_LABELS.length; i++) {
            RadioButton rb = new RadioButton(act);
            rb.setId(i + 1); // RadioGroup 用 id 区分，0 不是合法 id
            rb.setText(MIRROR_LABELS[i]);
            rb.setTextSize(16);
            rb.setPadding((int) (8 * density), (int) (10 * density),
                    (int) (8 * density), (int) (10 * density));
            group.addView(rb, new RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        group.check(savedMirrorIndex(act.getApplicationContext()) + 1);
        LinearLayout.LayoutParams groupLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        groupLp.topMargin = (int) (8 * density);
        layout.addView(group, groupLp);
        ScrollView scroll = new ScrollView(act);
        scroll.addView(layout);

        new AlertDialog.Builder(act)
                .setTitle("应用更新")
                .setView(scroll)
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        int mirrorIndex = Math.max(0, group.getCheckedRadioButtonId() - 1);
                        toast(act, "正在下载更新…");
                        downloadAndInstall(act, latest, apkName, mirrorIndex, new Listener() {
                            @Override public void onUpdateAvailable(String c, String lt, String b, String a) {}
                            @Override public void onDone(boolean ok, String message) {
                                if (!ok) toast(act, "更新失败：" + message);
                            }
                        });
                    }
                })
                .setNeutralButton("忽略此版本", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        skip(act.getApplicationContext(), latest);
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        prefs(act.getApplicationContext()).edit()
                                .putBoolean(KEY_AUTO_DISABLED, true).apply();
                    }
                })
                .show();
    }

    // ===================== 工具 =====================

    private static String versionNameOf(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** "1.5.3" → 1*1000000 + 5*1000 + 3；容忍 "v" 前缀与不足三段。 */
    private static int versionCodeOf(String v) {
        if (v == null) return 0;
        String s = v.trim().replaceFirst("^v", "");
        String[] ps = s.split("[.\\-]");
        int out = 0;
        int[] w = {1000000, 1000, 1};
        for (int i = 0; i < 3 && i < ps.length; i++) {
            try {
                out += Integer.parseInt(ps[i].trim()) * w[i];
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /**
     * 从 release JSON 里挑 APK 附件名。同一 Release 含全功能版
     * （YSP-TV-v*）与电视版（YSP-TV-TV-v*）两套包，必须严格按
     * 本版本前缀 + 设备 ABI 匹配，绝不退回第一个附件——资产排序
     * 电视版在前，退回第一个会让全功能版误下电视版。
     */
    private static final String APK_PREFIX = "YSP-TV-v";

    private static boolean isOwnApk(String name) {
        return name != null && name.startsWith(APK_PREFIX)
                && name.toLowerCase(Locale.ROOT).endsWith(".apk")
                && (name.contains("-arm64-v8a.") || name.contains("-armeabi-v7a."));
    }

    private static String ownApkName(String version) {
        String abi = Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0].toLowerCase(Locale.ROOT) : "arm64-v8a";
        if (!abi.equals("arm64-v8a") && !abi.equals("armeabi-v7a")) abi = "armeabi-v7a";
        return APK_PREFIX + version + "-" + abi + ".apk";
    }

    private static String pickApk(String json, boolean tv) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "\"name\"\\s*:\\s*\"([^\"]+\\.apk)\"");
        java.util.regex.Matcher m = p.matcher(json);
        String abi = Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0].toLowerCase(Locale.ROOT) : "";
        String fallback = null;
        while (m.find()) {
            String name = m.group(1);
            if (!isOwnApk(name)) continue;
            if (!abi.isEmpty() && name.toLowerCase(Locale.ROOT).contains("-" + abi + ".")) return name;
            if (fallback == null) fallback = name;
        }
        return fallback;
    }

    private static String jsonField(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(json);
        return m.find() ? m.group(1).replace("\\n", "\n").replace("\\r", "") : "";
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "ysp-tv-app");
        c.setRequestProperty("Accept", "*/*");
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int k;
        while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
        in.close();
        c.disconnect();
        return new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static File downloadToCache(Context ctx, String url, String name) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS * 6);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "ysp-tv-app");
        int code = c.getResponseCode();
        // GitHub release 附件会 302 到 objects.githubusercontent.com，手动跟进
        if (code == 301 || code == 302) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            return downloadToCache(ctx, loc, name);
        }
        if (code != 200) throw new Exception("HTTP " + code);

        File dir = new File(ctx.getCacheDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, name);
        InputStream in = c.getInputStream();
        FileOutputStream fo = new FileOutputStream(out);
        byte[] buf = new byte[65536];
        int k;
        while ((k = in.read(buf)) > 0) fo.write(buf, 0, k);
        fo.close();
        in.close();
        c.disconnect();
        return out;
    }

    private static void installApk(Activity act, File apk) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        Uri uri;
        if (Build.VERSION.SDK_INT >= 24) {
            uri = FileProvider.getUriForFile(act, act.getPackageName() + ".fileprovider", apk);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } else {
            uri = Uri.fromFile(apk);
        }
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            act.startActivity(intent);
        } catch (Throwable t) {
            // 部分 ROM 缺 FileProvider 授权；退回普通 ACTION_VIEW
            Intent i2 = new Intent(Intent.ACTION_VIEW);
            i2.setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive");
            i2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i2);
        }
    }

    private static void toast(final Activity act, final String msg) {
        if (act.isFinishing()) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }
}
