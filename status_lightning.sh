#!/usr/bin/env bash
# Show the Lightning host state. If the Bridge is down, restart it first.
#   ./status_lightning.sh
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/scripts/lightning/common.sh"

if ! bridge_ok; then
  echo "Bridge is down. Restarting it..."
  echo 0 > "$RUN/health_fails"
  if start_bridge_bg; then
    echo "Bridge restarted."
  else
    echo "Restart failed. See $LOGS/bridge.log"
  fi
fi

echo "== DestinedFX Lightning status =="
echo "PWD:            $ROOT"
echo "Bridge (pid):   $(cat "$RUN/bridge.pid" 2>/dev/null || echo none)"
echo "Auto-wake(pid): $(cat "$RUN/autowake.pid" 2>/dev/null || echo none)"
echo "VNC (pid):      $(cat "$RUN/vnc.pid" 2>/dev/null || echo none)"
echo "MT5 (pid):      $(cat "$RUN/mt5.pid" 2>/dev/null || echo none)"
echo "Public URL:     $(public_url || echo 'not saved yet')"
echo

if bridge_ok; then
  echo "== /health =="
  bridge_health | python3 -c 'import json,sys
d=json.load(sys.stdin)
for key in ("status","bridge_role","pairing_vault","auto_pairing","paired_app",
            "pairing_expires_at","bridge_public_url","host_profile","auto_wake",
            "host_lifecycle_status","auto_sleep_idle_seconds"):
    print("%-24s %s" % (key, d.get(key)))
print("%-24s %s" % ("mt5_status", json.dumps(d.get("mt5_status"))))
print("%-24s %s" % ("wine_status", json.dumps(d.get("wine_status"))))' 2>/dev/null || bridge_health
else
  echo "Bridge is still down. Recent log:"
  tail -n 20 "$LOGS/bridge.log" 2>/dev/null || true
fi

echo
echo "== MT5 login proof =="
for f in "$LOGS"/mt5-login-*.log; do
  [ -f "$f" ] || continue
  grep -h '^MT5 LOGGED IN' "$f" 2>/dev/null | tail -1
done | tail -1
echo
echo "== READY proof =="
grep -h '^READY' "$LOGS/drive-final.log" 2>/dev/null | tail -1 || true
echo
echo "== Ports =="
for port in "$BRIDGE_PORT" "$VNC_PORT" "$NOVNC_PORT"; do
  if ss -ltn 2>/dev/null | grep -q ":$port "; then
    echo "$port listening"
  else
    echo "$port not listening"
  fi
done

echo
echo "Logs: $LOGS"
