package com.mt.browser;

import android.app.Activity;
import android.content.Context;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Save as PDF through the system print UI, whose destination list includes
 * "Save as PDF" (offline file, shareable from Files afterwards).
 *
 * <p>Direct write to Downloads was evaluated and rejected: WebView's print
 * adapter callbacks ({@code LayoutResultCallback}/{@code WriteResultCallback})
 * have package-private constructors, so an app cannot drive the adapter
 * itself without reflection hacks. The system dialog is the reliable path.
 */
final class PagePdfSaver {

    private PagePdfSaver() {
    }

    static void save(@NonNull Activity activity, @NonNull WebView webView,
                     @Nullable String title, @Nullable String fallbackName,
                     boolean legacyPermissionMissing) {
        String fileName = PdfNames.pdfFileName(title, fallbackName);
        PrintManager manager = (PrintManager) activity.getSystemService(
                Context.PRINT_SERVICE);
        if (manager == null) {
            Toast.makeText(activity, R.string.pdf_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        PrintAttributes attributes = new PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                .setResolution(new PrintAttributes.Resolution("pdf", "pdf", 300, 300))
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                .build();
        try {
            manager.print(fileName, webView.createPrintDocumentAdapter(fileName),
                    attributes);
        } catch (Exception e) {
            Toast.makeText(activity, R.string.pdf_failed, Toast.LENGTH_SHORT).show();
        }
    }
}
