package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Response metadata observed by the local proxy. Only values actually seen
 * are populated: status/headers/content type/content length stay -1 or null
 * when unavailable (for example inside an opaque CONNECT TLS tunnel). No
 * response bodies are stored.
 */
final class ProxyResponse {

    /** Upstream/local HTTP status, or -1 when not observed. */
    final int statusCode;
    @Nullable final String statusLine;
    @NonNull final Map<String, String> headers;
    @Nullable final String contentType;
    /** Declared Content-Length, -1 when absent/unknown. */
    final long contentLength;
    final long timestampMillis;
    /** True for a successful CONNECT tunnel: HTTPS is opaque inside it. */
    final boolean tunneled;
    @Nullable final String error;

    ProxyResponse(int statusCode, @Nullable String statusLine,
                  @Nullable Map<String, String> headers,
                  @Nullable String contentType, long contentLength,
                  long timestampMillis, boolean tunneled, @Nullable String error) {
        this.statusCode = statusCode;
        this.statusLine = statusLine;
        this.headers = headers == null || headers.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        this.contentType = contentType;
        this.contentLength = contentLength;
        this.timestampMillis = timestampMillis;
        this.tunneled = tunneled;
        this.error = error;
    }

    @NonNull
    static ProxyResponse tunnel(long timeMillis) {
        return new ProxyResponse(200, "200 Connection Established",
                Collections.emptyMap(), null, -1, timeMillis, true, null);
    }

    @NonNull
    static ProxyResponse error(int statusCode, @Nullable String message,
                               long timeMillis) {
        return new ProxyResponse(statusCode, null, Collections.emptyMap(),
                null, -1, timeMillis, false, message);
    }

    @Nullable
    String header(@NonNull String name) {
        return NativeMediaClassifier.findHeader(headers, name);
    }

    @NonNull
    String headersText() {
        return ProxyRequest.formatHeaders(headers);
    }
}
