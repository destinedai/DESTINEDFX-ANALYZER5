#!/usr/bin/env bash
# Log one broker's MT5 terminal in by itself, with no VNC click.
#   ./scripts/lightning/mt5_login.sh --broker FBS --mode DEMO
#   ./scripts/lightning/mt5_login.sh --broker DERIV          (default)
#
# Credentials come from, in this order:
#   1. env: MT5_<BROKER>_<MODE>_LOGIN / _SERVER / _PASSWORD
#   2. .data/secrets/<file>.ini for that broker and mode (Broker= and Mode=,
#      or the brand and demo/live in the file name, or the server name)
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
mkdir -p "$SECRETS" "$LOGS"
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

BROKER="$(mt5_broker_norm "${BROKER_ARG:-${MT5_BROKER:-DERIV}}" || true)"
if [ -z "$BROKER" ]; then
  echo "ERROR: unknown broker '${BROKER_ARG:-${MT5_BROKER:-}}'. Use one of: $(mt5_broker_list | tr '\n' ' ')" >&2
  exit 2
fi
MODE="$(printf '%s' "${MODE_ARG:-${MT5_MODE:-DEMO}}" | tr 'a-z' 'A-Z')"
case "$MODE" in
  DEMO|TRIAL) MODE="DEMO" ;;
  LIVE|REAL) MODE="LIVE" ;;
  *) echo "ERROR: mode must be DEMO or LIVE." >&2; exit 2 ;;
esac

if [ -n "$ACCOUNT_ID" ] && [ -f "$ROOT/scripts/lightning/mt5_account_from_db.py" ]; then
  eval "$(python3 "$ROOT/scripts/lightning/mt5_account_from_db.py" "$ACCOUNT_ID" 2>/dev/null || true)"
fi

# 1) Env for this broker and mode, 2) the broker's secret file.
VAR="MT5_${BROKER}_${MODE}"
LOGIN="$(eval "printf '%s' \"\${${VAR}_LOGIN:-}\"")"
SERVER="$(eval "printf '%s' \"\${${VAR}_SERVER:-}\"")"
PASSWORD="$(eval "printf '%s' \"\${${VAR}_PASSWORD:-}\"")"
CERT_PASSWORD="$(eval "printf '%s' \"\${${VAR}_CERT_PASSWORD:-}\"")"
SECRET_FILE="$(mt5_secret_file_for "$BROKER" "$MODE" "$ROOT" || true)"
if [ -f "$SECRET_FILE" ]; then
  [ -n "$LOGIN" ] || LOGIN="$(mt5_secret_value "$SECRET_FILE" LOGIN || true)"
  [ -n "$SERVER" ] || SERVER="$(mt5_secret_value "$SECRET_FILE" SERVER || true)"
  [ -n "$PASSWORD" ] || PASSWORD="$(mt5_secret_value "$SECRET_FILE" PASSWORD || true)"
  [ -n "$CERT_PASSWORD" ] || CERT_PASSWORD="$(mt5_secret_value "$SECRET_FILE" CERTPASSWORD || true)"
fi

# No blind login: print exactly which value is missing, and where to put it.
if [ -z "$LOGIN" ] || [ -z "$PASSWORD" ] || [ -z "$SERVER" ]; then
  echo "MT5 LOGIN: NOT SET [$BROKER $MODE]"
  [ -n "$LOGIN" ] || echo "  missing: ${VAR}_LOGIN (the account number, digits only)"
  [ -n "$SERVER" ] || echo "  missing: ${VAR}_SERVER (for example Deriv-Demo)"
  [ -n "$PASSWORD" ] || echo "  missing: ${VAR}_PASSWORD"
  echo "  put them in .env, or in .data/secrets/${BROKER,,}-${MODE,,}.ini with Login= / Server= / Password=."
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

# The folder that really holds this broker's terminal. The branded installer
# often ignores /path: and writes "MetaTrader 5"; the folder name must not
# decide whether a good install is usable.
TERMINAL_DIR="$(mt5_broker_installed_dir "$BROKER" || true)"
if [ -z "$TERMINAL_DIR" ] || [ ! -f "$TERMINAL_DIR/terminal64.exe" ]; then
  echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
  echo "No $BROKER terminal is installed. Run:"
  echo "  ./drivesh --broker $BROKER"
  echo "It installs the official $BROKER terminal first."
  exit 1
fi

# A server that is not in servers.dat yet is a warning, not a refusal. MT5
# downloads the broker .srv at the first login, so a typed server such as
# Deriv-Demo, FBS-Real or HFM-Real must still be tried. The old hard refusal
# blocked a working terminal whose servers.dat was still generic.
if ! mt5_dir_has_server "$TERMINAL_DIR" "$BROKER" "$SERVER"; then
  _labels="$(mt5_server_labels_in "$TERMINAL_DIR" "$BROKER" 2>/dev/null | head -8 | tr '\n' ' ')"
  echo "WARNING: $BROKER servers.dat does not list '$SERVER' yet."
  echo "  Servers on disk: ${_labels:-none}"
  echo "  MT5 will fetch the server (.srv) from the broker at first login. Trying the typed server."
fi

CONFIG_LINUX="$TERMINAL_DIR/config/destinedfx-login.ini"
WIN_DIR="${TERMINAL_DIR#"$WINEPREFIX"/drive_c}"
CONFIG_WIN="C:${WIN_DIR//\//\\}\\config\\destinedfx-login.ini"
mkdir -p "$TERMINAL_DIR/config"
umask 077
{
  printf '[Common]\n'
  printf 'Login=%s\n' "$LOGIN"
  printf 'Password=%s\n' "$PASSWORD"
  printf 'Server=%s\n' "$SERVER"
  [ -n "$CERT_PASSWORD" ] && printf 'CertPassword=%s\n' "$CERT_PASSWORD"
  printf 'ProxyEnable=0\n'
  printf 'NewsEnable=0\n'
  printf '[Experts]\n'
  printf 'AllowLiveTrading=1\n'
  printf 'AllowDllImport=1\n'
  printf 'Enabled=1\n'
  printf 'Account=%s\n' "$LOGIN"
} > "$CONFIG_LINUX"
chmod 600 "$CONFIG_LINUX" 2>/dev/null || true
umask 022

# Stop only THIS broker's terminal: all brokers share one Wine prefix, so a
# plain pkill terminal64.exe would kill the other brokers too.
broker_pids() {
  local pid
  for pid in $(pgrep -f 'terminal64.exe' 2>/dev/null); do
    tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -qF "$TERMINAL_DIR" && printf '%s\n' "$pid"
  done
}
PIDS="$(broker_pids)"
if [ -n "$PIDS" ] && [ "${MT5_RESTART:-0}" != "1" ] && [ -z "$ACCOUNT_ID" ]; then
  echo "MT5 already runs for $BROKER. Restart it to use the new login:"
  echo "  ./scripts/lightning/mt5_login.sh --broker $BROKER --mode $MODE"
  echo "  (add MT5_RESTART=1 to force it)"
  exit 0
fi
if [ -n "$PIDS" ]; then
  echo "Restarting the $BROKER terminal for login $LOGIN on $SERVER."
  kill $PIDS 2>/dev/null || true
  for _ in $(seq 1 15); do [ -n "$(broker_pids)" ] || break; sleep 1; done
  kill -9 $(broker_pids) 2>/dev/null || true
fi

LOG_DIR="$TERMINAL_DIR/logs"
mkdir -p "$LOG_DIR"
LAUNCH_LOG="$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5.log"
: > "$LAUNCH_LOG"
echo "Starting $BROKER MT5 for login $LOGIN on $SERVER (password hidden)"
nohup "$WINE_BIN" "$TERMINAL_DIR/terminal64.exe" /portable "/config:$CONFIG_WIN" \
  >> "$LAUNCH_LOG" 2>&1 &
sleep 3

if command -v xdotool >/dev/null 2>&1; then
  _wid=""
  for _ in $(seq 1 30); do
    _wid="$(DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
    [ -n "$_wid" ] && break
    [ -n "$(broker_pids)" ] || break
    sleep 1
  done
  if [ -n "$_wid" ] && command -v xprop >/dev/null 2>&1; then
    echo "MT5 window: $(DISPLAY="$DISPLAY" xprop -id "$_wid" WM_NAME 2>/dev/null || echo unknown)"
  elif [ -z "$(broker_pids)" ]; then
    echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
    echo "The $BROKER terminal did not start. Last launcher lines:" >&2
    tail -n 20 "$LAUNCH_LOG" >&2 || true
    exit 1
  fi
fi

# Prove the login from this broker's own log. A process is not a login.
log_text() { cat "$LOG_DIR"/*.log 2>/dev/null || true; }
echo "Waiting for the $BROKER authorization (up to 45 s)"
PROVEN=""
for _ in $(seq 1 45); do
  PROVEN="$(log_text | grep -aiE 'authorized on|authorization succeeded|logged in as' | tail -n 1)"
  [ -n "$PROVEN" ] && break
  PROVEN=""
  sleep 1
done

if [ -n "$PROVEN" ]; then
  echo "MT5 LOGGED IN: $LOGIN @ $SERVER [$BROKER]"
  echo "Proof (MT5 log): $(printf '%s' "$PROVEN" | sed 's/^[[:space:]]*//' | cut -c1-160)"
  printf 'MT5 LOGGED IN - %s %s - %s @ %s\n' "$BROKER" "$MODE" "$LOGIN" "$SERVER" \
    >> "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" 2>/dev/null || true
  exit 0
fi

ANSWER="$(log_text | grep -aiE 'invalid account|invalid password|account disabled|authorization failed|login failed|no connection' | tail -n 1)"
echo "MT5 LOGIN: NOT PROVEN [$BROKER $MODE]"
if [ -n "$ANSWER" ]; then
  echo "Broker answer: $(printf '%s' "$ANSWER" | sed 's/^[[:space:]]*//' | cut -c1-200)"
else
  echo "Broker answer: no login line in $LOG_DIR after 45 s."
fi
echo "Log folder: $LOG_DIR"
_log_file="$(ls -1t "$LOG_DIR"/*.log 2>/dev/null | head -n 1 || true)"
if [ -n "$_log_file" ]; then
  echo "Log: $_log_file"
else
  echo "No log file was written in $LOG_DIR."
fi
printf 'FAILED BECAUSE no %s authorization for %s on %s - log: %s\n' \
  "$BROKER" "$LOGIN" "$SERVER" "${_log_file:-$LOG_DIR}" \
  >> "$LOGS/$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')-mt5-install.log" 2>/dev/null || true
exit 1
