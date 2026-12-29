package com.mt.browser;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FloatingButtonLogicTest {

    private static FloatingButtonLogic.Mode decide(String url, int count) {
        return FloatingButtonLogic.decide(url, false, true, count, false, false);
    }

    @Test
    public void snifferModeWhenMediaCaptured() {
        assertEquals(FloatingButtonLogic.Mode.SNIFFER,
                decide("https://example.com/video", 2));
        assertEquals(FloatingButtonLogic.Mode.SNIFFER,
                decide("https://www.youtube.com/watch?v=abc", 1));
        assertEquals(FloatingButtonLogic.Mode.SNIFFER,
                decide("https://www.tiktok.com/@user/video/7234567890", 3));
    }

    @Test
    public void hiddenWhenNothingCaptured() {
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://example.com/video", 0));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://www.youtube.com/watch?v=abc", 0));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN,
                decide("https://example.com/article", 0));
    }

    @Test
    public void fullscreenKeyboardStartAndDisabledHide() {
        String url = "https://example.com/v";
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                url, false, true, 3, true, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                url, false, true, 3, false, true));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                url, true, true, 3, false, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                url, false, false, 3, false, false));
        assertEquals(FloatingButtonLogic.Mode.HIDDEN, FloatingButtonLogic.decide(
                null, false, true, 3, false, false));
    }
}
