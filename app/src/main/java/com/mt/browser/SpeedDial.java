package com.mt.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java speed-dial ordering/folder logic (unit-tested).
 *
 * <p>Root entries (bookmarks without a folder, plus folders) share one order
 * space; bookmarks inside a folder have their own order space. Deleting a
 * folder returns its bookmarks to the root; a folder left empty is removed.
 */
final class SpeedDial {

    static final class Item {
        final String id;
        final boolean folder;
        String folderId; // bookmarks only, null at root
        int order;

        Item(String id, boolean folder, String folderId, int order) {
            this.id = id;
            this.folder = folder;
            this.folderId = folderId;
            this.order = order;
        }
    }

    private SpeedDial() {
    }

    static List<Item> rootItems(List<Item> items) {
        List<Item> root = new ArrayList<>();
        for (Item item : items) {
            if (item.folder || item.folderId == null || item.folderId.isEmpty()) {
                root.add(item);
            }
        }
        root.sort(Comparator.comparingInt(i -> i.order));
        return root;
    }

    static List<Item> folderItems(List<Item> items, String folderId) {
        List<Item> inside = new ArrayList<>();
        for (Item item : items) {
            if (!item.folder && folderId != null && folderId.equals(item.folderId)) {
                inside.add(item);
            }
        }
        inside.sort(Comparator.comparingInt(i -> i.order));
        return inside;
    }

    /** Reassigns root orders to match the given root id sequence. */
    static void applyRootOrder(List<Item> items, List<String> rootIdsInOrder) {
        int order = 0;
        for (String id : rootIdsInOrder) {
            Item item = find(items, id);
            if (item != null && (item.folder || item.folderId == null
                    || item.folderId.isEmpty())) {
                item.order = order++;
            }
        }
        // Any root item missing from the sequence keeps its place at the end.
        for (Item item : rootItems(items)) {
            if (!rootIdsInOrder.contains(item.id)) {
                item.order = order++;
            }
        }
    }

    static void applyFolderOrder(List<Item> items, String folderId,
                                 List<String> idsInOrder) {
        int order = 0;
        for (String id : idsInOrder) {
            Item item = find(items, id);
            if (item != null && !item.folder && folderId.equals(item.folderId)) {
                item.order = order++;
            }
        }
        for (Item item : folderItems(items, folderId)) {
            if (!idsInOrder.contains(item.id)) {
                item.order = order++;
            }
        }
    }

    static boolean moveToFolder(List<Item> items, String bookmarkId, String folderId) {
        Item bookmark = find(items, bookmarkId);
        Item folder = find(items, folderId);
        if (bookmark == null || bookmark.folder || folder == null || !folder.folder) {
            return false;
        }
        bookmark.folderId = folderId;
        bookmark.order = folderItems(items, folderId).size();
        return true;
    }

    static boolean removeFromFolder(List<Item> items, String bookmarkId) {
        Item bookmark = find(items, bookmarkId);
        if (bookmark == null || bookmark.folder
                || bookmark.folderId == null || bookmark.folderId.isEmpty()) {
            return false;
        }
        int next = 0;
        for (Item root : rootItems(items)) {
            next = Math.max(next, root.order + 1);
        }
        bookmark.folderId = null;
        bookmark.order = next;
        return true;
    }

    /** Deletes the folder entry; its bookmarks return to the root, order kept. */
    static boolean deleteFolder(List<Item> items, String folderId) {
        Item folder = find(items, folderId);
        if (folder == null || !folder.folder) {
            return false;
        }
        int nextRootOrder = 0;
        for (Item root : rootItems(items)) {
            nextRootOrder = Math.max(nextRootOrder, root.order + 1);
        }
        for (Item inside : folderItems(items, folderId)) {
            inside.folderId = null;
            inside.order = nextRootOrder++;
        }
        items.remove(folder);
        return true;
    }

    /** Removes folders with no bookmarks left. Returns true when one went. */
    static boolean cleanupEmptyFolders(List<Item> items) {
        boolean removed = false;
        List<Item> copy = new ArrayList<>(items);
        for (Item item : copy) {
            if (item.folder && folderItems(items, item.id).isEmpty()) {
                items.remove(item);
                removed = true;
            }
        }
        return removed;
    }

    /** Moves one root entry; used by drag reorder and tests. */
    static List<String> movedRootIds(List<Item> items, int from, int to) {
        List<Item> root = rootItems(items);
        if (from < 0 || from >= root.size() || to < 0 || to >= root.size()) {
            return ids(root);
        }
        Item moved = root.remove(from);
        root.add(to, moved);
        return ids(root);
    }

    static List<String> ids(List<Item> items) {
        List<String> out = new ArrayList<>();
        for (Item item : items) {
            out.add(item.id);
        }
        return Collections.unmodifiableList(out);
    }

    private static Item find(List<Item> items, String id) {
        if (id == null) {
            return null;
        }
        for (Item item : items) {
            if (id.equals(item.id)) {
                return item;
            }
        }
        return null;
    }
}
