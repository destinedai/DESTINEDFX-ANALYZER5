#!/usr/bin/env bash
# DestinedFX Lightning login fix - one command.
#
#   cd ~/DESTINEDFX-ANALYZER5 && git pull origin lightning-drive && bash fixes/apply.sh
#
# It downloads the fix patch, proves the file is the exact one (size + sha256),
# applies it to this checkout, checks every shell file, then starts everything
# with ./drive.sh. Safe to run twice: an applied patch is detected and skipped.
# Nothing is deleted and no key or token file is touched.
set -uo pipefail

HERE="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
cd "$ROOT" || { echo "ERROR: cannot enter $ROOT"; exit 1; }

PATCH_URL="https://filebin.net/dfxfix24147e2/dfx-login-ui-fix.patch"
PATCH_SHA="5e56f0655b6b93c45ac13f3c3afadb49370e782b5bb1eb698ea98c3eff7d0c7a"
PATCH_SIZE=54816
TMP_PATCH="${TMPDIR:-/tmp}/dfx-login-ui-fix.patch"

sha_of() { sha256sum "$1" 2>/dev/null | cut -d' ' -f1; }

fix_already_present() {
  [ -f app/src/debug/java/com/example/ui/DestinedFXPreview.kt ] &&
    [ ! -f app/src/main/java/com/example/ui/DestinedFXPreview.kt ] &&
    grep -q 'kill_broker_terminal' scripts/lightning/mt5_login.sh 2>/dev/null &&
    ! grep -q '202933884' scripts/lightning/common.sh 2>/dev/null
}

if fix_already_present; then
  echo "The fix is already applied in this checkout. Skipping the patch download."
elif [ -f "$TMP_PATCH" ] && [ "$(sha_of "$TMP_PATCH")" = "$PATCH_SHA" ]; then
  echo "Using the verified patch already in $TMP_PATCH"
else
  echo "Downloading the fix patch ..."
  rm -f "$TMP_PATCH.part"
  if ! curl -fsSL -m 120 -H "User-Agent: curl/8" "$PATCH_URL" -o "$TMP_PATCH.part"; then
    echo "ERROR: the download failed. Check the internet in the Studio, then run this again."
    echo "Other way: download dfx-login-ui-fix.patch from the chat panel to /tmp, then run bash fixes/apply.sh"
    exit 1
  fi
  got_size="$(stat -c%s "$TMP_PATCH.part" 2>/dev/null || echo 0)"
  if [ "$got_size" != "$PATCH_SIZE" ] || [ "$(sha_of "$TMP_PATCH.part")" != "$PATCH_SHA" ]; then
    echo "ERROR: the downloaded file is not the right patch (size $got_size, want $PATCH_SIZE)."
    echo "Nothing was changed. Run this again, or use the patch file from the chat panel."
    rm -f "$TMP_PATCH.part"
    exit 1
  fi
  mv -f "$TMP_PATCH.part" "$TMP_PATCH"
  echo "Downloaded and verified: $TMP_PATCH"
fi

if ! fix_already_present; then
  if git apply --check --3way "$TMP_PATCH" >/dev/null 2>&1; then
    git apply --3way "$TMP_PATCH" || { echo "ERROR: the patch did not apply. Nothing else was changed."; exit 1; }
    echo "FIX APPLIED to $ROOT"
  elif git apply --check --reverse "$TMP_PATCH" >/dev/null 2>&1; then
    echo "The fix is already applied here. Nothing to do."
  else
    echo "ERROR: this checkout has other edits on the same lines, so the patch does not fit."
    echo "Nothing was changed. Send this line back so the patch can be rebuilt for this checkout:"
    git log --oneline -1
    exit 1
  fi
fi

for f in drive.sh drivesh start_bridge_lightning.sh on_studio_start.sh scripts/lightning/*.sh; do
  [ -f "$f" ] || continue
  bash -n "$f" || { echo "ERROR: $f has a syntax problem. Nothing was started."; exit 1; }
done
chmod +x drive.sh drivesh start_bridge_lightning.sh on_studio_start.sh scripts/lightning/*.sh 2>/dev/null || true
echo "Scripts check: OK. Starting everything now."
./drive.sh "$@"
_rc=$?
if [ "$_rc" -ne 0 ]; then
  echo "FAILED BECAUSE drive.sh exited $_rc - log: $ROOT/.data/logs/lightning-run.log"
fi
exit "$_rc"
