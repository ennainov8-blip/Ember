package com.example.ember;

import android.animation.LayoutTransition;
import android.annotation.SuppressLint;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

/** Semua tab sebagai kartu. Warna bara menunjukkan mana yang memakai memori. */
final class TabsScreen extends Screen {
    private final GridLayout grid;
    private final TextView title;
    private final TextView sub;
    private long ram = -1;

    TabsScreen(MainActivity app) {
        super(app);
        view = LayoutInflater.from(app).inflate(R.layout.view_tabs, app.screens, false);
        grid = view.findViewById(R.id.tabsGrid);
        grid.configure(160, 2, 10, 1.32f);
        title = view.findViewById(R.id.tabsTitle);
        sub = view.findViewById(R.id.tabsSub);
        view.findViewById(R.id.tabsNew).setOnClickListener(v -> {
            app.closeScreen();
            app.openTab(null, false, null);
        });
        view.findViewById(R.id.tabsDone).setOnClickListener(v -> app.closeScreen());
        view.findViewById(R.id.tabsSleep).setOnClickListener(v -> {
            int slept = app.sleepOthers();
            fill();
            app.snack.show(slept == 0 ? app.getString(R.string.slept_none)
                    : app.getString(R.string.slept, slept));
        });
        view.findViewById(R.id.tabsCloseAll).setOnClickListener(v -> {
            Sheet sheet = app.sheet();
            sheet.title(app.getString(R.string.close_all_ask, app.tabs.size()), null);
            sheet.confirm(R.string.close_all, () -> {
                app.closeAll();
                return true;
            });
        });
        fill();
    }

    @Override
    void onShown() {
        LayoutTransition motion = new LayoutTransition();
        motion.disableTransitionType(LayoutTransition.APPEARING);
        motion.setDuration(200);
        motion.setStartDelay(LayoutTransition.CHANGE_DISAPPEARING, 0);
        motion.setInterpolator(LayoutTransition.CHANGE_DISAPPEARING, Ui.EASE);
        grid.setLayoutTransition(motion);

        int at = app.tabs.indexOf(app.active());
        ScrollView scroll = view.findViewById(R.id.tabsScroll);
        if (at >= 0 && at < grid.getChildCount()) {
            View card = grid.getChildAt(at);
            scroll.post(() -> scroll.scrollTo(0,
                    Math.max(0, card.getTop() - (scroll.getHeight() - card.getHeight()) / 2)));
        }
        app.measureRam(value -> {
            ram = value;
            header();
        });
    }

    private void header() {
        int asleep = 0;
        for (Tab tab : app.tabs) if (tab.asleep()) asleep++;
        title.setText(app.getString(R.string.tabs_title, app.tabs.size()));
        sub.setText(app.getString(R.string.tabs_sub, app.tabs.size() - asleep, asleep,
                Math.max(0, ram)));
        sub.setVisibility(ram < 0 ? View.INVISIBLE : View.VISIBLE);
    }

    /** Susun ulang semua kartu, mis. setelah tab ditidurkan atau dikembalikan. */
    void fill() {
        LayoutTransition motion = grid.getLayoutTransition();
        grid.setLayoutTransition(null);
        grid.removeAllViews();
        for (Tab tab : app.tabs) grid.addView(card(tab));
        grid.setLayoutTransition(motion);
        header();
    }

    private View card(Tab tab) {
        View card = Ui.inflate(grid, R.layout.item_tab);
        card.setClipToOutline(true);
        boolean active = tab == app.active();
        int heat = tab.heat(active);
        String name = tab.home ? app.getString(R.string.new_tab)
                : tab.title.isEmpty() ? Ui.host(tab.url) : tab.title;

        card.findViewById(R.id.tabCoal).setBackground(new CoalDrawable(app, tab.seed, heat));
        TextView letter = card.findViewById(R.id.tabLetter);
        letter.setText(tab.home ? "" : Ui.letter(tab.url, tab.title));
        letter.setTextColor(app.getColor(CoalDrawable.ink(heat)));
        ((TextView) card.findViewById(R.id.tabTitle)).setText(name);

        ImageView thumb = card.findViewById(R.id.tabThumb);
        ImageView blank = card.findViewById(R.id.tabBlank);
        thumb.setImageBitmap(tab.thumb);
        thumb.setScaleType(ImageView.ScaleType.MATRIX);
        if (tab.thumb != null) {
            thumb.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                // Isi lebar kartu, potong bagian bawah halaman.
                android.graphics.Matrix fit = new android.graphics.Matrix();
                float scale = (r - l) / (float) tab.thumb.getWidth();
                fit.setScale(scale, scale);
                thumb.setImageMatrix(fit);
            });
        }
        if (tab.asleep()) {
            ColorMatrix ash = new ColorMatrix();
            ash.setSaturation(0f);
            thumb.setColorFilter(new ColorMatrixColorFilter(ash));
            thumb.setImageAlpha(140);
        }
        Ui.gone(blank, tab.thumb != null);
        if (tab.thumb == null) {
            if (tab.icon != null) blank.setImageBitmap(tab.icon);
            else blank.setImageDrawable(new CoalDrawable(app, tab.seed, heat));
        }

        TextView state = card.findViewById(R.id.tabState);
        Ui.gone(state, !active && !tab.asleep());
        state.setText(active ? R.string.state_active : R.string.state_asleep);
        card.setContentDescription(active || tab.asleep() ? name + ", " + state.getText() : name);

        View close = card.findViewById(R.id.tabClose);
        close.setContentDescription(app.getString(R.string.close_tab, name));
        close.setOnClickListener(v -> close(tab, card));
        card.setOnClickListener(v -> {
            app.closeScreen();
            app.select(tab);
        });
        card.setOnLongClickListener(v -> {
            app.showTabSheet(tab);
            return true;
        });
        swipe(card, tab);
        return card;
    }

    private void close(Tab tab, View card) {
        if (!app.tabs.contains(tab)) return;
        boolean active = tab == app.active();
        app.closeWithUndo(tab);
        grid.removeView(card);
        // Tab aktif bisa berpindah, dan daftar kosong diganti satu tab baru.
        if (app.tabs.size() != grid.getChildCount()) fill();
        else if (active) refreshActive();
        else header();
    }

    private void refreshActive() {
        int at = app.tabs.indexOf(app.active());
        if (at < 0) return;
        LayoutTransition motion = grid.getLayoutTransition();
        grid.setLayoutTransition(null);
        grid.removeViewAt(at);
        grid.addView(card(app.active()), at);
        grid.setLayoutTransition(motion);
        header();
    }

    /** Geser kartu ke samping untuk menutup tab. */
    @SuppressLint("ClickableViewAccessibility")
    private void swipe(View card, Tab tab) {
        int slop = ViewConfiguration.get(app).getScaledTouchSlop();
        float[] down = new float[2];
        boolean[] dragging = {false};
        card.setOnTouchListener((v, event) -> {
            float dx = event.getRawX() - down[0];
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = event.getRawX();
                    down[1] = event.getRawY();
                    dragging[0] = false;
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (!dragging[0] && Math.abs(dx) > slop
                            && Math.abs(dx) > Math.abs(event.getRawY() - down[1]) * 1.5f) {
                        dragging[0] = true;
                        ((ViewGroup) grid.getParent()).requestDisallowInterceptTouchEvent(true);
                        card.setPressed(false);
                        card.cancelLongPress();
                    }
                    if (!dragging[0]) return false;
                    card.setTranslationX(dx);
                    card.setAlpha(1f - Math.min(0.8f, Math.abs(dx) / card.getWidth()));
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!dragging[0]) return false;
                    dragging[0] = false;
                    if (event.getActionMasked() == MotionEvent.ACTION_UP
                            && Math.abs(dx) > card.getWidth() * 0.4f) {
                        card.animate().translationX(Math.signum(dx) * card.getWidth() * 1.3f)
                                .alpha(0f).setDuration(140).withEndAction(() -> close(tab, card));
                    } else {
                        card.animate().translationX(0).alpha(1f).setDuration(200)
                                .setInterpolator(Ui.EASE);
                    }
                    return true;
                default:
                    return false;
            }
        });
    }
}
