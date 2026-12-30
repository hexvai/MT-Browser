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
