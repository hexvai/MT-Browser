package com.mt.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TabSessionTest {

    @Test
    public void collapsedGroupTabsHidden() {
        List<TabSession.Group> groups = new ArrayList<>();
        groups.add(new TabSession.Group("g1", "Work", 1, true));
        groups.add(new TabSession.Group("g2", "Fun", 2, false));
        List<Integer> visible = TabSession.visibleIndices(
                Arrays.asList(null, "g1", "g2", "g1", null), groups);
        assertEquals(Arrays.asList(0, 2, 4), visible);
    }

    @Test
    public void pinnedFirstAndSearchFilter() {
        List<TabSession.Group> groups = new ArrayList<>();
        groups.add(new TabSession.Group("g1", "Work", 1, true));
        List<Integer> visible = TabSession.orderedVisibleIndices(
                Arrays.asList(null, "g1", null, null), groups,
                Arrays.asList(false, false, true, false),
                Arrays.asList(false, false, false, true),
                Arrays.asList("News", "Docs", "Mail", "Secret"),
                Arrays.asList("https://news.example", "https://docs.example",
                        "https://mail.example", "https://secret.example"),
                "");
        // Pinned (2) first, collapsed group (1) hidden, rest in order.
        assertEquals(Arrays.asList(2, 0, 3), visible);
        // Search matches title or URL, case-insensitive.
        assertTrue(TabSession.matchesQuery("Daily News", "https://x.example", "news"));
        assertTrue(TabSession.matchesQuery("Daily", "https://News.example", "NEWS.EX"));
        assertFalse(TabSession.matchesQuery("Daily", "https://x.example", "mail"));
        assertTrue(TabSession.matchesQuery("Daily", "https://x.example", "  "));
        List<Integer> filtered = TabSession.orderedVisibleIndices(
                Arrays.asList(null, null), new ArrayList<>(),
                Arrays.asList(true, false),
                Arrays.asList(false, false),
                Arrays.asList("Mail", "News"),
                Arrays.asList("https://mail.example", "https://news.example"),
                "news");
        assertEquals(Arrays.asList(1), filtered);
    }

    @Test
    public void privateTabsCannotPin() {
        assertFalse(TabSession.canPin(true));
        assertTrue(TabSession.canPin(false));
        // A pinned flag on a private tab is ignored in ordering.
        List<Integer> visible = TabSession.orderedVisibleIndices(
                Arrays.asList(null, null), new ArrayList<>(),
                Arrays.asList(true, false),
                Arrays.asList(true, false),
                Arrays.asList("Private", "Normal"),
                Arrays.asList("https://p.example", "https://n.example"), "");
        assertEquals(Arrays.asList(0, 1), visible);
    }

    @Test
    public void closeDuplicatesKeepsPinnedAndPrivateSeparate() {
        List<Integer> close = TabSession.duplicateIndicesToClose(
                Arrays.asList("https://a.example", "https://b.example",
                        "https://a.example", "https://a.example", "",
                        "https://b.example"),
                Arrays.asList(false, false, true, false, false, false),
                Arrays.asList(false, false, false, true, false, false),
                Arrays.asList(false, false, false, false, true, false));
        // a.example: pinned copy (2) kept, first copy (0) closed; the private
        // copy (3) is a different tab and stays. b.example: first kept.
        assertEquals(Arrays.asList(0, 5), close);
        assertTrue(TabSession.duplicateIndicesToClose(
                Arrays.asList("https://a.example", "https://b.example"),
                Arrays.asList(false, false), Arrays.asList(false, false),
                Arrays.asList(false, false)).isEmpty());
    }

    @Test
    public void recentlyClosedDedupesAndCaps() {
        List<TabSession.Closed> closed = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            TabSession.addClosed(closed, "https://example.com/" + i, "t" + i, i);
        }
        assertEquals(TabSession.MAX_RECENTLY_CLOSED, closed.size());
        TabSession.addClosed(closed, "https://example.com/24", "again", 99L);
        assertEquals("again", closed.get(0).title);
        assertEquals(TabSession.MAX_RECENTLY_CLOSED, closed.size());
        TabSession.addClosed(closed, "about:blank", "x", 100L);
        assertTrue(closed.stream().noneMatch(e -> e.url.equals("about:blank")));
    }
}
