# MT Browser testing

## Automated (run for every release)

- JVM unit tests: compile `app/src/test` against debug classes and run
  JUnitCore (Gradle `testDebugUnitTest` worker is unreliable in the
  sandbox cell). Covers filter engine, media dedupe/grouper, inspector
  classification/JSONPath/HAR/diff/filters/origin validation/capture
  labels/Base64 score, downloads sort, tab session, SSL logic, etc.
- Injected JS: extract `MediaBridge.script()`, `node --check`, plus a
  node harness with mocked fetch/XHR/CryptoJS/WebCrypto verifying capture
  payloads, frame origin/top flags, algorithm detail (lengths only),
  original behavior preserved, and key material never reported.
- Builds: Gradle `assembleDebug` + `assembleRelease` (memory-tight route:
  `--no-daemon`, 1 worker, `-Xmx768m`, local-maven init, IPv4, proxy env
  unset). Release APK verified with aapt (version) + apksigner (MatchSync
  cert) and ProGuard mapping checked for `@JavascriptInterface` names.

## Device tests owed (user tests on phone)

- Install over previous version; launch, navigation, tab switching.
- DevTools: Network capture on an API site, Response detail, Decryption
  tab on a CryptoJS/WebCrypto site, JSONPath, Source search/wrap/save,
  Media tab play/download/copy + ClearKey, History + HAR export.
- Menu shortcuts: View page source → DevTools Source; View page
  resources → DevTools Media; floating button → media sheet unchanged.
- Downloads, player playback, adblock, incognito, settings.
- Phase 3 downloads: kill app mid-download -> Interrupted + Resume
  (notification and list), auto-resume chip on/off, pause/resume/cancel
  from notification, completion Open/Share, duplicate prompt
  (active/paused/completed), detail SHA-256 copy, rename, delete file,
  missing-file state, airplane-mode mid-download -> waiting-for-network
  auto-resume, low-storage error, server-changed-file restart notice.
- Phase 3 tabs: pin/unpin + Pinned section, close-all keeps pinned,
  private tab has no pin action, search filter, multi-select bulk
  close/move-to-group, close duplicates, save/restore/delete named
  session (restore stays lazy), session restore keeps pins.
- Phase 4 reader: article page (author/date/hero), non-article page
  fallback note, Aa settings persist, save + reopen offline from Saved
  articles, private-tab save refusal, share text, export .txt, PDF.
- Phase 4 translation: set LibreTranslate endpoint, consent dialog,
  page translate + Show original, selected text, target picker,
  history + clear, provider down (page unchanged), private tab asks
  every time and writes no history, Google web fallback consent.
- Phase 4 web apps: manifest site Install card, Add to Home screen,
  shortcut opens minimal chrome, out-of-scope link opens normal tab,
  Exit web app mode, manager rename/re-pin/remove, non-manifest site
  message.

## Phase 5 (v1.1.0) checks

- Menu inventory before/after regroup: same items, new sections.
- Visual: dark #101010/#1C1C1C/lime, light readable, floating pill nav
  (bottom and toolbar-top), menu/settings/downloads/tabs/DevTools look.
- Lint + debug/release builds + full unit tests (counts in commit/report).
- Device tests still owed for every Phase 1–5 feature (see
  FEATURE_TEST_REPORT.md) — none marked complete without a phone test.
