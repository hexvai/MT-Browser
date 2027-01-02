package com.mt.browser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Matches captured ClearKey entries to media groups.
 * Exact MPD URL match wins over KID match; within a kind, first group wins.
 * Duplicate kid:key pairs are shown once.
 */
final class ClearKeyMatcher {
    private ClearKeyMatcher() {}

    static final class GroupInfo {
        final List<String> urls = new ArrayList<>();
        final List<String> kids = new ArrayList<>();
    }

    static final class KeyInfo {
        final String kid;
        final String key;
        final String mpd;
        KeyInfo(String kid, String key, String mpd) {
            this.kid = kid; this.key = key; this.mpd = mpd;
        }
        String line() { return kid + ":" + key; }
    }

    static final class Result {
        final Map<Integer, List<KeyInfo>> byGroup = new LinkedHashMap<>();
        final List<KeyInfo> unmatched = new ArrayList<>();
    }

    static Result match(List<GroupInfo> groups, List<KeyInfo> keys) {
        Result result = new Result();
        Set<String> seen = new LinkedHashSet<>();
        for (KeyInfo key : keys) {
            // KID-only placeholders are not usable keys and must never surface
            // as an unmatched/stale key row next to a captured key pair.
            if (key == null || key.key == null || key.key.isEmpty()) {
                continue;
            }
            if (!seen.add(key.line().toLowerCase(Locale.ROOT))) {
                continue;
            }
            int groupIndex = -1;
            if (key.mpd != null && !key.mpd.isEmpty()) {
                for (int i = 0; i < groups.size() && groupIndex < 0; i++) {
                    for (String url : groups.get(i).urls) {
                        if (key.mpd.equals(url)) { groupIndex = i; break; }
                    }
                }
            }
            if (groupIndex < 0 && key.kid != null && !key.kid.isEmpty()) {
                String kid = key.kid.toLowerCase(Locale.ROOT);
                for (int i = 0; i < groups.size() && groupIndex < 0; i++) {
                    for (String candidate : groups.get(i).kids) {
                        if (candidate != null
                                && kid.equals(candidate.toLowerCase(Locale.ROOT))) {
                            groupIndex = i;
                            break;
                        }
                    }
                }
            }
            if (groupIndex >= 0) {
                result.byGroup.computeIfAbsent(groupIndex, k -> new ArrayList<>()).add(key);
            } else {
                result.unmatched.add(key);
            }
        }
        return result;
    }

    static String keyLines(List<KeyInfo> keys) {
        StringBuilder out = new StringBuilder();
        for (KeyInfo key : keys) {
            if (out.length() > 0) out.append('\n');
            out.append(key.line());
        }
        return out.toString();
    }
}
