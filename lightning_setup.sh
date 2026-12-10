#!/usr/bin/env bash
# One-time import/setup for Lightning AI Studio.
#   ./lightning_setup.sh
# Then start the Bridge with:  ./start_bridge_lightning.sh
set -euo pipefail

cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"

echo "== DestinedFX Bridge: Lightning setup =="
echo "PWD=$ROOT"

PYTHON_BIN="${PYTHON_BIN:-python3}"
if ! command -v "$PYTHON_BIN" >/dev/null 2>&1; then
  echo "ERROR: python3 is missing. Install Python 3.10 or newer." >&2
  exit 1
fi
"$PYTHON_BIN" - <<'PY'
import sys
if sys.version_info < (3, 10):
    raise SystemExit("ERROR: Python 3.10 or newer is required; found %s" % sys.version.split()[0])
print("Python %s" % sys.version.split()[0])
PY

if [ ! -d "$ROOT/.venv-bridge" ]; then
  echo "-- creating .venv-bridge"
  "$PYTHON_BIN" -m venv "$ROOT/.venv-bridge"
fi
VENV_PY="$ROOT/.venv-bridge/bin/python"

echo "-- installing bridge/requirements.txt"
"$VENV_PY" -m pip install --quiet --upgrade pip
"$VENV_PY" -m pip install --quiet -r "$ROOT/bridge/requirements.txt"

DATA_DIR="${BRIDGE_DATA_DIR:-$ROOT/.data}"
SECRETS_DIR="${BRIDGE_SECRETS_DIR:-$DATA_DIR/secrets}"
mkdir -p "$DATA_DIR" "$DATA_DIR/runtime" "$DATA_DIR/logs" "$DATA_DIR/vnc" "$DATA_DIR/downloads" \
  "$DATA_DIR/pairing" "$DATA_DIR/run" "$SECRETS_DIR"
chmod 700 "$DATA_DIR/pairing" 2>/dev/null || true
chmod 700 "$SECRETS_DIR" 2>/dev/null || true

if [ ! -f "$ROOT/.env" ]; then
  if [ -f "$ROOT/.env.example" ]; then
    cp "$ROOT/.env.example" "$ROOT/.env"
    echo "-- created .env from .env.example (public client values only)"
  else
    : > "$ROOT/.env"
    echo "-- created an empty .env"
  fi
fi

# Keys live on the persistent /teamspace volume. A new Fernet key would make the
# existing vault and stored credentials unreadable, so only create them once.
if [ ! -s "$SECRETS_DIR/CREDENTIALS_FERNET_KEY" ]; then
  "$VENV_PY" -c 'from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())' \
    > "$SECRETS_DIR/CREDENTIALS_FERNET_KEY"
  echo "-- generated CREDENTIALS_FERNET_KEY"
fi
if [ ! -s "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN" ]; then
  "$VENV_PY" -c 'import secrets; print(secrets.token_urlsafe(32))' \
    > "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN"
  echo "-- generated WORKER_BOOTSTRAP_TOKEN"
fi
chmod 600 "$SECRETS_DIR/CREDENTIALS_FERNET_KEY" "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN"

FERNET_LEN=$(tr -d '\n' < "$SECRETS_DIR/CREDENTIALS_FERNET_KEY" | wc -c)
TOKEN_LEN=$(tr -d '\n' < "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN" | wc -c)
echo "FERNET_LEN=$FERNET_LEN TOKEN_LEN=$TOKEN_LEN"
if [ "$FERNET_LEN" -ne 44 ] || [ "$TOKEN_LEN" -lt 32 ]; then
  echo "ERROR: bad key length in $SECRETS_DIR" >&2
  exit 1
fi

chmod +x "$ROOT/drive.sh" \
  "$ROOT/start_bridge_lightning.sh" \
  "$ROOT/start_all_lightning.sh" \
  "$ROOT/stop_all_lightning.sh" \
  "$ROOT/status_lightning.sh" \
  "$ROOT/on_studio_start.sh" \
  "$ROOT/scripts/lightning/"*.sh \
  "$ROOT/scripts/lightning/"*.py 2>/dev/null || true

cat <<EOF

Setup finished.

1. Everything (Bridge, VNC, noVNC, Wine, MT5, auto-pair, auto-wake):
   ./start_all_lightning.sh
2. Only the Bridge:                            ./start_bridge_lightning.sh
3. Status / stop:                             ./status_lightning.sh  ./stop_all_lightning.sh
4. Check the Bridge in a second terminal:
   curl -s -H "X-Forwarded-Proto: https" http://localhost:8000/health
   curl -s http://localhost:8000/health
4. In the studio, open ports 8000 and 6080 in the Ports panel.
   Set BRIDGE_PUBLIC_URL if you want the exact URL printed.

EOF
