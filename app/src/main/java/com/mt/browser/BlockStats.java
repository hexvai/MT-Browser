package com.mt.browser;

/** Estimated data saved per blocked resource type. Estimates, not measurements. */
final class BlockStats {
    private BlockStats() {}

    // Rough average payload sizes, labelled as estimates everywhere in the UI.
    static long estimateBytes(String resourceType) {
        if (resourceType == null) return 20_000L;
        switch (resourceType) {
            case "image": return 50_000L;
            case "script": return 30_000L;
            case "stylesheet": return 15_000L;
            case "iframe":
            case "sub_frame":
            case "document": return 100_000L;
            case "media": return 500_000L;
            case "font": return 40_000L;
            case "xhr":
            case "fetch": return 5_000L;
            default: return 20_000L;
        }
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return Math.round(bytes / 1024.0) + " KB";
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0);
    }
}
