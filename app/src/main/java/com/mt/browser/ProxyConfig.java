package com.mt.browser;

import androidx.annotation.NonNull;

/**
 * Loopback-only local proxy configuration. Defaults are intentionally
 * conservative for low-end devices: ephemeral port, bounded worker threads
 * and short socket timeouts. There is no VPN and no external binding.
 */
final class ProxyConfig {

    static final String DEFAULT_HOST = "127.0.0.1";
    static final int DEFAULT_PORT = 0; // ephemeral, loopback only
    static final int DEFAULT_MAX_CONNECTIONS = 16;
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 12_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 30_000;
    static final int DEFAULT_MAX_HEADER_BYTES = 32 * 1024;

    @NonNull final String bindHost;
    final int port;
    final int maxConnections;
    final int connectTimeoutMs;
    final int readTimeoutMs;
    final int maxHeaderBytes;

    ProxyConfig() {
        this(DEFAULT_HOST, DEFAULT_PORT, DEFAULT_MAX_CONNECTIONS,
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS,
                DEFAULT_MAX_HEADER_BYTES);
    }

    ProxyConfig(@NonNull String bindHost, int port, int maxConnections,
                int connectTimeoutMs, int readTimeoutMs, int maxHeaderBytes) {
        String host = bindHost == null || bindHost.isEmpty()
                ? DEFAULT_HOST : bindHost.trim();
        // Never expose the proxy beyond loopback.
        if (!isLoopbackHost(host)) {
            host = DEFAULT_HOST;
        }
        this.bindHost = host;
        this.port = Math.max(0, Math.min(65535, port));
        this.maxConnections = Math.max(1, Math.min(64, maxConnections));
        this.connectTimeoutMs = Math.max(1000, connectTimeoutMs);
        this.readTimeoutMs = Math.max(1000, readTimeoutMs);
        this.maxHeaderBytes = Math.max(4096, Math.min(128 * 1024, maxHeaderBytes));
    }

    static boolean isLoopbackHost(@NonNull String host) {
        String lower = host.toLowerCase(java.util.Locale.ROOT);
        return "127.0.0.1".equals(lower) || "localhost".equals(lower)
                || "::1".equals(lower);
    }
}
