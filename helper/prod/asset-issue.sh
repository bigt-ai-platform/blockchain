#!/usr/bin/env bash
# asset-issue.sh — issue and govern the L1-order tradable tokens
# (HKD, USD, XAU, custodial ETH) with AssetIssueTool.
#
# Everything happens on the L1 ORDER chain. L0 is never touched: production
# Layer0Params does not allow BLOCKTYPE_TOKEN_CREATION, OrderMatchL1Params does.
# See ../wallet/docs/external-assets-order-trade.md and
# ../wallet/docs/external-assets-operations.md.
#
# Prerequisite: the issuer wallet must hold spendable BIG on the order chain
# (token creation and policy blocks both pay a BIG fee, and the L1 mints no BIG
# at genesis). Fund it with the vault peg-in first:
#   helper/prod/prod-social-fund.sh pegin <sat>      # chainId = the order chain
#
# Usage:
#   WALLET=/path/to/issuer.json ./asset-issue.sh preflight
#   WALLET=... L1_URL=https://ordereu1.bigtangle.org ./asset-issue.sh \
#       create HKD "HKD Stablecoin" 6 0 currency \
#       "asset.class=stablecoin,asset.currency=HKD,asset.jurisdiction=HK"
#   WALLET=... ./asset-issue.sh sign   <tokenid>
#   WALLET=... ./asset-issue.sh mint   <tokenid> <amountRaw>
#   WALLET=... ./asset-issue.sh policy <tokenid> ALLOWLIST 1 addresses.txt
#   WALLET=... ./asset-issue.sh show   <tokenid>
#
# Env:
#   WALLET                      issuer wallet file (required)
#   L1_URL                      order-chain API base (required),
#                               e.g. https://ordereu1.bigtangle.org
#   SERVER_NET                  Mainnet (default) | Test
#   ISSUER_SIGNERS              CSV of authorized public keys (default: the
#                               wallet's own key)
#   ISSUER_M                    signature threshold (default 1)
#   VALIDATOR_KEYSTORE_PASSWORD_FILE   password file for an encrypted keystore
#   ALLOW_MAINNET=1             required for create/sign/policy on Mainnet
#   CACHE                       unpack dir (default /tmp/bigtangle-asset-issue)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
log()  { echo -e "${GREEN}[OK]${NC} $1"; }
warn() { echo -e "${YELLOW}[WARN]${NC} $1"; }
die()  { echo -e "${RED}[FAIL]${NC} $1" >&2; exit 1; }

WALLET="${WALLET:-}"
L1_URL="${L1_URL:-}"
SERVER_NET="${SERVER_NET:-Mainnet}"
CMD="${1:-}"

[ -n "$WALLET" ]  || die "WALLET is required (path to the issuer wallet file)"
[ -f "$WALLET" ]  || die "wallet file not found: $WALLET"
[ -n "$L1_URL" ]  || die "L1_URL is required, e.g. https://ordereu1.bigtangle.org"
[ -n "$CMD" ]     || die "usage: asset-issue.sh <preflight|create|sign|policy|show> [args]"

case "$CMD" in
    preflight|show) : ;;
    create|sign|policy|mint)
        if [ "$SERVER_NET" != "Test" ] && [ "${ALLOW_MAINNET:-0}" != "1" ]; then
            die "refusing to mutate $SERVER_NET without ALLOW_MAINNET=1"
        fi
        ;;
    *) die "unknown command: $CMD" ;;
esac

# The tool targets L1-order, so unpack that module's exec jar: it carries
# bigtangle-core (Wallet, Token, StablecoinPolicy) plus OrderMatchL1Params.
EXEC_JAR="$(ls "${ROOT}"/l1-order-server/target/l1-order-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
[ -n "$EXEC_JAR" ] || die "no l1-order exec jar in l1-order-server/target/ — run: mvn -q package -DskipTests"

CACHE_DIR="${CACHE:-/tmp/bigtangle-asset-issue}"
if [ ! -d "${CACHE_DIR}/BOOT-INF/classes" ]; then
    log "unpacking ${EXEC_JAR##*/} -> ${CACHE_DIR}"
    rm -rf "$CACHE_DIR" && mkdir -p "$CACHE_DIR"
    unzip -q "$EXEC_JAR" -d "$CACHE_DIR"
fi
CP="${CACHE_DIR}/BOOT-INF/classes:${CACHE_DIR}/BOOT-INF/lib/*"
TOOL="${ROOT}/helper/prod/assets/AssetIssueTool.java"
[ -f "$TOOL" ] || die "tool not found: $TOOL"

log "chain=$SERVER_NET url=$L1_URL command=$CMD"
exec env \
    L1_URL="$L1_URL" \
    SERVER_NET="$SERVER_NET" \
    ISSUER_SIGNERS="${ISSUER_SIGNERS:-}" \
    ISSUER_M="${ISSUER_M:-1}" \
    VALIDATOR_KEYSTORE_PASSWORD_FILE="${VALIDATOR_KEYSTORE_PASSWORD_FILE:-}" \
    java -cp "$CP" "$TOOL" "$WALLET" "$@"
