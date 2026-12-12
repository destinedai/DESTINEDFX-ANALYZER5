#!/usr/bin/env bash
# Log the Wine MT5 terminal in by itself, with no VNC click.
#   ./scripts/lightning/mt5_login.sh
#
# Credentials come from, in this order:
#   1. env / .env            (MT5_LOGIN, MT5_SERVER, MT5_PASSWORD or MT5_DEMO_*/MT5_LIVE_*)
#   2. .data/secrets/mt5_login.ini   (Login=, Server=, Password=; [Common] or plain)
# The password is never printed and never written to a log.
#
# Why the old version failed (proven):
#   It only read env, so a login file on disk was ignored. And the generic
#   MetaQuotes terminal has no Deriv server in config/servers.dat, so the
#   /config: Login/Server/Password were ignored and the log stayed empty.
# This version reads the secrets file, refuses to start on a terminal with
# no Deriv server, and proves the login from the MT5 log.
set -uo pipefail

# Optional account switch: --account-id <id> (or MT5_ACCOUNT_ID).
ACCOUNT_ID="${MT5_ACCOUNT_ID:-}"
while [ $# -gt 0 ]; do
  case "$1" in
    --account-id) ACCOUNT_ID="${2:-}"; shift 2 ;;
    --account-id=*) ACCOUNT_ID="${1#--account-id=}"; shift ;;
    *) echo "ERROR: unknown option $1" >&2; exit 2 ;;
  esac
done
if [ -n "$ACCOUNT_ID" ]; then
  _root="$(cd "$(dirname "$(readlink -f "$0")")/../.." && pwd)"
  if [ -f "$_root/scripts/lightning/mt5_account_from_db.py" ]; then
    eval "$(_root="$_root" python3 "$_root/scripts/lightning/mt5_account_from_db.py" "$ACCOUNT_ID" 2>/dev/null || true)"
  fi
fi

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
DATA="$ROOT/.data"
SECRETS="$DATA/secrets"
LOGS="$DATA/logs"
mkdir -p "$SECRETS" "$LOGS"
chmod 700 "$SECRETS" 2>/dev/null || true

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

MT5_MODE="${MT5_MODE:-demo}"
LOGIN="${MT5_LOGIN:-}"
SERVER="${MT5_SERVER:-}"
PASSWORD="${MT5_PASSWORD:-}"
CERT_PASSWORD="${MT5_CERT_PASSWORD:-}"
if [ -z "$LOGIN$SERVER$PASSWORD" ]; then
  if [ "$MT5_MODE" = "live" ]; then
    LOGIN="${MT5_LIVE_LOGIN:-}"; SERVER="${MT5_LIVE_SERVER:-Deriv-Live}"; PASSWORD="${MT5_LIVE_PASSWORD:-}"
  else
    LOGIN="${MT5_DEMO_LOGIN:-}"; SERVER="${MT5_DEMO_SERVER:-Deriv-Demo}"; PASSWORD="${MT5_DEMO_PASSWORD:-}"
  fi
fi

# The login file on disk: the user's source of truth. Env still wins, so a
# saved account switch keeps working. Values are never echoed.
LOGIN_INI=""
for _cand in "$SECRETS/mt5_login.ini" "$ROOT/.data/secrets/mt5_login.ini"; do
  [ -f "$_cand" ] && { LOGIN_INI="$_cand"; break; }
done
if [ -n "$LOGIN_INI" ]; then
  while IFS= read -r _line || [ -n "$_line" ]; do
    _line="${_line%$'\r'}"
    case "$_line" in ''|'#'*|';'*|'['*) continue ;; esac
    case "$_line" in *=*) ;; *) continue ;; esac
    _key="$(printf '%s' "${_line%%=*}" | tr -d ' \t')"
    _val="${_line#*=}"
    _val="${_val#"${_val%%[![:space:]]*}"}"
    _val="${_val%"${_val##*[![:space:]]}"}"
    _val="${_val%\"}"; _val="${_val#\"}"; _val="${_val%\'}"; _val="${_val#\'}"
    case "$(printf '%s' "$_key" | tr 'A-Z' 'a-z')" in
      login)        [ -n "$LOGIN" ] || LOGIN="$_val" ;;
      server)       [ -n "$SERVER" ] || SERVER="$_val" ;;
      password)     [ -n "$PASSWORD" ] || PASSWORD="$_val" ;;
      certpassword) [ -n "$CERT_PASSWORD" ] || CERT_PASSWORD="$_val" ;;
    esac
  done < "$LOGIN_INI"
  unset _line _key _val
fi
[ -n "$SERVER" ] || SERVER="Deriv-Demo"

missing=""
[ -n "$LOGIN" ] || missing="$missing Login"
[ -n "$PASSWORD" ] || missing="$missing Password"
if [ -n "$missing" ]; then
  echo "MT5 login not set. Missing:$missing"
  echo "Put Login / Server / Password in .data/secrets/mt5_login.ini (chmod 600), then run ./drive.sh again."
  exit 0
fi
case "$LOGIN" in
  *[!0-9]*) echo "ERROR: the MT5 login must be digits only." >&2; exit 1 ;;
esac

export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export DISPLAY="${DISPLAY:-:1}"
export WINEARCH="${WINEARCH:-win64}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"
wine_launch_path_fix

if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is broken, so MT5 cannot start." >&2
  echo "Problem: $(wine_prefix_problem "$WINEPREFIX")" >&2
  exit 1
fi

TERMINAL_DIR="$(mt5_terminal_dir 2>/dev/null || true)"
if [ -z "$TERMINAL_DIR" ]; then
  echo "ERROR: no MT5 terminal is installed in this Wine prefix." >&2
  echo "Run ./drive.sh; it installs the official Deriv MT5 terminal by itself." >&2
  exit 1
fi

# Never start a terminal that cannot know the broker server: that is the
# exact state where /config: is ignored and the log stays empty for hours.
case "$SERVER" in
  Deriv*|deriv*)
    if ! mt5_servers_has_deriv "$TERMINAL_DIR"; then
      echo "ERROR: $TERMINAL_DIR has no Deriv server in config/servers.dat." >&2
      echo "MT5 would ignore '$SERVER' and never log in." >&2
      echo "Fix: ./drive.sh installs the official Deriv terminal (servers.dat with Deriv-Demo) into C:\\Program Files\\Deriv MT5." >&2
      exit 1
    fi
    ;;
esac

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

if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  if [ -n "$ACCOUNT_ID" ] || [ "${MT5_RESTART:-}" = "1" ]; then
    echo "Restarting MT5 for login $LOGIN on $SERVER."
    pkill -f 'terminal64.exe' 2>/dev/null || true
    for _ in $(seq 1 15); do pgrep -f 'terminal64.exe' >/dev/null 2>&1 || break; sleep 1; done
    pkill -9 -f 'terminal64.exe' 2>/dev/null || true
  else
    echo "MT5 already runs. Restart it to use the new login:"
    echo "  pkill -f terminal64.exe; ./scripts/lightning/start_mt5.sh"
    exit 0
  fi
fi

# Clear the launcher log, but keep the terminal's own logs: the login proof
# is read from them.
: > "$LOGS/mt5.log"
echo "Starting MT5 for login $LOGIN on $SERVER (password hidden)"
nohup "$(wine_launch_bin)" "$TERMINAL_DIR/terminal64.exe" /portable "/config:$CONFIG_WIN" \
  >> "$LOGS/mt5.log" 2>&1 &
sleep 3

# Wait for the real window (ghost-process guard), up to 30 s.
if command -v xdotool >/dev/null 2>&1; then
  _wid=""
  for _ in $(seq 1 30); do
    _wid="$(DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
    [ -n "$_wid" ] && break
    pgrep -f 'terminal64.exe' >/dev/null 2>&1 || break
    sleep 1
  done
  if [ -z "$_wid" ]; then
    if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
      echo "NOTE: MT5 runs, but no window was found in 30 s. Check the VNC desktop on $DISPLAY."
    else
      echo "ERROR: MT5 did not start. Last log lines:" >&2
      tail -n 20 "$LOGS/mt5.log" >&2 || true
      exit 1
    fi
  elif command -v xprop >/dev/null 2>&1; then
    echo "MT5 window: $(DISPLAY="$DISPLAY" xprop -id "$_wid" WM_NAME 2>/dev/null || echo unknown)"
  fi
fi

# Prove the login from the terminal's own log. A process is not a login.
echo "Waiting for the broker authorization (up to 45 s)"
PROVEN=""
for _ in $(seq 1 45); do
  if PROVEN="$(mt5_login_authorized)"; then break; fi
  PROVEN=""
  sleep 1
done

if [ -n "$PROVEN" ]; then
  echo "MT5 LOGGED IN: $LOGIN @ $SERVER"
  echo "Proof (MT5 log): $(printf '%s' "$PROVEN" | sed 's/^[[:space:]]*//' | cut -c1-160)"
  exit 0
fi

echo "ERROR: MT5 did not log in to $SERVER in 45 s. It was NOT accepted." >&2
echo "Last MT5 network line: $(mt5_login_evidence_line 2>/dev/null || echo none)" >&2
_f="$(mt5_latest_log 2>/dev/null || true)"
[ -n "$_f" ] && { echo "MT5 log: $_f"; tail -n 15 "$_f" 2>/dev/null || true; }
exit 1
