#!/usr/bin/env bash
set -eo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SOURCE_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
DEST_ROOT=/opt/destinedfx
CONFIG_DIR=/etc/destinedfx
CREDENTIAL_DIR=/etc/credstore.encrypted
UNIT_DIR=/etc/systemd/system
SERVICE_USER=destinedfx
PYTHON=python3
MODE=install
if [[ -n "$1" ]]; then MODE="$1"; fi
HOST_ENV="$CONFIG_DIR/host.env"
BRIDGE_ENV="$CONFIG_DIR/bridge.env"

say() { printf 'DestinedFX self-hosted host: %s\n' "$*"; }
block() { printf 'BLOCKED: %s\n' "$*" >&2; exit 1; }

for rel in \
  bridge/app.py bridge/host_identity.py bridge/enrol_host.py bridge/host_lifecycle.py bridge/quantitative.py bridge/owner_ctl.py bridge/requirements-production.txt \
  bridge/mt5_server_catalog.py bridge/pairing_client.py bridge/biquote_client.py \
  backend/app/config.py backend/app/main.py backend/app/db.py backend/app/models.py backend/app/schemas.py \
  backend/alembic/env.py backend/alembic.ini backend/requirements.txt \
  managed-worker/worker.py managed-worker/mt5_journal.py mt5-ea/DestinedFXTraderEA.mq5 \
  scripts/linux-host/host-agent.py scripts/linux-host/linux-slot-worker.py scripts/linux-host/linux_isolation.py \
  scripts/linux-host/provision-worker-token.sh scripts/linux-host/provision-postgres-app-role.sh \
  scripts/linux-host/accept_two_user_runtime.py scripts/linux-host/backup.sh scripts/linux-host/restore-test.sh \
  scripts/linux-host/backup-management-postgres.sh scripts/linux-host/show-owner-setup-token.sh \
  scripts/linux-host/public-endpoints.py scripts/linux-host/build-self-hosted-apk.sh \
  scripts/linux-host/host-doctor.sh scripts/linux-host/setup-unattended-upgrades.sh scripts/linux-host/wine-guard.sh \
  scripts/linux-host/ddns-update.py \
  scripts/linux-host/Caddyfile \
  scripts/linux-host/systemd/destinedfx-host-agent.service scripts/linux-host/systemd/destinedfx-bridge.service \
  scripts/linux-host/systemd/destinedfx-linux-slot-worker.service \
  scripts/linux-host/systemd/destinedfx-provision-linux-worker.service scripts/linux-host/systemd/destinedfx-caddy.service \
  scripts/linux-host/systemd/destinedfx-postgres.service scripts/linux-host/systemd/destinedfx-management-api.service \
  scripts/linux-host/systemd/destinedfx-management-postgres-backup.service \
  scripts/linux-host/systemd/destinedfx-management-postgres-backup.timer \
  scripts/linux-host/systemd/destinedfx-bridge-backup.service scripts/linux-host/systemd/destinedfx-bridge-backup.timer \
  scripts/linux-host/systemd/destinedfx-ddns-update.service scripts/linux-host/systemd/destinedfx-ddns-update.timer; do
  [[ -f "$SOURCE_ROOT/$rel" && ! -L "$SOURCE_ROOT/$rel" ]] || block "required source file missing or symlinked: $rel"
done

if [[ "$MODE" == "--check" ]]; then
  for file in "$SCRIPT_DIR"/*.sh; do bash -n "$file"; done
  "$PYTHON" - "$SOURCE_ROOT" <<'PY'
import ast
import pathlib
import re
import sys
root = pathlib.Path(sys.argv[1])
for item in [
    "bridge/app.py", "bridge/host_identity.py", "bridge/enrol_host.py", "bridge/host_lifecycle.py", "bridge/quantitative.py", "bridge/owner_ctl.py",
    "bridge/mt5_server_catalog.py", "bridge/pairing_client.py", "bridge/biquote_client.py",
    "backend/app/config.py", "backend/app/main.py", "backend/app/db.py", "backend/app/models.py",
    "backend/app/schemas.py", "backend/alembic/env.py",
    "managed-worker/worker.py", "managed-worker/mt5_journal.py",
    "scripts/linux-host/host-agent.py", "scripts/linux-host/linux-slot-worker.py",
    "scripts/linux-host/linux_isolation.py",
    "scripts/linux-host/accept_two_user_runtime.py", "scripts/linux-host/public-endpoints.py", "scripts/linux-host/ddns-update.py",
]:
    path = root / item
    ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
base = root / "scripts/linux-host/systemd"
units = {
    "agent": (base / "destinedfx-host-agent.service").read_text(),
    "bridge": (base / "destinedfx-bridge.service").read_text(),
    "worker": (base / "destinedfx-linux-slot-worker.service").read_text(),
    "provision": (base / "destinedfx-provision-linux-worker.service").read_text(),
    "postgres": (base / "destinedfx-postgres.service").read_text(),
    "management": (base / "destinedfx-management-api.service").read_text(),
    "pg_backup": (base / "destinedfx-management-postgres-backup.service").read_text(),
    "caddy": (base / "destinedfx-caddy.service").read_text(),
    "bridge_backup": (base / "destinedfx-bridge-backup.service").read_text(),
    "bridge_backup_timer": (base / "destinedfx-bridge-backup.timer").read_text(),
    "ddns": (base / "destinedfx-ddns-update.service").read_text(),
}
for name, text in units.items():
    section = "[Timer]\n" if name.endswith("_timer") else "[Service]\n"
    if not text.startswith("[Unit]\n") or section not in text:
        raise SystemExit("invalid systemd unit structure: " + name)
    if re.search(r"(?m)^Environment=.*(TOKEN|PASSWORD|FERNET_KEY)=", text):
        raise SystemExit("secret appears in Environment directive: " + name)
assert "User=root" in units["agent"] and "LoadCredentialEncrypted=host-agent-token:" in units["agent"]
assert "User=destinedfx" in units["bridge"] and "BRIDGE_HOST_PROFILE=PERSISTENT" in units["bridge"]
assert "LoadCredentialEncrypted=credentials-fernet-key:" in units["bridge"]
assert "LoadCredentialEncrypted=worker-bootstrap-token:" in units["bridge"]
assert "User=root" in units["worker"] and "linux-slot-worker.py --loop" in units["worker"]
assert "LoadCredentialEncrypted=worker-token:" in units["worker"]
assert "destinedfx-provision-linux-worker.service" in units["worker"]
assert "LoadCredentialEncrypted=worker-bootstrap-token:" in units["provision"]
assert "LoadCredentialEncrypted=credentials-fernet-key:" in units["provision"]
assert "127.0.0.1:5433:5432" in units["postgres"]
assert "LoadCredentialEncrypted=postgres-password:" in units["postgres"]
assert "User=destinedfx-api" in units["management"]
assert "LoadCredentialEncrypted=step-up-private-key-pem:" in units["management"]
assert "LoadCredentialEncrypted=owner-setup-token:" in units["management"]
assert "OWNER_SETUP_TOKEN_FILE=%d/owner-setup-token" in units["management"]
assert "User=destinedfx" in units["bridge_backup"] and "backup.sh" in units["bridge_backup"]
assert "ReadWritePaths=/var/lib/destinedfx/backups" in units["bridge_backup"]
assert "OnCalendar=*-*-* 02:45:00 UTC" in units["bridge_backup_timer"]
assert "ReadWritePaths=/var/backups/destinedfx-management /run/docker.sock" in units["pg_backup"]
assert "backup-management-postgres.sh" in units["pg_backup"]
assert "User=caddy" in units["caddy"] and "CAP_NET_BIND_SERVICE" in units["caddy"]
assert "User=root" in units["ddns"] and "ddns-update.py --update" in units["ddns"]
assert "/etc/destinedfx/ddns.json" in units["ddns"]
ddns_timer = (base / "destinedfx-ddns-update.timer").read_text()
if not ddns_timer.startswith("[Unit]\n") or "[Timer]\n" not in ddns_timer or "OnUnitActiveSec=5min" not in ddns_timer:
    raise SystemExit("invalid DuckDNS update timer: must refresh every five minutes")
timer = (base / "destinedfx-management-postgres-backup.timer").read_text()
if not timer.startswith("[Unit]\n") or "[Timer]\n" not in timer or "OnCalendar=*-*-* 02:25:00 UTC" not in timer:
    raise SystemExit("invalid PostgreSQL backup timer: must have the daily persistent schedule")
print("SELF_HOSTED_SOURCE_CHECK_OK")
PY
  if command -v systemd-analyze >/dev/null 2>&1; then
    systemd-analyze verify "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-host-agent.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-bridge.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-linux-slot-worker.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-provision-linux-worker.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-postgres.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-management-api.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-management-postgres-backup.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-management-postgres-backup.timer" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-caddy.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-bridge-backup.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-bridge-backup.timer" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-ddns-update.service" \
      "$SOURCE_ROOT/scripts/linux-host/systemd/destinedfx-ddns-update.timer"
  fi
  say SELF_HOSTED_INSTALL_CHECK_OK
  exit 0
fi

[[ "$MODE" == "install" ]] || block "usage: install-self-hosted.sh [install|--check]"
[[ "$EUID" -eq 0 ]] || block "run install-self-hosted.sh as root."
for cmd in systemctl systemd-creds systemd-analyze install curl visudo findmnt sudo useradd userdel Xvfb xauth wine caddy sqlite3 docker; do
  command -v "$cmd" >/dev/null || block "required command '$cmd' is missing; install Ubuntu runtime packages first."
done
VERSION="$(systemctl --version | awk 'NR==1 {print $2}')"
[[ "$VERSION" =~ ^[0-9]+$ && "$VERSION" -ge 250 ]] || block "systemd 250+ is required for encrypted service credentials."
[[ "$(uname -m)" == "x86_64" ]] || block "MT5 Linux managed execution is supported only on x86_64; ARM is not verified."
. /etc/os-release
[[ "$ID" == "ubuntu" && ( "$VERSION_ID" == "22.04" || "$VERSION_ID" == "24.04" ) ]] || block "use Ubuntu 22.04 or 24.04."
[[ -x /usr/bin/wine && -x /usr/bin/caddy && -x /usr/bin/Xvfb && -x /usr/bin/xauth ]] || block "Wine, Caddy, Xvfb and xauth must be at standard Ubuntu paths."
[[ "$(findmnt -n -o FSTYPE --target /run)" == "tmpfs" ]] || block "/run must be tmpfs for transient decrypted credentials."

private_root_file() {
  local path="$1" mode
  [[ -f "$path" && ! -L "$path" ]] || block "required regular file missing: $path"
  [[ "$(stat -c '%u' "$path")" == "0" ]] || block "file must be root-owned: $path"
  mode="$(stat -c '%a' "$path")"
  [[ "$mode" == "600" || "$mode" == "640" ]] || block "file mode must be 0600 or 0640: $path"
}
private_root_file "$HOST_ENV"
private_root_file "$BRIDGE_ENV"
for name in credentials-fernet-key worker-bootstrap-token host-agent-token postgres-password postgres-app-password owner-setup-token management-step-up-private-key-pem; do
  private_root_file "$CREDENTIAL_DIR/destinedfx-$name.cred"
done
set -a
. "$HOST_ENV"
. "$BRIDGE_ENV"
set +a

id "$SERVICE_USER" >/dev/null 2>&1 || block "service account '$SERVICE_USER' is missing; run bootstrap-self-hosted-host.sh."
OWNER_UID="$(id -u "$SERVICE_USER")"
OWNER_GID="$(id -g "$SERVICE_USER")"
API_USER=destinedfx-api
id "$API_USER" >/dev/null 2>&1 || block "management service account '$API_USER' is missing; run bootstrap-self-hosted-host.sh."
API_UID="$(id -u "$API_USER")"
API_GID="$(id -g "$API_USER")"
IFS=: read -r _ _ _ _ _ BRIDGE_HOME BRIDGE_SHELL < <(getent passwd "$SERVICE_USER")
IFS=: read -r _ _ _ _ _ API_HOME API_SHELL < <(getent passwd "$API_USER")
[[ "$API_UID" -gt 0 && "$API_GID" -gt 0 && "$API_HOME" == "/var/lib/destinedfx-api" && "$API_SHELL" == "/usr/sbin/nologin" ]] || block "Management API service identity must be non-root, nologin, and own /var/lib/destinedfx-api."
[[ "$OWNER_UID" -gt 0 && "$OWNER_GID" -gt 0 && "$BRIDGE_HOME" == "/var/lib/destinedfx" && "$BRIDGE_SHELL" == "/usr/sbin/nologin" ]] || block "Bridge service identity must be non-root, nologin, and own /var/lib/destinedfx."
[[ "$DESTINEDFX_HOST_OWNER_UID" == "$OWNER_UID" && "$DESTINEDFX_HOST_OWNER_GID" == "$OWNER_GID" ]] || block "host.env owner UID/GID does not match the Bridge service user."
[[ "$BRIDGE_HOST_PROFILE" == "PERSISTENT" && "$BRIDGE_HOST_MODE" == "linux-host" && "$EXECUTION_STORAGE_DURABLE" == "true" ]] || block "host.env must select persistent Linux execution."
[[ "$DESTINEDFX_ISOLATED_SLOTS" == "true" ]] || block "per-user isolated slots must be enabled."
[[ "$DESTINEDFX_WORKER_ID" =~ ^[A-Za-z0-9._-]{1,128}$ && "$HOST_GENERATION" =~ ^[A-Za-z0-9._-]{1,128}$ ]] || block "worker ID or host generation is invalid."
[[ "$DESTINEDFX_SLOT_MAX_TERMINALS" =~ ^[0-9]+$ ]] || block "slot capacity must be numeric."
MAX_SLOTS="$DESTINEDFX_SLOT_MAX_TERMINALS"
[[ "$MAX_SLOTS" -ge 2 && "$MAX_SLOTS" -le 8 ]] || block "configure 2..8 isolated slots."

"$PYTHON" - "$BRIDGE_BASE_URL" "$BRIDGE_HOST" "$EXPECTED_FORWARDED_HOST" "$APP_DOMAIN" "$CADDY_EMAIL" "$ADMIN_EMAILS" "$MANAGEMENT_STEP_UP_PUBLIC_KEY_FILE" <<'PY'
import re
import sys
from pathlib import Path
from urllib.parse import urlsplit
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
origin, proxy_host, allowed_host, api_host, caddy_email, admin_email, key_file = sys.argv[1:]
u = urlsplit(origin)
dns_name = re.compile(r"(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
email_pattern = re.compile(r"^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")
host = (u.hostname or "").lower().rstrip(".")
try:
    port = u.port
except ValueError:
    raise SystemExit("BLOCKED: invalid Bridge HTTPS port.") from None
if u.scheme != "https" or not host or u.username or u.password or port not in (None, 443) or u.path not in ("", "/") or u.query or u.fragment:
    raise SystemExit("BLOCKED: BRIDGE_BASE_URL must be an exact HTTPS origin without credentials, custom port, path, query or fragment.")
if host.endswith(".example.com") or host in {"example.com", "localhost"} or not dns_name.fullmatch(host):
    raise SystemExit("BLOCKED: replace the sample Bridge domain with a real operator-controlled DNS hostname.")
if host != proxy_host.lower().rstrip(".") or host != allowed_host.lower().rstrip("."):
    raise SystemExit("BLOCKED: BRIDGE_HOST and EXPECTED_FORWARDED_HOST must match BRIDGE_BASE_URL.")
api_host = api_host.lower().rstrip(".")
if not dns_name.fullmatch(api_host) or api_host in {"example.com", "localhost"} or api_host.endswith(".example.com"):
    raise SystemExit("BLOCKED: APP_DOMAIN must be a real operator-controlled DNS hostname.")
if api_host == host:
    raise SystemExit("BLOCKED: APP_DOMAIN and BRIDGE_HOST must be separate HTTPS hostnames.")
if not email_pattern.fullmatch(caddy_email) or caddy_email.lower().endswith("@example.com"):
    raise SystemExit("BLOCKED: set a valid real CADDY_EMAIL for TLS expiry notices.")
admin_emails = [item.strip() for item in admin_email.split(",") if item.strip()]
if not admin_emails or any(not email_pattern.fullmatch(item) or item.lower().endswith("@example.com") for item in admin_emails):
    raise SystemExit("BLOCKED: set one or more valid initial administrator email addresses in ADMIN_EMAILS.")
path = Path(key_file)
if not path.is_file() or path.is_symlink() or path.stat().st_size < 80:
    raise SystemExit("BLOCKED: management backend Ed25519 public key is missing.")
try:
    key = serialization.load_pem_public_key(path.read_bytes())
except Exception:
    raise SystemExit("BLOCKED: management public key is invalid PEM.") from None
if not isinstance(key, Ed25519PublicKey):
    raise SystemExit("BLOCKED: management public key must be Ed25519.")
print("SELF_HOSTED_DOMAIN_AND_MANAGEMENT_KEY_OK")
PY
for name in credentials-fernet-key worker-bootstrap-token host-agent-token postgres-password postgres-app-password owner-setup-token; do
  systemd-creds decrypt --name="$name" "$CREDENTIAL_DIR/destinedfx-$name.cred" /dev/null >/dev/null || block "encrypted credential invalid: $name"
done
systemd-creds decrypt --name=step-up-private-key-pem "$CREDENTIAL_DIR/destinedfx-management-step-up-private-key-pem.cred" /dev/null >/dev/null || block "encrypted management signing credential is invalid."
[[ -x /usr/bin/docker ]] || block "Docker CLI must be installed at /usr/bin/docker."

TEMPLATE="$DESTINEDFX_MT5_TERMINAL_TEMPLATE"
[[ -n "$TEMPLATE" && -f "$MT5_TERMINAL_EXE" && ! -L "$MT5_TERMINAL_EXE" ]] || block "genuine terminal64.exe is missing from host.env template."
[[ -f "$MT5_METAEDITOR_EXE" && ! -L "$MT5_METAEDITOR_EXE" ]] || block "genuine MetaEditor64.exe is missing from host.env template."
[[ -f "$TEMPLATE/MQL5/Include/Trade/Trade.mqh" ]] || block "MT5 Standard Library is missing."
[[ -f "$SOURCE_ROOT/mt5-ea/DestinedFXTraderEA.mq5" ]] || block "DestinedFX EA source is missing."

TOTAL_KIB="$(awk '/^MemTotal:/ {print $2}' /proc/meminfo)"
CPU_COUNT="$(getconf _NPROCESSORS_ONLN)"
TOTAL_BYTES=$((TOTAL_KIB * 1024))
RAM_SLOTS=0
if (( TOTAL_BYTES > 2 * 1024 * 1024 * 1024 )); then RAM_SLOTS=$(((TOTAL_BYTES - 2 * 1024 * 1024 * 1024) / (3 * 1024 * 1024 * 1024))); fi
STATIC_CAPACITY="$RAM_SLOTS"
(( CPU_COUNT < STATIC_CAPACITY )) && STATIC_CAPACITY="$CPU_COUNT"
(( STATIC_CAPACITY > 8 )) && STATIC_CAPACITY=8
(( STATIC_CAPACITY >= MAX_SLOTS )) || block "configured slots exceed measured CPU/RAM capacity (2 GiB OS reserve + 3 GiB per terminal)."

for unit in destinedfx-mt5.service destinedfx-xvfb.service destinedfx-linux-worker.service destinedfx-linux-worker.timer; do
  if systemctl is-active --quiet "$unit"; then
    block "legacy single-terminal unit '$unit' is active; reconcile and stop it safely before migration. No process was stopped."
  fi
done
if pgrep -af 'terminal64\.exe|terminal\.exe' | grep -v -E 'pgrep -af|install-self-hosted' >/dev/null 2>&1; then
  block "a MetaTrader process is already running outside the isolated host; reconcile it before migration. No process was stopped."
fi

install -d -o root -g root -m 0755 "$DEST_ROOT" "$DEST_ROOT/bridge" "$DEST_ROOT/management" "$DEST_ROOT/managed-worker" "$DEST_ROOT/mt5-ea" "$DEST_ROOT/scripts/linux-host" "$UNIT_DIR"
install -d -o "$API_UID" -g "$API_GID" -m 0700 /var/lib/destinedfx-api
install -d -o root -g root -m 0700 /var/lib/destinedfx-management
install -d -o 999 -g 999 -m 0700 /var/lib/destinedfx-management/postgres
install -d -o root -g root -m 0700 /var/backups/destinedfx-management
install -d -o "$OWNER_UID" -g "$OWNER_GID" -m 0700 /var/lib/destinedfx /var/lib/destinedfx/host-runtime \
  /var/lib/destinedfx/host-runtime/runtime /var/lib/destinedfx/host-runtime/runtime/slot-runtime \
  /var/lib/destinedfx/host-runtime/isolated-slots /var/lib/destinedfx/backups
install -d -o "$OWNER_UID" -g "$OWNER_GID" -m 0750 /var/lib/destinedfx-caddy /var/lib/destinedfx-caddy/data /var/lib/destinedfx-caddy/config
install -d -o root -g root -m 0755 /etc/destinedfx/host-enrolment   # root-owned, outside the Bridge data volume, read-only to the service (ProtectSystem=strict)
install -d -o root -g root -m 0711 /home/destinedfx-slots
chown "$OWNER_UID:$OWNER_GID" "$TEMPLATE"
chmod 0750 "$TEMPLATE"

"$PYTHON" -m venv "$DEST_ROOT/venv" || block "Python virtual environment creation failed; install python3-venv."
"$DEST_ROOT/venv/bin/python" -m pip install --disable-pip-version-check --no-cache-dir -r "$SOURCE_ROOT/bridge/requirements-production.txt"
"$PYTHON" -m venv "$DEST_ROOT/management/venv" || block "Management API Python virtual environment creation failed."
"$DEST_ROOT/management/venv/bin/python" -m pip install --disable-pip-version-check --no-cache-dir -r "$SOURCE_ROOT/backend/requirements.txt"
for rel in app.py host_identity.py enrol_host.py host_lifecycle.py quantitative.py owner_ctl.py mt5_server_catalog.py pairing_client.py biquote_client.py; do
  install -o root -g root -m 0644 "$SOURCE_ROOT/bridge/$rel" "$DEST_ROOT/bridge/$rel"
done
for rel in worker.py mt5_journal.py; do
  install -o root -g root -m 0644 "$SOURCE_ROOT/managed-worker/$rel" "$DEST_ROOT/managed-worker/$rel"
done
cp -a "$SOURCE_ROOT/backend/app" "$DEST_ROOT/management/app"
cp -a "$SOURCE_ROOT/backend/alembic" "$DEST_ROOT/management/alembic"
install -o root -g root -m 0644 "$SOURCE_ROOT/backend/alembic.ini" "$SOURCE_ROOT/backend/requirements.txt" "$DEST_ROOT/management/"
chown -R root:root "$DEST_ROOT/management"
chmod -R a+rX,go-w "$DEST_ROOT/management"
for rel in host-agent.py linux-slot-worker.py linux_isolation.py accept_two_user_runtime.py; do
  install -o root -g root -m 0755 "$SCRIPT_DIR/$rel" "$DEST_ROOT/scripts/linux-host/$rel"
done
# The slot worker imports host_lifecycle from its own directory; the single source file lives in bridge/.
install -o root -g root -m 0644 "$SOURCE_ROOT/bridge/host_lifecycle.py" "$DEST_ROOT/scripts/linux-host/host_lifecycle.py"
for rel in backup.sh restore-test.sh show-owner-setup-token.sh host-doctor.sh setup-unattended-upgrades.sh wine-guard.sh ddns-update.py; do
  install -o root -g root -m 0755 "$SCRIPT_DIR/$rel" "$DEST_ROOT/scripts/linux-host/$rel"
done
install -o root -g root -m 0755 "$SCRIPT_DIR/provision-worker-token.sh" "$DEST_ROOT/scripts/linux-host/provision-worker-token.sh"
install -o root -g root -m 0755 "$SCRIPT_DIR/provision-postgres-app-role.sh" "$DEST_ROOT/scripts/linux-host/provision-postgres-app-role.sh"
install -o root -g root -m 0755 "$SCRIPT_DIR/backup-management-postgres.sh" "$DEST_ROOT/scripts/linux-host/backup-management-postgres.sh"
install -o root -g root -m 0644 "$SOURCE_ROOT/bridge/requirements-production.txt" "$DEST_ROOT/bridge/requirements-production.txt"
cp -a "$SOURCE_ROOT/mt5-ea/." "$DEST_ROOT/mt5-ea/"
chown -R root:root "$DEST_ROOT/mt5-ea"
chmod -R a+rX,go-w "$DEST_ROOT/mt5-ea"
install -o root -g root -m 0644 "$SCRIPT_DIR/Caddyfile" /etc/caddy/Caddyfile
chown root:caddy "$BRIDGE_ENV"
chmod 0640 "$BRIDGE_ENV"
chown root:root "$HOST_ENV"
chmod 0600 "$HOST_ENV"

# --- Host identity: enrolment is an explicit owner action; the Bridge is never started without it. ---
ENROL_DIR=/etc/destinedfx/host-enrolment
if [[ ! -f "$ENROL_DIR/host-enrolment.json" ]]; then
  ENROL_CMD="$DEST_ROOT/venv/bin/python $DEST_ROOT/bridge/enrol_host.py enrol --data-dir /var/lib/destinedfx --enrolment-dir $ENROL_DIR --bridge-gid $OWNER_GID"
  if [[ "${DESTINEDFX_ENROL_HOST_IDENTITY:-}" == "yes" ]]; then
    ( cd "$DEST_ROOT/bridge" && $ENROL_CMD ) || block "host identity enrolment failed; nothing was started."
  else
    block "Host identity is not enrolled, so this host cannot be PERSISTENT. Review, then run as root: (cd $DEST_ROOT/bridge && $ENROL_CMD)  -- or re-run this installer with DESTINEDFX_ENROL_HOST_IDENTITY=yes. The Bridge was not started."
  fi
fi
# Prove the unprivileged Bridge user can verify the enrolment (and cannot rewrite it) before starting anything.
runuser -u destinedfx -- env HOST_ENROLMENT_DIR="$ENROL_DIR" PYTHONPATH="$DEST_ROOT/bridge" "$DEST_ROOT/venv/bin/python" -c "
import pathlib, host_identity as hi
hi.verify_storage(pathlib.Path('$ENROL_DIR'), pathlib.Path('/var/lib/destinedfx'))
" || block "the Bridge service user could not verify the enrolled host and storage identity (see enrol_host.py output); nothing was started."
for unit in destinedfx-host-agent.service destinedfx-postgres.service destinedfx-management-api.service destinedfx-bridge.service destinedfx-provision-linux-worker.service destinedfx-linux-slot-worker.service destinedfx-caddy.service destinedfx-management-postgres-backup.service destinedfx-management-postgres-backup.timer destinedfx-bridge-backup.service destinedfx-bridge-backup.timer destinedfx-ddns-update.service destinedfx-ddns-update.timer; do
  install -o root -g root -m 0644 "$SCRIPT_DIR/systemd/$unit" "$UNIT_DIR/$unit"
done
systemd-analyze verify "$UNIT_DIR/destinedfx-host-agent.service" "$UNIT_DIR/destinedfx-postgres.service" \
  "$UNIT_DIR/destinedfx-management-api.service" "$UNIT_DIR/destinedfx-bridge.service" \
  "$UNIT_DIR/destinedfx-provision-linux-worker.service" "$UNIT_DIR/destinedfx-linux-slot-worker.service" \
  "$UNIT_DIR/destinedfx-management-postgres-backup.service" "$UNIT_DIR/destinedfx-management-postgres-backup.timer" \
  "$UNIT_DIR/destinedfx-caddy.service" "$UNIT_DIR/destinedfx-bridge-backup.service" "$UNIT_DIR/destinedfx-bridge-backup.timer" \
  "$UNIT_DIR/destinedfx-ddns-update.service" "$UNIT_DIR/destinedfx-ddns-update.timer" || block "systemd unit validation failed."
systemctl daemon-reload
systemctl enable --now docker.service
for attempt in $(seq 1 30); do
  if docker info >/dev/null 2>&1; then break; fi
  sleep 2
done
docker info >/dev/null 2>&1 || block "local Docker Engine did not become ready."
caddy validate --config /etc/caddy/Caddyfile || block "Caddy rejected the self-hosted two-origin ingress configuration."
systemctl disable destinedfx-linux-worker.timer >/dev/null 2>&1 || true
systemctl disable destinedfx-linux-worker.service destinedfx-mt5.service destinedfx-xvfb.service >/dev/null 2>&1 || true
for unit in destinedfx-host-agent.service destinedfx-postgres.service destinedfx-management-api.service destinedfx-bridge.service destinedfx-provision-linux-worker.service destinedfx-linux-slot-worker.service destinedfx-caddy.service; do
  systemctl enable "$unit" >/dev/null
  systemctl start "$unit"
done
systemctl enable --now destinedfx-management-postgres-backup.timer >/dev/null
systemctl enable --now destinedfx-bridge-backup.timer >/dev/null
if [[ -f /etc/destinedfx/ddns.json ]]; then
  systemctl enable --now destinedfx-ddns-update.timer >/dev/null
fi
for attempt in $(seq 1 30); do
  if curl --fail --silent --max-time 3 -H 'X-Forwarded-Proto: https' -H "Host: $BRIDGE_HOST" http://127.0.0.1:8000/health/live >/dev/null 2>&1; then break; fi
  sleep 2
done
curl --fail --silent --max-time 5 -H 'X-Forwarded-Proto: https' -H "Host: $BRIDGE_HOST" http://127.0.0.1:8000/health/live >/dev/null || block "Bridge liveness failed; inspect journalctl -u destinedfx-bridge.service."
for attempt in $(seq 1 45); do
  if curl --fail --silent --max-time 5 --resolve "$BRIDGE_HOST:443:127.0.0.1" "https://$BRIDGE_HOST/health/live" >/dev/null 2>&1; then break; fi
  sleep 2
done
curl --fail --silent --max-time 10 --resolve "$BRIDGE_HOST:443:127.0.0.1" "https://$BRIDGE_HOST/health/live" >/dev/null || block "local Caddy HTTPS failed; check free DuckDNS, router TCP 80/443 forwarding and public-IP/CGNAT status."
READY_CODE="$(curl --silent --output /dev/null --write-out '%{http_code}' --max-time 10 --resolve "$BRIDGE_HOST:443:127.0.0.1" "https://$BRIDGE_HOST/health/ready" || true)"
[[ "$READY_CODE" == "200" ]] || block "Bridge /health/ready returned HTTP $READY_CODE through local Caddy; inspect DNS/ACME forwarding, host-agent, Wine, Xvfb, xauth, memory and journals."
for attempt in $(seq 1 30); do
  if curl --fail --silent --max-time 5 --resolve "$APP_DOMAIN:443:127.0.0.1" "https://$APP_DOMAIN/ready" >/dev/null 2>&1; then break; fi
  sleep 2
done
curl --fail --silent --max-time 10 --resolve "$APP_DOMAIN:443:127.0.0.1" "https://$APP_DOMAIN/health" >/dev/null || block "Management API liveness failed; inspect destinedfx-management-api.service."
curl --fail --silent --max-time 10 --resolve "$APP_DOMAIN:443:127.0.0.1" "https://$APP_DOMAIN/ready" >/dev/null || block "Management API database readiness failed; inspect destinedfx-postgres.service."
KEY_JSON="$(curl --fail --silent --show-error --max-time 10 "https://$APP_DOMAIN/api/v1/auth/bridge-verification-key")" || block "Management API cannot publish its Bridge verification key."
"$PYTHON" - "$KEY_JSON" <<'PY'
import json, sys
try:
    payload = json.loads(sys.argv[1])
except Exception:
    raise SystemExit("BLOCKED: management API verification-key response is not valid JSON.")
if payload.get("algorithm") != "EdDSA" or payload.get("issuer") != "destinedfx-management" or payload.get("audience") != "destinedfx-bridge" or not str(payload.get("public_key_pem", "")).startswith("-----BEGIN PUBLIC KEY-----"):
    raise SystemExit("BLOCKED: management API did not publish the expected EdDSA Bridge verification key.")
print("MANAGEMENT_BRIDGE_VERIFICATION_KEY_OK")
PY
"$PYTHON" "$SCRIPT_DIR/public-endpoints.py" --source "$BRIDGE_ENV" --output "$CONFIG_DIR/public-endpoints.json" || block "could not publish the verified public endpoint manifest."
chown root:root "$CONFIG_DIR/public-endpoints.json"
chmod 0644 "$CONFIG_DIR/public-endpoints.json"
say "Published public-only endpoint manifest at $CONFIG_DIR/public-endpoints.json."
say SELF_HOSTED_RUNTIME_INSTALLED
say "DestinedFX Bridge, root attestation agent, per-user slot worker and local Caddy HTTPS are enabled."
say "No external execution host was configured. No broker credentials were requested or imported."
say "Infrastructure readiness is not a broker login, DEMO fill or LIVE trade."
