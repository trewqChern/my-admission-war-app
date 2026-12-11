package com.trewqchern.myadmissionwar;

import android.content.Context;
import android.util.LruCache;
import android.webkit.WebResourceResponse;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

public class OfflineCacheManager {
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 18000;
    private static final int MAX_FILE_BYTES = 18 * 1024 * 1024;
    private static final long REVALIDATE_COOLDOWN_MS = 2 * 60 * 1000L; // 2 min per URL

    private static class MemEntry {
        final byte[] data;
        final String mime;
        final String charset;
        MemEntry(byte[] data, String mime, String charset) {
            this.data = data;
            this.mime = mime;
            this.charset = charset;
        }
    }

    private final File cacheDir;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastCheckedAt = new ConcurrentHashMap<>();
    private final LruCache<String, MemEntry> memCache;

    public OfflineCacheManager(Context context) {
        this.cacheDir = new File(context.getFilesDir(), "offline_cache");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        // 8 MB in-memory LRU cache for instant (<1ms) asset & page loads
        this.memCache = new LruCache<String, MemEntry>(8 * 1024 * 1024) {
            @Override
            protected int sizeOf(String key, MemEntry value) {
                return value.data.length;
            }
        };
    }

    private Object lockFor(String hash) {
        Object lock = locks.get(hash);
        if (lock == null) {
            Object created = new Object();
            Object prev = locks.putIfAbsent(hash, created);
            lock = (prev != null) ? prev : created;
        }
        return lock;
    }

    public static String normalizeUrl(String rawUrl) {
        if (rawUrl == null) return "";
        String u = rawUrl.trim();
        int hashIdx = u.indexOf('#');
        if (hashIdx >= 0) u = u.substring(0, hashIdx);
        if (u.endsWith("/index.html")) {
            u = u.substring(0, u.length() - "index.html".length());
        }
        return u;
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }

    public boolean shouldRevalidate(String rawUrl) {
        String norm = normalizeUrl(rawUrl);
        Long prev = lastCheckedAt.get(norm);
        long now = System.currentTimeMillis();
        if (prev != null && (now - prev) < REVALIDATE_COOLDOWN_MS) return false;
        lastCheckedAt.put(norm, now);
        return true;
    }

    public boolean hasCached(String rawUrl) {
        return resolveExistingHash(rawUrl) != null;
    }

    private String resolveExistingHash(String rawUrl) {
        String norm = normalizeUrl(rawUrl);
        if (norm.isEmpty()) return null;
        String h = sha256(norm);
        if (memCache.get(h) != null) return h;
        File bin = new File(cacheDir, h + ".bin");
        if (bin.exists() && bin.length() > 0) return h;
        String alt = norm.endsWith("/") ? norm.substring(0, norm.length() - 1) : (norm + "/");
        String ah = sha256(alt);
        if (memCache.get(ah) != null) return ah;
        File altBin = new File(cacheDir, ah + ".bin");
        if (altBin.exists() && altBin.length() > 0) return ah;
        return null;
    }

    public WebResourceResponse getCachedResponse(String rawUrl) {
        String h = resolveExistingHash(rawUrl);
        if (h == null) return null;

        // Fast path: serve straight from RAM LRU cache (<1ms)
        MemEntry entry = memCache.get(h);
        if (entry == null) {
            synchronized (lockFor(h)) {
                entry = memCache.get(h);
                if (entry == null) {
                    File bin = new File(cacheDir, h + ".bin");
                    File metaFile = new File(cacheDir, h + ".meta");
                    if (!bin.exists() || bin.length() == 0) return null;
                    try {
                        byte[] data = readFileBytes(bin);
                        if (data.length == 0) return null;
                        String mime = guessMime(rawUrl);
                        String charset = isTextMime(mime) ? "UTF-8" : null;
                        if (metaFile.exists()) {
                            Properties props = new Properties();
                            try (FileInputStream fis = new FileInputStream(metaFile)) {
                                props.load(fis);
                            }
                            String savedMime = props.getProperty("mime", "");
                            String savedCharset = props.getProperty("charset", "");
                            if (!savedMime.isEmpty()) mime = savedMime;
                            if (!savedCharset.isEmpty()) charset = savedCharset;
                        }
                        entry = new MemEntry(data, mime, charset);
                        if (data.length <= 2 * 1024 * 1024) {
                            memCache.put(h, entry);
                        }
                    } catch (Exception e) {
                        return null;
                    }
                }
            }
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "no-cache");
        return new WebResourceResponse(
            entry.mime,
            entry.charset,
            200,
            "OK",
            headers,
            new ByteArrayInputStream(entry.data)
        );
    }

    public String getCachedText(String rawUrl) {
        String h = resolveExistingHash(rawUrl);
        if (h == null) return null;
        MemEntry mem = memCache.get(h);
        if (mem != null) return new String(mem.data, StandardCharsets.UTF_8);
        synchronized (lockFor(h)) {
            File bin = new File(cacheDir, h + ".bin");
            if (!bin.exists() || bin.length() == 0) return null;
            try {
                return new String(readFileBytes(bin), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return null;
            }
        }
    }

    /**
     * Conditional ETag/If-Modified-Since fetch with atomic write & RAM cache update.
     * No blocking fsync() for fast flash performance on Android 10.
     */
    public boolean fetchAndCache(String rawUrl, boolean forceRefresh) {
        String norm = normalizeUrl(rawUrl);
        if (norm.isEmpty() || !norm.startsWith("https://")) return false;
        String h = sha256(norm);
        File bin = new File(cacheDir, h + ".bin");
        File metaFile = new File(cacheDir, h + ".meta");

        String savedEtag = null;
        String savedLastMod = null;
        if (!forceRefresh && bin.exists() && bin.length() > 0 && metaFile.exists()) {
            synchronized (lockFor(h)) {
                Properties props = new Properties();
                try (FileInputStream fis = new FileInputStream(metaFile)) {
                    props.load(fis);
                    savedEtag = props.getProperty("etag", null);
                    savedLastMod = props.getProperty("lastModified", null);
                } catch (Exception ignored) {}
            }
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(norm);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            if (savedEtag != null && !savedEtag.isEmpty()) {
                conn.setRequestProperty("If-None-Match", savedEtag);
            } else if (savedLastMod != null && !savedLastMod.isEmpty()) {
                conn.setRequestProperty("If-Modified-Since", savedLastMod);
            }

            int code = conn.getResponseCode();
            lastCheckedAt.put(norm, System.currentTimeMillis());
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && bin.exists() && bin.length() > 0) {
                return true;
            }
            if (code < 200 || code >= 300) {
                return false;
            }

            String contentType = conn.getContentType();
            String mime = parseMime(contentType, norm);
            String charset = parseCharset(contentType, mime);
            String etag = conn.getHeaderField("ETag");
            String lastMod = conn.getHeaderField("Last-Modified");
            String encoding = conn.getContentEncoding();

            InputStream rawStream = new BufferedInputStream(conn.getInputStream());
            InputStream stream = ("gzip".equalsIgnoreCase(encoding))
                ? new GZIPInputStream(rawStream)
                : rawStream;

            byte[] bytes = readStreamBounded(stream, MAX_FILE_BYTES);
            stream.close();

            if (bytes == null || bytes.length == 0) return false;

            // Sanity guard: don't poison HTML cache with tiny empty/error responses
            if ("text/html".equals(mime) && bytes.length < 40) return false;

            synchronized (lockFor(h)) {
                File tmpBin = new File(cacheDir, h + ".bin.tmp");
                try (FileOutputStream fos = new FileOutputStream(tmpBin)) {
                    fos.write(bytes);
                }
                if (bin.exists()) bin.delete();
                if (!tmpBin.renameTo(bin)) {
                    copyFile(tmpBin, bin);
                    tmpBin.delete();
                }

                Properties props = new Properties();
                props.setProperty("url", norm);
                props.setProperty("mime", mime);
                if (charset != null) props.setProperty("charset", charset);
                if (etag != null) props.setProperty("etag", etag);
                if (lastMod != null) props.setProperty("lastModified", lastMod);
                props.setProperty("savedAt", String.valueOf(System.currentTimeMillis()));

                File tmpMeta = new File(cacheDir, h + ".meta.tmp");
                try (FileOutputStream fos = new FileOutputStream(tmpMeta)) {
                    props.store(fos, null);
                }
                if (metaFile.exists()) metaFile.delete();
                if (!tmpMeta.renameTo(metaFile)) {
                    copyFile(tmpMeta, metaFile);
                    tmpMeta.delete();
                }

                if (bytes.length <= 2 * 1024 * 1024) {
                    memCache.put(h, new MemEntry(bytes, mime, charset));
                } else {
                    memCache.remove(h);
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public int getCachedFileCount() {
        File[] files = cacheDir.listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (f.getName().endsWith(".bin") && f.length() > 0) n++;
        }
        return n;
    }

    public long getCachedTotalBytes() {
        File[] files = cacheDir.listFiles();
        if (files == null) return 0;
        long total = 0;
        for (File f : files) {
            if (f.getName().endsWith(".bin")) total += f.length();
        }
        return total;
    }

    public void clearAll() {
        memCache.evictAll();
        lastCheckedAt.clear();
        File[] files = cacheDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            int dot = name.indexOf('.');
            String h = dot > 0 ? name.substring(0, dot) : name;
            synchronized (lockFor(h)) {
                f.delete();
            }
        }
    }

    private static byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), 1024 * 1024))) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static byte[] readStreamBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
        byte[] buf = new byte[32768];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
        }
    }

    private static String parseMime(String contentType, String url) {
        if (contentType != null && !contentType.isEmpty()) {
            int semi = contentType.indexOf(';');
            String m = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim().toLowerCase(Locale.US);
            if (!m.isEmpty() && !m.equals("application/octet-stream")) return m;
        }
        return guessMime(url);
    }

    private static String parseCharset(String contentType, String mime) {
        if (contentType != null) {
            String lower = contentType.toLowerCase(Locale.US);
            int idx = lower.indexOf("charset=");
            if (idx >= 0) {
                String cs = contentType.substring(idx + 8).trim();
                int semi = cs.indexOf(';');
                if (semi >= 0) cs = cs.substring(0, semi).trim();
                cs = cs.replace("\"", "").replace("'", "");
                if (!cs.isEmpty()) return cs;
            }
        }
        return isTextMime(mime) ? "UTF-8" : null;
    }

    private static boolean isTextMime(String mime) {
        return mime.startsWith("text/")
            || mime.equals("application/javascript")
            || mime.equals("application/json")
            || mime.equals("image/svg+xml");
    }

    public static String guessMime(String url) {
        String lower = url.toLowerCase(Locale.US);
        int q = lower.indexOf('?');
        if (q >= 0) lower = lower.substring(0, q);
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith("/")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".ttf")) return "font/ttf";
        return "text/html";
    }
}
