#!/usr/bin/env bash
# One command: reinstall MetaTrader 5 into the (repaired) prefix, then build MetaEditor-verified EAs.
#   1/4 preflight   explicit Wine (staging), not 9.x, syswow64/rundll32.exe present in the prefix
#   2/4 install     install-mt5.sh --headless with the pinned hashes (official MetaQuotes setup)
#   3/4 finalize    finalize-mt5-install.sh: terminal+MetaEditor check, compiles DestinedFXTraderEA.mq5
#                   AND AnalyzerMarketFeedEA.mq5 (0 errors required), installs the Analyzer EA
#   4/4 prove       re-check the files on disk; prints sizes/hashes. No PASS unless all exist.
# Never runs wine-guard --fix, never deletes anything, never logs in to a broker or trades.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
# shellcheck source=wine-bin.sh
source "$SCRIPT_DIR/wine-bin.sh"
PREFIX="${WINEPREFIX:-$HOME/.mt5}"
STATE="${DESTINEDFX_CODESPACES_STATE_DIR:-$HOME/.local/share/destinedfx-codespaces}"
step() { printf '\n=== STEP %s ===\n' "$1"; }
die() { printf 'FAIL: %s\n' "$2" >&2; exit "$1"; }

step '1/4 preflight'
# shellcheck disable=SC1091
source "$ROOT/deploy/codespaces/installer-pins.env"
: "${MT5_LINUX_SCRIPT_SHA256:?pins missing MT5_LINUX_SCRIPT_SHA256}" "${MT5_SETUP_SHA256:?pins missing MT5_SETUP_SHA256}"
resolve_wine_bin >/dev/null || die 3 'no Wine binary (WINE_BIN, /opt/wine-staging/bin/wine, PATH).'
version="$("$WINE_BIN" --version 2>/dev/null | head -n 1 || true)"
echo "Wine binary: $WINE_BIN ($version)"
echo "Prefix     : $PREFIX"
case "$version" in wine-9.*) die 3 "Ubuntu Wine 9.x selected; set WINE_BIN=/opt/wine-staging/bin/wine." ;; esac
RUNDLL="$PREFIX/drive_c/windows/syswow64/rundll32.exe"
[[ -s "$RUNDLL" ]] || die 3 "no syswow64/rundll32.exe in $PREFIX. Run: bash scripts/linux-host/repair-mt5-prefix.sh --apply --force"
echo "PASS: WoW64 present ($(stat -c %s "$RUNDLL") bytes)"
# match the process NAME (Wine names a process after its exe), not any command line that merely mentions it
running="$(pgrep -u "$(id -u)" -ia 'terminal64|metaeditor' || true)"
[[ -z "$running" ]] || die 3 "MT5/MetaEditor is running (not killed, to protect trading): $running"
check_free_space "$PREFIX" || die 3 'not enough free disk. Free space (owner decision, list above), then rerun.'
# A leftover wineserver from an earlier step (its Xvfb already gone) can make wineboot hang: clear THIS prefix only.
wine_stop_prefix "$PREFIX"
echo "Prefix Wine stopped (clean start)."

step '2/4 install MetaTrader (headless, pinned)'
"$SCRIPT_DIR/install-mt5.sh" --headless --wineprefix "$PREFIX" \
  --expected-sha256 "$MT5_LINUX_SCRIPT_SHA256" --expected-setup-sha256 "$MT5_SETUP_SHA256" \
  || die 4 'install-mt5.sh failed (see output above). Nothing was finalized. Fallback: bash deploy/codespaces/gui.sh'

step '3/4 finalize: MetaEditor + compile both EAs'
DESTINEDFX_MT5_GUI_WINEPREFIX="$PREFIX" "$SCRIPT_DIR/finalize-mt5-install.sh" headless \
  || die 5 'finalize failed: terminal/MetaEditor/EA compile NOT verified (compiler summary above).'

step '4/4 prove on disk'
MT5DIR="$PREFIX/drive_c/Program Files/MetaTrader 5"
check() { [[ -s "$1" ]] || die 6 "missing after finalize: $1"; printf 'OK  %s  %s bytes  sha256=%s\n' "${1#"$MT5DIR"/}" "$(stat -c %s "$1")" "$(sha256sum "$1" | cut -c1-16)…"; }
check "$MT5DIR/terminal64.exe"
editor=""; for e in metaeditor64.exe MetaEditor64.exe MetaEditor.exe; do [[ -s "$MT5DIR/$e" ]] && { editor="$MT5DIR/$e"; break; }; done
[[ -n "$editor" ]] || die 6 'MetaEditor binary missing after finalize'
check "$editor"
check "$MT5DIR/MQL5/Experts/AnalyzerMarketFeedEA.mq5"
check "$MT5DIR/MQL5/Experts/AnalyzerMarketFeedEA.ex5"
check "$STATE/installer-verified"
echo
echo 'PASS: MetaTrader installed; MetaEditor compiled DestinedFXTraderEA.mq5 and AnalyzerMarketFeedEA.mq5 with 0 errors.'
echo 'NOT PROVEN: terminal launch, broker login, EA attached to a chart, EA heartbeat. DO NOT GO LIVE.'
