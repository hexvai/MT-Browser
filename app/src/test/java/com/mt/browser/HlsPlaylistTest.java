package com.mt.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Master playlist structure: variants, audio renditions, I-frame playlists. */
public class HlsPlaylistTest {

    private static final String MASTER =
            "#EXTM3U\n"
            + "#EXT-X-VERSION:6\n"
            + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\","
            + "LANGUAGE=\"en\",DEFAULT=YES,URI=\"audio/en.m3u8\"\n"
            + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"Bangla\","
            + "LANGUAGE=\"bn\",URI=\"https://cdn.example.com/audio/bn.m3u8?token=1\"\n"
            + "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"sub\",NAME=\"EN\",URI=\"sub/en.m3u8\"\n"
            + "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=86000,RESOLUTION=1280x720,"
            + "URI=\"iframes/720.m3u8\"\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,"
            + "CODECS=\"avc1.4d401f,mp4a.40.2\",AUDIO=\"aud\"\n"
            + "360/index.m3u8\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,"
            + "CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"aud\"\n"
            + "720/index.m3u8?token=abc\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,AUDIO=\"aud\"\n"
            + "/hls/movie/1080/index.m3u8\n";

    @Test
    public void masterParsesVariantsAudioAndIframes() {
        HlsPlaylist.Parsed parsed = HlsPlaylist.parse(
                MASTER, "https://cdn.example.com/hls/movie/master.m3u8");
        assertTrue(parsed.isMaster());
        assertEquals(3, parsed.variants.size());
        assertEquals("https://cdn.example.com/hls/movie/360/index.m3u8",
                parsed.variants.get(0).url);
        assertEquals(720, parsed.variants.get(1).height);
        assertEquals("720p", parsed.variants.get(1).qualityLabel());
        assertEquals("https://cdn.example.com/hls/movie/1080/index.m3u8",
                parsed.variants.get(2).url);

        assertEquals(2, parsed.audioRenditions().size());
        assertEquals("English", parsed.audioRenditions().get(0).name);
        assertEquals("en", parsed.audioRenditions().get(0).language);
        assertTrue(parsed.audioRenditions().get(0).isDefault);
        assertEquals("https://cdn.example.com/hls/movie/audio/en.m3u8",
                parsed.audioRenditions().get(0).url);
        assertEquals(1, parsed.iframeCount());
    }

    @Test
    public void cheapestVariantIsLowestBandwidth() {
        HlsPlaylist.Parsed parsed = HlsPlaylist.parse(
                MASTER, "https://cdn.example.com/hls/movie/master.m3u8");
        assertEquals(360, parsed.cheapestVariant().height);
    }

    @Test
    public void mediaPlaylistFacts() {
        String media = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n"
                + "#EXTINF:6.006,\nseg-0000.ts\n"
                + "#EXTINF:6.006,\nseg-0001.ts\n"
                + "#EXTINF:3.5,\nseg-0002.ts\n"
                + "#EXT-X-ENDLIST\n";
        HlsPlaylist.Parsed parsed = HlsPlaylist.parse(
                media, "https://cdn.example.com/hls/movie/720/index.m3u8");
        assertFalse(parsed.isMaster());
        assertEquals(3, parsed.segmentCount);
        assertEquals(15.512, parsed.durationSec, 0.001);
        assertEquals("seg-0000.ts", parsed.firstSegment);
        assertEquals("seg-0002.ts", parsed.lastSegment);
        assertTrue(parsed.hasEndList);
        assertNull(parsed.cheapestVariant());
    }

    @Test
    public void malformedInputYieldsEmptyParse() {
        assertFalse(HlsPlaylist.parse(null, "https://x.example.com/a.m3u8").isMaster());
        assertEquals(0, HlsPlaylist.parse("not a playlist", null).segmentCount);
        // Non-http URIs are dropped, never resolved into items.
        HlsPlaylist.Parsed parsed = HlsPlaylist.parse(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nfile:///etc/passwd\n",
                "https://x.example.com/master.m3u8");
        assertEquals(0, parsed.variants.size());
    }
}
