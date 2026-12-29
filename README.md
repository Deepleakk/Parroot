# Parroot

> **A terminal app for Android, built on top of a proot distro.**
> No root, no kernel container, no emulator — just a real Linux userland
> (Parrot OS) running inside a normal app, with `/sdcard` mounted in.

[![Build Parroot APK](https://github.com/deepleakk/Parroot/actions/workflows/build.yml/badge.svg)](https://github.com/deepleakk/Parroot/actions/workflows/build.yml)
![minSdk](https://img.shields.io/badge/minSdk-21-green)
![targetSdk](https://img.shields.io/badge/targetSdk-34-blue)

---

## What it is

Parroot downloads a **Parrot OS rootfs**, unpacks it into app-private storage,
and then launches a **proot** binary against it. proot fakes the pieces of a
container that userland alone cannot provide — a fake root uid, a chroot-like
filesystem view, and bind mounts — so Debian/Parrot tools run unmodified.

It is deliberately thin: the goal is a working "open app → you are in Linux"
flow, with the terminal UI layered on top afterwards.

```
┌────────────────────────────────────────────────────┐
│ Parroot (Android app)                              │
│                                                    │
│  PreinstallManager ──► filesDir/rootfs/            │   ~73 MB .tar.xz
│  ProotRuntime      ──► nativeLibraryDir/libproot*  │   prebuilt proot
│  TerminalSession   ──► start-parrot.sh + PTY       │   interactive shell
│  xterm.js (WebView) ◄─► raw bytes over the bridge  │   terminal UI
│                          │                         │
│                          ▼                         │
│                     proot -r rootfs                │
│                     bind: /dev /proc /sys /sdcard  │
│                          │                         │
│                          ▼                         │
│                     Parrot OS userland             │
└────────────────────────────────────────────────────┘
```

## Features

- **Real Linux userland** — Parrot OS, Debian-compatible, `apt` included.
- **No root required** — everything happens in app-private storage via proot.
- **Prebuilt proot core** — the toolchain ships inside the APK, so the app
  works offline after install (only the rootfs download needs network).
- **Universal + per-ABI APKs** — one small APK per CPU, plus a universal one.
- **Resumable rootfs download** — a 73 MB transfer that gets interrupted picks
  up where it left off instead of starting over.
- **Real PTY terminal** — `script` inside the guest allocates a real PTY, so
  bash/readline colours, job control, `vim`, `htop` and friends work. The UI
  is an offline-bundled xterm.js with JetBrains Mono, two stacked extra-keys
  rows (ESC/CTRL/ALT/TAB/~ | and arrows/- /) and live PTY resizing.
- **No header bar** — the terminal fills the screen; a slim dock at the
  bottom shows the session status, keyboard, restart and menu buttons.
- **Long-press selects text** — hold a word to select and copy it to the
  clipboard. The options sheet opens from the dock's ⋮ button: keep screen
  on, toggle extra keys, font size, paste, clear terminal, restart session,
  diagnostics, reinstall rootfs.
- **Storage permission gate** — on first launch the app asks for storage
  access before anything else; refuse it and the app closes instead of
  half-working.
- **Session survival** — foreground service + wakelock, with a notification
  toggle to release/hold the wakelock and a Stop button.

## Supported architectures

| APK | ABI | CPU |
|---|---|---|
| `app-arm64-v8a-debug.apk` | `arm64-v8a` | 64-bit ARM (most phones since 2017) |
| `app-armeabi-v7a-debug.apk` | `armeabi-v7a` | 32-bit ARM |
| `app-x86_64-debug.apk` | `x86_64` | 64-bit x86 (emulators) |
| `app-x86-debug.apk` | `x86` | 32-bit x86 |
| `app-universal-debug.apk` | *all of the above* | anything we support |

The running app picks the right proot tree and rootfs for the device at
runtime, so the universal APK behaves exactly like the matching split one.

## Install

1. Open the **[Actions tab](https://github.com/deepleakk/Parroot/actions)** and
   grab the latest `parroot-debug-apks` artifact.
2. Pick the APK matching your device — if unsure, take `universal`.
3. Install it. On first launch the app requests **All files access**
   (`MANAGE_EXTERNAL_STORAGE`) because proot bind-mounts `/sdcard`.
   Denying it exits the app.
4. On the install screen press **Install Rootfs** and wait for the download
   + extract (progress and live log are shown).
5. The terminal opens automatically — you are at a Parrot bash prompt.
   Tap **⋮** in the bottom dock for options; **Diagnostics log →
   Test proot** still runs the quick `uname -a` / `/etc/os-release` check.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | Download the Parrot rootfs. |
| `MANAGE_EXTERNAL_STORAGE` | Bind `/sdcard` and `/storage` into the Linux filesystem. Without it, the app exits on launch. |
| `READ/WRITE_EXTERNAL_STORAGE` | Same purpose, Android 10 and older. |
| `WAKE_LOCK` | Hold a partial wakelock so the session survives screen-off. |
| `POST_NOTIFICATIONS` | Show the foreground-service notification (toggle wakelock / stop) on Android 13+. |
| `FOREGROUND_SERVICE` (+ `SPECIAL_USE`) | Keep the proot process alive in the background. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Ask to be exempt from Doze so the session is not suspended when the screen is off. |

Nothing leaves the device except the rootfs download.

## Building from source

CI does the whole build — there is nothing to set up locally beyond a checkout:

```bash
git clone https://github.com/deepleakk/Parroot.git
cd Parroot
```

The workflow (`.github/workflows/build.yml`):

1. downloads one prebuilt proot tree per ABI and packages it as JNI
   libraries: `app/src/main/jniLibs/<abi>/libproot.so` (+ `libprootloader.so`,
   `libprootloader32.so`). They must live in `nativeLibraryDir` because
   Android 10+ (SELinux W^X) forbids `execve()` of files in the app's private
   data directory;
2. provisions Gradle 8.9 and generates the wrapper (`gradle-wrapper.jar` is
   not committed);
3. runs `./gradlew assembleDebug`, which emits the five split APKs.

Toolchain: **AGP 8.5.2 · Kotlin 1.9.24 · Gradle 8.9 · JDK 17 · compileSdk 34 · minSdk 21**.

To build locally you need the same thing CI has: JDK 17, the Android SDK, and
network access for the proot download step.

## Project layout

```
app/src/main/java/my/parroot/tool/
├── MainActivity.kt            permission gate, install screen, terminal UI, menu
├── abi/AbiCatalog.kt          single source of truth for every ABI
├── service/ParrootService.kt  foreground service + wakelock notification
├── ui/AppPrefs.kt             terminal/UI preferences (font, layout, screen on)
└── proot/
    ├── PreinstallManager.kt   rootfs download (resumable) + extract
    ├── ProotRuntime.kt        locates proot + loader in nativeLibraryDir
    ├── ProotRunner.kt         starts/runs proot processes
    ├── TerminalSession.kt     interactive PTY session + resize plumbing
    ├── TarExtractor.kt        ustar/GNU/pax tar reader (hand-written)
    └── ArchiveExtractor.kt    gzip / xz container sniffing
app/src/main/assets/
├── start-parrot.sh            proot launch wrapper (runs proot from native dir)
├── parroot-session.sh         guest-side PTY launcher (`script`) + resize watcher
└── terminal/                  offline xterm.js terminal UI (xterm.js, fit addon,
                               JetBrains Mono fonts, index.html, app.js)
app/src/main/jniLibs/<abi>/    proot toolchain as lib*.so (filled in by CI)
```

### Why a hand-written tar reader?

Android ships **no `xz` binary at all**, and the rootfs is a `.tar.xz`, so the
decompression has to happen in-process — that is what `org.tukaani:xz` is for.
Shelling out to `tar` is not reliable either: toybox's tar is not guaranteed
to handle GNU/pax archives with long paths, symlinks and hardlinks on every
API level back to 21. `TarExtractor` therefore parses the format itself and
creates links through `android.system.Os`.

## Credits

- [proot](https://github.com/proot-me/proot) — the syscall interception layer
  that makes all of this possible.
- [green-green-avk/build-proot-android](https://github.com/green-green-avk/build-proot-android)
  — prebuilt, relocatable proot trees for Android, used for all four ABIs.
- [EXALAB/AnLinux-Resources](https://github.com/EXALAB/AnLinux-Resources) —
  the Parrot OS rootfs archives.
- [xterm.js](https://xtermjs.org/) (MIT) and
  [@xterm/addon-fit](https://github.com/xtermjs/xterm.js) — terminal emulator
  bundled offline in `assets/terminal/`.
- [JetBrains Mono](https://www.jetbrains.com/lp/mono/) (OFL) — bundled
  terminal font.
