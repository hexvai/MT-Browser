package com.mt.browser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Per-tab, memory-only store for the Network inspector. Pure Java.
 *
 * <p>Entries come from three sources: the page JS fetch/XHR hooks (full
 * request/response detail), {@code shouldInterceptRequest} (document/API
 * requests WebView exposes without bodies — status unknown), and the
 * decrypted/decoded plaintext hooks (JSON.parse / CryptoJS / WebCrypto /
 * atob results produced by the site's own JS). Nothing is written to disk
 * or logged, private tabs included. Clears on main-frame navigation.
 *
 * <p>Bounds: {@link #MAX_ENTRIES} entries, {@link #MAX_TOTAL_CHARS} total
 * stored body/header characters, per-body cap {@link #MAX_BODY_CHARS}.
 * Oldest entries evict first. All mutation is synchronized; snapshots are
 * copies safe to render off-lock.
 */
final class InspectorLog {

    static final int MAX_ENTRIES = 200;
    static final int MAX_BODY_CHARS = 512 * 1024;
    static final int MAX_REQUEST_BODY_CHARS = 64 * 1024;
    static final int MAX_HEADER_CHARS = 16 * 1024;
    static final long MAX_TOTAL_CHARS = 8L * 1024 * 1024;
    /** Decrypted plaintext correlates to an encrypted response this recent. */
    static final long CORRELATE_WINDOW_MS = 30_000L;
    /** Intercept placeholder merges with its JS entry within this window. */
    static final long MERGE_WINDOW_MS = 15_000L;
    static final int MAX_CRYPTO_EVENTS = 200;
    static final int MAX_SESSIONS = 10;
    static final long MAX_SESSIONS_CHARS = 12L * 1024 * 1024;

    enum Source { FETCH, XHR, INTERCEPT, DECRYPTED, DECODED, PROXY, NATIVE_MEDIA }

    enum Filter { ALL, API, JSON, ENCRYPTED, DECRYPTED }

    static final class Entry {
        final long seq;
        final long timeMillis;
        final String url;
        final String method;
        /** HTTP status, or -1 when WebView does not expose it. */
        final int status;
        final Source source;
        final String requestHeaders;
        final String responseHeaders;
        final String requestBody;
        final String responseBody;
        final String contentType;
        /** Original response size before truncation, -1 when unknown. */
        final long responseSize;
        final boolean truncated;
        final InspectorLogic.Classification classification;
        /** Plaintext the site's own JS produced, when captured. */
        volatile String decryptedBody;
        /** e.g. "CryptoJS AES.decrypt", "JSON.parse", "WebCrypto subtle.decrypt". */
        volatile String decryptedVia;
        /** JS-measured duration, -1 when unknown (intercept entries). */
        final long durationMs;
        /** Network error text (fetch reject / XHR error/timeout/abort). */
        final String error;
        /** Declared Content-Length, -1 when absent. */
        final long contentLength;
        /** Origin of the frame that reported this (JS entries), or null. */
        volatile String frameOrigin;
        /** URL of the reporting frame, or null for native entries. */
        volatile String frameUrl;
        /** True when reported from the top frame, false for an iframe. */
        volatile boolean topFrame = true;
        /** True for a proxy CONNECT tunnel: TLS contents are opaque. */
        volatile boolean proxyTunnel;

        Entry(long seq, long timeMillis, String url, String method, int status,
              Source source, String requestHeaders, String responseHeaders,
              String requestBody, String responseBody, String contentType,
              long responseSize, boolean truncated) {
            this(seq, timeMillis, url, method, status, source, requestHeaders,
                    responseHeaders, requestBody, responseBody, contentType,
                    responseSize, truncated, -1L, null, -1L);
        }

        Entry(long seq, long timeMillis, String url, String method, int status,
              Source source, String requestHeaders, String responseHeaders,
              String requestBody, String responseBody, String contentType,
              long responseSize, boolean truncated, long durationMs,
              String error, long contentLength) {
            this.seq = seq;
            this.timeMillis = timeMillis;
            this.url = url == null ? "" : url;
            this.method = method == null || method.isEmpty() ? "GET" : method;
            this.status = status;
            this.source = source;
            this.requestHeaders = cap(requestHeaders, MAX_HEADER_CHARS);
            this.responseHeaders = cap(responseHeaders, MAX_HEADER_CHARS);
            this.requestBody = cap(requestBody, MAX_REQUEST_BODY_CHARS);
            this.responseBody = cap(responseBody, MAX_BODY_CHARS);
            this.contentType = contentType;
            this.responseSize = responseSize;
            this.truncated = truncated
                    || (responseBody != null && responseBody.length() > MAX_BODY_CHARS);
            this.classification = InspectorLogic.classify(
                    this.responseBody, contentType);
            this.durationMs = durationMs;
            this.error = error;
            this.contentLength = contentLength;
        }

        /**
         * Capture-source label distinguishing how this entry was observed:
         * JS-observed (fetch/XHR hook), Native (shouldInterceptRequest),
         * Decrypted/Decoded (page JS plaintext), Inferred (heuristic).
         */
        String captureLabel() {
            switch (source) {
                case FETCH:
                    return "JS-observed · fetch";
                case XHR:
                    return "JS-observed · XHR";
                case INTERCEPT:
                    return "Native · WebView intercept";
                case NATIVE_MEDIA:
                    return "Native · media capture";
                case PROXY:
                    return proxyTunnel
                            ? "Proxy · CONNECT tunnel (TLS opaque)"
                            : "Proxy · local HTTP proxy";
                case DECRYPTED:
                    return "Decrypted · page JS";
                case DECODED:
                    return "Decoded · page JS";
                default:
                    return "Captured";
            }
        }

        /** Frame description, e.g. "top frame" / "iframe · https://x". */
        String frameLabel() {
            if (source == Source.INTERCEPT || source == Source.NATIVE_MEDIA) {
                return "native (no frame)";
            }
            if (source == Source.PROXY) {
                return proxyTunnel ? "CONNECT tunnel" : "local proxy";
            }
            if (topFrame) {
                return "top frame"
                        + (frameOrigin != null ? " · " + frameOrigin : "");
            }
            return "iframe"
                    + (frameOrigin != null ? " · " + frameOrigin : "");
        }

        boolean isApi() {
            return source == Source.FETCH || source == Source.XHR;
        }

        boolean hasDecrypted() {
            return decryptedBody != null && !decryptedBody.isEmpty()
                    || source == Source.DECRYPTED;
        }

        /** Badge label for the list row. */
        String badge() {
            if (source == Source.DECRYPTED) {
                return "Decrypted";
            }
            if (source == Source.DECODED) {
                return "Decoded";
            }
            if (source == Source.PROXY || source == Source.NATIVE_MEDIA) {
                if (contentType != null && (contentType.toLowerCase(Locale.ROOT)
                        .contains("mpegurl")
                        || contentType.toLowerCase(Locale.ROOT).contains("dash+xml")
                        || contentType.toLowerCase(Locale.ROOT).startsWith("video/")
                        || contentType.toLowerCase(Locale.ROOT).startsWith("audio/"))) {
                    return "Media";
                }
                if (source == Source.PROXY) {
                    return proxyTunnel ? "Tunnel" : "Proxy";
                }
                return "Native";
            }
            if (decryptedBody != null) {
                return "Decrypted";
            }
            switch (classification.kind) {
                case JSON: return "JSON";
                case ENCRYPTED: return "Encrypted";
                case BASE64: return "Base64";
                case HEX: return "Hex";
                case HTML: return "HTML";
                case XML: return "XML";
                case EMPTY: return source == Source.INTERCEPT ? "No body" : "Empty";
                default: return "Text";
            }
        }

        long storedChars() {
            long total = url.length();
            if (requestHeaders != null) total += requestHeaders.length();
            if (responseHeaders != null) total += responseHeaders.length();
            if (requestBody != null) total += requestBody.length();
            if (responseBody != null) total += responseBody.length();
            if (decryptedBody != null) total += decryptedBody.length();
            return total;
        }

        private static String cap(String value, int max) {
            if (value == null || value.isEmpty()) {
                return null;
            }
            return value.length() > max ? value.substring(0, max) : value;
        }
    }

    /**
     * One observable crypto/encoding activity from page JS. Never carries
     * key or IV material — only operation, algorithm/config names, sizes
     * and (for decrypt) a short plaintext preview the site produced.
     */
    static final class CryptoEvent {
        final long seq;
        final long timeMillis;
        /** "Decrypted", "Captured" or "Inferred". */
        final String label;
        /** e.g. "CryptoJS AES.decrypt", "WebCrypto subtle.importKey". */
        final String operation;
        final String detail;
        final long inputLength;
        final long outputLength;
        final String preview;
        /** Correlated network entry seq, -1 when none. */
        volatile long entrySeq = -1;
        volatile String frameOrigin;
        volatile boolean topFrame = true;

        CryptoEvent(long seq, long timeMillis, String label, String operation,
                    String detail, long inputLength, long outputLength,
                    String preview) {
            this.seq = seq;
            this.timeMillis = timeMillis;
            this.label = label;
            this.operation = operation;
            this.detail = detail;
            this.inputLength = inputLength;
            this.outputLength = outputLength;
            this.preview = preview == null ? null
                    : preview.length() > 2000 ? preview.substring(0, 2000) : preview;
        }

        long storedChars() {
            return (detail == null ? 0 : detail.length())
                    + (preview == null ? 0 : preview.length()) + 64;
        }
    }

    /** One page-load capture session (current or archived). Memory only. */
    static final class Session {
        final long id;
        final String pageUrl;
        final long startedAt;
        volatile long endedAt;
        final List<Entry> entries;          // newest first snapshot
        final List<CryptoEvent> crypto;     // newest first snapshot
        final boolean current;

        Session(long id, String pageUrl, long startedAt, long endedAt,
                List<Entry> entries, List<CryptoEvent> crypto, boolean current) {
            this.id = id;
            this.pageUrl = pageUrl == null ? "" : pageUrl;
            this.startedAt = startedAt;
            this.endedAt = endedAt;
            this.entries = entries;
            this.crypto = crypto;
            this.current = current;
        }

        long storedChars() {
            long total = 0;
            for (Entry e : entries) total += e.storedChars();
            for (CryptoEvent c : crypto) total += c.storedChars();
            return total;
        }
    }

    /** Newest first. Guarded by itself. */
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextSeq = 1;
    private long totalChars;
    volatile boolean paused;
    /** Network Inspector enable/disable setting; defaults on. */
    volatile boolean recordingEnabled = true;
    private final ArrayDeque<CryptoEvent> cryptoEvents = new ArrayDeque<>();
    private final ArrayDeque<Session> pastSessions = new ArrayDeque<>();
    private long sessionIdSeq = 1;
    private long currentSessionId = 1;
    private String currentPageUrl = "";
    private long currentStartedAt = System.currentTimeMillis();

    // ------------------------------------------------------------- recording

    /**
     * Adds a fetch/XHR entry from the JS hook. Removes the matching
     * intercept placeholder (same URL, recent, no body) so one request
     * shows once, with the JS detail winning.
     */
    Entry addApi(String url, String method, int status, Source source,
                 String requestHeaders, String responseHeaders,
                 String requestBody, String responseBody, String contentType,
                 long responseSize, boolean truncated, long timeMillis) {
        if (paused || !recordingEnabled || !isRecordable(url)) {
            return null;
        }
        synchronized (entries) {
            Entry placeholder = findPlaceholderLocked(url, timeMillis);
            if (placeholder != null) {
                entries.remove(placeholder);
                totalChars -= placeholder.storedChars();
            }
            Entry entry = new Entry(nextSeq++, timeMillis, url, method, status,
                    source, requestHeaders, responseHeaders, requestBody,
                    responseBody, contentType, responseSize, truncated);
            pushLocked(entry);
            return entry;
        }
    }

    Entry addApi(String url, String method, int status, Source source,
                 String requestHeaders, String responseHeaders,
                 String requestBody, String responseBody, String contentType,
                 long responseSize, boolean truncated, long timeMillis,
                 long durationMs, String error, long contentLength) {
        if (paused || !recordingEnabled || !isRecordable(url)) {
            return null;
        }
        synchronized (entries) {
            Entry placeholder = findPlaceholderLocked(url, timeMillis);
            if (placeholder != null) {
                entries.remove(placeholder);
                totalChars -= placeholder.storedChars();
            }
            Entry entry = new Entry(nextSeq++, timeMillis, url, method, status,
                    source, requestHeaders, responseHeaders, requestBody,
                    responseBody, contentType, responseSize, truncated,
                    durationMs, error, contentLength);
            pushLocked(entry);
            return entry;
        }
    }

    /**
     * Origin-aware variant: the JS hook reports its frame origin/URL and
     * whether it is the top frame. Reports whose claimed origin does not
     * match the frame URL host, or that claim top-frame while the frame
     * host differs from the tab page host, are dropped as spoofed.
     * Cross-origin iframe reports are kept and labelled with their origin.
     */
    Entry addApi(String url, String method, int status, Source source,
                 String requestHeaders, String responseHeaders,
                 String requestBody, String responseBody, String contentType,
                 long responseSize, boolean truncated, long timeMillis,
                 long durationMs, String error, long contentLength,
                 String frameOrigin, String frameUrl, boolean topFrame) {
        synchronized (entries) {
            if (!originAccepted(frameOrigin, frameUrl, topFrame)) {
                return null;
            }
        }
        Entry entry = addApi(url, method, status, source, requestHeaders,
                responseHeaders, requestBody, responseBody, contentType,
                responseSize, truncated, timeMillis, durationMs, error,
                contentLength);
        if (entry != null) {
            entry.frameOrigin = capOrigin(frameOrigin);
            entry.frameUrl = frameUrl != null && frameUrl.length() <= 4096
                    ? frameUrl : null;
            entry.topFrame = topFrame;
        }
        return entry;
    }

    /** Validates a JS frame claim against the tab's current page. */
    boolean originAccepted(String frameOrigin, String frameUrl,
                           boolean topFrame) {
        return InspectorTools.originAccepted(frameOrigin, frameUrl, topFrame,
                currentPageUrl);
    }

    private static String capOrigin(String origin) {
        if (origin == null || origin.isEmpty() || origin.length() > 512
                || !(origin.startsWith("http://")
                || origin.startsWith("https://"))) {
            return null;
        }
        return origin;
    }

    /** Records observable crypto activity (never key material). */
    CryptoEvent addCrypto(String label, String operation, String detail,
                          long inputLength, long outputLength, String preview,
                          long timeMillis) {
        if (paused || !recordingEnabled || operation == null) {
            return null;
        }
        synchronized (entries) {
            CryptoEvent event = new CryptoEvent(nextSeq++, timeMillis,
                    label == null ? "Captured" : label, operation,
                    detail == null ? null
                            : detail.length() > 512 ? detail.substring(0, 512) : detail,
                    inputLength, outputLength, preview);
            // Correlate to most recent encrypted/API entry.
            for (Entry entry : entries) {
                if (timeMillis - entry.timeMillis > CORRELATE_WINDOW_MS) {
                    break;
                }
                if (entry.isApi()) {
                    event.entrySeq = entry.seq;
                    break;
                }
            }
            cryptoEvents.addFirst(event);
            while (cryptoEvents.size() > MAX_CRYPTO_EVENTS) {
                cryptoEvents.removeLast();
            }
            return event;
        }
    }

    CryptoEvent addCrypto(String label, String operation, String detail,
                          long inputLength, long outputLength, String preview,
                          long timeMillis, String frameOrigin,
                          String frameUrl, boolean topFrame) {
        synchronized (entries) {
            if (!originAccepted(frameOrigin, frameUrl, topFrame)) {
                return null;
            }
        }
        CryptoEvent event = addCrypto(label, operation, detail, inputLength,
                outputLength, preview, timeMillis);
        if (event != null) {
            event.frameOrigin = capOrigin(frameOrigin);
            event.topFrame = topFrame;
        }
        return event;
    }

    List<CryptoEvent> cryptoSnapshot() {
        synchronized (entries) {
            return new ArrayList<>(cryptoEvents);
        }
    }

    /**
     * Main-frame navigation: archive the current capture as a past
     * session (when it captured anything) and start a fresh one.
     */
    void newSession(String pageUrl, long timeMillis) {
        synchronized (entries) {
            if (!entries.isEmpty() || !cryptoEvents.isEmpty()) {
                pastSessions.addFirst(new Session(currentSessionId,
                        currentPageUrl, currentStartedAt, timeMillis,
                        new ArrayList<>(entries),
                        new ArrayList<>(cryptoEvents), false));
                evictSessionsLocked();
            }
            entries.clear();
            cryptoEvents.clear();
            totalChars = 0;
            currentSessionId = ++sessionIdSeq;
            currentPageUrl = pageUrl == null ? "" : pageUrl;
            currentStartedAt = timeMillis;
        }
    }

    private void evictSessionsLocked() {
        while (pastSessions.size() > MAX_SESSIONS) {
            pastSessions.removeLast();
        }
        long total = 0;
        for (Session session : pastSessions) {
            total += session.storedChars();
        }
        while (total > MAX_SESSIONS_CHARS && pastSessions.size() > 1) {
            total -= pastSessions.removeLast().storedChars();
        }
    }

    /** Current session first, then past sessions newest-first. */
    List<Session> sessions() {
        synchronized (entries) {
            List<Session> out = new ArrayList<>();
            out.add(new Session(currentSessionId, currentPageUrl,
                    currentStartedAt, System.currentTimeMillis(),
                    new ArrayList<>(entries), new ArrayList<>(cryptoEvents),
                    true));
            out.addAll(pastSessions);
            return out;
        }
    }

    void clearSession(long sessionId) {
        synchronized (entries) {
            if (sessionId == currentSessionId) {
                entries.clear();
                cryptoEvents.clear();
                totalChars = 0;
                currentStartedAt = System.currentTimeMillis();
            } else {
                pastSessions.removeIf(s -> s.id == sessionId);
            }
        }
    }

    void clearHistory() {
        synchronized (entries) {
            pastSessions.clear();
        }
    }

    String currentPageUrl() {
        synchronized (entries) {
            return currentPageUrl;
        }
    }

    long currentStartedAt() {
        synchronized (entries) {
            return currentStartedAt;
        }
    }

    /**
     * Adds an intercept-only entry (document / API-looking request without
     * a body — WebView does not expose response bodies or status here).
     * Skipped when a JS entry for the same URL already exists recently.
     */
    Entry addIntercept(String url, String method, String requestHeaders,
                       long timeMillis) {
        if (paused || !recordingEnabled || !isRecordable(url)) {
            return null;
        }
        synchronized (entries) {
            for (Entry entry : entries) {
                if (timeMillis - entry.timeMillis > MERGE_WINDOW_MS) {
                    break;
                }
                if (entry.isApi() && entry.url.equals(url)) {
                    return null;
                }
            }
            Entry entry = new Entry(nextSeq++, timeMillis, url, method, -1,
                    Source.INTERCEPT, requestHeaders, null, null, null,
                    null, -1, false);
            pushLocked(entry);
            return entry;
        }
    }

    /**
     * Metadata observed by the independent Native Media Capture engine or
     * the local HTTP proxy. Only actually-observed fields are stored; status
     * -1 / empty headers mean "not visible", never invented. Sensitive header
     * values are masked at display/export time by InspectorTools.
     */
    Entry addCaptured(String url, String method, int status, Source source,
                      String requestHeaders, String responseHeaders,
                      String contentType, long contentLength,
                      long timeMillis, String error) {
        if (source != Source.NATIVE_MEDIA && source != Source.PROXY) {
            return null;
        }
        if (paused || !recordingEnabled || !isRecordable(url)) {
            return null;
        }
        synchronized (entries) {
            if (source == Source.NATIVE_MEDIA) {
                for (Entry entry : entries) {
                    if (entry.source == Source.NATIVE_MEDIA
                            && entry.url.equals(url)) {
                        return null;
                    }
                }
            }
            Entry entry = new Entry(nextSeq++, timeMillis, url, method, status,
                    source, requestHeaders, responseHeaders, null, null,
                    contentType, contentLength, false, -1L, error, contentLength);
            pushLocked(entry);
            return entry;
        }
    }

    Entry addNativeMediaCapture(NativeMediaItem item) {
        if (item == null) {
            return null;
        }
        String headers = ProxyRequest.formatHeaders(
                item.capturedHeaders != null ? item.capturedHeaders : item.headers);
        return addCaptured(item.url, item.method, -1, Source.NATIVE_MEDIA,
                headers, null, null, -1L, item.timestampMillis, null);
    }

    Entry addProxyCapture(ProxyRequest request, ProxyResponse response) {
        if (request == null) {
            return null;
        }
        String requestHeaders = request.headersText();
        String responseHeaders = response == null ? null : response.headersText();
        int status = response == null ? -1 : response.statusCode;
        String contentType = response == null ? null : response.contentType;
        long contentLength = response == null ? -1L : response.contentLength;
        String error = response == null ? null : response.error;
        Entry entry = addCaptured(request.url, request.method, status,
                Source.PROXY, requestHeaders, responseHeaders, contentType,
                contentLength, request.timestampMillis, error);
        if (entry != null && response != null && response.tunneled) {
            entry.proxyTunnel = true;
        }
        return entry;
    }

    /** Clears current and archived sessions (Settings → Clear captured data). */
    void clearAll() {
        synchronized (entries) {
            entries.clear();
            cryptoEvents.clear();
            pastSessions.clear();
            totalChars = 0;
            currentStartedAt = System.currentTimeMillis();
        }
    }

    /**
     * Records plaintext the site's own JS produced (decrypted or decoded).
     * Attaches to the most recent encrypted/Base64 response without
     * plaintext yet; otherwise becomes a standalone entry. Plaintext that
     * merely repeats a captured plain response (ordinary JSON.parse of an
     * API reply) is dropped as noise.
     *
     * @return the entry carrying the plaintext, or null when dropped/paused
     */
    Entry addPlaintext(String text, String via, boolean decoded,
                       String pageUrl, long timeMillis) {
        if (paused || !recordingEnabled || text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.length() < 2) {
            return null;
        }
        String capped = trimmed.length() > MAX_BODY_CHARS
                ? trimmed.substring(0, MAX_BODY_CHARS) : trimmed;
        // JSON.parse of the encrypted envelope itself is not plaintext.
        if (!decoded && InspectorLogic.classify(capped, null).kind
                == InspectorLogic.Kind.ENCRYPTED) {
            return null;
        }
        synchronized (entries) {
            if (!decoded && repeatsCapturedBodyLocked(capped, timeMillis)) {
                return null;
            }
            Entry target = findCorrelateTargetLocked(timeMillis, decoded);
            if (target != null) {
                totalChars -= target.storedChars();
                target.decryptedBody = capped;
                target.decryptedVia = via;
                totalChars += target.storedChars();
                evictLocked();
                return target;
            }
            Entry entry = new Entry(nextSeq++, timeMillis,
                    isRecordable(pageUrl) ? pageUrl : "", "JS", -1,
                    decoded ? Source.DECODED : Source.DECRYPTED,
                    null, null, null, capped,
                    InspectorLogic.tryParseJson(capped) != null
                            ? "application/json" : "text/plain",
                    capped.length(), trimmed.length() > MAX_BODY_CHARS);
            entry.decryptedVia = via;
            pushLocked(entry);
            return entry;
        }
    }

    Entry addPlaintext(String text, String via, boolean decoded,
                       String pageUrl, long timeMillis, String frameOrigin,
                       boolean topFrame) {
        synchronized (entries) {
            if (!originAccepted(frameOrigin, pageUrl, topFrame)) {
                return null;
            }
        }
        Entry entry = addPlaintext(text, via, decoded, pageUrl, timeMillis);
        if (entry != null && entry.frameOrigin == null) {
            entry.frameOrigin = capOrigin(frameOrigin);
            entry.frameUrl = pageUrl != null && pageUrl.length() <= 4096
                    ? pageUrl : null;
            entry.topFrame = topFrame;
        }
        return entry;
    }

    private boolean repeatsCapturedBodyLocked(String text, long timeMillis) {
        for (Entry entry : entries) {
            if (timeMillis - entry.timeMillis > CORRELATE_WINDOW_MS) {
                break;
            }
            String body = entry.responseBody;
            if (body != null && entry.classification.kind == InspectorLogic.Kind.JSON
                    && body.trim().equals(text)) {
                return true;
            }
            if (text.equals(entry.decryptedBody)) {
                return true;
            }
        }
        return false;
    }

    private Entry findCorrelateTargetLocked(long timeMillis, boolean decoded) {
        for (Entry entry : entries) {
            if (timeMillis - entry.timeMillis > CORRELATE_WINDOW_MS) {
                break;
            }
            if (entry.decryptedBody != null || !entry.isApi()) {
                continue;
            }
            InspectorLogic.Kind kind = entry.classification.kind;
            if (decoded) {
                if (kind == InspectorLogic.Kind.BASE64
                        || kind == InspectorLogic.Kind.HEX) {
                    return entry;
                }
            } else if (kind == InspectorLogic.Kind.ENCRYPTED
                    || kind == InspectorLogic.Kind.BASE64
                    || kind == InspectorLogic.Kind.HEX) {
                return entry;
            }
        }
        return null;
    }

    private Entry findPlaceholderLocked(String url, long timeMillis) {
        for (Entry entry : entries) {
            if (timeMillis - entry.timeMillis > MERGE_WINDOW_MS) {
                break;
            }
            if (entry.source == Source.INTERCEPT && entry.url.equals(url)) {
                return entry;
            }
        }
        return null;
    }

    private void pushLocked(Entry entry) {
        entries.addFirst(entry);
        totalChars += entry.storedChars();
        evictLocked();
    }

    private void evictLocked() {
        while (entries.size() > MAX_ENTRIES || totalChars > MAX_TOTAL_CHARS) {
            Entry evicted = entries.removeLast();
            totalChars -= evicted.storedChars();
            if (entries.isEmpty()) {
                totalChars = 0;
                break;
            }
        }
    }

    void clear() {
        synchronized (entries) {
            entries.clear();
            cryptoEvents.clear();
            totalChars = 0;
        }
    }

    List<Entry> snapshot() {
        synchronized (entries) {
            return new ArrayList<>(entries);
        }
    }

    int size() {
        synchronized (entries) {
            return entries.size();
        }
    }

    private static boolean isRecordable(String url) {
        return url != null && url.length() <= 4096
                && (url.startsWith("http://") || url.startsWith("https://"));
    }

    // ------------------------------------------------------------- filtering

    static List<Entry> filter(List<Entry> snapshot, String query, Filter filter) {
        List<Entry> out = new ArrayList<>();
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        for (Entry entry : snapshot) {
            if (filter != null && !matchesFilter(entry, filter)) {
                continue;
            }
            if (!needle.isEmpty() && !matchesQuery(entry, needle)) {
                continue;
            }
            out.add(entry);
        }
        return out;
    }

    private static boolean matchesFilter(Entry entry, Filter filter) {
        switch (filter) {
            case API:
                return entry.isApi();
            case JSON:
                return entry.classification.kind == InspectorLogic.Kind.JSON
                        || (entry.decryptedBody != null
                        && InspectorLogic.tryParseJson(entry.decryptedBody) != null);
            case ENCRYPTED:
                return entry.classification.kind == InspectorLogic.Kind.ENCRYPTED
                        || entry.classification.kind == InspectorLogic.Kind.BASE64
                        || entry.classification.kind == InspectorLogic.Kind.HEX;
            case DECRYPTED:
                return entry.hasDecrypted()
                        || entry.source == Source.DECODED;
            default:
                return true;
        }
    }

    private static boolean matchesQuery(Entry entry, String needleLower) {
        return entry.url.toLowerCase(Locale.ROOT).contains(needleLower)
                || entry.method.toLowerCase(Locale.ROOT).contains(needleLower)
                || entry.badge().toLowerCase(Locale.ROOT).contains(needleLower);
    }
}
