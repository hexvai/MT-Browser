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
final class HistoryBookmarksController {
    private final MainActivity host;
    private final BrowserController browser;

    HistoryBookmarksController(MainActivity host, BrowserController browser) {
        this.host = host;
        this.browser = browser;
    }

    private BottomSheetDialog bookmarksSheet;
    private BottomSheetDialog historySheet;

    /** Mutable paging state for one history sheet. */
    private static final class HistoryPageState {
        int offset;
        int generation;
        boolean loading;
        boolean hasMore = true;
        final java.util.Set<String> renderedHeaders = new java.util.HashSet<>();
    }

    void showBookmarksDialog() {
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        bookmarksSheet = dialog;
        View content = host.getLayoutInflater().inflate(R.layout.dialog_bookmarks, null);
        LinearLayout list = content.findViewById(R.id.bookmarksList);
        TextView emptyState = content.findViewById(R.id.bookmarksEmptyState);
        View scroll = content.findViewById(R.id.bookmarksScroll);

        View closeBtn = content.findViewById(R.id.bookmarksCloseBtn);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        }
        View addBtn = content.findViewById(R.id.bookmarksAddBtn);
        if (addBtn != null) {
            addBtn.setOnClickListener(v -> {
                dialog.dismiss();
                browser.showBookmarkDialog(null);
            });
        }
        View importBtn = content.findViewById(R.id.bookmarksImportBtn);
        if (importBtn != null) {
            importBtn.setOnClickListener(v -> host.requestImportBackup(BackupController.BackupTarget.BOOKMARKS));
        }
        View exportBtn = content.findViewById(R.id.bookmarksExportBtn);
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> host.requestExportBackup(BackupController.BackupTarget.BOOKMARKS));
        }

        populateBookmarksSheetList(list, emptyState, dialog);

        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            if (bookmarksSheet == dialog) {
                bookmarksSheet = null;
            }
        });
        dialog.show();
        if (scroll != null) {
            scroll.post(() -> {
                if (dialog.isShowing()) {
                    host.fitSheetScrollHeight(dialog, content, scroll);
                }
            });
        }
    }

    void populateBookmarksSheetList(@NonNull LinearLayout list,
                                            @NonNull TextView emptyState,
                                            @NonNull BottomSheetDialog dialog) {
        list.removeAllViews();
        List<BookmarkStore.Bookmark> bookmarks = host.bookmarkStore.getAll();
        emptyState.setVisibility(bookmarks.isEmpty() ? View.VISIBLE : View.GONE);
        for (final BookmarkStore.Bookmark bookmark : bookmarks) {
            View row = host.getLayoutInflater().inflate(R.layout.item_bookmark_row, list, false);
            TextView title = row.findViewById(R.id.bookmarkRowTitle);
            TextView domain = row.findViewById(R.id.bookmarkRowDomain);
            ImageView favicon = row.findViewById(R.id.bookmarkRowFavicon);
            title.setText(bookmark.title);
            String hostName = host.extractDomain(bookmark.url);
            domain.setText(hostName.isEmpty() ? bookmark.url : hostName);
            if (host.faviconLoader != null) {
                host.faviconLoader.load(bookmark.url, favicon, browser.iconFor(bookmark.url));
            } else {
                favicon.setImageResource(browser.iconFor(bookmark.url));
            }
            row.setOnClickListener(v -> {
                dialog.dismiss();
                browser.openBookmark(bookmark.url);
            });
            row.setOnLongClickListener(v -> {
                dialog.dismiss();
                browser.showBookmarkOptions(bookmark);
                return true;
            });
            list.addView(row);
        }
    }

    void refreshBookmarksSheet() {
        if (bookmarksSheet != null && bookmarksSheet.isShowing()) {
            bookmarksSheet.dismiss();
            showBookmarksDialog();
        }
    }

    void refreshHistorySheet() {
        if (historySheet != null && historySheet.isShowing()) {
            historySheet.dismiss();
            showHistoryDialog();
        }
    }

    void showHistoryDialog() {
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        historySheet = dialog;
        View content = host.getLayoutInflater().inflate(R.layout.dialog_history, null);
        LinearLayout historyList = content.findViewById(R.id.historyList);
        LinearLayout emptyState = content.findViewById(R.id.historyEmptyState);
        TextView clearAllBtn = content.findViewById(R.id.historyClearAllBtn);
        TextView loadMoreBtn = content.findViewById(R.id.historyLoadMoreBtn);
        com.google.android.material.textfield.TextInputEditText searchInput = content.findViewById(R.id.historySearchInput);

        final HistoryPageState state = new HistoryPageState();
        final int[] searchToken = {0};

        // First page only; older entries load on demand.
        loadHistoryPage(dialog, historyList, emptyState, loadMoreBtn, state, false);

        if (loadMoreBtn != null) {
            loadMoreBtn.setOnClickListener(v -> {
                if (!state.loading && state.hasMore) {
                    loadHistoryPage(dialog, historyList, emptyState, loadMoreBtn, state, true);
                }
            });
        }

        // Search listener
        searchInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                final int token = ++searchToken[0];
                final String text = s == null ? "" : s.toString();
                searchInput.postDelayed(() -> {
                    if (token != searchToken[0] || !dialog.isShowing()) {
                        return;
                    }
                    runHistorySearch(dialog, historyList, emptyState, loadMoreBtn, state,
                            searchToken, token, text);
                }, 250);
            }

            private void runHistorySearch(BottomSheetDialog dialog, LinearLayout historyList,
                    LinearLayout emptyState, TextView loadMoreBtn, HistoryPageState state,
                    int[] searchToken, int token, String text) {
                CharSequence s = text;
                state.generation++;
                state.loading = false;
                state.offset = 0;
                state.hasMore = false;
                state.renderedHeaders.clear();
                historyList.removeAllViews();
                emptyState.setVisibility(View.GONE);
                if (loadMoreBtn != null) {
                    loadMoreBtn.setVisibility(View.GONE);
                }

                if (s.length() > 0) {
                    final String query = s.toString();
                    host.historyStore.searchHistory(query, results -> {
                        if (token != searchToken[0] || !dialog.isShowing()) {
                            return;
                        }
                        historyList.removeAllViews();
                        if (results == null || results.isEmpty()) {
                            emptyState.setVisibility(View.VISIBLE);
                        } else {
                            emptyState.setVisibility(View.GONE);
                            for (HistoryStore.HistoryItem item : results) {
                                addHistoryItemToList(historyList, item, dialog);
                            }
                        }
                    });
                } else {
                    loadHistoryPage(dialog, historyList, emptyState, loadMoreBtn, state, false);
                }
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {}
        });

        // Clear all with time range dialog
        clearAllBtn.setOnClickListener(v -> {
            showClearHistoryRangeDialog(dialog);
        });

        View importBtn = content.findViewById(R.id.historyImportBtn);
        if (importBtn != null) {
            importBtn.setOnClickListener(v -> host.requestImportBackup(BackupController.BackupTarget.HISTORY));
        }
        View exportBtn = content.findViewById(R.id.historyExportBtn);
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> host.requestExportBackup(BackupController.BackupTarget.HISTORY));
        }

        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            if (historySheet == dialog) {
                historySheet = null;
            }
        });
        dialog.show();
    }

    void loadHistoryPage(@NonNull BottomSheetDialog dialog,
                                 @NonNull LinearLayout historyList,
                                 @NonNull LinearLayout emptyState,
                                 @Nullable TextView loadMoreBtn,
                                 @NonNull HistoryPageState state,
                                 boolean append) {
        if (state.loading || (append && !state.hasMore)) {
            return;
        }
        if (!append) {
            state.generation++;
            state.offset = 0;
            state.hasMore = true;
            state.renderedHeaders.clear();
            historyList.removeAllViews();
            emptyState.setVisibility(View.GONE);
        }
        state.loading = true;
        if (loadMoreBtn != null) {
            loadMoreBtn.setVisibility(View.GONE);
        }

        final int generation = state.generation;
        final int requestedOffset = state.offset;
        host.historyStore.getHistoryPage(HistoryStore.PAGE_SIZE, requestedOffset, grouped -> {
            if (generation != state.generation) {
                state.loading = false;
                return;
            }
            state.loading = false;
            if (!dialog.isShowing()) {
                return;
            }
            if (grouped == null || grouped.isEmpty()) {
                state.hasMore = false;
                if (requestedOffset == 0) {
                    emptyState.setVisibility(View.VISIBLE);
                }
                if (loadMoreBtn != null) {
                    loadMoreBtn.setVisibility(View.GONE);
                }
                return;
            }

            emptyState.setVisibility(View.GONE);
            int added = 0;
            for (HistoryStore.GroupedHistory group : grouped) {
                if (state.renderedHeaders.add(group.header)) {
                    addHistoryHeader(historyList, group.header);
                }
                for (HistoryStore.HistoryItem item : group.items) {
                    addHistoryItemToList(historyList, item, dialog);
                    added++;
                }
            }

            state.offset = requestedOffset + added;
            state.hasMore = added >= HistoryStore.PAGE_SIZE;
            if (loadMoreBtn != null) {
                loadMoreBtn.setVisibility(state.hasMore ? View.VISIBLE : View.GONE);
            }
        });
    }

    void addHistoryHeader(@NonNull LinearLayout historyList, @NonNull String headerText) {
        TextView header = new TextView(host);
        header.setText(headerText);
        header.setTextColor(host.getColor(R.color.mt_on_surface_variant));
        header.setTextSize(12f);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        header.setPadding(host.dp(16), host.dp(16), host.dp(16), host.dp(4));
        historyList.addView(header);
    }

    void addHistoryItemToList(@NonNull LinearLayout historyList, @NonNull HistoryStore.HistoryItem item, @Nullable BottomSheetDialog dialog) {
        View itemView = host.getLayoutInflater().inflate(R.layout.item_history, historyList, false);
        ImageView favicon = itemView.findViewById(R.id.historyFavicon);
        TextView title = itemView.findViewById(R.id.historyTitle);
        TextView domain = itemView.findViewById(R.id.historyDomain);
        TextView time = itemView.findViewById(R.id.historyTime);
        ImageButton deleteBtn = itemView.findViewById(R.id.historyDeleteBtn);

        title.setText(item.title);
        String domainName = host.extractDomain(item.url);
        domain.setText(domainName);
        time.setText(formatTime(item.visitTime));

        // Load favicon
        if (host.faviconLoader != null) {
            host.faviconLoader.load(item.url, favicon, browser.iconFor(item.url));
        } else {
            favicon.setImageResource(browser.iconFor(item.url));
        }

        // Click to open
        itemView.setOnClickListener(v -> {
            browser.openBookmark(item.url);
            if (dialog != null) dialog.dismiss();
        });

        deleteBtn.setVisibility(View.VISIBLE);

        deleteBtn.setOnClickListener(v -> {
            host.historyStore.deleteItem(item.id, success -> {
                if (success) {
                    historyList.removeView(itemView);
                    // Drop day headers that no longer have items under them.
                    for (int i = historyList.getChildCount() - 1; i >= 0; i--) {
                        View child = historyList.getChildAt(i);
                        if (child instanceof TextView
                                && (i == historyList.getChildCount() - 1
                                || historyList.getChildAt(i + 1) instanceof TextView)) {
                            historyList.removeViewAt(i);
                        }
                    }
                    Toast.makeText(host, R.string.history_item_deleted, Toast.LENGTH_SHORT).show();
                }
            });
        });

        historyList.addView(itemView);
    }

    void showClearHistoryRangeDialog(@Nullable BottomSheetDialog parentDialog) {
        // Keep the history sheet open underneath so Cancel returns to it.

        String[] options = {host.getString(R.string.clear_last_hour), host.getString(R.string.clear_today), host.getString(R.string.clear_all_time)};
        new AlertDialog.Builder(host)
                .setTitle(R.string.clear_history_title)
                .setItems(options, (dialog, which) -> {
                    long now = System.currentTimeMillis();
                    long fromTime;
                    switch (which) {
                        case 0: // Last hour
                            fromTime = now - 60 * 60 * 1000;
                            break;
                        case 1: // Today
                            fromTime = getDayStart(now);
                            break;
                        default: // All time
                            fromTime = 0;
                            break;
                    }
                    host.historyStore.clearRange(fromTime, now, success -> {
                        if (success) {
                            Toast.makeText(host, R.string.history_cleared, Toast.LENGTH_SHORT).show();
                            if (parentDialog != null && parentDialog.isShowing()) {
                                parentDialog.dismiss();
                                showHistoryDialog();
                            }
                        }
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    long getDayStart(long timestamp) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    String formatTime(long timestamp) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault());
        return sdf.format(new java.util.Date(timestamp));
    }

}
