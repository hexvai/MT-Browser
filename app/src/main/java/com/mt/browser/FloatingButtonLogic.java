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
