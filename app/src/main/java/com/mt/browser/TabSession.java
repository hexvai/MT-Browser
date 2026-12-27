package com.mt.browser;

import java.util.ArrayList;
import java.util.List;

/** Pure-Java tab group / session / recently-closed logic (unit-tested). */
final class TabSession {

    static final int[] GROUP_COLORS = {
            0xFF0B63CE, 0xFF15803D, 0xFFB45309, 0xFFBA1A1A,
            0xFF6D3BE8, 0xFF0E7490, 0xFFBE185D, 0xFF4D7C0F
    };
    static final int MAX_RECENTLY_CLOSED = 20;

    static final class Group {
        String id;
        String name;
        int color;
        boolean collapsed;

        Group(String id, String name, int color, boolean collapsed) {
            this.id = id;
            this.name = name;
            this.color = color;
            this.collapsed = collapsed;
        }
    }

    static final class Entry {
        String url = "";
        String title = "";
        boolean start;
        boolean desktop;
        String groupId;
    }

    static final class Closed {
        String url = "";
        String title = "";
        long closedAt;
    }

    private TabSession() {
    }

    static boolean isCollapsed(List<Group> groups, String groupId) {
        if (groupId == null) {
            return false;
        }
        for (Group group : groups) {
            if (groupId.equals(group.id)) {
                return group.collapsed;
            }
        }
        return false;
    }

    /** Indices of tabs visible in the grid (collapsed groups hidden). */
    static List<Integer> visibleIndices(List<String> tabGroupIds, List<Group> groups) {
        List<Integer> visible = new ArrayList<>();
        for (int i = 0; i < tabGroupIds.size(); i++) {
            if (!isCollapsed(groups, tabGroupIds.get(i))) {
                visible.add(i);
            }
        }
        return visible;
    }

    /** Adds to recently-closed: newest first, deduped by URL, capped. */
    static void addClosed(List<Closed> closed, String url, String title, long now) {
        if (url == null || url.isEmpty()
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return;
        }
        closed.removeIf(entry -> url.equals(entry.url));
        Closed entry = new Closed();
        entry.url = url;
        entry.title = title == null ? "" : title;
        entry.closedAt = now;
        closed.add(0, entry);
        while (closed.size() > MAX_RECENTLY_CLOSED) {
            closed.remove(closed.size() - 1);
        }
    }

    static int nextColor(List<Group> groups) {
        return GROUP_COLORS[groups.size() % GROUP_COLORS.length];
    }
}
