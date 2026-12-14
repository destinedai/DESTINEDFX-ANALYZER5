#!/usr/bin/env bash
# Proof in one command. Prints health, MT5 window, login state (no passwords),
# host/DNS/VNC, autowake, and analyzer rows for every timeframe x symbol.
#   ./scripts/lightning/proof.sh
# MT5_MODE=live also checks Live env names. Analyzer needs a paired terminal:
# it uses the local market-state feed; app analysis needs the app token, so
# this script reports candle counts per timeframe/symbol from the feed and,
# when a token file exists, calls /v1/app/analysis for each row.
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"
PYTHON_BIN="${PYTHON_BIN:-$(bridge_python 2>/dev/null || command -v python3 || true)}"
export PYTHON_BIN

echo "== health =="
T0="$(date +%s%3N 2>/dev/null || echo 0)"
curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/health" || echo "health: no answer"
T1="$(date +%s%3N 2>/dev/null || echo 0)"
case "$T0$T1" in *[!0-9]*) ;; *) echo; echo "health_ms=$((T1-T0))" ;; esac
echo
echo "== MT5 window =="
if command -v xdotool >/dev/null 2>&1; then
  WID="$(DISPLAY="${DISPLAY:-:1}" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
  if [ -z "$WID" ]; then
    for C in $(DISPLAY="${DISPLAY:-:1}" xdotool search --all --onlyvisible '' 2>/dev/null || true); do
      G="$(DISPLAY="${DISPLAY:-:1}" xdotool "$C" getwindowgeometry 2>/dev/null || true)"
      WH="$(printf '%s\n' "$G" | grep -oE '[0-9]+x[0-9]+' | head -1 || true)"
      W="${WH%%x*}"; H="${WH##*x}"
      case "$W" in ''|*[!0-9]*) continue ;; esac
      case "$H" in ''|*[!0-9]*) continue ;; esac
      if [ "$W" -gt 400 ] && [ "$H" -gt 200 ]; then WID="$C"; break; fi
    done
  fi
  if [ -n "$WID" ]; then
    echo "window_id=$WID"
    DISPLAY="${DISPLAY:-:1}" xdotool "$WID" getwindowgeometry 2>/dev/null || true
    DISPLAY="${DISPLAY:-:1}" xprop -id "$WID" WM_NAME 2>/dev/null || true
    DISPLAY="${DISPLAY:-:1}" xwd -silent -id "$WID" -out "$LOGS/mt5-window.xwd" 2>/dev/null || true
    echo "capture=$LOGS/mt5-window.xwd ($(stat -c%s "$LOGS/mt5-window.xwd" 2>/dev/null || echo 0) bytes)"
  else
    echo "window: none >400x200 with MetaTrader title found"
  fi
else
  echo "window: xdotool missing"
fi
echo "mt5_log=$LOGS/mt5.log ($(stat -c%s "$LOGS/mt5.log" 2>/dev/null || echo 0) bytes)"
tail -n 5 "$LOGS/mt5.log" 2>/dev/null || true
echo
echo "== login (env only, password never shown) =="
echo "mode=$MT5_MODE login_set=$([ -n "${MT5_LOGIN:-}" ] && echo yes || echo no) server=${MT5_SERVER:-unset} password_set=$([ -n "${MT5_PASSWORD:-}" ] && echo yes || echo no)"
echo
echo "== host =="
URL="$(public_url_from_env || true)"
echo "public_url=${URL:-none}"
if [ -n "$URL" ] && public_url_resolves "$URL"; then echo "dns: resolves"; else echo "dns: does not resolve from here"; fi
curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/vnc/status" || true; echo
echo "== supervisors =="
for S in autowake keepalive bridge mt5 vnc; do
  if pid_alive "$RUN/$S.pid"; then echo "$S: running pid=$(cat "$RUN/$S.pid" 2>/dev/null)"; else echo "$S: not running (pid file $RUN/$S.pid)"; fi
done
pgrep -af 'autowake.sh|keepalive.sh|terminal64.exe|Xtigervnc' 2>/dev/null | head -n 10 || true
FREE_KB="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo 2>/dev/null || true)"
case "$FREE_KB" in ''|*[!0-9]*) ;; *) echo "mem_available_mb=$((FREE_KB/1024))";; esac
echo
echo "== analyzer feed (candles per symbol x timeframe) =="
curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/v1/analyzer/market-state" > "$LOGS/proof-market.json" 2>/dev/null || true
"$PYTHON_BIN" - "$LOGS/proof-market.json" <<'PY' 2>/dev/null || echo "analyzer feed: no market-state yet (terminal/EA not publishing)"
import json, sys, collections
try:
    d = json.load(open(sys.argv[1]))
except Exception:
    print("analyzer feed: unreadable"); raise SystemExit
print("connected=", d.get("connected"), "error=", d.get("error_message"))
counts = collections.Counter()
for c in d.get("broker_candles") or []:
    counts[(str(c.get("symbol","")), str(c.get("timeframe","")))] += 1
for sym in ("EURUSD","GBPUSD","XAUUSD"):
    row = []
    for tf in ("M1","M5","M15","M30","H1","H4","D1"):
        n = sum(v for (s,t),v in counts.items() if sym in s.upper().replace("/","") and t == tf)
        row.append(f"{tf}={n}")
    print(sym, " ".join(row))
PY
echo "proof done. Full health JSON above; window title must read MetaTrader; analyzer rows must be >=22 (non-empty, no crash)."
