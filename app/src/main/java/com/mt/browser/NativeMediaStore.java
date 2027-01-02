package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Bounded, memory-only, per-tab store for NativeMediaCapture.
 *
 * <p>Playable items are deduplicated by their canonical key (volatile query
 * params such as tokens/signatures do not split one video), while the latest
 * FULL URL — including every signed parameter — is kept for playback/copy.
 * Segments are never stored as cards: they are counted per stream directory
 * and format, with only a bounded number of distinct stream aggregates and
 * segment URLs retained.
 */
final class NativeMediaStore {

    static final int MAX_PLAYABLE = 120;
    static final int MAX_SEGMENT_AGGREGATES = 32;
    static final int MAX_SEGMENT_SAMPLES = 8;
    static final int MAX_SEEN_SEGMENTS = 1024;

    static final class SegmentAggregate {
        @NonNull final String streamKey;
        @NonNull final String format;
        int count;
        long firstSeenMillis;
        long lastSeenMillis;
        final List<String> sampleUrls = new ArrayList<>();

        SegmentAggregate(@NonNull String streamKey, @NonNull String format,
                         long timeMillis) {
            this.streamKey = streamKey;
            this.format = format;
            this.firstSeenMillis = timeMillis;
            this.lastSeenMillis = timeMillis;
        }

        @NonNull
        SegmentAggregate copy() {
            SegmentAggregate out = new SegmentAggregate(streamKey, format,
                    firstSeenMillis);
            out.count = count;
            out.lastSeenMillis = lastSeenMillis;
            out.sampleUrls.addAll(sampleUrls);
            return out;
        }

        @Nullable
        String sampleUrl() {
            return sampleUrls.isEmpty() ? null : sampleUrls.get(0);
        }
    }

    private final Object lock = new Object();
    /** canonical key -> latest native item. Insertion order, oldest evicted first. */
    private final LinkedHashMap<String, NativeMediaItem> playable =
            new LinkedHashMap<>();
    /** streamKey|format -> bounded aggregate. */
    private final LinkedHashMap<String, SegmentAggregate> segments =
            new LinkedHashMap<>();
    /** canonical keys of segments already counted (bounded set). */
    private final LinkedHashSet<String> seenSegments = new LinkedHashSet<>();

    /**
     * Adds one classified item. Returns the stored/updated item when the
     * store changed (new playable URL/headers or a newly counted segment),
     * or null for an exact duplicate.
     */
    @Nullable
    NativeMediaItem add(@NonNull NativeMediaItem item) {
        synchronized (lock) {
            if (item.segment) {
                return addSegmentLocked(item);
            }
            NativeMediaItem existing = playable.get(item.canonicalKey);
            if (existing != null) {
                boolean sameUrl = existing.url.equals(item.url);
                boolean sameHeaders = existing.headers.equals(item.headers)
                        && String.valueOf(existing.capturedHeaders)
                        .equals(String.valueOf(item.capturedHeaders))
                        && existing.method.equals(item.method);
                if (sameUrl && sameHeaders) {
                    return null;
                }
                NativeMediaItem merged = existing.mergeWith(item);
                playable.remove(item.canonicalKey);
                playable.put(item.canonicalKey, merged);
                return merged;
            }
            while (playable.size() >= MAX_PLAYABLE) {
                Iterator<String> it = playable.keySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
            playable.put(item.canonicalKey, item);
            return item;
        }
    }

    @Nullable
    private NativeMediaItem addSegmentLocked(@NonNull NativeMediaItem item) {
        if (seenSegments.contains(item.canonicalKey)) {
            SegmentAggregate agg = segments.get(segmentMapKey(item));
            if (agg != null) {
                agg.lastSeenMillis = Math.max(agg.lastSeenMillis,
                        item.timestampMillis);
            }
            return null;
        }
        while (seenSegments.size() >= MAX_SEEN_SEGMENTS) {
            Iterator<String> it = seenSegments.iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
        seenSegments.add(item.canonicalKey);
        String mapKey = segmentMapKey(item);
        SegmentAggregate agg = segments.get(mapKey);
        if (agg == null) {
            while (segments.size() >= MAX_SEGMENT_AGGREGATES) {
                Iterator<String> it = segments.keySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
            agg = new SegmentAggregate(item.streamKey, item.format,
                    item.timestampMillis);
            segments.put(mapKey, agg);
        }
        agg.count++;
        agg.lastSeenMillis = Math.max(agg.lastSeenMillis, item.timestampMillis);
        if (agg.sampleUrls.size() < MAX_SEGMENT_SAMPLES
                && !agg.sampleUrls.contains(item.url)) {
            agg.sampleUrls.add(item.url);
        }
        return item;
    }

    private static String segmentMapKey(@NonNull NativeMediaItem item) {
        return item.streamKey + "|" + item.format;
    }

    @NonNull
    List<NativeMediaItem> snapshotPlayable() {
        synchronized (lock) {
            List<NativeMediaItem> out = new ArrayList<>(playable.values());
            Collections.reverse(out);
            return out;
        }
    }

    @NonNull
    List<SegmentAggregate> snapshotSegments() {
        synchronized (lock) {
            List<SegmentAggregate> out = new ArrayList<>();
            for (SegmentAggregate agg : segments.values()) {
                out.add(agg.copy());
            }
            return out;
        }
    }

    @Nullable
    NativeMediaItem find(@Nullable String url) {
        if (url == null) {
            return null;
        }
        synchronized (lock) {
            return playable.get(NativeMediaClassifier.canonicalKey(url));
        }
    }

    int playableCount() {
        synchronized (lock) {
            return playable.size();
        }
    }

    int segmentCount(@NonNull String format) {
        int total = 0;
        synchronized (lock) {
            for (SegmentAggregate agg : segments.values()) {
                if (format.equals(agg.format)) {
                    total += agg.count;
                }
            }
        }
        return total;
    }

    void clear() {
        synchronized (lock) {
            playable.clear();
            segments.clear();
            seenSegments.clear();
        }
    }
}
