#!/usr/bin/env bash
# One-command FBS repair: compile the Analyzer EA in every FBS terminal folder,
# restart FBS LIVE, start FBS DEMO when it has its own folder, then verify both
# feeds. It never places a trade and never touches Exness.
#   ./scripts/lightning/fix_fbs_all.sh
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export MT5_SCAN_ONLY=1
export MT5_KEEP_OTHER_BROKERS=1
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"

echo "Commit: $(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
echo "WINEPREFIX=$WINEPREFIX"
echo "MT5_SCAN_ONLY=$MT5_SCAN_ONLY"

discover_fbs_dirs() {
  {
    mt5_installed_dirs
    [ -n "${FBS_LIVE_TERMINAL_DIR:-}" ] && printf '%s\n' "$FBS_LIVE_TERMINAL_DIR"
    [ -n "${FBS_DEMO_TERMINAL_DIR:-}" ] && printf '%s\n' "$FBS_DEMO_TERMINAL_DIR"
  } | while IFS= read -r dir; do
      [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ] || continue
      case "$(basename "$dir" | tr 'A-Z' 'a-z')" in *fbs*) printf '%s\n' "$dir" ;; esac
    done | awk '!seen[$0]++'
}

mapfile -t FBS_DIRS < <(discover_fbs_dirs)
if [ "${#FBS_DIRS[@]}" -eq 0 ]; then
  echo "FBS FIX: FAIL - no FBS terminal64.exe found under $WINEPREFIX/drive_c." >&2
  exit 1
fi
echo "FBS terminal folders:"
printf '  %s\n' "${FBS_DIRS[@]}"

LIVE_DIR=""
DEMO_DIR=""
for dir in "${FBS_DIRS[@]}"; do
  base="$(basename "$dir" | tr 'A-Z' 'a-z')"
  case "$base" in
    *demo*) [ -n "$DEMO_DIR" ] || DEMO_DIR="$dir" ;;
    *live*|*real*) [ -n "$LIVE_DIR" ] || LIVE_DIR="$dir" ;;
  esac
done
[ -n "$LIVE_DIR" ] || LIVE_DIR="${FBS_DIRS[0]}"
if [ -z "$DEMO_DIR" ]; then
  if [ "${#FBS_DIRS[@]}" -ge 2 ]; then DEMO_DIR="${FBS_DIRS[1]}"; else DEMO_DIR="$LIVE_DIR"; fi
fi
echo "LIVE_DIR=$LIVE_DIR"
echo "DEMO_DIR=$DEMO_DIR"

compile_dir() {
  local dir="$1" label="$2"
  MT5_EA_FORCE_COMPILE=1 MT5_SCAN_ONLY=1 \
    "$ROOT/scripts/lightning/ensure_analyzer_ea.sh" --broker FBS --terminal-dir "$dir" --label "$label"
}
compile_dir "$LIVE_DIR" "FBS-LIVE" || { echo "FBS FIX: FAIL - LIVE EA compile failed. Nothing was restarted." >&2; exit 1; }
if [ "$DEMO_DIR" != "$LIVE_DIR" ]; then
  compile_dir "$DEMO_DIR" "FBS-DEMO" || { echo "FBS FIX: FAIL - DEMO EA compile failed. Nothing was restarted." >&2; exit 1; }
else
  echo "ANALYZER EA: FBS-DEMO shares $LIVE_DIR; the compiled FBS-LIVE .ex5 is the same binary."
fi

echo
echo "Restarting FBS LIVE only; other broker terminals stay untouched."
START_MT5=0 MT5_SCAN_ONLY=1 MT5_KEEP_OTHER_BROKERS=1 MT5_TERMINAL_DIR="$LIVE_DIR" \
  bash "$ROOT/fixes/apply.sh" --broker FBS --mode LIVE 2>&1 | tee "$LOGS/fbs-live-restart.log"
LIVE_RC=$?
if [ "$LIVE_RC" -ne 0 ]; then
  echo "FBS FIX: WARNING - LIVE restart returned $LIVE_RC; verification will show the truth." >&2
fi

if [ "$DEMO_DIR" != "$LIVE_DIR" ]; then
  echo
  echo "Starting FBS DEMO in its own terminal folder."
  MT5_SCAN_ONLY=1 MT5_KEEP_OTHER_BROKERS=1 MT5_TERMINAL_DIR="$DEMO_DIR" \
    "$ROOT/scripts/lightning/mt5_login.sh" --broker FBS --mode DEMO 2>&1 | tee "$LOGS/fbs-demo-restart.log"
  DEMO_RC=$?
  if [ "$DEMO_RC" -ne 0 ]; then
    echo "FBS FIX: WARNING - DEMO start returned $DEMO_RC; verification will show the truth." >&2
  fi
else
  echo
  echo "NOTE: only one FBS terminal folder exists. LIVE and DEMO cannot run at the same time"
  echo "      in one terminal folder; this run can prove LIVE but NOT DEMO."
  echo "      Add a separate FBS DEMO terminal folder to prove both."
fi

echo
echo "Waiting 30s for the EA feed..."
sleep 30
"$ROOT/scripts/lightning/verify_analyzer.sh" --live-dir "$LIVE_DIR" --demo-dir "$DEMO_DIR" 2>&1 | tee "$LOGS/fbs-verify.log"
VERIFY_RC=$?
echo
if [ "$VERIFY_RC" -eq 0 ]; then
  echo "FBS FIX: DONE - LIVE and DEMO feed checks passed."
else
  echo "FBS FIX: NOT DONE - see $LOGS/fbs-verify.log. No trade was opened."
fi
exit "$VERIFY_RC"
