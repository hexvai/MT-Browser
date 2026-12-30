package com.mt.browser;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HistoryStore implements Repositories.HistoryRepository {

    private static final String DATABASE_NAME = "history.db";
    private static final int DATABASE_VERSION = 2;
    private static final String TABLE_HISTORY = "history";
    private static final int MAX_ENTRIES = 5000;

    /** Number of rows fetched per "page" in the history sheet. */
    public static final int PAGE_SIZE = 100;

    private static final String[] COLUMNS = {
            "_id", "title", "url", "visit_time", "visit_count", "incognito"
    };

    private static final String CREATE_TABLE =
            "CREATE TABLE " + TABLE_HISTORY + " (" +
                    "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "title TEXT NOT NULL," +
                    "url TEXT NOT NULL," +
                    "visit_time INTEGER NOT NULL," +
                    "visit_count INTEGER DEFAULT 1," +
                    "incognito INTEGER DEFAULT 0," +
                    "profile TEXT NOT NULL DEFAULT 'default'" +
                    ")";

    private static final String INDEX_URL_TIME = "CREATE INDEX idx_history_url_time ON " + TABLE_HISTORY + "(url, visit_time)";
    private static final String INDEX_TIME = "CREATE INDEX idx_history_time ON " + TABLE_HISTORY +"(visit_time DESC)";

    private final DbHelper dbHelper;
    private final Context app;

    /** History rows are scoped to the active browser profile (Phase 2). */
    private String profileId() {
        return BrowserProfiles.activeId(app);
    }
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public interface HistoryCallback<T> {
        void onResult(@Nullable T result);
    }

    public static class HistoryItem {
        public final long id;
        public final String title;
        public final String url;
        public final long visitTime;
        public final int visitCount;
        public final boolean incognito;

        public HistoryItem(long id, String title, String url, long visitTime, int visitCount, boolean incognito) {
            this.id = id;
            this.title = title;
            this.url = url;
            this.visitTime = visitTime;
            this.visitCount = visitCount;
            this.incognito = incognito;
        }
    }

    public static class GroupedHistory {
        public final String header;
        public final List<HistoryItem> items;

        public GroupedHistory(String header, List<HistoryItem> items) {
            this.header = header;
            this.items = items;
        }
    }

    private static class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context context) {
            super(context, DATABASE_NAME, null, DATABASE_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL(CREATE_TABLE);
            db.execSQL(INDEX_URL_TIME);
            db.execSQL(INDEX_TIME);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (oldVersion < 2) {
                // Phase 2: per-profile history; existing rows belong to Default.
                try {
                    db.execSQL("ALTER TABLE " + TABLE_HISTORY
                            + " ADD COLUMN profile TEXT NOT NULL DEFAULT 'default'");
                } catch (Exception ignored) {
                }
            }
        }
    }

    public HistoryStore(@NonNull Context context) {
        app = context.getApplicationContext();
        this.dbHelper = new DbHelper(app);
    }

    /** Deletes every history row of a profile (profile deletion). */
    public void deleteProfileHistory(@NonNull String profileId) {
        executor.execute(() -> {
            try {
                dbHelper.getWritableDatabase().delete(TABLE_HISTORY,
                        "profile = ?", new String[]{profileId});
            } catch (Exception ignored) {
            }
        });
    }

    public void addVisit(@NonNull String title, @NonNull String url, boolean incognito) {
        if (url == null || url.isEmpty() || incognito) {
            return;
        }
        final String profile = profileId();
        executor.execute(() -> {
            SQLiteDatabase db = dbHelper.getWritableDatabase();
            Cursor cursor = null;
            try {
                db.beginTransaction();
                long now = System.currentTimeMillis();

                // Check for duplicate within 5 seconds (same profile only).
                String selection = "url = ? AND visit_time > ? AND profile = ?";
                String[] selectionArgs = {url, String.valueOf(now - 5000), profile};
                cursor = db.query(TABLE_HISTORY, new String[]{"_id", "visit_count", "visit_time"},
                        selection, selectionArgs, null, null, "visit_time DESC", "1");

                if (cursor.moveToFirst()) {
                    long id = cursor.getLong(0);
                    int count = cursor.getInt(1) + 1;
                    ContentValues values = new ContentValues();
                    values.put("visit_count", count);
                    values.put("visit_time", now);
                    if (title != null && !title.isEmpty()) {
                        values.put("title", title);
                    }
                    db.update(TABLE_HISTORY, values, "_id = ?", new String[]{String.valueOf(id)});
                } else {
                    ContentValues values = new ContentValues();
                    values.put("title", title != null && !title.isEmpty() ? title : url);
                    values.put("url", url);
                    values.put("visit_time", now);
                    values.put("visit_count", 1);
                    values.put("incognito", 0);
                    values.put("profile", profile);
                    db.insert(TABLE_HISTORY, null, values);

                    enforceMaxEntries(db, profile);
                }
                db.setTransactionSuccessful();
            } catch (Exception ignored) {
                // A failed history write must never break browsing.
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
                try {
                    db.endTransaction();
                } catch (Exception ignored) {
                    // Nothing to do.
                }
            }
        });
    }

    private void enforceMaxEntries(SQLiteDatabase db, String profile) {
        Cursor cursor = null;
        try {
            cursor = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_HISTORY
                    + " WHERE profile = ?", new String[]{profile});
            if (cursor.moveToFirst()) {
                int count = cursor.getInt(0);
                if (count > MAX_ENTRIES) {
                    int toDelete = count - MAX_ENTRIES;
                    db.delete(TABLE_HISTORY,
                            "_id IN (SELECT _id FROM " + TABLE_HISTORY
                                    + " WHERE profile = ?"
                                    + " ORDER BY visit_time ASC LIMIT " + toDelete + ")",
                            new String[]{profile});
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * Loads one page of non-incognito history, newest first, grouped by day.
     * Pass {@code offset = 0} for the first page and increase it by {@link #PAGE_SIZE}.
     */
    public void getHistoryPage(int limit, int offset, @NonNull HistoryCallback<List<GroupedHistory>> callback) {
        final int safeLimit = limit <= 0 ? PAGE_SIZE : Math.min(limit, MAX_ENTRIES);
        final int safeOffset = Math.max(0, offset);
        executor.execute(() -> {
            SQLiteDatabase db = dbHelper.getReadableDatabase();
            List<GroupedHistory> grouped = new ArrayList<>();
            Cursor cursor = null;
            try {
                cursor = db.query(TABLE_HISTORY, COLUMNS,
                        "incognito = 0 AND profile = ?",
                        new String[]{profileId()},
                        null, null, "visit_time DESC",
                        safeLimit + " OFFSET " + safeOffset);
                grouped = groupCursor(cursor);
            } catch (Exception ignored) {
                // Return whatever was collected.
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
            List<GroupedHistory> result = grouped;
            mainHandler.post(() -> callback.onResult(result));
        });
    }

    /**
     * Backwards-compatible unlimited load. New UI code should use
     * {@link #getHistoryPage(int, int, HistoryCallback)} instead.
     */
    public void getAllHistory(@NonNull HistoryCallback<List<GroupedHistory>> callback) {
        getHistoryPage(MAX_ENTRIES, 0, callback);
    }

    @NonNull
    private static List<GroupedHistory> groupCursor(@Nullable Cursor cursor) {
        List<GroupedHistory> grouped = new ArrayList<>();
        if (cursor == null || !cursor.moveToFirst()) {
            return grouped;
        }

        long currentDayStart = -1;
        List<HistoryItem> currentGroup = null;
        String currentHeader = null;

        do {
            HistoryItem item = new HistoryItem(
                    cursor.getLong(0),
                    cursor.getString(1),
                    cursor.getString(2),
                    cursor.getLong(3),
                    cursor.getInt(4),
                    cursor.getInt(5) == 1
            );

            long dayStart = getDayStart(item.visitTime);
            if (dayStart != currentDayStart) {
                if (currentGroup != null && !currentGroup.isEmpty()) {
                    grouped.add(new GroupedHistory(currentHeader, currentGroup));
                }
                currentDayStart = dayStart;
                currentGroup = new ArrayList<>();
                currentHeader = formatDayHeader(dayStart);
            }
            currentGroup.add(item);
        } while (cursor.moveToNext());

        if (currentGroup != null && !currentGroup.isEmpty()) {
            grouped.add(new GroupedHistory(currentHeader, currentGroup));
        }
        return grouped;
    }

    public void searchHistory(@NonNull String query, @NonNull HistoryCallback<List<HistoryItem>> callback) {
        if (query == null || query.trim().isEmpty()) {
            callback.onResult(new ArrayList<>());
            return;
        }
        final String searchArg = "%" + escapeLike(query.trim()) + "%";
        executor.execute(() -> {
            SQLiteDatabase db = dbHelper.getReadableDatabase();
            List<HistoryItem> results = new ArrayList<>();
            Cursor cursor = null;
            try {
                String selection = "(title LIKE ? ESCAPE '\\' OR url LIKE ? ESCAPE '\\')"
                        + " AND incognito = 0 AND profile = ?";
                String[] selectionArgs = {searchArg, searchArg, profileId()};
                cursor = db.query(TABLE_HISTORY, COLUMNS, selection, selectionArgs,
                        null, null, "visit_time DESC", "200");

                if (cursor.moveToFirst()) {
                    do {
                        results.add(new HistoryItem(
                                cursor.getLong(0),
                                cursor.getString(1),
                                cursor.getString(2),
                                cursor.getLong(3),
                                cursor.getInt(4),
                                cursor.getInt(5) == 1
                        ));
                    } while (cursor.moveToNext());
                }
            } catch (Exception ignored) {
                // Return whatever was collected.
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
            List<HistoryItem> result = results;
            mainHandler.post(() -> callback.onResult(result));
        });
    }

    /**
     * Escapes LIKE metacharacters so a query of "100%" searches for a literal
     * percent sign instead of acting as a wildcard.
     */
    @NonNull
    private static String escapeLike(@NonNull String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    /**
     * Returns all non-incognito history entries (newest first, up to the stored limit)
     * for backup export. Callback runs on the main thread.
     */
    public void getHistoryForExport(@NonNull HistoryCallback<List<HistoryItem>> callback) {
        executor.execute(() -> {
            SQLiteDatabase db = dbHelper.getReadableDatabase();
            List<HistoryItem> items = new ArrayList<>();
            Cursor cursor = null;
            try {
                cursor = db.query(TABLE_HISTORY, COLUMNS,
                        "incognito = 0 AND profile = ?",
                        new String[]{profileId()},
                        null, null, "visit_time DESC", String.valueOf(MAX_ENTRIES));
                if (cursor.moveToFirst()) {
                    do {
                        items.add(new HistoryItem(
                                cursor.getLong(0),
                                cursor.getString(1),
                                cursor.getString(2),
                                cursor.getLong(3),
                                cursor.getInt(4),
                                cursor.getInt(5) == 1
                        ));
                    } while (cursor.moveToNext());
                }
            } catch (Exception ignored) {
                // Return whatever was collected.
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
            List<HistoryItem> result = items;
            mainHandler.post(() -> callback.onResult(result));
        });
    }

    /**
     * Inserts imported history entries, skipping exact url+visitTime duplicates so
     * importing the same backup twice is harmless. Returns the number of rows added
     * (or -1 on failure). Callback runs on the main thread.
     */
    public void importHistoryItems(@NonNull List<HistoryItem> incoming,
                                   @NonNull HistoryCallback<Integer> callback) {
        executor.execute(() -> {
            int added = 0;
            boolean ok = false;
            SQLiteDatabase db = null;
            Cursor cursor = null;
            try {
                db = dbHelper.getWritableDatabase();
                db.beginTransaction();
                java.util.Set<String> existing = new java.util.HashSet<>();
                cursor = db.query(TABLE_HISTORY, new String[]{"url", "visit_time"},
                        "profile = ?", new String[]{profileId()}, null, null, null);
                if (cursor.moveToFirst()) {
                    do {
                        existing.add(cursor.getString(0) + "|" + cursor.getLong(1));
                    } while (cursor.moveToNext());
                }
                cursor.close();
                cursor = null;

                for (HistoryItem item : incoming) {
                    if (item == null || item.url == null || item.visitTime <= 0L) {
                        continue;
                    }
                    String url = item.url.trim();
                    if (url.isEmpty()) {
                        continue;
                    }
                    if (!existing.add(url + "|" + item.visitTime)) {
                        continue;
                    }
                    String title = item.title == null || item.title.trim().isEmpty()
                            ? url : item.title.trim();
                    ContentValues values = new ContentValues();
                    values.put("title", title);
                    values.put("url", url);
                    values.put("visit_time", item.visitTime);
                    values.put("visit_count", Math.max(1, item.visitCount));
                    values.put("incognito", 0);
                    values.put("profile", profileId());
                    if (db.insert(TABLE_HISTORY, null, values) != -1L) {
                        added++;
                    }
                }
                enforceMaxEntries(db, profileId());
                db.setTransactionSuccessful();
                ok = true;
            } catch (Exception ignored) {
                // ok stays false; report failure below.
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
                if (db != null) {
                    try {
                        db.endTransaction();
                    } catch (Exception ignored) {
                        // Nothing to do.
                    }
                }
            }
            final int result = ok ? added : -1;
            mainHandler.post(() -> callback.onResult(result));
        });
    }

    public void deleteItem(long id, @Nullable HistoryCallback<Boolean> callback) {
        executor.execute(() -> {
            boolean deleted;
            try {
                SQLiteDatabase db = dbHelper.getWritableDatabase();
                deleted = db.delete(TABLE_HISTORY, "_id = ?", new String[]{String.valueOf(id)}) > 0;
            } catch (Exception e) {
                deleted = false;
            }
            final boolean result = deleted;
            mainHandler.post(() -> {
                if (callback != null) {
                    callback.onResult(result);
                }
            });
        });
    }

    public void clearAll(@Nullable HistoryCallback<Boolean> callback) {
        executor.execute(() -> {
            boolean ok;
            try {
                SQLiteDatabase db = dbHelper.getWritableDatabase();
                db.delete(TABLE_HISTORY, "incognito = 0 AND profile = ?",
                        new String[]{profileId()});
                ok = true;
            } catch (Exception e) {
                ok = false;
            }
            final boolean result = ok;
            mainHandler.post(() -> {
                if (callback != null) {
                    callback.onResult(result);
                }
            });
        });
    }

    public void clearRange(long fromTime, long toTime, @Nullable HistoryCallback<Boolean> callback) {
        executor.execute(() -> {
            boolean ok;
            try {
                SQLiteDatabase db = dbHelper.getWritableDatabase();
                String where = "incognito = 0 AND profile = ?"
                        + " AND visit_time >= ? AND visit_time <= ?";
                String[] whereArgs = {profileId(),
                        String.valueOf(fromTime), String.valueOf(toTime)};
                db.delete(TABLE_HISTORY, where, whereArgs);
                ok = true;
            } catch (Exception e) {
                ok = false;
            }
            final boolean result = ok;
            mainHandler.post(() -> {
                if (callback != null) {
                    callback.onResult(result);
                }
            });
        });
    }

    public void shutdown() {
        // Close the database after any queued history work, never while a cursor is open.
        try {
            executor.execute(dbHelper::close);
        } catch (Exception e) {
            dbHelper.close();
        }
        executor.shutdown();
    }

    private static long getDayStart(long timestamp) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private static String formatDayHeader(long dayStart) {
        java.util.Date date = new java.util.Date(dayStart);
        java.util.Date today = new java.util.Date();
        java.util.Date yesterday = new java.util.Date(today.getTime() - 24 * 60 * 60 * 1000);

        long todayStart = getDayStart(today.getTime());
        long yesterdayStart = getDayStart(yesterday.getTime());

        if (dayStart == todayStart) {
            return "Today";
        } else if (dayStart == yesterdayStart) {
            return "Yesterday";
        } else {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("MMMM d, yyyy", java.util.Locale.getDefault());
            return sdf.format(date);
        }
    }
}
