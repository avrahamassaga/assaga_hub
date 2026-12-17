#!/bin/sh
# Logitech C920 on the Ender 3 V3 KE: raw MJPEG straight from the camera, served over plain TCP
# for HOME-BIG's printer-view (/opt/homebox/apps/printer-view), which is the only client and fans
# it out. Nothing here decodes or re-encodes, so the printer's CPU only copies bytes.
#
# Why not mjpg_streamer: the firmware's input_uvc.so lacks parse_resolution_opt, so it is stuck at
# 640x480. The previous script is kept as supervise-mjpg.sh (switch back: copy it over this file
# and run /etc/init.d/S99logitech_camera restart). printer-view falls back to :8080 by itself.
#
# Settings live in camera.conf next to this file (RES, FPS, PORT, FOCUS, EXTRA_CTRLS).
BASE=/usr/data/logitech-camera
PIDFILE=/var/run/logitech-camera.pid
LOG=/tmp/logitech-camera.log
RES=1280x720
FPS=30
PORT=8081
FOCUS=auto
EXTRA_CTRLS=
[ -r "$BASE/camera.conf" ] && . "$BASE/camera.conf"
W=${RES%x*}
H=${RES#*x}
exec >> "$LOG" 2>&1

cleanup() {
    # The pipeline runs in its own process group: stop all of it.
    [ -n "$pipe" ] && kill -TERM -- "-$pipe" 2>/dev/null
    rm -f "$PIDFILE"
}
trap cleanup EXIT
trap 'exit 0' INT TERM

usb_reset() {
    # Same as unplugging the camera: clears a C920 stuck in I/O errors.
    [ -n "$usb_parent" ] && [ -w "$usb_parent/authorized" ] || return 1
    # Only ever the Logitech C920 itself: the printer's MCU and the USB hub share this bus.
    [ "$(cat "$usb_parent/idVendor" 2>/dev/null)" = 046d ] && \
        [ "$(cat "$usb_parent/idProduct" 2>/dev/null)" = 08e5 ] || return 1
    echo "$(date): camera stuck, resetting USB ($usb_parent)"
    echo 0 > "$usb_parent/authorized"; sleep 2; echo 1 > "$usb_parent/authorized"; sleep 4
}

probe() {
    # Can the camera deliver 3 frames within 4 s? (busybox has no `timeout`)
    v4l2-ctl -d "$device" --stream-mmap=4 --stream-count=3 --stream-to=/dev/null >/dev/null 2>&1 &
    p=$!
    i=0
    while kill -0 "$p" 2>/dev/null && [ "$i" -lt 8 ]; do sleep 0.5; i=$((i + 1)); done
    if kill -0 "$p" 2>/dev/null; then kill -9 "$p" 2>/dev/null; wait "$p" 2>/dev/null; return 1; fi
    wait "$p"
}

find_camera() {
    device=
    for entry in /sys/class/video4linux/video*; do
        [ -r "$entry/name" ] || continue
        if [ "$(cat "$entry/name")" = 'HD Pro Webcam C920' ]; then
            # The C920 exposes two nodes; the capture one lists formats.
            dev="/dev/${entry##*/}"
            v4l2-ctl -d "$dev" --list-formats 2>/dev/null | grep -q MJPG || continue
            device=$dev
            usb_parent=$(readlink -f "$entry/device/..")
            if [ "$(cat "$usb_parent/idVendor" 2>/dev/null)" = 046d ] && \
               [ "$(cat "$usb_parent/idProduct" 2>/dev/null)" = 08e5 ]; then
                echo on > "$usb_parent/power/control"   # never let USB autosuspend the camera
            fi
            return 0
        fi
    done
    return 1
}

apply_controls() {
    # 50 Hz mains in Israel (60 Hz flickers under the room light); keep the frame rate in low
    # light instead of slowing down for exposure; a fixed focus stops autofocus "breathing".
    v4l2-ctl -d "$device" -c power_line_frequency=1 -c exposure_auto_priority=0 2>/dev/null
    if [ "$FOCUS" = auto ]; then
        v4l2-ctl -d "$device" -c focus_auto=1 2>/dev/null
    else
        v4l2-ctl -d "$device" -c focus_auto=0 2>/dev/null
        v4l2-ctl -d "$device" -c focus_absolute="$FOCUS" 2>/dev/null
    fi
    [ -n "$EXTRA_CTRLS" ] && v4l2-ctl -d "$device" -c "$EXTRA_CTRLS" 2>/dev/null
}

# Wi-Fi power saving adds latency spikes to a steady stream.
wl PM 0 2>/dev/null || iw dev wlan0 set power_save off 2>/dev/null || true   # Broadcom/Cypress: PM 0 = never sleep

echo "$(date): camera supervisor started (${W}x${H} @ ${FPS} fps, tcp :$PORT)"
while :; do
    if ! find_camera; then
        sleep 5
        continue
    fi
    if [ "$(wc -c < "$LOG")" -gt 131072 ]; then
        : > "$LOG"
    fi
    # Format and controls once per camera appearance, not on every reconnect: each control
    # write is a USB request, and a flood of them (ETIMEDOUT, -145) wedged the C920 once.
    if [ "$device" != "${configured:-}" ]; then
        v4l2-ctl -d "$device" --set-fmt-video=width="$W",height="$H",pixelformat=MJPG --set-parm="$FPS" >/dev/null 2>&1
        apply_controls
        configured=$device
    fi
    # A session shorter than 8 s (the server gives up after 5 s without data) means the camera is not delivering: prove it, reset if needed.
    if [ "${short:-0}" -ge 2 ]; then
        if ! probe; then
            # At most one reset per 15 min: if it does not help, the USB controller itself is
            # stuck and only a printer reboot clears it; hammering it would only stress the kernel.
            now=$(date +%s)
            if [ $(( now - ${last_reset:-0} )) -ge 900 ]; then
                last_reset=$now
                usb_reset
                configured=
            else
                sleep 20
            fi
            short=0
            continue
        fi
    fi
    echo "$(date): streaming $device ${W}x${H}@${FPS} on tcp :$PORT"
    # One client at a time. When nc ends (client gone), `kill 0` ends the whole group too, so a
    # v4l2-ctl stuck waiting for a frame can never hold the camera.
    started=$(date +%s)
    # (A FIFO, not a pipe: busybox ash's $! of a pipeline is its FIRST command, so the shell
    # could not wait on nc alone.)
    rm -f /tmp/camera.fifo; mkfifo /tmp/camera.fifo
    setsid sh -c "nice -n 5 v4l2-ctl -d '$device' --stream-mmap=4 --stream-to=/tmp/camera.fifo 2>/dev/null & nc -l -p $PORT -N < /tmp/camera.fifo; kill 0" &
    pipe=$!
    wait "$pipe"
    pipe=
    if [ $(( $(date +%s) - started )) -lt 8 ]; then short=$(( ${short:-0} + 1 )); else short=0; fi
    sleep 1
done
