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
  # Ubuntu 24.04 system python3 is PEP 668 "externally-managed", so plain/--user pip installs fail there.
  # Prefer the private venv (create it if missing); only fall back to system pip with explicit flags.
  PYTHON="$STATE/venv/bin/python"
  if [[ ! -x "$PYTHON" ]]; then
    echo "postStart: venv missing at $STATE/venv; creating: python3 -m venv $STATE/venv"
    python3 -m venv "$STATE/venv" 2>&1 | tee -a "$LOG" || true
  fi
  [[ -x "$PYTHON" ]] || PYTHON=python3
  echo "postStart: python=$PYTHON"
  "$PYTHON" -m pip --version 2>&1 | tee -a "$LOG" || echo "postStart: '$PYTHON -m pip' unavailable" | tee -a "$LOG"
  pip3 --version 2>&1 | tee -a "$LOG" || true
  deps_ok() { "$PYTHON" -c 'import jwt, cryptography; print("jwt OK")'; }
  try_pip() { echo "postStart: try: $PYTHON -m pip install $*" | tee -a "$LOG"; "$PYTHON" -m pip install --quiet "$@" PyJWT cryptography 2>&1 | tee -a "$LOG"; return "${PIPESTATUS[0]}"; }
  if ! deps_ok 2>/dev/null; then
    try_pip || {
      "$PYTHON" -m pip --version >/dev/null 2>&1 || { echo "postStart: try: $PYTHON -m ensurepip --upgrade" | tee -a "$LOG"; "$PYTHON" -m ensurepip --upgrade 2>&1 | tee -a "$LOG" || true; }
      try_pip || try_pip --break-system-packages || try_pip --user --break-system-packages || try_pip --user || true
    }
  fi
  if ! deps_ok 2>&1 | tee -a "$LOG"; then
    echo "postStart: FATAL jwt/cryptography not importable with $PYTHON; registration NOT started. Full pip output: $LOG" | tee -a "$LOG" >&2
    echo "postStart: run manually: python3 -m venv $STATE/venv && $STATE/venv/bin/python -m pip install PyJWT cryptography && bash codespaces/start-live-bridge.sh --background" | tee -a "$LOG" >&2
    exit 1
  fi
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
