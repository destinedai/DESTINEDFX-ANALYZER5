#!/usr/bin/env bash
# Run this once each time the Lightning studio starts.
#   ./on_studio_start.sh
# It starts everything in the background and returns at once, so it is safe to
# put at the end of ~/.bashrc or ~/.studiorc. ./drive.sh installs it there.
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/scripts/lightning/common.sh"

if bridge_ok; then
  log "Bridge already up; nothing to do"
  exit 0
fi

nohup "$ROOT/drive.sh" >> "$LOGS/studio-start.log" 2>&1 &
log "Started drive.sh in the background; see $LOGS/studio-start.log"
