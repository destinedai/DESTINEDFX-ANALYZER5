#!/usr/bin/env bash
# CI / disposable-host check of the documented owner Docker flow: enrol as root, run the Bridge unprivileged,
# verify a signed attestation, then prove a service-recreated storage marker is refused. No broker, no orders.
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
export HOST_ENROLMENT_HOST_DIR="$work/enrolment"
sudo install -d -o root -g root -m 0755 "$HOST_ENROLMENT_HOST_DIR"
openssl genpkey -algorithm ED25519 -out "$work/step-up.pem" 2>/dev/null
export MANAGEMENT_STEP_UP_PUBLIC_KEY="$(openssl pkey -in "$work/step-up.pem" -pubout)"
export CREDENTIALS_FERNET_KEY="$(head -c 32 /dev/urandom | base64 | tr '+/' '-_')"
export WORKER_BOOTSTRAP_TOKEN="$(openssl rand -hex 32)"
export HOST_GENERATION=compose-smoke BRIDGE_BASE_URL=https://bridge.ci.example.ts.net
export BRIDGE_HOST=bridge.ci.example.ts.net TAILSCALE_IPV4=127.0.0.1
printf 'services:\n  bridge:\n    environment:\n      ALLOW_LOOPBACK_HTTP: "true"\n' > "$work/loopback.yaml"
compose() { docker compose -p destinedfx-smoke -f bridge/compose.owner.yaml -f "$work/loopback.yaml" "$@"; }
cleanup() {
  status=$?
  [[ $status -eq 0 ]] || compose logs --no-color bridge | tail -n 80 || true
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  sudo rm -rf "$work"
}
trap cleanup EXIT

compose build bridge
compose run --rm --no-deps --user 0:0 -v "$HOST_ENROLMENT_HOST_DIR:/enrol" --entrypoint python bridge \
  enrol_host.py enrol --data-dir /data --enrolment-dir /enrol --bridge-gid 10001
compose run --rm --no-deps -v "$HOST_ENROLMENT_HOST_DIR:/enrol:ro" --entrypoint python bridge \
  enrol_host.py pairing-uri --enrolment-dir /enrol --https-url "$BRIDGE_BASE_URL" | grep -q '^destinedfx://pair?v=1&'
compose up -d --no-deps bridge

probe() {
  compose exec -T -u 10001:10001 bridge python - "$1" <<'PY'
import json, pathlib, sys, time, urllib.error, urllib.request
import host_identity as hi

def call(path, body=None):
    request = urllib.request.Request("http://127.0.0.1:8000" + path, data=body, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=5) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)

for _ in range(60):
    try:
        call("/health/live")
        break
    except OSError:
        time.sleep(1)
expected = sys.argv[1]
pinned = hi.load_enrolment(pathlib.Path("/enrolment"))
challenge = call("/v1/host/challenge", b"")[1]["challenge"]
status, body = call("/v1/host/attest", json.dumps({"challenge": challenge}).encode())
if expected == "OK":
    assert status == 200, body
    hi.verify_statement(body, pinned.public_key_spki_b64u, challenge)
    assert call("/health")[1]["host_profile"] == "PERSISTENT"
else:
    assert status == 503 and body["detail"]["code"] == expected, (status, body)
print("COMPOSE_ATTESTATION", expected)
PY
}
probe OK
compose exec -T -u 10001:10001 bridge sh -c \
  'cp /data/.destinedfx-storage-id /data/copy && rm -f /data/.destinedfx-storage-id && mv /data/copy /data/.destinedfx-storage-id'
probe STORAGE_MARKER_NOT_ROOT_OWNED
