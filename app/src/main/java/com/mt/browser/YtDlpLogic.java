package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure helpers for the yt-dlp "Get video" feature: format grouping into a
 * quality list, Netscape cookie-file generation for one site, and header
 * sanitising. No Android or library types here so it stays unit-testable.
 */
final class YtDlpLogic {

    private YtDlpLogic() {
    }

    /** One raw format as reported by yt-dlp (subset of fields we use). */
    static final class RawFormat {
        final String formatId;
        final String ext;
        final String vcodec;
        final String acodec;
        final int width;
        final int height;
        final int fps;
        final int tbrKbps;
        final int abrKbps;
        final long fileSize;
        final long fileSizeApprox;
        /** True when served via a manifest (HLS/DASH): download is a TS. */
        final boolean manifest;

        RawFormat(@Nullable String formatId, @Nullable String ext,
                  @Nullable String vcodec, @Nullable String acodec,
                  int width, int height, int fps, int tbrKbps, int abrKbps,
                  long fileSize, long fileSizeApprox) {
            this.formatId = formatId;
            this.ext = ext;
            this.vcodec = vcodec;
            this.acodec = acodec;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.tbrKbps = tbrKbps;
            this.abrKbps = abrKbps;
            this.fileSize = fileSize;
            this.fileSizeApprox = fileSizeApprox;
            this.manifest = false;
        }

        RawFormat(@Nullable String formatId, @Nullable String ext,
                  @Nullable String vcodec, @Nullable String acodec,
                  int width, int height, int fps, int tbrKbps, int abrKbps,
                  long fileSize, long fileSizeApprox, boolean manifest) {
            this.formatId = formatId;
            this.ext = ext;
            this.vcodec = vcodec;
            this.acodec = acodec;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.tbrKbps = tbrKbps;
            this.abrKbps = abrKbps;
            this.fileSize = fileSize;
            this.fileSizeApprox = fileSizeApprox;
            this.manifest = manifest;
        }

        boolean isAvc() {
            return vcodec != null && vcodec.toLowerCase(Locale.ROOT).startsWith("avc");
        }

        /** AAC audio in an M4A container: the only audio MediaMuxer merges. */
        boolean isM4aAudio() {
            String a = acodec == null ? "" : acodec.toLowerCase(Locale.ROOT);
            String e = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
            return (a.startsWith("mp4a") || a.startsWith("aac"))
                    && ("m4a".equals(e) || "mp4".equals(e));
        }

        boolean hasVideo() {
            return vcodec != null && !vcodec.isEmpty() && !"none".equalsIgnoreCase(vcodec);
        }

        boolean hasAudio() {
            return acodec != null && !acodec.isEmpty() && !"none".equalsIgnoreCase(acodec);
        }

        long size() {
            return fileSize > 0 ? fileSize : Math.max(0, fileSizeApprox);
        }
    }

    /** One row in the quality sheet. */
    static final class Option {
        final String label;
        /** yt-dlp -f selector. */
        final String selector;
        final boolean audioOnly;
        /** Approximate total bytes (video + merged audio), 0 when unknown. */
        final long approxBytes;
        final int height;

        Option(@NonNull String label, @NonNull String selector, boolean audioOnly,
               long approxBytes, int height) {
            this.label = label;
            this.selector = selector;
            this.audioOnly = audioOnly;
            this.approxBytes = approxBytes;
            this.height = height;
        }
    }

    /**
     * Groups raw formats into a short quality list without ffmpeg: merging
     * separate video+audio is done with Android MediaMuxer, which only
     * accepts H.264 (avc1) video + AAC/M4A audio into MP4. So video-only
     * formats are shown only when avc1 and an M4A audio format exists, and
     * their selector is {@code videoId|audioId} (two downloads, then mux).
     * Already-combined formats need no merge and are always shown (HLS
     * combined downloads arrive as TS and are remuxed when avc+aac, else
     * saved as .ts). Audio-only prefers M4A; non-M4A audio is hidden when
     * M4A exists, otherwise shown and saved in its own container (.opus).
     * Storyboards are dropped. No usable formats: single "Best" option.
     */
    @NonNull
    static List<Option> buildOptions(@Nullable List<RawFormat> formats) {
        List<Option> out = new ArrayList<>();
        if (formats == null || formats.isEmpty()) {
            out.add(new Option("Best quality", "best", false, 0, 0));
            return out;
        }
        RawFormat bestM4a = null;
        boolean anyM4a = false;
        for (RawFormat f : formats) {
            if (!f.hasVideo() && f.hasAudio() && f.isM4aAudio()) {
                anyM4a = true;
                if (bestM4a == null || f.abrKbps > bestM4a.abrKbps) {
                    bestM4a = f;
                }
            }
        }
        boolean hiddenVideoOnly = false;
        Map<String, RawFormat> videoByKey = new LinkedHashMap<>();
        Map<String, RawFormat> audioByKey = new LinkedHashMap<>();
        for (RawFormat f : formats) {
            if (f.formatId == null || f.formatId.isEmpty()) {
                continue;
            }
            String ext = f.ext == null ? "" : f.ext.toLowerCase(Locale.ROOT);
            if ("mhtml".equals(ext)) {
                continue; // storyboard
            }
            if (f.hasVideo()) {
                if (f.height <= 0 && !f.hasAudio()) {
                    continue;
                }
                if (!f.hasAudio() && !(f.isAvc() && bestM4a != null)) {
                    hiddenVideoOnly = true;
                    continue; // cannot merge on device without ffmpeg
                }
                String key = f.height + "|" + fpsBucket(f.fps)
                        + "|" + (f.hasAudio() ? "av" : "v");
                RawFormat prev = videoByKey.get(key);
                if (prev == null || preferVideo(f, prev)) {
                    videoByKey.put(key, f);
                }
            } else if (f.hasAudio()) {
                if (anyM4a && !f.isM4aAudio()) {
                    continue;
                }
                String key = ext + "|" + abrBucket(f.abrKbps);
                RawFormat prev = audioByKey.get(key);
                if (prev == null || f.abrKbps > prev.abrKbps) {
                    audioByKey.put(key, f);
                }
            }
        }
        List<RawFormat> videos = new ArrayList<>(videoByKey.values());
        videos.sort(Comparator.comparingInt((RawFormat f) -> f.height).reversed()
                .thenComparing(Comparator.comparingInt((RawFormat f) -> f.fps).reversed())
                .thenComparing(Comparator.comparingInt((RawFormat f) -> f.tbrKbps).reversed()));
        for (RawFormat f : videos) {
            boolean merge = !f.hasAudio();
            String selector = merge
                    ? f.formatId + "|" + bestM4a.formatId
                    : f.formatId;
            long approx = f.size() + (merge ? bestM4a.size() : 0);
            StringBuilder label = new StringBuilder();
            if (f.height > 0) {
                label.append(f.height).append('p');
            } else {
                label.append("Video");
            }
            if (f.fps > 30) {
                label.append(f.fps);
            }
            label.append(" \u2022 MP4");
            if (approx > 0) {
                label.append(" \u2022 ~").append(formatBytes(approx));
            }
            out.add(new Option(label.toString(), selector, false, approx, f.height));
            if (out.size() >= 24) {
                break;
            }
        }
        List<RawFormat> audios = new ArrayList<>(audioByKey.values());
        audios.sort(Comparator.comparingInt((RawFormat f) -> f.abrKbps).reversed());
        for (RawFormat f : audios) {
            StringBuilder label = new StringBuilder("Audio only");
            if (f.ext != null && !f.ext.isEmpty()) {
                label.append(" \u2022 ").append(f.ext.toUpperCase(Locale.ROOT));
            }
            if (f.abrKbps > 0) {
                label.append(" \u2022 ").append(f.abrKbps).append(" kbps");
            }
            if (f.size() > 0) {
                label.append(" \u2022 ~").append(formatBytes(f.size()));
            }
            out.add(new Option(label.toString(), f.formatId, true, f.size(), 0));
            if (out.size() >= 32) {
                break;
            }
        }
        if (hiddenVideoOnly && !videos.isEmpty()) {
            // Social sites often only offer non-avc1 video-only plus a
            // combined format: "best" lets yt-dlp pick a combined file
            // saved as-is, no merge needed.
            out.add(new Option("Best quality (auto)", "best", false, 0, 0));
        }
        if (out.isEmpty()) {
            out.add(new Option("Best quality", "best", false, 0, 0));
        }
        return out;
    }

    /** Same height/fps: avc1 beats other codecs, then higher bitrate. */
    private static boolean preferVideo(@NonNull RawFormat f, @NonNull RawFormat prev) {
        if (f.isAvc() != prev.isAvc()) {
            return f.isAvc();
        }
        return f.tbrKbps > prev.tbrKbps;
    }

    private static int fpsBucket(int fps) {
        return fps > 30 ? 60 : 30;
    }

    private static int abrBucket(int abr) {
        if (abr <= 0) {
            return 0;
        }
        if (abr <= 64) {
            return 64;
        }
        if (abr <= 128) {
            return 128;
        }
        if (abr <= 192) {
            return 192;
        }
        return 320;
    }

    @NonNull
    static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.US, "%.0f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(Locale.US, mb < 10 ? "%.1f MB" : "%.0f MB", mb);
        }
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    /**
     * Builds a Netscape cookie file containing only the cookies the WebView
     * reported for {@code pageUrl} (a {@code name=value; name2=value2} header
     * string). CookieManager does not expose per-cookie attributes (domain,
     * path, expiry), so the domain is derived from the page host; see
     * {@link #cookieFileContent}. Returns null when nothing usable.
     */
    @Nullable
    static String netscapeCookies(@Nullable String pageUrl,
                                  @Nullable String cookieHeader) {
        if (pageUrl == null || cookieHeader == null || cookieHeader.trim().isEmpty()) {
            return null;
        }
        String host;
        boolean secure;
        try {
            URI uri = new URI(pageUrl);
            host = uri.getHost();
            secure = "https".equalsIgnoreCase(uri.getScheme());
        } catch (Exception e) {
            return null;
        }
        if (host == null || host.isEmpty()) {
            return null;
        }
        // Session cookies have no known expiry; one year out is sane and
        // keeps yt-dlp from treating them as already expired.
        long expiry = System.currentTimeMillis() / 1000L + 365L * 24 * 3600;
        return cookieFileContent(host, cookieHeader, secure, expiry);
    }

    /**
     * Pure Netscape cookie-file content for one site.
     *
     * <p>Format: first line {@code # Netscape HTTP Cookie File}, then one
     * cookie per line, seven fields separated by real tabs: domain,
     * includeSubdomains, path, secure, expiry, name, value.
     *
     * <p>Domain choice: WebView returns cookies for the page URL without
     * saying which domain set them (e.g. an m.youtube.com page receives
     * .youtube.com cookies), and yt-dlp may request sibling hosts
     * (www.youtube.com). So each cookie is written twice when the page host
     * is a subdomain: host-only ({@code m.youtube.com}, FALSE) and
     * registrable-domain ({@code .youtube.com}, TRUE). The leading dot and
     * the TRUE/FALSE flag always match, as the format requires. For an apex
     * host only the {@code .domain}/TRUE form is written; IPs and
     * single-label hosts get host-only/FALSE only.
     */
    @Nullable
    static String cookieFileContent(@Nullable String host,
                                    @Nullable String cookieHeader,
                                    boolean secure, long expiryEpochSeconds) {
        if (host == null || host.trim().isEmpty()
                || cookieHeader == null || cookieHeader.trim().isEmpty()) {
            return null;
        }
        host = host.trim().toLowerCase(Locale.US);
        if (host.startsWith(".")) {
            host = host.substring(1);
        }
        if (host.isEmpty() || containsControl(host)) {
            return null;
        }
        String registrable = PublicSuffix.registrableDomain(host);
        // IPs / localhost / single labels come back unchanged and must stay
        // host-only; a dotted registrable domain gets the .domain/TRUE form.
        boolean domainForm = registrable != null && registrable.indexOf('.') > 0
                && !registrable.matches("[0-9.]+");
        boolean apexOrIp = !domainForm || registrable.equals(host);
        StringBuilder out = new StringBuilder("# Netscape HTTP Cookie File\n");
        boolean any = false;
        for (String pair : cookieHeader.split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if (name.isEmpty() || containsControl(name) || containsControl(value)) {
                continue;
            }
            if (!apexOrIp) {
                appendCookie(out, host, false, secure, expiryEpochSeconds, name, value);
            }
            if (domainForm) {
                appendCookie(out, "." + registrable, true, secure,
                        expiryEpochSeconds, name, value);
            } else {
                appendCookie(out, host, false, secure, expiryEpochSeconds, name, value);
            }
            any = true;
        }
        return any ? out.toString() : null;
    }

    private static void appendCookie(@NonNull StringBuilder out,
                                     @NonNull String domain, boolean includeSubdomains,
                                     boolean secure, long expiry,
                                     @NonNull String name, @NonNull String value) {
        out.append(domain).append('\t')
                .append(includeSubdomains ? "TRUE" : "FALSE").append('\t')
                .append('/').append('\t')
                .append(secure ? "TRUE" : "FALSE").append('\t')
                .append(expiry).append('\t')
                .append(name).append('\t')
                .append(value).append('\n');
    }

    /**
     * Removes anything cookie-shaped from an error message before it is
     * shown or logged: yt-dlp stderr can echo request headers. Cookie
     * contents must never reach the UI or logcat.
     */
    @NonNull
    /**
     * True when a yt-dlp failure looks like an expired signed URL (the
     * saved info JSON went stale): HTTP 403/410, Forbidden/Gone, or an
     * explicit expired/signature message. Used to re-extract once.
     */
    static boolean isExpiredLinkError(@Nullable String message) {
        if (message == null) {
            return false;
        }
        String m = message.toLowerCase(Locale.US);
        return m.contains("http error 403") || m.contains("http error 410")
                || m.contains("403 forbidden") || m.contains("410 gone")
                || m.contains("forbidden") || m.contains("expired")
                || m.contains("signature") || m.contains("url has expired")
                || m.contains("no longer valid")
                || m.matches("(?s).*\\b403\\b.*")
                || m.matches("(?s).*\\b410\\b.*");
    }

    /** True when yt-dlp says the video needs a logged-in session. */
    static boolean isLoginRequiredError(@Nullable String message) {
        if (message == null) {
            return false;
        }
        String m = message.toLowerCase(Locale.US);
        return m.contains("login required") || m.contains("log in")
                || m.contains("sign in") || m.contains("login_required")
                || m.contains("--cookies")
                || m.contains("cookies") && (m.contains("required")
                        || m.contains("needed") || m.contains("pass"))
                || m.contains("private video")
                || m.contains("members-only") || m.contains("members only")
                || m.contains("age-restricted") || m.contains("confirm your age")
                || m.contains("this content isn't available")
                || m.contains("requested content is not available");
    }

    static String scrubForDisplay(@Nullable String message) {
        if (message == null) {
            return "";
        }
        String scrubbed = message
                .replaceAll("(?i)(--cookies\\s+)\\S+", "$1[redacted]")
                .replaceAll("(?i)(\\bcookies?\\s*[:=]\\s*).*", "$1[redacted]")
                .replaceAll("(?i)(\\bset-cookie\\s*:\\s*).*", "$1[redacted]");
        return scrubbed;
    }

    private static boolean containsControl(@NonNull String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= ' ' || c == ';') {
                return true;
            }
        }
        return false;
    }

    /** Strips CR/LF and other controls so a UA can never break argv/headers. */
    @Nullable
    static String cleanUserAgent(@Nullable String ua) {
        if (ua == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(ua.length());
        for (int i = 0; i < ua.length(); i++) {
            char c = ua.charAt(i);
            if (c == '\r' || c == '\n') {
                break; // anything after a line break is header injection
            }
            if (c >= ' ' && c != 0x7f) {
                out.append(c);
            }
        }
        String cleaned = out.toString().trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    /** True for http(s) page URLs "Get video" can run on. */
    static boolean isSupportedPage(@Nullable String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }
}
