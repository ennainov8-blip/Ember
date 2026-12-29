package com.example.ember;

import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;

/** Beranda bawaan: tungku tab, pintasan, dan halaman terakhir. Tidak memakai WebView. */
final class HomeView {
    private static final int RECENT = 4;

    final View view;
    private final MainActivity app;
    private final HearthLayout hearth;
    private final GridLayout shortcuts;
    private final LinearLayout recent;
    private final TextView hearthLabel;
    private final TextView shieldLine;

    HomeView(MainActivity app, ViewGroup parent) {
        this.app = app;
        view = LayoutInflater.from(app).inflate(R.layout.view_home, parent, false);
        hearth = view.findViewById(R.id.hearth);
        shortcuts = view.findViewById(R.id.shortcuts);
        shortcuts.configure(76, 4, 0, 0);
        recent = view.findViewById(R.id.recent);
        hearthLabel = view.findViewById(R.id.hearthLabel);
        shieldLine = view.findViewById(R.id.shieldLine);
        shieldLine.setOnClickListener(v -> app.show(new SettingsScreen(app)));
        view.findViewById(R.id.recentAll).setOnClickListener(
                v -> app.show(new LibraryScreen(app, true)));
    }

    void bind() {
        bindHearth();
        bindShortcuts();
        bindRecent();
        try {
            JSONObject stats = new JSONObject(Core.stats());
            shieldLine.setText(stats.optBoolean("enabled", true)
                    ? app.getString(R.string.shield_line, NumberFormat.getIntegerInstance()
                            .format(stats.optLong("blocked_total")))
                    : app.getString(R.string.shield_line_off));
        } catch (Exception ignored) {
        }
    }

    private void bindHearth() {
        hearth.removeAllViews();
        List<Tab> tabs = new ArrayList<>();
        int asleep = 0;
        for (Tab tab : app.tabs) {
            if (tab.home) continue;
            tabs.add(tab);
            if (tab.asleep()) asleep++;
        }
        if (tabs.isEmpty()) {
            hearthLabel.setText(R.string.hearth_empty);
            for (int i = 0; i < 3; i++) {
                View coal = new View(app);
                coal.setBackground(new CoalDrawable(app, 11 + i, Tab.COLD));
                coal.setAlpha(0.55f);
                hearth.addView(coal);
            }
            return;
        }
        hearthLabel.setText(app.getString(R.string.hearth_count, tabs.size() - asleep, asleep));
        tabs.sort((a, b) -> a.asleep() != b.asleep()
                ? Boolean.compare(a.asleep(), b.asleep())
                : Long.compare(b.lastUsed, a.lastUsed));

        android.util.DisplayMetrics metrics = app.getResources().getDisplayMetrics();
        int widest = HearthLayout.widest(metrics.widthPixels - Ui.dp(app, 24), metrics.density);
        int room = widest * 2 - 1;
        int shown = tabs.size() > room ? room - 1 : tabs.size();
        for (int i = 0; i < shown; i++) {
            Tab tab = tabs.get(i);
            View coal = coal(tab.seed, tab.heat(i == 0 && !tab.asleep()), tab.icon,
                    Ui.letter(tab.url, tab.title), Ui.host(tab.url));
            String name = tab.title.isEmpty() ? Ui.host(tab.url) : tab.title;
            coal.setContentDescription(tab.asleep()
                    ? name + ", " + app.getString(R.string.state_asleep) : name);
            coal.setOnClickListener(v -> app.select(tab));
            coal.setOnLongClickListener(v -> {
                app.showTabSheet(tab);
                return true;
            });
            appear(coal, i);
        }
        if (shown < tabs.size()) {
            int more = tabs.size() - shown;
            View coal = coal(99, Tab.COLD, null, "+" + more, app.getString(R.string.see_all));
            coal.setContentDescription(app.getString(R.string.hearth_more, more));
            coal.setOnClickListener(v -> app.openTabs());
            appear(coal, shown);
        }
    }

    private View coal(int seed, int heat, Bitmap icon, String letter, String label) {
        View coal = Ui.inflate(hearth, R.layout.item_coal);
        coal.setBackground(new CoalDrawable(app, seed, heat));
        int ink = app.getColor(CoalDrawable.ink(heat));
        ImageView image = coal.findViewById(R.id.coalIcon);
        TextView initial = coal.findViewById(R.id.coalLetter);
        TextView caption = coal.findViewById(R.id.coalLabel);
        image.setImageBitmap(icon);
        Ui.gone(image, icon == null);
        initial.setText(letter);
        initial.setTextColor(ink);
        Ui.gone(initial, icon != null);
        caption.setText(label);
        caption.setTextColor(ink);
        return coal;
    }

    private void appear(View coal, int order) {
        hearth.addView(coal);
        coal.setScaleX(0.8f);
        coal.setScaleY(0.8f);
        coal.setAlpha(0f);
        coal.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setStartDelay(order * 35L).setDuration(260).setInterpolator(Ui.EASE);
    }

    private void bindShortcuts() {
        shortcuts.removeAllViews();
        List<Prefs.Shortcut> list = app.prefs.shortcuts();
        for (int i = 0; i < list.size(); i++) {
            final int index = i;
            Prefs.Shortcut item = list.get(i);
            View tile = tile(item.name, app.icons.get(item.url), Ui.letter(item.url, item.name));
            tile.setOnClickListener(v -> app.open(item.url));
            tile.setOnLongClickListener(v -> {
                showOptions(index, item);
                return true;
            });
        }
        View add = tile(app.getString(R.string.shortcut_add), null, "");
        ImageView icon = add.findViewById(R.id.icon);
        icon.setImageResource(R.drawable.ic_add);
        icon.setImageTintList(ColorStateList.valueOf(app.getColor(R.color.ink_muted)));
        icon.setVisibility(View.VISIBLE);
        add.setOnClickListener(v -> edit(-1, "", ""));
    }

    private View tile(String name, Bitmap favicon, String letter) {
        View tile = Ui.inflate(shortcuts, R.layout.item_shortcut);
        ImageView icon = tile.findViewById(R.id.icon);
        TextView initial = tile.findViewById(R.id.letter);
        icon.setImageBitmap(favicon);
        Ui.gone(icon, favicon == null);
        initial.setText(letter);
        Ui.gone(initial, favicon != null);
        ((TextView) tile.findViewById(R.id.label)).setText(name);
        shortcuts.addView(tile);
        return tile;
    }

    private void showOptions(int index, Prefs.Shortcut item) {
        Sheet sheet = app.sheet();
        sheet.title(item.name, Ui.pretty(item.url));
        sheet.action(R.drawable.ic_tab, app.getString(R.string.open_new), null,
                () -> app.openTab(item.url, false, null));
        sheet.action(R.drawable.ic_edit, app.getString(R.string.shortcut_edit), null,
                () -> edit(index, item.name, item.url));
        sheet.action(R.drawable.ic_delete, app.getString(R.string.delete), null, () -> {
            List<Prefs.Shortcut> list = app.prefs.shortcuts();
            if (index < list.size()) list.remove(index);
            app.prefs.shortcuts(list);
            bindShortcuts();
        });
    }

    private void edit(int index, String name, String url) {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(index < 0 ? R.string.shortcut_new : R.string.shortcut_edit), null);
        EditText nameField = sheet.field(R.string.shortcut_name, name,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        EditText urlField = sheet.field(R.string.shortcut_url, url,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        sheet.confirm(R.string.save, () -> {
            String address = Ui.asUrl(urlField.getText().toString());
            if (address == null) {
                urlField.setError(app.getString(R.string.bad_url));
                urlField.requestFocus();
                return false;
            }
            String label = nameField.getText().toString().trim();
            if (label.isEmpty()) label = Ui.host(address);
            List<Prefs.Shortcut> list = app.prefs.shortcuts();
            Prefs.Shortcut item = new Prefs.Shortcut(label, address);
            if (index < 0 || index >= list.size()) list.add(item);
            else list.set(index, item);
            app.prefs.shortcuts(list);
            bindShortcuts();
            return true;
        });
        Ui.showKeyboard(nameField);
    }

    private void bindRecent() {
        recent.removeAllViews();
        try {
            JSONArray visits = new JSONArray(Core.listHistory("", RECENT));
            for (int i = 0; i < visits.length(); i++) {
                JSONObject visit = visits.getJSONObject(i);
                String url = visit.getString("url");
                String title = visit.optString("title");
                View row = Ui.inflate(recent, R.layout.item_row);
                Ui.bindRow(row, R.drawable.ic_globe, app.icons.get(url),
                        title.isEmpty() ? Ui.pretty(url) : title, Ui.host(url));
                row.setOnClickListener(v -> app.open(url));
                recent.addView(row);
            }
        } catch (Exception ignored) {
        }
        Ui.gone(view.findViewById(R.id.recentHead), recent.getChildCount() == 0);
    }
}
