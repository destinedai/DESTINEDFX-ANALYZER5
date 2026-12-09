#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
mkdir -p "$ROOT/data"
export BRIDGE_DB_PATH="$ROOT/data/bridge.db"
export BRIDGE_ROLE=MAIN LIVE_EXECUTION_ENABLED=true
STATE="${DESTINEDFX_CODESPACES_STATE_DIR:-$HOME/.local/share/destinedfx-codespaces}"
RUNTIME="$STATE/runtime"
CODESPACES_GH_TOKEN_FILE="$RUNTIME/codespaces-gh-token"
cleanup_codespaces_gh_token() {
  rm -f "$CODESPACES_GH_TOKEN_FILE"
}
# The keepalive workflow installs a short-lived, owner-authenticated GitHub
# token here. A startup EXIT trap removes it on every failure path.
trap cleanup_codespaces_gh_token EXIT
export MAIN_BRIDGE_LEASE_FILE="$RUNTIME/main-bridge-lease.json"
export DESTINEDFX_RENDER_SUPPORT_URL="${DESTINEDFX_RENDER_SUPPORT_URL:-https://destinedfx-managed-bridge.onrender.com}"
mkdir -p "$STATE" "$RUNTIME"
chmod 700 "$STATE" "$RUNTIME"

pass() { printf 'PASS: %s\n' "$1"; }
fail() { printf 'FAIL: %s\n' "$1" >&2; }

if [[ "$(uname -m)" != x86_64 ]]; then fail 'Expected x86_64 Codespaces host.'; exit 1; fi
if [[ "${CODESPACES:-}" != "true" || -z "${CODESPACE_NAME:-}" ]]; then
  fail 'This startup path must run inside the configured GitHub Codespaces container.'
  exit 1
fi
if [[ ! "${CODESPACE_NAME}" =~ ^[A-Za-z0-9][A-Za-z0-9-]{0,127}$ ]]; then
  fail 'CODESPACE_NAME is malformed; refusing to construct forwarded endpoints.'
  exit 1
fi
IDLE_TIMEOUT_MINUTES="${DESTINEDFX_IDLE_TIMEOUT_MINUTES:-20}"
if [[ ! "$IDLE_TIMEOUT_MINUTES" =~ ^[0-9]+$ ]] || (( IDLE_TIMEOUT_MINUTES < 5 || IDLE_TIMEOUT_MINUTES > 240 )); then
  fail 'DESTINEDFX_IDLE_TIMEOUT_MINUTES must be an integer from 5 to 240.'; exit 1
fi
if "$ROOT/scripts/linux-host/wine-guard.sh"; then
  pass 'Wine version allowed'
else
  fail 'Wine version allowed'
  exit 1
fi
HOST_GENERATION="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"

# All generated bridge credentials live only in this 0700 Codespaces-private directory.
if [[ ! -s "$STATE/bridge.env" ]]; then
  umask 077
  "$STATE/venv/bin/python" - "$STATE/bridge.env" <<'PY'
import secrets, sys
from cryptography.fernet import Fernet
with open(sys.argv[1], 'x', encoding='utf-8') as f:
    f.write('CREDENTIALS_FERNET_KEY=' + Fernet.generate_key().decode() + '\n')
    f.write('WORKER_TOKEN=' + secrets.token_urlsafe(48) + '\n')
    f.write('WORKER_BOOTSTRAP_TOKEN=' + secrets.token_urlsafe(48) + '\n')
    f.write('HOST_AGENT_TOKEN=' + secrets.token_urlsafe(48) + '\n')
PY
fi
chmod 600 "$STATE/bridge.env"
# Existing installations created before host-agent authentication receive a new
# random token once; the token is never passed in the process command line.
if ! grep -q '^HOST_AGENT_TOKEN=' "$STATE/bridge.env"; then
  umask 077
  printf 'HOST_AGENT_TOKEN=%s\n' "$(python3 -c 'import secrets; print(secrets.token_urlsafe(48))')" >>"$STATE/bridge.env"
  chmod 600 "$STATE/bridge.env"
fi
if ! grep -q '^WORKER_BOOTSTRAP_TOKEN=' "$STATE/bridge.env"; then
  umask 077
  printf 'WORKER_BOOTSTRAP_TOKEN=%s\n' "$(python3 -c 'import secrets; print(secrets.token_urlsafe(48))')" >>"$STATE/bridge.env"
  chmod 600 "$STATE/bridge.env"
fi
set -a
# shellcheck disable=SC1090
source "$STATE/bridge.env"
set +a
if [[ -z "${HOST_AGENT_TOKEN:-}" || "${#HOST_AGENT_TOKEN}" -lt 32 ]]; then
  fail 'Root host-agent token is missing or invalid.'; exit 1
fi

# Public reach (K3). The marker is created only by verify-public-ready.sh after the hardening tests pass
# for the exact bridge code; without it the port stays private and the bridge stays loopback-only.
PUBLIC_READY=false
if "$ROOT/deploy/codespaces/verify-public-ready.sh" --check 2>/dev/null \
   || "$ROOT/deploy/codespaces/verify-public-ready.sh" generate; then
  PUBLIC_READY=true
fi
FORWARD_DOMAIN="${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN:-}"
case "$FORWARD_DOMAIN" in
  app.github.dev|preview.app.github.dev|githubpreview.dev) ;;
  *)
    fail 'GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN is missing or unsupported; refusing guessed public URLs.'
    exit 1
    ;;
esac
PUBLIC_HOST="${CODESPACE_NAME}-8000.${FORWARD_DOMAIN}"
MANAGEMENT_HOST="${CODESPACE_NAME}-8010.${FORWARD_DOMAIN}"
printf 'PASS: bridge binding remains restricted to 127.0.0.1.\n'

codespaces_gh() {
  local token="" owner mode
  if [[ -e "$CODESPACES_GH_TOKEN_FILE" || -L "$CODESPACES_GH_TOKEN_FILE" ]]; then
    if [[ ! -f "$CODESPACES_GH_TOKEN_FILE" || -L "$CODESPACES_GH_TOKEN_FILE" ]]; then
      fail 'Temporary Codespaces credential is not a regular file; refusing GitHub CLI operation.'
      return 1
    fi
    owner="$(stat -c '%u' "$CODESPACES_GH_TOKEN_FILE" 2>/dev/null || true)"
    mode="$(stat -c '%a' "$CODESPACES_GH_TOKEN_FILE" 2>/dev/null || true)"
    if [[ "$owner" != "$EUID" || "$mode" != "600" ]]; then
      fail 'Temporary Codespaces credential must be owned by the current user with mode 0600.'
      return 1
    fi
    IFS= read -r token < "$CODESPACES_GH_TOKEN_FILE" || true
  elif [[ -n "${GH_TOKEN:-}" ]]; then
    token="$GH_TOKEN"
  elif [[ -n "${GITHUB_TOKEN:-}" ]]; then
    token="$GITHUB_TOKEN"
  fi
  if [[ -n "$token" ]]; then
    GH_TOKEN="$token" gh "$@"
  else
    gh "$@"
  fi
}

run_public_endpoint_discovery() {
  local output="$1" token="" owner mode
  if [[ -e "$CODESPACES_GH_TOKEN_FILE" || -L "$CODESPACES_GH_TOKEN_FILE" ]]; then
    if [[ ! -f "$CODESPACES_GH_TOKEN_FILE" || -L "$CODESPACES_GH_TOKEN_FILE" ]]; then
      fail 'Temporary Codespaces credential is not a regular file; refusing endpoint discovery.'
      return 1
    fi
    owner="$(stat -c '%u' "$CODESPACES_GH_TOKEN_FILE" 2>/dev/null || true)"
    mode="$(stat -c '%a' "$CODESPACES_GH_TOKEN_FILE" 2>/dev/null || true)"
    if [[ "$owner" != "$EUID" || "$mode" != "600" ]]; then
      fail 'Temporary Codespaces credential must be owned by the current user with mode 0600.'
      return 1
    fi
    IFS= read -r token < "$CODESPACES_GH_TOKEN_FILE" || true
  elif [[ -n "${GH_TOKEN:-}" ]]; then
    token="$GH_TOKEN"
  elif [[ -n "${GITHUB_TOKEN:-}" ]]; then
    token="$GITHUB_TOKEN"
  fi
  if [[ -n "$token" ]]; then
    GH_TOKEN="$token" python3 "$ROOT/scripts/linux-host/public-endpoints.py" --codespaces --output "$output"
  else
    python3 "$ROOT/scripts/linux-host/public-endpoints.py" --codespaces --output "$output"
  fi
}

# Adopt the verified older Bridge listener if Codespaces postStart or an earlier host generation left it running.
# Android START HOST starts the Codespace; this guarded path exposes ports only
# after the hardening marker and service health contracts pass.
set_port_visibility() {
  local visibility="$1"
  local log_file="$RUNTIME/ports-${visibility}.log"
  if ! codespaces_gh codespace ports visibility "8000:${visibility}" "8010:${visibility}" \
      -c "$CODESPACE_NAME" >"$log_file" 2>&1; then
    chmod 600 "$log_file" 2>/dev/null || true
    fail "GitHub CLI could not set Codespaces ports 8000/8010 to ${visibility}; inspect the private diagnostic at $log_file."
    if [[ -s "$log_file" ]]; then
      while IFS= read -r detail; do
        [[ -n "$detail" ]] || continue
        printf 'FAIL: Codespaces port-visibility detail: %s\n' "$detail" >&2
      done < <(
        sed -E \
          -e 's/(gh[a-z]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]+)/[REDACTED_GITHUB_TOKEN]/g' \
          -e 's/(Bearer[[:space:]]+)[^[:space:]]+/\1[REDACTED]/Ig' \
          -e 's/((GITHUB_TOKEN|GH_TOKEN|CODESPACES_PAT|[A-Z0-9_]*(TOKEN|PASSWORD|SECRET|API_KEY)[A-Z0-9_]*)=)[^[:space:]]+/\1[REDACTED]/Ig' \
          "$log_file" | tail -n 8
      )
    else
      fail "Codespaces port visibility command returned no diagnostic output ($visibility)."
    fi
    return 1
  fi
  chmod 600 "$log_file"
  pass "GitHub Codespaces ports 8000 and 8010 set to ${visibility}."
}

http_code() {
  local path="$1"; shift
  curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H 'Accept: application/json' \
    -H 'X-Tunnel-Skip-AntiPhishing-Page: true' "$@" "https://$PUBLIC_HOST$path" || true
}

# A just-published GitHub tunnel can answer 404/5xx before the request reaches the
# Bridge. Retry only those tunnel answers; any other status is returned at once.
probe_bridge() {
  local code="000" attempt
  for attempt in $(seq 1 8); do
    code="$(http_code "$@")"
    case "$code" in
      000|404|502|503|504) (( attempt < 8 )) && sleep 2 ;;
      *) break ;;
    esac
  done
  printf '%s' "$code"
}

configure_public_endpoints() {
  local live bad none api_health api_ready api_key api_key_valid
  local endpoint_manifest endpoint_values
  endpoint_manifest="$RUNTIME/public-endpoints.json"

  if [[ "$PUBLIC_READY" != true ]]; then
    set_port_visibility private || true
    rm -f "$endpoint_manifest"
    fail 'Public exposure disabled: Bridge K3 hardening tests did not pass. Ports remain private.'
    return 1
  fi

  if ! set_port_visibility public; then
    set_port_visibility private || true
    rm -f "$endpoint_manifest"
    return 1
  fi

  BAD_AUTH="Authorization: Bearer $(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')"
  live="$(probe_bridge /health/live)"
  bad="$(probe_bridge /v1/app/state -H "$BAD_AUTH")"
  none="$(probe_bridge /v1/app/state)"
  api_health="$(curl -s -o /dev/null -w '%{http_code}' --max-time 6 \
    -H 'X-Tunnel-Skip-AntiPhishing-Page: true' "https://$MANAGEMENT_HOST/health" || true)"
  api_ready="000"
  api_key=""
  api_key_valid="1"
  # GitHub's public port tunnel can return a transient 404/empty body just
  # after visibility changes. Retry readiness and the public verification key
  # before failing the guarded exposure check.
  for key_attempt in $(seq 1 8); do
    api_ready="$(curl -s -o /dev/null -w '%{http_code}' --max-time 4 \
      -H 'X-Tunnel-Skip-AntiPhishing-Page: true' "https://$MANAGEMENT_HOST/ready" || true)"
    if [[ "$api_ready" == "200" ]]; then
      api_key="$(curl -fs --max-time 4 -H 'X-Tunnel-Skip-AntiPhishing-Page: true' \
        "https://$MANAGEMENT_HOST/api/v1/auth/bridge-verification-key" 2>/dev/null || true)"
      api_key_valid="$(python3 - "$api_key" <<'PY'
import json,sys
try:
    d=json.loads(sys.argv[1])
except Exception:
    print("1")
else:
    pem=str(d.get("public_key_pem","")).strip()
    valid = (
        d.get("algorithm") == "EdDSA"
        and d.get("issuer") == "destinedfx-management"
        and d.get("audience") == "destinedfx-bridge"
        and pem.startswith("-----BEGIN PUBLIC KEY-----")
        and pem.endswith("-----END PUBLIC KEY-----")
    )
    print("0" if valid else "1")
PY
)"
      if [[ "$api_key_valid" == "0" ]]; then break; fi
    fi
    sleep 1
  done

  if [[ "$api_key_valid" != 0 ]]; then
    key_metadata="$(python3 - "$api_key" <<'PY'
import json,sys
try:
    value=json.loads(sys.argv[1])
    pem=value.get("public_key_pem", "")
    print(json.dumps({
        "json": True, "algorithm": value.get("algorithm"),
        "issuer": value.get("issuer"), "audience": value.get("audience"),
        "pem_type": type(pem).__name__, "pem_length": len(pem) if isinstance(pem,str) else None,
        "pem_begin": isinstance(pem,str) and pem.strip().startswith("-----BEGIN PUBLIC KEY-----"),
        "pem_end": isinstance(pem,str) and pem.strip().endswith("-----END PUBLIC KEY-----"),
    }, sort_keys=True))
except Exception as exc:
    print(json.dumps({"json": False, "error": type(exc).__name__, "body_length": len(sys.argv[1])}))
PY
)"
    fail "Forwarded Management API EdDSA response metadata: $key_metadata"
  fi
  if [[ "$live" != 200 || "$bad" != 401 || "$none" != 401 ||
        "$api_health" != 200 || "$api_ready" != 200 || "$api_key_valid" != 0 ]]; then
    set_port_visibility private || true
    rm -f "$endpoint_manifest"
    fail "Forwarded self-check failed (Bridge health=$live bad-token=$bad no-token=$none; Management health=$api_health ready=$api_ready EdDSA=$api_key_valid). Both ports were returned to private."
    return 1
  fi

  if ! run_public_endpoint_discovery "$endpoint_manifest"; then
    set_port_visibility private || true
    rm -f "$endpoint_manifest"
    fail 'Could not verify actual GitHub forwarded-port URLs and visibility; both ports were returned to private.'
    return 1
  fi

  endpoint_values="$(python3 - "$endpoint_manifest" <<'PY'
import json, sys
try:
    document = json.loads(open(sys.argv[1], encoding="utf-8").read())
    print(document["bridge_url"])
    print(document["management_api_origin"])
except (OSError, ValueError, KeyError, TypeError):
    raise SystemExit(1)
PY
)" || endpoint_values=""
  mapfile -t verified_endpoints <<< "$endpoint_values"
  if [[ ${#verified_endpoints[@]} -ne 2 ||
        "${verified_endpoints[0]}" != "https://$PUBLIC_HOST" ||
        "${verified_endpoints[1]}" != "https://$MANAGEMENT_HOST" ]]; then
    set_port_visibility private || true
    rm -f "$endpoint_manifest"
    fail 'GitHub forwarded-port inventory did not match the exact Codespace name, forwarding domain and ports 8000/8010. Both ports were returned to private.'
    return 1
  fi

  pass 'Public Bridge and Management API passed forwarded HTTPS, auth rejection, PostgreSQL readiness, EdDSA and GitHub port-inventory checks.'
  return 0
}

# ---- Per-user terminal template and isolated Linux slot prerequisites. ----
if ! command -v sudo >/dev/null 2>&1 || ! sudo -n true >/dev/null 2>&1; then
  fail 'Passwordless sudo is required to create isolated non-login MT5 slot identities.'; exit 1
fi
for tool in useradd userdel Xvfb xauth wine wineboot winepath; do
  command -v "$tool" >/dev/null 2>&1 || { fail "Required isolation tool is missing: $tool"; exit 1; }
done
find_terminal() {
  local candidate
  for candidate in "${MT5_TERMINAL_EXE:-}" \
      "$HOME/.mt5/drive_c/Program Files/MetaTrader 5/terminal64.exe" \
      "$HOME/.wine/drive_c/Program Files/MetaTrader 5/terminal64.exe"; do
    [[ -n "$candidate" && -f "$candidate" ]] && { printf '%s' "$candidate"; return 0; }
  done
  return 1
}
TERMINAL_EXE=""
if ! TERMINAL_EXE="$(find_terminal)"; then
  fail 'MT5 terminal template is missing; install the official terminal before enabling managed account sessions.'; exit 1
fi
TERMINAL_ROOT="$(dirname "$TERMINAL_EXE")"
if [[ ! -f "$TERMINAL_ROOT/metaeditor64.exe" &&
      ! -f "$TERMINAL_ROOT/MetaEditor64.exe" &&
      ! -f "$TERMINAL_ROOT/MetaEditor.exe" ]]; then
  FALLBACK_TERMINAL="$HOME/.mt5/drive_c/Program Files/MetaTrader 5/terminal64.exe"
  if [[ -f "$FALLBACK_TERMINAL" ]]; then
    TERMINAL_EXE="$FALLBACK_TERMINAL"
    TERMINAL_ROOT="$(dirname "$TERMINAL_EXE")"
  fi
fi
find_metaeditor() {
  local candidate
  for candidate in \
      "$TERMINAL_ROOT/metaeditor64.exe" \
      "$TERMINAL_ROOT/MetaEditor64.exe" \
      "$TERMINAL_ROOT/MetaEditor.exe"; do
    [[ -f "$candidate" ]] && { printf '%s' "$candidate"; return 0; }
  done
  return 1
}
METAEDITOR_EXE=""
if ! METAEDITOR_EXE="$(find_metaeditor)"; then
  fail 'MetaEditor is missing from the MT5 terminal template (checked supported filename casing); isolated EA compilation is required.'; exit 1
fi
export MT5_TERMINAL_EXE="$TERMINAL_EXE"
export DESTINEDFX_MT5_TERMINAL_TEMPLATE="$TERMINAL_ROOT"
export MT5_METAEDITOR_EXE="$METAEDITOR_EXE"
export DESTINEDFX_EA_SOURCE="$ROOT/mt5-ea/DestinedFXTraderEA.mq5"
export WINE_BIN="$(command -v wine)"
# The shared installation is a read-only program template only. No user session
# launches it, and no global WINEPREFIX or terminal config is exported.
unset WINEPREFIX MT5_JOURNAL_DIR DESTINEDFX_EA_SET_PATH
export DESTINEDFX_SLOT_ROOT="${DESTINEDFX_SLOT_ROOT:-/home/destinedfx-slots}"
export DESTINEDFX_SLOT_RUNTIME="$RUNTIME/slot-runtime"
export DESTINEDFX_ISOLATED_SLOTS=true
export DESTINEDFX_HOST_OWNER_UID="$(id -u)"
export DESTINEDFX_CONTROL_PLANE_URL="http://127.0.0.1:8000"
export DESTINEDFX_ALLOW_LOOPBACK_CONTROL_PLANE=true
export DESTINEDFX_WORKER_ID="${DESTINEDFX_WORKER_ID:-codespaces-host-01}"
SLOT_MAX_CONFIG="${DESTINEDFX_SLOT_MAX_TERMINALS:-2}"
if [[ ! "$SLOT_MAX_CONFIG" =~ ^[0-9]+$ ]] || (( SLOT_MAX_CONFIG < 1 || SLOT_MAX_CONFIG > 8 )); then
  fail 'DESTINEDFX_SLOT_MAX_TERMINALS must be from 1 to 8.'; exit 1
fi
DESTINEDFX_SLOT_MAX_TERMINALS="$(python3 - "$SLOT_MAX_CONFIG" <<'PY'
import os, sys
values = {}
try:
    for line in open('/proc/meminfo', encoding='ascii'):
        if ':' in line:
            key, value = line.split(':', 1)
            values[key] = int(value.split()[0]) * 1024
except (OSError, ValueError, IndexError):
    pass
available = values.get('MemAvailable', 0)
total = values.get('MemTotal', 0)
# Keep 2 GiB for the OS and reserve 3 GiB per slot. Also require 3 GiB
# currently available before launching the first MT5 session.
memory_slots = max(0, (total - 2 * 1024**3) // (3 * 1024**3))
if available < 3 * 1024**3:
    memory_slots = 0
print(min(int(sys.argv[1]), os.cpu_count() or 1, memory_slots))
PY
)"
export DESTINEDFX_SLOT_MAX_TERMINALS
if (( DESTINEDFX_SLOT_MAX_TERMINALS < 1 )); then
  fail 'Insufficient available memory for one isolated MT5 terminal; at least 3 GiB available RAM is required. No broker credentials will be provisioned.'
  exit 1
fi
mkdir -p "$DESTINEDFX_SLOT_RUNTIME"
chmod 700 "$DESTINEDFX_SLOT_RUNTIME"
sudo -n install -d -o root -g root -m 0711 "$DESTINEDFX_SLOT_ROOT"
HOST_AGENT_TOKEN_FILE="$RUNTIME/host-agent.token"
printf '%s\n' "$HOST_AGENT_TOKEN" | sudo -n tee "$HOST_AGENT_TOKEN_FILE" >/dev/null
sudo -n chown root:root "$HOST_AGENT_TOKEN_FILE"
sudo -n chmod 0600 "$HOST_AGENT_TOKEN_FILE"

PROCESS_IDENTITY="$ROOT/deploy/codespaces/process_identity.py"
start_main_registration() {
  local support="$DESTINEDFX_RENDER_SUPPORT_URL"
  for identity in "$RUNTIME"/process-*.identity.json; do
    [[ -f "$identity" ]] || continue
    if grep -Fq 'register_main_bridge.py' "$identity" \
       && python3 "$PROCESS_IDENTITY" verify --record "$identity" >/dev/null 2>&1; then
      pass 'Codespaces Main registration heartbeat is already supervised.'
      return 0
    fi
  done
  "$STATE/venv/bin/python" "$ROOT/scripts/host/register_main_bridge.py" --support-url "$support" --once \
    >>"$RUNTIME/main-registration.log" 2>&1 || {
      rm -f "$MAIN_BRIDGE_LEASE_FILE"
      fail 'Render Support has not accepted the Main registration yet; LIVE entries remain blocked while auto-registration retries.'
    }
  "$STATE/venv/bin/python" "$ROOT/scripts/host/register_main_bridge.py" --support-url "$support" --interval 20 \
    >>"$RUNTIME/main-registration.log" 2>&1 &
  track_pid "$!" 'register_main_bridge.py'
  pass 'Codespaces Main auto-registration heartbeat is running (20-second renewals).'
}
track_pid() {
  local pid="$1" expected="$2" expected_uid="${3:-$EUID}"
  local record="$RUNTIME/process-$pid.identity.json"
  if [[ "$expected_uid" == "0" ]]; then
    sudo -n python3 "$PROCESS_IDENTITY" capture --pid "$pid" --record "$record" \
      --expected-uid "$expected_uid" --expected-fragment "$expected" || {
        fail "Could not capture complete root process identity for $expected."
        return 1
      }
  else
    python3 "$PROCESS_IDENTITY" capture --pid "$pid" --record "$record" \
      --expected-uid "$expected_uid" --expected-fragment "$expected" || {
      fail "Could not capture complete process identity for $expected."
      return 1
    }
  fi
  printf '%s|%s\n' "$pid" "${record##*/}" >>"$RUNTIME/pids"
  chmod 600 "$RUNTIME/pids"
}
management_api_process_matches() {
  local pid="$1" expected_uid="$2" current_uid process_state args
  [[ "$pid" =~ ^[0-9]+$ && -r "/proc/$pid/status" && -r "/proc/$pid/cmdline" ]] || return 1
  current_uid="$(awk '/^Uid:/{print $2; exit}' "/proc/$pid/status")"
  process_state="$(awk '/^State:/{print $2; exit}' "/proc/$pid/status")"
  args="$(tr '\0' ' ' < "/proc/$pid/cmdline")"
  [[ "$current_uid" == "$expected_uid" &&
     "$process_state" != "Z" && "$process_state" != "X" &&
     "$args" == *"uvicorn app.main:app"* ]]
}

management_api_listener_owned_by_pid() {
  python3 - "$1" <<'PY'
import os
import sys
from pathlib import Path

try:
    pid = int(sys.argv[1])
    listeners = set()
    for proc_net in (Path("/proc/net/tcp"), Path("/proc/net/tcp6")):
        try:
            rows = proc_net.read_text(encoding="ascii").splitlines()[1:]
        except OSError:
            continue
        for row in rows:
            columns = row.split()
            if len(columns) <= 9 or columns[3] != "0A":
                continue
            try:
                port = int(columns[1].rsplit(":", 1)[1], 16)
            except (ValueError, IndexError):
                continue
            if port == 8010:
                listeners.add(columns[9])
    if listeners:
        for fd in (Path("/proc") / str(pid) / "fd").iterdir():
            try:
                target = os.readlink(fd)
            except OSError:
                continue
            if target.startswith("socket:[") and target[8:-1] in listeners:
                raise SystemExit(0)
except (OSError, ValueError, IndexError):
    pass
raise SystemExit(1)
PY
}

management_api_listener_pid() {
  "$STATE/management-venv/bin/python" "$ROOT/deploy/codespaces/management_api_process.py" find \
    --port 8010 --uid "$EUID" \
    --python "$STATE/management-venv/bin/python" \
    --uvicorn "$STATE/management-venv/bin/uvicorn" \
    --cwd "$ROOT/backend"
}

bridge_listener_pid() {
  "$STATE/venv/bin/python" "$ROOT/deploy/codespaces/bridge_process.py" find \
    --uid "$EUID" --python "$STATE/venv/bin/python" --cwd "$ROOT/bridge"
}

if [[ -f "$RUNTIME/pids" && -s "$RUNTIME/pids" ]]; then
  all_running=true
  while IFS='|' read -r pid identity_file; do
    [[ "$pid" =~ ^[0-9]+$ && "$identity_file" == "process-$pid.identity.json" ]] || { all_running=false; continue; }
    sudo -n python3 "$PROCESS_IDENTITY" verify --record "$RUNTIME/$identity_file" >/dev/null 2>&1 || all_running=false
  done < "$RUNTIME/pids"
  if [[ "$all_running" == true ]]; then
    # An older Bridge-only Codespaces launch predates the port-8010 Management API.
    # Do not take the fast path unless both services and the EdDSA key contract
    # are still available on loopback.
    management_ready="$(curl -fsS --max-time 3 http://127.0.0.1:8010/ready 2>/dev/null || true)"
    management_key="$(curl -fsS --max-time 3 http://127.0.0.1:8010/api/v1/auth/bridge-verification-key 2>/dev/null || true)"
    management_key_valid="$(python3 - "$management_ready" "$management_key" <<'PY'
import json,sys
try:
    ready=json.loads(sys.argv[1])
    key=json.loads(sys.argv[2])
except Exception:
    print("1")
else:
    pem=str(key.get("public_key_pem","")).strip()
    valid=(
        ready.get("status")=="ready"
        and ready.get("database")=="ok"
        and key.get("algorithm")=="EdDSA"
        and key.get("issuer")=="destinedfx-management"
        and key.get("audience")=="destinedfx-bridge"
        and pem.startswith("-----BEGIN PUBLIC KEY-----")
        and pem.endswith("-----END PUBLIC KEY-----")
    )
    print("0" if valid else "1")
PY
)"
    if [[ "$management_key_valid" == "0" ]]; then
      pass 'Existing managed Codespaces processes and the PostgreSQL-backed Management API/EdDSA key are healthy.'
      if ! configure_public_endpoints; then
        fail 'Host services are healthy, but public phone connectivity was not enabled.'
        exit 1
      fi
      start_main_registration
      cleanup_codespaces_gh_token
      python3 "$ROOT/scripts/linux-host/mt5_diagnostics.py" || true
      exit 0
    fi
    pass 'Existing Bridge-only Codespaces runtime detected; safely upgrading its tracked processes to the two-API host.'
  fi
  "$ROOT/deploy/codespaces/stop.sh" || {
    fail 'Existing Codespaces process identities could not be safely stopped; refusing to replace their records.'
    exit 1
  }
fi
: > "$RUNTIME/pids"
chmod 600 "$RUNTIME/pids"
cleanup() {
  local exit_code=$?
  trap - EXIT INT TERM
  cleanup_codespaces_gh_token
  if ! "$ROOT/deploy/codespaces/stop.sh" >>"$RUNTIME/cleanup.log" 2>&1; then
    printf 'FAIL: startup cleanup could not verify every service shutdown; inspect %s/cleanup.log.\n' "$RUNTIME" >&2
    if (( exit_code == 0 )); then exit_code=1; fi
  fi
  exit "$exit_code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Adopt the PostgreSQL-backed Management API when an exact prior generation
# still owns port 8010. A failed launch must never leave an invisible Uvicorn
# process behind and cause every retry to launch a duplicate listener.
MANAGEMENT_API_PID=""
MANAGEMENT_API_LAUNCHER_PID=""
MANAGEMENT_API_READY=false
set +e
EXISTING_MANAGEMENT_API_PID="$(management_api_listener_pid 2>>"$RUNTIME/management-api-discovery.log")"
MANAGEMENT_DISCOVERY_RC=$?
set -e
if [[ "$MANAGEMENT_DISCOVERY_RC" -eq 0 ]]; then
  MANAGEMENT_API_PID="$EXISTING_MANAGEMENT_API_PID"
  pass "Adopting verified existing Management API listener PID $MANAGEMENT_API_PID on loopback port 8010."
elif [[ "$MANAGEMENT_DISCOVERY_RC" -eq 1 ]]; then
  # No process owns port 8010; start one new API generation.
  (
    exec bash "$ROOT/deploy/codespaces/start-management-api.sh"
  ) >>"$RUNTIME/management-api.log" 2>&1 &
  MANAGEMENT_API_LAUNCHER_PID="$!"
  for _ in $(seq 1 60); do
    set +e
    discovered_pid="$(management_api_listener_pid 2>>"$RUNTIME/management-api-discovery.log")"
    discovery_rc=$?
    set -e
    if [[ "$discovery_rc" -eq 0 ]]; then
      MANAGEMENT_API_PID="$discovered_pid"
      break
    elif [[ "$discovery_rc" -gt 1 ]]; then
      fail "Port 8010 became occupied by a process that cannot be verified as this Management API; refusing duplicate startup."
      exit 1
    fi
    if ! kill -0 "$MANAGEMENT_API_LAUNCHER_PID" >/dev/null 2>&1; then
      # The launcher may have exec'd Uvicorn and changed argv in place; the
      # listener scanner remains authoritative, so continue polling to timeout.
      :
    fi
    sleep 1
  done
  if [[ -z "$MANAGEMENT_API_PID" ]]; then
    fail "The new Management API did not acquire an identifiable loopback port-8010 listener; inspect $RUNTIME/management-api.log."
    exit 1
  fi
else
  fail "Port 8010 is occupied, but its existing listener is not the verified DestinedFX Management API; refusing to kill or replace it."
  exit 1
fi

if ! management_api_process_matches "$MANAGEMENT_API_PID" "$EUID" \
   || ! management_api_listener_owned_by_pid "$MANAGEMENT_API_PID"; then
  fail "Management API listener PID $MANAGEMENT_API_PID failed the process and socket ownership checks."
  exit 1
fi
track_pid "$MANAGEMENT_API_PID" "uvicorn app.main:app"
for _ in $(seq 1 30); do
  if curl -fs --max-time 2 http://127.0.0.1:8010/ready >/dev/null 2>&1 \
     && curl -fs --max-time 2 http://127.0.0.1:8010/api/v1/auth/bridge-verification-key >/dev/null 2>&1; then
    MANAGEMENT_API_READY=true
    break
  fi
  if ! kill -0 "$MANAGEMENT_API_PID" >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
if [[ "$MANAGEMENT_API_READY" != true ]]; then
  fail "Verified Management API PID $MANAGEMENT_API_PID does not satisfy PostgreSQL readiness and EdDSA key checks; inspect $RUNTIME/management-api.log."
  exit 1
fi
export MANAGEMENT_STEP_UP_PUBLIC_KEY_FILE="$STATE/management/step-up-public.pem"
pass "Management API and PostgreSQL are ready on loopback port 8010; readiness is owned by the tracked Uvicorn process."

# vnc-up.sh is the single owner of Xvfb creation/adoption and PID tracking.
export DISPLAY=:99
bash "$ROOT/deploy/codespaces/vnc-up.sh"

host_agent_port_is_free() {
  python3 - <<'PY'
from pathlib import Path

for table in (Path("/proc/net/tcp"), Path("/proc/net/tcp6")):
    try:
        rows = table.read_text(encoding="ascii").splitlines()[1:]
    except OSError:
        continue
    for row in rows:
        fields = row.split()
        if len(fields) < 4 or fields[3] != "0A":
            continue
        try:
            port = int(fields[1].rsplit(":", 1)[1], 16)
        except (ValueError, IndexError):
            continue
        if port == 8787:
            raise SystemExit(1)
raise SystemExit(0)
PY
}

host_agent_listener_owned_by_pid() {
  sudo -n python3 - "$1" <<'PY'
import os
import socket
import sys
from pathlib import Path

pid = int(sys.argv[1])
listeners = set()
for table, family in (("/proc/net/tcp", socket.AF_INET), ("/proc/net/tcp6", socket.AF_INET6)):
    try:
        rows = Path(table).read_text(encoding="ascii").splitlines()[1:]
    except OSError:
        continue
    for row in rows:
        fields = row.split()
        if len(fields) < 10 or fields[3] != "0A":
            continue
        try:
            address, port_hex = fields[1].split(":")
            if int(port_hex, 16) != 8787:
                continue
            raw = bytes.fromhex(address)
            if family == socket.AF_INET:
                host = socket.inet_ntop(family, raw[::-1])
            else:
                host = socket.inet_ntop(
                    family, b"".join(raw[i:i + 4][::-1] for i in range(0, 16, 4))
                )
        except (ValueError, IndexError, OSError):
            raise SystemExit(1)
        if host not in {"127.0.0.1", "::1"}:
            raise SystemExit(1)
        listeners.add(fields[9])

if not listeners:
    raise SystemExit(1)
owned = set()
try:
    for fd in (Path("/proc") / str(pid) / "fd").iterdir():
        try:
            target = os.readlink(fd)
        except OSError:
            continue
        if target.startswith("socket:["):
            owned.add(target[8:-1])
except OSError:
    raise SystemExit(1)
raise SystemExit(0 if listeners.issubset(owned) else 1)
PY
}

HOST_AGENT_READY=false
if curl -fs --max-time 2 http://127.0.0.1:8787/health/ready >/dev/null 2>&1; then
  HOST_AGENT_READY=true
  pass 'Existing host-agent readiness endpoint responds; exact process and listener ownership will be verified before reuse.'
else
  if ! host_agent_port_is_free; then
    fail 'Host-agent port 8787 is occupied but its readiness endpoint is not healthy; refusing to launch a duplicate.'
    exit 1
  fi
  sudo -n env PATH="$PATH" HOST_AGENT_TOKEN_FILE="$HOST_AGENT_TOKEN_FILE" \
    DESTINEDFX_ISOLATED_SLOTS=true DESTINEDFX_SLOT_ROOT="$DESTINEDFX_SLOT_ROOT" \
    DESTINEDFX_SLOT_RUNTIME="$DESTINEDFX_SLOT_RUNTIME" DESTINEDFX_HOST_OWNER_UID="$DESTINEDFX_HOST_OWNER_UID" \
    DESTINEDFX_SLOT_MAX_TERMINALS="$DESTINEDFX_SLOT_MAX_TERMINALS" WINE_BIN="$WINE_BIN" \
    python3 "$ROOT/scripts/linux-host/host-agent.py" --host 127.0.0.1 --port 8787 >>"$RUNTIME/host-agent.log" 2>&1 &
  for _ in $(seq 1 20); do
    if curl -fs --max-time 2 http://127.0.0.1:8787/health/ready >/dev/null 2>&1; then
      HOST_AGENT_READY=true
      break
    fi
    sleep 1
  done
fi
if [[ "$HOST_AGENT_READY" != true ]]; then
  fail 'Root host agent failed its isolated-slot readiness check.'; exit 1
fi
HOST_AGENT_IDENTITY="$RUNTIME/process-host-agent.identity.json"
HOST_AGENT_PID="$(sudo -n python3 "$PROCESS_IDENTITY" find-capture \
  --record "$HOST_AGENT_IDENTITY" --expected-uid 0 --expected-exe "$(command -v python3)" \
  --expected-args "$ROOT/scripts/linux-host/host-agent.py" --host 127.0.0.1 --port 8787)" || {
    fail 'Could not identify the unique root host-agent process; refusing an untracked host.'
    exit 1
  }
printf '%s|%s\n' "$HOST_AGENT_PID" "${HOST_AGENT_IDENTITY##*/}" >>"$RUNTIME/pids"
chmod 600 "$RUNTIME/pids"
if ! host_agent_listener_owned_by_pid "$HOST_AGENT_PID"; then
  fail 'Verified root host-agent process does not own the loopback port-8787 listener; refusing host startup.'
  exit 1
fi
pass "Root host agent PID $HOST_AGENT_PID is identity-verified and owns the loopback readiness listener."
HOST_STARTED_AT_EPOCH_SECONDS="$(date +%s)"
export HOST_AGENT_TOKEN HOST_AGENT_URL=http://127.0.0.1:8787/health/ready
export BRIDGE_DB_PATH="$ROOT/data/bridge.db" BRIDGE_BASE_URL=http://127.0.0.1:8000 ALLOW_LOOPBACK_HTTP=true BRIDGE_HOST_MODE=linux-host
if [[ "$PUBLIC_READY" == true ]]; then export BRIDGE_PUBLIC_EXPOSURE=true EXPECTED_FORWARDED_HOST="$PUBLIC_HOST"; fi
export BRIDGE_HOST_PROFILE=EPHEMERAL EXECUTION_STORAGE_DURABLE=true BRIDGE_ROLE=MAIN LIVE_EXECUTION_ENABLED=true MAIN_BRIDGE_LEASE_FILE="$RUNTIME/main-bridge-lease.json" DESTINEDFX_RENDER_SUPPORT_URL HOST_GENERATION HOST_IDLE_TIMEOUT_SECONDS="$((IDLE_TIMEOUT_MINUTES * 60))" HOST_STARTED_AT_EPOCH_SECONDS HOST_MAX_LIFETIME_SECONDS=43200 HOST_WARNING_SECONDS=3600 HOST_EMERGENCY_STOP_LEAD_SECONDS=600
BRIDGE_PID=""
set +e
EXISTING_BRIDGE_PID="$(bridge_listener_pid 2>>"$RUNTIME/bridge-discovery.log")"
BRIDGE_DISCOVERY_RC=$?
set -e
if [[ "$BRIDGE_DISCOVERY_RC" -eq 0 ]]; then
  BRIDGE_PID="$EXISTING_BRIDGE_PID"
  pass "Adopting verified existing Bridge listener PID $BRIDGE_PID on loopback port 8000."
elif [[ "$BRIDGE_DISCOVERY_RC" -eq 1 ]]; then
  (
    cd "$ROOT/bridge"
    exec "$STATE/venv/bin/python" -m uvicorn asgi:app --host 127.0.0.1 --port 8000 --no-proxy-headers --timeout-keep-alive 5 --limit-concurrency 50
  ) >>"$RUNTIME/bridge.log" 2>&1 &
  BRIDGE_PID="$!"
  track_pid "$BRIDGE_PID" "uvicorn asgi:app"
  for _ in $(seq 1 30); do
    set +e
    discovered_bridge_pid="$(bridge_listener_pid 2>>"$RUNTIME/bridge-discovery.log")"
    bridge_discovery_rc=$?
    set -e
    if [[ "$bridge_discovery_rc" -eq 0 && "$discovered_bridge_pid" == "$BRIDGE_PID" ]]; then break; fi
    if [[ "$bridge_discovery_rc" -gt 1 ]]; then
      fail 'Port 8000 became occupied by a process that cannot be verified as this Codespaces Bridge; refusing duplicate startup.'
      exit 1
    fi
    sleep 1
  done
  if [[ "$(bridge_listener_pid 2>>"$RUNTIME/bridge-discovery.log" || true)" != "$BRIDGE_PID" ]]; then
    fail 'The new Bridge did not acquire a uniquely verified loopback port-8000 listener.'
    exit 1
  fi
else
  fail 'Port 8000 is occupied, but its listener is not the verified DestinedFX Bridge; refusing to start a duplicate.'
  exit 1
fi
if [[ "$BRIDGE_DISCOVERY_RC" -eq 0 ]]; then
  track_pid "$BRIDGE_PID" "uvicorn asgi:app"
fi
for _ in $(seq 1 30); do
  if curl -fs --max-time 2 http://127.0.0.1:8000/health/live >/dev/null 2>&1; then break; fi
  sleep 1
done
if ! curl -fs --max-time 2 http://127.0.0.1:8000/health/live >/dev/null 2>&1; then
  fail 'Bridge failed to start; no worker identity or broker provisioning will be enabled.'; exit 1
fi
WORKER_IDENTITY_FILE="$STATE/worker-identity.token"
chmod 700 "$STATE"
(
  cd "$ROOT/bridge"
  "$STATE/venv/bin/python" owner_ctl.py ensure-worker "$DESTINEDFX_WORKER_ID" "$WORKER_IDENTITY_FILE"
)
chmod 600 "$WORKER_IDENTITY_FILE"
# Do not pass the operator bootstrap secret to the worker process.
unset WORKER_BOOTSTRAP_TOKEN

# Multi-user Linux runner: each pairing receives a distinct OS identity,
# Wine prefix, private portable MT5 tree, Xauthority cookie and Xvfb display.
(
  set -a
  # shellcheck disable=SC1090
  source "$STATE/bridge.env"
  set +a
  export DESTINEDFX_WORKER_TOKEN_FILE="$WORKER_IDENTITY_FILE"
  unset DESTINEDFX_WORKER_TOKEN
  export DESTINEDFX_ALLOW_LOOPBACK_CONTROL_PLANE=true
  export DESTINEDFX_CONTROL_PLANE_URL=http://127.0.0.1:8000
  export HOST_AGENT_TOKEN HOST_AGENT_URL
  export BRIDGE_DB_PATH="$ROOT/data/bridge.db"
  exec python3 "$ROOT/scripts/linux-host/linux-slot-worker.py" --loop --interval 3
) >>"$RUNTIME/linux-slot-worker.log" 2>&1 &
track_pid "$!" "linux-slot-worker.py --loop"
pass "Isolated MT5 slot worker started (up to $DESTINEDFX_SLOT_MAX_TERMINALS resource-bounded sessions)."
python3 "$ROOT/scripts/linux-host/mt5_diagnostics.py" || true
python3 "$ROOT/scripts/linux-host/mt5_diagnostics.py" || true

# Port visibility and health verification are shared with the healthy fast path.
for _ in $(seq 1 30); do curl -fs --max-time 2 http://127.0.0.1:8000/health/live >/dev/null 2>&1 && break; sleep 1; done
if configure_public_endpoints; then
  endpoint_values="$(python3 - "$RUNTIME/public-endpoints.json" <<'PY'
import json, sys
try:
    document = json.loads(open(sys.argv[1], encoding="utf-8").read())
    print(document["bridge_url"])
    print(document["management_api_origin"])
except (OSError, ValueError, KeyError, TypeError):
    raise SystemExit(1)
PY
)" || endpoint_values=""
  mapfile -t verified_endpoints <<< "$endpoint_values"
  printf 'MANAGEMENT API: %s\n' "${verified_endpoints[1]}"
  owner_code="$(cd "$ROOT/bridge" && "$STATE/venv/bin/python" owner_ctl.py issue-code)"
  printf 'BRIDGE URL:   %s\n' "${verified_endpoints[0]}"
  printf 'PAIRING CODE: %s\n' "$owner_code"
  printf 'The phone app and EA discover Main through Render Support; no URL is manually pasted.\n'
  start_main_registration
  cleanup_codespaces_gh_token
else
  fail 'Guarded public-endpoint verification failed; refusing a half-ready host. The supervisor must report startup failure rather than wait indefinitely.'
  exit 1
fi
LEASE_ACTIVE="$(python3 - "$MAIN_BRIDGE_LEASE_FILE" <<'PY'
import json,sys,time
try:
    print("true" if float(json.load(open(sys.argv[1],encoding="utf-8")).get("expires_at",0))>time.time() else "false")
except Exception:
    print("false")
PY
)"
printf 'LIVE_TRADING_ENABLED=%s\n' "$LEASE_ACTIVE"
pass 'Foreground service processes are tracked in private Codespaces state.'
wait
