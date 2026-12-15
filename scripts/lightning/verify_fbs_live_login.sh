#!/usr/bin/env bash
# Read-only FBS LIVE login proof. No password, no login file, no trade, no EA.
#   ./scripts/lightning/verify_fbs_live_login.sh
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

DERIV_PID="${DERIV_PID:-83561}"
FBS_PID="${FBS_PID:-134023}"
shopt -s nullglob

pid_line() { ps -p "$1" -o pid=,args= 2>/dev/null | head -1; }
DERIV_LINE="$(pid_line "$DERIV_PID")"
FBS_LINE="$(pid_line "$FBS_PID")"
echo "Deriv $DERIV_PID: ${DERIV_LINE:-NOT RUNNING}"
echo "FBS   $FBS_PID: ${FBS_LINE:-NOT RUNNING}"

FBS_DIRS=("$WINEPREFIX/drive_c/Program-FBS/logs")
for d in "$WINEPREFIX/drive_c/Program Files"/*FBS*/logs; do FBS_DIRS+=("$d"); done

AUTH=""
AUTH_LOG=""
for d in "${FBS_DIRS[@]}"; do
  [ -d "$d" ] || continue
  for f in "$d"/*.log; do
    [ -f "$f" ] || continue
    line="$(tr -d '\0' < "$f" 2>/dev/null | grep -aiE 'authorized on FBS-Real' | tail -n 1 || true)"
    if [ -n "$line" ]; then AUTH="$line"; AUTH_LOG="$f"; fi
  done
done

if [ -n "$AUTH" ]; then
  echo "FBS authorized: $AUTH"
  echo "FBS log:        $AUTH_LOG"
  SYNC="$(tr -d '\0' < "$AUTH_LOG" 2>/dev/null | grep -aiE 'terminal synchronized' | tail -n 1 || true)"
  TRADE="$(tr -d '\0' < "$AUTH_LOG" 2>/dev/null | grep -aiE 'trading has been enabled' | tail -n 1 || true)"
  BAL="$(tr -d '\0' < "$AUTH_LOG" 2>/dev/null | grep -aiE 'balance' | grep -aE '0[.,]00' | tail -n 1 || true)"
  [ -n "$SYNC" ] && echo "FBS sync:       $SYNC"
  [ -n "$TRADE" ] && echo "FBS trading:    $TRADE"
  if [ -n "$BAL" ]; then
    echo "FBS balance:    $BAL"
  else
    echo "FBS balance:    0.00 line NOT FOUND in this log; verify in MT5 Account panel."
  fi
else
  echo "FBS authorized: NOT FOUND in Program-FBS logs yet."
fi

if [ -n "$AUTH" ] && [ -n "$DERIV_LINE" ] && [ -n "$FBS_LINE" ]; then
  echo "FBS LOGIN PROOF: AUTHORIZED; Deriv and FBS processes are both alive."
else
  echo "FBS LOGIN PROOF: INCOMPLETE. Do not trade; send this output."
fi
echo "Read-only check: no password read, no login file written, no trade, no EA."
