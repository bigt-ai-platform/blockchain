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
#   testUsdtNvidiaTrade        opt-in (ORDER_USDT_NVIDIA=1): create USDT on L0,
#                              wrap it into L1, then trade L1 NVIDIA against it
#   testGetOutputsHistoryOnL1  L1 outputs-history endpoint
# Token seeds are fixed (quote = order.quoteSeed, default 0x05; pairs =
# 0x06..0x0B), so the FIRST run mints the quote/pair tokens on the target chain
# and every later run reuses them; supply is topped up only when the seller
# runs short. Pair prices come from the token's USDT market (e.g. NVDAUSDT for
# Nvidia); the quote is only the book denomination.
#
# USDT/NVIDIA is a mixed-origin market: USDT is created on L0 and wrapped 1:1
# into L1 by the bridge, while NVIDIA is created natively on L1-order. The test
# locks USDT in the L0 bridge vault and waits for the L1 mint before placing the
# NVIDIA sell. It is opt-in because the peg-in MOVES FUNDS.
#
# Usage:
#   ./testorder.sh                              # whole RemoteOrderIT class
#   ./testorder.sh testCnyBasedTradePairs       # one method
#   ./testorder.sh testOrderMatching+testCnyBasedTradePairs
#   ORDER_USDT_NVIDIA=1 PROD_URL=https://eu2.bigtangle.org/ \
#       ./testorder.sh testUsdtNvidiaTrade      # L0 USDT / L1 NVIDIA
#
# Env overrides:
#   PROD_URL            L0 URL        default https://eu1.bigtangle.org/
#   PROD_L1_URL         L1-order URL  default https://ordereu1.bigtangle.org/
#   NET_PARAMS          net.params    default main
#   ORDER_TOKEN_NAME    quote token   default CNY
#   ORDER_QUOTE_SEED    quote key seed default 5 (use 12 for a separate USDT token)
#   ORDER_PAIR_TOKENS   pair tokens   default USD,BTC,ETH,Nvidia,Apple,BYD
#   ORDER_USDT_NVIDIA   default 0; 1 enables testUsdtNvidiaTrade (moves L0 funds)
#   ORDER_USDT_SEED     L0 USDT issuer seed                default 20
#   ORDER_USDT_NAME     L0 USDT token name                 default USDT
#   ORDER_USDT_PEG_IN   minimum USDT base units to wrap    default 1000000000
#   ORDER_NVIDIA_SEED   L1 NVIDIA issuer/seller seed       default 32
#   ORDER_NVIDIA_NAME   L1 NVIDIA token name               default Nvidia
#   ORDER_NVIDIA_AMOUNT NVIDIA amount in base units        default 1000000 (1 NVIDIA)
#   ORDER_NVIDIA_PRICE  USDT per whole NVIDIA              default 234.75
#   ORDER_BIG_USDT      default 0; 1 enables testBigUsdtTrade (native BIG quote)
#   ORDER_BIG_SEED      L1 BIG seller seed                 default 14
#   ORDER_BIG_AMOUNT    BIG amount in base units           default 1000000 (1 BIG)
#   ORDER_BIG_PRICE     USDT per whole BIG                 default 0.001
#   ORDER_BIG_PEGIN_SAT L0 BIG locked for L1 order fees    default 10000000 (10 BIG)
#   ORDER_FUND_SEED     funded L0 genesis wallet seed      default 1
#   BRIDGE_L0_URL       L0 node with the active bridge     default PROD_URL;
#                       prod eu1 has no getBridgeInfo, so use eu2
#   BRIDGE_TIMEOUT_SEC  L0-finality + mint wait            default 1200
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
ORDER_USDT_NVIDIA="${ORDER_USDT_NVIDIA:-0}"
ORDER_USDT_SEED="${ORDER_USDT_SEED:-20}"
ORDER_USDT_NAME="${ORDER_USDT_NAME:-USDT}"
ORDER_USDT_PEG_IN="${ORDER_USDT_PEG_IN:-1000000000}"
ORDER_NVIDIA_SEED="${ORDER_NVIDIA_SEED:-32}"
ORDER_NVIDIA_NAME="${ORDER_NVIDIA_NAME:-Nvidia}"
ORDER_NVIDIA_AMOUNT="${ORDER_NVIDIA_AMOUNT:-1000000}"
ORDER_NVIDIA_PRICE="${ORDER_NVIDIA_PRICE:-234.75}"
ORDER_BIG_USDT="${ORDER_BIG_USDT:-0}"
ORDER_BIG_SEED="${ORDER_BIG_SEED:-14}"
ORDER_BIG_AMOUNT="${ORDER_BIG_AMOUNT:-1000000}"
ORDER_BIG_PRICE="${ORDER_BIG_PRICE:-0.001}"
ORDER_BIG_PEGIN_SAT="${ORDER_BIG_PEGIN_SAT:-10000000}"
ORDER_FUND_SEED="${ORDER_FUND_SEED:-1}"
BRIDGE_L0_URL="${BRIDGE_L0_URL:-$PROD_URL}"
BRIDGE_TIMEOUT_SEC="${BRIDGE_TIMEOUT_SEC:-1200}"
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

if [ "$ORDER_USDT_NVIDIA" != "1" ] && [[ "$TARGET" == *"testUsdtNvidiaTrade"* ]]; then
    echo "ERROR: testUsdtNvidiaTrade is opt-in because it MOVES L0 USDT." >&2
    echo "       Run: ORDER_USDT_NVIDIA=1 PROD_URL=https://eu2.bigtangle.org/ $0 testUsdtNvidiaTrade" >&2
    exit 1
fi
if [ "$ORDER_BIG_USDT" != "1" ] && [[ "$TARGET" == *"testBigUsdtTrade"* ]]; then
    echo "ERROR: testBigUsdtTrade is opt-in because it MOVES L0 BIG and USDT." >&2
    echo "       Run: ORDER_BIG_USDT=1 PROD_URL=https://eu2.bigtangle.org/ $0 testBigUsdtTrade" >&2
    exit 1
fi

ARGS="-Dorder.tokenName=$ORDER_TOKEN_NAME -Dorder.quoteSeed=$ORDER_QUOTE_SEED -Dorder.pairTokens=$ORDER_PAIR_TOKENS"
ARGS="$ARGS -Dorder.cnyPairs=true -Dorder.binanceLive=$ORDER_BINANCE_LIVE -Dorder.fundSeed=$ORDER_FUND_SEED"
if [ "$ORDER_USDT_NVIDIA" = "1" ]; then
    ARGS="$ARGS -Dorder.usdtNvidia=true -Dorder.usdtSeed=$ORDER_USDT_SEED"
    ARGS="$ARGS -Dorder.usdtName=$ORDER_USDT_NAME -Dorder.usdtPegIn=$ORDER_USDT_PEG_IN"
    ARGS="$ARGS -Dorder.nvidiaSeed=$ORDER_NVIDIA_SEED -Dorder.nvidiaName=$ORDER_NVIDIA_NAME"
    ARGS="$ARGS -Dorder.nvidiaAmount=$ORDER_NVIDIA_AMOUNT -Dorder.nvidiaPrice=$ORDER_NVIDIA_PRICE"
    ARGS="$ARGS -Dorder.bigPegInSat=$ORDER_BIG_PEGIN_SAT"
    ARGS="$ARGS -Dbridge.l0Url=$BRIDGE_L0_URL -Dbridge.timeoutSec=$BRIDGE_TIMEOUT_SEC"
fi
if [ "$ORDER_BIG_USDT" = "1" ]; then
    ARGS="$ARGS -Dorder.bigUsdt=true -Dorder.bigSellerSeed=$ORDER_BIG_SEED"
    ARGS="$ARGS -Dorder.bigAmount=$ORDER_BIG_AMOUNT -Dorder.bigPrice=$ORDER_BIG_PRICE"
    ARGS="$ARGS -Dorder.bigPegInSat=$ORDER_BIG_PEGIN_SAT"
    ARGS="$ARGS -Dbridge.l0Url=$BRIDGE_L0_URL -Dbridge.timeoutSec=$BRIDGE_TIMEOUT_SEC"
fi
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
if [ "$ORDER_USDT_NVIDIA" = "1" ]; then
    echo "USDT/NVIDIA: $ORDER_NVIDIA_AMOUNT sat $ORDER_NVIDIA_NAME @ $ORDER_NVIDIA_PRICE USDT/whole;"
    echo "             L0 $ORDER_USDT_NAME seed $ORDER_USDT_SEED, L1 seller seed $ORDER_NVIDIA_SEED,"
    echo "             wrap >= $ORDER_USDT_PEG_IN base units from $BRIDGE_L0_URL"
fi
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
if [ "$REQUIRE_BINANCE" != "false" ] && [ "$ORDER_USDT_NVIDIA" = "1" ] \
        && [ "$TARGET" != "$CLASS" ] && [[ "$TARGET" == *"testUsdtNvidiaTrade"* ]]; then
    echo "USDT/NVIDIA-only target: skipping the Binance feed probe"
    echo ""
elif [ "$REQUIRE_BINANCE" != "false" ]; then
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
