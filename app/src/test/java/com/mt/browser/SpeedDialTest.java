package com.mt.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SpeedDialTest {

    private static List<SpeedDial.Item> sample() {
        List<SpeedDial.Item> items = new ArrayList<>();
        items.add(new SpeedDial.Item("a", false, null, 0));
        items.add(new SpeedDial.Item("b", false, null, 1));
        items.add(new SpeedDial.Item("c", false, null, 2));
        return items;
    }

    @Test
    public void reorderRoot() {
        List<SpeedDial.Item> items = sample();
        List<String> ids = SpeedDial.movedRootIds(items, 2, 0);
        assertEquals(Arrays.asList("c", "a", "b"), ids);
        SpeedDial.applyRootOrder(items, ids);
        assertEquals(ids, SpeedDial.ids(SpeedDial.rootItems(items)));
    }

    @Test
    public void moveToFolderAndBack() {
        List<SpeedDial.Item> items = sample();
        items.add(new SpeedDial.Item("f1", true, null, 3));
        assertTrue(SpeedDial.moveToFolder(items, "b", "f1"));
        assertEquals(Arrays.asList("a", "c", "f1"),
                SpeedDial.ids(SpeedDial.rootItems(items)));
        assertEquals(Arrays.asList("b"),
                SpeedDial.ids(SpeedDial.folderItems(items, "f1")));
        assertTrue(SpeedDial.removeFromFolder(items, "b"));
        assertEquals(Arrays.asList("a", "c", "f1", "b"),
                SpeedDial.ids(SpeedDial.rootItems(items)));
        assertFalse(SpeedDial.moveToFolder(items, "f1", "f1"));
    }

    @Test
    public void deleteFolderReturnsBookmarks() {
        List<SpeedDial.Item> items = sample();
        items.add(new SpeedDial.Item("f1", true, null, 3));
        SpeedDial.moveToFolder(items, "a", "f1");
        SpeedDial.moveToFolder(items, "b", "f1");
        assertTrue(SpeedDial.deleteFolder(items, "f1"));
        assertEquals(Arrays.asList("c", "a", "b"),
                SpeedDial.ids(SpeedDial.rootItems(items)));
    }

    @Test
    public void emptyFolderCleanup() {
        List<SpeedDial.Item> items = sample();
        items.add(new SpeedDial.Item("f1", true, null, 3));
        assertTrue(SpeedDial.cleanupEmptyFolders(items));
        assertEquals(3, items.size());
        assertFalse(SpeedDial.cleanupEmptyFolders(items));
    }

    @Test
    public void migrationDefaultOrderIsInsertionOrder() {
        List<SpeedDial.Item> items = new ArrayList<>();
        items.add(new SpeedDial.Item("x", false, null, 0));
        items.add(new SpeedDial.Item("y", false, null, 1));
        assertEquals(Arrays.asList("x", "y"),
                SpeedDial.ids(SpeedDial.rootItems(items)));
    }
}
