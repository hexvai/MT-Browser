package com.mt.browser;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.URLUtil;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Multi-connection download engine.
 *
 * <p>Downloads are split into several HTTP Range requests that run in parallel and are
 * merged into one file afterwards. Servers without Range support automatically fall back
 * to a normal single-stream download. Completed files are written to the public Downloads
 * collection on Android 10+ (MediaStore) or to the Downloads folder on older releases.
 *
 * <p>Reliability rules:
 * <ul>
 *   <li>A range request must answer with 206; a 200 (server ignored Range) would corrupt
 *       the merged file, so it is rejected and retried as a whole-part failure.</li>
 *   <li>Each part is retried a few times; bytes written by a failed attempt are removed
 *       from the progress counter so percentages never exceed 100%.</li>
 *   <li>The merged file size is verified against the advertised length before it is saved.</li>
 *   <li>Free space is checked before the first byte is written.</li>
 * </ul>
 */
public final class FastDownloadManager {

    private static final String TAG = "FastDownload";
    private static final String PREFS = "fast_download_prefs";
    private static final String KEY_TASKS = "tasks";
    private static final String KEY_CONNECTIONS = "connections";
    private static final String BROWSER_PREFS = "browser_settings";
    private static final String KEY_DNT = "dnt";

    public static final int STATUS_QUEUED = 0;
    public static final int STATUS_RUNNING = 1;
    public static final int STATUS_PAUSED = 2;
    public static final int STATUS_COMPLETED = 3;
    public static final int STATUS_FAILED = 4;
    public static final int STATUS_CANCELED = 5;

    /** User-facing task error values that the downloads screen translates. */
    public static final String ERROR_INTERRUPTED = "Interrupted";
    public static final String ERROR_CANCELED = "Canceled";
    public static final String ERROR_STORAGE = "Not enough storage space";
    public static final String ERROR_INCOMPLETE = "Incomplete download";

    private static final long MIN_MULTI_BYTES = 1024L * 1024L;
    private static final long MIN_PART_BYTES = 512L * 1024L;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MAX_TASKS = 100;
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_BASE_DELAY_MS = 400L;
    /** Headroom kept free on top of the payload itself. */
    private static final long STORAGE_HEADROOM = 8L * 1024L * 1024L;

    private static volatile FastDownloadManager instance;

    public interface Listener {
        void onDownloadsChanged();
    }

    public static final class Task {
        public final String id;
        public volatile String url;
        public volatile String fileName;
        public volatile String mimeType;
        public volatile String userAgent;
        public volatile String cookie;
        public volatile String referer;
        public volatile String fileUri;
        public volatile String error;
        public volatile long totalBytes;
        public volatile long speedBps;
        public volatile long createdAt;
        public volatile long finishedAt;
        public volatile int status = STATUS_QUEUED;
        public volatile int connections = 8;
        public volatile boolean cancelRequested;
        /** Final URL after probe redirects; parts are fetched from here. */
        public volatile String finalUrl;
        public volatile String etag;
        public volatile String lastModified;
        /** Caller supplied a display name with its own extension; keep it if possible. */
        volatile boolean keepFileName;

        /** Extra request headers (Origin, Authorization, ...); memory-only, never persisted. */
        final Map<String, String> extraHeaders = new LinkedHashMap<>();

        final AtomicLong downloaded = new AtomicLong(0);
        final List<Call> calls = new CopyOnWriteArrayList<>();

        Task(@NonNull String id, @NonNull String url, @NonNull String fileName,
             @Nullable String mimeType, @Nullable String userAgent,
             @Nullable String cookie, @Nullable String referer, int connections) {
            this.id = id;
            this.url = url;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.userAgent = userAgent;
            this.cookie = cookie;
            this.referer = referer;
            this.connections = connections;
            this.createdAt = System.currentTimeMillis();
        }

        public long getDownloadedBytes() {
            return downloaded.get();
        }

        public int getProgressPercent() {
            if (totalBytes <= 0) {
                return -1;
            }
            return (int) Math.min(100, downloaded.get() * 100 / totalBytes);
        }

        public boolean isActive() {
            return status == STATUS_QUEUED || status == STATUS_RUNNING || status == STATUS_PAUSED;
        }

        /** Adds (or subtracts) counted bytes without ever going below zero. */
        void adjustDownloaded(long delta) {
            while (true) {
                long current = downloaded.get();
                long next = Math.max(0, current + delta);
                if (downloaded.compareAndSet(current, next)) {
                    return;
                }
            }
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("url", url);
                o.put("fileName", fileName);
                o.put("mimeType", mimeType == null ? "" : mimeType);
                o.put("userAgent", userAgent == null ? "" : userAgent);
                // Cookie stays in memory only; it is re-fetched on retry after restart.
                o.put("referer", referer == null ? "" : referer);
                o.put("fileUri", fileUri == null ? "" : fileUri);
                o.put("error", error == null ? "" : error);
                o.put("totalBytes", totalBytes);
                o.put("downloaded", downloaded.get());
                o.put("createdAt", createdAt);
                o.put("finishedAt", finishedAt);
                o.put("status", status);
                o.put("connections", connections);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Task fromJson(JSONObject o) {
            String id = o.optString("id", UUID.randomUUID().toString());
            String url = o.optString("url", "");
            String name = o.optString("fileName", "download");
            Task t = new Task(id, url, name,
                    emptyToNull(o.optString("mimeType", "")),
                    emptyToNull(o.optString("userAgent", "")),
                    null, // never restore a persisted cookie (older versions stored one)
                    emptyToNull(o.optString("referer", "")),
                    o.optInt("connections", 8));
            t.fileUri = emptyToNull(o.optString("fileUri", ""));
            t.error = emptyToNull(o.optString("error", ""));
            t.totalBytes = o.optLong("totalBytes", -1);
            t.downloaded.set(o.optLong("downloaded", 0));
            t.createdAt = o.optLong("createdAt", System.currentTimeMillis());
            t.finishedAt = o.optLong("finishedAt", 0);
            t.status = o.optInt("status", STATUS_FAILED);
            // A task that was running when the process died can't be resumed.
            if (t.status == STATUS_QUEUED || t.status == STATUS_RUNNING
                    || t.status == STATUS_PAUSED) {
                t.status = STATUS_FAILED;
                t.error = ERROR_INTERRUPTED;
                t.speedBps = 0;
            }
            return t;
        }

        @Nullable
        private static String emptyToNull(String value) {
            return value == null || value.isEmpty() ? null : value;
        }
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Task> tasks = new LinkedHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean notifyPending = new AtomicBoolean(false);

    /** At most 3 downloads run at once; the rest stay QUEUED. */
    private final ExecutorService controlPool = new ThreadPoolExecutor(
            3, 3, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_TASKS),
            new ThreadPoolExecutor.AbortPolicy());
    /** Shared bounded part pool: 3 tasks x up to 16 connections, queued beyond that. */
    private final ExecutorService ioPool = new ThreadPoolExecutor(
            16, 16, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128),
            new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService persistPool = Executors.newSingleThreadExecutor();
    private volatile long lastServiceEnsureAt = 0;
    private final ScheduledExecutorService monitorPool =
            Executors.newSingleThreadScheduledExecutor();

    private final OkHttpClient http = new OkHttpClient.Builder()
            // The request tag carries the original host; credentials captured for
            // that host must not follow a redirect to a different host.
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
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build();

    private FastDownloadManager(@NonNull Context context) {
        appContext = context.getApplicationContext();
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        loadTasks();
    }

    @NonNull
    public static FastDownloadManager get(@NonNull Context context) {
        FastDownloadManager local = instance;
        if (local == null) {
            synchronized (FastDownloadManager.class) {
                local = instance;
                if (local == null) {
                    local = new FastDownloadManager(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    // ------------------------------------------------------------------
    // Settings / listeners
    // ------------------------------------------------------------------

    public int getConnections() {
        return Math.max(1, Math.min(16, prefs.getInt(KEY_CONNECTIONS, 8)));
    }

    public void setConnections(int connections) {
        prefs.edit().putInt(KEY_CONNECTIONS, Math.max(1, Math.min(16, connections))).apply();
        notifyChanged();
    }

    public void addListener(@NonNull Listener listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(@NonNull Listener listener) {
        listeners.remove(listener);
    }

    @NonNull
    public List<Task> getTasks() {
        synchronized (tasks) {
            return new ArrayList<>(tasks.values());
        }
    }

    @Nullable
    public Task getTask(@Nullable String id) {
        if (id == null) {
            return null;
        }
        synchronized (tasks) {
            return tasks.get(id);
        }
    }

    public int getActiveCount() {
        int count = 0;
        for (Task task : getTasks()) {
            if (task.isActive()) {
                count++;
            }
        }
        return count;
    }

    public long getTotalSpeed() {
        long speed = 0;
        for (Task task : getTasks()) {
            if (task.status == STATUS_RUNNING) {
                speed += Math.max(0, task.speedBps);
            }
        }
        return speed;
    }

    // ------------------------------------------------------------------
    // Public actions
    // ------------------------------------------------------------------

    /**
     * Queues a download. Returns {@code null} when the URL is not a plain http(s) link,
     * so callers can fall back to the system download manager.
     *
     * <p>If the same URL is already active, that task is returned instead of starting a
     * duplicate (a common double-tap / double onDownloadStart case).
     */
    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                null, null, null);
    }

    /**
     * Starts a download with caller-controlled metadata. Used by the media list so the
     * original stream URL is fetched with the same headers the page used, under the
     * correct file name/extension instead of a generic "download" name.
     *
     * @param extraHeaders additional request headers captured from the page (Cookie,
     *                     Referer and User-Agent are passed separately so redirect
     *                     credential stripping keeps working)
     * @param forcedName   preferred file name, including extension
     * @param forcedCookie cookie value captured with the media request, or null
     */
    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer, @Nullable Map<String, String> extraHeaders,
                              @Nullable String forcedName, @Nullable String forcedCookie) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                forcedName, forcedCookie, extraHeaders);
    }

    @Nullable
    private Task startTask(@NonNull String url, @Nullable String userAgent,
                           @Nullable String contentDisposition, @Nullable String mimeType,
                           @Nullable String referer, @Nullable String forcedName,
                           @Nullable String forcedCookie,
                           @Nullable Map<String, String> extraHeaders) {
        if (!isHttpUrl(url)) {
            return null;
        }
        String fileName = forcedName;
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
        }
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = "download";
        }

        String cookie = forcedCookie;
        if (cookie == null) {
            try {
                cookie = CookieManager.getInstance().getCookie(url);
            } catch (Exception ignored) {
                // CookieManager may not be initialised yet.
            }
        }

        Task task = new Task(UUID.randomUUID().toString(), url, fileName,
                mimeType, userAgent, cookie, referer, getConnections());
        task.keepFileName = forcedName != null && !forcedName.trim().isEmpty();
        task.extraHeaders.putAll(sanitizeExtraHeaders(extraHeaders));

        synchronized (tasks) {
            for (Task active : tasks.values()) {
                if (active.isActive() && url.equals(active.url)) {
                    return active;
                }
            }
            pruneLocked();
            tasks.put(task.id, task);
        }
        persist();
        notifyChanged();
        ensureService();
        try {
            controlPool.execute(() -> runTask(task));
        } catch (RejectedExecutionException e) {
            fail(task, "Too many downloads");
        }
        return task;
    }

    public void cancel(@Nullable String id) {
        Task task = getTask(id);
        if (task == null) {
            return;
        }
        synchronized (task) {
            if (task.status == STATUS_COMPLETED) {
                return;
            }
            task.cancelRequested = true;
            task.status = STATUS_CANCELED;
            task.error = ERROR_CANCELED;
            task.speedBps = 0;
        }
        for (Call call : task.calls) {
            try {
                call.cancel();
            } catch (Exception ignored) {
            }
        }
        persist();
        notifyChanged();
    }

    /** Cancels every active task with a single persist/notify (service action). */
    public void cancelAll() {
        List<Task> active = new ArrayList<>();
        for (Task task : getTasks()) {
            synchronized (task) {
                if (task.isActive()) {
                    task.cancelRequested = true;
                    task.status = STATUS_CANCELED;
                    task.error = ERROR_CANCELED;
                    task.speedBps = 0;
                    active.add(task);
                }
            }
        }
        for (Task task : active) {
            for (Call call : task.calls) {
                try {
                    call.cancel();
                } catch (Exception ignored) {
                }
            }
        }
        if (!active.isEmpty()) {
            persist();
            notifyChanged();
        }
    }

    public void remove(@Nullable String id) {
        if (id == null) {
            return;
        }
        Task task;
        synchronized (tasks) {
            task = tasks.get(id);
        }
        if (task == null) {
            return;
        }
        if (task.isActive()) {
            cancel(id);
        }
        synchronized (tasks) {
            tasks.remove(id);
        }
        persist();
        notifyChanged();
    }

    @Nullable
    public Task retry(@Nullable String id) {
        Task old = getTask(id);
        if (old == null) {
            return null;
        }
        Task fresh = startTask(old.url, old.userAgent, null, old.mimeType, old.referer,
                old.fileName, old.cookie, old.extraHeaders);
        if (fresh == null) {
            return null;
        }
        if (fresh != old) {
            synchronized (tasks) {
                tasks.remove(old.id);
            }
            persist();
            notifyChanged();
        }
        return fresh;
    }

    public void clearFinished() {
        synchronized (tasks) {
            List<String> remove = new ArrayList<>();
            for (Task task : tasks.values()) {
                if (task.status == STATUS_COMPLETED || task.status == STATUS_FAILED
                        || task.status == STATUS_CANCELED) {
                    remove.add(task.id);
                }
            }
            for (String id : remove) {
                tasks.remove(id);
            }
        }
        persist();
        notifyChanged();
    }

    public void shutdown() {
        for (Task task : getTasks()) {
            if (task.isActive()) {
                cancel(task.id);
            }
        }
        controlPool.shutdownNow();
        ioPool.shutdownNow();
        monitorPool.shutdownNow();
        persistPool.shutdown();
    }

    // ------------------------------------------------------------------
    // Download execution
    // ------------------------------------------------------------------

    private void runTask(@NonNull Task task) {
        synchronized (task) {
            if (task.cancelRequested) {
                task.status = STATUS_CANCELED;
                notifyChanged();
                return;
            }
            task.status = STATUS_RUNNING;
            task.speedBps = 0;
        }
        ensureService();
        notifyChanged();

        File tempDir = new File(appContext.getCacheDir(), "fastdl/" + task.id);
        deleteRecursive(tempDir);
        if (!tempDir.mkdirs() && !tempDir.isDirectory()) {
            fail(task, "Cannot create temporary folder");
            return;
        }

        long[] last = {SystemClock.elapsedRealtime(), 0};
        ScheduledFuture<?> monitor = monitorPool.scheduleAtFixedRate(() -> {
            long now = SystemClock.elapsedRealtime();
            long downloaded = task.downloaded.get();
            long dt = now - last[0];
            if (dt > 0) {
                task.speedBps = Math.max(0, (downloaded - last[1]) * 1000L / dt);
            }
            last[0] = now;
            last[1] = downloaded;
            notifyChanged();
        }, 0, 500, TimeUnit.MILLISECONDS);

        try {
            Probe probe = probe(task);
            task.totalBytes = probe.totalBytes;
            task.finalUrl = probe.finalUrl;
            task.etag = probe.etag;
            task.lastModified = probe.lastModified;
            if (probe.contentDisposition != null
                    && !(task.keepFileName && hasFileExtension(task.fileName))) {
                String probedName = URLUtil.guessFileName(
                        probe.finalUrl != null ? probe.finalUrl : task.url,
                        probe.contentDisposition, probe.mimeType);
                if (probedName != null && !probedName.trim().isEmpty()) {
                    task.fileName = probedName;
                }
            }
            String probeMime = cleanMime(probe.mimeType);
            if (probeMime != null && !"application/octet-stream".equals(probeMime)
                    && (task.mimeType == null || task.mimeType.isEmpty()
                    || task.mimeType.contains("*"))) {
                task.mimeType = probeMime;
            }
            if (!hasEnoughSpace(task.totalBytes)) {
                fail(task, ERROR_STORAGE);
                return;
            }

            boolean useRanges = probe.rangeSupported
                    && probe.totalBytes >= MIN_MULTI_BYTES;
            int connections = 1;
            if (useRanges) {
                connections = (int) Math.min(task.connections,
                        Math.max(1, probe.totalBytes / MIN_PART_BYTES));
                connections = Math.max(1, Math.min(connections, 16));
            }
            task.connections = connections;

            if (connections > 1) {
                try {
                    downloadMulti(task, tempDir, probe.totalBytes, connections);
                } catch (RangeUnsupportedException e) {
                    // The server advertised Range support but ignored it. Restart as one
                    // stream instead of failing (and never merge a 200 body into a part).
                    task.downloaded.set(0);
                    deleteRecursive(tempDir);
                    if (!tempDir.mkdirs() && !tempDir.isDirectory()) {
                        throw new IOException("Cannot create temporary folder");
                    }
                    connections = 1;
                    task.connections = 1;
                    downloadSingle(task, tempDir);
                }
            } else {
                downloadSingle(task, tempDir);
            }
            if (task.cancelRequested) {
                throw new IOException(ERROR_CANCELED);
            }

            File merged = new File(tempDir, "merged");
            mergeParts(task, tempDir, merged, Math.max(1, connections));
            if (task.totalBytes > 0 && merged.length() != task.totalBytes) {
                throw new IOException(ERROR_INCOMPLETE);
            }
            if (task.cancelRequested) {
                throw new IOException(ERROR_CANCELED);
            }
            Uri saved = saveToDownloads(task, merged);
            boolean cancelWon;
            synchronized (task) {
                cancelWon = task.cancelRequested;
                if (!cancelWon) {
                    task.fileUri = saved.toString();
                    task.status = STATUS_COMPLETED;
                    task.finishedAt = System.currentTimeMillis();
                    task.speedBps = 0;
                    if (task.totalBytes > 0) {
                        task.downloaded.set(task.totalBytes);
                    }
                }
            }
            if (cancelWon) {
                deleteSaved(saved);
                throw new IOException(ERROR_CANCELED);
            }
            notifyChanged();
        } catch (Exception e) {
            synchronized (task) {
                if (task.status != STATUS_COMPLETED) {
                    if (task.cancelRequested) {
                        task.status = STATUS_CANCELED;
                        task.error = ERROR_CANCELED;
                    } else {
                        task.status = STATUS_FAILED;
                        task.error = describe(e);
                    }
                }
                task.speedBps = 0;
            }
            if (!task.cancelRequested) {
                Log.w(TAG, "Download failed host=" + hostOf(task.url));
            }
            notifyChanged();
        } finally {
            monitor.cancel(false);
            task.speedBps = 0;
            deleteRecursive(tempDir);
            persist();
            notifyChanged();
        }
    }

    private void fail(@NonNull Task task, @NonNull String message) {
        synchronized (task) {
            if (task.status == STATUS_COMPLETED || task.cancelRequested) {
                return;
            }
            task.status = STATUS_FAILED;
            task.error = message;
            task.speedBps = 0;
        }
        persist();
        notifyChanged();
    }

    private void deleteSaved(@NonNull Uri saved) {
        try {
            if ("file".equalsIgnoreCase(saved.getScheme()) && saved.getPath() != null) {
                //noinspection ResultOfMethodCallIgnored
                new File(saved.getPath()).delete();
            } else {
                appContext.getContentResolver().delete(saved, null, null);
            }
        } catch (Exception ignored) {
        }
    }

    @NonNull
    private Probe probe(@NonNull Task task) throws IOException {
        Request request = baseRequest(task)
                .header("Range", "bytes=0-0")
                .build();
        Call call = http.newCall(request);
        task.calls.add(call);
        try (Response response = call.execute()) {
            if (!response.isSuccessful() && response.code() != 416) {
                throw new IOException("HTTP " + response.code());
            }
            long total = -1;
            String contentRange = response.header("Content-Range");
            if (contentRange != null) {
                int slash = contentRange.lastIndexOf('/');
                if (slash >= 0) {
                    String value = contentRange.substring(slash + 1).trim();
                    if (!"*".equals(value)) {
                        try {
                            total = Long.parseLong(value);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            if (total <= 0 && response.code() == 200) {
                ResponseBody body = response.body();
                if (body != null) {
                    total = body.contentLength();
                }
            }
            String acceptRanges = response.header("Accept-Ranges");
            boolean ranges = response.code() == 206
                    || "bytes".equalsIgnoreCase(acceptRanges);
            String finalUrl = response.request().url().toString();
            return new Probe(total, ranges,
                    isHttpUrl(finalUrl) ? finalUrl : null,
                    response.header("ETag"),
                    response.header("Last-Modified"),
                    response.header("Content-Disposition"),
                    response.header("Content-Type"));
        } finally {
            task.calls.remove(call);
        }
    }

    private void downloadSingle(@NonNull Task task, @NonNull File dir) throws IOException {
        File part = new File(dir, "part_0");
        IOException last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (task.cancelRequested) {
                throw new IOException(ERROR_CANCELED);
            }
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            AtomicLong attemptWritten = new AtomicLong(0);
            try {
                long written = fetchSingle(task, part, attemptWritten);
                if (task.totalBytes > 0 && written != task.totalBytes) {
                    throw new IOException(ERROR_INCOMPLETE);
                }
                return;
            } catch (IOException e) {
                if (task.cancelRequested) {
                    throw e;
                }
                last = e;
                task.adjustDownloaded(-attemptWritten.get());
                sleepBackoff(attempt);
            }
        }
        throw last != null ? last : new IOException("Download failed");
    }

    private long fetchSingle(@NonNull Task task, @NonNull File part,
                             @NonNull AtomicLong attemptWritten) throws IOException {
        Request request = baseRequest(task).build();
        Call call = http.newCall(request);
        task.calls.add(call);
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty response");
            }
            long length = body.contentLength();
            if (task.totalBytes <= 0 && length > 0) {
                task.totalBytes = length;
            } else if (task.totalBytes > 0 && length >= 0 && length != task.totalBytes) {
                throw new IOException(ERROR_INCOMPLETE);
            }
            try (InputStream in = new BufferedInputStream(body.byteStream());
                 OutputStream out = new BufferedOutputStream(
                         new FileOutputStream(part), BUFFER_SIZE)) {
                return copyStream(task, in, out, task.totalBytes, attemptWritten);
            }
        } finally {
            task.calls.remove(call);
        }
    }

    private void downloadMulti(@NonNull Task task, @NonNull File dir,
                               long total, int connections) throws Exception {
        long partSize = total / connections;
        List<Future<?>> futures = new ArrayList<>();
        AtomicBoolean abort = new AtomicBoolean(false);
        for (int i = 0; i < connections; i++) {
            final int index = i;
            final long start = i * partSize;
            final long end = (i == connections - 1) ? total - 1 : (start + partSize - 1);
            final File part = new File(dir, "part_" + index);
            try {
                futures.add(ioPool.submit(() -> {
                    downloadRange(task, start, end, part, abort);
                    return null;
                }));
            } catch (RejectedExecutionException e) {
                abort.set(true);
                awaitParts(futures);
                throw new IOException("Too many downloads");
            }
        }
        try {
            for (Future<?> future : futures) {
                future.get();
            }
        } catch (ExecutionException e) {
            abort.set(true);
            for (Call call : task.calls) {
                try {
                    call.cancel();
                } catch (Exception ignored) {
                }
            }
            for (Future<?> future : futures) {
                future.cancel(true);
            }
            // Every part must be dead before a single-stream fallback reuses the
            // temp dir / progress counter.
            awaitParts(futures);
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException(cause == null ? "Part download failed" : cause.getMessage());
        } catch (InterruptedException e) {
            abort.set(true);
            for (Call call : task.calls) {
                try {
                    call.cancel();
                } catch (Exception ignored) {
                }
            }
            for (Future<?> future : futures) {
                future.cancel(true);
            }
            awaitParts(futures);
            Thread.currentThread().interrupt();
            throw new IOException(ERROR_CANCELED);
        }
    }

    private static void awaitParts(@NonNull List<Future<?>> futures) {
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (Exception ignored) {
                // Part already failed / was canceled: termination is what matters.
            }
        }
    }

    private void downloadRange(@NonNull Task task, long start, long end,
                               @NonNull File part, @NonNull AtomicBoolean abort)
            throws IOException {
        long expected = end - start + 1;
        IOException last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (task.cancelRequested || abort.get()) {
                throw new IOException(ERROR_CANCELED);
            }
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            AtomicLong attemptWritten = new AtomicLong(0);
            try {
                long written = fetchRange(task, start, end, part, attemptWritten);
                if (written != expected) {
                    throw new IOException(ERROR_INCOMPLETE);
                }
                return;
            } catch (RangeUnsupportedException e) {
                task.adjustDownloaded(-attemptWritten.get());
                throw e;
            } catch (IOException e) {
                task.adjustDownloaded(-attemptWritten.get());
                if (task.cancelRequested || abort.get()) {
                    throw e;
                }
                last = e;
                sleepBackoff(attempt);
            }
        }
        throw last != null ? last : new IOException("Part download failed");
    }

    private long fetchRange(@NonNull Task task, long start, long end,
                            @NonNull File part, @NonNull AtomicLong attemptWritten)
            throws IOException {
        Request.Builder requestBuilder = baseRequest(task)
                .header("Range", "bytes=" + start + "-" + end);
        String validator = task.etag != null && !task.etag.isEmpty()
                ? task.etag : task.lastModified;
        if (validator != null && !validator.isEmpty()) {
            requestBuilder.header("If-Range", cleanHeader(validator));
        }
        Request request = requestBuilder.build();
        Call call = http.newCall(request);
        task.calls.add(call);
        try (Response response = call.execute()) {
            // A 200 here means the server ignored the Range header; writing the full body
            // into one part would silently corrupt the merged file.
            if (response.code() != 206) {
                if (response.code() == 200) {
                    throw new RangeUnsupportedException("Range not supported");
                }
                throw new IOException("HTTP " + response.code());
            }
            String contentRange = response.header("Content-Range");
            long rangeStart = parseRangeStart(contentRange);
            if (rangeStart >= 0 && rangeStart != start) {
                throw new IOException("Unexpected range");
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty response");
            }
            long expected = end - start + 1;
            long length = body.contentLength();
            if (length >= 0 && length != expected) {
                throw new IOException(ERROR_INCOMPLETE);
            }
            try (InputStream in = new BufferedInputStream(body.byteStream());
                 OutputStream out = new BufferedOutputStream(
                         new FileOutputStream(part), BUFFER_SIZE)) {
                return copyStream(task, in, out, expected, attemptWritten);
            }
        } finally {
            task.calls.remove(call);
        }
    }

    private long copyStream(@NonNull Task task, @NonNull InputStream in,
                            @NonNull OutputStream out, long expectedBytes,
                            @NonNull AtomicLong attemptWritten) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long written = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (task.cancelRequested) {
                throw new IOException(ERROR_CANCELED);
            }
            if (expectedBytes > 0 && written + read > expectedBytes) {
                throw new IOException(ERROR_INCOMPLETE);
            }
            out.write(buffer, 0, read);
            written += read;
            attemptWritten.addAndGet(read);
            task.downloaded.addAndGet(read);
        }
        out.flush();
        return written;
    }

    private static void sleepBackoff(int attempt) {
        try {
            Thread.sleep(RETRY_BASE_DELAY_MS * (attempt + 1L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void mergeParts(@NonNull Task task, @NonNull File dir, @NonNull File merged,
                            int expectedParts) throws IOException {
        try (OutputStream out = new BufferedOutputStream(
                new FileOutputStream(merged), BUFFER_SIZE)) {
            for (int i = 0; i < expectedParts; i++) {
                File part = new File(dir, "part_" + i);
                if (!part.isFile()) {
                    throw new IOException("Missing part " + i);
                }
                try (InputStream in = new BufferedInputStream(
                        new java.io.FileInputStream(part), BUFFER_SIZE)) {
                    byte[] buffer = new byte[BUFFER_SIZE];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (task.cancelRequested) {
                            throw new IOException(ERROR_CANCELED);
                        }
                        out.write(buffer, 0, read);
                    }
                }
                // Delete each part as soon as it has been merged.
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }
    }

    @NonNull
    private Uri saveToDownloads(@NonNull Task task, @NonNull File source) throws IOException {
        String name = sanitizeFileName(task.fileName);
        task.fileName = name;
        String mime = cleanMime(task.mimeType);
        if (mime == null || mime.contains("*")
                || "application/octet-stream".equals(mime)) {
            mime = guessMime(name);
        }
        task.mimeType = mime;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = null;
            try {
                uri = appContext.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    // A null insert is a real failure, not a reason to silently
                    // hide the file in app-private storage.
                    throw new IOException("Cannot create file in Downloads");
                }
                try (OutputStream out = appContext.getContentResolver()
                        .openOutputStream(uri)) {
                    if (out == null) {
                        throw new IOException("Cannot open Downloads output");
                    }
                    if (copyFile(task, source, out) != source.length()) {
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                }
                if (task.cancelRequested) {
                    throw new IOException(ERROR_CANCELED);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                int updated = appContext.getContentResolver()
                        .update(uri, done, null, null);
                if (updated <= 0) {
                    throw new IOException("Cannot publish file in Downloads");
                }
                return uri;
            } catch (IOException e) {
                if (uri != null) {
                    deleteSaved(uri);
                }
                throw e;
            } catch (Exception e) {
                if (uri != null) {
                    deleteSaved(uri);
                }
                Log.w(TAG, "MediaStore save failed, falling back to app storage");
            }
        }

        File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (dir == null || (!dir.exists() && !dir.mkdirs()) || !dir.canWrite()) {
            dir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        }
        if (dir == null) {
            dir = new File(appContext.getFilesDir(), "downloads");
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create Downloads folder");
        }
        File out = uniqueFile(dir, name);
        try (OutputStream stream = new BufferedOutputStream(
                new FileOutputStream(out), BUFFER_SIZE)) {
            if (copyFile(task, source, stream) != source.length()) {
                throw new IOException(ERROR_INCOMPLETE);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        if (task.cancelRequested) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IOException(ERROR_CANCELED);
        }
        try {
            return FileProvider.getUriForFile(appContext,
                    appContext.getPackageName() + ".fileprovider", out);
        } catch (Exception e) {
            return Uri.fromFile(out);
        }
    }

    private static long copyFile(@NonNull Task task, @NonNull File source,
                                 @NonNull OutputStream out) throws IOException {
        long copied = 0;
        try (InputStream in = new BufferedInputStream(
                new java.io.FileInputStream(source), BUFFER_SIZE)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (task.cancelRequested) {
                    throw new IOException(ERROR_CANCELED);
                }
                out.write(buffer, 0, read);
                copied += read;
            }
        }
        out.flush();
        return copied;
    }

    /** Checks the cache volume (parts + merged copy) and the Downloads volume (final copy). */
    private boolean hasEnoughSpace(long totalBytes) {
        long payload = totalBytes > 0 ? totalBytes : 64L * 1024L * 1024L;
        long cacheNeeded = payload * 2 + STORAGE_HEADROOM;
        long targetNeeded = payload + STORAGE_HEADROOM;
        try {
            StatFs cache = new StatFs(appContext.getCacheDir().getAbsolutePath());
            if (cache.getAvailableBytes() < cacheNeeded) {
                return false;
            }
        } catch (Exception ignored) {
            // Can't measure: let the write fail later instead of blocking the download.
        }
        try {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            File existing = dir;
            while (existing != null && !existing.exists()) {
                existing = existing.getParentFile();
            }
            if (existing != null) {
                StatFs target = new StatFs(existing.getAbsolutePath());
                if (target.getAvailableBytes() < targetNeeded) {
                    return false;
                }
            }
        } catch (Exception ignored) {
            // Same as above.
        }
        return true;
    }

    @NonNull
    private Request.Builder baseRequest(@NonNull Task task) {
        String requestUrl = task.finalUrl != null && isHttpUrl(task.finalUrl)
                ? task.finalUrl : task.url;
        Request.Builder builder = new Request.Builder()
                .url(requestUrl)
                .tag(hostOf(task.url))
                .header("Accept", "*/*")
                .header("Accept-Encoding", "identity");
        if (task.userAgent != null && !task.userAgent.isEmpty()) {
            builder.header("User-Agent", cleanHeader(task.userAgent));
        } else {
            builder.header("User-Agent", "Mozilla/5.0 (Linux; Android 13) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0.0.0 Mobile Safari/537.36");
        }
        if (task.cookie != null && !task.cookie.isEmpty()) {
            builder.header("Cookie", cleanHeader(task.cookie));
        }
        if (task.referer != null && !task.referer.isEmpty()) {
            builder.header("Referer", cleanHeader(task.referer));
        }
        for (Map.Entry<String, String> header : task.extraHeaders.entrySet()) {
            try {
                builder.header(header.getKey(), header.getValue());
            } catch (IllegalArgumentException ignored) {
                // Skip a malformed captured header instead of failing the download.
            }
        }
        if (appContext.getSharedPreferences(BROWSER_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_DNT, false)) {
            builder.header("DNT", "1");
        }
        return builder;
    }

    /** Headers the downloader manages itself and must never replay from a page request. */
    private static final String[] BLOCKED_EXTRA_HEADERS = {
            "accept", "accept-encoding", "connection", "content-length", "content-type",
            "content-disposition", "cookie", "dnt", "host", "if-modified-since",
            "if-none-match", "if-range", "range", "referer", "te", "transfer-encoding",
            "upgrade", "user-agent"
    };

    @NonNull
    private static Map<String, String> sanitizeExtraHeaders(
            @Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null) {
                continue;
            }
            key = key.trim();
            value = cleanHeader(value);
            if (key.isEmpty() || value.isEmpty() || key.length() > 128 || out.size() >= 32) {
                continue;
            }
            boolean validName = true;
            for (int i = 0; i < key.length(); i++) {
                char c = key.charAt(i);
                if (c <= ' ' || c >= 0x7f
                        || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0) {
                    validName = false;
                    break;
                }
            }
            if (!validName) {
                continue;
            }
            String lower = key.toLowerCase(Locale.ROOT);
            boolean blocked = false;
            for (String b : BLOCKED_EXTRA_HEADERS) {
                if (b.equals(lower)) {
                    blocked = true;
                    break;
                }
            }
            if (blocked) {
                continue;
            }
            Iterator<Map.Entry<String, String>> it = out.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getKey().equalsIgnoreCase(key)) {
                    it.remove();
                }
            }
            out.put(key, value);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Persistence / notifications
    // ------------------------------------------------------------------

    private void loadTasks() {
        String raw = prefs.getString(KEY_TASKS, null);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        try {
            JSONArray array = new JSONArray(raw);
            synchronized (tasks) {
                for (int i = 0; i < array.length() && tasks.size() < MAX_TASKS; i++) {
                    JSONObject object = array.optJSONObject(i);
                    if (object == null) {
                        continue;
                    }
                    Task task = Task.fromJson(object);
                    if (task.url != null && !task.url.isEmpty()) {
                        tasks.put(task.id, task);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not restore download history", e);
        }
    }

    private void persist() {
        JSONArray array = new JSONArray();
        synchronized (tasks) {
            for (Task task : tasks.values()) {
                array.put(task.toJson());
            }
        }
        final String raw = array.toString();
        try {
            // Serialized writes: an older snapshot can never overwrite a newer one.
            persistPool.execute(() -> prefs.edit().putString(KEY_TASKS, raw).apply());
        } catch (RejectedExecutionException ignored) {
            prefs.edit().putString(KEY_TASKS, raw).apply();
        }
    }

    private void pruneLocked() {
        if (tasks.size() < MAX_TASKS) {
            return;
        }
        List<Task> finished = new ArrayList<>();
        for (Task task : tasks.values()) {
            if (!task.isActive()) {
                finished.add(task);
            }
        }
        Collections.sort(finished, (a, b) -> Long.compare(a.createdAt, b.createdAt));
        while (tasks.size() >= MAX_TASKS && !finished.isEmpty()) {
            tasks.remove(finished.remove(0).id);
        }
    }

    private void ensureService() {
        lastServiceEnsureAt = SystemClock.elapsedRealtime();
        try {
            Intent intent = new Intent(appContext, DownloadService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent);
            } else {
                appContext.startService(intent);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not start download service", e);
        }
    }

    private void notifyChanged() {
        if (!notifyPending.compareAndSet(false, true)) {
            return;
        }
        mainHandler.post(() -> {
            notifyPending.set(false);
            // If the foreground service died (or never started), retry it while
            // work is active, throttled so progress ticks don't spam starts.
            if (getActiveCount() > 0
                    && SystemClock.elapsedRealtime() - lastServiceEnsureAt > 15000) {
                ensureService();
            }
            for (Listener listener : listeners) {
                try {
                    listener.onDownloadsChanged();
                } catch (Exception ignored) {
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static boolean isHttpUrl(@Nullable String url) {
        if (url == null || url.isEmpty() || url.length() > 8192) {
            return false;
        }
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= ' ' || c == 0x7F) {
                return false;
            }
        }
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && host != null && !host.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    @NonNull
    private static String hostOf(@Nullable String url) {
        if (url == null) {
            return "";
        }
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /** Header values must never carry CR/LF (request splitting / OkHttp crash). */
    @NonNull
    private static String cleanHeader(@NonNull String value) {
        return value.replace("\r", "").replace("\n", "").trim();
    }

    /** Strips parameters: "video/mp4; codecs=..." -> "video/mp4". */
    @Nullable
    private static String cleanMime(@Nullable String mime) {
        if (mime == null) {
            return null;
        }
        int semi = mime.indexOf(';');
        String cleaned = (semi >= 0 ? mime.substring(0, semi) : mime)
                .trim().toLowerCase(Locale.ROOT);
        return cleaned.isEmpty() ? null : cleaned;
    }

    /** Returns the first byte offset of a "bytes START-END/TOTAL" header, or -1. */
    private static long parseRangeStart(@Nullable String contentRange) {
        if (contentRange == null) {
            return -1;
        }
        int space = contentRange.indexOf(' ');
        int dash = contentRange.indexOf('-', space + 1);
        if (space < 0 || dash < 0) {
            return -1;
        }
        try {
            return Long.parseLong(contentRange.substring(space + 1, dash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @NonNull
    private static String describe(@NonNull Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            return "Download failed";
        }
        // Exception text can embed the full (signed) URL; keep it out of UI/logs.
        return message.replaceAll("https?://\\S+", "(link)");
    }

    private static boolean hasFileExtension(@Nullable String name) {
        if (name == null) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 && dot < name.length() - 1 && name.length() - dot <= 17;
    }

    @NonNull
    private static String sanitizeFileName(@Nullable String input) {
        String name = input == null ? "download" : input.trim();
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || "\\/:*?\"<>|".indexOf(c) >= 0) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        name = sb.toString();
        // Trailing dots/spaces are stripped by some filesystems; leading dots
        // would make the file hidden.
        while (!name.isEmpty() && (name.endsWith(".") || name.endsWith(" "))) {
            name = name.substring(0, name.length() - 1);
        }
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.isEmpty()) {
            name = "download";
        }
        return truncateUtf8(name, 200);
    }

    /** Byte-aware truncation (filesystems cap name bytes, not chars), keeping a
     *  short extension intact and never splitting a UTF-8 sequence. */
    @NonNull
    private static String truncateUtf8(@NonNull String name, int maxBytes) {
        if (name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= maxBytes) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 && name.length() - dot <= 16
                ? name.substring(dot) : "";
        String base = extension.isEmpty() ? name : name.substring(0, dot);
        int budget = maxBytes
                - extension.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (int i = 0; i < base.length(); ) {
            int cp = base.codePointAt(i);
            int bytes = new String(Character.toChars(cp))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (used + bytes > budget) {
                break;
            }
            out.appendCodePoint(cp);
            used += bytes;
            i += Character.charCount(cp);
        }
        String result = out.toString();
        while (!result.isEmpty() && (result.endsWith(".") || result.endsWith(" "))) {
            result = result.substring(0, result.length() - 1);
        }
        return (result.isEmpty() ? "download" : result) + extension;
    }

    /** Atomically claims a free name via createNewFile (no check-then-create race). */
    @NonNull
    private static File uniqueFile(@NonNull File dir, @NonNull String name)
            throws IOException {
        File file = new File(dir, name);
        if (file.createNewFile()) {
            return file;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            File candidate = new File(dir, truncateUtf8(
                    base + " (" + i + ")" + extension, 200));
            if (candidate.createNewFile()) {
                return candidate;
            }
        }
        File fallback = new File(dir, truncateUtf8(
                base + "-" + System.currentTimeMillis() + extension, 200));
        if (!fallback.createNewFile() && !fallback.isFile()) {
            throw new IOException("Cannot create file in Downloads");
        }
        return fallback;
    }

    @NonNull
    private static String guessMime(@NonNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) {
            return "video/mp4";
        }
        if (lower.endsWith(".webm")) {
            return "video/webm";
        }
        if (lower.endsWith(".mkv")) {
            return "video/x-matroska";
        }
        if (lower.endsWith(".mov")) {
            return "video/quicktime";
        }
        if (lower.endsWith(".flv")) {
            return "video/x-flv";
        }
        if (lower.endsWith(".m3u8") || lower.endsWith(".m3u")) {
            return "application/vnd.apple.mpegurl";
        }
        if (lower.endsWith(".mpd")) {
            return "application/dash+xml";
        }
        if (lower.endsWith(".ts")) {
            return "video/mp2t";
        }
        if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lower.endsWith(".m4a")) {
            return "audio/mp4";
        }
        if (lower.endsWith(".aac")) {
            return "audio/aac";
        }
        if (lower.endsWith(".ogg") || lower.endsWith(".oga")) {
            return "audio/ogg";
        }
        if (lower.endsWith(".wav")) {
            return "audio/wav";
        }
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lower.endsWith(".apk")) {
            return "application/vnd.android.package-archive";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".zip")) {
            return "application/zip";
        }
        if (lower.endsWith(".txt")) {
            return "text/plain";
        }
        return "application/octet-stream";
    }

    private static void deleteRecursive(@Nullable File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static final class Probe {
        final long totalBytes;
        final boolean rangeSupported;
        @Nullable final String finalUrl;
        @Nullable final String etag;
        @Nullable final String lastModified;
        @Nullable final String contentDisposition;
        @Nullable final String mimeType;

        Probe(long totalBytes, boolean rangeSupported, @Nullable String finalUrl,
              @Nullable String etag, @Nullable String lastModified,
              @Nullable String contentDisposition, @Nullable String mimeType) {
            this.totalBytes = totalBytes;
            this.rangeSupported = rangeSupported;
            this.finalUrl = finalUrl;
            this.etag = etag;
            this.lastModified = lastModified;
            this.contentDisposition = contentDisposition;
            this.mimeType = mimeType;
        }
    }

    /** Signals that a server ignored a Range request (answered 200 instead of 206). */
    private static final class RangeUnsupportedException extends IOException {
        RangeUnsupportedException(String message) {
            super(message);
        }
    }
}
