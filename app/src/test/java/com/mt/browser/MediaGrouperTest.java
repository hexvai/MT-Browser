package com.mt.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * MediaGrouper must merge quality/format versions of one video and must
 * never merge different videos that merely share a host/CDN pattern.
 * When unsure it returns a key unique to the URL, so the negative cases
 * below are the important ones.
 */
public class MediaGrouperTest {

    private static String key(String url) {
        return MediaGrouper.groupKey(url, null, null);
    }

    private static String key(String url, String type) {
        return MediaGrouper.groupKey(url, type, null);
    }

    private static void assertMerge(String... urls) {
        String first = key(urls[0]);
        for (int i = 1; i < urls.length; i++) {
            assertEquals(urls[0] + " should group with " + urls[i],
                    first, key(urls[i]));
        }
    }

    private static void assertSeparate(String a, String b) {
        assertNotEquals(a + " must not group with " + b, key(a), key(b));
    }

    // ---- Positive: versions of one video merge ----

    @Test
    public void qualitySuffixInStemMerges() {
        assertMerge(
                "https://cdn.example.com/v/movie_1080p.mp4",
                "https://cdn.example.com/v/movie_720p.mp4",
                "https://cdn.example.com/v/movie_480.mp4",
                "https://cdn.example.com/v/movie.mp4",
                "https://cdn.example.com/v/movie-hd.mp4",
                "https://cdn.example.com/v/movie_4k.mp4",
                "https://cdn.example.com/v/movie.360p.mp4");
    }

    @Test
    public void hlsVariantsInOneDirectoryMerge() {
        assertMerge(
                "https://cdn.example.com/hls/movie/master.m3u8",
                "https://cdn.example.com/hls/movie/1080p.m3u8",
                "https://cdn.example.com/hls/movie/index_720.m3u8",
                "https://cdn.example.com/hls/movie/playlist.m3u8",
                "https://cdn.example.com/hls/movie/chunklist_480p.m3u8");
    }

    @Test
    public void dashGenericManifestMergesByTypeAndExtension() {
        assertEquals(
                key("https://cdn.example.com/dash/movie/manifest.mpd"),
                key("https://cdn.example.com/dash/movie/index_720.mpd"));
        // No extension, but the type says DASH: generic stem is dropped.
        assertEquals(
                key("https://cdn.example.com/dash/movie/master", "DASH"),
                key("https://cdn.example.com/dash/movie/720", "dash"));
        assertEquals(
                key("https://cdn.example.com/hls/movie/master", "HLS"),
                key("https://cdn.example.com/hls/movie/master.m3u8"));
    }

    @Test
    public void qualityDirectorySegmentMerges() {
        assertMerge(
                "https://cdn.example.com/video/1080p/movie.mp4",
                "https://cdn.example.com/video/720p/movie.mp4",
                "https://cdn.example.com/video/movie.mp4");
        assertMerge(
                "https://cdn.example.com/hls/1080/master.m3u8",
                "https://cdn.example.com/hls/720/master.m3u8");
        assertMerge(
                "https://cdn.example.com/video/1080p_hls/movie.mp4",
                "https://cdn.example.com/video/720p-hls/movie.mp4");
        assertMerge(
                "https://cdn.example.com/movie_1080p/video.mp4",
                "https://cdn.example.com/movie_720p/video.mp4");
    }

    @Test
    public void volatileQueryParamsAreIgnored() {
        assertMerge(
                "https://cdn.example.com/v/movie.mp4?token=aaa&expires=111",
                "https://cdn.example.com/v/movie.mp4?token=bbb&expires=222",
                "https://cdn.example.com/v/movie.mp4",
                "https://cdn.example.com/v/movie.mp4?hdnts=exp=1~hmac=xyz"
                        + "&utm_source=share&fbclid=zzz&gclid=yyy",
                "https://cdn.example.com/v/movie.mp4?Signature=abc&Policy=def"
                        + "&Key-Pair-Id=GHI&sessionid=s1&cb=42");
    }

    @Test
    public void keptQueryParamsSortAndStillMerge() {
        assertMerge(
                "https://cdn.example.com/v/movie_720p.mp4?id=7&part=1&token=x",
                "https://cdn.example.com/v/movie_1080p.mp4?part=1&id=7&token=y");
    }

    @Test
    public void sameStemAcrossFormatsMerges() {
        assertMerge(
                "https://cdn.example.com/v/movie.mp4",
                "https://cdn.example.com/v/movie.webm",
                "https://cdn.example.com/v/movie_720p.mkv");
    }

    @Test
    public void dimensionsAndBitrateMerge() {
        assertMerge(
                "https://cdn.example.com/v/movie_1920x1080.mp4",
                "https://cdn.example.com/v/movie_1280x720.mp4",
                "https://cdn.example.com/v/movie_2500kbps.mp4",
                "https://cdn.example.com/v/movie_2.5mbps.mp4",
                "https://cdn.example.com/v/movie.mp4");
        assertMerge(
                "https://cdn.example.com/1920x1080/movie.mp4",
                "https://cdn.example.com/1280x720/movie.mp4");
    }

    @Test
    public void variantSuffixMerges() {
        assertMerge(
                "https://cdn.example.com/hls/movie_master.m3u8",
                "https://cdn.example.com/hls/movie_720p.m3u8",
                "https://cdn.example.com/hls/movie.m3u8");
    }

    @Test
    public void genericProgressiveSameDirectoryMerges() {
        // Chosen rule: same directory, same generic name, only a quality
        // suffix differs -> versions of one video.
        assertMerge(
                "https://cdn.example.com/v1/video.mp4",
                "https://cdn.example.com/v1/video_720p.mp4",
                "https://cdn.example.com/v1/video_1080p.webm");
    }

    @Test
    public void hostCaseDefaultPortAndFragmentDoNotSplit() {
        assertMerge(
                "https://CDN.Example.COM/v/movie_720p.mp4",
                "https://cdn.example.com:443/v/movie_1080p.mp4#t=30");
        assertMerge(
                "http://cdn.example.com/v/movie.mp4",
                "http://cdn.example.com:80/v/movie_720p.mp4");
    }

    // ---- Negative: different videos must not merge ----

    @Test
    public void differentTitlesDoNotMerge() {
        assertSeparate(
                "https://cdn.example.com/v/movie1_1080p.mp4",
                "https://cdn.example.com/v/movie2_1080p.mp4");
        assertSeparate(
                "https://cdn.example.com/v/movie_part1_720p.mp4",
                "https://cdn.example.com/v/movie_part2_720p.mp4");
    }

    @Test
    public void differentIdDirectoriesDoNotMerge() {
        assertSeparate(
                "https://cdn.example.com/videos/123/master.m3u8",
                "https://cdn.example.com/videos/456/master.m3u8");
        assertSeparate(
                "https://cdn.example.com/a/master.m3u8",
                "https://cdn.example.com/b/master.m3u8");
    }

    @Test
    public void keptQueryParamsSeparate() {
        assertSeparate(
                "https://cdn.example.com/v/movie.mp4?id=1",
                "https://cdn.example.com/v/movie.mp4?id=2");
        assertSeparate(
                "https://cdn.example.com/v/movie.mp4?id=1",
                "https://cdn.example.com/v/movie.mp4");
    }

    @Test
    public void differentHostsAndPortsDoNotMerge() {
        assertSeparate(
                "https://cdn1.example.com/v/movie_720p.mp4",
                "https://cdn2.example.com/v/movie_720p.mp4");
        assertSeparate(
                "https://cdn.example.com/v/movie.mp4",
                "https://cdn.example.com:8443/v/movie.mp4");
    }

    @Test
    public void opaqueSignedPathsDoNotMerge() {
        assertSeparate(
                "https://cdn.example.com/9f2ab41c8e7d6a5b/movie_720p.mp4",
                "https://cdn.example.com/1c3d5e7f9a2b4c6d/movie_720p.mp4");
        assertSeparate(
                "https://cdn.example.com/v/aGVsbG8td29ybGQ_720p.mp4",
                "https://cdn.example.com/v/d29ybGQtaGVsbG8_720p.mp4");
    }

    @Test
    public void genericProgressiveDifferentDirectoryOrNameDoesNotMerge() {
        assertSeparate(
                "https://cdn.example.com/v1/video.mp4",
                "https://cdn.example.com/v2/video.mp4");
        // Generic progressive stems stay in the key.
        assertSeparate(
                "https://cdn.example.com/v/master.mp4",
                "https://cdn.example.com/v/playlist.mp4");
    }

    @Test
    public void gluedQualityIsNotStripped() {
        assertSeparate(
                "https://cdn.example.com/v/movie1080p.mp4",
                "https://cdn.example.com/v/movie720p.mp4");
    }

    @Test
    public void shortStemsGetUniqueKeys() {
        assertSeparate(
                "https://cdn.example.com/v/ab_720p.mp4",
                "https://cdn.example.com/v/ab_1080p.mp4");
        assertTrue(key("https://cdn.example.com/v/ab_720p.mp4")
                .startsWith("url:"));
    }

    @Test
    public void qualityOnlyProgressiveStemsGetUniqueKeys() {
        // 720p.mp4 with no manifest type/extension: nothing identifies
        // the video, so it must not merge with 1080p.mp4 by directory.
        assertSeparate(
                "https://cdn.example.com/v/720p.mp4",
                "https://cdn.example.com/v/1080p.mp4");
    }

    @Test
    public void nonHttpAndUnparseableGetUniqueKeys() {
        assertTrue(key("blob:https://example.com/550e8400-e29b-41d4")
                .startsWith("url:"));
        assertTrue(key("data:video/mp4;base64,AAAA").startsWith("url:"));
        assertTrue(key("not a url").startsWith("url:"));
        assertTrue(key("").startsWith("url:"));
        assertTrue(MediaGrouper.groupKey(null, "HLS", "x").startsWith("url:"));
        assertSeparate(
                "blob:https://example.com/aaaaaaaa",
                "blob:https://example.com/bbbbbbbb");
    }

    @Test
    public void titleNeverMergesDifferentPaths() {
        assertNotEquals(
                MediaGrouper.groupKey(
                        "https://cdn.example.com/a/movie.mp4", null, "Same"),
                MediaGrouper.groupKey(
                        "https://cdn.example.com/b/other.mp4", null, "Same"));
    }
}
