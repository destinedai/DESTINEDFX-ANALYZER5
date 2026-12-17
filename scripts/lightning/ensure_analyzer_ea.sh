#!/usr/bin/env bash
# Install and compile the read-only Analyzer market-feed EA in this broker's
# portable MT5 terminal. It never touches login files, broker credentials,
# the Bridge database, Render secrets, or the DEMO/LIVE mode.
#   ./scripts/lightning/ensure_analyzer_ea.sh --broker EXNESS
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"

BROKER_ARG=""
while [ $# -gt 0 ]; do
  case "$1" in
    --broker) BROKER_ARG="${2:-}"; shift 2 ;;
    --broker=*) BROKER_ARG="${1#--broker=}"; shift ;;
    -h|--help) sed -n '2,7p' "$0"; exit 0 ;;
    *) echo "ERROR: unknown option $1" >&2; exit 2 ;;
  esac
done

BROKER="$(mt5_broker_norm "${BROKER_ARG:-${MT5_BROKER:-DERIV}}" || true)"
[ -n "$BROKER" ] || { echo "ERROR: unknown broker '${BROKER_ARG:-${MT5_BROKER:-DERIV}}'." >&2; exit 2; }
TERMINAL_DIR="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
if [ -z "$TERMINAL_DIR" ] || [ ! -f "$TERMINAL_DIR/terminal64.exe" ]; then
  echo "ANALYZER EA: SKIP [$BROKER] - terminal64.exe is not installed." >&2
  exit 1
fi

SOURCE="$ROOT/mt5-ea/AnalyzerMarketFeedEA.mq5"
EXPERTS="$TERMINAL_DIR/MQL5/Experts"
FILES="$TERMINAL_DIR/MQL5/Files"
BINARY="$EXPERTS/AnalyzerMarketFeedEA.ex5"
COMPILE_LOG="$LOGS/analyzer-ea-compile.log"
mkdir -p "$EXPERTS" "$FILES"
install -m 600 "$SOURCE" "$EXPERTS/AnalyzerMarketFeedEA.mq5"

if [ -s "$BINARY" ] && [ "$BINARY" -nt "$SOURCE" ] && [ "${MT5_EA_FORCE_COMPILE:-0}" != "1" ]; then
  echo "ANALYZER EA: installed [$BROKER] $EXPERTS/AnalyzerMarketFeedEA.mq5"
  echo "ANALYZER EA: binary current $BINARY"
  echo "ANALYZER EA: feed file $FILES/destinedfx_analyzer_feed.json"
  exit 0
fi

EDITOR="$(find "$TERMINAL_DIR" -maxdepth 1 -type f \( -iname 'metaeditor64.exe' -o -iname 'metaeditor.exe' \) 2>/dev/null | head -n 1 || true)"
if [ -z "$EDITOR" ]; then
  echo "ANALYZER EA: FAIL [$BROKER] MetaEditor is missing; cannot compile AnalyzerMarketFeedEA.ex5." >&2
  exit 1
fi
WINE_BIN="$(wine_owned_bin || true)"
if [ -z "$WINE_BIN" ]; then
  echo "ANALYZER EA: FAIL [$BROKER] no wine-staging binary owns this prefix." >&2
  exit 1
fi
win_path() {
  local p="$1"
  case "$p" in
    "$WINEPREFIX"/drive_c/*)
      printf 'C:\\%s' "$(printf '%s' "${p#"$WINEPREFIX"/drive_c/}" | tr '/' '\\')" ;;
    *)
      printf 'Z:%s' "$(printf '%s' "$p" | tr '/' '\\')" ;;
  esac
}
WIN_SRC="$(WINEPREFIX="$WINEPREFIX" "$WINE_BIN" winepath -w "$EXPERTS/AnalyzerMarketFeedEA.mq5" 2>/dev/null || true)"
WIN_LOG="$(WINEPREFIX="$WINEPREFIX" "$WINE_BIN" winepath -w "$COMPILE_LOG" 2>/dev/null || true)"
[ -n "$WIN_SRC" ] || WIN_SRC="$(win_path "$EXPERTS/AnalyzerMarketFeedEA.mq5")"
[ -n "$WIN_LOG" ] || WIN_LOG="$(win_path "$COMPILE_LOG")"

echo "ANALYZER EA: compiling [$BROKER] with $(basename "$EDITOR")"
: > "$COMPILE_LOG"
run_editor() {
  env WINEPREFIX="$WINEPREFIX" WINEDEBUG=-all "$WINE_BIN" "$EDITOR" "/compile:$WIN_SRC" "/log:$WIN_LOG" >> "$COMPILE_LOG" 2>&1
}
if [ -n "${DISPLAY:-}" ] && { ! command -v xdpyinfo >/dev/null 2>&1 || xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; }; then
  run_editor
  rc=$?
elif command -v xvfb-run >/dev/null 2>&1; then
  xvfb-run --auto-servernum --server-args='-screen 0 1280x800x24 -nolisten tcp' \
    env WINEPREFIX="$WINEPREFIX" WINEDEBUG=-all "$WINE_BIN" "$EDITOR" "/compile:$WIN_SRC" "/log:$WIN_LOG" >> "$COMPILE_LOG" 2>&1
  rc=$?
else
  run_editor
  rc=$?
fi
# MetaEditor on Wine often exits 1 after writing a valid EX5. The log and the
# binary are the proof; the exit code alone is not.
if [ ! -s "$BINARY" ] || ! grep -Eiq '0 errors|0 error\(s\)' "$COMPILE_LOG"; then
  echo "ANALYZER EA: FAIL [$BROKER] MetaEditor did not produce a verified AnalyzerMarketFeedEA.ex5." >&2
  tail -n 20 "$COMPILE_LOG" >&2 || true
  exit 1
fi
if [ "$rc" != "0" ]; then
  echo "ANALYZER EA: note [$BROKER] MetaEditor exit $rc, log reports 0 errors"
fi
echo "ANALYZER EA: compiled [$BROKER] $BINARY"
echo "ANALYZER EA: feed file $FILES/destinedfx_analyzer_feed.json"
