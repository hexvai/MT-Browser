package com.mt.browser;
import android.content.ContentValues;import android.content.Intent;import android.net.Uri;
import android.os.Build;import android.os.Environment;import android.provider.MediaStore;
import android.widget.Toast;import java.io.File;import java.io.FileOutputStream;
import java.io.OutputStream;import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
/** Inspector export: HAR download, response save/share/copy. */
final class InspectorExporter {
    private final MainActivity host;
    private final ExecutorService bg;
    InspectorExporter(MainActivity host, ExecutorService bg){this.host=host;this.bg=bg;}
    void exportHar(InspectorLog.Session session) {
        bg.execute(() -> {
            String har = InspectorTools.buildHar(session.entries,
                    session.pageUrl, session.startedAt);
            saveToDownloads("inspector-" + session.startedAt + ".har",
                    "application/json", har);
        });
    }

    void downloadText(InspectorLog.Entry entry, String text) {
        boolean json = InspectorLogic.tryParseJson(text) != null;
        String hostName = host.extractDomain(entry.url);
        if (hostName == null || hostName.isEmpty()) {
            hostName = "page";
        }
        String name = "inspector-"
                + hostName.replaceAll("[^A-Za-z0-9._-]", "_")
                + "-" + entry.seq + (json ? ".json" : ".txt");
        bg.execute(() -> saveToDownloads(name,
                json ? "application/json" : "text/plain", text));
    }

    void saveToDownloads(String name, String mime, String text) {
        boolean ok = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = host.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri != null) {
                    try (OutputStream out = host.getContentResolver()
                            .openOutputStream(uri)) {
                        if (out != null) {
                            out.write(text.getBytes(StandardCharsets.UTF_8));
                            ok = true;
                        }
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    host.getContentResolver().update(uri, done, null, null);
                }
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (dir != null && (dir.exists() || dir.mkdirs())) {
                    try (OutputStream out = new FileOutputStream(
                            new File(dir, name))) {
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                        ok = true;
                    }
                }
            }
        } catch (Exception ignored) {
            ok = false;
        }
        boolean saved = ok;
        host.runOnUiThread(() -> Toast.makeText(host, saved
                ? host.getString(R.string.inspector_saved, name)
                : host.getString(R.string.inspector_save_failed),
                Toast.LENGTH_LONG).show());
    }

    void share(String text) {
        String capped = text.length() > 200_000
                ? text.substring(0, 200_000) : text;
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, capped);
        try {
            host.startActivity(Intent.createChooser(intent, "Share response"));
        } catch (Exception ignored) {
            Toast.makeText(host, R.string.inspector_save_failed,
                    Toast.LENGTH_SHORT).show();
        }
    }

    void saveText(String name, String text) {
        bg.execute(() -> saveToDownloads(name,
                name.endsWith(".html") ? "text/html" : "text/plain", text));
    }

    void shareText(String text) {
        share(text);
    }

    void copy(String text) {
        host.copyToClipboard(text == null ? "" : text);
        Toast.makeText(host, R.string.inspector_copied,
                Toast.LENGTH_SHORT).show();
    }

}
