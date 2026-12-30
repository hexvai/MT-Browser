package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class InspectorToolsTest {

    private static InspectorLogic.JsonNode json(String text) {
        InspectorLogic.JsonNode node = InspectorLogic.tryParseJson(text);
        assertNotNull(node);
        return node;
    }

    private static InspectorLog.Entry entry(String url, String method, int status,
                                            String body, long duration, String error) {
        InspectorLog log = new InspectorLog();
        return log.addApi(url, method, status, InspectorLog.Source.FETCH,
                "authorization: Bearer secret123\nx-api-key: k\naccept: application/json",
                "content-type: application/json", null, body,
                "application/json", body == null ? -1 : body.length(),
                false, 10_000L, duration, error, -1);
    }

    // ------------------------------------------------------------- JSONPath

    @Test
    public void jsonPathBasicAndIndex() {
        InspectorLogic.JsonNode root = json(
                "{\"data\":{\"items\":[{\"id\":1},{\"id\":2}]}}");
        List<InspectorTools.PathMatch> m =
                InspectorTools.jsonPath(root, "$.data.items[1].id");
        assertEquals(1, m.size());
        assertEquals("$.data.items[1].id", m.get(0).path);
        assertEquals("2", m.get(0).copyValue());
        assertEquals(1, InspectorTools.jsonPath(root, "$.data.items[-1].id").size());
        assertEquals(2, InspectorTools.jsonPath(root, "$.data.items[*].id").size());
        assertEquals(1, InspectorTools.jsonPath(root, "$['data']['items'][0]").size());
    }

    @Test
    public void jsonPathRecursiveAndFilter() {
        InspectorLogic.JsonNode root = json(
                "{\"a\":{\"id\":1},\"list\":[{\"id\":2,\"price\":5},"
                        + "{\"id\":3,\"price\":50}]}");
        assertEquals(3, InspectorTools.jsonPath(root, "$..id").size());
        List<InspectorTools.PathMatch> m =
                InspectorTools.jsonPath(root, "$.list[?(@.price>10)]");
        assertEquals(1, m.size());
        assertEquals("$.list[1]", m.get(0).path);
        assertEquals(2, InspectorTools.jsonPath(root, "$.list[?(@.id)]").size());
        assertEquals(1, InspectorTools.jsonPath(
                json("{\"list\":[{\"n\":\"x\"},{\"n\":\"y\"}]}"),
                "$.list[?(@.n=='y')]").size());
    }

    @Test
    public void jsonPathInvalidAndEmpty() {
        InspectorLogic.JsonNode root = json("{\"a\":1}");
        assertNull(InspectorTools.jsonPath(root, "a.b"));
        assertNull(InspectorTools.jsonPath(root, "$["));
        assertTrue(InspectorTools.jsonPath(root, "$.missing").isEmpty());
        assertEquals(1, InspectorTools.jsonPath(root, "$").size());
    }

    // ------------------------------------------------------------ masking

    @Test
    public void sensitiveHeadersMasked() {
        String masked = InspectorTools.maskHeaders(
                "Authorization: Bearer abc\nCookie: s=1\nAccept: application/json\n"
                        + "X-Api-Key: k\nX-Custom: v");
        assertFalse(masked.contains("abc"));
        assertFalse(masked.contains("s=1"));
        assertTrue(masked.contains("Accept: application/json"));
        assertTrue(masked.contains("X-Custom: v"));
        assertTrue(InspectorTools.isSensitiveHeader("x-auth-token"));
        assertFalse(InspectorTools.isSensitiveHeader("content-type"));
    }

    @Test
    public void urlTokenMaskedInList() {
        String masked = InspectorTools.maskUrlForList(
                "https://api.example.com/v1?token=abc123&page=2&api_key=zzz");
        assertFalse(masked.contains("abc123"));
        assertFalse(masked.contains("zzz"));
        assertTrue(masked.contains("page=2"));
        assertEquals("/v1?token=•••",
                InspectorTools.pathOf("https://api.example.com/v1?token=abc"));
        assertEquals("api.example.com",
                InspectorTools.hostOf("https://api.example.com/v1"));
    }

    // ------------------------------------------------------------- filters

    @Test
    public void combinedFilters() {
        InspectorLog log = new InspectorLog();
        log.addApi("https://api.example.com/a", "GET", 200,
                InspectorLog.Source.FETCH, null, null, null, "{\"x\":1}",
                "application/json", 7, false, 1000, 50, null, -1);
        log.addApi("https://cdn.other.com/b", "POST", 500,
                InspectorLog.Source.XHR, null, null, null, "err",
                "text/plain", 3, false, 2000, 900, null, -1);
        log.addApi("https://api.example.com/c", "POST", 0,
                InspectorLog.Source.FETCH, null, null, null, null,
                null, -1, false, 3000, 10, "TypeError: Failed to fetch", -1);
        List<InspectorLog.Entry> all = log.snapshot();

        InspectorTools.FilterSpec spec = new InspectorTools.FilterSpec();
        spec.domain = "api.example.com";
        assertEquals(2, InspectorTools.applyFilter(all, spec).size());

        spec = new InspectorTools.FilterSpec();
        spec.method = "POST";
        spec.statusClass = "5xx";
        assertEquals(1, InspectorTools.applyFilter(all, spec).size());

        spec = new InspectorTools.FilterSpec();
        spec.statusClass = "error";
        assertEquals(1, InspectorTools.applyFilter(all, spec).size());

        spec = new InspectorTools.FilterSpec();
        spec.type = "JSON";
        assertEquals(1, InspectorTools.applyFilter(all, spec).size());

        spec = new InspectorTools.FilterSpec();
        spec.query = "cdn";
        assertEquals(1, InspectorTools.applyFilter(all, spec).size());

        assertEquals(2, InspectorTools.domainsOf(all).size());
        assertEquals(2, InspectorTools.methodsOf(all).size());
    }

    // ----------------------------------------------------------------- diff

    @Test
    public void jsonDiff() {
        InspectorLog.Entry a = entry("https://x.com/a", "GET", 200,
                "{\"id\":1,\"name\":\"mt\",\"gone\":true}", 100, null);
        InspectorLog.Entry b = entry("https://x.com/a", "GET", 200,
                "{\"id\":2,\"name\":\"mt\",\"new\":\"y\"}", 250, null);
        InspectorTools.Diff diff = InspectorTools.compare(a, b);
        assertTrue(diff.json);
        assertEquals(1, diff.added.size());
        assertTrue(diff.added.get(0).startsWith("$.new"));
        assertEquals(1, diff.removed.size());
        assertTrue(diff.removed.get(0).startsWith("$.gone"));
        assertEquals(1, diff.changed.size());
        assertTrue(diff.changed.get(0).contains("$.id"));
    }

    @Test
    public void textDiff() {
        InspectorLog.Entry a = entry("https://x.com/a", "GET", 200,
                "line1\nline2", 10, null);
        InspectorLog.Entry b = entry("https://x.com/a", "GET", 404,
                "line1\nline3", 10, null);
        InspectorTools.Diff diff = InspectorTools.compare(a, b);
        assertFalse(diff.json);
        assertEquals(1, diff.added.size());
        assertEquals(1, diff.removed.size());
    }

    // ------------------------------------------------------------------ HAR

    @Test
    public void harExportMaskedAndValid() {
        InspectorLog.Entry e = entry(
                "https://api.example.com/v1?token=abc&page=1", "POST", 201,
                "{\"ok\":true}", 123, null);
        String har = InspectorTools.buildHar(
                java.util.Collections.singletonList(e),
                "https://api.example.com/", 10_000L);
        assertNotNull(InspectorLogic.tryParseJson(har));
        assertTrue(har.contains("\"version\":\"1.2\""));
        assertTrue(har.contains("\"status\":201"));
        assertTrue(har.contains("\"time\":123"));
        assertFalse(har.contains("secret123"));
        assertFalse(har.contains("token=abc"));
        assertTrue(har.contains("•••"));
    }

    // ------------------------------------------------------- classification

    @Test
    public void htmlXmlClassification() {
        assertEquals(InspectorLogic.Kind.HTML,
                InspectorLogic.classify("<!DOCTYPE html><html></html>",
                        "text/html").kind);
        assertEquals(InspectorLogic.Kind.HTML,
                InspectorLogic.classify("<html><body>x</body></html>", null).kind);
        assertEquals(InspectorLogic.Kind.XML,
                InspectorLogic.classify("<?xml version=\"1.0\"?><root/>",
                        "application/xml").kind);
        assertEquals(InspectorLogic.Kind.XML,
                InspectorLogic.classify("<root><a/></root>",
                        "text/xml").kind);
    }

    // ------------------------------------------------------ timing / errors

    @Test
    public void timingAndErrorAnalysis() {
        InspectorLog.Entry slow = entry("https://x.com/a", "GET", 503,
                "err", 4500, null);
        List<String> lines = InspectorTools.analyze(slow);
        assertTrue(lines.toString().contains("Server error 503"));
        assertTrue(lines.toString().contains("Slow"));
        InspectorLog.Entry failed = entry("https://x.com/a", "GET", 0,
                null, 20, "XHR timeout");
        assertTrue(InspectorTools.analyze(failed).toString()
                .contains("XHR timeout"));
        assertEquals("error", InspectorTools.statusClassOf(failed));
        assertEquals("1.50 s", InspectorTools.formatDuration(1500));
        float[] f = InspectorTools.timelineFractions(5000, 1000, 0, 10000);
        assertEquals(0.5f, f[0], 0.001f);
        assertEquals(0.1f, f[1], 0.001f);
    }

    // ---------------------------------------------------- sessions / crypto

    @Test
    public void sessionsArchiveOnNavigation() {
        InspectorLog log = new InspectorLog();
        log.newSession("https://a.com/", 1000);
        log.addApi("https://a.com/api", "GET", 200, InspectorLog.Source.FETCH,
                null, null, null, "{}", "application/json", 2, false, 1100);
        log.addCrypto("Decrypted", "CryptoJS AES.decrypt", "mode CBC",
                100, 50, "{\"x\":1}", 1200);
        log.newSession("https://b.com/", 2000);
        List<InspectorLog.Session> sessions = log.sessions();
        assertEquals(2, sessions.size());
        assertTrue(sessions.get(0).current);
        assertEquals(0, sessions.get(0).entries.size());
        assertEquals("https://a.com/", sessions.get(1).pageUrl);
        assertEquals(1, sessions.get(1).entries.size());
        assertEquals(1, sessions.get(1).crypto.size());
        log.clearSession(sessions.get(1).id);
        assertEquals(1, log.sessions().size());
    }

    @Test
    public void cryptoEventCorrelatesAndCaps() {
        InspectorLog log = new InspectorLog();
        InspectorLog.Entry e = log.addApi("https://a.com/api", "GET", 200,
                InspectorLog.Source.FETCH, null, null, null, "blob",
                "text/plain", 4, false, 1000);
        InspectorLog.CryptoEvent event = log.addCrypto("Captured",
                "WebCrypto subtle.importKey",
                "format raw, algorithm AES-GCM, extractable false, usages decrypt",
                -1, -1, null, 1100);
        assertNotNull(event);
        assertEquals(e.seq, event.entrySeq);
        assertEquals(1, log.cryptoSnapshot().size());
    }

    @Test
    public void lazyTreeChildLimit() {
        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 250; i++) {
            if (i > 0) sb.append(',');
            sb.append(i);
        }
        sb.append("]}");
        InspectorLogic.JsonNode root = json(sb.toString());
        java.util.Set<String> expanded = new java.util.HashSet<>();
        expanded.add("$.items");
        List<InspectorLogic.TreeRow> rows = InspectorLogic.flattenTree(
                root, expanded, new java.util.HashMap<>(), 2000);
        // root + items + 100 children + show-more
        assertEquals(103, rows.size());
        assertTrue(rows.get(rows.size() - 1).isShowMore());
        assertEquals(150, rows.get(rows.size() - 1).hiddenCount);
    }

    @Test
    public void originValidation() {
        // Top frame matching page host: accepted.
        assertTrue(InspectorTools.originAccepted("https://example.com",
                "https://example.com/page", true, "https://example.com/"));
        // Spoofed top-frame claim from another host: dropped.
        assertFalse(InspectorTools.originAccepted("https://evil.com",
                "https://evil.com/x", true, "https://example.com/"));
        // Cross-origin iframe: accepted, labelled with its own origin.
        assertTrue(InspectorTools.originAccepted("https://ads.example.net",
                "https://ads.example.net/frame", false,
                "https://example.com/"));
        // Origin host must match frame URL host.
        assertFalse(InspectorTools.originAccepted("https://example.com",
                "https://other.com/frame", false, "https://example.com/"));
        // Non-http origin and missing origin.
        assertFalse(InspectorTools.originAccepted("javascript:alert(1)",
                "https://example.com/", true, "https://example.com/"));
        assertTrue(InspectorTools.originAccepted(null, null, true,
                "https://example.com/"));
    }

    @Test
    public void captureSourceFilterAndLabels() {
        InspectorLog log = new InspectorLog();
        log.newSession("https://example.com/", 1000);
        InspectorLog.Entry api = log.addApi("https://example.com/api", "GET",
                200, InspectorLog.Source.FETCH, null, null, null,
                "{\"a\":1}", "application/json", 7, false, 1100,
                50, null, -1, "https://example.com",
                "https://example.com/page", true);
        assertNotNull(api);
        assertEquals("JS-observed · fetch", api.captureLabel());
        assertEquals("top frame · https://example.com", api.frameLabel());
        InspectorLog.Entry nativeEntry = log.addIntercept(
                "https://example.com/doc", "GET", null, 1200);
        assertNotNull(nativeEntry);
        assertEquals("Native · WebView intercept",
                nativeEntry.captureLabel());
        // Spoofed top-frame report is dropped.
        assertNull(log.addApi("https://example.com/api2", "GET", 200,
                InspectorLog.Source.XHR, null, null, null, "{}",
                "application/json", 2, false, 1300, 10, null, -1,
                "https://evil.com", "https://evil.com/x", true));
        InspectorTools.FilterSpec spec = new InspectorTools.FilterSpec();
        spec.capture = "Native";
        List<InspectorLog.Entry> out =
                InspectorTools.applyFilter(log.snapshot(), spec);
        assertEquals(1, out.size());
        assertEquals(nativeEntry.seq, out.get(0).seq);
        spec.capture = "JS-observed";
        out = InspectorTools.applyFilter(log.snapshot(), spec);
        assertEquals(1, out.size());
        assertEquals(api.seq, out.get(0).seq);
    }

    @Test
    public void base64Score() {
        assertEquals(0, InspectorLogic.base64Score("hello world!"));
        assertTrue(InspectorLogic.base64Score(
                "U2FsdGVkX1+abcDEF1234567890+/xyzAB==") >= 80);
        assertTrue(InspectorLogic.base64Score(
                "aGVsbG8gd29ybGQh") > InspectorLogic.base64Score("abcd"));
    }
}
