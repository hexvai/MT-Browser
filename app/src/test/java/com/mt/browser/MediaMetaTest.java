package com.mt.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Plain JVM tests for {@link MediaMeta}; no Android dependencies. */
public class MediaMetaTest {

    private static final String DOT = " \u00B7 ";

    // ------------------------------------------------------------- fromUrl

    @Test
    public void fromUrl_formatFromExtensionIgnoringQuery() {
        assertEquals("MP4", MediaMeta.fromUrl("https://cdn.example.com/movie.mp4?token=abc", null).format);
        assertEquals("MKV", MediaMeta.fromUrl("https://cdn.example.com/movie.mkv?x=.mp4", null).format);
        assertEquals("HLS", MediaMeta.fromUrl("https://cdn.example.com/live/index.m3u8", null).format);
        assertEquals("DASH", MediaMeta.fromUrl("https://cdn.example.com/manifest.mpd#frag", null).format);
        assertEquals("WebM", MediaMeta.fromUrl("https://cdn.example.com/clip.WEBM", null).format);
        assertEquals("MP3", MediaMeta.fromUrl("https://cdn.example.com/song.mp3", null).format);
    }

    @Test
    public void fromUrl_formatFallsBackToTypeThenMedia() {
        assertEquals("HLS", MediaMeta.fromUrl("https://cdn.example.com/stream?id=1", "HLS").format);
        assertEquals("MP4", MediaMeta.fromUrl("https://cdn.example.com/file", "video/mp4").format);
        assertEquals("Media", MediaMeta.fromUrl("https://cdn.example.com/file", null).format);
        assertEquals("Media", MediaMeta.fromUrl(null, null).format);
        assertEquals("Media", MediaMeta.fromUrl(null, null).displayLine());
    }

    @Test
    public void fromUrl_qualityTokens() {
        assertEquals("1080p", MediaMeta.fromUrl("https://x.com/movie_1080p.mp4", null).quality);
        assertEquals("720p", MediaMeta.fromUrl("https://x.com/play.m3u8?quality=720p", null).quality);
        assertEquals("1080p", MediaMeta.fromUrl("https://x.com/v/1920x1080/stream.m3u8", null).quality);
        assertEquals("720p", MediaMeta.fromUrl("https://x.com/1280x720.mp4", null).quality);
        assertEquals("4K", MediaMeta.fromUrl("https://x.com/movie.4K.webm", null).quality);
        assertEquals("4K", MediaMeta.fromUrl("https://x.com/movie_uhd.mkv", null).quality);
        assertEquals("4K", MediaMeta.fromUrl("https://x.com/movie-2160p.mp4", null).quality);
        assertEquals("1440p", MediaMeta.fromUrl("https://x.com/movie_1440p.mp4", null).quality);
        assertEquals("720p", MediaMeta.fromUrl("https://x.com/720/video.mp4", null).quality);
        assertNull(MediaMeta.fromUrl("https://x.com/movie.mp4", null).quality);
    }

    @Test
    public void fromUrl_noQualityFalsePositiveInsideHashOrId() {
        assertNull(MediaMeta.fromUrl("https://x.com/v/a720f3e9b1c2.mp4", null).quality);
        assertNull(MediaMeta.fromUrl("https://x.com/abc1080def/video.mp4", null).quality);
        assertNull(MediaMeta.fromUrl("https://x.com/watch?id=123720456", null).quality);
        assertNull(MediaMeta.fromUrl("https://x.com/v/9f720p8e1a.mp4", null).quality);
    }

    @Test
    public void fromUrl_bitrateAndAudioQuality() {
        MediaMeta audio = MediaMeta.fromUrl("https://x.com/song_128kbps.mp3", null);
        assertEquals("MP3", audio.format);
        assertEquals("128 kbps", audio.quality);
        assertEquals(128_000, audio.bitrateBps);
        assertEquals("MP3" + DOT + "128 kbps", audio.displayLine());

        MediaMeta video = MediaMeta.fromUrl("https://x.com/clip_2.5mbps.mp4", null);
        assertEquals(2_500_000, video.bitrateBps);
        assertNull(video.quality);
        assertEquals("MP4" + DOT + "2.5 Mbps", video.displayLine());

        assertEquals(800_000, MediaMeta.fromUrl("https://x.com/v-800kbps.m3u8", null).bitrateBps);
    }

    @Test
    public void fromUrl_neverInventsSizeOrVariants() {
        MediaMeta meta = MediaMeta.fromUrl("https://x.com/movie_1080p.mp4", null);
        assertEquals(-1, meta.sizeBytes);
        assertFalse(meta.sizeEstimated);
        assertEquals(0, meta.variantCount);
    }

    // ----------------------------------------------------------------- HLS

    @Test
    public void parseHls_masterPlaylist() {
        String playlist = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n"
                + "360/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720\n"
                + "720/index.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=4500000,BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\"\n"
                + "1080/index.m3u8\n";
        MediaMeta meta = MediaMeta.parseHls(playlist, "https://x.com/master.m3u8");
        assertEquals("HLS", meta.format);
        assertEquals("1080p", meta.quality);
        assertEquals(3, meta.variantCount);
        assertEquals(5_000_000, meta.bitrateBps);
        assertEquals(-1, meta.sizeBytes);
        assertEquals("HLS" + DOT + "1080p" + DOT + "3 qualities" + DOT + "5 Mbps",
                meta.displayLine());
    }

    @Test
    public void parseHls_mediaPlaylistHasNoQualityOrSize() {
        String playlist = "#EXTM3U\n"
                + "#EXT-X-TARGETDURATION:10\n"
                + "#EXTINF:10.0,\nseg0.ts\n"
                + "#EXTINF:10.0,\nseg1.ts\n"
                + "#EXT-X-ENDLIST\n";
        MediaMeta meta = MediaMeta.parseHls(playlist, "https://x.com/index.m3u8");
        assertEquals("HLS", meta.format);
        assertNull(meta.quality);
        assertEquals(0, meta.variantCount);
        assertEquals(-1, meta.sizeBytes);
        assertEquals("HLS", meta.displayLine());
    }

    @Test
    public void parseHls_mediaPlaylistEstimatesSizeWhenBitrateKnown() {
        String playlist = "#EXTM3U\n"
                + "#EXTINF:10.0,\nseg0.ts\n"
                + "#EXTINF:10.0,\nseg1.ts\n"
                + "#EXTINF:5.0,\nseg2.ts\n"
                + "#EXT-X-ENDLIST\n";
        // 25s at 800 kbps (from URL) = 2,500,000 bytes.
        MediaMeta meta = MediaMeta.parseHls(playlist, "https://x.com/live_800kbps.m3u8");
        assertEquals(2_500_000, meta.sizeBytes);
        assertTrue(meta.sizeEstimated);
        assertEquals("HLS" + DOT + "800 kbps" + DOT + "~2.4 MB", meta.displayLine());
    }

    @Test
    public void parseHls_nullOrEmptyFallsBackToUrl() {
        MediaMeta meta = MediaMeta.parseHls(null, "https://x.com/a_720p.m3u8");
        assertEquals("HLS", meta.format);
        assertEquals("720p", meta.quality);
        assertEquals("HLS", MediaMeta.parseHls("", "https://x.com/stream").format);
    }

    // ---------------------------------------------------------------- DASH

    @Test
    public void parseDash_representationsAndDurationEstimate() {
        String mpd = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<MPD mediaPresentationDuration=\"PT1H2M3.5S\" type=\"static\">\n"
                + "  <Period>\n"
                + "    <AdaptationSet mimeType=\"video/mp4\">\n"
                + "      <Representation id=\"v1\" bandwidth=\"800000\" width=\"640\" height=\"360\"/>\n"
                + "      <Representation id=\"v2\" width=\"1280\" height=\"720\" bandwidth=\"2500000\"/>\n"
                + "      <Representation height=\"1080\" bandwidth=\"5000000\" id=\"v3\" width=\"1920\"/>\n"
                + "    </AdaptationSet>\n"
                + "    <AdaptationSet mimeType=\"audio/mp4\">\n"
                + "      <Representation id=\"a1\" bandwidth=\"128000\"/>\n"
                + "    </AdaptationSet>\n"
                + "  </Period>\n"
                + "</MPD>\n";
        MediaMeta meta = MediaMeta.parseDash(mpd, "https://x.com/manifest.mpd");
        assertEquals("DASH", meta.format);
        assertEquals("1080p", meta.quality);
        assertEquals(3, meta.variantCount);
        assertEquals(5_000_000, meta.bitrateBps);
        // 3723.5s * 5,000,000 bps / 8 = 2,327,187,500 bytes.
        assertEquals(2_327_187_500L, meta.sizeBytes);
        assertTrue(meta.sizeEstimated);
        assertEquals("DASH" + DOT + "1080p" + DOT + "3 qualities" + DOT + "5 Mbps"
                + DOT + "~2.2 GB", meta.displayLine());
    }

    @Test
    public void parseDash_adaptationSetDimensionFallback() {
        String mpd = "<MPD><Period>"
                + "<AdaptationSet mimeType=\"video/mp4\" maxWidth=\"1920\" maxHeight=\"1080\">"
                + "<Representation id=\"v1\" bandwidth=\"2500000\"/>"
                + "<Representation id=\"v2\" bandwidth=\"5000000\"/>"
                + "</AdaptationSet></Period></MPD>";
        MediaMeta meta = MediaMeta.parseDash(mpd, "https://x.com/manifest.mpd");
        assertEquals("1080p", meta.quality);
        assertEquals(2, meta.variantCount);
        assertEquals(5_000_000, meta.bitrateBps);
        assertEquals(-1, meta.sizeBytes);
        assertFalse(meta.sizeEstimated);
    }

    @Test
    public void parseDash_nullOrEmptyFallsBackToUrl() {
        MediaMeta meta = MediaMeta.parseDash(null, "https://x.com/manifest.mpd");
        assertEquals("DASH", meta.format);
        assertNull(meta.quality);
        assertEquals("DASH", MediaMeta.parseDash("", "https://x.com/stream").format);
    }

    // ---------------------------------------------------- size / display

    @Test
    public void formatSize_unitsAndTrimming() {
        assertEquals("0 B", MediaMeta.formatSize(0));
        assertEquals("512 B", MediaMeta.formatSize(512));
        assertEquals("1 KB", MediaMeta.formatSize(1024));
        assertEquals("1.5 KB", MediaMeta.formatSize(1536));
        assertEquals("2.5 MB", MediaMeta.formatSize(2_621_440));
        assertEquals("120 MB", MediaMeta.formatSize(125_829_120));
        assertEquals("1 GB", MediaMeta.formatSize(1_073_741_824));
    }

    @Test
    public void displayLine_omitsUnknowns() {
        assertEquals("MP4", new MediaMeta("MP4", null, -1, false, 0, 0).displayLine());
        // Single variant is not worth mentioning.
        assertEquals("HLS" + DOT + "720p",
                new MediaMeta("HLS", "720p", -1, false, 1, 0).displayLine());
        assertEquals("HLS" + DOT + "1080p" + DOT + "5 qualities" + DOT + "2.5 Mbps"
                        + DOT + "~120 MB",
                new MediaMeta("HLS", "1080p", 125_829_120, true, 5, 2_500_000).displayLine());
    }

    // -------------------------------------------------------- merge / size

    @Test
    public void withSize_setsAndClears() {
        MediaMeta meta = MediaMeta.fromUrl("https://x.com/movie_1080p.mp4", null)
                .withSize(125_829_120, false);
        assertEquals(125_829_120, meta.sizeBytes);
        assertFalse(meta.sizeEstimated);
        assertEquals("MP4" + DOT + "1080p" + DOT + "120 MB", meta.displayLine());

        MediaMeta cleared = meta.withSize(0, true);
        assertEquals(-1, cleared.sizeBytes);
        assertFalse(cleared.sizeEstimated);
    }

    @Test
    public void merge_otherWinsWhenKnown() {
        MediaMeta urlMeta = MediaMeta.fromUrl("https://x.com/movie.mp4", null);
        MediaMeta manifest = new MediaMeta("HLS", "1080p", 125_829_120, true, 5, 5_000_000);
        MediaMeta merged = urlMeta.merge(manifest);
        // Generic MP4 gives way to the more specific HLS.
        assertEquals("HLS", merged.format);
        assertEquals("1080p", merged.quality);
        assertEquals(125_829_120, merged.sizeBytes);
        assertTrue(merged.sizeEstimated);
        assertEquals(5, merged.variantCount);
        assertEquals(5_000_000, merged.bitrateBps);

        // Specific format is kept against a generic other; unknowns do not erase.
        MediaMeta kept = manifest.merge(urlMeta);
        assertEquals("HLS", kept.format);
        assertEquals("1080p", kept.quality);
        assertEquals(125_829_120, kept.sizeBytes);
        assertEquals(5, kept.variantCount);

        assertEquals("1080p", manifest.merge(null).quality);
    }

    // ----------------------------------------------------------------- live

    private static String mediaPlaylist(boolean endList) {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");
        for (int i = 0; i < 6; i++) {
            sb.append("#EXTINF:4.0,\nseg").append(i).append(".ts\n");
        }
        if (endList) sb.append("#EXT-X-ENDLIST\n");
        return sb.toString();
    }

    @Test
    public void parseHls_liveWindowIsLiveNotShortClip() {
        // 6 x 4s sliding window, no ENDLIST: live, window is not a total.
        MediaMeta meta = MediaMeta.parseHls(mediaPlaylist(false),
                "https://x.com/live_800kbps.m3u8");
        assertTrue(meta.live);
        assertEquals(0, meta.durationSec, 0.001);
        assertEquals(-1, meta.sizeBytes); // no window-size estimate
        assertFalse(meta.sizeEstimated);
        assertTrue(meta.displayLine().contains("LIVE"));
        assertFalse(MediaDedupe.isJunk("HLS", meta.sizeBytes, meta.durationSec,
                meta.live));
        // Even if a caller still holds the raw 24s window, live wins.
        assertFalse(MediaDedupe.isJunk("HLS", -1, 24, true));
    }

    @Test
    public void parseHls_vod24sWithEndListStaysJunk() {
        MediaMeta meta = MediaMeta.parseHls(mediaPlaylist(true),
                "https://x.com/clip.m3u8");
        assertFalse(meta.live);
        assertEquals(24, meta.durationSec, 0.001);
        assertTrue(MediaDedupe.isJunk("HLS", meta.sizeBytes, meta.durationSec,
                meta.live));
    }

    @Test
    public void parseHls_masterWithLiveVariantIsLive() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n"
                + "360/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720\n"
                + "720/index.m3u8\n";
        MediaMeta meta = MediaMeta.parseHls(master, "https://x.com/master.m3u8");
        assertFalse(meta.live); // master alone does not know yet
        // Sniffer path: cheapest variant parsed, live -> withLive.
        HlsPlaylist.Parsed variant = HlsPlaylist.parse(mediaPlaylist(false),
                "https://x.com/360/index.m3u8");
        assertTrue(variant.isLive());
        MediaMeta liveMaster = meta.withLive(variant.isLive());
        assertTrue(liveMaster.live);
        assertEquals(0, liveMaster.durationSec, 0.001);
        assertEquals(-1, liveMaster.sizeBytes);
        assertFalse(MediaDedupe.isJunk("HLS", liveMaster.sizeBytes,
                liveMaster.durationSec, liveMaster.live));
        // Merge also propagates live and drops window facts.
        MediaMeta merged = meta.withDuration(24).merge(
                MediaMeta.parseHls(mediaPlaylist(false), "https://x.com/360/index.m3u8"));
        assertTrue(merged.live);
        assertEquals(0, merged.durationSec, 0.001);
    }

    @Test
    public void parseDash_dynamicMpdIsLive() {
        String mpd = "<MPD type=\"dynamic\" mediaPresentationDuration=\"PT24S\">"
                + "<Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation id=\"v1\" bandwidth=\"2500000\" "
                + "width=\"1280\" height=\"720\"/>"
                + "</AdaptationSet></Period></MPD>";
        MediaMeta meta = MediaMeta.parseDash(mpd, "https://x.com/live.mpd");
        assertTrue(meta.live);
        assertEquals(0, meta.durationSec, 0.001);
        assertEquals(-1, meta.sizeBytes);
        assertTrue(meta.displayLine().contains("LIVE"));
        assertFalse(MediaDedupe.isJunk("DASH", meta.sizeBytes, meta.durationSec,
                meta.live));
    }
}
