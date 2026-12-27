package com.mt.browser;

/** Pure tile math for full-page screenshots. */
final class ScreenshotTiles {
    private ScreenshotTiles() {}
    static final int MAX_HEIGHT_PX = 20000;
    static final long MAX_PIXELS = 64_000_000L;

    static final class Plan {
        int outWidth;
        int outHeight;
        boolean truncated;
        float scale;
    }

    static Plan plan(int viewportWidth, int pageHeightCss, float densityScale) {
        Plan plan = new Plan();
        int width = Math.max(1, viewportWidth);
        long height = Math.max(1L, Math.round(pageHeightCss * (double) densityScale));
        long maxByPixels = Math.max(1L, MAX_PIXELS / width);
        long cap = Math.min(MAX_HEIGHT_PX, maxByPixels);
        plan.truncated = height > cap;
        height = Math.min(height, cap);
        plan.outWidth = width;
        plan.outHeight = (int) height;
        plan.scale = densityScale;
        return plan;
    }

    static int tileCount(int outHeight, int viewportHeight) {
        if (viewportHeight <= 0) return 1;
        return Math.max(1, (outHeight + viewportHeight - 1) / viewportHeight);
    }
}
