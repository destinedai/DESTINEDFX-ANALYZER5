#!/usr/bin/env bash
# Rebuild the MT5 Wine prefix (default ~/.mt5) with the explicit Wine binary (see wine-bin.sh).
# SAFE: dry-run by default; --apply MOVES the old prefix to a timestamped backup (never deletes
# it), creates a fresh prefix, proves syswow64/rundll32.exe exists, and on ANY failure moves the
# backup back. Does not install MetaTrader: rerun install-mt5.sh afterwards. Never runs wine-guard --fix.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ORIG_PATH="$PATH"
# shellcheck source=wine-bin.sh
source "$SCRIPT_DIR/wine-bin.sh"
PREFIX="${WINEPREFIX:-$HOME/.mt5}"
APPLY=0
FORCE=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --apply) APPLY=1; shift ;;
    --force) FORCE=1; shift ;;
    --wineprefix) PREFIX="${2:-}"; shift 2 ;;
    *) echo "usage: $0 [--wineprefix DIR] [--apply [--force]]" >&2; exit 2 ;;
  esac
done
[[ -n "$PREFIX" && "$PREFIX" != "/" && "$PREFIX" != "$HOME" ]] || { echo "BLOCKED: unsafe prefix path." >&2; exit 2; }
resolve_wine_bin >/dev/null || { echo "BLOCKED: no Wine binary (WINE_BIN, /opt/wine-staging/bin/wine, PATH)." >&2; exit 3; }
version="$("$WINE_BIN" --version 2>/dev/null | head -n 1 || true)"
echo "Wine binary : $WINE_BIN ($version)"
echo "Prefix      : $PREFIX"
case "$version" in
  wine-9.*) echo "BLOCKED: $WINE_BIN is Ubuntu Wine 9.x (no 32-bit support). Set WINE_BIN=/opt/wine-staging/bin/wine." >&2; exit 3 ;;
esac
command -v xvfb-run >/dev/null || { echo "BLOCKED: xvfb-run missing." >&2; exit 3; }
# PIDs of THIS user's processes whose environment names this prefix (read-only; unreadable /proc
# entries of other users are skipped). Wine respawns services.exe, so this is informational plus a
# one-shot kill list for --force; it is never re-checked in a loop.
holders() {
  local d pid
  for d in /proc/[0-9]*; do
    pid="${d#/proc/}"
    [[ -O "$d" ]] || continue
    if tr '\0' '\n' <"$d/environ" 2>/dev/null | grep -qxF "WINEPREFIX=$PREFIX"; then printf '%s\n' "$pid"; fi
  done
}
show_wine_procs() {
  ps -eo pid,ppid,etimes,user:12,args 2>/dev/null | grep -Ei 'wineserver|services\.exe|winedevice|explorer\.exe|plugplay|terminal64|wineboot' | grep -v grep || true
}
HOLDERS="$(holders | tr '\n' ' ')"
if [[ -n "$HOLDERS" ]]; then
  echo "NOTE: processes still using $PREFIX: $HOLDERS"
  show_wine_procs
fi
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
BACKUP="${PREFIX}.wine9-backup-$stamp"
if (( ! APPLY )); then
  echo "DRY RUN (nothing changed). With --apply this will:"
  [[ -n "$HOLDERS" ]] && echo "  0. Wine is running on this prefix: add --force (--apply --force) or stop it yourself first."
  [[ -e "$PREFIX" ]] && echo "  1. mv $PREFIX -> $BACKUP (kept, never deleted)" || echo "  1. (no existing prefix)"
  echo "  2. create a fresh prefix with $WINE_BIN"
  echo "  3. verify $PREFIX/drive_c/windows/syswow64/rundll32.exe; restore the backup if missing"
  exit 0
fi
if [[ -n "$HOLDERS" && $FORCE -ne 1 ]]; then
  echo "BLOCKED: Wine is running on $PREFIX. Re-run ONCE with: --apply --force (stops it for you; no manual kill)." >&2; exit 4
fi
moved=0
if [[ -e "$PREFIX" ]]; then
  mv -- "$PREFIX" "$BACKUP"; moved=1
  echo "Backed up old prefix: $BACKUP"
fi
rollback() {
  echo "FAILED: $1" >&2
  if [[ -e "$PREFIX" ]]; then mv -- "$PREFIX" "$PREFIX.new-failed-$stamp"; fi
  if (( moved )); then mv -- "$BACKUP" "$PREFIX"; echo "Old prefix restored to $PREFIX (failed attempt kept at $PREFIX.new-failed-$stamp)." >&2; fi
  exit 5
}
# EXACT command the owner proved on this Codespace (probe): no WINEARCH, no pre-created prefix
# directory (Wine creates it), caller's PATH, xvfb-run -a. Earlier version added WINEARCH=win64 and
# a pre-made dir and failed with "could not load kernel32.dll, status c0000135".
if [[ -n "$HOLDERS" ]]; then
  # The prefix is already moved, so old processes keep their old directory. Ask the OLD server to
  # exit via the backup path (try every wineserver; a mismatched version just errors), then
  # SIGTERM/SIGKILL leftovers ONCE. No loop and no BLOCKED re-check: Wine respawns services.exe.
  echo "FORCE: stopping Wine that was running on the old prefix"
  for ws in "$(PATH="$ORIG_PATH" command -v wineserver 2>/dev/null || true)" /opt/wine-staging/bin/wineserver /usr/bin/wineserver; do
    [[ -n "$ws" && -x "$ws" ]] || continue
    WINEPREFIX="$BACKUP" timeout 10 "$ws" -k >/dev/null 2>&1 || true
    WINEPREFIX="$BACKUP" timeout 10 "$ws" -w >/dev/null 2>&1 || true
  done
  for pid in $HOLDERS; do kill -TERM "$pid" 2>/dev/null || true; done
  sleep 1
  for pid in $HOLDERS; do kill -KILL "$pid" 2>/dev/null || true; done
  echo "Wine processes after force-stop (informational, not re-checked):"
  show_wine_procs
fi
if [[ -e "$PREFIX" ]]; then
  show_wine_procs
  rollback "something recreated $PREFIX while repairing: a supervisor is launching Wine on this path. Stop it first (see process list)."
fi
echo "Running: WINEDEBUG=-all WINEPREFIX=$PREFIX xvfb-run -a $WINE_BIN wineboot -u"
wine_step "${DESTINEDFX_WINE_STEP_TIMEOUT:-600}" "wineboot -u" "$PREFIX" \
  env PATH="$ORIG_PATH" WINEDEBUG=-all WINEPREFIX="$PREFIX" xvfb-run -a "$WINE_BIN" wineboot -u || rollback "wineboot failed or timed out"
wine_settle "$PREFIX" 60
RUNDLL="$PREFIX/drive_c/windows/syswow64/rundll32.exe"
[[ -s "$RUNDLL" ]] || rollback "syswow64/rundll32.exe still missing after wineboot"
chmod 700 -- "$PREFIX" 2>/dev/null || true
echo "PASS: $RUNDLL ($(stat -c %s "$RUNDLL") bytes). Old prefix kept at ${BACKUP:-none}."
echo "NEXT: reinstall MetaTrader into the new prefix: bash scripts/linux-host/install-mt5.sh (GUI/owner flow as before)."
