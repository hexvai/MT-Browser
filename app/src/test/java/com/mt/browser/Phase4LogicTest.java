package com.mt.browser;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Phase 4 pure logic: reader, translation, web app manifest. */
public class Phase4LogicTest {

    // ------------------------------------------------------------- reader

    private ReaderHtml.Article sampleArticle() {
        ReaderHtml.Article article = new ReaderHtml.Article();
        article.title = "A Title";
        article.byline = "Jane Doe";
        article.date = "2026-12-30";
        article.url = "https://example.com/story";
        article.domain = "example.com";
        article.blocks.add(new ReaderHtml.Block("p",
                "First paragraph with several words in it for counting.", "", ""));
        article.blocks.add(new ReaderHtml.Block("li", "one item", "", ""));
        article.blocks.add(new ReaderHtml.Block("img", "",
                "https://cdn.example.com/a.jpg", "A photo"));
        return article;
    }

    @Test
    public void readerPlainTextAndStats() {
        ReaderHtml.Article article = sampleArticle();
        String text = ReaderLogic.toPlainText(article);
        assertTrue(text.startsWith("A Title\nJane Doe · 2026-12-30 · example.com"));
        assertTrue(text.contains("https://example.com/story"));
        assertTrue(text.contains("- one item"));
        assertTrue(text.contains("[A photo]"));
        assertEquals(11, ReaderLogic.wordCount(article));
        assertEquals(1, ReaderLogic.readingMinutes(article));
    }

    @Test
    public void readerDisplayClamps() {
        assertEquals(1.3f, ReaderLogic.clampLineSpacing(0.5f), 0.001f);
        assertEquals(2.2f, ReaderLogic.clampLineSpacing(9f), 0.001f);
        assertEquals(ReaderLogic.DEFAULT_LINE_SPACING,
                ReaderLogic.clampLineSpacing(Float.NaN), 0.001f);
        assertEquals(480, ReaderLogic.clampWidth(100));
        assertEquals(900, ReaderLogic.clampWidth(5000));
        String html = ReaderHtml.buildDocument(sampleArticle(),
                ReaderHtml.THEME_DARK, 18, 2.0f, 560);
        assertTrue(html.contains("line-height:2.00"));
        assertTrue(html.contains("max-width:560px"));
    }

    @Test
    public void readerFallbackNeedsRealText() {
        StringBuilder visible = new StringBuilder("Home\nMenu\n");
        for (int i = 0; i < 6; i++) {
            visible.append("This is a reasonably long sentence of body text "
                    + "that a reader would actually want to read here.\n");
        }
        ReaderHtml.Article article = ReaderLogic.fallbackArticle(
                "T", "https://example.com/", "example.com", visible.toString());
        assertNotNull(article);
        assertTrue(article.fallback);
        assertEquals(6, article.blocks.size());
        assertNull(ReaderLogic.fallbackArticle("T", "u", "d", "Home\nMenu\n"));
        assertNull(ReaderLogic.fallbackArticle("T", "u", "d", null));
    }

    @Test
    public void savedArticleRoundTrip() {
        ReaderLogic.Saved saved = new ReaderLogic.Saved();
        saved.id = 42;
        saved.savedAt = 123456;
        saved.article = sampleArticle();
        saved.article.title = "Quote \"and\" newline\nnext";
        String json = ReaderLogic.serializeSaved(
                Collections.singletonList(saved));
        List<ReaderLogic.Saved> parsed = ReaderLogic.deserializeSaved(json);
        assertEquals(1, parsed.size());
        assertEquals(42, parsed.get(0).id);
        assertEquals(saved.article.title, parsed.get(0).article.title);
        assertEquals(3, parsed.get(0).article.blocks.size());
        assertEquals("A photo", parsed.get(0).article.blocks.get(2).alt);
        assertTrue(ReaderLogic.deserializeSaved("not json").isEmpty());
        assertTrue(ReaderLogic.deserializeSaved(null).isEmpty());
    }

    // --------------------------------------------------------- translation

    @Test
    public void languageDetection() {
        assertEquals("en", TranslateLogic.detectLanguage("en-US", "x"));
        assertEquals("bn", TranslateLogic.detectLanguage("",
                "আমি বাংলায় কথা বলি এবং এটি একটি পরীক্ষা বাক্য।"));
        assertEquals("hi", TranslateLogic.detectLanguage("",
                "मैं हिंदी में बात करता हूँ और यह एक परीक्षण वाक्य है।"));
        assertEquals("ar", TranslateLogic.detectLanguage("",
                "أنا أتحدث العربية وهذه جملة اختبارية طويلة بما يكفي"));
        assertEquals("ja", TranslateLogic.detectLanguage("",
                "これはテストです。日本語の文章をここに書きます。"));
        assertEquals("en", TranslateLogic.detectLanguage("",
                "The quick brown fox and the dog are in the house with "
                        + "the people that was for you"));
        assertEquals("es", TranslateLogic.detectLanguage("",
                "El perro y la casa de los amigos en un pueblo con una "
                        + "historia que no es para las personas"));
        assertEquals("", TranslateLogic.detectLanguage("", "hi"));
        assertEquals("", TranslateLogic.baseCode("not a lang!"));
        assertEquals("zh", TranslateLogic.baseCode("zh_CN"));
    }

    @Test
    public void libreWireFormat() {
        String body = TranslateLogic.libreRequestBody(
                Arrays.asList("Hello", "Say \"hi\""), "", "bn", "secret");
        assertTrue(body.contains("\"q\":[\"Hello\",\"Say \\\"hi\\\"\"]"));
        assertTrue(body.contains("\"source\":\"auto\""));
        assertTrue(body.contains("\"target\":\"bn\""));
        assertTrue(body.contains("\"api_key\":\"secret\""));
        String noKey = TranslateLogic.libreRequestBody(
                Collections.singletonList("Hello"), "en", "bn", "");
        assertFalse(noKey.contains("api_key"));

        assertEquals(Arrays.asList("হ্যালো"),
                TranslateLogic.parseLibreResponse(
                        "{\"translatedText\":\"হ্যালো\"}", 1));
        assertEquals(Arrays.asList("a", "b"),
                TranslateLogic.parseLibreResponse(
                        "{\"translatedText\":[\"a\",\"b\"]}", 2));
        assertNull(TranslateLogic.parseLibreResponse(
                "{\"translatedText\":[\"a\"]}", 2));
        assertNull(TranslateLogic.parseLibreResponse("{\"error\":\"x\"}", 1));
        assertEquals("Invalid API key", TranslateLogic.libreError(
                "{\"error\":\"Invalid API key\"}"));
        assertEquals("bn", TranslateLogic.parseLibreDetect(
                "[{\"confidence\":90,\"language\":\"bn\"}]"));
        assertEquals("", TranslateLogic.parseLibreDetect("{}"));
    }

    @Test
    public void translationBatchingAndEndpoint() {
        List<String> texts = Arrays.asList("aaaa", "bbbb", "cccc", "dddd");
        List<List<Integer>> batches = TranslateLogic.batches(texts, 2, 100);
        assertEquals(2, batches.size());
        assertEquals(Arrays.asList(0, 1), batches.get(0));
        assertEquals(4, TranslateLogic.batches(texts, 10, 5).size());
        assertTrue(TranslateLogic.batches(
                Collections.emptyList(), 10, 10).isEmpty());
        assertEquals("https://translate.example.com",
                TranslateLogic.cleanEndpoint(
                        " https://translate.example.com/translate/ "));
        assertEquals("", TranslateLogic.cleanEndpoint("ftp://x"));
        assertEquals("", TranslateLogic.cleanEndpoint(""));
        assertEquals("translate.example.com",
                TranslateLogic.hostOf("https://translate.example.com:5000/x"));
    }

    // ------------------------------------------------------------- web apps

    @Test
    public void manifestParseAndIconPick() {
        String json = "{"
                + "\"name\":\"Example App\",\"short_name\":\"Example\","
                + "\"start_url\":\"/app/?src=pwa\",\"display\":\"standalone\","
                + "\"theme_color\":\"#123456\","
                + "\"icons\":["
                + "{\"src\":\"icon-192.png\",\"sizes\":\"192x192\","
                + "\"type\":\"image/png\",\"purpose\":\"any\"},"
                + "{\"src\":\"icon-512.png\",\"sizes\":\"512x512\","
                + "\"type\":\"image/png\",\"purpose\":\"maskable\"},"
                + "{\"src\":\"icon.svg\",\"sizes\":\"any\","
                + "\"type\":\"image/svg+xml\"}]}";
        WebAppLogic.Manifest manifest = WebAppLogic.parse(json,
                "https://example.com/manifest.webmanifest");
        assertNotNull(manifest);
        assertTrue(manifest.eligible());
        assertEquals("Example", manifest.displayName());
        assertEquals("https://example.com/app/?src=pwa", manifest.startUrl);
        assertEquals("https://example.com/app/", manifest.scope);
        assertEquals("standalone", manifest.display);
        WebAppLogic.Icon icon = WebAppLogic.pickIcon(manifest.icons);
        assertNotNull(icon);
        assertEquals("https://example.com/icon-512.png", icon.src);
        assertEquals(512, WebAppLogic.largestSize("192x192 512x512"));
        assertEquals(0, WebAppLogic.largestSize("any"));
        assertNull(WebAppLogic.parse("not json", "https://example.com/m.json"));
        WebAppLogic.Manifest bare = WebAppLogic.parse("{}",
                "https://example.com/m.json");
        assertNotNull(bare);
        assertFalse(bare.eligible());
    }

    @Test
    public void webAppScopeChecks() {
        assertTrue(WebAppLogic.inScope("https://example.com/app/page",
                "https://example.com/app/"));
        assertTrue(WebAppLogic.inScope("https://example.com/app/",
                "https://example.com/app/"));
        assertFalse(WebAppLogic.inScope("https://example.com/other",
                "https://example.com/app/"));
        assertFalse(WebAppLogic.inScope("https://sub.example.com/app/page",
                "https://example.com/app/"));
        assertFalse(WebAppLogic.inScope("http://example.com/app/page",
                "https://example.com/app/"));
        assertEquals("https://example.com/app/",
                WebAppLogic.defaultScope("https://example.com/app/index.html"));
        assertEquals(WebAppLogic.idFor("https://example.com/app/"),
                WebAppLogic.idFor("https://example.com/app/"));
    }
}
