# Design for sharing projects and task state across devices

Review baseline: `3c7c8b7`, Android `0.1.43-alpha`, bundled Codex `0.155.1`.
Status: technical review before implementation. The new models, commands and files below are proposals, not current features.

Follow-up implementation: [Phase 1 shared projects](project-identities.md), [Phase 2 project file exchange](project-transfer.md). This document preserves the original design baseline; the current implementation scope and verification results follow the follow-up documents.

## 1. Current structure

`filesDir` means the Android app-private storage. Actual device paths are not used as constants.

| Data | Current storage location / responsible code | Meaning |
| --- | --- | --- |
| Project list, selection, unlink records | SharedPreferences `projects.registry`; `DocumentStore.java`, `core/ProjectRegistry.java` | Stores `{key,name,uri}`, `selectedKey` and `removed` as JSON |
| Former single project | SharedPreferences `workspace.uri` | Input migrated into the multi-project registry |
| Project identification | `DocumentStore.select`, `WorkspacePath.hash` | SHA-256 of the first SAF URI; the existing key can be kept on reconnection |
| Chat list, titles, display messages | `filesDir/sessions.json`; the `Engine` constructor, `persistSessions`, `snapshot` | The chat id currently equals the Codex threadId and is linked to a project by `workspaceKey` |
| Actual Codex execution and history | `filesDir/.codex`; `CodexHome`, `Engine.start`, `DevTools.configure` | Java runs the native Codex `app-server --listen stdio://`; sets CODEX_HOME |
| Permission and approval policy | SharedPreferences `settings`; `Engine.handle` | `permissions`, `approvalMode`; the policy of the executing device |
| Codex settings, personal instructions | `.codex/config.toml`, `.codex/AGENTS.md` or `AGENTS.override.md`; `PersonalInstructions` | Raw file editing. May include device paths and authentication-related settings |
| Model | `model` in sessions; `Engine.send` | Applies the selected model to thread/turn calls |
| Reasoning effort, in-progress input | WebView localStorage; handling related to `restoreOptions`, `saveOptions` and `saveDraft` in `app.js` | effort is passed to turn/start but not stored as an independent field in sessions |
| Tools, approval requests, running turns | `runningTurns`, `requests`, `pendingApproval` in `Engine`; UI events | Pending objects and process state are in memory. `approvalPending` in sessions is not a complete approval record |
| Task diffs, tool results | `Engine` event handling | `turnDiff` and some messages and images are stored; not all general tool events are preserved in sessions |
| Skills | `.codex/skills`; `SkillImporter`; the UI's `skills/list` and `skills/config/write` RPCs | Local installation and path-based settings |
| Plugins/MCP | The `plugin/*`, `mcpServerStatus/list` and `mcpServer/oauth/login` RPCs in `app.js` | Codex manages installation, settings and authentication; no app-level shared plugin DB was found |
| Attachments, images | `filesDir/attachments`, `filesDir/images`; `AttachmentStore`, `ImageStore` | Local files and metadata. Messages may contain absolute paths |
| UI | WebView localStorage | Theme, icons, composer drafts, model options, project expansion state, etc. |

The source root is `app/src/main/java/dev/mobilecodex/app/`, and the web UI is `app/src/main/assets/web/`. No app-owned SQLite DB for project management or the chat list was found in those sources. The actual file layout of Codex's internal storage was not inspected on an Android device and is treated separately from app state.

The current `package.json` is for jsdom/Playwright-based UI tests. Node developer tools are bundled, but there is no Node application server to reuse.

There is more than one source of truth.

- Local project links: `DocumentStore` and `ProjectRegistry`.
- The app's chat titles, list and display history: the `Engine` sessions store.
- Executable threads, turns and tool context: the Codex app-server on that device and its stored history.
- Display and composer drafts: WebView. The entire screen state snapshot must not be used as the sync source.

## 2. Problems with adding sync right away

1. The SAF URI hash is not a device-independent ID. The same name does not guarantee the same project either. `restoreLegacyKey` matches by name when recovering old data, so it must not be used in the cross-device import path.
2. Because `sessions.id == threadId`, displaying history on another device is coupled with executing on that device.
3. `resumeRemote` resumes the current device's threadId. Copying the sessions JSON does not create Codex execution history.
4. Messages contain local paths for attachments, mentions and skills. Simple string replacement can damage past history and cause incorrect file access.
5. For SAF-only folders, `projectDirectory()` is replaced by the in-app workspace and file access uses the `mobile_*` tools. This is not the same execution condition as a direct path on Desktop.
6. Deleting the current chat in the app also calls Codex `thread/delete`. Deleting shared history and deleting local execution history must be separated.
7. `sessions.json` is rewritten as a whole array and does not contain all tool history. It cannot be merged as a file or treated as a complete Codex event log.
8. Android-specific dynamic tools and instructions are passed to `thread/start`. If the original session is brought to Desktop, those tools may not exist.

## 3. Recommended architecture

```text
Android DocumentStore / Engine     Desktop companion / Codex adapter
                │                              │
  Android local links and sessions   Desktop local links and sessions
                └──────── shared format ───────┘
                      Shared Project
                      Conversation / Run
                      immutable events + reducer
                              │
                     local sync store
                              │
                  Git / Local folder / later backends
```

Project files are not something to read or copy; they are the work folder a local binding points to. Running sync never checks out, pulls, resets or commits in the project repository. A Git clone is a folder linking task the user runs separately.

A random `projectId` is issued on each first registration. Names, remotes and path hashes are not used as global IDs. Each device's project starts out as an independent Shared Project.

A user's project merge adds an equivalence relation between IDs. The original IDs and history are preserved, and alias resolution displays them as one project. The canonical ID of a merged set is chosen by a stable sort rule so that linking A↔B and B↔C at the same time does not create a cycle. Choosing a name is a separate metadata change. Files, folders, Git branches and chats are never combined.

Because even two folders on the same device can be grouped into one project, a separate bindingId is kept. The user on that device decides which of several bindings is the default for execution. Another device's binding does not change the local default path.

Whether remotes match is used only for recommending candidates. User info and tokens contained in the remote are removed, and only obvious HTTPS/SSH equivalence is normalized. Path letter case on arbitrary servers is not unified. Names and package metadata are weak signals. The absolute path of a repository root is meaningful only inside the device.

## 4. Data model and storage format

### Classification

Even "must share" applies only when sync is enabled and within the projects and chats the user selected.

| Classification | State | Handling |
| --- | --- | --- |
| Must share | projectId, display name, merge relations confirmed by the user, conversationId, title, selected chat history, run lineage, shared deletion records | Export only fields allowed by the schema |
| Useful to share | Minimal device display name, last reported link state, model/effort preferences, cleaned-up task summaries, project settings for sharing, remotes without credentials | Optionally enabled; local availability rechecked at execution |
| Optional sharing, needs further review | Reviewed personal instructions, skill/plugin identifiers and versions, tool result summaries, attachments | Raw settings and install files are never shared automatically; install and trust permissions are local |
| Device-local | Absolute paths, SAF URIs and permissions, default binding, actual branch/HEAD/dirty information, Codex threadId mapping, recently opened, UI expansion, notifications, drafts, runtime options | Kept in local storage. Only needed commit information is optionally included in handoff checkpoints |
| Never synced | ChatGPT/OAuth/API credentials, account profiles and recovery copies, device credentials, Git credentials, MCP credentials, cookies, permission and trust grants, in-progress approval requests and response channels | Kept outside the export allowlist; credential directories are never read |
| Excluded from sync | node_modules, venv, binaries, Linux rootfs, build/cache/temp, recovery and change backups, screen captures, raw voice recordings | Never collected automatically |

Chat bodies, tool output and diffs can also contain secrets. A field allowlist alone cannot guarantee that free text contains no secrets. Provide an export preview, exclusion/editing and blocking of common secret patterns together, and stop the transfer when the content check is ambiguous. Automatic sync is a stage after sensitive information handling has been verified. A leak left in Git history does not disappear even if it is deleted in a new commit.

### Examples

The IDs below are for illustration. Real IDs use random IDs with a sufficiently low chance of collision.

```json
{
  "schemaVersion": 1,
  "projectId": "proj_123",
  "name": "mobile-codex",
  "settings": {},
  "repositoryHint": {"host": "github.com", "path": "user/mobile-codex"}
}
```

A syncable binding summary has no path. `linked` is the last reported link state, not an indication of live accessibility.

```json
{
  "bindingId": "binding_phone",
  "deviceId": "device_phone",
  "projectId": "proj_123",
  "linked": true,
  "observedAt": "2026-09-29T00:00:00Z"
}
```

The following is local-only and is not exported.

```json
{
  "bindingId": "binding_phone",
  "projectId": "proj_123",
  "localProjectKey": "existing-uri-hash",
  "localPath": "/storage/emulated/0/CODEX/mobile-codex",
  "documentTreeUri": "content://provider/tree/example"
}
```

Shared conversations and execution records are kept separate.

```json
{
  "conversationId": "conv_123",
  "projectId": "proj_123",
  "runId": "run_phone_1",
  "parentRunId": "run_desktop_1",
  "baseCheckpointId": "checkpoint_42",
  "deviceId": "device_phone",
  "continuationKind": "context-handoff"
}
```

`(runId, bindingId) -> codexThreadId, codexVersion, importedCheckpointId` is stored only locally. It is normal for a freshly imported shared history to have no executable local threadId.

### Storage tree

```text
state-repository/
  schema.json
  events/<writerId>/<eventId>.json
  checkpoints/<conversationId>/<checkpointId>.json
  blobs/<contentHash>                         # optional later feature

device-local/                                # outside the state repository
  bindings.json
  codex-thread-bindings.json
  sync-cursors.json
  materialized-state.json
```

The event envelope has `schemaVersion`, `eventId`, `writerId`, `sequence`, `entityType`, `entityId`, `parents`, `kind` and `payload`. The sequence and the new event are saved in one local transaction/journal. writerId is an installation instance ID, not a device name, and if restoring or cloning duplicates a writer, a new ID is issued. If different content arrives for the same eventId, it is quarantined rather than overwritten.

Events are not created for every character of a chat delta; completed messages/turns and explicit edit and handoff checkpoints are recorded. A checkpoint states its referenced events and last completed turn, and unfinished work is marked as having uncertain state.

An append-only structure is suitable, but continuously appending to a single JSONL per device leaves Git rebase conflicts and partial writes during sync. Immutable event files are recommended initially. If the number of files becomes a problem later, closed JSONL segments and a manifest are introduced. In either format, causality is never decided by sorted timestamps alone.

A separate mapping is added while keeping the existing SharedPreferences and sessions storage formats. Existing keys are not immediately replaced with shared projectIds. The workspaceKey checks in the move, delete and rename RPCs and the UI are extended gradually. The mapping migration must be rerunnable and have a backup and a completion marker.

## 5. Conflicts, deletion and offline handling

- Event sets are unioned by ID, and receiving the same event again is ignored. Immutable payloads are kept as they are.
- Name and preference settings compare causal parents. If one change includes the other, the latest subsequent change is applied; for concurrent changes, both values are kept for the user to choose. Arbitrary device clocks are never used to overwrite.
- If two devices run in the same conversation, they create different runs. The UI shows the branch and does not mix the responses into one linear conversation. Subsequent runs start from the run/checkpoint the user selects.
- In an offline environment without a central server, a forced single-execution lease is not guaranteed. Presence is informational.
- A project merge links only the project identity. Existing conversationIds/runIds are kept. Conflicts between different settings and multiple local bindings are resolved separately.
- Unlinking locally and deleting a shared project are separate commands. Synced deletions are recorded as tombstones so that they are not revived when re-uploaded from an old device. A shared deletion event must never delete local files or run Codex thread/delete.
- A deletion concurrent with an edit hides the item from the default list while preserving the edit record, and offers a recovery option. Tombstones are not cleaned up automatically while it is unclear whether all devices have observed them.
- Undoing a project merge is not automatically reversed in the first version. The original IDs and merge events are preserved, and a re-split policy is designed separately.
- Other devices can only receive up to the checkpoint that was successfully published before the PC was turned off. The UI shows the last sync time and checkpoint and the number of pending changes.

The Git backend performs fetch → file validation → event union → projection validation → commit → push only in a dedicated clone. Push races are retried a limited number of times after fetching, and force pushes are never used. `.git` control files, hooks, symlinks, path escapes and oversized files received as remote data are never executed. On failure, the local outbox is kept and success is never shown.

Non-Git backends also only implement a contract for listing, reading and safely publishing immutable objects. Do not assume every backend provides optimistic concurrency or atomic renames. If listing is delayed or some checkpoint objects are missing, it is not published as a complete checkpoint. Additional backends are implemented when needed.

## 6. Codex resume and the Desktop companion

The official [Codex App Server documentation](https://learn.chatgpt.com/docs/app-server) describes resume/fork/read of stored threads, execution events and dynamic tools stored in the rollout. Do not assume that the current API in that documentation matches what the Android bundle `0.155.1` supports.

`resumeRemote` in the current source passes the threadId and the current cwd, permissions and instructions. `thread/read(includeTurns=true)` is partly used for recovering past images. These two features can be reused to resume local sessions and collect history for export. However, it was not confirmed that a `thread/read` response is by itself raw Codex history that can be imported again.

There are two levels of continuation.

1. **Context handoff**: read the selected completed checkpoint and create a new Codex thread on the target device. Link a new run under the shared conversation. Past messages, task summaries and unfinished items are explicitly passed as records, and tool calls are not re-executed. Large histories are handed off as a summary that states the excluded scope plus related content the user selects. This is never presented as restoring the same internal state as the original session.
2. **Native session transplant**: separately experiment with the exact per-version export/import contract, compaction, tool schemas, attachments, path handling and resumability. Until verified, copying rollouts, replacing SQLite or arbitrary thread/inject_items are not adopted as product paths.

A transcript is enough for browsing a chat, but native resume additionally needs Codex's stored state. In-memory processes, in-progress shells, approval futures and execution grants are not moved by any method. Context handoff is recommended for the first version.

Before continuing, the target device checks the local binding, file access, authentication, model availability and needed tools. Because the source code state may differ, optional commit/dirty checkpoints are compared and differences are shown. Sync does not fix file differences. If the model/effort is unavailable, it is not silently changed to another value; the user is asked to choose.

A Desktop companion is needed. Android's app-private storage cannot be used as is on Desktop, and there is currently no Node server to reuse. However, there is no reason to create a separate npm release or general-purpose sync package from day one.

- Start as a small Node CLI in `packages/desktop-companion/` in the same repository. Check package name availability at release time.
- Minimal commands: `init`, `status`, `projects list`, `projects bind`, `projects merge`, `export`, `import`; `sync` after Git is introduced; `continue` after context handoff is introduced.
- Verify the same fixtures on Android and Desktop with an initial local folder exchange, then add Git.
- Android uses a pure Java domain/codec, and Desktop uses a JS adapter. The shared assets are the JSON Schema, golden fixtures and identical input/output rules. A new resident Node service is not forced on Android just to share a small format.
- Features that directly modify all chats, SQLite and settings of the existing Desktop Codex app are not included. Sessions managed by the CLI are supported first, and collecting existing Desktop chats is a separate scope that requires verifying supported APIs and per-version adapters.

## 7. Implementation phases and completion criteria

| Phase | Implementation | Completion criteria |
| --- | --- | --- |
| 0 | Current review and per-version resume experiment plan | Storage boundaries, security exclusions, and the difference between context handoff and original resume are stated |
| 1 | Shared Project / local binding mapping, project linking and merging | Two projects with the same name stay separate; one project is shown after an explicit merge; kept after restart; folder contents unchanged; projects without a binding can only be browsed |
| 2 | Portable export/import, a small Desktop CLI, event reducer | Round trip between two independent temporary homes, duplicate import, concurrent changes, missing files, corruption, schema errors and secret fixtures verified; current local IDs preserved |
| 3 | Conversation snapshots, runs and context handoff | New local execution with each device's independent authentication; shared history and local thread binding kept; no tool/approval re-execution; continue from already delivered state after the PC is off |
| 4 | User's personal Git remote + manual sync | Uses a separate clone; offline outbox kept; push races, deletion propagation, branches, authentication failures and interruption recovery verified |
| 5 | Automatic sync, additional backends when needed | Battery and background limits, locking, retries, last success display and sensitive data blocking verified |

Feature implementation proceeds in small steps starting from phase 1. The first verification is Java/JS fixtures, then the Android UI in desktop/narrow viewports, and finally Android physical device SAF and round trips with Desktop. Unit tests or a successful APK build are not substituted for physical device verification.

## 8. Expected files to change

| File | Planned change |
| --- | --- |
| `app/src/main/java/dev/mobilecodex/app/core/ProjectRegistry.java` | Preserve existing keys and integrate with a separate shared ID mapping; separate legacy recovery from import |
| `app/src/main/java/dev/mobilecodex/app/DocumentStore.java` | Linking and unlinking local bindings, browsing remote-only projects and restricting execution |
| `app/src/main/java/dev/mobilecodex/app/Engine.java` | Sync RPC boundary, conversation/run to threadId mapping, export snapshot, continuation |
| `app/src/main/java/dev/mobilecodex/app/core/sync/` (new) | ProjectIdentity, DeviceBinding, PortableEvent, reducer, codec, validation and migration |
| `app/src/main/java/dev/mobilecodex/app/SyncStore.java` (new) | App-private journal, outbox and mapping persistence |
| `app/src/main/java/dev/mobilecodex/app/GitSyncBackend.java` (later, new) | Git operations only for the state repository; separate from the existing read-only git helper |
| `app/src/main/assets/web/app.js`, `ui-core.js`, `index.html`, `translations.js` | Display a single shared project, UI for device link state, merging, folder linking and sync state; preserve existing RPC scope |
| `schema/sync/`, `tests/fixtures/sync/` (new) | Versioned format and shared Java/JS success and failure fixtures |
| `packages/desktop-companion/` (new) | Local bindings, file exchange, Codex adapter, later Git CLI |
| `app/src/test/java/dev/mobilecodex/app/core/ProjectRegistryTest.java`, `EngineOfflineSessionTest.java` | Regression verification of existing local recovery, deletion and execution restrictions |
| `app/src/test/java/dev/mobilecodex/app/core/sync/`, `tests/sync*.test.cjs` (new) | Verification of identification, merging, idempotence, concurrent changes, safe import and migration |

`AccountProfiles`, the existing authentication and permission settings, and actual project files do not need to be moved or restructured for the sync implementation. No API for exporting the whole CodexHome is created.

## 9. Risks and verification items

| Risk | Mitigation and verification |
| --- | --- |
| Credential leaks | Exporting settings/state snapshots wholesale is prohibited; credential recovery directories are also excluded; remotes containing userinfo and free-text secret fixtures are blocked |
| Public remotes, or no way to confirm privacy for generic Git | Show the possibility of being public in the backend settings and review exports; private status is not guaranteed regardless of provider; decide the policy before automatic publishing |
| Git conflicts, incomplete transfers | Immutable events; dedicated clone; only verified checkpoints shown; limited retries for push races |
| Duplicate conversations | Global conversationId/eventId, stable local mapping of origin IDs, repeated import tests |
| Stale state | Show the lastSynced checkpoint and observation time; a remote running indicator is never interpreted as locally executable state |
| Schema migration | Stop the import on unknown required versions; apply after staging validation; preserve originals and backups; test rerunning partial migrations |
| Different Codex versions | Generate schemas per runtime and verify capabilities; reject unsupported native transplants; choose context handoff |
| OS, paths, attachments | Relative project references and a local resolver; no absolute path substitution; show missing attachments; verify traversal, symlink and size limits |
| Concurrent work | Run forks and an explicit baseCheckpoint; never claim a forced lock is guaranteed |
| Confusing deletion with unlinking | Separate local detach from shared tombstones; never delete files or re-execute remote approvals |
| Differences in installed tools | Skills/plugins as reviewed references only; show missing tools; no automatic installation or permission granting |
| Storage growth | Record per completed turn; large results are opt-in; define segment and checkpoint retention policies later |

## 10. Final recommendation

Make Shared Project / Device Binding the first implementation unit. Keep the existing local keys and storage while adding shared IDs and conversation lineage, and verify state movement first with local export/import. After confirming the Desktop companion and bidirectional context handoff, add a personal Git remote as the first network backend.

The first product scope is project linking and explicit merging, sharing selected chat history, starting a new local run from a completed checkpoint, and manual sync. Automatic sync, additional cloud backends, complete transplanting of original Codex sessions and syncing source files are not included in this scope.

## Basis and verification status

- Analyzed by reading the current repository sources and related tests. No app code was changed in this review, and no tests, builds or physical device round trips were run.
- `select`, `selectProject`, `directDirectory` and `requireWorkspaceAvailable` in `DocumentStore`; `fromJson`, `restoreLegacyKey` and `toJson` in `ProjectRegistry`.
- `persistSessions`, `restoreSessionProjects`, `threadStartParams`, `resumeRemote`, `send`, `resume`, `deleteSession`, event handling and `projectDirectory` in `Engine`.
- `CodexHome`, `AccountProfiles`, `AttachmentStore`, `ImageStore`, `PersonalInstructions`, `SkillImporter`, `DevTools`, `ToolCatalog`.
- localStorage and skill/plugin/MCP RPCs in `app.js`; `EngineOfflineSessionTest`, `ProjectRegistryTest`; `package.json`, `app/build.gradle`, `tools/runtime-lock.json`.
- The official [Codex App Server](https://learn.chatgpt.com/docs/app-server), checked on 2026-09-29. Features in the latest documentation must be verified separately against the bundled 0.155.1.
