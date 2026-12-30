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
final class DownloadPersistence {
    private final FastDownloadManager mgr;

    DownloadPersistence(FastDownloadManager mgr) {
        this.mgr = mgr;
    }

    // ------------------------------------------------------------------
    // Persistence / notifications
    // ------------------------------------------------------------------

    void loadTasks() {
        // Durable SQLite rows are the primary source. Add anything only present in the
        // legacy SharedPreferences snapshot (upgrade from older builds) and then mgr.remove
        // the old key so it can never resurrect a task deleted later.
        synchronized (mgr.tasks) {
            for (FastDownloadManager.Task task : mgr.store.loadTasks()) {
                if (mgr.tasks.size() >= FastDownloadManager.MAX_TASKS) {
                    break;
                }
                if (task.url != null && !task.url.isEmpty()) {
                    mgr.tasks.put(task.id, task);
                }
            }
        }
        String raw = mgr.prefs.getString(FastDownloadManager.KEY_TASKS, null);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        List<FastDownloadManager.Task> migrated = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            synchronized (mgr.tasks) {
                for (int i = 0; i < array.length() && mgr.tasks.size() < FastDownloadManager.MAX_TASKS; i++) {
                    JSONObject object = array.optJSONObject(i);
                    if (object == null) {
                        continue;
                    }
                    FastDownloadManager.Task task = FastDownloadManager.Task.fromJson(object,
                            mgr.isAutoResumeInterrupted());
                    if (task.url != null && !task.url.isEmpty() && !mgr.tasks.containsKey(task.id)) {
                        mgr.tasks.put(task.id, task);
                        migrated.add(task);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(FastDownloadManager.TAG, "Could not migrate download history", e);
        }
        for (FastDownloadManager.Task task : migrated) {
            saveTask(task);
        }
        mgr.prefs.edit().remove(FastDownloadManager.KEY_TASKS).apply();
    }

    /**
     * Writes a single task row durably. If the task has already been removed from
     * memory (e.g. its worker is unwinding after Remove/Clear), the late write is
     * dropped so it cannot resurrect a deleted row in the database.
     */
    void saveTask(@NonNull FastDownloadManager.Task task) {
        synchronized (mgr.tasks) {
            if (mgr.tasks.get(task.id) != task) {
                return;
            }
            mgr.store.upsert(task);
        }
    }

    void deleteTask(@Nullable String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        mgr.store.delete(id);
    }

    /**
     * Reconciles persisted task rows with the part files that actually survived the
     * previous process. Part bytes on disk are the source of truth for progress;
     * missing files reset the part layout so the worker downloads cleanly.
     */
    void reconcileWorkState() {
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            long previousDownloaded = task.downloaded.get();
            int previousParts = task.partsCount;
            synchronized (task) {
                task.workerRunning = false;
                task.cancelRequested = false;
                task.pauseRequested = false;
                task.speedBps = 0;
                if (task.status == FastDownloadManager.STATUS_QUEUED || task.status == FastDownloadManager.STATUS_PAUSED
                        || task.status == FastDownloadManager.STATUS_FAILED) {
                    File dir = mgr.workDir(task);
                    long onDisk = mgr.clampToTotal(task, mgr.partBytes(dir));
                    task.downloaded.set(onDisk);
                    if (task.partsCount > 0) {
                        task.partOffsets = DownloadWorkFiles.partOffsets(dir,
                                task.partsCount);
                    }
                    if (onDisk <= 0 && task.partsCount > 0) {
                        // The staged bytes vanished (e.g. user cleared app storage files)
                        // so the old part layout is no longer resumable.
                        task.partsCount = 0;
                    }
                }
            }
            if (task.downloaded.get() != previousDownloaded
                    || task.partsCount != previousParts
                    || task.status == FastDownloadManager.STATUS_QUEUED) {
                saveTask(task);
            }
        }
    }

    void pruneLocked() {
        if (mgr.tasks.size() < FastDownloadManager.MAX_TASKS) {
            return;
        }
        List<FastDownloadManager.Task> finished = new ArrayList<>();
        for (FastDownloadManager.Task task : mgr.tasks.values()) {
            if (!task.isActive()) {
                finished.add(task);
            }
        }
        Collections.sort(finished, (a, b) -> Long.compare(a.createdAt, b.createdAt));
        while (mgr.tasks.size() >= FastDownloadManager.MAX_TASKS && !finished.isEmpty()) {
            FastDownloadManager.Task removed = finished.remove(0);
            mgr.tasks.remove(removed.id);
            mgr.store.delete(removed.id);
            mgr.deleteWorkDir(removed);
        }
    }

    void ensureService() {
        mgr.lastServiceEnsureAt = SystemClock.elapsedRealtime();
        try {
            Intent intent = new Intent(mgr.appContext, DownloadService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mgr.appContext.startForegroundService(intent);
            } else {
                mgr.appContext.startService(intent);
            }
        } catch (Exception e) {
            Log.w(FastDownloadManager.TAG, "Could not start download service", e);
        }
    }

    void notifyChanged() {
        if (!mgr.notifyPending.compareAndSet(false, true)) {
            return;
        }
        mgr.mainHandler.post(() -> {
            mgr.notifyPending.set(false);
            // If the foreground service died (or never started), mgr.retry it while
            // work is active, throttled so progress ticks don't spam starts.
            if (mgr.getActiveCount() > 0
                    && SystemClock.elapsedRealtime() - mgr.lastServiceEnsureAt > 15000) {
                ensureService();
            }
            for (FastDownloadManager.Listener listener : mgr.listeners) {
                try {
                    listener.onDownloadsChanged();
                } catch (Exception ignored) {
                }
            }
        });
    }


}
