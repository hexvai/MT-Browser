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
