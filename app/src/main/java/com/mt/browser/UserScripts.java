package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** User scripts storage. App-private prefs; backup is disabled app-wide. */
final class UserScripts {
    static final class Script {
        String id;
        String name = "";
        String pattern = "";
        String js = "";
        String css = "";
        boolean enabled = true;
        boolean atStart = true;
        boolean allowPrivate;
    }

    private final SharedPreferences prefs;

    UserScripts(@NonNull Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences("mt_user_scripts", Context.MODE_PRIVATE);
    }

    @NonNull
    List<Script> all() {
        List<Script> scripts = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString("scripts", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) continue;
                Script script = new Script();
                script.id = o.optString("id", "s" + i);
                script.name = o.optString("name", "");
                script.pattern = o.optString("pattern", "");
                script.js = o.optString("js", "");
                script.css = o.optString("css", "");
                script.enabled = o.optBoolean("enabled", true);
                script.atStart = o.optBoolean("atStart", true);
                script.allowPrivate = o.optBoolean("allowPrivate", false);
                scripts.add(script);
            }
        } catch (Exception ignored) {}
        return scripts;
    }

    void save(@NonNull List<Script> scripts) {
        JSONArray array = new JSONArray();
        for (Script script : scripts) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", script.id);
                o.put("name", script.name);
                o.put("pattern", script.pattern);
                o.put("js", cap(script.js));
                o.put("css", cap(script.css));
                o.put("enabled", script.enabled);
                o.put("atStart", script.atStart);
                o.put("allowPrivate", script.allowPrivate);
            } catch (Exception ignored) { continue; }
            array.put(o);
        }
        prefs.edit().putString("scripts", array.toString()).apply();
    }

    private static String cap(@Nullable String value) {
        if (value == null) return "";
        return value.length() > UserScriptRules.MAX_SCRIPT_CHARS
                ? value.substring(0, UserScriptRules.MAX_SCRIPT_CHARS) : value;
    }

    /** JS wrapper: each script runs only when its pattern matches the page. */
    @NonNull
    String buildJs(boolean atStart, boolean incognito) {
        StringBuilder out = new StringBuilder();
        out.append("(function(){try{var h=location.hostname.toLowerCase(),u=location.href.toLowerCase();")
           .append("function m(p){p=p.toLowerCase();")
           .append("if(p.indexOf('*.')===0){var s=p.slice(1);return h.endsWith(s)||h===p.slice(2);}")
           .append("if(p.indexOf('/')>=0)return u.indexOf(p.replace(/\\*/g,''))>=0;")
           .append("return h===p||h.endsWith('.'+p);}");
        for (Script script : all()) {
            if (!script.enabled || script.atStart != atStart) continue;
            if (incognito && !script.allowPrivate) continue;
            if (script.pattern.trim().isEmpty()) continue;
            out.append("if(m(").append(JSONObject.quote(script.pattern.trim())).append(")){try{");
            if (!script.css.trim().isEmpty()) {
                out.append("var st=document.createElement('style');st.textContent=")
                   .append(JSONObject.quote(script.css))
                   .append(";(document.head||document.documentElement).appendChild(st);");
            }
            out.append(script.js).append("}catch(e){}}");
        }
        out.append("}catch(e){}})();");
        return out.toString();
    }

    boolean anyActive(@Nullable String url, boolean incognito) {
        if (url == null) return false;
        for (Script script : all()) {
            if (script.enabled && (!incognito || script.allowPrivate)
                    && UserScriptRules.matches(script.pattern, url)) {
                return true;
            }
        }
        return false;
    }
}
