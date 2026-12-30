package com.mt.browser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure helpers for the Website Data inspector: cookie parsing, deletion
 * cookie strings, sensitive-value masking, domain derivation and size
 * formatting. No Android types, unit-testable on the JVM.
 *
 * Honest WebView limit: CookieManager.getCookie(url) returns only the
 * name=value pairs visible to that URL. Cookie attributes (domain, path,
 * expiry, Secure, HttpOnly, SameSite) are NOT exposed by the API, and
 * there is no global cookie enumeration — domains can only be queried
 * one by one. Values handled here must never be logged.
 */
final class SiteDataLogic {

    private SiteDataLogic() {
    }

    static final class CookieEntry {
        final String name;
        final String value;

        CookieEntry(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }

    /** Parses a CookieManager "a=1; b=2" header into entries, order kept. */
    static List<CookieEntry> parseCookies(String header) {
        List<CookieEntry> out = new ArrayList<>();
        if (header == null || header.trim().isEmpty()) {
            return out;
        }
        for (String part : header.split(";")) {
            String piece = part.trim();
            if (piece.isEmpty()) {
                continue;
            }
            int eq = piece.indexOf('=');
            String name = (eq < 0 ? piece : piece.substring(0, eq)).trim();
            String value = eq < 0 ? "" : piece.substring(eq + 1).trim();
            if (!name.isEmpty()) {
                out.add(new CookieEntry(name, value));
            }
        }
        return out;
    }

    /** Merges cookie lists from several queried URLs, first value per name wins. */
    static List<CookieEntry> mergeCookies(List<List<CookieEntry>> lists) {
        Map<String, CookieEntry> byName = new LinkedHashMap<>();
        for (List<CookieEntry> list : lists) {
            if (list == null) continue;
            for (CookieEntry entry : list) {
                if (!byName.containsKey(entry.name)) {
                    byName.put(entry.name, entry);
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    /**
     * Expired-cookie strings that best-effort delete {@code name} for a host:
     * host-only and domain variants (host, registrable domain, dotted forms)
     * across path variants ("/" and the current path). The real domain/path
     * attributes are not exposed, so every plausible variant is expired and
     * the caller verifies by re-reading.
     */
    static List<String> deletionCookieStrings(String name, String host,
                                              String registrable, String currentPath) {
        List<String> out = new ArrayList<>();
        if (name == null || name.isEmpty()) {
            return out;
        }
        Set<String> paths = new LinkedHashSet<>();
        paths.add("/");
        if (currentPath != null && !currentPath.isEmpty() && currentPath.startsWith("/")) {
            paths.add(currentPath);
            int slash = currentPath.lastIndexOf('/');
            if (slash > 0) {
                paths.add(currentPath.substring(0, slash + 1));
            }
        }
        Set<String> domains = new LinkedHashSet<>();
        if (host != null && !host.isEmpty()) {
            domains.add(host);
            domains.add("." + host);
        }
        if (registrable != null && !registrable.isEmpty()
                && !registrable.equals(host)) {
            domains.add(registrable);
            domains.add("." + registrable);
        }
        for (String path : paths) {
            out.add(name + "=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; path=" + path);
            for (String domain : domains) {
                out.add(name + "=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; path="
                        + path + "; domain=" + domain);
            }
        }
        return out;
    }

    /** Host part of a URL, lower-cased, or "" when there is none. Pure. */
    static String hostOf(String url) {
        if (url == null) {
            return "";
        }
        String s = url.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int cut = s.length();
        for (char c : new char[]{'/', '?', '#'}) {
            int i = s.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        s = s.substring(0, cut);
        int at = s.lastIndexOf('@');
        if (at >= 0) s = s.substring(at + 1);
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        return s.toLowerCase(Locale.US);
    }

    /** Normalizes user-entered domain text ("https://www.Example.com/x" -> host). */
    static String normalizeDomain(String input) {
        if (input == null) {
            return "";
        }
        String host = hostOf(input.trim());
        if (host.startsWith(".")) {
            host = host.substring(1);
        }
        if (!host.contains(".") && !"localhost".equals(host)) {
            return "";
        }
        if (host.contains(" ") || host.contains("..")) {
            return "";
        }
        return host;
    }

    /** URLs queried for a domain's cookies (apex + www, https). */
    static List<String> cookieQueryUrls(String domain) {
        List<String> urls = new ArrayList<>();
        if (domain == null || domain.isEmpty()) {
            return urls;
        }
        urls.add("https://" + domain + "/");
        if (!domain.startsWith("www.")) {
            urls.add("https://www." + domain + "/");
        }
        return urls;
    }

    /** Distinct hosts from URLs, first-seen order, capped. */
    static List<String> domainsFromUrls(List<String> urls, int cap) {
        Set<String> seen = new LinkedHashSet<>();
        if (urls != null) {
            for (String url : urls) {
                String host = hostOf(url);
                if (!host.isEmpty()) {
                    seen.add(host);
                    if (seen.size() >= cap) break;
                }
            }
        }
        return new ArrayList<>(seen);
    }

    private static final String[] SENSITIVE_HINTS = {
            "token", "auth", "session", "secret", "password", "passwd", "jwt",
            "api_key", "apikey", "access", "refresh", "credential", "sid",
            "csrf", "private", "bearer"
    };

    /** True when a key/value looks like a credential and should be masked. */
    static boolean looksSensitive(String key, String value) {
        String k = key == null ? "" : key.toLowerCase(Locale.US);
        for (String hint : SENSITIVE_HINTS) {
            if (k.contains(hint)) {
                return true;
            }
        }
        if (value == null) {
            return false;
        }
        String v = value.trim();
        // JWT shape: three base64url segments.
        if (v.matches("[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}")) {
            return true;
        }
        // Long opaque blob with no spaces.
        return v.length() >= 40 && !v.contains(" ")
                && v.matches("[A-Za-z0-9+/=_\\-.]+");
    }

    /** Display form of a value: masked when sensitive and not revealed. */
    static String displayValue(String key, String value, boolean revealed, int cap) {
        if (value == null) {
            return "";
        }
        if (!revealed && looksSensitive(key, value)) {
            return "•••••••• (" + value.length() + " chars, tap Reveal)";
        }
        if (value.length() > cap) {
            return value.substring(0, cap) + "… (" + value.length() + " chars)";
        }
        return value;
    }

    /** Approximate stored size of a key/value pair (UTF-16, like Web Storage). */
    static long entryBytes(String key, String value) {
        long chars = (key == null ? 0 : key.length()) + (value == null ? 0 : value.length());
        return chars * 2L;
    }

    static String formatBytes(long bytes) {
        if (bytes < 0) {
            return "—";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024));
        }
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /** Case-insensitive substring filter match over name + value preview. */
    static boolean matchesFilter(String filter, String... fields) {
        if (filter == null || filter.trim().isEmpty()) {
            return true;
        }
        String needle = filter.trim().toLowerCase(Locale.US);
        for (String field : fields) {
            if (field != null && field.toLowerCase(Locale.US).contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
