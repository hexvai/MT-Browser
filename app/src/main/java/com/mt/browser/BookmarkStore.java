package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Persists the start screen's bookmark list as JSON in SharedPreferences. */
public final class BookmarkStore implements Repositories.BookmarkRepository {

    /** One editable bookmark shown on the start screen. */
    public static final class Bookmark {
        @NonNull
        public final String id;
        @NonNull
        public String title;
        @NonNull
        public String url;
        /** Folder id, or null when the bookmark sits on the home grid. */
        @Nullable
        public String folderId;
        /** Position within its container (home grid or folder). */
        public int order;

        public Bookmark(@NonNull String id, @NonNull String title, @NonNull String url) {
            this(id, title, url, null, 0);
        }

        public Bookmark(@NonNull String id, @NonNull String title, @NonNull String url,
                        @Nullable String folderId, int order) {
            this.id = id;
            this.title = title;
            this.url = url;
            this.folderId = folderId;
            this.order = order;
        }
    }

    /** A speed-dial folder on the home grid. */
    public static final class Folder {
        @NonNull
        public final String id;
        @NonNull
        public String name;
        public int order;

        public Folder(@NonNull String id, @NonNull String name, int order) {
            this.id = id;
            this.name = name;
            this.order = order;
        }
    }

    private static final String PREFS = "mt_bookmarks";
    private static final String KEY_ITEMS = "items";
    private static final String KEY_FOLDERS = "folders";
    private static final String KEY_DEFAULTS_VERSION = "defaults_version";
    private static final int DEFAULTS_VERSION = 3;

    private final Context app;

    /** Bookmarks are per browser profile (Phase 2); default keeps legacy prefs. */
    private SharedPreferences prefs() {
        return app.getSharedPreferences(
                BrowserProfiles.prefsName(PREFS, BrowserProfiles.activeId(app)),
                Context.MODE_PRIVATE);
    }

    public BookmarkStore(@NonNull Context context) {
        app = context.getApplicationContext();
        ensureSeeded();
    }

    /** Seeds defaults for the active profile when it has no bookmark list yet. */
    void ensureSeeded() {
        SharedPreferences prefs = prefs();
        if (!prefs().contains(KEY_ITEMS)) {
            prefs().edit()
                    .putString(KEY_ITEMS, encode(defaults(app)))
                    .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
                    .apply();
        } else if (prefs().getInt(KEY_DEFAULTS_VERSION, 1) < DEFAULTS_VERSION) {
            // v3 removes the old default YouTube/Tezy shortcuts and adds Google, while
            // keeping any bookmarks the user added themselves.
            List<Bookmark> items = decode(prefs().getString(KEY_ITEMS, "[]"));
            boolean hasGoogle = false;
            for (int i = items.size() - 1; i >= 0; i--) {
                Bookmark bookmark = items.get(i);
                if ("default-youtube".equals(bookmark.id)
                        || "default-tezy".equals(bookmark.id)) {
                    items.remove(i);
                } else if (isGoogleHome(bookmark.url)) {
                    hasGoogle = true;
                }
            }
            if (!hasGoogle) {
                items.add(0, new Bookmark("default-google",
                        app.getString(R.string.bookmark_google),
                        "https://www.google.com/"));
            }
            prefs().edit()
                    .putString(KEY_ITEMS, encode(items))
                    .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
                    .apply();
        }
    }

    private static boolean isGoogleHome(@NonNull String url) {
        String value = url.trim().toLowerCase(java.util.Locale.ROOT);
        return value.equals("https://www.google.com/")
                || value.equals("https://google.com/")
                || value.equals("https://www.google.com")
                || value.equals("https://google.com")
                || value.equals("google.com");
    }

    @NonNull
    public List<Bookmark> getAll() {
        // Stored sequence; root/folder getters sort their own order space.
        return decode(prefs().getString(KEY_ITEMS, "[]"));
    }

    @NonNull
    public List<Folder> getFolders() {
        List<Folder> folders = decodeFolders(prefs().getString(KEY_FOLDERS, "[]"));
        folders.sort(java.util.Comparator.comparingInt(f -> f.order));
        return folders;
    }

    /** Bookmarks on the home grid (not inside a folder), in display order. */
    @NonNull
    public List<Bookmark> getRootBookmarks() {
        List<Bookmark> root = new ArrayList<>();
        for (Bookmark bookmark : getAll()) {
            if (bookmark.folderId == null || bookmark.folderId.isEmpty()) {
                root.add(bookmark);
            }
        }
        root.sort(java.util.Comparator.comparingInt(b -> b.order));
        return root;
    }

    @NonNull
    public List<Bookmark> getFolderBookmarks(@NonNull String folderId) {
        List<Bookmark> inside = new ArrayList<>();
        for (Bookmark bookmark : getAll()) {
            if (folderId.equals(bookmark.folderId)) {
                inside.add(bookmark);
            }
        }
        inside.sort(java.util.Comparator.comparingInt(b -> b.order));
        return inside;
    }

    /** Persists a new home-grid order (bookmark and folder ids interleaved). */
    public void reorderRoot(@NonNull List<String> entryIdsInOrder) {
        List<Bookmark> items = getAll();
        List<Folder> folders = getFolders();
        List<SpeedDial.Item> model = toModel(items, folders);
        SpeedDial.applyRootOrder(model, entryIdsInOrder);
        applyModel(items, folders, model);
        save(items);
        saveFolders(folders);
    }

    public void reorderFolder(@NonNull String folderId,
                              @NonNull List<String> bookmarkIdsInOrder) {
        List<Bookmark> items = getAll();
        List<Folder> folders = getFolders();
        List<SpeedDial.Item> model = toModel(items, folders);
        SpeedDial.applyFolderOrder(model, folderId, bookmarkIdsInOrder);
        applyModel(items, folders, model);
        save(items);
    }

    /** Creates a folder holding the given bookmarks; returns its id or null. */
    @Nullable
    public String createFolder(@NonNull String name,
                               @NonNull List<String> bookmarkIds) {
        List<Bookmark> items = getAll();
        List<Folder> folders = getFolders();
        String id = "folder-" + System.currentTimeMillis();
        for (Folder folder : folders) {
            if (folder.id.equals(id)) {
                id = id + "-1";
            }
        }
        int rootSize = getRootBookmarks().size() + folders.size();
        folders.add(new Folder(id, name, rootSize));
        List<SpeedDial.Item> model = toModel(items, folders);
        boolean moved = false;
        for (String bookmarkId : bookmarkIds) {
            moved |= SpeedDial.moveToFolder(model, bookmarkId, id);
        }
        if (!moved) {
            return null;
        }
        applyModel(items, folders, model);
        save(items);
        saveFolders(folders);
        return id;
    }

    public boolean moveToFolder(@NonNull String bookmarkId, @NonNull String folderId) {
        List<Bookmark> items = getAll();
        List<Folder> folders = getFolders();
        List<SpeedDial.Item> model = toModel(items, folders);
        if (!SpeedDial.moveToFolder(model, bookmarkId, folderId)) {
            return false;
        }
        applyModel(items, folders, model);
        save(items);
        saveFolders(folders);
        return true;
    }

    public boolean removeFromFolder(@NonNull String bookmarkId) {
        List<Bookmark> items = getAll();
        List<Folder> folders = getFolders();
        List<SpeedDial.Item> model = toModel(items, folders);
        if (!SpeedDial.removeFromFolder(model, bookmarkId)) {
            return false;
        }
        SpeedDial.cleanupEmptyFolders(model);
        applyModel(items, folders, model);
        folders.removeIf(folder -> model.stream()
                .noneMatch(item -> item.folder && item.id.equals(folder.id)));
        save(items);
        saveFolders(folders);
        return true;
    }

    public void renameFolder(@NonNull String folderId, @NonNull String name) {
        List<Folder> folders = getFolders();
        for (Folder folder : folders) {
            if (folder.id.equals(folderId)) {
                folder.name = name;
            }
        }
        saveFolders(folders);
    }

    /** Deletes a folder; its bookmarks return to the home grid. */
    public void deleteFolder(@NonNull String folderId) {
        List<Bookmark> items = getAll();
        List<Folder> folders = getFolders();
        List<SpeedDial.Item> model = toModel(items, folders);
        if (!SpeedDial.deleteFolder(model, folderId)) {
            return;
        }
        applyModel(items, folders, model);
        folders.removeIf(folder -> folder.id.equals(folderId));
        save(items);
        saveFolders(folders);
    }

    @NonNull
    private static List<SpeedDial.Item> toModel(@NonNull List<Bookmark> items,
                                                @NonNull List<Folder> folders) {
        List<SpeedDial.Item> model = new ArrayList<>();
        for (Bookmark bookmark : items) {
            model.add(new SpeedDial.Item(bookmark.id, false,
                    bookmark.folderId, bookmark.order));
        }
        for (Folder folder : folders) {
            model.add(new SpeedDial.Item(folder.id, true, null, folder.order));
        }
        return model;
    }

    private static void applyModel(@NonNull List<Bookmark> items,
                                   @NonNull List<Folder> folders,
                                   @NonNull List<SpeedDial.Item> model) {
        for (SpeedDial.Item item : model) {
            if (item.folder) {
                for (Folder folder : folders) {
                    if (folder.id.equals(item.id)) {
                        folder.order = item.order;
                    }
                }
            } else {
                for (Bookmark bookmark : items) {
                    if (bookmark.id.equals(item.id)) {
                        bookmark.folderId = item.folderId;
                        bookmark.order = item.order;
                    }
                }
            }
        }
    }

    private void saveFolders(@NonNull List<Folder> folders) {
        JSONArray array = new JSONArray();
        for (Folder folder : folders) {
            JSONObject object = new JSONObject();
            try {
                object.put("id", folder.id);
                object.put("name", folder.name);
                object.put("order", folder.order);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        prefs().edit().putString(KEY_FOLDERS, array.toString()).apply();
    }

    @NonNull
    private static List<Folder> decodeFolders(@Nullable String json) {
        List<Folder> folders = new ArrayList<>();
        if (json == null || json.isEmpty()) {
            return folders;
        }
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                String id = object.optString("id", "");
                if (id.isEmpty()) {
                    continue;
                }
                folders.add(new Folder(id, object.optString("name", "Folder"),
                        object.optInt("order", i)));
            }
        } catch (JSONException ignored) {
        }
        return folders;
    }

    public void add(@NonNull String title, @NonNull String url) {
        List<Bookmark> items = getAll();
        items.add(new Bookmark(newId(items), title, url, null,
                getRootBookmarks().size() + getFolders().size()));
        save(items);
    }

    public void update(@NonNull String id, @NonNull String title, @NonNull String url) {
        List<Bookmark> items = getAll();
        for (Bookmark bookmark : items) {
            if (bookmark.id.equals(id)) {
                bookmark.title = title;
                bookmark.url = url;
                break;
            }
        }
        save(items);
    }

    public void remove(@NonNull String id) {
        List<Bookmark> items = getAll();
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).id.equals(id)) {
                items.remove(i);
            }
        }
        save(items);
        List<Folder> folders = getFolders();
        List<SpeedDial.Item> model = toModel(items, folders);
        if (SpeedDial.cleanupEmptyFolders(model)) {
            folders.removeIf(folder -> model.stream()
                    .noneMatch(item -> item.folder && item.id.equals(folder.id)));
            saveFolders(folders);
        }
    }

    /**
     * Merges imported bookmarks into the existing list, skipping URLs that are already
     * present. Returns how many new bookmarks were added.
     */
    public int importBookmarks(@NonNull List<Bookmark> incoming) {
        List<Bookmark> items = getAll();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Bookmark bookmark : items) {
            seen.add(urlKey(bookmark.url));
        }
        int added = 0;
        for (Bookmark bookmark : incoming) {
            if (bookmark == null) {
                continue;
            }
            String url = bookmark.url == null ? "" : bookmark.url.trim();
            if (url.isEmpty()) {
                continue;
            }
            if (!seen.add(urlKey(url))) {
                continue;
            }
            String title = bookmark.title == null ? "" : bookmark.title.trim();
            if (title.isEmpty()) {
                title = url;
            }
            items.add(new Bookmark(newId(items), title, url));
            added++;
        }
        if (added > 0) {
            save(items);
        }
        return added;
    }

    @NonNull
    private static String urlKey(@NonNull String url) {
        String key = url.trim().toLowerCase(java.util.Locale.ROOT);
        int end = key.length();
        while (end > 0 && key.charAt(end - 1) == '/') {
            end--;
        }
        return key.substring(0, end);
    }

    private void save(@NonNull List<Bookmark> items) {
        prefs().edit().putString(KEY_ITEMS, encode(items)).apply();
    }

    @NonNull
    private static List<Bookmark> defaults(@NonNull Context context) {
        List<Bookmark> items = new ArrayList<>();
        items.add(new Bookmark("default-google",
                context.getString(R.string.bookmark_google), "https://www.google.com/"));
        items.add(new Bookmark("default-facebook",
                context.getString(R.string.bookmark_facebook), "https://www.facebook.com/"));
        items.add(new Bookmark("default-instagram",
                context.getString(R.string.bookmark_instagram), "https://www.instagram.com/"));
        return items;
    }

    @NonNull
    private static String newId(@NonNull List<Bookmark> items) {
        long base = System.currentTimeMillis();
        String id = "bm-" + base;
        boolean clash;
        do {
            clash = false;
            for (Bookmark bookmark : items) {
                if (bookmark.id.equals(id)) {
                    base++;
                    id = "bm-" + base;
                    clash = true;
                    break;
                }
            }
        } while (clash);
        return id;
    }

    @NonNull
    private static String encode(@NonNull List<Bookmark> items) {
        JSONArray array = new JSONArray();
        for (Bookmark bookmark : items) {
            JSONObject object = new JSONObject();
            try {
                object.put("id", bookmark.id);
                object.put("title", bookmark.title);
                object.put("url", bookmark.url);
                if (bookmark.folderId != null && !bookmark.folderId.isEmpty()) {
                    object.put("folderId", bookmark.folderId);
                }
                object.put("order", bookmark.order);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        return array.toString();
    }

    @NonNull
    private static List<Bookmark> decode(@Nullable String json) {
        List<Bookmark> items = new ArrayList<>();
        if (json == null || json.isEmpty()) {
            return items;
        }
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                String id = object.optString("id", "");
                String title = object.optString("title", "");
                String url = object.optString("url", "");
                if (id.isEmpty() || url.isEmpty()) {
                    continue;
                }
                String folderId = object.optString("folderId", "");
                // Migration: bookmarks saved before folders/order existed keep
                // their stored sequence as the home-grid order.
                items.add(new Bookmark(id, title.isEmpty() ? url : title, url,
                        folderId.isEmpty() ? null : folderId,
                        object.optInt("order", items.size())));
            }
        } catch (JSONException ignored) {
        }
        return items;
    }
}