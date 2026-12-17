#!/usr/bin/env bash
# Create one placeholder login file per broker and mode in .data/secrets.
# It NEVER overwrites a file that is already there, so a real login is safe.
# The placeholders are ignored by mt5_login.sh until CHANGEME is replaced.
# .data/ is in .gitignore, so no login file is ever committed.
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
SECRETS="$ROOT/.data/secrets"
mkdir -p "$SECRETS"
chmod 700 "$SECRETS" 2>/dev/null || true

default_server() {
  case "$1:$2" in
    DERIV:DEMO) printf 'Deriv-Demo\n' ;;
    DERIV:LIVE) printf 'Deriv-Server\n' ;;
    HFM:DEMO) printf 'HFMarketsGlobal-Demo\n' ;;
    HFM:LIVE) printf 'HFMarketsGlobal-Live1\n' ;;
    FBS:DEMO) printf 'FBS-Demo\n' ;;
    FBS:LIVE) printf 'FBS-Real\n' ;;
    EXNESS:DEMO) printf 'Exness-MT5Trial5\n' ;;
    EXNESS:LIVE) printf 'Exness-Real\n' ;;
  esac
}

for broker in FBS EXNESS HFM DERIV XS; do
  lower="$(printf '%s' "$broker" | tr 'A-Z' 'a-z')"
  for mode in DEMO LIVE; do
    file="$SECRETS/$lower-$(printf '%s' "$mode" | tr 'A-Z' 'a-z').ini"
    if [ -e "$file" ]; then
      printf 'keep %s (a real or earlier file is already there)\n' "$file"
      continue
    fi
    umask 077
    {
      printf '# Placeholder only. Replace every CHANGEME with the real value.\n'
      printf '# This file lives in .data/secrets and is never committed to git.\n'
      printf '[Common]\n'
      printf 'Broker=%s\n' "$broker"
      printf 'Mode=%s\n' "$mode"
      printf 'Login=CHANGEME\n'
      printf 'Server=%s\n' "$(default_server "$broker" "$mode")"
      printf 'Password=CHANGEME\n'
    } > "$file"
    chmod 600 "$file" 2>/dev/null || true
    printf 'made %s\n' "$file"
  done
done
