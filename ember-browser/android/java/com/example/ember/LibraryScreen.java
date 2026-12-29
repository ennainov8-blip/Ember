package com.example.ember;

import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Bookmark dan riwayat dalam satu layar dengan pencarian. */
final class LibraryScreen extends Screen {
    private static final int HISTORY_LIMIT = 500;

    /** Baris halaman, atau judul bagian bila {@code url} null. */
    private static final class Entry {
        long id;
        String url;
        String title;
        long time;
    }

    private final List<Entry> entries = new ArrayList<>();
    private final EditText search;
    private final View marksTab;
    private final View historyTab;
    private final View clear;
    private boolean history;

    LibraryScreen(MainActivity app, boolean history) {
        super(app);
        this.history = history;
        view = LayoutInflater.from(app).inflate(R.layout.view_library, app.screens, false);
        search = view.findViewById(R.id.libSearch);
        marksTab = view.findViewById(R.id.segMarks);
        historyTab = view.findViewById(R.id.segHistory);
        clear = view.findViewById(R.id.libClear);
        ListView list = view.findViewById(R.id.libList);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, position, id) -> {
            Entry entry = entries.get(position);
            if (entry.url == null) return;
            app.closeScreen();
            app.open(entry.url);
        });
        list.setOnItemLongClickListener((parent, row, position, id) -> {
            Entry entry = entries.get(position);
            if (entry.url != null) options(entry);
            return true;
        });

        view.findViewById(R.id.libBack).setOnClickListener(v -> app.closeScreen());
        marksTab.setOnClickListener(v -> choose(false));
        historyTab.setOnClickListener(v -> choose(true));
        clear.setOnClickListener(v -> app.askClearHistory(this::fill));
        search.addTextChangedListener(new TextWatcher() {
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
        fill();
    }

    @Override
    void onClosed() {
        Ui.hideKeyboard(search);
    }

    private void choose(boolean history) {
        this.history = history;
        fill();
    }

    private void fill() {
        entries.clear();
        String query = search.getText().toString().trim();
        try {
            if (history) fillHistory(query);
            else fillMarks(query.toLowerCase(Locale.ROOT));
        } catch (Exception ignored) {
        }
        marksTab.setSelected(!history);
        historyTab.setSelected(history);
        clear.setVisibility(history && !(entries.isEmpty() && query.isEmpty())
                ? View.VISIBLE : View.INVISIBLE);
        adapter.notifyDataSetChanged();

        Ui.gone(view.findViewById(R.id.libEmpty), !entries.isEmpty());
        view.findViewById(R.id.libEmptyCoal).setBackground(new CoalDrawable(app, 12, Tab.COLD));
        ((TextView) view.findViewById(R.id.libEmptyTitle)).setText(!query.isEmpty()
                ? R.string.search_empty : history ? R.string.history_empty : R.string.marks_empty);
        ((TextView) view.findViewById(R.id.libEmptyText)).setText(!query.isEmpty()
                ? R.string.search_empty_text
                : history ? R.string.history_empty_text : R.string.marks_empty_text);
    }

    private void fillMarks(String query) throws Exception {
        JSONArray marks = new JSONArray(Core.listBookmarks());
        for (int i = marks.length() - 1; i >= 0; i--) {
            Entry entry = entry(marks.getJSONObject(i));
            if ((entry.title + " " + entry.url).toLowerCase(Locale.ROOT).contains(query)) {
                entries.add(entry);
            }
        }
    }

    private void fillHistory(String query) throws Exception {
        JSONArray visits = new JSONArray(Core.listHistory(query, HISTORY_LIMIT));
        String day = null;
        for (int i = 0; i < visits.length(); i++) {
            Entry entry = entry(visits.getJSONObject(i));
            String label = dayOf(entry.time);
            if (!label.equals(day)) {
                Entry section = new Entry();
                section.title = label;
                entries.add(section);
                day = label;
            }
            entries.add(entry);
        }
    }

    private static Entry entry(JSONObject source) throws Exception {
        Entry entry = new Entry();
        entry.id = source.getLong("id");
        entry.url = source.getString("url");
        entry.title = source.optString("title");
        if (entry.title.isEmpty()) entry.title = Ui.pretty(entry.url);
        entry.time = source.optLong("time");
        return entry;
    }

    private String dayOf(long time) {
        if (DateUtils.isToday(time)) return app.getString(R.string.today);
        if (DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS)) {
            return app.getString(R.string.yesterday);
        }
        return DateUtils.formatDateTime(app, time, DateUtils.FORMAT_SHOW_DATE
                | DateUtils.FORMAT_SHOW_WEEKDAY);
    }

    private void options(Entry entry) {
        Sheet sheet = app.sheet();
        sheet.title(entry.title, Ui.pretty(entry.url));
        sheet.action(R.drawable.ic_tab, app.getString(R.string.open_new), null, () -> {
            app.closeScreen();
            app.openTab(entry.url, false, null);
        });
        sheet.action(R.drawable.ic_copy, app.getString(R.string.copy_link), null, () -> {
            Ui.copy(app, entry.url);
            app.snack.show(app.getString(R.string.copied));
        });
        sheet.action(R.drawable.ic_share, app.getString(R.string.share), null,
                () -> app.share(entry.title, entry.url));
        if (history) {
            sheet.action(R.drawable.ic_delete, app.getString(R.string.delete), null, () -> {
                Core.removeVisit(entry.id);
                fill();
                app.snack.show(app.getString(R.string.visit_deleted));
            });
            return;
        }
        sheet.action(R.drawable.ic_edit, app.getString(R.string.rename), null, () -> rename(entry));
        sheet.action(R.drawable.ic_delete, app.getString(R.string.delete), null, () -> {
            Core.removeBookmark(entry.id);
            fill();
            app.refreshBar();
            app.snack.show(app.getString(R.string.bookmark_deleted), R.string.undo, () -> {
                Core.restoreBookmark(entry.id, entry.url, entry.title);
                fill();
                app.refreshBar();
            });
        });
    }

    private void rename(Entry entry) {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.rename), Ui.pretty(entry.url));
        EditText name = sheet.field(R.string.shortcut_name, entry.title,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        sheet.confirm(R.string.save, () -> {
            Core.renameBookmark(entry.id, name.getText().toString());
            fill();
            return true;
        });
        Ui.showKeyboard(name);
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return entries.size();
        }

        @Override
        public Object getItem(int position) {
            return entries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return entries.get(position).url == null ? 1 : 0;
        }

        @Override
        public boolean isEnabled(int position) {
            return entries.get(position).url != null;
        }

        @Override
        public View getView(int position, View row, ViewGroup parent) {
            Entry entry = entries.get(position);
            if (entry.url == null) {
                if (row == null) row = Ui.inflate(parent, R.layout.item_section);
                ((TextView) row).setText(entry.title);
                return row;
            }
            if (row == null) row = Ui.inflate(parent, R.layout.item_row);
            String sub = history
                    ? DateUtils.formatDateTime(app, entry.time, DateUtils.FORMAT_SHOW_TIME)
                            + "  " + Ui.pretty(entry.url)
                    : Ui.pretty(entry.url);
            Ui.bindRow(row, history ? R.drawable.ic_globe : R.drawable.ic_star,
                    app.icons.get(entry.url), entry.title, sub);
            ImageButton more = row.findViewById(R.id.rowAction);
            more.setVisibility(View.VISIBLE);
            more.setFocusable(false);
            more.setImageResource(R.drawable.ic_more);
            more.setContentDescription(app.getString(R.string.more));
            more.setOnClickListener(v -> options(entry));
            return row;
        }
    };
}
