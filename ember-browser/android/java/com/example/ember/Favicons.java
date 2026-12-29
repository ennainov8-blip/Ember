package com.example.ember;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;

/** Favicon per host, disimpan di cacheDir supaya daftar tetap berikon setelah dibuka ulang. */
final class Favicons {
    private static final int SIZE = 96;

    private final File dir;
    private final ExecutorService disk;
    private final LruCache<String, Bitmap> memory = new LruCache<>(120);
    /** Host yang sudah dipastikan tidak punya berkas, supaya tidak dicek berulang. */
    private final java.util.HashSet<String> missing = new java.util.HashSet<>();

    Favicons(Context context, ExecutorService disk) {
        dir = new File(context.getCacheDir(), "icons");
        this.disk = disk;
    }

    Bitmap get(String url) {
        String host = Ui.host(url);
        if (host.isEmpty() || missing.contains(host)) return null;
        Bitmap icon = memory.get(host);
        if (icon != null) return icon;
        icon = BitmapFactory.decodeFile(new File(dir, host).getPath());
        if (icon == null) missing.add(host);
        else memory.put(host, icon);
        return icon;
    }

    void put(String url, Bitmap source) {
        String host = Ui.host(url);
        if (host.isEmpty() || source == null) return;
        Bitmap known = memory.get(host);
        if (known != null && known.getWidth() >= Math.min(SIZE, source.getWidth())) return;
        Bitmap icon = source.getWidth() > SIZE
                ? Bitmap.createScaledBitmap(source, SIZE, SIZE, true)
                : source.copy(Bitmap.Config.ARGB_8888, false);
        if (icon == null) return;
        memory.put(host, icon);
        missing.remove(host);
        disk.execute(() -> {
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(dir, host))) {
                icon.compress(Bitmap.CompressFormat.PNG, 100, out);
            } catch (Exception ignored) {
            }
        });
    }

    void clear() {
        memory.evictAll();
        disk.execute(() -> {
            File[] files = dir.listFiles();
            if (files != null) for (File file : files) file.delete();
        });
    }
}
