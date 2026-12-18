package com.ysp.tv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 单个频道：台号、名称、央视频 pid、以及央视网 tv.cctv.com 的备用源 slug。
 *
 * <p>pid 来自央视频「电视」页 https://www.yangshipin.cn/tv/home?pid=xxx ，
 * 均可通过其 EPG 接口 https://capi.yangshipin.cn/api/yspepg/program/&lt;pid&gt; 校验。
 */
public final class Channel {

    /** 台号（1..48），用于频道列表和换台遮罩显示。 */
    public final int no;
    /** 显示名，如 "CCTV-1 综合" / "湖南卫视"。 */
    public final String name;
    /** 央视频 pid。外部频道为合成 id（"iptv:<hash>"）。 */
    public final String pid;
    /** tv.cctv.com 备用源路径段，如 "cctv1"；无备用源时为 null。 */
    public final String cctvSlug;
    /** 外部直播源（iptv 服务的 m3u8 直链）；内置频道为 null。 */
    public final String extUrl;
    /** 外部频道的分组名（来自 m3u 的 group-title），内置频道为空串。 */
    public final String group;

    public Channel(int no, String name, String pid, String cctvSlug) {
        this(no, name, pid, cctvSlug, null, "");
    }

    /** 外部直播源频道（iptv 项目 interface.m3u 的条目）。 */
    public Channel(int no, String name, String pid, String extUrl, String group) {
        this(no, name, pid, null, extUrl, group);
    }

    private Channel(int no, String name, String pid, String cctvSlug,
                    String extUrl, String group) {
        this.no = no;
        this.name = name;
        this.pid = pid;
        this.cctvSlug = cctvSlug;
        this.extUrl = extUrl;
        this.group = group == null ? "" : group;
    }

    /** 是否外部直播源频道（m3u8 直链，走内置 hls.js 播放页）。 */
    public boolean isExternal() {
        return extUrl != null;
    }

    /** 主源：外部 m3u8 直链，或央视频网页直播页。 */
    public String primaryUrl() {
        if (extUrl != null) return extUrl;
        return "https://www.yangshipin.cn/tv/home?pid=" + pid;
    }

    /** 备用源：央视网 tv.cctv.com；外部频道和无备用源的内置频道返回 null。 */
    public String fallbackUrl() {
        if (cctvSlug == null) return null;
        return "https://tv.cctv.com/live/" + cctvSlug + "/";
    }

    /** 列表里显示的短名：去掉后缀说明，保留台标主体。 */
    public String shortName() {
        int sp = name.indexOf(' ');
        return sp > 0 ? name.substring(0, sp) : name;
    }

    /** 副标题（CCTV-1 综合 → "综合"；卫视 → ""）。 */
    public String subName() {
        int sp = name.indexOf(' ');
        return sp > 0 ? name.substring(sp + 1) : "";
    }

    /** 是否央视频道（决定列表「央视 / 卫视」分组）。 */
    public boolean isCctv() {
        return shortName().startsWith("CCTV");
    }

    /**
     * 这个台在央视频网页自带频道栏里的显示文本候选（按优先级）。
     *
     * <p>实测页面上的频道栏写作 {@code CCTV1 CCTV2 … CCTV16-HD CCTV16(4K） CCTV17}，
     * 卫视则直接是台名。换台时注入脚本按这个文本去找站内入口来点，
     * 从而做到「只重载播放器组件、页面本身不动」。
     */
    public String[] pageLabels() {
        String s = shortName();
        if (s.startsWith("CCTV-")) {
            String n = s.substring(5);
            if ("16".equals(n)) {
                return new String[]{"CCTV16-HD", "CCTV16(4K）", "CCTV16(4K)", "CCTV16"};
            }
            return new String[]{"CCTV" + n};
        }
        return new String[]{s};
    }

    // ===================== 频道表 =====================

    private static volatile List<Channel> CACHE;

    /**
     * 48 个频道：CCTV-1 ~ CCTV-17（17 个）+ 31 个省级卫视。
     *
     * <p>省级卫视口径为「31 个省级行政区各一套上星综合频道」：
     * 4 直辖市 + 22 省 + 5 自治区（不含中国香港/中国澳门/中国台湾，
     * 也不含深圳卫视这类计划单列市频道）。
     */
    public static List<Channel> all() {
        List<Channel> c = CACHE;
        if (c != null) return c;
        List<Channel> l = new ArrayList<>(48);

        // ---------- 央视 17 套 ----------
        l.add(new Channel(1,  "CCTV-1 综合",     "600001859", "cctv1"));
        l.add(new Channel(2,  "CCTV-2 财经",     "600001800", "cctv2"));
        l.add(new Channel(3,  "CCTV-3 综艺",     "600001801", "cctv3"));
        l.add(new Channel(4,  "CCTV-4 中文国际", "600001814", "cctv4"));
        l.add(new Channel(5,  "CCTV-5 体育",     "600001818", "cctv5"));
        l.add(new Channel(6,  "CCTV-6 电影",     "600001802", "cctv6"));
        l.add(new Channel(7,  "CCTV-7 国防军事", "600004092", "cctv7"));
        l.add(new Channel(8,  "CCTV-8 电视剧",   "600001803", "cctv8"));
        l.add(new Channel(9,  "CCTV-9 纪录",     "600004078", "cctvjilu")); // 央视网里 9 套的 slug 是 cctvjilu
        l.add(new Channel(10, "CCTV-10 科教",    "600001805", "cctv10"));
        l.add(new Channel(11, "CCTV-11 戏曲",    "600001806", "cctv11"));
        l.add(new Channel(12, "CCTV-12 社会与法","600001807", "cctv12"));
        l.add(new Channel(13, "CCTV-13 新闻",    "600001811", "cctv13"));
        l.add(new Channel(14, "CCTV-14 少儿",    "600001809", "cctv14"));
        l.add(new Channel(15, "CCTV-15 音乐",    "600001815", "cctv15"));
        l.add(new Channel(16, "CCTV-16 奥林匹克","600098637", "cctv16"));
        l.add(new Channel(17, "CCTV-17 农业农村","600001810", "cctv17"));

        // ---------- 31 个省级卫视 ----------
        l.add(new Channel(18, "北京卫视",     "600002309", null));
        l.add(new Channel(19, "天津卫视",     "600152137", null));
        l.add(new Channel(20, "河北卫视",     "600002493", null));
        l.add(new Channel(21, "山西卫视",     "600190407", null));
        l.add(new Channel(22, "内蒙古卫视",   "600190401", null));
        l.add(new Channel(23, "辽宁卫视",     "600002505", null));
        l.add(new Channel(24, "吉林卫视",     "600190405", null));
        l.add(new Channel(25, "黑龙江卫视",   "600002498", null));
        l.add(new Channel(26, "东方卫视",     "600002483", null)); // 上海
        l.add(new Channel(27, "江苏卫视",     "600002521", null));
        l.add(new Channel(28, "浙江卫视",     "600002520", null));
        l.add(new Channel(29, "安徽卫视",     "600002532", null));
        l.add(new Channel(30, "福建东南卫视", "600002484", null));
        l.add(new Channel(31, "江西卫视",     "600002503", null));
        l.add(new Channel(32, "山东卫视",     "600002513", null));
        l.add(new Channel(33, "河南卫视",     "600002525", null));
        l.add(new Channel(34, "湖北卫视",     "600002508", null));
        l.add(new Channel(35, "湖南卫视",     "600002475", null));
        l.add(new Channel(36, "广东卫视",     "600002485", null));
        l.add(new Channel(37, "广西卫视",     "600002509", null));
        l.add(new Channel(38, "海南卫视",     "600002506", null));
        l.add(new Channel(39, "重庆卫视",     "600002531", null));
        l.add(new Channel(40, "四川卫视",     "600002516", null));
        l.add(new Channel(41, "贵州卫视",     "600002490", null));
        l.add(new Channel(42, "云南卫视",     "600190402", null));
        l.add(new Channel(43, "西藏卫视",     "600190403", null));
        l.add(new Channel(44, "陕西卫视",     "600190400", null));
        l.add(new Channel(45, "甘肃卫视",     "600190408", null));
        l.add(new Channel(46, "青海卫视",     "600190406", null));
        l.add(new Channel(47, "宁夏卫视",     "600190737", null));
        l.add(new Channel(48, "新疆卫视",     "600152138", null));

        c = Collections.unmodifiableList(l);
        CACHE = c;
        return c;
    }

    public static int indexOfPid(String pid) {
        List<Channel> l = all();
        for (int i = 0; i < l.size(); i++) {
            if (l.get(i).pid.equals(pid)) return i;
        }
        return -1;
    }
}
