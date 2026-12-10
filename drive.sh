#!/usr/bin/env bash
# DESTINEDFX on Lightning AI Studio: one command, everything on.
#
#   ./drive.sh
#
# It sets up Python and the keys, starts the Bridge (8000), VNC (5901),
# noVNC (6080), Wine + MT5, auto-pairing, auto-wake and keepalive, finds the
# public URL by itself, and prints one READY line.
#
#   ./drive.sh stop     stop everything
#   ./drive.sh status   show state
#
# Optional switches:
#   SKIP_VNC=1   no desktop
#   SKIP_MT5=1   no Wine/MT5
#   SKIP_VENV=1  never make a venv; use the conda/system python
#   USE_CONDA=1  use the conda python on purpose
#   FORCE_SETUP=1 reinstall the desktop and MT5 packages
set -uo pipefail
cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"

case "${1:-start}" in
  stop) exec "$ROOT/stop_all_lightning.sh" ;;
  status) exec "$ROOT/status_lightning.sh" ;;
  start|"") ;;
  *) echo "Usage: ./drive.sh [start|stop|status]" >&2; exit 2 ;;
esac

# Lightning is the default host. Codespaces and a local box keep working.
MODE="local"
case "$ROOT" in /teamspace/*) MODE="lightning" ;; esac
if [ -n "${LIGHTNING_CLOUD_SPACE_ID:-}${LIGHTNING__STUDIO_URL:-}${TEAMSPACE:-}${STUDIOS:-}" ]; then
  MODE="lightning"
fi
if [ "${CODESPACES:-}" = "true" ] && [ "$MODE" != "lightning" ]; then MODE="codespaces"; fi

export AUTO_WAKE="${AUTO_WAKE:-true}"
export DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS="${DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS:-0}"
export AUTO_PAIRING="${AUTO_PAIRING:-true}"
export BRIDGE_HOST_PROFILE="${BRIDGE_HOST_PROFILE:-EPHEMERAL}"
export EXPORTED_PLACEHOLDER=""
export EXECUTION_STORAGE_DURABLE="${EXECUTION_STORAGE_DURABLE:-true}"
export ALLOW_LOCAL_HTTP="${ALLOW_LOCAL_HTTP:-true}"
export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"

step() { printf '\n== %s ==\n' "$*"; }
ok()   { printf '   ok: %s\n' "$*"; }
warn() { printf '   note: %s\n' "$*"; }

chmod +x "$ROOT/drive.sh" "$ROOT"/*.sh "$ROOT/scripts/lightning/"*.sh "$ROOT/scripts/lightning/"*.py 2>/dev/null || true

step "1/7 Python and keys (no venv)"
NEED_SETUP=1
if [ "${FORCE_SETUP:-0}" != "1" ] && [ -s "$DATA/setup.ok" ] && bridge_python_ready; then
  NEED_SETUP=0
fi
if [ "$NEED_SETUP" = "1" ]; then
  "$ROOT/lightning_setup.sh" || { echo "ERROR: setup failed." >&2; exit 1; }
fi
PYTHON_BIN="$(bridge_python || true)"
export PYTHON_BIN
bridge_python_ready || { echo "ERROR: the Bridge Python packages are missing." >&2; exit 1; }
ok "python ready: $PYTHON_BIN"
