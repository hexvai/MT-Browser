package com.mt.browser;

import android.content.Context;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

/**
 * Bottom sheet dialog that behaves well on phones, tablets and landscape windows.
 *
 * <ul>
 *   <li>On wide screens the sheet is capped to a comfortable reading width and centered.</li>
 *   <li>On tablets/landscape, Material's automatic peek height can shrink to almost nothing,
 *       which leaves the sheet collapsed to a thin strip. In that case the sheet is expanded
 *       so its content is actually visible.</li>
 * </ul>
 */
public class MTBottomSheetDialog extends BottomSheetDialog {

    /** Widest a sheet should get, in dp. */
    private static final int MAX_WIDTH_DP = 640;

    public MTBottomSheetDialog(@NonNull Context context) {
        super(context);
    }

    public MTBottomSheetDialog(@NonNull Context context, int theme) {
        super(context, theme);
    }

    @Override
    protected void onStart() {
        super.onStart();
        Window window = getWindow();
        if (window == null) {
            return;
        }
        View sheet = window.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) {
            return;
        }

        DisplayMetrics metrics = getContext().getResources().getDisplayMetrics();
        View parent = sheet.getParent() instanceof View ? (View) sheet.getParent() : null;
        int screenWidth = parent != null && parent.getWidth() > 0
                ? parent.getWidth() : metrics.widthPixels;
        int screenHeight = parent != null && parent.getHeight() > 0
                ? parent.getHeight() : metrics.heightPixels;

        // Cap the width and let BottomSheetBehavior center it horizontally.
        int maxWidth = Math.round(MAX_WIDTH_DP * metrics.density);
        if (screenWidth > maxWidth) {
            ViewGroup.LayoutParams params = sheet.getLayoutParams();
            if (params != null && params.width != maxWidth) {
                params.width = maxWidth;
                sheet.setLayoutParams(params);
            }
        }

        // Material derives the collapsed peek height from the screen's aspect ratio. On
        // tablets and landscape screens that can be only a few dozen dp, so the sheet opens
        // as a thin strip. Expand it whenever the peek would cover less than half the screen.
        int autoPeek = Math.max(0, screenHeight - screenWidth * 9 / 16);
        BottomSheetBehavior<FrameLayout> behavior = getBehavior();
        if (autoPeek < screenHeight / 2
                && behavior.getState() == BottomSheetBehavior.STATE_COLLAPSED) {
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        }
    }
}
