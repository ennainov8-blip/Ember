package com.example.ember;

import android.graphics.Bitmap;
import android.os.Bundle;
import android.webkit.WebView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Satu tab. Tab tidur tidak punya {@link #web}, hanya {@link #state} dan {@link #url}. */
final class Tab {
    static final int COLD = 0;
    static final int WARM = 1;
    static final int HOT = 2;
    private static final int MAX_MEDIA = 60;

    private static int nextSeed = 1;

    final int seed = nextSeed++;
    WebView web;
    Bundle state;
    /** Dibaca juga oleh thread jaringan WebView. */
    volatile String url = "";
    volatile String title = "";
    volatile String lastUserAgent = "";
    Bitmap icon;
    Bitmap thumb;
    long lastUsed = System.currentTimeMillis();

    /** Beranda sedang tampil di tab ini (halaman web bisa tetap ada di baliknya). */
    boolean home = true;
    /** Beranda berada tepat setelah entri riwayat ini; -1 = sebelum entri pertama, -2 = tidak ada. */
    int homeAfter = -1;
    /** Tab yang membuka tab ini; "kembali" dari entri pertama menuju ke sana. */
    Tab parent;

    boolean desktop;
    boolean loading;
    int progress;
    PageError error;

    /** Host yang diblokir di halaman ini. Diisi dari thread WebView: selalu lewat synchronized. */
    final LinkedHashMap<String, Integer> blocked = new LinkedHashMap<>();
    /** Media yang terdeteksi otomatis di halaman ini. Selalu lewat synchronized. */
    final LinkedHashMap<String, MediaItem> media = new LinkedHashMap<>();

    boolean hasPage() {
        return web != null || state != null || !url.isEmpty();
    }

    boolean asleep() {
        return web == null && !home;
    }

    int heat(boolean active) {
        if (active) return HOT;
        return asleep() ? COLD : WARM;
    }

    int blockedCount() {
        synchronized (blocked) {
            int sum = 0;
            for (int count : blocked.values()) sum += count;
            return sum;
        }
    }

    void clearMedia() {
        synchronized (media) {
            media.clear();
        }
    }

    boolean addMedia(MediaItem item) {
        if (item == null || item.url == null || item.url.isEmpty()) return false;
        String key = item.dedupeKey();
        synchronized (media) {
            MediaItem prev = media.get(key);
            if (prev != null) {
                boolean changed = false;
                if (item.width > prev.width) {
                    prev.width = item.width;
                    changed = true;
                }
                if (item.height > prev.height) {
                    prev.height = item.height;
                    changed = true;
                }
                if (item.duration > prev.duration) {
                    prev.duration = item.duration;
                    changed = true;
                }
                if (item.preview && !prev.preview) {
                    prev.preview = true;
                    changed = true;
                }
                if (item.size > prev.size) {
                    prev.size = item.size;
                    changed = true;
                }
                if (prev.title.isEmpty() && !item.title.isEmpty()) {
                    prev.title = item.title;
                    changed = true;
                }
                if (prev.thumb.isEmpty() && !item.thumb.isEmpty()) {
                    prev.thumb = item.thumb;
                    changed = true;
                }
                if (prev.mime.isEmpty() && !item.mime.isEmpty()) {
                    prev.mime = item.mime;
                    changed = true;
                }
                return changed;
            }
            if (media.size() >= MAX_MEDIA) {
                String oldestKey = media.keySet().iterator().next();
                media.remove(oldestKey);
            }
            media.put(key, item);
            return true;
        }
    }

    /** Jumlah untuk tombol: item yang belum terbukti layak tidak dihitung. */
    int mediaCount() {
        int count = 0;
        for (MediaItem item : mediaList()) {
            if (item.isConfirmed()) count++;
        }
        return count;
    }

    /** Item yang disembunyikan saringan: iklan, segmen init, blob saat HLS/DASH ada. */
    List<MediaItem> mediaOtherList() {
        List<MediaItem> all;
        synchronized (media) {
            all = new ArrayList<>(media.values());
        }
        List<MediaItem> main = filterMain(all);
        List<MediaItem> other = new ArrayList<>();
        for (MediaItem item : all) {
            if (!main.contains(item)) other.add(item);
        }
        return other;
    }

    private static List<MediaItem> filterMain(List<MediaItem> all) {
        boolean hasManifest = false;
        double longest = 0;
        for (MediaItem item : all) {
            if (item.isHls() || item.isDash()) hasManifest = true;
            if (item.duration > longest) longest = item.duration;
        }
        String pageThumb = "";
        for (MediaItem item : all) {
            if (!item.thumb.isEmpty()) { pageThumb = item.thumb; break; }
        }
        if (!pageThumb.isEmpty()) {
            for (MediaItem item : all) {
                if (item.thumb.isEmpty() && !item.isBlob()) item.thumb = pageThumb;
            }
        }
        List<MediaItem> main = new ArrayList<>();
        for (MediaItem item : all) {
            if (isJunk(item, hasManifest, longest)) continue;
            main.add(item);
        }
        // Daftar utama boleh kosong; item tersaring tetap ada di grup Lainnya.
        return main;
    }

    private static boolean isJunk(MediaItem item, boolean hasManifest, double longest) {
        String url = item.url == null ? "" : item.url.toLowerCase(java.util.Locale.ROOT);
        String name = item.filename == null ? "" : item.filename.toLowerCase(java.util.Locale.ROOT);
        if (url.contains("init-") || url.contains("init_")
                || name.startsWith("init-") || name.startsWith("init_")) return true;
        String host = Ui.host(item.url).toLowerCase(java.util.Locale.ROOT);
        if (host.contains("adtng.") || host.contains("evtubescms")
                || host.contains("trafficjunky") || host.contains("doubleclick")
                || host.contains("adserver") || host.startsWith("ads.")) return true;
        if (item.size > 0 && item.size < 2L * 1024 * 1024 && "video".equals(item.kind) && (!item.isHls() && !item.isDash())) return true;
        if (hasManifest && item.isBlob()) return true;
        if (item.ext.isEmpty() && !item.isStream && (!item.isHls() && !item.isDash())
                && host.equals(Ui.host(item.pageUrl).toLowerCase(java.util.Locale.ROOT))) return true;
        if (item.preview && longest > 120 && item.duration < longest
                && (!item.isHls() && !item.isDash())) return true;
        if (item.duration > 0 && item.duration <= 15 && (!item.isHls() && !item.isDash())
                && "video".equals(item.kind)) return true;
        if (longest > 300 && item.duration > 0 && item.duration < 60
                && (!item.isHls() && !item.isDash())) return true;
        if (longest > 600 && item.duration > 0 && item.duration < 180
                && item.duration < longest / 3 && (!item.isHls() && !item.isDash())) return true;
        if (hasManifest && item.size > 0 && item.size < 20L * 1024 * 1024
                && (!item.isHls() && !item.isDash()) && "video".equals(item.kind)) return true;
        return false;
    }

    List<MediaItem> mediaList() {
        List<MediaItem> all;
        synchronized (media) {
            all = new ArrayList<>(media.values());
        }
        List<MediaItem> copy = filterMain(all);
        copy.sort((a, b) -> {
            int rankA = mediaRank(a);
            int rankB = mediaRank(b);
            if (rankA != rankB) return Integer.compare(rankA, rankB);
            if (b.height != a.height) return Integer.compare(b.height, a.height);
            return Long.compare(b.foundAt, a.foundAt);
        });
        return copy;
    }

    private static int mediaRank(MediaItem item) {
        if (item.isHls() || item.isDash()) return 0;
        if ("video".equals(item.kind) && !item.isStream) return 1;
        if ("stream".equals(item.kind)) return 2;
        if ("audio".equals(item.kind)) return 3;
        if (item.isBlob()) return 4;
        return 5;
    }

    static final class PageError {
        final int title;
        final int text;
        final String url;
        final long at = System.currentTimeMillis();

        PageError(int title, int text, String url) {
            this.url = url;
            this.title = title;
            this.text = text;
        }
    }
}
