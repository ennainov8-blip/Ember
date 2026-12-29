package com.example.ember;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Bitmap;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Kolom alamat dengan saran dari tab, bookmark, dan riwayat. Saran terbaik paling dekat jempol. */
final class OmniScreen extends Screen {
    private static final int LIMIT = 8;

    private static final class Item {
        int icon;
        Bitmap favicon;
        CharSequence title;
        CharSequence sub;
        int actionIcon;
        int actionLabel;
        Runnable action;
        Runnable run;
    }

    private final EditText input;
    private final ListView list;
    private final View clear;
    private final List<Item> items = new ArrayList<>();
    private final Tab tab;
    private final String current;

    OmniScreen(MainActivity app) {
        super(app);
        tab = app.active();
        current = tab.home ? "" : tab.url;
        view = LayoutInflater.from(app).inflate(R.layout.view_omni, app.screens, false);
        input = view.findViewById(R.id.omniInput);
        list = view.findViewById(R.id.omniList);
        clear = view.findViewById(R.id.omniClear);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, position, id) -> at(position).run.run());

        input.setText(current);
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                fill();
            }
        });
        input.setOnEditorActionListener((v, action, event) -> {
            // Tombol Enter fisik mengirim tekan dan lepas; cukup tanggapi sekali.
            if (event == null || event.getAction() == android.view.KeyEvent.ACTION_DOWN) submit();
            return true;
        });
        clear.setOnClickListener(v -> input.setText(""));
        view.findViewById(R.id.omniBack).setOnClickListener(v -> app.closeScreen());
        fill();
    }

    @Override
    void onShown() {
        Ui.showKeyboard(input);
        input.selectAll();
    }

    @Override
    void onClosed() {
        Ui.hideKeyboard(input);
    }

    private void go(String url) {
        app.closeScreen();
        app.open(url);
    }

    private void submit() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        String url = Ui.asUrl(text);
        go(url != null ? url : app.prefs.searchUrl(text));
    }

    private Item add(int icon, CharSequence title, CharSequence sub, Runnable run) {
        Item item = new Item();
        item.icon = icon;
        item.title = title;
        item.sub = sub;
        item.run = run;
        items.add(item);
        return item;
    }

    private void fill() {
        items.clear();
        String text = input.getText().toString().trim();
        Ui.gone(clear, text.isEmpty());
        if (text.isEmpty() || text.equals(current)) fillIdle();
        else fillMatches(text);
        adapter.notifyDataSetChanged();
        list.setSelection(items.size() - 1);
    }

    private void fillIdle() {
        if (!current.isEmpty()) {
            Item page = add(R.drawable.ic_copy, app.getString(R.string.copy_link),
                    Ui.pretty(current), () -> {
                        Ui.copy(app, current);
                        app.closeScreen();
                        app.snack.show(app.getString(R.string.copied));
                    });
            page.actionIcon = R.drawable.ic_share;
            page.actionLabel = R.string.share;
            page.action = () -> app.share(tab.title, current);
        }
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        if (clipboard.hasPrimaryClip()) {
            // Isi papan klip baru dibaca saat baris ini diketuk.
            add(R.drawable.ic_paste, app.getString(R.string.paste_go), null, () -> {
                ClipData clip = clipboard.getPrimaryClip();
                CharSequence pasted = clip == null || clip.getItemCount() == 0
                        ? "" : clip.getItemAt(0).coerceToText(app);
                input.setText(pasted.toString().trim());
                submit();
            });
        }
        addPages(json(Core.listHistory("", LIMIT)), new HashSet<>());
    }

    private void fillMatches(String text) {
        String url = Ui.asUrl(text);
        if (url != null) {
            add(R.drawable.ic_globe, Ui.pretty(url), app.getString(R.string.go_to_site),
                    () -> go(url));
        }
        add(R.drawable.ic_search, text,
                app.getString(R.string.search_with, app.prefs.engineName()),
                () -> go(app.prefs.searchUrl(text)));

        HashSet<String> seen = new HashSet<>();
        String needle = text.toLowerCase(Locale.ROOT);
        for (Tab other : app.tabs) {
            if (other == tab || other.home || items.size() >= 4) continue;
            String haystack = (other.title + " " + Ui.pretty(other.url)).toLowerCase(Locale.ROOT);
            if (!haystack.contains(needle)) continue;
            Item item = add(R.drawable.ic_layers,
                    other.title.isEmpty() ? Ui.pretty(other.url) : other.title,
                    app.getString(R.string.switch_tab), () -> {
                        app.closeScreen();
                        app.select(other);
                    });
            item.favicon = other.icon;
            seen.add(other.url);
        }
        addPages(json(Core.suggest(text, LIMIT)), seen);
    }

    private void addPages(JSONArray pages, HashSet<String> seen) {
        for (int i = 0; i < pages.length(); i++) {
            JSONObject page = pages.optJSONObject(i);
            String url = page.optString("url");
            if (url.equals(current) || !seen.add(url)) continue;
            String title = page.optString("title");
            boolean mark = "bookmark".equals(page.optString("kind"));
            Item item = add(mark ? R.drawable.ic_star : R.drawable.ic_history,
                    title.isEmpty() ? Ui.pretty(url) : title, Ui.pretty(url), () -> go(url));
            item.favicon = app.icons.get(url);
            item.actionIcon = R.drawable.ic_fill;
            item.actionLabel = R.string.fill;
            item.action = () -> {
                input.setText(url);
                input.setSelection(input.length());
            };
        }
    }

    private static JSONArray json(String text) {
        try {
            return new JSONArray(text);
        } catch (Exception error) {
            return new JSONArray();
        }
    }

    /** Daftar digambar dari bawah: saran pertama menempel pada kolom alamat. */
    private Item at(int position) {
        return items.get(items.size() - 1 - position);
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return at(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View row, ViewGroup parent) {
            if (row == null) row = Ui.inflate(parent, R.layout.item_row);
            Item item = at(position);
            Ui.bindRow(row, item.icon, item.favicon, item.title, item.sub);
            ImageButton button = row.findViewById(R.id.rowAction);
            Ui.gone(button, item.action == null);
            // ListView mematikan klik baris bila ada anak yang bisa fokus.
            button.setFocusable(false);
            if (item.action != null) {
                button.setImageResource(item.actionIcon);
                button.setContentDescription(app.getString(item.actionLabel));
                button.setOnClickListener(v -> item.action.run());
            }
            return row;
        }
    };
}
