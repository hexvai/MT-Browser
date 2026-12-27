package com.mt.browser;

import java.util.Locale;

/** Simple, documented user-script match patterns: host, *.host, or URL contains. */
final class UserScriptRules {
    private UserScriptRules() {}
    static final int MAX_SCRIPT_CHARS = 200_000;

    static boolean matches(String pattern, String url) {
        if (pattern == null || url == null) return false;
        String p = pattern.trim().toLowerCase(Locale.ROOT);
        String u = url.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty() || !(u.startsWith("http://") || u.startsWith("https://"))) return false;
        if (p.startsWith("*.")) {
            String suffix = p.substring(1); // .example.com
            String host = HttpsFirst.hostOf(u);
            return host != null && (host.endsWith(suffix)
                    || host.equals(p.substring(2)));
        }
        if (p.contains("/") || p.contains("://")) {
            return u.contains(p.replace("*", ""));
        }
        String host = HttpsFirst.hostOf(u);
        return host != null && (host.equals(p) || host.endsWith("." + p));
    }
}
