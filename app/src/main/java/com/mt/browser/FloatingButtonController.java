package com.mt.browser;
import android.content.SharedPreferences;import android.view.MotionEvent;import android.view.View;
import android.widget.ImageView;import android.widget.TextView;import android.widget.Toast;
import androidx.annotation.Nullable;
/** Floating media-sniffer button: visibility, badge, drag + persisted position. */
final class FloatingButtonController {
    private final MainActivity host;
    private TextView floatingMediaBadge;
    private ImageView floatingMediaIcon;
    private FloatingButtonLogic.Mode floatingMode = FloatingButtonLogic.Mode.HIDDEN;
    private boolean keyboardOpen;
    private float floatingDownRawX, floatingDownRawY, floatingStartX, floatingStartY;
    private boolean floatingMoved;
    private int floatingRestoreRetries;
    private int lastMediaBadgeCount;
    FloatingButtonController(MainActivity host){this.host=host;}
    void bindViews(){floatingMediaBadge=host.findViewById(R.id.floatingMediaBadge);
        floatingMediaIcon=host.findViewById(R.id.floatingMediaIcon);}
    void setKeyboardOpen(boolean open){if(open!=keyboardOpen){keyboardOpen=open;
        updateFloatingMediaVisibility();}}
    void onConfigurationChanged(){if(host.floatingMedia!=null)
        host.floatingMedia.post(this::restoreFloatingPosition);}
    void updateMediaButton(int count) {
        Tab tab = host.getActiveTab();
        if (tab != null) {
            tab.mediaCount = count;
        }
        updateFloatingMediaVisibility();
    }

    /** URL changed (navigation, SPA, back/forward): recompute the button. */
    void onFloatingUrlChanged(@Nullable Tab tab) {
        if (tab != null && tab == host.getActiveTab()) {
            updateFloatingMediaVisibility();
        }
    }

    void setupFloatingMediaButton() {
        if (host.floatingMedia == null) {
            return;
        }
        updateFloatingMediaVisibility();
        host.floatingMedia.post(this::restoreFloatingPosition);
        host.floatingMedia.setOnClickListener(v -> {
            if (floatingMode == FloatingButtonLogic.Mode.SNIFFER) {
                host.browserController.showMediaListDialog();
            }
        });
        host.floatingMedia.setOnLongClickListener(v -> {
            resetFloatingPosition();
            Toast.makeText(host, R.string.floating_media_reset, Toast.LENGTH_SHORT).show();
            return true;
        });
        host.floatingMedia.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.postDelayed(() -> {
                        if (!floatingMoved && v.isPressed()) {
                            v.performLongClick();
                        }
                    }, 550);
                    floatingDownRawX = event.getRawX();
                    floatingDownRawY = event.getRawY();
                    floatingStartX = v.getX();
                    floatingStartY = v.getY();
                    floatingMoved = false;
                    v.setPressed(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - floatingDownRawX;
                    float dy = event.getRawY() - floatingDownRawY;
                    if (Math.abs(dx) > host.dp(4) || Math.abs(dy) > host.dp(4)) {
                        floatingMoved = true;
                    }
                    if (v.getParent() instanceof View) {
                        View parent = (View) v.getParent();
                        float maxX = Math.max(0, parent.getWidth() - v.getWidth());
                        float maxY = Math.max(0, parent.getHeight() - v.getHeight());
                        v.setX(Math.max(0, Math.min(floatingStartX + dx, maxX)));
                        v.setY(Math.max(0, Math.min(floatingStartY + dy, maxY)));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setPressed(false);
                    if (floatingMoved) {
                        saveFloatingPosition();
                    } else {
                        v.performClick();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    return true;
                default:
                    return false;
            }
        });
    }

    void updateFloatingMediaVisibility() {
        if (host.floatingMedia == null) {
            return;
        }
        Tab tab = host.getActiveTab();
        floatingMode = FloatingButtonLogic.decide(
                tab != null ? tab.url : null,
                tab != null && tab.start,
                host.browserSettings.isFloatingMediaEnabled()
                        && StealthMode.shouldShowFloatingButton(
                                StealthMode.isEnabled()),
                tab != null ? tab.mediaCount : 0,
                host.fullscreenView != null,
                keyboardOpen);
        boolean show = floatingMode != FloatingButtonLogic.Mode.HIDDEN;
        host.floatingMedia.setVisibility(show ? View.VISIBLE : View.GONE);
        if (floatingMediaIcon != null) {
            floatingMediaIcon.setImageResource(R.drawable.ic_media_sniffer);
        }
        host.floatingMedia.setContentDescription(
                host.getString(R.string.media_found, tab != null ? tab.mediaCount : 0));
        updateFloatingMediaBadge(
                floatingMode == FloatingButtonLogic.Mode.SNIFFER && tab != null
                        ? tab.mediaCount : 0);
        if (show) {
            host.floatingMedia.bringToFront();
            // Position may have been computed while the button was GONE
            // (width 0), leaving it off the right/bottom edge. Re-check
            // after layout and pull it back on screen if needed.
            host.floatingMedia.post(this::ensureFloatingPositionOnScreen);
        }
    }

    private void updateFloatingMediaBadge(int count) {
        if (floatingMediaBadge == null) {
            return;
        }
        if (count > 0) {
            floatingMediaBadge.setVisibility(View.VISIBLE);
            floatingMediaBadge.setText(count > 9 ? "9+" : String.valueOf(count));
            if (host.floatingMedia != null && count > lastMediaBadgeCount) {
                host.floatingMedia.animate().scaleX(1.08f).scaleY(1.08f)
                        .setDuration(120)
                        .withEndAction(() -> host.floatingMedia.animate()
                                .scaleX(1f).scaleY(1f).setDuration(140).start())
                        .start();
            }
        } else {
            floatingMediaBadge.setVisibility(View.GONE);
        }
        lastMediaBadgeCount = count;
    }

    /** Pulls the floating button back on screen if its position is off-edge. */
    private void ensureFloatingPositionOnScreen() {
        if (host.floatingMedia == null || host.floatingMedia.getVisibility() != View.VISIBLE
                || !(host.floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) host.floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0
                || host.floatingMedia.getWidth() == 0 || host.floatingMedia.getHeight() == 0) {
            host.floatingMedia.postDelayed(this::ensureFloatingPositionOnScreen, 50);
            return;
        }
        float maxX = parent.getWidth() - host.floatingMedia.getWidth();
        float maxY = parent.getHeight() - host.floatingMedia.getHeight();
        if (host.floatingMedia.getX() < 0 || host.floatingMedia.getY() < 0
                || host.floatingMedia.getX() > maxX || host.floatingMedia.getY() > maxY) {
            floatingRestoreRetries = 0;
            restoreFloatingPosition();
        }
    }

    private void restoreFloatingPosition() {
        if (host.floatingMedia == null || !(host.floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) host.floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0
                || host.floatingMedia.getWidth() == 0 || host.floatingMedia.getHeight() == 0) {
            // Not laid out yet (e.g. still GONE on the start screen).
            // Computing x/y now would use width 0 and park the button
            // off-screen; ensureFloatingPositionOnScreen retries on show.
            if (floatingRestoreRetries++ < 20) {
                host.floatingMedia.postDelayed(this::restoreFloatingPosition, 50);
            }
            return;
        }
        floatingRestoreRetries = 0;
        float x;
        float y;
        SharedPreferences prefs = host.browserSettings.prefs();
        if (prefs != null && prefs.contains("floating_media_x")) {
            x = prefs.getFloat("floating_media_x", 0.85f) * parent.getWidth();
            y = prefs.getFloat("floating_media_y", 0.80f) * parent.getHeight();
        } else {
            x = parent.getWidth() - host.floatingMedia.getWidth() - host.dp(16);
            y = parent.getHeight() - host.floatingMedia.getHeight() - host.dp(88);
        }
        x = Math.max(0, Math.min(x, parent.getWidth() - host.floatingMedia.getWidth()));
        y = Math.max(0, Math.min(y, parent.getHeight() - host.floatingMedia.getHeight()));
        host.floatingMedia.setX(x);
        host.floatingMedia.setY(y);
    }

    private void saveFloatingPosition() {
        if (host.floatingMedia == null || host.browserSettings.prefs() == null
                || !(host.floatingMedia.getParent() instanceof View)) {
            return;
        }
        View parent = (View) host.floatingMedia.getParent();
        if (parent.getWidth() == 0 || parent.getHeight() == 0) {
            return;
        }
        host.browserSettings.prefs().edit()
                .putFloat("floating_media_x", host.floatingMedia.getX() / parent.getWidth())
                .putFloat("floating_media_y", host.floatingMedia.getY() / parent.getHeight())
                .apply();
    }

    private void resetFloatingPosition() {
        if (host.browserSettings.prefs() != null) {
            host.browserSettings.prefs().edit()
                    .remove("floating_media_x")
                    .remove("floating_media_y")
                    .apply();
        }
        restoreFloatingPosition();
    }

}
