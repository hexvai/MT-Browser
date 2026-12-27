package com.mt.browser;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort metadata about a sniffed media item: format, quality label,
 * size (known or estimated), variant count and bitrate.
 *
 * <p>Pure Java, immutable, no Android dependencies so it can be unit tested
 * on the JVM. Nothing here invents data: unknown quality stays {@code null},
 * unknown size stays {@code -1}, unknown variant count / bitrate stay 0.
 */
public final class MediaMeta {

    /** Never null/empty, e.g. "HLS", "DASH", "MP4", "WebM", "MKV", "MP3", "Media". */
    public final String format;
    /** Nullable, e.g. "1080p", "4K", "128 kbps". */
    public final String quality;
    /** -1 when unknown. */
    public final long sizeBytes;
    /** True when {@link #sizeBytes} was estimated from duration x bitrate. */
    public final boolean sizeEstimated;
    /** Number of quality variants in a manifest, 0 when unknown. */
    public final int variantCount;
    /** Bits per second, 0 when unknown. */
    public final long bitrateBps;
    /** Duration in seconds, 0 when unknown. Always 0 for live: a live
     *  sliding window's summed EXTINF is not the stream's duration. */
    public final double durationSec;
    /** Live stream (HLS media playlist without ENDLIST, master whose
     *  variant is live, or dynamic MPD). Live is never junk and has no
     *  total duration/size to present. */
    public final boolean live;

    public MediaMeta(String format, String quality, long sizeBytes, boolean sizeEstimated,
                     int variantCount, long bitrateBps) {
        this(format, quality, sizeBytes, sizeEstimated, variantCount, bitrateBps, 0);
    }

    public MediaMeta(String format, String quality, long sizeBytes, boolean sizeEstimated,
                     int variantCount, long bitrateBps, double durationSec) {
        this(format, quality, sizeBytes, sizeEstimated, variantCount, bitrateBps,
                durationSec, false);
    }

    public MediaMeta(String format, String quality, long sizeBytes, boolean sizeEstimated,
                     int variantCount, long bitrateBps, double durationSec, boolean live) {
        this.format = (format == null || format.trim().isEmpty()) ? "Media" : format.trim();
        this.quality = (quality == null || quality.trim().isEmpty()) ? null : quality.trim();
        this.live = live;
        // A live window must never masquerade as a total: drop the window
        // duration and any size estimated from it. A measured size (not
        // estimated) is kept -- it is a fact, not a window extrapolation.
        this.sizeBytes = sizeBytes > 0 && !(live && sizeEstimated) ? sizeBytes : -1;
        this.sizeEstimated = this.sizeBytes > 0 && sizeEstimated;
        this.variantCount = Math.max(0, variantCount);
        this.bitrateBps = Math.max(0, bitrateBps);
        this.durationSec = !live && durationSec > 0 ? durationSec : 0;
    }

    // ------------------------------------------------------------------ URL

    // 1920x1080 with non-alphanumeric boundaries so hashes/ids do not match.
    private static final Pattern WXH = Pattern.compile(
            "(?<![a-z0-9])([0-9]{3,4})x([0-9]{3,4})(?![a-z0-9])", Pattern.CASE_INSENSITIVE);
    // 1080p, optionally with fps suffix (1080p60).
    private static final Pattern P_SUFFIX = Pattern.compile(
            "(?<![a-z0-9])(2160|1440|1080|720|576|480|360|240|144)p(?:[0-9]{2})?(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern K_TOKEN = Pattern.compile(
            "(?<![a-z0-9])(4k|8k|uhd)(?![a-z0-9])", Pattern.CASE_INSENSITIVE);
    // Bare height only when surrounded by separators (720 inside a hash must not match).
    private static final Pattern BARE_HEIGHT = Pattern.compile(
            "(?<![a-z0-9])(2160|1440|1080|720|576|480|360|240|144)(?![a-z0-9])");
    private static final Pattern BITRATE = Pattern.compile(
            "(?<![a-z0-9.])([0-9]+(?:\\.[0-9]+)?)\\s*(mbps|kbps)(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE);

    /**
     * Metadata guessed from a media URL (and an optional type hint such as
     * "HLS", "DASH", "MP4" or a MIME type). Size and variant count stay unknown.
     */
    public static MediaMeta fromUrl(String url, String type) {
        String format = formatFromExtension(url);
        if (format == null) format = formatFromType(type);
        if (format == null) format = "Media";

        String quality = null;
        long bitrate = 0;
        if (url != null && !url.isEmpty()) {
            int height = explicitHeight(url);
            if (height <= 0) height = bareHeight(url);
            if (height > 0) quality = heightLabel(height);
            bitrate = bitrateFromUrl(url);
        }
        if (quality == null && bitrate > 0 && isAudioFormat(format)) {
            quality = Math.round(bitrate / 1000.0) + " kbps";
        }
        return new MediaMeta(format, quality, -1, false, 0, bitrate);
    }

    private static String formatFromExtension(String url) {
        if (url == null) return null;
        String path = url;
        int cut = path.length();
        int q = path.indexOf('?');
        if (q >= 0) cut = Math.min(cut, q);
        int f = path.indexOf('#');
        if (f >= 0) cut = Math.min(cut, f);
        path = path.substring(0, cut);
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) return null;
        String ext = path.substring(dot + 1).toLowerCase(Locale.US);
        switch (ext) {
            case "m3u8":
            case "m3u":
                return "HLS";
            case "mpd":
                return "DASH";
            case "mp4":
            case "m4v":
                return "MP4";
            case "webm":
                return "WebM";
            case "mkv":
                return "MKV";
            case "mov":
                return "MOV";
            case "flv":
                return "FLV";
            case "ts":
                return "TS";
            case "mp3":
                return "MP3";
            case "m4a":
                return "M4A";
            case "aac":
                return "AAC";
            case "ogg":
            case "oga":
                return "OGG";
            case "wav":
                return "WAV";
            default:
                return null;
        }
    }

    private static String formatFromType(String type) {
        if (type == null) return null;
        String t = type.toLowerCase(Locale.US);
        if (t.contains("mpegurl") || t.contains("hls")) return "HLS";
        if (t.contains("dash")) return "DASH";
        if (t.contains("mp4")) return "MP4";
        if (t.contains("webm")) return "WebM";
        if (t.contains("matroska") || t.contains("mkv")) return "MKV";
        if (t.contains("mp3")) return "MP3";
        if (t.contains("m4a")) return "M4A";
        return null;
    }

    private static boolean isAudioFormat(String format) {
        switch (format) {
            case "MP3":
            case "M4A":
            case "AAC":
            case "OGG":
            case "WAV":
                return true;
            default:
                return false;
        }
    }

    /** Height from explicit tokens (WxH, 1080p, 4K/UHD); 0 when none. Max wins. */
    private static int explicitHeight(String url) {
        int best = 0;
        Matcher m = WXH.matcher(url);
        while (m.find()) {
            int w = parseInt(m.group(1));
            int h = parseInt(m.group(2));
            if (w >= 160 && w <= 7680 && h >= 90 && h <= 4320) best = Math.max(best, h);
        }
        m = P_SUFFIX.matcher(url);
        while (m.find()) best = Math.max(best, parseInt(m.group(1)));
        m = K_TOKEN.matcher(url);
        while (m.find()) {
            String tok = m.group(1).toLowerCase(Locale.US);
            best = Math.max(best, "8k".equals(tok) ? 4320 : 2160);
        }
        return best;
    }

    /** Height from a bare separator-delimited number, e.g. /720/ or _720. ; 0 when none. */
    private static int bareHeight(String url) {
        int best = 0;
        Matcher m = BARE_HEIGHT.matcher(url);
        while (m.find()) best = Math.max(best, parseInt(m.group(1)));
        return best;
    }

    private static long bitrateFromUrl(String url) {
        Matcher m = BITRATE.matcher(url);
        if (!m.find()) return 0;
        try {
            double value = Double.parseDouble(m.group(1));
            double bps = "mbps".equalsIgnoreCase(m.group(2)) ? value * 1_000_000 : value * 1_000;
            return Math.round(bps);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String heightLabel(int height) {
        if (height >= 4320) return "8K";
        if (height >= 2160) return "4K";
        return height + "p";
    }

    /** Approximate height from width alone, assuming 16:9. */
    private static int heightFromWidth(int width) {
        return width > 0 ? Math.round(width * 9f / 16f) : 0;
    }

    // ------------------------------------------------------------------ HLS

    private static final Pattern HLS_RESOLUTION =
            Pattern.compile("RESOLUTION=([0-9]+)x([0-9]+)");
    private static final Pattern HLS_BANDWIDTH =
            Pattern.compile("(?<![A-Z-])BANDWIDTH=([0-9]+)");
    private static final Pattern HLS_AVG_BANDWIDTH =
            Pattern.compile("AVERAGE-BANDWIDTH=([0-9]+)");
    private static final Pattern HLS_EXTINF =
            Pattern.compile("#EXTINF:([0-9]+(?:\\.[0-9]+)?)");

    /**
     * Metadata from an HLS playlist. Master playlists give variant count,
     * max quality and that variant's bitrate; media playlists give a size
     * estimate only when a bitrate is also known (e.g. from the URL).
     * Null/empty text falls back to {@link #fromUrl}.
     */
    public static MediaMeta parseHls(String playlistText, String url) {
        MediaMeta base = fromUrl(url, "HLS");
        if (playlistText == null || playlistText.trim().isEmpty()) return base;

        int variants = 0;
        int maxHeight = 0;
        long bitrateAtMaxHeight = 0;
        long maxBandwidth = 0;
        double durationSec = 0;
        boolean hasEndList = false;
        String playlistType = null;

        for (String rawLine : playlistText.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                variants++;
                int height = 0;
                Matcher res = HLS_RESOLUTION.matcher(line);
                if (res.find()) height = parseInt(res.group(2));
                long bandwidth = 0;
                Matcher bw = HLS_BANDWIDTH.matcher(line);
                if (bw.find()) bandwidth = parseLong(bw.group(1));
                if (bandwidth <= 0) {
                    Matcher avg = HLS_AVG_BANDWIDTH.matcher(line);
                    if (avg.find()) bandwidth = parseLong(avg.group(1));
                }
                maxBandwidth = Math.max(maxBandwidth, bandwidth);
                if (height > maxHeight) {
                    maxHeight = height;
                    bitrateAtMaxHeight = bandwidth;
                } else if (height == maxHeight && height > 0) {
                    bitrateAtMaxHeight = Math.max(bitrateAtMaxHeight, bandwidth);
                }
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                hasEndList = true;
            } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                playlistType = line.substring("#EXT-X-PLAYLIST-TYPE:".length())
                        .trim().toUpperCase(Locale.US);
            } else if (line.startsWith("#EXTINF")) {
                Matcher inf = HLS_EXTINF.matcher(line);
                if (inf.find()) {
                    try {
                        durationSec += Double.parseDouble(inf.group(1));
                    } catch (NumberFormatException ignored) {
                        // skip malformed segment duration
                    }
                }
            }
        }

        if (variants == 0 && durationSec <= 0) return base;

        String quality = maxHeight > 0 ? heightLabel(maxHeight) : base.quality;
        long bitrate = bitrateAtMaxHeight > 0 ? bitrateAtMaxHeight : maxBandwidth;
        if (bitrate <= 0) bitrate = base.bitrateBps;

        // Media playlist with segments but no ENDLIST is a live (or EVENT)
        // sliding window: its summed EXTINF is the window length, not the
        // stream duration -- e.g. 6x4s = 24s must not read as a 24s clip.
        // PLAYLIST-TYPE:VOD declares a complete playlist even if a bounded
        // fetch truncated the ENDLIST, so it stays VOD.
        boolean live = variants == 0 && durationSec > 0 && !hasEndList
                && !"VOD".equals(playlistType);
        long size = -1;
        boolean estimated = false;
        if (!live && variants == 0 && durationSec > 0 && bitrate > 0) {
            size = Math.round(durationSec * bitrate / 8.0);
            estimated = size > 0;
        }
        return new MediaMeta("HLS", quality, size, estimated, variants, bitrate,
                durationSec, live);
    }

    // ----------------------------------------------------------------- DASH

    private static final Pattern DASH_REPRESENTATION =
            Pattern.compile("<Representation\\b[^>]*>");
    private static final Pattern DASH_ADAPTATION_SET =
            Pattern.compile("<AdaptationSet\\b[^>]*>");
    private static final Pattern DASH_DYNAMIC = Pattern.compile(
            "<MPD\\b[^>]*\\btype\\s*=\\s*[\"']dynamic[\"']",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DASH_DURATION = Pattern.compile(
            "mediaPresentationDuration\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern ISO8601_DURATION = Pattern.compile(
            "^P(?:([0-9]+)D)?(?:T(?:([0-9]+)H)?(?:([0-9]+)M)?(?:([0-9]+(?:\\.[0-9]+)?)S)?)?$");

    /**
     * Metadata from a DASH MPD. Quality/variant count/bitrate come from the
     * Representation elements (AdaptationSet dimensions as fallback); size is
     * estimated from mediaPresentationDuration x bitrate when both are known.
     * Null/empty text falls back to {@link #fromUrl}.
     */
    public static MediaMeta parseDash(String mpdText, String url) {
        MediaMeta base = fromUrl(url, "DASH");
        if (mpdText == null || mpdText.trim().isEmpty()) return base;

        int totalReps = 0;
        int videoReps = 0;
        int maxHeight = 0;
        long bitrateAtMaxHeight = 0;
        long maxBandwidth = 0;

        Matcher reps = DASH_REPRESENTATION.matcher(mpdText);
        while (reps.find()) {
            String tag = reps.group();
            totalReps++;
            int height = attrInt(tag, "height");
            if (height <= 0) height = heightFromWidth(attrInt(tag, "width"));
            long bandwidth = attrLong(tag, "bandwidth");
            maxBandwidth = Math.max(maxBandwidth, bandwidth);
            if (height > 0) {
                videoReps++;
                if (height > maxHeight) {
                    maxHeight = height;
                    bitrateAtMaxHeight = bandwidth;
                } else if (height == maxHeight) {
                    bitrateAtMaxHeight = Math.max(bitrateAtMaxHeight, bandwidth);
                }
            }
        }

        if (maxHeight <= 0) {
            Matcher sets = DASH_ADAPTATION_SET.matcher(mpdText);
            while (sets.find()) {
                String tag = sets.group();
                int height = attrInt(tag, "height");
                if (height <= 0) height = attrInt(tag, "maxHeight");
                if (height <= 0) height = heightFromWidth(attrInt(tag, "width"));
                if (height <= 0) height = heightFromWidth(attrInt(tag, "maxWidth"));
                maxHeight = Math.max(maxHeight, height);
            }
        }

        if (totalReps == 0 && maxHeight <= 0) return base;

        String quality = maxHeight > 0 ? heightLabel(maxHeight) : base.quality;
        long bitrate = bitrateAtMaxHeight > 0 ? bitrateAtMaxHeight : maxBandwidth;
        if (bitrate <= 0) bitrate = base.bitrateBps;
        int variants = videoReps > 0 ? videoReps : totalReps;

        // type="dynamic" is a live MPD: mediaPresentationDuration (when
        // present at all) is a window/availability figure, not a total.
        boolean live = DASH_DYNAMIC.matcher(mpdText).find();
        long size = -1;
        boolean estimated = false;
        double durationSec = dashDurationSec(mpdText);
        if (!live && durationSec > 0 && bitrate > 0) {
            size = Math.round(durationSec * bitrate / 8.0);
            estimated = size > 0;
        }
        return new MediaMeta("DASH", quality, size, estimated, variants, bitrate,
                durationSec, live);
    }

    private static double dashDurationSec(String mpdText) {
        Matcher m = DASH_DURATION.matcher(mpdText);
        if (!m.find()) return 0;
        Matcher iso = ISO8601_DURATION.matcher(m.group(1).trim());
        if (!iso.matches()) return 0;
        double sec = 0;
        if (iso.group(1) != null) sec += parseLong(iso.group(1)) * 86400.0;
        if (iso.group(2) != null) sec += parseLong(iso.group(2)) * 3600.0;
        if (iso.group(3) != null) sec += parseLong(iso.group(3)) * 60.0;
        if (iso.group(4) != null) {
            try {
                sec += Double.parseDouble(iso.group(4));
            } catch (NumberFormatException ignored) {
                // keep the whole-unit part
            }
        }
        return sec;
    }

    private static int attrInt(String tag, String name) {
        long v = attrLong(tag, name);
        return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v;
    }

    private static long attrLong(String tag, String name) {
        Matcher m = Pattern.compile(
                "\\b" + name + "\\s*=\\s*[\"']([0-9]+)[\"']").matcher(tag);
        return m.find() ? parseLong(m.group(1)) : 0;
    }

    // ------------------------------------------------------------- combine

    /** Copy with the given size; non-positive size clears it back to unknown. */
    public MediaMeta withSize(long sizeBytes, boolean estimated) {
        return new MediaMeta(format, quality, sizeBytes, estimated, variantCount,
                bitrateBps, durationSec, live);
    }

    /** Copy with the given duration; non-positive clears it back to unknown. */
    public MediaMeta withDuration(double durationSec) {
        return new MediaMeta(format, quality, sizeBytes, sizeEstimated, variantCount,
                bitrateBps, durationSec, live);
    }

    /** Copy marked live/not: live clears window duration + estimated size. */
    public MediaMeta withLive(boolean live) {
        if (live == this.live) return this;
        return new MediaMeta(format, quality, sizeBytes, sizeEstimated, variantCount,
                bitrateBps, durationSec, live);
    }

    /**
     * Merge {@code other} over this: other's quality/size/variant count/bitrate
     * win when known. Format keeps this one unless this is generic
     * ("Media"/"MP4") and other is more specific.
     */
    public MediaMeta merge(MediaMeta other) {
        if (other == null) return this;
        String mergedFormat = formatSpecificity(other.format) > formatSpecificity(format)
                ? other.format : format;
        String mergedQuality = other.quality != null ? other.quality : quality;
        long mergedSize = other.sizeBytes > 0 ? other.sizeBytes : sizeBytes;
        boolean mergedEstimated = other.sizeBytes > 0 ? other.sizeEstimated : sizeEstimated;
        int mergedVariants = other.variantCount > 0 ? other.variantCount : variantCount;
        long mergedBitrate = other.bitrateBps > 0 ? other.bitrateBps : bitrateBps;
        double mergedDuration = other.durationSec > 0 ? other.durationSec : durationSec;
        // Live wins in a merge: one source proving live (e.g. the variant
        // playlist under a master) must not be undone by a source that
        // simply did not know. Constructor drops window duration/size.
        return new MediaMeta(mergedFormat, mergedQuality, mergedSize, mergedEstimated,
                mergedVariants, mergedBitrate, mergedDuration, live || other.live);
    }

    private static int formatSpecificity(String format) {
        if ("Media".equals(format)) return 0;
        if ("MP4".equals(format)) return 1;
        return 2;
    }

    // ------------------------------------------------------------- display

    /**
     * One-line summary with unknown parts omitted, e.g.
     * "HLS · 1080p · 5 qualities · 2.5 Mbps · ~120 MB".
     */
    public String displayLine() {
        StringBuilder sb = new StringBuilder(format);
        if (live) sb.append(" \u00B7 ").append("LIVE");
        if (quality != null) sb.append(" \u00B7 ").append(quality);
        if (variantCount > 1) sb.append(" \u00B7 ").append(variantCount).append(" qualities");
        // Skip bitrate when quality already says it (audio "128 kbps").
        if (bitrateBps > 0 && !formatBitrate(bitrateBps).equals(quality)) {
            sb.append(" \u00B7 ").append(formatBitrate(bitrateBps));
        }
        if (sizeBytes > 0) {
            sb.append(" \u00B7 ");
            if (sizeEstimated) sb.append('~');
            sb.append(formatSize(sizeBytes));
        }
        return sb.toString();
    }

    /** "12:34" / "1:02:03"; empty when unknown. */
    public static String formatDuration(double durationSec) {
        if (durationSec <= 0) return "";
        long total = Math.round(durationSec);
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long sec = total % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, sec);
        return String.format(Locale.US, "%d:%02d", m, sec);
    }

    static String formatBitrate(long bps) {
        if (bps >= 1_000_000) return trimDecimal(bps / 1_000_000.0) + " Mbps";
        if (bps >= 1_000) return trimDecimal(bps / 1_000.0) + " kbps";
        return bps + " bps";
    }

    /** 1024-based size with one decimal, trailing ".0" trimmed: "512 B", "2.5 MB". */
    public static String formatSize(long bytes) {
        if (bytes <= 0) return "0 B";
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        if (unit == 0) return bytes + " B";
        return trimDecimal(value) + " " + units[unit];
    }

    private static String trimDecimal(double value) {
        String s = String.format(Locale.US, "%.1f", value);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    // -------------------------------------------------------------- helpers

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
