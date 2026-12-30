package com.mt.browser;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Durable SQLite store for the in-app download engine.
 *
 * <p>Every state transition that matters for process-death recovery (queued, part layout,
 * ETag/Last-Modified validators, paused, failed and completed) is written synchronously
 * so a killed process loses at most the last few seconds of progress. The part files in
 * {@code files/fastdl_work/<taskId>} remain the byte source of truth; this database holds
 * the metadata needed to resume them safely.
 *
 * <p>Cookies and captured extra headers are deliberately not represented by any column,
 * so they can never be persisted by this store.
 */
final class DownloadStore extends SQLiteOpenHelper {

    private static final String TAG = "DownloadStore";
    private static final String DB_NAME = "fast_downloads.db";
    private static final int DB_VERSION = 3;
    private static final String TABLE = "downloads";

    private static final String COL_ID = "id";
    private static final String COL_URL = "url";
    private static final String COL_FILE_NAME = "file_name";
    private static final String COL_MIME_TYPE = "mime_type";
    private static final String COL_USER_AGENT = "user_agent";
    private static final String COL_REFERER = "referer";
    private static final String COL_FINAL_URL = "final_url";
    private static final String COL_ETAG = "etag";
    private static final String COL_LAST_MODIFIED = "last_modified";
    private static final String COL_FILE_URI = "file_uri";
    private static final String COL_ERROR = "error";
    private static final String COL_TOTAL_BYTES = "total_bytes";
    private static final String COL_DOWNLOADED = "downloaded";
    private static final String COL_CREATED_AT = "created_at";
    private static final String COL_FINISHED_AT = "finished_at";
    private static final String COL_STATUS = "status";
    private static final String COL_CONNECTIONS = "connections";
    private static final String COL_PARTS_COUNT = "parts_count";
    private static final String COL_KEEP_FILE_NAME = "keep_file_name";
    /** Whether the engine may look up the default profile cookie on retry/resume. */
    private static final String COL_COOKIE_FALLBACK = "cookie_fallback";
    private static final String COL_KIND = "kind";
    private static final String COL_FORMAT_SELECTOR = "format_selector";
    private static final String COL_AUDIO_ONLY = "audio_only";
    // Phase 3: pause reason/schedule survive process death, integrity data,
    // user notice and the part-offset snapshot beside the task row.
    private static final String COL_PAUSE_REASON = "pause_reason";
    private static final String COL_SCHEDULED_AT = "scheduled_at";
    private static final String COL_SHA256 = "sha256";
    private static final String COL_CONTENT_MD5 = "content_md5";
    private static final String COL_NOTICE = "notice";
    private static final String COL_PART_OFFSETS = "part_offsets";

    /** Read once at open: decides interrupted vs auto-resumed on restore. */
    private final boolean autoResumeInterrupted;

    DownloadStore(@NonNull Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
        setWriteAheadLoggingEnabled(true);
        autoResumeInterrupted = context.getApplicationContext()
                .getSharedPreferences(FastDownloadManager.PREFS, Context.MODE_PRIVATE)
                .getBoolean(FastDownloadManager.KEY_AUTO_RESUME, false);
    }

    @Override
    public void onCreate(@NonNull SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " ("
                + COL_ID + " TEXT PRIMARY KEY NOT NULL, "
                + COL_URL + " TEXT NOT NULL, "
                + COL_FILE_NAME + " TEXT, "
                + COL_MIME_TYPE + " TEXT, "
                + COL_USER_AGENT + " TEXT, "
                + COL_REFERER + " TEXT, "
                + COL_FINAL_URL + " TEXT, "
                + COL_ETAG + " TEXT, "
                + COL_LAST_MODIFIED + " TEXT, "
                + COL_FILE_URI + " TEXT, "
                + COL_ERROR + " TEXT, "
                + COL_TOTAL_BYTES + " INTEGER NOT NULL DEFAULT -1, "
                + COL_DOWNLOADED + " INTEGER NOT NULL DEFAULT 0, "
                + COL_CREATED_AT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_FINISHED_AT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_STATUS + " INTEGER NOT NULL DEFAULT 4, "
                + COL_CONNECTIONS + " INTEGER NOT NULL DEFAULT 8, "
                + COL_PARTS_COUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_KEEP_FILE_NAME + " INTEGER NOT NULL DEFAULT 0, "
                + COL_COOKIE_FALLBACK + " INTEGER NOT NULL DEFAULT 1, "
                + COL_KIND + " INTEGER NOT NULL DEFAULT 0, "
                + COL_FORMAT_SELECTOR + " TEXT, "
                + COL_AUDIO_ONLY + " INTEGER NOT NULL DEFAULT 0, "
                + COL_PAUSE_REASON + " INTEGER NOT NULL DEFAULT 0, "
                + COL_SCHEDULED_AT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_SHA256 + " TEXT, "
                + COL_CONTENT_MD5 + " TEXT, "
                + COL_NOTICE + " TEXT, "
                + COL_PART_OFFSETS + " TEXT"
                + ")");
        db.execSQL("CREATE INDEX idx_downloads_created_at ON " + TABLE
                + " (" + COL_CREATED_AT + ")");
    }

    @Override
    public void onUpgrade(@NonNull SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            // Legacy columns from a removed feature; kept so old DBs open.
            try {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + COL_KIND
                        + " INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + COL_FORMAT_SELECTOR
                        + " TEXT");
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + COL_AUDIO_ONLY
                        + " INTEGER NOT NULL DEFAULT 0");
            } catch (Exception ignored) {
                // Columns may already exist on a partially migrated install.
            }
        }
        if (oldVersion < 3) {
            String[] columns = {
                    COL_PAUSE_REASON + " INTEGER NOT NULL DEFAULT 0",
                    COL_SCHEDULED_AT + " INTEGER NOT NULL DEFAULT 0",
                    COL_SHA256 + " TEXT",
                    COL_CONTENT_MD5 + " TEXT",
                    COL_NOTICE + " TEXT",
                    COL_PART_OFFSETS + " TEXT"};
            for (String column : columns) {
                try {
                    db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + column);
                } catch (Exception ignored) {
                    // Column may already exist on a partially migrated install.
                }
            }
        }
        if (oldVersion < 1) {
            db.execSQL("DROP TABLE IF EXISTS " + TABLE);
            onCreate(db);
        }
    }

    @NonNull
    List<FastDownloadManager.Task> loadTasks() {
        List<FastDownloadManager.Task> out = new ArrayList<>();
        Cursor cursor = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            cursor = db.query(TABLE, null, null, null, null, null,
                    COL_CREATED_AT + " ASC");
            while (cursor.moveToNext()) {
                FastDownloadManager.Task task = taskFromCursor(cursor);
                if (task != null) {
                    out.add(task);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not load downloads", e);
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    void upsert(@NonNull FastDownloadManager.Task task) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            long row = db.insertWithOnConflict(TABLE, null, valuesOf(task),
                    SQLiteDatabase.CONFLICT_REPLACE);
            if (row == -1L) {
                Log.w(TAG, "Could not persist download state");
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not persist download state", e);
        }
    }

    void delete(@Nullable String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        try {
            getWritableDatabase().delete(TABLE, COL_ID + "=?", new String[]{id});
        } catch (Exception e) {
            Log.w(TAG, "Could not delete download state", e);
        }
    }

    /**
     * Lightweight progress checkpoint. Only updates rows that are still queued/running,
     * so a delayed write can never overwrite a pause/cancel/completion state.
     */
    void updateProgress(@Nullable String id, long downloaded) {
        updateProgress(id, downloaded, null);
    }

    void updateProgress(@Nullable String id, long downloaded,
                        @Nullable String partOffsets) {
        if (id == null || id.isEmpty()) {
            return;
        }
        try {
            ContentValues values = new ContentValues();
            values.put(COL_DOWNLOADED, Math.max(0, downloaded));
            if (partOffsets != null) {
                values.put(COL_PART_OFFSETS, partOffsets);
            }
            getWritableDatabase().update(TABLE, values,
                    COL_ID + "=? AND " + COL_STATUS + " IN (?,?)",
                    new String[]{id,
                            String.valueOf(FastDownloadManager.STATUS_QUEUED),
                            String.valueOf(FastDownloadManager.STATUS_RUNNING)});
        } catch (Exception e) {
            Log.w(TAG, "Could not checkpoint download progress", e);
        }
    }

    @NonNull
    private static ContentValues valuesOf(@NonNull FastDownloadManager.Task task) {
        ContentValues values = new ContentValues();
        values.put(COL_ID, task.id);
        values.put(COL_URL, task.url == null ? "" : task.url);
        values.put(COL_FILE_NAME, task.fileName == null ? "" : task.fileName);
        values.put(COL_MIME_TYPE, task.mimeType);
        values.put(COL_USER_AGENT, task.userAgent);
        values.put(COL_REFERER, task.referer);
        values.put(COL_FINAL_URL, task.finalUrl);
        values.put(COL_ETAG, task.etag);
        values.put(COL_LAST_MODIFIED, task.lastModified);
        values.put(COL_FILE_URI, task.fileUri);
        values.put(COL_ERROR, task.error);
        values.put(COL_TOTAL_BYTES, task.totalBytes);
        values.put(COL_DOWNLOADED, Math.max(0, task.downloaded.get()));
        values.put(COL_CREATED_AT, task.createdAt);
        values.put(COL_FINISHED_AT, task.finishedAt);
        values.put(COL_STATUS, task.status);
        values.put(COL_CONNECTIONS, task.connections);
        values.put(COL_PARTS_COUNT, task.partsCount);
        values.put(COL_KEEP_FILE_NAME, task.keepFileName ? 1 : 0);
        values.put(COL_COOKIE_FALLBACK, task.allowGlobalCookieFallback ? 1 : 0);
        // Legacy columns (removed feature): always written back as defaults.
        values.put(COL_PAUSE_REASON, task.pauseReason);
        values.put(COL_SCHEDULED_AT, task.scheduledAt);
        values.put(COL_SHA256, task.sha256);
        values.put(COL_CONTENT_MD5, task.contentMd5);
        values.put(COL_NOTICE, task.notice);
        values.put(COL_PART_OFFSETS, task.partOffsets);
        values.put(COL_KIND, 0);
        values.put(COL_FORMAT_SELECTOR, (String) null);
        values.put(COL_AUDIO_ONLY, 0);
        return values;
    }

    @Nullable
    private FastDownloadManager.Task taskFromCursor(@NonNull Cursor cursor) {
        String id = getString(cursor, COL_ID);
        String url = getString(cursor, COL_URL);
        if (id == null || id.isEmpty() || url == null || url.isEmpty()) {
            return null;
        }
        String fileName = getString(cursor, COL_FILE_NAME);
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = "download";
        }
        int connections = Math.max(1, Math.min(16, getInt(cursor, COL_CONNECTIONS, 8)));
        FastDownloadManager.Task task = new FastDownloadManager.Task(
                id, url, fileName,
                emptyToNull(getString(cursor, COL_MIME_TYPE)),
                emptyToNull(getString(cursor, COL_USER_AGENT)),
                null, // cookies are never persisted
                emptyToNull(getString(cursor, COL_REFERER)),
                connections);

        String finalUrl = emptyToNull(getString(cursor, COL_FINAL_URL));
        task.finalUrl = finalUrl != null && isHttpUrl(finalUrl) ? finalUrl : null;
        task.etag = emptyToNull(getString(cursor, COL_ETAG));
        task.lastModified = emptyToNull(getString(cursor, COL_LAST_MODIFIED));
        task.sha256 = emptyToNull(getString(cursor, COL_SHA256));
        task.contentMd5 = emptyToNull(getString(cursor, COL_CONTENT_MD5));
        task.notice = emptyToNull(getString(cursor, COL_NOTICE));
        task.partOffsets = emptyToNull(getString(cursor, COL_PART_OFFSETS));
        task.fileUri = emptyToNull(getString(cursor, COL_FILE_URI));
        task.error = emptyToNull(getString(cursor, COL_ERROR));
        task.totalBytes = getLong(cursor, COL_TOTAL_BYTES, -1L);
        task.downloaded.set(Math.max(0L, getLong(cursor, COL_DOWNLOADED, 0L)));
        task.createdAt = getLong(cursor, COL_CREATED_AT, System.currentTimeMillis());
        task.finishedAt = getLong(cursor, COL_FINISHED_AT, 0L);
        task.connections = connections;
        task.partsCount = Math.max(0, Math.min(16, getInt(cursor, COL_PARTS_COUNT, 0)));
        task.keepFileName = getInt(cursor, COL_KEEP_FILE_NAME, 0) != 0;
        task.allowGlobalCookieFallback = getInt(cursor, COL_COOKIE_FALLBACK, 1) != 0;
        // Rows from the removed video-download feature (kind != 0) cannot
        // run any more: unfinished ones load as failed, completed stay.
        boolean legacyKind = getInt(cursor, COL_KIND, 0) != 0;

        int restoredStatus = getInt(cursor, COL_STATUS, FastDownloadManager.STATUS_FAILED);
        if (legacyKind && restoredStatus != FastDownloadManager.STATUS_COMPLETED
                && restoredStatus != FastDownloadManager.STATUS_CANCELED) {
            restoredStatus = FastDownloadManager.STATUS_FAILED;
            task.error = FastDownloadManager.ERROR_INTERRUPTED;
            task.speedBps = 0;
        }
        // Unfinished work survives a process restart with its part files.
        // Queued/running tasks were interrupted: Paused/Interrupted with a
        // manual Resume by default (auto-resume is an opt-in setting);
        // paused tasks keep their persisted reason.
        int[] restored = DownloadLogic.restoredState(restoredStatus,
                getInt(cursor, COL_PAUSE_REASON, FastDownloadManager.PAUSE_USER),
                autoResumeInterrupted);
        task.status = restored[0];
        task.pauseReason = restored[1];
        task.speedBps = 0;
        task.scheduledAt = task.pauseReason == FastDownloadManager.PAUSE_SCHEDULED
                ? getLong(cursor, COL_SCHEDULED_AT, 0L) : 0L;
        return task;
    }

    @Nullable
    private static String getString(@NonNull Cursor cursor, @NonNull String column) {
        int index = cursor.getColumnIndex(column);
        if (index < 0 || cursor.isNull(index)) {
            return null;
        }
        return cursor.getString(index);
    }

    private static int getInt(@NonNull Cursor cursor, @NonNull String column, int fallback) {
        int index = cursor.getColumnIndex(column);
        if (index < 0 || cursor.isNull(index)) {
            return fallback;
        }
        return cursor.getInt(index);
    }

    private static long getLong(@NonNull Cursor cursor, @NonNull String column, long fallback) {
        int index = cursor.getColumnIndex(column);
        if (index < 0 || cursor.isNull(index)) {
            return fallback;
        }
        return cursor.getLong(index);
    }

    @Nullable
    private static String emptyToNull(@Nullable String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static boolean isHttpUrl(@NonNull String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }
}
