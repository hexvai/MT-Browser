# MT Browser feature test report (Phase 5, v1.1.0)

Honesty rule: a feature is **not** marked complete on static/unit evidence
alone. "Device-tested" below means only what the user has actually confirmed
on a phone in this project history; everything else is listed as owed.

## How each feature was tested

| Feature | Unit tests | Static / harness | Device-tested |
|---|---|---|---|
| Navigation, tabs, groups, pin, sessions | tab logic tests | code audit, builds | Partly (launch crash fix confirmed 2026-12-27; pin/search/bulk/sessions NOT) |
| AdBlock engine | filter/PSL/removeparam/badfilter tests | rule-matching audits | No (blocked counts on real sites owed) |
| Media sniffer + player | grouping/dedupe/live/MPD tests | JS harness | No (live HLS, player controls, PiP owed) |
| Downloads | range/ETag/resume/duplicate/integrity tests | DB migration audit | No (kill-mid-download resume owed) |
| Developer Tools (Network/Decryption/JSON/Source/Media/History) | inspector logic/tools tests | node JS harness (hooks, origin, crypto, key never reported) | No |
| Userscripts | metadata/match/connect tests | node matcher harness | No (real .user.js install owed) |
| Website Data (cookies/storage/IndexedDB/cache) | cookie parse/delete/masking tests | no-Log audit | No |
| Profiles + Privacy Dashboard | namespace/third-party/aggregation tests | MULTI_PROFILE binding audit | No (login isolation between profiles owed) |
| Reader + Saved articles | extraction/stats/save round-trip tests | JS syntax check | No |
| Translation | language-detect/provider wire-format tests | JS apply harness | No (real provider endpoint owed) |
| Web Apps | manifest parse/scope tests | shortcut intent audit | No (launcher pin owed) |
| Private browsing | profile scoping tests | storage audit | No |
| Phase 5 design (lime/dark/pill menu) | — | resource linking, lint | No (visual check owed) |
| Stealth Mode (v1.1.2) | gating logic unit tests; node harness: hook wrap → kill-switch restores fetch/JSON.parse/atob/XHR, markers deleted, no reports after kill, re-inject works | debug+release+AAB builds, lint | No (toggle on loaded video page, next-navigation cleanliness, chip/menu/settings state owed) |

## Automated results (this build)

- Unit tests: see TESTING.md / commit message for the exact count.
- Gradle assembleDebug + assembleRelease: successful (memory-tight route).
- Lint: run in Phase 5; error/warning counts in TESTING.md.
- JS bridges: R8 mapping keeps @JavascriptInterface names unobfuscated.
- API 24 audit: 26 explicit SDK_INT guards; no java.time / List.of / record /
  var usage in app code; minSdk 24, compile/target 34. Not run on an
  API 24 device/emulator — compatibility is by audit, not execution.

## Known limitations

- WebView intercept cannot expose response status/body for non-JS requests;
  DevTools labels those entries accordingly.
- Decrypted plaintext only when site JS decrypts via hooked APIs
  (JSON.parse/CryptoJS/WebCrypto/atob); workers/WASM/custom crypto are
  labelled "not accessible". Correlation is time-based.
- Cookie attributes (expiry/Secure/HttpOnly/SameSite/path) are not exposed
  by CookieManager; no global cookie enumeration exists.
- Profile cookie/storage isolation needs a Chromium 113+ WebView provider
  (MULTI_PROFILE); older providers share cookies/storage and the UI says so.
- Userscript GM subset only; document-start origin rules are host-granular.
- Translation needs a user-configured provider (or Google web fallback);
  page text is uploaded only after consent, never silently.
- Web Apps are pinned shortcuts with standalone-like chrome, not native PWA
  installs; no service-worker isolation, storage shared with the profile.
- Download SHA-256 unavailable for downloads completed before v1.0.8.
- AdBlock filter lists and downloads are shared across profiles.
- Stealth Mode cannot un-inject an already-loaded page without reload: the
  kill-switch restores originals and no-ops remaining hooks, and the fully
  clean state applies from the next navigation. It does not prevent
  fingerprinting via UA, WebView features or timing.
