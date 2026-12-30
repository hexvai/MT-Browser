package com.mt.browser;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

/**
 * Profile manager UI (Phase 2): create / rename / delete / switch browser
 * profiles. Switching swaps the normal tab set and every namespaced store;
 * private tabs are untouched. Isolation wording is capability-honest.
 */
final class ProfileController {

    private final MainActivity host;

    ProfileController(@NonNull MainActivity host) {
        this.host = host; // store only; no Context use before attach
    }

    private boolean night() {
        return host.browserSettings.isNightModeActive();
    }

    private TextView text(String value, float size, boolean muted, boolean bold) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(muted ? UiTokens.mutedColor(night())
                : UiTokens.textColor(night()));
        if (bold) {
            view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        }
        return view;
    }

    private TextView action(String label, View.OnClickListener listener) {
        TextView view = text(label, UiTokens.TEXT_BUTTON, false, false);
        view.setTextColor(UiTokens.devToolsAccent(night()));
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(host.dp(UiTokens.TOUCH_TARGET));
        view.setPadding(host.dp(10), host.dp(8), host.dp(10), host.dp(8));
        view.setOnClickListener(listener);
        return view;
    }

    void show() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(host.dp(20), host.dp(8), host.dp(20), host.dp(8));
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(R.string.profiles)
                .setView(new ScrollView(host) {{
                    addView(box);
                }})
                .setNegativeButton(R.string.done, null)
                .create();
        render(box, dialog);
        dialog.show();
    }

    private void render(LinearLayout box, AlertDialog dialog) {
        box.removeAllViews();
        boolean supported = IncognitoProfile.isSupported();
        TextView note = text(BrowserProfiles.isolationNote(supported),
                UiTokens.TEXT_SMALL, true, false);
        note.setPadding(0, 0, 0, host.dp(10));
        box.addView(note);
        String activeId = BrowserProfiles.activeId(host);
        for (BrowserProfiles.Profile profile : BrowserProfiles.list(host)) {
            boolean isPrivate = BrowserProfiles.PRIVATE_ID.equals(profile.id);
            boolean active = profile.id.equals(activeId);
            LinearLayout row = new LinearLayout(host);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, host.dp(6), 0, host.dp(6));
            LinearLayout texts = new LinearLayout(host);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(text(profile.name + (active ? "  ✓" : ""), 16f, false, active));
            String sub = isPrivate
                    ? (supported
                            ? "Isolated private tabs; data wiped when they close"
                            : "Private tabs; this WebView cannot isolate their "
                                    + "cookies/storage from normal tabs")
                    : active ? "Current profile"
                    : supported || BrowserProfiles.DEFAULT_ID.equals(profile.id)
                            ? "Separate cookies, storage, bookmarks, history, settings"
                            : "Separate bookmarks/history/settings; cookies/storage shared";
            texts.addView(text(sub, UiTokens.TEXT_SMALL, true, false));
            row.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (isPrivate) {
                row.addView(action(host.getString(R.string.open), v -> {
                    dialog.dismiss();
                    host.tabManager.addPrivateTab();
                }));
            } else if (!active) {
                row.addView(action(host.getString(R.string.profile_switch), v -> {
                    dialog.dismiss();
                    host.switchProfile(profile.id);
                }));
            }
            if (!profile.builtin) {
                row.addView(action("⋯", v -> profileOptions(profile, box, dialog)));
            }
            box.addView(row);
        }
        box.addView(action(host.getString(R.string.profile_new), v -> createDialog(box, dialog)));
    }

    private void createDialog(LinearLayout box, AlertDialog parent) {
        EditText input = new EditText(host);
        input.setHint(R.string.profile_name_hint);
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.profile_new)
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.create, (d, w) -> {
                    BrowserProfiles.Profile created =
                            BrowserProfiles.create(host, input.getText().toString());
                    if (created == null) {
                        Toast.makeText(host, R.string.profile_name_invalid,
                                Toast.LENGTH_SHORT).show();
                    } else {
                        render(box, parent);
                    }
                })
                .show();
    }

    private void profileOptions(BrowserProfiles.Profile profile,
                                LinearLayout box, AlertDialog parent) {
        String[] items = {host.getString(R.string.rename),
                host.getString(R.string.delete)};
        new AlertDialog.Builder(host)
                .setTitle(profile.name)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        renameDialog(profile, box, parent);
                    } else {
                        confirmDelete(profile, box, parent);
                    }
                })
                .show();
    }

    private void renameDialog(BrowserProfiles.Profile profile,
                              LinearLayout box, AlertDialog parent) {
        EditText input = new EditText(host);
        input.setText(profile.name);
        input.setSelection(input.getText().length());
        input.setSingleLine(true);
        new AlertDialog.Builder(host)
                .setTitle(R.string.rename)
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.website_data_save, (d, w) -> {
                    if (!BrowserProfiles.rename(host, profile.id,
                            input.getText().toString())) {
                        Toast.makeText(host, R.string.profile_name_invalid,
                                Toast.LENGTH_SHORT).show();
                    }
                    render(box, parent);
                })
                .show();
    }

    private void confirmDelete(BrowserProfiles.Profile profile,
                               LinearLayout box, AlertDialog parent) {
        new AlertDialog.Builder(host)
                .setTitle(host.getString(R.string.profile_delete_q, profile.name))
                .setMessage(R.string.profile_delete_note)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    host.deleteProfile(profile.id);
                    render(box, parent);
                })
                .show();
    }
}
