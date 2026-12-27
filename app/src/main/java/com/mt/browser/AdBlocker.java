package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebResourceResponse;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ad blocking facade. Delegates rule matching to {@link FilterEngine}, keeps the on/off
 * state, and loads remote filter lists through {@link FilterListLoader}.
 *
 * <p>Parsing lists is expensive, so rebuilds always run on one serial background executor
 * and repeated requests are coalesced. The compiled engine is also cached on disk and only
 * rebuilt from text when the effective inputs (lists, custom hosts, app version) change.
 */
public final class AdBlocker {

    /** Notified on the main thread whenever the active filter set changes. */
    public interface Listener {
        void onFiltersChanged();
    }

    private static final String TAG = "MTAdBlock";
    private static final String PREFS = "adblock_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_CUSTOM_HOSTS = "custom_hosts";
    private static final String KEY_ALLOWED_SITES = "allowed_sites";
    private static final String KEY_ALLOWED_HOSTS = "allowed_hosts";

    private static final String CACHE_DIR = "adblock";
    private static final String ENGINE_CACHE_NAME = "engine.bin";
    private static final int ENGINE_CACHE_MAGIC = 0x4D544245; // "MTBE"
    private static final int ENGINE_CACHE_VERSION = 5;

    /** Minimal built-in seed used before any filter list is loaded. */
    private static final String[] BUILT_IN_HOSTS = {
            "doubleclick.net", "googleadservices.com", "googlesyndication.com",
            "google-analytics.com", "googletagservices.com", "googletagmanager.com",
            "2mdn.net", "adnxs.com", "adsrvr.org", "criteo.com", "criteo.net",
            "outbrain.com", "taboola.com", "pubmatic.com", "rubiconproject.com",
            "openx.net", "casalemedia.com", "smartadserver.com", "adform.net",
            "advertising.com", "amazon-adsystem.com", "media.net", "moatads.com",
            "serving-sys.com", "sizmek.com", "teads.tv", "sharethrough.com",
            "yieldmo.com", "indexww.com", "33across.com", "districtm.io",
            "gumgum.com", "zedo.com", "adcolony.com", "applovin.com",
            "unityads.unity3d.com", "chartboost.com", "vungle.com", "inmobi.com",
            "mopub.com", "flurry.com", "scorecardresearch.com", "quantserve.com",
            "quantcount.com", "addthis.com", "hotjar.com", "mixpanel.com",
            "segment.io", "segment.com", "amplitude.com", "branch.io",
            "newrelic.com", "bugsnag.com", "crashlytics.com", "appsflyer.com",
            "adjust.com", "kochava.com", "mc.yandex.ru", "connect.facebook.net",
            "pixel.facebook.com", "ads.linkedin.com", "analytics.twitter.com",
            "static.ads-twitter.com", "popads.net", "popcash.net",
            "propellerads.com", "onclickads.net", "adf.ly", "mgid.com",
            "revcontent.com", "bidvertiser.com", "adcash.com", "clickadu.com",
            "trafficjunky.com", "exoclick.com", "juicyads.com", "adsterra.com",
            "hilltopads.net"
    };

    private final Context appContext;
    private final SharedPreferences prefs;
    private final AtomicInteger blockedCount = new AtomicInteger(0);
    private volatile Set<String> allowedSites;
    private final FilterListLoader loader;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final ExecutorService buildExecutor = Executors.newSingleThreadExecutor();
    private final Object rebuildLock = new Object();
    private boolean rebuildRequested;
    private boolean rebuildRunning;
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    private volatile FilterEngine engine = new FilterEngine();
    private volatile List<String> filterTexts = Collections.emptyList();
    private volatile boolean enabled;
    private volatile Listener listener;

    public AdBlocker(@NonNull Context context) {
        appContext = context.getApplicationContext();
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        enabled = prefs.getBoolean(KEY_ENABLED, true);

        allowedSites = new LinkedHashSet<>(
                prefs.getStringSet(KEY_ALLOWED_SITES, Collections.emptySet()));

        // The built-in seed is tiny and gives instant protection while the real lists
        // are read from disk and parsed in the background.
        FilterEngine seedEngine = new FilterEngine();
        seedEngine.addFilterList(buildSeed(getCustomHosts()) + allowRules());
        engine = seedEngine;
        scheduleRebuild();

        loader = new FilterListLoader(appContext, this);
        loader.loadCachedAndRefresh();
    }

    /** Rebuilds the engine from the built-in seed plus the supplied filter-list texts. */
    public void reload(@NonNull List<String> filterTexts) {
        this.filterTexts = new ArrayList<>(filterTexts);
        scheduleRebuild();
    }

    /**
     * Queues a rebuild on the single background executor. While one rebuild is running,
     * further requests only set a flag, so a burst of list updates still causes one rebuild.
     */
    private void scheduleRebuild() {
        if (shutdown.get()) {
            return;
        }
        synchronized (rebuildLock) {
            rebuildRequested = true;
            if (rebuildRunning) {
                return;
            }
            rebuildRunning = true;
        }
        try {
            buildExecutor.execute(this::rebuildLoop);
        } catch (Exception e) {
            synchronized (rebuildLock) {
                rebuildRunning = false;
                rebuildRequested = false;
            }
        }
    }

    private void rebuildLoop() {
        try {
            while (!shutdown.get()) {
                synchronized (rebuildLock) {
                    if (!rebuildRequested) {
                        rebuildRunning = false;
                        return;
                    }
                    rebuildRequested = false;
                }
                rebuildNow();
            }
        } finally {
            synchronized (rebuildLock) {
                rebuildRunning = false;
            }
        }
    }

    private void rebuildNow() {
        if (shutdown.get()) {
            return;
        }
        List<String> texts = filterTexts;
        List<String> customHosts = getCustomHosts();
        String fingerprint = fingerprint(texts, customHosts) + allowRules().hashCode();

        FilterEngine cached = loadEngineCache(fingerprint);
        if (cached != null) {
            engine = cached;
            notifyFiltersChanged();
            return;
        }

        FilterEngine fresh = new FilterEngine();
        fresh.addFilterList(buildSeed(customHosts) + allowRules());
        for (String text : texts) {
            if (text != null && !text.isEmpty()) {
                fresh.addFilterList(text);
            }
        }
        engine = fresh;
        saveEngineCache(fingerprint, fresh);
        notifyFiltersChanged();
    }

    private void notifyFiltersChanged() {
        final Listener current = listener;
        if (current != null) {
            mainHandler.post(current::onFiltersChanged);
        }
    }

    @NonNull
    private static String buildSeed(@NonNull List<String> customHosts) {
        StringBuilder seed = new StringBuilder();
        for (String host : BUILT_IN_HOSTS) {
            seed.append("||").append(host).append("^\n");
        }
        for (String host : customHosts) {
            seed.append("||").append(host).append("^\n");
        }
        // Built-in tracking-parameter cleanup, active even before lists load.
        // Filter lists can add more $removeparam rules, or whitelist a parameter
        // with an @@...$removeparam=... exception.
        seed.append("*$removeparam=utm_*,removeparam=fbclid,removeparam=gclid,")
                .append("removeparam=dclid,removeparam=gbraid,removeparam=wbraid,")
                .append("removeparam=msclkid,removeparam=mc_eid,removeparam=igshid\n");
        return seed.toString();
    }

    // ------------------------------------------------------------------
    // Compiled engine disk cache
    // ------------------------------------------------------------------

    @NonNull
    private File engineCacheFile() {
        return new File(new File(appContext.getFilesDir(), CACHE_DIR), ENGINE_CACHE_NAME);
    }

    @NonNull
    private String fingerprint(@NonNull List<String> texts, @NonNull List<String> customHosts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            updateDigest(digest, "v" + ENGINE_CACHE_VERSION + ":" + BuildConfig.VERSION_CODE);
            for (String host : BUILT_IN_HOSTS) {
                updateDigest(digest, host);
            }
            for (String host : customHosts) {
                updateDigest(digest, host);
            }
            for (String text : texts) {
                if (text != null) {
                    updateDigest(digest, text);
                }
            }
            return toHex(digest.digest());
        } catch (Exception e) {
            // SHA-1 is always present; fall back to a non-cryptographic fingerprint.
            StringBuilder sb = new StringBuilder();
            sb.append(ENGINE_CACHE_VERSION).append(':').append(BuildConfig.VERSION_CODE);
            for (String host : customHosts) {
                sb.append('|').append(host);
            }
            for (String text : texts) {
                sb.append('|').append(text == null ? 0 : text.length());
            }
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    private static void updateDigest(@NonNull MessageDigest digest, @NonNull String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    @NonNull
    private static String toHex(@NonNull byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int value = b & 0xFF;
            if (value < 0x10) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(value));
        }
        return sb.toString();
    }

    @Nullable
    private FilterEngine loadEngineCache(@NonNull String fingerprint) {
        File file = engineCacheFile();
        if (!file.isFile() || file.length() == 0) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(file), 64 * 1024))) {
            if (in.readInt() != ENGINE_CACHE_MAGIC) {
                throw new IOException("Bad filter engine cache magic");
            }
            if (in.readInt() != ENGINE_CACHE_VERSION) {
                throw new IOException("Stale filter engine cache version");
            }
            String stored = in.readUTF();
            if (!fingerprint.equals(stored)) {
                return null;
            }
            FilterEngine cached = new FilterEngine();
            cached.readFrom(in);
            return cached;
        } catch (Exception e) {
            Log.w(TAG, "Discarding invalid filter engine cache", e);
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return null;
        }
    }

    private void saveEngineCache(@NonNull String fingerprint, @NonNull FilterEngine value) {
        File file = engineCacheFile();
        File dir = file.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return;
        }
        File temp = null;
        try {
            temp = File.createTempFile("engine-", ".tmp", dir);
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(new FileOutputStream(temp), 64 * 1024))) {
                out.writeInt(ENGINE_CACHE_MAGIC);
                out.writeInt(ENGINE_CACHE_VERSION);
                out.writeUTF(fingerprint);
                value.writeTo(out);
                out.flush();
            }
            if (!temp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                if (file.exists()) {
                    file.delete();
                }
                //noinspection ResultOfMethodCallIgnored
                temp.renameTo(file);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not save filter engine cache", e);
        } finally {
            if (temp != null && temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    // ------------------------------------------------------------------
    // State / queries
    // ------------------------------------------------------------------

    public void setListener(@Nullable Listener value) {
        listener = value;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean value) {
        enabled = value;
        prefs.edit().putBoolean(KEY_ENABLED, value).apply();
        notifyFiltersChanged();
    }

    public boolean toggle() {
        setEnabled(!enabled);
        return enabled;
    }

    public int getBlockedCount() {
        return blockedCount.get();
    }

    public void resetBlockedCount() {
        blockedCount.set(0);
    }

    /**
     * @return true when the request should be blocked and short-circuited.
     */
    public boolean shouldBlock(@Nullable Uri request, @Nullable Uri page, boolean mainFrame) {
        return shouldBlock(request == null ? null : request.toString(),
                page == null ? null : page.getHost(), mainFrame);
    }

    /**
     * Fast path for {@code shouldInterceptRequest}: the caller passes the already-known
     * page host so neither the page URL nor its host is parsed for every subresource.
     */
    public boolean shouldBlock(@Nullable String requestUrl, @Nullable String pageHost,
                               boolean mainFrame) {
        return shouldBlock(requestUrl, pageHost, mainFrame, false);
    }

    public boolean shouldBlock(@Nullable String requestUrl, @Nullable String pageHost,
                               boolean mainFrame, boolean incognito) {
        if (!enabled || requestUrl == null || isSiteAllowed(pageHost)) {
            return false;
        }
        FilterEngine current = engine;
        if (current != null
                && current.isBlockedWithPageHost(requestUrl, pageHost, mainFrame)) {
            blockedCount.incrementAndGet();
            StatsStore.get(appContext).recordBlocked(requestUrl,
                    FilterEngine.hostOf(requestUrl), incognito);
            return true;
        }
        return false;
    }

    /** The response to serve instead of a blocked request, or null to let it load. */
    @Nullable
    public WebResourceResponse intercept(@NonNull String url, @Nullable String pageHost,
                                         boolean mainFrame) {
        return intercept(url, pageHost, mainFrame, false);
    }

    public WebResourceResponse intercept(@NonNull String url, @Nullable String pageHost,
                                         boolean mainFrame, boolean incognito) {
        if (!enabled || isSiteAllowed(pageHost)) {
            return null;
        }
        String resource = engine.match(url, pageHost, mainFrame);
        if (resource == null) {
            return null;
        }
        blockedCount.incrementAndGet();
        StatsStore.get(appContext).recordBlocked(url, FilterEngine.hostOf(url), incognito);
        return RedirectResources.get(resource, url);
    }

    /**
     * Removes tracking query parameters ($removeparam rules) from a main-frame
     * navigation URL. Returns the URL unchanged when blocking is off, the site is
     * allowed by the user, or no rule matches.
     */
    @NonNull
    public String cleanUrl(@NonNull String url, @Nullable String pageHost) {
        if (!enabled || url.indexOf('?') < 0
                || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return url;
        }
        String host = FilterEngine.hostOf(url);
        if (host == null || isSiteAllowed(host)) {
            return url;
        }
        FilterEngine current = engine;
        return current == null ? url : current.cleanUrl(url, pageHost);
    }

    /** CSS that hides cosmetic ad elements for the given page URL. */
    @NonNull
    public String getCosmeticCss(@Nullable String pageUrl) {
        if (!enabled || isSiteAllowed(pageUrl == null ? null : Uri.parse(pageUrl).getHost())) {
            return "";
        }
        FilterEngine current = engine;
        String css = current == null ? "" : current.buildCosmeticCss(pageUrl);
        StringBuilder all = new StringBuilder(css);
        for (String selector : hiddenElements(pageUrl == null ? null : Uri.parse(pageUrl).getHost())) {
            all.append(selector).append("{display:none!important}\n");
        }
        return all.toString();
    }

    /** Document-start JS implementing the filter lists' scriptlets. */
    @NonNull
    public String getScriptletJs() {
        if (!enabled) {
            return "";
        }
        FilterEngine current = engine;
        String js = current == null ? "" : current.buildScriptletJs();
        if (js.isEmpty() || allowedSites.isEmpty()) {
            return js;
        }
        StringBuilder guarded = new StringBuilder("if(!").append(
                new org.json.JSONArray(allowedSites).toString())
                .append(".some(function(d){var h=location.hostname;")
                .append("return h===d||h.slice(-d.length-1)==='.'+d;})){");
        return guarded.append(js).append('}').toString();
    }

    /** A fresh empty response per blocked request: a stream cannot be shared. */
    @NonNull
    public WebResourceResponse emptyResponse() {
        return new WebResourceResponse("text/plain", "utf-8", 200, "OK",
                Collections.singletonMap("Access-Control-Allow-Origin", "*"),
                new ByteArrayInputStream(new byte[0]));
    }

    /** Selectors the user picked to hide on this site. */
    @NonNull
    public Set<String> hiddenElements(@Nullable String host) {
        return host == null ? Collections.emptySet()
                : prefs.getStringSet("hidden:" + normalizeHost(host), Collections.emptySet());
    }

    public void hideElement(@NonNull String host, @NonNull String selector) {
        if (selector.isEmpty() || selector.length() > 500
                || selector.indexOf('{') >= 0 || selector.indexOf('}') >= 0) {
            return;
        }
        Set<String> all = new LinkedHashSet<>(hiddenElements(host));
        all.add(selector);
        prefs.edit().putStringSet("hidden:" + normalizeHost(host), all).apply();
        notifyFiltersChanged();
    }

    public void clearHiddenElements(@NonNull String host) {
        prefs.edit().remove("hidden:" + normalizeHost(host)).apply();
        notifyFiltersChanged();
    }

    /** Lets requests to one host load everywhere. */
    public void allowHost(@NonNull String host) {
        Set<String> hosts = new LinkedHashSet<>(
                prefs.getStringSet(KEY_ALLOWED_HOSTS, Collections.emptySet()));
        hosts.add(normalizeHost(host));
        prefs.edit().putStringSet(KEY_ALLOWED_HOSTS, hosts).apply();
        scheduleRebuild();
    }

    public void clearAllowedHosts() {
        prefs.edit().remove(KEY_ALLOWED_HOSTS).apply();
        scheduleRebuild();
    }

    /** True when the user allowed this host everywhere (@@||host^). */
    public boolean isHostAllowed(@Nullable String host) {
        if (host == null) {
            return false;
        }
        String value = normalizeHost(host);
        for (String allowed : prefs.getStringSet(KEY_ALLOWED_HOSTS, Collections.emptySet())) {
            if (value.equals(allowed) || value.endsWith("." + allowed)) {
                return true;
            }
        }
        return false;
    }

    /** Removes a per-host allow exception, e.g. when blocking the host again. */
    public boolean removeAllowedHost(@NonNull String host) {
        String value = normalizeHost(host);
        Set<String> hosts = new LinkedHashSet<>(
                prefs.getStringSet(KEY_ALLOWED_HOSTS, Collections.emptySet()));
        boolean removed = hosts.removeIf(
                allowed -> value.equals(allowed) || value.endsWith("." + allowed));
        if (removed) {
            prefs.edit().putStringSet(KEY_ALLOWED_HOSTS, hosts).apply();
            scheduleRebuild();
        }
        return removed;
    }

    private String allowRules() {
        StringBuilder rules = new StringBuilder();
        for (String host : new java.util.TreeSet<>(
                prefs.getStringSet(KEY_ALLOWED_HOSTS, Collections.emptySet()))) {
            rules.append("@@||").append(host).append("^\n");
        }
        return rules.toString();
    }

    /** True when the user turned blocking off for this site. */
    public boolean isSiteAllowed(@Nullable String host) {
        if (host == null) {
            return false;
        }
        String value = host.toLowerCase(Locale.ROOT);
        for (String site : allowedSites) {
            if (value.equals(site) || value.endsWith("." + site)) {
                return true;
            }
        }
        return false;
    }

    /** Toggles blocking for a site. Returns true when the site is now allowed. */
    public boolean toggleSiteAllowed(@NonNull String host) {
        String site = normalizeHost(host);
        Set<String> sites = new LinkedHashSet<>(allowedSites);
        boolean allow = !isSiteAllowed(site);
        if (allow) {
            sites.add(site);
        } else {
            sites.removeIf(s -> site.equals(s) || site.endsWith("." + s));
        }
        allowedSites = sites;
        prefs.edit().putStringSet(KEY_ALLOWED_SITES, sites).apply();
        notifyFiltersChanged();
        return allow;
    }

    /** User-managed blocked hostnames. */
    @NonNull
    public List<String> getCustomHosts() {
        List<String> hosts = new ArrayList<>(
                prefs.getStringSet(KEY_CUSTOM_HOSTS, Collections.emptySet()));
        Collections.sort(hosts);
        return hosts;
    }

    public boolean addCustomHost(@NonNull String input) {
        String host = normalizeHost(input);
        if (host.isEmpty() || host.contains(" ")) {
            return false;
        }
        Set<String> hosts = new LinkedHashSet<>(getCustomHosts());
        if (!hosts.add(host)) {
            return false;
        }
        prefs.edit().putStringSet(KEY_CUSTOM_HOSTS, hosts).apply();
        scheduleRebuild();
        return true;
    }

    public boolean removeCustomHost(@NonNull String host) {
        Set<String> hosts = new LinkedHashSet<>(getCustomHosts());
        if (!hosts.remove(host)) {
            return false;
        }
        prefs.edit().putStringSet(KEY_CUSTOM_HOSTS, hosts).apply();
        scheduleRebuild();
        return true;
    }

    // ------------------------------------------------------------------
    // Filter list facade
    // ------------------------------------------------------------------

    /** All configured filter list URLs, including the editable defaults. */
    @NonNull
    public List<String> getFilterSources() {
        return loader.getSources();
    }

    /** Filter lists that ship with the app. Used by "Restore defaults". */
    @NonNull
    public List<String> getDefaultSources() {
        return loader.getDefaultSources();
    }

    public boolean isDefaultSource(@NonNull String url) {
        return loader.isDefaultSource(url);
    }

    public boolean addFilterSource(@NonNull String url) {
        return loader.addSource(url);
    }

    public boolean removeFilterSource(@NonNull String url) {
        return loader.removeSource(url);
    }

    public boolean isSourceCached(@NonNull String url) {
        return loader.isSourceCached(url);
    }

    /** Last successful download time for a list, or 0 when it has never downloaded. */
    public long getSourceLastUpdated(@NonNull String url) {
        return loader.getLastUpdated(url);
    }

    /** Total size of the on-disk filter cache, in bytes. */
    public long getFilterCacheSize() {
        return loader.getCacheSize();
    }

    /** Active filter preset: light, standard, or strict. */
    @NonNull
    public String getFilterPreset() {
        return loader.getPreset();
    }

    public void setFilterPreset(@NonNull String preset) {
        loader.setPreset(preset);
    }

    public void refreshAllFilters(@Nullable FilterListLoader.RefreshCallback callback) {
        loader.refreshAll(callback);
    }

    public void refreshFilterSource(@NonNull String url,
                                    @Nullable FilterListLoader.RefreshCallback callback) {
        loader.refreshSource(url, callback);
    }

    public void restoreDefaultSources() {
        loader.restoreDefaults();
    }

    @NonNull
    private static String normalizeHost(@NonNull String input) {
        String value = input.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return "";
        }
        String withScheme = value.contains("://") ? value : "http://" + value;
        String host;
        try {
            host = Uri.parse(withScheme).getHost();
        } catch (Exception e) {
            host = null;
        }
        if (host == null || host.isEmpty()) {
            host = value;
        }
        if (host.startsWith("www.")) {
            host = host.substring(4);
        }
        return host;
    }

    public void shutdown() {
        shutdown.set(true);
        listener = null;
        mainHandler.removeCallbacksAndMessages(null);
        buildExecutor.shutdownNow();
        synchronized (rebuildLock) {
            rebuildRequested = false;
            rebuildRunning = false;
        }
        loader.shutdown();
    }
}
