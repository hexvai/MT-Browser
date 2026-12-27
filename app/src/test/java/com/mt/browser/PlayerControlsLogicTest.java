package com.mt.browser;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Plain JVM tests for {@link PlayerControlsLogic}; no Android dependencies. */
public class PlayerControlsLogicTest {

    // -------------------------------------------------------------- formatTime

    @Test
    public void formatTime_minutesAndSeconds() {
        assertEquals("0:00", PlayerControlsLogic.formatTime(0));
        assertEquals("0:07", PlayerControlsLogic.formatTime(7_000));
        assertEquals("12:34", PlayerControlsLogic.formatTime(754_000));
        assertEquals("59:59", PlayerControlsLogic.formatTime(3_599_000));
    }

    @Test
    public void formatTime_hours() {
        assertEquals("1:00:00", PlayerControlsLogic.formatTime(3_600_000));
        assertEquals("1:02:03", PlayerControlsLogic.formatTime(3_723_000));
        assertEquals("10:00:00", PlayerControlsLogic.formatTime(36_000_000));
    }

    @Test
    public void formatTime_unknown() {
        assertEquals("--:--", PlayerControlsLogic.formatTime(-1));
        assertEquals("--:--", PlayerControlsLogic.formatTime(Long.MIN_VALUE + 1));
    }

    @Test
    public void formatSignedDelta() {
        assertEquals("+0:45", PlayerControlsLogic.formatSignedDelta(45_000));
        assertEquals("-1:05", PlayerControlsLogic.formatSignedDelta(-65_000));
        assertEquals("+0:00", PlayerControlsLogic.formatSignedDelta(0));
    }

    // -------------------------------------------------------------------- seek

    @Test
    public void clampSeekTarget() {
        assertEquals(0, PlayerControlsLogic.clampSeekTarget(-5_000, 60_000));
        assertEquals(60_000, PlayerControlsLogic.clampSeekTarget(90_000, 60_000));
        assertEquals(30_000, PlayerControlsLogic.clampSeekTarget(30_000, 60_000));
        // Unknown duration only floors at zero.
        assertEquals(90_000, PlayerControlsLogic.clampSeekTarget(90_000, -1));
        assertEquals(0, PlayerControlsLogic.clampSeekTarget(-1, -1));
    }

    @Test
    public void stepSeekTarget() {
        assertEquals(40_000, PlayerControlsLogic.stepSeekTarget(30_000, 10_000, 120_000));
        assertEquals(0, PlayerControlsLogic.stepSeekTarget(5_000, -10_000, 120_000));
        assertEquals(120_000,
                PlayerControlsLogic.stepSeekTarget(115_000, 10_000, 120_000));
    }

    @Test
    public void horizontalSeekTarget_shortClipSpansDuration() {
        // 60s clip, half-width swipe = +30s.
        assertEquals(40_000,
                PlayerControlsLogic.horizontalSeekTarget(10_000, 500, 1000, 60_000));
        assertEquals(0,
                PlayerControlsLogic.horizontalSeekTarget(10_000, -500, 1000, 60_000));
    }

    @Test
    public void horizontalSeekTarget_longMovieSpanCapped() {
        // 2h movie: full width is capped at 180s, so half width = +90s.
        long twoHours = 7_200_000;
        assertEquals(1_000_000 + 90_000, PlayerControlsLogic.horizontalSeekTarget(
                1_000_000, 500, 1000, twoHours));
        assertEquals(1_000_000 - 180_000, PlayerControlsLogic.horizontalSeekTarget(
                1_000_000, -1000, 1000, twoHours));
    }

    @Test
    public void horizontalSeekTarget_clampsAndGuards() {
        assertEquals(60_000,
                PlayerControlsLogic.horizontalSeekTarget(55_000, 1000, 1000, 60_000));
        assertEquals(10_000,
                PlayerControlsLogic.horizontalSeekTarget(10_000, 500, 0, 60_000));
        assertEquals(10_000,
                PlayerControlsLogic.horizontalSeekTarget(10_000, 500, 1000, -1));
    }

    @Test
    public void seekBarRoundTrip() {
        assertEquals(500, PlayerControlsLogic.seekBarProgress(30_000, 60_000, 1000));
        assertEquals(0, PlayerControlsLogic.seekBarProgress(30_000, -1, 1000));
        assertEquals(1000, PlayerControlsLogic.seekBarProgress(90_000, 60_000, 1000));
        assertEquals(30_000, PlayerControlsLogic.seekBarPosition(500, 1000, 60_000));
        assertEquals(60_000, PlayerControlsLogic.seekBarPosition(2000, 1000, 60_000));
        assertEquals(0, PlayerControlsLogic.seekBarPosition(-5, 1000, 60_000));
        assertEquals(0, PlayerControlsLogic.seekBarPosition(500, 1000, -1));
    }

    // ---------------------------------------------------------------- gestures

    @Test
    public void classifyGesture_belowThresholdIsNone() {
        assertEquals(PlayerControlsLogic.GestureDirection.NONE,
                PlayerControlsLogic.classifyGesture(10, 2, 24));
        assertEquals(PlayerControlsLogic.GestureDirection.NONE,
                PlayerControlsLogic.classifyGesture(0, 0, 24));
    }

    @Test
    public void classifyGesture_horizontalDominant() {
        assertEquals(PlayerControlsLogic.GestureDirection.HORIZONTAL,
                PlayerControlsLogic.classifyGesture(100, 10, 24));
        assertEquals(PlayerControlsLogic.GestureDirection.HORIZONTAL,
                PlayerControlsLogic.classifyGesture(-100, -60, 24));
        assertEquals(PlayerControlsLogic.GestureDirection.HORIZONTAL,
                PlayerControlsLogic.classifyGesture(90, 60, 24));
    }

    @Test
    public void classifyGesture_verticalDominant() {
        assertEquals(PlayerControlsLogic.GestureDirection.VERTICAL,
                PlayerControlsLogic.classifyGesture(10, -100, 24));
        assertEquals(PlayerControlsLogic.GestureDirection.VERTICAL,
                PlayerControlsLogic.classifyGesture(60, 90, 24));
    }

    @Test
    public void classifyGesture_diagonalWaits() {
        assertEquals(PlayerControlsLogic.GestureDirection.NONE,
                PlayerControlsLogic.classifyGesture(80, 80, 24));
        assertEquals(PlayerControlsLogic.GestureDirection.NONE,
                PlayerControlsLogic.classifyGesture(100, 80, 24));
        assertEquals(PlayerControlsLogic.GestureDirection.NONE,
                PlayerControlsLogic.classifyGesture(80, 100, 24));
    }

    // ------------------------------------------------------------------- speed

    @Test
    public void formatSpeed() {
        assertEquals("0.5x", PlayerControlsLogic.formatSpeed(0.5f));
        assertEquals("0.75x", PlayerControlsLogic.formatSpeed(0.75f));
        assertEquals("1x", PlayerControlsLogic.formatSpeed(1f));
        assertEquals("1.25x", PlayerControlsLogic.formatSpeed(1.25f));
        assertEquals("1.5x", PlayerControlsLogic.formatSpeed(1.5f));
        assertEquals("2x", PlayerControlsLogic.formatSpeed(2f));
    }

    @Test
    public void nearestSpeedIndex() {
        assertEquals(2, PlayerControlsLogic.nearestSpeedIndex(1f));
        assertEquals(0, PlayerControlsLogic.nearestSpeedIndex(0.4f));
        assertEquals(6, PlayerControlsLogic.nearestSpeedIndex(2.4f));
        assertEquals(3, PlayerControlsLogic.nearestSpeedIndex(1.2f));
    }

    @Test
    public void aspectCycle() {
        assertEquals(PlayerControlsLogic.ASPECT_FILL,
                PlayerControlsLogic.nextAspectMode(PlayerControlsLogic.ASPECT_FIT));
        assertEquals(PlayerControlsLogic.ASPECT_ZOOM,
                PlayerControlsLogic.nextAspectMode(PlayerControlsLogic.ASPECT_FILL));
        assertEquals(PlayerControlsLogic.ASPECT_FIT,
                PlayerControlsLogic.nextAspectMode(PlayerControlsLogic.ASPECT_ZOOM));
    }

    // ------------------------------------------------------------ retry policy

    @Test
    public void retryableNetworkCodes() {
        assertTrue(PlayerControlsLogic.isRetryableError(2000, -1)); // IO_UNSPECIFIED
        assertTrue(PlayerControlsLogic.isRetryableError(2001, -1)); // NETWORK_FAILED
        assertTrue(PlayerControlsLogic.isRetryableError(2002, -1)); // NETWORK_TIMEOUT
        assertTrue(PlayerControlsLogic.isRetryableError(1003, -1)); // TIMEOUT
    }

    @Test
    public void retryableHttpStatusesOnlyTransient() {
        assertTrue(PlayerControlsLogic.isRetryableError(2004, 408));
        assertTrue(PlayerControlsLogic.isRetryableError(2004, 429));
        assertTrue(PlayerControlsLogic.isRetryableError(2004, 500));
        assertTrue(PlayerControlsLogic.isRetryableError(2004, 503));
        assertFalse(PlayerControlsLogic.isRetryableError(2004, 401));
        assertFalse(PlayerControlsLogic.isRetryableError(2004, 403));
        assertFalse(PlayerControlsLogic.isRetryableError(2004, 404));
        assertFalse(PlayerControlsLogic.isRetryableError(2004, 410));
        assertFalse(PlayerControlsLogic.isRetryableError(2004, -1));
    }

    @Test
    public void nonRetryableCodes() {
        assertFalse(PlayerControlsLogic.isRetryableError(2003, -1)); // bad content type
        assertFalse(PlayerControlsLogic.isRetryableError(2005, -1)); // file not found
        assertFalse(PlayerControlsLogic.isRetryableError(3001, -1)); // parsing
        assertFalse(PlayerControlsLogic.isRetryableError(4001, -1)); // decoder init
        assertFalse(PlayerControlsLogic.isRetryableError(6001, -1)); // DRM scheme
        assertFalse(PlayerControlsLogic.isRetryableError(1002, -1)); // behind live
        assertFalse(PlayerControlsLogic.isRetryableError(1000, -1)); // unspecified
    }

    @Test
    public void shouldAutoRetryCapsAtThree() {
        assertTrue(PlayerControlsLogic.shouldAutoRetry(2001, -1, 0));
        assertTrue(PlayerControlsLogic.shouldAutoRetry(2001, -1, 2));
        assertFalse(PlayerControlsLogic.shouldAutoRetry(2001, -1, 3));
        assertFalse(PlayerControlsLogic.shouldAutoRetry(2001, -1, 10));
        assertFalse(PlayerControlsLogic.shouldAutoRetry(6001, -1, 0));
    }

    @Test
    public void retryBackoff() {
        assertEquals(1000, PlayerControlsLogic.retryBackoffMs(0));
        assertEquals(2000, PlayerControlsLogic.retryBackoffMs(1));
        assertEquals(4000, PlayerControlsLogic.retryBackoffMs(2));
        assertEquals(4000, PlayerControlsLogic.retryBackoffMs(9));
        assertEquals(1000, PlayerControlsLogic.retryBackoffMs(-1));
    }

    // ------------------------------------------------------------ quality list

    private static PlayerControlsLogic.VideoTrackInfo video(
            int group, int track, int w, int h, int bitrate, boolean supported) {
        return new PlayerControlsLogic.VideoTrackInfo(
                group, track, w, h, bitrate, supported, false);
    }

    @Test
    public void buildQualityOptions_dedupesSortsAndFilters() {
        List<PlayerControlsLogic.QualityOption> options =
                PlayerControlsLogic.buildQualityOptions(Arrays.asList(
                        video(0, 0, 640, 360, 800_000, true),
                        video(0, 1, 1920, 1080, 5_000_000, true),
                        video(0, 2, 1280, 720, 2_500_000, true),
                        // Same 720p at a higher bitrate wins as representative.
                        video(0, 3, 1280, 720, 4_000_000, true),
                        // Unsupported and dimensionless tracks are dropped.
                        video(0, 4, 3840, 2160, 20_000_000, false),
                        video(0, 5, 0, 0, 100_000, true)));
        assertEquals(3, options.size());
        assertEquals("1080p", options.get(0).label);
        assertEquals("720p", options.get(1).label);
        assertEquals(3, options.get(1).representative.trackIndex);
        assertEquals("360p", options.get(2).label);
    }

    @Test
    public void buildQualityOptions_portraitUsesShortSide() {
        List<PlayerControlsLogic.QualityOption> options =
                PlayerControlsLogic.buildQualityOptions(Collections.singletonList(
                        video(0, 0, 1080, 1920, 5_000_000, true)));
        assertEquals(1, options.size());
        assertEquals("1080p", options.get(0).label);
    }

    @Test
    public void buildQualityOptions_empty() {
        assertTrue(PlayerControlsLogic.buildQualityOptions(null).isEmpty());
        assertTrue(PlayerControlsLogic.buildQualityOptions(
                Collections.emptyList()).isEmpty());
    }

    @Test
    public void qualityDetailAndBitrate() {
        assertEquals("1920x1080 \u00B7 5.0 Mbps", PlayerControlsLogic.qualityDetail(
                video(0, 0, 1920, 1080, 5_000_000, true)));
        assertEquals("1280x720", PlayerControlsLogic.qualityDetail(
                video(0, 0, 1280, 720, 0, true)));
        assertEquals("800 kbps", PlayerControlsLogic.formatBitrate(800_000));
        assertEquals("", PlayerControlsLogic.formatBitrate(0));
        assertEquals("", PlayerControlsLogic.formatBitrate(-1));
    }

    // -------------------------------------------------------------- track label

    private static PlayerControlsLogic.TrackInfo track(
            String language, String label, int channels, int bitrate) {
        return new PlayerControlsLogic.TrackInfo(
                0, 0, language, label, channels, bitrate, true, false);
    }

    @Test
    public void trackLabel_explicitLabelWins() {
        assertEquals("Director commentary \u00B7 Stereo",
                PlayerControlsLogic.trackLabel(
                        track("en", "Director commentary", 2, 0), "Audio", 0));
    }

    @Test
    public void trackLabel_languageDisplayName() {
        assertEquals("English \u00B7 5.1 \u00B7 320 kbps",
                PlayerControlsLogic.trackLabel(
                        track("en", null, 6, 320_000), "Audio", 0));
        assertEquals("Bangla",
                PlayerControlsLogic.trackLabel(track("bn", "", 0, 0), "Audio", 1));
    }

    @Test
    public void trackLabel_fallbackNumbering() {
        assertEquals("Audio 1", PlayerControlsLogic.trackLabel(
                track(null, null, 0, 0), "Audio", 0));
        assertEquals("Subtitle 3", PlayerControlsLogic.trackLabel(
                track("und", null, 0, 0), "Subtitle", 2));
    }

    @Test
    public void channelLabel() {
        assertEquals("Mono", PlayerControlsLogic.channelLabel(1));
        assertEquals("Stereo", PlayerControlsLogic.channelLabel(2));
        assertEquals("5.1", PlayerControlsLogic.channelLabel(6));
        assertEquals("7.1", PlayerControlsLogic.channelLabel(8));
        assertEquals("4 ch", PlayerControlsLogic.channelLabel(4));
    }
}
