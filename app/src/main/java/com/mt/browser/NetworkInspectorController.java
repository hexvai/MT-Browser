package com.mt.browser;

import android.app.Dialog;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * DevTools-style Network inspector for the current tab: captured
 * fetch/XHR/document requests with method/status/type badges, search and
 * filters, and a detail screen (Headers | Request | Response | Preview)
 * with Raw/Pretty JSON, syntax highlighting, expandable JSON tree,
 * in-response search, copy/format/download/share.
 *
 * <p>Encrypted and decrypted data are shown separately: the response as
 * captured, plus plaintext only when the site's own JS produced it
 * (JSON.parse / CryptoJS / WebCrypto / atob hooks). When no plaintext was
 * captured the classification label says so plainly.
 */
final class NetworkInspectorController {

    private final MainActivity host;

    NetworkInspectorController(@NonNull MainActivity host) {
        this.host = host;
    }

    private boolean night() {
        return host.browserSettings.isNightModeActive();
    }

    // ------------------------------------------------------------------ list

    void show() {
        Tab tab = host.getActiveTab();
        if (tab == null) {
            return;
        }
        Dialog dialog = fullscreenDialog(R.layout.dialog_network_inspector);
        View content = dialog.findViewById(android.R.id.content);
        RecyclerView list = content.findViewById(R.id.inspectorList);
        TextView empty = content.findViewById(R.id.inspectorEmpty);
        EditText search = content.findViewById(R.id.inspectorSearch);
        LinearLayout chips = content.findViewById(R.id.inspectorChips);
        TextView pauseBtn = content.findViewById(R.id.inspectorPauseBtn);
        list.setLayoutManager(new LinearLayoutManager(host));
        EntryAdapter adapter = new EntryAdapter(entry -> showDetail(tab, entry));
        list.setAdapter(adapter);

        final InspectorLog.Filter[] filter = {InspectorLog.Filter.ALL};
        final String[] query = {""};
        Runnable refresh = () -> {
            List<InspectorLog.Entry> visible = InspectorLog.filter(
                    tab.inspector.snapshot(), query[0], filter[0]);
            adapter.submit(visible);
            empty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
            pauseBtn.setText(tab.inspector.paused
                    ? R.string.inspector_resume : R.string.inspector_pause);
        };

        InspectorLog.Filter[] filters = InspectorLog.Filter.values();
        String[] labels = {"All", "API", "JSON", "Encrypted", "Decrypted"};
        List<TextView> chipViews = new ArrayList<>();
        for (int i = 0; i < filters.length; i++) {
            final InspectorLog.Filter value = filters[i];
            TextView chip = makeChip(labels[i], value == filter[0]);
            chip.setOnClickListener(v -> {
                filter[0] = value;
                for (int j = 0; j < chipViews.size(); j++) {
                    styleChip(chipViews.get(j), filters[j] == value);
                }
                refresh.run();
            });
            chipViews.add(chip);
            chips.addView(chip);
        }

        content.findViewById(R.id.inspectorBack)
                .setOnClickListener(v -> dialog.dismiss());
        pauseBtn.setOnClickListener(v -> {
            tab.inspector.paused = !tab.inspector.paused;
            refresh.run();
        });
        content.findViewById(R.id.inspectorClearBtn).setOnClickListener(v -> {
            tab.inspector.clear();
            refresh.run();
        });
        search.addTextChangedListener(simpleWatcher(text -> {
            query[0] = text;
            refresh.run();
        }));

        refresh.run();
        dialog.show();
        Handler handler = new Handler(Looper.getMainLooper());
        final boolean[] open = {true};
        dialog.setOnDismissListener(d -> open[0] = false);
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (!open[0] || !dialog.isShowing()) {
                    return;
                }
                refresh.run();
                handler.postDelayed(this, 500L);
            }
        };
        handler.postDelayed(poll, 500L);
    }

    // ---------------------------------------------------------------- detail

    private enum DetailTab { HEADERS, REQUEST, RESPONSE, PREVIEW }

    private void showDetail(@NonNull Tab tab, @NonNull InspectorLog.Entry entry) {
        Dialog dialog = fullscreenDialog(R.layout.dialog_inspector_detail);
        View content = dialog.findViewById(android.R.id.content);
        TextView title = content.findViewById(R.id.inspectorDetailTitle);
        title.setText(entry.method + "  "
                + (entry.status > 0 ? entry.status : "—") + "  " + entry.url);
        LinearLayout tabsRow = content.findViewById(R.id.inspectorDetailTabs);
        LinearLayout viewChips = content.findViewById(R.id.inspectorViewChips);
        View responseBar = content.findViewById(R.id.inspectorResponseBar);
        EditText bodySearch = content.findViewById(R.id.inspectorBodySearch);
        TextView matchCount = content.findViewById(R.id.inspectorMatchCount);
        TextView bodyText = content.findViewById(R.id.inspectorBodyText);
        View bodyScroll = content.findViewById(R.id.inspectorBodyScroll);
        RecyclerView tree = content.findViewById(R.id.inspectorTree);
        LinearLayout actions = content.findViewById(R.id.inspectorActions);
        tree.setLayoutManager(new LinearLayoutManager(host));

        final DetailTab[] currentTab = {DetailTab.RESPONSE};
        final boolean[] pretty = {true};
        // Body source: false = captured response, true = decrypted/decoded.
        final boolean[] plainSource = {entry.decryptedBody != null
                || entry.source == InspectorLog.Source.DECRYPTED
                || entry.source == InspectorLog.Source.DECODED};
        final String[] bodyQuery = {""};
        final Set<String> expanded = new HashSet<>();
        final String[] displayedText = {""};

        Runnable render = () -> {
            boolean responseLike = currentTab[0] == DetailTab.RESPONSE
                    || currentTab[0] == DetailTab.PREVIEW;
            responseBar.setVisibility(responseLike ? View.VISIBLE : View.GONE);
            String body = plainSource[0] ? plainBody(entry) : entry.responseBody;
            if (currentTab[0] == DetailTab.PREVIEW) {
                InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(
                        body == null ? "" : body);
                if (root != null) {
                    bodyScroll.setVisibility(View.GONE);
                    tree.setVisibility(View.VISIBLE);
                    if (expanded.isEmpty()) {
                        // Expand first-level containers by default.
                        for (InspectorLogic.TreeRow row
                                : InspectorLogic.flattenTree(root, expanded)) {
                            if (row.depth == 1 && row.node.isContainer()) {
                                expanded.add(row.path);
                            }
                        }
                    }
                    TreeAdapter treeAdapter = new TreeAdapter(
                            InspectorLogic.flattenTree(root, expanded));
                    treeAdapter.onToggle = path -> {
                        if (!expanded.remove(path)) {
                            expanded.add(path);
                        }
                        treeAdapter.submit(
                                InspectorLogic.flattenTree(root, expanded));
                    };
                    tree.setAdapter(treeAdapter);
                    displayedText[0] = InspectorLogic.prettyJson(body);
                    if (displayedText[0] == null) {
                        displayedText[0] = body == null ? "" : body;
                    }
                    updateMatchCount(matchCount, displayedText[0], bodyQuery[0]);
                    return;
                }
                // Not JSON: fall through to text view.
            }
            tree.setVisibility(View.GONE);
            bodyScroll.setVisibility(View.VISIBLE);
            String text;
            boolean jsonHighlight = false;
            switch (currentTab[0]) {
                case HEADERS:
                    text = headersText(entry);
                    break;
                case REQUEST:
                    text = entry.requestBody == null
                            ? "(no request body captured)"
                            : prettyOrRaw(entry.requestBody, pretty[0]);
                    jsonHighlight = InspectorLogic.tryParseJson(
                            entry.requestBody == null ? "" : entry.requestBody) != null;
                    break;
                case PREVIEW:
                    text = body == null || body.isEmpty()
                            ? host.getString(R.string.inspector_no_body)
                            : body + "\n\n(Preview tree needs JSON — showing raw text)";
                    break;
                default: // RESPONSE
                    if (body == null || body.isEmpty()) {
                        text = entry.source == InspectorLog.Source.INTERCEPT
                                ? host.getString(R.string.inspector_no_body)
                                : "(empty response body)"
                                + (entry.classification.label != null
                                ? "\n\n" + entry.classification.label : "");
                    } else {
                        String label = plainSource[0]
                                ? plainLabel(entry) : entry.classification.label;
                        text = label + "\n\n" + prettyOrRaw(body, pretty[0])
                                + (entry.truncated && !plainSource[0]
                                ? "\n\n… truncated at 512 KB" : "");
                        jsonHighlight = InspectorLogic.tryParseJson(body) != null;
                    }
                    break;
            }
            displayedText[0] = text;
            bodyText.setText(highlight(text, jsonHighlight, bodyQuery[0]));
            updateMatchCount(matchCount, text, bodyQuery[0]);
        };

        // Detail tabs
        DetailTab[] detailTabs = DetailTab.values();
        String[] tabLabels = {"Headers", "Request", "Response", "Preview"};
        List<TextView> tabChips = new ArrayList<>();
        for (int i = 0; i < detailTabs.length; i++) {
            final DetailTab value = detailTabs[i];
            TextView chip = makeChip(tabLabels[i], value == currentTab[0]);
            chip.setOnClickListener(v -> {
                currentTab[0] = value;
                for (int j = 0; j < tabChips.size(); j++) {
                    styleChip(tabChips.get(j), detailTabs[j] == value);
                }
                render.run();
            });
            tabChips.add(chip);
            tabsRow.addView(chip);
        }

        // Raw / Pretty + Response / Decrypted source chips
        TextView rawChip = makeChip("Raw", !pretty[0]);
        TextView prettyChip = makeChip("Pretty JSON", pretty[0]);
        rawChip.setOnClickListener(v -> {
            pretty[0] = false;
            styleChip(rawChip, true);
            styleChip(prettyChip, false);
            render.run();
        });
        prettyChip.setOnClickListener(v -> {
            pretty[0] = true;
            styleChip(rawChip, false);
            styleChip(prettyChip, true);
            render.run();
        });
        viewChips.addView(rawChip);
        viewChips.addView(prettyChip);
        if (hasPlain(entry) && entry.responseBody != null
                && entry.source != InspectorLog.Source.DECRYPTED
                && entry.source != InspectorLog.Source.DECODED) {
            TextView responseChip = makeChip("Response", !plainSource[0]);
            TextView plainChip = makeChip(
                    entry.decryptedBody != null ? "Decrypted" : "Decoded",
                    plainSource[0]);
            responseChip.setOnClickListener(v -> {
                plainSource[0] = false;
                styleChip(responseChip, true);
                styleChip(plainChip, false);
                expanded.clear();
                render.run();
            });
            plainChip.setOnClickListener(v -> {
                plainSource[0] = true;
                styleChip(responseChip, false);
                styleChip(plainChip, true);
                expanded.clear();
                render.run();
            });
            viewChips.addView(responseChip);
            viewChips.addView(plainChip);
        }

        bodySearch.addTextChangedListener(simpleWatcher(text -> {
            bodyQuery[0] = text;
            render.run();
        }));

        // Actions: Copy / Format / Download / Share
        addAction(actions, "Copy", v -> {
            String text = currentTab[0] == DetailTab.PREVIEW
                    ? displayedText[0]
                    : bodyForAction(entry, plainSource[0], pretty[0]);
            host.copyToClipboard(text);
            Toast.makeText(host, R.string.inspector_copied,
                    Toast.LENGTH_SHORT).show();
        });
        addAction(actions, "Format", v -> {
            pretty[0] = true;
            styleChip(rawChip, false);
            styleChip(prettyChip, true);
            if (currentTab[0] == DetailTab.HEADERS) {
                currentTab[0] = DetailTab.RESPONSE;
                for (int j = 0; j < tabChips.size(); j++) {
                    styleChip(tabChips.get(j),
                            detailTabs[j] == DetailTab.RESPONSE);
                }
            }
            render.run();
        });
        addAction(actions, "Download", v -> download(entry,
                bodyForAction(entry, plainSource[0], pretty[0])));
        addAction(actions, "Share", v -> share(
                bodyForAction(entry, plainSource[0], pretty[0])));

        content.findViewById(R.id.inspectorDetailBack)
                .setOnClickListener(v -> dialog.dismiss());
        render.run();
        dialog.show();
    }

    private boolean hasPlain(@NonNull InspectorLog.Entry entry) {
        return entry.decryptedBody != null
                || entry.classification.decodedPreview != null
                || entry.source == InspectorLog.Source.DECRYPTED
                || entry.source == InspectorLog.Source.DECODED;
    }

    @Nullable
    private String plainBody(@NonNull InspectorLog.Entry entry) {
        if (entry.decryptedBody != null) {
            return entry.decryptedBody;
        }
        if (entry.source == InspectorLog.Source.DECRYPTED
                || entry.source == InspectorLog.Source.DECODED) {
            return entry.responseBody;
        }
        return entry.classification.decodedPreview;
    }

    private String plainLabel(@NonNull InspectorLog.Entry entry) {
        if (entry.decryptedBody != null
                || entry.source == InspectorLog.Source.DECRYPTED) {
            return "Decrypted (site JS)"
                    + (entry.decryptedVia != null ? " via " + entry.decryptedVia : "");
        }
        return "Decoded (Base64/hex)"
                + (entry.decryptedVia != null ? " via " + entry.decryptedVia : "");
    }

    private String bodyForAction(@NonNull InspectorLog.Entry entry,
                                 boolean plainSource, boolean pretty) {
        String body = plainSource ? plainBody(entry) : entry.responseBody;
        if (body == null) {
            body = "";
        }
        return prettyOrRaw(body, pretty);
    }

    private String prettyOrRaw(@Nullable String body, boolean pretty) {
        if (body == null) {
            return "";
        }
        if (pretty) {
            String formatted = InspectorLogic.prettyJson(body);
            if (formatted != null) {
                return formatted;
            }
        }
        return body;
    }

    private String headersText(@NonNull InspectorLog.Entry entry) {
        StringBuilder out = new StringBuilder();
        out.append("URL: ").append(entry.url).append('\n');
        out.append("Method: ").append(entry.method).append('\n');
        out.append("Status: ")
                .append(entry.status > 0 ? entry.status
                        : "— (not exposed by WebView)").append('\n');
        out.append("Source: ").append(entry.source.name().toLowerCase(Locale.ROOT))
                .append('\n');
        out.append("Type: ").append(entry.classification.label).append('\n');
        if (entry.contentType != null) {
            out.append("Content-Type: ").append(entry.contentType).append('\n');
        }
        long size = entry.responseSize >= 0 ? entry.responseSize
                : entry.responseBody == null ? -1 : entry.responseBody.length();
        if (size >= 0) {
            out.append("Response size: ")
                    .append(InspectorLogic.formatSize(size))
                    .append(entry.truncated ? " (stored truncated at 512 KB)" : "")
                    .append('\n');
        }
        if (entry.decryptedBody != null) {
            out.append("Decrypted: captured via ")
                    .append(entry.decryptedVia == null ? "site JS" : entry.decryptedVia)
                    .append('\n');
        } else if (entry.classification.kind == InspectorLogic.Kind.ENCRYPTED) {
            out.append("Decrypted: not accessible (site JS did not expose "
                    + "plaintext via JSON.parse/CryptoJS/WebCrypto)\n");
        }
        out.append("\n— Request headers —\n");
        out.append(entry.requestHeaders == null
                ? "(none captured)" : entry.requestHeaders);
        out.append("\n\n— Response headers —\n");
        out.append(entry.responseHeaders == null
                ? "(not exposed by WebView for this request)"
                : entry.responseHeaders);
        return out.toString();
    }

    // ------------------------------------------------------------- actions

    private void download(@NonNull InspectorLog.Entry entry, @NonNull String text) {
        boolean json = InspectorLogic.tryParseJson(text) != null;
        String hostName = host.extractDomain(entry.url);
        if (hostName == null || hostName.isEmpty()) {
            hostName = "page";
        }
        String name = "inspector-" + hostName.replaceAll("[^A-Za-z0-9._-]", "_")
                + "-" + entry.seq + (json ? ".json" : ".txt");
        String mime = json ? "application/json" : "text/plain";
        new Thread(() -> {
            boolean ok = false;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    Uri uri = host.getContentResolver().insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri != null) {
                        try (OutputStream out = host.getContentResolver()
                                .openOutputStream(uri)) {
                            if (out != null) {
                                out.write(text.getBytes(StandardCharsets.UTF_8));
                                ok = true;
                            }
                        }
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        host.getContentResolver().update(uri, done, null, null);
                    }
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS);
                    if (dir != null && (dir.exists() || dir.mkdirs())) {
                        try (OutputStream out = new FileOutputStream(
                                new File(dir, name))) {
                            out.write(text.getBytes(StandardCharsets.UTF_8));
                            ok = true;
                        }
                    }
                }
            } catch (Exception ignored) {
                ok = false;
            }
            boolean saved = ok;
            host.runOnUiThread(() -> Toast.makeText(host, saved
                    ? host.getString(R.string.inspector_saved, name)
                    : host.getString(R.string.inspector_save_failed),
                    Toast.LENGTH_LONG).show());
        }, "inspector-download").start();
    }

    private void share(@NonNull String text) {
        String capped = text.length() > 200_000
                ? text.substring(0, 200_000) : text;
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, capped);
        try {
            host.startActivity(Intent.createChooser(intent, "Share response"));
        } catch (Exception ignored) {
            Toast.makeText(host, R.string.inspector_save_failed,
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------- rendering

    private Dialog fullscreenDialog(int layoutRes) {
        Dialog dialog = new Dialog(host,
                com.google.android.material.R.style.ThemeOverlay_Material3_BottomSheetDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View content = LayoutInflater.from(host).inflate(layoutRes, null);
        dialog.setContentView(content);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawableResource(android.R.color.transparent);
        }
        return dialog;
    }

    private TextView makeChip(@NonNull String label, boolean selected) {
        TextView chip = new TextView(host);
        chip.setText(label);
        chip.setTextSize(13f);
        chip.setGravity(android.view.Gravity.CENTER);
        chip.setMinHeight(host.dp(40));
        chip.setPadding(host.dp(14), host.dp(6), host.dp(14), host.dp(6));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginEnd(host.dp(8));
        params.bottomMargin = host.dp(6);
        chip.setLayoutParams(params);
        styleChip(chip, selected);
        return chip;
    }

    private void styleChip(@NonNull TextView chip, boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(host.dp(20));
        int accent = night() ? 0xFF8AB4F8 : 0xFF1A56DB;
        if (selected) {
            bg.setColor(accent);
            chip.setTextColor(night() ? 0xFF0B1B33 : 0xFFFFFFFF);
        } else {
            bg.setColor((accent & 0x00FFFFFF) | 0x1F000000);
            chip.setTextColor(accent);
        }
        chip.setBackground(bg);
    }

    private void addAction(@NonNull LinearLayout row, @NonNull String label,
                           @NonNull View.OnClickListener click) {
        TextView action = makeChip(label, false);
        action.setOnClickListener(click);
        row.addView(action);
    }

    private void chipColors(@NonNull TextView view, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(host.dp(12));
        bg.setColor((color & 0x00FFFFFF) | 0x26000000);
        view.setBackground(bg);
        view.setTextColor(color);
    }

    private void updateMatchCount(@NonNull TextView view, @NonNull String text,
                                  @NonNull String query) {
        if (query.isEmpty()) {
            view.setText("");
            return;
        }
        view.setText(InspectorLogic.countOccurrences(text, query) + " matches");
    }

    /** JSON syntax colors (when parseable) + search-match background. */
    private CharSequence highlight(@NonNull String text, boolean json,
                                   @NonNull String query) {
        if (text.length() > 200_000) {
            return text; // plain for very large bodies; search count still works
        }
        SpannableStringBuilder out = new SpannableStringBuilder(text);
        if (json) {
            int keyColor = night() ? 0xFF8AB4F8 : 0xFF1A56DB;
            int stringColor = night() ? 0xFFA5D6A7 : 0xFF2E7D32;
            int numberColor = night() ? 0xFFFFCC80 : 0xFFEF6C00;
            int literalColor = night() ? 0xFFCE93D8 : 0xFF7B1FA2;
            int i = 0;
            while (i < text.length()) {
                char c = text.charAt(i);
                if (c == '"') {
                    int end = i + 1;
                    while (end < text.length()) {
                        char ch = text.charAt(end);
                        if (ch == '\\') {
                            end += 2;
                            continue;
                        }
                        end++;
                        if (ch == '"') {
                            break;
                        }
                    }
                    int look = end;
                    while (look < text.length()
                            && Character.isWhitespace(text.charAt(look))) {
                        look++;
                    }
                    boolean isKey = look < text.length() && text.charAt(look) == ':';
                    out.setSpan(new ForegroundColorSpan(isKey ? keyColor : stringColor),
                            i, Math.min(end, text.length()),
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = end;
                } else if (c == '-' || (c >= '0' && c <= '9')) {
                    int end = i + 1;
                    while (end < text.length()) {
                        char ch = text.charAt(end);
                        if ((ch >= '0' && ch <= '9') || ch == '.' || ch == 'e'
                                || ch == 'E' || ch == '+' || ch == '-') {
                            end++;
                        } else {
                            break;
                        }
                    }
                    out.setSpan(new ForegroundColorSpan(numberColor), i, end,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = end;
                } else if (text.startsWith("true", i) || text.startsWith("false", i)
                        || text.startsWith("null", i)) {
                    int len = text.startsWith("false", i) ? 5 : 4;
                    out.setSpan(new ForegroundColorSpan(literalColor), i, i + len,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i += len;
                } else {
                    i++;
                }
            }
        }
        if (!query.isEmpty()) {
            String haystack = text.toLowerCase(Locale.ROOT);
            String needle = query.toLowerCase(Locale.ROOT);
            int from = 0;
            int spans = 0;
            while (spans < 500) {
                int found = haystack.indexOf(needle, from);
                if (found < 0) {
                    break;
                }
                out.setSpan(new BackgroundColorSpan(
                                night() ? 0x66FFEB3B : 0x66FFEB3B),
                        found, found + needle.length(),
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                from = found + needle.length();
                spans++;
            }
        }
        return out;
    }

    private interface TextCallback {
        void onText(String text);
    }

    private TextWatcher simpleWatcher(@NonNull TextCallback callback) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                callback.onText(s == null ? "" : s.toString());
            }
        };
    }

    // -------------------------------------------------------------- adapters

    private interface EntryClick {
        void onClick(InspectorLog.Entry entry);
    }

    private final class EntryAdapter
            extends RecyclerView.Adapter<EntryAdapter.Holder> {
        private final EntryClick click;
        private final SimpleDateFormat timeFormat =
                new SimpleDateFormat("hh:mm:ss a", Locale.US);
        private List<InspectorLog.Entry> items = new ArrayList<>();

        EntryAdapter(@NonNull EntryClick click) {
            this.click = click;
            setHasStableIds(true);
        }

        void submit(@NonNull List<InspectorLog.Entry> next) {
            List<InspectorLog.Entry> old = items;
            DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override public int getOldListSize() { return old.size(); }
                @Override public int getNewListSize() { return next.size(); }
                @Override public boolean areItemsTheSame(int o, int n) {
                    return old.get(o).seq == next.get(n).seq;
                }
                @Override public boolean areContentsTheSame(int o, int n) {
                    InspectorLog.Entry a = old.get(o);
                    InspectorLog.Entry b = next.get(n);
                    return a.status == b.status
                            && (a.decryptedBody == null) == (b.decryptedBody == null)
                            && a.badge().equals(b.badge());
                }
            });
            items = new ArrayList<>(next);
            diff.dispatchUpdatesTo(this);
        }

        @Override public long getItemId(int position) {
            return items.get(position).seq;
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(host)
                    .inflate(R.layout.item_inspector_entry, parent, false);
            return new Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            InspectorLog.Entry entry = items.get(position);
            holder.method.setText(entry.method);
            chipColors(holder.method, night() ? 0xFFB9B9FF : 0xFF5B5BD6);
            holder.status.setText(entry.status > 0
                    ? String.valueOf(entry.status) : "—");
            int statusColor;
            if (entry.status >= 200 && entry.status < 300) {
                statusColor = night() ? 0xFF81C784 : 0xFF2E7D32;
            } else if (entry.status >= 400) {
                statusColor = night() ? 0xFFFF8A80 : 0xFFC62828;
            } else if (entry.status >= 300) {
                statusColor = night() ? 0xFFFFCC80 : 0xFFEF6C00;
            } else {
                statusColor = night() ? 0xFFB0BEC5 : 0xFF607D8B;
            }
            chipColors(holder.status, statusColor);
            holder.badge.setText(entry.badge());
            int badgeColor;
            switch (entry.badge()) {
                case "Encrypted":
                    badgeColor = night() ? 0xFFFF8A80 : 0xFFC62828;
                    break;
                case "Decrypted":
                case "Decoded":
                    badgeColor = night() ? 0xFF81C784 : 0xFF2E7D32;
                    break;
                case "JSON":
                    badgeColor = night() ? 0xFF8AB4F8 : 0xFF1A56DB;
                    break;
                case "Base64":
                case "Hex":
                    badgeColor = night() ? 0xFFFFCC80 : 0xFFEF6C00;
                    break;
                default:
                    badgeColor = night() ? 0xFFB0BEC5 : 0xFF607D8B;
                    break;
            }
            chipColors(holder.badge, badgeColor);
            long size = entry.responseSize >= 0 ? entry.responseSize
                    : entry.responseBody == null ? -1 : entry.responseBody.length();
            holder.meta.setText(timeFormat.format(new Date(entry.timeMillis))
                    + (size >= 0 ? " · " + InspectorLogic.formatSize(size) : ""));
            holder.url.setText(entry.url.isEmpty()
                    ? "(page JS plaintext)" : entry.url);
            holder.itemView.setOnClickListener(v -> click.onClick(entry));
        }

        @Override public int getItemCount() {
            return items.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final TextView method;
            final TextView status;
            final TextView badge;
            final TextView meta;
            final TextView url;

            Holder(@NonNull View view) {
                super(view);
                method = view.findViewById(R.id.inspectorMethod);
                status = view.findViewById(R.id.inspectorStatus);
                badge = view.findViewById(R.id.inspectorBadge);
                meta = view.findViewById(R.id.inspectorMeta);
                url = view.findViewById(R.id.inspectorUrl);
            }
        }
    }

    private interface TreeToggle {
        void onToggle(String path);
    }

    private final class TreeAdapter
            extends RecyclerView.Adapter<TreeAdapter.Holder> {
        private List<InspectorLogic.TreeRow> rows;
        TreeToggle onToggle;

        TreeAdapter(@NonNull List<InspectorLogic.TreeRow> rows) {
            this.rows = rows;
        }

        void submit(@NonNull List<InspectorLogic.TreeRow> next) {
            rows = next;
            notifyDataSetChanged();
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView view = new TextView(host);
            view.setTypeface(Typeface.MONOSPACE);
            view.setTextSize(12f);
            view.setMinHeight(host.dp(40));
            view.setGravity(android.view.Gravity.CENTER_VERTICAL);
            view.setPadding(host.dp(16), host.dp(4), host.dp(16), host.dp(4));
            view.setBackgroundResource(
                    android.R.drawable.list_selector_background);
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            return new Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            InspectorLogic.TreeRow row = rows.get(position);
            StringBuilder indent = new StringBuilder();
            for (int i = 0; i < row.depth; i++) {
                indent.append("    ");
            }
            String marker = row.node.isContainer()
                    ? (row.expanded ? "▾ " : "▸ ") : "  ";
            String keyPart = row.key.isEmpty() ? "" : row.key + ": ";
            String summary = row.summary();
            if (summary.length() > 300) {
                summary = summary.substring(0, 300) + "…";
            }
            holder.text.setText(indent.toString() + marker + keyPart + summary);
            holder.text.setTextColor(night() ? 0xFFE8EAED : 0xFF202124);
            holder.itemView.setOnClickListener(v -> {
                if (row.node.isContainer() && onToggle != null) {
                    onToggle.onToggle(row.path);
                }
            });
        }

        @Override public int getItemCount() {
            return rows.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final TextView text;

            Holder(@NonNull TextView view) {
                super(view);
                text = view;
            }
        }
    }
}
