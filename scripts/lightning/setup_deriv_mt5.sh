#!/usr/bin/env bash
# Deriv terminal, kept as its own name for older callers.
#   ./scripts/lightning/setup_deriv_mt5.sh
# The work is done by setup_broker_mt5.sh, which handles all four brands.
set -uo pipefail
HERE="$(dirname "$(readlink -f "$0")")"
exec "$HERE/setup_broker_mt5.sh" DERIV
