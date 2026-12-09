#!/usr/bin/env bash
# READ-ONLY: what happened to the MT5 installer started by deploy/codespaces/gui.sh?
# Looks only at the LAST run in runtime/installer-gui.log (the log is appended across runs, so the
# last run starts at the last 'Authenticode signer' line). Prints one VERDICT line. Changes nothing,
# kills nothing, never prints secrets (no vnc.pass, no broker data).
set -uo pipefail
STATE="${DESTINEDFX_CODESPACES_STATE_DIR:-$HOME/.local/share/destinedfx-codespaces}"
LOG="$STATE/runtime/installer-gui.log"
MT5DIR="${WINEPREFIX:-$HOME/.mt5}/drive_c/Program Files/MetaTrader 5"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
echo "now (UTC): $(date -u +%FT%TZ)"
[[ -f "$LOG" ]] || { echo "VERDICT: no installer log at $LOG: gui.sh has not run in this state dir."; exit 2; }
echo "log: $(stat -c '%s bytes, last written %y' "$LOG")"
start="$(grep -n 'Authenticode signer' "$LOG" | tail -n 1 | cut -d: -f1)"
RUN="$(tail -n +"${start:-1}" "$LOG")"
echo "last run: from log line ${start:-1}, $(printf '%s\n' "$RUN" | wc -l) lines"

echo; echo "== runner / wine processes of this user (pid age state command)"
alive="$(ps -u "$(id -u)" -o pid=,etimes=,stat=,args= 2>/dev/null | grep -E 'install-mt5\.sh|mt5setup|finalize-mt5-install|wineserver|services\.exe' | grep -v grep || true)"
printf '%s\n' "${alive:-  (none)}" | cut -c1-170
runner_alive="$(printf '%s\n' "$alive" | grep -E 'install-mt5\.sh|mt5setup' || true)"

echo; echo "== outcome lines in the last run"
printf '%s\n' "$RUN" | grep -E '^(PASS|FAIL|BLOCKED|OWNER STEP)' | cut -c1-200 | tail -n 12

echo; echo "== MetaTrader folder: $MT5DIR"
if [[ -d "$MT5DIR" ]]; then ls -l --time-style=+%F\ %T "$MT5DIR" 2>/dev/null | head -n 12; else echo "  (does not exist)"; fi
[[ -s "$STATE/installer-verified" ]] && echo "marker installer-verified: present ($(stat -c %y "$STATE/installer-verified"))" || echo "marker installer-verified: absent"

echo
if printf '%s\n' "$RUN" | grep -q '^PASS: installer acceptance marker created'; then
  echo "VERDICT: installer finished and the shared finalizer reported PASS. Terminal readiness is still NOT verified (start.sh / self-check decides)."
elif printf '%s\n' "$RUN" | grep -q '^FAIL: MetaTrader GUI installer exited with status'; then
  echo "VERDICT: the wizard EXITED WITH FAILURE: $(printf '%s\n' "$RUN" | grep '^FAIL: MetaTrader GUI installer exited' | tail -n 1 | cut -c1-120). No completion marker was written."
elif printf '%s\n' "$RUN" | grep -q '^FAIL:'; then
  echo "VERDICT: the run FAILED: $(printf '%s\n' "$RUN" | grep '^FAIL:' | tail -n 1 | cut -c1-160)"
elif [[ -n "$runner_alive" ]]; then
  echo "VERDICT: the installer is STILL RUNNING (see the process list); it has not reported an outcome."
else
  echo "VERDICT: the installer runner is GONE and printed NO outcome line: it was killed or crashed (or the Codespace restarted). It did not finish."
fi
if ! printf '%s\n' "$RUN" | grep -q -E '^PASS: installer acceptance' && [[ -z "$runner_alive" ]] && command -v python3 >/dev/null; then
  echo; echo "== Wine log facts for the last run (facts only, no cause)"
  tmp="$(mktemp)"; printf '%s\n' "$RUN" >"$tmp"; python3 -I "$HERE/wine-setup-summary.py" "$tmp" 2>&1 | cut -c1-200 | head -n 40; rm -f "$tmp"
fi
