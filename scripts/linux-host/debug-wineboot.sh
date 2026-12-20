#!/usr/bin/env bash
# Reproduce the `wineboot -u` hang on a COPY of the prefix (the real one is not touched), 60 s per
# run: A = overrides empty (what the installer did), B = Mono/Gecko disabled. While a run is still
# alive at 50 s, record its windows and processes. Logs: ~/wineboot-debug-<stamp>/
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/wine-bin.sh"
resolve_wine_bin >/dev/null || { echo "BLOCKED: no Wine binary." >&2; exit 3; }
SRC="${WINEPREFIX:-$HOME/.mt5}"
[[ -d "$SRC" ]] || { echo "BLOCKED: no prefix at $SRC" >&2; exit 3; }
OUT="$HOME/wineboot-debug-$(date -u +%Y%m%dT%H%M%SZ)"; mkdir -p "$OUT"
echo "Wine: $WINE_BIN ($("$WINE_BIN" --version))  Logs: $OUT"
echo "Wine processes already running (pid prefix name):"
for pid in $(pgrep -u "$(id -u)" -f 'wineserver|\.exe'); do
  echo "  $pid $(tr '\0' '\n' </proc/$pid/environ 2>/dev/null | sed -n 's/^WINEPREFIX=//p') $(ps -o comm= -p $pid)"
done
for run in A B; do
  overrides=''; [[ $run == B ]] && overrides='mscoree,mshtml='
  P="$OUT/prefix-$run"; cp -a "$SRC" "$P"
  WINEPREFIX="$P" WINEDLLOVERRIDES="$overrides" WINEDEBUG='fixme-all,+timestamp,+appwizcpl' \
    LOG="$OUT/$run.log" xvfb-run -a bash -c '
      timeout --kill-after=10 60 "$WINE_BIN" wineboot -u >"$LOG" 2>&1 & w=$!
      for _ in $(seq 50); do kill -0 $w 2>/dev/null || break; sleep 1; done
      if kill -0 $w 2>/dev/null; then
        { echo "--- windows at 50s"; command -v xwininfo >/dev/null && xwininfo -root -tree | grep "\"" || echo "(xwininfo missing)"
          echo "--- processes at 50s"; ps -eo pid,ppid,stat,time,args | grep -Ei "wine|\.exe" | grep -v grep; } >"$LOG.state" 2>&1
      fi
      wait $w'
  rc=$?
  WINEPREFIX="$P" timeout 20 "$(dirname "$WINE_BIN")/wineserver" -k >/dev/null 2>&1
  echo; echo "=== RUN $run (WINEDLLOVERRIDES='$overrides'): exit $rc $([[ $rc == 124 || $rc == 137 ]] && echo HUNG)"
  tail -n 15 "$OUT/$run.log"; cat "$OUT/$run.log.state" 2>/dev/null
done
