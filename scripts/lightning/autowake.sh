#!/usr/bin/env bash
# Auto-wake supervisor: ping the Bridge, keep the studio busy, restart what died.
#   ./scripts/lightning/autowake.sh        run forever
#   ./scripts/lightning/autowake.sh --once one check, then exit
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

# Resume supervision for the terminal that was actually logged in.
if [ -z "${MT5_BROKER:-}" ] && [ -s "$RUN/active_broker" ]; then
  export MT5_BROKER="$(tr -d ' \r\n' < "$RUN/active_broker")"
fi
ONCE=0
FORCE=0
case "${1:-}" in
  --once) ONCE=1 ;;
  --force) FORCE=1 ;;
esac

lock_and_run() {
  exec 9> "$RUN/autowake.lock"
  if command -v flock >/dev/null 2>&1; then
    flock -n 9 || { log "Auto-wake is already running"; exit 0; }
  fi
}

restart_bridge() {
  log "Bridge is down. Restarting."
  fuser -k "${BRIDGE_PORT}/tcp" >/dev/null 2>&1 || true
  sleep 1
  start_bridge_bg || log "Bridge restart failed"
}

check_once() {
  local fails=0
  if [ "$(cat "$RUN/health_fails" 2>/dev/null || echo 0)" -gt 0 ]; then
    fails="$(cat "$RUN/health_fails")"
  fi
  if bridge_ok; then
    echo 0 > "$RUN/health_fails"
    log "health ok"
  else
    fails=$((fails + 1))
    echo "$fails" > "$RUN/health_fails"
    log "health fail $fails/$HEALTH_FAIL_LIMIT"
    if [ "$fails" -ge "$HEALTH_FAIL_LIMIT" ]; then
      restart_bridge
      echo 0 > "$RUN/health_fails"
    fi
  fi
  # Only manage the desktop when this host really runs one.
  if [ -f "$RUN/vnc.started" ] && [ "${SKIP_VNC:-0}" != "1" ]; then
    if ! pgrep -f 'Xtigervnc.*:1' >/dev/null 2>&1; then
      log "VNC is down. Restarting."
      start_vnc_bg
    fi
    if [ "${SKIP_MT5:-0}" != "1" ] && [ -f "$RUN/mt5.started" ] && ! broker_terminal_running "${MT5_BROKER:-DERIV}"; then
      log "MT5 is down. Restarting."
      start_mt5_bg
    fi
  fi
  save_public_url || true
  start_registrar_bg || true
}

if [ "$FORCE" = "1" ]; then
  restart_bridge
  echo 0 > "$RUN/health_fails"
  exit 0
fi

if [ "$ONCE" = "1" ]; then
  check_once
  exit 0
fi

lock_and_run
log "Auto-wake started (every ${KEEPALIVE_SECONDS}s, restart after ${HEALTH_FAIL_LIMIT} fails)"
while true; do
  check_once
  sleep "$KEEPALIVE_SECONDS"
done
