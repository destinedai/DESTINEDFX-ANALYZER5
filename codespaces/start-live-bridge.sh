#!/usr/bin/env bash
# Start or wake the Codespaces Main Bridge; no public URL is manually configured.
set -euo pipefail
# This file lives at <repo>/codespaces/, so the repo root is one level up.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[[ "${CODESPACES:-}" == "true" && -n "${CODESPACE_NAME:-}" ]] || {
  echo "Open this repository in GitHub Codespaces first." >&2
  exit 1
}
STATE="${DESTINEDFX_CODESPACES_STATE_DIR:-$HOME/.local/share/destinedfx-codespaces}"
mkdir -p "$ROOT/data" "$STATE/runtime"
chmod 700 "$ROOT/data" "$STATE" "$STATE/runtime"
export BRIDGE_DB_PATH="$ROOT/data/bridge.db"
export BRIDGE_ROLE=MAIN
export LIVE_EXECUTION_ENABLED=true
export MAIN_BRIDGE_LEASE_FILE="$STATE/runtime/main-bridge-lease.json"
export DESTINEDFX_RENDER_SUPPORT_URL="${DESTINEDFX_RENDER_SUPPORT_URL:-${MT5_MANAGED_SERVICE_URL:-https://destinedfx-managed-bridge.onrender.com}}"
LOG="$STATE/runtime/postStart-register.log"
echo "postStart: root=$ROOT support=$DESTINEDFX_RENDER_SUPPORT_URL codespace=$CODESPACE_NAME"

if [[ "${1:-wait}" == "--background" ]]; then
  bash "$ROOT/deploy/codespaces/start-demo.sh" --background
  echo "postStart: Main Bridge registration is owned by supervised start.sh after guarded service readiness."
  exit 0
fi
exec bash "$ROOT/deploy/codespaces/start-demo.sh" "${1:-wait}"