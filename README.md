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

## Graphite deck (v2)
- Control row: Back / Home / Recent (sent only to the virtual display), Asisten, Scroll ← / →, Keluar.
- Touchpad with Klik kiri / Klik kanan zones; 1 finger move, 2 fingers scroll / right-click, 3 fingers Recent, tap-tap-hold drag.
- Laptop keyboard: Esc, F1–F8 (F9–F12, Home/End/PgUp/PgDn on 123), number row, Tab, Shift/Caps, Ctrl, Alt, arrow cluster.
- Asisten → Layar penuh Portrait / Landscape: the virtual display is resized to the phone aspect with `wm size -d` (open apps stay), the preview covers the whole screen and touch goes straight to the desktop. Tap ⋯ for Back/Home/Recent/Putar/Keluar layar penuh.
- Smoothness: cursor events sent per input batch with no timer delay, cursor drawn as a small GPU-moved view, mirror re-fitted on resize instead of rebuilt, host overlay requests the panel's highest refresh rate, accessibility logging no longer writes to disk on every window event.
