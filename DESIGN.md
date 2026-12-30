# Parroot design direction

Owner direction (2026-12-29): plain terminal look. Simple and minimal, not expressive. Everything on screen feels like plain text, not panels or an iframe. App icon is still being drawn by the owner later; no launcher icon is invented here.

## Dials

- ENERGY 1 / RHYTHM 1 / MOTION 1

## Direction

- Product: a terminal app that runs Parrot Linux in a proot rootfs on Android.
- Mood: quiet, utilitarian, close to a stock terminal. No decorative layouts, no expressive motion, no extra ornament.
- Theme: dark by default because the product is a terminal.
- Layout: the terminal fills the screen. There is no header and no bottom dock; two borderless extra-key rows sit directly above the keyboard.
- Settings: hidden behind `More...` in the long-press floating action bar and accessible from the session sheet, so the terminal stays uncluttered.
- Branding: a block cursor motif, plus the word "Parroot". The launcher icon is drawn by the owner later.

## Visual decisions and one-line reasons

| Decision | Value | Reason |
|---|---|---|
| Surfaces | `bg #282828`, `bg_bar #1D2021`, `bg_elev #32302F`, `bg_key #3C3836`, `divider #504945` | Gruvbox dark neutrals give warm brown surfaces that stay comfortable during long terminal sessions. |
| Accent | `#FE8019` (Gruvbox bright orange) | The owner asked for Gruvbox brown; this warm orange passes AA on both `bg` (5.84:1) and `bg_elev` (5.20:1), while neutral `#D65D0E` fails on dark surfaces. |
| Text | `#FBF1C7` primary, `#EBDBB2` body, `#BDAE93` secondary | Three warm Gruvbox steps keep hierarchy clear and stay above AA everywhere (lowest secondary pair 6.03:1). |
| Status colors | amber `#FABD2F`, red `#FF6250` | Reserved for session meaning only in logs and errors; red is lightened from Gruvbox `#FB4934` (4.29:1) to 5.00:1 so small text passes AA. |
| Terminal ANSI | Canonical Gruvbox dark 16 colors | Shell output and native chrome share one palette, so nothing looks pasted in from another theme. |
| Type | System sans for native UI, JetBrains Mono only in xterm, system monospace for key caps and font value | Monospace is functional where columns align; elsewhere the system face keeps the UI quiet. |
| Shape | 10dp on primary buttons, 22dp top corners on bottom sheets, 2dp sheet grab handle, no radius on keys; floating ActionMode uses the system shape | Rounded corners mark real surfaces and sheets; keys stay flat so they do not read as cards or panels. |
| Spacing | 44dp touch height on keys; 48dp minimum sheet rows; 14-20dp screen padding; no gaps between keys | Touch targets stay comfortable while keys meet edge to edge and read as one plain keyboard strip. |
| Borders | None on buttons, none between keys or sheet rows, no header bar, no dock | The owner asked for zero borders, no separators and no bottom dock; state is shown by accent text on pressed, focused or latched keys and by a flat fill only while pressed. |
| Bottom edge | No dock row; the terminal ends directly above the two extra-key rows | Owner asked to remove the entire dock, including the ABI status line and the keyboard/restart icon buttons; those actions live in the extra keys, terminal tap and the action bar/menu. |
| Extra keys | Two rows of six equal cells, each `0dp` width with `weight 1` and 44dp height | Equal splits remove uneven button sizes, separators and the old horizontal scroll wrappers. |
| Selection bar | Android framework floating ActionMode with `Copy`, `Paste`, `Session`, `More...`; `Session` immediately left of `More...`; content rect follows the selected row via `Callback2.onGetContentRect`, expanded by 34dp handle clearance on top and bottom and clamped to the WebView | Owner asked for the native floating selection bar instead of a custom overlay, with the same actions kept in plain text order; anchoring to the selection keeps the bar inside the terminal instead of dropping over the extra keys, and the clearance keeps the orange handles uncovered whichever side Android places the bar. |
| Selection styling | Solid block selection: `#D5C4A1` highlight with `#282828` text, inactive `#504945`; block cursor in both focus states | Terminal-like solid blocks, matching the Termux reference, instead of a soft or translucent highlight. |
| Selection behavior | Long-press selects the word under the finger, or the single cell under the finger on blank cells and separators; two orange drag handles move either endpoint independently across rows and blank cells; Copy stays explicit; tap, typing, Back or action closes the selection | Owner needs normal terminal range selection including empty/blank cells, not a word-only or trimmed-line selection; explicit actions are predictable on a phone. |
| Selection handles | Orange stem and round knob (`#FE8019`) placed on the outer edge of each endpoint, flipping above the cell near the bottom edge; each handle stays attached to its own endpoint when the endpoints cross | Large touch targets with clear feedback let the owner drag a range precisely without the knob jumping to the other endpoint. |
| Selection text | Grid cells are read directly from the buffer; all-blank selections keep their spaces and line breaks, lines with text trim only trailing spaces; wrapped rows join without a newline | Copying an empty region or trailing blank cells should yield what the highlight shows, matching a normal terminal. |
| Auto-scroll while selecting | Output keeps arriving while the viewport stays pinned to the line where the selection started; clearing the selection resumes following the bottom | Owner asked for auto-scroll to pause during text selection and run again only when nothing is selected. |
| Terminal gutter | Hidden scrollbar forced to `scrollBarWidth = 0`; `#term` padding symmetric at `6px` left and right; grid shifted by half the unused width after each fit | Owner confirmed the uneven edge was a layout gutter, not a font issue; equal gutters keep text aligned at any font size. |
| Typing | Android IME composition view is transparent and hidden; live deltas are forwarded to the PTY, with committed prefix tracking | Stock xterm painted an opaque preedit box over the block cursor while every Latin word composed; native-feeling typing needs the shell echo and cursor to stay visible. |
| Session panel | Bottom sheet with running count, a row per live session (number, active marker, `bash`, cols x rows, start time, rootfs path), tap to switch, and a `New session` row | Owner asked to add sessions and switch between them without leaving the terminal. |
| Identity motif | Solid block cursor: accent `▇` after the "Parroot" wordmark on the permission heading, block cursor in xterm, and a white terminal frame with the same block in the notification icon | One small motif ties native chrome, terminal and notification together without inventing a mascot or launcher icon while the owner draws it. |
| Notification | `"N session(s) is running. wakelock held/released"`, custom monochrome icons for notification, wakelock hold/release and stop; wakelock starts released | Text reports the real session count and wakelock state; battery is spent only when the owner chooses to hold the lock. |
| Motion | Cursor blink only; blink is off when system animator scale is 0 or reduced motion is preferred | Respects the system "Remove animations" setting and keeps motion at dial 1. |
| Pinch | Two-finger pinch changes xterm font size from 4 to 24 using FitAddon; WebView page zoom is off; no slider | Pinch does the useful thing for a terminal and replaces page zoom and the old zoom controls; 4 allows a very small overview on a phone. |
| Terminal feedback | Output coalesced into one base64 chunk per 16ms frame; 1MB bounded history per session replayed in 32KB chunks | Removes the per-read bridge flood that made the terminal feel like a slow iframe while keeping bytes intact for UTF-8. |
| Persistence | Process-wide session list with an active session; activity destroy detaches only; a new WebView replays the active session history and reattaches; background sessions keep running with their own history | Leaving the app briefly returns to the same shell while extra sessions stay alive for switching. |
| Exit | Typed `exit` in the active shell switches to another live session; when the last shell exits it stops the service and finishes the activity immediately | A dead shell should not stay frozen; multi-session uses the next live shell before closing the app. |

## Constraints

- The launcher icon stays pending until the owner supplies the drawing; the manifest has no `android:icon` yet.
- On-device click-through is requested after the next approved build.
