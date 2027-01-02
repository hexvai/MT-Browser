package com.mt.browser;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Lifecycle/status coordinator for the optional local HTTP proxy.
 *
 * <p>All start/stop work (socket bind, WebView ProxyController override and
 * clear) runs on a dedicated background thread so the UI thread is never
 * blocked. When the setting is off, the WebView proxy override is cleared
 * and normal direct browsing continues. Status is always explicit
 * (OFF/STARTING/RUNNING/STOPPING/ERROR/UNSUPPORTED); unsupported providers
 * fall back to direct WebView mode with a visible message.
 */
final class LocalProxyEngine {

    enum State { OFF, STARTING, RUNNING, STOPPING, ERROR, UNSUPPORTED }

    static final class Status {
        @NonNull final State state;
        final int port;
        @NonNull final String message;
        final boolean supported;

        Status(@NonNull State state, int port, @NonNull String message,
               boolean supported) {
            this.state = state;
            this.port = port;
            this.message = message;
            this.supported = supported;
        }

        boolean isRunning() {
            return state == State.RUNNING;
        }
    }

    interface EventListener {
        void onProxyEvent(@NonNull ProxyRequest request,
                          @NonNull ProxyResponse response);
    }

    interface StatusListener {
        void onProxyStatusChanged(@NonNull Status status);
    }

    private final Object lock = new Object();
    private final ExecutorService bg = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mt-local-proxy");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean desiredEnabled;
    private volatile boolean shuttingDown;
    private volatile boolean webkitApplied;
    private volatile ProxyServer server;
    private volatile EventListener eventListener;
    private volatile StatusListener statusListener;
    private volatile Handler mainHandler;
    private volatile Status status = new Status(State.OFF, -1,
            "Off — direct WebView browsing", ProxyController.isSupported());

    void init(@Nullable EventListener events, @Nullable StatusListener statuses) {
        this.eventListener = events;
        this.statusListener = statuses;
        try {
            this.mainHandler = new Handler(Looper.getMainLooper());
        } catch (Throwable ignored) {
            this.mainHandler = null;
        }
    }

    @NonNull Status getStatus() {
        return status;
    }

    boolean isSupported() {
        return ProxyController.isSupported();
    }

    /** Human-readable status for Settings / Network Inspector. */
    @NonNull String statusText() {
        return status.message;
    }

    boolean isEnabled() {
        return desiredEnabled;
    }

    /**
     * Requests the proxy on/off. Safe from the UI thread: actual work is
     * queued to the background executor and UI listeners are notified on the
     * main thread.
     */
    void setEnabled(boolean enabled) {
        desiredEnabled = enabled;
        if (!enabled && status.state == State.OFF) {
            updateStatus(State.OFF, -1, "Off — direct WebView browsing");
            return;
        }
        if (enabled && !ProxyController.isSupported()) {
            updateStatus(State.UNSUPPORTED, -1,
                    "Not supported by this WebView provider — direct browsing available");
            return;
        }
        submitReconcile();
    }

    private void submitReconcile() {
        if (shuttingDown) {
            return;
        }
        try {
            bg.execute(this::reconcileOnce);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void reconcileOnce() {
        boolean want = desiredEnabled && !shuttingDown;
        if (!want) {
            if (status.state != State.OFF && status.state != State.STOPPING) {
                updateStatus(State.STOPPING, status.port,
                        "Stopping local proxy…");
            }
            ProxyServer current = server;
            if (webkitApplied) {
                ProxyController.clearOverride(2500L);
                webkitApplied = false;
            }
            if (current != null) {
                current.stop();
                server = null;
            }
            updateStatus(State.OFF, -1, "Off — direct WebView browsing");
            return;
        }
        if (!ProxyController.isSupported()) {
            updateStatus(State.UNSUPPORTED, -1,
                    "Not supported by this WebView provider — direct browsing available");
            return;
        }
        ProxyServer current = server;
        if (current != null && !current.isRunning()) {
            server = null;
            webkitApplied = false;
            current = null;
        }
        if (current == null) {
            updateStatus(State.STARTING, -1, "Starting local HTTP proxy…");
            if (!desiredEnabled || shuttingDown) {
                return;
            }
            final ProxyServer started = new ProxyServer(new ProxyServer.Listener() {
                @Override
                public void onProxyEvent(@NonNull ProxyRequest request,
                                         @NonNull ProxyResponse response) {
                    EventListener listener = eventListener;
                    if (listener != null) {
                        try {
                            listener.onProxyEvent(request, response);
                        } catch (Throwable ignored) {
                        }
                    }
                }

                @Override
                public void onStateChanged(boolean running, int port,
                                           @Nullable String error) {
                    // LocalProxyEngine publishes authoritative status itself.
                }
            });
            if (!started.start(new ProxyConfig())) {
                server = null;
                updateStatus(State.ERROR, -1,
                        "Local proxy could not bind loopback port — direct browsing available");
                return;
            }
            server = started;
            current = started;
        }
        int port = current.getPort();
        if (!webkitApplied) {
            updateStatus(State.STARTING, port,
                    "Applying WebView proxy override…");
            if (!desiredEnabled || shuttingDown) {
                current.stop();
                server = null;
                return;
            }
            boolean applied = ProxyController.setOverride(ProxyConfig.DEFAULT_HOST,
                    port, 4000L);
            if (!applied) {
                // Best-effort cleanup in case the provider applied late.
                ProxyController.clearOverride(1500L);
                current.stop();
                server = null;
                webkitApplied = false;
                updateStatus(State.ERROR, port,
                        "WebView proxy override failed — direct browsing available");
                return;
            }
            webkitApplied = true;
        }
        if (!desiredEnabled || shuttingDown) {
            // A stop request arrived while applying; the queued reconcile
            // task will clear the override and stop the server.
            return;
        }
        updateStatus(State.RUNNING, port,
                "Running on " + ProxyConfig.DEFAULT_HOST + ":" + port
                        + " · HTTP metadata captured; HTTPS stays opaque CONNECT");
    }

    private void updateStatus(@NonNull State state, int port,
                              @NonNull String message) {
        Status next = new Status(state, port, message,
                ProxyController.isSupported());
        status = next;
        StatusListener listener = statusListener;
        if (listener == null) {
            return;
        }
        Handler handler = mainHandler;
        if (handler != null) {
            handler.post(() -> {
                try {
                    listener.onProxyStatusChanged(next);
                } catch (Throwable ignored) {
                }
            });
        } else {
            try {
                listener.onProxyStatusChanged(next);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Drops Activity-bound listeners during configuration changes. */
    void detachListeners() {
        eventListener = null;
        statusListener = null;
    }

    /**
     * Non-blocking stop/cleanup; safe to call from onDestroy. The background
     * worker clears the WebView override and stops the loopback server.
     */
    void shutdown() {
        shuttingDown = true;
        desiredEnabled = false;
        eventListener = null;
        statusListener = null;
        try {
            bg.execute(this::reconcileOnce);
        } catch (RejectedExecutionException ignored) {
        }
        bg.shutdown();
    }
}
