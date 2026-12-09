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
while [[ $# -gt 0 ]]; do
  case "$1" in
    --apply) APPLY=1; shift ;;
    --wineprefix) PREFIX="${2:-}"; shift 2 ;;
    *) echo "usage: $0 [--wineprefix DIR] [--apply]" >&2; exit 2 ;;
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
# Refuse while this prefix is in use (read-only check; nothing is killed).
if [[ -d "$PREFIX" ]]; then
  for env_file in /proc/[0-9]*/environ; do
    if tr '\0' '\n' <"$env_file" 2>/dev/null | grep -qxF "WINEPREFIX=$PREFIX"; then
      echo "BLOCKED: a process is still using $PREFIX (pid ${env_file//[!0-9]/}). Stop MT5/Wine first." >&2; exit 4
    fi
  done
fi
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
BACKUP="${PREFIX}.wine9-backup-$stamp"
if (( ! APPLY )); then
  echo "DRY RUN (nothing changed). With --apply this will:"
  [[ -e "$PREFIX" ]] && echo "  1. mv $PREFIX -> $BACKUP (kept, never deleted)" || echo "  1. (no existing prefix)"
  echo "  2. create a fresh prefix with $WINE_BIN"
  echo "  3. verify $PREFIX/drive_c/windows/syswow64/rundll32.exe; restore the backup if missing"
  exit 0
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
echo "Running: WINEDEBUG=-all WINEPREFIX=$PREFIX xvfb-run -a $WINE_BIN wineboot -u"
PATH="$ORIG_PATH" WINEDEBUG=-all WINEPREFIX="$PREFIX" xvfb-run -a "$WINE_BIN" wineboot -u || rollback "wineboot failed"
RUNDLL="$PREFIX/drive_c/windows/syswow64/rundll32.exe"
[[ -s "$RUNDLL" ]] || rollback "syswow64/rundll32.exe still missing after wineboot"
chmod 700 -- "$PREFIX" 2>/dev/null || true
echo "PASS: $RUNDLL ($(stat -c %s "$RUNDLL") bytes). Old prefix kept at ${BACKUP:-none}."
echo "NEXT: reinstall MetaTrader into the new prefix: bash scripts/linux-host/install-mt5.sh (GUI/owner flow as before)."
