#!/usr/bin/env bash
# Repeat RemoteOrderIT against a DEPLOYED prod L0 + L1-order node, with load
# knobs turned up (several orders per side instead of the default single
# sell/single buy). Each iteration is one prodtest.sh run; a failing iteration
# is recorded and the loop continues until MAX_FAILS is hit.
#
# Usage:
#   ./prodorderloop.sh
# Env overrides:
#   LOOP_ITERS     iterations (runs of the whole test class)   default 10
#   ORDER_COUNT    orders per side per run                     default 5
#   ORDER_AMOUNT   token amount base per order                 default 100
#   ORDER_PRICE    BC price base per order                     default 1000
#   AMOUNT_JITTER_PCT  amount = base ± this % (per run)        default 20
#   PRICE_JITTER_PCT   price  = base ± this % (per run)        default 10
#   PAUSE_SEC      sleep between iterations                    default 0
#   MAX_FAILS      abort after this many failed iterations     default 3
#   PROD_URL       L0 URL        default https://eu1.bigtangle.org/
#   PROD_L1_URL    L1-order URL  default https://ordereu1.bigtangle.org/
#   TEST_CLASS     default net.bigtangle.server.remote.RemoteOrderIT
#   LOG_DIR        per-iteration logs, default <root>/logs/prodorderloop/<ts>
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
cd "$ROOT"

LOOP_ITERS="${LOOP_ITERS:-10}"
ORDER_COUNT="${ORDER_COUNT:-5}"
ORDER_AMOUNT="${ORDER_AMOUNT:-100}"
ORDER_PRICE="${ORDER_PRICE:-1000}"
PAUSE_SEC="${PAUSE_SEC:-0}"
MAX_FAILS="${MAX_FAILS:-3}"
PROD_URL="${PROD_URL:-https://eu1.bigtangle.org/}"
PROD_L1_URL="${PROD_L1_URL:-https://ordereu1.bigtangle.org/}"
TEST_CLASS="${TEST_CLASS:-net.bigtangle.server.remote.RemoteOrderIT}"
LOG_DIR="${LOG_DIR:-$ROOT/logs/prodorderloop/$(date +%Y%m%d-%H%M%S)}"

# Optional jitter overrides (RemoteOrderIT defaults 20% / 10%).
JITTER_ARGS=""
[ -n "${AMOUNT_JITTER_PCT:-}" ] && JITTER_ARGS="$JITTER_ARGS -Dorder.amountJitterPct=$AMOUNT_JITTER_PCT"
[ -n "${PRICE_JITTER_PCT:-}" ] && JITTER_ARGS="$JITTER_ARGS -Dorder.priceJitterPct=$PRICE_JITTER_PCT"

mkdir -p "$LOG_DIR"

echo "=== Prod remote order loop ==="
echo "iterations:  $LOOP_ITERS"
echo "load:        $ORDER_COUNT orders/side, amount=$ORDER_AMOUNT, price=$ORDER_PRICE (base ± jitter)"
echo "L0:          $PROD_URL"
echo "L1-order:    $PROD_L1_URL"
echo "class:       $TEST_CLASS"
echo "logs:        $LOG_DIR"
echo ""

passed=0
failed=0
declare -a RESULTS=()

for i in $(seq 1 "$LOOP_ITERS"); do
    log="$LOG_DIR/iter-$(printf '%02d' "$i").log"
    echo "--- iteration $i/$LOOP_ITERS ---"
    start=$(date +%s)
    if EXTRA_ARGS="-Dorder.count=$ORDER_COUNT -Dorder.amount=$ORDER_AMOUNT -Dorder.price=$ORDER_PRICE $JITTER_ARGS" \
        PROD_URL="$PROD_URL" PROD_L1_URL="$PROD_L1_URL" \
        "$ROOT/helper/prod/prodtest.sh" "$TEST_CLASS" >"$log" 2>&1; then
        rc=0
    else
        rc=$?
    fi
    dur=$(( $(date +%s) - start ))
    if [ "$rc" -eq 0 ]; then
        passed=$((passed + 1))
        RESULTS+=("PASS  iter $i  ${dur}s")
        echo "PASS  iter $i  (${dur}s)"
    else
        failed=$((failed + 1))
        RESULTS+=("FAIL  iter $i  ${dur}s  rc=$rc  log=$log")
        echo "FAIL  iter $i  (${dur}s, rc=$rc)  log=$log"
        tail -n 25 "$log" | sed 's/^/    | /'
        if [ "$failed" -ge "$MAX_FAILS" ]; then
            echo "aborting: $failed iteration(s) failed (MAX_FAILS=$MAX_FAILS)"
            break
        fi
    fi
    if [ "$i" -lt "$LOOP_ITERS" ] && [ "$PAUSE_SEC" -gt 0 ]; then
        sleep "$PAUSE_SEC"
    fi
done

echo ""
echo "=== Summary: $passed passed, $failed failed (of $((passed + failed)) run) ==="
for line in ${RESULTS[@]+"${RESULTS[@]}"}; do
    echo "  $line"
done
echo "logs: $LOG_DIR"

[ "$failed" -eq 0 ]
