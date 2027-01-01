#!/usr/bin/env bash
# Fast MOCK fixture check (X-6/Y-5). This is NOT the PostgreSQL production-cost
# timing: it uses a one-line in-memory fold and reports milliseconds for a
# relative regression check only. The PostgreSQL timing is recorded by the
# SnapshotSyncDbTest Y-5 timing test.
#
# Runs the in-tree timing fixture on a deterministic long-chain store and
# prints the first evaluation, cached evaluation, same-epoch extension and
# full re-probe times in milliseconds. The fixture is in-memory
# (ImportedFloorValidatorGateTest#x6W4GateTimingIsRepeatableFromTheTestTree),
# so the measurement needs no PostgreSQL service.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

mvn -B -pl bigt-ai-servercore -am \
    -Dtest='ImportedFloorValidatorGateTest#x6W4GateTimingIsRepeatableFromTheTestTree' \
    -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 \
    | grep -E 'GATE_TIMING_MOCK|Tests run:|BUILD (SUCCESS|FAILURE)'
