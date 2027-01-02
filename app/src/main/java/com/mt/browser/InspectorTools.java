package com.mt.browser;

import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Pure-Java helpers for the professional Network inspector: JSONPath,
 * response comparison, HAR 1.2 export, multi-axis filtering, sensitive
 * header/URL masking, error analysis and timeline math. No Android deps.
 *
 * <p>Labels stay honest: captured = observed on the wire/JS boundary,
 * decrypted = plaintext the site's own JS produced, inferred = heuristic
 * classification. Keys are never guessed, stored or exported; sensitive
 * header values are masked in HAR always and in the UI by default.
 */
final class InspectorTools {

    private InspectorTools() {
    }

    // ------------------------------------------------------------ masking

    private static final String[] SENSITIVE_HEADERS = {
            "authorization", "cookie", "set-cookie", "x-api-key", "api-key",
            "apikey", "x-auth-token", "auth-token", "x-access-token",
            "access-token", "x-csrf-token", "x-xsrf-token", "proxy-authorization"
    };

    static boolean isSensitiveHeader(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        for (String sensitive : SENSITIVE_HEADERS) {
            if (lower.equals(sensitive)) {
                return true;
            }
        }
        return lower.contains("token") || lower.contains("secret")
                || lower.contains("password") || lower.endsWith("-key");
    }

    /** Masks sensitive header values in a "name: value" block. */
    static String maskHeaders(String headers) {
        if (headers == null || headers.isEmpty()) {
            return headers;
        }
        StringBuilder out = new StringBuilder(headers.length());
        for (String line : headers.split("\n", -1)) {
            int colon = line.indexOf(':');
            if (colon > 0 && isSensitiveHeader(line.substring(0, colon))) {
                out.append(line, 0, colon).append(": •••");
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        return out.toString().trim();
    }

    private static boolean isSensitiveParam(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("token") || lower.contains("key")
                || lower.contains("secret") || lower.contains("password")
                || lower.contains("auth") || lower.equals("sig")
                || lower.contains("signature") || lower.equals("session");
    }

    /** URL with sensitive query values masked, for list rows. */
    static String maskUrlForList(String url) {
        if (url == null) {
            return "";
        }
        int q = url.indexOf('?');
        if (q < 0) {
            return url;
        }
        String base = url.substring(0, q + 1);
        String rest = url.substring(q + 1);
        String fragment = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            fragment = rest.substring(hash);
            rest = rest.substring(0, hash);
        }
        StringBuilder out = new StringBuilder(base);
        String[] pairs = rest.split("&", -1);
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                out.append('&');
            }
            int eq = pairs[i].indexOf('=');
            if (eq > 0 && isSensitiveParam(pairs[i].substring(0, eq))) {
                out.append(pairs[i], 0, eq).append("=•••");
            } else {
                out.append(pairs[i]);
            }
        }
        return out.append(fragment).toString();
    }

    // ------------------------------------------------------------ URL parts

    static String hostOf(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        try {
            String host = new URI(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    static String pathOf(String url) {
        if (url == null || url.isEmpty()) {
            return "(page JS)";
        }
        try {
            URI uri = new URI(url);
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            if (uri.getRawQuery() != null) {
                path += "?" + uri.getRawQuery();
            }
            return maskUrlForList(path);
        } catch (Exception e) {
            return maskUrlForList(url);
        }
    }

    // -------------------------------------------------------------- filters

    /** Combined AND filter: keyword + domain + method + status + type. */
    static final class FilterSpec {
        String query = "";
        String domain;        // null = all
        String method;        // null = all
        String statusClass;   // null, "2xx","3xx","4xx","5xx","error","unknown"
        String type;          // null, badge label, "API", "Decrypted"
        String capture;       // null, "JS-observed", "Native", "Decrypted", "Inferred"

        boolean isEmpty() {
            return (query == null || query.trim().isEmpty())
                    && domain == null && method == null
                    && statusClass == null && type == null
                    && capture == null;
        }
    }

    static List<InspectorLog.Entry> applyFilter(List<InspectorLog.Entry> entries,
                                                FilterSpec spec) {
        List<InspectorLog.Entry> out = new ArrayList<>();
        if (spec == null || spec.isEmpty()) {
            out.addAll(entries);
            return out;
        }
        String needle = spec.query == null ? ""
                : spec.query.trim().toLowerCase(Locale.ROOT);
        for (InspectorLog.Entry e : entries) {
            if (spec.domain != null && !spec.domain.equals(hostOf(e.url))) {
                continue;
            }
            if (spec.method != null && !spec.method.equalsIgnoreCase(e.method)) {
                continue;
            }
            if (spec.statusClass != null
                    && !spec.statusClass.equals(statusClassOf(e))) {
                continue;
            }
            if (spec.type != null && !matchesType(e, spec.type)) {
                continue;
            }
            if (spec.capture != null && !matchesCapture(e, spec.capture)) {
                continue;
            }
            if (!needle.isEmpty() && !matchesKeyword(e, needle)) {
                continue;
            }
            out.add(e);
        }
        return out;
    }

    /** Capture-source axis: how the entry was observed. */
    static boolean matchesCapture(InspectorLog.Entry e, String capture) {
        switch (capture) {
            case "JS-observed":
                return e.isApi();
            case "Native":
                return e.source == InspectorLog.Source.INTERCEPT
                        || e.source == InspectorLog.Source.NATIVE_MEDIA;
            case "Proxy":
                return e.source == InspectorLog.Source.PROXY;
            case "Decrypted":
                return e.hasDecrypted()
                        || e.source == InspectorLog.Source.DECODED;
            case "Inferred":
                return e.classification.kind == InspectorLogic.Kind.ENCRYPTED
                        && e.decryptedBody == null;
            default:
                return true;
        }
    }

    /**
     * Origin-aware bridge validation. A JS report carries the reporting
     * frame's origin + URL and whether it claims to be the top frame.
     * Accepted when: origin (if present) is http(s) and its host matches
     * the frame URL host; a top-frame claim's frame host matches the tab
     * page host (when known). Cross-origin iframe reports are accepted
     * and labelled with their own origin — the hook runs inside that
     * frame, so it only ever sees that frame's own activity. Missing
     * origin (older hook) is accepted as unknown.
     */
    static boolean originAccepted(String frameOrigin, String frameUrl,
                                  boolean topFrame, String pageUrl) {
        String frameHost = hostOf(frameUrl);
        if (frameOrigin != null && !frameOrigin.isEmpty()) {
            if (!frameOrigin.startsWith("http://")
                    && !frameOrigin.startsWith("https://")) {
                return false;
            }
            String originHost = hostOf(frameOrigin);
            if (originHost.isEmpty()) {
                return false;
            }
            if (!frameHost.isEmpty() && !originHost.equals(frameHost)) {
                return false;
            }
            frameHost = originHost;
        }
        if (topFrame) {
            String pageHost = hostOf(pageUrl);
            if (!pageHost.isEmpty() && !frameHost.isEmpty()
                    && !pageHost.equals(frameHost)) {
                return false;
            }
        }
        return true;
    }

    static String statusClassOf(InspectorLog.Entry e) {
        if (e.error != null && !e.error.isEmpty()) {
            return "error";
        }
        if (e.status <= 0) {
            return e.status == 0 ? "error" : "unknown";
        }
        return (e.status / 100) + "xx";
    }

    private static boolean matchesType(InspectorLog.Entry e, String type) {
        if ("API".equals(type)) {
            return e.isApi();
        }
        if ("Decrypted".equals(type)) {
            return e.hasDecrypted() || e.source == InspectorLog.Source.DECODED;
        }
        if ("Encrypted".equals(type)) {
            InspectorLogic.Kind k = e.classification.kind;
            return k == InspectorLogic.Kind.ENCRYPTED
                    || k == InspectorLogic.Kind.BASE64
                    || k == InspectorLogic.Kind.HEX;
        }
        return type.equals(e.badge())
                || (e.contentType != null
                && e.contentType.toLowerCase(Locale.ROOT)
                        .contains(type.toLowerCase(Locale.ROOT)));
    }

    private static boolean matchesKeyword(InspectorLog.Entry e, String needle) {
        return e.url.toLowerCase(Locale.ROOT).contains(needle)
                || e.method.toLowerCase(Locale.ROOT).contains(needle)
                || e.badge().toLowerCase(Locale.ROOT).contains(needle)
                || (e.contentType != null
                        && e.contentType.toLowerCase(Locale.ROOT).contains(needle))
                || String.valueOf(e.status).contains(needle)
                || (e.error != null
                        && e.error.toLowerCase(Locale.ROOT).contains(needle));
    }

    static List<String> domainsOf(List<InspectorLog.Entry> entries) {
        Set<String> seen = new LinkedHashSet<>();
        for (InspectorLog.Entry e : entries) {
            String host = hostOf(e.url);
            if (!host.isEmpty()) {
                seen.add(host);
            }
        }
        return new ArrayList<>(seen);
    }

    static List<String> methodsOf(List<InspectorLog.Entry> entries) {
        Set<String> seen = new LinkedHashSet<>();
        for (InspectorLog.Entry e : entries) {
            seen.add(e.method.toUpperCase(Locale.ROOT));
        }
        return new ArrayList<>(seen);
    }

    // --------------------------------------------------------- error/timing

    /** Human error/health analysis lines for an entry. */
    static List<String> analyze(InspectorLog.Entry e) {
        List<String> out = new ArrayList<>();
        if (e.error != null && !e.error.isEmpty()) {
            out.add("Network error: " + e.error);
        } else if (e.status == 0) {
            out.add("Network error: request failed before a response "
                    + "(offline, DNS, CORS or aborted)");
        } else if (e.status < 0) {
            out.add("Status not exposed by WebView for this request type; "
                    + "fetch/XHR entries carry full status and body");
        } else if (e.status >= 500) {
            out.add("Server error " + e.status + " — the API failed server-side");
        } else if (e.status == 401 || e.status == 403) {
            out.add("Auth error " + e.status + " — login/token likely missing or expired");
        } else if (e.status == 404) {
            out.add("Not found (404) — endpoint or resource does not exist");
        } else if (e.status == 429) {
            out.add("Rate limited (429) — too many requests");
        } else if (e.status >= 400) {
            out.add("Client error " + e.status + " — check request payload/params");
        } else if (e.status >= 300) {
            out.add("Redirect " + e.status);
        }
        if (e.durationMs >= 3000) {
            out.add("Slow: " + formatDuration(e.durationMs));
        }
        if (e.truncated) {
            out.add("Body truncated for storage at 512 KB (original "
                    + InspectorLogic.formatSize(Math.max(0, e.responseSize)) + ")");
        }
        if (e.classification.kind == InspectorLogic.Kind.ENCRYPTED
                && e.decryptedBody == null) {
            out.add("Encrypted payload — decrypted plaintext not accessible "
                    + "(site JS did not expose it via hooked APIs)");
        }
        if (e.decryptedBody != null) {
            out.add("Decrypted plaintext captured from site JS"
                    + (e.decryptedVia != null ? " via " + e.decryptedVia : ""));
        }
        return out;
    }

    static String formatDuration(long ms) {
        if (ms < 0) {
            return "—";
        }
        if (ms < 1000) {
            return ms + " ms";
        }
        return String.format(Locale.ROOT, "%.2f s", ms / 1000.0);
    }

    /**
     * Timeline geometry: returns {offsetFraction, widthFraction} of an
     * entry inside the session window [windowStart, windowEnd].
     */
    static float[] timelineFractions(long start, long durationMs,
                                     long windowStart, long windowEnd) {
        long span = Math.max(1L, windowEnd - windowStart);
        float offset = (float) (start - windowStart) / span;
        float width = durationMs <= 0 ? 0.01f : (float) durationMs / span;
        offset = Math.max(0f, Math.min(0.99f, offset));
        width = Math.max(0.01f, Math.min(1f - offset, width));
        return new float[]{offset, width};
    }

    // ------------------------------------------------------------- JSONPath

    static final class PathMatch {
        final String path;
        final InspectorLogic.JsonNode node;

        PathMatch(String path, InspectorLogic.JsonNode node) {
            this.path = path;
            this.node = node;
        }

        String valueSummary() {
            switch (node.type) {
                case OBJECT: return "{ " + node.childCount() + " keys }";
                case ARRAY: return "[ " + node.childCount() + " items ]";
                case STRING: return InspectorLogic.quote(node.text);
                default: return node.text;
            }
        }

        /** Copyable value: pretty JSON for containers, raw for scalars. */
        String copyValue() {
            if (node.isContainer()) {
                StringBuilder out = new StringBuilder();
                writeCompact(node, out);
                return out.toString();
            }
            return node.type == InspectorLogic.JsonNode.Type.STRING
                    ? node.text : node.text;
        }
    }

    private static void writeCompact(InspectorLogic.JsonNode node, StringBuilder out) {
        switch (node.type) {
            case OBJECT:
                out.append('{');
                for (int i = 0; i < node.values.size(); i++) {
                    if (i > 0) out.append(',');
                    out.append(InspectorLogic.quote(node.keys.get(i))).append(':');
                    writeCompact(node.values.get(i), out);
                }
                out.append('}');
                break;
            case ARRAY:
                out.append('[');
                for (int i = 0; i < node.values.size(); i++) {
                    if (i > 0) out.append(',');
                    writeCompact(node.values.get(i), out);
                }
                out.append(']');
                break;
            case STRING:
                out.append(InspectorLogic.quote(node.text));
                break;
            default:
                out.append(node.text);
                break;
        }
    }

    static final int MAX_PATH_MATCHES = 200;

    /**
     * JSONPath subset: {@code $}, {@code .key}, {@code ['key']},
     * {@code [n]} (negative from end), {@code [*]}, {@code ..key},
     * {@code ..*}, and basic filters {@code [?(@.x==1)]},
     * {@code [?(@.x)]} with ==, !=, &gt;, &lt;, &gt;=, &lt;= against
     * number/string/boolean/null literals. Returns null on syntax error.
     */
    static List<PathMatch> jsonPath(InspectorLogic.JsonNode root, String expr) {
        if (root == null || expr == null) {
            return null;
        }
        String e = expr.trim();
        if (!e.startsWith("$")) {
            return null;
        }
        List<Object> steps = parseSteps(e);
        if (steps == null) {
            return null;
        }
        List<PathMatch> current = new ArrayList<>();
        current.add(new PathMatch("$", root));
        for (Object step : steps) {
            List<PathMatch> next = new ArrayList<>();
            for (PathMatch match : current) {
                applyStep(match, step, next);
                if (next.size() >= MAX_PATH_MATCHES) {
                    break;
                }
            }
            current = next;
            if (current.isEmpty()) {
                break;
            }
        }
        if (current.size() > MAX_PATH_MATCHES) {
            current = new ArrayList<>(current.subList(0, MAX_PATH_MATCHES));
        }
        return current;
    }

    // Step encodings: String key, Integer index, "*" wildcard,
    // "..key"/"..*" recursive, String[] filter {path, op, literal}
    private static List<Object> parseSteps(String e) {
        List<Object> steps = new ArrayList<>();
        int i = 1;
        while (i < e.length()) {
            char c = e.charAt(i);
            if (c == '.') {
                boolean recursive = i + 1 < e.length() && e.charAt(i + 1) == '.';
                i += recursive ? 2 : 1;
                if (i < e.length() && e.charAt(i) == '*') {
                    steps.add(recursive ? "..*" : "*");
                    i++;
                    continue;
                }
                int start = i;
                while (i < e.length()) {
                    char ch = e.charAt(i);
                    if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '$'
                            || ch == '-') {
                        i++;
                    } else {
                        break;
                    }
                }
                if (start == i) {
                    return null;
                }
                String key = e.substring(start, i);
                steps.add(recursive ? ".." + key : key);
            } else if (c == '[') {
                int close = findCloseBracket(e, i);
                if (close < 0) {
                    return null;
                }
                String inside = e.substring(i + 1, close).trim();
                i = close + 1;
                if (inside.equals("*")) {
                    steps.add("*");
                } else if (inside.startsWith("?(") && inside.endsWith(")")) {
                    String[] filter = parseFilter(
                            inside.substring(2, inside.length() - 1).trim());
                    if (filter == null) {
                        return null;
                    }
                    steps.add(filter);
                } else if ((inside.startsWith("'") && inside.endsWith("'"))
                        || (inside.startsWith("\"") && inside.endsWith("\""))) {
                    steps.add(inside.substring(1, inside.length() - 1));
                } else {
                    try {
                        steps.add(Integer.parseInt(inside));
                    } catch (NumberFormatException ex) {
                        return null;
                    }
                }
            } else {
                return null;
            }
        }
        return steps;
    }

    private static int findCloseBracket(String e, int open) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < e.length(); i++) {
            char c = e.charAt(i);
            if (quote != 0) {
                if (c == quote && e.charAt(i - 1) != '\\') {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '[' || c == '(') {
                depth++;
            } else if (c == ']' || c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String[] parseFilter(String body) {
        if (!body.startsWith("@")) {
            return null;
        }
        String[] ops = {"==", "!=", ">=", "<=", ">", "<"};
        for (String op : ops) {
            int idx = body.indexOf(op);
            if (idx > 0) {
                String path = body.substring(1, idx).trim(); // ".x.y" or ""
                String literal = body.substring(idx + op.length()).trim();
                if (literal.isEmpty()) {
                    return null;
                }
                return new String[]{path, op, literal};
            }
        }
        // Existence: @.x
        String path = body.substring(1).trim();
        if (path.isEmpty() || path.startsWith(".")) {
            return new String[]{path, "exists", ""};
        }
        return null;
    }

    private static void applyStep(PathMatch match, Object step,
                                  List<PathMatch> out) {
        InspectorLogic.JsonNode node = match.node;
        if (step instanceof Integer) {
            if (node.type == InspectorLogic.JsonNode.Type.ARRAY) {
                int idx = (Integer) step;
                if (idx < 0) {
                    idx += node.values.size();
                }
                if (idx >= 0 && idx < node.values.size()) {
                    out.add(new PathMatch(match.path + "[" + idx + "]",
                            node.values.get(idx)));
                }
            }
        } else if (step instanceof String[]) {
            String[] filter = (String[]) step;
            // Filter applies to array items (or the node itself).
            if (node.type == InspectorLogic.JsonNode.Type.ARRAY) {
                for (int i = 0; i < node.values.size(); i++) {
                    if (filterMatches(node.values.get(i), filter)) {
                        out.add(new PathMatch(match.path + "[" + i + "]",
                                node.values.get(i)));
                    }
                }
            } else if (filterMatches(node, filter)) {
                out.add(match);
            }
        } else {
            String key = (String) step;
            if (key.equals("*")) {
                addChildren(match, out);
            } else if (key.startsWith("..")) {
                String wanted = key.substring(2);
                collectRecursive(match, wanted, out);
            } else if (node.type == InspectorLogic.JsonNode.Type.OBJECT) {
                for (int i = 0; i < node.keys.size(); i++) {
                    if (node.keys.get(i).equals(key)) {
                        out.add(new PathMatch(childPath(match.path, key),
                                node.values.get(i)));
                    }
                }
            }
        }
    }

    private static String childPath(String parent, String key) {
        if (key.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            return parent + "." + key;
        }
        return parent + "['" + key.replace("'", "\\'") + "']";
    }

    private static void addChildren(PathMatch match, List<PathMatch> out) {
        InspectorLogic.JsonNode node = match.node;
        if (node.type == InspectorLogic.JsonNode.Type.OBJECT) {
            for (int i = 0; i < node.keys.size(); i++) {
                out.add(new PathMatch(childPath(match.path, node.keys.get(i)),
                        node.values.get(i)));
            }
        } else if (node.type == InspectorLogic.JsonNode.Type.ARRAY) {
            for (int i = 0; i < node.values.size(); i++) {
                out.add(new PathMatch(match.path + "[" + i + "]",
                        node.values.get(i)));
            }
        }
    }

    private static void collectRecursive(PathMatch match, String wanted,
                                         List<PathMatch> out) {
        if (out.size() >= MAX_PATH_MATCHES) {
            return;
        }
        InspectorLogic.JsonNode node = match.node;
        if (node.type == InspectorLogic.JsonNode.Type.OBJECT) {
            for (int i = 0; i < node.keys.size(); i++) {
                String key = node.keys.get(i);
                PathMatch child = new PathMatch(childPath(match.path, key),
                        node.values.get(i));
                if (wanted.equals("*") || wanted.equals(key)) {
                    out.add(child);
                }
                collectRecursive(child, wanted, out);
            }
        } else if (node.type == InspectorLogic.JsonNode.Type.ARRAY) {
            for (int i = 0; i < node.values.size(); i++) {
                PathMatch child = new PathMatch(match.path + "[" + i + "]",
                        node.values.get(i));
                if (wanted.equals("*")) {
                    out.add(child);
                }
                collectRecursive(child, wanted, out);
            }
        }
    }

    private static boolean filterMatches(InspectorLogic.JsonNode node,
                                         String[] filter) {
        InspectorLogic.JsonNode target = node;
        String path = filter[0];
        if (path.startsWith(".")) {
            for (String part : path.substring(1).split("\\.")) {
                if (target == null
                        || target.type != InspectorLogic.JsonNode.Type.OBJECT) {
                    return false;
                }
                InspectorLogic.JsonNode found = null;
                for (int i = 0; i < target.keys.size(); i++) {
                    if (target.keys.get(i).equals(part)) {
                        found = target.values.get(i);
                        break;
                    }
                }
                target = found;
            }
        }
        if (target == null) {
            return false;
        }
        String op = filter[1];
        if (op.equals("exists")) {
            return true;
        }
        String literal = filter[2];
        // String literal
        if ((literal.startsWith("'") && literal.endsWith("'"))
                || (literal.startsWith("\"") && literal.endsWith("\""))) {
            String wanted = literal.substring(1, literal.length() - 1);
            boolean equal = target.type == InspectorLogic.JsonNode.Type.STRING
                    && wanted.equals(target.text);
            return op.equals("==") ? equal : op.equals("!=") && !equal;
        }
        if (literal.equals("true") || literal.equals("false")
                || literal.equals("null")) {
            boolean equal = literal.equals(target.text);
            return op.equals("==") ? equal : op.equals("!=") && !equal;
        }
        try {
            double wanted = Double.parseDouble(literal);
            if (target.type != InspectorLogic.JsonNode.Type.NUMBER) {
                return false;
            }
            double actual = Double.parseDouble(target.text);
            switch (op) {
                case "==": return actual == wanted;
                case "!=": return actual != wanted;
                case ">": return actual > wanted;
                case "<": return actual < wanted;
                case ">=": return actual >= wanted;
                case "<=": return actual <= wanted;
                default: return false;
            }
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ----------------------------------------------------------------- diff

    static final class Diff {
        final List<String> summary = new ArrayList<>();
        final List<String> added = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        final List<String> changed = new ArrayList<>();
        boolean json;
    }

    private static final int MAX_DIFF_PATHS = 5_000;
    private static final int MAX_DIFF_ROWS = 200;

    static Diff compare(InspectorLog.Entry a, InspectorLog.Entry b) {
        Diff diff = new Diff();
        diff.summary.add("A: " + a.method + " " + statusText(a) + " · "
                + InspectorLogic.formatSize(sizeOf(a)) + " · "
                + formatDuration(a.durationMs) + " · " + a.badge());
        diff.summary.add("B: " + b.method + " " + statusText(b) + " · "
                + InspectorLogic.formatSize(sizeOf(b)) + " · "
                + formatDuration(b.durationMs) + " · " + b.badge());
        diff.summary.add("URL " + (a.url.equals(b.url) ? "same" : "different"));
        String bodyA = bestBody(a);
        String bodyB = bestBody(b);
        InspectorLogic.JsonNode jsonA = InspectorLogic.tryParseJson(
                bodyA == null ? "" : bodyA);
        InspectorLogic.JsonNode jsonB = InspectorLogic.tryParseJson(
                bodyB == null ? "" : bodyB);
        if (jsonA != null && jsonB != null) {
            diff.json = true;
            Map<String, String> flatA = flattenScalars(jsonA);
            Map<String, String> flatB = flattenScalars(jsonB);
            for (Map.Entry<String, String> e : flatB.entrySet()) {
                if (!flatA.containsKey(e.getKey())) {
                    addCapped(diff.added, e.getKey() + " = " + e.getValue());
                } else if (!flatA.get(e.getKey()).equals(e.getValue())) {
                    addCapped(diff.changed, e.getKey() + ": "
                            + flatA.get(e.getKey()) + " → " + e.getValue());
                }
            }
            for (Map.Entry<String, String> e : flatA.entrySet()) {
                if (!flatB.containsKey(e.getKey())) {
                    addCapped(diff.removed, e.getKey() + " = " + e.getValue());
                }
            }
        } else {
            // Text line diff (set based, capped).
            Set<String> linesA = lineSet(bodyA);
            Set<String> linesB = lineSet(bodyB);
            for (String line : linesB) {
                if (!linesA.contains(line)) {
                    addCapped(diff.added, line);
                }
            }
            for (String line : linesA) {
                if (!linesB.contains(line)) {
                    addCapped(diff.removed, line);
                }
            }
        }
        return diff;
    }

    private static void addCapped(List<String> list, String value) {
        if (list.size() < MAX_DIFF_ROWS) {
            list.add(value.length() > 300 ? value.substring(0, 300) + "…" : value);
        }
    }

    private static String statusText(InspectorLog.Entry e) {
        return e.status > 0 ? String.valueOf(e.status)
                : e.status == 0 ? "error" : "—";
    }

    static long sizeOf(InspectorLog.Entry e) {
        if (e.responseSize >= 0) {
            return e.responseSize;
        }
        return e.responseBody == null ? 0 : e.responseBody.length();
    }

    /** Decrypted plaintext when present, else captured response. */
    static String bestBody(InspectorLog.Entry e) {
        return e.decryptedBody != null ? e.decryptedBody : e.responseBody;
    }

    private static Map<String, String> flattenScalars(InspectorLogic.JsonNode root) {
        Map<String, String> out = new LinkedHashMap<>();
        flattenInto(root, "$", out);
        return out;
    }

    private static void flattenInto(InspectorLogic.JsonNode node, String path,
                                    Map<String, String> out) {
        if (out.size() >= MAX_DIFF_PATHS) {
            return;
        }
        if (!node.isContainer()) {
            String value = node.type == InspectorLogic.JsonNode.Type.STRING
                    ? InspectorLogic.quote(node.text) : node.text;
            out.put(path, value);
            return;
        }
        if (node.values.isEmpty()) {
            out.put(path, node.type == InspectorLogic.JsonNode.Type.OBJECT
                    ? "{}" : "[]");
            return;
        }
        for (int i = 0; i < node.values.size(); i++) {
            String child = node.type == InspectorLogic.JsonNode.Type.OBJECT
                    ? childPath(path, node.keys.get(i)) : path + "[" + i + "]";
            flattenInto(node.values.get(i), child, out);
        }
    }

    private static Set<String> lineSet(String body) {
        Set<String> out = new LinkedHashSet<>();
        if (body == null) {
            return out;
        }
        for (String line : body.split("\n", -1)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && out.size() < MAX_DIFF_PATHS) {
                out.add(trimmed);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ HAR

    private static final int MAX_HAR_BODY_CHARS = 256 * 1024;

    /**
     * HAR 1.2 export. Sensitive headers and token query values are always
     * masked; bodies capped; timings from JS capture where available.
     */
    static String buildHar(List<InspectorLog.Entry> entries, String pageUrl,
                           long sessionStartMillis) {
        StringBuilder out = new StringBuilder();
        out.append("{\"log\":{\"version\":\"1.2\",");
        out.append("\"creator\":{\"name\":\"MT Browser Network Inspector\","
                + "\"version\":\"1.0.2\"},");
        out.append("\"pages\":[{\"startedDateTime\":")
                .append(InspectorLogic.quote(isoTime(sessionStartMillis)))
                .append(",\"id\":\"page_1\",\"title\":")
                .append(InspectorLogic.quote(maskUrlForList(
                        pageUrl == null ? "" : pageUrl)))
                .append(",\"pageTimings\":{}}],");
        out.append("\"entries\":[");
        boolean first = true;
        // Oldest first in HAR.
        for (int i = entries.size() - 1; i >= 0; i--) {
            InspectorLog.Entry e = entries.get(i);
            if (e.source == InspectorLog.Source.DECRYPTED
                    || e.source == InspectorLog.Source.DECODED) {
                continue;
            }
            if (!first) {
                out.append(',');
            }
            first = false;
            appendHarEntry(out, e);
        }
        out.append("]}}");
        return out.toString();
    }

    private static void appendHarEntry(StringBuilder out, InspectorLog.Entry e) {
        long duration = Math.max(0, e.durationMs);
        out.append("{\"pageref\":\"page_1\",\"startedDateTime\":")
                .append(InspectorLogic.quote(isoTime(e.timeMillis)))
                .append(",\"time\":").append(duration)
                .append(",\"request\":{");
        out.append("\"method\":").append(InspectorLogic.quote(e.method))
                .append(",\"url\":")
                .append(InspectorLogic.quote(maskUrlForList(e.url)))
                .append(",\"httpVersion\":\"HTTP/1.1\",\"headers\":");
        appendHarHeaders(out, e.requestHeaders);
        out.append(",\"queryString\":");
        appendHarQuery(out, e.url);
        out.append(",\"headersSize\":-1,\"bodySize\":")
                .append(e.requestBody == null ? 0 : e.requestBody.length());
        if (e.requestBody != null) {
            out.append(",\"postData\":{\"mimeType\":")
                    .append(InspectorLogic.quote(contentTypeOf(e.requestHeaders,
                            "text/plain")))
                    .append(",\"text\":")
                    .append(InspectorLogic.quote(cap(e.requestBody,
                            MAX_HAR_BODY_CHARS)))
                    .append('}');
        }
        out.append("},\"response\":{");
        out.append("\"status\":").append(Math.max(0, e.status))
                .append(",\"statusText\":")
                .append(InspectorLogic.quote(statusText(e)))
                .append(",\"httpVersion\":\"HTTP/1.1\",\"headers\":");
        appendHarHeaders(out, e.responseHeaders);
        String body = e.responseBody == null ? "" : e.responseBody;
        out.append(",\"content\":{\"size\":").append(sizeOf(e))
                .append(",\"mimeType\":")
                .append(InspectorLogic.quote(e.contentType == null
                        ? "text/plain" : e.contentType))
                .append(",\"text\":")
                .append(InspectorLogic.quote(cap(body, MAX_HAR_BODY_CHARS)))
                .append('}');
        out.append(",\"redirectURL\":\"\",\"headersSize\":-1,\"bodySize\":")
                .append(sizeOf(e));
        out.append("},\"cache\":{},\"timings\":{\"send\":0,\"wait\":")
                .append(duration).append(",\"receive\":0}");
        if (e.error != null && !e.error.isEmpty()) {
            out.append(",\"comment\":")
                    .append(InspectorLogic.quote("error: " + e.error));
        }
        out.append('}');
    }

    private static void appendHarHeaders(StringBuilder out, String headers) {
        out.append('[');
        boolean first = true;
        if (headers != null) {
            for (String line : headers.split("\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (isSensitiveHeader(name)) {
                    value = "•••";
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append("{\"name\":").append(InspectorLogic.quote(name))
                        .append(",\"value\":")
                        .append(InspectorLogic.quote(value)).append('}');
            }
        }
        out.append(']');
    }

    private static void appendHarQuery(StringBuilder out, String url) {
        out.append('[');
        int q = url == null ? -1 : url.indexOf('?');
        if (q >= 0) {
            String rest = url.substring(q + 1);
            int hash = rest.indexOf('#');
            if (hash >= 0) {
                rest = rest.substring(0, hash);
            }
            boolean first = true;
            for (String pair : rest.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name = eq >= 0 ? pair.substring(0, eq) : pair;
                String value = eq >= 0 ? pair.substring(eq + 1) : "";
                if (isSensitiveParam(name)) {
                    value = "•••";
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append("{\"name\":").append(InspectorLogic.quote(name))
                        .append(",\"value\":")
                        .append(InspectorLogic.quote(value)).append('}');
            }
        }
        out.append(']');
    }

    private static String contentTypeOf(String headers, String fallback) {
        if (headers != null) {
            for (String line : headers.split("\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && "content-type".equalsIgnoreCase(
                        line.substring(0, colon).trim())) {
                    return line.substring(colon + 1).trim();
                }
            }
        }
        return fallback;
    }

    private static String cap(String value, int max) {
        return value.length() > max ? value.substring(0, max) : value;
    }

    static String isoTime(long millis) {
        SimpleDateFormat format = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(millis));
    }
}
