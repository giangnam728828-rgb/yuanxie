package com.yuanxie;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 全局界面风格：颜色、圆角、卡片、按钮、开关行都从这里出。
 *
 * 为什么要单独一个类：
 * 以前每个界面各写各的颜色和间距，改一处要翻好几个文件，而且看着不成套。
 * 现在所有视觉都走这里，改一个常量全局生效，风格自然统一。
 */
public final class Ui {

    // ---------- 配色 ----------
    /** 页面底色（深空蓝） */
    public static final int BG = 0xFF0A1019;
    /** 底色到顶部的稍亮渐变 */
    public static final int BG_TOP = 0xFF121E31;
    /** 卡片底 */
    public static final int SURFACE = 0xFF16223A;
    /** 卡片描边 */
    public static final int BORDER = 0xFF25334B;
    /** 主色（蓝） */
    public static final int PRIMARY = 0xFF3B82F6;
    public static final int PRIMARY_DEEP = 0xFF2563EB;
    /** 成功/开启（绿） */
    public static final int GREEN = 0xFF22C55E;
    /** 警告（琥珀） */
    public static final int AMBER = 0xFFF59E0B;
    /** 危险/断开（红） */
    public static final int RED = 0xFFEF4444;

    /** 主要文字 */
    public static final int TEXT = 0xFFF2F6FC;
    /** 次要文字 */
    public static final int TEXT_2 = 0xFF9AABC2;
    /** 辅助说明文字 */
    public static final int TEXT_3 = 0xFF64748B;

    private Ui() {}

    // ---------- 基础 ----------

    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** 圆角矩形填充（可带描边）。 */
    public static GradientDrawable round(Context c, int fill, float radiusDp) {
        return round(c, fill, radiusDp, 0, 0);
    }

    public static GradientDrawable round(Context c, int fill, float radiusDp,
                                         int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        return g;
    }

    /** 竖直渐变填充（顶部→底部）。 */
    public static GradientDrawable vGradient(Context c, int top, int bottom, float radiusDp) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    /** 给任意底图加一层点击水波纹。 */
    public static Drawable pressable(Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    /** 按下变暗 + 水波纹，用于卡片这种大块可点区域。 */
    public static Drawable cardPressable(Context c, int fill, float radiusDp, int rippleColor) {
        StateListDrawable st = new StateListDrawable();
        GradientDrawable pressed = round(c, mix(fill, 0xFFFFFFFF, 0.06f), radiusDp, BORDER, 1);
        st.addState(new int[]{android.R.attr.state_pressed}, pressed);
        st.addState(new int[]{}, round(c, fill, radiusDp, BORDER, 1));
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), st, null);
    }

    /** 颜色混合：把 over 按比例 p 叠到 base 上。 */
    public static int mix(int base, int over, float p) {
        p = Math.max(0f, Math.min(1f, p));
        int br = (base >> 16) & 0xFF, bg = (base >> 8) & 0xFF, bb = base & 0xFF;
        int or = (over >> 16) & 0xFF, og = (over >> 8) & 0xFF, ob = over & 0xFF;
        int r = Math.round(br + (or - br) * p);
        int g = Math.round(bg + (og - bg) * p);
        int b = Math.round(bb + (ob - bb) * p);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    // ---------- 文字 ----------

    public static TextView label(Context c, CharSequence s, float sp, int color) {
        return label(c, s, sp, color, false);
    }

    public static TextView label(Context c, CharSequence s, float sp, int color, boolean medium) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---------- 组件 ----------

    /** 标准卡片：竖排、圆角、1dp 描边、内边距 16dp。 */
    public static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(c, SURFACE, 18, BORDER, 1));
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        return l;
    }

    /** 图标底座：圆角小方块 + 半透明主色，中间放一个着色图标。 */
    public static LinearLayout iconBadge(Context c, int iconRes, int tint, int fillColor, float sizeDp) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER);
        box.setBackground(round(c, fillColor, sizeDp * 0.32f));
        ImageView iv = new ImageView(c);
        iv.setImageResource(iconRes);
        iv.setColorFilter(tint);
        int s = dp(c, sizeDp * 0.5f);
        box.addView(iv, new LinearLayout.LayoutParams(s, s));
        int total = dp(c, sizeDp);
        box.setLayoutParams(new LinearLayout.LayoutParams(total, total));
        return box;
    }

    /** 主按钮：实心渐变 + 白字。 */
    public static TextView primaryButton(Context c, String text) {
        return solidButton(c, text, PRIMARY, PRIMARY_DEEP, TEXT, 15);
    }

    /** 危险按钮：只有描边，不抢视觉，但要一眼认出。 */
    public static TextView dangerButton(Context c, String text) {
        TextView t = outlineButton(c, text, RED);
        return t;
    }

    /** 描边按钮（透明底）。 */
    public static TextView outlineButton(Context c, String text, int color) {
        TextView t = label(c, text, 15, color, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 20), dp(c, 14), dp(c, 20), dp(c, 14));
        t.setBackground(pressable(round(c, mix(color, 0xFF000000, 0.88f), 14, color, 1),
                withAlpha(color, 0.18f)));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** 实心按钮。 */
    public static TextView solidButton(Context c, String text, int top, int bottom,
                                       int textColor, float radiusDp) {
        TextView t = label(c, text, 16, textColor, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 20), dp(c, 15), dp(c, 20), dp(c, 15));
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{top, bottom});
        g.setCornerRadius(dp(c, radiusDp));
        t.setBackground(pressable(g, 0x40FFFFFF));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** 小胶囊标签（状态显示用）。 */
    public static TextView pill(Context c, String text, int color) {
        TextView t = label(c, text, 12, color, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 10), dp(c, 5), dp(c, 10), dp(c, 5));
        t.setBackground(round(c, withAlpha(color, 0.15f), 999));
        return t;
    }

    /** 带透明度。 */
    public static int withAlpha(int color, float alpha) {
        int a = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255);
        return (a << 24) | (color & 0x00FFFFFF);
    }

    /** 竖排留白。 */
    public static View gap(Context c, float dp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(c, dp)));
        return v;
    }

    public static LinearLayout.LayoutParams wide(Context c, float topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topMarginDp);
        return p;
    }

    /**
     * 可点的大卡片：左边图标、中间标题+说明、右边箭头。
     * 首页两个入口就用这个，比原来的两个灰按钮清楚得多。
     */
    public static LinearLayout actionCard(Context c, int iconRes, String title, String sub,
                                          int tint, Runnable onClick) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(cardPressable(c, SURFACE, 18, withAlpha(tint, 0.12f)));
        int p = dp(c, 16);
        row.setPadding(p, p, dp(c, 12), p);
        row.setElevation(dp(c, 2));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> { if (onClick != null) onClick.run(); });

        row.addView(iconBadge(c, iconRes, tint, withAlpha(tint, 0.16f), 48));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colLp.leftMargin = dp(c, 14);
        row.addView(col, colLp);

        col.addView(label(c, title, 17, TEXT, true));
        TextView s = label(c, sub, 12.5f, TEXT_2);
        s.setLineSpacing(dp(c, 3), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(c, 4);
        col.addView(s, slp);

        ImageView arrow = new ImageView(c);
        arrow.setImageResource(R.drawable.ic_chevron);
        arrow.setColorFilter(TEXT_3);
        int as = dp(c, 20);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(as, as);
        alp.leftMargin = dp(c, 6);
        row.addView(arrow, alp);

        return row;
    }

    /**
     * 开关行：图标 + 标题 + 说明 + 右侧开关。
     * 返回的 LinearLayout 可以直接 addView 到卡片里。
     */
    public static LinearLayout switchRow(Context c, int iconRes, String title, String sub,
                                         boolean checked, android.widget.CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pv = dp(c, 12);
        row.setPadding(0, pv, 0, pv);

        row.addView(iconBadge(c, iconRes, checked ? PRIMARY : TEXT_3,
                withAlpha(checked ? PRIMARY : TEXT_3, 0.14f), 40));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colLp.leftMargin = dp(c, 12);
        row.addView(col, colLp);
        col.addView(label(c, title, 15, TEXT, true));
        TextView s = label(c, sub, 11.5f, TEXT_2);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(c, 2);
        col.addView(s, slp);

        android.widget.Switch sw = new android.widget.Switch(c);
        sw.setChecked(checked);
        sw.setShowText(false);
        sw.setThumbTintList(new ColorStateList(
                new int[][]{
                        new int[]{android.R.attr.state_checked},
                        new int[]{}},
                new int[]{PRIMARY, 0xFFCBD5E1}));
        sw.setTrackTintList(new ColorStateList(
                new int[][]{
                        new int[]{android.R.attr.state_checked},
                        new int[]{}},
                new int[]{withAlpha(PRIMARY, 0.55f), 0xFF334155}));
        if (l != null) sw.setOnCheckedChangeListener(l);
        row.addView(sw, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 把开关和副标题挂到 tag 上，外面不用自己再存一遍引用
        sw.setTag(s);
        row.setTag(sw);
        return row;
    }

    /** 取回 switchRow 里的开关本体。 */
    public static android.widget.Switch switchIn(View row) {
        if (row == null) return null;
        Object o = row.getTag();
        return o instanceof android.widget.Switch ? (android.widget.Switch) o : null;
    }

    /** 取回 switchRow 里的副标题文字。 */
    public static TextView subIn(android.widget.Switch sw) {
        if (sw == null) return null;
        Object o = sw.getTag();
        return o instanceof TextView ? (TextView) o : null;
    }
}
