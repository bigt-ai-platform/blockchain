#!/usr/bin/env bash
# prod-order-reset.sh — reset the production L1 ORDER chain while carrying over
# EVERY confirmed unspent output and EVERY token creation.
#
# What is preserved:
#   1. BIG: delegated to `prod-order.sh reset --yes`, which snapshots the BIG
#      ledger and replays it into the fresh ORDER genesis (ORDER_RESET_CARRYOVER=1).
#   2. All non-BIG tokens: a pre-reset snapshot of the latest confirmed token
#      creation block (full TokenInfo metadata + multisign set) and the exact
#      confirmed/unspent outputs (tokenid, scriptBytes, amount) is written to
#      ORDER_RESET_SNAPSHOT_DIR before anything is destroyed.
#   3. After the reset chain has an active validator, OrderTokenCarryoverTool
#      recreates each token as an index-0 TOKEN_CREATION block (parents before
#      children) with exactly the old UTXO distribution as tx0 outputs, signed
#      by the issuer tokenid key + one domain-authority key; it waits for each
#      token to confirm so dependent domain tokens get the new block hash.
#   4. Verification compares the exact non-BIG UTXO multiset (tokenid,
#      scriptBytes, amount) before and after.
#
# Usage:
#   helper/prod/prod-order-reset.sh reset --yes [--stake] [--dry-run]
#   helper/prod/prod-order-reset.sh snapshot
#   helper/prod/prod-order-reset.sh carryover [--snapshot-dir DIR]
#   helper/prod/prod-order-reset.sh verify    [--snapshot-dir DIR]
#   helper/prod/prod-order-reset.sh local-test [prod|test] [--snapshot-dir DIR]
#   helper/prod/prod-order-reset.sh prod          # = local-test prod
#   helper/prod/prod-order-reset.sh test          # = local-test test (default)
#   helper/prod/prod-order-reset.sh               # = local-test test (default)
#   helper/prod/prod-order-reset.sh local-test-down
#
# Input parameter / source:
#   `prod` (source=prod): read the live PRODUCTION ORDER snapshot READ-ONLY
#     (token creations + exact non-BIG UTXOs + confirmed BIG ledger), then
#     start ONE local l1-order-server from the local/new build with a fresh
#     genesis carrying that snapshot over. Nothing on production is changed.
#   `test` (default, source=test): use a local snapshot directory instead of
#     touching production. With --snapshot-dir DIR it reuses that snapshot;
#     with no snapshot it runs an empty local smoke test (fresh local chain,
#     local validator funded through the genesis carryover CSV).
#   The long form is `local-test --source prod|test` (or ORDER_RESET_SOURCE).
#   Existing `reset` remains the destructive PRODUCTION command and still
#   requires --yes.
#
# Required env (same as prod-order.sh for the reset step):
#   IMAGE_TAG                       pinned l1-order-server image tag
#   SERVER_APIKEY                   node API key (or inherited from live containers)
#   GENESIS_VALIDATORS              bootstrap validator list (or inherited live)
#   ORDER_RESET_SIGNER_KEYS         CSV of PQ key specs: plain wallet.json or
#                                   keystore.json[:passfile]. Must cover every
#                                   tokenid key, every domain authority (root
#                                   domain permission key and/or parent domain
#                                   token signers), and the fee key unless
#                                   ORDER_RESET_FEE_KEY is set. Key files are
#                                   read locally; never embedded in the repo.
#   ORDER_RESET_FEE_KEY             optional CSVs of key specs for the BIG fee
#                                   wallet (needs >= tokenCount * ORDER_FEE_DEFAULT)
#
# Optional env:
#   ORDER_RESET_SNAPSHOT_DIR        snapshot root (default helper/prod/order-reset-snapshots)
#   ORDER_RESET_STAKE_AFTER          auto (default: run genesis5.sh order stake when
#                                   the topology matches genesis5.env), true/false
#   ORDER_RESET_STAKE_CMD            custom staking command (overrides genesis5.sh)
#   ORDER_RESET_CHAIN_WAIT_SEC       post-reset wait for a confirmed beacon (default 900)
#   ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC  per-token confirmation wait (default 1800)
#   ORDER_RESET_VERIFY_SEC           final UTXO verification wait (default 600)
#   ORDER_RESET_TOOL_CACHE           unpacked exec-jar cache dir (default /tmp/bigt-ai-order-reset-tool)
#   ORDER_FEE_DEFAULT                ORDER fee in sat (default 1000)
#   ORDER_RESET_LOCAL_PORT           local test node API port (default 18086)
#   ORDER_RESET_LOCAL_PG_PORT        local test postgres port (default 55433)
#   ORDER_RESET_LOCAL_PG_CONTAINER   local test postgres container (default order-reset-local-pg)
#   ORDER_RESET_LOCAL_DB             local test database (default ordermatch_reset_local)
#   ORDER_RESET_LOCAL_JAR            local l1-order exec jar (default newest target jar;
#                                   ORDER_RESET_BUILD=1 forces mvn package first)
#   ORDER_RESET_LOCAL_VALIDATOR_KEYFILE  wallet JSON with seed+pubkey for the single
#                                   local validator (default helper/test/wallet/l1-validator.json)
#   ORDER_RESET_LOCAL_FUND_SAT       extra BIG in the local genesis carryover for that
#                                   local validator/fee wallet (default 100000000000)
#   ORDER_RESET_LOCAL_KEEP           keep the local node running after the test (default 1)
#   ORDER_HOSTS / ORDER_ADVERTISED / ORDER_CONTAINERS / ORDER_DB_NAMES /
#   PG_CONTAINERS or ORDER_PG_CONTAINERS, DB_USERNAME, DB_PASSWORD, SERVER_NET,
#   SSH_USER, SSH_OPTS, JUMP_HOST ... same meanings as prod-order.sh.
#
# Safety:
#   - `reset` requires --yes; snapshot + signer/domain/fee preflight run BEFORE
#     the destructive `prod-order.sh reset`.
#   - Snapshot directories are retained on any failure; `carryover` is
#     idempotent and can be re-run after staking.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
TOPO_ENV="${TOPOLOGY_ENV:-${PROD_DIR}/topology.env}"
[ -f "$TOPO_ENV" ] || { echo "[prod-order-reset] missing production topology file: $TOPO_ENV" >&2; exit 1; }
# shellcheck disable=SC1090
. "$TOPO_ENV"

log() { echo "[prod-order-reset] $*"; }
warn() { echo "[prod-order-reset] WARN: $*" >&2; }
die() { echo "[prod-order-reset] FAIL: $*" >&2; exit 1; }

# ── topology (mirrors prod-order.sh so node0 DB access matches) ───────────
SSH_USER="${SSH_USER:-root}"
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
ORDER_HOSTS="${ORDER_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai,s1001.bigt.ai,s2001.bigt.ai}"
ORDER_ADVERTISED="${ORDER_ADVERTISED:-ordereu1.bigtangle.org,ordereu2.bigtangle.org,ordereu3.bigtangle.org,ordereu4.bigtangle.org,ordereu5.bigtangle.org}"
ORDER_IMAGE="${ORDER_IMAGE:-ghcr.io/bigt-ai-platform/l1-order-server}"
IMAGE_TAG="${IMAGE_TAG:-}"
ORDER_PORT="${ORDER_PORT:-8086}"
CONTAINER="${CONTAINER:-l1-order-server}"
ORDER_PORTS="${ORDER_PORTS:-8086,8086,8087,8088,8087}"
ORDER_CONTAINERS="${ORDER_CONTAINERS:-l1-order-server,l1-order-server,l1-order-server-2,l1-order-server-1,l1-order-server-1}"
ORDER_DB_NAMES="${ORDER_DB_NAMES:-}"
ORDER_PEER_UDP="${ORDER_PEER_UDP:-30517}"
ORDER_PEER_TCP="${ORDER_PEER_TCP:-30518}"
ORDER_GOSSIP="${ORDER_GOSSIP:-9295}"
ORDER_PEER_UDP_PORTS="${ORDER_PEER_UDP_PORTS:-30517,30517,30717,30917,30717}"
ORDER_PEER_TCP_PORTS="${ORDER_PEER_TCP_PORTS:-30518,30518,30718,30918,30718}"
ORDER_GOSSIP_PORTS="${ORDER_GOSSIP_PORTS:-9295,9295,9297,9297,9296}"
ORDER_BIND="${ORDER_BIND:-0.0.0.0}"
CADDY_SITES_DIR="${CADDY_SITES_DIR:-/etc/caddy/Caddyfile.d}"
SERVER_NET="${SERVER_NET:-Mainnet}"
DB_NAME="${DB_NAME:-ordermatch}"
DB_PORT="${DB_PORT:-5432}"
DB_USERNAME="${DB_USERNAME:-root}"
DB_PASSWORD="${DB_PASSWORD:-test1234}"
PG_CONTAINERS="${PG_CONTAINERS:-${ORDER_PG_CONTAINERS:-}}"
ORDER_FEE_DEFAULT="${ORDER_FEE_DEFAULT:-1000}"
ORDER_CHAIN_ID="${ORDER_CHAIN_ID:-ordermatch}"
ORDER_RESET_SNAPSHOT_DIR="${ORDER_RESET_SNAPSHOT_DIR:-${PROD_DIR}/order-reset-snapshots}"
ORDER_RESET_SIGNER_KEYS="${ORDER_RESET_SIGNER_KEYS:-}"
ORDER_RESET_FEE_KEY="${ORDER_RESET_FEE_KEY:-}"
ORDER_RESET_STAKE_AFTER="${ORDER_RESET_STAKE_AFTER:-auto}"
ORDER_RESET_STAKE_CMD="${ORDER_RESET_STAKE_CMD:-}"
ORDER_RESET_CHAIN_WAIT_SEC="${ORDER_RESET_CHAIN_WAIT_SEC:-900}"
ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC="${ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC:-1800}"
ORDER_RESET_VERIFY_SEC="${ORDER_RESET_VERIFY_SEC:-600}"
ORDER_RESET_TOOL_CACHE="${ORDER_RESET_TOOL_CACHE:-/tmp/bigt-ai-order-reset-tool}"
ALLOW_TOKEN_SNAPSHOT_DIVERGENCE="${ALLOW_TOKEN_SNAPSHOT_DIVERGENCE:-false}"
ORDER_VALIDATOR_ENV_DIR="${ORDER_VALIDATOR_ENV_DIR:-/home/jcui/keys/validators}"

# ── local test-node knobs ──────────────────────────────────────────────────
PG_MODE="${PG_MODE:-remote}"          # remote | local
ORDER_RESET_SOURCE="${ORDER_RESET_SOURCE:-test}"
SOURCE="${SOURCE:-$ORDER_RESET_SOURCE}"
ORDER_RESET_LOCAL_PORT="${ORDER_RESET_LOCAL_PORT:-18086}"
ORDER_RESET_LOCAL_GOSSIP_PORT="${ORDER_RESET_LOCAL_GOSSIP_PORT:-19295}"
ORDER_RESET_LOCAL_PEER_UDP="${ORDER_RESET_LOCAL_PEER_UDP:-31517}"
ORDER_RESET_LOCAL_PEER_TCP="${ORDER_RESET_LOCAL_PEER_TCP:-31518}"
ORDER_RESET_LOCAL_PG_CONTAINER="${ORDER_RESET_LOCAL_PG_CONTAINER:-order-reset-local-pg}"
ORDER_RESET_LOCAL_PG_PORT="${ORDER_RESET_LOCAL_PG_PORT:-55433}"
ORDER_RESET_LOCAL_DB="${ORDER_RESET_LOCAL_DB:-ordermatch_reset_local}"
ORDER_RESET_LOCAL_JAR="${ORDER_RESET_LOCAL_JAR:-}"
ORDER_RESET_LOCAL_VALIDATOR_KEYFILE="${ORDER_RESET_LOCAL_VALIDATOR_KEYFILE:-${ROOT}/helper/test/wallet/l1-validator.json}"
ORDER_RESET_LOCAL_FUND_SAT="${ORDER_RESET_LOCAL_FUND_SAT:-100000000000}"
ORDER_RESET_LOCAL_KEEP="${ORDER_RESET_LOCAL_KEEP:-1}"
ORDER_RESET_LOCAL_SLOT_MS="${ORDER_RESET_LOCAL_SLOT_MS:-12000}"
LOCAL_PG_CONTAINER="$ORDER_RESET_LOCAL_PG_CONTAINER"
LOCAL_PG_PORT="$ORDER_RESET_LOCAL_PG_PORT"
LOCAL_ACTIVE_DB="$ORDER_RESET_LOCAL_DB"

IFS=',' read -ra HOSTS <<< "$ORDER_HOSTS"
IFS=',' read -ra ADVS <<< "$ORDER_ADVERTISED"
[ "${#HOSTS[@]}" -ge 1 ] || die "ORDER_HOSTS is empty"
[ "${#HOSTS[@]}" -eq "${#ADVS[@]}" ] || die "ORDER_HOSTS and ORDER_ADVERTISED length mismatch"
read_csv() {
    local __n="$1" __raw="$2"
    if [ -n "$__raw" ]; then IFS=',' read -ra "$__n" <<< "$__raw"; else eval "$__n=()"; fi
}
read_csv APORTS "$ORDER_PORTS"
read_csv CNAMES "$ORDER_CONTAINERS"
read_csv DBNS "$ORDER_DB_NAMES"
read_csv GUDP "$ORDER_PEER_UDP_PORTS"
read_csv GTCP "$ORDER_PEER_TCP_PORTS"
read_csv GGOSSIP "$ORDER_GOSSIP_PORTS"
[ "${#APORTS[@]}" -eq 0 ] || [ "${#APORTS[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_PORTS must match ORDER_HOSTS"
[ "${#CNAMES[@]}" -eq 0 ] || [ "${#CNAMES[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_CONTAINERS must match ORDER_HOSTS"
[ "${#DBNS[@]}" -eq 0 ] || [ "${#DBNS[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_DB_NAMES must match ORDER_HOSTS"
PGCS=()
if [ -n "$PG_CONTAINERS" ]; then
    IFS=',' read -ra PGCS <<< "$PG_CONTAINERS"
    [ "${#PGCS[@]}" -eq "${#HOSTS[@]}" ] || die "PG_CONTAINERS must match ORDER_HOSTS"
fi
for i in "${!HOSTS[@]}"; do
    fst_host="${HOSTS[$i]}" first_idx=-1
    for ((k2=0;k2<${#HOSTS[@]};k2++)); do
        if [ "${HOSTS[$k2]}" = "$fst_host" ]; then first_idx="$k2"; break; fi
    done
    occ=$(( i - first_idx ))
    if [ -z "${APORTS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then APORTS[$i]="$ORDER_PORT"; else APORTS[$i]="$((ORDER_PORT + occ))"; fi
    fi
    if [ -z "${CNAMES[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then CNAMES[$i]="$CONTAINER"; else CNAMES[$i]="${CONTAINER}-${occ}"; fi
    fi
    if [ -z "${DBNS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then DBNS[$i]="$DB_NAME"; else DBNS[$i]="${DB_NAME}_${ADVS[$i]%%.*}"; fi
    fi
    if [ -z "${PGCS[$i]:-}" ]; then
        case "${HOSTS[$i]}" in
            s1001.bigt.ai) PGCS[$i]="social-pg" ;;
            s2001.bigt.ai) PGCS[$i]="l0-pg" ;;
            *) PGCS[$i]="" ;;
        esac
    fi
done

ssh_transport() {
    if [ -n "${JUMP_HOST:-}" ]; then
        echo "ssh $SSH_OPTS -J ${JUMP_HOST} -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}
map_get() {
    local entry
    local IFS=','
    for entry in $1; do
        if [ "${entry%%=*}" = "$2" ]; then printf '%s' "${entry#*=}"; return 0; fi
    done
}
ssh_user_of() {
    local u
    u="$(map_get "$SSH_USER_MAP" "$1")"
    printf '%s' "${u:-$SSH_USER}"
}
remote() {
    local host="$1"; shift
    local user cmd="$*"
    user="$(ssh_user_of "$host")"
    if [ "$user" != root ]; then
        cmd="sudo -n bash -c $(printf '%q' "$cmd")"
    fi
    # shellcheck disable=SC2086
    $(ssh_transport) "${user}@${host}" "$cmd"
}

declare -A PGC_CACHE=()
pg_container_of() {
    local idx="$1"
    if [ "$PG_MODE" = "local" ]; then printf '%s' "$LOCAL_PG_CONTAINER"; return 0; fi
    if [ -n "${PGC_CACHE[$idx]+x}" ]; then printf '%s' "${PGC_CACHE[$idx]}"; return 0; fi
    local host="${HOSTS[$idx]}" found=""
    if [ "${#PGCS[@]}" -gt 0 ] && [ -n "${PGCS[$idx]:-}" ]; then
        local want="${PGCS[$idx]}"
        # Close stdin: psql_node may be fed SQL on stdin and this probe must
        # not consume it through ssh.
        if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '$want'" </dev/null >/dev/null 2>&1; then
            found="$want"
        fi
    else
        found="$(remote "$host" "docker ps --format '{{.Names}} {{.Image}}' | awk '\$2 ~ /postgres/ {print \$1; exit}'" </dev/null 2>/dev/null || true)"
    fi
    PGC_CACHE[$idx]="$found"
    printf '%s' "$found"
}

# psql_node IDX — SQL on stdin, pipe-delimited unaligned rows on stdout
psql_node() {
    local idx="$1"
    local host="${HOSTS[$idx]}" pgc
    if [ "$PG_MODE" = "local" ]; then
        docker exec -i -e PGPORT="$LOCAL_PG_PORT" "$LOCAL_PG_CONTAINER" \
            psql -p "$LOCAL_PG_PORT" -U "$DB_USERNAME" -d "$LOCAL_ACTIVE_DB" \
            -A -F '|' -t -v ON_ERROR_STOP=1
        return $?
    fi
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || { echo "${host}: no running postgres container found" >&2; return 1; }
    remote "$host" "docker exec -i ${pgc} psql -U '${DB_USERNAME}' -d '${DBNS[$idx]}' -A -F '|' -t -v ON_ERROR_STOP=1"
}

api_url() {
    if [ "$PG_MODE" = "local" ]; then
        printf 'http://127.0.0.1:%s' "${APORTS[0]}"
    else
        printf 'https://%s' "${ADVS[0]}"
    fi
}

# ── local postgres container helpers ──────────────────────────────────────
local_pg_ensure() {
    local name="$LOCAL_PG_CONTAINER" port="$LOCAL_PG_PORT" state
    if docker inspect "$name" >/dev/null 2>&1; then
        state="$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null || echo false)"
        if [ "$state" != "true" ]; then
            docker start "$name" >/dev/null || die "cannot start local postgres container ${name}"
        fi
    else
        log "local-test: starting postgres container ${name} on 127.0.0.1:${port}"
        docker run -d --name "$name" --network host \
            -e POSTGRES_USER="$DB_USERNAME" \
            -e POSTGRES_PASSWORD="$DB_PASSWORD" \
            -e POSTGRES_DB=postgres \
            -e PGPORT="$port" \
            postgres:16 -c port="$port" -c listen_addresses=127.0.0.1 >/dev/null \
            || die "cannot start local postgres container ${name}"
    fi
    local i
    for i in $(seq 1 40); do
        if docker exec -e PGPORT="$port" "$name" pg_isready -h 127.0.0.1 -p "$port" -U "$DB_USERNAME" >/dev/null 2>&1; then
            return 0
        fi
        sleep 2
    done
    die "local postgres ${name} on port ${port} did not become ready"
}

local_pg_recreate_db() { # $1=database
    local db="$1"
    docker exec -i -e PGPORT="$LOCAL_PG_PORT" "$LOCAL_PG_CONTAINER" \
        psql -p "$LOCAL_PG_PORT" -U "$DB_USERNAME" -d postgres -v ON_ERROR_STOP=1 >/dev/null <<SQL
DROP DATABASE IF EXISTS "${db}" WITH (FORCE);
CREATE DATABASE "${db}";
SQL
}

# write_query IDX SQL OUTFILE — tolerate a missing database/table as empty
write_query() {
    local idx="$1" sql="$2" out="$3" err
    err="$(mktemp)"
    if ! printf '%s\n' "$sql" | psql_node "$idx" > "$out" 2>"$err"; then
        if grep -qiE 'does not exist|no such (table|database)' "$err"; then
            : > "$out"
        else
            cat "$err" >&2
            rm -f "$err"
            return 1
        fi
    fi
    rm -f "$err"
}

# ── snapshot queries ──────────────────────────────────────────────────────
token_state_rows_sql() {
    cat <<'SQL'
SELECT line FROM (
  SELECT 'U|' || o.tokenid || '|' || encode(o.scriptbytes, 'hex') || '|' || encode(o.coinvalue, 'hex') AS line
  FROM outputs o
  JOIN blocks b ON b.hash = o.blockhash AND b.confirmed = true
  WHERE o.spent = false
    AND o.tokenid IS NOT NULL AND o.tokenid <> '' AND o.tokenid <> 'bc'
  UNION ALL
  SELECT 'T|' || t.tokenid || '|' || encode(t.blockhash, 'hex') || '|' || t.tokenindex::text AS line
  FROM tokens t
  WHERE t.confirmed = true
    AND t.tokenid IS NOT NULL AND t.tokenid <> '' AND t.tokenid <> 'bc'
) s
ORDER BY line;
SQL
}

token_latest_sql() {
    cat <<'SQL'
SELECT t.tokenid || '|' || encode(t.blockhash, 'hex') || '|' || t.tokenindex::text || '|' || encode(b.block, 'hex')
FROM tokens t
JOIN blocks b ON b.hash = t.blockhash
WHERE t.confirmed = true
  AND t.tokenid IS NOT NULL AND t.tokenid <> '' AND t.tokenid <> 'bc'
  AND NOT EXISTS (
      SELECT 1 FROM tokens t2
      WHERE t2.tokenid = t.tokenid
        AND t2.confirmed = true
        AND (t2.tokenindex > t.tokenindex
             OR (t2.tokenindex = t.tokenindex AND t2.blockhash > t.blockhash))
  )
ORDER BY 1;
SQL
}

token_blocks_sql() {
    cat <<'SQL'
SELECT DISTINCT t.tokenid || '|' || encode(t.blockhash, 'hex')
FROM tokens t
WHERE t.confirmed = true
  AND t.tokenid IS NOT NULL AND t.tokenid <> '' AND t.tokenid <> 'bc'
ORDER BY 1;
SQL
}

multisignaddress_sql() {
    cat <<'SQL'
SELECT m.tokenid || '|' || encode(m.blockhash, 'hex')
       || '|' || COALESCE(m.address, '')
       || '|' || COALESCE(m.pubkeyhex, '')
       || '|' || COALESCE(m.posindex, 0)::text
       || '|' || COALESCE(m.tokenholder, 0)::text
FROM multisignaddress m
WHERE EXISTS (
    SELECT 1 FROM tokens t
    WHERE t.blockhash = m.blockhash AND t.confirmed = true
)
ORDER BY 1;
SQL
}

token_utxos_sql() {
    cat <<'SQL'
SELECT o.tokenid || '|' || COALESCE(o.toaddress, '')
       || '|' || encode(o.scriptbytes, 'hex')
       || '|' || encode(o.coinvalue, 'hex')
FROM outputs o
JOIN blocks b ON b.hash = o.blockhash AND b.confirmed = true
WHERE o.spent = false
  AND o.tokenid IS NOT NULL AND o.tokenid <> '' AND o.tokenid <> 'bc'
ORDER BY 1;
SQL
}

token_utxos_nonzero_sql() {
    cat <<'SQL'
SELECT o.tokenid || '|' || encode(o.scriptbytes, 'hex') || '|' || encode(o.coinvalue, 'hex')
FROM outputs o
JOIN blocks b ON b.hash = o.blockhash AND b.confirmed = true
WHERE o.spent = false
  AND o.tokenid IS NOT NULL AND o.tokenid <> '' AND o.tokenid <> 'bc'
  AND o.coinvalue <> decode('00', 'hex')
ORDER BY 1;
SQL
}

genesis_sql() {
    cat <<'SQL'
SELECT encode(hash, 'hex')
FROM blocks
WHERE blocktype = 'BLOCKTYPE_INITIAL'
ORDER BY height ASC, inserttime ASC
LIMIT 1;
SQL
}

token_utxo_rows_file() { # $1=snapshot dir -> normalized nonzero tokenid|script|value lines
    awk -F'|' 'NF >= 4 && $4 != "00" && $4 != "" { print $1 "|" $3 "|" $4 }' "$1/token_utxos.tsv" | sort
}

token_snapshot_digest() { # $1=node-index -> sha256 or "empty"
    local idx="$1" rows err
    err="$(mktemp)"
    if ! rows="$(token_state_rows_sql | psql_node "$idx" 2>"$err")"; then
        if grep -qiE 'does not exist|no such (table|database)' "$err"; then
            rm -f "$err"; printf 'empty'; return 0
        fi
        sed -n '1,5p' "$err" >&2
        rm -f "$err"
        return 1
    fi
    rm -f "$err"
    if [ -z "$(printf '%s\n' "$rows" | sed '/^$/d')" ]; then
        printf 'empty'
    else
        printf '%s\n' "$rows" | sed '/^$/d' | sha256sum | awk '{print $1}'
    fi
}

# ── snapshot ──────────────────────────────────────────────────────────────
snapshot_tokens() { # $1=snapshot dir
    local dir="$1" i ref digest other
    mkdir -p "$dir"
    chmod 700 "$dir" 2>/dev/null || true
    log "snapshot: reading old ORDER chain state from node0 (${HOSTS[0]} ${DBNS[0]}) -> ${dir}"

    # Peer consistency: every node must agree on token metadata and the exact
    # non-BIG UTXO set before node0 becomes the carryover source.
    ref="$(token_snapshot_digest 0)" || die "cannot read old token state from ${HOSTS[0]}"
    for i in "${!HOSTS[@]}"; do
        [ "$i" -eq 0 ] && continue
        other="$(token_snapshot_digest "$i")" || die "cannot read token state from ${HOSTS[$i]}"
        if [ "$other" != "$ref" ]; then
            if [ "$ALLOW_TOKEN_SNAPSHOT_DIVERGENCE" = "true" ]; then
                warn "${ADVS[$i]} token state differs from ${ADVS[0]} (${other:0:12} vs ${ref:0:12}) — continuing because ALLOW_TOKEN_SNAPSHOT_DIVERGENCE=true"
            else
                die "token state on ${ADVS[$i]} differs from ${ADVS[0]} (${other:0:12} vs ${ref:0:12}) — refusing to carry over a non-canonical snapshot (set ALLOW_TOKEN_SNAPSHOT_DIVERGENCE=true to accept node0)"
            fi
        fi
    done
    log "snapshot: peer token-state digest ${ref:0:12}"

    # write_query expects SQL string, but the helpers above emit SQL on stdout;
    # run them explicitly to keep the query source single-sourced.
    write_query 0 "$(token_latest_sql)" "$dir/tokens.tsv" || die "cannot snapshot tokens"
    write_query 0 "$(token_blocks_sql)" "$dir/token_blocks.tsv" || die "cannot snapshot token blocks"
    write_query 0 "$(multisignaddress_sql)" "$dir/multisignaddress.tsv" || die "cannot snapshot token multisign addresses"
    write_query 0 "$(token_utxos_sql)" "$dir/token_utxos.tsv" || die "cannot snapshot token UTXOs"
    write_query 0 "$(genesis_sql)" "$dir/genesis.txt" || die "cannot read old genesis hash"
    sed -i '/^[[:space:]]*$/d' "$dir/genesis.txt"
    local oldgen
    oldgen="$(head -n 1 "$dir/genesis.txt" | tr -d '[:space:]')"

    sed -i '/^[[:space:]]*$/d' "$dir/tokens.tsv" "$dir/token_blocks.tsv" \
        "$dir/multisignaddress.tsv" "$dir/token_utxos.tsv"

    local ntok nutxo
    ntok="$(awk 'NF {n++} END {print n+0}' "$dir/tokens.tsv")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$dir/token_utxos.tsv")"
    if [ -z "$oldgen" ]; then
        if [ "$ntok" -gt 0 ] || [ "$nutxo" -gt 0 ]; then
            die "old genesis hash is empty but the snapshot has tokens/UTXOs — refusing reset/carryover"
        fi
        warn "old genesis hash is empty (fresh/empty chain); snapshot has no tokens"
    fi
    printf '%s\n' "$oldgen" > "$dir/genesis.txt"
    {
        echo "old_genesis=${oldgen}"
        echo "token_count=${ntok}"
        echo "token_utxo_count=${nutxo}"
        echo "peer_digest=${ref}"
        echo "created_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    } > "$dir/snapshot.env"
    {
        sha256sum "$dir/tokens.tsv" "$dir/token_blocks.tsv" "$dir/multisignaddress.tsv" \
            "$dir/token_utxos.tsv" "$dir/genesis.txt"
    } > "$dir/sha256.txt"
    log "snapshot: tokens=${ntok} non-BIG UTXOs=${nutxo} old_genesis=${oldgen:0:12}…"
}

latest_snapshot_dir() {
    local base="${ORDER_RESET_SNAPSHOT_DIR}"
    [ -d "$base" ] || return 1
    local d
    d="$(find "$base" -mindepth 1 -maxdepth 1 -type d -name '20*' -print 2>/dev/null | sort -r | while read -r x; do
        [ -f "$x/tokens.tsv" ] && [ -f "$x/genesis.txt" ] && { echo "$x"; break; }
    done)"
    [ -n "$d" ] || return 1
    printf '%s' "$d"
}

ensure_snapshot_arg() {
    if [ -n "$SNAP_DIR_ARG" ]; then
        [ -f "$SNAP_DIR_ARG/tokens.tsv" ] && [ -f "$SNAP_DIR_ARG/genesis.txt" ] \
            || die "snapshot directory is incomplete: $SNAP_DIR_ARG"
        SNAP_DIR="$SNAP_DIR_ARG"
    else
        SNAP_DIR="$(latest_snapshot_dir)" || die "no snapshot found under $ORDER_RESET_SNAPSHOT_DIR — pass --snapshot-dir DIR"
    fi
}

# ── Java carryover tool ───────────────────────────────────────────────────
prepare_tool() {
    local jar
    jar="$(ls "${ROOT}"/l1-order-server/target/l1-order-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
    [ -n "$jar" ] || die "no l1-order exec jar in l1-order-server/target/ — run: mvn -q package -DskipTests"
    local cache="$ORDER_RESET_TOOL_CACHE"
    if [ ! -d "$cache/BOOT-INF/classes" ] || [ "$jar" -nt "$cache/.exec_jar" ]; then
        log "unpacking ${jar##*/} -> ${cache}"
        rm -rf "$cache"
        mkdir -p "$cache"
        unzip -q "$jar" -d "$cache"
        touch "$cache/.exec_jar"
    fi
    TOOL_CP="${cache}/BOOT-INF/classes:${cache}/BOOT-INF/lib/*"
    TOOL_JAVA="${ROOT}/helper/prod/assets/OrderTokenCarryoverTool.java"
    [ -f "$TOOL_JAVA" ] || die "tool not found: $TOOL_JAVA"
}

run_token_tool() { # $1=mode $2=snapshot dir $3=api url
    local mode="$1" dir="$2" api="$3"
    prepare_tool
    log "token tool: ${mode} url=${api}"
    # shellcheck disable=SC2086
    env \
        L1_URL="${api}" \
        SERVER_NET="${SERVER_NET}" \
        RESET_SIGNER_KEYS="${ORDER_RESET_SIGNER_KEYS}" \
        RESET_FEE_KEY="${ORDER_RESET_FEE_KEY}" \
        NEW_GENESIS_HASH="${NEW_GENESIS_HASH:-}" \
        RESET_TOKEN_CONFIRM_TIMEOUT_SEC="${ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC}" \
        java "-Dbigtangle.fee.default=${ORDER_FEE_DEFAULT}" \
            -cp "$TOOL_CP" "$TOOL_JAVA" "$dir" "$mode"
}

preflight_tokens() { # $1=snapshot dir
    local dir="$1" ntok nutxo
    ntok="$(awk 'NF {n++} END {print n+0}' "$dir/tokens.tsv")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$dir/token_utxos.tsv")"
    if [ "$ntok" -eq 0 ] && [ "$nutxo" -eq 0 ]; then
        log "preflight: no non-BIG tokens or token UTXOs on the old chain — nothing extra to carry over"
        return 0
    fi
    [ "$ntok" -gt 0 ] || die "found ${nutxo} non-BIG UTXO(s) but no token creation metadata — refusing reset"
    [ -n "$ORDER_RESET_SIGNER_KEYS" ] \
        || die "ORDER_RESET_SIGNER_KEYS is required: this chain has ${ntok} token(s) to recreate (issuer tokenid keys + domain authority key)"
    run_token_tool preflight "$dir" "$(api_url)"
    log "preflight: token carryover plan validated against the old chain"
}

# ── post-reset helpers ────────────────────────────────────────────────────
fetch_new_genesis() { # writes new_genesis.txt into SNAP_DIR
    local h="" i err
    err="$(mktemp)"
    for i in $(seq 1 30); do
        h="$(genesis_sql | psql_node 0 2>"$err" | sed '/^$/d' | head -n 1 | tr -d '[:space:]' || true)"
        if [ -n "$h" ]; then break; fi
        sleep 2
    done
    if [ -z "$h" ]; then
        [ -s "$err" ] && sed -n '1,10p' "$err" >&2
        rm -f "$err"
        die "cannot read the new ORDER genesis hash from ${HOSTS[0]} ${DBNS[0]}"
    fi
    rm -f "$err"
    NEW_GENESIS_HASH="$h"
    printf '%s\n' "$h" > "$SNAP_DIR/new_genesis.txt"
    log "new ORDER genesis: ${h}"
}

topology_matches_genesis5() {
    local vals gh gp gc gd gpg
    vals="$(
        set +u
        # shellcheck disable=SC1091
        . "${PROD_DIR}/validators/genesis5.env"
        printf '%s\n' "$ORDER_HOSTS" "$ORDER_PORTS" "$ORDER_CONTAINERS" "$ORDER_DB_NAMES" "$ORDER_PG_CONTAINERS"
    )" || return 1
    { IFS= read -r gh; IFS= read -r gp; IFS= read -r gc; IFS= read -r gd; IFS= read -r gpg; } <<< "$vals"
    local hs ps cs ds pg
    hs="$(IFS=,; printf '%s' "${HOSTS[*]}")"
    ps="$(IFS=,; printf '%s' "${APORTS[*]}")"
    cs="$(IFS=,; printf '%s' "${CNAMES[*]}")"
    ds="$(IFS=,; printf '%s' "${DBNS[*]}")"
    pg="$(IFS=,; printf '%s' "${PGCS[*]}")"
    [ "$hs" = "$gh" ] && [ "$ps" = "$gp" ] && [ "$cs" = "$gc" ] && [ "$ds" = "$gd" ] && [ "$pg" = "$gpg" ]
}

maybe_stake() {
    local mode="$ORDER_RESET_STAKE_AFTER"
    [ "$STAKE_OPT" = true ] && mode=true
    if [ "$mode" = false ]; then
        log "stake: skipped (ORDER_RESET_STAKE_AFTER=false)"
        return 0
    fi
    if [ -n "$ORDER_RESET_STAKE_CMD" ]; then
        log "stake: running ORDER_RESET_STAKE_CMD"
        bash -c "$ORDER_RESET_STAKE_CMD" || die "ORDER_RESET_STAKE_CMD failed"
        return 0
    fi
    local helper="${PROD_DIR}/validators/genesis5.sh"
    if [ "$mode" = auto ]; then
        if [ ! -x "$helper" ] || ! topology_matches_genesis5; then
            log "stake: auto skipped (genesis5 helper absent or ORDER topology differs from genesis5.env) — stake manually, then run: $0 carryover --snapshot-dir ${SNAP_DIR}"
            return 0
        fi
        mode=true
    fi
    [ "$mode" = true ] || die "invalid ORDER_RESET_STAKE_AFTER=${mode} (use auto|true|false)"
    [ -x "$helper" ] || die "staking requested but ${helper} is not executable"
    log "stake: ${helper} order stake"
    VALIDATORS_DIR="${VALIDATORS_DIR:-${ORDER_VALIDATOR_ENV_DIR}}" "$helper" order stake || die "ORDER validator staking failed"
}

wait_for_active_chain() {
    local deadline=$(( $(date +%s) + ORDER_RESET_CHAIN_WAIT_SEC ))
    local n now
    while :; do
        n="$(printf '%s\n' "SELECT count(*) FROM blocks WHERE blocktype = 'BLOCKTYPE_BEACON' AND confirmed = true;" \
            | psql_node 0 2>/dev/null | tr -d '[:space:]' || true)"
        if [ "${n:-0}" -gt 0 ]; then
            log "chain active: confirmed beacon blocks=${n}"
            return 0
        fi
        now="$(date +%s)"
        if [ "$now" -ge "$deadline" ]; then
            warn "no confirmed BEACON block after ${ORDER_RESET_CHAIN_WAIT_SEC}s — the fresh chain has no active validator yet"
            warn "stake the validators (e.g. helper/prod/validators/genesis5.sh order stake), then resume: $0 carryover --snapshot-dir ${SNAP_DIR}"
            return 1
        fi
        sleep 10
    done
}

# ── local one-node test harness (prod snapshot -> local l1-order) ──────────
big_ledger_csv_sql() {
    cat <<SQL
SELECT COALESCE(o.toaddress, '') || ',' ||
       SUM(('x' || lpad(right(encode(o.coinvalue, 'hex'), 16), 16, '0'))::bit(64)::bigint)::text
FROM outputs o
JOIN blocks b ON b.hash = o.blockhash AND b.confirmed = true
WHERE o.spent = false
  AND o.tokenid = 'bc'
GROUP BY o.toaddress
ORDER BY o.toaddress;
SQL
}

big_skip_sql_local() {
    printf "SELECT utxoblockhash || ':' || utxoindex FROM vault WHERE chainid = '%s' ORDER BY utxoblockhash, utxoindex;\n" \
        "$ORDER_CHAIN_ID"
}

snapshot_big_for_local() { # $1=snapshot dir (uses current HOSTS/DBNS, node0)
    local dir="$1" rows
    write_query 0 "$(big_ledger_csv_sql)" "$dir/big-ledger.tsv" || die "cannot snapshot BIG ledger from ${HOSTS[0]}"
    sed -i '/^[[:space:]]*$/d' "$dir/big-ledger.tsv"
    write_query 0 "$(big_skip_sql_local)" "$dir/prod-skip.txt" || die "cannot snapshot L0 vault skip list from ${HOSTS[0]}"
    sed -i '/^[[:space:]]*$/d' "$dir/prod-skip.txt"
    rows="$(awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++; t += $2 } END { print n+0 "|" t+0 }' "$dir/big-ledger.tsv")"
    log "snapshot: BIG ledger $(cut -d'|' -f1 <<<"$rows") address(es), $(cut -d'|' -f2 <<<"$rows") sat; skip outpoints $(awk 'NF {n++} END {print n+0}' "$dir/prod-skip.txt")"
}

read_local_validator_key() { # $1=wallet/keystore json -> seed<TAB>pubkey
    python3 - "$1" <<'PY'
import json, sys
try:
    d = json.load(open(sys.argv[1]))
except Exception as e:
    sys.exit("cannot read local validator key file: %s" % e)
keys = d.get("keys")
node = None
if isinstance(keys, list) and keys:
    node = keys[0]
elif isinstance(d, dict):
    node = d
if not isinstance(node, dict):
    sys.exit("no key entry in local validator key file")
seed = (node.get("seed") or "").strip()
pub = (node.get("pubkey") or "").strip()
if not seed or not pub:
    sys.exit("local validator key file must contain plain seed and pubkey fields")
print(seed + "\t" + pub)
PY
}

resolve_local_jar() {
    if [ -n "$ORDER_RESET_LOCAL_JAR" ]; then
        [ -f "$ORDER_RESET_LOCAL_JAR" ] || die "ORDER_RESET_LOCAL_JAR does not exist: $ORDER_RESET_LOCAL_JAR"
        printf '%s' "$ORDER_RESET_LOCAL_JAR"
        return 0
    fi
    local jar
    jar="$(ls "${ROOT}"/l1-order-server/target/l1-order-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
    if [ "${ORDER_RESET_BUILD:-0}" = "1" ] || [ -z "$jar" ]; then
        local mvn_bin="${MVN_BIN:-mvn}" java_home="${JAVA_HOME:-}"
        if [ -z "$java_home" ] && [ -d /home/jcui/.local/java-25 ]; then
            java_home=/home/jcui/.local/java-25
        fi
        [ -n "$java_home" ] && export JAVA_HOME="$java_home"
        log "local-test: building l1-order-server exec jar (${mvn_bin} -q -DskipTests package -pl l1-order-server -am)"
        ( cd "$ROOT" && "$mvn_bin" -q -DskipTests package -pl l1-order-server -am ) || die "mvn package failed"
        jar="$(ls "${ROOT}"/l1-order-server/target/l1-order-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
    fi
    [ -n "$jar" ] || die "no l1-order exec jar in l1-order-server/target/ — build it or set ORDER_RESET_LOCAL_JAR"
    printf '%s' "$jar"
}

LOCAL_RUN_DIR="${ORDER_RESET_LOCAL_RUN_DIR:-${ORDER_RESET_SNAPSHOT_DIR}/.local-node}"
local_node_stop() {
    local pidfile="$LOCAL_RUN_DIR/local-node.pid" pid="" i
    if [ -f "$pidfile" ]; then
        pid="$(cat "$pidfile" 2>/dev/null || true)"
    fi
    # Fall back to the listener on our dedicated port if the pidfile is
    # missing or stale (e.g. the node was started outside the last run).
    if [ -z "$pid" ] || ! kill -0 "$pid" 2>/dev/null; then
        pid="$(pgrep -f -- "-jar .*l1-order-server-.*--server.port=${ORDER_RESET_LOCAL_PORT}( |$)" 2>/dev/null | head -n 1 || true)"
    fi
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        log "local-test: stopping local node pid ${pid}"
        kill "$pid" 2>/dev/null || true
        for i in $(seq 1 15); do
            kill -0 "$pid" 2>/dev/null || break
            sleep 1
        done
        kill -9 "$pid" 2>/dev/null || true
    fi
    rm -f "$pidfile"
}

local_node_start() { # $1=jar $2=db $3=carryover csv $4=skip file $5=validator seed $6=validator pubkey $7=api key
    local jar="$1" db="$2" carry="$3" skip="$4" vseed="$5" vpub="$6" api_key="$7"
    local log="$LOCAL_RUN_DIR/local-node.log"
    local java_bin="${JAVA_BIN:-java}"
    if ! command -v "$java_bin" >/dev/null 2>&1 && [ -x /home/jcui/.local/java-25/bin/java ]; then
        java_bin=/home/jcui/.local/java-25/bin/java
    fi
    command -v "$java_bin" >/dev/null 2>&1 || die "java not found (set JAVA_BIN)"
    mkdir -p "$LOCAL_RUN_DIR"
    local xmx="${ORDER_RESET_LOCAL_XMX:-2g}"
    local ready_min="${ORDER_RESET_LOCAL_READINESS_MIN:-120}"
    : > "$log"
    log "local-test: starting local l1-order (${jar##*/}) port=${ORDER_RESET_LOCAL_PORT} db=${db}@${LOCAL_PG_PORT}"
    env \
        POS_VALIDATOR_KEY="$vseed" \
        GENESIS_VALIDATORS="${vpub}:32000000000" \
        SERVER_APIKEY="$api_key" \
        BIGT_AI_GENESIS_L1_CARRYOVER_CSV="$carry" \
        BRIDGE_PEG_IN_SKIP_OUTPOINTS_FILE="$skip" \
        RUNKAFKASTREAM=false \
        DB_PASSWORD="$DB_PASSWORD" \
        nohup "$java_bin" \
            "-Xmx${xmx}" -XX:MaxMetaspaceSize=512m -XX:+ExitOnOutOfMemoryError \
            --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
            --add-exports java.base/java.lang=ALL-UNNAMED \
            -Dhazelcast.socket.bind.any=false \
            "-Dbigtangle.readinessTimeoutMinutes=${ready_min}" \
            "-Dbigtangle.fee.default=${ORDER_FEE_DEFAULT}" \
            "-Dbigtangle.genesis.l1CarryoverCsv=${carry}" \
            "-Dpos.warmupSlots=0" \
            "-Dpos.slotIntervalMs=${ORDER_RESET_LOCAL_SLOT_MS}" \
            -jar "$jar" \
            "--server.port=${ORDER_RESET_LOCAL_PORT}" \
            "--server.address=127.0.0.1" \
            "--server.net=${SERVER_NET}" \
            "--server.requester=" \
            "--db.hostname=127.0.0.1" \
            "--db.port=${LOCAL_PG_PORT}" \
            "--db.dbName=${db}" \
            "--db.username=${DB_USERNAME}" \
            "--db.password=${DB_PASSWORD}" \
            "--server.createtable=true" \
            "--server.runKafkaStream=false" \
            "--gossip.port=${ORDER_RESET_LOCAL_GOSSIP_PORT}" \
            "--peer.udpPort=${ORDER_RESET_LOCAL_PEER_UDP}" \
            "--peer.tcpPort=${ORDER_RESET_LOCAL_PEER_TCP}" \
            "--gossip.peers=" \
            "--pos.dutyEnabled=true" \
            "--pos.proposeEnabled=true" \
            "--pos.gossipPeers=" \
            "--service.schedule.chainlength=true" \
            "--service.schedule.blockbatch=true" \
            "--service.schedule.microbatch=true" \
            "--service.schedule.initsync=true" \
            >> "$log" 2>&1 &
    local pid=$!
    echo "$pid" > "$LOCAL_RUN_DIR/local-node.pid"
    LOCAL_NODE_PID="$pid"
    LOCAL_NODE_LOG="$log"
}

local_node_wait_api() { # $1=pid $2=log
    local pid="$1" log="$2" deadline code body
    deadline=$(( $(date +%s) + ${ORDER_RESET_LOCAL_READY_SEC:-600} ))
    while :; do
        if ! kill -0 "$pid" 2>/dev/null; then
            warn "local node exited during startup; last log lines:"
            tail -n 80 "$log" >&2 || true
            return 1
        fi
        code="$(curl -s -m 3 -o /dev/null -w '%{http_code}' "http://127.0.0.1:${ORDER_RESET_LOCAL_PORT}/" 2>/dev/null || true)"
        if [ "$code" = "200" ]; then
            body="$(curl -s -m 5 -X POST "http://127.0.0.1:${ORDER_RESET_LOCAL_PORT}/getChainNumber" \
                -H 'Content-Type: application/json' -d '{}' 2>/dev/null || true)"
            if ! printf '%s' "$body" | grep -q '"errorcode":[1-9]'; then
                log "local-test: node API is ready on http://127.0.0.1:${ORDER_RESET_LOCAL_PORT}"
                return 0
            fi
        fi
        if [ "$(date +%s)" -ge "$deadline" ]; then
            warn "local node API did not become ready within ${ORDER_RESET_LOCAL_READY_SEC:-600}s; last log lines:"
            tail -n 80 "$log" >&2 || true
            return 1
        fi
        sleep 2
    done
}

build_local_carryover_csv() { # $1=snapshot dir $2=validator pubkey $3=out file
    local dir="$1" vpub="$2" out="$3"
    {
        echo "address,pubkey,value"
        if [ -f "$dir/big-ledger.tsv" ]; then
            awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { print $1 ",," $2 }' "$dir/big-ledger.tsv"
        fi
        echo ",${vpub},${ORDER_RESET_LOCAL_FUND_SAT}"
    } > "$out"
    awk -F, 'NR > 1 && NF >= 3 { n++; t += $3 } END { print n+0 "|" t+0 }' "$out" > "${out}.stats"
}

verify_tokens() { # $1=snapshot dir
    local dir="$1" ntok nutxo deadline now new_rows old_rows new_tokens old_tokens
    ntok="$(awk 'NF {n++} END {print n+0}' "$dir/tokens.tsv")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$dir/token_utxos.tsv")"
    if [ "$ntok" -eq 0 ] && [ "$nutxo" -eq 0 ]; then
        log "verify: no non-BIG tokens to verify"
        return 0
    fi
    old_tokens="$(awk -F'|' 'NF {print $1}' "$dir/tokens.tsv" | sort -u)"
    old_rows="$(token_utxo_rows_file "$dir")"
    deadline=$(( $(date +%s) + ORDER_RESET_VERIFY_SEC ))
    log "verify: waiting up to ${ORDER_RESET_VERIFY_SEC}s for $(tok_count_from_file "$dir") token(s) and ${nutxo} non-BIG UTXO(s)"
    while :; do
        new_tokens="$(printf '%s\n' "SELECT DISTINCT tokenid FROM tokens WHERE confirmed = true AND tokenid IS NOT NULL AND tokenid <> '' AND tokenid <> 'bc' ORDER BY 1;" \
            | psql_node 0 2>/dev/null | sed '/^$/d' || true)"
        new_rows="$(token_utxos_nonzero_sql | psql_node 0 2>/dev/null | sed '/^$/d' | sort || true)"
        if [ "$new_tokens" = "$old_tokens" ] && [ "$new_rows" = "$old_rows" ]; then
            log "verify: OK — ${tok_count_from_file "$dir"} token creation(s) and exact non-BIG UTXO set preserved"
            return 0
        fi
        now="$(date +%s)"
        if [ "$now" -ge "$deadline" ]; then
            warn "verify: token state differs from snapshot after ${ORDER_RESET_VERIFY_SEC}s"
            local tmp
            tmp="$(mktemp)"
            printf '%s\n' "$new_rows" > "$tmp"
            if [ "$new_rows" != "$old_rows" ]; then
                warn "UTXO multiset differences (old/new):"
                diff -u <(printf '%s\n' "$old_rows") "$tmp" | sed -n '1,40p' >&2 || true
            fi
            if [ "$new_tokens" != "$old_tokens" ]; then
                warn "token id set differs:"
                diff -u <(printf '%s\n' "$old_tokens") <(printf '%s\n' "$new_tokens") | sed -n '1,40p' >&2 || true
            fi
            rm -f "$tmp"
            warn "snapshot retained at ${dir}; re-run after the chain catches up: $0 verify --snapshot-dir ${dir}"
            return 1
        fi
        sleep 10
    done
}

tok_count_from_file() {
    awk 'NF {n++} END {print n+0}' "$1/tokens.tsv"
}

# ── commands ──────────────────────────────────────────────────────────────
CMD="local-test"
CMD_SET=false
YES=false
DRY_RUN=false
STAKE_OPT=false
SNAP_DIR_ARG=""
usage() {
    awk 'NR > 1 { if ($0 ~ /^#/) print substr($0, 3); else exit }' "$0"
}

while [ $# -gt 0 ]; do
    case "$1" in
        snapshot|reset|carryover|verify|local-test|local-test-down)
            CMD="$1"; CMD_SET=true ;;
        prod|test)
            SOURCE="$1"
            if [ "$CMD_SET" = false ]; then CMD="local-test"; CMD_SET=true; fi
            ;;
        --source)
            shift
            [ $# -gt 0 ] || die "--source needs prod or test"
            SOURCE="$1"
            if [ "$CMD_SET" = false ]; then CMD="local-test"; CMD_SET=true; fi
            ;;
        --source=*)
            SOURCE="${1#*=}"
            if [ "$CMD_SET" = false ]; then CMD="local-test"; CMD_SET=true; fi
            ;;
        --yes|-y) YES=true ;;
        --dry-run) DRY_RUN=true ;;
        --stake) STAKE_OPT=true ;;
        --snapshot-dir)
            shift
            [ $# -gt 0 ] || die "--snapshot-dir needs a directory"
            SNAP_DIR_ARG="$1"
            ;;
        -h|--help) usage; exit 0 ;;
        *) die "unknown argument: $1 (try --help)" ;;
    esac
    shift
done
case "$SOURCE" in prod|test) ;; *) die "--source/ORDER_RESET_SOURCE must be prod or test (got '${SOURCE}')" ;; esac

cmd_snapshot() {
    if [ -n "$SNAP_DIR_ARG" ]; then
        SNAP_DIR="$SNAP_DIR_ARG"
    else
        SNAP_DIR="${ORDER_RESET_SNAPSHOT_DIR}/$(date -u +%Y%m%dT%H%M%SZ)"
    fi
    snapshot_tokens "$SNAP_DIR"
    log "snapshot complete: ${SNAP_DIR}"
}

cmd_preflight_only() {
    ensure_snapshot_arg
    preflight_tokens "$SNAP_DIR"
}

cmd_reset() {
    [ "$YES" = true ] || die "reset is destructive (drops the ordermatch databases and purges Kafka) — pass --yes to confirm"
    if [ "$DRY_RUN" = true ]; then
        # Still take a fresh snapshot + preflight so the dry run proves the
        # carryover is viable without touching the chain.
        cmd_snapshot
        preflight_tokens "$SNAP_DIR"
        log "dry-run: would run ${PROD_DIR}/prod-order.sh reset --yes with ORDER_RESET_CARRYOVER=1,"
        log "         then stake (ORDER_RESET_STAKE_AFTER=${ORDER_RESET_STAKE_AFTER}), recreate $(tok_count_from_file "$SNAP_DIR") token(s), and verify"
        return 0
    fi

    [ -n "$IMAGE_TAG" ] || die "IMAGE_TAG is unset — refusing to reset an unpinned image"
    cmd_snapshot
    preflight_tokens "$SNAP_DIR"

    log "reset: invoking ${PROD_DIR}/prod-order.sh reset --yes (BIG genesis carryover enforced)"
    ORDER_RESET_KEEP_BIG=1 ORDER_RESET_CARRYOVER=1 \
        "${PROD_DIR}/prod-order.sh" reset --yes

    fetch_new_genesis
    maybe_stake
    wait_for_active_chain || return 1

    local ntok nutxo
    ntok="$(tok_count_from_file "$SNAP_DIR")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$SNAP_DIR/token_utxos.tsv")"
    if [ "$ntok" -gt 0 ] || [ "$nutxo" -gt 0 ]; then
        run_token_tool carryover "$SNAP_DIR" "$(api_url)"
        verify_tokens "$SNAP_DIR" || return 1
    else
        log "reset: no non-BIG tokens to recreate"
    fi
    log "reset complete: BIG carried over by genesis, ${ntok} token creation(s) and ${nutxo} non-BIG UTXO(s) recreated"
    log "snapshot retained at ${SNAP_DIR}"
}

cmd_carryover() {
    ensure_snapshot_arg
    [ -f "$SNAP_DIR/new_genesis.txt" ] || fetch_new_genesis
    wait_for_active_chain || return 1
    local ntok nutxo
    ntok="$(tok_count_from_file "$SNAP_DIR")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$SNAP_DIR/token_utxos.tsv")"
    if [ "$ntok" -gt 0 ] || [ "$nutxo" -gt 0 ]; then
        run_token_tool carryover "$SNAP_DIR" "$(api_url)"
        verify_tokens "$SNAP_DIR" || return 1
    else
        log "carryover: no non-BIG tokens in ${SNAP_DIR}"
    fi
}

cmd_verify() {
    ensure_snapshot_arg
    verify_tokens "$SNAP_DIR"
}

cmd_local_test() {
    local src="$SOURCE"
    local dir
    if [ -n "$SNAP_DIR_ARG" ]; then
        dir="$SNAP_DIR_ARG"
        if [ "$src" = "test" ]; then
            [ -f "$dir/tokens.tsv" ] && [ -f "$dir/genesis.txt" ] \
                || die "test source snapshot is incomplete (need tokens.tsv + genesis.txt): $dir"
        fi
    else
        dir="${ORDER_RESET_SNAPSHOT_DIR}/local-test-${src}-$(date -u +%Y%m%dT%H%M%SZ)"
    fi
    mkdir -p "$dir"
    chmod 700 "$dir" 2>/dev/null || true
    SNAP_DIR="$dir"

    local vkfile="$ORDER_RESET_LOCAL_VALIDATOR_KEYFILE"
    [ -f "$vkfile" ] || die "local validator key file not found: $vkfile"
    local vmeta vseed vpub
    vmeta="$(read_local_validator_key "$vkfile")" || die "cannot extract seed/pubkey from ${vkfile}"
    IFS=$'\t' read -r vseed vpub <<< "$vmeta"
    [ -n "${vseed:-}" ] && [ -n "${vpub:-}" ] || die "local validator key file has empty seed/pubkey: $vkfile"

    if [ "$src" = "prod" ]; then
        log "local-test: SOURCE=prod — reading the PRODUCTION ORDER snapshot READ-ONLY (no production change)"
        snapshot_tokens "$dir"
        snapshot_big_for_local "$dir"
    else
        log "local-test: SOURCE=test — using a local snapshot (no production access)"
        if [ ! -f "$dir/tokens.tsv" ]; then
            : > "$dir/tokens.tsv"
            : > "$dir/token_blocks.tsv"
            : > "$dir/multisignaddress.tsv"
            : > "$dir/token_utxos.tsv"
            printf '' > "$dir/genesis.txt"
            {
                echo "old_genesis="
                echo "token_count=0"
                echo "token_utxo_count=0"
                echo "peer_digest=empty"
                echo "created_utc=$(date -u +%Y%m%dT%H%M%SZ)"
            } > "$dir/snapshot.env"
        fi
        for f in token_blocks.tsv multisignaddress.tsv token_utxos.tsv genesis.txt; do
            [ -f "$dir/$f" ] || : > "$dir/$f"
        done
        [ -f "$dir/big-ledger.tsv" ] || : > "$dir/big-ledger.tsv"
        [ -f "$dir/prod-skip.txt" ] || : > "$dir/prod-skip.txt"
    fi

    # Local test signers: root-domain key is the committed test key matching
    # MainNetParams.permissionDomainname; user-supplied tokenid/domain keys are
    # appended. The local validator wallet is also the default fee wallet
    # because it is funded in the local-only genesis carryover below.
    local root_key="${ROOT}/helper/test/wallet/genesis-wallet.json"
    if [ -n "$ORDER_RESET_SIGNER_KEYS" ]; then
        case ",${ORDER_RESET_SIGNER_KEYS}," in
            *",${root_key},"*) ;;
            *) ORDER_RESET_SIGNER_KEYS="${ORDER_RESET_SIGNER_KEYS},${root_key}" ;;
        esac
    elif [ -f "$root_key" ]; then
        ORDER_RESET_SIGNER_KEYS="$root_key"
    fi
    case ",${ORDER_RESET_SIGNER_KEYS}," in
        *",${vkfile},"*) ;;
        *) ORDER_RESET_SIGNER_KEYS="${ORDER_RESET_SIGNER_KEYS:+${ORDER_RESET_SIGNER_KEYS},}${vkfile}" ;;
    esac
    [ -n "$ORDER_RESET_FEE_KEY" ] || ORDER_RESET_FEE_KEY="$vkfile"

    local carry="$dir/local-genesis-carryover.csv"
    local local_skip="$dir/local-peg-in-skip.txt"
    build_local_carryover_csv "$dir" "$vpub" "$carry"
    {
        echo "# LOCAL TEST ONLY — prod ORDER peg-in skip list"
        [ -f "$dir/prod-skip.txt" ] && cat "$dir/prod-skip.txt"
    } > "$local_skip"
    local cstats
    cstats="$(cat "${carry}.stats" 2>/dev/null || echo '0|0')"
    log "local-test: local genesis carryover: $(cut -d'|' -f1 <<<"$cstats") BIG output(s), $(cut -d'|' -f2 <<<"$cstats") sat (includes local validator/fee funding ${ORDER_RESET_LOCAL_FUND_SAT} sat)"

    local_pg_ensure
    local_node_stop
    local_pg_recreate_db "$ORDER_RESET_LOCAL_DB"

    PG_MODE=local
    LOCAL_ACTIVE_DB="$ORDER_RESET_LOCAL_DB"
    HOSTS=("local")
    ADVS=("127.0.0.1")
    APORTS=("$ORDER_RESET_LOCAL_PORT")
    CNAMES=("local-order-reset-node")
    DBNS=("$ORDER_RESET_LOCAL_DB")
    PGCS=("$LOCAL_PG_CONTAINER")
    PGC_CACHE=()

    local jar
    jar="$(resolve_local_jar)" || return 1
    local local_apikey="${ORDER_RESET_LOCAL_APIKEY:-local-${ORDER_RESET_LOCAL_PORT}-$(date +%s)-${RANDOM}}"
    local_node_start "$jar" "$ORDER_RESET_LOCAL_DB" "$carry" "$local_skip" "$vseed" "$vpub" "$local_apikey" || return 1
    local_node_wait_api "$LOCAL_NODE_PID" "$LOCAL_NODE_LOG" || return 1

    NEW_GENESIS_HASH=""
    fetch_new_genesis || return 1
    wait_for_active_chain || {
        warn "local node log: ${LOCAL_NODE_LOG} (last 80 lines):"
        tail -n 80 "$LOCAL_NODE_LOG" >&2 || true
        return 1
    }

    local ntok nutxo
    ntok="$(tok_count_from_file "$dir")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$dir/token_utxos.tsv")"
    if [ "$ntok" -gt 0 ] || [ "$nutxo" -gt 0 ]; then
        [ -n "$ORDER_RESET_SIGNER_KEYS" ] \
            || die "local-test: ${ntok} token(s) in snapshot but no signer keys — set ORDER_RESET_SIGNER_KEYS"
        run_token_tool preflight "$dir" "$(api_url)" || return 1
        run_token_tool carryover "$dir" "$(api_url)" || return 1
        verify_tokens "$dir" || return 1
    else
        log "local-test: no non-BIG tokens in snapshot — chain/reset smoke test only"
    fi

    {
        echo "source=${src}"
        echo "snapshot_dir=${dir}"
        echo "local_api=http://127.0.0.1:${ORDER_RESET_LOCAL_PORT}"
        echo "local_api_key=${local_apikey}"
        echo "local_db=${ORDER_RESET_LOCAL_DB}"
        echo "local_pg_container=${LOCAL_PG_CONTAINER}"
        echo "local_pg_port=${LOCAL_PG_PORT}"
        echo "local_jar=${jar}"
        echo "local_validator_pubkey=${vpub}"
        echo "local_node_pid=${LOCAL_NODE_PID:-}"
        echo "local_node_log=${LOCAL_NODE_LOG:-}"
        echo "new_genesis=${NEW_GENESIS_HASH:-}"
        echo "token_count=${ntok}"
        echo "token_utxo_count=${nutxo}"
    } > "$dir/local-test.env"
    chmod 600 "$dir/local-test.env" 2>/dev/null || true

    log "local-test PASS (source=${src}): ${ntok} token(s), ${nutxo} non-BIG UTXO(s)"
    log "local-test: api=$(api_url) db=${ORDER_RESET_LOCAL_DB}@${LOCAL_PG_PORT} snapshot=${dir}"
    log "local-test: node log=${LOCAL_NODE_LOG}; stop/cleanup: $0 local-test-down"
    if [ "$ORDER_RESET_LOCAL_KEEP" = "0" ]; then
        local_node_stop
    fi
}

cmd_local_test_down() {
    local_node_stop
    if docker inspect "$LOCAL_PG_CONTAINER" >/dev/null 2>&1; then
        docker exec -i -e PGPORT="$LOCAL_PG_PORT" "$LOCAL_PG_CONTAINER" \
            psql -p "$LOCAL_PG_PORT" -U "$DB_USERNAME" -d postgres -v ON_ERROR_STOP=1 >/dev/null 2>&1 <<SQL || true
DROP DATABASE IF EXISTS "${ORDER_RESET_LOCAL_DB}" WITH (FORCE);
SQL
        if [ "${ORDER_RESET_LOCAL_REMOVE_PG:-0}" = "1" ]; then
            docker rm -f "$LOCAL_PG_CONTAINER" >/dev/null 2>&1 || true
            log "local-test-down: removed postgres container ${LOCAL_PG_CONTAINER}"
        fi
    fi
    log "local-test-down: stopped local node and dropped database ${ORDER_RESET_LOCAL_DB} (snapshots retained)"
}

case "$CMD" in
    snapshot) cmd_snapshot ;;
    reset) cmd_reset ;;
    carryover) cmd_carryover ;;
    verify) cmd_verify ;;
    local-test) cmd_local_test ;;
    local-test-down) cmd_local_test_down ;;
    *) die "unknown command: $CMD" ;;
esac
