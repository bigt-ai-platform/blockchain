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
#   ORDER_HOSTS / ORDER_ADVERTISED / ORDER_CONTAINERS / ORDER_DB_NAMES /
#   PG_CONTAINERS or ORDER_PG_CONTAINERS, DB_USERNAME, DB_PASSWORD, SERVER_NET,
#   SSH_USER, SSH_OPTS, JUMP_HOST ... same meanings as prod-order.sh.
#
# Safety:
#   - `reset` requires --yes; snapshot + signer/domain/fee preflight run BEFORE
#     the destructive `prod-order.sh reset`.
#   - This script always carries the old BIG ledger over in genesis
#     (ORDER_RESET_CARRYOVER=1). With ORDER_RESET_WITH_L0=true L0 is re-cut and
#     the matching vault collateral is gone, so the carried BIG would be
#     unredeemable; that combination is refused unless
#     ORDER_L0_COLLATERAL_PRESERVED=true confirms the L0 vault/lock records
#     really were preserved.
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
ORDER_RESET_WITH_L0="${ORDER_RESET_WITH_L0:-false}"
ORDER_L0_COLLATERAL_PRESERVED="${ORDER_L0_COLLATERAL_PRESERVED:-false}"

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
    if [ -n "${PGC_CACHE[$idx]+x}" ]; then printf '%s' "${PGC_CACHE[$idx]}"; return 0; fi
    local host="${HOSTS[$idx]}" found=""
    if [ "${#PGCS[@]}" -gt 0 ] && [ -n "${PGCS[$idx]:-}" ]; then
        local want="${PGCS[$idx]}"
        if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '$want'" >/dev/null 2>&1; then
            found="$want"
        fi
    else
        found="$(remote "$host" "docker ps --format '{{.Names}} {{.Image}}' | awk '\$2 ~ /postgres/ {print \$1; exit}'" 2>/dev/null || true)"
    fi
    PGC_CACHE[$idx]="$found"
    printf '%s' "$found"
}

# psql_node IDX — SQL on stdin, pipe-delimited unaligned rows on stdout
psql_node() {
    local idx="$1" host="${HOSTS[$idx]}" pgc
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || { echo "${host}: no running postgres container found" >&2; return 1; }
    remote "$host" "docker exec -i ${pgc} psql -U '${DB_USERNAME}' -d '${DBNS[$idx]}' -A -F '|' -t -v ON_ERROR_STOP=1"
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
  WHERE o.confirmed = true
    AND o.spent = false
    AND o.tokenid IS NOT NULL AND o.tokenid <> '' AND o.tokenid <> 'bc'
  UNION ALL
  SELECT 'T|' || t.tokenid || '|' || encode(t.blockhash, 'hex') || '|' || t.tokenindex::text AS line
  FROM tokens t
  WHERE t.confirmed = true
    AND t.tokenid IS NOT NULL AND t.tokenid <> '' AND t.tokenid <> 'bc'
  UNION ALL
  SELECT 'M|' || m.tokenid || '|' || encode(m.blockhash, 'hex')
         || '|' || COALESCE(m.address, '')
         || '|' || COALESCE(m.pubkeyhex, '')
         || '|' || COALESCE(m.posindex, 0)::text
         || '|' || COALESCE(m.tokenholder, 0)::text AS line
  FROM multisignaddress m
  WHERE EXISTS (
      SELECT 1 FROM tokens t
      WHERE t.blockhash = m.blockhash AND t.confirmed = true
  )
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
WHERE o.confirmed = true
  AND o.spent = false
  AND o.tokenid IS NOT NULL AND o.tokenid <> '' AND o.tokenid <> 'bc'
ORDER BY 1;
SQL
}

token_utxos_nonzero_sql() {
    cat <<'SQL'
SELECT o.tokenid || '|' || encode(o.scriptbytes, 'hex') || '|' || encode(o.coinvalue, 'hex')
FROM outputs o
WHERE o.confirmed = true
  AND o.spent = false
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
    run_token_tool preflight "$dir" "https://${ADVS[0]}"
    log "preflight: token carryover plan validated against the old chain"
}

# ── post-reset helpers ────────────────────────────────────────────────────
read_live_genesis() {
    local h="" i
    for i in $(seq 1 30); do
        h="$(genesis_sql | psql_node 0 2>/dev/null | sed '/^$/d' | head -n 1 | tr -d '[:space:]' || true)"
        [ -n "$h" ] && break
        sleep 2
    done
    printf '%s' "$h"
}

fetch_new_genesis() { # writes new_genesis.txt into SNAP_DIR
    local h
    h="$(read_live_genesis)"
    [ -n "$h" ] || die "cannot read the new ORDER genesis hash from ${HOSTS[0]} ${DBNS[0]}"
    NEW_GENESIS_HASH="$h"
    printf '%s\n' "$h" > "$SNAP_DIR/new_genesis.txt"
    log "new ORDER genesis: ${h}"
}

ensure_new_genesis_current() { # fail when a recorded new_genesis.txt is from another reset
    local live recorded
    [ -f "$SNAP_DIR/new_genesis.txt" ] || { fetch_new_genesis; return 0; }
    recorded="$(tr -d '[:space:]' < "$SNAP_DIR/new_genesis.txt")"
    live="$(read_live_genesis)"
    [ -n "$live" ] || die "cannot read the live ORDER genesis hash from ${HOSTS[0]} ${DBNS[0]}"
    [ "$live" = "$recorded" ] \
        || die "snapshot new_genesis.txt (${recorded}) does not match the live ORDER genesis (${live}) — this snapshot belongs to a different reset; take a fresh snapshot before carryover"
    NEW_GENESIS_HASH="$live"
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
    log "verify: waiting up to ${ORDER_RESET_VERIFY_SEC}s for ${tok_count_from_file "$dir"} token(s) and ${nutxo} non-BIG UTXO(s)"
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
CMD="reset"
YES=false
DRY_RUN=false
STAKE_OPT=false
SNAP_DIR_ARG=""
usage() {
    sed -n '2,54p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case "$1" in
        snapshot|reset|carryover|verify) CMD="$1" ;;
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
    # C2/C3 guard (2026-12-26 review): this script only resets ORDER. With the
    # light-client bridge enabled from genesis an L1-only reset double-mints
    # carried-over locks and strands L0 anchors. Refuse before snapshot,
    # container, database or topic work.
    if [ "$ORDER_RESET_WITH_L0" != "true" ]; then
        die "reset refused: the ORDER light-client bridge is enabled from genesis. An L1-only reset double-mints carried-over locks and strands L0 anchors; reset L0 and ORDER together, update BRIDGE_BOOTSTRAP_STATES on every node, and set ORDER_RESET_WITH_L0=true to confirm."
    fi
    log "reset: ORDER_RESET_WITH_L0=true acknowledged — L0 must be re-cut together with this ORDER genesis"
    # This script enforces ORDER_RESET_CARRYOVER=1 below. A coordinated L0
    # re-cut destroys the old L0 vault collateral, so the carried BIG could
    # never be burned for release. Refuse before snapshot/preflight touches
    # anything unless the operator confirms the collateral was preserved.
    if [ "${ORDER_L0_COLLATERAL_PRESERVED:-false}" != "true" ]; then
        die "reset refused: this script always carries over the old BIG ledger (ORDER_RESET_CARRYOVER=1), but ORDER_RESET_WITH_L0=true re-cuts L0 and removes the matching vault locks, so the carried BIG would be unredeemable. Use prod-order.sh reset with ORDER_RESET_KEEP_BIG=0 for a coordinated fresh cut, or set ORDER_L0_COLLATERAL_PRESERVED=true only if the L0 vault and lock records are genuinely preserved."
    fi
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
    ORDER_RESET_KEEP_BIG=1 ORDER_RESET_CARRYOVER=1 ORDER_RESET_WITH_L0="$ORDER_RESET_WITH_L0" \
        ORDER_L0_COLLATERAL_PRESERVED="$ORDER_L0_COLLATERAL_PRESERVED" \
        "${PROD_DIR}/prod-order.sh" reset --yes

    fetch_new_genesis
    maybe_stake
    wait_for_active_chain || return 1

    local ntok nutxo
    ntok="$(tok_count_from_file "$SNAP_DIR")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$SNAP_DIR/token_utxos.tsv")"
    if [ "$ntok" -gt 0 ] || [ "$nutxo" -gt 0 ]; then
        run_token_tool carryover "$SNAP_DIR" "https://${ADVS[0]}"
        verify_tokens "$SNAP_DIR" || return 1
    else
        log "reset: no non-BIG tokens to recreate"
    fi
    log "reset complete: BIG carried over by genesis, ${ntok} token creation(s) and ${nutxo} non-BIG UTXO(s) recreated"
    log "snapshot retained at ${SNAP_DIR}"
}

cmd_carryover() {
    ensure_snapshot_arg
    ensure_new_genesis_current
    wait_for_active_chain || return 1
    local ntok nutxo
    ntok="$(tok_count_from_file "$SNAP_DIR")"
    nutxo="$(awk 'NF {n++} END {print n+0}' "$SNAP_DIR/token_utxos.tsv")"
    if [ "$ntok" -gt 0 ] || [ "$nutxo" -gt 0 ]; then
        run_token_tool carryover "$SNAP_DIR" "https://${ADVS[0]}"
        verify_tokens "$SNAP_DIR" || return 1
    else
        log "carryover: no non-BIG tokens in ${SNAP_DIR}"
    fi
}

cmd_verify() {
    ensure_snapshot_arg
    verify_tokens "$SNAP_DIR"
}

case "$CMD" in
    snapshot) cmd_snapshot ;;
    reset) cmd_reset ;;
    carryover) cmd_carryover ;;
    verify) cmd_verify ;;
    *) die "unknown command: $CMD" ;;
esac
