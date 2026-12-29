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
        // 720p merge + audio + Best(auto) fallback for hidden vp9/av01.
        assertEquals(3, options.size());
        assertEquals("a|140", options.get(0).selector);
        assertEquals("best", options.get(2).selector);
        assertEquals(720, options.get(0).height);
    }

    @Test
    public void videoOnlyHiddenWhenNoM4aAudio() {
        List<YtDlpLogic.Option> options = YtDlpLogic.buildOptions(Arrays.asList(
                fmt("137", "mp4", "avc1", "none", 1080, 30, 4000, 0, 40_000_000),
                fmt("251", "webm", "none", "opus", 0, 0, 160, 160, 4_000_000),
                fmt("18", "mp4", "avc1", "mp4a", 360, 30, 600, 96, 10_000_000)));
        // Combined 360p shown; opus audio shown (no M4A exists);
        // Best(auto) fallback for the unmergeable 1080p.
        assertEquals(3, options.size());
        assertEquals("18", options.get(0).selector);
        assertEquals("251", options.get(1).selector);
        assertEquals("best", options.get(2).selector);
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
    public void cookieFileMobileYoutubeHostOnlyAndDomain() {
        // m.youtube.com page: cookies may be .youtube.com cookies, and
        // yt-dlp may request www.youtube.com, so both forms are written and
        // the leading dot always matches the includeSubdomains flag.
        long expiry = 2_000_000_000L;
        String file = YtDlpLogic.cookieFileContent(
                "m.youtube.com", "SID=fake1; HSID=fake2", true, expiry);
        String[] lines = file.split("\n");
        assertEquals("# Netscape HTTP Cookie File", lines[0]);
        assertEquals(5, lines.length); // header + 2 cookies x 2 domain forms
        assertTrue(file.contains(
                "m.youtube.com\tFALSE\t/\tTRUE\t" + expiry + "\tSID\tfake1\n"));
        assertTrue(file.contains(
                ".youtube.com\tTRUE\t/\tTRUE\t" + expiry + "\tSID\tfake1\n"));
        assertTrue(file.contains(
                "m.youtube.com\tFALSE\t/\tTRUE\t" + expiry + "\tHSID\tfake2\n"));
        assertTrue(file.contains(
                ".youtube.com\tTRUE\t/\tTRUE\t" + expiry + "\tHSID\tfake2\n"));
        for (int i = 1; i < lines.length; i++) {
            assertEquals(6, lines[i].split("\t", -1).length - 1); // 6 tabs, 7 fields
            String[] f = lines[i].split("\t", -1);
            assertEquals(f[0].startsWith("."), "TRUE".equals(f[1]));
        }
        assertFalse(file.contains("google.com"));
    }

    @Test
    public void cookieFileApexDomainAndHttp() {
        String file = YtDlpLogic.cookieFileContent(
                "youtube.com", "SID=fake", false, 2_000_000_000L);
        assertTrue(file.startsWith("# Netscape HTTP Cookie File\n"));
        // Apex host: only the .domain/TRUE form; http page: secure FALSE.
        assertTrue(file.contains(".youtube.com\tTRUE\t/\tFALSE\t2000000000\tSID\tfake\n"));
        assertFalse(file.contains("\nyoutube.com\t"));
    }

    @Test
    public void cookieFileSkipsBadCookies() {
        String file = YtDlpLogic.cookieFileContent("m.youtube.com",
                "=noname; bad=va\tl; nl=va\nlue; cr=va\rlue; good=ok; empty=",
                true, 2_000_000_000L);
        assertTrue(file.contains("\tgood\tok\n"));
        assertTrue(file.contains("\tempty\t\n")); // empty value is allowed
        assertFalse(file.contains("noname"));
        assertFalse(file.contains("bad"));
        assertFalse(file.contains("nl"));
        assertFalse(file.contains("cr"));
        assertNull(YtDlpLogic.cookieFileContent("m.youtube.com", "=x", true, 1));
        assertNull(YtDlpLogic.cookieFileContent(null, "a=b", true, 1));
        assertNull(YtDlpLogic.cookieFileContent("m.youtube.com", null, true, 1));
    }

    @Test
    public void netscapeCookiesWrapperExpiryAndSecure() {
        long before = System.currentTimeMillis() / 1000L;
        String file = YtDlpLogic.netscapeCookies(
                "https://www.youtube.com/watch?v=x", "SID=fake");
        assertTrue(file.contains("www.youtube.com\tFALSE\t/\tTRUE\t"));
        assertTrue(file.contains(".youtube.com\tTRUE\t/\tTRUE\t"));
        String[] f = file.split("\n")[1].split("\t", -1);
        long expiry = Long.parseLong(f[4]);
        assertTrue(expiry > before + 300L * 24 * 3600);
        assertTrue(expiry < before + 400L * 24 * 3600);
        assertNull(YtDlpLogic.netscapeCookies("https://example.com/", null));
        assertNull(YtDlpLogic.netscapeCookies("about:blank", "a=b"));
    }

    @Test
    public void scrubRemovesCookieContents() {
        assertEquals("ERROR: failed Cookie: [redacted]",
                YtDlpLogic.scrubForDisplay("ERROR: failed Cookie: SID=secret; HSID=x"));
        assertFalse(YtDlpLogic.scrubForDisplay(
                "cmd --cookies /cache/cookies-123.txt url").contains("cookies-123"));
        assertFalse(YtDlpLogic.scrubForDisplay(
                "Set-Cookie: SID=secret; Path=/").contains("secret"));
        assertEquals("ERROR: Video unavailable",
                YtDlpLogic.scrubForDisplay("ERROR: Video unavailable"));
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

    @Test
    public void expiredLinkDetection() {
        assertTrue(YtDlpLogic.isExpiredLinkError(
                "ERROR: unable to download video data: HTTP Error 403: Forbidden"));
        assertTrue(YtDlpLogic.isExpiredLinkError("HTTP Error 410: Gone"));
        assertTrue(YtDlpLogic.isExpiredLinkError(
                "The provided YouTube account cookies are no longer valid"));
        assertTrue(YtDlpLogic.isExpiredLinkError("Signature extraction failed"));
        assertFalse(YtDlpLogic.isExpiredLinkError("ERROR: Video unavailable"));
        assertFalse(YtDlpLogic.isExpiredLinkError("HTTP Error 404: Not Found"));
        assertFalse(YtDlpLogic.isExpiredLinkError(null));
    }

    @Test
    public void loginRequiredDetection() {
        assertTrue(YtDlpLogic.isLoginRequiredError(
                "ERROR: Sign in to confirm your age"));
        assertTrue(YtDlpLogic.isLoginRequiredError(
                "ERROR: This video is only available for registered users; "
                        + "login required"));
        assertTrue(YtDlpLogic.isLoginRequiredError(
                "Use --cookies-from-browser or --cookies for the authentication"));
        assertFalse(YtDlpLogic.isLoginRequiredError("ERROR: Video unavailable"));
        assertFalse(YtDlpLogic.isLoginRequiredError(null));
    }
}
