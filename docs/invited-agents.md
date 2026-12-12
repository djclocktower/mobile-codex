# Inviting agents (Claude, Gemini): implementation and device check guide

This describes how agent invitations work and what has been verified.

## Use

1. Every chat starts with Codex as before. Attachments, the file and app pickers, approval mode and Fast mode are unchanged.
2. In the input field's **+ → Invite agents**, choose one or two of Claude and Gemini (Antigravity). Set a permission for each agent (**Chat only**, **Read project**, **Edit project**). In a chat with a work folder selected the default is Read project; otherwise it is Chat only. For an agent that is not signed in, **Connect account** opens the settings screen. Agents invited in a new chat before the first message join the chat together with that first message.
3. Without a mention, all participants receive the same question and chat history and answer at the same time. Replies appear in the feed in the order their first response arrives. `@codex`, `@claude`, `@gemini` (`@agy`) and `@all` call only some of them. Calling only `@claude` has Claude answer without a Codex turn, and Codex reads that content on its next turn. Typing `@` in the input field shows the participants at the top of the autocomplete list.
4. If an AI calls another participant with a standalone `@ID` while answering, that participant reads the content and answers after all current responses have finished. Participants who have already answered can be called again without a limit on the number of times, and this continues after `@all` too. Self-calls are ignored, and a participant called several times in the same pending batch answers only once. It ends when there are no in-progress responses and no follow-up calls left. Stopping or sending a new instruction also cancels pending calls.
5. Sending a new message while an agent is answering ends the current round and handles the new message. The stop button stops the Codex turn, agent answers and pending rounds. A message sent while Codex is answering is delivered as an additional instruction (steer), and other participants' in-progress answers and automatic calls are stopped.
6. The **Participants** button at the top opens the right sidebar (full screen on phones). Tapping a name lets you choose the model and reasoning. The Codex entry changes the same value as the model picker at the bottom. Agent entries also allow changing the permission and approval mode, and **Remove from chat**. Re-inviting a removed agent continues from its previous session and read position.
7. In the feed, the speaking participant's name and avatar appear above each answer in a group chat. A failed or interrupted agent answer shows the reason in place, and the other participants continue answering. The floating chat shows the same chat and prefixes agent answers with their names.
8. Install and sign in to Claude Code and Antigravity (Gemini) in **Settings → Account**. After installing and enabling the in-app Linux with **Linux settings**, press **Install / update CLI** and **Sign in**. Open the official link shown in a browser and enter the code the CLI asks for. Login input is not echoed back in the on-screen log. Installer questions are answered with the y, n, arrow key, Tab, Enter and Esc buttons or the input field.

## Structure and context

| Boundary | Implementation |
| --- | --- |
| Chat history | `messages` of the existing session. Agent answers are assistant messages with `agent`, `agentName` and `status` |
| Participants and turn order | `GroupRun` in `Engine.java`; pure rules in `AgentGroup.java` (mentions, targets, context) |
| Agent execution | `AgentBridge.java` → in-app Node `rooms/service.cjs` → `providers.cjs`, `provider-runtime.py` |
| Agent tools | `mobile-mcp.py`: a locally authenticated MCP valid only while answering. Permissions are checked again by Engine |
| Screen | `web/agents-ui.js`, `agents.css`, and the feed and autocomplete in `app.js` |

The session stores `agents` (per-participant model, reasoning, permission, approval mode, provider session ID and read position) and `codexCursorId`. Each participant receives only the messages after the last one it read.

- **Codex**: keeps using the existing thread. In a group chat, a `[Group chat]` context item is prepended to the user's input, carrying the list of other participants and the messages exchanged since Codex's last answer. The user message on screen appears exactly as written. When first inviting, the conversation up to that point is marked as already seen by Codex.
- **Claude, Gemini**: on first invitation they receive the whole conversation so far. After that, they receive only the messages after the history the last successful turn took as input. Answers from other participants that arrived at the same time are passed on the next turn, and their own answers are not included again because they are in the native session. A failed or interrupted turn does not move the read position, so the same messages are received again on the next turn. Unfinished answers from other agents are not passed on. Regular files can still only be browsed by Codex. Images attached to the current user message are also passed to the Claude and Gemini that were called. Claude receives image input directly, and Gemini (AGY) reads them through an attachment-only tool valid only during that turn. Attachment originals from earlier messages and the whole project cannot be accessed through this route. If the original cannot be kept as is, a reduced-size copy is passed, with an image transfer limit of at most 6 images and 768 KiB in total per turn.
- The passed context is limited to 160,000 characters. If it overflows, the oldest messages are omitted first, and the prompt states how many were omitted. No automatic semantic summarization is done.
- Claude and agy processes are kept until the same participant's next turn. Up to two are kept per provider, and they are terminated after 5 minutes of no use. When run again, they continue with Claude `--resume <ID>` and agy `--conversation <ID>`.

## Permissions and execution

- **Chat only**: no project or phone tools are provided.
- **Read project**: provides only reading and searching in the chat's work folder and the phone read tools the user has enabled.
- **Edit project**: choose **Ask me** or **Allow all** per participant. The default is Ask me, and a manual approval is rejected after 3 minutes or when stopped. The app's global read-only setting always applies.
- **Claude Auto review**: shown only when the installed CLI supports it, and uses `--permission-mode auto`. MCP tools are not pre-allowed, so they go through Claude's own review. If the actual mode at runtime is not `auto`, the task is stopped and the option is hidden for that model. After changing the CLI or account settings, readiness can be checked again. Antigravity does not show an auto review option.
- While an agent is answering, a separate tool permission (lease) is held for each participant turn. During this time, editing files, restoring changes, terminal commands, permission and settings changes, and installing app updates are blocked. Response generation and reading proceed concurrently, but edits, commands and phone actions proceed one participant at a time after the Codex turn in the same project has finished. An approval is valid only once for the exact tool and arguments and is cancelled when stopped.
- Claude has its default tools emptied and is connected only to the explicitly specified mobile MCP. agy uses a separate agent, dedicated settings, and rules that reject the default file, command and URL tools. The CLI-wide auto-approve options are not used.
- An approved `mobile_exec` runs in the app UID's shell with the selected project as the working directory. A 60-second and 1 MiB output limit and process group termination apply. **The working directory is not an OS file system sandbox.** Judge based on the command shown on the approval screen. SAF document folders do not support running commands.
- Claude and agy authentication and native sessions are stored in a provider-specific HOME inside Linux. Deleting Linux deletes these too. Chat history stays in the app session, so after signing in again, a new session receives the context from the beginning.

CLI installation force-refreshes the package lists and then runs a full upgrade together with dependency installation (`pacman -Syyu`). If it fails, the CLI installation does not proceed. The official Claude install script is fetched with HTTPS curl, and its size, time and script header are checked. The shared PTY connection responds to OSC 10/11/12 color queries and cursor/device queries, and then strips the control characters from the output.

## Physical device check procedure

Check on an ARM64 device running Android 10 or later. Call Claude and Gemini each in Chat only mode, and attach a PNG containing a color arrangement not mentioned in the file name or question to also confirm they actually read it.

1. Check an existing Codex chat without agents: model list, streaming, attachments, additional instructions, approvals, floating chat.
2. Enable Linux and install and sign in to Claude and agy each. Check that readiness shows the actual version and authentication status, and that authentication is kept after restarting the app.
3. Invite Claude into a Codex chat with a few exchanges. Ask Claude about a unique string from the earlier conversation to confirm the context was passed.
4. Invite Claude and Gemini together and ask for opinions without a mention. Both must be shown as responding, and the participant that outputs first must appear in the feed first. On the next question, they must know all completed answers from the previous round. `@claude` must have only Claude answer, and the next Codex turn must know that exchange.
5. Change Claude's model and reasoning in the participant sidebar and check that the answer runs with the changed model. Falling back to another model is a failure.
6. While an agent is answering, test stopping and sending a new message separately. Any pending approval must be cancelled as well.
7. Sign Claude out to put it in an error state, then send without a mention. The Claude answer must show an error and Gemini must keep answering.
8. In a test project, asking an agent with read permission for changes or commands must be rejected entirely. With Edit project and Ask me, there must be no change before approval. Also check Allow all and Claude Auto review each, and when asking both to edit the same file, check that their work does not overlap.
9. Close the app, reopen it and open the chat. Check that participants and model selections are kept and that only new messages are passed. Remove an agent and invite it again to check that it continues from its previous session.

## Verification scope and remaining limitations

- The Android host tests (`AgentEngineTest`, `AgentGroupTest`) check the following through the real `Engine.handle` path: invitation validation, whether draft invitations attach to the first message, group context in Codex input, whether mention-only messages skip the Codex turn and are included in the next Codex context, stopping and removing, tool permission boundaries, and mention and context rules. With injected CLI events they check concurrent execution, response arrival order, isolation of provider errors, user intervention, edit turns, approval rejection, and restoring context and settings after restart. These are not real AI responses.
- Node tests check streaming, session ID reporting, stopping and installer process cleanup with a fake CLI in a real `service.cjs` process.
- Browser verification (`tools/verify_agents_browser.cjs`, 320/390/1280px) checks the invitation sheet, model and reasoning changes in the participant sidebar, `@` autocomplete, names in the feed, removal and account login input. Responses are test doubles.
- With no Android device connected, actual CLI execution, returning from browser authentication, real account models and AI responses, and phone actions could not be checked.
- If an agent calls `@codex` while you are viewing another chat, Codex does not follow up. Codex turns only start in the open chat.
- Records from the separate "AI chat room" of earlier versions (`files/rooms/history`) are not moved to the new screen.
