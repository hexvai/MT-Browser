package com.mt.browser;

import java.util.Calendar;
import java.util.Locale;

/** Pure helpers for download folders, scheduling and speed limiting. */
final class SmartDownload {
    private SmartDownload() {}

    static String folderFor(String fileName, String mimeType) {
        String ext = "";
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) {
                ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
            }
        }
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        if (matches(ext, "mp4 mkv webm avi mov m4v 3gp ts") || mime.startsWith("video/")) return "Videos";
        if (matches(ext, "mp3 flac wav ogg m4a aac opus") || mime.startsWith("audio/")) return "Music";
        if (matches(ext, "jpg jpeg png gif webp bmp svg heic avif") || mime.startsWith("image/")) return "Images";
        if (matches(ext, "pdf doc docx xls xlsx ppt pptx txt md epub csv") || mime.startsWith("text/")
                || mime.contains("pdf") || mime.contains("document") || mime.contains("spreadsheet")
                || mime.contains("presentation")) return "Documents";
        if (matches(ext, "zip rar 7z tar gz bz2 xz iso") || mime.contains("zip")
                || mime.contains("compressed") || mime.contains("archive")) return "Archives";
        if ("apk".equals(ext) || mime.contains("android.package")) return "Apps";
        return "Other";
    }

    private static boolean matches(String ext, String list) {
        return !ext.isEmpty() && (" " + list + " ").contains(" " + ext + " ");
    }

    /** Next occurrence of hour:minute strictly after now. */
    static long nextStart(long nowMs, int hour, int minute) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        cal.set(Calendar.HOUR_OF_DAY, Math.max(0, Math.min(23, hour)));
        cal.set(Calendar.MINUTE, Math.max(0, Math.min(59, minute)));
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= nowMs) cal.add(Calendar.DAY_OF_YEAR, 1);
        return cal.getTimeInMillis();
    }

    static boolean inWindow(long nowMs, int startHour, int startMinute, int endHour, int endMinute) {
        if (endHour < 0) return true;
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        int now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        int start = startHour * 60 + startMinute;
        int end = endHour * 60 + endMinute;
        if (start == end) return true;
        return start < end ? now >= start && now < end : now >= start || now < end;
    }

    /** Shared token bucket; rate 0 = unlimited. Clock injected for tests. */
    static final class TokenBucket {
        private long rateBps;
        private double tokens;
        private long lastMs = -1;

        synchronized void setRate(long rateBps) {
            this.rateBps = Math.max(0, rateBps);
            tokens = this.rateBps; // start with a full bucket (1s burst)
            lastMs = -1;
        }

        synchronized long rate() { return rateBps; }

        /** Milliseconds the caller should sleep before writing {@code bytes}. */
        synchronized long reserve(int bytes, long nowMs) {
            if (rateBps <= 0 || bytes <= 0) return 0;
            if (lastMs < 0) lastMs = nowMs;
            long elapsed = Math.max(0, nowMs - lastMs);
            lastMs = nowMs;
            tokens = Math.min(rateBps, tokens + elapsed * rateBps / 1000.0);
            if (tokens >= bytes) {
                tokens -= bytes;
                return 0;
            }
            double deficit = bytes - tokens;
            tokens = 0;
            long wait = (long) Math.ceil(deficit * 1000.0 / rateBps);
            lastMs = nowMs + wait; // future reservations queue behind this one
            return wait;
        }
    }
}
