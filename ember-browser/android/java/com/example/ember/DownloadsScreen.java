package com.example.ember;

import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Layar pengelola unduhan: progres real-time aria2c / HLS / DownloadManager. */
final class DownloadsScreen extends Screen implements DownloadHub.Listener {
    private static final int FILTER_ALL = 0;
    private static final int FILTER_ACTIVE = 1;
    private static final int FILTER_DONE = 2;

    private final DownloadHub hub;
    private final List<DownloadItem> items = new ArrayList<>();
    private final View segAll;
    private final View segActive;
    private final View segDone;
    private final View clearBtn;
    private final TextView engineText;
    private final ImageView engineIcon;
    private int filter = FILTER_ALL;

    DownloadsScreen(MainActivity app) {
        super(app);
        this.hub = DownloadHub.get(app);
        view = LayoutInflater.from(app).inflate(R.layout.view_downloads, app.screens, false);
        segAll = view.findViewById(R.id.segAll);
        segActive = view.findViewById(R.id.segActive);
        segDone = view.findViewById(R.id.segDone);
        clearBtn = view.findViewById(R.id.dlClear);
        engineText = view.findViewById(R.id.dlEngineText);
        engineIcon = view.findViewById(R.id.dlEngineIcon);

        ListView list = view.findViewById(R.id.dlList);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, pos, id) -> {
            DownloadItem item = items.get(pos);
            if (item.isComplete()) hub.openFile(app, item);
            else showOptions(item);
        });
        list.setOnItemLongClickListener((parent, row, pos, id) -> {
            showOptions(items.get(pos));
            return true;
        });

        view.findViewById(R.id.dlBack).setOnClickListener(v -> app.closeScreen());
        view.findViewById(R.id.dlAdd).setOnClickListener(v -> showAddSheet());
        clearBtn.setOnClickListener(v -> askClearFinished());
        view.findViewById(R.id.dlEngineCard).setOnClickListener(
                v -> app.show(new SettingsScreen(app)));
        segAll.setOnClickListener(v -> setFilter(FILTER_ALL));
        segActive.setOnClickListener(v -> setFilter(FILTER_ACTIVE));
        segDone.setOnClickListener(v -> setFilter(FILTER_DONE));
        fill();
    }

    @Override
    void onShown() {
        hub.addListener(this);
        hub.refreshEngineAsync(this::fill);
    }

    @Override
    void onClosed() {
        hub.removeListener(this);
    }

    @Override
    public void onDownloadsChanged() {
        fill();
    }

    private void setFilter(int value) {
        this.filter = value;
        fill();
    }

    private void fill() {
        List<DownloadItem> all = hub.list();
        items.clear();
        boolean hasFinished = false;
        int activeCount = 0;
        for (DownloadItem item : all) {
            if (item.isFinished()) hasFinished = true;
            if (item.isActive()) activeCount++;
            if (filter == FILTER_ACTIVE && !item.isActive() && !item.isPaused()) continue;
            if (filter == FILTER_DONE && !item.isFinished()) continue;
            items.add(item);
        }

        segAll.setSelected(filter == FILTER_ALL);
        segActive.setSelected(filter == FILTER_ACTIVE);
        segDone.setSelected(filter == FILTER_DONE);
        clearBtn.setVisibility(hasFinished ? View.VISIBLE : View.INVISIBLE);

        boolean aria2Active = hub.aria2().isUsingLocal() || hub.aria2().isUsingRemote()
                || (hub.aria2().hasLocalBinary() && app.prefs.useAria2()
                && app.prefs.downloadEngine() != Prefs.DL_SYSTEM);
        engineIcon.setImageTintList(android.content.res.ColorStateList.valueOf(
                app.getColor(aria2Active ? R.color.ember : R.color.ink_muted)));
        String summary = hub.engineSummary();
        if (activeCount > 0) {
            summary += " • " + app.getString(R.string.downloads_active_count, activeCount);
        }
        engineText.setText(summary);

        adapter.notifyDataSetChanged();
        Ui.gone(view.findViewById(R.id.dlEmpty), !items.isEmpty());
        view.findViewById(R.id.dlEmptyCoal).setBackground(new CoalDrawable(app, 14, Tab.COLD));
    }

    private void showAddSheet() {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.download_add_url), null);
        EditText urlField = sheet.field(R.string.download_url_hint, "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText nameField = sheet.field(R.string.download_name_hint, "",
                InputType.TYPE_CLASS_TEXT);
        sheet.confirm(R.string.download, () -> {
            String rawUrl = urlField.getText().toString().trim();
            boolean isMagnet = rawUrl.toLowerCase(java.util.Locale.ROOT).startsWith("magnet:");
            if (!isMagnet && !Ui.isWeb(rawUrl)) {
                urlField.setError(app.getString(R.string.bad_url));
                urlField.requestFocus();
                return false;
            }
            String customName = nameField.getText().toString().trim();
            if (!isMagnet && rawUrl.toLowerCase(java.util.Locale.ROOT).contains(".m3u8")) {
                hub.enqueueHls(rawUrl, customName, "", "", "", (ok, engine, msg) -> {
                    app.snack.show(ok ? app.getString(R.string.download_started, msg) : msg);
                    fill();
                });
            } else if (!isMagnet && rawUrl.toLowerCase(java.util.Locale.ROOT).contains(".mpd")) {
                hub.enqueueDash(rawUrl, customName, "", "", "", "",
                        (ok, engine, msg) -> {
                            app.snack.show(ok ? app.getString(R.string.download_started, msg) : msg);
                            fill();
                        });
            } else {
                hub.enqueue(rawUrl, customName, "", isMagnet ? "torrent" : "file",
                        "", "", null, "", (ok, engine, msg) -> {
                            app.snack.show(ok ? app.getString(R.string.download_started, msg) : msg);
                            fill();
                        });
            }
            return true;
        });
        Ui.showKeyboard(urlField);
    }

    private void askClearFinished() {
        Sheet sheet = app.sheet();
        sheet.title(app.getString(R.string.clear_finished_ask),
                app.getString(R.string.clear_finished_text));
        sheet.confirm(R.string.delete, () -> {
            hub.clearFinished();
            app.snack.show(app.getString(R.string.finished_cleared));
            return true;
        });
    }

    private void showOptions(DownloadItem item) {
        Sheet sheet = app.sheet();
        sheet.title(item.filename, formatDetail(item));
        if (item.isComplete()) {
            sheet.action(R.drawable.ic_play, app.getString(R.string.open), null,
                    () -> hub.openFile(app, item));
        }
        if (item.isActive() && !DownloadItem.ENGINE_DM.equals(item.engine)) {
            sheet.action(R.drawable.ic_pause, app.getString(R.string.pause), null,
                    () -> hub.pause(item));
        } else if (item.isPaused() && !DownloadItem.ENGINE_DM.equals(item.engine)) {
            sheet.action(R.drawable.ic_play, app.getString(R.string.resume), null,
                    () -> hub.resume(item));
        }
        if (item.isError() || item.isComplete()) {
            sheet.action(R.drawable.ic_refresh, app.getString(R.string.retry), null,
                    () -> hub.retry(item, (ok, engine, msg) -> app.snack.show(
                            ok ? app.getString(R.string.download_started, msg) : msg)));
        }
        sheet.action(R.drawable.ic_copy, app.getString(R.string.copy_link), Ui.pretty(item.url),
                () -> {
                    Ui.copy(app, item.url);
                    app.snack.show(app.getString(R.string.copied));
                });
        sheet.action(R.drawable.ic_close, app.getString(R.string.remove_entry), null, () -> {
            hub.remove(item, false);
            app.snack.show(app.getString(R.string.download_deleted));
        });
        sheet.action(R.drawable.ic_delete, app.getString(R.string.delete_with_file), null, () -> {
            hub.remove(item, true);
            app.snack.show(app.getString(R.string.download_deleted));
        });
    }

    private String formatSub(DownloadItem item) {
        StringBuilder out = new StringBuilder();
        if (item.isComplete()) {
            out.append(app.getString(R.string.dl_status_complete));
            if (item.done > 0 || item.total > 0) {
                out.append(" • ").append(MediaItem.formatBytes(Math.max(item.done, item.total)));
            }
        } else if (item.isError()) {
            out.append(app.getString(R.string.dl_status_error));
            if (!item.error.isEmpty()) out.append(" • ").append(item.error);
        } else if (item.isPaused()) {
            out.append(app.getString(R.string.dl_status_paused));
            appendProgressBytes(out, item);
        } else {
            out.append(app.getString(item.status.equals(DownloadItem.STATUS_QUEUED)
                    ? R.string.dl_status_queued : R.string.dl_status_active));
            appendProgressBytes(out, item);
            if (item.speed > 0) {
                out.append(" • ").append(MediaItem.formatBytes(item.speed)).append("/s");
                String eta = MediaItem.formatEta(item.total - item.done, item.speed);
                if (!eta.isEmpty()) out.append(" • ").append(eta);
            }
            if (item.connections > 0) {
                out.append(" • ").append(item.connections).append(" kon");
            }
        }
        out.append(" • ").append(engineTag(item.engine));
        return out.toString();
    }

    private String formatDetail(DownloadItem item) {
        StringBuilder out = new StringBuilder();
        out.append(formatSub(item));
        if (!item.url.isEmpty()) out.append("\n").append(Ui.host(item.url));
        return out.toString();
    }

    private static void appendProgressBytes(StringBuilder out, DownloadItem item) {
        if (item.total > 0) {
            out.append(" • ").append(MediaItem.formatBytes(item.done))
                    .append(" / ").append(MediaItem.formatBytes(item.total));
        } else if (item.done > 0) {
            out.append(" • ").append(MediaItem.formatBytes(item.done));
        }
    }

    private static String engineTag(String engine) {
        if (DownloadItem.ENGINE_ARIA2.equals(engine)) return "aria2c";
        if (DownloadItem.ENGINE_HLS.equals(engine)) return "HLS";
        if (DownloadItem.ENGINE_DASH.equals(engine)) return "DASH";
        return "DM";
    }

    private static int iconFor(DownloadItem item) {
        if ("video".equals(item.kind) || "stream".equals(item.kind)) return R.drawable.ic_video;
        if ("audio".equals(item.kind)) return R.drawable.ic_audio;
        if ("torrent".equals(item.kind)) return R.drawable.ic_bolt;
        return R.drawable.ic_file;
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int pos) {
            return items.get(pos);
        }

        @Override
        public long getItemId(int pos) {
            return items.get(pos).id;
        }

        @Override
        public View getView(int pos, View row, ViewGroup parent) {
            if (row == null) row = Ui.inflate(parent, R.layout.item_download);
            DownloadItem item = items.get(pos);
            ImageView icon = row.findViewById(R.id.dlIcon);
            TextView title = row.findViewById(R.id.dlTitle);
            TextView sub = row.findViewById(R.id.dlSub);
            ProgressBar bar = row.findViewById(R.id.dlProgress);
            ImageButton primary = row.findViewById(R.id.dlPrimary);
            ImageButton more = row.findViewById(R.id.dlMore);

            icon.setImageResource(iconFor(item));
            title.setText(item.filename);
            sub.setText(formatSub(item));

            boolean showBar = item.isActive() || item.isPaused();
            Ui.gone(bar, !showBar);
            if (showBar) {
                boolean indeterminate = item.isActive() && item.total <= 0;
                bar.setIndeterminate(indeterminate);
                if (!indeterminate) bar.setProgress(item.progressPermille());
                bar.setAlpha(item.isPaused() ? 0.5f : 1f);
            }

            if (item.isComplete()) {
                primary.setVisibility(View.VISIBLE);
                primary.setImageResource(R.drawable.ic_play);
                primary.setContentDescription(app.getString(R.string.open));
                primary.setOnClickListener(v -> hub.openFile(app, item));
            } else if (item.isError()) {
                primary.setVisibility(View.VISIBLE);
                primary.setImageResource(R.drawable.ic_refresh);
                primary.setContentDescription(app.getString(R.string.retry));
                primary.setOnClickListener(v -> hub.retry(item, (ok, engine, msg) ->
                        app.snack.show(ok ? app.getString(R.string.download_started, msg) : msg)));
            } else if (DownloadItem.ENGINE_DM.equals(item.engine)) {
                primary.setVisibility(View.GONE);
            } else if (item.isPaused()) {
                primary.setVisibility(View.VISIBLE);
                primary.setImageResource(R.drawable.ic_play);
                primary.setContentDescription(app.getString(R.string.resume));
                primary.setOnClickListener(v -> hub.resume(item));
            } else {
                primary.setVisibility(View.VISIBLE);
                primary.setImageResource(R.drawable.ic_pause);
                primary.setContentDescription(app.getString(R.string.pause));
                primary.setOnClickListener(v -> hub.pause(item));
            }

            more.setOnClickListener(v -> showOptions(item));
            return row;
        }
    };
}
