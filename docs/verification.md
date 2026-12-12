# Verification — current scope

This branch's app metadata is `0.3.7` (`versionCode 72`, ARM64, Android 10+). See the [release notes](releases/0.3.7.md) for changes and the widget device-testing limits. No additional physical-device testing was performed for this release preparation. The automated records below are historical entries for the versions named in their headings; they are not evidence of current physical-device behavior. Current release checks, Android tests, lint, build and signing results are recorded in the public [Android APK workflow](https://github.com/nokryong/mobile-codex/actions/workflows/android.yml). Published release availability is tracked in the public [Releases](https://github.com/nokryong/mobile-codex/releases) page. GitHub project sync, Chat mode switching and Pro consultation are removed. Project JSON transfer and historical messages remain available. The entries below describing removed features are historical.

Physical Android login, WebView behavior, SAF folder access, and device-specific performance remain outside this document's automated browser/build evidence unless an entry explicitly says otherwise. Do not treat an account-security or device-login prompt alone as a confirmed app defect; report the exact prompt and screen when opening an issue.

## 0.2.6-alpha.2 private Pro consultation

The composer offers Attach files and Ask Pro in its `+` menu. Ask Pro arms a removable draft flag; sending still uses the user's selected Codex model and settings. Codex prepares a focused question, invokes the Pro consultation tool once, and receives the reply as a tool result within its ongoing turn. The app also displays the review in the original local conversation. Selecting the menu item alone does not contact Pro.

Native request grants enforce one consultation per explicit UI request. Pending operations stay bound to their original account, workspace, local conversation and Codex turn. Success, failure, cancellation and timeout resolve the waiting tool call once; no fresh Codex turn is started to inject the response. Existing Codex threads retain their remote IDs and history. New threads use the native dynamic tool; existing threads use an app-owned MCP bridge because the pinned runtime cannot add dynamic tools through `thread/resume`.

The consultation payload is the exact prompt authored by Codex. The app does not collect AGENTS, project trees, Git diffs or local history for it, and adds no prohibition on ChatGPT-side connected tools. There is no automatic Pro file-query loop or automatic resend after an uncertain send. Consultations use dedicated web conversation metadata, so the first consultation starts fresh instead of inheriting the AGENTS and capability bans previously sent to direct Pro chats. Previously stored direct Pro messages and their web metadata remain readable and unchanged.

Full checks, Android unit tests, lint, signing and build run on the private PR through its own GitHub Actions workflow. A successful trusted private PR build publishes a private prerelease with a raw APK and separate corresponding-source assets. The job summary links the release. Public publication remains a separate action after device approval. Real authenticated Android WebView behavior and installation require the [device checks](releases/0.2.6-alpha.2.md).

Local verification on 2026-09-30: 275 JavaScript tests passed; 80 Python tests ran with 78 passing and two prepared-runtime checks skipped; all 268 Android unit tests in the initial full run passed, followed by nine MCP launcher/transport tests after the final environment fix and nine Engine consultation tests after separating legacy Pro web conversations. All six responsive browser suites passed, including actual compact-composer menu taps, keyboard dismissal, draft consumption, consultation status and the existing layout surfaces. The local Android lint task could not resolve uncached instrumentation dependencies in offline mode; the private workflow runs the complete lint and runtime packaging checks.

A disposable real app-server session with a local mock Responses backend also verified that adding the MCP configuration preserves an existing remote thread ID and saved history and exposes the consultation tool to the next model request. That supplementary test used host app-server `0.154.0-alpha.3` with no real model calls; the implementation's protocol support was checked against official pinned `rust-v0.155.1` source. The MCP launch explicitly inherits only the bundled Python/runtime bootstrap variables needed on Android; it does not change the user's saved MCP configuration.

## 0.2.6-alpha private candidate

Local source checks for this candidate:

- JavaScript/DOM and workflow checks: 258 passed (`npm test`).
- Python packaging, signing and workflow checks: 64 tests, 62 passed and 2 conditional checks skipped because the prepared Android runtime is not present locally.
- All six responsive browser suites passed, covering chat switching, text sizes, UI layout, character packs, project identity and spacing. The UI layout suite also checks Codex and Pro cancellation when focus leaves the composer.
- Added Android unit regressions for stale file requests, project changes during file approval, provider-normalized rename/move paths, and completed/failed/interrupted turn notifications. Android build, unit and lint results are provided by the private PR workflow; these are separate from local mock-bridge checks.

The private PR test APK is an artifact, not a published release. Installation, keyboard behavior, file-provider behavior and notification delivery still require the physical-device checklist in the [test notes](releases/0.2.6-alpha.md).

# Verification — 0.1.13 alpha

The top bar, input field, bottom sheets and light and dark themes were cleaned up. Android system bar and keyboard inset handling is still done by the existing native layout. Swipe-to-close starts only from the sheet handle, and handles short drags, cancellation and confirming unsaved instructions. Approval request windows do not get drag-to-close.

- UI DOM regression checks: 79. Includes protecting unsaved changes when closing a sheet, cancellation, synthetic clicks, keyboard operation, body scrolling and desktop exclusion.
- Actual Chromium rendering: widths 320/393/800/1280px, light and dark, a keyboard state with height reduced to 430px, sheet dragging and reduced motion. Checks horizontal overflow, overlap between the input field and header, and the minimum 44px touch area and overlap of input field buttons.
- Run: `npx playwright install --with-deps chromium`, then `npm run test:layout`. Results and screenshots are kept in `artifacts/ui-preview/` and in the Actions `check-reports`. The native bridge and chat contents are test data.
- The full Android build, Java/Robolectric, lint and original signing key verification are checked in the Actions run for that main commit.
- Real Samsung Keyboard animation, TalkBack gestures and blur performance on old WebViews were not checked by this browser test. When blur is unsupported, an opaque background is used.

# Verification — 0.1.11 alpha

Git execution error: [cause, fix and verification scope](git-runtime-fix.md). In the released APK, the cause was confirmed to be a mismatch in ELF version reference names, not a missing PCRE2 file. The version references are now changed as well, and an actual ELF recheck and a host execution check using the versioned library were added. The device Git PCRE2 check only compiles; actually running it on a phone needs to be checked separately.

In-app updates: [usage, release and verification scope](app-updates.md). Added checks for release selection and the prerelease filter, download size, hash and cancellation, package, version and signature compatibility, re-verification right before installation, FileProvider scope, UI progress state and the user install action. Unknown app install settings, package installation, signing key rotation and data-preserving updates on a real device were not run here. Full build results are in the GitHub Actions run for that main commit.

# Verification — 0.1.10 alpha

Main and floating voice input: [usage and verification scope](voice-input.md). Added checks for passing native recognition results, Activity recreation, per-chat preservation and waiting on phone automation, plus UI checks for preventing automatic sending, the selection range, project switching and duplicate recovery. Actual speech recognition accuracy, the Samsung voice service, the microphone permission screen and returning from an external app were not verified in this environment. Build and full check results are in the GitHub Actions run for that main commit.

# Verification — 0.1.9 alpha

Floating chat, additional instructions for the current turn, change comparison and file restoration: [usage and verification scope](floating-and-changes.md). Full check results are in the GitHub Actions run for that main commit. Overlays, the keyboard and operating other apps on a real Samsung device were not run in this environment. The records below are each the verification results of earlier versions.

# Verification — 0.1.8 alpha phone use

Added features and tests: [phone-use.md](phone-use.md). In this change's first CI run, 61 UI checks and 15 Python runtime and public source checks passed. Results for the latest commit, including the Android build, Java/Robolectric and lint, are in this change's PR Checks. Native phone tests run in the Robolectric environment on API 29/35. The 0.1.7 figures below are not results rerun for this version. Operating a real Android device has not been verified yet.

The CI debug APK is for build verification. To update over an existing installation, build with the same signing key as the existing app. This change does not add or replace signing keys in the repository.

# Verification — 0.1.7 alpha

Verification date: 2026-09-21. These are the automated check results for this version and screen review records from earlier versions.

| Check | Result |
| --- | --- |
| Android debug / instrumentation APK | Build succeeded; versionCode 8 / 0.1.7-alpha / ARM64 |
| Java / Robolectric | 55 passed, 0 failed or skipped |
| UI DOM | 59 passed |
| Runtime and public source checks | 14 of 15 Python checks passed; 1 Linux-only C check excluded on Windows |
| Android lint | 0 errors, 3 warnings |

0.1.7 added preparation and integrity checks for the Python, Node.js and Git bundles, safe ZIP extraction, removing project registrations while keeping chats and reconnecting, reconnecting after RPC shutdown, caching the tool list and restoring on failure, and displaying account usage limits. Exit diagnostics classify only known error patterns into fixed messages, and the raw stderr is not stored or displayed. All Java source sets and the app ID use `dev.mobilecodex.app`. The author in the README and app info is `nokryong`.

0.1.3 added checks for the actual native list call for an empty `@`, file display independent of slow app responses, folder browsing, `$` showing all skills, descriptions, empty states and errors, preventing selection during IME composition, and offline editing, save failure and override removal for custom instructions. It also checks migration of the existing home, preserving conflicts, preventing authentication restore after logout, and resuming the same chat on the server after saving instructions.

0.1.4 added checks for the chat icon switch applying immediately and restoring settings, preserving generated images, keeping icon nodes while streaming, and the hashes and pinned URLs of the 20 originals. A 390×844 dark theme chat and settings and a 1280×800 light theme settings screen were checked directly with a mock Android bridge. With icons turned off, 0 character DOM nodes, no horizontal overflow and no browser console errors were also confirmed. All web files and PNGs inside the APK match the source.

0.1.5 added the missing original PNGs 21–32 and per-message selection, for 32 in total. Names containing hyphens were fixed to open in WebView. The original hashes of all 32, opening every Android asset, blocking path traversal and the selection priority of the 12 additions were checked automatically. The screen structure was kept.

0.1.6 includes the code block, table, copy and chat management UI and the [review fixes](ui-ux-review-fixes.md). The feature fix commit passed 51 UI tests, 41 Java tests and lint, and after the release version change the APK was rebuilt with the designated signing key. Preserving table content and horizontal scrolling were checked on 390×844 / 1280×800 mock bridge screens.

Below are the existing regression items and signing policy that have been kept.

## Regression verification

- Saving, restoring and reconnecting project keys and migrating old-version chats, keeping chats for projects that lost folder permission, reading chats without the server.
- Separating drafts, attachments and model settings between general and project chats, switching projects during file selection, delivering duplicate selection results, cancellation and partial file failures.
- Preserving attachment originals and accessing them after resuming, building the actual `turn/start` input with `localImage`, file paths, `skill` and `mention`, and keeping the local chat and draft when sending fails.
- Whether a success response clears attachments added during sending, and whether model settings carry over to a chat created after the first send.
- API 29/35 container boundaries and opening/closing the IME, multiple image originals, gallery, zoom, saving, partial failure and restoring earlier image records.

The image checks run Robolectric's actual native decoder on API 29. The check SDK was changed because of a native graphics limitation of the pinned 4.14.1 on Windows API 35; no verification items were skipped and no results were mocked. See the related [Robolectric change](https://github.com/robolectric/robolectric/pull/9720). The image input fixtures are PNGs generated independently of the Android encoder.

The earlier browser screen reviews mocked the Android bridge. See the [pinned-version input protocol](input-protocol.md) and [how the developer tools are checked](android-devtools.md).

## Release files and signing

APKs and signing keys are not included in the source repository. The APK SHA-256 and certificate information for each release are managed together with that release's files. Signing uses the `MOBILE_CODEX_*` environment variables described in the README.

GitHub CI builds with the default debug key. Because the certificate may differ from APKs made with a separate release key, do not assume CI artifacts are for updating the existing app. Signing keys and passwords are never committed.
