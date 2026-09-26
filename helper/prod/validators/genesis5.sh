#!/usr/bin/env bash
# genesis5.sh — drive the 5-validator genesis layout (genesis5.env) through the
# production deploy scripts, with the password-protected keystores from
# /home/jcui/keys/validators wired in.
#
# The plaintext per-validator passwords are materialized into a temp dir for the
# duration of the run and deleted on exit (never kept next to the keystores).
#
# Usage:
#   genesis5.sh <l0|order|social|all> <up|reset|status|nodes|logs|down|up-one> [args]
#
#   l0     → helper/prod/prod.sh        (chain L0, 5 validators, genesis CSV)
#   order  → helper/prod/prod-order.sh  (chain ordermatch, 5 validators + genesis CSV)
#   social → helper/prod/prod-social.sh (chain SOCIAL, 5 validators; no reset — see reset.md)
#   all reset --yes   → l0 reset, then order reset (social is never reset)
#
# Env:
#   IMAGE_TAG          required for mutating commands (default: the KEYTOOL_IMAGE tag)
#   GENESIS_VALUE_SAT  per-validator genesis funding (default 1e9; genesis5.env)
#   VALIDATORS_DIR     keystore dir (default /home/jcui/keys/validators)
#   MASTER_PASSWORD_FILE / PASSWORD_FILE  master password file (else validatorpass prompts)
#
# Prereqs: DNS A records for the eu4/eu5, ordereu4/5, socialeu3/4/5 advertised
# domains; run createkeypass.sh once (validatorpass.sh is invoked here).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "${HERE}/../../.." && pwd)"
# shellcheck source=genesis5.env
. "${HERE}/genesis5.env"

log() { echo "[genesis5] $*"; }
die() { echo "[genesis5] FAIL: $*" >&2; exit 1; }

[ $# -ge 2 ] || { sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
TARGET="$1"; shift

# Default IMAGE_TAG to the tag of the validator-tool image.
if [ -z "${IMAGE_TAG:-}" ]; then
    IMAGE_TAG="${KEYTOOL_IMAGE##*:}"
fi
export IMAGE_TAG

# Temp dirs holding the transient plaintext passwords for this run.
GV_TMPS=()
cleanup() { local d; for d in "${GV_TMPS[@]:-}"; do [ -n "$d" ] && rm -rf "$d"; done; }
trap cleanup EXIT

# ── genpassword materialization ───────────────────────────────────────────
materialize() { # $1=chain — decrypt its passwords into a fresh temp dir, source CSVs
    local chain="$1" tmp args
    tmp="$(mktemp -d)"; chmod 700 "$tmp"; GV_TMPS+=("$tmp")
    args=(--chains "$chain" --count 5 --dir "$VALIDATORS_DIR" --out-dir "$tmp"
          --tool-image "$KEYTOOL_IMAGE" --check)
    if [ -n "${PASSWORD_FILE:-${MASTER_PASSWORD_FILE:-}}" ]; then
        args+=(--password-file "${PASSWORD_FILE:-$MASTER_PASSWORD_FILE}")
    fi
    "${VALIDATORS_DIR}/validatorpass.sh" "${args[@]}" >&2
    # shellcheck disable=SC1090
    . "$tmp/validatorpass.env"
    GV_PASS_LIST="$(eval "printf '%s' \"\${POS_VALIDATOR_KEY_PASSWORD_FILES_${chain^^}}\"")"
}

# ── genesis CSVs from the public validator record ─────────────────────────
# address,pubkey,value — pubkey-keyed (matches GenesisOutput.csv); byte-
# identical on every host because it is generated from the same pubkeys.env.
build_genesis_csv() { # $1=chain → path
    local chain="$1"
    local out="$VALIDATORS_DIR/genesis-${chain}.csv" i pub
    [ -f "$VALIDATORS_DIR/pubkeys.env" ] || die "missing $VALIDATORS_DIR/pubkeys.env — run createkeypass.sh"
    {
        echo 'address,pubkey,value'
        for i in 0 1 2 3 4; do
            pub="$(sed -n "s/^VALIDATOR_${chain^^}-${i}_PUBKEY=//p" "$VALIDATORS_DIR/pubkeys.env" | head -1)"
            [ -n "$pub" ] || die "no pubkey for ${chain}-${i} in pubkeys.env"
            printf ',%s,%s\n' "$pub" "$GENESIS_VALUE_SAT"
        done
    } > "$out"
    chmod 644 "$out"
    log "wrote $out (5 validators × ${GENESIS_VALUE_SAT} sat)"
    printf '%s' "$out"
}

require_keystores() { # $1=chain — at rest: keystore + encrypted password only
    local chain="$1" i
    for i in 0 1 2 3 4; do
        [ -f "$VALIDATORS_DIR/${chain}-${i}-keystore.json" ] || die "missing ${chain}-${i}-keystore.json"
        [ -f "$VALIDATORS_DIR/${chain}-${i}-pass.enc" ] || die "missing ${chain}-${i}-pass.enc"
    done
}

run_l0() {
    require_keystores l0
    materialize l0
    export L0_HOSTS L0_ADVERTISED L0_API_PORTS L0_GOSSIP_PORTS \
        L0_PEER_UDP_PORTS L0_PEER_TCP_PORTS
    export PG_CONTAINERS="$L0_PG_CONTAINERS"
    export POS_VALIDATOR_KEYFILES="$(keyfiles_of l0)"
    export POS_VALIDATOR_KEY_PASSWORD_FILES="$GV_PASS_LIST"
    export GENESIS_CSV="$(build_genesis_csv l0)"
    "${ROOT}/helper/prod/prod.sh" "$@"
}

run_order() {
    require_keystores order
    materialize order
    export ORDER_HOSTS ORDER_ADVERTISED ORDER_PORTS ORDER_CONTAINERS ORDER_DB_NAMES \
        ORDER_PEER_UDP_PORTS ORDER_PEER_TCP_PORTS ORDER_GOSSIP_PORTS
    export PG_CONTAINERS="$ORDER_PG_CONTAINERS"
    export POS_VALIDATOR_KEYFILES="$(keyfiles_of order)"
    export POS_VALIDATOR_KEY_PASSWORD_FILES="$GV_PASS_LIST"
    export ORDER_GENESIS_CSV="$(build_genesis_csv order)"
    "${ROOT}/helper/prod/prod-order.sh" "$@"
}

run_social() {
    require_keystores social
    materialize social
    export SOCIAL_HOSTS SOCIAL_ADVERTISED SOCIAL_PORTS SOCIAL_CONTAINERS SOCIAL_DB_NAMES \
        SOCIAL_GOSSIP_PORTS SOCIAL_PROPOSE_ENABLED
    export PG_CONTAINERS="$SOCIAL_PG_CONTAINERS"
    export POS_VALIDATOR_KEYFILES="$(keyfiles_of social)"
    export POS_VALIDATOR_KEY_PASSWORD_FILES="$GV_PASS_LIST"
    "${ROOT}/helper/prod/prod-social.sh" "$@"
}

case "$TARGET" in
    l0) run_l0 "$@" ;;
    order) run_order "$@" ;;
    social) run_social "$@" ;;
    all)
        [ "${1:-}" = "reset" ] || die "all supports only 'reset --yes'"
        [ "${2:-}" = "--yes" ] || die "all reset needs --yes (destructive: wipes L0 + ordermatch DBs and purges their Kafka topics)"
        log "L0 reset (5 validators)…"
        run_l0 reset --yes
        log "ORDER reset (5 validators)…"
        run_order reset --yes
        ;;
    *) die "unknown target '$TARGET' (l0|order|social|all)" ;;
esac
