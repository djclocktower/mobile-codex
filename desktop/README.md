# Ensemble for PC

The same Ensemble app, running on Windows, macOS and Linux. It uses the app's
own screen and the same engine as the Android version (both are compiled from
`app/` unchanged), but works with the Codex CLI, Git, shell and project folders
on your computer instead of the tools bundled in the APK.

This is separate from `packages/desktop-companion`, which pairs a phone with a
Codex session on a computer.

## Requirements

- **Codex CLI** on `PATH`: `npm install -g @openai/codex`
- **Git** on `PATH`
- **Chrome, Edge, Chromium, Brave or Vivaldi** for the app window (without one, the
  app opens in a tab of your default browser)
- **Java 17 or newer**, only when running the `.jar`; the packaged app brings its own
- **For Claude and Gemini** (macOS and Linux): Node.js, Python 3, `curl` and `bash`.
  Windows does not run them yet, except by running Ensemble inside WSL.
- Optional: Python 3 also gives the terminal screen a real terminal (macOS/Linux)

## Run

```sh
./gradlew -p desktop fatJar
java -jar desktop/build/libs/ensemble-desktop.jar
```

Or build a native app with its own Java runtime, for the system you build on:

```sh
./gradlew -p desktop appImage    # desktop/build/appImage/Ensemble (.app on macOS)
./gradlew -p desktop installer   # msi (needs WiX), dmg or deb
```

The app opens in its own window. Closing the window ends the app a few seconds
later, once no task is running. Starting it again while it runs opens another
window on the same session.

| Option | Meaning |
| --- | --- |
| `--tab` | Open in a normal browser tab |
| `--no-window` | Only print the address |
| `--port <n>` | Local port (default 47600, or a free one) |
| `--data-dir <dir>` | Where settings, sign-in and chats are kept (also `ENSEMBLE_HOME`) |

`ENSEMBLE_CLI` names a specific `codex` executable; `ENSEMBLE_BROWSER`
names a specific browser.

Data is kept in `%LOCALAPPDATA%\Ensemble`, `~/Library/Application Support/Ensemble`
or `~/.local/share/ensemble`. The app keeps its own Codex home there, so it
does not share sign-in or sessions with `codex` run from a terminal.

## Claude and Gemini

Open **Connect agents**, then for each agent choose **Install / update CLI** and
**Sign in**, exactly as on the phone. The official Claude Code and Antigravity
installers run on your computer, and each agent gets a private home inside the
app's data folder (`files/linux/rootfs/root/mobile-codex/<agent>`), so its CLI,
sign-in and settings stay separate from any `claude` or `agy` you use in a
terminal. Agents reach your project only through the app's own tools and
approvals, as on Android.

## Differences from the Android app

- **No Linux guest.** On the phone, Claude and Gemini run inside a downloaded
  Linux environment; on a PC they run directly on your computer, so there is
  nothing to download or repair.
- **Approvals are on by default.** A new PC installation starts with "Full tool
  access" off (workspace-write, ask before acting), because commands run as your
  user account on your real files. On Android the default is on. Turn it on from
  the chat menu if you want it.
- PDF previews in Desk are not rendered; use **Save a copy**.
- Not available: Live voice and dictation, phone control, the floating chat,
  home-screen widgets, the optional Linux environment, error-report upload and
  in-app updates.

## How it works

- `src/main/java/android/…` — the small part of the Android API the shared code
  uses, implemented for the JVM. A "document tree" is a plain folder.
- `app/src/main/assets/rooms/provider-runtime.py` runs in its direct mode when the
  host sets `MC_PROVIDER_HOMES`; without it the script keeps the phone's guest paths.
- `src/main/java/dev/mobilecodex/app/` — PC stand-ins for Android-only classes
  (`DevTools`, …) and the host: `DesktopMain`, `DesktopServer`, `DesktopApp`.
- `src/main/resources/desktop/shim.js` — defines the `window.Native` bridge the
  web UI expects, over HTTP on `127.0.0.1`.
- `third_party/android-json/` — Android's `org.json`, unmodified.

The server listens on the loopback address only. Each launch has a random secret
that the app window receives in its address and exchanges for a same-site,
HTTP-only cookie; requests without it, with a foreign `Host` or `Origin`, or
without the bridge header are refused.

```sh
./gradlew -p desktop test
```
