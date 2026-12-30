package com.mt.browser;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Extracted from FastDownloadManager (behavior-preserving split). */
final class DownloadGate {
    private final FastDownloadManager mgr;

    DownloadGate(FastDownloadManager mgr) {
        this.mgr = mgr;
    }

    // ------------------------------------------------------------------
    // Wi-Fi-only
    // ------------------------------------------------------------------

    public boolean isWifiOnly() {
        return mgr.wifiOnly;
    }

    /**
     * Turns Wi-Fi-only on or off (persisted, default off). Turning it on while
     * on a metered network immediately holds every queued/running download as
     * waiting-for-Wi-Fi; turning it off resumes exactly those held downloads
     * (user-paused downloads stay paused either way).
     *
     * @return downloads held (turning on) or resumed (turning off)
     */
    public int setWifiOnly(boolean enabled) {
        mgr.wifiOnly = enabled;
        mgr.prefs.edit().putBoolean(FastDownloadManager.KEY_WIFI_ONLY, enabled).apply();
        int affected;
        if (enabled) {
            affected = shouldWaitForWifi() ? mgr.pauseActiveInternal(FastDownloadManager.PAUSE_WIFI) : 0;
        } else {
            affected = resumeWifiWaiting();
        }
        mgr.notifyChanged();
        return affected;
    }


    // ---- Smart download settings ----
    public boolean isFolderByType() { return mgr.prefs.getBoolean("folder_by_type", false); }
    public void setFolderByType(boolean v) {
        mgr.prefs.edit().putBoolean("folder_by_type", v).apply(); mgr.notifyChanged();
    }
    public long speedLimitBps() { return mgr.prefs.getLong("speed_limit_bps", 0L); }
    public void setSpeedLimitBps(long bps) {
        mgr.prefs.edit().putLong("speed_limit_bps", Math.max(0L, bps)).apply();
        mgr.speedBucket.setRate(bps);
        mgr.notifyChanged();
    }
    public boolean isScheduleEnabled() { return mgr.prefs.getBoolean("schedule_enabled", false); }
    public int scheduleStartHour() { return mgr.prefs.getInt("schedule_start_hour", 2); }
    public int scheduleStartMinute() { return mgr.prefs.getInt("schedule_start_minute", 0); }
    public int scheduleEndHour() { return mgr.prefs.getInt("schedule_end_hour", -1); }
    public int scheduleEndMinute() { return mgr.prefs.getInt("schedule_end_minute", 0); }
    public void setSchedule(boolean enabled, int startHour, int startMinute,
                            int endHour, int endMinute) {
        mgr.prefs.edit().putBoolean("schedule_enabled", enabled)
                .putInt("schedule_start_hour", startHour)
                .putInt("schedule_start_minute", startMinute)
                .putInt("schedule_end_hour", endHour)
                .putInt("schedule_end_minute", endMinute).apply();
        if (enabled) {
            armScheduleAlarm();
            // Hold active downloads outside the window.
            if (!isInScheduleWindow()) {
                mgr.pauseActiveInternal(FastDownloadManager.PAUSE_SCHEDULED);
            }
        } else {
            resumeScheduled();
        }
        mgr.notifyChanged();
    }
    public boolean isInScheduleWindow() {
        return !isScheduleEnabled() || SmartDownload.inWindow(System.currentTimeMillis(),
                scheduleStartHour(), scheduleStartMinute(),
                scheduleEndHour(), scheduleEndMinute());
    }
    public long nextScheduleStart() {
        return SmartDownload.nextStart(System.currentTimeMillis(),
                scheduleStartHour(), scheduleStartMinute());
    }
    void armScheduleAlarm() {
        try {
            android.app.AlarmManager alarms = (android.app.AlarmManager)
                    mgr.appContext.getSystemService(Context.ALARM_SERVICE);
            if (alarms == null) return;
            android.content.Intent intent = new android.content.Intent(
                    mgr.appContext, DownloadScheduleReceiver.class);
            android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(
                    mgr.appContext, 42, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_IMMUTABLE);
            long at = nextScheduleStart();
            // Inexact: no exact-alarm permission nag; in-app mgr.resume also checks.
            alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending);
        } catch (Exception e) {
            Log.w(FastDownloadManager.TAG, "Could not arm download schedule", e);
        }
    }
    /** Called by the schedule/boot receiver and on manager start. */
    public void onScheduleAlarm() {
        if (!isScheduleEnabled()) return;
        if (isInScheduleWindow()) {
            resumeScheduled();
        }
        armScheduleAlarm();
    }
    int resumeScheduled() {
        int resumed = 0;
        for (FastDownloadManager.Task task : new ArrayList<>(mgr.tasks.values())) {
            if (task.isScheduled()) {
                task.scheduledAt = 0;
                if (mgr.enqueueRun(task)) resumed++;
            }
        }
        return resumed;
    }

    /**
     * True when the current network may be used under Wi-Fi-only: unmetered
     * Wi-Fi, ethernet or VPN (a metered hotspot reports metered and is held).
     * No network at all is not allowed, so downloads wait instead of failing.
     */
    public boolean isWifiOnlySatisfied() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    mgr.appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true; // cannot tell: never brick downloads on a lookup failure
            }
            Network network = cm.getActiveNetwork();
            if (network == null) {
                return false;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
                return false;
            }
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Exception e) {
            Log.w(FastDownloadManager.TAG, "Could not read network state", e);
            return true;
        }
    }

    /** True when Wi-Fi-only currently forbids starting/resuming a download. */
    public boolean shouldWaitForWifi() {
        return mgr.wifiOnly && !isWifiOnlySatisfied();
    }

    public boolean isWaitingForWifi(@Nullable String id) {
        FastDownloadManager.Task task = mgr.getTask(id);
        return task != null && task.isWaitingForWifi();
    }

    public int getWaitingForWifiCount() {
        int count = 0;
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.isWaitingForWifi()) {
                count++;
            }
        }
        return count;
    }

    /**
     * One manager-level default-network callback for the singleton's lifetime.
     * Events are debounced on the main handler so a Wi-Fi/mobile handover does
     * not thrash mgr.pause/mgr.resume; evaluation itself is idempotent.
     */
    void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    mgr.appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || mgr.networkCallback != null) {
                return;
            }
            mgr.networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    scheduleNetworkEvaluate();
                }

                @Override
                public void onLost(@NonNull Network network) {
                    scheduleNetworkEvaluate();
                }

                @Override
                public void onCapabilitiesChanged(@NonNull Network network,
                                                  @NonNull NetworkCapabilities caps) {
                    scheduleNetworkEvaluate();
                }
            };
            cm.registerDefaultNetworkCallback(mgr.networkCallback);
        } catch (Exception e) {
            mgr.networkCallback = null;
            Log.w(FastDownloadManager.TAG, "Could not watch network changes", e);
        }
    }

    void scheduleNetworkEvaluate() {
        mgr.mainHandler.removeCallbacks(mgr.networkEvaluateRunnable);
        mgr.mainHandler.postDelayed(mgr.networkEvaluateRunnable, 500);
    }

    /** Any usable internet network right now (metered or not). */
    boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    mgr.appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true; // cannot tell: never brick downloads on a lookup failure
            }
            Network network = cm.getActiveNetwork();
            if (network == null) {
                return false;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Network-regain recovery plus Wi-Fi-only gating: downloads auto-paused
     * by connectivity loss resume when a network returns (enqueueRun still
     * re-checks Wi-Fi-only/schedule), Wi-Fi-held ones resume on unmetered
     * Wi-Fi, and active ones are held when the network turns metered.
     */
    void evaluateNetworkForWifiOnly() {
        if (isOnline()) {
            resumeNetworkWaiting();
        }
        if (!mgr.wifiOnly) {
            return;
        }
        if (isWifiOnlySatisfied()) {
            resumeWifiWaiting();
        } else {
            mgr.pauseActiveInternal(FastDownloadManager.PAUSE_WIFI);
        }
    }

    /** Resumes only connectivity-paused downloads; other pauses untouched. */
    int resumeNetworkWaiting() {
        int resumed = 0;
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.isWaitingForNetwork() && mgr.resume(task.id)) {
                resumed++;
            }
        }
        return resumed;
    }

    /** Resumes only Wi-Fi-held downloads; user-paused ones are untouched. */
    int resumeWifiWaiting() {
        List<String> ids = new ArrayList<>();
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            if (task.isWaitingForWifi()) {
                ids.add(task.id);
            }
        }
        int resumed = 0;
        for (String id : ids) {
            if (mgr.resume(id)) {
                resumed++;
            }
        }
        return resumed;
    }

    /** Restores mgr.pause reasons from the persisted waiting set after a restart. */
    void applyPersistedWifiWaiting() {
        Set<String> waiting = readWifiWaitingIds();
        Set<String> kept = new HashSet<>();
        for (FastDownloadManager.Task task : mgr.getTasks()) {
            synchronized (task) {
                if (task.status == FastDownloadManager.STATUS_PAUSED && waiting.contains(task.id)) {
                    task.pauseReason = FastDownloadManager.PAUSE_WIFI;
                    kept.add(task.id);
                } else if (task.status == FastDownloadManager.STATUS_PAUSED
                        && task.pauseReason == FastDownloadManager.PAUSE_WIFI) {
                    // Legacy row: Wi-Fi reason without the persisted waiting
                    // marker was a user pause. Interrupted/network/scheduled
                    // reasons from the database are kept exactly as stored.
                    task.pauseReason = FastDownloadManager.PAUSE_USER;
                }
            }
        }
        if (!kept.equals(waiting)) {
            writeWifiWaitingIds(kept);
        }
    }

    @NonNull
    Set<String> readWifiWaitingIds() {
        synchronized (mgr.wifiWaitingLock) {
            Set<String> stored = mgr.prefs.getStringSet(FastDownloadManager.KEY_WIFI_WAITING_IDS, null);
            return stored == null ? new HashSet<>() : new HashSet<>(stored);
        }
    }

    void writeWifiWaitingIds(@NonNull Set<String> ids) {
        synchronized (mgr.wifiWaitingLock) {
            // commit(): the reason must be durable before a process death can
            // turn a Wi-Fi-held download into an auto-resuming one, or the reverse.
            mgr.prefs.edit().putStringSet(FastDownloadManager.KEY_WIFI_WAITING_IDS, new HashSet<>(ids)).commit();
        }
    }

    /** Adds/removes one id in the persisted waiting set, writing only on change. */
    void setWifiWaitingPersisted(@NonNull String id, boolean waiting) {
        synchronized (mgr.wifiWaitingLock) {
            Set<String> ids = readWifiWaitingIds();
            boolean changed = waiting ? ids.add(id) : ids.remove(id);
            if (changed) {
                writeWifiWaitingIds(ids);
            }
        }
    }

}
