# Android developer tools bundle

0.1.7 includes Python 3.14.6, Node.js 24.18.0, Git 2.55.0, npm 11.19.1 and pip 26.2.1
in the ARM64 APK, shared by Codex and the terminal.
No separate Termux app, root access or executable download on first launch is required.
A version is not labeled as confirmed to run successfully on a physical device unless it has been.

## Packaging and installation

- `tools/devtools-lock.json` pins the `.deb` URLs, versions and SHA-256 hashes from the official
  Termux package repository, along with the source and build recipe commits. Normal builds do not
  automatically select the latest version.
- `prepare_devtools.py` checks checksums and ARM64 ELF files, and packages executables, shared
  libraries and Python extension modules as `lib*.so` files for Android to install.
  It does not run Debian install scripts or npm lifecycle code on the host.
- LIEF adjusts DT_NEEDED and SONAME to match the installed file names and changes the existing
  RPATH/RUNPATH. It fails if a dependent library is missing or if symbols required by the existing
  Codex libc++ are absent.
- `build_native.py` uses NDK r28c to build the npm/npx/pip command launchers and the script execution
  compatibility layer. It does not copy ELF files outside the APK libraries for execution or lift
  OS execution restrictions.
- `DevTools` verifies the SHA-256 of the payload ZIP, blocks path traversal, and then extracts it
  into a separate temporary directory. Only a completed version is activated, and symbolic links
  are repaired to match native library paths that change when the APK is reinstalled. User
  pip/npm install paths are kept separate.

## Supported scope

The target is general Python/JavaScript execution, standard libraries, npm scripts, compatible
pip/npm packages, and Git local repository operations and HTTPS transport. Git HTTPS authentication
requires user configuration. Certificate verification is never disabled. No SSH client, Perl,
compiler or JDK is bundled. Tasks that need additional tools, such as Git SSH transport, git-svn
and building native extensions, are therefore not guaranteed to work until separately supported.

Common shebangs for shell scripts, Python and Node are routed to the interpreters installed in the
APK. Complex unsupported `env` options are not silently dropped in a way that would change what is
executed. Symbolic link restrictions on shared storage, Python virtual environments,
platform-specific packages and long-running background execution need to be checked per device and
package. The execution check result in Settings only means that the check command itself
succeeded; it does not guarantee compatibility with every external package.

## Sources and redistribution

The licenses of the Termux ports and their upstream projects apply. The full package list,
binary checksums, original source URLs and checksums, and modification history are in the lock
and the generated manifest. Notices are included under `share/licenses/mobile-codex` in the APK
payload and under each package's `share/doc`.

When distributing the APK, also provide `artifacts/devtools-corresponding-source.zip`, generated
with `python3 tools/prepare_devtools_sources.py`, from the same location.
That bundle contains the pinned upstream archives, the Termux recipes and patches, and the app's
launcher and packaging sources. APKs, download caches and signing keys are never committed to Git.

The default Java package and app ID of this source project are `dev.mobilecodex.app`.
It installs separately from distributions with a different previous app ID, and the docs do not
claim that the same signature alone carries over existing app data.

## Verification boundaries

The host checks package integrity, ELF dependencies, APK composition, Java/DOM tests, the Android
build and lint. Linux CI also runs behavior tests of the execution compatibility layer compiled
for the host. These differ from results on ARM64 Android.
`DevToolsSmokeTest` is an optional device test that checks tool startup, a Git commit and an npm
script without login or network. If it was not run on a device, do not report it as run.
