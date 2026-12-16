package com.accessibilitymanager;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 圆形进度环：Hero 卡里的「x/y 个目标正常」。
 *
 * <p>纯 Canvas 绘制（无 AndroidX、无第三方库）：底环 + 从 12 点方向顺时针的进度弧 +
 * 中心两行文字。数字变化时用 ValueAnimator 过渡，避免巡检刷新时进度条突兀跳变。</p>
 */
public final class RingView extends View {

    private static final long ANIM_MS = 620;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();
    private final float strokeWidth;
    private final float textSp;

    private float target;
    private float shown;
    private String label = "";
    private String sub = "";
    private ValueAnimator animator;

    public RingView(Context ctx) {
        this(ctx, null);
    }

    public RingView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        float density = ctx.getResources().getDisplayMetrics().density;
        strokeWidth = 7.5f * density;
        textSp = ctx.getResources().getDisplayMetrics().scaledDensity;

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(strokeWidth);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(strokeWidth);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);

        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        labelPaint.setTextSize(19f * textSp);

        subPaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setTextSize(9.5f * textSp);

        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void setColors(int track, int arc, int label, int sub) {
        trackPaint.setColor(track);
        arcPaint.setColor(arc);
        labelPaint.setColor(label);
        subPaint.setColor(sub);
        invalidate();
    }

    /**
     * @param fraction 0..1；<=0 时只画底环（未运行 / 无目标）
     */
    void setData(String label, String sub, float fraction, boolean animate) {
        this.label = label == null ? "" : label;
        this.sub = sub == null ? "" : sub;
        this.target = Math.max(0f, Math.min(1f, fraction));
        setContentDescription(this.label + " " + this.sub);
        if (!animate || !isShown()) {
            cancelAnimator();
            shown = target;
            invalidate();
            return;
        }
        cancelAnimator();
        animator = ValueAnimator.ofFloat(shown, target);
        animator.setDuration(ANIM_MS);
        animator.setInterpolator(new DecelerateInterpolator(1.6f));
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                shown = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
    }

    private void cancelAnimator() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int def = Math.round(104 * getResources().getDisplayMetrics().density);
        int w = resolveSize(def, widthMeasureSpec);
        int h = resolveSize(def, heightMeasureSpec);
        int size = Math.min(w, h);
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float cx = w / 2f;
        float cy = h / 2f;
        float radius = Math.min(w, h) / 2f - strokeWidth / 2f - 1f;
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius);

        canvas.drawArc(arcRect, 0f, 360f, false, trackPaint);
        if (shown > 0.001f) {
            canvas.drawArc(arcRect, -90f, 360f * shown, false, arcPaint);
        }

        float labelY = cy + labelPaint.getTextSize() * 0.36f;
        if (sub.length() > 0) {
            labelY -= subPaint.getTextSize() * 0.66f;
        }
        canvas.drawText(label, cx, labelY, labelPaint);
        if (sub.length() > 0) {
            canvas.drawText(sub, cx, labelY + subPaint.getTextSize() * 1.45f, subPaint);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelAnimator();
        super.onDetachedFromWindow();
    }
}
