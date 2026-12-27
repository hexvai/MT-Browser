package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persisted per-origin camera/mic/location decisions. Private-tab decisions
 * live only in the session map and are cleared with the private session.
 */
final class SitePermissionStore {

    private static final String PREFS = "mt_site_permissions";
    private static final String KEY_SITES = "sites";

    private final SharedPreferences prefs;
    private final Map<String, SitePermissions.Site> session = new LinkedHashMap<>();

    SitePermissionStore(@NonNull Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    int state(@NonNull String origin, @NonNull String permission, boolean incognito) {
        if (incognito) {
            return SitePermissions.state(session, origin, permission);
        }
        return SitePermissions.state(load(), origin, permission);
    }

    void set(@NonNull String origin, @NonNull String permission, int state,
             boolean incognito) {
        if (incognito) {
            SitePermissions.set(session, origin, permission, state,
                    System.currentTimeMillis());
            return;
        }
        Map<String, SitePermissions.Site> sites = load();
        SitePermissions.set(sites, origin, permission, state,
                System.currentTimeMillis());
        save(sites);
    }

    @NonNull
    List<SitePermissions.Site> sites() {
        List<SitePermissions.Site> list = new ArrayList<>(load().values());
        list.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return list;
    }

    void revokeSite(@NonNull String origin) {
        Map<String, SitePermissions.Site> sites = load();
        sites.remove(origin);
        save(sites);
        session.remove(origin);
    }

    void revokeAll() {
        prefs.edit().remove(KEY_SITES).apply();
        session.clear();
    }

    void clearSession() {
        session.clear();
    }

    @NonNull
    private Map<String, SitePermissions.Site> load() {
        Map<String, SitePermissions.Site> sites = new LinkedHashMap<>();
        String json = prefs.getString(KEY_SITES, "[]");
        try {
            JSONArray array = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                String origin = object.optString("origin", "");
                if (origin.isEmpty()) {
                    continue;
                }
                SitePermissions.Site site = new SitePermissions.Site(origin);
                site.updatedAt = object.optLong("updatedAt", 0L);
                for (String permission : SitePermissions.ALL) {
                    int state = object.optInt(permission, SitePermissions.ASK);
                    if (state != SitePermissions.ASK) {
                        site.states.put(permission, state);
                    }
                }
                if (!site.isEmpty()) {
                    sites.put(origin, site);
                }
            }
        } catch (JSONException ignored) {
        }
        return sites;
    }

    private void save(@NonNull Map<String, SitePermissions.Site> sites) {
        JSONArray array = new JSONArray();
        for (SitePermissions.Site site : sites.values()) {
            JSONObject object = new JSONObject();
            try {
                object.put("origin", site.origin);
                object.put("updatedAt", site.updatedAt);
                for (Map.Entry<String, Integer> entry : site.states.entrySet()) {
                    object.put(entry.getKey(), entry.getValue());
                }
            } catch (JSONException ignored) {
                continue;
            }
            array.put(object);
        }
        prefs.edit().putString(KEY_SITES, array.toString()).apply();
    }
}
