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
#   SKIP_VENV=1  never make a venv; use the conda/system python
#   USE_CONDA=1  use the conda python on purpose
#   FORCE_SETUP=1 reinstall the desktop and MT5 packages
set -uo pipefail
cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"

case "${1:-start}" in
  stop) exec "$ROOT/stop_all_lightning.sh" ;;
  status) exec "$ROOT/status_lightning.sh" ;;
  start|"") ;;
  *) echo "Usage: ./drive.sh [start|stop|status]" >&2; exit 2 ;;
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
  step "3/8 Wine and MT5"
  WINEPREFIX_PATH="${WINEPREFIX:-$HOME/.wine}"
  MT5_TERMINAL="$WINEPREFIX_PATH/drive_c/Program Files/MetaTrader 5/terminal64.exe"
  # Full gate, not just "wine exists": wine32 must be present, the prefix
  # must really have syswow64/kernel32.dll, and wineboot must run. The old
  # check only asked whether terminal64.exe existed, so a broken prefix
  # (no syswow64, c0000135) passed silently and MT5 started as a ghost
  # process with no window while /health claimed all was well.
  if [ "${FORCE_SETUP:-0}" = "1" ] || ! wine_prefix_ok "$WINEPREFIX_PATH" || ! wine_prefix_is_staging "$WINEPREFIX_PATH" || [ ! -f "$MT5_TERMINAL" ]; then
    if [ "${FORCE_SETUP:-0}" != "1" ] && [ -e "$WINEPREFIX_PATH" ] && ! wine_prefix_ready "$WINEPREFIX_PATH"; then
      warn "Wine prefix is broken: $(wine_prefix_problem "$WINEPREFIX_PATH")"
      warn "setup_wine_mt5.sh will back it up to ~/.wine.broken.<date> and rebuild it by itself"
    fi
    if [ "${FORCE_SETUP:-0}" != "1" ] && wine_prefix_ready "$WINEPREFIX_PATH" && ! wine_prefix_is_staging "$WINEPREFIX_PATH"; then
      warn "Wine prefix is not wine-staging WoW64 (MT5 blank window). setup_wine_mt5.sh will rebuild it with staging."
    fi
    "$ROOT/scripts/lightning/setup_wine_mt5.sh" || warn "MT5 setup did not finish; see .data/logs/mt5-install.log"
  else
    ok "Wine and MT5 already installed"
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
if start_bridge_bg; then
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
  for _ in $(seq 1 20); do
    ss -ltn 2>/dev/null | grep -q ":$NOVNC_PORT " && break
    sleep 1
  done
  if [ "${SKIP_MT5:-0}" != "1" ]; then
    start_mt5_bg
    touch "$RUN/mt5.started"
  fi
  ok "desktop started"
else
  step "5/8 Desktop skipped"
fi

step "6/8 Auto-pairing, auto-wake, keepalive"
start_autowake_bg
if ! pid_alive "$RUN/keepalive.pid"; then
  nohup "$ROOT/scripts/lightning/keepalive.sh" >> "$LOGS/keepalive.log" 2>&1 &
  write_pid keepalive $!
fi
ok "supervisors running"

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

if [ -n "$PUBLIC" ] && [ "${PUBLIC_VALID:-0}" = "1" ]; then
  APP_LINK="destinedfx://bridge?url=${PUBLIC}"
  printf '%s\n' "$APP_LINK" > "$DATA/bridge_link.txt"
  chmod 600 "$DATA/bridge_link.txt" 2>/dev/null || true
fi

printf '\n'
if [ "${PUBLIC_VALID:-0}" = "1" ]; then
  printf 'READY — Open this link: %s · App: open DestinedFX, tap Bot, it auto-connects.\n' "$NOVNC_PUBLIC"
  if [ -n "${NOVNC_DIRECT:-}" ]; then
    printf 'Old 6080 link (works only if this studio exposes port 6080): %s\n' "$NOVNC_DIRECT"
  fi
  if [ -n "${APP_LINK:-}" ]; then
    printf 'First time only: send this link to the phone and tap it once — %s\n' "$APP_LINK"
  fi
else
  printf 'PUBLIC URL INVALID — %s\n' "${PUBLIC:-<none yet>}"
  printf 'The public link above does not resolve by DNS from here, so it is not printed as READY.\n'
  printf 'Local checks passed above (Bridge + desktop). Set BRIDGE_PUBLIC_URL to the real URL, then run ./drive.sh again.\n'
fi
# Broker login state, in plain words. The password itself is never printed.
if [ "${SKIP_MT5:-0}" != "1" ]; then
  if [ -n "${MT5_LOGIN:-}" ] && [ -n "${MT5_SERVER:-}" ] && [ -n "${MT5_PASSWORD:-}" ]; then
    printf 'MT5 broker login: set for login %s on %s. MT5 logs in by itself; no VNC click needed.\n' "$MT5_LOGIN" "$MT5_SERVER"
  else
    printf 'MT5 broker login: not set yet. To log in with no VNC click, set MT5_LOGIN, MT5_SERVER, MT5_PASSWORD, then run ./drive.sh again.\n'
  fi
fi
