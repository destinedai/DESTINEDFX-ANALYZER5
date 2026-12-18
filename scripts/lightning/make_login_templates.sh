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
    EXNESS:LIVE) printf 'Exness-MT5Real3\n' ;;
    XS:DEMO) printf 'XSFintech-DEMO\n' ;;
    XS:LIVE) printf 'XSFintech-REAL-1\n' ;;
  esac
}

for broker in FBS EXNESS ICMARKETS HFM DERIV XS; do
  lower="$(printf '%s' "$broker" | tr 'A-Z' 'a-z')"
  for mode in DEMO LIVE; do
    file="$SECRETS/$lower-$(printf '%s' "$mode" | tr 'A-Z' 'a-z').ini"
    if [ -e "$file" ]; then
      printf 'keep %s (a real or earlier file is already there)\n' "$file"
      if grep -qiE '^Server=(Exness-Real|Exness-MT5Real|Exness-MT5Demo|HFM-Demo|HFM-Real|XS-Demo|XS-Real|Deriv-Real|Deriv-Demo-02)[[:space:]]*$' "$file" 2>/dev/null; then
        printf 'WARNING: %s has a stub server label. Change Server= to the exact label from your broker dashboard.\n' "$file"
        printf '         Official choices: %s\n' "$(case "$broker:$mode" in DERIV:DEMO) echo 'Deriv-Demo, DerivBVI-Demo' ;; DERIV:LIVE) echo 'Deriv-Server, DerivBVI-Server, DerivBVI-Server-02, DerivBVI-Server-03' ;; FBS:DEMO) echo 'FBS-Demo, FBSTradestone-Demo, FBSTradingSeychelles-Demo, FBSOceania-Demo' ;; FBS:LIVE) echo 'FBS-Real, FBSTradestone-Real, FBSTradingSeychelles-Real, FBSOceania-Real' ;; EXNESS:DEMO) echo 'Exness-MT5Trial, Exness-MT5Trial5, Exness-MT5Trial9, Exness-MT5Trial11, Exness-MT5Trial12' ;; EXNESS:LIVE) echo 'Exness-MT5Real3, Exness-MT5Real7, Exness-MT5Real8, Exness-MT5Real10, Exness-MT5Real14' ;; HFM:DEMO) echo 'HFMarketsGlobal-Demo, HFMarketsGlobal-Demo3, HFMarketsGlobal-Demo4' ;; HFM:LIVE) echo 'HFMarketsGlobal-Live1, HFMarketsGlobal-Live3 ... Live20' ;; XS:DEMO) echo 'XSFintech-DEMO, XSMarkets-DEMO' ;; XS:LIVE) echo 'XSFintech-REAL-1, XSFintech-REAL-2, XSFintech-REAL-3, XSMarkets-REAL-1' ;; esac)"
      fi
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
