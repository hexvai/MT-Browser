package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ProfilesPrivacyTest {

    @Test
    public void namespacesKeepDefaultLegacyAndSuffixCustom() {
        assertEquals("", BrowserProfiles.suffix("default"));
        assertEquals("", BrowserProfiles.suffix("private"));
        assertEquals("_pabc", BrowserProfiles.suffix("pabc"));
        assertEquals("mt_bookmarks", BrowserProfiles.prefsName("mt_bookmarks", "default"));
        assertEquals("mt_bookmarks_pabc",
                BrowserProfiles.prefsName("mt_bookmarks", "pabc"));
        assertNull(BrowserProfiles.webProfileName("default"));
        assertEquals("incognito", BrowserProfiles.webProfileName("private"));
        assertEquals("mt_profile_pabc", BrowserProfiles.webProfileName("pabc"));
    }

    @Test
    public void profileNamesCleanedAndDuplicatesRejected() {
        assertEquals("Work Profile", BrowserProfiles.cleanName("  Work   Profile "));
        assertEquals("", BrowserProfiles.cleanName("   "));
        assertEquals("", BrowserProfiles.cleanName(null));
        List<BrowserProfiles.Profile> profiles = Arrays.asList(
                new BrowserProfiles.Profile("default", "Default", true),
                new BrowserProfiles.Profile("p1", "Work", false));
        assertTrue(BrowserProfiles.nameTaken(profiles, "work", null));
        assertFalse(BrowserProfiles.nameTaken(profiles, "work", "p1"));
        assertFalse(BrowserProfiles.nameTaken(profiles, "School", null));
        assertTrue(BrowserProfiles.isolationNote(false).contains("shared"));
        assertTrue(BrowserProfiles.isolationNote(true).contains("separate cookies"));
    }

    @Test
    public void thirdPartyUsesRegistrableDomain() {
        assertFalse(PrivacyLogic.isThirdParty("www.example.com", "cdn.example.com"));
        assertFalse(PrivacyLogic.isThirdParty("example.com", "example.com"));
        assertTrue(PrivacyLogic.isThirdParty("www.example.com", "tracker.net"));
        assertTrue(PrivacyLogic.isThirdParty("news.example.co.uk", "ads.other.co.uk"));
        assertFalse(PrivacyLogic.isThirdParty("news.example.co.uk", "cdn.example.co.uk"));
        assertEquals("cdn.example.com",
                PrivacyLogic.hostOf("https://user@cdn.example.com:8443/a.js?x=1"));
        assertNull(PrivacyLogic.hostOf("about:blank"));
    }

    @Test
    public void summaryAggregatesBlockedAndAllowed() {
        List<PageResourceLog.Entry> entries = Arrays.asList(
                new PageResourceLog.Entry(1, 0, "https://example.com/", "GET",
                        true, false, false, null, null),
                new PageResourceLog.Entry(2, 0, "https://cdn.example.com/a.js", "GET",
                        false, false, false, null, null),
                new PageResourceLog.Entry(3, 0, "https://tracker.net/p.gif", "GET",
                        false, true, false, null, null),
                new PageResourceLog.Entry(4, 0, "https://ads.tracker.net/b.js", "GET",
                        false, false, false, null, null),
                new PageResourceLog.Entry(5, 0, "https://example.com/ad.png", "GET",
                        false, true, false, null, null));
        PrivacyLogic.ThirdPartySummary summary =
                PrivacyLogic.summarize("www.example.com", entries, 8);
        assertEquals(4, summary.total);
        assertEquals(2, summary.thirdParty);
        assertEquals(1, summary.thirdPartyBlocked);
        assertEquals(1, summary.thirdPartyAllowed);
        assertEquals(1, summary.firstPartyBlocked);
        assertEquals(1, summary.topDomains.size());
        assertEquals("tracker.net", summary.topDomains.get(0).getKey());
    }

    @Test
    public void cookieCountsAndTopCounts() {
        assertEquals(0, PrivacyLogic.cookieCount(null));
        assertEquals(0, PrivacyLogic.cookieCount(""));
        assertEquals(3, PrivacyLogic.cookieCount("a=1; b=two=2; c="));
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("a.com", 2);
        counts.put("b.com", 9);
        counts.put("c.com", 5);
        List<Map.Entry<String, Integer>> top = PrivacyLogic.topCounts(counts, 2);
        assertEquals("b.com", top.get(0).getKey());
        assertEquals("c.com", top.get(1).getKey());
    }
}
