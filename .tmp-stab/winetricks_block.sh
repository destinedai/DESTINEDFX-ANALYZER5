
# Windows 10 mode (proven setting for MT5 on staging).
if [ -n "$STAGING_WINECFG" ] && [ -x "$STAGING_WINECFG" ]; then
  WINEPREFIX="$WINEPREFIX" timeout 60 "$STAGING_WINECFG" /appdefaults terminal64.exe /win10 >/dev/null 2>&1 || true
  WINEPREFIX="$WINEPREFIX" timeout 60 "$STAGING_WINECFG" /win10 >/dev/null 2>&1 || true
fi

# Components MT5 needs to draw its screen: fonts, DirectX compiler and
# the 2019 Visual C++ runtime. A failure warns; setup says so at the end.
if command -v winetricks >/dev/null 2>&1; then
  echo "Installing MT5 components with winetricks: corefonts d3dcompiler_47 vcrun2019"
  if ! WINEPREFIX="$WINEPREFIX" WINEARCH="$WINEARCH" winetricks -q corefonts d3dcompiler_47 vcrun2019 > "$ROOT/.data/logs/winetricks.log" 2>&1; then
    echo "WARNING: winetricks components did not fully install. See $ROOT/.data/logs/winetricks.log" >&2
  else
    echo "OK: winetricks components installed (corefonts d3dcompiler_47 vcrun2019)."
  fi
else
  echo "WARNING: winetricks is missing, so corefonts/d3dcompiler_47/vcrun2019 were not installed." >&2
fi