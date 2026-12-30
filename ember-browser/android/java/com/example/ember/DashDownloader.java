package com.example.ember;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class DashDownloader {
    private static final int TIMEOUT_MS = 20000;
    private static final int CONCURRENCY = 4;
    private static final int MAX_RETRIES = 6;
    private static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;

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
            Thread thread = runner;
            if (thread != null) thread.interrupt();
        }

        void cancel() {
            cancelled.set(true);
            paused.set(false);
            Thread thread = runner;
            if (thread != null) thread.interrupt();
        }
    }

    private static final class FetchedText {
        final String text;
        final String finalUrl;

        FetchedText(String text, String finalUrl) {
            this.text = text;
            this.finalUrl = finalUrl;
        }
    }

    private static final class Track {
        final DashManifest.Representation representation;
        final String prefix;

        Track(DashManifest.Representation representation, String prefix) {
            this.representation = representation;
            this.prefix = prefix;
        }
    }

    private static final class Progress {
        final ProgressListener listener;
        final int totalCount;
        final AtomicLong doneBytes = new AtomicLong();
        final AtomicInteger doneCount = new AtomicInteger();
        final AtomicInteger activeConnections = new AtomicInteger();
        final AtomicLong speedWindowBytes = new AtomicLong();
        final long[] lastTick = {System.currentTimeMillis()};
        final long[] currentSpeed = {0};

        Progress(ProgressListener listener, int totalCount) {
            this.listener = listener;
            this.totalCount = Math.max(1, totalCount);
        }

        void delta(long delta) {
            long total = doneBytes.addAndGet(delta);
            long window = speedWindowBytes.addAndGet(delta);
            long speedSnapshot = -1;
            synchronized (lastTick) {
                long now = System.currentTimeMillis();
                long elapsed = now - lastTick[0];
                if (elapsed >= 500) {
                    currentSpeed[0] = Math.max(0, window * 1000L / Math.max(1, elapsed));
                    speedWindowBytes.set(0);
                    lastTick[0] = now;
                    speedSnapshot = currentSpeed[0];
                }
            }
            if (speedSnapshot >= 0) emit(total, speedSnapshot);
        }

        void existing(long bytes) {
            doneBytes.addAndGet(bytes);
            partDone();
        }

        void partDone() {
            doneCount.incrementAndGet();
            long speed;
            synchronized (lastTick) {
                speed = currentSpeed[0];
            }
            emit(doneBytes.get(), speed);
        }

        private void emit(long total, long speed) {
            int finished = Math.max(1, doneCount.get());
            long estimated = total * totalCount / finished;
            listener.onProgress(total, Math.max(estimated, total), speed,
                    activeConnections.get());
        }
    }

    private DashDownloader() {
    }

    static DashManifest.Manifest parseManifest(String url, String referer, String userAgent,
                                               String cookie, String origin) throws IOException {
        FetchedText fetched = fetchText(url, referer, userAgent, cookie, origin);
        return DashManifest.parse(fetched.text, fetched.finalUrl);
    }

    static Task download(String manifestUrl, File targetFile, String videoId,
                         String referer, String userAgent, String cookie, String origin,
                         ProgressListener listener) {
        Task task = new Task();
        Thread runner = new Thread(() -> runTask(task, manifestUrl, targetFile, videoId,
                referer, userAgent, cookie, origin, listener), "ember-dash");
        task.runner = runner;
        runner.setDaemon(true);
        runner.start();
        return task;
    }

    private static void runTask(Task task, String manifestUrl, File targetFile, String videoId,
                                String referer, String userAgent, String cookie, String origin,
                                ProgressListener listener) {
        String key = Integer.toHexString((manifestUrl + "|" + videoId + "|"
                + targetFile.getName()).hashCode());
        File tempDir = new File(targetFile.getParentFile(), ".dash-" + key);
        try {
            DashManifest.Manifest manifest = parseManifest(manifestUrl, referer, userAgent,
                    cookie, origin);
            DashManifest.Selection selection = manifest.select(videoId);
            List<Track> tracks = new ArrayList<>();
            if (selection.video != null) {
                requireMp4(selection.video);
                tracks.add(new Track(selection.video, "video"));
            }
            if (selection.audio != null) {
                requireMp4(selection.audio);
                tracks.add(new Track(selection.audio, "audio"));
            }
            int totalCount = 0;
            for (Track track : tracks) {
                totalCount += track.representation.segments.size();
                if (track.representation.initialization != null) totalCount++;
            }
            if (!tempDir.mkdirs() && !tempDir.isDirectory()) {
                throw new IOException("Gagal membuat folder sementara");
            }

            Progress progress = new Progress(listener, totalCount);
            List<File> sources = new ArrayList<>();
            for (Track track : tracks) {
                if (task.cancelled.get()) return;
                sources.add(downloadRepresentation(task, track, tempDir, referer, userAgent,
                        cookie, origin, progress));
            }
            if (task.cancelled.get()) return;
            waitIfPaused(task);
            muxSources(sources, targetFile, task);
            if (task.cancelled.get()) return;
            deleteRecursive(tempDir);
            listener.onComplete(targetFile, targetFile.length());
        } catch (Exception error) {
            if (!task.cancelled.get()) {
                Throwable cause = error;
                if (error instanceof ExecutionException && error.getCause() != null) {
                    cause = error.getCause();
                }
                String message = cause.getMessage();
                listener.onError(message == null || message.trim().isEmpty()
                        ? "Gagal mengunduh DASH" : message);
            }
        } finally {
            if (task.cancelled.get()) deleteRecursive(tempDir);
        }
    }

    private static void requireMp4(DashManifest.Representation representation) throws IOException {
        if (!representation.isMp4()) {
            throw new IOException("DASH WebM/codec ini belum didukung; pilih representasi MP4");
        }
    }

    private static File downloadRepresentation(Task task, Track track, File tempDir,
                                               String referer, String userAgent, String cookie,
                                               String origin, Progress progress) throws Exception {
        DashManifest.Representation representation = track.representation;
        List<DashManifest.Segment> all = new ArrayList<>();
        if (representation.initialization != null) all.add(representation.initialization);
        all.addAll(representation.segments);
        File[] parts = new File[all.size()];
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        List<Future<Void>> futures = new ArrayList<>(all.size());
        try {
            for (int i = 0; i < all.size(); i++) {
                DashManifest.Segment segment = all.get(i);
                File part = new File(tempDir, String.format(Locale.ROOT,
                        "%s_%06d.part", track.prefix, i));
                parts[i] = part;
                futures.add(pool.submit(() -> {
                    waitIfPaused(task);
                    if (task.cancelled.get()) return null;
                    progress.activeConnections.incrementAndGet();
                    try {
                        if (part.isFile() && part.length() > 0) {
                            progress.existing(part.length());
                            return null;
                        }
                        downloadSegmentWithRetry(task, segment, part, referer, userAgent,
                                cookie, origin, progress);
                        if (!task.cancelled.get()) progress.partDone();
                    } finally {
                        progress.activeConnections.decrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<Void> future : futures) {
                if (task.cancelled.get()) break;
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        if (task.cancelled.get()) return new File(tempDir, track.prefix + "-source.mp4");
        File source = new File(tempDir, track.prefix + "-source.mp4");
        combine(parts, source, task);
        return source;
    }

    private static void combine(File[] parts, File target, Task task) throws IOException {
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 64 * 1024)) {
            byte[] buffer = new byte[64 * 1024];
            for (File part : parts) {
                waitIfPaused(task);
                if (task.cancelled.get()) return;
                if (part == null || !part.isFile()) throw new IOException("Segmen DASH belum lengkap");
                try (InputStream in = new FileInputStream(part)) {
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        if (task.cancelled.get()) return;
                        out.write(buffer, 0, read);
                    }
                }
            }
            out.flush();
        }
    }

    private static void muxSources(List<File> sources, File target, Task task) throws IOException {
        File muxing = new File(target.getAbsolutePath() + ".muxing");
        if (muxing.exists() && !muxing.delete()) throw new IOException("Berkas sementara terkunci");
        List<SourceState> states = new ArrayList<>();
        MediaMuxer muxer = null;
        boolean started = false;
        boolean completed = false;
        try {
            muxer = new MediaMuxer(muxing.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean separateTracks = sources.size() == 2;
            for (int i = 0; i < sources.size(); i++) {
                MediaExtractor extractor = new MediaExtractor();
                SourceState state = new SourceState(extractor);
                states.add(state);
                extractor.setDataSource(sources.get(i).getAbsolutePath());
                String wanted = separateTracks ? (i == 0 ? "video/" : "audio/") : "";
                for (int track = 0; track < extractor.getTrackCount(); track++) {
                    MediaFormat format = extractor.getTrackFormat(track);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime == null || (!mime.startsWith("video/") && !mime.startsWith("audio/"))) {
                        continue;
                    }
                    if (!wanted.isEmpty() && !mime.startsWith(wanted)) continue;
                    int muxTrack;
                    try {
                        muxTrack = muxer.addTrack(format);
                    } catch (Exception error) {
                        throw new IOException("Codec DASH tidak didukung MediaMuxer Android", error);
                    }
                    state.tracks.put(track, muxTrack);
                    extractor.selectTrack(track);
                    if (mime.startsWith("video/") && format.containsKey(MediaFormat.KEY_ROTATION)) {
                        muxer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION));
                    }
                }
                if (state.tracks.isEmpty()) throw new IOException("Trek media DASH tidak ditemukan");
                state.update();
            }
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocateDirect(1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                waitIfPaused(task);
                if (task.cancelled.get()) return;
                SourceState next = null;
                for (SourceState state : states) {
                    if (state.eos) continue;
                    if (next == null || state.sampleTime < next.sampleTime) next = state;
                }
                if (next == null) break;
                buffer.clear();
                int size = next.extractor.readSampleData(buffer, 0);
                if (size < 0) {
                    next.update();
                    continue;
                }
                if (size > buffer.capacity()) {
                    if (size > 64 * 1024 * 1024) throw new IOException("Sampel media terlalu besar");
                    buffer = ByteBuffer.allocateDirect(size);
                    continue;
                }
                Integer outputTrack = next.tracks.get(next.sampleTrack);
                if (outputTrack == null) throw new IOException("Trek keluaran tidak valid");
                info.set(0, size, next.sampleTime, next.extractor.getSampleFlags());
                muxer.writeSampleData(outputTrack, buffer, info);
                next.extractor.advance();
                next.update();
            }
            muxer.stop();
            started = false;
            muxer.release();
            muxer = null;
            if (target.exists() && !target.delete()) throw new IOException("Berkas tujuan terkunci");
            if (!muxing.renameTo(target)) throw new IOException("Gagal menyimpan MP4");
            completed = true;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Gagal menggabungkan audio/video DASH", error);
        } finally {
            if (muxer != null) {
                if (started) {
                    try {
                        muxer.stop();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
            for (SourceState state : states) state.extractor.release();
            if (!completed) muxing.delete();
        }
    }

    private static final class SourceState {
        final MediaExtractor extractor;
        final Map<Integer, Integer> tracks = new HashMap<>();
        int sampleTrack = -1;
        long sampleTime;
        boolean eos;

        SourceState(MediaExtractor extractor) {
            this.extractor = extractor;
        }

        void update() {
            sampleTrack = extractor.getSampleTrackIndex();
            eos = sampleTrack < 0;
            sampleTime = eos ? Long.MAX_VALUE : extractor.getSampleTime();
        }
    }

    private static void downloadSegmentWithRetry(Task task, DashManifest.Segment segment,
                                                 File dest, String referer, String userAgent,
                                                 String cookie, String origin, Progress progress)
            throws IOException {
        IOException last = null;
        File downloading = new File(dest.getAbsolutePath() + ".downloading");
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            waitIfPaused(task);
            if (task.cancelled.get()) return;
            HttpURLConnection connection = null;
            long written = 0;
            try {
                connection = open(segment.url, referer, userAgent, cookie, origin, segment.range);
                int code = connection.getResponseCode();
                if (code >= 400) throw new IOException("HTTP " + code);
                if (!segment.range.isEmpty() && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("Server tidak mendukung byte-range DASH");
                }
                try (InputStream in = connection.getInputStream();
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(downloading),
                             32 * 1024)) {
                    byte[] buffer = new byte[32 * 1024];
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        waitIfPaused(task);
                        if (task.cancelled.get()) return;
                        out.write(buffer, 0, read);
                        written += read;
                        progress.delta(read);
                    }
                }
                if (!downloading.renameTo(dest)) throw new IOException("Gagal menyimpan segmen DASH");
                return;
            } catch (IOException error) {
                last = error;
                if (written > 0) progress.delta(-written);
                downloading.delete();
                if (task.cancelled.get()) return;
                if (attempt + 1 < MAX_RETRIES) {
                    try {
                        Thread.sleep(1000L * (attempt + 1));
                    } catch (InterruptedException ignored) {
                    }
                }
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        throw last != null ? last : new IOException("Segmen DASH gagal");
    }

    private static FetchedText fetchText(String url, String referer, String userAgent,
                                         String cookie, String origin) throws IOException {
        HttpURLConnection connection = open(url, referer, userAgent, cookie, origin, "");
        try {
            int code = connection.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (out.size() + read > MAX_MANIFEST_BYTES) {
                        throw new IOException("Manifest DASH terlalu besar");
                    }
                    out.write(buffer, 0, read);
                }
            }
            return new FetchedText(new String(out.toByteArray(), StandardCharsets.UTF_8),
                    connection.getURL().toString());
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String referer, String userAgent,
                                         String cookie, String origin, String range)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        if (referer != null && !referer.isEmpty()) connection.setRequestProperty("Referer", referer);
        if (userAgent != null && !userAgent.isEmpty()) {
            connection.setRequestProperty("User-Agent", userAgent);
        }
        if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
        if (origin != null && !origin.isEmpty()) connection.setRequestProperty("Origin", origin);
        if (range != null && !range.isEmpty()) connection.setRequestProperty("Range", "bytes=" + range);
        return connection;
    }

    private static void waitIfPaused(Task task) {
        while (task.paused.get() && !task.cancelled.get()) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException ignored) {
            }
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
}
