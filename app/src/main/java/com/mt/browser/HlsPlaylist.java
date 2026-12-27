package com.mt.browser;

import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bounded structural parse of an HLS playlist: master variants, audio
 * renditions ({@code EXT-X-MEDIA TYPE=AUDIO}), I-frame playlists
 * ({@code EXT-X-I-FRAME-STREAM-INF}) and, for media playlists, the segment
 * facts the duplicate-removal fingerprint needs (total duration, segment
 * count, first/last segment names, ENDLIST).
 *
 * <p>Pure Java, no Android dependencies, so it is unit-testable on the JVM.
 * Input is expected to be already size-bounded by the caller; variant and
 * rendition lists are additionally capped here. Malformed lines are skipped,
 * never fatal: a playlist we cannot fully parse still yields what was read.
 */
public final class HlsPlaylist {

    private HlsPlaylist() {
    }

    static final int MAX_VARIANTS = 64;
    static final int MAX_RENDITIONS = 64;

    /** One {@code EXT-X-STREAM-INF} quality variant of a master playlist. */
    public static final class Variant {
        public final String url;
        public final long bandwidthBps;
        public final int width;
        public final int height;

        Variant(String url, long bandwidthBps, int width, int height) {
            this.url = url;
            this.bandwidthBps = bandwidthBps;
            this.width = width;
            this.height = height;
        }

        /** "1080p" style label, or null when the resolution is unknown. */
        public String qualityLabel() {
            return height > 0 ? MediaMeta.heightLabel(height) : null;
        }
    }

    /** An audio rendition or I-frame playlist belonging to a master. */
    public static final class Rendition {
        public static final String KIND_AUDIO = "AUDIO";
        public static final String KIND_IFRAME = "IFRAME";

        public final String kind;
        public final String url;
        /** Display name from NAME=, may be empty. */
        public final String name;
        /** LANGUAGE= for audio, may be empty. */
        public final String language;
        public final long bandwidthBps;
        public final boolean isDefault;

        Rendition(String kind, String url, String name, String language,
                  long bandwidthBps, boolean isDefault) {
            this.kind = kind;
            this.url = url;
            this.name = name == null ? "" : name;
            this.language = language == null ? "" : language;
            this.bandwidthBps = bandwidthBps;
            this.isDefault = isDefault;
        }

        public boolean isAudio() {
            return KIND_AUDIO.equals(kind);
        }
    }

    /** Parse result. Lists are never null. */
    public static final class Parsed {
        public final List<Variant> variants = new ArrayList<>();
        public final List<Rendition> renditions = new ArrayList<>();
        /** Sum of EXTINF durations (media playlists); 0 for masters. */
        public double durationSec;
        public int segmentCount;
        /** Basenames (query stripped) of first/last media segments, or null. */
        public String firstSegment;
        public String lastSegment;
        public boolean hasEndList;
        /** EXT-X-PLAYLIST-TYPE value (VOD/EVENT), upper-case, or null. */
        public String playlistType;

        /** Live media playlist: segments, no ENDLIST, not declared VOD. */
        public boolean isLive() {
            return !isMaster() && segmentCount > 0 && !hasEndList
                    && !"VOD".equals(playlistType);
        }

        public boolean isMaster() {
            return !variants.isEmpty();
        }

        public List<Rendition> audioRenditions() {
            List<Rendition> out = new ArrayList<>();
            for (Rendition r : renditions) {
                if (r.isAudio()) {
                    out.add(r);
                }
            }
            return out;
        }

        public int iframeCount() {
            int n = 0;
            for (Rendition r : renditions) {
                if (Rendition.KIND_IFRAME.equals(r.kind)) {
                    n++;
                }
            }
            return n;
        }

        /** Lowest-bandwidth variant: cheapest playlist to fetch for a
         *  fingerprint/duration. Null when there are no variants. */
        public Variant cheapestVariant() {
            Variant best = null;
            for (Variant v : variants) {
                if (best == null
                        || (v.bandwidthBps > 0 && (best.bandwidthBps <= 0
                                || v.bandwidthBps < best.bandwidthBps))) {
                    best = v;
                }
            }
            return best;
        }
    }

    /**
     * Parses {@code text} (already bounded by the caller), resolving relative
     * URIs against {@code baseUrl}. Unresolvable URIs are dropped.
     */
    public static Parsed parse(String text, String baseUrl) {
        Parsed out = new Parsed();
        if (text == null || text.isEmpty()) {
            return out;
        }
        URL base = null;
        try {
            base = baseUrl == null ? null : new URL(baseUrl);
        } catch (Exception ignored) {
            // Relative URIs will be dropped; absolute ones still resolve.
        }

        // A real playlist starts with #EXTM3U; anything else (error page,
        // JSON, HTML) is not a playlist and yields no facts at all.
        String trimmedText = text.trim();
        if (!trimmedText.startsWith("#EXTM3U")) {
            return out;
        }
        Map<String, String> pendingVariantAttrs = null;
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingVariantAttrs = parseAttrs(line);
                continue;
            }
            if (line.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                Map<String, String> attrs = parseAttrs(line);
                String url = resolve(base, attrs.get("URI"));
                if (url != null && out.renditions.size() < MAX_RENDITIONS) {
                    out.renditions.add(new Rendition(Rendition.KIND_IFRAME, url,
                            "", "", parseLong(attrs.get("BANDWIDTH")), false));
                }
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA")) {
                Map<String, String> attrs = parseAttrs(line);
                if ("AUDIO".equalsIgnoreCase(attrs.get("TYPE"))) {
                    String url = resolve(base, attrs.get("URI"));
                    if (url != null && out.renditions.size() < MAX_RENDITIONS) {
                        out.renditions.add(new Rendition(Rendition.KIND_AUDIO, url,
                                attrs.get("NAME"), attrs.get("LANGUAGE"),
                                parseLong(attrs.get("BANDWIDTH")),
                                "YES".equalsIgnoreCase(attrs.get("DEFAULT"))));
                    }
                }
                continue;
            }
            if (line.startsWith("#EXTINF")) {
                out.durationSec += parseExtInf(line);
                continue;
            }
            if (line.startsWith("#EXT-X-ENDLIST")) {
                out.hasEndList = true;
                continue;
            }
            if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                out.playlistType = line.substring("#EXT-X-PLAYLIST-TYPE:".length())
                        .trim().toUpperCase(Locale.ROOT);
                continue;
            }
            if (line.startsWith("#")) {
                continue;
            }
            // A URI line: either a variant playlist or a media segment.
            if (pendingVariantAttrs != null) {
                Map<String, String> attrs = pendingVariantAttrs;
                pendingVariantAttrs = null;
                String url = resolve(base, line);
                if (url != null && out.variants.size() < MAX_VARIANTS) {
                    long bandwidth = parseLong(attrs.get("BANDWIDTH"));
                    if (bandwidth <= 0) {
                        bandwidth = parseLong(attrs.get("AVERAGE-BANDWIDTH"));
                    }
                    int[] res = parseResolution(attrs.get("RESOLUTION"));
                    out.variants.add(new Variant(url, bandwidth, res[0], res[1]));
                }
            } else {
                out.segmentCount++;
                String name = segmentBasename(line);
                if (out.firstSegment == null) {
                    out.firstSegment = name;
                }
                out.lastSegment = name;
            }
        }
        return out;
    }

    /** Basename of a segment URI with the query/fragment stripped. */
    static String segmentBasename(String uri) {
        String s = uri.trim();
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

    private static String resolve(URL base, String uri) {
        if (uri == null) {
            return null;
        }
        String trimmed = uri.trim();
        if (trimmed.isEmpty() || trimmed.length() > 4096) {
            return null;
        }
        try {
            URL resolved = base == null ? new URL(trimmed) : new URL(base, trimmed);
            String protocol = resolved.getProtocol();
            if (!"http".equals(protocol) && !"https".equals(protocol)) {
                return null;
            }
            return resolved.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parses an HLS attribute list ({@code KEY=VALUE,KEY="quoted,value"}).
     * Quoted values may contain commas and '=' signs.
     */
    static Map<String, String> parseAttrs(String line) {
        Map<String, String> attrs = new LinkedHashMap<>();
        int colon = line.indexOf(':');
        if (colon < 0 || colon + 1 >= line.length()) {
            return attrs;
        }
        String rest = line.substring(colon + 1);
        int i = 0;
        int n = rest.length();
        while (i < n) {
            int eq = rest.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = rest.substring(i, eq).trim().toUpperCase(Locale.ROOT);
            String value;
            int next;
            if (eq + 1 < n && rest.charAt(eq + 1) == '"') {
                int close = rest.indexOf('"', eq + 2);
                if (close < 0) {
                    value = rest.substring(eq + 2);
                    next = n;
                } else {
                    value = rest.substring(eq + 2, close);
                    next = close + 1;
                    if (next < n && rest.charAt(next) == ',') {
                        next++;
                    }
                }
            } else {
                int comma = rest.indexOf(',', eq + 1);
                if (comma < 0) {
                    value = rest.substring(eq + 1).trim();
                    next = n;
                } else {
                    value = rest.substring(eq + 1, comma).trim();
                    next = comma + 1;
                }
            }
            if (!key.isEmpty()) {
                attrs.put(key, value);
            }
            i = next;
        }
        return attrs;
    }

    private static double parseExtInf(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) {
            return 0;
        }
        String rest = line.substring(colon + 1);
        int comma = rest.indexOf(',');
        if (comma >= 0) {
            rest = rest.substring(0, comma);
        }
        try {
            double value = Double.parseDouble(rest.trim());
            return value > 0 && value < 86400 ? value : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int[] parseResolution(String value) {
        int[] out = {0, 0};
        if (value == null) {
            return out;
        }
        int x = value.toLowerCase(Locale.ROOT).indexOf('x');
        if (x <= 0) {
            return out;
        }
        try {
            out[0] = Integer.parseInt(value.substring(0, x).trim());
            out[1] = Integer.parseInt(value.substring(x + 1).trim());
        } catch (NumberFormatException ignored) {
            out[0] = 0;
            out[1] = 0;
        }
        return out;
    }

    private static long parseLong(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
