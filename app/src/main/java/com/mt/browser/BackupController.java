package com.mt.browser;
import android.content.ActivityNotFoundException;import android.net.Uri;import android.widget.Toast;
import androidx.annotation.NonNull;import java.util.List;import java.util.Locale;
/** Bookmark/history JSON backup export/import via the system file picker. */
final class BackupController {
    enum BackupTarget { BOOKMARKS, HISTORY }
    private final MainActivity host;
    private BackupTarget pendingExportTarget;
    private BackupTarget pendingImportTarget;
    private final java.util.concurrent.ExecutorService backupExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    BackupController(MainActivity host){this.host=host;}
    void onExportResult(Uri uri){BackupTarget t=pendingExportTarget;pendingExportTarget=null;
        if(uri!=null&&t!=null)exportBackup(t,uri);}
    void onImportResult(Uri uri){BackupTarget t=pendingImportTarget;pendingImportTarget=null;
        if(uri!=null&&t!=null)importBackup(t,uri);}
    void shutdown(){backupExecutor.shutdown();}
    void requestExportBackup(@NonNull BackupTarget target) {
        pendingExportTarget = target;
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                .format(new java.util.Date());
        String prefix = target == BackupTarget.BOOKMARKS
                ? "mt-browser-bookmarks-" : "mt-browser-history-";
        try {
            host.backupExportLauncher.launch(prefix + stamp + ".json");
        } catch (ActivityNotFoundException e) {
            pendingExportTarget = null;
            Toast.makeText(host, R.string.backup_export_failed, Toast.LENGTH_SHORT).show();
        }
    }

    void requestImportBackup(@NonNull BackupTarget target) {
        pendingImportTarget = target;
        try {
            host.backupImportLauncher.launch(new String[]{
                    "application/json", "text/plain", "application/octet-stream", "*/*"});
        } catch (ActivityNotFoundException e) {
            pendingImportTarget = null;
            Toast.makeText(host, R.string.backup_import_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void exportBackup(@NonNull BackupTarget target, @NonNull Uri uri) {
        if (target == BackupTarget.BOOKMARKS) {
            final List<BookmarkStore.Bookmark> bookmarks = host.bookmarkStore.getAll();
            backupExecutor.execute(() -> {
                try {
                    String json = BackupUtils.encodeBookmarks(bookmarks);
                    BackupUtils.writeText(host, uri, json);
                    host.runOnUiThread(() -> Toast.makeText(host,
                            host.getString(R.string.backup_export_bookmarks_done, bookmarks.size()),
                            Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    android.util.Log.e("MTBrowser", "Bookmark export failed", e);
                    host.runOnUiThread(() -> Toast.makeText(host, R.string.backup_export_failed,
                            Toast.LENGTH_SHORT).show());
                }
            });
            return;
        }
        host.historyStore.getHistoryForExport(items -> {
            if (items == null) {
                Toast.makeText(host, R.string.backup_export_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            backupExecutor.execute(() -> {
                try {
                    String json = BackupUtils.encodeHistory(items);
                    BackupUtils.writeText(host, uri, json);
                    host.runOnUiThread(() -> Toast.makeText(host,
                            host.getString(R.string.backup_export_history_done, items.size()),
                            Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    android.util.Log.e("MTBrowser", "History export failed", e);
                    host.runOnUiThread(() -> Toast.makeText(host, R.string.backup_export_failed,
                            Toast.LENGTH_SHORT).show());
                }
            });
        });
    }

    private void importBackup(@NonNull BackupTarget target, @NonNull Uri uri) {
        backupExecutor.execute(() -> {
            try {
                String json = BackupUtils.readText(host, uri, BackupUtils.MAX_BACKUP_BYTES);
                if (target == BackupTarget.BOOKMARKS) {
                    List<BookmarkStore.Bookmark> parsed = BackupUtils.decodeBookmarks(json);
                    int added = host.bookmarkStore.importBookmarks(parsed);
                    host.runOnUiThread(() -> {
                        Toast.makeText(host, added > 0
                                        ? host.getString(R.string.backup_import_bookmarks_done, added)
                                        : host.getString(R.string.backup_import_none),
                                Toast.LENGTH_SHORT).show();
                        if (added > 0) {
                            host.browserController.renderBookmarks();
                            host.browserController.refreshBookmarksSheet();
                        }
                    });
                } else {
                    List<HistoryStore.HistoryItem> parsed = BackupUtils.decodeHistory(json);
                    host.historyStore.importHistoryItems(parsed, added -> {
                        if (added == null || added < 0) {
                            Toast.makeText(host, R.string.backup_import_failed,
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        Toast.makeText(host, added > 0
                                        ? host.getString(R.string.backup_import_history_done, added)
                                        : host.getString(R.string.backup_import_none),
                                Toast.LENGTH_SHORT).show();
                        if (added > 0) {
                            host.browserController.refreshHistorySheet();
                        }
                    });
                }
            } catch (BackupUtils.WrongBackupTypeException e) {
                int message = target == BackupTarget.BOOKMARKS
                        ? R.string.backup_wrong_bookmarks : R.string.backup_wrong_history;
                host.runOnUiThread(() -> Toast.makeText(host, message, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                android.util.Log.e("MTBrowser", "Backup import failed", e);
                host.runOnUiThread(() -> Toast.makeText(host, R.string.backup_invalid_file,
                        Toast.LENGTH_LONG).show());
            }
        });
    }

}
