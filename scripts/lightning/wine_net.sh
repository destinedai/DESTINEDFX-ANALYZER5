#!/usr/bin/env bash
# Shared Wine network helpers. Source this file only; never run it alone.
#
# Why this exists (proven Studio failure):
#   The MT5 installer downloads its terminal package from download.mql5.com
#   INSIDE Wine. On the Studio that download sat at 0.0 MB for the whole
#   300 s limit and the installer was killed, while curl on the host reached
#   the same CDN in 0.19 s. Wine uses its own DNS lookup and its own sockets,
#   and its HTTPS needs the 32-BIT GnuTLS. When that library is missing,
#   Wine's HTTPS fails or hangs and the installer shows no progress at all.
#
# The fixes here are:
#   1. report the 32-bit GnuTLS state with the exact apt package name,
#   2. give Wine a proxy on 127.0.0.1 that the host serves, so the host does
#      the DNS lookup and the connection (removes DNS, IPv6 and MTU buffs),
#   3. put the Wine Windows version at win10 (MT5 refuses Windows 7),
#   4. move Wine's TEMP to a small local folder (the prefix may live on a
#      slow network mount, where a download can stall with no progress).

# True when the 32-bit GnuTLS that Wine's schannel needs is installed.
wine_gnutls_i386_ok() {
  if command -v dpkg >/dev/null 2>&1; then
    dpkg -l 'libgnutls30*:i386' 2>/dev/null | grep -q '^ii' && return 0
  fi
  ls /usr/lib/i386-linux-gnu/libgnutls.so.30* >/dev/null 2>&1 && return 0
  return 1
}

# One plain line for the log.
wine_gnutls_i386_state() {
  if wine_gnutls_i386_ok; then
    printf 'ok (32-bit libgnutls present, Wine can do HTTPS)'
    return 0
  fi
  printf 'MISSING (Wine cannot do HTTPS without 32-bit libgnutls30; its downloads stall at 0.0 MB)'
  return 1
}

wine_proxy_pid_file() {
  printf '%s\n' "${WINE_PROXY_PID_FILE:-${ROOT:-$PWD}/.data/run/wine-proxy.pid}"
}

# Start the host proxy on 127.0.0.1:$1. Prints "ok" lines. Returns 1 when
# python3 is missing or the port never opens; the caller then continues
# without a proxy instead of stopping.
wine_net_proxy_start() {
  local port="${1:-8877}" log="${2:-/tmp/wine-net-proxy.log}" py pid i
  py="$(command -v python3 2>/dev/null || true)"
  if [ -z "$py" ]; then
    printf 'note: python3 is missing, so the host proxy is skipped.\n'
    return 1
  fi
  if command -v ss >/dev/null 2>&1 && ss -ltn 2>/dev/null | grep -q ":${port} "; then
    printf 'ok: a proxy already listens on 127.0.0.1:%s\n' "$port"
    return 0
  fi
  mkdir -p "$(dirname "$(wine_proxy_pid_file)")" 2>/dev/null || true
  nohup "$py" "${ROOT:-$PWD}/scripts/lightning/wine_net_proxy.py" --port "$port" >> "$log" 2>&1 &
  pid=$!
  printf '%s\n' "$pid" > "$(wine_proxy_pid_file)" 2>/dev/null || true
  for i in $(seq 1 20); do
    sleep 0.25
    if command -v ss >/dev/null 2>&1; then
      ss -ltn 2>/dev/null | grep -q ":${port} " && { printf 'ok: host proxy on 127.0.0.1:%s (pid %s)\n' "$port" "$pid"; return 0; }
    elif kill -0 "$pid" 2>/dev/null; then
      printf 'ok: host proxy started (pid %s)\n' "$pid"
      return 0
    fi
    kill -0 "$pid" 2>/dev/null || break
  done
  printf 'note: the host proxy did not start; the installer runs without it. Log: %s\n' "$log"
  tail -n 5 "$log" 2>/dev/null | sed 's/^/    /'
  return 1
}

wine_net_proxy_stop() {
  local file pid
  file="$(wine_proxy_pid_file)"
  [ -s "$file" ] || return 0
  pid="$(cat "$file" 2>/dev/null || true)"
  case "$pid" in ''|*[!0-9]*) : ;; *) kill "$pid" 2>/dev/null || true ;; esac
  rm -f "$file" 2>/dev/null || true
  return 0
}

# One registry write inside the prefix. Never prints a failure as an error:
# a missing key is not a reason to stop an install.
_wine_reg() {
  [ -n "${WINE_BIN:-}" ] && [ -x "${WINE_BIN:-}" ] || return 1
  WINEPREFIX="${WINEPREFIX:-$HOME/.wine}" timeout 60 "$WINE_BIN" reg add "$@" >/dev/null 2>&1
}

wine_proxy_set() {
  local hostport="$1"
  _wine_reg 'HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings' \
    /v ProxyEnable /t REG_DWORD /d 1 /f || return 1
  _wine_reg 'HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings' \
    /v ProxyServer /t REG_SZ /d "$hostport" /f || return 1
  _wine_reg 'HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings' \
    /v ProxyOverride /t REG_SZ /d '<local>' /f || return 1
  return 0
}

wine_proxy_clear() {
  _wine_reg 'HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings' \
    /v ProxyEnable /t REG_DWORD /d 0 /f || return 1
  return 0
}

# Window version win10, and a fast TEMP for the installer's own download.
wine_prepare_for_installer() {
  local ok=0
  _wine_reg 'HKCU\Software\Wine' /v Version /t REG_SZ /d win10 /f && ok=$((ok + 1))
  mkdir -p "${WINEPREFIX:-$HOME/.wine}/drive_c/windows/temp" 2>/dev/null || true
  _wine_reg 'HKCU\Environment' /v TEMP /t REG_SZ /d 'C:\windows\temp' /f && ok=$((ok + 1))
  _wine_reg 'HKCU\Environment' /v TMP /t REG_SZ /d 'C:\windows\temp' /f && ok=$((ok + 1))
  printf '%s\n' "$ok"
}
