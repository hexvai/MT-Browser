package com.mt.browser;

import org.junit.Test;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DownloadLogicTest {

    // ---- Content-Range parsing / validation ----

    @Test
    public void parseContentRangeForms() {
        assertArrayEquals(new long[]{0, 99, 200},
                DownloadLogic.parseContentRange("bytes 0-99/200"));
        assertArrayEquals(new long[]{100, 199, -1},
                DownloadLogic.parseContentRange("bytes 100-199/*"));
        assertArrayEquals(new long[]{-1, -1, 200},
                DownloadLogic.parseContentRange("bytes */200"));
        assertNull(DownloadLogic.parseContentRange(null));
        assertNull(DownloadLogic.parseContentRange("bytes abc-def/200"));
        assertNull(DownloadLogic.parseContentRange("bytes 99-0/200"));
        assertNull(DownloadLogic.parseContentRange("bytes 0-200/200"));
        assertNull(DownloadLogic.parseContentRange("items 0-99/200"));
    }

    @Test
    public void rangeResponseMustMatchExactly() {
        // Bounded part range.
        assertEquals(DownloadLogic.RangeVerdict.OK,
                DownloadLogic.validateRangeResponse(206, "bytes 100-199/1000",
                        100, 199, 1000));
        // Shifted start, shifted end, changed total, missing header: invalid.
        assertEquals(DownloadLogic.RangeVerdict.INVALID,
                DownloadLogic.validateRangeResponse(206, "bytes 0-99/1000",
                        100, 199, 1000));
        assertEquals(DownloadLogic.RangeVerdict.INVALID,
                DownloadLogic.validateRangeResponse(206, "bytes 100-150/1000",
                        100, 199, 1000));
        assertEquals(DownloadLogic.RangeVerdict.INVALID,
                DownloadLogic.validateRangeResponse(206, "bytes 100-199/2000",
                        100, 199, 1000));
        assertEquals(DownloadLogic.RangeVerdict.INVALID,
                DownloadLogic.validateRangeResponse(206, null, 100, 199, 1000));
        // 200 = full body, never appendable.
        assertEquals(DownloadLogic.RangeVerdict.FULL_BODY,
                DownloadLogic.validateRangeResponse(200, null, 100, 199, 1000));
        // Open-ended resume must run to total-1.
        assertEquals(DownloadLogic.RangeVerdict.OK,
                DownloadLogic.validateRangeResponse(206, "bytes 500-999/1000",
                        500, -1, 1000));
        // Capped chunk on an open-ended resume: start+total match, caller
        // resumes from the new offset instead of failing.
        assertEquals(DownloadLogic.RangeVerdict.OK,
                DownloadLogic.validateRangeResponse(206, "bytes 500-700/1000",
                        500, -1, 1000));
        assertEquals(DownloadLogic.RangeVerdict.INVALID,
                DownloadLogic.validateRangeResponse(206, "bytes 500-999/2000",
                        500, -1, 1000));
        // Unknown total: start match is enough.
        assertEquals(DownloadLogic.RangeVerdict.OK,
                DownloadLogic.validateRangeResponse(206, "bytes 500-700/*",
                        500, -1, -1));
    }

    // ---- Validators / If-Range ----

    @Test
    public void weakEtagNeverUsedInIfRange() {
        assertTrue(DownloadLogic.isWeakEtag("W/\"abc\""));
        assertFalse(DownloadLogic.isWeakEtag("\"abc\""));
        assertEquals("\"abc\"",
                DownloadLogic.ifRangeValidator("\"abc\"", "Wed, 01 Jan 2025"));
        // Weak ETag falls back to Last-Modified, else no validator.
        assertEquals("Wed, 01 Jan 2025",
                DownloadLogic.ifRangeValidator("W/\"abc\"", "Wed, 01 Jan 2025"));
        assertNull(DownloadLogic.ifRangeValidator("W/\"abc\"", null));
        assertNull(DownloadLogic.ifRangeValidator(null, null));
    }

    @Test
    public void validatorChangeDetection() {
        assertFalse(DownloadLogic.validatorChanged("\"a\"", "W/\"a\""));
        assertTrue(DownloadLogic.validatorChanged("\"a\"", "\"b\""));
        assertFalse(DownloadLogic.validatorChanged(null, "\"b\""));
        assertFalse(DownloadLogic.validatorChanged("\"a\"", null));
    }

    // ---- Resume-state transitions ----

    @Test
    public void interruptedBecomesPausedManualByDefault() {
        assertArrayEquals(new int[]{DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_INTERRUPTED},
                DownloadLogic.restoredState(DownloadLogic.STATUS_RUNNING,
                        DownloadLogic.PAUSE_NONE, false));
        assertArrayEquals(new int[]{DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_INTERRUPTED},
                DownloadLogic.restoredState(DownloadLogic.STATUS_QUEUED,
                        DownloadLogic.PAUSE_NONE, false));
        // Opt-in auto-resume queues it again.
        assertArrayEquals(new int[]{DownloadLogic.STATUS_QUEUED,
                        DownloadLogic.PAUSE_NONE},
                DownloadLogic.restoredState(DownloadLogic.STATUS_RUNNING,
                        DownloadLogic.PAUSE_NONE, true));
    }

    @Test
    public void pausedReasonsSurviveRestore() {
        assertArrayEquals(new int[]{DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_NETWORK},
                DownloadLogic.restoredState(DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_NETWORK, false));
        assertArrayEquals(new int[]{DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_WIFI},
                DownloadLogic.restoredState(DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_WIFI, false));
        // Unknown reason = user pause, never auto-resumes.
        assertArrayEquals(new int[]{DownloadLogic.STATUS_PAUSED,
                        DownloadLogic.PAUSE_USER},
                DownloadLogic.restoredState(DownloadLogic.STATUS_PAUSED, 99, false));
        assertArrayEquals(new int[]{DownloadLogic.STATUS_COMPLETED,
                        DownloadLogic.PAUSE_NONE},
                DownloadLogic.restoredState(DownloadLogic.STATUS_COMPLETED,
                        DownloadLogic.PAUSE_NONE, false));
    }

    @Test
    public void connectivityErrorsAndBackoff() {
        assertTrue(DownloadLogic.isConnectivityError(new UnknownHostException("x")));
        assertTrue(DownloadLogic.isConnectivityError(
                new RuntimeException(new SocketTimeoutException())));
        assertFalse(DownloadLogic.isConnectivityError(
                new IllegalStateException("HTTP 404")));
        assertEquals(400L, DownloadLogic.backoffMs(0));
        assertEquals(800L, DownloadLogic.backoffMs(1));
        assertEquals(1600L, DownloadLogic.backoffMs(2));
        assertTrue(DownloadLogic.backoffMs(20) <= 8000L);
    }

    // ---- Duplicate detection ----

    @Test
    public void duplicateNeedsSameUrlAndName() {
        assertTrue(DownloadLogic.isDuplicate("https://a/f.zip", "F.zip",
                "https://a/f.zip", "f.zip"));
        assertFalse(DownloadLogic.isDuplicate("https://a/f.zip", "f.zip",
                "https://a/f.zip", "other.zip"));
        assertFalse(DownloadLogic.isDuplicate("https://a/f.zip", "f.zip",
                "https://b/f.zip", "f.zip"));
        assertEquals(DownloadLogic.DuplicateKind.ACTIVE,
                DownloadLogic.duplicateKind(DownloadLogic.STATUS_RUNNING));
        assertEquals(DownloadLogic.DuplicateKind.PAUSED,
                DownloadLogic.duplicateKind(DownloadLogic.STATUS_PAUSED));
        assertEquals(DownloadLogic.DuplicateKind.COMPLETED,
                DownloadLogic.duplicateKind(DownloadLogic.STATUS_COMPLETED));
        assertEquals(DownloadLogic.DuplicateKind.FAILED,
                DownloadLogic.duplicateKind(DownloadLogic.STATUS_FAILED));
    }

    // ---- Storage check ----

    @Test
    public void storageCheckUsesRemainingPlusMargin() {
        long mb = 1024L * 1024;
        // 100 MB file, 90 MB already on disk, single stream: ~10 MB + headroom.
        assertTrue(DownloadLogic.storageOk(20 * mb, 200 * mb,
                100 * mb, 90 * mb, false, 8 * mb));
        assertFalse(DownloadLogic.storageOk(10 * mb, 200 * mb,
                100 * mb, 90 * mb, false, 8 * mb));
        // Multi-part also needs the merged copy on the work volume.
        assertFalse(DownloadLogic.storageOk(50 * mb, 200 * mb,
                100 * mb, 90 * mb, true, 8 * mb));
        // Target volume needs the full file.
        assertFalse(DownloadLogic.storageOk(500 * mb, 50 * mb,
                100 * mb, 0, false, 8 * mb));
        // Unmeasurable volumes never block.
        assertTrue(DownloadLogic.storageOk(-1, -1, 100 * mb, 0, true, 8 * mb));
    }

    // ---- Checksums / offsets ----

    @Test
    public void sha256AndContentMd5() {
        byte[] abc = "abc".getBytes(StandardCharsets.UTF_8);
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                DownloadLogic.sha256Hex(abc));
        String md5 = DownloadLogic.md5Base64(abc);
        assertEquals("kAFQmDzST7DWlj99KOF/cg==", md5);
        assertTrue(DownloadLogic.contentMd5Matches(md5, md5));
        assertFalse(DownloadLogic.contentMd5Matches(
                DownloadLogic.md5Base64("xyz".getBytes(StandardCharsets.UTF_8)), md5));
        // Missing/malformed server value cannot prove corruption.
        assertTrue(DownloadLogic.contentMd5Matches(null, md5));
        assertTrue(DownloadLogic.contentMd5Matches("not-base64!!", md5));
        assertEquals("aGVsbG8=", DownloadLogic.base64Encode(
                "hello".getBytes(StandardCharsets.UTF_8)));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),
                DownloadLogic.base64Decode("aGVsbG8="));
    }

    @Test
    public void partOffsetsRoundTrip() {
        assertEquals("1024,2048,0",
                DownloadLogic.encodeOffsets(new long[]{1024, 2048, 0}));
        assertArrayEquals(new long[]{1024, 2048, 0},
                DownloadLogic.decodeOffsets("1024,2048,0"));
        assertArrayEquals(new long[0], DownloadLogic.decodeOffsets(""));
        assertArrayEquals(new long[]{5, 0}, DownloadLogic.decodeOffsets("5,bad"));
    }
}
