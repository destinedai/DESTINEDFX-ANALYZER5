#!/usr/bin/env bash
# Install Wine, Xvfb and the MetaTrader 5 terminal for Lightning AI Studio.
#   ./scripts/lightning/setup_wine_mt5.sh
# MT5_INSTALLER_URL: optional. Use your own installer URL instead of the
# official MetaQuotes download.
set -euo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
SUDO=""
if [ "$(id -u)" -ne 0 ]; then SUDO="sudo"; fi
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
MODE64="${WINEDEBUG:--all}"
export WINEDEBUG="$MODE64"
# Shared prefix checks (wine32_ready, wine_prefix_ready, wineboot_works).
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"

# ---- WineHQ repository must match this OS --------------------------------
# An earlier version always used dl.winehq.org/wine-builds/debian. On Ubuntu
# noble that makes every apt call fail with:
#   E: The repository 'https://dl.winehq.org/wine-builds/debian noble
#      Release' does not have a Release file.
# The URL is now picked from /etc/os-release, and the wrong file is removed.
WINEHQ_APT_LOG="$ROOT/.data/logs/winehq-apt.log"
WINEHQ_SOURCES_DIR="${WINEHQ_SOURCES_DIR:-/etc/apt/sources.list.d}"
WINEHQ_OS_RELEASE_FILE="${WINEHQ_OS_RELEASE_FILE:-/etc/os-release}"
mkdir -p "$ROOT/.data/logs"

# ubuntu or debian, from /etc/os-release. Empty when the OS is neither.
winehq_repo_family() {
  local id="" like=""
  if [ -r "$WINEHQ_OS_RELEASE_FILE" ]; then
    # shellcheck source=/dev/null
    id="$(sed -n 's/^ID=//p' "$WINEHQ_OS_RELEASE_FILE" | head -1 | tr -d '\"')"
    like="$(sed -n 's/^ID_LIKE=//p' "$WINEHQ_OS_RELEASE_FILE" | head -1 | tr -d '\"')"
  fi
  case "$id" in
    ubuntu) printf 'ubuntu\n'; return 0 ;;
    debian) printf 'debian\n'; return 0 ;;
  esac
  case " $like " in *" ubuntu "*) printf 'ubuntu\n'; return 0 ;; esac
  case " $like " in *" debian "*) printf 'debian\n'; return 0 ;; esac
  printf '\n'
}

winehq_codename() {
  local codename=""
  if [ -r "$WINEHQ_OS_RELEASE_FILE" ]; then
    codename="$(sed -n 's/^VERSION_CODENAME=//p' "$WINEHQ_OS_RELEASE_FILE" | head -1 | tr -d '\"')"
    [ -n "$codename" ] || codename="$(sed -n 's/^UBUNTU_CODENAME=//p' "$WINEHQ_OS_RELEASE_FILE" | head -1 | tr -d '\"')"
  fi
  [ -n "$codename" ] || codename="$(lsb_release -cs 2>/dev/null || true)"
  printf '%s\n' "$codename"
}

# Remove WineHQ repo files that point at the wrong OS. apt keeps failing on
# them even after a correct file is added, so they must go before apt runs.
winehq_purge_wrong_repos() {
  local family file text remove failed=0
  family="$(winehq_repo_family)"
  [ -n "$family" ] || return 0
  for file in "$WINEHQ_SOURCES_DIR"/winehq*.list "$WINEHQ_SOURCES_DIR"/winehq*.sources; do
    [ -e "$file" ] || continue
    text="$(cat "$file" 2>/dev/null || true)"
    remove=0
    # A .list file uses the old apt-key format and can fail with NO_PUBKEY.
    case "$file" in *.list) remove=1 ;; esac
    case "$text" in
      *wine-builds/ubuntu*) [ "$family" = "ubuntu" ] || remove=1 ;;
      *wine-builds/debian*) [ "$family" = "debian" ] || remove=1 ;;
    esac
    [ "$remove" = "1" ] || continue
    if $SUDO rm -f "$file" 2>/dev/null; then
      echo "Removed the old WineHQ repo file (wrong URL for $family, or legacy format): $file"
    else
      echo "ERROR: could not remove the old WineHQ repo file: $file" >&2
      echo "  apt keeps failing while it exists. Run: sudo rm -f '$file'" >&2
      echo "  Then run ./drivesh again." >&2
      failed=1
    fi
  done
  return "$failed"
}

# Print the exact repository URL and the exact apt E: line(s).
#   $1 what failed, $2 repo URL, $3 codename
winehq_apt_error() {
  local what="$1" url="$2" codec="$3" elines=""
  echo "ERROR: $what" >&2
  echo "  WineHQ repo URL: $url" >&2
  echo "  WineHQ repo file: $WINEHQ_SOURCES_DIR/winehq-$codec.sources" >&2
  elines="$(grep -E '^E:' "$WINEHQ_APT_LOG" 2>/dev/null | head -n 10 || true)"
  echo "  Exact apt error line(s):" >&2
  if [ -n "$elines" ]; then
    printf '%s\n' "$elines" | sed 's/^/    /' >&2
  else
    echo "    (apt printed no E: line)" >&2
  fi
  echo "  Full apt log: $WINEHQ_APT_LOG" >&2
}

# A wrong repo file breaks the plain apt-get update below too.
winehq_purge_wrong_repos || exit 1

# Print the repository this OS gets, then stop. Used by the tests and by the
# owner to see the exact URL without running apt.
if [ "${WINEHQ_SHOW_REPO:-0}" = "1" ]; then
  echo "OS family: $(winehq_repo_family)"
  echo "Codename: $(winehq_codename)"
  echo "WineHQ repo URL: https://dl.winehq.org/wine-builds/$(winehq_repo_family)"
  exit 0
fi

PACKAGES=(
  xvfb x11-utils xdotool imagemagick
  libgl1 libglx-mesa0 libegl1
  software-properties-common gnupg cabextract winbind
  # libgnutls30 is the TLS library Wine's HTTPS needs (installed with the
  # 32-bit part by install_mt5_deps.sh, because its package name differs
  # between Ubuntu 22.04 and 24.04). Without it the MT5 installer's own
  # download stays at 0.0 MB for the whole timeout while curl outside Wine
  # gets HTTP 200 at once.
  ca-certificates unzip p7zip-full
)
# WineHQ Staging WoW64 (proven fix for the blank MT5 window). Ubuntu wine
# drew a 312x102 blank terminal64.exe window with no title and empty logs;
# staging draws the real MetaTrader window. Installs winehq-staging from the
# WineHQ repository of THIS OS and puts its bin first in PATH for this run.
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
  local family codename url cand wn ver w32 dgot
  family="$(winehq_repo_family)"
  codename="$(winehq_codename)"
  # 1. The repository must match the OS: ubuntu -> ubuntu, debian -> debian.
  if [ -z "$family" ]; then
    echo "ERROR: this OS is neither Ubuntu nor Debian, so no WineHQ repository fits it." >&2
    echo "  /etc/os-release: $(grep -E '^(ID|VERSION_CODENAME)=' /etc/os-release 2>/dev/null | tr '\n' ' ')" >&2
    return 1
  fi
  if [ -z "$codename" ]; then
    echo "ERROR: cannot read the OS codename (VERSION_CODENAME) from /etc/os-release." >&2
    echo "  /etc/os-release: $(grep -E '^(ID|VERSION_CODENAME)=' /etc/os-release 2>/dev/null | tr '\n' ' ')" >&2
    return 1
  fi
  url="https://dl.winehq.org/wine-builds/$family"
  echo "WineHQ repository for this OS: $url ($family $codename)"
  # 2. Remove the old wrong file first, else apt keeps failing.
  winehq_purge_wrong_repos || return 1
  $SUDO mkdir -p /etc/apt/keyrings
  if [ ! -s /etc/apt/keyrings/winehq-archive.key ]; then
    if ! $SUDO wget -qO /etc/apt/keyrings/winehq-archive.key https://dl.winehq.org/wine-builds/winehq.key 2>/dev/null; then
      $SUDO curl -fsSL -o /etc/apt/keyrings/winehq-archive.key https://dl.winehq.org/wine-builds/winehq.key || {
        echo "ERROR: could not download the WineHQ key from https://dl.winehq.org/wine-builds/winehq.key" >&2
        echo "  Check the network, then run ./drivesh again." >&2
        return 1; }
    fi
  fi
  # 3. Write the repository file for this OS and codename only.
  printf 'Types: deb\nURIs: %s\nSuites: %s\nComponents: main\nArchitectures: amd64 i386\nSigned-By: /etc/apt/keyrings/winehq-archive.key\n' \
    "$url" "$codename" | $SUDO tee "$WINEHQ_SOURCES_DIR/winehq-$codename.sources" >/dev/null
  echo "Wrote $WINEHQ_SOURCES_DIR/winehq-$codename.sources"
  $SUDO dpkg --add-architecture i386 || true
  : > "$WINEHQ_APT_LOG" 2>/dev/null || WINEHQ_APT_LOG="${TMPDIR:-/tmp}/winehq-apt.log"
  # 4. apt update. On failure print the exact URL and the exact E: line.
  if ! $SUDO apt-get update -y >> "$WINEHQ_APT_LOG" 2>&1; then
    winehq_apt_error "apt-get update failed with the WineHQ repository." "$url" "$codename"
    echo "  Check that $url/dists/$codename/Release exists for this release." >&2
    return 1
  fi
  echo "Installing winehq-staging and winbind..."
  if ! DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends \
      winehq-staging winbind >> "$WINEHQ_APT_LOG" 2>&1; then
    winehq_apt_error "winehq-staging did not install from $url." "$url" "$codename"
    return 1
  fi
  if ! DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends \
      wine32:i386 >> "$WINEHQ_APT_LOG" 2>&1; then
    echo "note: wine32:i386 did not install. WineHQ staging conflicts with the Ubuntu wine32"
    echo "      package and ships its own 32-bit part; the check below proves that part exists."
  fi
  # 5. Verify the binary and the 32-bit part, or stop with a clear message.
  wn=""
  for cand in /opt/wine-staging/bin /opt/wine-staging; do
    if [ -x "$cand/wine" ]; then wn="$cand/wine"; break; fi
  done
  if [ -z "$wn" ]; then
    dgot="$(command -v wine-staging 2>/dev/null || true)"
    [ -n "$dgot" ] && wn="$dgot"
  fi
  if [ -z "$wn" ]; then
    echo "ERROR: winehq-staging is installed but no wine binary is at /opt/wine-staging/bin/wine." >&2
    echo "  apt log: $WINEHQ_APT_LOG" >&2
    return 1
  fi
  ver=""
  if ! ver="$("$wn" --version 2>&1)"; then
    echo "ERROR: $wn --version failed: $ver" >&2
    return 1
  fi
  echo "OK: $wn --version -> $ver"
  w32=""
  if [ -d /opt/wine-staging/lib/wine/i386-unix ] || [ -d /opt/wine-staging/lib/wine/i386-windows ]; then
    w32="the i386 part in /opt/wine-staging/lib/wine"
  elif dpkg -s wine-staging-i386 >/dev/null 2>&1; then
    w32="package wine-staging-i386"
  elif dpkg -s wine32:i386 >/dev/null 2>&1 || dpkg -s wine32 >/dev/null 2>&1; then
    w32="package wine32"
  fi
  if [ -z "$w32" ]; then
    echo "ERROR: wine32 (the 32-bit Wine part) is missing, so MT5 would install broken." >&2
    echo "  Fix: sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
    echo "  apt log: $WINEHQ_APT_LOG" >&2
    return 1
  fi
  echo "OK: wine32 (32-bit Wine part) present: $w32"
  STAGING_WINE="$wn"
  STAGING_WINEBOOT="$(dirname "$wn")/wineboot"
  STAGING_WINECFG="$(dirname "$wn")/winecfg"
  [ -x "$STAGING_WINEBOOT" ] || STAGING_WINEBOOT="$(command -v wineboot 2>/dev/null || echo wineboot)"
  [ -x "$STAGING_WINECFG" ] || STAGING_WINECFG="$(command -v winecfg 2>/dev/null || echo winecfg)"
  return 0
}

missing=()
for package in "${PACKAGES[@]}"; do
  dpkg -s "$package" >/dev/null 2>&1 || missing+=("$package")
done
if [ "${#missing[@]}" -gt 0 ]; then
  echo "Installing: ${missing[*]}"
  if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
    echo "DRY RUN: would install ${missing[*]}"
  else
    $SUDO dpkg --add-architecture i386 || true
    $SUDO apt-get update -y
    DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "${missing[@]}"
  fi
fi

# Wine first: WineHQ staging must be in place before any prefix is built.
if ! ensure_wine_staging; then
  echo "ERROR: WineHQ staging WoW64 is required for MT5. See above." >&2
  exit 1
fi
export WINE_BIN="$STAGING_WINE"
export WINEBOOT_BIN="$STAGING_WINEBOOT"
case "$STAGING_WINE" in
  */*) export PATH="$(dirname "$STAGING_WINE"):$PATH" ;;
esac
echo "Staging wine: $STAGING_WINE ($("$STAGING_WINE" --version 2>/dev/null || echo unknown))"
if ! command -v winetricks >/dev/null 2>&1 && [ "${LIGHTNING_DRY_RUN:-0}" != "1" ]; then
  $SUDO apt-get install -y winetricks >/dev/null 2>&1 || true
fi
if [ "${LIGHTNING_DRY_RUN:-0}" != "1" ] && ! command -v wine >/dev/null 2>&1; then
  echo "ERROR: wine is still missing after install." >&2
  exit 1
fi

mkdir -p "$ROOT/.data/downloads" "$ROOT/.data/logs" "$WINEPREFIX"

if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
  echo "DRY RUN: would create the Wine prefix and install MT5."
  exit 0
fi

# Make sure the prefix really works. A first wineboot creates it; it
# prints harmless fixme lines. Errors are NOT swallowed: a prefix that
# wineboot cannot build (missing syswow64/kernel32.dll, c0000135) must
# fail loudly here, not later as a ghost MT5 process with no window.
WINEBOOT_LOG="$ROOT/.data/logs/wineboot.log"
if wine_prefix_ready "$WINEPREFIX" && wine_prefix_is_staging "$WINEPREFIX"; then
  echo "OK: Wine prefix already works with wine-staging (syswow64/kernel32.dll present, staging marker present)."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ] && wine_prefix_ready "$WINEPREFIX" && ! wine_prefix_is_staging "$WINEPREFIX"; then
  echo "Wine prefix was built with old Ubuntu wine, not wine-staging WoW64 (MT5 blank window). Backing it up and rebuilding with staging."
  if ! repair_wine_prefix "$WINEPREFIX" "$WINEBOOT_LOG"; then
    echo "ERROR: the staging prefix could not be rebuilt automatically." >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    exit 1
  fi
  mark_wine_prefix_staging "$WINEPREFIX"
  echo "OK: Wine prefix rebuilt with wine-staging. MT5 will be installed into it now."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ]; then
  # Broken leftovers from a run without wine32: back up, rebuild, and let
  # the unattended MT5 install below run again into the fresh prefix.
  # Nothing is deleted; the old folder moves to ~/.wine.broken.<date>.
  echo "Wine prefix is broken: $(wine_prefix_problem "$WINEPREFIX")"
  echo "Backing it up and rebuilding it by itself (no click needed)."
  if ! repair_wine_prefix "$WINEPREFIX" "$WINEBOOT_LOG"; then
    echo "ERROR: the Wine prefix could not be rebuilt automatically." >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    echo "Most likely cause: wine32:i386 is missing. Install it, then run ./drive.sh again:" >&2
    echo "  sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
    exit 1
  fi
  echo "OK: Wine prefix rebuilt (syswow64/kernel32.dll present). MT5 will be installed into it now."
else
  mkdir -p "$WINEPREFIX"
  if ! WINEPREFIX="$WINEPREFIX" WINEARCH="$WINEARCH" WINEDLLOVERRIDES='mscoree,mshtml=' timeout 300 "$STAGING_WINEBOOT" -u > "$WINEBOOT_LOG" 2>&1; then
    echo "ERROR: wineboot failed. The Wine prefix cannot be built. Last log lines:" >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    echo "Most likely cause: wine32:i386 is missing. Install it, then run this again:" >&2
    echo "  sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
    exit 1
  fi
  if ! wine_prefix_ready "$WINEPREFIX"; then
    echo "ERROR: wineboot finished but the prefix is broken (syswow64/kernel32.dll missing or empty)." >&2
    echo "Fix: install wine32:i386 (see wineboot.log), then run ./drive.sh again." >&2
    exit 1
  fi
  mark_wine_prefix_staging "$WINEPREFIX"
  echo "OK: Wine prefix built with wine-staging (syswow64/kernel32.dll present)."
fi

# MT5 itself: the official Deriv-branded terminal from deriv.com.
# The generic MetaQuotes terminal ships config/servers.dat with only
# "Copyright MetaQuotes", so MT5 ignores /server:Deriv-Demo and never logs
# in. The branded build ships the Deriv server list.
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"
if ! "$ROOT/scripts/lightning/setup_deriv_mt5.sh"; then
  echo "ERROR: the Deriv MT5 terminal did not install. See .data/logs/deriv-mt5-install.log" >&2
  exit 1
fi
echo "MT5 ready: $(mt5_terminal_dir || echo 'not found')"
exit 0
