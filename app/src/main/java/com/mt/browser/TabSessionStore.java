package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Persists tab groups, the normal-tab session and recently closed tabs. */
final class TabSessionStore {

    private static final String PREFS = "mt_tab_session";
    private static final String KEY_GROUPS = "groups";
    private static final String KEY_TABS = "tabs";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_CLOSED = "recently_closed";
    private static final String KEY_NAMED = "named_sessions";

    private final SharedPreferences prefs;
    private final Context app;

    TabSessionStore(@NonNull Context context) {
        app = context.getApplicationContext();
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Session keys are per browser profile (Phase 2); default keeps legacy keys. */
    private String key(String base) {
        return base + BrowserProfiles.suffix(BrowserProfiles.activeId(app));
    }

    @NonNull
    List<TabSession.Group> groups() {
        List<TabSession.Group> groups = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString(key(KEY_GROUPS), "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null || object.optString("id", "").isEmpty()) {
                    continue;
                }
                groups.add(new TabSession.Group(object.optString("id"),
                        object.optString("name", "Group"),
                        object.optInt("color", TabSession.GROUP_COLORS[0]),
                        object.optBoolean("collapsed", false)));
            }
        } catch (JSONException ignored) {
        }
        return groups;
    }

    void saveGroups(@NonNull List<TabSession.Group> groups) {
        JSONArray array = new JSONArray();
        for (TabSession.Group group : groups) {
            JSONObject object = new JSONObject();
            try {
                object.put("id", group.id);
                object.put("name", group.name);
                object.put("color", group.color);
                object.put("collapsed", group.collapsed);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        prefs.edit().putString(key(KEY_GROUPS), array.toString()).apply();
    }

    void saveSession(@NonNull List<TabSession.Entry> entries, int activeIndex) {
        JSONArray array = new JSONArray();
        for (TabSession.Entry entry : entries) {
            JSONObject object = new JSONObject();
            try {
                object.put("url", entry.url);
                object.put("title", entry.title);
                object.put("start", entry.start);
                object.put("desktop", entry.desktop);
                object.put("pinned", entry.pinned);
                if (entry.groupId != null) {
                    object.put("groupId", entry.groupId);
                }
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        prefs.edit().putString(key(KEY_TABS), array.toString())
                .putInt(key(KEY_ACTIVE), activeIndex).apply();
    }

    @NonNull
    List<TabSession.Entry> session() {
        List<TabSession.Entry> entries = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString(key(KEY_TABS), "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                TabSession.Entry entry = new TabSession.Entry();
                entry.url = object.optString("url", "");
                entry.title = object.optString("title", "");
                entry.start = object.optBoolean("start", entry.url.isEmpty());
                entry.desktop = object.optBoolean("desktop", false);
                entry.pinned = object.optBoolean("pinned", false);
                String groupId = object.optString("groupId", "");
                entry.groupId = groupId.isEmpty() ? null : groupId;
                entries.add(entry);
            }
        } catch (JSONException ignored) {
        }
        return entries;
    }

    int activeIndex() {
        return prefs.getInt(key(KEY_ACTIVE), 0);
    }

    @NonNull
    List<TabSession.Closed> recentlyClosed() {
        List<TabSession.Closed> closed = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString(key(KEY_CLOSED), "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                TabSession.Closed entry = new TabSession.Closed();
                entry.url = object.optString("url", "");
                entry.title = object.optString("title", "");
                entry.closedAt = object.optLong("closedAt", 0L);
                if (!entry.url.isEmpty()) {
                    closed.add(entry);
                }
            }
        } catch (JSONException ignored) {
        }
        return closed;
    }

    void saveRecentlyClosed(@NonNull List<TabSession.Closed> closed) {
        JSONArray array = new JSONArray();
        for (TabSession.Closed entry : closed) {
            JSONObject object = new JSONObject();
            try {
                object.put("url", entry.url);
                object.put("title", entry.title);
                object.put("closedAt", entry.closedAt);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        prefs.edit().putString(key(KEY_CLOSED), array.toString()).apply();
    }

    void clearRecentlyClosed() {
        prefs.edit().remove(key(KEY_CLOSED)).apply();
    }

    // ---- Named sessions (per profile; normal tabs only) ----

    @NonNull
    java.util.List<TabSession.NamedSession> namedSessions() {
        java.util.List<TabSession.NamedSession> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString(key(KEY_NAMED), "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null || object.optString("id", "").isEmpty()) {
                    continue;
                }
                TabSession.NamedSession session = new TabSession.NamedSession();
                session.id = object.optString("id");
                session.name = object.optString("name", "Session");
                session.createdAt = object.optLong("createdAt", 0L);
                JSONArray tabs = object.optJSONArray("tabs");
                if (tabs != null) {
                    for (int j = 0; j < tabs.length(); j++) {
                        JSONObject tab = tabs.optJSONObject(j);
                        if (tab == null) {
                            continue;
                        }
                        TabSession.Entry entry = new TabSession.Entry();
                        entry.url = tab.optString("url", "");
                        entry.title = tab.optString("title", "");
                        entry.start = tab.optBoolean("start", entry.url.isEmpty());
                        entry.desktop = tab.optBoolean("desktop", false);
                        entry.pinned = tab.optBoolean("pinned", false);
                        String groupId = tab.optString("groupId", "");
                        entry.groupId = groupId.isEmpty() ? null : groupId;
                        session.entries.add(entry);
                    }
                }
                out.add(session);
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    void saveNamedSessions(@NonNull java.util.List<TabSession.NamedSession> sessions) {
        JSONArray array = new JSONArray();
        for (TabSession.NamedSession session : sessions) {
            JSONObject object = new JSONObject();
            try {
                object.put("id", session.id);
                object.put("name", session.name);
                object.put("createdAt", session.createdAt);
                JSONArray tabs = new JSONArray();
                for (TabSession.Entry entry : session.entries) {
                    JSONObject tab = new JSONObject();
                    tab.put("url", entry.url);
                    tab.put("title", entry.title);
                    tab.put("start", entry.start);
                    tab.put("desktop", entry.desktop);
                    tab.put("pinned", entry.pinned);
                    if (entry.groupId != null) {
                        tab.put("groupId", entry.groupId);
                    }
                    tabs.put(tab);
                }
                object.put("tabs", tabs);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        prefs.edit().putString(key(KEY_NAMED), array.toString()).apply();
    }
}
