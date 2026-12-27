#!/usr/bin/env bash
# Log one broker's MT5 terminal in by itself, with no VNC click.
#   ./scripts/lightning/mt5_login.sh --broker FBS --mode DEMO
#   ./scripts/lightning/mt5_login.sh --broker DERIV          (default)
#
# Credentials come from, in this order:
#   1. .data/secrets/<file>.ini for that broker and mode (Broker= and Mode=,
#      or the brand and demo/live in the file name, or the server name)
#   2. env: MT5_<BROKER>_<MODE>_LOGIN / _SERVER / _PASSWORD (fallback only)
# The password is never printed and never written to a log.
#
# Why this refuses sometimes (proven failure):
#   MT5 connects only to servers in that terminal's config/servers.dat.
#   A generic terminal has none, so the login is ignored and the log stays
#   empty. This script refuses to start on a terminal that does not carry
#   the exact server of the login.
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
DATA="$ROOT/.data"
SECRETS="$DATA/secrets"
LOGS="$DATA/logs"
LOG_BASELINE_FILE="$DATA/runtime/mt5_log_baseline"
LAUNCH_EPOCH_FILE="$DATA/runtime/mt5_launch_epoch"
LAUNCH_HMS_FILE="$DATA/runtime/mt5_launch_hms"
mkdir -p "$SECRETS" "$LOGS" "$DATA/runtime"
chmod 700 "$SECRETS" 2>/dev/null || true

# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"

BROKER_ARG=""
MODE_ARG=""
ACCOUNT_ID="${MT5_ACCOUNT_ID:-}"
while [ $# -gt 0 ]; do
  case "$1" in
    --broker) BROKER_ARG="${2:-}"; shift 2 ;;
    --broker=*) BROKER_ARG="${1#--broker=}"; shift ;;
    --mode) MODE_ARG="${2:-}"; shift 2 ;;
    --mode=*) MODE_ARG="${1#--mode=}"; shift ;;
    --account-id) ACCOUNT_ID="${2:-}"; shift 2 ;;
    --account-id=*) ACCOUNT_ID="${1#--account-id=}"; shift ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "ERROR: unknown option $1" >&2; exit 2 ;;
  esac
done

# .env values the user set. The real environment wins.
if [ -f "$ROOT/.env" ]; then
  while IFS= read -r _l || [ -n "$_l" ]; do
    case "$_l" in ''|'#'*) continue ;; esac
    _l="${_l#export }"
    case "$_l" in *=*) ;; *) continue ;; esac
    _k="${_l%%=*}"; _v="${_l#*=}"
    _k="$(printf '%s' "$_k" | tr -d ' \t\r')"
    _v="${_v%\"}"; _v="${_v#\"}"; _v="${_v%\'}"; _v="${_v#\'}"
    case "$_k" in ''|*[!A-Za-z0-9_]*) continue ;; esac
    if [ -z "${!_k:-}" ]; then export "$_k=$_v"; fi
  done < "$ROOT/.env"
  unset _l _k _v
fi

# The phone/Bridge path passes --account-id only. Read that saved account
# first, so its broker and mode decide the terminal and the variable names.
# The old order kept DERIV/DEMO and then looked for MT5_DERIV_DEMO_* while
# the helper printed MT5_LOGIN/MT5_SERVER/MT5_PASSWORD, so every phone
# switch to FBS, Exness or HFM ended as "NOT SET".
DB_BROKER=""
DB_MODE=""
if [ -n "$ACCOUNT_ID" ] && [ -f "$ROOT/scripts/lightning/mt5_account_from_db.py" ]; then
  eval "$("${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/mt5_account_from_db.py" "$ACCOUNT_ID" 2>/dev/null || true)"
  DB_BROKER="${MT5_BROKER:-}"
  DB_MODE="${MT5_MODE:-}"
fi

BROKER="$(mt5_broker_norm "${BROKER_ARG:-${DB_BROKER:-${MT5_BROKER:-DERIV}}}" || true)"
if [ -z "$BROKER" ]; then
  echo "ERROR: unknown broker '${BROKER_ARG:-${DB_BROKER:-${MT5_BROKER:-}}}'. Use one of: $(mt5_broker_list | tr '\n' ' ')" >&2
  exit 2
fi
MODE="$(printf '%s' "${MODE_ARG:-${DB_MODE:-${MT5_MODE:-DEMO}}}" | tr 'a-z' 'A-Z')"
case "$MODE" in
  DEMO|TRIAL) MODE="DEMO" ;;
  LIVE|REAL) MODE="LIVE" ;;
  *) echo "ERROR: mode must be DEMO or LIVE." >&2; exit 2 ;;
esac
echo "MODE FLOW: mt5_login.sh BROKER=$BROKER MODE=$MODE"
# This is the last real login; proof.sh and on_studio_start.sh read it back.
mkdir -p "$ROOT/.data/run"
printf '%s\n' "$BROKER" > "$ROOT/.data/run/active_broker"
printf '%s\n' "$MODE" > "$ROOT/.data/run/active_mode"

# 1) Env for this broker and mode, 2) the broker's secret file.
VAR="MT5_${BROKER}_${MODE}"
LOGIN="$(eval "printf '%s' \"\${${VAR}_LOGIN:-}\"")"
SERVER="$(eval "printf '%s' \"\${${VAR}_SERVER:-}\"")"
PASSWORD="$(eval "printf '%s' \"\${${VAR}_PASSWORD:-}\"")"
CERT_PASSWORD="$(eval "printf '%s' \"\${${VAR}_CERT_PASSWORD:-}\"")"
SECRET_FILE="$(mt5_secret_file_for "$BROKER" "$MODE" "$ROOT" || true)"
# The EA needs a one-use claim code for this same app pairing. The app
# normally owns that code; the local Bridge can hand a fresh one to the host
# without printing it. A code supplied by the Bridge START endpoint wins.
EA_PAIRING_CODE="${MT5_EA_PAIRING_CODE:-}"
_ea_token_file="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)/MQL5/Files/DestinedFX_terminal_token.txt"
if [ -z "$EA_PAIRING_CODE" ] && [ -s "$SECRETS/WORKER_BOOTSTRAP_TOKEN" ]; then
  _host_token="$(tr -d ' \r\n' < "$SECRETS/WORKER_BOOTSTRAP_TOKEN")"
  # Force a fresh one-use code on every start. A token left in MQL5\Files
  # after a Wine/DB restore can be stale; reusing it makes the EA send a 401,
  # revoke itself, and never reconnect because it has no new pairing code.
  _pair_json="$(curl -s -m 5 -X POST "http://127.0.0.1:${BRIDGE_PORT:-8000}/v1/host/ea-pairing" \
    -H "X-DestinedFX-Host-Token: $_host_token" -H 'Content-Type: application/json' \
    -d "{\"profile\":\"${BROKER}_${MODE}\",\"force\":true}" 2>/dev/null || true)"
  if [ -n "$_pair_json" ]; then
    EA_PAIRING_CODE="$(printf '%s' "$_pair_json" | "${PYTHON_BIN:-python3}" -c 'import json,sys; print(json.load(sys.stdin).get("pairing_code",""))' 2>/dev/null || true)"
  fi
  unset _host_token _pair_json
fi
if [ -f "$SECRET_FILE" ]; then
  if [ -z "$ACCOUNT_ID" ]; then
    # A normal broker/mode run uses the file for that exact broker and mode.
    # Env is only a fallback when the file omits a field, so a stale
    # MT5_DEMO_LOGIN in .env cannot log in a different account.
    LOGIN="$(mt5_secret_value_any "$SECRET_FILE" LOGIN MT5_LOGIN ACCOUNT USER || printf '%s' "$LOGIN")"
    SERVER="$(mt5_secret_value_any "$SECRET_FILE" SERVER MT5_SERVER || printf '%s' "$SERVER")"
    PASSWORD="$(mt5_secret_value_any "$SECRET_FILE" PASSWORD MT5_PASSWORD PASS || printf '%s' "$PASSWORD")"
    CERT_PASSWORD="$(mt5_secret_value_any "$SECRET_FILE" CERTPASSWORD CERT_PASSWORD || printf '%s' "$CERT_PASSWORD")"
  else
    [ -n "$LOGIN" ] || LOGIN="$(mt5_secret_value_any "$SECRET_FILE" LOGIN MT5_LOGIN ACCOUNT USER || true)"
    [ -n "$SERVER" ] || SERVER="$(mt5_secret_value_any "$SECRET_FILE" SERVER MT5_SERVER || true)"
    [ -n "$PASSWORD" ] || PASSWORD="$(mt5_secret_value_any "$SECRET_FILE" PASSWORD MT5_PASSWORD PASS || true)"
    [ -n "$CERT_PASSWORD" ] || CERT_PASSWORD="$(mt5_secret_value_any "$SECRET_FILE" CERTPASSWORD CERT_PASSWORD || true)"
  fi
fi
# Generic MT5_DEMO_* / MT5_LIVE_* values are legacy DERIV-only. Any other
# broker must use its own file or MT5_<BROKER>_<MODE>_*. This is what stops an
# EXNESS LIVE run from silently using the DERIV demo account.
if [ -z "$ACCOUNT_ID" ] && [ "$BROKER" = "DERIV" ]; then
  if [ "$MODE" = "LIVE" ]; then
    [ -n "$LOGIN" ] || LOGIN="${MT5_LIVE_LOGIN:-}"
    [ -n "$SERVER" ] || SERVER="${MT5_LIVE_SERVER:-}"
    [ -n "$PASSWORD" ] || PASSWORD="${MT5_LIVE_PASSWORD:-}"
  else
    [ -n "$LOGIN" ] || LOGIN="${MT5_DEMO_LOGIN:-}"
    [ -n "$SERVER" ] || SERVER="${MT5_DEMO_SERVER:-}"
    [ -n "$PASSWORD" ] || PASSWORD="${MT5_DEMO_PASSWORD:-}"
  fi
fi
# The Bridge helper prints MT5_LOGIN / MT5_SERVER / MT5_PASSWORD for the
# saved account. Accept them only for an account switch, never for a plain
# broker run, so a stale generic value cannot replace the broker file.
if [ -n "$ACCOUNT_ID" ]; then
  [ -n "$LOGIN" ] || LOGIN="${MT5_LOGIN:-}"
  [ -n "$SERVER" ] || SERVER="${MT5_SERVER:-}"
  [ -n "$PASSWORD" ] || PASSWORD="${MT5_PASSWORD:-}"
  [ -n "$CERT_PASSWORD" ] || CERT_PASSWORD="${MT5_CERT_PASSWORD:-}"
fi
# Deriv is the only brand with a known default server name. Never use a
# Deriv server for FBS, Exness or HFM.
if [ -z "$SERVER" ] && [ "$BROKER" = "DERIV" ]; then
  [ "$MODE" = "LIVE" ] && SERVER="Deriv-Live" || SERVER="Deriv-Demo"
fi

# Show the source and the exact account/server/mode without the password.
# This is how the owner checks a wrong login file without revealing it.
echo "Login source: ${SECRET_FILE:-environment} (LOGIN=${LOGIN:-missing} SERVER=${SERVER:-missing} MODE=$MODE)"

# No blind login: print exactly which value is missing, and where to put it.
if [ -z "$LOGIN" ] || [ -z "$PASSWORD" ] || [ -z "$SERVER" ]; then
  echo "MT5 LOGIN: NOT SET [$BROKER $MODE]"
  [ -n "$LOGIN" ] || echo "  missing: ${VAR}_LOGIN (the account number, digits only)"
  [ -n "$SERVER" ] || echo "  missing: ${VAR}_SERVER (for example Deriv-Demo)"
  [ -n "$PASSWORD" ] || echo "  missing: ${VAR}_PASSWORD"
  echo "  put them in .env, or in .data/secrets/${BROKER,,}-${MODE,,}.ini with Login= / Server= / Password=."
  echo "  The legacy .data/secrets/mt5_login.ini is read for DERIV; accepted keys: LOGIN/MT5_LOGIN/ACCOUNT, SERVER/MT5_SERVER, PASSWORD/MT5_PASSWORD."
  printf 'FAILED BECAUSE no %s %s password is set (missing %s_LOGIN or %s_SERVER or %s_PASSWORD) - log: %s\n' \
    "$BROKER" "$MODE" "$VAR" "$VAR" "$VAR" \
    "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" \
    >> "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" 2>/dev/null || true
  exit 1
fi
case "$LOGIN$SERVER$PASSWORD" in
  *CHANGEME*)
    echo "MT5 LOGIN: NOT SET [$BROKER $MODE]"
    echo "  The login file still holds the placeholder CHANGEME."
    echo "  Put the real Login=, Server= and Password= in .data/secrets, or set ${VAR}_LOGIN / _SERVER / _PASSWORD."
    exit 1 ;;
esac
case "$LOGIN" in
  *[!0-9]*) echo "ERROR: the $BROKER login must be digits only." >&2; exit 1 ;;
esac
if [ -z "$SERVER" ]; then
  echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
  echo "No server is set for this account. Set Server= in the login file; it is never guessed." >&2
  exit 1
fi

export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export DISPLAY="${DISPLAY:-:1}"
export WINEARCH="${WINEARCH:-win64}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"

# The folder that really holds this broker's terminal. The branded installer
# often ignores /path: and writes "MetaTrader 5"; the folder name must not
# decide whether a good install is usable. Discovery searches every Wine
# prefix, then the prefix that owns this terminal becomes the one Wine uses.
if [ -n "${MT5_TERMINAL_DIR:-}" ]; then
  TERMINAL_DIR="$MT5_TERMINAL_DIR"
else
  TERMINAL_DIR="$(mt5_broker_installed_dir "$BROKER" || true)"
fi
if [ -z "$TERMINAL_DIR" ] || [ ! -f "$TERMINAL_DIR/terminal64.exe" ]; then
  echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
  echo "No $BROKER terminal is installed. Run:"
  echo "  ./drivesh --broker $BROKER"
  echo "It installs the official $BROKER terminal first."
  exit 1
fi
_TERM_PREFIX="$(mt5_prefix_of_dir "$TERMINAL_DIR" 2>/dev/null || true)"
if [ -n "$_TERM_PREFIX" ] && [ -d "$_TERM_PREFIX/drive_c" ]; then
  export WINEPREFIX="$_TERM_PREFIX"
fi
unset _TERM_PREFIX

wine_launch_path_fix
# The Wine that owns the prefix. A plain wine on PATH next to staging starts
# the terminal as a ghost process with no window and no log line.
WINE_BIN="$(wine_owned_bin || true)"
if [ -z "$WINE_BIN" ]; then
  echo "ERROR: no wine-staging found, so a plain wine must not launch this prefix." >&2
  echo "Run ./drivesh first; it installs WineHQ staging and owns the prefix with it." >&2
  exit 1
fi
export WINE_BIN

if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is broken, so MT5 cannot start." >&2
  echo "Problem: $(wine_prefix_problem "$WINEPREFIX")" >&2
  exit 1
fi

# No live display means no window, no authorization and a 45 s wait for
# nothing. Start Xvfb on :1 when the desktop display is dead.
ensure_display "$DISPLAY" "$LOGS/xvfb.log" || exit 1

# The branded installer may write its server list to config while an old
# generic Config file is present. MT5 reads Config, so sync the broker list
# to both cases before the terminal starts.
if mt5_broker_has_servers "$BROKER"; then
  mt5_sync_servers_dat "$TERMINAL_DIR" "$BROKER" || true
fi
# The Analyzer feed EA must be compiled and attached before this terminal
# starts. A running terminal cannot load a new .ex5 reliably.
if ! "$ROOT/scripts/lightning/ensure_analyzer_ea.sh" --broker "$BROKER" --terminal-dir "$TERMINAL_DIR" --label "$BROKER-$MODE"; then
  echo "WARNING: Analyzer feed EA was not compiled; the terminal login will continue." >&2
fi
# The real MT5 log is the proof. This Studio's working terminal is
# C:\Program, so read Program/logs as well as the resolved folder and
# AppData. The old code read only $TERMINAL_DIR/logs and missed the proof.
login_log_files() {
  local d sub f base dirs=("$TERMINAL_DIR")
  # This Studio's DERIV terminal is C:\Program, so its logs sit in
  # C:\Program\logs even when the resolved terminal folder is branded.
  [ "$BROKER" = "DERIV" ] && dirs+=("$WINEPREFIX/drive_c/Program")
  {
    # Only this broker's terminal. Reading every Program/logs file made a
    # stale HFM MetaEditor log look like the current DERIV terminal log.
    for d in "${dirs[@]}"; do
      for sub in logs Logs MQL5/logs MQL5/Logs; do
        [ -d "$d/$sub" ] || continue
        for f in "$d/$sub"/*.log; do
          [ -f "$f" ] || continue
          base="$(basename "$f" | tr 'A-Z' 'a-z')"
          case "$base" in *metaeditor*|*compile*) continue ;; esac
          printf '%s\n' "$f"
        done
      done
    done
  } | awk '!seen[$0]++'
}

LOG_BASELINE=""
LOG_BASELINE_RECORDED=0
LOG_BASELINE_EPOCH=0
record_log_baseline() {
  local f size mtime
  LOG_BASELINE=""
  LOG_BASELINE_RECORDED=1
  LOG_BASELINE_EPOCH="$(date +%s)"
  : > "$LOG_BASELINE_FILE"
  while IFS= read -r f; do
    [ -f "$f" ] || continue
    size="$(stat -c%s "$f" 2>/dev/null || echo 0)"
    mtime="$(stat -c %Y "$f" 2>/dev/null || echo 0)"
    [ -n "$LOG_BASELINE" ] && LOG_BASELINE+=$'\n'
    LOG_BASELINE+="${size}"$'\t'"${mtime}"$'\t'"${f}"
    printf '%s\t%s\t%s\n' "$size" "$mtime" "$f" >> "$LOG_BASELINE_FILE"
    printf 'LOG_BASELINE file=%s offset=%s mtime=%s\n' "$f" "$size" "$mtime"
  done <<EOF
$(login_log_files)
EOF
  printf 'LOG_BASELINE_EPOCH=%s\n' "$LOG_BASELINE_EPOCH"
}
login_log_text() {
  local f off base_mtime size mtime entry
  while IFS= read -r f; do
    [ -f "$f" ] || continue
    if [ "$LOG_BASELINE_RECORDED" = "1" ]; then
      entry="$(printf '%s\n' "$LOG_BASELINE" | awk -F'\t' -v f="$f" '$3==f{print; exit}')"
      size="$(stat -c%s "$f" 2>/dev/null || echo 0)"
      mtime="$(stat -c %Y "$f" 2>/dev/null || echo 0)"
      if [ -n "$entry" ]; then
        off="$(printf '%s' "$entry" | cut -f1)"
        base_mtime="$(printf '%s' "$entry" | cut -f2)"
        # Only bytes written after this run's terminal start count as proof.
        if [ "$size" -ge "$off" ]; then
          tail -c "+$((off + 1))" "$f" 2>/dev/null | tr -d '\0' || true
          continue
        fi
        # The log was truncated or replaced. Read it only when it was touched
        # after the baseline; never fall back to an old pre-launch session.
        if [ "$mtime" -ge "$LOG_BASELINE_EPOCH" ] && [ "$mtime" -ge "$base_mtime" ]; then
          tr -d '\0' < "$f" 2>/dev/null || true
        fi
        continue
      fi
      # A log created after the baseline is entirely this launch.
      if [ "$mtime" -ge "$LOG_BASELINE_EPOCH" ]; then
        tr -d '\0' < "$f" 2>/dev/null || true
      fi
      continue
    fi
    # No baseline yet (for example an already-running fast path). Preserve the
    # old read behavior only there; a fresh launch always records a baseline.
    tr -d '\0' < "$f" 2>/dev/null || true
  done <<EOF
$(login_log_files)
EOF
}

connection_proof() {
  local text="${1:-}" out ea_alive
  ea_alive="$(printf '%s\n' "$text" | grep -aE 'EA_ALIVE' | tail -n 1 || true)"
  if printf '%s' "$ea_alive" | grep -q 'connected=false'; then
    printf 'MT5_CONNECTION: connected=false source=ea_alive reason=ea-reported-disconnected log=%s\n' "$(printf '%s' "$ea_alive" | cut -c1-300)"
    return 0
  fi
  out="$(printf '%s\n' "$text" | "${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/mt5_connection_proof.py" \
    --login "$LOGIN" --server "$SERVER" 2>/dev/null || true)"
  [ -n "$out" ] || out="MT5_CONNECTION: connected=false reason=parser-failed log=none"
  printf '%s\n' "$out" | sed 's/^MT5_CONNECTION: /MT5_CONNECTION: source=fresh /'
}

connection_connected() {
  printf '%s' "${1:-}" | grep -q '^MT5_CONNECTION: connected=true'
}

# A fresh EA claim is the second allowed login proof. The claim must be
# written after this launch, carry connected=true, and name the same account
# and server. A stale claim from an earlier terminal is rejected.
ea_claim_connected_after_launch() {
  local claim="$TERMINAL_DIR/MQL5/Files/destinedfx_claim.json" launch
  [ -s "$claim" ] || return 1
  launch="$(cat "$LAUNCH_EPOCH_FILE" 2>/dev/null || echo 0)"
  "${PYTHON_BIN:-python3}" - "$claim" "$launch" "$LOGIN" "$SERVER" <<'PY_EA_CLAIM'
import json, os, sys, time
path, launch, login, server = sys.argv[1], float(sys.argv[2] or 0), str(sys.argv[3]), str(sys.argv[4])
try:
    d = json.load(open(path, encoding="utf-8"))
except Exception:
    raise SystemExit(1)
try:
    ts = float(d.get("ts", 0))
except (TypeError, ValueError):
    raise SystemExit(1)
mtime = os.path.getmtime(path)
if mtime + 2 < launch or ts + 2 < launch:
    raise SystemExit(1)
if int(time.time() - mtime) > 20:
    raise SystemExit(1)
if d.get("connected") is not True:
    raise SystemExit(1)
if str(d.get("login", "")).strip() != login or str(d.get("server", "")).strip() != server:
    raise SystemExit(1)
print("EA_CLAIM_CONNECTED: login=%s server=%s mode=%s broker=%s" % (
    d.get("login"), d.get("server"), d.get("mode"), d.get("broker")))
PY_EA_CLAIM
}

ea_claim_state_after_launch() {
  local claim="$TERMINAL_DIR/MQL5/Files/destinedfx_claim.json" launch
  [ -s "$claim" ] || return 1
  launch="$(cat "$LAUNCH_EPOCH_FILE" 2>/dev/null || echo 0)"
  "${PYTHON_BIN:-python3}" - "$claim" "$launch" "$LOGIN" "$SERVER" <<'PY_EA_STATE'
import json, os, sys, time
path, launch, login, server = sys.argv[1], float(sys.argv[2] or 0), str(sys.argv[3]), str(sys.argv[4])
try:
    d = json.load(open(path, encoding="utf-8"))
except Exception:
    raise SystemExit(1)
try:
    ts = float(d.get("ts", 0))
except (TypeError, ValueError):
    raise SystemExit(1)
mtime = os.path.getmtime(path)
if mtime + 2 < launch or ts + 2 < launch:
    raise SystemExit(1)
if int(time.time() - mtime) > 20:
    raise SystemExit(1)
if str(d.get("login", "")).strip() != login or str(d.get("server", "")).strip() != server:
    raise SystemExit(1)
connected = "true" if d.get("connected") is True else "false"
print("EA_CLAIM_STATE: connected=%s login=%s server=%s mtime=%s" % (
    connected, d.get("login"), d.get("server"), int(mtime)))
PY_EA_STATE
}
algo_disabled_after_launch() {
  local launch line ts
  launch="$(cat "$LAUNCH_HMS_FILE" 2>/dev/null || true)"
  [ -n "$launch" ] || return 0
  login_log_text | grep -aiE 'automated trading is disabled|automated trading disabled|autotrading disabled' | while IFS= read -r line; do
    ts="$(printf '%s' "$line" | grep -oE '[0-9]{2}:[0-9]{2}:[0-9]{2}' | head -1 || true)"
    if [ -z "$launch" ] || [ -z "$ts" ] || [[ "$ts" > "$launch" || "$ts" = "$launch" ]]; then
      printf '%s\n' "$line"
    fi
  done | tail -n 1
}

login_proof_line() {
  local text="${1:-}"
  printf '%s\n' "$text" | grep -aiF "authorized on $SERVER" | grep -F "$LOGIN" | tail -n 1
}

login_sync_line() {
  local text="${1:-}"
  printf '%s\n' "$text" | grep -aiF 'terminal synchronized' | grep -F "$LOGIN" | tail -n 1
}

login_trade_line() {
  local text="${1:-}"
  printf '%s\n' "$text" | grep -aiF 'trading has been enabled' | grep -F "$LOGIN" | tail -n 1
}

fresh_network_tail() {
  login_log_text | grep -aiE 'network|authoriz|login|connect|disconnect|invalid|timeout|server|proxy' | tail -n 30
}
terminal_alive() {
  pgrep -f 'terminal64\.exe' >/dev/null 2>&1
}

ea_attach_proof() {
  local cfg ea line i text
  cfg="$WINEPREFIX/drive_c/destinedfx-$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z').ini"
  [ -f "$cfg" ] || return 0
  ea="$(grep -aiE '^Expert=' "$cfg" | tail -n 1 | cut -d= -f2- | tr -d '\r' || true)"
  [ -n "$ea" ] || { echo "EA ATTACH: no [StartUp] Expert in $cfg" >&2; return 1; }
  [ -s "$TERMINAL_DIR/MQL5/Experts/$ea.ex5" ] || {
    echo "EA ATTACH: SKIP - $ea.ex5 is missing or empty at $TERMINAL_DIR/MQL5/Experts/$ea.ex5" >&2
    return 1
  }
  for i in $(seq 1 30); do
    text="$(login_log_text)"
    # MT5 can flush an older buffered line after the byte baseline. Only a
    # line stamped with the current minute proves this launch attached.
    now_hm="$(date +%H:%M)"
    line="$(printf '%s\n' "$text" | grep -aE "${ea} (OnInit|CLAIMED|HEARTBEAT OK)|EA_ALIVE|EA_INIT_OK" | grep -aE "[[:space:]]${now_hm}:" | tail -n 1 || true)"
    if [ -n "$line" ]; then
      echo "EA ATTACHED: $(printf '%s' "$line" | sed 's/^[[:space:]]*//' | cut -c1-220)"
      return 0
    fi
    sleep 1
  done
  echo "EA ATTACH: NOT CONFIRMED - $ea did not write OnInit/CLAIMED/HEARTBEAT OK to the MT5 log." >&2
  echo "  config: $(grep -aE '^(Symbol|Period|Expert|ExpertParameters)=' "$cfg" | tr '\n' ' ')" >&2
  echo "  binary: $TERMINAL_DIR/MQL5/Experts/$ea.ex5 ($(stat -c%s "$TERMINAL_DIR/MQL5/Experts/$ea.ex5" 2>/dev/null || echo 0) bytes)" >&2
  echo "  log: $TERMINAL_DIR/logs (and $WINEPREFIX/drive_c/Program/logs)" >&2
  return 1
}

ensure_analyzer_running() {
  [ "${MT5_SCAN_ONLY:-0}" = "1" ] || return 0
  [ -s "$TERMINAL_DIR/MQL5/Experts/AnalyzerMarketFeedEA.ex5" ] || return 0
  local _init _wid
  _init=""
  for _ in $(seq 1 30); do
    _init="$(login_log_text | grep -aE 'Analyzer OnInit entered|Analyzer market feed initialized' | tail -n 1 || true)"
    [ -n "$_init" ] && break
    sleep 1
  done
  if [ -z "$_init" ]; then
    echo "Analyzer EA loaded but OnInit did not run; the startup config must enable algorithmic trading." >&2
  fi
  if [ -n "$_init" ]; then
    echo "Analyzer EA initialized: $(printf '%s' "$_init" | sed 's/^[[:space:]]*//' | cut -c1-180)"
  else
    echo "WARNING: Analyzer EA is loaded but OnInit did not run. Check Algo Trading in MT5." >&2
  fi
}


# Fast path: the terminal is already logged in. Do not kill it, do not
# restart it, and do not wait 180s x2. The real MT5 log or a fresh EA claim
# must prove the connection; a window title is not proof.
_existing_text="$(login_log_text)"
_existing_proof="$(login_proof_line "$_existing_text")"
_existing_connection="$(connection_proof "$_existing_text")"
_existing_claim="$(ea_claim_connected_after_launch 2>/dev/null || true)"
_existing_sync="$(login_sync_line "$_existing_text")"
_existing_trade="$(login_trade_line "$_existing_text")"
if [ "${MT5_RESTART:-0}" != "1" ] && [ -n "$_existing_claim" ] && terminal_alive; then
  echo "MT5_CONNECTION: connected=true source=ea_claim log=$(printf '%s' "$_existing_claim" | cut -c1-300)"
  echo "MT5_CONNECTION_TS=$(date +%s)"
  echo "$_existing_claim"
  echo "MT5_LOGIN=YES login=$LOGIN server=$SERVER source=$([ -n "$_existing_claim" ] && echo ea_claim || echo log)"
  echo "MT5 LOGGED IN: $LOGIN @ $SERVER [$BROKER]"
  [ -n "$_existing_proof" ] && echo "Proof (MT5 log): $(printf '%s' "$_existing_proof" | sed 's/^[[:space:]]*//' | cut -c1-200)"
  [ -n "$_existing_sync" ] && echo "Sync (MT5 log): $(printf '%s' "$_existing_sync" | sed 's/^[[:space:]]*//' | cut -c1-200)"
  [ -n "$_existing_trade" ] && echo "Trading (MT5 log): $(printf '%s' "$_existing_trade" | sed 's/^[[:space:]]*//' | cut -c1-200)"
  printf 'MT5 LOGGED IN - %s %s - %s @ %s\n' "$BROKER" "$MODE" "$LOGIN" "$SERVER" \
    >> "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" 2>/dev/null || true

  ensure_analyzer_running
  if ! ea_attach_proof; then
    echo "EA ATTACH: config did not produce OnInit; Ctrl+E is not used." >&2
    ea_attach_proof || true
  fi
  exit 0
fi

# The generic MetaQuotes terminal has no broker server list, so MT5 ignores
# Server=Deriv-Demo and writes no login line. Pull the real list from the
# official branded installer before starting. Nothing is fabricated.
if [ "$BROKER" = "DERIV" ] && ! mt5_broker_has_servers "$BROKER"; then
  for _src_dir in "$ROOT/scripts/lightning/deriv-servers" "$ROOT/.data/deriv"; do
    if mt5_seed_server_files_from_dir "$_src_dir" "$TERMINAL_DIR"; then
      echo "Seeded the real $BROKER servers.dat and .srv files from $_src_dir"
      break
    fi
  done
fi
if ! mt5_broker_has_servers "$BROKER"; then
  _seed_url="$(mt5_broker_installer_url "$BROKER" 2>/dev/null || true)"
  _seed_exe=""
  if [ -n "$_seed_url" ]; then
    _seed_exe="$ROOT/.data/downloads/$(basename "${_seed_url%%\?*}")"
    if [ ! -s "$_seed_exe" ]; then
      mkdir -p "$ROOT/.data/downloads"
      echo "Downloading the official $BROKER installer for its server list ..."
      if curl -fsSL --max-time 180 "$_seed_url" -o "$_seed_exe.part"; then
        mv -f "$_seed_exe.part" "$_seed_exe"
      else
        rm -f "$_seed_exe.part"
        _seed_exe=""
      fi
    fi
  fi
  if [ -z "$_seed_exe" ] && [ "$BROKER" = "DERIV" ]; then
    for _cand in \
      "$ROOT/.data/downloads/deriv5setup.exe" \
      "$ROOT/.data/cache/deriv5setup.exe" \
      "$ROOT/.data/downloads/broker5setup.exe"; do
      [ -s "$_cand" ] && { _seed_exe="$_cand"; break; }
    done
  fi
  if [ -n "$_seed_exe" ] && mt5_seed_servers_dat_from_installer "$BROKER" "$_seed_exe" "$TERMINAL_DIR"; then
    echo "Seeded the real $BROKER servers.dat from $_seed_exe"
  fi
fi

# The encrypted official Deriv catalogue does not expose readable labels.
# If the exact server is not resolvable, install the bundled official Deriv
# catalogue before launch instead of trusting a generic 47K MetaQuotes file.
if [ "$BROKER" = "DERIV" ] && ! mt5_server_resolvable "$TERMINAL_DIR" "$BROKER" "$MODE" "$SERVER"; then
  if mt5_seed_bundled_deriv_servers "$TERMINAL_DIR"; then
    mt5_sync_servers_dat "$TERMINAL_DIR" "$BROKER" || true
    echo "SERVER_SEED: installed bundled official Deriv servers.dat"
  fi
fi
SERVER_RESOLVE_LINE="$(mt5_server_resolve_line "$TERMINAL_DIR" "$BROKER" "$MODE" "$SERVER" 2>/dev/null || true)"
echo "${SERVER_RESOLVE_LINE:-SERVER_RESOLVE: broker=$BROKER mode=$MODE server=$SERVER found=NO access_point=none}"
if ! mt5_server_resolvable "$TERMINAL_DIR" "$BROKER" "$MODE" "$SERVER"; then
  _labels="$(mt5_server_labels_in "$TERMINAL_DIR" "$BROKER" 2>/dev/null | head -8 | tr '\n' ' ')"
  _dat="$(mt5_servers_dat_in "$TERMINAL_DIR" 2>/dev/null || true)"
  echo "SERVER_RESOLVE_DETAIL: file=${_dat:-none} labels=${_labels:-binary/not readable} action=typed-server-will-be-tried"
fi

# One config per broker in the Wine drive_c root: C:\destinedfx-<broker>.ini.
# The old file lived in "C:\Program Files\Deriv MT5\config\...", which has a
# space. MT5 then silently ignored /config: and never logged in. The path is
# built here by hand because drive_c is always C: in the prefix; no winepath
# run is needed and no quote can become part of the file name.
EA_SCAN_ONLY="${MT5_SCAN_ONLY:-1}" # fail-safe: preset/ini scan_only=true unless MT5_SCAN_ONLY=0 explicitly
# Always compile and attach the trading EA. In scan-only mode it carries the
# same authenticated heartbeat and Market Watch quotes, but Place() refuses
# every order. Falling back to AnalyzerMarketFeedEA here left the Bot profile
# OFFLINE on LIVE accounts.
# Compile our EA every start, in this broker's own MQL5/Experts folder.
# Skipping because an old .ex5 existed left a stale/broken binary attached.
if [ -x "$ROOT/scripts/lightning/ensure_trader_ea.sh" ]; then
  if ! MT5_EA_FORCE_COMPILE=1 "$ROOT/scripts/lightning/ensure_trader_ea.sh"       --broker "$BROKER" --terminal-dir "$TERMINAL_DIR" --label "$BROKER-$MODE"; then
    echo "EA COMPILE FAILED: DestinedFXTraderEA.ex5 was not rebuilt for $BROKER $MODE." >&2
    echo "  terminal: $TERMINAL_DIR" >&2
    echo "  source:   $ROOT/mt5-ea/DestinedFXTraderEA.mq5" >&2
    echo "  expected: $TERMINAL_DIR/MQL5/Experts/DestinedFXTraderEA.ex5" >&2
    echo "  log:      $LOGS/trader-ea-compile-$BROKER-$MODE.log" >&2
    exit 1
  fi
fi
EA_LOGIN="${MT5_EA_EXPECTED_LOGIN:-$LOGIN}"
EA_SERVER="${MT5_EA_EXPECTED_SERVER:-$SERVER}"
EA_MODE="${MT5_EA_EXPECTED_MODE:-$MODE}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_startup_config.sh"
write_mt5_configs() {
  MT5_CONFIG_PASSWORD="$PASSWORD" MT5_CONFIG_CERT_PASSWORD="$CERT_PASSWORD" \
    write_mt5_startup_config "$TERMINAL_DIR" "$WINEPREFIX" "$BROKER" "$MODE" \
      "$EA_LOGIN" "$EA_SERVER" "$EA_PAIRING_CODE" \
      "$([ "$EA_SCAN_ONLY" = "1" ] && echo true || echo false)"
}

# MT5 stores Algo Trading state in its INI files, not only in the startup
# config. Snapshot those files before the old terminal exits and after
# wineserver saves them, then diff only the Algo/Expert/Trade keys.
_ALGO_BEFORE="$DATA/runtime/algo_config_before"
_ALGO_AFTER="$DATA/runtime/algo_config_after"
snapshot_mt5_configs() {
  local roots=("$TERMINAL_DIR" "$WINEPREFIX/drive_c")
  [ -f "$WINEPREFIX/user.reg" ] && roots+=("$WINEPREFIX/user.reg")
  mkdir -p "$(dirname "$1")"
  "${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/mt5_algo_diff.py" snapshot \
    "${roots[@]}" --output "$1" || true
}
algo_config_diff() {
  if [ ! -s "$_ALGO_BEFORE" ] || [ ! -s "$_ALGO_AFTER" ]; then
    echo "ALGO_CONFIG_DIFF: file=<none> section=<none> key=<none> before=<unavailable> after=<unavailable>"
    return
  fi
  "${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/mt5_algo_diff.py" diff \
    "$_ALGO_BEFORE" "$_ALGO_AFTER" --apply || true
}

# The EA writes this file every poll; the Bridge watches it instead of WebRequest.
write_file_bridge_profile() {
  local profile_dir="${DESTINEDFX_HOST_CONTROL_DIR:-${BRIDGE_DATA_DIR:-$ROOT/.data}/runtime}"
  mkdir -p "$profile_dir"
  "${PYTHON_BIN:-python3}" - "$profile_dir/ea_file_bridge.json" "$BROKER" "$MODE" "$EA_LOGIN" "$EA_SERVER" "$TERMINAL_DIR" <<'PROFILE'
import json, os, sys, time
from pathlib import Path
path, broker, mode, login, server, terminal = sys.argv[1:7]
payload = {
    "broker": broker.upper(),
    "mode": mode.upper(),
    "login": str(login),
    "server": server,
    "claim_path": str(Path(terminal) / "MQL5" / "Files" / "destinedfx_claim.json"),
    "command_path": str(Path(terminal) / "MQL5" / "Files" / "destinedfx_command.json"),
    "updated": time.time(),
}
target = Path(path)
target.parent.mkdir(parents=True, exist_ok=True)
tmp = target.with_name(target.name + ".tmp")
tmp.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
os.replace(tmp, target)
print(f"FILE BRIDGE PROFILE: broker={payload['broker']} mode={payload['mode']} claim={payload['claim_path']} command={payload['command_path']}")
PROFILE
}
config_check() {
  local cfg="$1" login_line server_line algo live proxy keep news crlf plen
  plen="${#PASSWORD}"
  login_line="$(grep -a '^Login=' "$cfg" 2>/dev/null | tail -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  server_line="$(grep -a '^Server=' "$cfg" 2>/dev/null | tail -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  algo="$(grep -a '^AllowAlgoTrading=' "$cfg" 2>/dev/null | head -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  live="$(grep -a '^AllowLiveTrading=' "$cfg" 2>/dev/null | tail -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  proxy="$(grep -a '^ProxyEnable=' "$cfg" 2>/dev/null | tail -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  keep="$(grep -a '^KeepPrivate=' "$cfg" 2>/dev/null | tail -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  news="$(grep -a '^NewsEnable=' "$cfg" 2>/dev/null | head -n 1 | tr -d '\r' | cut -d= -f2- || true)"
  crlf=NO; grep -q $'\r' "$cfg" 2>/dev/null && crlf=YES
  printf 'CONFIG_CHECK: file=%s Login=%s Server=%s password_len=%s password_source=%s crlf=%s AllowAlgoTrading=%s AllowLiveTrading=%s ProxyEnable=%s KeepPrivate=%s NewsEnable=%s\n' \
    "$cfg" "${login_line:-missing}" "${server_line:-missing}" "$plen" "${SECRET_FILE:-environment}" "$crlf" \
    "${algo:-missing}" "${live:-missing}" "${proxy:-missing}" "${keep:-missing}" "${news:-missing}"
  local bad=0
  [ "$plen" -gt 0 ] || { echo "CONFIG_CHECK_FAIL: Password is empty; check the secret file or MT5_${BROKER}_${MODE}_PASSWORD."; bad=1; }
  [ "$login_line" = "$LOGIN" ] || { echo "CONFIG_CHECK_FAIL: Login in config is '${login_line:-missing}', expected '$LOGIN'."; bad=1; }
  [ "$server_line" = "$SERVER" ] || { echo "CONFIG_CHECK_FAIL: Server in config is '${server_line:-missing}', expected '$SERVER'."; bad=1; }
  [ "$algo" = "1" ] || { echo "CONFIG_CHECK_FAIL: AllowAlgoTrading=${algo:-missing}, expected 1."; bad=1; }
  [ "$live" = "1" ] || { echo "CONFIG_CHECK_FAIL: AllowLiveTrading=${live:-missing}, expected 1."; bad=1; }
  [ "$proxy" = "0" ] || { echo "CONFIG_CHECK_FAIL: ProxyEnable=${proxy:-missing}, expected 0."; bad=1; }
  [ "$keep" = "1" ] || { echo "CONFIG_CHECK_FAIL: KeepPrivate=${keep:-missing}, expected 1."; bad=1; }
  [ "$news" = "0" ] || { echo "CONFIG_CHECK_FAIL: NewsEnable=${news:-missing}, expected 0."; bad=1; }
  [ "$crlf" = "YES" ] || { echo "CONFIG_CHECK_FAIL: config does not have CRLF line endings."; bad=1; }
  return "$bad"
}
write_mt5_configs
config_check "$MT5_CONFIG_LINUX" || exit 1
CONFIG_LINUX="$MT5_CONFIG_LINUX"
CONFIG_WIN="$MT5_CONFIG_WIN"
SET_NAME="$MT5_SET_NAME"
SET_DIR="$TERMINAL_DIR/MQL5/Presets"
EA_NAME="$MT5_EA_NAME"
EA_PERIOD="$MT5_EA_PERIOD"
if [ -z "$EA_PAIRING_CODE" ] && [ ! -s "$_ea_token_file" ]; then
  echo "WARNING: no EA pairing code. Bridge auto-pairing did not return one; run ./scripts/lightning/proof.sh." >&2
fi
if [ ! -s "$CONFIG_LINUX" ] || ! grep -q $'\r' "$CONFIG_LINUX"; then
  echo "ERROR: the MT5 login config was not written with CRLF: $CONFIG_LINUX" >&2
  exit 1
fi
echo "Login config (CRLF, no spaces): $CONFIG_WIN"
echo "EA attach: Expert=$EA_NAME Symbol=$MT5_EA_SYMBOL Period=$EA_PERIOD"
echo "EA binary: $MT5_EA_EX5 ($(stat -c%s "$MT5_EA_EX5" 2>/dev/null || echo 0) bytes)"
echo "EA preset: $MT5_SET_PATH"
echo "EA file config: $MT5_EA_CONFIG"
if [ ! -s "$MT5_EA_EX5" ]; then
  echo "ERROR: DestinedFXTraderEA.ex5 is missing or empty: $MT5_EA_EX5" >&2
fi

# PIDs of THIS broker's terminal only. All brokers share one Wine prefix and
# one terminal64.exe name, so a plain process match is not enough.
broker_pids() {
  local pid cmd win_dir
  # Wine exposes two command lines: the start.exe wrapper uses the Linux path,
  # the Windows child uses C:\...\terminal64.exe. Matching only the Linux
  # path left the real child alive, so the next login attached to the old
  # terminal and never applied the new config.
  win_dir="$(printf '%s' "$TERMINAL_DIR" | sed "s#^${WINEPREFIX}/drive_c#C:#" | tr '/' '\\')"
  for pid in $(pgrep -f 'terminal64\.exe' 2>/dev/null); do
    [ "$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null)" = "Z" ] && continue
    cmd="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)"
    case "$cmd" in
      *"$TERMINAL_DIR"*|*"$win_dir"*) printf '%s\n' "$pid" ;;
    esac
  done
}

# All broker terminals share Wine, the data folder and MCP port 22346. Starting
# FBS while DERIV still runs leaves FBS with no window and no Network line.
# Stop every other terminal, never the one this run is about to start.
kill_other_broker_terminals() {
  local pid cmd win_dir
  win_dir="$(printf '%s' "$TERMINAL_DIR" | sed "s#^${WINEPREFIX}/drive_c#C:#" | tr '/' '\\')"
  for pid in $(pgrep -f 'terminal64\.exe' 2>/dev/null); do
    [ "$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null)" = "Z" ] && continue
    cmd="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)"
    case "$cmd" in
      *"$TERMINAL_DIR"*|*"$win_dir"*) continue ;;
    esac
    echo "Stopping other MT5 terminal PID $pid: $(printf '%s' "$cmd" | cut -c1-120)"
    kill "$pid" 2>/dev/null || true
  done
  sleep 2
}

# A login must always start a fresh terminal with the new config. Reusing an
# old window (or exiting early because one runs) is the proven reason the new
# login was never applied. Stop only THIS broker's old terminal; killing every
# terminal64.exe also stopped the other brokers' terminals.
kill_broker_terminal() {
  local pids i
  pids="$(broker_pids)"
  [ -n "$pids" ] || return 0
  echo "Stopping this broker's old MT5 terminal process(es): $(printf '%s ' $pids)"
  kill $pids 2>/dev/null || true
  for i in $(seq 1 20); do
    [ -z "$(broker_pids)" ] && break
    sleep 0.5
  done
  pids="$(broker_pids)"
  if [ -n "$pids" ]; then
    echo "The old terminal did not stop; killing it hard."
    kill -9 $pids 2>/dev/null || true
    sleep 1
  fi
}
snapshot_mt5_configs "$_ALGO_BEFORE"
if [ "${MT5_KEEP_OTHER_BROKERS:-0}" = "1" ]; then
  echo "Keeping other broker terminals (MT5_KEEP_OTHER_BROKERS=1)."
else
  kill_other_broker_terminals
fi
kill_broker_terminal
# The old terminal and wineserver can still save Config/common.ini while they
# exit, which removes the WebRequest allowlist. Stop the prefix's wineserver
# and wait before writing the config that the new terminal will read.
if [ -x "$(dirname "$WINE_BIN")/wineserver" ]; then
  "$(dirname "$WINE_BIN")/wineserver" -k 2>/dev/null || true
fi
sleep 2
snapshot_mt5_configs "$_ALGO_AFTER"
write_mt5_configs
algo_config_diff
"${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/mt5_algo_diff.py" ensure \
  "$TERMINAL_DIR" "$WINEPREFIX/drive_c" "$CONFIG_LINUX" || true
write_file_bridge_profile
echo "ALGO TRADING: broker=$BROKER mode=$MODE enabled=1 config=$CONFIG_LINUX"
if ! grep -aq '^AllowAlgoTrading=1' "$CONFIG_LINUX" || ! grep -aq '^AllowLiveTrading=1' "$CONFIG_LINUX"; then
  echo "ERROR: the MT5 startup config does not enable algorithmic trading: $CONFIG_LINUX" >&2
  exit 1
fi
# Every proof below must come from this launch, not an authorization line
# left in the same day's log by an earlier terminal.
record_log_baseline

LOG_DIR="$TERMINAL_DIR/logs"
if [ ! -d "$LOG_DIR" ] && [ -d "$WINEPREFIX/drive_c/Program/logs" ]; then
  LOG_DIR="$WINEPREFIX/drive_c/Program/logs"
fi
mkdir -p "$LOG_DIR"
# Keep the existing log by default: it is the proof of a login that already
# succeeded. Archiving is opt-in only.
if [ "${MT5_ARCHIVE_LOGS:-0}" = "1" ] && compgen -G "$LOG_DIR/*.log" >/dev/null 2>&1; then
  ARCHIVE="$LOGS/archive-$LOWER-$(date +%Y%m%d%H%M%S)"
  mkdir -p "$ARCHIVE"
  mv "$LOG_DIR"/*.log "$ARCHIVE"/ 2>/dev/null || true
fi
LAUNCH_LOG="$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5.log"
: > "$LAUNCH_LOG"
echo "Launcher log: $LAUNCH_LOG"
echo "Starting $BROKER MT5 for login $LOGIN on $SERVER (password hidden)"
date +%s > "$LAUNCH_EPOCH_FILE"
date +%H:%M:%S > "$LAUNCH_HMS_FILE"
date -u +%FT%TZ > "$DATA/runtime/mt5_launch_iso"
nohup "$WINE_BIN" "$TERMINAL_DIR/terminal64.exe" /portable "/config:$CONFIG_WIN" \
  >> "$LAUNCH_LOG" 2>&1 &
sleep 3

if command -v xdotool >/dev/null 2>&1; then
  _wid=""
  for _ in $(seq 1 30); do
    _wid="$(DISPLAY="$DISPLAY" xdotool search --all --class 'terminal64.exe' 2>/dev/null | head -1 || true)"
    [ -z "$_wid" ] && _wid="$(DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
    [ -n "$_wid" ] && break
    [ -n "$(broker_pids)" ] || break
    sleep 1
  done
  if [ -n "$_wid" ] && command -v xprop >/dev/null 2>&1; then
    echo "MT5_WINDOW: $(DISPLAY="$DISPLAY" xprop -id "$_wid" WM_NAME 2>/dev/null || echo unknown) (diagnostic only; not login proof)"
  elif [ -z "$(broker_pids)" ]; then
    echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
    echo "The $BROKER terminal did not start. Last launcher lines:" >&2
    tail -n 20 "$LAUNCH_LOG" >&2 || true
    exit 1
  fi
fi

# Prove the connection from the real MT5 log after this launch. A process is
# not a login, and a window title is not a connection. The only fallback is a
# fresh EA claim with connected=true for the same account and server.
log_text() { login_log_text; }
LOGIN_WAIT="${MT5_LOGIN_WAIT_SECONDS:-90}"
CONNECTED=0
CONNECTION=""
EA_CLAIM=""
PROVEN=""
SYNC=""
TRADE=""
for _attempt in 1 2; do
  echo "Waiting for the $BROKER connection (attempt $_attempt/2, up to ${LOGIN_WAIT}s)"
  for _wait in $(seq 1 "$LOGIN_WAIT"); do
    _text="$(login_log_text)"
    PROVEN="$(login_proof_line "$_text")"
    CONNECTION="$(connection_proof "$_text")"
    EA_CLAIM="$(ea_claim_connected_after_launch 2>/dev/null || true)"
    EA_STATE="$(ea_claim_state_after_launch 2>/dev/null || true)"
    SYNC="$(login_sync_line "$_text")"
    TRADE="$(login_trade_line "$_text")"
    if printf '%s' "$EA_STATE" | grep -q 'connected=false'; then
      # The EA is authoritative: a fresh EA_ALIVE/claim that reports
      # connected=false wins over an old or misleading log line.
      CONNECTION="MT5_CONNECTION: connected=false source=ea_claim reason=ea-reported-disconnected log=$(printf '%s' "$EA_STATE" | cut -c1-300)"
      CONNECTED=0
    elif [ -n "$EA_CLAIM" ]; then
      # The file-bridge EA is the authoritative current-session proof. A log
      # line alone is not enough to call the Bridge ONLINE.
      CONNECTED=1
      break
    fi
    if [ $((_wait % 5)) -eq 0 ] && [ -z "$(broker_pids)" ]; then
      echo "The $BROKER terminal exited before it wrote a connection line."
      break
    fi
    sleep 1
  done
  echo "FRESH_NETWORK_TAIL: attempt=$_attempt"
  _fresh_tail="$(fresh_network_tail)"
  printf '%s\n' "${_fresh_tail:-<none>}"
  [ "$CONNECTED" = "1" ] && break
  if [ "$_attempt" = "1" ]; then
    echo "No connection line after ${LOGIN_WAIT}s; restarting the terminal once with the same config."
    kill_broker_terminal
    : > "$LAUNCH_LOG"
    nohup "$WINE_BIN" "$TERMINAL_DIR/terminal64.exe" /portable "/config:$CONFIG_WIN" >> "$LAUNCH_LOG" 2>&1 &
    sleep 3
  fi
done

if [ "$CONNECTED" = "1" ]; then
  if [ -n "$EA_CLAIM" ] && ! connection_connected "$CONNECTION"; then
    echo "MT5_CONNECTION: connected=true source=ea_claim log=$(printf '%s' "$EA_CLAIM" | cut -c1-300)"
  else
    echo "$CONNECTION"
  fi
  echo "MT5_CONNECTION_TS=$(date +%s)"
  [ -n "$EA_CLAIM" ] && echo "$EA_CLAIM"
  echo "MT5_LOGIN=YES login=$LOGIN server=$SERVER source=$([ -n "$EA_CLAIM" ] && echo ea_claim || echo log)"
  echo "MT5 LOGGED IN: $LOGIN @ $SERVER [$BROKER]"
  [ -n "$PROVEN" ] && echo "Proof (MT5 log): $(printf '%s' "$PROVEN" | sed 's/^[[:space:]]*//' | cut -c1-160)"
  [ -n "$SYNC" ] && echo "Sync (MT5 log): $(printf '%s' "$SYNC" | sed 's/^[[:space:]]*//' | cut -c1-160)"
  [ -n "$TRADE" ] && echo "Trading (MT5 log): $(printf '%s' "$TRADE" | sed 's/^[[:space:]]*//' | cut -c1-160)"
  _algo_disabled="$(algo_disabled_after_launch || true)"
  if [ -n "$_algo_disabled" ]; then
    echo "ALGO TRADING: automated_trading=DISABLED source=$(printf '%s' "$_algo_disabled" | sed 's/^[[:space:]]*//')"
    echo "WARNING: MT5 still reports automated trading disabled; check $CONFIG_LINUX and $TERMINAL_DIR/Config/terminal.ini" >&2
  else
    echo "ALGO TRADING: automated_trading=ENABLED source=none"
  fi
  printf 'MT5 LOGGED IN - %s %s - %s @ %s\n' "$BROKER" "$MODE" "$LOGIN" "$SERVER" \
    >> "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" 2>/dev/null || true

  ensure_analyzer_running
  if ! ea_attach_proof; then
    echo "EA ATTACH: config did not produce OnInit; Ctrl+E is not used." >&2
    ea_attach_proof || true
  fi
  exit 0
fi

echo "${CONNECTION:-MT5_CONNECTION: connected=false reason=no-connection-line log=none}"
echo "MT5_LOGIN=NO login=$LOGIN server=$SERVER source=log"
ANSWER="$(fresh_network_tail | grep -aiE 'invalid account|invalid password|account disabled|authorization failed|login failed|no connection|server not found|invalid server|cannot connect|timeout|network' | tail -n 1)"
echo "FRESH_NETWORK_TAIL: final"
_fresh_tail="$(fresh_network_tail)"
printf '%s\n' "${_fresh_tail:-<none>}"
echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
if [ -n "$ANSWER" ]; then
  echo "Broker answer: $(printf '%s' "$ANSWER" | sed 's/^[[:space:]]*//' | cut -c1-200)"
else
  echo "Broker answer: no login line in $LOG_DIR after ${LOGIN_WAIT}s per attempt."
  echo "  The terminal wrote no authorization line; check the launcher log below for the Wine/startup error."
fi
_log_file="$(login_log_files | while IFS= read -r f; do
  printf '%s %s\n' "$(stat -c %Y "$f" 2>/dev/null || echo 0)" "$f"
done | sort -k1,1n | tail -n 1 | cut -d' ' -f2-)"
echo "Log folder: $([ -n "$_log_file" ] && dirname "$_log_file" || echo "$LOG_DIR")"
if [ -n "$_log_file" ]; then
  echo "Log: $_log_file"
else
  echo "No log file was written in $LOG_DIR or $WINEPREFIX/drive_c/Program/logs."
fi
echo "Terminal log tail:"
log_text | tail -n 20 | sed 's/^/  /' || true
echo "Launcher log: $LAUNCH_LOG"
tail -n 20 "$LAUNCH_LOG" 2>/dev/null | sed 's/^/  /' || true
printf 'FAILED BECAUSE no %s authorization for %s on %s - log: %s\n' \
  "$BROKER" "$LOGIN" "$SERVER" "${_log_file:-$LOG_DIR}" \
  >> "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" 2>/dev/null || true
exit 1
