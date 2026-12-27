package com.mt.browser;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extracts a single clear web link from clipboard text. */
final class ClipboardLinks {
    private ClipboardLinks() {}
    private static final Pattern URL = Pattern.compile(
            "https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern BARE = Pattern.compile(
            "^(?:www\\.)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:/[^\\s]*)?$",
            Pattern.CASE_INSENSITIVE);

    static String extract(String text) {
        if (text == null) return null;
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > 2048) return null;
        Matcher matcher = URL.matcher(trimmed);
        String found = null;
        while (matcher.find()) {
            if (found != null) return null; // more than one link: not clear
            found = stripTrailing(matcher.group());
        }
        if (found != null) return found;
        if (BARE.matcher(trimmed).matches() && trimmed.contains(".")) {
            String host = trimmed.split("/")[0];
            String tld = host.substring(host.lastIndexOf('.') + 1);
            if (tld.length() >= 2 && tld.matches("[a-zA-Z]+")) {
                return "https://" + trimmed;
            }
        }
        return null;
    }

    private static String stripTrailing(String url) {
        while (!url.isEmpty() && ".,;:!?)]}\"'".indexOf(url.charAt(url.length() - 1)) >= 0) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    static String hostOf(String url) {
        String host = HttpsFirst.hostOf(url);
        return host == null ? url : host;
    }
}
