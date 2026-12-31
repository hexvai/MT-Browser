package com.mt.browser;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.InputStream;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
            ".mp4", ".m4v", ".m4a", ".mkv", ".webm", ".mov", ".flv"
    };

    /** fMP4 init/segment file names that end in .mp4 but are not standalone videos. */
    private static final Pattern SEGMENT_NAME = Pattern.compile(
            "^(init|seg|segment|chunk|frag|fragment)([-_.].*)?\\.(mp4|m4v|m4a)$");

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
    /** Canonical key -> HLS content fingerprint. Guarded by {@link #metaCache}. */
    private final Map<String, String> fingerprints = new HashMap<>();
    /** Master canonical key -> parsed quality variants. Guarded by {@link #metaCache}. */
    private final Map<String, List<HlsPlaylist.Variant>> masterVariants = new HashMap<>();
    /** Master canonical key -> audio/I-frame renditions. Guarded by {@link #metaCache}. */
    private final Map<String, List<HlsPlaylist.Rendition>> masterRenditions = new HashMap<>();
    /** Canonical key -> definitive HTTP status (403/404/410). Guarded by {@link #metaCache}. */
    private final Map<String, Integer> expired = new HashMap<>();
    /**
     * MPD canonical key -> parsed segment matchers (BaseURL/SegmentTemplate).
     * Guarded by {@link #metaCache}. Segment files matching any parsed MPD
     * are removed from the item list and never re-added this page; a fresh
     * page (reset) clears the matchers with everything else.
     */
    private final Map<String, DashManifest.Parsed> dashByCanon = new HashMap<>();
    /**
     * Bumped when a DASH item first appears or segment pruning removes
     * items, so an open media sheet knows to refresh (like late ClearKeys)
     * without reopening on every ordinary capture.
     */
    private final AtomicInteger dashDisplayVersion = new AtomicInteger(0);
    /** Canonical key -> last manifest/file request time. Guarded by itself. */
    private final Map<String, Long> lastActivityAt = new HashMap<>();
    /** Canonical key of the video the page reported as playing, "" when none. */
    private volatile String playingCanon = "";
    private volatile long playingAt = 0;

    /**
     * Shared probe pools for every tab's sniffer, split in two so metadata
     * work can never block content detection and vice versa:
     * <ul>
     *   <li>Content probes (extension-less URL detection): core 3 / max 4.
     *       With core 1 and a 64-deep queue the second thread never started
     *       until the queue filled, so one slow server blocked every probe.</li>
     *   <li>Metadata probes (manifest parse, size HEAD): core 2 / max 3.</li>
     * </ul>
     * Shared (not per-tab) so 20 tabs do not mean 20 pools; each pool has its
     * own {@link ProbeGate} capping concurrency per host, and core threads
     * time out after 15s idle so an idle browser holds no probe threads.
     */
    private static final ThreadPoolExecutor CONTENT_EXECUTOR =
            createProbeExecutor("mt-sniff-content-", 3, 4);
    private static final ProbeGate CONTENT_GATE = new ProbeGate(CONTENT_EXECUTOR);
    private static final ThreadPoolExecutor META_EXECUTOR =
            createProbeExecutor("mt-meta-probe-", 2, 3);
    private static final ProbeGate META_GATE = new ProbeGate(META_EXECUTOR);

    private static ThreadPoolExecutor createProbeExecutor(String namePrefix,
                                                          int core, int max) {
        AtomicInteger seq = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, namePrefix + seq.incrementAndGet());
            t.setDaemon(true);
            // Probes must never compete with UI/render threads on low-end phones.
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(core, max, 15L,
                TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), factory,
                new ThreadPoolExecutor.DiscardPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /** Host key for the per-host probe cap; empty when unparseable. */
    private static String probeHost(@NonNull String url) {
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    public MediaSniffer(@Nullable Listener listener) {
        this(listener, null);
    }

    public MediaSniffer(@Nullable Listener listener,
                        @Nullable CookieProvider cookieProvider) {
        this.listener = listener;
        this.cookieProvider = cookieProvider;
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
        // Probe pool is process-shared: pending work self-discards through the
        // generation/enabled checks instead of shutting the pool down.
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
            fingerprints.clear();
            masterVariants.clear();
            masterRenditions.clear();
            expired.clear();
            dashByCanon.clear();
        }
        synchronized (lastActivityAt) {
            lastActivityAt.clear();
        }
        playingCanon = "";
        playingAt = 0;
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
        return groupedItems().size();
    }

    /**
     * Items grouped into videos by union-find over every relation key an item
     * carries: path grouping key, master/variant relationship, HLS content
     * fingerprint (duration + segment names, sees through path tokens and
     * CDN hosts) and MP4 size+filename key. Any one match joins a group; no
     * single key can split what another joined. Newest items first, as
     * {@link #getItems()}.
     */
    @NonNull
    public List<List<MediaItem>> groupedItems() {
        List<MediaItem> list = getItems();
        List<Set<String>> keysPerItem = new ArrayList<>(list.size());
        synchronized (metaCache) {
            for (MediaItem item : list) {
                String canon = canonicalKey(item.url);
                Set<String> keys = new HashSet<>();
                keys.add(MediaGrouper.groupKey(item.url, item.type, item.title));
                // Every item carries its own master key; a variant additionally
                // carries its master's, which is what joins them.
                keys.add("master:" + canon);
                String master = masterOf.get(canon);
                if (master != null) {
                    keys.add("master:" + master);
                }
                String fingerprint = fingerprints.get(canon);
                if (fingerprint != null) {
                    keys.add(fingerprint);
                }
                if (MediaItem.TYPE_MP4.equals(item.type)) {
                    MediaMeta meta = metaCache.get(canon);
                    if (meta != null) {
                        String mp4Key = MediaDedupe.mp4MergeKey(
                                item.url, meta.sizeBytes, meta.durationSec);
                        if (mp4Key != null) {
                            keys.add(mp4Key);
                        }
                    }
                }
                keysPerItem.add(keys);
            }
        }
        List<List<MediaItem>> groups = new ArrayList<>();
        for (List<Integer> indices : MediaDedupe.unionGroups(keysPerItem)) {
            List<MediaItem> group = new ArrayList<>(indices.size());
            for (int index : indices) {
                group.add(list.get(index));
            }
            groups.add(group);
        }
        return groups;
    }

    /**
     * Version of the DASH display state: changes when an .mpd first appears
     * or when background MPD parsing prunes segment items. The media sheet
     * polls this (with the ClearKey signature) and refreshes on change.
     */
    public int dashDisplayVersion() {
        return dashDisplayVersion.get();
    }

    /** True when a parsed MPD on this page owns this URL as a segment/init file. */
    private boolean isDashSegment(@NonNull String url) {
        List<DashManifest.Parsed> matchers;
        synchronized (metaCache) {
            if (dashByCanon.isEmpty()) {
                return false;
            }
            matchers = new ArrayList<>(dashByCanon.values());
        }
        for (DashManifest.Parsed matcher : matchers) {
            if (matcher.matches(url)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Retroactively removes already-captured segment/init items (e.g. an
     * .m4a captured before its MPD was parsed). Only progressive items are
     * eligible; HLS/DASH entries and unrelated MP4s always stay. Removed
     * segments do not resurrect if the MPD later expires — a fresh page
     * generation resets everything as before.
     */
    private void pruneDashSegments(@NonNull DashManifest.Parsed matcher) {
        int removed = 0;
        synchronized (items) {
            Iterator<Map.Entry<String, MediaItem>> it = items.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, MediaItem> entry = it.next();
                MediaItem item = entry.getValue();
                if (MediaItem.TYPE_MP4.equals(item.type) && matcher.matches(item.url)) {
                    it.remove();
                    latestUrl.remove(entry.getKey());
                    removed++;
                }
            }
        }
        if (removed > 0) {
            dashDisplayVersion.incrementAndGet();
            notifyChanged();
        }
    }

    /** True when a probe got a definitive 403/404/410 for this item. */
    public boolean isExpired(@NonNull MediaItem item) {
        synchronized (metaCache) {
            return expired.containsKey(canonicalKey(item.url));
        }
    }

    /** True when this item is a parsed HLS master (or looks like one). */
    public boolean isMaster(@NonNull MediaItem item) {
        synchronized (metaCache) {
            List<HlsPlaylist.Variant> variants =
                    masterVariants.get(canonicalKey(item.url));
            if (variants != null && variants.size() > 1) {
                return true;
            }
        }
        return cachedMeta(item).variantCount > 1;
    }

    /** Audio/I-frame renditions of the master this item belongs to. */
    @NonNull
    public List<HlsPlaylist.Rendition> renditionsFor(@NonNull MediaItem item) {
        synchronized (metaCache) {
            String canon = canonicalKey(item.url);
            List<HlsPlaylist.Rendition> own = masterRenditions.get(canon);
            if (own != null) {
                return new ArrayList<>(own);
            }
            String master = masterOf.get(canon);
            List<HlsPlaylist.Rendition> fromMaster =
                    master == null ? null : masterRenditions.get(master);
            return fromMaster == null ? Collections.<HlsPlaylist.Rendition>emptyList()
                    : new ArrayList<>(fromMaster);
        }
    }

    /**
     * Quality variants parsed from this item's master playlist, as playable
     * items carrying the master's headers. Empty until the master is parsed
     * (which now happens eagerly on detection) or for non-masters. The sheet
     * merges these into the version chooser; Play still defaults to the
     * master itself so the player can adapt.
     */
    @NonNull
    public List<MediaItem> masterVariantItems(@NonNull MediaItem item) {
        List<HlsPlaylist.Variant> variants;
        synchronized (metaCache) {
            variants = masterVariants.get(canonicalKey(item.url));
            if (variants == null) {
                String master = masterOf.get(canonicalKey(item.url));
                variants = master == null ? null : masterVariants.get(master);
            }
            if (variants == null || variants.isEmpty()) {
                return Collections.emptyList();
            }
            variants = new ArrayList<>(variants);
        }
        List<MediaItem> out = new ArrayList<>(variants.size());
        for (HlsPlaylist.Variant variant : variants) {
            out.add(new MediaItem(variant.url, MediaItem.TYPE_HLS,
                    deriveTitle(variant.url, MediaItem.TYPE_HLS), item.headers));
        }
        return out;
    }

    /**
     * True for the video most likely playing in the page. Signal, strongest
     * first: an explicit {@code play} report from the page script
     * ({@link #onPlayingReport}); when the page never reported one (MSE/blob
     * players), a manifest/file request within the last 20 seconds.
     */
    public boolean isPlaying(@NonNull MediaItem item) {
        String canon = canonicalKey(item.url);
        String playing = playingCanon;
        if (!playing.isEmpty()) {
            return canon.equals(playing)
                    && System.currentTimeMillis() - playingAt < 10 * 60 * 1000L;
        }
        synchronized (lastActivityAt) {
            Long at = lastActivityAt.get(canon);
            return at != null && System.currentTimeMillis() - at < 20 * 1000L;
        }
    }

    /** Page script saw a video start playing with this currentSrc. */
    public void onPlayingReport(@Nullable String url) {
        if (StealthMode.isEnabled() || !enabled || url == null || url.isEmpty() || url.length() > MAX_URL_LENGTH
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return;
        }
        playingCanon = canonicalKey(url);
        playingAt = System.currentTimeMillis();
        markActivity(playingCanon);
        notifyChanged();
    }

    private void markActivity(@NonNull String canon) {
        synchronized (lastActivityAt) {
            if (lastActivityAt.size() > MAX_ITEMS * 2) {
                lastActivityAt.clear();
            }
            lastActivityAt.put(canon, System.currentTimeMillis());
        }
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
            fingerprints.clear();
            masterVariants.clear();
            masterRenditions.clear();
            expired.clear();
            dashByCanon.clear();
        }
        synchronized (lastActivityAt) {
            lastActivityAt.clear();
        }
        playingCanon = "";
        playingAt = 0;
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
        // Stealth Mode: no media URL monitoring at all, even if a caller
        // or an already-loaded page still reaches this entry point.
        if (StealthMode.isEnabled() || uri == null || !enabled
                || uri.toString().length() > MAX_URL_LENGTH) {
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
            // A manifest/file actually being requested is the fallback
            // "playing" signal for MSE players with a blob: currentSrc.
            markActivity(canonicalKey(uri.toString()));
            add(uri.toString(), type, headers, gen);
            return;
        }
        String path = uri.getPath();
        if (path != null) {
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".ts") || lower.endsWith(".m4s")) {
                // Segments flowing: keep the playing item's activity fresh.
                String playing = playingCanon;
                if (!playing.isEmpty()) {
                    markActivity(playing);
                    playingAt = System.currentTimeMillis();
                }
            }
        }
        if (allowProbe && probeEnabled
                && (method == null || "GET".equalsIgnoreCase(method))
                && isProbeCandidate(uri)) {
            scheduleProbe(uri.toString(), headers);
        }
    }

    public void onScriptReport(@Nullable String url, @Nullable String kind,
                               @Nullable String frame) {
        if (StealthMode.isEnabled() || !enabled) {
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
     * surfaces it as a DASH item immediately (background parse follows on the
     * metadata pool and prunes its segment files), and attaches any keys
     * captured before the MPD.
     */
    public void onMpdReport(@Nullable String mpdUrl) {
        if (StealthMode.isEnabled() || !enabled || mpdUrl == null || mpdUrl.isEmpty()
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
        if (StealthMode.isEnabled() || !enabled || kidHex == null || kidHex.length() > 64) {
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
        if (StealthMode.isEnabled() || !enabled || keyHex == null || keyHex.length() > 64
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
            MediaItem attached =
                    new MediaItem(mpdUrl, type, title, headers, kids, effectiveKey);
            items.put(canon, attached);
            latestUrl.put(canon, mpdUrl);
            scheduleEagerMeta(attached);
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
        // A segment/init file of an already-parsed MPD is not a standalone
        // video. (Segments captured before the parse are pruned when the
        // parse lands; see pruneDashSegments.)
        if (MediaItem.TYPE_MP4.equals(type) && isDashSegment(url)) {
            return;
        }
        String canon = canonicalKey(url);
        MediaItem added = null;
        boolean freshUrl = false;
        boolean newDash = false;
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
                freshUrl = !sameUrl;
                added = new MediaItem(url, type, title, merged,
                        existing.kids, existing.clearKey);
                items.put(canon, added);
                latestUrl.put(canon, url); // newest URL carries the freshest token
            } else {
                evictItemsLocked();
                freshUrl = true;
                // The .mpd shows immediately; parsing happens in the
                // background (scheduleEagerMeta) and refreshes the sheet.
                newDash = MediaItem.TYPE_DASH.equals(type);
                added = new MediaItem(url, type, deriveTitle(url, type), merged,
                        Collections.<String>emptyList(), null);
                items.put(canon, added);
                latestUrl.put(canon, url);
                if (DEBUG_CAPTURE) Log.d(TAG, "add: " + type + " " + url
                        + " total=" + items.size());
            }
        }
        // A fresh URL for a known video (new token) replaces the old one in
        // place and clears any Expired mark. Mere rediscovery of the same
        // URL proves nothing and must not clear it.
        if (freshUrl) {
            synchronized (metaCache) {
                boolean wasExpired = expired.remove(canon) != null;
                if (wasExpired && (MediaItem.TYPE_DASH.equals(type)
                        || MediaItem.TYPE_HLS.equals(type))) {
                    // Fresh-token manifest replacing an expired one: reparse
                    // it (new CDN/BaseURL) instead of serving stale metadata
                    // and stale segment matchers.
                    metaCache.remove(canon);
                    metaProbed.remove(canon);
                }
            }
        }
        if (newDash) {
            dashDisplayVersion.incrementAndGet();
        }
        if (added != null) {
            scheduleEagerMeta(added);
        }
        notifyChanged();
    }

    /**
     * Parses a master playlist / fetches size metadata as soon as an item is
     * detected, on the metadata pool, so variants, audio renditions,
     * fingerprint, duration and size are already known when the sheet opens
     * instead of only after it asks. Bounded by the same per-page meta cap
     * and the probeEnabled opt-out as every other probe; detection itself
     * never waits for this.
     */
    private void scheduleEagerMeta(@NonNull MediaItem item) {
        if (StealthMode.isEnabled() || !probeEnabled || !enabled
                || !(item.url.startsWith("http://") || item.url.startsWith("https://"))) {
            return;
        }
        String key = canonicalKey(item.url);
        synchronized (metaCache) {
            if (metaCache.containsKey(key) || metaProbed.size() >= MAX_META_PROBES_PER_PAGE
                    || !metaProbed.add(key)) {
                return;
            }
        }
        final int gen = generation.get();
        boolean accepted = META_GATE.submit(probeHost(item.url), () -> {
            MediaMeta meta = fetchMeta(item, MediaMeta.fromUrl(item.url, item.type), gen);
            synchronized (metaCache) {
                if (gen == generation.get()) {
                    metaCache.put(key, meta);
                }
            }
            if (gen == generation.get() && enabled) {
                notifyChanged();
            }
        });
        if (!accepted) {
            synchronized (metaCache) {
                metaProbed.remove(key);
            }
        }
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
        CONTENT_GATE.submit(probeHost(url), () -> runProbe(url, probeHeaders, gen));
    }

    private void runProbe(@NonNull String url, @NonNull Map<String, String> headers, int gen) {
        if (gen != generation.get() || !enabled || !probeEnabled) {
            return;
        }
        try (okhttp3.Response response = HttpClients.shared()
                .newCall(probeRequest(url, headers, "bytes=0-" + (PROBE_BYTES - 1), false))
                .execute()) {
            int code = response.code();
            if (code >= 400) {
                return;
            }
            String contentType = response.header("Content-Type");
            long total = totalLength(response, code);
            byte[] buf = new byte[PROBE_BYTES];
            int n = 0;
            okhttp3.ResponseBody body = response.body();
            if (body != null) {
                InputStream in = body.byteStream();
                int r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) {
                    n += r;
                }
            }
            // Closing the response returns the connection to the shared pool
            // (fully when the server honoured the Range, as most do).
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
        }
    }

    /**
     * Builds a probe/meta request on the shared OkHttp client. The tag carries
     * the original host so captured Cookie/Authorization headers are stripped
     * if a redirect leaves that host (see {@link HttpClients}).
     */
    @NonNull
    private okhttp3.Request probeRequest(@NonNull String url,
                                         @NonNull Map<String, String> headers,
                                         @Nullable String range, boolean head) {
        okhttp3.Request.Builder builder = new okhttp3.Request.Builder()
                .url(url)
                .tag(probeHost(url))
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                // Magic-byte/manifest detection needs raw bytes, never gzip.
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-cache");
        if (head) {
            builder.head();
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String k = e.getKey();
            if (k != null && !"range".equalsIgnoreCase(k)
                    && !"user-agent".equalsIgnoreCase(k)) {
                builder.header(k, e.getValue());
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
                    builder.header("Cookie", cookie);
                }
            } catch (Exception ignored) {
                // No cookie available.
            }
        }
        if (range != null) {
            builder.header("Range", range);
        }
        return builder.build();
    }

    private static long totalLength(@NonNull okhttp3.Response response, int code) {
        return totalLength(response.header("Content-Range"),
                response.header("Content-Length"), code);
    }

    /** Pure header parsing, unit-tested. */
    static long totalLength(@Nullable String contentRange,
                            @Nullable String contentLength, int code) {
        if (contentRange != null) {
            int slash = contentRange.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < contentRange.length()) {
                String total = contentRange.substring(slash + 1).trim();
                if (!"*".equals(total)) {
                    try {
                        return Long.parseLong(total);
                    } catch (NumberFormatException ignored) {
                        return -1;
                    }
                }
            }
            return -1;
        }
        if (code == 200 && contentLength != null) {
            try {
                return Long.parseLong(contentLength.trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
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

    private static final int MAX_META_PROBES_PER_PAGE = 40;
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
        synchronized (metaCache) {
            // An Expired item is rechecked when the sheet asks again: a
            // transient 403 must not stick for the whole page, and a link
            // that works again clears its badge.
            if (expired.containsKey(key)) {
                metaCache.remove(key);
                metaProbed.remove(key);
            }
        }
        MediaMeta cached;
        synchronized (metaCache) {
            cached = metaCache.get(key);
            if (cached != null) {
                mainHandler.post(() -> callback.accept(cached));
                return;
            }
        }
        MediaMeta fromUrl = MediaMeta.fromUrl(item.url, item.type);
        if (StealthMode.isEnabled() || !probeEnabled || !enabled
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
        boolean accepted = META_GATE.submit(probeHost(item.url), () -> {
            MediaMeta meta = fetchMeta(item, fromUrl, gen);
            synchronized (metaCache) {
                if (gen == generation.get()) {
                    metaCache.put(key, meta);
                }
            }
            if (gen == generation.get() && enabled) {
                mainHandler.post(() -> callback.accept(meta));
            }
        });
        if (!accepted) {
            // Gate queue full: answer with URL-derived metadata, never hang.
            synchronized (metaCache) {
                metaProbed.remove(key);
            }
            mainHandler.post(() -> callback.accept(fromUrl));
        }
    }

    /**
     * One bounded metadata fetch. Manifests are parsed structurally: a master
     * yields its variants + audio/I-frame renditions immediately, plus a
     * fingerprint/duration from its cheapest variant playlist; a media
     * playlist yields its own fingerprint. Definitive 403/404/410 marks the
     * item Expired (timeouts/5xx/network errors never do); any success
     * clears the mark.
     */
    @NonNull
    private MediaMeta fetchMeta(@NonNull MediaItem item, @NonNull MediaMeta fromUrl,
                                int gen) {
        boolean manifest = MediaItem.TYPE_HLS.equals(item.type)
                || MediaItem.TYPE_DASH.equals(item.type);
        String canon = canonicalKey(item.url);
        if (manifest) {
            FetchResult result = fetchManifestText(item.url, item.headers);
            if (result.code >= 400) {
                if (MediaDedupe.isExpiredStatus(result.code)) {
                    markExpired(canon, result.code);
                }
                return fromUrl;
            }
            if (result.code > 0) {
                clearExpired(canon);
            }
            if (result.text == null || result.text.isEmpty()) {
                return fromUrl;
            }
            if (MediaItem.TYPE_DASH.equals(item.type)) {
                // Background MPD parse (the item itself was shown on
                // detection): learn its BaseURL/SegmentTemplate segment
                // matchers and retroactively prune segment/init items
                // captured before the MPD, e.g. a lone .m4a. Bounded by
                // fetchManifestText's byte cap; DashManifest re-caps and
                // never expands XML entities. Probe opt-out is honoured
                // by the callers: no probe, no parse, MPD still listed.
                if (gen == generation.get()) {
                    DashManifest.Parsed dash =
                            DashManifest.parse(result.text, item.url);
                    synchronized (metaCache) {
                        dashByCanon.put(canon, dash);
                    }
                    pruneDashSegments(dash);
                }
                return fromUrl.merge(MediaMeta.parseDash(result.text, item.url));
            }
            MediaMeta meta = fromUrl.merge(MediaMeta.parseHls(result.text, item.url));
            HlsPlaylist.Parsed parsed = HlsPlaylist.parse(result.text, item.url);
            if (parsed.isMaster()) {
                storeMaster(item, parsed);
                // Duration/fingerprint live in a variant playlist; the
                // cheapest one is the smallest fetch that proves identity.
                HlsPlaylist.Variant cheapest = parsed.cheapestVariant();
                if (cheapest != null) {
                    FetchResult variant =
                            fetchManifestText(cheapest.url, item.headers);
                    if (variant.text != null && !variant.text.isEmpty()) {
                        HlsPlaylist.Parsed media =
                                HlsPlaylist.parse(variant.text, cheapest.url);
                        storeFingerprint(canon, media);
                        if (media.isLive()) {
                            // Master of a live stream: the variant window
                            // duration/size are not totals -- mark LIVE,
                            // never junk, no duration/size estimate.
                            meta = meta.withLive(true);
                        } else if (media.durationSec > 0) {
                            meta = meta.withDuration(media.durationSec);
                            if (meta.sizeBytes <= 0 && meta.bitrateBps > 0) {
                                meta = meta.withSize(Math.round(
                                        media.durationSec * meta.bitrateBps / 8.0),
                                        true);
                            }
                        }
                    }
                }
            } else {
                storeFingerprint(canon, parsed);
            }
            return meta;
        }
        // Progressive file: HEAD first, 1-byte range as fallback. Some servers
        // refuse HEAD but serve GET, so Expired is only marked when the range
        // GET also returns a definitive status.
        int expiredCode = 0;
        try (okhttp3.Response response = HttpClients.shared()
                .newCall(probeRequest(item.url, item.headers, null, true))
                .execute()) {
            int code = response.code();
            if (code < 400) {
                clearExpired(canon);
                long total = totalLength(response, code);
                if (total > 0) {
                    return fromUrl.withSize(total, false);
                }
            } else if (MediaDedupe.isExpiredStatus(code)) {
                expiredCode = code;
            }
        } catch (Exception ignored) {
            // Fall through to the range probe.
        }
        try (okhttp3.Response response = HttpClients.shared()
                .newCall(probeRequest(item.url, item.headers, "bytes=0-0", false))
                .execute()) {
            int code = response.code();
            if (code < 400) {
                clearExpired(canon);
                long total = totalLength(response, code);
                if (total > 0) {
                    return fromUrl.withSize(total, false);
                }
                return fromUrl;
            }
            if (MediaDedupe.isExpiredStatus(code)) {
                expiredCode = code;
            }
        } catch (Exception ignored) {
            // Network error: never marks Expired.
            return fromUrl;
        }
        if (expiredCode > 0) {
            markExpired(canon, expiredCode);
        }
        return fromUrl;
    }

    private void markExpired(@NonNull String canon, int code) {
        synchronized (metaCache) {
            expired.put(canon, code);
        }
    }

    private void clearExpired(@NonNull String canon) {
        synchronized (metaCache) {
            expired.remove(canon);
        }
    }

    private void storeFingerprint(@NonNull String canon,
                                  @NonNull HlsPlaylist.Parsed media) {
        String fingerprint = MediaDedupe.hlsFingerprint(media.durationSec,
                media.segmentCount, media.firstSegment, media.lastSegment,
                media.hasEndList);
        if (fingerprint != null) {
            synchronized (metaCache) {
                fingerprints.put(canon, fingerprint);
            }
        }
    }

    /** Records a parsed master: variant relationships, variants, renditions. */
    private void storeMaster(@NonNull MediaItem master,
                             @NonNull HlsPlaylist.Parsed parsed) {
        String masterKey = canonicalKey(master.url);
        synchronized (metaCache) {
            masterVariants.put(masterKey, new ArrayList<>(parsed.variants));
            masterRenditions.put(masterKey, new ArrayList<>(parsed.renditions));
            for (HlsPlaylist.Variant variant : parsed.variants) {
                masterOf.put(canonicalKey(variant.url), masterKey);
            }
        }
    }

    private static final class FetchResult {
        final int code; // 0 when the request never got a response
        @Nullable final String text;

        FetchResult(int code, @Nullable String text) {
            this.code = code;
            this.text = text;
        }
    }

    /** Bounded manifest GET on the shared client; body always closed. */
    @NonNull
    private FetchResult fetchManifestText(@NonNull String url,
                                          @NonNull Map<String, String> headers) {
        try (okhttp3.Response response = HttpClients.shared()
                .newCall(probeRequest(url, headers, null, false))
                .execute()) {
            int code = response.code();
            if (code >= 400) {
                return new FetchResult(code, null);
            }
            okhttp3.ResponseBody body = response.body();
            String text = body == null ? null
                    : readBounded(body.byteStream(), META_MANIFEST_BYTES);
            return new FetchResult(code, text);
        } catch (Exception e) {
            return new FetchResult(0, null);
        }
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