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

  # MT5 .set files are a raw Inp... list. A [Common]/[Inputs] wrapper makes
  # the terminal drop the preset, so the chart opens with no EA.
  {
    printf '; DestinedFX startup preset; generated for %s %s\r\n' "$broker" "$mode_up"
    printf 'InpBroker=%s\r\n' "$broker"
    printf 'InpBridgeURL=http://127.0.0.1:8000\r\n'
    printf 'InpFileBridge=true\r\n'
    printf 'InpFileClaim=destinedfx_claim.json\r\n'
    printf 'InpFileCommand=destinedfx_command.json\r\n'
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

  # A real MT5 chart template with the EA block. The /config: [StartUp]
  # section is what attaches the EA; this template is the same binding in
  # template form, so a profile restore cannot silently drop the EA.
  local tpl_dir tpl_name
  tpl_dir="$terminal_dir/MQL5/Profiles/Templates"
  tpl_name="DestinedFX-$lower-$mode_up.tpl"
  mkdir -p "$tpl_dir"
  {
    printf '<chart>\r\n'
    printf 'id=1\r\n'
    printf 'symbol=%s\r\n' "$symbol"
    printf 'period_type=0\r\n'
    printf 'period_size=15\r\n'
    printf '<expert>\r\n'
    printf 'name=%s\r\n' "$ea_name"
    printf 'path=Experts\\%s.ex5\r\n' "$ea_name"
    printf 'flags=343\r\n'
    printf 'window_num=0\r\n'
    printf '<inputs>\r\n'
    printf 'InpBroker=%s\r\n' "$broker"
    printf 'InpBridgeURL=http://127.0.0.1:8000\r\n'
    printf 'InpFileBridge=true\r\n'
    printf 'InpFileClaim=destinedfx_claim.json\r\n'
    printf 'InpFileCommand=destinedfx_command.json\r\n'
    printf 'InpPairingCode=%s\r\n' "$pairing"
    printf 'InpExpectedLogin=%s\r\n' "$login"
    printf 'InpExpectedServer=%s\r\n' "$server"
    printf 'InpExpectedAccountMode=%s\r\n' "$mode_up"
    printf 'InpSymbols=AUTO\r\n'
    printf 'InpTimeframes=M5,M15,M30,H1,H4,D1\r\n'
    printf 'InpScanOnly=%s\r\n' "$scan_only"
    printf 'InpTickScanSeconds=5\r\n'
    printf 'InpStrategy=ict-silver-bullet\r\n'
    printf '</inputs>\r\n'
    printf '</expert>\r\n'
    printf '<window>\r\n'
    printf 'height=100\r\n'
    printf 'objects=0\r\n'
    printf '</window>\r\n'
    printf '</chart>\r\n'
  } > "$tpl_dir/$tpl_name"
  chmod 600 "$tpl_dir/$tpl_name" 2>/dev/null || true

  umask 077
  {
    printf '[Common]\r\n'
    printf 'Login=%s\r\n' "$login"
    printf 'Password=%s\r\n' "${MT5_CONFIG_PASSWORD:-}"
    printf 'Server=%s\r\n' "$server"
    printf 'AllowAlgoTrading=1\r\n'
    printf 'AllowDllImport=1\r\n'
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
    printf 'AllowAlgoTrading=1\r\n'
    printf 'AllowDllImport=1\r\n'
    printf 'Enabled=1\r\n'
    printf 'Account=0\r\n'
    printf 'Profile=0\r\n'
    printf 'AllowWebRequest=true\r\n'
    printf '\r\n[Trade]\r\n'
    printf 'AllowLiveTrading=1\r\n'
    printf '\r\n[Expert]\r\n'
    printf 'AllowLive=true\r\n'
    printf 'AllowImport=true\r\n'
    printf 'AllowWebRequest=true\r\n'
    printf '\r\n[WebRequest]\r\n'
    printf 'AllowWebRequest=true\r\n'
    printf 'URL=http://127.0.0.1:8000\r\n'
    printf 'URL0=http://127.0.0.1:8000\r\n'
    printf 'URL1=http://localhost:8000\r\n'
  } > "$config_linux"
  chmod 600 "$config_linux" 2>/dev/null || true
  umask 022

  # MT5 keeps the persistent WebRequest allowlist in Config/common.ini.
  # Linux is case-sensitive: the terminal uses "Config", so writing only
  # "config" left WebRequest disabled and the EA claim failed with 4014.
  local common base
  local -a common_paths=()
  for base in "$terminal_dir" "$prefix/drive_c/Program"; do
    mkdir -p "$base/Config" "$base/config" 2>/dev/null || true
    # Never leave a WebRequest-only Config/common.ini beside the real
    # config/common.ini. Windows is case-insensitive and can pick the empty
    # copy, losing [Common] and the terminal profile.
    if [ -f "$base/config/common.ini" ] && { [ ! -f "$base/Config/common.ini" ] || ! tr -d '\000' < "$base/Config/common.ini" | grep -aq '\[Common\]'; }; then
      cp "$base/config/common.ini" "$base/Config/common.ini"
    fi
    common_paths+=("$base/Config/common.ini" "$base/config/common.ini")
    common_paths+=("$base/Config/experts.ini" "$base/config/experts.ini")
    for name in terminal.ini; do
      [ -f "$base/Config/$name" ] && common_paths+=("$base/Config/$name")
      [ -f "$base/config/$name" ] && common_paths+=("$base/config/$name")
    done
  done
  # Portable and installed terminals have used different data folders. Cover
  # every config file that already exists in this prefix, including AppData.
  while IFS= read -r common; do
    [ -f "$common" ] && common_paths+=("$common")
  done < <(find "$prefix/drive_c" -type f \( -name common.ini -o -name experts.ini -o -name terminal.ini \) 2>/dev/null)
  for common in "${common_paths[@]}"; do
    mkdir -p "$(dirname "$common")" 2>/dev/null || true
    [ -f "$common" ] || : > "$common"
    py="${PYTHON_BIN:-}"
    [ -n "$py" ] && [ -x "$py" ] || py="$(command -v python3 2>/dev/null || true)"
    if [ -n "$py" ]; then
      "$py" - "$common" <<'PY_WEBREQUEST'
import sys
from pathlib import Path
p = Path(sys.argv[1])
raw = p.read_bytes() if p.exists() else b''
bom = b''
if not raw:
    enc, bom = 'utf-16-le', b'\xff\xfe'
elif raw.startswith(b'\xff\xfe'):
    enc, bom, raw = 'utf-16-le', b'\xff\xfe', raw[2:]
elif raw.startswith(b'\xfe\xff'):
    enc, bom, raw = 'utf-16-be', b'\xfe\xff', raw[2:]
elif b'\x00' in raw[:200]:
    enc = 'utf-16-le'
else:
    enc = 'utf-8'
# Older fallback code appended UTF-8 to a UTF-16 file. Repair that mixed
# file instead of decoding the UTF-8 tail as UTF-16 garbage.
if enc.startswith('utf-16'):
    marker = raw.find(b'\r\n[WebRequest]')
    if marker >= 0:
        text = raw[:marker].decode(enc, 'ignore') + raw[marker:].decode('utf-8', 'ignore')
    else:
        text = raw.decode(enc, 'ignore')
else:
    text = raw.decode(enc, 'ignore')
text = text.replace('\r\n', '\n')
lines = text.splitlines()
start = None
end = len(lines)
for i, line in enumerate(lines):
    if line.strip().lower() == '[webrequest]':
        start = i
        for j in range(i + 1, len(lines)):
            if lines[j].strip().startswith('[') and lines[j].strip().endswith(']'):
                end = j
                break
        break
urls = ['http://127.0.0.1:8000', 'http://localhost:8000']
if start is None:
    lines += ['', '[WebRequest]', 'AllowWebRequest=true']
    lines.append('URL=' + urls[0])
    lines.append('URL0=' + urls[0])
    for n, url in enumerate(urls[1:], start=1):
        lines.append(f'URL{n}=' + url)
else:
    section = lines[start + 1:end]
    allowed = False
    for idx, line in enumerate(section):
        if line.strip().lower().startswith('allowwebrequest='):
            section[idx] = 'AllowWebRequest=true'
            allowed = True
            break
    if not allowed:
        section.insert(0, 'AllowWebRequest=true')
    existing_urls = [x.split('=', 1)[1].strip() for x in section
                     if x.strip().lower().startswith('url') and '=' in x]
    ordered = []
    for url in urls + existing_urls:
        if url and url not in ordered:
            ordered.append(url)
    section = [x for x in section if not x.strip().lower().startswith('url')]
    section.append('URL=' + ordered[0])
    section.append('URL0=' + ordered[0])
    for n, url in enumerate(ordered[1:], start=1):
        section.append(f'URL{n}=' + url)
    lines = lines[:start + 1] + section + lines[end:]

def ensure_section(lines, section, values):
    target = '[' + section.strip('[]').lower() + ']'
    start = next((i for i, line in enumerate(lines) if line.strip().lower() == target), None)
    if start is None:
        lines += ['', '[' + section.strip('[]') + ']']
        lines += [f'{key}={value}' for key, value in values.items()]
        return lines
    end = len(lines)
    for j in range(start + 1, len(lines)):
        stripped = lines[j].strip()
        if stripped.startswith('[') and stripped.endswith(']'):
            end = j
            break
    existing = {}
    for j in range(start + 1, end):
        stripped = lines[j].strip()
        if '=' in stripped and not stripped.startswith(';'):
            existing[stripped.split('=', 1)[0].strip().lower()] = j
    additions = []
    for key, value in values.items():
        if key.lower() in existing:
            lines[existing[key.lower()]] = f'{key}={value}'
        else:
            additions.append(f'{key}={value}')
    if additions:
        lines = lines[:end] + additions + lines[end:]
    return lines

for section_name, section_values in (
    ('Common', {'AllowAlgoTrading': '1', 'AllowDllImport': '1'}),
    ('Experts', {'AllowLiveTrading': '1', 'AllowAlgoTrading': '1', 'AllowDllImport': '1', 'Enabled': '1', 'Account': '0', 'Profile': '0'}),
    ('Trade', {'AllowLiveTrading': '1'}),
):
    lines = ensure_section(lines, section_name, section_values)
out = ('\r\n'.join(lines) + '\r\n')
p.write_bytes(bom + out.encode(enc))
PY_WEBREQUEST
    else
      echo "WARNING: no Python to update $common; MT5 WebRequest may stay disabled" >&2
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
  MT5_EA_TEMPLATE="$terminal_dir/MQL5/Profiles/Templates/DestinedFX-$lower-$mode_up.tpl"
  echo "MODE CHAIN: broker=$broker mode=$mode_up -> preset=$MT5_SET_PATH -> InpExpectedAccountMode=$mode_up -> file=$MT5_EA_CONFIG mode=$mode_up -> config=$config_linux ExpertParameters=$set_name"
}
