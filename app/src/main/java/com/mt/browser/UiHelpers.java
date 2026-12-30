package com.mt.browser;
import android.content.ClipData;import android.content.ClipboardManager;import android.content.Context;
import android.net.Uri;import android.util.TypedValue;import android.view.View;import android.view.ViewGroup;
import android.widget.ImageView;import android.widget.LinearLayout;import android.widget.TextView;
import android.widget.Toast;import androidx.annotation.NonNull;import androidx.annotation.Nullable;
import com.google.android.material.bottomsheet.BottomSheetDialog;
/** Shared UI helpers: theme colors, sheet sizing, clipboard, host labels. */
final class UiHelpers {
    private final MainActivity host;
    UiHelpers(MainActivity host){this.host=host;}
    /**
     * Sizes a sheet's scroll viewport to its content, capped by the real space inside the
     * bottom sheet. Keeps the panel within the screen so nothing is cut off.
     */
    void fitSheetScrollHeight(@NonNull BottomSheetDialog dialog, @NonNull View content,
                                      @Nullable View scroll) {
        if (scroll == null || !dialog.isShowing() || !(content instanceof ViewGroup)) {
            return;
        }
        ViewGroup contentGroup = (ViewGroup) content;
        View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null || !(sheet.getParent() instanceof View)) {
            return;
        }
        View parent = (View) sheet.getParent();
        int parentHeight = parent.getHeight();
        int parentWidth = parent.getWidth();
        if (parentHeight <= 0 || parentWidth <= 0) {
            return;
        }

        int chrome = 0;
        for (int i = 0; i < contentGroup.getChildCount(); i++) {
            View child = contentGroup.getChildAt(i);
            if (child == scroll || child.getVisibility() == View.GONE) {
                continue;
            }
            chrome += child.getHeight();
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                chrome += mlp.topMargin + mlp.bottomMargin;
            }
        }

        int available = parentHeight - chrome - host.dp(6);
        if (available <= 0) {
            return;
        }
        if (!(scroll instanceof ViewGroup)) {
            return;
        }
        ViewGroup scrollGroup = (ViewGroup) scroll;
        View container = scrollGroup.getChildCount() > 0 ? scrollGroup.getChildAt(0) : null;
        if (container == null) {
            return;
        }
        int width = container.getWidth();
        if (width <= 0) {
            width = scroll.getWidth() - scroll.getPaddingLeft() - scroll.getPaddingRight();
        }
        if (width <= 0) {
            width = parentWidth;
        }
        container.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int natural = container.getMeasuredHeight()
                + scroll.getPaddingTop() + scroll.getPaddingBottom();
        int target = Math.min(natural, available);
        ViewGroup.LayoutParams lp = scroll.getLayoutParams();
        if (lp != null && lp.height != target) {
            lp.height = target;
            scroll.setLayoutParams(lp);
        }
    }

    void wireMenuItem(LinearLayout container, int id, int iconRes, String label,
                              View.OnClickListener click, boolean hasToggle, boolean checked) {
        View item = host.getLayoutInflater().inflate(R.layout.menu_item, container, false);
        item.setId(id);

        ImageView icon = item.findViewById(R.id.menuIcon);
        icon.setImageResource(iconRes);

        TextView text = item.findViewById(R.id.menuLabel);
        text.setText(label);

        android.widget.CompoundButton toggle = item.findViewById(R.id.menuCheckbox);
        if (hasToggle) {
            toggle.setVisibility(View.VISIBLE);
            toggle.setChecked(checked);
            toggle.setOnCheckedChangeListener(null);
            toggle.setClickable(false);
            toggle.setFocusable(false);
        } else {
            toggle.setVisibility(View.GONE);
        }

        item.setContentDescription(label);
        if (hasToggle && android.os.Build.VERSION.SDK_INT >= 30) {
            item.setStateDescription(checked ? host.getString(R.string.state_on)
                    : host.getString(R.string.state_off));
        }
        item.setOnClickListener(v -> {
            if (hasToggle) {
                toggle.toggle();
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    item.setStateDescription(toggle.isChecked()
                            ? host.getString(R.string.state_on) : host.getString(R.string.state_off));
                }
            }
            click.onClick(v);
        });

        container.addView(item);
    }

    /** Resolves a Material theme color attribute to an ARGB color. */
    int resolveThemeColor(int attr) {
        TypedValue value = new TypedValue();
        if (host.getTheme().resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return host.getColor(value.resourceId);
            }
            return value.data;
        }
        return 0;
    }

    /** Extracts domain from URL for display. */
    @NonNull
    String extractDomain(@Nullable String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return "";
            if (host.startsWith("www.")) host = host.substring(4);
            return host;
        } catch (Exception e) {
            return "";
        }
    }

    /** Copies text to the clipboard, marking it sensitive on Android 13+. */
    void copyToClipboard(@NonNull String text) {
        ClipboardManager clipboard = (ClipboardManager) host.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            ClipData clip = ClipData.newPlainText("url", text);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                android.os.PersistableBundle extras = new android.os.PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            clipboard.setPrimaryClip(clip);
            Toast.makeText(host, R.string.link_copied, Toast.LENGTH_SHORT).show();
        }
    }

    /** Short, readable site name for dialog titles. */
    @NonNull
    String hostLabel(@Nullable String url) {
        try {
            String hostName = Uri.parse(url).getHost();
            if (hostName != null && !hostName.isEmpty()) {
                return hostName.startsWith("www.") ? hostName.substring(4) : hostName;
            }
        } catch (Exception ignored) {
            // Fall through.
        }
        return host.getString(R.string.app_name);
    }

}
