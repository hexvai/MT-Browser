package com.mt.browser;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FloatingButtonLogicTest {

    private static FloatingButtonLogic.Mode decide(String url, int count,
                                                   boolean video, long elapsed) {
        return FloatingButtonLogic.decide(url, false, true, count, video, elapsed,
                false, false);
    }

    @Test
    public void youtubeVideoPagesAlwaysGetVideo() {
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://www.youtube.com/watch?v=abc", 0, true, 0));
        // Even when the sniffer captured media, YouTube stays Get video.
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://m.youtube.com/watch?v=abc", 5, true, 99999));
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://www.youtube.com/shorts/abc123", 0, false, 0));
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://www.youtube.com/live/abc123", 0, false, 0));
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://youtu.be/abc123?t=4", 3, false, 0));
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://music.youtube.com/watch?v=abc", 0, false, 0));
    }

    @Test
    public void youtubeNonVideoPagesHidden() {
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://www.youtube.com/", 5, true, 99999));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://m.youtube.com/results?search_query=x", 5, true, 99999));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://www.youtube.com/@channel", 5, true, 99999));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://youtu.be/", 5, true, 99999));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://www.youtube.com/shorts/", 0, true, 99999));
    }

    @Test
    public void normalSiteSnifferModeWithCount() {
        assertEquals(FloatingButtonLogic.Mode.SNIFFER,
                decide("https://example.com/video", 2, true, 0));
        // Sniffer arriving later switches Get-video back to sniffer mode.
        assertEquals(FloatingButtonLogic.Mode.SNIFFER,
                decide("https://example.com/video", 1, true, 10000));
    }

    @Test
    public void videoWithoutSnifferAfterGrace() {
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://example.com/video", 0, true, 1000));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://example.com/video", 0, true, 2999));
        assertEquals(FloatingButtonLogic.Mode.GET_VIDEO,
                decide("https://example.com/video", 0, true, 3000));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://example.com/article", 0, false, 99999));
    }

    @Test
    public void fullscreenKeyboardStartAndDisabledHide() {
        String watch = "https://www.youtube.com/watch?v=abc";
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                watch, false, true, 0, true, 99999, true, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                watch, false, true, 0, true, 99999, false, true));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                "https://example.com/v", false, true, 3, true, 99999, true, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                watch, true, true, 0, true, 99999, false, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                watch, false, false, 0, true, 99999, false, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                null, false, true, 3, true, 99999, false, false));
    }
}
