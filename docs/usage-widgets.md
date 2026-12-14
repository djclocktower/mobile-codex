# Usage limit widgets

Segmented gauge widgets that can be added separately for Codex, Claude and Gemini. The default size is 2×2, and the width and height can be resized. Light and dark themes are supported.

![Default design](images/usage-widgets-preview.png)

[Small, expanded and wide sizes](images/usage-widgets-sizes.png)

The usage and times in the images are display examples.

## Behavior

- Codex uses the limits of the currently selected ChatGPT account. Claude and Gemini use the existing Claude Code and Antigravity connections.
- The valid limit with the smallest remaining percentage is shown in both the top number and the gauge. At 20% or below, the gauge and limit chip are shown in red, while the service badge and card tint keep the service color.
- The gauge is split into 8 segments by default and 10 for the wide horizontal layout. Small sizes under 100dp show a continuous bar because the segments would be too small, and limit types are abbreviated, as in `5h` and `7d`.
- Tall sizes show up to 3 mini bars, one per limit, and the wide horizontal layout also shows a mini bar for the second limit. The bottom row holds the reset time and the last checked time, and the reset text is shortened when width is limited.
- The limit chip shows the limit type, as in `Weekly` and `5 hours`. Gemini limits are per model, so the model name is included, as in `Argon Weekly`, and only the model name is shown when width is limited. Mini bars are written in the order `Weekly · Gemini 4 Argon` so the type stays visible even if a long name is cut off.
- Widget images are drawn to match the device resolution but are limited to at most 1 million pixels.
- The last query result is stored, and the display is refreshed when usage changes in the app or a widget update job completes. Periodic update requests are spaced 30 minutes apart, and Android decides when they actually run.
- Refresh queries only that service. The refresh button is hidden at small sizes under 100dp. Tapping the widget body opens that service's account settings.
- The supported target is the home screen. The lock screen declaration (`keyguard`) is kept, but whether it can be added depends on the device's widget host; on SM-S936N (Android 16) it could not be added to the lock screen.

## Follow-up work

- The first letter on the service badge is a temporary display, and Codex and Claude have the same letter. Replace it once icons are decided.
- Verify resizing, the refresh button behavior and the dark theme on a real device.
- The separate `mobile-usage` project was to proceed after the design was confirmed and has not been created yet.

## Verification status

Compilation of the Java sources and Android resources, 7 `UsageWidgetDataTest` tests and 7 `UsageWidgetTest` Robolectric unit tests were checked. The documentation images were made from actual renderer output in Robolectric native graphics mode, and the refresh button is not included in the images. A test build made as a separate package was installed on an SM-S936N (light theme) to check the home screen display of 2×2 and 3×1 widgets and real account limits. The existing app was not overwritten because its signature differs.

To prepare the build environment, follow the [source build guide in the README](../README.md#build-from-source).
