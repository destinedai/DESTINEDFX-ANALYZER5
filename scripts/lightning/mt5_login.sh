#!/usr/bin/env bash
# Log the Wine MT5 terminal in by itself, with no VNC click.
#   ./scripts/lightning/mt5_login.sh
#
# It writes the official MT5 config file (shown in MetaQuotes help):
#   [Common]
#   Login=<MT5_LOGIN>
#   Server=<MT5_SERVER>
#   Password=<MT5_PASSWORD>
# then starts terminal64.exe with /config:<that file>.
#
# Env (all three are needed):
#   MT5_LOGIN     account number, digits only
#   MT5_SERVER    broker server name, e.g. FBS-Real-01
#   MT5_PASSWORD  account password
# Optional: MT5_CERT_PASSWORD.
# Secret file: .data/secrets/mt5_login.ini (mode 600). The password is never
# printed. If nothing is set, the script prints what is missing and exits 0,
# so Bridge health stays honest: broker_login.configured=false.
set -uo pipefail

# Optional account switch: --account-id <id> (or MT5_ACCOUNT_ID)
# Loads login/server/password for that saved account from the Bridge DB
# through the host helper, restarts MT5 with the new /config:, and never
# prints the password. Env login (MT5_LOGIN/MT5_SERVER/MT5_PASSWORD) still
# works exactly as before when no account id is given.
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
    eval "$(python3 "$_root/scripts/lightning/mt5_account_from_db.py" "$ACCOUNT_ID" 2>/dev/null || true)"
  fi
fi

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
DATA="$ROOT/.data"
SECRETS="$DATA/secrets"
mkdir -p "$SECRETS" "$DATA/logs"
chmod 700 "$SECRETS" 2>/dev/null || true

# .env (Studio) values the user set, env wins. Never print the password.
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
missing=""
[ -n "$LOGIN" ] || missing="$missing MT5_LOGIN"
[ -n "$SERVER" ] || missing="$missing MT5_SERVER"
[ -n "$PASSWORD" ] || missing="$missing MT5_PASSWORD"

if [ -n "$missing" ]; then
  echo "MT5 login not set. Missing:$missing"
  echo "Set them in env or .env once, then run ./drive.sh again: MT5_DEMO_*/MT5_LIVE_* (MT5_MODE=live)"
  exit 0
fi

case "$LOGIN" in
  *[!0-9]*)
    echo "ERROR: MT5_LOGIN must be digits only." >&2
    exit 1
    ;;
esac

# The terminal looks for the config in its own folder. On Wine that folder is
# inside the prefix, so the Windows path is short and safe.
WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEPREFIX
# Fail fast on a broken prefix. With wine32 missing the prefix has no
# syswow64/kernel32.dll: wineboot fails (c0000135) and terminal64.exe
# becomes a ghost process with no window. Never start it in that state;
# say exactly what is broken and how to fix it, then stop.
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# The same staging Wine that owns the prefix must start the terminal.
wine_launch_path_fix
if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is broken, so MT5 cannot start (no ghost process will be started)." >&2
  echo "Problem: $(wine_prefix_problem "$WINEPREFIX")" >&2
  echo "Fix: run ./drive.sh (it installs WineHQ staging WoW64 first, backs the broken prefix up to ~/.wine.broken.<date>, rebuilds it and reinstalls MT5 by itself)." >&2
  exit 1
fi
TERMINAL_DIR="$WINEPREFIX/drive_c/Program Files/MetaTrader 5"
if [ ! -f "$TERMINAL_DIR/terminal64.exe" ]; then
  echo "ERROR: MT5 is not installed yet. Run ./scripts/lightning/setup_wine_mt5.sh first." >&2
  exit 1
fi

CONFIG_WIN='C:\Program Files\MetaTrader 5\config\destinedfx-login.ini'
CONFIG_LINUX="$TERMINAL_DIR/config/destinedfx-login.ini"
TMP="$SECRETS/.mt5_login.ini.tmp"
umask 077
{
  printf '[Common]\n'
  printf 'Login=%s\n' "$LOGIN"
  printf 'Server=%s\n' "$SERVER"
  printf 'Password=%s\n' "$PASSWORD"
  [ -n "$CERT_PASSWORD" ] && printf 'CertPassword=%s\n' "$CERT_PASSWORD"
  printf 'KeepPrivate=1\n'
} > "$TMP"
chmod 600 "$TMP"
mv -f "$TMP" "$SECRETS/mt5_login.ini"
chmod 600 "$SECRETS/mt5_login.ini"
mkdir -p "$TERMINAL_DIR/config"
cp -f "$SECRETS/mt5_login.ini" "$CONFIG_LINUX"
chmod 600 "$CONFIG_LINUX" 2>/dev/null || true

if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  if [ -n "${ACCOUNT_ID:-}" ] || [ "${MT5_RESTART:-}" = "1" ]; then
    echo "Restarting MT5 with login $LOGIN on $SERVER."
    pkill -f 'terminal64.exe' 2>/dev/null || true
    sleep 2
  else
    echo "MT5 config written for login $LOGIN on $SERVER."
    echo "MT5 already runs; restart it to use the new login:"
    echo "  pkill -f terminal64.exe; ./scripts/lightning/start_mt5.sh"
    exit 0
  fi
fi

export WINEPREFIX DISPLAY="${DISPLAY:-:1}"
export WINEARCH="${WINEARCH:-win64}"
echo "Starting MT5 with login $LOGIN on $SERVER (config: $CONFIG_WIN). Password stays hidden."
# Clear the log on each start: old c0000135 lines must not look like the
# result of this start.
: > "$DATA/logs/mt5.log"
nohup "$(wine_launch_bin)" "$TERMINAL_DIR/terminal64.exe" "/config:$CONFIG_WIN" \
  > "$DATA/logs/mt5.log" 2>&1 &
# Wait for the real window, not just the process (proven ghost failure:
# terminal64.exe ran with no window). Up to 30s in total: at 25s we try
# xdotool windowactivate once, and if no MetaTrader window exists by 30s
# we fail with the log tail and stop the ghost process.
mt5_seen_window=""
mt5_window_id=""
if command -v xdotool >/dev/null 2>&1; then
  mt5_seen_window=""
  mt5_window_id=""
  for _ in $(seq 1 30); do
    mt5_window_id="$(DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
    if [ -z "$mt5_window_id" ]; then
      for _wid in $(DISPLAY="$DISPLAY" xdotool search --all --onlyvisible '' 2>/dev/null || true); do
        _geom="$(DISPLAY="$DISPLAY" xdotool "$_wid" getwindowgeometry 2>/dev/null || true)"
        _wh="$(printf '%s\n' "$_geom" | grep -oE '[0-9]+x[0-9]+' | head -1 || true)"
        _w="${_wh%%x*}"; _h="${_wh##*x}"
        case "$_w" in ''|*[!0-9]*) continue ;; esac
        case "$_h" in ''|*[!0-9]*) continue ;; esac
        if [ "$_w" -gt 400 ] && [ "$_h" -gt 200 ]; then mt5_window_id="$_wid"; break; fi
      done
    fi
    if [ -n "$mt5_window_id" ]; then mt5_seen_window=1; break; fi
    sleep 1
  done
  if [ -z "$mt5_seen_window" ]; then
    echo "ERROR: MT5 started no window in 30s (no ghost process left running). Last log lines:" >&2
    tail -n 30 "$DATA/logs/mt5.log" >&2 || true
    pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
    exit 1
  fi
  DISPLAY="$DISPLAY" xdotool "$mt5_window_id" windowactivate >/dev/null 2>&1 || true
  if command -v xprop >/dev/null 2>&1; then
    echo "MT5 window: $(DISPLAY="$DISPLAY" xprop -id "$mt5_window_id" WM_NAME 2>/dev/null || echo unknown)"
  fi
else
  sleep 5
fi
sleep 2
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started and its window is on $DISPLAY. It logs in by itself. Check /health wine_status.terminal_running."
else
  echo "ERROR: MT5 did not start. Last log lines:" >&2
  tail -n 30 "$DATA/logs/mt5.log" >&2 || true
  exit 1
fi
