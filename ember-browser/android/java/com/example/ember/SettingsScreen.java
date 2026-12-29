package com.example.ember;

import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.NumberFormat;

/** Pengaturan dan status. */
final class SettingsScreen extends Screen {
    private static final int[] THEMES = {
            R.string.theme_system, R.string.theme_light, R.string.theme_dark};
    private static final int[] AWAKE = {0, 1, 2, 4, 6};

    private final LinearLayout list;
    private long ram = -1;

    SettingsScreen(MainActivity app) {
        super(app);
        view = LayoutInflater.from(app).inflate(R.layout.view_settings, app.screens, false);
        list = view.findViewById(R.id.setList);
        view.findViewById(R.id.setBack).setOnClickListener(v -> app.closeScreen());
        fill();
        app.measureRam(value -> {
            ram = value;
            fill();
        });
    }

    private void section(int title) {
        TextView heading = (TextView) Ui.inflate(list, R.layout.item_section);
        heading.setText(title);
        list.addView(heading);
    }

    private void link(int icon, int title, String sub, Runnable run) {
        View row = Ui.row(list, icon, app.getString(title), sub);
        row.setOnClickListener(v -> run.run());
        list.addView(row);
    }

    private interface Toggle {
        void set(boolean on);
    }

    private void toggle(int icon, int title, String sub, boolean on, Toggle change) {
        View row = Ui.row(list, icon, app.getString(title), sub);
        Switch control = row.findViewById(R.id.rowSwitch);
        control.setVisibility(View.VISIBLE);
        control.setChecked(on);
        row.setOnClickListener(v -> {
            control.setChecked(!control.isChecked());
            change.set(control.isChecked());
        });
        list.addView(row);
    }

    private void value(int title, String value) {
        View row = Ui.row(list, 0, app.getString(title), null);
        TextView text = row.findViewById(R.id.rowValue);
        text.setVisibility(View.VISIBLE);
        text.setText(value);
        text.setTextColor(app.getColor(R.color.ink));
        row.setMinimumHeight(Ui.dp(app, 44));
        row.setBackground(null);
        ((LinearLayout.LayoutParams) ((View) row.findViewById(R.id.rowTitle).getParent())
                .getLayoutParams()).setMarginStart(0);
        list.addView(row);
    }

    private void fill() {
        JSONObject stats;
        try {
            stats = new JSONObject(Core.stats());
        } catch (Exception error) {
            stats = new JSONObject();
        }
        JSONArray allowed = stats.optJSONArray("allowed_sites");
        NumberFormat number = NumberFormat.getIntegerInstance();
        ScrollView scroll = (ScrollView) list.getParent();
        int at = scroll.getScrollY();
        list.removeAllViews();

        section(R.string.appearance);
        link(R.drawable.ic_theme, R.string.theme, app.getString(THEMES[app.prefs.theme()]),
                this::pickTheme);

        section(R.string.searching);
        link(R.drawable.ic_search, R.string.engine, app.prefs.engineName(), this::pickEngine);

        section(R.string.protection);
        toggle(R.drawable.ic_shield, R.string.block_ads,
                app.getString(R.string.block_ads_text, stats.optInt("rules")),
                stats.optBoolean("enabled", true), Core::setShield);
        int exceptions = allowed == null ? 0 : allowed.length();
        link(R.drawable.ic_shield_off, R.string.allowed_sites,
                exceptions == 0 ? app.getString(R.string.allowed_none) : number.format(exceptions),
                () -> showAllowed(allowed));

        section(R.string.tabs_memory);
        toggle(R.drawable.ic_layers, R.string.restore, app.getString(R.string.restore_text),
                app.prefs.restore(), app.prefs::restore);
        link(R.drawable.ic_moon, R.string.awake,
                number.format(app.prefs.awake()) + ". " + app.getString(R.string.awake_text),
                this::pickAwake);

        section(R.string.data);
        link(R.drawable.ic_history, R.string.clear_history, null,
                () -> app.askClearHistory(this::fill));
        link(R.drawable.ic_delete, R.string.clear_site_data, null, app::askClearSiteData);

        section(R.string.status);
        value(R.string.stat_total, number.format(stats.optLong("blocked_total")));
        value(R.string.stat_session, number.format(stats.optLong("blocked_hits")));
        value(R.string.stat_seen, number.format(stats.optLong("requests_seen")));
        value(R.string.stat_ram, ram < 0 ? "" : number.format(ram) + " MB");

        View about = Ui.row(list, R.drawable.ic_info, app.getString(R.string.about, app.version()),
                app.getString(R.string.about_text));
        about.setBackground(null);
        ((LinearLayout.LayoutParams) about.getLayoutParams()).topMargin = Ui.dp(app, 12);
        list.addView(about);
        scroll.post(() -> scroll.scrollTo(0, at));
    }

    private void pickTheme() {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.theme), null);
        for (int i = 0; i < THEMES.length; i++) {
            final int value = i;
            sheet.choice(app.getString(THEMES[i]), app.prefs.theme() == i, () -> {
                if (app.prefs.theme() == value) return;
                app.prefs.theme(value);
                app.restartWithTheme();
            });
        }
    }

    private void pickEngine() {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.engine), null);
        for (int i = 0; i < Prefs.ENGINE_NAMES.length; i++) {
            final int value = i;
            sheet.choice(Prefs.ENGINE_NAMES[i], app.prefs.engine() == i, () -> {
                app.prefs.engine(value);
                fill();
            });
        }
    }

    private void pickAwake() {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.awake), app.getString(R.string.awake_text));
        for (int value : AWAKE) {
            sheet.choice(String.valueOf(value), app.prefs.awake() == value, () -> {
                app.prefs.awake(value);
                app.applySleepPolicy();
                fill();
            });
        }
    }

    private void showAllowed(JSONArray allowed) {
        if (allowed == null || allowed.length() == 0) {
            app.snack.show(app.getString(R.string.allowed_none));
            return;
        }
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.allowed_sites), app.getString(R.string.allowed_text));
        for (int i = 0; i < allowed.length(); i++) {
            String host = allowed.optString(i);
            sheet.action(R.drawable.ic_globe, host, null, () -> {
                Core.allowSite(host, false);
                fill();
            });
        }
    }
}
