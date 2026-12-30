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
        boolean pinned;
    }

    /** A named, user-saved set of normal tabs (private tabs never included). */
    static final class NamedSession {
        String id = "";
        String name = "";
        long createdAt;
        final java.util.List<Entry> entries = new ArrayList<>();
    }

    static final int MAX_NAMED_SESSIONS = 20;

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

    /** Private tabs cannot be pinned: a pin would have to persist to survive. */
    static boolean canPin(boolean incognito) {
        return !incognito;
    }

    /** Case-insensitive title/URL filter for the tab overview search. */
    static boolean matchesQuery(String title, String url, String query) {
        if (query == null || query.trim().isEmpty()) {
            return true;
        }
        String needle = query.trim().toLowerCase(java.util.Locale.ROOT);
        return (title != null && title.toLowerCase(java.util.Locale.ROOT).contains(needle))
                || (url != null && url.toLowerCase(java.util.Locale.ROOT).contains(needle));
    }

    /**
     * Indices shown in the overview, pinned tabs first (their own section),
     * then the rest; collapsed-group tabs and search non-matches are hidden.
     * Order inside each section is the original tab order.
     */
    static List<Integer> orderedVisibleIndices(List<String> tabGroupIds, List<Group> groups,
                                               List<Boolean> pinned, List<Boolean> incognito,
                                               List<String> titles, List<String> urls,
                                               String query) {
        List<Integer> pinnedFirst = new ArrayList<>();
        List<Integer> rest = new ArrayList<>();
        for (int i = 0; i < tabGroupIds.size(); i++) {
            if (isCollapsed(groups, tabGroupIds.get(i))) {
                continue;
            }
            if (!matchesQuery(titles.get(i), urls.get(i), query)) {
                continue;
            }
            boolean isPinned = Boolean.TRUE.equals(pinned.get(i))
                    && !Boolean.TRUE.equals(incognito.get(i));
            (isPinned ? pinnedFirst : rest).add(i);
        }
        pinnedFirst.addAll(rest);
        return pinnedFirst;
    }

    /**
     * Indices to close so each URL stays open once. Start/empty tabs are
     * never duplicates; a private tab only duplicates another private tab.
     * The keeper is the first pinned copy when one exists, else the first
     * copy — a pinned tab is therefore never closed by this action.
     */
    static List<Integer> duplicateIndicesToClose(List<String> urls, List<Boolean> pinned,
                                                 List<Boolean> incognito,
                                                 List<Boolean> start) {
        java.util.Map<String, Integer> keeper = new java.util.LinkedHashMap<>();
        for (int i = 0; i < urls.size(); i++) {
            String key = duplicateKey(urls.get(i), incognito.get(i), start.get(i));
            if (key == null) {
                continue;
            }
            Integer current = keeper.get(key);
            if (current == null
                    || (Boolean.TRUE.equals(pinned.get(i))
                    && !Boolean.TRUE.equals(pinned.get(current)))) {
                keeper.put(key, i);
            }
        }
        List<Integer> close = new ArrayList<>();
        for (int i = 0; i < urls.size(); i++) {
            String key = duplicateKey(urls.get(i), incognito.get(i), start.get(i));
            if (key != null && keeper.get(key) != i) {
                close.add(i);
            }
        }
        return close;
    }

    private static String duplicateKey(String url, Boolean incognito, Boolean start) {
        if (Boolean.TRUE.equals(start) || url == null || url.trim().isEmpty()) {
            return null;
        }
        return (Boolean.TRUE.equals(incognito) ? "private:" : "normal:") + url.trim();
    }

    static int nextColor(List<Group> groups) {
        return GROUP_COLORS[groups.size() % GROUP_COLORS.length];
    }
}
