package com.mt.browser;

import android.Manifest;
import android.app.DownloadManager;
import android.app.DownloadManager.Request;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.URLUtil;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.google.android.material.appbar.MaterialToolbar;

import java.io.File;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class DownloadActivity extends AppCompatActivity {

    public static final int RESULT_HOME = 3101;
    public static final int RESULT_TABS = 3102;
    public static final int RESULT_MENU = 3103;
    public static final String EXTRA_TAB_COUNT = "tab_count";

    private static final long POLL_INTERVAL_MS = 700;
    private static final long MIN_REFRESH_INTERVAL_MS = 400;
    private static final int REQUEST_POST_NOTIFICATIONS = 4101;

    private static final DecimalFormatSymbols SYMBOLS = DecimalFormatSymbols.getInstance(Locale.US);
    private static final DecimalFormat SPEED_FORMAT = new DecimalFormat("0.0", SYMBOLS);
    private static final DecimalFormat SIZE_FORMAT = new DecimalFormat("0.##", SYMBOLS);

    private static final String UI_PREFS = "download_ui_prefs";
    private static final String KEY_SORT_MODE = "sort_mode";
    private static final int[] SORT_LABELS = {
            R.string.download_sort_newest, R.string.download_sort_oldest,
            R.string.download_sort_name, R.string.download_sort_size_largest,
            R.string.download_sort_size_smallest, R.string.download_sort_status};
    private static final int[] SORT_SHORT_LABELS = {
            R.string.download_sort_newest_short, R.string.download_sort_oldest_short,
            R.string.download_sort_name_short, R.string.download_sort_size_largest_short,
            R.string.download_sort_size_smallest_short, R.string.download_sort_status_short};

    private RecyclerView downloadList;
    private TextView downloadEmpty;
    private SwipeRefreshLayout swipeRefresh;
    private MaterialToolbar toolbar;
    private TextView downloadSummary;
    private TextView downloadConnectionsBtn;
    private TextView downloadClearDone;
    private EditText downloadSearchInput;
    private View downloadSearchClear;
    private TextView downloadPauseAll;
    private TextView downloadResumeAll;
    private TextView downloadSortBtn;
    private TextView downloadWifiOnlyBtn;
    private TextView downloadAutoResumeBtn;
    /** Completed-file existence cache, refreshed at most every 10 seconds. */
    private final Map<String, Boolean> fileExistsCache = new HashMap<>();
    private long fileExistsCacheAt = 0;
    private int sortMode = DownloadSort.MODE_NEWEST;
    private String searchQuery = "";
    /** Last unfiltered rows; search/sort re-render from these without re-querying. */
    private List<DownloadRow> allRows = new ArrayList<>();
    private DownloadAdapter adapter;
    private DownloadManager downloadManager;
    private FastDownloadManager fastDownloads;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable pollRunnable = this::refreshList;
    private final Runnable throttledRefresh = this::refreshList;
    private boolean resumed = false;
    private long lastRefreshAt = 0;

    private final FastDownloadManager.Listener fastListener = this::refreshListThrottled;

    private final BroadcastReceiver downloadReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) {
                refreshList();
            }
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_download);

        downloadManager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        fastDownloads = FastDownloadManager.get(this);
        // Listener is registered in onResume / removed in onPause.

        toolbar = findViewById(R.id.downloadToolbar);
        downloadList = findViewById(R.id.downloadList);
        downloadEmpty = findViewById(R.id.downloadEmpty);
        downloadSummary = findViewById(R.id.downloadSummary);
        downloadConnectionsBtn = findViewById(R.id.downloadConnectionsBtn);
        downloadClearDone = findViewById(R.id.downloadClearDone);
        downloadSearchInput = findViewById(R.id.downloadSearchInput);
        downloadSearchClear = findViewById(R.id.downloadSearchClear);
        downloadPauseAll = findViewById(R.id.downloadPauseAll);
        downloadResumeAll = findViewById(R.id.downloadResumeAll);
        downloadSortBtn = findViewById(R.id.downloadSortBtn);
        downloadWifiOnlyBtn = findViewById(R.id.downloadWifiOnlyBtn);
        downloadAutoResumeBtn = findViewById(R.id.downloadAutoResumeBtn);
        sortMode = DownloadSort.normalizeMode(
                getSharedPreferences(UI_PREFS, MODE_PRIVATE)
                        .getInt(KEY_SORT_MODE, DownloadSort.MODE_NEWEST));
        setupSearchAndControls();
        swipeRefresh = findViewById(R.id.swipeRefresh);
        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.mt_primary));
        swipeRefresh.setOnRefreshListener(this::refreshList);

        downloadList.setLayoutManager(new LinearLayoutManager(this));
        RecyclerView.ItemAnimator animator = downloadList.getItemAnimator();
        if (animator instanceof SimpleItemAnimator) {
            ((SimpleItemAnimator) animator).setSupportsChangeAnimations(false);
        }

        adapter = new DownloadAdapter(new DownloadAdapter.Listener() {
            @Override
            public void onCancel(DownloadRow item) {
                if (item.fast) {
                    fastDownloads.cancel(item.fastId);
                } else {
                    downloadManager.remove(item.systemId);
                }
                refreshList();
            }

            @Override
            public void onRetry(DownloadRow item) {
                if (item.fast) {
                    fastDownloads.retry(item.fastId);
                    if (fastDownloads.isWaitingForWifi(item.fastId)) {
                        Toast.makeText(DownloadActivity.this,
                                R.string.download_resume_waiting_wifi,
                                Toast.LENGTH_SHORT).show();
                    }
                    refreshList();
                } else {
                    retrySystemDownload(item);
                }
            }

            @Override
            public void onPauseResume(DownloadRow item) {
                if (!item.fast) {
                    return;
                }
                if (item.status == DownloadManager.STATUS_PAUSED) {
                    if (!fastDownloads.resume(item.fastId)
                            && fastDownloads.isWaitingForWifi(item.fastId)) {
                        Toast.makeText(DownloadActivity.this,
                                R.string.download_resume_waiting_wifi,
                                Toast.LENGTH_SHORT).show();
                    }
                } else {
                    fastDownloads.pause(item.fastId);
                }
                refreshList();
            }

            @Override
            public void onOpen(DownloadRow item) {
                if (item.fast) {
                    openFastDownload(item);
                } else {
                    openSystemDownload(item);
                }
            }

            @Override
            public void onShare(DownloadRow item) {
                if (item.fast) {
                    shareFastDownload(item);
                } else {
                    shareSystemDownload(item);
                }
            }

            @Override
            public void onRemove(DownloadRow item) {
                confirmRemove(item);
            }

            @Override
            public void onDetail(DownloadRow item) {
                showDownloadDetail(item);
            }
        });
        downloadList.setAdapter(adapter);

        downloadConnectionsBtn.setOnClickListener(v -> showConnectionsDialog());
        downloadClearDone.setOnClickListener(v -> {
            fastDownloads.clearFinished();
            clearFailedSystemDownloads();
            refreshList();
            Toast.makeText(this, R.string.clear_completed_downloads_done,
                    Toast.LENGTH_SHORT).show();
        });

        setupBottomNavigation();

        ContextCompat.registerReceiver(
                this,
                downloadReceiver,
                new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }


    private void setupSearchAndControls() {
        downloadSearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable text) {
                searchQuery = text == null ? "" : text.toString();
                downloadSearchClear.setVisibility(
                        searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                renderRows();
            }
        });
        downloadSearchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                InputMethodManager imm = (InputMethodManager)
                        getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                }
                view.clearFocus();
                return true;
            }
            return false;
        });
        downloadSearchClear.setOnClickListener(v -> downloadSearchInput.setText(""));

        downloadPauseAll.setOnClickListener(v -> {
            int paused = fastDownloads.pauseAll();
            if (paused > 0) {
                Toast.makeText(this, getResources().getQuantityString(
                        R.plurals.downloads_paused_count, paused, paused),
                        Toast.LENGTH_SHORT).show();
            }
            refreshList();
        });
        downloadResumeAll.setOnClickListener(v -> {
            int resumed = fastDownloads.resumeAll();
            if (resumed > 0) {
                Toast.makeText(this, getResources().getQuantityString(
                        R.plurals.downloads_resumed_count, resumed, resumed),
                        Toast.LENGTH_SHORT).show();
            } else if (fastDownloads.shouldWaitForWifi()) {
                Toast.makeText(this, R.string.download_resume_waiting_wifi,
                        Toast.LENGTH_SHORT).show();
            }
            refreshList();
        });
        downloadSortBtn.setOnClickListener(v -> showSortDialog());
        downloadWifiOnlyBtn.setOnClickListener(v -> {
            boolean enabled = !fastDownloads.isWifiOnly();
            fastDownloads.setWifiOnly(enabled);
            Toast.makeText(this, enabled
                            ? (fastDownloads.shouldWaitForWifi()
                            ? R.string.wifi_only_turned_on_waiting
                            : R.string.wifi_only_turned_on)
                            : R.string.wifi_only_turned_off,
                    Toast.LENGTH_SHORT).show();
            refreshList();
        });
        downloadAutoResumeBtn.setOnClickListener(v -> {
            boolean enabled = !fastDownloads.isAutoResumeInterrupted();
            fastDownloads.setAutoResumeInterrupted(enabled);
            Toast.makeText(this, R.string.download_auto_resume_hint,
                    Toast.LENGTH_LONG).show();
            refreshList();
        });
        updateControlChips();
    }

    private void showSortDialog() {
        String[] labels = new String[SORT_LABELS.length];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = getString(SORT_LABELS[i]);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_sort)
                .setSingleChoiceItems(labels, sortMode, (dialog, which) -> {
                    sortMode = DownloadSort.normalizeMode(which);
                    getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                            .putInt(KEY_SORT_MODE, sortMode).apply();
                    dialog.dismiss();
                    updateControlChips();
                    renderRows();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Sort / Wi-Fi chip labels; pause-all and resume-all visibility is in updateHeader. */
    private void updateControlChips() {
        downloadSortBtn.setText(getString(R.string.download_sort_chip,
                getString(SORT_SHORT_LABELS[sortMode])));
        boolean wifiOnly = fastDownloads.isWifiOnly();
        downloadWifiOnlyBtn.setText(wifiOnly
                ? R.string.wifi_only_on_chip : R.string.wifi_only_off_chip);
        downloadWifiOnlyBtn.setTextColor(ContextCompat.getColor(this, wifiOnly
                ? R.color.mt_primary : R.color.mt_on_surface_variant));
        boolean autoResume = fastDownloads.isAutoResumeInterrupted();
        downloadAutoResumeBtn.setText(autoResume
                ? R.string.download_auto_resume_on : R.string.download_auto_resume_off);
        downloadAutoResumeBtn.setTextColor(ContextCompat.getColor(this, autoResume
                ? R.color.mt_primary : R.color.mt_on_surface_variant));
    }

    private void setupBottomNavigation() {
        int tabCount = getIntent().getIntExtra(EXTRA_TAB_COUNT, 0);
        TextView tabBadge = findViewById(R.id.navTabsBadge);
        if (tabCount > 0) {
            tabBadge.setText(String.valueOf(tabCount));
            tabBadge.setVisibility(View.VISIBLE);
        }
        findViewById(R.id.navHome).setOnClickListener(v -> finishWithNavigation(RESULT_HOME));
        findViewById(R.id.navTabs).setOnClickListener(v -> finishWithNavigation(RESULT_TABS));
        findViewById(R.id.navDownloads).setOnClickListener(v -> setBottomNavActive());
        findViewById(R.id.navMenu).setOnClickListener(v -> finishWithNavigation(RESULT_MENU));
        setBottomNavActive();
    }

    private void finishWithNavigation(int resultCode) {
        setResult(resultCode);
        finish();
    }

    private void setBottomNavActive() {
        int[] itemIds = {R.id.navHome, R.id.navTabs, R.id.navDownloads, R.id.navMenu};
        int[] iconIds = {R.id.navHomeIcon, R.id.navTabsIcon,
                R.id.navDownloadsIcon, R.id.navMenuIcon};
        int[] labelIds = {R.id.navHomeLabel, R.id.navTabsLabel,
                R.id.navDownloadsLabel, R.id.navMenuLabel};
        int[] indicatorIds = {R.id.navHomeIndicator, R.id.navTabsIndicator,
                R.id.navDownloadsIndicator, R.id.navMenuIndicator};
        for (int i = 0; i < itemIds.length; i++) {
            boolean active = itemIds[i] == R.id.navDownloads;
            ImageView icon = findViewById(iconIds[i]);
            TextView label = findViewById(labelIds[i]);
            View indicator = findViewById(indicatorIds[i]);
            icon.setColorFilter(ContextCompat.getColor(this, active
                    ? R.color.mt_primary : R.color.mt_on_surface_variant));
            label.setTextColor(ContextCompat.getColor(this, active
                    ? R.color.mt_primary : R.color.mt_on_surface_variant));
            indicator.setVisibility(active ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (fastDownloads != null) {
            fastDownloads.addListener(fastListener);
        }
        refreshList();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (fastDownloads != null) {
            fastDownloads.removeListener(fastListener);
        }
        handler.removeCallbacks(pollRunnable);
        handler.removeCallbacks(throttledRefresh);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(pollRunnable);
        handler.removeCallbacks(throttledRefresh);
        if (fastDownloads != null) {
            fastDownloads.removeListener(fastListener);
        }
        try {
            unregisterReceiver(downloadReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // Data
    // ---------------------------------------------------------------------

    /** Coalesces the manager's frequent progress ticks into ~2.5 refreshes/sec. */
    private void refreshListThrottled() {
        if (!resumed) {
            return;
        }
        long wait = MIN_REFRESH_INTERVAL_MS
                - (SystemClock.elapsedRealtime() - lastRefreshAt);
        if (wait <= 0) {
            refreshList();
        } else {
            handler.removeCallbacks(throttledRefresh);
            handler.postDelayed(throttledRefresh, wait);
        }
    }

    private void refreshList() {
        handler.removeCallbacks(pollRunnable);
        handler.removeCallbacks(throttledRefresh);
        lastRefreshAt = SystemClock.elapsedRealtime();

        List<DownloadRow> rows = new ArrayList<>();
        for (FastDownloadManager.Task task : fastDownloads.getTasks()) {
            rows.add(fromFastTask(task));
        }
        rows.addAll(querySystemDownloads());
        allRows = rows;
        swipeRefresh.setRefreshing(false);
        renderRows();

        // Fast downloads push change notifications, so polling is only needed for rows
        // owned by the platform DownloadManager.
        if (resumed && hasActiveSystem(rows)) {
            handler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
        }
    }

    /**
     * Applies the current search filter and sort to {@link #allRows}. Filtering
     * at render time means polling/progress refreshes keep the query, the sort
     * and every row action intact while the user is searching.
     */
    private void renderRows() {
        List<DownloadRow> visible = new ArrayList<>();
        for (DownloadRow row : allRows) {
            if (DownloadSort.matches(searchQuery, row.fileName, row.url)) {
                visible.add(row);
            }
        }
        Collections.sort(visible, (a, b) -> DownloadSort.compare(sortMode,
                a.fileName, a.effectiveSize(), a.date, a.statusRank(),
                b.fileName, b.effectiveSize(), b.date, b.statusRank()));
        adapter.setRows(visible);
        boolean searching = !searchQuery.trim().isEmpty();
        downloadEmpty.setText(searching && !allRows.isEmpty()
                ? R.string.no_matching_downloads : R.string.no_downloads);
        downloadEmpty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
        updateHeader(allRows);
    }

    private void updateHeader(@NonNull List<DownloadRow> rows) {
        int active = 0;
        int waitingForWifi = 0;
        long speed = 0;
        boolean anyFastRunningOrQueued = false;
        boolean anyFastPaused = false;
        for (DownloadRow row : rows) {
            if (row.status == DownloadManager.STATUS_RUNNING
                    || row.status == DownloadManager.STATUS_PENDING) {
                active++;
                speed += Math.max(0, row.speedBps);
            }
            if (row.waitingForWifi) {
                waitingForWifi++;
            }
            if (row.fast && (row.status == DownloadManager.STATUS_RUNNING
                    || row.status == DownloadManager.STATUS_PENDING)) {
                anyFastRunningOrQueued = true;
            }
            if (row.fast && row.status == DownloadManager.STATUS_PAUSED) {
                anyFastPaused = true;
            }
        }
        // One summary line, only while something is active or held for Wi-Fi.
        String summary = "";
        if (active > 0) {
            summary = getString(R.string.download_active_summary, active, formatSpeed(speed));
        }
        if (waitingForWifi > 0) {
            String waiting = getString(
                    R.string.download_waiting_for_wifi_count, waitingForWifi);
            summary = summary.isEmpty() ? waiting : summary + " \u00b7 " + waiting;
        }
        downloadSummary.setText(summary);
        downloadSummary.setVisibility(summary.isEmpty() ? View.GONE : View.VISIBLE);
        // Pause all / resume all act on MT fast downloads only; the system
        // DownloadManager has no public pause API.
        downloadPauseAll.setVisibility(anyFastRunningOrQueued ? View.VISIBLE : View.GONE);
        downloadResumeAll.setVisibility(anyFastPaused ? View.VISIBLE : View.GONE);
        downloadConnectionsBtn.setText(getString(R.string.connections_option,
                fastDownloads.getConnections()));
        updateControlChips();
    }

    @NonNull
    private DownloadRow fromFastTask(@NonNull FastDownloadManager.Task task) {
        DownloadRow row = new DownloadRow();
        row.key = "fast:" + task.id;
        row.fast = true;
        row.fastId = task.id;
        row.url = task.url;
        row.fileName = task.fileName;
        row.mimeType = cleanMime(task.mimeType);
        row.fileUri = task.fileUri;
        row.totalBytes = task.totalBytes;
        row.downloadedBytes = task.getDownloadedBytes();
        row.speedBps = task.speedBps;
        row.connections = task.connections;
        row.error = task.error;
        row.date = task.createdAt;
        row.waitingForWifi = task.isWaitingForWifi();
        row.scheduledAt = task.isScheduled() ? task.scheduledAt : 0L;
        row.notice = task.notice;
        row.sha256 = task.sha256;
        row.interrupted = task.isInterrupted();
        row.waitingForNetwork = task.isWaitingForNetwork();
        row.fileMissing = task.status == FastDownloadManager.STATUS_COMPLETED
                && !completedFileExists(task);
        switch (task.status) {
            case FastDownloadManager.STATUS_RUNNING:
                row.status = DownloadManager.STATUS_RUNNING;
                break;
            case FastDownloadManager.STATUS_COMPLETED:
                row.status = DownloadManager.STATUS_SUCCESSFUL;
                break;
            case FastDownloadManager.STATUS_FAILED:
                row.status = DownloadManager.STATUS_FAILED;
                break;
            case FastDownloadManager.STATUS_CANCELED:
                row.status = DownloadManager.STATUS_FAILED;
                row.canceled = true;
                break;
            case FastDownloadManager.STATUS_PAUSED:
                row.status = DownloadManager.STATUS_PAUSED;
                break;
            default:
                row.status = DownloadManager.STATUS_PENDING;
                break;
        }
        return row;
    }

    @NonNull
    private List<DownloadRow> querySystemDownloads() {
        List<DownloadRow> items = new ArrayList<>();
        Cursor cursor = null;
        try {
            DownloadManager.Query query = new DownloadManager.Query()
                    .setFilterByStatus(DownloadManager.STATUS_PENDING
                            | DownloadManager.STATUS_RUNNING
                            | DownloadManager.STATUS_PAUSED
                            | DownloadManager.STATUS_SUCCESSFUL
                            | DownloadManager.STATUS_FAILED);
            // Query.setOrderBy is not public API: sort by last-modified below.
            cursor = downloadManager.query(query);
            if (cursor != null) {
                int cId = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID);
                int cUri = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI);
                int cTitle = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE);
                int cMime = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_MEDIA_TYPE);
                int cTotal = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
                int cDone = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
                int cStatus = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS);
                int cReason = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON);
                int cModified = cursor.getColumnIndex(
                        DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP);
                while (cursor.moveToNext()) {
                    DownloadRow item = new DownloadRow();
                    item.systemId = cursor.getLong(cId);
                    item.key = "sys:" + item.systemId;
                    item.url = cursor.getString(cUri);
                    item.fileName = cursor.getString(cTitle);
                    item.mimeType = cleanMime(cursor.getString(cMime));
                    item.totalBytes = cursor.getLong(cTotal);
                    item.downloadedBytes = cursor.getLong(cDone);
                    item.status = cursor.getInt(cStatus);
                    item.reason = cursor.getInt(cReason);
                    item.lastModified = cModified >= 0 ? cursor.getLong(cModified) : 0;
                    item.date = item.lastModified;
                    items.add(item);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        if (items.size() > 100) {
            // Cap to the newest 100 before the combined sort in renderRows().
            Collections.sort(items, (a, b) -> Long.compare(b.lastModified, a.lastModified));
            return new ArrayList<>(items.subList(0, 100));
        }
        return items;
    }

    /**
     * Removes failed system rows in one batch. Successful system rows are kept:
     * DownloadManager.remove() would delete their files, unlike the fast list
     * where clearing only drops history.
     */
    private void clearFailedSystemDownloads() {
        if (downloadManager == null) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = downloadManager.query(new DownloadManager.Query()
                    .setFilterByStatus(DownloadManager.STATUS_FAILED));
            if (cursor != null) {
                int cId = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID);
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(cId));
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        if (!ids.isEmpty()) {
            long[] batch = new long[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                batch[i] = ids.get(i);
            }
            try {
                downloadManager.remove(batch);
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean hasActiveSystem(List<DownloadRow> items) {
        for (DownloadRow item : items) {
            if (item.fast) {
                continue;
            }
            if (item.status == DownloadManager.STATUS_RUNNING
                    || item.status == DownloadManager.STATUS_PENDING
                    || item.status == DownloadManager.STATUS_PAUSED) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------

    private void showConnectionsDialog() {
        final int[] values = {4, 8, 12, 16};
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = getString(R.string.connections_option, values[i]);
        }
        int selected = 1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == fastDownloads.getConnections()) {
                selected = i;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_connections)
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    fastDownloads.setConnections(values[which]);
                    dialog.dismiss();
                    refreshList();
                    Toast.makeText(this,
                            getString(R.string.connections_updated, values[which]),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Missing-file state for completed rows (cached; MediaStore query). */
    private boolean completedFileExists(@NonNull FastDownloadManager.Task task) {
        if (task.fileUri == null || task.fileUri.isEmpty()) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - fileExistsCacheAt > 10000) {
            fileExistsCache.clear();
            fileExistsCacheAt = now;
        }
        Boolean cached = fileExistsCache.get(task.id);
        if (cached != null) {
            return cached;
        }
        boolean exists;
        try {
            Uri uri = Uri.parse(task.fileUri);
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                exists = uri.getPath() != null && new File(uri.getPath()).isFile();
            } else {
                try (Cursor cursor = getContentResolver().query(uri,
                        new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                        null, null, null)) {
                    exists = cursor != null && cursor.moveToFirst();
                }
            }
        } catch (Exception e) {
            exists = false;
        }
        fileExistsCache.put(task.id, exists);
        return exists;
    }

    /** Tap a row: details with copyable SHA-256 and file actions. */
    private void showDownloadDetail(@NonNull DownloadRow item) {
        StringBuilder message = new StringBuilder();
        if (item.url != null) {
            message.append(item.url).append("\n\n");
        }
        if (item.totalBytes > 0) {
            message.append(formatSize(item.totalBytes)).append("\n");
        }
        if (item.fileMissing) {
            message.append(getString(R.string.download_file_missing_state)).append("\n");
        }
        if (item.notice != null && !item.notice.isEmpty()) {
            message.append(item.notice).append("\n");
        }
        if (item.error != null && !item.error.isEmpty()) {
            message.append(item.error).append("\n");
        }
        message.append("\n").append(getString(R.string.download_sha256)).append(":\n")
                .append(item.sha256 != null && !item.sha256.isEmpty()
                        ? item.sha256
                        : getString(R.string.download_sha256_unavailable));
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(item.fileName != null ? item.fileName
                        : getString(R.string.download_detail))
                .setMessage(message.toString())
                .setNegativeButton(R.string.cancel, null);
        if (item.sha256 != null && !item.sha256.isEmpty()) {
            builder.setPositiveButton(R.string.download_copy_sha256, (d, w) -> {
                android.content.ClipboardManager clipboard =
                        (android.content.ClipboardManager)
                                getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(
                            ClipData.newPlainText("SHA-256", item.sha256));
                    Toast.makeText(this, R.string.download_sha256_copied,
                            Toast.LENGTH_SHORT).show();
                }
            });
        }
        if (item.fast && item.status == DownloadManager.STATUS_SUCCESSFUL) {
            builder.setNeutralButton(R.string.download_rename,
                    (d, w) -> promptRename(item));
        }
        builder.show();
        // Long-press still offers remove/delete; detail keeps the hash front.
    }

    private void promptRename(@NonNull DownloadRow item) {
        EditText input = new EditText(this);
        input.setText(item.fileName);
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_rename)
                .setView(input)
                .setPositiveButton(R.string.save, (d, w) -> {
                    boolean ok = fastDownloads.renameCompleted(item.fastId,
                            input.getText().toString());
                    if (!ok) {
                        Toast.makeText(this, R.string.download_rename_failed,
                                Toast.LENGTH_SHORT).show();
                    }
                    fileExistsCache.clear();
                    refreshList();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmRemove(@NonNull DownloadRow item) {
        String name = item.fileName == null || item.fileName.isEmpty()
                ? "download" : item.fileName;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(R.string.remove_download_title)
                .setMessage(item.fast
                        ? getString(R.string.remove_download_message, name)
                        : getString(R.string.remove_system_download_message, name))
                .setPositiveButton(item.fast
                                ? R.string.download_remove_record : R.string.remove,
                        (dialog, which) -> {
                            if (item.fast) {
                                fastDownloads.remove(item.fastId);
                            } else {
                                downloadManager.remove(item.systemId);
                            }
                            refreshList();
                        })
                .setNegativeButton(R.string.cancel, null);
        if (item.fast && item.status == DownloadManager.STATUS_SUCCESSFUL
                && !item.fileMissing) {
            builder.setNeutralButton(R.string.download_delete_file, (dialog, which) ->
                    new AlertDialog.Builder(this)
                            .setTitle(R.string.download_delete_file)
                            .setMessage(getString(
                                    R.string.download_delete_file_message, name))
                            .setPositiveButton(R.string.delete, (d, w) -> {
                                fastDownloads.deleteFileAndRecord(item.fastId);
                                fileExistsCache.clear();
                                refreshList();
                            })
                            .setNegativeButton(R.string.cancel, null)
                            .show());
        }
        builder.show();
    }

    private void retrySystemDownload(DownloadRow item) {
        if (item.url == null) {
            Toast.makeText(this, R.string.download_retry_missing_url, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String name = sanitizeFileName((item.fileName != null
                    && !item.fileName.isEmpty())
                    ? item.fileName
                    : URLUtil.guessFileName(item.url, null, item.mimeType));
            if (Build.VERSION.SDK_INT >= 33
                    && ContextCompat.checkSelfPermission(this,
                    Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQUEST_POST_NOTIFICATIONS);
            }
            Request req = new Request(Uri.parse(item.url));
            req.setTitle(name);
            String mime = cleanMime(item.mimeType);
            if (mime != null) req.setMimeType(mime);
            if (fastDownloads.isWifiOnly()) {
                // System downloads honour Wi-Fi-only through the platform queue.
                req.setAllowedNetworkTypes(Request.NETWORK_WIFI);
            }
            req.setNotificationVisibility(Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            downloadManager.enqueue(req);
            downloadManager.remove(item.systemId);
            if (fastDownloads.shouldWaitForWifi()) {
                Toast.makeText(this, R.string.download_resume_waiting_wifi,
                        Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
        }
        refreshList();
    }

    private void openFastDownload(DownloadRow item) {
        Uri uri = resolveFastUri(item);
        if (uri == null) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mimeOrWildcard(item.mimeType));
        intent.setClipData(ClipData.newUri(getContentResolver(),
                item.fileName != null ? item.fileName : "download", uri));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.download_no_app_open, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Older records may still carry a {@code file://} URI. Android 7+ throws when one is
     * exposed to another app, so convert it to a FileProvider URI first.
     */
    @Nullable
    private Uri resolveFastUri(@NonNull DownloadRow item) {
        if (item.fileUri == null || item.fileUri.isEmpty()) {
            return null;
        }
        Uri uri = Uri.parse(item.fileUri);
        if (!"file".equalsIgnoreCase(uri.getScheme())) {
            return uri;
        }
        String path = uri.getPath();
        if (path == null) {
            return null;
        }
        File file = new File(path);
        if (!file.isFile()) {
            return null;
        }
        try {
            return FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", file);
        } catch (Exception e) {
            return null;
        }
    }

    private void openSystemDownload(DownloadRow item) {
        Uri uri;
        try {
            uri = downloadManager.getUriForDownloadedFile(item.systemId);
        } catch (Exception e) {
            uri = null;
        }
        if (uri == null) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mimeOrWildcard(item.mimeType));
        intent.setClipData(ClipData.newUri(getContentResolver(),
                item.fileName != null ? item.fileName : "download", uri));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.download_no_app_open, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareFastDownload(DownloadRow item) {
        Uri uri = resolveFastUri(item);
        if (uri == null) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType(mimeOrWildcard(item.mimeType));
        share.setClipData(ClipData.newUri(getContentResolver(),
                item.fileName != null ? item.fileName : "download", uri));
        share.putExtra(Intent.EXTRA_STREAM, uri);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            Intent chooser = Intent.createChooser(share, getString(R.string.share));
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.download_no_app_share, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareSystemDownload(DownloadRow item) {
        Uri uri;
        try {
            uri = downloadManager.getUriForDownloadedFile(item.systemId);
        } catch (Exception e) {
            uri = null;
        }
        if (uri == null) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType(mimeOrWildcard(item.mimeType));
        share.setClipData(ClipData.newUri(getContentResolver(),
                item.fileName != null ? item.fileName : "download", uri));
        share.putExtra(Intent.EXTRA_STREAM, uri);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            Intent chooser = Intent.createChooser(share, getString(R.string.share));
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.download_no_app_share, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show();
        }
    }

    /** Strips parameters: "video/mp4; codecs=..." -> "video/mp4". */
    @Nullable
    private static String cleanMime(@Nullable String mime) {
        if (mime == null) {
            return null;
        }
        int semi = mime.indexOf(';');
        String cleaned = (semi >= 0 ? mime.substring(0, semi) : mime)
                .trim().toLowerCase(Locale.ROOT);
        return cleaned.isEmpty() ? null : cleaned;
    }

    @NonNull
    private static String mimeOrWildcard(@Nullable String mime) {
        String cleaned = cleanMime(mime);
        return cleaned != null ? cleaned : "*/*";
    }

    @NonNull
    private static String sanitizeFileName(@Nullable String input) {
        String name = input == null ? "download" : input.trim();
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || "\\/:*?\"<>|".indexOf(c) >= 0) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        name = sb.toString();
        while (!name.isEmpty() && (name.endsWith(".") || name.endsWith(" "))) {
            name = name.substring(0, name.length() - 1);
        }
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.isEmpty()) {
            name = "download";
        }
        if (name.length() > 180) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && name.length() - dot <= 16
                    ? name.substring(dot) : "";
            name = name.substring(0, 180 - ext.length()) + ext;
        }
        return name;
    }

    // ---------------------------------------------------------------------
    // Formatting helpers
    // ---------------------------------------------------------------------

    private static String formatSize(long bytes) {
        if (bytes < 0) bytes = 0;
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024) return SIZE_FORMAT.format(bytes / 1024.0) + " KB";
        if (bytes < 1024L * 1024 * 1024) return SIZE_FORMAT.format(bytes / (1024.0 * 1024)) + " MB";
        return SIZE_FORMAT.format(bytes / (1024.0 * 1024 * 1024)) + " GB";
    }

    private static String formatSpeed(long bytesPerSecond) {
        double kb = bytesPerSecond / 1024.0;
        if (kb >= 1024) return SPEED_FORMAT.format(kb / 1024.0) + " MB/s";
        return SPEED_FORMAT.format(kb) + " KB/s";
    }

    private static String pausedReason(Context ctx, int reason) {
        switch (reason) {
            case DownloadManager.PAUSED_WAITING_FOR_NETWORK:
                return ctx.getString(R.string.download_waiting_for_network);
            case DownloadManager.PAUSED_QUEUED_FOR_WIFI:
                return ctx.getString(R.string.download_waiting_for_wifi);
            case DownloadManager.PAUSED_WAITING_TO_RETRY:
                return ctx.getString(R.string.download_waiting_to_retry);
            default:
                return ctx.getString(R.string.download_paused);
        }
    }

    // ---------------------------------------------------------------------
    // Model
    // ---------------------------------------------------------------------

    private static final class DownloadRow {
        String key;
        boolean fast;
        String fastId;
        long systemId;
        String url;
        String fileName;
        String mimeType;
        String fileUri;
        long totalBytes;
        long downloadedBytes;
        long speedBps;
        int status;
        int reason;
        int connections;
        long lastModified;
        /** Fast: createdAt. System: last-modified. Used by date sorts. */
        long date;
        boolean waitingForWifi;
        long scheduledAt;
        boolean canceled;
        String error;
        String notice;
        String sha256;
        boolean interrupted;
        boolean waitingForNetwork;
        boolean fileMissing;

        /** Size for sorting: total when known, else bytes so far, else unknown. */
        long effectiveSize() {
            if (totalBytes > 0) {
                return totalBytes;
            }
            return downloadedBytes > 0 ? downloadedBytes : DownloadSort.SIZE_UNKNOWN;
        }

        int statusRank() {
            switch (status) {
                case DownloadManager.STATUS_RUNNING:
                    return DownloadSort.RANK_RUNNING;
                case DownloadManager.STATUS_PENDING:
                    return DownloadSort.RANK_QUEUED;
                case DownloadManager.STATUS_PAUSED:
                    return waitingForWifi
                            ? DownloadSort.RANK_WAITING_FOR_WIFI
                            : DownloadSort.RANK_PAUSED;
                case DownloadManager.STATUS_SUCCESSFUL:
                    return DownloadSort.RANK_COMPLETED;
                default:
                    return DownloadSort.RANK_FAILED;
            }
        }

        boolean sameContentAs(DownloadRow o) {
            return status == o.status
                    && reason == o.reason
                    && totalBytes == o.totalBytes
                    && downloadedBytes == o.downloadedBytes
                    && speedBps == o.speedBps
                    && connections == o.connections
                    && waitingForWifi == o.waitingForWifi
                    && canceled == o.canceled
                    && eq(fileName, o.fileName)
                    && eq(mimeType, o.mimeType)
                    && eq(fileUri, o.fileUri)
                    && eq(error, o.error)
                    && eq(notice, o.notice)
                    && interrupted == o.interrupted
                    && waitingForNetwork == o.waitingForNetwork
                    && fileMissing == o.fileMissing;
        }

        private static boolean eq(String a, String b) {
            return a == null ? b == null : a.equals(b);
        }
    }

    // ---------------------------------------------------------------------
    // Adapter
    // ---------------------------------------------------------------------

    private static final class DownloadAdapter extends RecyclerView.Adapter<DownloadAdapter.ViewHolder> {

        interface Listener {
            void onCancel(DownloadRow item);

            void onRetry(DownloadRow item);

            void onPauseResume(DownloadRow item);

            void onOpen(DownloadRow item);

            void onShare(DownloadRow item);

            void onRemove(DownloadRow item);

            void onDetail(DownloadRow item);
        }

        private final Listener listener;
        private List<DownloadRow> items = new ArrayList<>();

        private final Map<String, long[]> samples = new HashMap<>();

        DownloadAdapter(Listener listener) {
            this.listener = listener;
        }

        void setRows(List<DownloadRow> newItems) {
            updateSpeeds(newItems);

            final List<DownloadRow> oldItems = this.items;
            DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override
                public int getOldListSize() {
                    return oldItems.size();
                }

                @Override
                public int getNewListSize() {
                    return newItems.size();
                }

                @Override
                public boolean areItemsTheSame(int o, int n) {
                    return oldItems.get(o).key.equals(newItems.get(n).key);
                }

                @Override
                public boolean areContentsTheSame(int o, int n) {
                    return oldItems.get(o).sameContentAs(newItems.get(n));
                }
            });
            this.items = newItems;
            diff.dispatchUpdatesTo(this);
        }

        private void updateSpeeds(List<DownloadRow> newItems) {
            long now = SystemClock.elapsedRealtime();
            Set<String> running = new HashSet<>();
            for (DownloadRow item : newItems) {
                if (item.fast) {
                    continue; // FastDownloadManager already reports its speed.
                }
                if (item.status != DownloadManager.STATUS_RUNNING) continue;
                running.add(item.key);
                long[] s = samples.get(item.key);
                if (s == null) {
                    samples.put(item.key, new long[]{now, item.downloadedBytes, 0});
                    continue;
                }
                long dt = now - s[0];
                if (dt >= 800) {
                    long delta = Math.max(0, item.downloadedBytes - s[1]);
                    s[2] = delta * 1000 / dt;
                    s[0] = now;
                    s[1] = item.downloadedBytes;
                }
                item.speedBps = s[2];
            }
            samples.keySet().retainAll(running);
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_download, parent, false);
            return new ViewHolder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            holder.bind(items.get(position));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        class ViewHolder extends RecyclerView.ViewHolder {
            final TextView title, meta, action, secondaryAction;
            final ImageView icon;
            final ImageView shareBtn;
            final ProgressBar progressBar;

            ViewHolder(View v) {
                super(v);
                title = v.findViewById(R.id.downloadTitle);
                meta = v.findViewById(R.id.downloadMeta);
                icon = v.findViewById(R.id.downloadIcon);
                action = v.findViewById(R.id.downloadAction);
                secondaryAction = v.findViewById(R.id.downloadSecondaryAction);
                shareBtn = v.findViewById(R.id.downloadShare);
                progressBar = v.findViewById(R.id.downloadProgress);
            }

            void bind(final DownloadRow item) {
                Context ctx = itemView.getContext();
                title.setText(item.fileName != null && !item.fileName.isEmpty()
                        ? item.fileName : ctx.getString(R.string.download));
                bindMeta(ctx, item);

                switch (item.status) {
                    case DownloadManager.STATUS_SUCCESSFUL:
                        action.setText(R.string.download_open);
                        action.setOnClickListener(v -> listener.onOpen(item));
                        break;
                    case DownloadManager.STATUS_FAILED:
                        action.setText(R.string.download_retry);
                        action.setOnClickListener(v -> listener.onRetry(item));
                        break;
                    default:
                        action.setText(R.string.download_cancel);
                        action.setOnClickListener(v -> listener.onCancel(item));
                        break;
                }

                // Fast downloads can be paused/resumed without losing saved bytes.
                boolean fastActive = item.fast
                        && (item.status == DownloadManager.STATUS_RUNNING
                        || item.status == DownloadManager.STATUS_PENDING);
                boolean fastPaused = item.fast
                        && item.status == DownloadManager.STATUS_PAUSED;
                if (fastActive || fastPaused) {
                    secondaryAction.setVisibility(View.VISIBLE);
                    secondaryAction.setText(fastPaused
                            ? R.string.download_resume : R.string.download_pause);
                    secondaryAction.setOnClickListener(v -> listener.onPauseResume(item));
                } else {
                    secondaryAction.setVisibility(View.GONE);
                    secondaryAction.setOnClickListener(null);
                }

                boolean canShare = item.status == DownloadManager.STATUS_SUCCESSFUL
                        && (!item.fast || item.fileUri != null);
                shareBtn.setVisibility(canShare ? View.VISIBLE : View.GONE);
                if (canShare) {
                    shareBtn.setOnClickListener(v -> listener.onShare(item));
                }

                int tint = item.status == DownloadManager.STATUS_SUCCESSFUL
                        ? R.color.mt_success
                        : item.status == DownloadManager.STATUS_FAILED
                        ? R.color.mt_error : R.color.mt_primary;
                icon.setColorFilter(ContextCompat.getColor(ctx, tint));

                itemView.setOnClickListener(v -> listener.onDetail(item));
                itemView.setOnLongClickListener(v -> {
                    listener.onRemove(item);
                    return true;
                });

                bindProgress(item);
            }

            /** One meta line: size, then status/progress, then speed while running. */
            private void bindMeta(Context ctx, DownloadRow item) {
                StringBuilder text = new StringBuilder();
                if (item.totalBytes > 0) {
                    if (item.status == DownloadManager.STATUS_SUCCESSFUL) {
                        text.append(formatSize(item.totalBytes));
                    } else {
                        text.append(formatSize(item.downloadedBytes))
                                .append(" / ").append(formatSize(item.totalBytes));
                    }
                } else if (item.downloadedBytes > 0) {
                    text.append(formatSize(item.downloadedBytes));
                }

                String status;
                int color = R.color.mt_on_surface_variant;
                switch (item.status) {
                    case DownloadManager.STATUS_RUNNING:
                        int percent = item.totalBytes > 0
                                ? (int) Math.min(100,
                                item.downloadedBytes * 100 / item.totalBytes)
                                : -1;
                        status = percent >= 0
                                ? ctx.getString(R.string.download_progress, percent)
                                : ctx.getString(R.string.download_running);
                        if (item.speedBps > 0) {
                            status += " \u00b7 " + formatSpeed(item.speedBps);
                        }
                        break;
                    case DownloadManager.STATUS_PAUSED:
                        status = item.scheduledAt > 0
                                ? ctx.getString(R.string.download_scheduled_for,
                                        java.text.DateFormat.getTimeInstance(
                                                java.text.DateFormat.SHORT)
                                                .format(new java.util.Date(item.scheduledAt)))
                                : item.waitingForWifi
                                ? ctx.getString(R.string.download_waiting_for_wifi)
                                : item.interrupted
                                ? ctx.getString(R.string.download_interrupted_resume)
                                : item.waitingForNetwork
                                ? ctx.getString(R.string.download_waiting_network_resume)
                                : item.fast
                                ? ctx.getString(R.string.download_paused)
                                : pausedReason(ctx, item.reason);
                        color = R.color.mt_secondary;
                        break;
                    case DownloadManager.STATUS_SUCCESSFUL:
                        status = item.fileMissing
                                ? ctx.getString(R.string.download_file_missing_state)
                                : ctx.getString(R.string.download_completed);
                        if (item.fileMissing) {
                            color = R.color.mt_error;
                        } else if (item.notice != null && !item.notice.isEmpty()) {
                            status += " \u00b7 " + item.notice;
                        }
                        break;
                    case DownloadManager.STATUS_FAILED:
                        status = ctx.getString(item.canceled
                                ? R.string.download_canceled
                                : R.string.download_failed_short);
                        if (item.error != null && !item.error.isEmpty()
                                && !FastDownloadManager.ERROR_CANCELED.equals(item.error)) {
                            status += " \u00b7 " + (FastDownloadManager.ERROR_INTERRUPTED
                                    .equals(item.error)
                                    ? ctx.getString(R.string.download_interrupted)
                                    : item.error);
                        }
                        color = R.color.mt_error;
                        break;
                    default:
                        status = ctx.getString(R.string.download_pending);
                        break;
                }
                if (text.length() > 0) {
                    text.append(" \u00b7 ");
                }
                text.append(status);
                meta.setText(text.toString());
                meta.setTextColor(ContextCompat.getColor(ctx, color));
            }

            private void bindProgress(DownloadRow item) {
                boolean active = item.status == DownloadManager.STATUS_RUNNING
                        || item.status == DownloadManager.STATUS_PENDING
                        || item.status == DownloadManager.STATUS_PAUSED;
                if (!active) {
                    progressBar.setVisibility(View.GONE);
                    progressBar.setIndeterminate(false);
                    return;
                }
                if (item.totalBytes > 0) {
                    int percent = (int) Math.max(0, Math.min(100,
                            item.downloadedBytes * 100 / item.totalBytes));
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setIndeterminate(false);
                    progressBar.setProgress(percent);
                } else if (item.status == DownloadManager.STATUS_RUNNING) {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setIndeterminate(true);
                } else {
                    progressBar.setVisibility(View.GONE);
                    progressBar.setIndeterminate(false);
                }
            }
        }
    }
}
