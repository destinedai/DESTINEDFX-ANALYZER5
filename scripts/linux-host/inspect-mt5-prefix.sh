#!/usr/bin/env bash
# READ-ONLY look at an existing MT5 Wine prefix. Does NOT start Wine or the terminal (a terminal with a
# saved broker login could connect on start), does NOT print config/account contents, changes nothing.
# Usage: inspect-mt5-prefix.sh PREFIX [PREFIX...]
set -uo pipefail
[[ $# -ge 1 ]] || { echo "usage: $0 PREFIX [PREFIX...]" >&2; exit 2; }
for P in "$@"; do
  echo "=================== $P"
  [[ -d "$P" ]] || { echo "not a directory"; continue; }
  M="$P/drive_c/Program Files/MetaTrader 5"
  echo "prefix last changed : $(date -r "$P" '+%F %H:%M')   size: $(du -sh "$P" 2>/dev/null | cut -f1)"
  echo "arch (system.reg)   : $(sed -nE 's/^#arch=(win32|win64)$/\1/p' "$P/system.reg" 2>/dev/null | head -n1)"
  echo "wine version string : $(grep -aoE 'wine-[0-9]+\.[0-9]+[0-9A-Za-z.~-]*' "$P/drive_c/windows/system32/ntdll.dll" 2>/dev/null | head -n1)"
  [[ -s "$P/drive_c/windows/syswow64/rundll32.exe" ]] && echo "syswow64/rundll32   : present" || echo "syswow64/rundll32   : MISSING"
  for f in terminal64.exe metaeditor64.exe MetaEditor64.exe; do
    if [[ -f "$M/$f" ]]; then
      printf '%-20s: %s bytes, modified %s, sha256 %s\n' "$f" "$(stat -c %s "$M/$f")" "$(date -r "$M/$f" '+%F %H:%M')" "$(sha256sum "$M/$f" | cut -c1-16)…"
      if command -v osslsigncode >/dev/null; then
        osslsigncode verify -in "$M/$f" 2>&1 | grep -iE 'Subject:.*MetaQuotes|verification|Signature' | head -n 2 | sed 's/^/                      /'
      fi
    fi
  done
  [[ -f "$M/terminal64.exe" ]] || echo "terminal64.exe      : MISSING"
  echo "Experts (names)     : $(ls "$M/MQL5/Experts" 2>/dev/null | tr '\n' ' ')"
  echo "AnalyzerMarketFeedEA: $(ls "$M/MQL5/Experts"/AnalyzerMarketFeedEA.* 2>/dev/null | xargs -r -n1 basename | tr '\n' ' ')"
  echo "config files (names only, contents NOT read):"
  ls "$M/config" 2>/dev/null | head -n 12 | sed 's/^/    /'
  ls -d "$P"/drive_c/users/*/AppData/Roaming/MetaQuotes/Terminal/* 2>/dev/null | head -n 3 | sed 's/^/    terminal data dir: /'
  echo "logs: $(ls -t "$M/logs" 2>/dev/null | head -n 2 | tr '\n' ' ')"
  [[ -e "$M/config/accounts.dat" || -e "$M/config/common.ini" ]] && echo "NOTE: has MT5 account/config files; it may hold a saved broker login. Do NOT launch it without the owner's decision."
done
echo
echo "This does not prove the terminal works: it was not started."
