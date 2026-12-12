#!/usr/bin/env bash
# Install the official Deriv-branded MetaTrader 5 terminal into a clean
# folder, so the terminal knows the Deriv servers (Deriv-Demo, Deriv-Server).
#   ./scripts/lightning/setup_deriv_mt5.sh
#
# Root cause this fixes:
#   The generic MetaQuotes terminal has config/servers.dat with only
#   "Copyright MetaQuotes". MT5 connects only to servers in servers.dat,
#   so /login /password /server:Deriv-Demo are ignored and the log never
#   shows an authorization line. The branded installer ships the list.
#
# Official source (Windows button on deriv.com/trading-platforms/deriv-mt5):
#   https://download.mql5.com/cdn/web/deriv.com.limited/mt5/deriv5setup.exe
# Verified: HTTP 200, application/exe, 5,273,504 bytes, PE32+ x86-64.
# Override only with another OFFICIAL broker installer:
#   MT5_INSTALLER_URL=...
#
# The old "C:\Program Files\MetaTrader 5" install is never touched.
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"

DERIV_URL="https://download.mql5.com/cdn/web/deriv.com.limited/mt5/deriv5setup.exe"
INSTALLER_URL="${MT5_INSTALLER_URL:-$DERIV_URL}"
DEST_DIR="$(mt5_deriv_dir)"
TERMINAL="$DEST_DIR/terminal64.exe"
DOWNLOADS="$ROOT/.data/downloads"
INSTALL_LOG="$ROOT/.data/logs/deriv-mt5-install.log"
mkdir -p "$DOWNLOADS" "$ROOT/.data/logs"

if [ -f "$TERMINAL" ] && mt5_servers_has_deriv "$DEST_DIR"; then
  echo "OK: Deriv MT5 already installed: $TERMINAL"
  echo "OK: config/servers.dat contains Deriv servers (Deriv-Demo)"
  exit 0
fi

if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is not usable: $(wine_prefix_problem "$WINEPREFIX")" >&2
  echo "Run ./drive.sh first; it repairs the prefix and then installs MT5." >&2
  exit 1
fi

INSTALLER="$DOWNLOADS/$(basename "${INSTALLER_URL%%\?*}")"
case "$INSTALLER" in *.exe) ;; *) INSTALLER="$DOWNLOADS/deriv5setup.exe" ;; esac

download_installer() {
  local code size
  rm -f "$INSTALLER"
  echo "Downloading the official Deriv MT5 installer"
  code="$(curl -fL --retry 3 --max-time 600 -o "$INSTALLER" -w '%{http_code}' "$INSTALLER_URL" 2>>"$INSTALL_LOG")" || true
  size="$(stat -c%s "$INSTALLER" 2>/dev/null || echo 0)"
  # A 404 page, a login page or an HTML file is never an installer.
  if [ "$size" -lt 1000000 ]; then
    echo "ERROR: the installer download failed (HTTP ${code:-?}, $size bytes)." >&2
    echo "URL: $INSTALLER_URL" >&2
    echo "Nothing was installed. Use only an official Deriv/MetaQuotes installer." >&2
    return 1
  fi
  if ! head -c 2 "$INSTALLER" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
    echo "ERROR: the downloaded file is not a Windows executable (no MZ header)." >&2
    echo "URL: $INSTALLER_URL" >&2
    return 1
  fi
  echo "OK: installer $INSTALLER ($size bytes, $(file -b "$INSTALLER" 2>/dev/null || echo PE))"
  return 0
}

[ -s "$INSTALLER" ] && head -c 2 "$INSTALLER" | od -An -c | grep -q 'M   Z' || download_installer || exit 1

# An X server is needed even with /auto: the installer draws a window.
DISPLAY_USE="${DISPLAY:-:1}"
XVFB_PID=""
if ! command -v xdpyinfo >/dev/null 2>&1 || ! xdpyinfo -display "$DISPLAY_USE" >/dev/null 2>&1; then
  DISPLAY_USE=":9"
  if command -v Xvfb >/dev/null 2>&1; then
    Xvfb "$DISPLAY_USE" -screen 0 1600x900x24 > "$ROOT/.data/logs/xvfb.log" 2>&1 &
    XVFB_PID=$!
    sleep 2
  else
    echo "ERROR: no X server on $DISPLAY and Xvfb is missing; the installer cannot run." >&2
    exit 1
  fi
fi
cleanup() { [ -n "$XVFB_PID" ] && kill "$XVFB_PID" >/dev/null 2>&1 || true; }
trap cleanup EXIT

export WINEDLLOVERRIDES="mscoree,mshtml="
echo "Installing Deriv MT5 into C:\\Program Files\\Deriv MT5 (silent, /auto)"
echo "Windows path: C:\\Program Files\\Deriv MT5"

WINE_BIN="$(wine_launch_bin)"
DISPLAY="$DISPLAY_USE" "$WINE_BIN" "$INSTALLER" /auto /path:"C:\\Program Files\\Deriv MT5" > "$INSTALL_LOG" 2>&1 &
INSTALLER_PID=$!

# /auto needs no click; press Return only as a fallback. Stop when the
# terminal exists and stops growing.
LAST=0
for _ in $(seq 1 150); do
  if [ -f "$TERMINAL" ]; then
    SIZE="$(stat -c%s "$TERMINAL" 2>/dev/null || echo 0)"
    [ "$SIZE" -gt 0 ] && [ "$SIZE" = "$LAST" ] && break
    LAST="$SIZE"
  fi
  DISPLAY="$DISPLAY_USE" xdotool key --clearmodifiers Return >/dev/null 2>&1 || true
  kill -0 "$INSTALLER_PID" 2>/dev/null || { [ -f "$TERMINAL" ] && break; }
  sleep 2
done
for _ in $(seq 1 15); do [ -f "$TERMINAL" ] && break; sleep 2; done
kill "$INSTALLER_PID" >/dev/null 2>&1 || true
wait "$INSTALLER_PID" 2>/dev/null || true

if [ ! -f "$TERMINAL" ]; then
  # The installer may ignore /path on some builds. Accept any terminal that
  # really carries the Deriv server list, and say where it landed.
  if OTHER="$(mt5_terminal_dir 2>/dev/null)" && mt5_servers_has_deriv "$OTHER"; then
    echo "NOTE: the installer ignored /path; the Deriv terminal is at $OTHER"
    echo "OK: servers.dat contains Deriv servers"
    strings -e l "$OTHER/config/servers.dat" 2>/dev/null | grep -iE '^Deriv' | sort -u | sed 's/^/    /'
    echo "PASS: Deriv MT5 installed with the Deriv server list."
    exit 0
  fi
  echo "ERROR: Deriv MT5 did not install. The installer output is in $INSTALL_LOG" >&2
  tail -n 20 "$INSTALL_LOG" >&2 || true
  exit 1
fi
echo "OK: terminal installed: $TERMINAL"

# The whole point of the branded build: real Deriv servers in servers.dat.
if ! mt5_servers_has_deriv "$DEST_DIR"; then
  echo "ERROR: the installed terminal has no Deriv server in config/servers.dat." >&2
  echo "Without it MT5 ignores the server and never logs in." >&2
  echo "servers.dat: $DEST_DIR/config/servers.dat" >&2
  exit 1
fi
echo "OK: servers.dat contains Deriv servers:"
strings -e l "$DEST_DIR/config/servers.dat" 2>/dev/null | grep -iE '^Deriv' | sort -u | sed 's/^/    /'
echo "PASS: Deriv MT5 installed with the Deriv server list."
