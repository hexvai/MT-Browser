package com.mt.browser;

import androidx.annotation.Nullable;
import androidx.webkit.WebViewFeature;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Compatibility wrapper around AndroidX WebKit's ProxyController.
 *
 * <p>Feature-detects PROXY_OVERRIDE (and uses the provider's implementation
 * only when supported). Failure is always reported, never silently treated
 * as applied; callers keep direct WebView browsing available. HTTPS is only
 * CONNECT-tunneled by the local proxy, never TLS-intercepted.
 */
final class ProxyController {

    private ProxyController() {
    }

    static boolean isSupported() {
        try {
            return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Installs the loopback proxy override for this process's WebViews.
     * Blocks the calling background thread until the provider callback or
     * timeout; never call on the UI thread.
     */
    static boolean setOverride(@Nullable String host, int port, long timeoutMs) {
        if (!isSupported() || host == null || host.isEmpty() || port <= 0) {
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean success = new AtomicBoolean(false);
        try {
            androidx.webkit.ProxyConfig config =
                    new androidx.webkit.ProxyConfig.Builder()
                            .addProxyRule("http://" + host + ":" + port)
                            .addBypassRule("localhost")
                            .addBypassRule("127.0.0.1")
                            .build();
            Executor direct = new Executor() {
                @Override
                public void execute(Runnable command) {
                    if (command != null) {
                        command.run();
                    }
                }
            };
            androidx.webkit.ProxyController.getInstance().setProxyOverride(
                    config, direct, () -> {
                        success.set(true);
                        latch.countDown();
                    });
            latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
            return success.get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Removes the override, restoring direct WebView networking. */
    static boolean clearOverride(long timeoutMs) {
        if (!isSupported()) {
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean done = new AtomicBoolean(false);
        try {
            Executor direct = new Executor() {
                @Override
                public void execute(Runnable command) {
                    if (command != null) {
                        command.run();
                    }
                }
            };
            androidx.webkit.ProxyController.getInstance().clearProxyOverride(
                    direct, () -> {
                        done.set(true);
                        latch.countDown();
                    });
            latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
            return done.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
