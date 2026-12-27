package com.mt.browser;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.view.View;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns runtime permission and permission-prompt state for the browser: file uploads,
 * camera/microphone requests, geolocation prompts, notification permission and the legacy
 * storage permission hand-off used by downloads.
 */
final class PermissionManager {

    static final int REQUEST_WRITE_STORAGE = 42;
    static final int REQUEST_WEB_PERMISSION = 43;
    static final int REQUEST_WEB_GEO = 44;
    static final int REQUEST_NOTIFICATIONS = 45;

    private final MainActivity host;
    private SitePermissionStore sitePermissions;

    SitePermissionStore sitePermissions() {
        if (sitePermissions == null) {
            sitePermissions = new SitePermissionStore(host);
        }
        return sitePermissions;
    }

    private ValueCallback<Uri[]> fileChooserCallback;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private PermissionRequest pendingWebPermission;
    private String[] pendingWebResources;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingGeoOrigin;

    PermissionManager(@NonNull MainActivity host) {
        this.host = host;
    }

    /** Binds the activity-result launcher owned by the host activity. */
    void attachFileChooserLauncher(@NonNull ActivityResultLauncher<Intent> launcher) {
        fileChooserLauncher = launcher;
    }

    // ------------------------------------------------------------------
    // File upload chooser
    // ------------------------------------------------------------------

    /** Opens the system document picker for a page's {@code <input type=file>}. */
    void openFileChooser(@NonNull ValueCallback<Uri[]> callback,
                         @NonNull WebChromeClient.FileChooserParams params) {
        if (fileChooserCallback != null) {
            fileChooserCallback.onReceiveValue(null);
        }
        fileChooserCallback = callback;
        if (fileChooserLauncher == null) {
            fileChooserCallback = null;
            callback.onReceiveValue(null);
            return;
        }
        try {
            fileChooserLauncher.launch(params.createIntent());
        } catch (Exception e) {
            fileChooserCallback = null;
            callback.onReceiveValue(null);
        }
    }

    void onFileChooserResult(@NonNull ActivityResult result) {
        if (fileChooserCallback == null) {
            return;
        }
        Uri[] uris = WebChromeClient.FileChooserParams.parseResult(
                result.getResultCode(), result.getData());
        fileChooserCallback.onReceiveValue(uris);
        fileChooserCallback = null;
    }

    // ------------------------------------------------------------------
    // Web page permission prompts
    // ------------------------------------------------------------------

    /** Camera / microphone / DRM requests from a web page, like Chrome's site permission prompt. */
    void handleWebPermission(@NonNull final PermissionRequest request) {
        Tab active = host.getActiveTab();
        String origin = request.getOrigin() == null ? ""
                : SitePermissions.normalizeOrigin(request.getOrigin().toString());
        String originHost = host.extractDomain(origin);
        if (active == null || active.start || origin.isEmpty()
                || !originHost.equals(host.extractDomain(active.url))) {
            request.deny();
            return;
        }
        if (pendingWebPermission != null) {
            pendingWebPermission.deny();
            pendingWebPermission = null;
            pendingWebResources = null;
        }
        List<String> silent = new ArrayList<>();
        final List<String> ask = new ArrayList<>();
        final List<String> askKinds = new ArrayList<>();
        StringBuilder what = new StringBuilder();
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) {
                silent.add(r);
                continue;
            }
            String kind = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)
                    ? SitePermissions.CAMERA
                    : PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)
                    ? SitePermissions.MICROPHONE : null;
            if (kind == null) {
                continue;
            }
            int remembered = sitePermissions().state(origin, kind, active.incognito);
            if (remembered == SitePermissions.BLOCK) {
                continue; // remembered block: auto-deny this resource
            }
            if (remembered == SitePermissions.ALLOW) {
                silent.add(r);
                continue;
            }
            ask.add(r);
            askKinds.add(kind);
            what.append(what.length() > 0 ? " & " : "")
                    .append(kind.equals(SitePermissions.CAMERA) ? "camera" : "microphone");
        }
        if (ask.isEmpty()) {
            grantWebPermission(request, silent, ask);
            return;
        }
        if (host.isFinishing()) {
            request.deny();
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle(host.hostLabel(request.getOrigin().toString()))
                .setMessage(host.getString(R.string.site_permission_message, what.toString()))
                .setPositiveButton(R.string.allow_once, (d, w) ->
                        grantWebPermission(request, silent, ask))
                .setNeutralButton(R.string.allow_always, (d, w) -> {
                    for (String kind : askKinds) {
                        sitePermissions().set(origin, kind,
                                SitePermissions.ALLOW, active.incognito);
                    }
                    grantWebPermission(request, silent, ask);
                })
                .setNegativeButton(R.string.block, (d, w) -> {
                    for (String kind : askKinds) {
                        sitePermissions().set(origin, kind,
                                SitePermissions.BLOCK, active.incognito);
                    }
                    if (silent.isEmpty()) {
                        request.deny();
                    } else {
                        request.grant(silent.toArray(new String[0]));
                    }
                })
                .setOnCancelListener(d -> request.deny())
                .show();
    }

    private void grantWebPermission(@NonNull PermissionRequest request,
                                    @NonNull List<String> silent,
                                    @NonNull List<String> ask) {
        List<String> allowed = new ArrayList<>(silent);
        allowed.addAll(ask);
        if (allowed.isEmpty()) {
            request.deny();
            return;
        }
        List<String> needed = new ArrayList<>();
        for (String r : ask) {
            String perm = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)
                    ? Manifest.permission.CAMERA : Manifest.permission.RECORD_AUDIO;
            if (host.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
                    && !needed.contains(perm)) {
                needed.add(perm);
            }
        }
        // Remembered allow still needs the Android runtime permission.
        for (String r : silent) {
            String perm = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)
                    ? Manifest.permission.CAMERA
                    : PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)
                    ? Manifest.permission.RECORD_AUDIO : null;
            if (perm != null
                    && host.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
                    && !needed.contains(perm)) {
                needed.add(perm);
            }
        }
        if (needed.isEmpty()) {
            request.grant(allowed.toArray(new String[0]));
        } else {
            pendingWebPermission = request;
            pendingWebResources = allowed.toArray(new String[0]);
            host.requestPermissions(needed.toArray(new String[0]),
                    REQUEST_WEB_PERMISSION);
        }
    }

    /** Location request from a web page. */
    void handleGeolocationPrompt(@NonNull final String origin,
                                 @NonNull final GeolocationPermissions.Callback callback) {
        Tab active = host.getActiveTab();
        String normalized = SitePermissions.normalizeOrigin(origin);
        if (active == null || active.start || normalized.isEmpty()
                || !host.extractDomain(origin).equals(host.extractDomain(active.url))) {
            callback.invoke(origin, false, false);
            return;
        }
        int remembered = sitePermissions().state(normalized,
                SitePermissions.LOCATION, active.incognito);
        if (remembered == SitePermissions.BLOCK) {
            callback.invoke(origin, false, false);
            return;
        }
        if (remembered == SitePermissions.ALLOW) {
            grantGeolocation(origin, callback);
            return;
        }
        if (pendingGeoCallback != null) {
            pendingGeoCallback.invoke(pendingGeoOrigin, false, false);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
        if (host.isFinishing()) {
            callback.invoke(origin, false, false);
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle(host.hostLabel(origin))
                .setMessage(R.string.site_location_message)
                .setPositiveButton(R.string.allow_once, (d, w) ->
                        grantGeolocation(origin, callback))
                .setNeutralButton(R.string.allow_always, (d, w) -> {
                    sitePermissions().set(normalized, SitePermissions.LOCATION,
                            SitePermissions.ALLOW, active.incognito);
                    grantGeolocation(origin, callback);
                })
                .setNegativeButton(R.string.block, (d, w) -> {
                    sitePermissions().set(normalized, SitePermissions.LOCATION,
                            SitePermissions.BLOCK, active.incognito);
                    callback.invoke(origin, false, false);
                })
                .setOnCancelListener(d -> callback.invoke(origin, false, false))
                .show();
    }

    private void grantGeolocation(@NonNull String origin,
                                  @NonNull GeolocationPermissions.Callback callback) {
        if (host.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED) {
            callback.invoke(origin, true, false);
        } else {
            pendingGeoCallback = callback;
            pendingGeoOrigin = origin;
            host.requestPermissions(
                    new String[]{Manifest.permission.ACCESS_FINE_LOCATION},
                    REQUEST_WEB_GEO);
        }
    }

    // ------------------------------------------------------------------
    // Runtime permission requests and results
    // ------------------------------------------------------------------

    /** True when API 28 or older still needs WRITE_EXTERNAL_STORAGE for Downloads. */
    boolean needsLegacyStoragePermission() {
        return Build.VERSION.SDK_INT <= Build.VERSION_CODES.P
                && host.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED;
    }

    /** Requests the legacy storage permission used before scoped storage. */
    void requestLegacyStoragePermission() {
        host.requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                REQUEST_WRITE_STORAGE);
    }

    /** Android 13+ hides the progress notification without this runtime permission. */
    void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        if (host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (host.browserSettings.prefs() != null
                && host.browserSettings.prefs().getBoolean("notif_perm_asked", false)
                && !host.shouldShowRequestPermissionRationale(
                        Manifest.permission.POST_NOTIFICATIONS)) {
            return; // permanently denied: do not nag on every download
        }
        if (host.browserSettings.prefs() != null) {
            host.browserSettings.prefs().edit().putBoolean("notif_perm_asked", true).apply();
        }
        host.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQUEST_NOTIFICATIONS);
    }

    /** Routes runtime permission results to the pending prompt or download request. */
    void onRequestPermissionsResult(int requestCode, @NonNull int[] grantResults) {
        if (requestCode == REQUEST_WEB_PERMISSION) {
            if (pendingWebPermission != null) {
                boolean ok = grantResults.length > 0;
                for (int r : grantResults) {
                    ok &= r == PackageManager.PERMISSION_GRANTED;
                }
                if (ok) {
                    pendingWebPermission.grant(pendingWebResources);
                } else {
                    pendingWebPermission.deny();
                }
            }
            pendingWebPermission = null;
            pendingWebResources = null;
            return;
        }
        if (requestCode == REQUEST_WEB_GEO) {
            if (pendingGeoCallback != null) {
                boolean ok = grantResults.length > 0
                        && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                pendingGeoCallback.invoke(pendingGeoOrigin, ok, false);
            }
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
            return;
        }
        if (requestCode == REQUEST_NOTIFICATIONS) {
            // Only affects the progress notification; downloads continue either way.
            return;
        }
        if (requestCode == REQUEST_WRITE_STORAGE) {
            host.browserController.onStoragePermissionResult(grantResults);
        }
    }

    /** Releases any prompt callbacks held while the activity is being destroyed. */
    void onDestroy() {
        if (pendingWebPermission != null) {
            pendingWebPermission.deny();
            pendingWebPermission = null;
            pendingWebResources = null;
        }
        if (pendingGeoCallback != null) {
            pendingGeoCallback.invoke(pendingGeoOrigin, false, false);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
        if (fileChooserCallback != null) {
            fileChooserCallback.onReceiveValue(null);
            fileChooserCallback = null;
        }
        fileChooserLauncher = null;
    }
}
