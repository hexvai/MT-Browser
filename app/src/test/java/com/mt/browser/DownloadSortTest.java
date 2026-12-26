package com.mt.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Plain JVM tests for {@link DownloadSort}; no Android dependencies. */
public class DownloadSortTest {

    /** Minimal row stand-in: name, size, date, status rank. */
    private static final class Row {
        final String name;
        final long size;
        final long date;
        final int rank;

        Row(String name, long size, long date, int rank) {
            this.name = name;
            this.size = size;
            this.date = date;
            this.rank = rank;
        }
    }

    private static List<String> sortedNames(int mode, Row... rows) {
        List<Row> list = new ArrayList<>(Arrays.asList(rows));
        list.sort((a, b) -> DownloadSort.compare(mode,
                a.name, a.size, a.date, a.rank,
                b.name, b.size, b.date, b.rank));
        List<String> names = new ArrayList<>();
        for (Row row : list) {
            names.add(row.name);
        }
        return names;
    }

    private static final Row OLD_BIG = new Row("zebra.zip", 900, 100,
            DownloadSort.RANK_COMPLETED);
    private static final Row NEW_SMALL = new Row("apple.mp4", 100, 300,
            DownloadSort.RANK_RUNNING);
    private static final Row MID_UNKNOWN = new Row("Mango.mkv", -1, 200,
            DownloadSort.RANK_PAUSED);

    @Test
    public void newestFirstIsDefaultOrder() {
        assertEquals(Arrays.asList("apple.mp4", "Mango.mkv", "zebra.zip"),
                sortedNames(DownloadSort.MODE_NEWEST, OLD_BIG, NEW_SMALL, MID_UNKNOWN));
    }

    @Test
    public void oldestFirst() {
        assertEquals(Arrays.asList("zebra.zip", "Mango.mkv", "apple.mp4"),
                sortedNames(DownloadSort.MODE_OLDEST, OLD_BIG, NEW_SMALL, MID_UNKNOWN));
    }

    @Test
    public void nameAZIsCaseInsensitiveAndMissingNamesLast() {
        Row unnamed = new Row(null, 10, 999, DownloadSort.RANK_RUNNING);
        Row blank = new Row("  ", 10, 998, DownloadSort.RANK_RUNNING);
        assertEquals(Arrays.asList("apple.mp4", "Mango.mkv", "zebra.zip", null, "  "),
                sortedNames(DownloadSort.MODE_NAME,
                        OLD_BIG, unnamed, NEW_SMALL, blank, MID_UNKNOWN));
    }

    @Test
    public void sizeLargestFirstUnknownLast() {
        assertEquals(Arrays.asList("zebra.zip", "apple.mp4", "Mango.mkv"),
                sortedNames(DownloadSort.MODE_SIZE_LARGEST, OLD_BIG, NEW_SMALL, MID_UNKNOWN));
    }

    @Test
    public void sizeSmallestFirstUnknownStillLast() {
        assertEquals(Arrays.asList("apple.mp4", "zebra.zip", "Mango.mkv"),
                sortedNames(DownloadSort.MODE_SIZE_SMALLEST, OLD_BIG, NEW_SMALL, MID_UNKNOWN));
    }

    @Test
    public void statusActiveFirst() {
        Row queued = new Row("queued.bin", 1, 400, DownloadSort.RANK_QUEUED);
        Row waiting = new Row("waiting.bin", 1, 500, DownloadSort.RANK_WAITING_FOR_WIFI);
        Row failed = new Row("failed.bin", 1, 600, DownloadSort.RANK_FAILED);
        assertEquals(Arrays.asList("apple.mp4", "queued.bin", "waiting.bin",
                        "Mango.mkv", "failed.bin", "zebra.zip"),
                sortedNames(DownloadSort.MODE_STATUS,
                        OLD_BIG, failed, MID_UNKNOWN, waiting, NEW_SMALL, queued));
    }

    @Test
    public void tiesBreakByNewestThenName() {
        Row a = new Row("b.bin", 100, 100, DownloadSort.RANK_PAUSED);
        Row b = new Row("a.bin", 100, 100, DownloadSort.RANK_PAUSED);
        Row c = new Row("c.bin", 100, 200, DownloadSort.RANK_PAUSED);
        assertEquals(Arrays.asList("c.bin", "a.bin", "b.bin"),
                sortedNames(DownloadSort.MODE_SIZE_LARGEST, a, b, c));
    }

    @Test
    public void invalidModeFallsBackToNewest() {
        assertEquals(DownloadSort.MODE_NEWEST, DownloadSort.normalizeMode(-1));
        assertEquals(DownloadSort.MODE_NEWEST, DownloadSort.normalizeMode(99));
        assertEquals(DownloadSort.MODE_STATUS,
                DownloadSort.normalizeMode(DownloadSort.MODE_STATUS));
        assertEquals(Arrays.asList("apple.mp4", "Mango.mkv", "zebra.zip"),
                sortedNames(42, OLD_BIG, NEW_SMALL, MID_UNKNOWN));
    }

    // ------------------------------------------------------------- search

    @Test
    public void searchEmptyQueryMatchesEverything() {
        assertTrue(DownloadSort.matches(null, "a.mp4", "https://x.com/a.mp4"));
        assertTrue(DownloadSort.matches("", "a.mp4", null));
        assertTrue(DownloadSort.matches("   ", null, null));
    }

    @Test
    public void searchMatchesNameCaseInsensitively() {
        assertTrue(DownloadSort.matches("MOVIE", "My Movie.mp4", null));
        assertFalse(DownloadSort.matches("song", "My Movie.mp4", null));
    }

    @Test
    public void searchMatchesUrlAndHost() {
        assertTrue(DownloadSort.matches("cdn.example.com",
                "file.bin", "https://cdn.example.com/file.bin?token=1"));
        assertFalse(DownloadSort.matches("other.example.com",
                "file.bin", "https://cdn.example.com/file.bin"));
    }

    @Test
    public void searchEveryTokenMustMatch() {
        assertTrue(DownloadSort.matches("movie mp4", "My Movie.mp4",
                "https://x.com/watch"));
        assertTrue(DownloadSort.matches("x.com movie", "My Movie.mp4",
                "https://x.com/watch"));
        assertFalse(DownloadSort.matches("movie mkv", "My Movie.mp4",
                "https://x.com/watch"));
    }

    @Test
    public void searchNullFieldsDoNotCrash() {
        assertFalse(DownloadSort.matches("movie", null, null));
        assertTrue(DownloadSort.matches("movie", null, "https://x.com/movie.mp4"));
    }
}
