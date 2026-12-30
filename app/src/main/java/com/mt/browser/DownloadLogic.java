package com.mt.browser;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Pure-Java download decisions (Phase 3): range validation, validators,
 * resume-state transitions, duplicate detection, storage checks, backoff and
 * checksum helpers. No Android imports so every rule is unit-tested on the JVM.
 * {@link FastDownloadManager} aliases the status/pause constants from here.
 */
final class DownloadLogic {

    static final int STATUS_QUEUED = 0;
    static final int STATUS_RUNNING = 1;
    static final int STATUS_PAUSED = 2;
    static final int STATUS_COMPLETED = 3;
    static final int STATUS_FAILED = 4;
    static final int STATUS_CANCELED = 5;

    static final int PAUSE_NONE = 0;
    static final int PAUSE_USER = 1;
    static final int PAUSE_WIFI = 2;
    static final int PAUSE_SCHEDULED = 3;
    /** Was queued/running when the process died; manual resume by default. */
    static final int PAUSE_INTERRUPTED = 4;
    /** Auto-paused because connectivity was lost; resumes when network returns. */
    static final int PAUSE_NETWORK = 5;

    private DownloadLogic() {
    }

    // ------------------------------------------------------------------
    // Content-Range validation
    // ------------------------------------------------------------------

    /**
     * Parses {@code bytes START-END/TOTAL} (TOTAL may be {@code *}) and the
     * 416 form {@code bytes *}{@code /TOTAL}. Returns {start, end, total}
     * with -1 for unknown parts, or null when the header is malformed.
     */
    static long[] parseContentRange(String header) {
        if (header == null) {
            return null;
        }
        String value = header.trim();
        if (value.length() < 6 || !value.regionMatches(true, 0, "bytes", 0, 5)) {
            return null;
        }
        value = value.substring(5).trim();
        int slash = value.indexOf('/');
        if (slash < 0) {
            return null;
        }
        String range = value.substring(0, slash).trim();
        String totalPart = value.substring(slash + 1).trim();
        long total;
        if ("*".equals(totalPart)) {
            total = -1;
        } else {
            total = parseNonNegative(totalPart);
            if (total < 0) {
                return null;
            }
        }
        if ("*".equals(range)) {
            return new long[]{-1, -1, total};
        }
        int dash = range.indexOf('-');
        if (dash <= 0 || dash != range.lastIndexOf('-')) {
            return null;
        }
        long start = parseNonNegative(range.substring(0, dash).trim());
        long end = parseNonNegative(range.substring(dash + 1).trim());
        if (start < 0 || end < start) {
            return null;
        }
        if (total > 0 && end >= total) {
            return null;
        }
        return new long[]{start, end, total};
    }

    private static long parseNonNegative(String text) {
        if (text == null || text.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return -1;
            }
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    enum RangeVerdict {
        /** 206 whose Content-Range exactly matches the requested bytes. */
        OK,
        /** Server answered 200: a full body that must never be appended. */
        FULL_BODY,
        /** Missing/mismatched Content-Range: bytes cannot be trusted. */
        INVALID
    }

    /**
     * Validates a response to {@code Range: bytes=expectedStart-expectedEnd}
     * ({@code expectedEnd < 0} = open-ended). A 206 is only OK when its
     * Content-Range starts exactly at the expected offset, ends exactly at
     * the expected end for a bounded part range, and reports the same total
     * we already know. An open-ended resume may end before total-1 (some
     * servers cap range chunks); the caller then resumes from the new
     * offset. Anything else would splice
     * bytes from the wrong place or a different representation.
     */
    static RangeVerdict validateRangeResponse(int code, String contentRange,
                                              long expectedStart, long expectedEnd,
                                              long knownTotal) {
        if (code == 200) {
            return RangeVerdict.FULL_BODY;
        }
        if (code != 206) {
            return RangeVerdict.INVALID;
        }
        long[] parsed = parseContentRange(contentRange);
        if (parsed == null || parsed[0] != expectedStart) {
            return RangeVerdict.INVALID;
        }
        long end = parsed[1];
        long total = parsed[2];
        if (expectedEnd >= 0 && end != expectedEnd) {
            return RangeVerdict.INVALID;
        }
        if (total > 0 && knownTotal > 0 && total != knownTotal) {
            return RangeVerdict.INVALID;
        }
        if (knownTotal > 0 && end >= knownTotal) {
            return RangeVerdict.INVALID;
        }
        return RangeVerdict.OK;
    }

    // ------------------------------------------------------------------
    // Validators / If-Range
    // ------------------------------------------------------------------

    static boolean isWeakEtag(String etag) {
        if (etag == null) {
            return false;
        }
        String value = etag.trim();
        return value.startsWith("W/") || value.startsWith("w/");
    }

    static String normalizeValidator(String value) {
        String v = value.trim();
        if (isWeakEtag(v)) {
            v = v.substring(2).trim();
        }
        return v;
    }

    /** True when both validators are known and differ (weak prefix ignored). */
    static boolean validatorChanged(String saved, String current) {
        if (saved == null || saved.isEmpty() || current == null || current.isEmpty()) {
            return false; // unknown validators can never prove the file changed
        }
        return !normalizeValidator(saved).equals(normalizeValidator(current));
    }

    /**
     * Validator safe to send in If-Range (RFC 9110: a weak ETag must never be
     * used there — the server would compare weakly and could hand back bytes
     * from a different representation). Strong ETag wins, then
     * Last-Modified, else null (resume then relies on Content-Range checks).
     */
    static String ifRangeValidator(String etag, String lastModified) {
        if (etag != null && !etag.trim().isEmpty() && !isWeakEtag(etag)) {
            return etag.trim();
        }
        if (lastModified != null && !lastModified.trim().isEmpty()) {
            return lastModified.trim();
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Resume-state transitions
    // ------------------------------------------------------------------

    /**
     * Maps a persisted status to the state a task wakes up in after process
     * death: {status, pauseReason}. Queued/running work was interrupted —
     * it becomes Paused/Interrupted for a manual Resume unless the user
     * enabled auto-resume. A persisted pause keeps its reason (Wi-Fi,
     * schedule, network and interrupted pauses keep their auto behaviour;
     * anything unknown is a user pause and never auto-resumes).
     */
    static int[] restoredState(int persistedStatus, int persistedPauseReason,
                               boolean autoResumeInterrupted) {
        if (persistedStatus == STATUS_QUEUED || persistedStatus == STATUS_RUNNING) {
            return autoResumeInterrupted
                    ? new int[]{STATUS_QUEUED, PAUSE_NONE}
                    : new int[]{STATUS_PAUSED, PAUSE_INTERRUPTED};
        }
        if (persistedStatus == STATUS_PAUSED) {
            int reason = persistedPauseReason;
            if (reason != PAUSE_WIFI && reason != PAUSE_SCHEDULED
                    && reason != PAUSE_NETWORK && reason != PAUSE_INTERRUPTED) {
                reason = PAUSE_USER;
            }
            return new int[]{STATUS_PAUSED, reason};
        }
        if (persistedStatus == STATUS_COMPLETED || persistedStatus == STATUS_FAILED
                || persistedStatus == STATUS_CANCELED) {
            return new int[]{persistedStatus, PAUSE_NONE};
        }
        return new int[]{STATUS_FAILED, PAUSE_NONE};
    }

    /** True for failures that mean "connectivity went away", not a bad file. */
    static boolean isConnectivityError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof UnknownHostException
                    || current instanceof ConnectException
                    || current instanceof NoRouteToHostException
                    || current instanceof SocketTimeoutException
                    || current instanceof SocketException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("network is unreachable")
                        || lower.contains("unable to resolve host")
                        || lower.contains("failed to connect")
                        || lower.contains("connection reset")
                        || lower.contains("software caused connection abort")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /** Bounded exponential backoff between per-part attempts. */
    static long backoffMs(int attempt) {
        long delay = 400L << Math.max(0, Math.min(attempt, 5));
        return Math.min(delay, 8000L);
    }

    // ------------------------------------------------------------------
    // Duplicate detection
    // ------------------------------------------------------------------

    enum DuplicateKind {NONE, ACTIVE, PAUSED, COMPLETED, FAILED}

    /** Same URL and same file name (name compared case-insensitively). */
    static boolean isDuplicate(String urlA, String nameA, String urlB, String nameB) {
        if (urlA == null || urlB == null || !urlA.equals(urlB)) {
            return false;
        }
        String a = nameA == null ? "" : nameA.trim().toLowerCase(Locale.ROOT);
        String b = nameB == null ? "" : nameB.trim().toLowerCase(Locale.ROOT);
        return a.equals(b);
    }

    static DuplicateKind duplicateKind(int status) {
        switch (status) {
            case STATUS_QUEUED:
            case STATUS_RUNNING:
                return DuplicateKind.ACTIVE;
            case STATUS_PAUSED:
                return DuplicateKind.PAUSED;
            case STATUS_COMPLETED:
                return DuplicateKind.COMPLETED;
            case STATUS_FAILED:
            case STATUS_CANCELED:
                return DuplicateKind.FAILED;
            default:
                return DuplicateKind.NONE;
        }
    }

    // ------------------------------------------------------------------
    // Storage-space check
    // ------------------------------------------------------------------

    /**
     * Bytes still needed on the app-storage volume: the remaining payload
     * plus, for multi-part downloads, one full merged copy, plus headroom.
     * Unknown totals reserve a conservative placeholder.
     */
    static long neededOnWorkVolume(long totalBytes, long alreadyDownloaded,
                                   boolean multiPart, long headroom) {
        long total = totalBytes > 0 ? totalBytes : 64L * 1024L * 1024L;
        long remaining = Math.max(0, total - Math.max(0, alreadyDownloaded));
        long mergedCopy = multiPart ? total : 0;
        return remaining + mergedCopy + headroom;
    }

    /** Bytes needed on the Downloads volume for the final copy. */
    static long neededOnTargetVolume(long totalBytes, long headroom) {
        long total = totalBytes > 0 ? totalBytes : 64L * 1024L * 1024L;
        return total + headroom;
    }

    /** Negative free space means "could not measure": never block on that. */
    static boolean storageOk(long freeWork, long freeTarget, long totalBytes,
                             long alreadyDownloaded, boolean multiPart, long headroom) {
        if (freeWork >= 0
                && freeWork < neededOnWorkVolume(totalBytes, alreadyDownloaded,
                multiPart, headroom)) {
            return false;
        }
        return freeTarget < 0
                || freeTarget >= neededOnTargetVolume(totalBytes, headroom);
    }

    // ------------------------------------------------------------------
    // Checksums / part offsets
    // ------------------------------------------------------------------

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16));
            out.append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    static String sha256Hex(byte[] data) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            return null;
        }
    }

    static String md5Base64(byte[] data) {
        try {
            return base64Encode(MessageDigest.getInstance("MD5").digest(data));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Verifies a server-provided Content-MD5 (Base64 of the raw MD5) against
     * the computed Base64 MD5. A missing/unparseable expected value cannot
     * prove corruption, so it passes; a well-formed mismatch fails.
     */
    static boolean contentMd5Matches(String expectedHeader, String computedBase64) {
        if (expectedHeader == null || expectedHeader.trim().isEmpty()
                || computedBase64 == null) {
            return true;
        }
        String expected = expectedHeader.trim();
        try {
            byte[] decoded = base64Decode(expected);
            if (decoded.length != 16) {
                return true; // not a real MD5 digest: ignore rather than fail
            }
        } catch (IllegalArgumentException e) {
            return true;
        }
        return expected.equals(computedBase64.trim());
    }

    // Hand-rolled Base64: java.util.Base64 needs API 26, minSdk is 24.
    private static final String B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    static String base64Encode(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < data.length; i += 3) {
            int remaining = data.length - i;
            int value = (data[i] & 0xFF) << 16
                    | (remaining > 1 ? (data[i + 1] & 0xFF) << 8 : 0)
                    | (remaining > 2 ? data[i + 2] & 0xFF : 0);
            out.append(B64.charAt((value >> 18) & 0x3F));
            out.append(B64.charAt((value >> 12) & 0x3F));
            out.append(remaining > 1 ? B64.charAt((value >> 6) & 0x3F) : '=');
            out.append(remaining > 2 ? B64.charAt(value & 0x3F) : '=');
        }
        return out.toString();
    }

    static byte[] base64Decode(String text) {
        String clean = text.trim();
        if (clean.isEmpty() || clean.length() % 4 != 0) {
            throw new IllegalArgumentException("bad base64 length");
        }
        int padding = clean.endsWith("==") ? 2 : clean.endsWith("=") ? 1 : 0;
        byte[] out = new byte[clean.length() / 4 * 3 - padding];
        int pos = 0;
        for (int i = 0; i < clean.length(); i += 4) {
            int value = 0;
            for (int j = 0; j < 4; j++) {
                char c = clean.charAt(i + j);
                int digit = c == '=' ? 0 : B64.indexOf(c);
                if (digit < 0) {
                    throw new IllegalArgumentException("bad base64 char");
                }
                value = (value << 6) | digit;
            }
            if (pos < out.length) {
                out[pos++] = (byte) (value >> 16);
            }
            if (pos < out.length) {
                out[pos++] = (byte) (value >> 8);
            }
            if (pos < out.length) {
                out[pos++] = (byte) value;
            }
        }
        return out;
    }

    /** "1024,2048,0" part-offset snapshot persisted beside the task row. */
    static String encodeOffsets(long[] offsets) {
        if (offsets == null || offsets.length == 0) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < offsets.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(Math.max(0, offsets[i]));
        }
        return out.toString();
    }

    static long[] decodeOffsets(String encoded) {
        if (encoded == null || encoded.trim().isEmpty()) {
            return new long[0];
        }
        String[] parts = encoded.split(",");
        long[] out = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Math.max(0, Long.parseLong(parts[i].trim()));
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }
}
