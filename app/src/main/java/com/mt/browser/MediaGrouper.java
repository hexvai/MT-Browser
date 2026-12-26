package com.mt.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Groups quality/format versions of the same captured video so the media
 * sheet can show one entry per video instead of one per variant.
 *
 * <p>{@link #groupKey(String, String, String)} returns a canonical key:
 * items with equal keys are treated as versions of one video. The bias is
 * conservative -- when in doubt the key is unique to the exact URL
 * ({@code "url:" + url}), so unrelated videos are never merged just
 * because they share a host or CDN pattern. Failing to group two versions
 * is acceptable; grouping two different videos is not.
 *
 * <p>How the key is built, for http(s) URLs:
 * <ul>
 *   <li>Host lowercased; a non-default port stays in the key; userinfo is
 *       dropped (never copied into a key). The fragment is dropped.</li>
 *   <li>Volatile query params (tokens, signatures, expiry, cache-busters,
 *       session ids) and tracking params ({@code utm_*}, {@code fbclid},
 *       {@code gclid}) are stripped. Every other param is kept, sorted, so
 *       {@code ?id=123} and {@code ?id=456} stay separate while the same
 *       path differing only by a token merges.</li>
 *   <li>Path case and percent-encoding are preserved as-is (only the
 *       quality/variant matching below is case-insensitive).</li>
 *   <li>Directory segments that are pure quality tokens are dropped
 *       ({@code /video/1080p/movie.mp4} == {@code /video/720p/movie.mp4},
 *       {@code /hls/1080/master.m3u8} == {@code /hls/720/master.m3u8}),
 *       including a {@code _hls}/{@code -hls} suffix. Quality tokens
 *       delimited by {@code _}, {@code -} or {@code .} inside a directory
 *       segment are stripped too ({@code /movie_1080p/...} ==
 *       {@code /movie_720p/...}).</li>
 *   <li>The filename extension is removed for known media extensions, so
 *       {@code movie.mp4} and {@code movie.webm} in one directory group.
 *       In the stem, delimited quality tokens are stripped repeatedly
 *       ({@code movie_1080p}, {@code movie-720}, {@code movie.480p},
 *       {@code movie_1920x1080}, {@code movie_2500kbps},
 *       {@code movie_2.5mbps}, {@code movie_hd}, {@code movie_4k}), and
 *       trailing variant words ({@code master}, {@code playlist},
 *       {@code index}, {@code manifest}, {@code stream},
 *       {@code chunklist}, {@code video}, {@code media}, {@code output},
 *       {@code default}, {@code main}) are stripped when they are the
 *       whole stem or a delimited suffix. Quality glued to the name with
 *       no delimiter ({@code movie1080p}) is NOT stripped.</li>
 *   <li>Key = host + normalized directory + normalized stem + kept query.
 *       If the stem is empty (quality-only) or purely a generic variant
 *       word, the stem is dropped from the key -- but only for HLS/DASH
 *       (type {@code "HLS"}/{@code "DASH"} or a {@code .m3u8}/{@code .m3u}/
 *       {@code .mpd} extension), where the directory identifies the video
 *       and {@code master.m3u8} / {@code 1080p.m3u8} /
 *       {@code index_720.m3u8} in one directory are its variants. For
 *       progressive files the generic stem stays in the key, so
 *       {@code master.mp4} and {@code playlist.mp4} in one directory do
 *       not merge; {@code video.mp4} and {@code video_720p.mp4} in the
 *       same directory do merge (same directory, same name, only a
 *       quality suffix differs).</li>
 *   <li>Safety: a normalized stem with fewer than 3 letters/digits (and
 *       not the generic-manifest case above) yields a unique key.
 *       Opaque hex/base64-looking segments are never stripped, so signed
 *       paths differing in such a segment produce different keys.</li>
 * </ul>
 *
 * <p>The title is deliberately ignored: titles repeat across different
 * videos (and differ across versions of one video), so merging on title
 * across different paths would be exactly the false-merge risk this class
 * exists to avoid.
 *
 * <p>Pure Java, no Android dependencies, so it is unit-testable on the JVM.
 */
public final class MediaGrouper {

    private MediaGrouper() {
    }

    /** Common video heights; a bare number or {@code Np} token is quality
     *  only if it is one of these (so {@code /videos/123/} is an id, not a
     *  quality, and is kept). */
    private static final Set<String> HEIGHTS = new HashSet<String>();
    static {
        String[] heights = {
                "144", "180", "240", "270", "360", "480", "540", "576",
                "720", "810", "900", "1080", "1440", "2160"
        };
        Collections.addAll(HEIGHTS, heights);
    }

    private static final Set<String> QUALITY_WORDS = new HashSet<String>();
    static {
        Collections.addAll(QUALITY_WORDS, "4k", "uhd", "hd", "sd", "fhd", "qhd");
    }

    /** Generic variant words: meaningful only as a whole stem or suffix. */
    private static final Set<String> VARIANT_WORDS = new HashSet<String>();
    static {
        Collections.addAll(VARIANT_WORDS,
                "master", "playlist", "index", "manifest", "stream",
                "chunklist", "video", "media", "output", "default", "main");
    }

    private static final Set<String> MEDIA_EXTENSIONS = new HashSet<String>();
    static {
        Collections.addAll(MEDIA_EXTENSIONS,
                "mp4", "webm", "mkv", "m3u8", "m3u", "mpd", "mov", "avi",
                "flv", "ts", "m4v", "3gp", "mpg", "mpeg", "wmv", "ogv",
                "m4s", "mp3", "m4a", "aac", "ogg", "opus", "wav");
    }

    /** Query params that change per request/session and say nothing about
     *  which video it is. Matched case-insensitively. */
    private static final Set<String> VOLATILE_PARAMS = new HashSet<String>();
    static {
        Collections.addAll(VOLATILE_PARAMS,
                "token", "tkn", "tok", "expires", "expire", "expiry", "exp",
                "signature", "sig", "hmac", "hdnts", "hdnea", "policy",
                "key-pair-id", "ts", "timestamp", "nonce", "_", "rnd",
                "random", "cb", "cachebust", "auth", "authorization",
                "session", "sessionid", "fbclid", "gclid");
    }

    /** WxH dimensions, e.g. 1920x1080. Both sides >= 100 so an aspect
     *  ratio like 16x9 is not treated as a quality token. */
    private static final Pattern DIMENSIONS =
            Pattern.compile("[1-9][0-9]{2,3}x[1-9][0-9]{2,3}");

    /** Bitrate token, e.g. 2500kbps or 2.5mbps. */
    private static final Pattern BITRATE =
            Pattern.compile("[0-9]+(\\.[0-9]+)?(kbps|mbps)");

    /** Decimal bitrate inside a stem, where the dot would otherwise look
     *  like a token delimiter: bounded by delimiter/start/end. */
    private static final Pattern DECIMAL_BITRATE_IN_STEM = Pattern.compile(
            "(?i)(^|[_\\-.])[0-9]+\\.[0-9]+(kbps|mbps)(?=$|[_\\-.])");

    private static final String QUALITY_PLACEHOLDER = "\u0001";

    /**
     * Returns a canonical grouping key for one captured media item.
     *
     * @param url   the media URL; non-http(s) or unparseable URLs get a
     *              key unique to the exact string
     * @param type  item type; only {@code "HLS"}/{@code "DASH"}
     *              (case-insensitive) matter, for the generic-manifest rule
     * @param title ignored on purpose (see class doc)
     */
    public static String groupKey(String url, String type, String title) {
        if (url == null) {
            return "url:null";
        }
        String trimmed = url.trim();
        // Raw control chars / spaces / '|' cannot appear in a real URL and
        // '|' is the key separator; anything containing them is left unique.
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= ' ' || c == '|' || c == 0x7f) {
                return unique(url);
            }
        }

        // Fragment never reaches the server; drop it first.
        String rest = trimmed;
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            rest = rest.substring(0, hash);
        }

        int schemeEnd = rest.indexOf("://");
        if (schemeEnd <= 0) {
            return unique(url);
        }
        String scheme = rest.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return unique(url);
        }
        rest = rest.substring(schemeEnd + 3);

        // Split authority from path/query.
        int authorityEnd = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?') {
                authorityEnd = i;
                break;
            }
        }
        String authority = rest.substring(0, authorityEnd);
        String pathAndQuery = rest.substring(authorityEnd);

        // Drop userinfo; it must never end up in a key.
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        String host;
        String port = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) {
                return unique(url);
            }
            host = authority.substring(0, close + 1);
            if (close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') {
                    return unique(url);
                }
                port = authority.substring(close + 2);
            }
        } else {
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                host = authority.substring(0, colon);
                port = authority.substring(colon + 1);
            } else {
                host = authority;
            }
        }
        if (host.length() == 0) {
            return unique(url);
        }
        host = host.toLowerCase(Locale.ROOT);
        String hostKey = host;
        if (port != null && port.length() > 0) {
            if (!isAllDigits(port)) {
                return unique(url);
            }
            boolean defaultPort = ("http".equals(scheme) && "80".equals(port))
                    || ("https".equals(scheme) && "443".equals(port));
            if (!defaultPort) {
                hostKey = host + ":" + port;
            }
        }

        String path = pathAndQuery;
        String query = "";
        int q = pathAndQuery.indexOf('?');
        if (q >= 0) {
            path = pathAndQuery.substring(0, q);
            query = pathAndQuery.substring(q + 1);
        }
        String keptQuery = normalizeQuery(query);

        // Split path into segments, collapsing empty ones (leading,
        // trailing and double slashes). A trailing slash means there is
        // no filename: every segment is directory.
        boolean trailingSlash = path.endsWith("/");
        List<String> segments = new ArrayList<String>();
        for (String segment : path.split("/", -1)) {
            if (segment.length() == 0) {
                continue;
            }
            if (".".equals(segment) || "..".equals(segment)) {
                // Not resolving dot segments manually; stay unique.
                return unique(url);
            }
            segments.add(segment);
        }

        String filename = "";
        List<String> directory = segments;
        if (!trailingSlash && !segments.isEmpty()) {
            filename = segments.get(segments.size() - 1);
            directory = segments.subList(0, segments.size() - 1);
        }

        // Extension (known media extensions only) and manifest detection.
        String stem = filename;
        String extension = "";
        int dot = filename.lastIndexOf('.');
        if (dot > 0) {
            String candidate = filename.substring(dot + 1)
                    .toLowerCase(Locale.ROOT);
            if (MEDIA_EXTENSIONS.contains(candidate)) {
                extension = candidate;
                stem = filename.substring(0, dot);
            }
        } else if (dot == 0) {
            // ".mp4" style: no stem at all.
            String candidate = filename.substring(1).toLowerCase(Locale.ROOT);
            if (MEDIA_EXTENSIONS.contains(candidate)) {
                extension = candidate;
                stem = "";
            }
        }
        boolean manifest = "m3u8".equals(extension) || "m3u".equals(extension)
                || "mpd".equals(extension)
                || (type != null && ("HLS".equalsIgnoreCase(type.trim())
                        || "DASH".equalsIgnoreCase(type.trim())));

        String normalizedDirectory = normalizeDirectory(directory);
        StemResult stemResult = normalizeStem(stem);

        StringBuilder key = new StringBuilder("g:");
        key.append(hostKey).append('|').append(normalizedDirectory).append('|');
        if (stemResult.kind == StemResult.CORE) {
            if (countLettersDigits(stemResult.text) < 3) {
                return unique(url);
            }
            key.append(stemResult.text);
        } else if (stemResult.kind == StemResult.GENERIC) {
            if (manifest) {
                // Directory identifies the video; generic stem dropped.
            } else {
                // Progressive generic name: keep it, so master.mp4 and
                // playlist.mp4 in one directory stay separate.
                key.append(stemResult.text);
            }
        } else { // EMPTY: quality-only stem, or no filename at all.
            if (!manifest) {
                return unique(url);
            }
            // Manifest variant named only by its quality: directory is key.
        }
        key.append('|').append(keptQuery);
        return key.toString();
    }

    private static String unique(String url) {
        return "url:" + url;
    }

    /** Strips volatile/tracking params; keeps the rest sorted. */
    private static String normalizeQuery(String query) {
        if (query.length() == 0) {
            return "";
        }
        List<String> kept = new ArrayList<String>();
        for (String pair : query.split("&", -1)) {
            if (pair.length() == 0) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = eq >= 0 ? pair.substring(0, eq) : pair;
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (VOLATILE_PARAMS.contains(lowerName)
                    || lowerName.startsWith("utm_")) {
                continue;
            }
            kept.add(pair);
        }
        Collections.sort(kept);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(kept.get(i));
        }
        return sb.toString();
    }

    private static String normalizeDirectory(List<String> directory) {
        StringBuilder sb = new StringBuilder();
        for (String segment : directory) {
            if (isQualitySegment(segment)) {
                continue;
            }
            String normalized = stripQualityTokens(segment);
            if (normalized.length() == 0) {
                continue;
            }
            sb.append('/').append(normalized);
        }
        return sb.toString();
    }

    private static final class StemResult {
        static final int CORE = 0;    // a real name remains
        static final int GENERIC = 1; // only variant word(s) remain
        static final int EMPTY = 2;   // nothing / quality only

        final int kind;
        final String text;

        StemResult(int kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    private static StemResult normalizeStem(String stem) {
        if (stem.length() == 0 || isQualitySegment(stem)) {
            return new StemResult(StemResult.EMPTY, "");
        }
        List<String> tokens = tokenize(stem);
        List<String> core = new ArrayList<String>();
        for (String token : tokens) {
            if (!isQualityToken(token)) {
                core.add(token);
            }
        }
        if (core.isEmpty()) {
            return new StemResult(StemResult.EMPTY, "");
        }
        // Strip trailing variant words, but if that would empty the stem
        // the stem is generic (video/master/index...), not empty.
        int end = core.size();
        while (end > 0 && VARIANT_WORDS.contains(
                core.get(end - 1).toLowerCase(Locale.ROOT))) {
            end--;
        }
        if (end == 0) {
            return new StemResult(StemResult.GENERIC, joinTokens(core));
        }
        return new StemResult(StemResult.CORE,
                joinTokens(core.subList(0, end)));
    }

    /** Strips delimited quality tokens from a directory segment, keeping
     *  the remaining tokens joined with '_'. */
    private static String stripQualityTokens(String segment) {
        List<String> kept = new ArrayList<String>();
        for (String token : tokenize(segment)) {
            if (!isQualityToken(token)) {
                kept.add(token);
            }
        }
        return joinTokens(kept);
    }

    /** Splits on '_', '-' and '.', dropping empty tokens. A decimal
     *  bitrate (2.5mbps) is first collapsed to a placeholder token so
     *  its dot is not mistaken for a delimiter. */
    private static List<String> tokenize(String text) {
        String prepared = DECIMAL_BITRATE_IN_STEM.matcher(text)
                .replaceAll("$1" + QUALITY_PLACEHOLDER);
        List<String> tokens = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < prepared.length(); i++) {
            char c = prepared.charAt(i);
            if (c == '_' || c == '-' || c == '.') {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static String joinTokens(List<String> tokens) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                sb.append('_');
            }
            sb.append(tokens.get(i));
        }
        return sb.toString();
    }

    /** A whole path segment (or whole stem) that is just a quality,
     *  optionally with an _hls/-hls suffix: "1080p", "720", "1080p_hls". */
    private static boolean isQualitySegment(String segment) {
        String lower = segment.toLowerCase(Locale.ROOT);
        if (isQualityToken(lower)) {
            return true;
        }
        if (lower.endsWith("_hls") || lower.endsWith("-hls")) {
            return isQualityToken(lower.substring(0, lower.length() - 4));
        }
        return false;
    }

    private static boolean isQualityToken(String token) {
        if (QUALITY_PLACEHOLDER.equals(token)) {
            return true;
        }
        String lower = token.toLowerCase(Locale.ROOT);
        if (QUALITY_WORDS.contains(lower) || HEIGHTS.contains(lower)) {
            return true;
        }
        if (lower.endsWith("p")
                && HEIGHTS.contains(lower.substring(0, lower.length() - 1))) {
            return true;
        }
        return DIMENSIONS.matcher(lower).matches()
                || BITRATE.matcher(lower).matches();
    }

    private static int countLettersDigits(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                count++;
            }
        }
        return count;
    }

    private static boolean isAllDigits(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return text.length() > 0;
    }
}
