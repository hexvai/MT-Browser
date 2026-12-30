package com.mt.browser;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java reader helpers (Phase 4): plain-text export, reading stats,
 * fallback article building, display-option clamps and saved-article
 * serialization. No Android or org.json dependency so JVM tests cover it;
 * deserialization reuses the inspector's strict JSON parser.
 */
final class ReaderLogic {

    static final float MIN_LINE_SPACING = 1.3f;
    static final float MAX_LINE_SPACING = 2.2f;
    static final float DEFAULT_LINE_SPACING = 1.65f;
    static final int MIN_WIDTH_PX = 480;
    static final int MAX_WIDTH_PX = 900;
    static final int DEFAULT_WIDTH_PX = 680;
    static final int MAX_SAVED = 100;

    private ReaderLogic() {
    }

    static float clampLineSpacing(float value) {
        if (Float.isNaN(value)) {
            return DEFAULT_LINE_SPACING;
        }
        return Math.max(MIN_LINE_SPACING, Math.min(MAX_LINE_SPACING, value));
    }

    static int clampWidth(int value) {
        return Math.max(MIN_WIDTH_PX, Math.min(MAX_WIDTH_PX, value));
    }

    static int wordCount(ReaderHtml.Article article) {
        int words = 0;
        for (ReaderHtml.Block block : article.blocks) {
            String text = block.text.trim();
            if (!text.isEmpty()) {
                words += text.split("\\s+").length;
            }
        }
        return words;
    }

    /** Whole minutes at ~200 wpm, at least 1 for any real article. */
    static int readingMinutes(ReaderHtml.Article article) {
        int words = wordCount(article);
        return words == 0 ? 0 : Math.max(1, (words + 199) / 200);
    }

    /** Plain-text export: title, byline/date/domain, URL, then blocks. */
    static String toPlainText(ReaderHtml.Article article) {
        StringBuilder out = new StringBuilder();
        if (!article.title.isEmpty()) {
            out.append(article.title).append("\n");
        }
        StringBuilder meta = new StringBuilder();
        if (!article.byline.isEmpty()) {
            meta.append(article.byline);
        }
        if (!article.date.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(article.date);
        }
        if (!article.domain.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(article.domain);
        }
        if (meta.length() > 0) {
            out.append(meta).append("\n");
        }
        if (!article.url.isEmpty()) {
            out.append(article.url).append("\n");
        }
        out.append("\n");
        for (ReaderHtml.Block block : article.blocks) {
            switch (block.type) {
                case "img":
                    if (!block.alt.isEmpty()) {
                        out.append("[").append(block.alt).append("]\n\n");
                    }
                    break;
                case "li":
                    out.append("- ").append(block.text).append("\n");
                    break;
                case "quote":
                    out.append("> ").append(block.text).append("\n\n");
                    break;
                default:
                    if (!block.text.trim().isEmpty()) {
                        out.append(block.text).append("\n\n");
                    }
            }
        }
        return out.toString().trim() + "\n";
    }

    /**
     * Fallback when structured extraction finds too little: split the page's
     * visible text into paragraphs. Returns null when there is not enough
     * text to be worth a reader view.
     */
    static ReaderHtml.Article fallbackArticle(String title, String url,
                                              String domain, String visibleText) {
        if (visibleText == null) {
            return null;
        }
        ReaderHtml.Article article = new ReaderHtml.Article();
        article.title = title == null ? "" : title.trim();
        article.url = url == null ? "" : url;
        article.domain = domain == null ? "" : domain;
        article.fallback = true;
        int total = 0;
        for (String raw : visibleText.split("\\n+")) {
            String line = raw.replaceAll("\\s+", " ").trim();
            // Skip nav/menu crumbs; keep sentence-like lines.
            if (line.length() < 40) {
                continue;
            }
            if (total > ReaderExtractor.MAX_TEXT_CHARS) {
                break;
            }
            total += line.length();
            article.blocks.add(new ReaderHtml.Block("p",
                    line.length() > 20_000 ? line.substring(0, 20_000) : line,
                    "", ""));
        }
        return article.textLength() >= ReaderExtractor.MIN_TEXT_CHARS
                ? article : null;
    }

    // ----------------------------------------------------- saved articles

    static final class Saved {
        long id;
        long savedAt;
        ReaderHtml.Article article;
    }

    static String jsonEscape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    private static void field(StringBuilder out, String key, String value,
                              boolean first) {
        if (!first) out.append(',');
        out.append('"').append(key).append("\":\"")
                .append(jsonEscape(value == null ? "" : value)).append('"');
    }

    static String serializeSaved(List<Saved> saved) {
        StringBuilder out = new StringBuilder("[");
        boolean firstItem = true;
        for (Saved item : saved) {
            if (!firstItem) out.append(',');
            firstItem = false;
            ReaderHtml.Article a = item.article;
            out.append('{');
            out.append("\"id\":").append(item.id);
            out.append(",\"savedAt\":").append(item.savedAt);
            field(out, "title", a.title, false);
            field(out, "byline", a.byline, false);
            field(out, "date", a.date, false);
            field(out, "url", a.url, false);
            field(out, "domain", a.domain, false);
            field(out, "hero", a.heroImage, false);
            out.append(",\"fallback\":").append(a.fallback);
            out.append(",\"blocks\":[");
            boolean firstBlock = true;
            for (ReaderHtml.Block block : a.blocks) {
                if (!firstBlock) out.append(',');
                firstBlock = false;
                out.append('{');
                field(out, "t", block.type, true);
                field(out, "text", block.text, false);
                field(out, "src", block.src, false);
                field(out, "alt", block.alt, false);
                out.append('}');
            }
            out.append("]}");
        }
        return out.append(']').toString();
    }

    private static String childText(InspectorLogic.JsonNode node, String key) {
        if (node == null || node.type != InspectorLogic.JsonNode.Type.OBJECT) {
            return "";
        }
        for (int i = 0; i < node.keys.size(); i++) {
            if (key.equals(node.keys.get(i))) {
                InspectorLogic.JsonNode value = node.values.get(i);
                return value.text == null ? "" : value.text;
            }
        }
        return "";
    }

    private static InspectorLogic.JsonNode child(InspectorLogic.JsonNode node,
                                                 String key) {
        if (node == null || node.type != InspectorLogic.JsonNode.Type.OBJECT) {
            return null;
        }
        for (int i = 0; i < node.keys.size(); i++) {
            if (key.equals(node.keys.get(i))) {
                return node.values.get(i);
            }
        }
        return null;
    }

    static List<Saved> deserializeSaved(String json) {
        List<Saved> out = new ArrayList<>();
        InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(json);
        if (root == null || root.type != InspectorLogic.JsonNode.Type.ARRAY) {
            return out;
        }
        for (InspectorLogic.JsonNode item : root.values) {
            if (item.type != InspectorLogic.JsonNode.Type.OBJECT) {
                continue;
            }
            Saved saved = new Saved();
            saved.id = parseLong(childText(item, "id"));
            saved.savedAt = parseLong(childText(item, "savedAt"));
            ReaderHtml.Article a = new ReaderHtml.Article();
            a.title = childText(item, "title");
            a.byline = childText(item, "byline");
            a.date = childText(item, "date");
            a.url = childText(item, "url");
            a.domain = childText(item, "domain");
            a.heroImage = childText(item, "hero");
            a.fallback = "true".equals(childText(item, "fallback"));
            InspectorLogic.JsonNode blocks = child(item, "blocks");
            if (blocks != null
                    && blocks.type == InspectorLogic.JsonNode.Type.ARRAY) {
                for (InspectorLogic.JsonNode block : blocks.values) {
                    a.blocks.add(new ReaderHtml.Block(
                            childText(block, "t"), childText(block, "text"),
                            childText(block, "src"), childText(block, "alt")));
                }
            }
            saved.article = a;
            out.add(saved);
            if (out.size() >= MAX_SAVED) {
                break;
            }
        }
        return out;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
