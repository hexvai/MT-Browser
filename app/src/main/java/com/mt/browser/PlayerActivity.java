package com.mt.browser;

import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.PlayerView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;

/**
 * Plays a detected media link (HLS m3u8, DASH mpd, MP4/MKV/TS...) with Media3 ExoPlayer.
 *
 * - Replays the request headers captured from the WebView (sanitized), and fills in
 *   sensible defaults (User-Agent, Referer, Cookie) when they are missing.
 * - Falls back automatically across header profiles on 401/403/406.
 * - Falls back automatically across MIME candidates on format/parsing errors.
 * - DASH streams with a captured ClearKey KID+key are decrypted via ClearKey DRM.
 * - Custom controls overlay (PlayerView controller disabled): quality / audio /
 *   subtitle / speed / aspect sheets, lock, rotate, PiP, seek bar with buffered
 *   progress, and one gesture state machine (tap, double-tap seek, long-press
 *   2x, horizontal swipe seek, vertical brightness/volume). Pure decision logic
 *   lives in {@link PlayerControlsLogic}.
 */
@OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends AppCompatActivity {

    public static final String EXTRA_URL = "com.mt.browser.extra.MEDIA_URL";
    public static final String EXTRA_TITLE = "com.mt.browser.extra.MEDIA_TITLE";
    public static final String EXTRA_HEADERS = "com.mt.browser.extra.MEDIA_HEADERS";
    /**
     * False when playback originated in an isolated private tab. Profile 0 then uses
     * only the captured Cookie header and never reads the default CookieManager.
     */
    public static final String EXTRA_ALLOW_GLOBAL_COOKIE =
            "com.mt.browser.extra.ALLOW_GLOBAL_COOKIE";
    public static final String EXTRA_KIDS = "com.mt.browser.extra.MEDIA_KIDS";
    public static final String EXTRA_CLEARKEY = "com.mt.browser.extra.MEDIA_CLEARKEY";
    public static final String EXTRA_TYPE = "com.mt.browser.extra.MEDIA_TYPE";

    private static final String STATE_POSITION = "state_position";
    static final String RESUME_PREFS = "player_resume";
    private static final String STATE_PLAY_WHEN_READY = "state_play_when_ready";
    private static final String STATE_MIME_INDEX = "state_mime_index";
    private static final String STATE_HEADER_INDEX = "state_header_index";

    /** Empty string means "let ExoPlayer auto-detect the format". */
    private static final String MIME_AUTO = "";

    /** Seconds skipped per double-tap on the left/right half of the video. */
    private static final long DOUBLE_TAP_SEEK_MS = 10_000L;
    private static final long SEEK_FEEDBACK_VISIBLE_MS = 650L;

    private static final String FALLBACK_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    /**
     * Shared Media3 HTTP client. OkHttp pools and reuses keep-alive connections (HTTP/2
     * where available), making HLS/DASH playlist and segment fetching noticeably faster
     * than opening a fresh HttpURLConnection for each request.
     */
    private static final OkHttpClient PLAYER_HTTP_CLIENT = new OkHttpClient.Builder()
            .connectionPool(new ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            // Preserve the previous player policy: allow same-protocol redirects only.
            .followSslRedirects(false)
            .build();

    /** Headers that must never be replayed from a WebView capture. */
    private static final Set<String> BLOCKED_HEADERS = new LinkedHashSet<>();

    static {
        BLOCKED_HEADERS.add("host");
        BLOCKED_HEADERS.add("range");
        BLOCKED_HEADERS.add("if-range");
        BLOCKED_HEADERS.add("if-none-match");
        BLOCKED_HEADERS.add("if-modified-since");
        BLOCKED_HEADERS.add("content-length");
        BLOCKED_HEADERS.add("content-type");
        BLOCKED_HEADERS.add("connection");
        BLOCKED_HEADERS.add("keep-alive");
        BLOCKED_HEADERS.add("accept-encoding");
        BLOCKED_HEADERS.add("transfer-encoding");
        BLOCKED_HEADERS.add("te");
        BLOCKED_HEADERS.add("upgrade");
        BLOCKED_HEADERS.add("upgrade-insecure-requests");
    }

    @Nullable
    private ExoPlayer player;
    private final PlayerErrorListener playerErrorListener = new PlayerErrorListener();
    private boolean activityStarted = false;
    private PlayerView playerView;
    private OkHttpDataSource.Factory httpFactory;
    private FrameLayout errorOverlay;
    private TextView errorMessage;
    private TextView errorDetail;
    private TextView playerTitle;
    private View seekFeedback;
    private ImageView seekFeedbackIcon;
    private TextView seekFeedbackText;

    // Custom controls overlay views.
    private View controlsOverlay;
    private ImageButton playPauseBtn;
    private ImageButton rewindBtn;
    private ImageButton forwardBtn;
    private ImageButton subtitleBtn;
    private ImageButton unlockBtn;
    private SeekBar seekBar;
    private TextView currentTimeText;
    private TextView durationText;
    private TextView liveBadge;
    private TextView speedLabel;
    private TextView qualityLabel;
    private TextView aspectLabel;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean controlsVisible;
    private boolean locked;
    private boolean inPip;
    private boolean sheetOpen;
    private boolean scrubbing;
    private int aspectMode = PlayerControlsLogic.ASPECT_FIT;
    private float userSpeed = 1f;
    @Nullable
    private MTBottomSheetDialog optionsSheet;

    private final Runnable hideControlsRunnable = this::hideControls;
    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            if (!controlsVisible || inPip || !activityStarted) {
                return;
            }
            updateProgressViews();
            maybeResetRetryCounter();
            mainHandler.postDelayed(this, 250);
        }
    };

    // Gesture state machine: exactly one state owns each touch sequence.
    private static final int GESTURE_NONE = 0;
    private static final int GESTURE_TAP_CANDIDATE = 1;
    private static final int GESTURE_CONTROL = 2;
    private static final int GESTURE_VERTICAL = 3;
    private static final int GESTURE_HORIZONTAL_SEEK = 4;
    private static final int GESTURE_LONG_PRESS = 5;
    private static final int GESTURE_SWALLOWED = 6;
    private int gestureState = GESTURE_NONE;
    private float gestureDownRawX;
    private float gestureDownRawY;
    private float gestureLastRawY;
    private long previousDownTime;
    private float previousDownRawX;
    private float previousDownRawY;
    private int doubleTapSlop;
    private int touchSlop;
    private boolean controlsVisibleBeforeFirstTap;
    private boolean firstTapHitControl;
    private boolean swipeBrightness;
    private float swipeLevel;
    private long horizontalSeekStartPosition;
    private long horizontalSeekPreviewTarget;
    private float speedBeforeLongPress = 1f;

    private final Runnable longPressRunnable = () -> {
        if (gestureState != GESTURE_TAP_CANDIDATE) {
            return;
        }
        previousDownTime = 0;
        if (player != null && player.getPlayWhenReady()
                && player.getPlaybackState() != Player.STATE_IDLE
                && player.getPlaybackState() != Player.STATE_ENDED) {
            gestureState = GESTURE_LONG_PRESS;
            speedBeforeLongPress = userSpeed;
            player.setPlaybackSpeed(2f);
            showFeedbackPill("2x", R.drawable.ic_player_fast_forward, 0);
        } else {
            // Long hold while paused: swallow so release does not toggle controls.
            gestureState = GESTURE_SWALLOWED;
        }
    };

    private final Runnable hideSeekFeedbackRunnable = new Runnable() {
        @Override
        public void run() {
            if (seekFeedback == null) {
                return;
            }
            seekFeedback.animate().cancel();
            seekFeedback.animate()
                    .alpha(0f)
                    .setDuration(180)
                    .withEndAction(() -> {
                        if (seekFeedback != null) {
                            seekFeedback.setVisibility(View.GONE);
                        }
                    })
                    .start();
        }
    };

    private String currentUrl;
    private String currentTitle;
    private String currentType;
    private Map<String, String> capturedHeaders;
    private boolean allowGlobalCookie = true;

    private final List<String> mimeCandidates = new ArrayList<>();
    private final List<Map<String, String>> headerProfiles = new ArrayList<>();
    private int mimeIndex = 0;
    private int headerIndex = 0;
    /** Live-edge recoveries are capped so a broken stream can't loop forever. */
    private int liveRecoveryCount = 0;
    /** Network auto-retries done since playback last made real progress. */
    private int networkRetryCount = 0;
    private long retryFailedPosition = -1;
    @Nullable
    private Runnable pendingRetryRunnable;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_player);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        enterImmersive();

        // Keep content out of display cutouts / notches.
        final View content = findViewById(android.R.id.content);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout());
            v.setPadding(cut.left, cut.top, cut.right, cut.bottom);
            return insets;
        });

        currentUrl = getIntent().getStringExtra(EXTRA_URL);
        currentTitle = getIntent().getStringExtra(EXTRA_TITLE);
        currentType = getIntent().getStringExtra(EXTRA_TYPE);
        capturedHeaders = readHeaders();
        allowGlobalCookie = getIntent().getBooleanExtra(EXTRA_ALLOW_GLOBAL_COOKIE, true);

        if (currentTitle != null && !currentTitle.isEmpty()) {
            setTitle(currentTitle);
        }
        if (currentUrl == null || currentUrl.isEmpty()) {
            finish();
            return;
        }

        playerView = findViewById(R.id.playerView);
        playerTitle = findViewById(R.id.playerTitle);
        errorOverlay = findViewById(R.id.errorOverlay);
        errorMessage = findViewById(R.id.errorMessage);
        errorDetail = findViewById(R.id.errorDetail);
        Button errorRetryBtn = findViewById(R.id.errorRetryBtn);
        seekFeedback = findViewById(R.id.seekFeedback);
        seekFeedbackIcon = findViewById(R.id.seekFeedbackIcon);
        seekFeedbackText = findViewById(R.id.seekFeedbackText);
        ViewConfiguration viewConfig = ViewConfiguration.get(this);
        doubleTapSlop = viewConfig.getScaledDoubleTapSlop();
        touchSlop = viewConfig.getScaledTouchSlop();

        if (currentTitle != null && !currentTitle.isEmpty()) {
            playerTitle.setText(currentTitle);
        }
        setupControls();

        errorRetryBtn.setOnClickListener(v -> {
            hideErrorOverlay();
            // Start the fallback chain from the top again: a manual retry after every
            // candidate failed should not be stuck on the last (also failing) guess.
            mimeIndex = 0;
            headerIndex = 0;
            liveRecoveryCount = 0;
            cancelPendingRetry();
            networkRetryCount = 0;
            retryFailedPosition = -1;
            reload();
            showControls();
        });

        buildMimeCandidates();
        buildHeaderProfiles();

        long startPosition = 0;
        boolean playWhenReady = true;
        if (savedInstanceState != null) {
            startPosition = savedInstanceState.getLong(STATE_POSITION, 0);
            playWhenReady = savedInstanceState.getBoolean(STATE_PLAY_WHEN_READY, true);
            mimeIndex = Math.max(0, Math.min(savedInstanceState.getInt(STATE_MIME_INDEX, 0),
                    mimeCandidates.size() - 1));
            headerIndex = Math.max(0, Math.min(savedInstanceState.getInt(STATE_HEADER_INDEX, 0),
                    headerProfiles.size() - 1));
        }

        if (savedInstanceState == null && currentUrl != null) {
            startPosition = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE)
                    .getLong(resumeKey(currentUrl), 0);
        }

        // Background playback: if this media is already playing in PlaybackService
        // (activity was reclaimed, or return via the notification), reuse that exact
        // player/session instead of creating a duplicate. A different media is an
        // explicit replacement, so the old session is stopped first.
        ExoPlayer shared = PlaybackService.getSharedPlayer();
        if (shared != null && currentUrl.equals(PlaybackService.getSharedUrl())) {
            player = shared;
            httpFactory = new OkHttpDataSource.Factory(PLAYER_HTTP_CLIENT);
            applyHeaderProfile(headerProfiles.get(headerIndex));
            bindPlayerView();
            PlaybackService.setActivityListener(player, playerErrorListener);
            PlaybackService.attachAndStart(this, player, currentUrl, getIntent());
            requestNotificationPermissionIfNeeded();
            updateKeepScreenOn();
            syncUserSpeedFromPlayer();
            showControls();
            return;
        }
        if (shared != null) {
            PlaybackService.shutdownPlayback(this, shared);
        }
        initializePlayer(startPosition, playWhenReady);
        requestNotificationPermissionIfNeeded();
    }

    /**
     * Creates the player and hands it to {@link PlaybackService}, which owns it (and
     * the single media session) from here on: backgrounding, screen-off and activity
     * reclaim keep audio playing; only explicit close releases it.
     */
    private void initializePlayer(long startPosition, boolean playWhenReady) {
        httpFactory = new OkHttpDataSource.Factory(PLAYER_HTTP_CLIENT);
        applyHeaderProfile(headerProfiles.get(headerIndex));

        DefaultMediaSourceFactory mediaSourceFactory = new DefaultMediaSourceFactory(httpFactory)
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(6));

        // DRM is supplied through the media source factory.
        final DefaultDrmSessionManager drmManager = buildClearKeyDrm();
        if (drmManager != null) {
            mediaSourceFactory.setDrmSessionManagerProvider(item -> drmManager);
        }

        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true);

        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 60000, 1500, 3000)
                .build();

        player = new ExoPlayer.Builder(this, renderersFactory, mediaSourceFactory)
                .setLoadControl(loadControl)
                .setHandleAudioBecomingNoisy(true)
                .build();
        // handleAudioFocus=true: calls/other apps duck or pause us, and playback
        // resumes after transient focus loss. Headphone unplug pauses via
        // setHandleAudioBecomingNoisy above; media buttons go through the session.
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true);

        bindPlayerView();
        PlaybackService.setActivityListener(player, playerErrorListener);
        player.setPlayWhenReady(playWhenReady);
        loadMedia(startPosition);
        PlaybackService.attachAndStart(this, player, currentUrl, getIntent());
        showControls();
    }

    private void bindPlayerView() {
        playerView.setPlayer(player);
        // Custom overlay replaces the built-in controller; the buffering
        // spinner is PlayerView's own and keeps working without it.
        playerView.setUseController(false);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        playerView.setResizeMode(aspectMode);
    }

    /** Adopts the speed of a reused background player as the user's speed. */
    private void syncUserSpeedFromPlayer() {
        if (player != null) {
            userSpeed = player.getPlaybackParameters().speed;
        }
    }

    /**
     * Notification/lock-screen controls need POST_NOTIFICATIONS on Android 13+.
     * Playback itself works without it; the system may just hide the notification.
     */
    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 4102);
        }
    }

    @Override
    protected void onNewIntent(@NonNull android.content.Intent intent) {
        super.onNewIntent(intent);
        String url = intent.getStringExtra(EXTRA_URL);
        if (url == null || url.equals(currentUrl)) {
            // Return via the media notification: same player, nothing to reload.
            setIntent(intent);
            return;
        }
        // A different media while this player is on top: start fresh; the new
        // activity stops the old session, and this one's destroy is guarded so it
        // cannot release the new player.
        android.content.Intent restart = new android.content.Intent(this, PlayerActivity.class);
        restart.putExtras(intent);
        startActivity(restart);
        finish();
    }

    // ---------------------------------------------------------------------------------
    // Loading / fallback chain
    // ---------------------------------------------------------------------------------

    private void loadMedia(long startPositionMs) {
        if (player == null) {
            return;
        }
        String title = currentTitle != null && !currentTitle.trim().isEmpty()
                ? currentTitle.trim() : redactUrl(currentUrl);
        androidx.media3.common.MediaItem.Builder builder =
                new androidx.media3.common.MediaItem.Builder()
                        .setUri(Uri.parse(currentUrl))
                        .setMediaId(currentUrl)
                        .setMediaMetadata(new androidx.media3.common.MediaMetadata.Builder()
                                .setTitle(title)
                                .setDisplayTitle(title)
                                .setArtist(getString(R.string.app_name))
                                .build());
        String mime = mimeCandidates.get(mimeIndex);
        if (!MIME_AUTO.equals(mime)) {
            builder.setMimeType(mime);
        }
        player.setMediaItem(builder.build(),
                startPositionMs == C.TIME_UNSET ? C.TIME_UNSET
                        : Math.max(0, startPositionMs));
        player.prepare();
    }

    /** Reloads with the current mime/header selection, keeping the playback position. */
    private void reload() {
        if (player == null) {
            return;
        }
        applyHeaderProfile(headerProfiles.get(headerIndex));
        // Live streams rejoin at the live edge instead of a stale saved position.
        loadMedia(player.isCurrentMediaItemLive()
                ? C.TIME_UNSET : player.getCurrentPosition());
    }

    private void buildMimeCandidates() {
        Set<String> set = new LinkedHashSet<>();
        set.add(mimeFromDeclaredType(currentType));
        set.add(mimeFromUrl(currentUrl));
        set.add(MIME_AUTO);
        set.add(MimeTypes.APPLICATION_M3U8);
        set.add(MimeTypes.APPLICATION_MPD);
        mimeCandidates.clear();
        mimeCandidates.addAll(set);
    }

    @NonNull
    private static String mimeFromDeclaredType(@Nullable String type) {
        if (type == null) {
            return MIME_AUTO;
        }
        if (type.equals(MediaItem.TYPE_HLS)) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (type.equals(MediaItem.TYPE_DASH)) {
            return MimeTypes.APPLICATION_MPD;
        }
        // MP4 and anything else: progressive streams are sniffed by the extractors.
        return MIME_AUTO;
    }

    @NonNull
    private static String mimeFromUrl(@NonNull String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        Uri uri = Uri.parse(url);
        String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
        if (path.endsWith(".m3u8") || path.contains(".m3u8")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (path.endsWith(".mpd") || path.contains(".mpd")) {
            return MimeTypes.APPLICATION_MPD;
        }
        // Extension hidden in a query string, e.g. ?file=index.m3u8
        if (lower.contains(".m3u8")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (lower.contains(".mpd")) {
            return MimeTypes.APPLICATION_MPD;
        }
        return MIME_AUTO;
    }

    // ---------------------------------------------------------------------------------
    // Headers
    // ---------------------------------------------------------------------------------

    /**
     * Profile 0: captured headers + defaults (UA, Referer, Cookie).
     * Profile 1: captured headers only (+ UA fallback).
     * Profile 2: browser UA + Origin/Referer derived from the media URL, no cookie.
     */
    private void buildHeaderProfiles() {
        Map<String, String> clean = sanitize(capturedHeaders);
        String origin = originOf(currentUrl);
        String webViewUa = defaultUserAgent();

        // Profile 0
        Map<String, String> p0 = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        p0.putAll(clean);
        if (!p0.containsKey("User-Agent")) {
            p0.put("User-Agent", webViewUa);
        }
        if (!p0.containsKey("Referer") && origin != null) {
            p0.put("Referer", origin + "/");
        }
        if (!p0.containsKey("Cookie") && allowGlobalCookie) {
            String cookie = cookieFor(currentUrl);
            if (cookie != null && !cookie.isEmpty()) {
                p0.put("Cookie", cookie);
            }
        }
        if (!p0.containsKey("Accept")) {
            p0.put("Accept", "*/*");
        }
        headerProfiles.add(p0);

        // Profile 1
        Map<String, String> p1 = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        p1.putAll(clean);
        if (!p1.containsKey("User-Agent")) {
            p1.put("User-Agent", webViewUa);
        }
        headerProfiles.add(p1);

        // Profile 2
        Map<String, String> p2 = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        p2.put("User-Agent", FALLBACK_BROWSER_UA);
        p2.put("Accept", "*/*");
        if (origin != null) {
            p2.put("Referer", origin + "/");
            p2.put("Origin", origin);
        }
        headerProfiles.add(p2);
    }

    @NonNull
    private Map<String, String> sanitize(@NonNull Map<String, String> in) {
        Map<String, String> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> e : in.entrySet()) {
            String key = e.getKey();
            String value = e.getValue();
            if (key == null || value == null || key.isEmpty() || key.startsWith(":")) {
                continue;
            }
            if (BLOCKED_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            out.put(key, value);
        }
        return out;
    }

    /** Applies a header profile. User-Agent is set via setUserAgent() so the
     *  OkHttp data source sends exactly one browser UA on every request. */
    private void applyHeaderProfile(@NonNull Map<String, String> profile) {
        Map<String, String> headers = new HashMap<>();
        String userAgent = null;
        for (Map.Entry<String, String> e : profile.entrySet()) {
            if ("User-Agent".equalsIgnoreCase(e.getKey())) {
                userAgent = e.getValue();
            } else {
                headers.put(e.getKey(), e.getValue());
            }
        }
        httpFactory.setDefaultRequestProperties(headers);
        httpFactory.setUserAgent(userAgent != null ? userAgent : defaultUserAgent());
    }

    @NonNull
    private String defaultUserAgent() {
        try {
            return WebSettings.getDefaultUserAgent(this);
        } catch (Exception e) {
            return FALLBACK_BROWSER_UA;
        }
    }

    @Nullable
    private static String cookieFor(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Exception e) {
            return null;
        }
    }

    @Nullable
    private static String originOf(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            int port = uri.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "");
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    private Map<String, String> readHeaders() {
        Map<String, String> headers = new HashMap<>();
        Bundle bundle = getIntent().getBundleExtra(EXTRA_HEADERS);
        if (bundle != null) {
            for (String key : bundle.keySet()) {
                String value = bundle.getString(key);
                if (key != null && value != null) {
                    headers.put(key, value);
                }
            }
        }
        return headers;
    }

    // ---------------------------------------------------------------------------------
    // ClearKey DRM
    // ---------------------------------------------------------------------------------

    @Nullable
    private DefaultDrmSessionManager buildClearKeyDrm() {
        String keyHex = getIntent().getStringExtra(EXTRA_CLEARKEY);
        String[] kids = getIntent().getStringArrayExtra(EXTRA_KIDS);
        if (keyHex == null || kids == null || kids.length == 0) {
            return null;
        }
        keyHex = keyHex.replace("-", "").trim().toLowerCase(Locale.ROOT);
        if (!isHex32(keyHex)) {
            return null;
        }
        try {
            Map<String, String> kidToKey = new LinkedHashMap<>();
            for (String kid : kids) {
                if (kid == null) {
                    continue;
                }
                String k = kid.replace("-", "").trim().toLowerCase(Locale.ROOT);
                if (isHex32(k)) {
                    kidToKey.put(k, keyHex);
                }
            }
            if (kidToKey.isEmpty()) {
                return null;
            }
            byte[] jwk = buildClearKeyJwk(kidToKey);
            LocalMediaDrmCallback callback = new LocalMediaDrmCallback(jwk);
            return new DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID,
                            FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(false)
                    .build(callback);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isHex32(@Nullable String value) {
        if (value == null || value.length() != 32) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    @NonNull
    private static byte[] buildClearKeyJwk(@NonNull Map<String, String> kidToKeyHex) {
        StringBuilder keys = new StringBuilder();
        for (Map.Entry<String, String> entry : kidToKeyHex.entrySet()) {
            if (keys.length() > 0) {
                keys.append(',');
            }
            keys.append("{\"kty\":\"oct\",\"k\":\"")
                    .append(b64url(hexToBytes(entry.getValue())))
                    .append("\",\"kid\":\"")
                    .append(b64url(hexToBytes(entry.getKey())))
                    .append("\"}");
        }
        String json = "{\"keys\":[" + keys + "]}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @NonNull
    private static byte[] hexToBytes(@NonNull String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    @NonNull
    private static String b64url(@NonNull byte[] data) {
        return android.util.Base64.encodeToString(data,
                android.util.Base64.URL_SAFE
                        | android.util.Base64.NO_PADDING
                        | android.util.Base64.NO_WRAP);
    }

    // ---------------------------------------------------------------------------------
    // Gestures (tap / double-tap seek / long-press 2x / swipe seek / brightness+volume)
    // ---------------------------------------------------------------------------------

    /*
     * One gesture state machine owns every touch sequence on the video area:
     * tap toggles controls, double-tap seeks +/-10s, long-press holds 2x,
     * horizontal swipe previews a seek (committed on release), vertical swipe
     * sets brightness (left half) / volume (right half). Direction locks via
     * PlayerControlsLogic.classifyGesture, so a diagonal swipe commits to
     * neither axis until one dominates. Touches that land on a visible control
     * (button, seek bar, bottom-row scroller) are passed through untouched, so
     * gestures never fight the overlay buttons. While locked, everything but
     * the unlock button is swallowed.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (errorOverlay != null && errorOverlay.getVisibility() == View.VISIBLE) {
            return super.dispatchTouchEvent(ev);
        }
        if (inPip) {
            return super.dispatchTouchEvent(ev);
        }
        if (locked) {
            if (action == MotionEvent.ACTION_DOWN) {
                gestureState = isPointOnView(unlockBtn, ev.getRawX(), ev.getRawY())
                        ? GESTURE_CONTROL : GESTURE_SWALLOWED;
            }
            if (gestureState == GESTURE_SWALLOWED) {
                if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL) {
                    gestureState = GESTURE_NONE;
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                gestureState = GESTURE_NONE;
            }
            return super.dispatchTouchEvent(ev);
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                return handleGestureDown(ev);
            case MotionEvent.ACTION_POINTER_DOWN:
                if (gestureState == GESTURE_CONTROL) {
                    return super.dispatchTouchEvent(ev);
                }
                // Second finger cancels any in-progress gesture without committing.
                cancelActiveGesture();
                gestureState = GESTURE_SWALLOWED;
                return true;
            case MotionEvent.ACTION_MOVE:
                return handleGestureMove(ev);
            case MotionEvent.ACTION_UP:
                return handleGestureUp(ev);
            case MotionEvent.ACTION_CANCEL:
                cancelActiveGesture();
                boolean wasControl = gestureState == GESTURE_CONTROL;
                gestureState = GESTURE_NONE;
                return wasControl ? super.dispatchTouchEvent(ev) : true;
            default:
                return gestureState == GESTURE_CONTROL
                        ? super.dispatchTouchEvent(ev) : true;
        }
    }

    /** Returns true when the DOWN is consumed by the gesture machine. */
    private boolean handleGestureDown(@NonNull MotionEvent ev) {
        long now = SystemClock.uptimeMillis();
        float rawX = ev.getRawX();
        float rawY = ev.getRawY();
        double dx = rawX - previousDownRawX;
        double dy = rawY - previousDownRawY;
        boolean followUpTap = previousDownTime > 0
                && now - previousDownTime <= ViewConfiguration.getDoubleTapTimeout()
                && dx * dx + dy * dy <= (double) doubleTapSlop * doubleTapSlop;

        gestureDownRawX = rawX;
        gestureDownRawY = rawY;
        gestureLastRawY = rawY;
        previousDownTime = now;
        previousDownRawX = rawX;
        previousDownRawY = rawY;

        if (followUpTap && !firstTapHitControl) {
            // Second tap of a double-tap (or third, continuing): seek, and undo
            // the controls toggle the first tap caused. This also applies when
            // the tap lands on controls the first tap just revealed, matching
            // the previous controller behaviour.
            gestureState = GESTURE_SWALLOWED;
            if (controlsVisibleBeforeFirstTap) {
                showControls();
            } else {
                hideControls();
            }
            handleDoubleTapSeek(rawX);
            return true;
        }

        controlsVisibleBeforeFirstTap = controlsVisible;
        firstTapHitControl = controlsVisible && isPointOnControls(rawX, rawY);
        if (firstTapHitControl) {
            gestureState = GESTURE_CONTROL;
            return super.dispatchTouchEvent(ev);
        }
        gestureState = GESTURE_TAP_CANDIDATE;
        mainHandler.removeCallbacks(longPressRunnable);
        mainHandler.postDelayed(longPressRunnable,
                ViewConfiguration.getLongPressTimeout());
        return true;
    }

    private boolean handleGestureMove(@NonNull MotionEvent ev) {
        if (gestureState == GESTURE_CONTROL) {
            return super.dispatchTouchEvent(ev);
        }
        if (gestureState == GESTURE_VERTICAL) {
            applyVerticalSwipe(ev.getRawY());
            return true;
        }
        if (gestureState == GESTURE_HORIZONTAL_SEEK) {
            updateHorizontalSeekPreview(ev.getRawX());
            return true;
        }
        if (gestureState != GESTURE_TAP_CANDIDATE) {
            return true;
        }
        float dx = ev.getRawX() - gestureDownRawX;
        float dy = ev.getRawY() - gestureDownRawY;
        if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
            mainHandler.removeCallbacks(longPressRunnable);
        }
        float threshold = Math.max(touchSlop * 2f, dp(24));
        PlayerControlsLogic.GestureDirection direction =
                PlayerControlsLogic.classifyGesture(dx, dy, threshold);
        if (direction == PlayerControlsLogic.GestureDirection.NONE) {
            return true;
        }
        previousDownTime = 0;
        if (direction == PlayerControlsLogic.GestureDirection.VERTICAL) {
            if (!startVerticalSwipe()) {
                gestureState = GESTURE_SWALLOWED;
                return true;
            }
            gestureState = GESTURE_VERTICAL;
            applyVerticalSwipe(ev.getRawY());
        } else {
            if (!startHorizontalSeek()) {
                gestureState = GESTURE_SWALLOWED;
                return true;
            }
            gestureState = GESTURE_HORIZONTAL_SEEK;
            updateHorizontalSeekPreview(ev.getRawX());
        }
        return true;
    }

    private boolean handleGestureUp(@NonNull MotionEvent ev) {
        mainHandler.removeCallbacks(longPressRunnable);
        int state = gestureState;
        gestureState = GESTURE_NONE;
        switch (state) {
            case GESTURE_CONTROL:
                return super.dispatchTouchEvent(ev);
            case GESTURE_TAP_CANDIDATE: {
                float dx = ev.getRawX() - gestureDownRawX;
                float dy = ev.getRawY() - gestureDownRawY;
                if (dx * dx + dy * dy <= (float) touchSlop * touchSlop * 4f) {
                    if (controlsVisible) {
                        hideControls();
                    } else {
                        showControls();
                    }
                }
                return true;
            }
            case GESTURE_HORIZONTAL_SEEK:
                if (player != null) {
                    player.seekTo(horizontalSeekPreviewTarget);
                    updateProgressViews();
                }
                hideFeedbackPillDelayed(SEEK_FEEDBACK_VISIBLE_MS);
                scheduleHideControls();
                return true;
            case GESTURE_VERTICAL:
                hideFeedbackPillDelayed(800);
                scheduleHideControls();
                return true;
            case GESTURE_LONG_PRESS:
                endLongPressSpeed();
                return true;
            default:
                return true;
        }
    }

    /** Cancels an in-progress gesture without committing (multi-touch / cancel). */
    private void cancelActiveGesture() {
        mainHandler.removeCallbacks(longPressRunnable);
        if (gestureState == GESTURE_LONG_PRESS) {
            endLongPressSpeed();
        } else if (gestureState == GESTURE_HORIZONTAL_SEEK
                || gestureState == GESTURE_VERTICAL) {
            hideFeedbackPillDelayed(0);
            scheduleHideControls();
        }
    }

    private void endLongPressSpeed() {
        if (player != null) {
            player.setPlaybackSpeed(speedBeforeLongPress);
        }
        hideFeedbackPillDelayed(0);
        scheduleHideControls();
    }

    /**
     * Vertical swipe setup: left half brightness, right half volume. The top
     * and bottom edges stay free for system gestures and the control bars.
     */
    private boolean startVerticalSwipe() {
        if (playerView == null || playerView.getHeight() == 0) {
            return false;
        }
        int[] location = new int[2];
        playerView.getLocationOnScreen(location);
        float startY = gestureDownRawY - location[1];
        int height = playerView.getHeight();
        if (startY < height * 0.1f || startY > height * 0.85f) {
            return false;
        }
        swipeBrightness = gestureDownRawX - location[0] < playerView.getWidth() / 2f;
        if (swipeBrightness) {
            float current = getWindow().getAttributes().screenBrightness;
            swipeLevel = current < 0 ? 0.5f : current;
        } else {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            int max = audio == null ? 0
                    : audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            swipeLevel = max <= 0 ? 0f
                    : (float) audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max;
        }
        gestureLastRawY = gestureDownRawY;
        return true;
    }

    private void applyVerticalSwipe(float rawY) {
        if (playerView == null || playerView.getHeight() == 0) {
            return;
        }
        float delta = gestureLastRawY - rawY;
        gestureLastRawY = rawY;
        swipeLevel = Math.max(0f, Math.min(1f,
                swipeLevel + delta / (playerView.getHeight() * 0.7f)));
        if (swipeBrightness) {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.screenBrightness = Math.max(0.01f, swipeLevel);
            getWindow().setAttributes(params);
        } else {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            int max = audio == null ? 0
                    : audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (audio != null && max > 0) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                        Math.round(swipeLevel * max), 0);
            }
        }
        showFeedbackPill(getString(swipeBrightness
                        ? R.string.player_brightness : R.string.player_volume,
                Math.round(swipeLevel * 100)), 0, 0);
    }

    private boolean startHorizontalSeek() {
        if (player == null || !isSeekable()) {
            return false;
        }
        horizontalSeekStartPosition = player.getCurrentPosition();
        horizontalSeekPreviewTarget = horizontalSeekStartPosition;
        cancelHideControlsTimer();
        return true;
    }

    private void updateHorizontalSeekPreview(float rawX) {
        if (player == null || playerView == null) {
            return;
        }
        long duration = player.getDuration();
        horizontalSeekPreviewTarget = PlayerControlsLogic.horizontalSeekTarget(
                horizontalSeekStartPosition, rawX - gestureDownRawX,
                playerView.getWidth(), duration);
        long delta = horizontalSeekPreviewTarget - horizontalSeekStartPosition;
        String text = PlayerControlsLogic.formatTime(horizontalSeekPreviewTarget)
                + " / " + PlayerControlsLogic.formatTime(duration)
                + " (" + PlayerControlsLogic.formatSignedDelta(delta) + ")";
        showFeedbackPill(text, delta < 0
                ? R.drawable.ic_player_fast_rewind
                : R.drawable.ic_player_fast_forward, 0);
    }

    private void handleDoubleTapSeek(float rawX) {
        if (player == null || playerView == null || !isSeekable()) {
            return;
        }
        int state = player.getPlaybackState();
        if (state == Player.STATE_IDLE) {
            return;
        }
        int[] location = new int[2];
        playerView.getLocationOnScreen(location);
        boolean forward = rawX - location[0] >= playerView.getWidth() / 2f;
        long target = PlayerControlsLogic.stepSeekTarget(
                player.getCurrentPosition(),
                forward ? DOUBLE_TAP_SEEK_MS : -DOUBLE_TAP_SEEK_MS,
                player.getDuration());
        player.seekTo(target);
        if (state == Player.STATE_ENDED) {
            player.play();
        }
        showSeekFeedback(forward);
        updateProgressViews();
    }

    /** True when the point lands on an interactive control in the overlay. */
    private boolean isPointOnControls(float rawX, float rawY) {
        return controlsOverlay != null
                && isPointOnControl(controlsOverlay, rawX, rawY);
    }

    private boolean isPointOnControl(@NonNull View view, float rawX, float rawY) {
        if (view.getVisibility() != View.VISIBLE) {
            return false;
        }
        boolean interactive = view.isClickable() || view.isLongClickable()
                || view instanceof SeekBar || view instanceof HorizontalScrollView;
        if (interactive && view != controlsOverlay
                && isPointOnView(view, rawX, rawY)) {
            return true;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                if (isPointOnControl(group.getChildAt(i), rawX, rawY)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isPointOnView(@Nullable View view, float rawX, float rawY) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return rawX >= location[0] && rawX <= location[0] + view.getWidth()
                && rawY >= location[1] && rawY <= location[1] + view.getHeight();
    }

    private void showSeekFeedback(boolean forward) {
        showFeedbackPill((forward ? "+" : "-") + (DOUBLE_TAP_SEEK_MS / 1000L) + "s",
                forward ? R.drawable.ic_player_fast_forward
                        : R.drawable.ic_player_fast_rewind,
                SEEK_FEEDBACK_VISIBLE_MS);
    }

    /**
     * Center feedback pill. {@code iconRes} 0 hides the icon;
     * {@code visibleMs} 0 keeps it up until {@link #hideFeedbackPillDelayed}.
     */
    private void showFeedbackPill(@NonNull String text, int iconRes, long visibleMs) {
        if (seekFeedback == null) {
            return;
        }
        seekFeedback.animate().cancel();
        seekFeedback.removeCallbacks(hideSeekFeedbackRunnable);
        if (seekFeedbackIcon != null) {
            if (iconRes != 0) {
                seekFeedbackIcon.setImageResource(iconRes);
                seekFeedbackIcon.setVisibility(View.VISIBLE);
            } else {
                seekFeedbackIcon.setVisibility(View.GONE);
            }
        }
        if (seekFeedbackText != null) {
            seekFeedbackText.setText(text);
        }
        boolean wasVisible = seekFeedback.getVisibility() == View.VISIBLE;
        seekFeedback.setVisibility(View.VISIBLE);
        seekFeedback.setAlpha(1f);
        if (!wasVisible) {
            seekFeedback.setScaleX(0.92f);
            seekFeedback.setScaleY(0.92f);
            seekFeedback.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
        } else {
            seekFeedback.setScaleX(1f);
            seekFeedback.setScaleY(1f);
        }
        if (visibleMs > 0) {
            seekFeedback.postDelayed(hideSeekFeedbackRunnable, visibleMs);
        }
    }

    private void hideFeedbackPillDelayed(long delayMs) {
        if (seekFeedback == null) {
            return;
        }
        seekFeedback.removeCallbacks(hideSeekFeedbackRunnable);
        if (delayMs <= 0) {
            seekFeedback.animate().cancel();
            seekFeedback.setVisibility(View.GONE);
        } else {
            seekFeedback.postDelayed(hideSeekFeedbackRunnable, delayMs);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Resume positions are keyed by a hash so signed media URLs are never stored. */
    @NonNull
    static String resumeKey(@NonNull String url) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode());
        }
    }

    private void saveResumePosition() {
        if (player == null || currentUrl == null || player.isCurrentMediaItemLive()) {
            return;
        }
        long duration = player.getDuration();
        long position = player.getCurrentPosition();
        if (duration == C.TIME_UNSET || duration <= 0) {
            return;
        }
        android.content.SharedPreferences prefs =
                getSharedPreferences(RESUME_PREFS, MODE_PRIVATE);
        android.content.SharedPreferences.Editor editor = prefs.edit();
        String key = resumeKey(currentUrl);
        if (prefs.getAll().size() > 300 && !prefs.contains(key)) {
            editor.clear();
        }
        if (position > 10_000 && position < duration * 0.95) {
            editor.putLong(key, position);
        } else {
            editor.remove(key);
        }
        editor.apply();
    }

    /** Keeps the video playing in a small window when the user leaves with Home. */
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && player != null
                && player.isPlaying() && getPackageManager()
                .hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            try {
                enterPictureInPictureMode(new android.app.PictureInPictureParams.Builder()
                        .setAspectRatio(pipAspectRatio())
                        .build());
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // Picture-in-picture is turned off for this app.
            }
        }
    }

    /** Actual video aspect ratio, clamped to the range Android PiP accepts. */
    @NonNull
    private android.util.Rational pipAspectRatio() {
        androidx.media3.common.VideoSize size = player == null ? null : player.getVideoSize();
        if (size != null && size.width > 0 && size.height > 0) {
            float ratio = (float) size.width / size.height;
            if (size.pixelWidthHeightRatio > 0) {
                ratio *= size.pixelWidthHeightRatio;
            }
            ratio = Math.max(0.42f, Math.min(2.39f, ratio));
            return new android.util.Rational(Math.round(ratio * 1000), 1000);
        }
        return new android.util.Rational(16, 9);
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip,
                                              @NonNull android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(inPip, config);
        this.inPip = inPip;
        if (inPip) {
            // No custom controls in PiP; the system PiP UI owns playback there.
            hideControls();
            if (unlockBtn != null) {
                unlockBtn.setVisibility(View.GONE);
            }
            if (seekFeedback != null) {
                seekFeedback.setVisibility(View.GONE);
            }
        } else {
            enterImmersive();
            if (locked) {
                if (unlockBtn != null) {
                    unlockBtn.setVisibility(View.VISIBLE);
                }
            } else {
                showControls();
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Custom controls overlay
    // ---------------------------------------------------------------------------------

    private static final long CONTROLS_HIDE_DELAY_MS = 3000L;
    private static final int SEEK_BAR_MAX = 1000;

    private void setupControls() {
        controlsOverlay = findViewById(R.id.controlsOverlay);
        playPauseBtn = findViewById(R.id.playerPlayPauseBtn);
        rewindBtn = findViewById(R.id.playerRewindBtn);
        forwardBtn = findViewById(R.id.playerForwardBtn);
        subtitleBtn = findViewById(R.id.playerSubtitleBtn);
        unlockBtn = findViewById(R.id.playerUnlockBtn);
        seekBar = findViewById(R.id.playerSeekBar);
        currentTimeText = findViewById(R.id.playerCurrentTime);
        durationText = findViewById(R.id.playerDuration);
        liveBadge = findViewById(R.id.playerLiveBadge);
        speedLabel = findViewById(R.id.playerSpeedLabel);
        qualityLabel = findViewById(R.id.playerQualityLabel);
        aspectLabel = findViewById(R.id.playerAspectLabel);

        findViewById(R.id.playerBackBtn).setOnClickListener(v -> finish());
        findViewById(R.id.playerAudioBtn).setOnClickListener(v -> showAudioSheet());
        subtitleBtn.setOnClickListener(v -> showSubtitleSheet());
        findViewById(R.id.playerSettingsBtn).setOnClickListener(v -> showSettingsSheet());
        playPauseBtn.setOnClickListener(v -> togglePlayPause());
        rewindBtn.setOnClickListener(v -> seekBy(-DOUBLE_TAP_SEEK_MS));
        forwardBtn.setOnClickListener(v -> seekBy(DOUBLE_TAP_SEEK_MS));
        findViewById(R.id.playerLockBtn).setOnClickListener(v -> lockControls());
        unlockBtn.setOnClickListener(v -> unlockControls());
        findViewById(R.id.playerSpeedBtn).setOnClickListener(v -> showSpeedSheet());
        findViewById(R.id.playerQualityBtn).setOnClickListener(v -> showQualitySheet());
        findViewById(R.id.playerAspectBtn).setOnClickListener(v -> cycleAspectMode());
        findViewById(R.id.playerRotateBtn).setOnClickListener(v -> toggleOrientation());
        findViewById(R.id.playerPipBtn).setOnClickListener(v -> enterPipManually());

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && player != null) {
                    long target = PlayerControlsLogic.seekBarPosition(
                            progress, SEEK_BAR_MAX, player.getDuration());
                    currentTimeText.setText(PlayerControlsLogic.formatTime(target));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                scrubbing = true;
                cancelHideControlsTimer();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                scrubbing = false;
                if (player != null && isSeekable()) {
                    player.seekTo(PlayerControlsLogic.seekBarPosition(
                            bar.getProgress(), SEEK_BAR_MAX, player.getDuration()));
                    if (player.getPlaybackState() == Player.STATE_ENDED) {
                        player.play();
                    }
                }
                updateProgressViews();
                scheduleHideControls();
            }
        });
        controlsVisible = true;
        updateControls();
    }

    private void showControls() {
        if (locked || inPip || controlsOverlay == null) {
            return;
        }
        controlsVisible = true;
        controlsOverlay.setVisibility(View.VISIBLE);
        updateControls();
        mainHandler.removeCallbacks(progressRunnable);
        if (activityStarted) {
            mainHandler.post(progressRunnable);
        }
        scheduleHideControls();
    }

    private void hideControls() {
        controlsVisible = false;
        cancelHideControlsTimer();
        mainHandler.removeCallbacks(progressRunnable);
        if (controlsOverlay != null) {
            controlsOverlay.setVisibility(View.GONE);
        }
    }

    /** Auto-hide after 3s, but never while paused, scrubbing or a sheet is open. */
    private void scheduleHideControls() {
        cancelHideControlsTimer();
        if (controlsVisible && !locked && !sheetOpen && !scrubbing
                && player != null && player.isPlaying()) {
            mainHandler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_DELAY_MS);
        }
    }

    private void cancelHideControlsTimer() {
        mainHandler.removeCallbacks(hideControlsRunnable);
    }

    private boolean isSeekable() {
        return player != null && player.isCurrentMediaItemSeekable()
                && player.getDuration() != C.TIME_UNSET && player.getDuration() > 0;
    }

    private boolean isLive() {
        return player != null && player.isCurrentMediaItemLive();
    }

    /** Refreshes icons, labels, live/seekable state. Cheap enough per event. */
    private void updateControls() {
        if (controlsOverlay == null) {
            return;
        }
        boolean playing = player != null && player.isPlaying();
        playPauseBtn.setImageResource(playing
                ? androidx.media3.ui.R.drawable.exo_ic_pause_circle_filled
                : androidx.media3.ui.R.drawable.exo_ic_play_circle_filled);
        playPauseBtn.setContentDescription(
                getString(playing ? R.string.player_pause : R.string.player_play));

        boolean seekable = isSeekable();
        rewindBtn.setEnabled(seekable);
        forwardBtn.setEnabled(seekable);
        rewindBtn.setAlpha(seekable ? 1f : 0.35f);
        forwardBtn.setAlpha(seekable ? 1f : 0.35f);
        seekBar.setEnabled(seekable);
        seekBar.setAlpha(seekable ? 1f : 0.35f);

        boolean live = isLive();
        liveBadge.setVisibility(live ? View.VISIBLE : View.GONE);
        durationText.setVisibility(live ? View.GONE : View.VISIBLE);
        if (!live) {
            long duration = player == null ? C.TIME_UNSET : player.getDuration();
            durationText.setText(PlayerControlsLogic.formatTime(
                    duration == C.TIME_UNSET ? -1 : duration));
        }

        speedLabel.setText(PlayerControlsLogic.formatSpeed(userSpeed));
        aspectLabel.setText(aspectModeName(aspectMode));
        qualityLabel.setText(currentQualityLabel());
        subtitleBtn.setImageResource(isSubtitleOff()
                ? androidx.media3.ui.R.drawable.exo_ic_subtitle_off : androidx.media3.ui.R.drawable.exo_ic_subtitle_on);
        updateProgressViews();
    }

    /** Position / buffered / time texts; driven by the visible-only loop. */
    private void updateProgressViews() {
        if (player == null || seekBar == null) {
            return;
        }
        long duration = player.getDuration();
        long position = Math.max(0, player.getCurrentPosition());
        if (!scrubbing) {
            currentTimeText.setText(PlayerControlsLogic.formatTime(position));
            seekBar.setProgress(PlayerControlsLogic.seekBarProgress(
                    position, duration, SEEK_BAR_MAX));
        }
        seekBar.setSecondaryProgress(PlayerControlsLogic.seekBarProgress(
                Math.max(0, player.getBufferedPosition()), duration, SEEK_BAR_MAX));
    }

    private void togglePlayPause() {
        if (player == null) {
            return;
        }
        if (player.isPlaying()) {
            player.pause();
        } else {
            if (player.getPlaybackState() == Player.STATE_ENDED) {
                player.seekTo(0);
            }
            player.play();
        }
        updateControls();
        scheduleHideControls();
    }

    private void seekBy(long deltaMs) {
        if (player == null || !isSeekable()) {
            return;
        }
        player.seekTo(PlayerControlsLogic.stepSeekTarget(
                player.getCurrentPosition(), deltaMs, player.getDuration()));
        if (player.getPlaybackState() == Player.STATE_ENDED && deltaMs < 0) {
            player.play();
        }
        showSeekFeedback(deltaMs > 0);
        updateProgressViews();
        scheduleHideControls();
    }

    private void lockControls() {
        locked = true;
        hideControls();
        unlockBtn.setVisibility(View.VISIBLE);
        Toast.makeText(this, R.string.player_locked, Toast.LENGTH_SHORT).show();
    }

    private void unlockControls() {
        locked = false;
        unlockBtn.setVisibility(View.GONE);
        showControls();
    }

    private void toggleOrientation() {
        int orientation = getResources().getConfiguration().orientation;
        setRequestedOrientation(orientation == Configuration.ORIENTATION_LANDSCAPE
                ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        showControls();
    }

    private void enterPipManually() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || player == null
                || !getPackageManager().hasSystemFeature(
                        android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            return;
        }
        try {
            enterPictureInPictureMode(new android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(pipAspectRatio())
                    .build());
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // Picture-in-picture is turned off for this app.
        }
    }

    // ------------------------------------------------------------------ aspect

    private void cycleAspectMode() {
        applyAspectMode(PlayerControlsLogic.nextAspectMode(aspectMode));
        showFeedbackPill(aspectModeName(aspectMode), 0, SEEK_FEEDBACK_VISIBLE_MS);
        scheduleHideControls();
    }

    private void applyAspectMode(int mode) {
        aspectMode = mode;
        if (playerView != null) {
            playerView.setResizeMode(mode);
        }
        if (aspectLabel != null) {
            aspectLabel.setText(aspectModeName(mode));
        }
    }

    @NonNull
    private String aspectModeName(int mode) {
        if (mode == PlayerControlsLogic.ASPECT_FILL) {
            return getString(R.string.player_aspect_fill);
        }
        if (mode == PlayerControlsLogic.ASPECT_ZOOM) {
            return getString(R.string.player_aspect_zoom);
        }
        return getString(R.string.player_aspect_fit);
    }

    // ------------------------------------------------------------------ sheets

    private static final class SheetOption {
        final String label;
        @Nullable
        final String detail;
        final boolean checked;
        final boolean enabled;
        @Nullable
        final Runnable action;

        SheetOption(String label, @Nullable String detail, boolean checked,
                    boolean enabled, @Nullable Runnable action) {
            this.label = label;
            this.detail = detail;
            this.checked = checked;
            this.enabled = enabled;
            this.action = action;
        }
    }

    /** Bottom sheet (app style) listing options with a tick on the current one. */
    private void showOptionsSheet(@NonNull String title,
                                  @NonNull List<SheetOption> options) {
        if (optionsSheet != null) {
            optionsSheet.dismiss();
        }
        MTBottomSheetDialog dialog = new MTBottomSheetDialog(this);
        View content = getLayoutInflater().inflate(
                R.layout.bottom_sheet_player_options, null);
        TextView titleView = content.findViewById(R.id.playerSheetTitle);
        titleView.setText(title);
        LinearLayout list = content.findViewById(R.id.playerSheetList);
        int accent = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary);
        int onSurface = resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurface);
        int onSurfaceVariant = resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurfaceVariant);

        for (SheetOption option : options) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(52));
            row.setPadding(dp(20), dp(6), dp(16), dp(6));
            row.setAlpha(option.enabled ? 1f : 0.5f);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView label = new TextView(this);
            label.setText(option.label);
            label.setTextSize(16);
            label.setTextColor(onSurface);
            texts.addView(label);
            if (option.detail != null && !option.detail.isEmpty()) {
                TextView detail = new TextView(this);
                detail.setText(option.detail);
                detail.setTextSize(13);
                detail.setTextColor(onSurfaceVariant);
                texts.addView(detail);
            }
            row.addView(texts);

            ImageView check = new ImageView(this);
            check.setImageResource(androidx.media3.ui.R.drawable.exo_ic_check);
            check.setColorFilter(accent);
            check.setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(24)));
            check.setVisibility(option.checked ? View.VISIBLE : View.INVISIBLE);
            row.addView(check);

            if (option.enabled && option.action != null) {
                TypedValue ripple = new TypedValue();
                getTheme().resolveAttribute(
                        android.R.attr.selectableItemBackground, ripple, true);
                row.setBackgroundResource(ripple.resourceId);
                row.setClickable(true);
                row.setFocusable(true);
                row.setOnClickListener(v -> {
                    dialog.dismiss();
                    option.action.run();
                });
            }
            list.addView(row);
        }

        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            if (optionsSheet == dialog) {
                optionsSheet = null;
                sheetOpen = false;
                scheduleHideControls();
            }
        });
        optionsSheet = dialog;
        sheetOpen = true;
        cancelHideControlsTimer();
        dialog.show();
    }

    private int resolveThemeColor(int attr) {
        TypedValue value = new TypedValue();
        getTheme().resolveAttribute(attr, value, true);
        return value.data;
    }

    private void showSettingsSheet() {
        List<SheetOption> options = new ArrayList<>();
        options.add(new SheetOption(getString(R.string.player_quality),
                currentQualityLabel(), false, true, this::showQualitySheet));
        options.add(new SheetOption(getString(R.string.player_speed),
                PlayerControlsLogic.formatSpeed(userSpeed), false, true,
                this::showSpeedSheet));
        options.add(new SheetOption(getString(R.string.player_aspect),
                aspectModeName(aspectMode), false, true, this::showAspectSheet));
        options.add(new SheetOption(getString(R.string.player_audio),
                currentAudioLabel(), false, true, this::showAudioSheet));
        options.add(new SheetOption(getString(R.string.player_subtitles),
                currentSubtitleLabel(), false, true, this::showSubtitleSheet));
        showOptionsSheet(getString(R.string.settings), options);
    }

    private void showAspectSheet() {
        // Values mirror androidx.media3.ui.AspectRatioFrameLayout resize modes
        // (fully qualified there; this package has its own AspectRatioFrameLayout).
        int[] modes = {PlayerControlsLogic.ASPECT_FIT,
                PlayerControlsLogic.ASPECT_FILL,
                PlayerControlsLogic.ASPECT_ZOOM};
        List<SheetOption> options = new ArrayList<>();
        for (int mode : modes) {
            options.add(new SheetOption(aspectModeName(mode), null,
                    mode == aspectMode, true, () -> {
                applyAspectMode(mode);
                scheduleHideControls();
            }));
        }
        showOptionsSheet(getString(R.string.player_aspect), options);
    }

    private void showSpeedSheet() {
        int current = PlayerControlsLogic.nearestSpeedIndex(userSpeed);
        List<SheetOption> options = new ArrayList<>();
        for (int i = 0; i < PlayerControlsLogic.SPEED_OPTIONS.length; i++) {
            float speed = PlayerControlsLogic.SPEED_OPTIONS[i];
            options.add(new SheetOption(
                    PlayerControlsLogic.formatSpeed(speed), null, i == current, true,
                    () -> {
                        userSpeed = speed;
                        if (player != null) {
                            player.setPlaybackSpeed(speed);
                        }
                        updateControls();
                        scheduleHideControls();
                    }));
        }
        showOptionsSheet(getString(R.string.player_speed), options);
    }

    // ------------------------------------------------------------- track lists

    @NonNull
    private List<PlayerControlsLogic.VideoTrackInfo> collectVideoTracks() {
        List<PlayerControlsLogic.VideoTrackInfo> result = new ArrayList<>();
        if (player == null) {
            return result;
        }
        List<Tracks.Group> groups = player.getCurrentTracks().getGroups();
        for (int g = 0; g < groups.size(); g++) {
            Tracks.Group group = groups.get(g);
            if (group.getType() != C.TRACK_TYPE_VIDEO) {
                continue;
            }
            for (int t = 0; t < group.length; t++) {
                Format format = group.getTrackFormat(t);
                result.add(new PlayerControlsLogic.VideoTrackInfo(g, t,
                        format.width, format.height, format.bitrate,
                        group.isTrackSupported(t), group.isTrackSelected(t)));
            }
        }
        return result;
    }

    @NonNull
    private List<PlayerControlsLogic.TrackInfo> collectTracks(int trackType) {
        List<PlayerControlsLogic.TrackInfo> result = new ArrayList<>();
        if (player == null) {
            return result;
        }
        List<Tracks.Group> groups = player.getCurrentTracks().getGroups();
        for (int g = 0; g < groups.size(); g++) {
            Tracks.Group group = groups.get(g);
            if (group.getType() != trackType) {
                continue;
            }
            for (int t = 0; t < group.length; t++) {
                Format format = group.getTrackFormat(t);
                result.add(new PlayerControlsLogic.TrackInfo(g, t,
                        format.language, format.label, format.channelCount,
                        format.bitrate, group.isTrackSupported(t),
                        group.isTrackSelected(t)));
            }
        }
        return result;
    }

    @Nullable
    private Tracks.Group groupAt(int groupIndex) {
        if (player == null) {
            return null;
        }
        List<Tracks.Group> groups = player.getCurrentTracks().getGroups();
        return groupIndex >= 0 && groupIndex < groups.size()
                ? groups.get(groupIndex) : null;
    }

    @Nullable
    private TrackSelectionOverride overrideForType(int trackType) {
        if (player == null) {
            return null;
        }
        for (TrackSelectionOverride override
                : player.getTrackSelectionParameters().overrides.values()) {
            if (override.getType() == trackType) {
                return override;
            }
        }
        return null;
    }

    /** Dimension cap currently forcing quality, or 0 when on Auto. */
    private int forcedQualityDimension() {
        TrackSelectionOverride override = overrideForType(C.TRACK_TYPE_VIDEO);
        if (override != null && !override.trackIndices.isEmpty()) {
            Format format = override.mediaTrackGroup.getFormat(override.trackIndices.get(0));
            int dimension = Math.min(
                    format.width > 0 ? format.width : format.height,
                    format.height > 0 ? format.height : format.width);
            if (dimension > 0) {
                return dimension;
            }
        }
        if (player != null) {
            TrackSelectionParameters params = player.getTrackSelectionParameters();
            if (params.maxVideoWidth != Integer.MAX_VALUE
                    && params.maxVideoHeight != Integer.MAX_VALUE) {
                return Math.min(params.maxVideoWidth, params.maxVideoHeight);
            }
        }
        return 0;
    }

    @NonNull
    private String currentQualityLabel() {
        int forced = forcedQualityDimension();
        return forced > 0 ? forced + "p" : getString(R.string.player_auto);
    }

    private void showQualitySheet() {
        List<PlayerControlsLogic.QualityOption> qualities =
                PlayerControlsLogic.buildQualityOptions(collectVideoTracks());
        int forced = forcedQualityDimension();
        List<SheetOption> options = new ArrayList<>();
        options.add(new SheetOption(getString(R.string.player_auto), null,
                forced == 0, true, () -> applyQuality(null)));
        if (qualities.isEmpty()) {
            options.add(new SheetOption(
                    getString(R.string.player_no_quality_options), null,
                    false, false, null));
        }
        for (PlayerControlsLogic.QualityOption quality : qualities) {
            options.add(new SheetOption(quality.label,
                    PlayerControlsLogic.qualityDetail(quality.representative),
                    quality.dimension == forced, true,
                    () -> applyQuality(quality)));
        }
        showOptionsSheet(getString(R.string.player_quality), options);
    }

    /**
     * Applies a quality choice: Auto clears the override and size constraint;
     * a resolution pins that exact track and also caps maxVideoSize, so the
     * cap survives a reload where the old track group no longer matches.
     */
    private void applyQuality(@Nullable PlayerControlsLogic.QualityOption quality) {
        if (player == null) {
            return;
        }
        TrackSelectionParameters.Builder builder =
                player.getTrackSelectionParameters().buildUpon();
        if (quality == null) {
            builder.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .clearVideoSizeConstraints();
        } else {
            PlayerControlsLogic.VideoTrackInfo track = quality.representative;
            Tracks.Group group = groupAt(track.groupIndex);
            if (group != null) {
                builder.setOverrideForType(new TrackSelectionOverride(
                        group.getMediaTrackGroup(), track.trackIndex));
            }
            if (track.width > 0 && track.height > 0) {
                builder.setMaxVideoSize(track.width, track.height);
            }
        }
        player.setTrackSelectionParameters(builder.build());
        updateControls();
        scheduleHideControls();
    }

    private void showAudioSheet() {
        List<PlayerControlsLogic.TrackInfo> tracks =
                collectTracks(C.TRACK_TYPE_AUDIO);
        List<SheetOption> options = new ArrayList<>();
        if (tracks.isEmpty()) {
            options.add(new SheetOption(getString(R.string.player_no_audio_tracks),
                    null, false, false, null));
        }
        for (int i = 0; i < tracks.size(); i++) {
            PlayerControlsLogic.TrackInfo track = tracks.get(i);
            options.add(new SheetOption(
                    PlayerControlsLogic.trackLabel(track, "Audio", i), null,
                    track.selected, track.supported,
                    () -> applyTrackSelection(C.TRACK_TYPE_AUDIO, track)));
        }
        showOptionsSheet(getString(R.string.player_audio), options);
    }

    private boolean isSubtitleOff() {
        if (player == null) {
            return true;
        }
        if (player.getTrackSelectionParameters().disabledTrackTypes
                .contains(C.TRACK_TYPE_TEXT)) {
            return true;
        }
        for (PlayerControlsLogic.TrackInfo track : collectTracks(C.TRACK_TYPE_TEXT)) {
            if (track.selected) {
                return false;
            }
        }
        return true;
    }

    private void showSubtitleSheet() {
        List<PlayerControlsLogic.TrackInfo> tracks =
                collectTracks(C.TRACK_TYPE_TEXT);
        boolean off = isSubtitleOff();
        List<SheetOption> options = new ArrayList<>();
        options.add(new SheetOption(getString(R.string.player_off), null, off, true,
                () -> {
                    if (player != null) {
                        player.setTrackSelectionParameters(
                                player.getTrackSelectionParameters().buildUpon()
                                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                        .build());
                    }
                    updateControls();
                    scheduleHideControls();
                }));
        if (tracks.isEmpty()) {
            options.add(new SheetOption(
                    getString(R.string.player_no_subtitle_tracks), null,
                    false, false, null));
        }
        for (int i = 0; i < tracks.size(); i++) {
            PlayerControlsLogic.TrackInfo track = tracks.get(i);
            options.add(new SheetOption(
                    PlayerControlsLogic.trackLabel(track, "Subtitle", i), null,
                    !off && track.selected, track.supported,
                    () -> applyTrackSelection(C.TRACK_TYPE_TEXT, track)));
        }
        showOptionsSheet(getString(R.string.player_subtitles), options);
    }

    private void applyTrackSelection(int trackType,
                                     @NonNull PlayerControlsLogic.TrackInfo track) {
        if (player == null) {
            return;
        }
        Tracks.Group group = groupAt(track.groupIndex);
        if (group == null) {
            return;
        }
        TrackSelectionParameters.Builder builder =
                player.getTrackSelectionParameters().buildUpon()
                        .setTrackTypeDisabled(trackType, false)
                        .setOverrideForType(new TrackSelectionOverride(
                                group.getMediaTrackGroup(), track.trackIndex));
        // Preferred language keeps the choice across reloads where the exact
        // track group is rebuilt (retry / header or MIME fallback).
        if (track.language != null && !track.language.isEmpty()
                && !"und".equalsIgnoreCase(track.language)) {
            if (trackType == C.TRACK_TYPE_AUDIO) {
                builder.setPreferredAudioLanguage(track.language);
            } else if (trackType == C.TRACK_TYPE_TEXT) {
                builder.setPreferredTextLanguage(track.language);
            }
        }
        player.setTrackSelectionParameters(builder.build());
        updateControls();
        scheduleHideControls();
    }

    @NonNull
    private String currentAudioLabel() {
        List<PlayerControlsLogic.TrackInfo> tracks =
                collectTracks(C.TRACK_TYPE_AUDIO);
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).selected) {
                return PlayerControlsLogic.trackLabel(tracks.get(i), "Audio", i);
            }
        }
        return tracks.isEmpty() ? getString(R.string.player_no_audio_tracks) : "-";
    }

    @NonNull
    private String currentSubtitleLabel() {
        if (isSubtitleOff()) {
            return getString(R.string.player_off);
        }
        List<PlayerControlsLogic.TrackInfo> tracks =
                collectTracks(C.TRACK_TYPE_TEXT);
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).selected) {
                return PlayerControlsLogic.trackLabel(tracks.get(i), "Subtitle", i);
            }
        }
        return getString(R.string.player_off);
    }

    // ---------------------------------------------------------- network retry

    private void cancelPendingRetry() {
        if (pendingRetryRunnable != null) {
            mainHandler.removeCallbacks(pendingRetryRunnable);
            pendingRetryRunnable = null;
        }
    }

    /**
     * Resets the auto-retry counter once playback is actually progressing past
     * the point where it failed, so a stream that dies again later gets a
     * fresh set of retries but a reload that instantly re-fails does not loop.
     */
    private void maybeResetRetryCounter() {
        if (networkRetryCount > 0 && player != null && player.isPlaying()
                && retryFailedPosition >= 0
                && player.getCurrentPosition() > retryFailedPosition + 5000) {
            networkRetryCount = 0;
            retryFailedPosition = -1;
        }
    }

    // ---------------------------------------------------------------------------------
    // Lifecycle / window
    // ---------------------------------------------------------------------------------

    private void enterImmersive() {
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsetsCompat.Type.systemBars());
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!locked && !inPip) {
            showControls();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterImmersive();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        if (player == null) {
            return;
        }
        ExoPlayer shared = PlaybackService.getSharedPlayer();
        if (shared == player) {
            // Normal return from background/PiP: same player, reattach the video
            // surface and make sure the service/session are running. Playback state
            // is whatever the user left it as (playing, or paused via notification).
            bindPlayerView();
            PlaybackService.setActivityListener(player, playerErrorListener);
            PlaybackService.attachAndStart(this, player, currentUrl, getIntent());
        } else if (shared == null) {
            // Playback was explicitly stopped from the notification while we were
            // away. Recreate paused at the saved resume position; do not auto-play.
            long resume = currentUrl == null ? 0
                    : getSharedPreferences(RESUME_PREFS, MODE_PRIVATE)
                            .getLong(resumeKey(currentUrl), 0);
            initializePlayer(resume, false);
        } else {
            // A newer media replaced ours; this instance is stale.
            finish();
            return;
        }
        updateKeepScreenOn();
        if (!inPip) {
            if (locked) {
                unlockBtn.setVisibility(View.VISIBLE);
            } else {
                showControls();
            }
        }
    }

    /** Keeps the display awake while playing or buffering, not while paused/ended. */
    private void updateKeepScreenOn() {
        boolean keepOn = false;
        if (activityStarted && player != null) {
            int state = player.getPlaybackState();
            keepOn = player.getPlayWhenReady()
                    && (state == Player.STATE_BUFFERING || state == Player.STATE_READY);
        }
        if (keepOn) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (player != null) {
            outState.putLong(STATE_POSITION, player.isCurrentMediaItemLive()
                    ? 0 : Math.max(0, player.getCurrentPosition()));
            outState.putBoolean(STATE_PLAY_WHEN_READY, player.getPlayWhenReady());
        }
        outState.putInt(STATE_MIME_INDEX, mimeIndex);
        outState.putInt(STATE_HEADER_INDEX, headerIndex);
    }

    @Override
    protected void onStop() {
        super.onStop();
        activityStarted = false;
        saveResumePosition();
        // Background/screen-off: do NOT pause. PlaybackService keeps audio playing
        // with notification and lock-screen controls. Detaching the PlayerView
        // releases the video surface so only audio is decoded while away; onStart
        // reattaches it. (PiP does not reach onStop, so PiP video is unaffected.)
        if (playerView != null) {
            playerView.setPlayer(null);
        }
        if (seekFeedback != null) {
            seekFeedback.removeCallbacks(hideSeekFeedbackRunnable);
            seekFeedback.animate().cancel();
            seekFeedback.setVisibility(View.GONE);
        }
        cancelHideControlsTimer();
        mainHandler.removeCallbacks(progressRunnable);
        mainHandler.removeCallbacks(longPressRunnable);
        if (gestureState == GESTURE_LONG_PRESS) {
            endLongPressSpeed();
        }
        gestureState = GESTURE_NONE;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    protected void onDestroy() {
        if (optionsSheet != null) {
            optionsSheet.dismiss();
            optionsSheet = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (seekFeedback != null) {
            seekFeedback.removeCallbacks(hideSeekFeedbackRunnable);
            seekFeedback.animate().cancel();
        }
        if (player != null) {
            PlaybackService.clearActivityListener(player, playerErrorListener);
            if (isFinishing()) {
                // Explicit close (Back/finish): stop playback and the service.
                // Guarded inside, so a stale instance cannot kill a newer player.
                PlaybackService.shutdownPlayback(this, player);
            }
            // Not finishing (system reclaim): PlaybackService keeps playing.
            player = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------------------
    // Errors
    // ---------------------------------------------------------------------------------

    private void showErrorOverlay(@NonNull String message, @Nullable String detail) {
        cancelHideControlsTimer();
        if (errorOverlay != null && errorMessage != null) {
            errorMessage.setText(message);
            if (errorDetail != null) {
                errorDetail.setText(detail != null ? detail : "");
                errorDetail.setVisibility(detail != null ? View.VISIBLE : View.GONE);
            }
            errorOverlay.setVisibility(View.VISIBLE);
        }
    }

    private void hideErrorOverlay() {
        if (errorOverlay != null) {
            errorOverlay.setVisibility(View.GONE);
        }
    }

    @Nullable
    private static <T extends Throwable> T findCause(@Nullable Throwable t, @NonNull Class<T> type) {
        int depth = 0;
        while (t != null && depth++ < 10) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
            t = t.getCause();
        }
        return null;
    }

    private static boolean isFormatError(@NonNull PlaybackException error) {
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED:
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED:
                return true;
            default:
                return findCause(error, UnrecognizedInputFormatException.class) != null;
        }
    }

    private static boolean isAuthError(@NonNull PlaybackException error) {
        HttpDataSource.InvalidResponseCodeException http =
                findCause(error, HttpDataSource.InvalidResponseCodeException.class);
        if (http == null) {
            return false;
        }
        int code = http.responseCode;
        return code == 401 || code == 403 || code == 406;
    }

    /** Maps a Media3 error to a user-facing message using the existing string resources. */
    private void showMappedError(@NonNull PlaybackException error) {
        String message = getString(R.string.player_error_unknown);
        HttpDataSource.InvalidResponseCodeException http =
                findCause(error, HttpDataSource.InvalidResponseCodeException.class);
        int code = error.errorCode;

        if (http != null) {
            int status = http.responseCode;
            if (status == 404) {
                message = getString(R.string.player_error_404);
            } else if (status == 403) {
                message = getString(R.string.player_error_403);
            } else if (status == 410) {
                message = getString(R.string.player_error_410);
            } else if (status >= 500) {
                message = getString(R.string.player_error_server);
            } else {
                message = getString(R.string.player_error_http, status);
            }
        } else if (code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) {
            message = getString(R.string.player_error_404);
        } else if (code >= 2000 && code < 3000) {
            message = getString(R.string.player_error_network);
        } else if (code >= 3000 && code < 4000) {
            message = getString(R.string.player_error_format);
        } else if (code >= 6000 && code < 7000) {
            message = getString(R.string.player_error_drm);
        } else if (code >= 4000 && code < 6000) {
            message = getString(R.string.player_error_renderer);
        } else if (code == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) {
            message = getString(R.string.player_error_unexpected);
        }

        String detail = error.getErrorCodeName() + " (" + code + ")\n"
                + getString(R.string.player_error_detail_url, redactUrl(currentUrl));
        showErrorOverlay(message, detail);
    }

    /** Scheme + host + path only: query strings often carry signed tokens. */
    @NonNull
    private static String redactUrl(@Nullable String url) {
        if (url == null) {
            return "";
        }
        try {
            Uri uri = Uri.parse(url);
            StringBuilder sb = new StringBuilder();
            if (uri.getScheme() != null) {
                sb.append(uri.getScheme()).append("://");
            }
            if (uri.getHost() != null) {
                sb.append(uri.getHost());
            }
            if (uri.getPath() != null) {
                sb.append(uri.getPath());
            }
            return sb.length() > 0 ? sb.toString() : "(unknown)";
        } catch (Exception e) {
            return "(unknown)";
        }
    }

    /** Player listener: auto-recovery first, error overlay only when nothing is left to try. */
    private final class PlayerErrorListener implements Player.Listener {
        @Override
        public void onPlayerError(@NonNull PlaybackException error) {
            if (player == null) {
                return;
            }

            // Live stream fell behind the window: jump back to the live edge (bounded).
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                    && liveRecoveryCount < 2) {
                liveRecoveryCount++;
                player.seekToDefaultPosition();
                player.prepare();
                return;
            }

            // Wrong format guess: try the next MIME candidate.
            if (isFormatError(error) && mimeIndex + 1 < mimeCandidates.size()) {
                mimeIndex++;
                reload();
                return;
            }

            // Blocked by the server: try the next header profile.
            if (isAuthError(error) && headerIndex + 1 < headerProfiles.size()) {
                headerIndex++;
                mimeIndex = 0; // retry the full MIME chain under the new headers
                reload();
                return;
            }

            // Transient network failure: auto-retry from the same position
            // (live streams rejoin at the live edge via reload()), bounded by
            // the policy in PlayerControlsLogic. DRM/format/decoder and
            // permanent HTTP errors fall through to the error overlay.
            HttpDataSource.InvalidResponseCodeException http =
                    findCause(error, HttpDataSource.InvalidResponseCodeException.class);
            int httpStatus = http == null ? -1 : http.responseCode;
            if (PlayerControlsLogic.shouldAutoRetry(
                    error.errorCode, httpStatus, networkRetryCount)) {
                networkRetryCount++;
                retryFailedPosition = player.getCurrentPosition();
                if (activityStarted) {
                    Toast.makeText(PlayerActivity.this,
                            getString(R.string.player_retrying, networkRetryCount,
                                    PlayerControlsLogic.MAX_AUTO_RETRIES),
                            Toast.LENGTH_SHORT).show();
                }
                cancelPendingRetry();
                final int retryAttempt = networkRetryCount;
                pendingRetryRunnable = () -> {
                    pendingRetryRunnable = null;
                    if (player != null && !isFinishing()) {
                        reload();
                        // Reset the counter once playback has clearly moved past
                        // the failure point, even with controls hidden/background.
                        mainHandler.postDelayed(() -> {
                            if (networkRetryCount == retryAttempt) {
                                maybeResetRetryCounter();
                            }
                        }, 7000);
                    }
                };
                mainHandler.postDelayed(pendingRetryRunnable,
                        PlayerControlsLogic.retryBackoffMs(networkRetryCount - 1));
                return;
            }

            showMappedError(error);
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) {
                liveRecoveryCount = 0;
                maybeResetRetryCounter();
            }
            if (state == Player.STATE_ENDED && activityStarted
                    && !locked && !inPip) {
                showControls();
            }
            updateKeepScreenOn();
            updateControls();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            updateKeepScreenOn();
            updateControls();
            if (isPlaying) {
                scheduleHideControls();
            } else {
                cancelHideControlsTimer();
                if (activityStarted && !locked && !inPip
                        && player != null
                        && player.getPlaybackState() == Player.STATE_READY) {
                    // Paused: controls stay up until the user hides them.
                    showControls();
                }
            }
        }

        @Override
        public void onTracksChanged(@NonNull Tracks tracks) {
            updateControls();
        }

        @Override
        public void onPlaybackParametersChanged(
                @NonNull PlaybackParameters playbackParameters) {
            if (gestureState != GESTURE_LONG_PRESS) {
                userSpeed = playbackParameters.speed;
            }
            updateControls();
        }

        @Override
        public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition,
                                            @NonNull Player.PositionInfo newPosition,
                                            int reason) {
            updateProgressViews();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            if (playWhenReady && player != null
                    && PlaybackService.getSharedPlayer() == player) {
                PlaybackService.attachAndStart(
                        PlayerActivity.this, player, currentUrl, getIntent());
            }
            updateKeepScreenOn();
        }
    }
}