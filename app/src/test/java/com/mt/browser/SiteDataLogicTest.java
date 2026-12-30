package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SiteDataLogicTest {

    @Test
    public void parseCookiesHandlesPairsAndEmpties() {
        List<SiteDataLogic.CookieEntry> cookies =
                SiteDataLogic.parseCookies("a=1; session=abc=def; empty=; flag");
        assertEquals(4, cookies.size());
        assertEquals("a", cookies.get(0).name);
        assertEquals("abc=def", cookies.get(1).value);
        assertEquals("", cookies.get(2).value);
        assertEquals("flag", cookies.get(3).name);
        assertTrue(SiteDataLogic.parseCookies(null).isEmpty());
        assertTrue(SiteDataLogic.parseCookies("  ").isEmpty());
    }

    @Test
    public void mergeCookiesFirstValueWins() {
        List<SiteDataLogic.CookieEntry> merged = SiteDataLogic.mergeCookies(Arrays.asList(
                SiteDataLogic.parseCookies("a=1; b=2"),
                SiteDataLogic.parseCookies("a=9; c=3")));
        assertEquals(3, merged.size());
        assertEquals("1", merged.get(0).value);
    }

    @Test
    public void deletionStringsCoverDomainAndPathVariants() {
        List<String> deletions = SiteDataLogic.deletionCookieStrings(
                "sid", "www.example.com", "example.com", "/account/page");
        assertTrue(deletions.contains(
                "sid=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/"));
        assertTrue(deletions.stream().anyMatch(d -> d.contains("domain=.example.com")));
        assertTrue(deletions.stream().anyMatch(d -> d.contains("domain=www.example.com")));
        assertTrue(deletions.stream().anyMatch(d -> d.contains("path=/account/")));
        assertTrue(deletions.stream().anyMatch(d -> d.contains("path=/account/page")));
        assertTrue(SiteDataLogic.deletionCookieStrings("", "example.com", "", "/").isEmpty());
    }

    @Test
    public void domainDerivation() {
        assertEquals("www.example.com",
                SiteDataLogic.hostOf("https://www.Example.com:8443/x?y=1"));
        assertEquals("example.com", SiteDataLogic.normalizeDomain("https://example.com/path"));
        assertEquals("example.com", SiteDataLogic.normalizeDomain(".example.com"));
        assertEquals("", SiteDataLogic.normalizeDomain("not a domain"));
        assertEquals("", SiteDataLogic.normalizeDomain("nodot"));
        assertEquals(Arrays.asList("https://example.com/", "https://www.example.com/"),
                SiteDataLogic.cookieQueryUrls("example.com"));
        assertEquals(Collections.singletonList("https://www.example.com/"),
                SiteDataLogic.cookieQueryUrls("www.example.com"));
        assertEquals(Arrays.asList("a.com", "b.com"), SiteDataLogic.domainsFromUrls(
                Arrays.asList("https://a.com/x", "https://b.com/", "https://a.com/y"), 10));
    }

    @Test
    public void maskingSensitiveValues() {
        assertTrue(SiteDataLogic.looksSensitive("auth_token", "x"));
        assertTrue(SiteDataLogic.looksSensitive("data",
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signaturepart"));
        assertFalse(SiteDataLogic.looksSensitive("theme", "dark"));
        String masked = SiteDataLogic.displayValue("session", "supersecretvalue", false, 160);
        assertFalse(masked.contains("supersecretvalue"));
        assertTrue(SiteDataLogic.displayValue("session", "supersecretvalue", true, 160)
                .contains("supersecretvalue"));
        assertEquals("dark", SiteDataLogic.displayValue("theme", "dark", false, 160));
    }

    @Test
    public void sizesAndFilter() {
        assertEquals("512 B", SiteDataLogic.formatBytes(512));
        assertEquals("1.5 KB", SiteDataLogic.formatBytes(1536));
        assertEquals("2.00 MB", SiteDataLogic.formatBytes(2L * 1024 * 1024));
        assertEquals("—", SiteDataLogic.formatBytes(-1));
        assertEquals(10L, SiteDataLogic.entryBytes("ab", "cde"));
        assertTrue(SiteDataLogic.matchesFilter("", "anything"));
        assertTrue(SiteDataLogic.matchesFilter("TOK", "auth_token"));
        assertFalse(SiteDataLogic.matchesFilter("zzz", "auth_token"));
    }
}
