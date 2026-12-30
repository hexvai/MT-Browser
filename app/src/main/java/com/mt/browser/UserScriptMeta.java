package com.mt.browser;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure userscript metadata + match engine (Tampermonkey-inspired subset).
 * No Android dependencies so it is unit-testable on the JVM.
 *
 * Supported: @name @namespace @version @description @author @match @include
 * @exclude @run-at @grant @connect @downloadURL @updateURL.
 * Scripts are untrusted: this class only decides where a script may run and
 * which GM APIs it asked for; it never grants anything by itself.
 */
final class UserScriptMeta {
    private UserScriptMeta() {}

    enum RunAt { DOCUMENT_START, DOCUMENT_END, DOCUMENT_IDLE }

    static final class Meta {
        String name = "";
        String namespace = "";
        String version = "";
        String description = "";
        String author = "";
        String downloadUrl = "";
        String updateUrl = "";
        RunAt runAt = RunAt.DOCUMENT_IDLE;
        final List<String> matches = new ArrayList<>();
        final List<String> includes = new ArrayList<>();
        final List<String> excludes = new ArrayList<>();
        final List<String> grants = new ArrayList<>();
        final List<String> connects = new ArrayList<>();
        boolean hasBlock;

        String displayName() {
            return name.isEmpty() ? "Untitled script" : name;
        }

        String identity() {
            return (namespace + "\n" + name).toLowerCase(Locale.ROOT);
        }

        boolean grantNone() {
            return grants.isEmpty()
                    || (grants.size() == 1 && "none".equalsIgnoreCase(grants.get(0)));
        }

        boolean hasGrant(String api) {
            if (grantNone()) return false;
            for (String g : grants) {
                if (g.equalsIgnoreCase(api)) return true;
            }
            return false;
        }
    }

    static Meta parse(String source) {
        Meta meta = new Meta();
        if (source == null) return meta;
        boolean inBlock = false;
        for (String rawLine : source.split("\n", -1)) {
            String line = rawLine.trim();
            if (line.contains("==UserScript==") && !line.contains("==/UserScript==")) {
                inBlock = true;
                meta.hasBlock = true;
                continue;
            }
            if (line.contains("==/UserScript==")) break;
            if (!inBlock) continue;
            if (!line.startsWith("//")) continue;
            String body = line.substring(2).trim();
            if (!body.startsWith("@")) continue;
            int split = -1;
            for (int i = 1; i < body.length(); i++) {
                if (Character.isWhitespace(body.charAt(i))) { split = i; break; }
            }
            String key = (split < 0 ? body.substring(1) : body.substring(1, split))
                    .toLowerCase(Locale.ROOT);
            String value = split < 0 ? "" : body.substring(split).trim();
            switch (key) {
                case "name": if (meta.name.isEmpty()) meta.name = value; break;
                case "namespace": meta.namespace = value; break;
                case "version": meta.version = value; break;
                case "description": if (meta.description.isEmpty()) meta.description = value; break;
                case "author": meta.author = value; break;
                case "match": if (!value.isEmpty()) meta.matches.add(value); break;
                case "include": if (!value.isEmpty()) meta.includes.add(value); break;
                case "exclude": if (!value.isEmpty()) meta.excludes.add(value); break;
                case "grant": if (!value.isEmpty()) meta.grants.add(value); break;
                case "connect": if (!value.isEmpty()) meta.connects.add(value); break;
                case "downloadurl": meta.downloadUrl = value; break;
                case "updateurl": meta.updateUrl = value; break;
                case "run-at": meta.runAt = parseRunAt(value); break;
                default: break; // unknown keys are stored in source, ignored here
            }
        }
        return meta;
    }

    static RunAt parseRunAt(String value) {
        if (value == null) return RunAt.DOCUMENT_IDLE;
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "document-start": return RunAt.DOCUMENT_START;
            case "document-end": return RunAt.DOCUMENT_END;
            case "document-idle":
            case "document-body":
            default: return RunAt.DOCUMENT_IDLE;
        }
    }

    static String runAtName(RunAt runAt) {
        switch (runAt) {
            case DOCUMENT_START: return "document-start";
            case DOCUMENT_END: return "document-end";
            default: return "document-idle";
        }
    }

    /** Validation problems worth showing in the editor; empty = installable. */
    static List<String> validate(Meta meta) {
        List<String> problems = new ArrayList<>();
        if (!meta.hasBlock) problems.add("Missing ==UserScript== metadata block");
        if (meta.name.isEmpty()) problems.add("Missing @name");
        if (meta.matches.isEmpty() && meta.includes.isEmpty()) {
            problems.add("Missing @match or @include (script would never run)");
        }
        for (String pattern : meta.matches) {
            if (!isValidMatchPattern(pattern)) {
                problems.add("Invalid @match: " + pattern);
            }
        }
        for (String grant : meta.grants) {
            if (!isSupportedGrant(grant)) {
                problems.add("Unsupported @grant (ignored): " + grant);
            }
        }
        return problems;
    }

    static boolean isSupportedGrant(String grant) {
        if (grant == null) return false;
        switch (grant.trim()) {
            case "none":
            case "GM_setValue": case "GM_getValue": case "GM_deleteValue":
            case "GM_listValues": case "GM_addStyle": case "GM_log":
            case "GM_info": case "GM_xmlhttpRequest":
            case "GM.setValue": case "GM.getValue": case "GM.deleteValue":
            case "GM.listValues": case "GM.addStyle": case "GM.log":
            case "GM.xmlHttpRequest":
                return true;
            default:
                return false;
        }
    }

    // ---- URL matching ----

    static final class UrlParts {
        String scheme = "";
        String host = "";
        String path = "/";
    }

    static UrlParts parseUrl(String url) {
        UrlParts parts = new UrlParts();
        if (url == null) return parts;
        String u = url.trim();
        int schemeEnd = u.indexOf("://");
        if (schemeEnd < 0) return parts;
        parts.scheme = u.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String rest = u.substring(schemeEnd + 3);
        int pathStart = rest.indexOf('/');
        String authority = pathStart < 0 ? rest : rest.substring(0, pathStart);
        String path = pathStart < 0 ? "/" : rest.substring(pathStart);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        int colon = authority.indexOf(':');
        if (colon >= 0) authority = authority.substring(0, colon);
        parts.host = authority.toLowerCase(Locale.ROOT);
        parts.path = path.isEmpty() ? "/" : path;
        return parts;
    }

    static boolean isWebUrl(String url) {
        UrlParts p = parseUrl(url);
        return ("http".equals(p.scheme) || "https".equals(p.scheme)) && !p.host.isEmpty();
    }

    static boolean isValidMatchPattern(String pattern) {
        if (pattern == null) return false;
        String p = pattern.trim();
        if (p.equals("*") || p.equals("*://*/*")) return true;
        int schemeEnd = p.indexOf("://");
        if (schemeEnd <= 0) return false;
        String scheme = p.substring(0, schemeEnd);
        if (!scheme.equals("*") && !scheme.equals("http") && !scheme.equals("https")) {
            return false;
        }
        String rest = p.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        if (slash <= 0) return false; // host required, path required (may be /*)
        String host = rest.substring(0, slash);
        return !host.isEmpty() && !host.contains(" ");
    }

    /** Chrome/Tampermonkey @match: scheme://host/path, * wildcards. */
    static boolean matchPattern(String pattern, String url) {
        if (pattern == null || !isWebUrl(url)) return false;
        String p = pattern.trim();
        if (p.equals("*") || p.equals("*://*/*")) return true;
        if (!isValidMatchPattern(p)) return false;
        UrlParts u = parseUrl(url);
        int schemeEnd = p.indexOf("://");
        String scheme = p.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!scheme.equals("*") && !scheme.equals(u.scheme)) return false;
        String rest = p.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        String hostPattern = rest.substring(0, slash).toLowerCase(Locale.ROOT);
        String pathPattern = rest.substring(slash);
        if (!hostMatches(hostPattern, u.host)) return false;
        return globMatches(pathPattern, u.path);
    }

    static boolean hostMatches(String hostPattern, String host) {
        if (hostPattern == null || host == null) return false;
        String hp = hostPattern.trim().toLowerCase(Locale.ROOT);
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (hp.equals("*")) return true;
        if (hp.startsWith("*.")) {
            String base = hp.substring(2);
            return h.equals(base) || h.endsWith("." + base);
        }
        return h.equals(hp);
    }

    /** Glob where * matches any run of characters; everything else literal. */
    static boolean globMatches(String glob, String value) {
        if (glob == null || value == null) return false;
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') regex.append(".*");
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        regex.append("$");
        try {
            return Pattern.compile(regex.toString(), Pattern.DOTALL)
                    .matcher(value).matches();
        } catch (Exception e) {
            return false;
        }
    }

    /** @include: glob over the whole URL, or /regex/ form. */
    static boolean includeMatches(String include, String url) {
        if (include == null || !isWebUrl(url)) return false;
        String p = include.trim();
        if (p.length() > 2 && p.startsWith("/") && p.endsWith("/")) {
            try {
                return Pattern.compile(p.substring(1, p.length() - 1))
                        .matcher(url).find();
            } catch (Exception e) {
                return false;
            }
        }
        return globMatches(p, url);
    }

    /**
     * Full decision: (any @match or @include) and no @exclude, then the
     * user-edited domain allow/deny lists (deny wins, allow can widen).
     */
    static boolean shouldRun(Meta meta, String url,
                             List<String> extraAllow, List<String> extraDeny) {
        if (meta == null || !isWebUrl(url)) return false;
        UrlParts u = parseUrl(url);
        if (extraDeny != null) {
            for (String deny : extraDeny) {
                if (hostMatches(deny, u.host)) return false;
            }
        }
        for (String exclude : meta.excludes) {
            if (matchPattern(exclude, url) || includeMatches(exclude, url)) return false;
        }
        for (String match : meta.matches) {
            if (matchPattern(match, url)) return true;
        }
        for (String include : meta.includes) {
            if (includeMatches(include, url)) return true;
        }
        if (extraAllow != null) {
            for (String allow : extraAllow) {
                if (hostMatches(allow, u.host)) return true;
            }
        }
        return false;
    }

    /** @connect check for GM_xmlhttpRequest targets. No @connect = same rules as matches. */
    static boolean connectAllowed(Meta meta, String targetUrl) {
        if (meta == null || !isWebUrl(targetUrl)) return false;
        UrlParts u = parseUrl(targetUrl);
        if (meta.connects.isEmpty()) {
            for (String match : meta.matches) {
                if (matchPattern(match, targetUrl)) return true;
            }
            return false;
        }
        for (String connect : meta.connects) {
            String c = connect.trim().toLowerCase(Locale.ROOT);
            if (c.equals("*")) return true;
            if (c.contains("://")) {
                if (matchPattern(c, targetUrl)) return true;
            } else if (hostMatches(c, u.host)) {
                return true;
            }
        }
        return false;
    }

    /**
     * AndroidX WebKit document-start origin rules: scheme + host only
     * (path is re-checked in JS). Derived from @match/@include hosts.
     * Returns {"*"} when a pattern is host-wildcard; JS matcher still gates.
     */
    static Set<String> originRules(Meta meta, List<String> extraAllow) {
        Set<String> rules = new LinkedHashSet<>();
        List<String> patterns = new ArrayList<>(meta.matches);
        patterns.addAll(meta.includes);
        for (String pattern : patterns) {
            String p = pattern.trim();
            if (p.equals("*") || p.equals("*://*/*")) {
                rules.add("*");
                continue;
            }
            int schemeEnd = p.indexOf("://");
            if (schemeEnd < 0) {
                rules.add("*"); // glob include: cannot narrow, JS gates
                continue;
            }
            String scheme = p.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
            String rest = p.substring(schemeEnd + 3);
            int slash = rest.indexOf('/');
            String host = (slash < 0 ? rest : rest.substring(0, slash))
                    .toLowerCase(Locale.ROOT);
            if (host.equals("*") || host.isEmpty()) {
                rules.add("*");
                continue;
            }
            if (scheme.equals("*")) {
                rules.add("http://" + host);
                rules.add("https://" + host);
            } else {
                rules.add(scheme + "://" + host);
            }
        }
        if (extraAllow != null) {
            for (String allow : extraAllow) {
                String host = allow.trim().toLowerCase(Locale.ROOT);
                if (!host.isEmpty()) {
                    rules.add("http://" + host);
                    rules.add("https://" + host);
                }
            }
        }
        if (rules.contains("*")) {
            rules.clear();
            rules.add("*");
        }
        if (rules.isEmpty()) rules.add("*");
        return rules;
    }

    /** Duplicate-execution guard key: one run per script per document URL. */
    static String guardKey(String scriptId, String url) {
        String u = url == null ? "" : url;
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        return scriptId + "|" + u;
    }

    static List<String> splitList(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String part : text.split("[,\\n]")) {
            String v = part.trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    static String joinList(List<String> values) {
        return values == null ? "" : String.join(", ", values);
    }
}
