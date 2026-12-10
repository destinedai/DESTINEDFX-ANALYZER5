#!/usr/bin/env bash
# Keep the studio busy: one real request every 60s so it does not fall asleep.
#   ./scripts/lightning/keepalive.sh          run forever
#   ./scripts/lightning/keepalive.sh --once   one ping, then exit
# Auto-wake handles restarts. This script only keeps traffic and CPU activity.
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

ONCE=0
[ "${1:-}" = "--once" ] && ONCE=1

ping_once() {
  local code
  code="$(curl -s -m 8 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$BRIDGE_PORT/health" 2>/dev/null)"
  curl -s -m 5 -o /dev/null "http://127.0.0.1:$NOVNC_PORT/" 2>/dev/null || true
  printf '%s health=%s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "${code:-000}" >> "$LOGS/keepalive.log"
  [ "$code" = "200" ]
}

if [ "$ONCE" = "1" ]; then
  ping_once
  exit $?
fi

printf '%s Auto-wake ping loop started (every %ss)\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$KEEPALIVE_SECONDS" >> "$LOGS/keepalive.log"
while true; do
  ping_once || true
  sleep "$KEEPALIVE_SECONDS"
done
