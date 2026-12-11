package com.trewqchern.myadmissionwar;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SyncEngine {
    public static final String HUB_URL = "https://trewqchern.github.io/";
    public static final String GITHUB_OWNER = "trewqChern";

    public interface Callback {
        void onProgress(int done, int total, String message);
        void onComplete(int okCount, int totalCount, boolean hadError);
    }

    public static class AppShortcut {
        public final String title;
        public final String url;
        public AppShortcut(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    private final OfflineCacheManager cache;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService workerPool = Executors.newFixedThreadPool(6);
    private final ExecutorService bgRevalidatePool = Executors.newFixedThreadPool(2);
    private final Set<String> knownHosts = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> inFlightReval = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public SyncEngine(OfflineCacheManager cache) {
        this.cache = cache;
        knownHosts.add("trewqchern.github.io");
    }

    public boolean isRunning() {
        return running.get();
    }

    public void registerAllowedUrl(String rawUrl) {
        if (rawUrl == null || !rawUrl.startsWith("https://")) return;
        try {
            String host = Uri.parse(rawUrl).getHost();
            if (host != null && !host.isEmpty()) {
                String h = host.toLowerCase(Locale.US);
                if (!h.equals("github.com") && !h.equals("www.github.com")) {
                    knownHosts.add(h);
                }
            }
        } catch (Exception ignored) {}
    }

    public boolean isAllowedInAppHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(Locale.US);
        if (h.equals("github.com") || h.equals("www.github.com")) return false;
        if (h.endsWith("trewqchern.github.io") || h.endsWith(".workers.dev")) return true;
        return knownHosts.contains(h);
    }

    /**
     * Stale-While-Revalidate background refresh (throttled per URL, deduplicated).
     */
    public void revalidateInBackground(final String rawUrl) {
        if (rawUrl == null || !rawUrl.startsWith("https://")) return;
        if (rawUrl.toLowerCase(Locale.US).contains("/api/")) return;
        final String norm = OfflineCacheManager.normalizeUrl(rawUrl);
        if (!cache.shouldRevalidate(norm)) return;
        if (!inFlightReval.add(norm)) return;
        bgRevalidatePool.execute(() -> {
            try {
                cache.fetchAndCache(norm, false);
            } finally {
                inFlightReval.remove(norm);
            }
        });
    }

    public void cacheSingleUrlAsync(final String url) {
        if (url == null || !url.startsWith("https://") || url.toLowerCase(Locale.US).contains("/api/")) return;
        bgRevalidatePool.execute(() -> {
            boolean ok = cache.fetchAndCache(url, false);
            if (ok) {
                String text = cache.getCachedText(url);
                if (text != null && (text.contains("<html") || text.contains("<!DOCTYPE") || text.contains("<script"))) {
                    Set<String> assets = new LinkedHashSet<>();
                    extractPageAssets(text, url, assets);
                    for (String a : assets) {
                        cache.fetchAndCache(a, false);
                    }
                }
            }
        });
    }

    /**
     * Extracts Quick Switcher shortcuts directly from cached Hub HTML + custom links.
     */
    public List<AppShortcut> getQuickShortcuts(Map<String, String> customTitleByUrl) {
        List<AppShortcut> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        list.add(new AppShortcut("My Admission War (Hub)", HUB_URL));
        seen.add(OfflineCacheManager.normalizeUrl(HUB_URL));

        String hubHtml = cache.getCachedText(HUB_URL);
        if (hubHtml != null) {
            Pattern p = Pattern.compile("title\\s*:\\s*(['\"])(.*?)\\1[\\s\\S]{0,420}?url\\s*:\\s*['\"](https://[^'\"]+)['\"]");
            Matcher m = p.matcher(hubHtml);
            while (m.find()) {
                String t = m.group(2).trim();
                String u = OfflineCacheManager.normalizeUrl(m.group(3));
                registerAllowedUrl(u);
                if (seen.add(u)) {
                    list.add(new AppShortcut(t, u));
                }
            }
        }
        if (customTitleByUrl != null) {
            for (Map.Entry<String, String> e : customTitleByUrl.entrySet()) {
                String u = OfflineCacheManager.normalizeUrl(e.getKey());
                registerAllowedUrl(u);
                if (seen.add(u)) {
                    list.add(new AppShortcut(e.getValue(), u));
                }
            }
        }
        return list;
    }

    public void syncAll(final Set<String> customUrls, final boolean forceRefresh, final Callback cb) {
        if (!running.compareAndSet(false, true)) return;
        workerPool.execute(() -> {
            try {
                if (cb != null) cb.onProgress(0, 1, "Discovering...");

                boolean hubOk = cache.fetchAndCache(HUB_URL, forceRefresh);
                String hubHtml = cache.getCachedText(HUB_URL);
                if (hubHtml == null || hubHtml.isEmpty()) {
                    running.set(false);
                    if (cb != null) cb.onComplete(0, 1, true);
                    return;
                }

                Set<String> urlsToCache = new LinkedHashSet<>();
                Set<String> githubRepos = new LinkedHashSet<>();
                githubRepos.add("trewqChern.github.io");

                extractHubUrls(hubHtml, urlsToCache, githubRepos);

                if (customUrls != null) {
                    for (String cu : customUrls) {
                        if (cu != null && cu.startsWith("https://")) {
                            String norm = OfflineCacheManager.normalizeUrl(cu);
                            urlsToCache.add(norm);
                            registerAllowedUrl(norm);
                        }
                    }
                }

                // Parallel GitHub Trees API discovery
                List<Future<?>> repoFutures = new ArrayList<>();
                for (final String repoName : new ArrayList<>(githubRepos)) {
                    repoFutures.add(workerPool.submit(() -> {
                        Set<String> found = new LinkedHashSet<>();
                        discoverRepoPagesFiles(repoName, found);
                        synchronized (urlsToCache) {
                            urlsToCache.addAll(found);
                        }
                    }));
                }
                for (Future<?> rf : repoFutures) {
                    try { rf.get(); } catch (Exception ignored) {}
                }

                List<String> firstPass = new ArrayList<>(urlsToCache);
                AtomicInteger done = new AtomicInteger(0);
                AtomicInteger ok = new AtomicInteger(hubOk ? 1 : 0);
                final int firstTotal = firstPass.size() + 1;
                int total = firstTotal;
                if (cb != null) cb.onProgress(1, firstTotal, "1/" + firstTotal);

                Set<String> extraAssets = new LinkedHashSet<>();
                List<Future<?>> futures = new ArrayList<>();
                for (final String target : firstPass) {
                    futures.add(workerPool.submit(() -> {
                        boolean res = cache.fetchAndCache(target, forceRefresh);
                        if (res) {
                            ok.incrementAndGet();
                            String lower = target.toLowerCase(Locale.US);
                            if (lower.endsWith("/") || lower.endsWith(".html") || !lower.substring(lower.lastIndexOf('/') + 1).contains(".")) {
                                String pageText = cache.getCachedText(target);
                                if (pageText != null && (pageText.contains("<html") || pageText.contains("<!DOCTYPE") || pageText.contains("<script"))) {
                                    Set<String> localAssets = new LinkedHashSet<>();
                                    extractPageAssets(pageText, target, localAssets);
                                    synchronized (extraAssets) {
                                        extraAssets.addAll(localAssets);
                                    }
                                }
                            } else if (lower.startsWith("https://fonts.googleapis.com/css")) {
                                String cssText = cache.getCachedText(target);
                                if (cssText != null) {
                                    Set<String> fontUrls = new LinkedHashSet<>();
                                    extractFontUrlsFromCss(cssText, fontUrls);
                                    synchronized (extraAssets) {
                                        extraAssets.addAll(fontUrls);
                                    }
                                }
                            }
                        }
                        int d = done.incrementAndGet() + 1;
                        if (cb != null) cb.onProgress(d, firstTotal, d + "/" + firstTotal);
                    }));
                }
                for (Future<?> f : futures) {
                    try { f.get(); } catch (Exception ignored) {}
                }

                extraAssets.removeAll(urlsToCache);
                if (!extraAssets.isEmpty()) {
                    List<String> secondPass = new ArrayList<>(extraAssets);
                    final int grandTotal = total + secondPass.size();
                    Set<String> fontPass = new LinkedHashSet<>();
                    List<Future<?>> f2 = new ArrayList<>();
                    for (final String assetUrl : secondPass) {
                        f2.add(workerPool.submit(() -> {
                            boolean res = cache.fetchAndCache(assetUrl, forceRefresh);
                            if (res) {
                                ok.incrementAndGet();
                                if (assetUrl.toLowerCase(Locale.US).startsWith("https://fonts.googleapis.com/css")) {
                                    String css = cache.getCachedText(assetUrl);
                                    if (css != null) {
                                        Set<String> fonts = new LinkedHashSet<>();
                                        extractFontUrlsFromCss(css, fonts);
                                        synchronized (fontPass) { fontPass.addAll(fonts); }
                                    }
                                }
                            }
                            int d = done.incrementAndGet() + 1;
                            if (cb != null) cb.onProgress(d, grandTotal, d + "/" + grandTotal);
                        }));
                    }
                    for (Future<?> f : f2) {
                        try { f.get(); } catch (Exception ignored) {}
                    }
                    total = grandTotal;

                    // Cache actual .woff2 font binaries for crisp offline rendering
                    fontPass.removeAll(urlsToCache);
                    fontPass.removeAll(extraAssets);
                    if (!fontPass.isEmpty()) {
                        List<Future<?>> f3 = new ArrayList<>();
                        for (final String fu : fontPass) {
                            f3.add(workerPool.submit(() -> {
                                if (cache.fetchAndCache(fu, forceRefresh)) ok.incrementAndGet();
                            }));
                        }
                        for (Future<?> f : f3) {
                            try { f.get(); } catch (Exception ignored) {}
                        }
                        total += fontPass.size();
                    }
                }

                running.set(false);
                if (cb != null) cb.onComplete(ok.get(), total, !hubOk);
            } catch (Exception e) {
                running.set(false);
                if (cb != null) cb.onComplete(0, 1, true);
            }
        });
    }

    private void extractHubUrls(String html, Set<String> outUrls, Set<String> outRepos) {
        Pattern projUrlPat = Pattern.compile("url\\s*:\\s*['\"](https://[^'\"]+)['\"]");
        Matcher pm = projUrlPat.matcher(html);
        while (pm.find()) {
            String u = OfflineCacheManager.normalizeUrl(pm.group(1));
            if (!u.toLowerCase(Locale.US).contains("/api/")) {
                outUrls.add(u);
                registerAllowedUrl(u);
            }
        }

        Pattern urlPat = Pattern.compile("https://[a-zA-Z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");
        Matcher m = urlPat.matcher(html);
        while (m.find()) {
            String u = m.group();
            while (u.endsWith("'") || u.endsWith("\"") || u.endsWith(")") || u.endsWith(",") || u.endsWith(";") || u.endsWith(">")) {
                u = u.substring(0, u.length() - 1);
            }
            String lower = u.toLowerCase(Locale.US);
            if (lower.contains("/api/")) continue;
            if (lower.startsWith("https://trewqchern.github.io") || lower.contains(".workers.dev")) {
                String norm = OfflineCacheManager.normalizeUrl(u);
                outUrls.add(norm);
                registerAllowedUrl(norm);
            } else if (lower.startsWith("https://cdn.tailwindcss.com")
                    || lower.startsWith("https://fonts.googleapis.com/css")) {
                outUrls.add(u);
            } else if (lower.startsWith("https://github.com/trewqchern/")) {
                String rest = u.substring("https://github.com/trewqChern/".length());
                int slash = rest.indexOf('/');
                String repo = slash >= 0 ? rest.substring(0, slash) : rest;
                if (!repo.isEmpty() && !repo.contains("?") && !repo.contains("#")) {
                    outRepos.add(repo);
                }
            }
        }
    }

    private static void extractFontUrlsFromCss(String css, Set<String> outFonts) {
        Pattern p = Pattern.compile("url\\((['\"]?)(https://fonts\\.gstatic\\.com/[^'\"\\)]+)\\1\\)");
        Matcher m = p.matcher(css);
        while (m.find()) {
            outFonts.add(m.group(2));
        }
    }

    private static void extractPageAssets(String html, String pageUrl, Set<String> outAssets) {
        Pattern tagAttrPat = Pattern.compile("(?:src|href)\\s*=\\s*['\"]([^'\"#]+)['\"]", Pattern.CASE_INSENSITIVE);
        Matcher m = tagAttrPat.matcher(html);
        URL base = null;
        try { base = new URL(pageUrl); } catch (Exception ignored) {}

        while (m.find()) {
            String ref = m.group(1).trim();
            if (ref.isEmpty() || ref.startsWith("data:") || ref.startsWith("javascript:") || ref.startsWith("mailto:") || ref.startsWith("tel:")) {
                continue;
            }
            try {
                URL resolved = (base != null) ? new URL(base, ref) : new URL(ref);
                if (!"https".equalsIgnoreCase(resolved.getProtocol())) continue;
                String full = resolved.toString();
                String lower = full.toLowerCase(Locale.US);
                if (lower.contains("/api/")) continue;

                boolean isCdn = lower.startsWith("https://cdn.tailwindcss.com")
                    || lower.startsWith("https://fonts.googleapis.com/css")
                    || lower.startsWith("https://fonts.gstatic.com/s")
                    || lower.startsWith("https://cdn.jsdelivr.net/")
                    || lower.startsWith("https://unpkg.com/")
                    || lower.startsWith("https://cdnjs.cloudflare.com/");
                boolean isStaticExt = lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css")
                    || lower.endsWith(".json") || lower.endsWith(".svg") || lower.endsWith(".png")
                    || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
                    || lower.endsWith(".woff2") || lower.endsWith(".woff");
                boolean sameOrigin = (base != null && resolved.getHost().equalsIgnoreCase(base.getHost()));

                if (isCdn || (sameOrigin && isStaticExt)) {
                    outAssets.add(full);
                }
            } catch (Exception ignored) {}
        }
    }

    private static void discoverRepoPagesFiles(String repoName, Set<String> outUrls) {
        String apiUrl = "https://api.github.com/repos/" + GITHUB_OWNER + "/" + repoName + "/git/trees/main?recursive=1";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(apiUrl).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("User-Agent", "MyAdmissionWar-Android/2.0");
            conn.setRequestProperty("Accept", "application/vnd.github.v3+json");
            if (conn.getResponseCode() != 200) return;

            InputStream in = new BufferedInputStream(conn.getInputStream());
            ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            in.close();

            JSONObject json = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            JSONArray tree = json.optJSONArray("tree");
            if (tree == null) return;

            String basePrefix = repoName.equalsIgnoreCase("trewqChern.github.io")
                ? "https://trewqchern.github.io/"
                : ("https://trewqchern.github.io/" + repoName + "/");

            for (int i = 0; i < tree.length(); i++) {
                JSONObject entry = tree.optJSONObject(i);
                if (entry == null || !"blob".equals(entry.optString("type"))) continue;
                String path = entry.optString("path", "");
                int size = entry.optInt("size", 0);
                if (path.isEmpty() || size > 12 * 1024 * 1024) continue;
                String lower = path.toLowerCase(Locale.US);
                if (lower.endsWith(".html") || lower.endsWith(".json") || lower.endsWith(".js")
                        || lower.endsWith(".css") || lower.endsWith(".svg") || lower.endsWith(".png")) {
                    if (lower.equals("anki/index.js") || lower.endsWith("worker.js")) continue;
                    outUrls.add(OfflineCacheManager.normalizeUrl(basePrefix + path));
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
