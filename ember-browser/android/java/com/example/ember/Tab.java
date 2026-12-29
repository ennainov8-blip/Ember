package com.example.ember;

import android.graphics.Bitmap;
import android.os.Bundle;
import android.webkit.WebView;

import java.util.LinkedHashMap;

/** Satu tab. Tab tidur tidak punya {@link #web}, hanya {@link #state} dan {@link #url}. */
final class Tab {
    static final int COLD = 0;
    static final int WARM = 1;
    static final int HOT = 2;

    private static int nextSeed = 1;

    final int seed = nextSeed++;
    WebView web;
    Bundle state;
    /** Dibaca juga oleh thread jaringan WebView. */
    volatile String url = "";
    String title = "";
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
