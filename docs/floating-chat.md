# Floating chat

Under Settings → Tools → **Phone control**, connect the app's service in Android's accessibility settings. Then open **Floating chat** there. This does not arm phone automation. To operate other apps, separately enable phone control with its existing disclosure.

The native bubble can be moved by dragging its Codex header. Tap it to expand a conversation panel with the latest messages, an input field, **Send / Add instructions**, **Stop**, and **Continue**. While the panel is expanded, phone screen reads and new phone actions are blocked so an unsent draft is not inspected and typing is not interrupted. Sending an instruction collapses the panel. Collapsing releases keyboard focus. The expanded window accepts keyboard input and responds to IME insets on API 30+. The app and floating panel observe the same Engine without replacing each other's listeners. Drafts are stored per conversation/project and survive closing the panel. Close hides the panel; accessibility disconnect destroys it.

**Add instructions** uses `turn/steer` with the exact expected turn id. If that turn ended, the draft stays available instead of silently starting another task. The main chat composer supports this too, including its existing attachments and mentions. **Stop** interrupts the turn and disarms phone control. **Continue** sends a new request to inspect the current state and continue; it is not a frozen-process resume, and phone control must be explicitly enabled again if stopped. Native file approvals and app-server approval/questions remain in the full app; the floating panel indicates when to open it.

## Verification

Automated coverage includes steering and independent subscribers, native overlay keyboard flags and scoped drafts.

On a real device verify: Samsung keyboard in portrait/landscape; expand/collapse while another app is active; bubble movement at display edges; draft persistence and project switches; sending a task and additional instruction; interruption/continue; opening pending approvals in the app; screen lock/service disconnect. Automated tests are not a claim of physical device validation.

References: [Android window flags](https://developer.android.com/reference/android/view/WindowManager.LayoutParams), [IME visibility](https://developer.android.com/develop/ui/views/touch-and-input/keyboard-input/visibility), [Codex turn steering schema](https://github.com/openai/codex/blob/rust-v0.155.0/codex-rs/app-server-protocol/schema/json/v2/TurnSteerParams.json).
