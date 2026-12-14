# Mobile Codex for PC

The same Mobile Codex app, running on Windows, macOS and Linux. It uses the app's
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
- Optional: Python 3 gives the terminal screen a real terminal (macOS/Linux);
  Node.js and Python are offered to tasks when present

## Run

```sh
./gradlew -p desktop fatJar
java -jar desktop/build/libs/mobile-codex-desktop.jar
```

Or build a native app with its own Java runtime, for the system you build on:

```sh
./gradlew -p desktop appImage    # desktop/build/appImage/Mobile Codex (.app on macOS)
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
| `--data-dir <dir>` | Where settings, sign-in and chats are kept (also `MOBILE_CODEX_HOME`) |

`MOBILE_CODEX_CLI` names a specific `codex` executable; `MOBILE_CODEX_BROWSER`
names a specific browser.

Data is kept in `%LOCALAPPDATA%\MobileCodex`, `~/Library/Application Support/MobileCodex`
or `~/.local/share/mobile-codex`. The app keeps its own Codex home there, so it
does not share sign-in or sessions with `codex` run from a terminal.

## Differences from the Android app

Not available on PC: Live voice and dictation, phone control, the floating chat,
home-screen widgets, the optional Linux environment (your computer's shell is
used directly), invited Claude/Gemini agents, error-report upload, character-pack
folders and in-app updates.

Commands run as your user account on your real files. The permission mode chosen
in the app is passed to the Codex CLI as on Android.

## How it works

- `src/main/java/android/…` — the small part of the Android API the shared code
  uses, implemented for the JVM. A "document tree" is a plain folder.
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
