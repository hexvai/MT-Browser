package com.mt.browser;

import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Advanced Website Data inspector (Phase 1C): cookies by domain,
 * LocalStorage / SessionStorage viewer-editor, IndexedDB and Cache
 * Storage inspection, storage overview and selective clear. One screen,
 * reached from Settings and the shield/site dialog; replaces the old
 * site-cookies dialog.
 *
 * Honest limits: CookieManager exposes only name=value pairs visible to a
 * queried URL — attributes (domain/path/expiry/Secure/HttpOnly/SameSite)
 * are not exposed by WebView and there is no global cookie enumeration,
 * so domains come from the current site, history, bookmarks or manual
 * lookup. Storage inspection runs origin-restricted JS in the current
 * tab only. Values are masked by default when they look like credentials
 * and are never logged or persisted; private tabs show only their own
 * isolated profile data.
 */
final class SiteDataController {

    private enum Section {OVERVIEW, COOKIES, LOCAL, SESSION, INDEXEDDB, CACHE}

    private final MainActivity host;
    private Section section = Section.OVERVIEW;
    private String filter = "";
    private final Set<String> revealed = new HashSet<>();
    /** Domain selected in the Cookies section (defaults to current site). */
    private String cookieDomain = "";
    private List<String> knownDomains = new ArrayList<>();
    /** Last storage snapshot from page JS (memory only). */
    private JSONObject snapshot;
    private boolean snapshotLoading;
    private LinearLayout contentBox;
    private TextView statusLine;
    private final List<TextView> tabViews = new ArrayList<>();

    SiteDataController(@NonNull MainActivity host) {
        this.host = host; // store only; no Context use before attach
    }

    private boolean night() {
        return host.browserSettings.isNightModeActive();
    }

    private int dp(int value) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
    }

    @Nullable
    private Tab tab() {
        return host.getActiveTab();
    }

    @NonNull
    private String currentUrl() {
        Tab tab = tab();
        String url = tab != null && tab.webView != null ? tab.webView.getUrl() : null;
        return url == null ? "" : url;
    }

    @NonNull
    private String currentHost() {
        return SiteDataLogic.hostOf(currentUrl());
    }

    private boolean isPrivate() {
        Tab tab = tab();
        return tab != null && tab.incognito;
    }

    // ---- UI scaffolding ----

    private TextView text(String value, float size, boolean muted, boolean bold) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(muted ? UiTokens.mutedColor(night()) : UiTokens.textColor(night()));
        if (bold) view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        return view;
    }

    private TextView action(String label, View.OnClickListener listener) {
        TextView view = text(label, UiTokens.TEXT_BUTTON, false, false);
        view.setTextColor(UiTokens.devToolsAccent(night()));
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(UiTokens.TOUCH_TARGET));
        view.setPadding(dp(10), dp(8), dp(10), dp(8));
        view.setOnClickListener(listener);
        return view;
    }

    private void addRow(LinearLayout box, String title, String subtitle,
                        String actionLabel, View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        LinearLayout texts = new LinearLayout(host);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = text(title, 15f, false, false);
        titleView.setMaxLines(2);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(titleView);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = text(subtitle, UiTokens.TEXT_SMALL, true, false);
            sub.setMaxLines(3);
            sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(sub);
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (actionLabel != null) {
            row.addView(action(actionLabel, listener));
        }
        box.addView(row);
        View divider = new View(host);
        divider.setBackgroundColor(UiTokens.dividerColor(night()));
        box.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
    }

    void show() {
        section = Section.OVERVIEW;
        filter = "";
        revealed.clear();
        snapshot = null;
        cookieDomain = currentHost();
        loadKnownDomains();

        LinearLayout root = new LinearLayout(host);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(8));

        String hostName = currentHost();
        root.addView(text(hostName.isEmpty() ? host.getString(R.string.no_site_loaded)
                : hostName, 17f, false, true));
        statusLine = text(isPrivate()
                        ? host.getString(R.string.website_data_private_note)
                        : host.getString(R.string.website_data_note),
                UiTokens.TEXT_SMALL, true, false);
        root.addView(statusLine);

        // Section tabs.
        HorizontalScrollView tabScroll = new HorizontalScrollView(host);
        tabScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tabs = new LinearLayout(host);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabViews.clear();
        String[] labels = {
                host.getString(R.string.website_data_overview),
                host.getString(R.string.website_data_cookies),
                "Local", "Session", "IndexedDB", "Cache"};
        Section[] sections = Section.values();
        for (int i = 0; i < labels.length; i++) {
            final Section target = sections[i];
            TextView tabView = action(labels[i], v -> {
                section = target;
                refreshTabs();
                render();
            });
            tabViews.add(tabView);
            tabs.addView(tabView);
        }
        tabScroll.addView(tabs);
        root.addView(tabScroll);

        EditText search = new EditText(host);
        search.setHint(R.string.website_data_search);
        search.setSingleLine(true);
        search.setTextSize(14f);
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                filter = s == null ? "" : s.toString();
                render();
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        root.addView(search);

        ScrollView scroll = new ScrollView(host);
        contentBox = new LinearLayout(host);
        contentBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(contentBox);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));

        refreshTabs();
        render();
        loadSnapshot();
        new AlertDialog.Builder(host)
                .setTitle(R.string.website_data)
                .setView(root)
                .setPositiveButton(R.string.close, null)
                .show();
    }

    private void refreshTabs() {
        Section[] sections = Section.values();
        for (int i = 0; i < tabViews.size() && i < sections.length; i++) {
            boolean active = sections[i] == section;
            tabViews.get(i).setTextColor(active
                    ? UiTokens.devToolsAccent(night()) : UiTokens.mutedColor(night()));
            tabViews.get(i).setTypeface(tabViews.get(i).getTypeface(),
                    active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    private void render() {
        if (contentBox == null) {
            return;
        }
        contentBox.removeAllViews();
        switch (section) {
            case OVERVIEW: renderOverview(); break;
            case COOKIES: renderCookies(); break;
            case LOCAL: renderWebStorage(true); break;
            case SESSION: renderWebStorage(false); break;
            case INDEXEDDB: renderIndexedDb(); break;
            case CACHE: renderCache(); break;
        }
    }

    private void note(String value) {
        TextView view = text(value, UiTokens.TEXT_SMALL, true, false);
        view.setPadding(0, dp(8), 0, dp(8));
        contentBox.addView(view);
    }

    // ---- Domains / cookies ----

    private void loadKnownDomains() {
        List<String> urls = new ArrayList<>();
        if (!currentUrl().isEmpty()) urls.add(currentUrl());
        try {
            if (host.bookmarkStore != null) {
                for (BookmarkStore.Bookmark bookmark : host.bookmarkStore.getAll()) {
                    if (bookmark != null && bookmark.url != null) urls.add(bookmark.url);
                }
            }
        } catch (Exception ignored) {
        }
        knownDomains = SiteDataLogic.domainsFromUrls(urls, 60);
        if (host.historyStore != null && !isPrivate()) {
            host.historyStore.getHistoryPage(100, 0, grouped -> {
                List<String> historyUrls = new ArrayList<>();
                if (grouped != null) {
                    for (HistoryStore.GroupedHistory group : grouped) {
                        for (HistoryStore.HistoryItem item : group.items) {
                            historyUrls.add(item.url);
                        }
                    }
                }
                List<String> merged = new ArrayList<>(knownDomains);
                for (String domain : SiteDataLogic.domainsFromUrls(historyUrls, 80)) {
                    if (!merged.contains(domain)) merged.add(domain);
                }
                knownDomains = merged;
                if (section == Section.COOKIES) render();
            });
        }
    }

    private CookieManager cookieManager() {
        return host.cookieController.cookieManagerForTab(tab());
    }

    /** Cookies visible for a domain (apex + www queries merged). */
    private List<SiteDataLogic.CookieEntry> cookiesForDomain(String domain) {
        List<List<SiteDataLogic.CookieEntry>> lists = new ArrayList<>();
        try {
            CookieManager manager = cookieManager();
            for (String url : SiteDataLogic.cookieQueryUrls(domain)) {
                lists.add(SiteDataLogic.parseCookies(manager.getCookie(url)));
            }
            if (domain.equals(currentHost()) && !currentUrl().isEmpty()) {
                lists.add(SiteDataLogic.parseCookies(manager.getCookie(currentUrl())));
            }
        } catch (Exception ignored) {
        }
        return SiteDataLogic.mergeCookies(lists);
    }

    private void renderCookies() {
        note(host.getString(R.string.website_data_cookie_limit));
        // Domain picker: lookup field + known domains with counts.
        LinearLayout lookup = new LinearLayout(host);
        lookup.setGravity(Gravity.CENTER_VERTICAL);
        EditText domainInput = new EditText(host);
        domainInput.setHint(R.string.website_data_domain_hint);
        domainInput.setSingleLine(true);
        domainInput.setTextSize(14f);
        lookup.addView(domainInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        lookup.addView(action(host.getString(R.string.website_data_lookup), v -> {
            String domain = SiteDataLogic.normalizeDomain(
                    domainInput.getText() == null ? "" : domainInput.getText().toString());
            if (domain.isEmpty()) {
                Toast.makeText(host, R.string.website_data_bad_domain,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            cookieDomain = domain;
            if (!knownDomains.contains(domain)) knownDomains.add(0, domain);
            render();
        }));
        contentBox.addView(lookup);

        if (cookieDomain.isEmpty()) {
            note(host.getString(R.string.website_data_pick_domain));
        } else {
            List<SiteDataLogic.CookieEntry> cookies = cookiesForDomain(cookieDomain);
            contentBox.addView(text(host.getString(R.string.website_data_cookies_for,
                    cookieDomain, cookies.size()), 15f, false, true));
            int shown = 0;
            for (SiteDataLogic.CookieEntry cookie : cookies) {
                if (!SiteDataLogic.matchesFilter(filter, cookie.name)) continue;
                shown++;
                boolean isRevealed = revealed.contains("cookie:" + cookie.name);
                String subtitle = SiteDataLogic.displayValue(
                        cookie.name, cookie.value, isRevealed, 160)
                        + "\nDomain " + cookieDomain
                        + " · Path/Expiry/Secure/HttpOnly/SameSite: "
                        + host.getString(R.string.website_data_not_exposed);
                addRow(contentBox, cookie.name, subtitle,
                        host.getString(R.string.delete),
                        v -> confirmDeleteCookie(cookie.name));
                if (SiteDataLogic.looksSensitive(cookie.name, cookie.value) && !isRevealed) {
                    contentBox.addView(action(host.getString(R.string.website_data_reveal),
                            v -> {
                                revealed.add("cookie:" + cookie.name);
                                render();
                            }));
                }
            }
            if (shown == 0) {
                note(host.getString(R.string.no_site_cookies));
            } else {
                contentBox.addView(action(
                        host.getString(R.string.website_data_delete_domain_cookies),
                        v -> confirmDeleteDomainCookies()));
            }
        }

        contentBox.addView(text(host.getString(R.string.website_data_known_domains),
                15f, false, true));
        for (String domain : knownDomains) {
            if (!SiteDataLogic.matchesFilter(filter, domain)) continue;
            int count = cookiesForDomain(domain).size();
            addRow(contentBox, domain,
                    host.getString(R.string.website_data_cookie_count, count),
                    domain.equals(cookieDomain) ? "•" : host.getString(R.string.website_data_view),
                    v -> {
                        cookieDomain = domain;
                        render();
                    });
        }
    }

    private void confirmDeleteCookie(String name) {
        new AlertDialog.Builder(host)
                .setTitle(name)
                .setMessage(R.string.website_data_delete_cookie_q)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    int remaining = deleteCookies(cookieDomain, java.util.Collections
                            .singletonList(name));
                    Toast.makeText(host, host.getString(
                            R.string.website_data_delete_result, remaining),
                            Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmDeleteDomainCookies() {
        new AlertDialog.Builder(host)
                .setTitle(cookieDomain)
                .setMessage(R.string.website_data_delete_domain_q)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    List<String> names = new ArrayList<>();
                    for (SiteDataLogic.CookieEntry cookie : cookiesForDomain(cookieDomain)) {
                        names.add(cookie.name);
                    }
                    int remaining = deleteCookies(cookieDomain, names);
                    Toast.makeText(host, host.getString(
                            R.string.website_data_delete_result, remaining),
                            Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * Best-effort cookie deletion: expire every domain/path variant, flush,
     * then re-read and return how many of the named cookies remain visible.
     */
    private int deleteCookies(String domain, List<String> names) {
        try {
            CookieManager manager = cookieManager();
            String registrable = PublicSuffix.registrableDomain(domain);
            String currentPath = null;
            if (domain.equals(currentHost())) {
                currentPath = Uri.parse(currentUrl()).getPath();
            }
            List<String> urls = SiteDataLogic.cookieQueryUrls(domain);
            if (domain.equals(currentHost()) && !currentUrl().isEmpty()) {
                urls.add(currentUrl());
            }
            for (String name : names) {
                for (String deletion : SiteDataLogic.deletionCookieStrings(
                        name, domain, registrable, currentPath)) {
                    for (String url : urls) {
                        manager.setCookie(url, deletion);
                    }
                }
            }
            manager.flush();
        } catch (Exception ignored) {
        }
        Set<String> wanted = new HashSet<>(names);
        int remaining = 0;
        for (SiteDataLogic.CookieEntry cookie : cookiesForDomain(domain)) {
            if (wanted.contains(cookie.name)) remaining++;
        }
        return remaining;
    }

    // ---- Storage snapshot via origin-restricted JS ----

    private static final String SNAPSHOT_JS =
            "(function(){window.__mtSD='pending';"
            + "function cap(s){return s==null?'':String(s).slice(0,2000);}"
            + "function dump(st){var out=[];try{for(var i=0;i<st.length&&i<200;i++){"
            + "var k=st.key(i);var v=st.getItem(k);"
            + "out.push({k:k,v:cap(v),len:v?v.length:0});}}catch(e){}return out;}"
            + "var data={origin:location.origin,local:dump(localStorage),"
            + "session:dump(sessionStorage),idbSupported:!!(window.indexedDB&&indexedDB.databases),"
            + "dbs:[],caches:[],usage:-1,quota:-1};"
            + "var jobs=[];"
            + "if(data.idbSupported){jobs.push(indexedDB.databases().then(function(list){"
            + "var inner=(list||[]).slice(0,20).map(function(info){return new Promise(function(res){"
            + "var dbInfo={name:info.name||'',version:info.version||0,stores:[]};"
            + "var req;try{req=indexedDB.open(info.name);}catch(e){res(dbInfo);return;}"
            + "req.onerror=function(){res(dbInfo);};"
            + "req.onsuccess=function(){var db=req.result;"
            + "var names=Array.prototype.slice.call(db.objectStoreNames||[]).slice(0,30);"
            + "if(!names.length){db.close();res(dbInfo);return;}"
            + "var pending=names.length;"
            + "names.forEach(function(sn){var store={name:sn,count:-1,keys:[]};"
            + "dbInfo.stores.push(store);"
            + "try{var tx=db.transaction(sn,'readonly');var os=tx.objectStore(sn);"
            + "var cr=os.count();cr.onsuccess=function(){store.count=cr.result;};"
            + "var kr=os.getAllKeys(null,20);"
            + "kr.onsuccess=function(){store.keys=(kr.result||[]).map(function(x){return String(x).slice(0,120);});};"
            + "tx.oncomplete=tx.onerror=function(){if(--pending===0){db.close();res(dbInfo);}};"
            + "}catch(e){if(--pending===0){db.close();res(dbInfo);}}});};"
            + "});});return Promise.all(inner).then(function(dbs){data.dbs=dbs;});"
            + "}).catch(function(){}));}"
            + "if(window.caches&&caches.keys){jobs.push(caches.keys().then(function(names){"
            + "return Promise.all((names||[]).slice(0,20).map(function(n){"
            + "return caches.open(n).then(function(c){return c.keys();}).then(function(reqs){"
            + "data.caches.push({name:n,count:reqs.length,urls:reqs.slice(0,20).map("
            + "function(r){return r.url;})});}).catch(function(){});"
            + "}));}).catch(function(){}));}"
            + "if(navigator.storage&&navigator.storage.estimate){"
            + "jobs.push(navigator.storage.estimate().then(function(e){"
            + "data.usage=e.usage||0;data.quota=e.quota||0;}).catch(function(){}));}"
            + "Promise.all(jobs).then(function(){window.__mtSD=JSON.stringify(data);},"
            + "function(){window.__mtSD=JSON.stringify(data);});"
            + "return 'started';})()";

    private void loadSnapshot() {
        Tab tab = tab();
        if (tab == null || tab.webView == null || currentHost().isEmpty()) {
            snapshot = null;
            return;
        }
        snapshotLoading = true;
        WebView webView = tab.webView;
        String expectedHost = currentHost();
        webView.evaluateJavascript(SNAPSHOT_JS, value -> pollSnapshot(webView, expectedHost, 0));
    }

    private void pollSnapshot(WebView webView, String expectedHost, int attempt) {
        if (attempt > 20) {
            snapshotLoading = false;
            render();
            return;
        }
        webView.postDelayed(() -> webView.evaluateJavascript(
                "(function(){return window.__mtSD||'';})()", value -> {
                    String raw = decodeJsString(value);
                    if (raw == null || raw.isEmpty() || "pending".equals(raw)) {
                        pollSnapshot(webView, expectedHost, attempt + 1);
                        return;
                    }
                    snapshotLoading = false;
                    try {
                        JSONObject parsed = new JSONObject(raw);
                        String origin = parsed.optString("origin", "");
                        if (!expectedHost.equals(SiteDataLogic.hostOf(origin))) {
                            snapshot = null;
                            Toast.makeText(host, R.string.website_data_origin_mismatch,
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            snapshot = parsed;
                        }
                    } catch (Exception e) {
                        snapshot = null;
                    }
                    render();
                }), 300);
    }

    @Nullable
    private static String decodeJsString(@Nullable String value) {
        if (value == null || "null".equals(value)) {
            return null;
        }
        try {
            return new org.json.JSONTokener(value).nextValue().toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Runs a storage mutation in the page, then reloads the snapshot. */
    private void runStorageJs(String js) {
        Tab tab = tab();
        if (tab == null || tab.webView == null) {
            return;
        }
        String expectedHost = currentHost();
        if (expectedHost.isEmpty()) {
            return;
        }
        tab.webView.evaluateJavascript(
                "(function(){if(location.hostname!==" + JSONObject.quote(expectedHost)
                        + ")return 'origin';try{" + js + "}catch(e){return 'error';}"
                        + "return 'ok';})()",
                value -> {
                    String result = decodeJsString(value);
                    if (!"ok".equals(result)) {
                        Toast.makeText(host, R.string.website_data_action_failed,
                                Toast.LENGTH_SHORT).show();
                    }
                    loadSnapshot();
                });
    }

    private boolean storageUnavailable() {
        if (currentHost().isEmpty()) {
            note(host.getString(R.string.no_site_loaded));
            return true;
        }
        if (snapshot == null) {
            note(host.getString(snapshotLoading
                    ? R.string.website_data_loading : R.string.website_data_no_snapshot));
            if (!snapshotLoading) {
                contentBox.addView(action(host.getString(R.string.website_data_refresh),
                        v -> {
                            loadSnapshot();
                            render();
                        }));
            }
            return true;
        }
        return false;
    }

    // ---- Local / Session storage ----

    private void renderWebStorage(boolean local) {
        if (storageUnavailable()) return;
        JSONArray entries = snapshot.optJSONArray(local ? "local" : "session");
        String storeName = local ? "localStorage" : "sessionStorage";
        long total = 0;
        int shown = 0;
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                String key = entry.optString("k", "");
                String value = entry.optString("v", "");
                total += SiteDataLogic.entryBytes(key, value);
                if (!SiteDataLogic.matchesFilter(filter, key)) continue;
                shown++;
                boolean isRevealed = revealed.contains(storeName + ":" + key);
                String subtitle = SiteDataLogic.displayValue(key, value, isRevealed, 160)
                        + "\n" + SiteDataLogic.formatBytes(
                        SiteDataLogic.entryBytes(key, value));
                addRow(contentBox, key, subtitle, host.getString(R.string.website_data_edit),
                        v -> editStorageEntry(storeName, key, value));
            }
        }
        note(host.getString(R.string.website_data_storage_summary,
                entries == null ? 0 : entries.length(), SiteDataLogic.formatBytes(total))
                + (shown == 0 ? " · " + host.getString(R.string.website_data_no_match) : ""));
        LinearLayout actions = new LinearLayout(host);
        actions.addView(action(host.getString(R.string.website_data_add),
                v -> editStorageEntry(storeName, "", "")));
        actions.addView(action(host.getString(R.string.website_data_clear_store),
                v -> confirm(host.getString(R.string.website_data_clear_store_q, storeName),
                        () -> runStorageJs(storeName + ".clear();"))));
        actions.addView(action(host.getString(R.string.website_data_refresh),
                v -> {
                    loadSnapshot();
                    render();
                }));
        contentBox.addView(actions);
    }

    private void editStorageEntry(String storeName, String key, String value) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));
        EditText keyInput = new EditText(host);
        keyInput.setHint(R.string.website_data_key);
        keyInput.setText(key);
        keyInput.setSingleLine(true);
        box.addView(keyInput);
        EditText valueInput = new EditText(host);
        valueInput.setHint(R.string.website_data_value);
        valueInput.setText(value);
        valueInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        valueInput.setMinLines(3);
        box.addView(valueInput);
        AlertDialog.Builder builder = new AlertDialog.Builder(host)
                .setTitle(storeName)
                .setView(box)
                .setPositiveButton(R.string.website_data_save, (d, w) -> {
                    String newKey = keyInput.getText() == null ? ""
                            : keyInput.getText().toString();
                    String newValue = valueInput.getText() == null ? ""
                            : valueInput.getText().toString();
                    if (newKey.isEmpty()) return;
                    String js = "";
                    if (!key.isEmpty() && !key.equals(newKey)) {
                        js += storeName + ".removeItem(" + JSONObject.quote(key) + ");";
                    }
                    js += storeName + ".setItem(" + JSONObject.quote(newKey) + ","
                            + JSONObject.quote(newValue) + ");";
                    runStorageJs(js);
                })
                .setNegativeButton(R.string.cancel, null);
        if (!key.isEmpty()) {
            builder.setNeutralButton(R.string.delete, (d, w) ->
                    runStorageJs(storeName + ".removeItem(" + JSONObject.quote(key) + ");"));
        }
        builder.show();
    }

    // ---- IndexedDB / Cache ----

    private void renderIndexedDb() {
        if (storageUnavailable()) return;
        if (!snapshot.optBoolean("idbSupported", false)) {
            note(host.getString(R.string.website_data_idb_unsupported));
            return;
        }
        JSONArray dbs = snapshot.optJSONArray("dbs");
        if (dbs == null || dbs.length() == 0) {
            note(host.getString(R.string.website_data_idb_empty));
            return;
        }
        for (int i = 0; i < dbs.length(); i++) {
            JSONObject db = dbs.optJSONObject(i);
            if (db == null) continue;
            String name = db.optString("name", "");
            if (!SiteDataLogic.matchesFilter(filter, name)) continue;
            StringBuilder subtitle = new StringBuilder();
            subtitle.append("v").append(db.optInt("version", 0));
            JSONArray stores = db.optJSONArray("stores");
            if (stores != null) {
                for (int j = 0; j < stores.length(); j++) {
                    JSONObject store = stores.optJSONObject(j);
                    if (store == null) continue;
                    subtitle.append("\n• ").append(store.optString("name", ""))
                            .append(" — ")
                            .append(store.optInt("count", -1) < 0 ? "?"
                                    : String.valueOf(store.optInt("count", 0)))
                            .append(" records");
                    JSONArray keys = store.optJSONArray("keys");
                    if (keys != null && keys.length() > 0) {
                        subtitle.append("\n  keys: ");
                        for (int k = 0; k < keys.length() && k < 8; k++) {
                            if (k > 0) subtitle.append(", ");
                            subtitle.append(keys.optString(k, ""));
                        }
                        if (keys.length() > 8) subtitle.append(", …");
                    }
                }
            }
            addRow(contentBox, name, subtitle.toString(), host.getString(R.string.delete),
                    v -> confirm(host.getString(R.string.website_data_delete_db_q, name),
                            () -> runStorageJs("indexedDB.deleteDatabase("
                                    + JSONObject.quote(name) + ");")));
        }
        note(host.getString(R.string.website_data_idb_note));
    }

    private void renderCache() {
        if (storageUnavailable()) return;
        JSONArray caches = snapshot.optJSONArray("caches");
        if (caches == null || caches.length() == 0) {
            note(host.getString(R.string.website_data_cache_empty));
            return;
        }
        for (int i = 0; i < caches.length(); i++) {
            JSONObject cache = caches.optJSONObject(i);
            if (cache == null) continue;
            String name = cache.optString("name", "");
            if (!SiteDataLogic.matchesFilter(filter, name)) continue;
            StringBuilder subtitle = new StringBuilder();
            subtitle.append(cache.optInt("count", 0)).append(" entries");
            JSONArray urls = cache.optJSONArray("urls");
            if (urls != null) {
                for (int j = 0; j < urls.length() && j < 5; j++) {
                    subtitle.append("\n").append(maskUrl(urls.optString(j, "")));
                }
                if (urls.length() > 5) subtitle.append("\n…");
            }
            addRow(contentBox, name, subtitle.toString(), host.getString(R.string.delete),
                    v -> confirm(host.getString(R.string.website_data_delete_cache_q, name),
                            () -> runStorageJs("caches.delete("
                                    + JSONObject.quote(name) + ");")));
        }
    }

    private String maskUrl(String url) {
        return InspectorTools.maskUrlForList(url);
    }

    // ---- Overview + selective clear ----

    private long storageBytes(String field) {
        if (snapshot == null) return -1;
        JSONArray entries = snapshot.optJSONArray(field);
        if (entries == null) return 0;
        long total = 0;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry != null) {
                total += SiteDataLogic.entryBytes(
                        entry.optString("k", ""), entry.optString("v", ""));
            }
        }
        return total;
    }

    private int countOf(String field) {
        if (snapshot == null) return -1;
        JSONArray entries = snapshot.optJSONArray(field);
        return entries == null ? 0 : entries.length();
    }

    private void renderOverview() {
        String hostName = currentHost();
        if (hostName.isEmpty()) {
            note(host.getString(R.string.no_site_loaded));
            note(host.getString(R.string.website_data_cookies_hint));
            contentBox.addView(action(host.getString(R.string.website_data_cookies),
                    v -> {
                        section = Section.COOKIES;
                        refreshTabs();
                        render();
                    }));
            return;
        }
        int cookieCount = cookiesForDomain(hostName).size();
        addRow(contentBox, host.getString(R.string.website_data_cookies),
                host.getString(R.string.website_data_cookie_count, cookieCount)
                        + " · " + host.getString(R.string.website_data_not_exposed),
                host.getString(R.string.website_data_view),
                v -> {
                    section = Section.COOKIES;
                    refreshTabs();
                    render();
                });
        if (snapshot == null) {
            note(host.getString(snapshotLoading
                    ? R.string.website_data_loading : R.string.website_data_no_snapshot));
        } else {
            long usage = snapshot.optLong("usage", -1);
            long quota = snapshot.optLong("quota", -1);
            addRow(contentBox, host.getString(R.string.website_data_usage),
                    usage < 0 ? host.getString(R.string.website_data_not_exposed)
                            : SiteDataLogic.formatBytes(usage) + " / "
                            + SiteDataLogic.formatBytes(quota), null, null);
            addRow(contentBox, "LocalStorage",
                    countOf("local") + " · " + SiteDataLogic.formatBytes(storageBytes("local")),
                    host.getString(R.string.website_data_view),
                    v -> go(Section.LOCAL));
            addRow(contentBox, "SessionStorage",
                    countOf("session") + " · "
                            + SiteDataLogic.formatBytes(storageBytes("session")),
                    host.getString(R.string.website_data_view),
                    v -> go(Section.SESSION));
            JSONArray dbs = snapshot.optJSONArray("dbs");
            addRow(contentBox, "IndexedDB",
                    snapshot.optBoolean("idbSupported", false)
                            ? (dbs == null ? 0 : dbs.length()) + " databases"
                            : host.getString(R.string.website_data_idb_unsupported),
                    host.getString(R.string.website_data_view),
                    v -> go(Section.INDEXEDDB));
            JSONArray caches = snapshot.optJSONArray("caches");
            int cacheEntries = 0;
            if (caches != null) {
                for (int i = 0; i < caches.length(); i++) {
                    JSONObject cache = caches.optJSONObject(i);
                    if (cache != null) cacheEntries += cache.optInt("count", 0);
                }
            }
            addRow(contentBox, "Cache Storage",
                    (caches == null ? 0 : caches.length()) + " caches · "
                            + cacheEntries + " entries",
                    host.getString(R.string.website_data_view),
                    v -> go(Section.CACHE));
        }
        contentBox.addView(action(host.getString(R.string.website_data_refresh),
                v -> {
                    loadSnapshot();
                    render();
                }));
        contentBox.addView(text(host.getString(R.string.website_data_clear_selected),
                15f, false, true));
        CheckBox clearCookies = checkBox(R.string.website_data_cookies);
        CheckBox clearLocal = checkBox(R.string.website_data_local);
        CheckBox clearSession = checkBox(R.string.website_data_session);
        CheckBox clearIdb = checkBox(R.string.website_data_indexeddb);
        CheckBox clearCache = checkBox(R.string.website_data_cache);
        contentBox.addView(clearCookies);
        contentBox.addView(clearLocal);
        contentBox.addView(clearSession);
        contentBox.addView(clearIdb);
        contentBox.addView(clearCache);
        contentBox.addView(action(host.getString(R.string.website_data_clear_button),
                v -> {
                    if (!clearCookies.isChecked() && !clearLocal.isChecked()
                            && !clearSession.isChecked() && !clearIdb.isChecked()
                            && !clearCache.isChecked()) {
                        Toast.makeText(host, R.string.website_data_nothing_selected,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    confirm(host.getString(R.string.website_data_clear_q, hostName),
                            () -> clearSelected(hostName, clearCookies.isChecked(),
                                    clearLocal.isChecked(), clearSession.isChecked(),
                                    clearIdb.isChecked(), clearCache.isChecked()));
                }));
    }

    private void go(Section target) {
        section = target;
        refreshTabs();
        render();
    }

    private CheckBox checkBox(int labelRes) {
        CheckBox box = new CheckBox(host);
        box.setText(labelRes);
        box.setTextColor(UiTokens.textColor(night()));
        box.setMinHeight(dp(UiTokens.TOUCH_TARGET));
        return box;
    }

    private void clearSelected(String hostName, boolean cookies, boolean local,
                               boolean session, boolean idb, boolean cache) {
        List<String> done = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        if (cookies) {
            List<String> names = new ArrayList<>();
            for (SiteDataLogic.CookieEntry cookie : cookiesForDomain(hostName)) {
                names.add(cookie.name);
            }
            int remaining = deleteCookies(hostName, names);
            (remaining == 0 ? done : failed).add("Cookies"
                    + (remaining == 0 ? "" : " (" + remaining + " remain)"));
        }
        StringBuilder js = new StringBuilder();
        if (local) js.append("localStorage.clear();");
        if (session) js.append("sessionStorage.clear();");
        if (idb && snapshot != null) {
            JSONArray dbs = snapshot.optJSONArray("dbs");
            if (dbs != null) {
                for (int i = 0; i < dbs.length(); i++) {
                    JSONObject db = dbs.optJSONObject(i);
                    if (db != null) {
                        js.append("indexedDB.deleteDatabase(")
                                .append(JSONObject.quote(db.optString("name", "")))
                                .append(");");
                    }
                }
            }
        }
        if (cache && snapshot != null) {
            JSONArray caches = snapshot.optJSONArray("caches");
            if (caches != null) {
                for (int i = 0; i < caches.length(); i++) {
                    JSONObject entry = caches.optJSONObject(i);
                    if (entry != null) {
                        js.append("caches.delete(")
                                .append(JSONObject.quote(entry.optString("name", "")))
                                .append(");");
                    }
                }
            }
        }
        if (local) done.add("LocalStorage");
        if (session) done.add("SessionStorage");
        if (idb) done.add("IndexedDB");
        if (cache) done.add("Cache Storage");
        // Origin storage (WebSQL/appcache leftovers) for the selected origin,
        // scoped to the tab's profile so private data stays private.
        try {
            Uri uri = Uri.parse(currentUrl());
            if (uri.getScheme() != null && uri.getHost() != null) {
                host.cookieController.webStorageForTab(tab())
                        .deleteOrigin(uri.getScheme() + "://" + uri.getHost());
            }
        } catch (Exception ignored) {
        }
        if (js.length() > 0) {
            runStorageJs(js.toString());
        } else {
            loadSnapshot();
        }
        String message = host.getString(R.string.website_data_cleared,
                String.join(", ", done));
        if (!failed.isEmpty()) {
            message += "\n" + host.getString(R.string.website_data_clear_failed,
                    String.join(", ", failed));
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.website_data)
                .setMessage(message)
                .setPositiveButton(R.string.close, null)
                .show();
    }

    private void confirm(String message, Runnable action) {
        new AlertDialog.Builder(host)
                .setTitle(R.string.website_data)
                .setMessage(message)
                .setPositiveButton(R.string.delete, (d, w) -> action.run())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
