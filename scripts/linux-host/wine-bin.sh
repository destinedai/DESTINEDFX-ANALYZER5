#!/usr/bin/env bash
# Source me. Makes the Wine binary EXPLICIT so start.sh, the MT5 installer, wine-guard and the
# slot worker all use the same install. Order: $WINE_BIN if executable, the pinned Wine Staging
# (/opt/wine-staging/bin/wine, set by .devcontainer/Dockerfile), then `wine` from PATH.
# Ubuntu wine 9.0 has no 32-bit support without wine32:i386, so a PATH-only lookup can silently
# pick it. Read-only: never installs, purges or deletes anything.
resolve_wine_bin() {
  local candidate="${WINE_BIN:-}"
  if [[ -z "$candidate" || ! -x "$candidate" ]]; then
    if [[ -x /opt/wine-staging/bin/wine ]]; then
      candidate=/opt/wine-staging/bin/wine
    else
      candidate="$(command -v wine 2>/dev/null || true)"
    fi
  fi
  [[ -n "$candidate" && -x "$candidate" ]] || return 1
  WINE_BIN="$candidate"
  export WINE_BIN
  # Sibling tools (wineboot, winepath, wineserver) must come from the same install.
  PATH="$(dirname "$candidate"):$PATH"
  export PATH
  printf '%s' "$candidate"
}
