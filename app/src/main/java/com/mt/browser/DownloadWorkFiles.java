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
     * Re-schedules downloads the user opted to auto-resume (queued after
     * restore), connectivity-paused downloads when the network is back, and
     * Wi-Fi-held downloads when the network now allows them. Interrupted and
     * user-paused tasks stay paused until the user taps Resume.
     */
    void resumeRecoveredTasks() {
        List<FastDownloadManager.Task> recovered = new ArrayList<>();
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.status == FastDownloadManager.STATUS_QUEUED) {
                recovered.add(task);
            } else if (task.isWaitingForNetwork() && mgr.isOnline()) {
                // Connectivity-paused before process death, network is back.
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
        return DownloadLogic.normalizeValidator(value);
    }

    /** True when both the saved and the freshly probed validator are known and differ. */
    static boolean validatorChanged(@Nullable String saved, @Nullable String current) {
        return DownloadLogic.validatorChanged(saved, current);
    }

    /**
     * If-Range validator: a weak ETag is never sent (RFC 9110), so a weak
     * ETag falls back to Last-Modified, and with neither the resume relies
     * on strict Content-Range validation alone.
     */
    @Nullable
    static String firstValidator(@NonNull FastDownloadManager.Task task) {
        return DownloadLogic.ifRangeValidator(task.etag, task.lastModified);
    }

    /** Current part-file lengths as the persisted offset snapshot. */
    @NonNull
    static String partOffsets(@Nullable File dir, int parts) {
        if (dir == null || parts <= 0) {
            return "";
        }
        long[] offsets = new long[parts];
        for (int i = 0; i < parts; i++) {
            File part = new File(dir, "part_" + i);
            offsets[i] = part.isFile() ? part.length() : 0;
        }
        return DownloadLogic.encodeOffsets(offsets);
    }

    /**
     * Streams {@code file} once computing {SHA-256 hex, MD5 Base64}.
     * Returns nulls on IO failure so the caller can fail the download
     * instead of saving an unverified file.
     */
    @NonNull
    static String[] checksums(@NonNull File file) {
        try {
            java.security.MessageDigest sha =
                    java.security.MessageDigest.getInstance("SHA-256");
            java.security.MessageDigest md5 =
                    java.security.MessageDigest.getInstance("MD5");
            byte[] buffer = new byte[FastDownloadManager.BUFFER_SIZE];
            try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    sha.update(buffer, 0, read);
                    md5.update(buffer, 0, read);
                }
            }
            return new String[]{DownloadLogic.hex(sha.digest()),
                    DownloadLogic.base64Encode(md5.digest())};
        } catch (Exception e) {
            return new String[]{null, null};
        }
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

    /**
     * Free-space check before start/resume: remaining payload (+ merged copy
     * for multi-part) + headroom on the app-storage volume, full file +
     * headroom on the Downloads volume. Unmeasurable volumes never block.
     */
    boolean hasEnoughSpace(long totalBytes, long alreadyDownloaded, boolean multiPart) {
        return DownloadLogic.storageOk(freeBytes(mgr.appContext.getFilesDir()),
                freeBytes(downloadsDir()), totalBytes, alreadyDownloaded, multiPart,
                FastDownloadManager.STORAGE_HEADROOM);
    }

    /** Clear storage error with the numbers, e.g. "need 500 MB, 120 MB free". */
    @NonNull
    String storageError(long totalBytes, long alreadyDownloaded, boolean multiPart) {
        long needWork = DownloadLogic.neededOnWorkVolume(totalBytes,
                alreadyDownloaded, multiPart, FastDownloadManager.STORAGE_HEADROOM);
        long freeWork = freeBytes(mgr.appContext.getFilesDir());
        long needTarget = DownloadLogic.neededOnTargetVolume(totalBytes,
                FastDownloadManager.STORAGE_HEADROOM);
        long freeTarget = freeBytes(downloadsDir());
        long need = needWork;
        long free = freeWork;
        if (freeTarget >= 0 && freeTarget < needTarget
                && (freeWork < 0 || freeWork >= needWork)) {
            need = needTarget;
            free = freeTarget;
        }
        return FastDownloadManager.ERROR_STORAGE + " (need " + formatBytes(need)
                + ", " + formatBytes(Math.max(0, free)) + " free)";
    }

    private static long freeBytes(@Nullable File dir) {
        try {
            File existing = dir;
            while (existing != null && !existing.exists()) {
                existing = existing.getParentFile();
            }
            return existing == null ? -1
                    : new StatFs(existing.getAbsolutePath()).getAvailableBytes();
        } catch (Exception e) {
            return -1;
        }
    }

    @Nullable
    private static File downloadsDir() {
        try {
            return Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024) {
            return (bytes / 1024) + " KB";
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024));
        }
        return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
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
