#!/usr/bin/env bash
# One command for Lightning AI Studio: setup, Bridge, VNC, noVNC, Wine + MT5,
# auto-pairing and the auto-wake supervisor. Everything runs in the background.
#   ./start_all_lightning.sh
# Switches:
#   SKIP_VNC=1           no desktop
#   SKIP_MT5=1           no Wine/MT5
#   LIGHTNING_DRY_RUN=1  show install steps only
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/scripts/lightning/common.sh"

# Keep the studio awake. AUTO_WAKE disables the idle sleep and the 12h guard.
export AUTO_WAKE="${AUTO_WAKE:-true}"
export DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS="${DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS:-0}"
export AUTO_PAIRING="${AUTO_PAIRING:-true}"

step() { echo; echo "== $* =="; }

step "1/6 Python environment, keys, .data"
./lightning_setup.sh

if [ "${SKIP_VNC:-0}" != "1" ]; then
  step "2/6 VNC, XFCE and noVNC packages"
  ./scripts/lightning/setup_vnc.sh
else
  step "2/6 VNC skipped"
fi

if [ "${SKIP_MT5:-0}" != "1" ]; then
  step "3/6 Wine and MT5"
  ./scripts/lightning/setup_wine_mt5.sh
else
  step "3/6 Wine and MT5 skipped"
fi

step "4/6 Bridge on port $BRIDGE_PORT"
save_public_url || true
./scripts/lightning/register_public_url.py 2>/dev/null || true
if start_bridge_bg; then
  echo "Bridge is up."
else
  echo "ERROR: the Bridge did not start. Last log lines:" >&2
  tail -n 20 "$LOGS/bridge.log" >&2 || true
fi

if [ "${SKIP_VNC:-0}" != "1" ]; then
  step "5/6 Desktop: VNC $VNC_PORT, noVNC $NOVNC_PORT"
  start_vnc_bg
  touch "$RUN/vnc.started"
  sleep 3
  if [ "${SKIP_MT5:-0}" != "1" ]; then
    start_mt5_bg
    touch "$RUN/mt5.started"
  fi
else
  step "5/6 Desktop skipped"
fi

step "6/6 Auto-wake supervisor"
# REMOVED 2026-12-27: artificial-activity keep-alive/autowake/registrar loops deleted for host Terms compliance (no ping loop, no idle evasion). Boot startup of MT5/bridge is unaffected.
# REMOVED 2026-12-27: artificial-activity keep-alive/autowake/registrar loops deleted for host Terms compliance (no ping loop, no idle evasion). Boot startup of MT5/bridge is unaffected.

PUBLIC="$(public_url || true)"
echo
echo "================ DestinedFX on Lightning ================"
echo "Bridge health:  http://localhost:$BRIDGE_PORT/health"
if [ -n "$PUBLIC" ]; then
  echo "Bridge public:  $PUBLIC"
  echo "                paste this in Android: Bot -> Managed MT5 -> Bridge URL"
  echo "Desktop:        $PUBLIC/vnc/vnc.html?autoconnect=1&resize=scale"
else
  echo "Bridge public:  not found yet; check /health bridge_public_url"
fi
echo "VNC password:   $SECRETS/vnc_password"
echo "Logs:           $LOGS"
echo "Status:         ./status_lightning.sh"
echo "Stop:           ./stop_all_lightning.sh"

step "Health"
if bridge_ok; then
  bridge_health | python3 -c 'import json,sys
d=json.load(sys.stdin)
for key in ("status","bridge_role","pairing_vault","auto_pairing","paired_app",
            "pairing_expires_at","auto_wake","host_lifecycle_status"):
    print("%-24s %s" % (key, d.get(key)))' 2>/dev/null || bridge_health
else
  echo "health not ready yet"
fi

step "Auto pairing"
AUTO_PAIR="$(curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/v1/pairing/auto" 2>/dev/null)"
printf '%s' "$AUTO_PAIR" | python3 -c 'import json,sys
try: d=json.load(sys.stdin)
except Exception: print("auto pairing not ready"); raise SystemExit(0)
if d.get("pairing_token"):
    print("paired:      ", d.get("paired"))
    print("bridge_url:  ", d.get("bridge_url"))
    print("expires_at:  ", d.get("expires_at"))
    print("token:       ", d.get("pairing_token"))
else:
    print("auto pairing:", d.get("detail", d))
' 2>/dev/null || true

echo
echo "Auto-wake runs every ${KEEPALIVE_SECONDS}s. It restarts the Bridge after ${HEALTH_FAIL_LIMIT} failed health checks."
