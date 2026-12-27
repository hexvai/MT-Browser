package com.mt.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Advanced duplicate removal: content fingerprints must merge the same video
 * across tokens/CDNs and must never merge different videos that merely share
 * a generic filename. The relation-key helper mirrors what MediaSniffer
 * builds per item (grouping key + master key + fingerprint + MP4 key).
 */
public class MediaDedupeTest {

    private static String mediaPlaylist(double segSec, int segments, String prefix) {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n");
        for (int i = 0; i < segments; i++) {
            sb.append("#EXTINF:").append(segSec).append(",\n");
            sb.append(prefix).append(String.format("%04d", i)).append(".ts\n");
        }
        sb.append("#EXT-X-ENDLIST\n");
        return sb.toString();
    }

    private static String fingerprintOf(String playlistText, String url) {
        HlsPlaylist.Parsed parsed = HlsPlaylist.parse(playlistText, url);
        return MediaDedupe.hlsFingerprint(parsed.durationSec, parsed.segmentCount,
                parsed.firstSegment, parsed.lastSegment, parsed.hasEndList);
    }

    /** Relation keys the way MediaSniffer.groupedItems() builds them. */
    private static Set<String> keys(String url, String type, String fingerprint,
                                    String masterCanon, long size, double duration) {
        Set<String> keys = new HashSet<>();
        keys.add(MediaGrouper.groupKey(url, type, null));
        keys.add("master:" + url);
        if (masterCanon != null) {
            keys.add("master:" + masterCanon);
        }
        if (fingerprint != null) {
            keys.add(fingerprint);
        }
        if (MediaItem.TYPE_MP4.equals(type)) {
            String mp4Key = MediaDedupe.mp4MergeKey(url, size, duration);
            if (mp4Key != null) {
                keys.add(mp4Key);
            }
        }
        return keys;
    }

    private static int groupCount(List<Set<String>> keysPerItem) {
        return MediaDedupe.unionGroups(keysPerItem).size();
    }

    // ---- Required: same video, different token/host -> merge ----

    @Test
    public void sameVideoDifferentTokenAndCdnMergesByFingerprint() {
        String playlistA = mediaPlaylist(6.0, 100, "seg-");
        // Same segments, but served under a path-embedded token directory.
        StringBuilder b = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < 100; i++) {
            b.append("#EXTINF:6.0,\n");
            b.append("a1b2c3d4e5f6a7b8c9d0/seg-")
                    .append(String.format("%04d", i)).append(".ts?tok=xyz\n");
        }
        b.append("#EXT-X-ENDLIST\n");

        String urlA = "https://cdn1.example.com/hls/movie/index.m3u8?token=aaa";
        String urlB = "https://cdn2.other.net/x9f8e7d6/index.m3u8?token=bbb";
        String fpA = fingerprintOf(playlistA, urlA);
        String fpB = fingerprintOf(b.toString(), urlB);
        assertEquals(fpA, fpB);
        // Path keys alone would NOT merge these (different host + directory).
        assertNotEquals(MediaGrouper.groupKey(urlA, "HLS", null),
                MediaGrouper.groupKey(urlB, "HLS", null));
        assertEquals(1, groupCount(Arrays.asList(
                keys(urlA, "HLS", fpA, null, -1, 0),
                keys(urlB, "HLS", fpB, null, -1, 0))));
    }

    @Test
    public void segmentTokenRunsAreStripped() {
        assertEquals("seg-0001.ts",
                MediaDedupe.stripSegmentToken("seg-0001.ts"));
        assertEquals("seg-*-0001.ts", MediaDedupe.stripSegmentToken(
                "seg-a1b2c3d4e5f6a7b8c9d0e1f2-0001.ts"));
        // Quality token differs per variant; index identity is kept.
        assertEquals(MediaDedupe.stripSegmentToken("chunk_720_0007.ts"),
                MediaDedupe.stripSegmentToken("chunk_1080_0007.ts"));
        assertNotEquals(MediaDedupe.stripSegmentToken("seg-0001.ts"),
                MediaDedupe.stripSegmentToken("seg-0002.ts"));
    }

    // ---- Required: different videos, same index.m3u8 name -> no merge ----

    @Test
    public void differentVideosSameIndexNameDoNotMerge() {
        String urlA = "https://cdn.example.com/a/index.m3u8";
        String urlB = "https://cdn.example.com/b/index.m3u8";
        String fpA = fingerprintOf(mediaPlaylist(6.0, 100, "seg-"), urlA);
        String fpB = fingerprintOf(mediaPlaylist(4.0, 200, "part-"), urlB);
        assertNotEquals(fpA, fpB);
        assertEquals(2, groupCount(Arrays.asList(
                keys(urlA, "HLS", fpA, null, -1, 0),
                keys(urlB, "HLS", fpB, null, -1, 0))));
        // Even with no fingerprint at all, generic names in different
        // directories stay separate.
        assertEquals(2, groupCount(Arrays.asList(
                keys(urlA, "HLS", null, null, -1, 0),
                keys(urlB, "HLS", null, null, -1, 0))));
    }

    @Test
    public void livePlaylistHasNoFingerprint() {
        String live = mediaPlaylist(6.0, 10, "seg-").replace("#EXT-X-ENDLIST\n", "");
        assertNull(fingerprintOf(live, "https://cdn.example.com/live/index.m3u8"));
    }

    @Test
    public void weakFingerprintFactsDoNotMerge() {
        // 2 segments / 12s: too generic to identify a video.
        assertNull(MediaDedupe.hlsFingerprint(12, 2, "seg0.ts", "seg1.ts", true));
        assertNull(MediaDedupe.hlsFingerprint(600, 100, null, "seg99.ts", true));
        assertNull(MediaDedupe.hlsFingerprint(0, 100, "seg0.ts", "seg99.ts", true));
    }

    // ---- Required: master + variant -> one group ----

    @Test
    public void masterAndVariantAreOneGroup() {
        String master = "https://cdn.example.com/hls/movie/master.m3u8?token=1";
        String variant720 = "https://cdn.example.com/hls/movie/720/index.m3u8?token=2";
        String variant1080 = "https://other.example.net/zz/1080.m3u8";
        // Variant on another host joins only through the master relation.
        assertEquals(1, groupCount(Arrays.asList(
                keys(master, "HLS", null, null, -1, 0),
                keys(variant720, "HLS", null, master, -1, 0),
                keys(variant1080, "HLS", null, master, -1, 0))));
    }

    @Test
    public void unionFindJoinsTransitively() {
        List<Set<String>> items = Arrays.asList(
                new HashSet<>(Arrays.asList("a", "b")),
                new HashSet<>(Arrays.asList("b", "c")),
                new HashSet<>(Arrays.asList("d")));
        List<List<Integer>> groups = MediaDedupe.unionGroups(items);
        assertEquals(2, groups.size());
        assertEquals(Arrays.asList(0, 1), groups.get(0));
        assertEquals(Arrays.asList(2), groups.get(1));
    }

    // ---- MP4 size + filename ----

    @Test
    public void mp4SameSizeAndNameMergesAcrossHosts() {
        String a = "https://cdn1.example.com/v/the_big_movie_2024.mp4?token=1";
        String b = "https://cdn2.example.net/zz9/the_big_movie_2024.mp4?token=2";
        assertEquals(1, groupCount(Arrays.asList(
                keys(a, "MP4", null, null, 734_003_200L, 0),
                keys(b, "MP4", null, null, 734_003_200L, 0))));
        // Different size: different file, no merge.
        assertEquals(2, groupCount(Arrays.asList(
                keys(a, "MP4", null, null, 734_003_200L, 0),
                keys(b, "MP4", null, null, 100_000_000L, 0))));
    }

    @Test
    public void mp4GenericNameNeedsSizeAndDuration() {
        assertNull(MediaDedupe.mp4MergeKey(
                "https://x.example.com/video.mp4", 50_000_000L, 0));
        assertEquals(
                MediaDedupe.mp4MergeKey("https://a.example.com/video.mp4", 50_000_000L, 3600),
                MediaDedupe.mp4MergeKey("https://b.example.net/video.mp4", 50_000_000L, 3600));
        assertTrue(MediaDedupe.isGenericFilename("video.mp4"));
        assertTrue(MediaDedupe.isGenericFilename("index.mp4"));
        assertTrue(MediaDedupe.isGenericFilename("123456.mp4"));
        assertFalse(MediaDedupe.isGenericFilename("the_big_movie_2024.mp4"));
        assertNull(MediaDedupe.mp4MergeKey(
                "https://x.example.com/the_big_movie.mp4", -1, 3600));
    }

    // ---- Junk / Others ----

    @Test
    public void junkClassificationNeedsKnownFacts() {
        assertTrue(MediaDedupe.isJunk("MP4", 500_000, 0));
        assertFalse(MediaDedupe.isJunk("MP4", 5_000_000, 0));
        assertFalse(MediaDedupe.isJunk("MP4", -1, 0)); // unknown stays main
        assertTrue(MediaDedupe.isJunk("HLS", -1, 12));
        assertFalse(MediaDedupe.isJunk("HLS", -1, 3600));
        assertFalse(MediaDedupe.isJunk("HLS", -1, 0)); // unknown stays main
        assertFalse(MediaDedupe.isJunk("DASH", 100, 5));
        // Live window (24s) is never junk; same length VOD is.
        assertFalse(MediaDedupe.isJunk("HLS", -1, 24, true));
        assertTrue(MediaDedupe.isJunk("HLS", -1, 24, false));
        assertFalse(MediaDedupe.isJunk("DASH", -1, 24, true));
    }

    // ---- Expired ----

    @Test
    public void onlyDefinitiveStatusesExpire() {
        assertTrue(MediaDedupe.isExpiredStatus(403));
        assertTrue(MediaDedupe.isExpiredStatus(404));
        assertTrue(MediaDedupe.isExpiredStatus(410));
        assertFalse(MediaDedupe.isExpiredStatus(500));
        assertFalse(MediaDedupe.isExpiredStatus(429));
        assertFalse(MediaDedupe.isExpiredStatus(200));
        assertFalse(MediaDedupe.isExpiredStatus(0));
    }

    // ---- Sort: playing > master > size desc > unknown; junk last ----

    @Test
    public void sortOrderPlayingMasterSizeJunk() {
        // playing beats master
        assertTrue(MediaDedupe.compareRank(true, false, -1, false,
                false, true, 999, false) < 0);
        // master beats bigger non-master
        assertTrue(MediaDedupe.compareRank(false, true, 10, false,
                false, false, 999_999, false) < 0);
        // larger first, unknown size after known
        assertTrue(MediaDedupe.compareRank(false, false, 200, false,
                false, false, 100, false) < 0);
        assertTrue(MediaDedupe.compareRank(false, false, 100, false,
                false, false, -1, false) < 0);
        // junk last even when playing-sized
        assertTrue(MediaDedupe.compareRank(false, false, -1, false,
                true, true, 999_999, true) < 0);
    }

    @Test
    public void filenameExtraction() {
        assertEquals("movie.mp4",
                MediaDedupe.filenameOf("https://x.example.com/a/movie.mp4?token=1#f"));
        assertEquals("", MediaDedupe.filenameOf("https://x.example.com/a/"));
        List<String> sanity = new ArrayList<>();
        sanity.add(MediaDedupe.filenameOf(null));
        assertEquals("", sanity.get(0));
    }
}
