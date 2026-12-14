# Display Virtual

Android desktop workspace prototype with a virtual-display control area, laptop-style trackpad panel, and floating settings button.

## Permissions
1. Start Shizuku (wireless debugging / ADB).
2. Grant the app Shizuku permission.
3. Allow Display over other apps.
4. Enable Display Virtual Accessibility service from Android Accessibility settings.

## Current implementation
- Requests a system overlay display through Android's `overlay_display_devices` setting (720x1280 at 240 dpi).
- Shows permission state and detected display status.
- Provides a lower trackpad surface that sends pointer tap/swipe commands through Shizuku.
- Floating gear opens permission and settings shortcuts.

## Compatibility
Overlay-display support and `input -d` routing depend on the Android ROM/build. Some ROMs expose the display but do not permit launching arbitrary applications on it. Universal app mirroring and full desktop task management are not claimed in this initial build.
