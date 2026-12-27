package com.mt.browser;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * DASH segment hiding: an MPD's own init/segment files (including ones
 * captured before the MPD was parsed, with refreshed tokens, from any
 * representation) must leave the media list, while a separate video on the
 * same host must stay. Generic BaseURL alone hides nothing.
 */
public class DashManifestTest {

    private static final String MPD_URL =
            "https://cdn.example.com/dash/movie/manifest.mpd?token=abc";

    private static final String MPD =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\""
                    + " mediaPresentationDuration=\"PT1H30M\">\n"
                    + "  <BaseURL>https://media.example.net/vod/movie/</BaseURL>\n"
                    + "  <Period>\n"
                    + "    <AdaptationSet mimeType=\"video/mp4\">\n"
                    + "      <SegmentTemplate initialization=\"$RepresentationID$/init.mp4\""
                    + " media=\"$RepresentationID$/seg-$Number%05d$.m4s\" startNumber=\"1\"/>\n"
                    + "      <Representation id=\"v1080\" bandwidth=\"5000000\" width=\"1920\" height=\"1080\"/>\n"
                    + "      <Representation id=\"v720\" bandwidth=\"2500000\" width=\"1280\" height=\"720\"/>\n"
                    + "    </AdaptationSet>\n"
                    + "    <AdaptationSet mimeType=\"audio/mp4\">\n"
                    + "      <SegmentTemplate initialization=\"audio/$RepresentationID$-init.m4a\""
                    + " media=\"audio/$RepresentationID$-$Number$.m4a\"/>\n"
                    + "      <Representation id=\"a128\" bandwidth=\"128000\"/>\n"
                    + "    </AdaptationSet>\n"
                    + "  </Period>\n"
                    + "</MPD>";

    @Test
    public void hidesInitAndNumberedSegmentsAcrossRepresentations() {
        DashManifest.Parsed parsed = DashManifest.parse(MPD, MPD_URL);
        assertEquals(3, parsed.representationCount);
        assertTrue(parsed.matcherCount() > 0);
        // Init + media segments, every representation, token query ignored.
        assertTrue(parsed.matches(
                "https://media.example.net/vod/movie/v1080/init.mp4?token=xyz"));
        assertTrue(parsed.matches(
                "https://media.example.net/vod/movie/v1080/seg-00042.m4s?sig=1"));
        assertTrue(parsed.matches(
                "https://media.example.net/vod/movie/v720/seg-00001.m4s"));
        assertTrue(parsed.matches(
                "https://media.example.net/vod/movie/audio/a128-init.m4a"));
        assertTrue(parsed.matches(
                "https://media.example.net/vod/movie/audio/a128-17.m4a?token=t"));
    }

    @Test
    public void numberPaddingIsEnforced() {
        DashManifest.Parsed parsed = DashManifest.parse(MPD, MPD_URL);
        // $Number%05d$ means at least five digits.
        assertFalse(parsed.matches(
                "https://media.example.net/vod/movie/v1080/seg-42.m4s"));
        assertTrue(parsed.matches(
                "https://media.example.net/vod/movie/v1080/seg-100042.m4s"));
    }

    @Test
    public void preCapturedSegmentsAreRemovedAfterParse() {
        // Captured before the MPD was seen/parsed; filtering the existing
        // list once the parse lands removes them retroactively.
        List<String> captured = Arrays.asList(
                "https://media.example.net/vod/movie/audio/a128-3.m4a?token=old",
                "https://media.example.net/vod/movie/v720/init.mp4",
                "https://cdn.example.com/other/trailer.mp4");
        DashManifest.Parsed parsed = DashManifest.parse(MPD, MPD_URL);
        assertEquals(Arrays.asList("https://cdn.example.com/other/trailer.mp4"),
                parsed.filterOutSegments(captured));
    }

    @Test
    public void separateVideoSameHostStays() {
        DashManifest.Parsed parsed = DashManifest.parse(MPD, MPD_URL);
        // Same host as the segments, different path: not part of the MPD.
        assertFalse(parsed.matches(
                "https://media.example.net/vod/other-movie/full.mp4"));
        assertFalse(parsed.matches(
                "https://media.example.net/vod/movie/poster.mp4"));
        // Unknown representation id under the same directory is not hidden:
        // matchers carry the exact RepresentationIDs from the MPD.
        assertFalse(parsed.matches(
                "https://media.example.net/vod/movie/v999/seg-00001.m4s"));
        // The MPD itself and HLS playlists never match.
        assertFalse(parsed.matches(MPD_URL));
        assertFalse(parsed.matches(
                "https://media.example.net/vod/movie/v1080/index.m3u8"));
    }

    @Test
    public void genericBaseUrlAloneHidesNothing() {
        String mpd = "<MPD><BaseURL>https://media.example.net/</BaseURL>"
                + "<Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation id=\"v1\" bandwidth=\"1000000\"/>"
                + "</AdaptationSet></Period></MPD>";
        DashManifest.Parsed parsed = DashManifest.parse(mpd, MPD_URL);
        assertEquals(0, parsed.matcherCount());
        assertFalse(parsed.matches("https://media.example.net/anything.mp4"));
        assertFalse(parsed.matches("https://media.example.net/vod/movie.mp4"));
    }

    @Test
    public void relativeBaseUrlHierarchyResolves() {
        String mpdUrl = "https://cdn.example.com/root/manifest.mpd";
        String mpd = "<MPD><BaseURL>assets/</BaseURL>"
                + "<Period><BaseURL>../media/</BaseURL>"
                + "<AdaptationSet mimeType=\"video/mp4\">"
                + "<BaseURL>movie1/</BaseURL>"
                + "<SegmentTemplate initialization=\"init-$RepresentationID$.mp4\""
                + " media=\"chunk-$RepresentationID$-$Time$.m4v\"/>"
                + "<Representation id=\"v1\" bandwidth=\"800000\"/>"
                + "</AdaptationSet></Period></MPD>";
        DashManifest.Parsed parsed = DashManifest.parse(mpd, mpdUrl);
        // root/assets/ + ../media/ + movie1/ = root/media/movie1/
        assertTrue(parsed.matches(
                "https://cdn.example.com/root/media/movie1/init-v1.mp4?token=z"));
        assertTrue(parsed.matches(
                "https://cdn.example.com/root/media/movie1/chunk-v1-900000.m4v"));
        assertFalse(parsed.matches(
                "https://cdn.example.com/root/assets/media/movie1/init-v1.mp4"));
    }

    @Test
    public void segmentListAndSegmentBaseExactUrls() {
        String mpd = "<MPD><Period>"
                + "<AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation id=\"v1\" bandwidth=\"1000000\">"
                + "<SegmentList><Initialization sourceURL=\"v1/init.mp4\"/>"
                + "<SegmentURL media=\"v1/seg1.mp4\"/>"
                + "<SegmentURL media=\"v1/seg2.mp4\"/></SegmentList>"
                + "</Representation></AdaptationSet>"
                + "<AdaptationSet mimeType=\"audio/mp4\">"
                + "<Representation id=\"a1\" bandwidth=\"64000\">"
                + "<SegmentBase><Initialization sourceURL=\"a1/init.m4a\"/>"
                + "</SegmentBase></Representation></AdaptationSet>"
                + "</Period></MPD>";
        DashManifest.Parsed parsed = DashManifest.parse(mpd, MPD_URL);
        assertTrue(parsed.matches(
                "https://cdn.example.com/dash/movie/v1/init.mp4?token=q"));
        assertTrue(parsed.matches("https://cdn.example.com/dash/movie/v1/seg2.mp4"));
        assertTrue(parsed.matches("https://cdn.example.com/dash/movie/a1/init.m4a"));
        assertFalse(parsed.matches("https://cdn.example.com/dash/movie/v1/seg3.mp4"));
        assertFalse(parsed.matches("https://cdn.example.com/dash/movie/other.mp4"));
    }

    @Test
    public void representationBaseUrlFileIsExactOnly() {
        String mpd = "<MPD><Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation id=\"v1\" bandwidth=\"1000000\">"
                + "<BaseURL>https://media.example.net/files/movie-1080.mp4</BaseURL>"
                + "</Representation></AdaptationSet></Period></MPD>";
        DashManifest.Parsed parsed = DashManifest.parse(mpd, MPD_URL);
        assertTrue(parsed.matches(
                "https://media.example.net/files/movie-1080.mp4?token=1"));
        assertFalse(parsed.matches(
                "https://media.example.net/files/movie-720.mp4"));
    }

    @Test
    public void bandwidthVariableAndRootTemplateSpecificity() {
        String mpd = "<MPD><Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<SegmentTemplate media=\"dash/$Bandwidth$/segment-$Number$.webm\"/>"
                + "<Representation id=\"v1\" bandwidth=\"2500000\"/>"
                + "</AdaptationSet></Period></MPD>";
        DashManifest.Parsed parsed = DashManifest.parse(mpd, MPD_URL);
        assertTrue(parsed.matches(
                "https://cdn.example.com/dash/movie/dash/2500000/segment-9.webm"));
        assertFalse(parsed.matches(
                "https://cdn.example.com/dash/movie/dash/999/segment-9.webm"));

        // A root-level $Number$.mp4 template is too generic to hide on.
        String generic = "<MPD><BaseURL>https://media.example.net/</BaseURL>"
                + "<Period><AdaptationSet>"
                + "<SegmentTemplate media=\"$Number$.mp4\"/>"
                + "<Representation id=\"v1\" bandwidth=\"1\"/>"
                + "</AdaptationSet></Period></MPD>";
        DashManifest.Parsed genericParsed = DashManifest.parse(generic, MPD_URL);
        assertEquals(0, genericParsed.matcherCount());
        assertFalse(genericParsed.matches("https://media.example.net/123.mp4"));
    }

    @Test
    public void malformedAndHostileInputYieldsNoMatchers() {
        assertEquals(0, DashManifest.parse(null, MPD_URL).matcherCount());
        assertEquals(0, DashManifest.parse("", MPD_URL).matcherCount());
        assertEquals(0, DashManifest.parse("<MPD>", MPD_URL).matcherCount());
        // DOCTYPE/entities are never expanded (regex parse, no XXE surface).
        String xxe = "<!DOCTYPE MPD [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                + "<MPD><Period><AdaptationSet>"
                + "<SegmentTemplate media=\"&xxe;/seg-$Number$.mp4\"/>"
                + "<Representation id=\"v1\" bandwidth=\"1\"/>"
                + "</AdaptationSet></Period></MPD>";
        DashManifest.Parsed parsed = DashManifest.parse(xxe, MPD_URL);
        assertFalse(parsed.matches("https://cdn.example.com/etc/passwd/seg-1.mp4"));
        assertFalse(parsed.matches("file:///etc/passwd"));
    }
}
