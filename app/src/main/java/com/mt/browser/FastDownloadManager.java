package com.mt.browser;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    private static final String KEY_WIFI_ONLY = "wifi_only";
    /**
     * Ids of tasks paused only because Wi-Fi-only is on and the current network
     * is metered. Kept in prefs (not the task table) so the pause reason
     * survives process death without a schema change; a paused task whose id is
     * absent here was paused by the user and must never auto-resume.
     */
    private static final String KEY_WIFI_WAITING_IDS = "wifi_waiting_ids";
    private static final String BROWSER_PREFS = "browser_settings";
    private static final String KEY_DNT = "dnt";
    private static final String WORK_ROOT = "fastdl_work";

    public static final int STATUS_QUEUED = 0;
    public static final int STATUS_RUNNING = 1;
    public static final int STATUS_PAUSED = 2;
    public static final int STATUS_COMPLETED = 3;
    public static final int STATUS_FAILED = 4;
    public static final int STATUS_CANCELED = 5;

    /** Why a task is {@link #STATUS_PAUSED}. */
    public static final int PAUSE_NONE = 0;
    /** Paused by the user (per-task or pause all); never auto-resumes. */
    public static final int PAUSE_USER = 1;
    /** Held by Wi-Fi-only on a metered network; auto-resumes on unmetered Wi-Fi. */
    public static final int PAUSE_WIFI = 2;
    /** Held by the download schedule until its start window. */
    public static final int PAUSE_SCHEDULED = 3;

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
        public volatile boolean pauseRequested;
        /** One of the {@code PAUSE_*} constants; meaningful while paused. */
        public volatile int pauseReason = PAUSE_NONE;
        /** Next scheduled start time while PAUSE_SCHEDULED, else 0. */
        public volatile long scheduledAt;
        /** Final URL after probe redirects; parts are fetched from here. */
        public volatile String finalUrl;
        public volatile String etag;
        public volatile String lastModified;
        /**
         * Number of part files currently owned by this task (1 = single stream,
         * 2..16 = parallel ranges). Persisted so a process restart resumes the same
         * fixed part boundaries instead of rewriting the stored partial bytes.
         */
        public volatile int partsCount;
        /** Caller supplied a display name with its own extension; keep it if possible. */
        volatile boolean keepFileName;
        /**
         * Whether an empty in-memory cookie may be filled from the default profile's
         * CookieManager on retry/resume. Disabled for downloads started from private
         * tabs or with an explicitly captured cookie, so normal-profile cookies can
         * never leak into them after a pause or process restart.
         */
        volatile boolean allowGlobalCookieFallback = true;
        /** Bumped on pause/cancel/resume/retry so stale worker threads can't touch state. */
        volatile int runToken;
        /** True while a worker owns the on-disk files. Guarded by synchronized(task). */
        boolean workerRunning;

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

        /** True when the task is waiting for / using the network right now. */
        public boolean isRunningOrQueued() {
            int s = status;
            return s == STATUS_QUEUED || s == STATUS_RUNNING;
        }

        public boolean isPaused() {
            return status == STATUS_PAUSED;
        }

        /** True when Wi-Fi-only is holding this task for an unmetered network. */
        public boolean isWaitingForWifi() {
            return status == STATUS_PAUSED && pauseReason == PAUSE_WIFI;
        }

        public boolean isScheduled() {
            return status == STATUS_PAUSED && pauseReason == PAUSE_SCHEDULED;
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
                // Cookie and extraHeaders stay in memory only (never persisted); they
                // are re-fetched on resume/retry after a process restart.
                o.put("referer", referer == null ? "" : referer);
                o.put("finalUrl", finalUrl == null ? "" : finalUrl);
                o.put("etag", etag == null ? "" : etag);
                o.put("lastModified", lastModified == null ? "" : lastModified);
                o.put("fileUri", fileUri == null ? "" : fileUri);
                o.put("error", error == null ? "" : error);
                o.put("totalBytes", totalBytes);
                o.put("downloaded", downloaded.get());
                o.put("createdAt", createdAt);
                o.put("finishedAt", finishedAt);
                o.put("status", status);
                o.put("connections", connections);
                o.put("partsCount", partsCount);
                o.put("keepFileName", keepFileName);
                o.put("cookieFallback", allowGlobalCookieFallback);
                o.put("pauseReason", pauseReason);
                o.put("scheduledAt", scheduledAt);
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
            String restoredFinal = emptyToNull(o.optString("finalUrl", ""));
            t.finalUrl = restoredFinal != null && isHttpUrl(restoredFinal)
                    ? restoredFinal : null;
            t.etag = emptyToNull(o.optString("etag", ""));
            t.lastModified = emptyToNull(o.optString("lastModified", ""));
            t.keepFileName = o.optBoolean("keepFileName", false);
            t.allowGlobalCookieFallback = o.optBoolean("cookieFallback", true);
            t.partsCount = Math.max(0, Math.min(16, o.optInt("partsCount", 0)));
            t.fileUri = emptyToNull(o.optString("fileUri", ""));
            t.error = emptyToNull(o.optString("error", ""));
            t.totalBytes = o.optLong("totalBytes", -1);
            t.downloaded.set(o.optLong("downloaded", 0));
            t.createdAt = o.optLong("createdAt", System.currentTimeMillis());
            t.finishedAt = o.optLong("finishedAt", 0);
            int restoredStatus = o.optInt("status", STATUS_FAILED);
            // Unfinished work survives a process restart: partial part files stay
            // on disk, so running/queued tasks are auto-resumed and paused tasks
            // stay paused for the user to resume. A finished/canceled status is kept.
            if (restoredStatus == STATUS_QUEUED || restoredStatus == STATUS_RUNNING) {
                t.status = STATUS_QUEUED;
                t.speedBps = 0;
            } else if (restoredStatus == STATUS_PAUSED) {
                t.status = STATUS_PAUSED;
                t.speedBps = 0;
                int reason = o.optInt("pauseReason", PAUSE_USER);
                t.pauseReason = reason == PAUSE_WIFI || reason == PAUSE_SCHEDULED
                        ? reason : PAUSE_USER;
                t.scheduledAt = o.optLong("scheduledAt", 0L);
            } else {
                t.status = restoredStatus;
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
    private final DownloadStore store;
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
    private volatile long lastServiceEnsureAt = 0;
    private volatile boolean wifiOnly;
    private final SmartDownload.TokenBucket speedBucket = new SmartDownload.TokenBucket();
    private final Object wifiWaitingLock = new Object();
    private ConnectivityManager.NetworkCallback networkCallback;
    private final Runnable networkEvaluateRunnable = this::evaluateNetworkForWifiOnly;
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
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false);
        speedBucket.setRate(prefs.getLong("speed_limit_bps", 0L));
        store = new DownloadStore(appContext);
        loadTasks();
        applyPersistedWifiWaiting();
        reconcileWorkState();
        cleanupStaleWorkDirs();
        // Publish the singleton first, then re-schedule queued/running tasks that
        // survived a process restart (user-paused tasks stay paused, failed tasks
        // keep their part files for Retry, Wi-Fi-held tasks follow Wi-Fi-only).
        registerNetworkCallback();
        mainHandler.post(this::resumeRecoveredTasks);
        if (isScheduleEnabled()) {
            armScheduleAlarm();
        }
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

    // ------------------------------------------------------------------
    // Wi-Fi-only
    // ------------------------------------------------------------------

    public boolean isWifiOnly() {
        return wifiOnly;
    }

    /**
     * Turns Wi-Fi-only on or off (persisted, default off). Turning it on while
     * on a metered network immediately holds every queued/running download as
     * waiting-for-Wi-Fi; turning it off resumes exactly those held downloads
     * (user-paused downloads stay paused either way).
     *
     * @return downloads held (turning on) or resumed (turning off)
     */
    public int setWifiOnly(boolean enabled) {
        wifiOnly = enabled;
        prefs.edit().putBoolean(KEY_WIFI_ONLY, enabled).apply();
        int affected;
        if (enabled) {
            affected = shouldWaitForWifi() ? pauseActiveInternal(PAUSE_WIFI) : 0;
        } else {
            affected = resumeWifiWaiting();
        }
        notifyChanged();
        return affected;
    }


    // ---- Smart download settings ----
    public boolean isFolderByType() { return prefs.getBoolean("folder_by_type", false); }
    public void setFolderByType(boolean v) {
        prefs.edit().putBoolean("folder_by_type", v).apply(); notifyChanged();
    }
    public long speedLimitBps() { return prefs.getLong("speed_limit_bps", 0L); }
    public void setSpeedLimitBps(long bps) {
        prefs.edit().putLong("speed_limit_bps", Math.max(0L, bps)).apply();
        speedBucket.setRate(bps);
        notifyChanged();
    }
    public boolean isScheduleEnabled() { return prefs.getBoolean("schedule_enabled", false); }
    public int scheduleStartHour() { return prefs.getInt("schedule_start_hour", 2); }
    public int scheduleStartMinute() { return prefs.getInt("schedule_start_minute", 0); }
    public int scheduleEndHour() { return prefs.getInt("schedule_end_hour", -1); }
    public int scheduleEndMinute() { return prefs.getInt("schedule_end_minute", 0); }
    public void setSchedule(boolean enabled, int startHour, int startMinute,
                            int endHour, int endMinute) {
        prefs.edit().putBoolean("schedule_enabled", enabled)
                .putInt("schedule_start_hour", startHour)
                .putInt("schedule_start_minute", startMinute)
                .putInt("schedule_end_hour", endHour)
                .putInt("schedule_end_minute", endMinute).apply();
        if (enabled) {
            armScheduleAlarm();
            // Hold active downloads outside the window.
            if (!isInScheduleWindow()) {
                pauseActiveInternal(PAUSE_SCHEDULED);
            }
        } else {
            resumeScheduled();
        }
        notifyChanged();
    }
    public boolean isInScheduleWindow() {
        return !isScheduleEnabled() || SmartDownload.inWindow(System.currentTimeMillis(),
                scheduleStartHour(), scheduleStartMinute(),
                scheduleEndHour(), scheduleEndMinute());
    }
    public long nextScheduleStart() {
        return SmartDownload.nextStart(System.currentTimeMillis(),
                scheduleStartHour(), scheduleStartMinute());
    }
    void armScheduleAlarm() {
        try {
            android.app.AlarmManager alarms = (android.app.AlarmManager)
                    appContext.getSystemService(Context.ALARM_SERVICE);
            if (alarms == null) return;
            android.content.Intent intent = new android.content.Intent(
                    appContext, DownloadScheduleReceiver.class);
            android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(
                    appContext, 42, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_IMMUTABLE);
            long at = nextScheduleStart();
            // Inexact: no exact-alarm permission nag; in-app resume also checks.
            alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending);
        } catch (Exception e) {
            Log.w(TAG, "Could not arm download schedule", e);
        }
    }
    /** Called by the schedule/boot receiver and on manager start. */
    public void onScheduleAlarm() {
        if (!isScheduleEnabled()) return;
        if (isInScheduleWindow()) {
            resumeScheduled();
        }
        armScheduleAlarm();
    }
    private int resumeScheduled() {
        int resumed = 0;
        for (Task task : new ArrayList<>(tasks.values())) {
            if (task.isScheduled()) {
                task.scheduledAt = 0;
                if (enqueueRun(task)) resumed++;
            }
        }
        return resumed;
    }

    /**
     * True when the current network may be used under Wi-Fi-only: unmetered
     * Wi-Fi, ethernet or VPN (a metered hotspot reports metered and is held).
     * No network at all is not allowed, so downloads wait instead of failing.
     */
    public boolean isWifiOnlySatisfied() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true; // cannot tell: never brick downloads on a lookup failure
            }
            Network network = cm.getActiveNetwork();
            if (network == null) {
                return false;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
                return false;
            }
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Exception e) {
            Log.w(TAG, "Could not read network state", e);
            return true;
        }
    }

    /** True when Wi-Fi-only currently forbids starting/resuming a download. */
    public boolean shouldWaitForWifi() {
        return wifiOnly && !isWifiOnlySatisfied();
    }

    public boolean isWaitingForWifi(@Nullable String id) {
        Task task = getTask(id);
        return task != null && task.isWaitingForWifi();
    }

    public int getWaitingForWifiCount() {
        int count = 0;
        for (Task task : getTasks()) {
            if (task.isWaitingForWifi()) {
                count++;
            }
        }
        return count;
    }

    /**
     * One manager-level default-network callback for the singleton's lifetime.
     * Events are debounced on the main handler so a Wi-Fi/mobile handover does
     * not thrash pause/resume; evaluation itself is idempotent.
     */
    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || networkCallback != null) {
                return;
            }
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    scheduleNetworkEvaluate();
                }

                @Override
                public void onLost(@NonNull Network network) {
                    scheduleNetworkEvaluate();
                }

                @Override
                public void onCapabilitiesChanged(@NonNull Network network,
                                                  @NonNull NetworkCapabilities caps) {
                    scheduleNetworkEvaluate();
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            networkCallback = null;
            Log.w(TAG, "Could not watch network changes", e);
        }
    }

    private void scheduleNetworkEvaluate() {
        if (!wifiOnly) {
            return;
        }
        mainHandler.removeCallbacks(networkEvaluateRunnable);
        mainHandler.postDelayed(networkEvaluateRunnable, 500);
    }

    /** Holds active downloads on metered networks; resumes held ones on Wi-Fi. */
    private void evaluateNetworkForWifiOnly() {
        if (!wifiOnly) {
            return;
        }
        if (isWifiOnlySatisfied()) {
            resumeWifiWaiting();
        } else {
            pauseActiveInternal(PAUSE_WIFI);
        }
    }

    /** Resumes only Wi-Fi-held downloads; user-paused ones are untouched. */
    private int resumeWifiWaiting() {
        List<String> ids = new ArrayList<>();
        for (Task task : getTasks()) {
            if (task.isWaitingForWifi()) {
                ids.add(task.id);
            }
        }
        int resumed = 0;
        for (String id : ids) {
            if (resume(id)) {
                resumed++;
            }
        }
        return resumed;
    }

    /** Restores pause reasons from the persisted waiting set after a restart. */
    private void applyPersistedWifiWaiting() {
        Set<String> waiting = readWifiWaitingIds();
        Set<String> kept = new HashSet<>();
        for (Task task : getTasks()) {
            synchronized (task) {
                if (task.status == STATUS_PAUSED && waiting.contains(task.id)) {
                    task.pauseReason = PAUSE_WIFI;
                    kept.add(task.id);
                } else if (task.status == STATUS_PAUSED) {
                    task.pauseReason = PAUSE_USER;
                }
            }
        }
        if (!kept.equals(waiting)) {
            writeWifiWaitingIds(kept);
        }
    }

    @NonNull
    private Set<String> readWifiWaitingIds() {
        synchronized (wifiWaitingLock) {
            Set<String> stored = prefs.getStringSet(KEY_WIFI_WAITING_IDS, null);
            return stored == null ? new HashSet<>() : new HashSet<>(stored);
        }
    }

    private void writeWifiWaitingIds(@NonNull Set<String> ids) {
        synchronized (wifiWaitingLock) {
            // commit(): the reason must be durable before a process death can
            // turn a Wi-Fi-held download into an auto-resuming one, or the reverse.
            prefs.edit().putStringSet(KEY_WIFI_WAITING_IDS, new HashSet<>(ids)).commit();
        }
    }

    /** Adds/removes one id in the persisted waiting set, writing only on change. */
    private void setWifiWaitingPersisted(@NonNull String id, boolean waiting) {
        synchronized (wifiWaitingLock) {
            Set<String> ids = readWifiWaitingIds();
            boolean changed = waiting ? ids.add(id) : ids.remove(id);
            if (changed) {
                writeWifiWaitingIds(ids);
            }
        }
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

    /** Number of downloads that need the foreground service right now (queued/running). */
    public int getActiveCount() {
        int count = 0;
        for (Task task : getTasks()) {
            if (task.isRunningOrQueued()) {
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
     * duplicate (a common double-tap / double onDownloadStart case). A paused task for
     * that URL is resumed.
     */
    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                null, null, null, true);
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
        // Callers of this overload have already resolved the cookie from the
        // originating tab's profile. Never fall back to the default CookieManager.
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                forcedName, forcedCookie, extraHeaders, false);
    }

    /**
     * Full-control variant. When {@code allowGlobalCookieFallback} is false, an empty
     * cookie is never filled from the default profile's CookieManager (not even after
     * a process restart), so private-profile credentials cannot leak into the task.
     */
    @Nullable
    public Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer, @Nullable Map<String, String> extraHeaders,
                              @Nullable String forcedName, @Nullable String forcedCookie,
                              boolean allowGlobalCookieFallback) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                forcedName, forcedCookie, extraHeaders, allowGlobalCookieFallback);
    }

    @Nullable
    private Task startTask(@NonNull String url, @Nullable String userAgent,
                           @Nullable String contentDisposition, @Nullable String mimeType,
                           @Nullable String referer, @Nullable String forcedName,
                           @Nullable String forcedCookie,
                           @Nullable Map<String, String> extraHeaders,
                           boolean allowGlobalCookieLookup) {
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
            if (allowGlobalCookieLookup) {
                try {
                    cookie = CookieManager.getInstance().getCookie(url);
                } catch (Exception ignored) {
                    // CookieManager may not be initialised yet.
                }
            } else {
                cookie = "";
            }
        }

        Task task = new Task(UUID.randomUUID().toString(), url, fileName,
                mimeType, userAgent, cookie, referer, getConnections());
        task.keepFileName = forcedName != null && !forcedName.trim().isEmpty();
        task.allowGlobalCookieFallback = allowGlobalCookieLookup;
        task.extraHeaders.putAll(sanitizeExtraHeaders(extraHeaders));

        Task duplicate = null;
        synchronized (tasks) {
            for (Task active : tasks.values()) {
                if (active.isActive() && url.equals(active.url)) {
                    duplicate = active;
                    break;
                }
            }
            if (duplicate == null) {
                pruneLocked();
                tasks.put(task.id, task);
            }
        }
        if (duplicate != null) {
            if (duplicate.status == STATUS_PAUSED) {
                // Re-requesting a paused URL (e.g. tapping the media download button
                // again) resumes the saved partial download.
                resume(duplicate.id);
            }
            return duplicate;
        }
        enqueueRun(task);
        return task;
    }

    /**
     * Pauses a queued/running download. Active network calls are cancelled and the
     * partial part files remain on disk, so {@link #resume(String)} continues from
     * the exact byte already stored.
     *
     * @return true when the task was queued/running and is now paused
     */
    public boolean pause(@Nullable String id) {
        Task task = getTask(id);
        if (task == null) {
            return false;
        }
        List<Call> calls;
        synchronized (task) {
            if (task.status == STATUS_PAUSED && task.pauseReason == PAUSE_WIFI) {
                // Explicit user pause of a Wi-Fi-held download: it must no
                // longer auto-resume when Wi-Fi returns.
                task.pauseReason = PAUSE_USER;
                saveTask(task);
                setWifiWaitingPersisted(task.id, false);
                notifyChanged();
                return true;
            }
            if (task.status != STATUS_QUEUED && task.status != STATUS_RUNNING) {
                return false;
            }
            task.runToken++;
            task.pauseRequested = true;
            task.cancelRequested = false;
            task.status = STATUS_PAUSED;
            task.pauseReason = PAUSE_USER;
            task.error = null;
            task.speedBps = 0;
            saveTask(task);
            calls = new ArrayList<>(task.calls);
        }
        cancelCalls(calls);
        notifyChanged();
        return true;
    }

    /**
     * Resumes a paused download from the partial data kept on disk.
     *
     * @return true when the download actually queued; false when Wi-Fi-only is
     *         holding it (it stays paused as waiting-for-Wi-Fi and resumes by
     *         itself on an unmetered network) or it was not paused
     */
    public boolean resume(@Nullable String id) {
        Task task = getTask(id);
        if (task == null) {
            return false;
        }
        synchronized (task) {
            if (task.status != STATUS_PAUSED) {
                return false;
            }
        }
        return enqueueRun(task);
    }

    /**
     * Pauses every queued/running download as a user pause, and converts any
     * Wi-Fi-held downloads to user-paused so they do not auto-resume later.
     * System DownloadManager items are not owned here and are unaffected.
     *
     * @return how many queued/running downloads were paused
     */
    public int pauseAll() {
        return pauseActiveInternal(PAUSE_USER);
    }

    /**
     * Resumes every paused download. Under Wi-Fi-only on a metered network
     * nothing starts: the downloads become waiting-for-Wi-Fi instead.
     *
     * @return how many downloads actually queued
     */
    public int resumeAll() {
        List<String> ids = new ArrayList<>();
        for (Task task : getTasks()) {
            if (task.status == STATUS_PAUSED) {
                ids.add(task.id);
            }
        }
        int resumed = 0;
        for (String id : ids) {
            if (resume(id)) {
                resumed++;
            }
        }
        return resumed;
    }

    /**
     * Pauses all queued/running downloads with one persist/notify. With
     * {@link #PAUSE_USER} it also converts Wi-Fi-held downloads to user-paused;
     * with {@link #PAUSE_WIFI} user-paused downloads are left exactly as they are.
     */
    private int pauseActiveInternal(int reason) {
        List<Call> calls = new ArrayList<>();
        Set<String> waitingIds = readWifiWaitingIds();
        boolean waitingChanged = false;
        int paused = 0;
        boolean changed = false;
        for (Task task : getTasks()) {
            synchronized (task) {
                if (task.isRunningOrQueued()) {
                    task.runToken++;
                    task.pauseRequested = true;
                    task.cancelRequested = false;
                    task.status = STATUS_PAUSED;
                    task.pauseReason = reason;
                    task.error = null;
                    task.speedBps = 0;
                    saveTask(task);
                    calls.addAll(task.calls);
                    paused++;
                    changed = true;
                    if (reason == PAUSE_WIFI) {
                        waitingChanged |= waitingIds.add(task.id);
                    } else {
                        waitingChanged |= waitingIds.remove(task.id);
                    }
                } else if (reason == PAUSE_USER && task.isWaitingForWifi()) {
                    task.pauseReason = PAUSE_USER;
                    saveTask(task);
                    waitingChanged |= waitingIds.remove(task.id);
                    changed = true;
                }
            }
        }
        if (waitingChanged) {
            writeWifiWaitingIds(waitingIds);
        }
        cancelCalls(calls);
        if (changed) {
            notifyChanged();
        }
        return paused;
    }

    public void cancel(@Nullable String id) {
        Task task = getTask(id);
        if (task == null) {
            return;
        }
        List<Call> calls;
        synchronized (task) {
            if (task.status == STATUS_COMPLETED) {
                return;
            }
            task.runToken++;
            task.cancelRequested = true;
            task.pauseRequested = false;
            task.status = STATUS_CANCELED;
            task.pauseReason = PAUSE_NONE;
            task.error = ERROR_CANCELED;
            task.speedBps = 0;
            task.partsCount = 0;
            saveTask(task);
            calls = new ArrayList<>(task.calls);
        }
        setWifiWaitingPersisted(task.id, false);
        cancelCalls(calls);
        // Safe even while a worker is unwinding: the worker sees the bumped token,
        // stops touching state, and its finally block cleans the directory again.
        deleteWorkDir(task);
        notifyChanged();
    }

    /** Cancels every active task with a single persist/notify (service action). */
    public void cancelAll() {
        List<Task> active = new ArrayList<>();
        List<Call> calls = new ArrayList<>();
        for (Task task : getTasks()) {
            synchronized (task) {
                if (task.isActive()) {
                    task.runToken++;
                    task.cancelRequested = true;
                    task.pauseRequested = false;
                    task.status = STATUS_CANCELED;
                    task.pauseReason = PAUSE_NONE;
                    task.error = ERROR_CANCELED;
                    task.speedBps = 0;
                    task.partsCount = 0;
                    saveTask(task);
                    active.add(task);
                    calls.addAll(task.calls);
                }
            }
        }
        if (!active.isEmpty()) {
            Set<String> waitingIds = readWifiWaitingIds();
            boolean waitingChanged = false;
            for (Task task : active) {
                waitingChanged |= waitingIds.remove(task.id);
            }
            if (waitingChanged) {
                writeWifiWaitingIds(waitingIds);
            }
        }
        cancelCalls(calls);
        for (Task task : active) {
            deleteWorkDir(task);
        }
        if (!active.isEmpty()) {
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
        setWifiWaitingPersisted(id, false);
        deleteWorkDir(task);
        deleteTask(id);
        notifyChanged();
    }

    /**
     * Retries a failed or canceled task. It keeps the same task id and reuses any
     * partial part files left on disk, so the retry continues where it stopped
     * (including after an app process restart).
     */
    @Nullable
    public Task retry(@Nullable String id) {
        Task task = getTask(id);
        if (task == null || !isHttpUrl(task.url)) {
            return null;
        }
        synchronized (task) {
            if (task.status == STATUS_COMPLETED || task.isActive()) {
                return task;
            }
        }
        enqueueRun(task);
        return task;
    }

    public void clearFinished() {
        List<Task> removed = new ArrayList<>();
        synchronized (tasks) {
            List<Task> remove = new ArrayList<>();
            for (Task task : tasks.values()) {
                if (task.status == STATUS_COMPLETED || task.status == STATUS_FAILED
                        || task.status == STATUS_CANCELED) {
                    remove.add(task);
                }
            }
            for (Task task : remove) {
                tasks.remove(task.id);
                removed.add(task);
            }
        }
        if (!removed.isEmpty()) {
            Set<String> waitingIds = readWifiWaitingIds();
            boolean waitingChanged = false;
            for (Task task : removed) {
                waitingChanged |= waitingIds.remove(task.id);
            }
            if (waitingChanged) {
                writeWifiWaitingIds(waitingIds);
            }
        }
        for (Task task : removed) {
            deleteWorkDir(task);
            deleteTask(task.id);
        }
        notifyChanged();
    }

    public void shutdown() {
        mainHandler.removeCallbacks(networkEvaluateRunnable);
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(networkCallback);
                }
            } catch (Exception ignored) {
            }
            networkCallback = null;
        }
        for (Task task : getTasks()) {
            if (task.isActive()) {
                cancel(task.id);
            }
        }
        controlPool.shutdownNow();
        ioPool.shutdownNow();
        monitorPool.shutdownNow();
    }

    // ------------------------------------------------------------------
    // Download execution
    // ------------------------------------------------------------------

    /**
     * Marks {@code task} queued, bumps its run token (invalidating any old worker)
     * and schedules a worker. The worker waits for a still-unwinding previous run
     * of the same task before touching the part files.
     */
    /**
     * @return true when a worker was scheduled; false when Wi-Fi-only held the
     *         task as waiting-for-Wi-Fi instead of starting it on a metered network
     */
    private boolean enqueueRun(@NonNull Task task) {
        if (isScheduleEnabled() && !isInScheduleWindow()
                && task.pauseReason != PAUSE_USER) {
            synchronized (task) {
                task.runToken++;
                task.pauseRequested = true;
                task.cancelRequested = false;
                task.status = STATUS_PAUSED;
                task.pauseReason = PAUSE_SCHEDULED;
                task.scheduledAt = nextScheduleStart();
                task.error = null;
                task.speedBps = 0;
                saveTask(task);
            }
            armScheduleAlarm();
            notifyChanged();
            return false;
        }
        if (shouldWaitForWifi()) {
            synchronized (task) {
                task.runToken++;
                task.pauseRequested = true;
                task.cancelRequested = false;
                task.status = STATUS_PAUSED;
                task.pauseReason = PAUSE_WIFI;
                task.error = null;
                task.speedBps = 0;
                saveTask(task);
            }
            setWifiWaitingPersisted(task.id, true);
            notifyChanged();
            return false;
        }
        final int token;
        synchronized (task) {
            task.cancelRequested = false;
            task.pauseRequested = false;
            task.status = STATUS_QUEUED;
            task.pauseReason = PAUSE_NONE;
            task.error = null;
            task.speedBps = 0;
            task.finishedAt = 0;
            token = ++task.runToken;
            // Persist QUEUED before scheduling so a process death right after a
            // Retry/Resume still auto-resumes instead of reverting to FAILED/PAUSED.
            saveTask(task);
        }
        setWifiWaitingPersisted(task.id, false);
        ensureService();
        notifyChanged();
        try {
            controlPool.execute(() -> awaitWorkerAndRun(task, token));
        } catch (RejectedExecutionException e) {
            fail(task, "Too many downloads");
        }
        return true;
    }

    /** Serializes a new run behind a still-unwinding paused/canceled worker. */
    private void awaitWorkerAndRun(@NonNull Task task, int token) {
        synchronized (task) {
            while (task.workerRunning) {
                if (task.runToken != token) {
                    return;
                }
                try {
                    task.wait(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (task.runToken != token || task.status != STATUS_QUEUED
                    || task.cancelRequested) {
                return;
            }
        }
        runTask(task, token);
    }

    /** True when this worker was paused, canceled or superseded by a newer run. */
    private static boolean isStale(@NonNull Task task, int token) {
        return task.runToken != token || task.cancelRequested || task.pauseRequested;
    }

    private void runTask(@NonNull Task task, int token) {
        boolean heldForWifi = false;
        synchronized (task) {
            if (task.runToken != token || task.status != STATUS_QUEUED
                    || task.cancelRequested) {
                return;
            }
            if (shouldWaitForWifi()) {
                // Network turned metered between enqueue and start (the
                // callback evaluation is debounced): hold instead of running.
                task.pauseRequested = true;
                task.status = STATUS_PAUSED;
                task.pauseReason = PAUSE_WIFI;
                task.speedBps = 0;
                saveTask(task);
                heldForWifi = true;
            } else {
            task.status = STATUS_RUNNING;
            task.speedBps = 0;
            task.error = null;
            task.workerRunning = true;
            saveTask(task);
            }
        }
        if (heldForWifi) {
            setWifiWaitingPersisted(task.id, true);
            notifyChanged();
            return;
        }
        ensureService();
        notifyChanged();

        File tempDir = workDir(task);
        long[] last = {SystemClock.elapsedRealtime(), task.downloaded.get()};
        final long[] lastCheckpoint = {0L};
        ScheduledFuture<?> monitor = monitorPool.scheduleAtFixedRate(() -> {
            long now = SystemClock.elapsedRealtime();
            long downloaded = task.downloaded.get();
            long dt = now - last[0];
            if (dt > 0) {
                task.speedBps = Math.max(0, (downloaded - last[1]) * 1000L / dt);
            }
            last[0] = now;
            last[1] = downloaded;
            if (now - lastCheckpoint[0] >= 2000L) {
                lastCheckpoint[0] = now;
                // Periodic durable progress checkpoint for display after process death;
                // actual resume bytes always come from the part files on disk.
                store.updateProgress(task.id, downloaded);
            }
            notifyChanged();
        }, 0, 500, TimeUnit.MILLISECONDS);

        try {
            if (task.allowGlobalCookieFallback
                    && (task.cookie == null || task.cookie.isEmpty())) {
                // Cookies are never persisted; recover the session cookie for retries
                // and for downloads restored after process death when default-profile
                // cookie lookup was allowed for this task.
                try {
                    String restored = CookieManager.getInstance().getCookie(task.url);
                    if (restored != null && !restored.isEmpty()) {
                        task.cookie = restored;
                    }
                } catch (Exception ignored) {
                }
            }
            if (!tempDir.mkdirs() && !tempDir.isDirectory()) {
                throw new IOException("Cannot create temporary folder");
            }

            Probe probe = probe(task, token);
            if (task.partsCount <= 0 && partBytes(tempDir) > 0) {
                // Backward-compatible recovery: old snapshots may not have persisted
                // partsCount. A lone part_0 is unambiguously a single-stream payload;
                // multi-part layouts always have persisted metadata before downloads.
                int inferred = inferLegacyPartsCount(tempDir, probe.totalBytes);
                if (inferred > 0) {
                    task.partsCount = inferred;
                    task.connections = inferred;
                }
            }
            boolean hadPartial = task.partsCount > 0 && partBytes(tempDir) > 0;
            boolean remoteChanged = false;
            if (hadPartial) {
                // A probe without a usable length/validator cannot prove the remote
                // changed; keep the partial bytes and let Range/If-Range validate.
                if (probe.totalBytes > 0 && task.totalBytes > 0
                        && probe.totalBytes != task.totalBytes) {
                    remoteChanged = true;
                }
                if (validatorChanged(task.etag, probe.etag)
                        || validatorChanged(task.lastModified, probe.lastModified)) {
                    remoteChanged = true;
                }
            }
            if (remoteChanged) {
                // The file on the server was replaced; old partial bytes are unusable.
                resetWorkDir(tempDir, task);
            }

            if (probe.totalBytes > 0 || task.totalBytes <= 0) {
                task.totalBytes = probe.totalBytes;
            }
            if (probe.finalUrl != null) {
                task.finalUrl = probe.finalUrl;
            }
            if (probe.etag != null && !probe.etag.isEmpty()) {
                task.etag = probe.etag;
            }
            if (probe.lastModified != null && !probe.lastModified.isEmpty()) {
                task.lastModified = probe.lastModified;
            }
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
                throw new IOException(ERROR_STORAGE);
            }

            hadPartial = task.partsCount > 0 && partBytes(tempDir) > 0;
            int parts;
            if (hadPartial) {
                parts = task.partsCount;
                if (parts > 1 && !probe.rangeSupported) {
                    // Range support vanished while paused: restart as a single stream.
                    resetWorkDir(tempDir, task);
                    parts = 1;
                }
            } else {
                resetWorkDir(tempDir, task);
                parts = 1;
                if (probe.rangeSupported && probe.totalBytes >= MIN_MULTI_BYTES) {
                    parts = (int) Math.min(task.connections,
                            Math.max(1, probe.totalBytes / MIN_PART_BYTES));
                    parts = Math.max(1, Math.min(parts, 16));
                }
            }
            task.partsCount = parts;
            task.connections = parts;
            pruneExtraParts(tempDir, parts);

            File stagedMerged = new File(tempDir, "merged");
            if (stagedMerged.exists() && (parts == 1
                    || task.totalBytes <= 0 || stagedMerged.length() != task.totalBytes)) {
                deleteQuietly(stagedMerged);
            }
            boolean mergedReady = parts > 1 && stagedMerged.isFile()
                    && task.totalBytes > 0 && stagedMerged.length() == task.totalBytes;
            saveTask(task);

            if (mergedReady) {
                // Interrupted while copying to Downloads: the merged payload is
                // already complete, so resume goes straight to saving it again.
                task.downloaded.set(task.totalBytes);
            } else {
                // Account for the bytes already on disk before continuing.
                task.downloaded.set(clampToTotal(task, partBytes(tempDir)));
                if (parts > 1) {
                    try {
                        downloadMulti(task, token, tempDir, task.totalBytes, parts);
                    } catch (RangeUnsupportedException e) {
                        if (isStale(task, token)) {
                            throw new IOException(ERROR_CANCELED);
                        }
                        // Server ignored Range or the remote file changed. Restart as
                        // one stream instead of merging a full 200 body into a part.
                        resetWorkDir(tempDir, task);
                        task.partsCount = 1;
                        task.connections = 1;
                        task.totalBytes = -1; // single fetch adopts the response length
                        downloadSingle(task, token, tempDir);
                    }
                    if (isStale(task, token)) {
                        throw new IOException(ERROR_CANCELED);
                    }
                } else {
                    downloadSingle(task, token, tempDir);
                    if (isStale(task, token)) {
                        throw new IOException(ERROR_CANCELED);
                    }
                }
            }
            if (task.cancelRequested || isStale(task, token)) {
                throw new IOException(ERROR_CANCELED);
            }

            File merged;
            if (task.partsCount > 1) {
                merged = stagedMerged;
                if (!mergedReady) {
                    deleteQuietly(merged);
                    mergeParts(task, token, tempDir, merged, task.partsCount);
                }
            } else {
                // Single stream: part_0 already is the merged payload (no extra copy).
                merged = new File(tempDir, "part_0");
            }
            if (task.totalBytes > 0 && merged.length() != task.totalBytes) {
                throw new IOException(ERROR_INCOMPLETE);
            }
            if (isStale(task, token) || task.cancelRequested) {
                throw new IOException(ERROR_CANCELED);
            }
            Uri saved = saveToDownloads(task, token, merged);
            boolean abandoned;
            synchronized (task) {
                abandoned = task.runToken != token || task.cancelRequested;
                if (!abandoned) {
                    task.fileUri = saved.toString();
                    task.status = STATUS_COMPLETED;
                    task.pauseReason = PAUSE_NONE;
                    task.finishedAt = System.currentTimeMillis();
                    task.speedBps = 0;
                    if (task.totalBytes > 0) {
                        task.downloaded.set(task.totalBytes);
                    }
                }
            }
            if (abandoned) {
                // Paused/canceled while the final copy was being written: drop the
                // partial target so resume can save cleanly from the staged payload.
                deleteSaved(saved);
                throw new IOException(ERROR_CANCELED);
            }
            notifyChanged();
        } catch (Exception e) {
            synchronized (task) {
                if (task.runToken == token && task.status != STATUS_COMPLETED) {
                    task.pauseReason = PAUSE_NONE;
                    if (task.cancelRequested) {
                        task.status = STATUS_CANCELED;
                        task.error = ERROR_CANCELED;
                        task.partsCount = 0;
                    } else {
                        task.status = STATUS_FAILED;
                        task.error = describe(e);
                    }
                    task.speedBps = 0;
                }
            }
            if (task.runToken == token && !task.cancelRequested) {
                Log.w(TAG, "Download failed host=" + hostOf(task.url));
            }
            notifyChanged();
        } finally {
            monitor.cancel(false);
            synchronized (task) {
                task.workerRunning = false;
                if (task.status == STATUS_PAUSED || task.status == STATUS_FAILED) {
                    // Account only for bytes that actually reached the part files.
                    // Failed tasks keep them too so Retry resumes from the saved bytes.
                    task.downloaded.set(clampToTotal(task, partBytes(workDir(task))));
                    task.speedBps = 0;
                } else if (task.status == STATUS_COMPLETED
                        || task.status == STATUS_CANCELED) {
                    deleteRecursive(workDir(task));
                }
                task.notifyAll();
            }
            saveTask(task);
            notifyChanged();
        }
    }

    private void fail(@NonNull Task task, @NonNull String message) {
        synchronized (task) {
            if (task.status == STATUS_COMPLETED || task.cancelRequested) {
                return;
            }
            task.status = STATUS_FAILED;
            task.pauseReason = PAUSE_NONE;
            task.error = message;
            task.speedBps = 0;
        }
        setWifiWaitingPersisted(task.id, false);
        saveTask(task);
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
    private Probe probe(@NonNull Task task, int token) throws IOException {
        Request request = baseRequest(task)
                .header("Range", "bytes=0-0")
                .build();
        Call call = http.newCall(request);
        task.calls.add(call);
        try {
            if (isStale(task, token)) {
                call.cancel();
                throw new IOException(ERROR_CANCELED);
            }
            try (Response response = call.execute()) {
                if (isStale(task, token)) {
                    throw new IOException(ERROR_CANCELED);
                }
                if (!response.isSuccessful() && response.code() != 416) {
                    throw new IOException("HTTP " + response.code());
                }
                String contentRange = response.header("Content-Range");
                long total = parseRangeTotal(contentRange);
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
            }
        } finally {
            task.calls.remove(call);
        }
    }

    private void downloadSingle(@NonNull Task task, int token, @NonNull File dir)
            throws IOException {
        File part = new File(dir, "part_0");
        IOException last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (isStale(task, token)) {
                throw new IOException(ERROR_CANCELED);
            }
            long existing = part.isFile() ? part.length() : 0;
            if (task.totalBytes > 0 && existing > task.totalBytes) {
                deleteQuietly(part);
                existing = 0;
            }
            task.downloaded.set(existing);
            if (task.totalBytes > 0 && existing == task.totalBytes) {
                return;
            }
            try {
                long size = fetchSingle(task, token, part, existing);
                if (task.totalBytes > 0 && size != task.totalBytes) {
                    throw new IOException(ERROR_INCOMPLETE);
                }
                if (task.totalBytes <= 0) {
                    task.totalBytes = size;
                }
                task.downloaded.set(size);
                return;
            } catch (IOException e) {
                if (isStale(task, token)) {
                    throw e;
                }
                last = e;
                sleepBackoff(attempt);
            }
        }
        throw last != null ? last : new IOException("Download failed");
    }

    /**
     * Fetches/appends the single-stream payload. When {@code existing > 0} a Range
     * request resumes from that byte offset; a 200 response (server ignored Range or
     * the file changed) safely restarts the part from byte zero.
     */
    private long fetchSingle(@NonNull Task task, int token, @NonNull File part,
                             long existing) throws IOException {
        long offset = existing;
        Request.Builder builder = baseRequest(task);
        String validator = firstValidator(task);
        if (offset > 0) {
            builder.header("Range", "bytes=" + offset + "-");
            if (validator != null) {
                builder.header("If-Range", cleanHeader(validator));
            }
        }
        Call call = http.newCall(builder.build());
        task.calls.add(call);
        try {
            if (isStale(task, token)) {
                call.cancel();
                throw new IOException(ERROR_CANCELED);
            }
            try (Response response = call.execute()) {
                if (isStale(task, token)) {
                    throw new IOException(ERROR_CANCELED);
                }
                int code = response.code();
                boolean append = offset > 0 && code == 206;
                if (code == 200) {
                    // Server ignored Range or If-Range matched a changed file: replace
                    // the partial file with the full response body from byte zero.
                    deleteQuietly(part);
                    task.downloaded.set(0);
                    offset = 0;
                    String freshEtag = response.header("ETag");
                    String freshModified = response.header("Last-Modified");
                    task.etag = freshEtag != null && !freshEtag.isEmpty() ? freshEtag : null;
                    task.lastModified = freshModified != null && !freshModified.isEmpty()
                            ? freshModified : null;
                } else if (code == 206) {
                    String contentRange = response.header("Content-Range");
                    long rangeStart = parseRangeStart(contentRange);
                    if (rangeStart >= 0 && rangeStart != offset) {
                        // Cannot safely append: drop the partial and restart cleanly.
                        deleteQuietly(part);
                        task.downloaded.set(0);
                        task.totalBytes = -1;
                        task.etag = null;
                        task.lastModified = null;
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                    long rangeTotal = parseRangeTotal(contentRange);
                    String respEtag = response.header("ETag");
                    String respModified = response.header("Last-Modified");
                    if (validatorChanged(task.etag, respEtag)
                            || validatorChanged(task.lastModified, respModified)) {
                        // Server ignored If-Range and sent bytes from a different
                        // representation: discard the partial file and restart.
                        deleteQuietly(part);
                        task.downloaded.set(0);
                        task.etag = respEtag != null && !respEtag.isEmpty() ? respEtag : null;
                        task.lastModified = respModified != null && !respModified.isEmpty()
                                ? respModified : null;
                        task.totalBytes = rangeTotal > 0 ? rangeTotal : -1;
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                    if (rangeTotal > 0 && task.totalBytes > 0
                            && rangeTotal != task.totalBytes) {
                        // Remote size changed under a resumed request: restart next attempt.
                        deleteQuietly(part);
                        task.downloaded.set(0);
                        task.totalBytes = rangeTotal;
                        task.etag = respEtag != null && !respEtag.isEmpty() ? respEtag : null;
                        task.lastModified = respModified != null && !respModified.isEmpty()
                                ? respModified : null;
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                    if (rangeTotal > 0 && task.totalBytes <= 0) {
                        task.totalBytes = rangeTotal;
                    }
                } else if (code == 416) {
                    long size = part.isFile() ? part.length() : 0;
                    long rangeTotal = parseRangeTotal(response.header("Content-Range"));
                    if (rangeTotal >= 0 && task.totalBytes > 0
                            && rangeTotal != task.totalBytes) {
                        // The partial no longer matches the remote length.
                        deleteQuietly(part);
                        task.downloaded.set(0);
                        task.totalBytes = rangeTotal;
                        task.etag = null;
                        task.lastModified = null;
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                    if (rangeTotal > 0 && size == rangeTotal && task.totalBytes <= 0) {
                        // 416 "bytes */TOTAL" on a chunked/unknown-length payload:
                        // the part already holds the complete representation.
                        task.totalBytes = rangeTotal;
                        return size;
                    }
                    if (task.totalBytes > 0 && size >= task.totalBytes) {
                        return size;
                    }
                    // The partial file no longer matches the remote (e.g. it shrank).
                    // Restart from byte zero on the next attempt with a fresh length.
                    deleteQuietly(part);
                    task.downloaded.set(0);
                    task.totalBytes = -1;
                    task.etag = null;
                    task.lastModified = null;
                    throw new IOException(ERROR_INCOMPLETE);
                } else if (!response.isSuccessful()) {
                    throw new IOException("HTTP " + code);
                }
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response");
                }
                long length = body.contentLength();
                if (code == 200) {
                    // A full representation is authoritative even when chunked
                    // (length == -1); old totals/validators must not leak resumed state.
                    task.totalBytes = length >= 0 ? length : -1;
                    task.etag = response.header("ETag") != null
                            && !response.header("ETag").isEmpty()
                            ? response.header("ETag") : null;
                    task.lastModified = response.header("Last-Modified") != null
                            && !response.header("Last-Modified").isEmpty()
                            ? response.header("Last-Modified") : null;
                } else {
                    long expectedRemaining = task.totalBytes > 0
                            ? task.totalBytes - offset : -1;
                    if (length >= 0 && expectedRemaining > 0
                            && length != expectedRemaining) {
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                }
                long limit = task.totalBytes > 0 ? task.totalBytes - offset : -1;
                try (InputStream in = new BufferedInputStream(body.byteStream());
                     OutputStream out = new BufferedOutputStream(
                             new FileOutputStream(part, append), BUFFER_SIZE)) {
                    copyStream(task, token, in, out, limit);
                }
                return part.length();
            }
        } finally {
            task.calls.remove(call);
        }
    }

    private void downloadMulti(@NonNull Task task, int token, @NonNull File dir,
                               long total, int connections) throws Exception {
        long partSize = total / connections;
        List<Future<?>> futures = new ArrayList<>();
        AtomicBoolean abort = new AtomicBoolean(false);
        for (int i = 0; i < connections; i++) {
            final int index = i;
            final long start = index * partSize;
            final long end = (index == connections - 1) ? total - 1 : (start + partSize - 1);
            final File part = new File(dir, "part_" + index);
            try {
                futures.add(ioPool.submit(() -> {
                    downloadRange(task, token, start, end, part, abort);
                    return null;
                }));
            } catch (RejectedExecutionException e) {
                abort.set(true);
                cancelCalls(task);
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
            cancelCalls(task);
            for (Future<?> future : futures) {
                future.cancel(true);
            }
            // Every part must be dead before a single-stream fallback reuses the
            // temp dir / progress counter.
            awaitParts(futures);
            Throwable cause = pickPartFailure(futures, e.getCause());
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException(cause == null ? "Part download failed" : cause.getMessage());
        } catch (InterruptedException e) {
            abort.set(true);
            cancelCalls(task);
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

    /** Picks the real failure among part futures (siblings only report "Canceled"). */
    @Nullable
    private static Throwable pickPartFailure(@NonNull List<Future<?>> futures,
                                             @Nullable Throwable fallback) {
        Throwable chosen = fallback;
        boolean chosenCanceled = chosen != null && ERROR_CANCELED.equals(chosen.getMessage());
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause == null) {
                    continue;
                }
                if (cause instanceof RangeUnsupportedException) {
                    return cause;
                }
                boolean canceled = ERROR_CANCELED.equals(cause.getMessage());
                if (chosen == null || (chosenCanceled && !canceled)) {
                    chosen = cause;
                    chosenCanceled = canceled;
                }
            } catch (Exception ignored) {
            }
        }
        return chosen;
    }

    private void downloadRange(@NonNull Task task, int token, long start, long end,
                               @NonNull File part, @NonNull AtomicBoolean abort)
            throws IOException {
        long expected = end - start + 1;
        IOException last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (isStale(task, token) || abort.get()) {
                throw new IOException(ERROR_CANCELED);
            }
            long existing = part.isFile() ? part.length() : 0;
            if (existing > expected) {
                // A longer-than-range file is corrupt; discard it and start over.
                task.downloaded.addAndGet(-existing);
                deleteQuietly(part);
                existing = 0;
            }
            if (existing == expected) {
                return; // already fully fetched (resumed after pause/process death)
            }
            try {
                fetchRange(task, token, start, end, existing, part);
                if (part.length() != expected) {
                    throw new IOException(ERROR_INCOMPLETE);
                }
                return;
            } catch (RangeUnsupportedException e) {
                throw e;
            } catch (IOException e) {
                if (isStale(task, token) || abort.get()) {
                    throw e;
                }
                last = e;
                sleepBackoff(attempt);
            }
        }
        throw last != null ? last : new IOException("Part download failed");
    }

    /**
     * Fetches/appends one fixed byte range. {@code existing} bytes at the start of
     * {@code part} are reused, so interruption at any point resumes from the next
     * byte instead of re-downloading the whole range.
     */
    private long fetchRange(@NonNull Task task, int token, long start, long end,
                            long existing, @NonNull File part) throws IOException {
        long rangeStart = start + existing;
        Request.Builder requestBuilder = baseRequest(task)
                .header("Range", "bytes=" + rangeStart + "-" + end);
        String validator = firstValidator(task);
        if (validator != null) {
            requestBuilder.header("If-Range", cleanHeader(validator));
        }
        Call call = http.newCall(requestBuilder.build());
        task.calls.add(call);
        try {
            if (isStale(task, token)) {
                call.cancel();
                throw new IOException(ERROR_CANCELED);
            }
            try (Response response = call.execute()) {
                if (isStale(task, token)) {
                    throw new IOException(ERROR_CANCELED);
                }
                // A 200 here means the server ignored the Range header (or If-Range
                // detected a changed file); writing the full body into one part would
                // silently corrupt the merged file.
                if (response.code() == 200) {
                    throw new RangeUnsupportedException("Range not supported");
                }
                if (response.code() == 416) {
                    throw new RangeUnsupportedException("Range not satisfiable");
                }
                if (response.code() != 206) {
                    throw new IOException("HTTP " + response.code());
                }
                String contentRange = response.header("Content-Range");
                long respStart = parseRangeStart(contentRange);
                if (respStart >= 0 && respStart != rangeStart) {
                    throw new IOException("Unexpected range");
                }
                long respTotal = parseRangeTotal(contentRange);
                if (respTotal > 0 && task.totalBytes > 0 && respTotal != task.totalBytes) {
                    throw new RangeUnsupportedException("Remote size changed");
                }
                String respEtag = response.header("ETag");
                String respModified = response.header("Last-Modified");
                if (validatorChanged(task.etag, respEtag)
                        || validatorChanged(task.lastModified, respModified)) {
                    // If-Range was ignored by the server; continuing would splice bytes
                    // from two different file revisions. Fall back to a clean fetch.
                    throw new RangeUnsupportedException("Remote file changed");
                }
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response");
                }
                long expectedRemaining = end - rangeStart + 1;
                long length = body.contentLength();
                if (length >= 0 && length != expectedRemaining) {
                    throw new IOException(ERROR_INCOMPLETE);
                }
                try (InputStream in = new BufferedInputStream(body.byteStream());
                     OutputStream out = new BufferedOutputStream(
                             new FileOutputStream(part, existing > 0), BUFFER_SIZE)) {
                    copyStream(task, token, in, out, expectedRemaining);
                }
                return part.length();
            }
        } finally {
            task.calls.remove(call);
        }
    }

    private long copyStream(@NonNull Task task, int token, @NonNull InputStream in,
                            @NonNull OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long copied = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (isStale(task, token)) {
                throw new IOException(ERROR_CANCELED);
            }
            if (limit >= 0 && copied + read > limit) {
                throw new IOException(ERROR_INCOMPLETE);
            }
            long waitMs = speedBucket.reserve(read, System.currentTimeMillis());
            if (waitMs > 0) {
                try {
                    Thread.sleep(Math.min(waitMs, 1000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ERROR_CANCELED);
                }
            }
            out.write(buffer, 0, read);
            copied += read;
            task.downloaded.addAndGet(read);
        }
        out.flush();
        return copied;
    }

    private static void sleepBackoff(int attempt) {
        try {
            Thread.sleep(RETRY_BASE_DELAY_MS * (attempt + 1L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void mergeParts(@NonNull Task task, int token, @NonNull File dir,
                            @NonNull File merged, int expectedParts) throws IOException {
        try (OutputStream out = new BufferedOutputStream(
                new FileOutputStream(merged), BUFFER_SIZE)) {
            for (int i = 0; i < expectedParts; i++) {
                if (isStale(task, token)) {
                    throw new IOException(ERROR_CANCELED);
                }
                File part = new File(dir, "part_" + i);
                if (!part.isFile()) {
                    throw new IOException("Missing part " + i);
                }
                try (InputStream in = new BufferedInputStream(
                        new FileInputStream(part), BUFFER_SIZE)) {
                    byte[] buffer = new byte[BUFFER_SIZE];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (isStale(task, token)) {
                            throw new IOException(ERROR_CANCELED);
                        }
                        out.write(buffer, 0, read);
                    }
                }
            }
            out.flush();
        }
    }

    @NonNull
    private Uri saveToDownloads(@NonNull Task task, int token, @NonNull File source)
            throws IOException {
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
                    isFolderByType()
                            ? Environment.DIRECTORY_DOWNLOADS + "/MT Browser/"
                                    + SmartDownload.folderFor(name, mime)
                            : Environment.DIRECTORY_DOWNLOADS);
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
                    if (copyFile(task, token, source, out) != source.length()) {
                        throw new IOException(ERROR_INCOMPLETE);
                    }
                }
                if (isStale(task, token)) {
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
        if (isFolderByType() && dir != null) {
            dir = new File(dir, "MT Browser/" + SmartDownload.folderFor(name, mime));
        }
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
            if (copyFile(task, token, source, stream) != source.length()) {
                throw new IOException(ERROR_INCOMPLETE);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        if (isStale(task, token)) {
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

    private static long copyFile(@NonNull Task task, int token, @NonNull File source,
                                 @NonNull OutputStream out) throws IOException {
        long copied = 0;
        try (InputStream in = new BufferedInputStream(
                new FileInputStream(source), BUFFER_SIZE)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (isStale(task, token)) {
                    throw new IOException(ERROR_CANCELED);
                }
                out.write(buffer, 0, read);
                copied += read;
            }
        }
        out.flush();
        return copied;
    }


    // ------------------------------------------------------------------
    // Persistent work files (resume across pause / process death)
    // ------------------------------------------------------------------

    @NonNull
    private File workRoot() {
        return new File(appContext.getFilesDir(), WORK_ROOT);
    }

    @NonNull
    private File workDir(@NonNull Task task) {
        return new File(workRoot(), task.id);
    }

    private void deleteWorkDir(@NonNull Task task) {
        deleteRecursive(workDir(task));
    }

    /** Deletes staged bytes for {@code task} (parts + merged copy) but keeps the folder. */
    private void resetWorkDir(@NonNull File dir, @NonNull Task task) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName();
                if ("merged".equals(name) || name.startsWith("part_")) {
                    deleteRecursive(file);
                }
            }
        }
        synchronized (task) {
            task.partsCount = 0;
            task.downloaded.set(0);
        }
    }

    /** Total bytes currently stored in part_N files (bounded to the task total). */
    private static long partBytes(@Nullable File dir) {
        if (dir == null) {
            return 0;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        long total = 0;
        for (File file : files) {
            if (file.isFile() && partIndex(file.getName()) >= 0) {
                total += file.length();
            }
        }
        return total;
    }

    /** part_0 -> 0, part_15 -> 15, anything else -> -1. */
    private static int partIndex(@Nullable String name) {
        if (name == null || !name.startsWith("part_")) {
            return -1;
        }
        try {
            int index = Integer.parseInt(name.substring(5));
            return index >= 0 && index < 16 ? index : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Infers the part layout for snapshots written before {@code partsCount} was
     * persisted. A lone part_0 is unambiguously a single stream; a contiguous set of
     * part_0..part_N-1 with plausible lengths maps to N fixed ranges, while gaps or
     * oversized parts are rejected so the worker starts clean instead of merging
     * bytes from a different layout.
     */
    private static int inferLegacyPartsCount(@NonNull File dir, long totalBytes) {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int count = 0;
        int maxIndex = -1;
        for (File file : files) {
            int index = partIndex(file.getName());
            if (index >= 0 && file.isFile()) {
                count++;
                if (index > maxIndex) {
                    maxIndex = index;
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        if (count == 1) {
            return maxIndex == 0 ? 1 : 0;
        }
        int parts = maxIndex + 1;
        if (parts <= 1 || parts > 16 || count != parts || totalBytes <= 0) {
            return 0;
        }
        long partSize = totalBytes / parts;
        if (partSize <= 0) {
            return 0;
        }
        for (int i = 0; i < parts; i++) {
            File part = new File(dir, "part_" + i);
            if (!part.isFile()) {
                return 0;
            }
            long expected = (i == parts - 1)
                    ? totalBytes - partSize * i : partSize;
            if (part.length() > expected) {
                return 0;
            }
        }
        return parts;
    }

    private void pruneExtraParts(@NonNull File dir, int parts) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            int index = partIndex(file.getName());
            if (index >= parts) {
                deleteRecursive(file);
            }
        }
    }

    private static long clampToTotal(@NonNull Task task, long bytes) {
        long total = task.totalBytes;
        if (total > 0 && bytes > total) {
            return total;
        }
        return Math.max(0, bytes);
    }

    /** Removes work folders that no longer belong to any resumable task. */
    private void cleanupStaleWorkDirs() {
        File root = workRoot();
        File[] dirs = root.listFiles();
        if (dirs == null) {
            return;
        }
        for (File dir : dirs) {
            if (!dir.isDirectory()) {
                continue;
            }
            Task owner = getTask(dir.getName());
            if (owner == null || owner.status == STATUS_COMPLETED
                    || owner.status == STATUS_CANCELED) {
                deleteRecursive(dir);
            }
        }
    }

    /**
     * Re-schedules downloads that were queued/running when the process died, plus
     * Wi-Fi-held downloads when the network now allows them. User-paused tasks stay
     * paused (with their partial bytes) until the user taps Resume.
     */
    private void resumeRecoveredTasks() {
        List<Task> recovered = new ArrayList<>();
        for (Task task : getTasks()) {
            if (task.status == STATUS_QUEUED) {
                recovered.add(task);
            } else if (task.isWaitingForWifi() && !shouldWaitForWifi()) {
                // Held for Wi-Fi before the process died, but an unmetered
                // network (or Wi-Fi-only off) is available now. User-paused
                // tasks are never recovered here.
                recovered.add(task);
            }
        }
        for (Task task : recovered) {
            // enqueueRun re-checks Wi-Fi-only, so a queued task recovered on a
            // metered network becomes waiting-for-Wi-Fi instead of running.
            enqueueRun(task);
        }
    }

    @NonNull
    private static String normalizeValidator(@NonNull String value) {
        String v = value.trim();
        if (v.startsWith("W/") || v.startsWith("w/")) {
            v = v.substring(2).trim();
        }
        return v;
    }

    /** True when both the saved and the freshly probed validator are known and differ. */
    private static boolean validatorChanged(@Nullable String saved, @Nullable String current) {
        if (saved == null || saved.isEmpty() || current == null || current.isEmpty()) {
            return false; // unknown validators can never prove the file changed
        }
        return !normalizeValidator(saved).equals(normalizeValidator(current));
    }

    @Nullable
    private static String firstValidator(@NonNull Task task) {
        if (task.etag != null && !task.etag.isEmpty()) {
            return task.etag;
        }
        if (task.lastModified != null && !task.lastModified.isEmpty()) {
            return task.lastModified;
        }
        return null;
    }

    /** "-1" or "/TOTAL" tail of a Content-Range header, or -1 when unknown. */
    private static long parseRangeTotal(@Nullable String contentRange) {
        if (contentRange == null) {
            return -1;
        }
        int slash = contentRange.indexOf('/');
        if (slash < 0 || slash + 1 >= contentRange.length()) {
            return -1;
        }
        String tail = contentRange.substring(slash + 1).trim();
        if (tail.isEmpty() || "*".equals(tail)) {
            return -1;
        }
        try {
            return Long.parseLong(tail);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void cancelCalls(@NonNull List<Call> calls) {
        for (Call call : calls) {
            try {
                call.cancel();
            } catch (Exception ignored) {
            }
        }
    }

    private static void cancelCalls(@NonNull Task task) {
        cancelCalls(new ArrayList<>(task.calls));
    }

    /** Checks the cache volume (parts + merged copy) and the Downloads volume (final copy). */
    private boolean hasEnoughSpace(long totalBytes) {
        long payload = totalBytes > 0 ? totalBytes : 64L * 1024L * 1024L;
        long cacheNeeded = payload * 2 + STORAGE_HEADROOM;
        long targetNeeded = payload + STORAGE_HEADROOM;
        try {
            StatFs cache = new StatFs(appContext.getFilesDir().getAbsolutePath());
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
        // Durable SQLite rows are the primary source. Add anything only present in the
        // legacy SharedPreferences snapshot (upgrade from older builds) and then remove
        // the old key so it can never resurrect a task deleted later.
        synchronized (tasks) {
            for (Task task : store.loadTasks()) {
                if (tasks.size() >= MAX_TASKS) {
                    break;
                }
                if (task.url != null && !task.url.isEmpty()) {
                    tasks.put(task.id, task);
                }
            }
        }
        String raw = prefs.getString(KEY_TASKS, null);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        List<Task> migrated = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            synchronized (tasks) {
                for (int i = 0; i < array.length() && tasks.size() < MAX_TASKS; i++) {
                    JSONObject object = array.optJSONObject(i);
                    if (object == null) {
                        continue;
                    }
                    Task task = Task.fromJson(object);
                    if (task.url != null && !task.url.isEmpty() && !tasks.containsKey(task.id)) {
                        tasks.put(task.id, task);
                        migrated.add(task);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not migrate download history", e);
        }
        for (Task task : migrated) {
            saveTask(task);
        }
        prefs.edit().remove(KEY_TASKS).apply();
    }

    /**
     * Writes a single task row durably. If the task has already been removed from
     * memory (e.g. its worker is unwinding after Remove/Clear), the late write is
     * dropped so it cannot resurrect a deleted row in the database.
     */
    private void saveTask(@NonNull Task task) {
        synchronized (tasks) {
            if (tasks.get(task.id) != task) {
                return;
            }
            store.upsert(task);
        }
    }

    private void deleteTask(@Nullable String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        store.delete(id);
    }

    /**
     * Reconciles persisted task rows with the part files that actually survived the
     * previous process. Part bytes on disk are the source of truth for progress;
     * missing files reset the part layout so the worker downloads cleanly.
     */
    private void reconcileWorkState() {
        for (Task task : getTasks()) {
            long previousDownloaded = task.downloaded.get();
            int previousParts = task.partsCount;
            synchronized (task) {
                task.workerRunning = false;
                task.cancelRequested = false;
                task.pauseRequested = false;
                task.speedBps = 0;
                if (task.status == STATUS_QUEUED || task.status == STATUS_PAUSED
                        || task.status == STATUS_FAILED) {
                    File dir = workDir(task);
                    long onDisk = clampToTotal(task, partBytes(dir));
                    task.downloaded.set(onDisk);
                    if (onDisk <= 0 && task.partsCount > 0) {
                        // The staged bytes vanished (e.g. user cleared app storage files)
                        // so the old part layout is no longer resumable.
                        task.partsCount = 0;
                    }
                }
            }
            if (task.downloaded.get() != previousDownloaded
                    || task.partsCount != previousParts
                    || task.status == STATUS_QUEUED) {
                saveTask(task);
            }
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
            Task removed = finished.remove(0);
            tasks.remove(removed.id);
            store.delete(removed.id);
            deleteWorkDir(removed);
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

    private static void deleteQuietly(@Nullable File file) {
        if (file == null) {
            return;
        }
        try {
            if (file.isDirectory()) {
                deleteRecursive(file);
            } else {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        } catch (Exception ignored) {
        }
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
