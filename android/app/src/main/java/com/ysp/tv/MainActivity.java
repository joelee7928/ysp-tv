package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;

public class MainActivity extends Activity {

    private static final String TAG = "ysp-tv";

    /** 低于这个主版本号的内核会被直接提示——央视频的播放器用到了较新的媒体能力。 */
    private static final int MIN_CHROME_MAJOR = 80;

    /** 出画面超时：20 秒没画面就切备用源。 */
    private static final long SWITCH_TIMEOUT_MS = 20_000L;

    /** 播放器确实在加载（已挂片源/在缓冲）时，额外宽限的时间。 */
    private static final long EXTRA_WAIT_MS = 10_000L;

    /** 长按 ▲▼ 连换台的最小间隔，避免一路飞过去。 */
    private static final long ZAP_THROTTLE_MS = 380L;

    /** 刚发出换台指令后的一小段时间内，忽略「正在播放」上报（那还可能是上一个台的画面）。 */
    private static final long PLAYING_GUARD_MS = 1100L;

    /** 数字选台输入缓冲后到自动跳台的间隔。 */
    private static final long DIGIT_COMMIT_MS = 1200L;

    /** 连按两次返回键退出的时间窗口。 */
    private static final long BACK_EXIT_MS = 2200L;

    private FrameLayout root;
    private TextView clockView;
    private TextView adjOsd;
    private AlertDialog progressDialog;
    private android.widget.ProgressBar progressBar;
    private TextView progressText;
    private boolean showBootProgress;
    private WebView web;
    private SwitchOverlay overlay;
    private ChannelPanel panel;
    /** 盖在 WebView 上的透明手势层：手机上滑/下滑换台、单击开列表、双击收藏。 */
    private View touchLayer;
    /** 数字选台的屏显（右上角小数字牌）。 */
    private TextView digitOsd;

    private List<Channel> channels;
    private EpgManager epg;
    private IptvSource iptv = new IptvSource();
    /** 播放器页（assets/player.html）待播放的 m3u8 地址。 */
    private String pendingPlayUrl = null;
    /** 当前 WebView 是否在播放器页（而不是央视频网页）。 */
    private boolean onPlayerPage = false;

    private String desktopUa = "";
    private String chromeVersion = "";

    private int currentIndex = 0;
    private int digitBuf = -1;
    private long lastBackAt = 0L;
    /** 0 = 主源（央视频），1 = 备用源（央视网）。 */
    private int attempt = 0;
    /** 正在等画面。 */
    private boolean waiting = false;
    /** 主源 + 备用源都没出画面，停下来等用户按 OK 重试。 */
    private boolean stuck = false;
    private boolean jsReady = false;
    private long ignorePlayingUntil = 0L;
    private long lastZapAt = 0L;
    private String domProgram = "";
    /** 网页上报的播放器加载进度，用来区分「在缓冲」和「彻底没动静」。 */
    private int lastReadyState = -1;
    private boolean lastHasSrc = false;
    /** 本次换台是否已经给过一次额外宽限。 */
    private boolean grantedExtra = false;

    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 独立 :iptv 进程的连接（用于感知子进程死亡）。 */
    private ServiceConnection nodeConn;
    /** 数字选台：停止输入 1.2 秒后自动跳台。 */
    private final Runnable digitCommit = new Runnable() {
        @Override public void run() {
            commitDigit();
        }
    };
    private Runnable watchdog;
    private Runnable epgTick;
    private String injectJs = "";

    // ============================================================
    // 生命周期
    // ============================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this);
        final boolean lastBootFailed = CrashGuard.beginBoot(this);
        try {
            initUi();
        } catch (Throwable t) {
            // 走到这里说明是 Java 层崩溃：把堆栈落盘并直接告诉用户，别再静默闪退
            Log.e(TAG, "onCreate failed", t);
            CrashGuard.recordFatal(this, t);
            showStartupError(t);
            return;
        }
        // 启动先弹开源说明（可关闭）；关掉后再报上次启动异常，避免两个弹窗叠在一起。
        final boolean needReport =
                lastBootFailed || CrashGuard.lastCrash(this).length() > 0;
        showStartupNotice(new Runnable() {
            @Override public void run() {
                if (needReport) reportLastBoot();
            }
        });
    }

    /**
     * 启动弹窗：开源说明 + 公众号二维码，每次启动显示，可点「知道了」
     * 或按返回键关闭。横屏（电视）左文案右二维码，竖屏（手机）上下排。
     */
    private void showStartupNotice(final Runnable after) {
        if (getSharedPreferences("ysp_tv_prefs", MODE_PRIVATE)
                .getBoolean("startup_notice_hidden", false)) {
            if (after != null) after.run();
            return;
        }
        showStartupNoticeForce(after);
    }

    /** 设置里重看开源说明（忽略不再提示）。 */
    void showStartupNoticeForce(final Runnable after) {
        try {
            float density = getResources().getDisplayMetrics().density;
            int pad = (int) (20 * density);
            boolean landscape = getResources().getDisplayMetrics().widthPixels
                    > getResources().getDisplayMetrics().heightPixels;
            // 字号/二维码按屏幕自适应：手机(小屏)小字，电视(大屏)大字
            float swDp = Math.min(getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels) / density;
            float scale = swDp >= 720 ? 1.0f : (swDp >= 600 ? 0.85f : 0.68f);
            float textSp = (landscape ? 18 : 16) * scale;
            float capSp = (landscape ? 16 : 14) * scale;

            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(landscape
                    ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            layout.setPadding(pad, pad, pad, pad);

            TextView text = new TextView(this);
            text.setText("本软件为开源软件，免费使用，禁止商用倒卖。\n\n"
                    + "基于开源项目二次开发，遵循原项目开源协议。\n\n"
                    + "所有资源均来源于网络收集，仅供学习交流使用。\n\n"
                    + "资源版权归原作者所有，如有侵权请联系删除。\n\n"
                    + "关注作者公众号获取更新与反馈。");
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
            text.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams textLp = landscape
                    ? new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    : new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            if (landscape) textLp.rightMargin = pad;
            else textLp.bottomMargin = pad;
            layout.addView(text, textLp);

            LinearLayout qrCol = new LinearLayout(this);
            qrCol.setOrientation(LinearLayout.VERTICAL);
            qrCol.setGravity(Gravity.CENTER_HORIZONTAL);
            int qrSize = (int) ((landscape ? 250 : 220) * scale * density);
            ImageView qr = new ImageView(this);
            qr.setImageResource(R.drawable.wechat_qr);
            qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qr.setAdjustViewBounds(true);
            qr.setBackgroundColor(0xFFFFFFFF);
            int qrPad = (int) (8 * density);
            qr.setPadding(qrPad, qrPad, qrPad, qrPad);
            qr.setContentDescription("公众号二维码");
            qrCol.addView(qr, new LinearLayout.LayoutParams(qrSize, qrSize));

            TextView caption = new TextView(this);
            caption.setText("微信扫码关注公众号「折腾开源笔记」");
            caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, capSp);
            caption.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            capLp.topMargin = (int) (10 * density);
            qrCol.addView(caption, capLp);

            final android.widget.CheckBox noMore = new android.widget.CheckBox(this);
            noMore.setText("不再提示");
            noMore.setChecked(getSharedPreferences("ysp_tv_prefs", MODE_PRIVATE)
                    .getBoolean("startup_notice_hidden", false));
            // 勾选即落盘(commit同步写)，不能只等点「知道了」——
            // 之前只读不写，勾了每次启动仍弹。
            noMore.setOnCheckedChangeListener(
                    new android.widget.CompoundButton.OnCheckedChangeListener() {
                        @Override public void onCheckedChanged(
                                android.widget.CompoundButton b, boolean checked) {
                            getSharedPreferences("ysp_tv_prefs", MODE_PRIVATE)
                                    .edit()
                                    .putBoolean("startup_notice_hidden", checked)
                                    .commit();
                        }
                    });
            noMore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16 * scale);
            qrCol.addView(noMore);
            layout.addView(qrCol, new LinearLayout.LayoutParams(
                    landscape ? ViewGroup.LayoutParams.WRAP_CONTENT
                            : ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            ScrollView scroll = new ScrollView(this);
            scroll.addView(layout);

            final boolean[] done = {false};
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("开源说明")
                    .setView(scroll)
                    .setCancelable(true)
                    .setPositiveButton("知道了", null)
                    .setOnDismissListener(new DialogInterface.OnDismissListener() {
                        @Override public void onDismiss(DialogInterface d) {
                            getSharedPreferences("ysp_tv_prefs", MODE_PRIVATE)
                                    .edit()
                                    .putBoolean("startup_notice_hidden",
                                            noMore.isChecked())
                                    .commit();
                            if (!done[0]) {
                                done[0] = true;
                                if (after != null) after.run();
                            }
                        }
                    })
                    .create();
            dialog.show();
            // 遥控器默认焦点落在「知道了」，OK 即可关闭
            android.widget.Button ok =
                    dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (ok != null) ok.requestFocus();
        } catch (Throwable t) {
            Log.w(TAG, "startup notice failed", t);
            if (after != null) after.run();
        }
    }

    /** 原来 onCreate 的主体；外面包了一层兜底。 */
    private void initUi() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        goFullscreen();

        channels = new ArrayList<>(Channel.all());
        injectJs = readAsset("inject.js");
        buildUserAgent();

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 触屏手势层：盖在 WebView 之上（网页自身不需要接收触摸），
        // 遥控器按键照常走 dispatchKeyEvent，触屏操作走这里。
        touchLayer = new View(this);
        root.addView(touchLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setupGestures();

        overlay = new SwitchOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        digitOsd = buildDigitOsd();
        float k = getResources().getDisplayMetrics().heightPixels / 1080f;
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        dlp.topMargin = (int) (40 * k);
        dlp.rightMargin = (int) (40 * k);
        root.addView(digitOsd, dlp);

        clockView = buildClock();
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        clp.topMargin = (int) (24 * k);
        clp.rightMargin = (int) (36 * k);
        root.addView(clockView, clp);
        startClock();

        adjOsd = buildDigitOsd();
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(adjOsd, alp);

        TextView replayBtn = new TextView(this);
        replayBtn.setText("↩ 回看");
        replayBtn.setTextColor(0xE6FFFFFF);
        replayBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, 34 * k);
        replayBtn.setBackgroundColor(0x66000000);
        replayBtn.setPadding((int)(22*k),(int)(12*k),(int)(22*k),(int)(12*k));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        rlp.bottomMargin = (int) (36 * k);
        rlp.rightMargin = (int) (36 * k);
        replayBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showReplay(); }
        });
        root.addView(replayBtn, rlp);

        panel = new ChannelPanel(this, channels);
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);

        setupWebView();
        setupPanel();

        epg = new EpgManager(desktopUa);
        epg.setListener(new EpgManager.Listener() {
            @Override public void onEpgUpdated() {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (panel.isOpen()) panel.refreshPrograms();
                        if (overlay.isShowing()) {
                            overlay.updateProgram(epg.nowPlaying(channels.get(currentIndex).pid));
                        }
                    }
                });
            }
        });

        checkWebViewVersion();
    }

    /** 启动阶段就崩了：给一个原生对话框（不依赖 WebView），把原因说清楚。 */
    private void showStartupError(final Throwable t) {
        try {
            String msg = "启动时发生错误，应用无法继续运行。\n\n"
                    + "错误类型：" + t.getClass().getSimpleName() + "\n"
                    + "信息：" + String.valueOf(t.getMessage()) + "\n\n"
                    + "详细信息已保存，可反馈给开发者。";
            new AlertDialog.Builder(this)
                    .setTitle("启动失败")
                    .setMessage(msg)
                    .setCancelable(false)
                    .setPositiveButton("退出", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { finish(); }
                    })
                    .show();
        } catch (Throwable ignored) {
            finish();
        }
    }

    /**
     * 上一次启动没有正常走完（多半是原生库加载时被系统杀掉）。
     * 把系统记录的退出原因（ApplicationExitInfo，native 崩溃也能查到）
     * 和当前设备信息一起摆出来，避免用户继续对着黑屏猜。
     */
    private void reportLastBoot() {
        final String crash = CrashGuard.lastCrash(this);
        final String exit = CrashGuard.lastExitInfo(this);
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                StringBuilder sb = new StringBuilder();
                sb.append("上一次启动没有正常完成。\n\n");
                sb.append("系统记录的退出原因：\n").append(exit).append('\n');
                if (crash.length() > 0) {
                    sb.append("\n应用内捕获的异常：\n")
                      .append(crash.length() > 1200 ? crash.substring(0, 1200) + "\n…" : crash);
                }
                sb.append("\n————\n").append(BuiltinService.deviceReport(MainActivity.this))
                  .append("\n\n诊断日志位置：/sdcard/Android/data/com.ysp.tv/files/");

                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("上次启动异常")
                        .setMessage(sb.toString())
                        .setPositiveButton("知道了", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                CrashGuard.clearCrash(MainActivity.this);
                            }
                        })
                        .setNeutralButton("复制诊断信息", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                copyToClipboard(BuiltinService.deviceReport(MainActivity.this)
                                        + "\n\n退出原因：\n" + CrashGuard.lastExitInfo(
                                                MainActivity.this)
                                        + "\n\n" + crash);
                                Toast.makeText(MainActivity.this, "已复制",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                        .setNegativeButton(
                                BuiltinService.enabled(MainActivity.this)
                                        ? "关闭内置服务" : null,
                                new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int w) {
                                        BuiltinService.setEnabled(MainActivity.this, false);
                                        CrashGuard.clearCrash(MainActivity.this);
                                        Toast.makeText(MainActivity.this,
                                                "已关闭内置直播源服务，重启应用后生效",
                                                Toast.LENGTH_LONG).show();
                                    }
                                })
                        .show();
            }
        }, 1200);
    }

    private void copyToClipboard(String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ysp", text));
        } catch (Throwable ignored) {
        }
    }

    /** 内核版本检查：太旧就直接告诉用户，别让他对着黑屏等。 */
    private void checkWebViewVersion() {
        int major = 0;
        try {
            major = Integer.parseInt(chromeVersion.split("\\.")[0]);
        } catch (Throwable ignored) {
        }

        if (major >= MIN_CHROME_MAJOR && major > 0) {
            start();
            return;
        }

        String shown = chromeVersion.isEmpty() ? "未知" : chromeVersion;
        StringBuilder sb = new StringBuilder();
        sb.append("检测到本机网页内核版本：").append(shown).append("（Android System WebView / Chrome）\n\n");
        if (major == 0) {
            sb.append("系统没能报出 Chrome 版本号，说明网页内核非常旧。\n\n");
        } else {
            sb.append("央视频的直播播放器需要内核主版本 ≥ ").append(MIN_CHROME_MAJOR)
              .append("，当前 ")
              .append(major)
              .append(" 很可能黑屏或一直转圈。\n\n");
        }
        sb.append("建议到电视的应用商店（或「设置 → 应用 → Android System WebView」）"
                + "把系统 WebView / Chrome 更新到最新版，再回到本应用。\n\n"
                + "仍要继续吗？（不推荐）");

        new AlertDialog.Builder(this)
                .setTitle("网页内核版本过旧")
                .setMessage(sb.toString())
                .setCancelable(false)
                .setPositiveButton("仍然继续", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        start();
                    }
                })
                .setNegativeButton("退出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        finish();
                    }
                })
                .show();
    }

    /** 正式启动：拉节目单 + 恢复上次频道。 */
    private void start() {
        // 后台把 48 个台的节目单拉一遍，随后每 10 分钟刷新
        ui.post(new Runnable() {
            @Override public void run() {
                epg.refreshAll(channels);
            }
        });
        epgTick = new Runnable() {
            @Override public void run() {
                epg.refreshAll(channels);
                // 每 10 分钟随节目单一并重拉播放列表（本机服务内容也会变化）
                iptv.refresh(iptvListener);
                ui.postDelayed(this, 10 * 60 * 1000L);
            }
        };
        ui.postDelayed(epgTick, 10 * 60 * 1000L);

        // 上次看的频道：按 pid 恢复（外部源刷新后下标会变，pid 稳定）
        String lastPid = Favorites.lastPid(this);
        int last = -1;
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).pid.equals(lastPid)) { last = i; break; }
        }
        if (last < 0) last = 0;
        switchTo(last);

        // 内置 iptv 服务（Node.js 嵌入运行）：启动→就绪→拉播放列表；
        // 用户改指外部服务器时直接拉。首次启动要解压 40+MB，静默后台跑。
        bootIptvService();

        // 静默检查服务更新（24h 限频；有新版弹窗提示）
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                Updater.checkSilently(MainActivity.this, updListener);
            }
        }, 8000);

        // 静默检查 App 整包更新（12h 限频；有新版弹窗提示）
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                AppUpdater.checkSilently(MainActivity.this, appUpdListener);
            }
        }, 15_000);
    }

    /** App 整包自更新检查结果。 */
    private final AppUpdater.Listener appUpdListener = new AppUpdater.Listener() {
        @Override public void onUpdateAvailable(String current, String latest, String body, String apkName) {
            if (isFinishing()) return;
            AppUpdater.showUpdateDialog(MainActivity.this, current, latest, body, apkName);
        }

        @Override public void onDone(boolean ok, String message) {
            if (!ok && !isFinishing()) {
                Toast.makeText(MainActivity.this,
                        "检查应用更新失败：" + message, Toast.LENGTH_SHORT).show();
            }
        }
    };

    /** 启动内置 Node 服务（独立 :iptv 进程）并等就绪后拉播放列表。 */
    private void bootIptvService() {
        if (!IptvSource.isLocal(this)) {
            iptv.refresh(iptvListener);
            return;
        }
        // v1.4：默认不启动内置服务。内置 48 个央视频道不依赖它，需要时在设置里手动开。
        if (!BuiltinService.enabled(this)) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (isFinishing() || panel.isOpen()) return;
                    Toast.makeText(MainActivity.this,
                            "内置直播源服务未开启，「直播源」页签为空属正常（设置里可打开）",
                            Toast.LENGTH_LONG).show();
                }
            }, 4500);
            return;
        }
        if (!BuiltinService.runtimeCompatible()) {
            ui.post(new Runnable() {
                @Override public void run() {
                    Toast.makeText(MainActivity.this,
                            "本机内存页 " + (BuiltinService.pageSize() / 1024)
                                    + "KB，内置 Node 运行时只支持 4KB 页，已跳过加载",
                            Toast.LENGTH_LONG).show();
                }
            });
            return;
        }
        // v1.5：Node 跑在独立 :iptv 进程里——就算 libnode.so native 崩溃，
        // 死的也只是子进程，主界面照常可用，不再整体闪退。
        File res = IptvNodeService.resultFile(this);
        if (res.exists()) res.delete();
        startService(new Intent(this, IptvNodeService.class));
        nodeConn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder b) { }
            @Override public void onServiceDisconnected(ComponentName n) {
                // :iptv 进程死亡（几乎必然是 libnode native 崩溃）
                nodeConn = null;
                BuiltinService.setEnabled(MainActivity.this, false);
                Toast.makeText(MainActivity.this,
                        "内置直播源服务在本机无法运行（服务进程已退出），开关已自动关闭。"
                                + "可在「直播源设置 → 修改直播源地址」填局域网服务器的地址",
                        Toast.LENGTH_LONG).show();
            }
        };
        bindService(new Intent(this, IptvNodeService.class), nodeConn,
                Context.BIND_AUTO_CREATE);
        pollNodeResult(0);
    }

    /** 轮询子进程写入的启动结果（解压 43MB 可能要几十秒）。 */
    private void pollNodeResult(final int n) {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                File res = IptvNodeService.resultFile(MainActivity.this);
                if (res.exists()) {
                    String text = "";
                    try {
                        FileInputStream in = new FileInputStream(res);
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        byte[] b = new byte[2048];
                        int k;
                        while ((k = in.read(b)) > 0) bo.write(b, 0, k);
                        in.close();
                        text = new String(bo.toByteArray(), StandardCharsets.UTF_8).trim();
                    } catch (Throwable ignored) {
                    }
                    if ("ok".equals(text)) {
                        showProgress(40, "Node 已启动，等待服务监听…");
                        pollLocalReady(0);
                    } else {
                        BuiltinService.setEnabled(MainActivity.this, false);
                        Toast.makeText(MainActivity.this,
                                "内置直播源服务启动失败：" + text
                                        + "。可在设置里改用局域网服务器地址",
                                Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                if (n < 90) {
                    pollNodeResult(n + 1);          // 每秒查一次，最长 90 秒
                } else {
                    Toast.makeText(MainActivity.this,
                            "内置直播源服务迟迟未完成启动，稍后在「直播源」页签手动刷新",
                            Toast.LENGTH_LONG).show();
                }
            }
        }, 1000);
    }

    private static final int READY_MAX_TRIES = 100;  // 3s x 100 = 5 分钟（首次解压+抓源耗时较长）

    /** 轮询本机服务是否已监听（首次启动 node 初始化要几秒到几十秒）。 */
    private void pollLocalReady(final int n) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                boolean up = false;
                try {
                    java.net.HttpURLConnection c =
                            (java.net.HttpURLConnection) new java.net.URL(
                                    IptvSource.LOCAL_SERVER + "/interface.m3u")
                                    .openConnection();
                    c.setConnectTimeout(2500);
                    c.setReadTimeout(2500);
                    int code = c.getResponseCode();
                    c.disconnect();
                    up = code >= 200 && code < 500; // 任何 HTTP 应答都算服务在跑
                } catch (Throwable ignored) {}
                final boolean fup = up;
                final int fn = n;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing()) return;
                        if (fup) {
                            new java.io.File(getFilesDir(), "node-retried.txt").delete();
                            showProgress(70, "服务已监听，正在加载频道…");
                            iptv.refresh(iptvListener);
                        } else if (fn < READY_MAX_TRIES) {
                            ui.postDelayed(() -> pollLocalReady(fn + 1), 3000);
                        } else {
                            dismissProgress();
                            Toast.makeText(MainActivity.this,
                                    "内置直播源服务未就绪，可在直播源设置复制日志反馈",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "ysp-ready-" + n);
        t.setDaemon(true);
        t.start();
    }

    /** 服务更新检查结果。 */
    private final Updater.Listener updListener = new Updater.Listener() {
        @Override public void onUpdateAvailable(String current, String latest, String notes) {
            if (isFinishing()) return;
            Updater.showUpdateDialog(MainActivity.this, latest, notes);
        }

        @Override public void onUpdateDone(boolean ok, String message) {
            if (!ok && !isFinishing()) {
                Toast.makeText(MainActivity.this,
                        "检查服务更新失败：" + message, Toast.LENGTH_SHORT).show();
            }
        }
    };

    /** 外部直播源加载完成：合并进频道清单并重建列表。 */
    private final IptvSource.Listener iptvListener = new IptvSource.Listener() {
        @Override public void onLoaded(boolean ok, List<Channel> list, String message) {
            if (!ok) {
                // 内置服务没开时本机 1905 端口当然连不上，不要反复弹失败提示
                if (IptvSource.isLocal(MainActivity.this)
                        && !BuiltinService.enabled(MainActivity.this)) {
                    return;
                }
                Toast.makeText(MainActivity.this,
                        "直播源刷新失败：" + message, Toast.LENGTH_SHORT).show();
                return;
            }
            if (list.isEmpty() && IptvSource.isLocal(MainActivity.this)
                    && emptyRetries < 10) {
                // 全新安装后首轮抓取要几分钟，播放列表会暂时为空：30 秒后自动重试
                emptyRetries++;
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        iptv.refresh(iptvListener);
                    }
                }, 30_000);
                return;
            }
            emptyRetries = 0;
            showProgress(100, "内置源就绪：" + list.size() + " 个频道");
            channels.clear();
            channels.addAll(Channel.all());
            channels.addAll(list);
            panel.reloadChannels();
            if (!list.isEmpty()) {
                Toast.makeText(MainActivity.this,
                        "直播源已加载：" + list.size() + " 个频道",
                        Toast.LENGTH_SHORT).show();
            }
        }
    };

    private int emptyRetries = 0;

    @Override
    protected void onResume() {
        super.onResume();
        goFullscreen();
        if (web != null) {
            web.onResume();
            web.resumeTimers();
        }
        // 界面稳定存活一段时间后，才算这次启动成功（用于「上次启动异常」检测）
        ui.removeCallbacks(markBootOk);
        ui.postDelayed(markBootOk, BuiltinService.enabled(this) ? 90_000L : 20_000L);
    }

    /** 启动成功标记：清除 boot-pending，下次启动就不会再报「上次异常」。 */
    private final Runnable markBootOk = new Runnable() {
        @Override public void run() {
            CrashGuard.endBoot(MainActivity.this);
        }
    };

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goFullscreen();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        goFullscreen();
    }

    @Override
    protected void onDestroy() {
        if (watchdog != null) ui.removeCallbacks(watchdog);
        if (epgTick != null) ui.removeCallbacks(epgTick);
        ui.removeCallbacks(markBootOk);
        // 正常退出（走到 onDestroy）说明应用本身没出问题，别让下次启动误报「上次启动异常」。
        // 真正的崩溃/被系统杀掉不会走到这里，boot-pending 会留着，下次启动就能发现。
        CrashGuard.endBoot(this);
        if (nodeConn != null) {
            try { unbindService(nodeConn); } catch (Throwable ignored) {}
            nodeConn = null;
        }
        if (epg != null) epg.shutdown();
        if (web != null) {
            try {
                web.loadUrl("about:blank");
                web.destroy();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    private void goFullscreen() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ============================================================
    // User-Agent：伪装成电脑浏览器，但版本号取设备真实内核
    // ============================================================

    private void buildUserAgent() {
        String def = null;
        try {
            def = WebSettings.getDefaultUserAgent(this);
        } catch (Throwable t) {
            Log.w(TAG, "getDefaultUserAgent failed", t);
        }

        // 从系统默认 UA 里抠出真实的 Chrome/<version>
        // 例：Mozilla/5.0 (Linux; Android 12; ...) AppleWebKit/537.36 (KHTML, like Gecko)
        //     Version/4.0 Chrome/113.0.5672.162 Mobile Safari/537.36
        if (def != null) {
            Matcher m = Pattern.compile("Chrome/([0-9]+(?:\\.[0-9]+)*)").matcher(def);
            if (m.find()) chromeVersion = m.group(1);
        }
        if (chromeVersion.isEmpty()) {
            // Android 4.x 时代的内核 UA 里只有 Version/4.0，没有 Chrome/x.y.z
            chromeVersion = "";
        }

        // 关键点：
        // 1) 不能出现 Android / Mobile —— 央视频首页的 isMobile() 命中这两个词就会把人
        //    踢到「下载 App」页；
        // 2) Chrome 版本号必须是设备真实内核版本，写死版本号会被判定成伪造 UA。
        StringBuilder ua = new StringBuilder();
        ua.append("Mozilla/5.0 (Windows NT 10.0; Win64; x64) ")
          .append("AppleWebKit/537.36 (KHTML, like Gecko) Chrome/");
        if (chromeVersion.isEmpty()) {
            // 兜底：实在取不到就退回到一个保守的版本，同时 checkWebViewVersion() 会拦住用户
            ua.append("80.0.0.0");
        } else {
            ua.append(chromeVersion);
        }
        ua.append(" Safari/537.36");
        desktopUa = ua.toString();

        Log.i(TAG, "device webview chrome=" + (chromeVersion.isEmpty() ? "n/a" : chromeVersion)
                + "  ua=" + desktopUa);
    }

    // ============================================================
    // WebView
    // ============================================================

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 外部直播源播放页（file:///android_asset/player.html）需要跨域拉 m3u8
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        // 直播是自动起播的，不能要求用户先点一下
        s.setMediaPlaybackRequiresUserGesture(false);
        // 允许 https 页面里混用 http 资源（部分 CDN 回源是明文）
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // 桌面版布局
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(desktopUa);

        web.setBackgroundColor(0xFF000000);
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.addJavascriptInterface(new Bridge(), "AndroidTV");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return handleNavigation(req.getUrl() == null ? null : req.getUrl().toString());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return handleNavigation(url);
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap favicon) {
                jsReady = false;
                onPlayerPage = url != null && url.contains("player.html");
                if (!onPlayerPage) inject();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (onPlayerPage) {
                    jsReady = true;
                    playExternal(pendingPlayUrl);
                } else {
                    inject();
                }
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    Log.w(TAG, "main frame error: " + err.getDescription());
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.d(TAG, "js: " + cm.message());
                return true;
            }
        });
    }

    /** 只放行央视频/央视网自身；应用下载跳转、intent:// 一律拦掉。 */
    private boolean handleNavigation(String url) {
        if (url == null) return true;
        String u = url.toLowerCase(Locale.ROOT);
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return true; // intent:// market:// tg:// ... 别跳出应用
        }
        // 「下载客户端」横幅、App 引导页 —— 拦下，否则会把播放页顶掉
        if (u.contains("download") || u.contains("dowload")) return true;
        if (u.contains("m.yangshipin.cn/static/m")) return true;
        if (u.contains("app.yangshipin.cn")) return true;
        return false;
    }

    private void inject() {
        if (injectJs.isEmpty()) return;
        web.evaluateJavascript(injectJs, null);
        jsReady = true;
        // 注入后同步一次当前频道，避免硬跳转（如备用源）之后两边状态不一致
        web.evaluateJavascript("window.__YSPTV&&window.__YSPTV.setChannel(" + currentIndex
                + ",'" + channels.get(currentIndex).pid + "')", null);
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int k;
            while ((k = in.read(b)) > 0) bo.write(b, 0, k);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.e(TAG, "read asset failed: " + name, t);
            return "";
        }
    }

    // ============================================================
    // 与网页的桥
    // ============================================================

    private final class Bridge {
        @JavascriptInterface
        public void onState(final String json) {
            ui.post(new Runnable() {
                @Override public void run() {
                    handleState(json);
                }
            });
        }

        @JavascriptInterface
        public void log(String msg) {
            Log.d(TAG, "page: " + msg);
        }
    }

    private void handleState(String json) {
        if (json == null) return;
        try {
            JSONObject o = new JSONObject(json);

            String phase = o.optString("phase", "");
            if ("no_audio".equals(phase) || "no_compatible_level".equals(phase)
                    || "audio_only".equals(phase)) {
                String ac = o.optString("audioCodec", "");
                String msg = "audio_only".equals(phase)
                        ? "该频道只有声音没有画面（视频编码本机可能不支持）"
                        : "该频道没有声音" + (ac.isEmpty() ? "" : "（音频编码 " + ac + " 本机可能不支持）");
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }

            String now = o.optString("now", "");
            if (now.length() > 0 && !now.equals(domProgram)) {
                domProgram = now;
                // 网页里读到的「正在播」优先于 EPG
                panel.setProgram(currentIndex, now);
                overlay.updateProgram(now);
            }

            boolean playing = o.optBoolean("playing", false);
            boolean switching = o.optBoolean("switching", false);

            // 只在「播放器已经为新频道重新加载」之后才采信加载进度
            if (!switching) {
                lastReadyState = o.optInt("readyState", -1);
                lastHasSrc = o.optBoolean("hasSrc", false);
            }

            if (!playing || switching) return;
            if (SystemClock.uptimeMillis() < ignorePlayingUntil) return;
            if (!waiting) return;

            // 画面出来了 —— 立刻撤掉黑幕
            waiting = false;
            stuck = false;
            attempt = 0;
            cancelWatchdog();
            overlay.hide();
        } catch (Throwable t) {
            // 网页状态解析失败不影响播放
        }
    }

    // ============================================================
    // 换台
    // ============================================================

    private void switchTo(int index) {
        if (index < 0 || index >= channels.size()) return;
        currentIndex = index;
        Channel ch = channels.get(index);

        attempt = 0;
        stuck = false;
        waiting = true;
        domProgram = "";
        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;

        String prog = epg == null ? "" : epg.nowPlaying(ch.pid);
        overlay.show(ch, prog);

        lastReadyState = -1;
        lastHasSrc = false;
        grantedExtra = false;
        Favorites.saveLastChannel(this, index, channels);
        startWatchdog(ch);
        navigate(ch);
    }

    private void zap(int delta) {
        int n = channels.size();
        switchTo(((currentIndex + delta) % n + n) % n);
    }

    private void cancelWatchdog() {
        if (watchdog != null) {
            ui.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    private void startWatchdog(final Channel ch) {
        cancelWatchdog();
        watchdog = new Runnable() {
            @Override public void run() {
                if (!waiting) return;

                // 超时了。但如果播放器明明在正常加载（片源已挂上、正在缓冲），
                // 说明是「慢」不是「死」，多给一次宽限，别把能播的台切走。
                boolean loading = lastHasSrc || lastReadyState >= 1;
                if (attempt == 0 && loading && !grantedExtra) {
                    grantedExtra = true;
                    overlay.setStatus("画面还在加载，再等一会儿…");
                    ui.postDelayed(this, EXTRA_WAIT_MS);
                    return;
                }

                if (attempt == 0) {
                    String fb = ch.fallbackUrl();
                    if (fb != null) {
                        // 20 秒没画面 → 自动切央视网备用源（黑幕一直盖着，用户看不到跳转过程）
                        attempt = 1;
                        grantedExtra = false;
                        lastReadyState = -1;
                        lastHasSrc = false;
                        overlay.setStatus("20 秒没出画面，已切换央视网备用源…");
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        web.loadUrl(fb);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else if (!fbAttempted) {
                        // 卫视在央视网没有对应源，原样重试一次
                        fbAttempted = true;
                        attempt = 1;
                        grantedExtra = false;
                        lastReadyState = -1;
                        lastHasSrc = false;
                        overlay.setStatus("20 秒没出画面，正在重试…");
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        navigate(ch);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else {
                        fail("这个频道暂时出不来画面，按 OK 重试");
                    }
                } else {
                    fail(ch.fallbackUrl() != null
                            ? "主源和备用源都没出画面，按 OK 重试"
                            : "这个频道暂时出不来画面，按 OK 重试");
                }
            }
        };
        fbAttempted = false;
        ui.postDelayed(watchdog, SWITCH_TIMEOUT_MS);
    }

    /** 当前这次换台是否已经重试过（卫视没有央视网备用源时用）。 */
    private boolean fbAttempted = false;

    private void fail(String msg) {
        waiting = false;
        stuck = true;
        cancelWatchdog();
        overlay.setFailed(msg);
    }

    /**
     * 让「播放器组件」自己重新加载，页面本身不动。
     *
     * <p>注入脚本会先尝试点站点自带的频道项（站内正常换台路径，文档不刷新），
     * 失败才退回整页跳转；整页跳转时原生黑幕盖满全屏，用户看不到网页原貌闪一下。
     */
    private void navigate(final Channel ch) {
        if (ch.isExternal()) {
            navigateExternal(ch);
            return;
        }
        final String url = ch.primaryUrl();
        if (!jsReady) {
            web.loadUrl(url);
            return;
        }
        StringBuilder labels = new StringBuilder("[");
        String[] ls = ch.pageLabels();
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) labels.append(',');
            labels.append(JSONObject.quote(ls[i]));
        }
        labels.append(']');

        String expr = "(function(){try{return window.__YSPTV?window.__YSPTV.go("
                + JSONObject.quote(url) + "," + labels + "):'NOJS';}catch(e){return 'ERR';}})()";
        try {
            web.evaluateJavascript(expr, value -> {
                if (value == null) return;
                String v = value.replace("\"", "");
                if (v.contains("NOJS") || v.contains("ERR")) {
                    web.loadUrl(url);
                }
            });
        } catch (Throwable t) {
            web.loadUrl(url);
        }
    }

    /** 外部直播源频道：走内置 hls.js 播放页（assets/player.html）。 */
    private void navigateExternal(final Channel ch) {
        pendingPlayUrl = ch.extUrl;
        String cur = null;
        try { cur = web.getUrl(); } catch (Throwable ignored) {}
        if (jsReady && cur != null && cur.contains("player.html")) {
            // 播放页已在：只让播放器换流，页面不动
            playExternal(pendingPlayUrl);
        } else {
            web.loadUrl("file:///android_asset/player.html");
        }
    }

    private void playExternal(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            web.evaluateJavascript("(function(){try{window.YSPPLAY&&window.YSPPLAY.play("
                    + JSONObject.quote(url) + ");}catch(e){}})()", null);
            web.evaluateJavascript("(function(){try{var v=document.getElementById('v');"
                    + "if(v){v.muted=false;v.volume=1;if(v.paused)v.play().catch(function(){});}}catch(e){}})()", null);
        } catch (Throwable ignored) {}
    }

    // ============================================================
    // 频道列表
    // ============================================================

    private void setupPanel() {
        panel.setProgramProvider(new ChannelPanel.ProgramProvider() {
            @Override public String programOf(int index) {
                Channel c = channels.get(index);
                if (index == currentIndex && domProgram.length() > 0) return domProgram;
                return epg == null ? "" : epg.nowPlaying(c.pid);
            }

            @Override public String nextProgramOf(int index) {
                Channel c = channels.get(index);
                return epg == null ? "" : epg.nextPlaying(c.pid);
            }
        });
        panel.setCallback(new ChannelPanel.Callback() {
            @Override public void onConfirm(int index) {
                switchTo(index);
            }

            @Override public void onOpenSettings() {
                showIptvSettings();
            }
        });
        panel.setFavorites(Favorites.all(this));
    }

    /**
     * 直播源设置：内置服务开关 / 服务器地址 / 更新。
     *
     * <p>注意不要用 {@code setMessage + setItems} 的组合——部分 ROM 上
     * AlertDialog 会只渲染 message、把条目列表挤掉，用户就只能看到
     * 「当前地址」一行字却找不到任何可点的东西（v1.4.1 之前的实际踩坑）。
     * 这里改用自定义 View，保证每一项都可见、可点。
     */
    private String heartbeatAge() {
        try {
            long t = Long.parseLong(readSmallFile("node-heartbeat.txt"));
            long age = (System.currentTimeMillis() - t) / 1000;
            return age + " 秒前" + (age > 15 ? "（进程可能被冻结/已死）" : "（进程活着）");
        } catch (Throwable e) { return "（无）"; }
    }

    private String readSmallFile(String name) {
        try {
            java.io.File f = new java.io.File(getFilesDir(), name);
            if (!f.exists()) return "（无记录）";
            byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int n = in.read(buf); in.close();
            return n > 0 ? new String(buf, 0, n, "UTF-8").trim() : "（空）";
        } catch (Throwable t) { return "（读取失败）"; }
    }

    private void dismissProgress() {
        if (progressDialog != null) { progressDialog.dismiss(); progressDialog = null; }
    }

    /** 一键复制 node.log 尾部（设置页行），方便直接粘贴反馈。 */
    private void copyNodeLogTail() {
        String text;
        try {
            java.io.File f = new java.io.File(getFilesDir(), "node.log");
            if (!f.exists() || f.length() == 0) { text = "暂无日志"; }
            else {
                long skip = Math.max(0, f.length() - 20000);
                byte[] buf = new byte[(int) (f.length() - skip)];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                long skipped = 0;
                while (skipped < skip) skipped += in.skip(skip - skipped);
                int off = 0, n;
                while ((n = in.read(buf, off, buf.length - off)) > 0) off += n;
                in.close();
                text = new String(buf, 0, off, "UTF-8");
            }
        } catch (Throwable e) { text = "读取日志失败：" + e; }
        copyToClipboard(text + "\n===== 系统退出记录 =====\n" + CrashGuard.lastExitInfo(this));
        Toast.makeText(this, "日志尾部已复制", Toast.LENGTH_SHORT).show();
    }

    private void showNodeLog() {
        String text;
        try {
            java.io.File f = new java.io.File(getFilesDir(), "node.log");
            if (!f.exists() || f.length() == 0) {
                text = "暂无日志。开启内置服务后，Node 的输出会记录在这里。";
            } else {
                long skip = Math.max(0, f.length() - 60000);
                byte[] buf = new byte[(int) (f.length() - skip)];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                long skipped = 0;
                while (skipped < skip) skipped += in.skip(skip - skipped);
                int off = 0, n;
                while ((n = in.read(buf, off, buf.length - off)) > 0) off += n;
                in.close();
                text = new String(buf, 0, off, "UTF-8");
            }
        } catch (Throwable t) { text = "读取日志失败：" + t; }
        text = text + "\n\n===== 系统退出记录 =====\n" + CrashGuard.lastExitInfo(this);
        final String logText = text;
        TextView tv = new TextView(this);
        tv.setText(logText);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextIsSelectable(true);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("内置服务日志")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        copyToClipboard(logText);
                    }
                })
                .show();
    }


    /** 设置弹窗操作行：遥控器可聚焦 + 焦点高亮（盒子上无触屏，靠 DPAD+OK）。 */
    private static void makeFocusableRow(final TextView row) {
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    android.graphics.drawable.GradientDrawable g =
                            new android.graphics.drawable.GradientDrawable();
                    g.setColor(0xFF1A6FE8);
                    g.setCornerRadius(8f);
                    row.setBackground(g);
                } else {
                    row.setBackground(null);
                }
            }
        });
    }

    private void showIptvSettings() {
        final boolean on = BuiltinService.enabled(this);
        final boolean compat = BuiltinService.runtimeCompatible();
        final float d = getResources().getDisplayMetrics().density;
        final int pad = (int) (22 * d);

        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        // 设备信息 + 当前地址（灰色小字）
        TextView info = new TextView(this);
        info.setText(BuiltinService.deviceReport(this)
                + "\n当前地址：" + IptvSource.server(this)
                + "\n前台服务：" + readSmallFile("node-fg.txt")
                + "\n服务心跳：" + heartbeatAge());
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        info.setTextColor(0xFF8890A0);
        box.addView(info, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // —— 操作行 1：内置服务开关 ——
        TextView rowToggle = new TextView(this);
        rowToggle.setText("内置直播源服务：" + (on ? "已开启（点此关闭）" : "已关闭（点此开启）")
                + (compat ? "" : "　⚠ 本机不支持"));
        rowToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowToggle.setTextColor(compat ? 0xFF7CD4FF : 0xFFFFB74D);
        rowToggle.setPadding(0, (int) (16 * d), 0, (int) (16 * d));
        makeFocusableRow(rowToggle);
        box.addView(rowToggle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // —— 操作行 2：修改地址 ——
        TextView rowAddr = new TextView(this);
        rowAddr.setText("修改直播源地址（可指向 NAS / 局域网服务器）");
        rowAddr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowAddr.setTextColor(0xFF7CD4FF);
        rowAddr.setPadding(0, 0, 0, (int) (16 * d));
        makeFocusableRow(rowAddr);
        box.addView(rowAddr, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // —— 操作行 3：打开管理后台（本机浏览内置服务的 /admin）——
        TextView rowAdmin = new TextView(this);
        rowAdmin.setText("打开内置服务管理后台");
        rowAdmin.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowAdmin.setTextColor(0xFF7CD4FF);
        rowAdmin.setPadding(0, 0, 0, (int) (16 * d));
        makeFocusableRow(rowAdmin);
        box.addView(rowAdmin, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // —— 操作行 4：检查服务更新 ——
        TextView rowUpd = new TextView(this);
        rowUpd.setText("检查内置服务更新");
        rowUpd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowUpd.setTextColor(0xFF7CD4FF);
        rowUpd.setPadding(0, 0, 0, (int) (16 * d));
        makeFocusableRow(rowUpd);
        box.addView(rowUpd, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // —— 操作行 5：检查应用更新 ——
        TextView rowAppUpd = new TextView(this);
        rowAppUpd.setText("检查应用更新（下载新 APK）");
        rowAppUpd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowAppUpd.setTextColor(0xFF7CD4FF);
        rowAppUpd.setPadding(0, 0, 0, (int) (16 * d));
        makeFocusableRow(rowAppUpd);
        box.addView(rowAppUpd, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // —— 操作行 6：查看内置服务日志（Node 输出落盘，无 adb 时定位卡死）——
        TextView rowLog = new TextView(this);
        rowLog.setText("查看内置服务日志（长按一键复制尾部）");
        rowLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowLog.setTextColor(0xFF7CD4FF);
        rowLog.setPadding(0, 0, 0, (int) (16 * d));
        makeFocusableRow(rowLog);
        box.addView(rowLog, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        rowLog.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showNodeLog(); }
        });
        rowLog.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { copyNodeLogTail(); return true; }
        });
        TextView rowNotice = new TextView(this);
        rowNotice.setText("重看开源说明");
        rowNotice.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        rowNotice.setTextColor(0xFF7CD4FF);
        rowNotice.setPadding(0, 0, 0, (int) (16 * d));
        makeFocusableRow(rowNotice);
        box.addView(rowNotice, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        rowNotice.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showStartupNoticeForce(null); }
        });

        // —— 管理后台 + 局域网订阅（服务开启时才有意义）——
        final String lanIp = lanIp();
        TextView admin = new TextView(this);
        if (on && lanIp != null) {
            admin.setText("管理后台：http://" + lanIp + ":1905/admin\n"
                    + "局域网订阅：http://" + lanIp + ":1905/interface.m3u\n"
                    + "（点此复制，同一 WiFi 的设备填入即可看）");
        } else {
            admin.setText("开启内置服务后，这里会显示管理后台地址\n"
                    + "与局域网订阅地址，供同一 WiFi 下的设备使用");
        }
        admin.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        admin.setTextColor(0xFF9DB2D6);
        admin.setPadding(0, (int) (6 * d), 0, (int) (12 * d));
        admin.setClickable(on && lanIp != null);
        box.addView(admin, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText("内置服务在本机跑 Node.js 聚合直播源：开启后要先解压约 43MB 代码，"
                + "再抓全量源（合计 3~4 分钟），期间「直播源」页签是空的，属正常。\n\n"
                + "若本机不支持，可在 NAS 等局域网设备上跑同一服务，"
                + "然后在这里把地址改成它即可。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hint.setTextColor(0xFF8890A0);
        box.addView(hint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // 手机横屏高度小，设置内容必须能滚动，否则下半截被截断且滑不动
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(box, new android.widget.ScrollView.LayoutParams(
                android.widget.ScrollView.LayoutParams.MATCH_PARENT,
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT));
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("直播源设置")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .show();
        if (dialog.getWindow() != null) {
            int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.92f);
            dialog.getWindow().setLayout(
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT, h);
        }

        rowToggle.requestFocus();
        rowToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean now = BuiltinService.enabled(MainActivity.this);
                if (!compat) {
                    Toast.makeText(MainActivity.this,
                            "本机内存页 " + (BuiltinService.pageSize() / 1024)
                                    + "KB，内置 Node 运行时只支持 4KB 页，无法启用",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                BuiltinService.setEnabled(MainActivity.this, !now);
                dialog.dismiss();
                if (!now) {
                    new java.io.File(getFilesDir(), "node-retried.txt").delete();
                    showBootProgress = true;
                    showProgress(5, "正在启动服务进程…");
                    Toast.makeText(MainActivity.this,
                            "已开启：正在后台解压并启动内置服务（3~4 分钟），"
                                    + "完成后「直播源」页签自动加载，期间不影响正常看内置 48 台",
                            Toast.LENGTH_LONG).show();
                    bootIptvService();
                } else {
                    // 独立进程：直接停掉服务即关即生效，不用重启应用
                    stopService(new Intent(MainActivity.this, IptvNodeService.class));
                    Toast.makeText(MainActivity.this,
                            "已关闭内置直播源服务", Toast.LENGTH_SHORT).show();
                }
            }
        });
        rowAddr.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
                showServerEditor();
            }
        });
        rowAdmin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
                openAdmin();
            }
        });
        rowUpd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
                Toast.makeText(MainActivity.this,
                        "正在检查更新…（直连 GitHub 可能较慢，最长约 40 秒）",
                        Toast.LENGTH_LONG).show();
                Updater.checkNow(MainActivity.this, updListener, false);
            }
        });
        rowAppUpd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
                Toast.makeText(MainActivity.this,
                        "正在检查应用更新…", Toast.LENGTH_LONG).show();
                AppUpdater.check(MainActivity.this, appUpdListener, false);
            }
        });
        admin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String ip = lanIp();
                if (ip == null) return;
                copyToClipboard("管理后台 http://" + ip + ":1905/admin\n"
                        + "局域网订阅 http://" + ip + ":1905/interface.m3u");
                Toast.makeText(MainActivity.this, "已复制管理后台与订阅地址",
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** 取本机在局域网里的 IP（如 192.168.x.x），取不到返回 null。 */
    private String lanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 用系统浏览器打开内置 iptv 服务的管理后台（本机 127.0.0.1:1905/admin）。
     *
     * <p>不复用主 WebView：主 WebView 被央视频播放页占用，复用会破坏正在进行的播放。
     * 系统浏览器打开独立网页，用户在里面配置完返回即可，主界面播放不受影响。
     * 服务未开启（端口没监听）时会先提示，避免打开一个空白页。
     */
    private void openAdmin() {
        String base = IptvSource.server(this);
        final String adminUrl;
        if (base == null || base.trim().isEmpty()
                || base.equals(IptvSource.LOCAL_SERVER)) {
            adminUrl = IptvSource.LOCAL_SERVER + "/admin";
        } else {
            adminUrl = base.replaceAll("/+$", "") + "/admin";
        }
        // 快速探活：连不上就提示用户先开启内置服务，别让他对着浏览器空白页发呆
        new Thread(new Runnable() {
            @Override public void run() {
                boolean reachable = false;
                try {
                    java.net.HttpURLConnection c =
                            (java.net.HttpURLConnection) new java.net.URL(
                                    IptvSource.server(MainActivity.this).equals(
                                            IptvSource.LOCAL_SERVER)
                                            ? IptvSource.LOCAL_SERVER + "/"
                                            : IptvSource.server(MainActivity.this) + "/")
                                    .openConnection();
                    c.setConnectTimeout(2000);
                    c.setReadTimeout(2000);
                    c.getResponseCode();
                    reachable = true;
                    c.disconnect();
                } catch (Throwable ignored) {
                }
                final boolean freach = reachable;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing()) return;
                        if (!freach && IptvSource.isLocal(MainActivity.this)) {
                            Toast.makeText(MainActivity.this,
                                    "内置直播源服务尚未就绪，请先开启服务并等待加载完成",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        try {
                            Intent i = new Intent(Intent.ACTION_VIEW,
                                    android.net.Uri.parse(adminUrl));
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                        } catch (Throwable t) {
                            Toast.makeText(MainActivity.this,
                                    "没有可用的浏览器，无法打开管理后台", Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "ysp-admin").start();
    }

    /** 手动指定 iptv 服务器地址（局域网 NAS / 其它设备）。 */
    private void showServerEditor() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        input.setHint(IptvSource.LOCAL_SERVER + "（内置）");
        input.setText(IptvSource.server(this));
        input.setTextSize(16);

        new AlertDialog.Builder(this)
                .setTitle("直播源地址")
                .setMessage("留空或填 " + IptvSource.LOCAL_SERVER + " 表示用内置服务；\n"
                        + "也可填局域网其它机器的地址，例如：\n"
                        + "http://192.168.31.3:1905（群晖 NAS 上已部署的同款服务）\n\n"
                        + "保存后会立即拉取该地址的 /interface.m3u 播放列表。")
                .setView(input)
                .setPositiveButton("保存并刷新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        IptvSource.setServer(MainActivity.this, input.getText().toString());
                        Toast.makeText(MainActivity.this, "正在拉取直播源…",
                                Toast.LENGTH_SHORT).show();
                        iptv.refresh(iptvListener);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ============================================================
    // 触屏手势（手机 / 平板）
    // ============================================================

    private TextView buildClock() {
        float k = getResources().getDisplayMetrics().heightPixels / 1080f;
        TextView t = new TextView(this);
        t.setTextColor(0xE6FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 40 * k);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setShadowLayer(6f, 0f, 2f, 0xAA000000);
        return t;
    }

    private void startClock() {
        final java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA);
        ui.post(new Runnable() {
            @Override public void run() {
                if (clockView != null)
                    clockView.setText(fmt.format(new java.util.Date()));
                ui.postDelayed(this, 1000);
            }
        });
    }

    private void showAdjOsd(String text) {
        adjOsd.setText(text);
        adjOsd.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideAdj);
        ui.postDelayed(hideAdj, 1200);
    }

    private final Runnable hideAdj = new Runnable() {
        @Override public void run() { if (adjOsd != null) adjOsd.setVisibility(View.GONE); }
    };

    // 内置源启动进度条
    private void showProgress(int pct, String stage) {
        if (!showBootProgress) return;
        if (progressDialog == null) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (24 * getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad, pad, pad);
            progressText = new TextView(this);
            progressBar = new android.widget.ProgressBar(
                    this, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(100);
            box.addView(progressText);
            box.addView(progressBar);
            progressDialog = new AlertDialog.Builder(this)
                    .setTitle("内置源服务启动中")
                    .setView(box)
                    .setCancelable(true)
                    .setNegativeButton("后台继续", null)
                    .show();
        }
        progressBar.setProgress(pct);
        progressText.setText(stage + "  " + pct + "%");
        if (pct >= 100) {
            showBootProgress = false;
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (progressDialog != null) { progressDialog.dismiss(); progressDialog = null; }
                }
            }, 800);
        }
    }

    /** 回看：弹出当天节目单，选已播/正在播节目即回看（央视频 48 台）。 */
    private void showReplay() {
        Channel ch = channels.get(currentIndex);
        if (ch.isExternal()) {
            Toast.makeText(this, "内置源暂不支持回看，请切到央视频频道", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<EpgManager.Program> ps = epg == null
                ? java.util.Collections.<EpgManager.Program>emptyList()
                : epg.programs(ch.pid);
        long now = System.currentTimeMillis() / 1000L;
        final java.util.List<EpgManager.Program> past = new java.util.ArrayList<>();
        for (EpgManager.Program pr : ps) {
            if (pr.st == 0 || pr.st <= now) past.add(pr);
        }
        if (past.isEmpty()) {
            Toast.makeText(this, "节目单还没加载出来，稍后再试", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[past.size()];
        int sel = past.size() - 1;
        for (int i = 0; i < past.size(); i++) {
            EpgManager.Program pr = past.get(i);
            boolean live = pr.st > 0 && pr.et > now;
            items[i] = pr.startText + "  " + pr.name + (live ? "  （直播中）" : "");
            if (live) sel = i;
        }
        final int fsel = sel;
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(ch.name + " · 回看（当天节目单）")
                .setSingleChoiceItems(items, sel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        EpgManager.Program pr = past.get(which);
                        if (which == fsel && pr.et > System.currentTimeMillis()/1000L) {
                            switchTo(currentIndex);
                            return;
                        }
                        String expr = "window.__YSPTV?window.__YSPTV.replay("
                                + org.json.JSONObject.quote(pr.name) + ","
                                + org.json.JSONObject.quote(pr.startText) + "):'NOJS'";
                        web.evaluateJavascript(expr, new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String v) {
                                if (v != null && v.contains("CLICK")) {
                                    Toast.makeText(MainActivity.this,
                                            "正在回看：" + pr.name, Toast.LENGTH_SHORT).show();
                                } else {
                                    Toast.makeText(MainActivity.this,
                                            "该节目在页面节目单里没找到回放入口，可能不支持回看",
                                            Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
        if (dlg.getListView() != null) dlg.getListView().setSelection(sel);
    }

    private void setupGestures() {
        final GestureDetector gd = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {

            /** 单击（排除双击的第一下）：开/关频道列表；卡住状态时单击 = 重试。 */
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                // 连接不上/重试界面下也能单击打开频道列表换台
                if (panel.isOpen()) panel.close();
                else panel.open(currentIndex);
                return true;
            }

            /** 双击 = 收藏 / 取消收藏当前台。 */
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!stuck) toggleFavorite();
                return true;
            }

            /** 上下快速滑动 = 换台。上滑下一个台，下滑上一个台。 */
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2,
                                             float vx, float vy) {
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                float min = getResources().getDisplayMetrics().heightPixels * 0.12f;
                if (Math.abs(dy) > min && Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    if (panel.isOpen()) return false;
                    zap(dy < 0 ? +1 : -1);
                    return true;
                }
                return false;
            }
        });

        touchLayer.setOnTouchListener(new View.OnTouchListener() {
            private float startY, startVal;
            private boolean adjusting;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                int w = v.getWidth(), h = v.getHeight();
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startY = ev.getY(); adjusting = false;
                        if (ev.getX() < w / 2f) {
                            float b = getWindow().getAttributes().screenBrightness;
                            startVal = b < 0 ? 0.5f : b;
                        } else {
                            android.media.AudioManager am = (android.media.AudioManager)
                                    getSystemService(Context.AUDIO_SERVICE);
                            startVal = am.getStreamVolume(
                                    android.media.AudioManager.STREAM_MUSIC);
                        }
                        break;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = startY - ev.getY();
                        if (!adjusting && Math.abs(dy) > h * 0.06f
                                && !panel.isOpen()) adjusting = true;
                        if (adjusting) {
                            float frac = dy / (h * 0.7f);
                            if (ev.getX() < w / 2f) {
                                float b = Math.max(0.02f, Math.min(1f, startVal + frac));
                                WindowManager.LayoutParams lp = getWindow().getAttributes();
                                lp.screenBrightness = b;
                                getWindow().setAttributes(lp);
                                showAdjOsd("亮度 " + Math.round(b * 100) + "%");
                            } else {
                                android.media.AudioManager am = (android.media.AudioManager)
                                        getSystemService(Context.AUDIO_SERVICE);
                                int max = am.getStreamMaxVolume(
                                        android.media.AudioManager.STREAM_MUSIC);
                                int vol = Math.max(0, Math.min(max,
                                        Math.round(startVal + frac * max)));
                                am.setStreamVolume(
                                        android.media.AudioManager.STREAM_MUSIC, vol, 0);
                                showAdjOsd("音量 " + Math.round(vol * 100f / max) + "%");
                            }
                            return true;
                        }
                        break;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (adjusting) { adjusting = false; return true; }
                        break;
                }
                gd.onTouchEvent(ev);
                return true; // 网页不需要触摸，全部收下
            }
        });
    }

    /** 收藏 / 取消收藏当前台，并同步到频道列表。 */
    private void toggleFavorite() {
        Channel ch = channels.get(currentIndex);
        boolean fav = Favorites.toggle(this, ch.pid);
        panel.setFavorites(Favorites.all(this));
        Toast.makeText(this, (fav ? "已收藏 " : "已取消收藏 ") + ch.name,
                Toast.LENGTH_SHORT).show();
    }

    // ============================================================
    // 数字选台（遥控器数字键）
    // ============================================================

    private TextView buildDigitOsd() {
        float k = getResources().getDisplayMetrics().heightPixels / 1080f;
        TextView t = new TextView(this);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 72 * k);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setBackgroundColor(0xB3000000);
        t.setPadding((int) (24 * k), (int) (10 * k), (int) (24 * k), (int) (14 * k));
        t.setVisibility(View.GONE);
        return t;
    }

    private void pushDigit(int d) {
        if (panel.isOpen()) panel.close();
        ui.removeCallbacks(digitCommit);
        digitBuf = digitBuf < 0 ? d : digitBuf * 10 + d;
        if (digitBuf > 999) {
            digitBuf = -1;
            digitOsd.setVisibility(View.GONE);
            return;
        }
        digitOsd.setText(String.valueOf(digitBuf));
        digitOsd.setVisibility(View.VISIBLE);
        ui.postDelayed(digitCommit, DIGIT_COMMIT_MS);
    }

    private void commitDigit() {
        ui.removeCallbacks(digitCommit);
        int no = digitBuf;
        digitBuf = -1;
        digitOsd.setVisibility(View.GONE);
        if (no <= 0) return;
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).no == no) {
                switchTo(i);
                return;
            }
        }
        Toast.makeText(this, "没有 " + no + " 号频道", Toast.LENGTH_SHORT).show();
    }

    private static boolean isDigitKey(int code) {
        return (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9)
                || (code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9);
    }

    // ============================================================
    // 遥控器
    // ============================================================

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();

        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN: {
                    long now = SystemClock.uptimeMillis();
                    if (e.getRepeatCount() > 0 && now - lastZapAt < ZAP_THROTTLE_MS) return true;
                    lastZapAt = now;
                    int d = (code == KeyEvent.KEYCODE_DPAD_UP) ? -1 : 1;
                    if (panel.isOpen()) {
                        panel.move(d);                 // 列表打开时：选台
                    } else if (stuck) {
                        stuck = false;
                        zap(d);                        // 卡住状态：直接换台
                    } else {
                        zap(d);                        // 列表关闭时：直接换台
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_SPACE: {
                    // 长按 OK（出现第一次长按重复）= 收藏 / 取消收藏当前台
                    if (e.getRepeatCount() == 1) {
                        if (!panel.isOpen() && !stuck) toggleFavorite();
                        return true;
                    }
                    if (e.getRepeatCount() > 1) return true;
                    if (panel.isOpen()) {
                        panel.confirm();
                    } else if (stuck) {
                        panel.open(currentIndex);      // 失败后按 OK 打开列表换台
                    } else if (!overlay.isShowing()) {
                        panel.open(currentIndex);      // OK 从左侧滑出频道列表
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_SETTINGS: {
                    // 遥控器「设置」键必须由应用消费并打开直播源设置；
                    // 不消费会被盒子系统接管，直接跳到系统设置。
                    if (panel.isOpen()) panel.close();
                    showIptvSettings();
                    return true;
                }

                case KeyEvent.KEYCODE_MENU: {
                    if (panel.isOpen()) {
                        panel.close();
                        showIptvSettings();
                    } else {
                        showReplay();
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_MEDIA_REWIND: {
                    if (!panel.isOpen()) showReplay();
                    return true;
                }

                case KeyEvent.KEYCODE_BACK: {
                    if (panel.isOpen()) {
                        panel.close();
                        return true;
                    }
                    long now = SystemClock.uptimeMillis();
                    if (now - lastBackAt < BACK_EXIT_MS) {
                        finish();
                    } else {
                        lastBackAt = now;
                        Toast.makeText(this, "再按一次退出", Toast.LENGTH_SHORT).show();
                    }
                    return true;
                }

                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT: {
                    if (panel.isOpen()) {
                        // 列表打开时 ◀▶ 切换分组页签（收藏/央视/卫视/全部）
                        panel.cycleMode(code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                    }
                    return true;
                }

                default: {
                    if (isDigitKey(code)) {
                        int d = (code >= KeyEvent.KEYCODE_NUMPAD_0
                                && code <= KeyEvent.KEYCODE_NUMPAD_9)
                                ? code - KeyEvent.KEYCODE_NUMPAD_0
                                : code - KeyEvent.KEYCODE_0;
                        pushDigit(d);
                        return true;
                    }
                }
            }
        } else if (e.getAction() == KeyEvent.ACTION_UP) {
            if (isDigitKey(code)) return true;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_SPACE:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_SETTINGS:
                case KeyEvent.KEYCODE_MENU:
                    return true;
            }
        }

        return super.dispatchKeyEvent(e);
    }

}
