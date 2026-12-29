package com.mt.browser;

import androidx.annotation.Nullable;

/**
 * Pure visibility decision for the one floating button (bottom-right):
 * the media sniffer. Shown when the sniffer captured playable media on
 * the current page (media icon + count badge, tap opens the media
 * list); hidden on the start page, in fullscreen video, while the
 * keyboard is open, and when nothing was captured.
 */
final class FloatingButtonLogic {

    enum Mode {HIDDEN, SNIFFER}

    private FloatingButtonLogic() {
    }

    static Mode decide(@Nullable String url, boolean startPage, boolean enabled,
                       int snifferCount, boolean fullscreen, boolean keyboardOpen) {
        if (!enabled || startPage || fullscreen || keyboardOpen || url == null) {
            return Mode.HIDDEN;
        }
        return snifferCount > 0 ? Mode.SNIFFER : Mode.HIDDEN;
    }
}
