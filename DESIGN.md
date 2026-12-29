# Parroot design direction

Owner direction (2026-12-29): plain terminal look. Simple and minimal, not expressive. Everything on screen feels like plain text, not panels or an iframe. App icon is still being drawn by the owner later; no launcher icon is invented here.

## Dials

- ENERGY 1 / RHYTHM 1 / MOTION 1

## Direction

- Product: a terminal app that runs Parrot Linux in a proot rootfs on Android.
- Mood: quiet, utilitarian, close to a stock terminal. No decorative layouts, no expressive motion, no extra ornament.
- Theme: dark by default because the product is a terminal.
- Layout: the terminal fills the screen. A slim dock holds status text and two icon buttons; two borderless extra-key rows sit directly above the keyboard.
- Settings: hidden behind `more...` in the long-press text bar, so the terminal stays uncluttered.
- Branding: a block cursor motif, plus the word "Parroot". The launcher icon is drawn by the owner later.

## Visual decisions and one-line reasons

| Decision | Value | Reason |
|---|---|---|
| Surfaces | `bg #282828`, `bg_bar #1D2021`, `bg_elev #32302F`, `bg_key #3C3836`, `divider #504945` | Gruvbox dark neutrals give warm brown surfaces that stay comfortable during long terminal sessions. |
| Accent | `#FE8019` (Gruvbox bright orange) | The owner asked for Gruvbox brown; this warm orange passes AA on both `bg` (5.84:1) and `bg_elev` (5.20:1), while neutral `#D65D0E` fails on dark surfaces. |
| Text | `#FBF1C7` primary, `#EBDBB2` body, `#BDAE93` secondary | Three warm Gruvbox steps keep hierarchy clear and stay above AA everywhere (lowest secondary pair 6.03:1). |
| Status colors | amber `#FABD2F`, red `#FF6250` | Reserved for session meaning only; red is lightened from Gruvbox `#FB4934` (4.29:1) to 5.00:1 so 12sp status text passes AA. |
| Terminal ANSI | Canonical Gruvbox dark 16 colors | Shell output and native chrome share one palette, so nothing looks pasted in from another theme. |
| Type | System sans for native UI, JetBrains Mono only in xterm, system monospace for key caps and font value | Monospace is functional where columns align; elsewhere the system face keeps the UI quiet. |
| Shape | 10dp on primary buttons and the selection bar, 22dp top corners on bottom sheets, 2dp sheet grab handle, no radius on keys | Rounded corners mark real surfaces and sheets; keys stay flat so they do not read as cards or panels. |
| Spacing | 44dp touch height on keys, dock icons and selection-bar buttons; 48dp minimum sheet rows; 14-20dp screen padding; 2dp selection-bar padding; no gaps between keys | Touch targets stay comfortable while keys meet edge to edge and read as one plain keyboard strip. |
| Borders | None on buttons, none between keys or sheet rows, no header bar | The owner asked for zero borders and no separators; state is shown by accent text on pressed, focused or latched keys and by a flat fill only while pressed. |
| Dock | 44dp tall with status text and keyboard/restart icon buttons; no overflow dot | Removing the three-dot button keeps settings behind the text bar, as requested, and leaves the dock to the basics. |
| Extra keys | Two rows of six equal cells, each `0dp` width with `weight 1` and 44dp height | Equal splits remove uneven button sizes, separators and the old horizontal scroll wrappers. |
| Selection bar | Native overlay with lowercase `copy`, `paste`, `session`, `more...`; `session` immediately left of `more...` | Matches the requested order and keeps copy, paste and panel access in one plain text bar. |
| Selection behavior | Long-press selects the word (trimmed line on whitespace or separator), drag extends, Copy stays explicit, tap or Back clears | Auto-copy on release overwrote the clipboard by accident; explicit actions are predictable on a phone. |
| Session panel | Bottom sheet with running count and a row per session: number, `bash`, cols x rows, start time, rootfs path | Shows what is running without leaving the terminal. |
| Identity motif | Solid block cursor: accent `▇` after the "Parroot" wordmark on the permission heading, block cursor in xterm, and a white terminal frame with the same block in the notification icon | One small motif ties native chrome, terminal and notification together without inventing a mascot or launcher icon while the owner draws it. |
| Notification | `"N session(s) are running. wakelock held/released"`, custom monochrome icons for notification, wakelock hold/release and stop; wakelock starts released | Text reports the real session count and wakelock state; battery is spent only when the owner chooses to hold the lock. |
| Motion | Cursor blink only; blink is off when system animator scale is 0 or reduced motion is preferred | Respects the system "Remove animations" setting and keeps motion at dial 1. |
| Pinch | Two-finger pinch changes xterm font size from 9 to 24 using FitAddon; WebView page zoom is off; no slider | Pinch does the useful thing for a terminal and replaces page zoom and the old bottom-right zoom controls. |
| Terminal feedback | Output coalesced into one base64 chunk per 16ms frame; 1MB bounded history replayed in 32KB chunks | Removes the per-read bridge flood that made the terminal feel like a slow iframe while keeping bytes intact for UTF-8. |
| Persistence | One process-wide session; activity destroy detaches only; a new WebView replays history and reattaches | Leaving the app briefly returns to the same shell instead of opening a new one. |
| Exit | Typed `exit` stops the service and finishes the activity immediately | A dead shell should close the app, not leave a frozen screen. |

## Constraints

- The launcher icon stays pending until the owner supplies the drawing; the manifest has no `android:icon` yet.
- On-device click-through is requested after the next approved build.
