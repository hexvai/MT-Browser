package com.mt.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ReaderHtmlTest {

    @Test
    public void escapesTextAndDropsUnsafeImages() {
        ReaderHtml.Article article = new ReaderHtml.Article();
        article.title = "<script>alert(1)</script>";
        article.domain = "example.com";
        article.heroImage = "javascript:alert(1)";
        article.blocks.add(new ReaderHtml.Block("p", "A & B <b>bold</b>", "", ""));
        article.blocks.add(new ReaderHtml.Block("img", "", "data:image/png;base64,x", "x"));
        article.blocks.add(new ReaderHtml.Block("img", "",
                "https://cdn.example.com/a.jpg", "A \"photo\""));
        String html = ReaderHtml.buildDocument(article, ReaderHtml.THEME_LIGHT, 18);
        assertFalse(html.contains("<script>"));
        assertTrue(html.contains("&lt;script&gt;"));
        assertTrue(html.contains("A &amp; B &lt;b&gt;bold&lt;/b&gt;"));
        assertFalse(html.contains("data:image"));
        assertFalse(html.contains("javascript:"));
        assertTrue(html.contains("https://cdn.example.com/a.jpg"));
        assertTrue(html.contains("A &quot;photo&quot;"));
    }

    @Test
    public void listBlocksAreGrouped() {
        ReaderHtml.Article article = new ReaderHtml.Article();
        article.blocks.add(new ReaderHtml.Block("li", "one", "", ""));
        article.blocks.add(new ReaderHtml.Block("li", "two", "", ""));
        article.blocks.add(new ReaderHtml.Block("p", "after", "", ""));
        String html = ReaderHtml.buildDocument(article, ReaderHtml.THEME_SEPIA, 30);
        assertTrue(html.contains("<ul><li>one</li><li>two</li></ul>"));
        assertTrue(html.contains("font-size:26px")); // clamped
    }

    @Test
    public void safeHttpUrlOnly() {
        assertEquals("https://example.com/a.jpg",
                ReaderHtml.safeHttpUrl(" https://example.com/a.jpg "));
        assertEquals("", ReaderHtml.safeHttpUrl("//example.com/a.jpg"));
        assertEquals("", ReaderHtml.safeHttpUrl("file:///etc/passwd"));
    }

    @Test
    public void pdfNamesSanitizedAndDeduped() {
        assertEquals("My Page.pdf", PdfNames.pdfFileName("My: Page?", "x"));
        assertEquals("page.pdf", PdfNames.pdfFileName("  ", ""));
        assertEquals("example.com.pdf", PdfNames.pdfFileName("", "example.com"));
        assertEquals("Report.pdf", PdfNames.pdfFileName("Report.pdf", ""));
        assertEquals("Report (2).pdf", PdfNames.deduped("Report.pdf", 2));
    }
}
