# MT Browser — Audit, Bug Fix & UI/UX Modernization Report

Version: 1.0 (versionCode 1) → **1.1 (versionCode 2)**
Package: `com.mt.browser` · minSdk 24 · targetSdk 34 · compileSdk 34

## Headline finding

**The uploaded project did not compile.** `dialog_settings.xml` contained only a
header and an empty container, while `MainActivity` referenced ~20 settings view
IDs (`settingsAdblock`, `settingsHostInput`, `settingsAcceptCookies`, …) that
existed in no layout — 22 compile errors, and the Settings screen would have
been blank. The full settings UI was rebuilt (see below) and the project now
builds clean: debug APK and signed, minified release APK.

Other build blockers fixed: `gradle.properties` hard-coded a Windows JDK path,
`local.properties` (Windows SDK path) was inside the zip, compileSdk 35 with
AGP 8.1.4/Gradle 8.0 mismatch, unused ConstraintLayout dependency, RecyclerView
used but undeclared (transitive only), release minify/shrink off, empty
ProGuard rules (JS bridge would have been obfuscated away).

## Critical / high bugs fixed

### Security & privacy
- **Intent injection**: any web page could use `intent://` URIs to launch
  arbitrary exported components of other apps with attacker extras/grant
  flags. Component/package/selector/grant flags are now stripped, schemes
  allow-listed (http/https/tel/mailto/geo/market), `browser_fallback_url`
  honoured.
- **Error-page XSS**: `escapeHtml()` was a literal no-op and the error page
  loaded in the failing site's origin (cookies + JS bridge available). Real
  escaping now, null base origin, Retry/Home are plain links, network error
  codes use real `WebViewClient.ERROR_*` constants (previously every error
  showed "unknown").
- **HTTP error pages destroyed**: every main-frame 4xx/5xx was replaced by the
  app error page, killing real 404/403/login pages. Server pages are kept;
  only network failures get the app page. SSL errors cancel before showing
  the page (never proceed — unchanged).
- **Hardcoded Google consent cookie** forced on every WebView regardless of
  cookie settings/private mode — removed.
- **Mixed content** `COMPATIBILITY_MODE` → `NEVER_ALLOW`; filter-list sources
  must now be https with a host and no credentials (they feed document-start
  scriptlets into all origins); custom blocked-host input validated as a host.
- **Private tabs leaked**: they were saved in instance state and restored as
  normal tabs (history then recorded). Private tabs are now never persisted;
  closing one no longer wipes shared cookies for normal tabs (CookieManager
  is process-global); origin storage cleared with a real origin.
  Note: WebView cookies/storage remain process-global, so private mode is
  "no history + no restore + no third-party cookies", not full isolation —
  true isolation needs WebView profiles (future work).
- **Backup leak**: `allowBackup=true` with template stub rules backed up
  download prefs containing session cookies and signed URLs. Now
  `allowBackup=false`, all domains excluded in both rule files, and the
  download engine no longer persists cookies at all.
- **Cookie/credential leaks**: download cookies no longer leak across
  cross-host redirects (network interceptor strips Cookie/Authorization);
  system-download fallback sends cookies only to https; referer sent to the
  player is origin-only and same-host only; site-cookies dialog masks values;
  clipboard copies are marked sensitive (API 33+); logs print host only.
- **JS bridge spoofing**: media/DRM reports are gated on the sniffer being
  enabled, frame-host checked, length-capped, oldest-evicted instead of
  hard-stopped, and a captured key can never overwrite an existing key.
- **Address bar**: `javascript:`/`data:`/`file:`/`intent:` typed or bookmarked
  are never executed; localhost/LAN IPs use http (router pages work);
  external VIEW intents validated to http/https.

### Broken features
- **Settings screen rebuilt** (was empty + uncompilable): ad blocking, filter
  lists + strength, blocked hosts, cookies (accept/third-party/DNT/clear on
  exit/site cookies), history/cache/cookie clearing, downloads + connections,
  floating media button — grouped sections, 48dp targets.
- **Camera/mic/location could never be granted** — permissions were requested
  at runtime but never declared in the manifest. Declared now (+
  `uses-feature required=false`), prompts only from the active tab's origin,
  pending requests are denied before being replaced (no hung sites).
- **Find in page** cleared its own highlights on dismiss and had no next/count.
  Now: count toast, Next button, highlights cleared only on close.
- **"Clear cookies on exit" and DNT were placebo switches.** Both implemented
  (exit path + DNT header on navigations/downloads).
- **Appearance was a stub** ("Dark · MT Browser"). Real System/Light/Dark
  picker, persisted, applied before first frame.
- **Background/home tabs kept playing** audio/video and camera. Tabs now
  pause/resume on switch, home, and app background; all tabs pause in
  `onPause`.
- **Renderer crash recovery** lost sniffer/scriptlets/desktop-UA/private
  flags and kept a dead view if no tab matched — all restored/cleaned.
- **Restore thundering herd**: up to 20 WebViews loaded at once, start tabs
  loaded invisibly. Now lazy restore (active tab only; others on first
  select), private tabs excluded, desktop-site restored.
- **Popups**: non-gesture (ad) popups silently consumed the 20-tab budget —
  blocked with a toast. Tab-limit failures now always toast; external links
  at the limit load in the active tab.
- **Downloads**: cancel during merge/save was ignored and flipped back to
  Completed (file appeared anyway); multi-part progress counter race;
  range-fallback raced still-running part threads; probe burned single-use
  URLs and merged parts from different file versions (now final URL +
  ETag/Last-Modified + If-Range); unbounded thread pools (now 3 tasks /
  16 parts, rejection-safe); a lying server could fill the disk (byte caps);
  MediaStore saves could silently land in app-private storage or stay
  invisible-pending (now hard failure with visible error); MIME parameters
  stripped; byte-aware filename truncation.
- **Player**: cross-protocol redirect credential downgrade off; fallback
  chain no longer strands on wrong MIME; resumes after Home/switch; ClearKey
  hex validated; signed URL redacted on error screen; live streams don't
  restore a saved position. **Invisible retry button** (white text on
  transparent) fixed.
- **Page Source** showed escaped JSON, blank on failure, copy/share enabled
  before load — decoded, capped at 200 KB, actions gated, share guarded.
- **Bookmarks**: Add now prefills the current page; "bookmark this page" in
  the menu; list shows host; scheme allow-list; honest error toast.
- **History**: title race fixed (reset on page start), SPA navigations
  recorded, search debounced, delete always visible (TalkBack), orphan day
  headers cleaned, clear-range keeps the sheet on Cancel.
- **Tabs dialog**: closing a tab no longer dismisses the dialog, private tabs
  badged, adapter bounds-guarded.
- **Floating media button**: long-press reset was unreachable (touch handler
  consumed it) — implemented; position restore no longer busy-loops.
- **Go button** is now Stop while loading; progress syncs on tab switch;
  URL bar shows host first instead of scrolling to the end.

## UI/UX modernization
- Design tokens: primary darkened for contrast in light theme, lighter
  primary + dark on-primary at night; shared Material styles for buttons
  (48dp, 12dp corners), text inputs, switches, progress, dialogs (24dp
  corners) and bottom sheets (24dp top corners) in both themes; ripple color.
- Touch targets raised to 48dp across downloads, dialogs, media/history/
  filter rows; text below 12sp raised (badges 10sp min); bottom-nav labels
  12sp; hardcoded strings moved to resources; download empty state gets a
  title + subtitle; player error card rounded with scrim title; divider
  under the browser top bar; progress bar 3dp.
- Menu: page tools (share/find/translate/source) only act while browsing;
  Desktop Site is a real toggle showing state; toggle rows expose on/off
  state to TalkBack; add-bookmark tile labelled.
- Dead resources removed (4 layouts, 7 drawables verified unreferenced).

## Performance
- Cosmetic CSS injected once per page (was twice); history search debounced;
  download list listener only while resumed + refresh throttled; system
  download query filtered/sorted/capped; notification updates via `notify()`
  instead of repeated `startForeground()`; bounded download executors;
  lazy tab restore; background WebViews paused; release minify +
  resource shrinking on.

## Build / tooling
- AGP 8.1.4 → 8.5.2, Gradle wrapper 8.0 → 8.9, compileSdk 35 → 34
  (matches targetSdk), AppCompat 1.7.0, Material 1.12.0, RecyclerView
  declared, ConstraintLayout removed, Windows paths removed from
  `gradle.properties`/`local.properties`.
- Release signing via optional gitignored `keystore.properties`
  (storeFile/storePassword/keyAlias/keyPassword) — see `app/build.gradle`.
- ProGuard: keep `@JavascriptInterface` bridge methods, Media3/OkHttp rules.

## Verification
- `assembleDebug` — **BUILD SUCCESSFUL**, debug APK 9.7 MB
  (sha256 `2d0f467e89cd63a4a4fce6cd94092b8d3974c7bcc40e205b9b664a7df49a78fe`).
- `assembleRelease` — **BUILD SUCCESSFUL**, signed with the MatchSync JKS
  (signer `CN=MatchSync, O=hexvai, C=BD`, cert SHA-256
  `8b4f88b89ac804ce9fe093846477dbe79894ddd0c933495f001b327b60f7d7c1`),
  minified + shrunk, release APK 3.7 MB
  (sha256 `24c7c96f65396814f4fac0f11cc31c855809f4e5e71ed46b32040871d7b2fe76`).
  Package `com.mt.browser`, versionCode 2, versionName 1.1, minSdk 24,
  targetSdk 34 (verified with apksigner + aapt2).
- `lintDebug` — **0 errors, 183 warnings** (mostly UnusedResources,
  PluralsCandidate, Overdraw; the 8 original errors — NewApi x2,
  UseAppTint x6 — were fixed).
- Download/player/sniffer files additionally compile-checked with `javac`
  against android-34 and the bridge JS validated with `node --check`.
- **Not verified**: on-device behaviour (no device here) — WebView playback,
  downloads against real servers, permission prompts, private-tab behaviour
  and the rebuilt Settings screen need a phone test.

## Remaining / known limits
- Private tabs are not fully isolated (process-global CookieManager/storage);
  WebView multi-profile support would fix this properly.
- No download pause/resume across process death (interrupted downloads fail
  and can be retried; retry re-fetches cookies).
- `usesCleartextTraffic=true` kept deliberately so http sites open; mixed
  content on https pages is blocked.
- targetSdk stays 34; moving to 35 needs the dataSync FGS 6h timeout
  (`onTimeout`) handling and edge-to-edge review.
- MainActivity is still one ~4,600-line class; splitting tabs/menu/settings
  into separate classes is recommended future refactoring (not done here to
  avoid breaking working behaviour).

## v1.2 hotfix (2026-12-15, user-reported)
- **3-dot menu crash**: `Theme.MTBrowser.BottomSheetDialog` contained
  self-referential attrs (`colorSurface`/`colorOnSurface` = `?attr/` themselves),
  added during UI modernization — resolving the bottom-sheet theme crashed.
  Removed in light + night themes.
- **Media sniffer icon not showing on video**: floating button was hidden
  behind the fullscreen container and reports from cross-origin embedded
  players were dropped. Button now stays visible/on top in fullscreen,
  visibility refreshes when media is captured, embedded-player reports are
  accepted, and renderer-crash recovery rebinds the sniffer to the bridge.
- **New logo**: blue-gradient globe + amber play triangle — adaptive icon
  (foreground/background vectors), legacy mipmaps, round icon, and home-screen
  logo all replaced (was the default Android robot launcher icon).
- Version 1.2 (versionCode 3), release signed with MatchSync JKS.

## v1.3/v1.4 (2026-12-15)
- v1.3: floating sniffer button position was computed while GONE (width 0),
  parking it off the right edge; now guarded + pulled back on screen on show.
- v1.4: screenshot-style chrome — top bar shield (adblock toggle) + page
  title (tap to edit address) + refresh; bottom toolbar while browsing:
  back / forward / home / tab-count box / menu. Home screen keeps its
  bottom navigation. Version 1.4 (versionCode 5).

## v1.5 (2026-12-15)
- User-supplied M-globe logo set as launcher/round/adaptive/home logo.
- Same header (shield/title/refresh) + footer (back/forward/home/tabs/menu)
  chrome, same size/style, on home and browsing screens.
- Menu redesigned like reference: 5-column outline-icon grid, 3 pages with
  dots (Night mode/Bookmarks/History/Downloads/Incognito; Share/Add
  bookmark/Desktop/Tools/Settings; tools + more pages), power + close row.

---

# Phase 6 hardening audit (v1.1.1, vc264)

Static audit + unit tests + builds only. No device/emulator test was run;
nothing below claims otherwise. See FEATURE_TEST_REPORT.md for the
per-feature evidence table.

## Findings fixed
- **API 24/25 crash risk:** `InspectorLogic` used `java.util.Base64`
  (API 26+) for Base64 response decoding — replaced with a pure-Java
  decoder. Found by lint `NewApi`.
- **Lint errors (11 → fixed):** Base64 NewApi ×2, `SessionResult`
  wrong constant (now `SessionError.ERROR_NOT_SUPPORTED`), player
  resize-mode constant mapping, `android:tint` → `app:tint` ×7.
- **Listener leak:** main menu added an `OnLayoutChangeListener`
  capturing dialog/host on every open and never removed it; now removed
  on dismiss.
- Phase 5 design unification (see ARCHITECTURE.md) landed in v1.1.0;
  this release is hardening only, no new features.

## Security audit (verified in code)
- SSL: no `SslErrorHandler.proceed()` anywhere; always `cancel()`,
  error page only for tracked main-page URL.
- File access: `setAllowFileAccess(false)` +
  `setAllowContentAccess(false)` on browser and reader WebViews;
  mixed content `NEVER_ALLOW`; reader JS/storage disabled.
- URL/intent: `javascript:`/`file:`/unknown schemes blocked with a
  toast; `intent://` parsed with component/package/selector stripped,
  grant flags removed, data-scheme allowlist; external schemes limited
  to tel/mailto/sms/geo/market.
- JS bridges: origin validation + size caps (inspector), token-gated
  userscript bridge re-validating master switch/enabled/grant/match/
  private opt-in per call, @connect allowlist, credential headers
  stripped, no cookies on GM_xmlhttpRequest.
- Logs: no cookie/token values logged; URL capture logging is
  `BuildConfig.DEBUG`-gated (stripped in release by R8).
- Manifest: `allowBackup=false`; exported only MainActivity (launcher/
  VIEW) and PlaybackService (media session); download/boot receivers
  not exported / system-only. Cleartext traffic stays enabled for
  LAN/router admin pages (HTTPS-first upgrades public HTTP).
- Permissions: camera/mic/location requested at runtime only when a
  page asks, via the site-permission manager.

## Stability / performance audit
- Renderer crash recovery present (`onRenderProcessGone` rebind);
  tab hibernation caps live WebViews; session restore is lazy.
- Executors bounded everywhere (single / fixed 2–4); no cached pools;
  OkHttp clients all have connect/read/write timeouts.
- No static Activity/WebView/Context fields (one static Intent in
  PlaybackService). Download receiver + poll callbacks unregistered in
  `onDestroy`; inspector live-poll stops when the dialog closes.
- Large JSON: lazy tree + chunked pretty/raw; inspector/download caps
  documented in ARCHITECTURE.md.

## Compatibility
- minSdk 24 / target 34. 26 explicit `SDK_INT` guards; no java.time,
  `List.of`, records or `var` in app code. WebKit features
  (MULTI_PROFILE, DOCUMENT_START_SCRIPT) feature-checked with fallbacks.
- Resources: values + values-night, drawable-night, density buckets;
  no layout-land (responsive code paths + configChanges handling).
  Portrait/landscape and API 24 execution were NOT device-tested.

## Builds
- assembleDebug, assembleRelease, bundleRelease (AAB), lintDebug.
- Lint after fixes: 0 errors, 268 warnings (mostly
  UnusedResources/RequiresFeature/PluralsCandidate) — see TESTING.md.
- Unit tests via JUnitCore against debug classes (Gradle test worker
  is unreliable in this sandbox).

## APK / AAB
- APK: `MTBrowser-v1.1.1-release.apk` — install directly / update in
  place over v1.1.0 (same MatchSync signer).
- AAB: `MTBrowser-v1.1.1-release.aab` — for Play Console upload; not
  directly installable. Signed with the same release key.
- Only the latest APK is kept in the delivery folder (user rule).

## Limitations (unchanged)
See FEATURE_TEST_REPORT.md "Known limitations".
