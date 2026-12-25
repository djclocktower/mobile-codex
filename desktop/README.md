# Ensemble for PC

The same Ensemble app, running on Windows, macOS and Linux. It uses the app's
own screen and the same engine as the Android version (both are compiled from
`app/` unchanged), but works with the Codex CLI, Git, shell and project folders
on your computer instead of the tools bundled in the APK.

This is separate from `packages/desktop-companion`, which pairs a phone with a
Codex session on a computer.

## Install

Download one file from the **PC app** build (or a release, when one is published)
and open it. There is nothing else to install and no command to type:

| System | File | What to do |
| --- | --- | --- |
| Windows 10/11 (64-bit) | `Ensemble-Windows.msi` | Double-click it. A short progress box appears, then Ensemble opens by itself. It is also in the Start menu and on the desktop. |
| macOS | `Ensemble-macOS-<chip>.dmg` | Open it and drag Ensemble to Applications. |
| Ubuntu/Debian | `Ensemble-Linux.deb` | Open it with the software installer. |

The installers are not code-signed. Windows SmartScreen shows "Windows protected
your PC": choose **More info**, then **Run anyway**. On macOS, open the app once
from **System Settings > Privacy & Security > Open Anyway**.

Each installer carries everything the app runs: its own Java runtime, Node.js and
the Codex CLI. The Windows installer also carries Python and Git (with Git Bash),
which Windows does not have. On macOS the first run may offer to install Apple's
command line tools (Git and Python); on Linux the app uses the system's `git`,
`python3`, `bash` and `curl`. The app window uses Edge or Chrome, which Windows
already has; without one it opens in a tab of your default browser.

Then press **Connect** next to the agents you have a plan for. The app installs
what an agent needs, opens its sign-in page in your browser and continues by itself
once you are signed in. One agent is enough to start.

## Build from source

Needs only a JDK 17. `bundledTools` downloads the programs listed in
[`tools-lock.json`](tools-lock.json) for the system you build on and checks their
SHA-256 hashes.

```sh
./gradlew -p desktop installer   # msi (needs WiX 3 on PATH), dmg or deb, in desktop/build/installer
./gradlew -p desktop appImage    # a runnable folder (.app on macOS) instead of an installer
```

To run from the plain jar instead, with programs already on your `PATH`
(`codex`, `git`, `node`, `python3`/`python`, `curl`, and `bash` or PowerShell):

```sh
./gradlew -p desktop fatJar
java -jar desktop/build/libs/ensemble-desktop.jar
```

The app opens in its own window. Closing the window ends the app a few seconds
later, once no task is running. Starting it again while it runs opens another
window on the same session.

The address signs a browser in, so it is not on the browser's command line, which
other users of the computer can see. The browser opens a small page in the data
folder, which only you can read, and that page leads to an address that works once.

| Option | Meaning |
| --- | --- |
| `--tab` | Open in a normal browser tab |
| `--no-window` | Open nothing, only print the address. Works for a running app too |
| `--port <n>` | Local port (default 47600, or a free one) |
| `--data-dir <dir>` | Where settings, sign-in and chats are kept (also `ENSEMBLE_HOME`) |

`ENSEMBLE_CLI` names a specific `codex` executable; `ENSEMBLE_BROWSER`
names a specific browser. Bundled programs are used before those on `PATH`.

Data is kept in `%LOCALAPPDATA%\Ensemble`, `~/Library/Application Support/Ensemble`
or `~/.local/share/ensemble`. The app keeps its own Codex home there, so it
does not share sign-in or sessions with `codex` run from a terminal.

## Claude and Gemini

The first **Connect** runs the official Claude Code or Antigravity installer on your
computer (the PowerShell ones on Windows). Each agent gets a private home inside the
app's data folder (`files/linux/rootfs/root/mobile-codex/<agent>`), so its CLI,
sign-in and settings stay separate from any `claude` or `agy` you use in a
terminal. Agents reach your project only through the app's own tools and
approvals, as on Android.

If the browser cannot return to the app, **Browser did not come back?** on the same
screen lets you paste the address or code instead.

## Differences from the Android app

- **No Linux guest.** On the phone, Claude and Gemini run inside a downloaded
  Linux environment; on a PC they run directly on your computer, so there is
  nothing to download or repair.
- PDF previews are not rendered.
- Not available: dictation, phone control, the floating chat, home-screen widgets,
  the optional Linux environment, error-report upload and in-app updates.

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

The end-to-end tests drive the built jar with stand-ins for the three agent programs,
so they need no account and send nothing anywhere:

```sh
./gradlew -p desktop fatJar
npm run test:first-run   # the real screen: connect, folder, question, approval, undo
npm run test:sign-in
npm run test:chats
npm run test:team
```

`ENSEMBLE_LIVE_TESTS=1 ./gradlew -p desktop test --tests '*DesktopLiveTest*'` installs
the real agent programs and opens their sign-in pages, as CI does on all three systems.

## Open points on Windows

CI machines are not signed in, so these have not been confirmed with a real account:

- Claude once ended its first turn with "The CLI exited (1)". The bundled Git had no
  `bash.exe`, which Claude Code needs; the build now adds it.
- Gemini once stayed on "Responding" forever. The program was started without the
  app's input and output; it now gets them, and a turn without any sign of life ends
  with an error.
- Gemini's model list may lack some models. Google decides that per account and plan.

What an agent program wrote to its error output is kept in
`files/rooms/work/<agent>/<chat>/cli-stderr.txt` in the data folder, and its last model
list in `files/linux/rootfs/root/mobile-codex/agy/models-listing.txt`.
