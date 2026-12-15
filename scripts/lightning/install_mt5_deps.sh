#!/usr/bin/env bash
# Install every system package MT5 under Wine needs, once, by itself.
#   ./scripts/lightning/install_mt5_deps.sh
#
# Why this exists (proven Studio failure):
#   Wine's HTTPS needs the 32-BIT GnuTLS. Without it the MT5 installer's own
#   download never starts and shows 0.0 MB for the full timeout, while curl
#   outside Wine gets HTTP 200 at once. The installer needs unzip or 7z only
#   for a .zip fallback, but a missing one must not stop a run at that step.
#
# It never stops the run: a package that will not install is reported with
# its name, and the install continues with what is there.
set -uo pipefail
cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
LOG="$ROOT/.data/logs/mt5-deps.log"
MARK="$ROOT/.data/mt5-deps.ok"
mkdir -p "$ROOT/.data/logs" "$ROOT/.data"
SUDO=""
if [ "$(id -u)" -ne 0 ]; then SUDO="sudo"; fi

say() { printf '%s\n' "$*"; printf '%s %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$*" >> "$LOG"; }

# Each entry is "label|dpkg package". A label is what the log prints.
PACKAGES=(
  "32-bit GnuTLS for Wine HTTPS|libgnutls30t64:i386"
  "64-bit GnuTLS|libgnutls30t64"
  "CA certificates|ca-certificates"
  "unzip for a .zip package|unzip"
  "7z for a .7z package|p7zip-full"
  "cabextract for vendor cabs|cabextract"
  "innoextract for the broker server list|innoextract"
  "winbind for name lookup in Wine|winbind"
  "xvfb for a headless display|xvfb"
  "x11-utils (xdpyinfo)|x11-utils"
  "xdotool to press the installer keys|xdotool"
)

# The 32-bit GnuTLS can also be present from a WineHQ package, not from apt.
wine_gnutls_i386_lib_present() {
  ls /usr/lib/i386-linux-gnu/libgnutls.so.30* >/dev/null 2>&1
}

installed() {
  local pkg="$1"
  dpkg -s "$pkg" >/dev/null 2>&1 && return 0
  # Ubuntu 24.04 renamed several packages to *t64.
  case "$pkg" in
    *t64) dpkg -s "${pkg%t64}" >/dev/null 2>&1 && return 0 ;;
    *) dpkg -s "${pkg}t64" >/dev/null 2>&1 && return 0 ;;
  esac
  return 1
}

if [ "${LIGHTNING_DRY_RUN:-0}" = "1" ]; then
  for entry in "${PACKAGES[@]}"; do
    say "DRY RUN: would check and install ${entry#*|} (${entry%%|*})"
  done
  exit 0
fi

if [ -s "$MARK" ]; then
  say "Dependency check already passed: $(cat "$MARK" 2>/dev/null). Nothing to install."
  exit 0
fi

need=()
for entry in "${PACKAGES[@]}"; do
  label="${entry%%|*}"; pkg="${entry#*|}"
  if installed "$pkg" || { [ "${pkg%:i386}" != "$pkg" ] && wine_gnutls_i386_lib_present; }; then
    say "ok: $label ($pkg)"
  else
    say "MISSING: $label ($pkg)"
    need+=("$pkg")
  fi
done
unset label pkg

if [ "${#need[@]}" -eq 0 ]; then
  date -u '+%Y-%m-%dT%H:%M:%SZ' > "$MARK" 2>/dev/null || true
  say "All MT5 system packages are present."
  exit 0
fi

say "Installing ${#need[@]} missing package(s): ${need[*]}"
case " ${need[*]} " in
  *":i386"*)
    if ! dpkg --print-foreign-architectures 2>/dev/null | grep -qx i386; then
      say "Adding the i386 architecture (Wine needs the 32-bit part)."
      $SUDO dpkg --add-architecture i386 >> "$LOG" 2>&1 || true
    fi
    ;;
esac
if ! timeout 300 $SUDO apt-get update -y >> "$LOG" 2>&1; then
  say "note: apt-get update did not finish cleanly; the install below still runs."
  grep -E '^E:' "$LOG" 2>/dev/null | tail -n 5 | sed 's/^/    /'
fi
failed=()
for pkg in "${need[@]}"; do
  if timeout 300 env DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "$pkg" >> "$LOG" 2>&1; then
    say "ok: installed $pkg"
  else
    say "note: $pkg did not install. The run continues without it."
    failed+=("$pkg")
  fi
done

if [ "${#failed[@]}" -eq 0 ]; then
  date -u '+%Y-%m-%dT%H:%M:%SZ' > "$MARK" 2>/dev/null || true
fi
say "Dependency check done. Missing after install: ${#failed[@]} (${failed[*]:-none}). Log: $LOG"
exit 0
