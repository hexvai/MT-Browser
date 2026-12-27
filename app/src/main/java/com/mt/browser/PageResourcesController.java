package com.mt.browser;

import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 1DM-style "Page resources" screen for the current tab: every recorded
 * request (newest first) with time, type and Allowed/Blocked status,
 * search, type filter, copy-all, per-item actions, and floating
 * ad-blocker-settings / reload buttons. Data comes from the tab's
 * memory-only {@link PageResourceLog}; the list refreshes in 300ms
 * batches with DiffUtil so a busy page does not jank the screen.
 */
final class PageResourcesController {

    private final MainActivity host;
    private final BrowserController browser;

    PageResourcesController(@NonNull MainActivity host,
                            @NonNull BrowserController browser) {
        this.host = host;
        this.browser = browser;
    }

    void show() {
        Tab tab = host.getActiveTab();
        if (tab == null) {
            return;
        }
        Dialog dialog = new Dialog(host,
                com.google.android.material.R.style.ThemeOverlay_Material3_BottomSheetDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View content = LayoutInflater.from(host)
                .inflate(R.layout.dialog_page_resources, null);
        dialog.setContentView(content);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawableResource(android.R.color.transparent);
        }

        TextView pageUrl = content.findViewById(R.id.resourcesPageUrl);
        pageUrl.setText(tab.url == null ? "" : tab.url);
        RecyclerView list = content.findViewById(R.id.resourcesList);
        TextView empty = content.findViewById(R.id.resourcesEmpty);
        EditText search = content.findViewById(R.id.resourcesSearch);
        list.setLayoutManager(new LinearLayoutManager(host));
        ResourceAdapter adapter = new ResourceAdapter(tab, dialog);
        list.setAdapter(adapter);

        final PageResourceLog.Type[] typeFilter = {null};
        final String[] query = {""};
        Runnable refresh = () -> {
            List<PageResourceLog.Entry> visible = PageResourceLog.filter(
                    tab.resources.snapshot(), query[0], typeFilter[0]);
            adapter.submit(visible);
            empty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
            pageUrl.setText(tab.url == null ? "" : tab.url);
        };

        content.findViewById(R.id.resourcesBack)
                .setOnClickListener(v -> dialog.dismiss());
        content.findViewById(R.id.resourcesSearchBtn).setOnClickListener(v -> {
            boolean show = search.getVisibility() != View.VISIBLE;
            search.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                search.requestFocus();
            } else {
                search.setText("");
            }
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                query[0] = s == null ? "" : s.toString();
                refresh.run();
            }
        });
        content.findViewById(R.id.resourcesFilterBtn).setOnClickListener(v -> {
            PageResourceLog.Type[] types = PageResourceLog.Type.values();
            String[] labels = new String[types.length + 1];
            labels[0] = host.getString(R.string.resource_type_all);
            for (int i = 0; i < types.length; i++) {
                labels[i + 1] = typeLabel(types[i]);
            }
            int checked = typeFilter[0] == null ? 0 : typeFilter[0].ordinal() + 1;
            new MaterialAlertDialogBuilder(host)
                    .setTitle(R.string.page_resources_filter)
                    .setSingleChoiceItems(labels, checked, (d, which) -> {
                        typeFilter[0] = which == 0 ? null : types[which - 1];
                        refresh.run();
                        d.dismiss();
                    })
                    .show();
        });
        content.findViewById(R.id.resourcesCopyAllBtn).setOnClickListener(v -> {
            List<PageResourceLog.Entry> visible = PageResourceLog.filter(
                    tab.resources.snapshot(), query[0], typeFilter[0]);
            StringBuilder out = new StringBuilder();
            int count = 0;
            for (PageResourceLog.Entry entry : visible) {
                if (entry.isCosmetic()) {
                    for (String selector : entry.cosmeticSelectors) {
                        out.append(selector).append('\n');
                        count++;
                    }
                } else {
                    out.append(entry.url).append('\n');
                    count++;
                }
            }
            if (count > 0) {
                host.copyToClipboard(out.toString().trim());
                Toast.makeText(host, host.getString(
                        R.string.page_resources_copied, count), Toast.LENGTH_SHORT).show();
            }
        });
        content.findViewById(R.id.resourcesAdblockFab).setOnClickListener(v -> {
            dialog.dismiss();
            host.browserSettings.showFilterListsDialog();
        });
        content.findViewById(R.id.resourcesReloadFab).setOnClickListener(v -> {
            if (tab.webView != null) {
                tab.webView.reload();
            }
        });

        refresh.run();
        dialog.show();

        // Batched live updates while open: new requests prepend via diff,
        // never a full rebind.
        Handler handler = new Handler(Looper.getMainLooper());
        final boolean[] open = {true};
        dialog.setOnDismissListener(d -> open[0] = false);
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (!open[0] || !dialog.isShowing()) {
                    return;
                }
                refresh.run();
                handler.postDelayed(this, 300L);
            }
        };
        handler.postDelayed(poll, 300L);
    }

    @NonNull
    private String typeLabel(@NonNull PageResourceLog.Type type) {
        switch (type) {
            case DOCUMENT: return host.getString(R.string.resource_type_document);
            case JS: return host.getString(R.string.resource_type_js);
            case CSS: return host.getString(R.string.resource_type_css);
            case IMAGE: return host.getString(R.string.resource_type_image);
            case FONT: return host.getString(R.string.resource_type_font);
            case AJAX: return host.getString(R.string.resource_type_ajax);
            case MEDIA: return host.getString(R.string.resource_type_media);
            case COSMETIC: return host.getString(R.string.resource_type_cosmetic);
            default: return host.getString(R.string.resource_type_other);
        }
    }

    // ------------------------------------------------------------ actions

    private void showItemMenu(@NonNull View anchor, @NonNull Tab tab,
                              @NonNull PageResourceLog.Entry entry,
                              @NonNull Dialog dialog) {
        PopupMenu menu = new PopupMenu(host, anchor);
        if (entry.isCosmetic()) {
            menu.getMenu().add(0, 1, 0, R.string.resource_copy_selectors);
        } else {
            menu.getMenu().add(0, 1, 0, R.string.resource_copy_url);
            menu.getMenu().add(0, 2, 0, R.string.resource_open_new_tab);
            menu.getMenu().add(0, 3, 0, R.string.resource_download);
            if (entry.type() == PageResourceLog.Type.MEDIA) {
                menu.getMenu().add(0, 4, 0, R.string.play);
            }
            String itemHost = host.extractDomain(entry.url);
            if (itemHost != null && !itemHost.isEmpty()) {
                menu.getMenu().add(0, 5, 0, entry.blocked
                        ? R.string.resource_unblock_host
                        : R.string.resource_block_host);
            }
        }
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    host.copyToClipboard(entry.isCosmetic()
                            ? String.join("\n", entry.cosmeticSelectors)
                            : entry.url);
                    return true;
                case 2: {
                    Tab opened = host.tabManager.addTab(entry.url, true, tab.incognito);
                    if (opened == null) {
                        Toast.makeText(host, R.string.tab_limit,
                                Toast.LENGTH_SHORT).show();
                    } else {
                        dialog.dismiss();
                    }
                    return true;
                }
                case 3:
                    browser.mediaSheet.startMediaDownload(
                            mediaItemFor(tab, entry), null);
                    return true;
                case 4:
                    browser.mediaSheet.playMedia(mediaItemFor(tab, entry), dialog);
                    return true;
                case 5:
                    confirmBlockToggle(tab, entry);
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    @NonNull
    private MediaItem mediaItemFor(@NonNull Tab tab,
                                   @NonNull PageResourceLog.Entry entry) {
        String lower = entry.url.toLowerCase(Locale.ROOT);
        String type = lower.contains(".mpd") ? MediaItem.TYPE_DASH
                : lower.contains(".m3u8") ? MediaItem.TYPE_HLS : MediaItem.TYPE_MP4;
        Map<String, String> headers = new HashMap<>();
        if (tab.url != null && !tab.url.isEmpty()) {
            headers.put("Referer", tab.url);
        }
        if (tab.webView != null) {
            headers.put("User-Agent",
                    tab.webView.getSettings().getUserAgentString());
        }
        return new MediaItem(entry.url, type, entry.url, headers);
    }

    /**
     * Block = custom host rule (||host^) after removing any allow
     * exception; Unblock = remove the custom rule when that is what
     * blocked it, otherwise an allow exception (@@||host^). Both go
     * through the existing AdBlocker stores and rebuild, so subsequent
     * loads are affected; the user is offered a reload.
     */
    private void confirmBlockToggle(@NonNull Tab tab,
                                    @NonNull PageResourceLog.Entry entry) {
        String itemHost = host.extractDomain(entry.url);
        if (itemHost == null || itemHost.isEmpty() || host.adBlocker == null) {
            return;
        }
        boolean block = !entry.blocked;
        new MaterialAlertDialogBuilder(host)
                .setTitle(itemHost)
                .setMessage(host.getString(block
                        ? R.string.resource_block_question
                        : R.string.resource_unblock_question, itemHost)
                        + "\n\n" + host.getString(R.string.resource_reload_prompt))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    if (block) {
                        host.adBlocker.removeAllowedHost(itemHost);
                        host.adBlocker.addCustomHost(itemHost);
                    } else if (host.adBlocker.getCustomHosts().contains(itemHost)) {
                        host.adBlocker.removeCustomHost(itemHost);
                    } else {
                        host.adBlocker.allowHost(itemHost);
                    }
                    // Give the background rebuild a moment before reloading.
                    if (tab.webView != null) {
                        tab.webView.postDelayed(() -> {
                            if (tab.webView != null) {
                                tab.webView.reload();
                            }
                        }, 1200);
                    }
                })
                .show();
    }

    // ------------------------------------------------------------ adapter

    private final class ResourceAdapter
            extends RecyclerView.Adapter<ResourceAdapter.Holder> {
        private final Tab tab;
        private final Dialog dialog;
        private final SimpleDateFormat timeFormat =
                new SimpleDateFormat("hh:mm:ss a", Locale.US);
        private final Set<Long> expandedCosmetic = new HashSet<>();
        private List<PageResourceLog.Entry> items = new ArrayList<>();

        ResourceAdapter(@NonNull Tab tab, @NonNull Dialog dialog) {
            this.tab = tab;
            this.dialog = dialog;
            setHasStableIds(true);
        }

        void submit(@NonNull List<PageResourceLog.Entry> next) {
            List<PageResourceLog.Entry> old = items;
            DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override public int getOldListSize() { return old.size(); }
                @Override public int getNewListSize() { return next.size(); }
                @Override public boolean areItemsTheSame(int o, int n) {
                    return old.get(o).seq == next.get(n).seq;
                }
                @Override public boolean areContentsTheSame(int o, int n) {
                    PageResourceLog.Entry a = old.get(o);
                    PageResourceLog.Entry b = next.get(n);
                    return a.blocked == b.blocked && a.ajax == b.ajax
                            && a.cosmeticCount == b.cosmeticCount;
                }
            });
            items = new ArrayList<>(next);
            diff.dispatchUpdatesTo(this);
        }

        @Override
        public long getItemId(int position) {
            return items.get(position).seq;
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(host)
                    .inflate(R.layout.item_page_resource, parent, false);
            return new Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            PageResourceLog.Entry entry = items.get(position);
            holder.time.setText(timeFormat.format(new Date(entry.timeMillis)));
            boolean night = host.browserSettings.isNightModeActive();
            holder.type.setText(typeLabel(entry.type()));
            chip(holder.type, night ? 0xFFB9B9FF : 0xFF5B5BD6);
            boolean blocked = entry.status() == PageResourceLog.Status.BLOCKED;
            holder.status.setText(blocked
                    ? R.string.resource_blocked : R.string.resource_allowed);
            chip(holder.status, blocked
                    ? (night ? 0xFFFF8A80 : 0xFFC62828)
                    : (night ? 0xFF81C784 : 0xFF2E7D32));
            if (entry.isCosmetic()) {
                holder.url.setText(host.getString(
                        R.string.resource_cosmetic_count, entry.cosmeticCount));
                boolean expanded = expandedCosmetic.contains(entry.seq);
                if (expanded) {
                    StringBuilder detail = new StringBuilder(
                            String.join("\n", entry.cosmeticSelectors));
                    int hidden = entry.cosmeticCount - entry.cosmeticSelectors.size();
                    if (hidden > 0) {
                        detail.append('\n').append(host.getString(
                                R.string.resource_cosmetic_more, hidden));
                    }
                    holder.detail.setText(detail.toString());
                    holder.detail.setVisibility(View.VISIBLE);
                } else {
                    holder.detail.setVisibility(View.GONE);
                }
                holder.itemView.setOnClickListener(v -> {
                    if (!expandedCosmetic.remove(entry.seq)) {
                        expandedCosmetic.add(entry.seq);
                    }
                    notifyItemChanged(holder.getBindingAdapterPosition());
                });
            } else {
                holder.url.setText(entry.url);
                holder.detail.setVisibility(View.GONE);
                holder.itemView.setOnClickListener(null);
            }
            holder.menu.setOnClickListener(
                    v -> showItemMenu(v, tab, entry, dialog));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        private void chip(@NonNull TextView view, int color) {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(host.dp(12));
            bg.setColor((color & 0x00FFFFFF) | 0x26000000);
            view.setBackground(bg);
            view.setTextColor(color);
        }

        final class Holder extends RecyclerView.ViewHolder {
            final TextView time;
            final TextView type;
            final TextView status;
            final TextView url;
            final TextView detail;
            final ImageButton menu;

            Holder(@NonNull View view) {
                super(view);
                time = view.findViewById(R.id.resourceTime);
                type = view.findViewById(R.id.resourceType);
                status = view.findViewById(R.id.resourceStatus);
                url = view.findViewById(R.id.resourceUrl);
                detail = view.findViewById(R.id.resourceCosmeticDetail);
                menu = view.findViewById(R.id.resourceMenuBtn);
            }
        }
    }
}
