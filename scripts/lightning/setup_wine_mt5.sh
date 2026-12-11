#!/usr/bin/env bash
# Install Wine, Xvfb and the MetaTrader 5 terminal for Lightning AI Studio.
#   ./scripts/lightning/setup_wine_mt5.sh
# MT5_INSTALLER_URL: optional. Use your own installer URL instead of the
# official MetaQuotes download.
set -euo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
SUDO=""
if [ "$(id -u)" -ne 0 ]; then SUDO="sudo"; fi
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
MODE64="${WINEDEBUG:--all}"
export WINEDEBUG="$MODE64"
# Shared prefix checks (wine32_ready, wine_prefix_ready, wineboot_works).
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"

PACKAGES=(
  wine64 wine32 winetricks cabextract winbind
  xvfb x11-utils xdotool
  libgl1 libglx-mesa0 libegl1
)
missing=()
for package in "${PACKAGES[@]}"; do
  dpkg -s "$package" >/dev/null 2>&1 || missing+=("$package")
done
if [ "${#missing[@]}" -gt 0 ]; then
  echo "Installing: ${missing[*]}"
  if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
    echo "DRY RUN: would install ${missing[*]}"
  else
    # FIX (real Studio root cause): add the i386 architecture BEFORE any
    # apt install. Adding it after made "wine32" unresolvable, so the
    # 32-bit Wine part was silently missing and every fresh prefix came
    # out without syswow64/kernel32.dll (wineboot: c0000135).
    $SUDO dpkg --add-architecture i386 || true
    $SUDO apt-get update -y
    DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "${missing[@]}"
    # wine32 must really be there now; never swallow this failure.
    if ! dpkg -s wine32:i386 >/dev/null 2>&1 && ! dpkg -s wine32 >/dev/null 2>&1; then
      echo "ERROR: wine32:i386 did not install. The 32-bit Wine part is required for MT5." >&2
      echo "Try by hand: sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
      exit 1
    fi
  fi
fi

if [ "${LIGHTNING_DRY_RUN:-0}" != "1" ] && ! command -v wine >/dev/null 2>&1; then
  echo "ERROR: wine is still missing after install." >&2
  exit 1
fi

mkdir -p "$ROOT/.data/downloads" "$ROOT/.data/logs" "$WINEPREFIX"

if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
  echo "DRY RUN: would create the Wine prefix and install MT5."
  exit 0
fi

# Make sure the prefix really works. A first wineboot creates it; it
# prints harmless fixme lines. Errors are NOT swallowed: a prefix that
# wineboot cannot build (missing syswow64/kernel32.dll, c0000135) must
# fail loudly here, not later as a ghost MT5 process with no window.
WINEBOOT_LOG="$ROOT/.data/logs/wineboot.log"
if wine_prefix_ok "$WINEPREFIX"; then
  echo "OK: Wine prefix already works (syswow64/kernel32.dll present, wineboot runs)."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ]; then
  # Broken leftovers from a run without wine32: back up, rebuild, and let
  # the unattended MT5 install below run again into the fresh prefix.
  # Nothing is deleted; the old folder moves to ~/.wine.broken.<date>.
  echo "Wine prefix is broken: $(wine_prefix_problem "$WINEPREFIX")"
  echo "Backing it up and rebuilding it by itself (no click needed)."
  if ! repair_wine_prefix "$WINEPREFIX" "$WINEBOOT_LOG"; then
    echo "ERROR: the Wine prefix could not be rebuilt automatically." >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    echo "Most likely cause: wine32:i386 is missing. Install it, then run ./drive.sh again:" >&2
    echo "  sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
    exit 1
  fi
  echo "OK: Wine prefix rebuilt (syswow64/kernel32.dll present). MT5 will be installed into it now."
else
  mkdir -p "$WINEPREFIX"
  if ! WINEPREFIX="$WINEPREFIX" WINEARCH="$WINEARCH" wineboot -u > "$WINEBOOT_LOG" 2>&1; then
    echo "ERROR: wineboot failed. The Wine prefix cannot be built. Last log lines:" >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    echo "Most likely cause: wine32:i386 is missing. Install it, then run this again:" >&2
    echo "  sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
    exit 1
  fi
  if ! wine_prefix_ready "$WINEPREFIX"; then
    echo "ERROR: wineboot finished but the prefix is broken (syswow64/kernel32.dll missing or empty)." >&2
    echo "Fix: install wine32:i386 (see wineboot.log), then run ./drive.sh again." >&2
    exit 1
  fi
  echo "OK: Wine prefix built (syswow64/kernel32.dll present)."
fi

INSTALLER_URL="${MT5_INSTALLER_URL:-https://download.mql5.com/cdn/web/metaquotes.software.corp/mt5/mt5setup.exe}"
INSTALLER="$ROOT/.data/downloads/mt5setup.exe"
if [ ! -s "$INSTALLER" ]; then
  echo "Downloading the MT5 installer"
  curl -fL --retry 3 --max-time 600 -o "$INSTALLER" "$INSTALLER_URL" || {
    echo "ERROR: the installer download failed. Set MT5_INSTALLER_URL and run again." >&2
    exit 1
  }
fi

TERMINAL="$WINEPREFIX/drive_c/Program Files/MetaTrader 5/terminal64.exe"

# No Gecko/Mono popup, no debug noise: the installer must not wait for a click.
export WINEDLLOVERRIDES="mscoree,mshtml="

install_mt5_unattended() {
  local display="${1:-:9}"
  local log="$ROOT/.data/logs/mt5-install.log"
  local xvfb_pid=""
  if ! command -v xdpyinfo >/dev/null 2>&1 || ! xdpyinfo -display "$display" >/dev/null 2>&1; then
    display=":9"
    Xvfb "$display" -screen 0 1600x900x24 > "$ROOT/.data/logs/xvfb.log" 2>&1 &
    xvfb_pid=$!
    sleep 2
  fi
  echo "Installing MT5 on $display. This can take a few minutes."
  DISPLAY="$display" wine "$INSTALLER" /auto > "$log" 2>&1 &
  local installer_pid=$!
  # Press the default button (Next / Install / Finish) until the terminal exists.
  # This replaces the click the wizard used to need.
  for _ in $(seq 1 120); do
    [ -f "$TERMINAL" ] && break
    DISPLAY="$display" xdotool search --onlyvisible --name 'MetaTrader' \
      windowactivate --sync key --clearmodifiers Return >/dev/null 2>&1 || true
    DISPLAY="$display" xdotool key --clearmodifiers Return >/dev/null 2>&1 || true
    kill -0 "$installer_pid" 2>/dev/null || { [ -f "$TERMINAL" ] || true; }
    sleep 2
  done
  # Give the installer a moment to write the last file, then stop it.
  for _ in $(seq 1 15); do
    [ -f "$TERMINAL" ] && break
    sleep 2
  done
  kill "$installer_pid" >/dev/null 2>&1 || true
  [ -n "$xvfb_pid" ] && kill "$xvfb_pid" >/dev/null 2>&1 || true
}

if [ -f "$TERMINAL" ]; then
  echo "MT5 terminal already installed: $TERMINAL"
else
  # Two real attempts. Each one writes the installer output to mt5-install.log.
  for attempt in 1 2; do
    echo "MT5 install attempt $attempt/2"
    if command -v xdpyinfo >/dev/null 2>&1 && xdpyinfo -display :1 >/dev/null 2>&1; then
      install_mt5_unattended ":1"
    else
      install_mt5_unattended ":9"
    fi
    [ -f "$TERMINAL" ] && break
    echo "Attempt $attempt did not finish. See $ROOT/.data/logs/mt5-install.log" >&2
    sleep 5
  done
fi

if [ -f "$TERMINAL" ]; then
  echo "MT5 installed."
  echo "Start it with: ./scripts/lightning/start_mt5.sh"
  exit 0
else
  cat <<EOF
MT5 did not finish installing without a click.
Do this once in the VNC desktop:
  1. ./scripts/lightning/start_vnc.sh
  2. Open the noVNC page and log in.
  3. In a terminal on the same desktop run:
     DISPLAY=:1 WINEPREFIX=$WINEPREFIX wine "$INSTALLER"
  4. Click Next, choose the default folder, then Finish.
Re-run this script after that; it will find $TERMINAL.
Installer kept at: $INSTALLER
EOF
  # A real failure must stay visible: /health must not report Wine MT5 as done.
  exit 1
fi
