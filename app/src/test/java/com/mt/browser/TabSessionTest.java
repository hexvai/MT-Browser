package com.mt.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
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
