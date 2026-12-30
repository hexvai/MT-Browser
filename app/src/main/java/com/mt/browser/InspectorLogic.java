package com.mt.browser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java body classification + JSON parsing/formatting/tree flattening
 * for the Network inspector. No Android dependencies, unit-testable.
 *
 * <p>Classification is honest about uncertainty: a high-entropy Base64/hex
 * blob is labelled "looks encrypted (AES?)" — never claimed as AES, and no
 * key is ever guessed. Plaintext only ever comes from the page's own JS.
 */
final class InspectorLogic {

    private InspectorLogic() {
    }

    enum Kind {
        EMPTY, JSON, ENCRYPTED, BASE64, HEX, HTML, XML, TEXT
    }

    static final class Classification {
        final Kind kind;
        /** Human label, e.g. "Plain JSON", "Encrypted — decrypted not accessible". */
        final String label;
        /** Decoded preview when Base64/hex decodes to readable text/JSON. */
        final String decodedPreview;
        /** JSON field that looks encrypted (data/encrypted/payload/...), or null. */
        final String encryptedField;

        Classification(Kind kind, String label, String decodedPreview,
                       String encryptedField) {
            this.kind = kind;
            this.label = label;
            this.decodedPreview = decodedPreview;
            this.encryptedField = encryptedField;
        }
    }

    /** Base64 of the OpenSSL "Salted__" magic — CryptoJS/OpenSSL AES output. */
    static final String SALTED_B64_PREFIX = "U2FsdGVkX1";

    private static final String[] ENCRYPTED_FIELD_NAMES = {
            "data", "encrypted", "encrypt", "payload", "cipher", "ciphertext",
            "encdata", "enc_data", "result", "content", "value", "body"
    };

    static Classification classify(String body, String contentType) {
        if (body == null || body.trim().isEmpty()) {
            return new Classification(Kind.EMPTY, "Empty", null, null);
        }
        String trimmed = body.trim();
        JsonNode json = tryParseJson(trimmed);
        if (json != null) {
            String field = encryptedFieldOf(json);
            if (field != null) {
                return new Classification(Kind.ENCRYPTED,
                        "Looks encrypted (AES?) in \"" + field
                                + "\" — decrypted not accessible", null, field);
            }
            return new Classification(Kind.JSON, "Plain JSON", null, null);
        }
        String lowerHead = trimmed.substring(0, Math.min(512, trimmed.length()))
                .toLowerCase(Locale.ROOT);
        String ctLower = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (lowerHead.startsWith("<!doctype html") || lowerHead.startsWith("<html")
                || ctLower.contains("text/html") && trimmed.startsWith("<")) {
            return new Classification(Kind.HTML, "HTML", null, null);
        }
        if (lowerHead.startsWith("<?xml")
                || (ctLower.contains("xml") && trimmed.startsWith("<"))) {
            return new Classification(Kind.XML, "XML", null, null);
        }
        String compact = stripWhitespace(trimmed);
        if (compact.startsWith(SALTED_B64_PREFIX) && isBase64(compact)) {
            return new Classification(Kind.ENCRYPTED,
                    "Encrypted (OpenSSL/CryptoJS Salted__ format) — decrypted not accessible",
                    null, null);
        }
        if (isBase64(compact) && compact.length() >= 24) {
            String decoded = decodeBase64Text(compact);
            if (decoded != null && isReadable(decoded)) {
                boolean decodedJson = tryParseJson(decoded.trim()) != null;
                return new Classification(Kind.BASE64,
                        decodedJson ? "Base64 (decodes to JSON)" : "Base64 (decodes to text)",
                        decoded, null);
            }
            if (looksHighEntropy(compact)) {
                return new Classification(Kind.ENCRYPTED,
                        "Looks encrypted (AES?) — decrypted not accessible"
                                + " · Base64 score " + base64Score(compact),
                        null, null);
            }
            return new Classification(Kind.BASE64,
                    "Base64 · score " + base64Score(compact), null, null);
        }
        if (isHex(compact) && compact.length() >= 32) {
            String decoded = decodeHexText(compact);
            if (decoded != null && isReadable(decoded)) {
                return new Classification(Kind.HEX, "Hex (decodes to text)", decoded, null);
            }
            return new Classification(Kind.ENCRYPTED,
                    "Looks encrypted (AES?, hex) — decrypted not accessible", null, null);
        }
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("json")) {
            return new Classification(Kind.TEXT, "Text (declared JSON, not parseable)",
                    null, null);
        }
        return new Classification(Kind.TEXT, "Text", null, null);
    }

    /**
     * A JSON object/array whose string field (data/encrypted/payload/...)
     * holds a long Base64/hex blob is very likely an encrypted envelope.
     * Returns the field name, or null. Only the top two levels are checked.
     */
    static String encryptedFieldOf(JsonNode root) {
        return encryptedFieldOf(root, 0);
    }

    private static String encryptedFieldOf(JsonNode node, int depth) {
        if (node == null || depth > 1) {
            return null;
        }
        if (node.type == JsonNode.Type.OBJECT) {
            for (int i = 0; i < node.keys.size(); i++) {
                String key = node.keys.get(i);
                JsonNode value = node.values.get(i);
                if (value.type == JsonNode.Type.STRING
                        && isEncryptedFieldName(key)
                        && looksEncryptedBlob(value.text)) {
                    return key;
                }
            }
            for (JsonNode value : node.values) {
                String found = encryptedFieldOf(value, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        } else if (node.type == JsonNode.Type.ARRAY) {
            for (JsonNode value : node.values) {
                String found = encryptedFieldOf(value, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isEncryptedFieldName(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String name : ENCRYPTED_FIELD_NAMES) {
            if (lower.equals(name)) {
                return true;
            }
        }
        return lower.contains("encrypt") || lower.contains("cipher");
    }

    /** Long Base64/hex blob that does not decode to readable text. */
    static boolean looksEncryptedBlob(String value) {
        if (value == null) {
            return false;
        }
        String compact = stripWhitespace(value.trim());
        if (compact.length() < 40) {
            return false;
        }
        if (compact.startsWith(SALTED_B64_PREFIX) && isBase64(compact)) {
            return true;
        }
        if (isBase64(compact)) {
            String decoded = decodeBase64Text(compact);
            return decoded == null || !isReadable(decoded);
        }
        if (isHex(compact)) {
            String decoded = decodeHexText(compact);
            return decoded == null || !isReadable(decoded);
        }
        return false;
    }

    /**
     * Base64-pattern score 0..100: charset/padding validity, length
     * alignment, alphabet diversity and decoded readability. Used to
     * label how strongly a blob matches Base64 (and, when it decodes to
     * binary, how likely it is encrypted payload rather than text).
     */
    static int base64Score(String value) {
        if (value == null) {
            return 0;
        }
        String compact = stripWhitespace(value.trim());
        if (compact.length() < 8) {
            return 0;
        }
        int score = 0;
        if (isBase64(compact)) {
            score += 45;
        } else if (compact.matches("[A-Za-z0-9+/=_-]+")) {
            score += 20;
        } else {
            return 0;
        }
        if (compact.length() % 4 == 0) {
            score += 10;
        }
        if (compact.endsWith("=")) {
            score += 10;
        }
        boolean lower = false, upper = false, digit = false, symbol = false;
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            if (c >= 'a' && c <= 'z') lower = true;
            else if (c >= 'A' && c <= 'Z') upper = true;
            else if (c >= '0' && c <= '9') digit = true;
            else if (c == '+' || c == '/' || c == '-' || c == '_') symbol = true;
        }
        int classes = (lower ? 1 : 0) + (upper ? 1 : 0)
                + (digit ? 1 : 0) + (symbol ? 1 : 0);
        score += classes * 5;
        if (compact.startsWith(SALTED_B64_PREFIX)) {
            score += 15;
        }
        return Math.min(100, score);
    }

    static boolean isBase64(String s) {
        if (s == null || s.length() < 4 || s.length() % 4 != 0) {
            return false;
        }
        int padding = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') {
                padding++;
                if (padding > 2) {
                    return false;
                }
            } else if (padding > 0) {
                return false;
            } else if (!isBase64Char(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBase64Char(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '-' || c == '_';
    }

    static boolean isHex(String s) {
        if (s == null || s.length() < 2 || s.length() % 2 != 0) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static String decodeBase64Text(String compact) {
        try {
            String normalized = compact.replace('-', '+').replace('_', '/');
            byte[] bytes = decodeBase64(normalized);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Pure-Java Base64 decode: java.util.Base64 needs API 26, minSdk is 24. */
    static byte[] decodeBase64(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            int v = alphabet.indexOf(c);
            if (v < 0) throw new IllegalArgumentException("bad base64");
            buffer = (buffer << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    static String decodeHexText(String compact) {
        try {
            byte[] bytes = new byte[compact.length() / 2];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) Integer.parseInt(
                        compact.substring(i * 2, i * 2 + 2), 16);
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Mostly printable (incl. common whitespace / non-ASCII letters). */
    static boolean isReadable(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        int bad = 0;
        int checked = Math.min(s.length(), 4096);
        for (int i = 0; i < checked; i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') {
                continue;
            }
            if (c < 0x20 || c == 0x7F || c == '�') {
                bad++;
            }
        }
        return bad * 20 <= checked; // <=5% control/replacement chars
    }

    /** Shannon entropy over the blob alphabet; encrypted data is near-max. */
    static boolean looksHighEntropy(String compact) {
        if (compact.length() < 40) {
            return false;
        }
        int[] counts = new int[128];
        int total = 0;
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            if (c < 128 && c != '=') {
                counts[c]++;
                total++;
            }
        }
        if (total == 0) {
            return false;
        }
        double entropy = 0;
        for (int count : counts) {
            if (count == 0) {
                continue;
            }
            double p = (double) count / total;
            entropy -= p * (Math.log(p) / Math.log(2));
        }
        return entropy >= 4.5;
    }

    static String stripWhitespace(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                out.append(c);
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------- JSON tree

    static final class JsonNode {
        enum Type { OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL }

        final Type type;
        /** STRING value (unescaped), NUMBER/BOOLEAN literal, else null. */
        final String text;
        final List<String> keys = new ArrayList<>();   // OBJECT only
        final List<JsonNode> values = new ArrayList<>(); // OBJECT/ARRAY

        JsonNode(Type type, String text) {
            this.type = type;
            this.text = text;
        }

        boolean isContainer() {
            return type == Type.OBJECT || type == Type.ARRAY;
        }

        int childCount() {
            return values.size();
        }
    }

    static final int MAX_JSON_DEPTH = 64;
    static final int MAX_JSON_NODES = 20_000;

    /** Parses strict JSON; returns null when invalid or over caps. */
    static JsonNode tryParseJson(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()
                || (trimmed.charAt(0) != '{' && trimmed.charAt(0) != '['
                && trimmed.charAt(0) != '"')) {
            // Inspector cares about object/array/string payloads; bare
            // numbers/booleans are not useful JSON responses here.
            return null;
        }
        try {
            Parser parser = new Parser(trimmed);
            JsonNode node = parser.parseValue(0);
            parser.skipWhitespace();
            if (!parser.atEnd()) {
                return null;
            }
            return node;
        } catch (Exception e) {
            return null;
        }
    }

    private static final class Parser {
        private final String s;
        private int pos;
        private int nodes;

        Parser(String s) {
            this.s = s;
        }

        boolean atEnd() {
            return pos >= s.length();
        }

        void skipWhitespace() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private char peek() {
            if (pos >= s.length()) {
                throw new IllegalArgumentException("eof");
            }
            return s.charAt(pos);
        }

        private void expect(char c) {
            skipWhitespace();
            if (peek() != c) {
                throw new IllegalArgumentException("expected " + c);
            }
            pos++;
        }

        JsonNode parseValue(int depth) {
            if (depth > MAX_JSON_DEPTH || ++nodes > MAX_JSON_NODES) {
                throw new IllegalArgumentException("cap");
            }
            skipWhitespace();
            char c = peek();
            switch (c) {
                case '{': return parseObject(depth);
                case '[': return parseArray(depth);
                case '"': return new JsonNode(JsonNode.Type.STRING, parseString());
                case 't': literal("true"); return new JsonNode(JsonNode.Type.BOOLEAN, "true");
                case 'f': literal("false"); return new JsonNode(JsonNode.Type.BOOLEAN, "false");
                case 'n': literal("null"); return new JsonNode(JsonNode.Type.NULL, "null");
                default: return parseNumber();
            }
        }

        private void literal(String word) {
            if (!s.startsWith(word, pos)) {
                throw new IllegalArgumentException(word);
            }
            pos += word.length();
        }

        private JsonNode parseObject(int depth) {
            expect('{');
            JsonNode node = new JsonNode(JsonNode.Type.OBJECT, null);
            skipWhitespace();
            if (peek() == '}') {
                pos++;
                return node;
            }
            while (true) {
                skipWhitespace();
                String key = parseString();
                expect(':');
                JsonNode value = parseValue(depth + 1);
                node.keys.add(key);
                node.values.add(value);
                skipWhitespace();
                char c = peek();
                pos++;
                if (c == '}') {
                    return node;
                }
                if (c != ',') {
                    throw new IllegalArgumentException(",");
                }
            }
        }

        private JsonNode parseArray(int depth) {
            expect('[');
            JsonNode node = new JsonNode(JsonNode.Type.ARRAY, null);
            skipWhitespace();
            if (peek() == ']') {
                pos++;
                return node;
            }
            while (true) {
                node.values.add(parseValue(depth + 1));
                skipWhitespace();
                char c = peek();
                pos++;
                if (c == ']') {
                    return node;
                }
                if (c != ',') {
                    throw new IllegalArgumentException(",");
                }
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        break;
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': out.append('"'); break;
                        case '\\': out.append('\\'); break;
                        case '/': out.append('/'); break;
                        case 'b': out.append('\b'); break;
                        case 'f': out.append('\f'); break;
                        case 'n': out.append('\n'); break;
                        case 'r': out.append('\r'); break;
                        case 't': out.append('\t'); break;
                        case 'u': {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("unicode");
                            }
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            pos += 4;
                            // Surrogate pair: combine when a low surrogate follows.
                            if (Character.isHighSurrogate((char) code)
                                    && pos + 6 <= s.length()
                                    && s.charAt(pos) == '\\' && s.charAt(pos + 1) == 'u') {
                                int low = Integer.parseInt(
                                        s.substring(pos + 2, pos + 6), 16);
                                if (Character.isLowSurrogate((char) low)) {
                                    pos += 6;
                                    out.appendCodePoint(Character.toCodePoint(
                                            (char) code, (char) low));
                                    break;
                                }
                            }
                            out.append((char) code);
                            break;
                        }
                        default:
                            throw new IllegalArgumentException("escape");
                    }
                } else if (c < 0x20) {
                    throw new IllegalArgumentException("control");
                } else {
                    out.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated");
        }

        private JsonNode parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') {
                pos++;
            }
            boolean any = false;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E'
                        || c == '+' || c == '-') {
                    pos++;
                    any = true;
                } else {
                    break;
                }
            }
            if (!any) {
                throw new IllegalArgumentException("number");
            }
            String literal = s.substring(start, pos);
            Double.parseDouble(literal); // validate
            return new JsonNode(JsonNode.Type.NUMBER, literal);
        }
    }

    /** Pretty-prints with 2-space indent; null when not parseable JSON. */
    static String prettyJson(String text) {
        JsonNode node = tryParseJson(text);
        if (node == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        writePretty(node, 0, out);
        return out.toString();
    }

    private static void writePretty(JsonNode node, int depth, StringBuilder out) {
        switch (node.type) {
            case OBJECT: {
                if (node.values.isEmpty()) {
                    out.append("{}");
                    return;
                }
                out.append("{\n");
                for (int i = 0; i < node.values.size(); i++) {
                    indent(out, depth + 1);
                    out.append(quote(node.keys.get(i))).append(": ");
                    writePretty(node.values.get(i), depth + 1, out);
                    if (i < node.values.size() - 1) {
                        out.append(',');
                    }
                    out.append('\n');
                }
                indent(out, depth);
                out.append('}');
                break;
            }
            case ARRAY: {
                if (node.values.isEmpty()) {
                    out.append("[]");
                    return;
                }
                out.append("[\n");
                for (int i = 0; i < node.values.size(); i++) {
                    indent(out, depth + 1);
                    writePretty(node.values.get(i), depth + 1, out);
                    if (i < node.values.size() - 1) {
                        out.append(',');
                    }
                    out.append('\n');
                }
                indent(out, depth);
                out.append(']');
                break;
            }
            case STRING:
                out.append(quote(node.text));
                break;
            default:
                out.append(node.text);
                break;
        }
    }

    private static void indent(StringBuilder out, int depth) {
        for (int i = 0; i < depth * 2; i++) {
            out.append(' ');
        }
    }

    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.append('"').toString();
    }

    // ---------------------------------------------------------- tree rows

    /** One visible row of the expandable JSON Preview tree. */
    static final class TreeRow {
        final String path;      // stable id, e.g. $.data.items[2]
        final int depth;
        final String key;       // object key, [i] for array items, "" for root
        final JsonNode node;
        final boolean expanded;
        /** Non-null for a "show more children" pseudo-row: parent path. */
        final String showMoreFor;
        final int hiddenCount;

        TreeRow(String path, int depth, String key, JsonNode node, boolean expanded) {
            this(path, depth, key, node, expanded, null, 0);
        }

        TreeRow(String path, int depth, String key, JsonNode node, boolean expanded,
                String showMoreFor, int hiddenCount) {
            this.path = path;
            this.depth = depth;
            this.key = key;
            this.node = node;
            this.expanded = expanded;
            this.showMoreFor = showMoreFor;
            this.hiddenCount = hiddenCount;
        }

        boolean isShowMore() {
            return showMoreFor != null;
        }

        /** Short value summary shown on the row. */
        String summary() {
            switch (node.type) {
                case OBJECT:
                    return "{ " + node.childCount() + " }";
                case ARRAY:
                    return "[ " + node.childCount() + " ]";
                case STRING:
                    return quote(node.text);
                default:
                    return node.text;
            }
        }
    }

    static final int MAX_TREE_ROWS = 2_000;

    /**
     * Flattens the tree to visible rows. Root and {@code expandedPaths}
     * containers show children; everything else is collapsed. Capped.
     */
    static List<TreeRow> flattenTree(JsonNode root, Set<String> expandedPaths) {
        return flattenTree(root, expandedPaths, null, MAX_TREE_ROWS);
    }

    /**
     * Lazy flattening for large JSON: each expanded container renders at
     * most {@code childLimits[path]} children (default
     * {@link #DEFAULT_CHILD_LIMIT}); the rest collapse behind a show-more
     * pseudo-row. Children of collapsed containers are never walked.
     */
    static final int DEFAULT_CHILD_LIMIT = 100;

    static List<TreeRow> flattenTree(JsonNode root, Set<String> expandedPaths,
                                     java.util.Map<String, Integer> childLimits,
                                     int maxRows) {
        List<TreeRow> rows = new ArrayList<>();
        if (root != null) {
            flattenInto(root, "$", 0, "", expandedPaths, childLimits,
                    Math.max(1, maxRows), rows, true);
        }
        return rows;
    }

    private static void flattenInto(JsonNode node, String path, int depth, String key,
                                    Set<String> expandedPaths,
                                    java.util.Map<String, Integer> childLimits,
                                    int maxRows, List<TreeRow> rows,
                                    boolean isRoot) {
        if (rows.size() >= maxRows) {
            return;
        }
        boolean expanded = node.isContainer()
                && (isRoot || expandedPaths.contains(path));
        rows.add(new TreeRow(path, depth, key, node, expanded));
        if (!expanded) {
            return;
        }
        int limit = childLimits == null ? Integer.MAX_VALUE
                : childLimits.getOrDefault(path, DEFAULT_CHILD_LIMIT);
        int shown = Math.min(node.values.size(), Math.max(1, limit));
        for (int i = 0; i < shown; i++) {
            if (rows.size() >= maxRows) {
                return;
            }
            if (node.type == JsonNode.Type.OBJECT) {
                String childKey = node.keys.get(i);
                flattenInto(node.values.get(i), path + "." + childKey,
                        depth + 1, childKey, expandedPaths, childLimits,
                        maxRows, rows, false);
            } else {
                flattenInto(node.values.get(i), path + "[" + i + "]",
                        depth + 1, "[" + i + "]", expandedPaths, childLimits,
                        maxRows, rows, false);
            }
        }
        int hidden = node.values.size() - shown;
        if (hidden > 0 && rows.size() < maxRows) {
            rows.add(new TreeRow(path + "#more", depth + 1, "", node, false,
                    path, hidden));
        }
    }

    /** Case-insensitive occurrence count (non-overlapping). */
    static int countOccurrences(String text, String query) {
        if (text == null || query == null || query.isEmpty()) {
            return 0;
        }
        String haystack = text.toLowerCase(Locale.ROOT);
        String needle = query.toLowerCase(Locale.ROOT);
        int count = 0;
        int from = 0;
        while (true) {
            int found = haystack.indexOf(needle, from);
            if (found < 0) {
                return count;
            }
            count++;
            from = found + needle.length();
        }
    }

    static String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }
}
