package com.ysp.tv;

import android.content.Context;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * 换台时盖住整块屏幕的黑色遮罩：显示频道号和频道名，
 * 画面一出来立刻撤掉（由 MainActivity 收到「正在播放」回调后调用 hide()）。
 */
public final class SwitchOverlay extends FrameLayout {

    private final TextView tvNo;
    private final TextView tvName;
    private final TextView tvProgram;
    private final TextView tvStatus;
    private final ProgressBar bar;
    private boolean showing;

    public SwitchOverlay(Context ctx) {
        super(ctx);
        float k = ctx.getResources().getDisplayMetrics().heightPixels / 1080f;

        setBackgroundColor(Color.BLACK);
        setVisibility(GONE);
        setClickable(false);
        setFocusable(false);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        addView(box, lp);

        // 频道号
        tvNo = new TextView(ctx);
        tvNo.setTextColor(0xFFFFFFFF);
        tvNo.setGravity(Gravity.CENTER);
        tvNo.setTextSize(TypedValue.COMPLEX_UNIT_PX, 150 * k);
        tvNo.setTypeface(tvNo.getTypeface(), android.graphics.Typeface.BOLD);
        box.addView(tvNo);

        // 频道名
        tvName = new TextView(ctx);
        tvName.setTextColor(0xFFFFFFFF);
        tvName.setGravity(Gravity.CENTER);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_PX, 58 * k);
        box.addView(tvName);

        // 正在播
        tvProgram = new TextView(ctx);
        tvProgram.setTextColor(0xFF9AA5B5);
        tvProgram.setGravity(Gravity.CENTER);
        tvProgram.setTextSize(TypedValue.COMPLEX_UNIT_PX, 32 * k);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
        plp.topMargin = (int) (14 * k);
        box.addView(tvProgram, plp);

        // 进度条
        bar = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        int w = (int) (360 * k);
        int h = (int) (8 * k);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(w, h);
        blp.topMargin = (int) (44 * k);
        box.addView(bar, blp);

        // 状态文字
        tvStatus = new TextView(ctx);
        tvStatus.setTextColor(0xFF7E8899);
        tvStatus.setGravity(Gravity.CENTER);
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.topMargin = (int) (18 * k);
        box.addView(tvStatus, slp);

        // 提示（失败后显示重试方式：电视按 OK / 手机点屏幕）
        TextView hint = new TextView(ctx);
        boolean hasTouch = false;
        try {
            hasTouch = ctx.getPackageManager()
                    .hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN);
        } catch (Throwable ignored) {
        }
        hint.setText(hasTouch
                ? "点屏幕重试 · 双击收藏 · 上下滑动换台"
                : ctx.getString(R.string.hint_ok));
        hint.setTextColor(0xFF5A6472);
        hint.setGravity(Gravity.CENTER);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
        LayoutParams hlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = (int) (54 * k);
        addView(hint, hlp);
    }

    public boolean isShowing() {
        return showing;
    }

    /** 换台：立即用黑幕盖住整屏。 */
    public void show(Channel ch, String program) {
        tvNo.setText(String.valueOf(ch.no));
        tvName.setText(ch.name);
        tvProgram.setText(program == null || program.isEmpty() ? "" : "正在播：" + program);
        tvProgram.setVisibility(program == null || program.isEmpty() ? INVISIBLE : VISIBLE);
        tvStatus.setText("正在切换…");
        bar.setVisibility(VISIBLE);
        showing = true;
        setVisibility(VISIBLE);
        setAlpha(0f);
        animate().alpha(1f).setDuration(140).start();
    }

    /** 主源超时、正准备切备用源。 */
    public void setStatus(String s) {
        tvStatus.setText(s);
    }

    /** 备用源也失败：停下来，等用户按 OK 重试。 */
    public void setFailed(String s) {
        tvStatus.setText(s);
        bar.setVisibility(INVISIBLE);
        showing = true;
        setVisibility(VISIBLE);
    }

    /** 画面出来了，立刻撤掉黑幕。 */
    public void hide() {
        if (!showing && getVisibility() != VISIBLE) return;
        showing = false;
        animate().alpha(0f).setDuration(180).withEndAction(new Runnable() {
            @Override public void run() {
                if (!showing) setVisibility(GONE);
            }
        }).start();
    }

    /** 换台过程中同步「正在播」信息（稍后拿到节目单时补上）。 */
    public void updateProgram(String program) {
        if (showing && program != null && !program.isEmpty()) {
            tvProgram.setText("正在播：" + program);
            tvProgram.setVisibility(VISIBLE);
        }
    }
}
