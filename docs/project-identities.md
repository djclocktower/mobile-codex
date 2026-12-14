# Shared projects: phase 1

Follow-up implementation: [Project information file exchange](project-transfer.md).

This phase separates a project's common ID from this device's folder link. Data transfer with other devices, a Desktop CLI and Git sync are not included yet.

## Use

- From a project's `+`, link a local folder or create a project without a folder.
- In the project menu's `Merge projects`, select the items to group into the same project and confirm. Projects are never merged automatically, even if their names match.
- After merging, the target project's display name and default folder are used. The local project key and folder of existing chats do not change.
- If there are several links, choose the link to use for new chats in `Default local folder`. Chats that are open are not moved.
- In a project without a local folder, history can be browsed. New work runs after linking a folder.
- Since 0.2.0, unlinking a local folder moves that link's chats to general chats. The actual folders and files are not deleted. The merged project's other links and chats are kept. The default folder shown for general chats is `Codex`, which uses the existing in-app work path.

There is no UI to undo a project merge yet. Check the selected projects and folders on the confirmation screen.

## Storage and compatibility

`identities` schema version 1 is added inside the Android `projects.registry`. The logical projects, aliases, device ID, binding IDs and default binding are saved in one go together with the existing `{key,name,uri}` data. Shared IDs and local paths are separated in the model, but local storage in this phase remains a single transaction.

The existing registry is preserved in `registry-before-identities-v1` on the first migration. The `workspaceKey` of existing chats and `sessions.json` are not rewritten for merging. New IDs are issued randomly and kept across restarts and reconnections. Unsupported identity schemas and corrupted mappings are never arbitrarily replaced with new IDs.

The device ID is a local identifier for this installation. A list of other devices, remote bindings and live connection status are not provided yet. The `uri` in the current `projects` response is for this device's UI and is not a target of a future sync export.

The new RPCs are `projects.create`, `projects.merge` and `projects.prefer`. These changes are rejected while a Codex turn or Pro request is in progress. If saving fails, no success response or changed in-memory state is left behind.

The 0.2.0 general chat migration preserves the first original in `sessions-before-general-workspace-v1.json`. Before an explicit project unlink, `sessions-before-project-remove-<UUID>.json` is preserved separately. If saving the chat file fails after the unlink tombstone is saved, the partial completion is reported as an error, the original chat file and copy are kept, and the migration is retried on restart. It never returns a success response or deletes chats. A simple loss of SAF permission and shared projects that do not yet have a folder are kept as live bindings, so they are not migrated to general chats.

## Verification

Run on 2026-09-29 in a separate worktree on Windows.

- Pure Java: the existing 4 ProjectRegistry and 8 SharedProject tests passed.
- Full Android: 170 of 173 passed. All 38 project-related tests (ProjectRegistry 4, SharedProject 8, EngineOfflineSession 21, ProjectIdentityIntegration 5) passed.
- Full JavaScript: 149 passed. Includes double clicks, failure, cancelling confirmation, the shared list, the original chat link and blocking sends without a folder.
- After the final focus handling fix, the related 20 UI tests and the new browser check were rerun and passed. Focus and cancellation in the input field for creating a project without a folder were also checked.
- Android `lintDebug` passed.
- Chromium: new screens at 320/393/1280px. Focus after merge and cancel, default folder selection, the no-folder state and horizontal overflow were checked. The native bridge is a test double.
- Existing browser layout: 320/393/800/1280px, light/dark themes, keyboard height and sheet behavior checks passed.

The three items that failed in the full Android check are sources not included in this change.

| Test | Observed failure |
| --- | --- |
| `AppUpdatesTest.providerSharesOnlyDedicatedUpdateDirectory` | The APK at a Windows path could not be resolved as an AndroidX FileProvider configured root |
| `LinuxRuntimeTest.damagedInstallationIsRemovableWithoutDeletingLinkedProject` | Insufficient permission to create symbolic links on Windows |
| `ChangeReviewTest.rejectsTraversalGitInternalsAndSymlinks` | Insufficient permission to create symbolic links on Windows |

The check command used `-x verifyRuntime` with `testDebugUnitTest`. These are source compilation and unit checks in a new worktree without the release native runtime copied in, not APK packaging or physical device verification. Actual Android SAF selection, relaunching the app and a round trip between two devices have not been run yet.

Browser recheck: `npm run test:project-layout`. Result images are generated in `artifacts/project-identity-preview/`. The overall development direction follows the [sync design](cross-device-sync-design.md).
