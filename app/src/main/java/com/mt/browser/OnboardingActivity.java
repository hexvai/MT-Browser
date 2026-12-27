package com.mt.browser;

import android.app.role.RoleManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

/**
 * Fullscreen first-run introduction: welcome, default browser, video capture
 * and block element. One rich dark art direction in both app themes (deep
 * indigo into a warm fox-orange glow, white text) so it always looks like
 * the same premium welcome. Next sits in the bottom-end corner; Skip is
 * top-end; dots are bottom-start.
 *
 * <p>Startup safety: nothing touches Context before {@code onCreate} — all
 * views and preferences are created there (the v1.13 launch-crash lesson).
 * Back goes to the previous page; on the first page it does nothing during
 * first run (Skip is the way out) and closes the replay from Settings.
 */
public class OnboardingActivity extends AppCompatActivity {

    static final String EXTRA_FIRST_RUN = "first_run";

    private static final String PREFS = "browser_settings";
    private static final String KEY_SHOWN = "onboarding_shown";
    private static final int REQUEST_ROLE = 7001;
    private static final int PAGES = 4;

    // Art direction (same in light/dark).
    private static final int INK = 0xFF14102E;
    private static final int TEXT = Color.WHITE;
    private static final int BODY = 0xFFDCD6F2;
    private static final int MUTED = 0xFFB9B2D9;
    private static final int ORANGE = 0xFFFF7A1A;
    private static final int ORANGE_DEEP = 0xFFF45D0C;
    private static final int GLASS = 0x1FFFFFFF;
    private static final int GLASS_STROKE = 0x3DFFFFFF;
    private static final int CARD = 0xE62A2150;
    private static final int CARD_STROKE = 0x33FFFFFF;

    private boolean firstRun;
    private int page;
    private LinearLayout center;
    private FrameLayout illustration;
    private TextView title;
    private TextView body;
    private TextView defaultAction;
    private TextView nextButton;
    private LinearLayout dots;
    private View defaultBadge;
    private GestureDetector gestures;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        firstRun = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_FIRST_RUN, false);
        page = savedInstanceState == null ? 0
                : Math.max(0, Math.min(PAGES - 1, savedInstanceState.getInt("page", 0)));

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        WindowInsetsControllerCompat bars =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(false);

        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(@Nullable MotionEvent e1, @NonNull MotionEvent e2,
                                   float velocityX, float velocityY) {
                if (e1 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) < dp(72) || Math.abs(dx) < Math.abs(dy) * 1.4f
                        || Math.abs(velocityX) < 500f) {
                    return false;
                }
                boolean rtl = getResources().getConfiguration().getLayoutDirection()
                        == View.LAYOUT_DIRECTION_RTL;
                boolean forward = rtl ? dx > 0 : dx < 0;
                if (forward && page < PAGES - 1) {
                    showPage(page + 1, 1);
                    return true;
                }
                if (!forward && page > 0) {
                    showPage(page - 1, -1);
                    return true;
                }
                return false;
            }
        });

        setContentView(buildUi());

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (page > 0) {
                    showPage(page - 1, -1);
                } else if (!firstRun) {
                    finish();
                }
                // First run, first page: stay; Skip is visible top-end.
            }
        });

        showPage(page, 0);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("page", page);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (page == 1) refreshDefaultState();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        gestures.onTouchEvent(event);
        return super.dispatchTouchEvent(event);
    }

    // ------------------------------------------------------------------ UI

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.addView(new BackgroundView(), matchParent());

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int maxWidth = dp(560);
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        FrameLayout.LayoutParams columnParams = new FrameLayout.LayoutParams(
                Math.min(screenWidth, maxWidth), ViewGroup.LayoutParams.MATCH_PARENT);
        columnParams.gravity = Gravity.CENTER_HORIZONTAL;
        column.setLayoutParams(columnParams);
        column.setPadding(dp(28), dp(12), dp(28), dp(20));
        root.addView(column);

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets bars =
                    insets.getInsets(WindowInsetsCompat.Type.systemBars());
            column.setPadding(dp(28), bars.top + dp(8), dp(28), bars.bottom + dp(16));
            return insets;
        });

        // Skip, top-end.
        TextView skip = text(getString(R.string.onboarding_skip), 15, MUTED, false);
        skip.setGravity(Gravity.CENTER);
        skip.setMinimumHeight(dp(48));
        skip.setPadding(dp(16), 0, dp(4), 0);
        skip.setContentDescription(getString(R.string.onboarding_skip));
        skip.setOnClickListener(v -> finishOnboarding());
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        View topSpacer = new View(this);
        topRow.addView(topSpacer, new LinearLayout.LayoutParams(0, 1, 1f));
        topRow.addView(skip);
        column.addView(topRow);

        // Scrollable centre: illustration, title, body, page action.
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        illustration = new FrameLayout(this);
        center.addView(illustration, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(316)));

        title = text("", 32, TEXT, true);
        title.setGravity(Gravity.CENTER);
        title.setLineSpacing(0, 1.12f);
        LinearLayout.LayoutParams titleParams = wrap();
        titleParams.topMargin = dp(10);
        center.addView(title, titleParams);

        body = text("", 16.5f, BODY, false);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams bodyParams = wrap();
        bodyParams.topMargin = dp(14);
        bodyParams.leftMargin = dp(8);
        bodyParams.rightMargin = dp(8);
        center.addView(body, bodyParams);

        defaultAction = text("", 15.5f, TEXT, true);
        defaultAction.setGravity(Gravity.CENTER);
        defaultAction.setMinimumHeight(dp(52));
        defaultAction.setPadding(dp(26), 0, dp(26), 0);
        defaultAction.setBackground(pill(0x2EFF7A1A, ORANGE));
        defaultAction.setOnClickListener(v -> requestDefaultBrowser());
        LinearLayout.LayoutParams actionParams = wrap();
        actionParams.topMargin = dp(24);
        center.addView(defaultAction, actionParams);

        scroll.addView(center, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom bar: dots bottom-start, Next pill bottom-end.
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(0, dp(14), 0, 0);
        dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        bottom.addView(dots);
        View bottomSpacer = new View(this);
        bottom.addView(bottomSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        nextButton = text("", 16, INK, true);
        nextButton.setGravity(Gravity.CENTER);
        nextButton.setMinimumHeight(dp(56));
        nextButton.setMinWidth(dp(132));
        nextButton.setPadding(dp(26), 0, dp(26), 0);
        nextButton.setBackground(pill(Color.WHITE, Color.WHITE));
        nextButton.setElevation(dp(6));
        nextButton.setOnClickListener(v -> {
            if (page < PAGES - 1) {
                showPage(page + 1, 1);
            } else {
                finishOnboarding();
            }
        });
        bottom.addView(nextButton);
        column.addView(bottom);

        return root;
    }

    private void showPage(int index, int direction) {
        page = index;
        int[] titles = {
                R.string.onboarding_welcome_title,
                R.string.default_browser,
                R.string.onboarding_video_title,
                R.string.onboarding_block_title,
        };
        int[] bodies = {
                R.string.onboarding_welcome_body,
                R.string.onboarding_default_body,
                R.string.onboarding_video_body,
                R.string.onboarding_block_body,
        };
        title.setText(titles[index]);
        body.setText(bodies[index]);
        illustration.removeAllViews();
        defaultBadge = null;
        illustration.addView(buildIllustration(index), matchParent());
        illustration.setContentDescription(getString(titles[index]));

        boolean last = index == PAGES - 1;
        nextButton.setText(last
                ? getString(R.string.onboarding_start)
                : getString(R.string.onboarding_next) + "  ›");
        nextButton.setContentDescription(getString(last
                ? R.string.onboarding_start : R.string.onboarding_next));

        defaultAction.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        if (index == 1) refreshDefaultState();
        buildDots();

        if (direction != 0) {
            center.setAlpha(0f);
            center.setTranslationX(direction * dp(44));
            center.animate().alpha(1f).translationX(0f).setDuration(300).start();
        }
    }

    private void buildDots() {
        dots.removeAllViews();
        for (int i = 0; i < PAGES; i++) {
            View dot = new View(this);
            boolean active = i == page;
            dot.setBackground(pill(active ? ORANGE : 0x55FFFFFF,
                    active ? ORANGE : 0x55FFFFFF));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    dp(active ? 24 : 8), dp(8));
            if (i > 0) params.setMarginStart(dp(7));
            dots.addView(dot, params);
        }
        dots.setContentDescription((page + 1) + " / " + PAGES);
    }

    private void finishOnboarding() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.edit().putBoolean(KEY_SHOWN, true).apply();
        finish();
    }

    // ------------------------------------------------------- default browser

    private boolean isDefaultBrowser() {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = (RoleManager) getSystemService(RoleManager.class);
            return roles != null && roles.isRoleHeld(RoleManager.ROLE_BROWSER);
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
        android.content.pm.ResolveInfo info = getPackageManager()
                .resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
        return info != null && getPackageName().equals(info.activityInfo.packageName);
    }

    private void requestDefaultBrowser() {
        if (isDefaultBrowser()) return;
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = (RoleManager) getSystemService(RoleManager.class);
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_BROWSER)
                    && !roles.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                startActivityForResult(
                        roles.createRequestRoleIntent(RoleManager.ROLE_BROWSER), REQUEST_ROLE);
                return;
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
        }
    }

    private void refreshDefaultState() {
        boolean held = isDefaultBrowser();
        defaultAction.setText(held
                ? "✓  " + getString(R.string.default_browser_is)
                : getString(R.string.default_browser_set));
        defaultAction.setEnabled(!held);
        defaultAction.setAlpha(held ? 0.75f : 1f);
        if (defaultBadge != null) {
            defaultBadge.setVisibility(held ? View.VISIBLE : View.GONE);
        }
    }

    // --------------------------------------------------------- illustrations

    private View buildIllustration(int index) {
        switch (index) {
            case 0: return welcomeArt();
            case 1: return defaultArt();
            case 2: return videoArt();
            default: return blockArt();
        }
    }

    private View welcomeArt() {
        FrameLayout art = new FrameLayout(this);
        art.addView(ring(dp(268), 0x2EFFFFFF), centered(dp(268), dp(268)));
        art.addView(ring(dp(208), 0x1FFFFFFF), centered(dp(208), dp(208)));
        View glow = new View(this);
        glow.setBackground(oval(0x59FF7A1A));
        art.addView(glow, centered(dp(196), dp(196)));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.mt_browser_logo);
        logo.setContentDescription(getString(R.string.app_name));
        logo.setElevation(dp(10));
        art.addView(logo, centered(dp(156), dp(156)));
        addSparkle(art, 0.16f, 0.22f, 7, ORANGE);
        addSparkle(art, 0.84f, 0.30f, 5, 0xFFB9A7FF);
        addSparkle(art, 0.78f, 0.78f, 6, 0xFFFFC46B);
        addSparkle(art, 0.20f, 0.82f, 4, Color.WHITE);
        return art;
    }

    private View defaultArt() {
        FrameLayout art = new FrameLayout(this);
        LinearLayout card = browserCard();
        FrameLayout stage = new FrameLayout(this);
        View circle = new View(this);
        circle.setBackground(gradientOval(ORANGE, ORANGE_DEEP));
        stage.addView(circle, centered(dp(118), dp(118)));
        ImageView globe = icon(R.drawable.ic_lucide_globe, 64);
        stage.addView(globe, centered(dp(64), dp(64)));
        defaultBadge = badge();
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(dp(42), dp(42));
        badgeParams.gravity = Gravity.BOTTOM | Gravity.END;
        badgeParams.setMargins(0, 0, dp(52), dp(18));
        stage.addView(defaultBadge, badgeParams);
        card.addView(stage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        art.addView(card, cardParams());
        return art;
    }

    private View videoArt() {
        FrameLayout art = new FrameLayout(this);
        LinearLayout card = browserCard();
        FrameLayout stage = new FrameLayout(this);
        View thumb = new View(this);
        thumb.setBackground(roundedGradient(0xFF3A2A6B, 0xFF8A3A12, 18));
        FrameLayout.LayoutParams thumbParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        thumbParams.setMargins(dp(16), dp(6), dp(16), dp(16));
        stage.addView(thumb, thumbParams);
        View playCircle = new View(this);
        playCircle.setBackground(oval(0xE6FFFFFF));
        stage.addView(playCircle, centered(dp(72), dp(72)));
        ImageView play = icon(R.drawable.ic_onboarding_play, 30);
        play.setColorFilter(ORANGE_DEEP);
        FrameLayout.LayoutParams playParams = centered(dp(30), dp(30));
        playParams.leftMargin = dp(4);
        stage.addView(play, playParams);
        // Progress bar.
        View track = new View(this);
        track.setBackground(pill(0x40FFFFFF, 0x40FFFFFF));
        FrameLayout.LayoutParams trackParams = new FrameLayout.LayoutParams(dp(190), dp(5));
        trackParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        trackParams.bottomMargin = dp(30);
        stage.addView(track, trackParams);
        View played = new View(this);
        played.setBackground(pill(ORANGE, ORANGE));
        FrameLayout.LayoutParams playedParams = new FrameLayout.LayoutParams(dp(118), dp(5));
        playedParams.gravity = Gravity.BOTTOM | Gravity.START;
        playedParams.setMarginStart(dp(52));
        playedParams.bottomMargin = dp(30);
        stage.addView(played, playedParams);
        // Floating capture button, like the real one.
        FrameLayout fab = new FrameLayout(this);
        fab.setBackground(gradientOval(ORANGE, ORANGE_DEEP));
        fab.setElevation(dp(8));
        ImageView download = icon(R.drawable.ic_lucide_download, 26);
        fab.addView(download, centered(dp(26), dp(26)));
        FrameLayout.LayoutParams fabParams = new FrameLayout.LayoutParams(dp(58), dp(58));
        fabParams.gravity = Gravity.BOTTOM | Gravity.END;
        fabParams.setMargins(0, 0, dp(2), dp(2));
        stage.addView(fab, fabParams);
        card.addView(stage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        art.addView(card, cardParams());

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER);
        chips.addView(chip(getString(R.string.play)));
        chips.addView(chip(getString(R.string.download)));
        chips.addView(chip(getString(R.string.copy)));
        FrameLayout.LayoutParams chipParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        art.addView(chips, chipParams);
        return art;
    }

    private View blockArt() {
        FrameLayout art = new FrameLayout(this);
        View glass = new View(this);
        glass.setBackground(oval(GLASS, GLASS_STROKE));
        FrameLayout.LayoutParams glassParams = centered(dp(150), dp(150));
        glassParams.bottomMargin = dp(120);
        art.addView(glass, glassParams);
        ImageView shield = icon(R.drawable.ic_lucide_shield, 82);
        shield.setColorFilter(0xFFFFC46B);
        FrameLayout.LayoutParams shieldParams = centered(dp(82), dp(82));
        shieldParams.bottomMargin = dp(120);
        art.addView(shield, shieldParams);

        // Ad banner mock, faded with a Blocked chip over it.
        FrameLayout banner = new FrameLayout(this);
        banner.setBackground(rounded(0x14FFFFFF, GLASS_STROKE, 16));
        TextView ad = text("AD", 13, MUTED, true);
        ad.setGravity(Gravity.CENTER);
        ad.setBackground(rounded(0x22FFFFFF, 0x22FFFFFF, 8));
        FrameLayout.LayoutParams adParams = new FrameLayout.LayoutParams(dp(44), dp(30));
        adParams.gravity = Gravity.CENTER_VERTICAL | Gravity.START;
        adParams.setMarginStart(dp(14));
        banner.addView(ad, adParams);
        LinearLayout lines = new LinearLayout(this);
        lines.setOrientation(LinearLayout.VERTICAL);
        lines.setGravity(Gravity.CENTER_VERTICAL);
        lines.addView(line(dp(150), 0x66FFFFFF));
        View second = line(dp(104), 0x40FFFFFF);
        LinearLayout.LayoutParams secondParams = wrap();
        secondParams.topMargin = dp(8);
        lines.addView(second, secondParams);
        FrameLayout.LayoutParams linesParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        linesParams.gravity = Gravity.CENTER_VERTICAL | Gravity.START;
        linesParams.setMarginStart(dp(74));
        banner.addView(lines, linesParams);
        banner.setAlpha(0.55f);
        FrameLayout.LayoutParams bannerParams = new FrameLayout.LayoutParams(dp(300), dp(74));
        bannerParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        bannerParams.bottomMargin = dp(26);
        art.addView(banner, bannerParams);

        TextView blocked = text("✓  " + getString(R.string.onboarding_blocked),
                13.5f, Color.WHITE, true);
        blocked.setGravity(Gravity.CENTER);
        blocked.setPadding(dp(16), dp(7), dp(16), dp(7));
        blocked.setBackground(pill(ORANGE_DEEP, ORANGE_DEEP));
        blocked.setElevation(dp(6));
        FrameLayout.LayoutParams blockedParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blockedParams.gravity = Gravity.BOTTOM | Gravity.END;
        blockedParams.setMargins(0, 0, dp(18), dp(12));
        art.addView(blocked, blockedParams);
        return art;
    }

    // -------------------------------------------------------------- helpers

    private LinearLayout browserCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(CARD, CARD_STROKE, 26));
        card.setElevation(dp(8));
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(13), dp(16), dp(9));
        int[] dotColors = {0xFFFF6B5E, 0xFFFFC46B, 0xFF4ADE80};
        for (int color : dotColors) {
            View dot = new View(this);
            dot.setBackground(oval(color));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(10), dp(10));
            p.setMarginEnd(dp(7));
            bar.addView(dot, p);
        }
        TextView address = text("example.com", 12.5f, MUTED, false);
        address.setGravity(Gravity.CENTER);
        address.setBackground(pill(0x1FFFFFFF, 0x1FFFFFFF));
        address.setPadding(dp(14), dp(5), dp(14), dp(5));
        bar.addView(address, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(bar);
        return card;
    }

    private FrameLayout.LayoutParams cardParams() {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(308), dp(252));
        params.gravity = Gravity.CENTER;
        return params;
    }

    private View badge() {
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(oval(0xFF22C55E, Color.WHITE));
        badge.setElevation(dp(6));
        ImageView check = icon(R.drawable.ic_onboarding_check, 22);
        badge.addView(check, centered(dp(22), dp(22)));
        badge.setVisibility(View.GONE);
        return badge;
    }

    private TextView chip(String label) {
        TextView chip = text(label, 13, BODY, true);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(16), dp(7), dp(16), dp(7));
        chip.setBackground(pill(GLASS, GLASS_STROKE));
        LinearLayout.LayoutParams params = wrap();
        params.setMarginStart(dp(5));
        params.setMarginEnd(dp(5));
        chip.setLayoutParams(params);
        return chip;
    }

    private View line(int width, int color) {
        View view = new View(this);
        view.setBackground(pill(color, color));
        view.setLayoutParams(new LinearLayout.LayoutParams(width, dp(9)));
        return view;
    }

    private void addSparkle(FrameLayout art, float xFraction, float yFraction,
                            int sizeDp, int color) {
        View sparkle = new View(this);
        sparkle.setBackground(oval(color));
        sparkle.setAlpha(0.85f);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp));
        params.gravity = Gravity.TOP | Gravity.START;
        // Positioned after layout via fractions of a nominal 340x316 stage.
        params.leftMargin = (int) (dp(340) * xFraction);
        params.topMargin = (int) (dp(316) * yFraction);
        art.addView(sparkle, params);
    }

    private ImageView icon(int res, int sizeDp) {
        ImageView view = new ImageView(this);
        view.setImageResource(res);
        view.setColorFilter(Color.WHITE);
        view.setLayoutParams(new ViewGroup.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return view;
    }

    private TextView text(String value, float sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private View ring(int sizePx, int strokeColor) {
        View view = new View(this);
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(Color.TRANSPARENT);
        drawable.setStroke(dp(1), strokeColor);
        view.setBackground(drawable);
        view.setLayoutParams(new ViewGroup.LayoutParams(sizePx, sizePx));
        return view;
    }

    private GradientDrawable oval(int fill) {
        return oval(fill, fill);
    }

    private GradientDrawable oval(int fill, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(fill);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private GradientDrawable gradientOval(int start, int end) {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        drawable.setShape(GradientDrawable.OVAL);
        return drawable;
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(radiusDp));
        drawable.setColor(fill);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private GradientDrawable roundedGradient(int start, int end, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private GradientDrawable pill(int fill, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(999));
        drawable.setColor(fill);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private FrameLayout.LayoutParams centered(int width, int height) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height);
        params.gravity = Gravity.CENTER;
        return params;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Indigo-to-ember gradient with soft translucent orbs. */
    private final class BackgroundView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        BackgroundView() {
            super(OnboardingActivity.this);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w == 0 || h == 0) return;
            paint.setShader(new LinearGradient(0, 0, w * 0.35f, h,
                    new int[]{0xFF0D1026, 0xFF1D1440, 0xFF34164A, 0xFF571F14},
                    new float[]{0f, 0.42f, 0.74f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);

            orb(canvas, w * 0.92f, h * 0.06f, w * 0.62f, 0xFFFF7A1A, 92);
            orb(canvas, w * 0.02f, h * 0.30f, w * 0.52f, 0xFF7C5CFF, 70);
            orb(canvas, w * 0.96f, h * 0.94f, w * 0.78f, 0xFFF45D0C, 110);
            orb(canvas, w * 0.08f, h * 1.02f, w * 0.55f, 0xFFB84DFF, 56);

            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0x14FFFFFF);
            canvas.drawCircle(w * 0.92f, h * 0.06f, w * 0.34f, paint);
            canvas.drawCircle(w * 0.92f, h * 0.06f, w * 0.46f, paint);
            paint.setStyle(Paint.Style.FILL);
        }

        private void orb(Canvas canvas, float cx, float cy, float radius,
                         int color, int alpha) {
            int center = Color.argb(alpha, Color.red(color), Color.green(color),
                    Color.blue(color));
            int edge = Color.argb(0, Color.red(color), Color.green(color), Color.blue(color));
            paint.setShader(new RadialGradient(cx, cy, radius,
                    center, edge, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, radius, paint);
        }
    }
}
