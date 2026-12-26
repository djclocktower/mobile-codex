# What is tested, and what is not

| Command | What it covers |
| --- | --- |
| `npm test` | The scripts around the agent programs, the phone bridge, the screen's store |
| `npm run test:screen` | Every part of the screen in Chromium, phone and PC sizes, light and dark |
| `npm run test:first-run` | The real screen on the real PC app: connect, folder, question, approval, undo |
| `npm run test:sign-in` | Sign-in of all three agents in the real PC app, including cancel, crash and paste |
| `npm run test:chats` | Turns, approvals, access, undo, queue, stop, hand-over and restart in the real PC app |
| `npm run test:team` | Agents of one chat working as a team at the same time in the real PC app: plan, claims, notes, review, limits, stop, retry, undo |
| `npm run test:github` | Sign-in, copying a repository, pushing, getting, branches and pull requests in the real PC app with real Git, against a stand-in for GitHub |
| `python -m unittest discover tests` | Runtime packaging, signing and release checks |
| `./gradlew :app:testDebugUnitTest :app:lintDebug` | The engine and the Android parts, on Robolectric |
| `./gradlew -p desktop test` | The PC host |

The end-to-end tests use stand-ins for `claude`, `codex` and `agy`
(`tests/fixtures/fake-agents`). They prove the app's side of the conversation, not that a
program keeps its format. CI also starts the real programs on Windows, macOS and Linux up to
their sign-in page.

Not covered by any automated test, so check these on a device before a release:

- a complete answer from each agent with a real account
- installing and starting on a physical Android phone, the keyboard, the back gesture and
  battery limits while a team works
- phone control, the floating chat, dictation and widgets in use
- updating an installed version with its data

The release notes in `releases/` record what was checked for the version they name.
