#!/usr/bin/env bash
# Read-only proof for the Analyzer feed in every FBS terminal folder.
# It never starts/stops a terminal and never places a trade.
#   ./scripts/lightning/verify_analyzer.sh
#   ./scripts/lightning/verify_analyzer.sh --live-dir "$LIVE" --demo-dir "$DEMO"
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"
PYTHON_BIN="${PYTHON_BIN:-$(bridge_python 2>/dev/null || command -v python3 || true)}"

LIVE_ARG=""
DEMO_ARG=""
while [ $# -gt 0 ]; do
  case "$1" in
    --live-dir) LIVE_ARG="${2:-}"; shift 2 ;;
    --live-dir=*) LIVE_ARG="${1#--live-dir=}"; shift ;;
    --demo-dir) DEMO_ARG="${2:-}"; shift 2 ;;
    --demo-dir=*) DEMO_ARG="${1#--demo-dir=}"; shift ;;
    -h|--help) sed -n '2,7p' "$0"; exit 0 ;;
    *) echo "ERROR: unknown option $1" >&2; exit 2 ;;
  esac
done

discover_fbs_dirs() {
  {
    mt5_installed_dirs
    [ -n "${FBS_LIVE_TERMINAL_DIR:-}" ] && printf '%s\n' "$FBS_LIVE_TERMINAL_DIR"
    [ -n "${FBS_DEMO_TERMINAL_DIR:-}" ] && printf '%s\n' "$FBS_DEMO_TERMINAL_DIR"
  } | while IFS= read -r dir; do
      [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ] || continue
      case "$(basename "$dir" | tr 'A-Z' 'a-z')" in *fbs*) printf '%s\n' "$dir" ;; esac
    done | awk '!seen[$0]++'
}

mapfile -t FBS_DIRS < <(discover_fbs_dirs)
LIVE_DIR="$LIVE_ARG"
DEMO_DIR="$DEMO_ARG"
for dir in "${FBS_DIRS[@]}"; do
  base="$(basename "$dir" | tr 'A-Z' 'a-z')"
  case "$base" in
    *demo*) [ -n "$DEMO_DIR" ] || DEMO_DIR="$dir" ;;
    *live*|*real*) [ -n "$LIVE_DIR" ] || LIVE_DIR="$dir" ;;
  esac
done
[ -n "$LIVE_DIR" ] || LIVE_DIR="${FBS_DIRS[0]:-}"
if [ -z "$DEMO_DIR" ]; then
  if [ "${#FBS_DIRS[@]}" -ge 2 ]; then DEMO_DIR="${FBS_DIRS[1]}"; else DEMO_DIR="$LIVE_DIR"; fi
fi
if [ -z "$LIVE_DIR" ] || [ ! -f "$LIVE_DIR/terminal64.exe" ]; then
  echo "VERIFY ANALYZER: FAIL - no FBS terminal64.exe found under $WINEPREFIX/drive_c." >&2
  exit 1
fi
SHARED_TERMINAL=0
if [ "$DEMO_DIR" = "$LIVE_DIR" ]; then
  SHARED_TERMINAL=1
  echo "VERIFY ANALYZER: NOTE - only one FBS terminal folder exists; LIVE and DEMO share $LIVE_DIR."
fi

verify_one() {
  local label="$1" dir="$2" expected_mode="${3:-}" expected_login="${4:-}" expected_server="${5:-}" feed out rc log
  feed="$dir/MQL5/Files/destinedfx_analyzer_feed.json"
  echo
  echo "== $label =="
  echo "terminal=$dir"
  echo "feed=$feed"
  if [ ! -s "$feed" ]; then
    echo "feed=missing"
    echo "${label}_RESULT=FAIL"
    return 1
  fi
  out="$("$PYTHON_BIN" - "$feed" "$expected_mode" "$expected_login" "$expected_server" "${FBS_MAX_FEED_AGE_SECONDS:-120}" <<'PY'
import json, os, sys, time
path = sys.argv[1]
expected_mode = sys.argv[2] if len(sys.argv) > 2 else ""
expected_login = sys.argv[3] if len(sys.argv) > 3 else ""
expected_server = sys.argv[4] if len(sys.argv) > 4 else ""
max_age = int(sys.argv[5]) if len(sys.argv) > 5 and sys.argv[5] else 120
try:
    with open(path, "r", encoding="utf-8") as stream:
        data = json.load(stream)
except Exception as error:
    print("feed=unreadable error=%s" % type(error).__name__)
    sys.exit(1)
quotes = data.get("broker_quotes") or []
candles = data.get("broker_candles") or []
login = str(data.get("account_login") or "")
server = str(data.get("account_server") or "")
connected = data.get("terminal_connected") is True
age = max(0, int(time.time() - os.stat(path).st_mtime))
print("terminal_connected=%s" % ("true" if connected else "false"))
print("account_login=%s" % (login or "<empty>"))
print("account_server=%s" % (server or "<empty>"))
print("account_mode=%s" % (data.get("account_mode") or "<empty>"))
print("quotes=%d" % len(quotes))
print("candles=%d" % len(candles))
print("feed_age_s=%d" % age)
mode = str(data.get("account_mode") or "")
ok = connected and bool(login) and bool(server) and len(quotes) > 0 and len(candles) > 0
if login == "202933884":
    print("identity_mismatch=stranger_account")
    ok = False
if expected_login and login != expected_login:
    print("identity_mismatch=expected_login_%s" % expected_login)
    ok = False
if expected_mode and mode.upper() != expected_mode.upper():
    print("identity_mismatch=expected_mode_%s" % expected_mode)
    ok = False
if expected_server and server.lower() != expected_server.lower():
    print("identity_mismatch=expected_server_%s" % expected_server)
    ok = False
if age > max_age:
    print("feed_stale=age_%ds_max_%ds" % (age, max_age))
    ok = False
print("feed_ok=%s" % ("true" if ok else "false"))
sys.exit(0 if ok else 1)
PY
)"
  rc=$?
  printf '%s\n' "$out"
  log="$(find "$dir" -maxdepth 3 -type f -name '*.log' -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 | cut -d' ' -f2- || true)"
  if [ -n "$log" ]; then
    echo "ea_log=$log"
    echo "EA LOG (last 80 lines):"
    tr -d '\0' < "$log" 2>/dev/null | tail -n 80 || true
  else
    echo "ea_log=missing"
  fi
  echo "FEED FILES:"
  find "${WINEPREFIX:-$HOME/.wine}/drive_c" -type f -name destinedfx_analyzer_feed.json \
    -printf '%TY-%Tm-%Td %TH:%TM:%TS %p\n' 2>/dev/null || true
  if [ "$rc" -eq 0 ]; then
    echo "${label}_RESULT=PASS"
    return 0
  fi
  echo "${label}_RESULT=FAIL"
  return 1
}

LIVE_OK=0
DEMO_OK=0
LIVE_EXPECT_MODE="LIVE"
LIVE_EXPECT_LOGIN="${FBS_LIVE_EXPECTED_LOGIN:-111637858}"
LIVE_EXPECT_SERVER="${FBS_LIVE_EXPECTED_SERVER:-FBS-Real}"
DEMO_EXPECT_MODE="DEMO"
verify_one LIVE "$LIVE_DIR" "$LIVE_EXPECT_MODE" "$LIVE_EXPECT_LOGIN" "$LIVE_EXPECT_SERVER" && LIVE_OK=1
if [ "$SHARED_TERMINAL" -eq 1 ]; then
  echo
  echo "DEMO_RESULT=SHARED_NOT_PROVEN"
  echo "RESULT LIVE=$([ "$LIVE_OK" -eq 1 ] && echo PASS || echo FAIL) DEMO=SHARED_NOT_PROVEN"
  exit 1
fi
verify_one DEMO "$DEMO_DIR" "$DEMO_EXPECT_MODE" "" "" && DEMO_OK=1
echo
if [ "$LIVE_OK" -eq 1 ] && [ "$DEMO_OK" -eq 1 ]; then
  echo "RESULT LIVE=PASS DEMO=PASS"
  exit 0
fi
echo "RESULT LIVE=$([ "$LIVE_OK" -eq 1 ] && echo PASS || echo FAIL) DEMO=$([ "$DEMO_OK" -eq 1 ] && echo PASS || echo FAIL)"
exit 1
