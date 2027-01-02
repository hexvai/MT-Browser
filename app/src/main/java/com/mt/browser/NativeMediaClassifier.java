package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure metadata classifier for the independent Native Media Capture engine.
 *
 * <p>Only the request URL (and, for proxy responses, the response
 * Content-Type when the URL has no known extension) is used. No page
 * JavaScript hook is involved. Playable media (HLS/DASH/MP4) is kept
 * separate from transport segments (TS/M4S) so hundreds of segments never
 * become hundreds of cards.
 */
final class NativeMediaClassifier {

    static final String FORMAT_HLS = "HLS";
    static final String FORMAT_DASH = "DASH";
    static final String FORMAT_MP4 = "MP4";
    static final String FORMAT_TS_SEGMENT = "TS Segment";
    static final String FORMAT_M4S_SEGMENT = "DASH Segment";
    static final String FORMAT_UNKNOWN = "";

    static final String SOURCE_NATIVE = "Native";
    static final String SOURCE_PROXY = "Proxy";

    private static final int MAX_URL_LENGTH = 8192;
    private static final int MAX_HEADER_COUNT = 32;
    private static final int MAX_HEADER_NAME = 128;
    private static final int MAX_HEADER_VALUE = 4096;

    private static final String[] BLOCKED_REPLAY_HEADERS = {
            "accept-encoding", "range", "if-range", "if-none-match",
            "if-modified-since", "connection", "keep-alive", "host",
            "content-length", "content-type", "transfer-encoding", "te",
            "upgrade", "upgrade-insecure-requests", "proxy-connection",
            "proxy-authorization", "expect"
    };

    private NativeMediaClassifier() {
    }

    /**
     * Classifies a URL by its path extension: .m3u8/.m3u = HLS, .mpd = DASH,
     * .mp4 = MP4, .ts = TS Segment, .m4s = DASH Segment. Segment checks run
     * before progressive checks so /video.mp4/seg-1.m4s is a segment.
     */
    @NonNull
    static String classifyUrl(@Nullable String url) {
        if (url == null || url.isEmpty() || url.length() > MAX_URL_LENGTH) {
            return FORMAT_UNKNOWN;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int hash = lower.indexOf('#');
        if (hash >= 0) {
            lower = lower.substring(0, hash);
        }
        int query = lower.indexOf('?');
        String path = query >= 0 ? lower.substring(0, query) : lower;
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) {
            return FORMAT_HLS;
        }
        if (path.endsWith(".mpd")) {
            return FORMAT_DASH;
        }
        if (path.endsWith(".m4s")) {
            return FORMAT_M4S_SEGMENT;
        }
        if (path.endsWith(".ts")) {
            return FORMAT_TS_SEGMENT;
        }
        if (path.endsWith(".mp4")) {
            return FORMAT_MP4;
        }
        return FORMAT_UNKNOWN;
    }

    /** Response Content-Type fallback for extension-less proxy URLs. */
    @NonNull
    static String classifyContentType(@Nullable String contentType) {
        if (contentType == null || contentType.isEmpty()) {
            return FORMAT_UNKNOWN;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi >= 0) {
            lower = lower.substring(0, semi);
        }
        lower = lower.trim();
        if (lower.contains("mpegurl") || lower.contains("x-mpegurl")) {
            return FORMAT_HLS;
        }
        if (lower.contains("dash+xml")) {
            return FORMAT_DASH;
        }
        if (lower.equals("video/mp4") || lower.equals("audio/mp4")
                || lower.equals("video/x-m4v")) {
            return FORMAT_MP4;
        }
        if (lower.equals("video/mp2t") || lower.contains("mp2t")) {
            return FORMAT_TS_SEGMENT;
        }
        if (lower.contains("iso.segment") || lower.contains("m4s")) {
            return FORMAT_M4S_SEGMENT;
        }
        return FORMAT_UNKNOWN;
    }

    static boolean isSegment(@Nullable String format) {
        return FORMAT_TS_SEGMENT.equals(format) || FORMAT_M4S_SEGMENT.equals(format);
    }

    static boolean isPlayable(@Nullable String format) {
        return FORMAT_HLS.equals(format) || FORMAT_DASH.equals(format)
                || FORMAT_MP4.equals(format);
    }

    static boolean isHttpUrl(@Nullable String url) {
        return url != null && url.length() <= MAX_URL_LENGTH
                && (url.startsWith("http://") || url.startsWith("https://"));
    }

    /** Dedup key for repository grouping; the stored URL always stays full. */
    @NonNull
    static String canonicalKey(@Nullable String url) {
        if (url == null) {
            return "";
        }
        try {
            return MediaSniffer.canonicalKey(url);
        } catch (Throwable ignored) {
            return url;
        }
    }

    /** Directory prefix used to associate segments with a nearby manifest/file. */
    @NonNull
    static String streamKey(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        String clean = url;
        int hash = clean.indexOf('#');
        if (hash >= 0) {
            clean = clean.substring(0, hash);
        }
        int query = clean.indexOf('?');
        if (query >= 0) {
            clean = clean.substring(0, query);
        }
        int scheme = clean.indexOf("://");
        String rest = scheme >= 0 ? clean.substring(scheme + 3) : clean;
        int slash = rest.indexOf('/');
        String authority = (slash >= 0 ? rest.substring(0, slash) : rest)
                .toLowerCase(Locale.ROOT);
        String path = slash >= 0 ? rest.substring(slash) : "/";
        int last = path.lastIndexOf('/');
        String dir = last >= 0 ? path.substring(0, last + 1) : "/";
        return authority + dir;
    }

    /** Safe headers kept for playback/replay and metadata display. */
    @NonNull
    static Map<String, String> sanitizeHeaders(@Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (name == null || value == null || name.isEmpty()) {
                continue;
            }
            name = name.trim();
            if (name.isEmpty() || name.length() > MAX_HEADER_NAME
                    || name.startsWith(":") || out.size() >= MAX_HEADER_COUNT) {
                continue;
            }
            if (!isSafeReplayHeader(name)) {
                continue;
            }
            value = value.replace("\r", "").replace("\n", "");
            if (value.length() > MAX_HEADER_VALUE) {
                value = value.substring(0, MAX_HEADER_VALUE);
            }
            removeIgnoreCase(out, name);
            out.put(name, value);
        }
        return Collections.unmodifiableMap(out);
    }

    /** All captured headers (including auth/cookie) for Network Inspector display. */
    @NonNull
    static Map<String, String> captureHeaders(@Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (name == null || value == null || name.isEmpty()) {
                continue;
            }
            name = name.trim();
            if (name.isEmpty() || name.length() > MAX_HEADER_NAME
                    || name.startsWith(":") || out.size() >= MAX_HEADER_COUNT) {
                continue;
            }
            value = value.replace("\r", "").replace("\n", "");
            if (value.length() > MAX_HEADER_VALUE) {
                value = value.substring(0, MAX_HEADER_VALUE);
            }
            removeIgnoreCase(out, name);
            out.put(name, value);
        }
        return Collections.unmodifiableMap(out);
    }

    static boolean isSafeReplayHeader(@NonNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String blocked : BLOCKED_REPLAY_HEADERS) {
            if (blocked.equals(lower)) {
                return false;
            }
        }
        return true;
    }

    private static void removeIgnoreCase(@NonNull Map<String, String> map,
                                         @NonNull String name) {
        String found = null;
        for (String key : map.keySet()) {
            if (name.equalsIgnoreCase(key)) {
                found = key;
                break;
            }
        }
        if (found != null) {
            map.remove(found);
        }
    }

    @Nullable
    static String findHeader(@Nullable Map<String, String> headers, @NonNull String name) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }
}
