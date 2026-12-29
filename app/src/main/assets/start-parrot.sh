#!/system/bin/sh
# Launch a command (or an interactive login shell) inside the Parrot rootfs.
#
# Invoked by ProotRunner as:
#   start-parrot.sh <proot-binary> <rootfs-dir> <tmp-dir> [command...]
#
# Deliberately NOT `set -e`: the proot invocation below is checked and its
# exit code is propagated as our own, and a retry path has to survive it.

PROOT_BIN="$1"
ROOTFS_DIR="$2"
TMP_DIR="$3"
shift 3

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

# ---------------------------------------------------------------------------
# Working directory
#
# PRoot's PT_INTERP is the absolute /system/bin/linker64, so nothing here
# depends on the cwd - but ProcessBuilder starts this script at "/" and the
# tree is laid out as root/bin/proot next to root/libexec/proot/*, so running
# from the binary's own directory keeps every relative path in the tree
# (and any future relative interpreter) resolvable. Harmless, and it makes
# the diagnostics below point at real paths.
# ---------------------------------------------------------------------------
PROOT_DIR=$(dirname "$PROOT_BIN")
PROOT_NAME=$(basename "$PROOT_BIN")
cd "$PROOT_DIR" || {
    echo "[ERR] cannot enter $PROOT_DIR" >&2
    exit 127
}

# Where proot finds the stub loader that actually loads guest ELFs.
#
# proot looks for `../libexec/proot/loader` relative to its own executable
# (and/or the cwd) - so when it is started through the system linker (the
# fallback below) that resolves to /system/libexec/proot/loader, which does
# not exist. Every execve inside the guest then dies with ENOENT, because a
# guest binary is a foreign ELF whose interpreter (ld-linux) is not on the
# Android host: proot reports `execve("/usr/bin/sh"): No such file or
# directory` even though the file is right there in the rootfs.
#
# An absolute path removes both dependencies (cwd and /proc/self/exe).
# PROOT_LOADER_32 mirrors proot's own default for 32-bit guests.
export PROOT_LOADER="$PROOT_DIR/../libexec/proot/loader"
export PROOT_LOADER_32="$PROOT_DIR/../libexec/proot/loader32"

# Safety net. TarExtractor already chmods from the tar header, and
# ProotRuntime re-runs repairPermissions() on every launch, but the cost of
# three chmods is nothing next to the cost of an unreadable/unexecutable
# binary: execve opens the file O_RDONLY, so a missing read bit yields
# EACCES - reported as exit 126, "Permission denied".
chmod 755 "$PROOT_NAME" \
          "$PROOT_DIR/../libexec/proot/loader" \
          "$PROOT_DIR/../libexec/proot/loader32" 2>/dev/null

if [ ! -x "$PROOT_NAME" ]; then
    echo "[ERR] proot is not executable: $PROOT_DIR/$PROOT_NAME" >&2
    ls -l "$PROOT_DIR" >&2
    exit 126
fi

# Probe once so a blocked direct exec can fall back to the system linker,
# which loads the binary itself and ignores PT_INTERP entirely (this is the
# same trick used to run bionic ELFs whose interpreter is missing).
#
# NOTE: the command must be written `./proot`, never bare `proot` - a name
# without a slash is looked up in $PATH, and there is no proot there, so the
# probe would report 127 ("not found") and always take the fallback.
USE_LINKER=0
PROOT_VERSION=$(./"$PROOT_NAME" --version 2>&1)
PROBE=$?
# The probe's output is captured, so a real exec error would otherwise be
# swallowed - surface it, it carries the errno that explains the failure.
if [ "$PROBE" -ne 0 ] && [ -n "$PROOT_VERSION" ]; then
    echo "[..] probe output (exit $PROBE):" >&2
    echo "$PROOT_VERSION" | sed -n '1,4p' >&2
fi
if [ "$PROBE" -eq 126 ] || [ "$PROBE" -eq 127 ]; then
    echo "[..] direct exec failed (exit $PROBE), retrying via the system linker" >&2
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
if [ -n "$PROOT_INFO" ]; then
    echo "[..] $PROOT_INFO"
else
    echo "[..] proot exec OK"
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
set -- -r "$ROOTFS_DIR" -0 -w /root \
       -b /dev -b /proc -b /sys -b /system \
       -b "$TMP_DIR" -b "$ROOTFS_DIR" \
       $STORAGE_BINDS \
       "$@"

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
    echo "       interp:$(ls -l "$PROOT_DIR/../libexec/proot/" 2>&1)" >&2
    # proot reports the *guest* path it failed on, which says nothing about
    # what is really on disk. Look at the rootfs directly - no proot needed.
    echo "       /bin:      $(ls -ld "$ROOTFS_DIR/bin" 2>&1)" >&2
    echo "       bin/sh:    $(ls -l "$ROOTFS_DIR/bin/sh" 2>&1)" >&2
    echo "       usr/bin/sh:$(ls -l "$ROOTFS_DIR/usr/bin/sh" 2>&1)" >&2
    echo "       loader:    $(ls -l "$ROOTFS_DIR/lib"/ld-*.so* "$ROOTFS_DIR/lib/aarch64-linux-gnu"/ld-*.so* 2>&1 | head -4)" >&2
    echo "       rootfs top:$(ls "$ROOTFS_DIR" 2>&1 | head -12)" >&2
fi
exit "$RC"
