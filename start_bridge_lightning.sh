#!/usr/bin/env bash
# Start the Bridge on Lightning AI Studio with one command.
#   ./start_bridge_lightning.sh
# The database and the keys stay in .data/, so a restart keeps the vault.
set -euo pipefail

cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"
export PYTHONPATH="$ROOT/bridge:${PYTHONPATH:-}"

# Lightning AI Studio: /teamspace/studios/this_studio/... behind a TLS proxy.
# Codespaces sets CODESPACES=* and GITHUB_CODESPACES_* instead of these.
LIGHTNING_MODE=0
if [ -n "${LIGHTNING__STUDIO_URL:-}${LIGHTNING_STUDIO_ID:-}${TEAMSPACE:-}${STUDIOS:-}" ]; then
  LIGHTNING_MODE=1
fi
case "$ROOT" in /teamspace/*) LIGHTNING_MODE=1 ;; esac

DATA_DIR="${BRIDGE_DATA_DIR:-$ROOT/.data}"
SECRETS_DIR="${BRIDGE_SECRETS_DIR:-$DATA_DIR/secrets}"
mkdir -p "$DATA_DIR" "$DATA_DIR/runtime" "$DATA_DIR/logs" "$DATA_DIR/pairing" "$SECRETS_DIR"
chmod 700 "$SECRETS_DIR" 2>/dev/null || true

export BRIDGE_DB_PATH="${BRIDGE_DB_PATH:-$DATA_DIR/bridge.sqlite3}"
export DESTINEDFX_HOST_CONTROL_DIR="${DESTINEDFX_HOST_CONTROL_DIR:-$DATA_DIR/runtime}"
export BRIDGE_PORT="${BRIDGE_PORT:-8000}"
export BRIDGE_BASE_URL="${BRIDGE_BASE_URL:-http://localhost:$BRIDGE_PORT}"
RUN_DIR="${BRIDGE_RUN_DIR:-$DATA_DIR/run}"
mkdir -p "$RUN_DIR"

bridge_listener_pid() {
  local pid=""
  if command -v ss >/dev/null 2>&1; then
    pid="$(ss -tlnp 2>/dev/null | grep ":$BRIDGE_PORT " | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2 || true)"
  fi
  if [ -z "$pid" ] && command -v lsof >/dev/null 2>&1; then
    pid="$(lsof -t -i ":$BRIDGE_PORT" 2>/dev/null | head -1 || true)"
  fi
  if [ -z "$pid" ]; then
    pid="$(pgrep -f 'uvicorn bridge.app:app' 2>/dev/null | head -1 || true)"
  fi
  printf '%s\n' "$pid"
}

# These defaults are safe on every host and keep the vault working even when
# detection fails: the DB is on local disk, so storage is durable, and plain
# HTTP is accepted only while the Bridge is not publicly exposed.
export BRIDGE_HOST_PROFILE="${BRIDGE_HOST_PROFILE:-EPHEMERAL}"
export EXECUTION_STORAGE_DURABLE="${EXECUTION_STORAGE_DURABLE:-true}"
export ALLOW_LOCAL_HTTP="${ALLOW_LOCAL_HTTP:-true}"
# Keep the studio awake and pair the app without a manual token.
export AUTO_WAKE="${AUTO_WAKE:-true}"
export DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS="${DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS:-0}"
export AUTO_PAIRING="${AUTO_PAIRING:-true}"
export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"
# Wine/MT5 env, so the Bridge reports the real prefix and display (:1).
export DISPLAY="${DISPLAY:-:1}"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
# One worker only: the Bridge keeps its state in one process. Note: the
# code-server extensionHost in this studio can take about 10 GB of RAM;
# if the box runs out of memory, that host process is the first suspect.
echo "Note: Bridge runs with --workers 1. The code-server extensionHost can use about 10 GB RAM on this studio; watch free memory if the Bridge is slow."
export CREDENTIALS_FERNET_KEY_FILE="${CREDENTIALS_FERNET_KEY_FILE:-$SECRETS_DIR/CREDENTIALS_FERNET_KEY}"
export WORKER_BOOTSTRAP_TOKEN_FILE="${WORKER_BOOTSTRAP_TOKEN_FILE:-$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN}"

# One Python for the Bridge. Lightning blocks venv, so the studio uses the conda
# python that lightning_setup.sh recorded in .data/python_bin.
if [ -z "${PYTHON_BIN:-}" ]; then
  if [ -s "$DATA_DIR/python_bin" ] && [ -x "$(cat "$DATA_DIR/python_bin")" ]; then
    PYTHON_BIN="$(cat "$DATA_DIR/python_bin")"
  elif [ -x "$ROOT/.venv-bridge/bin/python" ]; then
    PYTHON_BIN="$ROOT/.venv-bridge/bin/python"
  else
    PYTHON_BIN="$(command -v python || command -v python3)"
  fi
fi
export PYTHON_BIN

make_key() {
  # Reuse an existing key. A new key on every start makes the old vault and the
  # stored credentials unreadable, so never regenerate a non-empty file.
  local path="$1"
  if [ ! -s "$path" ]; then
    "$PYTHON_BIN" -c 'from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())' > "$path"
  fi
  chmod 600 "$path"
}

make_token() {
  local path="$1"
  if [ ! -s "$path" ]; then
    "$PYTHON_BIN" -c 'import secrets; print(secrets.token_urlsafe(32))' > "$path"
  fi
  chmod 600 "$path"
}

# A non-empty vault without its key cannot be recovered by generating a new key.
if [ -s "$BRIDGE_DB_PATH" ] && [ ! -s "$CREDENTIALS_FERNET_KEY_FILE" ]; then
  echo "ERROR: $BRIDGE_DB_PATH exists but $CREDENTIALS_FERNET_KEY_FILE is missing." >&2
  echo "Restore the Fernet key from backup. Generating a new key would make the vault unreadable." >&2
  exit 1
fi
make_key "$CREDENTIALS_FERNET_KEY_FILE"
make_token "$WORKER_BOOTSTRAP_TOKEN_FILE"

FERNET_LEN=$(tr -d '\n' < "$CREDENTIALS_FERNET_KEY_FILE" | wc -c)
TOKEN_LEN=$(tr -d '\n' < "$WORKER_BOOTSTRAP_TOKEN_FILE" | wc -c)
echo "PWD=$ROOT"
echo "MODE=$([ "$LIGHTNING_MODE" = "1" ] && echo lightning || echo codespaces-or-local)"
echo "DB=$BRIDGE_DB_PATH"
echo "FERNET_LEN=$FERNET_LEN TOKEN_LEN=$TOKEN_LEN"
if [ "$FERNET_LEN" -ne 44 ] || [ "$TOKEN_LEN" -lt 32 ]; then
  echo "ERROR: the key files are corrupt (Fernet must be 44 characters, token at least 32)." >&2
  echo "Do NOT delete or regenerate them: the encrypted vault needs the same key." >&2
  echo "Restore the files under .data/secrets from a backup, then run this script again." >&2
  exit 1
fi

# One Bridge per port. A second copy would open the same SQLite database with
# a different process state, so an already-answering Bridge is reused as is.
if curl -s -m 3 "http://127.0.0.1:$BRIDGE_PORT/health" 2>/dev/null | grep -q '"status"'; then
  _bridge_pid="$(bridge_listener_pid)"
  [ -n "$_bridge_pid" ] && printf '%s\n' "$_bridge_pid" > "$RUN_DIR/bridge.pid"
  echo "Bridge already answers on port $BRIDGE_PORT; this script will not start a second copy."
  echo "Use ./drive.sh status, or stop the running Bridge first if you really need a restart."
  exit 0
fi

PUBLIC_URL="$(./scripts/lightning/detect_public_url.sh 2>/dev/null || true)"
if [ -z "$PUBLIC_URL" ]; then
  PUBLIC_URL="${BRIDGE_PUBLIC_URL:-${LIGHTNING_PUBLIC_URL:-}}"
fi
echo "Profile=$BRIDGE_HOST_PROFILE Durable=$EXECUTION_STORAGE_DURABLE LocalHTTP=$ALLOW_LOCAL_HTTP AUTO_WAKE=$AUTO_WAKE"
echo "Local health:  http://localhost:$BRIDGE_PORT/health"
if [ -n "$PUBLIC_URL" ]; then
  echo "Public URL:    $PUBLIC_URL"
else
  echo "Public URL:    not found yet (VSCODE_PROXY_URI / LIGHTNING_CLOUDSPACE_HOST unset)"
  echo "               set BRIDGE_PUBLIC_URL to pin the exact value"
fi

printf '%s\n' "$$" > "$RUN_DIR/bridge.pid"
exec "$PYTHON_BIN" -m uvicorn bridge.app:app \
  --host 0.0.0.0 --port "$BRIDGE_PORT" --workers 1 \
  --proxy-headers --forwarded-allow-ips "*"
