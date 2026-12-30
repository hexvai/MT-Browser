package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Set;

public class UserScriptMetaTest {

    private static final String SOURCE =
            "// ==UserScript==\n"
            + "// @name        Test Script\n"
            + "// @namespace   example.test\n"
            + "// @version     1.2.3\n"
            + "// @description Does things\n"
            + "// @author      Tester\n"
            + "// @match       https://*.example.com/app/*\n"
            + "// @match       *://plain.example.org/*\n"
            + "// @include     *://legacy.example.net/*\n"
            + "// @exclude     https://*.example.com/app/admin/*\n"
            + "// @run-at      document-start\n"
            + "// @grant       GM_setValue\n"
            + "// @grant       GM_xmlhttpRequest\n"
            + "// @connect     api.example.com\n"
            + "// @connect     *.cdn.example.net\n"
            + "// @downloadURL https://example.com/test.user.js\n"
            + "// @updateURL   https://example.com/test.meta.js\n"
            + "// ==/UserScript==\n"
            + "console.log('hi');\n";

    @Test
    public void parsesMetadata() {
        UserScriptMeta.Meta meta = UserScriptMeta.parse(SOURCE);
        assertTrue(meta.hasBlock);
        assertEquals("Test Script", meta.name);
        assertEquals("example.test", meta.namespace);
        assertEquals("1.2.3", meta.version);
        assertEquals("Tester", meta.author);
        assertEquals(2, meta.matches.size());
        assertEquals(1, meta.includes.size());
        assertEquals(1, meta.excludes.size());
        assertEquals(UserScriptMeta.RunAt.DOCUMENT_START, meta.runAt);
        assertEquals("https://example.com/test.user.js", meta.downloadUrl);
        assertTrue(meta.hasGrant("GM_setValue"));
        assertFalse(meta.hasGrant("GM_getValue"));
        assertFalse(meta.grantNone());
        assertTrue(UserScriptMeta.validate(meta).isEmpty());
    }

    @Test
    public void grantNoneAndDefaults() {
        UserScriptMeta.Meta meta = UserScriptMeta.parse(
                "// ==UserScript==\n// @name X\n// @match *://*/*\n"
                        + "// @grant none\n// ==/UserScript==\n");
        assertTrue(meta.grantNone());
        assertFalse(meta.hasGrant("GM_setValue"));
        assertEquals(UserScriptMeta.RunAt.DOCUMENT_IDLE, meta.runAt);
        assertEquals(UserScriptMeta.RunAt.DOCUMENT_END,
                UserScriptMeta.parseRunAt("document-end"));
    }

    @Test
    public void matchPatterns() {
        assertTrue(UserScriptMeta.matchPattern(
                "https://*.example.com/app/*", "https://www.example.com/app/page"));
        assertTrue(UserScriptMeta.matchPattern(
                "https://*.example.com/app/*", "https://example.com/app/"));
        assertFalse(UserScriptMeta.matchPattern(
                "https://*.example.com/app/*", "http://www.example.com/app/page"));
        assertFalse(UserScriptMeta.matchPattern(
                "https://*.example.com/app/*", "https://www.example.com/other"));
        assertFalse(UserScriptMeta.matchPattern(
                "https://*.example.com/app/*", "https://evil-example.com/app/page"));
        assertTrue(UserScriptMeta.matchPattern("*://*/*", "http://a.b/c"));
        assertFalse(UserScriptMeta.matchPattern("*://*/*", "file:///etc/passwd"));
        assertFalse(UserScriptMeta.isValidMatchPattern("example.com"));
        assertFalse(UserScriptMeta.isValidMatchPattern("ftp://example.com/*"));
    }

    @Test
    public void includeExcludeAndDomainLists() {
        UserScriptMeta.Meta meta = UserScriptMeta.parse(SOURCE);
        assertTrue(UserScriptMeta.shouldRun(meta,
                "https://www.example.com/app/page", null, null));
        assertFalse(UserScriptMeta.shouldRun(meta,
                "https://www.example.com/app/admin/users", null, null));
        assertTrue(UserScriptMeta.shouldRun(meta,
                "http://legacy.example.net/x", null, null));
        assertFalse(UserScriptMeta.shouldRun(meta,
                "https://unrelated.example.io/", null, null));
        // Extra allow widens, extra deny wins over matches.
        assertTrue(UserScriptMeta.shouldRun(meta, "https://unrelated.example.io/",
                Collections.singletonList("*.example.io"), null));
        assertFalse(UserScriptMeta.shouldRun(meta,
                "https://www.example.com/app/page", null,
                Collections.singletonList("www.example.com")));
        // Regex include form.
        assertTrue(UserScriptMeta.includeMatches(
                "/example\\.com\\/item\\/\\d+/", "https://example.com/item/42"));
    }

    @Test
    public void connectValidation() {
        UserScriptMeta.Meta meta = UserScriptMeta.parse(SOURCE);
        assertTrue(UserScriptMeta.connectAllowed(meta, "https://api.example.com/v1"));
        assertTrue(UserScriptMeta.connectAllowed(meta, "https://img.cdn.example.net/a.png"));
        assertFalse(UserScriptMeta.connectAllowed(meta, "https://evil.example.com/"));
        assertFalse(UserScriptMeta.connectAllowed(meta, "file:///etc/passwd"));
        // No @connect: falls back to @match hosts only.
        UserScriptMeta.Meta noConnect = UserScriptMeta.parse(
                "// ==UserScript==\n// @name X\n// @match https://a.example.com/*\n"
                        + "// ==/UserScript==\n");
        assertTrue(UserScriptMeta.connectAllowed(noConnect, "https://a.example.com/api"));
        assertFalse(UserScriptMeta.connectAllowed(noConnect, "https://b.example.com/api"));
    }

    @Test
    public void originRulesAndGuardKey() {
        UserScriptMeta.Meta meta = UserScriptMeta.parse(SOURCE);
        Set<String> rules = UserScriptMeta.originRules(meta, null);
        assertTrue(rules.contains("https://*.example.com"));
        assertTrue(rules.contains("http://plain.example.org"));
        assertTrue(rules.contains("https://plain.example.org"));
        UserScriptMeta.Meta wild = UserScriptMeta.parse(
                "// ==UserScript==\n// @name X\n// @match *://*/*\n// ==/UserScript==\n");
        assertEquals(Collections.singleton("*"),
                UserScriptMeta.originRules(wild, null));
        assertEquals("s1|https://a.example.com/p",
                UserScriptMeta.guardKey("s1", "https://a.example.com/p#frag"));
    }

    @Test
    public void validationProblems() {
        UserScriptMeta.Meta empty = UserScriptMeta.parse("console.log(1)");
        assertFalse(UserScriptMeta.validate(empty).isEmpty());
        UserScriptMeta.Meta badGrant = UserScriptMeta.parse(
                "// ==UserScript==\n// @name X\n// @match *://a.example.com/*\n"
                        + "// @grant GM_evil\n// ==/UserScript==\n");
        assertTrue(UserScriptMeta.validate(badGrant).toString().contains("GM_evil"));
        assertTrue(UserScriptMeta.isSupportedGrant("GM.xmlHttpRequest"));
        assertEquals(Arrays.asList("a.com", "*.b.com"),
                UserScriptMeta.splitList("a.com, *.b.com\n"));
    }
}
