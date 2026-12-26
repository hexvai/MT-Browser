package com.mt.browser;

import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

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
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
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
    private boolean swiping;
    private boolean swipeBrightness;
    private float swipeLevel;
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
    private GestureDetector doubleTapDetector;

    private long previousDownTime;
    private float previousDownRawX;
    private float previousDownRawY;
    private int doubleTapSlop;
    private boolean controlsVisibleOnFirstTap;
    private boolean doubleTapHandled;
    private boolean swallowTouchUntilUp;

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
        doubleTapSlop = ViewConfiguration.get(this).getScaledDoubleTapSlop();
        doubleTapDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(@NonNull MotionEvent e) {
                return true;
            }

            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                return handleDoubleTapSeek(e);
            }

            @Override
            public boolean onScroll(@Nullable MotionEvent start, @NonNull MotionEvent move,
                                    float dx, float dy) {
                return start != null && handleSwipe(start, move, dx, dy);
            }
        });

        if (currentTitle != null && !currentTitle.isEmpty()) {
            playerTitle.setText(currentTitle);
            playerTitle.setVisibility(View.VISIBLE);
        }

        errorRetryBtn.setOnClickListener(v -> {
            hideErrorOverlay();
            // Start the fallback chain from the top again: a manual retry after every
            // candidate failed should not be stuck on the last (also failing) guess.
            mimeIndex = 0;
            headerIndex = 0;
            liveRecoveryCount = 0;
            reload();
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
    }

    private void bindPlayerView() {
        playerView.setPlayer(player);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        playerView.setControllerShowTimeoutMs(3000);
        playerView.setControllerHideOnTouch(true);

        // Title follows the controller visibility.
        playerView.setControllerVisibilityListener(
                (PlayerView.ControllerVisibilityListener) visibility -> {
                    boolean hasTitle = currentTitle != null && !currentTitle.isEmpty();
                    playerTitle.setVisibility(
                            hasTitle && visibility == View.VISIBLE ? View.VISIBLE : View.GONE);
                });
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
    // Double-tap seek (left half rewinds, right half forwards)
    // ---------------------------------------------------------------------------------

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && playerView != null) {
            long now = SystemClock.uptimeMillis();
            double dx = ev.getRawX() - previousDownRawX;
            double dy = ev.getRawY() - previousDownRawY;
            boolean followUpTap = previousDownTime > 0
                    && now - previousDownTime <= ViewConfiguration.getDoubleTapTimeout()
                    && dx * dx + dy * dy <= (double) doubleTapSlop * doubleTapSlop;
            if (!followUpTap) {
                // Only honour controller hit areas when controls were already open before
                // the gesture; a quick second tap after revealing controls must still seek.
                controlsVisibleOnFirstTap =
                        playerView.isControllerFullyVisible();
            }
            previousDownTime = now;
            previousDownRawX = ev.getRawX();
            previousDownRawY = ev.getRawY();
        }
        if (doubleTapDetector != null) {
            doubleTapDetector.onTouchEvent(ev);
        }
        if (action == MotionEvent.ACTION_DOWN) {
            swiping = false;
        }
        if (swiping && !swallowTouchUntilUp) {
            MotionEvent cancel = MotionEvent.obtain(ev);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancel);
            cancel.recycle();
            swallowTouchUntilUp = true;
        }
        if (doubleTapHandled) {
            doubleTapHandled = false;
            swallowTouchUntilUp = true;
        }
        if (swallowTouchUntilUp) {
            // Consume the rest of the second tap so it cannot also click a control.
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swallowTouchUntilUp = false;
            }
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    /** Vertical swipes: left half sets brightness, right half sets volume. */
    private boolean handleSwipe(@NonNull MotionEvent start, @NonNull MotionEvent move,
                                float dx, float dy) {
        if (playerView == null) {
            return false;
        }
        int height = playerView.getHeight();
        int width = playerView.getWidth();
        if (height == 0 || move.getPointerCount() > 1
                || (errorOverlay != null && errorOverlay.getVisibility() == View.VISIBLE)) {
            return false;
        }
        if (!swiping) {
            // Leave the top and bottom edges to system gestures and playback controls.
            boolean atEdge = start.getY() < height * 0.1f || start.getY() > height * 0.85f;
            float totalY = Math.abs(move.getY() - start.getY());
            float totalX = Math.abs(move.getX() - start.getX());
            if (atEdge || totalY < totalX * 1.5f || Math.abs(dy) < Math.abs(dx)) {
                return false;
            }
            swiping = true;
            swipeBrightness = start.getX() < width / 2f;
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
        }
        swipeLevel = Math.max(0f, Math.min(1f, swipeLevel + dy / (height * 0.7f)));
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
        if (seekFeedback != null) {
            seekFeedback.removeCallbacks(hideSeekFeedbackRunnable);
            seekFeedback.animate().cancel();
            seekFeedback.setAlpha(1f);
            seekFeedback.setScaleX(1f);
            seekFeedback.setScaleY(1f);
            seekFeedback.setVisibility(View.VISIBLE);
            if (seekFeedbackIcon != null) {
                seekFeedbackIcon.setVisibility(View.GONE);
            }
            if (seekFeedbackText != null) {
                seekFeedbackText.setText(getString(swipeBrightness
                        ? R.string.player_brightness : R.string.player_volume,
                        Math.round(swipeLevel * 100)));
            }
            seekFeedback.postDelayed(hideSeekFeedbackRunnable, 800);
        }
        return true;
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
        if (playerView != null) {
            playerView.setUseController(!inPip);
        }
        if (inPip) {
            if (playerTitle != null) {
                playerTitle.setVisibility(View.GONE);
            }
            if (seekFeedback != null) {
                seekFeedback.setVisibility(View.GONE);
            }
        } else {
            enterImmersive();
        }
    }

    private boolean handleDoubleTapSeek(@NonNull MotionEvent e) {
        if (player == null || playerView == null) {
            return false;
        }
        if (errorOverlay != null && errorOverlay.getVisibility() == View.VISIBLE) {
            return false;
        }
        if (controlsVisibleOnFirstTap && isTapOnPlayerControls(e)) {
            return false;
        }
        int state = player.getPlaybackState();
        if (state == Player.STATE_IDLE) {
            return false;
        }

        int[] location = new int[2];
        playerView.getLocationOnScreen(location);
        float tapX = e.getRawX() - location[0];
        boolean forward = tapX >= playerView.getWidth() / 2f;

        long position = player.getCurrentPosition();
        long duration = player.getDuration();
        long target = forward ? position + DOUBLE_TAP_SEEK_MS : position - DOUBLE_TAP_SEEK_MS;
        if (target < 0) {
            target = 0;
        }
        if (duration != C.TIME_UNSET && duration > 0 && target > duration) {
            target = duration;
        }
        player.seekTo(target);
        if (state == Player.STATE_ENDED) {
            player.play();
        }
        showSeekFeedback(forward);
        doubleTapHandled = true;
        return true;
    }

    /** True when the touch lands on an interactive playback control. */
    private boolean isTapOnPlayerControls(@NonNull MotionEvent e) {
        if (playerView == null || !playerView.isControllerFullyVisible()) {
            return false;
        }
        View controller = playerView.findViewById(
                androidx.media3.ui.R.id.exo_controller);
        if (controller == null || controller.getVisibility() != View.VISIBLE) {
            return false;
        }
        int[] rootLoc = new int[2];
        playerView.getLocationOnScreen(rootLoc);
        float x = e.getRawX() - rootLoc[0];
        float y = e.getRawY() - rootLoc[1];
        return isPointOnControl(controller, playerView, rootLoc, x, y);
    }

    private boolean isPointOnControl(@NonNull View view, @NonNull View root,
                                     @NonNull int[] rootLoc, float x, float y) {
        if (view.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (view != root) {
            int[] loc = new int[2];
            view.getLocationOnScreen(loc);
            float left = loc[0] - rootLoc[0];
            float top = loc[1] - rootLoc[1];
            if (x < left || x > left + view.getWidth()
                    || y < top || y > top + view.getHeight()) {
                return false;
            }
            int id = view.getId();
            if (view.isClickable() || view.isLongClickable()
                    || id == androidx.media3.ui.R.id.exo_bottom_bar
                    || id == androidx.media3.ui.R.id.exo_progress
                    || id == androidx.media3.ui.R.id.exo_progress_placeholder) {
                return true;
            }
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                if (isPointOnControl(group.getChildAt(i), root, rootLoc, x, y)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void showSeekFeedback(boolean forward) {
        if (seekFeedbackIcon != null) {
            seekFeedbackIcon.setVisibility(View.VISIBLE);
        }
        if (seekFeedback == null) {
            return;
        }
        if (seekFeedbackIcon != null) {
            seekFeedbackIcon.setImageResource(forward
                    ? R.drawable.ic_player_fast_forward
                    : R.drawable.ic_player_fast_rewind);
        }
        if (seekFeedbackText != null) {
            seekFeedbackText.setText((forward ? "+" : "-")
                    + (DOUBLE_TAP_SEEK_MS / 1000L) + "s");
        }
        seekFeedback.animate().cancel();
        seekFeedback.removeCallbacks(hideSeekFeedbackRunnable);
        seekFeedback.setVisibility(View.VISIBLE);
        seekFeedback.setAlpha(0f);
        seekFeedback.setScaleX(0.92f);
        seekFeedback.setScaleY(0.92f);
        seekFeedback.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(120)
                .start();
        seekFeedback.postDelayed(hideSeekFeedbackRunnable, SEEK_FEEDBACK_VISIBLE_MS);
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
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    protected void onDestroy() {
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

            showMappedError(error);
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) {
                liveRecoveryCount = 0;
            }
            updateKeepScreenOn();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            updateKeepScreenOn();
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