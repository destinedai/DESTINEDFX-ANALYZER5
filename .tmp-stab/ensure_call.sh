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