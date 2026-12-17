#!/usr/bin/env bash
# Install and compile the DestinedFX trading/scanning EA in this broker's
# portable MT5 terminal. It never touches login files, broker credentials,
# the Bridge database, Render secrets, or the DEMO/LIVE mode.
#   ./scripts/lightning/ensure_trader_ea.sh --broker FBS
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"

BROKER_ARG=""
TERMINAL_ARG=""
LABEL=""
while [ $# -gt 0 ]; do
  case "$1" in
    --broker) BROKER_ARG="${2:-}"; shift 2 ;;
    --broker=*) BROKER_ARG="${1#--broker=}"; shift ;;
    --terminal-dir) TERMINAL_ARG="${2:-}"; shift 2 ;;
    --terminal-dir=*) TERMINAL_ARG="${1#--terminal-dir=}"; shift ;;
    --label) LABEL="${2:-}"; shift 2 ;;
    --label=*) LABEL="${1#--label=}"; shift ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) echo "ERROR: unknown option $1" >&2; exit 2 ;;
  esac
done

BROKER="$(mt5_broker_norm "${BROKER_ARG:-${MT5_BROKER:-DERIV}}" || true)"
[ -n "$BROKER" ] || { echo "ERROR: unknown broker '${BROKER_ARG:-${MT5_BROKER:-DERIV}}'." >&2; exit 2; }
if [ -n "$TERMINAL_ARG" ]; then
  TERMINAL_DIR="$TERMINAL_ARG"
elif [ -n "${MT5_TERMINAL_DIR:-}" ]; then
  TERMINAL_DIR="$MT5_TERMINAL_DIR"
else
  TERMINAL_DIR="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
fi
LABEL="${LABEL:-$BROKER}"
if [ -z "$TERMINAL_DIR" ] || [ ! -f "$TERMINAL_DIR/terminal64.exe" ]; then
  echo "BOT EA: SKIP [$LABEL] - terminal64.exe is not installed." >&2
  exit 1
fi

SOURCE="$ROOT/mt5-ea/DestinedFXTraderEA.mq5"
EXPERTS="$TERMINAL_DIR/MQL5/Experts"
FILES="$TERMINAL_DIR/MQL5/Files"
BINARY="$EXPERTS/DestinedFXTraderEA.ex5"
SAFE_LABEL="$(printf '%s' "$LABEL" | tr -c 'A-Za-z0-9._-' '_')"
COMPILE_LOG="$LOGS/trader-ea-compile-${SAFE_LABEL}.log"
mkdir -p "$EXPERTS" "$FILES"
install -m 600 "$SOURCE" "$EXPERTS/DestinedFXTraderEA.mq5"

if [ -s "$BINARY" ] && [ "$BINARY" -nt "$SOURCE" ] && [ "${MT5_EA_FORCE_COMPILE:-0}" != "1" ]; then
  echo "BOT EA: installed [$LABEL] $EXPERTS/DestinedFXTraderEA.mq5"
  echo "BOT EA: binary current $BINARY"
  exit 0
fi

EDITOR="$(find_metaeditor_exe "$TERMINAL_DIR" || true)"
if [ -z "$EDITOR" ]; then
  echo "BOT EA: FAIL [$LABEL] MetaEditor64.exe is missing; cannot compile DestinedFXTraderEA.ex5." >&2
  exit 1
fi
EDITOR_SIZE="$(stat -c%s "$EDITOR" 2>/dev/null || echo 0)"
echo "BOT EA: MetaEditor=$EDITOR size=$EDITOR_SIZE"
if [ "$EDITOR_SIZE" -lt 100000 ]; then
  echo "BOT EA: FAIL [$LABEL] MetaEditor64.exe is only ${EDITOR_SIZE} bytes; it is not a usable compiler." >&2
  exit 1
fi
WINE_BIN="$(wine_owned_bin || true)"
if [ -z "$WINE_BIN" ]; then
  echo "BOT EA: FAIL [$LABEL] no wine-staging binary owns this prefix." >&2
  exit 1
fi
echo "BOT EA: Wine=$WINE_BIN"
win_path() {
  local p="$1"
  case "$p" in
    "$WINEPREFIX"/drive_c/*)
      printf 'C:\\%s' "$(printf '%s' "${p#"$WINEPREFIX"/drive_c/}" | tr '/' '\\')" ;;
    *)
      printf 'Z:%s' "$(printf '%s' "$p" | tr '/' '\\')" ;;
  esac
}
WIN_SRC="$(WINEPREFIX="$WINEPREFIX" "$WINE_BIN" winepath -w "$EXPERTS/DestinedFXTraderEA.mq5" 2>/dev/null || true)"
WIN_LOG="$(WINEPREFIX="$WINEPREFIX" "$WINE_BIN" winepath -w "$COMPILE_LOG" 2>/dev/null || true)"
[ -n "$WIN_SRC" ] || WIN_SRC="$(win_path "$EXPERTS/DestinedFXTraderEA.mq5")"
[ -n "$WIN_LOG" ] || WIN_LOG="$(win_path "$COMPILE_LOG")"

echo "BOT EA: compiling [$LABEL] with $(basename "$EDITOR")"
: > "$COMPILE_LOG"
run_editor() {
  # Build the Windows command line in a .bat file. This avoids Wine splitting
  # "Program Files" in /compile: and runs MetaEditor from its own terminal
  # folder, where its portable MQL5 tree lives.
  local bat="$TERMINAL_DIR/__destinedfx_compile.bat"
  {
    printf '@echo off\r\n'
    printf 'cd /d "%%~dp0"\r\n'
    printf '"%s" /portable /compile:"MQL5\\Experts\\DestinedFXTraderEA.mq5" /log:"%s"\r\n' "$(basename "$EDITOR")" "$WIN_LOG"
    printf 'exit /b %%ERRORLEVEL%%\r\n'
  } > "$bat"
  ( cd "$TERMINAL_DIR" && timeout "${MT5_EA_COMPILE_TIMEOUT:-120}" env WINEPREFIX="$WINEPREFIX" WINEDEBUG=-all \
    "$WINE_BIN" cmd /c "$(basename "$bat")" ) >> "$COMPILE_LOG" 2>&1
  rm -f "$bat"
  if [ ! -s "$BINARY" ]; then
    ( cd "$TERMINAL_DIR" && timeout "${MT5_EA_COMPILE_TIMEOUT:-120}" env WINEPREFIX="$WINEPREFIX" WINEDEBUG=-all \
      "$WINE_BIN" "$EDITOR" /portable "/compile:\"$WIN_SRC\"" "/log:\"$WIN_LOG\"" ) >> "$COMPILE_LOG" 2>&1
  fi
}
if [ -n "${DISPLAY:-}" ] && { ! command -v xdpyinfo >/dev/null 2>&1 || xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; }; then
  run_editor
  rc=$?
elif command -v xvfb-run >/dev/null 2>&1; then
  ( cd "$TERMINAL_DIR" && xvfb-run --auto-servernum --server-args='-screen 0 1280x800x24 -nolisten tcp' \
    timeout "${MT5_EA_COMPILE_TIMEOUT:-120}" env WINEPREFIX="$WINEPREFIX" WINEDEBUG=-all \
    "$WINE_BIN" "$EDITOR" /portable "/compile:\"$WIN_SRC\"" "/log:\"$WIN_LOG\"" ) >> "$COMPILE_LOG" 2>&1
  rc=$?
else
  run_editor
  rc=$?
fi
# Wine can return from the launcher before MetaEditor finishes writing the
# EX5. Poll the real artifacts instead of checking once after two seconds.
refresh_log() {
  LOG_TEXT="$(tr -d '\0' < "$COMPILE_LOG" 2>/dev/null || true)"
}
compile_ready() {
  [ -s "$BINARY" ] || return 1
  printf '%s\n' "$LOG_TEXT" | grep -Fq 'DestinedFXTraderEA' || return 1
  printf '%s\n' "$LOG_TEXT" | grep -Eiq '0 errors|0 error\(s\)' || return 1
  return 0
}
LOG_TEXT=""
WAIT_SECONDS="${MT5_EA_COMPILE_WAIT_SECONDS:-120}"
i=0
while [ "$i" -lt "$WAIT_SECONDS" ]; do
  refresh_log
  compile_ready && break
  sleep 2
  i=$((i + 2))
done
refresh_log
if ! compile_ready; then
  echo "BOT EA: FAIL [$LABEL] MetaEditor did not produce a verified DestinedFXTraderEA.ex5." >&2
  echo "BOT EA: MetaEditor exit=$rc log=$COMPILE_LOG" >&2
  ls -l "$EDITOR" >&2 2>/dev/null || true
  echo "BOT EA: MetaEditor processes:" >&2
  pgrep -af 'MetaEditor64\.exe|metaeditor64\.exe' >&2 2>/dev/null || true
  printf '%s\n' "$LOG_TEXT" | tail -n 30 >&2
  exit 1
fi
if [ "$rc" != "0" ]; then
  echo "BOT EA: note [$BROKER] MetaEditor exit $rc, log reports 0 errors"
fi
echo "BOT EA: compiled [$LABEL] $BINARY"
