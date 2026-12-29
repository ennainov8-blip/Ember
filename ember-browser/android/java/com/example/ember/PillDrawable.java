package com.example.ember;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** Latar bilah alamat yang memanas dari kiri selama halaman dimuat. */
final class PillDrawable extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path();
    private final int field;
    private final int warm;
    private final int hot;
    private final float radius;
    private final float line;

    private float shown;
    private float target;
    private float fade;
    private ValueAnimator animator;

    PillDrawable(Context context) {
        field = context.getColor(R.color.ash_field);
        warm = context.getColor(R.color.ember_soft);
        hot = context.getColor(R.color.ember);
        radius = Ui.dp(context, 16);
        line = Ui.dp(context, 3);
    }

    /** 0..100; 100 menyelesaikan lalu memudar. */
    void setProgress(int percent) {
        float next = percent / 100f;
        if (next == target && fade > 0) return;
        if (next >= 1f && fade == 0f) return;
        if (next < target || fade < 1f) shown = 0f;
        target = next;
        fade = 1f;
        if (animator != null) animator.cancel();
        final float from = shown;
        final boolean done = target >= 1f;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(done ? 420 : 500);
        animator.setInterpolator(Ui.EASE);
        animator.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            shown = from + (target - from) * Math.min(1f, done ? t * 1.6f : t);
            if (done) fade = Math.min(1f, (1f - t) * 2.5f);
            invalidateSelf();
        });
        animator.start();
    }

    /** Hapus tanpa animasi, mis. saat pindah tab. */
    void clear() {
        if (animator != null) animator.cancel();
        shown = 0f;
        target = 0f;
        fade = 0f;
        invalidateSelf();
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        shape.reset();
        shape.addRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
                radius, radius, Path.Direction.CW);
    }

    @Override
    public void draw(Canvas canvas) {
        paint.setColor(field);
        canvas.drawPath(shape, paint);
        if (fade <= 0f || shown <= 0f) return;
        Rect bounds = getBounds();
        float right = bounds.left + bounds.width() * shown;
        canvas.save();
        canvas.clipPath(shape);
        paint.setColor(warm);
        paint.setAlpha(Math.round(255 * fade));
        canvas.drawRect(bounds.left, bounds.top, right, bounds.bottom, paint);
        paint.setColor(hot);
        paint.setAlpha(Math.round(255 * fade));
        canvas.drawRect(bounds.left, bounds.bottom - line, right, bounds.bottom, paint);
        canvas.restore();
    }

    @Override
    public void setAlpha(int alpha) {
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
