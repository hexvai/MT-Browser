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
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Developer Tools shell (Phase 1): Network | Response | Decryption |
 * JSON | Source | Media | History over the per-tab, memory-only capture.
 * Page Source and the media sniffer list are embedded here instead of
 * living in separate tools; their menu entries open this shell at the
 * matching tab. Lime-green accent (UiTokens.devToolsAccent).
 *
 * <p>Honest labels throughout: <b>Captured</b> = observed request/response
 * or crypto call, <b>Decrypted</b> = plaintext the site's own JS produced
 * (JSON.parse / CryptoJS / WebCrypto / atob hooks), <b>Inferred</b> =
 * heuristic classification. Keys/IVs are never read, guessed or exported.
 * Sensitive headers are masked by default (tap Reveal in Headers) and
 * always masked in HAR. Large JSON parses off the UI thread and renders
 * lazily (child-limited tree, chunked text).
 */
final class NetworkInspectorController {

    private final MainActivity host;
    private InspectorExporter exporter;
    private final ExecutorService bg = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "inspector-bg");
        t.setDaemon(true);
        return t;
    });

    enum Section { NETWORK, RESPONSE, DECRYPTION, JSON, SOURCE, MEDIA, HISTORY }

    // Per-show state, reset in show().
    private Tab tab;
    private Dialog dialog;
    private FrameLayout content;
    private Section section = Section.NETWORK;
    private final InspectorTools.FilterSpec filter = new InspectorTools.FilterSpec();
    private boolean filtersOpen;
    private long viewingSessionId = -1; // -1 = live current
    private InspectorLog.Entry compareA;
    private InspectorLog.Entry detailEntry;
    private final List<TextView> sectionChips = new ArrayList<>();
    private TextView pauseBtn;
    private boolean open;
    private String lastLiveSignature = "";
    private String sourceCache;
    private final boolean[] mediaAlive = {false};

    NetworkInspectorController(@NonNull MainActivity host) {
        this.host = host;
        this.exporter = new InspectorExporter(host, bg);
    }

    private boolean night() {
        return host.browserSettings.isNightModeActive();
    }

    private int textColor() { return UiTokens.textColor(night()); }
    private int mutedColor() { return UiTokens.mutedColor(night()); }
    private int accent() { return UiTokens.devToolsAccent(night()); }
    private int dividerColor() { return UiTokens.dividerColor(night()); }

    // ------------------------------------------------------------------ show

    void show() {
        show(Section.NETWORK);
    }

    void show(Section startSection) {
        Tab active = host.getActiveTab();
        if (active == null) {
            return;
        }
        tab = active;
        section = startSection;
        viewingSessionId = -1;
        compareA = null;
        detailEntry = null;
        filtersOpen = false;
        filter.query = "";
        filter.domain = null;
        filter.method = null;
        filter.statusClass = null;
        filter.type = null;
        filter.capture = null;
        sourceCache = null;
        mediaAlive[0] = false;

        dialog = new Dialog(host,
                com.google.android.material.R.style.ThemeOverlay_Material3_BottomSheetDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(host)
                .inflate(R.layout.dialog_network_inspector, null);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawableResource(android.R.color.transparent);
        }
        content = root.findViewById(R.id.inspectorContent);
        pauseBtn = root.findViewById(R.id.inspectorPauseBtn);
        root.findViewById(R.id.inspectorBack)
                .setOnClickListener(v -> dialog.dismiss());
        pauseBtn.setOnClickListener(v -> {
            tab.inspector.paused = !tab.inspector.paused;
            refreshHeader();
            renderSection();
        });
        root.findViewById(R.id.inspectorHarBtn).setOnClickListener(v ->
                exporter.exportHar(currentSession()));
        root.findViewById(R.id.inspectorClearBtn).setOnClickListener(v -> {
            if (viewingSessionId >= 0) {
                tab.inspector.clearSession(viewingSessionId);
                viewingSessionId = -1;
            } else {
                tab.inspector.clear();
            }
            compareA = null;
            detailEntry = null;
            renderSection();
        });

        LinearLayout sections = root.findViewById(R.id.inspectorSections);
        sections.removeAllViews();
        sectionChips.clear();
        String[] labels = {"Network", "Response", "Decryption", "JSON",
                "Source", "Media", "History"};
        Section[] values = Section.values();
        for (int i = 0; i < values.length; i++) {
            final Section value = values[i];
            TextView chip = makeChip(labels[i], value == section);
            chip.setOnClickListener(v -> {
                section = value;
                styleSectionChips();
                renderSection();
            });
            sectionChips.add(chip);
            sections.addView(chip);
        }

        refreshHeader();
        renderSection();
        dialog.show();
        open = true;
        dialog.setOnDismissListener(d -> {
            open = false;
            mediaAlive[0] = false;
        });
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (!open || dialog == null || !dialog.isShowing()) {
                    return;
                }
                // Live refresh only where it helps and never under detail.
                if (detailEntry == null && viewingSessionId < 0
                        && (section == Section.NETWORK
                        || section == Section.DECRYPTION)) {
                    InspectorLog.Session session = currentSession();
                    long decrypted = 0;
                    for (InspectorLog.Entry e : session.entries) {
                        if (e.decryptedBody != null) decrypted++;
                    }
                    String signature = session.entries.size() + ":"
                            + session.crypto.size() + ":" + decrypted + ":"
                            + tab.inspector.paused;
                    if (!signature.equals(lastLiveSignature)) {
                        lastLiveSignature = signature;
                        renderSection(true);
                    }
                }
                handler.postDelayed(this, 700L);
            }
        };
        handler.postDelayed(poll, 700L);
    }

    private void styleSectionChips() {
        Section[] values = Section.values();
        for (int i = 0; i < sectionChips.size(); i++) {
            styleChip(sectionChips.get(i), values[i] == section);
        }
    }

    private void refreshHeader() {
        if (pauseBtn != null) {
            pauseBtn.setText(tab.inspector.paused
                    ? R.string.inspector_resume : R.string.inspector_pause);
        }
    }

    /** Session being viewed (live current unless a past one is pinned). */
    private InspectorLog.Session currentSession() {
        List<InspectorLog.Session> sessions = tab.inspector.sessions();
        if (viewingSessionId >= 0) {
            for (InspectorLog.Session s : sessions) {
                if (s.id == viewingSessionId) {
                    return s;
                }
            }
            viewingSessionId = -1;
        }
        return sessions.get(0);
    }

    private void renderSection() {
        renderSection(false);
    }

    private void renderSection(boolean liveRefresh) {
        if (content == null) {
            return;
        }
        // Preserve search focus/text across live refreshes by not
        // re-rendering Network while its search box has focus.
        if (liveRefresh && content.findFocus() instanceof EditText) {
            return;
        }
        if (section != Section.MEDIA) {
            mediaAlive[0] = false;
        }
        content.removeAllViews();
        switch (section) {
            case RESPONSE:
                content.addView(buildResponseSection());
                break;
            case SOURCE:
                content.addView(buildSource());
                break;
            case MEDIA:
                content.addView(buildMedia());
                break;
            case DECRYPTION:
                content.addView(buildDecryption());
                break;
            case JSON:
                content.addView(buildJsonExplorer());
                break;
            case HISTORY:
                content.addView(buildHistory());
                break;
            default:
                content.addView(buildNetwork());
                break;
        }
    }

    // --------------------------------------------------------------- network

    private View buildNetwork() {
        InspectorLog.Session session = currentSession();
        List<InspectorLog.Entry> all = session.entries;
        List<InspectorLog.Entry> visible =
                InspectorTools.applyFilter(all, filter);

        LinearLayout root = column();
        if (!session.current) {
            root.addView(banner("Viewing past session · "
                    + timeText(session.startedAt) + " · "
                    + InspectorTools.maskUrlForList(session.pageUrl),
                    "Back to live", v -> {
                        viewingSessionId = -1;
                        renderSection();
                    }));
        }
        if (compareA != null) {
            root.addView(banner("Compare A selected: " + compareA.method + " "
                            + InspectorTools.pathOf(compareA.url)
                            + " — tap another request",
                    "Cancel", v -> {
                        compareA = null;
                        renderSection();
                    }));
        }

        // Search + filter toggle
        LinearLayout searchRow = row();
        searchRow.setPadding(host.dp(12), host.dp(2), host.dp(12), host.dp(2));
        EditText search = new EditText(host);
        search.setHint(R.string.inspector_search_hint);
        search.setSingleLine(true);
        search.setText(filter.query);
        search.setSelection(search.getText().length());
        search.setTextColor(textColor());
        search.setHintTextColor(mutedColor());
        search.setTextSize(14f);
        search.setBackground(null);
        search.addTextChangedListener(simpleWatcher(text -> {
            filter.query = text;
            renderSection();
            // Restore focus to the rebuilt search box.
            View focus = content.findViewWithTag("inspectorSearch");
            if (focus != null) {
                focus.requestFocus();
                if (focus instanceof EditText) {
                    EditText et = (EditText) focus;
                    et.setSelection(et.getText().length());
                }
            }
        }));
        search.setTag("inspectorSearch");
        searchRow.addView(search, weightParams(1));
        TextView filterBtn = makeChip(filtersOpen ? "Filters ▴" : "Filters ▾",
                !filter.isEmpty());
        filterBtn.setOnClickListener(v -> {
            filtersOpen = !filtersOpen;
            renderSection();
        });
        searchRow.addView(filterBtn);
        root.addView(searchRow);
        root.addView(divider());

        if (filtersOpen) {
            root.addView(filterRow("Domain", null,
                    InspectorTools.domainsOf(all), filter.domain,
                    v -> filter.domain = v));
            root.addView(filterRow("Method", null,
                    InspectorTools.methodsOf(all), filter.method,
                    v -> filter.method = v));
            List<String> statuses = new ArrayList<>();
            statuses.add("2xx"); statuses.add("3xx"); statuses.add("4xx");
            statuses.add("5xx"); statuses.add("error"); statuses.add("unknown");
            root.addView(filterRow("Status", null, statuses, filter.statusClass,
                    v -> filter.statusClass = v));
            List<String> types = new ArrayList<>();
            types.add("API"); types.add("JSON"); types.add("Encrypted");
            types.add("Decrypted"); types.add("HTML"); types.add("XML");
            types.add("Text");
            root.addView(filterRow("Type", null, types, filter.type,
                    v -> filter.type = v));
            List<String> captures = new ArrayList<>();
            captures.add("JS-observed"); captures.add("Native");
            captures.add("Proxy"); captures.add("Decrypted");
            captures.add("Inferred");
            root.addView(filterRow("Capture", null, captures, filter.capture,
                    v -> filter.capture = v));
            root.addView(divider());
        }

        TextView summary = smallText(visible.size() + " of " + all.size()
                + " requests · memory only · JS-observed = fetch/XHR hook, "
                + "Native = WebView intercept/media metadata, "
                + "Proxy = local HTTP proxy (HTTPS stays opaque CONNECT) · "
                + "long-press to compare");
        summary.setPadding(host.dp(14), host.dp(6), host.dp(14), host.dp(2));
        root.addView(summary);

        boolean wide = host.getResources().getDisplayMetrics().widthPixels
                / host.getResources().getDisplayMetrics().density >= 720;
        LinearLayout body = row();
        body.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout listFrame = new FrameLayout(host);
        RecyclerView list = new RecyclerView(host);
        list.setLayoutManager(new LinearLayoutManager(host));
        long windowStart = Long.MAX_VALUE;
        long windowEnd = Long.MIN_VALUE;
        for (InspectorLog.Entry e : all) {
            windowStart = Math.min(windowStart, e.timeMillis);
            windowEnd = Math.max(windowEnd,
                    e.timeMillis + Math.max(0, e.durationMs));
        }
        if (all.isEmpty()) {
            windowStart = session.startedAt;
            windowEnd = windowStart + 1;
        }
        final long ws = windowStart;
        final long we = Math.max(windowEnd, windowStart + 1);
        EntryAdapter adapter = new EntryAdapter(ws, we);
        list.setAdapter(adapter);
        adapter.submit(visible);
        listFrame.addView(list, matchParams());
        if (visible.isEmpty()) {
            TextView empty = new TextView(host);
            empty.setText(all.isEmpty()
                    ? host.getString(R.string.inspector_empty)
                    : "No requests match the current filters.");
            empty.setTextColor(mutedColor());
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(host.dp(24), host.dp(24), host.dp(24), host.dp(24));
            listFrame.addView(empty, matchParams());
        }
        body.addView(listFrame, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, wide ? 0.45f : 1f));

        if (wide) {
            View sep = new View(host);
            sep.setBackgroundColor(dividerColor());
            body.addView(sep, new LinearLayout.LayoutParams(
                    host.dp(1), ViewGroup.LayoutParams.MATCH_PARENT));
            FrameLayout pane = new FrameLayout(host);
            if (detailEntry != null) {
                pane.addView(buildDetail(detailEntry, false), matchParams());
            } else {
                TextView hint = smallText("Select a request to inspect");
                hint.setGravity(Gravity.CENTER);
                pane.addView(hint, matchParams());
            }
            body.addView(pane, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 0.55f));
        }
        root.addView(body);
        return root;
    }

    private interface FilterPick {
        void pick(@Nullable String value);
    }

    private View filterRow(String label, @Nullable String unused,
                           List<String> options, @Nullable String selected,
                           FilterPick pick) {
        LinearLayout row = row();
        row.setPadding(host.dp(12), host.dp(2), host.dp(12), host.dp(2));
        TextView name = smallText(label);
        name.setMinWidth(host.dp(58));
        row.addView(name);
        LinearLayout chips = row();
        TextView allChip = makeChip("All", selected == null);
        allChip.setOnClickListener(v -> {
            pick.pick(null);
            renderSection();
        });
        chips.addView(allChip);
        for (String option : options) {
            TextView chip = makeChip(option, option.equals(selected));
            chip.setOnClickListener(v -> {
                pick.pick(option.equals(selected) ? null : option);
                renderSection();
            });
            chips.addView(chip);
        }
        HorizontalScrollView scroll = new HorizontalScrollView(host);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(chips);
        row.addView(scroll, weightParams(1));
        return row;
    }

    private void onEntryTap(InspectorLog.Entry entry) {
        if (compareA != null && compareA.seq != entry.seq) {
            InspectorLog.Entry a = compareA;
            compareA = null;
            showCompare(a, entry);
            return;
        }
        detailEntry = entry;
        boolean wide = host.getResources().getDisplayMetrics().widthPixels
                / host.getResources().getDisplayMetrics().density >= 720;
        if (wide && section == Section.NETWORK) {
            renderSection();
        } else {
            section = Section.RESPONSE;
            styleSectionChips();
            renderSection();
        }
    }

    private void onEntryLongPress(InspectorLog.Entry entry) {
        if (compareA != null && compareA.seq != entry.seq) {
            InspectorLog.Entry a = compareA;
            compareA = null;
            showCompare(a, entry);
        } else {
            compareA = entry;
            Toast.makeText(host, "Compare A selected — tap another request",
                    Toast.LENGTH_SHORT).show();
            renderSection();
        }
    }

    // ---------------------------------------------------------------- detail

    private enum DetailTab { HEADERS, PAYLOAD, RESPONSE, TIMING }

    private View buildDetail(InspectorLog.Entry entry, boolean withBack) {
        LinearLayout root = column();
        LinearLayout titleRow = row();
        titleRow.setPadding(host.dp(6), host.dp(4), host.dp(12), host.dp(2));
        if (withBack) {
            TextView back = textButton("‹ Back");
            back.setOnClickListener(v -> {
                section = Section.NETWORK;
                styleSectionChips();
                renderSection();
            });
            titleRow.addView(back);
        }
        TextView title = new TextView(host);
        title.setText(entry.method + "  "
                + (entry.status > 0 ? entry.status
                : entry.status == 0 ? "error" : "—") + "  "
                + InspectorTools.pathOf(entry.url));
        title.setTextColor(textColor());
        title.setTextSize(14f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setMaxLines(2);
        titleRow.addView(title, weightParams(1));
        root.addView(titleRow);
        TextView sub = smallText(entry.badge() + " · "
                + entry.captureLabel() + " · " + entry.frameLabel() + " · "
                + InspectorLogic.formatSize(InspectorTools.sizeOf(entry))
                + " · " + InspectorTools.formatDuration(entry.durationMs)
                + " · " + timeText(entry.timeMillis));
        sub.setPadding(host.dp(14), 0, host.dp(14), host.dp(4));
        root.addView(sub);

        FrameLayout pane = new FrameLayout(host);
        pane.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout tabs = row();
        tabs.setPadding(host.dp(12), 0, host.dp(12), host.dp(2));
        DetailTab[] values = DetailTab.values();
        String[] labels = {"Headers", "Payload", "Response", "Timing"};
        List<TextView> chips = new ArrayList<>();
        final DetailTab[] current = {DetailTab.RESPONSE};
        Runnable renderPane = () -> {
            pane.removeAllViews();
            switch (current[0]) {
                case HEADERS:
                    pane.addView(scrollText(headersView(entry)));
                    break;
                case PAYLOAD:
                    pane.addView(buildBodyView(entry, entry.requestBody,
                            "(no request payload captured)", false));
                    break;
                case TIMING:
                    pane.addView(scrollText(timingView(entry)));
                    break;
                default:
                    pane.addView(buildResponseView(entry));
                    break;
            }
        };
        for (int i = 0; i < values.length; i++) {
            final DetailTab value = values[i];
            TextView chip = makeChip(labels[i], value == current[0]);
            chip.setOnClickListener(v -> {
                current[0] = value;
                for (int j = 0; j < chips.size(); j++) {
                    styleChip(chips.get(j), values[j] == value);
                }
                renderPane.run();
            });
            chips.add(chip);
            tabs.addView(chip);
        }
        HorizontalScrollView tabScroll = new HorizontalScrollView(host);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.addView(tabs);
        root.addView(tabScroll);
        root.addView(divider());
        root.addView(pane);
        renderPane.run();
        return root;
    }

    private String labelFor(InspectorLog.Entry entry) {
        if (entry.decryptedBody != null
                || entry.source == InspectorLog.Source.DECRYPTED) {
            return "Decrypted (site JS)";
        }
        if (entry.source == InspectorLog.Source.DECODED) {
            return "Decoded (site JS)";
        }
        if (entry.classification.kind == InspectorLogic.Kind.ENCRYPTED) {
            return "Inferred encrypted";
        }
        return "Captured";
    }

    private View headersView(InspectorLog.Entry entry) {
        LinearLayout root = column();
        root.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(14));
        String statusText = entry.status > 0 ? String.valueOf(entry.status)
                : entry.status == 0 ? "error"
                : (entry.source == InspectorLog.Source.PROXY
                        || entry.source == InspectorLog.Source.NATIVE_MEDIA)
                        ? "— (not captured)" : "— (not exposed by WebView)";
        String sourceNote = "";
        if (entry.source == InspectorLog.Source.INTERCEPT) {
            sourceNote = "\nNote: native WebView intercept — response body and "
                    + "status are not exposed by WebView";
        } else if (entry.source == InspectorLog.Source.NATIVE_MEDIA) {
            sourceNote = "\nNote: native media capture — request metadata only; "
                    + "response status/headers are not exposed by WebView";
        } else if (entry.source == InspectorLog.Source.PROXY) {
            sourceNote = entry.proxyTunnel
                    ? "\nNote: HTTPS CONNECT tunnel — TLS headers/body inside "
                    + "the tunnel are not visible to the local proxy"
                    : "\nNote: metadata observed by the local HTTP proxy; "
                    + "response bodies are not stored";
        }
        boolean sizeKnown = entry.responseSize >= 0
                || entry.responseBody != null;
        String sizeLine = sizeKnown
                ? InspectorLogic.formatSize(InspectorTools.sizeOf(entry))
                : (entry.source == InspectorLog.Source.PROXY
                        || entry.source == InspectorLog.Source.NATIVE_MEDIA)
                        ? "not captured (metadata only)" : "0 B";
        root.addView(monoText("URL: " + entry.url
                + "\nMethod: " + entry.method
                + "\nStatus: " + statusText
                                + "\nCapture: " + entry.captureLabel()
                + "\nFrame: " + entry.frameLabel()
                + sourceNote
                + "\nType: " + entry.classification.label
                + (entry.contentType != null
                ? "\nContent-Type: " + entry.contentType : "")
                + "\nResponse size: " + sizeLine
                + (entry.contentLength >= 0 ? " (Content-Length "
                + InspectorLogic.formatSize(entry.contentLength) + ")" : "")
                + (entry.truncated ? " · stored truncated at 512 KB" : "")));
        for (String line : InspectorTools.analyze(entry)) {
            TextView warn = smallText("• " + line);
            warn.setPadding(0, host.dp(3), 0, 0);
            root.addView(warn);
        }
        final boolean[] revealed = {false};
        TextView revealBtn = makeChip("Reveal sensitive headers", false);
        LinearLayout headersBox = column();
        Runnable fill = () -> {
            headersBox.removeAllViews();
            headersBox.addView(sectionTitle("Request headers"));
            headersBox.addView(monoText(entry.requestHeaders == null
                    ? "(none captured)"
                    : revealed[0] ? entry.requestHeaders
                    : InspectorTools.maskHeaders(entry.requestHeaders)));
            headersBox.addView(sectionTitle("Response headers"));
            String noResponseHeaders = entry.source == InspectorLog.Source.NATIVE_MEDIA
                    ? "(not exposed by WebView for native media capture)"
                    : entry.source == InspectorLog.Source.PROXY
                    ? (entry.proxyTunnel
                    ? "(not visible inside opaque CONNECT tunnel)"
                    : "(none captured by local proxy)")
                    : "(not exposed by WebView for this request)";
            headersBox.addView(monoText(entry.responseHeaders == null
                    || entry.responseHeaders.isEmpty()
                    ? noResponseHeaders
                    : revealed[0] ? entry.responseHeaders
                    : InspectorTools.maskHeaders(entry.responseHeaders)));
        };
        revealBtn.setOnClickListener(v -> {
            revealed[0] = !revealed[0];
            styleChip(revealBtn, revealed[0]);
            revealBtn.setText(revealed[0]
                    ? "Hide sensitive headers" : "Reveal sensitive headers");
            fill.run();
        });
        LinearLayout revealRow = row();
        revealRow.setPadding(0, host.dp(10), 0, 0);
        revealRow.addView(revealBtn);
        root.addView(revealRow);
        root.addView(headersBox);
        fill.run();
        LinearLayout actions = row();
        actions.setPadding(0, host.dp(12), 0, 0);
        actions.addView(actionChip("Copy URL", v -> exporter.copy(entry.url)));
        actions.addView(actionChip("Compare…", v -> {
            compareA = entry;
            detailEntry = null;
            section = Section.NETWORK;
            styleSectionChips();
            renderSection();
            Toast.makeText(host, "Tap another request to compare",
                    Toast.LENGTH_SHORT).show();
        }));
        root.addView(actions);
        return root;
    }

    private View timingView(InspectorLog.Entry entry) {
        InspectorLog.Session session = currentSession();
        long windowStart = Long.MAX_VALUE;
        long windowEnd = Long.MIN_VALUE;
        for (InspectorLog.Entry e : session.entries) {
            windowStart = Math.min(windowStart, e.timeMillis);
            windowEnd = Math.max(windowEnd, e.timeMillis + Math.max(0, e.durationMs));
        }
        if (session.entries.isEmpty()) {
            windowStart = entry.timeMillis;
            windowEnd = windowStart + 1;
        }
        float[] f = InspectorTools.timelineFractions(entry.timeMillis,
                entry.durationMs, windowStart, Math.max(windowEnd, windowStart + 1));
        LinearLayout root = column();
        root.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(14));
        root.addView(monoText("Started: " + timeText(entry.timeMillis)
                + "\nDuration: " + InspectorTools.formatDuration(entry.durationMs)
                + (entry.durationMs < 0
                ? " (not measurable for intercept entries)" : "")
                + "\nSession offset: +"
                + InspectorTools.formatDuration(entry.timeMillis - windowStart)
                + "\nResponse size: "
                + InspectorLogic.formatSize(InspectorTools.sizeOf(entry))
                + (entry.contentLength >= 0 ? "\nContent-Length: "
                + InspectorLogic.formatSize(entry.contentLength) : "")
                + (entry.error != null ? "\nError: " + entry.error : "")));
        // Timeline bar
        LinearLayout track = row();
        track.setPadding(0, host.dp(14), 0, host.dp(6));
        View spacer = new View(host);
        View bar = new View(host);
        bar.setBackgroundColor(statusColor(entry));
        View rest = new View(host);
        track.addView(spacer, new LinearLayout.LayoutParams(
                0, host.dp(8), f[0]));
        track.addView(bar, new LinearLayout.LayoutParams(
                0, host.dp(8), f[1]));
        track.addView(rest, new LinearLayout.LayoutParams(
                0, host.dp(8), Math.max(0f, 1f - f[0] - f[1])));
        root.addView(track);
        root.addView(smallText("Position inside the capture session window"));
        for (String line : InspectorTools.analyze(entry)) {
            TextView warn = smallText("• " + line);
            warn.setPadding(0, host.dp(4), 0, 0);
            root.addView(warn);
        }
        return root;
    }

    /** Response tab: source (captured/decrypted) + Raw/Pretty/Tree modes. */
    private View buildResponseView(InspectorLog.Entry entry) {
        boolean hasPlain = entry.decryptedBody != null
                || entry.classification.decodedPreview != null;
        if (!hasPlain) {
            String note = entry.responseBody == null
                    ? host.getString(R.string.inspector_no_body)
                    : entry.classification.label;
            return buildBodyView(entry, entry.responseBody, note, true);
        }
        LinearLayout root = column();
        LinearLayout sourceRow = row();
        sourceRow.setPadding(host.dp(12), host.dp(4), host.dp(12), 0);
        FrameLayout pane = new FrameLayout(host);
        pane.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        final boolean[] plain = {true};
        TextView capturedChip = makeChip("Captured response", false);
        TextView plainChip = makeChip(entry.decryptedBody != null
                ? "Decrypted (site JS)" : "Decoded", true);
        TextView bothChip = makeChip("Side by side", false);
        final boolean[] both = {false};
        Runnable render = () -> {
            styleChip(capturedChip, !plain[0] && !both[0]);
            styleChip(plainChip, plain[0] && !both[0]);
            styleChip(bothChip, both[0]);
            if (both[0]) {
                pane.removeAllViews();
                LinearLayout split = row();
                split.setGravity(Gravity.TOP);
                LinearLayout left = column();
                left.addView(sectionTitle("Encrypted / captured"));
                left.addView(buildBodyView(entry, entry.responseBody,
                        entry.classification.label, true));
                LinearLayout right = column();
                right.addView(sectionTitle(entry.decryptedBody != null
                        ? "Decrypted (site JS)" : "Decoded (inferred)"));
                right.addView(buildBodyView(entry,
                        entry.decryptedBody != null ? entry.decryptedBody
                                : entry.classification.decodedPreview,
                        entry.decryptedVia != null
                                ? "via " + entry.decryptedVia : null, true));
                split.addView(left, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
                View sep = new View(host);
                sep.setBackgroundColor(dividerColor());
                split.addView(sep, new LinearLayout.LayoutParams(
                        host.dp(1), ViewGroup.LayoutParams.MATCH_PARENT));
                split.addView(right, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
                pane.addView(split, matchParams());
                return;
            }
            pane.removeAllViews();
            if (plain[0]) {
                String body = entry.decryptedBody != null
                        ? entry.decryptedBody
                        : entry.classification.decodedPreview;
                String note = (entry.decryptedBody != null
                        ? "Decrypted plaintext produced by site JS"
                        + (entry.decryptedVia != null
                        ? " via " + entry.decryptedVia : "")
                        : "Decoded from Base64/hex (inferred)");
                pane.addView(buildBodyView(entry, body, note, true));
            } else {
                pane.addView(buildBodyView(entry, entry.responseBody,
                        entry.classification.label, true));
            }
        };
        capturedChip.setOnClickListener(v -> {
            plain[0] = false;
            both[0] = false;
            render.run();
        });
        plainChip.setOnClickListener(v -> {
            plain[0] = true;
            both[0] = false;
            render.run();
        });
        bothChip.setOnClickListener(v -> {
            both[0] = true;
            render.run();
        });
        sourceRow.addView(capturedChip);
        sourceRow.addView(plainChip);
        sourceRow.addView(bothChip);
        root.addView(sourceRow);
        root.addView(pane);
        render.run();
        return root;
    }

    /**
     * Body viewer: Raw / Pretty / Tree / Preview modes, text search,
     * copy/format/download/share. JSON parses off the UI thread; text
     * renders in 100 KB chunks with Load more; tree expands lazily.
     */
    private View buildBodyView(InspectorLog.Entry entry, @Nullable String body,
                               String note, boolean withActions) {
        LinearLayout root = column();
        if (note != null && !note.isEmpty()) {
            TextView noteView = smallText(note);
            noteView.setPadding(host.dp(14), host.dp(6), host.dp(14), host.dp(2));
            root.addView(noteView);
        }
        if (body == null || body.isEmpty()) {
            TextView empty = smallText("(empty)");
            empty.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(8));
            root.addView(empty);
            return root;
        }
        LinearLayout modeRow = row();
        modeRow.setPadding(host.dp(12), host.dp(2), host.dp(12), 0);
        FrameLayout pane = new FrameLayout(host);
        pane.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        String[] modes = {"Tree", "Pretty", "Raw", "Preview"};
        final String[] mode = {"Pretty"};
        final String[] query = {""};
        final InspectorLogic.JsonNode[] parsed = {null};
        final boolean[] parseDone = {false};
        List<TextView> modeChips = new ArrayList<>();

        Runnable render = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < modes.length; i++) {
                    styleChip(modeChips.get(i), modes[i].equals(mode[0]));
                }
                pane.removeAllViews();
                if (!parseDone[0]) {
                    TextView loading = smallText("Parsing…");
                    loading.setGravity(Gravity.CENTER);
                    pane.addView(loading, matchParams());
                    return;
                }
                boolean json = parsed[0] != null;
                switch (mode[0]) {
                    case "Tree":
                    case "Preview":
                        if (json) {
                            pane.addView(buildTree(parsed[0],
                                    mode[0].equals("Preview")));
                        } else {
                            pane.addView(chunkedText(body, query[0], false));
                        }
                        break;
                    case "Raw":
                        pane.addView(chunkedText(body, query[0], json));
                        break;
                    default: // Pretty
                        String pretty = json
                                ? InspectorLogic.prettyJson(body) : null;
                        pane.addView(chunkedText(
                                pretty == null ? body : pretty, query[0], json));
                        break;
                }
            }
        };
        for (String m : modes) {
            TextView chip = makeChip(m, m.equals(mode[0]));
            chip.setOnClickListener(v -> {
                mode[0] = m;
                render.run();
            });
            modeChips.add(chip);
            modeRow.addView(chip);
        }
        root.addView(modeRow);

        LinearLayout searchRow = row();
        searchRow.setPadding(host.dp(12), 0, host.dp(12), host.dp(2));
        EditText search = new EditText(host);
        search.setHint(R.string.inspector_search_in_response);
        search.setSingleLine(true);
        search.setTextColor(textColor());
        search.setHintTextColor(mutedColor());
        search.setTextSize(13f);
        search.setBackground(null);
        TextView matches = smallText("");
        search.addTextChangedListener(simpleWatcher(text -> {
            query[0] = text;
            matches.setText(text.isEmpty() ? ""
                    : InspectorLogic.countOccurrences(body, text) + " matches");
            if (mode[0].equals("Raw") || mode[0].equals("Pretty")) {
                render.run();
            }
        }));
        searchRow.addView(search, weightParams(1));
        searchRow.addView(matches);
        root.addView(searchRow);
        root.addView(divider());
        root.addView(pane);

        if (withActions) {
            LinearLayout actions = row();
            actions.setPadding(host.dp(12), host.dp(6), host.dp(12), host.dp(10));
            actions.addView(actionChip("Copy", v -> exporter.copy(body)));
            actions.addView(actionChip("Copy pretty", v -> {
                String pretty = InspectorLogic.prettyJson(body);
                exporter.copy(pretty == null ? body : pretty);
            }));
            actions.addView(actionChip("Download", v -> {
                String pretty = InspectorLogic.prettyJson(body);
                exporter.downloadText(entry, pretty == null ? body : pretty);
            }));
            actions.addView(actionChip("Share", v -> exporter.share(body)));
            root.addView(actions);
        }

        render.run();
        bg.execute(() -> {
            InspectorLogic.JsonNode node = InspectorLogic.tryParseJson(body);
            host.runOnUiThread(() -> {
                parsed[0] = node;
                parseDone[0] = true;
                if (node != null && mode[0].equals("Pretty")) {
                    mode[0] = "Tree";
                }
                render.run();
            });
        });
        return root;
    }

    /** Lazy tree: child-limited containers with show-more rows. */
    private View buildTree(InspectorLogic.JsonNode rootNode, boolean preview) {
        RecyclerView tree = new RecyclerView(host);
        tree.setLayoutManager(new LinearLayoutManager(host));
        Set<String> expanded = new HashSet<>();
        Map<String, Integer> limits = new HashMap<>();
        // Expand root's container children by default (bounded).
        for (InspectorLogic.TreeRow row : InspectorLogic.flattenTree(
                rootNode, expanded, limits, 500)) {
            if (row.depth == 1 && row.node.isContainer() && !row.isShowMore()) {
                expanded.add(row.path);
            }
        }
        TreeAdapter adapter = new TreeAdapter(preview);
        tree.setAdapter(adapter);
        Runnable refresh = () -> adapter.submit(InspectorLogic.flattenTree(
                rootNode, expanded, limits, 2000));
        adapter.onRow = row -> {
            if (row.isShowMore()) {
                int current = limits.getOrDefault(row.showMoreFor,
                        InspectorLogic.DEFAULT_CHILD_LIMIT);
                limits.put(row.showMoreFor, current + 200);
                refresh.run();
            } else if (row.node.isContainer()) {
                if (!expanded.remove(row.path)) {
                    expanded.add(row.path);
                }
                refresh.run();
            } else {
                exporter.copy(row.node.type == InspectorLogic.JsonNode.Type.STRING
                        ? row.node.text : row.node.text);
                Toast.makeText(host, R.string.inspector_copied,
                        Toast.LENGTH_SHORT).show();
            }
        };
        adapter.onLongRow = row -> {
            exporter.copy(row.path);
            Toast.makeText(host, "Path copied: " + row.path,
                    Toast.LENGTH_SHORT).show();
        };
        refresh.run();
        return tree;
    }

    /** Chunked monospace text with syntax/search highlight + Load more. */
    private View chunkedText(String text, String query, boolean json) {
        LinearLayout root = column();
        ScrollView scroll = new ScrollView(host);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        HorizontalScrollView hscroll = new HorizontalScrollView(host);
        hscroll.setHorizontalScrollBarEnabled(false);
        TextView view = monoText("");
        view.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(8));
        view.setTextIsSelectable(true);
        hscroll.addView(view);
        scroll.addView(hscroll);
        root.addView(scroll);
        final int[] shown = {Math.min(text.length(), 100_000)};
        TextView more = makeChip("", false);
        Runnable renderChunk = () -> {
            String part = text.substring(0, shown[0]);
            view.setText(highlight(part, json, query));
            if (shown[0] < text.length()) {
                more.setVisibility(View.VISIBLE);
                more.setText("Load more (" + InspectorLogic.formatSize(shown[0])
                        + " of " + InspectorLogic.formatSize(text.length()) + ")");
            } else {
                more.setVisibility(View.GONE);
            }
        };
        more.setOnClickListener(v -> {
            shown[0] = Math.min(text.length(), shown[0] + 100_000);
            renderChunk.run();
        });
        LinearLayout moreRow = row();
        moreRow.setPadding(host.dp(12), host.dp(4), host.dp(12), host.dp(8));
        moreRow.addView(more);
        root.addView(moreRow);
        renderChunk.run();
        return root;
    }

    // ------------------------------------------------------------ decryption

    /** Response tab: detail of the selected entry, or a picker hint. */
    private View buildResponseSection() {
        if (detailEntry != null) {
            return buildDetail(detailEntry, true);
        }
        InspectorLog.Session session = currentSession();
        for (InspectorLog.Entry e : session.entries) {
            if (e.isApi()) {
                detailEntry = e;
                return buildDetail(e, true);
            }
        }
        LinearLayout root = column();
        TextView empty = UiTokens.emptyState(host,
                "No response selected yet.\nCapture a fetch/XHR request, "
                        + "then tap it in Network.", night());
        root.addView(empty);
        return root;
    }

    /**
     * Source tab: page HTML via the existing page-source fetch, with
     * search, wrap toggle, copy, save and share. Token-bearing URLs in
     * the header line are masked; the source itself is the page's own.
     */
    private View buildSource() {
        LinearLayout root = column();
        LinearLayout bar = row();
        bar.setPadding(host.dp(12), host.dp(4), host.dp(12), host.dp(2));
        EditText search = new EditText(host);
        search.setHint("Search source");
        search.setSingleLine(true);
        search.setTextColor(textColor());
        search.setHintTextColor(mutedColor());
        search.setTextSize(14f);
        search.setBackground(null);
        bar.addView(search, weightParams(1));
        TextView wrapChip = makeChip("Wrap", true);
        bar.addView(wrapChip);
        root.addView(bar);
        LinearLayout actions = row();
        actions.setPadding(host.dp(12), 0, host.dp(12), host.dp(2));
        TextView meta = smallText("Loading source…");
        actions.addView(meta, weightParams(1));
        root.addView(actions);
        root.addView(divider());

        ScrollView vScroll = new ScrollView(host);
        vScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        HorizontalScrollView hScroll = new HorizontalScrollView(host);
        TextView sourceView = new TextView(host);
        sourceView.setTypeface(Typeface.MONOSPACE);
        sourceView.setTextSize(12f);
        sourceView.setTextColor(textColor());
        sourceView.setTextIsSelectable(true);
        sourceView.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(14));
        hScroll.addView(sourceView);
        vScroll.addView(hScroll);
        root.addView(vScroll);

        final boolean[] wrap = {true};
        Runnable applySource = () -> {
            String src = sourceCache == null ? "" : sourceCache;
            String query = search.getText().toString();
            sourceView.setText(highlightHtml(src, query));
            long lines = src.isEmpty() ? 0
                    : src.chars().filter(c -> c == '\n').count() + 1;
            meta.setText(InspectorTools.maskUrlForList(
                    tab == null ? "" : tab.mainPageUrl)
                    + " · " + InspectorLogic.formatSize(src.length())
                    + " · " + lines + " lines"
                    + (query.isEmpty() ? "" : " · "
                    + countOccurrences(src, query) + " matches"));
        };
        wrapChip.setOnClickListener(v -> {
            wrap[0] = !wrap[0];
            styleChip(wrapChip, wrap[0]);
            // Wrap = constrain to viewport width; no-wrap = horizontal scroll.
            sourceView.setLayoutParams(wrap[0]
                    ? new FrameLayout.LayoutParams(
                    host.getResources().getDisplayMetrics().widthPixels,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
                    : new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        });
        search.addTextChangedListener(simpleWatcher(text -> applySource.run()));
        actions.addView(actionChip("Copy", v -> {
            if (sourceCache != null) {
                exporter.copy(sourceCache);
            }
        }));
        actions.addView(actionChip("Save", v -> {
            if (sourceCache != null) {
                exporter.saveText("page-source.html", sourceCache);
            }
        }));
        actions.addView(actionChip("Share", v -> {
            if (sourceCache != null) {
                exporter.shareText(sourceCache);
            }
        }));
        actions.addView(actionChip("Reload", v -> {
            sourceCache = null;
            renderSection();
        }));

        if (sourceCache != null) {
            applySource.run();
        } else {
            host.browserController.pageActions.fetchPageSource(tab, html -> {
                if (!open || section != Section.SOURCE) {
                    return;
                }
                sourceCache = html == null ? "" : html;
                if (sourceCache.isEmpty()) {
                    meta.setText(host.getString(R.string.page_source_unavailable));
                }
                applySource.run();
            });
        }
        return root;
    }

    private static int countOccurrences(String haystack, String needle) {
        if (needle.isEmpty()) {
            return 0;
        }
        String h = haystack.toLowerCase(Locale.ROOT);
        String n = needle.toLowerCase(Locale.ROOT);
        int count = 0;
        int from = 0;
        while ((from = h.indexOf(n, from)) >= 0 && count < 10000) {
            count++;
            from += n.length();
        }
        return count;
    }

    /** Basic HTML tint: tags lime, attributes muted, search highlighted. */
    private CharSequence highlightHtml(String src, String query) {
        if (src.length() > 200_000) {
            return highlight(src, false, query);
        }
        SpannableStringBuilder out = new SpannableStringBuilder(src);
        int tagColor = accent();
        int i = 0;
        int spans = 0;
        while (i < src.length() && spans < 4000) {
            int lt = src.indexOf('<', i);
            if (lt < 0) {
                break;
            }
            int gt = src.indexOf('>', lt);
            if (gt < 0) {
                break;
            }
            out.setSpan(new ForegroundColorSpan(tagColor), lt,
                    Math.min(gt + 1, src.length()),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            spans++;
            i = gt + 1;
        }
        if (query != null && !query.isEmpty()) {
            String haystack = src.toLowerCase(Locale.ROOT);
            String needle = query.toLowerCase(Locale.ROOT);
            int from = 0;
            int found = 0;
            while (found < 500) {
                int at = haystack.indexOf(needle, from);
                if (at < 0) {
                    break;
                }
                out.setSpan(new BackgroundColorSpan(0x66FFEB3B), at,
                        at + needle.length(),
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                from = at + needle.length();
                found++;
            }
        }
        return out;
    }

    /** Media tab: the existing sniffer list, embedded. */
    private View buildMedia() {
        mediaAlive[0] = true;
        View media = host.browserController.mediaSheet.buildMediaView(
                dialog,
                () -> {
                    if (dialog != null) {
                        dialog.dismiss();
                    }
                },
                () -> {
                    if (open && section == Section.MEDIA) {
                        renderSection();
                    }
                },
                mediaAlive);
        if (media != null) {
            return media;
        }
        LinearLayout root = column();
        root.addView(UiTokens.emptyState(host,
                StealthMode.isEnabled()
                        ? host.getString(R.string.stealth_capture_disabled)
                                + "\nDeveloper Tools inspection stays on; only "
                                + "media capture is off."
                        : host.getString(R.string.media_none)
                                + "\nPlay a video on the page; captured HLS/DASH/MP4 "
                                + "and ClearKeys appear here.", night()));
        return root;
    }

    private View buildDecryption() {
        InspectorLog.Session session = currentSession();
        LinearLayout root = column();
        TextView note = smallText("Crypto activity observed in page JS. "
                + "Decrypted = plaintext the site produced; Captured = call "
                + "observed; Inferred = heuristic. Keys/IVs are never read.");
        note.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(6));
        root.addView(note);
        root.addView(divider());
        if (session.crypto.isEmpty()) {
            TextView empty = smallText("No crypto activity captured yet.\n"
                    + "Sites using CryptoJS/WebCrypto/JSON.parse on encrypted "
                    + "payloads will appear here. Worker/WASM/native decrypt "
                    + "is not observable from WebView.");
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(host.dp(24), host.dp(24), host.dp(24), host.dp(24));
            root.addView(empty, weightParams(1));
            return root;
        }
        RecyclerView list = new RecyclerView(host);
        list.setLayoutManager(new LinearLayoutManager(host));
        list.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        CryptoAdapter adapter = new CryptoAdapter(session);
        list.setAdapter(adapter);
        adapter.submit(session.crypto);
        root.addView(list);
        return root;
    }

    // ---------------------------------------------------------- JSON explorer

    private View buildJsonExplorer() {
        InspectorLog.Session session = currentSession();
        List<InspectorLog.Entry> jsonEntries = new ArrayList<>();
        for (InspectorLog.Entry e : session.entries) {
            String body = InspectorTools.bestBody(e);
            if (body != null && (body.trim().startsWith("{")
                    || body.trim().startsWith("["))) {
                jsonEntries.add(e);
            }
        }
        LinearLayout root = column();
        if (jsonEntries.isEmpty()) {
            TextView empty = smallText("No JSON responses captured yet.");
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(host.dp(24), host.dp(24), host.dp(24), host.dp(24));
            root.addView(empty, weightParams(1));
            return root;
        }
        final InspectorLog.Entry[] selected = {jsonEntries.get(0)};
        LinearLayout picker = row();
        picker.setPadding(host.dp(12), host.dp(4), host.dp(12), 0);
        FrameLayout pane = new FrameLayout(host);
        pane.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        List<TextView> pickerChips = new ArrayList<>();
        Runnable renderPane = () -> {
            for (int i = 0; i < pickerChips.size(); i++) {
                styleChip(pickerChips.get(i),
                        jsonEntries.get(i).seq == selected[0].seq);
            }
            pane.removeAllViews();
            pane.addView(buildExplorerPane(selected[0]));
        };
        for (InspectorLog.Entry e : jsonEntries) {
            String label = e.method + " " + InspectorTools.pathOf(e.url);
            if (label.length() > 42) {
                label = label.substring(0, 42) + "…";
            }
            TextView chip = makeChip(label, e.seq == selected[0].seq);
            chip.setOnClickListener(v -> {
                selected[0] = e;
                renderPane.run();
            });
            pickerChips.add(chip);
            picker.addView(chip);
        }
        HorizontalScrollView pickerScroll = new HorizontalScrollView(host);
        pickerScroll.setHorizontalScrollBarEnabled(false);
        pickerScroll.addView(picker);
        root.addView(pickerScroll);
        root.addView(divider());
        root.addView(pane);
        renderPane.run();
        return root;
    }

    private View buildExplorerPane(InspectorLog.Entry entry) {
        String body = InspectorTools.bestBody(entry);
        LinearLayout root = column();
        TextView note = smallText((entry.decryptedBody != null
                ? "Decrypted JSON (site JS)" : "Captured JSON") + " · "
                + InspectorLogic.formatSize(body == null ? 0 : body.length()));
        note.setPadding(host.dp(14), host.dp(6), host.dp(14), host.dp(2));
        root.addView(note);

        LinearLayout pathRow = row();
        pathRow.setPadding(host.dp(12), host.dp(2), host.dp(12), host.dp(2));
        EditText pathInput = new EditText(host);
        pathInput.setHint("JSONPath  $.data.items[0]  $..id  $.a[*]  [?(@.x>1)]");
        pathInput.setSingleLine(true);
        pathInput.setTextColor(textColor());
        pathInput.setHintTextColor(mutedColor());
        pathInput.setTextSize(13f);
        pathInput.setTypeface(Typeface.MONOSPACE);
        pathInput.setBackground(null);
        pathRow.addView(pathInput, weightParams(1));
        TextView runBtn = makeChip("Run", true);
        pathRow.addView(runBtn);
        root.addView(pathRow);

        FrameLayout pane = new FrameLayout(host);
        pane.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(pane);
        pane.addView(buildBodyView(entry, body, null, true));

        runBtn.setOnClickListener(v -> {
            String expr = pathInput.getText().toString().trim();
            if (expr.isEmpty()) {
                pane.removeAllViews();
                pane.addView(buildBodyView(entry, body, null, true));
                return;
            }
            bg.execute(() -> {
                InspectorLogic.JsonNode node =
                        InspectorLogic.tryParseJson(body == null ? "" : body);
                List<InspectorTools.PathMatch> matches = node == null
                        ? null : InspectorTools.jsonPath(node, expr);
                host.runOnUiThread(() -> {
                    pane.removeAllViews();
                    pane.addView(buildPathResults(expr, matches));
                });
            });
        });
        return root;
    }

    private View buildPathResults(String expr,
                                  @Nullable List<InspectorTools.PathMatch> matches) {
        LinearLayout root = column();
        if (matches == null) {
            TextView err = smallText("Invalid JSONPath or body is not JSON: " + expr);
            err.setPadding(host.dp(14), host.dp(10), host.dp(14), host.dp(10));
            root.addView(err);
            return root;
        }
        TextView head = smallText(matches.size() + " match(es) for " + expr
                + " · tap a row to copy its value");
        head.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(4));
        root.addView(head);
        ScrollView scroll = new ScrollView(host);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout rows = column();
        for (InspectorTools.PathMatch match : matches) {
            TextView rowView = monoText(match.path + "  =  "
                    + match.valueSummary());
            rowView.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(8));
            rowView.setBackgroundResource(
                    android.R.drawable.list_selector_background);
            rowView.setOnClickListener(v -> {
                exporter.copy(match.copyValue());
                Toast.makeText(host, R.string.inspector_copied,
                        Toast.LENGTH_SHORT).show();
            });
            rows.addView(rowView);
            rows.addView(divider());
        }
        scroll.addView(rows);
        root.addView(scroll);
        return root;
    }

    // --------------------------------------------------------------- history

    private View buildHistory() {
        List<InspectorLog.Session> sessions = tab.inspector.sessions();
        LinearLayout root = column();
        TextView note = smallText("Capture sessions per page load, memory "
                + "only (max " + InspectorLog.MAX_SESSIONS
                + " past sessions). Cleared when the tab closes; private "
                + "tabs never write to disk.");
        note.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(6));
        root.addView(note);
        root.addView(divider());
        ScrollView scroll = new ScrollView(host);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout rows = column();
        for (InspectorLog.Session session : sessions) {
            LinearLayout rowView = column();
            rowView.setPadding(host.dp(14), host.dp(10), host.dp(14), host.dp(10));
            TextView title = new TextView(host);
            title.setText((session.current ? "Current session" : "Session")
                    + " · " + timeText(session.startedAt));
            title.setTextColor(textColor());
            title.setTextSize(14f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            rowView.addView(title);
            rowView.addView(smallText(
                    InspectorTools.maskUrlForList(session.pageUrl.isEmpty()
                            ? "(no page)" : session.pageUrl)
                            + "\n" + session.entries.size() + " requests · "
                            + session.crypto.size() + " crypto events · "
                            + InspectorLogic.formatSize(session.storedChars())));
            LinearLayout actions = row();
            actions.setPadding(0, host.dp(6), 0, 0);
            actions.addView(actionChip("View", v -> {
                viewingSessionId = session.current ? -1 : session.id;
                section = Section.NETWORK;
                styleSectionChips();
                renderSection();
            }));
            actions.addView(actionChip("Export HAR", v -> exporter.exportHar(session)));
            actions.addView(actionChip("Clear", v -> {
                tab.inspector.clearSession(session.id);
                if (viewingSessionId == session.id) {
                    viewingSessionId = -1;
                }
                renderSection();
            }));
            rowView.addView(actions);
            rows.addView(rowView);
            rows.addView(divider());
        }
        LinearLayout footer = row();
        footer.setPadding(host.dp(12), host.dp(10), host.dp(12), host.dp(12));
        footer.addView(actionChip("Clear history", v -> {
            tab.inspector.clearHistory();
            viewingSessionId = -1;
            renderSection();
        }));
        rows.addView(footer);
        scroll.addView(rows);
        root.addView(scroll);
        return root;
    }

    // --------------------------------------------------------------- compare

    private void showCompare(InspectorLog.Entry a, InspectorLog.Entry b) {
        content.removeAllViews();
        LinearLayout root = column();
        LinearLayout titleRow = row();
        titleRow.setPadding(host.dp(6), host.dp(4), host.dp(12), host.dp(2));
        TextView back = textButton("‹ Back");
        back.setOnClickListener(v -> renderSection());
        titleRow.addView(back);
        TextView title = new TextView(host);
        title.setText("Compare responses");
        title.setTextColor(textColor());
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, weightParams(1));
        root.addView(titleRow);
        FrameLayout pane = new FrameLayout(host);
        pane.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        TextView loading = smallText("Comparing…");
        loading.setGravity(Gravity.CENTER);
        pane.addView(loading, matchParams());
        root.addView(pane);
        content.addView(root);
        bg.execute(() -> {
            InspectorTools.Diff diff = InspectorTools.compare(a, b);
            host.runOnUiThread(() -> {
                pane.removeAllViews();
                pane.addView(scrollText(diffView(a, b, diff)));
            });
        });
    }

    private View diffView(InspectorLog.Entry a, InspectorLog.Entry b,
                          InspectorTools.Diff diff) {
        LinearLayout root = column();
        root.setPadding(host.dp(14), host.dp(8), host.dp(14), host.dp(14));
        root.addView(monoText("A  " + a.method + " " + a.url
                + "\nB  " + b.method + " " + b.url));
        for (String line : diff.summary) {
            root.addView(smallText(line));
        }
        root.addView(smallText(diff.json
                ? "JSON key diff (decrypted body used when captured)"
                : "Text line diff"));
        root.addView(sectionTitle("Added in B (" + diff.added.size() + ")"));
        root.addView(monoText(joinOrNone(diff.added, "+ ")));
        root.addView(sectionTitle("Removed from A (" + diff.removed.size() + ")"));
        root.addView(monoText(joinOrNone(diff.removed, "- ")));
        if (diff.json) {
            root.addView(sectionTitle("Changed (" + diff.changed.size() + ")"));
            root.addView(monoText(joinOrNone(diff.changed, "~ ")));
        }
        return root;
    }

    private String joinOrNone(List<String> lines, String prefix) {
        if (lines.isEmpty()) {
            return "(none)";
        }
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            out.append(prefix).append(line).append('\n');
        }
        return out.toString().trim();
    }

    // ------------------------------------------------------------ export/save






    // ------------------------------------------------------------ UI helpers

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(host);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setLayoutParams(matchParams());
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(host);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        layout.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return layout;
    }

    private FrameLayout.LayoutParams matchParams() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private LinearLayout.LayoutParams weightParams(float weight) {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    }

    private View divider() {
        return UiTokens.divider(host, night());
    }

    private TextView smallText(String text) {
        return UiTokens.smallText(host, text, night());
    }

    private TextView monoText(String text) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextColor(textColor());
        view.setTextSize(12f);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        return view;
    }

    private TextView sectionTitle(String text) {
        return UiTokens.sectionTitle(host, text, night());
    }

    private TextView textButton(String text) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextColor(accent());
        view.setTextSize(14f);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(host.dp(44));
        view.setPadding(host.dp(10), 0, host.dp(10), 0);
        view.setBackgroundResource(
                android.R.drawable.list_selector_background);
        return view;
    }

    private View banner(String text, String action, View.OnClickListener click) {
        LinearLayout row = row();
        row.setPadding(host.dp(14), host.dp(6), host.dp(8), host.dp(6));
        TextView label = smallText(text);
        row.addView(label, weightParams(1));
        TextView btn = textButton(action);
        btn.setOnClickListener(click);
        row.addView(btn);
        LinearLayout wrap = column();
        wrap.addView(row);
        wrap.addView(divider());
        return wrap;
    }

    private View scrollText(View inner) {
        ScrollView scroll = new ScrollView(host);
        scroll.setLayoutParams(matchParams());
        scroll.addView(inner);
        return scroll;
    }

    private TextView makeChip(String label, boolean selected) {
        TextView chip = UiTokens.chip(host, label, selected, night());
        UiTokens.styleChipAccent(chip, selected, night(), accent());
        return chip;
    }

    private TextView actionChip(String label, View.OnClickListener click) {
        TextView chip = makeChip(label, false);
        chip.setOnClickListener(click);
        return chip;
    }

    private void styleChip(TextView chip, boolean selected) {
        UiTokens.styleChipAccent(chip, selected, night(), accent());
    }

    private void badgeColors(TextView view, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(host.dp(10));
        bg.setColor((color & 0x00FFFFFF) | 0x26000000);
        view.setBackground(bg);
        view.setTextColor(color);
    }

    private int statusColor(InspectorLog.Entry entry) {
        if (entry.error != null || entry.status == 0) {
            return night() ? 0xFFFF8A80 : 0xFFC62828;
        }
        if (entry.status >= 200 && entry.status < 300) {
            return night() ? 0xFF81C784 : 0xFF2E7D32;
        }
        if (entry.status >= 400) {
            return night() ? 0xFFFF8A80 : 0xFFC62828;
        }
        if (entry.status >= 300) {
            return night() ? 0xFFFFCC80 : 0xFFEF6C00;
        }
        return mutedColor();
    }

    private int badgeColor(String badge) {
        switch (badge) {
            case "Encrypted":
                return night() ? 0xFFFF8A80 : 0xFFC62828;
            case "Decrypted":
            case "Decoded":
                return night() ? 0xFF81C784 : 0xFF2E7D32;
            case "JSON":
                return accent();
            case "Base64":
            case "Hex":
            case "HTML":
            case "XML":
                return night() ? 0xFFFFCC80 : 0xFFEF6C00;
            default:
                return mutedColor();
        }
    }

    private final SimpleDateFormat timeFormat =
            new SimpleDateFormat("hh:mm:ss a", Locale.US);

    private String timeText(long millis) {
        return timeFormat.format(new Date(millis));
    }

    /** JSON syntax colors + search-match background (bounded spans). */
    private CharSequence highlight(String text, boolean json, String query) {
        if (text.length() > 200_000) {
            return text;
        }
        SpannableStringBuilder out = new SpannableStringBuilder(text);
        if (json) {
            int keyColor = accent();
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
                    boolean isKey = look < text.length()
                            && text.charAt(look) == ':';
                    out.setSpan(new ForegroundColorSpan(
                                    isKey ? keyColor : stringColor),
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
                } else if (text.startsWith("true", i)
                        || text.startsWith("false", i)
                        || text.startsWith("null", i)) {
                    int len = text.startsWith("false", i) ? 5 : 4;
                    out.setSpan(new ForegroundColorSpan(literalColor), i,
                            i + len, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i += len;
                } else {
                    i++;
                }
            }
        }
        if (query != null && !query.isEmpty()) {
            String haystack = text.toLowerCase(Locale.ROOT);
            String needle = query.toLowerCase(Locale.ROOT);
            int from = 0;
            int spans = 0;
            while (spans < 500) {
                int found = haystack.indexOf(needle, from);
                if (found < 0) {
                    break;
                }
                out.setSpan(new BackgroundColorSpan(0x66FFEB3B),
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

    private TextWatcher simpleWatcher(TextCallback callback) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                callback.onText(s == null ? "" : s.toString());
            }
        };
    }

    // -------------------------------------------------------------- adapters

    private final class EntryAdapter
            extends RecyclerView.Adapter<EntryAdapter.Holder> {
        private final long windowStart;
        private final long windowEnd;
        private List<InspectorLog.Entry> items = new ArrayList<>();

        EntryAdapter(long windowStart, long windowEnd) {
            this.windowStart = windowStart;
            this.windowEnd = windowEnd;
            setHasStableIds(true);
        }

        void submit(List<InspectorLog.Entry> next) {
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
            int color = statusColor(entry);
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(color);
            holder.dot.setBackground(dot);
            holder.status.setText(entry.status > 0
                    ? String.valueOf(entry.status)
                    : entry.status == 0 ? "ERR" : "—");
            holder.status.setTextColor(color);
            holder.method.setText(entry.method);
            holder.path.setText(InspectorTools.pathOf(entry.url));
            holder.badge.setText(entry.badge());
            badgeColors(holder.badge, badgeColor(entry.badge()));
            long size = InspectorTools.sizeOf(entry);
            boolean sizeKnown = entry.responseSize >= 0
                    || entry.responseBody != null;
            holder.meta.setText(entry.captureLabel() + " · "
                    + InspectorTools.hostOf(entry.url)
                    + " · " + timeText(entry.timeMillis)
                    + " · " + (sizeKnown ? InspectorLogic.formatSize(size) : "—")
                    + " · " + InspectorTools.formatDuration(entry.durationMs)
                    + (entry.error != null ? " · " + entry.error : ""));
            boolean isCompareA = compareA != null && compareA.seq == entry.seq;
            holder.compareMark.setVisibility(isCompareA
                    ? View.VISIBLE : View.GONE);
            holder.compareMark.setText("A");
            float[] f = InspectorTools.timelineFractions(entry.timeMillis,
                    entry.durationMs, windowStart, windowEnd);
            holder.spacer.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, f[0]));
            holder.bar.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, f[1]));
            holder.bar.setBackgroundColor(color);
            holder.rest.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.max(0f, 1f - f[0] - f[1])));
            holder.itemView.setOnClickListener(v -> onEntryTap(entry));
            holder.itemView.setOnLongClickListener(v -> {
                onEntryLongPress(entry);
                return true;
            });
        }

        @Override public int getItemCount() {
            return items.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final TextView dot;
            final TextView status;
            final TextView method;
            final TextView path;
            final TextView badge;
            final TextView meta;
            final TextView compareMark;
            final View spacer;
            final View bar;
            final View rest;

            Holder(@NonNull View view) {
                super(view);
                dot = view.findViewById(R.id.inspectorStatusDot);
                status = view.findViewById(R.id.inspectorStatus);
                method = view.findViewById(R.id.inspectorMethod);
                path = view.findViewById(R.id.inspectorPath);
                badge = view.findViewById(R.id.inspectorBadge);
                meta = view.findViewById(R.id.inspectorMeta);
                compareMark = view.findViewById(R.id.inspectorCompareMark);
                spacer = view.findViewById(R.id.inspectorTimelineSpacer);
                bar = view.findViewById(R.id.inspectorTimelineBar);
                rest = view.findViewById(R.id.inspectorTimelineRest);
            }
        }
    }

    private final class CryptoAdapter
            extends RecyclerView.Adapter<CryptoAdapter.Holder> {
        private final InspectorLog.Session session;
        private List<InspectorLog.CryptoEvent> items = new ArrayList<>();

        CryptoAdapter(InspectorLog.Session session) {
            this.session = session;
            setHasStableIds(true);
        }

        void submit(List<InspectorLog.CryptoEvent> next) {
            items = new ArrayList<>(next);
            notifyDataSetChanged();
        }

        @Override public long getItemId(int position) {
            return items.get(position).seq;
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout view = column();
            view.setPadding(host.dp(14), host.dp(9), host.dp(14), host.dp(9));
            view.setBackgroundResource(
                    android.R.drawable.list_selector_background);
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            return new Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            InspectorLog.CryptoEvent event = items.get(position);
            holder.root.removeAllViews();
            LinearLayout head = row();
            TextView label = makeChip(event.label, false);
            int color = "Decrypted".equals(event.label)
                    ? (night() ? 0xFF81C784 : 0xFF2E7D32)
                    : "Inferred".equals(event.label)
                    ? (night() ? 0xFFFFCC80 : 0xFFEF6C00) : accent();
            badgeColors(label, color);
            label.setMinHeight(host.dp(24));
            head.addView(label);
            TextView op = new TextView(host);
            op.setText(event.operation);
            op.setTextColor(textColor());
            op.setTextSize(13f);
            op.setTypeface(Typeface.DEFAULT_BOLD);
            head.addView(op, weightParams(1));
            head.addView(smallText(timeText(event.timeMillis)));
            holder.root.addView(head);
            StringBuilder detail = new StringBuilder();
            if (event.detail != null && !event.detail.isEmpty()) {
                detail.append(event.detail);
            }
            if (event.inputLength >= 0) {
                detail.append(detail.length() > 0 ? " · " : "")
                        .append("in ").append(InspectorLogic.formatSize(
                                event.inputLength));
            }
            if (event.outputLength >= 0) {
                detail.append(detail.length() > 0 ? " · " : "")
                        .append("out ").append(InspectorLogic.formatSize(
                                event.outputLength));
            }
            if (event.frameOrigin != null) {
                detail.append(detail.length() > 0 ? " · " : "")
                        .append(event.topFrame ? "top frame · " : "iframe · ")
                        .append(event.frameOrigin);
            }
            if (detail.length() > 0) {
                holder.root.addView(smallText(detail.toString()));
            }
            if (event.preview != null && !event.preview.isEmpty()) {
                String preview = event.preview.length() > 400
                        ? event.preview.substring(0, 400) + "…"
                        : event.preview;
                TextView previewView = monoText(preview);
                previewView.setPadding(0, host.dp(4), 0, 0);
                holder.root.addView(previewView);
            }
            holder.root.setOnClickListener(v -> {
                if (event.entrySeq >= 0) {
                    for (InspectorLog.Entry e : session.entries) {
                        if (e.seq == event.entrySeq) {
                            detailEntry = e;
                            section = Section.RESPONSE;
                            styleSectionChips();
                            renderSection();
                            return;
                        }
                    }
                }
                if (event.preview != null) {
                    exporter.copy(event.preview);
                }
            });
        }

        @Override public int getItemCount() {
            return items.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final LinearLayout root;

            Holder(@NonNull LinearLayout view) {
                super(view);
                root = view;
            }
        }
    }

    private interface RowAction {
        void onRow(InspectorLogic.TreeRow row);
    }

    private final class TreeAdapter
            extends RecyclerView.Adapter<TreeAdapter.Holder> {
        private final boolean preview;
        private List<InspectorLogic.TreeRow> rows = new ArrayList<>();
        RowAction onRow;
        RowAction onLongRow;

        TreeAdapter(boolean preview) {
            this.preview = preview;
        }

        void submit(List<InspectorLogic.TreeRow> next) {
            rows = next;
            notifyDataSetChanged();
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView view = new TextView(host);
            view.setTypeface(Typeface.MONOSPACE);
            view.setTextSize(12f);
            view.setMinHeight(host.dp(38));
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(host.dp(14), host.dp(3), host.dp(14), host.dp(3));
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
            if (row.isShowMore()) {
                holder.text.setText(indent + "… show " + row.hiddenCount
                        + " more");
                holder.text.setTextColor(accent());
            } else {
                String marker = row.node.isContainer()
                        ? (row.expanded ? "▾ " : "▸ ") : "  ";
                String keyPart = row.key.isEmpty() ? "" : row.key + ": ";
                String summary = row.summary();
                if (summary.length() > 300) {
                    summary = summary.substring(0, 300) + "…";
                }
                holder.text.setText(indent.toString() + marker + keyPart
                        + summary);
                holder.text.setTextColor(textColor());
            }
            holder.itemView.setOnClickListener(v -> {
                if (onRow != null) {
                    onRow.onRow(row);
                }
            });
            holder.itemView.setOnLongClickListener(v -> {
                if (onLongRow != null) {
                    onLongRow.onRow(row);
                    return true;
                }
                return false;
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
