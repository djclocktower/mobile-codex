# Ensemble for Android

A personal Android fork of [Mobile Codex](https://github.com/nokryong/mobile-codex/tree/c79d93ad823adf907ea037a072e5b6d723cf9a1d). Ensemble runs the agent clients and coordinates work on your phone. Model inference uses the providers' online services. No desktop host is needed.

**Beta 0.5.3-beta.10** requires ARM64, Android 10 or newer, a current Android System WebView and internet access. Its separate application ID is `dev.djclocktower.ensemble`. It has its own sign-ins and storage. The upstream application remains separate.

The app is English-only. Beta 5 removes the Korean interface and language setting, the bundled character artwork, chat emotes and custom character packs. Codex shows the app logo and other agents show a letter avatar.

## Chat menu

Open **⋯** to switch between General chat and Code mode, start a new chat, connect agents, select models, change workflow or check usage. **More tools** contains the terminal, files, changes, access, Codex settings, fast mode, tools, settings and prompt suggestions. General chat skips code-specific instructions. Code mode adds project guidance.

**Full tool access is on by default in all chats.** Codex, Claude and Gemini can change or delete files, run commands and use phone controls you have enabled without asking for each action. Commands can reach beyond the project within Android’s app permissions. General chat uses the app’s own workspace. File and phone tools use the existing Android bridge. Claude and Gemini can search and retrieve web pages when their providers support it. Local models stay chat-only.

To restore individual settings, stop active work and turn off **⋯ → Full tool access**. Check existing approvals under **More tools → Access** and tap the avatars for each participant’s settings. Any previously selected individual permissions still apply. The switch persists across restarts. Changes to the team or its permissions may pause scheduled tasks until reviewed. The participant history lists recent mobile tool requests by name without arguments or results.

## Team replies and files

In Chat, each participant gets at most one turn per message. Ordinary conversation runs in parallel. Common English creation requests and Code mode use a shared workflow when multiple teammates are addressed together. Claude leads by default when included. Choose **⋯ → Workflow → Team lead** to change the lead for just this conversation. Teammates give read-only input and the lead creates the result. Codex is the fallback when Claude is absent. To apply this to every group message, enable **⋯ → Workflow → Always work together in Chat**. Mention one agent to ask it directly. Explicit review and debate workflows retain their own rounds.

Open a drawing in chat to preview it or tap a download link to save the original through Android. The viewer can resolve existing Linux output paths, but temporary files may disappear. Ask for project files with relative links for lasting access.

## First run

1. Install the signed Ensemble APK over the previous beta. Keep the previous installation and its data in place.
2. Tap **⋯ → Agents** or **Connect your accounts** on the welcome screen. Begin with **Sign in with ChatGPT**. Tap **Copy code and open ChatGPT**, paste the code on the verification page and return to Ensemble. Skip this step if ChatGPT already shows **In chat**.
3. For Claude or Gemini, choose **Download and enable tools** once. The shared Linux environment runs on your phone. Enabling it also makes Linux available to Codex and the terminal.
4. Install **Claude Code** for Claude or **Google Antigravity** for Gemini. The screen checks the installation and switches to sign-in. An existing working Gemini installation is reused. Tap **Sign in with Google** to connect the account. For Gemini, use the arrows and Enter under **Setup details** if the provider asks you to choose a login method.
5. Use the provider’s browser page to sign in. If the page supplies a one-time code, paste it in Ensemble and tap **Submit code**. Complete any remaining prompts, then tap **Finish and check sign-in** if the window stays open. Enter passwords only on the provider’s own page.
6. New chats automatically include Codex and each verified Claude or Gemini account. Messages go to the team by default. Mention one agent for a targeted reply. Tap the avatars to remove an agent or change project permissions. In an existing conversation, adding an agent shares chat history with that provider.
7. Use **Models & effort** to adjust the models offered by your accounts. Subscription eligibility and usage limits depend on each provider. Leave optional paid overages off for subscription-only use.

If the browser or setup window closes, return to **Agents**. Use **Continue sign-in** for a running login or **Check connections** to verify the saved session. Advanced controls remain available under Settings.

Claude and Gemini share one Linux environment, so their package installs take turns. If an earlier setup was cancelled or the app closed during an install, the next attempt removes the leftover package lock automatically. A lock held by an install that is still running is kept until that install finishes.

### Recover an interrupted package installation

If setup reports corrupted OpenSSL metadata, use **Agents → Repair agent tools → Download fresh tools**. This downloads and verifies a separate Linux environment for both agents, leaving the original shell and ChatGPT data in place. Wait for it to finish, then install Claude Code and Google Antigravity individually. Existing Linux files remain on the phone. Removing Linux under Settings removes both environments. The repair is optional and requires space for a second installation.

Status checks and sign-in no longer run a package upgrade. Only an explicit install can do so. An unanswered check leaves the connection unverified. Gemini needs a recognized usage row to confirm its session.

## Workflows

Tap **⋯ → Workflow**. **Chat** is the initial mode. Tap **Use Auto** for weighted assignments. Invite Claude and Gemini alongside Codex for the full split. Drag either handle in **Auto workload**. Each chat remembers its own controls. Auto starts at 60% Claude, 20% Codex and 20% Gemini. These shares count routed requests over time. One complex request can use much more subscription allowance than another.

Auto sends each plain request to one available, invited provider. A zero share excludes that provider from automatic selection. The remaining shares redistribute if a provider is unavailable or at a fresh usage stop. Code Mode requires project access for automatic assignments. An explicit mention selects recipients directly. Structured Auto input with files, skills or workspace mentions uses Codex. Chat and managed workflows keep their own turn order.

| Workflow | Behavior with three participants | Calls per run |
| --- | --- | --- |
| Auto | Weighted assignment for a plain request | 1 plus an optional fallback |
| Chat | Invite everyone or mention individuals. Replies can request follow-ups. | Up to the selected limit |
| Manager | Lead assigns work, peers run in parallel, lead reports | 4 |
| Hierarchy | One peer subdivides the lead’s plan before parallel execution | 5 |
| Peer review | Lead drafts, peers critique independently, lead revises | 4 |
| Challenge | Peers try to disprove the lead’s draft before revision | 4 |
| Quality gate | All reviewers must return PASS before the lead reports | Up to 4 |
| Blind review | Independent first answers share a starting snapshot, then the lead compares | 4 |
| Consensus | Everyone proposes and compares, then the lead reports | 7 |
| Debate | Up to four exchanges, ending early on unanimous AGREED signals | 7 to 16 |

Managed workflows always include all invited participants. Choose the lead from your base models. The phone schedules phases and ignores generated mentions in managed modes. Review signals reflect model judgments. The app does not independently verify claims. **Activity & usage** lets you hold a participant’s next turn or redirect it. Already running calls continue. A held reviewer keeps their original snapshot while other reviewers answer. Use Stop to cancel the run.

## Usage

- Each run has a 1–20 call budget, initially six. A managed run needs enough room for every planned phase. Each start counts once, including fallbacks. Tools and model work inside a turn can consume additional usage.
- **Activity & usage** shows reported windows, recent calls and the final report. Warnings start at 80% used. A trend alert extrapolates the last observed increase in the same window. This is an estimate. Tap **Refresh limits** for a new observation.
- The default stop is 85% used. Before another turn starts, Ensemble checks available provider observations from the last five minutes. If readings are missing or stale, only call budgets apply. A single turn can exceed the threshold. This cannot enforce a provider billing cap.
- Optional one-hop quota fallback uses the existing permission checks and requires an eligible, available peer with fresh remaining quota. It is off by default. Profiles select supported effort levels and add guidance. **Manual** keeps your model settings.
- **Code** provides file, terminal, changes and access shortcuts. It grants no extra privileges. Review shell commands as they may reach beyond the project.

## Desk

**Tasks** is available after the first message. Create a draft or schedule a task with a milestone, one prerequisite and an optional hourly, daily or weekly interval after success. Tasks save the model, team, access and budget at creation. Review the saved settings before resuming. A separate daily call limit for scheduled tasks starts at 12 per conversation and resets at local midnight. Reaching it partway through a run stops that run for review. New due tasks wait until tomorrow.

Scheduling works in the selected conversation while the Android service is running. Allow notifications for completion and approvals. Android can delay or stop work. Startup retries are bounded and apply before delivery. With reset waiting enabled, a known quota reset can defer a task before it starts. A fresh reading must permit it to continue. Uncertain deliveries are never silently repeated. Estimated finish times use earlier completed tasks in that chat. **Branch before run** creates a separate chat from the checkpoint. File restoration is separate under Changes. Review partial results before retrying.

**Memory** stores editable global, project, decision and per-model project notes. Enabled notes are included in future model prompts, newest first, up to about 6,000 characters. An agent can repeat information in its shared answer. Search the current project’s chats and explicitly save a reference to reuse an excerpt. Long transcripts compact older messages into excerpts to preserve recent context. Original chat messages stay intact.

**Files** groups visible project files by type. It searches names and small text files, previews images, PDF pages, Markdown, CSV, TSV and the first XLSX sheet with cached values. Preview history compares up to five earlier text snapshots by line, subject to a local storage limit. Tap supported project links in messages to preview them. Drag Android content files onto the chat to attach them.

The ZIP export uses the Android file picker and includes project files only. It skips hidden entries, node_modules and common key files. Review the folder for confidential material before sharing. Limits include 5,000 entries and 256 MiB of uncompressed files. Preview limits include 32 MiB PDFs and 256 kB text. XLSX support is limited to small workbooks.

## Build and verify

Use JDK 17, Android SDK 35 and Build Tools 35.0.0, Node 24, and Python 3.11+. Run the following in the repository root. The runtime helper checks the upstream APK's SHA-256, extracts only the pinned ARM64 runtime and development tools, and excludes upstream Android code, UI and signatures.

```sh
curl -fL https://github.com/nokryong/mobile-codex/releases/download/v0.5.2/mobile-codex-0.5.2-arm64.apk -o /tmp/mobile-codex-base.apk
python3 tools/ensemble_runtime.py /tmp/mobile-codex-base.apk
npm ci
npm test
npx playwright install chromium --only-shell
node tools/test_ensemble.cjs
node tools/test_connect.cjs
node tools/test_ensemble_fixes.cjs
./gradlew testDebugUnitTest assembleDebug
```

For a signed release, configure MOBILE_CODEX_KEYSTORE, MOBILE_CODEX_STORE_PASSWORD, MOBILE_CODEX_KEY_ALIAS and MOBILE_CODEX_KEY_PASSWORD privately and run `./gradlew assembleRelease`. In-place Android updates require the original certificate and a higher version code. Automatic upstream updates and the upstream diagnostic relay are disabled. The inherited upstream publishing workflows and signing policy are not configured to publish this fork. Use a local build until release automation is configured.

## PC version (Windows, macOS, Linux)

`desktop/` builds the same app for a computer. It reuses this app's screen and engine and works with the Codex CLI, Git and shell installed on the PC. Claude and Gemini run directly on the computer (macOS and Linux); Live voice, phone control and in-app updates are Android-only. Requirements, build commands and differences are in [desktop/README.md](desktop/README.md).

```sh
npm install -g @openai/codex
./gradlew -p desktop fatJar
java -jar desktop/build/libs/ensemble-desktop.jar
```

## Source and licenses

Ensemble modifications dated December 12, 2026 include Android team scheduling, checkpoints, notifications, project navigation, quota alerts, Code Mode, appearance, tests and build tooling. Source is available under [GPL-3.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md), [upstream development tool sources](https://github.com/nokryong/mobile-codex/releases/download/v0.5.2/devtools-corresponding-source.zip), [Codex runtime source](https://github.com/nokryong/mobile-codex/releases/download/runtime-0.162.1-live-v3/codex-live-source.tar.gz) and the [runtime lock](tools/runtime-lock.json). This independent client is not affiliated with OpenAI, Anthropic or Google.
