# Handoff: Ensemble PC app on Windows

Written for a Claude Code session running on the owner's Windows PC, which has
none of the earlier conversation. Delete this file when the work is done.

## What the owner wants

Ensemble coordinates Codex, Claude and Gemini through the user's own
subscriptions. The PC version must be a one-file download and install with no
command lines for the user, and it must work on Windows. Work on branch
`claude/serene-brown-y4jlgn` only. Do not open a pull request or publish a
release unless the owner asks.

## Where things stand

- `desktop/` is the PC app: a JVM program that compiles the Android app's
  shared engine (`app/src/main/java`) against small `android.*` stubs and serves
  the same web UI to an Edge/Chrome app window. Start with `desktop/README.md`.
- The installer (`.msi`, built by `jpackage` + WiX 3) bundles Java, Node.js, the
  Codex CLI, Python and MinGit at the versions in `desktop/tools-lock.json`. It
  installs per user into `%LOCALAPPDATA%\EnsembleApp` and opens the app when it
  finishes. App data is in `%LOCALAPPDATA%\Ensemble`.
- CI (`.github/workflows/desktop.yml`) builds and tests on Windows, macOS and
  Linux, including `DesktopLiveTest`, which starts Codex, installs both agent
  CLIs, sends Claude one turn and opens both sign-ins. All green at the time of
  writing. CI machines are not signed in, so no full agent reply has ever been
  confirmed on Windows.
- The owner has the app installed and is signed in to Codex, Claude and Gemini.

## Open problems reported by the owner on Windows

1. **Claude: "The CLI exited (1). Check its status."** on the first turn.
2. **Gemini: "Responding" forever** on a simple request.
3. **Gemini model menu only shows Gemini 4 Hydrogen**; the owner wants Neon.

A fix for 1 and 2 is pushed but the owner has not yet confirmed it: on Windows
the turn's CLI was started without the app's stdin/stdout (`subprocess.call`
with no handles), so it had nothing to read or answer on. See the `run` branch
at the end of `main()` in `app/src/main/assets/rooms/provider-runtime.py`.
Check first whether the owner's installed build already has this fix.

For 3, the parser is not the cause. The real `agy` 1.6.3 prints `slug<TAB>name`
rows, and both the old and the current `parse_agy_models` keep every Neon row of
that output. Google decides per account which models `agy models` lists, and
`--model` is reported to refuse any other. Google's documentation limits Neon to
paid Google AI Pro/Ultra (and business) plans, and paying users have reported it
missing too. What the app got wrong: "Sign in again" opened `agy` on the account
already signed in, so another account could not be chosen. It now signs out first,
and the model menu says when Google is not offering Neon. Not yet confirmed on the
owner's account. `agy` also lists Neon with a `GEMINI_API_KEY` and
`"modelProvider": "gemini"` in its settings, billed per token; the app does not
support that mode. The raw listing is saved on each status check to
`%LOCALAPPDATA%\Ensemble\files\linux\rootfs\root\mobile-codex\agy\models-listing.txt`.

### Found later from a Linux session (not yet confirmed on Windows)

- The bundled MinGit has no `bash.exe` (only `usr/bin/sh.exe`, which is bash).
  `HostPrograms.gitBash()` therefore only found a bash on PCs with Git for
  Windows installed, as CI machines have. Claude Code stops at once on Windows
  without one, which fits problem 1. The build now copies `sh.exe` to
  `git/usr/bin/bash.exe`, and `DesktopLiveTest` requires the bash to come from
  the bundle. Whether Claude accepts this bash is unconfirmed.
- A turn's CLI stderr (first 64 KB) is now saved to
  `%LOCALAPPDATA%\Ensemble\files\rooms\work\<provider>\<key>\cli-stderr.txt`.
  Read it for problem 2 (Gemini) and for any remaining Claude exit.
- `mobile-mcp.py` now speaks UTF-8 on Windows.

## How an agent turn runs (the part to debug)

`AgentBridge.java` starts Node on `rooms/runtime/service.cjs`.
`providers.cjs` (`CliProvider.launch`) copies `provider-runtime.py`,
`terminal_io.py` and `mobile-mcp.py` into
`%LOCALAPPDATA%\Ensemble\files\rooms\work\<provider>\<key>\`, asks the engine
for an argv (`DevTools.providerCommand` in `desktop/src/main/java/...`), and
spawns the bundled Python on `provider-runtime.py <provider> <action>`.
The environment comes from `DevTools.configure` (`MC_PROVIDER_HOMES`,
`MC_PYTHON`, `MC_GIT_BASH`, `MC_NODE`, `PATH`). Each CLI has a private home at
`%LOCALAPPDATA%\Ensemble\files\linux\rootfs\root\mobile-codex\<claude|agy>`
(`USERPROFILE`, `APPDATA` and `LOCALAPPDATA` point inside it), so it does not
share sign-in with a `claude` or `agy` the owner runs in a terminal.

`providers.cjs` discards the CLI's stderr during a turn
(`s.child.stderr.resume()`), which is why the app only says "exited (1)".
To see the real error, reproduce a turn by hand with the same environment, or
temporarily log stderr there.

The Windows-specific code is new and lightly tested: `main_windows`, the
`WINDOWS` branches in `provider-runtime.py`, `run_terminal_windows` (ConPTY via
pywinpty) in `terminal_io.py`, `windows()` in `command-supervisor.py`, and the
`taskkill` branch in `providers.cjs`. These files are shared with the Android
app; keep the phone's behaviour unchanged (Windows code must stay behind the
`WINDOWS`/`NATIVE` checks, which need `MC_PROVIDER_HOMES` to be set).

## Working locally on Windows

Needs a JDK 17 and, for the installer only, WiX 3 on `PATH`.

```
gradlew.bat -p desktop bundledTools        # fetch Node, Codex, Python, Git into desktop\build\tools
gradlew.bat -p desktop fatJar
java -Densemble.tools=desktop\build\tools -jar desktop\build\libs\ensemble-desktop.jar
gradlew.bat -p desktop test                # unit tests
set ENSEMBLE_LIVE_TESTS=1 && gradlew.bat -p desktop test --tests *DesktopLiveTest*
gradlew.bat -p desktop installer           # desktop\build\installer\*.msi
```

Run from the jar with the default data folder to reuse the owner's existing
sign-ins (close the installed app first; only one instance uses a data folder).
The rooms scripts are unpacked from the jar into the data folder at start, so
rebuild the jar after editing them.

Other checks: `npm ci && npm test` (two process-group tests in
`tests/agent-providers.test.cjs` are known to fail in some containers), and
`python -m unittest discover tests`. The Android build has not been re-run
since the shared scripts changed.

## Known limits to tell the owner about

- Installers are unsigned: SmartScreen shows "Windows protected your PC".
- Not available on PC: Live voice, dictation, phone control, in-app updates,
  PDF preview.
- New PC installs start with "Full tool access" off, unlike Android.
