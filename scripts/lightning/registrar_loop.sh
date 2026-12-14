#!/usr/bin/env bash
set -uo pipefail
. "$(dirname "$(readlink -f "$0")")/common.sh"
while true; do
  URL="$(public_url_from_env 2>/dev/null || public_url 2>/dev/null || true)"
  SECRET="${LIGHTNING_REGISTRATION_SECRET:-}"
  if [ -n "$URL" ] && [ -n "$SECRET" ]; then
    CODE=$(curl -s -m 10 -o /dev/null -w '%{http_code}' -X POST https://destinedfx-managed-bridge.onrender.com/bridge/register_lightning -H "Content-Type: application/json" -H "Authorization: Bearer $SECRET" -d "{\"url\":\"$URL\",\"auto_wake_status\":\"ACTIVE\"}" || echo 000)
    log "register_lightning $CODE $URL"
  else
    log "register_lightning skipped: url_or_secret_missing"
  fi
  sleep 20
done
