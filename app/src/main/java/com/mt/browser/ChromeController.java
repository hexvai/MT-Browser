package com.mt.browser;
import android.content.res.Configuration;import android.view.View;import android.view.ViewGroup;
import android.widget.ImageView;import android.widget.TextView;import android.widget.Toast;
import androidx.core.view.WindowCompat;import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
/** Browser chrome: toolbars, bottom navigation, system bars, responsive layout. */
final class ChromeController {
    private final MainActivity host;
    ChromeController(MainActivity host){this.host=host;}
    /** Moves the bottom nav toolbar to the top (below the address bar) or back. */
    void applyToolbarPosition() {
        if (!(host.browserRoot instanceof android.widget.LinearLayout)) {
            return;
        }
        android.widget.LinearLayout root = (android.widget.LinearLayout) host.browserRoot;
        View toolbar = host.bottomToolbar;
        View nav = host.bottomNavigation;
        if (toolbar == null) {
            return;
        }
        root.removeView(toolbar);
        if (nav != null) {
            root.removeView(nav);
        }
        if (host.browserSettings.isToolbarTop()) {
            int index = Math.min(2, root.getChildCount());
            root.addView(toolbar, index);
            if (nav != null) {
                root.addView(nav, index + 1);
            }
        } else {
            root.addView(toolbar);
            if (nav != null) {
                root.addView(nav);
            }
        }
    }

    /** Screenshot-style chrome: shield/title/refresh on top,
     *  back/forward/home/host.tabs/menu at the bottom while browsing. */
    void setupScreenshotChrome() {
        if (host.btnShield != null) {
            host.btnShield.setOnClickListener(v -> {
                if (host.adBlocker == null) {
                    return;
                }
                boolean enabled = host.adBlocker.toggle();
                host.browserController.updateShieldIcon();
                Toast.makeText(host, host.getString(R.string.adblock) + ": "
                        + host.getString(enabled ? R.string.state_on : R.string.state_off),
                        Toast.LENGTH_SHORT).show();
            });
        }
        if (host.pageTitle != null) {
            host.pageTitle.setOnClickListener(v -> {
                host.pageTitle.setVisibility(View.GONE);
                host.urlBar.setVisibility(View.VISIBLE);
                host.urlBar.requestFocus();
                host.urlBar.selectAll();
                host.browserController.showKeyboard(host.urlBar);
                host.browserController.updateGoButton();
            });
        }
        if (host.btnBack != null) {
            host.btnBack.setOnClickListener(v -> {
                if (host.webView != null && host.webView.canGoBack()) {
                    host.webView.goBack();
                    return;
                }
                // On the first page of a popup tab, Back returns to its opener.
                Tab active = host.getActiveTab();
                if (host.tabManager.canReturnToOpener(active)) {
                    host.tabManager.closePopupToOpener(active);
                }
            });
        }
        if (host.btnForward != null) {
            host.btnForward.setOnClickListener(v -> {
                if (host.webView != null && host.webView.canGoForward()) {
                    host.webView.goForward();
                }
            });
        }
        View btnHomeBottom = host.findViewById(R.id.btnHomeBottom);
        if (btnHomeBottom != null) {
            btnHomeBottom.setOnClickListener(v -> host.browserController.showStartForActiveTab());
        }
        host.browserController.updateShieldIcon();
        updateNavButtons();
    }

    void updateNavButtons() {
        boolean canGoBack = host.webView != null && host.webView.canGoBack();
        boolean canPopupBack = !canGoBack && host.tabManager.canReturnToOpener(host.getActiveTab());
        if (host.btnBack != null) {
            host.btnBack.setAlpha((canGoBack || canPopupBack) ? 1f : 0.35f);
        }
        if (host.btnForward != null) {
            boolean can = host.webView != null && host.webView.canGoForward();
            host.btnForward.setAlpha(can ? 1f : 0.35f);
        }
    }

    void setupBottomNavigation() {
        host.findViewById(R.id.navHome).setOnClickListener(v -> {
            setBottomNavActive(R.id.navHome);
            host.browserController.showStartForActiveTab();
        });
        host.findViewById(R.id.navTabs).setOnClickListener(v -> {
            setBottomNavActive(R.id.navTabs);
            host.tabManager.showTabsDialog();
        });
        host.findViewById(R.id.navDownloads).setOnClickListener(v -> {
            setBottomNavActive(R.id.navDownloads);
            host.openDownloads();
        });
        host.findViewById(R.id.navMenu).setOnClickListener(v -> {
            setBottomNavActive(R.id.navMenu);
            host.menuController.showMainMenu();
        });
        setBottomNavActive(R.id.navHome);
    }

    void setBottomNavActive(int selectedId) {
        int[] itemIds = {R.id.navHome, R.id.navTabs, R.id.navDownloads, R.id.navMenu};
        int[] iconIds = {R.id.navHomeIcon, R.id.navTabsIcon,
                R.id.navDownloadsIcon, R.id.navMenuIcon};
        int[] labelIds = {R.id.navHomeLabel, R.id.navTabsLabel,
                R.id.navDownloadsLabel, R.id.navMenuLabel};
        int[] indicatorIds = {R.id.navHomeIndicator, R.id.navTabsIndicator,
                R.id.navDownloadsIndicator, R.id.navMenuIndicator};
        int activeColor = host.resolveThemeColor(com.google.android.material.R.attr.colorPrimary);
        int inactiveColor = host.resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurfaceVariant);
        for (int i = 0; i < itemIds.length; i++) {
            boolean active = itemIds[i] == selectedId;
            ImageView icon = host.findViewById(iconIds[i]);
            TextView label = host.findViewById(labelIds[i]);
            View indicator = host.findViewById(indicatorIds[i]);
            if (icon == null || label == null || indicator == null) {
                continue;
            }
            icon.setColorFilter(active ? activeColor : inactiveColor);
            label.setTextColor(active ? activeColor : inactiveColor);
            indicator.setVisibility(active ? View.VISIBLE : View.GONE);
        }
    }

    void updateBottomNavigationVisibility(boolean visible) {
        if (host.bottomNavigation == null) {
            return;
        }
        host.bottomNavigation.animate().cancel();
        if (visible) {
            if (host.bottomNavigation.getVisibility() == View.VISIBLE) {
                return;
            }
            host.bottomNavigation.setVisibility(View.VISIBLE);
            host.bottomNavigation.setAlpha(0f);
            host.bottomNavigation.setTranslationY(host.dp(12));
            host.bottomNavigation.animate().alpha(1f).translationY(0f)
                    .setDuration(180).start();
        } else if (host.bottomNavigation.getVisibility() == View.VISIBLE) {
            host.bottomNavigation.animate().alpha(0f).translationY(host.dp(12))
                    .setDuration(140)
                    .withEndAction(() -> host.bottomNavigation.setVisibility(View.GONE))
                    .start();
        }
    }

    void updateIncognitoChip() {
        if (host.incognitoChip == null) {
            return;
        }
        Tab tab = host.getActiveTab();
        host.incognitoChip.setVisibility(tab != null && tab.incognito
                ? View.VISIBLE : View.GONE);
    }

    /** Keeps status/navigation bar icons readable in both light and dark themes. */
    void updateSystemBarAppearance() {
        int nightMode = host.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        boolean lightBars = nightMode != Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(host.getWindow(), host.getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(lightBars);
        controller.setAppearanceLightNavigationBars(lightBars);
    }

    /**
     * Applies size-dependent spacing that XML qualifiers cannot provide here because the
     * activity handles orientation and screen-size changes itself without re-inflating.
     */
    void applyResponsiveLayout() {
        Configuration cfg = host.getResources().getConfiguration();
        int widthDp = cfg.screenWidthDp;
        boolean shortScreen = cfg.screenHeightDp > 0 && cfg.screenHeightDp < 480;
        boolean landscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;

        // Center and cap the home content at 600dp on tablets and wide windows.
        final int maxContentDp = 600;
        int sideDp = 16;
        if (widthDp > maxContentDp) {
            sideDp = Math.max(16, (widthDp - maxContentDp) / 2);
        }
        View startContent = host.findViewById(R.id.startContent);
        if (startContent != null) {
            startContent.setPadding(host.dp(sideDp), startContent.getPaddingTop(),
                    host.dp(sideDp), startContent.getPaddingBottom());
        }

        // The logo header is the only part we drop on very short landscape screens.
        View homeHero = host.findViewById(R.id.homeHero);
        if (homeHero != null) {
            homeHero.setVisibility(shortScreen && landscape ? View.GONE : View.VISIBLE);
        }

        // Compact bottom navigation on short screens.
        if (host.bottomNavigation != null) {
            ViewGroup.LayoutParams lp = host.bottomNavigation.getLayoutParams();
            if (lp != null) {
                int targetHeight = host.getResources().getDimensionPixelSize(shortScreen
                        ? R.dimen.bottom_nav_height_compact
                        : R.dimen.bottom_nav_height);
                if (lp.height != targetHeight) {
                    lp.height = targetHeight;
                    host.bottomNavigation.setLayoutParams(lp);
                }
            }
        }
    }

}
