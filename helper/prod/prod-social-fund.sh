#!/usr/bin/env bash
# prod-social-fund.sh — fund the L1 SOCIAL chain and make the socialeu server
# pair validators, driven by an exported PQ wallet (v1.json format).
#
# Flow (L1-social never mints bc in genesis; funds arrive ONLY as a vault
# peg-in from L0, chainId SOCIAL — see layers.md §5 and SocialL1Params):
#   preflight : read-only balance gate on the L0 (aborts before ANY send)
#   split     : ensure the wallet owns an exact AMOUNT sat self-UTXO on L0
#   pegin     : lock that UTXO to the vault for chainId SOCIAL (beneficiary =
#               the wallet pubkey) via L0 processPegIn
#   stake     : wait for the socialeu nodes to mint, then stakeDeposit +
#               activateValidator on every SOCIAL_URLS node (needs API_KEY)
#
# Env:
#   WALLET       exported PQ key json (default /home/jcui/validators/v1.json)
#                or an encrypted validator keystore (+ VALIDATOR_KEYSTORE_PASSWORD_FILE)
#   VAULT_PUBKEY optional legacy single-key vault pubkey; leave unset so the
#                tool pays the vaultScriptHex published by L0 getBridgeInfo
#                (required for the production per-chain 2-of-3 P2SH vault)
#   AMOUNT_BIG   amount in BIG   (default 1000000 = 1m BIG = 1e12 sat)
#   L0_URL       L0 API          (default https://eu1.bigtangle.org)
#   SOCIAL_URLS  space-separated L1 SOCIAL APIs
#                (default https://socialeu1.bigtangle.org https://socialeu2.bigtangle.org)
#   API_KEY      X-Api-Key for stake/activate (required for `stake`)
#   CHAIN_ID     peg-in target chain id (default SOCIAL; e.g. ordermatch)
#
# Prereqs on the deployed nodes:
#   - L0 eu1/eu2 run with bridge enabled and the chain's vault configured
#     (BRIDGE_VAULT_PUBKEYS + BRIDGE_VAULT_M + optional BRIDGE_VAULT_PRIKEYS for
#     the production 2-of-3 P2SH vault, see prod.sh) so processPegIn validates
#     the lock.
#   - L1 socialeu1/2 run with POS_VALIDATOR_KEY=<wallet key> + the same
#     BRIDGE_VAULT_PUBKEYS/BRIDGE_VAULT_M + ANCHOR_L0_URL=<L0_URL>
#     (prod-social.sh) so the PegInWatcher mints the wrapped amount to the
#     beneficiary.
#
# Usage:
#   prod-social-fund.sh check            preflight gate (read-only)
#   prod-social-fund.sh split            exact-amount self-UTXO
#   prod-social-fund.sh pegin            vault lock for SOCIAL
#   prod-social-fund.sh give <toBase58> <sat>        plain L0 transfer
#   prod-social-fund.sh stakenode <url> <pubkeyHex> <sat>  stake one node
#   prod-social-fund.sh waitmint <url> <pubkeyHex> <sat> [secs]
#                                        wait for the L1 mint only (no stake)
#   prod-social-fund.sh stake            stake + activate the validators
#   prod-social-fund.sh burn <url> <blockHash> <index> <memo>  OP_RETURN one output (fee-free chain)
#   prod-social-fund.sh run              check -> split -> pegin -> stake
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOL_DIR="$(cd "$(dirname "$0")" && pwd)/social"
WALLET="${WALLET:-/home/jcui/validators/v1.json}"
AMOUNT_BIG="${AMOUNT_BIG:-1000000}"
L0_URL="${L0_URL:-https://eu1.bigtangle.org}"
SOCIAL_URLS="${SOCIAL_URLS:-https://socialeu1.bigtangle.org https://socialeu2.bigtangle.org}"
API_KEY="${API_KEY:-}"

log() { echo "[social-fund] $*"; }
die() { echo "[social-fund] FAIL: $*" >&2; exit 1; }

[ -f "$WALLET" ] || die "wallet $WALLET not found"
command -v jq >/dev/null 2>&1 || die "jq required"
command -v python3 >/dev/null 2>&1 || die "python3 required"

keytype="$(jq -r '.keys[0].keyType // .keyType' "$WALLET")"
case "$keytype" in
    PQ) ;;
    PQ-SEED) [ -n "${VALIDATOR_KEYSTORE_PASSWORD_FILE:-}" ] \
        || die "keystore wallet needs VALIDATOR_KEYSTORE_PASSWORD_FILE (see keys/validators/validatorpass.sh)" ;;
    *) die "wallet keyType=$keytype — only PQ wallets / PQ-SEED keystores supported" ;;
esac

# 1 BIG = 10^6 satoshis (NetworkParameters.BIGT_AI_DECIMAL).
AMOUNT_SAT="$(python3 -c "print(int($AMOUNT_BIG) * 10**6)")"
log "wallet=$WALLET amount=${AMOUNT_BIG} BIG = ${AMOUNT_SAT} sat"
log "L0=$L0_URL"
log "SOCIAL_URLS=$SOCIAL_URLS"
[ -n "$API_KEY" ] || log "WARN: API_KEY unset — stake/activate will fail"

EXEC_JAR="$(ls "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
[ -n "$EXEC_JAR" ] || die "no layer0-server exec jar at layer0-server/target/ (run: mvn -q package -DskipTests)"
CACHE="${TMPDIR:-/tmp}/bigtangle-social-fund/cp"
if [ ! -d "${CACHE}/BOOT-INF/classes" ]; then
    log "unpacking ${EXEC_JAR##*/} -> ${CACHE}"
    rm -rf "$(dirname "$CACHE")" && mkdir -p "$(dirname "$CACHE")"
    unzip -q "$EXEC_JAR" -d "$CACHE"
fi
CP="${CACHE}/BOOT-INF/classes:${CACHE}/BOOT-INF/lib/*"
TOOL="${TOOL_DIR}/SocialFundTool.java"

run_tool() { # extra args appended after the wallet path
    L0_URL="$L0_URL" SOCIAL_URLS="$SOCIAL_URLS" API_KEY="$API_KEY" BENEFICIARY_PUBKEY="${BENEFICIARY_PUBKEY:-}" \
        CHAIN_ID="${CHAIN_ID:-SOCIAL}" \
        VAULT_PUBKEY="${VAULT_PUBKEY:-}" VALIDATOR_KEYSTORE_PASSWORD_FILE="${VALIDATOR_KEYSTORE_PASSWORD_FILE:-}" \
        java -cp "$CP" "$TOOL" "$WALLET" "$@"
}

case "${1:-run}" in
    check)
        log "preflight gate (no funds moved)"
        run_tool preflight "$AMOUNT_SAT"
        ;;
    split)
        run_tool split "$AMOUNT_SAT"
        ;;
    pegin)
        run_tool pegin "$AMOUNT_SAT"
        ;;
    give) # give <toBase58> <sat>
        [ -n "${2:-}" ] && [ -n "${3:-}" ] || die "usage: prod-social-fund.sh give <toBase58> <sat>"
        run_tool give "${2}" "${3}"
        ;;
    stakenode) # stakenode <url> <pubkeyHex> <sat>
        [ -n "${2:-}" ] && [ -n "${3:-}" ] && [ -n "${4:-}" ] || die "usage: prod-social-fund.sh stakenode <url> <pubkeyHex> <sat>"
        run_tool stakenode "${2}" "${3}" "${4}"
        ;;
    waitmint) # waitmint <url> <pubkeyHex> <sat> [secs]
        [ -n "${2:-}" ] && [ -n "${3:-}" ] && [ -n "${4:-}" ] \
            || die "usage: prod-social-fund.sh waitmint <url> <pubkeyHex> <sat> [secs]"
        run_tool waitmint "${2}" "${3}" "${4}" "${5:-1800}"
        ;;
    stake)
        run_tool stake "$AMOUNT_SAT"
        ;;
    burn) # burn <url> <blockHash> <index> <memo>
        [ -n "${2:-}" ] && [ -n "${3:-}" ] && [ -n "${4:-}" ] && [ -n "${5:-}" ] \
            || die "usage: prod-social-fund.sh burn <url> <blockHash> <index> <memo>"
        run_tool burn "${2}" "${3}" "${4}" "${5}"
        ;;
    run)
        log "phase 1/4 preflight"
        run_tool preflight "$AMOUNT_SAT"
        log "phase 2/4 split"
        run_tool split "$AMOUNT_SAT"
        log "phase 3/4 pegin"
        run_tool pegin "$AMOUNT_SAT"
        log "phase 4/4 stake+activate"
        run_tool stake "$AMOUNT_SAT"
        log "done — verify with https://${SOCIAL_URLS%% *}/getValidators"
        ;;
    *)
        sed -n '2,26p' "$0" | sed 's/^# \{0,1\}//'
        exit 1
        ;;
esac
