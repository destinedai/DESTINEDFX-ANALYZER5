#!/usr/bin/env bash
# Install one official broker-branded MetaTrader 5 terminal, so that terminal
# knows that broker's servers.
#   ./scripts/lightning/setup_broker_mt5.sh FBS|EXNESS|HFM|DERIV
#
# Why: MT5 connects only to servers in its own config/servers.dat. The generic
# terminal has none, so the login is ignored and the log stays empty. Only the
# branded installer ships the broker's server list.
#
# Every installer URL below is the Windows button of that broker's own
# download page (see mt5_brokers.sh). No URL is guessed. Each download is
# checked: bigger than 1 MB, starts with MZ, not an HTML page.
#
# The old "C:\Program Files\MetaTrader 5" install is never touched.
# Each broker gets its own folder: "C:\Program Files\<BROKER> MT5".
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
BROKER_REQUESTED="${1:-${MT5_BROKER:-DERIV}}"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"

BROKER="$(mt5_broker_norm "$BROKER_REQUESTED" || true)"
if [ -z "$BROKER" ]; then
  echo "ERROR: unknown broker '$BROKER_REQUESTED'. Use one of: $(mt5_broker_list | tr '\n' ' ')" >&2
  exit 2
fi

INSTALLER_URL="${MT5_INSTALLER_URL:-$(mt5_broker_installer_url "$BROKER")}"
DEST_DIR="$(mt5_broker_dir "$BROKER")"
TERMINAL="$DEST_DIR/terminal64.exe"
DOWNLOADS="$ROOT/.data/downloads"
INSTALL_LOG="$ROOT/.data/logs/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log"
mkdir -p "$DOWNLOADS" "$ROOT/.data/logs"

if [ -f "$TERMINAL" ] && mt5_broker_has_servers "$BROKER"; then
  echo "OK: $BROKER MT5 already installed: $TERMINAL"
  echo "OK: servers.dat has $BROKER servers: $(mt5_broker_server_labels "$BROKER" | head -3 | tr '\n' ' ')"
  exit 0
fi

if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is not usable: $(wine_prefix_problem "$WINEPREFIX")" >&2
  echo "Run ./drive.sh first; it repairs the prefix and then installs MT5." >&2
  exit 1
fi

INSTALLER="$DOWNLOADS/$(basename "${INSTALLER_URL%%\?*}")"
case "$INSTALLER" in *.exe) ;; *) INSTALLER="$DOWNLOADS/broker5setup.exe" ;; esac

download_installer() {
  local code size
  rm -f "$INSTALLER"
  echo "Downloading the official $BROKER MT5 installer"
  code="$(curl -fL --retry 3 --max-time 600 -o "$INSTALLER" -w '%{http_code}' "$INSTALLER_URL" 2>>"$INSTALL_LOG")" || true
  size="$(stat -c%s "$INSTALLER" 2>/dev/null || echo 0)"
  if [ "$size" -lt 1000000 ]; then
    echo "ERROR: the $BROKER installer download failed (HTTP ${code:-?}, $size bytes)." >&2
    echo "URL: $INSTALLER_URL" >&2
    echo "Nothing was installed. Do not use a guessed link." >&2
    return 1
  fi
  if ! head -c 2 "$INSTALLER" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
    echo "ERROR: the downloaded $BROKER file is not a Windows executable (no MZ header)." >&2
    echo "URL: $INSTALLER_URL" >&2
    return 1
  fi
  echo "OK: installer $INSTALLER ($size bytes, $(file -b "$INSTALLER" 2>/dev/null || echo PE))"
  return 0
}

[ -s "$INSTALLER" ] && head -c 2 "$INSTALLER" | od -An -c | grep -q 'M   Z' || download_installer || exit 1

# The installer needs a display even with /auto.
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
WIN_DIR_NAME="$(mt5_broker_dir_name "$BROKER")"
echo "Installing $BROKER MT5 into C:\\Program Files\\$WIN_DIR_NAME (silent, /auto)"

WINE_BIN="$(wine_launch_bin)"
DISPLAY="$DISPLAY_USE" "$WINE_BIN" "$INSTALLER" /auto /path:"C:\\Program Files\\$WIN_DIR_NAME" > "$INSTALL_LOG" 2>&1 &
INSTALLER_PID=$!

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
  echo "ERROR: $BROKER MT5 did not install into $DEST_DIR." >&2
  echo "Installer output: $INSTALL_LOG" >&2
  tail -n 20 "$INSTALL_LOG" >&2 || true
  exit 1
fi
echo "OK: terminal installed: $TERMINAL"

# The point of the branded build: real servers of this broker in servers.dat.
if ! mt5_broker_has_servers "$BROKER"; then
  echo "ERROR: $BROKER terminal has no $BROKER server in config/servers.dat." >&2
  echo "Without it MT5 ignores the server and never logs in." >&2
  echo "servers.dat: $DEST_DIR/config/servers.dat" >&2
  exit 1
fi
echo "OK: servers.dat has $BROKER servers:"
mt5_broker_server_labels "$BROKER" | head -10 | sed 's/^/    /'
echo "PASS: $BROKER MT5 installed with its own server list."
