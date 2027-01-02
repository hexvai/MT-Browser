package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.app.DownloadManager;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import java.util.LinkedHashMap;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Extracted from BrowserController (behavior-preserving split). */
final class MediaSheetController {
    private final MainActivity host;
    private final BrowserController browser;

    MediaSheetController(MainActivity host, BrowserController browser) {
        this.host = host;
        this.browser = browser;
        this.downloadStarter = new DownloadStarter(host, this);
    }

    private static final String ROW_TYPE_KEY = "KEY";

    // Pending download while the storage permission is being requested (API <= 28).
    String pendingUrl;
    String pendingUserAgent;
    String pendingContentDisposition;
    String pendingMimeType;
    String pendingReferer;
    /** Cookie captured from an isolated private tab before its storage permission flow. */
    String pendingDownloadCookie;
    /** False for isolated private tabs: never look up default-profile cookies for them. */
    boolean pendingDownloadAllowGlobalCookie = true;
    // Media download waiting for the legacy storage permission (API <= 28).
    MediaItem pendingMediaDownload;
    // Media cards currently visible in the detector dialog, keyed by original media URL.
    private final Map<String, MediaDownloadRow> mediaDownloadRows = new LinkedHashMap<>();
    private final FastDownloadManager.Listener mediaDownloadListener =
            this::onFastDownloadsChanged;

    /** Registers for in-app media download progress; called from the activity's onCreate. */
    void attachMediaDownloads() {
        FastDownloadManager.get(host).addListener(mediaDownloadListener);
    }

    /** Removes the download listener and clears card state; called from onDestroy. */
    void detachMediaDownloads() {
        FastDownloadManager.get(host).removeListener(mediaDownloadListener);
        mediaDownloadRows.clear();
    }

    /** Live UI state for one media card's download button while its dialog is open. */
    private static final class MediaDownloadRow {
        String itemUrl;
        final ImageButton button;
        final TextView urlView;
        final String originalUrlText;
        String taskId;
        boolean terminalShown;

        MediaDownloadRow(String itemUrl, ImageButton button, TextView urlView,
                         String originalUrlText) {
            this.itemUrl = itemUrl;
            this.button = button;
            this.urlView = urlView;
            this.originalUrlText = originalUrlText;
        }
    }

    void showMediaListDialog() {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.sniffer == null) {
            return;
        }
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        final boolean[] alive = {true};
        View content = buildMediaView(dialog, dialog::dismiss, () -> {
            dialog.dismiss();
            showMediaListDialog();
        }, alive);
        if (content == null) {
            Toast.makeText(host, R.string.media_none, Toast.LENGTH_SHORT).show();
            return;
        }
        dialog.setOnDismissListener(d -> {
            alive[0] = false;
            mediaDownloadRows.clear();
        });
        dialog.setContentView(content);
        dialog.show();
    }

    /**
     * The captured-media list as a reusable view: used by the media sheet
     * dialog (floating button / menu) and embedded in the DevTools Media
     * tab. Same grouping, ClearKey cards and play/download/copy actions.
     * Returns null when nothing is captured. {@code alive[0]} must be set
     * false when the host surface goes away (stops the refresh poll).
     */
    @Nullable
    View buildMediaView(@Nullable android.app.Dialog dialog,
                        @NonNull Runnable close,
                        @NonNull Runnable refresh,
                        @NonNull boolean[] alive) {
        Tab tab = host.getActiveTab();
        if (tab == null || tab.sniffer == null) {
            return null;
        }
        final MediaSniffer sniffer = tab.sniffer;
        final MediaRepository repo = tab.mediaRepository;
        if (repo != null) {
            repo.syncExisting();
        }
        final List<MediaItem> items = sniffer.getItems();
        final List<MediaSniffer.ClearKeyEntry> keys = sniffer.getClearKeyEntries();
        final List<MediaSniffer.ClearKeyEntry> usableKeys = completeKeys(keys);
        final List<MediaRepository.Entry> repoExtras = repo == null
                ? new ArrayList<>() : repo.extraEntries();
        final List<MediaRepository.SegmentInfo> repoSegments = repo == null
                ? new ArrayList<>() : repo.segmentAggregatesSnapshot();
        if (items.isEmpty() && usableKeys.isEmpty()
                && repoExtras.isEmpty() && repoSegments.isEmpty()) {
            return null;
        }

        // One row per captured video: quality versions of the same video are
        // grouped by union-find over path keys, master/variant relationships,
        // HLS content fingerprints and MP4 size+filename (see MediaDedupe).
        final List<List<MediaItem>> grouped = sniffer.groupedItems();

        View content = host.getLayoutInflater().inflate(R.layout.dialog_media_list, null);
        LinearLayout mediaList = content.findViewById(R.id.mediaList);
        TextView titleView = content.findViewById(R.id.dialogTitle);
        TextView clearAllBtn = content.findViewById(R.id.btnClearAll);

        // Matched ClearKeys live inside their MPD card and are not double-counted.
        // Order: playing first, then masters, then larger files; junk
        // (tiny MP4 / short HLS) goes to a collapsed Others section. Sorted
        // once at open from cached metadata (eager parsing means most facts
        // are already known); late metadata refreshes the meta line only, so
        // cards never jump around under the user's finger.
        List<List<MediaItem>> groupList = new ArrayList<>(grouped);
        groupList.sort((a, b) -> MediaDedupe.compareRank(
                groupPlaying(a, sniffer), groupMaster(a, sniffer),
                groupSize(a, sniffer), groupJunk(a, sniffer),
                groupPlaying(b, sniffer), groupMaster(b, sniffer),
                groupSize(b, sniffer), groupJunk(b, sniffer)));
        final List<Boolean> groupIsJunk = new ArrayList<>();
        int junkCount = 0;
        for (List<MediaItem> versions : groupList) {
            boolean junk = groupJunk(versions, sniffer);
            groupIsJunk.add(junk);
            if (junk) {
                junkCount++;
            }
        }
        final int othersCount = junkCount;
        List<ClearKeyMatcher.GroupInfo> groupInfos = new ArrayList<>();
        for (List<MediaItem> versions : groupList) {
            ClearKeyMatcher.GroupInfo info = new ClearKeyMatcher.GroupInfo();
            for (MediaItem version : versions) {
                info.urls.add(version.url);
                info.kids.addAll(version.kids);
            }
            groupInfos.add(info);
        }
        List<ClearKeyMatcher.KeyInfo> keyInfos = new ArrayList<>();
        for (MediaSniffer.ClearKeyEntry key : usableKeys) {
            keyInfos.add(new ClearKeyMatcher.KeyInfo(key.kid, key.key, key.mpd));
        }
        ClearKeyMatcher.Result keyMatch = ClearKeyMatcher.match(groupInfos, keyInfos);
        titleView.setText(host.getString(R.string.media_title,
                groupList.size() + keyMatch.unmatched.size()
                        + repoExtras.size() + repoSegments.size()));

        clearAllBtn.setOnClickListener(v -> {
            sniffer.reset();
            if (repo != null) {
                repo.clear();
            }
            tab.mediaCount = 0;
            close.run();
            host.updateMediaButton(0);
        });

        mediaDownloadRows.clear();
        final boolean[] sheetOpen = alive;

        // Only unmatched ClearKeys get their own row.
        for (ClearKeyMatcher.KeyInfo key : keyMatch.unmatched) {
            View itemView = host.getLayoutInflater().inflate(R.layout.item_media, mediaList, false);
            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView mediaMeta = itemView.findViewById(R.id.mediaMeta);
            itemView.findViewById(R.id.mediaDownloadBtn).setVisibility(View.GONE);
            itemView.findViewById(R.id.mediaPlayBtn).setVisibility(View.GONE);
            mediaType.setText(ROW_TYPE_KEY);
            mediaTitle.setText(key.kid + ":" + key.key);
            mediaTitle.setTypeface(android.graphics.Typeface.MONOSPACE);
            mediaTitle.setTextIsSelectable(true);
            String payload = key.line();
            mediaUrl.setText(key.mpd == null || key.mpd.isEmpty()
                    ? payload : key.mpd);
            mediaMeta.setVisibility(View.GONE);
            itemView.findViewById(R.id.mediaCopyBtn)
                    .setOnClickListener(v -> host.copyToClipboard(payload));
            itemView.setOnClickListener(v -> host.copyToClipboard(payload));
            itemView.setOnLongClickListener(v -> {
                host.copyToClipboard(payload);
                return true;
            });
            mediaList.addView(itemView);
        }

        LinearLayout othersContainer = null;
        for (int groupIndex = 0; groupIndex < groupList.size(); groupIndex++) {
            final List<MediaItem> versions = groupList.get(groupIndex);
            final boolean junkGroup = groupIsJunk.get(groupIndex);
            if (junkGroup && othersContainer == null) {
                // Collapsed Others section: junk is demoted, never deleted.
                TextView othersHeader = new TextView(host);
                othersHeader.setText(host.getString(
                        R.string.media_others, othersCount) + "  \u25B8");
                othersHeader.setTextSize(14);
                othersHeader.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                othersHeader.setTextColor(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurfaceVariant));
                othersHeader.setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(6));
                othersHeader.setMinHeight(host.dp(48));
                othersHeader.setGravity(Gravity.CENTER_VERTICAL);
                othersContainer = new LinearLayout(host);
                othersContainer.setOrientation(LinearLayout.VERTICAL);
                othersContainer.setVisibility(View.GONE);
                final LinearLayout containerRef = othersContainer;
                othersHeader.setOnClickListener(v -> {
                    boolean show = containerRef.getVisibility() != View.VISIBLE;
                    containerRef.setVisibility(show ? View.VISIBLE : View.GONE);
                    othersHeader.setText(host.getString(
                            R.string.media_others, othersCount)
                            + (show ? "  \u25BE" : "  \u25B8"));
                });
                mediaList.addView(othersHeader);
                mediaList.addView(othersContainer);
            }
            final LinearLayout cardParent =
                    junkGroup && othersContainer != null ? othersContainer : mediaList;
            View itemView = host.getLayoutInflater().inflate(R.layout.item_media, mediaList, false);
            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView mediaMeta = itemView.findViewById(R.id.mediaMeta);
            TextView drmIndicator = itemView.findViewById(R.id.mediaDrmIndicator);
            ImageButton downloadBtn = itemView.findViewById(R.id.mediaDownloadBtn);
            ImageButton playBtn = itemView.findViewById(R.id.mediaPlayBtn);
            ImageButton copyBtn = itemView.findViewById(R.id.mediaCopyBtn);

            final MediaItem[] defaultItem = {pickDefaultVersion(versions, sniffer)};
            mediaType.setText(defaultItem[0].type);
            mediaTitle.setText(mediaName(defaultItem[0].url));
            mediaUrl.setText(shortUrl(InspectorTools.maskUrlForList(defaultItem[0].url)));
            boolean hasClearKey = false;
            for (MediaItem v : versions) {
                hasClearKey |= v.hasClearKey();
            }
            drmIndicator.setVisibility(hasClearKey ? View.VISIBLE : View.GONE);

            final MediaDownloadRow downloadRow = new MediaDownloadRow(
                    defaultItem[0].url, downloadBtn, mediaUrl,
                    mediaUrl.getText().toString());
            Runnable refreshMeta = () -> {
                defaultItem[0] = pickDefaultVersion(versions, sniffer);
                mediaType.setText(defaultItem[0].type);
                String meta = groupMetaLine(versions, sniffer);
                if (repo != null) {
                    String source = repo.sourceLabelForUrls(versions);
                    if (!source.isEmpty()) {
                        meta = source + " \u00B7 " + meta;
                    }
                    String seg = repo.segmentSummaryForVersions(versions);
                    if (!seg.isEmpty()) {
                        meta = meta + " \u00B7 " + seg;
                    }
                }
                mediaMeta.setText(meta);
                mediaMeta.setVisibility(View.VISIBLE);
            };
            refreshMeta.run();
            for (MediaItem version : versions) {
                sniffer.requestMeta(version, meta -> {
                    if (sheetOpen[0]) {
                        refreshMeta.run();
                    }
                });
            }

            // Reflect a download already running for any version when reopening.
            for (MediaItem version : versions) {
                FastDownloadManager.Task active = findActiveMediaTask(version.url);
                if (active != null) {
                    downloadRow.itemUrl = version.url;
                    downloadRow.taskId = active.id;
                    mediaDownloadRows.put(version.url, downloadRow);
                    applyMediaTaskState(downloadRow, active);
                    break;
                }
            }

            downloadBtn.setOnClickListener(v -> {
                java.util.function.Consumer<MediaItem> start = chosen -> {
                    downloadRow.itemUrl = chosen.url;
                    downloadRow.taskId = null;
                    downloadRow.terminalShown = false;
                    mediaDownloadRows.put(chosen.url, downloadRow);
                    if (host.permissionManager.needsLegacyStoragePermission()) {
                        pendingMediaDownload = chosen;
                        host.permissionManager.requestLegacyStoragePermission();
                        return;
                    }
                    startMediaDownload(chosen, downloadRow);
                };
                List<MediaItem> choosable = chooserVersions(versions, sniffer);
                if (choosable.size() > 1) {
                    showVersionChooser(choosable, sniffer, start);
                } else {
                    start.accept(defaultItem[0]);
                }
            });
            playBtn.setOnClickListener(v -> playMedia(defaultItem[0], dialog));
            copyBtn.setOnClickListener(v -> {
                List<MediaItem> choosable = chooserVersions(versions, sniffer);
                if (choosable.size() > 1) {
                    showVersionChooser(choosable, sniffer,
                            chosen -> host.copyToClipboard(chosen.url));
                } else {
                    host.copyToClipboard(defaultItem[0].url);
                }
            });
            itemView.setOnClickListener(v -> playMedia(defaultItem[0], dialog));
            itemView.setOnLongClickListener(v -> {
                List<MediaItem> choosable = chooserVersions(versions, sniffer);
                if (choosable.size() > 1) {
                    showVersionChooser(choosable, sniffer,
                            chosen -> host.copyToClipboard(chosen.url));
                } else {
                    host.copyToClipboard(defaultItem[0].url);
                }
                return true;
            });
            List<ClearKeyMatcher.KeyInfo> matchedKeys = keyMatch.byGroup.get(groupIndex);
            if (matchedKeys != null && !matchedKeys.isEmpty()) {
                LinearLayout keySection = itemView.findViewById(R.id.mediaKeySection);
                keySection.setVisibility(View.VISIBLE);
                String mpdUrl = defaultItem[0].url;
                for (ClearKeyMatcher.KeyInfo key : matchedKeys) {
                    if (key.mpd != null && !key.mpd.isEmpty()) {
                        mpdUrl = key.mpd;
                        break;
                    }
                }
                final String cardUrl = mpdUrl;
                TextView urlLine = new TextView(host);
                urlLine.setText(InspectorTools.maskUrlForList(cardUrl));
                urlLine.setSingleLine(true);
                urlLine.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                urlLine.setTextSize(11.5f);
                urlLine.setTextIsSelectable(true);
                urlLine.setTextColor(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurfaceVariant));
                keySection.addView(urlLine);
                for (ClearKeyMatcher.KeyInfo key : matchedKeys) {
                    TextView keyLine = new TextView(host);
                    keyLine.setText(key.line());
                    keyLine.setTypeface(android.graphics.Typeface.MONOSPACE);
                    keyLine.setTextSize(11.5f);
                    keyLine.setLineSpacing(0f, 1.15f);
                    keyLine.setTextIsSelectable(true);
                    keyLine.setPadding(0, host.dp(2), 0, host.dp(2));
                    keyLine.setTextColor(host.resolveThemeColor(
                            com.google.android.material.R.attr.colorOnSurface));
                    keySection.addView(keyLine);
                }
                LinearLayout buttons = new LinearLayout(host);
                buttons.setOrientation(LinearLayout.HORIZONTAL);
                String keyLines = ClearKeyMatcher.keyLines(matchedKeys);
                buttons.addView(copyButton(R.string.copy_url,
                        v -> host.copyToClipboard(cardUrl)));
                buttons.addView(copyButton(R.string.copy_key,
                        v -> host.copyToClipboard(keyLines)));
                buttons.addView(copyButton(R.string.copy_both,
                        v -> host.copyToClipboard(cardUrl + "\n" + keyLines)));
                keySection.addView(buttons);
                drmIndicator.setVisibility(View.VISIBLE);
            }
            cardParent.addView(itemView);
        }

        if (repo != null) {
            appendRepositoryExtras(mediaList, repo, repoExtras, dialog, sheetOpen);
            appendRepositorySegments(mediaList, repo, repoSegments);
        }

        // Refresh if a ClearKey arrives, an .mpd is detected, or background
        // MPD parsing prunes segment items while the surface is open, or a
        // Native/Proxy metadata item/segment count changes (coalesced poll).
        final String keySignature = keySignature(keys)
                + "#" + sniffer.dashDisplayVersion();
        final int repoVersion = repo == null ? -1 : repo.version();
        final android.os.Handler pollHandler =
                new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (!sheetOpen[0]) {
                    return;
                }
                if (!(keySignature(sniffer.getClearKeyEntries())
                        + "#" + sniffer.dashDisplayVersion()).equals(keySignature)
                        || (repo != null && repo.version() != repoVersion)) {
                    refresh.run();
                    return;
                }
                pollHandler.postDelayed(this, 1500L);
            }
        };
        pollHandler.postDelayed(poll, 1500L);
        return content;
    }

    /** Appends playable Native/Proxy entries not already represented by a sniffer group. */
    private void appendRepositoryExtras(@NonNull LinearLayout parent,
                                        @NonNull MediaRepository repo,
                                        @NonNull List<MediaRepository.Entry> extras,
                                        @Nullable android.app.Dialog dialog,
                                        @NonNull boolean[] sheetOpen) {
        for (MediaRepository.Entry entry : extras) {
            final MediaItem media = MediaRepository.toMediaItem(entry);
            if (media == null) {
                continue;
            }
            View itemView = host.getLayoutInflater().inflate(
                    R.layout.item_media, parent, false);
            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView mediaMeta = itemView.findViewById(R.id.mediaMeta);
            TextView drmIndicator = itemView.findViewById(R.id.mediaDrmIndicator);
            ImageButton downloadBtn = itemView.findViewById(R.id.mediaDownloadBtn);
            ImageButton playBtn = itemView.findViewById(R.id.mediaPlayBtn);
            ImageButton copyBtn = itemView.findViewById(R.id.mediaCopyBtn);

            mediaType.setText(MediaRepository.shortTypeLabel(entry.type));
            mediaTitle.setText(mediaName(entry.url));
            mediaUrl.setText(shortUrl(InspectorTools.maskUrlForList(entry.url)));
            String source = repo.sourceLabelForEntry(entry);
            String details = MediaRepository.metadataLine(entry);
            StringBuilder meta = new StringBuilder();
            if (source != null && !source.isEmpty()) {
                meta.append(source);
            }
            if (details != null && !details.isEmpty()) {
                if (meta.length() > 0) meta.append(" \u00B7 ");
                meta.append(details);
            }
            mediaMeta.setText(meta.toString());
            mediaMeta.setVisibility(View.VISIBLE);
            drmIndicator.setVisibility(View.GONE);

            final MediaDownloadRow downloadRow = new MediaDownloadRow(
                    media.url, downloadBtn, mediaUrl, mediaUrl.getText().toString());
            FastDownloadManager.Task active = findActiveMediaTask(media.url);
            if (active != null) {
                downloadRow.itemUrl = media.url;
                downloadRow.taskId = active.id;
                mediaDownloadRows.put(media.url, downloadRow);
                applyMediaTaskState(downloadRow, active);
            }
            downloadBtn.setOnClickListener(v -> {
                downloadRow.itemUrl = media.url;
                downloadRow.taskId = null;
                downloadRow.terminalShown = false;
                mediaDownloadRows.put(media.url, downloadRow);
                if (host.permissionManager.needsLegacyStoragePermission()) {
                    pendingMediaDownload = media;
                    host.permissionManager.requestLegacyStoragePermission();
                    return;
                }
                startMediaDownload(media, downloadRow);
            });
            playBtn.setOnClickListener(v -> playMedia(media, dialog));
            copyBtn.setOnClickListener(v -> host.copyToClipboard(media.url));
            itemView.setOnClickListener(v -> playMedia(media, dialog));
            itemView.setOnLongClickListener(v -> {
                host.copyToClipboard(media.url);
                return true;
            });
            parent.addView(itemView);
        }
    }

    /** Bounded segment summary cards: counts per stream, never one card per segment. */
    private void appendRepositorySegments(@NonNull LinearLayout parent,
                                          @NonNull MediaRepository repo,
                                          @NonNull List<MediaRepository.SegmentInfo> segments) {
        for (final MediaRepository.SegmentInfo info : segments) {
            final boolean ts = NativeMediaClassifier.FORMAT_TS_SEGMENT.equals(info.format);
            View itemView = host.getLayoutInflater().inflate(
                    R.layout.item_media, parent, false);
            TextView mediaType = itemView.findViewById(R.id.mediaType);
            TextView mediaTitle = itemView.findViewById(android.R.id.text1);
            TextView mediaUrl = itemView.findViewById(android.R.id.text2);
            TextView mediaMeta = itemView.findViewById(R.id.mediaMeta);
            TextView drmIndicator = itemView.findViewById(R.id.mediaDrmIndicator);
            ImageButton downloadBtn = itemView.findViewById(R.id.mediaDownloadBtn);
            ImageButton playBtn = itemView.findViewById(R.id.mediaPlayBtn);
            ImageButton copyBtn = itemView.findViewById(R.id.mediaCopyBtn);

            mediaType.setText(ts ? "TS" : "M4S");
            String countLabel = host.getString(ts
                    ? R.string.media_segment_ts : R.string.media_segment_m4s,
                    info.count);
            mediaTitle.setText(countLabel);
            mediaUrl.setText(shortUrl(InspectorTools.maskUrlForList(info.streamKey)));
            String source = MediaRepository.labelForMask(info.sourceMask);
            StringBuilder meta = new StringBuilder();
            if (!source.isEmpty()) meta.append(source).append(" \u00B7 ");
            meta.append(ts ? "TS Segment" : "DASH Segment")
                    .append(" \u00B7 ").append(countLabel);
            final String sample = info.sampleUrl();
            if (sample != null && !sample.isEmpty()) {
                meta.append(" \u00B7 sample: ")
                        .append(shortUrl(InspectorTools.maskUrlForList(sample)));
            }
            mediaMeta.setText(meta.toString());
            mediaMeta.setVisibility(View.VISIBLE);
            drmIndicator.setVisibility(View.GONE);
            playBtn.setVisibility(View.GONE);
            downloadBtn.setVisibility(View.GONE);
            copyBtn.setOnClickListener(v -> host.copyToClipboard(
                    sample != null && !sample.isEmpty() ? sample : info.streamKey));
            itemView.setOnClickListener(v -> host.copyToClipboard(
                    sample != null && !sample.isEmpty() ? sample : info.streamKey));
            itemView.setOnLongClickListener(v -> {
                host.copyToClipboard(
                        sample != null && !sample.isEmpty() ? sample : info.streamKey);
                return true;
            });
            parent.addView(itemView);
        }
    }

    private android.widget.Button copyButton(int labelRes, View.OnClickListener click) {
        android.widget.Button button = new android.widget.Button(host, null,
                android.R.attr.borderlessButtonStyle);
        button.setText(labelRes);
        button.setAllCaps(false);
        button.setMinHeight(host.dp(48));
        button.setOnClickListener(click);
        return button;
    }

    private static List<MediaSniffer.ClearKeyEntry> completeKeys(
            List<MediaSniffer.ClearKeyEntry> keys) {
        List<MediaSniffer.ClearKeyEntry> out = new ArrayList<>();
        for (MediaSniffer.ClearKeyEntry key : keys) {
            if (key != null && !key.key.isEmpty()) {
                out.add(key);
            }
        }
        return out;
    }

    private static String keySignature(List<MediaSniffer.ClearKeyEntry> keys) {
        StringBuilder out = new StringBuilder();
        for (MediaSniffer.ClearKeyEntry key : keys) {
            if (key.key.isEmpty()) {
                continue;
            }
            out.append(key.kid).append(':').append(key.key).append(';');
        }
        return out.toString();
    }

    /** Master playlist first (player adapts), else the highest known quality. */
    @NonNull
    static MediaItem pickDefaultVersion(@NonNull List<MediaItem> versions,
                                        @NonNull MediaSniffer sniffer) {
        MediaItem best = versions.get(0);
        int bestScore = -1;
        for (MediaItem item : versions) {
            int score = qualityRank(sniffer.cachedMeta(item));
            String path = item.url.toLowerCase(Locale.ROOT);
            boolean master = (MediaItem.TYPE_HLS.equals(item.type)
                    || MediaItem.TYPE_DASH.equals(item.type))
                    && (path.contains("master") || path.contains("playlist")
                    || path.contains("manifest")
                    || sniffer.cachedMeta(item).variantCount > 1);
            if (master) {
                score += 100000;
            }
            if (sniffer.isExpired(item)) {
                // A fresh-token duplicate of the same video replaces the
                // expired URL as the group's representative.
                score -= 200000;
            }
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    static int qualityRank(@NonNull MediaMeta meta) {
        int rank = 0;
        if (meta.quality != null) {
            String q = meta.quality.toLowerCase(Locale.ROOT);
            if (q.contains("8k")) {
                rank = 4320;
            } else if (q.contains("4k")) {
                rank = 2160;
            } else {
                java.util.regex.Matcher m =
                        java.util.regex.Pattern.compile("(\\d{3,4})p").matcher(q);
                if (m.find()) {
                    rank = Integer.parseInt(m.group(1));
                }
            }
        }
        return rank * 1000 + (int) Math.min(999, meta.bitrateBps / 100000);
    }

    @NonNull
    String groupMetaLine(@NonNull List<MediaItem> versions,
                         @NonNull MediaSniffer sniffer) {
        String badges = groupBadges(versions, sniffer);
        if (versions.size() == 1) {
            MediaMeta meta = sniffer.cachedMeta(versions.get(0));
            String line = meta.displayLine();
            String duration = MediaMeta.formatDuration(meta.durationSec);
            if (!duration.isEmpty()) {
                line += " \u00B7 " + duration;
            }
            line += renditionSuffix(versions.get(0), sniffer);
            return badges.isEmpty() ? line : badges + " \u00B7 " + line;
        }
        List<MediaItem> sorted = sortedVersions(versions, sniffer);
        List<String> parts = new ArrayList<>();
        java.util.Set<String> seenQuality = new java.util.LinkedHashSet<>();
        java.util.Set<String> formats = new java.util.LinkedHashSet<>();
        for (MediaItem item : sorted) {
            MediaMeta meta = sniffer.cachedMeta(item);
            if (meta.quality != null) {
                seenQuality.add(meta.quality);
            }
            formats.add(meta.format);
        }
        parts.addAll(seenQuality);
        if (parts.isEmpty()) {
            parts.add(host.getString(R.string.media_versions, versions.size()));
        }
        parts.addAll(formats);
        MediaMeta defaultMeta = sniffer.cachedMeta(pickDefaultVersion(versions, sniffer));
        boolean live = groupLive(versions, sniffer);
        if (live) {
            parts.add("LIVE");
        }
        // Live window duration/estimated size are not totals: omit both.
        if (!live && defaultMeta.sizeBytes > 0) {
            parts.add((defaultMeta.sizeEstimated ? "~" : "")
                    + MediaMeta.formatSize(defaultMeta.sizeBytes));
        }
        String duration = live ? ""
                : MediaMeta.formatDuration(defaultMeta.durationSec);
        if (!duration.isEmpty()) {
            parts.add(duration);
        }
        String line = String.join(" \u00B7 ", parts)
                + renditionSuffix(pickDefaultVersion(versions, sniffer), sniffer);
        return badges.isEmpty() ? line : badges + " \u00B7 " + line;
    }

    /** "Playing" / "Expired" badge text for a group, or "". Expired shows
     *  only when every version is expired: one fresh URL clears it. */
    @NonNull
    private String groupBadges(@NonNull List<MediaItem> versions,
                               @NonNull MediaSniffer sniffer) {
        List<String> badges = new ArrayList<>();
        if (groupPlaying(versions, sniffer)) {
            badges.add("\u25B6 " + host.getString(R.string.media_playing));
        }
        boolean allExpired = !versions.isEmpty();
        for (MediaItem version : versions) {
            allExpired &= sniffer.isExpired(version);
        }
        if (allExpired) {
            badges.add(host.getString(R.string.media_expired));
        }
        return String.join(" \u00B7 ", badges);
    }

    /** " · 2 Audio · 1 I-frame" suffix from parsed master renditions. */
    @NonNull
    private String renditionSuffix(@NonNull MediaItem item,
                                   @NonNull MediaSniffer sniffer) {
        int audio = 0;
        int iframe = 0;
        for (HlsPlaylist.Rendition rendition : sniffer.renditionsFor(item)) {
            if (rendition.isAudio()) {
                audio++;
            } else {
                iframe++;
            }
        }
        StringBuilder out = new StringBuilder();
        if (audio > 0) {
            out.append(" \u00B7 ").append(audio).append(' ')
                    .append(host.getString(R.string.media_audio));
        }
        if (iframe > 0) {
            out.append(" \u00B7 ").append(host.getString(
                    R.string.media_iframe_count, iframe));
        }
        return out.toString();
    }

    // ---- group rank facts for sheet ordering (see MediaDedupe.compareRank) ----

    static boolean groupPlaying(@NonNull List<MediaItem> versions,
                                @NonNull MediaSniffer sniffer) {
        for (MediaItem version : versions) {
            if (sniffer.isPlaying(version)) {
                return true;
            }
        }
        return false;
    }

    static boolean groupMaster(@NonNull List<MediaItem> versions,
                               @NonNull MediaSniffer sniffer) {
        for (MediaItem version : versions) {
            if (sniffer.isMaster(version)) {
                return true;
            }
            String path = version.url.toLowerCase(Locale.ROOT);
            if ((MediaItem.TYPE_HLS.equals(version.type)
                    || MediaItem.TYPE_DASH.equals(version.type))
                    && (path.contains("master") || path.contains("playlist")
                    || path.contains("manifest"))) {
                return true;
            }
        }
        return false;
    }

    static boolean groupLive(@NonNull List<MediaItem> versions,
                             @NonNull MediaSniffer sniffer) {
        for (MediaItem version : versions) {
            if (sniffer.cachedMeta(version).live) {
                return true;
            }
        }
        return false;
    }

    static long groupSize(@NonNull List<MediaItem> versions,
                          @NonNull MediaSniffer sniffer) {
        long best = -1;
        for (MediaItem version : versions) {
            best = Math.max(best, sniffer.cachedMeta(version).sizeBytes);
        }
        return best;
    }

    /** Junk only on known facts: at least one version known-junk and no
     *  version known to be a real (non-junk) file. Unknown never demotes. */
    static boolean groupJunk(@NonNull List<MediaItem> versions,
                             @NonNull MediaSniffer sniffer) {
        boolean anyJunk = false;
        for (MediaItem version : versions) {
            MediaMeta meta = sniffer.cachedMeta(version);
            // Live is a known-real fact (never junk): a group with any
            // live version is not junk, whatever its window length was.
            boolean known = MediaItem.TYPE_MP4.equals(version.type)
                    ? meta.sizeBytes > 0
                    : meta.live || (MediaItem.TYPE_HLS.equals(version.type)
                            && meta.durationSec > 0);
            if (!known) {
                continue;
            }
            if (MediaDedupe.isJunk(version.type, meta.sizeBytes, meta.durationSec,
                    meta.live)) {
                anyJunk = true;
            } else {
                return false;
            }
        }
        return anyJunk;
    }

    /**
     * Versions offered in the quality chooser: captured versions, plus
     * variants parsed from the master playlist that were never captured
     * separately, plus audio renditions (labelled in the chooser). I-frame
     * playlists are counted in the meta line but not offered: they are not
     * playable standalone. Play always defaults to the master itself.
     */
    @NonNull
    List<MediaItem> chooserVersions(@NonNull List<MediaItem> versions,
                                    @NonNull MediaSniffer sniffer) {
        List<MediaItem> out = new ArrayList<>(versions);
        Set<String> seenFiles = new HashSet<>();
        for (MediaItem version : versions) {
            seenFiles.add(MediaDedupe.filenameOf(version.url));
        }
        for (MediaItem version : versions) {
            for (MediaItem variant : sniffer.masterVariantItems(version)) {
                if (seenFiles.add(MediaDedupe.filenameOf(variant.url))) {
                    out.add(variant);
                }
            }
            for (HlsPlaylist.Rendition rendition : sniffer.renditionsFor(version)) {
                if (rendition.isAudio()
                        && seenFiles.add(MediaDedupe.filenameOf(rendition.url))) {
                    out.add(new MediaItem(rendition.url, MediaItem.TYPE_HLS,
                            audioLabel(rendition), version.headers));
                }
            }
        }
        return out;
    }

    @NonNull
    private String audioLabel(@NonNull HlsPlaylist.Rendition rendition) {
        StringBuilder label = new StringBuilder(host.getString(R.string.media_audio));
        if (!rendition.name.isEmpty()) {
            label.append(" \u00B7 ").append(rendition.name);
        }
        if (!rendition.language.isEmpty()) {
            label.append(" \u00B7 ").append(rendition.language);
        }
        if (rendition.bandwidthBps > 0) {
            label.append(" \u00B7 ").append(Math.round(rendition.bandwidthBps / 1000.0))
                    .append(" kbps");
        }
        return label.toString();
    }

    @NonNull
    static List<MediaItem> sortedVersions(@NonNull List<MediaItem> versions,
                                          @NonNull MediaSniffer sniffer) {
        List<MediaItem> sorted = new ArrayList<>(versions);
        sorted.sort((a, b) -> Integer.compare(
                qualityRank(sniffer.cachedMeta(b)),
                qualityRank(sniffer.cachedMeta(a))));
        return sorted;
    }

    /** Lets the user pick which quality version Download/Copy acts on. */
    void showVersionChooser(@NonNull List<MediaItem> versions,
                            @NonNull MediaSniffer sniffer,
                            @NonNull java.util.function.Consumer<MediaItem> action) {
        List<MediaItem> sorted = sortedVersions(versions, sniffer);
        String[] labels = new String[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            MediaItem item = sorted.get(i);
            boolean audio = item.title != null && item.title.startsWith(
                    host.getString(R.string.media_audio));
            labels[i] = audio ? item.title + " \u00B7 " + mediaName(item.url)
                    : sniffer.cachedMeta(item).displayLine()
                            + " \u00B7 " + mediaName(item.url);
        }
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(host)
                .setTitle(R.string.media_choose_quality)
                .setItems(labels, (d, which) -> action.accept(sorted.get(which)))
                .show();
    }

    @Nullable
    FastDownloadManager.Task findActiveMediaTask(@NonNull String url) {
        FastDownloadManager.Task newest = null;
        for (FastDownloadManager.Task task : FastDownloadManager.get(host).getTasks()) {
            if (task.isActive() && url.equals(task.url)) {
                if (newest == null || task.createdAt > newest.createdAt) {
                    newest = task;
                }
            }
        }
        return newest;
    }

    @NonNull
    Map<String, String> buildMediaHeaders(@NonNull MediaItem item) {
        Map<String, String> merged = new LinkedHashMap<>(item.headers);
        Tab tab = host.getActiveTab();
        String itemHost = host.extractDomain(item.url);
        String pageHost = tab == null ? "" : host.extractDomain(tab.url);
        boolean sameHost = !itemHost.isEmpty() && itemHost.equals(pageHost);
        if (sameHost && tab != null && tab.url != null && !tab.url.isEmpty()
                && !merged.containsKey("Referer")) {
            // Origin only: never leak a token-bearing page URL to another host.
            Uri page = Uri.parse(tab.url);
            merged.put("Referer", page.getScheme() + "://" + page.getHost() + "/");
        }
        if (!merged.containsKey("User-Agent") && host.webView != null) {
            merged.put("User-Agent", host.webView.getSettings().getUserAgentString());
        }
        if (!merged.containsKey("Cookie") && item.url.startsWith("https://")) {
            String cookie = host.resolveCookieForUrl(tab, item.url);
            if (cookie != null && !cookie.isEmpty()) {
                merged.put("Cookie", cookie);
            }
        }
        return merged;
    }

    @Nullable
    static String takeHeaderIgnoreCase(@NonNull Map<String, String> headers,
                                               @NonNull String name) {
        String found = null;
        java.util.Iterator<Map.Entry<String, String>> it = headers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> entry = it.next();
            if (name.equalsIgnoreCase(entry.getKey())) {
                if (found == null) {
                    found = entry.getValue();
                }
                it.remove();
            }
        }
        return found;
    }

    @NonNull
    static String mediaMimeType(@NonNull MediaItem item) {
        if (MediaItem.TYPE_HLS.equals(item.type)) {
            return "application/vnd.apple.mpegurl";
        }
        if (MediaItem.TYPE_DASH.equals(item.type)) {
            return "application/dash+xml";
        }
        String path = Uri.parse(item.url).getPath();
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".flv")) return "video/x-flv";
        if (lower.endsWith(".ts")) return "video/mp2t";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".aac")) return "audio/aac";
        if (lower.endsWith(".ogg") || lower.endsWith(".oga")) return "audio/ogg";
        if (lower.endsWith(".wav")) return "audio/wav";
        return "video/mp4";
    }

    @NonNull
    static String mediaDownloadFileName(@NonNull MediaItem item) {
        Uri uri = Uri.parse(item.url);
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            if (slash >= 0) {
                last = last.substring(slash + 1);
            }
        }
        last = last == null ? "" : last.trim();
        String base = last;
        String typeExtension = MediaItem.TYPE_HLS.equals(item.type) ? ".m3u8"
                : MediaItem.TYPE_DASH.equals(item.type) ? ".mpd" : ".mp4";
        String extension = typeExtension;
        int dot = last.lastIndexOf('.');
        if (dot > 0) {
            String candidate = last.substring(dot + 1).toLowerCase(Locale.ROOT);
            // Keep a real media extension from the original URL; replace endpoint
            // extensions like .php/.html with the type's media extension.
            if (candidate.matches(
                    "mp4|m4v|webm|mkv|mov|flv|ts|m3u8|m3u|mpd|mp3|m4a|aac|ogg|oga|wav")) {
                extension = last.substring(dot);
                base = last.substring(0, dot);
            } else if (candidate.matches("[a-z0-9]{1,4}")) {
                base = last.substring(0, dot);
            }
        }
        if (base.isEmpty()) {
            String host = uri.getHost();
            base = (host == null || host.isEmpty()) ? "media" : host;
        }
        String name = (base + extension).trim();
        StringBuilder safe = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || "\\/:*?\"<>|".indexOf(c) >= 0) {
                safe.append('_');
            } else {
                safe.append(c);
            }
        }
        while (safe.length() > 0 && (safe.charAt(0) == '.')) {
            safe.deleteCharAt(0);
        }
        String result = safe.toString().trim();
        return result.isEmpty() ? "media" + extension : result;
    }

    void startMediaDownload(@NonNull MediaItem item, @Nullable MediaDownloadRow row) {
        if (item.url == null || item.url.isEmpty()) {
            Toast.makeText(host, R.string.download_link_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        host.permissionManager.requestNotificationPermission();
        Map<String, String> headers = buildMediaHeaders(item);
        String userAgent = takeHeaderIgnoreCase(headers, "User-Agent");
        String referer = takeHeaderIgnoreCase(headers, "Referer");
        String cookie = takeHeaderIgnoreCase(headers, "Cookie");
        String fileName = mediaDownloadFileName(item);
        String mimeType = mediaMimeType(item);

        FastDownloadManager.Task duplicate =
                FastDownloadManager.get(host).findDuplicate(item.url, fileName);
        if (duplicate != null) {
            DuplicateDownloadDialog.show(host, duplicate,
                    new DuplicateDownloadDialog.Actions() {
                        @Override
                        public void onRedownload() {
                            startMediaDownloadNow(item, row, userAgent, referer,
                                    cookie, headers, fileName, mimeType, true);
                        }

                        @Override
                        public void onExistingUsed(
                                @NonNull FastDownloadManager.Task existing) {
                            MediaDownloadRow target = row != null ? row
                                    : mediaDownloadRows.get(item.url);
                            if (target != null) {
                                target.taskId = existing.id;
                                target.terminalShown = false;
                                mediaDownloadRows.put(item.url, target);
                                applyMediaTaskState(target, existing);
                            }
                        }
                    });
            return;
        }
        startMediaDownloadNow(item, row, userAgent, referer, cookie, headers,
                fileName, mimeType, false);
    }

    private void startMediaDownloadNow(@NonNull MediaItem item,
                                       @Nullable MediaDownloadRow row,
                                       @Nullable String userAgent,
                                       @Nullable String referer,
                                       @Nullable String cookie,
                                       @NonNull Map<String, String> headers,
                                       @NonNull String fileName,
                                       @Nullable String mimeType, boolean forceNew) {
        FastDownloadManager.Task task = null;
        try {
            task = forceNew
                    ? FastDownloadManager.get(host).startDownloadForceNew(
                    item.url, userAgent, null, mimeType, referer,
                    headers, fileName, cookie, false)
                    : FastDownloadManager.get(host).startDownload(
                    item.url, userAgent, null, mimeType, referer,
                    headers, fileName, cookie);
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "Media download failed to start", e);
        }
        if (task != null) {
            Toast.makeText(host, task.isWaitingForWifi()
                            ? host.getString(R.string.download_waiting_for_wifi)
                            : host.getString(R.string.download_started, task.fileName),
                    Toast.LENGTH_SHORT).show();
            MediaDownloadRow target = row != null ? row : mediaDownloadRows.get(item.url);
            if (target != null) {
                target.taskId = task.id;
                target.terminalShown = false;
                mediaDownloadRows.put(item.url, target);
                applyMediaTaskState(target, task);
            }
            return;
        }
        enqueueSystemMediaDownload(item, fileName, mimeType, userAgent, referer,
                cookie, headers);
    }

    void enqueueSystemMediaDownload(@NonNull MediaItem item, @NonNull String fileName,
                                            @NonNull String mimeType, @Nullable String userAgent,
                                            @Nullable String referer, @Nullable String cookie,
                                            @NonNull Map<String, String> extraHeaders) {
        try {
            DownloadManager.Request request =
                    new DownloadManager.Request(Uri.parse(item.url));
            if (FastDownloadManager.get(host).isWifiOnly()) {
                request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI);
            }
            request.setMimeType(mimeType);
            request.setTitle(fileName);
            request.setDescription(host.extractDomain(item.url));
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName);
            if (userAgent != null) {
                request.addRequestHeader("User-Agent", userAgent);
            }
            if (referer != null) {
                request.addRequestHeader("Referer", referer);
            }
            if (cookie != null) {
                request.addRequestHeader("Cookie", cookie);
            }
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                request.addRequestHeader(entry.getKey(), entry.getValue());
            }
            if (host.browserSettings.isDnt()) {
                request.addRequestHeader("DNT", "1");
            }
            DownloadManager manager = (DownloadManager) host.getSystemService(android.content.Context.DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(host,
                        host.getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
                return;
            }
        } catch (Exception e) {
            android.util.Log.e("MTBrowser", "System media download failed", e);
        }
        Toast.makeText(host, R.string.download_failed, Toast.LENGTH_SHORT).show();
    }

    void onFastDownloadsChanged() {
        if (mediaDownloadRows.isEmpty()) {
            return;
        }
        FastDownloadManager manager = FastDownloadManager.get(host);
        for (MediaDownloadRow row : new ArrayList<>(mediaDownloadRows.values())) {
            FastDownloadManager.Task task =
                    row.taskId == null ? null : manager.getTask(row.taskId);
            if (task == null && row.taskId == null) {
                task = findActiveMediaTask(row.itemUrl);
                if (task != null) {
                    row.taskId = task.id;
                }
            }
            if (task == null) {
                continue;
            }
            applyMediaTaskState(row, task);
        }
    }

    void applyMediaTaskState(@NonNull MediaDownloadRow row,
                                     @NonNull FastDownloadManager.Task task) {
        if (task.status == FastDownloadManager.STATUS_PAUSED) {
            // Paused downloads can be resumed by tapping the same button again.
            row.terminalShown = false;
            row.button.setEnabled(true);
            row.button.setAlpha(1f);
            int percent = task.getProgressPercent();
            if (task.isWaitingForWifi()) {
                row.urlView.setText(host.getString(R.string.download_waiting_for_wifi));
            } else {
                row.urlView.setText(percent >= 0
                        ? host.getString(R.string.download_paused_progress, percent)
                        : host.getString(R.string.download_paused));
            }
            return;
        }
        if (task.isRunningOrQueued()) {
            row.terminalShown = false;
            row.button.setEnabled(false);
            row.button.setAlpha(0.45f);
            int percent = task.getProgressPercent();
            row.urlView.setText(percent >= 0
                    ? host.getString(R.string.download_progress, percent)
                    : host.getString(R.string.download_pending));
            return;
        }
        row.button.setEnabled(true);
        row.button.setAlpha(1f);
        row.urlView.setText(row.originalUrlText);
        if (task.status == FastDownloadManager.STATUS_COMPLETED) {
            if (!row.terminalShown) {
                row.terminalShown = true;
                mediaDownloadRows.remove(row.itemUrl);
                Toast.makeText(host,
                        host.getString(R.string.media_downloaded,
                                task.fileName == null ? "" : task.fileName),
                        Toast.LENGTH_LONG).show();
            }
        } else if (task.status == FastDownloadManager.STATUS_FAILED) {
            if (!row.terminalShown) {
                row.terminalShown = true;
                mediaDownloadRows.remove(row.itemUrl);
                Toast.makeText(host, R.string.download_failed, Toast.LENGTH_LONG).show();
            }
        } else {
            // Canceled by the user: return the card to its idle state silently.
            row.terminalShown = true;
            mediaDownloadRows.remove(row.itemUrl);
        }
    }

    void playMedia(@NonNull MediaItem item, @Nullable android.app.Dialog dialog) {
        Map<String, String> merged = new LinkedHashMap<>(item.headers);
        Tab tab = host.getActiveTab();
        String itemHost = host.extractDomain(item.url);
        String pageHost = tab == null ? "" : host.extractDomain(tab.url);
        boolean sameHost = !itemHost.isEmpty() && itemHost.equals(pageHost);
        if (sameHost && tab.url != null && !tab.url.isEmpty()
                && !merged.containsKey("Referer")) {
            // Origin only: never leak a token-bearing page URL to another host.
            Uri page = Uri.parse(tab.url);
            merged.put("Referer", page.getScheme() + "://" + page.getHost() + "/");
        }
        if (!merged.containsKey("User-Agent") && host.webView != null) {
            merged.put("User-Agent", host.webView.getSettings().getUserAgentString());
        }
        if (!merged.containsKey("Cookie") && item.url.startsWith("https://")) {
            String cookie = host.resolveCookieForUrl(tab, item.url);
            if (cookie != null && !cookie.isEmpty()) {
                merged.put("Cookie", cookie);
            }
        }

        Bundle headerBundle = new Bundle();
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            headerBundle.putString(entry.getKey(), entry.getValue());
        }

        Intent intent = new Intent(host, PlayerActivity.class);
        intent.putExtra(PlayerActivity.EXTRA_URL, item.url);
        intent.putExtra(PlayerActivity.EXTRA_TITLE, item.title);
        intent.putExtra(PlayerActivity.EXTRA_HEADERS, headerBundle);
        intent.putExtra(PlayerActivity.EXTRA_TYPE, item.type);
        // Isolated private host.tabs must never let the player read the default profile's
        // CookieManager when the captured header bundle had no cookie.
        intent.putExtra(PlayerActivity.EXTRA_ALLOW_GLOBAL_COOKIE,
                !(tab != null && tab.incognito && tab.incognitoProfile));

        if (MediaItem.TYPE_DASH.equals(item.type)) {
            if (item.hasClearKey()) {
                intent.putExtra(PlayerActivity.EXTRA_KIDS,
                        item.kids.toArray(new String[0]));
                intent.putExtra(PlayerActivity.EXTRA_CLEARKEY, item.clearKey);
            } else if (!item.kids.isEmpty()) {
                // Encrypted MPD (KIDs seen) but no key captured yet.
                Toast.makeText(host, R.string.dash_no_key, Toast.LENGTH_LONG).show();
            }
        }

        try {
            host.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(host, R.string.no_app, Toast.LENGTH_SHORT).show();
            return;
        }
        if (dialog != null) {
            dialog.dismiss();
        }
    }

    @NonNull
    static String mediaName(@NonNull String url) {
        Uri uri = Uri.parse(url);
        String last = uri.getLastPathSegment();
        if (last != null && !last.isEmpty()) {
            return last;
        }
        String host = uri.getHost();
        return host != null ? host : shortUrl(url);
    }

    @NonNull
    static String shortUrl(@NonNull String url) {
        return url.length() > 72 ? url.substring(0, 69) + "..." : url;
    }

    @NonNull
    static String shortHex(@NonNull String hex) {
        if (hex.length() <= 12) {
            return hex;
        }
        return hex.substring(0, 6) + "…" + hex.substring(hex.length() - 4);
    }

    final DownloadStarter downloadStarter;

    void enqueueDownload(String url, String userAgent,
                         String contentDisposition, String mimeType) {
        downloadStarter.enqueueDownload(url, userAgent, contentDisposition, mimeType);
    }
    void enqueueDownload(String url, String userAgent,
                         String contentDisposition, String mimeType,
                         @Nullable Tab originTab) {
        downloadStarter.enqueueDownload(url, userAgent, contentDisposition, mimeType,
                originTab);
    }
    void onStoragePermissionResult(@NonNull int[] grantResults) {
        downloadStarter.onStoragePermissionResult(grantResults);
    }

}
