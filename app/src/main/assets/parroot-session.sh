#!/bin/sh
# Guest-side entry point for an interactive Parroot terminal session.
#
# Invoked inside the rootfs as:  /bin/sh /root/.parroot-session.sh <size-file>
#
# Without a PTY, bash/readline/vim/top behave badly: no line editing, no job
# control, no colour detection. util-linux `script` is present in the Parrot
# rootfs and allocates a real PTY on /dev/ptmx, so we run bash under it and
# let script pump bytes between our stdin/stdout and the PTY.
#
# The host cannot ioctl() the guest PTY (it is created inside the guest), so
# the host writes the terminal size to a per-session file in /tmp whenever
# xterm reports a resize; the watcher below applies it with `stty -F`.

INNER_SCRIPT=/root/.parroot-session.sh

# ---- inner mode: runs on the PTY allocated by `script` --------------------
if [ "$1" = "--inner" ]; then
    SIZE_FILE="${2:-/tmp/.parroot-term-size}"
    PTY=$(tty 2>/dev/null)
    if [ -n "$PTY" ] && [ -r "$SIZE_FILE" ]; then
        (
            LAST=""
            while :; do
                CUR=$(cat "$SIZE_FILE" 2>/dev/null)
                if [ -n "$CUR" ] && [ "$CUR" != "$LAST" ]; then
                    if stty -F "$PTY" $CUR 2>/dev/null; then
                        LAST="$CUR"
                    fi
                fi
                sleep 1
            done
        ) </dev/null >/dev/null 2>&1 &
    fi
    export TERM=xterm-256color
    export LANG=C.UTF-8
    export LC_ALL=C.UTF-8
    # Any GUI app launched from the shell uses the XDis display when it runs.
    export DISPLAY="${DISPLAY:-:0}"
    export XDG_RUNTIME_DIR=/tmp/runtime-root
    mkdir -p "$XDG_RUNTIME_DIR"
    chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null
    cd /root 2>/dev/null || cd /
    exec /bin/bash -l
fi

# ---- outer mode: allocates the PTY and runs the inner mode on it ---------
SIZE_FILE="${1:-/tmp/.parroot-term-size}"
export TERM=xterm-256color
export LANG=C.UTF-8
export LC_ALL=C.UTF-8

if [ ! -x /usr/bin/script ]; then
    # No util-linux script: fall back to a plain interactive shell.
    exec /bin/bash -i
fi

# -q quiet, -f flush after each write, -e return the child's exit code,
# -c command, /dev/null as the (unused) typescript file.
exec /usr/bin/script -q -f -e -c "/bin/sh $INNER_SCRIPT --inner $SIZE_FILE" /dev/null
