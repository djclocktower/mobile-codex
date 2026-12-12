# Ensemble for Android

A personal Android fork of [Mobile Codex](https://github.com/nokryong/mobile-codex/tree/c79d93ad823adf907ea037a072e5b6d723cf9a1d). Ensemble runs the agent clients and coordinates work on your phone. Model inference uses the providers' online services. No desktop host is needed.

**Beta 0.5.3-beta.1** requires ARM64, Android 10 or newer, a current Android System WebView and internet access. Its separate application ID is `dev.djclocktower.ensemble`. It has its own sign-ins and storage. The upstream application remains separate.

## First run

1. Install the signed Ensemble APK. Keep Play Protect on. If Android blocks the package, stop and check the package source and signature.
2. Connect ChatGPT through the browser sign-in. In Settings → Tools, install and enable the Linux environment.
3. Under Settings → Account, install and sign into Claude Code and Antigravity using the providers' own login flows. Select eligible subscription accounts. Leave API keys and optional paid overages off if you only want included usage. Provider terms, eligibility, quotas and sign-in availability still apply.
4. Start a new chat. Tap **Invite**, select your teammates and begin with chat-only or read access. The invited accounts receive shared conversation history. Only use material you intend to share with all selected providers. Accessibility and broad file permissions are optional for chat.
5. Tap **Models & effort** to adjust the active agents. Options depend on the installed clients and accounts. A disabled effort selector means no adjustable levels were reported.

## Workflows

Tap **Chat** above the composer to choose a workflow. The table assumes Codex, Claude and Gemini are all present.

| Workflow | Order | Agent calls |
| --- | --- | --- |
| Chat | Ask everyone or use an individual mention. Agents may request follow-ups. | Six by default, configurable from 4 to 16 |
| Manager | Codex assigns named tasks, teammates work in parallel, Codex consolidates. | 4 |
| Peer review | Codex drafts, teammates review independently, Codex revises. | 4 |
| Consensus | All propose independently, compare their findings, then Codex reports agreement and dissent. | 7 |

Managed workflows address all invited participants and ignore generated mentions for scheduling. The lead is Codex. The sequence is enforced by the app. Quality, adherence to roles and agreement depend on model responses. Permissions continue to apply in every phase. A call can contain many model or tool operations.

**Team** shows run stage, activity, recent calls and the highest reported usage window for each participant. Tap Refresh limits for updated observations. The initial warning threshold is 80% used. Warnings depend on provider data and are advisory. They cannot enforce a billing cap. Use the completed run's Team sheet to copy the final text report. Project files remain in the workspace. A report can list file paths and test results, but it does not bundle or validate every artifact.

**Projects** opens the folder and chat list. Workflow, Code Mode, warning threshold and Chat limit are stored on this device by account and workspace. **Code** adds file, terminal, changes and access shortcuts and asks the agents to inspect existing code, test edits and describe their changes. It does not grant extra privileges. Opening a local shell can give it access outside the working folder. Review each command.

The Android foreground service supports background work. Allow notifications for completion and approval alerts. If Android stops the process, reopen the affected chat and tap **Team → Prepare recovery message**. Review the draft and send it yourself after checking for partial changes. This uses saved progress and chat history. It cannot restore a terminated subprocess or guarantee the previous command finished. Failed managed phases stop before a misleading final report.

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
