#!/usr/bin/env bash
# Find this host's public Bridge URL without asking the user.
#   ./scripts/lightning/detect_public_url.sh          print the URL, or nothing
#   ./scripts/lightning/detect_public_url.sh --save   also write .data/bridge_public_url.txt
# Order: explicit env, saved file, Lightning studio id, Lightning studio URL.
# Every candidate must answer a real HTTPS /health with "status":"ok".
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

SAVE=0
[ "${1:-}" = "--save" ] && SAVE=1

verify() {
  local url="${1%/}"
  case "$url" in https://*) ;; *) return 1 ;; esac
  local body
  body="$(curl -s -m 10 -H 'X-Forwarded-Proto: https' "$url/health" 2>/dev/null)"
  printf '%s' "$body" | grep -q '"status":"ok"'
}

candidates() {
  printf '%s\n' "${BRIDGE_PUBLIC_URL:-}" "${LIGHTNING_PUBLIC_URL:-}"
  [ -s "$PUBLIC_URL_FILE" ] && cat "$PUBLIC_URL_FILE"
  local space="${LIGHTNING_CLOUD_SPACE_ID:-${LIGHTNING_STUDIO_ID:-}}"
  if [ -n "$space" ]; then
    printf 'https://%s-%s.cloudspaces.litng.ai\n' "$BRIDGE_PORT" "$space"
    printf 'https://%s-%s.cloudspaces.litng.ai\n' "$space" "$BRIDGE_PORT"
  fi
  local studio="${LIGHTNING__STUDIO_URL:-${LIGHTNING_STUDIO_URL:-}}"
  if [ -n "$studio" ]; then
    printf '%s\n' "$studio" | sed -n 's#^\(https://[^/]*\).*#\1#p'
  fi
}

FOUND=""
while IFS= read -r candidate; do
  [ -n "$candidate" ] || continue
  if verify "$candidate"; then FOUND="${candidate%/}"; break; fi
done < <(candidates | awk 'NF' | awk '!seen[$0]++')

if [ -n "$FOUND" ]; then
  if [ "$SAVE" = "1" ]; then save_public_url "$FOUND" || true; fi
  printf '%s\n' "$FOUND"
  exit 0
fi
exit 1
