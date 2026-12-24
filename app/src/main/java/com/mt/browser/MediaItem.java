package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A single media resource (HLS / DASH / MP4) detected in the current page. */
public final class MediaItem {

    public static final String TYPE_HLS = "HLS";
    public static final String TYPE_DASH = "DASH";
    public static final String TYPE_MP4 = "MP4";

    @NonNull
    public final String url;
    @NonNull
    public final String type;
    @NonNull
    public final String title;

    /** Headers captured from the WebView request, replayed when the item is played. */
    @NonNull
    public final Map<String, String> headers;

    /** ClearKey KIDs (lower-case hex, no dashes). Empty when not DRM-protected. */
    @NonNull
    public final List<String> kids;

    /** ClearKey key (32 lower-case hex chars), or null when not (yet) known. */
    @Nullable
    public final String clearKey;

    public MediaItem(@NonNull String url, @NonNull String type, @NonNull String title,
                     @NonNull Map<String, String> headers) {
        this(url, type, title, headers, Collections.emptyList(), null);
    }

    public MediaItem(@NonNull String url, @NonNull String type, @NonNull String title,
                     @NonNull Map<String, String> headers,
                     @NonNull List<String> kids, @Nullable String clearKey) {
        this.url = url;
        this.type = type;
        this.title = title;
        this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        this.kids = Collections.unmodifiableList(new ArrayList<>(kids));
        this.clearKey = clearKey;
    }

    public boolean hasClearKey() {
        return clearKey != null && !kids.isEmpty();
    }
}