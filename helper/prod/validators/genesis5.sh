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
#   order  → helper/prod/prod-order.sh  (chain ordermatch, 5 validators; funded by L0 peg-in)
#   social → helper/prod/prod-social.sh (chain SOCIAL, 5 validators; funded by L0 peg-in)
#   <chain> stake  → stakeDeposit + activateValidator for the chain's 5 validators
#                    (post-genesis; uses pubkeys.env + the on-host SERVER_APIKEY)
#   all reset --yes   → l0 reset, then order reset, then social reset
#
# Env:
#   IMAGE_TAG          required for mutating commands (up, up-one, reset) —
#                      never inherited from KEYTOOL_IMAGE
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

SSH_KEY="${SSH_KEY:-${HOME}/.ssh/oraclevpc.key}"
SSH_USER="${SSH_USER:-root}"
SSH=(ssh -o StrictHostKeyChecking=no -o ConnectTimeout=10 -o BatchMode=yes -i "$SSH_KEY")
STAKE_AMOUNT="${STAKE_AMOUNT:-32000000000}"

[ $# -ge 2 ] || { sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
TARGET="$1"; shift
CMD="${1:-}"

# The target image must be pinned explicitly for anything that changes a
# chain. KEYTOOL_IMAGE pins the keystore tool, not the server being deployed;
# deriving IMAGE_TAG from it deployed the wrong server version.
require_explicit_image_tag() {
    [ -n "${IMAGE_TAG:-}" ] \
        || die "IMAGE_TAG is unset — refusing mutating ${TARGET} ${CMD}; set IMAGE_TAG=<version> explicitly (the KEYTOOL_IMAGE tag is not inherited)"
}
case "$CMD" in
    up | up-one | reset) require_explicit_image_tag ;;
esac

# One authenticated POST to a node's local API (the API key is read from that
# node's own container so it never crosses to the workstation).
api_curl() { # $1=host $2=container $3=port $4=path $5=json-body
    "${SSH[@]}" "${SSH_USER}@$1" "bash -s" <<REMOTE
key=\$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' '$2' 2>/dev/null | sed -n 's/^SERVER_APIKEY=//p' | head -1)
curl -sS -m 20 -X POST "http://127.0.0.1:$3$4" -H 'Content-Type: application/json' -H "X-Api-Key: \$key" -d '$5'
REMOTE
}

chain_hosts() { case "$1" in l0) echo "$L0_HOSTS" ;; order) echo "$ORDER_HOSTS" ;; social) echo "$SOCIAL_HOSTS" ;; esac; }
chain_ports() { case "$1" in l0) echo "$L0_API_PORTS" ;; order) echo "$ORDER_PORTS" ;; social) echo "$SOCIAL_PORTS" ;; esac; }
# Container names are derived the same way prod*.sh derive them (first node on a
# host = base, later co-located nodes = base-<occ>).
chain_containers() {
    local base hosts_csv="$2" i k first occ out="" h=()
    case "$1" in
        l0) base="l0-server"; [ -n "${L0_CONTAINERS:-}" ] && { echo "$L0_CONTAINERS"; return; } ;;
        order) base="l1-order-server"; [ -n "${ORDER_CONTAINERS:-}" ] && { echo "$ORDER_CONTAINERS"; return; } ;;
        social) base="l1-social-server"; [ -n "${SOCIAL_CONTAINERS:-}" ] && { echo "$SOCIAL_CONTAINERS"; return; } ;;
    esac
    IFS=',' read -ra h <<< "$hosts_csv"
    for i in "${!h[@]}"; do
        first=-1; for k in "${!h[@]}"; do [ "${h[$k]}" = "${h[$i]}" ] && { first=$k; break; }; done
        occ=$(( i - first ))
        if [ "$occ" -eq 0 ]; then out="${out:+$out,}$base"; else out="${out:+$out,}$base-$occ"; fi
    done
    printf '%s' "$out"
}

# Stake + activate every validator of a chain (post-genesis bootstrap). Each
# node signs the stake with its own staged keystore; this only supplies the
# pubkey and the on-host API key. Waits for the genesis-funded balance first.
stake_chain() {
    local chain="$1" hosts ports conts i host port cname pub hash bal
    hosts="$(chain_hosts "$chain")"; ports="$(chain_ports "$chain")"; conts="$(chain_containers "$chain" "$hosts")"
    local h=() p=() c=() only=()
    IFS=',' read -ra h <<< "$hosts"; IFS=',' read -ra p <<< "$ports"; IFS=',' read -ra c <<< "$conts"
    [ -n "${STAKE_ONLY:-}" ] && IFS=',' read -ra only <<< "$STAKE_ONLY"
    in_only() { [ "${#only[@]}" -eq 0 ] && return 0; local x; for x in "${only[@]}"; do [ "$x" = "$1" ] && return 0; done; return 1; }
    log "staking/activating ${#h[@]} ${chain} validators (stake=${STAKE_AMOUNT} sat)"
    for i in "${!h[@]}"; do
        in_only "$i" || continue
        host="${h[$i]}"; port="${p[$i]}"; cname="${c[$i]}"
        pub="$(sed -n "s/^VALIDATOR_${chain^^}-${i}_PUBKEY=//p" "$VALIDATORS_DIR/pubkeys.env" | head -1)"
        hash="$(sed -n "s/^VALIDATOR_${chain^^}-${i}_PUBKEY_HASH=//p" "$VALIDATORS_DIR/pubkeys.env" | head -1)"
        [ -n "$pub" ] && [ -n "$hash" ] || die "no pubkey/hash for ${chain}-${i} in pubkeys.env"

        log "${chain}-${i} (${host} ${cname}:${port}): waiting for genesis balance >= ${STAKE_AMOUNT}"
        bal=0
        for _ in $(seq 1 100); do
            bal="$(api_curl "$host" "$cname" "$port" /getBalances "[\"$hash\"]" \
                | python3 -c 'import sys,json,base64
try: d=json.load(sys.stdin)
except Exception: print(0); sys.exit(0)
t=0
for u in d.get("outputs") or []:
    v=(u or {}).get("value") or {}
    if isinstance(v,dict) and base64.b64decode(v.get("tokenid") or "")==b"\xbc": t+=int(v.get("value") or 0)
print(t)' 2>/dev/null || echo 0)"
            [ "${bal:-0}" -ge "$STAKE_AMOUNT" ] && break
            sleep 6
        done
        [ "${bal:-0}" -ge "$STAKE_AMOUNT" ] || die "${chain}-${i}: genesis balance never reached ${STAKE_AMOUNT} (have ${bal:-0}) — not staking"
        log "${chain}-${i}: balance=${bal}; stakeDeposit"
        api_curl "$host" "$cname" "$port" /stakeDeposit "{\"pubkey\":\"$pub\",\"amount\":\"$STAKE_AMOUNT\"}"
        echo
        sleep 4
        log "${chain}-${i}: activateValidator"
        api_curl "$host" "$cname" "$port" /activateValidator "{\"pubkey\":\"$pub\",\"epoch\":0}"
        echo
        sleep 4
    done

    log "verifying validator count"
    for i in "${!h[@]}"; do
        in_only "$i" || continue
        n="$(api_curl "${h[$i]}" "${c[$i]}" "${p[$i]}" /getValidators '{}' \
            | python3 -c 'import sys,json
try: d=json.load(sys.stdin)
except Exception: print(-1); sys.exit(0)
t=d.get("text") or d.get("validators")
try:
    t=json.loads(t) if isinstance(t,str) else t
    t=(t or {}).get("validators") if isinstance(t,dict) else t
    print(len(t) if t is not None else -1)
except Exception: print(-1)' 2>/dev/null || echo -1)"
        echo "  ${chain}-${i} (${h[$i]}): validators=${n}"
        [ "${n:-0}" -ge "${#h[@]}" ] || log "WARN ${chain}-${i}: validators=${n} < ${#h[@]} (may need another epoch)"
    done
}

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

# ── L0 genesis CSV from the public validator record ─────────────────────────
# address,pubkey,value — pubkey-keyed (matches GenesisOutput.csv); byte-
# identical on every host because it is generated from the same pubkeys.env.
# L0 only: L1 genesis mints no BIG (L1 validators are funded by peg-in).
build_genesis_csv() { # $1=chain → path
    local chain="$1"
    [ "$chain" = l0 ] || die "genesis CSV is L0-only (got ${chain})"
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
    log "wrote $out (5 validators × ${GENESIS_VALUE_SAT} sat)" >&2
    printf '%s' "$out"
}

# Genesis validators: the bootstrap set that may author the FIRST beacon on
# every chain. Written as genesis stake rows and committed to the genesis hash,
# so the list must be identical on every node of the chain.
genesis_validators_of() { # $1=chain → "<pubkey>:<amountRaw>,..."
    local chain="$1" i pub out=""
    for i in 0 1 2 3 4; do
        pub="$(sed -n "s/^VALIDATOR_${chain^^}-${i}_PUBKEY=//p" "$VALIDATORS_DIR/pubkeys.env" | head -1)"
        [ -n "$pub" ] || die "no pubkey for ${chain}-${i} in pubkeys.env"
        out="${out:+${out},}${pub}:${STAKE_AMOUNT}"
    done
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
    export L0_HOSTS L0_ADVERTISED L0_API_PORTS L0_CONTAINERS L0_DB_NAMES \
        L0_GOSSIP_PORTS L0_PEER_UDP_PORTS L0_PEER_TCP_PORTS
    export PG_CONTAINERS="$L0_PG_CONTAINERS"
    export POS_VALIDATOR_KEYFILES="$(keyfiles_of l0)"
    export POS_VALIDATOR_KEY_PASSWORD_FILES="$GV_PASS_LIST"
    export GENESIS_CSV="$(build_genesis_csv l0)"
    export GENESIS_VALIDATORS="$(genesis_validators_of l0)"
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
    export GENESIS_VALIDATORS="$(genesis_validators_of order)"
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
    export GENESIS_VALIDATORS="$(genesis_validators_of social)"
    "${ROOT}/helper/prod/prod-social.sh" "$@"
}

case "$TARGET" in
    l0) if [ "${1:-}" = stake ]; then stake_chain l0; else run_l0 "$@"; fi ;;
    order) if [ "${1:-}" = stake ]; then stake_chain order; else run_order "$@"; fi ;;
    social) if [ "${1:-}" = stake ]; then stake_chain social; else run_social "$@"; fi ;;
    all)
        [ "${1:-}" = "reset" ] || die "all supports only 'reset --yes'"
        [ "${2:-}" = "--yes" ] || die "all reset needs --yes (destructive: wipes L0, ordermatch and SOCIAL DBs and purges their Kafka topics)"
        log "L0 reset (5 validators)…"
        run_l0 reset --yes
        log "ORDER reset (5 validators)…"
        run_order reset --yes
        log "SOCIAL reset (5 validators)…"
        run_social reset --yes
        ;;
    *) die "unknown target '$TARGET' (l0|order|social|all)" ;;
esac
