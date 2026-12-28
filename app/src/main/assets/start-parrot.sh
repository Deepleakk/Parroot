#!/system/bin/sh
# Launch a command (or an interactive login shell) inside the Parrot rootfs.
#
# Invoked by ProotRunner as:
#   start-parrot.sh <proot-binary> <rootfs-dir> <tmp-dir> [command...]
set -e

PROOT_BIN="$1"
ROOTFS_DIR="$2"
TMP_DIR="$3"
shift 3

if [ ! -x "$PROOT_BIN" ]; then
    echo "[ERR] proot tidak bisa dieksekusi: $PROOT_BIN" >&2
    exit 127
fi
if [ ! -d "$ROOTFS_DIR" ]; then
    echo "[ERR] rootfs tidak ditemukan: $ROOTFS_DIR" >&2
    exit 127
fi

mkdir -p "$TMP_DIR"
mkdir -p "$ROOTFS_DIR/root" "$ROOTFS_DIR/tmp" "$ROOTFS_DIR/dev" \
         "$ROOTFS_DIR/proc" "$ROOTFS_DIR/sys"

export PROOT_TMP_DIR="$TMP_DIR"

# Default to an interactive login shell, same as a terminal app would.
CMD="/bin/bash -l"
if [ "$#" -gt 0 ]; then
    CMD="$*"
fi

# Only bind paths that exist on this device; a missing bind makes proot abort.
BINDS=""
for HOST_DIR in /dev /proc /sys /system /storage /sdcard; do
    if [ -d "$HOST_DIR" ]; then
        BINDS="$BINDS -b $HOST_DIR"
    fi
done

# The environment is set inside the guest by the login shell itself, so we do
# not depend on /usr/bin/env existing in the rootfs.
exec "$PROOT_BIN" \
    -r "$ROOTFS_DIR" \
    -0 \
    -w /root \
    $BINDS \
    --link2symlink \
    /bin/sh -c 'export HOME=/root TERM=xterm-256color LANG=C.UTF-8
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export PATH
exec /bin/sh -c "$1"' sh "$CMD"
