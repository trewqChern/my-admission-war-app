package com.trewqchern.myadmissionwar;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final String PREFS_NAME = "maw_app_prefs";
    private static final String KEY_CUSTOM_URLS = "custom_urls_json";
    private static final String KEY_KEEP_AWAKE = "keep_awake";
    private static final String KEY_LAST_SYNC = "last_full_sync_ms";
    private static final long AUTO_SYNC_INTERVAL_MS = 15 * 60 * 1000L; // 15 min throttle
    private static final int FILE_CHOOSER_REQ = 4201;

    private LinearLayout topBar;
    private WebView webView;
    private ProgressBar progressBar;
    private TextView statusDot;
    private TextView titleView;
    private Button btnSync;
    private Button btnExitFullscreen;
    private LinearLayout errorOverlay;
    private TextView errorMsgView;

    private OfflineCacheManager cacheManager;
    private SyncEngine syncEngine;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, String> customTitleByUrl = Collections.synchronizedMap(new LinkedHashMap<>());
    private final AtomicBoolean bypassCacheNextLoad = new AtomicBoolean(false);
    private boolean autoSyncScheduled = false;
    private boolean isFullscreen = false;
    private boolean keepAwake = true;
    private String lastRequestedUrl = SyncEngine.HUB_URL;
    private ConnectivityManager.NetworkCallback networkCallback;
    private ValueCallback<Uri[]> fileUploadCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        cacheManager = new OfflineCacheManager(this);
        syncEngine = new SyncEngine(cacheManager);
        loadSavedPrefs();
        applyKeepAwake();

        buildUi();
        setupWebView();
        registerNetworkMonitor();

        // Instant load from RAM/disk cache if available, else live online
        webView.loadUrl(SyncEngine.HUB_URL);
    }

    private void loadSavedPrefs() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        keepAwake = prefs.getBoolean(KEY_KEEP_AWAKE, true);
        String raw = prefs.getString(KEY_CUSTOM_URLS, "[]");
        parseAndRegisterCustomUrls(raw, false);
    }

    private void applyKeepAwake() {
        if (keepAwake) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void parseAndRegisterCustomUrls(String jsonStr, boolean persist) {
        if (jsonStr == null || jsonStr.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(jsonStr);
            Map<String, String> fresh = new LinkedHashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                Object item = arr.opt(i);
                String u = null;
                String t = null;
                if (item instanceof JSONObject) {
                    JSONObject obj = (JSONObject) item;
                    u = obj.optString("url", "");
                    t = obj.optString("title", "");
                } else if (item instanceof String) {
                    u = (String) item;
                }
                if (u != null && u.startsWith("https://")) {
                    String norm = OfflineCacheManager.normalizeUrl(u);
                    fresh.put(norm, (t != null && !t.isEmpty()) ? t : norm);
                    syncEngine.registerAllowedUrl(norm);
                }
            }
            customTitleByUrl.clear();
            customTitleByUrl.putAll(fresh);
            if (persist) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_CUSTOM_URLS, jsonStr)
                    .apply();
            }
        } catch (Exception ignored) {}
    }

    private class AppJsBridge {
        @JavascriptInterface
        public void updateCustomLinks(String jsonStr) {
            parseAndRegisterCustomUrls(jsonStr, true);
            if (isOnline()) {
                for (String u : new LinkedHashSet<>(customTitleByUrl.keySet())) {
                    if (!cacheManager.hasCached(u)) {
                        syncEngine.cacheSingleUrlAsync(u);
                    }
                }
            }
        }

        @JavascriptInterface
        public void triggerSync() {
            mainHandler.post(() -> MainActivity.this.triggerSync(false, true));
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#090A0E"));
        topBar.setPadding(dp(6), dp(4), dp(6), dp(4));
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

        Button btnBack = makeBarButton("←");
        btnBack.setOnClickListener(v -> {
            if (webView.canGoBack()) webView.goBack();
        });

        Button btnHome = makeBarButton("⌂");
        btnHome.setOnClickListener(v -> {
            hideErrorOverlay();
            webView.loadUrl(SyncEngine.HUB_URL);
        });

        statusDot = new TextView(this);
        statusDot.setText("●");
        statusDot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        statusDot.setPadding(dp(4), 0, dp(4), 0);

        // Tap title to open Quick App Switcher!
        titleView = new TextView(this);
        titleView.setText("My Admission War ▾");
        titleView.setTextColor(Color.parseColor("#F4F4F5"));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(2), 0, dp(4), 0);
        titleView.setLayoutParams(titleLp);
        titleView.setOnClickListener(v -> showQuickSwitcher());

        btnSync = new Button(this);
        btnSync.setText("Sync");
        btnSync.setAllCaps(false);
        btnSync.setTextColor(Color.parseColor("#E4E4E7"));
        btnSync.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btnSync.setPadding(dp(9), dp(4), dp(9), dp(4));
        btnSync.setMinHeight(0);
        btnSync.setMinimumHeight(0);
        btnSync.setMinWidth(0);
        btnSync.setMinimumWidth(0);
        GradientDrawable syncBg = new GradientDrawable();
        syncBg.setColor(Color.parseColor("#181A22"));
        syncBg.setCornerRadius(dp(8));
        syncBg.setStroke(dp(1), Color.parseColor("#2E3240"));
        btnSync.setBackground(syncBg);
        btnSync.setOnClickListener(v -> triggerSync(false, true));
        btnSync.setOnLongClickListener(v -> {
            cacheManager.clearAll();
            Toast.makeText(this, "Cache cleared. Re-syncing...", Toast.LENGTH_SHORT).show();
            triggerSync(true, true);
            return true;
        });

        Button btnFull = makeBarButton("⛶");
        btnFull.setOnClickListener(v -> setFullscreenMode(true));

        Button btnMenu = makeBarButton("⋮");
        btnMenu.setOnClickListener(this::showOverflowMenu);

        topBar.addView(btnBack);
        topBar.addView(btnHome);
        topBar.addView(statusDot);
        topBar.addView(titleView);
        topBar.addView(btnSync);
        topBar.addView(btnFull);
        topBar.addView(btnMenu);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setVisibility(View.GONE);
        progressBar.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(2)));

        FrameLayout contentFrame = new FrameLayout(this);
        contentFrame.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        contentFrame.setBackgroundColor(Color.BLACK);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Subtle floating Exit Fullscreen pill (bottom-right)
        btnExitFullscreen = new Button(this);
        btnExitFullscreen.setText("✕ Bar");
        btnExitFullscreen.setAllCaps(false);
        btnExitFullscreen.setTextColor(Color.parseColor("#E4E4E7"));
        btnExitFullscreen.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnExitFullscreen.setPadding(dp(10), dp(4), dp(10), dp(4));
        btnExitFullscreen.setMinHeight(0);
        btnExitFullscreen.setMinimumHeight(0);
        btnExitFullscreen.setMinWidth(0);
        btnExitFullscreen.setMinimumWidth(0);
        GradientDrawable exitBg = new GradientDrawable();
        exitBg.setColor(Color.parseColor("#CC111318"));
        exitBg.setCornerRadius(dp(16));
        exitBg.setStroke(dp(1), Color.parseColor("#44FFFFFF"));
        btnExitFullscreen.setBackground(exitBg);
        btnExitFullscreen.setVisibility(View.GONE);
        FrameLayout.LayoutParams exitLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
        exitLp.setMargins(0, 0, dp(12), dp(14));
        btnExitFullscreen.setLayoutParams(exitLp);
        btnExitFullscreen.setOnClickListener(v -> setFullscreenMode(false));

        errorOverlay = new LinearLayout(this);
        errorOverlay.setOrientation(LinearLayout.VERTICAL);
        errorOverlay.setGravity(Gravity.CENTER);
        errorOverlay.setBackgroundColor(Color.parseColor("#07080A"));
        errorOverlay.setPadding(dp(24), dp(24), dp(24), dp(24));
        errorOverlay.setVisibility(View.GONE);
        errorOverlay.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView errTitle = new TextView(this);
        errTitle.setText("Page Not Available Offline");
        errTitle.setTextColor(Color.WHITE);
        errTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        errTitle.setTypeface(Typeface.DEFAULT_BOLD);
        errTitle.setGravity(Gravity.CENTER);

        errorMsgView = new TextView(this);
        errorMsgView.setText("Connect to the internet once and tap Sync to save all sites offline.");
        errorMsgView.setTextColor(Color.parseColor("#A1A1AA"));
        errorMsgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        errorMsgView.setGravity(Gravity.CENTER);
        errorMsgView.setPadding(0, dp(10), 0, dp(20));

        LinearLayout errBtns = new LinearLayout(this);
        errBtns.setOrientation(LinearLayout.HORIZONTAL);
        errBtns.setGravity(Gravity.CENTER);

        Button btnRetry = new Button(this);
        btnRetry.setText("Retry");
        btnRetry.setAllCaps(false);
        btnRetry.setTextColor(Color.BLACK);
        btnRetry.setBackgroundColor(Color.WHITE);
        btnRetry.setPadding(dp(20), dp(8), dp(20), dp(8));
        btnRetry.setOnClickListener(v -> {
            hideErrorOverlay();
            webView.loadUrl(lastRequestedUrl);
        });

        Button btnErrHome = new Button(this);
        btnErrHome.setText("Home");
        btnErrHome.setAllCaps(false);
        btnErrHome.setTextColor(Color.WHITE);
        btnErrHome.setBackgroundColor(Color.parseColor("#27272A"));
        btnErrHome.setPadding(dp(20), dp(8), dp(20), dp(8));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.setMargins(dp(12), 0, 0, 0);
        btnErrHome.setLayoutParams(hp);
        btnErrHome.setOnClickListener(v -> {
            hideErrorOverlay();
            webView.loadUrl(SyncEngine.HUB_URL);
        });

        errBtns.addView(btnRetry);
        errBtns.addView(btnErrHome);
        errorOverlay.addView(errTitle);
        errorOverlay.addView(errorMsgView);
        errorOverlay.addView(errBtns);

        contentFrame.addView(webView);
        contentFrame.addView(errorOverlay);
        contentFrame.addView(btnExitFullscreen);

        root.addView(topBar);
        root.addView(progressBar);
        root.addView(contentFrame);
        setContentView(root);
        updateOnlineIndicator();
    }

    private void showQuickSwitcher() {
        List<SyncEngine.AppShortcut> shortcuts = syncEngine.getQuickShortcuts(customTitleByUrl);
        String[] labels = new String[shortcuts.size()];
        for (int i = 0; i < shortcuts.size(); i++) {
            labels[i] = shortcuts.get(i).title;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Quick Switch App")
            .setItems(labels, (dialog, which) -> {
                hideErrorOverlay();
                webView.loadUrl(shortcuts.get(which).url);
            })
            .show();
    }

    private void showOverflowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "Quick Switch App");
        menu.getMenu().add(0, 2, 1, "Reload Live (Fresh)");
        menu.getMenu().add(0, 3, 2, keepAwake ? "✓ Keep Screen Awake" : "Keep Screen Awake");
        menu.getMenu().add(0, 4, 3, isFullscreen ? "Exit Fullscreen" : "Fullscreen Study Mode");
        long mbTenths = (cacheManager.getCachedTotalBytes() * 10L) / (1024L * 1024L);
        String sizeStr = (mbTenths / 10) + "." + (mbTenths % 10) + " MB";
        menu.getMenu().add(0, 5, 4, "Cache Info (" + cacheManager.getCachedFileCount() + " files • " + sizeStr + ")");
        menu.getMenu().add(0, 6, 5, "Clear Offline Cache & Re-sync");
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                showQuickSwitcher();
            } else if (id == 2) {
                if (isOnline()) {
                    bypassCacheNextLoad.set(true);
                    webView.reload();
                    Toast.makeText(this, "Reloading live...", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Offline — showing cached page", Toast.LENGTH_SHORT).show();
                }
            } else if (id == 3) {
                keepAwake = !keepAwake;
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putBoolean(KEY_KEEP_AWAKE, keepAwake).apply();
                applyKeepAwake();
                Toast.makeText(this, keepAwake ? "Screen will stay awake while studying" : "Normal screen timeout restored", Toast.LENGTH_SHORT).show();
            } else if (id == 4) {
                setFullscreenMode(!isFullscreen);
            } else if (id == 5) {
                Toast.makeText(this, cacheManager.getCachedFileCount() + " files cached (" + sizeStr + ")", Toast.LENGTH_LONG).show();
            } else if (id == 6) {
                cacheManager.clearAll();
                Toast.makeText(this, "Cache cleared. Re-syncing...", Toast.LENGTH_SHORT).show();
                triggerSync(true, true);
            }
            return true;
        });
        menu.show();
    }

    private void setFullscreenMode(boolean enable) {
        isFullscreen = enable;
        topBar.setVisibility(enable ? View.GONE : View.VISIBLE);
        btnExitFullscreen.setVisibility(enable ? View.VISIBLE : View.GONE);
        View decor = getWindow().getDecorView();
        if (enable) {
            decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    private Button makeBarButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#D4D4D8"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(dp(7), dp(2), dp(7), dp(2));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(dp(32));
        b.setMinimumWidth(dp(32));
        return b;
    }

    private void setupWebView() {
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        ws.setSupportMultipleWindows(false);

        webView.addJavascriptInterface(new AppJsBridge(), "AdmissionWarApp");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                }
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title != null && !title.trim().isEmpty() && !title.startsWith("http")) {
                    String clean = title.trim();
                    if (clean.length() > 24) clean = clean.substring(0, 23) + "…";
                    titleView.setText(clean + " ▾");
                }
            }

            // Enables <input type="file"> for JSON Backup Restore inside study apps!
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (fileUploadCallback != null) {
                    fileUploadCallback.onReceiveValue(null);
                }
                fileUploadCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    startActivityForResult(intent, FILE_CHOOSER_REQ);
                    return true;
                } catch (Exception e) {
                    fileUploadCallback = null;
                    return false;
                }
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String url = uri.toString();
                String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";

                if (syncEngine.isAllowedInAppHost(host) || cacheManager.hasCached(url)) {
                    lastRequestedUrl = url;
                    hideErrorOverlay();
                    view.loadUrl(url);
                    return true;
                }

                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                lastRequestedUrl = url;
                hideErrorOverlay();
                progressBar.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progressBar.setVisibility(View.GONE);
                bypassCacheNextLoad.set(false);

                if (url != null && url.startsWith(SyncEngine.HUB_URL)) {
                    view.evaluateJavascript(
                        "(function(){try{return localStorage.getItem('maw_custom_links_v1')||'[]';}catch(e){return '[]';}})();",
                        value -> {
                            if (value != null && value.length() >= 2 && value.startsWith("\"")) {
                                try {
                                    String unescaped = new JSONArray("[" + value + "]").getString(0);
                                    parseAndRegisterCustomUrls(unescaped, true);
                                } catch (Exception ignored) {}
                            }
                        }
                    );
                } else if (url != null && url.startsWith("https://") && isOnline()) {
                    if (!cacheManager.hasCached(url)) {
                        syncEngine.cacheSingleUrlAsync(url);
                    }
                }

                // Smart throttled auto-sync: runs immediately if cache is empty, or every 15 min
                if (!autoSyncScheduled && isOnline()) {
                    autoSyncScheduled = true;
                    long lastSync = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getLong(KEY_LAST_SYNC, 0L);
                    boolean needsSync = (cacheManager.getCachedFileCount() < 5)
                        || (System.currentTimeMillis() - lastSync > AUTO_SYNC_INTERVAL_MS);
                    if (needsSync) {
                        mainHandler.postDelayed(() -> triggerSync(false, false), 1500);
                    }
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    String failedUrl = request.getUrl().toString();
                    if (!cacheManager.hasCached(failedUrl)) {
                        showErrorOverlay("Could not load " + failedUrl + ".\nGo online once and tap Sync to save all sites offline.");
                    }
                }
            }

            /**
             * INSTANT CACHE-FIRST + STALE-WHILE-REVALIDATE (SWR):
             * - Live /api/* calls ALWAYS pass straight through to Cloudflare Workers KV / Gemini AI.
             * - Cached static & app pages serve in <5ms from RAM/disk EVEN WHEN ONLINE,
             *   while silently revalidating ETag in the background so updates arrive automatically!
             * - First-ever uncached visit loads natively via Chromium (zero black-screen race).
             */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request == null || !"GET".equalsIgnoreCase(request.getMethod())) {
                    return null;
                }
                Uri uri = request.getUrl();
                String url = uri.toString();
                String lower = url.toLowerCase(Locale.US);

                if (lower.contains("/api/") || !lower.startsWith("https://")) {
                    return null;
                }

                boolean online = isOnline();
                if (online && bypassCacheNextLoad.get()) {
                    syncEngine.revalidateInBackground(url);
                    return null;
                }

                WebResourceResponse cached = cacheManager.getCachedResponse(url);
                if (cached != null) {
                    if (online) {
                        syncEngine.revalidateInBackground(url);
                    }
                    return cached;
                }

                // Not yet cached: let Chromium load natively when online
                return null;
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQ && fileUploadCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                Uri uri = data.getData();
                if (uri != null) results = new Uri[]{uri};
            }
            fileUploadCallback.onReceiveValue(results);
            fileUploadCallback = null;
        }
    }

    private void triggerSync(boolean forceRefresh, boolean showToast) {
        if (!isOnline()) {
            if (showToast) {
                Toast.makeText(this, "Offline — " + cacheManager.getCachedFileCount() + " files cached", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (syncEngine.isRunning()) return;

        mainHandler.post(() -> btnSync.setText("Sync..."));
        Set<String> customSnapshot = new LinkedHashSet<>(customTitleByUrl.keySet());
        syncEngine.syncAll(customSnapshot, forceRefresh, new SyncEngine.Callback() {
            @Override
            public void onProgress(int done, int total, String message) {
                mainHandler.post(() -> btnSync.setText(done + "/" + total));
            }

            @Override
            public void onComplete(int okCount, int totalCount, boolean hadError) {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                    .apply();
                mainHandler.post(() -> {
                    btnSync.setText("Sync");
                    updateOnlineIndicator();
                    if (showToast) {
                        String msg = hadError
                            ? "Sync incomplete (" + okCount + "/" + totalCount + ")"
                            : "Ready offline (" + okCount + " files cached)";
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private boolean isOnline() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network net = cm.getActiveNetwork();
        if (net == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void updateOnlineIndicator() {
        boolean online = isOnline();
        statusDot.setTextColor(online ? Color.parseColor("#10B981") : Color.parseColor("#F59E0B"));
    }

    private void registerNetworkMonitor() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                mainHandler.post(() -> {
                    updateOnlineIndicator();
                    long lastSync = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getLong(KEY_LAST_SYNC, 0L);
                    if (System.currentTimeMillis() - lastSync > AUTO_SYNC_INTERVAL_MS) {
                        triggerSync(false, false);
                    }
                });
            }

            @Override
            public void onLost(Network network) {
                mainHandler.post(() -> updateOnlineIndicator());
            }
        };
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().build(), networkCallback);
        } catch (Exception ignored) {}
    }

    private void showErrorOverlay(String msg) {
        mainHandler.post(() -> {
            errorMsgView.setText(msg);
            errorOverlay.setVisibility(View.VISIBLE);
        });
    }

    private void hideErrorOverlay() {
        mainHandler.post(() -> errorOverlay.setVisibility(View.GONE));
    }

    @Override
    public void onBackPressed() {
        if (isFullscreen) {
            setFullscreenMode(false);
            return;
        }
        if (errorOverlay.getVisibility() == View.VISIBLE) {
            hideErrorOverlay();
            if (webView.canGoBack()) {
                webView.goBack();
                return;
            }
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (networkCallback != null) {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
            }
        }
        if (webView != null) {
            webView.destroy();
        }
    }
}
