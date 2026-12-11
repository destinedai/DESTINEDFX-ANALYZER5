verify_mt5_window() {
  local disp="${1:-:1}" wid="" title="" files="" logf="$ROOT/.data/logs/mt5.log"
  if command -v xdpyinfo >/dev/null 2>&1 && ! xdpyinfo -display "$disp" >/dev/null 2>&1; then disp=":9"; fi
  if command -v xdotool >/dev/null 2>&1; then
    wid="$(DISPLAY="$disp" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
  fi
  if [ -z "$wid" ] && command -v xwininfo >/dev/null 2>&1; then
    wid="$(DISPLAY="$disp" xwininfo -root -tree 2>/dev/null | grep -i 'terminal64' | head -1 | awk '{print $1}' || true)"
  fi
  if [ -n "$wid" ] && command -v xprop >/dev/null 2>&1; then
    title="$(DISPLAY="$disp" xprop -id "$wid" WM_NAME 2>/dev/null || true)"
  fi
  echo "verify: window=$wid title=[$title] display=$disp"
  if [ -n "$wid" ] && command -v xwd >/dev/null 2>&1; then
    DISPLAY="$disp" xwd -silent -id "$wid" -out "$ROOT/.data/logs/mt5-window.xwd" 2>/dev/null || true
    files="$ROOT/.data/logs/mt5-window.xwd"
  elif [ -n "$wid" ] && command -v import >/dev/null 2>&1; then
    DISPLAY="$disp" import -window "$wid" "$ROOT/.data/logs/mt5-window.png" 2>/dev/null || true
    files="$ROOT/.data/logs/mt5-window.png"
  fi
  if [ -n "$files" ] && [ -s "$files" ]; then
    echo "verify: window capture saved: $files ($(stat -c%s "$files" 2>/dev/null || echo 0) bytes)"
  fi
  if [ -s "$logf" ]; then
    echo "verify: mt5.log non-empty ($(stat -c%s "$logf" 2>/dev/null || echo 0) bytes)"
  else
    echo "verify: WARNING mt5.log is empty ($logf)" >&2
  fi
}

