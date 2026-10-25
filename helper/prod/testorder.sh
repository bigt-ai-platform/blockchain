#!/usr/bin/env bash
# testorder.sh — one focused RemoteOrderIT run against a DEPLOYED prod-order
# (l1-order-server) node with a configurable quote token (CNY by default) and
# quote-based trade pairs, priced from live Binance feeds. Single-shot companion of prodorderloop.sh,
# which repeats the whole class under load; this one pins the new markets and
# refuses to silently fall back to the recorded snapshot.
#
# RemoteOrderIT covers:
#   testOrderMatching          buy/sell on the quote/BC pair
#   testCnyBasedTradePairs     one sell + one matching buy per new pair
#                              (USD, BTC, ETH, Nvidia, Apple, BYD quoted in the
#                              configured ORDER_TOKEN_NAME)
#   testGetOutputsHistoryOnL1  L1 outputs-history endpoint
# Token seeds are fixed (quote = order.quoteSeed, default 0x05; pairs =
# 0x06..0x0B), so the FIRST run mints the quote/pair tokens on the target chain
# and every later run reuses them; supply is topped up only when the seller
# runs short. Pair prices come from the token's USDT market (e.g. NVDAUSDT for
# Nvidia); the quote is only the book denomination.
#
# Usage:
#   ./testorder.sh                              # whole RemoteOrderIT class
#   ./testorder.sh testCnyBasedTradePairs       # one method
#   ./testorder.sh testOrderMatching+testCnyBasedTradePairs
#
# Env overrides:
#   PROD_URL            L0 URL        default https://eu1.bigtangle.org/
#   PROD_L1_URL         L1-order URL  default https://ordereu1.bigtangle.org/
#   NET_PARAMS          net.params    default main
#   ORDER_TOKEN_NAME    quote token   default CNY
#   ORDER_QUOTE_SEED    quote key seed default 5 (use 12 for a separate USDT token)
#   ORDER_PAIR_TOKENS   pair tokens   default USD,BTC,ETH,Nvidia,Apple,BYD
#   ORDER_BINANCE_LIVE  default true; false = recorded 2026-10-04 snapshot
#   REQUIRE_BINANCE     default follows ORDER_BINANCE_LIVE; when true the script
#                       aborts unless api.binance.com and fapi.binance.com
#                       answer, so "live" always means live
#   ORDER_COUNT / ORDER_AMOUNT / ORDER_PRICE / AMOUNT_JITTER_PCT /
#   PRICE_JITTER_PCT / ORDER_STAGGER_MS / ORDER_TOKEN_SUPPLY   order load knobs
#   ORDER_PRICE_<TOKEN> per-token price override, e.g. ORDER_PRICE_BTC=85000
#   LOOP_ITERS=1        repeat the run; >1 writes a per-iteration log and a
#                       pass/fail summary (first failure tails its log)
#   PAUSE_SEC=0         sleep between iterations
#   MAX_FAILS=3         abort the loop after this many failed iterations
#   LOG_DIR             iteration logs, default <root>/logs/testorder/<ts>
#   DRY_RUN=1           print the prodtest.sh command and exit
#   EXTRA_ARGS          extra -D args appended to the mvn command line
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
cd "$ROOT"

PROD_URL="${PROD_URL:-https://eu1.bigtangle.org/}"
PROD_L1_URL="${PROD_L1_URL:-https://ordereu1.bigtangle.org/}"
NET_PARAMS="${NET_PARAMS:-main}"
ORDER_TOKEN_NAME="${ORDER_TOKEN_NAME:-CNY}"
ORDER_QUOTE_SEED="${ORDER_QUOTE_SEED:-5}"
ORDER_PAIR_TOKENS="${ORDER_PAIR_TOKENS:-USD,BTC,ETH,Nvidia,Apple,BYD}"
ORDER_BINANCE_LIVE="${ORDER_BINANCE_LIVE:-true}"
REQUIRE_BINANCE="${REQUIRE_BINANCE:-$ORDER_BINANCE_LIVE}"
LOOP_ITERS="${LOOP_ITERS:-1}"
PAUSE_SEC="${PAUSE_SEC:-0}"
MAX_FAILS="${MAX_FAILS:-3}"

# Positional arg: fully qualified class, Class#method(s), or bare method(s).
CLASS=net.bigtangle.server.remote.RemoteOrderIT
case "${1:-}" in
    "")  TARGET="$CLASS" ;;
    *.*) TARGET="$1" ;;
    *)   TARGET="$CLASS#$1" ;;
esac

ARGS="-Dorder.tokenName=$ORDER_TOKEN_NAME -Dorder.quoteSeed=$ORDER_QUOTE_SEED -Dorder.pairTokens=$ORDER_PAIR_TOKENS"
ARGS="$ARGS -Dorder.cnyPairs=true -Dorder.binanceLive=$ORDER_BINANCE_LIVE"
[ -n "${ORDER_COUNT:-}" ] && ARGS="$ARGS -Dorder.count=$ORDER_COUNT"
[ -n "${ORDER_AMOUNT:-}" ] && ARGS="$ARGS -Dorder.amount=$ORDER_AMOUNT"
[ -n "${ORDER_PRICE:-}" ] && ARGS="$ARGS -Dorder.price=$ORDER_PRICE"
[ -n "${AMOUNT_JITTER_PCT:-}" ] && ARGS="$ARGS -Dorder.amountJitterPct=$AMOUNT_JITTER_PCT"
[ -n "${PRICE_JITTER_PCT:-}" ] && ARGS="$ARGS -Dorder.priceJitterPct=$PRICE_JITTER_PCT"
[ -n "${ORDER_STAGGER_MS:-}" ] && ARGS="$ARGS -Dorder.staggerMs=$ORDER_STAGGER_MS"
[ -n "${ORDER_TOKEN_SUPPLY:-}" ] && ARGS="$ARGS -Dorder.tokenSupply=$ORDER_TOKEN_SUPPLY"
PAIR_LIST="${ORDER_PAIR_TOKENS// /}"
IFS=',' read -ra PAIRS <<< "$PAIR_LIST"
for pair in "${PAIRS[@]}"; do
    [ -n "$pair" ] || continue
    varname="ORDER_PRICE_$(printf '%s' "$pair" | tr '[:lower:]' '[:upper:]')"
    value="${!varname:-}"
    [ -n "$value" ] && ARGS="$ARGS -Dorder.price.$pair=$value"
done
[ -n "${EXTRA_ARGS:-}" ] && ARGS="$ARGS $EXTRA_ARGS"

echo "=== testorder.sh — RemoteOrderIT against prod-order ==="
echo "L0:          $PROD_URL"
echo "L1-order:    $PROD_L1_URL"
echo "net.params:  $NET_PARAMS"
echo "test:        $TARGET"
echo "token:       $ORDER_TOKEN_NAME (seed $ORDER_QUOTE_SEED)"
echo "pairs:       $ORDER_PAIR_TOKENS"
echo "feeds:       Binance live=$ORDER_BINANCE_LIVE, required=$REQUIRE_BINANCE"
echo "args:        $ARGS"
echo ""

if [ "${DRY_RUN:-0}" = "1" ]; then
    echo "(dry run) $SCRIPT_DIR/prodtest.sh $TARGET"
    exit 0
fi

# The wrapper's promise: live=live. Probe both Binance hosts so a silent
# snapshot fallback inside the test cannot happen unnoticed.
binance_price() {
    curl -fsS -m 8 "$1" 2>/dev/null |
        sed -n 's/.*"price"[[:space:]]*:[[:space:]]*"\([0-9][0-9.]*\)".*/\1/p'
}
if [ "$REQUIRE_BINANCE" != "false" ]; then
    spot="$(binance_price 'https://api.binance.com/api/v3/ticker/price?symbol=BTCUSDT' || true)"
    fut="$(binance_price 'https://fapi.binance.com/fapi/v1/ticker/price?symbol=NVDAUSDT' || true)"
    if [ -z "$spot" ] || [ -z "$fut" ]; then
        echo "ERROR: Binance feeds unreachable (spot=${spot:-down} futures=${fut:-down})." >&2
        echo "       Refusing to fall back to the snapshot; retry, or set" >&2
        echo "       ORDER_BINANCE_LIVE=false / REQUIRE_BINANCE=false to allow it." >&2
        exit 1
    fi
    echo "spot feed:    api.binance.com BTCUSDT = $spot"
    echo "futures feed: fapi.binance.com NVDAUSDT = $fut"
    echo ""
fi

# One iteration of prodtest.sh; with a log path it captures the output there,
# otherwise it streams to the terminal.
run_prodtest() {
    local log="${1:-}"
    if [ -n "$log" ]; then
        PROD_URL="$PROD_URL" PROD_L1_URL="$PROD_L1_URL" NET_PARAMS="$NET_PARAMS" \
            EXTRA_ARGS="$ARGS" \
            "$SCRIPT_DIR/prodtest.sh" "$TARGET" >"$log" 2>&1
    else
        PROD_URL="$PROD_URL" PROD_L1_URL="$PROD_L1_URL" NET_PARAMS="$NET_PARAMS" \
            EXTRA_ARGS="$ARGS" \
            "$SCRIPT_DIR/prodtest.sh" "$TARGET"
    fi
}

if [ "$LOOP_ITERS" -le 1 ]; then
    echo "=== Running $TARGET (first run mints the fixed tokens on $PROD_L1_URL) ==="
    run_prodtest
    rc=$?
    echo ""
    if [ "$rc" -eq 0 ]; then
        echo "PASS: $TARGET against $PROD_L1_URL"
    else
        echo "FAIL: $TARGET against $PROD_L1_URL (rc=$rc)"
    fi
    exit "$rc"
fi

LOG_DIR="${LOG_DIR:-$ROOT/logs/testorder/$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$LOG_DIR"
echo "=== Looping $TARGET x$LOOP_ITERS (pause ${PAUSE_SEC}s, abort after $MAX_FAILS fail(s)) ==="
echo "logs: $LOG_DIR"
echo ""

passed=0
failed=0
declare -a RESULTS=()
for i in $(seq 1 "$LOOP_ITERS"); do
    log="$LOG_DIR/iter-$(printf '%02d' "$i").log"
    echo "--- iteration $i/$LOOP_ITERS ---"
    start=$(date +%s)
    if run_prodtest "$log"; then rc=0; else rc=$?; fi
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
