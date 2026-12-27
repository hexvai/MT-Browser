package com.mt.browser;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SitePermissionsTest {

    @Test
    public void originNormalization() {
        assertEquals("https://example.com",
                SitePermissions.normalizeOrigin("https://Example.COM/path?q=1"));
        assertEquals("http://192.168.1.1:8080",
                SitePermissions.normalizeOrigin("http://192.168.1.1:8080/admin"));
        assertEquals("", SitePermissions.normalizeOrigin("javascript:alert(1)"));
        assertEquals("", SitePermissions.normalizeOrigin("example.com"));
    }

    @Test
    public void allowBlockRevoke() {
        Map<String, SitePermissions.Site> sites = new HashMap<>();
        SitePermissions.set(sites, "https://a.com", SitePermissions.CAMERA,
                SitePermissions.ALLOW, 1L);
        SitePermissions.set(sites, "https://a.com", SitePermissions.LOCATION,
                SitePermissions.BLOCK, 2L);
        assertEquals(SitePermissions.ALLOW,
                SitePermissions.state(sites, "https://a.com", SitePermissions.CAMERA));
        assertEquals(SitePermissions.BLOCK,
                SitePermissions.state(sites, "https://a.com", SitePermissions.LOCATION));
        assertEquals(SitePermissions.ASK,
                SitePermissions.state(sites, "https://a.com", SitePermissions.MICROPHONE));
        SitePermissions.set(sites, "https://a.com", SitePermissions.CAMERA,
                SitePermissions.ASK, 3L);
        SitePermissions.set(sites, "https://a.com", SitePermissions.LOCATION,
                SitePermissions.ASK, 3L);
        assertTrue(sites.isEmpty());
    }
}
