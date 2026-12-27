package com.mt.browser;

import org.junit.Test;

import java.util.Collections;
import java.util.HashSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class HttpsFirstTest {

    @Test
    public void upgradesPublicHttp() {
        assertEquals("https://example.com/a?b=1#x",
                HttpsFirst.upgrade("http://example.com/a?b=1#x", true, null));
        assertEquals("https://example.com/",
                HttpsFirst.upgrade("http://example.com:80/", true, null));
        assertEquals("https://user@example.com/",
                HttpsFirst.upgrade("http://user@example.com/", true, null));
    }

    @Test
    public void leavesHttpsAndDisabledAlone() {
        assertNull(HttpsFirst.upgrade("https://example.com/", true, null));
        assertNull(HttpsFirst.upgrade("http://example.com/", false, null));
        assertNull(HttpsFirst.upgrade("about:blank", true, null));
    }

    @Test
    public void exemptsLanLocalAndPorts() {
        assertNull(HttpsFirst.upgrade("http://192.168.1.1/", true, null));
        assertNull(HttpsFirst.upgrade("http://10.0.0.5/admin", true, null));
        assertNull(HttpsFirst.upgrade("http://172.16.0.1/", true, null));
        assertNull(HttpsFirst.upgrade("http://localhost:8080/", true, null));
        assertNull(HttpsFirst.upgrade("http://router.local/", true, null));
        assertNull(HttpsFirst.upgrade("http://router/", true, null));
        assertNull(HttpsFirst.upgrade("http://example.com:8080/", true, null));
        assertNull(HttpsFirst.upgrade("http://[::1]/", true, null));
    }

    @Test
    public void publicIpUpgradesAndExceptionHostDoesNot() {
        assertEquals("https://8.8.8.8/",
                HttpsFirst.upgrade("http://8.8.8.8/", true, Collections.emptySet()));
        assertNull(HttpsFirst.upgrade("http://example.com/", true,
                new HashSet<>(Collections.singletonList("example.com"))));
    }

    @Test
    public void hostOfParsesAuthority() {
        assertEquals("example.com", HttpsFirst.hostOf("https://User@Example.COM:8443/a"));
        assertEquals("192.168.1.1", HttpsFirst.hostOf("http://192.168.1.1/x"));
    }
}
