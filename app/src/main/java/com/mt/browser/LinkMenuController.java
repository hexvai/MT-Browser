package com.mt.browser;
import android.content.ActivityNotFoundException;import android.content.Intent;
import android.webkit.WebView;import android.widget.Toast;
import androidx.annotation.NonNull;import androidx.appcompat.app.AlertDialog;
import java.util.ArrayList;import java.util.List;
/** Long-press link/image menu and text sharing. */
final class LinkMenuController {
    private final MainActivity host;
    LinkMenuController(MainActivity host){this.host=host;}
    boolean handleLongPress(@NonNull WebView view) {
        WebView.HitTestResult result = view.getHitTestResult();
        if (result == null) {
            return false;
        }
        int type = result.getType();
        String extra = result.getExtra();
        if (extra == null || extra.isEmpty()) {
            return false;
        }
        boolean link = type == WebView.HitTestResult.SRC_ANCHOR_TYPE
                || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                || type == WebView.HitTestResult.ANCHOR_TYPE;
        boolean image = type == WebView.HitTestResult.IMAGE_TYPE
                || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE;
        if ((!link && !image)
                || (!extra.startsWith("http://") && !extra.startsWith("https://"))) {
            return false;
        }
        showLinkMenu(extra, image);
        return true;
    }

    private void showLinkMenu(@NonNull final String url, final boolean image) {
        List<String> options = new ArrayList<>();
        options.add(host.getString(R.string.open_in_new_tab));
        options.add(host.getString(R.string.open_in_current_tab));
        options.add(host.getString(R.string.copy_link));
        options.add(host.getString(R.string.share_link));
        options.add(image ? host.getString(R.string.save_image) : host.getString(R.string.download_link));

        new AlertDialog.Builder(host)
                .setTitle(host.extractDomain(url).isEmpty()
                        ? host.getString(R.string.link_options) : host.extractDomain(url))
                .setItems(options.toArray(new String[0]), (dialog, which) -> {
                    switch (which) {
                        case 0:
                            if (host.tabManager.addTab(url, true) == null) {
                                Toast.makeText(host, R.string.tab_limit,
                                        Toast.LENGTH_SHORT).show();
                            }
                            break;
                        case 1:
                            host.browserController.loadInActiveTab(url);
                            break;
                        case 2:
                            host.copyToClipboard(url);
                            break;
                        case 3:
                            shareText(url);
                            break;
                        default:
                            String userAgent = host.webView == null ? null
                                    : host.webView.getSettings().getUserAgentString();
                            host.browserController.enqueueDownload(url, userAgent, null,
                                    image ? "image/*" : null);
                            break;
                    }
                })
                .show();
    }

    void shareText(@NonNull String text) {
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, text);
        try {
            host.startActivity(Intent.createChooser(share, host.getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }

}
