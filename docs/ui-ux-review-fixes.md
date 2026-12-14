# UI/UX review fixes — 2026-09-21

These changes are included in 0.1.6-alpha. Errors found in the review were fixed while keeping the existing code blocks, tables, copy buttons and chat management UI.

## Behavior

- A chat name is a local alias in this app. It can be changed without logging in or running Codex; if saving fails, the existing title is kept and an error is returned.
- A delete request is first saved to `sessions.json` and then hidden from the normal list. When connected, the original conversation is deleted with `thread/delete` from the bundled v0.155.1. When offline or if deleting the original fails, the request is kept and retried on the next launch or reconnection.
- A pending deletion is never reported as complete. The number of pending items and how to retry can be checked in Settings → Account. If saving the request itself fails, the list and the current chat are kept.
- `\|` and escaped backslashes inside tables are handled so that columns do not shift and content is not lost.
- If the web clipboard is denied, the Android clipboard is used. If every copy path fails, no success message is shown.
- HTTP/HTTPS links in normal answers open through a separate `ui.openLink` route. `ui.externalBrowser` and the login routes for account and tool authentication keep the existing HTTPS restriction. File and execution schemes and URLs containing credentials are not allowed.

## Verification scope

The UI DOM tests cover table escaping, the actual value passed when copying, copy failure, routing of normal links and the pending-deletion message. The Java tests cover session save failure, restart, calls to delete the original, retries and the native URL allowlist. Session tests find their targets by ID instead of list order.

With a mock Android bridge, the full table content, code blocks, horizontal scrolling and screen layout were checked in browsers at 390×844 and 1280×800. There were no browser console errors. Physical device verification was not attempted.

Results: 51 UI tests and 41 Java/Robolectric tests passed. `assembleDebug`, `testDebugUnitTest` and `lintDebug` succeeded. 0 lint errors, 3 existing warnings.
