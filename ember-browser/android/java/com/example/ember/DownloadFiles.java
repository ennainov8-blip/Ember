package com.example.ember;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Penyedia berkas unduhan tanpa AndroidX serta ekspor otomatis ke MediaStore
 * Download/Ember pada Android 10+.
 */
public final class DownloadFiles extends ContentProvider {
    static final String AUTHORITY = "com.example.ember.downloads";

    static File workingDir(Context context) {
        File external = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        File dir = external != null ? external : new File(context.getFilesDir(), "downloads");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    static Uri providerUri(File file) {
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .appendPath(file.getName())
                .build();
    }

    /** Salin berkas ke folder Download/Ember publik pada API 29+. Mengembalikan URI konten atau null. */
    static String exportToPublicDownloads(Context context, File source, String displayName, String mime) {
        if (source == null || !source.isFile() || Build.VERSION.SDK_INT < 29) return null;
        String safeName = (displayName == null || displayName.isEmpty()) ? source.getName() : displayName;
        String resolvedMime = guessMime(safeName, mime);
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
        values.put(MediaStore.Downloads.MIME_TYPE, resolvedMime);
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Ember");
        values.put(MediaStore.Downloads.IS_PENDING, 1);

        Uri itemUri = null;
        try {
            itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (itemUri == null) return null;
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = resolver.openOutputStream(itemUri)) {
                if (out == null) throw new IOException("Output stream null");
                byte[] buf = new byte[64 * 1024];
                int read;
                while ((read = in.read(buf)) >= 0) {
                    out.write(buf, 0, read);
                }
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(itemUri, done, null, null);
            return itemUri.toString();
        } catch (Exception error) {
            if (itemUri != null) {
                try {
                    resolver.delete(itemUri, null, null);
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    static String guessMime(String filename, String fallback) {
        if (fallback != null && !fallback.isEmpty() && !fallback.equals("application/octet-stream")) {
            return fallback;
        }
        if (filename != null) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < filename.length()) {
                String ext = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (mime != null) return mime;
                if ("mkv".equals(ext)) return "video/x-matroska";
                if ("ts".equals(ext)) return "video/mp2t";
                if ("m3u8".equals(ext)) return "application/vnd.apple.mpegurl";
                if ("mpd".equals(ext)) return "application/dash+xml";
                if ("opus".equals(ext)) return "audio/opus";
                if ("flac".equals(ext)) return "audio/flac";
            }
        }
        return "application/octet-stream";
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        Context context = getContext();
        if (context == null) throw new FileNotFoundException("Context unavailable");
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("..") || name.contains("/")
                || name.contains("\\")) {
            throw new FileNotFoundException("Invalid filename");
        }
        File dir = workingDir(context);
        File file = new File(dir, name);
        try {
            String dirPath = dir.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            if (!filePath.startsWith(dirPath + File.separator)) {
                throw new FileNotFoundException("Path traversal blocked");
            }
        } catch (IOException error) {
            throw new FileNotFoundException(error.getMessage());
        }
        if (!file.isFile()) throw new FileNotFoundException(name);
        return file;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        try {
            File file = resolve(uri);
            String[] cols = projection != null ? projection
                    : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = file.getName();
                else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = file.length();
            }
            cursor.addRow(row);
            return cursor;
        } catch (FileNotFoundException error) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        return guessMime(uri.getLastPathSegment(), null);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }
}
