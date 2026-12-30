package com.mt.browser;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Locally saved reader articles (Phase 4), namespaced per browser profile.
 * Each article is its own preferences entry so one large article cannot
 * break loading the rest. Private-tab articles are never saved (the caller
 * refuses), so nothing from a private session lands here.
 */
final class SavedArticles {

    private static final String BASE_PREFS = "mt_saved_articles";
    private static final String KEY_INDEX = "index";
    private static final int MAX_BLOCKS_PER_ARTICLE = 1500;

    private SavedArticles() {
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getSharedPreferences(
                BrowserProfiles.prefsName(BASE_PREFS,
                        BrowserProfiles.activeId(context)),
                Context.MODE_PRIVATE);
    }

    /** Newest first. */
    @NonNull
    static List<ReaderLogic.Saved> list(@NonNull Context context) {
        SharedPreferences prefs = prefs(context);
        List<ReaderLogic.Saved> out = new ArrayList<>();
        for (long id : index(prefs)) {
            String json = prefs.getString("a_" + id, null);
            if (json == null) {
                continue;
            }
            List<ReaderLogic.Saved> parsed = ReaderLogic.deserializeSaved(json);
            if (!parsed.isEmpty()) {
                out.add(parsed.get(0));
            }
        }
        return out;
    }

    /** Saves (or replaces the same URL); returns false when the cap is hit. */
    static boolean save(@NonNull Context context,
                        @NonNull ReaderHtml.Article article) {
        SharedPreferences prefs = prefs(context);
        List<Long> ids = index(prefs);
        // Replace an earlier save of the same page instead of duplicating.
        for (ReaderLogic.Saved existing : list(context)) {
            if (!article.url.isEmpty()
                    && article.url.equals(existing.article.url)) {
                delete(context, existing.id);
                ids = index(prefs);
                break;
            }
        }
        if (ids.size() >= ReaderLogic.MAX_SAVED) {
            return false;
        }
        ReaderLogic.Saved saved = new ReaderLogic.Saved();
        saved.id = System.currentTimeMillis();
        saved.savedAt = saved.id;
        saved.article = trimmed(article);
        String json = ReaderLogic.serializeSaved(
                Collections.singletonList(saved));
        ids.add(0, saved.id);
        prefs.edit()
                .putString("a_" + saved.id, json)
                .putString(KEY_INDEX, join(ids))
                .apply();
        return true;
    }

    static void delete(@NonNull Context context, long id) {
        SharedPreferences prefs = prefs(context);
        List<Long> ids = index(prefs);
        ids.remove(Long.valueOf(id));
        prefs.edit().remove("a_" + id)
                .putString(KEY_INDEX, join(ids)).apply();
    }

    static boolean isSaved(@NonNull Context context, @NonNull String url) {
        if (url.isEmpty()) {
            return false;
        }
        for (ReaderLogic.Saved saved : list(context)) {
            if (url.equals(saved.article.url)) {
                return true;
            }
        }
        return false;
    }

    private static ReaderHtml.Article trimmed(ReaderHtml.Article article) {
        if (article.blocks.size() <= MAX_BLOCKS_PER_ARTICLE) {
            return article;
        }
        ReaderHtml.Article copy = new ReaderHtml.Article();
        copy.title = article.title;
        copy.byline = article.byline;
        copy.date = article.date;
        copy.url = article.url;
        copy.domain = article.domain;
        copy.heroImage = article.heroImage;
        copy.fallback = article.fallback;
        copy.blocks.addAll(article.blocks.subList(0, MAX_BLOCKS_PER_ARTICLE));
        return copy;
    }

    private static List<Long> index(SharedPreferences prefs) {
        List<Long> ids = new ArrayList<>();
        String raw = prefs.getString(KEY_INDEX, "");
        if (raw != null && !raw.isEmpty()) {
            for (String part : raw.split(",")) {
                try {
                    ids.add(Long.parseLong(part.trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return ids;
    }

    private static String join(List<Long> ids) {
        StringBuilder out = new StringBuilder();
        for (Long id : ids) {
            if (out.length() > 0) out.append(',');
            out.append(id);
        }
        return out.toString();
    }
}
