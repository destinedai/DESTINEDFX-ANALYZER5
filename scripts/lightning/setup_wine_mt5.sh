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
  xvfb x11-utils xdotool imagemagick
  libgl1 libglx-mesa0 libegl1
  software-properties-common gnupg cabextract winbind
)
# WineHQ Staging WoW64 (proven fix for the blank MT5 window). Ubuntu wine
# drew a 312x102 blank terminal64.exe window with no title and empty logs;
# staging draws the real MetaTrader window. Installs winehq-staging from
# WineHQ and puts its bin first in PATH for this run.
STAGING_WINE=""
STAGING_WINEBOOT=""
STAGING_WINECFG=""
ensure_wine_staging() {
  if [ -n "${WINE_STAGING_BIN:-}" ] && [ -x "$WINE_STAGING_BIN/wine" ]; then
    STAGING_WINE="$WINE_STAGING_BIN/wine"; STAGING_WINEBOOT="$WINE_STAGING_BIN/wineboot"; STAGING_WINECFG="$WINE_STAGING_BIN/winecfg"
    return 0
  fi
  for cand in /opt/wine-staging/bin /opt/wine-staging; do
    if [ -x "$cand/wine" ]; then
      STAGING_WINE="$cand/wine"; STAGING_WINEBOOT="$cand/wineboot"; STAGING_WINECFG="$cand/winecfg"
      return 0
    fi
  done
  if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
    echo "DRY RUN: would add the WineHQ apt repository and install winehq-staging (WoW64)."
    STAGING_WINE="wine"; STAGING_WINEBOOT="wineboot"; STAGING_WINECFG="winecfg"
    return 0
  fi
  echo "Installing WineHQ Wine Staging (WoW64) from WineHQ..."
  $SUDO mkdir -p /etc/apt/keyrings
  if [ ! -s /etc/apt/keyrings/winehq-archive.key ]; then
    $SUDO wget -qO /etc/apt/keyrings/winehq-archive.key https://dl.winehq.org/wine-builds/winehq.key || {
      echo "ERROR: could not download the WineHQ key. Check the network, then run ./drive.sh again." >&2; return 1; }
  fi
  . /etc/os-release 2>/dev/null || true
  local codename="${VERSION_CODENAME:-$(lsb_release -cs 2>/dev/null || echo bookworm)}"
  if ! $SUDO wget -qNP /etc/apt/sources.list.d/ "https://dl.winehq.org/wine-builds/debian/dists/$codename/winehq-$codename.sources" 2>/dev/null; then
    printf 'Types: deb\nURIs: https://dl.winehq.org/wine-builds/debian\nSuites: %s\nComponents: main\nArchitectures: amd64 i386\nSigned-By: /etc/apt/keyrings/winehq-archive.key\n' "$codename" | $SUDO tee "/etc/apt/sources.list.d/winehq-$codename.sources" >/dev/null
  fi
  $SUDO dpkg --add-architecture i386 || true
  $SUDO apt-get update -y || { echo "ERROR: apt-get update failed for WineHQ staging." >&2; return 1; }
  DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends winehq-staging || {
    echo "ERROR: winehq-staging did not install. See the apt output above." >&2; return 1; }
  for cand in /opt/wine-staging/bin /opt/wine-staging; do
    if [ -x "$cand/wine" ]; then
      STAGING_WINE="$cand/wine"; STAGING_WINEBOOT="$cand/wineboot"; STAGING_WINECFG="$cand/winecfg"
      return 0
    fi
  done
  local wgot=""
  wgot="$(command -v wine-staging 2>/dev/null || true)"
  if [ -n "$wgot" ] && [ -x "$wgot" ]; then
    local dgot=""; dgot="$(dirname "$wgot")"
    STAGING_WINE="$wgot"; STAGING_WINEBOOT="$dgot/wineboot"; STAGING_WINECFG="$dgot/winecfg"
    return 0
  fi
  echo "ERROR: wine-staging installed but no wine binary was found under /opt/wine-staging." >&2
  return 1
}

missing=()
for package in "${PACKAGES[@]}"; do
  dpkg -s "$package" >/dev/null 2>&1 || missing+=("$package")
done
if [ "${#missing[@]}" -gt 0 ]; then
  echo "Installing: ${missing[*]}"
  if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
    echo "DRY RUN: would install ${missing[*]}"
  else
    $SUDO dpkg --add-architecture i386 || true
    $SUDO apt-get update -y
    DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "${missing[@]}"
  fi
fi

# Wine first: WineHQ staging must be in place before any prefix is built.
if ! ensure_wine_staging; then
  echo "ERROR: WineHQ staging WoW64 is required for MT5. See above." >&2
  exit 1
fi
export WINE_BIN="$STAGING_WINE"
export WINEBOOT_BIN="$STAGING_WINEBOOT"
case "$STAGING_WINE" in
  */*) export PATH="$(dirname "$STAGING_WINE"):$PATH" ;;
esac
echo "Staging wine: $STAGING_WINE ($("$STAGING_WINE" --version 2>/dev/null || echo unknown))"
if ! command -v winetricks >/dev/null 2>&1 && [ "${LIGHTNING_DRY_RUN:-0}" != "1" ]; then
  $SUDO apt-get install -y winetricks >/dev/null 2>&1 || true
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
if wine_prefix_ready "$WINEPREFIX" && wine_prefix_is_staging "$WINEPREFIX"; then
  echo "OK: Wine prefix already works with wine-staging (syswow64/kernel32.dll present, staging marker present)."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ] && wine_prefix_ready "$WINEPREFIX" && ! wine_prefix_is_staging "$WINEPREFIX"; then
  echo "Wine prefix was built with old Ubuntu wine, not wine-staging WoW64 (MT5 blank window). Backing it up and rebuilding with staging."
  if ! repair_wine_prefix "$WINEPREFIX" "$WINEBOOT_LOG"; then
    echo "ERROR: the staging prefix could not be rebuilt automatically." >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    exit 1
  fi
  mark_wine_prefix_staging "$WINEPREFIX"
  echo "OK: Wine prefix rebuilt with wine-staging. MT5 will be installed into it now."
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
  if ! WINEPREFIX="$WINEPREFIX" WINEARCH="$WINEARCH" WINEDLLOVERRIDES='mscoree,mshtml=' timeout 300 "$STAGING_WINEBOOT" -u > "$WINEBOOT_LOG" 2>&1; then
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
  mark_wine_prefix_staging "$WINEPREFIX"
  echo "OK: Wine prefix built with wine-staging (syswow64/kernel32.dll present)."
fi

# MT5 itself: the official Deriv-branded terminal from deriv.com.
# The generic MetaQuotes terminal ships config/servers.dat with only
# "Copyright MetaQuotes", so MT5 ignores /server:Deriv-Demo and never logs
# in. The branded build ships the Deriv server list.
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"
if ! "$ROOT/scripts/lightning/setup_deriv_mt5.sh"; then
  echo "ERROR: the Deriv MT5 terminal did not install. See .data/logs/deriv-mt5-install.log" >&2
  exit 1
fi
echo "MT5 ready: $(mt5_terminal_dir || echo 'not found')"
exit 0
