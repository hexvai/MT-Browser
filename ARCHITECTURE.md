# MT Browser architecture (Phase 0 refactor, v1.0.3)

Java only, no new dependencies. Incremental extraction only: every extracted
class keeps the original code verbatim where possible, and `MainActivity`
keeps facade delegates so existing callers did not change.

## Layers

- **UI** — Activities (`MainActivity`, `PlayerActivity`, `DownloadActivity`,
  `ReaderActivity`, `OnboardingActivity`), controllers that build/show UI
  (`MenuController`, `ChromeController`, `HomeController`,
  `FloatingButtonController`, `LinkMenuController`, `ErrorPageController`,
  `NetworkInspectorController`, `PageResourcesController`,
  `MediaSheetController`, `HistoryBookmarksController`,
  `SpeedDialController`, `UrlBarController`, `PageActionsController`),
  design tokens (`UiTokens`, `res/values/dimens.xml`,
  `TextAppearance.MTBrowser` styles in `themes.xml`).
- **Browser core** — `BrowserController` (navigation/address bar),
  `TabManager` + `Tab`/`TabSession`/`TabLru`/`TabPreviewCapture` (tabs,
  hibernation, session restore), `WebViewFactory` (WebView creation,
  clients, intercept), `AdBlocker` + `FilterEngine` + `FilterListLoader` +
  `PublicSuffix` + `RemoveParams` (filtering), `MediaSniffer` +
  `MediaBridge` (media capture + JS bridge), `InspectorLog` /
  `InspectorLogic` / `InspectorTools` (network inspector data),
  `PermissionManager` + `SitePermissions` (site permissions),
  `CookieController` (normal vs incognito-profile cookie scoping),
  `IncognitoProfile`, `HttpsFirst`, `SslErrorLogic`.
- **Storage** — behind `Repositories.BookmarkRepository` /
  `Repositories.HistoryRepository` interfaces: `BookmarkStore`
  (SharedPreferences JSON), `HistoryStore` (SQLite). Settings boundary is
  `BrowserSettings` (+ `SettingsExtras` UI). Tab session persistence is
  `TabSessionStore`. Backup export/import is `BackupController` +
  `BackupUtils`. Private-tab data is memory-only / isolated WebKit profile
  and is never written to the normal stores.
- **Background** — `FastDownloadManager` is the download facade over
  `DownloadEngine`, `DownloadStore`, `DownloadPersistence`,
  `DownloadService` (foreground service), `DownloadControls`,
  `DownloadGate`/`SmartDownload` (schedule/Wi-Fi/speed rules) and
  `DownloadSaver`. Playback background audio is `PlaybackService`
  (MediaSessionService). Probing/sniffer work runs on bounded executors in
  `MediaSniffer`; inspector export/parse work runs on
  `NetworkInspectorController`'s single-thread executor via
  `InspectorExporter`.

## MainActivity responsibilities after Phase 0

`MainActivity` (1829 → ~714 lines) now only: owns the tab list and active
WebView reference, inflates chrome, wires controllers, registers activity
result launchers, handles back-press/new-intent/lifecycle, creates the
per-tab sniffer, and exposes facade delegates. Extracted:

| Class | Responsibility |
|---|---|
| `ChromeController` | Toolbar position, screenshot chrome wiring, bottom navigation, nav-button state, incognito chip, system bars, responsive layout |
| `HomeController` | Home customization (wallpaper/toggles/search position), clipboard-link suggestion, exit confirmation |
| `BackupController` | Bookmark/history JSON export/import (owns `BackupTarget`, pending state, executor) |
| `CookieController` | Cookie/profile scoping, cookie settings, site-cookie dialog, site-data clear, cookie flush |
| `FloatingButtonController` | Floating sniffer button visibility/badge/drag/persisted position, keyboard hide |
| `ErrorPageController` | In-tab error pages and WebView error messages |
| `LinkMenuController` | Long-press link/image menu, share |
| `UiHelpers` | Theme color resolution, sheet sizing, menu item wiring, clipboard, host labels |
| `InspectorExporter` | Inspector HAR/response save, share, copy (from `NetworkInspectorController`) |
| `PlayerSourceLogic` | Player MIME detection, origin/cookie, ClearKey JWK helpers (from `PlayerActivity`) |
| `TabPreviewCapture` | Tab overview preview capture (from `TabManager`) |
| `UiTokens` | Central colors/spacing/radius/typography + chip/section/empty-state/divider components; adopted by the inspector, values identical to before |
| `Repositories` | Storage interfaces implemented by the stores |

## Boundaries and rules

- **Field-init Context lesson (launch crash, v1.13):** controllers are
  created as `MainActivity` field initializers, before
  `attachBaseContext`. Their constructors must only store the host
  reference — never touch `Context`, `SharedPreferences`, or
  `getApplicationContext()` (null at that point). Anything needing Context
  is lazy-initialized on first use (`TabManager.sessionStore()`,
  `BrowserSettings.prefs()`, `PermissionManager.sitePermissions()`).
- **WebView instances/lifecycle:** tabs own their WebViews; hibernation
  (max 5 live normal tabs, private exempt) and `onTrimMemory` handling stay
  in `TabManager`. Refactors must not recreate WebViews or change
  pause/resume/destroy ordering in `MainActivity` lifecycle callbacks.
- **JS bridge:** page JS calls `MediaBridge` `@JavascriptInterface` methods
  by name. `app/proguard-rules.pro` keeps them:
  `-keepclassmembers class com.mt.browser.MediaBridge { @android.webkit.JavascriptInterface public *; }`
  plus `-keepattributes JavascriptInterface`. Verify after release builds
  that bridge method names survive in the mapping/dex.
- **Downloads:** UI talks to `FastDownloadManager` and its `Listener`;
  engine/store/service internals stay behind the facade.
- **Media sniffer:** detection reports through `MediaSniffer.Listener`;
  cookie access for probes goes through `MediaSniffer.CookieProvider`
  (profile-scoped for private tabs, never falls back to the default jar).
- **Sensitive data:** inspector masks Authorization/Cookie/token headers
  (always in HAR), captures are per-tab memory-only, decrypted plaintext
  is only what site JS legitimately decrypts; keys are never logged.

## Not split yet (deliberate, incremental)

`PlayerActivity` controls/gestures/sheets, `NetworkInspectorController`
sections, `TabManager` overview UI, `FilterEngine`, `MediaSniffer`, and
`BrowserSettings` remain large. They are cohesive and behavior-sensitive;
split them one seam at a time with the same facade-delegate pattern.

## Developer Tools (Phase 1, v1.0.4)

One DevTools shell (`NetworkInspectorController`, menu "Developer tools",
lime-green accent `UiTokens.devToolsAccent`) with tabs
**Network | Response | Decryption | JSON | Source | Media | History**.
Page Source and Capture media menu entries open the shell at the Source /
Media tab; the floating sniffer button still opens the media sheet
directly. Source reuses `PageActionsController.fetchPageSource`; Media
embeds `MediaSheetController.buildMediaView` (same grouping, ClearKey
cards, play/download/copy). No duplicate tools.

### Capture sources (labelled on every entry, filterable)

- **JS-observed** — fetch/XHR hooks in `MediaBridge.script()`: full
  method/headers/payload/status/body/duration. This is the only source
  with response bodies.
- **Native** — `shouldInterceptRequest` document/API requests. WebView
  does **not** expose status or response body here; entries say so.
- **Decrypted / Decoded** — plaintext the site's own JS produced
  (`JSON.parse`, CryptoJS `AES.decrypt`, WebCrypto `subtle.decrypt`,
  `atob`). Keys/IVs are never read, guessed, logged or exported.
- **Inferred** — heuristic classification (encrypted-looking envelope,
  Base64 score, high-entropy blob). Never claimed as certain AES.

### Origin-aware bridge

Every inspector JS report carries the reporting frame's `location.origin`,
frame URL and top-vs-iframe flag. Native validation
(`InspectorTools.originAccepted`): origin must be http(s) and its host
must match the frame URL host; a top-frame claim must match the tab page
host or the report is dropped as spoofed. Cross-origin iframe reports are
kept and labelled with their frame origin — the hook runs inside that
frame and only ever sees that frame's own activity; no cross-origin DOM
is read. Payloads are size-capped in JS and again natively; malformed
payloads are dropped, never crash the bridge. Crypto analysis reads only
algorithm/mode names and parameter *lengths* (iv/counter/tag/key bits),
never key or IV bytes. Sensitive headers/tokens are masked in lists and
always in HAR; reveal is per-detail-view only.

### Userscript manager (Phase 1B)

Tampermonkey-inspired, local only. `UserScriptMeta` is the pure metadata +
match engine (@match/@include/@exclude, @run-at, @grant, @connect, domain
allow/deny; exclude and deny win). `UserScripts` stores scripts, per-script
GM storage and per-script logs in app-private prefs; pre-metadata scripts
migrate to a synthesized metadata block preserving enabled/private flags.
Execution: each enabled document-start script is registered separately via
AndroidX WebKit `addDocumentStartJavaScript` with origin rules derived from
its @match/@include hosts (scheme+host granularity; the wrapper re-checks
the full match including path in JS). document-end/idle inject on page
finished (idle via requestIdleCallback), SPA route changes re-evaluate all
phases, and a per-script+document-URL guard prevents duplicate execution.
Without document-start support, start scripts fall back to page-started
injection. Master switch defaults OFF; private tabs need per-script opt-in.

GM APIs are a JS shim inside the script's closure (granted APIs only).
Write-back (`GM_setValue`/`GM_deleteValue`/`GM_log`/`GM_xmlhttpRequest`)
goes through `UserScriptBridge`, which requires the per-install token
embedded in that script's wrapper, re-validates enabled state, @grant,
current-page match and private-tab opt-in on every call, and enforces
@connect for XHR (no cookies forwarded, credential headers stripped, size
caps both ways). No privileged native object is exposed to arbitrary pages
beyond this token-gated channel. Installs (URL/import/paste) always show
name/version/matches/grants with an untrusted-code warning first.

### Website data inspector (Phase 1C)

One screen (`SiteDataController`, sections Overview | Cookies | Local |
Session | IndexedDB | Cache) reached from Settings ("Website data") and
the shield/site dialog; it replaces the old site-cookies dialog.
`SiteDataLogic` is the pure layer (cookie parse/merge, deletion-cookie
strings, sensitive masking, domain derivation, size formatting).

Honest WebView limits, stated in the UI: `CookieManager.getCookie(url)`
returns only name=value pairs visible to a queried URL — attributes
(domain/path/expiry/Secure/HttpOnly/SameSite) are not exposed and there
is no global cookie enumeration, so cookie domains come from the current
site, history, bookmarks or manual lookup. Deletion expires every
domain/path variant and is verified by re-reading. Storage inspection
(Local/Session viewer-editor, IndexedDB databases/stores/counts/sample
keys, Cache Storage, `navigator.storage.estimate`) runs
origin-restricted JS in the current tab only, with the returned origin
checked against the tab host; record values are not read from IndexedDB.
Sensitive-looking values are masked by default with per-item reveal and
are never logged or persisted. Private tabs use their isolated profile's
CookieManager/WebStorage and page storage only.

## Phase 2 — Profiles and Privacy Dashboard (v1.0.7)

Profiles (`BrowserProfiles` registry, `ProfileController` UI): built-in
Default and Private, plus up to 8 custom profiles. Bookmarks, history
(SQLite `profile` column, DB v2; existing rows belong to Default), browser
settings, tab session/groups/recently-closed and privacy stats are
namespaced per profile; Default keeps every legacy storage name, so
existing data is the Default profile with no migration copy. Switching
saves the old profile's tab session, closes normal tabs and restores the
new profile's; private tabs stay open.

WebView isolation uses AndroidX WebKit MULTI_PROFILE (already used for
incognito): custom-profile WebViews bind to `mt_profile_<id>` before any
settings/clients, giving separate cookies, web storage, cache and
geolocation grants. MULTI_PROFILE needs a Chromium 113+ WebView provider;
it is a provider capability, not an Android-version guarantee. On older
providers (common on Android 7–8 era devices, API 24–27, whose WebViews
rarely update that far) profiles still separate bookmarks/history/
settings/tabs, but cookies and website storage are SHARED with Default —
the UI says exactly that and never claims isolation. The Private profile
keeps the existing incognito behaviour on both paths.

`WebView.setDataDirectorySuffix` was deliberately not used: it is
per-process, must be set before any WebView is created, and this is a
single-process app, so it could only pick one profile per process start
and cannot switch profiles at runtime. Separate processes per profile
would duplicate the whole browser UI and break tab/session handling;
MULTI_PROFILE is the supported in-process mechanism.

Deleting a custom profile removes its namespaced prefs, history rows and
session keys, and deletes its WebView profile; if the profile is still
resident in the process, its cookies/storage are wiped instead and the UI
says so.

Privacy Dashboard (`PrivacyDashboardController`, `PrivacyLogic`) reuses
the existing AdBlock block events (`StatsStore`, now per profile), the
current page's `PageResourceLog` for the third-party overview
(registrable-domain comparison via the bundled Public Suffix List), and
Website Data cookie logic for cookie counts (values never shown). Counts
are intercept-observed requests only; private-tab hosts are never stored;
data-saved is a labelled estimate. Site settings: per-site adblock
allow, third-party cookies (global per profile), site permissions link.

## Phase 3 — Download engine hardening + Advanced Tab Manager (v1.0.8)

Audit first: the engine already had SQLite task persistence, part files in
app storage, ETag/Last-Modified + If-Range resume, 200-vs-206 protection,
bounded executors (3 tasks / 16 part connections), per-part retries,
Wi-Fi-only/schedule/speed-limit/type-folder rules and a foreground
`DownloadService`. Phase 3 closes the gaps; no second downloader.

### Foreground service vs WorkManager

WorkManager is not a dependency and was not added. Downloads here are
user-initiated, long-running, multi-connection transfers with live progress,
pause/resume/cancel and byte-exact part-file resume — exactly the
foreground-service (`dataSync`) use case, with an ongoing notification the
user controls. WorkManager is built for deferrable, guaranteed background
work with system-chosen timing and expedited-work quotas; it would add a
dependency, fight the existing bounded executor/part layout, and still need
a foreground notification for long transfers. Process-death recovery is
handled by the persisted queue below, so WorkManager's guarantee buys
nothing here. The existing FGS stays.

### Downloads

- **Persistence (DB v3):** task row now also stores pause reason, schedule
  time, SHA-256, server Content-MD5, user notice and a part-offset snapshot
  (`part_offsets`, checkpointed every 2 s; part files remain byte truth).
- **Process death:** queued/running tasks restore as **Paused/Interrupted**
  with a Resume action in the list and a notification (manual resume is the
  default; "Auto-resume" chip in Downloads opts into automatic resume).
  Wi-Fi/schedule/network pause reasons survive restore exactly.
- **Range validation (`DownloadLogic`, pure + tested):** a 206 must carry a
  Content-Range matching the expected start, the exact end for bounded part
  ranges, and the known total; missing/mismatched headers are never
  appended. A 200 restarts that part/file from byte zero. Open-ended
  resumes may end early (capped chunks) and continue from the new offset.
- **Validators:** weak ETags (`W/…`) are never sent in If-Range
  (Last-Modified fallback, else strict Content-Range only). ETag/
  Last-Modified/size change discards all partials, restarts, and shows
  "File changed on server - download restarted" — bytes from different
  representations are never merged.
- **Integrity:** final size check (existing) + SHA-256 always computed
  before saving, shown and copyable in the download detail (tap a row);
  server Content-MD5 verified when provided — mismatch fails as corrupt,
  discards parts, Retry fetches clean.
- **Storage:** free-space check before start/resume uses remaining bytes
  (+ merged copy for multi-part) + headroom, with a clear
  "need X, Y free" error.
- **Duplicates:** same URL + file name already active/paused/completed/
  failed prompts resume/open/re-download/cancel (both entry points:
  page downloads and the media sheet). Re-download forces a fresh task.
- **Connection recovery:** bounded per-part retry with exponential backoff
  (progress-making attempts don't burn the budget); connectivity loss
  auto-pauses as Waiting-for-network and resumes when a network returns.
- **Notifications:** progress with Pause/Resume + Cancel for the primary
  download; interrupted notification with Resume/Cancel; completion with
  Open/Share, per-task ids so completions don't overwrite each other.
- **History:** open/share (existing), detail with SHA-256, rename
  (MediaStore DISPLAY_NAME / file rename), delete file + record vs
  remove-record-only, missing-file state shown. Wi-Fi-only, schedule,
  speed limit, type folders, pause/resume-all, search/sort unchanged.

### Advanced Tab Manager

- **Pin tabs:** Pinned section at the top of the overview, pin icon on the
  card, persisted in the session (and instance-state bundle), survives
  close-all and close-others. **Private tabs cannot be pinned** — a pin
  must persist to survive, private tabs must never persist.
- **Duplicate tab** (existing action; copy joins the same group, unpinned).
- **Search open tabs** by title/URL in the overview.
- **Multi-select** (overflow or long-press action): bulk close (explicit
  selection closes pinned too) and bulk move-to-group; single
  move-to-group action including No group / New group. Private tabs are
  skipped for grouping.
- **Named sessions:** save current normal tabs under a name (max 20, per
  profile namespace, private tabs excluded), list/restore/delete; restore
  appends lazily (`pendingUrl`, loaded on first select) within MAX_TABS.
- **Close duplicate tabs:** one copy per URL stays (pinned keeper
  preferred, pinned never closed; private duplicates only match private).
- Lazy restoration and hibernation (max ~5 live normal WebViews, private
  exempt) unchanged; searching/selecting never loads tabs.

## Phase 4 — Smart Web Experience (v1.0.9)

### Smart Reader
- Existing extractor upgraded: author fallbacks (`rel=author`,
  `itemprop=author`, byline classes), date fallbacks, hero + inline images
  with captions (existing), ads/nav/clutter stripped by the heuristic.
- Visible-text fallback (`ReaderExtractor.FALLBACK_SCRIPT` +
  `ReaderLogic.fallbackArticle`) when no article structure is found; the
  reader document labels it "Simplified extraction". Too little text still
  shows the plain unavailable message.
- Display settings persisted in `mt_reader`: font size, line spacing
  (1.30–2.20), reading width (480–900px), light/dark/sepia theme.
- Saved articles (`SavedArticles`, per-profile namespace, max 100, one
  prefs entry per article): save from Reader, list/open/export/delete from
  menu or Settings. Private-tab articles are never saved. Share link /
  share text / export `.txt` to Downloads / PDF via existing print path.
  Reading time shown in the reader header.

### Smart Translation
- `TranslateController.Provider` interface. Implementations:
  LibreTranslate-compatible endpoint configured by the user in Settings
  (endpoint + optional API key stored locally, never hardcoded) and the
  Google Translate web fallback (previous behaviour, now consent-gated).
- Page translation collects visible text nodes in JS (cap 400 nodes /
  30k chars, script/style/code/form skipped), batches through the
  provider, replaces node text in place so links/formatting survive, and
  keeps originals for Show original. Any provider/network failure leaves
  the page untouched. Dynamic/SPA content added after translation is not
  re-translated until the user runs it again.
- Language detection: html `lang`, then Unicode script ranges, then Latin
  stopwords (`TranslateLogic.detectLanguage`); provider auto-detect
  (`source=auto`) when local detection is unsure.
- Selected-text translation from the menu; target language picker
  (44 languages incl. Bangla/English/Hindi/Arabic); local history
  (per profile, max 50, clearable).
- Privacy: explicit consent dialog before the first upload to a provider
  host, remembered per host for normal tabs; private tabs ask every time
  and never write history. Nothing is uploaded silently.

### Web App Manager
- Manifest detection on page finish (`link[rel~=manifest]`, cached on the
  tab; menu Install item highlights when present), fetch + parse
  (`WebAppLogic`: name/short_name/start_url/scope/display/theme/icons,
  best-icon pick), install card with name/icon/start URL/display mode.
- Save + pinned Android shortcut (`ShortcutManagerCompat`) opening
  MainActivity with web-app extras: standalone-like minimal chrome (top
  bar hidden), navigation outside the manifest scope opens a normal tab
  (server redirects out of scope stay in-tab — WebView limit).
- Manager list (menu/Settings): open, re-pin, rename (shortcut label
  updated where the launcher allows), remove (shortcut disabled).
- **Not a native PWA install**: no service-worker isolation guarantee;
  storage is the active browser profile's, shared with normal tabs. The
  install card and manager state this verbatim.

## Phase 5 — Final integration and polish (v1.1.0)

- Design system unified: dark background `#101010`, surface `#1C1C1C`,
  lime accent `#C6FF00` (light theme: darker lime `#4D7C0F` for contrast),
  20dp card / 24dp sheet radius (`UiTokens.RADIUS_CARD/RADIUS_SHEET`,
  `dimens.xml`, Material shape appearances), subtle dividers. Applied via
  `values-night/colors.xml` + `UiTokens` so home, menu, settings,
  downloads, tabs, DevTools, scripts, storage, privacy, profiles, reader,
  translation and web apps share one palette; tab switcher (always dark)
  uses the same tokens.
- Floating bottom navigation: browsing toolbar and home bottom nav are
  floating pills (`bg_floating_nav`, 28dp radius, margins, elevation);
  toolbar-top mode keeps the pill under the address bar.
- Menu regrouped Page / Browse / Tools / Privacy & data / Settings so
  advanced tools stay separate from normal browsing; item inventory
  unchanged (29 + page items), Settings remains the canonical home for
  configuration, menu entries are shortcuts.
- `UiTokens` gained background/surface colors and loading/error state
  components alongside the existing empty state.
- Performance audit: executors are bounded (single/fixed 2–4) everywhere;
  no cached/unbounded pools; no static Activity/WebView/Context fields
  (only a static Intent in PlaybackService); JS injection is gated
  (inspector hooks in the shared bridge, userscripts only when enabled and
  matching); large JSON rendering is lazy/chunked, download lists are
  RecyclerView-backed. Dependencies unchanged (appcompat, material,
  recyclerview, swiperefreshlayout, okhttp, media3, webkit) — all in use.
- `FEATURE_TEST_REPORT.md` records per-feature test evidence and what is
  NOT device-tested; nothing is marked complete on static evidence alone.

## Stealth Mode (v1.1.2, media-only since v1.1.3)

Global persistent toggle (`StealthMode`, own SharedPreferences file so it
cannot change with profile switches; menu Privacy & data + Settings switch,
lime ghost chip in the top bar while on). ON disables ONLY the MediaSniff
engine; Developer Tools stay fully on:

- The injected hook is the inspector-only variant
  (`MediaBridge.script(false)`): fetch/XHR/JSON.parse/atob/CryptoJS/
  WebCrypto capture keeps working, but there is no media scan, no media
  observers, no MPD polling and no EME/SourceBuffer media hooks. The
  document-start handler is swapped on live WebViews
  (`WebViewFactory.registerHookScript`) so the next navigation gets the
  right variant.
- The `MTMedia` interface stays exposed for DevTools; its media report
  methods no-op via the native stealth guard and the bridge's sniffer
  target is detached (`detachMedia`), while inspector/resource targets
  stay bound.
- Loaded pages get a media kill-switch (`window.__mtmKillMedia`): stops
  media observers/timers, restores EME/SourceBuffer/history originals
  where our wrapper is still installed, deletes the media markers.
  Inspector wrappers are untouched, so DevTools capture has no gap and
  nothing double-wraps. Toggling off re-installs the media parts into the
  loaded page (`window.__mtmMediaOn`); no reload either way.
- `shouldInterceptRequest` skips media URL monitoring but keeps
  inspector/resource recording and AdBlock interception. Sniffers are
  disabled + reset (pending probes self-discard via generation), captured
  media/ClearKeys cleared, floating button hidden, media list / Capture
  media show a disabled-by-stealth message. DevTools (incl. Page
  resources) open normally; their Media tab shows the stealth empty state.
- `WebView.setWebContentsDebuggingEnabled(false)` at app start and on
  every toggle; remote debugging is never enabled in any build type.
- Honest limit: because DevTools stay on, the inspector hook script and
  the `MTMedia` interface are still present in pages, so a website can
  detect those; stealth removes only the media-sniffing surface. UA/
  WebView fingerprinting also remains possible. AdBlock cosmetic/
  scriptlets and user-installed userscripts are separate user-controlled
  features and keep working.
