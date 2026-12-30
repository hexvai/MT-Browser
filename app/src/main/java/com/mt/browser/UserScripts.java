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
 * Userscript storage + injection wrapper builder. Local only, app-private
 * prefs; backup is disabled app-wide. Scripts are untrusted code: the
 * wrapper gates on the match rules, guards against duplicate execution per
 * document, and only exposes the GM APIs the script declared via @grant.
 * GM write-back goes through {@link UserScriptBridge} with a per-install
 * token; no privileged native method is handed to the page directly.
 */
final class UserScripts {
    static final int MAX_SOURCE_CHARS = 512_000;
    static final int MAX_STORAGE_VALUE_CHARS = 64_000;
    static final int MAX_STORAGE_KEYS = 200;
    static final int MAX_LOG_ENTRIES = 100;

    static final class Script {
        String id;
        String source = "";
        /** Legacy CSS kept from the pre-metadata format; injected as a style. */
        String css = "";
        boolean enabled = true;
        boolean allowPrivate;
        String installedFrom = "";
        final List<String> extraAllow = new ArrayList<>();
        final List<String> extraDeny = new ArrayList<>();
        private UserScriptMeta.Meta cachedMeta;

        @NonNull
        UserScriptMeta.Meta meta() {
            if (cachedMeta == null) cachedMeta = UserScriptMeta.parse(source);
            return cachedMeta;
        }

        void setSource(String value) {
            source = value == null ? "" : value;
            cachedMeta = null;
        }

        boolean shouldRun(String url, boolean incognito) {
            return enabled && (!incognito || allowPrivate)
                    && UserScriptMeta.shouldRun(meta(), url, extraAllow, extraDeny);
        }
    }

    static final class LogEntry {
        long time;
        String level = "log";
        String message = "";
        String host = "";
    }

    private final SharedPreferences prefs;

    UserScripts(@NonNull Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences("mt_user_scripts", Context.MODE_PRIVATE);
    }

    @NonNull
    synchronized List<Script> all() {
        List<Script> scripts = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString("scripts", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) continue;
                Script script = new Script();
                script.id = o.optString("id", "s" + i);
                script.enabled = o.optBoolean("enabled", true);
                script.allowPrivate = o.optBoolean("allowPrivate", false);
                script.css = o.optString("css", "");
                script.installedFrom = o.optString("installedFrom", "");
                script.extraAllow.addAll(UserScriptMeta.splitList(o.optString("extraAllow", "")));
                script.extraDeny.addAll(UserScriptMeta.splitList(o.optString("extraDeny", "")));
                String source = o.optString("source", "");
                if (source.isEmpty() && o.has("js")) {
                    // Migration from the pre-metadata format: synthesize a
                    // metadata block, preserving enabled/private flags.
                    source = migrateLegacy(o);
                }
                script.setSource(source);
                scripts.add(script);
            }
        } catch (Exception ignored) {}
        return scripts;
    }

    private static String migrateLegacy(JSONObject o) {
        String name = o.optString("name", "").trim();
        String pattern = o.optString("pattern", "").trim();
        String js = o.optString("js", "");
        boolean atStart = o.optBoolean("atStart", true);
        StringBuilder out = new StringBuilder();
        out.append("// ==UserScript==\n");
        out.append("// @name        ").append(name.isEmpty() ? "Migrated script" : name).append('\n');
        out.append("// @namespace   mt-browser.legacy\n");
        out.append("// @version     1.0\n");
        out.append("// @match       ").append(legacyMatch(pattern)).append('\n');
        out.append("// @run-at      ").append(atStart ? "document-start" : "document-idle").append('\n');
        out.append("// @grant       none\n");
        out.append("// ==/UserScript==\n\n");
        out.append(js);
        return out.toString();
    }

    private static String legacyMatch(String pattern) {
        String p = pattern.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return "*://*/*";
        if (p.contains("://")) return p.endsWith("/*") ? p : p + "*";
        if (p.contains("/")) return "*://*" + (p.startsWith("/") ? p : "/" + p) + "*";
        if (p.startsWith("*.")) return "*://" + p + "/*";
        return "*://*." + p + "/*";
    }

    synchronized void save(@NonNull List<Script> scripts) {
        JSONArray array = new JSONArray();
        for (Script script : scripts) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", script.id);
                o.put("source", cap(script.source, MAX_SOURCE_CHARS));
                o.put("css", cap(script.css, MAX_SOURCE_CHARS));
                o.put("enabled", script.enabled);
                o.put("allowPrivate", script.allowPrivate);
                o.put("installedFrom", script.installedFrom);
                o.put("extraAllow", UserScriptMeta.joinList(script.extraAllow));
                o.put("extraDeny", UserScriptMeta.joinList(script.extraDeny));
            } catch (Exception ignored) { continue; }
            array.put(o);
        }
        prefs.edit().putString("scripts", array.toString()).apply();
    }

    @Nullable
    Script byId(@Nullable String id) {
        if (id == null) return null;
        for (Script script : all()) {
            if (id.equals(script.id)) return script;
        }
        return null;
    }

    /** Install or update-in-place by @name+@namespace identity. Returns the script. */
    @NonNull
    synchronized Script install(@NonNull String source, @NonNull String installedFrom) {
        List<Script> scripts = all();
        UserScriptMeta.Meta meta = UserScriptMeta.parse(source);
        Script target = null;
        if (!meta.name.isEmpty()) {
            for (Script script : scripts) {
                if (script.meta().identity().equals(meta.identity())) {
                    target = script;
                    break;
                }
            }
        }
        if (target == null) {
            target = new Script();
            target.id = "s" + System.currentTimeMillis() + "_"
                    + Integer.toHexString(source.hashCode() & 0xFFFF);
            scripts.add(target);
        }
        target.setSource(cap(source, MAX_SOURCE_CHARS));
        target.installedFrom = installedFrom;
        save(scripts);
        return target;
    }

    synchronized void delete(@NonNull Script script) {
        List<Script> scripts = all();
        scripts.removeIf(s -> s.id != null && s.id.equals(script.id));
        save(scripts);
        prefs.edit().remove("storage_" + script.id)
                .remove("logs_" + script.id).apply();
    }

    // ---- per-script storage (GM_setValue etc.) ----

    @NonNull
    synchronized JSONObject storage(@NonNull String scriptId) {
        try {
            return new JSONObject(prefs.getString("storage_" + scriptId, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    synchronized boolean storageSet(@NonNull String scriptId, @NonNull String key,
                                    @NonNull String valueJson) {
        if (key.isEmpty() || key.length() > 256
                || valueJson.length() > MAX_STORAGE_VALUE_CHARS) return false;
        JSONObject store = storage(scriptId);
        if (!store.has(key) && store.length() >= MAX_STORAGE_KEYS) return false;
        try {
            store.put(key, new org.json.JSONTokener(valueJson).nextValue());
        } catch (Exception e) {
            return false;
        }
        prefs.edit().putString("storage_" + scriptId, store.toString()).apply();
        return true;
    }

    synchronized void storageDelete(@NonNull String scriptId, @NonNull String key) {
        JSONObject store = storage(scriptId);
        store.remove(key);
        prefs.edit().putString("storage_" + scriptId, store.toString()).apply();
    }

    synchronized void storageClear(@NonNull String scriptId) {
        prefs.edit().remove("storage_" + scriptId).apply();
    }

    // ---- per-script logs ----

    synchronized void appendLog(@NonNull String scriptId, @NonNull String level,
                                @NonNull String message, @NonNull String host) {
        try {
            JSONArray array = new JSONArray(prefs.getString("logs_" + scriptId, "[]"));
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("level", level);
            o.put("msg", cap(message, 2000));
            o.put("host", cap(host, 256));
            array.put(o);
            while (array.length() > MAX_LOG_ENTRIES) array.remove(0);
            prefs.edit().putString("logs_" + scriptId, array.toString()).apply();
        } catch (Exception ignored) {}
    }

    @NonNull
    synchronized List<LogEntry> logs(@NonNull String scriptId) {
        List<LogEntry> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString("logs_" + scriptId, "[]"));
            for (int i = array.length() - 1; i >= 0; i--) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) continue;
                LogEntry entry = new LogEntry();
                entry.time = o.optLong("t", 0);
                entry.level = o.optString("level", "log");
                entry.message = o.optString("msg", "");
                entry.host = o.optString("host", "");
                out.add(entry);
            }
        } catch (Exception ignored) {}
        return out;
    }

    synchronized void clearLogs(@NonNull String scriptId) {
        prefs.edit().remove("logs_" + scriptId).apply();
    }

    private static String cap(@Nullable String value, int max) {
        if (value == null) return "";
        return value.length() > max ? value.substring(0, max) : value;
    }

    // ---- injection wrapper ----

    /**
     * JS that runs one script: match gate (mirrors the native engine for
     * document-start, where origin rules only carry scheme+host), duplicate
     * guard per script+document URL, GM shim for granted APIs only, error
     * reporting to the per-script log. The bridge token stays in this
     * closure; the page gets no native object of its own.
     */
    @NonNull
    String buildWrapper(@NonNull Script script, @NonNull String token) {
        UserScriptMeta.Meta meta = script.meta();
        StringBuilder out = new StringBuilder();
        out.append("(function(){try{");
        out.append("var __id=").append(JSONObject.quote(script.id)).append(';');
        out.append("var __tok=").append(JSONObject.quote(token)).append(';');
        // Match gate.
        out.append("var __m=").append(jsonArray(meta.matches)).append(';');
        out.append("var __i=").append(jsonArray(meta.includes)).append(';');
        out.append("var __x=").append(jsonArray(meta.excludes)).append(';');
        out.append("var __allow=").append(jsonArray(script.extraAllow)).append(';');
        out.append("var __deny=").append(jsonArray(script.extraDeny)).append(';');
        out.append(MATCHER_JS);
        out.append("if(!__mtUsShouldRun(__m,__i,__x,__allow,__deny))return;");
        // Duplicate guard: one run per script per document URL. A real
        // navigation creates a fresh window, so the guard resets itself;
        // SPA route changes re-evaluate against the new URL.
        out.append("window.__mtUsRan=window.__mtUsRan||{};");
        out.append("var __key=__id+'|'+location.href.split('#')[0];");
        out.append("if(window.__mtUsRan[__key])return;window.__mtUsRan[__key]=1;");
        // GM shim (granted APIs only).
        out.append("var __store=").append(storage(script.id).toString()).append(';');
        out.append("var unsafeWindow=window;");
        out.append("var GM_info={script:{name:").append(JSONObject.quote(meta.displayName()))
                .append(",namespace:").append(JSONObject.quote(meta.namespace))
                .append(",version:").append(JSONObject.quote(meta.version))
                .append("},scriptHandler:'MT Browser',version:'1.0.5'};");
        out.append("function __log(l,m){try{window.__mtUserscript&&"
                + "window.__mtUserscript.gmLog(__tok,l,String(m).slice(0,2000));}catch(e){}}");
        if (meta.hasGrant("GM_setValue") || meta.hasGrant("GM.setValue")) {
            out.append("function GM_setValue(k,v){__store[k]=v;try{window.__mtUserscript"
                    + ".gmSet(__tok,String(k),JSON.stringify(v===undefined?null:v));}catch(e){}}");
        }
        if (meta.hasGrant("GM_getValue") || meta.hasGrant("GM.getValue")) {
            out.append("function GM_getValue(k,d){return Object.prototype.hasOwnProperty"
                    + ".call(__store,k)?__store[k]:d;}");
        }
        if (meta.hasGrant("GM_deleteValue") || meta.hasGrant("GM.deleteValue")) {
            out.append("function GM_deleteValue(k){delete __store[k];try{window.__mtUserscript"
                    + ".gmDelete(__tok,String(k));}catch(e){}}");
        }
        if (meta.hasGrant("GM_listValues") || meta.hasGrant("GM.listValues")) {
            out.append("function GM_listValues(){return Object.keys(__store);}");
        }
        if (meta.hasGrant("GM_addStyle") || meta.hasGrant("GM.addStyle")) {
            out.append("function GM_addStyle(css){var st=document.createElement('style');"
                    + "st.textContent=String(css);(document.head||document.documentElement)"
                    + ".appendChild(st);return st;}");
        }
        if (meta.hasGrant("GM_log") || meta.hasGrant("GM.log")) {
            out.append("function GM_log(m){__log('log',m);}");
        }
        if (meta.hasGrant("GM_xmlhttpRequest") || meta.hasGrant("GM.xmlHttpRequest")) {
            out.append("window.__mtUsXhr=window.__mtUsXhr||{};var __xhrSeq=0;");
            out.append("function GM_xmlhttpRequest(d){d=d||{};var cb='c'+(++__xhrSeq)+'_'+Date.now();"
                    + "window.__mtUsXhr[cb]=d;"
                    + "var req={method:String(d.method||'GET'),url:String(d.url||''),"
                    + "headers:d.headers||{},data:d.data==null?null:String(d.data),"
                    + "timeout:Number(d.timeout||0)};"
                    + "try{window.__mtUserscript.gmXhr(__tok,cb,JSON.stringify(req));}"
                    + "catch(e){if(d.onerror)d.onerror({error:String(e)});}"
                    + "return{abort:function(){delete window.__mtUsXhr[cb];}};}");
        }
        out.append("try{");
        if (!script.css.trim().isEmpty()) {
            out.append("var __st=document.createElement('style');__st.textContent=")
                    .append(JSONObject.quote(script.css))
                    .append(";(document.head||document.documentElement).appendChild(__st);");
        }
        out.append(script.source);
        out.append("\n}catch(e){__log('error',(e&&e.stack?String(e.stack).split('\\n')[0]"
                + ":String(e)));}");
        out.append("}catch(e){}})();");
        return out.toString();
    }

    private static String jsonArray(List<String> values) {
        JSONArray array = new JSONArray();
        for (String value : values) array.put(value);
        return array.toString();
    }

    /** JS mirror of the native match engine (document-start gating). */
    private static final String MATCHER_JS =
            "function __mtUsGlob(g,v){var r='^';for(var i=0;i<g.length;i++){var c=g[i];"
            + "r+=c==='*'?'.*':c.replace(/[.*+?^${}()|[\\]\\\\]/g,'\\\\$&');}"
            + "return new RegExp(r+'$').test(v);}"
            + "function __mtUsHost(hp,h){hp=hp.toLowerCase();h=h.toLowerCase();"
            + "if(hp==='*')return true;"
            + "if(hp.indexOf('*.')===0){var b=hp.slice(2);return h===b||h.endsWith('.'+b);}"
            + "return h===hp;}"
            + "function __mtUsMatch(p){if(p==='*'||p==='*://*/*')return true;"
            + "var se=p.indexOf('://');if(se<0)return false;"
            + "var scheme=p.slice(0,se).toLowerCase();"
            + "if(scheme!=='*'&&scheme!==location.protocol.slice(0,-1))return false;"
            + "var rest=p.slice(se+3);var sl=rest.indexOf('/');if(sl<0)return false;"
            + "if(!__mtUsHost(rest.slice(0,sl),location.hostname))return false;"
            + "return __mtUsGlob(rest.slice(sl),location.pathname);}"
            + "function __mtUsInclude(p){if(p.length>2&&p[0]==='/'&&p[p.length-1]==='/'){"
            + "try{return new RegExp(p.slice(1,-1)).test(location.href);}catch(e){return false;}}"
            + "return __mtUsGlob(p,location.href);}"
            + "function __mtUsShouldRun(m,i,x,allow,deny){"
            + "if(location.protocol!=='http:'&&location.protocol!=='https:')return false;"
            + "var h=location.hostname;var k;"
            + "for(k=0;k<deny.length;k++)if(__mtUsHost(deny[k],h))return false;"
            + "for(k=0;k<x.length;k++)if(__mtUsMatch(x[k])||__mtUsInclude(x[k]))return false;"
            + "for(k=0;k<m.length;k++)if(__mtUsMatch(m[k]))return true;"
            + "for(k=0;k<i.length;k++)if(__mtUsInclude(i[k]))return true;"
            + "for(k=0;k<allow.length;k++)if(__mtUsHost(allow[k],h))return true;"
            + "return false;}";
}
