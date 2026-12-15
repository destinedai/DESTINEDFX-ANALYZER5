#!/usr/bin/env bash
# One self-test for the Lightning stack.
#   ./scripts/lightning/verify_all.sh
#
# It proves what can be proved on this host, and names what needs a real MT5
# login. Exit code 0 means every check that ran passed.
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
LOG="$ROOT/.data/logs/verify-all.log"
mkdir -p "$ROOT/.data/logs"
: > "$LOG"

# Use the project virtual environment when it is the one with the bridge
# packages, or any interpreter given in PYTHON.
PYTHON="${PYTHON:-python3}"
if ! "$PYTHON" -c 'import pytest' >/dev/null 2>&1; then
  for cand in "$ROOT/.venv/bin/python" "$ROOT/.venv-1/bin/python"; do
    if [ -x "$cand" ] && "$cand" -c 'import pytest' >/dev/null 2>&1; then
      PYTHON="$cand"
      break
    fi
  done
fi

PASS=0; FAIL=0; SKIP=0
step() { printf '\n== %s ==\n' "$*" | tee -a "$LOG"; }
pass() { PASS=$((PASS + 1)); printf 'PASS: %s\n' "$*" | tee -a "$LOG"; }
fail() { FAIL=$((FAIL + 1)); printf 'FAIL: %s\n' "$*" | tee -a "$LOG"; }
skip() { SKIP=$((SKIP + 1)); printf 'SKIP: %s\n' "$*" | tee -a "$LOG"; }

# ---------------------------------------------------------------- 1. syntax
step "1. Shell syntax of every Lightning script"
syntax_bad=0
for f in "$ROOT"/scripts/lightning/*.sh "$ROOT/drive.sh" "$ROOT/drivesh"; do
  [ -f "$f" ] || continue
  if ! bash -n "$f" >>"$LOG" 2>&1; then
    fail "syntax: $f"
    syntax_bad=$((syntax_bad + 1))
  fi
done
[ "$syntax_bad" -eq 0 ] && pass "every shell script parses (bash -n)"

# ---------------------------------------------------------------- 2. brokers
step "2. Broker list and one folder per broker"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"
BROKERS="$(mt5_broker_list | tr '\n' ' ')"
case "$BROKERS" in
  *FBS*EXNESS*HFM*DERIV*) pass "all brokers present: $BROKERS" ;;
  *) fail "broker list is incomplete: ${BROKERS:-empty}" ;;
esac
for b in $(mt5_broker_list); do
  name="$(mt5_broker_dir_name "$b")"
  case "$name" in
    ""|*/*) fail "$b has no install folder name" ;;
    *) pass "$b install folder: C:\\Program Files\\$name" ;;
  esac
done

# ---------------------------------------------------------------- 3. install
step "3. Install, cache reuse, adopt and login logic (no Wine needed)"
if "$PYTHON" -c 'import pytest' >/dev/null 2>&1; then
  if "$PYTHON" -m pytest -q "$ROOT/scripts/test_mt5_brokers.py" >>"$LOG" 2>&1; then
    pass "broker install/login tests: scripts/test_mt5_brokers.py"
  else
    fail "broker install/login tests: see $LOG"
  fi
else
  skip "pytest is not installed; cannot run scripts/test_mt5_brokers.py"
fi

# ---------------------------------------------------------------- 4. EA
step "4. MT5 Expert Advisor safety and trade report"
if "$PYTHON" -c 'import pytest' >/dev/null 2>&1; then
  if "$PYTHON" -m pytest -q "$ROOT/mt5-ea" >>"$LOG" 2>&1; then
    pass "EA tests: mt5-ea"
  else
    fail "EA tests: see $LOG"
  fi
else
  skip "pytest is not installed; cannot run mt5-ea tests"
fi

# ---------------------------------------------------------------- 5. bridge
step "5. Bridge: balance snapshot, server catalogue, trade ledger"
if "$PYTHON" -c 'import pytest, fastapi' >/dev/null 2>&1; then
  if "$PYTHON" -m pytest -q "$ROOT/bridge/test_app.py" "$ROOT/bridge/test_broker_servers.py" \
       "$ROOT/bridge/test_mt5_server_catalog.py" >>"$LOG" 2>&1; then
    pass "bridge API tests: balance, server catalogue, trade ledger"
  else
    fail "bridge API tests: see $LOG"
  fi
else
  skip "bridge packages are not installed for $PYTHON (pip install -r bridge/requirements.txt, or set PYTHON=/path/to/venv/bin/python)"
fi

# ---------------------------------------------------------------- 6. UI build
step "6. Android UI build"
if [ -n "${ANDROID_HOME:-}${ANDROID_SDK_ROOT:-}" ] && [ -x "$ROOT/gradlew" ]; then
  if ( cd "$ROOT" && ./gradlew :app:compileDebugKotlin --offline -q >>"$LOG" 2>&1 ); then
    pass "Kotlin UI compiles"
  else
    fail "Kotlin UI does not compile; see $LOG"
  fi
else
  skip "no Android SDK on this host; build the APK on the phone host"
fi

# ---------------------------------------------------------------- 7. real MT5
step "7. Real terminal checks (need a logged-in MT5 account)"
DIR="$(mt5_broker_installed_dir "${MT5_BROKER:-DERIV}" 2>/dev/null || true)"
if [ -n "$DIR" ] && [ -f "$DIR/terminal64.exe" ]; then
  pass "terminal64.exe present: $DIR/terminal64.exe"
  if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
    pass "MT5 process is running"
  else
    skip "MT5 process is not running; log in first"
  fi
  if cat "$DIR"/logs/*.log 2>/dev/null | tr -d '\0' | grep -aqiE 'authorized on|login successful'; then
    pass "a login line exists in the MT5 log"
  else
    skip "no login line in the MT5 log yet; log in first"
  fi
else
  skip "no MT5 terminal installed on this host; login checks run after ./drivesh"
fi

# ---------------------------------------------------------------- summary
step "Summary"
printf 'PASS %s · FAIL %s · SKIP %s · log %s\n' "$PASS" "$FAIL" "$SKIP" "$LOG" | tee -a "$LOG"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
