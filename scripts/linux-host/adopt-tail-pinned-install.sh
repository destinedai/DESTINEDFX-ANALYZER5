#!/usr/bin/env bash
# Finalizer step 1: prove the installed MetaQuotes binaries are genuine, then record an HONEST adoption.
#
# It does not claim a successful installer exit. It reads the real exit code from the last installer run in
# runtime/installer-gui.log, requires the pinned 112-byte tail on all three binaries, verifies a stripped
# COPY of each with osslsigncode (MetaQuotes Ltd), and only then records installer-adopted.json.
# It never changes or deletes the originals and never writes installer-verified (finalize-mt5-install.sh does).
#
# Dry-run by default. --apply writes the adoption record.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE="${DESTINEDFX_CODESPACES_STATE_DIR:-$HOME/.local/share/destinedfx-codespaces}"
PREFIX="${DESTINEDFX_MT5_GUI_WINEPREFIX:-${WINEPREFIX:-$HOME/.mt5}}"
MT5="$PREFIX/drive_c/Program Files/MetaTrader 5"
LOG="${DESTINEDFX_INSTALLER_LOG:-$STATE/runtime/installer-gui.log}"
PROVENANCE="$STATE/mt5-installer-provenance.env"
ADOPTED="$STATE/installer-adopted.json"
APPLY=0
for arg in "$@"; do
  case "$arg" in
    --apply) APPLY=1 ;;
    -h|--help) sed -n '2,9p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) printf 'FAIL: unknown argument %s\n' "$arg" >&2; exit 2 ;;
  esac
done
fail(){ printf 'FAIL: %s\n' "$1" >&2; exit 1; }

[[ -d "$MT5" ]] || fail "MetaTrader folder is missing: $MT5"
[[ -s "$PROVENANCE" ]] || fail 'verified installer provenance is missing; do not record anything.'
[[ -s "$LOG" ]] || fail "installer log is missing: $LOG"

# The real exit code of the LAST installer run. No line -> nothing to adopt.
start="$(grep -n 'Authenticode signer' "$LOG" | tail -n 1 | cut -d: -f1)"
RUN="$(tail -n +"${start:-1}" "$LOG")"
exit_code="$(printf '%s\n' "$RUN" | sed -n 's/^INFO: setup ended: pid [0-9]* status \([0-9][0-9]*\) at .*$/\1/p' | tail -n 1)"
[[ -n "$exit_code" ]] || fail 'the installer log has no "INFO: setup ended ... status" line for the last run.'
[[ "$exit_code" != 0 ]] || fail 'the installer exited 0: use installer_completion.py record, not adoption.'
printf 'installer run ended with the REAL exit status %s (recorded as such; not a success claim)\n' "$exit_code"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
chmod 700 "$tmp"
for name in terminal64.exe MetaEditor64.exe metatester64.exe; do
  [[ -f "$MT5/$name" && ! -L "$MT5/$name" ]] || fail "$MT5/$name is missing or a symlink."
  python3 -I "$ROOT/scripts/linux-host/strip_mt5_tail.py" \
    --input "$MT5/$name" --output "$tmp/$name" >"$tmp/$name.log" 2>&1 || {
      cat "$tmp/$name.log" >&2
      fail "$name could not be proved: the pinned tail is absent or the stripped copy did not verify."
    }
  printf 'PASS: %s carries the pinned tail and its stripped copy verifies with osslsigncode\n' "$name"
done

if (( APPLY == 0 )); then
  printf 'DRY RUN: all three binaries prove genuine. Re-run with --apply to write %s\n' "$ADOPTED"
  exit 0
fi

[[ ! -e "$ADOPTED" ]] || fail "$ADOPTED already exists; remove it yourself only after reading it."
python3 -I - "$ROOT" "$ADOPTED" "$PROVENANCE" "$MT5" "$exit_code" <<'PY'
import importlib.util, sys
from pathlib import Path

root, manifest, provenance, mt5, exit_code = sys.argv[1:6]
spec = importlib.util.spec_from_file_location(
    "installer_completion", Path(root) / "scripts/linux-host/installer_completion.py"
)
mod = importlib.util.module_from_spec(spec)
assert spec.loader
spec.loader.exec_module(mod)
files = {
    "terminal": Path(mt5) / "terminal64.exe",
    "metaeditor": Path(mt5) / "MetaEditor64.exe",
    "metatester": Path(mt5) / "metatester64.exe",
}
value = mod.record_adoption(
    Path(manifest), Path(provenance), files, int(exit_code),
    {"terminal": "verified", "metaeditor": "verified", "metatester": "verified"},
)
for name, entry in sorted(value["files"].items()):
    print(f"{name}: stripped sha256 {entry['stripped_sha256']}")
print(f"PASS: adoption recorded at {manifest} with real installer exit {value['installer_exit_code']}")
PY
