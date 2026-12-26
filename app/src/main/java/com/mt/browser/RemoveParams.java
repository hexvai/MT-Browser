package com.mt.browser;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Query-parameter stripping for {@code $removeparam} rules. Pure Java (no Android types)
 * so it is unit-testable on the JVM.
 *
 * <p>A spec is one of: empty (remove every parameter), an exact name ({@code fbclid}),
 * a wildcard name ({@code utm_*}), a regex ({@code /^utm_/}), or {@code name=value}
 * (value may contain {@code *}). Name matching is case-insensitive; percent-encoded
 * names are decoded before matching. Kept parameters keep their original order and
 * encoding, and the fragment is preserved untouched.
 */
public final class RemoveParams {

    private RemoveParams() {
    }

    /**
     * Returns {@code url} with every parameter matched by {@code removeSpecs} removed,
     * unless it is also matched by {@code allowSpecs} (exception rules). Returns the
     * original string unchanged when nothing is removed.
     */
    public static String strip(String url, List<String> removeSpecs, List<String> allowSpecs) {
        if (url == null || removeSpecs == null || removeSpecs.isEmpty()) {
            return url;
        }
        int fragment = url.indexOf('#');
        int query = url.indexOf('?');
        if (query < 0 || (fragment >= 0 && fragment < query)) {
            return url;
        }
        int queryEnd = fragment >= 0 ? fragment : url.length();
        String rawQuery = url.substring(query + 1, queryEnd);
        if (rawQuery.isEmpty()) {
            return url;
        }
        List<Matcher> remove = compile(removeSpecs);
        List<Matcher> allow = compile(allowSpecs);
        if (remove.isEmpty()) {
            return url;
        }

        StringBuilder kept = new StringBuilder(rawQuery.length());
        boolean changed = false;
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = decode(eq >= 0 ? pair.substring(0, eq) : pair);
            String value = eq >= 0 ? decode(pair.substring(eq + 1)) : "";
            if (matchesAny(remove, name, value) && !matchesAny(allow, name, value)) {
                changed = true;
                continue;
            }
            if (kept.length() > 0) {
                kept.append('&');
            }
            kept.append(pair);
        }
        if (!changed) {
            return url;
        }
        StringBuilder result = new StringBuilder(url.length());
        result.append(url, 0, query);
        if (kept.length() > 0) {
            result.append('?').append(kept);
        }
        if (fragment >= 0) {
            result.append(url, fragment, url.length());
        }
        return result.toString();
    }

    private static boolean matchesAny(List<Matcher> matchers, String name, String value) {
        for (Matcher matcher : matchers) {
            if (matcher.matches(name, value)) {
                return true;
            }
        }
        return false;
    }

    private static List<Matcher> compile(List<String> specs) {
        List<Matcher> matchers = new ArrayList<>();
        if (specs == null) {
            return matchers;
        }
        for (String spec : specs) {
            Matcher matcher = Matcher.of(spec);
            if (matcher != null) {
                matchers.add(matcher);
            }
        }
        return matchers;
    }

    /** Percent-decodes a parameter name/value for matching; '+' stays literal. */
    private static String decode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] encoded = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bytes.write(encoded, 0, encoded.length);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class Matcher {
        private final boolean all;
        private final Pattern namePattern;
        private final String valuePattern; // Lower-cased wildcard, or null for any value.

        private Matcher(boolean all, Pattern namePattern, String valuePattern) {
            this.all = all;
            this.namePattern = namePattern;
            this.valuePattern = valuePattern;
        }

        static Matcher of(String rawSpec) {
            if (rawSpec == null) {
                return null;
            }
            String spec = rawSpec.trim();
            if (spec.isEmpty()) {
                return new Matcher(true, null, null);
            }
            // A regex spec may itself contain '=', so it is handled before name=value.
            if (spec.length() > 2 && spec.startsWith("/") && spec.endsWith("/")) {
                try {
                    return new Matcher(false, Pattern.compile(
                            spec.substring(1, spec.length() - 1),
                            Pattern.CASE_INSENSITIVE), null);
                } catch (PatternSyntaxException e) {
                    return null;
                }
            }
            String name = spec;
            String value = null;
            int eq = spec.indexOf('=');
            if (eq > 0) {
                name = spec.substring(0, eq);
                value = spec.substring(eq + 1).toLowerCase(Locale.ROOT);
            }
            return new Matcher(false, wildcard(name), value);
        }

        boolean matches(String name, String value) {
            if (all) {
                return true;
            }
            if (!namePattern.matcher(name).matches()) {
                return false;
            }
            return valuePattern == null
                    || wildcard(valuePattern).matcher(value.toLowerCase(Locale.ROOT)).matches();
        }

        private static Pattern wildcard(String value) {
            StringBuilder regex = new StringBuilder();
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '*') {
                    regex.append(".*");
                } else {
                    if ("\\.[]{}()+-?^$|".indexOf(c) >= 0) {
                        regex.append('\\');
                    }
                    regex.append(c);
                }
            }
            return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE);
        }
    }
}
