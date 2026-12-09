#!/usr/bin/env bash
# Source me. Makes the Wine binary EXPLICIT so start.sh, the MT5 installer, wine-guard and the
# slot worker all use the same install. Order: $WINE_BIN if executable, the pinned Wine Staging
# (/opt/wine-staging/bin/wine, set by .devcontainer/Dockerfile), then `wine` from PATH.
# Ubuntu wine 9.0 has no 32-bit support without wine32:i386, so a PATH-only lookup can silently
# pick it. Read-only: never installs, purges or deletes anything.
resolve_wine_bin() {
  local candidate="${WINE_BIN:-}"
  if [[ -z "$candidate" || ! -x "$candidate" ]]; then
    if [[ -x /opt/wine-staging/bin/wine ]]; then
      candidate=/opt/wine-staging/bin/wine
    else
      candidate="$(command -v wine 2>/dev/null || true)"
    fi
  fi
  [[ -n "$candidate" && -x "$candidate" ]] || return 1
  WINE_BIN="$candidate"
  export WINE_BIN
  # Sibling tools (wineboot, winepath, wineserver) must come from the same install.
  PATH="$(dirname "$candidate"):$PATH"
  export PATH
  printf '%s' "$candidate"
}

# ---- bounded Wine steps (a hung prefix update must fail fast, never sit for an hour) ----
# Stop every process of ONE prefix through its own wineserver (the supported way; no name-based kill).
wine_stop_prefix() {
  local prefix="$1" ws
  for ws in "$(dirname "${WINE_BIN:-/nonexistent}")/wineserver" "$(command -v wineserver 2>/dev/null || true)"; do
    [[ -n "$ws" && -x "$ws" ]] || continue
    WINEPREFIX="$prefix" timeout 20 "$ws" -k >/dev/null 2>&1 || true
    WINEPREFIX="$prefix" timeout 20 "$ws" -w >/dev/null 2>&1 || true
  done
}
# Wait (bounded) for the prefix's wineserver to exit, so nothing outlives the Xvfb it was started under.
wine_settle() {
  local prefix="$1" secs="${2:-60}" ws
  ws="$(dirname "${WINE_BIN:-/nonexistent}")/wineserver"
  [[ -x "$ws" ]] || return 0
  WINEPREFIX="$prefix" timeout "$secs" "$ws" -w >/dev/null 2>&1 \
    || { echo "NOTE: Wine still running ${secs}s after the step; stopping this prefix's wineserver." >&2; wine_stop_prefix "$prefix"; }
}
# wine_step SECONDS LABEL PREFIX command...  -> returns the command's status, or 124 on timeout.
# On timeout: prints the Wine process list (so the cause can be diagnosed), stops that prefix, returns 124.
wine_step() {
  local secs="$1" label="$2" prefix="$3" rc=0
  shift 3
  timeout --kill-after=15 "$secs" "$@" || rc=$?
  if (( rc == 124 || rc == 137 )); then
    echo "TIMEOUT: '$label' did not finish in ${secs}s. Wine processes at timeout:" >&2
    ps -eo pid,ppid,etimes,stat,args 2>/dev/null | grep -Ei 'wine|xvfb|rundll32|services\.exe|explorer\.exe' | grep -v grep >&2 || true
    wine_stop_prefix "$prefix"
    return 124
  fi
  return "$rc"
}

# ---- one Xvfb for a whole install (xvfb-run starts and kills its own server around EVERY command) ----
# The "X connection to :99 broken (explicit kill or server shutdown)" lines come from xvfb-run shutting
# its server down when its command ends. That is normal for a finished step; it is not a crash.
xvfb_alive() { [[ -n "${XVFB_PID:-}" ]] && kill -0 "$XVFB_PID" 2>/dev/null && [[ -S "/tmp/.X11-unix/X${DISPLAY#:}" ]]; }
xvfb_start() {
  local n
  XVFB_LOG="${XVFB_LOG:-$(mktemp /tmp/destinedfx-xvfb.XXXXXX.log)}"
  for n in $(seq 90 130); do
    [[ -e "/tmp/.X11-unix/X$n" || -e "/tmp/.X$n-lock" ]] && continue
    Xvfb ":$n" -screen 0 1280x800x24 -nolisten tcp >>"$XVFB_LOG" 2>&1 &
    XVFB_PID=$!
    DISPLAY=":$n"; export DISPLAY
    for _ in $(seq 100); do xvfb_alive && return 0; kill -0 "$XVFB_PID" 2>/dev/null || break; sleep 0.1; done
  done
  return 1
}
# Call before every step: restarts a dead server once; returns 1 (step must NOT run) if it cannot.
xvfb_ensure() {
  xvfb_alive && return 0
  echo "WARN: Xvfb ${DISPLAY:-?} is not alive; restarting. Xvfb log tail:" >&2
  tail -n 15 "${XVFB_LOG:-/dev/null}" >&2 2>/dev/null || true
  xvfb_start && { echo "INFO: Xvfb restarted on $DISPLAY." >&2; return 0; }
  echo "BLOCKED: Xvfb cannot be started; not running the step. Log: ${XVFB_LOG:-none}" >&2
  return 1
}
xvfb_stop() { [[ -n "${XVFB_PID:-}" ]] && kill "$XVFB_PID" 2>/dev/null || true; }
