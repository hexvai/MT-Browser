package com.mt.browser;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Small Adblock/uBlock-compatible engine.
 *
 * <p>Supported: host rules ({@code ||host^}), bare host rules, host/path rules, regex rules,
 * {@code @@} exceptions, {@code $domain=}, third/first-party, common resource-type modifiers,
 * cosmetic hiding ({@code ##selector}), and a small subset of scriptlets ({@code ##+js}):
 * {@code set}/{@code set-constant}, {@code ra}/{@code remove-attr}, and
 * {@code no-window-open-if}/{@code nowoif}. Procedural rules ({@code :style}, {@code #?#},
 * {@code #$#}, {@code #%#}) are ignored.
 *
 * <p>The parsed engine can be written to and read from a compact binary stream so a cold
 * start can skip re-parsing every filter list (see {@link AdBlocker}).
 */
public final class FilterEngine {

    private static final int T_SCRIPT = 1;
    private static final int T_IMAGE = 1 << 1;
    private static final int T_STYLESHEET = 1 << 2;
    private static final int T_MEDIA = 1 << 3;
    private static final int T_XHR = 1 << 4;
    private static final int T_DOCUMENT = 1 << 5;
    private static final int T_SUBDOCUMENT = 1 << 6;
    private static final int T_FONT = 1 << 7;
    private static final int T_OTHER = 1 << 8;

    /** Bump whenever the binary layout or the matching semantics change. */
    private static final int SERIAL_VERSION = 1;
    private static final int MAX_SERIAL_STRING = 8 * 1024 * 1024;

    private final Map<String, List<Rule>> hostBlock = new ConcurrentHashMap<>();
    private final List<Rule> genericBlock = new CopyOnWriteArrayList<>();
    private final Map<String, List<Rule>> hostAllow = new ConcurrentHashMap<>();
    private final List<Rule> genericAllow = new CopyOnWriteArrayList<>();

    private final Set<String> genericCosmetic = ConcurrentHashMap.newKeySet();
    private final Map<String, List<String>> domainCosmetic = new ConcurrentHashMap<>();
    private final Set<String> genericCosmeticExceptions = ConcurrentHashMap.newKeySet();
    private final Map<String, List<String>> domainCosmeticExceptions = new ConcurrentHashMap<>();

    private final List<Scriptlet> genericScriptlets = new CopyOnWriteArrayList<>();
    private final Map<String, List<Scriptlet>> domainScriptlets = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------------------------

    public void addFilterList(@NonNull String text) {
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("!") || line.startsWith("[")
                    || line.startsWith(";")) {
                continue;
            }
            try {
                if (line.contains("##") || line.contains("#@#") || line.contains("#?#")
                        || line.contains("#$#") || line.contains("#%#")) {
                    parseCosmetic(line);
                    continue;
                }
                boolean exception = line.startsWith("@@");
                if (exception) {
                    line = line.substring(2);
                }
                Rule rule = parseNetwork(line, exception);
                if (rule != null) {
                    store(rule);
                }
            } catch (Exception ignored) {
                // Skip malformed rules.
            }
        }
    }

    private void parseCosmetic(@NonNull String line) {
        int exceptionIdx = line.indexOf("#@#");
        if (exceptionIdx >= 0) {
            parseCosmeticRule(line.substring(0, exceptionIdx),
                    line.substring(exceptionIdx + 3), true);
            return;
        }
        if (line.contains("#?#") || line.contains("#$#") || line.contains("#%#")) {
            return;
        }
        int idx = line.indexOf("##");
        if (idx < 0) {
            return;
        }
        parseCosmeticRule(line.substring(0, idx), line.substring(idx + 2), false);
    }

    private void parseCosmeticRule(@NonNull String domainPart, @NonNull String rawSelector,
                                   boolean exception) {
        String selector = rawSelector.trim();
        if (selector.isEmpty()) {
            return;
        }
        if (selector.startsWith("+js(")) {
            // Scriptlet exceptions are not supported yet; only active rules are stored.
            if (!exception) {
                parseScriptlet(domainPart, selector);
            }
            return;
        }
        if (selector.contains(":style(") || selector.contains(":remove(")
                || selector.contains(":has-text(") || selector.contains(":matches-")) {
            return;
        }

        String domains = domainPart.trim();
        if (domains.isEmpty()) {
            if (exception) {
                genericCosmeticExceptions.add(selector);
            } else {
                genericCosmetic.add(selector);
            }
            return;
        }

        Map<String, List<String>> target = exception
                ? domainCosmeticExceptions : domainCosmetic;
        for (String rawDomain : domains.split(",")) {
            String domain = rawDomain.trim().toLowerCase(Locale.ROOT);
            if (domain.isEmpty() || domain.startsWith("~") || domain.contains("*")) {
                continue;
            }
            List<String> list =
                    target.computeIfAbsent(domain, k -> new CopyOnWriteArrayList<>());
            if (!list.contains(selector)) {
                list.add(selector);
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Scriptlets
    // ------------------------------------------------------------------------------------

    private void parseScriptlet(@NonNull String domainPart, @NonNull String selector) {
        if (!selector.startsWith("+js(") || !selector.endsWith(")")) {
            return;
        }
        String inner = selector.substring(4, selector.length() - 1).trim();
        if (inner.isEmpty()) {
            return;
        }
        List<String> parts = splitScriptletArgs(inner);
        if (parts.isEmpty()) {
            return;
        }
        String name = parts.get(0).trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) {
            return;
        }
        List<String> args = new ArrayList<>(parts.subList(1, parts.size()));
        String code = buildScriptletCode(name, args);
        if (code == null) {
            return;
        }
        Scriptlet scriptlet = new Scriptlet(name, args, code);

        String domains = domainPart.trim();
        if (domains.isEmpty()) {
            addScriptlet(genericScriptlets, scriptlet);
            return;
        }
        for (String rawDomain : domains.split(",")) {
            String domain = rawDomain.trim().toLowerCase(Locale.ROOT);
            if (domain.isEmpty() || domain.startsWith("~") || domain.contains("*")) {
                continue;
            }
            addScriptlet(domainScriptlets.computeIfAbsent(domain,
                    k -> new CopyOnWriteArrayList<>()), scriptlet);
        }
    }

    private static void addScriptlet(@NonNull List<Scriptlet> list,
                                     @NonNull Scriptlet scriptlet) {
        for (Scriptlet existing : list) {
            if (existing.key.equals(scriptlet.key)) {
                return;
            }
        }
        list.add(scriptlet);
    }

    @Nullable
    private static String buildScriptletCode(@NonNull String name,
                                             @NonNull List<String> args) {
        switch (name) {
            case "set":
            case "set-constant":
                return buildSetConstant(args);
            case "ra":
            case "remove-attr":
                return buildRemoveAttr(args);
            case "no-window-open-if":
            case "nowoif":
                return buildNoWindowOpenIf(args);
            default:
                return null;
        }
    }

    @Nullable
    private static String buildSetConstant(@NonNull List<String> args) {
        if (args.isEmpty()) {
            return null;
        }
        String chain = args.get(0).trim();
        if (chain.isEmpty()) {
            return null;
        }
        String value = args.size() > 1 ? scriptletValue(args.get(1)) : "''";
        return "var c=" + quote(chain) + ".split('.');"
                + "if(c.length&&(c[0]==='window'||c[0]==='self')){c.shift();}"
                + "if(!c.length){return;}"
                + "var o=window,i,n;"
                + "for(i=0;i<c.length-1;i++){"
                + "n=c[i];"
                + "if(o[n]===undefined||o[n]===null){"
                + "try{Object.defineProperty(o,n,{value:{},writable:true,configurable:true});}"
                + "catch(e){try{o[n]={};}catch(e2){return;}}"
                + "}"
                + "o=o[n];"
                + "if(o===null||(typeof o!=='object'&&typeof o!=='function')){return;}"
                + "}"
                + "var p=c[c.length-1],v=" + value + ";"
                + "try{Object.defineProperty(o,p,{get:function(){return v;},"
                + "set:function(){},configurable:false});}"
                + "catch(e){try{o[p]=v;}catch(e2){}}";
    }

    @Nullable
    private static String buildRemoveAttr(@NonNull List<String> args) {
        if (args.isEmpty()) {
            return null;
        }
        String selector = args.get(0).trim();
        if (selector.isEmpty()) {
            return null;
        }
        String attr = args.size() > 1 ? args.get(1).trim() : "";
        return "var sel=" + quote(selector) + ";"
                + "var attr=" + (attr.isEmpty() ? "null" : quote(attr)) + ";"
                + "var run=function(){"
                + "var els;try{els=document.querySelectorAll(sel);}catch(e){return;}"
                + "for(var i=0;i<els.length;i++){try{"
                + (attr.isEmpty()
                ? "var p=els[i].parentNode;if(p){p.removeChild(els[i]);}"
                : "els[i].removeAttribute(attr);")
                + "}catch(e){}}};"
                + "run();"
                + "try{var mo=new MutationObserver(run);"
                + "mo.observe(document.documentElement||document,"
                + "{childList:true,subtree:true,attributes:true});}catch(e){}";
    }

    @Nullable
    private static String buildNoWindowOpenIf(@NonNull List<String> args) {
        if (args.isEmpty()) {
            return null;
        }
        String pattern = args.get(0).trim();
        if (pattern.isEmpty()) {
            return null;
        }
        if (pattern.length() > 2 && pattern.startsWith("/") && pattern.endsWith("/")) {
            pattern = pattern.substring(1, pattern.length() - 1);
        }
        return "var re;try{re=new RegExp(" + quote(pattern) + ",'i');}catch(e){return;}"
                + "var wo=typeof window.open==='function'?window.open:null;"
                + "window.open=function(u){try{if(re.test(String(u))){return null;}}catch(e){}"
                + "return wo?wo.apply(window,arguments):null;};";
    }

    /** Converts a scriptlet argument to a JavaScript literal. */
    @NonNull
    private static String scriptletValue(@NonNull String raw) {
        String value = raw.trim();
        if (value.isEmpty()) {
            return "''";
        }
        switch (value.toLowerCase(Locale.ROOT)) {
            case "true":
                return "true";
            case "false":
                return "false";
            case "null":
                return "null";
            case "undefined":
                return "undefined";
            case "noopfunc":
                return "function(){}";
            case "emptyarr":
                return "[]";
            case "emptyobj":
                return "{}";
            default:
                break;
        }
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '\'' || first == '"') && first == last) {
                return quote(unescapeScriptlet(value.substring(1, value.length() - 1)));
            }
        }
        if (value.matches("-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?")) {
            return value;
        }
        return quote(value);
    }

    @NonNull
    private static String unescapeScriptlet(@NonNull String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(++i);
                switch (next) {
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    default:
                        sb.append(next);
                        break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    @NonNull
    private static List<String> splitScriptletArgs(@NonNull String value) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean single = false;
        boolean doubled = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                current.append(c).append(value.charAt(++i));
                continue;
            }
            if (c == '\'' && !doubled) {
                single = !single;
            } else if (c == '"' && !single) {
                doubled = !doubled;
            }
            if (c == ',' && !single && !doubled) {
                result.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        result.add(current.toString().trim());
        return result;
    }

    /** Escapes a Java string as a single-quoted JavaScript string literal. */
    @NonNull
    private static String quote(@NonNull String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\'':
                    sb.append("\\'");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\u2028':
                    sb.append("\\u2028");
                    break;
                case '\u2029':
                    sb.append("\\u2029");
                    break;
                default:
                    sb.append(c);
                    break;
            }
        }
        sb.append('\'');
        return sb.toString();
    }

    /**
     * Builds the document-start script that runs the parsed scriptlets. It is installed for
     * every origin, so each scriptlet checks {@code location.hostname} at runtime.
     */
    @NonNull
    public String buildScriptletJs() {
        if (genericScriptlets.isEmpty() && domainScriptlets.isEmpty()) {
            return "";
        }
        StringBuilder js = new StringBuilder(1024);
        js.append("(function(){try{")
                .append("var H=(location.hostname||'').toLowerCase();")
                .append("var D=function(l){for(var i=0;i<l.length;i++){var d=l[i];")
                .append("if(H===d||H.slice(-d.length-1)==='.'+d){return true;}}return false;};")
                .append("var done={};")
                .append("var R=function(k,f){if(done[k]){return;}done[k]=1;")
                .append("try{f();}catch(e){}};");

        for (Scriptlet scriptlet : genericScriptlets) {
            appendScriptlet(js, scriptlet);
        }
        for (Map.Entry<String, List<Scriptlet>> entry : domainScriptlets.entrySet()) {
            List<Scriptlet> list = entry.getValue();
            if (list.isEmpty()) {
                continue;
            }
            js.append("if(D([").append(quote(entry.getKey())).append("])){");
            for (Scriptlet scriptlet : list) {
                appendScriptlet(js, scriptlet);
            }
            js.append("}");
        }

        js.append("}catch(e){}})();");
        return js.toString();
    }

    private static void appendScriptlet(@NonNull StringBuilder js,
                                        @NonNull Scriptlet scriptlet) {
        js.append("R(").append(quote(scriptlet.key)).append(",function(){")
                .append(scriptlet.code)
                .append("});");
    }

    @Nullable
    private static Rule parseNetwork(@NonNull String line, boolean exception) {
        String pattern;
        String options = "";
        int close = line.startsWith("/") ? findClosingSlash(line) : -1;
        boolean isRegex = close > 0
                && (close == line.length() - 1 || line.charAt(close + 1) == '$');
        if (isRegex) {
            pattern = line.substring(0, close + 1);
            String rest = line.substring(close + 1).trim();
            if (rest.startsWith("$")) {
                options = rest.substring(1);
            }
        } else {
            int dollar = line.lastIndexOf('$');
            if (dollar > 0) {
                pattern = line.substring(0, dollar);
                options = line.substring(dollar + 1);
            } else {
                pattern = line;
            }
        }
        if (pattern.isEmpty()) {
            return null;
        }

        Set<String> includeDomains = new LinkedHashSet<>();
        Set<String> excludeDomains = new LinkedHashSet<>();
        int typeMask = 0;
        int party = 0;
        boolean regexRule = pattern.startsWith("/") && pattern.endsWith("/");

        if (!options.isEmpty() && !regexRule) {
            for (String rawOption : options.split(",")) {
                String option = rawOption.trim().toLowerCase(Locale.ROOT);
                if (option.isEmpty()) {
                    continue;
                }
                if (option.startsWith("domain=")) {
                    parseDomains(option.substring(7), includeDomains, excludeDomains);
                } else if (option.equals("third-party") || option.equals("3p")) {
                    party = 1;
                } else if (option.equals("first-party") || option.equals("1p")) {
                    party = 2;
                } else if (option.equals("badfilter")
                        || option.equals("generichide") || option.equals("elemhide")
                        || option.equals("specifichide") || option.equals("genericblock")) {
                    return null;
                } else {
                    typeMask |= typeForOption(option);
                }
            }
        } else if (!options.isEmpty()) {
            // Regex rule: still honour domain / party modifiers.
            for (String rawOption : options.split(",")) {
                String option = rawOption.trim().toLowerCase(Locale.ROOT);
                if (option.startsWith("domain=")) {
                    parseDomains(option.substring(7), includeDomains, excludeDomains);
                } else if (option.equals("third-party") || option.equals("3p")) {
                    party = 1;
                } else if (option.equals("first-party") || option.equals("1p")) {
                    party = 2;
                } else if (option.equals("badfilter")
                        || option.equals("generichide") || option.equals("elemhide")
                        || option.equals("specifichide") || option.equals("genericblock")) {
                    return null;
                } else {
                    typeMask |= typeForOption(option);
                }
            }
        }

        String lower = pattern.toLowerCase(Locale.ROOT);

        // Regex rule.
        if (regexRule) {
            String body = pattern.substring(1, pattern.length() - 1);
            Pattern regex = Pattern.compile(body, Pattern.CASE_INSENSITIVE);
            return new Rule(exception, null, null, regex, includeDomains, excludeDomains,
                    typeMask, party);
        }

        // ||host^, ||host/path
        if (lower.startsWith("||")) {
            String body = lower.substring(2);
            int slash = body.indexOf('/');
            String hostPart = slash >= 0 ? body.substring(0, slash) : body;
            String pathPart = slash >= 0 ? body.substring(slash) : null;
            hostPart = hostPart.replace("^", "");

            if (hostPart.contains("*")) {
                Pattern regex = Pattern.compile(
                        "^(?:[a-z0-9-]+\\.)*" + wildcardToRegex(hostPart)
                                + (pathPart != null ? wildcardToRegex(pathPart) : ".*"),
                        Pattern.CASE_INSENSITIVE);
                return new Rule(exception, null, null, regex, includeDomains, excludeDomains,
                        typeMask, party);
            }
            if (hostPart.isEmpty()) {
                return null;
            }
            return new Rule(exception, hostPart, pathPart, null, includeDomains, excludeDomains,
                    typeMask, party);
        }

        // Bare host, or host/path (e.g. "example.com", "site.com/ping/").
        if (!lower.startsWith("|")) {
            int slash = lower.indexOf('/');
            String hostPart = slash >= 0 ? lower.substring(0, slash) : lower;
            hostPart = hostPart.replace("^", "");
            if (hostPart.equals("localhost") || hostPart.matches("[a-z0-9_-]+(\\.[a-z0-9_-]+)+")) {
                String pathPart = slash >= 0 ? lower.substring(slash) : null;
                return new Rule(exception, hostPart, pathPart, null, includeDomains, excludeDomains,
                        typeMask, party);
            }
        }

        // Generic pattern (anchors, wildcards, plain substrings).
        Pattern regex = adblockToRegex(lower);
        return new Rule(exception, null, null, regex, includeDomains, excludeDomains,
                typeMask, party);
    }

    private static int typeForOption(@NonNull String option) {
        switch (option) {
            case "script":
                return T_SCRIPT;
            case "image":
            case "imageset":
                return T_IMAGE;
            case "stylesheet":
            case "css":
                return T_STYLESHEET;
            case "media":
                return T_MEDIA;
            case "xmlhttprequest":
            case "xhr":
                return T_XHR;
            case "document":
            case "doc":
            case "popup":
                return T_DOCUMENT;
            case "subdocument":
            case "frame":
                return T_SUBDOCUMENT;
            case "font":
                return T_FONT;
            case "other":
            case "object":
            case "object-subrequest":
            case "websocket":
            case "webrtc":
                return T_OTHER;
            default:
                return 0;
        }
    }

    private static void parseDomains(@NonNull String value,
                                     @NonNull Set<String> include,
                                     @NonNull Set<String> exclude) {
        for (String raw : value.split("\\|")) {
            String domain = raw.trim().toLowerCase(Locale.ROOT);
            if (domain.isEmpty()) {
                continue;
            }
            if (domain.startsWith("~")) {
                exclude.add(domain.substring(1));
            } else {
                include.add(domain);
            }
        }
    }

    private void store(@NonNull Rule rule) {
        Map<String, List<Rule>> hostMap = rule.exception ? hostAllow : hostBlock;
        List<Rule> generic = rule.exception ? genericAllow : genericBlock;
        if (rule.host != null) {
            hostMap.computeIfAbsent(rule.host, k -> new CopyOnWriteArrayList<>()).add(rule);
        } else {
            generic.add(rule);
        }
    }

    private static int findClosingSlash(@NonNull String value) {
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '/') {
                return i;
            }
        }
        return -1;
    }

    private static String wildcardToRegex(@NonNull String value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '*') {
                sb.append(".*");
            } else if (c == '^') {
                sb.append("(?:[^a-z0-9_\\-.%]|$)");
            } else if ("\\.[]{}()+-?$|".indexOf(c) >= 0) {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Pattern adblockToRegex(@NonNull String value) {
        boolean startAnchor = value.startsWith("|");
        boolean endAnchor = value.endsWith("|");
        String body = value;
        if (startAnchor) {
            body = body.substring(1);
        }
        if (endAnchor && body.endsWith("|")) {
            body = body.substring(0, body.length() - 1);
        }
        String regex = wildcardToRegex(body);
        if (!startAnchor) {
            regex = ".*" + regex;
        }
        if (!endAnchor) {
            regex = regex + ".*";
        }
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    // ------------------------------------------------------------------------------------
    // Matching
    // ------------------------------------------------------------------------------------

    /**
     * Compatibility overload that accepts a full page URL. Prefer
     * {@link #isBlockedWithPageHost(String, String, boolean)} on the request hot path.
     */
    public boolean isBlocked(@NonNull String url, @Nullable String pageUrl, boolean mainFrame) {
        String pageHost = null;
        if (pageUrl != null && !pageUrl.isEmpty()) {
            try {
                pageHost = Uri.parse(pageUrl).getHost();
            } catch (Exception ignored) {
                // No page host available.
            }
        }
        return isBlockedWithPageHost(url, pageHost, mainFrame);
    }

    /**
     * Fast path used by {@link AdBlocker}: the caller already knows the page host, so the
     * page URL is never parsed again for every subresource request.
     */
    public boolean isBlockedWithPageHost(@NonNull String url,
                                         @Nullable String pageHost,
                                         boolean mainFrame) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return false;
        }
        Uri uri;
        try {
            uri = Uri.parse(url);
        } catch (Exception e) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        String lowerPageHost = pageHost == null || pageHost.isEmpty()
                ? null : pageHost.toLowerCase(Locale.ROOT);
        int type = typeOf(uri, lowerUrl, mainFrame);

        if (matches(hostAllow, genericAllow, host, lowerUrl, lowerPageHost, type)) {
            return false;
        }
        return matches(hostBlock, genericBlock, host, lowerUrl, lowerPageHost, type);
    }

    private static boolean matches(@NonNull Map<String, List<Rule>> hostMap,
                                   @NonNull List<Rule> generic,
                                   @NonNull String host,
                                   @NonNull String url,
                                   @Nullable String pageHost,
                                   int type) {
        String suffix = host;
        while (true) {
            List<Rule> rules = hostMap.get(suffix);
            if (rules != null) {
                for (Rule rule : rules) {
                    if (ruleMatches(rule, host, url, pageHost, type)) {
                        return true;
                    }
                }
            }
            int dot = suffix.indexOf('.');
            if (dot < 0) {
                break;
            }
            suffix = suffix.substring(dot + 1);
        }
        for (Rule rule : generic) {
            if (ruleMatches(rule, host, url, pageHost, type)) {
                return true;
            }
        }
        return false;
    }

    private static boolean ruleMatches(@NonNull Rule rule,
                                       @NonNull String host,
                                       @NonNull String url,
                                       @Nullable String pageHost,
                                       int type) {
        if (rule.party == 1 && (pageHost == null || sameSite(host, pageHost))) {
            return false;
        }
        if (rule.party == 2 && pageHost != null && !sameSite(host, pageHost)) {
            return false;
        }
        if (!rule.includeDomains.isEmpty()
                && (pageHost == null || !matchesAnyDomain(pageHost, rule.includeDomains))) {
            return false;
        }
        if (!rule.excludeDomains.isEmpty() && pageHost != null
                && matchesAnyDomain(pageHost, rule.excludeDomains)) {
            return false;
        }
        if (rule.typeMask != 0 && type != T_OTHER && (rule.typeMask & type) == 0) {
            return false;
        }
        if (rule.host != null) {
            if (!(host.equals(rule.host) || host.endsWith("." + rule.host))) {
                return false;
            }
            if (rule.path != null) {
                String path = rule.path;
                if (path.endsWith("^")) {
                    path = path.substring(0, path.length() - 1);
                }
                return url.contains(path);
            }
            return true;
        }
        return rule.regex != null && rule.regex.matcher(url).matches();
    }

    private static boolean matchesAnyDomain(@NonNull String host, @NonNull Set<String> domains) {
        for (String domain : domains) {
            if (domain.endsWith(".*")) {
                if (host.startsWith(domain.substring(0, domain.length() - 1))) {
                    return true;
                }
            } else if (host.equals(domain) || host.endsWith("." + domain)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameSite(@NonNull String a, @NonNull String b) {
        return a.equals(b) || a.endsWith("." + b) || b.endsWith("." + a);
    }

    private static int typeOf(@NonNull Uri uri, @NonNull String lowerUrl, boolean mainFrame) {
        if (mainFrame) {
            return T_DOCUMENT;
        }
        String path = uri.getPath();
        if (path == null) {
            path = lowerUrl;
        }
        path = path.toLowerCase(Locale.ROOT);
        if (path.endsWith(".js") || path.endsWith(".mjs")) {
            return T_SCRIPT;
        }
        if (path.endsWith(".css")) {
            return T_STYLESHEET;
        }
        if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg")
                || path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg")
                || path.endsWith(".ico") || path.endsWith(".bmp")) {
            return T_IMAGE;
        }
        if (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".m4v")
                || path.endsWith(".webm") || path.endsWith(".mp3") || path.endsWith(".m4a")
                || path.endsWith(".ogg") || path.endsWith(".wav") || path.endsWith(".ts")
                || path.endsWith(".vtt")) {
            return T_MEDIA;
        }
        if (path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf")
                || path.endsWith(".otf") || path.endsWith(".eot")) {
            return T_FONT;
        }
        if (path.endsWith(".json")) {
            return T_XHR;
        }
        return T_OTHER;
    }

    // ------------------------------------------------------------------------------------
    // Cosmetic
    // ------------------------------------------------------------------------------------

    @NonNull
    public String buildCosmeticCss(@Nullable String pageUrl) {
        if (pageUrl == null || pageUrl.isEmpty()) {
            return "";
        }
        String host;
        try {
            host = Uri.parse(pageUrl.toLowerCase(Locale.ROOT)).getHost();
        } catch (Exception e) {
            return "";
        }
        if (host == null) {
            return "";
        }

        Set<String> selectors = new LinkedHashSet<>(genericCosmetic);
        String suffix = host;
        while (true) {
            List<String> list = domainCosmetic.get(suffix);
            if (list != null) {
                selectors.addAll(list);
            }
            int dot = suffix.indexOf('.');
            if (dot < 0) {
                break;
            }
            suffix = suffix.substring(dot + 1);
        }

        // Cosmetic exceptions (#@#) un-hide selectors on the matching domains.
        selectors.removeAll(genericCosmeticExceptions);
        suffix = host;
        while (true) {
            List<String> list = domainCosmeticExceptions.get(suffix);
            if (list != null) {
                selectors.removeAll(list);
            }
            int dot = suffix.indexOf('.');
            if (dot < 0) {
                break;
            }
            suffix = suffix.substring(dot + 1);
        }

        if (selectors.isEmpty()) {
            return "";
        }
        StringBuilder css = new StringBuilder();
        for (String selector : selectors) {
            css.append(selector).append("{display:none!important}\n");
        }
        return css.toString();
    }

    // ------------------------------------------------------------------------------------
    // Binary cache
    // ------------------------------------------------------------------------------------

    /** Writes the parsed rule set in the compact format read by {@link #readFrom}. */
    public void writeTo(@NonNull DataOutputStream out) throws IOException {
        out.writeInt(SERIAL_VERSION);

        writeRules(out, hostBlock);
        writeRuleList(out, genericBlock);
        writeRules(out, hostAllow);
        writeRuleList(out, genericAllow);

        writeStringSet(out, genericCosmetic);
        writeStringListMap(out, domainCosmetic);
        writeStringSet(out, genericCosmeticExceptions);
        writeStringListMap(out, domainCosmeticExceptions);

        out.writeInt(genericScriptlets.size());
        for (Scriptlet scriptlet : genericScriptlets) {
            writeScriptlet(out, scriptlet);
        }
        out.writeInt(domainScriptlets.size());
        for (Map.Entry<String, List<Scriptlet>> entry : domainScriptlets.entrySet()) {
            writeString(out, entry.getKey());
            List<Scriptlet> list = entry.getValue();
            out.writeInt(list.size());
            for (Scriptlet scriptlet : list) {
                writeScriptlet(out, scriptlet);
            }
        }
    }

    /** Replaces this engine's contents with a previously written binary rule set. */
    public void readFrom(@NonNull DataInputStream in) throws IOException {
        int version = in.readInt();
        if (version != SERIAL_VERSION) {
            throw new IOException("Unsupported filter engine cache version " + version);
        }
        clear();

        readRules(in, hostBlock);
        readRuleList(in, genericBlock);
        readRules(in, hostAllow);
        readRuleList(in, genericAllow);

        readStringSet(in, genericCosmetic);
        readStringListMap(in, domainCosmetic);
        readStringSet(in, genericCosmeticExceptions);
        readStringListMap(in, domainCosmeticExceptions);

        int genericCount = readCount(in);
        for (int i = 0; i < genericCount; i++) {
            genericScriptlets.add(readScriptlet(in));
        }
        int domainCount = readCount(in);
        for (int i = 0; i < domainCount; i++) {
            String domain = readString(in);
            if (domain == null) {
                throw new IOException("Missing scriptlet domain");
            }
            int listSize = readCount(in);
            List<Scriptlet> list = new CopyOnWriteArrayList<>();
            for (int j = 0; j < listSize; j++) {
                list.add(readScriptlet(in));
            }
            domainScriptlets.put(domain, list);
        }
    }

    private void clear() {
        hostBlock.clear();
        genericBlock.clear();
        hostAllow.clear();
        genericAllow.clear();
        genericCosmetic.clear();
        domainCosmetic.clear();
        genericCosmeticExceptions.clear();
        domainCosmeticExceptions.clear();
        genericScriptlets.clear();
        domainScriptlets.clear();
    }

    private static void writeRules(@NonNull DataOutputStream out,
                                   @NonNull Map<String, List<Rule>> map) throws IOException {
        out.writeInt(map.size());
        for (Map.Entry<String, List<Rule>> entry : map.entrySet()) {
            writeString(out, entry.getKey());
            List<Rule> rules = entry.getValue();
            out.writeInt(rules.size());
            for (Rule rule : rules) {
                writeRule(out, rule);
            }
        }
    }

    private static void readRules(@NonNull DataInputStream in,
                                  @NonNull Map<String, List<Rule>> target) throws IOException {
        int mapSize = readCount(in);
        for (int i = 0; i < mapSize; i++) {
            String host = readString(in);
            if (host == null) {
                throw new IOException("Missing rule host");
            }
            int listSize = readCount(in);
            List<Rule> rules = new CopyOnWriteArrayList<>();
            for (int j = 0; j < listSize; j++) {
                rules.add(readRule(in));
            }
            target.put(host, rules);
        }
    }

    private static void writeRuleList(@NonNull DataOutputStream out,
                                      @NonNull List<Rule> rules) throws IOException {
        out.writeInt(rules.size());
        for (Rule rule : rules) {
            writeRule(out, rule);
        }
    }

    private static void readRuleList(@NonNull DataInputStream in,
                                     @NonNull List<Rule> target) throws IOException {
        int listSize = readCount(in);
        for (int i = 0; i < listSize; i++) {
            target.add(readRule(in));
        }
    }

    private static void writeRule(@NonNull DataOutputStream out,
                                  @NonNull Rule rule) throws IOException {
        out.writeBoolean(rule.exception);
        writeString(out, rule.host);
        writeString(out, rule.path);
        writeString(out, rule.regex == null ? null : rule.regex.pattern());
        writeStringSet(out, rule.includeDomains);
        writeStringSet(out, rule.excludeDomains);
        out.writeInt(rule.typeMask);
        out.writeInt(rule.party);
    }

    @NonNull
    private static Rule readRule(@NonNull DataInputStream in) throws IOException {
        boolean exception = in.readBoolean();
        String host = readString(in);
        String path = readString(in);
        String regexText = readString(in);
        Pattern regex = null;
        if (regexText != null) {
            try {
                regex = Pattern.compile(regexText, Pattern.CASE_INSENSITIVE);
            } catch (PatternSyntaxException e) {
                throw new IOException("Invalid cached rule regex", e);
            }
        }
        Set<String> include = new LinkedHashSet<>();
        Set<String> exclude = new LinkedHashSet<>();
        readStringSet(in, include);
        readStringSet(in, exclude);
        int typeMask = in.readInt();
        int party = in.readInt();
        return new Rule(exception, host, path, regex, include, exclude, typeMask, party);
    }

    private static void writeScriptlet(@NonNull DataOutputStream out,
                                       @NonNull Scriptlet scriptlet) throws IOException {
        writeString(out, scriptlet.name);
        out.writeInt(scriptlet.args.size());
        for (String arg : scriptlet.args) {
            writeString(out, arg);
        }
        writeString(out, scriptlet.code);
    }

    @NonNull
    private static Scriptlet readScriptlet(@NonNull DataInputStream in) throws IOException {
        String name = readString(in);
        int argCount = readCount(in);
        List<String> args = new ArrayList<>(argCount);
        for (int i = 0; i < argCount; i++) {
            String arg = readString(in);
            args.add(arg == null ? "" : arg);
        }
        String code = readString(in);
        if (name == null || code == null) {
            throw new IOException("Incomplete cached scriptlet");
        }
        return new Scriptlet(name, args, code);
    }

    private static void writeStringSet(@NonNull DataOutputStream out,
                                       @NonNull Set<String> values) throws IOException {
        out.writeInt(values.size());
        for (String value : values) {
            writeString(out, value);
        }
    }

    private static void readStringSet(@NonNull DataInputStream in,
                                      @NonNull Set<String> target) throws IOException {
        int count = readCount(in);
        for (int i = 0; i < count; i++) {
            String value = readString(in);
            if (value != null) {
                target.add(value);
            }
        }
    }

    private static void writeStringListMap(@NonNull DataOutputStream out,
                                           @NonNull Map<String, List<String>> map)
            throws IOException {
        out.writeInt(map.size());
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            writeString(out, entry.getKey());
            List<String> values = entry.getValue();
            out.writeInt(values.size());
            for (String value : values) {
                writeString(out, value);
            }
        }
    }

    private static void readStringListMap(@NonNull DataInputStream in,
                                          @NonNull Map<String, List<String>> target)
            throws IOException {
        int mapSize = readCount(in);
        for (int i = 0; i < mapSize; i++) {
            String key = readString(in);
            if (key == null) {
                throw new IOException("Missing cosmetic domain");
            }
            int listSize = readCount(in);
            List<String> values = new CopyOnWriteArrayList<>();
            for (int j = 0; j < listSize; j++) {
                String value = readString(in);
                if (value != null) {
                    values.add(value);
                }
            }
            target.put(key, values);
        }
    }

    private static void writeString(@NonNull DataOutputStream out,
                                    @Nullable String value) throws IOException {
        if (value == null) {
            out.writeBoolean(false);
            return;
        }
        out.writeBoolean(true);
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    @Nullable
    private static String readString(@NonNull DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        int length = in.readInt();
        if (length < 0 || length > MAX_SERIAL_STRING) {
            throw new IOException("Invalid cached string length " + length);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static int readCount(@NonNull DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 20_000_000) {
            throw new IOException("Invalid cached item count " + count);
        }
        return count;
    }

    private static final class Scriptlet {
        final String name;
        final List<String> args;
        final String code;
        final String key;

        Scriptlet(@NonNull String name, @NonNull List<String> args, @NonNull String code) {
            this.name = name;
            this.args = args;
            this.code = code;
            StringBuilder sb = new StringBuilder(name);
            for (String arg : args) {
                sb.append('|').append(arg);
            }
            this.key = sb.toString();
        }
    }

    private static final class Rule {
        final boolean exception;
        final String host;
        final String path;
        final Pattern regex;
        final Set<String> includeDomains;
        final Set<String> excludeDomains;
        final int typeMask;
        final int party;

        Rule(boolean exception, @Nullable String host, @Nullable String path,
             @Nullable Pattern regex, @NonNull Set<String> includeDomains,
             @NonNull Set<String> excludeDomains, int typeMask, int party) {
            this.exception = exception;
            this.host = host;
            this.path = path;
            this.regex = regex;
            this.includeDomains = includeDomains;
            this.excludeDomains = excludeDomains;
            this.typeMask = typeMask;
            this.party = party;
        }
    }
}
