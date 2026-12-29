package com.example.ember;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

import java.util.Random;

/**
 * Sebongkah bara. Bentuknya tetap untuk tiap tab (dari seed), warnanya menyatakan keadaan:
 * panas = sedang dipakai, hangat = terjaga di latar, dingin = tidur.
 */
final class CoalDrawable extends Drawable {
    private static final int CORNERS = 7;

    private final float[] angle = new float[CORNERS];
    private final float[] reach = new float[CORNERS];
    private final float coreX;
    private final float coreY;
    private final int facetAt;
    private final int core;
    private final int edge;
    private final int glow;
    private final boolean hot;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint facet = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path body = new Path();
    private final Path light = new Path();
    private final Path shade = new Path();

    CoalDrawable(Context context, int seed, int heat) {
        Random random = new Random(seed * 7919L);
        for (int i = 0; i < CORNERS; i++) {
            angle[i] = (float) ((i + (random.nextFloat() - 0.5f) * 0.42f) * 2 * Math.PI / CORNERS);
            reach[i] = 0.88f + random.nextFloat() * 0.12f;
        }
        coreX = (random.nextFloat() - 0.5f) * 0.4f;
        coreY = (random.nextFloat() - 0.5f) * 0.4f;
        facetAt = random.nextInt(CORNERS);
        hot = heat == Tab.HOT;
        core = context.getColor(hot ? R.color.coal_hot_core
                : heat == Tab.WARM ? R.color.coal_warm_core : R.color.coal_cold_core);
        edge = context.getColor(hot ? R.color.coal_hot_edge
                : heat == Tab.WARM ? R.color.coal_warm_edge : R.color.coal_cold_edge);
        glow = context.getColor(R.color.coal_glow);
    }

    static int ink(int heat) {
        return heat == Tab.HOT ? R.color.coal_hot_ink
                : heat == Tab.WARM ? R.color.coal_warm_ink : R.color.coal_cold_ink;
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        float cx = bounds.exactCenterX();
        float cy = bounds.exactCenterY();
        float half = Math.min(bounds.width(), bounds.height()) / 2f;
        if (half <= 0) return;
        float radius = half * 0.9f;

        float[] x = new float[CORNERS];
        float[] y = new float[CORNERS];
        for (int i = 0; i < CORNERS; i++) {
            x[i] = cx + (float) Math.cos(angle[i]) * radius * reach[i];
            y[i] = cy + (float) Math.sin(angle[i]) * radius * reach[i];
        }

        body.reset();
        for (int i = 0; i < CORNERS; i++) {
            int before = (i + CORNERS - 1) % CORNERS;
            int after = (i + 1) % CORNERS;
            float inX = x[i] + (x[before] - x[i]) * 0.34f;
            float inY = y[i] + (y[before] - y[i]) * 0.34f;
            if (i == 0) body.moveTo(inX, inY);
            else body.lineTo(inX, inY);
            body.quadTo(x[i], y[i],
                    x[i] + (x[after] - x[i]) * 0.34f, y[i] + (y[after] - y[i]) * 0.34f);
        }
        body.close();

        float px = cx + coreX * radius;
        float py = cy + coreY * radius;
        facetPath(light, px, py, x, y, facetAt, 2);
        facetPath(shade, px, py, x, y, (facetAt + 3) % CORNERS, 2);

        fill.setShader(new RadialGradient(px, py, radius * 1.15f, core, edge, Shader.TileMode.CLAMP));
        halo.setShader(new RadialGradient(cx, cy, half * 1.3f, glow, glow & 0x00FFFFFF,
                Shader.TileMode.CLAMP));
    }

    private static void facetPath(Path path, float px, float py, float[] x, float[] y,
                                  int from, int count) {
        path.reset();
        path.moveTo(px, py);
        for (int i = 0; i <= count; i++) {
            int at = (from + i) % CORNERS;
            path.lineTo(x[at], y[at]);
        }
        path.close();
    }

    @Override
    public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        if (hot) {
            canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(),
                    Math.min(bounds.width(), bounds.height()) * 0.65f, halo);
        }
        canvas.drawPath(body, fill);
        canvas.save();
        canvas.clipPath(body);
        facet.setColor(0x24FFFFFF);
        canvas.drawPath(light, facet);
        facet.setColor(0x14000000);
        canvas.drawPath(shade, facet);
        canvas.restore();
    }

    @Override
    public void setAlpha(int alpha) {
        fill.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
        fill.setColorFilter(filter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
