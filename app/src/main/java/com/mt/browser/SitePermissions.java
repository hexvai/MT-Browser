package com.mt.browser;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java per-origin site permission model (unit-tested).
 * State per permission: 0 = ask, 1 = allow always, 2 = block.
 */
final class SitePermissions {

    static final int ASK = 0;
    static final int ALLOW = 1;
    static final int BLOCK = 2;

    static final String CAMERA = "camera";
    static final String MICROPHONE = "microphone";
    static final String LOCATION = "location";
    static final String[] ALL = {CAMERA, MICROPHONE, LOCATION};

    static final class Site {
        final String origin;
        final Map<String, Integer> states = new LinkedHashMap<>();
        long updatedAt;

        Site(String origin) {
            this.origin = origin;
        }

        int state(String permission) {
            Integer value = states.get(permission);
            return value == null ? ASK : value;
        }

        boolean isEmpty() {
            for (int value : states.values()) {
                if (value != ASK) {
                    return false;
                }
            }
            return true;
        }
    }

    private SitePermissions() {
    }

    /** scheme://host[:port], lowercased; empty for non-http(s). */
    static String normalizeOrigin(String url) {
        if (url == null) {
            return "";
        }
        String value = url.trim();
        int schemeEnd = value.indexOf("://");
        if (schemeEnd < 0) {
            return "";
        }
        String scheme = value.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            return "";
        }
        String rest = value.substring(schemeEnd + 3);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = rest.substring(0, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        if (authority.isEmpty()) {
            return "";
        }
        return scheme + "://" + authority.toLowerCase(Locale.ROOT);
    }

    static void set(Map<String, Site> sites, String origin, String permission,
                    int state, long now) {
        if (origin == null || origin.isEmpty()) {
            return;
        }
        Site site = sites.get(origin);
        if (site == null) {
            site = new Site(origin);
            sites.put(origin, site);
        }
        if (state == ASK) {
            site.states.remove(permission);
        } else {
            site.states.put(permission, state);
        }
        site.updatedAt = now;
        if (site.isEmpty()) {
            sites.remove(origin);
        }
    }

    static int state(Map<String, Site> sites, String origin, String permission) {
        Site site = origin == null ? null : sites.get(origin);
        return site == null ? ASK : site.state(permission);
    }
}
