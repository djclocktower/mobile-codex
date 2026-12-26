# Ensemble architecture

Ensemble is one app for three coding agents: Claude, Codex and Gemini. They run
through the user's own subscriptions, on the user's own device, in the user's own
project folder. The Android app and the PC app share the engine
(`app/src/main/java`), the agent runner (`app/src/main/assets/rooms`) and the
screen (`app/src/main/assets/web`).

## Product rules

Every design decision is checked against these. If a feature needs a paragraph to
explain, it does not belong on the main screen.

1. **One tap to connect.** Each agent has a single **Connect** button. The app
   installs what is missing, opens the browser and notices when it is done. Nobody
   copies a code unless the automatic way failed.
2. **Any one agent is enough.** No agent is special. Codex is not a prerequisite.
3. **One rule for working together.** The composer shows who is on the job. One
   agent selected: that agent does it. Two or more: they work as a team. There are
   no modes to choose. `@name` sends a message to just that agent.
4. **Teams really share the work.** A lead splits the job, teammates work at the
   same time in the same project, talk to each other while working, cannot
   overwrite each other's files, and check each other's results.
5. **Everything is visible and reversible.** Each command and edit is shown where
   it happened. Each turn has a checkpoint and can be undone.
6. **One access setting**: Read only, Ask first, Full access.

## Layers

| Layer | Where | Job |
| --- | --- | --- |
| Screen | `assets/web` | Preact + htm ES modules, no build step. Draws `state`, sends actions. Holds no truth of its own except drafts and layout. Android's WebView may be as old as version 88 (`UpdateWebViewActivity` asks for an update below that), so newer CSS only refines and `older.js` adds the few missing functions. |
| Bridge | `window.Native.postMessage`, `window.mobileCodexEvent` | JSON messages. Android: a WebView interface. PC: `desktop/shim.js` over loopback HTTP. |
| Engine | `Engine.java` and collaborators | Sessions, accounts, approvals, teams, checkpoints. The only source of truth. |
| Runner | `assets/rooms` | Node service that owns the Claude and Gemini CLI processes and the MCP tools they get. |

## Bridge

`Native.postMessage(JSON.stringify({id, action, args}))` is answered by the event
`response {id, result, error}`. The engine also pushes events:

| Event | Data |
| --- | --- |
| `state` | The full snapshot below. Sent whenever anything but streaming text changes. |
| `checkpoint.changed` | `{threadId, checkpoint}`: also for messages older than those in `state`. |
| `message.delta` | `{threadId, id, partId, delta}`: append to one text part. A part that does not exist yet is created at the end. |
| `step.delta` | `{threadId, id, partId, delta}`: append to one step's `output`. |
| `notice` | `{message, tone}`: a toast. `tone`: `info`, `success`, `error`. |
| `error` | `{operation, message, threadId}` |
| `files.changed` | The project's files changed. |
| `terminal.output`, `terminal.state` | The user's own terminal. |
| `attachments.picked`, `voice.state`, `voice.changed`, `updates.changed`, `notifications.changed`, `notification.open`, `widget.open`, `theme`, `viewport` | Native integrations. |

### Snapshot

What the screen uses. `ready`, `busy`, `status`, `threadId` and `workspace` are only
for the floating chat and tests.

```js
{
  version, platform: 'android' | 'pc',
  agents: {                         // one entry per agent: claude, codex, gemini
    claude: Agent, codex: Agent, gemini: Agent
  },
  projects: [{key, name, path, available, git: bool, branch, repo}],     // repo: 'owner/name' when it came from GitHub, else ''
  project: {key, name, path, git, branch, repo} | null,          // selected; null = no project
  threads: [{id, title, projectKey, updatedAt, members: [agentId], status: 'idle'|'working'|'approval'|'unread'|'error'}],
  thread: Thread | null,            // open thread; null = new chat
  draft: {members: [agentId], lead: agentId, access: 'read'|'ask'|'full'},   // used for a new chat
  approvals: [Approval],            // every thread, oldest first
  github: {state: 'disconnected'|'connecting'|'connected', login, error,
           code,                    // while connecting: what to enter on GitHub's page
           oneClick: bool,          // false: this build has no name at GitHub, so people sign in with a token
           copy: {repo, percent} | null},                  // a repository on its way here
  permissions: {allFilesAccess: bool}, phone: {connected, enabled, …},
  recovery: {reason: 'chats'|'list'|'space', copy, chats, damaged: [title]},   // only when chats cannot be read, see session-recovery.md
}
```

```js
Agent = {
  id, name,
  state: 'unknown'|'disconnected'|'connecting'|'connected'|'error',
  // While connecting:
  step: 'preparing'|'installing'|'opening'|'waiting'|'finishing',
  progress: 0..1 | null,            // null = indeterminate
  detail: 'one plain sentence',
  url: '' ,                         // sign-in page, to open again
  needsCode: bool,                  // automatic return failed: the CLI wants a pasted code
  log: '',                          // last output of the setup, for "Show details"
  error: '',                        // what went wrong and what to do, plain words
  // When connected:
  account: 'me@example.com', plan: 'Max',
  accounts: [{key, email, plan, active}],     // codex only; others []
  models: [{id, label, efforts: ['low', …], default: bool, fast: bool,
    defaultEffort, hint}],          // the effort it has by itself (codex only), and what to know about the model
  model, effort, fast,              // the choice for new turns
  usage: [{label, remaining: 0..100, resetsAt: ms|0, other}],   // other: true for a limit of models that are not in use (gemini)
}
```

```js
Thread = {
  id, title, projectKey, members: [agentId], lead: agentId, access: 'read'|'ask'|'full',
  working: bool, messages: [Message], history: {hasMore, beforeId},
  runs: [TeamRun], queued: [{id, text, to, attachments}],
}
Message = {
  id, role: 'user'|'assistant'|'system', agent: agentId, createdAt, endedAt,
  status: 'streaming'|'complete'|'interrupted'|'error', error,
  text,                             // plain text of the final answer, also used as context
  parts: [Part],                    // what to draw, in the order it happened; may be missing on old messages
  to: [agentId], attachments: [{id, name, mime, size, image: bool}],     // user messages
  runId, taskId, phase: 'plan'|'task'|'review'|'reply'|'report',          // inside a team run
  checkpoint: Checkpoint | null,
}
Part = {id, type: 'text', text}
     | {id, type: 'thinking', text}                      // Gemini's command line tool does not report any
     | {id, type: 'image', images: [{id, name, mime}], state: 'generating'|'completed'|'failed', error}
     | {id, type: 'step', kind: 'command'|'edit'|'create'|'delete'|'read'|'list'|'search'|'web'|'tool'|'team'|'phone',
        title,                      // the command, path or query itself: "npm test", "src/app.js"
        state: 'running'|'done'|'failed'|'denied', at, ms,
        output, exitCode,           // output is capped at 16 KB, tail kept
        path, to, additions, deletions, diff}       // unified diff for edits, capped at 64 KB
Checkpoint = {id, files: [{path, status: 'added'|'modified'|'deleted', additions, deletions,
                      unsure: bool}],        // no step of the turn explains this change: undone only with `all`
              additions, deletions, undone: bool, canUndo: bool,
              all: bool,                      // whether the undo took the unsure files along
              left: [path]}                   // changed too, but never touched by an undo
```

```js
TeamRun = {
  id, messageId,                    // the user message that started it
  status: 'planning'|'working'|'reviewing'|'reporting'|'done'|'stopped'|'failed',
  lead, members, startedAt, endedAt, note,
  tasks: [{id: 't1', title, brief, owner, reviewer, after: ['t0'],
           status: 'waiting'|'working'|'review'|'changes'|'done'|'failed'|'skipped',
           summary, reviewNote, verdict: ''|'approved'|'changes', rounds, files: [path], startedAt, endedAt, messageIds: [id]}],
  notes: [{id, from: agentId|'user', to: agentId|'all', text, taskId,          // what they said to each other
           verdict: ''|'approved'|'changes', at}],                             // set when the note is the result of a review
  agreements: [{name, value, by, version, at}],                           // what several tasks do the same way; tasks name them in `uses`
  claims: [{path, owner, taskId}],
  checkpoint: Checkpoint | null,    // everything since the run started; the messages of a run have none of their own
}                                   // request, turnsUsed, planned, trouble, open and byUser are the engine's own notes
Approval = {
  id, threadId, agent, taskId,
  kind: 'command'|'edit'|'tool'|'question'|'permission',
  title, detail, command, path, diff, reason,
  outside: '',                      // where an edit really lands, one path per line, when that is not in the project
  canAlways: bool,                  // offer "Always allow in this chat"; never for edits outside the project or in .git; for a command it means this command in this folder
  questions: [{id, header, question, options: [{label, description}], multiple, secret, other: bool}],
}
```

### Actions

| Action | Args | Effect |
| --- | --- | --- |
| `state` | | Returns the snapshot. |
| `sessions.recover` | `copy` | Brings back the good copies that `recovery` offered, or tries again for `space`. |
| `connect.start` | `agent, add, update` | Installs what is missing, signs in, checks. Progress arrives in `agents[agent]`. Does nothing when already connected, unless `add: true` (Codex): then it signs in another account, and cancel keeps the current one. `update: true` (Claude, Gemini) downloads the newest version of a connected agent, which is how new models arrive; if it fails, the old version stays. |
| `connect.open` | `agent, manual` | Opens the sign-in page again. `manual: true` = "the browser did not come back": sets `needsCode`. |
| `connect.code` | `agent, code` | Only when `needsCode`. Accepts a code or a whole callback URL. |
| `connect.cancel` | `agent` | |
| `connect.signOut` | `agent` | |
| `connect.switch`, `connect.remove` | `agent, key` | Codex accounts. |
| `agent.set` | `agent, model, effort, fast` | |
| `chat.new` | `projectKey` | |
| `chat.open` | `id` | |
| `chat.setup` | `members, lead, access` | For the open thread, or for the draft. Any subset. Less access counts at once: what an agent asks for from then on is refused, and Codex, which cannot be held back in the middle of a turn with full access, is stopped. More access counts at once too: Full access also answers what already waits for permission, but not questions. Only a turn that began read-only stays read-only. |
| `chat.send` | `text, attachments, to, threadId` | `threadId: ''` for a new chat. While an agent is working the message is queued, or with `now: true` steers the running turn. While a team is working, `to` with one member hands it the text as a note, and `now: true` without `to` gives it to the lead; `now: true` with `to` stops the team and asks only those. Messages with files wait. |
| `chat.stop` | `threadId` | Stops everyone who is working in the chat. |
| `chat.unqueue` | `id` | |
| `chat.rename`, `chat.delete`, `chat.fork` | `id, title / id, keep / id, messageId` | Deleting also removes the chat's pictures and files, unless another chat has them. `keep`: attachments of unsent messages. |
| `chat.history` | `beforeId` | `{messages, hasMore, beforeId}` |
| `team.stopTask`, `team.retryTask` | `runId, taskId` | The rest of the team goes on. Retrying also works after the run has ended or the app was restarted: the run goes on. |
| `team.note` | `runId, to, text` | The user talks to the team while it works. |
| `approval.respond` | `id, decision: 'once'|'always'|'deny', answers: {questionId: [value]}, note` | |
| `checkpoint.diff` | `id, path` | `{diff}` |
| `checkpoint.undo`, `checkpoint.redo` | `id, all / id` | Restores the files as they were before / after the turn. Files that are `unsure` only with `all: true`. |
| `project.pick`, `project.create`, `project.open`, `project.rename`, `project.remove` | | |
| `git.status` | | `{git, branch, files: [{path, status, staged, additions, deletions}], askScripts, github: {ahead, behind, published, base}}`. `github` is only there for projects from GitHub and compares with what GitHub had at the last `github.check`. `askScripts`: the project has scripts of its own that a commit would run (hooks, filters, signing), and the user was not asked yet. |
| `git.diff` | `path` | `{diff}` |
| `git.commit` | `message, scripts?` | Commits everything shown in `git.status`. `scripts` (true: run the project's own scripts, false: leave them out) is the answer to `askScripts` and is remembered for the project. |
| `git.branches`, `git.switch` | `/ branch, create` | `{current, branches: [{name, here}]}`; `here: false` is only on GitHub. Not while an agent works in the project. |
| `github.connect`, `github.open`, `github.cancel` | | Asks for a code, opens GitHub's page for it, gives up. |
| `github.tokenPage`, `github.token` | `/ token` | Opens GitHub's page for a new token, filled in; signs in with one. |
| `github.signOut` | | Forgets the sign-in. |
| `github.repos` | `page` | `{repos: [{name, about, private, archived, pushedAt}], more}`, 100 a page |
| `github.copy`, `github.stopCopy` | `repo` | Copies a repository into the app's storage and opens it; one that is already here is only opened. |
| `github.check` | | Asks what is new: `{pull: {number, title, url} \| null}` |
| `github.push`, `github.pull` | | The branch that is checked out. A merge that would conflict is taken back. |
| `github.propose` | `title, body, scripts?` | Commits what is left, on a new branch if this is the main one, pushes, and opens a pull request or returns the open one. |
| `files.list`, `files.read`, `files.search`, `files.grep` | `path` / `query` | |

Existing native actions keep their names: `attachments.*`, `voice.*`,
`terminal.*`, `updates.*`, `notifications.*`, `instructions.*`, `ui.*`, `linux.*`.

## Signing in

All three CLIs support a browser sign-in that returns to a local port by itself.
Each only does so when it believes a browser is available, so the app gives it one:

- **Codex**: `account/login/start {type: 'chatgpt'}` returns `authUrl`, which
  returns to `127.0.0.1:1455`. `chatgptDeviceCode` is the fallback.
- **Claude**: `claude auth login` with `BROWSER` pointing at the app's opener
  script and without `SSH_CONNECTION`. The opener receives a URL with
  `redirect_uri=http://localhost:<port>/callback`.
- **Gemini**: `agy login` with `DISPLAY` set and an `xdg-open` (macOS: `open`)
  that is the app's opener first on `PATH`.

The opener hands the URL to the app, which opens it: a Custom Tab on Android, the
default browser on a PC. When the CLI exits successfully the app checks the
account and, on Android, brings itself back to the front. If the CLI asks for a
code instead, `needsCode` is set and the screen shows one field.

## Teams

`TeamRun` (Java, no Android or I/O dependencies) is the state machine; the engine
only starts turns and carries messages.

1. **Plan.** The lead gets the request with the team roster and the team tools.
   A simple question it just answers: no plan, the run ends, and it reads like a
   normal chat. For real work it calls `team_assign`.
2. **Work.** Every task whose `after` is done starts at once, one task per agent
   at a time, all in the same project folder. Editing a file claims it for the
   task; another agent editing it is refused and told who has it. A note to a
   teammate reaches it with its next tool result.
3. **Review.** A finished task that changed files goes to another member, which
   answers with `team_review`. `changes` sends it back once or twice at most.
   The lead can mark a small task `check: false`; it is then not checked.
4. **Report.** The lead gets the board and closes with one answer to the user.

What members have to know from each other goes through the run, not through messages
they write. Models read and write text whatever we do, and a code of our own would only
cost them accuracy; what can be saved is saying things twice, telling those who do not
need it, and reading whole files to find out what happened. Therefore:

- **Agreements.** What two tasks must do the same way (a signature, a format, a path)
  is written down once, in `team_assign` or with `team_agree`. A task names what it
  relies on in `uses`; its owner and its checker get the current value in their
  briefing, and at once when it changes. Everyone else sees only the name. Nobody can
  replace a value without having seen it, and whoever changes one is told which
  finished tasks were built on the old one.
- **Changes come from the project.** A checker gets the exact diff of the task's files
  since the task began, made by the app from its own snapshots (`ChangeText`: 10,000
  characters a file, 24,000 in all, larger ones are named). The second check shows
  only what is new since the first. Anyone gets the same with `team_board {show: 't1'}`.
- **Findings are entries**, `{file, line, problem, expected}`, numbered for the answer.
  Approving needs no words.
- **Nothing twice.** `team_board` shows only what is new since the last look in that
  turn. An agent whose session still has the request and the working rules from an
  earlier turn of the run gets a short reminder instead (`StartTurn.brief`).

The run is bounded: at most 8 tasks, 2 review rounds per task and 30 agent turns.
A turn may take as long as it needs; only ten minutes without any sign of life end
it. A command may run for ten minutes and is then stopped, and the agent is told
so. A member that fails or runs out of quota has its unfinished tasks given to
another connected member. After a restart the run shows as stopped. A member with
less than 25% of its limit left when the run starts checks work or takes an `any`
task only when nobody else can.

`Teams` connects this to the engine: it starts a run when a message without
`@name` goes to a chat with two or more members, turns its commands into turns of
`Turns`, attaches notes to tool results, asks for file claims before an edit, and
finds out from `Checkpoints` what a command changed. Every member has a session of
its own per chat, so all of them really work at the same time, and a request for
approval holds up only the one who asks.

| Tool | Who | |
| --- | --- | --- |
| `team_assign` | lead, while planning or when woken | `tasks: [{title, brief, owner, after, files, uses, check}], agreements: [{name, value}]`. `owner: 'any'`: whoever is free first. |
| `team_agree` | all | `name, value`. Fixes or changes an agreement. |
| `team_board` | all | `show`. The board, agreements, notes and claims; with `show` one task with its changes, or one agreement. |
| `team_note` | all | `to, text`. A question to a teammate who has no turn left gets one short reply turn. |
| `team_review` | reviewer | `verdict: 'approve'|'changes', findings: [{file, line, problem, expected}], notes` |

Claude and Gemini get these through the MCP server; Codex gets them as dynamic
tools, which it only accepts in `thread/start`. A Codex thread from before the
chat had a team, or with older team tools (`ToolCatalog.TEAM_VERSION`), is therefore replaced, and the new one is told the story so far.
In a team chat Codex asks before every patch and command (`untrusted`), which the
app answers itself where the access setting allows it: that is how it can refuse a
file someone else is working on. Codex's own helper agents are switched off there. Its goals are switched off in
every chat: with one, Codex starts turns by itself, which no team knows about.
All of them reach the same `TeamRun`.

## What a chat costs

Measured for Codex with the real `codex` against a local stand-in for its service. Cached
input costs 1/20 of new input and output five times as much, so what counts is the
model, the effort, the length of the chat and the number of turns; the app's own
tools and instructions (about 8,500 of 54,000 characters) hardly do. Therefore:

- Every `turn/start` names the effort. Codex otherwise keeps that of the turn
  before, even when the model changes.
- `thread/start` and `thread/resume` set `model_auto_compact_token_limit` to
  120,000, unless the user's `config.toml` sets it; Codex waits for about twice as
  many. The first resume of a thread decides, later ones are ignored, so
  `codexConfig` goes with all of them.
- `ToolResults` cuts what an agent reads of the app's tools: files at 40,000
  characters (`offset` and `limit` get the rest), command output at 30,000, lists
  to bare names. Claude and Gemini have no other way into the project.
- agy shortens a chat at 120,000 tokens (`AGY_CLI_AUTO_COMPACT_OVERRIDE`), not at
  several hundred thousand.
- What was sent before is never changed, only added to, or the cache is lost.

## GitHub

`GitHub` holds the account and `GitHubApi` the few requests; `ProjectGit` does the rest with
Git itself. The sign-in is in `github.json` in the app's private storage, readable by the
user only. It is never in a project, an address, a command line, a snapshot or a prompt.
Git gets it through its environment, for one address and one command. Settings of the
project that change how Git connects (`http.*`, `url.*`, `credential.*` and the like) make
the app refuse, because they could send it elsewhere.

One-click sign-in is GitHub's device flow and needs the public client id of an OAuth app
with that flow switched on, in `GitHub.CLIENT`. It is not a secret. Without it the screen
asks for a token instead.

## Projects are not trusted

A project may come from anywhere, so opening one starts none of its programs. Each
Git call the app makes by itself (`ProjectGit`) switches off what the project's own
settings name: file watchers, filters, diff programs, hooks and fetching. Only a
commit may run them, after the user said so. The user's own global settings stay.

The app's file tools and the file panel stay inside the project folder: they follow no
link in it (they can delete one) and change nothing in `.git`. The project folder
itself may be reached through a link.

## Checkpoints

`Checkpoints` keeps a private bare Git repository per project in the app's own
storage, with the project as its work tree. A snapshot before and after each turn
gives an exact diff and undo, whoever changed the files and however, in projects
with or without Git. The user's own repository, index and history are never
touched. The method follows T3 Code's hidden-ref checkpoints.

An undo never deletes or replaces content that it cannot give back, and never takes away someone else's work silently:

- Files Git ignores, files over 4 MB, unreadable files and repositories inside the project are not in a snapshot. Each
  snapshot keeps a list of them, so that a file which only came in sight (or shrank) is not taken for a new one. When the
  turn changed such a file it is named in `left`. Files the project's own repository tracks are always in the snapshot,
  also in folders such as `build/`.
- `Footprint` compares when a file was last written with the steps of the turn and of everyone else in the project. A file
  only others changed is left out, and one that nothing explains is `unsure`.
- A message carries the checkpoint's id as `snapshot` until its turn is settled. After the app was killed in the middle of
  a turn, the next start finishes the checkpoint. Checkpoints that no chat shows any more are removed then.

## Screen

```
web/
  index.html
  vendor/     preact.js (preact + hooks + htm), marked.js, highlight.js
  fonts/
  styles/     tokens.css base.css + one file per area
  app/        main.js store.js bridge.js ui.js icons.js format.js
              agents.js work.js + one folder per area
```

No inline styles or scripts (the page's CSP forbids them), no `innerHTML` with
model output, no dependency beyond `vendor/`.
