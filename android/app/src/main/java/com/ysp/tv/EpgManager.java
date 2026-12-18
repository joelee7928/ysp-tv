package com.ysp.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 节目单（EPG）管理器。
 *
 * <p>数据源就是央视频网页自己在用的那个接口：
 * {@code https://capi.yangshipin.cn/api/yspepg/program/<pid>}，
 * 返回 protobuf。这里用一个极简的 protobuf wire-format 读取器解析，
 * 只取需要的字段，不依赖任何生成的类，也不受网页改 class 名影响。
 *
 * <pre>
 * Response { code=1(uint32)  dataList=2(repeated Program)  message=3(string)  updateTime=4(uint64) }
 * Program  { programId=1  name=2(string)  st=3(uint64)  et=4(uint64)
 *            startTime=5(string "HH:MM")  endTime=6(string)  duration=7  isVip=8 ... }
 * </pre>
 */
public final class EpgManager {

    private static final String EPG_BASE = "https://capi.yangshipin.cn/api/yspepg/program/";
    private static final SimpleDateFormat HM =
            new SimpleDateFormat("HH:mm", Locale.CHINA);

    /** 一个节目。 */
    public static final class Program {
        public final String name;
        public final long st;       // epoch 秒，0 表示未知
        public final long et;
        public final String startText;  // "01:02"
        public final String endText;

        Program(String name, long st, long et, String startText, String endText) {
            this.name = name;
            this.st = st;
            this.et = et;
            this.startText = startText;
            this.endText = endText;
        }
    }

    public interface Listener {
        /** 一轮批量刷新结束。 */
        void onEpgUpdated();
    }

    private final String userAgent;
    private final Map<String, List<Program>> cache = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(6);
    private volatile Listener listener;

    public EpgManager(String userAgent) {
        this.userAgent = userAgent;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** 某个台当前正在播的节目名；取不到返回空串（调用方回退到网页 DOM 里的信息）。 */
    public String nowPlaying(String pid) {
        List<Program> ps = cache.get(pid);
        if (ps == null || ps.isEmpty()) return "";

        long now = System.currentTimeMillis() / 1000L;
        // 首选：epoch 时间戳区间（不受时区/跨天影响）
        for (Program p : ps) {
            if (p.st > 0 && p.et > 0 && p.st <= now && now < p.et) return p.name;
        }
        // 回退：按 "HH:MM" 字符串比较
        String hm = HM.format(new Date());
        Program best = null;
        for (Program p : ps) {
            if (p.startText == null || p.startText.length() < 5) continue;
            if (p.startText.compareTo(hm) <= 0) best = p;
            else break;
        }
        if (best == null) best = ps.get(0);
        return best == null ? "" : best.name;
    }

    public List<Program> programs(String pid) {
        List<Program> ps = cache.get(pid);
        return ps == null ? Collections.<Program>emptyList() : ps;
    }

    /** 某个台「接下来」要播的节目名；取不到返回空串。 */
    public String nextPlaying(String pid) {
        List<Program> ps = cache.get(pid);
        if (ps == null || ps.size() < 2) return "";
        long now = System.currentTimeMillis() / 1000L;
        // 优先用 epoch 时间戳：找第一个 st > now 的节目
        for (Program p : ps) {
            if (p.st > 0 && p.st > now) return p.name;
        }
        // 回退：按 "HH:MM" 字符串找当前节目之后的下一个
        String hm = HM.format(new Date());
        for (int i = 0; i < ps.size(); i++) {
            Program p = ps.get(i);
            if (p.startText == null || p.startText.length() < 5) continue;
            if (p.startText.compareTo(hm) > 0) return p.name;
        }
        return "";
    }

    /** 并发抓取全部频道的节目单（外部直播源频道没有央视频节目单，跳过）。 */
    public void refreshAll(final List<Channel> channels) {
        int n = 0;
        for (Channel ch : channels) {
            if (ch.isExternal()) continue;
            n++;
        }
        final AtomicInteger left = new AtomicInteger(n);
        for (final Channel ch : channels) {
            if (ch.isExternal()) continue;
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        List<Program> ps = fetch(ch.pid);
                        if (ps != null && !ps.isEmpty()) cache.put(ch.pid, ps);
                    } catch (Throwable ignored) {
                        // 单个台失败不影响其它台
                    } finally {
                        if (left.decrementAndGet() == 0) {
                            Listener l = listener;
                            if (l != null) l.onEpgUpdated();
                        }
                    }
                }
            });
        }
    }

    public void shutdown() {
        pool.shutdownNow();
    }

    // ===================== 网络 =====================

    private List<Program> fetch(String pid) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(EPG_BASE + pid).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", userAgent);
            c.setRequestProperty("Referer", "https://www.yangshipin.cn/");
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            if (code != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int k;
            while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
            in.close();
            return parse(bo.toByteArray());
        } finally {
            c.disconnect();
        }
    }

    // ===================== protobuf 解析 =====================

    /** 极简 protobuf 读取器（只做 varint 和 length-delimited）。 */
    private static final class Rd {
        final byte[] b;
        int i;
        final int end;

        Rd(byte[] b, int off, int len) {
            this.b = b;
            this.i = off;
            this.end = Math.min(off + len, b.length);
        }

        boolean has() {
            return i < end;
        }

        long vint() {
            long r = 0;
            int s = 0;
            while (i < end) {
                int x = b[i++] & 0xff;
                r |= ((long) (x & 0x7f)) << s;
                if ((x & 0x80) == 0) break;
                s += 7;
                if (s > 63) break;
            }
            return r;
        }

        byte[] sub() {
            int len = (int) vint();
            if (len < 0 || i + len > end) len = Math.max(0, end - i);
            byte[] o = new byte[len];
            System.arraycopy(b, i, o, 0, len);
            i += len;
            return o;
        }

        void skip(int wire) {
            if (wire == 0) vint();
            else if (wire == 1) i += 8;
            else if (wire == 5) i += 4;
            else i = end;
        }
    }

    static List<Program> parse(byte[] data) {
        List<Program> out = new ArrayList<>();
        if (data == null || data.length == 0) return out;
        Rd r = new Rd(data, 0, data.length);
        while (r.has()) {
            long key = r.vint();
            int field = (int) (key >>> 3);
            int wire = (int) (key & 7);
            if (wire == 2) {
                byte[] sub = r.sub();
                if (field == 2) {
                    Program p = parseProgram(sub);
                    if (p != null) out.add(p);
                }
            } else {
                r.skip(wire);
            }
        }
        return out;
    }

    private static Program parseProgram(byte[] d) {
        Rd r = new Rd(d, 0, d.length);
        String name = null, sTime = null, eTime = null;
        long st = 0, et = 0;
        while (r.has()) {
            long key = r.vint();
            int field = (int) (key >>> 3);
            int wire = (int) (key & 7);
            if (wire == 2) {
                byte[] s = r.sub();
                if (field == 2) name = new String(s, StandardCharsets.UTF_8);
                else if (field == 5) sTime = new String(s, StandardCharsets.UTF_8);
                else if (field == 6) eTime = new String(s, StandardCharsets.UTF_8);
            } else if (wire == 0) {
                long v = r.vint();
                if (field == 3) st = v;
                else if (field == 4) et = v;
            } else {
                r.skip(wire);
            }
        }
        if (name == null || name.length() == 0) return null;
        return new Program(name, st, et, sTime, eTime);
    }
}
