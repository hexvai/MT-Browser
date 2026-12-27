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
final class DownloadWorkFiles {
    final FastDownloadManager mgr;

    DownloadWorkFiles(FastDownloadManager mgr) {
        this.mgr = mgr;
    }

    // ------------------------------------------------------------------
    // Persistent work files (mgr.resume across mgr.pause / process death)
    // ------------------------------------------------------------------

    @NonNull
    File workRoot() {
        return new File(mgr.appContext.getFilesDir(), FastDownloadManager.WORK_ROOT);
    }

    @NonNull
    File workDir(@NonNull FastDownloadManager.Task task) {
        return new File(workRoot(), task.id);
    }

    void deleteWorkDir(@NonNull FastDownloadManager.Task task) {
        mgr.deleteRecursive(workDir(task));
    }

    /** Deletes staged bytes for {@code task} (parts + merged copy) but keeps the folder. */
    void resetWorkDir(@NonNull File dir, @NonNull FastDownloadManager.Task task) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName();
                if ("merged".equals(name) || name.startsWith("part_")) {
                    mgr.deleteRecursive(file);
                }
            }
        }
        synchronized (task) {
            task.partsCount = 0;
            task.downloaded.set(0);
        }
    }

    /** Total bytes currently stored in part_N files (bounded to the task total). */
    static long partBytes(@Nullable File dir) {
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
    static int partIndex(@Nullable String name) {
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
    static int inferLegacyPartsCount(@NonNull File dir, long totalBytes) {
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

    void pruneExtraParts(@NonNull File dir, int parts) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            int index = partIndex(file.getName());
            if (index >= parts) {
                mgr.deleteRecursive(file);
            }
        }
    }

    static long clampToTotal(@NonNull FastDownloadManager.Task task, long bytes) {
        long total = task.totalBytes;
        if (total > 0 && bytes > total) {
            return total;
        }
        return Math.max(0, bytes);
    }

    /** Removes work folders that no longer belong to any resumable task. */
    void cleanupStaleWorkDirs() {
        File root = workRoot();
        File[] dirs = root.listFiles();
        if (dirs == null) {
            return;
        }
        for (File dir : dirs) {
            if (!dir.isDirectory()) {
                continue;
            }
            FastDownloadManager.Task owner = mgr.getTask(dir.getName());
            if (owner == null || owner.status == FastDownloadManager.STATUS_COMPLETED
                    || owner.status == FastDownloadManager.STATUS_CANCELED) {
                mgr.deleteRecursive(dir);
            }
        }
    }

    /**
     * Re-schedules downloads that were queued/running when the process died, plus
     * Wi-Fi-held downloads when the network now allows them. User-paused mgr.tasks stay
     * paused (with their partial bytes) until the user taps Resume.
     */
    void resumeRecoveredTasks() {
        List<FastDownloadManager.Task> recovered = new ArrayList<>();
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.status == FastDownloadManager.STATUS_QUEUED) {
                recovered.add(task);
            } else if (task.isWaitingForWifi() && !mgr.shouldWaitForWifi()) {
                // Held for Wi-Fi before the process died, but an unmetered
                // network (or Wi-Fi-only off) is available now. User-paused
                // mgr.tasks are never recovered here.
                recovered.add(task);
            }
        }
        for (FastDownloadManager.Task task : recovered) {
            // mgr.enqueueRun re-checks Wi-Fi-only, so a queued task recovered on a
            // metered network becomes waiting-for-Wi-Fi instead of running.
            mgr.enqueueRun(task);
        }
    }

    @NonNull
    static String normalizeValidator(@NonNull String value) {
        String v = value.trim();
        if (v.startsWith("W/") || v.startsWith("w/")) {
            v = v.substring(2).trim();
        }
        return v;
    }

    /** True when both the saved and the freshly probed validator are known and differ. */
    static boolean validatorChanged(@Nullable String saved, @Nullable String current) {
        if (saved == null || saved.isEmpty() || current == null || current.isEmpty()) {
            return false; // unknown validators can never prove the file changed
        }
        return !normalizeValidator(saved).equals(normalizeValidator(current));
    }

    @Nullable
    static String firstValidator(@NonNull FastDownloadManager.Task task) {
        if (task.etag != null && !task.etag.isEmpty()) {
            return task.etag;
        }
        if (task.lastModified != null && !task.lastModified.isEmpty()) {
            return task.lastModified;
        }
        return null;
    }

    /** "-1" or "/TOTAL" tail of a Content-Range header, or -1 when unknown. */
    static long parseRangeTotal(@Nullable String contentRange) {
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

    static void cancelCalls(@NonNull List<Call> calls) {
        for (Call call : calls) {
            try {
                call.cancel();
            } catch (Exception ignored) {
            }
        }
    }

    static void cancelCalls(@NonNull FastDownloadManager.Task task) {
        cancelCalls(new ArrayList<>(task.calls));
    }

    /** Checks the cache volume (parts + merged copy) and the Downloads volume (final copy). */
    boolean hasEnoughSpace(long totalBytes) {
        long payload = totalBytes > 0 ? totalBytes : 64L * 1024L * 1024L;
        long cacheNeeded = payload * 2 + FastDownloadManager.STORAGE_HEADROOM;
        long targetNeeded = payload + FastDownloadManager.STORAGE_HEADROOM;
        try {
            StatFs cache = new StatFs(mgr.appContext.getFilesDir().getAbsolutePath());
            if (cache.getAvailableBytes() < cacheNeeded) {
                return false;
            }
        } catch (Exception ignored) {
            // Can't measure: let the write mgr.fail later instead of blocking the download.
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
    Request.Builder baseRequest(@NonNull FastDownloadManager.Task task) {
        String requestUrl = task.finalUrl != null && mgr.isHttpUrl(task.finalUrl)
                ? task.finalUrl : task.url;
        Request.Builder builder = new Request.Builder()
                .url(requestUrl)
                .tag(mgr.hostOf(task.url))
                .header("Accept", "*/*")
                .header("Accept-Encoding", "identity");
        if (task.userAgent != null && !task.userAgent.isEmpty()) {
            builder.header("User-Agent", mgr.cleanHeader(task.userAgent));
        } else {
            builder.header("User-Agent", "Mozilla/5.0 (Linux; Android 13) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0.0.0 Mobile Safari/537.36");
        }
        if (task.cookie != null && !task.cookie.isEmpty()) {
            builder.header("Cookie", mgr.cleanHeader(task.cookie));
        }
        if (task.referer != null && !task.referer.isEmpty()) {
            builder.header("Referer", mgr.cleanHeader(task.referer));
        }
        for (Map.Entry<String, String> header : task.extraHeaders.entrySet()) {
            try {
                builder.header(header.getKey(), header.getValue());
            } catch (IllegalArgumentException ignored) {
                // Skip a malformed captured header instead of failing the download.
            }
        }
        if (mgr.appContext.getSharedPreferences(FastDownloadManager.BROWSER_PREFS, Context.MODE_PRIVATE)
                .getBoolean(FastDownloadManager.KEY_DNT, false)) {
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
    static Map<String, String> sanitizeExtraHeaders(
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
            value = DownloadFileHelpers.cleanHeader(value);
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


}
