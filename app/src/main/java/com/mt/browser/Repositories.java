package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.List;

/**
 * Storage-layer boundaries (Phase 0). UI/browser code depends on these
 * interfaces; the concrete stores own persistence details
 * (BookmarkStore = SharedPreferences JSON, HistoryStore = SQLite).
 * Settings storage boundary is BrowserSettings; downloads boundary is
 * FastDownloadManager (facade over DownloadEngine/Store/Service) with its
 * Listener; media detection boundary is MediaSniffer.Listener/CookieProvider.
 */
final class Repositories {

    private Repositories() {
    }

    interface BookmarkRepository {
        List<BookmarkStore.Bookmark> getAll();

        List<BookmarkStore.Folder> getFolders();

        List<BookmarkStore.Bookmark> getRootBookmarks();

        List<BookmarkStore.Bookmark> getFolderBookmarks(@NonNull String folderId);

        void reorderRoot(@NonNull List<String> entryIdsInOrder);

        void reorderFolder(@NonNull String folderId, @NonNull List<String> bookmarkIdsInOrder);

        String createFolder(@NonNull String name, @NonNull List<String> bookmarkIds);

        boolean moveToFolder(@NonNull String bookmarkId, @NonNull String folderId);

        boolean removeFromFolder(@NonNull String bookmarkId);

        void renameFolder(@NonNull String folderId, @NonNull String name);

        void deleteFolder(@NonNull String folderId);

        void add(@NonNull String title, @NonNull String url);

        void update(@NonNull String id, @NonNull String title, @NonNull String url);

        void remove(@NonNull String id);

        int importBookmarks(@NonNull List<BookmarkStore.Bookmark> incoming);
    }

    interface HistoryRepository {
        void addVisit(@NonNull String title, @NonNull String url, boolean incognito);

        void getHistoryPage(int limit, int offset,
                            @NonNull HistoryStore.HistoryCallback<List<HistoryStore.GroupedHistory>> callback);

        void getAllHistory(
                @NonNull HistoryStore.HistoryCallback<List<HistoryStore.GroupedHistory>> callback);

        void searchHistory(@NonNull String query,
                           @NonNull HistoryStore.HistoryCallback<List<HistoryStore.HistoryItem>> callback);

        void getHistoryForExport(
                @NonNull HistoryStore.HistoryCallback<List<HistoryStore.HistoryItem>> callback);

        void importHistoryItems(@NonNull List<HistoryStore.HistoryItem> incoming,
                                @NonNull HistoryStore.HistoryCallback<Integer> callback);

        void deleteItem(long id, @Nullable HistoryStore.HistoryCallback<Boolean> callback);

        void clearAll(@Nullable HistoryStore.HistoryCallback<Boolean> callback);

        void clearRange(long fromTime, long toTime,
                        @Nullable HistoryStore.HistoryCallback<Boolean> callback);

        void shutdown();
    }
}
