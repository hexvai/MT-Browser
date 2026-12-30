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

/** Extracted from FastDownloadManager (behavior-preserving split). */
final class DownloadControls {
    private final FastDownloadManager mgr;

    DownloadControls(FastDownloadManager mgr) {
        this.mgr = mgr;
    }

    /**
     * Queues a download. Returns {@code null} when the URL is not a plain mgr.http(s) link,
     * so callers can fall back to the system download manager.
     *
     * <p>If the same URL is already active, that task is returned instead of starting a
     * duplicate (a common double-tap / double onDownloadStart case). A paused task for
     * that URL is resumed.
     */
    @Nullable
    public FastDownloadManager.Task startDownload(@NonNull String url, @Nullable String userAgent,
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
    public FastDownloadManager.Task startDownload(@NonNull String url, @Nullable String userAgent,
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
    public FastDownloadManager.Task startDownload(@NonNull String url, @Nullable String userAgent,
                              @Nullable String contentDisposition, @Nullable String mimeType,
                              @Nullable String referer, @Nullable Map<String, String> extraHeaders,
                              @Nullable String forcedName, @Nullable String forcedCookie,
                              boolean allowGlobalCookieFallback) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                forcedName, forcedCookie, extraHeaders, allowGlobalCookieFallback);
    }

    /**
     * Existing task with the same URL + file name (active, paused, completed
     * or failed), or null. The UI offers resume/open/re-download/cancel
     * instead of silently starting a second copy.
     */
    @Nullable
    public FastDownloadManager.Task findDuplicate(@NonNull String url,
                                                  @Nullable String fileName) {
        String name = fileName;
        if (name == null || name.trim().isEmpty()) {
            name = URLUtil.guessFileName(url, null, null);
        }
        FastDownloadManager.Task best = null;
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (!DownloadLogic.isDuplicate(url, name, task.url, task.fileName)) {
                continue;
            }
            // Prefer an active/paused copy over a completed/failed record.
            if (best == null || (task.isActive() && !best.isActive())) {
                best = task;
            }
        }
        return best;
    }

    /** Re-download: a fresh task even when a duplicate already exists. */
    @Nullable
    public FastDownloadManager.Task startDownloadForceNew(
            @NonNull String url, @Nullable String userAgent,
            @Nullable String contentDisposition, @Nullable String mimeType,
            @Nullable String referer, @Nullable Map<String, String> extraHeaders,
            @Nullable String forcedName, @Nullable String forcedCookie,
            boolean allowGlobalCookieFallback) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                forcedName, forcedCookie, extraHeaders, allowGlobalCookieFallback, true);
    }

    @Nullable
    private FastDownloadManager.Task startTask(@NonNull String url, @Nullable String userAgent,
                           @Nullable String contentDisposition, @Nullable String mimeType,
                           @Nullable String referer, @Nullable String forcedName,
                           @Nullable String forcedCookie,
                           @Nullable Map<String, String> extraHeaders,
                           boolean allowGlobalCookieLookup) {
        return startTask(url, userAgent, contentDisposition, mimeType, referer,
                forcedName, forcedCookie, extraHeaders, allowGlobalCookieLookup, false);
    }

    @Nullable
    private FastDownloadManager.Task startTask(@NonNull String url, @Nullable String userAgent,
                           @Nullable String contentDisposition, @Nullable String mimeType,
                           @Nullable String referer, @Nullable String forcedName,
                           @Nullable String forcedCookie,
                           @Nullable Map<String, String> extraHeaders,
                           boolean allowGlobalCookieLookup, boolean forceNew) {
        if (!mgr.isHttpUrl(url)) {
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

        FastDownloadManager.Task task = new FastDownloadManager.Task(UUID.randomUUID().toString(), url, fileName,
                mimeType, userAgent, cookie, referer, mgr.getConnections());
        task.keepFileName = forcedName != null && !forcedName.trim().isEmpty();
        task.allowGlobalCookieFallback = allowGlobalCookieLookup;
        task.extraHeaders.putAll(mgr.sanitizeExtraHeaders(extraHeaders));

        FastDownloadManager.Task duplicate = null;
        synchronized (mgr.tasks) {
            if (!forceNew) {
                for (FastDownloadManager.Task active : mgr.tasks.values()) {
                    if (active.isActive() && DownloadLogic.isDuplicate(
                            url, fileName, active.url, active.fileName)) {
                        duplicate = active;
                        break;
                    }
                }
            }
            if (duplicate == null) {
                mgr.pruneLocked();
                mgr.tasks.put(task.id, task);
            }
        }
        if (duplicate != null) {
            if (duplicate.status == FastDownloadManager.STATUS_PAUSED) {
                // Re-requesting a paused URL (e.g. tapping the media download button
                // again) resumes the saved partial download.
                resume(duplicate.id);
            }
            return duplicate;
        }
        mgr.enqueueRun(task);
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
        FastDownloadManager.Task task = mgr.getTask(id);
        if (task == null) {
            return false;
        }
        List<Call> calls;
        synchronized (task) {
            if (task.status == FastDownloadManager.STATUS_PAUSED
                    && task.pauseReason != FastDownloadManager.PAUSE_USER) {
                // Explicit user pause of a held download (Wi-Fi / network /
                // interrupted / scheduled): it must no longer auto-resume.
                task.pauseReason = FastDownloadManager.PAUSE_USER;
                task.scheduledAt = 0;
                mgr.saveTask(task);
                mgr.setWifiWaitingPersisted(task.id, false);
                mgr.notifyChanged();
                return true;
            }
            if (task.status != FastDownloadManager.STATUS_QUEUED && task.status != FastDownloadManager.STATUS_RUNNING) {
                return false;
            }
            task.runToken++;
            task.pauseRequested = true;
            task.cancelRequested = false;
            task.status = FastDownloadManager.STATUS_PAUSED;
            task.pauseReason = FastDownloadManager.PAUSE_USER;
            task.error = null;
            task.speedBps = 0;
            mgr.saveTask(task);
            calls = new ArrayList<>(task.calls);
        }
        mgr.cancelCalls(calls);
        mgr.notifyChanged();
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
        FastDownloadManager.Task task = mgr.getTask(id);
        if (task == null) {
            return false;
        }
        synchronized (task) {
            if (task.status != FastDownloadManager.STATUS_PAUSED) {
                return false;
            }
        }
        return mgr.enqueueRun(task);
    }

    /**
     * Pauses every queued/running download as a user pause, and converts any
     * Wi-Fi-held downloads to user-paused so they do not auto-resume later.
     * System DownloadManager items are not owned here and are unaffected.
     *
     * @return how many queued/running downloads were paused
     */
    public int pauseAll() {
        return pauseActiveInternal(FastDownloadManager.PAUSE_USER);
    }

    /**
     * Resumes every paused download. Under Wi-Fi-only on a metered network
     * nothing starts: the downloads become waiting-for-Wi-Fi instead.
     *
     * @return how many downloads actually queued
     */
    public int resumeAll() {
        List<String> ids = new ArrayList<>();
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.status == FastDownloadManager.STATUS_PAUSED) {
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
     * {@link #FastDownloadManager.PAUSE_USER} it also converts Wi-Fi-held downloads to user-paused;
     * with {@link #FastDownloadManager.PAUSE_WIFI} user-paused downloads are left exactly as they are.
     */
    int pauseActiveInternal(int reason) {
        List<Call> calls = new ArrayList<>();
        Set<String> waitingIds = mgr.readWifiWaitingIds();
        boolean waitingChanged = false;
        int paused = 0;
        boolean changed = false;
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            synchronized (task) {
                if (task.isRunningOrQueued()) {
                    task.runToken++;
                    task.pauseRequested = true;
                    task.cancelRequested = false;
                    task.status = FastDownloadManager.STATUS_PAUSED;
                    task.pauseReason = reason;
                    task.error = null;
                    task.speedBps = 0;
                    mgr.saveTask(task);
                    calls.addAll(task.calls);
                    paused++;
                    changed = true;
                    if (reason == FastDownloadManager.PAUSE_WIFI) {
                        waitingChanged |= waitingIds.add(task.id);
                    } else {
                        waitingChanged |= waitingIds.remove(task.id);
                    }
                } else if (reason == FastDownloadManager.PAUSE_USER
                        && (task.isWaitingForWifi() || task.isWaitingForNetwork())) {
                    task.pauseReason = FastDownloadManager.PAUSE_USER;
                    mgr.saveTask(task);
                    waitingChanged |= waitingIds.remove(task.id);
                    changed = true;
                }
            }
        }
        if (waitingChanged) {
            mgr.writeWifiWaitingIds(waitingIds);
        }
        mgr.cancelCalls(calls);
        if (changed) {
            mgr.notifyChanged();
        }
        return paused;
    }

    public void cancel(@Nullable String id) {
        FastDownloadManager.Task task = mgr.getTask(id);
        if (task == null) {
            return;
        }
        List<Call> calls;
        synchronized (task) {
            if (task.status == FastDownloadManager.STATUS_COMPLETED) {
                return;
            }
            task.runToken++;
            task.cancelRequested = true;
            task.pauseRequested = false;
            task.status = FastDownloadManager.STATUS_CANCELED;
            task.pauseReason = FastDownloadManager.PAUSE_NONE;
            task.error = FastDownloadManager.ERROR_CANCELED;
            task.speedBps = 0;
            task.partsCount = 0;
            mgr.saveTask(task);
            calls = new ArrayList<>(task.calls);
        }
        mgr.setWifiWaitingPersisted(task.id, false);
        mgr.cancelCalls(calls);
        // Safe even while a worker is unwinding: the worker sees the bumped token,
        // stops touching state, and its finally block cleans the directory again.
        mgr.deleteWorkDir(task);
        mgr.notifyChanged();
    }

    /** Cancels every active task with a single persist/notify (service action). */
    public void cancelAll() {
        List<FastDownloadManager.Task> active = new ArrayList<>();
        List<Call> calls = new ArrayList<>();
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            synchronized (task) {
                if (task.isActive()) {
                    task.runToken++;
                    task.cancelRequested = true;
                    task.pauseRequested = false;
                    task.status = FastDownloadManager.STATUS_CANCELED;
                    task.pauseReason = FastDownloadManager.PAUSE_NONE;
                    task.error = FastDownloadManager.ERROR_CANCELED;
                    task.speedBps = 0;
                    task.partsCount = 0;
                    mgr.saveTask(task);
                    active.add(task);
                    calls.addAll(task.calls);
                }
            }
        }
        if (!active.isEmpty()) {
            Set<String> waitingIds = mgr.readWifiWaitingIds();
            boolean waitingChanged = false;
            for (FastDownloadManager.Task task : active) {
                waitingChanged |= waitingIds.remove(task.id);
            }
            if (waitingChanged) {
                mgr.writeWifiWaitingIds(waitingIds);
            }
        }
        mgr.cancelCalls(calls);
        for (FastDownloadManager.Task task : active) {
            mgr.deleteWorkDir(task);
        }
        if (!active.isEmpty()) {
            mgr.notifyChanged();
        }
    }

    public void remove(@Nullable String id) {
        if (id == null) {
            return;
        }
        FastDownloadManager.Task task;
        synchronized (mgr.tasks) {
            task = mgr.tasks.get(id);
        }
        if (task == null) {
            return;
        }
        if (task.isActive()) {
            cancel(id);
        }
        synchronized (mgr.tasks) {
            mgr.tasks.remove(id);
        }
        mgr.setWifiWaitingPersisted(id, false);
        mgr.deleteWorkDir(task);
        mgr.deleteTask(id);
        mgr.notifyChanged();
    }

    /**
     * Retries a failed or canceled task. It keeps the same task id and reuses any
     * partial part files left on disk, so the retry continues where it stopped
     * (including after an app process restart).
     */
    @Nullable
    public FastDownloadManager.Task retry(@Nullable String id) {
        FastDownloadManager.Task task = mgr.getTask(id);
        if (task == null || !mgr.isHttpUrl(task.url)) {
            return null;
        }
        synchronized (task) {
            if (task.status == FastDownloadManager.STATUS_COMPLETED || task.isActive()) {
                return task;
            }
        }
        mgr.enqueueRun(task);
        return task;
    }

    public void clearFinished() {
        List<FastDownloadManager.Task> removed = new ArrayList<>();
        synchronized (mgr.tasks) {
            List<FastDownloadManager.Task> remove = new ArrayList<>();
            for (FastDownloadManager.Task task : mgr.tasks.values()) {
                if (task.status == FastDownloadManager.STATUS_COMPLETED || task.status == FastDownloadManager.STATUS_FAILED
                        || task.status == FastDownloadManager.STATUS_CANCELED) {
                    remove.add(task);
                }
            }
            for (FastDownloadManager.Task task : remove) {
                mgr.tasks.remove(task.id);
                removed.add(task);
            }
        }
        if (!removed.isEmpty()) {
            Set<String> waitingIds = mgr.readWifiWaitingIds();
            boolean waitingChanged = false;
            for (FastDownloadManager.Task task : removed) {
                waitingChanged |= waitingIds.remove(task.id);
            }
            if (waitingChanged) {
                mgr.writeWifiWaitingIds(waitingIds);
            }
        }
        for (FastDownloadManager.Task task : removed) {
            mgr.deleteWorkDir(task);
            mgr.deleteTask(task.id);
        }
        mgr.notifyChanged();
    }

    /**
     * Renames a completed download: MediaStore DISPLAY_NAME for content://
     * files, a real file rename for legacy file:// records. The record is
     * updated only when the file rename actually succeeded.
     */
    public boolean renameCompleted(@Nullable String id, @Nullable String newName) {
        FastDownloadManager.Task task = mgr.getTask(id);
        if (task == null || task.status != FastDownloadManager.STATUS_COMPLETED
                || task.fileUri == null || newName == null
                || newName.trim().isEmpty()) {
            return false;
        }
        String clean = mgr.sanitizeFileName(newName.trim());
        if (clean.isEmpty() || clean.equals(task.fileName)) {
            return false;
        }
        boolean renamed = false;
        try {
            Uri uri = Uri.parse(task.fileUri);
            if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
                File source = new File(uri.getPath());
                File target = new File(source.getParentFile(), clean);
                if (source.isFile() && !target.exists()
                        && source.renameTo(target)) {
                    task.fileUri = Uri.fromFile(target).toString();
                    renamed = true;
                }
            } else {
                ContentValues values = new ContentValues();
                values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, clean);
                renamed = mgr.appContext.getContentResolver()
                        .update(uri, values, null, null) > 0;
            }
        } catch (Exception e) {
            renamed = false;
        }
        if (renamed) {
            synchronized (task) {
                task.fileName = clean;
                task.keepFileName = true;
            }
            mgr.saveTask(task);
            mgr.notifyChanged();
        }
        return renamed;
    }

    /** Deletes the downloaded file itself, then removes the record. */
    public void deleteFileAndRecord(@Nullable String id) {
        FastDownloadManager.Task task = mgr.getTask(id);
        if (task != null && task.fileUri != null) {
            try {
                Uri uri = Uri.parse(task.fileUri);
                if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
                    mgr.deleteQuietly(new File(uri.getPath()));
                } else {
                    mgr.appContext.getContentResolver().delete(uri, null, null);
                }
            } catch (Exception ignored) {
                // Record removal still proceeds; a missing file is not an error.
            }
        }
        remove(id);
    }

    public void shutdown() {
        mgr.mainHandler.removeCallbacks(mgr.networkEvaluateRunnable);
        if (mgr.networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        mgr.appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(mgr.networkCallback);
                }
            } catch (Exception ignored) {
            }
            mgr.networkCallback = null;
        }
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.isActive()) {
                cancel(task.id);
            }
        }
        mgr.controlPool.shutdownNow();
        mgr.ioPool.shutdownNow();
        mgr.monitorPool.shutdownNow();
    }

    // ------------------------------------------------------------------

}
