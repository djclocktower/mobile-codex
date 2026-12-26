# Ensemble

Claude, Codex and Gemini in one app, working on your projects together. It runs
on Android, Windows, macOS and Linux and uses the subscriptions you already have.

![A team of three agents building a feature](docs/images/team.png)

## What it does

- **Connect with one tap.** Press **Connect** next to an agent. Ensemble installs
  what is missing, opens your browser and carries on by itself once you have
  signed in. One agent is enough to start.
- **One agent or a team.** The field you type in shows who is on the job. Pick one
  agent and it does the work. Pick two or three and they work as a team: a lead
  splits the job, everyone builds at the same time in the same project, they
  message each other, cannot overwrite each other's files, and check each other's
  work. You get one answer. Type `@Claude` to talk to just one of them.
- **See everything, undo anything.** Every command and edit is shown where it
  happened. Each turn can be reviewed as a diff and undone, with or without Git.
- **Your GitHub repositories.** Switch to **Code**, choose a repository, and it
  opens as a project. Push, get what is new, change branches and open a pull
  request with one button each. The app does that when you press them; the agents
  are not given your GitHub sign-in.
- **You decide what they may do.** Read only, Ask first or Full access, per chat.
- **Your files and a terminal** are one tap away, next to the conversation.

Your projects stay on your device. The agents themselves are the official
programs of Anthropic, OpenAI and Google, and send what they need to those
services under your own account, plan and limits.

## Install

**Android** (10 or newer, 64-bit ARM): install the APK. Claude and Gemini run in a
small Linux environment, which the first Connect downloads.

**Computer**: open the installer for your system. See
[desktop/README.md](desktop/README.md).

There is no public release of this version yet; the installers and the APK are
built from source or by the workflows in `.github/workflows`.

## Develop

[docs/architecture.md](docs/architecture.md) explains how the parts fit together
and is the contract between the screen and the engine.

```sh
npm ci
npm run preview          # the screen with a pretend engine, http://127.0.0.1:8765/?scene=team
npm test                 # runner and store
npm run test:screen      # the screen, in Chromium (npx playwright install chromium)
python3 -m unittest discover -s tests -p 'test_*.py'
```

PC app (JDK 17 or newer):

```sh
./gradlew -p desktop bundledTools fatJar test
java -jar desktop/build/libs/ensemble-desktop.jar
```

Android app (JDK 17, Android SDK 35). The helper takes the pinned ARM programs out
of the upstream APK after checking its SHA-256, and nothing else:

```sh
curl -fL https://github.com/nokryong/mobile-codex/releases/download/v0.5.2/mobile-codex-0.5.2-arm64.apk -o /tmp/mobile-codex-base.apk
python3 tools/ensemble_runtime.py /tmp/mobile-codex-base.apk
python3 tools/prepare_runtime.py  # the pinned Codex
./gradlew testDebugUnitTest assembleDebug
```

For a signed build set `MOBILE_CODEX_KEYSTORE`, `MOBILE_CODEX_STORE_PASSWORD`,
`MOBILE_CODEX_KEY_ALIAS` and `MOBILE_CODEX_KEY_PASSWORD` and run
`./gradlew assembleRelease`. Android only updates an installed app when the
certificate is the same and the version code is higher.

## Origin and licenses

Ensemble is a fork of [Mobile Codex](https://github.com/nokryong/mobile-codex) by
nokryong and contributors, and is available under [GPL-3.0](LICENSE). Parts of the
screen, the sign-in and the checkpoints are adapted from
[T3 Code](https://github.com/pingdotgg/t3code) (MIT). All components are listed in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); the bundled Codex runtime's exact
package is in [tools/runtime-lock.json](tools/runtime-lock.json), and the
development tools' sources are published
[upstream](https://github.com/nokryong/mobile-codex/releases/download/v0.5.2/devtools-corresponding-source.zip).

Ensemble is not affiliated with Anthropic, OpenAI, Google or T3 Tools.
