#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODE="aoa"
ENCODER="vaapi"
FPS="60"
BITRATE="25M"
SIZE=""
PORT="5000"
CTRL_PORT="5001"
AUDIO_PORT="5002"
ADB_BIN="${ADB_BIN:-$HOME/Android/Sdk/platform-tools/adb}"
RES_FILE="/tmp/usbscreen_res_$$"
AUDIO_SRC_FILE="/tmp/usbscreen_audio_src_$$"
FFMPEG_PID=""
CTRL_PID=""
AUDIO_PID=""
AOA_PID=""
NULL_SINK_MOD=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --aoa) MODE="aoa"; shift ;;
    --adb) MODE="adb"; shift ;;
    --vaapi) ENCODER="vaapi"; shift ;;
    --software) ENCODER="software"; shift ;;
    --fps) FPS="$2"; shift 2 ;;
    --bitrate) BITRATE="$2"; shift 2 ;;
    --size) SIZE="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    -h|--help)
      echo "Uso: $0 [--aoa|--adb] [--vaapi|--software] [--fps 60] [--bitrate 25M] [--size 1920x1080]"
      exit 0
      ;;
    *) echo "Opción desconocida: $1"; exit 1 ;;
  esac
done

cleanup() {
  pkill -P "$$" 2>/dev/null || true
  [[ -n "$FFMPEG_PID" ]] && kill "$FFMPEG_PID" 2>/dev/null || true
  [[ -n "$AOA_PID" ]] && kill "$AOA_PID" 2>/dev/null || true
  [[ -n "$AUDIO_PID" ]] && kill "$AUDIO_PID" 2>/dev/null || true
  [[ -n "$CTRL_PID" ]] && kill "$CTRL_PID" 2>/dev/null || true
  if [[ -n "$NULL_SINK_MOD" ]]; then
    pactl unload-module "$NULL_SINK_MOD" 2>/dev/null || true
  fi
  rm -f "$RES_FILE" "$AUDIO_SRC_FILE"
}
trap cleanup EXIT INT TERM

on_res_change() {
  if [[ -f "$RES_FILE" ]]; then
    SIZE="$(cat "$RES_FILE")"
  fi
  [[ -n "$FFMPEG_PID" ]] && kill "$FFMPEG_PID" 2>/dev/null || true
}
trap on_res_change USR1

on_audio_change() {
  pkill -f "parec --latency-msec=15" 2>/dev/null || true
}
trap on_audio_change USR2

if [[ "$MODE" == "adb" || "$MODE" == "aoa" ]]; then
  pkill -f "$SCRIPT_DIR/control_server" 2>/dev/null || true
  pkill -f "$SCRIPT_DIR/aoa_send" 2>/dev/null || true
  fuser -k "${CTRL_PORT}/tcp" "${AUDIO_PORT}/tcp" "5003/tcp" 2>/dev/null || true
  sleep 0.2
fi

make -s -C "$SCRIPT_DIR"

if [[ -z "$SIZE" ]]; then
  if command -v xrandr >/dev/null 2>&1; then
    SIZE="$(xrandr --current 2>/dev/null | sed -n 's/.*current \([0-9]\+\) x \([0-9]\+\).*/\1x\2/p' | head -n 1)"
  fi
  SIZE="${SIZE:-1920x1080}"
fi

echo "default" > "$AUDIO_SRC_FILE"
if command -v pactl >/dev/null 2>&1; then
  NULL_SINK_MOD="$(pactl load-module module-null-sink sink_name=usbscreen_sink sink_properties=device.description=USB_Screen_Tablet 2>/dev/null || true)"
fi

(
  while true; do
    "$SCRIPT_DIR/control_server" "$CTRL_PORT" "$$" "$RES_FILE" "$AUDIO_SRC_FILE" || true
    sleep 0.5
  done
) &
CTRL_PID=$!

if [[ "$MODE" == "adb" ]]; then
  "$ADB_BIN" reverse "tcp:${PORT}" "tcp:${PORT}"
  "$ADB_BIN" reverse "tcp:${CTRL_PORT}" "tcp:${CTRL_PORT}"
  "$ADB_BIN" reverse "tcp:${AUDIO_PORT}" "tcp:${AUDIO_PORT}"
  echo "ADB reverse activo en puertos ${PORT} (video), ${CTRL_PORT} (control), ${AUDIO_PORT} (audio)."
fi

python3 - "$AUDIO_PORT" "$AUDIO_SRC_FILE" << 'PYEOF' &
import os, socket, subprocess, sys

port = int(sys.argv[1])
src_file = sys.argv[2]

srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", port))
srv.listen(2)

while True:
    cli, _ = srv.accept()
    cli.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    mode = "default"
    try:
        with open(src_file) as f:
            mode = f.read().strip()
    except OSError:
        pass

    if mode == "sink":
        dev = "usbscreen_sink.monitor"
    else:
        out = subprocess.run(["pactl", "get-default-sink"], capture_output=True, text=True).stdout.strip()
        dev = f"{out}.monitor" if out else "default"

    proc = subprocess.Popen(
        ["parec", "--latency-msec=20", "--format=s16le", "--rate=48000", "--channels=2", "-d", dev],
        stdout=subprocess.PIPE
    )
    try:
        while True:
            data = proc.stdout.read(1920)
            if not data:
                break
            cli.sendall(data)
    except OSError:
        pass
    finally:
        proc.kill()
        proc.wait()
        cli.close()
PYEOF
  AUDIO_PID=$!

if [[ "$MODE" == "aoa" ]]; then
  "$SCRIPT_DIR/aoa_send" &
  AOA_PID=$!
  sleep 0.3
fi

while true; do
  if [[ "$ENCODER" == "vaapi" ]]; then
    FFMPEG_INPUT=(-vaapi_device /dev/dri/renderD128 -f x11grab -framerate "$FPS" -video_size "$SIZE" -i "${DISPLAY:-:0}")
    FFMPEG_CODEC=(-vf 'hwupload,scale_vaapi=format=nv12' -c:v h264_vaapi -profile:v constrained_baseline -level 4.2 -rc_mode CBR -b:v "$BITRATE" -maxrate "$BITRATE" -bufsize 2M -g "$FPS" -bf 0)
  else
    FFMPEG_INPUT=(-f x11grab -framerate "$FPS" -video_size "$SIZE" -i "${DISPLAY:-:0}")
    FFMPEG_CODEC=(-pix_fmt yuv420p -c:v libx264 -preset ultrafast -tune zerolatency -profile:v baseline -b:v "$BITRATE" -maxrate "$BITRATE" -bufsize 2M -g "$FPS" -bf 0)
  fi

  echo "Transmitiendo ${SIZE} @ ${FPS}fps (${ENCODER}, ${BITRATE}) en modo ${MODE}..."

  if [[ "$MODE" == "adb" ]]; then
    ffmpeg -hide_banner -loglevel warning \
      "${FFMPEG_INPUT[@]}" \
      "${FFMPEG_CODEC[@]}" \
      -f h264 "tcp://127.0.0.1:${PORT}?listen=1" &
    FFMPEG_PID=$!
    wait "$FFMPEG_PID" || true
    FFMPEG_PID=""
    sleep 0.2
  else
    while ! (echo >/dev/tcp/127.0.0.1/5003) 2>/dev/null; do
      sleep 0.3
    done
    ffmpeg -hide_banner -loglevel warning \
      "${FFMPEG_INPUT[@]}" \
      "${FFMPEG_CODEC[@]}" \
      -f h264 "tcp://127.0.0.1:5003" &
    FFMPEG_PID=$!
    wait "$FFMPEG_PID" || true
    FFMPEG_PID=""
    sleep 0.3
  fi
done
