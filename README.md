# Ensemble for Android

A personal Android fork of [Mobile Codex](https://github.com/nokryong/mobile-codex/tree/c79d93ad823adf907ea037a072e5b6d723cf9a1d). Ensemble runs the agent clients and coordinates work on your phone. Model inference uses the providers' online services. No desktop host is needed.

**Beta 0.5.3-beta.2** requires ARM64, Android 10 or newer, a current Android System WebView and internet access. Its separate application ID is `dev.djclocktower.ensemble`. It has its own sign-ins and storage. The upstream application remains separate.

## First run

1. Install the signed Ensemble APK. Keep Play Protect on. If Android blocks the package, stop and check the package source and signature.
2. Connect ChatGPT through the browser sign-in. In Settings → Tools, install and enable the Linux environment.
3. Under Settings → Account, install and sign into Claude Code and Antigravity using the providers' own login flows. Select eligible subscription accounts. Leave API keys and optional paid overages off if you only want included usage. Provider terms, eligibility, quotas and sign-in availability still apply.
4. Start a new chat. Tap **Invite**, select your teammates and begin with chat-only or read access. The invited accounts receive shared conversation history. Only use material you intend to share with all selected providers. Accessibility and broad file permissions are optional for chat.
5. Tap **Models & effort** to adjust the active agents. Options depend on the installed clients and accounts. A disabled effort selector means no adjustable levels were reported.

## Workflows

Tap the workflow name above the composer. **Chat** is the initial mode. Tap **Use Auto** for weighted assignments. Invite Claude and Gemini alongside Codex for the full split. Drag either handle in **Auto workload**. Each chat remembers its own controls. Auto starts at 60% Claude, 20% Codex and 20% Gemini. These shares count routed requests over time. One complex request can use much more subscription allowance than another.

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

Managed workflows always include all invited participants. Choose the lead from your base models. The phone schedules phases and ignores generated mentions in managed modes. Review signals reflect model judgments. The app does not independently verify claims. **Team** lets you hold a participant’s next turn or redirect it. Already running calls continue. A held reviewer keeps their original snapshot while other reviewers answer. Use Stop to cancel the run.

## Usage

- Each run has a 1–20 call budget, initially six. A managed run needs enough room for every planned phase. Each start counts once, including fallbacks. Tools and model work inside a turn can consume additional usage.
- **Team** shows reported windows, recent calls and the final report. Warnings start at 80% used. A trend alert extrapolates the last observed increase in the same window. This is an estimate. Tap **Refresh limits** for a new observation.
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
./gradlew testDebugUnitTest assembleDebug
```

For a signed release, configure MOBILE_CODEX_KEYSTORE, MOBILE_CODEX_STORE_PASSWORD, MOBILE_CODEX_KEY_ALIAS and MOBILE_CODEX_KEY_PASSWORD privately and run `./gradlew assembleRelease`. In-place Android updates require the original certificate and a higher version code. Automatic upstream updates and the upstream diagnostic relay are disabled. The inherited upstream publishing workflows and signing policy are not configured to publish this fork. Use a local build until release automation is configured.

## Source and licenses

Ensemble modifications dated December 12, 2026 include Android team scheduling, checkpoints, notifications, project navigation, quota alerts, Code Mode, appearance, tests and build tooling. Source is available under [GPL-3.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md), [upstream development tool sources](https://github.com/nokryong/mobile-codex/releases/download/v0.5.2/devtools-corresponding-source.zip), [Codex runtime source](https://github.com/nokryong/mobile-codex/releases/download/runtime-0.162.1-live-v3/codex-live-source.tar.gz) and the [runtime lock](tools/runtime-lock.json). This independent client is not affiliated with OpenAI, Anthropic or Google.
