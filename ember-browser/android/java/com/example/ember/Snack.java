package com.example.ember;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Pesan singkat di bawah layar, dengan satu aksi opsional seperti "Urungkan". */
final class Snack {
    private final ViewGroup host;
    private final Runnable hide = this::dismiss;

    Snack(ViewGroup host) {
        this.host = host;
        host.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    }

    void show(CharSequence text) {
        show(text, 0, null);
    }

    void show(CharSequence text, int action, Runnable run) {
        host.removeCallbacks(hide);
        host.removeAllViews();
        android.content.Context context = host.getContext();
        LinearLayout bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundResource(R.drawable.bg_snack);
        bar.setMinimumHeight(Ui.dp(context, 48));
        bar.setClickable(true);

        TextView label = new TextView(context, null, 0, R.style.Text_Body);
        label.setText(text);
        label.setTextSize(14);
        label.setMaxLines(2);
        label.setTextColor(context.getColor(R.color.snack_ink));
        int side = Ui.dp(context, 16);
        label.setPadding(side, Ui.dp(context, 8), side, Ui.dp(context, 8));
        bar.addView(label, new LinearLayout.LayoutParams(0, -2, 1));

        if (run != null) {
            TextView button = new TextView(context, null, 0, R.style.Text_Section);
            button.setText(action);
            button.setTextSize(14);
            button.setTextColor(context.getColor(R.color.snack_action));
            button.setGravity(Gravity.CENTER);
            button.setPadding(side, 0, side, 0);
            button.setOnClickListener(v -> {
                dismiss();
                run.run();
            });
            bar.addView(button, new LinearLayout.LayoutParams(-2, Ui.dp(context, 48)));
        }

        int width = Math.min(context.getResources().getDisplayMetrics().widthPixels
                - Ui.dp(context, 24), Ui.dp(context, 520));
        host.addView(bar, new FrameLayout.LayoutParams(width, -2, Gravity.CENTER_HORIZONTAL));
        bar.setAlpha(0f);
        bar.setTranslationY(Ui.dp(context, 16));
        bar.animate().alpha(1f).translationY(0).setDuration(200).setInterpolator(Ui.EASE);
        host.postDelayed(hide, run == null ? 2600 : 5000);
    }

    void dismiss() {
        host.removeCallbacks(hide);
        if (host.getChildCount() == 0) return;
        View bar = host.getChildAt(0);
        bar.animate().alpha(0f).setDuration(140).withEndAction(() -> host.removeView(bar));
    }
}
