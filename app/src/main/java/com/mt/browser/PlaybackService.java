package com.mt.browser;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.core.content.ContextCompat;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.Collections;

/**
 * Background playback for MT Browser's own Media3 player.
 *
 * <p>Ownership model: {@link PlayerActivity} creates the {@link ExoPlayer} (with its
 * header profiles, MIME fallback and ClearKey DRM), then hands it to this service via
 * {@link #attachAndStart}. The service owns the single {@link MediaSession} wrapping
 * that player and keeps both alive while the activity is backgrounded, the screen is
 * off, or the activity is reclaimed by the system. Returning to the activity reuses
 * the same player/session — a second one is never created for the same media.
 *
 * <p>Playback stops and everything is released exactly once on explicit close only:
 * the user finishing PlayerActivity, the notification Stop action, or the task being
 * removed from Recents. If the system destroys this service on its own, only the
 * session is released; the player survives and the activity re-attaches the service
 * when it returns.
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlaybackService extends MediaSessionService {

    private static final String ACTION_STOP = "com.mt.browser.action.STOP_PLAYBACK";
    private static final String CHANNEL_ID = "playback";

    private static final Object LOCK = new Object();
    @Nullable
    private static ExoPlayer sharedPlayer;
    @Nullable
    private static String sharedUrl;
    @Nullable
    private static Intent sessionActivityIntent;
    @Nullable
    private static Player.Listener activityListener;
    @Nullable
    private static PlaybackService instance;

    @Nullable
    private MediaSession session;

    // ---------------------------------------------------------------------------------
    // Static entry points used by PlayerActivity
    // ---------------------------------------------------------------------------------

    /**
     * Hands {@code player} to the service and starts it in the foreground. Safe to
     * call again for the same player (e.g. when the activity returns): the existing
     * session is reused, never duplicated.
     */
    static void attachAndStart(@NonNull Context context, @NonNull ExoPlayer player,
                               @Nullable String url, @Nullable Intent activityIntent) {
        synchronized (LOCK) {
            sharedPlayer = player;
            sharedUrl = url;
            if (activityIntent != null) {
                sessionActivityIntent = new Intent(activityIntent);
            }
        }
        Intent intent = new Intent(context, PlaybackService.class);
        try {
            if (player.getPlayWhenReady()) {
                ContextCompat.startForegroundService(context, intent);
            } else {
                // Paused: a plain start creates the session for lock-screen resume
                // without the foreground-service start timeout. MediaSessionService
                // promotes itself when playback actually starts.
                context.startService(intent);
            }
        } catch (Exception ignored) {
            // Service start can be refused if the app is already in the background;
            // playback itself continues and the next foreground attach retries.
        }
        PlaybackService running = instance;
        if (running != null) {
            running.ensureSession();
        }
    }

    @Nullable
    static ExoPlayer getSharedPlayer() {
        synchronized (LOCK) {
            return sharedPlayer;
        }
    }

    @Nullable
    static String getSharedUrl() {
        synchronized (LOCK) {
            return sharedUrl;
        }
    }

    /**
     * Registers the activity's player listener, replacing any previous activity's so
     * a destroyed activity never receives callbacks (or leaks) while backgrounded.
     */
    static void setActivityListener(@NonNull ExoPlayer player,
                                    @Nullable Player.Listener listener) {
        synchronized (LOCK) {
            if (activityListener != null && activityListener != listener) {
                player.removeListener(activityListener);
            }
            activityListener = listener;
            if (listener != null) {
                player.addListener(listener);
            }
        }
    }

    static void clearActivityListener(@NonNull ExoPlayer player,
                                      @NonNull Player.Listener listener) {
        synchronized (LOCK) {
            if (activityListener == listener) {
                player.removeListener(listener);
                activityListener = null;
            }
        }
    }

    /**
     * Explicit close: stops playback, releases player and session exactly once, and
     * stops the service. When {@code expected} is non-null this is a no-op if a
     * different (newer) player has already taken over.
     */
    static void shutdownPlayback(@NonNull Context context, @Nullable ExoPlayer expected) {
        PlaybackService running = instance;
        if (running != null) {
            running.shutdown(expected);
            return;
        }
        // Service not running (never started or already destroyed): release directly.
        ExoPlayer player;
        String url;
        synchronized (LOCK) {
            if (expected != null && sharedPlayer != expected) {
                return;
            }
            player = sharedPlayer;
            url = sharedUrl;
            sharedPlayer = null;
            sharedUrl = null;
            sessionActivityIntent = null;
            activityListener = null;
        }
        if (player != null) {
            saveResumePosition(context, player, url);
            player.stop();
            player.release();
        }
        try {
            context.stopService(new Intent(context, PlaybackService.class));
        } catch (Exception ignored) {
            // Already stopped.
        }
    }

    /** Same resume-position rule as PlayerActivity, so a notification stop resumes. */
    private static void saveResumePosition(@NonNull Context context,
                                           @NonNull ExoPlayer player,
                                           @Nullable String url) {
        if (url == null || player.isCurrentMediaItemLive()) {
            return;
        }
        long duration = player.getDuration();
        long position = player.getCurrentPosition();
        if (duration <= 0) {
            return;
        }
        android.content.SharedPreferences prefs = context.getSharedPreferences(
                PlayerActivity.RESUME_PREFS, Context.MODE_PRIVATE);
        String key = PlayerActivity.resumeKey(url);
        android.content.SharedPreferences.Editor editor = prefs.edit();
        if (position > 10_000 && position < duration * 0.95) {
            editor.putLong(key, position);
        } else {
            editor.remove(key);
        }
        editor.apply();
    }

    // ---------------------------------------------------------------------------------
    // Service lifecycle
    // ---------------------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        setMediaNotificationProvider(new DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.playback_channel_name)
                .build());
        ensureSession();
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown(null);
            return START_NOT_STICKY;
        }
        ensureSession();
        return super.onStartCommand(intent, flags, startId);
    }

    @Nullable
    @Override
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        ensureSession();
        return session;
    }

    /** Swiping the app away from Recents is an explicit close: stop everything. */
    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        shutdown(null);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        // System-initiated destroy: release only the session. The player is owned by
        // the static holder and survives; PlayerActivity re-attaches on return.
        // Explicit shutdown() clears the statics first, so this never double-releases.
        if (session != null) {
            removeSession(session);
            session.release();
            session = null;
        }
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    private void shutdown(@Nullable ExoPlayer expected) {
        ExoPlayer player;
        String url;
        synchronized (LOCK) {
            if (expected != null && sharedPlayer != expected) {
                return;
            }
            player = sharedPlayer;
            url = sharedUrl;
            sharedPlayer = null;
            sharedUrl = null;
            sessionActivityIntent = null;
            activityListener = null;
        }
        if (player != null) {
            saveResumePosition(this, player, url);
            player.stop();
        }
        if (session != null) {
            removeSession(session);
            session.release();
            session = null;
        }
        if (player != null) {
            player.release();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void ensureSession() {
        if (session != null) {
            return;
        }
        ExoPlayer player;
        Intent activityIntent;
        synchronized (LOCK) {
            player = sharedPlayer;
            activityIntent = sessionActivityIntent;
        }
        if (player == null) {
            return;
        }
        MediaSession.Builder builder = new MediaSession.Builder(this, player)
                .setId("mt_player")
                .setCallback(new SessionCallback())
                .setCustomLayout(Collections.singletonList(stopButton()));
        PendingIntent sessionActivity = sessionActivityPendingIntent(activityIntent);
        if (sessionActivity != null) {
            builder.setSessionActivity(sessionActivity);
        }
        session = builder.build();
        addSession(session);
    }

    @Nullable
    private PendingIntent sessionActivityPendingIntent(@Nullable Intent activityIntent) {
        Intent intent = activityIntent != null
                ? new Intent(activityIntent)
                : new Intent(this, PlayerActivity.class);
        intent.setClass(this, PlayerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @NonNull
    private CommandButton stopButton() {
        return new CommandButton.Builder(CommandButton.ICON_STOP)
                .setSessionCommand(new SessionCommand(ACTION_STOP, Bundle.EMPTY))
                .setDisplayName(getString(R.string.playback_stop))
                .build();
    }

    private final class SessionCallback implements MediaSession.Callback {
        @NonNull
        @Override
        public MediaSession.ConnectionResult onConnect(
                @NonNull MediaSession mediaSession,
                @NonNull MediaSession.ControllerInfo controller) {
            SessionCommands commands = new SessionCommands.Builder()
                    .addSessionCommands(
                            MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.commands)
                    .add(new SessionCommand(ACTION_STOP, Bundle.EMPTY))
                    .build();
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(mediaSession)
                    .setAvailableSessionCommands(commands)
                    .setCustomLayout(ImmutableList.of(stopButton()))
                    .build();
        }

        @NonNull
        @Override
        public ListenableFuture<SessionResult> onCustomCommand(
                @NonNull MediaSession mediaSession,
                @NonNull MediaSession.ControllerInfo controller,
                @NonNull SessionCommand command,
                @NonNull Bundle args) {
            if (ACTION_STOP.equals(command.customAction)) {
                shutdown(null);
                return Futures.immediateFuture(
                        new SessionResult(SessionResult.RESULT_SUCCESS));
            }
            return Futures.immediateFuture(
                    new SessionResult(SessionError.ERROR_NOT_SUPPORTED));
        }
    }
}
