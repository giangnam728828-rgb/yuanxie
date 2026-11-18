package com.yuanxie;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 全局界面风格。
 *
 * 一件东西摆在一张纸上：纸是暖的，东西是白的，凸起来一点点。
 * 颜色只有一种绿，其它全是同一族暖灰。
 *
 * 改界面的四条规矩：
 *  1. 底色用 PAPER，内容放 CARD 上，卡片浮起 1–3dp，不要描边叠描边。
 *  2. 大标题 22–24sp 粗体，正文字号不小于 13sp，颜色只用 INK / INK_2 / INK_3 三级。
 *  3. 绿色只给「主按钮、开关打开、状态圆点、链接文字」，别的地方一律不用。
 *  4. 间距只用 4 的倍数；一屏只有一个主按钮，它永远在拇指够得到的地方。
 */
public final class Ui {

    // ---------- 颜色 ----------

    /** 页面底：暖白，像一张纸 */
    public static final int PAPER = 0xFFF3F1ED;
    /** 卡片底 */
    public static final int CARD = 0xFFFFFFFF;
    /** 次级面：输入框、图标底、内嵌块 */
    public static final int CARD_ALT = 0xFFF7F5F1;
    /** 一条极细的线 */
    public static final int HAIR = 0xFFEAE7E0;
    /** 重一点的线：虚线、分隔 */
    public static final int HAIR_2 = 0xFFDCD7CD;

    /** 主要文字 */
    public static final int INK = 0xFF17181A;
    /** 次要文字 */
    public static final int INK_2 = 0xFF6D7076;
    /** 辅助文字 */
    public static final int INK_3 = 0xFFA5A7AC;

    /** 品牌绿：填充 */
    public static final int GREEN = 0xFF06C755;
    /** 深绿：白底上的绿字 */
    public static final int GREEN_DEEP = 0xFF02853B;
    /** 绿调浅底 */
    public static final int GREEN_SOFT = 0xFFE9F8EF;

    public static final int AMBER = 0xFFC07812;
    public static final int AMBER_SOFT = 0xFFFBF1E2;
    public static final int RED = 0xFFD3453C;
    public static final int RED_SOFT = 0xFFFCEDEC;

    // ---------- 兼容旧名字 ----------
    public static final int WHITE = CARD;
    public static final int GROUND = CARD_ALT;
    public static final int TEXT = INK;
    public static final int TEXT_2 = INK_2;
    public static final int TEXT_3 = INK_3;
    public static final int ACCENT = GREEN;
    public static final int ACCENT_TEXT = GREEN_DEEP;
    public static final int ACCENT_INK = GREEN_DEEP;
    public static final int DANGER = RED;
    public static final int BG = PAPER;
    public static final int SURFACE = CARD;
    public static final int BORDER = HAIR;
    public static final int DIVIDER = HAIR;
    public static final int PRESSED = CARD_ALT;
    public static final int PRIMARY = GREEN;
    public static final int PRIMARY_DEEP = GREEN;
    public static final int GREEN_LEGACY = GREEN;

    // ---------- 圆角 ----------
    public static final float R_CARD = 18f;
    public static final float R_BTN = 14f;
    public static final float R_FIELD = 14f;

    private Ui() {}

    // ---------- 基础 ----------

    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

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

    /** 一点点竖着的明暗：让白色卡片不像一张死白纸 */
    public static GradientDrawable sheet(Context c, float radiusDp, boolean raised) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                raised ? new int[]{0xFFFFFFFF, 0xFFFCFBF9} : new int[]{CARD_ALT, CARD_ALT});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    public static Drawable pressable(Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    /** 卡片按下：整块轻微加深 */
    public static Drawable cardPressable(Context c, float radiusDp, boolean raised) {
        StateListDrawable st = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFF4F2EE, 0xFFEFEDE8});
        pressed.setCornerRadius(dp(c, radiusDp));
        st.addState(new int[]{android.R.attr.state_pressed}, pressed);
        st.addState(new int[]{}, sheet(c, radiusDp, raised));
        return new RippleDrawable(ColorStateList.valueOf(0x0F000000), st, null);
    }

    /** 兼容旧名字 */
    public static Drawable rowPressable(Context c) {
        return cardPressable(c, R_CARD, true);
    }

    /** 兼容旧名字 */
    public static Drawable cardPressable(Context c, int fill, float radiusDp, int rippleColor) {
        return cardPressable(c, radiusDp, true);
    }

    public static int withAlpha(int color, float alpha) {
        int a = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255);
        return (a << 24) | (color & 0x00FFFFFF);
    }

    public static int mix(int base, int over, float p) {
        p = Math.max(0f, Math.min(1f, p));
        int br = (base >> 16) & 0xFF, bg = (base >> 8) & 0xFF, bb = base & 0xFF;
        int or = (over >> 16) & 0xFF, og = (over >> 8) & 0xFF, ob = over & 0xFF;
        return 0xFF000000
                | (Math.round(br + (or - br) * p) << 16)
                | (Math.round(bg + (og - bg) * p) << 8)
                | Math.round(bb + (ob - bb) * p);
    }

    // ---------- 文字 ----------

    private static Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    private static Typeface bold() {
        return Typeface.create("sans-serif", Typeface.BOLD);
    }

    public static TextView label(Context c, CharSequence s, float sp, int color) {
        return label(c, s, sp, color, false);
    }

    public static TextView label(Context c, CharSequence s, float sp, int color, boolean strong) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(strong ? bold() : Typeface.DEFAULT);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 页面大标题：24sp，粗，行距放宽 */
    public static TextView display(Context c, CharSequence s, float sp) {
        TextView t = label(c, s, sp, INK, true);
        t.setLineSpacing(dp(c, 8), 1f);
        return t;
    }

    /** 卡片标题：17–20sp */
    public static TextView heading(Context c, CharSequence s, float sp) {
        TextView t = label(c, s, sp, INK);
        t.setTypeface(medium());
        return t;
    }

    /** 兼容旧名字 */
    public static TextView title(Context c, CharSequence s, float sp) {
        TextView t = label(c, s, sp, INK);
        t.setTypeface(medium());
        t.setLineSpacing(dp(c, 6), 1f);
        return t;
    }

    /** 分组标签 */
    public static TextView sectionLabel(Context c, String s) {
        TextView t = label(c, s, 12.5f, INK_3);
        t.setPadding(dp(c, 4), dp(c, 24), dp(c, 4), dp(c, 10));
        return t;
    }

    /** 正文 / 说明 */
    public static TextView body(Context c, CharSequence s, float sp) {
        TextView t = label(c, s, sp, INK_2);
        t.setLineSpacing(dp(c, 6), 1f);
        return t;
    }

    public static void tabular(TextView t) {
        try { t.setFontFeatureSettings("tnum"); } catch (Throwable ignored) {}
    }

    // ---------- 面 ----------

    /** 浮起的白卡 */
    public static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(sheet(c, R_CARD, true));
        l.setElevation(dp(c, 1.5f));
        l.setClipToOutline(true);
        return l;
    }

    /** 兼容旧名字 */
    public static LinearLayout block(Context c) { return card(c); }

    public static View divider(Context c, float insetDp) {
        View v = new View(c);
        v.setBackgroundColor(HAIR);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 1)));
        p.leftMargin = dp(c, insetDp);
        v.setLayoutParams(p);
        return v;
    }

    /** 虚线：像票根上的那道撕线 */
    public static View dashed(Context c) {
        View v = new View(c) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                p.setColor(HAIR_2);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1f, Ui.dp(getContext(), 1)));
                p.setPathEffect(new DashPathEffect(
                        new float[]{Ui.dp(getContext(), 5), Ui.dp(getContext(), 5)}, 0));
                float y = getHeight() / 2f;
                canvas.drawLine(0, y, getWidth(), y, p);
            }
        };
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 14)));
        return v;
    }

    /** 顶栏：透明底，浮在纸面上 */
    public static LinearLayout appBar(Context c, String title, View right) {
        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(c, 20), 0, dp(c, 16), 0);
        bar.setMinimumHeight(dp(c, 60));
        TextView t = label(c, title, 17, INK);
        t.setTypeface(bold());
        bar.addView(t, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null) bar.addView(right);
        return bar;
    }

    /** 带返回键的顶栏 */
    public static LinearLayout appBarBack(Context c, String title, View back, View right) {
        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(c, back == null ? 20 : 8), 0, dp(c, 12), 0);
        bar.setMinimumHeight(dp(c, 56));
        if (back != null) {
            bar.addView(back, new LinearLayout.LayoutParams(dp(c, 44), dp(c, 44)));
        }
        TextView t = label(c, title, 17, INK);
        t.setTypeface(bold());
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.leftMargin = back == null ? 0 : dp(c, 4);
        bar.addView(t, tp);
        if (right != null) bar.addView(right);
        return bar;
    }

    /** 兼容旧名字 */
    public static LinearLayout header(Context c, View back, String title, View right) {
        if (back == null) return appBar(c, title, right);
        return appBarBack(c, title, back, right);
    }

    /** 返回键 */
    public static View backButton(Context c, Runnable onClick) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER);
        box.setBackground(pressable(round(c, 0x00000000, 22), 0x14000000));
        ImageView iv = new ImageView(c);
        iv.setImageResource(R.drawable.ic_back);
        iv.setColorFilter(INK);
        box.addView(iv, new LinearLayout.LayoutParams(dp(c, 22), dp(c, 22)));
        box.setClickable(true);
        box.setFocusable(true);
        box.setOnClickListener(v -> { if (onClick != null) onClick.run(); });
        return box;
    }

    /** 圆角方块图标底 */
    public static LinearLayout iconTile(Context c, int iconRes, int tint, int fill, float sizeDp) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER);
        GradientDrawable g = round(c, fill, sizeDp * 0.30f);
        box.setBackground(g);
        ImageView iv = new ImageView(c);
        iv.setImageResource(iconRes);
        iv.setColorFilter(tint);
        int s = dp(c, sizeDp * 0.52f);
        box.addView(iv, new LinearLayout.LayoutParams(s, s));
        box.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return box;
    }

    /** 兼容旧名字 */
    public static LinearLayout avatar(Context c, int iconRes, int tint, int fill, float sizeDp) {
        return iconTile(c, iconRes, tint, fill, sizeDp);
    }

    public static LinearLayout iconBadge(Context c, int iconRes, int tint, int fill, float sizeDp) {
        return iconTile(c, iconRes, tint, fill, sizeDp);
    }

    public static LinearLayout iconCircle(Context c, int iconRes, int tint, int fill, float sizeDp) {
        return iconTile(c, iconRes, tint, fill, sizeDp);
    }

    // ---------- 列表 ----------

    private static LinearLayout rowShell(Context c, int iconRes, int tint, int fill) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(pressable(round(c, 0x00000000, 0), 0x11000000));
        row.setMinimumHeight(dp(c, 68));
        row.setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 12));
        if (iconRes != 0) row.addView(iconTile(c, iconRes, tint, fill, 40));
        return row;
    }

    private static LinearLayout rowText(Context c, String title, String sub, float leftDp) {
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(c, leftDp);
        col.setLayoutParams(lp);

        TextView t = label(c, title, 15.5f, INK);
        t.setTypeface(medium());
        t.setSingleLine(true);
        col.addView(t);

        if (sub != null && !sub.isEmpty()) {
            TextView s = label(c, sub, 12.5f, INK_2);
            s.setLineSpacing(dp(c, 3), 1f);
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            sp.topMargin = dp(c, 3);
            col.addView(s, sp);
        }
        return col;
    }

    /** 可点的一行 */
    public static LinearLayout actionRow(Context c, int iconRes, String title, String sub,
                                         int tint, Runnable onClick) {
        LinearLayout row = rowShell(c, iconRes, tint, CARD_ALT);
        row.addView(rowText(c, title, sub, iconRes == 0 ? 0 : 12));
        ImageView arrow = new ImageView(c);
        arrow.setImageResource(R.drawable.ic_chevron);
        arrow.setColorFilter(INK_3);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(c, 18), dp(c, 18));
        alp.leftMargin = dp(c, 8);
        row.addView(arrow, alp);
        row.setClickable(true);
        row.setFocusable(true);
        if (onClick != null) row.setOnClickListener(v -> onClick.run());
        return row;
    }

    public static LinearLayout actionCard(Context c, int iconRes, String title, String sub,
                                          int tint, Runnable onClick) {
        return actionRow(c, iconRes, title, sub, tint, onClick);
    }

    /** 开关行（用自绘的 Toggle，颜色才跟得上） */
    public static LinearLayout switchRow(Context c, int iconRes, String title, String sub,
                                         boolean checked, OnToggle listener) {
        LinearLayout row = rowShell(c, iconRes, INK_2, CARD_ALT);
        LinearLayout col = rowText(c, title, sub, iconRes == 0 ? 0 : 12);
        row.addView(col);

        Toggle sw = new Toggle(c);
        sw.setChecked(checked);
        sw.setOnToggle(listener);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.leftMargin = dp(c, 8);
        row.addView(sw, sp);

        sw.setTag(col.getChildCount() > 1 ? col.getChildAt(1) : null);
        row.setTag(sw);
        return row;
    }

    public static Toggle switchIn(View row) {
        if (row == null) return null;
        Object o = row.getTag();
        return o instanceof Toggle ? (Toggle) o : null;
    }

    public static TextView subIn(Toggle sw) {
        if (sw == null) return null;
        Object o = sw.getTag();
        return o instanceof TextView ? (TextView) o : null;
    }

    /** 开关变化的回调 */
    public interface OnToggle {
        void onToggle(Toggle t, boolean checked);
    }

    // ---------- 按钮 ----------

    private static TextView buttonBase(Context c, String text, float sp) {
        TextView t = label(c, text, sp, INK);
        t.setTypeface(medium());
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(c, 52));
        t.setPadding(dp(c, 20), dp(c, 15), dp(c, 20), dp(c, 15));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** 主按钮：实心绿，白字，一点点下投影 */
    public static TextView primaryButton(Context c, String text) {
        TextView t = buttonBase(c, text, 16);
        t.setTextColor(0xFFFFFFFF);
        t.setBackground(pressable(round(c, GREEN, R_BTN), 0x33FFFFFF));
        t.setElevation(dp(c, 2));
        return t;
    }

    public static TextView secondaryButton(Context c, String text) {
        TextView t = buttonBase(c, text, 16);
        t.setBackground(pressable(round(c, CARD, R_BTN, HAIR_2, 1), 0x14000000));
        return t;
    }

    public static TextView dangerButton(Context c, String text) {
        TextView t = buttonBase(c, text, 16);
        t.setTextColor(0xFFFFFFFF);
        t.setBackground(pressable(round(c, RED, R_BTN), 0x33FFFFFF));
        t.setElevation(dp(c, 2));
        return t;
    }

    public static TextView outlineButton(Context c, String text, int color) {
        return secondaryButton(c, text);
    }

    public static TextView solidButton(Context c, String text, int top, int bottom,
                                       int color, float radiusDp) {
        return primaryButton(c, text);
    }

    /** 绿字按钮 */
    public static TextView textButton(Context c, String text, int color) {
        TextView t = label(c, text, 14, color);
        t.setTypeface(medium());
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(c, 44));
        t.setMinWidth(dp(c, 44));
        t.setPadding(dp(c, 10), dp(c, 10), dp(c, 10), dp(c, 10));
        t.setBackground(pressable(round(c, 0x00000000, 10), 0x14000000));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** 绿色圆箭头：卡片上「点这里进去」的那一颗 */
    public static LinearLayout goDot(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER);
        box.setBackground(round(c, GREEN, 999));
        box.setElevation(dp(c, 2));
        ImageView iv = new ImageView(c);
        iv.setImageResource(R.drawable.ic_chevron);
        iv.setColorFilter(0xFFFFFFFF);
        box.addView(iv, new LinearLayout.LayoutParams(dp(c, 18), dp(c, 18)));
        box.setLayoutParams(new LinearLayout.LayoutParams(dp(c, 40), dp(c, 40)));
        return box;
    }

    /** 状态圆点 */
    public static View dot(Context c, int color) {
        View v = new View(c);
        v.setBackground(round(c, color, 999));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, 7), dp(c, 7)));
        return v;
    }

    /** 小胶囊：白底 + 圆点 + 文字 */
    public static LinearLayout statusChip(Context c, int color, String text) {
        LinearLayout chip = new LinearLayout(c);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setBackground(round(c, CARD, 999));
        chip.setPadding(dp(c, 10), dp(c, 6), dp(c, 12), dp(c, 6));
        chip.setElevation(dp(c, 1));
        chip.addView(dot(c, color));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(c, 6);
        chip.addView(label(c, text, 12, INK_2), lp);
        return chip;
    }

    public static TextView badge(Context c, String text) {
        TextView t = label(c, text, 11, 0xFFFFFFFF);
        t.setTypeface(medium());
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 6), dp(c, 2), dp(c, 6), dp(c, 2));
        t.setBackground(round(c, GREEN, 999));
        return t;
    }

    public static TextView pill(Context c, String text, int color) {
        TextView t = label(c, text, 12, color, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 8), dp(c, 4), dp(c, 8), dp(c, 4));
        t.setBackground(round(c, CARD_ALT, 8));
        return t;
    }

    // ---------- 输入 ----------

    public static Drawable fieldBackground(Context c) {
        StateListDrawable st = new StateListDrawable();
        st.addState(new int[]{android.R.attr.state_focused},
                round(c, CARD, R_FIELD, GREEN, 1.5f));
        st.addState(new int[]{}, round(c, CARD, R_FIELD, HAIR_2, 1));
        return st;
    }

    public static Drawable inputBackground(Context c) { return fieldBackground(c); }

    // ---------- 布局 ----------

    public static View gap(Context c, float dp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(c, dp)));
        return v;
    }

    public static View spacer(Context c) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
        return v;
    }

    public static LinearLayout.LayoutParams wide(Context c, float topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topMarginDp);
        return p;
    }

    public static LinearLayout.LayoutParams inset(Context c, float leftDp, float rightDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.leftMargin = dp(c, leftDp);
        p.rightMargin = dp(c, rightDp);
        return p;
    }

    /**
     * 开关：自绘。
     * 系统的 Switch 在不同厂商皮肤下颜色会被改得七零八落，
     * 所以这里自己画一个：灰轨 / 绿轨 + 白色圆钮，切换时平滑滑过去。
     */
    public static class Toggle extends View {
        private static final float W = 46f, H = 28f, PAD = 3f;
        private boolean checked;
        private float pos;          // 0 = 关，1 = 开
        private ValueAnimator anim;
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private OnToggle listener;

        public Toggle(Context c) {
            super(c);
            setClickable(true);
            setFocusable(true);
            knob.setColor(0xFFFFFFFF);
            knob.setShadowLayer(dp(c, 1.5f), 0, dp(c, 1), 0x33000000);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            setContentDescription("开关");
        }

        public boolean isChecked() { return checked; }

        public void setChecked(boolean v) { setChecked(v, false); }

        public void setChecked(boolean v, boolean animate) {
            if (checked == v) { pos = v ? 1f : 0f; invalidate(); return; }
            checked = v;
            if (animate) animateTo(v ? 1f : 0f);
            else { pos = v ? 1f : 0f; invalidate(); }
        }

        public void setOnToggle(OnToggle l) { listener = l; }

        private void animateTo(float target) {
            if (anim != null) anim.cancel();
            anim = ValueAnimator.ofFloat(pos, target);
            anim.setDuration(160);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                pos = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(dp(getContext(), W), dp(getContext(), H));
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            int off = 0xFFDBD7CF, on = GREEN;
            track.setColor(blend(off, on, pos));
            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, r, r, track);
            float pad = dp(getContext(), PAD);
            float d = h - pad * 2;
            float cx = pad + d / 2 + pos * (w - pad * 2 - d);
            canvas.drawCircle(cx, h / 2f, d / 2f, knob);
        }

        private int blend(int a, int b, float t) {
            int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
            int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
            return 0xFF000000
                    | (Math.round(ar + (br - ar) * t) << 16)
                    | (Math.round(ag + (bg - ag) * t) << 8)
                    | Math.round(ab + (bb - ab) * t);
        }

        @Override public boolean performClick() {
            boolean v = !checked;
            setChecked(v, true);
            if (listener != null) listener.onToggle(this, v);
            return true;
        }
    }

    /**
     * 首页的图：两块屏幕，中间一条虚线连着，前面那块上有一个正在点的圈。
     * 这是这个产品本身要做的事，不是装饰。
     */
    public static class HandoffArt extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Path pip = new Path();

        public HandoffArt(Context c) {
            super(c);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeCap(Paint.Cap.ROUND);
            ink.setStyle(Paint.Style.FILL);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            // 高度跟宽度走，比例固定，换什么手机都不会被压扁
            setMeasuredDimension(w, Math.round(w * 0.50f));
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float u = h / 160f;                       // 以 160 高为一格
            float cy = h * 0.5f;

            // 后面那块：对方的手机，淡一点、小一点
            float bw = 62 * u, bh = 118 * u;
            float bx = w * 0.25f - bw / 2f, by = cy - bh / 2f;
            float br = 12 * u;
            fill.setColor(0xFFFFFFFF);
            fill.setShadowLayer(6 * u, 0, 3 * u, 0x12000000);
            r.set(bx, by, bx + bw, by + bh);
            canvas.drawRoundRect(r, br, br, fill);
            fill.setShadowLayer(0, 0, 0, 0);
            line.setColor(0xFFE4E0D8);
            line.setStrokeWidth(1.3f * u);
            line.setPathEffect(null);
            canvas.drawRoundRect(r, br, br, line);
            // 屏上的两行字
            fill.setColor(0xFFEDEAE3);
            r.set(bx + 10 * u, by + 16 * u, bx + bw - 10 * u, by + 21 * u);
            canvas.drawRoundRect(r, 2.5f * u, 2.5f * u, fill);
            r.set(bx + 10 * u, by + 26 * u, bx + bw - 20 * u, by + 31 * u);
            canvas.drawRoundRect(r, 2.5f * u, 2.5f * u, fill);

            // 两块之间的虚线
            float ax = bx + bw + 7 * u;
            float dx = w * 0.63f - 55 * u;
            line.setColor(0xFFCFC9BE);
            line.setStrokeWidth(1.8f * u);
            line.setPathEffect(new DashPathEffect(new float[]{4.5f * u, 5.5f * u}, 0));
            canvas.drawLine(ax, cy, dx, cy, line);
            line.setPathEffect(null);

            // 前面那块：我的手机，白一些、立起来
            float fw = 76 * u, fh = 138 * u;
            float fx = w * 0.63f - fw / 2f, fy = cy - fh / 2f;
            float fr = 15 * u;
            fill.setColor(0xFFFFFFFF);
            fill.setShadowLayer(9 * u, 0, 4 * u, 0x1C000000);
            r.set(fx, fy, fx + fw, fy + fh);
            canvas.drawRoundRect(r, fr, fr, fill);
            fill.setShadowLayer(0, 0, 0, 0);
            line.setColor(0xFFE2DDD3);
            line.setStrokeWidth(1.3f * u);
            canvas.drawRoundRect(r, fr, fr, line);

            // 屏幕：浅浅的绿，表示正在被对方看着
            fill.setColor(0xFFEAF7EF);
            r.set(fx + 8 * u, fy + 14 * u, fx + fw - 8 * u, fy + fh - 18 * u);
            canvas.drawRoundRect(r, 9 * u, 9 * u, fill);

            // 正在点的那一下
            float px = fx + fw * 0.5f, py = fy + fh * 0.45f;
            fill.setColor(0x2606C755);
            canvas.drawCircle(px, py, 17 * u, fill);
            ink.setColor(GREEN);
            canvas.drawCircle(px, py, 6 * u, ink);
            line.setColor(0x5506C755);
            line.setStrokeWidth(1.5f * u);
            canvas.drawCircle(px, py, 22 * u, line);

            // 前机底部那颗横条
            fill.setColor(0xFFE1DCD3);
            r.set(px - 11 * u, fy + fh - 10 * u, px + 11 * u, fy + fh - 7 * u);
            canvas.drawRoundRect(r, 1.5f * u, 1.5f * u, fill);
        }
    }
}
