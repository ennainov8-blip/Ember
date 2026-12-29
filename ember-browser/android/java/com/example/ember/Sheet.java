package com.example.ember;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Lembar bawah: ketuk luar, geser turun, atau tombol kembali untuk menutup. */
final class Sheet extends FrameLayout {
    /** Tempat isi lembar. */
    final LinearLayout body;

    private final View scrim;
    private final Panel panel;
    private final ScrollView scroll;
    private boolean closing;

    private Sheet(Context context) {
        super(context);
        setClickable(true);

        scrim = new View(context);
        scrim.setBackgroundResource(R.color.scrim);
        scrim.setContentDescription(context.getString(R.string.close));
        scrim.setOnClickListener(v -> close());
        addView(scrim, new LayoutParams(-1, -1));

        panel = new Panel(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundResource(R.drawable.bg_sheet);
        panel.setClickable(true);
        panel.setElevation(Ui.dp(context, 12));

        View handle = new View(context);
        handle.setBackgroundResource(R.drawable.bg_handle);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(
                Ui.dp(context, 36), Ui.dp(context, 4));
        at.gravity = Gravity.CENTER_HORIZONTAL;
        at.topMargin = Ui.dp(context, 10);
        at.bottomMargin = Ui.dp(context, 10);
        panel.addView(handle, at);

        body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, 0, 0, Ui.dp(context, 12));
        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body, new LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        // Di layar lebar lembar tidak ikut melebar.
        int screen = context.getResources().getDisplayMetrics().widthPixels;
        LayoutParams params = new LayoutParams(
                Math.min(screen, Ui.dp(context, 560)), -2,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        params.topMargin = Ui.dp(context, 48);
        addView(panel, params);
    }

    static Sheet open(ViewGroup host) {
        for (int i = host.getChildCount() - 1; i >= 0; i--) {
            ((Sheet) host.getChildAt(i)).close();
        }
        Sheet sheet = new Sheet(host.getContext());
        host.addView(sheet, new FrameLayout.LayoutParams(-1, -1));
        sheet.scrim.setAlpha(0f);
        sheet.panel.setVisibility(INVISIBLE);
        sheet.post(() -> {
            sheet.panel.setVisibility(VISIBLE);
            sheet.panel.setTranslationY(sheet.panel.getHeight());
            sheet.panel.animate().translationY(0).setDuration(280).setInterpolator(Ui.EASE);
            sheet.scrim.animate().alpha(1f).setDuration(200);
        });
        return sheet;
    }

    /** Lembar teratas yang belum menutup, atau null. */
    static Sheet top(ViewGroup host) {
        for (int i = host.getChildCount() - 1; i >= 0; i--) {
            Sheet sheet = (Sheet) host.getChildAt(i);
            if (!sheet.closing) return sheet;
        }
        return null;
    }

    void close() {
        if (closing) return;
        closing = true;
        Ui.hideKeyboard(this);
        scrim.setClickable(false);
        scrim.animate().alpha(0f).setDuration(180);
        panel.animate().translationY(Math.max(panel.getHeight(), 1)).setDuration(200)
                .setInterpolator(Ui.EASE).withEndAction(() -> {
                    ViewGroup parent = (ViewGroup) getParent();
                    if (parent != null) parent.removeView(this);
                });
    }

    void title(CharSequence title, CharSequence text) {
        int side = Ui.dp(getContext(), 20);
        TextView heading = new TextView(getContext(), null, 0, R.style.Text_Title);
        heading.setText(title);
        heading.setMaxLines(2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heading.setPadding(side, Ui.dp(getContext(), 4), side, Ui.dp(getContext(), 4));
        body.addView(heading);
        if (text == null) return;
        TextView caption = new TextView(getContext(), null, 0, R.style.Text_Caption);
        caption.setText(text);
        caption.setMaxLines(4);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        caption.setPadding(side, 0, side, Ui.dp(getContext(), 8));
        body.addView(caption);
    }

    /** Baris aksi; lembar menutup lebih dulu. */
    View action(int icon, CharSequence title, CharSequence sub, Runnable run) {
        View row = Ui.row(body, icon, title, sub);
        row.setOnClickListener(v -> {
            close();
            run.run();
        });
        body.addView(row);
        return row;
    }

    /** Pilihan tunggal; yang aktif diberi centang. */
    void choice(CharSequence title, boolean selected, Runnable run) {
        View row = action(selected ? R.drawable.ic_check : 0, title, null, run);
        View icon = row.findViewById(R.id.rowIcon);
        icon.setVisibility(selected ? VISIBLE : INVISIBLE);
        ((android.widget.ImageView) icon).setImageTintList(
                android.content.res.ColorStateList.valueOf(getContext().getColor(R.color.ember)));
        row.setSelected(selected);
    }

    EditText field(int hint, String value, int inputType) {
        EditText field = new EditText(getContext());
        field.setBackgroundResource(R.drawable.bg_field);
        field.setTextColor(getContext().getColor(R.color.ink));
        field.setHintTextColor(getContext().getColor(R.color.ink_muted));
        field.setTextSize(16);
        field.setPadding(Ui.dp(getContext(), 16), 0, Ui.dp(getContext(), 16), 0);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setContentDescription(getContext().getString(hint));
        field.setText(value);
        field.setInputType(inputType);
        field.setSelection(field.length());
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-1, Ui.dp(getContext(), 50));
        int side = Ui.dp(getContext(), 20);
        at.setMargins(side, Ui.dp(getContext(), 8), side, 0);
        body.addView(field, at);
        return field;
    }

    /** Dua tombol di dasar lembar: batal dan aksi utama. {@code run} mengembalikan true untuk menutup. */
    void confirm(int label, java.util.function.BooleanSupplier run) {
        LinearLayout row = new LinearLayout(getContext());
        int side = Ui.dp(getContext(), 20);
        row.setPadding(side, Ui.dp(getContext(), 16), side, Ui.dp(getContext(), 8));
        TextView cancel = new TextView(getContext(), null, 0, R.style.Button_Quiet);
        cancel.setText(R.string.cancel);
        cancel.setOnClickListener(v -> close());
        TextView accept = new TextView(getContext(), null, 0, R.style.Button);
        accept.setText(label);
        accept.setOnClickListener(v -> {
            if (run.getAsBoolean()) close();
        });
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, Ui.dp(getContext(), 48), 1);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, Ui.dp(getContext(), 48), 1);
        right.setMarginStart(Ui.dp(getContext(), 8));
        row.addView(cancel, left);
        row.addView(accept, right);
        body.addView(row);
    }

    private final class Panel extends LinearLayout {
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private VelocityTracker tracker;
        private float downX;
        private float downY;

        Panel(Context context) {
            super(context);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = event.getRawX();
                downY = event.getRawY();
            } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                float dy = event.getRawY() - downY;
                return dy > slop && dy > Math.abs(event.getRawX() - downX)
                        && scroll.getScrollY() == 0;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (closing) return true;
            // Koordinat layar: panel ikut bergerak, jadi koordinat lokal akan bergetar.
            MotionEvent raw = MotionEvent.obtain(event);
            raw.setLocation(event.getRawX(), event.getRawY());
            if (tracker == null) tracker = VelocityTracker.obtain();
            tracker.addMovement(raw);
            raw.recycle();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY = event.getRawY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    float dy = Math.max(0, event.getRawY() - downY);
                    setTranslationY(dy);
                    scrim.setAlpha(1f - Math.min(1f, dy / Math.max(1, getHeight())));
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    tracker.computeCurrentVelocity(1000);
                    boolean flung = tracker.getYVelocity() > Ui.dp(getContext(), 700);
                    tracker.recycle();
                    tracker = null;
                    if (flung || getTranslationY() > getHeight() * 0.35f) {
                        close();
                    } else {
                        animate().translationY(0).setDuration(200).setInterpolator(Ui.EASE);
                        scrim.animate().alpha(1f).setDuration(200);
                    }
                    break;
                default:
                    break;
            }
            return true;
        }
    }
}
