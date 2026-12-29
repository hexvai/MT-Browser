package com.mt.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;

/**
 * Keeps the process alive while multi-connection downloads are running and shows a
 * single progress notification for all active downloads.
 *
 * <p>The service is declared in the manifest with {@code foregroundServiceType="dataSync"}.
 * If Android refuses to promote it to foreground (background start restrictions), the
 * exception is swallowed: downloads keep running in-process instead of crashing.
 */
public final class DownloadService extends Service {

    private static final String CHANNEL_ID = "mt_downloads";
    private static final int NOTIFICATION_ID = 0x4D54;
    private static final String ACTION_CANCEL_ALL = "com.mt.browser.action.CANCEL_ALL";
    private static final int TERMINAL_NOTIFICATION_ID = NOTIFICATION_ID + 1;

    @Nullable
    private FastDownloadManager manager;
    @Nullable
    private FastDownloadManager.Listener listener;
    private boolean foregroundStarted = false;
    /** Terminal tasks already reported (seeded with pre-existing history). */
    private final Set<String> terminalNotified = new HashSet<>();

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        manager = FastDownloadManager.get(this);
        for (FastDownloadManager.Task task : manager.getTasks()) {
            if (!task.isActive()) {
                terminalNotified.add(task.id);
            }
        }
        listener = this::updateNotification;
        manager.addListener(listener);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL_ALL.equals(intent.getAction())) {
            cancelAll();
            return START_NOT_STICKY;
        }
        FastDownloadManager current = manager;
        if (current == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // Always promote within the startForegroundService() window; updateNotification()
        // stops the service again if the last task already finished.
        startForegroundCompat(buildNotification());
        updateNotification();
        // Restarted by the system if the process is killed while downloads run;
        // FastDownloadManager.get() in onCreate() resumes the saved partial work.
        return START_STICKY;
    }

    private void cancelAll() {
        FastDownloadManager current = manager;
        if (current != null) {
            for (FastDownloadManager.Task task : current.getTasks()) {
                if (task.isActive()) {
                    terminalNotified.add(task.id); // user-initiated: no alert
                }
            }
            current.cancelAll();
        }
        stopForegroundCompat();
        stopSelf();
    }

    private void updateNotification() {
        FastDownloadManager current = manager;
        if (current == null) {
            stopSelf();
            return;
        }
        int active = 0;
        for (FastDownloadManager.Task task : current.getTasks()) {
            if (task.isRunningOrQueued()) {
                active++;
            }
        }
        notifyTerminal(current);
        // Paused-only downloads do not need the foreground service; resuming starts it again.
        if (active == 0) {
            stopForegroundCompat();
            stopSelf();
            return;
        }
        Notification notification = buildNotification();
        if (foregroundStarted) {
            // Already foreground: plain notify avoids re-promotion churn.
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, notification);
            } else {
                startForegroundCompat(notification);
            }
        } else {
            startForegroundCompat(notification);
        }
    }

    /** One completion/failure alert per task that finishes while we run. */
    private void notifyTerminal(@NonNull FastDownloadManager current) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        for (FastDownloadManager.Task task : current.getTasks()) {
            boolean done = task.status == FastDownloadManager.STATUS_COMPLETED;
            boolean failed = task.status == FastDownloadManager.STATUS_FAILED;
            if ((!done && !failed) || !terminalNotified.add(task.id)) {
                continue;
            }
            Intent open = new Intent(this, DownloadActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(task.fileName != null && !task.fileName.isEmpty()
                            ? task.fileName
                            : getString(R.string.download_notification_title))
                    .setContentText(getString(done
                            ? R.string.download_completed
                            : R.string.download_failed_short))
                    .setContentIntent(PendingIntent.getActivity(
                            this, 2, open, pendingFlags))
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                    .build();
            try {
                nm.notify(TERMINAL_NOTIFICATION_ID, notification);
            } catch (Exception ignored) {
                // POST_NOTIFICATIONS denied: the in-app list still shows it.
            }
        }
    }

    @NonNull
    private Notification buildNotification() {
        FastDownloadManager current = manager;
        int active = 0;
        int waitingForWifi = 0;
        long speed = 0;
        int progress = -1;
        String title = getString(R.string.download_notification_title);
        FastDownloadManager.Task primary = null;
        if (current != null) {
            for (FastDownloadManager.Task task : current.getTasks()) {
                if (task.isWaitingForWifi()) {
                    waitingForWifi++;
                }
                if (!task.isRunningOrQueued()) {
                    continue;
                }
                active++;
                if (task.status == FastDownloadManager.STATUS_RUNNING) {
                    speed += Math.max(0, task.speedBps);
                    if (primary == null) {
                        primary = task;
                    }
                } else if (primary == null) {
                    primary = task;
                }
            }
            // Title and progress describe the same (primary) task.
            if (primary != null) {
                if (primary.fileName != null && !primary.fileName.isEmpty()) {
                    title = primary.fileName;
                }
                if (primary.totalBytes > 0) {
                    progress = primary.getProgressPercent();
                }
            }
        }
        String text;
        if (active <= 0 && waitingForWifi > 0) {
            text = getString(R.string.download_waiting_for_wifi_count, waitingForWifi);
        } else if (active <= 0) {
            text = getString(R.string.download_notification_preparing);
        } else if (primary != null && primary.preparing
                && primary.getDownloadedBytes() == 0) {
            text = getString(R.string.download_preparing);
        } else {
            text = active + " " + getString(active == 1
                    ? R.string.download_notification_one : R.string.download_notification_many);
            if (speed > 0) {
                text += " · " + formatSpeed(speed);
            }
            if (waitingForWifi > 0) {
                text += " · " + getString(
                        R.string.download_waiting_for_wifi_count, waitingForWifi);
            }
        }

        Intent open = new Intent(this, DownloadActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open, pendingFlags);

        Intent cancel = new Intent(this, DownloadService.class);
        cancel.setAction(ACTION_CANCEL_ALL);
        PendingIntent cancelIntent = PendingIntent.getService(this, 1, cancel, pendingFlags);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(R.drawable.ic_close, getString(R.string.download_cancel_all),
                        cancelIntent);
        if (progress >= 0) {
            builder.setProgress(100, progress, false);
        } else {
            builder.setProgress(0, 0, true);
        }
        return builder.build();
    }

    private void startForegroundCompat(@NonNull Notification notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foregroundStarted = true;
        } catch (Exception ignored) {
            // Starting a foreground service can be restricted on newer Android versions.
            // Stopping avoids the "did not call startForeground" crash; the download keeps
            // running in-process.
            stopSelf();
        }
    }

    private void stopForegroundCompat() {
        foregroundStarted = false;
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {
            stopForeground(true);
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.download_notification_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.download_notification_channel_desc));
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    @NonNull
    private static String formatSpeed(long bytesPerSecond) {
        double kb = bytesPerSecond / 1024.0;
        if (kb >= 1024) {
            return String.format(Locale.US, "%.1f MB/s", kb / 1024.0);
        }
        return String.format(Locale.US, "%.0f KB/s", kb);
    }

    @Override
    public void onDestroy() {
        FastDownloadManager current = manager;
        FastDownloadManager.Listener currentListener = listener;
        if (current != null && currentListener != null) {
            current.removeListener(currentListener);
        }
        manager = null;
        listener = null;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
