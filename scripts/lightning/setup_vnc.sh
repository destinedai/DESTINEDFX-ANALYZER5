#!/usr/bin/env bash
# One-time desktop install for Lightning AI Studio: VNC server + XFCE + noVNC.
#   ./scripts/lightning/setup_vnc.sh
set -euo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
SUDO=""
if [ "$(id -u)" -ne 0 ]; then SUDO="sudo"; fi

PACKAGES=(
  tigervnc-standalone-server tigervnc-common tigervnc-tools
  xfce4 xfce4-goodies dbus-x11 xterm
  novnc websockify python3-numpy x11vnc
  curl ca-certificates
)

missing=()
for package in "${PACKAGES[@]}"; do
  dpkg -s "$package" >/dev/null 2>&1 || missing+=("$package")
done

if [ "${#missing[@]}" -eq 0 ]; then
  echo "VNC packages already installed."
else
  echo "Installing: ${missing[*]}"
  if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
    echo "DRY RUN: would install ${missing[*]}"
  else
    $SUDO apt-get update -y
    DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "${missing[@]}"
  fi
fi

mkdir -p "$ROOT/.data/vnc" "$ROOT/.data/logs" "$ROOT/.data/secrets"
chmod 700 "$ROOT/.data/secrets" 2>/dev/null || true

# XFCE session under TigerVNC. No desktop manager, no dbus session.
cat > "$ROOT/.data/vnc/xstartup" <<'XSTARTUP'
#!/bin/sh
unset SESSION_MANAGER
unset DBUS_SESSION_BUS_ADDRESS
xsetroot -solid "#101418" 2>/dev/null || true
exec startxfce4
XSTARTUP
chmod 755 "$ROOT/.data/vnc/xstartup"

# noVNC page root used by websockify.
NOVNC_WEB=""
for candidate in /usr/share/novnc /usr/share/novnc/www /usr/local/share/novnc; do
  if [ -d "$candidate" ]; then NOVNC_WEB="$candidate"; break; fi
done
if [ -n "$NOVNC_WEB" ]; then
  echo "noVNC web root: $NOVNC_WEB"
else
  echo "WARNING: noVNC web files not found. Reinstall the novnc package." >&2
fi

echo "VNC setup finished. Next: ./scripts/lightning/start_vnc.sh"
