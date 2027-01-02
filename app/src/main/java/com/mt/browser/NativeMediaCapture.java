package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Independent per-tab native media capture engine.
 *
 * <p>Fed exclusively by WebViewClient.shouldInterceptRequest() metadata
 * (URL, method, request headers, Referer, User-Agent, timestamp). It injects
 * no JavaScript, registers no page-facing interface, and does not read or
 * modify MediaSniffer/MediaBridge state. Incognito tabs use the same
 * memory-only store; nothing is written to disk.
 */
final class NativeMediaCapture {

    interface Listener {
        /** Called on the WebView intercept thread when a new/changed item lands. */
        void onNativeMediaChanged(@NonNull NativeMediaItem item);
    }

    private final NativeMediaStore store = new NativeMediaStore();
    private final Object stateLock = new Object();
    private volatile boolean enabled = true;
    private volatile boolean released;
    private volatile String pageUrl = "";
    private long generation;
    @Nullable
    private Listener listener;

    NativeMediaCapture() {
    }

    NativeMediaCapture(@Nullable Listener listener) {
        this.listener = listener;
    }

    void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    boolean isEnabled() {
        return enabled && !released;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    @NonNull String pageUrl() {
        return pageUrl;
    }

    /** New top-level document: drop previous page's native items. */
    void onMainFrameRequest(@Nullable String url) {
        synchronized (stateLock) {
            generation++;
            pageUrl = url == null ? "" : url;
            store.clear();
        }
    }

    /**
     * Consumes request metadata only. Returns the stored item when the store
     * changed, or null when disabled/not media/an exact duplicate.
     */
    @Nullable
    NativeMediaItem onRequest(@Nullable String url, @Nullable String method,
                              @Nullable Map<String, String> headers) {
        if (!isEnabled() || !NativeMediaClassifier.isHttpUrl(url)) {
            return null;
        }
        String format = NativeMediaClassifier.classifyUrl(url);
        if (format.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        Map<String, String> captured = headers == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
        NativeMediaItem item = new NativeMediaItem(url, format, method,
                captured, captured, now);
        long gen;
        synchronized (stateLock) {
            if (!isEnabled()) {
                return null;
            }
            gen = generation;
        }
        NativeMediaItem stored = store.add(item);
        if (stored == null) {
            return null;
        }
        if (gen != generation) {
            return null;
        }
        Listener l = listener;
        if (l != null) {
            try {
                l.onNativeMediaChanged(stored);
            } catch (Throwable ignored) {
            }
        }
        return stored;
    }

    @NonNull
    List<NativeMediaItem> items() {
        return store.snapshotPlayable();
    }

    @NonNull
    List<NativeMediaStore.SegmentAggregate> segmentAggregates() {
        return store.snapshotSegments();
    }

    int tsSegmentCount() {
        return store.segmentCount(NativeMediaClassifier.FORMAT_TS_SEGMENT);
    }

    int m4sSegmentCount() {
        return store.segmentCount(NativeMediaClassifier.FORMAT_M4S_SEGMENT);
    }

    int playableCount() {
        return store.playableCount();
    }

    void clear() {
        synchronized (stateLock) {
            generation++;
            store.clear();
        }
    }

    void release() {
        released = true;
        enabled = false;
        listener = null;
        synchronized (stateLock) {
            generation++;
            store.clear();
            pageUrl = "";
        }
    }
}
