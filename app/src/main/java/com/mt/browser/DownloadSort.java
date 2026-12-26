package com.mt.browser;

import java.util.Locale;

/**
 * Pure-Java ordering and search matching for the downloads list.
 *
 * <p>Kept free of Android types so the combined fast-download / system-download
 * list can be sorted and filtered with plain field values, and so the rules can
 * be unit-tested on the JVM. Callers extract name, effective size, date and a
 * status rank from each row and pass them to {@link #compare}.
 */
final class DownloadSort {

    static final int MODE_NEWEST = 0;
    static final int MODE_OLDEST = 1;
    static final int MODE_NAME = 2;
    static final int MODE_SIZE_LARGEST = 3;
    static final int MODE_SIZE_SMALLEST = 4;
    static final int MODE_STATUS = 5;
    static final int MODE_COUNT = 6;

    /** Status ranks for {@link #MODE_STATUS}: lower sorts first (active first). */
    static final int RANK_RUNNING = 0;
    static final int RANK_QUEUED = 1;
    static final int RANK_WAITING_FOR_WIFI = 2;
    static final int RANK_PAUSED = 3;
    static final int RANK_FAILED = 4;
    static final int RANK_COMPLETED = 5;

    /** Size value meaning "total size not known yet"; always sorts last. */
    static final long SIZE_UNKNOWN = -1L;

    private DownloadSort() {
    }

    /** Clamps a persisted mode value to a known mode (newest when invalid). */
    static int normalizeMode(int mode) {
        return mode >= 0 && mode < MODE_COUNT ? mode : MODE_NEWEST;
    }

    /**
     * Compares two download rows by the given mode. Ties always fall back to
     * newest-first, then name, so the order is stable and deterministic across
     * refreshes even while progress values change.
     *
     * @param sizeA effective size in bytes, or {@link #SIZE_UNKNOWN}
     * @param dateA creation / last-modified time in epoch millis (0 when unknown)
     * @param rankA one of the {@code RANK_*} constants
     */
    static int compare(int mode,
                       String nameA, long sizeA, long dateA, int rankA,
                       String nameB, long sizeB, long dateB, int rankB) {
        int result;
        switch (normalizeMode(mode)) {
            case MODE_OLDEST:
                result = Long.compare(dateA, dateB);
                break;
            case MODE_NAME:
                result = compareNames(nameA, nameB);
                break;
            case MODE_SIZE_LARGEST:
                result = compareSizes(sizeA, sizeB, true);
                break;
            case MODE_SIZE_SMALLEST:
                result = compareSizes(sizeA, sizeB, false);
                break;
            case MODE_STATUS:
                result = Integer.compare(rankA, rankB);
                break;
            case MODE_NEWEST:
            default:
                result = Long.compare(dateB, dateA);
                break;
        }
        if (result != 0) {
            return result;
        }
        // Deterministic tie-breakers: newest first, then name A-Z.
        result = Long.compare(dateB, dateA);
        if (result != 0) {
            return result;
        }
        return compareNames(nameA, nameB);
    }

    /** Case-insensitive name order; missing names sort after named rows. */
    private static int compareNames(String a, String b) {
        boolean aMissing = a == null || a.trim().isEmpty();
        boolean bMissing = b == null || b.trim().isEmpty();
        if (aMissing && bMissing) {
            return 0;
        }
        if (aMissing) {
            return 1;
        }
        if (bMissing) {
            return -1;
        }
        int result = a.trim().compareToIgnoreCase(b.trim());
        if (result != 0) {
            return result;
        }
        return a.trim().compareTo(b.trim());
    }

    /** Unknown sizes always sort last, in both directions. */
    private static int compareSizes(long a, long b, boolean largestFirst) {
        boolean aUnknown = a <= 0;
        boolean bUnknown = b <= 0;
        if (aUnknown && bUnknown) {
            return 0;
        }
        if (aUnknown) {
            return 1;
        }
        if (bUnknown) {
            return -1;
        }
        return largestFirst ? Long.compare(b, a) : Long.compare(a, b);
    }

    /**
     * Live search match against file name and URL/host. Every whitespace-separated
     * token in the query must appear (case-insensitively) in the name or the URL,
     * so "movie mp4" and "example.com movie" both narrow the list. An empty or
     * blank query matches everything.
     */
    static boolean matches(String query, String fileName, String url) {
        if (query == null || query.trim().isEmpty()) {
            return true;
        }
        String haystack = ((fileName == null ? "" : fileName) + "\n"
                + (url == null ? "" : url)).toLowerCase(Locale.ROOT);
        for (String token : query.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!token.isEmpty() && !haystack.contains(token)) {
                return false;
            }
        }
        return true;
    }
}
