#!/bin/bash
set -e
cd /workspaces/DESTINEDFX-ANALYZER5
pkill -f uvicorn || true
sleep 2

export CREDENTIALS_FERNET_KEY=$(python3 -c "from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())")
export WORKER_BOOTSTRAP_TOKEN=$(python3 -c "import secrets; print(secrets.token_urlsafe(32))")
export BRIDGE_BASE_URL='https://7q9p246gg-8000.app.github.dev'
export PYTHONPATH=/workspaces/DESTINEDFX-ANALYZER5/bridge:$PYTHONPATH

echo "BRIDGE_BASE_URL=$BRIDGE_BASE_URL"
echo "FERNET_LEN=${#CREDENTIALS_FERNET_KEY} TOKEN_LEN=${#WORKER_BOOTSTRAP_TOKEN}"

# Try auto-forward port for Codespaces, if gh dey available
(gh codespace ports forward 8000:8000 > /tmp/forward.log 2>&1 &) || true

uvicorn bridge.app:app --host 0.0.0.0 --port 8000
