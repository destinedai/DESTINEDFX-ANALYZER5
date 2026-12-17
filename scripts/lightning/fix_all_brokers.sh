#!/usr/bin/env bash
# One-command proof run for every saved MT5 broker account.
# It restarts the Bridge, compiles the Analyzer EA, logs in each DEMO/LIVE
# profile that has a secret file, and prints a proof table.
# It never deletes .data/bridge.sqlite3, .data/secrets or the Wine prefix.
#   ./scripts/lightning/fix_all_brokers.sh
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export MT5_KEEP_OTHER_BROKERS=1
export MT5_SCAN_ONLY=1
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"
PYTHON_BIN="$(bridge_python 2>/dev/null || command -v python3 || true)"

BROKERS=(FBS EXNESS HFM DERIV XS)
ROWS=()
FINAL_BROKER=""
FINAL_MODE=""

say() { printf '%s\n' "$*"; }
row() { ROWS+=("$1|$2|$3|$4|$5"); }

echo "Commit: $(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
echo "WINEPREFIX=$WINEPREFIX"
echo "DATA=$DATA"
echo "Scan only: yes (login + feed proof; no order is sent by this script)"

# 1. Stop only the old Bridge on port 8000, by exact PID.
old_pid="$(bridge_pid_on_port 2>/dev/null || true)"
if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
  say "Stopping old Bridge PID $old_pid on port $BRIDGE_PORT"
  kill "$old_pid" 2>/dev/null || true
  for _ in $(seq 1 20); do kill -0 "$old_pid" 2>/dev/null || break; sleep 0.5; done
  kill -9 "$old_pid" 2>/dev/null || true
fi
rm -f "$DATA/run/bridge.pid" "$DATA/run/app-start-mt5.pid" "$DATA/run/mt5.pid" 2>/dev/null || true
# A stale started marker made the old helper think MT5 was already up.
rm -f "$DATA/runtime/mt5.started" 2>/dev/null || true

# 2. Stop old terminal64.exe processes inside this Wine prefix only.
for _pid in $(pgrep -f 'terminal64\.exe' 2>/dev/null || true); do
  _cmd="$(tr '\0' ' ' < "/proc/$_pid/cmdline" 2>/dev/null || true)"
  case "$_cmd" in *"$WINEPREFIX"*) kill "$_pid" 2>/dev/null || true ;; esac
done
sleep 2

if [ -n "$(bridge_pid_on_port 2>/dev/null || true)" ]; then
  say "FAIL: port $BRIDGE_PORT is still busy. Run: ss -tlnp | grep :$BRIDGE_PORT"
  exit 1
fi

# 3. Start the current Bridge from this checkout. Keys and DB are reused.
mkdir -p "$LOGS"
nohup "$ROOT/start_bridge_lightning.sh" > "$LOGS/bridge-all-brokers.log" 2>&1 &
bridge_boot_pid=$!
say "Bridge boot PID=$bridge_boot_pid log=$LOGS/bridge-all-brokers.log"
for _ in $(seq 1 60); do bridge_ok && break; sleep 1; done
if ! bridge_ok; then
  say "FAIL: Bridge health did not become ok. Last log lines:"
  tail -n 30 "$LOGS/bridge-all-brokers.log" 2>/dev/null || true
  exit 1
fi
say "Bridge health: OK"

broker_dir() {
  local broker="$1"
  mt5_broker_installed_dir "$broker" 2>/dev/null || true
}

feed_path() { printf '%s/MQL5/Files/destinedfx_analyzer_feed.json\n' "$1"; }

wait_feed() {
  local dir="$1" mode="$2" login="$3" server="$4" deadline=$((SECONDS + 150))
  local feed out
  feed="$(feed_path "$dir")"
  while [ "$SECONDS" -lt "$deadline" ]; do
    if [ -s "$feed" ]; then
      out="$("$PYTHON_BIN" - "$feed" "$mode" "$login" "$server" "${MT5_MAX_FEED_AGE_SECONDS:-120}" <<'PY'
import json, os, sys, time
path, mode, login, server, max_age = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], int(sys.argv[5])
try:
    data = json.load(open(path, encoding="utf-8"))
except Exception:
    print("unreadable")
    raise SystemExit(1)
actual_login = str(data.get("account_login") or "")
actual_server = str(data.get("account_server") or "")
actual_mode = str(data.get("account_mode") or "").upper()
quotes = len(data.get("broker_quotes") or [])
candles = len(data.get("broker_candles") or [])
age = max(0, int(time.time() - os.stat(path).st_mtime))
ok = (data.get("terminal_connected") is True and actual_login == login and
      actual_server.lower() == server.lower() and actual_mode == mode.upper() and
      quotes > 0 and candles > 0 and age <= max_age and actual_login != "202933884")
print("login=%s server=%s mode=%s quotes=%d candles=%d age=%ds ok=%s" % (
    actual_login or "-", actual_server or "-", actual_mode or "-", quotes, candles, age, "YES" if ok else "NO"))
raise SystemExit(0 if ok else 1)
PY
)"
      [ $? -eq 0 ] && { printf '%s\n' "$out"; return 0; }
    fi
    sleep 3
  done
  printf 'timeout feed=%s\n' "$feed"
  return 1
}

# 4. Compile once per terminal folder, then prove each saved profile.
declare -A COMPILED=()
for broker in "${BROKERS[@]}"; do
  dir="$(broker_dir "$broker")"
  if [ -z "$dir" ] || [ ! -f "$dir/terminal64.exe" ]; then
    for mode in DEMO LIVE; do row "$broker" "$mode" "NO_TERMINAL" "-" "-"; done
    continue
  fi
  if [ -z "${COMPILED[$dir]:-}" ]; then
    say
    say "Compiling Analyzer EA: $broker -> $dir"
    if MT5_EA_FORCE_COMPILE=1 MT5_SCAN_ONLY=1 \
        "$ROOT/scripts/lightning/ensure_analyzer_ea.sh" --broker "$broker" --terminal-dir "$dir" --label "$broker" \
        > "$LOGS/ea-compile-${broker}.log" 2>&1; then
      COMPILED[$dir]=ok
    else
      say "EA compile FAILED for $broker. Log: $LOGS/ea-compile-${broker}.log"
      COMPILED[$dir]=fail
    fi
  fi

  for mode in DEMO LIVE; do
    secret="$(mt5_secret_file_for "$broker" "$mode" 2>/dev/null || true)"
    if [ -z "$secret" ]; then
      row "$broker" "$mode" "NO_SECRET" "-" "-"
      continue
    fi
    login="$(mt5_secret_value_any "$secret" LOGIN MT5_LOGIN ACCOUNT USER 2>/dev/null || true)"
    server="$(mt5_secret_value_any "$secret" SERVER MT5_SERVER 2>/dev/null || true)"
    say
    say "== $broker $mode =="
    say "secret=$(basename "$secret") login=$login server=$server"
    if [ "${COMPILED[$dir]:-}" != "ok" ]; then
      row "$broker" "$mode" "EA_COMPILE_FAIL" "$login" "$server"
      continue
    fi
    log="$LOGS/login-${broker}-${mode}.log"
    MT5_SCAN_ONLY=1 MT5_KEEP_OTHER_BROKERS=1 MT5_TERMINAL_DIR="$dir" MT5_RESTART=1 \
      timeout 240 "$ROOT/scripts/lightning/mt5_login.sh" --broker "$broker" --mode "$mode" > "$log" 2>&1
    login_rc=$?
    proof="$(wait_feed "$dir" "$mode" "$login" "$server" || true)"
    if [ "$login_rc" -eq 0 ] && printf '%s' "$proof" | grep -q 'ok=YES'; then
      row "$broker" "$mode" "PASS" "$login" "$proof"
      say "PASS $proof"
      if [ -z "$FINAL_BROKER" ] || { [ "$broker" = "FBS" ] && [ "$mode" = "LIVE" ]; }; then
        FINAL_BROKER="$broker"
        FINAL_MODE="$mode"
      fi
    else
      reason="LOGIN_FAIL"
      grep -q 'MT5 LOGGED IN' "$log" 2>/dev/null && reason="FEED_STALE"
      row "$broker" "$mode" "$reason" "$login" "$proof"
      say "FAIL $reason $proof"
      say "log=$log"
    fi
  done
done

# 5. Start the supervisors and Render registration for the first proven profile.
#    drive.sh is the official Lightning launcher; it prints the READY line.
if [ -n "$FINAL_BROKER" ]; then
  echo
  echo "Starting supervisors for $FINAL_BROKER $FINAL_MODE ..."
  "$ROOT/drive.sh" --broker "$FINAL_BROKER" --mode "$FINAL_MODE" > "$LOGS/drive-final.log" 2>&1
  drive_rc=$?
  echo "drive_rc=$drive_rc log=$LOGS/drive-final.log"
  grep -m1 '^MT5 LOGGED IN' "$LOGS/login-${FINAL_BROKER}-${FINAL_MODE}.log" 2>/dev/null || true
  grep -m1 '^READY' "$LOGS/drive-final.log" 2>/dev/null || true
fi
if [ -s "$LOGS/registrar.log" ] && grep -q 'register_lightning 200' "$LOGS/registrar.log"; then
  echo "RENDER_DISCOVERY=ONLINE"
else
  echo "RENDER_DISCOVERY=NOT ONLINE (set LIGHTNING_REGISTRATION_SECRET in .env, then rerun drive.sh)"
fi

# 6. Proof table.
echo
echo "================ BROKER PROOF TABLE ================"
printf '%-8s %-5s %-16s %-12s %s\n' BROKER MODE RESULT LOGIN EVIDENCE
for line in "${ROWS[@]}"; do
  IFS='|' read -r b m r l e <<< "$line"
  printf '%-8s %-5s %-16s %-12s %s\n' "$b" "$m" "$r" "$l" "$e"
done
echo "===================================================="
echo "No trade was opened. LIVE stays scan-only in this proof run."
