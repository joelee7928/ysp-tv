package com.ysp.tv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 对接 akiralereal/iptv（Node.js 自托管直播源聚合服务）：
 * 从 <code>http://&lt;host&gt;:1905/interface.m3u</code> 拉播放列表并解析成频道。
 *
 * <p>服务端把央视频/咪咕/地方广电/哔哩哔哩等聚合成上千个台，这里原样接入：
 * 台号接在内置 48 个台之后，播放走内置 hls.js 播放页（assets/player.html）。
 */
public final class IptvSource {

    public interface Listener {
        /** 拉取解析完成（无论成败）。 */
        void onLoaded(boolean ok, List<Channel> channels, String message);
    }

    private static final String TAG = "ysp-iptv";
    private static final String PREFS = "ysp_tv_prefs";
    private static final String KEY_SERVER = "iptv_server";
    /** 内置 Node 服务的地址（NodeRunner 启动在本机 1905 端口）。 */
    public static final String LOCAL_SERVER = "http://127.0.0.1:1905";
    private static final int TIMEOUT_MS = 15_000;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private static volatile String cacheServer = "";

    // ===================== 服务器地址配置 =====================

    /** 默认本机内置服务；用户在设置里填了别的地址则用用户的。 */
    public static String server(Context ctx) {
        String s = cacheServer;
        if (!s.isEmpty()) return s;
        s = ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SERVER, "");
        cacheServer = s;
        return s.isEmpty() ? LOCAL_SERVER : s;
    }

    /** 是否用内置本机服务（未在设置里改过地址）。 */
    public static boolean isLocal(Context ctx) {
        return server(ctx).equals(LOCAL_SERVER);
    }

    public static void setServer(Context ctx, String url) {
        String v = url == null ? "" : url.trim();
        if (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        if (v.equals(LOCAL_SERVER)) v = ""; // 本机地址等于默认值，存空
        cacheServer = v;
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SERVER, v).apply();
    }

    public static boolean configured(Context ctx) {
        return !server(ctx).isEmpty();
    }

    /** 拼播放列表地址（mpass 部署的密码前缀由用户直接写进地址里）。 */
    public static String playlistUrl(String server) {
        if (server.endsWith("/interface.m3u")) return server;
        if (server.endsWith(".m3u")) return server;
        return server + "/interface.m3u";
    }

    // ===================== 拉取与解析 =====================

    /** 后台拉取最新播放列表；结果回调到主线程。 */
    public void refresh(final Listener listener) {
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                Result r = null;
                String srv = cacheServer;
                if (srv.isEmpty()) {
                    r = new Result(false, "未配置直播源服务器地址");
                } else {
                    try {
                        String body = httpGet(playlistUrl(srv));
                        r = new Result(true, body);
                    } catch (Throwable t) {
                        Log.w(TAG, "fetch m3u failed: " + t);
                        r = new Result(false, String.valueOf(t.getMessage()));
                    }
                }
                final Result fr = r;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (listener == null) return;
                        if (!fr.ok) {
                            listener.onLoaded(false, null, fr.error);
                            return;
                        }
                        List<Channel> list = parse(fr.body);
                        listener.onLoaded(true, list, list.size() + " 个频道");
                    }
                });
            }
        });
    }

    private static final class Result {
        final boolean ok;
        final String body;
        final String error;
        Result(boolean ok, String v) { this.ok = ok; this.body = ok ? v : null; this.error = ok ? null : v; }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int k;
        while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
        in.close();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 极简 M3U 解析：只关心 #EXTINF 的 group-title 与名称、以及紧随其后的 URL 行。
     * 同名同分组的台保留第一个（服务端已做过一轮去重，这里只防外部源重复追加）。
     */
    public static List<Channel> parse(String m3u) {
        List<Channel> out = new ArrayList<>();
        if (m3u == null || m3u.isEmpty()) return out;

        Map<String, Boolean> seen = new LinkedHashMap<>();
        String pendingGroup = "";
        String pendingName = "";

        String[] lines = m3u.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                if (line.startsWith("#EXTINF")) {
                    pendingGroup = attr(line, "group-title");
                    int c = line.lastIndexOf(',');
                    pendingName = c >= 0 && c < line.length() - 1
                            ? line.substring(c + 1).trim() : "";
                }
                continue;
            }
            // URL 行
            if (pendingName.isEmpty()) continue;
            String name = pendingName;
            pendingName = "";
            String group = pendingGroup;
            String key = group + "|" + name;
            if (seen.containsKey(key)) continue;
            seen.put(key, Boolean.TRUE);

            if (!line.startsWith("http://") && !line.startsWith("https://")) continue;
            String pid = "iptv:" + md5(key).substring(0, 12);
            out.add(new Channel(out.size() + 49, name, pid, line, group));
        }
        return out;
    }

    /** 取 EXTINF 行的属性值，如 group-title="卫视"。 */
    private static String attr(String line, String key) {
        int i = line.indexOf(key + "=\"");
        if (i < 0) return "";
        int s = i + key.length() + 2;
        int e = line.indexOf('"', s);
        return e > s ? line.substring(s, e) : "";
    }

    private static String md5(String s) {
        try {
            MessageDigest d = MessageDigest.getInstance("MD5");
            byte[] b = d.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }
}
