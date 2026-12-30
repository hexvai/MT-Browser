package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class InspectorLogicTest {

    private static String b64(String text) {
        return Base64.getEncoder().encodeToString(
                text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void plainJsonClassified() {
        InspectorLogic.Classification c = InspectorLogic.classify(
                "{\"name\":\"mt\",\"items\":[1,2,3]}", "application/json");
        assertEquals(InspectorLogic.Kind.JSON, c.kind);
        assertEquals("Plain JSON", c.label);
    }

    @Test
    public void encryptedEnvelopeFieldDetected() {
        // Random-looking Base64 blob in a "data" field.
        byte[] raw = new byte[48];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 37 + 11);
        }
        String blob = Base64.getEncoder().encodeToString(raw);
        InspectorLogic.Classification c = InspectorLogic.classify(
                "{\"status\":1,\"data\":\"" + blob + "\"}", "application/json");
        assertEquals(InspectorLogic.Kind.ENCRYPTED, c.kind);
        assertEquals("data", c.encryptedField);
        assertTrue(c.label.contains("not accessible"));
    }

    @Test
    public void readableDataFieldStaysJson() {
        String blob = b64("{\"hello\":\"world\",\"value\":42}");
        InspectorLogic.Classification c = InspectorLogic.classify(
                "{\"data\":\"" + blob + "\"}", "application/json");
        assertEquals(InspectorLogic.Kind.JSON, c.kind);
    }

    @Test
    public void saltedPrefixIsEncrypted() {
        byte[] raw = new byte[40];
        System.arraycopy("Salted__".getBytes(StandardCharsets.UTF_8), 0, raw, 0, 8);
        for (int i = 8; i < raw.length; i++) {
            raw[i] = (byte) (i * 53 + 7);
        }
        String body = Base64.getEncoder().encodeToString(raw);
        assertTrue(body.startsWith("U2FsdGVkX1"));
        InspectorLogic.Classification c = InspectorLogic.classify(body, "text/plain");
        assertEquals(InspectorLogic.Kind.ENCRYPTED, c.kind);
        assertTrue(c.label.contains("Salted__"));
    }

    @Test
    public void base64JsonDecodedPreview() {
        String body = b64("{\"token\":\"abc\",\"exp\":123}");
        InspectorLogic.Classification c = InspectorLogic.classify(body, "text/plain");
        assertEquals(InspectorLogic.Kind.BASE64, c.kind);
        assertNotNull(c.decodedPreview);
        assertTrue(c.decodedPreview.contains("\"token\""));
    }

    @Test
    public void hexTextDecoded() {
        StringBuilder hex = new StringBuilder();
        for (byte b : "{\"a\":1,\"b\":\"hello world hello\"}"
                .getBytes(StandardCharsets.UTF_8)) {
            hex.append(String.format("%02x", b));
        }
        InspectorLogic.Classification c = InspectorLogic.classify(
                hex.toString(), "text/plain");
        assertEquals(InspectorLogic.Kind.HEX, c.kind);
        assertNotNull(c.decodedPreview);
    }

    @Test
    public void emptyAndText() {
        assertEquals(InspectorLogic.Kind.EMPTY,
                InspectorLogic.classify("  ", null).kind);
        assertEquals(InspectorLogic.Kind.HTML,
                InspectorLogic.classify("<html>hi</html>", "text/html").kind);
        assertEquals(InspectorLogic.Kind.TEXT,
                InspectorLogic.classify("plain words here", "text/plain").kind);
    }

    @Test
    public void prettyJsonFormatsAndRejectsInvalid() {
        String pretty = InspectorLogic.prettyJson("{\"a\":[1,{\"b\":\"x\\ny\"}],\"c\":null}");
        assertNotNull(pretty);
        assertTrue(pretty.contains("\"a\": [\n"));
        assertTrue(pretty.contains("\"b\": \"x\\ny\""));
        assertNull(InspectorLogic.prettyJson("{not json}"));
        assertNull(InspectorLogic.prettyJson("12345"));
    }

    @Test
    public void treeFlattenExpandCollapse() {
        InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(
                "{\"user\":{\"name\":\"mt\",\"tags\":[\"a\",\"b\"]},\"ok\":true}");
        assertNotNull(root);
        List<InspectorLogic.TreeRow> collapsed =
                InspectorLogic.flattenTree(root, new HashSet<>());
        // Root expanded: user + ok visible, user's children hidden.
        assertEquals(3, collapsed.size());
        Set<String> expanded = new HashSet<>();
        expanded.add("$.user");
        expanded.add("$.user.tags");
        List<InspectorLogic.TreeRow> rows =
                InspectorLogic.flattenTree(root, expanded);
        assertEquals(7, rows.size());
        assertEquals("$.user.tags[1]", rows.get(5).path);
        assertEquals("\"b\"", rows.get(5).summary());
    }

    @Test
    public void countOccurrencesCaseInsensitive() {
        assertEquals(3, InspectorLogic.countOccurrences(
                "Token token TOKEN", "token"));
        assertEquals(0, InspectorLogic.countOccurrences("abc", ""));
    }

    @Test
    public void deepJsonCappedNotCrash() {
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            deep.append("{\"a\":");
        }
        deep.append("1");
        for (int i = 0; i < 200; i++) {
            deep.append("}");
        }
        assertNull(InspectorLogic.tryParseJson(deep.toString()));
    }
}
