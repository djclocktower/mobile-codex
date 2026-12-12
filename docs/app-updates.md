# App updates and releases

Check the [latest public release](https://github.com/nokryong/mobile-codex/releases/latest) for the currently distributed app version and the scope of device verification.

When the official repository is used, the app automatically checks for updates at most once every 6 hours when it is opened or returned to. It only pre-downloads and verifies APKs on unmetered Wi-Fi. **Settings → Updates** shows the status and release notes, and you can also run **Check for updates** and **Download** yourself. A download can be cancelled while in progress; once complete, **Install update** opens the Android install confirmation screen. If the app is closed or the device interrupts the download, any leftover partial file is cleaned up on the next launch and the download can start again from the beginning. A completed APK is kept and verified again before installation.

If install permission is needed, **Allow installation from this app** opens Android settings; grant it yourself, come back and press the install button. The app never turns on the permission or installs automatically. Finish chat tasks, terminal commands and voice input before installing. Opening the install/settings screen stops phone automation and closes the floating window. Floating drafts are kept according to the existing retention policy.

## Release source

The default source is the public repository `nokryong/mobile-codex`. The app checks the 20 most recent releases through the GitHub Releases API without a login token. The repository can be changed in `owner/repository` format; changing it releases the previous repository's install candidate. When a different repository is selected, release checks and downloads are run manually. Automatic downloads are bound to the selected Wi-Fi connection and do not continue over cellular if Wi-Fi drops. This automatic check does not run while the app is closed.

The supported APK file name format is `mobile-codex-<version>-arm64.apk`. Versions are compared numerically, with support for `alpha`, `beta`, `rc` and their numbers. The GitHub asset's `digest` must contain a SHA-256, and the file must be 2 GiB or smaller. ZIP bundles, other architectures, draft releases and assets without a hash are never install candidates. When prereleases are excluded, both prerelease releases and prerelease APK names are excluded. Access denied, rate limits, response errors and no suitable asset are never shown as meaning the app is up to date.

If the current public release is older than the installed development version, the app says so. A release is published only when a main build of a new version succeeds through the Publish versioned GitHub release step. If the same version is already published, its files are skipped rather than overwritten.

## Verification and installation

- Downloads only go over GitHub HTTPS to the designated GitHub asset hosts, and redirects are checked too. Login credentials are never sent.
- The actual byte count and SHA-256 are compared with the GitHub asset information, then the APK's package name, increased versionCode, displayed versionName, minimum Android version and signature compatibility are checked.
- Right before installation the whole file is read again and the same verification is repeated. If the file has disappeared or changed, the install screen is not opened.
- A candidate is accepted only if the current signer set is identical, or if the current signer is included in the new APK's signing lineage for a single-signer app. Reverting to an older key is never automatically allowed. Final verification of the actual APK signature and key rotation permissions is done by the Android package installer.
- If the signature differs, the app explains that an update that keeps existing data cannot proceed. It never uninstalls the app or clears data. The APK must be built with a signing key compatible with the existing installation.
- The install file is kept in the app cache, and only that APK URI, with read permission granted, is passed to the installer. The file provider only exposes the update directory. While the install screen is open, replacing or deleting the download and changing the repository are blocked.

## Preparing a release

Build the APK with the existing signing environment variables. It needs the same key as the existing installation or a valid key rotation recognized by Android. Do not treat the debug CI key as a release key. Do not generate, replace or commit keys to the source repository.

```sh
python3 tools/prepare_update_release.py --build-tools "$ANDROID_HOME/build-tools/35.0.0"
```

After Android `apksigner verify` succeeds, the script reads the actual app ID, version and ABI with `aapt2` and creates the named APK, `.sha256` and `mobile-codex-update.json` in `artifacts/update`. The JSON records the version, size, hash and public signing certificate fingerprint. The app's download verification uses the GitHub asset's `digest`.

Main CI publishes the APK, checksum, metadata, corresponding source and licenses together in a per-version GitHub Release, and normal releases do not upload the same APK again as an Actions artifact. Only `apk_only` manual runs keep the **mobile-codex-test-apk** artifact for 7 days, and they do not publish a release. `prepare_update_release.py` prepares the files and `publish_release.py` handles uploading and publishing. The notes in `docs/releases/<version>.md` are placed at the start of the release body, so write that document as well when bumping the version.

## Actions signing

Pushes to `main` and manual runs use the repository Secret **`MOBILE_CODEX_SIGNING_JSON`**. After tests, the APK is re-signed with the existing key, checked against the pinned certificate SHA-256 below, and then the APK and update metadata are generated.

```text
f9a8d59abf5ab33b44879ade1b9500c385b2cf03e1cb17f94936eadb85337bd7
```

The Secret value is JSON with the following fields. `keystoreBase64` is the existing keystore file bytes encoded in Base64, and the rest are that key's credentials. Replace the example placeholders with real values and register it under the repository's **Settings → Secrets and variables → Actions → New repository secret**.

```json
{
  "keystoreBase64": "<base64-encoded existing keystore>",
  "keyAlias": "<existing alias>",
  "storePassword": "<existing store password>",
  "keyPassword": "<existing key password>"
}
```

The key and this JSON are never put in Git, the Actions cache or Artifacts. The Secret is passed only to the signing step, and the key file is created with permission 0600 in a temporary directory outside the checkout and cleaned up on both success and failure. Passwords are passed as environment variables, not command-line arguments. Only the certificate fingerprint is printed in public logs.

A missing Secret, format error, signing error or certificate mismatch fails the build and never falls back to another key automatically. `pull_request` runs do not receive the Secret; they only build and test, and do not upload installable APKs. Releases using the existing key are limited to code that has been reviewed and merged into `main`.

Even with the right key, the installed app's package name and version conditions must match. This setup does not revert the different package name of early versions or automatically migrate apps installed with an old temporary debug key.

## Tests and physical-device limits

Automated checks: numeric/prerelease version ordering, exclusion of other repository URLs, bad hashes and drafts, stream size/hash/cancellation, package/version/signature policy, APK checks against a mock PackageManager, rejecting installation after tampering, preventing file changes during installation, download recovery, FileProvider path scope, result races during settings changes, explicit install clicks, and progress/error text display. CI runs `apksigner verify` on the actual output APK.

Not verified on a physical device: the Samsung install permission screen, cancelling and retrying installation, a real update between two versions signed with the same key while keeping login and chats, real signing key rotation, and the app closing or running out of storage during a download. A successful mock package check does not replace this physical-device verification.

References: [GitHub release assets](https://docs.github.com/en/rest/releases/assets), [Android PackageManager](https://developer.android.com/reference/android/content/pm/PackageManager), [Android FileProvider](https://developer.android.com/reference/androidx/core/content/FileProvider).

## Automatic releases (0.1.12+)

`main` push/manual builds publish a new GitHub Release after UI/Python/Android checks, original-key signing, APK metadata verification, and source collection succeed. The workflow needs `contents: write`. Pull requests do not publish. `tools/publish_release.py` first creates a draft, uploads the APK, SHA-256, update JSON, GPL license, notices, and corresponding developer-tool sources, verifies asset names/sizes, then publishes. Alpha/beta/RC versions are marked as prereleases.

Published assets are immutable in this workflow: an existing version is skipped, not overwritten. Increment **both** `versionName` and `versionCode` in `app/build.gradle` (and matching npm metadata) before the next release. A rerun can finish an incomplete draft only for the same commit. Failed signing/build/upload steps never expose a partially uploaded public release. Public releases support the in-app updater; private-repository releases still require GitHub authentication to download and are not a supported in-app update source.

Rollback preserves app data: stop publication before a failed gate and fix forward with a higher versionCode after a published release. Do not uninstall, downgrade the installed data format, force-reset main, overwrite released assets, or delete migration backups as a rollback shortcut. For a project-state problem, retain the app's pre-migration registry/session backups and diagnose against copies before any user-approved restore.
