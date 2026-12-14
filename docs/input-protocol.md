# Chat context and attachment input (0.1.2)

The reference is `DioNanos/codex-termux` **v0.155.1**, pinned in the APK. APIs that are not in that version are not used based only on the latest documentation.

## Source schemas checked

- [UserInput.ts](https://github.com/DioNanos/codex-termux/blob/v0.155.1/codex-rs/app-server-protocol/schema/typescript/v2/UserInput.ts)
- [TurnStartParams.ts](https://github.com/DioNanos/codex-termux/blob/v0.155.1/codex-rs/app-server-protocol/schema/typescript/v2/TurnStartParams.ts)
- [ThreadResumeParams.ts](https://github.com/DioNanos/codex-termux/blob/v0.155.1/codex-rs/app-server-protocol/schema/typescript/v2/ThreadResumeParams.ts)
- [Rust UserInput definition](https://github.com/DioNanos/codex-termux/blob/v0.155.1/codex-rs/protocol/src/user_input.rs)
- [AppInfo.ts](https://github.com/DioNanos/codex-termux/blob/v0.155.1/codex-rs/app-server-protocol/schema/typescript/v2/AppInfo.ts)

## Passing input

| Selected item | Passed in `turn/start.input` |
| --- | --- |
| Text | `text`, `text_elements: []` |
| Image attachment | `localImage` + absolute path of the original file inside the app |
| Document, code and other attachments | `text` containing the file name, MIME type, size and absolute path of the original |
| Skill selected with `$` | `$skill-name` text + `skill { name, path }` |
| App selected with `@` | `mention { name, path: "app://<id>" }` |
| Project file selected with `@` | `mention` with the verified absolute path + text describing the path |

Regular attachments do not alter the original or disguise documents as text. The Codex engine and shell run as the same Android app UID, so they can actually read the files copied inside the app. The existing Codex shell tools are kept, and the `mobile_*` tools are additional tools for Android document providers that have no regular file path. Interpreting the contents of PDF, Office, archive and similar files depends on whether a tool that handles the format exists. The current APK does not include every document conversion tool.

File selection uses multiple selection with Android `ACTION_OPEN_DOCUMENT`. After a streaming copy, the original and metadata are kept, and attachments remain even after the source provider's temporary permission ends. Files with the same name are kept in unique directories. Image previews only use verified in-app image URLs.

Cancelled selection and individual file copy failures are each recorded in the result. Successful files remain as they are. The selection result includes the draft key from when it started, and the stored result is restored even if Android recreated the screen. Metadata of attachments sent in a chat is kept in `sessions.json`, and the originals remain in the app's `files/attachments/`. They are deleted together when app data is cleared or the app is uninstalled.

## Projects and chats

A project's stable key and SAF URI are stored separately. Reconnecting a folder updates the URI, and the project key of existing chats is kept. Project chats from earlier versions are migrated based on the stored key, and projects that have lost permission are not removed from the list.

The chat list and stored messages are read locally. `chat.resume` itself does not require starting the server or logging in. When actually sending, `thread/resume` or `thread/start` is used and the project's `cwd` is passed. If `turn/start` for a new chat is rejected, the app does not add a local message or clear the draft as if it had succeeded.

## Visual reference and verification scope

### Fast and chat display history

- Fast is toggled with the first lightning button on the bottom row of the expanded input field. It is off by default and is only enabled when the model list's `serviceTiers` or the compatibility `additionalSpeedTiers` contains `fast`/`priority`. It does not change the model, reasoning effort or global settings.
- When `chat.send.fastMode` is present, `turn/start.serviceTierForTurn` receives the supported tier ID when on and `default` when off. Omitting the field keeps the existing inherited behavior. It is not applied to additional instructions during a turn. Pro consultation does not change the current Codex model or service tier. Because it can incur additional usage and charges, it is never enabled automatically.

## Pro consultation

Selecting Pro in the `+` menu only sets a per-chat flag on the composer. Putting `consultPro: true` in a normal `chat.send` or `chat.steer` creates a consultation permission that can be used once for that user request. Codex gathers the needed evidence and passes the question it wrote to `mobile_consult_pro`, and existing remote threads use the app-only MCP's `consult_pro` with a per-request token. The existing thread ID and history are kept, and the user's MCP settings file is not modified.

The app sends the question once as is and links the web task through `pro.consult` and `pendingProConsultation`. Completion and failure are returned as the tool result of the original thread and turn through the native-only `chat.pro.consult.complete`. The user web bridge cannot directly call Pro sending or consultation completion. Cancellation, disconnection, timeout and duplicate completion end the pending call only once and never resend automatically.

The consultation web conversation is stored in `proConsultConversationId`, `proConsultConversationPath` and `proConsultProjectPath`. The `chatConversation*` of earlier direct Pro sending is not used as the conversation ID for the first consultation. This prevents old AGENTS and tool-prohibition instructions from carrying over into a new consultation, while existing history and the Codex remote conversation are kept.
- Native state passes only the latest 40 messages and `messageHistory {hasMore,beforeId,total}` to the web screen. Scrolling up in the existing chat area automatically loads up to 40 earlier messages with `chat.history {threadId,beforeId,limit}`. No separate scroll area or "load more" button is created.
- When earlier messages are prepended, the reading position and existing DOM nodes are kept. Responses that arrive after switching chats are discarded, and other chats, deleted chats and stale cursors are also rejected natively. Locally stored history and the chat context passed to the model are not deleted or truncated. The on-disk storage format keeps the existing `sessions.json`.
- The actual creation time of new user messages is stored as `createdAt` in milliseconds and shown small next to the bubble. No arbitrary date is invented for existing messages without a time record.

The white chat area, gray sidebar, chat list under projects, rounded input field, add button on the left, model picker and settings categories of the actual ChatGPT web app were used as reference. Tablet settings use a categories-on-the-left/content-on-the-right structure, and phones use a bottom sheet. The mobile OS file picker and permission screens keep the default Android behavior.

Browser verification uses mock native responses to check screens and interactions. It is distinct from end-to-end verification of model calls with a real account, Android document providers, Samsung Keyboard and running the ARM64 engine.

## 0.1.3: lists and personal instructions

An empty `@` calls `files.list`, not `files.search`. Native search rejects empty queries, so the two are distinguished. File and app responses are displayed independently so files can be selected even if app connections are slow. `$` shows the actual active skills and their descriptions from `skills/list`. The menu is not hidden even when there are no results or loading fails, and it offers import and retry.

Personal instructions are managed in `files/.codex`, the app's `CODEX_HOME`, following the [official AGENTS.md rules](https://learn.chatgpt.com/docs/agent-configuration/agents-md). `instructions.read` returns the applicable file and its contents, and `instructions.save` saves atomically and then stops the engine. The next run reads the updated global instructions. If a non-empty `AGENTS.override.md` exists, that file is edited; if it is emptied, the default `AGENTS.md` applies again. The actual file and a separate UI setting value are not kept apart.

The [ThreadManager implementation](https://github.com/DioNanos/codex-termux/blob/67097d146463f12a4e15516fd6abe826f54963c1/codex-rs/core/src/thread_manager.rs#L1655-L1681) in the bundled v0.155.1 re-reads global instructions for new chats and cold resumes, and keeps the existing instructions when resuming a running chat. So after saving, the server is stopped and `serverThreadId` is also reset so that the next resume is treated as a new run.
