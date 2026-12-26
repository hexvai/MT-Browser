package com.mt.browser;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Records the m3u8 / mpd / progressive-video resources of a single tab's WebView, plus
 * ClearKey DRM material reported by the injected page script.
 *
 * <p>Detection layers:
 * <ol>
 *   <li>URL classification (extension, query hints) with ad / segment / asset filtering.</li>
 *   <li>Page-script reports (iframe Referer, MPD, KID/key).</li>
 *   <li>Background content probe for extension-less URLs (first 2 KB: #EXTM3U, &lt;MPD,
 *       ftyp / EBML / FLV magic, then Content-Type).</li>
 * </ol>
 *
 * <p>Items are de-duplicated by a canonical key (host + path + non-volatile query params),
 * so the same stream with a refreshed token is one entry carrying the newest URL.
 * Headers merge across captures (explicit wins) and fall back to the page URL as Referer.
 */
public final class MediaSniffer {

    public interface Listener {
        void onMediaChanged(int count);
    }

    /** One captured ClearKey entry, mirroring the extension's entry shape. */
    public static final class ClearKeyEntry {
        public final int index;
        @NonNull public final String kid;
        @NonNull public final String key;
        @NonNull public final String mpd;
        public final long time;

        ClearKeyEntry(int index, @NonNull String kid, @NonNull String key,
                      @NonNull String mpd, long time) {
            this.index = index;
            this.kid = kid;
            this.key = key;
            this.mpd = mpd;
            this.time = time;
        }
    }

    // ---------------------------------------------------------------------------------
    // Constants
    // ---------------------------------------------------------------------------------

    private static final int MAX_ITEMS = 150;
    private static final int MAX_KEYS = 32;
    private static final int MAX_PROBES_PER_PAGE = 30;
    private static final int MAX_URL_LENGTH = 4096;
    private static final int MAX_HEADER_VALUE_LENGTH = 4096;
    private static final int PROBE_BYTES = 2048;
    private static final long MIN_PROGRESSIVE_BYTES = 256 * 1024L;

    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    /** Static assets and segments that are never a playable entry point. */
    private static final String[] IGNORED_EXT = {
            ".ts", ".m4s", ".cmfv", ".cmfa", ".aac", ".vtt", ".srt", ".key",
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".css", ".js",
            ".ico", ".woff", ".woff2"
    };

    /** Progressive video containers ExoPlayer can play; all reported as TYPE_MP4. */
    private static final String[] PROGRESSIVE_EXT = {
            ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".flv"
    };

    /** fMP4 init/segment file names that end in .mp4 but are not standalone videos. */
    private static final Pattern SEGMENT_NAME = Pattern.compile(
            "^(init|seg|segment|chunk|frag|fragment)([-_.].*)?\\.(mp4|m4v)$");

    /** Headers that must never be replayed from a WebView capture. */
    private static final String[] BLOCKED_HEADERS = {
            "accept-encoding", "range", "if-range", "if-none-match", "if-modified-since",
            "connection", "keep-alive", "host", "content-length", "content-type",
            "transfer-encoding", "te", "upgrade", "upgrade-insecure-requests"
    };

    /** Query params that change on every request and must not split one stream in two. */
    private static final Set<String> VOLATILE_PARAMS = new HashSet<>();

    static {
        String[] names = {
                "token", "tkn", "tok", "expires", "expire", "expiry", "exp", "signature",
                "sig", "hmac", "hdnts", "hdnea", "policy", "key-pair-id", "ts",
                "timestamp", "nonce", "_", "rnd", "random", "cb", "cachebust", "auth",
                "authorization", "session", "sessionid"
        };
        Collections.addAll(VOLATILE_PARAMS, names);
    }

    private static final String[] AD_HOSTS = {
            "doubleclick.net", "googlesyndication", "googleadservices", "imasdk.googleapis",
            "adservice.google", "adsystem", "adnxs", "adsrvr", "taboola", "outbrain",
            "popads", "propellerads", "exoclick", "juicyads", "trafficjunky", "moatads",
            "scorecardresearch", "smartadserver", "pubmatic", "rubiconproject", "openx.net",
            "criteo", "amazon-adsystem", "googletagmanager", "google-analytics"
    };

    private static final String[] AD_PATHS = {
            "/vmap", "/vast/", "/vast.", "/adserver", "/preroll", "/ads/", "/adtag"
    };

    /** Words that make an extension-less URL worth a content probe. */
    private static final String[] PROBE_HINTS = {
            "video", "stream", "play", "manifest", "master", "playlist", "hls", "dash",
            "vod", "live", "media", "source", "get_file", "getfile", "download"
    };

    /** Server-side script extensions that often front a stream. */
    private static final String[] PROBE_EXT = {
            "", "php", "asp", "aspx", "jsp", "cgi", "do", "action"
    };

    // Flip to true only while debugging: it logs every request URL (tokens included).
    private static final boolean DEBUG_CAPTURE = false;
    private static final String TAG = "MTCAPTURE";

    // ---------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------

    /** Supplies cookies for probe requests without touching the default profile. */
    public interface CookieProvider {
        @Nullable
        String getCookie(@NonNull String url);
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean notifyPending = new AtomicBoolean(false);
    @Nullable
    private final Listener listener;
    /** Non-null for private tabs bound to an isolated WebKit profile. */
    @Nullable
    private final CookieProvider cookieProvider;

    /** canonical key -> item. Guarded by itself. */
    private final Map<String, MediaItem> items = new LinkedHashMap<>();
    /** canonical key -> newest full URL. Guarded by {@link #items}. */
    private final Map<String, String> latestUrl = new HashMap<>();

    // ClearKey state (mirrors background.js pageData[url])
    private volatile String currentMpd = "";
    /** Raw 16-byte key reported before any KID placeholder existed. */
    private volatile String pendingRawKey = "";
    private final List<ClearKeyEntry> clearKeyEntries = new ArrayList<>();

    private volatile String currentPageUrl = "";
    private volatile String userAgent = DEFAULT_UA;

    private volatile boolean enabled = true;
    private volatile boolean probeEnabled = true;
    private volatile boolean adFilterEnabled = true;

    private final AtomicInteger generation = new AtomicInteger(0);
    private final Set<String> probed = new HashSet<>();
    /** canonical key -> quality/size/format metadata. Guarded by itself. */
    private final Map<String, MediaMeta> metaCache = new HashMap<>();
    private final Set<String> metaProbed = new HashSet<>();
    /** Variant canonical key -> master canonical key, learned from HLS masters. */
    private final Map<String, String> masterOf = new HashMap<>();
    private final ThreadPoolExecutor probeExecutor;

    public MediaSniffer(@Nullable Listener listener) {
        this(listener, null);
    }

    public MediaSniffer(@Nullable Listener listener,
                        @Nullable CookieProvider cookieProvider) {
        this.listener = listener;
        this.cookieProvider = cookieProvider;
        probeExecutor = new ThreadPoolExecutor(1, 2, 10L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(64),
                r -> {
                    Thread t = new Thread(r, "mt-sniff-probe");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardPolicy());
        probeExecutor.allowCoreThreadTimeOut(true);
    }

    // ---------------------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------------------

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Background content probing for extension-less URLs (default on). Turn off if a site
     *  uses single-use tokens that a probe request would consume. */
    public void setProbeEnabled(boolean probeEnabled) {
        this.probeEnabled = probeEnabled;
    }

    /** Skips known ad / tracker hosts and VAST / preroll paths (default on). */
    public void setAdFilterEnabled(boolean adFilterEnabled) {
        this.adFilterEnabled = adFilterEnabled;
    }

    /** Pass webView.getSettings().getUserAgentString() so probes look like the page. */
    public void setUserAgent(@Nullable String ua) {
        if (ua != null && !ua.isEmpty() && ua.length() <= 512) {
            this.userAgent = ua;
        }
    }

    /**
     * Call from WebViewClient.onPageStarted and doUpdateVisitedHistory so single-page apps
     * keep a correct default Referer.
     */
    public void setPageUrl(@Nullable String url) {
        if (url == null || url.length() > MAX_URL_LENGTH
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return;
        }
        try {
            currentPageUrl = Uri.parse(url).buildUpon().fragment(null).build().toString();
        } catch (Exception e) {
            currentPageUrl = url;
        }
    }

    /** Call when the tab is closed. Stops pending probes. */
    public void release() {
        enabled = false;
        generation.incrementAndGet();
        probeExecutor.shutdownNow();
        synchronized (items) {
            items.clear();
            latestUrl.clear();
        }
        synchronized (clearKeyEntries) {
            clearKeyEntries.clear();
        }
        synchronized (probed) {
            probed.clear();
        }
        synchronized (metaCache) {
            metaCache.clear();
            metaProbed.clear();
            masterOf.clear();
        }
        currentMpd = "";
        currentPageUrl = "";
        pendingRawKey = "";
        notifyChanged();
    }

    // ---------------------------------------------------------------------------------
    // Queries
    // ---------------------------------------------------------------------------------

    public int size() {
        synchronized (items) {
            return items.size();
        }
    }

    /** Number of distinct videos, grouping quality versions of the same capture. */
    public int groupedSize() {
        Set<String> keys = new HashSet<>();
        synchronized (items) {
            for (MediaItem item : items.values()) {
                keys.add(groupKeyFor(item));
            }
        }
        return keys.size();
    }

    /** Group key for the media sheet: manifest relationship wins over path rules. */
    @NonNull
    public String groupKeyFor(@NonNull MediaItem item) {
        synchronized (metaCache) {
            String master = masterOf.get(canonicalKey(item.url));
            if (master != null) {
                return "master:" + master;
            }
        }
        return MediaGrouper.groupKey(item.url, item.type, item.title);
    }

    @NonNull
    public List<MediaItem> getItems() {
        synchronized (items) {
            List<MediaItem> list = new ArrayList<>(items.values());
            Collections.reverse(list);
            return list;
        }
    }

    /** All ClearKey entries captured on this tab, newest first. */
    @NonNull
    public List<ClearKeyEntry> getClearKeyEntries() {
        synchronized (clearKeyEntries) {
            List<ClearKeyEntry> copy = new ArrayList<>(clearKeyEntries);
            Collections.reverse(copy);
            return copy;
        }
    }

    public void reset() {
        if (DEBUG_CAPTURE) Log.d(TAG, "reset() called");
        generation.incrementAndGet();
        synchronized (probed) {
            probed.clear();
        }
        synchronized (metaCache) {
            metaCache.clear();
            metaProbed.clear();
            masterOf.clear();
        }
        boolean changed;
        synchronized (items) {
            changed = !items.isEmpty();
            items.clear();
            latestUrl.clear();
        }
        synchronized (clearKeyEntries) {
            if (!clearKeyEntries.isEmpty()) {
                clearKeyEntries.clear();
                changed = true;
            }
        }
        currentMpd = "";
        pendingRawKey = "";
        if (changed) {
            notifyChanged();
        }
    }

    // ---------------------------------------------------------------------------------
    // Request entry points
    // ---------------------------------------------------------------------------------

    public void onMainFrameRequest(@Nullable Uri uri, @Nullable Map<String, String> headers) {
        if (DEBUG_CAPTURE) Log.d(TAG, "onMainFrameRequest: " + uri);
        reset();
        if (uri != null) {
            setPageUrl(uri.toString());
        }
        handleRequest(uri, headers, "GET", false);
    }

    public void onRequest(@Nullable Uri uri, @Nullable Map<String, String> headers) {
        handleRequest(uri, headers, "GET", true);
    }

    /** Preferred overload: the method lets the sniffer skip probing for POST requests. */
    public void onRequest(@Nullable Uri uri, @Nullable Map<String, String> headers,
                          @Nullable String method) {
        handleRequest(uri, headers, method, true);
    }

    private void handleRequest(@Nullable Uri uri, @Nullable Map<String, String> headers,
                               @Nullable String method, boolean allowProbe) {
        if (uri == null || !enabled || uri.toString().length() > MAX_URL_LENGTH) {
            return;
        }
        final int gen = generation.get();
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return;
        }
        if (adFilterEnabled && isAdUrl(uri)) {
            return;
        }
        if (DEBUG_CAPTURE) Log.d(TAG, "onRequest: " + uri);

        String type = classify(uri);
        if (type != null) {
            add(uri.toString(), type, headers, gen);
            return;
        }
        if (allowProbe && probeEnabled
                && (method == null || "GET".equalsIgnoreCase(method))
                && isProbeCandidate(uri)) {
            scheduleProbe(uri.toString(), headers);
        }
    }

    public void onScriptReport(@Nullable String url, @Nullable String kind,
                               @Nullable String frame) {
        if (!enabled) {
            return;
        }
        if (DEBUG_CAPTURE) Log.d(TAG, "onScriptReport: url=" + url + " kind=" + kind
                + " frame=" + frame);
        if (url == null || url.length() > MAX_URL_LENGTH
                || (kind != null && kind.length() > 32)
                || (frame != null && frame.length() > MAX_URL_LENGTH)
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return;
        }
        // Note: video players are usually embedded in cross-origin iframes, so
        // reports from other frame hosts must be accepted or embedded streams
        // are never captured. Length caps + key-overwrite protection above
        // bound what a hostile frame can inject.
        final int gen = generation.get();
        Uri parsed = Uri.parse(url);
        if (adFilterEnabled && isAdUrl(parsed)) {
            return;
        }
        String type = classify(parsed);
        if (type == null) {
            if ("hls".equalsIgnoreCase(kind)) {
                type = MediaItem.TYPE_HLS;
            } else if ("dash".equalsIgnoreCase(kind)) {
                type = MediaItem.TYPE_DASH;
            } else if ("mp4".equalsIgnoreCase(kind) || "mkv".equalsIgnoreCase(kind)
                    || "webm".equalsIgnoreCase(kind)) {
                type = MediaItem.TYPE_MP4;
            } else {
                return;
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (frame != null && (frame.startsWith("http://") || frame.startsWith("https://"))) {
            headers.put("Referer", frame);
            if (MediaItem.TYPE_HLS.equals(type) || MediaItem.TYPE_DASH.equals(type)) {
                String origin = originOf(frame);
                if (origin != null) {
                    headers.put("Origin", origin);
                }
            }
        }
        add(url, type, headers, gen);
    }

    /**
     * Mirrors the extension's 'MPD' message: records the last-seen MPD URL for the page,
     * surfaces it as a DASH item, and attaches any keys captured before the MPD.
     */
    public void onMpdReport(@Nullable String mpdUrl) {
        if (!enabled || mpdUrl == null || mpdUrl.isEmpty()
                || mpdUrl.length() > MAX_URL_LENGTH) {
            return;
        }
        final int gen = generation.get();
        if (!mpdUrl.startsWith("http://") && !mpdUrl.startsWith("https://")) {
            return;
        }
        currentMpd = mpdUrl;
        add(mpdUrl, MediaItem.TYPE_DASH, Collections.<String, String>emptyMap(), gen);

        List<ClearKeyEntry> pending = new ArrayList<>();
        synchronized (clearKeyEntries) {
            for (int i = 0; i < clearKeyEntries.size(); i++) {
                ClearKeyEntry e = clearKeyEntries.get(i);
                if (!e.key.isEmpty() && e.mpd.isEmpty()) {
                    ClearKeyEntry updated =
                            new ClearKeyEntry(e.index, e.kid, e.key, mpdUrl, e.time);
                    clearKeyEntries.set(i, updated);
                    pending.add(updated);
                }
            }
        }
        for (ClearKeyEntry e : pending) {
            attachKeyToItem(mpdUrl, e.kid, e.key, gen);
        }
        if (!pending.isEmpty()) {
            notifyChanged();
        }
    }

    /** Mirrors the extension's 'KID' message: placeholder entry filled in by the key later. */
    public void onKidReport(@Nullable String kidHex) {
        if (!enabled || kidHex == null || kidHex.length() > 64) {
            return;
        }
        String kid = normalizeHex(kidHex);
        if (kid == null) {
            return;
        }
        final int gen = generation.get();
        String rawKey = pendingRawKey;
        boolean paired = false;
        synchronized (clearKeyEntries) {
            for (int i = 0; i < clearKeyEntries.size(); i++) {
                ClearKeyEntry e = clearKeyEntries.get(i);
                if (e.kid.equals(kid)) {
                    if (e.key.isEmpty() && !rawKey.isEmpty()) {
                        clearKeyEntries.set(i, new ClearKeyEntry(e.index, kid, rawKey,
                                e.mpd.isEmpty() ? currentMpd : e.mpd, e.time));
                        paired = true;
                    } else {
                        return;
                    }
                    break;
                }
            }
            if (!paired && clearKeyEntries.stream().noneMatch(e -> e.kid.equals(kid))) {
                evictKeysLocked();
                paired = !rawKey.isEmpty();
                clearKeyEntries.add(new ClearKeyEntry(clearKeyEntries.size() + 1, kid,
                        rawKey, currentMpd, System.currentTimeMillis()));
            }
        }
        if (paired) {
            pendingRawKey = "";
            if (!currentMpd.isEmpty()) {
                attachKeyToItem(currentMpd, kid, rawKey, gen);
            }
        }
        notifyChanged();
    }

    /** Caller must hold the clearKeyEntries lock. Evicts oldest placeholders first. */
    private void evictKeysLocked() {
        while (clearKeyEntries.size() >= MAX_KEYS) {
            int victim = 0;
            for (int i = 0; i < clearKeyEntries.size(); i++) {
                if (clearKeyEntries.get(i).key.isEmpty()) {
                    victim = i;
                    break;
                }
            }
            clearKeyEntries.remove(victim);
        }
    }

    /**
     * Mirrors the extension's 'CAPTURED' message: a full (kid, key) pair from the license
     * response. A placeholder for the same KID is backfilled, and the pair is always
     * attached to the current DASH item so playback can use it.
     */
    public void onClearKeyCaptured(@Nullable String kidHex, @Nullable String keyHex) {
        if (!enabled || keyHex == null || keyHex.length() > 64
                || (kidHex != null && kidHex.length() > 64)) {
            return;
        }
        final int gen = generation.get();
        String kid = normalizeHex(kidHex);
        String key = normalizeHex(keyHex);
        if (key == null) {
            return;
        }
        if (kid == null) {
            // Raw key with no KID: pair with the oldest pending placeholder, or
            // hold it until a KID report arrives.
            if (kidHex != null && !kidHex.trim().isEmpty()) {
                return; // malformed non-empty KID
            }
            synchronized (clearKeyEntries) {
                for (ClearKeyEntry e : clearKeyEntries) {
                    if (e.key.isEmpty()) {
                        kid = e.kid;
                        break;
                    }
                }
            }
            if (kid == null) {
                pendingRawKey = key;
                return;
            }
        }
        final String mpd = currentMpd;
        boolean entryChanged = false;
        synchronized (clearKeyEntries) {
            int found = -1;
            for (int i = 0; i < clearKeyEntries.size(); i++) {
                if (clearKeyEntries.get(i).kid.equals(kid)) {
                    found = i;
                    break;
                }
            }
            if (found >= 0) {
                ClearKeyEntry e = clearKeyEntries.get(found);
                if (e.key.isEmpty()) {
                    clearKeyEntries.set(found, new ClearKeyEntry(
                            e.index, kid, key, mpd.isEmpty() ? e.mpd : mpd, e.time));
                    entryChanged = true;
                } else {
                    key = e.key; // never overwrite a captured key
                }
            } else {
                evictKeysLocked();
                clearKeyEntries.add(new ClearKeyEntry(
                        clearKeyEntries.size() + 1, kid, key, mpd, System.currentTimeMillis()));
                entryChanged = true;
            }
        }
        if (!mpd.isEmpty()) {
            attachKeyToItem(mpd, kid, key, gen);
        }
        if (entryChanged) {
            notifyChanged();
        }
    }

    private void attachKeyToItem(@NonNull String mpdUrl,
                                 @NonNull String kid, @NonNull String key, int gen) {
        if (!enabled || gen != generation.get()) {
            return;
        }
        String canon = canonicalKey(mpdUrl);
        synchronized (items) {
            if (gen != generation.get()) {
                return;
            }
            MediaItem existing = items.get(canon);
            List<String> kids = new ArrayList<>();
            if (existing != null) {
                kids.addAll(existing.kids);
            }
            if (!kids.contains(kid)) {
                kids.add(kid);
            }
            String type = existing != null ? existing.type : MediaItem.TYPE_DASH;
            String title = existing != null ? existing.title
                    : deriveTitle(mpdUrl, MediaItem.TYPE_DASH);
            Map<String, String> base = existing != null
                    ? existing.headers : Collections.<String, String>emptyMap();
            Map<String, String> headers = mergeHeaders(
                    base, Collections.<String, String>emptyMap(), MediaItem.TYPE_DASH);
            String effectiveKey = existing != null && existing.clearKey != null
                    && !existing.clearKey.isEmpty() ? existing.clearKey : key;
            if (existing == null) {
                evictItemsLocked();
            }
            items.put(canon, new MediaItem(mpdUrl, type, title, headers, kids, effectiveKey));
            latestUrl.put(canon, mpdUrl);
        }
    }

    // ---------------------------------------------------------------------------------
    // Item storage
    // ---------------------------------------------------------------------------------

    private void add(@NonNull String url, @NonNull String type,
                     @Nullable Map<String, String> headers, int gen) {
        if (!enabled || url.length() > MAX_URL_LENGTH || gen != generation.get()) {
            return;
        }
        String canon = canonicalKey(url);
        synchronized (items) {
            if (gen != generation.get()) {
                return; // page changed while this report was in flight
            }
            MediaItem existing = items.get(canon);
            Map<String, String> base = existing != null
                    ? existing.headers : Collections.<String, String>emptyMap();
            Map<String, String> merged = mergeHeaders(base, sanitize(headers), type);

            if (existing != null) {
                boolean sameType = existing.type.equals(type);
                boolean sameUrl = url.equals(latestUrl.get(canon));
                if (sameType && sameUrl && merged.equals(existing.headers)) {
                    return; // nothing new
                }
                String title = sameType ? existing.title : deriveTitle(url, type);
                items.put(canon, new MediaItem(url, type, title, merged,
                        existing.kids, existing.clearKey));
                latestUrl.put(canon, url); // newest URL carries the freshest token
            } else {
                evictItemsLocked();
                items.put(canon, new MediaItem(url, type, deriveTitle(url, type), merged,
                        Collections.<String>emptyList(), null));
                latestUrl.put(canon, url);
                if (DEBUG_CAPTURE) Log.d(TAG, "add: " + type + " " + url
                        + " total=" + items.size());
            }
        }
        notifyChanged();
    }

    /** Caller must hold the items lock. */
    private void evictItemsLocked() {
        while (items.size() >= MAX_ITEMS) {
            Iterator<String> it = items.keySet().iterator();
            if (!it.hasNext()) {
                return;
            }
            String eldest = it.next();
            it.remove();
            latestUrl.remove(eldest);
        }
    }

    /**
     * Explicit headers win over older ones. Missing Referer falls back to the page URL,
     * and missing Origin (HLS/DASH only) to the origin of the effective Referer.
     */
    @NonNull
    private Map<String, String> mergeHeaders(@NonNull Map<String, String> base,
                                             @NonNull Map<String, String> explicit,
                                             @NonNull String type) {
        Map<String, String> out = new LinkedHashMap<>(base);
        for (Map.Entry<String, String> e : explicit.entrySet()) {
            removeIgnoreCase(out, e.getKey());
            out.put(e.getKey(), e.getValue());
        }
        String page = currentPageUrl;
        if (!page.isEmpty() && getIgnoreCase(out, "Referer") == null) {
            out.put("Referer", page);
        }
        if ((MediaItem.TYPE_HLS.equals(type) || MediaItem.TYPE_DASH.equals(type))
                && getIgnoreCase(out, "Origin") == null) {
            String origin = originOf(getIgnoreCase(out, "Referer"));
            if (origin != null) {
                out.put("Origin", origin);
            }
        }
        return Collections.unmodifiableMap(out);
    }

    // ---------------------------------------------------------------------------------
    // Content probe (extension-less URLs)
    // ---------------------------------------------------------------------------------

    private void scheduleProbe(@NonNull final String url, @Nullable Map<String, String> headers) {
        String key = canonicalKey(url);
        synchronized (probed) {
            if (probed.size() >= MAX_PROBES_PER_PAGE || !probed.add(key)) {
                return;
            }
        }
        final int gen = generation.get();
        final Map<String, String> probeHeaders =
                mergeHeaders(Collections.<String, String>emptyMap(), sanitize(headers), "probe");
        try {
            probeExecutor.execute(() -> runProbe(url, probeHeaders, gen));
        } catch (RejectedExecutionException ignored) {
            // Executor released: tab is gone.
        }
    }

    private void runProbe(@NonNull String url, @NonNull Map<String, String> headers, int gen) {
        if (gen != generation.get() || !enabled || !probeEnabled) {
            return;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(true);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", userAgent);
            c.setRequestProperty("Accept", "*/*");
            // Magic-byte detection needs the raw bytes, never a gzip wrapper.
            c.setRequestProperty("Accept-Encoding", "identity");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                if (k != null && !"range".equalsIgnoreCase(k)
                        && !"user-agent".equalsIgnoreCase(k)) {
                    c.setRequestProperty(k, e.getValue());
                }
            }
            if (getIgnoreCase(headers, "Cookie") == null) {
                try {
                    // A private tab supplies its profile-scoped cookie provider. Even
                    // when it returns null, never fall back to the default profile's
                    // global CookieManager for those tabs.
                    String cookie = cookieProvider != null
                            ? cookieProvider.getCookie(url)
                            : CookieManager.getInstance().getCookie(url);
                    if (cookie != null && !cookie.isEmpty()) {
                        c.setRequestProperty("Cookie", cookie);
                    }
                } catch (Exception ignored) {
                    // No cookie available.
                }
            }
            c.setRequestProperty("Range", "bytes=0-" + (PROBE_BYTES - 1));

            int code = c.getResponseCode();
            if (code >= 400) {
                return;
            }
            String contentType = c.getContentType();
            long total = totalLength(c, code);

            byte[] buf = new byte[PROBE_BYTES];
            int n = 0;
            InputStream in = c.getInputStream();
            try {
                int r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) {
                    n += r;
                }
            } finally {
                try {
                    in.close();
                } catch (Exception ignored) {
                    // Closing a partially read stream may throw; irrelevant.
                }
            }

            String type = detectType(buf, n, contentType);
            if (type == null) {
                return;
            }
            if (MediaItem.TYPE_MP4.equals(type) && total > 0 && total < MIN_PROGRESSIVE_BYTES) {
                return; // tiny: bumper or segment
            }
            if (gen != generation.get() || !enabled) {
                return; // page changed while probing
            }
            if (DEBUG_CAPTURE) Log.d(TAG, "probe: " + type + " " + url);
            add(url, type, headers, gen);
        } catch (Exception e) {
            if (DEBUG_CAPTURE) Log.d(TAG, "probe failed: " + url + " " + e);
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static long totalLength(@NonNull HttpURLConnection c, int code) {
        String range = c.getHeaderField("Content-Range");
        if (range != null) {
            int slash = range.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < range.length()) {
                try {
                    return Long.parseLong(range.substring(slash + 1).trim());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
            return -1;
        }
        if (code == 200) {
            return c.getContentLengthLong();
        }
        return -1;
    }

    @Nullable
    private static String detectType(@NonNull byte[] b, int n, @Nullable String contentType) {
        // 1) Magic bytes: the most reliable signal.
        int start = (n >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB
                && (b[2] & 0xFF) == 0xBF) ? 3 : 0;
        if (n > start) {
            String head = new String(b, start, n - start, StandardCharsets.ISO_8859_1);
            if (head.trim().startsWith("#EXTM3U")) {
                return MediaItem.TYPE_HLS;
            }
            if (head.contains("<MPD")) {
                return MediaItem.TYPE_DASH;
            }
        }
        if (n >= 8) {
            String box = new String(b, 4, 4, StandardCharsets.ISO_8859_1);
            if (box.equals("ftyp") || box.equals("moov") || box.equals("mdat")) {
                return MediaItem.TYPE_MP4;
            }
        }
        if (n >= 4 && (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45
                && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) {
            return MediaItem.TYPE_MP4; // Matroska / WebM
        }
        if (n >= 3 && b[0] == 'F' && b[1] == 'L' && b[2] == 'V') {
            return MediaItem.TYPE_MP4;
        }

        // 2) Content-Type fallback.
        if (contentType != null) {
            String ct = contentType.toLowerCase(Locale.ROOT);
            if (ct.contains("mpegurl")) {
                return MediaItem.TYPE_HLS;
            }
            if (ct.contains("dash+xml")) {
                return MediaItem.TYPE_DASH;
            }
            if (ct.startsWith("video/") && !ct.contains("mp2t")) {
                return MediaItem.TYPE_MP4;
            }
        }
        return null;
    }

    private static boolean isProbeCandidate(@NonNull Uri uri) {
        String path = uri.getPath();
        String p = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (p.isEmpty() || p.equals("/")) {
            return false;
        }
        String last = uri.getLastPathSegment();
        String ext = "";
        if (last != null) {
            int dot = last.lastIndexOf('.');
            if (dot >= 0) {
                ext = last.substring(dot + 1).toLowerCase(Locale.ROOT);
            }
        }
        boolean extOk = false;
        for (String e : PROBE_EXT) {
            if (e.equals(ext)) {
                extOk = true;
                break;
            }
        }
        if (!extOk) {
            return false;
        }
        String q = uri.getQuery() == null ? "" : uri.getQuery().toLowerCase(Locale.ROOT);
        for (String hint : PROBE_HINTS) {
            if (p.contains(hint) || q.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------------
    // Classification & filters
    // ---------------------------------------------------------------------------------

    private static boolean hasExt(@NonNull String path, @NonNull String ext) {
        return path.endsWith(ext) || path.contains(ext + "/") || path.contains(ext + ";");
    }

    @Nullable
    private static String classify(@NonNull Uri uri) {
        String path = uri.getPath();
        String p = path == null ? "" : path.toLowerCase(Locale.ROOT);

        // Segments and static assets first, so "/video.mp4/seg-1.m4s" is not an MP4.
        for (String ext : IGNORED_EXT) {
            if (p.endsWith(ext)) {
                return null;
            }
        }
        if (hasExt(p, ".mpd")) {
            return MediaItem.TYPE_DASH;
        }
        if (hasExt(p, ".m3u8") || hasExt(p, ".m3u")) {
            return MediaItem.TYPE_HLS;
        }
        for (String ext : PROGRESSIVE_EXT) {
            if (hasExt(p, ext)) {
                String last = uri.getLastPathSegment();
                if (last != null && SEGMENT_NAME.matcher(last.toLowerCase(Locale.ROOT)).matches()) {
                    return null; // fMP4 init / segment file
                }
                return MediaItem.TYPE_MP4;
            }
        }

        String query = uri.getQuery();
        if (query != null) {
            String q = query.toLowerCase(Locale.ROOT);
            if (q.contains(".mpd") || q.contains("mpd=") || q.contains("=dash")) {
                return MediaItem.TYPE_DASH;
            }
            if (q.contains(".m3u8") || q.contains("m3u8=") || q.contains("=m3u8")
                    || q.contains("=hls")) {
                return MediaItem.TYPE_HLS;
            }
            for (String ext : PROGRESSIVE_EXT) {
                if (q.contains(ext)) {
                    return MediaItem.TYPE_MP4;
                }
            }
        }
        return null;
    }

    private static boolean isAdUrl(@NonNull Uri uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        for (String ad : AD_HOSTS) {
            if (host.contains(ad)) {
                return true;
            }
        }
        String p = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        for (String ad : AD_PATHS) {
            if (p.contains(ad)) {
                return true;
            }
        }
        return false;
    }

    /** host[:port] + path + non-volatile query params (sorted), so a refreshed token does
     *  not create a second list entry. */
    @NonNull
    static String canonicalKey(@NonNull String url) {
        try {
            Uri u = Uri.parse(url);
            StringBuilder sb = new StringBuilder();
            String host = u.getHost();
            sb.append(host == null ? "" : host.toLowerCase(Locale.ROOT));
            if (u.getPort() > 0) {
                sb.append(':').append(u.getPort());
            }
            sb.append(u.getPath() == null ? "" : u.getPath());

            TreeMap<String, String> params = new TreeMap<>();
            for (String name : u.getQueryParameterNames()) {
                String ln = name.toLowerCase(Locale.ROOT);
                if (VOLATILE_PARAMS.contains(ln) || ln.startsWith("x-amz-")
                        || ln.startsWith("x-goog-")) {
                    continue;
                }
                String v = u.getQueryParameter(name);
                params.put(name, v == null ? "" : v);
            }
            char sep = '?';
            for (Map.Entry<String, String> e : params.entrySet()) {
                sb.append(sep).append(e.getKey()).append('=').append(e.getValue());
                sep = '&';
            }
            return sb.toString();
        } catch (Exception e) {
            return url; // opaque / malformed URI: fall back to the raw string
        }
    }

    @NonNull
    private static Map<String, String> sanitize(@Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null || key.isEmpty() || key.startsWith(":")
                    || key.length() > 128 || out.size() >= 32) {
                continue;
            }
            value = value.replace("\r", "").replace("\n", "");
            if (value.length() > MAX_HEADER_VALUE_LENGTH) {
                value = value.substring(0, MAX_HEADER_VALUE_LENGTH);
            }
            String lower = key.toLowerCase(Locale.ROOT);
            boolean blocked = false;
            for (String b : BLOCKED_HEADERS) {
                if (b.equals(lower)) {
                    blocked = true;
                    break;
                }
            }
            if (!blocked) {
                out.put(key, value);
            }
        }
        return out;
    }


    // ---------------------------------------------------------------------------------
    // Quality / size / format metadata for the media sheet
    // ---------------------------------------------------------------------------------

    private static final int MAX_META_PROBES_PER_PAGE = 30;
    private static final int META_MANIFEST_BYTES = 256 * 1024;

    /** Best metadata known right now without any network work. */
    @NonNull
    public MediaMeta cachedMeta(@NonNull MediaItem item) {
        synchronized (metaCache) {
            MediaMeta cached = metaCache.get(canonicalKey(item.url));
            if (cached != null) {
                return cached;
            }
        }
        return MediaMeta.fromUrl(item.url, item.type);
    }

    /**
     * Resolves quality/size/format for one item: URL tokens instantly, then one bounded
     * background probe (HLS/DASH manifest parse, or HEAD/range size for progressive
     * files) when probing is enabled. Result is cached per page; callback runs on the
     * main thread. Single-use-token caution matches the content probe: probeEnabled off
     * means no request at all.
     */
    public void requestMeta(@NonNull MediaItem item,
                            @NonNull java.util.function.Consumer<MediaMeta> callback) {
        String key = canonicalKey(item.url);
        MediaMeta cached;
        synchronized (metaCache) {
            cached = metaCache.get(key);
            if (cached != null) {
                mainHandler.post(() -> callback.accept(cached));
                return;
            }
        }
        MediaMeta fromUrl = MediaMeta.fromUrl(item.url, item.type);
        if (!probeEnabled || !enabled
                || !(item.url.startsWith("http://") || item.url.startsWith("https://"))) {
            mainHandler.post(() -> callback.accept(fromUrl));
            return;
        }
        synchronized (metaCache) {
            if (metaProbed.size() >= MAX_META_PROBES_PER_PAGE || !metaProbed.add(key)) {
                mainHandler.post(() -> callback.accept(fromUrl));
                return;
            }
        }
        final int gen = generation.get();
        try {
            probeExecutor.execute(() -> {
                MediaMeta meta = fetchMeta(item, fromUrl);
                synchronized (metaCache) {
                    if (gen == generation.get()) {
                        metaCache.put(key, meta);
                    }
                }
                if (gen == generation.get() && enabled) {
                    mainHandler.post(() -> callback.accept(meta));
                }
            });
        } catch (RejectedExecutionException ignored) {
            mainHandler.post(() -> callback.accept(fromUrl));
        }
    }

    @NonNull
    private MediaMeta fetchMeta(@NonNull MediaItem item, @NonNull MediaMeta fromUrl) {
        HttpURLConnection c = null;
        try {
            c = openMetaConnection(item);
            boolean manifest = MediaItem.TYPE_HLS.equals(item.type)
                    || MediaItem.TYPE_DASH.equals(item.type);
            if (!manifest) {
                c.setRequestMethod("HEAD");
            }
            int code = c.getResponseCode();
            if (code >= 400) {
                return fromUrl;
            }
            if (manifest) {
                String text = readBounded(c.getInputStream(), META_MANIFEST_BYTES);
                if (text == null || text.isEmpty()) {
                    return fromUrl;
                }
                if (MediaItem.TYPE_HLS.equals(item.type)) {
                    rememberVariants(item, text);
                    return fromUrl.merge(MediaMeta.parseHls(text, item.url));
                }
                return fromUrl.merge(MediaMeta.parseDash(text, item.url));
            }
            long total = totalLength(c, code);
            if (total <= 0) {
                // Some servers refuse HEAD or omit length; a 1-byte range probe
                // reveals the total through Content-Range without downloading.
                c.disconnect();
                c = openMetaConnection(item);
                c.setRequestProperty("Range", "bytes=0-0");
                code = c.getResponseCode();
                if (code < 400) {
                    total = totalLength(c, code);
                }
            }
            return total > 0 ? fromUrl.withSize(total, false) : fromUrl;
        } catch (Exception e) {
            return fromUrl;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    @NonNull
    private HttpURLConnection openMetaConnection(@NonNull MediaItem item) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(item.url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(6000);
        c.setInstanceFollowRedirects(true);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", userAgent);
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Encoding", "identity");
        for (Map.Entry<String, String> e : item.headers.entrySet()) {
            String k = e.getKey();
            if (k != null && !"range".equalsIgnoreCase(k)
                    && !"user-agent".equalsIgnoreCase(k)) {
                c.setRequestProperty(k, e.getValue());
            }
        }
        if (getIgnoreCase(item.headers, "Cookie") == null) {
            try {
                String cookie = cookieProvider != null
                        ? cookieProvider.getCookie(item.url)
                        : CookieManager.getInstance().getCookie(item.url);
                if (cookie != null && !cookie.isEmpty()) {
                    c.setRequestProperty("Cookie", cookie);
                }
            } catch (Exception ignored) {
                // No cookie available.
            }
        }
        return c;
    }

    @Nullable
    private static String readBounded(@Nullable InputStream in, int maxBytes) {
        if (in == null) {
            return null;
        }
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (out.size() < maxBytes
                    && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - out.size()))) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Records which variant playlists belong to this master, for sheet grouping. */
    private void rememberVariants(@NonNull MediaItem master, @NonNull String playlist) {
        String masterKey = canonicalKey(master.url);
        boolean variantNext = false;
        synchronized (metaCache) {
            for (String raw : playlist.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    variantNext = true;
                } else if (variantNext && !line.isEmpty() && !line.startsWith("#")) {
                    variantNext = false;
                    try {
                        String resolved = new URL(new URL(master.url), line).toString();
                        masterOf.put(canonicalKey(resolved), masterKey);
                    } catch (Exception ignored) {
                        // Unresolvable variant line: path grouping still applies.
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------

    @Nullable
    private static String normalizeHex(@Nullable String value) {
        if (value == null || value.length() > 64) {
            return null;
        }
        String v = value.replace("-", "").trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("0x")) {
            v = v.substring(2);
        }
        if (v.length() != 32) {
            return null;
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return null;
            }
        }
        return v;
    }

    @Nullable
    private static String getIgnoreCase(@NonNull Map<String, String> map, @NonNull String name) {
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static void removeIgnoreCase(@NonNull Map<String, String> map, @NonNull String name) {
        Iterator<Map.Entry<String, String>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                it.remove();
            }
        }
    }

    @Nullable
    private static String originOf(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            Uri uri = Uri.parse(url);
            if (uri.getScheme() == null || uri.getAuthority() == null) {
                return null;
            }
            return uri.getScheme() + "://" + uri.getAuthority();
        } catch (Exception e) {
            return null;
        }
    }

    private void notifyChanged() {
        if (listener == null || !notifyPending.compareAndSet(false, true)) {
            return;
        }
        mainHandler.post(() -> {
            notifyPending.set(false);
            listener.onMediaChanged(groupedSize());
        });
    }

    @NonNull
    private static String deriveTitle(@NonNull String url, @NonNull String type) {
        String name = url;
        try {
            String last = Uri.parse(url).getLastPathSegment();
            if (last != null && !last.isEmpty()) {
                name = last;
            }
        } catch (Exception ignored) {
            // Fall back to the full URL.
        }
        if (name.length() > 64) {
            name = name.substring(0, 61) + "...";
        }
        return type + " · " + name;
    }
}