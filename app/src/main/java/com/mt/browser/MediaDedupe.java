package com.mt.browser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Advanced duplicate removal, junk classification and sheet ordering for
 * captured media.
 *
 * <p>The canonical/grouping keys (see {@link MediaGrouper}) strip query
 * tokens but cannot see through path-embedded tokens or a different CDN
 * host. This class adds <em>content</em> fingerprints that can:
 * <ul>
 *   <li>HLS: total duration + segment count + first/last segment basenames
 *       (token runs stripped). Only for VOD playlists with ENDLIST -- a live
 *       playlist's duration and segment window keep moving, so fingerprinting
 *       it would both miss duplicates and risk false merges.</li>
 *   <li>MP4/progressive: exact size + filename. A generic filename
 *       ({@code video.mp4}, {@code index.mp4}, opaque ids...) additionally
 *       needs a matching duration; without one it never merges.</li>
 * </ul>
 * Merging is by union-find over <em>all</em> relation keys an item carries
 * (grouping key, master key, fingerprint, MP4 key): two items are one video
 * when any relation matches, and no single key can split a group another
 * relation already joined. The bias stays conservative -- a missing
 * fingerprint simply means no merge, never a guessed one.
 *
 * <p>Pure Java, no Android dependencies, so it is unit-testable on the JVM.
 */
public final class MediaDedupe {

    private MediaDedupe() {
    }

    /** MP4s smaller than this are junk (bumpers, previews, ad slates). */
    public static final long JUNK_MP4_BYTES = 1024L * 1024L;
    /** HLS shorter than this is junk. Unknown duration is never junk. */
    public static final double JUNK_HLS_SECONDS = 30.0;

    // ------------------------------------------------------------ fingerprint

    /** Long hex runs in a segment name are session/token material. */
    private static final Pattern HEX_RUN = Pattern.compile("[0-9a-fA-F]{16,}");
    /** Long mixed alphanumeric runs are base64-ish token material. */
    private static final Pattern TOKEN_RUN =
            Pattern.compile("(?=[A-Za-z0-9_-]*[0-9])(?=[A-Za-z0-9_-]*[A-Za-z])"
                    + "[A-Za-z0-9_-]{32,}");
    /** Delimited quality tokens: seg_720_0001 and seg_1080_0001 are one video. */
    private static final Pattern QUALITY_TOKEN = Pattern.compile(
            "(?i)(^|[_\\-.])(144|180|240|270|360|480|540|576|720|810|900|1080|1440|2160)p?(?=$|[_\\-.])");

    /**
     * Strips token material and quality tokens from a segment basename so the
     * same segment served from another CDN / with a path token compares
     * equal. Segment index numbers are kept: they are the identity.
     */
    public static String stripSegmentToken(String basename) {
        if (basename == null) {
            return "";
        }
        String s = basename.trim();
        s = HEX_RUN.matcher(s).replaceAll("*");
        s = TOKEN_RUN.matcher(s).replaceAll("*");
        s = QUALITY_TOKEN.matcher(s).replaceAll("$1*");
        return s;
    }

    /**
     * HLS content fingerprint, or null when the playlist facts are too weak
     * to merge on (live/no ENDLIST, too short, too few segments, or segment
     * names that strip down to nothing identifiable).
     */
    public static String hlsFingerprint(double durationSec, int segmentCount,
                                        String firstSegment, String lastSegment,
                                        boolean hasEndList) {
        if (!hasEndList || durationSec < 5 || segmentCount < 2) {
            return null;
        }
        // A handful of segments over a short duration is not distinctive
        // enough: unrelated clips share "60s, seg0..seg5" shapes easily.
        if (segmentCount < 3 && durationSec < 60) {
            return null;
        }
        String first = stripSegmentToken(firstSegment);
        String last = stripSegmentToken(lastSegment);
        if (!identifiable(first) || !identifiable(last)) {
            return null;
        }
        return "hlsfp:" + Math.round(durationSec) + "|" + segmentCount
                + "|" + first + "|" + last;
    }

    /** A stripped segment name still says something (not just "*" + ext). */
    private static boolean identifiable(String stripped) {
        if (stripped == null || stripped.isEmpty()) {
            return false;
        }
        String stem = stripped;
        int dot = stem.lastIndexOf('.');
        if (dot > 0) {
            stem = stem.substring(0, dot);
        }
        int alnum = 0;
        for (int i = 0; i < stem.length(); i++) {
            if (Character.isLetterOrDigit(stem.charAt(i))) {
                alnum++;
            }
        }
        return alnum >= 2;
    }

    // ------------------------------------------------------------------- MP4

    private static final Set<String> GENERIC_STEMS = new HashSet<>();
    static {
        String[] names = {
                "video", "index", "master", "playlist", "stream", "media",
                "output", "default", "main", "movie", "file", "download",
                "play", "watch", "embed", "player", "clip", "vid", "mp4",
                "source", "content", "get", "view", "data", "tmp", "temp"
        };
        java.util.Collections.addAll(GENERIC_STEMS, names);
    }

    /** Filename (basename, query stripped) from a URL string, or "". */
    public static String filenameOf(String url) {
        if (url == null) {
            return "";
        }
        String s = url.trim();
        int cut = s.length();
        int q = s.indexOf('?');
        if (q >= 0) {
            cut = Math.min(cut, q);
        }
        int f = s.indexOf('#');
        if (f >= 0) {
            cut = Math.min(cut, f);
        }
        s = s.substring(0, cut);
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        return s;
    }

    /**
     * True when a filename says nothing about which video it is: a generic
     * word, a pure number, very short, or an opaque hex/base64 id (which may
     * be a per-session token rather than an identity).
     */
    public static boolean isGenericFilename(String filename) {
        if (filename == null || filename.isEmpty()) {
            return true;
        }
        String stem = filename;
        int dot = stem.lastIndexOf('.');
        if (dot > 0) {
            stem = stem.substring(0, dot);
        }
        String lower = stem.toLowerCase(Locale.ROOT);
        if (GENERIC_STEMS.contains(lower)) {
            return true;
        }
        int alnum = 0;
        boolean allDigits = true;
        boolean allHex = true;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                alnum++;
                if (!Character.isDigit(c)) {
                    allDigits = false;
                }
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                    allHex = false;
                }
            }
        }
        if (alnum < 4 || allDigits) {
            return true;
        }
        // Opaque id with no separators: token-like, not a name.
        return allHex && alnum >= 16
                || (alnum >= 24 && lower.indexOf('_') < 0 && lower.indexOf('-') < 0
                        && lower.indexOf('.') < 0 && hasDigitAndLetter(lower));
    }

    private static boolean hasDigitAndLetter(String s) {
        boolean digit = false;
        boolean letter = false;
        for (int i = 0; i < s.length(); i++) {
            digit |= Character.isDigit(s.charAt(i));
            letter |= Character.isLetter(s.charAt(i));
        }
        return digit && letter;
    }

    /**
     * Progressive-file merge key: exact size + filename, plus duration when
     * the filename is generic. Null when the facts are too weak (unknown
     * size, or generic name with unknown duration) -- never merge on URL or
     * name alone.
     */
    public static String mp4MergeKey(String url, long sizeBytes, double durationSec) {
        if (sizeBytes <= 0) {
            return null;
        }
        String filename = filenameOf(url);
        if (filename.isEmpty()) {
            return null;
        }
        String lower = filename.toLowerCase(Locale.ROOT);
        if (isGenericFilename(filename)) {
            if (durationSec <= 0) {
                return null;
            }
            return "mp4fp:" + lower + "|" + sizeBytes + "|" + Math.round(durationSec);
        }
        return "mp4fp:" + lower + "|" + sizeBytes;
    }

    // ------------------------------------------------------------- junk/sort

    /**
     * Junk = known-tiny MP4 (&lt;1MB) or known-short HLS (&lt;30s). Unknown
     * size/duration is never junk: missing data must not demote a real video.
     */
    public static boolean isJunk(String type, long sizeBytes, double durationSec) {
        return isJunk(type, sizeBytes, durationSec, false);
    }

    /**
     * Junk check with live-ness: a live stream is never junk. Its playlist
     * window (e.g. 6 segments x 4s = 24s) is not a short clip -- the &lt;30s
     * rule is for finished VOD only.
     */
    public static boolean isJunk(String type, long sizeBytes, double durationSec,
                                 boolean live) {
        if (live) {
            return false;
        }
        if (MediaItem.TYPE_MP4.equals(type)) {
            return sizeBytes > 0 && sizeBytes < JUNK_MP4_BYTES;
        }
        if (MediaItem.TYPE_HLS.equals(type)) {
            return durationSec > 0 && durationSec < JUNK_HLS_SECONDS;
        }
        return false;
    }

    /** Only definitive gone/forbidden statuses mark a link expired. */
    public static boolean isExpiredStatus(int httpCode) {
        return httpCode == 403 || httpCode == 404 || httpCode == 410;
    }

    /**
     * Sheet ordering: junk last; then the playing video; then masters; then
     * larger files first, unknown size after known. Returns negative when A
     * should come before B.
     */
    public static int compareRank(boolean playingA, boolean masterA, long sizeA, boolean junkA,
                                  boolean playingB, boolean masterB, long sizeB, boolean junkB) {
        if (junkA != junkB) {
            return junkA ? 1 : -1;
        }
        if (playingA != playingB) {
            return playingA ? -1 : 1;
        }
        if (masterA != masterB) {
            return masterA ? -1 : 1;
        }
        long a = sizeA > 0 ? sizeA : -1;
        long b = sizeB > 0 ? sizeB : -1;
        if (a != b) {
            return a > b ? -1 : 1;
        }
        return 0;
    }

    // -------------------------------------------------------------- union-find

    /**
     * Groups item indices by shared relation keys. Each item carries every
     * key that identifies its video (grouping key, master key, fingerprint,
     * MP4 key); items sharing any key land in one group. Group order follows
     * first appearance; indices inside a group keep input order.
     */
    public static List<List<Integer>> unionGroups(List<Set<String>> keysPerItem) {
        int n = keysPerItem.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        Map<String, Integer> firstWithKey = new HashMap<>();
        for (int i = 0; i < n; i++) {
            Set<String> keys = keysPerItem.get(i);
            if (keys == null) {
                continue;
            }
            for (String key : keys) {
                if (key == null || key.isEmpty()) {
                    continue;
                }
                Integer first = firstWithKey.get(key);
                if (first == null) {
                    firstWithKey.put(key, i);
                } else {
                    union(parent, first, i);
                }
            }
        }
        Map<Integer, List<Integer>> byRoot = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            List<Integer> group = byRoot.get(root);
            if (group == null) {
                group = new ArrayList<>();
                byRoot.put(root, group);
            }
            group.add(i);
        }
        return new ArrayList<>(byRoot.values());
    }

    private static int find(int[] parent, int i) {
        int root = i;
        while (parent[root] != root) {
            root = parent[root];
        }
        while (parent[i] != root) {
            int next = parent[i];
            parent[i] = root;
            i = next;
        }
        return root;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) {
            parent[Math.max(ra, rb)] = Math.min(ra, rb);
        }
    }
}
