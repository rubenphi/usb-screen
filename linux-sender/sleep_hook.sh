#!/usr/bin/env bash
case "${1:-}" in
  post)
    if systemctl is-active --quiet usb-screen.service; then
      systemctl restart usb-screen.service || true
    fi
    ;;
esac
