package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable metadata record captured by NativeMediaCapture from
 * WebViewClient.shouldInterceptRequest(). No request/response bodies and no
 * page JavaScript are involved.
 */
final class NativeMediaItem {

    @NonNull final String url;
    @NonNull final String canonicalKey;
    @NonNull final String format;
    @NonNull final String streamKey;
    @NonNull final String method;
    @NonNull final String source;
    @NonNull final Map<String, String> headers;
    @Nullable final Map<String, String> capturedHeaders;
    @Nullable final String referer;
    @Nullable final String userAgent;
    final long timestampMillis;
    final boolean segment;

    NativeMediaItem(@NonNull String url,
                    @NonNull String format,
                    @Nullable String method,
                    @Nullable Map<String, String> headers,
                    @Nullable Map<String, String> capturedHeaders,
                    long timestampMillis) {
        this.url = url;
        this.canonicalKey = NativeMediaClassifier.canonicalKey(url);
        this.format = format;
        this.streamKey = NativeMediaClassifier.streamKey(url);
        this.method = method == null || method.isEmpty()
                ? "GET" : method.toUpperCase(Locale.ROOT);
        this.source = NativeMediaClassifier.SOURCE_NATIVE;
        Map<String, String> replay = NativeMediaClassifier.sanitizeHeaders(headers);
        this.headers = replay;
        Map<String, String> captured = capturedHeaders == null
                ? replay : NativeMediaClassifier.captureHeaders(capturedHeaders);
        this.capturedHeaders = captured;
        String ref = NativeMediaClassifier.findHeader(captured, "Referer");
        if (ref == null) {
            ref = NativeMediaClassifier.findHeader(captured, "referer");
        }
        String ua = NativeMediaClassifier.findHeader(captured, "User-Agent");
        if (ua == null) {
            ua = NativeMediaClassifier.findHeader(captured, "user-agent");
        }
        this.referer = ref;
        this.userAgent = ua;
        this.timestampMillis = timestampMillis;
        this.segment = NativeMediaClassifier.isSegment(format);
    }

    /** Returns a copy with a newer full URL/header set (signed params kept). */
    @NonNull
    NativeMediaItem mergeWith(@NonNull NativeMediaItem newer) {
        Map<String, String> mergedReplay = new LinkedHashMap<>(headers);
        mergedReplay.putAll(newer.headers);
        Map<String, String> mergedCaptured = new LinkedHashMap<>();
        if (capturedHeaders != null) {
            mergedCaptured.putAll(capturedHeaders);
        }
        if (newer.capturedHeaders != null) {
            mergedCaptured.putAll(newer.capturedHeaders);
        }
        NativeMediaItem out = new NativeMediaItem(newer.url, newer.format,
                newer.method, mergedReplay, mergedCaptured,
                Math.max(timestampMillis, newer.timestampMillis));
        return out;
    }

    @NonNull
    static NativeMediaItem forTest(@NonNull String url, @NonNull String format) {
        return new NativeMediaItem(url, format, "GET",
                Collections.emptyMap(), Collections.emptyMap(),
                System.currentTimeMillis());
    }
}
