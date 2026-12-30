package com.mt.browser;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

/**
 * Duplicate-download prompt (Phase 3): same URL + file name already active,
 * paused, completed or failed. Offers resume/open/re-download/cancel as
 * applicable instead of silently starting (or silently reusing) a copy.
 */
final class DuplicateDownloadDialog {

    interface Actions {
        /** Start a fresh copy anyway. */
        void onRedownload();

        /** The existing task was resumed/retried; update any row state. */
        default void onExistingUsed(@NonNull FastDownloadManager.Task task) {
        }
    }

    private DuplicateDownloadDialog() {
    }

    static void show(@NonNull Activity host, @NonNull FastDownloadManager.Task existing,
                     @NonNull Actions actions) {
        DownloadLogic.DuplicateKind kind = DownloadLogic.duplicateKind(existing.status);
        String name = existing.fileName == null ? "download" : existing.fileName;
        int messageRes;
        switch (kind) {
            case ACTIVE:
                messageRes = R.string.download_duplicate_active;
                break;
            case PAUSED:
                messageRes = R.string.download_duplicate_paused;
                break;
            case COMPLETED:
                messageRes = R.string.download_duplicate_completed;
                break;
            default:
                messageRes = R.string.download_duplicate_failed;
                break;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(host)
                .setTitle(R.string.download_duplicate_title)
                .setMessage(host.getString(messageRes, name))
                .setNegativeButton(R.string.cancel, null);
        FastDownloadManager manager = FastDownloadManager.get(host);
        switch (kind) {
            case ACTIVE:
                builder.setPositiveButton(R.string.download_view, (d, w) ->
                        host.startActivity(new Intent(host, DownloadActivity.class)));
                break;
            case PAUSED:
                builder.setPositiveButton(R.string.download_resume, (d, w) -> {
                    manager.resume(existing.id);
                    actions.onExistingUsed(existing);
                });
                builder.setNeutralButton(R.string.download_redownload,
                        (d, w) -> actions.onRedownload());
                break;
            case COMPLETED:
                builder.setPositiveButton(R.string.download_open,
                        (d, w) -> openCompleted(host, existing));
                builder.setNeutralButton(R.string.download_redownload,
                        (d, w) -> actions.onRedownload());
                break;
            default:
                builder.setPositiveButton(R.string.download_retry, (d, w) -> {
                    manager.retry(existing.id);
                    actions.onExistingUsed(existing);
                });
                builder.setNeutralButton(R.string.download_redownload,
                        (d, w) -> actions.onRedownload());
                break;
        }
        builder.show();
    }

    static void openCompleted(@NonNull Activity host,
                              @NonNull FastDownloadManager.Task task) {
        if (task.fileUri == null) {
            Toast.makeText(host, R.string.download_file_missing,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Uri uri = Uri.parse(task.fileUri);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        String mime = task.mimeType != null && task.mimeType.contains("/")
                && !task.mimeType.contains("*")
                ? task.mimeType.split(";", 2)[0].trim() : "*/*";
        intent.setDataAndType(uri, mime);
        intent.setClipData(ClipData.newUri(host.getContentResolver(),
                task.fileName != null ? task.fileName : "download", uri));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            host.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(host, R.string.download_no_app_open,
                    Toast.LENGTH_SHORT).show();
        }
    }
}
