package com.mt.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PublicSuffixTest {

    @Test
    public void multiLabelSuffixes() {
        assertEquals("example.co.uk", PublicSuffix.registrableDomain("www.example.co.uk"));
        assertEquals("example.co.uk", PublicSuffix.registrableDomain("example.co.uk"));
        assertEquals("co.uk", PublicSuffix.registrableDomain("co.uk"));
        assertEquals("example.com.bd", PublicSuffix.registrableDomain("www.example.com.bd"));
        assertEquals("example.com", PublicSuffix.registrableDomain("a.b.example.com"));
    }

    @Test
    public void privateSuffixes() {
        assertEquals("user.github.io", PublicSuffix.registrableDomain("www.user.github.io"));
        assertEquals("user.github.io", PublicSuffix.registrableDomain("user.github.io"));
        assertFalse(PublicSuffix.sameSite("a.github.io", "b.github.io"));
        assertTrue(PublicSuffix.sameSite("www.user.github.io", "cdn.user.github.io"));
    }

    @Test
    public void wildcardAndExceptionRules() {
        // *.kawasaki.jp with !city.kawasaki.jp
        assertEquals("city.kawasaki.jp",
                PublicSuffix.registrableDomain("www.city.kawasaki.jp"));
        assertEquals("city.kawasaki.jp",
                PublicSuffix.registrableDomain("city.kawasaki.jp"));
        assertEquals("foo.kawasaki.jp", PublicSuffix.registrableDomain("foo.kawasaki.jp"));
        assertEquals("www.foo.kawasaki.jp",
                PublicSuffix.registrableDomain("www.foo.kawasaki.jp"));
        // *.ck
        assertEquals("example.ck", PublicSuffix.registrableDomain("example.ck"));
        assertEquals("www.example.ck", PublicSuffix.registrableDomain("www.example.ck"));
    }

    @Test
    public void sameSiteUsesRegistrableDomain() {
        assertTrue(PublicSuffix.sameSite("a.example.co.uk", "b.example.co.uk"));
        assertFalse(PublicSuffix.sameSite("example.co.uk", "other.co.uk"));
        assertTrue(PublicSuffix.sameSite("cdn.example.com", "www.example.com"));
        assertFalse(PublicSuffix.sameSite("example.com", "example.net"));
    }

    @Test
    public void edgeCases() {
        assertEquals("192.168.1.1", PublicSuffix.registrableDomain("192.168.1.1"));
        assertEquals("::1", PublicSuffix.registrableDomain("[::1]"));
        assertEquals("localhost", PublicSuffix.registrableDomain("localhost"));
        assertEquals("intranet", PublicSuffix.registrableDomain("intranet"));
        assertEquals("example.com", PublicSuffix.registrableDomain("WWW.Example.COM."));
        assertEquals("example.zzz", PublicSuffix.registrableDomain("www.example.zzz"));
        assertEquals("", PublicSuffix.registrableDomain(null));
        assertEquals("", PublicSuffix.registrableDomain(""));
    }

    @Test
    public void punycodeMatchesUnicodeRule() {
        // xn--55qx5d.cn is the punycode form of a unicode public suffix in the list.
        assertEquals("example.\u516c\u53f8.cn",
                PublicSuffix.registrableDomain("www.example.xn--55qx5d.cn"));
    }
}
