#!/usr/bin/env bash
# Phase-D seed-outage drill: the 5-node fault drill with the two stopped
# validators kept offline past the inactivity-penalty threshold.
#
# What it proves:
#   * 3/5 stays below the 2/3 supermajority, so no rival finality appears while
#     two validators are offline;
#   * finality computed from the CHAIN (not a local tick) still recovers after
#     they return, and the returning validators can vote again;
#   * all five nodes agree on the same finalized hash.
#
# Usage: OUTAGE_SECONDS=120 L0_IMAGE=... bash helper/fulltest/seed-outage-drill.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
export OUTAGE_SECONDS="${OUTAGE_SECONDS:-120}"

exec bash "${SCRIPT_DIR}/fault-drill-5.sh"
