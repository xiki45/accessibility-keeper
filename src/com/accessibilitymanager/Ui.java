package com.accessibilitymanager;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 视图工具：把「圆角 / 涟漪 / 卡片 / 文字层级」这些重复代码收敛成一处，
 * 所有颜色都从当前 {@link MonetEngine.Scheme} 取，因此明暗两套自动成立。
 */
final class Ui {

    /** 圆角档位：卡片 20、内嵌块 16、药丸按钮 999 */
    static final float R_CARD = 20f;
    static final float R_INNER = 14f;
    static final float R_PILL = 999f;

    final Context ctx;
    final MonetEngine.Scheme s;
    private final float density;
    private final float scaledDensity;

    Ui(Context ctx, MonetEngine.Scheme scheme) {
        this.ctx = ctx;
        this.s = scheme;
        this.density = ctx.getResources().getDisplayMetrics().density;
        this.scaledDensity = ctx.getResources().getDisplayMetrics().scaledDensity;
    }

    // ------------------------------------------------------------- 尺寸

    int dp(float value) {
        return Math.round(value * density);
    }

    float sp(float value) {
        return value * scaledDensity;
    }

    // ------------------------------------------------------------- 形状

    GradientDrawable round(int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    GradientDrawable stroke(int fill, int strokeColor, float radiusDp, float widthDp) {
        GradientDrawable g = round(fill, radiusDp);
        g.setStroke(Math.max(1, dp(widthDp)), strokeColor);
        return g;
    }

    GradientDrawable gradient(int from, int to, float radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{from, to});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    GradientDrawable oval(int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        return g;
    }

    /** 给任意内容套一层按形状裁剪的水波纹（Material 的 state layer 手感） */
    RippleDrawable tap(Drawable content, float radiusDp) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(radiusDp));
        return new RippleDrawable(
                ColorStateList.valueOf(ColorMath.withAlpha(s.onSurface, 0.12)), content, mask);
    }

    RippleDrawable tap(int fill, float radiusDp) {
        return tap(round(fill, radiusDp), radiusDp);
    }

    /** 内容给定（渐变 / 描边），水波纹颜色也给定 */
    RippleDrawable tap(Drawable content, float radiusDp, int rippleColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    /** 水波纹颜色自定义：浅色块上的深色涟漪 / 深色块上的浅色涟漪 */
    RippleDrawable tap(int fill, float radiusDp, int rippleColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), round(fill, radiusDp), mask);
    }

    // ------------------------------------------------------------- 文字

    Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    TextView text(CharSequence value, float sizeSp, int color) {
        return text(value, sizeSp, color, false);
    }

    TextView text(CharSequence value, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(value);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        t.setTypeface(bold ? medium() : Typeface.DEFAULT);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 分节标题：小字号 + 字距 + 次级色 */
    TextView section(String value) {
        TextView t = text(value, 12.5f, s.onSurfaceVariant, true);
        t.setLetterSpacing(0.06f);
        return t;
    }

    /** 药丸标签（状态/工具条） */
    TextView chip(String value, int bg, int fg) {
        TextView t = text(value, 11.5f, fg, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(round(bg, R_PILL));
        t.setPadding(dp(10), dp(5), dp(10), dp(5));
        return t;
    }

    /** 小圆点（状态指示） */
    View dot(float sizeDp, int color) {
        View v = new View(ctx);
        v.setBackground(oval(color));
        return v;
    }

    View hairline(int color) {
        View v = new View(ctx);
        v.setBackgroundColor(color);
        return v;
    }

    // ------------------------------------------------------------- 容器

    LinearLayout column() {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    LinearLayout card(int fill) {
        LinearLayout l = column();
        l.setBackground(round(fill, R_CARD));
        return l;
    }

    static LinearLayout.LayoutParams lp(int width, int height) {
        return new LinearLayout.LayoutParams(width, height);
    }

    LinearLayout.LayoutParams match(int heightPx) {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heightPx);
    }

    LinearLayout.LayoutParams matchWrap(float topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topMarginDp);
        return p;
    }

    LinearLayout.LayoutParams wrap(float topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topMarginDp);
        return p;
    }

    LinearLayout.LayoutParams weight(float w, float topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        p.topMargin = dp(topMarginDp);
        return p;
    }

    LinearLayout.LayoutParams weightMatch(float w, int heightPx, float topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, heightPx, w);
        p.topMargin = dp(topMarginDp);
        return p;
    }

    int alpha(int color, double a) {
        return ColorMath.withAlpha(color, a);
    }

    /** 把半透明色压到底色上，得到不透明结果（用于需要实色的地方，如渐变、遮罩） */
    int on(int color, double a, int background) {
        return ColorMath.over(ColorMath.withAlpha(color, a), background);
    }
}
