package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Lifetime/today blocked counts and estimated data saved.
 * Writes are batched; private-tab hosts are never stored.
 */
final class StatsStore {
    private static final String PREFS = "mt_stats";
    private static StatsStore instance;

    private final SharedPreferences prefs;
    private long lifetimeBlocked;
    private long lifetimeBytes;
    private long lifetimePopups;
    private int pending;
    private final JSONObject days = new JSONObject();
    private final JSONObject hosts = new JSONObject();

    private StatsStore(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        lifetimeBlocked = prefs.getLong("blocked", 0);
        lifetimeBytes = prefs.getLong("bytes", 0);
        lifetimePopups = prefs.getLong("popups", 0);
        try {
            JSONObject savedDays = new JSONObject(prefs.getString("days", "{}"));
            java.util.Iterator<String> keys = savedDays.keys();
            while (keys.hasNext()) { String k = keys.next(); days.put(k, savedDays.optLong(k)); }
            JSONObject savedHosts = new JSONObject(prefs.getString("hosts", "{}"));
            keys = savedHosts.keys();
            while (keys.hasNext()) { String k = keys.next(); hosts.put(k, savedHosts.optLong(k)); }
        } catch (Exception ignored) {}
    }

    static synchronized StatsStore get(@NonNull Context context) {
        if (instance == null) instance = new StatsStore(context);
        return instance;
    }

    private static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    static String typeFromUrl(String url) {
        if (url == null) return "other";
        String u = url.toLowerCase(Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        if (u.endsWith(".png") || u.endsWith(".jpg") || u.endsWith(".jpeg")
                || u.endsWith(".gif") || u.endsWith(".webp") || u.endsWith(".svg")) return "image";
        if (u.endsWith(".js")) return "script";
        if (u.endsWith(".css")) return "stylesheet";
        if (u.endsWith(".mp4") || u.endsWith(".webm") || u.endsWith(".m3u8")) return "media";
        if (u.endsWith(".woff") || u.endsWith(".woff2") || u.endsWith(".ttf")) return "font";
        if (u.endsWith(".html") || u.endsWith(".htm")) return "iframe";
        return "other";
    }

    synchronized void recordBlocked(String url, String host, boolean incognito) {
        lifetimeBlocked++;
        lifetimeBytes += BlockStats.estimateBytes(typeFromUrl(url));
        String today = todayKey();
        try { days.put(today, days.optLong(today) + 1); } catch (Exception ignored) {}
        if (!incognito && host != null && !host.isEmpty()) {
            try {
                if (hosts.has(host) || hosts.length() < 50) {
                    hosts.put(host, hosts.optLong(host) + 1);
                }
            } catch (Exception ignored) {}
        }
        if (++pending >= 20) flushLocked();
    }

    synchronized void recordPopup() {
        lifetimePopups++;
        if (++pending >= 20) flushLocked();
    }

    synchronized void flush() { flushLocked(); }

    private void flushLocked() {
        pending = 0;
        prefs.edit().putLong("blocked", lifetimeBlocked)
                .putLong("bytes", lifetimeBytes)
                .putLong("popups", lifetimePopups)
                .putString("days", days.toString())
                .putString("hosts", hosts.toString()).apply();
    }

    synchronized long lifetimeBlocked() { return lifetimeBlocked; }
    synchronized long lifetimeBytes() { return lifetimeBytes; }
    synchronized long lifetimePopups() { return lifetimePopups; }
    synchronized long todayBlocked() { return days.optLong(todayKey()); }

    synchronized List<Map.Entry<String, Long>> last7Days() {
        List<Map.Entry<String, Long>> out = new ArrayList<>();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        long now = System.currentTimeMillis();
        for (int i = 6; i >= 0; i--) {
            String key = format.format(new Date(now - i * 86_400_000L));
            out.add(new java.util.AbstractMap.SimpleEntry<>(key, days.optLong(key)));
        }
        return out;
    }

    synchronized List<Map.Entry<String, Long>> topHosts(int limit) {
        List<Map.Entry<String, Long>> out = new ArrayList<>();
        java.util.Iterator<String> keys = hosts.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            out.add(new java.util.AbstractMap.SimpleEntry<>(k, hosts.optLong(k)));
        }
        Collections.sort(out, (a, b) -> Long.compare(b.getValue(), a.getValue()));
        return out.subList(0, Math.min(limit, out.size()));
    }

    synchronized void reset() {
        lifetimeBlocked = 0; lifetimeBytes = 0; lifetimePopups = 0;
        try {
            java.util.Iterator<String> keys = days.keys();
            List<String> all = new ArrayList<>();
            while (keys.hasNext()) all.add(keys.next());
            for (String k : all) days.remove(k);
            keys = hosts.keys(); all.clear();
            while (keys.hasNext()) all.add(keys.next());
            for (String k : all) hosts.remove(k);
        } catch (Exception ignored) {}
        flushLocked();
    }
}
