# WineHQ Staging WoW64 (proven fix for the blank MT5 window). Ubuntu wine
# drew a 312x102 blank terminal64.exe window with no title and empty logs;
# staging draws the real MetaTrader window. Installs winehq-staging from
# WineHQ and puts its bin first in PATH for this run.
STAGING_WINE=""
STAGING_WINEBOOT=""
STAGING_WINECFG=""
ensure_wine_staging() {
  if [ -n "${WINE_STAGING_BIN:-}" ] && [ -x "$WINE_STAGING_BIN/wine" ]; then
    STAGING_WINE="$WINE_STAGING_BIN/wine"; STAGING_WINEBOOT="$WINE_STAGING_BIN/wineboot"; STAGING_WINECFG="$WINE_STAGING_BIN/winecfg"
    return 0
  fi
  for cand in /opt/wine-staging/bin /opt/wine-staging; do
    if [ -x "$cand/wine" ]; then
      STAGING_WINE="$cand/wine"; STAGING_WINEBOOT="$cand/wineboot"; STAGING_WINECFG="$cand/winecfg"
      return 0
    fi
  done
  if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
    echo "DRY RUN: would add the WineHQ apt repository and install winehq-staging (WoW64)."
    STAGING_WINE="wine"; STAGING_WINEBOOT="wineboot"; STAGING_WINECFG="winecfg"
    return 0
  fi
  echo "Installing WineHQ Wine Staging (WoW64) from WineHQ..."
  $SUDO mkdir -p /etc/apt/keyrings
  if [ ! -s /etc/apt/keyrings/winehq-archive.key ]; then
    $SUDO wget -qO /etc/apt/keyrings/winehq-archive.key https://dl.winehq.org/wine-builds/winehq.key || {
      echo "ERROR: could not download the WineHQ key. Check the network, then run ./drive.sh again." >&2; return 1; }
  fi
  . /etc/os-release 2>/dev/null || true
  local codename="${VERSION_CODENAME:-$(lsb_release -cs 2>/dev/null || echo bookworm)}"
  if ! $SUDO wget -qNP /etc/apt/sources.list.d/ "https://dl.winehq.org/wine-builds/debian/dists/$codename/winehq-$codename.sources" 2>/dev/null; then
    printf 'Types: deb\nURIs: https://dl.winehq.org/wine-builds/debian\nSuites: %s\nComponents: main\nArchitectures: amd64 i386\nSigned-By: /etc/apt/keyrings/winehq-archive.key\n' "$codename" | $SUDO tee "/etc/apt/sources.list.d/winehq-$codename.sources" >/dev/null
  fi
  $SUDO dpkg --add-architecture i386 || true
  $SUDO apt-get update -y || { echo "ERROR: apt-get update failed for WineHQ staging." >&2; return 1; }
  DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends winehq-staging || {
    echo "ERROR: winehq-staging did not install. See the apt output above." >&2; return 1; }
  for cand in /opt/wine-staging/bin /opt/wine-staging; do
    if [ -x "$cand/wine" ]; then
      STAGING_WINE="$cand/wine"; STAGING_WINEBOOT="$cand/wineboot"; STAGING_WINECFG="$cand/winecfg"
      return 0
    fi
  done
  local wgot=""
  wgot="$(command -v wine-staging 2>/dev/null || true)"
  if [ -n "$wgot" ] && [ -x "$wgot" ]; then
    local dgot=""; dgot="$(dirname "$wgot")"
    STAGING_WINE="$wgot"; STAGING_WINEBOOT="$dgot/wineboot"; STAGING_WINECFG="$dgot/winecfg"
    return 0
  fi
  echo "ERROR: wine-staging installed but no wine binary was found under /opt/wine-staging." >&2
  return 1
}
