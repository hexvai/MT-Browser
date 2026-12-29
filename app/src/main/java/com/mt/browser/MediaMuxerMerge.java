package com.mt.browser;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Merges a separate H.264 video file + AAC audio file (or remuxes a single
 * TS) into MP4/M4A with Android MediaMuxer: sample copy, no re-encode.
 * This replaces the ffmpeg merge so the ffmpeg native payload (~35 MB)
 * does not ship in the APK. Only avc1 + AAC tracks are accepted; anything
 * else throws and the caller decides (fail, or keep the original file).
 */
final class MediaMuxerMerge {

    private static final String TAG = "MediaMuxerMerge";
    private static final int BUFFER_SIZE = 1024 * 1024;

    private MediaMuxerMerge() {
    }

    /** Merges videoFile's video track + audioFile's audio track to out. */
    static void merge(@NonNull File videoFile, @NonNull File audioFile,
                      @NonNull File out) throws IOException {
        mux(new File[]{videoFile, audioFile}, out, true, true);
    }

    /** Remuxes one file (e.g. HLS TS) to MP4/M4A, keeping avc/aac tracks. */
    static void remux(@NonNull File in, @NonNull File out,
                      boolean wantVideo) throws IOException {
        mux(new File[]{in}, out, wantVideo, true);
    }

    private static void mux(@NonNull File[] inputs, @NonNull File out,
                            boolean wantVideo, boolean wantAudio)
            throws IOException {
        MediaExtractor[] extractors = new MediaExtractor[inputs.length];
        int[] srcTrack = new int[inputs.length];
        int[] dstTrack = new int[inputs.length];
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            muxer = new MediaMuxer(out.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean haveVideo = false;
            boolean haveAudio = false;
            for (int i = 0; i < inputs.length; i++) {
                extractors[i] = new MediaExtractor();
                extractors[i].setDataSource(inputs[i].getAbsolutePath());
                srcTrack[i] = -1;
                for (int t = 0; t < extractors[i].getTrackCount(); t++) {
                    MediaFormat format = extractors[i].getTrackFormat(t);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime == null) {
                        continue;
                    }
                    boolean isVideo = mime.startsWith("video/");
                    boolean isAudio = mime.startsWith("audio/");
                    // MediaMuxer MP4 accepts avc + AAC (and a few others we
                    // deliberately do not offer in the quality list).
                    boolean ok = (isVideo && wantVideo && !haveVideo
                            && MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime))
                            || (isAudio && wantAudio && !haveAudio
                            && MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime));
                    if (!ok) {
                        continue;
                    }
                    extractors[i].selectTrack(t);
                    srcTrack[i] = t;
                    dstTrack[i] = muxer.addTrack(format);
                    if (isVideo) {
                        haveVideo = true;
                        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                            muxer.setOrientationHint(
                                    format.getInteger(MediaFormat.KEY_ROTATION));
                        }
                    } else {
                        haveAudio = true;
                    }
                    break;
                }
                if (srcTrack[i] < 0) {
                    throw new IOException("No mergeable track in "
                            + inputs[i].getName());
                }
            }
            if (wantVideo && !haveVideo) {
                throw new IOException("No H.264 video track to merge");
            }
            if (wantAudio && !haveAudio) {
                throw new IOException("No AAC audio track to merge");
            }
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean[] done = new boolean[inputs.length];
            int remaining = inputs.length;
            while (remaining > 0) {
                // Write whichever track's next sample is earliest.
                int pick = -1;
                long pickTime = Long.MAX_VALUE;
                for (int i = 0; i < inputs.length; i++) {
                    if (done[i]) {
                        continue;
                    }
                    long time = extractors[i].getSampleTime();
                    if (time < 0) {
                        done[i] = true;
                        remaining--;
                    } else if (time < pickTime) {
                        pickTime = time;
                        pick = i;
                    }
                }
                if (pick < 0) {
                    break;
                }
                buffer.clear();
                int size = extractors[pick].readSampleData(buffer, 0);
                if (size < 0) {
                    done[pick] = true;
                    remaining--;
                    continue;
                }
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = Math.max(0, pickTime);
                int flags = extractors[pick].getSampleFlags();
                info.flags = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                muxer.writeSampleData(dstTrack[pick], buffer, info);
                extractors[pick].advance();
            }
        } finally {
            for (MediaExtractor extractor : extractors) {
                if (extractor != null) {
                    extractor.release();
                }
            }
            if (muxer != null) {
                try {
                    if (started) {
                        muxer.stop();
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "muxer stop failed", e);
                }
                muxer.release();
            }
        }
    }

    /** Deletes a temp file, ignoring failures. */
    static void deleteQuietly(@Nullable File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }
}
