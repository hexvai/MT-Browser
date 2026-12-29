package com.mt.browser;

import androidx.annotation.Nullable;

import java.net.URI;
import java.util.Locale;

/**
 * Pure mode decision for the one floating button (bottom-right), which
 * replaces the old always-visible media-sniffer icon.
 *
 * <ul>
 *   <li>{@link Mode#SNIFFER}: normal sites where MediaSniffer captured
 *       playable media — media icon + count badge, tap opens the media list.</li>
 *   <li>{@link Mode#GET_VIDEO}: YouTube video pages (always, even when the
 *       sniffer captured something), and other pages with a {@code <video>}
 *       element where the sniffer found nothing after a grace period —
 *       download icon, no badge, tap runs Get video.</li>
 *   <li>{@link Mode#HIDDEN}: everything else, fullscreen video, and while
 *       the keyboard is open.</li>
 * </ul>
 */
final class FloatingButtonLogic {

    enum Mode {HIDDEN, SNIFFER, GET_VIDEO}

    /** Grace period for the sniffer before offering Get video elsewhere. */
    static final long SNIFFER_GRACE_MS = 3000L;

    private FloatingButtonLogic() {
    }

    static Mode decide(@Nullable String url, boolean startPage, boolean enabled,
                       int snifferCount, boolean hasVideoElement,
                       long videoSeenElapsedMs,
                       boolean fullscreen, boolean keyboardOpen) {
        if (!enabled || startPage || fullscreen || keyboardOpen || url == null) {
            return Mode.HIDDEN;
        }
        if (isYouTubeHost(hostOf(url))) {
            return isYouTubeVideoPage(url) ? Mode.GET_VIDEO : Mode.HIDDEN;
        }
        if (isSocialHost(hostOf(url))) {
            if (isSocialVideoPage(url)) {
                return Mode.GET_VIDEO;
            }
            // Feed: Get video resolves the on-screen video's permalink;
            // never send the feed URL itself to yt-dlp.
            return isSocialFeedPage(url) && hasVideoElement
                    ? Mode.GET_VIDEO : Mode.HIDDEN;
        }
        if (snifferCount > 0) {
            return Mode.SNIFFER;
        }
        if (hasVideoElement && videoSeenElapsedMs >= SNIFFER_GRACE_MS) {
            return Mode.GET_VIDEO;
        }
        return Mode.HIDDEN;
    }

    static boolean isYouTubeHost(@Nullable String host) {
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.US);
        return host.equals("youtube.com") || host.endsWith(".youtube.com")
                || host.equals("youtu.be") || host.endsWith(".youtu.be");
    }

    /** Video pages only: /watch, /shorts/&lt;id&gt;, /live/&lt;id&gt;, youtu.be/&lt;id&gt;. */
    static boolean isYouTubeVideoPage(@Nullable String url) {
        if (url == null) {
            return false;
        }
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            if (!isYouTubeHost(host)) {
                return false;
            }
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (host.toLowerCase(Locale.US).endsWith("youtu.be")) {
                return path.length() > 1; // /<id>
            }
            if (path.equals("/watch")) {
                return true;
            }
            return (path.startsWith("/shorts/") && path.length() > "/shorts/".length())
                    || (path.startsWith("/live/") && path.length() > "/live/".length());
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isSocialHost(@Nullable String host) {
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.US);
        return host.equals("tiktok.com") || host.endsWith(".tiktok.com")
                || host.equals("facebook.com") || host.endsWith(".facebook.com")
                || host.equals("fb.watch") || host.endsWith(".fb.watch")
                || host.equals("instagram.com") || host.endsWith(".instagram.com")
                || host.equals("x.com") || host.endsWith(".x.com")
                || host.equals("twitter.com") || host.endsWith(".twitter.com")
                || host.equals("vimeo.com") || host.endsWith(".vimeo.com")
                || host.equals("dailymotion.com")
                || host.endsWith(".dailymotion.com")
                || host.equals("dai.ly");
    }

    /** Permalink/video pages on social sites (not feeds or profiles). */
    static boolean isSocialVideoPage(@Nullable String url) {
        URI uri = parse(url);
        if (uri == null || !isSocialHost(uri.getHost())) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.US);
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (host.endsWith("tiktok.com")) {
            return path.matches("/@[^/]+/video/\\d+.*")
                    || host.startsWith("vm.") || host.startsWith("vt.")
                    || path.startsWith("/t/");
        }
        if (host.endsWith("fb.watch")) {
            return path.length() > 1;
        }
        if (host.endsWith("facebook.com")) {
            return path.startsWith("/watch") || path.startsWith("/reel/")
                    || path.contains("/videos/")
                    || path.equals("/video.php");
        }
        if (host.endsWith("instagram.com")) {
            return path.startsWith("/reel/") || path.startsWith("/p/")
                    || path.startsWith("/tv/");
        }
        if (host.endsWith("x.com") || host.endsWith("twitter.com")) {
            return path.matches("/[^/]+/status/\\d+.*")
                    || path.startsWith("/i/status/");
        }
        if (host.endsWith("vimeo.com")) {
            return path.matches("/\\d+.*")
                    || path.startsWith("/video/");
        }
        if (host.endsWith("dailymotion.com")) {
            return path.startsWith("/video/");
        }
        if (host.equals("dai.ly")) {
            return path.length() > 1;
        }
        return false;
    }

    /** Feed/home surfaces where the on-screen video must be resolved. */
    static boolean isSocialFeedPage(@Nullable String url) {
        URI uri = parse(url);
        if (uri == null || !isSocialHost(uri.getHost())
                || isSocialVideoPage(url)) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.US);
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (host.endsWith("tiktok.com")) {
            return path.equals("/") || path.startsWith("/foryou")
                    || path.startsWith("/following") || path.startsWith("/live");
        }
        if (host.endsWith("facebook.com")) {
            return path.equals("/") || path.startsWith("/feed")
                    || path.startsWith("/reels");
        }
        if (host.endsWith("instagram.com")) {
            return path.equals("/") || path.startsWith("/explore")
                    || path.startsWith("/reels");
        }
        if (host.endsWith("x.com") || host.endsWith("twitter.com")) {
            return path.equals("/") || path.startsWith("/home")
                    || path.startsWith("/explore");
        }
        if (host.endsWith("vimeo.com") || host.endsWith("dailymotion.com")) {
            return path.equals("/") || path.startsWith("/home");
        }
        return false;
    }

    @Nullable
    private static URI parse(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            return new URI(url);
        } catch (Exception e) {
            return null;
        }
    }

    @Nullable
    private static String hostOf(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            return new URI(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }
}
