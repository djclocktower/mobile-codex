# Cross-device project sync

Mobile Codex 0.2.5 shares project IDs, names and explicit merge history between Android devices, or between Android and a PC companion tool, without installing a separate server. Projects with the same name are never merged automatically. Local folder links stay on each device.

The Android app exchanges project information by exporting and importing JSON files. The GitHub connection feature remains only in the PC companion tool. Automatic sync, transferring chats and task history, and integration with the official Codex Desktop are not included yet. Source files are managed separately.

## Sync scope

| Item | Behavior |
| --- | --- |
| Project IDs, names, explicit merge history | Shared through a JSON file |
| Local work folder | Linked separately on each device. Different paths can be used |
| Chat history, in-progress tasks, source files | Not synced |
| Login, credentials, settings | Kept on each device |
| When it runs | The user runs preview and apply. No automatic background sync |


## Running on a PC

Node.js 20 or later is required. It runs inside the repository, so no separate global installation is needed. A PC with only the Android app installed does not get this companion tool.

```powershell
node packages/desktop-companion/cli.cjs init
node packages/desktop-companion/cli.cjs projects add "mobile-codex"
node packages/desktop-companion/cli.cjs projects list
```

Use the `projectId` that is printed. Replace `proj_EXAMPLE` in the example below with the actual ID.

```powershell
node packages/desktop-companion/cli.cjs projects bind proj_EXAMPLE "C:\CODEX\mobile-codex"
node packages/desktop-companion/cli.cjs export "C:\Transfer\project.json" proj_EXAMPLE
```

The output folder must already exist, and existing files are not overwritten. For multiple projects, list the IDs one after another. You can check the result before importing.

```powershell
node packages/desktop-companion/cli.cjs import "C:\Transfer\phone.json" --dry-run
node packages/desktop-companion/cli.cjs import "C:\Transfer\phone.json"
node packages/desktop-companion/cli.cjs status
```

The default state file is `~/.mobile-codex/projects.json`. Authentication, settings and chat files in `~/.codex` are never read or modified. Specify a separate test store with `--home`.

```powershell
node packages/desktop-companion/cli.cjs --home "C:\Temp\mobile-codex-test" init
```

## GitHub sync repository

The PC's `gh` login account is used. Create a separate private repository that the account can write to, then connect it. Replace `OWNER/REPO` in the example below with that repository.

```powershell
node packages/desktop-companion/cli.cjs sync connect OWNER/REPO
node packages/desktop-companion/cli.cjs sync push proj_EXAMPLE
node packages/desktop-companion/cli.cjs sync status
node packages/desktop-companion/cli.cjs sync pull --dry-run
node packages/desktop-companion/cli.cjs sync pull
```

`push` uploads only the specified projects, and `pull` fetches the project information from the repository. A Git commit is created on `projects.json` in the default branch through the GitHub Contents API. The file's existing SHA is checked, and if another device updated it at the same time, it is read again, the events are merged, and it is retried up to 3 times. Uploading the same information again does not add a commit.

Existing local folders and credentials are not uploaded. The connection information is stored locally in `~/.mobile-codex/sync.json`, and tokens are not copied. It stops if the repository becomes public or if the repository ID or default branch changes. Currently, the exchange happens only when a command is run. For the Android app, export and import JSON files.

## Exchanging on Android

1. Press **Export project** in the project menu and choose where to save.
2. Deliver the JSON file to the other device by whatever means you prefer.
3. On Android, press **Import projects** under adding a project.
4. Select the file, check the project names, the number of new changes and the merge history, then press **Import**.
5. Run **Link local folder** for the new project. Tasks cannot run in that project until it is linked.

Cancelling the preview or file selection leaves the state unchanged. If the local project state changed after the preview, import again. If Android recreated the screen during file selection, start the import again.

## Grouping into the same project

After importing the project information from both sides onto one device, use **Merge projects** on Android or the PC command.

```powershell
node packages/desktop-companion/cli.cjs projects merge proj_SOURCE proj_TARGET
```

The target name is used, and the ID that sorts first is kept as the representative ID. The existing IDs also remain valid as aliases. Exporting the result again and importing it on the other device applies the same relationship. Folders and source files are not merged. The current version does not support undoing a shared ID merge.

## Name conflicts

If the name is changed independently on two devices, both values are kept. Choose one in Android's **Resolve name conflict** or settle it with `projects rename <projectId> <name>` on the PC. Exchanging the result again resolves the conflict. During a conflict, the default display name is decided by sort order.

## Exchange scope and storage

The file contains only the version, project event IDs, the authoring device ID, project IDs, names, merge counterpart IDs and preceding event IDs. Local paths, bindings, chats, sources, settings and credentials are excluded. Past project names remain in the history, so check them before sharing. If a name contains a known token pattern, the exchange is rejected, but arbitrary secret strings in general cannot be detected.

Importing the same events again does not apply them twice. Events with the same ID but different content, unknown fields, duplicate JSON keys, invalid UTF-8, and broken or circular history are rejected. Links removed locally are not revived by importing an old file again.

The initial limits are 1 MiB for the exchange file and the full event history, 1,024 events, and 512 UTF-16 units per name. Direct name input on Android keeps the existing 200-character limit. History compaction, signing and encryption are not provided yet. Importing also applies merge relationships, so use files exported from your own trusted devices.

Android backs up the existing registry before adding the event history, and keeps project and binding IDs. Changes are applied in memory after saving succeeds. The PC uses a per-command lock and temporary file replacement. If a `.writer-lock` is left behind after an abnormal exit, make sure no companion tool is running and then remove only that lock directory.

## Verification

```powershell
npm test
npm run test:project-layout
# JAVA_HOME: JDK 17 or later, JSON_JAR: absolute path to the org.json JAR
npm run test:project-transfer
```

The last command round-trips a file through the actual Android project registry Java code and the PC CLI. The JUnit targets are `PortableProjectsTest`, `ProjectTransferFilesTest`, `ProjectIdentityIntegrationTest` and the existing project/offline session regression tests. Browser verification uses a mock native bridge at 320, 393 and 1280px to run import confirmation and cancellation, name conflict selection and export.

Automated verification does not replace a real Android device, file selection and saving through document providers, or actual file transfer between a PC and a phone.
