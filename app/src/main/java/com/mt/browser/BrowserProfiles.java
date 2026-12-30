package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Browser profile registry (Phase 2).
 *
 * <p>Built-in profiles: {@code default} (the existing data, Chromium's Default
 * WebView profile) and {@code private} (the existing incognito profile, never
 * persisted as the active profile). Custom profiles get their own WebView
 * profile ({@code mt_profile_<id>}) when the provider supports MULTI_PROFILE,
 * plus namespaced bookmarks/history/settings/session/stats regardless.
 *
 * <p>When MULTI_PROFILE is unavailable the namespaces still separate, but
 * cookies and web storage are shared with the default profile — the UI must
 * say so and never claim isolation (see {@link #isolationNote}).
 */
final class BrowserProfiles {

    static final String DEFAULT_ID = "default";
    static final String PRIVATE_ID = "private";
    private static final String PREFS = "mt_profiles";
    private static final String KEY_LIST = "profiles";
    private static final String KEY_ACTIVE = "active";
    static final int MAX_PROFILES = 8;
    static final int MAX_NAME = 40;

    static final class Profile {
        final String id;
        String name;
        final boolean builtin;

        Profile(String id, String name, boolean builtin) {
            this.id = id;
            this.name = name;
            this.builtin = builtin;
        }
    }

    private static List<Profile> cache;
    private static String activeCache;

    private BrowserProfiles() {
    }

    // ---- pure helpers (unit-tested) ----

    /** Storage namespace suffix: default keeps the legacy names, others are suffixed. */
    @NonNull
    static String suffix(@Nullable String profileId) {
        if (profileId == null || DEFAULT_ID.equals(profileId)
                || PRIVATE_ID.equals(profileId)) {
            return "";
        }
        return "_" + profileId;
    }

    @NonNull
    static String prefsName(@NonNull String base, @Nullable String profileId) {
        return base + suffix(profileId);
    }

    /** Chromium profile name for a profile id, or null for the Default profile. */
    @Nullable
    static String webProfileName(@Nullable String profileId) {
        if (profileId == null || DEFAULT_ID.equals(profileId)) {
            return null;
        }
        if (PRIVATE_ID.equals(profileId)) {
            return IncognitoProfile.PROFILE_NAME;
        }
        return "mt_profile_" + profileId;
    }

    static boolean isBuiltin(@Nullable String id) {
        return DEFAULT_ID.equals(id) || PRIVATE_ID.equals(id);
    }

    /** Sanitizes a user-entered profile name; empty result means invalid. */
    @NonNull
    static String cleanName(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String name = raw.trim().replaceAll("\\s+", " ");
        if (name.length() > MAX_NAME) {
            name = name.substring(0, MAX_NAME).trim();
        }
        return name;
    }

    static boolean nameTaken(@NonNull List<Profile> profiles, @NonNull String name,
                             @Nullable String exceptId) {
        for (Profile p : profiles) {
            if (!p.id.equals(exceptId)
                    && p.name.toLowerCase(Locale.ROOT)
                            .equals(name.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** Honest isolation wording for the current device capability. */
    @NonNull
    static String isolationNote(boolean multiProfileSupported) {
        return multiProfileSupported
                ? "Each profile has separate cookies, web storage, bookmarks, "
                        + "history, settings and tabs on this device."
                : "WebView on this device does not support isolated profiles; "
                        + "bookmarks, history, settings and tabs are separate, "
                        + "but cookies and website storage are shared between profiles.";
    }

    // ---- registry ----

    @NonNull
    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @NonNull
    static synchronized List<Profile> list(@NonNull Context context) {
        if (cache == null) {
            cache = new ArrayList<>();
            cache.add(new Profile(DEFAULT_ID, "Default", true));
            cache.add(new Profile(PRIVATE_ID, "Private", true));
            try {
                JSONArray array = new JSONArray(
                        prefs(context).getString(KEY_LIST, "[]"));
                for (int i = 0; i < array.length(); i++) {
                    JSONObject o = array.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    String id = o.optString("id", "");
                    String name = cleanName(o.optString("name", ""));
                    if (!id.isEmpty() && !name.isEmpty() && !isBuiltin(id)) {
                        cache.add(new Profile(id, name, false));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return new ArrayList<>(cache);
    }

    @Nullable
    static synchronized Profile byId(@NonNull Context context, @Nullable String id) {
        if (id == null) {
            return null;
        }
        for (Profile p : list(context)) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        return null;
    }

    /** Active normal profile id (never private; private is a tab mode). */
    @NonNull
    static synchronized String activeId(@NonNull Context context) {
        if (activeCache == null) {
            String saved = prefs(context).getString(KEY_ACTIVE, DEFAULT_ID);
            activeCache = byId(context, saved) != null
                    && !PRIVATE_ID.equals(saved) ? saved : DEFAULT_ID;
        }
        return activeCache;
    }

    static synchronized void setActive(@NonNull Context context, @NonNull String id) {
        if (PRIVATE_ID.equals(id) || byId(context, id) == null) {
            return;
        }
        activeCache = id;
        prefs(context).edit().putString(KEY_ACTIVE, id).apply();
    }

    /** Creates a custom profile; returns it or null when invalid/full/duplicate. */
    @Nullable
    static synchronized Profile create(@NonNull Context context, @Nullable String rawName) {
        String name = cleanName(rawName);
        List<Profile> profiles = list(context);
        if (name.isEmpty() || nameTaken(profiles, name, null)
                || profiles.size() - 2 >= MAX_PROFILES) {
            return null;
        }
        String id = "p" + Long.toString(System.currentTimeMillis(), 36);
        while (byId(context, id) != null) {
            id = id + "x";
        }
        Profile profile = new Profile(id, name, false);
        cache.add(profile);
        save(context);
        return profile;
    }

    static synchronized boolean rename(@NonNull Context context, @NonNull String id,
                                       @Nullable String rawName) {
        String name = cleanName(rawName);
        Profile profile = byId(context, id);
        if (profile == null || profile.builtin || name.isEmpty()
                || nameTaken(list(context), name, id)) {
            return false;
        }
        for (Profile p : cache) {
            if (p.id.equals(id)) {
                p.name = name;
            }
        }
        save(context);
        return true;
    }

    /** Removes a custom profile from the registry (data deletion is the caller's job). */
    static synchronized boolean remove(@NonNull Context context, @NonNull String id) {
        if (isBuiltin(id)) {
            return false;
        }
        list(context);
        boolean removed = cache.removeIf(p -> p.id.equals(id));
        if (removed) {
            if (id.equals(activeCache)) {
                activeCache = DEFAULT_ID;
                prefs(context).edit().putString(KEY_ACTIVE, DEFAULT_ID).apply();
            }
            save(context);
        }
        return removed;
    }

    private static void save(@NonNull Context context) {
        JSONArray array = new JSONArray();
        for (Profile p : cache) {
            if (p.builtin) {
                continue;
            }
            try {
                array.put(new JSONObject().put("id", p.id).put("name", p.name));
            } catch (Exception ignored) {
            }
        }
        prefs(context).edit().putString(KEY_LIST, array.toString()).apply();
    }

    /** Test hook: forget in-memory state. */
    static synchronized void resetCacheForTest() {
        cache = null;
        activeCache = null;
    }
}
