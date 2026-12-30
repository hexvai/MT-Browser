package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

public class InspectorLogTest {

    private static String encryptedEnvelope() {
        byte[] raw = new byte[48];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 37 + 11);
        }
        String blob = Base64.getEncoder().encodeToString(raw);
        return "{\"data\":\"" + blob + "\"}";
    }

    @Test
    public void apiEntryRecordedWithBadge() {
        InspectorLog log = new InspectorLog();
        InspectorLog.Entry e = log.addApi("https://api.example.com/v1/user",
                "POST", 200, InspectorLog.Source.FETCH, "x-a: 1", "content-type: application/json",
                "{\"q\":1}", "{\"name\":\"mt\"}", "application/json",
                13, false, 1_000L);
        assertNotNull(e);
        assertEquals("JSON", e.badge());
        assertEquals(1, log.size());
    }

    @Test
    public void interceptPlaceholderReplacedByJsEntry() {
        InspectorLog log = new InspectorLog();
        log.addIntercept("https://api.example.com/v1/user", "GET",
                "accept: application/json", 1_000L);
        assertEquals(1, log.size());
        log.addApi("https://api.example.com/v1/user", "GET", 200,
                InspectorLog.Source.XHR, null, null, null,
                "{\"ok\":true}", "application/json", 11, false, 1_500L);
        assertEquals(1, log.size());
        assertEquals(200, log.snapshot().get(0).status);
    }

    @Test
    public void interceptSkippedWhenJsEntryExists() {
        InspectorLog log = new InspectorLog();
        log.addApi("https://api.example.com/a", "GET", 200,
                InspectorLog.Source.FETCH, null, null, null, "{}",
                "application/json", 2, false, 1_000L);
        assertNull(log.addIntercept("https://api.example.com/a", "GET",
                null, 1_200L));
        assertEquals(1, log.size());
    }

    @Test
    public void decryptedAttachesToEncryptedResponse() {
        InspectorLog log = new InspectorLog();
        InspectorLog.Entry e = log.addApi("https://api.example.com/secure",
                "POST", 200, InspectorLog.Source.FETCH, null, null, null,
                encryptedEnvelope(), "application/json", 100, false, 1_000L);
        assertEquals("Encrypted", e.badge());
        InspectorLog.Entry attached = log.addPlaintext(
                "{\"secret\":\"value\",\"n\":42}", "CryptoJS AES.decrypt (site JS)",
                false, "https://example.com/", 2_000L);
        assertNotNull(attached);
        assertEquals(e.seq, attached.seq);
        assertEquals("Decrypted", e.badge());
        assertTrue(e.decryptedBody.contains("secret"));
        assertEquals(1, log.size());
    }

    @Test
    public void plainJsonParseRepeatDropped() {
        InspectorLog log = new InspectorLog();
        log.addApi("https://api.example.com/a", "GET", 200,
                InspectorLog.Source.FETCH, null, null, null,
                "{\"name\":\"mt\"}", "application/json", 13, false, 1_000L);
        assertNull(log.addPlaintext("{\"name\":\"mt\"}", "JSON.parse (site JS)",
                false, "https://example.com/", 1_500L));
        assertEquals(1, log.size());
    }

    @Test
    public void standaloneDecryptedWhenNoMatch() {
        InspectorLog log = new InspectorLog();
        InspectorLog.Entry e = log.addPlaintext("{\"from\":\"wasm-less js\"}",
                "WebCrypto subtle.decrypt (site JS)", false,
                "https://example.com/app", 1_000L);
        assertNotNull(e);
        assertEquals("Decrypted", e.badge());
        assertEquals(InspectorLog.Source.DECRYPTED, e.source);
    }

    @Test
    public void pauseBlocksCapture() {
        InspectorLog log = new InspectorLog();
        log.paused = true;
        assertNull(log.addApi("https://api.example.com/a", "GET", 200,
                InspectorLog.Source.FETCH, null, null, null, "{}",
                "application/json", 2, false, 1_000L));
        assertEquals(0, log.size());
    }

    @Test
    public void ringCapsEntries() {
        InspectorLog log = new InspectorLog();
        for (int i = 0; i < InspectorLog.MAX_ENTRIES + 50; i++) {
            log.addApi("https://api.example.com/" + i, "GET", 200,
                    InspectorLog.Source.FETCH, null, null, null, "{}",
                    "application/json", 2, false, 1_000L + i);
        }
        assertEquals(InspectorLog.MAX_ENTRIES, log.size());
    }

    @Test
    public void filtersWork() {
        InspectorLog log = new InspectorLog();
        log.addApi("https://api.example.com/plain", "GET", 200,
                InspectorLog.Source.FETCH, null, null, null, "{\"a\":1}",
                "application/json", 7, false, 1_000L);
        log.addApi("https://api.example.com/secure", "POST", 403,
                InspectorLog.Source.XHR, null, null, null,
                encryptedEnvelope(), "application/json", 100, false, 2_000L);
        List<InspectorLog.Entry> all = log.snapshot();
        assertEquals(2, InspectorLog.filter(all, "",
                InspectorLog.Filter.API).size());
        assertEquals(1, InspectorLog.filter(all, "",
                InspectorLog.Filter.JSON).size());
        assertEquals(1, InspectorLog.filter(all, "",
                InspectorLog.Filter.ENCRYPTED).size());
        assertEquals(0, InspectorLog.filter(all, "",
                InspectorLog.Filter.DECRYPTED).size());
        assertEquals(1, InspectorLog.filter(all, "secure",
                InspectorLog.Filter.ALL).size());
    }

    @Test
    public void bodyTruncatedAtCap() {
        InspectorLog log = new InspectorLog();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < InspectorLog.MAX_BODY_CHARS + 1000; i++) {
            big.append('x');
        }
        InspectorLog.Entry e = log.addApi("https://api.example.com/big",
                "GET", 200, InspectorLog.Source.FETCH, null, null, null,
                big.toString(), "text/plain", big.length(), false, 1_000L);
        assertNotNull(e);
        assertEquals(InspectorLog.MAX_BODY_CHARS, e.responseBody.length());
        assertTrue(e.truncated);
    }
}
