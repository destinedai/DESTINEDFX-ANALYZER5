#!/usr/bin/env bash
# Compatibility launcher for the old "one command" login fix.
#
# The login/UI fix is already in the lightning-drive branch. This script no
# longer downloads or applies an external patch: an old patch can overwrite
# newer files and is not safe to run on this checkout.
#
#   cd ~/DESTINEDFX-ANALYZER5 && bash fixes/apply.sh --broker FBS --mode DEMO
#
# It validates the shell scripts, then starts the Bridge + MT5 through drive.sh.
set -euo pipefail

HERE="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
cd "$ROOT"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"

for f in drive.sh drivesh start_bridge_lightning.sh on_studio_start.sh scripts/lightning/*.sh; do
  [ -f "$f" ] || continue
  bash -n "$f" || { echo "ERROR: $f has a syntax problem. Nothing was started."; exit 1; }
done
chmod +x drive.sh drivesh start_bridge_lightning.sh on_studio_start.sh scripts/lightning/*.sh 2>/dev/null || true

BROKER="${BROKER:-DERIV}"
MODE="${MODE:-DEMO}"
_prev=""
for _arg in "$@"; do
  case "$_prev" in
    --broker) BROKER="$_arg" ;;
    --mode) MODE="$_arg" ;;
  esac
  case "$_arg" in
    --broker=*) BROKER="${_arg#--broker=}" ;;
    --mode=*) MODE="${_arg#--mode=}" ;;
  esac
  _prev="$_arg"
done
unset _prev _arg
export BROKER MODE

echo "The fix is already in this checkout; no external patch was downloaded."
echo "Starting Bridge + MT5 with drive.sh ..."
exec ./drive.sh --broker "$BROKER" --mode "$MODE" "$@"
