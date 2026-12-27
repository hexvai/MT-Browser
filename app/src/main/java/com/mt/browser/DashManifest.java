package com.mt.browser;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java DASH MPD segment matcher: parses {@code BaseURL} hierarchy and
 * {@code SegmentTemplate} / {@code SegmentList} / {@code SegmentBase} so the
 * media sheet can hide the individual segment/init files that belong to an
 * MPD (they are not standalone videos) while keeping unrelated files.
 *
 * <p>Parsing is regex-bounded, in the style of {@link MediaMeta}: no XML
 * parser is involved, so there is no XXE surface at all (DOCTYPE and entity
 * declarations are never expanded; only the five predefined XML entities and
 * numeric character references in attribute/text values are decoded).
 * Input, element, representation and matcher counts are all capped.
 *
 * <p>Specificity rule (never hide on extension or host alone): a matcher is
 * only built from a segment template, a concrete segment-list/base URL, or a
 * Representation-level {@code BaseURL} pointing at a media file. A generic
 * {@code BaseURL} (host root, or a directory shared by the whole page) never
 * creates a matcher by itself. Template patterns additionally need either a
 * literal directory segment in the path or at least
 * {@value #MIN_LITERAL_FILENAME_CHARS} literal filename characters, so a
 * root-level {@code $Number$.mp4} template cannot hide every numbered MP4
 * on the host.
 */
public final class DashManifest {

    private DashManifest() {
    }

    static final int MAX_MPD_CHARS = 512 * 1024;
    static final int MAX_MATCHERS = 512;
    static final int MAX_REPRESENTATIONS = 256;
    static final int MIN_LITERAL_FILENAME_CHARS = 6;

    private static final String[] SEGMENT_EXT = {
            ".mp4", ".m4a", ".m4v", ".m4s", ".webm", ".cmfv", ".cmfa"
    };

    /** Parse result: segment URL matchers for one MPD. Never null lists. */
    public static final class Parsed {
        private final List<Pattern> patterns = new ArrayList<>();
        private final Set<String> exactUrls = new HashSet<>();
        public int representationCount;

        public int matcherCount() {
            return patterns.size() + exactUrls.size();
        }

        /**
         * True when {@code url} is a segment/init file of this MPD. Query and
         * fragment are ignored, so a refreshed token on the same segment
         * still matches. Only media segment extensions can match; manifests
         * and unrelated files never do.
         */
        public boolean matches(String url) {
            if (url == null || matcherCount() == 0) {
                return false;
            }
            String target = matchTarget(url);
            if (target == null || !hasSegmentExt(target)) {
                return false;
            }
            if (exactUrls.contains(target)) {
                return true;
            }
            for (Pattern pattern : patterns) {
                if (pattern.matcher(target).matches()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Returns the subset of {@code urls} that are NOT segments of this
         * MPD, preserving order. Used to retroactively clean items captured
         * before the MPD was parsed.
         */
        public List<String> filterOutSegments(List<String> urls) {
            List<String> kept = new ArrayList<>();
            if (urls == null) {
                return kept;
            }
            for (String url : urls) {
                if (!matches(url)) {
                    kept.add(url);
                }
            }
            return kept;
        }
    }

    // -------------------------------------------------------------- parsing

    /** One open element on the parse stack. */
    private static final class Node {
        final String name;
        /** Effective base URL for children (parent base + own BaseURL). */
        String base;
        /** Own BaseURL text, resolved; null when absent. */
        String ownBase;
        String templateInit;
        String templateMedia;
        String listInit;
        final List<String> listMedia = new ArrayList<>();
        String segmentBaseInit;
        // Representation attributes.
        String repId;
        long repBandwidth;
        boolean sawRepresentation;
        boolean templateConsumed;

        Node(String name, String parentBase) {
            this.name = name;
            this.base = parentBase;
        }
    }

    private static final Pattern TAG = Pattern.compile(
            "<(/?)([A-Za-z][A-Za-z0-9_.:-]*)((?:[^>\"']|\"[^\"]*\"|'[^']*')*?)(/?)>");
    private static final Pattern ATTR = Pattern.compile(
            "([A-Za-z][A-Za-z0-9_.:-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
    private static final Pattern TEMPLATE_VAR = Pattern.compile(
            "\\$([A-Za-z]+)(%0[0-9]+d|%d)?\\$");

    /**
     * Parses {@code mpdText} (already size-bounded by the caller; re-capped
     * here) against the MPD's own URL for relative resolution.
     */
    public static Parsed parse(String mpdText, String mpdUrl) {
        Parsed parsed = new Parsed();
        if (mpdText == null || mpdText.isEmpty() || mpdUrl == null
                || !(mpdUrl.startsWith("http://") || mpdUrl.startsWith("https://"))) {
            return parsed;
        }
        String text = mpdText.length() > MAX_MPD_CHARS
                ? mpdText.substring(0, MAX_MPD_CHARS) : mpdText;
        // Comments and CDATA wrappers carry no segment info; dropping them
        // also keeps a commented-out template from creating matchers.
        text = text.replaceAll("(?s)<!--.*?-->", " ");
        text = text.replaceAll("(?s)<!\\[CDATA\\[(.*?)\\]\\]>", "$1");

        Deque<Node> stack = new ArrayDeque<>();
        Matcher tags = TAG.matcher(text);
        int lastEnd = 0;
        StringBuilder pendingText = new StringBuilder();
        while (tags.find()) {
            pendingText.append(text, lastEnd, tags.start());
            lastEnd = tags.end();
            boolean closing = "/".equals(tags.group(1));
            String rawName = tags.group(2);
            String name = localName(rawName);
            boolean selfClosing = "/".equals(tags.group(4))
                    || tags.group(3).trim().endsWith("/");

            if (closing) {
                String content = decodeXml(pendingText.toString()).trim();
                pendingText.setLength(0);
                closeNode(stack, name, content, mpdUrl, parsed);
                continue;
            }
            // Text before a child tag belongs to the parent (BaseURL text is
            // captured on its own close; anything else is ignored).
            pendingText.setLength(0);

            String parentBase = stack.isEmpty() ? mpdUrl : stack.peek().base;
            Node node = new Node(name, parentBase);
            Map<String, String> attrs = parseAttrs(tags.group(3));
            switch (name) {
                case "SegmentTemplate":
                    node.templateInit = attrs.get("initialization");
                    node.templateMedia = attrs.get("media");
                    break;
                case "SegmentList":
                    break;
                case "Initialization":
                    // SegmentList / SegmentBase initialization file.
                    String source = attrs.get("sourceURL");
                    if (source != null && !stack.isEmpty()) {
                        Node parent = stack.peek();
                        if ("SegmentBase".equals(parent.name)) {
                            parent.segmentBaseInit = source;
                        } else {
                            parent.listInit = source;
                        }
                    }
                    break;
                case "SegmentURL":
                    String media = attrs.get("media");
                    if (media != null && !stack.isEmpty()) {
                        Node parent = stack.peek();
                        if (parent.listMedia.size() < MAX_MATCHERS) {
                            parent.listMedia.add(media);
                        }
                    }
                    break;
                case "Representation":
                    node.repId = attrs.get("id");
                    node.repBandwidth = parseLong(attrs.get("bandwidth"));
                    if (!stack.isEmpty()) {
                        stack.peek().sawRepresentation = true;
                    }
                    break;
                default:
                    break;
            }
            stack.push(node);
            if (selfClosing) {
                closeNode(stack, name, "", mpdUrl, parsed);
            }
            if (parsed.matcherCount() >= MAX_MATCHERS) {
                break;
            }
        }
        return parsed;
    }

    /**
     * Pops up to and including the named node (tolerating unclosed inner
     * elements), applying BaseURL text and emitting matchers for completed
     * Representations / AdaptationSets.
     */
    private static void closeNode(Deque<Node> stack, String name, String content,
                                  String mpdUrl, Parsed parsed) {
        boolean found = false;
        for (Node node : stack) {
            if (node.name.equals(name)) {
                found = true;
                break;
            }
        }
        if (!found) {
            return;
        }
        while (!stack.isEmpty()) {
            Node node = stack.pop();
            boolean isTarget = node.name.equals(name);
            if ("BaseURL".equals(node.name) && !content.isEmpty()
                    && !stack.isEmpty()) {
                Node parent = stack.peek();
                String resolved = resolve(parent.base, content);
                if (resolved != null) {
                    parent.ownBase = resolved;
                    parent.base = resolved;
                }
            }
            // Segment addressing elements describe their parent
            // (Period/AdaptationSet/Representation): hand the values up.
            if (!stack.isEmpty() && ("SegmentTemplate".equals(node.name)
                    || "SegmentList".equals(node.name)
                    || "SegmentBase".equals(node.name))) {
                Node parent = stack.peek();
                if (node.templateInit != null) parent.templateInit = node.templateInit;
                if (node.templateMedia != null) parent.templateMedia = node.templateMedia;
                if (node.listInit != null) parent.listInit = node.listInit;
                if (!node.listMedia.isEmpty()) {
                    parent.listMedia.clear();
                    parent.listMedia.addAll(node.listMedia);
                }
                if (node.segmentBaseInit != null) {
                    parent.segmentBaseInit = node.segmentBaseInit;
                }
            }
            if ("Representation".equals(node.name)) {
                if (parsed.representationCount < MAX_REPRESENTATIONS) {
                    parsed.representationCount++;
                    emitForRepresentation(node, stack, parsed);
                }
            } else if ("AdaptationSet".equals(node.name) && !node.sawRepresentation) {
                // Template/list with no Representation children: match with
                // wildcard representation id / bandwidth.
                emitMatchers(node.base, effectiveTemplate(stack, node, true),
                        effectiveTemplate(stack, node, false),
                        node.listInit, node.listMedia, node.segmentBaseInit,
                        null, 0, parsed);
                node.templateConsumed = true;
            }
            if (isTarget) {
                break;
            }
        }
    }

    private static void emitForRepresentation(Node rep, Deque<Node> ancestors,
                                              Parsed parsed) {
        // Nearest SegmentTemplate/SegmentList/SegmentBase at Representation,
        // AdaptationSet or Period level; child attributes win over parent.
        String init = rep.templateInit;
        String media = rep.templateMedia;
        String listInit = rep.listInit;
        List<String> listMedia = rep.listMedia;
        String baseInit = rep.segmentBaseInit;
        for (Node ancestor : ancestors) {
            if (init == null) init = ancestor.templateInit;
            if (media == null) media = ancestor.templateMedia;
            if (listInit == null) listInit = ancestor.listInit;
            if (listMedia.isEmpty()) listMedia = ancestor.listMedia;
            if (baseInit == null) baseInit = ancestor.segmentBaseInit;
            if ("Period".equals(ancestor.name) || "MPD".equals(ancestor.name)) {
                break;
            }
        }
        emitMatchers(rep.base, init, media, listInit, listMedia, baseInit,
                rep.repId, rep.repBandwidth, parsed);
        // Single-file DASH: a Representation BaseURL that is itself a media
        // file is that representation's only segment. Exact match only.
        if (rep.ownBase != null) {
            String target = matchTarget(rep.ownBase);
            if (target != null && hasSegmentExt(target)
                    && parsed.matcherCount() < MAX_MATCHERS) {
                parsed.exactUrls.add(target);
            }
        }
    }

    private static String effectiveTemplate(Deque<Node> ancestors, Node node,
                                            boolean init) {
        String value = init ? node.templateInit : node.templateMedia;
        if (value != null) {
            return value;
        }
        for (Node ancestor : ancestors) {
            value = init ? ancestor.templateInit : ancestor.templateMedia;
            if (value != null) {
                return value;
            }
            if ("Period".equals(ancestor.name) || "MPD".equals(ancestor.name)) {
                break;
            }
        }
        return null;
    }

    private static void emitMatchers(String base, String templateInit,
                                     String templateMedia, String listInit,
                                     List<String> listMedia, String segmentBaseInit,
                                     String repId, long repBandwidth, Parsed parsed) {
        addTemplateMatcher(parsed, base, templateInit, repId, repBandwidth);
        addTemplateMatcher(parsed, base, templateMedia, repId, repBandwidth);
        addExactMatcher(parsed, base, listInit, repId, repBandwidth);
        addExactMatcher(parsed, base, segmentBaseInit, repId, repBandwidth);
        if (listMedia != null) {
            for (String media : listMedia) {
                addExactMatcher(parsed, base, media, repId, repBandwidth);
            }
        }
    }

    // ------------------------------------------------------------- matchers

    private static void addExactMatcher(Parsed parsed, String base, String ref,
                                        String repId, long repBandwidth) {
        if (ref == null || ref.trim().isEmpty()
                || parsed.matcherCount() >= MAX_MATCHERS) {
            return;
        }
        String substituted = substituteKnownVars(ref.trim(), repId, repBandwidth);
        if (substituted == null) {
            return; // still contains $Number$ etc: not a concrete URL
        }
        String resolved = resolve(base, substituted);
        String target = resolved == null ? null : matchTarget(resolved);
        if (target != null && hasSegmentExt(target)) {
            parsed.exactUrls.add(target);
        }
    }

    private static void addTemplateMatcher(Parsed parsed, String base, String template,
                                           String repId, long repBandwidth) {
        if (template == null || template.trim().isEmpty()
                || parsed.matcherCount() >= MAX_MATCHERS) {
            return;
        }
        // Replace template variables with path-safe placeholders so the
        // template can be resolved against the effective BaseURL first
        // ($Number%05d$ is not a legal URI as-is).
        List<String[]> vars = new ArrayList<>();
        StringBuffer placeholder = new StringBuffer();
        Matcher varMatcher = TEMPLATE_VAR.matcher(template.trim());
        while (varMatcher.find()) {
            String token = "__MTVAR" + vars.size() + "__";
            vars.add(new String[]{token, varMatcher.group(1), varMatcher.group(2)});
            varMatcher.appendReplacement(placeholder, Matcher.quoteReplacement(token));
        }
        varMatcher.appendTail(placeholder);
        String withPlaceholders = placeholder.toString().replace("$$", "__MTDOLLAR__");

        String resolved = resolve(base, withPlaceholders);
        String target = resolved == null ? null : matchTarget(resolved);
        if (target == null || !hasSegmentExt(stripPlaceholders(target))) {
            return;
        }
        if (!isSpecificEnough(target)) {
            return;
        }

        StringBuilder regex = new StringBuilder();
        int i = 0;
        while (i < target.length()) {
            String[] matchedVar = null;
            for (String[] var : vars) {
                if (target.startsWith(var[0], i)) {
                    matchedVar = var;
                    break;
                }
            }
            if (matchedVar != null) {
                regex.append(varPattern(matchedVar[1], matchedVar[2],
                        repId, repBandwidth));
                i += matchedVar[0].length();
            } else if (target.startsWith("__MTDOLLAR__", i)) {
                regex.append(Pattern.quote("$"));
                i += "__MTDOLLAR__".length();
            } else {
                int next = target.length();
                for (String[] var : vars) {
                    int at = target.indexOf(var[0], i);
                    if (at >= 0) next = Math.min(next, at);
                }
                int dollar = target.indexOf("__MTDOLLAR__", i);
                if (dollar >= 0) next = Math.min(next, dollar);
                regex.append(Pattern.quote(target.substring(i, next)));
                i = next;
            }
        }
        try {
            parsed.patterns.add(Pattern.compile(regex.toString()));
        } catch (Exception ignored) {
            // Malformed template: no matcher rather than a broken one.
        }
    }

    private static String varPattern(String var, String format,
                                     String repId, long repBandwidth) {
        switch (var) {
            case "RepresentationID":
                return repId != null && !repId.isEmpty()
                        ? Pattern.quote(repId) : "[^/]+";
            case "Bandwidth":
                return repBandwidth > 0
                        ? Pattern.quote(Long.toString(repBandwidth)) : "[0-9]+";
            case "Number":
            case "SubNumber":
            case "Time":
                int width = formatWidth(format);
                return width > 1 ? "[0-9]{" + width + ",}" : "[0-9]+";
            default:
                return "[^/]+";
        }
    }

    private static int formatWidth(String format) {
        if (format == null || !format.startsWith("%0")) {
            return 0;
        }
        try {
            return Integer.parseInt(format.substring(2, format.length() - 1));
        } catch (Exception e) {
            return 0;
        }
    }

    /** Substitutes known vars; null when an unknown/number var remains. */
    private static String substituteKnownVars(String ref, String repId,
                                              long repBandwidth) {
        Matcher matcher = TEMPLATE_VAR.matcher(ref);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String var = matcher.group(1);
            String replacement;
            if ("RepresentationID".equals(var) && repId != null && !repId.isEmpty()) {
                replacement = repId;
            } else if ("Bandwidth".equals(var) && repBandwidth > 0) {
                replacement = Long.toString(repBandwidth);
            } else {
                return null;
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString().replace("$$", "$");
    }

    /**
     * Specificity threshold for template patterns: the resolved path must
     * contain a literal directory segment, or the filename must carry at
     * least {@value #MIN_LITERAL_FILENAME_CHARS} literal characters besides
     * the extension and variables. Host + extension alone never matches.
     */
    private static boolean isSpecificEnough(String target) {
        int schemeEnd = target.indexOf("://");
        int pathStart = schemeEnd < 0 ? 0 : target.indexOf('/', schemeEnd + 3);
        String path = pathStart < 0 ? "" : target.substring(pathStart);
        String[] segments = path.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            String segment = stripPlaceholders(segments[i]);
            if (segment.length() >= 2) {
                return true;
            }
        }
        String filename = segments.length == 0 ? "" : segments[segments.length - 1];
        String literal = stripPlaceholders(filename);
        int dot = literal.lastIndexOf('.');
        if (dot > 0) {
            literal = literal.substring(0, dot);
        }
        return literal.length() >= MIN_LITERAL_FILENAME_CHARS;
    }

    private static String stripPlaceholders(String value) {
        return value.replaceAll("__MTVAR[0-9]+__", "")
                .replace("__MTDOLLAR__", "$");
    }

    // ------------------------------------------------------------------ URL

    /** Resolves {@code ref} against {@code base}; null when unusable. */
    static String resolve(String base, String ref) {
        if (base == null || ref == null) {
            return null;
        }
        String trimmed = ref.trim();
        if (trimmed.isEmpty() || trimmed.length() > 4096) {
            return null;
        }
        try {
            URI resolved = new URI(base).resolve(new URI(trimmed)).normalize();
            String scheme = resolved.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            return resolved.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Canonical match target: {@code scheme://host[:port]/path} with scheme
     * and host lower-cased and query/fragment dropped (tokens live there).
     * Null for non-http(s) or unparseable URLs.
     */
    static String matchTarget(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return null;
            }
            StringBuilder out = new StringBuilder();
            out.append(scheme.toLowerCase(Locale.ROOT)).append("://")
                    .append(host.toLowerCase(Locale.ROOT));
            if (uri.getPort() > 0) {
                out.append(':').append(uri.getPort());
            }
            String path = uri.getRawPath();
            out.append(path == null || path.isEmpty() ? "/" : path);
            return out.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasSegmentExt(String target) {
        String lower = target.toLowerCase(Locale.ROOT);
        for (String ext : SEGMENT_EXT) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    // ----------------------------------------------------------------- misc

    private static String localName(String rawName) {
        int colon = rawName.lastIndexOf(':');
        return colon >= 0 ? rawName.substring(colon + 1) : rawName;
    }

    private static Map<String, String> parseAttrs(String attrText) {
        Map<String, String> attrs = new HashMap<>();
        if (attrText == null) {
            return attrs;
        }
        Matcher matcher = ATTR.matcher(attrText);
        while (matcher.find()) {
            String value = matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
            attrs.put(localName(matcher.group(1)), decodeXml(value == null ? "" : value));
        }
        return attrs;
    }

    /** Decodes only predefined/numeric XML entities; never external ones. */
    static String decodeXml(String value) {
        if (value == null || value.indexOf('&') < 0) {
            return value == null ? "" : value;
        }
        StringBuilder out = new StringBuilder(value.length());
        int i = 0;
        while (i < value.length()) {
            char c = value.charAt(i);
            if (c != '&') {
                out.append(c);
                i++;
                continue;
            }
            int semi = value.indexOf(';', i);
            if (semi < 0 || semi - i > 12) {
                out.append(c);
                i++;
                continue;
            }
            String entity = value.substring(i + 1, semi);
            String decoded = null;
            switch (entity) {
                case "amp": decoded = "&"; break;
                case "lt": decoded = "<"; break;
                case "gt": decoded = ">"; break;
                case "quot": decoded = "\""; break;
                case "apos": decoded = "'"; break;
                default:
                    try {
                        int code = entity.startsWith("#x") || entity.startsWith("#X")
                                ? Integer.parseInt(entity.substring(2), 16)
                                : entity.startsWith("#")
                                ? Integer.parseInt(entity.substring(1)) : -1;
                        if (code > 0 && code <= 0x10FFFF) {
                            decoded = new String(Character.toChars(code));
                        }
                    } catch (Exception ignored) {
                        decoded = null;
                    }
                    break;
            }
            if (decoded == null) {
                out.append(value, i, semi + 1); // unknown entity: keep literal
            } else {
                out.append(decoded);
            }
            i = semi + 1;
        }
        return out.toString();
    }

    private static long parseLong(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
