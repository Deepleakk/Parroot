#!/system/bin/sh
# Launch a command (or an interactive login shell) inside the Parrot rootfs.
#
# Invoked by ProotRunner as:
#   start-parrot.sh <proot-binary> <rootfs-dir> <tmp-dir> <loader> [command...]
#
# <proot-binary> and <loader> live in the app's nativeLibraryDir
# (/data/app/<pkg>/lib/<abi>/libproot.so, libprootloader.so): Android 10+
# forbids execve() of files in the app's private data directory, so proot
# cannot run from filesDir.
#
# Deliberately NOT `set -e`: the proot invocation below is checked and its
# exit code is propagated as our own, and a retry path has to survive it.

PROOT_BIN="$1"
ROOTFS_DIR="$2"
TMP_DIR="$3"
LOADER_PATH="$4"
shift 4

# The guest command. No command given -> interactive login shell, the same
# default a terminal app would use. These words stay at the tail of "$@"
# while the proot options are prepended further down.
if [ "$#" -eq 0 ]; then
    set -- /bin/bash -l
fi

# A lone argument that contains shell syntax (spaces, &&, |, >, ...) is a
# command *line*, not a program name: hand it to the guest shell instead of
# letting proot look for a file literally named "uname -a && cat ...".
# A real argv array (what the terminal will pass) has no such characters and
# is still exec'd directly.
if [ "$#" -eq 1 ]; then
    case "$1" in
        *[!A-Za-z0-9_./:@%+=,-]*)
            set -- /bin/sh -c "$1"
            ;;
    esac
fi

# Android's app process has no PATH to pass on, and proot forwards the
# environment verbatim (its own error said `$PATH=(null)`). Give the guest
# the usual Debian/Parrot search path.
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export HOME=/root
export TERM="${TERM:-xterm-256color}"

if [ ! -e "$PROOT_BIN" ]; then
    echo "[ERR] proot binary not found: $PROOT_BIN" >&2
    exit 127
fi
if [ ! -d "$ROOTFS_DIR" ]; then
    echo "[ERR] rootfs not found: $ROOTFS_DIR" >&2
    echo "       run the Preinstall step first" >&2
    exit 127
fi

mkdir -p "$TMP_DIR" || exit 127
mkdir -p "$ROOTFS_DIR/root" "$ROOTFS_DIR/tmp" "$ROOTFS_DIR/dev" \
         "$ROOTFS_DIR/proc" "$ROOTFS_DIR/sys" || exit 127

export PROOT_TMP_DIR="$TMP_DIR"

PROOT_DIR=$(dirname "$PROOT_BIN")
PROOT_NAME=$(basename "$PROOT_BIN")
cd "$PROOT_DIR" || {
    echo "[ERR] cannot enter $PROOT_DIR" >&2
    exit 127
}

# Where proot finds the stub loader that actually loads guest ELFs.
#
# proot resolves `../libexec/proot/loader` relative to its own executable, so
# the loader must be handed over explicitly: it lives next to the binary as
# libprootloader.so in nativeLibraryDir. This loader is what maps guest
# binaries (from filesDir, which is not execve-allowed) into the process -
# without it every guest execve dies with ENOENT ("loader not found") or
# EACCES. PROOT_LOADER_32 mirrors proot's default for 32-bit guests.
if [ -n "$LOADER_PATH" ] && [ -f "$LOADER_PATH" ]; then
    export PROOT_LOADER="$LOADER_PATH"
    LOADER_DIR=$(dirname "$LOADER_PATH")
    if [ -f "$LOADER_DIR/libprootloader32.so" ]; then
        export PROOT_LOADER_32="$LOADER_DIR/libprootloader32.so"
    fi
else
    echo "[WARN] proot loader not given or missing: $LOADER_PATH" >&2
fi

# Safety net: native libs are extracted 0755 by the package manager, but make
# sure (chmod on /data/app is read-only for the app, so this may be a no-op).
chmod 755 "$PROOT_NAME" 2>/dev/null

if [ ! -x "$PROOT_NAME" ]; then
    echo "[ERR] proot is not executable: $PROOT_DIR/$PROOT_NAME" >&2
    ls -l "$PROOT_DIR" >&2
    exit 126
fi

# Probe once so a blocked direct exec can fall back to the system linker,
# which loads the binary itself and ignores PT_INTERP entirely.
USE_LINKER=0
PROOT_VERSION=$(./"$PROOT_NAME" --version 2>&1)
PROBE=$?
# The probe's output is captured, so a real exec error would otherwise be
# swallowed - surface it, it carries the errno that explains the failure.
if [ "$PROBE" -ne 0 ] && [ -n "$PROOT_VERSION" ] && [ "$PARROOT_EXEC" != "1" ]; then
    echo "[..] probe output (exit $PROBE):" >&2
    echo "$PROOT_VERSION" | sed -n '1,4p' >&2
fi
if [ "$PROBE" -eq 126 ] || [ "$PROBE" -eq 127 ]; then
    if [ "$PARROOT_EXEC" != "1" ]; then
        echo "[..] direct exec failed (exit $PROBE), retrying via the system linker" >&2
    fi
    if [ -x /system/bin/linker64 ]; then
        PROOT_CMD=/system/bin/linker64
        USE_LINKER=1
    elif [ -x /system/bin/linker ]; then
        PROOT_CMD=/system/bin/linker
        USE_LINKER=1
    else
        echo "[ERR] proot cannot be executed on this device (exit $PROBE)" >&2
        echo "       tree: $(ls -l "$PROOT_DIR" 2>&1)" >&2
        exit "$PROBE"
    fi
fi
PROOT_INFO=$(echo "$PROOT_VERSION" | sed -n '/built-in accelerators/p')
# Interactive terminal sessions skip the `[..]` banner lines so the screen
# starts clean at the shell prompt; other runs keep them as diagnostics.
if [ "$PARROOT_EXEC" != "1" ]; then
    if [ -n "$PROOT_INFO" ]; then
        echo "[..] $PROOT_INFO"
    else
        echo "[..] proot exec OK"
    fi
fi

# Only bind paths that exist on this device; a missing bind makes proot abort.
# /storage and /sdcard are optional, everything else is always there.
STORAGE_BINDS=""
for HOST_DIR in /storage /sdcard; do
    if [ -d "$HOST_DIR" ]; then
        STORAGE_BINDS="$STORAGE_BINDS -b $HOST_DIR"
    fi
done

# Prepend the proot options: every word on the right of `set --` is expanded
# first, so the guest command words kept in "$@" end up after the options.
#
# --link2symlink: Android's app-data filesystem rejects link(2) with EPERM,
# which makes dpkg fail while rotating /var/lib/dpkg/status to status-old
# ("error creating new backup file ... Permission denied"). The proot
# extension emulates hard links with symlinks so dpkg and apt can install.
set -- --kill-on-exit --link2symlink -r "$ROOTFS_DIR" -0 -w /root \
       -b /dev -b /proc -b /sys -b /system \
       -b "$TMP_DIR" -b "$ROOTFS_DIR" \
       $STORAGE_BINDS \
       "$@"

# Interactive terminal sessions set PARROOT_EXEC=1: replace this shell with
# proot so killing our process kills proot (and --kill-on-exit then reaps all
# guest tracees). The diagnostics below stay available for runCommand.
if [ "$PARROOT_EXEC" = "1" ]; then
    unset PARROOT_EXEC
    if [ "$USE_LINKER" -eq 1 ]; then
        exec "$PROOT_CMD" "$PROOT_BIN" "$@"
    else
        exec ./"$PROOT_NAME" "$@"
    fi
fi

if [ "$USE_LINKER" -eq 1 ]; then
    "$PROOT_CMD" "$PROOT_BIN" "$@"
else
    ./"$PROOT_NAME" "$@"
fi
RC=$?

if [ "$RC" -ne 0 ]; then
    echo "[ERR] proot exited with $RC" >&2
    echo "       cwd:   $(pwd)" >&2
    echo "       tree:  $(ls -l "$PROOT_DIR" 2>&1)" >&2
    echo "       loader:${PROOT_LOADER:-<unset>}" >&2
    # proot reports the *guest* path it failed on, which says nothing about
    # what is really on disk. Look at the rootfs directly - no proot needed.
    echo "       /bin:      $(ls -ld "$ROOTFS_DIR/bin" 2>&1)" >&2
    echo "       bin/sh:    $(ls -l "$ROOTFS_DIR/bin/sh" 2>&1)" >&2
    echo "       usr/bin/sh:$(ls -l "$ROOTFS_DIR/usr/bin/sh" 2>&1)" >&2
    echo "       rootfs top:$(ls "$ROOTFS_DIR" 2>&1 | head -12)" >&2
fi
exit "$RC"
