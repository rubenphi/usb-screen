#!/usr/bin/env bash
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

find_xauth() {
  local xauth_from_ps
  xauth_from_ps="$(ps aux | awk '/Xorg|Xwayland/{for(i=1;i<=NF;i++) if($i=="-auth") print $(i+1)}' | head -n 1)"
  if [[ -n "$xauth_from_ps" && -r "$xauth_from_ps" ]]; then
    echo "$xauth_from_ps"
    return 0
  fi
  for f in /home/*/.Xauthority /run/user/*/xauth_* /var/run/sddm/* /run/lightdm/root/:0; do
    if [[ -r "$f" ]]; then
      echo "$f"
      return 0
    fi
  done
  return 1
}

while true; do
  if [[ -S /tmp/.X11-unix/X0 ]]; then
    export DISPLAY=":0"
    XAUTH="$(find_xauth || true)"
    if [[ -n "$XAUTH" ]]; then
      export XAUTHORITY="$XAUTH"
    fi
    "$SCRIPT_DIR/stream.sh" --aoa --fps 60 --bitrate 25M || true
  fi
  sleep 2
done
