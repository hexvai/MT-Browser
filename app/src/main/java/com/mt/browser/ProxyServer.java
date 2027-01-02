package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Small loopback-only HTTP proxy.
 *
 * <ul>
 *   <li>Plain HTTP requests are forwarded directly to the origin (never
 *       recursively through the system/WebView proxy) and their request /
 *       response metadata is reported to the listener.</li>
 *   <li>HTTPS uses the standard CONNECT tunnel: only the target host/port and
 *       tunnel establishment are reported. No TLS interception, no
 *       certificate installation and no claim that tunneled headers/bodies
 *       are visible.</li>
 *   <li>Bounded worker pool + connection semaphore, loopback bind only,
 *       daemon threads, socket timeouts and a loop guard for the proxy's own
 *       address.</li>
 * </ul>
 */
final class ProxyServer {

    interface Listener {
        void onProxyEvent(@NonNull ProxyRequest request,
                          @NonNull ProxyResponse response);

        void onStateChanged(boolean running, int port, @Nullable String error);
    }

    private static final int MAX_HEADERS = 80;
    private static final int BUFFER_SIZE = 8192;

    private final Listener listener;
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile boolean stopping;
    private volatile int port = -1;
    private volatile ProxyConfig config = new ProxyConfig();

    private ServerSocket serverSocket;
    private ExecutorService executor;
    private Thread acceptThread;
    private Semaphore permits;
    private final Set<Socket> activeSockets =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());

    ProxyServer(@NonNull Listener listener) {
        this.listener = listener;
    }

    boolean start(@NonNull ProxyConfig cfg) {
        synchronized (lock) {
            if (running) {
                return true;
            }
            config = cfg;
            stopping = false;
            try {
                ServerSocket socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(
                        InetAddress.getByName(cfg.bindHost), cfg.port), 32);
                final int threads = Math.max(1, cfg.maxConnections);
                serverSocket = socket;
                port = socket.getLocalPort();
                permits = new Semaphore(threads);
                executor = Executors.newFixedThreadPool(threads, r -> {
                    Thread t = new Thread(r, "mt-proxy-worker");
                    t.setDaemon(true);
                    return t;
                });
                running = true;
                acceptThread = new Thread(this::acceptLoop, "mt-proxy-accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
                notifyState(true, null);
                return true;
            } catch (Throwable e) {
                closeQuietly(serverSocket);
                serverSocket = null;
                port = -1;
                running = false;
                notifyState(false, message(e));
                return false;
            }
        }
    }

    void stop() {
        ServerSocket socket;
        ExecutorService pool;
        Thread accept;
        synchronized (lock) {
            if (!running && serverSocket == null) {
                return;
            }
            stopping = true;
            running = false;
            socket = serverSocket;
            serverSocket = null;
            pool = executor;
            executor = null;
            accept = acceptThread;
            acceptThread = null;
            port = -1;
        }
        closeQuietly(socket);
        if (accept != null) {
            accept.interrupt();
        }
        for (Socket active : new ArrayList<>(activeSockets)) {
            closeQuietly(active);
        }
        activeSockets.clear();
        if (pool != null) {
            pool.shutdownNow();
        }
        notifyState(false, null);
    }

    boolean isRunning() {
        return running;
    }

    int getPort() {
        return port;
    }

    private void acceptLoop() {
        while (running && !stopping) {
            ServerSocket ss = serverSocket;
            if (ss == null) {
                break;
            }
            Socket client;
            try {
                client = ss.accept();
            } catch (SocketException e) {
                if (!running || stopping) {
                    break;
                }
                continue;
            } catch (Throwable e) {
                if (!running || stopping) {
                    break;
                }
                continue;
            }
            final Semaphore p = permits;
            if (p == null || !p.tryAcquire()) {
                closeQuietly(client);
                continue;
            }
            final ExecutorService pool = executor;
            if (pool == null) {
                p.release();
                closeQuietly(client);
                continue;
            }
            final Socket accepted = client;
            activeSockets.add(accepted);
            try {
                pool.execute(() -> {
                    try {
                        handleClient(accepted);
                    } catch (Throwable ignored) {
                    } finally {
                        activeSockets.remove(accepted);
                        closeQuietly(accepted);
                        p.release();
                    }
                });
            } catch (RejectedExecutionException e) {
                activeSockets.remove(accepted);
                p.release();
                closeQuietly(client);
            }
        }
    }

    // ------------------------------------------------------------- connection

    private void handleClient(@NonNull Socket client) {
        ProxyConfig cfg = config;
        try {
            client.setSoTimeout(cfg.readTimeoutMs);
            client.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(client.getInputStream(),
                    BUFFER_SIZE);
            OutputStream out = client.getOutputStream();
            String requestLine = readLine(in, cfg.maxHeaderBytes);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeError(out, 400, "Bad Request");
                return;
            }
            String method = parts[0].trim();
            String target = parts[1].trim();
            String version = parts.length > 2 ? parts[2] : "HTTP/1.1";
            if (method.isEmpty() || target.isEmpty()) {
                writeError(out, 400, "Bad Request");
                return;
            }
            LinkedHashMap<String, String> headers = new LinkedHashMap<>();
            int totalHeaderBytes = requestLine.length();
            while (true) {
                String line = readLine(in, cfg.maxHeaderBytes);
                if (line == null) {
                    return;
                }
                if (line.isEmpty()) {
                    break;
                }
                totalHeaderBytes += line.length();
                if (totalHeaderBytes > cfg.maxHeaderBytes
                        || headers.size() >= MAX_HEADERS) {
                    writeError(out, 431, "Request Header Fields Too Large");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (name.isEmpty() || name.length() > 128) {
                    continue;
                }
                if (value.length() > 4096) {
                    value = value.substring(0, 4096);
                }
                putHeader(headers, name, value);
            }
            long now = System.currentTimeMillis();
            if ("CONNECT".equalsIgnoreCase(method)) {
                handleConnect(client, in, out, method, target, headers, now, cfg);
            } else {
                handleHttp(client, in, out, method, target, headers, now, cfg);
            }
        } catch (Throwable ignored) {
            // Client disconnected / timeout / malformed stream: drop quietly.
        }
    }

    // ---------------------------------------------------------------- CONNECT

    private void handleConnect(@NonNull Socket client, @NonNull InputStream in,
                               @NonNull OutputStream out, @NonNull String method,
                               @NonNull String target,
                               @NonNull LinkedHashMap<String, String> headers,
                               long now, @NonNull ProxyConfig cfg) {
        String[] parsed = parseAuthority(target, 443);
        if (parsed == null) {
            writeErrorQuietly(out, 400, "Bad CONNECT target");
            return;
        }
        String host = parsed[0];
        int port;
        try {
            port = Integer.parseInt(parsed[1]);
        } catch (NumberFormatException e) {
            port = 443;
        }
        if (port <= 0 || port > 65535) {
            port = 443;
        }
        String url = "https://" + host + (port == 443 ? "" : ":" + port) + "/";
        ProxyRequest request = new ProxyRequest(ProxyRequest.Kind.CONNECT,
                method, url, host, port, true, headers, now);
        if (isSelfTarget(host, port, cfg)) {
            ProxyResponse loop = ProxyResponse.error(400,
                    "Refused proxy loopback target", System.currentTimeMillis());
            notifyEvent(request, loop);
            writeErrorQuietly(out, 400, "Proxy loop prevented");
            return;
        }
        Socket upstream = new Socket();
        try {
            upstream.connect(new InetSocketAddress(host, port),
                    cfg.connectTimeoutMs);
            upstream.setSoTimeout(cfg.readTimeoutMs);
            upstream.setTcpNoDelay(true);
        } catch (Throwable e) {
            ProxyResponse failed = ProxyResponse.error(502,
                    "CONNECT failed: " + message(e), System.currentTimeMillis());
            notifyEvent(request, failed);
            closeQuietly(upstream);
            writeErrorQuietly(out, 502, "Bad Gateway");
            return;
        }
        // From here on the tunnel is opaque (TLS is not intercepted).
        ProxyResponse established = ProxyResponse.tunnel(
                System.currentTimeMillis());
        notifyEvent(request, established);
        try {
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        } catch (Throwable e) {
            closeQuietly(upstream);
            return;
        }
        final Socket up = upstream;
        final Socket down = client;
        try {
            final OutputStream upOut = up.getOutputStream();
            final InputStream upIn = up.getInputStream();
            Thread upToClient = new Thread(() -> {
                try {
                    copyUntilEof(upIn, out);
                } catch (Throwable ignored) {
                } finally {
                    closeQuietly(up);
                    closeQuietly(down);
                }
            }, "mt-proxy-tunnel");
            upToClient.setDaemon(true);
            upToClient.start();
            try {
                copyUntilEof(in, upOut);
                upOut.flush();
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(up);
                closeQuietly(down);
            }
            try {
                upToClient.join(300L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        } catch (Throwable e) {
            closeQuietly(up);
        }
    }

    // ------------------------------------------------------------------- HTTP

    private static final class ParsedTarget {
        String url;
        String host;
        int port;
        String pathAndQuery;
    }

    @Nullable
    private ParsedTarget parseTarget(@NonNull String rawTarget,
                                     @NonNull Map<String, String> headers) {
        ParsedTarget out = new ParsedTarget();
        String raw = rawTarget.trim();
        if (raw.regionMatches(true, 0, "https://", 0, 8)) {
            // Absolute https over a plain-HTTP proxy request is not expected
            // from WebView (which uses CONNECT); refuse rather than silently
            // sending cleartext or pretending TLS metadata is visible.
            return null;
        }
        if (raw.regionMatches(true, 0, "http://", 0, 7)) {
            int schemeEnd = raw.indexOf("://");
            String rest = raw.substring(schemeEnd + 3);
            int slash = rest.indexOf('/');
            int q = rest.indexOf('?');
            int cut = -1;
            if (slash >= 0 && q >= 0) {
                cut = Math.min(slash, q);
            } else if (slash >= 0) {
                cut = slash;
            } else if (q >= 0) {
                cut = q;
            }
            String authority = cut >= 0 ? rest.substring(0, cut) : rest;
            String pq = cut >= 0 ? rest.substring(cut) : "/";
            if (pq.startsWith("?")) {
                pq = "/" + pq;
            }
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            String[] hp = parseAuthority(authority, 80);
            if (hp == null) {
                return null;
            }
            out.host = hp[0];
            try {
                out.port = Integer.parseInt(hp[1]);
            } catch (NumberFormatException e) {
                out.port = 80;
            }
            if (out.port <= 0 || out.port > 65535) {
                out.port = 80;
            }
            out.pathAndQuery = pq;
            out.url = raw;
            return out;
        }
        String hostHeader = headerIgnoreCase(headers, "Host");
        if (hostHeader == null || hostHeader.trim().isEmpty()) {
            return null;
        }
        String hh = hostHeader.trim();
        String[] hp = parseAuthority(hh, 80);
        if (hp == null) {
            return null;
        }
        out.host = hp[0];
        try {
            out.port = Integer.parseInt(hp[1]);
        } catch (NumberFormatException e) {
            out.port = 80;
        }
        if (out.port <= 0 || out.port > 65535) {
            out.port = 80;
        }
        String pq = raw.startsWith("/") ? raw : "/" + raw;
        out.pathAndQuery = pq;
        out.url = "http://" + hh + pq;
        return out;
    }

    private void handleHttp(@NonNull Socket client, @NonNull InputStream in,
                            @NonNull OutputStream out, @NonNull String method,
                            @NonNull String rawTarget,
                            @NonNull LinkedHashMap<String, String> headers,
                            long requestTime, @NonNull ProxyConfig cfg) {
        ParsedTarget target = parseTarget(rawTarget, headers);
        if (target == null) {
            writeErrorQuietly(out, 400, "Bad Request");
            return;
        }
        ProxyRequest request = new ProxyRequest(ProxyRequest.Kind.HTTP,
                method, target.url, target.host, target.port, false,
                headers, requestTime);
        if (isSelfTarget(target.host, target.port, cfg)) {
            ProxyResponse loop = ProxyResponse.error(400,
                    "Refused proxy loopback target", System.currentTimeMillis());
            notifyEvent(request, loop);
            writeErrorQuietly(out, 400, "Proxy loop prevented");
            return;
        }
        boolean notified = false;
        Socket upstream = null;
        try {
            upstream = new Socket();
            upstream.connect(new InetSocketAddress(target.host, target.port),
                    cfg.connectTimeoutMs);
            upstream.setSoTimeout(cfg.readTimeoutMs);
            upstream.setTcpNoDelay(true);
            OutputStream uout = upstream.getOutputStream();

            boolean expectContinue = false;
            StringBuilder head = new StringBuilder(512);
            head.append(method).append(' ').append(target.pathAndQuery)
                    .append(" HTTP/1.1\r\n");
            boolean hasHost = false;
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String name = entry.getKey();
                String value = entry.getValue();
                if (name == null || value == null) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if ("proxy-connection".equals(lower)
                        || "proxy-authorization".equals(lower)
                        || "connection".equals(lower)
                        || "keep-alive".equals(lower)
                        || "te".equals(lower)
                        || "upgrade".equals(lower)) {
                    continue;
                }
                if ("expect".equals(lower)
                        && value.toLowerCase(Locale.ROOT).contains("100-continue")) {
                    expectContinue = true;
                    continue;
                }
                if ("host".equals(lower)) {
                    hasHost = true;
                }
                head.append(name).append(": ").append(value).append("\r\n");
            }
            if (!hasHost) {
                head.append("Host: ").append(target.host);
                if (target.port != 80) {
                    head.append(':').append(target.port);
                }
                head.append("\r\n");
            }
            head.append("Connection: close\r\n\r\n");
            uout.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            uout.flush();

            if (expectContinue) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
            String te = headerIgnoreCase(headers, "Transfer-Encoding");
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                relayChunked(in, uout);
            } else {
                long contentLength = parseLength(
                        headerIgnoreCase(headers, "Content-Length"));
                if (contentLength > 0) {
                    copyExactly(in, uout, contentLength);
                }
            }
            uout.flush();

            BufferedInputStream uin = new BufferedInputStream(
                    upstream.getInputStream(), BUFFER_SIZE);
            ResponseHead rh = readResponseHead(uin, cfg);
            if (rh == null) {
                throw new IOException("Empty response from origin");
            }
            String contentType = headerIgnoreCase(rh.headers, "Content-Type");
            long declared = parseLength(
                    headerIgnoreCase(rh.headers, "Content-Length"));
            ProxyResponse response = new ProxyResponse(rh.status,
                    rh.statusLine, rh.headers, contentType, declared,
                    System.currentTimeMillis(), false, null);
            notified = true;
            notifyEvent(request, response);

            writeResponseHead(out, rh);
            boolean noBody = "HEAD".equalsIgnoreCase(method)
                    || rh.status == 204 || rh.status == 304
                    || (rh.status >= 100 && rh.status < 200);
            if (!noBody) {
                String respTe = headerIgnoreCase(rh.headers,
                        "Transfer-Encoding");
                boolean chunked = respTe != null
                        && respTe.toLowerCase(Locale.ROOT).contains("chunked");
                if (!chunked && declared >= 0) {
                    copyExactly(uin, out, declared);
                } else {
                    copyUntilEof(uin, out);
                }
            }
            out.flush();
        } catch (Throwable e) {
            if (!notified) {
                ProxyResponse failed = ProxyResponse.error(502,
                        message(e), System.currentTimeMillis());
                notifyEvent(request, failed);
                writeErrorQuietly(out, 502, "Bad Gateway");
            }
        } finally {
            closeQuietly(upstream);
        }
    }

    private static final class ResponseHead {
        int status;
        String statusLine;
        LinkedHashMap<String, String> headers;
    }

    @Nullable
    private ResponseHead readResponseHead(@NonNull InputStream in,
                                          @NonNull ProxyConfig cfg)
            throws IOException {
        while (true) {
            String statusLine = readLine(in, cfg.maxHeaderBytes);
            if (statusLine == null || statusLine.isEmpty()) {
                return null;
            }
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2) {
                throw new IOException("Malformed status line");
            }
            int status;
            try {
                status = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                throw new IOException("Malformed status code");
            }
            LinkedHashMap<String, String> headers = new LinkedHashMap<>();
            int total = statusLine.length();
            while (true) {
                String line = readLine(in, cfg.maxHeaderBytes);
                if (line == null) {
                    throw new IOException("Truncated response headers");
                }
                if (line.isEmpty()) {
                    break;
                }
                total += line.length();
                if (total > cfg.maxHeaderBytes || headers.size() >= MAX_HEADERS) {
                    throw new IOException("Response headers too large");
                }
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (!name.isEmpty() && name.length() <= 128) {
                    putHeader(headers, name,
                            value.length() > 4096 ? value.substring(0, 4096) : value);
                }
            }
            if (status >= 100 && status < 200 && status != 101) {
                continue; // skip interim informational responses
            }
            ResponseHead out = new ResponseHead();
            out.status = status;
            out.statusLine = statusLine;
            out.headers = headers;
            return out;
        }
    }

    private void writeResponseHead(@NonNull OutputStream out,
                                   @NonNull ResponseHead rh) throws IOException {
        String reason = "";
        int sp = rh.statusLine.indexOf(' ');
        if (sp >= 0) {
            int sp2 = rh.statusLine.indexOf(' ', sp + 1);
            if (sp2 >= 0 && sp2 + 1 <= rh.statusLine.length()) {
                reason = rh.statusLine.substring(sp2 + 1);
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(rh.status);
        if (!reason.isEmpty()) {
            sb.append(' ').append(reason);
        }
        sb.append("\r\n");
        for (Map.Entry<String, String> entry : rh.headers.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (name == null || value == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if ("connection".equals(lower) || "keep-alive".equals(lower)
                    || "proxy-connection".equals(lower)) {
                continue;
            }
            sb.append(name).append(": ").append(value).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void relayChunked(@NonNull InputStream in,
                                     @NonNull OutputStream out)
            throws IOException {
        while (true) {
            String line = readLine(in, 8192);
            if (line == null) {
                return;
            }
            out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String sizePart = line;
            int semi = sizePart.indexOf(';');
            if (semi >= 0) {
                sizePart = sizePart.substring(0, semi);
            }
            long size;
            try {
                size = Long.parseLong(sizePart.trim(), 16);
            } catch (NumberFormatException e) {
                return;
            }
            if (size <= 0) {
                while (true) {
                    String trailer = readLine(in, 8192);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                    out.write((trailer + "\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                }
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return;
            }
            copyExactly(in, out, size);
            readLine(in, 16); // consume CRLF after chunk data
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    // ---------------------------------------------------------------- helpers

    private boolean isSelfTarget(@NonNull String host, int targetPort,
                                 @NonNull ProxyConfig cfg) {
        int localPort = port;
        return targetPort == localPort && ProxyConfig.isLoopbackHost(host)
                && ProxyConfig.isLoopbackHost(cfg.bindHost);
    }

    @Nullable
    private static String[] parseAuthority(@NonNull String value, int defaultPort) {
        String v = value.trim();
        if (v.isEmpty()) {
            return null;
        }
        String host;
        String portText;
        if (v.startsWith("[")) {
            int close = v.indexOf(']');
            if (close < 0) {
                return null;
            }
            host = v.substring(1, close);
            if (v.length() > close + 1 && v.charAt(close + 1) == ':') {
                portText = v.substring(close + 2);
            } else {
                portText = String.valueOf(defaultPort);
            }
        } else {
            int colon = v.lastIndexOf(':');
            if (colon > 0 && v.indexOf(':') == colon) {
                host = v.substring(0, colon);
                portText = v.substring(colon + 1);
            } else {
                host = v;
                portText = String.valueOf(defaultPort);
            }
        }
        if (host.isEmpty()) {
            return null;
        }
        if (portText.isEmpty()) {
            portText = String.valueOf(defaultPort);
        }
        return new String[]{host, portText};
    }

    @Nullable
    private static String readLine(@NonNull InputStream in, int max)
            throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                continue;
            }
            if (buf.size() >= max) {
                throw new IOException("Line too long");
            }
            buf.write(b);
        }
        if (!any) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void putHeader(@NonNull Map<String, String> map,
                                  @NonNull String name, @NonNull String value) {
        String existingKey = null;
        for (String key : map.keySet()) {
            if (name.equalsIgnoreCase(key)) {
                existingKey = key;
                break;
            }
        }
        if (existingKey == null) {
            map.put(name, value);
        } else {
            String prev = map.get(existingKey);
            map.put(existingKey, prev == null || prev.isEmpty()
                    ? value : prev + ", " + value);
        }
    }

    @Nullable
    private static String headerIgnoreCase(@NonNull Map<String, String> headers,
                                           @NonNull String name) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static long parseLength(@Nullable String value) {
        if (value == null || value.isEmpty()) {
            return -1;
        }
        try {
            String trimmed = value.trim();
            int comma = trimmed.indexOf(',');
            if (comma >= 0) {
                trimmed = trimmed.substring(0, comma).trim();
            }
            long parsed = Long.parseLong(trimmed);
            return parsed >= 0 ? parsed : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void copyExactly(@NonNull InputStream in,
                                    @NonNull OutputStream out,
                                    long count) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long remaining = count;
        while (remaining > 0) {
            int want = (int) Math.min(buffer.length, remaining);
            int read = in.read(buffer, 0, want);
            if (read < 0) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static void copyUntilEof(@NonNull InputStream in,
                                     @NonNull OutputStream out)
            throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            out.flush();
        }
    }

    private void notifyEvent(@NonNull ProxyRequest request,
                             @NonNull ProxyResponse response) {
        try {
            listener.onProxyEvent(request, response);
        } catch (Throwable ignored) {
        }
    }

    private void notifyState(boolean nowRunning, @Nullable String error) {
        try {
            listener.onStateChanged(nowRunning, port, error);
        } catch (Throwable ignored) {
        }
    }

    private static void writeErrorQuietly(@NonNull OutputStream out,
                                          int code, @NonNull String reason) {
        try {
            writeError(out, code, reason);
        } catch (Throwable ignored) {
        }
    }

    private static void writeError(@NonNull OutputStream out, int code,
                                   @NonNull String reason) throws IOException {
        String body = reason + "\n";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.getBytes(
                StandardCharsets.UTF_8).length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String message(@Nullable Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private static void closeQuietly(@Nullable java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(@Nullable Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }
}
