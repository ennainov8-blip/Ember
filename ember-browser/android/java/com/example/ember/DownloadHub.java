package com.example.ember;

import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.webkit.CookieManager;
import android.webkit.URLUtil;

import org.json.JSONArray;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Pusat unduhan proses-wide: memilih aria2c lokal/RPC, pengunduh HLS/DASH,
 * atau fallback DownloadManager sistem; menyimpan riwayat di core Rust; dan
 * hanya menjalankan polling saat ada unduhan aktif.
 */
final class DownloadHub {
    private static final String CHANNEL_ID = "ember_downloads";
    private static final int NOTIF_SUMMARY_ID = 7001;
    private static final long POLL_MS = 1000L;
    private static final long WAKELOCK_TIMEOUT_MS = 30 * 60 * 1000L;

    private static DownloadHub instance;

    static synchronized DownloadHub get(Context context) {
        if (instance == null) {
            instance = new DownloadHub(context.getApplicationContext());
        }
        return instance;
    }

    interface Listener {
        void onDownloadsChanged();
    }

    interface StartCallback {
        void onResult(boolean ok, String engineUsed, String message);
    }

    interface ProbeCallback {
        void onDone(long size, String mime, String filename);
    }

    private final Context context;
    private final Prefs prefs;
    private final Aria2Engine aria2;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService probes = Executors.newFixedThreadPool(2);
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<Long, HlsDownloader.Task> hlsTasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> lastHlsSave = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, DashDownloader.Task> dashTasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> lastDashSave = new ConcurrentHashMap<>();

    private PowerManager.WakeLock wakeLock;
    private boolean polling;

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            io.execute(() -> {
                boolean hasActive = syncActiveDownloads();
                main.post(() -> {
                    notifyListeners();
                    if (hasActive) {
                        updateWakeLock(true);
                        main.postDelayed(pollTick, POLL_MS);
                    } else {
                        polling = false;
                        updateWakeLock(false);
                    }
                });
            });
        }
    };

    private DownloadHub(Context context) {
        this.context = context;
        this.prefs = new Prefs(context);
        this.aria2 = new Aria2Engine(context, prefs);
        createChannel();
        // Sapu salinan kerja lama dari unduhan yang sudah selesai dan sudah
        // tersimpan di Download/Ember publik. Yang gagal/dijeda tidak disentuh
        // supaya retry/resume tetap bisa lanjut dari segmen yang ada.
        io.execute(this::sweepCompletedWorkingCopies);
    }

    /**
     * Ekspor berkas selesai ke Download/Ember publik, lalu hapus salinan
     * kerjanya di folder internal Ember. Salinan kerja hanya dihapus bila
     * ekspor benar-benar berhasil; bila setting simpan-ke-publik mati atau
     * ekspor gagal, berkas internal adalah satu-satunya salinan dan tetap
     * dipertahankan. Magnet tidak dibersihkan karena aria2c bisa masih
     * seeding dan isinya bisa berupa folder multi-berkas.
     */
    private void exportAndCleanWorkingCopy(DownloadItem item, File file) {
        if (file == null || !prefs.saveToPublicDownloads()) return;
        if (item.url != null && item.url.startsWith("magnet:")) return;
        String uri = DownloadFiles.exportToPublicDownloads(
                context, file, item.filename, item.mime);
        if (uri == null) return;
        item.contentUri = uri;
        deleteWorkingCopy(item, file);
    }

    private void deleteWorkingCopy(DownloadItem item, File file) {
        if (file == null) return;
        try {
            if (file.isFile()) file.delete();
            File aria2Ctrl = new File(file.getAbsolutePath() + ".aria2");
            if (aria2Ctrl.isFile()) aria2Ctrl.delete();
        } catch (Exception ignored) {
        }
        if (file.getAbsolutePath().equals(item.path)) item.path = "";
    }

    /** Folder segmen sementara milik item HLS/DASH, atau null untuk engine lain. */
    private File tempDirFor(DownloadItem item) {
        File parent = DownloadFiles.workingDir(context);
        if (DownloadItem.ENGINE_HLS.equals(item.engine)) {
            String key = Integer.toHexString((item.url + "|" + item.filename).hashCode());
            return new File(parent, ".hls-" + key);
        }
        if (DownloadItem.ENGINE_DASH.equals(item.engine)) {
            String key = Integer.toHexString(
                    (item.url + "|" + item.streamId + "|" + item.filename).hashCode());
            return new File(parent, ".dash-" + key);
        }
        return null;
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursive(child);
        }
        file.delete();
    }

    private boolean publicCopyExists(String contentUri) {
        if (contentUri == null || contentUri.isEmpty()) return false;
        try (android.os.ParcelFileDescriptor fd = context.getContentResolver()
                .openFileDescriptor(Uri.parse(contentUri), "r")) {
            return fd != null;
        } catch (Exception error) {
            return false;
        }
    }

    /**
     * Bersihkan sampah unduhan lama yang sudah selesai: salinan kerja yang
     * duplikatnya sudah ada di Download/Ember publik, plus folder segmen
     * HLS/DASH milik item selesai. Item aktif, dijeda, dan gagal dilewati
     * seluruhnya agar retry/resume tidak kehilangan segmen.
     */
    private void sweepCompletedWorkingCopies() {
        try {
            sweepCompletedWorkingCopiesInner();
        } catch (Throwable ignored) {
            // Sapuan sampah tidak boleh menjatuhkan aplikasi.
        }
    }

    private void sweepCompletedWorkingCopiesInner() {
        for (DownloadItem item : list()) {
            if (!item.isComplete()) continue;
            boolean changed = false;
            deleteRecursive(tempDirFor(item));
            if (item.path != null && !item.path.isEmpty()
                    && !(item.url != null && item.url.startsWith("magnet:"))
                    && publicCopyExists(item.contentUri)) {
                File file = new File(item.path);
                File parent = file.getParentFile();
                if (parent != null && parent.equals(DownloadFiles.workingDir(context))) {
                    deleteWorkingCopy(item, file);
                    changed = true;
                }
            }
            if (changed) Core.upsertDownload(item.toJson());
        }
    }

    Aria2Engine aria2() {
        return aria2;
    }

    void addListener(Listener listener) {
        listeners.addIfAbsent(listener);
        if (hasRunningLocalOrTracked()) ensurePolling();
    }

    void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        for (Listener listener : listeners) listener.onDownloadsChanged();
    }

    List<DownloadItem> list() {
        List<DownloadItem> result = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(Core.listDownloads());
            for (int i = 0; i < array.length(); i++) {
                result.add(DownloadItem.fromJson(array.getJSONObject(i)));
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    int activeCount() {
        int count = 0;
        for (DownloadItem item : list()) {
            if (item.isActive()) count++;
        }
        return count;
    }

    private boolean hasRunningLocalOrTracked() {
        for (DownloadItem item : list()) {
            if (item.isActive()) return true;
        }
        return !hlsTasks.isEmpty() || !dashTasks.isEmpty();
    }

    String engineSummary() {
        int conns = prefs.aria2Connections();
        if (aria2.isUsingLocal()) {
            return context.getString(R.string.dl_engine_aria2_local, conns);
        }
        if (aria2.isUsingRemote()) {
            return context.getString(R.string.dl_engine_aria2_rpc, conns);
        }
        if (prefs.downloadEngine() == Prefs.DL_SYSTEM || !prefs.useAria2()) {
            return context.getString(R.string.dl_engine_dm);
        }
        if (aria2.hasLocalBinary()) {
            return context.getString(R.string.dl_engine_aria2_local, conns);
        }
        return context.getString(R.string.dl_engine_dm) + " • "
                + context.getString(R.string.dl_engine_dm_hint);
    }

    String preferredEngineName() {
        int mode = prefs.downloadEngine();
        if (mode == Prefs.DL_SYSTEM || !prefs.useAria2()) return "DownloadManager";
        if (mode == Prefs.DL_ARIA2_LOCAL) return aria2.hasLocalBinary() ? "aria2c" : "DownloadManager";
        if (mode == Prefs.DL_ARIA2_REMOTE) return "aria2c RPC";
        if (aria2.hasLocalBinary() || aria2.isUsingLocal()) return "aria2c";
        if (aria2.isUsingRemote()) return "aria2c RPC";
        return "DownloadManager";
    }

    void refreshEngineAsync(Runnable after) {
        io.execute(() -> {
            aria2.ensureReady();
            aria2.applyOptions();
            main.post(() -> {
                if (after != null) after.run();
                notifyListeners();
            });
        });
    }

    void testRemoteRpc(String url, String secret, Consumer<String> onOk, Consumer<String> onError) {
        probes.execute(() -> {
            try {
                String version = aria2.testRemote(url, secret);
                main.post(() -> onOk.accept(version));
            } catch (Exception error) {
                String msg = error.getMessage() == null ? "error" : error.getMessage();
                main.post(() -> onError.accept(msg));
            }
        });
    }

    void enqueue(String url, String suggestedName, String mime, String kind,
                 String referer, String userAgent, String cookie, String origin,
                 StartCallback callback) {
        String safeUrl = url == null ? "" : url.trim();
        if (safeUrl.isEmpty()) {
            callback.onResult(false, "", context.getString(R.string.download_failed));
            return;
        }
        boolean isMagnet = safeUrl.toLowerCase(Locale.ROOT).startsWith("magnet:");
        if (!isMagnet && !Ui.isWeb(safeUrl)) {
            callback.onResult(false, "", context.getString(R.string.download_failed));
            return;
        }
        String resolvedCookie = (cookie != null && !cookie.isEmpty()) ? cookie
                : (isMagnet ? "" : CookieManager.getInstance().getCookie(safeUrl));
        String ext = extensionFromMimeOrKind(mime, kind);
        String name = isMagnet
                ? extractMagnetName(safeUrl)
                : Core.sanitizeFilename(
                        (suggestedName == null || suggestedName.trim().isEmpty())
                                ? URLUtil.guessFileName(safeUrl, null, mime)
                                : suggestedName.trim(),
                        ext);
        if (name.isEmpty()) name = isMagnet ? "magnet-download" : "ember-download";
        String finalName = name;
        String finalKind = isMagnet ? "torrent" : (kind == null || kind.isEmpty() ? "file" : kind);

        io.execute(() -> {
            boolean triedAria2 = prefs.useAria2() && prefs.downloadEngine() != Prefs.DL_SYSTEM;
            if (triedAria2 && aria2.ensureReady()) {
                try {
                    String gid = aria2.addUri(safeUrl, isMagnet ? "" : finalName,
                            referer, userAgent, resolvedCookie, origin);
                    long now = System.currentTimeMillis();
                    DownloadItem item = new DownloadItem();
                    item.gid = gid;
                    item.engine = DownloadItem.ENGINE_ARIA2;
                    item.url = safeUrl;
                    item.filename = finalName;
                    item.mime = mime == null ? DownloadFiles.guessMime(finalName, null) : mime;
                    item.kind = finalKind;
                    item.referer = referer == null ? "" : referer;
                    item.userAgent = userAgent == null ? "" : userAgent;
                    item.status = DownloadItem.STATUS_ACTIVE;
                    item.connections = prefs.aria2Connections();
                    item.createdAt = now;
                    item.updatedAt = now;
                    Core.upsertDownload(item.toJson());
                    main.post(() -> {
                        ensurePolling();
                        notifyListeners();
                        callback.onResult(true, aria2.isUsingRemote() ? "aria2c RPC" : "aria2c",
                                finalName);
                    });
                    return;
                } catch (Exception error) {
                    if (isMagnet) {
                        main.post(() -> callback.onResult(false, "",
                                error.getMessage() == null
                                        ? context.getString(R.string.download_failed)
                                        : error.getMessage()));
                        return;
                    }
                }
            }

            if (isMagnet) {
                main.post(() -> callback.onResult(false, "",
                        context.getString(R.string.dl_magnet_need_aria2)));
                return;
            }

            // Fallback ke DownloadManager bawaan Android.
            try {
                long dmId = enqueueSystem(safeUrl, finalName, mime, referer, userAgent,
                        resolvedCookie, origin);
                long now = System.currentTimeMillis();
                DownloadItem item = new DownloadItem();
                item.gid = "dm:" + dmId;
                item.engine = DownloadItem.ENGINE_DM;
                item.url = safeUrl;
                item.filename = finalName;
                item.mime = mime == null ? DownloadFiles.guessMime(finalName, null) : mime;
                item.kind = finalKind;
                item.referer = referer == null ? "" : referer;
                item.userAgent = userAgent == null ? "" : userAgent;
                item.status = DownloadItem.STATUS_ACTIVE;
                item.createdAt = now;
                item.updatedAt = now;
                Core.upsertDownload(item.toJson());
                main.post(() -> {
                    ensurePolling();
                    notifyListeners();
                    String msg = triedAria2
                            ? finalName + " (" + context.getString(R.string.dl_engine_unavailable) + ")"
                            : finalName;
                    callback.onResult(true, "DownloadManager", msg);
                });
            } catch (Exception error) {
                main.post(() -> callback.onResult(false, "",
                        context.getString(R.string.download_failed)));
            }
        });
    }

    void enqueueHls(String playlistUrl, String suggestedName, String referer,
                    String userAgent, String origin, StartCallback callback) {
        if (!Ui.isWeb(playlistUrl)) {
            callback.onResult(false, "", context.getString(R.string.download_failed));
            return;
        }
        String cookie = CookieManager.getInstance().getCookie(playlistUrl);
        String baseName = (suggestedName == null || suggestedName.trim().isEmpty())
                ? "ember-stream" : suggestedName.trim();
        baseName = baseName.replaceAll("(?i)\\.m3u8$", "");
        String safeName = Core.sanitizeFilename(baseName, "ts");
        if (safeName.toLowerCase(Locale.ROOT).endsWith(".m3u8")) {
            safeName = safeName.substring(0, safeName.length() - 5) + ".ts";
        }
        File target = uniqueFile(DownloadFiles.workingDir(context), safeName);
        String finalName = target.getName();
        long now = System.currentTimeMillis();

        DownloadItem item = new DownloadItem();
        item.gid = "hls:" + now;
        item.engine = DownloadItem.ENGINE_HLS;
        item.url = playlistUrl;
        item.filename = finalName;
        item.path = target.getAbsolutePath();
        item.mime = "video/mp2t";
        item.kind = "video";
        item.referer = referer == null ? "" : referer;
        item.userAgent = userAgent == null ? "" : userAgent;
        item.status = DownloadItem.STATUS_ACTIVE;
        item.connections = 4;
        item.createdAt = now;
        item.updatedAt = now;
        long id = Core.upsertDownload(item.toJson());
        if (id <= 0) {
            callback.onResult(false, "", context.getString(R.string.download_failed));
            return;
        }
        item.id = id;

        HlsDownloader.Task task = HlsDownloader.download(playlistUrl, target, referer, userAgent,
                cookie, origin, new HlsDownloader.ProgressListener() {
                    @Override
                    public void onProgress(long done, long estimatedTotal, long speed, int conns) {
                        long t = System.currentTimeMillis();
                        Long prev = lastHlsSave.get(id);
                        if (prev != null && t - prev < 500) return;
                        lastHlsSave.put(id, t);
                        item.done = done;
                        item.total = estimatedTotal;
                        item.speed = speed;
                        item.connections = conns;
                        item.status = DownloadItem.STATUS_ACTIVE;
                        item.updatedAt = t;
                        Core.upsertDownload(item.toJson());
                        main.post(() -> {
                            notifyListeners();
                            updateNotificationSummary();
                        });
                    }

                    @Override
                    public void onComplete(File file, long totalBytes) {
                        hlsTasks.remove(id);
                        lastHlsSave.remove(id);
                        item.done = totalBytes;
                        item.total = totalBytes;
                        item.speed = 0;
                        item.connections = 0;
                        item.path = file.getAbsolutePath();
                        item.status = DownloadItem.STATUS_COMPLETE;
                        item.updatedAt = System.currentTimeMillis();
                        exportAndCleanWorkingCopy(item, file);
                        Core.upsertDownload(item.toJson());
                        main.post(() -> {
                            notifyListeners();
                            postResultNotification(item, true);
                        });
                    }

                    @Override
                    public void onError(String message) {
                        hlsTasks.remove(id);
                        lastHlsSave.remove(id);
                        item.status = DownloadItem.STATUS_ERROR;
                        item.speed = 0;
                        item.connections = 0;
                        item.error = message;
                        item.updatedAt = System.currentTimeMillis();
                        Core.upsertDownload(item.toJson());
                        main.post(() -> {
                            notifyListeners();
                            postResultNotification(item, false);
                        });
                    }
                });
        hlsTasks.put(id, task);
        ensurePolling();
        notifyListeners();
        callback.onResult(true, "HLS", finalName);
    }

    void enqueueDash(String manifestUrl, String suggestedName, String videoId, String referer,
                     String userAgent, String origin, StartCallback callback) {
        if (!Ui.isWeb(manifestUrl)) {
            callback.onResult(false, "", context.getString(R.string.download_failed));
            return;
        }
        String cookie = CookieManager.getInstance().getCookie(manifestUrl);
        String baseName = (suggestedName == null || suggestedName.trim().isEmpty())
                ? "ember-stream" : suggestedName.trim();
        baseName = baseName.replaceAll("(?i)\\.mpd$", "");
        String safeName = Core.sanitizeFilename(baseName, "mp4");
        if (safeName.toLowerCase(Locale.ROOT).endsWith(".mpd")) {
            safeName = safeName.substring(0, safeName.length() - 4) + ".mp4";
        }
        File target = uniqueFile(DownloadFiles.workingDir(context), safeName);
        String finalName = target.getName();
        long now = System.currentTimeMillis();

        DownloadItem item = new DownloadItem();
        item.gid = "dash:" + now;
        item.engine = DownloadItem.ENGINE_DASH;
        item.url = manifestUrl;
        item.filename = finalName;
        item.path = target.getAbsolutePath();
        item.mime = "video/mp4";
        item.kind = "video";
        item.referer = referer == null ? "" : referer;
        item.userAgent = userAgent == null ? "" : userAgent;
        item.streamId = videoId == null ? "" : videoId;
        item.status = DownloadItem.STATUS_ACTIVE;
        item.connections = 4;
        item.createdAt = now;
        item.updatedAt = now;
        long id = Core.upsertDownload(item.toJson());
        if (id <= 0) {
            callback.onResult(false, "", context.getString(R.string.download_failed));
            return;
        }
        item.id = id;

        DashDownloader.Task task = DashDownloader.download(manifestUrl, target, item.streamId,
                referer, userAgent, cookie, origin, new DashDownloader.ProgressListener() {
                    @Override
                    public void onProgress(long done, long estimatedTotal, long speed, int conns) {
                        long t = System.currentTimeMillis();
                        Long prev = lastDashSave.get(id);
                        if (prev != null && t - prev < 500) return;
                        lastDashSave.put(id, t);
                        item.done = done;
                        item.total = estimatedTotal;
                        item.speed = speed;
                        item.connections = conns;
                        if (!item.isPaused()) item.status = DownloadItem.STATUS_ACTIVE;
                        item.updatedAt = t;
                        Core.upsertDownload(item.toJson());
                        main.post(() -> {
                            notifyListeners();
                            updateNotificationSummary();
                        });
                    }

                    @Override
                    public void onComplete(File file, long totalBytes) {
                        dashTasks.remove(id);
                        lastDashSave.remove(id);
                        item.done = totalBytes;
                        item.total = totalBytes;
                        item.speed = 0;
                        item.connections = 0;
                        item.path = file.getAbsolutePath();
                        item.status = DownloadItem.STATUS_COMPLETE;
                        item.updatedAt = System.currentTimeMillis();
                        exportAndCleanWorkingCopy(item, file);
                        Core.upsertDownload(item.toJson());
                        main.post(() -> {
                            notifyListeners();
                            postResultNotification(item, true);
                        });
                    }

                    @Override
                    public void onError(String message) {
                        dashTasks.remove(id);
                        lastDashSave.remove(id);
                        item.status = DownloadItem.STATUS_ERROR;
                        item.speed = 0;
                        item.connections = 0;
                        item.error = message;
                        item.updatedAt = System.currentTimeMillis();
                        Core.upsertDownload(item.toJson());
                        main.post(() -> {
                            notifyListeners();
                            postResultNotification(item, false);
                        });
                    }
                });
        dashTasks.put(id, task);
        if (item.isFinished()) dashTasks.remove(id);
        ensurePolling();
        notifyListeners();
        callback.onResult(true, "DASH", finalName);
    }

    private long enqueueSystem(String url, String name, String mime, String referer,
                               String userAgent, String cookie, String origin) {
        DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
        String resolvedMime = DownloadFiles.guessMime(name, mime);
        if (!resolvedMime.isEmpty()) req.setMimeType(resolvedMime);
        if (userAgent != null && !userAgent.isEmpty()) req.addRequestHeader("User-Agent", userAgent);
        if (cookie != null && !cookie.isEmpty()) req.addRequestHeader("Cookie", cookie);
        if (referer != null && !referer.isEmpty()) req.addRequestHeader("Referer", referer);
        if (origin != null && !origin.isEmpty()) req.addRequestHeader("Origin", origin);
        req.setTitle(name);
        req.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        if (Build.VERSION.SDK_INT >= 29 && prefs.saveToPublicDownloads()) {
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
        } else {
            req.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name);
        }
        return context.getSystemService(DownloadManager.class).enqueue(req);
    }

    void pause(DownloadItem item) {
        io.execute(() -> {
            if (DownloadItem.ENGINE_ARIA2.equals(item.engine)) {
                try {
                    aria2.pause(item.gid);
                    item.status = DownloadItem.STATUS_PAUSED;
                    item.speed = 0;
                    item.connections = 0;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                } catch (Exception ignored) {
                }
            } else if (DownloadItem.ENGINE_HLS.equals(item.engine)) {
                HlsDownloader.Task task = hlsTasks.get(item.id);
                if (task != null) {
                    task.pause();
                    item.status = DownloadItem.STATUS_PAUSED;
                    item.speed = 0;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                }
            } else if (DownloadItem.ENGINE_DASH.equals(item.engine)) {
                DashDownloader.Task task = dashTasks.get(item.id);
                if (task != null) {
                    task.pause();
                    item.status = DownloadItem.STATUS_PAUSED;
                    item.speed = 0;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                }
            }
            main.post(this::notifyListeners);
        });
    }

    void resume(DownloadItem item) {
        io.execute(() -> {
            if (DownloadItem.ENGINE_ARIA2.equals(item.engine)) {
                try {
                    aria2.unpause(item.gid);
                    item.status = DownloadItem.STATUS_ACTIVE;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                } catch (Exception ignored) {
                }
            } else if (DownloadItem.ENGINE_HLS.equals(item.engine)) {
                HlsDownloader.Task task = hlsTasks.get(item.id);
                if (task != null) {
                    task.resume();
                    item.status = DownloadItem.STATUS_ACTIVE;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                }
            } else if (DownloadItem.ENGINE_DASH.equals(item.engine)) {
                DashDownloader.Task task = dashTasks.get(item.id);
                if (task != null) {
                    task.resume();
                    item.status = DownloadItem.STATUS_ACTIVE;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                }
            }
            main.post(() -> {
                ensurePolling();
                notifyListeners();
            });
        });
    }

    void retry(DownloadItem item, StartCallback callback) {
        if (DownloadItem.ENGINE_HLS.equals(item.engine)) {
            remove(item, false);
            enqueueHls(item.url, item.filename, item.referer, item.userAgent, "", callback);
        } else if (DownloadItem.ENGINE_DASH.equals(item.engine)) {
            remove(item, false);
            enqueueDash(item.url, item.filename, item.streamId, item.referer,
                    item.userAgent, "", callback);
        } else {
            remove(item, false);
            enqueue(item.url, item.filename, item.mime, item.kind,
                    item.referer, item.userAgent, null, "", callback);
        }
    }

    void remove(DownloadItem item, boolean deleteFile) {
        io.execute(() -> {
            if (DownloadItem.ENGINE_ARIA2.equals(item.engine)) {
                aria2.remove(item.gid);
            } else if (DownloadItem.ENGINE_HLS.equals(item.engine)) {
                HlsDownloader.Task task = hlsTasks.remove(item.id);
                if (task != null) task.cancel();
                lastHlsSave.remove(item.id);
            } else if (DownloadItem.ENGINE_DASH.equals(item.engine)) {
                DashDownloader.Task task = dashTasks.remove(item.id);
                if (task != null) task.cancel();
                lastDashSave.remove(item.id);
            } else if (DownloadItem.ENGINE_DM.equals(item.engine) && item.gid.startsWith("dm:")) {
                try {
                    long dmId = Long.parseLong(item.gid.substring(3));
                    context.getSystemService(DownloadManager.class).remove(dmId);
                } catch (Exception ignored) {
                }
            }
            if (deleteFile) {
                deleteItemFiles(item);
            }
            Core.removeDownload(item.id);
            main.post(this::notifyListeners);
        });
    }

    void clearFinished() {
        io.execute(() -> {
            Core.clearFinishedDownloads();
            main.post(this::notifyListeners);
        });
    }

    private void deleteItemFiles(DownloadItem item) {
        // Pengguna menghapus item beserta berkasnya: segmen sementara
        // HLS/DASH ikut dibuang, tidak ditinggal jadi sampah yatim.
        deleteRecursive(tempDirFor(item));
        if (item.path != null && !item.path.isEmpty()) {
            try {
                File f = new File(item.path);
                if (f.isFile()) f.delete();
                File aria2Ctrl = new File(item.path + ".aria2");
                if (aria2Ctrl.isFile()) aria2Ctrl.delete();
            } catch (Exception ignored) {
            }
        }
        if (item.contentUri != null && !item.contentUri.isEmpty()) {
            try {
                context.getContentResolver().delete(Uri.parse(item.contentUri), null, null);
            } catch (Exception ignored) {
            }
        }
    }

    void openFile(MainActivity activity, DownloadItem item) {
        Uri uri = null;
        if (item.contentUri != null && !item.contentUri.isEmpty()) {
            uri = Uri.parse(item.contentUri);
        } else if (item.path != null && !item.path.isEmpty()) {
            File file = new File(item.path);
            if (file.isFile()) {
                uri = DownloadFiles.providerUri(file);
            }
        }
        if (uri == null) {
            activity.snack.show(activity.getString(R.string.download_failed));
            return;
        }
        String mime = DownloadFiles.guessMime(item.filename, item.mime);
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            activity.startActivity(view);
        } catch (ActivityNotFoundException error) {
            activity.snack.show(activity.getString(R.string.dl_no_app));
        }
    }

    void probeMediaSize(MediaItem item, ProbeCallback callback) {
        if (item == null || item.isBlob() || !Ui.isWeb(item.url)) return;
        probes.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(item.url).openConnection();
                conn.setRequestMethod("HEAD");
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                if (!item.pageUrl.isEmpty()) conn.setRequestProperty("Referer", item.pageUrl);
                if (!item.userAgent.isEmpty()) conn.setRequestProperty("User-Agent", item.userAgent);
                String cookie = CookieManager.getInstance().getCookie(item.url);
                if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                long length = conn.getContentLengthLong();
                String mime = conn.getContentType();
                String disp = conn.getHeaderField("Content-Disposition");
                String guessed = (disp != null && !disp.isEmpty())
                        ? URLUtil.guessFileName(item.url, disp, mime) : "";
                main.post(() -> callback.onDone(length, mime == null ? "" : mime, guessed));
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void ensurePolling() {
        if (polling) return;
        polling = true;
        main.postDelayed(pollTick, POLL_MS);
    }

    private boolean syncActiveDownloads() {
        List<DownloadItem> items = list();
        boolean anyActive = false;
        DownloadManager dm = context.getSystemService(DownloadManager.class);

        for (DownloadItem item : items) {
            if (item.isFinished()) continue;
            if (DownloadItem.ENGINE_HLS.equals(item.engine)) {
                if (hlsTasks.containsKey(item.id)) {
                    if (item.isActive()) anyActive = true;
                } else if (item.isActive()) {
                    // Proses sempat berhenti sebelum HLS selesai.
                    item.status = DownloadItem.STATUS_ERROR;
                    item.error = "Terhenti saat aplikasi ditutup";
                    item.speed = 0;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                }
                continue;
            }
            if (DownloadItem.ENGINE_DASH.equals(item.engine)) {
                if (dashTasks.containsKey(item.id)) {
                    if (item.isActive()) anyActive = true;
                } else if (item.isActive()) {
                    item.status = DownloadItem.STATUS_ERROR;
                    item.error = "Terhenti saat aplikasi ditutup";
                    item.speed = 0;
                    item.updatedAt = System.currentTimeMillis();
                    Core.upsertDownload(item.toJson());
                }
                continue;
            }
            if (DownloadItem.ENGINE_ARIA2.equals(item.engine)) {
                try {
                    Aria2Engine.Status st = aria2.tellStatus(item.gid);
                    // Jika metadata magnet selesai, ikuti GID berkas sebenarnya.
                    if (!st.followedBy.isEmpty()) {
                        item.gid = st.followedBy;
                        st = aria2.tellStatus(item.gid);
                    }
                    boolean wasComplete = item.isComplete();
                    item.total = st.totalLength;
                    item.done = st.completedLength;
                    item.speed = st.downloadSpeed;
                    item.connections = st.connections;
                    if (!st.filePath.isEmpty()) {
                        item.path = st.filePath;
                        String base = new File(st.filePath).getName();
                        if (!base.isEmpty()) item.filename = base;
                    }
                    item.updatedAt = System.currentTimeMillis();
                    switch (st.status) {
                        case "active":
                            item.status = DownloadItem.STATUS_ACTIVE;
                            anyActive = true;
                            break;
                        case "waiting":
                            item.status = DownloadItem.STATUS_QUEUED;
                            anyActive = true;
                            break;
                        case "paused":
                            item.status = DownloadItem.STATUS_PAUSED;
                            item.speed = 0;
                            break;
                        case "complete":
                            item.status = DownloadItem.STATUS_COMPLETE;
                            item.speed = 0;
                            item.connections = 0;
                            if (!wasComplete && aria2.isUsingLocal()
                                    && !item.path.isEmpty()) {
                                exportAndCleanWorkingCopy(item, new File(item.path));
                            }
                            if (!wasComplete) postResultNotification(item, true);
                            break;
                        case "error":
                        case "removed":
                            item.status = DownloadItem.STATUS_ERROR;
                            item.speed = 0;
                            item.connections = 0;
                            item.error = st.errorMessage.isEmpty() ? st.status : st.errorMessage;
                            postResultNotification(item, false);
                            break;
                        default:
                            break;
                    }
                    Core.upsertDownload(item.toJson());
                } catch (Exception error) {
                    String msg = error.getMessage() == null ? "" : error.getMessage();
                    if (msg.toLowerCase(Locale.ROOT).contains("not found")) {
                        item.status = DownloadItem.STATUS_ERROR;
                        item.speed = 0;
                        item.connections = 0;
                        item.error = "Sesi aria2c tidak ditemukan";
                        item.updatedAt = System.currentTimeMillis();
                        Core.upsertDownload(item.toJson());
                    } else if (item.isActive()) {
                        anyActive = true;
                    }
                }
                continue;
            }
            if (DownloadItem.ENGINE_DM.equals(item.engine) && item.gid.startsWith("dm:")) {
                try {
                    long dmId = Long.parseLong(item.gid.substring(3));
                    try (Cursor cursor = dm.query(new DownloadManager.Query().setFilterById(dmId))) {
                        if (cursor == null || !cursor.moveToFirst()) {
                            item.status = DownloadItem.STATUS_ERROR;
                            item.error = "Dihapus dari DownloadManager";
                            Core.upsertDownload(item.toJson());
                            continue;
                        }
                        int statusCol = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS);
                        int soFarCol = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
                        int totalCol = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
                        int uriCol = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
                        int status = statusCol >= 0 ? cursor.getInt(statusCol) : 0;
                        item.done = soFarCol >= 0 ? Math.max(0, cursor.getLong(soFarCol)) : item.done;
                        item.total = totalCol >= 0 ? Math.max(0, cursor.getLong(totalCol)) : item.total;
                        if (uriCol >= 0) {
                            String localUri = cursor.getString(uriCol);
                            if (localUri != null && !localUri.isEmpty()) {
                                if (localUri.startsWith("file://")) {
                                    item.path = Uri.parse(localUri).getPath();
                                } else {
                                    item.contentUri = localUri;
                                }
                            }
                        }
                        item.updatedAt = System.currentTimeMillis();
                        if (status == DownloadManager.STATUS_RUNNING) {
                            item.status = DownloadItem.STATUS_ACTIVE;
                            anyActive = true;
                        } else if (status == DownloadManager.STATUS_PENDING) {
                            item.status = DownloadItem.STATUS_QUEUED;
                            anyActive = true;
                        } else if (status == DownloadManager.STATUS_PAUSED) {
                            item.status = DownloadItem.STATUS_PAUSED;
                        } else if (status == DownloadManager.STATUS_SUCCESSFUL) {
                            item.status = DownloadItem.STATUS_COMPLETE;
                            item.speed = 0;
                        } else if (status == DownloadManager.STATUS_FAILED) {
                            item.status = DownloadItem.STATUS_ERROR;
                            item.error = "DownloadManager gagal";
                            item.speed = 0;
                        }
                        Core.upsertDownload(item.toJson());
                    }
                } catch (Exception ignored) {
                }
            }
        }
        if (anyActive) updateNotificationSummary();
        else cancelNotificationSummary();
        return anyActive;
    }

    private void updateWakeLock(boolean need) {
        try {
            if (need) {
                if (wakeLock == null) {
                    PowerManager pm = context.getSystemService(PowerManager.class);
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ember:downloads");
                    wakeLock.setReferenceCounted(false);
                }
                if (!wakeLock.isHeld()) wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            } else if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, context.getString(R.string.dl_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification.Builder notifBuilder() {
        if (Build.VERSION.SDK_INT >= 26) {
            return new Notification.Builder(context, CHANNEL_ID);
        }
        return new Notification.Builder(context);
    }

    private PendingIntent openDownloadsIntent() {
        Intent intent = new Intent(context, MainActivity.class)
                .setAction(MainActivity.ACTION_OPEN_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(context, 42, intent, flags);
    }

    private void updateNotificationSummary() {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        int active = 0;
        long totalSpeed = 0;
        String first = "";
        for (DownloadItem item : list()) {
            if (!item.isActive()) continue;
            if (item.engine.equals(DownloadItem.ENGINE_DM)) continue;
            active++;
            totalSpeed += item.speed;
            if (first.isEmpty()) first = item.filename;
        }
        if (active == 0) {
            nm.cancel(NOTIF_SUMMARY_ID);
            return;
        }
        String title = active == 1 ? first : context.getString(R.string.downloads_active_count, active);
        String text = totalSpeed > 0 ? MediaItem.formatBytes(totalSpeed) + "/s"
                : context.getString(R.string.dl_status_active);
        try {
            Notification notif = notifBuilder()
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(openDownloadsIntent())
                    .build();
            nm.notify(NOTIF_SUMMARY_ID, notif);
        } catch (SecurityException ignored) {
        }
    }

    private void cancelNotificationSummary() {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_SUMMARY_ID);
    }

    private void postResultNotification(DownloadItem item, boolean ok) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            Notification notif = notifBuilder()
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(context.getString(
                            ok ? R.string.dl_completed_title : R.string.dl_failed_title))
                    .setContentText(item.filename)
                    .setAutoCancel(true)
                    .setContentIntent(openDownloadsIntent())
                    .build();
            nm.notify((int) (8000 + (item.id % 1000)), notif);
        } catch (SecurityException ignored) {
        }
    }

    private static File uniqueFile(File dir, String name) {
        File candidate = new File(dir, name);
        if (!candidate.exists()) return candidate;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            candidate = new File(dir, stem + " (" + i + ")" + ext);
            if (!candidate.exists()) return candidate;
        }
        return new File(dir, stem + "-" + System.currentTimeMillis() + ext);
    }

    private static String extensionFromMimeOrKind(String mime, String kind) {
        if (mime != null && !mime.isEmpty()) {
            String lower = mime.toLowerCase(Locale.ROOT);
            if (lower.contains("mp4")) return "video".equals(kind) ? "mp4" : "m4a";
            if (lower.contains("webm")) return "audio".equals(kind) ? "weba" : "webm";
            if (lower.contains("mpegurl")) return "m3u8";
            if (lower.contains("dash")) return "mpd";
            if (lower.contains("mpeg")) return "mp3";
            if (lower.contains("ogg")) return "ogg";
            if (lower.contains("flac")) return "flac";
            if (lower.contains("matroska")) return "mkv";
        }
        return "";
    }

    private static String extractMagnetName(String magnet) {
        try {
            String dn = Uri.parse(magnet).getQueryParameter("dn");
            if (dn != null && !dn.trim().isEmpty()) return dn.trim();
        } catch (Exception ignored) {
        }
        return "magnet-download";
    }
}
