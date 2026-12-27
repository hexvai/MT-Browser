package com.mt.browser;

import android.content.ActivityNotFoundException;
import android.app.DownloadManager;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import java.util.LinkedHashMap;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Extracted from BrowserController (behavior-preserving split). */
final class UrlBarController {
    private final MainActivity host;
    private final BrowserController browser;

    UrlBarController(MainActivity host, BrowserController browser) {
        this.host = host;
        this.browser = browser;
    }

    private ListPopupWindow suggestionPopup;
    private SuggestionAdapter suggestionAdapter;
    private EditText suggestionBar;
    private View suggestionAnchor;
    private int suggestionGeneration;
    boolean suppressSuggestionUpdates;

    /** Built-in completions for address-bar typing (e.g. "goo" -> google.com). */
    private static final String[][] POPULAR_SITES = {
            {"google.com", "Google"},
            {"youtube.com", "YouTube"},
            {"facebook.com", "Facebook"},
            {"instagram.com", "Instagram"},
            {"wikipedia.org", "Wikipedia"},
            {"amazon.com", "Amazon"},
            {"x.com", "X"},
            {"twitter.com", "Twitter"},
            {"gmail.com", "Gmail"},
            {"reddit.com", "Reddit"},
            {"github.com", "GitHub"},
            {"chatgpt.com", "ChatGPT"},
            {"whatsapp.com", "WhatsApp"},
            {"netflix.com", "Netflix"},
            {"linkedin.com", "LinkedIn"},
            {"pinterest.com", "Pinterest"},
            {"microsoft.com", "Microsoft"},
            {"apple.com", "Apple"},
            {"yahoo.com", "Yahoo"},
            {"ebay.com", "eBay"},
            {"quora.com", "Quora"},
            {"stackoverflow.com", "Stack Overflow"},
            {"spotify.com", "Spotify"},
            {"telegram.org", "Telegram"},
            {"tiktok.com", "TikTok"}
    };

    private final class SuggestionAdapter extends BaseAdapter {
        private List<UrlSuggestion> items = new ArrayList<>();

        void setItems(@NonNull List<UrlSuggestion> newItems) {
            items = newItems;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public UrlSuggestion getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = host.getLayoutInflater().inflate(
                        R.layout.item_url_suggestion, parent, false);
            }
            UrlSuggestion item = getItem(position);
            ImageView icon = row.findViewById(R.id.suggestionIcon);
            TextView title = row.findViewById(R.id.suggestionTitle);
            TextView subtitle = row.findViewById(R.id.suggestionSubtitle);
            icon.setImageResource(item.iconRes);
            title.setText(item.title);
            subtitle.setText(item.subtitle);
            return row;
        }
    }

    private static final class UrlSuggestion {
        final String title;
        final String subtitle;
        final String url;
        final int iconRes;

        UrlSuggestion(@NonNull String title, @NonNull String subtitle,
                      @NonNull String url, int iconRes) {
            this.title = title;
            this.subtitle = subtitle;
            this.url = url;
            this.iconRes = iconRes;
        }
    }

    void setupUrlBar() {
        suggestionAdapter = new SuggestionAdapter();
        suggestionPopup = new ListPopupWindow(host);
        suggestionPopup.setAdapter(suggestionAdapter);
        suggestionPopup.setModal(false);
        suggestionPopup.setInputMethodMode(ListPopupWindow.INPUT_METHOD_NEEDED);
        suggestionPopup.setVerticalOffset(host.dp(2));
        GradientDrawable popupBg = new GradientDrawable();
        popupBg.setColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorSurfaceContainer));
        popupBg.setCornerRadius(host.dp(16));
        suggestionPopup.setBackgroundDrawable(popupBg);
        suggestionPopup.setOnItemClickListener((parent, view, position, id) -> {
            if (suggestionAdapter == null || position < 0
                    || position >= suggestionAdapter.getCount()) {
                return;
            }
            UrlSuggestion suggestion = suggestionAdapter.getItem(position);
            EditText bar = suggestionBar;
            dismissUrlSuggestions();
            if (bar != null) {
                selectUrlSuggestion(bar, suggestion);
            }
        });

        host.urlBar.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable editable) {
                if (!suppressSuggestionUpdates) {
                    requestUrlSuggestions(host.urlBar,
                            editable == null ? "" : editable.toString());
                }
            }
        });

        host.urlBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE) {
                browser.navigateFromBar();
                return true;
            }
            return false;
        });

        host.urlBar.setOnFocusChangeListener((v, hasFocus) -> {
            browser.updateGoButton();
            if (hasFocus) {
                host.urlBar.selectAll();
                return;
            }
            dismissUrlSuggestions();
            Tab active = host.getActiveTab();
            if (active != null && active.start) {
                host.urlBar.setText("");
            } else if (host.webView != null && host.webView.getUrl() != null) {
                host.urlBar.setText(host.webView.getUrl());
            }
            host.urlBar.setVisibility(View.GONE);
            if (host.pageTitle != null) {
                host.pageTitle.setVisibility(View.VISIBLE);
            }
            browser.updatePageTitle();
            browser.updateGoButton();
        });
    }

    void requestUrlSuggestions(@NonNull EditText bar, @Nullable String raw) {
        if (suggestionPopup == null || suggestionAdapter == null || !bar.hasFocus()) {
            return;
        }
        String query = raw == null ? "" : raw.trim();
        if (query.isEmpty() || query.length() > 200) {
            dismissUrlSuggestions();
            return;
        }
        final int generation = ++suggestionGeneration;
        suggestionBar = bar;
        Set<String> seen = new HashSet<>();
        List<UrlSuggestion> initial = buildSyncSuggestions(query, seen);
        while (initial.size() >= 7) {
            initial.remove(initial.size() - 1);
        }
        addSearchSuggestion(initial, query);
        showUrlSuggestions(bar, initial);

        if (host.historyStore != null) {
            host.historyStore.searchHistory(query, results -> {
                if (generation != suggestionGeneration || bar != suggestionBar
                        || !bar.hasFocus()) {
                    return;
                }
                String current = bar.getText() == null
                        ? "" : bar.getText().toString().trim();
                if (!query.equals(current)) {
                    return;
                }
                Set<String> historySeen = new HashSet<>();
                List<UrlSuggestion> all = buildSyncSuggestions(query, historySeen);
                if (results != null) {
                    for (HistoryStore.HistoryItem item : results) {
                        if (all.size() >= 6) {
                            break;
                        }
                        if (item == null || item.url == null || item.url.isEmpty()) {
                            continue;
                        }
                        String title = item.title == null ? "" : item.title.trim();
                        if (title.isEmpty() || title.startsWith("http://")
                                || title.startsWith("https://")) {
                            title = item.url;
                        }
                        addSuggestion(all, historySeen, new UrlSuggestion(
                                title, item.url, item.url,
                                R.drawable.ic_lucide_history));
                    }
                }
                while (all.size() >= 7) {
                    all.remove(all.size() - 1);
                }
                addSearchSuggestion(all, query);
                showUrlSuggestions(bar, all);
            });
        }
    }

    @NonNull
    List<UrlSuggestion> buildSyncSuggestions(@NonNull String query,
                                                     @NonNull Set<String> seen) {
        List<UrlSuggestion> items = new ArrayList<>();
        String raw = query.trim();
        String lower = raw.toLowerCase(Locale.ROOT);
        String bare = lower.startsWith("www.") ? lower.substring(4) : lower;

        // Popular domains: "goo" -> google.com, "you" -> youtube.com, etc.
        if (bare.length() >= 2 && !bare.contains(" ") && !bare.contains("/")
                && !bare.contains("?") && !bare.contains("#")
                && !bare.contains(":")) {
            for (String[] site : POPULAR_SITES) {
                String domain = site[0];
                String name = site[1];
                String nameLower = name.toLowerCase(Locale.ROOT);
                boolean match = domain.startsWith(bare) || nameLower.startsWith(bare)
                        || (bare.length() >= 3 && domain.contains(bare));
                if (match) {
                    addSuggestion(items, seen, new UrlSuggestion(domain, name,
                            "https://" + domain + "/", R.drawable.ic_lucide_globe));
                    if (items.size() >= 4) {
                        break;
                    }
                }
            }
        }

        // Explicit links/domains: offer a direct "Open link" row.
        boolean looksLikeUrl = !raw.contains(" ")
                && (lower.startsWith("http://") || lower.startsWith("https://")
                || (raw.contains(".") && raw.matches(
                        "^[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+$")
                && !raw.endsWith(".")));
        if (looksLikeUrl) {
            addSuggestion(items, seen, new UrlSuggestion(raw,
                    host.getString(R.string.url_suggestion_open), browser.toUrl(raw),
                    R.drawable.ic_lucide_globe));
        }

        // Bookmarks matching the query.
        if (host.bookmarkStore != null) {
            for (BookmarkStore.Bookmark bookmark : host.bookmarkStore.getAll()) {
                if (items.size() >= 6) {
                    break;
                }
                String title = bookmark.title == null ? "" : bookmark.title;
                String url = bookmark.url == null ? "" : bookmark.url;
                if (title.toLowerCase(Locale.ROOT).contains(lower)
                        || url.toLowerCase(Locale.ROOT).contains(lower)) {
                    String displayTitle = title.trim().isEmpty() ? url : title;
                    addSuggestion(items, seen, new UrlSuggestion(displayTitle, url,
                            url, R.drawable.ic_lucide_bookmark));
                }
            }
        }
        return items;
    }

    void addSearchSuggestion(@NonNull List<UrlSuggestion> items,
                                     @NonNull String query) {
        items.add(new UrlSuggestion(query,
                host.getString(R.string.url_suggestion_search, host.browserSettings.searchEngineName()),
                browser.toUrl(query), R.drawable.ic_search));
    }

    void addSuggestion(@NonNull List<UrlSuggestion> items,
                               @NonNull Set<String> seen,
                               @NonNull UrlSuggestion suggestion) {
        String key = browser.bookmarkKey(suggestion.url);
        if (key.isEmpty() || !seen.add(key)) {
            return;
        }
        items.add(suggestion);
    }

    void showUrlSuggestions(@NonNull EditText bar,
                                    @NonNull List<UrlSuggestion> items) {
        if (suggestionPopup == null || suggestionAdapter == null || items.isEmpty()) {
            if (suggestionPopup != null && suggestionPopup.isShowing()) {
                suggestionPopup.dismiss();
            }
            return;
        }
        View anchor = bar == host.urlBar ? host.browserTopBar : (View) bar.getParent();
        if (anchor == null) {
            anchor = bar;
        }
        suggestionAdapter.setItems(items);
        if (suggestionPopup.isShowing() && suggestionAnchor == anchor) {
            return;
        }
        if (suggestionPopup.isShowing()) {
            suggestionPopup.dismiss();
        }
        int width = anchor.getWidth();
        if (width <= 0) {
            width = host.getResources().getDisplayMetrics().widthPixels;
        }
        suggestionAnchor = anchor;
        suggestionPopup.setAnchorView(anchor);
        suggestionPopup.setWidth(width);
        suggestionPopup.setHorizontalOffset(0);
        try {
            suggestionPopup.show();
        } catch (Exception ignored) {
            suggestionAnchor = null;
        }
    }

    void dismissUrlSuggestions() {
        suggestionGeneration++;
        suggestionBar = null;
        suggestionAnchor = null;
        if (suggestionPopup != null && suggestionPopup.isShowing()) {
            try {
                suggestionPopup.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    void selectUrlSuggestion(@NonNull EditText bar,
                                     @NonNull UrlSuggestion suggestion) {
        suppressSuggestionUpdates = true;
        bar.setText(suggestion.url);
        bar.setSelection(bar.getText().length());
        suppressSuggestionUpdates = false;
        dismissUrlSuggestions();
        if (bar == host.urlBar) {
            browser.navigateFromBar();
        } else {
            browser.navigateFromStart();
        }
    }


}
