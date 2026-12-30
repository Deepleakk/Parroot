#!/bin/sh
# XDis guest launcher: starts an Xvfb display with x11vnc and a minimal
# Openbox desktop inside the Parrot rootfs. The Android side connects to the
# VNC bridge on 127.0.0.1:5901 and renders the framebuffer as XDis.
#
# The guest shares Android's loopback interface, so x11vnc can stay bound to
# localhost and still be reachable by the app. Packages are installed on the
# first launch and reused afterwards.

echo "[XDis] Preparing X display..."

MISSING=""
for BIN in Xvfb x11vnc xterm openbox; do
    if ! command -v "$BIN" >/dev/null 2>&1; then
        MISSING="$MISSING $BIN"
    fi
done

if [ -n "$MISSING" ]; then
    echo "[XDis] Installing X server packages:$MISSING"
    export DEBIAN_FRONTEND=noninteractive
    if ! apt-get update; then
        echo "[XDis] apt-get update failed. Check the network and retry."
        exit 1
    fi
    if ! apt-get install -y --no-install-recommends xvfb x11vnc xterm openbox; then
        echo "[XDis] Package install failed. Free some storage or check the network and retry."
        exit 1
    fi
    echo "[XDis] X server packages installed."
fi

# Clear a lock or socket left behind by an unclean stop of our own Xvfb.
rm -f /tmp/.X0-lock
rm -rf /tmp/.X11-unix/X0
mkdir -p /tmp/.X11-unix
chmod 1777 /tmp/.X11-unix 2>/dev/null
mkdir -p /tmp/runtime-root
chmod 700 /tmp/runtime-root 2>/dev/null

echo "[XDis] Starting Xvfb 1280x800..."
Xvfb :0 -screen 0 1280x800x24 -nolisten tcp -ac -noreset >/tmp/xdis-xvfb.log 2>&1 &
XVFB_PID=$!

I=0
while [ "$I" -lt 60 ]; do
    if [ -S /tmp/.X11-unix/X0 ]; then
        break
    fi
    if ! kill -0 "$XVFB_PID" 2>/dev/null; then
        echo "[XDis] Xvfb exited before the display was ready."
        tail -n 12 /tmp/xdis-xvfb.log 2>/dev/null
        exit 1
    fi
    sleep 0.2
    I=$((I + 1))
done

if [ ! -S /tmp/.X11-unix/X0 ]; then
    echo "[XDis] Xvfb socket did not appear."
    tail -n 12 /tmp/xdis-xvfb.log 2>/dev/null
    kill "$XVFB_PID" 2>/dev/null
    exit 1
fi

export DISPLAY=:0
export XDG_RUNTIME_DIR=/tmp/runtime-root

echo "[XDis] Starting x11vnc bridge on port 5901..."
x11vnc -display :0 -localhost -rfbport 5901 -forever -shared -nopw -quiet -noxdamage >/tmp/xdis-x11vnc.log 2>&1 &
X11VNC_PID=$!

I=0
while [ "$I" -lt 40 ]; do
    if ! kill -0 "$X11VNC_PID" 2>/dev/null; then
        echo "[XDis] x11vnc exited before the bridge was ready."
        tail -n 12 /tmp/xdis-x11vnc.log 2>/dev/null
        kill "$XVFB_PID" 2>/dev/null
        exit 1
    fi
    sleep 0.25
    I=$((I + 1))
done

echo "[XDis] Starting Openbox and xterm..."
openbox >/tmp/xdis-openbox.log 2>&1 &
OPENBOX_PID=$!
sleep 0.4
xterm -geometry 124x38+12+10 -fa 'DejaVu Sans Mono' -fs 11 -bg '#282828' -fg '#ebdbb2' -title 'Parrot XDis' >/tmp/xdis-xterm.log 2>&1 &
XTERM_PID=$!

cleanup() {
    kill "$XTERM_PID" "$OPENBOX_PID" "$X11VNC_PID" "$XVFB_PID" 2>/dev/null
    exit 0
}
trap cleanup TERM INT HUP

echo "[XDis] Ready on display :0"
echo "[XDis] GUI apps started from any terminal session appear here."

while kill -0 "$XVFB_PID" 2>/dev/null && kill -0 "$X11VNC_PID" 2>/dev/null; do
    sleep 2
done

echo "[XDis] X display stopped."
kill "$XTERM_PID" "$OPENBOX_PID" "$X11VNC_PID" "$XVFB_PID" 2>/dev/null
exit 0
