package com.example.ember;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pengunduh stream HLS (.m3u8) ringan dalam Java murni:
 * mendukung daftar kualitas (master playlist), segmen paralel, init-map fMP4,
 * jeda/lanjut/batal, serta deteksi stream terenkripsi.
 */
final class HlsDownloader {
    private static final int TIMEOUT_MS = 20000;
    private static final int CONCURRENCY = 4;
    private static final int MAX_RETRIES = 6;

    private static final Pattern ATTR_RES = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern ATTR_BW = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern ATTR_NAME = Pattern.compile("NAME=\"([^\"]+)\"");
    private static final Pattern ATTR_URI = Pattern.compile("URI=\"([^\"]+)\"");

    static final class Variant {
        final String url;
        final int width;
        final int height;
        final long bandwidth;
        final String name;

        Variant(String url, int width, int height, long bandwidth, String name) {
            this.url = url;
            this.width = width;
            this.height = height;
            this.bandwidth = bandwidth;
            this.name = name == null ? "" : name;
        }

        String label() {
            StringBuilder out = new StringBuilder();
            if (height > 0) out.append(height).append("p");
            else if (!name.isEmpty()) out.append(name);
            else out.append("Stream");
            if (bandwidth > 0) {
                if (out.length() > 0) out.append(" • ");
                double mbps = bandwidth / 1_000_000.0;
                if (mbps >= 1.0) out.append(String.format(Locale.ROOT, "%.1f Mbps", mbps));
                else out.append(bandwidth / 1000).append(" kbps");
            }
            return out.toString();
        }
    }

    static final class Playlist {
        final List<Variant> variants;
        final List<String> segments;
        final String initMapUrl;
        final boolean encrypted;

        Playlist(List<Variant> variants, List<String> segments, String initMapUrl, boolean encrypted) {
            this.variants = variants;
            this.segments = segments;
            this.initMapUrl = initMapUrl;
            this.encrypted = encrypted;
        }

        boolean isMaster() {
            return !variants.isEmpty();
        }
    }

    interface ProgressListener {
        void onProgress(long doneBytes, long estimatedTotal, long speedBytesPerSec, int connections);
        void onComplete(File outputFile, long totalBytes);
        void onError(String message);
    }

    static final class Task {
        final AtomicBoolean paused = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile Thread runner;

        void pause() {
            paused.set(true);
        }

        void resume() {
            paused.set(false);
            Thread t = runner;
            if (t != null) t.interrupt();
        }

        void cancel() {
            cancelled.set(true);
            paused.set(false);
            Thread t = runner;
            if (t != null) t.interrupt();
        }
    }

    private HlsDownloader() {
    }

    static Playlist parsePlaylist(String url, String referer, String userAgent,
                                  String cookie, String origin) throws IOException {
        String text = fetchText(url, referer, userAgent, cookie, origin);
        String[] lines = text.split("\\r?\\n");
        List<Variant> variants = new ArrayList<>();
        List<String> segments = new ArrayList<>();
        String initMap = null;
        boolean encrypted = false;

        int pendingW = 0;
        int pendingH = 0;
        long pendingBw = 0;
        String pendingName = "";
        boolean expectVariant = false;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-KEY:")) {
                if (!line.contains("METHOD=NONE")) encrypted = true;
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Matcher m = ATTR_URI.matcher(line);
                if (m.find()) initMap = resolveUrl(url, m.group(1));
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingW = 0;
                pendingH = 0;
                pendingBw = 0;
                pendingName = "";
                Matcher r = ATTR_RES.matcher(line);
                if (r.find()) {
                    pendingW = parseIntSafe(r.group(1));
                    pendingH = parseIntSafe(r.group(2));
                }
                Matcher b = ATTR_BW.matcher(line);
                if (b.find()) pendingBw = parseLongSafe(b.group(1));
                Matcher n = ATTR_NAME.matcher(line);
                if (n.find()) pendingName = n.group(1);
                expectVariant = true;
            } else if (line.startsWith("#")) {
                continue;
            } else {
                String resolved = resolveUrl(url, line);
                if (expectVariant) {
                    variants.add(new Variant(resolved, pendingW, pendingH, pendingBw, pendingName));
                    expectVariant = false;
                } else {
                    segments.add(resolved);
                }
            }
        }
        variants.sort((a, b) -> {
            if (b.height != a.height) return Integer.compare(b.height, a.height);
            return Long.compare(b.bandwidth, a.bandwidth);
        });
        return new Playlist(variants, segments, initMap, encrypted);
    }

    static Task download(String playlistUrl, File targetFile, String referer, String userAgent,
                         String cookie, String origin, ProgressListener listener) {
        Task task = new Task();
        Thread runner = new Thread(() -> runTask(task, playlistUrl, targetFile,
                referer, userAgent, cookie, origin, listener), "ember-hls");
        task.runner = runner;
        runner.setDaemon(true);
        runner.start();
        return task;
    }

    private static void runTask(Task task, String playlistUrl, File targetFile,
                                String referer, String userAgent, String cookie, String origin,
                                ProgressListener listener) {
        String key = Integer.toHexString((playlistUrl + "|" + targetFile.getName()).hashCode());
        File tempDir = new File(targetFile.getParentFile(), ".hls-" + key);
        ExecutorService pool = null;
        try {
            Playlist playlist = parsePlaylist(playlistUrl, referer, userAgent, cookie, origin);
            if (playlist.isMaster()) {
                Variant best = playlist.variants.get(0);
                playlist = parsePlaylist(best.url, referer, userAgent, cookie, origin);
            }
            if (playlist.encrypted) {
                listener.onError("Stream terenkripsi (DRM/AES)");
                return;
            }
            if (playlist.segments.isEmpty()) {
                listener.onError("Playlist tidak berisi segmen video");
                return;
            }
            if (!tempDir.mkdirs() && !tempDir.isDirectory()) {
                throw new IOException("Gagal membuat folder sementara");
            }

            List<String> allUrls = new ArrayList<>();
            if (playlist.initMapUrl != null) allUrls.add(playlist.initMapUrl);
            allUrls.addAll(playlist.segments);

            int totalCount = allUrls.size();
            File[] parts = new File[totalCount];
            AtomicLong doneBytes = new AtomicLong(0);
            AtomicInteger doneCount = new AtomicInteger(0);
            AtomicInteger activeConns = new AtomicInteger(0);
            AtomicLong speedWindowBytes = new AtomicLong(0);
            long[] lastTick = {System.currentTimeMillis()};
            long[] currentSpeed = {0};

            pool = Executors.newFixedThreadPool(CONCURRENCY);
            List<Future<Void>> futures = new ArrayList<>(totalCount);
            for (int i = 0; i < totalCount; i++) {
                final String segUrl = allUrls.get(i);
                final File part = new File(tempDir, String.format(Locale.ROOT, "seg_%06d.part", i));
                parts[i] = part;
                futures.add(pool.submit(() -> {
                    waitIfPaused(task);
                    if (task.cancelled.get()) return null;
                    activeConns.incrementAndGet();
                    try {
                        if (part.isFile() && part.length() > 0) {
                            long have = part.length();
                            doneBytes.addAndGet(have);
                            int finished0 = doneCount.incrementAndGet();
                            long total0 = doneBytes.get();
                            long est0 = total0 * totalCount / Math.max(1, finished0);
                            listener.onProgress(total0, Math.max(est0, total0), 0, activeConns.get());
                            return null;
                        }
                        downloadSegmentWithRetry(task, segUrl, part, referer, userAgent, cookie,
                                origin, delta -> {
                                    long total = doneBytes.addAndGet(delta);
                                    long win = speedWindowBytes.addAndGet(delta);
                                    long speedSnapshot = -1;
                                    synchronized (lastTick) {
                                        long now = System.currentTimeMillis();
                                        long elapsed = now - lastTick[0];
                                        if (elapsed >= 500) {
                                            currentSpeed[0] = Math.max(0, win * 1000L / Math.max(1, elapsed));
                                            speedWindowBytes.set(0);
                                            lastTick[0] = now;
                                            speedSnapshot = currentSpeed[0];
                                        }
                                    }
                                    if (speedSnapshot >= 0) {
                                        int finished = Math.max(1, doneCount.get());
                                        long est = total * totalCount / finished;
                                        listener.onProgress(total, Math.max(est, total),
                                                speedSnapshot, activeConns.get());
                                    }
                                });
                        int finished = doneCount.incrementAndGet();
                        long total = doneBytes.get();
                        long est = total * totalCount / Math.max(1, finished);
                        long speedSnapshot;
                        synchronized (lastTick) {
                            speedSnapshot = currentSpeed[0];
                        }
                        listener.onProgress(total, Math.max(est, total),
                                speedSnapshot, activeConns.get());
                    } finally {
                        activeConns.decrementAndGet();
                    }
                    return null;
                }));
            }

            for (Future<Void> future : futures) {
                if (task.cancelled.get()) break;
                future.get();
            }
            pool.shutdownNow();
            pool = null;

            if (task.cancelled.get()) return;

            File parent = targetFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            long written = 0;
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(targetFile), 64 * 1024)) {
                byte[] buf = new byte[64 * 1024];
                for (File part : parts) {
                    if (part == null || !part.isFile()) continue;
                    try (InputStream in = new FileInputStream(part)) {
                        int read;
                        while ((read = in.read(buf)) >= 0) {
                            out.write(buf, 0, read);
                            written += read;
                        }
                    }
                }
                out.flush();
            }
            deleteRecursive(tempDir);
            listener.onComplete(targetFile, written);
        } catch (Exception error) {
            if (!task.cancelled.get()) {
                listener.onError(error.getMessage() == null ? "Gagal mengunduh HLS" : error.getMessage());
            }
        } finally {
            if (pool != null) pool.shutdownNow();
            // Folder segmen dipertahankan saat gagal agar coba lagi lanjut,
            // bukan mengulang dari awal. Dihapus hanya saat selesai.
            if (task.cancelled.get()) deleteRecursive(tempDir);
        }
    }

    private interface ByteSink {
        void onBytes(long delta);
    }

    private static void waitIfPaused(Task task) {
        while (task.paused.get() && !task.cancelled.get()) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException ignored) {
                // Bangun saat resume/cancel dipanggil.
            }
        }
    }

    private static void downloadSegmentWithRetry(Task task, String url, File dest,
                                                 String referer, String userAgent, String cookie,
                                                 String origin, ByteSink sink) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            waitIfPaused(task);
            if (task.cancelled.get()) return;
            HttpURLConnection conn = null;
            long written = 0;
            try {
                conn = open(url, referer, userAgent, cookie, origin);
                int code = conn.getResponseCode();
                if (code >= 400) throw new IOException("HTTP " + code);
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 32 * 1024)) {
                    byte[] buf = new byte[32 * 1024];
                    int read;
                    while ((read = in.read(buf)) >= 0) {
                        if (task.cancelled.get()) return;
                        out.write(buf, 0, read);
                        written += read;
                        sink.onBytes(read);
                    }
                }
                return;
            } catch (IOException error) {
                last = error;
                if (written > 0) sink.onBytes(-written);
                dest.delete();
                if (attempt + 1 < MAX_RETRIES) {
                    try {
                        Thread.sleep(1000L * (attempt + 1));
                    } catch (InterruptedException ignored) {
                    }
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw last != null ? last : new IOException("Segmen gagal");
    }

    private static String fetchText(String url, String referer, String userAgent,
                                    String cookie, String origin) throws IOException {
        HttpURLConnection conn = open(url, referer, userAgent, cookie, origin);
        try {
            int code = conn.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                    if (out.length() > 4 * 1024 * 1024) break;
                }
            }
            return out.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String referer, String userAgent,
                                          String cookie, String origin) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        if (referer != null && !referer.isEmpty()) conn.setRequestProperty("Referer", referer);
        if (userAgent != null && !userAgent.isEmpty()) conn.setRequestProperty("User-Agent", userAgent);
        if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
        if (origin != null && !origin.isEmpty()) conn.setRequestProperty("Origin", origin);
        return conn;
    }

    static String resolveUrl(String base, String relative) {
        try {
            return URI.create(base).resolve(relative.trim()).toString();
        } catch (Exception ignored) {
            return relative.trim();
        }
    }

    private static int parseIntSafe(String value) {
        try {
            return Integer.parseInt(value);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static long parseLongSafe(String value) {
        try {
            return Long.parseLong(value);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        file.delete();
    }

    static List<Variant> emptyVariants() {
        return Collections.emptyList();
    }
}
