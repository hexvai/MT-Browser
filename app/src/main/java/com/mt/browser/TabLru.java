package com.mt.browser;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure LRU victim selection for tab hibernation.
 *
 * <p>Given each tab's last-used time and whether it may hibernate (normal,
 * non-active, live WebView), returns the indices to hibernate so at most
 * {@code keepLive} eligible tabs stay live, least-recently-used first.
 * Ineligible tabs (active, private) never count against the budget and are
 * never chosen.
 */
final class TabLru {

    private TabLru() {
    }

    @NonNull
    static List<Integer> chooseVictims(@NonNull List<Long> lastUsedAt,
                                       @NonNull List<Boolean> eligible,
                                       int keepLive) {
        List<Integer> live = new ArrayList<>();
        for (int i = 0; i < lastUsedAt.size() && i < eligible.size(); i++) {
            if (Boolean.TRUE.equals(eligible.get(i))) {
                live.add(i);
            }
        }
        int excess = live.size() - Math.max(0, keepLive);
        if (excess <= 0) {
            return Collections.emptyList();
        }
        live.sort((a, b) -> {
            long byTime = Long.compare(lastUsedAt.get(a), lastUsedAt.get(b));
            return byTime != 0 ? (int) byTime : Integer.compare(a, b);
        });
        return new ArrayList<>(live.subList(0, excess));
    }
}
