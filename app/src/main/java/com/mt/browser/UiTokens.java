package com.mt.browser;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Central design tokens (Phase 0): colors, spacing, radius, typography and the
 * small reusable components shared by code-built UI (inspector, menu, settings).
 * Values match the existing UI exactly; XML screens use values/dimens.xml and
 * the TextAppearance.MTBrowser styles, which mirror these numbers.
 */
final class UiTokens {

    private UiTokens() {
    }

    // Spacing scale (dp), mirrors dimens.xml space_*.
    static final int SPACE_4 = 4;
    static final int SPACE_8 = 8;
    static final int SPACE_12 = 12;
    static final int SPACE_16 = 16;
    static final int SPACE_24 = 24;
    static final int SPACE_32 = 32;

    // Shape + touch (dp), mirrors dimens.xml radius_default / touch_target.
    static final int RADIUS_DEFAULT = 12;
    static final int RADIUS_CARD = 20;
    static final int RADIUS_SHEET = 24;
    static final int TOUCH_TARGET = 48;

    // Typography (sp) for code-built UI.
    static final float TEXT_SMALL = 12f;
    static final float TEXT_SECTION = 13f;
    static final float TEXT_BUTTON = 14f;

    // Inspector palette (exact pre-refactor values).
    static int textColor(boolean night) {
        return night ? 0xFFF2F2F2 : 0xFF202124;
    }

    static int mutedColor(boolean night) {
        return night ? 0xFFA8A8A8 : 0xFF5F6368;
    }

    static int accentColor(boolean night) {
        return night ? 0xFFC6FF00 : 0xFF4D7C0F;
    }

    /** Developer Tools accent: lime green (darker in light for contrast). */
    static int devToolsAccent(boolean night) {
        return night ? 0xFFC6FF00 : 0xFF4D7C0F;
    }

    /** Phase 5 unified surfaces: near-black bg, #1C1C1C cards (dark). */
    static int backgroundColor(boolean night) {
        return night ? 0xFF101010 : 0xFFFFFFFF;
    }

    static int surfaceColor(boolean night) {
        return night ? 0xFF1C1C1C : 0xFFF7F7F2;
    }

    static int dividerColor(boolean night) {
        return night ? 0xFF262626 : 0xFFE3E5E8;
    }

    /** Resolves a Material theme color attribute to an ARGB color. */
    static int themeColor(Context context, int attr) {
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return context.getColor(value.resourceId);
            }
            return value.data;
        }
        return 0;
    }

    static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    // ---- Reusable components (same look as the inspector's originals) ----

    static TextView smallText(Context context, String text, boolean night) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(mutedColor(night));
        view.setTextSize(TEXT_SMALL);
        return view;
    }

    static TextView sectionTitle(Context context, String text, boolean night) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(textColor(night));
        view.setTextSize(TEXT_SECTION);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0, dp(context, SPACE_12), 0, dp(context, SPACE_4));
        return view;
    }

    static TextView chip(Context context, String label, boolean selected, boolean night) {
        TextView chip = new TextView(context);
        chip.setText(label);
        chip.setTextSize(TEXT_SECTION);
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(dp(context, 38));
        chip.setPadding(dp(context, 13), dp(context, 5), dp(context, 13), dp(context, 5));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginEnd(dp(context, SPACE_8));
        params.bottomMargin = dp(context, 6);
        chip.setLayoutParams(params);
        styleChip(chip, selected, night);
        return chip;
    }

    static void styleChip(TextView chip, boolean selected, boolean night) {
        styleChipAccent(chip, selected, night, accentColor(night));
    }

    static void styleChipAccent(TextView chip, boolean selected,
                                boolean night, int accent) {
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(chip.getContext(), 19));
        if (selected) {
            bg.setColor(accent);
            chip.setTextColor(night ? 0xFF101010 : 0xFFFFFFFF);
        } else {
            bg.setColor((accent & 0x00FFFFFF) | 0x1F000000);
            chip.setTextColor(accent);
        }
        chip.setBackground(bg);
    }

    static View divider(Context context, boolean night) {
        View view = new View(context);
        view.setBackgroundColor(dividerColor(night));
        view.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1)));
        return view;
    }

    /** Loading state: indeterminate progress + label, centered. */
    static android.widget.LinearLayout loadingState(Context context, String text, boolean night) {
        android.widget.LinearLayout box = new android.widget.LinearLayout(context);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(context, SPACE_16), dp(context, SPACE_24),
                dp(context, SPACE_16), dp(context, SPACE_24));
        android.widget.ProgressBar bar = new android.widget.ProgressBar(context);
        bar.setIndeterminate(true);
        box.addView(bar);
        TextView label = smallText(context, text, night);
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, dp(context, SPACE_8), 0, 0);
        box.addView(label);
        return box;
    }

    /** Error state label (error tint, centered). */
    static TextView errorState(Context context, String text, boolean night) {
        TextView view = emptyState(context, text, night);
        view.setTextColor(night ? 0xFFFF8A80 : 0xFFBA1A1A);
        return view;
    }

    /** Centered muted empty-state label. */
    static TextView emptyState(Context context, String text, boolean night) {
        TextView view = smallText(context, text, night);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, SPACE_16), dp(context, SPACE_24),
                dp(context, SPACE_16), dp(context, SPACE_24));
        return view;
    }
}
