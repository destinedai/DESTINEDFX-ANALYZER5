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
  PYTHON="$STATE/venv/bin/python"; [[ -x "$PYTHON" ]] || PYTHON=python3
  "$PYTHON" -c 'import jwt, cryptography' 2>/dev/null || "$PYTHON" -m pip install --quiet PyJWT cryptography || "$PYTHON" -m pip install --quiet --user PyJWT cryptography || echo "postStart: pip install PyJWT FAILED"
  # Detached registration retry (12 x 15s) so the Bridge appears in /bridge/discovery without manual commands.
  setsid bash -c '
    for i in $(seq 1 12); do
      if "$0" "$1/scripts/host/register_main_bridge.py" --support-url "$DESTINEDFX_RENDER_SUPPORT_URL" --once; then
        echo "register attempt=$i OK; continuous heartbeat every 20s (lease <=75s)"
        exec "$0" "$1/scripts/host/register_main_bridge.py" --support-url "$DESTINEDFX_RENDER_SUPPORT_URL" --interval 20
      fi
      echo "register attempt=$i FAILED; retry in 15s"; sleep 15
    done
    echo "register gave up after 12 attempts"
  ' "$PYTHON" "$ROOT" >>"$LOG" 2>&1 < /dev/null &
  echo "postStart: registration retry loop started · log $LOG"
  exit 0
fi
exec bash "$ROOT/deploy/codespaces/start-demo.sh" "${1:-wait}"
