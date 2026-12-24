package com.mt.browser;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * JSON backup format and file helpers for bookmarks and history.
 *
 * <p>Exports are JSON objects with a format marker so importing the wrong file type
 * (history file into bookmarks, or an unrelated JSON file) fails clearly. Plain JSON
 * arrays are also accepted for hand-made backup files.</p>
 */
public final class BackupUtils {

    /** Hard cap so a huge picker file cannot exhaust memory. */
    public static final long MAX_BACKUP_BYTES = 20L * 1024L * 1024L;

    private static final String FORMAT_BOOKMARKS = "mt-browser-bookmarks";
    private static final String FORMAT_HISTORY = "mt-browser-history";
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_BOOKMARKS = 5000;
    private static final int MAX_HISTORY_ENTRIES = 10000;
    private static final int MAX_TITLE_LENGTH = 512;
    private static final int MAX_URL_LENGTH = 8192;

    private BackupUtils() {
    }

    /** Thrown when the file is valid JSON for the other backup type. */
    public static final class WrongBackupTypeException extends Exception {
        public WrongBackupTypeException() {
            super("Wrong backup type");
        }
    }

    @NonNull
    public static String encodeBookmarks(@NonNull List<BookmarkStore.Bookmark> bookmarks)
            throws JSONException {
        JSONObject root = new JSONObject();
        root.put("format", FORMAT_BOOKMARKS);
        root.put("version", FORMAT_VERSION);
        root.put("exportedAt", System.currentTimeMillis());
        JSONArray array = new JSONArray();
        for (BookmarkStore.Bookmark bookmark : bookmarks) {
            if (bookmark == null || bookmark.url == null || bookmark.url.trim().isEmpty()) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("title", bookmark.title == null ? "" : bookmark.title);
            item.put("url", bookmark.url);
            array.put(item);
        }
        root.put("bookmarks", array);
        return root.toString(2);
    }

    @NonNull
    public static String encodeHistory(@NonNull List<HistoryStore.HistoryItem> items)
            throws JSONException {
        JSONObject root = new JSONObject();
        root.put("format", FORMAT_HISTORY);
        root.put("version", FORMAT_VERSION);
        root.put("exportedAt", System.currentTimeMillis());
        JSONArray array = new JSONArray();
        for (HistoryStore.HistoryItem history : items) {
            if (history == null || history.incognito
                    || history.url == null || history.url.trim().isEmpty()) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("title", history.title == null ? "" : history.title);
            item.put("url", history.url);
            item.put("visitTime", history.visitTime);
            item.put("visitCount", history.visitCount);
            array.put(item);
        }
        root.put("history", array);
        return root.toString(2);
    }

    @NonNull
    public static List<BookmarkStore.Bookmark> decodeBookmarks(@NonNull String json)
            throws JSONException, WrongBackupTypeException {
        String text = cleanInput(json);
        JSONArray array;
        if (text.startsWith("[")) {
            array = new JSONArray(text);
        } else {
            JSONObject root = new JSONObject(text);
            String format = root.optString("format", "");
            if (FORMAT_HISTORY.equals(format) || (!root.has("bookmarks") && root.has("history"))) {
                throw new WrongBackupTypeException();
            }
            array = root.optJSONArray("bookmarks");
            if (array == null) {
                throw new JSONException("Missing bookmarks array");
            }
        }

        List<BookmarkStore.Bookmark> result = new ArrayList<>();
        for (int i = 0; i < array.length() && result.size() < MAX_BOOKMARKS; i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String url = cleanHttpUrl(item.optString("url",
                    item.optString("href", "")));
            if (url == null) {
                continue;
            }
            String title = cleanTitle(item.optString("title",
                    item.optString("name", "")), url);
            result.add(new BookmarkStore.Bookmark("imported-" + i, title, url));
        }
        return result;
    }

    @NonNull
    public static List<HistoryStore.HistoryItem> decodeHistory(@NonNull String json)
            throws JSONException, WrongBackupTypeException {
        String text = cleanInput(json);
        JSONArray array;
        if (text.startsWith("[")) {
            array = new JSONArray(text);
        } else {
            JSONObject root = new JSONObject(text);
            String format = root.optString("format", "");
            if (FORMAT_BOOKMARKS.equals(format) || (!root.has("history") && root.has("bookmarks"))) {
                throw new WrongBackupTypeException();
            }
            array = root.optJSONArray("history");
            if (array == null) {
                throw new JSONException("Missing history array");
            }
        }

        List<HistoryStore.HistoryItem> result = new ArrayList<>();
        for (int i = 0; i < array.length() && result.size() < MAX_HISTORY_ENTRIES; i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String url = cleanHttpUrl(item.optString("url",
                    item.optString("href", "")));
            if (url == null) {
                continue;
            }
            long visitTime = item.optLong("visitTime", item.optLong("visit_time", 0L));
            if (visitTime <= 0L) {
                continue;
            }
            int visitCount = item.optInt("visitCount", item.optInt("visit_count", 1));
            if (visitCount < 1) {
                visitCount = 1;
            }
            String title = cleanTitle(item.optString("title",
                    item.optString("name", "")), url);
            result.add(new HistoryStore.HistoryItem(0L, title, url, visitTime,
                    visitCount, false));
        }
        return result;
    }

    public static void writeText(@NonNull Context context, @NonNull Uri uri,
                                 @NonNull String text) throws IOException {
        OutputStream out = null;
        try {
            out = context.getContentResolver().openOutputStream(uri, "wt");
        } catch (Exception ignored) {
            // Some document providers do not accept "wt"; fall back to "w" below.
        }
        if (out == null) {
            out = context.getContentResolver().openOutputStream(uri, "w");
        }
        if (out == null) {
            throw new IOException("Cannot open output file");
        }
        try (OutputStream stream = out) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
            stream.flush();
        }
    }

    @NonNull
    public static String readText(@NonNull Context context, @NonNull Uri uri, long maxBytes)
            throws IOException {
        InputStream in = context.getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("Cannot open input file");
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long total = 0L;
            int read;
            while ((read = stream.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Backup file is too large");
                }
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @NonNull
    private static String cleanInput(@NonNull String json) throws JSONException {
        String text = json.trim();
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1).trim();
        }
        if (text.isEmpty()) {
            throw new JSONException("Empty backup file");
        }
        return text;
    }

    @Nullable
    private static String cleanHttpUrl(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String url = raw.trim();
        if (url.isEmpty() || url.length() > MAX_URL_LENGTH) {
            return null;
        }
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) {
                return null;
            }
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            return url;
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    private static String cleanTitle(@Nullable String title, @NonNull String fallbackUrl) {
        String value = title == null ? "" : title.replace('\n', ' ').replace('\r', ' ').trim();
        if (value.isEmpty()) {
            value = fallbackUrl;
        }
        if (value.length() > MAX_TITLE_LENGTH) {
            value = value.substring(0, MAX_TITLE_LENGTH);
        }
        return value;
    }
}
