package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class YtDlpLogicTest {

    private static YtDlpLogic.RawFormat fmt(String id, String ext, String v, String a,
                                            int h, int fps, int tbr, int abr, long size) {
        return new YtDlpLogic.RawFormat(id, ext, v, a, h * 16 / 9, h, fps, tbr, abr,
                size, 0);
    }

    @Test
    public void videoOnlyGetsMergeSelectorAndAudioSize() {
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Arrays.asList(
                fmt("137", "mp4", "avc1", "none", 1080, 30, 4000, 0, 40_000_000),
                fmt("140", "m4a", "none", "mp4a", 0, 0, 128, 128, 3_000_000)));
        assertEquals(2, options.size());
        assertEquals("137|140", options.get(0).selector);
        assertEquals(43_000_000, options.get(0).approxBytes);
        assertFalse(options.get(0).audioOnly);
        assertTrue(options.get(1).audioOnly);
        assertEquals("140", options.get(1).selector);
    }

    @Test
    public void combinedFormatKeepsPlainSelector() {
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Collections.singletonList(
                fmt("18", "mp4", "avc1", "mp4a", 360, 30, 600, 96, 10_000_000)));
        assertEquals(1, options.size());
        assertEquals("18", options.get(0).selector);
        assertTrue(options.get(0).label.startsWith("360p"));
    }

    @Test
    public void unmergeableVideoOnlyHiddenAvcPreferred() {
        // No ffmpeg: vp9/av01 video-only cannot merge -> hidden. avc1 at
        // same height wins even at lower bitrate.
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Arrays.asList(
                fmt("a", "mp4", "avc1.640028", "none", 720, 30, 1500, 0, 15_000_000),
                fmt("b", "mp4", "av01.0.08M.08", "none", 720, 30, 2000, 0, 12_000_000),
                fmt("c", "webm", "vp9", "none", 1080, 30, 2500, 0, 25_000_000),
                fmt("140", "m4a", "none", "mp4a.40.2", 0, 0, 128, 128, 3_000_000)));
        assertEquals(2, options.size());
        assertEquals("a|140", options.get(0).selector);
        assertEquals(720, options.get(0).height);
    }

    @Test
    public void videoOnlyHiddenWhenNoM4aAudio() {
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Arrays.asList(
                fmt("137", "mp4", "avc1", "none", 1080, 30, 4000, 0, 40_000_000),
                fmt("251", "webm", "none", "opus", 0, 0, 160, 160, 4_000_000),
                fmt("18", "mp4", "avc1", "mp4a", 360, 30, 600, 96, 10_000_000)));
        // Combined 360p shown; opus audio shown (no M4A exists).
        assertEquals(2, options.size());
        assertEquals("18", options.get(0).selector);
        assertEquals("251", options.get(1).selector);
    }

    @Test
    public void opusAudioHiddenWhenM4aExists() {
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Arrays.asList(
                fmt("251", "webm", "none", "opus", 0, 0, 160, 160, 4_000_000),
                fmt("140", "m4a", "none", "mp4a", 0, 0, 128, 128, 3_000_000)));
        assertEquals(1, options.size());
        assertEquals("140", options.get(0).selector);
        assertTrue(options.get(0).label.contains("M4A"));
    }

    @Test
    public void storyboardsAndEmptyFallBackToBest() {
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Collections.singletonList(
                fmt("sb0", "mhtml", "none", "none", 90, 0, 0, 0, 1000)));
        assertEquals(1, options.size());
        assertEquals("best", options.get(0).selector);
        assertEquals("best", YtDlpLogic.buildOptions(null).get(0).selector);
        assertEquals("best", YtDlpLogic.buildOptions(
                Collections.<YtDlpLogic.RawFormat>emptyList()).get(0).selector);
    }

    @Test
    public void netscapeCookiesOnlyForPageHost() {
        String file = YtDlpLogic.netscapeCookies(
                "https://www.youtube.com/watch?v=x", "SID=abc; HSID=def=ghi; empty=");
        assertTrue(file.contains("www.youtube.com\tTRUE\t/\tTRUE\t"));
        assertTrue(file.contains("\tSID\tabc\n"));
        assertTrue(file.contains("\tHSID\tdef=ghi\n"));
        assertFalse(file.contains("google.com"));
    }

    @Test
    public void netscapeCookiesRejectsGarbage() {
        assertNull(YtDlpLogic.netscapeCookies("https://example.com/", null));
        assertNull(YtDlpLogic.netscapeCookies("https://example.com/", "  "));
        assertNull(YtDlpLogic.netscapeCookies("about:blank", "a=b"));
        assertNull(YtDlpLogic.netscapeCookies(null, "a=b"));
        // Control characters in a value drop that cookie, not the file.
        String file = YtDlpLogic.netscapeCookies("http://example.com/",
                "bad=va\tl; good=ok");
        assertTrue(file.contains("\tgood\tok\n"));
        assertFalse(file.contains("bad"));
        assertTrue(file.contains("\tFALSE\t")); // http page: not secure-only
    }

    @Test
    public void userAgentSanitised() {
        assertEquals("Mozilla/5.0 (Linux)",
                YtDlpLogic.cleanUserAgent("Mozilla/5.0 (Linux)\r\nX-Evil: 1"));
        assertNull(YtDlpLogic.cleanUserAgent(null));
        assertNull(YtDlpLogic.cleanUserAgent(" \r\n "));
    }

    @Test
    public void supportedPageCheck() {
        assertTrue(YtDlpLogic.isSupportedPage("https://example.com/v"));
        assertTrue(YtDlpLogic.isSupportedPage("http://192.168.1.1/"));
        assertFalse(YtDlpLogic.isSupportedPage("about:blank"));
        assertFalse(YtDlpLogic.isSupportedPage(null));
    }
}
