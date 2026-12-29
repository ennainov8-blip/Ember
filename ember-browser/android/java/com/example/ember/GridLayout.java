package com.example.ember;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

/** Kisi sederhana: jumlah kolom mengikuti lebar, tinggi baris mengikuti isi atau rasio. */
public class GridLayout extends ViewGroup {
    private int minColumn;
    private int minColumns = 1;
    private int gap;
    private float ratio;
    private int columns = 1;

    public GridLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        minColumn = Ui.dp(context, 84);
    }

    /** {@code ratio} = tinggi / lebar sel; 0 berarti setinggi isinya. */
    void configure(int minColumnDp, int minColumns, int gapDp, float ratio) {
        this.minColumn = Ui.dp(getContext(), minColumnDp);
        this.minColumns = minColumns;
        this.gap = Ui.dp(getContext(), gapDp);
        this.ratio = ratio;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int inner = width - getPaddingLeft() - getPaddingRight();
        columns = Math.max(minColumns, (inner + gap) / (minColumn + gap));
        int cell = Math.max(0, (inner - gap * (columns - 1)) / columns);
        int cellSpec = MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY);
        int childHeight = ratio > 0
                ? MeasureSpec.makeMeasureSpec(Math.round(cell * ratio), MeasureSpec.EXACTLY)
                : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        int height = getPaddingTop() + getPaddingBottom();
        int row = 0;
        int count = getChildCount();
        for (int i = 0; i < count; i++) {
            View child = getChildAt(i);
            child.measure(cellSpec, childHeight);
            row = Math.max(row, child.getMeasuredHeight());
            if (i % columns == columns - 1 || i == count - 1) {
                height += row + (i == count - 1 ? 0 : gap);
                row = 0;
            }
        }
        setMeasuredDimension(width, resolveSize(height, heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int y = getPaddingTop();
        int row = 0;
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            int column = i % columns;
            if (rtl) column = columns - 1 - column;
            int x = getPaddingLeft() + column * (child.getMeasuredWidth() + gap);
            child.layout(x, y, x + child.getMeasuredWidth(), y + child.getMeasuredHeight());
            row = Math.max(row, child.getMeasuredHeight());
            if (i % columns == columns - 1) {
                y += row + gap;
                row = 0;
            }
        }
    }
}
