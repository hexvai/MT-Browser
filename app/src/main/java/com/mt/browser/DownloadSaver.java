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
final class DownloadSaver {
    final FastDownloadManager mgr;

    DownloadSaver(FastDownloadManager mgr) {
        this.mgr = mgr;
    }

    void mergeParts(@NonNull FastDownloadManager.Task task, int token, @NonNull File dir,
                            @NonNull File merged, int expectedParts) throws IOException {
        try (OutputStream out = new BufferedOutputStream(
                new FileOutputStream(merged), FastDownloadManager.BUFFER_SIZE)) {
            for (int i = 0; i < expectedParts; i++) {
                if (DownloadEngine.isStale(task, token)) {
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
                File part = new File(dir, "part_" + i);
                if (!part.isFile()) {
                    throw new IOException("Missing part " + i);
                }
                try (InputStream in = new BufferedInputStream(
                        new FileInputStream(part), FastDownloadManager.BUFFER_SIZE)) {
                    byte[] buffer = new byte[FastDownloadManager.BUFFER_SIZE];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (DownloadEngine.isStale(task, token)) {
                            throw new IOException(FastDownloadManager.ERROR_CANCELED);
                        }
                        out.write(buffer, 0, read);
                    }
                }
            }
            out.flush();
        }
    }

    @NonNull
    Uri saveToDownloads(@NonNull FastDownloadManager.Task task, int token, @NonNull File source)
            throws IOException {
        String name = mgr.sanitizeFileName(task.fileName);
        task.fileName = name;
        String mime = mgr.cleanMime(task.mimeType);
        if (mime == null || mime.contains("*")
                || "application/octet-stream".equals(mime)) {
            mime = mgr.guessMime(name);
        }
        task.mimeType = mime;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    mgr.isFolderByType()
                            ? Environment.DIRECTORY_DOWNLOADS + "/MT Browser/"
                                    + SmartDownload.folderFor(name, mime)
                            : Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = null;
            try {
                uri = mgr.appContext.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    // A null insert is a real failure, not a reason to silently
                    // hide the file in app-storage.
                    throw new IOException("Cannot create file in Downloads");
                }
                try (OutputStream out = mgr.appContext.getContentResolver()
                        .openOutputStream(uri)) {
                    if (out == null) {
                        throw new IOException("Cannot open Downloads output");
                    }
                    if (copyFile(task, token, source, out) != source.length()) {
                        throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
                    }
                }
                if (DownloadEngine.isStale(task, token)) {
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                int updated = mgr.appContext.getContentResolver()
                        .update(uri, done, null, null);
                if (updated <= 0) {
                    throw new IOException("Cannot publish file in Downloads");
                }
                return uri;
            } catch (IOException e) {
                if (uri != null) {
                    mgr.deleteSaved(uri);
                }
                throw e;
            } catch (Exception e) {
                if (uri != null) {
                    mgr.deleteSaved(uri);
                }
                Log.w(FastDownloadManager.TAG, "MediaStore save failed, falling back to app storage");
            }
        }

        File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (mgr.isFolderByType() && dir != null) {
            dir = new File(dir, "MT Browser/" + SmartDownload.folderFor(name, mime));
        }
        if (dir == null || (!dir.exists() && !dir.mkdirs()) || !dir.canWrite()) {
            dir = mgr.appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        }
        if (dir == null) {
            dir = new File(mgr.appContext.getFilesDir(), "downloads");
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create Downloads folder");
        }
        File out = mgr.uniqueFile(dir, name);
        try (OutputStream stream = new BufferedOutputStream(
                new FileOutputStream(out), FastDownloadManager.BUFFER_SIZE)) {
            if (copyFile(task, token, source, stream) != source.length()) {
                throw new IOException(FastDownloadManager.ERROR_INCOMPLETE);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        if (DownloadEngine.isStale(task, token)) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IOException(FastDownloadManager.ERROR_CANCELED);
        }
        try {
            return FileProvider.getUriForFile(mgr.appContext,
                    mgr.appContext.getPackageName() + ".fileprovider", out);
        } catch (Exception e) {
            return Uri.fromFile(out);
        }
    }

    static long copyFile(@NonNull FastDownloadManager.Task task, int token, @NonNull File source,
                                 @NonNull OutputStream out) throws IOException {
        long copied = 0;
        try (InputStream in = new BufferedInputStream(
                new FileInputStream(source), FastDownloadManager.BUFFER_SIZE)) {
            byte[] buffer = new byte[FastDownloadManager.BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (DownloadEngine.isStale(task, token)) {
                    throw new IOException(FastDownloadManager.ERROR_CANCELED);
                }
                out.write(buffer, 0, read);
                copied += read;
            }
        }
        out.flush();
        return copied;
    }



}
