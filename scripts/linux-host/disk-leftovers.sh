#!/usr/bin/env bash
# READ-ONLY. For each Wine leftover in $HOME: size, age, and whether it holds anything worth keeping
# (an MT5 install: terminal64.exe / MQL5 / config / profiles). Prints suggested `rm -rf` lines but runs NONE.
# Never touches ~/.mt5 (current), ~/.wine, or ~/.local/share/destinedfx-codespaces.
set -uo pipefail
H="${HOME_OVERRIDE:-$HOME}"
echo "Free space:"; df -h "$H" | tail -n 1
echo
keep=0
for d in "$H"/.mt5.new-failed-* "$H"/.mt5-probe "$H"/.mt5-wine11-test "$H"/.mt5.wine9-backup-* "$H"/wineboot-debug-*; do
  [[ -d "$d" && ! -L "$d" ]] || continue
  mt="$d/drive_c/Program Files/MetaTrader 5"
  why=()
  [[ -f "$mt/terminal64.exe" ]] && why+=("has terminal64.exe")
  [[ -d "$mt/MQL5" ]] && why+=("has MQL5 folder")
  [[ -d "$mt/config" ]] && why+=("has MT5 config")
  [[ -d "$d/drive_c/users" ]] && ls "$d"/drive_c/users/*/AppData/Roaming/MetaQuotes >/dev/null 2>&1 && why+=("has MetaQuotes user data")
  printf '%-48s %6s  modified %s  ' "$d" "$(du -sh "$d" 2>/dev/null | cut -f1)" "$(date -r "$d" '+%F %H:%M')"
  if ((${#why[@]})); then echo "KEEP: ${why[*]}"; keep=1
  else echo "no MT5 install inside"; SUG+=("rm -rf -- '$d'"); fi
done
echo
echo "Setup logs (the only part of ~/.local/share/destinedfx-codespaces that is safe to trim):"
du -sh "$H"/.local/share/destinedfx-codespaces/mt5-setup-*.log 2>/dev/null
echo "Everything else in that folder (venv, installer-verified, prefix info), sizes:"
du -sh "$H"/.local/share/destinedfx-codespaces/* 2>/dev/null | sort -h | tail -n 6
echo
if ((${#SUG[@]})); then echo "Suggested (NOT run). Review, then copy one line at a time:"; printf '  %s\n' "${SUG[@]}"; else echo "Nothing suggested."; fi
((keep)) && echo "KEEP lines above hold an MT5 install or data: not suggested for removal."
