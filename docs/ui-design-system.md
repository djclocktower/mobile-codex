# Mobile Codex UI design guidelines

As of 2026-09-28. This document applies to the Codex screens the app owns directly. Chat mode is the ChatGPT web screen, so its visual style is not changed here.

## Direction

**A Codex screen that resembles ChatGPT.** The baseline is a white chat area, a light gray sidebar, responses without boxes, faint user bubbles and a floating input field. The app's own features (projects, files, approval mode and model selection) are kept as they are, but no separate green brand theme is applied.

The base and split packages of the installed official ChatGPT Android APK were opened to confirm that they contain Compose resources and an app-specific font. The final screens of the running app are not stored as screenshots inside the APK, so the [official Google Play listing](https://play.google.com/store/apps/details?id=com.openai.chatgpt) and the [ChatGPT web screen](https://chatgpt.com/) were also checked as visual references. The dedicated font files are not copied; the app uses its system font fallback path.

## Principles and sources

| Public example | Principle applied to Mobile Codex |
| --- | --- |
| [Toss design system guide](https://toss.tech/article/toss-design-system-guide) | Make screen and component docs read in the order structure → options → states → accessibility, and record difficult states such as long names, dark mode and large text alongside them. |
| [Toss component making case study](https://toss.tech/article/tds-component-making) | Do not automatically send small selection UI to a sheet; review the distance between where a choice is made and where its result appears. Decide flow changes after actual usability verification. |
| [Toss TDS operations case study](https://toss.tech/article/toss-design-system) | Treat repeated buttons, lists and settings rows with common rules to reduce inconsistency between screens. |
| [LINE design system development case study](https://engineering.linecorp.com/ja/blog/ldsg-figma-plugin/) | Use common standards for color, typography, icons and components on both the code and design sides, and check text length and visual size. |
| [Toss interaction prototype case study](https://toss.tech/article/deadend) | Check UI with motion on a real device rather than only looking at still screens. |

## Current screen audit

| Screen/state | Findings from the source | Priority |
| --- | --- | --- |
| Chat and input field | Central messages and a fixed input field coexist with voice input, attachments, approval mode and model settings. In the earlier preview, losing focus made the input tools disappear, so the main control area looked like a small white bar. | High |
| Project and chat list | There is a selected state, but it looks similar to the default hover background, and style values are repeated in several places in the CSS. | High |
| Settings, model, permissions | There are sheets, selection cards, and account, tools and updates. The selected state can be shown with both color and accessibility attributes. | High |
| File browser | A full-width panel on mobile and a right-side panel on large screens. The open state was not conveyed to the button. | Medium |
| Normal, empty list, working, error | Existing displays are present. All states need to be checked on screen again with long text and large fonts. | Medium |

## Visual rules

The single source of values is the tokens in `app/src/main/assets/web/visual-system.css`. Components live in `app.css` and per-screen-size layout in `spacing.css`. See [Spacing and density](#spacing-and-density) for their detailed roles.

| Role | Value/usage |
| --- | --- |
| Base text | Chat body 16px, lists and buttons 14–15px, secondary text 12–13px, dialog titles 18px, start screen title 28px (24px on phones) |
| Spacing | 4px grid: 4·8·12·16·20·24·32px. Elements of the same density use the same spacing. |
| Corners | List rows and input fields 12px, cards and code 16px, dialogs and sheets 20px, buttons and chips fully rounded |
| Color | Light mode uses a white chat area and #f9f9f9 sidebar; dark mode uses a #212121 chat area and #181818 sidebar. No accent color; use black/white and steps of transparent background. |
| Separation | Background steps instead of borders. Lines are used only for list dividers. |
| Touch | Key touch targets are at least 44×44px. Icon drawing size and actual touch area are treated separately. |
| Motion | Used briefly, 120–240ms, only for state transitions, and removed under `prefers-reduced-motion`. |

## Common component rules

1. **Primary action:** emphasize only one per area. Send, done and save are shown in black in light mode and in a light color in dark mode. Delete keeps the existing danger color and confirmation step.
2. **Selected items:** distinguish them not only by background color but also by font weight, border, and `aria-current` or a selected attribute. Do not let disabled or unselectable states be confused with the selected state.
3. **Input field:** keep it fixed as the core control of the chat. The default state is a rounded input field with attachment, input and voice on one row; focusing it expands the project, approval, model and send tools. Tool buttons must not overlap even at 320–420px widths with the keyboard open.
4. **Sheets and dialogs:** read in the order title, description, options, close/done. On mobile, keep the handle and close button, and never let them be cut off the screen.
5. **Text:** keep descriptions short, in one sentence. Long project names and chat titles may be truncated with an ellipsis in lists, but the item's action buttons must always remain visible.

## Changes made to match ChatGPT

- Removed the green theme, large suggested task cards and response background cards.
- Reworked light and dark modes into an achromatic structure similar to ChatGPT.
- User requests read as faint bubbles, and Codex responses as body text without a background.
- The empty input field shows the attachment and voice buttons, and focusing it expands the Codex-specific task tools.
- Feature flows, account and permission handling, and file operation behavior were kept.

## Spacing and density

### Baseline

The baseline is an achromatic screen similar to the ChatGPT app. Spacing uses only the 4px grid (4/8/12/16/20/24/32px). Areas are separated with a faint background (fill) instead of borders, and lines are used only where lists are divided, such as dividers between settings rows. The 44×44 CSS px of [W3C Target Size (Enhanced)](https://www.w3.org/WAI/WCAG22/Understanding/target-size-enhanced.html) remains the target for primary controls, but where density matters, such as the input field tools, only a 32px shape is drawn inside a 44px control area.

### File roles

The three files never override each other's declarations. Do not re-fix the same element at the end of a different file.

- `visual-system.css`: design tokens only. Color (light/dark), font, font size, spacing, corners, shadows and motion values.
- `app.css`: all components. Values only reference tokens.
- `spacing.css`: per-screen-size layout. Tablet (≤1100px), phone (≤760px), narrow phone (≤420/360px), short screen (height ≤450px).
- `chat-web-custom.js`: manages only the Chat/Codex switcher the app inserts. Do not rewrite the entire external ChatGPT layout wholesale.
- Native views: spacing is specified in Android dp. Keyboard/system insets and floating window position calculations are kept separate from decorative margins.

| Token | Value | Applies to |
| --- | --- | --- |
| `--s-1` | 4px | Between an icon and text on the same line, between buttons |
| `--s-2` | 8px | Between list rows, small groups inside a card |
| `--s-3` | 12px | Inside rows, left and right of input fields |
| `--s-4` | 16px | Inside cards, left and right of phone screens, inside sheets |
| `--s-5` | 20px | Inside dialogs, left and right of tablet screens |
| `--s-6` | 24px | Between chat messages, left and right of wide screens |
| `--r-md` / `--r-lg` / `--r-xl` | 12 / 16 / 20px | List rows, input fields / cards, code / dialogs, sheets |
| `--r-full` | 999px | Buttons, chips, input field (collapsed) |

### Problems fixed

- The structure in which the three files overrode the same selectors many times (about 100KB) was rewritten, split into tokens, components and responsive layout.
- Nested borders on settings cards, model and permission options, suggestion buttons and the input field were removed; areas are distinguished by background steps (`--fill-1/2/3`).
- Buttons were unified into a single pill shape. Primary actions are black (a light color in dark mode), and secondary actions use a faint background.
- Dialog title and close button alignment, sheet handles and focus indicators were made the same in every window.
- The input field lays out its tools on one row on wide screens and on two rows on narrow screens (based on container width).

## Full review checklist

The following is the review scope. Static code review and executed tests are different from verification with actual screen captures. `Code review` does not mean rendering passed.

| Screen/element | States and edge cases to check | Current evidence |
| --- | --- | --- |
| Sidebar and top bar | Open/collapsed, long names, running/approval indicators, project/general chats, limits | Code review, behavior tests |
| Start screen | Not logged in/no folder connected, guidance/suggestions | Code review, behavior tests |
| Chat body | User/answer, long text, dates, sources, errors, loading more history | Code review, behavior tests |
| Markdown | Paragraphs, headings, lists, quotes, links, code, tables, dividers, copy | Code review, behavior tests |
| Images and attachments | Loading/error/single/gallery, thumbnails, zoom/download | Code review, behavior tests |
| Input field | Collapsed/expanded, empty/draft/running/Pro, model, Fast, approval, voice, stop | Code review, behavior tests |
| Autocomplete | Files/skills/mentions, loading/none/error/results | Code review, behavior tests |
| Inline voice | Permission/recording/recognizing/error/cancel/done | Code review, behavior tests |
| File panel | Mobile/tablet/desktop, search, path, list, errors | Code review, behavior tests |
| File/settings editor | Long content, closing after changes, save/failure, keyboard | Code review, behavior tests |
| Model/approval options | Selected/unsupported/running, long model names, all permission options | Code review, behavior tests |
| Project/session menu | Create, rename, move, merge, connect, default folder, import, export | Code review, behavior tests |
| Login | Code, copy, browser, waiting, cancel, failure | Code review, behavior tests |
| Settings: General | Theme, 75–150% text, notifications, vibration, icons | Code review, behavior tests |
| Settings: Personal instructions | Read/edit/change/save/failure/close | Code review, behavior tests |
| Settings: Account | None/multiple accounts/switch/remove/usage/reset credits | Code review, behavior tests |
| Settings: Sync | Not configured/login/repository/selection/preview/conflict/failure/disconnect | Code review, behavior tests |
| Settings: Tools | Accessibility, phone control, floating, storage, developer tools, all Linux states | Code review, behavior tests |
| Settings: Advanced/Updates | Settings editing, check/download/verify/permission/install/error/cancel | Code review, behavior tests |
| Change review/recovery | File list, diff, restorable/not restorable, failure, backups | Code review, behavior tests |
| Terminal/activity log | Long output, running/exited/error, scrolling | Code review, behavior tests |
| Plugins, skills, MCP | List, none, error, install/remove actions, server settings | Code review, behavior tests |
| Approval and question requests | Long body, choices, booleans, arrays, input validation, requests from other chats | Code review, behavior tests |
| Toasts, scrims, stop control | Long text, screen edges, occlusion, close | Code review, behavior tests |
| Android approval dialogs/pickers | Long body, cancel, permissions, files/folders, install | Code review; awaiting physical device |
| Chat WebView | Loading/failure/return, app-owned switcher, 75–150% text | Code review, injected script tests; awaiting physical device |
| Separate voice screen | Small height, large text, cancel, no service, save failure | Code review; awaiting physical device |
| Floating chat/control button | Collapsed/expanded, long errors, drag, keyboard, running, resume | Code review; awaiting physical device |

The device's own file picker, permission dialogs, the GitHub authorization page and the external ChatGPT page body are not designed with the app's CSS. Entering, returning and usability are checked on a physical device.

## Reproduction and visual verification

Web reference sizes: 320×568, 393×852, 800×1100, 1280×900. Check small height/keyboard sizes, 75/100/150% text, and light/dark themes together. Do not record that every combination was checked based only on fixed-size screenshots.

- Feature regressions: `npm test`
- Existing browser checks: `npm run test:layout`
- Local server for reviewing all screens: `node tools/ui_review_server.cjs`
- Additional spacing/screen checks: `node tools/verify_spacing_browser.cjs`

The Android work environment has no JDK or command-line Chromium executable. With phone control turned on by the user, open the loopback review screen in the device's Chrome to check it. This path is actual browser rendering, but it is not verification of the installed Android app build. 150% text is a stand-in check for WebSettings.textZoom that first stores the computed font size and then applies the scale, and is distinct from native textZoom itself. Do not mark browser or physical device checks that were not run as passed.

## 2026-09-29 verification record

- JS feature regressions: 226 passed (including the latest remote CI checks, sync and limit display, and voice input expansion). 49 of 53 Python tests passed, with 4 environment-conditional tests skipped.
- Actual rendering in Chrome on an Android device: 36 review surfaces × 4 screen sizes × 2 themes × 2 text sizes = 576 combinations passed the checks for document horizontal overflow, open dialog boundaries and primary 44px control size. The fixture was in Korean, and 150% is the textZoom stand-in check described above.
- Raw results: `artifacts/ui-review/report.json` (a local verification output, excluded from Git). Measurements are taken after waiting for animations to finish, fonts to load and new iframes to be ready.
- `http://127.0.0.1:8765/gallery` shows all review surfaces side by side, three at a time across 12 pages. Each surface at 320×568 with default text and the light theme was compared directly with device screenshots. Passing the geometry checks does not mean the visual quality of every inner element or actual account/network flows passed.
- Native Java was syntax-parsed; JVM/Robolectric, APK builds and installing the modified APK were not run because no JDK was available.

The external change `5bc2b6f` was applied as a fast-forward before the work changes were integrated. The new CI's preliminary checks, stop-on-first-failure and single APK release flow were kept, and only the additional UI checks were added to the existing runner.

## Follow-up checks

- Visually compare light/dark, long project names, empty lists, working/error and keyboard-visible states on 320/393px phones, 800px tablets and large screens.
- On a real device, check TalkBack, large fonts, reduced motion, sheet dragging, and opening and closing the file panel.
- This audit is source-based. User task success rates and frequency of friction were not measured, so check actual usage flows before changing the navigation structure itself.
