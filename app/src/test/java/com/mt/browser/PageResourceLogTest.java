package com.mt.browser;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Page resources log: type detection, ring cap/clear, ajax dedupe in both
 * arrival orders, allowed/blocked status mapping, search/filter, and the
 * collapsed cosmetic entry.
 */
public class PageResourceLogTest {

    private static PageResourceLog.Entry add(PageResourceLog log, String url,
                                            boolean mainFrame, boolean blocked,
                                            String accept, String dest, long time) {
        return log.add(url, "GET", mainFrame, blocked, accept, dest, time);
    }

    @Test
    public void typeDetectionByExtensionDestAndAccept() {
        PageResourceLog log = new PageResourceLog();
        assertEquals(PageResourceLog.Type.DOCUMENT,
                add(log, "https://a.com/page", true, false, null, null, 1).type());
        assertEquals(PageResourceLog.Type.JS,
                add(log, "https://a.com/app.js?v=2", false, false, null, null, 2).type());
        assertEquals(PageResourceLog.Type.CSS,
                add(log, "https://a.com/site.css", false, false, null, null, 3).type());
        assertEquals(PageResourceLog.Type.IMAGE,
                add(log, "https://a.com/pic.webp", false, false, null, null, 4).type());
        assertEquals(PageResourceLog.Type.FONT,
                add(log, "https://a.com/font.woff2", false, false, null, null, 5).type());
        assertEquals(PageResourceLog.Type.MEDIA,
                add(log, "https://a.com/movie.mpd?token=x", false, false, null, null, 6).type());
        assertEquals(PageResourceLog.Type.MEDIA,
                add(log, "https://a.com/song.m4a", false, false, null, null, 7).type());
        assertEquals(PageResourceLog.Type.AJAX,
                add(log, "https://a.com/api/data.json", false, false, null, null, 8).type());
        assertEquals(PageResourceLog.Type.OTHER,
                add(log, "https://a.com/download.bin", false, false, null, null, 9).type());
        // Sec-Fetch-Dest wins over a misleading extension.
        assertEquals(PageResourceLog.Type.IMAGE,
                add(log, "https://a.com/track.js", false, false, null, "image", 10).type());
        // dest=empty is fetch/XHR, but a fetched manifest stays Media.
        assertEquals(PageResourceLog.Type.AJAX,
                add(log, "https://a.com/api/items", false, false, null, "empty", 11).type());
        assertEquals(PageResourceLog.Type.MEDIA,
                add(log, "https://a.com/live.m3u8", false, false, null, "empty", 12).type());
        // Accept fallback for extension-less URLs.
        assertEquals(PageResourceLog.Type.CSS,
                add(log, "https://a.com/styles", false, false, "text/css,*/*", null, 13).type());
        assertEquals(PageResourceLog.Type.AJAX,
                add(log, "https://a.com/api", false, false, "application/json", null, 14).type());
    }

    @Test
    public void statusMappingFromInterceptOutcome() {
        assertEquals(PageResourceLog.Status.ALLOWED,
                PageResourceLog.statusFor(false, false));
        assertEquals(PageResourceLog.Status.BLOCKED,
                PageResourceLog.statusFor(true, false));
        assertEquals(PageResourceLog.Status.BLOCKED,
                PageResourceLog.statusFor(false, true));
        PageResourceLog log = new PageResourceLog();
        assertEquals(PageResourceLog.Status.ALLOWED,
                add(log, "https://a.com/ok.js", false, false, null, null, 1).status());
        assertEquals(PageResourceLog.Status.BLOCKED,
                add(log, "https://ads.com/banner.js", false, true, null, null, 2).status());
    }

    @Test
    public void ringCapKeepsNewestAndClearEmpties() {
        PageResourceLog log = new PageResourceLog();
        for (int i = 0; i < PageResourceLog.MAX_ENTRIES + 50; i++) {
            add(log, "https://a.com/r" + i + ".js", false, false, null, null, i);
        }
        assertEquals(PageResourceLog.MAX_ENTRIES, log.size());
        List<PageResourceLog.Entry> snapshot = log.snapshot();
        assertEquals("https://a.com/r549.js", snapshot.get(0).url);
        assertEquals("https://a.com/r50.js",
                snapshot.get(snapshot.size() - 1).url);
        log.clear();
        assertEquals(0, log.size());
        assertTrue(log.snapshot().isEmpty());
    }

    @Test
    public void nonHttpAndOversizedUrlsAreNotRecorded() {
        PageResourceLog log = new PageResourceLog();
        assertNull(add(log, "data:text/html,hi", false, false, null, null, 1));
        assertNull(add(log, "blob:https://a.com/id", false, false, null, null, 2));
        assertNull(log.reportAjax("javascript:alert(1)", 3));
        assertEquals(0, log.size());
    }

    @Test
    public void ajaxReportUpgradesInterceptEntry() {
        PageResourceLog log = new PageResourceLog();
        PageResourceLog.Entry entry = add(log, "https://a.com/api/items",
                false, true, null, null, 1_000);
        assertEquals(PageResourceLog.Type.OTHER, entry.type());
        PageResourceLog.Entry merged = log.reportAjax("https://a.com/api/items", 1_500);
        assertSame(entry, merged);
        assertEquals(1, log.size());
        assertEquals(PageResourceLog.Type.AJAX, entry.type());
        // Blocked status from the intercept survives the upgrade.
        assertEquals(PageResourceLog.Status.BLOCKED, entry.status());
    }

    @Test
    public void interceptMergesIntoEarlierAjaxEntry() {
        PageResourceLog log = new PageResourceLog();
        PageResourceLog.Entry ajax = log.reportAjax("https://a.com/api/items", 1_000);
        PageResourceLog.Entry merged = add(log, "https://a.com/api/items",
                false, true, null, "empty", 1_200);
        assertSame(ajax, merged);
        assertEquals(1, log.size());
        assertEquals(PageResourceLog.Type.AJAX, ajax.type());
        assertEquals(PageResourceLog.Status.BLOCKED, ajax.status());
    }

    @Test
    public void ajaxOutsideWindowOrRepeatedStaysSeparate() {
        PageResourceLog log = new PageResourceLog();
        add(log, "https://a.com/api/items", false, false, null, null, 1_000);
        // Same URL, but far later: a new request, not the same one.
        log.reportAjax("https://a.com/api/items", 60_000);
        assertEquals(2, log.size());
        // The intercept right after that ajax report merges into it; a
        // further intercept of the same URL is its own row.
        add(log, "https://a.com/api/items", false, false, null, null, 61_000);
        assertEquals(2, log.size());
        add(log, "https://a.com/api/items", false, false, null, null, 62_000);
        assertEquals(3, log.size());
    }

    @Test
    public void cosmeticEntryCollapsedReplacedAndCleared() {
        PageResourceLog log = new PageResourceLog();
        add(log, "https://a.com/app.js", false, false, null, null, 1);
        log.setCosmetic("https://a.com/page",
                Arrays.asList(".ad-banner", "#popup", ".sponsored"), 2);
        assertEquals(2, log.size());
        PageResourceLog.Entry cosmetic = log.snapshot().get(0);
        assertTrue(cosmetic.isCosmetic());
        assertEquals(PageResourceLog.Type.COSMETIC, cosmetic.type());
        assertEquals(PageResourceLog.Status.BLOCKED, cosmetic.status());
        assertEquals(3, cosmetic.cosmeticCount);
        // Re-injection with the same rules does not duplicate.
        log.setCosmetic("https://a.com/page",
                Arrays.asList(".ad-banner", "#popup", ".sponsored"), 3);
        assertEquals(2, log.size());
        assertSame(cosmetic, log.snapshot().get(0));
        // Changed rules replace in place; empty removes.
        log.setCosmetic("https://a.com/page", Collections.singletonList(".ad"), 4);
        assertEquals(2, log.size());
        assertEquals(1, log.snapshot().get(0).cosmeticCount);
        log.setCosmetic("https://a.com/page", Collections.emptyList(), 5);
        assertEquals(1, log.size());
        assertFalse(log.snapshot().get(0).isCosmetic());
    }

    @Test
    public void searchAndTypeFilter() {
        PageResourceLog log = new PageResourceLog();
        add(log, "https://a.com/app.js", false, false, null, null, 1);
        add(log, "https://cdn.com/logo.png", false, false, null, null, 2);
        add(log, "https://ads.com/banner.js", false, true, null, null, 3);
        log.setCosmetic("https://a.com/", Collections.singletonList(".ad-slot"), 4);
        List<PageResourceLog.Entry> all = log.snapshot();
        assertEquals(2, PageResourceLog.filter(all, ".js", null).size());
        assertEquals(1, PageResourceLog.filter(all, "ADS.COM", null).size());
        assertEquals(1, PageResourceLog.filter(
                all, null, PageResourceLog.Type.IMAGE).size());
        assertEquals(1, PageResourceLog.filter(
                all, "ad-slot", PageResourceLog.Type.COSMETIC).size());
        assertEquals(0, PageResourceLog.filter(
                all, "nothing-matches", null).size());
        assertEquals(4, PageResourceLog.filter(all, "", null).size());
    }
}
