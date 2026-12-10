#!/usr/bin/env bash
# One-time setup for Lightning AI Studio.
#   ./lightning_setup.sh
#
# Lightning AI Studio blocks "python -m venv": one studio has one conda
# environment. So this script never has to create a venv. It uses the Python
# that already exists (conda, system or an old .venv-bridge) and only stops
# when a real Bridge dependency is missing.
#
# Switches:
#   SKIP_VENV=1    never create a venv; use the existing python
#   USE_CONDA=1    use the conda python on purpose
#   PYTHON_BIN=/path/to/python   use this interpreter
#   FORCE_SETUP=1  install the packages again
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"
note() { printf '   note: %s\n' "$*"; }
inform() { printf '%s\n' "-- $*"; }

PYTHON_BIN="${PYTHON_BIN:-}"
SKIP_VENV="${SKIP_VENV:-0}"
USE_CONDA="${USE_CONDA:-0}"

# Lightning puts the studio under /teamspace and sets these variables.
IS_LIGHTNING=0
case "$ROOT" in /teamspace/*) IS_LIGHTNING=1 ;; esac
if [ -n "${LIGHTNING_CLOUD_SPACE_ID:-}${LIGHTNING__STUDIO_URL:-}${TEAMSPACE:-}${STUDIOS:-}" ]; then
  IS_LIGHTNING=1
fi

python_ok() {
  [ -n "${1:-}" ] && [ -x "$1" ] || return 1
  "$1" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)' >/dev/null 2>&1
}

conda_python() {
  local candidate
  if [ -n "${CONDA_PREFIX:-}" ] && python_ok "$CONDA_PREFIX/bin/python"; then
    printf '%s\n' "$CONDA_PREFIX/bin/python"
    return 0
  fi
  if command -v conda >/dev/null 2>&1; then
    candidate="$(conda info --base 2>/dev/null)/bin/python"
    if python_ok "$candidate"; then printf '%s\n' "$candidate"; return 0; fi
  fi
  for candidate in "$HOME/miniconda3/bin/python" "$HOME/anaconda3/bin/python" \
                   /opt/conda/bin/python /usr/local/bin/python; do
    if python_ok "$candidate"; then printf '%s\n' "$candidate"; return 0; fi
  done
  return 1
}

system_python() {
  local candidate
  for candidate in python python3 python3.12 python3.11 python3.10; do
    candidate="$(command -v "$candidate" 2>/dev/null || true)"
    if python_ok "$candidate"; then printf '%s\n' "$candidate"; return 0; fi
  done
  return 1
}

deps_ready() { "$1" -c 'import fastapi, uvicorn, cryptography, websockets' >/dev/null 2>&1; }

install_requirements() {
  local py="$1"
  inform "installing bridge/requirements.txt with $py"
  "$py" -m ensurepip --upgrade >/dev/null 2>&1 || true
  "$py" -m pip install --quiet --disable-pip-version-check -r "$ROOT/bridge/requirements.txt" && return 0
  "$py" -m pip install --quiet --user --disable-pip-version-check -r "$ROOT/bridge/requirements.txt" && return 0
  return 1
}

# 1. An explicit interpreter wins.
if [ -n "$PYTHON_BIN" ]; then
  python_ok "$PYTHON_BIN" || { echo "ERROR: PYTHON_BIN=$PYTHON_BIN is not Python 3.10 or newer." >&2; exit 1; }
  inform "using PYTHON_BIN=$PYTHON_BIN"

# 2. An existing .venv-bridge stays in use (local boxes and old studios).
elif [ "$USE_CONDA" != "1" ] && [ "$SKIP_VENV" != "1" ] && python_ok "$ROOT/.venv-bridge/bin/python"; then
  PYTHON_BIN="$ROOT/.venv-bridge/bin/python"
  inform "using the existing .venv-bridge"

# 3. Conda on purpose, or a host that blocks venv: use what is already here.
elif [ "$USE_CONDA" = "1" ] || [ "$SKIP_VENV" = "1" ] || [ "$IS_LIGHTNING" = "1" ]; then
  PYTHON_BIN="$(conda_python || system_python || true)"
  if [ -z "$PYTHON_BIN" ]; then
    echo "ERROR: no Python 3.10+ found. Set PYTHON_BIN=/path/to/python." >&2
    exit 1
  fi
  inform "using the existing Python: $PYTHON_BIN"
  [ "$IS_LIGHTNING" = "1" ] && note "a studio allows one conda environment, so no venv is made"

# 4. Any other host: try a venv, and fall back if the host refuses it.
else
  if python_ok "$ROOT/.venv-bridge/bin/python"; then
    PYTHON_BIN="$ROOT/.venv-bridge/bin/python"
  else
    BASE_PY="$(system_python || conda_python || true)"
    if [ -z "$BASE_PY" ]; then
      echo "ERROR: no Python 3.10+ found. Set PYTHON_BIN=/path/to/python." >&2
      exit 1
    fi
    inform "creating .venv-bridge"
    if "$BASE_PY" -m venv "$ROOT/.venv-bridge" >/dev/null 2>&1 && python_ok "$ROOT/.venv-bridge/bin/python"; then
      PYTHON_BIN="$ROOT/.venv-bridge/bin/python"
    else
      note "this host does not allow a venv; using $BASE_PY directly"
      rm -rf "$ROOT/.venv-bridge" 2>/dev/null || true
      PYTHON_BIN="$BASE_PY"
    fi
  fi
fi

inform "Python: $PYTHON_BIN"
"$PYTHON_BIN" -c 'import sys; print("Python %s" % sys.version.split()[0])' || {
  echo "ERROR: $PYTHON_BIN does not run." >&2
  exit 1
}

# Packages are already there after the first run. Do not reinstall them.
if deps_ready "$PYTHON_BIN" && [ "${FORCE_SETUP:-0}" != "1" ]; then
  inform "Bridge packages already installed"
elif install_requirements "$PYTHON_BIN"; then
  inform "Bridge packages installed"
elif deps_ready "$PYTHON_BIN"; then
  note "pip could not update the packages, but the Bridge packages are present"
else
  echo "ERROR: the Bridge packages are missing and pip could not install them." >&2
  echo "       Try: $PYTHON_BIN -m pip install -r bridge/requirements.txt" >&2
  exit 1
fi

DATA_DIR="${BRIDGE_DATA_DIR:-$ROOT/.data}"
SECRETS_DIR="${BRIDGE_SECRETS_DIR:-$DATA_DIR/secrets}"
mkdir -p "$DATA_DIR" "$DATA_DIR/runtime" "$DATA_DIR/logs" "$DATA_DIR/vnc" "$DATA_DIR/downloads" \
  "$DATA_DIR/pairing" "$DATA_DIR/run" "$SECRETS_DIR"
chmod 700 "$DATA_DIR/pairing" 2>/dev/null || true
chmod 700 "$SECRETS_DIR" 2>/dev/null || true

if [ ! -f "$ROOT/.env" ]; then
  if [ -f "$ROOT/.env.example" ]; then
    cp "$ROOT/.env.example" "$ROOT/.env"
    inform "created .env from .env.example (public client values only)"
  else
    : > "$ROOT/.env"
    inform "created an empty .env"
  fi
fi

# Keys live on the persistent /teamspace volume. A new Fernet key would make the
# existing vault and stored credentials unreadable, so only create them once.
if [ ! -s "$SECRETS_DIR/CREDENTIALS_FERNET_KEY" ]; then
  "$PYTHON_BIN" -c 'from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())' \
    > "$SECRETS_DIR/CREDENTIALS_FERNET_KEY"
  inform "generated CREDENTIALS_FERNET_KEY"
fi
if [ ! -s "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN" ]; then
  "$PYTHON_BIN" -c 'import secrets; print(secrets.token_urlsafe(32))' \
    > "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN"
  inform "generated WORKER_BOOTSTRAP_TOKEN"
fi
chmod 600 "$SECRETS_DIR/CREDENTIALS_FERNET_KEY" "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN"

FERNET_LEN=$(tr -d '\n' < "$SECRETS_DIR/CREDENTIALS_FERNET_KEY" | wc -c)
TOKEN_LEN=$(tr -d '\n' < "$SECRETS_DIR/WORKER_BOOTSTRAP_TOKEN" | wc -c)
echo "FERNET_LEN=$FERNET_LEN TOKEN_LEN=$TOKEN_LEN"
if [ "$FERNET_LEN" -ne 44 ] || [ "$TOKEN_LEN" -lt 32 ]; then
  echo "ERROR: bad key length in $SECRETS_DIR" >&2
  exit 1
fi

# drive.sh and start_bridge_lightning.sh read this file, so they use the same
# Python as this script and skip the setup on the next run.
printf '%s\n' "$PYTHON_BIN" > "$DATA_DIR/python_bin"
chmod 600 "$DATA_DIR/python_bin" 2>/dev/null || true
printf 'ready\n' > "$DATA_DIR/setup.ok"

chmod +x "$ROOT/drive.sh" \
  "$ROOT/start_bridge_lightning.sh" \
  "$ROOT/start_all_lightning.sh" \
  "$ROOT/stop_all_lightning.sh" \
  "$ROOT/status_lightning.sh" \
  "$ROOT/on_studio_start.sh" \
  "$ROOT/scripts/lightning/"*.sh \
  "$ROOT/scripts/lightning/"*.py 2>/dev/null || true

cat <<EOF

Setup finished. Python: $PYTHON_BIN

1. Everything (Bridge, VNC, noVNC, Wine, MT5, auto-pair, auto-wake):
   ./drive.sh
2. Only the Bridge:                            ./start_bridge_lightning.sh
3. Status / stop:                             ./status_lightning.sh  ./stop_all_lightning.sh
4. Check the Bridge in a second terminal:
   curl -s -H "X-Forwarded-Proto: https" http://localhost:8000/health
   curl -s http://localhost:8000/health
5. The studio exposes port 8000 only. The desktop page goes through the
   Bridge at <public URL>/vnc/vnc.html, so no Ports panel step is needed.
   Set BRIDGE_PUBLIC_URL if you want the exact URL printed.

EOF
