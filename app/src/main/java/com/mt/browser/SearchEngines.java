package com.mt.browser;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Keyword search resolution and custom engine template validation. */
final class SearchEngines {
    private SearchEngines() {}

    static final Map<String, String> BUILTIN_KEYWORDS = new LinkedHashMap<>();
    static {
        BUILTIN_KEYWORDS.put("yt", "https://www.youtube.com/results?search_query=%s");
        BUILTIN_KEYWORDS.put("g", "https://www.google.com/search?q=%s");
        BUILTIN_KEYWORDS.put("ddg", "https://duckduckgo.com/?q=%s");
        BUILTIN_KEYWORDS.put("wiki", "https://en.wikipedia.org/w/index.php?search=%s");
        BUILTIN_KEYWORDS.put("gh", "https://github.com/search?q=%s");
        BUILTIN_KEYWORDS.put("bing", "https://www.bing.com/search?q=%s");
    }

    static boolean isValidTemplate(String template) {
        if (template == null) return false;
        String t = template.trim();
        return t.startsWith("https://") && t.contains("%s") && !t.contains(" ")
                && HttpsFirst.hostOf(t.replace("%s", "x")) != null;
    }

    static String fill(String template, String query) {
        String encoded;
        try {
            encoded = URLEncoder.encode(query, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            encoded = query.replace(" ", "+");
        }
        return template.replace("%s", encoded);
    }

    /** Returns a search URL when input starts with a known keyword, else null. */
    static String resolveKeyword(String input, Map<String, String> custom) {
        if (input == null) return null;
        String trimmed = input.trim();
        int space = trimmed.indexOf(' ');
        if (space <= 0) return null;
        String keyword = trimmed.substring(0, space).toLowerCase(Locale.ROOT);
        String query = trimmed.substring(space + 1).trim();
        if (query.isEmpty()) return null;
        String template = custom != null ? custom.get(keyword) : null;
        if (template == null) template = BUILTIN_KEYWORDS.get(keyword);
        if (template == null || !isValidTemplate(template)) return null;
        return fill(template, query);
    }
}
