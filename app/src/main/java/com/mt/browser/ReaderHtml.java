package com.mt.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java reader article model + sanitized HTML builder.
 *
 * <p>Extraction returns structured blocks (text only, never page innerHTML);
 * this builder escapes every text node and only emits http(s) images, so the
 * reader WebView (JavaScript disabled) cannot run page script.
 */
final class ReaderHtml {

    static final int THEME_LIGHT = 0;
    static final int THEME_DARK = 1;
    static final int THEME_SEPIA = 2;

    static final class Block {
        final String type; // p, h2, h3, li, quote, img, pre
        final String text;
        final String src;
        final String alt;

        Block(String type, String text, String src, String alt) {
            this.type = type == null ? "p" : type;
            this.text = text == null ? "" : text;
            this.src = src == null ? "" : src;
            this.alt = alt == null ? "" : alt;
        }
    }

    static final class Article {
        String title = "";
        String byline = "";
        String date = "";
        String url = "";
        String domain = "";
        String heroImage = "";
        /** True when built from visible-text fallback, not structured extraction. */
        boolean fallback;
        final List<Block> blocks = new ArrayList<>();

        int textLength() {
            int total = 0;
            for (Block block : blocks) {
                total += block.text.length();
            }
            return total;
        }
    }

    private ReaderHtml() {
    }

    static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&#39;"); break;
                default: out.append(c);
            }
        }
        return out.toString();
    }

    /** Only absolute http(s) URLs survive; javascript:/data:/file: are dropped. */
    static String safeHttpUrl(String url) {
        if (url == null) {
            return "";
        }
        String value = url.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return "";
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == '"' || c == '\'' || c == '<' || c == '>') {
                return "";
            }
        }
        return value;
    }

    static String buildDocument(Article article, int theme, int fontSizeSp) {
        return buildDocument(article, theme, fontSizeSp,
                ReaderLogic.DEFAULT_LINE_SPACING, ReaderLogic.DEFAULT_WIDTH_PX);
    }

    static String buildDocument(Article article, int theme, int fontSizeSp,
                                float lineSpacing, int widthPx) {
        String bg;
        String fg;
        String muted;
        String rule;
        String quoteBg;
        if (theme == THEME_DARK) {
            bg = "#101216"; fg = "#E8EAF0"; muted = "#9AA3B2";
            rule = "#2A2F3A"; quoteBg = "#171B23";
        } else if (theme == THEME_SEPIA) {
            bg = "#F7F0DF"; fg = "#3B2F23"; muted = "#7A6A55";
            rule = "#E2D5B8"; quoteBg = "#F1E7CF";
        } else {
            bg = "#FFFFFF"; fg = "#17202B"; muted = "#5B6577";
            rule = "#E3E8F1"; quoteBg = "#F6F8FC";
        }
        int size = Math.max(14, Math.min(26, fontSizeSp));
        StringBuilder html = new StringBuilder(8192);
        html.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
                .append("<style>")
                .append("body{background:").append(bg).append(";color:").append(fg)
                .append(";font-family:Georgia,'Noto Serif',serif;font-size:").append(size)
                .append("px;line-height:")
                .append(String.format(java.util.Locale.US, "%.2f",
                        ReaderLogic.clampLineSpacing(lineSpacing)))
                .append(";margin:0;padding:24px 20px 56px;}")
                .append("main{max-width:").append(ReaderLogic.clampWidth(widthPx))
                .append("px;margin:0 auto;}")
                .append("h1{font-family:system-ui,sans-serif;font-size:1.65em;line-height:1.25;")
                .append("margin:0 0 12px;}")
                .append(".meta{font-family:system-ui,sans-serif;font-size:.82em;color:")
                .append(muted).append(";margin:0 0 20px;padding-bottom:16px;border-bottom:1px solid ")
                .append(rule).append(";}")
                .append("h2{font-family:system-ui,sans-serif;font-size:1.3em;margin:1.4em 0 .5em;}")
                .append("h3{font-family:system-ui,sans-serif;font-size:1.12em;margin:1.3em 0 .45em;}")
                .append("p{margin:0 0 1em;} ul{margin:0 0 1em;padding-left:1.3em;}")
                .append("li{margin:0 0 .45em;}")
                .append("blockquote{margin:1em 0;padding:12px 16px;background:").append(quoteBg)
                .append(";border-left:3px solid ").append(rule).append(";}")
                .append("pre{white-space:pre-wrap;font-size:.85em;background:").append(quoteBg)
                .append(";padding:12px;border-radius:8px;overflow-x:auto;}")
                .append("img{max-width:100%;height:auto;border-radius:10px;display:block;")
                .append("margin:18px auto;}")
                .append("figure{margin:0;} figcaption{font-family:system-ui,sans-serif;")
                .append("font-size:.8em;color:").append(muted).append(";text-align:center;}")
                .append("</style></head><body><main>");
        if (!article.title.isEmpty()) {
            html.append("<h1>").append(escape(article.title)).append("</h1>");
        }
        StringBuilder meta = new StringBuilder();
        if (!article.byline.isEmpty()) {
            meta.append(escape(article.byline));
        }
        if (!article.date.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(escape(article.date));
        }
        if (!article.domain.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(escape(article.domain));
        }
        if (meta.length() > 0) {
            html.append("<p class=\"meta\">").append(meta).append("</p>");
        }
        if (article.fallback) {
            html.append("<p class=\"meta\">Simplified extraction: this page "
                    + "did not expose a clear article structure.</p>");
        }
        String hero = safeHttpUrl(article.heroImage);
        if (!hero.isEmpty()) {
            html.append("<img src=\"").append(escape(hero)).append("\" alt=\"\">");
        }
        boolean inList = false;
        for (Block block : article.blocks) {
            boolean isItem = "li".equals(block.type);
            if (isItem && !inList) {
                html.append("<ul>");
                inList = true;
            } else if (!isItem && inList) {
                html.append("</ul>");
                inList = false;
            }
            switch (block.type) {
                case "h2":
                    html.append("<h2>").append(escape(block.text)).append("</h2>");
                    break;
                case "h3":
                    html.append("<h3>").append(escape(block.text)).append("</h3>");
                    break;
                case "li":
                    html.append("<li>").append(escape(block.text)).append("</li>");
                    break;
                case "quote":
                    html.append("<blockquote>").append(escape(block.text))
                            .append("</blockquote>");
                    break;
                case "pre":
                    html.append("<pre>").append(escape(block.text)).append("</pre>");
                    break;
                case "img": {
                    String src = safeHttpUrl(block.src);
                    if (!src.isEmpty() && !src.equals(hero)) {
                        html.append("<figure><img src=\"").append(escape(src))
                                .append("\" alt=\"").append(escape(block.alt)).append("\">");
                        if (!block.alt.isEmpty()) {
                            html.append("<figcaption>").append(escape(block.alt))
                                    .append("</figcaption>");
                        }
                        html.append("</figure>");
                    }
                    break;
                }
                default:
                    if (!block.text.trim().isEmpty()) {
                        html.append("<p>").append(escape(block.text)).append("</p>");
                    }
            }
        }
        if (inList) {
            html.append("</ul>");
        }
        html.append("</main></body></html>");
        return html.toString();
    }
}
