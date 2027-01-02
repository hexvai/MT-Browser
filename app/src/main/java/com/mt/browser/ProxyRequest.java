package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.Map;

/**
 * One request observed by the local HTTP proxy. It carries only metadata:
 * method, URL/authority, target host/port, request headers, timestamp and
 * capture source. Request bodies and TLS payloads are never stored.
 */
final class ProxyRequest {

    enum Kind { HTTP, CONNECT }

    @NonNull final Kind kind;
    @NonNull final String method;
    /** Full original URL for HTTP; https://host[:port]/ target for CONNECT. */
    @NonNull final String url;
    @NonNull final String host;
    final int port;
    final boolean secureTarget;
    @NonNull final Map<String, String> headers;
    final long timestampMillis;
    @NonNull final String source;

    ProxyRequest(@NonNull Kind kind, @NonNull String method, @NonNull String url,
                 @NonNull String host, int port, boolean secureTarget,
                 @Nullable Map<String, String> headers, long timestampMillis) {
        this.kind = kind;
        this.method = method == null || method.isEmpty() ? "GET" : method;
        this.url = url == null ? "" : url;
        this.host = host == null ? "" : host;
        this.port = port;
        this.secureTarget = secureTarget;
        this.headers = NativeMediaClassifier.captureHeaders(headers);
        this.timestampMillis = timestampMillis;
        this.source = NativeMediaClassifier.SOURCE_PROXY;
    }

    @Nullable
    String header(@NonNull String name) {
        return NativeMediaClassifier.findHeader(headers, name);
    }

    @NonNull
    String authority() {
        return port > 0 ? host + ":" + port : host;
    }

    /** Format captured request headers for InspectorLog (memory only). */
    @NonNull
    String headersText() {
        return formatHeaders(headers);
    }

    @NonNull
    static String formatHeaders(@Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            out.append(entry.getKey()).append(": ").append(entry.getValue())
                    .append('\n');
            if (out.length() > InspectorLog.MAX_HEADER_CHARS) {
                break;
            }
        }
        return out.toString().trim();
    }

    @NonNull
    static Map<String, String> emptyHeaders() {
        return Collections.emptyMap();
    }
}
