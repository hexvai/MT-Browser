package com.mt.browser;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure (Android-free) logic behind the custom player controls: time formatting,
 * seek math, gesture direction classification, the network auto-retry policy and
 * track/quality list building from plain data. Kept separate from
 * {@link PlayerActivity} so it can be unit tested on the JVM.
 */
final class PlayerControlsLogic {

    private PlayerControlsLogic() {
    }

    // ------------------------------------------------------------------ time

    /** "0:07", "12:34", "1:02:03"; unknown/negative renders as "--:--". */
    static String formatTime(long ms) {
        if (ms < 0) {
            return "--:--";
        }
        long totalSeconds = ms / 1000;
        long seconds = totalSeconds % 60;
        long minutes = (totalSeconds / 60) % 60;
        long hours = totalSeconds / 3600;
        if (hours > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.US, "%d:%02d", minutes, seconds);
    }

    /** Signed delta for seek previews: "+0:45" / "-1:05". */
    static String formatSignedDelta(long deltaMs) {
        return (deltaMs < 0 ? "-" : "+") + formatTime(Math.abs(deltaMs));
    }

    // ------------------------------------------------------------------ seek

    /** Clamps a seek target into [0, duration]; unknown duration only floors at 0. */
    static long clampSeekTarget(long targetMs, long durationMs) {
        long clamped = Math.max(0, targetMs);
        if (durationMs > 0) {
            clamped = Math.min(clamped, durationMs);
        }
        return clamped;
    }

    /** Target for a +/- step seek (double-tap / rewind / forward buttons). */
    static long stepSeekTarget(long positionMs, long deltaMs, long durationMs) {
        return clampSeekTarget(positionMs + deltaMs, durationMs);
    }

    /**
     * Target for a horizontal swipe seek. A full-width swipe spans the whole
     * duration for short clips and at most {@link #MAX_SWIPE_SEEK_SPAN_MS} for
     * long ones, so scrubbing a two-hour movie stays controllable.
     */
    static final long MAX_SWIPE_SEEK_SPAN_MS = 180_000L;

    static long horizontalSeekTarget(long startPositionMs, float dxPx, float widthPx,
                                     long durationMs) {
        if (widthPx <= 0 || durationMs <= 0) {
            return clampSeekTarget(startPositionMs, durationMs);
        }
        long span = Math.min(durationMs, MAX_SWIPE_SEEK_SPAN_MS);
        long delta = Math.round((dxPx / widthPx) * span);
        return clampSeekTarget(startPositionMs + delta, durationMs);
    }

    /** Seek bar position (0..max) for a playback position; 0 when duration unknown. */
    static int seekBarProgress(long positionMs, long durationMs, int max) {
        if (durationMs <= 0 || max <= 0) {
            return 0;
        }
        long clamped = clampSeekTarget(positionMs, durationMs);
        return (int) Math.round((double) clamped / durationMs * max);
    }

    /** Playback position for a seek bar value (0..max). */
    static long seekBarPosition(int progress, int max, long durationMs) {
        if (durationMs <= 0 || max <= 0) {
            return 0;
        }
        int clamped = Math.max(0, Math.min(progress, max));
        return Math.round((double) clamped / max * durationMs);
    }

    // --------------------------------------------------------------- gestures

    enum GestureDirection {NONE, HORIZONTAL, VERTICAL}

    /**
     * Direction lock classification for a swipe in progress. A direction only
     * wins once the finger has moved past {@code thresholdPx} and that axis
     * dominates the other by 1.5x; diagonal movement stays NONE so the caller
     * keeps waiting instead of committing to the wrong gesture.
     */
    static GestureDirection classifyGesture(float dxPx, float dyPx, float thresholdPx) {
        float ax = Math.abs(dxPx);
        float ay = Math.abs(dyPx);
        if (Math.max(ax, ay) < thresholdPx) {
            return GestureDirection.NONE;
        }
        if (ax >= ay * 1.5f) {
            return GestureDirection.HORIZONTAL;
        }
        if (ay >= ax * 1.5f) {
            return GestureDirection.VERTICAL;
        }
        return GestureDirection.NONE;
    }

    // ------------------------------------------------------------------ speed

    static final float[] SPEED_OPTIONS = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f};

    /** "0.5x", "1x", "1.25x" — trailing zeros trimmed. */
    static String formatSpeed(float speed) {
        if (speed == Math.round(speed)) {
            return Math.round(speed) + "x";
        }
        String text = String.format(Locale.US, "%.2f", speed);
        if (text.endsWith("0")) {
            text = text.substring(0, text.length() - 1);
        }
        return text + "x";
    }

    /** Index of the speed option closest to {@code speed} (for the sheet tick). */
    static int nearestSpeedIndex(float speed) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < SPEED_OPTIONS.length; i++) {
            float diff = Math.abs(SPEED_OPTIONS[i] - speed);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    // ----------------------------------------------------------------- aspect

    /** Aspect modes in cycle order; values mirror AspectRatioFrameLayout resize modes. */
    static final int ASPECT_FIT = 0;
    static final int ASPECT_FILL = 3;
    static final int ASPECT_ZOOM = 4;

    static int nextAspectMode(int current) {
        if (current == ASPECT_FIT) {
            return ASPECT_FILL;
        }
        if (current == ASPECT_FILL) {
            return ASPECT_ZOOM;
        }
        return ASPECT_FIT;
    }

    // ------------------------------------------------------------ retry policy

    /*
     * Network auto-retry policy (error codes are PlaybackException constants,
     * duplicated as ints so this class stays Android/Media3-free):
     *
     * Retryable: IO_UNSPECIFIED (2000), IO_NETWORK_CONNECTION_FAILED (2001),
     * IO_NETWORK_CONNECTION_TIMEOUT (2002) and TIMEOUT (1003) — transient
     * connectivity loss. IO_BAD_HTTP_STATUS (2004) is retryable only for
     * transient server statuses: 408, 429 and 5xx. 401/403/406 are handled by
     * the header-profile fallback first and 404/410 are permanent, so those
     * never auto-retry. DRM (6xxx), parsing/format (3xxx), decoder/renderer
     * (4xxx/5xxx) and everything else never auto-retry.
     *
     * At most MAX_AUTO_RETRIES retries with 1s/2s/4s backoff; the counter is
     * reset by the caller once playback is READY and the position has moved
     * past where it failed, or on manual retry.
     */
    static final int MAX_AUTO_RETRIES = 3;

    static boolean isRetryableError(int errorCode, int httpStatus) {
        switch (errorCode) {
            case 1003: // ERROR_CODE_TIMEOUT
            case 2000: // ERROR_CODE_IO_UNSPECIFIED
            case 2001: // ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
            case 2002: // ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                return true;
            case 2004: // ERROR_CODE_IO_BAD_HTTP_STATUS
                return httpStatus == 408 || httpStatus == 429
                        || (httpStatus >= 500 && httpStatus <= 599);
            default:
                return false;
        }
    }

    /** Whether another auto-retry is allowed after {@code retriesAlreadyDone}. */
    static boolean shouldAutoRetry(int errorCode, int httpStatus, int retriesAlreadyDone) {
        return retriesAlreadyDone < MAX_AUTO_RETRIES
                && isRetryableError(errorCode, httpStatus);
    }

    /** Backoff before retry number {@code retryIndex} (0-based): 1s, 2s, 4s. */
    static long retryBackoffMs(int retryIndex) {
        int clamped = Math.max(0, Math.min(retryIndex, MAX_AUTO_RETRIES - 1));
        return 1000L << clamped;
    }

    // ------------------------------------------------------------ track lists

    /** Plain-data snapshot of one video track (no Media3 types). */
    static final class VideoTrackInfo {
        final int groupIndex;
        final int trackIndex;
        final int width;
        final int height;
        final int bitrate;
        final boolean supported;
        final boolean selected;

        VideoTrackInfo(int groupIndex, int trackIndex, int width, int height,
                       int bitrate, boolean supported, boolean selected) {
            this.groupIndex = groupIndex;
            this.trackIndex = trackIndex;
            this.width = width;
            this.height = height;
            this.bitrate = bitrate;
            this.supported = supported;
            this.selected = selected;
        }

        /** Shorter side, so 1920x1080 and 1080x1920 both read as 1080p. */
        int qualityDimension() {
            if (width <= 0) {
                return height;
            }
            if (height <= 0) {
                return width;
            }
            return Math.min(width, height);
        }
    }

    /** One quality sheet row: a deduped resolution plus its representative track. */
    static final class QualityOption {
        final int dimension;
        final String label;
        final VideoTrackInfo representative;

        QualityOption(VideoTrackInfo representative) {
            this.representative = representative;
            this.dimension = representative.qualityDimension();
            this.label = dimension > 0 ? dimension + "p" : "Unknown";
        }
    }

    /**
     * Builds the quality list from the player's actual video tracks: supported
     * tracks only, deduped by resolution (highest bitrate wins as the
     * representative), sorted highest first.
     */
    static List<QualityOption> buildQualityOptions(List<VideoTrackInfo> tracks) {
        Map<Integer, VideoTrackInfo> byDimension = new LinkedHashMap<>();
        if (tracks != null) {
            for (VideoTrackInfo track : tracks) {
                if (track == null || !track.supported || track.qualityDimension() <= 0) {
                    continue;
                }
                VideoTrackInfo existing = byDimension.get(track.qualityDimension());
                if (existing == null || track.bitrate > existing.bitrate) {
                    byDimension.put(track.qualityDimension(), track);
                }
            }
        }
        List<QualityOption> options = new ArrayList<>();
        for (VideoTrackInfo track : byDimension.values()) {
            options.add(new QualityOption(track));
        }
        options.sort(Comparator.comparingInt((QualityOption o) -> o.dimension).reversed());
        return options;
    }

    /** "1080p · 5.2 Mbps" / "720p" sublabel for a quality row. */
    static String qualityDetail(VideoTrackInfo track) {
        StringBuilder sb = new StringBuilder();
        if (track.width > 0 && track.height > 0) {
            sb.append(track.width).append('x').append(track.height);
        }
        if (track.bitrate > 0) {
            if (sb.length() > 0) {
                sb.append(" \u00B7 ");
            }
            sb.append(formatBitrate(track.bitrate));
        }
        return sb.toString();
    }

    static String formatBitrate(int bitrate) {
        if (bitrate <= 0) {
            return "";
        }
        if (bitrate >= 1_000_000) {
            return String.format(Locale.US, "%.1f Mbps", bitrate / 1_000_000f);
        }
        return Math.round(bitrate / 1000f) + " kbps";
    }

    /** Plain-data snapshot of one audio or subtitle track. */
    static final class TrackInfo {
        final int groupIndex;
        final int trackIndex;
        final String language;
        final String label;
        final int channelCount;
        final int bitrate;
        final boolean supported;
        final boolean selected;

        TrackInfo(int groupIndex, int trackIndex, String language, String label,
                  int channelCount, int bitrate, boolean supported, boolean selected) {
            this.groupIndex = groupIndex;
            this.trackIndex = trackIndex;
            this.language = language;
            this.label = label;
            this.channelCount = channelCount;
            this.bitrate = bitrate;
            this.supported = supported;
            this.selected = selected;
        }
    }

    /**
     * Human label for an audio/subtitle track: explicit label first, then the
     * language display name, then a numbered fallback ("Audio 2"). Channel
     * layout / bitrate are appended as detail when known.
     */
    static String trackLabel(TrackInfo track, String fallbackPrefix, int positionInList) {
        String base = null;
        if (track.label != null && !track.label.trim().isEmpty()) {
            base = track.label.trim();
        } else if (track.language != null && !track.language.trim().isEmpty()
                && !"und".equalsIgnoreCase(track.language.trim())) {
            String display = new Locale(track.language.trim()).getDisplayLanguage(Locale.ENGLISH);
            base = display != null && !display.isEmpty()
                    ? display : track.language.trim().toUpperCase(Locale.ROOT);
        }
        if (base == null) {
            base = fallbackPrefix + " " + (positionInList + 1);
        }
        StringBuilder detail = new StringBuilder();
        if (track.channelCount > 0) {
            detail.append(channelLabel(track.channelCount));
        }
        if (track.bitrate > 0) {
            if (detail.length() > 0) {
                detail.append(" \u00B7 ");
            }
            detail.append(formatBitrate(track.bitrate));
        }
        return detail.length() > 0 ? base + " \u00B7 " + detail : base;
    }

    static String channelLabel(int channelCount) {
        switch (channelCount) {
            case 1:
                return "Mono";
            case 2:
                return "Stereo";
            case 6:
                return "5.1";
            case 8:
                return "7.1";
            default:
                return channelCount + " ch";
        }
    }
}
