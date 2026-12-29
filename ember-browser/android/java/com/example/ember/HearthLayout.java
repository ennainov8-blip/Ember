package com.example.ember;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

/**
 * Tungku: menumpuk bara seperti di perapian. Baris terbawah paling lebar, baris di atasnya
 * duduk di sela-selanya. Anak pertama (yang terpanas) ada di tengah baris bawah.
 */
public class HearthLayout extends ViewGroup {
    /** Bagian tinggi bara yang ditempati baris di atasnya. */
    private static final float NEST = 0.86f;

    private int[] rows = new int[0];
    private int size;

    public HearthLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        setClipChildren(false);
        setClipToPadding(false);
    }

    /** Berapa bara tiap baris, dari bawah. Selalu mengecil ke atas. */
    static int[] pile(int count, int widest) {
        if (count <= 0) return new int[0];
        int base = 1;
        while (base < widest && base * (base + 1) / 2 < count) base++;
        int[] rows = new int[count];
        int used = 0;
        int left = count;
        int next = base;
        while (left > 0) {
            int here = Math.min(left, next);
            rows[used++] = here;
            left -= here;
            next = Math.max(1, here == next ? next - 1 : here);
        }
        return java.util.Arrays.copyOf(rows, used);
    }

    static int widest(int width, float density) {
        return Math.max(3, Math.min(6, (int) (width / (104 * density))));
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int inner = width - getPaddingLeft() - getPaddingRight();
        float density = getResources().getDisplayMetrics().density;
        int widest = widest(inner, density);
        rows = pile(getChildCount(), widest);
        size = Math.min(inner / widest, Ui.dp(getContext(), 112));
        int spec = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).measure(spec, spec);
        int height = rows.length == 0 ? 0 : Math.round(size + (rows.length - 1) * size * NEST);
        setMeasuredDimension(width, height + getPaddingTop() + getPaddingBottom());
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int center = (getPaddingLeft() + getWidth() - getPaddingRight()) / 2;
        float y = getHeight() - getPaddingBottom() - size;
        int child = 0;
        for (int count : rows) {
            float left = center - count * size / 2f;
            for (int i = 0; i < count; i++) {
                // Isi dari tengah ke luar.
                int slot = (count - 1) / 2 + ((i & 1) == 1 ? (i + 1) / 2 : -i / 2);
                View view = getChildAt(child++);
                int x = Math.round(left + slot * size);
                int top = Math.round(y);
                view.layout(x, top, x + size, top + size);
            }
            y -= size * NEST;
        }
    }
}
