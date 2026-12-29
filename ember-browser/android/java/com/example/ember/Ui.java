package com.example.ember;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.Locale;
import java.util.regex.Pattern;

/** Pembantu kecil yang dipakai semua layar. */
final class Ui {
    /** Cepat di awal, mendarat pelan. */
    static final Interpolator EASE = new PathInterpolator(0.2f, 0f, 0f, 1f);

    private static final Pattern HOST = Pattern.compile(
            "^(localhost|\\d{1,3}(\\.\\d{1,3}){3}|([\\p{L}\\p{N}_-]+\\.)+[\\p{L}][\\p{L}\\p{N}-]+)"
                    + "(:\\d+)?([/?#].*)?$");

    private Ui() {
    }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static boolean night(Context context) {
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    static boolean isWeb(String url) {
        return url != null && (url.startsWith("https://") || url.startsWith("http://"));
    }

    static String host(String url) {
        String host = url == null ? null : Uri.parse(url).getHost();
        if (host == null) return "";
        host = host.toLowerCase(Locale.ROOT);
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    /** Alamat tanpa skema dan garis miring penutup, untuk ditampilkan. */
    static String pretty(String url) {
        String text = url.replaceFirst("^https?://(www\\.)?", "");
        return text.endsWith("/") ? text.substring(0, text.length() - 1) : text;
    }

    /** Huruf pengganti favicon. */
    static String letter(String url, String title) {
        String host = host(url);
        String[] parts = host.split("\\.");
        // "id.wikipedia.org" lebih dikenal sebagai W daripada I.
        String name = parts.length > 2 && parts[0].length() <= 3 ? parts[1] : parts[0];
        if (name.isEmpty()) name = title == null ? "" : title.trim();
        return name.isEmpty() ? "" : name.substring(0, 1).toUpperCase(Locale.ROOT);
    }

    /** Url bila teks tampak seperti alamat; null bila lebih cocok dicari. */
    static String asUrl(String input) {
        String text = input.trim();
        if (text.isEmpty() || text.contains(" ")) return null;
        if (isWeb(text.toLowerCase(Locale.ROOT))) return text;
        return HOST.matcher(text).matches() ? "https://" + text : null;
    }

    static void copy(Context context, String text) {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("Ember", text));
    }

    static void showKeyboard(View field) {
        field.requestFocus();
        field.postDelayed(() -> field.getContext().getSystemService(InputMethodManager.class)
                .showSoftInput(field, InputMethodManager.SHOW_IMPLICIT), 60);
    }

    static void hideKeyboard(View view) {
        view.getContext().getSystemService(InputMethodManager.class)
                .hideSoftInputFromWindow(view.getWindowToken(), 0);
    }

    static View inflate(ViewGroup parent, int layout) {
        return LayoutInflater.from(parent.getContext()).inflate(layout, parent, false);
    }

    static void gone(View view, boolean gone) {
        view.setVisibility(gone ? View.GONE : View.VISIBLE);
    }

    /** Baris daftar standar: ikon, judul, dan keterangan opsional. */
    static View row(ViewGroup parent, int icon, CharSequence title, CharSequence sub) {
        View row = inflate(parent, R.layout.item_row);
        bindRow(row, icon, null, title, sub);
        return row;
    }

    /** {@code favicon} mengalahkan {@code icon} bila ada. */
    static void bindRow(View row, int icon, Bitmap favicon, CharSequence title, CharSequence sub) {
        ImageView image = row.findViewById(R.id.rowIcon);
        if (favicon != null) {
            image.setImageTintList(null);
            image.setImageBitmap(favicon);
        } else {
            image.setImageTintList(ColorStateList.valueOf(
                    row.getContext().getColor(R.color.ink_muted)));
            image.setImageResource(icon);
        }
        gone(image, icon == 0 && favicon == null);
        ((TextView) row.findViewById(R.id.rowTitle)).setText(title);
        TextView caption = row.findViewById(R.id.rowSub);
        caption.setText(sub);
        gone(caption, sub == null || sub.length() == 0);
    }

    static void iconTop(TextView view, int icon, int color) {
        Drawable drawable = view.getContext().getDrawable(icon).mutate();
        drawable.setTint(view.getContext().getColor(color));
        view.setCompoundDrawablesWithIntrinsicBounds(null, drawable, null, null);
    }
}
