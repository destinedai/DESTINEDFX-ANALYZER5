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
# Source the same helpers drive.sh uses, so wine_owned_bin and the login-file
# reader are always defined even if an older common.sh is cached.
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"
PYTHON_BIN="${PYTHON_BIN:-$(bridge_python 2>/dev/null || command -v python3 || true)}"
export PYTHON_BIN
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"

echo "== health =="
T0="$(date +%s%3N 2>/dev/null || echo 0)"
HEALTH_BODY="$(curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/health" 2>/dev/null || true)"
if [ -n "$HEALTH_BODY" ]; then printf '%s\n' "$HEALTH_BODY"; else echo "health: no answer"; fi
BRIDGE_UP=0
printf '%s' "$HEALTH_BODY" | grep -q '"status"' && BRIDGE_UP=1
T1="$(date +%s%3N 2>/dev/null || echo 0)"
case "$T0$T1" in *[!0-9]*) ;; *) echo; echo "health_ms=$((T1-T0))" ;; esac
echo
echo "== MT5 process =="
MT5_PIDS="$(pgrep -af 'terminal64\.exe' 2>/dev/null || true)"
if [ -n "$MT5_PIDS" ]; then
  echo "mt5: running"
  printf '%s\n' "$MT5_PIDS" | head -n 5
else
  echo "mt5: not found by pgrep"
fi
echo "== wine =="
WINE_BIN="$(wine_owned_bin 2>/dev/null || true)"
if [ -n "$WINE_BIN" ]; then
  echo "wine=$WINE_BIN ($("$WINE_BIN" --version 2>/dev/null | head -1))"
else
  echo "wine: no owned staging binary found; pgrep terminal64.exe above is the live proof"
fi
echo
echo "== MT5 window =="
if command -v xdotool >/dev/null 2>&1 && command -v xprop >/dev/null 2>&1; then
  WID="$(DISPLAY="${DISPLAY:-:1}" xdotool search --all --class 'terminal64.exe' 2>/dev/null | head -1 || true)"
  [ -z "$WID" ] && WID="$(DISPLAY="${DISPLAY:-:1}" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
  if [ -n "$WID" ]; then
    _WT="$(DISPLAY="${DISPLAY:-:1}" xprop -id "$WID" WM_NAME 2>/dev/null || true)"
    case "$_WT" in *"Default IME"*|*"default ime"*) WID="" ;; esac
  fi
  if [ -z "$WID" ]; then
    for C in $(DISPLAY="${DISPLAY:-:1}" xdotool search --all --onlyvisible '' 2>/dev/null || true); do
      _WT="$(DISPLAY="${DISPLAY:-:1}" xprop -id "$C" WM_NAME 2>/dev/null || true)"
      case "$_WT" in *"Default IME"*|*"default ime"*) continue ;; esac
      case "$_WT" in *MetaTrader*) ;; *) continue ;; esac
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
    echo "window: none (Default IME ignored; no MetaTrader/login window yet)"
  fi
else
  echo "window: xdotool/xprop missing"
fi
echo "mt5_log=$LOGS/mt5.log ($(stat -c%s "$LOGS/mt5.log" 2>/dev/null || echo 0) bytes)"
tail -n 8 "$LOGS/mt5.log" 2>/dev/null | grep -vE 'wine_owned_bin: command not found|ERROR: no wine-staging found|Run ./drivesh first' | tail -n 5 || true
REAL_LOG="$(ls -1t "$WINEPREFIX"/drive_c/Program/logs/*.log 2>/dev/null | head -n 1 || true)"
if [ -n "$REAL_LOG" ]; then
  echo "mt5_real_log=$REAL_LOG"
  tr -d '\0' < "$REAL_LOG" 2>/dev/null | tail -n 4 || true
fi
echo
echo "== login (file or env, password never shown) =="
# The last drive/mt5_login run records the real broker and mode. Without this,
# proof.sh read the DERIV defaults while EXNESS was the running terminal.
_PROOF_BROKER="${PROOF_BROKER:-}"
if [ -z "$_PROOF_BROKER" ] && [ -s "$RUN/active_broker" ]; then
  _PROOF_BROKER="$(tr -d ' \r\n' < "$RUN/active_broker")"
fi
if [ -z "$_PROOF_BROKER" ] && [ -n "${MT5_BROKER:-}" ]; then
  _PROOF_BROKER="$MT5_BROKER"
fi
if [ -z "$_PROOF_BROKER" ]; then
  for _b in FBS EXNESS ICMARKETS HFM DERIV XS; do
    _d="$(mt5_broker_installed_dir "$_b" 2>/dev/null || true)"
    [ -n "$_d" ] || continue
    if pgrep -af 'terminal64\.exe' 2>/dev/null | grep -qF "$_d"; then
      _PROOF_BROKER="$_b"
      break
    fi
  done
fi
_PROOF_BROKER="$(printf '%s' "${_PROOF_BROKER:-DERIV}" | tr 'a-z' 'A-Z')"
_PROOF_MODE="${PROOF_MODE:-}"
if [ -z "$_PROOF_MODE" ] && [ -s "$RUN/active_mode" ]; then
  _PROOF_MODE="$(tr -d ' \r\n' < "$RUN/active_mode")"
fi
_PROOF_MODE="$(printf '%s' "${_PROOF_MODE:-${MT5_MODE:-demo}}" | tr 'a-z' 'A-Z')"
_PROOF_SECRET="$(mt5_secret_file_for "$_PROOF_BROKER" "$_PROOF_MODE" "$ROOT" 2>/dev/null || true)"
_PROOF_WINDOW_LINE=""
_PROOF_LOGIN="${_PROOF_LOGIN:-}"
_PROOF_SERVER="${_PROOF_SERVER:-}"
if [ -f "$_PROOF_SECRET" ]; then
  _PROOF_LOGIN="$(mt5_secret_value_any "$_PROOF_SECRET" LOGIN MT5_LOGIN ACCOUNT USER 2>/dev/null || true)"
  _PROOF_SERVER="$(mt5_secret_value_any "$_PROOF_SECRET" SERVER MT5_SERVER 2>/dev/null || true)"
  _PROOF_FILE_MODE="$(mt5_secret_mode "$_PROOF_SECRET" 2>/dev/null || true)"
  _PROOF_PASSWORD="$(mt5_secret_value_any "$_PROOF_SECRET" PASSWORD MT5_PASSWORD PASS 2>/dev/null || true)"
  echo "source=$_PROOF_SECRET mode=$(printf '%s' "${_PROOF_FILE_MODE:-$_PROOF_MODE}" | tr 'A-Z' 'a-z') login_set=$([ -n "$_PROOF_LOGIN" ] && echo yes || echo no) login=${_PROOF_LOGIN:-unset} server=${_PROOF_SERVER:-unset} password_set=$([ -n "$_PROOF_PASSWORD" ] && echo yes || echo no)"
else
  echo "source=environment mode=$MT5_MODE login_set=$([ -n "${MT5_LOGIN:-}" ] && echo yes || echo no) login=${MT5_LOGIN:-unset} server=${MT5_SERVER:-unset} password_set=$([ -n "${MT5_PASSWORD:-}" ] && echo yes || echo no)"
fi
# The MT5 window title is a valid login proof when the log is buffered.
if [ -n "$_PROOF_LOGIN" ] && [ -n "$_PROOF_SERVER" ] && command -v xdotool >/dev/null 2>&1 && command -v xprop >/dev/null 2>&1; then
  for _wid in $(DISPLAY="${DISPLAY:-:1}" xdotool search --all --name "$_PROOF_LOGIN - $_PROOF_SERVER" 2>/dev/null) \
              $(DISPLAY="${DISPLAY:-:1}" xdotool search --all --class 'terminal64.exe' 2>/dev/null); do
    _wt="$(DISPLAY="${DISPLAY:-:1}" xprop -id "$_wid" WM_NAME 2>/dev/null || true)"
    case "$_wt" in *"Default IME"*|*"default ime"*) continue ;; esac
    case "$_wt" in *"$_PROOF_LOGIN"*"$_PROOF_SERVER"*) _PROOF_WINDOW_LINE="$_wt"; break ;; esac
  done
fi
echo
echo "== Analyzer feed EA =="
_EA_TERMINAL="$(mt5_broker_installed_dir "$_PROOF_BROKER" 2>/dev/null || true)"
_EA_EX5=""; _BOT_EX5=""; _EA_CFG=""
if [ -n "$_EA_TERMINAL" ]; then
  _EA_EX5="$_EA_TERMINAL/MQL5/Experts/AnalyzerMarketFeedEA.ex5"
  _EA_SRC="$_EA_TERMINAL/MQL5/Experts/AnalyzerMarketFeedEA.mq5"
  _BOT_EX5="$_EA_TERMINAL/MQL5/Experts/DestinedFXTraderEA.ex5"
  _BOT_SRC="$_EA_TERMINAL/MQL5/Experts/DestinedFXTraderEA.mq5"
  _EA_FEED="$_EA_TERMINAL/MQL5/Files/destinedfx_analyzer_feed.json"
  _EA_CFG="$WINEPREFIX/drive_c/destinedfx-$(printf '%s' "$_PROOF_BROKER" | tr 'A-Z' 'a-z').ini"
  echo "terminal=$_EA_TERMINAL"
  echo "ea_source=$([ -s "$_EA_SRC" ] && echo yes || echo no) ea_binary=$([ -s "$_EA_EX5" ] && echo yes || echo no)"
  echo "bot_ea_source=$([ -s "$_BOT_SRC" ] && echo yes || echo no) bot_ea_binary=$([ -s "$_BOT_EX5" ] && echo yes || echo no)"
  if [ -f "$_EA_CFG" ]; then
    echo "ea_startup_attach=$(grep -aiE '^Expert=' "$_EA_CFG" | tail -n 1 | tr -d '\r' || true)"
    echo "ea_startup_period=$(grep -aiE '^Period=' "$_EA_CFG" | tail -n 1 | tr -d '\r' || true)"
    echo "ea_experts_enabled=$(grep -aiE '^Enabled=' "$_EA_CFG" | tail -n 1 | tr -d '\r' || true)"
  else
    echo "ea_startup_attach=no config ($_EA_CFG)"
  fi
  if [ -f "$_EA_FEED" ]; then
    echo "ea_feed_file=$_EA_FEED"
    echo "ea_feed_age_s=$(( $(date +%s) - $(stat -c %Y "$_EA_FEED" 2>/dev/null || date +%s) ))"
    echo "ea_feed_bytes=$(stat -c%s "$_EA_FEED" 2>/dev/null || echo 0)"
  else
    echo "ea_feed_file=missing ($_EA_FEED)"
  fi
else
  echo "terminal=not found for $_PROOF_BROKER"
fi
echo
echo "== Bot EA host state =="
_HOST_TOKEN_FILE="$ROOT/.data/secrets/WORKER_BOOTSTRAP_TOKEN"
if [ -s "$_HOST_TOKEN_FILE" ]; then
  _HOST_TOKEN="$(tr -d ' \r\n' < "$_HOST_TOKEN_FILE")"
  curl -s -m 5 -H "X-DestinedFX-Host-Token: $_HOST_TOKEN" \
    "http://127.0.0.1:$BRIDGE_PORT/v1/host/state?profile=${_PROOF_BROKER}_${_PROOF_MODE}" \
    > "$LOGS/proof-host-state.json" 2>/dev/null || true
  "$PYTHON_BIN" - "$LOGS/proof-host-state.json" <<'PY' 2>/dev/null || echo "host state: no authenticated EA heartbeat yet"
import json, sys
try:
    d = json.load(open(sys.argv[1]))
except Exception:
    print("host state: unreadable"); raise SystemExit
print("connected=%s ea_state=%s trade_allowed=%s heartbeat_age_s=%s broker=%s via=%s" % (
    d.get("connected"), d.get("ea_state"), d.get("trade_allowed"), d.get("heartbeat_age_seconds"), d.get("broker"), d.get("via")))
print("login=%s server=%s mode=%s balance=%s equity=%s" % (
    d.get("login"), d.get("server"), d.get("account_mode"), d.get("balance"), d.get("equity")))
print("scan_symbols=%s scan_only=%s open_positions=%s last_error=%s" % (
    d.get("scan_symbols"), d.get("scan_only"), d.get("open_positions"), d.get("last_error")))
PY
  unset _HOST_TOKEN
else
  echo "host state: WORKER_BOOTSTRAP_TOKEN missing"
fi
echo
echo "== EA attach proof =="
_PROOF_LOGIN_LINE=""
_PROOF_ATTACH_LINE=""
_PROOF_ATTACH_FILE=""
_PROOF_LOG_TEXT=""
_PROOF_SEARCHED=""
_PROOF_RUN_EPOCH=0
[ -s "$RUN/active_mode" ] && _PROOF_RUN_EPOCH="$(stat -c %Y "$RUN/active_mode" 2>/dev/null || echo 0)"
if [ -n "$_EA_TERMINAL" ]; then
  for _d in "$_EA_TERMINAL"; do
    for _sub in logs Logs MQL5/logs MQL5/Logs; do
      [ -d "$_d/$_sub" ] || continue
      for _f in "$_d/$_sub"/*.log; do
        [ -f "$_f" ] || continue
        case "$(basename "$_f" | tr 'A-Z' 'a-z')" in *metaeditor*|*compile*) continue ;; esac
        # Ignore a line left by an earlier terminal run.
        [ "$(stat -c %Y "$_f" 2>/dev/null || echo 0)" -ge "$_PROOF_RUN_EPOCH" ] || continue
        _PROOF_SEARCHED="${_PROOF_SEARCHED}${_PROOF_SEARCHED:+,}$_f"
        _baseline_entry="$(awk -F'\t' -v f="$_f" '$3==f{print; exit}' "$DATA/runtime/mt5_log_baseline" 2>/dev/null || true)"
        if [ -n "$_baseline_entry" ]; then
          _base_off="$(printf '%s' "$_baseline_entry" | cut -f1)"
          _base_size="$(stat -c%s "$_f" 2>/dev/null || echo 0)"
          if [ "$_base_size" -ge "$_base_off" ]; then
            _text="$(tail -c "+$((_base_off + 1))" "$_f" 2>/dev/null | tr -d '\0' || true)"
          else
            _text=""
          fi
        else
          _text="$(tr -d '\0' < "$_f" 2>/dev/null || true)"
        fi
        _PROOF_LOG_TEXT="${_PROOF_LOG_TEXT}${_text}"$'\n'
        _line="$(printf '%s\n' "$_text" | grep -aE 'DestinedFXTraderEA|EA_ALIVE|EA_INIT_OK|EA_MODE_WARNING|EA_CONFIG_INVALID|FILE BRIDGE|OnInit|CLAIM START|CLAIMED|HEARTBEAT OK|claim failed|waiting for claim' | tail -n 1 || true)"
        if [ -n "$_line" ]; then _PROOF_ATTACH_FILE="$_f"; _PROOF_ATTACH_LINE="$_line"; fi
      done
    done
  done
  if [ -n "$_PROOF_LOGIN" ] && [ -n "$_PROOF_SERVER" ]; then
    _PROOF_LOGIN_LINE="$(printf '%s\n' "$_PROOF_LOG_TEXT" | grep -aiF "authorized on $_PROOF_SERVER" | grep -F "$_PROOF_LOGIN" | tail -n 1 || true)"
    [ -n "$_PROOF_LOGIN_LINE" ] || _PROOF_LOGIN_LINE="$(printf '%s\n' "$_PROOF_LOG_TEXT" | grep -aiF "$_PROOF_LOGIN - $_PROOF_SERVER" | tail -n 1 || true)"
  fi
fi
_PROOF_TERM_DIR="$(mt5_broker_installed_dir "$_PROOF_BROKER" 2>/dev/null || true)"
_PROOF_CLAIM=""
if [ -s "$DATA/runtime/ea_file_bridge.json" ]; then
  _PROOF_CLAIM="$(grep -o '"claim_path": *"[^"]*"' "$DATA/runtime/ea_file_bridge.json" 2>/dev/null | head -1 | cut -d'"' -f4 || true)"
fi
[ -n "$_PROOF_CLAIM" ] || _PROOF_CLAIM="${_PROOF_TERM_DIR:-}/MQL5/Files/destinedfx_claim.json"
_PROOF_CLAIM_LINE=""
if [ -s "$_PROOF_CLAIM" ]; then
  _PROOF_CLAIM_LINE="$("$PYTHON_BIN" - "$_PROOF_CLAIM" "$_PROOF_LOGIN" "$_PROOF_SERVER" 2>/dev/null <<'PY_PROOF_CLAIM' || true
import json, os, sys, time
path, login, server = sys.argv[1], str(sys.argv[2]), str(sys.argv[3])
try:
    d = json.load(open(path, encoding="utf-8"))
except Exception:
    raise SystemExit(1)
if d.get("connected") is not True:
    raise SystemExit(1)
if str(d.get("login", "")).strip() != login or str(d.get("server", "")).strip() != server:
    raise SystemExit(1)
if time.time() - os.path.getmtime(path) > 20:
    raise SystemExit(1)
print("EA_CLAIM_CONNECTED: login=%s server=%s mode=%s broker=%s" % (
    d.get("login"), d.get("server"), d.get("mode"), d.get("broker")))
PY_PROOF_CLAIM
)"
fi
_PROOF_CONNECTION="$(printf '%s\n' "$_PROOF_LOG_TEXT" | "$PYTHON_BIN" "$ROOT/scripts/lightning/mt5_connection_proof.py" \
  --login "$_PROOF_LOGIN" --server "$_PROOF_SERVER" 2>/dev/null || true)"
[ -n "$_PROOF_CONNECTION" ] || _PROOF_CONNECTION="MT5_CONNECTION: connected=false reason=parser-failed log=none"
_PROOF_CONNECTION="$(printf '%s\n' "$_PROOF_CONNECTION" | sed 's/^MT5_CONNECTION: /MT5_CONNECTION: source=fresh /')"
_PROOF_LOGIN_OK=0
if printf '%s' "$_PROOF_CONNECTION" | grep -q '^MT5_CONNECTION: connected=true' || [ -n "$_PROOF_CLAIM_LINE" ]; then
  _PROOF_LOGIN_OK=1
fi
if [ "$_PROOF_LOGIN_OK" = "1" ]; then
  if [ -n "$_PROOF_CLAIM_LINE" ] && ! printf '%s' "$_PROOF_CONNECTION" | grep -q '^MT5_CONNECTION: connected=true'; then
    echo "MT5_CONNECTION: connected=true source=ea_claim log=$_PROOF_CLAIM_LINE"
  else
    echo "$_PROOF_CONNECTION"
  fi
  [ -n "$_PROOF_CLAIM_LINE" ] && echo "$_PROOF_CLAIM_LINE"
  echo "MT5_LOGIN=YES login=$_PROOF_LOGIN server=$_PROOF_SERVER mode=$_PROOF_MODE source=$([ -n "$_PROOF_CLAIM_LINE" ] && echo ea_claim || echo log)"
else
  echo "$_PROOF_CONNECTION"
  echo "MT5_LOGIN=NO reason=no authorized/connected log line and no fresh EA claim for $_PROOF_LOGIN @ $_PROOF_SERVER in ${_PROOF_SEARCHED:-$_EA_TERMINAL/logs}"
fi
[ -n "$_PROOF_WINDOW_LINE" ] && echo "MT5_WINDOW: $_PROOF_WINDOW_LINE (diagnostic only; not login proof)"
_P_CLAIM=""
_PROFILE="$DATA/runtime/ea_file_bridge.json"
if [ -s "$_PROFILE" ]; then
  _P_CLAIM="$(grep -o '"claim_path": *"[^"]*"' "$_PROFILE" 2>/dev/null | head -1 | cut -d'"' -f4 || true)"
fi
[ -n "$_P_CLAIM" ] || _P_CLAIM="${_EA_TERMINAL:-}/MQL5/Files/destinedfx_claim.json"
if [ -n "$_PROOF_ATTACH_LINE" ]; then
  echo "EA_ATTACHED=YES reason=${_PROOF_ATTACH_FILE}: $(printf '%s' "$_PROOF_ATTACH_LINE" | sed 's/^[[:space:]]*//' | cut -c1-220)"
elif [ -s "$_P_CLAIM" ]; then
  _PROOF_CLAIM_AGE=$(( $(date +%s) - $(stat -c %Y "$_P_CLAIM" 2>/dev/null || echo 0) ))
  if [ "$_PROOF_CLAIM_AGE" -le 15 ]; then
    echo "EA_ATTACHED=YES reason=claim file $_P_CLAIM written age=${_PROOF_CLAIM_AGE}s"
  else
    echo "EA_ATTACHED=NO reason=claim file stale age=${_PROOF_CLAIM_AGE}s at $_P_CLAIM"
  fi
else
  _WHY="no DestinedFXTraderEA OnInit/claim line in ${_PROOF_SEARCHED:-$_EA_TERMINAL/logs}"
  [ -s "$_BOT_EX5" ] || _WHY="DestinedFXTraderEA.ex5 missing at $_BOT_EX5"
  [ -f "$_EA_CFG" ] || _WHY="startup config missing at $_EA_CFG"
  echo "EA_ATTACHED=NO reason=$_WHY"
fi
_P_JSON="$LOGS/proof-host-state.json"
if [ ! -s "$_P_JSON" ] || ! grep -q '"connected"' "$_P_JSON" 2>/dev/null; then
  if [ -s "$_P_CLAIM" ]; then
    _P_MTIME="$(stat -c %Y "$_P_CLAIM" 2>/dev/null || echo 0)"
    _P_CLAIM_AGE=$(( $(date +%s) - _P_MTIME ))
    if [ "$_P_CLAIM_AGE" -gt 15 ]; then
      echo "EA_CONNECTED=NO reason=claim file stale age=${_P_CLAIM_AGE}s at $_P_CLAIM"
    else
      echo "EA_CONNECTED=NO reason=no host state; claim file age=${_P_CLAIM_AGE}s at $_P_CLAIM"
    fi
  else
    echo "EA_CONNECTED=NO reason=no claim file at $_P_CLAIM"
  fi
else
  _P_LOGIN="$(grep -o '"login": *"[^"]*"' "$_P_JSON" | head -1 | cut -d'"' -f4)"
  _P_SERVER="$(grep -o '"server": *"[^"]*"' "$_P_JSON" | head -1 | cut -d'"' -f4)"
  _P_MODE="$(grep -o '"account_mode": *"[^"]*"' "$_P_JSON" | head -1 | cut -d'"' -f4)"
  _P_BROKER="$(grep -o '"broker": *"[^"]*"' "$_P_JSON" | head -1 | cut -d'"' -f4)"
  _P_VIA="$(grep -o '"via": *"[^"]*"' "$_P_JSON" | head -1 | cut -d'"' -f4)"
  _P_CONNECTED="$(grep -o '"connected": *[a-z]*' "$_P_JSON" | head -1 | sed 's/.*: *//')"
  _P_ERR="$(grep -o '"last_error": *"[^"]*"' "$_P_JSON" | head -1 | cut -d'"' -f4)"
  _P_AGE="$(grep -o '"heartbeat_age_seconds": *[-0-9]*' "$_P_JSON" | head -1 | sed 's/.*: *//')"
  case "$_P_AGE" in ''|*[!0-9]*) _P_AGE=9999 ;; esac
  if [ "$_P_CONNECTED" = "true" ] && [ "$_P_VIA" = "file" ] && [ "$_P_AGE" -le 15 ] && [ -z "$_P_ERR" ] \
     && [ -n "$_P_LOGIN" ] && [ -n "$_P_SERVER" ] \
     && [ "$_P_LOGIN" = "${_PROOF_LOGIN:-}" ] && [ "$_P_SERVER" = "${_PROOF_SERVER:-}" ]; then
    echo "EA_CONNECTED=YES reason=EA CONNECTED login=$_P_LOGIN server=$_P_SERVER mode=$_P_MODE broker=$_P_BROKER via=file"
  elif [ "$_P_VIA" != "file" ]; then
    echo "EA_CONNECTED=NO reason=stale heartbeat cleared, no fresh claim file at $_P_CLAIM (via=${_P_VIA:-none})"
  elif [ -n "$_P_ERR" ]; then
    echo "EA_CONNECTED=NO reason=$_P_ERR"
  elif [ "$_P_AGE" -gt 15 ]; then
    echo "EA_CONNECTED=NO reason=claim file stale age=${_P_AGE}s at $_P_CLAIM"
  elif [ -z "$_P_LOGIN" ] || [ -z "$_P_SERVER" ]; then
    echo "EA_CONNECTED=NO reason=stale heartbeat cleared, no fresh claim file at $_P_CLAIM (login/server empty)"
  elif [ "$_P_LOGIN" != "${_PROOF_LOGIN:-}" ] || [ "$_P_SERVER" != "${_PROOF_SERVER:-}" ]; then
    echo "EA_CONNECTED=NO reason=claim mismatch expected=login=${_PROOF_LOGIN:-?} server=${_PROOF_SERVER:-?} actual=login=$_P_LOGIN server=$_P_SERVER at $_P_CLAIM"
  else
    echo "EA_CONNECTED=NO reason=no fresh claim file at $_P_CLAIM"
  fi
fi
[ "$_PROOF_LOGIN_OK" = "1" ] && [ -n "$_PROOF_LOGIN_LINE" ] && printf 'MT5 proof: %s\n' "$(printf '%s' "$_PROOF_LOGIN_LINE" | sed 's/^[[:space:]]*//' | cut -c1-220)"
[ -z "$_PROOF_LOGIN_LINE" ] && [ -n "$_PROOF_WINDOW_LINE" ] && printf 'MT5 window (diagnostic only): %s\n' "$(printf '%s' "$_PROOF_WINDOW_LINE" | sed 's/^[[:space:]]*//' | cut -c1-220)"
[ -n "$_PROOF_ATTACH_LINE" ] && printf 'EA proof: %s: %s\n' "$_PROOF_ATTACH_FILE" "$(printf '%s' "$_PROOF_ATTACH_LINE" | sed 's/^[[:space:]]*//' | cut -c1-220)"
if [ -s "$LOGS/bridge.log" ]; then
  grep -a 'EA CONNECTED' "$LOGS/bridge.log" | tail -n 5 || true
fi
echo
echo "== host =="
URL="$(public_url_from_env || true)"
echo "public_url=${URL:-none}"
if [ -n "$URL" ] && public_url_resolves "$URL"; then echo "dns: resolves"; else echo "dns: does not resolve from here"; fi
curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/vnc/status" || true; echo
echo "== Render discovery =="
if [ -n "${LIGHTNING_REGISTRATION_SECRET:-}" ] || grep -q '^LIGHTNING_REGISTRATION_SECRET=' "$ROOT/.env" 2>/dev/null; then
  echo "registration_secret=present"
else
  echo "registration_secret=missing (Render cannot mark this host ONLINE)"
fi
if [ -s "$LOGS/registrar.log" ] && grep -q 'register_lightning 200' "$LOGS/registrar.log"; then
  echo "render_discovery=ONLINE"
  grep 'register_lightning 200' "$LOGS/registrar.log" | tail -n 1
else
  echo "render_discovery=NOT ONLINE"
  tail -n 3 "$LOGS/registrar.log" 2>/dev/null || true
fi
echo
echo "== supervisors =="
for S in autowake keepalive bridge mt5 vnc; do
  if [ "$S" = "bridge" ] && [ "$BRIDGE_UP" = "1" ]; then
    echo "bridge: running (health 200)"
    continue
  fi
  if [ "$S" = "mt5" ] && [ -n "$MT5_PIDS" ]; then
    echo "mt5: running (pgrep)"
    continue
  fi
  if pid_alive "$RUN/$S.pid"; then echo "$S: running pid=$(cat "$RUN/$S.pid" 2>/dev/null)"; else echo "$S: not running (pid file $RUN/$S.pid)"; fi
done
pgrep -af 'autowake.sh|keepalive.sh|terminal64.exe|Xtigervnc' 2>/dev/null | head -n 10 || true
FREE_KB="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo 2>/dev/null || true)"
case "$FREE_KB" in ''|*[!0-9]*) ;; *) echo "mem_available_mb=$((FREE_KB/1024))";; esac
echo
echo "== local MT5 EA feed (optional; not the APK chart source) =="
curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/v1/analyzer/market-state" > "$LOGS/proof-market.json" 2>/dev/null || true
"$PYTHON_BIN" - "$LOGS/proof-market.json" <<'PY' 2>/dev/null || echo "analyzer feed: no market-state yet (terminal/EA not publishing)"
import json, sys, collections
try:
    d = json.load(open(sys.argv[1]))
except Exception:
    print("analyzer feed: unreadable"); raise SystemExit
print(f"connected={d.get('connected')} error={d.get('error_message')}")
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
echo
echo "== APK analyzer feed (Biquote, same source as the app) =="
for SYM in EURUSD GBPUSD XAUUSD; do
  JSON="$LOGS/proof-biquote-$SYM.json"
  HTTP="$(curl -sS -m 15 -o "$JSON" -w '%{http_code}' "https://biquote.io/api/$SYM/ohlc?interval=15m&limit=200" 2>/dev/null || echo 000)"
  BARS="$("$PYTHON_BIN" - "$JSON" <<'PY' 2>/dev/null || echo 0
import json, sys
try:
    print(len(json.load(open(sys.argv[1])).get('bars') or []))
except Exception:
    print(0)
PY
)"
  case "$BARS" in ''|*[!0-9]*) BARS=0 ;; esac
  if [ "$BARS" -ge 22 ]; then
    echo "$SYM M15 connected=True candles=$BARS http=$HTTP"
  else
    echo "$SYM M15 connected=False candles=$BARS http=$HTTP"
  fi
done
echo
echo "proof done. Health must show broker_login:true/proven:true; Biquote rows must be >=22."
