package com.ysp.tv;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 从屏幕左侧滑出的频道列表（v1.1：分组页签 + 收藏星标 + 触屏点选）。
 *
 * <p>完全用原生 View 实现（而不是注入到网页里），好处是：
 * 换台时网页即使整页重载，列表和遮罩也照常显示，不会被网页的 JS 冲掉。
 *
 * <p>交互两套并存：
 * <ul>
 *   <li>遥控器：▲▼ 在当前页签内选台，◀▶ 切页签，OK 确认，◀/返回 关闭；</li>
 *   <li>触屏：点页签切换分组，点频道行直接换台，点右侧暗区关闭。</li>
 * </ul>
 */
public final class ChannelPanel extends FrameLayout {

    public interface Callback {
        /** 用户确认了某个频道（页签内可见索引对应的全局频道下标）。 */
        void onConfirm(int index);

        /** 用户点了「直播源设置」。 */
        void onOpenSettings();
    }

    public interface ProgramProvider {
        /** 返回该频道「正在播」的节目名，没有就返回空串。 */
        String programOf(int index);

        /** 返回该频道「接下来」的节目名，没有就返回空串。 */
        String nextProgramOf(int index);
    }

    /** 级联分组：一级 收藏 / 央视频网页直播 / 内置源；二级随一级变化。 */
    public static final int MODE_FAV = 0;
    public static final int MODE_YSP = 1;
    public static final int MODE_EXT = 2;
    public static final int MODE_ALL = 3;
    private static final int MODE_COUNT = 4;
    private static final String[] MODE_LABELS = {"收藏", "央视频网页直播", "内置源", "全部"};
    private int subMode = 0;
    private final java.util.List<String> subLabels = new ArrayList<>();
    private LinearLayout subTabsBox;

    private final List<Channel> channels;
    private final List<Row> rows = new ArrayList<>();
    /** 当前页签下可见频道的全局下标。 */
    private final List<Integer> visible = new ArrayList<>();
    private final TextView[] tabViews = new TextView[MODE_COUNT];
    private final View scrim;
    private final LinearLayout panel;
    private final LinearLayout rowsBox;
    private final ScrollView scroll;
    private final int panelW;

    private Callback callback;
    private ProgramProvider provider;
    private int selected;      // 全局频道下标
    private int mode = MODE_YSP;
    private boolean opened;
    private TextView settingsView;
    private boolean settingsSelected;
    private Set<String> favPids;
    private String query = "";   // 搜索关键词（空 = 不筛选）

    private final float k;

    private static final class Row {
        View root;
        TextView no;
        TextView star;
        TextView name;
        TextView sub;
        TextView program;
        TextView next;
    }

    public ChannelPanel(Context ctx, List<Channel> channels) {
        super(ctx);
        this.channels = channels;
        this.k = ctx.getResources().getDisplayMetrics().heightPixels / 1080f;

        setVisibility(GONE);
        setBackgroundColor(Color.TRANSPARENT);

        // ---- 背景压暗（触屏点这里 = 关闭列表）----
        scrim = new View(ctx);
        scrim.setBackgroundColor(0xB4000000);
        scrim.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                close();
            }
        });
        addView(scrim, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // ---- 左侧面板 ----
        panelW = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.40f);
        panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xFF10131A);
        LayoutParams plp = new LayoutParams(panelW, LayoutParams.MATCH_PARENT);
        plp.gravity = Gravity.START;
        addView(panel, plp);

        // 标题
        TextView title = new TextView(ctx);
        title.setText(R.string.panel_title);
        title.setTextColor(0xFFFFFFFF);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42 * k);
        title.setPadding((int) (28 * k), (int) (26 * k), (int) (28 * k), (int) (12 * k));
        panel.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- 搜索框（按台名/节目名筛选）----
        final android.widget.EditText search = new android.widget.EditText(ctx);
        search.setHint("搜索台名 / 节目…");
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        search.setTextColor(0xFFE8EDF5);
        search.setHintTextColor(0xFF5A6476);
        search.setPadding((int) (18 * k), (int) (6 * k), (int) (18 * k), (int) (6 * k));
        search.setBackgroundColor(0xFF1B202B);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.setMargins((int) (20 * k), (int) (4 * k), (int) (20 * k), (int) (8 * k));
        search.setLayoutParams(slp);
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString().trim();
                rebuildVisible();
                if (!visible.isEmpty()) selected = visible.get(0);
                applySelection();
                scrollToSelected(false);
            }
            @Override public void afterTextChanged(android.text.Editable e) {}
        });
        panel.addView(search);

        // ---- 一级分组行 ----
        LinearLayout tabs = new LinearLayout(ctx);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding((int) (20 * k), 0, (int) (20 * k), (int) (8 * k));
        panel.addView(tabs, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < MODE_COUNT; i++) {
            final int m = i;
            TextView t = new TextView(ctx);
            t.setText(MODE_LABELS[i]);
            t.setGravity(Gravity.CENTER);
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
            t.setPadding((int) (22 * k), (int) (10 * k), (int) (22 * k), (int) (10 * k));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
            tlp.rightMargin = (int) (12 * k);
            t.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { setMode(m, true); }
            });
            tabs.addView(t, tlp);
            tabViews[i] = t;
        }
        // ---- 二级分组行（横向滚动）----
        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        subTabsBox = new LinearLayout(ctx);
        subTabsBox.setOrientation(LinearLayout.HORIZONTAL);
        subTabsBox.setPadding((int) (20 * k), 0, (int) (20 * k), (int) (12 * k));
        hsv.addView(subTabsBox);
        panel.addView(hsv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        rebuildSubTabs();

        // 分隔线
        View line = new View(ctx);
        line.setBackgroundColor(0xFF262B36);
        panel.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, (int) (1 * k))));

        // 频道行
        scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        rowsBox = new LinearLayout(ctx);
        rowsBox.setOrientation(LinearLayout.VERTICAL);
        int padV = (int) (10 * k);
        rowsBox.setPadding(0, padV, 0, padV);
        scroll.addView(rowsBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        rebuildRows(ctx);

        // 底部：直播源设置入口（触屏点按 / 遥控器 OK）
        TextView settings = new TextView(ctx);
        settingsView = settings;
        settings.setText("⚙ 直播源设置（iptv 服务器地址）");
        settings.setTextColor(0xFF9DB2D6);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_PX, 26 * k);
        settings.setPadding((int) (28 * k), (int) (12 * k), (int) (28 * k), (int) (20 * k));
        settings.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (callback != null) callback.onOpenSettings();
            }
        });
        panel.addView(settings, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /** 外部直播源列表更新后重建全部行（频道清单由 MainActivity 原地更新）。 */
    public void reloadChannels() {
        rebuildRows(getContext());
        rebuildSubTabs();
        applyStars();
        rebuildVisible();
        applyModeTabs();
        if (selected >= channels.size()) selected = Math.max(0, channels.size() - 1);
        applySelection();
    }

    private void rebuildRows(Context ctx) {
        rows.clear();
        rowsBox.removeAllViews();
        for (int i = 0; i < channels.size(); i++) {
            Row r = buildRow(ctx, channels.get(i), i);
            rows.add(r);
            rowsBox.addView(r.root);
        }
    }

    private Row buildRow(Context ctx, final Channel ch, final int index) {
        Row r = new Row();

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        int p = (int) (16 * k);
        root.setPadding((int) (18 * k), p, (int) (18 * k), p);
        LinearLayout.LayoutParams rootLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rootLp.setMargins((int) (12 * k), (int) (3 * k), (int) (12 * k), (int) (3 * k));
        root.setLayoutParams(rootLp);
        // 触屏：点频道行直接换台；同时给遥控器一个可点中的视觉反馈
        root.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (!opened) return;
                close();
                if (callback != null) callback.onConfirm(index);
            }
        });

        // 台号
        TextView no = new TextView(ctx);
        no.setText(String.valueOf(ch.no));
        no.setGravity(Gravity.CENTER);
        no.setTextColor(0xFFAEB8C8);
        no.setTextSize(TypedValue.COMPLEX_UNIT_PX, 34 * k);
        no.setTypeface(no.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(no, new LinearLayout.LayoutParams((int) (76 * k), -2));

        // 收藏星标
        TextView star = new TextView(ctx);
        star.setGravity(Gravity.CENTER);
        star.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        star.setPadding(0, 0, (int) (4 * k), 0);
        root.addView(star, new LinearLayout.LayoutParams((int) (34 * k), -2));

        // 台名 + 副名
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding((int) (8 * k), 0, 0, 0);

        TextView name = new TextView(ctx);
        name.setText(ch.shortName());
        name.setTextColor(0xFFE8EDF5);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, 36 * k);
        name.setSingleLine(true);
        col.addView(name);

        TextView sub = new TextView(ctx);
        sub.setText(ch.subName());
        sub.setTextColor(0xFF7E8899);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
        sub.setSingleLine(true);
        if (ch.subName().isEmpty()) sub.setVisibility(GONE);
        col.addView(sub);

        root.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

        // 正在播 + 接下来（右对齐，两行）
        LinearLayout progCol = new LinearLayout(ctx);
        progCol.setOrientation(LinearLayout.VERTICAL);
        progCol.setGravity(Gravity.END);

        TextView program = new TextView(ctx);
        program.setTextColor(0xFF8A94A6);
        program.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
        program.setGravity(Gravity.END);
        program.setSingleLine(true);
        program.setMaxWidth((int) (panelW * 0.34f));
        program.setEllipsize(android.text.TextUtils.TruncateAt.END);
        progCol.addView(program, new LinearLayout.LayoutParams(-2, -2));

        TextView next = new TextView(ctx);
        next.setTextColor(0xFF5A6476);
        next.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20 * k);
        next.setGravity(Gravity.END);
        next.setSingleLine(true);
        next.setMaxWidth((int) (panelW * 0.34f));
        next.setEllipsize(android.text.TextUtils.TruncateAt.END);
        progCol.addView(next, new LinearLayout.LayoutParams(-2, -2));

        root.addView(progCol, new LinearLayout.LayoutParams(-2, -2));

        r.root = root;
        r.no = no;
        r.star = star;
        r.name = name;
        r.sub = sub;
        r.program = program;
        r.next = next;
        return r;
    }

    // ===================== 对外接口 =====================

    public void setCallback(Callback c) {
        this.callback = c;
    }

    public void setProgramProvider(ProgramProvider p) {
        this.provider = p;
    }

    public boolean isOpen() {
        return opened;
    }

    public int getSelected() {
        return selected;
    }

    /** 收藏集合变化后调用，刷新星标和「收藏」页签内容。 */
    public void setFavorites(Set<String> pids) {
        favPids = pids;
        applyStars();
        if (opened) rebuildVisible();
    }

    private void applyStars() {
        if (favPids == null) return;
        for (int i = 0; i < channels.size(); i++) {
            boolean fav = favPids.contains(channels.get(i).pid);
            Row r = rows.get(i);
            r.star.setText(fav ? "★" : "☆");
            r.star.setTextColor(fav ? 0xFFFFC53D : 0xFF4A5468);
        }
    }

    /** 重新拉一遍每个台的「正在播」「接下来」，需要时刷新界面文字。 */
    public void refreshPrograms() {
        if (provider == null) return;
        for (int i = 0; i < rows.size(); i++) {
            String t = provider.programOf(i);
            rows.get(i).program.setText(t == null ? "" : t);
            String n = provider.nextProgramOf(i);
            rows.get(i).next.setText(n == null || n.isEmpty() ? "" : "接下来 " + n);
        }
    }

    /** 只更新某一行，避免信息频繁变化时整列表重刷。 */
    public void setProgram(int index, String text) {
        if (index < 0 || index >= rows.size()) return;
        rows.get(index).program.setText(text == null ? "" : text);
    }

    public void open(int focusIndex) {
        if (opened) return;
        opened = true;
        settingsSelected = false;

        // 默认页签：有收藏先展示收藏，否则展示全部
        if (favPids != null && !favPids.isEmpty() && mode == MODE_YSP && firstOpen) {
            setMode(MODE_FAV, false);
        } else {
            rebuildVisible();
        }
        firstOpen = false;

        selected = Math.max(0, Math.min(channels.size() - 1, focusIndex));
        if (!visible.isEmpty() && !visible.contains(selected)) {
            selected = nearestVisible(selected);
        }
        refreshPrograms();
        applyStars();
        applyModeTabs();
        applySelection();

        setVisibility(VISIBLE);
        panel.setTranslationX(-panelW);
        scrim.setAlpha(0f);
        panel.animate().translationX(0f).setDuration(200).start();
        scrim.animate().alpha(1f).setDuration(200).start();
        scrollToSelected(false);
    }

    private boolean firstOpen = true;

    public void close() {
        if (!opened) return;
        opened = false;
        panel.animate().translationX(-panelW).setDuration(170)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        if (!opened) setVisibility(GONE);
                    }
                }).start();
        scrim.animate().alpha(0f).setDuration(170).start();
    }

    /** 切换分组页签。byUser = 是否来自用户操作（需要跳到该分组第一个台）。 */
    public void setMode(int m, boolean byUser) {
        settingsSelected = false;
        mode = m;
        subMode = 0;
        rebuildSubTabs();
        rebuildVisible();
        applyModeTabs();
        if (!visible.isEmpty()) {
            selected = byUser ? visible.get(0) : nearestVisible(selected);
        }
        applySelection();
        scrollToSelected(true);
    }

    /** 当前页签上下移动选中项（跳过不可见行）。 */
    public void move(int delta) {
        if (!opened) return;
        // 底部「直播源设置」也是遥控器可达项：列表末尾再按▼（或开头按▲）
        // 落到设置入口，再按▼回列表开头、按▲回列表末尾。
        // 以前 move 只在频道间循环，设置入口遥控器永远选不到，
        // 用户只能按遥控器「设置」键，而该键未被应用消费、被盒子系统接管打开系统设置。
        if (visible.isEmpty()) {
            settingsSelected = true;
            applySelection();
            return;
        }
        if (settingsSelected) {
            settingsSelected = false;
            selected = delta > 0 ? visible.get(0) : visible.get(visible.size() - 1);
            applySelection();
            scrollToSelected(true);
            return;
        }
        int pos = visible.indexOf(selected);
        if (pos < 0) pos = 0;
        int next = pos + delta;
        if (next < 0 || next >= visible.size()) {
            settingsSelected = true;
            applySelection();
            return;
        }
        selected = visible.get(next);
        applySelection();
        scrollToSelected(true);
    }

    /** 页签内 ◀▶ 切换。返回是否切换了。 */
    public boolean cycleMode(int dir) {
        // ◀▶ 先在二级分组内移动；到头后再切一级分组，
        // 否则遥控器在「央视频/内置源」下永远切不到「收藏/全部」。
        int nextSub = subMode + dir;
        if (subLabels.size() > 1 && nextSub >= 0 && nextSub < subLabels.size()) {
            subMode = nextSub;
            rebuildSubTabs(); rebuildVisible();
            if (!visible.isEmpty()) selected = visible.get(0);
            applySelection(); scrollToSelected(true);
        } else {
            int nextMode = ((mode + dir) % MODE_COUNT + MODE_COUNT) % MODE_COUNT;
            setMode(nextMode, true);
            // 向左切入带二级分组的一级时，落到最后一个二级分组，符合左右连续移动直觉
            if (dir < 0 && subLabels.size() > 1) {
                subMode = subLabels.size() - 1;
                rebuildSubTabs(); rebuildVisible();
                if (!visible.isEmpty()) selected = visible.get(0);
                applySelection(); scrollToSelected(true);
            }
        }
        return true;
    }

    private void rebuildSubTabs() {
        subLabels.clear();
        if (mode == MODE_YSP) { subLabels.add("央视"); subLabels.add("卫视"); }
        else if (mode == MODE_EXT) {
            for (Channel c : channels) {
                if (c.isExternal() && !c.group.isEmpty() && !subLabels.contains(c.group))
                    subLabels.add(c.group);
            }
        }
        if (subMode >= subLabels.size()) subMode = 0;
        if (subTabsBox == null) return;
        subTabsBox.removeAllViews();
        Context ctx = getContext();
        for (int i = 0; i < subLabels.size(); i++) {
            final int m = i;
            TextView t = new TextView(ctx);
            t.setText(subLabels.get(i));
            t.setGravity(Gravity.CENTER);
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
            t.setPadding((int) (18 * k), (int) (8 * k), (int) (18 * k), (int) (8 * k));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
            tlp.rightMargin = (int) (10 * k);
            boolean on = (i == subMode);
            t.setTextColor(on ? 0xFFFFFFFF : 0xFF8A94A6);
            GradientDrawable g = new GradientDrawable();
            g.setColor(on ? 0xFF2E7D5B : 0x22FFFFFF);
            g.setCornerRadius(999);
            t.setBackground(g);
            t.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    subMode = m; rebuildSubTabs(); rebuildVisible();
                    if (!visible.isEmpty()) selected = visible.get(0);
                    applySelection(); scrollToSelected(true);
                }
            });
            subTabsBox.addView(t, tlp);
        }
        subTabsBox.setVisibility(subLabels.isEmpty() ? GONE : VISIBLE);
    }

    private int nearestVisible(int idx) {
        int best = idx;
        int bestDist = Integer.MAX_VALUE;
        for (int v : visible) {
            int d = Math.abs(v - idx);
            if (d < bestDist) {
                bestDist = d;
                best = v;
            }
        }
        return best;
    }

    private void rebuildVisible() {
        visible.clear();
        for (int i = 0; i < channels.size(); i++) {
            Channel c = channels.get(i);
            boolean show;
            switch (mode) {
                case MODE_FAV:
                    show = favPids != null && favPids.contains(c.pid);
                    break;
                case MODE_YSP:
                    show = !c.isExternal() && (subMode == 0 ? c.isCctv() : !c.isCctv());
                    break;
                case MODE_EXT:
                    show = c.isExternal() && (subLabels.isEmpty()
                            || c.group.equals(subLabels.get(Math.min(subMode, subLabels.size()-1))));
                    break;
                default:
                    show = true;
            }
            // 搜索过滤：台名/节目名包含关键词
            if (show && !query.isEmpty()) {
                String prog = provider == null ? "" : provider.programOf(i);
                show = c.name.toLowerCase().contains(query.toLowerCase())
                        || (prog != null && prog.toLowerCase().contains(query.toLowerCase()));
            }
            rows.get(i).root.setVisibility(show ? VISIBLE : GONE);
            if (show) visible.add(i);
        }
    }

    private void applyModeTabs() {
        for (int i = 0; i < MODE_COUNT; i++) {
            boolean on = (i == mode);
            TextView t = tabViews[i];
            t.setTextColor(on ? 0xFFFFFFFF : 0xFF8A94A6);
            GradientDrawable g = new GradientDrawable();
            g.setColor(on ? 0xFF1A6FE8 : 0x22FFFFFF);
            g.setCornerRadius(999);
            t.setBackground(g);
        }
    }

    private void applyHint() {
    }

    private void scrollToSelected(boolean smooth) {
        if (selected < 0 || selected >= rows.size()) return;
        final View v = rows.get(selected).root;
        if (v.getVisibility() != VISIBLE) return;
        final int target = v.getTop() - scroll.getHeight() / 2 + v.getHeight() / 2;
        if (smooth) {
            scroll.smoothScrollTo(0, Math.max(0, target));
        } else {
            scroll.post(new Runnable() {
                @Override public void run() {
                    scroll.scrollTo(0, Math.max(0, target));
                }
            });
        }
    }

    private void applySelection() {
        if (settingsView != null) {
            settingsView.setBackground(settingsSelected ? highlight() : null);
            settingsView.setTextColor(settingsSelected ? 0xFFFFFFFF : 0xFF9DB2D6);
        }
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            boolean on = (i == selected) && !settingsSelected;
            r.root.setBackground(on ? highlight() : null);
            r.no.setTextColor(on ? 0xFFFFFFFF : 0xFFAEB8C8);
            r.name.setTextColor(on ? 0xFFFFFFFF : 0xFFE8EDF5);
            r.sub.setTextColor(on ? 0xFFD3DBE8 : 0xFF7E8899);
            r.program.setTextColor(on ? 0xFFD3DBE8 : 0xFF8A94A6);
            r.next.setTextColor(on ? 0xFF8A94A6 : 0xFF5A6476);
        }
    }

    private GradientDrawable highlight() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF1A6FE8);
        g.setCornerRadius(10 * k);
        return g;
    }

    /** 确认当前选中项。 */
    public void confirm() {
        if (!opened) return;
        if (settingsSelected) {
            settingsSelected = false;
            close();
            if (callback != null) callback.onOpenSettings();
            return;
        }
        final int idx = selected;
        close();
        if (callback != null) callback.onConfirm(idx);
    }
}
