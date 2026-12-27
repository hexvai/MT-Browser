package com.mt.browser;

import java.util.Locale;
import java.util.Set;

/**
 * HTTPS-first decision logic (pure Java, unit-tested).
 *
 * <p>Public http:// main-frame navigations upgrade to https://. Exempt, so LAN /
 * router admin keeps working: localhost, *.local, single-label hosts, private /
 * loopback / link-local IPs, and any explicit non-standard port (e.g. :8080),
 * where an https attempt on the same port would usually break the service.
 * Hosts the user explicitly allowed over HTTP are never upgraded again.
 */
final class HttpsFirst {

    private HttpsFirst() {
    }

    /** Returns the upgraded https URL, or null when no upgrade should happen. */
    static String upgrade(String url, boolean enabled, Set<String> httpAllowedHosts) {
        if (!enabled || url == null) {
            return null;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://")) {
            return null;
        }
        String rest = url.substring("http://".length());
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = rest.substring(0, end);
        String tail = rest.substring(end);
        // Strip userinfo for host/port analysis; keep it in the upgraded URL.
        String userinfo = "";
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            userinfo = authority.substring(0, at + 1);
            authority = authority.substring(at + 1);
        }
        String host;
        int port = -1;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) {
                return null;
            }
            host = authority.substring(1, close);
            if (close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') {
                    return null;
                }
                port = parsePort(authority.substring(close + 2));
                if (port < 0) {
                    return null;
                }
            }
            if (isExemptHost(host) || (port != -1 && port != 80)) {
                return null;
            }
            if (httpAllowedHosts != null
                    && httpAllowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
                return null;
            }
            return "https://" + userinfo + "[" + host + "]" + tail;
        }
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            host = authority.substring(0, colon);
            port = parsePort(authority.substring(colon + 1));
            if (port < 0) {
                return null;
            }
        } else {
            host = authority;
        }
        if (host.isEmpty() || isExemptHost(host)) {
            return null;
        }
        if (port != -1 && port != 80) {
            return null; // non-standard port service: do not break it
        }
        if (httpAllowedHosts != null
                && httpAllowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            return null;
        }
        return "https://" + userinfo + host + tail;
    }

    static String hostOf(String url) {
        if (url == null) {
            return "";
        }
        String value = url.trim();
        int scheme = value.indexOf("://");
        if (scheme >= 0) {
            value = value.substring(scheme + 3);
        }
        int end = value.length();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = value.substring(0, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            return close > 0 ? authority.substring(1, close).toLowerCase(Locale.ROOT) : "";
        }
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            authority = authority.substring(0, colon);
        }
        return authority.toLowerCase(Locale.ROOT);
    }

    static boolean isExemptHost(String host) {
        if (host == null || host.isEmpty()) {
            return true;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.equals("localhost") || h.endsWith(".localhost") || h.endsWith(".local")) {
            return true;
        }
        if (!h.contains(".")) {
            return true; // single-label LAN/router name
        }
        if (h.contains(":")) {
            // IPv6 literal: loopback / link-local / unique-local are exempt.
            return h.equals("::1") || h.startsWith("fe8") || h.startsWith("fe9")
                    || h.startsWith("fea") || h.startsWith("feb")
                    || h.startsWith("fc") || h.startsWith("fd");
        }
        int[] ip = parseIpv4(h);
        if (ip != null) {
            return ip[0] == 10 || ip[0] == 127 || ip[0] == 0
                    || (ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31)
                    || (ip[0] == 192 && ip[1] == 168)
                    || (ip[0] == 169 && ip[1] == 254)
                    || (ip[0] == 100 && ip[1] >= 64 && ip[1] <= 127);
        }
        return false;
    }

    private static int parsePort(String value) {
        if (value.isEmpty() || value.length() > 5) {
            return -1;
        }
        int port = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            port = port * 10 + (c - '0');
        }
        return port <= 65535 ? port : -1;
    }

    private static int[] parseIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] ip = new int[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null;
            }
            ip[i] = value;
        }
        return ip;
    }
}
