#!/usr/bin/env bash
# Registrar: POST the Lightning public URL to Render every 20s (lease is 75s).
# Self-healing rules (permanent):
#  - URL comes ONLY from public_url_from_env, which prefers
#    LIGHTNING_CLOUDSPACE_HOST + port 8000 -> https://8000-<id>.studios.litng.ai
#  - platform.lightning.ai / web-ui proxy URLs are rejected here too, even if
#    a stale saved file or env var contains one (they cause Render 422).
#  - A bad code (401/422/000) is logged every cycle. It never exits silently.
#  - If this loop dies, autowake.sh restarts it (start_registrar_bg).
set -uo pipefail
. "$(dirname "$(readlink -f "$0")")/common.sh"
RENDER_URL="https://destinedfx-managed-bridge.onrender.com/bridge/register_lightning"
while true; do
  URL="$(public_url_from_env 2>/dev/null || true)"
  case "$URL" in
    *platform.lightning.ai*|*web-ui*|"") URL="$(public_url 2>/dev/null || true)" ;;
  esac
  case "$URL" in
    *platform.lightning.ai*|*web-ui*) URL="" ;;
  esac
  SECRET="${LIGHTNING_REGISTRATION_SECRET:-}"
  if [ -n "$URL" ] && [ -n "$SECRET" ]; then
    CODE=$(curl -s -m 10 -o /tmp/registrar_body.$$ -w '%{http_code}' -X POST "$RENDER_URL" -H "Content-Type: application/json" -H "Authorization: Bearer $SECRET" -d "{\"url\":\"$URL\",\"auto_wake_status\":\"ACTIVE\"}" || echo 000)
    BODY="$(head -c 160 /tmp/registrar_body.$$ 2>/dev/null || true)"
    rm -f /tmp/registrar_body.$$ 2>/dev/null || true
    log "register_lightning $CODE $URL $BODY"
    if [ "$CODE" != "200" ]; then
      log "register_lightning PROBLEM code=$CODE (401=secret mismatch on Render vs .env, 422=URL rejected, 000=Render unreachable). Retrying in 20s."
    fi
  else
    log "register_lightning skipped: url_or_secret_missing url_present=$([ -n "$URL" ] && echo yes || echo no) secret_present=$([ -n "$SECRET" ] && echo yes || echo no)"
  fi
  sleep 20
done
