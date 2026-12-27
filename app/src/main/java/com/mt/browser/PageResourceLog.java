package com.mt.browser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Per-tab, memory-only log of the current page's resources (1DM-style
 * "Page resources" screen). Pure Java, no Android dependencies.
 *
 * <p>Recording happens on {@code shouldInterceptRequest} threads, so
 * {@link #add} is a single synchronized deque insert with a hard cap —
 * no formatting, no type detection, no I/O. Type/status presentation is
 * derived at display time from the cheap fields captured here (URL,
 * method, main-frame flag, Accept / Sec-Fetch-Dest header values).
 *
 * <p>Status derivation: the ad-blocker intercept returning a non-null
 * response (empty body or redirect stand-in), or a popup navigation being
 * short-circuited, means {@link Status#BLOCKED}; a null intercept result
 * (allowed, blocking off, or site allowed) means {@link Status#ALLOWED}.
 * $removeparam cleaning happens before intercept on navigations, so the
 * recorded URL is the cleaned one and its status is Allowed.
 *
 * <p>Nothing here is ever written to disk or logged, for private and
 * normal tabs alike. The list clears on each new main-frame navigation,
 * is kept while a tab is hibernated (the tab is not closed), and is
 * dropped with the tab.
 */
public final class PageResourceLog {

    public static final int MAX_ENTRIES = 500;
    /** Ajax report and intercept entry merge when this close in time. */
    static final long AJAX_MERGE_WINDOW_MS = 10_000L;
    static final int MAX_COSMETIC_SELECTORS = 200;
    static final int MAX_URL_LENGTH = 4096;

    public enum Type {
        DOCUMENT, JS, CSS, IMAGE, FONT, AJAX, MEDIA, COSMETIC, OTHER
    }

    public enum Status {
        ALLOWED, BLOCKED
    }

    /** One recorded resource. Fields are set once, except ajax/blocked merges. */
    public static final class Entry {
        public final long seq;
        public final long timeMillis;
        public final String url;
        public final String method;
        public final boolean mainFrame;
        public final String accept;
        public final String secFetchDest;
        public volatile boolean blocked;
        public volatile boolean ajax;
        /** True once this entry absorbed its counterpart (ajax/intercept). */
        volatile boolean merged;
        /** Cosmetic entries only: total selector count and bounded list. */
        public final int cosmeticCount;
        public final List<String> cosmeticSelectors;

        Entry(long seq, long timeMillis, String url, String method, boolean mainFrame,
              boolean blocked, boolean ajax, String accept, String secFetchDest) {
            this.seq = seq;
            this.timeMillis = timeMillis;
            this.url = url;
            this.method = method == null ? "GET" : method;
            this.mainFrame = mainFrame;
            this.blocked = blocked;
            this.ajax = ajax;
            this.accept = accept;
            this.secFetchDest = secFetchDest;
            this.cosmeticCount = 0;
            this.cosmeticSelectors = Collections.emptyList();
        }

        Entry(long seq, long timeMillis, String pageUrl,
              int cosmeticCount, List<String> cosmeticSelectors) {
            this.seq = seq;
            this.timeMillis = timeMillis;
            this.url = pageUrl;
            this.method = "";
            this.mainFrame = false;
            this.blocked = true; // hidden elements: blocked semantics
            this.ajax = false;
            this.accept = null;
            this.secFetchDest = null;
            this.cosmeticCount = cosmeticCount;
            this.cosmeticSelectors = cosmeticSelectors;
        }

        public boolean isCosmetic() {
            return cosmeticCount > 0;
        }

        public Status status() {
            return blocked ? Status.BLOCKED : Status.ALLOWED;
        }

        public Type type() {
            return detectType(this);
        }
    }

    /** Newest first. Guarded by itself. */
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextSeq = 1;
    private Entry cosmeticEntry;

    // ------------------------------------------------------------- recording

    /**
     * Records one intercepted request. O(1) amortized; safe from any thread.
     * Returns the stored entry (an existing ajax entry when merged).
     */
    public Entry add(String url, String method, boolean mainFrame, boolean blocked,
                     String accept, String secFetchDest, long timeMillis) {
        if (!isRecordable(url)) {
            return null;
        }
        synchronized (entries) {
            // An ajax report for this URL may have arrived first (fetch/XHR
            // hook fires at send time, intercept right after): merge the
            // real status into that entry instead of duplicating the row.
            Entry pending = findMergeCandidateLocked(url, timeMillis, true);
            if (pending != null) {
                pending.blocked = blocked;
                pending.merged = true;
                return pending;
            }
            Entry entry = new Entry(nextSeq++, timeMillis, url, method, mainFrame,
                    blocked, false, cap(accept), cap(secFetchDest));
            pushLocked(entry);
            return entry;
        }
    }

    /**
     * Records a fetch/XHR report from the page bridge. Upgrades the matching
     * intercept entry to Ajax when one exists within the merge window;
     * otherwise adds an Ajax entry whose status a later intercept merge
     * fills in. Bounded by the same ring cap.
     */
    public Entry reportAjax(String url, long timeMillis) {
        if (!isRecordable(url)) {
            return null;
        }
        synchronized (entries) {
            Entry existing = findMergeCandidateLocked(url, timeMillis, false);
            if (existing != null) {
                existing.ajax = true;
                existing.merged = true;
                return existing;
            }
            Entry entry = new Entry(nextSeq++, timeMillis, url, "GET", false,
                    false, true, null, null);
            pushLocked(entry);
            return entry;
        }
    }

    /**
     * Records the cosmetic (element-hiding) rules injected on this page as
     * one collapsed entry. Re-injection replaces the entry in place (same
     * position) instead of stacking duplicates. An empty selector list
     * removes the entry.
     */
    public void setCosmetic(String pageUrl, List<String> selectors, long timeMillis) {
        synchronized (entries) {
            if (selectors == null || selectors.isEmpty()) {
                if (cosmeticEntry != null) {
                    entries.remove(cosmeticEntry);
                    cosmeticEntry = null;
                }
                return;
            }
            int total = selectors.size();
            List<String> bounded = Collections.unmodifiableList(new ArrayList<>(
                    selectors.subList(0, Math.min(total, MAX_COSMETIC_SELECTORS))));
            if (cosmeticEntry != null && cosmeticEntry.cosmeticCount == total
                    && cosmeticEntry.cosmeticSelectors.equals(bounded)) {
                return; // same rules re-injected on page finish
            }
            Entry fresh = new Entry(nextSeq++, timeMillis,
                    pageUrl == null ? "" : pageUrl, total, bounded);
            if (cosmeticEntry != null) {
                // Keep the original position: rebuild the deque with the
                // fresh entry where the old one sat.
                ArrayDeque<Entry> rebuilt = new ArrayDeque<>(entries.size());
                for (Entry entry : entries) {
                    rebuilt.addLast(entry == cosmeticEntry ? fresh : entry);
                }
                entries.clear();
                entries.addAll(rebuilt);
            } else {
                pushLocked(fresh);
            }
            cosmeticEntry = fresh;
        }
    }

    /** New main-frame navigation: the previous page's resources are gone. */
    public void clear() {
        synchronized (entries) {
            entries.clear();
            cosmeticEntry = null;
        }
    }

    /** Newest-first snapshot copy; safe to filter/search off-lock. */
    public List<Entry> snapshot() {
        synchronized (entries) {
            return new ArrayList<>(entries);
        }
    }

    public int size() {
        synchronized (entries) {
            return entries.size();
        }
    }

    private void pushLocked(Entry entry) {
        entries.addFirst(entry);
        while (entries.size() > MAX_ENTRIES) {
            Entry evicted = entries.removeLast();
            if (evicted == cosmeticEntry) {
                cosmeticEntry = null;
            }
        }
    }

    /**
     * Finds an unmerged counterpart for an ajax/intercept pair: same URL,
     * within the time window, newest first. {@code wantAjax} selects which
     * side of the pair to look for.
     */
    private Entry findMergeCandidateLocked(String url, long timeMillis, boolean wantAjax) {
        for (Entry entry : entries) {
            if (timeMillis - entry.timeMillis > AJAX_MERGE_WINDOW_MS) {
                break; // newest first: everything older is out of window
            }
            if (!entry.merged && !entry.isCosmetic() && entry.ajax == wantAjax
                    && entry.url.equals(url)) {
                return entry;
            }
        }
        return null;
    }

    private static boolean isRecordable(String url) {
        return url != null && url.length() <= MAX_URL_LENGTH
                && (url.startsWith("http://") || url.startsWith("https://"));
    }

    private static String cap(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        return value.length() > 128 ? value.substring(0, 128) : value;
    }

    // --------------------------------------------------------- presentation

    /** Status from the intercept outcome; see class doc. */
    public static Status statusFor(boolean interceptReplaced, boolean popupBlocked) {
        return interceptReplaced || popupBlocked ? Status.BLOCKED : Status.ALLOWED;
    }

    /**
     * Display-time type detection: Sec-Fetch-Dest first (the browser's own
     * classification), then URL extension, then Accept, with the ajax flag
     * winning over Other/Document-ish fallbacks but not over a concrete
     * media/script/style type (a fetch()ed .mpd is Media, not Ajax).
     */
    public static Type detectType(Entry entry) {
        if (entry.isCosmetic()) {
            return Type.COSMETIC;
        }
        if (entry.mainFrame) {
            return Type.DOCUMENT;
        }
        Type byDest = typeFromSecFetchDest(entry.secFetchDest);
        if (byDest != null && byDest != Type.OTHER && byDest != Type.AJAX) {
            return byDest;
        }
        Type byExt = typeFromExtension(entry.url);
        if (byExt != null) {
            return byExt;
        }
        if (byDest == Type.AJAX) {
            return Type.AJAX;
        }
        if (entry.ajax) {
            return Type.AJAX;
        }
        Type byAccept = typeFromAccept(entry.accept);
        return byAccept != null ? byAccept : Type.OTHER;
    }

    static Type typeFromSecFetchDest(String dest) {
        if (dest == null) {
            return null;
        }
        switch (dest.trim().toLowerCase(Locale.ROOT)) {
            case "document":
            case "iframe":
            case "frame":
                return Type.DOCUMENT;
            case "script":
            case "worker":
            case "serviceworker":
            case "sharedworker":
                return Type.JS;
            case "style":
                return Type.CSS;
            case "image":
                return Type.IMAGE;
            case "font":
                return Type.FONT;
            case "video":
            case "audio":
            case "track":
                return Type.MEDIA;
            case "empty":
                return Type.AJAX; // fetch/XHR carry dest=empty
            default:
                return Type.OTHER;
        }
    }

    static Type typeFromExtension(String url) {
        if (url == null) {
            return null;
        }
        String path = url;
        int cut = path.length();
        int q = path.indexOf('?');
        if (q >= 0) cut = Math.min(cut, q);
        int f = path.indexOf('#');
        if (f >= 0) cut = Math.min(cut, f);
        path = path.substring(0, cut).toLowerCase(Locale.ROOT);
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) {
            return null;
        }
        switch (path.substring(dot + 1)) {
            case "html":
            case "htm":
            case "xhtml":
                return Type.DOCUMENT;
            case "js":
            case "mjs":
                return Type.JS;
            case "css":
                return Type.CSS;
            case "png":
            case "jpg":
            case "jpeg":
            case "gif":
            case "webp":
            case "svg":
            case "ico":
            case "avif":
            case "bmp":
                return Type.IMAGE;
            case "woff":
            case "woff2":
            case "ttf":
            case "otf":
            case "eot":
                return Type.FONT;
            case "mp4":
            case "m4v":
            case "m4a":
            case "webm":
            case "mkv":
            case "mov":
            case "mp3":
            case "aac":
            case "ogg":
            case "oga":
            case "wav":
            case "flac":
            case "m3u8":
            case "m3u":
            case "mpd":
            case "ts":
            case "m4s":
                return Type.MEDIA;
            case "json":
                return Type.AJAX;
            default:
                return null;
        }
    }

    static Type typeFromAccept(String accept) {
        if (accept == null) {
            return null;
        }
        String value = accept.toLowerCase(Locale.ROOT);
        if (value.contains("text/html")) return Type.DOCUMENT;
        if (value.contains("javascript") || value.contains("ecmascript")) return Type.JS;
        if (value.contains("text/css")) return Type.CSS;
        if (value.contains("image/")) return Type.IMAGE;
        if (value.contains("font/") || value.contains("application/font")) return Type.FONT;
        if (value.contains("video/") || value.contains("audio/")
                || value.contains("mpegurl") || value.contains("dash+xml")) {
            return Type.MEDIA;
        }
        if (value.contains("application/json")) return Type.AJAX;
        return null;
    }

    /**
     * Search + type filter over a snapshot. Query matches URL (and cosmetic
     * selectors) case-insensitively; {@code type} null means all types.
     */
    public static List<Entry> filter(List<Entry> snapshot, String query, Type type) {
        List<Entry> out = new ArrayList<>();
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        for (Entry entry : snapshot) {
            if (type != null && entry.type() != type) {
                continue;
            }
            if (!needle.isEmpty() && !matchesQuery(entry, needle)) {
                continue;
            }
            out.add(entry);
        }
        return out;
    }

    private static boolean matchesQuery(Entry entry, String needleLower) {
        if (entry.url.toLowerCase(Locale.ROOT).contains(needleLower)) {
            return true;
        }
        for (String selector : entry.cosmeticSelectors) {
            if (selector.toLowerCase(Locale.ROOT).contains(needleLower)) {
                return true;
            }
        }
        return false;
    }
}
