#!/usr/bin/env bash
# Write the MT5 startup config and the EA preset for one broker/mode.
# The caller sets MT5_CONFIG_PASSWORD and MT5_CONFIG_CERT_PASSWORD in the
# environment so the password never appears in a process argument or a log.

write_mt5_startup_config() {
  local terminal_dir="$1" prefix="$2" broker="$3" mode="$4" login="$5" server="$6" pairing="$7" scan_only="$8"
  local lower mode_up symbol period ea_name set_name set_dir tester_dir config_linux config_win files_dir
  lower="$(printf '%s' "$broker" | tr 'A-Z' 'a-z')"
  mode_up="$(printf '%s' "$mode" | tr 'a-z' 'A-Z')"
  symbol="EURUSD"
  period="M15"
  ea_name="DestinedFXTraderEA"
  set_name="destinedfx-$lower-$mode_up.set"
  set_dir="$terminal_dir/MQL5/Presets"
  tester_dir="$terminal_dir/MQL5/Profiles/Tester"
  config_linux="$prefix/drive_c/destinedfx-$lower.ini"
  config_win="C:\\destinedfx-$lower.ini"
  files_dir="$terminal_dir/MQL5/Files"

  mkdir -p "$set_dir" "$terminal_dir/MQL5/presets" "$tester_dir" "$files_dir" "$prefix/drive_c"

  # A .set file is an INI file with [Common] and [Inputs], not a raw list of
  # Inp... lines. MT5 silently drops the EA when the preset cannot be parsed.
  {
    printf '; DestinedFX startup preset; generated for %s %s\r\n' "$broker" "$mode_up"
    printf '[Common]\r\n'
    printf 'Expert=%s\r\n' "$ea_name"
    printf 'Symbol=%s\r\n' "$symbol"
    printf 'Period=%s\r\n' "$period"
    printf '\r\n[Inputs]\r\n'
    printf 'InpBroker=%s\r\n' "$broker"
    printf 'InpBridgeURL=http://127.0.0.1:8000\r\n'
    printf 'InpPairingCode=%s\r\n' "$pairing"
    printf 'InpExpectedLogin=%s\r\n' "$login"
    printf 'InpExpectedServer=%s\r\n' "$server"
    printf 'InpExpectedAccountMode=%s\r\n' "$mode_up"
    printf 'InpSymbols=AUTO\r\n'
    printf 'InpTimeframes=M5,M15,M30,H1,H4,D1\r\n'
    printf 'InpScanOnly=%s\r\n' "$scan_only"
    printf 'InpTickScanSeconds=5\r\n'
    printf 'InpStrategy=ict-silver-bullet\r\n'
  } > "$set_dir/$set_name"
  cp "$set_dir/$set_name" "$terminal_dir/MQL5/presets/$set_name" 2>/dev/null || true
  cp "$set_dir/$set_name" "$tester_dir/$set_name" 2>/dev/null || true
  cp "$set_dir/$set_name" "$terminal_dir/$set_name" 2>/dev/null || true
  chmod 600 "$set_dir/$set_name" "$terminal_dir/MQL5/presets/$set_name" "$tester_dir/$set_name" "$terminal_dir/$set_name" 2>/dev/null || true

  umask 077
  {
    printf '[Common]\r\n'
    printf 'Login=%s\r\n' "$login"
    printf 'Password=%s\r\n' "${MT5_CONFIG_PASSWORD:-}"
    printf 'Server=%s\r\n' "$server"
    [ -n "${MT5_CONFIG_CERT_PASSWORD:-}" ] && printf 'CertPassword=%s\r\n' "$MT5_CONFIG_CERT_PASSWORD"
    printf 'KeepPrivate=1\r\n'
    printf 'ProxyEnable=0\r\n'
    printf 'NewsEnable=0\r\n'
    printf '\r\n[StartUp]\r\n'
    printf 'NewsEnable=0\r\n'
    printf 'Symbol=%s\r\n' "$symbol"
    printf 'Period=%s\r\n' "$period"
    printf 'Expert=%s\r\n' "$ea_name"
    printf 'ExpertParameters=%s\r\n' "$set_name"
    printf '\r\n[Experts]\r\n'
    printf 'AllowLiveTrading=1\r\n'
    printf 'AllowDllImport=1\r\n'
    printf 'Enabled=1\r\n'
    printf 'Account=0\r\n'
    printf 'Profile=0\r\n'
    printf '\r\n[Expert]\r\n'
    printf 'AllowLive=true\r\n'
    printf 'AllowImport=true\r\n'
    printf 'AllowWebRequest=true\r\n'
    printf '\r\n[WebRequest]\r\n'
    printf 'AllowWebRequest=true\r\n'
    printf 'URL=http://127.0.0.1:8000\r\n'
    printf 'URL1=http://localhost:8000\r\n'
  } > "$config_linux"
  chmod 600 "$config_linux" 2>/dev/null || true
  umask 022

  # MT5 keeps the persistent WebRequest allowlist in config/common.ini. Add a
  # managed block when the file exists; the startup config above also carries
  # the same URLs. If MT5 still rejects the claim with 4060, drive.sh prints the
  # one exact VNC step.
  local common
  for common in "$terminal_dir/config/common.ini" "$prefix/drive_c/Program/config/common.ini"; do
    [ -f "$common" ] || continue
    if ! grep -q '\[WebRequest\]' "$common" 2>/dev/null; then
      cp "$common" "$common.destinedfx.bak" 2>/dev/null || true
      {
        printf '\r\n[WebRequest]\r\n'
        printf 'AllowWebRequest=true\r\n'
        printf 'URL=http://127.0.0.1:8000\r\n'
        printf 'URL1=http://localhost:8000\r\n'
      } >> "$common"
    fi
  done

  # A file-based copy is the fallback if MT5 ever refuses the preset. The EA
  # reads this before it validates identity, so the expected login/server/mode
  # are never empty just because a preset failed to load.
  {
    printf 'login=%s\n' "$login"
    printf 'server=%s\n' "$server"
    printf 'mode=%s\n' "$mode_up"
    printf 'broker=%s\n' "$broker"
    printf 'bridge_url=http://127.0.0.1:8000\n'
    printf 'pairing_code=%s\n' "$pairing"
    printf 'scan_only=%s\n' "$scan_only"
  } > "$files_dir/destinedfx_ea.ini"
  chmod 600 "$files_dir/destinedfx_ea.ini" 2>/dev/null || true
  if [ -d "$prefix/drive_c/Program/MQL5" ]; then
    mkdir -p "$prefix/drive_c/Program/MQL5/Files"
    cp "$files_dir/destinedfx_ea.ini" "$prefix/drive_c/Program/MQL5/Files/destinedfx_ea.ini" 2>/dev/null || true
    chmod 600 "$prefix/drive_c/Program/MQL5/Files/destinedfx_ea.ini" 2>/dev/null || true
  fi

  MT5_CONFIG_LINUX="$config_linux"
  MT5_CONFIG_WIN="$config_win"
  MT5_SET_NAME="$set_name"
  MT5_SET_PATH="$set_dir/$set_name"
  MT5_EA_NAME="$ea_name"
  MT5_EA_PERIOD="$period"
  MT5_EA_SYMBOL="$symbol"
  MT5_EA_EX5="$terminal_dir/MQL5/Experts/$ea_name.ex5"
  MT5_EA_CONFIG="$files_dir/destinedfx_ea.ini"
}
