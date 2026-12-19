#!/usr/bin/env bash
# Read-only: show every MT5 config file that can hold the WebRequest allowlist.
set -uo pipefail

WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
TERMINAL_DIR="${TERMINAL_DIR:-$WINEPREFIX/drive_c/Program Files/Deriv MT5}"

echo "WINEPREFIX=$WINEPREFIX"
echo "TERMINAL_DIR=$TERMINAL_DIR"

echo
echo "== MT5 process =="
pgrep -af 'terminal64\.exe' || echo "(none)"

echo
echo "== config folders =="
for d in \
  "$TERMINAL_DIR/Config" "$TERMINAL_DIR/config" \
  "$WINEPREFIX/drive_c/Program/Config" "$WINEPREFIX/drive_c/Program/config"; do
  if [ -d "$d" ]; then ls -ld "$d"; else echo "missing: $d"; fi
done

echo
echo "== WebRequest sections =="
find "$WINEPREFIX/drive_c" -type f \
  \( -name common.ini -o -name experts.ini -o -name terminal.ini \) 2>/dev/null \
  | sort | while IFS= read -r f; do
    echo "--- $f"
    ls -l "$f"
    # MT5 may write UTF-16; drop NULs before grep.
    tr -d '\000' < "$f" 2>/dev/null \
      | grep -a -A8 -i '\[WebRequest\]' \
      | grep -av -i 'password\|certpassword' \
      || echo "(no [WebRequest] section)"
  done

echo
echo "== files that mention the allowlist =="
grep -RIl --binary-files=text -E 'AllowWebRequest|127\.0\.0\.1:8000|localhost:8000' \
  "$TERMINAL_DIR" 2>/dev/null | head -50 || echo "(none)"

echo
echo "== latest EA claim lines =="
for f in "$TERMINAL_DIR"/MQL5/Logs/*.log "$TERMINAL_DIR"/MQL5/logs/*.log \
         "$TERMINAL_DIR"/logs/*.log "$TERMINAL_DIR"/Logs/*.log; do
  [ -f "$f" ] || continue
  tr -d '\000' < "$f" 2>/dev/null \
    | grep -aE 'DestinedFXTraderEA (OnInit|claim failed|CLAIMED|HEARTBEAT OK)' \
    | tail -5
done
