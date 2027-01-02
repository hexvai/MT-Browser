package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class V113HelpersTest {

    @Test public void downloadFolders() {
        assertEquals("Videos", SmartDownload.folderFor("movie.MKV", null));
        assertEquals("Music", SmartDownload.folderFor("song", "audio/mpeg"));
        assertEquals("Documents", SmartDownload.folderFor("a.pdf", null));
        assertEquals("Archives", SmartDownload.folderFor("a.zip", null));
        assertEquals("Apps", SmartDownload.folderFor("a.apk", null));
        assertEquals("Other", SmartDownload.folderFor("a.bin", null));
    }

    @Test public void scheduleMath() {
        long now = SmartDownload.nextStart(0L, 2, 0);
        assertTrue(now > 0);
        assertTrue(SmartDownload.inWindow(now, 2, 0, 6, 0));
        assertFalse(SmartDownload.inWindow(now, 3, 0, 6, 0));
    }

    @Test public void tokenBucket() {
        SmartDownload.TokenBucket bucket = new SmartDownload.TokenBucket();
        bucket.setRate(1000);
        assertEquals(0, bucket.reserve(1000, 0));
        assertTrue(bucket.reserve(1000, 0) >= 1000);
        bucket.setRate(0);
        assertEquals(0, bucket.reserve(999999, 0));
    }

    @Test public void clipboard() {
        assertEquals("https://example.com/a",
                ClipboardLinks.extract("see https://example.com/a."));
        assertEquals("https://example.com/x", ClipboardLinks.extract("example.com/x"));
        assertNull(ClipboardLinks.extract("hello world"));
        assertNull(ClipboardLinks.extract("https://a.com https://b.com"));
    }

    @Test public void screenshotPlanCaps() {
        ScreenshotTiles.Plan plan = ScreenshotTiles.plan(1080, 100000, 2f);
        assertTrue(plan.truncated);
        assertTrue(plan.outHeight <= ScreenshotTiles.MAX_HEIGHT_PX);
        assertEquals(3, ScreenshotTiles.tileCount(2500, 1000));
    }

    @Test public void searchKeywords() {
        assertEquals("https://www.youtube.com/results?search_query=gaan+test",
                SearchEngines.resolveKeyword("yt gaan test", null));
        assertNull(SearchEngines.resolveKeyword("unknown thing", null));
        assertTrue(SearchEngines.isValidTemplate("https://example.com/?q=%s"));
        assertFalse(SearchEngines.isValidTemplate("http://example.com/?q=%s"));
        Map<String, String> custom = new HashMap<>();
        custom.put("yt", "https://example.com/find/%s");
        assertEquals("https://example.com/find/x",
                SearchEngines.resolveKeyword("yt x", custom));
    }

    @Test public void userScriptMatching() {
        assertTrue(UserScriptRules.matches("example.com", "https://www.example.com/a"));
        assertTrue(UserScriptRules.matches("*.example.com", "https://a.b.example.com/"));
        assertFalse(UserScriptRules.matches("example.com", "https://notexample.com/"));
        assertTrue(UserScriptRules.matches("/watch", "https://example.com/watch?v=1"));
        assertFalse(UserScriptRules.matches("example.com", "about:blank"));
    }

    @Test public void clearKeyMatching() {
        ClearKeyMatcher.GroupInfo g1 = new ClearKeyMatcher.GroupInfo();
        g1.urls.add("https://a.com/manifest.mpd");
        g1.kids.add("aa");
        ClearKeyMatcher.GroupInfo g2 = new ClearKeyMatcher.GroupInfo();
        g2.urls.add("https://b.com/manifest.mpd");
        g2.kids.add("bb");
        java.util.List<ClearKeyMatcher.GroupInfo> groups =
                java.util.Arrays.asList(g1, g2);
        ClearKeyMatcher.Result result = ClearKeyMatcher.match(groups,
                java.util.Arrays.asList(
                        new ClearKeyMatcher.KeyInfo("bb", "k1", "https://a.com/manifest.mpd"),
                        new ClearKeyMatcher.KeyInfo("bb", "k2", ""),
                        new ClearKeyMatcher.KeyInfo("cc", "k3", ""),
                        new ClearKeyMatcher.KeyInfo("bb", "k2", "")));
        // Exact MPD wins over KID; duplicate dropped; cc unmatched.
        assertEquals(1, result.byGroup.get(0).size());
        assertEquals(1, result.byGroup.get(1).size());
        assertEquals(1, result.unmatched.size());
        assertEquals("bb:k2", ClearKeyMatcher.keyLines(result.byGroup.get(1)));
    }

    @Test public void clearKeyMatcherSkipsKeylessPlaceholders() {
        ClearKeyMatcher.GroupInfo group = new ClearKeyMatcher.GroupInfo();
        group.urls.add("https://cdn.example/cens.mpd");
        ClearKeyMatcher.Result result = ClearKeyMatcher.match(
                Collections.singletonList(group),
                java.util.Arrays.asList(
                        // A KID-only placeholder must not show up as "kid:".
                        new ClearKeyMatcher.KeyInfo(
                                "0865f9ed4580a4af3c117a339c44cdfe", "",
                                "https://cdn.example/cens.mpd"),
                        new ClearKeyMatcher.KeyInfo(
                                "65f9ed4580a4af3c117a339c44cdfe3b",
                                "3e7d40c4b2ca331fe48bd65acae439d7",
                                "https://cdn.example/cens.mpd")));
        assertEquals(1, result.byGroup.get(0).size());
        assertEquals(0, result.unmatched.size());
        assertEquals("65f9ed4580a4af3c117a339c44cdfe3b:3e7d40c4b2ca331fe48bd65acae439d7",
                ClearKeyMatcher.keyLines(result.byGroup.get(0)));
    }

    @Test public void blockStatsEstimate() {
        assertEquals(50_000L, BlockStats.estimateBytes("image"));
        assertTrue(BlockStats.formatBytes(2_000_000L).contains("MB"));
        assertEquals(Collections.emptyMap().size(), 0);
    }
}
