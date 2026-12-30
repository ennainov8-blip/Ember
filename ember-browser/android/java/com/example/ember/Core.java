package com.example.ember;

/** Jembatan ke core Rust. Semua daftar dikembalikan sebagai JSON. */
public final class Core {
    static {
        System.loadLibrary("ember_core");
    }

    private Core() {
    }

    public static native boolean init(String filesDir);

    /** Tulis riwayat dan hitungan blokir yang belum tersimpan. */
    public static native void flush();

    /** Id bookmark, atau -1 bila gagal. Url yang sama tidak disimpan dua kali. */
    public static native long addBookmark(String url, String title);

    public static native void restoreBookmark(long id, String url, String title);

    public static native void renameBookmark(long id, String title);

    public static native void removeBookmark(long id);

    /** Id bookmark untuk url ini, atau -1. */
    public static native long bookmarkId(String url);

    public static native String listBookmarks();

    public static native void addVisit(String url, String title, long time);

    public static native void titleVisit(String url, String title);

    public static native String listHistory(String query, int limit);

    public static native void removeVisit(long id);

    public static native void clearHistory();

    public static native String suggest(String query, int limit);

    public static native boolean shouldBlock(String url, String page);

    public static native void setShield(boolean enabled);

    public static native void allowSite(String host, boolean allowed);

    public static native String stats();

    /** Klasifikasi URL media sebagai JSON, atau string kosong bila bukan media. */
    public static native String classifyMedia(String url);

    /** Bersihkan nama berkas agar aman di sistem berkas Android. */
    public static native String sanitizeFilename(String name, String fallbackExt);

    /** Simpan/perbarui catatan unduhan (JSON DownloadRecord). Mengembalikan id, atau -1 bila gagal. */
    public static native long upsertDownload(String recordJson);

    public static native String listDownloads();

    public static native void removeDownload(long id);

    public static native void clearFinishedDownloads();
}
