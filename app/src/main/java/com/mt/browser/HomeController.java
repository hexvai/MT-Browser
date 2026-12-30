package com.mt.browser;
import android.view.View;import androidx.appcompat.app.AlertDialog;
import android.webkit.CookieManager;
/** Home screen customization, clipboard-link suggestion, exit confirmation. */
final class HomeController {
    private final MainActivity host;
    private String lastClipboardHash;
    HomeController(MainActivity host){this.host=host;}
    /** Wallpaper, visibility toggles and search position for the home screen. */
    void applyHomeCustomize() {
        if (host.startScreen == null) {
            return;
        }
        View logo = host.findViewById(R.id.homeHero);
        if (logo != null) {
            logo.setVisibility(host.browserSettings.homeShowLogo() ? View.VISIBLE : View.GONE);
        }
        View grid = host.findViewById(R.id.bookmarksGrid);
        if (grid != null) {
            grid.setVisibility(host.browserSettings.homeShowSpeedDial()
                    ? View.VISIBLE : View.GONE);
        }
        View search = host.startUrlBar == null ? null : (View) host.startUrlBar.getParent();
        if (search != null) {
            search.setVisibility(host.browserSettings.homeShowSearch()
                    ? View.VISIBLE : View.GONE);
        }
        View content = host.findViewById(R.id.startContent);
        if (content != null) {
            int position = host.browserSettings.homeSearchPosition();
            int top = position == 0 ? host.dp(8) : position == 2 ? host.dp(320) : host.dp(8);
            content.setPadding(content.getPaddingLeft(), top,
                    content.getPaddingRight(), content.getPaddingBottom());
        }
        String wallpaper = host.browserSettings.homeWallpaper();
        if (wallpaper != null && new java.io.File(wallpaper).isFile()) {
            android.graphics.Bitmap bitmap =
                    android.graphics.BitmapFactory.decodeFile(wallpaper);
            if (bitmap != null) {
                android.graphics.drawable.BitmapDrawable drawable =
                        new android.graphics.drawable.BitmapDrawable(host.getResources(), bitmap);
                // Scrim over wallpaper keeps text readable in both themes.
                android.graphics.drawable.ColorDrawable scrim =
                        new android.graphics.drawable.ColorDrawable(0x66000000);
                host.startScreen.setBackground(new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[]{drawable, scrim}));
                return;
            }
        }
        host.startScreen.setBackgroundColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorSurface));
    }

    /** Clipboard link suggestion, shown once per clipboard content. */
    void maybeShowClipboardLink() {
        if (!host.browserSettings.isClipboardSuggestionEnabled() || !host.hasWindowFocus()) {
            return;
        }
        Tab active = host.getActiveTab();
        if (active != null && active.incognito) {
            return;
        }
        android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                host.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            return;
        }
        android.content.ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(host);
        String url = ClipboardLinks.extract(text == null ? null : text.toString());
        if (url == null) {
            return;
        }
        String hash = String.valueOf(url.hashCode());
        if (hash.equals(lastClipboardHash)) {
            return;
        }
        if (active != null && url.equals(active.url)) {
            return;
        }
        lastClipboardHash = hash;
        com.google.android.material.snackbar.Snackbar.make(
                        host.findViewById(android.R.id.content),
                        host.getString(R.string.clipboard_open_link) + " "
                                + ClipboardLinks.hostOf(url),
                        com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                .setAction(R.string.open, v -> {
                    Tab current = host.getActiveTab();
                    if (current == null || current.start) {
                        host.browserController.loadInActiveTab(url);
                    } else if (host.tabManager.addTab(url, true) == null) {
                        host.browserController.loadInActiveTab(url);
                    }
                })
                .show();
    }

    /** Asks before closing the app so a stray back press never drops the user out. */
    void confirmExit() {
        if (host.isFinishing()) {
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.exit_title)
                .setMessage(R.string.exit_message)
                .setPositiveButton(R.string.exit, (dialog, which) -> {
                    if (host.browserSettings.isClearCookiesOnExit()) {
                        CookieManager.getInstance().removeAllCookies(cleared -> {
                            CookieManager.getInstance().flush();
                            host.finish();
                        });
                    } else {
                        host.finish();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

}
