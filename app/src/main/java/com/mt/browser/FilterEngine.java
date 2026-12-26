package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
 * {@code @@} exceptions, {@code $domain=}, third/first-party (Public Suffix List based,
 * see {@link PublicSuffix}), common resource-type modifiers, {@code $important},
 * {@code $badfilter}, {@code $removeparam} for main-frame navigations, cosmetic hiding
 * ({@code ##selector}), {@code :has-text()}, and a subset of scriptlets ({@code ##+js}).
 * Procedural rules ({@code :style}, {@code #?#}, {@code #$#}, {@code #%#}) are ignored.
 * This class has no Android dependencies, so it is unit-testable on the JVM.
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
    private static final int T_ALL = (1 << 9) - 1;

    /** Bump whenever the binary layout or the matching semantics change. */
    private static final int SERIAL_VERSION = 4;
    private static final int MAX_SERIAL_STRING = 8 * 1024 * 1024;

    private final Map<String, List<Rule>> hostBlock = new ConcurrentHashMap<>();
    private final RuleIndex genericBlock = new RuleIndex();
    private final Map<String, List<Rule>> hostAllow = new ConcurrentHashMap<>();
    private final RuleIndex genericAllow = new RuleIndex();

    /** $redirect-rule entries: they pick a stand-in but never block by themselves. */
    private final Map<String, List<Rule>> hostRedirect = new ConcurrentHashMap<>();
    private final RuleIndex genericRedirect = new RuleIndex();

    /** $removeparam entries: they clean navigation URLs but never block by themselves. */
    private final Map<String, List<Rule>> hostRemove = new ConcurrentHashMap<>();
    private final RuleIndex genericRemove = new RuleIndex();
    private final Map<String, List<Rule>> hostRemoveAllow = new ConcurrentHashMap<>();
    private final RuleIndex genericRemoveAllow = new RuleIndex();

    /** Canonical keys of rules disabled by a $badfilter rule, in any list order. */
    private final Set<String> badfilterKeys = ConcurrentHashMap.newKeySet();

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
        int procedural = line.indexOf("#?#");
        if (procedural >= 0) {
            if (line.contains(":has-text(")) {
                parseCosmeticRule(line.substring(0, procedural),
                        line.substring(procedural + 3), false);
            }
            return;
        }
        if (line.contains("#$#") || line.contains("#%#")) {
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
        if (selector.isEmpty() || (!selector.startsWith("+js(") && selector.indexOf('{') >= 0)) {
            return;
        }
        if (selector.startsWith("+js(")) {
            // Scriptlet exceptions are not supported yet; only active rules are stored.
            if (!exception) {
                parseScriptlet(domainPart, selector);
            }
            return;
        }
        int hasText = selector.indexOf(":has-text(");
        if (hasText > 0 && selector.endsWith(")") && !exception) {
            parseHasText(domainPart.trim(), selector.substring(0, hasText),
                    selector.substring(hasText + 10, selector.length() - 1));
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

    /** Site-specific "hide elements containing this text" rules, run as a script. */
    private void parseHasText(@NonNull String domains, @NonNull String css,
                              @NonNull String text) {
        // Generic or chained procedural rules are too costly or unsupported.
        if (domains.isEmpty() || text.isEmpty() || css.contains(":has-text(")
                || css.contains(":upward(") || css.contains(":matches-")
                || css.contains(":xpath(")) {
            return;
        }
        List<String> args = new ArrayList<>();
        args.add(css);
        args.add(text);
        String code = buildGuard(args, HAS_TEXT);
        if (code == null) {
            return;
        }
        Scriptlet scriptlet = new Scriptlet("has-text", args, code);
        for (String raw : domains.split(",")) {
            String domain = raw.trim().toLowerCase(Locale.ROOT);
            if (!domain.isEmpty() && !domain.startsWith("~") && !domain.contains("*")) {
                addScriptlet(domainScriptlets.computeIfAbsent(domain,
                        k -> new CopyOnWriteArrayList<>()), scriptlet);
            }
        }
    }

    private static final String HAS_TEXT =
            "var x=/^\\/(.*)\\/([imu]*)$/.exec(A[1]),re=x&&new RegExp(x[1],x[2]),t=0;"
            + "var hit=function(s){return re?re.test(s):s.indexOf(A[1])>=0;};"
            + "var run=function(){t=0;try{document.querySelectorAll(A[0]).forEach(function(e){"
            + "if(hit(e.textContent)){e.style.setProperty('display','none','important');}});}"
            + "catch(err){}};"
            + "new MutationObserver(function(){if(!t){t=setTimeout(run,300);}})"
            + ".observe(document,{childList:true,subtree:true});run();";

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
            case "aopr":
            case "abort-on-property-read":
                return buildGuard(args, ABORT_READ);
            case "nostif":
            case "no-settimeout-if":
                return buildGuard(args, noTimer("setTimeout"));
            case "nosiif":
            case "no-setinterval-if":
                return buildGuard(args, noTimer("setInterval"));
            case "aeld":
            case "addeventlistener-defuser":
                return buildGuard(args, NO_LISTENER);
            case "json-prune":
                return buildGuard(args, JSON_PRUNE);
            default:
                return null;
        }
    }

    private static final String ABORT_READ =
            "var c=A[0].split('.'),o=window,i;for(i=0;i<c.length-1;i++){o=o[c[i]];if(!o){return;}}"
            + "Object.defineProperty(o,c[i],{get:function(){throw new ReferenceError('mtb');},"
            + "set:function(){}});";

    private static final String NO_LISTENER =
            "var E=window.EventTarget.prototype,f=E.addEventListener,t=M(A[0]),h=M(A[1]);"
            + "E.addEventListener=function(n,l){if(t(String(n))&&h(String(l))){return;}"
            + "return f.apply(this,arguments);};";

    private static final String JSON_PRUNE =
            "if(!A[0]){return;}var P=A[0].split(' '),j=JSON.parse;"
            + "var cut=function(o){P.forEach(function(p){var c=p.split('.'),x=o,i;"
            + "for(i=0;x&&i<c.length-1;i++){x=x[c[i]];}if(x&&typeof x==='object'){delete x[c[i]];}});"
            + "return o;};"
            + "JSON.parse=function(){return cut(j.apply(this,arguments));};"
            + "if(window.Response){var r=Response.prototype.json;Response.prototype.json="
            + "function(){return r.apply(this,arguments).then(cut);};}";

    private static String noTimer(@NonNull String name) {
        return "if(!A[0]){return;}var f=window." + name + ",t=M(A[0]);window." + name
                + "=function(c,d){if(t(String(c))&&(!A[1]||String(d)===A[1])){return 0;}"
                + "return f.apply(window,arguments);};";
    }

    /** Wraps a body with its arguments (A) and a plain-text or /regex/ matcher (M). */
    @Nullable
    private static String buildGuard(@NonNull List<String> args, @NonNull String body) {
        if (args.isEmpty()) {
            return null;
        }
        StringBuilder js = new StringBuilder("var A=[");
        for (String arg : args) {
            String a = arg.trim();
            if (a.length() > 1 && (a.startsWith("'") && a.endsWith("'")
                    || a.startsWith("\"") && a.endsWith("\""))) {
                a = a.substring(1, a.length() - 1);
            }
            js.append(quote(a)).append(',');
        }
        return js.append("];var M=function(p){if(!p){return function(){return true;};}")
                .append("if(p.length>2&&p[0]==='/'&&p.slice(-1)==='/'){var r=new RegExp(p.slice(1,-1));")
                .append("return function(s){return r.test(s);};}")
                .append("return function(s){return s.indexOf(p)>=0;};};")
                .append(body).toString();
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
        } else if (line.startsWith("$")) {
            // A bare options rule, e.g. $removeparam=utm_* or @@$removeparam=fbclid.
            pattern = "*";
            options = line.substring(1);
        } else {
            int dollar = findOptionsStart(line);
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
        int notMask = 0;
        int party = 0;
        boolean important = false;
        String redirect = null;
        boolean redirectOnly = false;
        boolean badfilter = false;
        List<String> removeParams = new ArrayList<>();

        if (!options.isEmpty()) {
            for (String rawOption : splitOptions(options)) {
                String trimmed = rawOption.trim();
                String option = trimmed.toLowerCase(Locale.ROOT);
                if (option.isEmpty() || option.equals("match-case")) {
                    continue;
                }
                if (option.startsWith("domain=") || option.startsWith("from=")) {
                    parseDomains(option.substring(option.indexOf('=') + 1),
                            includeDomains, excludeDomains);
                } else if (option.equals("third-party") || option.equals("3p")
                        || option.equals("~first-party") || option.equals("~1p")) {
                    party = 1;
                } else if (option.equals("first-party") || option.equals("1p")
                        || option.equals("~third-party") || option.equals("~3p")) {
                    party = 2;
                } else if (option.equals("important")) {
                    important = true;
                } else if (option.equals("badfilter")) {
                    badfilter = true;
                } else if (option.equals("removeparam")
                        || option.startsWith("removeparam=")) {
                    // Value keeps its original case (regexes, parameter names). A bare
                    // $removeparam removes every parameter; '|' separates several specs
                    // and a '~' spec whitelists that parameter instead.
                    String value = option.equals("removeparam")
                            ? "" : trimmed.substring(trimmed.indexOf('=') + 1).trim();
                    if (value.isEmpty() || value.startsWith("/")) {
                        removeParams.add(value);
                    } else {
                        for (String spec : value.split("\\|")) {
                            removeParams.add(spec.trim());
                        }
                    }
                } else if (option.equals("all")) {
                    typeMask |= T_ALL;
                } else if (option.startsWith("redirect=")
                        || option.startsWith("redirect-rule=")) {
                    redirectOnly = option.startsWith("redirect-rule=");
                    redirect = option.substring(option.indexOf('=') + 1).split(":")[0];
                } else {
                    boolean negated = option.startsWith("~");
                    int type = typeForOption(negated ? option.substring(1) : option);
                    // Unsupported modifiers (csp, header, cookie, ...) change what a
                    // rule means. Dropping them would block far too much, so skip the rule.
                    if (type == 0) {
                        return null;
                    }
                    if (negated) {
                        notMask |= type;
                    } else {
                        typeMask |= type;
                    }
                }
            }
        }
        if (notMask != 0) {
            typeMask = (typeMask == 0 ? T_ALL & ~T_DOCUMENT : typeMask) & ~notMask;
        }

        String lower = pattern.toLowerCase(Locale.ROOT);
        boolean regexRule = isRegex;
        String host = null;
        String path = null;
        String regex = null;

        if (regexRule) {
            regex = pattern.substring(1, pattern.length() - 1);
        } else if (lower.startsWith("||")) {
            String body = lower.substring(2);
            int end = 0;
            while (end < body.length() && "/^*|?".indexOf(body.charAt(end)) < 0) {
                end++;
            }
            String hostPart = body.substring(0, end);
            String rest = body.substring(end);
            if (rest.equals("^") || rest.equals("^|")) {
                rest = "";
            }
            boolean simplePath = rest.startsWith("/") && rest.indexOf('*') < 0
                    && rest.indexOf('^') < 0 && rest.indexOf('|') < 0;
            if (hostPart.indexOf('.') > 0 && (rest.isEmpty() || simplePath)) {
                host = hostPart;
                path = rest.isEmpty() ? null : rest;
            } else {
                boolean endAnchor = body.endsWith("|");
                if (endAnchor) {
                    body = body.substring(0, body.length() - 1);
                }
                regex = "^[a-z]+://(?:[^/?#]*\\.)?" + wildcardToRegex(body)
                        + (endAnchor ? "$" : "");
            }
        } else {
            int slash = lower.indexOf('/');
            String hostPart = (slash >= 0 ? lower.substring(0, slash) : lower).replace("^", "");
            if (!lower.startsWith("|")
                    && hostPart.matches("[a-z0-9_-]+(\\.[a-z0-9_-]+)+")
                    && lower.indexOf('*') < 0
                    && !hostPart.matches(".*\\.(js|php|gif|png|jpg|css|html?|swf)")) {
                host = hostPart;
                path = slash >= 0 ? lower.substring(slash) : null;
            } else {
                regex = adblockToRegex(lower);
            }
        }

        Rule rule = new Rule(exception, host, path, regex, includeDomains, excludeDomains,
                typeMask, party, important);
        rule.redirect = redirect;
        rule.redirectOnly = redirectOnly && !exception;
        rule.badfilter = badfilter;
        rule.removeParams = removeParams;
        if (redirectOnly && exception) {
            return null;
        }
        if (regex != null) {
            rule.token = regexRule ? null : tokenOf(lower);
            if (regexRule) {
                rule.compiled(); // Reject invalid user regexes now.
            }
        }
        return rule;
    }

    /** Option names this engine recognises; used to find where the options start. */
    private static final Set<String> OPTION_NAMES = new java.util.HashSet<>(
            java.util.Arrays.asList("domain", "from", "third-party", "first-party",
                    "3p", "1p", "important", "all", "redirect", "redirect-rule",
                    "badfilter", "removeparam", "match-case", "script", "image",
                    "imageset", "stylesheet", "css", "media", "xmlhttprequest", "xhr",
                    "fetch", "document", "doc", "popup", "subdocument", "frame", "font",
                    "other", "object", "object-subrequest", "websocket", "webrtc",
                    "generichide", "elemhide", "specifichide", "genericblock", "csp",
                    "header", "cookie", "denyallow", "ipaddress", "permissions",
                    "replace", "urlskip", "queryprune", "inline-script", "inline-font",
                    "ping", "mp4", "empty", "extension", "method", "to", "app"));

    /**
     * Finds the '$' that starts the options. A pattern or a $removeparam regex may
     * itself contain '$' (e.g. $removeparam=/^utm_.*$/), so the first '$' followed by
     * a known option name wins; otherwise the last '$' keeps the old behaviour.
     */
    private static int findOptionsStart(@NonNull String line) {
        for (int i = 1; i < line.length(); i++) {
            if (line.charAt(i) != '$') {
                continue;
            }
            String rest = line.substring(i + 1).toLowerCase(Locale.ROOT);
            int end = 0;
            while (end < rest.length() && (rest.charAt(end) == '~'
                    || rest.charAt(end) == '-' || Character.isLetterOrDigit(rest.charAt(end)))) {
                end++;
            }
            String name = rest.substring(0, end);
            if (name.startsWith("~")) {
                name = name.substring(1);
            }
            if (OPTION_NAMES.contains(name)
                    && (end == rest.length() || rest.charAt(end) == ','
                    || rest.charAt(end) == '=')) {
                return i;
            }
        }
        return line.lastIndexOf('$');
    }

    /**
     * Splits options on commas, except commas inside a $removeparam=/regex/ value.
     */
    @NonNull
    private static List<String> splitOptions(@NonNull String options) {
        List<String> result = new ArrayList<>();
        int start = 0;
        boolean inRegex = false;
        for (int i = 0; i < options.length(); i++) {
            char c = options.charAt(i);
            if (!inRegex && c == ',') {
                result.add(options.substring(start, i));
                start = i + 1;
            } else if (c == '/' && i > start
                    && options.substring(start, i).trim().toLowerCase(Locale.ROOT)
                    .endsWith("removeparam=")) {
                inRegex = true;
            } else if (inRegex && c == '/' && options.charAt(i - 1) != '\\') {
                inRegex = false;
            }
        }
        result.add(options.substring(start));
        return result;
    }

    /**
     * Picks a literal word every matching URL must contain as a whole token, so a request
     * only tests the few rules that share one of its words.
     */
    @Nullable
    private static String tokenOf(@NonNull String pattern) {
        String best = null;
        int i = 0;
        int n = pattern.length();
        while (i < n) {
            if (!isTokenChar(pattern.charAt(i))) {
                i++;
                continue;
            }
            int start = i;
            while (i < n && isTokenChar(pattern.charAt(i))) {
                i++;
            }
            // Both sides must be real boundaries: not a wildcard or an open pattern end.
            if (start == 0 || i == n || pattern.charAt(start - 1) == '*'
                    || pattern.charAt(i) == '*') {
                continue;
            }
            String word = pattern.substring(start, i);
            if (word.length() >= 3 && !word.equals("http") && !word.equals("https")
                    && !word.equals("www") && !word.equals("com")
                    && (best == null || word.length() > best.length())) {
                best = word;
            }
        }
        return best;
    }

    private static boolean isTokenChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '%';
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
            case "fetch":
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
        if (rule.badfilter) {
            // $badfilter disables the identical filter (same pattern and options,
            // minus badfilter itself), whether it was already stored from an earlier
            // list or arrives in a later one. Network rules only; cosmetic and
            // scriptlet badfilter rules are not handled.
            badfilterKeys.add(rule.key());
            removeMatching(rule);
            return;
        }
        if (!badfilterKeys.isEmpty() && badfilterKeys.contains(rule.key())) {
            return;
        }
        if (!rule.removeParams.isEmpty()) {
            Map<String, List<Rule>> hostMap = rule.exception ? hostRemoveAllow : hostRemove;
            RuleIndex generic = rule.exception ? genericRemoveAllow : genericRemove;
            if (rule.host != null) {
                hostMap.computeIfAbsent(rule.host, k -> new CopyOnWriteArrayList<>()).add(rule);
            } else {
                generic.add(rule);
            }
            return;
        }
        if (rule.redirectOnly) {
            if (rule.host != null) {
                hostRedirect.computeIfAbsent(rule.host, k -> new CopyOnWriteArrayList<>()).add(rule);
            } else {
                genericRedirect.add(rule);
            }
            return;
        }
        Map<String, List<Rule>> hostMap = rule.exception ? hostAllow : hostBlock;
        RuleIndex generic = rule.exception ? genericAllow : genericBlock;
        if (rule.host != null) {
            hostMap.computeIfAbsent(rule.host, k -> new CopyOnWriteArrayList<>()).add(rule);
        } else {
            generic.add(rule);
        }
    }

    /**
     * Removes stored rules identical to this $badfilter rule. An identical rule has
     * the same host, so only that host bucket (or the generic indexes) is scanned;
     * keys are computed on the fly and never retained per rule.
     */
    private void removeMatching(@NonNull Rule badfilter) {
        String key = badfilter.key();
        if (badfilter.host != null) {
            removeByKey(hostBlock, badfilter.host, key);
            removeByKey(hostAllow, badfilter.host, key);
            removeByKey(hostRedirect, badfilter.host, key);
            removeByKey(hostRemove, badfilter.host, key);
            removeByKey(hostRemoveAllow, badfilter.host, key);
        } else {
            genericBlock.removeByKey(key);
            genericAllow.removeByKey(key);
            genericRedirect.removeByKey(key);
            genericRemove.removeByKey(key);
            genericRemoveAllow.removeByKey(key);
        }
    }

    private static void removeByKey(@NonNull Map<String, List<Rule>> map,
                                    @NonNull String host, @NonNull String key) {
        List<Rule> rules = map.get(host);
        if (rules != null) {
            rules.removeIf(rule -> key.equals(rule.key()));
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

    @NonNull
    private static String adblockToRegex(@NonNull String value) {
        boolean startAnchor = value.startsWith("|");
        String body = startAnchor ? value.substring(1) : value;
        boolean endAnchor = body.endsWith("|");
        if (endAnchor) {
            body = body.substring(0, body.length() - 1);
        }
        return (startAnchor ? "^" : "") + wildcardToRegex(body) + (endAnchor ? "$" : "");
    }

    // ------------------------------------------------------------------------------------
    // Matching
    // ------------------------------------------------------------------------------------

    /**
     * Compatibility overload that accepts a full page URL. Prefer
     * {@link #isBlockedWithPageHost(String, String, boolean)} on the request hot path.
     */
    public boolean isBlocked(@NonNull String url, @Nullable String pageUrl, boolean mainFrame) {
        String pageHost = pageUrl == null || pageUrl.isEmpty() ? null : hostOf(pageUrl);
        return isBlockedWithPageHost(url, pageHost, mainFrame);
    }

    /**
     * Fast path used by {@link AdBlocker}: the caller already knows the page host, so the
     * page URL is never parsed again for every subresource request.
     */
    public boolean isBlockedWithPageHost(@NonNull String url,
                                         @Nullable String pageHost,
                                         boolean mainFrame) {
        return match(url, pageHost, mainFrame) != null;
    }

    /** Null when allowed; otherwise the stand-in resource name, or "" for none. */
    @Nullable
    public String match(@NonNull String url, @Nullable String pageHost, boolean mainFrame) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null;
        }
        String host = hostOf(url);
        if (host == null || host.isEmpty()) {
            return null;
        }
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        String lowerPageHost = pageHost == null || pageHost.isEmpty()
                ? null : pageHost.toLowerCase(Locale.ROOT);
        int type = typeOf(lowerUrl, mainFrame);
        Set<String> tokens = tokensOf(lowerUrl);

        Rule block = find(hostBlock, genericBlock, host, lowerUrl, lowerPageHost, type, tokens);
        if (block == null) {
            return null;
        }
        if (!block.important
                && find(hostAllow, genericAllow, host, lowerUrl, lowerPageHost, type, tokens) != null) {
            return null;
        }
        if (block.redirect != null) {
            return block.redirect;
        }
        Rule stand = find(hostRedirect, genericRedirect, host, lowerUrl, lowerPageHost, type, tokens);
        return stand == null ? "" : stand.redirect;
    }

    /**
     * Applies $removeparam rules to a main-frame navigation URL. Exception
     * (@@...$removeparam=...) rules and '~' specs whitelist parameters. Returns the
     * original URL when no rule removes anything. Subresource requests are not
     * rewritten: WebView cannot redirect them without breaking the request, so
     * $removeparam rules typed for subresources (e.g. $xhr) do not apply here.
     */
    @NonNull
    public String cleanUrl(@NonNull String url, @Nullable String pageHost) {
        if ((!url.startsWith("http://") && !url.startsWith("https://"))
                || url.indexOf('?') < 0
                || (hostRemove.isEmpty() && genericRemove.isEmpty())) {
            return url;
        }
        String host = hostOf(url);
        if (host == null || host.isEmpty()) {
            return url;
        }
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        String lowerPageHost = pageHost == null || pageHost.isEmpty()
                ? null : pageHost.toLowerCase(Locale.ROOT);
        Set<String> tokens = tokensOf(lowerUrl);
        List<String> remove = new ArrayList<>();
        List<String> allow = new ArrayList<>();
        collectRemoveSpecs(hostRemove, genericRemove, host, lowerUrl, lowerPageHost,
                tokens, remove, allow);
        if (remove.isEmpty()) {
            return url;
        }
        List<String> ignored = new ArrayList<>();
        collectRemoveSpecs(hostRemoveAllow, genericRemoveAllow, host, lowerUrl,
                lowerPageHost, tokens, allow, ignored);
        return RemoveParams.strip(url, remove, allow);
    }

    private static void collectRemoveSpecs(@NonNull Map<String, List<Rule>> hostMap,
                                           @NonNull RuleIndex generic,
                                           @NonNull String host, @NonNull String url,
                                           @Nullable String pageHost,
                                           @NonNull Set<String> tokens,
                                           @NonNull List<String> specs,
                                           @NonNull List<String> allowSpecs) {
        String suffix = host;
        while (true) {
            List<Rule> rules = hostMap.get(suffix);
            if (rules != null) {
                for (Rule rule : rules) {
                    addRemoveSpecs(rule, host, url, pageHost, specs, allowSpecs);
                }
            }
            int dot = suffix.indexOf('.');
            if (dot < 0) {
                break;
            }
            suffix = suffix.substring(dot + 1);
        }
        for (String token : tokens) {
            List<Rule> rules = generic.byToken.get(token);
            if (rules != null) {
                for (Rule rule : rules) {
                    addRemoveSpecs(rule, host, url, pageHost, specs, allowSpecs);
                }
            }
        }
        for (Rule rule : generic.rest) {
            addRemoveSpecs(rule, host, url, pageHost, specs, allowSpecs);
        }
    }

    private static void addRemoveSpecs(@NonNull Rule rule, @NonNull String host,
                                       @NonNull String url, @Nullable String pageHost,
                                       @NonNull List<String> specs,
                                       @NonNull List<String> allowSpecs) {
        // Only document/untyped rules clean a navigation; $xhr and friends target
        // subresources, which are not rewritten (see cleanUrl).
        if (rule.typeMask != 0 && (rule.typeMask & T_DOCUMENT) == 0) {
            return;
        }
        if (!contextMatches(rule, host, pageHost) || !patternMatches(rule, host, url)) {
            return;
        }
        for (String spec : rule.removeParams) {
            if (spec.startsWith("~") && spec.length() > 1) {
                allowSpecs.add(spec.substring(1));
            } else {
                specs.add(spec);
            }
        }
    }

    /** Lower-cased host of an http(s) URL, or null. Pure Java; no android.net.Uri. */
    @Nullable
    static String hostOf(@NonNull String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return null;
        }
        int start = scheme + 3;
        int end = url.length();
        for (int i = start; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = url.substring(start, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        String host;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            host = close > 0 ? authority.substring(1, close) : authority;
        } else {
            int colon = authority.indexOf(':');
            host = colon >= 0 ? authority.substring(0, colon) : authority;
        }
        host = host.trim().toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host.isEmpty() ? null : host;
    }

    @NonNull
    private static Set<String> tokensOf(@NonNull String url) {
        Set<String> tokens = new LinkedHashSet<>();
        int i = 0;
        int n = Math.min(url.length(), 2048);
        while (i < n) {
            int start = i;
            while (i < n && isTokenChar(url.charAt(i))) {
                i++;
            }
            if (i - start >= 3) {
                tokens.add(url.substring(start, i));
            }
            i++;
        }
        return tokens;
    }

    @Nullable
    private static Rule find(@NonNull Map<String, List<Rule>> hostMap, @NonNull RuleIndex generic,
                             @NonNull String host, @NonNull String url,
                             @Nullable String pageHost, int type, @NonNull Set<String> tokens) {
        Rule found = null;
        String suffix = host;
        while (true) {
            List<Rule> rules = hostMap.get(suffix);
            if (rules != null) {
                for (Rule rule : rules) {
                    if (ruleMatches(rule, host, url, pageHost, type)) {
                        if (rule.important) {
                            return rule;
                        }
                        found = rule;
                    }
                }
            }
            int dot = suffix.indexOf('.');
            if (dot < 0) {
                break;
            }
            suffix = suffix.substring(dot + 1);
        }
        if (found != null) {
            return found;
        }
        for (String token : tokens) {
            List<Rule> rules = generic.byToken.get(token);
            if (rules != null) {
                for (Rule rule : rules) {
                    if (ruleMatches(rule, host, url, pageHost, type)) {
                        return rule;
                    }
                }
            }
        }
        for (Rule rule : generic.rest) {
            if (ruleMatches(rule, host, url, pageHost, type)) {
                return rule;
            }
        }
        return null;
    }

    /** Party and $domain= checks shared by blocking and $removeparam rules. */
    private static boolean contextMatches(@NonNull Rule rule, @NonNull String host,
                                          @Nullable String pageHost) {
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
        return rule.excludeDomains.isEmpty() || pageHost == null
                || !matchesAnyDomain(pageHost, rule.excludeDomains);
    }

    private static boolean patternMatches(@NonNull Rule rule, @NonNull String host,
                                          @NonNull String url) {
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
        Pattern regex = rule.compiled();
        return regex != null && regex.matcher(url).find();
    }

    private static boolean ruleMatches(@NonNull Rule rule,
                                       @NonNull String host,
                                       @NonNull String url,
                                       @Nullable String pageHost,
                                       int type) {
        if (!contextMatches(rule, host, pageHost)) {
            return false;
        }
        // A page itself is only blocked by whole-host or explicit document/popup rules.
        if (type == T_DOCUMENT && (rule.typeMask & T_DOCUMENT) == 0
                && (rule.typeMask != 0 || rule.host == null || rule.path != null)) {
            return false;
        }
        // T_OTHER means "unknown" (extensionless URL), so typed rules may still apply.
        if (rule.typeMask != 0 && type != T_OTHER && (rule.typeMask & type) == 0) {
            return false;
        }
        return patternMatches(rule, host, url);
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
        return PublicSuffix.sameSite(a, b);
    }

    private static int typeOf(@NonNull String lowerUrl, boolean mainFrame) {
        if (mainFrame) {
            return T_DOCUMENT;
        }
        String path = lowerUrl;
        int scheme = path.indexOf("://");
        if (scheme >= 0) {
            int slash = path.indexOf('/', scheme + 3);
            path = slash >= 0 ? path.substring(slash) : "/";
        }
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int fragment = path.indexOf('#');
        if (fragment >= 0) {
            path = path.substring(0, fragment);
        }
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
        String host = hostOf(pageUrl);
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
        writeRules(out, hostRedirect);
        writeRuleList(out, genericRedirect);
        writeRules(out, hostRemove);
        writeRuleList(out, genericRemove);
        writeRules(out, hostRemoveAllow);
        writeRuleList(out, genericRemoveAllow);
        writeStringSet(out, badfilterKeys);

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
        readRules(in, hostRedirect);
        readRuleList(in, genericRedirect);
        readRules(in, hostRemove);
        readRuleList(in, genericRemove);
        readRules(in, hostRemoveAllow);
        readRuleList(in, genericRemoveAllow);
        readStringSet(in, badfilterKeys);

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
        hostRedirect.clear();
        genericRedirect.clear();
        hostRemove.clear();
        genericRemove.clear();
        hostRemoveAllow.clear();
        genericRemoveAllow.clear();
        badfilterKeys.clear();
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
                                      @NonNull RuleIndex index) throws IOException {
        List<Rule> rules = index.all();
        out.writeInt(rules.size());
        for (Rule rule : rules) {
            writeRule(out, rule);
        }
    }

    private static void readRuleList(@NonNull DataInputStream in,
                                     @NonNull RuleIndex target) throws IOException {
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
        writeString(out, rule.regex);
        writeString(out, rule.token);
        out.writeBoolean(rule.important);
        writeString(out, rule.redirect);
        out.writeBoolean(rule.redirectOnly);
        writeStringSet(out, rule.includeDomains);
        writeStringSet(out, rule.excludeDomains);
        out.writeInt(rule.typeMask);
        out.writeInt(rule.party);
        out.writeInt(rule.removeParams.size());
        for (String spec : rule.removeParams) {
            writeString(out, spec);
        }
    }

    @NonNull
    private static Rule readRule(@NonNull DataInputStream in) throws IOException {
        boolean exception = in.readBoolean();
        String host = readString(in);
        String path = readString(in);
        String regex = readString(in);
        String token = readString(in);
        boolean important = in.readBoolean();
        String redirect = readString(in);
        boolean redirectOnly = in.readBoolean();
        Set<String> include = new LinkedHashSet<>();
        Set<String> exclude = new LinkedHashSet<>();
        readStringSet(in, include);
        readStringSet(in, exclude);
        int typeMask = in.readInt();
        int party = in.readInt();
        int removeCount = readCount(in);
        List<String> removeParams = new ArrayList<>(removeCount);
        for (int i = 0; i < removeCount; i++) {
            String spec = readString(in);
            removeParams.add(spec == null ? "" : spec);
        }
        Rule rule = new Rule(exception, host, path, regex, include, exclude, typeMask, party,
                important);
        rule.token = token;
        rule.redirect = redirect;
        rule.redirectOnly = redirectOnly;
        rule.removeParams = removeParams;
        return rule;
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

    private static final class RuleIndex {
        final Map<String, List<Rule>> byToken = new ConcurrentHashMap<>();
        final List<Rule> rest = new ArrayList<>();

        void add(@NonNull Rule rule) {
            if (rule.token == null) {
                rest.add(rule);
            } else {
                byToken.computeIfAbsent(rule.token, k -> new ArrayList<>(1)).add(rule);
            }
        }

        @NonNull
        List<Rule> all() {
            List<Rule> all = new ArrayList<>(rest);
            for (List<Rule> rules : byToken.values()) {
                all.addAll(rules);
            }
            return all;
        }

        boolean isEmpty() {
            return rest.isEmpty() && byToken.isEmpty();
        }

        void removeByKey(@NonNull String key) {
            rest.removeIf(rule -> key.equals(rule.key()));
            for (List<Rule> rules : byToken.values()) {
                rules.removeIf(rule -> key.equals(rule.key()));
            }
        }

        void clear() {
            byToken.clear();
            rest.clear();
        }
    }

    private static final class Rule {
        final boolean exception;
        final String host;
        final String path;
        final String regex;
        final Set<String> includeDomains;
        final Set<String> excludeDomains;
        final int typeMask;
        final int party;
        final boolean important;
        String token;
        String redirect;
        boolean redirectOnly;
        boolean badfilter;
        List<String> removeParams = Collections.emptyList();
        private volatile Pattern pattern;
        private volatile boolean broken;

        Rule(boolean exception, @Nullable String host, @Nullable String path,
             @Nullable String regex, @NonNull Set<String> includeDomains,
             @NonNull Set<String> excludeDomains, int typeMask, int party, boolean important) {
            this.exception = exception;
            this.host = host;
            this.path = path;
            this.regex = regex;
            this.includeDomains = includeDomains;
            this.excludeDomains = excludeDomains;
            this.typeMask = typeMask;
            this.party = party;
            this.important = important;
        }

        /**
         * Canonical identity for $badfilter matching: pattern, exception flag, and
         * every option except badfilter itself. Option order and $domain= order do
         * not matter; aliases that parse to the same fields (e.g. ~3p / first-party)
         * share a key.
         */
        @NonNull
        String key() {
            StringBuilder sb = new StringBuilder();
            sb.append(exception ? "@@" : "").append('|')
                    .append(host == null ? "" : host).append('|')
                    .append(path == null ? "" : path).append('|')
                    .append(regex == null ? "" : regex).append('|')
                    .append(typeMask).append('|').append(party).append('|')
                    .append(important).append('|')
                    .append(redirect == null ? "" : redirect).append('|')
                    .append(redirectOnly).append('|');
            appendSorted(sb, includeDomains);
            sb.append('|');
            appendSorted(sb, excludeDomains);
            sb.append('|');
            List<String> specs = new ArrayList<>(removeParams);
            Collections.sort(specs);
            for (String spec : specs) {
                sb.append(spec).append('\u0001');
            }
            return sb.toString();
        }

        private static void appendSorted(@NonNull StringBuilder sb,
                                         @NonNull Set<String> values) {
            List<String> sorted = new ArrayList<>(values);
            Collections.sort(sorted);
            for (String value : sorted) {
                sb.append(value).append('\u0001');
            }
        }

        /** Compiled on first use, which keeps engine loading fast. */
        @Nullable
        Pattern compiled() {
            Pattern value = pattern;
            if (value == null && !broken && regex != null) {
                try {
                    value = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
                    pattern = value;
                } catch (PatternSyntaxException e) {
                    broken = true;
                }
            }
            return value;
        }
    }
}
