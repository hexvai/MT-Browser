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
public final class BookmarkStore {

    /** One editable bookmark shown on the start screen. */
    public static final class Bookmark {
        @NonNull
        public final String id;
        @NonNull
        public String title;
        @NonNull
        public String url;

        public Bookmark(@NonNull String id, @NonNull String title, @NonNull String url) {
            this.id = id;
            this.title = title;
            this.url = url;
        }
    }

    private static final String PREFS = "mt_bookmarks";
    private static final String KEY_ITEMS = "items";
    private static final String KEY_DEFAULTS_VERSION = "defaults_version";
    private static final int DEFAULTS_VERSION = 3;

    private final SharedPreferences prefs;

    public BookmarkStore(@NonNull Context context) {
        Context app = context.getApplicationContext();
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.contains(KEY_ITEMS)) {
            prefs.edit()
                    .putString(KEY_ITEMS, encode(defaults(app)))
                    .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
                    .apply();
        } else if (prefs.getInt(KEY_DEFAULTS_VERSION, 1) < DEFAULTS_VERSION) {
            // v3 removes the old default YouTube/Tezy shortcuts and adds Google, while
            // keeping any bookmarks the user added themselves.
            List<Bookmark> items = decode(prefs.getString(KEY_ITEMS, "[]"));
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
            prefs.edit()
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
        return decode(prefs.getString(KEY_ITEMS, "[]"));
    }

    public void add(@NonNull String title, @NonNull String url) {
        List<Bookmark> items = getAll();
        items.add(new Bookmark(newId(items), title, url));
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
        prefs.edit().putString(KEY_ITEMS, encode(items)).apply();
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
                items.add(new Bookmark(id, title.isEmpty() ? url : title, url));
            }
        } catch (JSONException ignored) {
        }
        return items;
    }
}