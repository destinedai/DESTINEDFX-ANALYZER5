#!/usr/bin/env bash
# DESTINEDFX on Lightning AI Studio: one command, everything on.
#
#   ./drive.sh
#
# It sets up Python and the keys, starts the Bridge (8000), VNC (5901),
# noVNC (6080), Wine + MT5, auto-pairing, auto-wake and keepalive, finds the
# public URL by itself, and prints one READY line.
#
#   ./drive.sh stop     stop everything
#   ./drive.sh status   show state
#
# Optional switches:
#   SKIP_VNC=1   no desktop
#   SKIP_MT5=1   no Wine/MT5
#   --skip-mt5   same as SKIP_MT5=1: skip step 3/8, Bridge must still start
#   SKIP_VENV=1  never make a venv; use the conda/system python
#   USE_CONDA=1  use the conda python on purpose
#   FORCE_SETUP=1 reinstall the desktop and MT5 packages
set -uo pipefail
cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"

# Flags: --broker FBS|EXNESS|ICMARKETS|HFM|DERIV|XS|auto   --mode DEMO|LIVE   --list-brokers
#        --skip-mt5           skip Wine/MT5 install (step 3/8); Bridge still starts
#        --force-reinstall [BROKER]  delete that broker folder and install clean
# Bare ./drive.sh starts everything for DERIV DEMO, as before.
#   --broker auto  pick a broker with both an installed terminal and a matching login file
BROKER_ARG=""
MODE_ARG=""
LIST_BROKERS=0
FORCE_REINSTALL=0
SKIP_MT5_FLAG=0
ACTION="start"
while [ $# -gt 0 ]; do
  case "$1" in
    --broker) BROKER_ARG="${2:-}"; shift 2 ;;
    --broker=*) BROKER_ARG="${1#--broker=}"; shift ;;
    --mode) MODE_ARG="${2:-}"; shift 2 ;;
    --mode=*) MODE_ARG="${1#--mode=}"; shift ;;
    --list-brokers) LIST_BROKERS=1; shift ;;
    --force-reinstall)
      FORCE_REINSTALL=1
      case "${2:-}" in
        ''|--*|start|stop|status) shift ;;
        *) BROKER_ARG="$2"; shift 2 ;;
      esac ;;
    --force-reinstall=*) FORCE_REINSTALL=1; BROKER_ARG="${1#--force-reinstall=}"; shift ;;
    --skip-mt5) SKIP_MT5_FLAG=1; export SKIP_MT5=1; shift ;;
    start|stop|status) ACTION="$1"; shift ;;
    "") shift ;;
    *) echo "Usage: ./drive.sh [start|stop|status] [--broker FBS|EXNESS|ICMARKETS|HFM|DERIV|XS|auto] [--mode DEMO|LIVE] [--list-brokers] [--force-reinstall [BROKER]] [--skip-mt5]" >&2; exit 2 ;;
  esac
done
case "$ACTION" in
  stop) exec "$ROOT/stop_all_lightning.sh" ;;
  status) exec "$ROOT/status_lightning.sh" ;;
esac

# Lightning is the default host. Codespaces and a local box keep working.
MODE="local"
case "$ROOT" in /teamspace/*) MODE="lightning" ;; esac
if [ -n "${LIGHTNING_CLOUD_SPACE_ID:-}${LIGHTNING__STUDIO_URL:-}${TEAMSPACE:-}${STUDIOS:-}" ]; then
  MODE="lightning"
fi
if [ "${CODESPACES:-}" = "true" ] && [ "$MODE" != "lightning" ]; then MODE="codespaces"; fi

export AUTO_WAKE="${AUTO_WAKE:-true}"
export DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS="${DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS:-0}"
export AUTO_PAIRING="${AUTO_PAIRING:-true}"
export BRIDGE_HOST_PROFILE="${BRIDGE_HOST_PROFILE:-EPHEMERAL}"
export EXECUTION_STORAGE_DURABLE="${EXECUTION_STORAGE_DURABLE:-true}"
export ALLOW_LOCAL_HTTP="${ALLOW_LOCAL_HTTP:-true}"
export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"
# Wine/MT5 env for every child (Bridge included). The Bridge must report
# display :1 and the real prefix; a missing DISPLAY made /health lie.
export DISPLAY="${DISPLAY:-:1}"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
export WINEBOOT_LOG="$LOGS/wineboot.log"
# One Wine for every child. A plain "wine" that launches a prefix built by
# wine-staging is the proven ghost window and install hang.
wine_launch_path_fix
export MT5_FORCE_REINSTALL="$FORCE_REINSTALL"

# The one broker and mode this run works on. --broker auto picks a broker that
# already has both an installed terminal and a matching login file.
MODE_UP="$(printf '%s' "${MODE_ARG:-${MT5_MODE:-DEMO}}" | tr 'a-z' 'A-Z')"
case "$MODE_UP" in
  DEMO|TRIAL) MODE_UP="DEMO" ;;
  LIVE|REAL) MODE_UP="LIVE" ;;
  *) echo "ERROR: mode must be DEMO or LIVE." >&2; exit 2 ;;
esac
if [ "${BROKER_ARG:-}" = "auto" ]; then
  BROKER=""
  for _b in FBS EXNESS ICMARKETS HFM DERIV XS; do
    if mt5_broker_installed_dir "$_b" >/dev/null 2>&1 &&
       mt5_secret_file_for "$_b" "$MODE_UP" "$ROOT" >/dev/null 2>&1; then
      BROKER="$_b"
      break
    fi
  done
  if [ -z "$BROKER" ]; then
    echo "ERROR: no installed MT5 terminal has a matching $MODE_UP login file." >&2
    echo "Installed terminals:" >&2
    for _b in FBS EXNESS ICMARKETS HFM DERIV XS; do
      _d="$(mt5_broker_installed_dir "$_b" 2>/dev/null || true)"
      [ -n "$_d" ] && echo "  $_b: $_d" >&2
    done
    echo "Login files:" >&2
    for _f in "$ROOT"/.data/secrets/*.ini "$ROOT"/.data/secrets/*.env; do
      [ -f "$_f" ] && echo "  $(basename "$_f")" >&2
    done
    exit 2
  fi
  echo "AUTO BROKER=$BROKER MODE=$MODE_UP"
else
  BROKER="$(mt5_broker_norm "${BROKER_ARG:-${MT5_BROKER:-DERIV}}" || true)"
  if [ -z "$BROKER" ]; then
    echo "ERROR: unknown broker '${BROKER_ARG:-${MT5_BROKER:-}}'. Use one of: $(mt5_broker_list | tr '\n' ' ')" >&2
    exit 2
  fi
fi
echo "MODE FLOW: drive.sh BROKER=$BROKER MODE_UP=$MODE_UP"
# The mode of this run is the mode for every child (Bridge, login, worker).
# --mode LIVE used to leave MT5_MODE=demo, so the demo login stayed exported
# and the Live run tried the demo account with the demo server. Set the mode
# and keep the three login values in step with it.
if [ -n "$MODE_ARG" ]; then
  export MT5_MODE="$(printf '%s' "$MODE_UP" | tr 'A-Z' 'a-z')"
  if mt5_secret_file_for "$BROKER" "$MODE_UP" "$ROOT" >/dev/null 2>&1; then
    # The broker/mode file is the account this run must use. A stale
    # MT5_DEMO_LOGIN in .env must never replace it with another account.
    unset MT5_LOGIN MT5_SERVER MT5_PASSWORD
  else
    # A generic MT5_DEMO_* / MT5_LIVE_* value is legacy DERIV-only. For every
    # other broker the exact MT5_<BROKER>_<MODE>_* names are required, so an
    # EXNESS LIVE run can never pick up the DERIV demo account.
    if [ "$BROKER" = "DERIV" ]; then
      if [ "$MODE_UP" = "LIVE" ]; then
        MT5_LOGIN="${MT5_LIVE_LOGIN:-}"; MT5_SERVER="${MT5_LIVE_SERVER:-}"; MT5_PASSWORD="${MT5_LIVE_PASSWORD:-}"
      else
        MT5_LOGIN="${MT5_DEMO_LOGIN:-}"; MT5_SERVER="${MT5_DEMO_SERVER:-}"; MT5_PASSWORD="${MT5_DEMO_PASSWORD:-}"
      fi
    fi
    _var="MT5_${BROKER}_${MODE_UP}_LOGIN"
    [ -n "$MT5_LOGIN" ] || MT5_LOGIN="${!_var:-}"
    _var="MT5_${BROKER}_${MODE_UP}_SERVER"
    [ -n "$MT5_SERVER" ] || MT5_SERVER="${!_var:-}"
    _var="MT5_${BROKER}_${MODE_UP}_PASSWORD"
    [ -n "$MT5_PASSWORD" ] || MT5_PASSWORD="${!_var:-}"
    unset _var
    if [ "${SKIP_MT5:-0}" != "1" ] && { [ -z "$MT5_LOGIN" ] || [ -z "$MT5_SERVER" ] || [ -z "$MT5_PASSWORD" ]; }; then
      echo "ERROR: $MODE_UP credentials missing for $BROKER — set .data/secrets/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-$(printf '%s' "$MODE_UP" | tr 'A-Z' 'a-z').ini with LOGIN/SERVER/PASSWORD, or MT5_${BROKER}_${MODE_UP}_LOGIN / _SERVER / _PASSWORD." >&2
      exit 2
    fi
    # Deriv is the only brand with a known default server name.
    if [ -z "$MT5_SERVER" ] && [ "$BROKER" = "DERIV" ]; then
      [ "$MODE_UP" = "LIVE" ] && MT5_SERVER="Deriv-Live" || MT5_SERVER="Deriv-Demo"
    fi
    export MT5_LOGIN MT5_SERVER MT5_PASSWORD
  fi
fi
export MT5_BROKER="$BROKER"
# A zero-balance LIVE account must never place an order. The EA still scans
# every Market Watch symbol; set MT5_SCAN_ONLY=0 only after the account is
# funded and the owner explicitly wants live execution.
if [ "$MODE_UP" = "LIVE" ]; then
  export MT5_SCAN_ONLY="${MT5_SCAN_ONLY:-1}"
fi
# Remember the real broker/mode so proof.sh and the studio-start hook do not
# fall back to DERIV while EXNESS is the terminal that is actually running.
mkdir -p "$RUN"
printf '%s\n' "$BROKER" > "$RUN/active_broker"
printf '%s\n' "$MODE_UP" > "$RUN/active_mode"
# Lower-case broker name for the one install-log path below.
LOWER_SUB="$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')"

# The folder that really holds this broker's terminal. The installer may have
# ignored /path: and written "MetaTrader 5"; the log path must follow the
# terminal that was really installed, never a folder that is not there.
broker_terminal_dir() {
  mt5_broker_installed_dir "$BROKER" 2>/dev/null || true
}

# Proof of a login, read from this broker's own terminal log. A missing
# login/server must never fall back to "any authorized line": that made an
# EXNESS run with no secret file print READY using an old DERIV line.
broker_log_files() {
  local dir="$1" d sub f base
  {
    # Only this broker's terminal. The old scan read every Program/logs file,
    # so an HFM MetaEditor log was reported as the DERIV terminal log.
    for d in "$dir"; do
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

ea_claim_path() {
  local dir profile claim
  profile="$DATA/runtime/ea_file_bridge.json"
  if [ -s "$profile" ]; then
    claim="$(grep -o '"claim_path": *"[^"]*"' "$profile" 2>/dev/null | head -1 | cut -d'"' -f4 || true)"
    [ -n "$claim" ] && { printf '%s\n' "$claim"; return 0; }
  fi
  dir="$(broker_terminal_dir)"
  [ -n "$dir" ] || return 1
  printf '%s\n' "$dir/MQL5/Files/destinedfx_claim.json"
}

ea_command_path() {
  local dir profile command
  profile="$DATA/runtime/ea_file_bridge.json"
  if [ -s "$profile" ]; then
    command="$(grep -o '"command_path": *"[^"]*"' "$profile" 2>/dev/null | head -1 | cut -d'"' -f4 || true)"
    [ -n "$command" ] && { printf '%s\n' "$command"; return 0; }
  fi
  dir="$(broker_terminal_dir)"
  [ -n "$dir" ] || return 1
  printf '%s\n' "$dir/MQL5/Files/destinedfx_command.json"
}

claim_trade_fields() {
  local path="$1"
  "${PYTHON_BIN:-python3}" - "$path" 2>/dev/null <<'PY_CLAIM_TRADE'
import json, sys
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    raise SystemExit(1)
def flag(key):
    value = d.get(key)
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value).strip().lower() if value is not None else "unknown"
print("%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s" % (
    flag("trading_enabled"), flag("trade_allowed"),
    flag("terminal_trade_allowed"), flag("mql_trade_allowed"),
    flag("account_trade_allowed"), flag("account_trade_expert"),
    str(d.get("symbol_trade_mode", "unknown")), flag("ea_trade_allowed"),
    flag("connected"), flag("mode_match"),
    str(d.get("actual_mode", "unknown")).strip().upper() or "unknown"))
PY_CLAIM_TRADE
}

ea_queue_trading_enable() {
  local command="$1"
  mkdir -p "$(dirname "$command")" 2>/dev/null || return 1
  "${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/ea_trade_enable.py" "$command"
}

trade_block_reason() {
  _TRADE_FALSE_FLAGS=""
  _TRADE_FIX=""
  _trade_add_false() {
    [ "$1" = "false" ] || return 0
    _TRADE_FALSE_FLAGS="${_TRADE_FALSE_FLAGS:+$_TRADE_FALSE_FLAGS,}$2=false"
  }
  _trade_add_fix() {
    case "$_TRADE_FIX" in
      *"$1"*) ;;
      *) _TRADE_FIX="${_TRADE_FIX:+$_TRADE_FIX; }$1" ;;
    esac
  }
  _trade_add_false "$_EA_TRADE_ENABLED" trading_enabled
  _trade_add_false "$_EA_TERMINAL_TRADE_ALLOWED" terminal_trade_allowed
  _trade_add_false "$_EA_MQL_TRADE_ALLOWED" mql_trade_allowed
  _trade_add_false "$_EA_ACCOUNT_TRADE_ALLOWED" account_trade_allowed
  _trade_add_false "$_EA_ACCOUNT_TRADE_EXPERT" account_trade_expert
  _trade_add_false "$_EA_MODE_MATCH" mode_match
  case "$_TRADE_FALSE_FLAGS" in
    *trading_enabled=false*) _trade_add_fix "send ENABLE_TRADING (drive.sh does this)" ;;
  esac
  case "$_TRADE_FALSE_FLAGS" in
    *terminal_trade_allowed=false*) _trade_add_fix "click AutoTrading in MT5 so the terminal trade button is green" ;;
  esac
  case "$_TRADE_FALSE_FLAGS" in
    *mql_trade_allowed=false*) _trade_add_fix "enable AutoTrading and Expert Advisors in MT5" ;;
  esac
  case "$_TRADE_FALSE_FLAGS" in
    *account_trade_allowed=false*) _trade_add_fix "check MT5 connection; if connected, use a trade-enabled account (not an investor password) and ask the broker to re-enable trading" ;;
  esac
  case "$_TRADE_FALSE_FLAGS" in
    *account_trade_expert=false*) _trade_add_fix "ask the broker to enable automated trading for this account at the trade server (server-side); a local AutoTrading toggle cannot change ACCOUNT_TRADE_EXPERT" ;;
  esac
  if [ "$_EA_TERMINAL_CONNECTED" = "false" ]; then
    _trade_add_fix "wait for MT5 to connect to the broker (connected=false)"
  fi
  case "$_TRADE_FALSE_FLAGS" in
    *mode_match=false*) _trade_add_fix "use the matching DEMO/LIVE login and server; actual_mode=${_EA_ACTUAL_MODE:-unknown}" ;;
  esac
  [ -n "$_TRADE_FALSE_FLAGS" ] || _TRADE_FIX="trade_allowed=false but all named flags are true; inspect the EA claim formula"
  _TRADE_FLAGS="trading_enabled=${_EA_TRADE_ENABLED:-unknown} terminal=${_EA_TERMINAL_TRADE_ALLOWED:-unknown} mql=${_EA_MQL_TRADE_ALLOWED:-unknown} account=${_EA_ACCOUNT_TRADE_ALLOWED:-unknown} expert=${_EA_ACCOUNT_TRADE_EXPERT:-unknown} mode_match=${_EA_MODE_MATCH:-unknown} actual_mode=${_EA_ACTUAL_MODE:-unknown} symbol_trade_mode=${_EA_SYMBOL_TRADE_MODE:-unknown} ea_trade_allowed=${_EA_EA_TRADE_ALLOWED:-unknown} connected=${_EA_TERMINAL_CONNECTED:-unknown}"
}

ea_wait_trading_enabled() {
  local claim="$1" timeout="${EA_TRADING_ENABLE_TIMEOUT:-30}" deadline fields attempt=0
  local enabled allowed terminal mql account expert symbol_mode ea_allowed connected mode_match actual_mode
  deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    attempt=$((attempt + 1))
    fields="$(claim_trade_fields "$claim" 2>/dev/null || true)"
    if [ -n "$fields" ]; then
      IFS='|' read -r enabled allowed terminal mql account expert symbol_mode ea_allowed connected mode_match actual_mode <<EOF
$fields
EOF
      printf 'EA_TRADING_ENABLE: poll attempt=%d trading_enabled=%s trade_allowed=%s terminal_trade_allowed=%s mql_trade_allowed=%s account_trade_allowed=%s account_trade_expert=%s symbol_trade_mode=%s ea_trade_allowed=%s connected=%s\n' \
        "$attempt" "$enabled" "$allowed" "$terminal" "$mql" "$account" "$expert" "$symbol_mode" "$ea_allowed" "$connected"
      if [ "$enabled" = "true" ] && [ "$allowed" = "true" ]; then
        return 0
      fi
    else
      printf 'EA_TRADING_ENABLE: poll attempt=%d claim=unreadable\n' "$attempt"
    fi
    sleep 1
  done
  fields="$(claim_trade_fields "$claim" 2>/dev/null || true)"
  enabled="unknown"; allowed="unknown"; terminal="unknown"; mql="unknown"
  account="unknown"; expert="unknown"; symbol_mode="unknown"; ea_allowed="unknown"; connected="unknown"; mode_match="unknown"; actual_mode="unknown"
  if [ -n "$fields" ]; then
    IFS='|' read -r enabled allowed terminal mql account expert symbol_mode ea_allowed connected mode_match actual_mode <<EOF
$fields
EOF
  fi
  printf 'EA_TRADING_ENABLE: NO acknowledgement after %d polls trading_enabled=%s trade_allowed=%s terminal_trade_allowed=%s mql_trade_allowed=%s account_trade_allowed=%s account_trade_expert=%s symbol_trade_mode=%s ea_trade_allowed=%s connected=%s\n' \
    "$attempt" "$enabled" "$allowed" "$terminal" "$mql" "$account" "$expert" "$symbol_mode" "$ea_allowed" "$connected"
  return 1
}

run_log_text() {
  local baseline="$DATA/runtime/mt5_log_baseline" f off size
  [ -s "$baseline" ] || return 0
  while IFS=$'\t' read -r off f; do
    [ -n "$f" ] && [ -f "$f" ] || continue
    size="$(stat -c %s "$f" 2>/dev/null || echo 0)"
    case "$off" in ''|*[!0-9]*) off=0 ;; esac
    if [ "$size" -ge "$off" ]; then
      tail -c "+$((off + 1))" "$f" 2>/dev/null | tr -d '\0' || true
    else
      tr -d '\0' < "$f" 2>/dev/null || true
    fi
  done < "$baseline"
  # A log file created after the baseline is current-run only.
  while IFS= read -r f; do
    [ -n "$f" ] && [ -f "$f" ] || continue
    grep -qF "$f" "$baseline" && continue
    tr -d '\0' < "$f" 2>/dev/null || true
  done <<EOF
$(broker_log_files "$(broker_terminal_dir 2>/dev/null || true)")
EOF
}

algo_disabled_line() {
  local line
  line="$(run_log_text | grep -aiE 'automated trading is disabled|automated trading disabled|autotrading disabled' | tail -n 1 || true)"
  [ -n "$line" ] || return 1
  printf '%s\n' "$(printf '%s' "$line" | sed 's/^[[:space:]]*//')"
}

ea_log_last() {
  run_log_text | grep -aE 'DestinedFXTraderEA|EA_ALIVE|EA_INIT_OK|EA_MODE_WARNING|EA_CONFIG_INVALID|CLAIM_REFRESH|INIT_FAILED|INIT_PARAMETERS_INCORRECT|ExpertRemove' | tail -n 3 || true
}

ea_log_tail() {
  run_log_text | grep -aiE 'DestinedFXTraderEA|EA_ALIVE|EA_INIT_OK|EA_MODE_WARNING|EA_CONFIG_INVALID|CLAIM_REFRESH|MODE CONFLICT|INIT_FAILED|INIT_PARAMETERS_INCORRECT|ExpertRemove|removed' | tail -n 25 || true
}

ea_removal_line() {
  run_log_text | grep -aiE 'DestinedFXTraderEA.*(removed|ExpertRemove)|ExpertRemove|INIT_FAILED|INIT_PARAMETERS_INCORRECT' | tail -n 1 || true
}

ea_claim_path_log() {
  run_log_text | sed -n 's/.*claim_path=//p' | tail -n 1 | sed 's/ claim_ts=.*$//' || true
}

claim_file_summary() {
  local path="$1" age content
  if [ -z "$path" ]; then
    printf 'exists=NO path=<none> age=<none> content=<none>'
    return
  fi
  if [ ! -s "$path" ]; then
    printf 'exists=NO path=%s age=<none> content=<none>' "$path"
    return
  fi
  age=$(( $(date +%s) - $(stat -c %Y "$path" 2>/dev/null || echo 0) ))
  content="$("${PYTHON_BIN:-python3}" - "$path" 2>/dev/null <<'PY_CLAIM'
import json, sys
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    print("unreadable")
    raise SystemExit
def flag(key):
    value = d.get(key, "?")
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value).strip().lower() if value is not None else "unknown"
print("login=%s server=%s mode=%s actual_mode=%s mode_match=%s broker=%s trade_allowed=%s trading_enabled=%s terminal_trade_allowed=%s mql_trade_allowed=%s account_trade_allowed=%s account_trade_expert=%s symbol_trade_mode=%s symbol_trade_mode_text=%s ea_trade_allowed=%s connected=%s" % (
    d.get("login", "?"), d.get("server", "?"), d.get("mode", "?"),
    d.get("actual_mode", "?"), flag("mode_match"), d.get("broker", "?"),
    flag("trade_allowed"), flag("trading_enabled"),
    flag("terminal_trade_allowed"), flag("mql_trade_allowed"),
    flag("account_trade_allowed"), flag("account_trade_expert"),
    d.get("symbol_trade_mode", "?"), d.get("symbol_trade_mode_text", "?"),
    flag("ea_trade_allowed"), flag("connected")))
PY_CLAIM
)"
  printf 'exists=YES path=%s age=%ss content=%s' "$path" "$age" "${content:-unreadable}"
}

claim_file_facts() {
  local path="$1"
  "${PYTHON_BIN:-python3}" - "$path" 2>/dev/null <<'PY_CLAIM_FACTS'
import json, sys, time
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    raise SystemExit(1)
try:
    age = int(time.time() - float(d.get("ts", 0)))
except (TypeError, ValueError):
    raise SystemExit(1)
print("%s|%s|%s|%s|%s|%s|%d" % (
    str(d.get("login", "")).strip(),
    str(d.get("server", "")).strip(),
    str(d.get("mode", "")).strip().upper(),
    str(d.get("broker", "")).strip().upper(),
    str(d.get("trade_allowed", "")).strip().lower(),
    "true" if d.get("connected") is True else "false",
    age,
))
PY_CLAIM_FACTS
}

claim_file_is_fresh_match() {
  local path="$1" expected_login="$2" expected_server="$3" expected_mode="$4" expected_broker="$5"
  local facts login server mode broker trade connected age
  facts="$(claim_file_facts "$path" 2>/dev/null || true)"
  [ -n "$facts" ] || return 1
  IFS='|' read -r login server mode broker trade connected age <<EOF
$facts
EOF
  case "$age" in ''|*[!0-9]*) return 1 ;; esac
  [ "$age" -ge -5 ] && [ "$age" -le 15 ] || return 1
  [ "$connected" = "true" ] || return 1
  [ "$login" = "$expected_login" ] || return 1
  [ "$server" = "$expected_server" ] || return 1
  [ "$mode" = "$expected_mode" ] || return 1
  [ "$broker" = "$expected_broker" ] || return 1
  printf '%s|%s|%s|%s|%s|%s\n' "$login" "$server" "$mode" "$broker" "$trade" "$connected"
}

apply_claim_connection_fallback() {
  local match
  match="$(claim_file_is_fresh_match "$_EA_CLAIM_PATH" "${_login:-}" "${_server:-}" "$MODE_UP" "$BROKER" 2>/dev/null || true)"
  [ -n "$match" ] || return 1
  IFS='|' read -r _EA_LOGIN _EA_SERVER _EA_MODE _EA_BROKER _EA_TRADE_ALLOWED _EA_CONNECTED <<EOF
$match
EOF
  _EA_OK=1
  _BRIDGE_STATE_STALE=1
  return 0
}

ea_claim_failure_reason() {
  local claim="$1" state="$2" age="$3" err="$4" login="$5" server="$6" via="$7" expected_login="$8" expected_server="$9" connected="${10:-}"
  if [ -z "$state" ]; then
    if [ -s "$claim" ]; then
      local mtime now age2
      mtime="$(stat -c %Y "$claim" 2>/dev/null || echo 0)"
      now="$(date +%s)"
      age2=$((now - mtime))
      if [ "$age2" -gt 15 ]; then
        printf 'claim file stale age=%ss at %s\n' "$age2" "$claim"
      else
        printf 'no host state; claim file age=%ss at %s\n' "$age2" "$claim"
      fi
    else
      printf 'no claim file at %s\n' "$claim"
    fi
    return
  fi
  if [ "$via" != "file" ]; then printf 'stale heartbeat cleared, no fresh claim file at %s (via=%s)\n' "$claim" "${via:-none}"; return; fi
  if [ -n "$err" ]; then printf '%s\n' "$err"; return; fi
  if [ "$connected" != "true" ]; then printf 'no fresh claim file at %s (connected=%s)\n' "$claim" "${connected:-unknown}"; return; fi
  if [ -z "$login" ] || [ -z "$server" ]; then printf 'stale heartbeat cleared, no fresh claim file at %s (login/server empty)\n' "$claim"; return; fi
  case "$age" in ''|*[!0-9]*) age=9999 ;; esac
  if [ "$age" -gt 15 ]; then printf 'claim file stale age=%ss at %s\n' "$age" "$claim"; return; fi
  if [ "$login" != "$expected_login" ] || [ "$server" != "$expected_server" ]; then
    printf 'claim mismatch expected=login=%s server=%s actual=login=%s server=%s at %s\n' \
      "$expected_login" "$expected_server" "$login" "$server" "$claim"
    return
  fi
  printf 'no fresh claim file at %s\n' "$claim"
}

ea_attached_proof() {
  local cfg ea line
  cfg="$WINEPREFIX/drive_c/destinedfx-$LOWER_SUB.ini"
  ea="$(grep -aiE '^Expert=' "$cfg" 2>/dev/null | tail -n 1 | cut -d= -f2- | tr -d '\r' || true)"
  ea="${ea:-DestinedFXTraderEA}"
  line="$(run_log_text | grep -aE 'DestinedFXTraderEA|FILE BRIDGE|OnInit|CLAIM START|CLAIMED|HEARTBEAT OK|claim failed|waiting for claim' | tail -n 1 || true)"
  [ -n "$line" ] || return 1
  printf '%s\n' "$(printf '%s' "$line" | sed 's/^[[:space:]]*//')"
}

ea_attach_failure_detail() {
  local dir cfg ea sym per par ex5 setf logf mt5_last bridge_last
  dir="$(broker_terminal_dir)"
  cfg="$WINEPREFIX/drive_c/destinedfx-$LOWER_SUB.ini"
  ea=""; sym=""; per=""; par=""
  if [ -f "$cfg" ]; then
    ea="$(grep -aiE '^Expert=' "$cfg" | tail -n 1 | cut -d= -f2- | tr -d '\r' || true)"
    sym="$(grep -aiE '^Symbol=' "$cfg" | tail -n 1 | cut -d= -f2- | tr -d '\r' || true)"
    per="$(grep -aiE '^Period=' "$cfg" | tail -n 1 | cut -d= -f2- | tr -d '\r' || true)"
    par="$(grep -aiE '^ExpertParameters=' "$cfg" | tail -n 1 | cut -d= -f2- | tr -d '\r' || true)"
  fi
  ex5="$dir/MQL5/Experts/${ea:-DestinedFXTraderEA}.ex5"
  setf="$dir/MQL5/Presets/${par:-destinedfx-$LOWER_SUB-$MODE_UP.set}"
  logf="$(broker_log_files "$dir" | while IFS= read -r _f; do
    [ -f "$_f" ] || continue
    _mt="$(stat -c %Y "$_f" 2>/dev/null || echo 0)"
    _run=0
    [ -s "$RUN/active_mode" ] && _run="$(stat -c %Y "$RUN/active_mode" 2>/dev/null || echo 0)"
    [ "$_mt" -ge "$_run" ] && printf '%s %s\n' "$_mt" "$_f"
  done | sort -n | tail -n 1 | cut -d' ' -f2-)"
  mt5_last="$(run_log_text | grep -aE "${ea:-DestinedFXTraderEA}|OnInit|claim failed|WebRequest|Expert|cannot load" | tail -n 3 || true)"
  bridge_last="$(grep -aE 'EA CONNECTED|/v1/terminal/claim|claim failed' "$LOGS/bridge.log" 2>/dev/null | tail -n 3 || true)"

  printf 'EA CONNECT DIAGNOSTIC: '
  if [ ! -s "$ex5" ]; then
    printf 'EA FILE MISSING OR EMPTY - %s\n' "$ex5"
  elif [ -z "$ea" ]; then
    printf 'CONFIG MISSING [StartUp] Expert - %s\n' "$cfg"
  elif [ -z "$mt5_last" ]; then
    printf 'EA DID NOT RUN - no OnInit/claim line in the MT5 log; chart/EA did not load\n'
  elif printf '%s\n' "$mt5_last" | grep -qai 'claim failed'; then
    printf 'CLAIM FAILED - %s\n' "$(printf '%s' "$mt5_last" | grep -ai 'claim failed' | tail -n 1 | sed 's/^[[:space:]]*//' | cut -c1-300)"
  elif printf '%s\n' "$mt5_last" | grep -qai 'OnInit'; then
    printf 'EA RAN BUT DID NOT HEARTBEAT - OnInit exists, no authenticated heartbeat\n'
  else
    printf 'NO FRESH HEARTBEAT - MT5 has no matching EA OnInit/claim line\n'
  fi
  printf '  config: %s\n' "$cfg"
  printf '  chart: Symbol=%s Period=%s Expert=%s ExpertParameters=%s\n' "${sym:-?}" "${per:-?}" "${ea:-?}" "${par:-?}"
  printf '  preset: %s (%s bytes)\n' "$setf" "$(stat -c%s "$setf" 2>/dev/null || echo 0)"
  printf '  ea: %s (%s bytes)\n' "$ex5" "$(stat -c%s "$ex5" 2>/dev/null || echo 0)"
  printf '  mt5_log: %s\n' "${logf:-none}"
  [ -n "$mt5_last" ] && printf '  mt5_last: %s\n' "$(printf '%s' "$mt5_last" | tr '\n' ' ' | cut -c1-500)"
  [ -n "$bridge_last" ] && printf '  bridge_last: %s\n' "$(printf '%s' "$bridge_last" | tr '\n' ' ' | cut -c1-500)"
  if printf '%s\n' "$bridge_last" | grep -q 'claim failed via=file'; then
    printf '  claim failed via=file reason=%s\n' "$(printf '%s\n' "$bridge_last" | grep -o 'claim failed via=file.*' | tail -n 1 | cut -c1-400)"
  fi
  printf '  next: %s\n' "if mt5_last is empty, the chart/EA never loaded; if claim failed via=file, that reason is the exact blocker."
}

broker_login_proof() {
  local login server connection
  login="$(broker_secret_field LOGIN || echo '')"
  server="$(broker_secret_field SERVER || echo '')"
  [ -n "$login" ] && [ -n "$server" ] || return 1
  connection="$(run_log_text | "${PYTHON_BIN:-python3}" "$ROOT/scripts/lightning/mt5_connection_proof.py" \
    --login "$login" --server "$server" 2>/dev/null || true)"
  printf '%s' "$connection" | grep -q '^MT5_CONNECTION: connected=true' || return 1
  printf '%s\n' "$connection"
}

ea_host_state() {
  local token_file token
  token_file="$ROOT/.data/secrets/WORKER_BOOTSTRAP_TOKEN"
  [ -s "$token_file" ] || return 1
  token="$(tr -d ' \r\n' < "$token_file")"
  curl -s -m 5 -H "X-DestinedFX-Host-Token: $token" \
    "http://127.0.0.1:$BRIDGE_PORT/v1/host/state?profile=${BROKER}_${MODE_UP}" 2>/dev/null || true
}

broker_secret_field() {
  local file field
  file="$(mt5_secret_file_for "$BROKER" "$MODE_UP" "$ROOT" || true)"
  [ -f "$file" ] || return 1
  # The login file may spell the keys LOGIN, MT5_LOGIN, ACCOUNT or USER.
  # The old single-key read printed "?" for a login that had worked.
  case "$1" in
    LOGIN) field="$(mt5_secret_value_any "$file" LOGIN MT5_LOGIN ACCOUNT USER || true)" ;;
    SERVER) field="$(mt5_secret_value_any "$file" SERVER MT5_SERVER || true)" ;;
    *) field="$(mt5_secret_value_any "$file" "$1" || true)" ;;
  esac
  [ -n "$field" ] || return 1
  printf '%s\n' "$field"
}

bridge_restart_for_run() {
  local terminal claim command login server head pid launcher
  terminal="$(broker_terminal_dir 2>/dev/null || true)"
  claim="$terminal/MQL5/Files/destinedfx_claim.json"
  command="$terminal/MQL5/Files/destinedfx_command.json"
  login="$(broker_secret_field LOGIN || true)"
  server="$(broker_secret_field SERVER || true)"
  head="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
  stop_bridge_by_port
  # Do not let a late listener keep the old process alive.
  pid="$(bridge_pid_on_port)"
  if [ -n "$pid" ]; then
    kill -9 "$pid" 2>/dev/null || true
    sleep 1
  fi
  nohup env \
    BROKER="$BROKER" MODE="$MODE_UP" \
    CLAIM_FILE_PATH="$claim" COMMAND_FILE_PATH="$command" \
    EXPECTED_LOGIN="$login" EXPECTED_SERVER="$server" \
    DESTINEDFX_FILE_BRIDGE_PROFILE="$DATA/runtime/ea_file_bridge.json" \
    "$ROOT/start_bridge_lightning.sh" >> "$LOGS/bridge.log" 2>&1 &
  launcher=$!
  write_pid bridge "$launcher"
  for _ in $(seq 1 60); do
    bridge_ok && break
    sleep 1
  done
  bridge_ok || return 1
  pid="$(bridge_pid_on_port)"
  if [ -z "$pid" ]; then
    echo "ERROR: the Bridge answered but its listener PID could not be verified." >&2
    return 1
  fi
  _code_mtime="$(stat -c %Y "$ROOT/bridge/file_bridge.py" 2>/dev/null || echo 0)"
  _pid_start="$(stat -c %Y "/proc/$pid" 2>/dev/null || echo 0)"
  if [ "$_pid_start" -gt 0 ] && [ "$_pid_start" -lt "$_code_mtime" ]; then
    echo "ERROR: Bridge pid $pid started before the current file_bridge.py; refusing to report it as restarted." >&2
    return 1
  fi
  if [ -r "/proc/$pid/environ" ]; then
    _proc_env="$(tr '\0' '\n' < "/proc/$pid/environ" 2>/dev/null || true)"
    for _want in "BROKER=$BROKER" "MODE=$MODE_UP" "CLAIM_FILE_PATH=$claim" \
                 "COMMAND_FILE_PATH=$command" "EXPECTED_LOGIN=$login" \
                 "EXPECTED_SERVER=$server"; do
      if ! printf '%s\n' "$_proc_env" | grep -qxF "$_want"; then
        echo "ERROR: Bridge pid $pid is missing env $_want; refusing to report it as restarted." >&2
        return 1
      fi
    done
  fi
  write_pid bridge "$pid"
  printf 'BRIDGE RESTARTED pid=%s broker=%s mode=%s claim=%s head=%s\n' \
    "$pid" "$BROKER" "$MODE_UP" "$claim" "$head"
  printf 'pid=%s broker=%s mode=%s claim=%s head=%s\n' \
    "$pid" "$BROKER" "$MODE_UP" "$claim" "$head" > "$DATA/runtime/bridge.active"
  return 0
}

if [ "$LIST_BROKERS" = "1" ]; then
  printf '%-8s %-10s %-12s %-12s %s\n' BROKER INSTALLED SERVERS.DAT LOGIN-FILE FOLDER
  for _b in $(mt5_broker_list); do
    if mt5_broker_installed "$_b"; then _inst="yes"; else _inst="no"; fi
    if mt5_broker_has_servers "$_b"; then _srv="yes"; else _srv="no"; fi
    _lf="none"
    for _m in DEMO LIVE; do
      _f="$(mt5_secret_file_for "$_b" "$_m" "$ROOT" || true)"
      if [ -f "$_f" ]; then _lf="yes ($_m)"; break; fi
    done
    printf '%-8s %-10s %-12s %-12s %s\n' "$_b" "$_inst" "$_srv" "$_lf" "C:\\Program Files\\$(mt5_broker_dir_name "$_b")"
  done
  printf '\nOnly the four brands above are accepted. Nothing was started.\n'
  exit 0
fi

# Clear proof state left by an earlier run. The EA writes a new claim file after
# the terminal starts, so a stale claim cannot be reported as connected.
rm -f "$RUN/mt5_login.proof" "$RUN/ea_claim.proof" "$RUN/ea_host_state.json" "$RUN/ea_heartbeat.state"
_claim_path="$(ea_claim_path 2>/dev/null || true)"
if [ -n "$_claim_path" ]; then
  rm -f "$_claim_path" "$_claim_path.tmp" "$_claim_path.bak"
fi
unset _claim_path

# Never start a terminal with the known stranger account, whatever the broker or mode.
_guard_login="$(broker_secret_field LOGIN || true)"
case "$_guard_login" in
  202933884)
    echo "ERROR: refusing blocked login $_guard_login. Put the owner's login in .data/secrets/$LOWER_SUB-$(printf '%s' "$MODE_UP" | tr 'A-Z' 'a-z').ini." >&2
    exit 2 ;;
esac
unset _guard_login

# FBS LIVE must come from the owner's file, never from a hard-coded account.
# Reject the two known stranger logins before any Bridge or MT5 process starts.
if [ "$BROKER" = "FBS" ] && [ "$MODE_UP" = "LIVE" ]; then
  _fbs_login="$(broker_secret_field LOGIN || true)"
  _fbs_server="$(broker_secret_field SERVER || true)"
  if [ -z "$_fbs_login" ] || [ -z "$_fbs_server" ]; then
    echo "ERROR: .data/secrets/fbs-live.ini must contain LOGIN and SERVER for FBS LIVE." >&2
    exit 2
  fi
  case "$_fbs_login" in
    492018695|202933884)
      echo "ERROR: refusing blocked login $_fbs_login. Use the owner's FBS-Real login from .data/secrets/fbs-live.ini." >&2
      exit 2 ;;
  esac
  echo "FBS LIVE source: .data/secrets/fbs-live.ini login=$_fbs_login server=$_fbs_server (password not printed)"
  unset _fbs_login _fbs_server
fi

# If anything exits before the final READY/FAILED line, print one plain
# sentence instead of dying silently. The Bridge/MT5 processes are not killed.
FINAL_LINE=0
_final_trap() {
  local rc=$?
  if [ "$FINAL_LINE" != "1" ]; then
    printf 'FAILED BECAUSE drive.sh exited unexpectedly (rc=%s) - log: %s\n' \
      "$rc" "$ROOT/.data/logs/lightning-run.log"
  fi
}
trap _final_trap EXIT

step() { printf '\n== %s ==\n' "$*"; }
ok()   { printf '   ok: %s\n' "$*"; }
warn() { printf '   note: %s\n' "$*"; }

chmod +x "$ROOT/drive.sh" "$ROOT"/*.sh "$ROOT/scripts/lightning/"*.sh "$ROOT/scripts/lightning/"*.py 2>/dev/null || true

step "1/8 Python and keys (no venv)"
NEED_SETUP=1
if [ "${FORCE_SETUP:-0}" != "1" ] && [ -s "$DATA/setup.ok" ] && bridge_python_ready; then
  NEED_SETUP=0
fi
if [ "$NEED_SETUP" = "1" ]; then
  "$ROOT/lightning_setup.sh" || { echo "ERROR: setup failed." >&2; exit 1; }
fi
PYTHON_BIN="$(bridge_python || true)"
export PYTHON_BIN
bridge_python_ready || { echo "ERROR: the Bridge Python packages are missing." >&2; exit 1; }
ok "python ready: $PYTHON_BIN"

if [ "${SKIP_VNC:-0}" != "1" ]; then
  step "2/8 Desktop: VNC, XFCE, noVNC"
  if [ "${FORCE_SETUP:-0}" = "1" ] || ! command -v vncserver >/dev/null 2>&1; then
    "$ROOT/scripts/lightning/setup_vnc.sh" || warn "desktop packages did not install; the Bridge still runs"
  else
    ok "desktop packages already installed"
  fi
else
  step "2/8 Desktop skipped"
fi

if [ "${SKIP_MT5:-0}" != "1" ]; then
  step "3/8 Wine and $BROKER MT5"
  WINEPREFIX_PATH="${WINEPREFIX:-$HOME/.wine}"
  # One terminal per broker: only the broker's own branded build carries its
  # server list in config/servers.dat. MT5 connects only to servers it
  # already knows, so a generic terminal can never log in to any broker.
  # shellcheck source=/dev/null
  . "$ROOT/scripts/lightning/mt5_terminal.sh"
  MT5_TERMINAL="$(broker_terminal_dir)"
  [ -n "$MT5_TERMINAL" ] && MT5_TERMINAL="$MT5_TERMINAL/terminal64.exe"
  # The Wine that must own the prefix. A plain wine on PATH next to staging is
  # the proven ghost window and install hang; never fall back to it silently.
  wine_launch_path_fix
  if WINE_BIN="$(wine_owned_bin)"; then
    export WINE_BIN
    ok "wine: $WINE_BIN ($("$WINE_BIN" --version 2>/dev/null || echo unknown))"
  else
    warn "no wine-staging found; the prefix must be used by /opt/wine-staging/bin/wine only"
  fi
  # The system packages MT5 needs. The 32-bit GnuTLS is the proven reason the
  # installer's own download stayed at 0.0 MB inside Wine, so it is checked
  # and installed here, before the install starts, with no click from anyone.
  if [ -f "$ROOT/scripts/lightning/install_mt5_deps.sh" ]; then
    bash "$ROOT/scripts/lightning/install_mt5_deps.sh" 2>&1 | sed 's/^/   /' || warn "the package check did not finish; the install continues"
  fi
  # Self-heal: a broken or wrongly owned prefix is backed up and rebuilt here,
  # in this same run, so the owner never has to start ./drive.sh again.
  if [ -e "$WINEPREFIX_PATH" ] && [ -n "$(ls -A "$WINEPREFIX_PATH" 2>/dev/null)" ]; then
    _owner="$(stat -c %u "$WINEPREFIX_PATH" 2>/dev/null || echo '')"
    _why=""
    if [ -n "$_owner" ] && [ "$_owner" != "$(id -u)" ]; then
      _why="the prefix is owned by uid $_owner but this run is uid $(id -u)"
    elif ! wine_prefix_ok "$WINEPREFIX_PATH"; then
      _why="$(wine_prefix_problem "$WINEPREFIX_PATH")"
    fi
    if [ -n "$_why" ]; then
      warn "Wine prefix is not usable: $_why"
      warn "whoami=$(whoami) uid=$(id -u)"
      ls -ld "$WINEPREFIX_PATH" 2>/dev/null | sed 's/^/   /' | while IFS= read -r _l; do warn "$_l"; done
      if wine_prefix_has_mt5 "$WINEPREFIX_PATH"; then
        # The prefix holds the real MT5 terminal. Never move it aside:
        # that is how the old runs made .wine.broken-* folders and lost
        # the working terminal. Repair it in place instead.
        warn "The prefix holds the MT5 terminal; repairing it in place and keeping all data"
        if repair_wine_prefix "$WINEPREFIX_PATH" "$LOGS/wineboot.log"; then
          ok "Wine prefix repaired in place; the install continues in this run"
        else
          warn "The prefix could not be repaired; see $LOGS/wineboot.log"
        fi
      else
        _backup="$WINEPREFIX_PATH.broken-$(date -u +%Y%m%d-%H%M%S)"
        if mv "$WINEPREFIX_PATH" "$_backup"; then
          ok "Backed up the broken prefix: $WINEPREFIX_PATH -> $_backup"
          if repair_wine_prefix "$WINEPREFIX_PATH" "$LOGS/wineboot.log"; then
            ok "Wine prefix rebuilt by itself; the install continues in this run"
          else
            warn "The prefix could not be rebuilt; see $LOGS/wineboot.log"
          fi
        else
          warn "Could not move $WINEPREFIX_PATH aside; the Wine setup below will try"
        fi
      fi
    fi
  fi
  # Full gate, not just "wine exists": wine32 must be present, the prefix
  # must really have syswow64/kernel32.dll, and wineboot must run. The old
  # check only asked whether terminal64.exe existed, so a broken prefix
  # (no syswow64, c0000135) passed silently and MT5 started as a ghost
  # process with no window while /health claimed all was well.
  if [ "${FORCE_SETUP:-0}" = "1" ] || ! wine_prefix_ok "$WINEPREFIX_PATH" || ! wine_prefix_is_staging "$WINEPREFIX_PATH"; then
    if [ "${FORCE_SETUP:-0}" != "1" ] && [ -e "$WINEPREFIX_PATH" ] && ! wine_prefix_ready "$WINEPREFIX_PATH"; then
      warn "Wine prefix is broken: $(wine_prefix_problem "$WINEPREFIX_PATH")"
      warn "setup_wine_mt5.sh will back it up to ~/.wine.broken.<date> and rebuild it by itself"
    fi
    if [ "${FORCE_SETUP:-0}" != "1" ] && wine_prefix_ready "$WINEPREFIX_PATH" && ! wine_prefix_is_staging "$WINEPREFIX_PATH"; then
      warn "Wine prefix is not wine-staging WoW64 (MT5 blank window). setup_wine_mt5.sh will rebuild it with staging."
    fi
    "$ROOT/scripts/lightning/setup_wine_mt5.sh" || warn "Wine setup did not finish; see .data/logs/wineboot.log"
  fi
  # One broker, one folder. This runs after the Wine setup too, so DERIV also
  # gets its own bounded install here and not only inside setup_wine_mt5.sh.
  # --force-reinstall deletes that broker folder and installs it clean.
  # terminal64.exe is the proof of an install. A broker label in servers.dat
  # is not required: MT5 fetches the broker .srv at the first login.
  _have_broker_servers=""
  if mt5_broker_has_servers "$BROKER"; then
    _have_broker_servers=1
  fi
  if [ "$FORCE_REINSTALL" = "1" ] || [ -z "$MT5_TERMINAL" ] || [ ! -f "$MT5_TERMINAL" ] || [ -z "$_have_broker_servers" ]; then
    if [ "$FORCE_REINSTALL" != "1" ] && [ -n "$MT5_TERMINAL" ] && [ -f "$MT5_TERMINAL" ] && [ -z "$_have_broker_servers" ]; then
      warn "The $BROKER terminal has no $BROKER server list; running the official installer to add it"
    elif [ "$FORCE_REINSTALL" != "1" ]; then
      warn "The $BROKER terminal is missing; installing the official one"
    fi
    MT5_FORCE_REINSTALL="$FORCE_REINSTALL" "$ROOT/scripts/lightning/setup_broker_mt5.sh" "$BROKER" \
      || warn "$BROKER MT5 install stopped; the lines above say why and what to paste back"
  else
    ok "Wine and $BROKER MT5 already installed with its server list"
  fi
  MT5_TERMINAL="$(broker_terminal_dir)"
  [ -n "$MT5_TERMINAL" ] && MT5_TERMINAL="$MT5_TERMINAL/terminal64.exe"
  if [ -n "$MT5_TERMINAL" ]; then ok "terminal folder: $(dirname "$MT5_TERMINAL")"; fi
  if mt5_broker_has_servers "$BROKER"; then
    ok "servers.dat: the official $BROKER server list is present"
  else
    ok "note: servers.dat has no $BROKER label yet; the terminal fetches it at the first login"
  fi
  # Final proof for this step: wineboot works and the terminal is there.
  if wine_prefix_ok "$WINEPREFIX_PATH" && wine_prefix_is_staging "$WINEPREFIX_PATH" && [ -f "$MT5_TERMINAL" ]; then
    ok "Wine check passed: wine-staging WoW64, syswow64/kernel32.dll present, wineboot runs, MT5 terminal present"
  else
    warn "Wine check FAILED: $(wine_prefix_problem "$WINEPREFIX_PATH")"
    warn "MT5 will not start as a ghost process; fix the cause above, then run ./drive.sh again"
  fi
else
  step "3/8 MT5 skipped"
fi

step "4/8 Bridge on port $BRIDGE_PORT"
# Low-memory warning: on this studio the code-server extensionHost can
# take about 10 GB of RAM and starve the Bridge (health times out).
FREE_KB="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo 2>/dev/null || true)"
case "$FREE_KB" in
  ''|*[!0-9]*) ;;
  *)
    if [ "$FREE_KB" -lt 1048576 ]; then
      warn "Low memory: less than 1 GB free now. The code-server extensionHost uses about 10 GB here; if the Bridge is slow or health times out, close unused editor windows/extensions first."
    else
      ok "memory free: $((FREE_KB / 1024)) MB available"
    fi
    ;;
esac
if bridge_restart_for_run; then
  ok "Bridge answers on $BRIDGE_PORT"
else
  echo "ERROR: the Bridge did not start. Last log lines:" >&2
  tail -n 20 "$LOGS/bridge.log" >&2 || true
  exit 1
fi

if [ "${SKIP_VNC:-0}" != "1" ]; then
  step "5/8 Desktop running: VNC $VNC_PORT, noVNC $NOVNC_PORT, MT5"
  start_vnc_bg
  touch "$RUN/vnc.started"
  # Wait for the noVNC HTTP page, not only the TCP port, so MT5 starts on a
  # desktop that can actually show it.
  for _ in $(seq 1 30); do
    ss -ltn 2>/dev/null | grep -q ":$NOVNC_PORT " && \
      curl -fsS --max-time 2 "http://127.0.0.1:$NOVNC_PORT/vnc.html" >/dev/null 2>&1 && break
    sleep 1
  done
  if [ "${SKIP_MT5:-0}" != "1" ]; then
    # When a login file/env exists, step 5b starts MT5 with the /config: file.
    # Starting it here first only creates a window that step 5b must kill.
    if [ -n "$(mt5_secret_file_for "$BROKER" "$MODE_UP" "$ROOT" 2>/dev/null || true)" ] || \
       { [ -n "${MT5_LOGIN:-}" ] && [ -n "${MT5_SERVER:-}" ] && [ -n "${MT5_PASSWORD:-}" ]; }; then
      ok "MT5 starts with the login config in step 5b"
    else
      start_mt5_bg
    fi
    touch "$RUN/mt5.started"
  fi
  ok "desktop started"
else
  step "5/8 Desktop skipped"
fi

# Step 5b: log MT5 in by itself from env (Demo or Live, by MT5_MODE).
# Passwords come only from env/.env (common.sh loads .env). Never printed,
# never logged. If the terminal runs without login, mt5_login.sh restarts it
# with the /config: file so no VNC click is needed.
_MT5_LOGIN_PROVEN=0
_MT5_LOGIN_PROOF_TEXT=""
_MT5_CONNECTION_TEXT=""
_MT5_AUTH_TS=""
if [ "${SKIP_MT5:-0}" != "1" ]; then
  step "5b/8 MT5 auto-login ($BROKER $MODE_UP)"
  if [ -n "$(mt5_secret_file_for "$BROKER" "$MODE_UP" "$ROOT" || true)" ] || { [ -n "${MT5_LOGIN:-}" ] && [ -n "${MT5_SERVER:-}" ] && [ -n "${MT5_PASSWORD:-}" ]; }; then
    _mt5_login_log="$LOGS/mt5-login-$LOWER_SUB-$MODE_UP.log"
    if MT5_RESTART=1 DISPLAY="${DISPLAY:-:1}" "$ROOT/scripts/lightning/mt5_login.sh" --broker "$BROKER" --mode "$MODE_UP" 2>&1 | tee "$_mt5_login_log"; then
      _MT5_LOGIN_PROVEN=1
      _MT5_LOGIN_PROOF_TEXT="$(grep -m1 '^MT5 LOGGED IN' "$_mt5_login_log" 2>/dev/null || true)"
      _MT5_CONNECTION_TEXT="$(grep -m1 '^MT5_CONNECTION:' "$_mt5_login_log" 2>/dev/null || true)"
      _MT5_AUTH_TS="$(grep -m1 '^MT5_CONNECTION_TS=' "$_mt5_login_log" 2>/dev/null | cut -d= -f2 || true)"
      case "$_MT5_AUTH_TS" in ''|*[!0-9]*) _MT5_AUTH_TS="$(date +%s)" ;; esac
      [ -n "$_MT5_LOGIN_PROOF_TEXT" ] || _MT5_LOGIN_PROOF_TEXT="mt5_login.sh exit 0 for $BROKER $MODE_UP"
      printf '%s\n' "$_MT5_LOGIN_PROOF_TEXT" > "$RUN/mt5_login.proof"
      ok "MT5 LOGGED IN: $(broker_secret_field LOGIN || printf '%s' "${MT5_LOGIN:-?}") @ $(broker_secret_field SERVER || printf '%s' "${MT5_SERVER:-?}") [$BROKER]"
    else
      _MT5_CONNECTION_TEXT="$(grep -m1 '^MT5_CONNECTION:' "$_mt5_login_log" 2>/dev/null || true)"
      warn "MT5 LOGIN: NOT PROVEN [$BROKER] — the message above and the $BROKER log say why"
    fi
  else
    warn "No login file for $BROKER $MODE_UP in .data/secrets. Nothing is guessed."
  fi
fi

step "6/8 Auto-pairing (keep-alive removed for Terms compliance)"
# REMOVED 2026-12-27: artificial-activity keep-alive/autowake/registrar loops deleted for host Terms compliance (no ping loop, no idle evasion). Boot startup of MT5/bridge is unaffected.
if ! pid_alive "$RUN/keepalive.pid"; then
  # REMOVED 2026-12-27: artificial-activity keep-alive/autowake/registrar loops deleted for host Terms compliance (no ping loop, no idle evasion). Boot startup of MT5/bridge is unaffected.
  write_pid keepalive $!
fi
ok "no keep-alive supervisors (Terms compliance)"

step "7/8 Public URL and works check"
# Build the real public URL from env (VSCODE_PROXY_URI, then the Lightning
# cloudspace host with studios.litng.ai, then the saved file). Never guess a
# host, and never trust a saved URL that does not resolve by DNS.
PUBLIC=""
if [ -s "$PUBLIC_URL_FILE" ]; then
  SAVED_URL="$(tr -d ' \n' < "$PUBLIC_URL_FILE")"
  if [ -n "$SAVED_URL" ] && public_url_resolves "$SAVED_URL"; then
    PUBLIC="${SAVED_URL%/}"
  fi
fi
if [ -z "$PUBLIC" ]; then
  PUBLIC="$(public_url_from_env || true)"
fi
PUBLIC_VALID=0
if [ -n "$PUBLIC" ]; then
  if public_url_resolves "$PUBLIC"; then
    PUBLIC_VALID=1
    save_public_url "$PUBLIC" || true
    ok "public URL (DNS resolves): $PUBLIC"
  else
    warn "public URL does not resolve by DNS: $PUBLIC. This URL is NOT usable yet."
  fi
else
  warn "public URL not detected yet; the studio proxy may still be starting"
fi

# Resume everything after a studio restart, without the user doing anything.
# Official Lightning hook first: ~/.lightning_studio/on_start.sh runs on every
# Studio start with NO terminal open. Then .bashrc/.studiorc as backup.
mkdir -p "$HOME/.lightning_studio" 2>/dev/null || true
HOOK_FILE="$HOME/.lightning_studio/on_start.sh"
if [ ! -f "$HOOK_FILE" ] || ! grep -qF "DESTINEDFX on_start" "$HOOK_FILE" 2>/dev/null; then
  {
    printf '#!/usr/bin/env bash\n'
    printf '# DESTINEDFX on_start: resume Bridge + registrar after Studio start. Idempotent.\n'
    printf 'ROOT="%s"\n' "$ROOT"
    printf 'if [ -x "$ROOT/on_studio_start.sh" ]; then\n'
    printf '  nohup "$ROOT/on_studio_start.sh" >> "$ROOT/.data/logs/studio-start.log" 2>&1 &\n'
    printf 'fi\n'
  } > "$HOOK_FILE.new" && chmod +x "$HOOK_FILE.new" && mv -f "$HOOK_FILE.new" "$HOOK_FILE" && ok "installed official Lightning on-start hook: $HOOK_FILE"
fi
HOOK="[ -x $ROOT/on_studio_start.sh ] && $ROOT/on_studio_start.sh >/dev/null 2>&1 || true"
for rc in "$HOME/.bashrc" "$HOME/.studiorc"; do
  [ -f "$rc" ] || : > "$rc"
  grep -qF "on_studio_start.sh" "$rc" 2>/dev/null || printf '\n# DestinedFX: resume the Bridge after a studio start\n%s\n' "$HOOK" >> "$rc"
done

# The app needs the URL once. Print it in a form that is easy to move to the phone.
# Only port 8000 is public on Lightning, so the desktop goes through the
# Bridge itself: PUBLIC/vnc/...  (Option 1). The old 6080 public link is
# kept only as a note below.
if [ -n "$PUBLIC" ]; then
  NOVNC_PUBLIC="${PUBLIC%/}/vnc/vnc.html?autoconnect=1&resize=scale"
  NOVNC_DIRECT="$(printf '%s' "$PUBLIC" | sed "s#^https://${BRIDGE_PORT}-#https://${NOVNC_PORT}-#")/vnc.html?autoconnect=1&resize=scale"
else
  NOVNC_PUBLIC="http://localhost:${BRIDGE_PORT}/vnc/vnc.html?autoconnect=1&resize=scale"
  NOVNC_DIRECT=""
fi

# Step 8: prove the desktop works. From inside the studio the public name
# often cannot resolve, so a curl to the public link proves nothing here.
# Check locally instead: the Bridge answers, the Bridge desktop proxy answers
# the local noVNC (127.0.0.1:$NOVNC_PORT), and the public URL host resolves
# by DNS. Do not print VNC NOT PUBLIC from an inside-Studio curl.
step "8/8 Works check: local Bridge, local desktop, public DNS"
PUBLIC_DNS=0
if [ -n "$PUBLIC" ] && public_url_resolves "$PUBLIC"; then
  PUBLIC_DNS=1
fi
if bridge_ok; then
  ok "local Bridge works: http://localhost:$BRIDGE_PORT/health -> 200"
else
  warn "local Bridge not answering: $(bridge_health | head -c 120)"
fi
if [ "${SKIP_VNC:-0}" != "1" ]; then
  VNC_HEALTH="$(curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/vnc/status" 2>/dev/null || true)"
  case "$VNC_HEALTH" in
    *'"reachable":true'*)
      ok "local desktop works through the Bridge: /vnc/status reachable:true (noVNC on 127.0.0.1:$NOVNC_PORT)" ;;
    *)
      warn "local desktop not reachable yet (/vnc/status). Local noVNC: http://localhost:$NOVNC_PORT/vnc.html | logs: $LOGS/vnc.log $LOGS/novnc.log"
      ;;
  esac
fi
if [ -n "$PUBLIC" ]; then
  if [ "$PUBLIC_VALID" = "1" ] && [ "$PUBLIC_DNS" = "1" ]; then
    ok "public URL host resolves by DNS: $PUBLIC"
  else
    warn "PUBLIC URL INVALID: $PUBLIC does not resolve by DNS from here. Do not use it yet."
  fi
fi

# Prove the MT5 window is real (not the 312x102 ghost) and health is fast.
if [ "${SKIP_MT5:-0}" != "1" ]; then
  if [ "${_MT5_LOGIN_PROVEN:-0}" = "1" ] || [ -n "$(broker_login_proof)" ]; then
    ok "MT5 login already proven; skipping the window wait."
  elif command -v xdotool >/dev/null 2>&1 && command -v xprop >/dev/null 2>&1; then
    # MT5 needs up to ~90 s to paint its first real frame on a cold start.
    # Wait for it here, so a re-run does not fail the proof just because the
    # window is still opening.
    _wl="$(broker_secret_field LOGIN || true)"
    _ws="$(broker_secret_field SERVER || true)"
    _wid=""
    for _try in $(seq 1 18); do
      _wid="$(DISPLAY="${DISPLAY:-:1}" xdotool search --all --class 'terminal64.exe' 2>/dev/null | head -1 || true)"
      [ -z "$_wid" ] && _wid="$(DISPLAY="${DISPLAY:-:1}" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
      if [ -n "$_wid" ]; then
        _title="$(DISPLAY="${DISPLAY:-:1}" xprop -id "$_wid" WM_NAME 2>/dev/null || true)"
        case "$_title" in *"Default IME"*|*"default ime"*) _wid="" ;; esac
      fi
      [ -n "$_wid" ] && break
      sleep 5
    done
    if [ -z "$_wid" ]; then
      for _c in $(DISPLAY="${DISPLAY:-:1}" xdotool search --all --onlyvisible '' 2>/dev/null || true); do
        _title="$(DISPLAY="${DISPLAY:-:1}" xprop -id "$_c" WM_NAME 2>/dev/null || true)"
        case "$_title" in *"Default IME"*|*"default ime"*) continue ;; esac
        if [ -n "$_wl" ] && [ -n "$_ws" ]; then
          case "$_title" in *MetaTrader*|*"$_wl"*"$_ws"*) ;; *) continue ;; esac
        else
          case "$_title" in *MetaTrader*) ;; *) continue ;; esac
        fi
        _g="$(DISPLAY="${DISPLAY:-:1}" xdotool "$_c" getwindowgeometry 2>/dev/null || true)"
        _wh="$(printf '%s\n' "$_g" | grep -oE '[0-9]+x[0-9]+' | head -1 || true)"
        _w="${_wh%%x*}"; _h="${_wh##*x}"
        case "$_w" in ''|*[!0-9]*) continue ;; esac
        case "$_h" in ''|*[!0-9]*) continue ;; esac
        if [ "$_w" -gt 400 ] && [ "$_h" -gt 200 ]; then _wid="$_c"; break; fi
      done
    fi
    if [ -n "$_wid" ]; then
      _title="$(DISPLAY="${DISPLAY:-:1}" xprop -id "$_wid" WM_NAME 2>/dev/null || true)"
      _geom="$(DISPLAY="${DISPLAY:-:1}" xdotool "$_wid" getwindowgeometry 2>/dev/null | grep -oE '[0-9]+x[0-9]+\+[0-9]+\+[0-9]+' | head -1 || true)"
      ok "MT5 window real: id=$_wid size=${_geom:-unknown} title=[$_title]"
      mkdir -p "$LOGS"
      DISPLAY="${DISPLAY:-:1}" xwd -silent -id "$_wid" -out "$LOGS/mt5-window.xwd" 2>/dev/null || true
      if [ -s "$LOGS/mt5-window.xwd" ]; then ok "MT5 screenshot saved: $LOGS/mt5-window.xwd"; fi
    else
      warn "MT5 window not found yet (no MetaTrader/login title; Default IME ignored). See $LOGS/mt5.log"
    fi
  fi
  if [ -s "$LOGS/mt5.log" ]; then ok "mt5.log non-empty ($(stat -c%s "$LOGS/mt5.log" 2>/dev/null || echo 0) bytes)"; else warn "mt5.log is empty ($LOGS/mt5.log)"; fi
fi
_HEALTH_T0="$(date +%s%3N 2>/dev/null || echo 0)"
_HEALTH_BODY="$(curl -s -m 3 "http://127.0.0.1:$BRIDGE_PORT/health" 2>/dev/null || true)"
_HEALTH_T1="$(date +%s%3N 2>/dev/null || echo 0)"
case "$_HEALTH_T0$_HEALTH_T1" in *[!0-9]*) ;; *) ok "health took $((_HEALTH_T1-_HEALTH_T0)) ms: $(printf '%s' "$_HEALTH_BODY" | grep -o '"wine_staging":[^,]*' | head -1) $(printf '%s' "$_HEALTH_BODY" | grep -o '"prefix_configured":[^,]*' | head -1) $(printf '%s' "$_HEALTH_BODY" | grep -o '"terminal_running":[^,]*' | head -1)" ;; esac
ok "Full proof any time: ./scripts/lightning/proof.sh"

if [ -n "$PUBLIC" ] && [ "${PUBLIC_VALID:-0}" = "1" ]; then
  _app_encode() {
    "${PYTHON_BIN:-python3}" -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$1"
  }
  _app_pair_json="$(curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/v1/pairing/auto" 2>/dev/null || true)"
  _app_pair_token="$(printf '%s' "$_app_pair_json" | "${PYTHON_BIN:-python3}" -c 'import sys,json; print(json.load(sys.stdin).get("pairing_token",""))' 2>/dev/null || true)"
  _app_login="$(broker_secret_field LOGIN 2>/dev/null || true)"
  _app_server="$(broker_secret_field SERVER 2>/dev/null || true)"
  APP_LINK="destinedfx://pair?url=$(_app_encode "$PUBLIC")&token=$(_app_encode "$_app_pair_token")&broker=${BROKER}&mode=${MODE_UP}&login=${_app_login}&server=$(_app_encode "$_app_server")"
  printf '%s\n' "$APP_LINK" > "$DATA/bridge_link.txt"
  chmod 600 "$DATA/bridge_link.txt" 2>/dev/null || true
fi

# Broker login state first. Never print FAILED BECAUSE after READY.
_MT5_LOGIN_OK=0
_proof=""
_login="$(broker_secret_field LOGIN || echo '')"
_server="$(broker_secret_field SERVER || echo '')"
if [ "${SKIP_MT5:-0}" = "1" ]; then
  _MT5_LOGIN_OK=1
elif [ "${_MT5_LOGIN_PROVEN:-0}" = "1" ]; then
  _MT5_LOGIN_OK=1
  _proof="${_MT5_LOGIN_PROOF_TEXT:-mt5_login.sh exit 0}"
  printf 'MT5 LOGGED IN - %s %s - %s @ %s\n' "$BROKER" "$MODE_UP" "${_login:-?}" "${_server:-?}"
  printf 'Proof (MT5): %s\n' "$(printf '%s' "$_proof" | sed 's/^[[:space:]]*//' | cut -c1-300)"
elif _proof="$(broker_login_proof)"; then
  _MT5_LOGIN_OK=1
  printf 'MT5 LOGGED IN - %s %s - %s @ %s\n' "$BROKER" "$MODE_UP" "${_login:-?}" "${_server:-?}"
  printf 'Proof (MT5): %s\n' "$(printf '%s' "$_proof" | sed 's/^[[:space:]]*//' | cut -c1-300)"
elif [ -z "$(broker_terminal_dir)" ]; then
  printf 'FAILED BECAUSE no %s terminal is installed - log: %s\n' "$BROKER" "$LOGS/$LOWER_SUB-mt5-install.log"
elif ! mt5_secret_file_for "$BROKER" "$MODE_UP" "$ROOT" >/dev/null 2>&1; then
  printf 'FAILED BECAUSE no %s %s login file: set MT5_%s_%s_LOGIN, MT5_%s_%s_SERVER and MT5_%s_%s_PASSWORD, or make .data/secrets/%s-%s.ini - log: %s\n' \
    "$BROKER" "$MODE_UP" "$BROKER" "$MODE_UP" "$BROKER" "$MODE_UP" "$BROKER" "$MODE_UP" "${LOWER_SUB}" "$(printf '%s' "$MODE_UP" | tr 'A-Z' 'a-z')" "$LOGS/$LOWER_SUB-mt5-install.log"
else
  printf 'FAILED BECAUSE the %s terminal did not confirm the %s login - log: %s\n' "$BROKER" "$MODE_UP" "$LOGS/$LOWER_SUB-mt5-install.log"
fi

_EA_OK=0
_EA_STATE=""
_EA_AGE=""
_EA_ERR=""
_EA_STATE_LOGIN=""
_EA_STATE_SERVER=""
_EA_CONNECTED=""
_EA_VIA=""
_EA_TRADE_ALLOWED=""
_EA_TRADE_ENABLED=""
_EA_TERMINAL_TRADE_ALLOWED=""
_EA_MQL_TRADE_ALLOWED=""
_EA_ACCOUNT_TRADE_ALLOWED=""
_EA_ACCOUNT_TRADE_EXPERT=""
_EA_SYMBOL_TRADE_MODE=""
_EA_EA_TRADE_ALLOWED=""
_EA_TERMINAL_CONNECTED=""
_EA_MODE_MATCH=""
_EA_ACTUAL_MODE=""
_EA_CLAIM_FRESH_GATE=0
_EA_CLAIM_STALE_REASON=""
_EA_CLAIM_FRESH_LINE=""
_EA_LAST_TICK=""
_EA_LAST_CLAIM_TS=""
_EA_STALE_COUNT=0
_EA_REATTACHED=0
_EA_STALE_REATTACH_POLLS="${EA_STALE_REATTACH_POLLS:-2}"
case "$_EA_STALE_REATTACH_POLLS" in ''|*[!0-9]*|0) _EA_STALE_REATTACH_POLLS=2 ;; esac
_BRIDGE_STATE_STALE=0
_EA_LOGIN=""
_EA_SERVER=""
_EA_MODE=""
_EA_BROKER=""
_EA_CLAIM_PATH="$(ea_claim_path 2>/dev/null || true)"
if [ "$_MT5_LOGIN_OK" = "1" ] && [ "${SKIP_MT5:-0}" != "1" ]; then
  _EA_WAIT_SECONDS="${EA_CONNECT_WAIT_SECONDS:-120}"
  case "$_EA_WAIT_SECONDS" in ''|*[!0-9]*) _EA_WAIT_SECONDS=120 ;; esac
  _EA_POLL_SECONDS="${EA_CONNECT_POLL_SECONDS:-10}"
  case "$_EA_POLL_SECONDS" in ''|*[!0-9]*|0) _EA_POLL_SECONDS=10 ;; esac
  _EA_POLL_ATTEMPTS=$(( (_EA_WAIT_SECONDS + _EA_POLL_SECONDS - 1) / _EA_POLL_SECONDS ))
  [ "$_EA_POLL_ATTEMPTS" -gt 0 ] || _EA_POLL_ATTEMPTS=1
  for _ea_attempt in 1 2; do
    for _try in $(seq 1 "$_EA_POLL_ATTEMPTS"); do
      _EA_STATE="$(ea_host_state || true)"
      # A 404/error body is not host state. Treat it as no claim file, not as a
      # stale heartbeat from an earlier run.
      printf '%s' "$_EA_STATE" | grep -q '"connected"' || _EA_STATE=""
      _EA_AGE="$(printf '%s' "$_EA_STATE" | grep -o '"heartbeat_age_seconds": *[-0-9]*' | head -1 | sed 's/.*: *//')"
      _EA_ERR="$(printf '%s' "$_EA_STATE" | grep -o '"last_error": *"[^"]*"' | head -1 | cut -d'"' -f4)"
      _EA_STATE_LOGIN="$(printf '%s' "$_EA_STATE" | grep -o '"login": *"[^"]*"' | head -1 | cut -d'"' -f4)"
      _EA_STATE_SERVER="$(printf '%s' "$_EA_STATE" | grep -o '"server": *"[^"]*"' | head -1 | cut -d'"' -f4)"
      _EA_CONNECTED="$(printf '%s' "$_EA_STATE" | grep -o '"connected": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_VIA="$(printf '%s' "$_EA_STATE" | grep -o '"via": *"[^"]*"' | head -1 | cut -d'"' -f4)"
      _EA_TRADE_ALLOWED="$(printf '%s' "$_EA_STATE" | grep -o '"trade_allowed": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_CLAIM_TS="$(printf '%s' "$_EA_STATE" | grep -o '"claim_ts": *[-0-9]*' | head -1 | sed 's/.*: *//')"
      _EA_CLAIM_TS_GMT="$(printf '%s' "$_EA_STATE" | grep -o '"claim_ts_gmt": *[-0-9]*' | head -1 | sed 's/.*: *//')"
      _EA_TICK="$(printf '%s' "$_EA_STATE" | grep -o '"tick_count": *[-0-9]*' | head -1 | sed 's/.*: *//')"
      _EA_ACCOUNT_ALLOWED="$(printf '%s' "$_EA_STATE" | grep -o '"account_trade_allowed": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_ACCOUNT_EXPERT="$(printf '%s' "$_EA_STATE" | grep -o '"account_trade_expert": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_TERMINAL_ALLOWED="$(printf '%s' "$_EA_STATE" | grep -o '"terminal_trade_allowed": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_MQL_ALLOWED="$(printf '%s' "$_EA_STATE" | grep -o '"mql_trade_allowed": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_MODE_MATCH="$(printf '%s' "$_EA_STATE" | grep -o '"mode_match": *[a-z]*' | head -1 | sed 's/.*: *//')"
      _EA_ACTUAL_MODE="$(printf '%s' "$_EA_STATE" | grep -o '"actual_mode": *"[^"]*"' | head -1 | cut -d'"' -f4)"
      case "$_EA_AGE" in ''|*[!0-9]*) _EA_AGE=9999 ;; esac
      case "$_EA_CLAIM_TS" in ''|*[!0-9]*) _EA_CLAIM_TS="" ;; esac
      case "$_EA_CLAIM_TS_GMT" in ''|*[!0-9]*) _EA_CLAIM_TS_GMT="" ;; esac
      case "$_EA_TICK" in ''|*[!0-9]*) _EA_TICK="" ;; esac
      _EA_CLAIM_MTIME=0
      [ -n "$_EA_CLAIM_PATH" ] && _EA_CLAIM_MTIME="$(stat -c %Y "$_EA_CLAIM_PATH" 2>/dev/null || echo 0)"
      case "$_EA_CLAIM_MTIME" in ''|*[!0-9]*) _EA_CLAIM_MTIME=0 ;; esac
      _EA_STALE=""
      if [ -z "$_EA_STATE" ]; then
        _EA_STALE="no host state"
      elif [ "$_EA_AGE" -gt 10 ]; then
        _EA_STALE="claim age ${_EA_AGE}s > 10s"
      elif [ -z "$_EA_CLAIM_TS" ]; then
        _EA_STALE="claim_ts missing"
      elif [ -z "$_EA_TICK" ] || [ "$_EA_TICK" = "0" ]; then
        _EA_STALE="tick_count missing"
      elif [ -n "${_MT5_AUTH_TS:-}" ] && [ "$_EA_CLAIM_MTIME" -lt $((_MT5_AUTH_TS - 5)) ]; then
        _EA_STALE="claim mtime $_EA_CLAIM_MTIME is older than authorization ${_MT5_AUTH_TS}"
      elif [ -n "$_EA_LAST_TICK" ] && [ "$_EA_TICK" = "$_EA_LAST_TICK" ] && [ "$_EA_CLAIM_TS" = "$_EA_LAST_CLAIM_TS" ]; then
        _EA_STALE="tick_count and claim_ts did not change"
      fi
      if [ -n "$_EA_STALE" ]; then
        _EA_STALE_COUNT=$((_EA_STALE_COUNT+1))
        _EA_CLAIM_STALE_REASON="$_EA_STALE"
        printf 'CLAIM_STALE: %s claim=%s mtime=%s auth_ts=%s\n' "$_EA_STALE" "${_EA_CLAIM_PATH:-none}" "$_EA_CLAIM_MTIME" "${_MT5_AUTH_TS:-none}"
      else
        _EA_STALE_COUNT=0
      fi
      printf 'CLAIM_POLL: attempt=%s connected=%s account_trade_allowed=%s account_trade_expert=%s trade_allowed=%s tick_count=%s claim_ts=%s age=%ss via=%s stale=%s\n' \
        "$_try" "${_EA_CONNECTED:-unknown}" "${_EA_ACCOUNT_ALLOWED:-unknown}" "${_EA_ACCOUNT_EXPERT:-unknown}" "${_EA_TRADE_ALLOWED:-unknown}" "${_EA_TICK:-none}" "${_EA_CLAIM_TS:-none}" "$_EA_AGE" "${_EA_VIA:-none}" "${_EA_STALE:-no}"
      if [ -z "$_EA_STALE" ] && [ "$_EA_CONNECTED" = "true" ] && [ "$_EA_VIA" = "file" ] \
         && [ -n "$_EA_STATE_LOGIN" ] && [ -n "$_EA_STATE_SERVER" ] \
         && [ "$_EA_STATE_LOGIN" = "${_login:-}" ] && [ "$_EA_STATE_SERVER" = "${_server:-}" ]; then
        _EA_OK=1
        _EA_LOGIN="$_EA_STATE_LOGIN"
        _EA_SERVER="$_EA_STATE_SERVER"
        _EA_MODE="$(printf '%s' "$_EA_STATE" | grep -o '"account_mode": *"[^"]*"' | head -1 | cut -d'"' -f4)"
        _EA_BROKER="$(printf '%s' "$_EA_STATE" | grep -o '"broker": *"[^"]*"' | head -1 | cut -d'"' -f4)"
        if [ "$_EA_ACCOUNT_ALLOWED" != "true" ] || [ "$_EA_ACCOUNT_EXPERT" != "true" ]; then
          _EA_CLAIM_FRESH_GATE=1
          _EA_CLAIM_FRESH_LINE="CLAIM_FRESH: connected=true account_trade_allowed=${_EA_ACCOUNT_ALLOWED:-unknown} account_trade_expert=${_EA_ACCOUNT_EXPERT:-unknown} claim_ts=${_EA_CLAIM_TS:-none} tick_count=${_EA_TICK:-none} login=${_EA_STATE_LOGIN} server=${_EA_STATE_SERVER}"
          printf '%s\n' "$_EA_CLAIM_FRESH_LINE"
        fi
        break
      fi
      if [ -n "$_EA_STALE" ]; then
        _EA_LAST_TICK=""
        _EA_LAST_CLAIM_TS=""
      else
        _EA_LAST_TICK="$_EA_TICK"
        _EA_LAST_CLAIM_TS="$_EA_CLAIM_TS"
      fi
      if [ "$_EA_STALE_COUNT" -ge "$_EA_STALE_REATTACH_POLLS" ] && [ "$_EA_REATTACHED" = "0" ] && [ "$_EA_OK" != "1" ]; then
        printf 'CLAIM_REATTACH: stale for %s poll(s); restarting MT5 with config once\n' "$_EA_STALE_COUNT"
        _EA_REATTACHED=1
        break
      fi
      [ "$_try" -lt "$_EA_POLL_ATTEMPTS" ] && sleep "$_EA_POLL_SECONDS"
    done
    [ "$_EA_OK" = "1" ] && break
    if [ "$_ea_attempt" = "1" ] && [ "${_MT5_LOGIN_PROVEN:-0}" = "1" ]; then
      printf 'CLAIM_RETRY: claim stale; retrying MT5 launch once with fresh config\n'
      _retry_log="$LOGS/mt5-login-retry-$LOWER_SUB-$MODE_UP.log"
      if MT5_RESTART=1 DISPLAY="${DISPLAY:-:1}" "$ROOT/scripts/lightning/mt5_login.sh" --broker "$BROKER" --mode "$MODE_UP" 2>&1 | tee "$_retry_log"; then
        _MT5_LOGIN_PROVEN=1
        _MT5_LOGIN_PROOF_TEXT="$(grep -m1 '^MT5 LOGGED IN' "$_retry_log" 2>/dev/null || true)"
        _MT5_CONNECTION_TEXT="$(grep -m1 '^MT5_CONNECTION:' "$_retry_log" 2>/dev/null || true)"
        _MT5_AUTH_TS="$(grep -m1 '^MT5_CONNECTION_TS=' "$_retry_log" 2>/dev/null | cut -d= -f2 || true)"
        case "$_MT5_AUTH_TS" in ''|*[!0-9]*) _MT5_AUTH_TS="$(date +%s)" ;; esac
        _EA_LAST_TICK=""
        _EA_LAST_CLAIM_TS=""
        _EA_STALE_COUNT=0
        _EA_POLL_ATTEMPTS="$_EA_STALE_REATTACH_POLLS"
        _EA_CLAIM_STALE_REASON=""
      else
        _MT5_LOGIN_PROVEN=0
        _MT5_CONNECTION_TEXT="$(grep -m1 '^MT5_CONNECTION:' "$_retry_log" 2>/dev/null || true)"
      fi
    fi
  done
  if [ "$_EA_OK" = "1" ]; then
    printf 'EA CONNECTED login=%s server=%s mode=%s broker=%s via=file\n' "$_EA_LOGIN" "$_EA_SERVER" "$_EA_MODE" "$_EA_BROKER"
  elif ! apply_claim_connection_fallback; then
    ea_attach_failure_detail
  fi
  if [ "$_EA_OK" = "1" ]; then
    _EA_COMMAND_PATH="$(ea_command_path 2>/dev/null || true)"
    if [ "$_EA_CLAIM_FRESH_GATE" = "1" ]; then
      printf 'EA_TRADING_ENABLE: SKIP reason=fresh-claim-account-gate account_trade_allowed=%s account_trade_expert=%s\n' "${_EA_ACCOUNT_ALLOWED:-unknown}" "${_EA_ACCOUNT_EXPERT:-unknown}"
    elif [ -n "$_EA_COMMAND_PATH" ] && ea_queue_trading_enable "$_EA_COMMAND_PATH"; then
      ea_wait_trading_enabled "$_EA_CLAIM_PATH" || true
    else
      printf 'EA_TRADING_ENABLE: NO queued reason=command path unavailable\n'
    fi
    _CLAIM_TRADE_FIELDS="$(claim_trade_fields "$_EA_CLAIM_PATH" 2>/dev/null || true)"
    if [ -n "$_CLAIM_TRADE_FIELDS" ]; then
      IFS='|' read -r _EA_TRADE_ENABLED _EA_TRADE_ALLOWED _EA_TERMINAL_TRADE_ALLOWED _EA_MQL_TRADE_ALLOWED _EA_ACCOUNT_TRADE_ALLOWED _EA_ACCOUNT_TRADE_EXPERT _EA_SYMBOL_TRADE_MODE _EA_EA_TRADE_ALLOWED _EA_TERMINAL_CONNECTED _EA_MODE_MATCH _EA_ACTUAL_MODE <<EOF
$_CLAIM_TRADE_FIELDS
EOF
    elif [ -z "$_EA_TRADE_ALLOWED" ]; then
      _CLAIM_FACTS="$(claim_file_facts "$_EA_CLAIM_PATH" 2>/dev/null || true)"
      if [ -n "$_CLAIM_FACTS" ]; then
        IFS='|' read -r _ _ _ _ _EA_TRADE_ALLOWED _EA_CONNECTED _ <<EOF
$_CLAIM_FACTS
EOF
      fi
    fi
  fi
fi

if [ "${SKIP_MT5:-0}" != "1" ]; then
  _ALGO_DISABLED_LINE="$(algo_disabled_line || true)"
  _ALGO_SEARCHED="$(awk -F'\t' '{print $2}' "$DATA/runtime/mt5_log_baseline" 2>/dev/null | paste -sd, -)"
  _LAUNCH_EPOCH="$(cat "$DATA/runtime/mt5_launch_epoch" 2>/dev/null || true)"
  case "$_LAUNCH_EPOCH" in ''|*[!0-9]*) _LAUNCH_TS="unknown" ;; *) _LAUNCH_TS="$(date -u -d "@$_LAUNCH_EPOCH" '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || echo unknown)" ;; esac
  _ALGO_SOURCE_TS="$(printf '%s' "$_ALGO_DISABLED_LINE" | grep -oE '[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]+' | head -1 || true)"
  _EA_LOG_LAST="$(ea_log_last 2>/dev/null | tail -n 3 | awk '{printf "%s%s", sep, $0; sep=" | "} END{print ""}')"
  _CLAIM_SUMMARY="$(claim_file_summary "${_EA_CLAIM_PATH:-$(ea_claim_path 2>/dev/null || true)}")"
  if [ -n "$_ALGO_DISABLED_LINE" ]; then
    printf 'ALGO: automated_trading=DISABLED source=%s launch_ts=%s source_ts=%s\n' "$_ALGO_DISABLED_LINE" "$_LAUNCH_TS" "${_ALGO_SOURCE_TS:-none}"
  else
    printf 'ALGO: automated_trading=ENABLED source=none launch_ts=%s source_ts=none searched=%s\n' "$_LAUNCH_TS" "${_ALGO_SEARCHED:-<no baseline>}"
  fi
  printf 'CLAIM_FILE: %s\n' "$_CLAIM_SUMMARY"
  printf 'EA_LOG_LAST: %s\n' "${_EA_LOG_LAST:-<none>}"
  if [ "$_MT5_LOGIN_OK" = "1" ]; then
    printf 'MT5_LOGIN=YES login=%s server=%s mode=%s\n' "${_login:-?}" "${_server:-?}" "$MODE_UP"
  else
    printf 'MT5_LOGIN=NO reason=%s\n' "$(printf '%s' "${_proof:-no authorization line}" | head -1)"
  fi
  _ATTACHED_OK=0
  if _ATTACH_LINE="$(ea_attached_proof)"; then
    _ATTACHED_OK=1
    printf 'EA_ATTACHED=YES reason=%s\n' "$(printf '%s' "$_ATTACH_LINE" | sed 's/^[[:space:]]*//' | cut -c1-400)"
  elif [ -n "$_EA_CLAIM_PATH" ] && [ -s "$_EA_CLAIM_PATH" ]; then
    _CLAIM_AGE=$(( $(date +%s) - $(stat -c %Y "$_EA_CLAIM_PATH" 2>/dev/null || echo 0) ))
    if [ "$_CLAIM_AGE" -le 15 ]; then
      _ATTACHED_OK=1
      printf 'EA_ATTACHED=YES reason=claim file %s written age=%ss\n' "$_EA_CLAIM_PATH" "$_CLAIM_AGE"
    else
      printf 'EA_ATTACHED=NO reason=claim file stale age=%ss at %s\n' "$_CLAIM_AGE" "$_EA_CLAIM_PATH"
    fi
  else
    printf 'EA_ATTACHED=NO reason=no DestinedFXTraderEA OnInit/claim line in this launch (%s)\n' "${_ALGO_SEARCHED:-no baseline logs}"
  fi
  if [ "$_BRIDGE_STATE_STALE" = "1" ]; then
    printf 'BRIDGE_STATE_STALE via=%s claim_file_fresh=YES\n' "${_EA_VIA:-none}"
  fi
  _EA_CLAIM_PATH_EA="$(ea_claim_path_log)"
  printf 'CLAIM_PATH_DRIVE: %s\n' "${_EA_CLAIM_PATH:-none}"
  printf 'CLAIM_PATH_EA: %s\n' "${_EA_CLAIM_PATH_EA:-none}"
  if [ -n "$_EA_CLAIM_PATH_EA" ] && [ "$(printf '%s' "$_EA_CLAIM_PATH_EA" | sed 's#.*[\\/]##')" != "$(basename "$_EA_CLAIM_PATH" 2>/dev/null || true)" ]; then
    printf 'CLAIM_PATH_MISMATCH: EA and drive basenames differ\n'
  fi
  _EA_LOG_TAIL="$(ea_log_tail)"
  if [ -n "$_EA_LOG_TAIL" ]; then
    printf 'EA_LOG_TAIL:\n%s\n' "$_EA_LOG_TAIL"
  else
    printf 'EA_LOG_TAIL: <none>\n'
  fi
  _EA_REMOVAL="$(ea_removal_line)"
  if [ -n "$_EA_REMOVAL" ]; then
    printf 'EA_REMOVAL_REASON: %s\n' "$_EA_REMOVAL"
  fi
  if [ "$_EA_OK" = "1" ]; then
    printf 'EA_CONNECTED=YES reason=EA CONNECTED login=%s server=%s mode=%s broker=%s via=file\n' "$_EA_LOGIN" "$_EA_SERVER" "$_EA_MODE" "$_EA_BROKER"
  else
    [ -n "$_EA_CLAIM_STALE_REASON" ] && printf 'CLAIM_STALE: %s claim=%s auth_ts=%s\n' "$_EA_CLAIM_STALE_REASON" "${_EA_CLAIM_PATH:-none}" "${_MT5_AUTH_TS:-none}"
    _EA_WHY="$(ea_claim_failure_reason "$_EA_CLAIM_PATH" "$_EA_STATE" "$_EA_AGE" "$_EA_ERR" "$_EA_STATE_LOGIN" "$_EA_STATE_SERVER" "$_EA_VIA" "${_login:-}" "${_server:-}" "$_EA_CONNECTED")"
    printf 'EA_CONNECTED=NO reason=%s\n' "$_EA_WHY"
  fi
  if [ "$_EA_OK" = "1" ]; then
    case "$_EA_TRADE_ALLOWED" in
      true) printf 'TRADE_ALLOWED=YES reason=claim trade_allowed=true trading_enabled=true terminal=true mql=true account=true expert=true\n' ;;
      false)
        if [ "$_EA_CLAIM_FRESH_GATE" = "1" ]; then
          printf '%s\n' "$_EA_CLAIM_FRESH_LINE"
          printf 'TRADE_ALLOWED=NO reason=fresh-account-gate account_trade_allowed=%s account_trade_expert=%s claim_ts=%s tick_count=%s server=%s\n' \
            "${_EA_ACCOUNT_ALLOWED:-unknown}" "${_EA_ACCOUNT_EXPERT:-unknown}" "${_EA_CLAIM_TS:-none}" "${_EA_TICK:-none}" "${_EA_SERVER:-${_server:-unknown}}"
        else
          trade_block_reason
          printf 'TRADE_ALLOWED=NO reason=%s server=%s flags=%s fix=%s\n' \
            "${_TRADE_FALSE_FLAGS:-trade_allowed=false}" "${_EA_SERVER:-${_server:-unknown}}" "$_TRADE_FLAGS" "$_TRADE_FIX"
        fi
        ;;
      *) printf 'TRADE_ALLOWED=UNKNOWN reason=claim trade_allowed missing flags=%s\n' \
        "trading_enabled=${_EA_TRADE_ENABLED:-unknown} terminal=${_EA_TERMINAL_TRADE_ALLOWED:-unknown} mql=${_EA_MQL_TRADE_ALLOWED:-unknown} account=${_EA_ACCOUNT_TRADE_ALLOWED:-unknown} expert=${_EA_ACCOUNT_TRADE_EXPERT:-unknown}" ;;
    esac
  else
    printf 'TRADE_ALLOWED=UNKNOWN reason=EA is not connected\n'
  fi
fi

[ -n "${_MT5_CONNECTION_TEXT:-}" ] && printf '%s\n' "$_MT5_CONNECTION_TEXT"
printf '\n'
if [ "$_MT5_LOGIN_OK" != "1" ]; then
  printf 'NOT READY: MT5 login not proven; the Bridge stays up. See the MT5_CONNECTION line above.\n'
elif [ "${_ATTACHED_OK:-0}" != "1" ] || [ "$_EA_OK" != "1" ]; then
  if [ -n "$_EA_CLAIM_STALE_REASON" ]; then
    printf 'NOT READY: MT5 is connected but the EA claim is stale: %s. See CLAIM_STALE above.\n' "$_EA_CLAIM_STALE_REASON"
  else
    printf 'NOT READY: MT5 is connected but the EA claim is not connected. See CLAIM_POLL/EA_CONNECTED above.\n'
  fi
elif [ "$_EA_TRADE_ALLOWED" = "false" ] && [ "$_EA_CLAIM_FRESH_GATE" = "1" ]; then
  printf '%s\n' "$_EA_CLAIM_FRESH_LINE"
  printf 'NOT READY: fresh EA claim proves the account gate; account_trade_allowed=%s account_trade_expert=%s claim_ts=%s tick_count=%s. No stale-claim retry is claimed.\n' \
    "${_EA_ACCOUNT_ALLOWED:-unknown}" "${_EA_ACCOUNT_EXPERT:-unknown}" "${_EA_CLAIM_TS:-none}" "${_EA_TICK:-none}"
elif [ "$_EA_TRADE_ALLOWED" = "false" ]; then
  trade_block_reason
  printf 'NOT READY: trade blocked: %s server=%s fix=%s\n' \
    "${_TRADE_FALSE_FLAGS:-trade_allowed=false}" "${_EA_SERVER:-${_server:-unknown}}" "$_TRADE_FIX"
elif [ "${PUBLIC_VALID:-0}" = "1" ]; then
  if [ -n "${APP_LINK:-}" ]; then
    printf 'READY — Open this link: %s · App pairing link: %s\n' "$NOVNC_PUBLIC" "$APP_LINK"
    printf 'HTTPS fallback: %s\n' "$PUBLIC"
  else
    printf 'READY — Open this link: %s · App: open DestinedFX and paste the HTTPS fallback.\n' "$NOVNC_PUBLIC"
    printf 'HTTPS fallback: %s\n' "$PUBLIC"
  fi
  if [ -n "${NOVNC_DIRECT:-}" ]; then
    printf 'Old 6080 link (works only if this studio exposes port 6080): %s\n' "$NOVNC_DIRECT"
  fi
else
  printf 'PUBLIC URL INVALID — %s\n' "${PUBLIC:-<none yet>}"
  printf 'The public link above does not resolve by DNS from here, so it is not printed as READY.\n'
  printf 'Local checks passed above (Bridge + desktop). Set BRIDGE_PUBLIC_URL to the real URL, then run ./drive.sh again.\n'
fi
FINAL_LINE=1
