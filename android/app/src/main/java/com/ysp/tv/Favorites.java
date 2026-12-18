package com.ysp.tv;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 收藏 + 上次频道等本地状态，存 SharedPreferences。
 *
 * <p>保持极简：收藏直接存 pid 集合，上次频道存台号索引。
 */
public final class Favorites {

    private static final String PREFS = "ysp_tv_prefs";
    private static final String KEY_FAV = "favorites";
    private static final String KEY_LAST = "last_channel";

    private static volatile SharedPreferences SP;

    private static SharedPreferences sp(Context ctx) {
        SharedPreferences s = SP;
        if (s == null) {
            synchronized (Favorites.class) {
                s = SP;
                if (s == null) {
                    s = ctx.getApplicationContext()
                            .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                    SP = s;
                }
            }
        }
        return s;
    }

    /** 收藏某个台。 */
    public static void add(Context ctx, String pid) {
        SharedPreferences s = sp(ctx);
        Set<String> set = new LinkedHashSet<>(raw(s));
        set.add(pid);
        s.edit().putStringSet(KEY_FAV, set).apply();
    }

    /** 取消收藏。返回是否确实移除了（原本就没收藏返回 false）。 */
    public static boolean remove(Context ctx, String pid) {
        SharedPreferences s = sp(ctx);
        Set<String> set = raw(s);
        if (!set.contains(pid)) return false;
        Set<String> next = new LinkedHashSet<>(set);
        next.remove(pid);
        s.edit().putStringSet(KEY_FAV, next).apply();
        return true;
    }

    /** 切换收藏状态。返回 true = 现在是已收藏。 */
    public static boolean toggle(Context ctx, String pid) {
        if (isFav(ctx, pid)) {
            remove(ctx, pid);
            return false;
        }
        add(ctx, pid);
        return true;
    }

    public static boolean isFav(Context ctx, String pid) {
        return raw(sp(ctx)).contains(pid);
    }

    /** 只读收藏集合（稳定顺序）。 */
    public static Set<String> all(Context ctx) {
        return Collections.unmodifiableSet(raw(sp(ctx)));
    }

    private static Set<String> raw(SharedPreferences s) {
        Set<String> v = s.getStringSet(KEY_FAV, null);
        return v == null ? new LinkedHashSet<String>() : v;
    }

    // ===================== 上次频道 =====================

    /** 存 pid 而不是下标：外部直播源刷新后下标会变，pid 稳定。 */
    public static void saveLastChannel(Context ctx, int index, List<Channel> channels) {
        String pid = (index >= 0 && index < channels.size()) ? channels.get(index).pid : null;
        if (pid == null) return;
        sp(ctx).edit().putString(KEY_LAST, pid).apply();
    }

    public static String lastPid(Context ctx) {
        return sp(ctx).getString(KEY_LAST, "");
    }
}
