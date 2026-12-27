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
final class DownloadFileHelpers {
    private DownloadFileHelpers() {}

    static boolean isHttpUrl(@Nullable String url) {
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
            return ("mgr.http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && host != null && !host.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    @NonNull
    static String hostOf(@Nullable String url) {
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
    static String cleanHeader(@NonNull String value) {
        return value.replace("\r", "").replace("\n", "").trim();
    }

    /** Strips parameters: "video/mp4; codecs=..." -> "video/mp4". */
    @Nullable
    static String cleanMime(@Nullable String mime) {
        if (mime == null) {
            return null;
        }
        int semi = mime.indexOf(';');
        String cleaned = (semi >= 0 ? mime.substring(0, semi) : mime)
                .trim().toLowerCase(Locale.ROOT);
        return cleaned.isEmpty() ? null : cleaned;
    }

    /** Returns the first byte offset of a "bytes START-END/TOTAL" header, or -1. */
    static long parseRangeStart(@Nullable String contentRange) {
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
    static String describe(@NonNull Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            return "Download failed";
        }
        // Exception text can embed the full (signed) URL; keep it out of UI/logs.
        return message.replaceAll("https?://\\S+", "(link)");
    }

    static boolean hasFileExtension(@Nullable String name) {
        if (name == null) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 && dot < name.length() - 1 && name.length() - dot <= 17;
    }

    @NonNull
    static String sanitizeFileName(@Nullable String input) {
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
    static String truncateUtf8(@NonNull String name, int maxBytes) {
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
    static File uniqueFile(@NonNull File dir, @NonNull String name)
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
    static String guessMime(@NonNull String name) {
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

    static void deleteQuietly(@Nullable File file) {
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

    static void deleteRecursive(@Nullable File file) {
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


}
