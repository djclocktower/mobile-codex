# GPT-6-Pro read-only WebView route implementation handoff

## Baseline

- Base branch and revision: `main`, `8d3168a` (`v0.1.43-alpha`)
- The untracked path `icon-pack/` that existed at the time of writing is unrelated to this work, so do not modify or include it.
- When starting the implementation, check the remote and working tree state again and preserve the user's work.

## Goal

Add `GPT-6-Pro` to the model list on the Codex screen. The user selects this model in the existing composer and sends requests as usual. The app sends the request to a GPT-6 Pro conversation in the logged-in `chatgpt.com` WebView instead of the Codex app-server, and saves and displays the answer in the current Mobile Codex chat.

The contract visible to the user is as follows.

- Model name: `GPT-6-Pro`
- Reasoning effort: not selectable. Shown as `Decided automatically by Pro`.
- Task permission: fixed to `Read only`.
- Composer summary: `GPT-6-Pro · Read only`
- Where input, sending and answers appear: the same as the current Codex chat.
- Answer source: recorded as `ChatGPT Pro` in the message metadata. Never labeled `Codex Pro`.

## Agreed scope

The first implementation only supports analysis, review and answering questions. The GPT-6-Pro route does not modify files, run commands, control the phone or make approval requests. It also does not use MCP servers, OpenAI API keys or GitHub write permissions.

ChatGPT web and mobile cannot read device folders directly. The app has to pass files and context. OpenAI's official documentation also explains that web and mobile cannot access computer files directly and that the needed files and context have to be added.

- [ChatGPT Work and Codex](https://help.openai.com/en/articles/20001275-chatgpt-work-and-codex)
- [How does the new file uploads capability work?](https://help.openai.com/en/articles/8982896-how-does-the-new-file-uploads-capability-work)
- [Projects in ChatGPT](https://help.openai.com/en/articles/10169521-projects-in-chatgpt)

## Implementation principles

`GPT-6-Pro` is an app-only synthetic entry, not a result of Codex's `model/list`. Its internal route ID is `chatgpt-web:gpt-6-pro` to avoid collisions.

Never pass this ID as the `model` of `thread/start`, `thread/resume` or `turn/start`. The UI calls a dedicated `chat.pro.send` action for Pro requests, and the native router branches as follows. Also add a defensive check to `Engine.send()` that rejects the synthetic ID.

```text
model == chatgpt-web:gpt-6-pro
  -> chat.pro.send -> Pro WebView route
otherwise
  -> chat.send -> existing Codex Engine.send route
```

Even though the UI looks like a single chat, the remote backends are separate.

```text
Mobile Codex local chat
  ├─ Codex turn     -> codexThreadId
  └─ GPT-6-Pro turn -> chatConversationId
```

The local chat history must therefore be the source of truth for display and storage. Merely displaying a message in one remote conversation does not let the other backend know about it. Requests that switch backends must also carry the needed summary of the earlier conversation and the file context.

## What to build on in the current code

- Model, reasoning and permission UI: `app/src/main/assets/web/index.html`, `app/src/main/assets/web/app.js`
- Codex sending: `app/src/main/java/dev/mobilecodex/app/Engine.java`
- Official ChatGPT WebView and file selection: `app/src/main/java/dev/mobilecodex/app/ChatWebActivity.java`
- Native bridge routing: `app/src/main/java/dev/mobilecodex/app/MainActivity.java`
- Browser UI tests: `tests/ui.test.cjs`
- ChatGPT WebView tests: `tests/chat-web-custom.test.cjs`, `app/src/test/java/dev/mobilecodex/app/ChatWebActivityTest.java`

Also refer to past implementations.

- `34bc000`: sent from the app's own UI to the ChatGPT web session and displayed the answer in the local UI.
- `d15330a`: switched the general Chat to the visible official WebView.
- `dfdb73b`: removed `ChatWebTransport`, the re-query code and the local Chat renderer.

The structure of the old `ChatWebTransport` (operation IDs, checking the actual setting, observing conversation IDs, rechecking uncertain sends) is worth reusing. However, do not restore the old code as is; rebuild it as a small dedicated transport that fits the current security boundaries and the local unified chat structure.

## Recommended structure

### 1. Model selection state

In `renderModelList()` in `app.js`, insert the synthetic entry after the default models. Do not add it to `state.models` itself, so the models provided by the app-server and the app-only route do not get mixed.

```js
const PRO_ROUTE_ID = 'chatgpt-web:gpt-6-pro';
```

Apply the following state when Pro is selected.

- `effort` shows only the single `Decided automatically by Pro` entry and is disabled.
- The permission radio buttons show `Read only` selected, and all three are disabled.
- The approval mode is also disabled, since it has no execution meaning.
- Do not call `permissions.set` to overwrite the app-wide permission. Only force the effective permission of the Pro route to read-only.
- When switching from Pro back to another model, restore the Codex reasoning effort last chosen in that chat and the existing app-wide permission display.
- Preserve the synthetic model ID when saving and restoring drafts.

Locking only the display is not enough. Verify again in the native send path that Pro requests contain no write, command or tool input.

### 2. Pro availability

Do not decide that Pro is available from the account's plan string alone. Before sending, find the GPT-6 Pro entry in the actual `chatgpt.com` model picker, and after selecting it, confirm that the current display is GPT-6 Pro.

Split the state into at least these four.

- `available`: logged in and GPT-6 Pro selection confirmed.
- `login_required`: ChatGPT web login is required.
- `unavailable`: logged in, but GPT-6 Pro cannot be found for the account.
- `web_changed`: the page structure changed and cannot be checked safely.

If the check fails, never silently fall back to another model or `xhigh`. Keep the input draft and attachments, show the cause, and if needed open the official Chat screen to check the login and model state.

### 3. Native transport

Add a dedicated class such as `ProWebTransport`. As with the old `ChatWebTransport`, run WebView work on the main thread, but do not depend directly on the visible `ChatWebActivity.page` object. Use the same app's `CookieManager` session, and open the visible Chat screen only when login is required.

The required order of operations is as follows.

1. Create a unique `operationId` and local chat revision for each request.
2. Confirm that the current page is exactly the `https://chatgpt.com` origin.
3. Confirm login and that GPT-6 Pro is actually selected.
4. Put the app-built read-only context and the user's request into the official composer.
5. Press the official send button exactly once.
6. Observe the user message ID, conversation ID and response completion state.
7. Collect the completed answer and link it to the original `operationId`.
8. Return success to the UI only after local saving has finished.

Never expose `addJavascriptInterface` to the remote `chatgpt.com` page. Never copy cookies, access tokens or authentication headers out of the WebView or write them to logs. Injected scripts run only on the exact `https://chatgpt.com` page.

The ChatGPT page DOM and internal request format are not an official public API and can change. Isolate the selectors and observation code in one file, and provide a feature flag and version diagnostics.

### 4. Read-only context bundle

Pro does not browse the Android file system directly. The app explicitly builds the context to send.

In the first implementation, what is included is limited to the following.

- Files attached by the user
- Files the user specified with `@`
- The `AGENTS.md` that applies to the current project
- The current Git diff, if there is one
- The current files and a limited file tree needed to resolve the request
- A summary of the local chat up to the point of switching backends

Text files are bundled with delimiters that include the path, SHA-256, character encoding and whether the content was truncated. For formats better suited to the existing ChatGPT file upload, such as images and PDFs, pass an app-owned temporary read-only copy based on the current `ChatWebActivity` file selection flow.

The following are excluded by default.

- `.git/`
- Authentication and account files in `.codex/`
- `.env`, keystores, signing files, certificate private keys
- Tokens, cookies and browser data
- Build outputs and large binaries

Set limits on the number of files, individual size and total bytes. When a limit is exceeded, do not send the whole folder arbitrarily; tell the user which files were excluded. Store the hashes at send time so you can also tell whether an answer was based on stale file context.

### 5. Saving to the same chat

Currently the `id` in `sessions.json` effectively also serves as the Codex remote thread ID. To save chats where Pro is the first message, the local chat ID and remote IDs have to be separated.

The recommended session shape is as follows.

```json
{
  "id": "local-uuid",
  "codexThreadId": "optional",
  "chatConversationId": "optional",
  "workspaceKey": "...",
  "messages": [
    {
      "id": "local-message-uuid",
      "role": "assistant",
      "text": "...",
      "backend": "chatgpt-web",
      "requestedModel": "chatgpt-web:gpt-6-pro",
      "displayModel": "GPT-6-Pro",
      "remoteMessageId": "optional",
      "operationId": "...",
      "contextHash": "...",
      "status": "completed"
    }
  ]
}
```

Provide a compatibility migration that interprets existing sessions as `codexThreadId = old.id` when reading. Keep the current write-to-`sessions.json.tmp`-then-replace approach so a single write failure does not corrupt the history.

Message states must support at least `sending`, `completed`, `not_sent`, `uncertain` and `failed`. If a response appeared but local saving failed, it is not treated as success.

### 6. Switching backends

The same local chat can switch back and forth between Codex and GPT-6-Pro.

- Switching from Codex to Pro: include the needed recent conversation and change state in the Pro context bundle.
- Switching from Pro to Codex: include Pro's answers and subsequent user instructions in the Codex input context.
- Do not resend the full conversation text every time; use the content since the last sync point and a verifiable summary.
- If the sync point is unclear, create a new remote conversation and update the local chat's link information.

If automatic sync is not safe in the first implementation, do not block model switching itself; reduce the scope by previewing the summary that will be passed on switching.

## Failure, cancellation and duplicate prevention

- The send button must not run twice while an `operationId` is alive.
- The original operation ID is not lost across page navigation, the app going to the background, rotation or network loss.
- If it cannot be confirmed whether a request was sent, do not resend automatically. Save it as `uncertain` and re-query the web conversation.
- First check, by user message ID or conversation ID, whether the request was already delivered.
- Cancellation shows whether only waiting for the response ended or the official web request was also stopped.
- After a failure, restore the input draft, attachments, selected model and focus.
- While a Pro answer is being received, do not mistakenly send to Codex `chat.steer`.

## Implementation order

1. First build the migration that separates the local chat ID from `codexThreadId`.
2. Implement the synthetic model entry and the reasoning/permission lock UI when Pro is selected.
3. Add the dedicated `chat.pro.send` native action and block the synthetic ID from reaching Codex RPC.
4. Implement the read-only context bundle builder and the sensitive file exclusion rules.
5. Implement login checking, GPT-6 Pro selection verification, sending and response collection in `ProWebTransport`.
6. Save results and remote identifiers atomically to the local chat.
7. Add uncertain-send rechecking, cancellation and recovery after app restart.
8. After automated tests, verify on an Android device logged in with a real Pro account.

## Acceptance criteria

- `GPT-6-Pro` appears in the model list and the selection is restored per chat.
- When Pro is selected, reasoning effort cannot be selected and the permission is fixed to read-only.
- With Pro selected, the synthetic model ID is never passed to `turn/start`.
- On a supported logged-in account, the request is sent exactly once after confirming the actual GPT-6 Pro selection.
- Answers are saved in the current Mobile Codex chat and kept after the app restarts.
- Codex responses and Pro responses are shown in order in the same local chat.
- The Pro route cannot write files, run commands, control the phone or make approval requests.
- Unsupported accounts, logout, DOM changes and network failures are distinguished from each other.
- Drafts and attachments do not disappear after failure or cancellation.
- Existing Codex model sending, reasoning effort and permission settings do not regress.

## Required tests

### Browser UI tests

- The synthetic model appears exactly once, separately from the server model list.
- When Pro is selected, effort, approval and permission are locked correctly.
- Returning to another model restores the previous Codex effort and permission display.
- Pro sending calls only the dedicated native action and never flows into the existing Codex `chat.send` payload.
- The model and draft scope are kept even when the first send creates a new chat.
- On narrow screens, long model names, locked controls and the done button do not overlap or get cut off.

### Android unit tests

- Only the exact ChatGPT origin runs the send script.
- The synthetic model ID is rejected by Codex RPC.
- Sensitive paths and files outside the allowed scope never enter the context bundle.
- Session migration and atomic save failures do not damage existing history.
- Duplicate callbacks and duplicate saves for the same `operationId` are ignored.

### Real device verification

- Check both an account where GPT-6 Pro is visible and one where it is not.
- Check sending, answers and restoring after restart in both new and existing chats.
- Check text files, images, PDFs, `@` files and Git diff context.
- Check app switching, screen rotation, network disconnection, cancellation and delayed responses.
- Check that the same request exists exactly once in the actual ChatGPT web conversation right before sending and after the response.

Do not record that the real logged-in WebView and GPT-6 Pro selection were verified based only on automated tests or a successful build.

## Evidence to leave on completion

- List of changed files and the main design choices
- Test commands run and their results
- Whether real device and account verification was done
- The model name confirmed as displayed in ChatGPT
- Results of reproducing failures and duplicate sends
- Selectors still vulnerable to DOM changes and follow-up tasks
