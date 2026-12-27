package com.mt.browser;

import androidx.annotation.NonNull;

import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * Process-wide shared OkHttp client for media probes.
 *
 * <p>One client means one connection pool: HLS/DASH manifest and size probes to a
 * host the browser just talked to reuse the keep-alive connection instead of paying
 * a fresh TCP+TLS handshake per probe (the old HttpURLConnection path also called
 * disconnect() after every probe, throwing the connection away).
 *
 * <p>Downloads keep their own client/config in FastDownloadManager; this one is
 * tuned for short probe requests. The request tag carries the original host:
 * credentials captured for that host must not follow a redirect elsewhere.
 */
final class HttpClients {

    private static final OkHttpClient SHARED = new OkHttpClient.Builder()
            .connectionPool(new ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            // Match the old HttpURLConnection probe behaviour: same-protocol
            // redirects only, never silently upgrade/downgrade scheme.
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .addNetworkInterceptor(chain -> {
                Request request = chain.request();
                Object tag = request.tag();
                if (tag instanceof String
                        && !((String) tag).equalsIgnoreCase(request.url().host())
                        && (request.header("Cookie") != null
                        || request.header("Authorization") != null)) {
                    request = request.newBuilder()
                            .removeHeader("Cookie")
                            .removeHeader("Authorization")
                            .build();
                }
                return chain.proceed(request);
            })
            .build();

    private HttpClients() {
    }

    @NonNull
    static OkHttpClient shared() {
        return SHARED;
    }
}
