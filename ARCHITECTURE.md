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
