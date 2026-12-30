package com.example.ember;

import java.util.Locale;

/** Satu item media yang terdeteksi di halaman web. */
final class MediaItem {
    final String url;
    final String pageUrl;
    final String userAgent;
    final String origin;
    String mime;
    /** "video", "audio", "stream", atau "blob". */
    final String kind;
    final String ext;
    String title;
    String filename;
    int width;
    int height;
    double duration;
    long size = -1;
    String thumb = "";
    boolean preview;
    boolean probed;
    final boolean isStream;
    final boolean fromDom;
    final long foundAt = System.currentTimeMillis();

    /** Batas tunggu info ukuran/durasi sebelum item dianggap layak. */
    static final long CONFIRM_WAIT_MS = 8000;

    MediaItem(String url, String pageUrl, String userAgent, String origin,
              String mime, String kind, String ext, String title, String filename,
              boolean isStream, boolean fromDom) {
        this.url = url;
        this.pageUrl = pageUrl == null ? "" : pageUrl;
        this.userAgent = userAgent == null ? "" : userAgent;
        this.origin = origin == null ? "" : origin;
        this.mime = mime == null ? "" : mime;
        this.kind = kind == null ? "video" : kind;
        this.ext = ext == null ? "" : ext;
        this.title = title == null ? "" : title.trim();
        this.filename = filename == null ? "" : filename.trim();
        this.isStream = isStream;
        this.fromDom = fromDom;
    }

    boolean isBlob() {
        return "blob".equals(kind) || (url != null && url.startsWith("blob:"));
    }

    /** Layak memunculkan tombol: sudah terbukti, atau infonya tak kunjung datang. */
    boolean isConfirmed() {
        if (isStream || isHls() || "audio".equals(kind)) return true;
        if (duration > 15 || size >= 2L * 1024 * 1024) return true;
        return System.currentTimeMillis() - foundAt >= CONFIRM_WAIT_MS;
    }

    boolean isHls() {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return "m3u8".equals(ext)
                || lower.contains(".m3u8")
                || mime.toLowerCase(Locale.ROOT).contains("mpegurl");
    }

    boolean isDash() {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return "mpd".equals(ext)
                || lower.contains(".mpd")
                || mime.toLowerCase(Locale.ROOT).contains("dash+xml");
    }

    String displayTitle() {
        if (!title.isEmpty()) return title;
        if (!filename.isEmpty()) return filename;
        return Ui.pretty(url);
    }

    String subtitle() {
        StringBuilder out = new StringBuilder();
        if (isBlob()) {
            out.append("MSE/Blob");
        } else if (isHls()) {
            out.append("HLS");
        } else if (isDash()) {
            out.append("DASH");
        } else if (!ext.isEmpty()) {
            out.append(ext.toUpperCase(Locale.ROOT));
        } else {
            out.append(kind.toUpperCase(Locale.ROOT));
        }
        if (width > 0 && height > 0) {
            appendDot(out, height + "p");
        }
        if (duration > 0.5 && Double.isFinite(duration)) {
            appendDot(out, formatDuration((long) duration));
        }
        if (size > 0) {
            appendDot(out, formatBytes(size));
        }
        String host = Ui.host(url);
        if (!host.isEmpty()) {
            appendDot(out, host);
        }
        return out.toString();
    }

    /** Kunci deduplikasi agar URL bertoken berbeda untuk path yang sama tidak menumpuk. */
    String dedupeKey() {
        if (url == null) return "";
        if (isBlob()) return url;
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = url.length();
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        // Untuk endpoint seperti videoplayback?mime=...&itag=..., pertahankan URL penuh.
        if (url.contains("videoplayback") || url.contains("itag=") || url.contains("mime=")) {
            return url;
        }
        return url.substring(0, cut);
    }

    private static void appendDot(StringBuilder out, String text) {
        if (out.length() > 0) out.append(" • ");
        out.append(text);
    }

    static String formatBytes(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb);
        double gb = mb / 1024.0;
        return String.format(Locale.ROOT, "%.2f GB", gb);
    }

    static String formatDuration(long seconds) {
        long s = Math.max(0, seconds);
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long rem = s % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, rem);
        return String.format(Locale.ROOT, "%02d:%02d", m, rem);
    }

    static String formatEta(long remainingBytes, long speedBytesPerSec) {
        if (remainingBytes <= 0 || speedBytesPerSec <= 0) return "";
        long secs = remainingBytes / speedBytesPerSec;
        if (secs < 60) return secs + " dtk";
        long mins = secs / 60;
        if (mins < 60) return mins + " mnt";
        long hrs = mins / 60;
        return hrs + " jam " + (mins % 60) + " mnt";
    }
}
