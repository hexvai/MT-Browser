package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SslErrorLogicTest {

    @Test
    public void mainPageExactMatch() {
        assertTrue(SslErrorLogic.matchesMainPage(
                "https://expired.badssl.com/",
                "https://expired.badssl.com/"));
        // Normalization: case, default port, empty path, fragment.
        assertTrue(SslErrorLogic.matchesMainPage(
                "HTTPS://Expired.BadSSL.com:443#frag",
                "https://expired.badssl.com/"));
    }

    @Test
    public void redirectTargetQueryChangeStillMatches() {
        // Tracked before a server redirect added query parameters.
        assertTrue(SslErrorLogic.matchesMainPage(
                "https://example.com/login?next=%2Fhome&lang=en",
                "https://example.com/login"));
        assertTrue(SslErrorLogic.matchesMainPage(
                "https://example.com/login?lang=bn",
                "https://example.com/login?lang=en"));
    }

    @Test
    public void subresourceDifferentHostDoesNotMatch() {
        assertFalse(SslErrorLogic.matchesMainPage(
                "https://expired.badssl.com/image.png",
                "https://example.com/article"));
    }

    @Test
    public void subresourceSameHostDifferentPathDoesNotMatch() {
        assertFalse(SslErrorLogic.matchesMainPage(
                "https://example.com/assets/app.js",
                "https://example.com/article"));
        assertFalse(SslErrorLogic.matchesMainPage(
                "https://example.com/favicon.ico",
                "https://example.com/"));
    }

    @Test
    public void staleOldPageUrlIsNotTheTrackedUrl() {
        // view.getUrl() would still say the old page during navigation;
        // matching uses only the tracked main-page URL.
        String tracked = "https://wrong.host.badssl.com/";
        assertFalse(SslErrorLogic.matchesMainPage(
                "https://old-page.example/", tracked));
        assertTrue(SslErrorLogic.matchesMainPage(
                "https://wrong.host.badssl.com/", tracked));
    }

    @Test
    public void schemeAndPortMustMatch() {
        assertFalse(SslErrorLogic.matchesMainPage(
                "https://example.com:8443/",
                "https://example.com/"));
        assertFalse(SslErrorLogic.matchesMainPage(
                "http://example.com/",
                "https://example.com/"));
    }

    @Test
    public void nullAndGarbageNeverMatch() {
        assertFalse(SslErrorLogic.matchesMainPage(null, "https://example.com/"));
        assertFalse(SslErrorLogic.matchesMainPage("https://example.com/", null));
        assertFalse(SslErrorLogic.matchesMainPage("not a url", "https://example.com/"));
        assertFalse(SslErrorLogic.matchesMainPage("about:blank", "about:blank"));
    }

    @Test
    public void hostExtraction() {
        assertEquals("expired.badssl.com",
                SslErrorLogic.hostOf("https://expired.badssl.com:443/path?x=1"));
        assertEquals("", SslErrorLogic.hostOf(null));
        assertEquals("", SslErrorLogic.hostOf("about:blank"));
    }

    @Test
    public void reasonMappingAllCodes() {
        assertEquals("expired", SslErrorLogic.reasonKey(SslErrorLogic.SSL_EXPIRED));
        assertEquals("not_yet_valid",
                SslErrorLogic.reasonKey(SslErrorLogic.SSL_NOTYETVALID));
        assertEquals("wrong_host", SslErrorLogic.reasonKey(SslErrorLogic.SSL_IDMISMATCH));
        assertEquals("untrusted", SslErrorLogic.reasonKey(SslErrorLogic.SSL_UNTRUSTED));
        assertEquals("bad_date", SslErrorLogic.reasonKey(SslErrorLogic.SSL_DATE_INVALID));
        assertEquals("invalid", SslErrorLogic.reasonKey(SslErrorLogic.SSL_INVALID));
        assertEquals("invalid", SslErrorLogic.reasonKey(999));
    }
}
