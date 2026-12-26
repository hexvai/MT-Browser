package com.mt.browser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FilterEngineTest {

    private static FilterEngine engine(String... lists) {
        FilterEngine engine = new FilterEngine();
        for (String list : lists) {
            engine.addFilterList(list);
        }
        return engine;
    }

    // ------------------------------------------------------------------
    // $badfilter
    // ------------------------------------------------------------------

    @Test
    public void badfilterAfterTarget() {
        FilterEngine e = engine("||ads.example.com^\n||ads.example.com^$badfilter\n");
        assertFalse(e.isBlockedWithPageHost(
                "https://ads.example.com/banner.js", "news.example.org", false));
    }

    @Test
    public void badfilterBeforeTargetAndAcrossLists() {
        FilterEngine e = engine("||ads.example.com^$badfilter\n",
                "||ads.example.com^\n");
        assertFalse(e.isBlockedWithPageHost(
                "https://ads.example.com/banner.js", "news.example.org", false));

        FilterEngine e2 = engine("||ads.example.com^\n",
                "||ads.example.com^$badfilter\n");
        assertFalse(e2.isBlockedWithPageHost(
                "https://ads.example.com/banner.js", "news.example.org", false));
    }

    @Test
    public void badfilterMustMatchOptions() {
        FilterEngine e = engine(
                "||ads.example.com^$script\n||ads.example.com^$badfilter\n");
        // Different options: the $script rule stays.
        assertTrue(e.isBlockedWithPageHost(
                "https://ads.example.com/banner.js", "news.example.org", false));

        FilterEngine e2 = engine(
                "||ads.example.com^$script\n||ads.example.com^$script,badfilter\n");
        assertFalse(e2.isBlockedWithPageHost(
                "https://ads.example.com/banner.js", "news.example.org", false));
    }

    @Test
    public void badfilterCanDisableAnException() {
        String rules = "||tracker.example.net^\n"
                + "@@||tracker.example.net^$domain=news.example.com\n";
        FilterEngine e = engine(rules);
        assertFalse(e.isBlockedWithPageHost(
                "https://tracker.example.net/pixel", "news.example.com", false));

        FilterEngine e2 = engine(rules
                + "@@||tracker.example.net^$domain=news.example.com,badfilter\n");
        assertTrue(e2.isBlockedWithPageHost(
                "https://tracker.example.net/pixel", "news.example.com", false));
    }

    @Test
    public void badfilterGenericRegexRule() {
        FilterEngine e = engine("/ads[0-9]+\\.js/\n/ads[0-9]+\\.js/$badfilter\n");
        assertFalse(e.isBlockedWithPageHost(
                "https://cdn.example.org/ads42.js", "news.example.org", false));
    }

    @Test
    public void badfilterRemoveparamRule() {
        FilterEngine e = engine("||example.com^$removeparam=utm_*\n"
                + "||example.com^$removeparam=utm_*,badfilter\n");
        assertEquals("https://example.com/?utm_source=x",
                e.cleanUrl("https://example.com/?utm_source=x", null));
    }

    @Test
    public void badfilterSurvivesBinaryCache() throws Exception {
        FilterEngine e = engine("||ads.example.com^$badfilter\n"
                + "||example.org^$removeparam=fbclid\n");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        e.writeTo(new DataOutputStream(bytes));

        FilterEngine restored = new FilterEngine();
        restored.readFrom(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        // The disabled rule is still suppressed when a later list adds it.
        restored.addFilterList("||ads.example.com^\n");
        assertFalse(restored.isBlockedWithPageHost(
                "https://ads.example.com/banner.js", "news.example.org", false));
        assertEquals("https://example.org/?a=1",
                restored.cleanUrl("https://example.org/?fbclid=x&a=1", null));
    }

    // ------------------------------------------------------------------
    // First/third party via PSL
    // ------------------------------------------------------------------

    @Test
    public void thirdPartyUsesPublicSuffixList() {
        FilterEngine e = engine("||ads.user.github.io^$third-party\n");
        assertFalse(e.isBlockedWithPageHost(
                "https://ads.user.github.io/a.js", "www.user.github.io", false));
        assertTrue(e.isBlockedWithPageHost(
                "https://ads.user.github.io/a.js", "www.other.github.io", false));
    }

    // ------------------------------------------------------------------
    // $removeparam
    // ------------------------------------------------------------------

    @Test
    public void removeparamExactAndWildcard() {
        FilterEngine e = engine("*$removeparam=utm_*,removeparam=fbclid\n");
        assertEquals("https://example.com/post?id=7#top",
                e.cleanUrl("https://example.com/post?utm_source=x&id=7&fbclid=y#top", null));
    }

    @Test
    public void removeparamRegexWithCommaAndDollar() {
        FilterEngine e = engine("*$removeparam=/^(x{1,2})$/\n");
        assertEquals("https://example.com/?xxx=1",
                e.cleanUrl("https://example.com/?x=1&xx=2&xxx=1", null));
    }

    @Test
    public void removeparamExceptionWhitelists() {
        FilterEngine e = engine("*$removeparam=utm_*\n"
                + "@@||example.com^$removeparam=utm_source\n");
        assertEquals("https://example.com/?utm_source=keep",
                e.cleanUrl("https://example.com/?utm_source=keep&utm_medium=drop", null));
    }

    @Test
    public void removeparamTildeSpecWhitelists() {
        FilterEngine e = engine("||example.com^$removeparam=utm_*|~utm_source\n");
        assertEquals("https://example.com/?utm_source=keep",
                e.cleanUrl("https://example.com/?utm_source=keep&utm_medium=drop", null));
    }

    @Test
    public void removeparamBareRemovesAll() {
        FilterEngine e = engine("||example.com^$removeparam\n");
        assertEquals("https://example.com/path#frag",
                e.cleanUrl("https://example.com/path?a=1&b=2#frag", null));
    }

    @Test
    public void removeparamDomainAndParty() {
        FilterEngine e = engine("||example.com^$removeparam=fbclid,domain=news.example.org\n");
        assertEquals("https://example.com/?a=1",
                e.cleanUrl("https://example.com/?fbclid=x&a=1", "www.news.example.org"));
        assertEquals("https://example.com/?fbclid=x&a=1",
                e.cleanUrl("https://example.com/?fbclid=x&a=1", "other.example.org"));

        FilterEngine third = engine("||example.com^$removeparam=fbclid,third-party\n");
        assertEquals("https://example.com/?a=1",
                third.cleanUrl("https://example.com/?fbclid=x&a=1", "news.example.org"));
        assertEquals("https://example.com/?fbclid=x&a=1",
                third.cleanUrl("https://example.com/?fbclid=x&a=1", "sub.example.com"));
    }

    @Test
    public void removeparamSubresourceTypedRuleDoesNotCleanNavigation() {
        FilterEngine e = engine("||example.com^$xhr,removeparam=caid\n");
        assertEquals("https://example.com/?caid=x",
                e.cleanUrl("https://example.com/?caid=x", null));
    }

    @Test
    public void removeparamNoOpWhenAbsent() {
        FilterEngine e = engine("*$removeparam=utm_*\n");
        String url = "https://example.com/post?id=7";
        assertEquals(url, e.cleanUrl(url, null));
        assertEquals("https://example.com/post",
                e.cleanUrl("https://example.com/post", null));
    }

    // ------------------------------------------------------------------
    // RemoveParams directly
    // ------------------------------------------------------------------

    @Test
    public void stripPreservesOrderEncodingAndFragment() {
        assertEquals("https://example.com/?b=hello%20world&a=1#x?y=2",
                RemoveParams.strip(
                        "https://example.com/?utm_source=x&b=hello%20world&a=1#x?y=2",
                        Collections.singletonList("utm_*"), Collections.emptyList()));
    }

    @Test
    public void stripMatchesEncodedNamesAndNameValue() {
        assertEquals("https://example.com/?a=1",
                RemoveParams.strip("https://example.com/?utm%5Fsource=x&a=1",
                        Collections.singletonList("utm_*"), Collections.emptyList()));
        assertEquals("https://example.com/?ref=keep",
                RemoveParams.strip("https://example.com/?ref=ad&ref=keep",
                        Collections.singletonList("ref=ad"), Collections.emptyList()));
        assertEquals("https://example.com/?b=2",
                RemoveParams.strip("https://example.com/?a=1&b=2",
                        Arrays.asList("a"), Arrays.asList("b")));
    }
}
