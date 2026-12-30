package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure aggregation for the Privacy Dashboard (Phase 2). Everything here works
 * on already-observed data (PageResourceLog entries, StatsStore counters,
 * cookie name=value strings); nothing is estimated except where labelled.
 */
final class PrivacyLogic {

    private PrivacyLogic() {
    }

    /** Host of a URL without android.net.Uri so this stays JVM-testable. */
    @Nullable
    static String hostOf(@Nullable String url) {
        if (url == null) {
            return null;
        }
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return null;
        }
        String rest = url.substring(scheme + 3);
        int end = rest.length();
        for (char c : new char[]{'/', '?', '#', ':'}) {
            int i = rest.indexOf(c);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        String host = rest.substring(0, end).trim().toLowerCase(java.util.Locale.ROOT);
        int at = host.lastIndexOf('@');
        if (at >= 0) {
            host = host.substring(at + 1);
        }
        return host.isEmpty() ? null : host;
    }

    /**
     * Third-party = registrable domain (eTLD+1 via the bundled Public Suffix
     * List) differs from the page's. Subdomains of the page are first-party.
     */
    static boolean isThirdParty(@Nullable String pageHost, @Nullable String requestHost) {
        if (pageHost == null || requestHost == null) {
            return false;
        }
        if (pageHost.equalsIgnoreCase(requestHost)) {
            return false;
        }
        String pageDomain = PublicSuffix.registrableDomain(pageHost);
        String requestDomain = PublicSuffix.registrableDomain(requestHost);
        if (pageDomain.isEmpty() || requestDomain.isEmpty()) {
            return !pageHost.equalsIgnoreCase(requestHost);
        }
        return !pageDomain.equalsIgnoreCase(requestDomain);
    }

    static final class ThirdPartySummary {
        int total;
        int thirdParty;
        int thirdPartyBlocked;
        int thirdPartyAllowed;
        int firstPartyBlocked;
        /** Third-party registrable domain -> [allowed, blocked], busiest first. */
        final List<Map.Entry<String, int[]>> topDomains = new ArrayList<>();
    }

    /** Aggregates one page's resource log into a third-party overview. */
    @NonNull
    static ThirdPartySummary summarize(@Nullable String pageHost,
                                       @NonNull List<PageResourceLog.Entry> entries,
                                       int topLimit) {
        ThirdPartySummary summary = new ThirdPartySummary();
        Map<String, int[]> byDomain = new LinkedHashMap<>();
        for (PageResourceLog.Entry entry : entries) {
            if (entry == null || entry.isCosmetic() || entry.mainFrame) {
                continue;
            }
            String host = hostOf(entry.url);
            if (host == null) {
                continue;
            }
            summary.total++;
            if (isThirdParty(pageHost, host)) {
                summary.thirdParty++;
                if (entry.blocked) {
                    summary.thirdPartyBlocked++;
                } else {
                    summary.thirdPartyAllowed++;
                }
                String domain = PublicSuffix.registrableDomain(host);
                if (domain.isEmpty()) {
                    domain = host;
                }
                int[] counts = byDomain.computeIfAbsent(domain, k -> new int[2]);
                counts[entry.blocked ? 1 : 0]++;
            } else if (entry.blocked) {
                summary.firstPartyBlocked++;
            }
        }
        List<Map.Entry<String, int[]>> sorted = new ArrayList<>(byDomain.entrySet());
        Collections.sort(sorted, (a, b) -> Integer.compare(
                b.getValue()[0] + b.getValue()[1],
                a.getValue()[0] + a.getValue()[1]));
        summary.topDomains.addAll(
                sorted.subList(0, Math.min(topLimit, sorted.size())));
        return summary;
    }

    /** Counts cookies in a CookieManager name=value string (values never returned). */
    static int cookieCount(@Nullable String cookieHeader) {
        if (cookieHeader == null || cookieHeader.trim().isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String part : cookieHeader.split(";")) {
            if (part.contains("=") && !part.trim().startsWith("=")) {
                count++;
            }
        }
        return count;
    }

    /** Sorts domain counts busiest first, capped. */
    @NonNull
    static List<Map.Entry<String, Integer>> topCounts(
            @NonNull Map<String, Integer> counts, int limit) {
        List<Map.Entry<String, Integer>> out = new ArrayList<>(counts.entrySet());
        Collections.sort(out, (a, b) -> Integer.compare(b.getValue(), a.getValue()));
        return out.subList(0, Math.min(limit, out.size()));
    }
}
