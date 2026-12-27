#!/usr/bin/env bash
# Run once each time the Lightning studio starts. Official Lightning hook:
# ~/.lightning_studio/on_start.sh runs every Studio start WITHOUT a terminal.
# This script also stays callable from ~/.bashrc / ~/.studiorc for older setups.
# Idempotent: safe to run many times. Never kills a healthy Bridge.
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/scripts/lightning/common.sh"

# 1) Make sure the official on-start hook exists (created once by drive.sh too).
HOOK_DIR="$HOME/.lightning_studio"
HOOK_FILE="$HOOK_DIR/on_start.sh"
ROOT_REAL="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
mkdir -p "$HOOK_DIR" 2>/dev/null || true
if [ ! -f "$HOOK_FILE" ] || ! grep -qF "DESTINEDFX on_start" "$HOOK_FILE" 2>/dev/null; then
  {
    printf '#!/usr/bin/env bash\n'
    printf '# DESTINEDFX on_start: resume Bridge + registrar after Studio start. Idempotent.\n'
    printf 'ROOT="%s"\n' "$ROOT_REAL"
    printf 'if [ -x "$ROOT/on_studio_start.sh" ]; then\n'
    printf '  nohup "$ROOT/on_studio_start.sh" >> "$ROOT/.data/logs/studio-start.log" 2>&1 &\n'
    printf 'fi\n'
  } > "$HOOK_FILE.new" && chmod +x "$HOOK_FILE.new" && mv -f "$HOOK_FILE.new" "$HOOK_FILE"
  log "Installed official hook $HOOK_FILE"
fi
# 2) Belt and braces for terminal-open autostart (older studios).
HOOK="[ -x $ROOT_REAL/on_studio_start.sh ] && $ROOT_REAL/on_studio_start.sh >/dev/null 2>&1 || true"
for rc in "$HOME/.bashrc" "$HOME/.studiorc"; do
  [ -f "$rc" ] || : > "$rc"
  grep -qF "on_studio_start.sh" "$rc" 2>/dev/null || printf '\n# DestinedFX: resume the Bridge after a studio start\n%s\n' "$HOOK" >> "$rc"
done

if bridge_ok; then
  log "Bridge already up; making sure registrar + autowake run"
  # REMOVED 2026-12-27: artificial-activity keep-alive/autowake/registrar loops deleted for host Terms compliance (no ping loop, no idle evasion). Boot startup of MT5/bridge is unaffected.
  # REMOVED 2026-12-27: artificial-activity keep-alive/autowake/registrar loops deleted for host Terms compliance (no ping loop, no idle evasion). Boot startup of MT5/bridge is unaffected.
  if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
    log "MT5 already running; boot resume is complete"
    exit 0
  fi
  log "Bridge is up but MT5 is not; resuming the terminal and EA"
fi

# Resume the broker/mode of the last real login, not the DERIV default.
SAVED_BROKER="$(tr -d ' \r\n' < "$RUN/active_broker" 2>/dev/null || true)"
SAVED_MODE="$(tr -d ' \r\n' < "$RUN/active_mode" 2>/dev/null || true)"
ARGS=()
[ -n "$SAVED_BROKER" ] && ARGS+=(--broker "$SAVED_BROKER")
[ -n "$SAVED_MODE" ] && ARGS+=(--mode "$SAVED_MODE")
nohup "$ROOT/drive.sh" "${ARGS[@]}" >> "$LOGS/studio-start.log" 2>&1 &
log "Started drive.sh ${ARGS[*]:-} in the background; see $LOGS/studio-start.log"
