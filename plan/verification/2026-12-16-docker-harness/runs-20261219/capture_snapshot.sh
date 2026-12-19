#!/usr/bin/env bash
# Capture the 5-node finality responses and per-node stake_deposits aggregates.
# Usage: capture_snapshot.sh <output-file>
set -euo pipefail
OUT="${1:?output file required}"
PG_CONTAINER="${PG_CONTAINER:-test-bigtai-postgres}"
{
  echo "capture_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  for p in 8081 8082 8083 8084 8085; do
    echo "--- node port $p ---"
    curl -sS --max-time 10 -X POST -H 'Content-Type: application/json' -d '{}' \
      "http://127.0.0.1:$p/getOptimisticFinality" || true
    echo
  done
  for i in 0 1 2 3 4; do
    echo "--- db layer0_$i stake_deposits ---"
    /usr/bin/docker exec "$PG_CONTAINER" psql -U root -d "layer0_$i" -Atc \
      "SELECT count(*) AS deposits, count(*) FILTER (WHERE slashed) AS slashed, coalesce(sum(amount),0) AS total_bond FROM stake_deposits" || true
  done
} > "$OUT" 2>&1
cat "$OUT"
