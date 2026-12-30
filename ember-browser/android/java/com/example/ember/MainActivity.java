package com.example.ember;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebIconDatabase;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongConsumer;

/** Jendela utama: bilah bawah, daftar tab, dan perpindahan antar layar. */
public class MainActivity extends Activity {
    static final String ACTION_OPEN_DOWNLOADS = "com.example.ember.OPEN_DOWNLOADS";
    private static final int PICK_FILE = 1;
    private static final int MAX_THUMBS = 12;

    /** Tab yang dibawa melewati pembuatan ulang Activity (ganti tema, ukuran font). */
    private static List<Tab> carriedTabs;
    private static int carriedActive;
    private static boolean carriedSettings;

    final ArrayList<Tab> tabs = new ArrayList<>();
    Prefs prefs;
    Favicons icons;
    Snack snack;
    FrameLayout screens;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final Runnable flush = () -> disk.execute(Core::flush);
    private Tab active;

    private ViewGroup root;
    private View content;
    private FrameLayout stage;
    private FrameLayout sheets;
    private FrameLayout fullscreen;
    private LinearLayout bar;
    private View pill;
    private View nav;
    private PillDrawable pillHeat;
    private TextView address;
    private TextView tabCount;
    private View btnTabs;
    private View btnMedia;
    private TextView mediaCount;
    private ImageButton btnSite;
    private ImageButton btnStar;
    private ImageButton btnReload;
    private ImageButton btnBack;
    private ImageButton btnForward;
    private ImageButton btnHome;
    private View findBar;
    private EditText findInput;
    private TextView findCount;

    private HomeView home;
    private View errorView;
    private Screen screen;

    private boolean barShown = true;
    private boolean keyboardOpen;
    private boolean finding;
    private int scrollTravel;
    private long barMovedAt;

    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private ValueCallback<Uri[]> fileResult;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        int theme = new Prefs(base).theme();
        if (theme == 0) return;
        Configuration override = new Configuration();
        override.fontScale = 0; // 0 = biarkan mengikuti sistem
        override.uiMode = theme == 2 ? Configuration.UI_MODE_NIGHT_YES
                : Configuration.UI_MODE_NIGHT_NO;
        applyOverrideConfiguration(override);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = new Prefs(this);
        icons = new Favicons(this, disk);
        setContentView(R.layout.activity_main);
        openIconDatabase();

        bindViews();
        snack = new Snack(findViewById(R.id.snacks));
        if (!Core.init(getFilesDir().getAbsolutePath())) {
            snack.show(getString(R.string.core_failed));
        }
        home = new HomeView(this, stage);
        applyWidth();

        restoreTabs();
        if (saved == null) openIntent(getIntent());
        render();
        if (carriedSettings) {
            carriedSettings = false;
            show(new SettingsScreen(this));
        }
    }

    /** Tanpa ini WebView tidak pernah mengirim favicon. */
    @SuppressWarnings("deprecation")
    private void openIconDatabase() {
        WebIconDatabase.getInstance().open(getDir("icons", MODE_PRIVATE).getPath());
    }

    private void restoreTabs() {
        int index;
        if (carriedTabs != null) {
            tabs.addAll(carriedTabs);
            index = carriedActive;
            carriedTabs = null;
        } else {
            index = prefs.loadSession(tabs);
            for (Tab tab : tabs) tab.icon = icons.get(tab.url);
        }
        if (tabs.isEmpty()) tabs.add(new Tab());
        active = tabs.get(Math.max(0, Math.min(index, tabs.size() - 1)));
    }

    private boolean openIntent(Intent intent) {
        if (intent == null) return false;
        if (ACTION_OPEN_DOWNLOADS.equals(intent.getAction())) {
            show(new DownloadsScreen(this));
            return true;
        }
        if (!Intent.ACTION_VIEW.equals(intent.getAction())) return false;
        String url = intent.getDataString();
        if (url != null && url.toLowerCase(java.util.Locale.ROOT).startsWith("magnet:")) {
            askMagnet(url);
            return true;
        }
        if (!Ui.isWeb(url)) return false;
        if (active.home && !active.hasPage()) {
            open(url);
            active.homeAfter = -2;
        } else {
            openTab(url, false, null);
        }
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && ACTION_OPEN_DOWNLOADS.equals(intent.getAction())) {
            show(new DownloadsScreen(this));
            return;
        }
        if (openIntent(intent)) closeScreen();
    }

    @SuppressLint("ClickableViewAccessibility")
    private void bindViews() {
        root = findViewById(R.id.root);
        content = findViewById(R.id.content);
        stage = findViewById(R.id.stage);
        screens = findViewById(R.id.screens);
        sheets = findViewById(R.id.sheets);
        fullscreen = findViewById(R.id.fullscreen);
        bar = findViewById(R.id.bar);
        pill = findViewById(R.id.pill);
        nav = findViewById(R.id.nav);
        address = findViewById(R.id.address);
        tabCount = findViewById(R.id.tabCount);
        btnTabs = findViewById(R.id.btnTabs);
        btnMedia = findViewById(R.id.btnMedia);
        mediaCount = findViewById(R.id.mediaCount);
        btnSite = findViewById(R.id.btnSite);
        btnStar = findViewById(R.id.btnStar);
        btnReload = findViewById(R.id.btnReload);
        btnBack = findViewById(R.id.btnBack);
        btnForward = findViewById(R.id.btnForward);
        btnHome = findViewById(R.id.btnHome);
        findBar = findViewById(R.id.findBar);
        findInput = findViewById(R.id.findInput);
        findCount = findViewById(R.id.findCount);

        pillHeat = new PillDrawable(this);
        pill.setBackground(pillHeat);
        pill.setOnClickListener(v -> show(new OmniScreen(this)));
        pill.setOnTouchListener(new PillSwipe());
        btnMedia.setOnClickListener(v -> showMediaSheet(active));

        btnSite.setOnClickListener(v -> {
            if (active.home) show(new OmniScreen(this));
            else showSiteSheet();
        });
        btnStar.setOnClickListener(v -> toggleBookmark());
        btnReload.setOnClickListener(v -> {
            if (active.loading && active.web != null) {
                active.web.stopLoading();
                active.loading = false;
                refreshBar();
            } else {
                reload();
            }
        });
        btnBack.setOnClickListener(v -> goBack());
        btnForward.setOnClickListener(v -> goForward());
        btnHome.setOnClickListener(v -> goHome());
        btnTabs.setOnClickListener(v -> openTabs());
        btnTabs.setOnLongClickListener(v -> {
            openTab(null, false, null);
            return true;
        });
        findViewById(R.id.btnMenu).setOnClickListener(v -> showMenu());

        findInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (!finding || active.web == null) return;
                if (s.length() == 0) findCount.setText("");
                active.web.findAllAsync(s.toString());
            }
        });
        findInput.setOnEditorActionListener((v, action, event) -> {
            findNext(true);
            Ui.hideKeyboard(findInput);
            return true;
        });
        findViewById(R.id.findPrev).setOnClickListener(v -> findNext(false));
        findViewById(R.id.findNext).setOnClickListener(v -> findNext(true));
        findViewById(R.id.findClose).setOnClickListener(v -> stopFinding());

        View.OnLayoutChangeListener resized = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) handler.post(this::layoutChrome);
        };
        bar.addOnLayoutChangeListener(resized);
        findBar.addOnLayoutChangeListener(resized);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            boolean open = b - t < root.getRootView().getHeight() * 0.75f;
            if (open == keyboardOpen) return;
            keyboardOpen = open;
            handler.post(this::layoutChrome);
        });
    }

    // Bilah bawah

    /** Di layar lebar alamat dan tombol berjajar satu baris. */
    private void applyWidth() {
        boolean wide = getResources().getConfiguration().screenWidthDp >= 600;
        bar.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        bar.setPadding(bar.getPaddingLeft(), bar.getPaddingTop(), bar.getPaddingRight(),
                Ui.dp(this, wide ? 8 : 2));
        pill.setLayoutParams(wide
                ? new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1)
                : new LinearLayout.LayoutParams(-1, Ui.dp(this, 48)));
        nav.setLayoutParams(new LinearLayout.LayoutParams(wide ? Ui.dp(this, 280) : -1, -2));
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        applyWidth();
        if (active.home) home.bind();
        setBar(true);
    }

    /** Sesuaikan ruang halaman dengan bilah yang sedang tampil. */
    private void layoutChrome() {
        // Saat mengetik di halaman, layar sempit lebih berguna untuk halamannya.
        boolean typing = keyboardOpen && screen == null && !finding;
        bar.setVisibility(finding || typing ? View.GONE : barShown ? View.VISIBLE : View.INVISIBLE);
        Ui.gone(findBar, !finding);
        int margin = finding ? findBar.getHeight() : typing || !barShown ? 0 : bar.getHeight();
        setBottomMargin(stage, margin);
        setBottomMargin(findViewById(R.id.snacks), keyboardOpen ? 0 : margin);
    }

    private static void setBottomMargin(View view, int margin) {
        ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
        if (params.bottomMargin == margin) return;
        params.bottomMargin = margin;
        view.setLayoutParams(params);
    }

    private void setBar(boolean show) {
        if (show == barShown) return;
        barShown = show;
        scrollTravel = 0;
        barMovedAt = System.currentTimeMillis();
        bar.animate().cancel();
        bar.setVisibility(View.VISIBLE);
        if (show) {
            // Bilah naik dulu di atas halaman, baru halaman menyempit: tata letak dihitung sekali.
            bar.animate().translationY(0).setDuration(220).setInterpolator(Ui.EASE)
                    .withEndAction(this::layoutChrome);
        } else {
            setBottomMargin(stage, 0);
            setBottomMargin(findViewById(R.id.snacks), 0);
            bar.animate().translationY(bar.getHeight()).setDuration(220).setInterpolator(Ui.EASE)
                    .withEndAction(this::layoutChrome);
        }
    }

    void onPageScroll(int y, int delta) {
        if (finding || keyboardOpen) return;
        if (y <= 0) {
            setBar(true);
            return;
        }
        // Mengubah tinggi halaman ikut memicu gulir; abaikan sebentar.
        if (System.currentTimeMillis() - barMovedAt < 450) return;
        if ((delta > 0) != (scrollTravel > 0)) scrollTravel = 0;
        scrollTravel += delta;
        if (scrollTravel > Ui.dp(this, 40)) {
            WebView web = active.web;
            float page = web == null ? 0
                    : web.getContentHeight() * getResources().getDisplayMetrics().density;
            if (page > stage.getHeight() * 1.4f) setBar(false);
        } else if (scrollTravel < -Ui.dp(this, 24)) {
            setBar(true);
        }
    }

    void refreshBar() {
        boolean page = !active.home;
        if (page) {
            boolean secure = active.url.startsWith("https://") && active.error == null;
            address.setText(Ui.host(active.url).isEmpty() ? active.url : Ui.host(active.url));
            address.setTextColor(getColor(R.color.ink));
            btnSite.setImageResource(secure ? R.drawable.ic_lock : R.drawable.ic_unlock);
            btnSite.setContentDescription(getString(R.string.site_info));
            boolean marked = Core.bookmarkId(active.url) >= 0;
            btnStar.setImageResource(marked ? R.drawable.ic_star_filled : R.drawable.ic_star);
            btnStar.setImageTintList(ColorStateList.valueOf(
                    getColor(marked ? R.color.ember : R.color.ink_muted)));
            btnStar.setContentDescription(getString(
                    marked ? R.string.bookmark_remove : R.string.bookmark_add));
            btnReload.setImageResource(active.loading ? R.drawable.ic_stop : R.drawable.ic_refresh);
            btnReload.setContentDescription(getString(
                    active.loading ? R.string.stop : R.string.reload));
        } else {
            address.setText(R.string.address_hint);
            address.setTextColor(getColor(R.color.ink_muted));
            btnSite.setImageResource(R.drawable.ic_search);
            btnSite.setContentDescription(getString(R.string.address_hint));
        }
        Ui.gone(btnStar, !page || active.error != null);
        Ui.gone(btnReload, !page);
        // Tombol selalu ada di halaman web; hanya badge yang mengikuti saringan.
        boolean showMedia = page && active.error == null && prefs.mediaAutoDetect();
        int detected = showMedia ? active.mediaCount() : 0;
        Ui.gone(btnMedia, !showMedia);
        Ui.gone(mediaCount, detected == 0);
        if (detected > 0) {
            mediaCount.setText(detected > 9 ? "9+" : String.valueOf(detected));
            btnMedia.setContentDescription(getString(R.string.media_detected_count, detected));
        } else {
            btnMedia.setContentDescription(getString(R.string.media_detected));
        }
        enable(btnBack, canGoBack());
        enable(btnForward, canGoForward());
        btnHome.setImageTintList(ColorStateList.valueOf(
                getColor(active.home ? R.color.ember : R.color.ink)));
        tabCount.setText(tabs.size() > 99 ? "99" : String.valueOf(tabs.size()));
        btnTabs.setContentDescription(getString(R.string.tabs_button, tabs.size()));
    }

    private static void enable(View button, boolean on) {
        button.setEnabled(on);
        button.setAlpha(on ? 1f : 0.32f);
    }

    /** Geser bilah alamat ke samping untuk pindah ke tab sebelah. */
    private final class PillSwipe implements View.OnTouchListener {
        private float downX;
        private boolean dragging;

        @Override
        @SuppressLint("ClickableViewAccessibility")
        public boolean onTouch(View view, MotionEvent event) {
            float dx = event.getRawX() - downX;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    dragging = false;
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (!dragging && Math.abs(dx)
                            > ViewConfiguration.get(MainActivity.this).getScaledTouchSlop() * 1.5f) {
                        dragging = true;
                        view.setPressed(false);
                        view.cancelLongPress();
                    }
                    if (!dragging) return false;
                    boolean open = neighbor(dx) != null;
                    view.setTranslationX(dx * (open ? 0.6f : 0.15f));
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!dragging) return false;
                    dragging = false;
                    Tab next = neighbor(dx);
                    view.animate().translationX(0).setDuration(220).setInterpolator(Ui.EASE);
                    if (event.getActionMasked() == MotionEvent.ACTION_UP && next != null
                            && Math.abs(dx) > Ui.dp(MainActivity.this, 72)) {
                        select(next);
                    }
                    return true;
                default:
                    return false;
            }
        }

        private Tab neighbor(float dx) {
            int at = tabs.indexOf(active) + (dx < 0 ? 1 : -1);
            return at < 0 || at >= tabs.size() ? null : tabs.get(at);
        }
    }

    // Tab

    Tab active() {
        return active;
    }

    /** Tampilkan isi tab aktif: beranda, pesan galat, atau halaman web. */
    private void render() {
        // Di layar tab, tab berikutnya baru dibangunkan setelah layarnya ditutup.
        if (screen instanceof TabsScreen) return;
        View want;
        if (active.home) {
            home.bind();
            want = home.view;
        } else if (active.error != null) {
            want = bindError(active.error);
        } else {
            Pages.wake(this, active);
            want = active.web;
        }
        if (stage.getChildAt(0) != want) {
            stage.removeAllViews();
            if (want.getParent() != null) ((ViewGroup) want.getParent()).removeView(want);
            stage.addView(want, new FrameLayout.LayoutParams(-1, -1));
        }
        for (Tab tab : tabs) {
            if (tab.web == null) continue;
            if (tab == active && !tab.home) tab.web.onResume();
            else tab.web.onPause();
        }
        active.lastUsed = System.currentTimeMillis();
        applySleepPolicy();
        refreshBar();
        setBar(true);
    }

    private View bindError(Tab.PageError error) {
        if (errorView == null) {
            errorView = LayoutInflater.from(this).inflate(R.layout.view_error, stage, false);
            errorView.findViewById(R.id.errCoal).setBackground(
                    new CoalDrawable(this, 12, Tab.COLD));
            errorView.findViewById(R.id.errRetry).setOnClickListener(v -> reload());
            errorView.findViewById(R.id.errHome).setOnClickListener(v -> goHome());
        }
        ((TextView) errorView.findViewById(R.id.errTitle)).setText(error.title);
        ((TextView) errorView.findViewById(R.id.errText)).setText(
                getString(error.text, Ui.host(error.url)));
        return errorView;
    }

    void select(Tab tab) {
        if (tab == active || !tabs.contains(tab)) {
            render();
            return;
        }
        stopFinding();
        snapshot(() -> {
            if (!tabs.contains(tab)) return;
            active = tab;
            pillHeat.clear();
            render();
        });
    }

    /** {@code url} null membuka beranda. {@code parent} adalah tab tujuan tombol kembali. */
    Tab openTab(String url, boolean background, Tab parent) {
        Tab tab = new Tab();
        if (url != null) {
            tab.home = false;
            tab.homeAfter = -2;
            tab.url = url;
            tab.icon = icons.get(url);
            tab.parent = parent;
        }
        int at = parent == null ? tabs.size() : tabs.indexOf(parent) + 1;
        tabs.add(at, tab);
        if (background) {
            Pages.wake(this, tab);
            applySleepPolicy();
            refreshBar();
        } else {
            select(tab);
        }
        return tab;
    }

    /** Buka url di tab aktif. */
    void open(String url) {
        stopFinding();
        Tab tab = active;
        if (tab.home) {
            tab.homeAfter = tab.web == null && tab.state == null ? -1 : historyAt(tab);
            tab.home = false;
        }
        tab.error = null;
        tab.title = "";
        tab.url = url;
        tab.icon = icons.get(url);
        if (tab.state != null) Pages.wake(this, tab);
        if (tab.web != null) tab.web.loadUrl(url);
        render();
    }

    private void remove(Tab tab) {
        int at = tabs.indexOf(tab);
        if (at < 0) return;
        if (tab == active) stopFinding();
        Pages.sleep(tab);
        tabs.remove(at);
        if (tabs.isEmpty()) tabs.add(new Tab());
        if (tab == active) {
            active = tab.parent != null && tabs.contains(tab.parent)
                    ? tab.parent : tabs.get(Math.min(at, tabs.size() - 1));
            pillHeat.clear();
        }
        render();
        refreshBar();
    }

    void closeWithUndo(Tab tab) {
        int at = tabs.indexOf(tab);
        if (at < 0) return;
        boolean wasActive = tab == active;
        remove(tab);
        if (!tab.hasPage()) return;
        snack.show(getString(R.string.tab_closed), R.string.undo, () -> {
            dropLoneBlank();
            tabs.add(Math.min(at, tabs.size()), tab);
            if (wasActive || !tabs.contains(active)) active = tab;
            afterTabsRestored();
        });
    }

    void closeAll() {
        List<Tab> closed = new ArrayList<>(tabs);
        Tab wasActive = active;
        stopFinding();
        for (Tab tab : closed) Pages.sleep(tab);
        tabs.clear();
        active = new Tab();
        tabs.add(active);
        closeScreen();
        render();
        snack.show(getString(R.string.tabs_closed, closed.size()), R.string.undo, () -> {
            dropLoneBlank();
            tabs.addAll(0, closed);
            active = wasActive;
            afterTabsRestored();
        });
    }

    /** Buang tab kosong pengganti yang muncul saat tab terakhir ditutup. */
    private void dropLoneBlank() {
        if (tabs.size() == 1 && tabs.get(0).home && !tabs.get(0).hasPage()) tabs.clear();
    }

    private void afterTabsRestored() {
        pillHeat.clear();
        if (screen instanceof TabsScreen) ((TabsScreen) screen).fill();
        render();
        refreshBar();
    }

    void applySleepPolicy() {
        while (true) {
            int awake = 0;
            Tab oldest = null;
            for (Tab tab : tabs) {
                if (tab == active || tab.web == null) continue;
                awake++;
                if (oldest == null || tab.lastUsed < oldest.lastUsed) oldest = tab;
            }
            if (awake <= prefs.awake() || oldest == null) return;
            Pages.sleep(oldest);
        }
    }

    int sleepOthers() {
        int slept = 0;
        for (Tab tab : tabs) {
            if (tab == active || tab.web == null) continue;
            Pages.sleep(tab);
            slept++;
        }
        return slept;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            sleepOthers();
            if (active != null && active.home && home != null) home.bind();
        }
    }

    /** Potret halaman aktif untuk kartu tab, lalu jalankan {@code then}. */
    private void snapshot(Runnable then) {
        int width = stage.getWidth();
        int height = Math.min(stage.getHeight(), Math.round(width * 1.4f));
        if (width == 0 || height == 0 || screen != null || sheets.getChildCount() > 0
                || stage.getChildCount() == 0) {
            then.run();
            return;
        }
        Tab tab = active;
        int small = Math.min(width, Ui.dp(this, 190));
        Bitmap shot = Bitmap.createBitmap(small, Math.max(1, height * small / width),
                Bitmap.Config.RGB_565);
        if (Build.VERSION.SDK_INT >= 26) {
            int[] at = new int[2];
            stage.getLocationInWindow(at);
            Rect area = new Rect(at[0], at[1], at[0] + width, at[1] + height);
            try {
                PixelCopy.request(getWindow(), area, shot, result -> {
                    if (result == PixelCopy.SUCCESS) keepThumb(tab, shot);
                    then.run();
                }, handler);
                return;
            } catch (IllegalArgumentException ignored) {
                // Jendela belum punya permukaan; pakai jalur di bawah.
            }
        }
        Canvas canvas = new Canvas(shot);
        float scale = small / (float) width;
        canvas.scale(scale, scale);
        stage.draw(canvas);
        keepThumb(tab, shot);
        then.run();
    }

    private void keepThumb(Tab tab, Bitmap shot) {
        tab.thumb = shot;
        int kept = 0;
        Tab oldest = null;
        for (Tab other : tabs) {
            if (other.thumb == null) continue;
            kept++;
            if (other != tab && (oldest == null || other.lastUsed < oldest.lastUsed)) oldest = other;
        }
        if (kept > MAX_THUMBS && oldest != null) oldest.thumb = null;
    }

    // Riwayat tab. Beranda disisipkan di antara entri riwayat WebView lewat Tab.homeAfter.

    private static int historyAt(Tab tab) {
        return tab.web == null ? -1 : tab.web.copyBackForwardList().getCurrentIndex();
    }

    private static int historySize(Tab tab) {
        return tab.web == null ? 0 : tab.web.copyBackForwardList().getSize();
    }

    private boolean canGoBack() {
        if (active.home) return active.homeAfter >= 0 && active.hasPage();
        int at = historyAt(active);
        return at > 0 || at - 1 <= active.homeAfter
                || active.parent != null && tabs.contains(active.parent);
    }

    private boolean canGoForward() {
        if (!active.home) return active.web != null && active.web.canGoForward();
        return active.web == null ? active.state != null
                : historySize(active) > active.homeAfter + 1;
    }

    private void leaveHome(int target) {
        active.home = false;
        Pages.wake(this, active);
        int step = target - historyAt(active);
        if (step != 0 && active.web.canGoBackOrForward(step)) active.web.goBackOrForward(step);
        render();
    }

    /** true bila ada tujuan untuk kembali. */
    private boolean goBack() {
        stopFinding();
        if (active.home) {
            if (!canGoBack()) return false;
            leaveHome(active.homeAfter);
            return true;
        }
        int at = historyAt(active);
        if (at - 1 == active.homeAfter || at < 0 && active.homeAfter == -1) {
            showHome();
        } else if (active.web != null && active.web.canGoBack()) {
            boolean failed = active.error != null;
            active.error = null;
            active.web.goBack();
            if (failed) render();
        } else if (active.parent != null && tabs.contains(active.parent)) {
            remove(active);
        } else {
            return false;
        }
        return true;
    }

    private void goForward() {
        stopFinding();
        if (active.home) {
            if (canGoForward()) leaveHome(active.homeAfter + 1);
        } else if (active.web != null && active.web.canGoForward()) {
            active.web.goForward();
        }
    }

    private void goHome() {
        if (active.home) {
            home.view.scrollTo(0, 0);
            return;
        }
        stopFinding();
        active.homeAfter = historyAt(active);
        showHome();
    }

    private void showHome() {
        if (active.web != null && active.loading) active.web.stopLoading();
        active.loading = false;
        active.error = null;
        active.home = true;
        pillHeat.clear();
        render();
    }

    private void reload() {
        if (active.home) return;
        boolean failed = active.error != null;
        active.error = null;
        if (active.web != null) {
            if (failed) active.web.loadUrl(active.url);
            else active.web.reload();
        }
        render();
    }

    // Kejadian dari halaman

    void onTabChanged(Tab tab) {
        if (tab != active || tab.home) return;
        boolean showingError = errorView != null && stage.getChildAt(0) == errorView;
        if (showingError != (tab.error != null) || tab.web == null) render();
        else refreshBar();
        if (!tab.loading) pillHeat.setProgress(100);
    }

    void onTabProgress(Tab tab) {
        if (tab != active || tab.home) return;
        pillHeat.setProgress(tab.progress);
        refreshBar();
    }

    void onMediaChanged(Tab tab) {
        // Probe ukuran MP4 sejak terdeteksi agar saringan ukuran siap
        // sebelum daftar dibuka.
        for (MediaItem item : tab.mediaList()) {
            if (item.size < 0 && !item.isHls() && !item.isDash() && !item.isBlob()
                    && "video".equals(item.kind) && !item.probed) {
                item.probed = true;
                DownloadHub.get(this).probeMediaSize(item, (size, mime, guessedName) -> {
                    if (size > 0) {
                        item.size = size;
                        handler.post(() -> {
                            if (tab == active && !tab.home) refreshBar();
                        });
                    }
                });
            }
        }
        Runnable refresh = () -> {
            if (tab == active && !tab.home) refreshBar();
        };
        handler.post(refresh);
        // Cek ulang setelah batas tunggu untuk item yang infonya tidak pernah datang.
        handler.postDelayed(refresh, MediaItem.CONFIRM_WAIT_MS + 100);
    }

    void recordVisit(String url, String title) {
        Core.addVisit(url, title, System.currentTimeMillis());
        handler.removeCallbacks(flush);
        handler.postDelayed(flush, 4000);
    }

    // Layar dan lembar

    Sheet sheet() {
        return Sheet.open(sheets);
    }

    void show(Screen next) {
        stopFinding();
        if (screen != null) {
            screen.onClosed();
            screens.removeAllViews();
        }
        screen = next;
        content.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        screens.addView(next.view, new FrameLayout.LayoutParams(-1, -1));
        next.view.setAlpha(0f);
        next.view.setTranslationY(Ui.dp(this, 20));
        next.view.animate().alpha(1f).translationY(0).setDuration(200).setInterpolator(Ui.EASE);
        next.onShown();
    }

    void closeScreen() {
        if (screen == null) return;
        Screen old = screen;
        screen = null;
        old.onClosed();
        content.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        old.view.animate().alpha(0f).translationY(Ui.dp(this, 12)).setDuration(140)
                .withEndAction(() -> screens.removeView(old.view));
        render();
    }

    void openTabs() {
        snapshot(() -> show(new TabsScreen(this)));
    }

    private void showMenu() {
        Sheet sheet = sheet();
        View menu = Ui.inflate(sheet.body, R.layout.sheet_menu);
        sheet.body.addView(menu);
        boolean page = !active.home;
        tile(sheet, menu, R.id.menuNew, R.drawable.ic_add, true, false,
                () -> openTab(null, false, null));
        tile(sheet, menu, R.id.menuShare, R.drawable.ic_share, page, false,
                () -> share(active.title, active.url));
        tile(sheet, menu, R.id.menuFind, R.drawable.ic_find, page && active.error == null, false,
                this::startFinding);
        tile(sheet, menu, R.id.menuDesktop, R.drawable.ic_desktop, page, active.desktop, () -> {
            active.desktop = !active.desktop;
            if (active.web != null) Pages.applyDesktop(active.web, active, active.desktop);
            reload();
        });
        menu.findViewById(R.id.menuDesktop).setContentDescription(getString(
                active.desktop ? R.string.desktop_on : R.string.desktop_site));

        int activeDl = DownloadHub.get(this).activeCount();
        sheet.action(R.drawable.ic_download, getString(R.string.downloads),
                activeDl > 0 ? getString(R.string.downloads_active_count, activeDl) : null,
                () -> show(new DownloadsScreen(this)));
        if (page && active.error == null && prefs.mediaAutoDetect()) {
            int mediaHits = active.mediaCount();
            if (mediaHits > 0) {
                sheet.action(R.drawable.ic_video, getString(R.string.media_detected),
                        getString(R.string.media_detected_count, mediaHits),
                        () -> showMediaSheet(active));
            }
        }
        sheet.action(R.drawable.ic_bookmark, getString(R.string.bookmarks), null,
                () -> show(new LibraryScreen(this, false)));
        sheet.action(R.drawable.ic_history, getString(R.string.history), null,
                () -> show(new LibraryScreen(this, true)));
        sheet.action(R.drawable.ic_moon, getString(R.string.sleep_others), null, () -> {
            int slept = sleepOthers();
            if (active.home) home.bind();
            snack.show(slept == 0 ? getString(R.string.slept_none)
                    : getString(R.string.slept, slept));
        });
        sheet.action(R.drawable.ic_settings, getString(R.string.settings), null,
                () -> show(new SettingsScreen(this)));
    }

    private void tile(Sheet sheet, View menu, int id, int icon, boolean enabled, boolean on,
                      Runnable run) {
        TextView tile = menu.findViewById(id);
        Ui.iconTop(tile, icon, on ? R.color.ember : R.color.ink);
        tile.setTextColor(getColor(on ? R.color.ember : R.color.ink));
        tile.setSelected(on);
        tile.setEnabled(enabled);
        tile.setAlpha(enabled ? 1f : 0.38f);
        tile.setOnClickListener(v -> {
            sheet.close();
            run.run();
        });
    }

    private void showSiteSheet() {
        Tab tab = active;
        String host = Ui.host(tab.url);
        Sheet sheet = sheet();
        sheet.title(host, null);

        boolean secure = tab.url.startsWith("https://") && tab.error == null;
        View security = Ui.row(sheet.body, secure ? R.drawable.ic_lock : R.drawable.ic_warn,
                getString(secure ? R.string.secure : R.string.insecure),
                getString(secure ? R.string.secure_text : R.string.insecure_text));
        ((TextView) security.findViewById(R.id.rowSub)).setMaxLines(3);
        security.setBackground(null);
        sheet.body.addView(security);

        StringBuilder names = new StringBuilder();
        synchronized (tab.blocked) {
            for (Map.Entry<String, Integer> item : new LinkedHashMap<>(tab.blocked).entrySet()) {
                if (names.length() > 0) names.append(", ");
                names.append(item.getKey());
            }
        }
        int count = tab.blockedCount();
        View blocked = Ui.row(sheet.body, R.drawable.ic_shield, getString(R.string.site_blocked),
                count == 0 ? getString(R.string.site_blocked_none) : names);
        ((TextView) blocked.findViewById(R.id.rowSub)).setMaxLines(3);
        TextView number = blocked.findViewById(R.id.rowValue);
        number.setTextAppearance(R.style.Text_Title);
        number.setText(String.valueOf(count));
        Ui.gone(number, count == 0);
        blocked.setBackground(null);
        sheet.body.addView(blocked);

        boolean enabled = true;
        boolean allowed = false;
        try {
            org.json.JSONObject stats = new org.json.JSONObject(Core.stats());
            enabled = stats.optBoolean("enabled", true);
            org.json.JSONArray sites = stats.optJSONArray("allowed_sites");
            for (int i = 0; sites != null && i < sites.length(); i++) {
                if (host.equals(sites.optString(i))) allowed = true;
            }
        } catch (Exception ignored) {
        }
        View toggle = Ui.row(sheet.body, R.drawable.ic_shield_off,
                getString(R.string.site_shield),
                enabled ? null : getString(R.string.site_shield_off_all));
        Switch control = toggle.findViewById(R.id.rowSwitch);
        control.setVisibility(View.VISIBLE);
        control.setChecked(enabled && !allowed);
        toggle.setEnabled(enabled);
        toggle.setAlpha(enabled ? 1f : 0.5f);
        toggle.setOnClickListener(v -> {
            control.setChecked(!control.isChecked());
            Core.allowSite(host, !control.isChecked());
            if (tab == active) reload();
        });
        sheet.body.addView(toggle);

        sheet.action(R.drawable.ic_copy, getString(R.string.copy_link), Ui.pretty(tab.url), () -> {
            Ui.copy(this, tab.url);
            snack.show(getString(R.string.copied));
        });
    }

    void showTabSheet(Tab tab) {
        String name = tab.home ? getString(R.string.new_tab)
                : tab.title.isEmpty() ? Ui.host(tab.url) : tab.title;
        Sheet sheet = sheet();
        sheet.title(name, tab.home ? null : Ui.pretty(tab.url));
        if (!tab.home) {
            sheet.action(R.drawable.ic_copy, getString(R.string.copy_link), null, () -> {
                Ui.copy(this, tab.url);
                snack.show(getString(R.string.copied));
            });
            sheet.action(R.drawable.ic_share, getString(R.string.share), null,
                    () -> share(tab.title, tab.url));
        }
        sheet.action(R.drawable.ic_close, getString(R.string.close), null, () -> {
            closeWithUndo(tab);
            if (screen instanceof TabsScreen) ((TabsScreen) screen).fill();
        });
    }

    void showLinkSheet(Tab from, String link, String title, String image, String agent) {
        boolean hasLink = Ui.isWeb(link);
        boolean hasImage = Ui.isWeb(image);
        if (!hasLink && !hasImage) return;
        String target = hasLink ? link : image;
        Sheet sheet = sheet();
        String name = title == null ? "" : title.trim();
        sheet.title(name.isEmpty() ? Ui.host(target) : name, Ui.pretty(target));
        sheet.action(R.drawable.ic_tab, getString(R.string.open_new), null,
                () -> openTab(target, false, from));
        sheet.action(R.drawable.ic_layers, getString(R.string.open_background), null, () -> {
            Tab tab = openTab(target, true, from);
            snack.show(getString(R.string.opened_background), R.string.show, () -> select(tab));
        });
        sheet.action(R.drawable.ic_copy, getString(R.string.copy_link), null, () -> {
            Ui.copy(this, target);
            snack.show(getString(R.string.copied));
        });
        sheet.action(R.drawable.ic_share, getString(R.string.share_link), null,
                () -> share(name, target));
        if (hasImage) {
            sheet.action(R.drawable.ic_download, getString(R.string.download), Ui.host(image),
                    () -> download(image, agent, null, null, null, from.url, "file"));
        }
    }

    void askExternal(String url) {
        Intent intent;
        try {
            intent = url.startsWith("intent:")
                    ? Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                    : new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        } catch (Exception error) {
            snack.show(getString(R.string.no_app));
            return;
        }
        String fallback = intent.getStringExtra("browser_fallback_url");
        // Halaman web hanya boleh membuka komponen yang memang terbuka untuk browser.
        intent.addCategory(Intent.CATEGORY_BROWSABLE);
        intent.setComponent(null);
        intent.setSelector(null);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Sheet sheet = sheet();
        sheet.title(getString(R.string.open_app_ask), url);
        sheet.confirm(R.string.open, () -> {
            try {
                startActivity(intent);
            } catch (ActivityNotFoundException | SecurityException error) {
                if (Ui.isWeb(fallback)) open(fallback);
                else snack.show(getString(R.string.no_app));
            }
            return true;
        });
    }

    void askClearHistory(Runnable after) {
        Sheet sheet = sheet();
        sheet.title(getString(R.string.clear_history_ask), getString(R.string.clear_history_text));
        sheet.confirm(R.string.delete, () -> {
            Core.clearHistory();
            after.run();
            snack.show(getString(R.string.history_cleared));
            return true;
        });
    }

    void askClearSiteData() {
        Sheet sheet = sheet();
        sheet.title(getString(R.string.clear_site_data_ask),
                getString(R.string.clear_site_data_text));
        sheet.confirm(R.string.delete, () -> {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
            WebStorage.getInstance().deleteAllData();
            WebView web = active.web != null ? active.web : new WebView(this);
            web.clearCache(true);
            if (web != active.web) web.destroy();
            icons.clear();
            snack.show(getString(R.string.site_data_cleared));
            return true;
        });
    }

    void restartWithTheme() {
        carriedSettings = true;
        recreate();
    }

    // Aksi halaman

    private void toggleBookmark() {
        String url = active.url;
        String title = active.title;
        long id = Core.bookmarkId(url);
        if (id < 0) {
            long added = Core.addBookmark(url, title);
            snack.show(getString(R.string.bookmark_saved), R.string.undo, () -> {
                Core.removeBookmark(added);
                refreshBar();
            });
        } else {
            Core.removeBookmark(id);
            snack.show(getString(R.string.bookmark_deleted), R.string.undo, () -> {
                Core.restoreBookmark(id, url, title.isEmpty() ? url : title);
                refreshBar();
            });
        }
        refreshBar();
    }

    void share(String title, String url) {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, url).putExtra(Intent.EXTRA_SUBJECT, title);
        startActivity(Intent.createChooser(send, getString(R.string.share)));
    }

    private void startFinding() {
        if (active.home || active.web == null) return;
        finding = true;
        setBar(true);
        findInput.setText("");
        findCount.setText("");
        layoutChrome();
        Ui.showKeyboard(findInput);
    }

    private void stopFinding() {
        if (!finding) return;
        finding = false;
        Ui.hideKeyboard(findInput);
        if (active.web != null) active.web.clearMatches();
        layoutChrome();
    }

    private void findNext(boolean forward) {
        if (active.web != null && findInput.length() > 0) active.web.findNext(forward);
    }

    void onFindResult(int at, int count) {
        if (!finding) return;
        findCount.setText(findInput.length() == 0 ? ""
                : count == 0 ? "0" : (at + 1) + "/" + count);
    }

    void askMagnet(String magnetUrl) {
        Sheet sheet = sheet();
        String name = "";
        try {
            String dn = Uri.parse(magnetUrl).getQueryParameter("dn");
            if (dn != null) name = dn.trim();
        } catch (Exception ignored) {
        }
        sheet.title(getString(R.string.dl_magnet_ask), name.isEmpty() ? magnetUrl : name);
        final String fileName = name;
        sheet.confirm(R.string.download, () -> {
            requestNotifPermissionOnce();
            DownloadHub.get(this).enqueue(magnetUrl, fileName, "", "torrent", "", "", null, "",
                    (ok, engine, msg) -> {
                        if (ok) {
                            snack.show(getString(R.string.download_started, msg),
                                    R.string.show, () -> show(new DownloadsScreen(this)));
                        } else {
                            snack.show(msg);
                        }
                    });
            return true;
        });
    }

    void showMediaSheet(Tab tab) {
        // Probe ukuran MP4 yang belum diketahui agar saringan ukuran bekerja,
        // lalu segarkan daftar sekali.
        for (MediaItem item : tab.mediaList()) {
            if (item.size < 0 && !item.isHls() && !item.isDash() && !item.isBlob()
                    && "video".equals(item.kind) && !item.probed) {
                item.probed = true;
                DownloadHub.get(this).probeMediaSize(item, (size, mime, guessedName) -> {
                    if (size > 0) {
                        item.size = size;
                        refreshBar();
                    }
                });
            }
        }
        List<MediaItem> items = tab.mediaList();
        Sheet sheet = sheet();
        sheet.title(items.isEmpty()
                        ? getString(R.string.media_empty)
                        : getString(R.string.media_detected_count, items.size()),
                Ui.host(tab.url));
        sheet.action(R.drawable.ic_refresh, getString(R.string.media_rescan), null, () -> {
            Pages.scanMedia(this, tab);
            handler.postDelayed(() -> {
                refreshBar();
                showMediaSheet(tab);
            }, 900);
        });
        sheet.action(R.drawable.ic_download, getString(R.string.downloads),
                DownloadHub.get(this).engineSummary(),
                () -> show(new DownloadsScreen(this)));
        java.util.List<MediaItem> other = tab.mediaOtherList();
        if (!other.isEmpty()) {
            sheet.action(R.drawable.ic_info, "Lainnya (tersaring)",
                    other.size() + " item tersaring", () -> showMediaOtherSheet(tab, other));
        }
        for (MediaItem item : items) {
            int icon = "audio".equals(item.kind) ? R.drawable.ic_audio
                    : "stream".equals(item.kind) ? R.drawable.ic_bolt
                    : R.drawable.ic_video;
            View row = sheet.action(icon, item.displayTitle(), item.subtitle(), () -> {
                if (item.isBlob()) {
                    snack.show(getString(R.string.media_blob_note));
                } else if (item.isDash()) {
                    showDashSheet(item);
                } else if (item.isHls()) {
                    showHlsSheet(item);
                } else {
                    showMediaDownloadSheet(item);
                }
            });
            if (!item.isBlob()) {
                android.widget.ImageView iv = row.findViewById(R.id.rowIcon);
                iv.setImageTintList(ColorStateList.valueOf(getColor(R.color.ember)));
                loadThumb(iv, item);
            }
        }
    }

    private void loadThumb(android.widget.ImageView iv, MediaItem item) {
        if (item.thumb == null || item.thumb.isEmpty()) return;
        String url = item.thumb;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                if (!item.userAgent.isEmpty()) conn.setRequestProperty("User-Agent", item.userAgent);
                if (!item.pageUrl.isEmpty()) conn.setRequestProperty("Referer", item.pageUrl);
                java.io.InputStream in = conn.getInputStream();
                android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeStream(in);
                in.close();
                if (bmp == null) return;
                handler.post(() -> {
                    android.view.ViewGroup.LayoutParams lp = iv.getLayoutParams();
                    lp.width = Ui.dp(this, 72);
                    lp.height = Ui.dp(this, 42);
                    iv.setLayoutParams(lp);
                    iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                    iv.setImageTintList(null);
                    iv.setImageBitmap(bmp);
                });
            } catch (Exception ignored) {
            }
        }).start();
    }

    private void showMediaOtherSheet(Tab tab, java.util.List<MediaItem> other) {
        Sheet sheet = sheet();
        sheet.title("Lainnya (tersaring)", Ui.host(tab.url));
        for (MediaItem item : other) {
            sheet.action(R.drawable.ic_video, item.displayTitle(), item.subtitle(), () -> {
                if (item.isBlob()) {
                    snack.show(getString(R.string.media_blob_note));
                } else if (item.isDash()) {
                    showDashSheet(item);
                } else if (item.isHls()) {
                    showHlsSheet(item);
                } else {
                    showMediaDownloadSheet(item);
                }
            });
        }
    }

    private void showMediaDownloadSheet(MediaItem item) {
        DownloadHub hub = DownloadHub.get(this);
        Sheet sheet = sheet();
        sheet.title(item.displayTitle(), item.subtitle());
        EditText nameField = sheet.field(R.string.download_name_hint, item.filename,
                InputType.TYPE_CLASS_TEXT);
        TextView infoRow = new TextView(this, null, 0, R.style.Text_Caption);
        int side = Ui.dp(this, 20);
        infoRow.setPadding(side, Ui.dp(this, 8), side, 0);
        infoRow.setText(getString(R.string.media_download_aria2, hub.preferredEngineName()));
        sheet.body.addView(infoRow);
        sheet.confirm(R.string.download, () -> {
            requestNotifPermissionOnce();
            String name = nameField.getText().toString().trim();
            if (name.isEmpty()) name = item.filename;
            hub.enqueue(item.url, name, item.mime, item.kind,
                    item.pageUrl, item.userAgent, null, item.origin,
                    (ok, engine, msg) -> {
                        if (ok) {
                            snack.show(getString(R.string.download_started, msg),
                                    R.string.show, () -> show(new DownloadsScreen(this)));
                        } else {
                            snack.show(msg);
                        }
                    });
            return true;
        });
        sheet.action(R.drawable.ic_info, getString(R.string.media_probe_size), null, () ->
                hub.probeMediaSize(item, (size, mime, guessedName) -> {
                    if (size > 0) item.size = size;
                    if (!mime.isEmpty()) item.mime = mime;
                    if (!guessedName.isEmpty()) item.filename = guessedName;
                    showMediaDownloadSheet(item);
                }));
        sheet.action(R.drawable.ic_copy, getString(R.string.copy_link), Ui.pretty(item.url), () -> {
            Ui.copy(this, item.url);
            snack.show(getString(R.string.copied));
        });
        sheet.action(R.drawable.ic_share, getString(R.string.share_link), null,
                () -> share(item.displayTitle(), item.url));
    }

    private void showDashSheet(MediaItem item) {
        DownloadHub hub = DownloadHub.get(this);
        Sheet sheet = sheet();
        sheet.title(item.displayTitle(), item.subtitle());
        sheet.action(R.drawable.ic_video, getString(R.string.media_dash_download),
                getString(R.string.media_dash_best), () -> {
                    requestNotifPermissionOnce();
                    startDashDownload(item, "", item.title.isEmpty() ? item.filename : item.title);
                });
        sheet.action(R.drawable.ic_layers, getString(R.string.media_dash_quality),
                getString(R.string.media_dash_loading), () -> {
                    String cookie = CookieManager.getInstance().getCookie(item.url);
                    disk.execute(() -> {
                        try {
                            DashManifest.Manifest manifest = DashDownloader.parseManifest(
                                    item.url, item.pageUrl, item.userAgent, cookie, item.origin);
                            handler.post(() -> {
                                if (manifest.dynamic) {
                                    snack.show(getString(R.string.media_dash_live));
                                    return;
                                }
                                if (manifest.encrypted) {
                                    snack.show(getString(R.string.media_dash_encrypted));
                                    return;
                                }
                                Sheet pick = sheet();
                                pick.title(getString(R.string.media_dash_quality),
                                        item.displayTitle());
                                if (manifest.videos.isEmpty()) {
                                    pick.action(R.drawable.ic_audio, manifest.audios.get(0).label(),
                                            Ui.host(item.url), () -> startDashDownload(item, "",
                                                    item.title.isEmpty() ? item.filename : item.title));
                                } else {
                                    for (DashManifest.Representation v : manifest.videos) {
                                        pick.action(R.drawable.ic_video, v.label(),
                                                Ui.host(item.url), () -> {
                                                    requestNotifPermissionOnce();
                                                    String base = (item.title.isEmpty()
                                                            ? item.filename : item.title)
                                                            + (v.height > 0 ? " " + v.height + "p" : "");
                                                    startDashDownload(item, v.id, base);
                                                });
                                    }
                                }
                            });
                        } catch (Exception error) {
                            handler.post(() -> snack.show(error.getMessage() == null
                                    ? getString(R.string.download_failed) : error.getMessage()));
                        }
                    });
                });
        sheet.action(R.drawable.ic_bolt, getString(R.string.media_dash_raw), null, () ->
                hub.enqueue(item.url, item.filename, item.mime, "stream",
                        item.pageUrl, item.userAgent, null, item.origin,
                        (ok, engine, msg) -> snack.show(
                                ok ? getString(R.string.download_started, msg) : msg)));
        sheet.action(R.drawable.ic_copy, getString(R.string.copy_link), Ui.pretty(item.url), () -> {
            Ui.copy(this, item.url);
            snack.show(getString(R.string.copied));
        });
    }

    private void startDashDownload(MediaItem item, String videoId, String baseName) {
        DownloadHub.get(this).enqueueDash(item.url, baseName, videoId,
                item.pageUrl, item.userAgent, item.origin, (ok, engine, msg) -> {
                    if (ok) {
                        snack.show(getString(R.string.download_started, msg),
                                R.string.show, () -> show(new DownloadsScreen(this)));
                    } else {
                        snack.show(msg);
                    }
                });
    }

    private void showHlsSheet(MediaItem item) {
        DownloadHub hub = DownloadHub.get(this);
        Sheet sheet = sheet();
        sheet.title(item.displayTitle(), item.subtitle());
        sheet.action(R.drawable.ic_video, getString(R.string.media_hls_download),
                getString(R.string.media_hls_best), () -> {
                    requestNotifPermissionOnce();
                    hub.enqueueHls(item.url, item.title.isEmpty() ? item.filename : item.title,
                            item.pageUrl, item.userAgent, item.origin,
                            (ok, engine, msg) -> {
                                if (ok) {
                                    snack.show(getString(R.string.download_started, msg),
                                            R.string.show, () -> show(new DownloadsScreen(this)));
                                } else {
                                    snack.show(msg);
                                }
                            });
                });
        sheet.action(R.drawable.ic_layers, getString(R.string.media_hls_quality),
                getString(R.string.media_hls_loading), () -> {
                    String cookie = CookieManager.getInstance().getCookie(item.url);
                    disk.execute(() -> {
                        try {
                            HlsDownloader.Playlist playlist = HlsDownloader.parsePlaylist(
                                    item.url, item.pageUrl, item.userAgent, cookie, item.origin);
                            handler.post(() -> {
                                if (playlist.encrypted) {
                                    snack.show(getString(R.string.media_hls_encrypted));
                                    return;
                                }
                                if (playlist.isMaster()) {
                                    Sheet pick = sheet();
                                    pick.title(getString(R.string.media_hls_quality),
                                            item.displayTitle());
                                    for (HlsDownloader.Variant v : playlist.variants) {
                                        pick.action(R.drawable.ic_video, v.label(),
                                                Ui.host(v.url), () -> {
                                                    requestNotifPermissionOnce();
                                                    String base = (item.title.isEmpty()
                                                            ? item.filename : item.title)
                                                            + (v.height > 0 ? " " + v.height + "p" : "");
                                                    hub.enqueueHls(v.url, base, item.pageUrl,
                                                            item.userAgent, item.origin,
                                                            (ok, engine, msg) -> snack.show(
                                                                    ok ? getString(R.string.download_started, msg) : msg,
                                                                    R.string.show,
                                                                    () -> show(new DownloadsScreen(this))));
                                                });
                                    }
                                } else if (!playlist.segments.isEmpty()) {
                                    hub.enqueueHls(item.url, item.title.isEmpty()
                                                    ? item.filename : item.title,
                                            item.pageUrl, item.userAgent, item.origin,
                                            (ok, engine, msg) -> snack.show(
                                                    ok ? getString(R.string.download_started, msg) : msg,
                                                    R.string.show,
                                                    () -> show(new DownloadsScreen(this))));
                                } else {
                                    snack.show(getString(R.string.media_hls_empty));
                                }
                            });
                        } catch (Exception error) {
                            handler.post(() -> snack.show(getString(R.string.download_failed)));
                        }
                    });
                });
        sheet.action(R.drawable.ic_bolt, getString(R.string.media_hls_raw), null, () ->
                hub.enqueue(item.url, item.filename, item.mime, "stream",
                        item.pageUrl, item.userAgent, null, item.origin,
                        (ok, engine, msg) -> snack.show(
                                ok ? getString(R.string.download_started, msg) : msg)));
        sheet.action(R.drawable.ic_copy, getString(R.string.copy_link), Ui.pretty(item.url), () -> {
            Ui.copy(this, item.url);
            snack.show(getString(R.string.copied));
        });
    }

    void askDownload(String url, String agent, String disposition, String type,
                     String cookie, String referer) {
        if (!Ui.isWeb(url)) {
            snack.show(getString(R.string.download_failed));
            return;
        }
        String guessed = URLUtil.guessFileName(url, disposition, type);
        DownloadHub hub = DownloadHub.get(this);
        Sheet sheet = sheet();
        sheet.title(getString(R.string.download_ask),
                guessed + "\n" + Ui.host(url) + " • " + hub.preferredEngineName());
        sheet.confirm(R.string.download, () -> {
            download(url, agent, disposition, type, cookie, referer, kindFromMime(type));
            return true;
        });
    }

    private void download(String url, String agent, String disposition, String type,
                          String cookie, String referer, String kind) {
        requestNotifPermissionOnce();
        String name = URLUtil.guessFileName(url, disposition, type);
        DownloadHub.get(this).enqueue(url, name, type, kind, referer, agent, cookie, "",
                (ok, engine, msg) -> {
                    if (ok) {
                        snack.show(getString(R.string.download_started, msg),
                                R.string.show, () -> show(new DownloadsScreen(this)));
                    } else {
                        snack.show(msg);
                    }
                });
    }

    private static String kindFromMime(String mime) {
        if (mime == null) return "file";
        String lower = mime.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("video/")) return "video";
        if (lower.startsWith("audio/")) return "audio";
        if (lower.contains("mpegurl") || lower.contains("dash")) return "stream";
        return "file";
    }

    private void requestNotifPermissionOnce() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
        }
    }

    boolean pickFile(ValueCallback<Uri[]> result, Intent intent) {
        if (fileResult != null) fileResult.onReceiveValue(null);
        fileResult = result;
        try {
            startActivityForResult(intent, PICK_FILE);
            return true;
        } catch (ActivityNotFoundException error) {
            fileResult = null;
            snack.show(getString(R.string.no_app));
            return false;
        }
    }

    @Override
    protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request != PICK_FILE || fileResult == null) return;
        Uri[] files = null;
        if (code == RESULT_OK && data != null && data.getClipData() != null) {
            files = new Uri[data.getClipData().getItemCount()];
            for (int i = 0; i < files.length; i++) {
                files[i] = data.getClipData().getItemAt(i).getUri();
            }
        } else {
            files = WebChromeClient.FileChooserParams.parseResult(code, data);
        }
        fileResult.onReceiveValue(files);
        fileResult = null;
    }

    @SuppressWarnings("deprecation")
    void enterFullscreen(View view, WebChromeClient.CustomViewCallback callback) {
        if (fullscreenCallback != null) {
            callback.onCustomViewHidden();
            return;
        }
        fullscreenCallback = callback;
        fullscreen.addView(view, new FrameLayout.LayoutParams(-1, -1));
        fullscreen.setVisibility(View.VISIBLE);
        fullscreen.setKeepScreenOn(true);
        getWindow().getDecorView().setSystemUiVisibility(
                getWindow().getDecorView().getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @SuppressWarnings("deprecation")
    void exitFullscreen() {
        if (fullscreenCallback == null) return;
        WebChromeClient.CustomViewCallback callback = fullscreenCallback;
        fullscreenCallback = null;
        fullscreen.removeAllViews();
        fullscreen.setVisibility(View.GONE);
        fullscreen.setKeepScreenOn(false);
        getWindow().getDecorView().setSystemUiVisibility(
                getWindow().getDecorView().getSystemUiVisibility()
                        & ~(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY));
        callback.onCustomViewHidden();
    }

    /** Menghitung PSS memakan waktu, jadi dikerjakan di luar thread utama. */
    void measureRam(LongConsumer done) {
        disk.execute(() -> {
            long megabytes = Debug.getPss() / 1024;
            handler.post(() -> done.accept(megabytes));
        });
    }

    String version() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception error) {
            return "";
        }
    }

    // Siklus hidup

    @Override
    public void onBackPressed() {
        if (fullscreenCallback != null) {
            exitFullscreen();
            return;
        }
        Sheet sheet = Sheet.top(sheets);
        if (sheet != null) sheet.close();
        else if (screen != null) closeScreen();
        else if (finding) stopFinding();
        else if (!goBack()) moveTaskToBack(true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (active.web != null) active.web.onPause();
        prefs.saveSession(tabs, tabs.indexOf(active));
        CookieManager.getInstance().flush();
        handler.removeCallbacks(flush);
        flush.run();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (active.web != null && !active.home) active.web.onResume();
    }

    @Override
    protected void onDestroy() {
        exitFullscreen();
        if (isChangingConfigurations()) {
            for (Tab tab : tabs) Pages.sleep(tab);
            carriedTabs = new ArrayList<>(tabs);
            carriedActive = tabs.indexOf(active);
        } else {
            for (Tab tab : tabs) Pages.destroy(tab);
        }
        handler.removeCallbacksAndMessages(null);
        disk.shutdown();
        super.onDestroy();
    }
}
