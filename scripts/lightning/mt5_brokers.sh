#!/usr/bin/env bash
# The four broker brands the Bridge accepts, and their official terminals.
# Source this file only.
#
# Why one terminal per broker:
#   MT5 connects only to servers listed in that terminal's config/servers.dat.
#   The generic MetaQuotes terminal ships only "Copyright MetaQuotes", so
#   /server: is ignored and the log never shows a login. Every broker here
#   publishes its own branded terminal whose servers.dat carries its servers.
#
# Official installer sources (verified 2026-12-12: HTTP 200, application/exe,
# more than 1 MB, PE32+ x86-64). The link for each one is the Windows button
# on that broker's own download page:
#   FBS    https://fbs.com/trading/metatrader-5/mt5-windows
#   EXNESS https://exness.com/en/metatrader-5
#   HFM    https://www.hfm.com/int/en/platforms/mt5-terminal
#   DERIV  https://deriv.com/trading-platforms/deriv-mt5
#   XS     https://www.xs.com/en/platforms/metatrader-5-desktop/
# Never swap these for a guessed URL.
mt5_broker_list() { printf '%s\n' FBS EXNESS ICMARKETS HFM DERIV XS; }

mt5_broker_known() {
  case "$(printf '%s' "${1:-}" | tr 'a-z' 'A-Z')" in
    FBS|EXNESS|ICMARKETS|HFM|DERIV|XS) return 0 ;;
  esac
  return 1
}

# Normalised brand name, or nothing.
mt5_broker_norm() {
  local b
  b="$(printf '%s' "${1:-}" | tr 'a-z' 'A-Z')"
  mt5_broker_known "$b" && printf '%s\n' "$b"
}

mt5_broker_dir_name() {
  case "$1" in
    FBS) printf 'FBS MT5\n' ;;
    EXNESS) printf 'Exness MT5\n' ;;
    ICMARKETS) printf 'ICMarkets MT5\n' ;;
    HFM) printf 'HFM MT5\n' ;;
    DERIV) printf 'Deriv MT5\n' ;;
    XS) printf 'XS MT5\n' ;;
    *) return 1 ;;
  esac
}

mt5_broker_installer_url() {
  case "$1" in
    FBS) printf 'https://download.mql5.com/cdn/web/fbs.markets.inc/mt5/fbs5setup.exe\n' ;;
    EXNESS) printf 'https://download.metatrader.com/cdn/web/exness.technologies.ltd/mt5/exness5setup.exe\n' ;;
    ICMARKETS) printf 'https://www.icmarkets.com/en/trading-platforms/metatrader-5\n' ;;
    HFM) printf 'https://download.terminal.free/cdn/web/12018/mt5/hfmarketsglobal5setup.exe\n' ;;
    DERIV) printf 'https://download.mql5.com/cdn/web/deriv.com.limited/mt5/deriv5setup.exe\n' ;;
    XS) printf 'https://download.mql5.com/cdn/web/xs.fintech.ltd/mt5/xsfintech5setup.exe\n' ;;
    *) return 1 ;;
  esac
}

# The full bootstrapper from MetaQuotes (23.8 MB, verified HTTP 200,
# application/exe, PE32+). It holds most of the terminal program itself, so
# it downloads far less inside Wine than the 5.3 MB broker web installer,
# which showed 0.0 MB for 300 s on the Studio. Method 1 of the install uses
# this file. It carries only MetaQuotes servers, NEVER a broker's, so it
# alone can never log in to Deriv: the broker's own file is still needed for
# config/servers.dat.
mt5_broker_full_installer_url() {
  printf 'https://download.mql5.com/cdn/web/metaquotes.software.corp/mt5/mt5setup.exe\n'
}

# Direct terminal package, used only when both installers fail once. A .zip
# is unpacked; a full .exe is run once. Deriv publishes no .zip (proven 404),
# so its fallback is the same MetaQuotes bootstrapper. setup_broker_mt5.sh then
# copies a known-good Deriv servers.dat from .data/deriv/servers.dat, from
# scripts/lightning/deriv-servers.dat, or from any earlier install in the
# prefix, before it gives up.
mt5_broker_package_url() {
  case "$1" in
    DERIV) printf 'https://download.mql5.com/cdn/web/metaquotes.software.corp/mt5/mt5setup.exe\n' ;;
    *) return 1 ;;
  esac
}

# The prefix every server label of this broker starts with in servers.dat.
mt5_broker_server_prefix() {
  case "$1" in
    FBS) printf 'FBS\n' ;;
    EXNESS) printf 'Exness\n' ;;
    ICMARKETS) printf 'ICMarkets\n' ;;
    HFM) printf 'HFMarkets\n' ;;
    DERIV) printf 'Deriv\n' ;;
    XS) printf 'XS\n' ;;
    *) return 1 ;;
  esac
}

# Install folder for one broker.
mt5_broker_dir() {
  local broker="$1"
  printf '%s/drive_c/Program Files/%s\n' "${WINEPREFIX:-$HOME/.wine}" "$(mt5_broker_dir_name "$broker")"
}

mt5_broker_terminal() {
  local dir
  dir="$(mt5_broker_dir "$1")" || return 1
  printf '%s/terminal64.exe\n' "$dir"
}

mt5_broker_installed() {
  local dir
  dir="$(mt5_broker_installed_dir "$1" 2>/dev/null || true)"
  [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ]
}

# True when a folder name is one of the four broker install folders.
# Such a folder must never be adopted by another broker, even when its
# servers.dat is still generic.
mt5_dir_name_is_broker_folder() {
  local name="${1:-}" b
  for b in $(mt5_broker_list); do
    [ "$name" = "$(mt5_broker_dir_name "$b")" ] && return 0
  done
  return 1
}

# The Windows "Program Files" folder of this prefix.
mt5_program_files() {
  printf '%s/drive_c/Program Files\n' "${WINEPREFIX:-$HOME/.wine}"
}

# Every Wine prefix that may hold an MT5 terminal. The Studio owner can keep
# one prefix per broker (.wine, .wine-exness, .wine-hfm, ...), so discovery
# must never look only at the current WINEPREFIX.
mt5_wine_prefixes() {
  local p studio="${LIGHTNING_STUDIO_ROOT:-/teamspace/studios}"
  {
    [ -n "${WINEPREFIX:-}" ] && printf '%s\n' "$WINEPREFIX"
    if [ -n "${MT5_WINE_PREFIXES:-}" ]; then
      printf '%s\n' $MT5_WINE_PREFIXES
    fi
    [ -d "$HOME/.wine" ] && printf '%s\n' "$HOME/.wine"
    find "$HOME" -maxdepth 1 -type d -name '.wine*' -print 2>/dev/null || true
    [ -d "${ROOT:-$PWD}/.wine" ] && printf '%s\n' "${ROOT:-$PWD}/.wine"
    if [ -d "$studio" ]; then
      find "$studio" -maxdepth 2 -type d -name '.wine*' -print 2>/dev/null || true
    fi
  } | while IFS= read -r p; do
    [ -n "$p" ] && [ -d "$p/drive_c" ] && printf '%s\n' "${p%/}"
  done | awk '!seen[$0]++'
  return 0
}

# Prefix that owns an absolute terminal folder.
mt5_prefix_of_dir() {
  case "${1:-}" in
    */drive_c/*) printf '%s\n' "${1%%/drive_c/*}" ;;
  esac
}

# Every folder that holds a terminal64.exe, as an absolute path, one per line.
# All the places Wine installers really write to are scanned, not only
# "Program Files": this studio's working terminal sits in
# drive_c/Program/terminal64.exe. The old Program-Files-only scan missed it,
# so ./drive.sh tried to install MT5 again and the login never started.
mt5_installed_dirs() {
  local prefix root dir
  {
    while IFS= read -r prefix; do
      [ -n "$prefix" ] || continue
      for root in "$prefix/drive_c/Program Files" "$prefix/drive_c/Program" "$prefix/drive_c"; do
        [ -d "$root" ] || continue
        for dir in "$root"/*; do
          [ -d "$dir" ] || continue
          [ -f "$dir/terminal64.exe" ] && printf '%s\n' "$dir"
        done
        # A terminal directly in this root (for example C:\Program\terminal64.exe).
        [ -f "$root/terminal64.exe" ] && printf '%s\n' "$root"
      done
    done <<EOF
$(mt5_wine_prefixes)
EOF
  } | awk '!seen[$0]++'
  return 0
}

mt5_installed_dir_names() {
  mt5_installed_dirs | while IFS= read -r dir; do basename "$dir"; done
}

# True when a servers.dat contains a readable label for one broker.
_mt5_dat_has_label_for() {
  local dat="$1" prefix="$2"
  [ -n "$prefix" ] || return 1
  { strings -e l "$dat" 2>/dev/null; strings -a "$dat" 2>/dev/null; } \
    | grep -qiE "^${prefix}[A-Za-z0-9._-]*$"
}

# Return the real servers.dat path for a terminal. The official installer
# writes "Config" with a capital C; older builds read "config". Both can exist:
# an old generic Config file and the broker's new config file. Prefer the file
# that actually carries the requested broker's labels, so the old generic file
# cannot shadow the real FBS/Exness/HFM list.
mt5_servers_dat_in() {
  local dir="$1" broker="${2:-}" f prefix="" fallback="" fallback_size=0 size
  [ -n "$dir" ] || return 1
  [ -n "$broker" ] && prefix="$(mt5_broker_server_prefix "$broker" 2>/dev/null || true)"
  for f in "$dir/Config/servers.dat" "$dir/config/servers.dat"; do
    [ -s "$f" ] || continue
    if [ -n "$prefix" ] && _mt5_dat_has_label_for "$f" "$prefix"; then
      printf '%s\n' "$f"
      return 0
    fi
    size="$(stat -c%s "$f" 2>/dev/null || echo 0)"
    if [ -z "$fallback" ] || [ "$size" -gt "$fallback_size" ]; then
      fallback="$f"
      fallback_size="$size"
    fi
  done
  [ -n "$fallback" ] && { printf '%s\n' "$fallback"; return 0; }
  f="$(find "$dir" -maxdepth 2 -type f -iname 'servers.dat' 2>/dev/null | head -n 1)"
  [ -n "$f" ] && { printf '%s\n' "$f"; return 0; }
  return 1
}

# Copy the broker's real servers.dat into both Config and config. The branded
# installer can write one case while an older generic file sits in the other;
# MT5 reads Config, so the real list must exist there too. Only a trusted
# file (broker labels, or the bundled Deriv file) is propagated: syncing the
# largest file would copy the ~48K generic catalogue over the real list.
mt5_sync_servers_dat() {
  local dir="$1" broker="$2" dat cfg
  dat="$(mt5_trusted_servers_dat_in "$dir" "$broker")" || return 1
  [ -s "$dat" ] || return 1
  for cfg in "$dir/Config" "$dir/config"; do
    mkdir -p "$cfg" || return 1
    [ "$dat" = "$cfg/servers.dat" ] && continue
    cp -f "$dat" "$cfg/servers.dat" || return 1
  done
  return 0
}

# True when a servers.dat byte-matches the bundled official Deriv file.
_mt5_dat_matches_bundled_deriv() {
  local dat="$1" known
  for known in \
    "${ROOT:-}/scripts/lightning/deriv-servers/servers.dat" \
    "${ROOT:-}/.data/deriv/servers.dat"; do
    [ -s "$known" ] || continue
    cmp -s "$known" "$dat" && return 0
  done
  return 1
}

# True when a folder has a real server list for this broker: readable broker
# labels, or (Deriv) a byte-match with the bundled official file. Size alone
# proves nothing: the generic MetaQuotes servers.dat is ~48K with no broker
# labels, and trusting it made setup report "has servers" with an empty
# label list and skip seeding the real list. Both Config and config are
# checked, so a generic file in one case cannot shadow the real list in
# the other. With no broker named, any broker's labels (or the bundled
# Deriv file) count.
mt5_dir_has_trusted_servers_dat() {
  mt5_trusted_servers_dat_in "$1" "${2:-}" >/dev/null
}

# Print the trusted servers.dat path in a folder, if one exists.
mt5_trusted_servers_dat_in() {
  local dir="$1" broker="${2:-}" dat prefix b
  [ -n "$dir" ] || return 1
  if [ -n "$broker" ]; then
    prefix="$(mt5_broker_server_prefix "$broker" 2>/dev/null || true)"
    [ -n "$prefix" ] || return 1
  fi
  for dat in "$dir/Config/servers.dat" "$dir/config/servers.dat"; do
    [ -s "$dat" ] || continue
    if [ -n "$broker" ]; then
      if _mt5_dat_has_label_for "$dat" "$prefix"; then printf '%s\n' "$dat"; return 0; fi
      if [ "$broker" = "DERIV" ] && _mt5_dat_matches_bundled_deriv "$dat"; then
        printf '%s\n' "$dat"; return 0
      fi
    else
      if _mt5_dat_matches_bundled_deriv "$dat"; then printf '%s\n' "$dat"; return 0; fi
      for b in $(mt5_broker_list); do
        if _mt5_dat_has_label_for "$dat" "$(mt5_broker_server_prefix "$b")"; then
          printf '%s\n' "$dat"; return 0
        fi
      done
    fi
  done
  return 1
}

# Readable server labels of one broker in one install folder, one per line.
mt5_server_labels_in() {
  local dir="$1" broker="$2" prefix dat
  prefix="$(mt5_broker_server_prefix "$broker")" || return 1
  dat="$(mt5_servers_dat_in "$dir" "$broker")" || return 1
  # servers.dat is normally UTF-16LE (strings -e l). Some builds and some
  # known-good copies hold plain ASCII, so both are read. Reading only one
  # encoding is the proven reason a good install was reported as
  # "NO DERIV server" and the login was refused.
  {
    strings -e l "$dat" 2>/dev/null
    strings -a "$dat" 2>/dev/null
  } | grep -iE "^${prefix}[A-Za-z0-9._-]*$" | sort -u
}

# Readable server labels of one broker, from the broker's own folder.
mt5_broker_server_labels() {
  local dir
  dir="$(mt5_broker_installed_dir "$1" 2>/dev/null || true)"
  [ -n "$dir" ] || return 1
  mt5_server_labels_in "$dir" "$1"
}

# True when this broker's servers.dat carries at least one of its servers.
# The real Deriv servers.dat from the official installer is encrypted/binary,
# so the readable-label check cannot see the names; a byte-match with the
# bundled official file is accepted instead. A large generic MetaQuotes
# file (~48K, no broker labels) is NOT accepted: size is not proof.
mt5_broker_has_servers() {
  local broker="$1" dir
  [ -n "$(mt5_broker_server_labels "$broker" 2>/dev/null)" ] && return 0
  dir="$(mt5_broker_installed_dir "$broker" 2>/dev/null || true)"
  [ -n "$dir" ] || return 1
  mt5_dir_has_trusted_servers_dat "$dir" "$broker"
}

# True when this folder carries a server list of any of the four brokers.
# A generic MetaTrader 5 has none of them (only "Copyright MetaQuotes").
mt5_dir_has_any_broker_servers() {
  local dir="$1" b
  for b in $(mt5_broker_list); do
    [ -n "$(mt5_server_labels_in "$dir" "$b" 2>/dev/null)" ] && return 0
  done
  return 1
}

# The folder that really holds this broker's terminal. Prints nothing when
# no usable folder exists.
#
# Rule (owner decision): a terminal64.exe is proof of an install. A broker
# label in config/servers.dat is NOT required. The generic MetaQuotes
# installer writes "MetaTrader 5" or "MetaTrader 5 Terminal" with a generic
# servers.dat, and MT5 downloads the broker .srv at the first login. The old
# server-label test rejected that working terminal.
#
# Order: the broker's own folder, then a folder that carries this broker's
# servers, then a generic folder that carries no broker servers at all.
# A folder that belongs to another broker is never returned.
mt5_broker_installed_dir() {
  local broker="$1" want dir name generic="" prefix
  while IFS= read -r prefix; do
    want="$prefix/drive_c/Program Files/$(mt5_broker_dir_name "$broker")"
    if [ -f "$want/terminal64.exe" ]; then
      printf '%s\n' "$want"
      return 0
    fi
  done <<EOF
$(mt5_wine_prefixes)
EOF
  while IFS= read -r dir; do
    [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ] || continue
    [ "$dir" = "$want" ] && continue
    name="$(basename "$dir")"
    # A branded folder such as Program-FBS or FBS MT5 wins over the generic
    # Program folder. The generic folder can hold another broker's terminal
    # and its binary servers.dat is not readable, so the old order picked it.
    case "$broker" in
      FBS) case "$(printf '%s' "$name" | tr 'a-z' 'A-Z')" in *FBS*) printf '%s\n' "$dir"; return 0 ;; esac ;;
      EXNESS) case "$(printf '%s' "$name" | tr 'a-z' 'A-Z')" in *EXNESS*) printf '%s\n' "$dir"; return 0 ;; esac ;;
      ICMARKETS) case "$(printf '%s' "$name" | tr 'a-z' 'A-Z')" in *ICMARKETS*|*IC\ MARKETS*|*IC_MARKETS*) printf '%s\n' "$dir"; return 0 ;; esac ;;
      HFM) case "$(printf '%s' "$name" | tr 'a-z' 'A-Z')" in *HFM*|*HOTFOREX*) printf '%s\n' "$dir"; return 0 ;; esac ;;
      DERIV) case "$(printf '%s' "$name" | tr 'a-z' 'A-Z')" in *DERIV*) printf '%s\n' "$dir"; return 0 ;; esac ;;
      XS) case "$(printf '%s' "$name" | tr 'a-z' 'A-Z')" in *XS*) printf '%s\n' "$dir"; return 0 ;; esac ;;
    esac
    if [ -n "$(mt5_server_labels_in "$dir" "$broker" 2>/dev/null)" ]; then
      printf '%s\n' "$dir"
      return 0
    fi
    # A different broker's folder must never be reused for this one, even
    # when that folder has no server list yet.
    mt5_dir_has_any_broker_servers "$dir" && continue
    mt5_dir_name_is_broker_folder "$name" && continue
    # XS has no generic-terminal fallback: a generic MT5 terminal cannot log
    # in to XS, so report MISSING_TERMINAL instead of pretending it is usable.
    [ "$broker" = "XS" ] && continue
    case "$name" in
      MetaTrader*|Program)
        # C:\Program is the DERIV working folder on this Studio. Never reuse
        # it for another broker: doing so made an EXNESS/HFM install adopt the
        # DERIV terminal and overwrite the working demo account.
        [ "$name" = "Program" ] && [ "$broker" != "DERIV" ] && continue
        [ -n "$generic" ] || generic="$dir" ;;
    esac
    [ -n "$generic" ] || generic="$dir"
  done <<EOF
$(mt5_installed_dirs)
EOF
  [ -n "$generic" ] || return 1
  printf '%s\n' "$generic"
}

# Move the folder the installer really wrote into the broker's own folder.
# Returns 0 when the broker folder then holds terminal64.exe. A broker
# servers.dat is preferred but is not required; a folder that carries another
# broker's servers is never taken. Prints one line for every move.
mt5_broker_adopt_install() {
  local broker="$1" want dir name cand="" fallback="" stamp
  want="$(mt5_broker_dir "$broker")" || return 1
  if [ -f "$want/terminal64.exe" ]; then
    return 0
  fi
  while IFS= read -r dir; do
    [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ] || continue
    [ "$dir" = "$want" ] && continue
    # C:\Program is a shared folder, not an MT5-owned folder. Use the terminal
    # where it is; never move the whole folder into a broker folder.
    case "$dir" in */drive_c/Program) continue ;; esac
    if [ -n "$(mt5_server_labels_in "$dir" "$broker" 2>/dev/null)" ]; then
      cand="$dir"
      break
    fi
    mt5_dir_has_any_broker_servers "$dir" && continue
    name="$(basename "$dir")"
    mt5_dir_name_is_broker_folder "$name" && continue
    case "$name" in
      MetaTrader*|Program) [ -n "$fallback" ] || fallback="$dir" ;;
    esac
    [ -n "$fallback" ] || fallback="$dir"
  done <<EOF
$(mt5_installed_dirs)
EOF
  [ -n "$cand" ] || cand="$fallback"
  [ -n "$cand" ] || return 1
  stamp="$(date +%Y%m%d%H%M%S)"
  if [ -e "$want" ]; then
    mv "$want" "$want.stale.$stamp" || return 1
    printf 'Moved the old folder aside: %s -> %s\n' "$want" "$want.stale.$stamp"
  fi
  if ! mv "$cand" "$want"; then
    printf 'ERROR: could not move %s to %s.\n' "$cand" "$want" >&2
    return 1
  fi
  printf 'Moved the terminal into the broker folder: %s -> %s\n' "$cand" "$want"
  [ -f "$want/terminal64.exe" ]
}

# True when this install folder knows the exact server of a login.
# Case-insensitive; MT5 server names are not case sensitive on login.
mt5_dir_has_server() {
  local dir="$1" broker="$2" server="$3" label
  [ -n "$server" ] || return 1
  while IFS= read -r label; do
    [ "$(printf '%s' "$label" | tr 'a-z' 'A-Z')" = "$(printf '%s' "$server" | tr 'a-z' 'A-Z')" ] && return 0
  done <<EOF
$(mt5_server_labels_in "$dir" "$broker" 2>/dev/null)
EOF
  return 1
}

# Official server labels published by the brokers this repo supports. This is
# a fallback only: it is used after an exact readable label or .srv file has
# been checked. It never replaces the terminal's own catalogue.
mt5_broker_official_servers() {
  case "${1:-}:${2:-}" in
    DERIV:DEMO)
      printf '%s\n' Deriv-Demo DerivBVI-Demo DerivFX-Demo DerivMU-Demo DerivSVG-Demo DerivVU-Demo DerivUAE-Demo DerivKY-Demo DerivMT-Demo ;;
    DERIV:LIVE)
      printf '%s\n' Deriv-Server Deriv-Server-02 Deriv-Server-03 DerivBVI-Server DerivBVI-Server-02 DerivBVI-Server-03 DerivFX-Server DerivMU-Server DerivSVG-Server DerivVU-Server DerivUAE-Server DerivKY-Server DerivMT-Server ;;
    FBS:DEMO)
      printf '%s\n' FBS-Demo FBSTradestone-Demo FBSTradingSeychelles-Demo FBSOceania-Demo ;;
    FBS:LIVE)
      printf '%s\n' FBS-Real FBSTradestone-Real FBSTradingSeychelles-Real FBSOceania-Real ;;
    EXNESS:DEMO)
      printf '%s\n' Exness-MT5Trial Exness-MT5Trial5 Exness-MT5Trial9 Exness-MT5Trial11 Exness-MT5Trial12 ;;
    EXNESS:LIVE)
      printf '%s\n' Exness-MT5Real3 Exness-MT5Real7 Exness-MT5Real8 Exness-MT5Real10 Exness-MT5Real14 ;;
    ICMARKETS:DEMO)
      printf '%s\n' ICMarkets-Demo ICMarketsSC-Demo ICMarketsEU-Demo ;;
    ICMARKETS:LIVE)
      printf '%s\n' ICMarkets-Live ICMarketsSC-Live ICMarketsEU-Live ;;
    HFM:DEMO)
      printf '%s\n' HFMarketsGlobal-Demo HFMarketsGlobal-Demo3 HFMarketsGlobal-Demo4 ;;
    HFM:LIVE)
      printf '%s\n' HFMarketsGlobal-Live1 HFMarketsGlobal-Live3 HFMarketsGlobal-Live4 ;;
    XS:DEMO)
      printf '%s\n' XSFintech-DEMO XSMarkets-DEMO ;;
    XS:LIVE)
      printf '%s\n' XSFintech-REAL-1 XSFintech-REAL-2 XSFintech-REAL-3 XSMarkets-REAL-1 ;;
    *) return 1 ;;
  esac
}

mt5_official_server_known() {
  local broker="$1" mode="$2" server="$3" label
  [ -n "$server" ] || return 1
  while IFS= read -r label; do
    [ "$(printf '%s' "$label" | tr 'a-z' 'A-Z')" = "$(printf '%s' "$server" | tr 'a-z' 'A-Z')" ] && return 0
  done <<EOF
$(mt5_broker_official_servers "$broker" "$mode" 2>/dev/null || true)
EOF
  return 1
}

mt5_server_srv_path() {
  local dir="$1" server="$2" f
  [ -n "$dir" ] && [ -n "$server" ] || return 1
  for f in "$dir/Config" "$dir/config" "$dir"; do
    [ -d "$f" ] || continue
    f="$(find "$f" -maxdepth 1 -type f -iname "$server.srv" 2>/dev/null | head -n 1)"
    [ -n "$f" ] && { printf '%s\n' "$f"; return 0; }
  done
  return 1
}

# True when this terminal can actually resolve the exact typed server. A
# readable label or a .srv cache is direct proof. An encrypted official Deriv
# catalogue is accepted only when it byte-matches the bundled official file;
# a generic 47K MetaQuotes file must not pass.
mt5_server_resolvable() {
  local dir="$1" broker="$2" mode="$3" server="$4" dat known
  [ -n "$dir" ] && [ -n "$server" ] || return 1
  mt5_dir_has_server "$dir" "$broker" "$server" && return 0
  mt5_server_srv_path "$dir" "$server" >/dev/null 2>&1 && return 0
  if [ "$broker" = "DERIV" ]; then
    dat="$(mt5_servers_dat_in "$dir" "$broker" 2>/dev/null || true)"
    [ -n "$dat" ] || return 1
    for known in \
      "${ROOT:-}/scripts/lightning/deriv-servers/servers.dat" \
      "${ROOT:-}/.data/deriv/servers.dat"; do
      [ -s "$known" ] || continue
      cmp -s "$known" "$dat" && mt5_official_server_known "$broker" "$mode" "$server" && return 0
    done
  fi
  return 1
}

mt5_server_access_point() {
  local dir="$1" broker="$2" mode="$3" server="$4" srv host
  srv="$(mt5_server_srv_path "$dir" "$server" 2>/dev/null || true)"
  if [ -n "$srv" ]; then
    host="$({ strings -a "$srv" 2>/dev/null; strings -e l "$srv" 2>/dev/null; } \
      | grep -oE '([A-Za-z0-9-]+\.)+[A-Za-z]{2,}' | grep -viE 'mql5|metatrader' | head -n 1 || true)"
    if [ -n "$host" ]; then printf '%s:443\n' "$host"; else printf 'srv:%s\n' "$srv"; fi
    return 0
  fi
  if mt5_dir_has_server "$dir" "$broker" "$server"; then
    printf 'servers.dat:%s\n' "$server"
    return 0
  fi
  if mt5_official_server_known "$broker" "$mode" "$server" && mt5_server_resolvable "$dir" "$broker" "$mode" "$server"; then
    printf 'official:%s:443\n' "$server"
    return 0
  fi
  printf 'none\n'
}

mt5_server_resolve_line() {
  local dir="$1" broker="$2" mode="$3" server="$4" found access
  if mt5_server_resolvable "$dir" "$broker" "$mode" "$server"; then found=YES; else found=NO; fi
  access="$(mt5_server_access_point "$dir" "$broker" "$mode" "$server" 2>/dev/null || echo none)"
  printf 'SERVER_RESOLVE: broker=%s mode=%s server=%s found=%s access_point=%s\n' \
    "$broker" "$mode" "$server" "$found" "$access"
}

# Replace an unusable generic/old catalogue with the bundled official Deriv
# file. The old file is kept beside it; no server name is fabricated.
mt5_seed_bundled_deriv_servers() {
  local dir="$1" src cfg
  [ -n "$dir" ] || return 1
  for src in \
    "${ROOT:-}/scripts/lightning/deriv-servers/servers.dat" \
    "${ROOT:-}/.data/deriv/servers.dat"; do
    [ -s "$src" ] || continue
    for cfg in "$dir/Config" "$dir/config"; do
      mkdir -p "$cfg" || return 1
      if [ -s "$cfg/servers.dat" ] && ! cmp -s "$src" "$cfg/servers.dat"; then
        cp -f "$cfg/servers.dat" "$cfg/servers.dat.pre-destinedfx.bak" 2>/dev/null || true
      fi
      cp -f "$src" "$cfg/servers.dat" || return 1
    done
    return 0
  done
  return 1
}

# Pull a broker's real servers.dat out of its branded installer and write it
# into <terminal-dir>/config/servers.dat. The generic MetaQuotes bootstrapper
# carries no broker server list, so MT5 ignores Server=Deriv-Demo and writes
# no login line. The branded installer is the authoritative source; nothing
# is fabricated here. innoextract handles Inno Setup, 7z is the fallback.
mt5_seed_servers_dat_from_installer() {
  local broker="$1" exe="$2" dest_dir="$3" prefix work found
  [ -s "$exe" ] || return 1
  [ -n "$dest_dir" ] || return 1
  prefix="$(mt5_broker_server_prefix "$broker")" || return 1
  work="$(mktemp -d "${TMPDIR:-/tmp}/mt5-servers.XXXXXX")" || return 1
  if command -v innoextract >/dev/null 2>&1; then
    innoextract -s -e -d "$work" "$exe" >/dev/null 2>&1 || true
  fi
  if ! find "$work" -iname 'servers.dat' -type f 2>/dev/null | grep -q .; then
    if command -v 7z >/dev/null 2>&1; then
      7z x -y -o"$work" "$exe" >/dev/null 2>&1 || true
    fi
  fi
  found="$(find "$work" -iname 'servers.dat' -type f 2>/dev/null | head -n 1)"
  if [ -n "$found" ] && { strings -e l "$found" 2>/dev/null | grep -qi "$prefix" || strings -a "$found" 2>/dev/null | grep -qi "$prefix"; }; then
    mkdir -p "$dest_dir/config" || { rm -rf "$work"; return 1; }
    cp -f "$found" "$dest_dir/config/servers.dat" || { rm -rf "$work"; return 1; }
    rm -rf "$work"
    return 0
  fi
  rm -rf "$work"
  return 1
}

# Copy a bundled real broker server list and its .srv address files into a
# terminal's config folder. The files come from the official branded
# installer, never from a hand-written server.
mt5_seed_server_files_from_dir() {
  local src_dir="$1" dest_dir="$2" f cfg existing
  [ -n "$src_dir" ] && [ -n "$dest_dir" ] || return 1
  [ -s "$src_dir/servers.dat" ] || return 1
  # The official installer writes "Config" with a capital C; older terminals
  # read "config". Write both so either build finds the real list, but never
  # replace a trusted Deriv list (readable labels or the bundled file) with
  # the smaller bundled copy. A large generic file is not trusted and is
  # replaced: size alone used to preserve the ~48K MetaQuotes catalogue.
  # Decide once, before writing: after the first copy the seeded file itself
  # would look trusted and the generic file in the other case would survive.
  existing="$(mt5_trusted_servers_dat_in "$dest_dir" DERIV || true)"
  for cfg in "$dest_dir/config" "$dest_dir/Config"; do
    mkdir -p "$cfg" || return 1
    if [ -n "$existing" ]; then
      if [ "$existing" != "$cfg/servers.dat" ]; then
        cp -f "$existing" "$cfg/servers.dat" || return 1
      fi
    else
      cp -f "$src_dir/servers.dat" "$cfg/servers.dat" || return 1
    fi
    for f in "$src_dir"/*.srv; do
      [ -s "$f" ] || continue
      cp -f "$f" "$cfg/" || return 1
    done
  done
  return 0
}

# True when the exact server name from a login is known to this broker's own
# terminal folder.
mt5_broker_has_server() {
  local dir
  dir="$(mt5_broker_dir "$1")" || return 1
  mt5_dir_has_server "$dir" "$1" "$2"
}

# --- login files -----------------------------------------------------------
# One file per broker and account in .data/secrets. A file matches a broker
# when Broker=<brand> is set or its name contains the brand. It matches a mode
# when Mode= is set, else its name or its Server= carries Demo/Trial or Real/Live.
mt5_secret_files() {
  local root="${1:-${ROOT:-$PWD}}"
  local f
  for f in "$root"/.data/secrets/*.ini "$root"/.data/secrets/*.env; do
    [ -f "$f" ] || continue
    case "$(basename "$f")" in .*|mt5_login.ini) continue ;; esac
    printf '%s\n' "$f"
  done
  # The legacy single file is still read, but only for DERIV.
  [ -f "$root/.data/secrets/mt5_login.ini" ] && printf '%s\n' "$root/.data/secrets/mt5_login.ini"
  return 0
}

# key=value reader: prints the value for a key (any case), nothing when absent.
mt5_secret_value() {
  local file="$1" want="$2" line key val
  [ -f "$file" ] || return 1
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    case "$line" in ''|'#'*|';'*|'['*) continue ;; esac
    case "$line" in *=*) ;; *) continue ;; esac
    key="$(printf '%s' "${line%%=*}" | tr -d ' \t' | tr 'a-z' 'A-Z')"
    [ "$key" = "$want" ] || continue
    val="${line#*=}"
    val="${val#"${val%%[![:space:]]*}"}"
    val="${val%"${val##*[![:space:]]}"}"
    val="${val%\"}"; val="${val#\"}"; val="${val%\'}"; val="${val#\'}"
    printf '%s\n' "$val"
    return 0
  done < "$file"
  return 1
}

# Print the first value that exists for any of the given key names.
# A login file written by an older helper can use MT5_LOGIN / ACCOUNT / USER
# instead of LOGIN, so all the real spellings are accepted.
mt5_secret_value_any() {
  local file="$1" want val
  shift
  for want in "$@"; do
    if val="$(mt5_secret_value "$file" "$want" 2>/dev/null)"; then
      printf '%s\n' "$val"
      return 0
    fi
  done
  return 1
}

# Brand of a secret file: Broker= first, then its name, then its server.
mt5_secret_broker() {
  local file="$1" hint val name
  hint="$(mt5_secret_value "$file" BROKER || true)"
  if [ -n "$hint" ] && mt5_broker_known "$hint"; then mt5_broker_norm "$hint"; return 0; fi
  name="$(basename "$file" | tr 'a-z' 'A-Z')"
  val="$(mt5_secret_value "$file" SERVER || true)"
  for b in FBS EXNESS ICMARKETS HFM DERIV XS; do
    case "$name" in
      *"$b"*) mt5_broker_norm "$b"; return 0 ;;
    esac
  done
  case "$name" in *HFMARKETS*|*HOTFOREX*) printf 'HFM\n'; return 0 ;; esac
  case "$(printf '%s' "$val" | tr 'a-z' 'A-Z')" in
    FBS*) printf 'FBS\n'; return 0 ;;
    EXNESS*) printf 'EXNESS\n'; return 0 ;;
    ICMARKETS*|IC\ MARKETS*) printf 'ICMARKETS\n'; return 0 ;;
    HFMARKETS*|HFM*) printf 'HFM\n'; return 0 ;;
    DERIV*) printf 'DERIV\n'; return 0 ;;
    XS*) printf 'XS\n'; return 0 ;;
  esac
  # A plain mt5_login.ini with no brand is the Deriv account (legacy default).
  case "$(basename "$file")" in mt5_login.ini) printf 'DERIV\n'; return 0 ;; esac
  return 1
}

# DEMO or LIVE for a secret file.
mt5_secret_mode() {
  local file="$1" hint val name srv
  hint="$(mt5_secret_value "$file" MODE || true)"
  case "$(printf '%s' "$hint" | tr 'a-z' 'A-Z')" in
    DEMO|TRIAL) printf 'DEMO\n'; return 0 ;;
    LIVE|REAL) printf 'LIVE\n'; return 0 ;;
  esac
  name="$(basename "$file" | tr 'a-z' 'A-Z')"
  case "$name" in
    *DEMO*|*TRIAL*) printf 'DEMO\n'; return 0 ;;
    *LIVE*|*REAL*) printf 'LIVE\n'; return 0 ;;
  esac
  srv="$(printf '%s' "$(mt5_secret_value "$file" SERVER || true)" | tr 'a-z' 'A-Z')"
  case "$srv" in
    *DEMO*|*TRIAL*) printf 'DEMO\n'; return 0 ;;
    *REAL*|*LIVE*) printf 'LIVE\n'; return 0 ;;
  esac
  return 1
}

# First secret file for broker+mode. Prints the path, or nothing.
mt5_secret_file_for() {
  local broker="$1" mode="$2" want="${3:-${ROOT:-$PWD}}" f
  for f in $(mt5_secret_files "$want"); do
    [ "$(mt5_secret_broker "$f" 2>/dev/null)" = "$broker" ] || continue
    [ "$(mt5_secret_mode "$f" 2>/dev/null)" = "$mode" ] || continue
    printf '%s\n' "$f"
    return 0
  done
  # A file with no mode marker is used for DEMO only when its server name
  # also says DEMO/TRIAL. An unknown server must not be guessed as DEMO.
  if [ "$mode" = "DEMO" ]; then
    for f in $(mt5_secret_files "$want"); do
      [ "$(mt5_secret_broker "$f" 2>/dev/null)" = "$broker" ] || continue
      [ -n "$(mt5_secret_mode "$f" 2>/dev/null)" ] && continue
      case "$(printf '%s' "$(mt5_secret_value "$f" SERVER || true)" | tr 'a-z' 'A-Z')" in
        *DEMO*|*TRIAL*) printf '%s\n' "$f"; return 0 ;;
      esac
    done
  fi
  return 1
}
