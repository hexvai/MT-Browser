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
final class DownloadEngine {
    final FastDownloadManager mgr;

    DownloadEngine(FastDownloadManager mgr) {
        this.mgr = mgr;
    }


    /**
     * Marks {@code task} queued, bumps its run token (invalidating any old worker)
     * and schedules a worker. The worker waits for a still-unwinding previous run
     * of the same task before touching the part files.
     */
    /**
     * @return true when a worker was scheduled; false when Wi-Fi-only held the
     *         task as waiting-for-Wi-Fi instead of starting it on a metered network
     */
    boolean enqueueRun(@NonNull FastDownloadManager.Task task) {
        if (mgr.isScheduleEnabled() && !mgr.isInScheduleWindow()
                && task.pauseReason != FastDownloadManager.PAUSE_USER) {
            synchronized (task) {
                task.runToken++;
                task.pauseRequested = true;
                task.cancelRequested = false;
                task.status = FastDownloadManager.STATUS_PAUSED;
                task.pauseReason = FastDownloadManager.PAUSE_SCHEDULED;
                task.scheduledAt = mgr.nextScheduleStart();
                task.error = null;
                task.speedBps = 0;
                mgr.saveTask(task);
            }
            mgr.armScheduleAlarm();
            mgr.notifyChanged();
            return false;
        }
        if (mgr.shouldWaitForWifi()) {
            synchronized (task) {
                task.runToken++;
                task.pauseRequested = true;
                task.cancelRequested = false;
                task.status = FastDownloadManager.STATUS_PAUSED;
                task.pauseReason = FastDownloadManager.PAUSE_WIFI;
                task.error = null;
                task.speedBps = 0;
                mgr.saveTask(task);
            }
            mgr.setWifiWaitingPersisted(task.id, true);
            mgr.notifyChanged();
            return false;
        }
        final int token;
        synchronized (task) {
            task.cancelRequested = false;
            task.pauseRequested = false;
            task.status = FastDownloadManager.STATUS_QUEUED;
            task.pauseReason = FastDownloadManager.PAUSE_NONE;
            task.error = null;
            task.speedBps = 0;
            task.finishedAt = 0;
            token = ++task.runToken;
            // Persist QUEUED before scheduling so a process death right after a
            // Retry/Resume still auto-resumes instead of reverting to FAILED/PAUSED.
            mgr.saveTask(task);
        }
        mgr.setWifiWaitingPersisted(task.id, false);
        mgr.ensureService();
        mgr.notifyChanged();
        try {
            mgr.controlPool.execute(() -> awaitWorkerAndRun(task, token));
        } catch (RejectedExecutionException e) {
            fail(task, "Too many downloads");
        }
        return true;
    }

    /** Serializes a new run behind a still-unwinding paused/canceled worker. */
    void awaitWorkerAndRun(@NonNull FastDownloadManager.Task task, int token) {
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
            if (task.runToken != token || task.status != FastDownloadManager.STATUS_QUEUED
                    || task.cancelRequested) {
                return;
            }
        }
        runTask(task, token);
    }

    /** True when this worker was paused, canceled or superseded by a newer run. */
    static boolean isStale(@NonNull FastDownloadManager.Task task, int token) {
        return task.runToken != token || task.cancelRequested || task.pauseRequested;
    }

    void runTask(@NonNull FastDownloadManager.Task task, int token) {
        boolean heldForWifi = false;
        synchronized (task) {
            if (task.runToken != token || task.status != FastDownloadManager.STATUS_QUEUED
                    || task.cancelRequested) {
                return;
            }
            if (mgr.shouldWaitForWifi()) {
                // Network turned metered between enqueue and start (the
                // callback evaluation is debounced): hold instead of running.
                task.pauseRequested = true;
                task.status = FastDownloadManager.STATUS_PAUSED;
                task.pauseReason = FastDownloadManager.PAUSE_WIFI;
                task.speedBps = 0;
                mgr.saveTask(task);
                heldForWifi = true;
            } else {
            task.status = FastDownloadManager.STATUS_RUNNING;
            task.speedBps = 0;
            task.error = null;
            task.workerRunning = true;
            mgr.saveTask(task);
            }
        }
        if (heldForWifi) {
            mgr.setWifiWaitingPersisted(task.id, true);
            mgr.notifyChanged();
            return;
        }
        mgr.ensureService();
        mgr.notifyChanged();

        File tempDir = mgr.workDir(task);
        long[] last = {SystemClock.elapsedRealtime(), task.downloaded.get()};
        final long[] lastCheckpoint = {0L};
        ScheduledFuture<?> monitor = mgr.monitorPool.scheduleAtFixedRate(() -> {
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
                // actual mgr.resume bytes always come from the part files on disk.
                String offsets = task.partsCount > 0
                        ? DownloadWorkFiles.partOffsets(tempDir, task.partsCount) : null;
                if (offsets != null) {
                    task.partOffsets = offsets;
                }
                mgr.store.updateProgress(task.id, downloaded, offsets);
            }
            mgr.notifyChanged();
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

            FastDownloadManager.Probe probe = probe(task, token);
            if (task.partsCount <= 0 && mgr.partBytes(tempDir) > 0) {
                // Backward-compatible recovery: old snapshots may not have persisted
                // partsCount. A lone part_0 is unambiguously a single-stream payload;
                // multi-part layouts always have persisted metadata before downloads.
                int inferred = mgr.inferLegacyPartsCount(tempDir, probe.totalBytes);
                if (inferred > 0) {
                    task.partsCount = inferred;
                    task.connections = inferred;
                }
            }
            boolean hadPartial = task.partsCount > 0 && mgr.partBytes(tempDir) > 0;
            boolean remoteChanged = false;
            if (hadPartial) {
                // A probe without a usable length/validator cannot prove the remote
                // changed; keep the partial bytes and let Range/If-Range validate.
                if (probe.totalBytes > 0 && task.totalBytes > 0
                        && probe.totalBytes != task.totalBytes) {
                    remoteChanged = true;
                }
                if (mgr.validatorChanged(task.etag, probe.etag)
                        || mgr.validatorChanged(task.lastModified, probe.lastModified)) {
                    remoteChanged = true;
                }
            }
            if (remoteChanged) {
                // The file on the server was replaced; old partial bytes are
                // unusable and must never merge with the new representation.
                mgr.resetWorkDir(tempDir, task);
                task.notice = FastDownloadManager.NOTICE_REMOTE_CHANGED;
                task.sha256 = null;
                task.contentMd5 = null;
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
            if (probe.contentMd5 != null && !probe.contentMd5.trim().isEmpty()) {
                task.contentMd5 = probe.contentMd5.trim();
            }
            if (probe.contentDisposition != null
                    && !(task.keepFileName && mgr.hasFileExtension(task.fileName))) {
                String probedName = URLUtil.guessFileName(
                        probe.finalUrl != null ? probe.finalUrl : task.url,
                        probe.contentDisposition, probe.mimeType);
                if (probedName != null && !probedName.trim().isEmpty()) {
                    task.fileName = probedName;
                }
            }
            String probeMime = mgr.cleanMime(probe.mimeType);
            if (probeMime != null && !"application/octet-stream".equals(probeMime)
                    && (task.mimeType == null || task.mimeType.isEmpty()
                    || task.mimeType.contains("*"))) {
                task.mimeType = probeMime;
            }
            long alreadyOnDisk = mgr.partBytes(tempDir);
            boolean likelyMulti = task.connections > 1
                    && task.totalBytes >= FastDownloadManager.MIN_MULTI_BYTES;
            if (!mgr.hasEnoughSpace(task.totalBytes, alreadyOnDisk, likelyMulti)) {
                throw new IOException(mgr.storageError(task.totalBytes,
                        alreadyOnDisk, likelyMulti));
            }

            hadPartial = task.partsCount > 0 && mgr.partBytes(tempDir) > 0;
            int parts;
            if (hadPartial) {
                parts = task.partsCount;
                if (parts > 1 && !probe.rangeSupported) {
                    // Range support vanished while paused: restart as a single stream.
                    mgr.resetWorkDir(tempDir, task);
                    parts = 1;
                }
            } else {
                mgr.resetWorkDir(tempDir, task);
                parts = 1;
                if (probe.rangeSupported && probe.totalBytes >= FastDownloadManager.MIN_MULTI_BYTES) {
                    parts = (int) Math.min(task.connections,
                            Math.max(1, probe.totalBytes / FastDownloadManager.MIN_PART_BYTES));
                    parts = Math.max(1, Math.min(parts, 16));
                }
            }
            task.partsCount = parts;
            task.connections = parts;
            mgr.pruneExtraParts(tempDir, parts);

            File stagedMerged = new File(tempDir, "merged");
            if (stagedMerged.exists() && (parts == 1
                    || task.totalBytes <= 0 || stagedMerged.length() != task.totalBytes)) {
                mgr.deleteQuietly(stagedMerged);
            }
            boolean mergedReady = parts > 1 && stagedMerged.isFile()
                    && task.totalBytes > 0 && stagedMerged.length() == task.totalBytes;
            mgr.saveTask(task);

            if (mergedReady) {
                // Interrupted while copying to Downloads: the merged payload is
                // already complete, so mgr.resume goes straight to saving it again.
                task.downloaded.set(task.totalBytes);
            } else {
                // Account for the bytes already on disk before continuing.
                task.downloaded.set(mgr.clampToTotal(task, mgr.partBytes(tempDir)));
                if (parts > 1) {
                    try {
                        downloadMulti(task, token, tempDir, task.totalBytes, parts);
                    } catch (FastDownloadManager.RangeUnsupportedException e) {
                        if (isStale(task, token)) {
                            throw new IOException(FastDownloadManager.ERROR_CANCELED);
                        }
                        // Server ignored Range or the remote file changed. Restart as
                        // one stream instead of merging a full 200 body into a part.
                        if (e.getMessage() != null
                                && e.getMessage().contains("changed")) {
                            task.notice = FastDownloadManager.NOTICE_REMOTE_CHANGED;
                        }
                        mgr.resetWorkDir(tempDir, task);
                        task.partsCount = 1;
                        task.connections = 1;
                        task.totalBytes = -1; // single fetch adopts the response length
                        downloadSingle(task, token, tempDir);
                    }
                    if (isStale(task, token)) {
                        throw new IOException(FastDownloadManager.ERROR_CANCELED);
                    }
                } else {
                    downloadSingle(task, token, tempDir);
                    if (isStale(task, token)) {
                        throw new IOException(FastDownloadManager.ERROR_CANCELED);
                    }
                }
            }
            if (task.cancelRequested || isStale(task, token)) {
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }

            File merged;
            if (task.partsCount > 1) {
                merged = stagedMerged;
                if (!mergedReady) {
                    mgr.deleteQuietly(merged);
                    mgr.mergeParts(task, token, tempDir, merged, task.partsCount);
                }
            } else {
                // Single stream: part_0 already is the merged payload (no extra copy).
                merged = new File(tempDir, "part_0");
            }
            if (task.totalBytes > 0 && merged.length() != task.totalBytes) {
                throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
            }
            // Integrity: SHA-256 is always computed for the detail view; a
            // server Content-MD5, when provided, must match or the file is
            // corrupt — discard the parts so Retry fetches a clean copy.
            String[] sums = DownloadWorkFiles.checksums(merged);
            if (sums[0] == null) {
                throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
            }
            if (!DownloadLogic.contentMd5Matches(task.contentMd5, sums[1])) {
                mgr.resetWorkDir(tempDir, task);
                task.sha256 = null;
                throw new IOException(FastDownloadManager.ERROR_CORRUPT);
            }
            task.sha256 = sums[0];
            if (isStale(task, token) || task.cancelRequested) {
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            Uri saved = mgr.saveToDownloads(task, token, merged);
            boolean abandoned;
            synchronized (task) {
                abandoned = task.runToken != token || task.cancelRequested;
                if (!abandoned) {
                    task.fileUri = saved.toString();
                    task.status = FastDownloadManager.STATUS_COMPLETED;
                    task.pauseReason = FastDownloadManager.PAUSE_NONE;
                    task.finishedAt = System.currentTimeMillis();
                    task.speedBps = 0;
                    if (task.totalBytes > 0) {
                        task.downloaded.set(task.totalBytes);
                    }
                }
            }
            if (abandoned) {
                // Paused/canceled while the final copy was being written: drop the
                // partial target so mgr.resume can save cleanly from the staged payload.
                deleteSaved(saved);
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            mgr.notifyChanged();
        } catch (Exception e) {
            synchronized (task) {
                if (task.runToken == token && task.status != FastDownloadManager.STATUS_COMPLETED) {
                    task.pauseReason = FastDownloadManager.PAUSE_NONE;
                    if (task.cancelRequested) {
                        task.status = FastDownloadManager.STATUS_CANCELED;
                        task.error = FastDownloadManager.ERROR_CANCELED;
                        task.partsCount = 0;
                    } else if (DownloadLogic.isConnectivityError(e) && !mgr.isOnline()) {
                        // Connectivity went away mid-download: auto-pause and
                        // resume by itself when a network returns.
                        task.status = FastDownloadManager.STATUS_PAUSED;
                        task.pauseReason = FastDownloadManager.PAUSE_NETWORK;
                        task.error = null;
                    } else {
                        task.status = FastDownloadManager.STATUS_FAILED;
                        task.error = mgr.describe(e);
                    }
                    task.speedBps = 0;
                }
            }
            if (task.runToken == token && !task.cancelRequested) {
                Log.w(FastDownloadManager.TAG, "Download failed host=" + mgr.hostOf(task.url));
            }
            mgr.notifyChanged();
        } finally {
            monitor.cancel(false);
            synchronized (task) {
                task.workerRunning = false;
                if (task.status == FastDownloadManager.STATUS_PAUSED || task.status == FastDownloadManager.STATUS_FAILED) {
                    // Account only for bytes that actually reached the part files.
                    // Failed mgr.tasks keep them too so Retry resumes from the saved bytes.
                    task.downloaded.set(mgr.clampToTotal(task, mgr.partBytes(mgr.workDir(task))));
                    task.speedBps = 0;
                } else if (task.status == FastDownloadManager.STATUS_COMPLETED
                        || task.status == FastDownloadManager.STATUS_CANCELED) {
                    mgr.deleteRecursive(mgr.workDir(task));
                }
                task.notifyAll();
            }
            mgr.saveTask(task);
            mgr.notifyChanged();
        }
    }

    void fail(@NonNull FastDownloadManager.Task task, @NonNull String message) {
        synchronized (task) {
            if (task.status == FastDownloadManager.STATUS_COMPLETED || task.cancelRequested) {
                return;
            }
            task.status = FastDownloadManager.STATUS_FAILED;
            task.pauseReason = FastDownloadManager.PAUSE_NONE;
            task.error = message;
            task.speedBps = 0;
        }
        mgr.setWifiWaitingPersisted(task.id, false);
        mgr.saveTask(task);
        mgr.notifyChanged();
    }

    void deleteSaved(@NonNull Uri saved) {
        try {
            if ("file".equalsIgnoreCase(saved.getScheme()) && saved.getPath() != null) {
                //noinspection ResultOfMethodCallIgnored
                new File(saved.getPath()).delete();
            } else {
                mgr.appContext.getContentResolver().delete(saved, null, null);
            }
        } catch (Exception ignored) {
        }
    }

    @NonNull
    FastDownloadManager.Probe probe(@NonNull FastDownloadManager.Task task, int token) throws IOException {
        Request request = mgr.baseRequest(task)
                .header("Range", "bytes=0-0")
                .build();
        Call call = mgr.http.newCall(request);
        task.calls.add(call);
        try {
            if (isStale(task, token)) {
                call.cancel();
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            try (Response response = call.execute()) {
                if (isStale(task, token)) {
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
                if (!response.isSuccessful() && response.code() != 416) {
                    throw new IOException("HTTP " + response.code());
                }
                String contentRange = response.header("Content-Range");
                long total = mgr.parseRangeTotal(contentRange);
                if (total <= 0 && response.code() == 200) {
                    ResponseBody body = response.body();
                    if (body != null) {
                        total = body.contentLength();
                    }
                }
                String acceptRanges = response.header("Accept-Ranges");
                // A 206 without a matching Content-Range (bytes 0-0/TOTAL)
                // does not prove range support.
                boolean ranges = (response.code() == 206
                        && DownloadLogic.validateRangeResponse(206, contentRange,
                        0, 0, -1) == DownloadLogic.RangeVerdict.OK)
                        || "bytes".equalsIgnoreCase(acceptRanges);
                String finalUrl = response.request().url().toString();
                return new FastDownloadManager.Probe(total, ranges,
                        mgr.isHttpUrl(finalUrl) ? finalUrl : null,
                        response.header("ETag"),
                        response.header("Last-Modified"),
                        response.header("Content-Disposition"),
                        response.header("Content-Type"),
                        response.header("Content-MD5"));
            }
        } finally {
            task.calls.remove(call);
        }
    }

    void downloadSingle(@NonNull FastDownloadManager.Task task, int token, @NonNull File dir)
            throws IOException {
        File part = new File(dir, "part_0");
        IOException last = null;
        // Bounded retries, but an attempt that made progress (capped range
        // chunk, flaky connection) does not burn the budget.
        int failuresWithoutProgress = 0;
        long lastExisting = -1;
        for (int attempt = 0; attempt < FastDownloadManager.MAX_ATTEMPTS * 8; attempt++) {
            if (isStale(task, token)) {
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            long existing = part.isFile() ? part.length() : 0;
            if (task.totalBytes > 0 && existing > task.totalBytes) {
                mgr.deleteQuietly(part);
                existing = 0;
            }
            task.downloaded.set(existing);
            if (task.totalBytes > 0 && existing == task.totalBytes) {
                return;
            }
            try {
                long size = fetchSingle(task, token, part, existing);
                if (task.totalBytes > 0 && size != task.totalBytes) {
                    throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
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
                long nowExisting = part.isFile() ? part.length() : 0;
                if (nowExisting > lastExisting && lastExisting >= 0) {
                    failuresWithoutProgress = 0;
                } else if (++failuresWithoutProgress
                        >= FastDownloadManager.MAX_ATTEMPTS) {
                    break;
                }
                lastExisting = nowExisting;
                sleepBackoff(failuresWithoutProgress);
            }
        }
        throw last != null ? last : new IOException("Download failed");
    }

    /**
     * Fetches/appends the single-stream payload. When {@code existing > 0} a Range
     * request resumes from that byte offset; a 200 response (server ignored Range or
     * the file changed) safely restarts the part from byte zero.
     */
    long fetchSingle(@NonNull FastDownloadManager.Task task, int token, @NonNull File part,
                             long existing) throws IOException {
        long offset = existing;
        Request.Builder builder = mgr.baseRequest(task);
        String validator = mgr.firstValidator(task);
        if (offset > 0) {
            builder.header("Range", "bytes=" + offset + "-");
            if (validator != null) {
                builder.header("If-Range", mgr.cleanHeader(validator));
            }
        }
        Call call = mgr.http.newCall(builder.build());
        task.calls.add(call);
        try {
            if (isStale(task, token)) {
                call.cancel();
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            try (Response response = call.execute()) {
                if (isStale(task, token)) {
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
                int code = response.code();
                boolean append = offset > 0 && code == 206;
                if (code == 200) {
                    // Server ignored Range or If-Range matched a changed file: replace
                    // the partial file with the full response body from byte zero.
                    mgr.deleteQuietly(part);
                    task.downloaded.set(0);
                    offset = 0;
                    String freshEtag = response.header("ETag");
                    String freshModified = response.header("Last-Modified");
                    String freshMd5 = response.header("Content-MD5");
                    task.contentMd5 = freshMd5 != null && !freshMd5.trim().isEmpty()
                            ? freshMd5.trim() : null;
                    task.etag = freshEtag != null && !freshEtag.isEmpty() ? freshEtag : null;
                    task.lastModified = freshModified != null && !freshModified.isEmpty()
                            ? freshModified : null;
                } else if (code == 206) {
                    String contentRange = response.header("Content-Range");
                    // Strict: 206 must carry a Content-Range starting exactly
                    // at our offset, ending at total-1, with the known total.
                    // Missing/mismatched headers mean the bytes cannot be
                    // trusted as a continuation of the partial file.
                    if (DownloadLogic.validateRangeResponse(code, contentRange,
                            offset, -1, task.totalBytes)
                            != DownloadLogic.RangeVerdict.OK) {
                        mgr.deleteQuietly(part);
                        task.downloaded.set(0);
                        task.totalBytes = -1;
                        task.etag = null;
                        task.lastModified = null;
                        task.contentMd5 = null;
                        throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                    }
                    long rangeTotal = mgr.parseRangeTotal(contentRange);
                    String respEtag = response.header("ETag");
                    String respModified = response.header("Last-Modified");
                    if (mgr.validatorChanged(task.etag, respEtag)
                            || mgr.validatorChanged(task.lastModified, respModified)) {
                        // Server ignored If-Range and sent bytes from a different
                        // representation: discard the partial file and restart.
                        task.notice = FastDownloadManager.NOTICE_REMOTE_CHANGED;
                        mgr.deleteQuietly(part);
                        task.downloaded.set(0);
                        task.etag = respEtag != null && !respEtag.isEmpty() ? respEtag : null;
                        task.lastModified = respModified != null && !respModified.isEmpty()
                                ? respModified : null;
                        task.totalBytes = rangeTotal > 0 ? rangeTotal : -1;
                        throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                    }
                    if (rangeTotal > 0 && task.totalBytes > 0
                            && rangeTotal != task.totalBytes) {
                        // Remote size changed under a resumed request: restart next attempt.
                        mgr.deleteQuietly(part);
                        task.downloaded.set(0);
                        task.totalBytes = rangeTotal;
                        task.etag = respEtag != null && !respEtag.isEmpty() ? respEtag : null;
                        task.lastModified = respModified != null && !respModified.isEmpty()
                                ? respModified : null;
                        throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                    }
                    if (rangeTotal > 0 && task.totalBytes <= 0) {
                        task.totalBytes = rangeTotal;
                    }
                } else if (code == 416) {
                    long size = part.isFile() ? part.length() : 0;
                    long rangeTotal = mgr.parseRangeTotal(response.header("Content-Range"));
                    if (rangeTotal >= 0 && task.totalBytes > 0
                            && rangeTotal != task.totalBytes) {
                        // The partial no longer matches the remote length.
                        mgr.deleteQuietly(part);
                        task.downloaded.set(0);
                        task.totalBytes = rangeTotal;
                        task.etag = null;
                        task.lastModified = null;
                        throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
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
                    mgr.deleteQuietly(part);
                    task.downloaded.set(0);
                    task.totalBytes = -1;
                    task.etag = null;
                    task.lastModified = null;
                    throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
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
                        throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                    }
                }
                long limit = task.totalBytes > 0 ? task.totalBytes - offset : -1;
                try (InputStream in = new BufferedInputStream(body.byteStream());
                     OutputStream out = new BufferedOutputStream(
                             new FileOutputStream(part, append), FastDownloadManager.BUFFER_SIZE)) {
                    copyStream(task, token, in, out, limit);
                }
                return part.length();
            }
        } finally {
            task.calls.remove(call);
        }
    }

    void downloadMulti(@NonNull FastDownloadManager.Task task, int token, @NonNull File dir,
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
                futures.add(mgr.ioPool.submit(() -> {
                    downloadRange(task, token, start, end, part, abort);
                    return null;
                }));
            } catch (RejectedExecutionException e) {
                abort.set(true);
                mgr.cancelCalls(task);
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
            mgr.cancelCalls(task);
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
            mgr.cancelCalls(task);
            for (Future<?> future : futures) {
                future.cancel(true);
            }
            awaitParts(futures);
            Thread.currentThread().interrupt();
            throw new IOException(FastDownloadManager.ERROR_CANCELED);
        }
    }

    static void awaitParts(@NonNull List<Future<?>> futures) {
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
    static Throwable pickPartFailure(@NonNull List<Future<?>> futures,
                                             @Nullable Throwable fallback) {
        Throwable chosen = fallback;
        boolean chosenCanceled = chosen != null && FastDownloadManager.ERROR_CANCELED.equals(chosen.getMessage());
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause == null) {
                    continue;
                }
                if (cause instanceof FastDownloadManager.RangeUnsupportedException) {
                    return cause;
                }
                boolean canceled = FastDownloadManager.ERROR_CANCELED.equals(cause.getMessage());
                if (chosen == null || (chosenCanceled && !canceled)) {
                    chosen = cause;
                    chosenCanceled = canceled;
                }
            } catch (Exception ignored) {
            }
        }
        return chosen;
    }

    void downloadRange(@NonNull FastDownloadManager.Task task, int token, long start, long end,
                               @NonNull File part, @NonNull AtomicBoolean abort)
            throws IOException {
        long expected = end - start + 1;
        IOException last = null;
        int failuresWithoutProgress = 0;
        long lastExisting = -1;
        for (int attempt = 0; attempt < FastDownloadManager.MAX_ATTEMPTS * 8; attempt++) {
            if (isStale(task, token) || abort.get()) {
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            long existing = part.isFile() ? part.length() : 0;
            if (existing > expected) {
                // A longer-than-range file is corrupt; discard it and start over.
                task.downloaded.addAndGet(-existing);
                mgr.deleteQuietly(part);
                existing = 0;
            }
            if (existing == expected) {
                return; // already fully fetched (resumed after mgr.pause/process death)
            }
            try {
                fetchRange(task, token, start, end, existing, part);
                if (part.length() != expected) {
                    throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                }
                return;
            } catch (FastDownloadManager.RangeUnsupportedException e) {
                throw e;
            } catch (IOException e) {
                if (isStale(task, token) || abort.get()) {
                    throw e;
                }
                last = e;
                long nowExisting = part.isFile() ? part.length() : 0;
                if (nowExisting > lastExisting && lastExisting >= 0) {
                    failuresWithoutProgress = 0;
                } else if (++failuresWithoutProgress
                        >= FastDownloadManager.MAX_ATTEMPTS) {
                    break;
                }
                lastExisting = nowExisting;
                sleepBackoff(failuresWithoutProgress);
            }
        }
        throw last != null ? last : new IOException("Part download failed");
    }

    /**
     * Fetches/appends one fixed byte range. {@code existing} bytes at the start of
     * {@code part} are reused, so interruption at any point resumes from the next
     * byte instead of re-downloading the whole range.
     */
    long fetchRange(@NonNull FastDownloadManager.Task task, int token, long start, long end,
                            long existing, @NonNull File part) throws IOException {
        long rangeStart = start + existing;
        Request.Builder requestBuilder = mgr.baseRequest(task)
                .header("Range", "bytes=" + rangeStart + "-" + end);
        String validator = mgr.firstValidator(task);
        if (validator != null) {
            requestBuilder.header("If-Range", mgr.cleanHeader(validator));
        }
        Call call = mgr.http.newCall(requestBuilder.build());
        task.calls.add(call);
        try {
            if (isStale(task, token)) {
                call.cancel();
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            try (Response response = call.execute()) {
                if (isStale(task, token)) {
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
                // A 200 here means the server ignored the Range header (or If-Range
                // detected a changed file); writing the full body into one part would
                // silently corrupt the merged file.
                if (response.code() == 200) {
                    throw new FastDownloadManager.RangeUnsupportedException("Range not supported");
                }
                if (response.code() == 416) {
                    throw new FastDownloadManager.RangeUnsupportedException("Range not satisfiable");
                }
                if (response.code() != 206) {
                    throw new IOException("HTTP " + response.code());
                }
                String contentRange = response.header("Content-Range");
                // Strict: Content-Range must exactly match the requested
                // start/end and the known total; a missing or shifted range
                // would splice wrong bytes into the merged file. Fall back
                // to a clean single-stream fetch instead.
                if (DownloadLogic.validateRangeResponse(response.code(), contentRange,
                        rangeStart, end, task.totalBytes)
                        != DownloadLogic.RangeVerdict.OK) {
                    throw new FastDownloadManager.RangeUnsupportedException(
                            "Unexpected range");
                }
                String respEtag = response.header("ETag");
                String respModified = response.header("Last-Modified");
                if (mgr.validatorChanged(task.etag, respEtag)
                        || mgr.validatorChanged(task.lastModified, respModified)) {
                    // If-Range was ignored by the server; continuing would splice bytes
                    // from two different file revisions. Fall back to a clean fetch.
                    throw new FastDownloadManager.RangeUnsupportedException("Remote file changed");
                }
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response");
                }
                long expectedRemaining = end - rangeStart + 1;
                long length = body.contentLength();
                if (length >= 0 && length != expectedRemaining) {
                    throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                }
                try (InputStream in = new BufferedInputStream(body.byteStream());
                     OutputStream out = new BufferedOutputStream(
                             new FileOutputStream(part, existing > 0), FastDownloadManager.BUFFER_SIZE)) {
                    copyStream(task, token, in, out, expectedRemaining);
                }
                return part.length();
            }
        } finally {
            task.calls.remove(call);
        }
    }

    long copyStream(@NonNull FastDownloadManager.Task task, int token, @NonNull InputStream in,
                            @NonNull OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[FastDownloadManager.BUFFER_SIZE];
        long copied = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (isStale(task, token)) {
                throw new IOException(FastDownloadManager.ERROR_CANCELED);
            }
            if (limit >= 0 && copied + read > limit) {
                throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
            }
            long waitMs = mgr.speedBucket.reserve(read, System.currentTimeMillis());
            if (waitMs > 0) {
                try {
                    Thread.sleep(Math.min(waitMs, 1000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
            }
            out.write(buffer, 0, read);
            copied += read;
            task.downloaded.addAndGet(read);
        }
        out.flush();
        return copied;
    }

    static void sleepBackoff(int attempt) {
        try {
            Thread.sleep(DownloadLogic.backoffMs(attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }


}
