# ARM64 device validation

The app metadata used as the basis for this document's automated checks is `0.1.25-alpha` (`versionCode 26`, ARM64, Android 10+). The checklist below must be verified directly on a real Android device; it is not marked as passed based only on CI builds, browser checks or the security notice on the login screen. If you get stuck on a device security or account login notice, do not assume the app bypasses a setting; record the exact message and screen shown together with the Codex account access status, and report it as an issue.

The user reported that actually running the app, chatting, and reading and creating project files succeeded in 0.1.0. Because no physical device is connected to the development environment, the items below are not automatically marked as passed.

- [ ] Install the APK on a Galaxy phone or tablet / cold start
- [ ] `connectedDebugAndroidTest`: running the packaged Codex and initializing the app-server
- [ ] ChatGPT device code login success / cancel / logout / persistence after relaunching the app
- [ ] Model list, reasoning effort, actual response streaming, stopping a task, resuming a chat
- [ ] Starting the code-mode host and actual tool calls (including packaged name changes)
- [ ] Choosing an internal storage folder, granting/revoking all files access, checking the shell cwd
- [ ] Document tool behavior with SD card and cloud document providers
- [ ] Read, write, create, rename, move and delete, and rejecting stale versions of files modified by another app
- [ ] Error handling for UTF-8 Korean-text files, binary files, large files and read-only providers
- [ ] Exporting recovery copies to another location
- [ ] Plugin list, details, install, enable and remove, connecting additional accounts
- [ ] Importing a `SKILL.md` + references/assets/scripts folder, enabling the skill and using it in a chat
- [ ] HTTP MCP OAuth and tool execution / missing stdio executable error
- [ ] Command approval, file approval, additional permissions, user questions, MCP input requests
- [ ] Rotation, split screen, soft keyboard, dark mode, enlarged phone font
- [ ] Leaving and returning to the screen, force-stopping the process, stopping from the foreground service notification
- [ ] Android 10 minimum API and Android 15+ / 16 KiB page devices

Verifying plugin account connections and model behavior requires the user's real account. Validation records include the device model, OS, APK commit, steps and results instead of API keys, OAuth tokens or the contents of user files.

## 0.1.1 mobile UI regression checks

- [ ] Install the update over an existing 0.1.0; login, chats and the selected folder are kept
- [ ] In portrait and landscape, the screen does not overlap the status bar, camera cutout, gesture bar or 3-button navigation area
- [ ] Repeatedly opening and closing Samsung Keyboard/Gboard: the input field and send button appear above the keyboard with no leftover blank space
- [ ] Rotation/split screen while typing: focus and draft are kept, and long requests scroll inside the input field
- [ ] Scroll position is kept while reading earlier replies as new tokens arrive, and the latest-message button returns to the bottom
- [ ] Using the model/reasoning/permission settings and the file menu on a narrow 320dp screen, with enlarged system font, and in dark mode
- [ ] Back: keyboard → topmost window → file panel/sidebar → exit the app
- [ ] Generating 1/2/4/many images, showing sequential arrival, partial failure, cancellation during generation and limit errors
- [ ] Gallery thumbnails, swiping and left/right buttons, panning while zoomed, saving the original of each image
- [ ] Images are kept after closing the app and resuming a chat, and image records missing in 0.1.0 are restored
- [ ] PNG/JPEG/WebP and paths with non-ASCII characters/spaces, images from SAF document providers, errors for nonexistent images

The host Robolectric checks verify native container sizes on API 29/35. The DOM checks verify image, input and menu behavior, and do not replace actual WebView rendering or Samsung Keyboard behavior.

## 0.1.2 project, attachment and input validation

- [ ] Install `versionCode 3` over a 0.1.1 signed with the original certificate; login, existing chats, folders and images are kept
- [ ] Register two folders A/B, expand/collapse projects, open each chat/start a new chat, restore after closing the app
- [ ] Opening general/project history even with the network blocked or before login
- [ ] Reading past history after revoking project permission, and continuing work with the correct cwd and file tools after reconnecting the folder
- [ ] Text, attachments, mentions, skills and model/reasoning settings stay separate when switching between general chat ↔ project ↔ past chat
- [ ] Attaching PNG/JPEG + TXT/source/PDF etc. at once with the Android picker, image previews, removing individual items, sending attachments only
- [ ] Confirming the model actually describes the content of attached images and reads the original bytes of regular files
- [ ] Cancelling file selection, provider read errors, partial failures, and keeping the draft when sending fails
- [ ] Android activity recreation/process reclaim with the picker open, restoring attachments into the original chat's draft
- [ ] Opening sent attachments after restarting the app and exporting the originals; the app copy remains after the provider's original is deleted
- [ ] `@` file and connected app search/selection, `$` active skill selection, then actual tool and skill use
- [ ] Model selection radio buttons, supported reasoning effort, permission changes, settings categories, light/dark/system theme
- [ ] Bottom sheet on phones and left settings categories on tablets, opening/closing Samsung Keyboard, long attachment names, Korean IME composition input

The 0.1.2 host browser review runs with mock native responses at 320×640, 390×844, 390×420 (reduced available height) and 1280×800. It is not to be interpreted as the result of running the real Android keyboard, file picker or account model calls.

## Phone use (0.1.8, not verified on a physical device)

Following the [phone use verification items](phone-use.md#verification), check permission connection, explicit enabling, operating other apps, screenshot and coordinate alignment, rejecting old coordinates after the screen changes, and stopping and restarting the service. Also check that existing file, plugin and skill tasks still work.
