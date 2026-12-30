package com.mt.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java translation helpers (Phase 4): language catalogue, language
 * detection (html lang + Unicode script + Latin stopwords), LibreTranslate
 * request/response handling and text batching. No Android or org.json
 * dependency; responses parse through the inspector's strict JSON parser.
 * No API key or endpoint is hardcoded anywhere — both come from Settings.
 */
final class TranslateLogic {

    private TranslateLogic() {
    }

    /** code, English name. Order: most useful first for this app's users. */
    static final String[][] LANGUAGES = {
            {"bn", "Bangla"}, {"en", "English"}, {"hi", "Hindi"},
            {"ar", "Arabic"}, {"ur", "Urdu"}, {"es", "Spanish"},
            {"fr", "French"}, {"de", "German"}, {"pt", "Portuguese"},
            {"it", "Italian"}, {"nl", "Dutch"}, {"ru", "Russian"},
            {"tr", "Turkish"}, {"id", "Indonesian"}, {"ms", "Malay"},
            {"vi", "Vietnamese"}, {"th", "Thai"}, {"zh", "Chinese"},
            {"ja", "Japanese"}, {"ko", "Korean"}, {"fa", "Persian"},
            {"ta", "Tamil"}, {"te", "Telugu"}, {"mr", "Marathi"},
            {"pa", "Punjabi"}, {"gu", "Gujarati"}, {"kn", "Kannada"},
            {"ml", "Malayalam"}, {"ne", "Nepali"}, {"si", "Sinhala"},
            {"my", "Burmese"}, {"km", "Khmer"}, {"el", "Greek"},
            {"he", "Hebrew"}, {"pl", "Polish"}, {"uk", "Ukrainian"},
            {"sv", "Swedish"}, {"da", "Danish"}, {"fi", "Finnish"},
            {"no", "Norwegian"}, {"cs", "Czech"}, {"ro", "Romanian"},
            {"hu", "Hungarian"},
    };

    static String languageName(String code) {
        if (code == null) {
            return "";
        }
        String base = baseCode(code);
        for (String[] language : LANGUAGES) {
            if (language[0].equals(base)) {
                return language[1];
            }
        }
        return base;
    }

    static boolean isKnownLanguage(String code) {
        if (code == null) {
            return false;
        }
        String base = baseCode(code);
        for (String[] language : LANGUAGES) {
            if (language[0].equals(base)) {
                return true;
            }
        }
        return false;
    }

    /** "en-US" / "zh_CN" -> "en" / "zh"; "" when unusable. */
    static String baseCode(String code) {
        if (code == null) {
            return "";
        }
        String value = code.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        int dash = value.indexOf('-');
        if (dash > 0) {
            value = value.substring(0, dash);
        }
        return value.matches("[a-z]{2,3}") ? value : "";
    }

    /**
     * Detects the page language: an explicit html lang wins, then the
     * dominant Unicode script, then Latin stopword scoring. Returns ""
     * when nothing is confident enough (provider auto-detect then applies).
     */
    static String detectLanguage(String htmlLang, String sample) {
        String fromHtml = baseCode(htmlLang);
        if (isKnownLanguage(fromHtml)) {
            return fromHtml;
        }
        if (sample == null || sample.trim().length() < 8) {
            return "";
        }
        String text = sample.length() > 4000 ? sample.substring(0, 4000) : sample;
        int bengali = 0, devanagari = 0, arabic = 0, cyrillic = 0, han = 0;
        int kana = 0, hangul = 0, greek = 0, hebrew = 0, thai = 0, latin = 0;
        int tamil = 0, telugu = 0, myanmar = 0, khmer = 0, sinhala = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x0980 && c <= 0x09FF) bengali++;
            else if (c >= 0x0900 && c <= 0x097F) devanagari++;
            else if (c >= 0x0600 && c <= 0x06FF) arabic++;
            else if (c >= 0x0400 && c <= 0x04FF) cyrillic++;
            else if (c >= 0x4E00 && c <= 0x9FFF) han++;
            else if (c >= 0x3040 && c <= 0x30FF) kana++;
            else if (c >= 0xAC00 && c <= 0xD7AF) hangul++;
            else if (c >= 0x0370 && c <= 0x03FF) greek++;
            else if (c >= 0x0590 && c <= 0x05FF) hebrew++;
            else if (c >= 0x0E00 && c <= 0x0E7F) thai++;
            else if (c >= 0x0B80 && c <= 0x0BFF) tamil++;
            else if (c >= 0x0C00 && c <= 0x0C7F) telugu++;
            else if (c >= 0x1000 && c <= 0x109F) myanmar++;
            else if (c >= 0x1780 && c <= 0x17FF) khmer++;
            else if (c >= 0x0D80 && c <= 0x0DFF) sinhala++;
            else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= 0x00C0 && c <= 0x024F)) latin++;
        }
        int[] counts = {bengali, devanagari, arabic, cyrillic, kana, hangul,
                greek, hebrew, thai, tamil, telugu, myanmar, khmer, sinhala,
                han};
        String[] codes = {"bn", "hi", "ar", "ru", "ja", "ko",
                "el", "he", "th", "ta", "te", "my", "km", "si", "zh"};
        int best = 0;
        String bestCode = "";
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > best) {
                best = counts[i];
                bestCode = codes[i];
            }
        }
        // Kana anywhere means Japanese even when kanji dominate.
        if (kana >= 4) {
            return "ja";
        }
        if (best >= 8 && best >= latin / 2) {
            return bestCode;
        }
        if (latin < 20) {
            return "";
        }
        return detectLatin(text.toLowerCase(Locale.ROOT));
    }

    private static final String[][] STOPWORDS = {
            {"en", " the and of to in is you that it he was for on are with as "},
            {"es", " el la de que y en un es los del se las por con no una "},
            {"fr", " le la de et les des est une dans que qui pour pas sur "},
            {"de", " der die und den von zu mit sich des auf für ist im "},
            {"pt", " o a de e do da em um para com não uma os no se na "},
            {"it", " il di che e la per un in con del sono le si dei "},
            {"nl", " de het een van ik te dat die in een hij het niet zijn "},
            {"id", " yang dan di ini itu dengan untuk tidak dari adalah pada "},
            {"tr", " bir ve bu da de ne çok için gibi daha en hiç kadar "},
            {"vi", " của và là trong một các được cho người với không này "},
    };

    private static String detectLatin(String lower) {
        String padded = " " + lower.replaceAll("[^a-zà-ÿ ]", " ") + " ";
        String bestCode = "";
        int best = 2; // need at least 3 stopword hits
        for (String[] entry : STOPWORDS) {
            int score = 0;
            for (String word : entry[1].trim().split(" ")) {
                String needle = " " + word + " ";
                int from = 0;
                while (true) {
                    int at = padded.indexOf(needle, from);
                    if (at < 0) break;
                    score++;
                    from = at + needle.length() - 1;
                }
            }
            if (score > best) {
                best = score;
                bestCode = entry[0];
            }
        }
        return bestCode;
    }

    // ------------------------------------------------- LibreTranslate wire

    /** POST body for a LibreTranslate-compatible /translate endpoint. */
    static String libreRequestBody(List<String> texts, String source,
                                   String target, String apiKey) {
        StringBuilder out = new StringBuilder("{\"q\":[");
        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) out.append(',');
            out.append('"').append(ReaderLogic.jsonEscape(texts.get(i)))
                    .append('"');
        }
        out.append("],\"source\":\"")
                .append(ReaderLogic.jsonEscape(
                        source == null || source.isEmpty() ? "auto" : source))
                .append("\",\"target\":\"")
                .append(ReaderLogic.jsonEscape(target))
                .append("\",\"format\":\"text\"");
        if (apiKey != null && !apiKey.isEmpty()) {
            out.append(",\"api_key\":\"")
                    .append(ReaderLogic.jsonEscape(apiKey)).append('"');
        }
        return out.append('}').toString();
    }

    static String libreDetectBody(String text, String apiKey) {
        StringBuilder out = new StringBuilder("{\"q\":\"")
                .append(ReaderLogic.jsonEscape(text)).append('"');
        if (apiKey != null && !apiKey.isEmpty()) {
            out.append(",\"api_key\":\"")
                    .append(ReaderLogic.jsonEscape(apiKey)).append('"');
        }
        return out.append('}').toString();
    }

    /**
     * Parses a LibreTranslate response: translatedText as a string (single
     * input) or an array (batch). Returns null on any other shape; the
     * caller then surfaces {@link #libreError(String)}.
     */
    static List<String> parseLibreResponse(String json, int expected) {
        InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(json);
        if (root == null || root.type != InspectorLogic.JsonNode.Type.OBJECT) {
            return null;
        }
        InspectorLogic.JsonNode value = child(root, "translatedText");
        if (value == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        if (value.type == InspectorLogic.JsonNode.Type.STRING) {
            out.add(value.text == null ? "" : value.text);
        } else if (value.type == InspectorLogic.JsonNode.Type.ARRAY) {
            for (InspectorLogic.JsonNode item : value.values) {
                out.add(item.text == null ? "" : item.text);
            }
        } else {
            return null;
        }
        return out.size() == expected ? out : null;
    }

    /** Detected language from a /detect response, "" when absent. */
    static String parseLibreDetect(String json) {
        InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(json);
        if (root == null) {
            return "";
        }
        InspectorLogic.JsonNode first = null;
        if (root.type == InspectorLogic.JsonNode.Type.ARRAY
                && !root.values.isEmpty()) {
            first = root.values.get(0);
        } else if (root.type == InspectorLogic.JsonNode.Type.OBJECT) {
            InspectorLogic.JsonNode detected = child(root, "detectedLanguage");
            if (detected != null) {
                first = detected;
            }
        }
        if (first == null) {
            return "";
        }
        InspectorLogic.JsonNode language = child(first, "language");
        return language == null || language.text == null
                ? "" : baseCode(language.text);
    }

    /** Provider error message from an error body, "" when none. */
    static String libreError(String json) {
        InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(json);
        if (root == null || root.type != InspectorLogic.JsonNode.Type.OBJECT) {
            return "";
        }
        InspectorLogic.JsonNode error = child(root, "error");
        return error == null || error.text == null ? "" : error.text;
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

    // ------------------------------------------------------------ batching

    /**
     * Splits node indexes into request batches bounded by item count and
     * total characters, preserving order. Empty input yields no batches.
     */
    static List<List<Integer>> batches(List<String> texts, int maxItems,
                                       int maxChars) {
        List<List<Integer>> out = new ArrayList<>();
        List<Integer> current = new ArrayList<>();
        int chars = 0;
        for (int i = 0; i < texts.size(); i++) {
            int length = texts.get(i).length();
            if (!current.isEmpty()
                    && (current.size() >= maxItems || chars + length > maxChars)) {
                out.add(current);
                current = new ArrayList<>();
                chars = 0;
            }
            current.add(i);
            chars += length;
        }
        if (!current.isEmpty()) {
            out.add(current);
        }
        return out;
    }

    /** Normalizes a user-entered endpoint; "" when it is not http(s). */
    static String cleanEndpoint(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return "";
        }
        // Strip a pasted /translate suffix; paths are appended by the client.
        if (lower.endsWith("/translate")) {
            value = value.substring(0, value.length() - "/translate".length());
        }
        return value;
    }

    static String hostOf(String url) {
        if (url == null) {
            return "";
        }
        try {
            String host = new java.net.URL(url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }
}
