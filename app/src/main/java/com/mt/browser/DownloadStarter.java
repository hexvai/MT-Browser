package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.app.DownloadManager;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import java.util.LinkedHashMap;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Extracted from MediaSheetController (behavior-preserving split). */
final class DownloadStarter {
    private final MainActivity host;
    private final MediaSheetController sheet;

    DownloadStarter(MainActivity host, MediaSheetController sheet) {
        this.host = host;
        this.sheet = sheet;
    }

    void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType) {
        enqueueDownload(url, userAgent, contentDisposition, mimeType, host.getActiveTab());
    }

    void enqueueDownload(String url, String userAgent,
                                 String contentDisposition, String mimeType,
                                 @Nullable Tab originTab) {
        if (url == null || url.isEmpty()) {
            Toast.makeText(host, R.string.download_link_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        // Resolve the cookie from the originating tab's profile now. Isolated private
        // host.tabs never consult the default profile's CookieManager, including after a
        // retry or process restart.
        boolean isolatedPrivate = originTab != null && originTab.incognito
                && originTab.incognitoProfile;
        boolean allowGlobalCookie = !isolatedPrivate;
        String cookie = url.startsWith("https://") ? host.resolveCookieForUrl(originTab, url) : null;
        if (host.permissionManager.needsLegacyStoragePermission()) {
            sheet.pendingUrl = url;
            sheet.pendingUserAgent = userAgent;
            sheet.pendingContentDisposition = contentDisposition;
            sheet.pendingMimeType = mimeType;
            sheet.pendingReferer = originTab == null ? null : originTab.url;
            sheet.pendingDownloadCookie = cookie;
            sheet.pendingDownloadAllowGlobalCookie = allowGlobalCookie;
            host.permissionManager.requestLegacyStoragePermission();
            return;
        }
        enqueueDownloadNow(url, userAgent, contentDisposition, mimeType,
                originTab == null ? null : originTab.url, cookie, allowGlobalCookie);
    }

    void enqueueDownloadNow(String url, String userAgent,
                                    String contentDisposition, String mimeType,
                                    @Nullable String referer, @Nullable String cookie,
                                    boolean allowGlobalCookie) {
        host.permissionManager.requestNotificationPermission();
        // Duplicate check (same URL + file name): offer resume/open/
        // re-download/cancel instead of a silent second copy.
        String guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType);
        FastDownloadManager.Task duplicate =
                FastDownloadManager.get(host).findDuplicate(url, guessedName);
        if (duplicate != null) {
            DuplicateDownloadDialog.show(host, duplicate,
                    new DuplicateDownloadDialog.Actions() {
                        @Override
                        public void onRedownload() {
                            startFastDownload(url, userAgent, contentDisposition,
                                    mimeType, referer, cookie, allowGlobalCookie, true);
                        }
                    });
            return;
        }
        startFastDownload(url, userAgent, contentDisposition, mimeType, referer,
                cookie, allowGlobalCookie, false);
    }

    private void startFastDownload(String url, String userAgent,
                                   String contentDisposition, String mimeType,
                                   @Nullable String referer, @Nullable String cookie,
                                   boolean allowGlobalCookie, boolean forceNew) {
        FastDownloadManager.Task task = null;
        try {
            // For isolated private tabs the already-resolved cookie is forced (even
            // when null/empty) and global fallback stays disabled. Normal tabs keep
            // the original allow-fallback behaviour so resume can restore the cookie.
            task = forceNew
                    ? FastDownloadManager.get(host).startDownloadForceNew(
                    url, userAgent, contentDisposition, mimeType, referer,
                    null, null, allowGlobalCookie ? null : cookie, allowGlobalCookie)
                    : FastDownloadManager.get(host).startDownload(
                    url, userAgent, contentDisposition, mimeType, referer,
                    null, null, allowGlobalCookie ? null : cookie, allowGlobalCookie);
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Fast download failed to start", e);
        }
        if (task != null) {
            Toast.makeText(host, host.getString(R.string.download_started, task.fileName),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        enqueueSystemDownload(url, userAgent, contentDisposition, mimeType,
                cookie, allowGlobalCookie);
    }

    void enqueueSystemDownload(String url, String userAgent,
                                       String contentDisposition, String mimeType,
                                       @Nullable String cookie, boolean allowGlobalCookie) {
        try {
            String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
            if (fileName == null || fileName.trim().isEmpty()) {
                fileName = "download";
            }
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            if (mimeType != null) {
                String cleanMime = mimeType.split(";", 2)[0].trim();
                if (cleanMime.contains("/") && !cleanMime.contains("*")) {
                    request.setMimeType(cleanMime);
                }
            }
            request.setTitle(fileName);
            request.setDescription(host.extractDomain(url));
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName);

            if (userAgent != null) {
                request.addRequestHeader("User-Agent", userAgent);
            }
            if (url.startsWith("https://")) {
                String headerCookie = cookie;
                if ((headerCookie == null || headerCookie.isEmpty()) && allowGlobalCookie) {
                    try {
                        headerCookie = CookieManager.getInstance().getCookie(url);
                    } catch (Exception ignored) {
                    }
                }
                if (headerCookie != null && !headerCookie.isEmpty()) {
                    request.addRequestHeader("Cookie", headerCookie);
                }
            }
            if (host.browserSettings.isDnt()) {
                request.addRequestHeader("DNT", "1");
            }

            DownloadManager manager = (DownloadManager) host.getSystemService(android.content.Context.DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(host,
                        host.getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(host, R.string.download_failed, Toast.LENGTH_SHORT).show();
        }
    }

    void onStoragePermissionResult(@NonNull int[] grantResults) {
        boolean storageGranted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (sheet.pendingUrl != null) {
            if (storageGranted) {
                enqueueDownloadNow(sheet.pendingUrl, sheet.pendingUserAgent,
                        sheet.pendingContentDisposition, sheet.pendingMimeType, sheet.pendingReferer,
                        sheet.pendingDownloadCookie, sheet.pendingDownloadAllowGlobalCookie);
            } else {
                Toast.makeText(host, R.string.download_storage_denied,
                        Toast.LENGTH_LONG).show();
            }
            sheet.pendingUrl = null;
            sheet.pendingUserAgent = null;
            sheet.pendingContentDisposition = null;
            sheet.pendingMimeType = null;
            sheet.pendingReferer = null;
            sheet.pendingDownloadCookie = null;
            sheet.pendingDownloadAllowGlobalCookie = true;
        }
        if (sheet.pendingMediaDownload != null) {
            MediaItem pending = sheet.pendingMediaDownload;
            sheet.pendingMediaDownload = null;
            if (storageGranted) {
                sheet.startMediaDownload(pending, null);
            } else {
                Toast.makeText(host, R.string.download_storage_denied,
                        Toast.LENGTH_LONG).show();
            }
        }
    }


}
