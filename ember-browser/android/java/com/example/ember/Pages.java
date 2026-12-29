package com.example.ember;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.util.Collections;

/** Membuat WebView untuk sebuah tab dan meneruskan kejadiannya ke {@link MainActivity}. */
final class Pages {
    private Pages() {
    }

    /** Hidupkan tab: pulihkan riwayatnya bila ada, kalau tidak muat url-nya. */
    static void wake(MainActivity app, Tab tab) {
        if (tab.web != null) return;
        tab.web = create(app, tab);
        Bundle state = tab.state;
        tab.state = null;
        if (state != null && tab.web.restoreState(state) != null) return;
        tab.homeAfter = Math.min(tab.homeAfter, -1);
        if (!tab.url.isEmpty()) tab.web.loadUrl(tab.url);
    }

    static void sleep(Tab tab) {
        if (tab.web == null) return;
        Bundle state = new Bundle();
        tab.state = tab.web.saveState(state) == null ? null : state;
        destroy(tab);
    }

    static void destroy(Tab tab) {
        WebView web = tab.web;
        if (web == null) return;
        tab.web = null;
        tab.loading = false;
        if (web.getParent() != null) ((android.view.ViewGroup) web.getParent()).removeView(web);
        web.stopLoading();
        web.destroy();
    }

    static void applyDesktop(WebView web, boolean desktop) {
        WebSettings settings = web.getSettings();
        settings.setUserAgentString(null);
        if (desktop) {
            String agent = settings.getUserAgentString();
            java.util.regex.Matcher chrome =
                    java.util.regex.Pattern.compile("Chrome/[\\d.]+").matcher(agent);
            settings.setUserAgentString("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) " + (chrome.find() ? chrome.group() : "Chrome/120.0.0.0")
                    + " Safari/537.36");
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private static WebView create(MainActivity app, Tab tab) {
        WebView view = new WebView(app);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        applyDesktop(view, tab.desktop);

        view.setWebViewClient(new Client(app, tab));
        view.setWebChromeClient(new Chrome(app, tab));
        view.setDownloadListener((url, agent, disposition, type, length) ->
                app.askDownload(url, agent, disposition, type,
                        CookieManager.getInstance().getCookie(url)));
        view.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
            if (app.active() == tab) app.onPageScroll(y, y - oldY);
        });
        view.setFindListener((at, count, done) -> {
            if (app.active() == tab && done) app.onFindResult(at, count);
        });
        view.setOnLongClickListener(v -> longPress(app, tab));
        return view;
    }

    private static boolean longPress(MainActivity app, Tab tab) {
        int type = tab.web.getHitTestResult().getType();
        if (type != WebView.HitTestResult.SRC_ANCHOR_TYPE
                && type != WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                && type != WebView.HitTestResult.IMAGE_TYPE) {
            return false;
        }
        String agent = tab.web.getSettings().getUserAgentString();
        Handler handler = new Handler(Looper.getMainLooper(), message -> {
            String link = message.getData().getString("url");
            String title = message.getData().getString("title");
            String image = message.getData().getString("src");
            app.showLinkSheet(tab, link, title, image, agent);
            return true;
        });
        Message message = handler.obtainMessage();
        tab.web.requestFocusNodeHref(message);
        return true;
    }

    private static final class Client extends WebViewClient {
        private final MainActivity app;
        private final Tab tab;

        Client(MainActivity app, Tab tab) {
            this.app = app;
            this.tab = tab;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            switch (scheme) {
                case "http":
                case "https":
                case "about":
                case "data":
                case "blob":
                case "javascript":
                    return false;
                default:
                    if (request.isForMainFrame() && app.active() == tab) {
                        app.askExternal(uri.toString());
                    }
                    return true;
            }
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            // Halaman yang sengaja dibuka tidak diblokir, hanya isinya.
            if (request.isForMainFrame()) return null;
            String url = request.getUrl().toString();
            if (!Core.shouldBlock(url, tab.url)) return null;
            synchronized (tab.blocked) {
                tab.blocked.merge(Ui.host(url), 1, Integer::sum);
            }
            return new WebResourceResponse("text/plain", "utf-8", 204, "No Content",
                    Collections.singletonMap("Cache-Control", "no-store"),
                    new ByteArrayInputStream(new byte[0]));
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            Tab.PageError error = tab.error;
            boolean failed = error != null && error.url.equals(url)
                    && System.currentTimeMillis() - error.at < 1000;
            if (!failed) tab.error = null;
            if (url != null) tab.url = url;
            tab.icon = app.icons.get(url);
            tab.loading = true;
            synchronized (tab.blocked) {
                tab.blocked.clear();
            }
            app.onTabChanged(tab);
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
            if (url == null || tab.error != null) return;
            tab.url = url;
            if (!reload) app.recordVisit(url, "");
            app.onTabChanged(tab);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            tab.loading = false;
            app.onTabChanged(tab);
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (!request.isForMainFrame()) return;
            int title;
            int text;
            switch (error.getErrorCode()) {
                case ERROR_HOST_LOOKUP:
                    title = R.string.err_host;
                    text = R.string.err_host_text;
                    break;
                case ERROR_TIMEOUT:
                    title = R.string.err_timeout;
                    text = R.string.err_timeout_text;
                    break;
                case ERROR_FAILED_SSL_HANDSHAKE:
                    title = R.string.err_ssl;
                    text = R.string.err_ssl_text;
                    break;
                default:
                    title = R.string.err_other;
                    text = R.string.err_other_text;
            }
            ConnectivityManager network = app.getSystemService(ConnectivityManager.class);
            if (network.getActiveNetwork() == null) {
                title = R.string.err_offline;
                text = R.string.err_offline_text;
            }
            fail(new Tab.PageError(title, text, request.getUrl().toString()));
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            handler.cancel();
            // Gambar atau skrip dari host lain cukup dibatalkan; halaman utamanya tetap tampil.
            boolean page = view.getUrl() == null
                    || Ui.host(error.getUrl()).equals(Ui.host(tab.url));
            if (page) {
                fail(new Tab.PageError(R.string.err_ssl, R.string.err_ssl_text, error.getUrl()));
            }
        }

        private void fail(Tab.PageError error) {
            tab.error = error;
            tab.url = error.url;
            tab.title = "";
            tab.loading = false;
            app.onTabChanged(tab);
        }

        @Override
        @TargetApi(26)
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (tab.web != view) return true;
            Pages.destroy(tab);
            tab.state = null;
            tab.error = app.active() == tab && !tab.home
                    ? new Tab.PageError(R.string.err_crash, R.string.err_crash_text, tab.url)
                    : null;
            app.onTabChanged(tab);
            return true;
        }
    }

    private static final class Chrome extends WebChromeClient {
        private final MainActivity app;
        private final Tab tab;

        Chrome(MainActivity app, Tab tab) {
            this.app = app;
            this.tab = tab;
        }

        @Override
        public void onProgressChanged(WebView view, int progress) {
            tab.progress = progress;
            tab.loading = progress < 100;
            app.onTabProgress(tab);
        }

        @Override
        public void onReceivedTitle(WebView view, String title) {
            if (tab.error != null) return;
            tab.title = title == null ? "" : title;
            String url = view.getUrl();
            if (url != null) Core.titleVisit(url, tab.title);
        }

        @Override
        public void onReceivedIcon(WebView view, Bitmap icon) {
            app.icons.put(tab.url, icon);
            tab.icon = app.icons.get(tab.url);
        }

        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            app.enterFullscreen(view, callback);
        }

        @Override
        public void onHideCustomView() {
            app.exitFullscreen();
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> result,
                                         FileChooserParams params) {
            Intent intent = params.createIntent();
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            return app.pickFile(result, intent);
        }
    }
}
