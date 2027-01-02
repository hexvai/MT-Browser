package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-tab unified media repository.
 *
 * <p>Collects media metadata from the existing MediaSniffer, the independent
 * NativeMediaCapture engine and the optional local HTTP proxy, merges
 * duplicates by canonical key while preserving the latest full URL (signed
 * query parameters are never stripped from stored/copyable URLs), and keeps
 * per-source metadata. Memory-only, bounded, thread-safe; cleared on tab
 * close / main-frame navigation and never persisted (incognito included).
 *
 * <p>Existing MediaSniffer behavior and ClearKey data stay owned by the
 * sniffer; this repository only merges detection metadata and source labels.
 */
final class MediaRepository {

    static final int SOURCE_EXISTING = 1;
    static final int SOURCE_NATIVE = 2;
    static final int SOURCE_PROXY = 4;

    static final String LABEL_EXISTING = "Existing";
    static final String LABEL_NATIVE = "Native";
    static final String LABEL_PROXY = "Proxy";
    static final String LABEL_MULTIPLE = "Multiple";

    static final int MAX_ENTRIES = 120;
    static final int MAX_SEGMENT_AGGREGATES = 48;
    static final int MAX_SEEN_SEGMENTS = 1024;
    static final int MAX_SEGMENT_SAMPLES = 8;

    /** Merged playable media entry (immutable snapshot copies). */
    static final class Entry {
        final String canonicalKey;
        String url;
        String type;
        int sourceMask;
        String method;
        Map<String, String> headers = Collections.emptyMap();
        Map<String, String> capturedHeaders = Collections.emptyMap();
        String referer;
        String userAgent;
        long firstSeenMillis;
        long lastSeenMillis;
        int statusCode = -1;
        Map<String, String> responseHeaders = Collections.emptyMap();
        String contentType;
        long contentLength = -1;
        String error;
        boolean segment;

        Entry(@NonNull String canonicalKey) {
            this.canonicalKey = canonicalKey;
        }

        Entry copy() {
            Entry out = new Entry(canonicalKey);
            out.url = url;
            out.type = type;
            out.sourceMask = sourceMask;
            out.method = method;
            out.headers = Collections.unmodifiableMap(
                    new LinkedHashMap<>(headers));
            out.capturedHeaders = Collections.unmodifiableMap(
                    new LinkedHashMap<>(capturedHeaders));
            out.referer = referer;
            out.userAgent = userAgent;
            out.firstSeenMillis = firstSeenMillis;
            out.lastSeenMillis = lastSeenMillis;
            out.statusCode = statusCode;
            out.responseHeaders = Collections.unmodifiableMap(
                    new LinkedHashMap<>(responseHeaders));
            out.contentType = contentType;
            out.contentLength = contentLength;
            out.error = error;
            out.segment = segment;
            return out;
        }
    }

    /** Merged segment count aggregate (never one entry per segment). */
    static final class SegmentInfo {
        final String streamKey;
        final String format;
        int count;
        final List<String> sampleUrls = new ArrayList<>();
        int sourceMask;
        long lastSeenMillis;

        SegmentInfo(@NonNull String streamKey, @NonNull String format) {
            this.streamKey = streamKey;
            this.format = format;
        }

        SegmentInfo copy() {
            SegmentInfo out = new SegmentInfo(streamKey, format);
            out.count = count;
            out.sampleUrls.addAll(sampleUrls);
            out.sourceMask = sourceMask;
            out.lastSeenMillis = lastSeenMillis;
            return out;
        }

        @Nullable
        String sampleUrl() {
            return sampleUrls.isEmpty() ? null : sampleUrls.get(0);
        }
    }

    private final Object lock = new Object();
    private final MediaSniffer sniffer;
    @Nullable
    private volatile NativeMediaCapture nativeCapture;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
    private final LinkedHashMap<String, SegmentInfo> proxySegments =
            new LinkedHashMap<>();
    private final LinkedHashSet<String> proxySeenSegments = new LinkedHashSet<>();
    private final LinkedHashSet<String> existingKeys = new LinkedHashSet<>();
    private final AtomicInteger version = new AtomicInteger();

    MediaRepository(@NonNull MediaSniffer sniffer) {
        this.sniffer = sniffer;
    }

    void attachNative(@Nullable NativeMediaCapture capture) {
        this.nativeCapture = capture;
    }

    int version() {
        return version.get();
    }

    @NonNull
    MediaSniffer sniffer() {
        return sniffer;
    }

    // -------------------------------------------------------------- recording

    /** Pulls current existing MediaSniffer items into the merged view. */
    void syncExisting() {
        List<MediaItem> items = sniffer.getItems();
        long now = System.currentTimeMillis();
        boolean changed = false;
        synchronized (lock) {
            Set<String> current = new LinkedHashSet<>();
            for (MediaItem item : items) {
                if (item == null || item.url == null || item.url.isEmpty()) {
                    continue;
                }
                String key = NativeMediaClassifier.canonicalKey(item.url);
                current.add(key);
                Entry entry = entries.get(key);
                if (entry == null) {
                    entry = new Entry(key);
                    entry.url = item.url;
                    entry.type = item.type;
                    entry.method = "GET";
                    entry.firstSeenMillis = now;
                    entry.lastSeenMillis = now;
                    entry.headers = item.headers;
                    entry.capturedHeaders = item.headers;
                    entries.put(key, entry);
                    changed = true;
                }
                if ((entry.sourceMask & SOURCE_EXISTING) == 0) {
                    entry.sourceMask |= SOURCE_EXISTING;
                    changed = true;
                }
                if (entry.sourceMask == SOURCE_EXISTING) {
                    if (!item.url.equals(entry.url)) {
                        entry.url = item.url;
                        changed = true;
                    }
                    if (item.type != null && !item.type.equals(entry.type)) {
                        entry.type = item.type;
                        changed = true;
                    }
                    if (entry.capturedHeaders.isEmpty()
                            && item.headers != null && !item.headers.isEmpty()) {
                        entry.headers = item.headers;
                        entry.capturedHeaders = item.headers;
                        changed = true;
                    }
                }
            }
            if (!current.equals(existingKeys)) {
                for (Iterator<Map.Entry<String, Entry>> it =
                     entries.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<String, Entry> e = it.next();
                    Entry entry = e.getValue();
                    if ((entry.sourceMask & SOURCE_EXISTING) != 0
                            && !current.contains(entry.canonicalKey)) {
                        entry.sourceMask &= ~SOURCE_EXISTING;
                        changed = true;
                        if (entry.sourceMask == 0) {
                            it.remove();
                        }
                    }
                }
                existingKeys.clear();
                existingKeys.addAll(current);
                changed = true;
            }
            evictEntriesLocked();
        }
        if (changed) {
            version.incrementAndGet();
        }
    }

    /** Records a playable/segment item from NativeMediaCapture. */
    void recordNative(@Nullable NativeMediaItem item) {
        if (item == null) {
            return;
        }
        if (item.segment) {
            // Native store owns segment counting; the merged UI reads the
            // aggregate on refresh without rebuilding an open sheet for
            // every transport segment.
            return;
        }
        if (!NativeMediaClassifier.isPlayable(item.format)) {
            return;
        }
        synchronized (lock) {
            Entry entry = entries.get(item.canonicalKey);
            if (entry == null) {
                entry = new Entry(item.canonicalKey);
                entry.firstSeenMillis = item.timestampMillis;
                entries.put(item.canonicalKey, entry);
            }
            entry.url = item.url;
            entry.type = item.format;
            entry.method = item.method;
            entry.sourceMask |= SOURCE_NATIVE;
            entry.headers = item.headers;
            entry.capturedHeaders = item.capturedHeaders == null
                    ? item.headers : item.capturedHeaders;
            entry.referer = item.referer;
            entry.userAgent = item.userAgent;
            entry.lastSeenMillis = Math.max(entry.lastSeenMillis,
                    item.timestampMillis);
            evictEntriesLocked();
        }
        version.incrementAndGet();
    }

    /**
     * Records metadata observed by the local proxy. Playable media becomes a
     * merged entry; segments only increment bounded per-stream aggregates.
     * Opaque CONNECT tunnels are ignored here unless their target URL itself
     * has a media extension (normal CONNECT targets never do).
     */
    void recordProxy(@Nullable ProxyRequest request,
                     @Nullable ProxyResponse response) {
        if (request == null) {
            return;
        }
        String format = NativeMediaClassifier.classifyUrl(request.url);
        if (format.isEmpty() && response != null && !response.tunneled) {
            format = NativeMediaClassifier.classifyContentType(
                    response.contentType);
        }
        if (format.isEmpty()) {
            return;
        }
        long now = request.timestampMillis > 0
                ? request.timestampMillis : System.currentTimeMillis();
        if (NativeMediaClassifier.isSegment(format)) {
            recordProxySegment(format, request.url, now);
            return;
        }
        if (!NativeMediaClassifier.isPlayable(format)) {
            return;
        }
        String key = NativeMediaClassifier.canonicalKey(request.url);
        synchronized (lock) {
            Entry entry = entries.get(key);
            if (entry == null) {
                entry = new Entry(key);
                entry.firstSeenMillis = now;
                entries.put(key, entry);
            }
            entry.url = request.url; // full original URL incl. signed params
            entry.type = format;
            entry.method = request.method;
            entry.capturedHeaders = request.headers;
            entry.headers = NativeMediaClassifier.sanitizeHeaders(
                    request.headers);
            String referer = NativeMediaClassifier.findHeader(
                    request.headers, "Referer");
            if (referer != null) {
                entry.referer = referer;
            }
            String ua = NativeMediaClassifier.findHeader(
                    request.headers, "User-Agent");
            if (ua != null) {
                entry.userAgent = ua;
            }
            entry.sourceMask |= SOURCE_PROXY;
            entry.lastSeenMillis = Math.max(entry.lastSeenMillis, now);
            if (response != null && !response.tunneled) {
                if (response.statusCode > 0) {
                    entry.statusCode = response.statusCode;
                }
                if (!response.headers.isEmpty()) {
                    entry.responseHeaders = response.headers;
                }
                if (response.contentType != null
                        && !response.contentType.isEmpty()) {
                    entry.contentType = response.contentType;
                }
                if (response.contentLength >= 0) {
                    entry.contentLength = response.contentLength;
                }
                if (response.error != null) {
                    entry.error = response.error;
                }
            }
            evictEntriesLocked();
        }
        version.incrementAndGet();
    }

    private boolean recordProxySegment(@NonNull String format,
                                       @NonNull String url, long timeMillis) {
        String key = NativeMediaClassifier.canonicalKey(url);
        String streamKey = NativeMediaClassifier.streamKey(url);
        String mapKey = streamKey + "|" + format;
        synchronized (lock) {
            if (proxySeenSegments.contains(key)) {
                return false;
            }
            while (proxySeenSegments.size() >= MAX_SEEN_SEGMENTS) {
                Iterator<String> it = proxySeenSegments.iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
            proxySeenSegments.add(key);
            SegmentInfo info = proxySegments.get(mapKey);
            if (info == null) {
                while (proxySegments.size() >= MAX_SEGMENT_AGGREGATES) {
                    Iterator<String> it = proxySegments.keySet().iterator();
                    if (!it.hasNext()) {
                        break;
                    }
                    it.next();
                    it.remove();
                }
                info = new SegmentInfo(streamKey, format);
                proxySegments.put(mapKey, info);
            }
            info.count++;
            info.sourceMask |= SOURCE_PROXY;
            info.lastSeenMillis = Math.max(info.lastSeenMillis, timeMillis);
            if (info.sampleUrls.size() < MAX_SEGMENT_SAMPLES
                    && !info.sampleUrls.contains(url)) {
                info.sampleUrls.add(url);
            }
            return true;
        }
    }

    private void evictEntriesLocked() {
        while (entries.size() > MAX_ENTRIES) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
    }

    // ---------------------------------------------------------------- queries

    /** Full merged playable entries snapshot, newest-updated last. */
    @NonNull
    List<Entry> entriesSnapshot() {
        syncExisting();
        List<Entry> out = new ArrayList<>();
        synchronized (lock) {
            for (Entry entry : entries.values()) {
                if (entry.segment || entry.url == null || entry.url.isEmpty()) {
                    continue;
                }
                out.add(entry.copy());
            }
        }
        Collections.reverse(out);
        return out;
    }

    /** Merged segment aggregates across native + proxy. */
    @NonNull
    List<SegmentInfo> segmentAggregatesSnapshot() {
        LinkedHashMap<String, SegmentInfo> merged = new LinkedHashMap<>();
        NativeMediaCapture capture = nativeCapture;
        if (capture != null) {
            for (NativeMediaStore.SegmentAggregate agg
                    : capture.segmentAggregates()) {
                String key = agg.streamKey + "|" + agg.format;
                SegmentInfo info = merged.get(key);
                if (info == null) {
                    info = new SegmentInfo(agg.streamKey, agg.format);
                    merged.put(key, info);
                }
                info.count += agg.count;
                info.sourceMask |= SOURCE_NATIVE;
                info.lastSeenMillis = Math.max(info.lastSeenMillis,
                        agg.lastSeenMillis);
                for (String sample : agg.sampleUrls) {
                    if (info.sampleUrls.size() < MAX_SEGMENT_SAMPLES
                            && !info.sampleUrls.contains(sample)) {
                        info.sampleUrls.add(sample);
                    }
                }
            }
        }
        synchronized (lock) {
            for (Map.Entry<String, SegmentInfo> e : proxySegments.entrySet()) {
                SegmentInfo proxy = e.getValue();
                SegmentInfo info = merged.get(e.getKey());
                if (info == null) {
                    info = new SegmentInfo(proxy.streamKey, proxy.format);
                    merged.put(e.getKey(), info);
                }
                // The same transport segment can be seen by both engines
                // (native WebView intercept and local HTTP proxy). Keep the
                // larger aggregate instead of double-counting it.
                info.count = Math.max(info.count, proxy.count);
                info.sourceMask |= proxy.sourceMask;
                info.lastSeenMillis = Math.max(info.lastSeenMillis,
                        proxy.lastSeenMillis);
                for (String sample : proxy.sampleUrls) {
                    if (info.sampleUrls.size() < MAX_SEGMENT_SAMPLES
                            && !info.sampleUrls.contains(sample)) {
                        info.sampleUrls.add(sample);
                    }
                }
            }
        }
        List<SegmentInfo> out = new ArrayList<>();
        for (SegmentInfo info : merged.values()) {
            out.add(info.copy());
        }
        Collections.sort(out, (a, b) -> {
            int cmp = Integer.compare(b.count, a.count);
            if (cmp != 0) {
                return cmp;
            }
            return a.streamKey.compareTo(b.streamKey);
        });
        return out;
    }

    /** Source mask across all URLs of an existing media group. */
    int sourceMaskForUrls(@NonNull List<MediaItem> versions) {
        int mask = 0;
        for (MediaItem item : versions) {
            if (item == null) {
                continue;
            }
            mask |= sourceMaskForUrl(item.url);
        }
        return mask;
    }

    int sourceMaskForUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return 0;
        }
        String key = NativeMediaClassifier.canonicalKey(url);
        synchronized (lock) {
            Entry entry = entries.get(key);
            int mask = entry == null ? 0 : entry.sourceMask;
            if (existingKeys.contains(key)) {
                mask |= SOURCE_EXISTING;
            }
            return mask;
        }
    }

    @NonNull
    String sourceLabelForUrls(@NonNull List<MediaItem> versions) {
        int mask = sourceMaskForUrls(versions);
        if (mask == 0) {
            mask = SOURCE_EXISTING;
        }
        return labelForMask(mask);
    }

    @NonNull
    static String labelForMask(int mask) {
        int bits = 0;
        if ((mask & SOURCE_EXISTING) != 0) bits++;
        if ((mask & SOURCE_NATIVE) != 0) bits++;
        if ((mask & SOURCE_PROXY) != 0) bits++;
        if (bits > 1) {
            return LABEL_MULTIPLE;
        }
        if ((mask & SOURCE_EXISTING) != 0) {
            return LABEL_EXISTING;
        }
        if ((mask & SOURCE_NATIVE) != 0) {
            return LABEL_NATIVE;
        }
        if ((mask & SOURCE_PROXY) != 0) {
            return LABEL_PROXY;
        }
        return "";
    }

    /** "TS segments: N · M4S segments: M" for the stream dirs of these versions. */
    @NonNull
    String segmentSummaryForVersions(@NonNull List<MediaItem> versions) {
        Set<String> keys = new HashSet<>();
        for (MediaItem item : versions) {
            if (item != null && item.url != null) {
                keys.add(NativeMediaClassifier.streamKey(item.url));
            }
        }
        return segmentSummaryForStreamKeys(keys);
    }

    @NonNull
    String segmentSummaryForStreamKeys(@NonNull Set<String> streamKeys) {
        if (streamKeys.isEmpty()) {
            return "";
        }
        int ts = 0;
        int m4s = 0;
        for (SegmentInfo info : segmentAggregatesSnapshot()) {
            if (!streamKeys.contains(info.streamKey)) {
                continue;
            }
            if (NativeMediaClassifier.FORMAT_TS_SEGMENT.equals(info.format)) {
                ts += info.count;
            } else if (NativeMediaClassifier.FORMAT_M4S_SEGMENT.equals(
                    info.format)) {
                m4s += info.count;
            }
        }
        StringBuilder out = new StringBuilder();
        if (ts > 0) {
            out.append("TS segments: ").append(ts);
        }
        if (m4s > 0) {
            if (out.length() > 0) {
                out.append(" \u00B7 ");
            }
            out.append("M4S segments: ").append(m4s);
        }
        return out.toString();
    }

    @NonNull
    String segmentSummaryAll() {
        int ts = 0;
        int m4s = 0;
        for (SegmentInfo info : segmentAggregatesSnapshot()) {
            if (NativeMediaClassifier.FORMAT_TS_SEGMENT.equals(info.format)) {
                ts += info.count;
            } else if (NativeMediaClassifier.FORMAT_M4S_SEGMENT.equals(
                    info.format)) {
                m4s += info.count;
            }
        }
        StringBuilder out = new StringBuilder();
        if (ts > 0) {
            out.append(ts).append(" TS");
        }
        if (m4s > 0) {
            if (out.length() > 0) {
                out.append(" \u00B7 ");
            }
            out.append(m4s).append(" M4S");
        }
        return out.toString();
    }

    /**
     * Playable merged entries that are not already represented by an
     * existing MediaSniffer group (so the media sheet can append bounded
     * Native/Proxy cards without duplicating Existing cards).
     */
    @NonNull
    List<Entry> extraEntries() {
        syncExisting();
        List<MediaItem> existing = sniffer.getItems();
        Set<String> canons = new HashSet<>();
        Set<String> groupKeys = new HashSet<>();
        for (MediaItem item : existing) {
            if (item == null) {
                continue;
            }
            canons.add(NativeMediaClassifier.canonicalKey(item.url));
            groupKeys.add(MediaGrouper.groupKey(item.url, item.type, item.title));
        }
        List<Entry> out = new ArrayList<>();
        synchronized (lock) {
            for (Entry entry : entries.values()) {
                if (entry.segment || entry.url == null || entry.url.isEmpty()) {
                    continue;
                }
                if (canons.contains(entry.canonicalKey)) {
                    continue;
                }
                String group = MediaGrouper.groupKey(entry.url, entry.type, "");
                if (groupKeys.contains(group)) {
                    continue;
                }
                out.add(entry.copy());
            }
        }
        Collections.reverse(out);
        return out;
    }

    /** Existing grouped count plus merged playable entries not in the sniffer. */
    int totalDisplayCount() {
        syncExisting();
        int count = sniffer.groupedSize();
        List<MediaItem> existing = sniffer.getItems();
        Set<String> canons = new HashSet<>();
        Set<String> groupKeys = new HashSet<>();
        for (MediaItem item : existing) {
            if (item == null) {
                continue;
            }
            canons.add(NativeMediaClassifier.canonicalKey(item.url));
            groupKeys.add(MediaGrouper.groupKey(item.url, item.type, item.title));
        }
        synchronized (lock) {
            for (Entry entry : entries.values()) {
                if (entry.url == null || entry.url.isEmpty()) {
                    continue;
                }
                String key = entry.canonicalKey;
                String group = MediaGrouper.groupKey(entry.url, entry.type, "");
                if (!canons.contains(key) && !groupKeys.contains(group)) {
                    count++;
                }
            }
        }
        return count;
    }

    /** True when the repository contributes cards not already in the sniffer. */
    boolean hasDisplayExtras() {
        if (!segmentAggregatesSnapshot().isEmpty()) {
            return true;
        }
        List<MediaItem> existing = sniffer.getItems();
        Set<String> canons = new HashSet<>();
        Set<String> groupKeys = new HashSet<>();
        for (MediaItem item : existing) {
            if (item == null) {
                continue;
            }
            canons.add(NativeMediaClassifier.canonicalKey(item.url));
            groupKeys.add(MediaGrouper.groupKey(item.url, item.type, item.title));
        }
        synchronized (lock) {
            for (Entry entry : entries.values()) {
                if (entry.url == null || entry.url.isEmpty()) {
                    continue;
                }
                if (!canons.contains(entry.canonicalKey)
                        && !groupKeys.contains(MediaGrouper.groupKey(
                        entry.url, entry.type, ""))) {
                    return true;
                }
            }
        }
        return false;
    }

    @NonNull
    String summaryText() {
        syncExisting();
        int playable = 0;
        int nativeCount = 0;
        int proxyCount = 0;
        synchronized (lock) {
            for (Entry entry : entries.values()) {
                if (entry.url == null || entry.url.isEmpty()) {
                    continue;
                }
                playable++;
                if ((entry.sourceMask & SOURCE_NATIVE) != 0) nativeCount++;
                if ((entry.sourceMask & SOURCE_PROXY) != 0) proxyCount++;
            }
        }
        String segments = segmentSummaryAll();
        return "Media repository: " + playable + " merged items · Native "
                + nativeCount + " · Proxy " + proxyCount
                + (segments.isEmpty() ? "" : " · " + segments);
    }

    // ----------------------------------------------------------------- resets

    /** New top-level navigation: drop all page capture for this tab. */
    void onMainFrame() {
        NativeMediaCapture capture = nativeCapture;
        if (capture != null) {
            capture.clear();
        }
        synchronized (lock) {
            entries.clear();
            proxySegments.clear();
            proxySeenSegments.clear();
            existingKeys.clear();
        }
        version.incrementAndGet();
    }

    /** Clear all captured media/segment metadata for this tab. */
    void clear() {
        onMainFrame();
    }

    void release() {
        onMainFrame();
        nativeCapture = null;
    }

    /** Builds a replayable MediaItem for a merged playable entry. */
    @Nullable
    static MediaItem toMediaItem(@NonNull Entry entry) {
        String url = entry.url;
        if (url == null || url.isEmpty()
                || !NativeMediaClassifier.isPlayable(entry.type)) {
            return null;
        }
        return new MediaItem(url, entry.type,
                titleForUrl(url), entry.headers);
    }

    @NonNull
    static String titleForUrl(@NonNull String url) {
        String clean = url;
        int hash = clean.indexOf('#');
        if (hash >= 0) clean = clean.substring(0, hash);
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int scheme = clean.indexOf("://");
        if (scheme >= 0) clean = clean.substring(scheme + 3);
        int slash = clean.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < clean.length()) {
            String last = clean.substring(slash + 1);
            if (!last.isEmpty()) {
                return last;
            }
        }
        int firstSlash = clean.indexOf('/');
        return firstSlash > 0 ? clean.substring(0, firstSlash) : clean;
    }

    @NonNull
    static String shortTypeLabel(@NonNull String type) {
        if (NativeMediaClassifier.FORMAT_TS_SEGMENT.equals(type)) {
            return "TS";
        }
        if (NativeMediaClassifier.FORMAT_M4S_SEGMENT.equals(type)) {
            return "M4S";
        }
        return type == null || type.isEmpty() ? "Media" : type;
    }

    /** Available request/response metadata line for a repository card. */
    @NonNull
    static String metadataLine(@NonNull Entry entry) {
        StringBuilder sb = new StringBuilder();
        if (entry.method != null && !entry.method.isEmpty()) {
            sb.append(entry.method);
        }
        if (entry.type != null && !entry.type.isEmpty()) {
            if (sb.length() > 0) sb.append(" \u00B7 ");
            sb.append(entry.type);
        }
        if (entry.referer != null && !entry.referer.isEmpty()) {
            String host = NativeMediaClassifier.streamKey(entry.referer);
            int slash = host.indexOf('/');
            if (slash > 0) host = host.substring(0, slash);
            if (!host.isEmpty()) {
                sb.append(" \u00B7 Ref: ").append(host);
            }
        }
        if (entry.statusCode > 0) {
            sb.append(" \u00B7 HTTP ").append(entry.statusCode);
        }
        if (entry.contentType != null && !entry.contentType.isEmpty()) {
            sb.append(" \u00B7 ").append(entry.contentType);
        }
        if (entry.contentLength >= 0) {
            sb.append(" \u00B7 ").append(MediaMeta.formatSize(entry.contentLength));
        }
        if (entry.capturedHeaders != null && !entry.capturedHeaders.isEmpty()) {
            sb.append(" \u00B7 ").append(entry.capturedHeaders.size())
                    .append(" headers");
        }
        if (entry.error != null && !entry.error.isEmpty()) {
            sb.append(" \u00B7 ").append(entry.error);
        }
        return sb.toString();
    }

    @NonNull
    static String headersText(@Nullable Map<String, String> headers) {
        return ProxyRequest.formatHeaders(headers);
    }

    @NonNull
    static String sourceLabelForEntry(@NonNull Entry entry) {
        return labelForMask(entry.sourceMask);
    }

    @NonNull
    static String normalizeLabel(@Nullable String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
