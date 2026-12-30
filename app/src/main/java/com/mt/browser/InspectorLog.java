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

    enum Source { FETCH, XHR, INTERCEPT, DECRYPTED, DECODED }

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

        Entry(long seq, long timeMillis, String url, String method, int status,
              Source source, String requestHeaders, String responseHeaders,
              String requestBody, String responseBody, String contentType,
              long responseSize, boolean truncated) {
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
            this.classification = source == Source.DECRYPTED || source == Source.DECODED
                    ? InspectorLogic.classify(this.responseBody, contentType)
                    : InspectorLogic.classify(this.responseBody, contentType);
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
            if (decryptedBody != null) {
                return "Decrypted";
            }
            switch (classification.kind) {
                case JSON: return "JSON";
                case ENCRYPTED: return "Encrypted";
                case BASE64: return "Base64";
                case HEX: return "Hex";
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

    /** Newest first. Guarded by itself. */
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextSeq = 1;
    private long totalChars;
    volatile boolean paused;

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
        if (paused || !isRecordable(url)) {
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

    /**
     * Adds an intercept-only entry (document / API-looking request without
     * a body — WebView does not expose response bodies or status here).
     * Skipped when a JS entry for the same URL already exists recently.
     */
    Entry addIntercept(String url, String method, String requestHeaders,
                       long timeMillis) {
        if (paused || !isRecordable(url)) {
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
        if (paused || text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.length() < 2) {
            return null;
        }
        String capped = trimmed.length() > MAX_BODY_CHARS
                ? trimmed.substring(0, MAX_BODY_CHARS) : trimmed;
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
