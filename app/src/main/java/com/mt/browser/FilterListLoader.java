package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Downloads filter lists with OkHttp, caches them on disk, and hands the text to
 * {@link AdBlocker#reload(List)}.
 *
 * <p>Startup is cache-first: cached lists are applied immediately without touching the
 * network, then only lists that are missing or older than {@link #REFRESH_INTERVAL_MS}
 * are refreshed in the background. Refreshes are conditional (ETag / Last-Modified), so
 * unchanged lists return 304 and do not trigger a rebuild. Cache files are written through
 * a temporary file and renamed, so a killed process never leaves a half-written list.
 *
 * <p>Users pick a blocking strength (Light / Standard / Strict) instead of loading all
 * twelve lists on first run.
 */
public final class FilterListLoader {

    /** Called on the main thread when a manual refresh finishes. */
    public interface RefreshCallback {
        void onFinished(int updated, int failed);
    }

    public static final String PRESET_LIGHT = "light";
    public static final String PRESET_STANDARD = "standard";
    public static final String PRESET_STRICT = "strict";

    private static final String PREFS = "adblock_prefs";
    private static final String KEY_SOURCES = "filter_sources_v2";
    private static final String KEY_SEEDED = "filter_sources_seeded_v2";
    private static final String KEY_PRESET = "filter_preset";
    private static final String KEY_LAST_PREFIX = "filter_last_updated_";
    private static final String KEY_ETAG_PREFIX = "filter_etag_";
    private static final String KEY_LASTMOD_PREFIX = "filter_lastmod_";
    private static final String LEGACY_KEY_SOURCES = "custom_sources";

    private static final String CACHE_DIR = "adblock";
    private static final long MAX_CACHE_BYTES = 8L * 1024 * 1024;
    private static final long REFRESH_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "MTBrowser/1.0";

    private static final int DOWNLOAD_FAILED = -1;
    private static final int DOWNLOAD_NOT_MODIFIED = 0;
    private static final int DOWNLOAD_UPDATED = 1;

    /** Filter lists shipped with the app. They can be removed or restored from settings. */
    private static final String[] DEFAULT_SOURCES = {
            "https://filters.adtidy.org/extension/ublock/filters/2_without_easylist.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
            "https://easylist.to/easylist/easylist.txt",
            "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/unbreak.txt",
            "https://raw.githubusercontent.com/reek/anti-adblock-killer/master/anti-adblock-killer-filters.txt",
            "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt",
            "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/resource-abuse.txt",
            "https://secure.fanboy.co.nz/fanboy-indian.txt",
            "https://filters.adtidy.org/extension/ublock/filters/19.txt",
            "https://filters.adtidy.org/extension/ublock/filters/3.txt",
            "https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt"
    };

    /** Light: EasyList plus the quick-fix list. */
    private static final int[] PRESET_LIGHT_INDEXES = {2, 11};
    /** Standard: base ad lists plus unbreak and quick fixes. */
    private static final int[] PRESET_STANDARD_INDEXES = {0, 1, 2, 4, 11};

    private final Context context;
    private final AdBlocker blocker;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService downloadPool = Executors.newFixedThreadPool(4);
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .followRedirects(true)
            .build();

    public FilterListLoader(@NonNull Context context, @NonNull AdBlocker blocker) {
        this.context = context.getApplicationContext();
        this.blocker = blocker;
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        seedSourcesIfNeeded();
    }

    /** Seeds the editable source list on first run and migrates older custom sources. */
    private void seedSourcesIfNeeded() {
        if (prefs.getBoolean(KEY_SEEDED, false)) {
            // Existing installs predate presets. Keep their lists untouched but label the
            // install so the settings screen shows a sensible current value.
            if (!prefs.contains(KEY_PRESET)) {
                int defaultCount = 0;
                List<String> current = getSources();
                for (String source : DEFAULT_SOURCES) {
                    if (current.contains(source)) {
                        defaultCount++;
                    }
                }
                String preset = defaultCount >= DEFAULT_SOURCES.length - 2
                        ? PRESET_STRICT : PRESET_STANDARD;
                prefs.edit().putString(KEY_PRESET, preset).apply();
            }
            return;
        }

        String preset = normalizePreset(prefs.getString(KEY_PRESET, PRESET_STANDARD));
        List<String> sources = new ArrayList<>(presetSources(preset));
        Set<String> legacy = prefs.getStringSet(LEGACY_KEY_SOURCES, Collections.emptySet());
        for (String raw : legacy) {
            String url = raw == null ? "" : raw.trim();
            if (!url.isEmpty() && !sources.contains(url)) {
                sources.add(url);
            }
        }
        saveSources(sources);
        prefs.edit()
                .putBoolean(KEY_SEEDED, true)
                .putString(KEY_PRESET, preset)
                .apply();
    }

    /** Applies cached lists right away, then refreshes only stale or missing lists. */
    public void loadCachedAndRefresh() {
        if (executor.isShutdown()) {
            return;
        }
        executor.execute(() -> {
            blocker.reload(loadCachedTexts());
            refreshStale();
        });
    }

    private void refreshStale() {
        List<String> stale = new ArrayList<>();
        for (String source : getSources()) {
            if (needsRefresh(source)) {
                stale.add(source);
            }
        }
        refreshSources(stale, null);
    }

    /** Force-refreshes every configured list. */
    public void refreshAll(@Nullable RefreshCallback callback) {
        refreshSources(new ArrayList<>(getSources()), callback);
    }

    /** Force-refreshes a single list. */
    public void refreshSource(@NonNull String url, @Nullable RefreshCallback callback) {
        refreshSources(Collections.singletonList(url), callback);
    }

    private void refreshSources(@NonNull List<String> targets,
                                @Nullable RefreshCallback callback) {
        if (targets.isEmpty()) {
            if (callback != null) {
                mainHandler.post(() -> callback.onFinished(0, 0));
            }
            return;
        }
        if (executor.isShutdown() || downloadPool.isShutdown()) {
            return;
        }

        final AtomicInteger updated = new AtomicInteger();
        final AtomicInteger notModified = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final AtomicInteger changed = new AtomicInteger();
        final CountDownLatch latch = new CountDownLatch(targets.size());

        for (String source : targets) {
            try {
                downloadPool.execute(() -> {
                    int result = downloadToCache(source);
                    if (result == DOWNLOAD_UPDATED) {
                        updated.incrementAndGet();
                        changed.incrementAndGet();
                    } else if (result == DOWNLOAD_NOT_MODIFIED) {
                        notModified.incrementAndGet();
                    } else {
                        failed.incrementAndGet();
                    }
                    latch.countDown();
                });
            } catch (Exception e) {
                failed.incrementAndGet();
                latch.countDown();
            }
        }

        // Rebuild once all downloads settle. The waiter runs on the serial executor so
        // the engine is never rebuilt concurrently from multiple threads.
        executor.execute(() -> {
            try {
                latch.await(120, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (changed.get() > 0) {
                blocker.reload(loadCachedTexts());
            }
            final RefreshCallback cb = callback;
            if (cb != null) {
                final int ok = updated.get() + notModified.get();
                final int bad = failed.get();
                mainHandler.post(() -> cb.onFinished(ok, bad));
            }
        });
    }

    /** All filter list URLs in display order (defaults and user-added lists). */
    @NonNull
    public List<String> getSources() {
        String raw = prefs.getString(KEY_SOURCES, "");
        List<String> sources = new ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            for (String line : raw.split("\\n")) {
                String value = line.trim();
                if (!value.isEmpty() && !sources.contains(value)) {
                    sources.add(value);
                }
            }
        }
        return sources;
    }

    /** Filter lists that ship with the app. Used by "Restore defaults". */
    @NonNull
    public List<String> getDefaultSources() {
        return new ArrayList<>(Arrays.asList(DEFAULT_SOURCES));
    }

    /** Current blocking strength. */
    @NonNull
    public String getPreset() {
        return normalizePreset(prefs.getString(KEY_PRESET, PRESET_STANDARD));
    }

    /** Switches blocking strength and makes the configured default lists match it. */
    public void setPreset(@NonNull String preset) {
        String value = normalizePreset(preset);
        prefs.edit().putString(KEY_PRESET, value).apply();

        List<String> desiredDefaults = presetSources(value);
        List<String> current = getSources();
        List<String> ordered = new ArrayList<>();

        // Defaults first, in the app's canonical order.
        for (String source : DEFAULT_SOURCES) {
            if (desiredDefaults.contains(source)) {
                ordered.add(source);
            }
        }
        // Keep user-added lists; drop defaults that the new preset does not include.
        for (String source : current) {
            if (!isDefaultSource(source) && !ordered.contains(source)) {
                ordered.add(source);
            }
        }
        saveSources(ordered);
        loadCachedAndRefresh();
    }

    public boolean isDefaultSource(@NonNull String url) {
        for (String source : DEFAULT_SOURCES) {
            if (source.equals(url)) {
                return true;
            }
        }
        return false;
    }

    public boolean addSource(@NonNull String url) {
        if (executor.isShutdown()) {
            return false;
        }
        String value = url.trim();
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            return false;
        }
        List<String> sources = getSources();
        if (sources.contains(value)) {
            return false;
        }
        sources.add(value);
        saveSources(sources);
        loadCachedAndRefresh();
        return true;
    }

    public boolean removeSource(@NonNull String url) {
        List<String> sources = getSources();
        if (!sources.remove(url)) {
            return false;
        }
        saveSources(sources);

        File cache = cacheFile(url);
        //noinspection ResultOfMethodCallIgnored
        cache.delete();
        prefs.edit()
                .remove(lastUpdatedKey(url))
                .remove(etagKey(url))
                .remove(lastModifiedKey(url))
                .apply();

        reloadCachedSoon();
        return true;
    }

    /** Adds back any missing lists for the current preset without touching user lists. */
    public void restoreDefaults() {
        List<String> sources = getSources();
        boolean changed = false;
        for (String source : presetSources(getPreset())) {
            if (!sources.contains(source)) {
                sources.add(source);
                changed = true;
            }
        }
        if (changed) {
            saveSources(sources);
            loadCachedAndRefresh();
        }
    }

    private void reloadCachedSoon() {
        if (executor.isShutdown()) {
            return;
        }
        executor.execute(() -> blocker.reload(loadCachedTexts()));
    }

    public boolean isSourceCached(@NonNull String url) {
        File cache = cacheFile(url);
        return cache.isFile() && cache.length() > 0;
    }

    /** Last successful download time, falling back to the cache file's timestamp. */
    public long getLastUpdated(@NonNull String url) {
        long stored = prefs.getLong(lastUpdatedKey(url), 0L);
        if (stored > 0) {
            return stored;
        }
        File cache = cacheFile(url);
        return cache.isFile() ? cache.lastModified() : 0L;
    }

    /** Total bytes used by the cached filter lists. */
    public long getCacheSize() {
        long total = 0;
        for (String source : getSources()) {
            File cache = cacheFile(source);
            if (cache.isFile()) {
                total += cache.length();
            }
        }
        return total;
    }

    private boolean needsRefresh(@NonNull String url) {
        File cache = cacheFile(url);
        if (!cache.isFile() || cache.length() == 0) {
            return true;
        }
        long last = getLastUpdated(url);
        return last <= 0 || System.currentTimeMillis() - last >= REFRESH_INTERVAL_MS;
    }

    private void saveSources(@NonNull List<String> sources) {
        StringBuilder raw = new StringBuilder();
        for (String source : sources) {
            if (source == null || source.trim().isEmpty()) {
                continue;
            }
            if (raw.length() > 0) {
                raw.append('\n');
            }
            raw.append(source.trim());
        }
        prefs.edit().putString(KEY_SOURCES, raw.toString()).apply();
    }

    @NonNull
    private List<String> loadCachedTexts() {
        List<String> texts = new ArrayList<>();
        File dir = new File(context.getFilesDir(), CACHE_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            return texts;
        }
        for (String source : getSources()) {
            File cache = cacheFile(source);
            if (!cache.isFile()) {
                continue;
            }
            String text = readFile(cache);
            if (text != null && !text.isEmpty()) {
                texts.add(text);
            }
        }
        return texts;
    }

    /**
     * @return {@link #DOWNLOAD_UPDATED}, {@link #DOWNLOAD_NOT_MODIFIED}, or
     * {@link #DOWNLOAD_FAILED}.
     */
    private int downloadToCache(@NonNull String url) {
        File cache = cacheFile(url);
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT);

        if (cache.isFile() && cache.length() > 0) {
            String etag = prefs.getString(etagKey(url), null);
            if (etag != null && !etag.isEmpty()) {
                builder.header("If-None-Match", etag);
            }
            String lastModified = prefs.getString(lastModifiedKey(url), null);
            if (lastModified != null && !lastModified.isEmpty()) {
                builder.header("If-Modified-Since", lastModified);
            }
        }

        try (Response response = client.newCall(builder.build()).execute()) {
            if (response.code() == 304) {
                prefs.edit().putLong(lastUpdatedKey(url), System.currentTimeMillis()).apply();
                return DOWNLOAD_NOT_MODIFIED;
            }
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                return DOWNLOAD_FAILED;
            }
            String text;
            try (InputStream in = body.byteStream()) {
                text = readStream(in);
            }
            if (text == null || text.isEmpty()) {
                return DOWNLOAD_FAILED;
            }
            if (!writeFileAtomic(cache, text)) {
                return DOWNLOAD_FAILED;
            }

            SharedPreferences.Editor editor = prefs.edit()
                    .putLong(lastUpdatedKey(url), System.currentTimeMillis());
            String etag = response.header("ETag");
            if (etag != null && !etag.isEmpty()) {
                editor.putString(etagKey(url), etag);
            } else {
                editor.remove(etagKey(url));
            }
            String lastModified = response.header("Last-Modified");
            if (lastModified != null && !lastModified.isEmpty()) {
                editor.putString(lastModifiedKey(url), lastModified);
            } else {
                editor.remove(lastModifiedKey(url));
            }
            editor.apply();
            return DOWNLOAD_UPDATED;
        } catch (Exception e) {
            return DOWNLOAD_FAILED;
        }
    }

    @NonNull
    private File cacheFile(@NonNull String url) {
        return new File(new File(context.getFilesDir(), CACHE_DIR), cacheName(url));
    }

    @NonNull
    private static String lastUpdatedKey(@NonNull String url) {
        return KEY_LAST_PREFIX + cacheName(url);
    }

    @NonNull
    private static String etagKey(@NonNull String url) {
        return KEY_ETAG_PREFIX + cacheName(url);
    }

    @NonNull
    private static String lastModifiedKey(@NonNull String url) {
        return KEY_LASTMOD_PREFIX + cacheName(url);
    }

    @NonNull
    private static String cacheName(@NonNull String url) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                int value = b & 0xFF;
                if (value < 0x10) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(value));
            }
            return sb.toString() + ".txt";
        } catch (Exception e) {
            // SHA-1 is always available on Android; keep a deterministic fallback.
            return Integer.toHexString(url.hashCode()) + ".txt";
        }
    }

    @Nullable
    private static String readFile(@NonNull File file) {
        try (InputStream in = new FileInputStream(file)) {
            return readStream(in);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Reads at most {@link #MAX_CACHE_BYTES}. When the limit is reached the result is cut
     * at the last complete line, never in the middle of a rule.
     */
    @NonNull
    private static String readStream(@NonNull InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        boolean truncated = false;
        int read;
        while ((read = in.read(buffer)) != -1) {
            int allowed = read;
            if (total + allowed >= MAX_CACHE_BYTES) {
                allowed = (int) Math.max(0, MAX_CACHE_BYTES - total);
                truncated = true;
            }
            if (allowed > 0) {
                out.write(buffer, 0, allowed);
                total += allowed;
            }
            if (truncated) {
                break;
            }
        }

        byte[] data = out.toByteArray();
        if (truncated) {
            int cut = -1;
            for (int i = data.length - 1; i >= 0; i--) {
                if (data[i] == '\n') {
                    cut = i;
                    break;
                }
            }
            data = cut >= 0 ? Arrays.copyOf(data, cut) : new byte[0];
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    /** Writes through a temporary file, then renames so readers never see a partial list. */
    private static boolean writeFileAtomic(@NonNull File file, @NonNull String text) {
        File dir = file.getParentFile();
        if (dir == null) {
            dir = file.getAbsoluteFile().getParentFile();
        }
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File temp = null;
        try {
            temp = File.createTempFile("list-", ".tmp", dir);
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (temp.renameTo(file)) {
                return true;
            }
            // Some file systems refuse to replace an existing file with rename().
            if (file.exists() && file.delete()) {
                return temp.renameTo(file);
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (temp != null && temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    @NonNull
    private static String normalizePreset(@Nullable String preset) {
        if (preset == null) {
            return PRESET_STANDARD;
        }
        String value = preset.trim().toLowerCase(Locale.ROOT);
        if (PRESET_LIGHT.equals(value) || PRESET_STANDARD.equals(value)
                || PRESET_STRICT.equals(value)) {
            return value;
        }
        return PRESET_STANDARD;
    }

    @NonNull
    private static List<String> presetSources(@NonNull String preset) {
        if (PRESET_STRICT.equals(preset)) {
            return new ArrayList<>(Arrays.asList(DEFAULT_SOURCES));
        }
        int[] indexes = PRESET_LIGHT.equals(preset)
                ? PRESET_LIGHT_INDEXES : PRESET_STANDARD_INDEXES;
        List<String> sources = new ArrayList<>(indexes.length);
        for (int index : indexes) {
            if (index >= 0 && index < DEFAULT_SOURCES.length) {
                sources.add(DEFAULT_SOURCES[index]);
            }
        }
        return sources;
    }

    public void shutdown() {
        executor.shutdownNow();
        downloadPool.shutdownNow();
        mainHandler.removeCallbacksAndMessages(null);
        try {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        } catch (Exception ignored) {
            // Already closed.
        }
    }
}
