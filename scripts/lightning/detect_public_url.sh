#!/usr/bin/env bash
# Find this host's public Bridge URL without asking the user.
#   ./scripts/lightning/detect_public_url.sh          print the URL, or nothing
#   ./scripts/lightning/detect_public_url.sh --save   also write .data/bridge_public_url.txt
# Builds the URL from env only (common.sh: BRIDGE_PUBLIC_URL, VSCODE_PROXY_URI,
# LIGHTNING_CLOUDSPACE_HOST with studios.litng.ai). Never guesses a host.
# Prints only a URL whose host resolves by DNS. No HTTP probe: from inside
# the studio the public name often cannot be curled, so a probe proves nothing.
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

SAVE=0
[ "${1:-}" = "--save" ] && SAVE=1

candidates() {
  local built
  built="$(public_url_from_env 2>/dev/null || true)"
  [ -n "$built" ] && printf '%s\n' "$built"
  printf '%s\n' "${BRIDGE_PUBLIC_URL:-}" "${LIGHTNING_PUBLIC_URL:-}"
  [ -s "$PUBLIC_URL_FILE" ] && cat "$PUBLIC_URL_FILE"
}

FOUND=""
while IFS= read -r candidate; do
  [ -n "$candidate" ] || continue
  case "$candidate" in https://*) ;; *) continue ;; esac
  if public_url_resolves "$candidate"; then FOUND="${candidate%/}"; break; fi
done < <(candidates | awk 'NF' | awk '!seen[$0]++')

if [ -n "$FOUND" ]; then
  if [ "$SAVE" = "1" ]; then save_public_url "$FOUND" || true; fi
  printf '%s\n' "$FOUND"
  exit 0
fi
exit 1
