# CI and independent releases

This repository runs UI/source tests first.
Only a successful `checks` job permits Android setup and the APK build.
Browser suites stop at the first failure; opt in to collecting every suite
with `MOBILE_CODEX_COLLECT_ALL_LAYOUT_FAILURES=1` for manual diagnosis.
Android tasks stop on failure too; report uploads are the only always-run steps.

The workflow builds and publishes the checked-out main-branch commit after full
validation, for both pushes and manual runs. Release tags, assets and notes
belong to the repository where the workflow runs. Builds do not need a GitHub
OAuth application variable.

The public workflow does not enable private testing or publication. A separately
maintained private checkout of these workflows must explicitly opt in by setting
`MOBILE_CODEX_PRIVATE_REPOSITORY` to its own repository path in its own Actions
variables. Private PR builds still require a same-repository PR and independently
verified private visibility before any publication.

Prepared runtimes and corresponding-source archives use exact content keys.
Native/package inputs and packaging scripts are part of those keys. Prepared
runtime validation still runs on cache hits. Gradle's dependency/build caches
are reused. A cache miss still needs the full preparation and has no promised
completion time.

Normal releases upload APK/source bytes to Releases only, not duplicate Actions
artifacts. Explicit `apk_only` manual runs retain one uncompressed test artifact,
still require UI/source checks, skip Android unit/lint suites, and never publish.
Pull requests keep validation/build checks and never sign or publish releases.

Published release versions remain immutable. Bump the version for a new release;
do not replace an existing official APK to repair CI or UI changes.

Production builds use `assembleRelease` with debugging and minification disabled.
`PRODUCTION_APK` names the unsigned release APK explicitly; signing preserves the
original certificate. Preparation checks manifest flags, exact package/ARM64/minSdk,
checked-out version, published versionCode, signer, size and SHA-256. Publication
rechecks the exact output APK against that manifest. Neither signing nor update
preparation has a default debug APK path. Test APK creation does not establish
device, upgrade or runtime smoke success.

A push that only fixes Android test sources can reuse a completed main-branch
UI/source checks job. The gate compares the Git blob identities of all checked
inputs and the exact checks-job commands, and verifies that the original JS,
Python and browser steps succeeded. PRs cannot reuse results. Android tests,
Gradle build, lint, signing and release validation always run again. The small
reuse gate and its regression tests run every time; their routing files and this
CI document are excluded from the UI input fingerprint. A reused job cannot be
used as evidence for another reuse: the original successful validation steps
must still be present.

Native Java source changes retain the browser result only: browser fixtures mock
the native bridge, so their input fingerprint excludes Java sources. JS/source
and Python checks still run for native source changes, and Android validation
checks the actual packaged asset route. Any web asset or browser harness change
invalidates browser reuse.

Actions history cleanup runs after Android runs complete and daily. It keeps only
active runs, the newest completed run of each workflow on each branch (the latest
result, or the failure to diagnose) and the latest successful browser evidence needed
for reuse. Every other run is deleted with its artifacts, so old screenshots and test
APKs do not fill the Actions storage quota. Cleanup changes
are maintenance-only; publish them with `[skip ci]` to avoid restarting Android
release work. The one-time maintenance branch runs cleanup without an APK build
and removes itself afterward.

## Automatic Codex runtime updates

`.github/workflows/runtime-update.yml` looks every day for a newer Codex in the package index of Termux, which builds it for Android. If there is one, `tools/update_runtime.py` pins it and the OpenSSL it uses by SHA-256 in `tools/runtime-lock.json`, updates the version in the notices, and opens a PR from the `runtime/codex-<version>` branch. It never merges automatically. `tools/prepare_runtime.py` refuses a package whose layout it does not know.

Termux only keeps the newest packages. Once it moved on, a build without the cached runtime needs that PR.

A PR opened with the default GitHub token does not start other workflows, so the same job runs `Android APK` as `apk_only` on that branch. Check the run's `mobile-codex-test-apk` on a device before merging. Creating the PR requires "Allow GitHub Actions to create and approve pull requests" to be enabled under Actions → General → Workflow permissions in the repository settings.
