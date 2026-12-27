package com.mt.browser;

import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.util.ArrayList;
import java.util.List;

/**
 * Home speed dial: drag to rearrange, drag onto a tile (dwell) to group into
 * a folder, folder sheet with its own drag reorder. Long-press without
 * dragging opens options. The "+" tile is always last and never draggable.
 */
final class SpeedDialController {

    private final MainActivity host;
    private final BrowserController browser;
    private ItemTouchHelper homeHelper;
    private SpeedDialAdapter homeAdapter;

    SpeedDialController(@NonNull MainActivity host, @NonNull BrowserController browser) {
        this.host = host;
        this.browser = browser;
    }

    static final class Entry {
        final BookmarkStore.Bookmark bookmark;
        final BookmarkStore.Folder folder;
        final boolean add;

        private Entry(BookmarkStore.Bookmark bookmark, BookmarkStore.Folder folder,
                      boolean add) {
            this.bookmark = bookmark;
            this.folder = folder;
            this.add = add;
        }

        static Entry bookmark(BookmarkStore.Bookmark bookmark) {
            return new Entry(bookmark, null, false);
        }

        static Entry folder(BookmarkStore.Folder folder) {
            return new Entry(null, folder, false);
        }

        static Entry add() {
            return new Entry(null, null, true);
        }

        String id() {
            return folder != null ? folder.id : bookmark != null ? bookmark.id : "add";
        }
    }

    void render() {
        browser.updateBookmarkButton();
        RecyclerView grid = host.findViewById(R.id.bookmarksGrid);
        if (grid == null || host.bookmarkStore == null) {
            return;
        }
        int columns = columns();
        if (homeAdapter == null) {
            homeAdapter = new SpeedDialAdapter(null);
            grid.setAdapter(homeAdapter);
            grid.setNestedScrollingEnabled(false);
            homeHelper = new ItemTouchHelper(new DragCallback(homeAdapter, null));
            homeHelper.attachToRecyclerView(grid);
            homeAdapter.helper = homeHelper;
        }
        grid.setLayoutManager(new GridLayoutManager(host, columns));
        homeAdapter.setEntries(rootEntries());
    }

    private int columns() {
        int screenWidth = host.getResources().getDisplayMetrics().widthPixels;
        float density = host.getResources().getDisplayMetrics().density;
        int available = Math.min(screenWidth - (int) (60 * density),
                (int) (560 * density));
        int tile = (int) (64 * density);
        int spacing = (int) (8 * density);
        return Math.min(8, Math.max(3, (available + spacing) / (tile + spacing)));
    }

    @NonNull
    private List<Entry> rootEntries() {
        List<Entry> entries = new ArrayList<>();
        List<BookmarkStore.Bookmark> bookmarks = host.bookmarkStore.getRootBookmarks();
        List<BookmarkStore.Folder> folders = host.bookmarkStore.getFolders();
        int b = 0;
        int f = 0;
        while (b < bookmarks.size() || f < folders.size()) {
            boolean takeBookmark = f >= folders.size()
                    || (b < bookmarks.size()
                    && bookmarks.get(b).order <= folders.get(f).order);
            entries.add(takeBookmark
                    ? Entry.bookmark(bookmarks.get(b++))
                    : Entry.folder(folders.get(f++)));
        }
        entries.add(Entry.add());
        return entries;
    }

    // ------------------------------------------------------------------
    // Adapter
    // ------------------------------------------------------------------

    final class SpeedDialAdapter extends RecyclerView.Adapter<SpeedDialAdapter.Holder> {
        private final String folderId; // null = home grid
        private final List<Entry> entries = new ArrayList<>();
        ItemTouchHelper helper;

        SpeedDialAdapter(@Nullable String folderId) {
            this.folderId = folderId;
        }

        void setEntries(@NonNull List<Entry> next) {
            entries.clear();
            entries.addAll(next);
            notifyDataSetChanged();
        }

        List<Entry> entries() {
            return entries;
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(host)
                    .inflate(R.layout.item_quick_link, parent, false);
            return new Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            Entry entry = entries.get(position);
            FrameLayout container = holder.itemView.findViewById(
                    R.id.quickLinkIconContainer);
            ImageView icon = holder.itemView.findViewById(R.id.quickLinkIcon);
            TextView title = holder.itemView.findViewById(R.id.quickLinkTitle);
            // Clear any folder mini-preview from a recycled holder.
            for (int i = container.getChildCount() - 1; i >= 0; i--) {
                View child = container.getChildAt(i);
                if (child != icon) {
                    container.removeView(child);
                }
            }
            icon.setVisibility(View.VISIBLE);
            icon.setColorFilter(null);
            icon.setPadding(0, 0, 0, 0);
            container.setBackgroundResource(R.drawable.bg_quick_link);
            holder.itemView.setScaleX(1f);
            holder.itemView.setScaleY(1f);

            if (entry.add) {
                container.setBackgroundResource(R.drawable.bg_bookmark_tile_add);
                icon.setImageResource(R.drawable.ic_add);
                icon.setColorFilter(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurface));
                title.setText(R.string.add_bookmark);
                holder.itemView.setContentDescription(
                        host.getString(R.string.add_bookmark));
                holder.itemView.setOnClickListener(v -> browser.showBookmarkDialog(null));
                holder.itemView.setOnLongClickListener(v -> false);
                return;
            }
            if (entry.folder != null) {
                title.setText(entry.folder.name);
                holder.itemView.setContentDescription(entry.folder.name);
                bindFolderPreview(container, icon, entry.folder);
                holder.itemView.setOnClickListener(v -> showFolderSheet(entry.folder));
            } else {
                BookmarkStore.Bookmark bookmark = entry.bookmark;
                title.setText(browser.cleanBookmarkTitle(bookmark.title, bookmark.url));
                holder.itemView.setContentDescription(bookmark.title);
                if (host.faviconLoader != null) {
                    host.faviconLoader.load(bookmark.url, icon, browser.iconFor(bookmark.url));
                } else {
                    icon.setImageResource(browser.iconFor(bookmark.url));
                }
                holder.itemView.setOnClickListener(v -> browser.openBookmark(bookmark.url));
            }
            holder.itemView.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                if (helper != null) {
                    helper.startDrag(holder);
                }
                return true;
            });
        }

        private void bindFolderPreview(@NonNull FrameLayout container,
                                       @NonNull ImageView icon,
                                       @NonNull BookmarkStore.Folder folder) {
            List<BookmarkStore.Bookmark> inside =
                    host.bookmarkStore.getFolderBookmarks(folder.id);
            if (inside.isEmpty()) {
                icon.setImageResource(R.drawable.ic_lucide_folder);
                icon.setColorFilter(host.resolveThemeColor(
                        com.google.android.material.R.attr.colorOnSurfaceVariant));
                return;
            }
            icon.setVisibility(View.GONE);
            LinearLayout grid = new LinearLayout(host);
            grid.setOrientation(LinearLayout.VERTICAL);
            grid.setGravity(android.view.Gravity.CENTER);
            FrameLayout.LayoutParams gridParams = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            grid.setLayoutParams(gridParams);
            grid.setPadding(host.dp(7), host.dp(7), host.dp(7), host.dp(7));
            for (int row = 0; row < 2; row++) {
                LinearLayout rowView = new LinearLayout(host);
                rowView.setOrientation(LinearLayout.HORIZONTAL);
                rowView.setGravity(android.view.Gravity.CENTER);
                for (int col = 0; col < 2; col++) {
                    int index = row * 2 + col;
                    ImageView mini = new ImageView(host);
                    int size = host.dp(17);
                    LinearLayout.LayoutParams params =
                            new LinearLayout.LayoutParams(size, size);
                    params.setMargins(host.dp(1), host.dp(1), host.dp(1), host.dp(1));
                    mini.setLayoutParams(params);
                    mini.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    if (index < inside.size()) {
                        BookmarkStore.Bookmark bookmark = inside.get(index);
                        if (host.faviconLoader != null) {
                            host.faviconLoader.load(bookmark.url, mini,
                                    browser.iconFor(bookmark.url));
                        } else {
                            mini.setImageResource(browser.iconFor(bookmark.url));
                        }
                    }
                    rowView.addView(mini);
                }
                grid.addView(rowView);
            }
            container.addView(grid);
        }

        @Override
        public int getItemCount() {
            return entries.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            Holder(@NonNull View itemView) {
                super(itemView);
            }
        }
    }

    // ------------------------------------------------------------------
    // Drag: reorder, dwell-onto-tile creates/joins a folder, tap-hold = options
    // ------------------------------------------------------------------

    private final class DragCallback extends ItemTouchHelper.Callback {
        private final SpeedDialAdapter adapter;
        private final String folderId;
        private Entry dragged;
        private Entry dwellTarget;
        private long dwellSince;
        private float maxDisplacement;
        private boolean moved;

        DragCallback(@NonNull SpeedDialAdapter adapter, @Nullable String folderId) {
            this.adapter = adapter;
            this.folderId = folderId;
        }

        @Override
        public int getMovementFlags(@NonNull RecyclerView recyclerView,
                                    @NonNull RecyclerView.ViewHolder viewHolder) {
            int position = viewHolder.getBindingAdapterPosition();
            if (position < 0 || position >= adapter.entries().size()
                    || adapter.entries().get(position).add) {
                return makeMovementFlags(0, 0);
            }
            return makeMovementFlags(ItemTouchHelper.UP | ItemTouchHelper.DOWN
                    | ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT, 0);
        }

        @Override
        public boolean isLongPressDragEnabled() {
            return false; // started from our long-click so options can share the gesture
        }

        @Override
        public boolean onMove(@NonNull RecyclerView recyclerView,
                              @NonNull RecyclerView.ViewHolder viewHolder,
                              @NonNull RecyclerView.ViewHolder target) {
            int from = viewHolder.getBindingAdapterPosition();
            int to = target.getBindingAdapterPosition();
            if (from < 0 || to < 0 || adapter.entries().get(to).add) {
                return false;
            }
            Entry entry = adapter.entries().remove(from);
            adapter.entries().add(to, entry);
            adapter.notifyItemMoved(from, to);
            moved = true;
            return true;
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
        }

        @Override
        public void onSelectedChanged(@Nullable RecyclerView.ViewHolder viewHolder,
                                      int actionState) {
            super.onSelectedChanged(viewHolder, actionState);
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                int position = viewHolder.getBindingAdapterPosition();
                dragged = position >= 0 && position < adapter.entries().size()
                        ? adapter.entries().get(position) : null;
                dwellTarget = null;
                maxDisplacement = 0f;
                moved = false;
                viewHolder.itemView.setScaleX(1.08f);
                viewHolder.itemView.setScaleY(1.08f);
                viewHolder.itemView.setElevation(host.dp(8));
                if (viewHolder.itemView.getParent() != null) {
                    viewHolder.itemView.getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
        }

        @Override
        public void onChildDraw(@NonNull android.graphics.Canvas canvas,
                                @NonNull RecyclerView recyclerView,
                                @NonNull RecyclerView.ViewHolder viewHolder,
                                float dX, float dY, int actionState,
                                boolean isCurrentlyActive) {
            super.onChildDraw(canvas, recyclerView, viewHolder, dX, dY,
                    actionState, isCurrentlyActive);
            if (actionState != ItemTouchHelper.ACTION_STATE_DRAG || !isCurrentlyActive
                    || folderId != null || dragged == null || dragged.folder != null) {
                return;
            }
            maxDisplacement = Math.max(maxDisplacement,
                    (float) Math.hypot(dX, dY));
            float centerX = viewHolder.itemView.getLeft()
                    + viewHolder.itemView.getWidth() / 2f + dX;
            float centerY = viewHolder.itemView.getTop()
                    + viewHolder.itemView.getHeight() / 2f + dY;
            View under = recyclerView.findChildViewUnder(centerX, centerY);
            Entry target = null;
            if (under != null && under != viewHolder.itemView) {
                int position = recyclerView.getChildAdapterPosition(under);
                if (position >= 0 && position < adapter.entries().size()) {
                    Entry candidate = adapter.entries().get(position);
                    if (!candidate.add && candidate != dragged) {
                        target = candidate;
                    }
                }
            }
            long now = SystemClock.uptimeMillis();
            if (target != dwellTarget) {
                if (dwellTarget != null) {
                    highlight(recyclerView, dwellTarget, false);
                }
                dwellTarget = target;
                dwellSince = now;
            } else if (target != null && now - dwellSince > 450) {
                highlight(recyclerView, target, true);
            }
        }

        private void highlight(@NonNull RecyclerView recyclerView,
                               @NonNull Entry entry, boolean on) {
            int position = adapter.entries().indexOf(entry);
            RecyclerView.ViewHolder holder =
                    recyclerView.findViewHolderForAdapterPosition(position);
            if (holder != null) {
                holder.itemView.setScaleX(on ? 1.12f : 1f);
                holder.itemView.setScaleY(on ? 1.12f : 1f);
            }
        }

        @Override
        public void clearView(@NonNull RecyclerView recyclerView,
                              @NonNull RecyclerView.ViewHolder viewHolder) {
            super.clearView(recyclerView, viewHolder);
            viewHolder.itemView.setScaleX(1f);
            viewHolder.itemView.setScaleY(1f);
            viewHolder.itemView.setElevation(0f);
            Entry finished = dragged;
            Entry target = dwellTarget;
            boolean dwellLongEnough = target != null
                    && SystemClock.uptimeMillis() - dwellSince > 450;
            dragged = null;
            dwellTarget = null;
            if (finished == null) {
                return;
            }
            if (folderId == null && dwellLongEnough && finished.bookmark != null
                    && target != null) {
                if (target.folder != null) {
                    host.bookmarkStore.moveToFolder(finished.bookmark.id, target.folder.id);
                } else if (target.bookmark != null) {
                    promptNewFolder(java.util.Arrays.asList(
                            target.bookmark.id, finished.bookmark.id));
                    render();
                    return;
                }
                render();
                return;
            }
            if (moved) {
                persistOrder();
            } else if (maxDisplacement < host.dp(12)) {
                // Long-press without dragging: options, as before.
                if (finished.folder != null) {
                    showFolderOptions(finished.folder, null);
                } else if (finished.bookmark != null) {
                    showBookmarkOptions(finished.bookmark, folderId != null);
                }
            }
            if (folderId == null) {
                render();
            }
        }

        private void persistOrder() {
            List<String> ids = new ArrayList<>();
            for (Entry entry : adapter.entries()) {
                if (!entry.add) {
                    ids.add(entry.id());
                }
            }
            if (folderId == null) {
                host.bookmarkStore.reorderRoot(ids);
            } else {
                host.bookmarkStore.reorderFolder(folderId, ids);
            }
        }
    }

    // ------------------------------------------------------------------
    // Folder sheet + options
    // ------------------------------------------------------------------

    void showFolderSheet(@NonNull BookmarkStore.Folder folder) {
        BottomSheetDialog dialog = new MTBottomSheetDialog(host);
        LinearLayout content = new LinearLayout(host);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(host.dp(16), host.dp(16), host.dp(16), host.dp(16));
        content.setBackgroundColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorSurface));

        LinearLayout header = new LinearLayout(host);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = new TextView(host);
        title.setText(folder.name);
        title.setTextSize(18f);
        title.setTextColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorOnSurface));
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView rename = sheetButton(R.string.rename_folder);
        rename.setOnClickListener(v -> {
            dialog.dismiss();
            promptRenameFolder(folder);
        });
        header.addView(rename);
        TextView delete = sheetButton(R.string.delete_folder);
        delete.setOnClickListener(v -> {
            dialog.dismiss();
            confirmDeleteFolder(folder);
        });
        header.addView(delete);
        content.addView(header);

        RecyclerView grid = new RecyclerView(host);
        grid.setLayoutManager(new GridLayoutManager(host, columns()));
        SpeedDialAdapter adapter = new SpeedDialAdapter(folder.id);
        List<Entry> entries = new ArrayList<>();
        for (BookmarkStore.Bookmark bookmark
                : host.bookmarkStore.getFolderBookmarks(folder.id)) {
            entries.add(Entry.bookmark(bookmark));
        }
        adapter.setEntries(entries);
        grid.setAdapter(adapter);
        ItemTouchHelper helper = new ItemTouchHelper(new DragCallback(adapter, folder.id));
        helper.attachToRecyclerView(grid);
        adapter.helper = helper;
        content.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> render());
        dialog.show();
    }

    @NonNull
    private TextView sheetButton(int textRes) {
        TextView button = new TextView(host);
        button.setText(textRes);
        button.setTextSize(14f);
        button.setPadding(host.dp(10), host.dp(10), host.dp(10), host.dp(10));
        button.setTextColor(host.resolveThemeColor(
                com.google.android.material.R.attr.colorPrimary));
        button.setClickable(true);
        button.setFocusable(true);
        return button;
    }

    void showBookmarkOptions(@NonNull BookmarkStore.Bookmark bookmark, boolean inFolder) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        labels.add(host.getString(R.string.edit));
        actions.add(() -> browser.showBookmarkDialog(bookmark));
        if (inFolder) {
            labels.add(host.getString(R.string.remove_from_folder));
            actions.add(() -> {
                host.bookmarkStore.removeFromFolder(bookmark.id);
                render();
            });
        } else {
            labels.add(host.getString(R.string.new_folder));
            actions.add(() -> promptNewFolder(
                    java.util.Collections.singletonList(bookmark.id)));
            if (!host.bookmarkStore.getFolders().isEmpty()) {
                labels.add(host.getString(R.string.move_to_folder));
                actions.add(() -> promptMoveToFolder(bookmark));
            }
        }
        labels.add(host.getString(R.string.delete));
        actions.add(() -> browser.confirmDeleteBookmark(bookmark));
        new AlertDialog.Builder(host)
                .setTitle(bookmark.title)
                .setItems(labels.toArray(new String[0]),
                        (dialog, which) -> actions.get(which).run())
                .show();
    }

    void showFolderOptions(@NonNull BookmarkStore.Folder folder,
                           @Nullable Runnable after) {
        new AlertDialog.Builder(host)
                .setTitle(folder.name)
                .setItems(new String[]{
                        host.getString(R.string.rename_folder),
                        host.getString(R.string.delete_folder)},
                        (dialog, which) -> {
                            if (which == 0) {
                                promptRenameFolder(folder);
                            } else {
                                confirmDeleteFolder(folder);
                            }
                            if (after != null) {
                                after.run();
                            }
                        })
                .show();
    }

    private void promptMoveToFolder(@NonNull BookmarkStore.Bookmark bookmark) {
        List<BookmarkStore.Folder> folders = host.bookmarkStore.getFolders();
        String[] names = new String[folders.size()];
        for (int i = 0; i < folders.size(); i++) {
            names[i] = folders.get(i).name;
        }
        new AlertDialog.Builder(host)
                .setTitle(R.string.move_to_folder)
                .setItems(names, (dialog, which) -> {
                    host.bookmarkStore.moveToFolder(bookmark.id, folders.get(which).id);
                    render();
                })
                .show();
    }

    private void promptNewFolder(@NonNull List<String> bookmarkIds) {
        EditText input = new EditText(host);
        input.setHint(R.string.folder_name);
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.new_folder)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        name = host.getString(R.string.folder);
                    }
                    host.bookmarkStore.createFolder(name, bookmarkIds);
                    render();
                })
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> render())
                .setOnCancelListener(dialog -> render())
                .show();
    }

    private void promptRenameFolder(@NonNull BookmarkStore.Folder folder) {
        EditText input = new EditText(host);
        input.setText(folder.name);
        input.setSelection(input.getText().length());
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.rename_folder)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (!name.isEmpty()) {
                        host.bookmarkStore.renameFolder(folder.id, name);
                    }
                    render();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmDeleteFolder(@NonNull BookmarkStore.Folder folder) {
        new AlertDialog.Builder(host)
                .setTitle(R.string.delete_folder)
                .setMessage(host.getString(R.string.delete_folder_confirm, folder.name))
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    host.bookmarkStore.deleteFolder(folder.id);
                    render();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
