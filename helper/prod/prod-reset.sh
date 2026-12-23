#!/usr/bin/env bash
# prod-reset.sh — production chain reset with genesis carry-over for l1-order
# (L1 ORDER / ordermatch) or l0 (L0 settlement / layer0).
#
# Chain selection (default l1-order):
#   --chain l1-order   reset/verify the L1 ORDER chain:
#                      BIG genesis carry-over via prod-order.sh plus recreation
#                      of every confirmed non-BIG token creation and exact UTXO.
#   --chain l0         reset/verify the L0 chain:
#                      a fresh genesis minted from the exact confirmed unspent
#                      BIG ledger via GENESIS_CSV (L0 carries only BIG; it never
#                      issues tokens). L0 Kafka topics are purged by prod.sh.
#   The chain may also be given as a positional word: `prod-reset.sh l0 ...`
#   or via RESET_CHAIN / CHAIN (default l1-order).
#
# Usage:
#   helper/prod/prod-reset.sh [--chain l1-order|l0] <command> [options]
#   helper/prod/prod-reset.sh snapshot [--snapshot-dir DIR]
#   helper/prod/prod-reset.sh backup
#   helper/prod/prod-reset.sh reset --yes [--stake] [--dry-run]
#   helper/prod/prod-reset.sh carryover [--snapshot-dir DIR]
#   helper/prod/prod-reset.sh verify    [--snapshot-dir DIR]
#   helper/prod/prod-reset.sh local-test [prod|test] [--snapshot-dir DIR]
#   helper/prod/prod-reset.sh prod          # = local-test --source prod
#   helper/prod/prod-reset.sh test          # = local-test --source test (default)
#   helper/prod/prod-reset.sh               # = local-test --source test
#   helper/prod/prod-reset.sh local-test-down
#
# Local test source:
#   `prod`: read the live PRODUCTION snapshot READ-ONLY for the selected chain,
#     then start ONE local node from the newest build with a fresh genesis
#     carrying that snapshot over. Nothing on production is changed.
#   `test` (default): use a local snapshot directory instead of production.
#     With --snapshot-dir DIR it replays that snapshot; with no snapshot it runs
#     an empty local chain/reset smoke test.
#
# Required env for a production reset:
#   IMAGE_TAG                       pinned chain image tag
#   GENESIS_VALIDATORS              bootstrap validator list (<pubkey>:<amountRaw>)
#   l1-order only:
#     ORDER_RESET_SIGNER_KEYS       CSV of PQ key specs (wallet.json or
#                                   keystore.json[:passfile]) covering every
#                                   tokenid key, domain authority and fee key
#     ORDER_RESET_FEE_KEY           optional fee-wallet key spec(s)
#
# Optional env (ORDER_RESET_* names apply to both chains for compatibility):
#   RESET_CHAIN / CHAIN             l1-order (default) | l0
#   RESET_SOURCE / ORDER_RESET_SOURCE  prod | test (default test)
#   ORDER_RESET_SNAPSHOT_DIR        snapshot root (default helper/prod/reset-snapshots)
#   ORDER_RESET_STAKE_AFTER         auto (default) | true | false
#   ORDER_RESET_STAKE_CMD           custom staking command (overrides genesis5.sh)
#   ORDER_RESET_CHAIN_WAIT_SEC      post-reset wait for a confirmed beacon (900)
#   ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC  per-token confirmation wait (1800)
#   ORDER_RESET_VERIFY_SEC          post-reset BIG/token verification wait (600)
#   ORDER_RESET_TOOL_CACHE          unpacked l1-order jar cache
#   ORDER_FEE_DEFAULT               ORDER fee in sat (default 1000)
#   ALLOW_TOKEN_SNAPSHOT_DIVERGENCE / ALLOW_BIG_SNAPSHOT_DIVERGENCE
#   ALLOW_CARRYOVER_UNSAFE          allow unaddressable BIG rows to be dropped
#   ORDER_RESET_DB_BACKUP_DIR       local manifest/download root (default helper/prod/db-backups)
#   ORDER_RESET_REMOTE_BACKUP_DIR   host backup root (default /data/db-backups)
#   ORDER_RESET_DB_BACKUP_DOWNLOAD  also download dumps locally (default 0)
#   ORDER_RESET_DB_BACKUP_KEEP_REMOTE  keep host dumps (default 1)
#   ALLOW_SKIP_DB_BACKUP            skip the pre-reset database backup (unsafe)
#   ORDER_RESET_LOCAL_PORT / _GOSSIP_PORT / _PEER_UDP / _PEER_TCP
#   ORDER_RESET_LOCAL_PG_CONTAINER (order-reset-local-pg) / _PG_PORT (55433)
#   ORDER_RESET_LOCAL_DB            local test database (per-chain default)
#   ORDER_RESET_LOCAL_JAR           local exec jar (default newest chain jar;
#                                   ORDER_RESET_BUILD=1 rebuilds with Maven)
#   ORDER_RESET_LOCAL_VALIDATOR_KEYFILE  local validator wallet (default
#                                   helper/test/wallet/{l1,l0}-validator.json)
#   ORDER_RESET_LOCAL_FUND_SAT      local-only validator/fee genesis funding
#                                   (default 100000000000 sat)
#   ORDER_RESET_LOCAL_KEEP          keep local node after local-test (default 1)
#   ORDER_HOSTS / ORDER_ADVERTISED / ORDER_PORTS / ORDER_CONTAINERS /
#   ORDER_DB_NAMES / ORDER_PG_CONTAINERS for l1-order;
#   L0_HOSTS / L0_ADVERTISED / L0_API_PORTS / L0_CONTAINERS / L0_DB_NAMES /
#   L0_PG_CONTAINERS for l0; DB_USERNAME, DB_PASSWORD, SERVER_NET,
#   SSH_USER, SSH_OPTS, JUMP_HOST ... as in prod.sh / prod-order.sh.
#
# Safety:
#   - `reset` requires --yes; the snapshot and preflight run BEFORE anything
#     destructive. For production reset the FIRST step is a verified logical
#     backup of every node's database (pg_dump -Fc on the host, pg_restore -l
#     checked and sha256 recorded). L0 refuses non-BIG tokens and an empty
#     BIG ledger.
#   - Snapshot directories are retained on any failure; `carryover` is
#     idempotent and can be re-run after staking.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
TOPO_ENV="${TOPOLOGY_ENV:-${PROD_DIR}/topology.env}"
[ -f "$TOPO_ENV" ] || { echo "[prod-reset] missing production topology file: $TOPO_ENV" >&2; exit 1; }
# shellcheck disable=SC1090
. "$TOPO_ENV"

log() { echo "[prod-reset] $*"; }
warn() { echo "[prod-reset] WARN: $*" >&2; }
die() { echo "[prod-reset] FAIL: $*" >&2; exit 1; }

usage() {
    awk 'NR > 1 { if ($0 ~ /^#/) print substr($0, 3); else exit }' "$0"
}

# ── arguments / chain selection ───────────────────────────────────────────
CMD="local-test"
CMD_SET=false
YES=false
DRY_RUN=false
STAKE_OPT=false
SNAP_DIR_ARG=""
CHAIN="${CHAIN:-${RESET_CHAIN:-l1-order}}"
SOURCE="${SOURCE:-${RESET_SOURCE:-${ORDER_RESET_SOURCE:-test}}}"
while [ $# -gt 0 ]; do
    case "$1" in
        snapshot|backup|reset|carryover|verify|local-test|local-test-down)
            CMD="$1"; CMD_SET=true ;;
        l1-order|l0)
            CHAIN="$1" ;;
        prod|test)
            SOURCE="$1"
            if [ "$CMD_SET" = false ]; then CMD="local-test"; CMD_SET=true; fi
            ;;
        --chain|-c)
            shift
            [ $# -gt 0 ] || die "--chain needs l1-order or l0"
            CHAIN="$1"
            ;;
        --chain=*)
            CHAIN="${1#*=}"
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
case "$CHAIN" in
    l1-order|l0) ;;
    *) die "--chain/CHAIN must be l1-order or l0 (got '${CHAIN}')" ;;
esac
case "$SOURCE" in
    prod|test) ;;
    *) die "--source/RESET_SOURCE must be prod or test (got '${SOURCE}')" ;;
esac

# ── shared settings ───────────────────────────────────────────────────────
SSH_USER="${SSH_USER:-root}"
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
SERVER_NET="${SERVER_NET:-Mainnet}"
DB_USERNAME="${DB_USERNAME:-root}"
DB_PASSWORD="${DB_PASSWORD:-test1234}"
ORDER_FEE_DEFAULT="${ORDER_FEE_DEFAULT:-1000}"
ALLOW_TOKEN_SNAPSHOT_DIVERGENCE="${ALLOW_TOKEN_SNAPSHOT_DIVERGENCE:-false}"
ALLOW_BIG_SNAPSHOT_DIVERGENCE="${ALLOW_BIG_SNAPSHOT_DIVERGENCE:-false}"
ALLOW_CARRYOVER_UNSAFE="${ALLOW_CARRYOVER_UNSAFE:-false}"
ORDER_RESET_SNAPSHOT_DIR="${ORDER_RESET_SNAPSHOT_DIR:-${RESET_SNAPSHOT_DIR:-${PROD_DIR}/reset-snapshots}}"
ORDER_RESET_SIGNER_KEYS="${ORDER_RESET_SIGNER_KEYS:-}"
ORDER_RESET_FEE_KEY="${ORDER_RESET_FEE_KEY:-}"
ORDER_RESET_STAKE_AFTER="${ORDER_RESET_STAKE_AFTER:-auto}"
ORDER_RESET_STAKE_CMD="${ORDER_RESET_STAKE_CMD:-}"
ORDER_RESET_CHAIN_WAIT_SEC="${ORDER_RESET_CHAIN_WAIT_SEC:-900}"
ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC="${ORDER_RESET_TOKEN_CONFIRM_TIMEOUT_SEC:-1800}"
ORDER_RESET_VERIFY_SEC="${ORDER_RESET_VERIFY_SEC:-600}"
ORDER_RESET_TOOL_CACHE="${ORDER_RESET_TOOL_CACHE:-/tmp/bigt-ai-order-reset-tool}"
ORDER_VALIDATOR_ENV_DIR="${ORDER_VALIDATOR_ENV_DIR:-/home/jcui/keys/validators}"
IMAGE_TAG="${IMAGE_TAG:-}"
ORDER_RESET_DB_BACKUP_DIR="${ORDER_RESET_DB_BACKUP_DIR:-${PROD_DIR}/db-backups}"
ORDER_RESET_REMOTE_BACKUP_DIR="${ORDER_RESET_REMOTE_BACKUP_DIR:-/data/db-backups}"
ORDER_RESET_DB_BACKUP_DOWNLOAD="${ORDER_RESET_DB_BACKUP_DOWNLOAD:-0}"
ORDER_RESET_DB_BACKUP_KEEP_REMOTE="${ORDER_RESET_DB_BACKUP_KEEP_REMOTE:-1}"
ALLOW_SKIP_DB_BACKUP="${ALLOW_SKIP_DB_BACKUP:-false}"

# ── chain topology ────────────────────────────────────────────────────────
if [ "$CHAIN" = "l0" ]; then
    CHAIN_LABEL="L0"
    CHAIN_ID="L0"
    CHAIN_IMAGE="${L0_IMAGE:-ghcr.io/bigt-ai-platform/layer0-server}"
    CHAIN_HOSTS="${L0_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,hk1003.bigt.ai}"
    CHAIN_ADVERTISED="${L0_ADVERTISED:-eu1.bigtangle.org,eu2.bigtangle.org,hk1.bigtangle.org}"
    CHAIN_PORTS="${L0_API_PORTS:-}"
    CHAIN_CONTAINERS="${L0_CONTAINERS:-}"
    CHAIN_DB_NAMES="${L0_DB_NAMES:-}"
    CHAIN_PG_CONTAINERS="${L0_PG_CONTAINERS:-${PG_CONTAINERS:-}}"
    CHAIN_DEFAULT_PORT="${L0_API_PORT:-8082}"
    CHAIN_BASE_CONTAINER="${CONTAINER:-l0-server}"
    CHAIN_DEFAULT_DB="${DB_NAME:-layer0}"
    CHAIN_DB_PORT_EFFECTIVE="${DB_PORT:-5441}"
    CHAIN_DB_SUFFIX_SEP=""
    CHAIN_PG_FALLBACK="l0eu-pg"
    CHAIN_LOCAL_DEFAULT_PORT="${RESET_LOCAL_L0_PORT:-18082}"
    CHAIN_LOCAL_DEFAULT_GOSSIP="${RESET_LOCAL_L0_GOSSIP_PORT:-19195}"
    CHAIN_LOCAL_DEFAULT_PEER_UDP="${RESET_LOCAL_L0_PEER_UDP:-31317}"
    CHAIN_LOCAL_DEFAULT_PEER_TCP="${RESET_LOCAL_L0_PEER_TCP:-31318}"
    CHAIN_LOCAL_DEFAULT_DB="${RESET_LOCAL_L0_DB:-layer0_reset_local}"
    CHAIN_LOCAL_DEFAULT_VALIDATOR_KEYFILE="${RESET_LOCAL_L0_VALIDATOR_KEYFILE:-${ROOT}/helper/test/wallet/l0-validator.json}"
    CHAIN_LOCAL_JAR_GLOB="${ROOT}/layer0-server/target/layer0-server-*-exec.jar"
    CHAIN_LOCAL_JAR_MODULE="layer0-server"
else
    CHAIN_LABEL="l1-order"
    CHAIN_ID="${ORDER_CHAIN_ID:-ordermatch}"
    CHAIN_IMAGE="${ORDER_IMAGE:-ghcr.io/bigt-ai-platform/l1-order-server}"
    CHAIN_HOSTS="${ORDER_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai,s1001.bigt.ai,s2001.bigt.ai}"
    CHAIN_ADVERTISED="${ORDER_ADVERTISED:-ordereu1.bigtangle.org,ordereu2.bigtangle.org,ordereu3.bigtangle.org,ordereu4.bigtangle.org,ordereu5.bigtangle.org}"
    CHAIN_PORTS="${ORDER_PORTS:-8086,8086,8087,8088,8087}"
    CHAIN_CONTAINERS="${ORDER_CONTAINERS:-l1-order-server,l1-order-server,l1-order-server-2,l1-order-server-1,l1-order-server-1}"
    CHAIN_DB_NAMES="${ORDER_DB_NAMES:-}"
    CHAIN_PG_CONTAINERS="${PG_CONTAINERS:-${ORDER_PG_CONTAINERS:-}}"
    CHAIN_DEFAULT_PORT="${ORDER_PORT:-8086}"
    CHAIN_BASE_CONTAINER="${CONTAINER:-l1-order-server}"
    CHAIN_DEFAULT_DB="${DB_NAME:-ordermatch}"
    CHAIN_DB_PORT_EFFECTIVE="${DB_PORT:-5432}"
    CHAIN_DB_SUFFIX_SEP="_"
    CHAIN_PG_FALLBACK=""
    CHAIN_LOCAL_DEFAULT_PORT="${RESET_LOCAL_ORDER_PORT:-18086}"
    CHAIN_LOCAL_DEFAULT_GOSSIP="${RESET_LOCAL_ORDER_GOSSIP_PORT:-19295}"
    CHAIN_LOCAL_DEFAULT_PEER_UDP="${RESET_LOCAL_ORDER_PEER_UDP:-31517}"
    CHAIN_LOCAL_DEFAULT_PEER_TCP="${RESET_LOCAL_ORDER_PEER_TCP:-31518}"
    CHAIN_LOCAL_DEFAULT_DB="${RESET_LOCAL_ORDER_DB:-ordermatch_reset_local}"
    CHAIN_LOCAL_DEFAULT_VALIDATOR_KEYFILE="${RESET_LOCAL_ORDER_VALIDATOR_KEYFILE:-${ROOT}/helper/test/wallet/l1-validator.json}"
    CHAIN_LOCAL_JAR_GLOB="${ROOT}/l1-order-server/target/l1-order-server-*-exec.jar"
    CHAIN_LOCAL_JAR_MODULE="l1-order-server"
fi
ORDER_CHAIN_ID="$CHAIN_ID"

# ── local test-node knobs ──────────────────────────────────────────────────
PG_MODE="${PG_MODE:-remote}"          # remote | local
ORDER_RESET_LOCAL_PORT="${ORDER_RESET_LOCAL_PORT:-${RESET_LOCAL_PORT:-$CHAIN_LOCAL_DEFAULT_PORT}}"
ORDER_RESET_LOCAL_GOSSIP_PORT="${ORDER_RESET_LOCAL_GOSSIP_PORT:-${RESET_LOCAL_GOSSIP_PORT:-$CHAIN_LOCAL_DEFAULT_GOSSIP}}"
ORDER_RESET_LOCAL_PEER_UDP="${ORDER_RESET_LOCAL_PEER_UDP:-${RESET_LOCAL_PEER_UDP:-$CHAIN_LOCAL_DEFAULT_PEER_UDP}}"
ORDER_RESET_LOCAL_PEER_TCP="${ORDER_RESET_LOCAL_PEER_TCP:-${RESET_LOCAL_PEER_TCP:-$CHAIN_LOCAL_DEFAULT_PEER_TCP}}"
ORDER_RESET_LOCAL_PG_CONTAINER="${ORDER_RESET_LOCAL_PG_CONTAINER:-${RESET_LOCAL_PG_CONTAINER:-order-reset-local-pg}}"
ORDER_RESET_LOCAL_PG_PORT="${ORDER_RESET_LOCAL_PG_PORT:-${RESET_LOCAL_PG_PORT:-55433}}"
ORDER_RESET_LOCAL_DB="${ORDER_RESET_LOCAL_DB:-${RESET_LOCAL_DB:-$CHAIN_LOCAL_DEFAULT_DB}}"
ORDER_RESET_LOCAL_JAR="${ORDER_RESET_LOCAL_JAR:-${RESET_LOCAL_JAR:-}}"
ORDER_RESET_LOCAL_VALIDATOR_KEYFILE="${ORDER_RESET_LOCAL_VALIDATOR_KEYFILE:-${RESET_LOCAL_VALIDATOR_KEYFILE:-$CHAIN_LOCAL_DEFAULT_VALIDATOR_KEYFILE}}"
ORDER_RESET_LOCAL_FUND_SAT="${ORDER_RESET_LOCAL_FUND_SAT:-${RESET_LOCAL_FUND_SAT:-100000000000}}"
ORDER_RESET_LOCAL_KEEP="${ORDER_RESET_LOCAL_KEEP:-1}"
ORDER_RESET_LOCAL_SLOT_MS="${ORDER_RESET_LOCAL_SLOT_MS:-12000}"
LOCAL_PG_CONTAINER="$ORDER_RESET_LOCAL_PG_CONTAINER"
LOCAL_PG_PORT="$ORDER_RESET_LOCAL_PG_PORT"
LOCAL_ACTIVE_DB="$ORDER_RESET_LOCAL_DB"

# ── topology arrays ───────────────────────────────────────────────────────
IFS=',' read -ra HOSTS <<< "$CHAIN_HOSTS"
IFS=',' read -ra ADVS <<< "$CHAIN_ADVERTISED"
[ "${#HOSTS[@]}" -ge 1 ] || die "${CHAIN_LABEL} host list is empty"
[ "${#HOSTS[@]}" -eq "${#ADVS[@]}" ] || die "${CHAIN_LABEL} hosts and advertised names length mismatch"
read_csv() {
    local __n="$1" __raw="$2"
    if [ -n "$__raw" ]; then IFS=',' read -ra "$__n" <<< "$__raw"; else eval "$__n=()"; fi
}
read_csv APORTS "$CHAIN_PORTS"
read_csv CNAMES "$CHAIN_CONTAINERS"
read_csv DBNS "$CHAIN_DB_NAMES"
[ "${#APORTS[@]}" -eq 0 ] || [ "${#APORTS[@]}" -eq "${#HOSTS[@]}" ] || die "API ports must match ${CHAIN_LABEL} hosts"
[ "${#CNAMES[@]}" -eq 0 ] || [ "${#CNAMES[@]}" -eq "${#HOSTS[@]}" ] || die "containers must match ${CHAIN_LABEL} hosts"
[ "${#DBNS[@]}" -eq 0 ] || [ "${#DBNS[@]}" -eq "${#HOSTS[@]}" ] || die "database names must match ${CHAIN_LABEL} hosts"
PGCS=()
if [ -n "$CHAIN_PG_CONTAINERS" ]; then
    IFS=',' read -ra PGCS <<< "$CHAIN_PG_CONTAINERS"
    [ "${#PGCS[@]}" -eq "${#HOSTS[@]}" ] || die "postgres containers must match ${CHAIN_LABEL} hosts"
fi
for i in "${!HOSTS[@]}"; do
    fst_host="${HOSTS[$i]}" first_idx=-1
    for ((k2=0;k2<${#HOSTS[@]};k2++)); do
        if [ "${HOSTS[$k2]}" = "$fst_host" ]; then first_idx="$k2"; break; fi
    done
    occ=$(( i - first_idx ))
    if [ -z "${APORTS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then APORTS[$i]="$CHAIN_DEFAULT_PORT"; else APORTS[$i]="$((CHAIN_DEFAULT_PORT + occ))"; fi
    fi
    if [ -z "${CNAMES[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then CNAMES[$i]="$CHAIN_BASE_CONTAINER"; else CNAMES[$i]="${CHAIN_BASE_CONTAINER}-${occ}"; fi
    fi
    if [ -z "${DBNS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then DBNS[$i]="$CHAIN_DEFAULT_DB"; else DBNS[$i]="${CHAIN_DEFAULT_DB}${CHAIN_DB_SUFFIX_SEP}${ADVS[$i]%%.*}"; fi
    fi
    if [ -z "${PGCS[$i]:-}" ]; then
        if [ "$CHAIN" = "l0" ]; then
            PGCS[$i]="$CHAIN_PG_FALLBACK"
        else
            case "${HOSTS[$i]}" in
                s1001.bigt.ai) PGCS[$i]="social-pg" ;;
                s2001.bigt.ai) PGCS[$i]="l0-pg" ;;
                *) PGCS[$i]="" ;;
            esac
        fi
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

# ── production database backup (first step of a destructive reset) ────────
# Dump every node's database with pg_dump -Fc on its host, verify the archive
# with pg_restore -l, download it locally, and compare sha256. A reset must
# not drop a database until this completes for every node.
backup_prod_databases() {
    if [ "$ALLOW_SKIP_DB_BACKUP" = "true" ]; then
        warn "backup: production database backup skipped because ALLOW_SKIP_DB_BACKUP=true"
        return 0
    fi
    if [ "$ORDER_RESET_DB_BACKUP_KEEP_REMOTE" != "1" ] && [ "$ORDER_RESET_DB_BACKUP_DOWNLOAD" != "1" ]; then
        die "backup: ORDER_RESET_DB_BACKUP_KEEP_REMOTE=0 requires ORDER_RESET_DB_BACKUP_DOWNLOAD=1 (refusing to delete the only copy)"
    fi
    local ts dir manifest remote_dir idx host db pgc exists rfile rsize rsha lfile lsha any=false
    ts="$(date -u +%Y%m%dT%H%M%SZ)"
    dir="${ORDER_RESET_DB_BACKUP_DIR}/${CHAIN}-${ts}"
    mkdir -p "$dir" || die "backup: cannot create local backup dir: ${dir}"
    chmod 700 "$dir" 2>/dev/null || true
    manifest="${dir}/manifest.tsv"
    remote_dir="${ORDER_RESET_REMOTE_BACKUP_DIR}/prod-reset-${CHAIN}-${ts}"
    printf 'node\thost\tdb\tbytes\tsha256\tlocal_file\tremote_file\tstatus\n' > "$manifest"
    DB_BACKUP_DIR="$dir"
    DB_BACKUP_MANIFEST="$manifest"
    log "backup: dumping production ${CHAIN_LABEL} database(s) BEFORE any destructive step -> remote ${remote_dir}"
    for idx in "${!HOSTS[@]}"; do
        host="${HOSTS[$idx]}"
        db="${DBNS[$idx]}"
        pgc="$(pg_container_of "$idx")"
        [ -n "$pgc" ] || die "backup: ${host}: no running postgres container — refusing reset without a database backup"
        exists="$(remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -A -t -c \"SELECT 1 FROM pg_database WHERE datname='${db}';\"" </dev/null 2>/dev/null | tr -d '[:space:]' || true)"
        if [ "$exists" != "1" ]; then
            warn "backup: ${host} ${db}: database not found — nothing to back up"
            printf '%s\t%s\t%s\t-\t-\t-\t-\tabsent\n' "$idx" "$host" "$db" >> "$manifest"
            continue
        fi
        any=true
        rfile="${remote_dir}/node${idx}-${host}-${db}.dump"
        lfile="${dir}/node${idx}-${host}-${db}.dump"
        log "backup: ${host} ${db} -> pg_dump -Fc (${pgc})"
        remote "$host" "mkdir -p '${remote_dir}' && chmod 700 '${remote_dir}'" </dev/null \
            || die "backup: ${host}: cannot create remote backup dir ${remote_dir}"
        remote "$host" "umask 077; docker exec ${pgc} pg_dump -U '${DB_USERNAME}' -Fc --no-owner --no-privileges -d '${db}' > '${rfile}'" </dev/null \
            || die "backup: ${host} ${db}: pg_dump failed — refusing reset"
        remote "$host" "chmod 600 '${rfile}'" </dev/null >/dev/null 2>&1 || true
        rsize="$(remote "$host" "stat -c %s '${rfile}'" </dev/null 2>/dev/null | tr -d '[:space:]' || true)"
        if [ -z "$rsize" ] || [ "$rsize" -le 0 ]; then
            die "backup: ${host} ${db}: empty dump ${rfile} — refusing reset"
        fi
        rsha="$(remote "$host" "sha256sum '${rfile}' | awk '{print \$1}'" </dev/null 2>/dev/null | tr -d '[:space:]' || true)"
        [ -n "$rsha" ] || die "backup: ${host} ${db}: cannot read dump sha256 — refusing reset"
        remote "$host" "docker exec -i ${pgc} pg_restore -l < '${rfile}' >/dev/null" </dev/null \
            || die "backup: ${host} ${db}: pg_restore -l failed on ${rfile} — refusing reset"
        local status="verified"
        if [ "$ORDER_RESET_DB_BACKUP_DOWNLOAD" = "1" ]; then
            log "backup: downloading ${host}:${db} (${rsize} bytes) -> ${lfile}"
            remote "$host" "cat '${rfile}'" </dev/null > "$lfile" \
                || die "backup: ${host} ${db}: download of ${rfile} failed — refusing reset"
            chmod 600 "$lfile" 2>/dev/null || true
            lsha="$(sha256sum "$lfile" | awk '{print $1}')"
            [ "$lsha" = "$rsha" ] \
                || die "backup: ${host} ${db}: checksum mismatch local=${lsha} remote=${rsha} — refusing reset"
            sha256sum "$lfile" > "${lfile}.sha256"
            status="verified+downloaded"
        else
            lfile="-"
        fi
        printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
            "$idx" "$host" "$db" "$rsize" "$rsha" "$lfile" "$rfile" "$status" >> "$manifest"
        log "backup: OK ${host} ${db} sha256=${rsha} (${rsize} bytes) ${rfile}"
        if [ "$ORDER_RESET_DB_BACKUP_KEEP_REMOTE" != "1" ]; then
            remote "$host" "rm -f '${rfile}'" </dev/null >/dev/null 2>&1 \
                || warn "backup: could not remove remote copy ${host}:${rfile}"
        fi
    done
    if [ "$any" != true ]; then
        die "backup: no production ${CHAIN_LABEL} database found to back up — refusing reset"
    fi
    if [ "$ORDER_RESET_DB_BACKUP_KEEP_REMOTE" = "1" ]; then
        log "backup: host backups retained under ${remote_dir} on every host; manifest ${manifest}"
    else
        log "backup: host dumps removed after verified local download; manifest ${manifest}"
    fi
}

record_backup_manifest() { # $1=snapshot dir
    local dir="$1"
    [ -n "${DB_BACKUP_MANIFEST:-}" ] && [ -f "${DB_BACKUP_MANIFEST:-}" ] || return 0
    cp "$DB_BACKUP_MANIFEST" "$dir/db-backup-manifest.tsv" 2>/dev/null || true
    {
        echo "db_backup_dir=${DB_BACKUP_DIR}"
        echo "db_backup_manifest=${dir}/db-backup-manifest.tsv"
    } >> "$dir/snapshot.env"
    log "backup: recorded backup manifest in ${dir}/db-backup-manifest.tsv"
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
    log "snapshot: reading old ${CHAIN_LABEL} chain state from node0 (${HOSTS[0]} ${DBNS[0]}) -> ${dir}"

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

snapshot_dir_complete() { # $1=dir
    local dir="$1"
    [ -f "$dir/genesis.txt" ] || return 1
    if [ "$CHAIN" = "l0" ]; then
        [ -f "$dir/big-ledger.tsv" ]
    else
        [ -f "$dir/tokens.tsv" ]
    fi
}

latest_snapshot_dir() {
    local base="${ORDER_RESET_SNAPSHOT_DIR}"
    [ -d "$base" ] || return 1
    local d
    d="$(find "$base" -mindepth 1 -maxdepth 1 -type d -name '20*' -print 2>/dev/null | sort -r | while read -r x; do
        snapshot_dir_complete "$x" && { echo "$x"; break; }
    done)"
    [ -n "$d" ] || return 1
    printf '%s' "$d"
}

ensure_snapshot_arg() {
    if [ -n "$SNAP_DIR_ARG" ]; then
        snapshot_dir_complete "$SNAP_DIR_ARG" \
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
read_live_genesis() {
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
        return 1
    fi
    rm -f "$err"
    printf '%s' "$h"
}

fetch_new_genesis() { # writes new_genesis.txt into SNAP_DIR
    local h
    h="$(read_live_genesis)" || die "cannot read the new ${CHAIN_LABEL} genesis hash from ${HOSTS[0]} ${DBNS[0]}"
    NEW_GENESIS_HASH="$h"
    printf '%s\n' "$h" > "$SNAP_DIR/new_genesis.txt"
    log "new ${CHAIN_LABEL} genesis: ${h}"
}

ensure_new_genesis_current() { # fail when a recorded new_genesis.txt belongs to another reset
    local live recorded
    [ -f "$SNAP_DIR/new_genesis.txt" ] || { fetch_new_genesis; return 0; }
    recorded="$(tr -d '[:space:]' < "$SNAP_DIR/new_genesis.txt")"
    live="$(read_live_genesis)" || die "cannot read the live ${CHAIN_LABEL} genesis hash from ${HOSTS[0]} ${DBNS[0]}"
    [ "$live" = "$recorded" ] \
        || die "snapshot new_genesis.txt (${recorded}) does not match the live ${CHAIN_LABEL} genesis (${live}) — this snapshot belongs to a different reset; take a fresh snapshot before carryover"
    NEW_GENESIS_HASH="$live"
}

topology_matches_genesis5() {
    local vals gh gp gc gd gpg gadv
    if [ "$CHAIN" = "l0" ]; then
        vals="$(
            set +u
            # shellcheck disable=SC1091
            . "${PROD_DIR}/validators/genesis5.env"
            printf '%s\n' "$L0_HOSTS" "$L0_ADVERTISED" "$L0_API_PORTS" "$L0_CONTAINERS" "$L0_DB_NAMES" "$L0_PG_CONTAINERS"
        )" || return 1
        { IFS= read -r gh; IFS= read -r gadv; IFS= read -r gp; IFS= read -r gc; IFS= read -r gd; IFS= read -r gpg; } <<< "$vals"
        local hs as ps cs ds pg
        hs="$(IFS=,; printf '%s' "${HOSTS[*]}")"
        as="$(IFS=,; printf '%s' "${ADVS[*]}")"
        ps="$(IFS=,; printf '%s' "${APORTS[*]}")"
        cs="$(IFS=,; printf '%s' "${CNAMES[*]}")"
        ds="$(IFS=,; printf '%s' "${DBNS[*]}")"
        pg="$(IFS=,; printf '%s' "${PGCS[*]}")"
        [ "$hs" = "$gh" ] && [ "$as" = "$gadv" ] && [ "$ps" = "$gp" ] && [ "$cs" = "$gc" ] && [ "$ds" = "$gd" ] && [ "$pg" = "$gpg" ]
        return
    fi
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
    local mode="$ORDER_RESET_STAKE_AFTER" target="order"
    [ "$CHAIN" = "l0" ] && target="l0"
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
            log "stake: auto skipped (genesis5 helper absent or ${CHAIN_LABEL} topology differs from genesis5.env) — stake manually, then run: $0 --chain ${CHAIN} carryover --snapshot-dir ${SNAP_DIR}"
            return 0
        fi
        mode=true
    fi
    [ "$mode" = true ] || die "invalid ORDER_RESET_STAKE_AFTER=${mode} (use auto|true|false)"
    [ -x "$helper" ] || die "staking requested but ${helper} is not executable"
    log "stake: ${helper} ${target} stake"
    VALIDATORS_DIR="${VALIDATORS_DIR:-${ORDER_VALIDATOR_ENV_DIR}}" "$helper" "$target" stake || die "${CHAIN_LABEL} validator staking failed"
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
            warn "stake the validators (e.g. helper/prod/validators/genesis5.sh $( [ "$CHAIN" = l0 ] && echo l0 || echo order ) stake), then resume: $0 --chain ${CHAIN} carryover --snapshot-dir ${SNAP_DIR}"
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

big_ledger_digest() { # $1=node-index -> "<total> <sha256|empty>"
    local idx="$1" rows err total digest
    err="$(mktemp)"
    if ! rows="$(big_ledger_csv_sql | psql_node "$idx" 2>"$err")"; then
        if grep -qiE 'does not exist|no such (table|database)' "$err"; then
            rm -f "$err"; printf '0 empty'; return 0
        fi
        sed -n '1,5p' "$err" >&2
        rm -f "$err"
        return 1
    fi
    rm -f "$err"
    rows="$(printf '%s\n' "$rows" | sed '/^[[:space:]]*$/d')"
    total="$(printf '%s\n' "$rows" | awk -F, 'NF >= 2 && $2 ~ /^[0-9]+$/ { t += $2 } END { print t+0 }')"
    if [ -z "$rows" ]; then
        digest="empty"
    else
        digest="$(printf '%s\n' "$rows" | sha256sum | awk '{print $1}')"
    fi
    printf '%s %s' "$total" "$digest"
}

check_big_peer_digests() {
    local i ref other
    ref="$(big_ledger_digest 0)" || die "cannot read the BIG ledger from ${HOSTS[0]}"
    for i in "${!HOSTS[@]}"; do
        [ "$i" -eq 0 ] && continue
        other="$(big_ledger_digest "$i")" || die "cannot read the BIG ledger from ${HOSTS[$i]}"
        if [ "$other" != "$ref" ]; then
            if [ "$ALLOW_BIG_SNAPSHOT_DIVERGENCE" = "true" ]; then
                warn "${ADVS[$i]} BIG ledger differs from ${ADVS[0]} (${other%% *} sat vs ${ref%% *} sat) — continuing because ALLOW_BIG_SNAPSHOT_DIVERGENCE=true"
            else
                die "BIG ledger on ${ADVS[$i]} differs from ${ADVS[0]} (${other%% *} sat vs ${ref%% *} sat) — refusing a non-canonical snapshot (set ALLOW_BIG_SNAPSHOT_DIVERGENCE=true to accept ${ADVS[0]})"
            fi
        fi
    done
    BIG_PEER_DIGEST="${ref#* }"
    log "snapshot: peer BIG ledger digest ${BIG_PEER_DIGEST:0:12} (${ref%% *} sat)"
}

# Write big-ledger.tsv (address,sat) from node 0 after proving all nodes agree.
snapshot_big_ledger() { # $1=snapshot dir
    local dir="$1" raw="$1/big-ledger.raw" rows blanks
    check_big_peer_digests
    write_query 0 "$(big_ledger_csv_sql)" "$raw" || die "cannot snapshot BIG ledger from ${HOSTS[0]}"
    sed -i '/^[[:space:]]*$/d' "$raw"
    blanks="$(awk -F, 'NF >= 2 && $1 == "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++ } END { print n+0 }' "$raw")"
    if [ "$blanks" -gt 0 ]; then
        if [ "$ALLOW_CARRYOVER_UNSAFE" = "true" ]; then
            warn "${blanks} unspent BIG row(s) have no base58 address and will be dropped because ALLOW_CARRYOVER_UNSAFE=true"
        else
            die "${blanks} unspent BIG row(s) have no base58 address — a genesis carry-over cannot encode them (set ALLOW_CARRYOVER_UNSAFE=true to drop them)"
        fi
    fi
    awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { print $1 "," $2 }' "$raw" > "$dir/big-ledger.tsv"
    rm -f "$raw"
    rows="$(awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++; t += $2 } END { print n+0 "|" t+0 }' "$dir/big-ledger.tsv")"
    BIG_LEDGER_COUNT="$(cut -d'|' -f1 <<<"$rows")"
    BIG_LEDGER_TOTAL="$(cut -d'|' -f2 <<<"$rows")"
    log "snapshot: BIG ledger ${BIG_LEDGER_COUNT} address(es), ${BIG_LEDGER_TOTAL} sat"
}

build_genesis_csv_from_ledger() { # $1=big-ledger.tsv $2=out CSV
    local ledger="$1" out="$2"
    {
        echo "address,pubkey,value"
        awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { print $1 ",," $2 }' "$ledger"
    } > "$out"
}

snapshot_big_for_local() { # $1=snapshot dir (l1-order local-test prod)
    local dir="$1"
    snapshot_big_ledger "$dir"
    write_query 0 "$(big_skip_sql_local)" "$dir/prod-skip.txt" || die "cannot snapshot L0 vault skip list from ${HOSTS[0]}"
    sed -i '/^[[:space:]]*$/d' "$dir/prod-skip.txt"
    log "snapshot: skip outpoints $(awk 'NF {n++} END {print n+0}' "$dir/prod-skip.txt")"
}

snapshot_l0() { # $1=snapshot dir
    local dir="$1" oldgen token_rows
    mkdir -p "$dir"
    chmod 700 "$dir" 2>/dev/null || true
    log "snapshot: reading old L0 chain state from node0 (${HOSTS[0]} ${DBNS[0]}) -> ${dir}"
    snapshot_big_ledger "$dir"
    local terr token_rows
    terr="$(mktemp)"
    if ! token_rows="$(token_state_rows_sql | psql_node 0 2>"$terr" | sed '/^[[:space:]]*$/d')"; then
        if grep -qiE 'does not exist|no such (table|database)' "$terr"; then
            token_rows=""
        else
            sed -n '1,10p' "$terr" >&2
            rm -f "$terr"
            die "cannot verify that L0 has no non-BIG token state — refusing reset"
        fi
    fi
    rm -f "$terr"
    if [ -n "$token_rows" ]; then
        die "L0 has non-BIG token state; an L0 genesis carry-over can encode only BIG (no tokens) — refusing"
    fi
    write_query 0 "$(genesis_sql)" "$dir/genesis.txt" || die "cannot read old L0 genesis hash"
    sed -i '/^[[:space:]]*$/d' "$dir/genesis.txt"
    oldgen="$(head -n 1 "$dir/genesis.txt" | tr -d '[:space:]')"
    if [ -z "$oldgen" ] && [ "${BIG_LEDGER_COUNT:-0}" -gt 0 ]; then
        die "old L0 genesis hash is empty but the snapshot has ${BIG_LEDGER_COUNT} BIG address(es) — refusing reset/carryover"
    fi
    [ -n "$oldgen" ] || warn "old genesis hash is empty (fresh/empty L0 chain)"
    printf '%s\n' "$oldgen" > "$dir/genesis.txt"
    {
        echo "chain=l0"
        echo "old_genesis=${oldgen}"
        echo "big_address_count=${BIG_LEDGER_COUNT:-0}"
        echo "big_total_sat=${BIG_LEDGER_TOTAL:-0}"
        echo "peer_digest=${BIG_PEER_DIGEST:-empty}"
        echo "created_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    } > "$dir/snapshot.env"
    {
        sha256sum "$dir/big-ledger.tsv" "$dir/genesis.txt"
    } > "$dir/sha256.txt"
    log "snapshot: BIG addresses=${BIG_LEDGER_COUNT:-0} total=${BIG_LEDGER_TOTAL:-0} sat old_genesis=${oldgen:0:12}…"
}

# verify_big_ledger DIR — wait until every snapshot BIG address is covered.
verify_big_ledger() { # $1=snapshot dir
    local dir="$1" wantfile="$1/big-ledger.tsv" want_n want_total deadline now rows tmp below live_total
    [ -f "$wantfile" ] || die "missing BIG snapshot: $wantfile"
    want_n="$(awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++ } END { print n+0 }' "$wantfile")"
    want_total="$(awk -F, 'NF >= 2 && $2 ~ /^[0-9]+$/ { t += $2 } END { print t+0 }' "$wantfile")"
    if [ "$want_n" -eq 0 ]; then
        log "verify: no BIG ledger rows in snapshot"
        return 0
    fi
    deadline=$(( $(date +%s) + ORDER_RESET_VERIFY_SEC ))
    log "verify: waiting up to ${ORDER_RESET_VERIFY_SEC}s for ${want_n} BIG address(es), ${want_total} sat"
    while :; do
        rows="$(big_ledger_csv_sql | psql_node 0 2>/dev/null | sed '/^[[:space:]]*$/d' | sort || true)"
        tmp="$(mktemp)"
        printf '%s\n' "$rows" > "$tmp"
        live_total="$(awk -F, 'NF >= 2 && $2 ~ /^[0-9]+$/ { t += $2 } END { print t+0 }' "$tmp")"
        below="$(awk -F, '
            NR == FNR { if (NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/) want[$1] = $2 + 0; next }
            { if (NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/) got[$1] = $2 + 0 }
            END { for (a in want) if (!(a in got) || got[a] < want[a])
                      printf "  %s: was %s sat, now %s sat\n", a, want[a], (a in got ? got[a] : 0) }' \
            "$wantfile" "$tmp")"
        if [ -z "$below" ] && [ "$live_total" -ge "$want_total" ]; then
            rm -f "$tmp"
            log "verify: OK — ${want_n} BIG address(es) preserved (snapshot ${want_total} sat, live ${live_total} sat)"
            return 0
        fi
        now="$(date +%s)"
        if [ "$now" -ge "$deadline" ]; then
            warn "verify: BIG ledger below the snapshot after ${ORDER_RESET_VERIFY_SEC}s (live ${live_total} sat < ${want_total} sat)"
            [ -z "$below" ] || printf '%s\n' "$below" | sed -n '1,20p' >&2
            rm -f "$tmp"
            warn "snapshot retained at ${dir}; re-run: $0 --chain ${CHAIN} verify --snapshot-dir ${dir}"
            return 1
        fi
        rm -f "$tmp"
        sleep 10
    done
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
    # shellcheck disable=SC2086
    jar="$(ls $CHAIN_LOCAL_JAR_GLOB 2>/dev/null | sort -V | tail -1 || true)"
    if [ "${ORDER_RESET_BUILD:-0}" = "1" ] || [ -z "$jar" ]; then
        local mvn_bin="${MVN_BIN:-mvn}" java_home="${JAVA_HOME:-}"
        if [ -z "$java_home" ] && [ -d /home/jcui/.local/java-25 ]; then
            java_home=/home/jcui/.local/java-25
        fi
        [ -n "$java_home" ] && export JAVA_HOME="$java_home"
        log "local-test: building ${CHAIN_LOCAL_JAR_MODULE} exec jar (${mvn_bin} -q -DskipTests package -pl ${CHAIN_LOCAL_JAR_MODULE} -am)"
        ( cd "$ROOT" && "$mvn_bin" -q -DskipTests package -pl "$CHAIN_LOCAL_JAR_MODULE" -am ) || die "mvn package failed"
        # shellcheck disable=SC2086
        jar="$(ls $CHAIN_LOCAL_JAR_GLOB 2>/dev/null | sort -V | tail -1 || true)"
    fi
    [ -n "$jar" ] || die "no ${CHAIN_LABEL} exec jar — build ${CHAIN_LOCAL_JAR_MODULE} or set ORDER_RESET_LOCAL_JAR"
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
        pid="$(pgrep -f -- "-jar .*(l1-order|layer0)-server-.*--server.port=${ORDER_RESET_LOCAL_PORT}( |$)" 2>/dev/null | head -n 1 || true)"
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
    log "local-test: starting local ${CHAIN_LABEL} (${jar##*/}) port=${ORDER_RESET_LOCAL_PORT} db=${db}@${LOCAL_PG_PORT}"
    local -a env_args=(
        POS_VALIDATOR_KEY="$vseed"
        GENESIS_VALIDATORS="${vpub}:32000000000"
        SERVER_APIKEY="$api_key"
        RUNKAFKASTREAM=false
        DB_PASSWORD="$DB_PASSWORD"
    )
    local -a java_args=(
        "-Xmx${xmx}" -XX:MaxMetaspaceSize=512m -XX:+ExitOnOutOfMemoryError
        --add-exports java.base/sun.nio.ch=ALL-UNNAMED
        --add-exports java.base/java.lang=ALL-UNNAMED
        -Dhazelcast.socket.bind.any=false
        "-Dbigtangle.readinessTimeoutMinutes=${ready_min}"
        "-Dbigtangle.fee.default=${ORDER_FEE_DEFAULT}"
        "-Dpos.warmupSlots=0"
        "-Dpos.slotIntervalMs=${ORDER_RESET_LOCAL_SLOT_MS}"
    )
    local -a cli_args=(
        "--server.port=${ORDER_RESET_LOCAL_PORT}"
        "--server.address=127.0.0.1"
        "--server.net=${SERVER_NET}"
        "--server.requester="
        "--db.hostname=127.0.0.1"
        "--db.port=${LOCAL_PG_PORT}"
        "--db.dbName=${db}"
        "--db.username=${DB_USERNAME}"
        "--db.password=${DB_PASSWORD}"
        "--server.createtable=true"
        "--server.runKafkaStream=false"
        "--gossip.port=${ORDER_RESET_LOCAL_GOSSIP_PORT}"
        "--peer.udpPort=${ORDER_RESET_LOCAL_PEER_UDP}"
        "--peer.tcpPort=${ORDER_RESET_LOCAL_PEER_TCP}"
        "--gossip.peers="
        "--pos.dutyEnabled=true"
        "--pos.proposeEnabled=true"
        "--pos.gossipPeers="
        "--service.schedule.chainlength=true"
        "--service.schedule.blockbatch=true"
        "--service.schedule.microbatch=true"
        "--service.schedule.initsync=true"
    )
    if [ "$CHAIN" = "l0" ]; then
        java_args+=( "-Dbigtangle.genesis.csv=${carry}" )
        cli_args+=( "--server.chain=L0" "--store.domain=core" )
    else
        env_args+=(
            BIGT_AI_GENESIS_L1_CARRYOVER_CSV="$carry"
            BRIDGE_PEG_IN_SKIP_OUTPOINTS_FILE="$skip"
        )
        java_args+=( "-Dbigtangle.genesis.l1CarryoverCsv=${carry}" )
    fi
    env "${env_args[@]}" nohup "$java_bin" "${java_args[@]}" -jar "$jar" "${cli_args[@]}" \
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
cmd_snapshot() {
    if [ -n "$SNAP_DIR_ARG" ]; then
        SNAP_DIR="$SNAP_DIR_ARG"
    else
        SNAP_DIR="${ORDER_RESET_SNAPSHOT_DIR}/$(date -u +%Y%m%dT%H%M%SZ)"
    fi
    if [ "$CHAIN" = "l0" ]; then
        snapshot_l0 "$SNAP_DIR"
        local genesis_csv="$SNAP_DIR/l0-genesis-carryover.csv"
        build_genesis_csv_from_ledger "$SNAP_DIR/big-ledger.tsv" "$genesis_csv"
        sha256sum "$genesis_csv" | awk '{print $1}' > "${genesis_csv}.sha256"
        log "snapshot: L0 genesis CSV ${genesis_csv} ($(awk 'NR > 1 && NF >= 3 && $3 ~ /^[0-9]+$/ && $3+0 > 0 { n++ } END { print n+0 }' "$genesis_csv") addresses)"
    else
        snapshot_tokens "$SNAP_DIR"
    fi
    log "snapshot complete: ${SNAP_DIR}"
}

cmd_preflight_only() {
    ensure_snapshot_arg
    if [ "$CHAIN" = "l0" ]; then
        local n total
        n="$(awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++ } END { print n+0 }' "$SNAP_DIR/big-ledger.tsv")"
        total="$(awk -F, 'NF >= 2 && $2 ~ /^[0-9]+$/ { t += $2 } END { print t+0 }' "$SNAP_DIR/big-ledger.tsv")"
        [ "$n" -gt 0 ] || die "L0 snapshot has no BIG ledger rows — refusing"
        log "preflight: L0 BIG ledger ${n} address(es), ${total} sat"
    else
        preflight_tokens "$SNAP_DIR"
    fi
}

cmd_backup() {
    backup_prod_databases
    log "backup complete: ${DB_BACKUP_DIR} (manifest ${DB_BACKUP_MANIFEST})"
}

cmd_reset() {
    if [ "$CHAIN" = "l0" ]; then
        cmd_reset_l0
    else
        cmd_reset_l1_order
    fi
}

cmd_reset_l0() {
    [ "$YES" = true ] || die "reset is destructive (drops the L0 databases and purges L0 Kafka topics) — pass --yes to confirm"
    local dir
    if [ "$DRY_RUN" != true ]; then
        [ -n "$IMAGE_TAG" ] || die "IMAGE_TAG is unset — refusing to reset an unpinned image"
        # First step of a destructive reset: back up every node's database
        # and prove the dumps are readable before anything else happens.
        backup_prod_databases
    fi
    if [ -n "$SNAP_DIR_ARG" ]; then
        dir="$SNAP_DIR_ARG"
    else
        dir="${ORDER_RESET_SNAPSHOT_DIR}/$(date -u +%Y%m%dT%H%M%SZ)"
    fi
    SNAP_DIR="$dir"
    snapshot_l0 "$dir"
    record_backup_manifest "$dir"
    local genesis_csv="$dir/l0-genesis-carryover.csv" rows n total
    build_genesis_csv_from_ledger "$dir/big-ledger.tsv" "$genesis_csv"
    rows="$(awk -F, 'NR > 1 && NF >= 3 && $3 ~ /^[0-9]+$/ && $3+0 > 0 { n++; t += $3 } END { print n+0 "|" t+0 }' "$genesis_csv")"
    n="$(cut -d'|' -f1 <<<"$rows")"
    total="$(cut -d'|' -f2 <<<"$rows")"
    if [ "$n" -eq 0 ]; then
        die "refusing L0 carry-over reset: the snapshot has no unspent BIG (an empty GENESIS_CSV would fall back to the legacy genesisPub mint)"
    fi
    sha256sum "$genesis_csv" | awk '{print $1}' > "${genesis_csv}.sha256"
    if [ "$total" -lt 32000000000 ]; then
        log "WARN reset: total carried-over BIG is ${total} sat (< 32,000 BIG MIN_STAKE) — no holder can stake until funds move, so the fresh L0 may not produce its first beacon"
    fi
    if [ "$DRY_RUN" = true ]; then
        log "dry-run: would run ${PROD_DIR}/prod.sh reset --yes with GENESIS_CSV=${genesis_csv} (${n} addresses, ${total} sat),"
        log "         then wait for a confirmed L0 beacon and verify the BIG ledger"
        return 0
    fi
    log "reset: invoking ${PROD_DIR}/prod.sh reset --yes with GENESIS_CSV=${genesis_csv} (${n} addresses, ${total} sat)"
    GENESIS_CSV="$genesis_csv" "${PROD_DIR}/prod.sh" reset --yes

    fetch_new_genesis
    maybe_stake
    wait_for_active_chain || return 1
    verify_big_ledger "$dir" || return 1
    log "reset complete: L0 BIG carried over by genesis (${n} address(es), ${total} sat)"
    log "stake the L0 validators on the fresh chain (e.g. helper/prod/validators/genesis5.sh l0 stake, or add-validator.sh register --chain l0 ...)"
    log "snapshot retained at ${dir}"
}

cmd_reset_l1_order() {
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
    # First step of a destructive reset: back up every node's database and
    # prove the dumps are readable before anything else happens.
    backup_prod_databases
    cmd_snapshot
    record_backup_manifest "$SNAP_DIR"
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
    ensure_new_genesis_current
    wait_for_active_chain || return 1
    if [ "$CHAIN" = "l0" ]; then
        log "carryover: L0 has no token recreation; the genesis CSV already carried BIG"
        verify_big_ledger "$SNAP_DIR"
        return $?
    fi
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
    if [ "$CHAIN" = "l0" ]; then
        verify_big_ledger "$SNAP_DIR"
    else
        verify_tokens "$SNAP_DIR"
    fi
}

cmd_local_test() {
    local src="$SOURCE"
    local dir
    if [ -n "$SNAP_DIR_ARG" ]; then
        dir="$SNAP_DIR_ARG"
        if [ "$src" = "test" ]; then
            snapshot_dir_complete "$dir" \
                || die "test source snapshot is incomplete for ${CHAIN_LABEL}: $dir"
        fi
    else
        dir="${ORDER_RESET_SNAPSHOT_DIR}/local-test-${CHAIN}-${src}-$(date -u +%Y%m%dT%H%M%SZ)"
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
        log "local-test: SOURCE=prod — reading the PRODUCTION ${CHAIN_LABEL} snapshot READ-ONLY (no production change)"
        if [ "$CHAIN" = "l0" ]; then
            snapshot_l0 "$dir"
        else
            snapshot_tokens "$dir"
            snapshot_big_for_local "$dir"
        fi
    else
        log "local-test: SOURCE=test — using a local snapshot (no production access)"
        if [ "$CHAIN" = "l0" ]; then
            if [ ! -f "$dir/big-ledger.tsv" ] || [ ! -f "$dir/genesis.txt" ]; then
                : > "$dir/big-ledger.tsv"
                printf '' > "$dir/genesis.txt"
                {
                    echo "chain=l0"
                    echo "old_genesis="
                    echo "big_address_count=0"
                    echo "big_total_sat=0"
                    echo "peer_digest=empty"
                    echo "created_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
                } > "$dir/snapshot.env"
            fi
        else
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
    fi

    local carry="$dir/local-genesis-carryover.csv"
    local local_skip="$dir/local-peg-in-skip.txt"

    if [ "$CHAIN" != "l0" ]; then
        # Local test signers: root-domain key is the committed test key matching
        # MainNetParams.permissionDomainname; user-supplied tokenid/domain keys
        # are appended. The local validator wallet is also the default fee
        # wallet because it is funded in the local-only genesis carryover below.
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
        {
            echo "# LOCAL TEST ONLY — prod ORDER peg-in skip list"
            [ -f "$dir/prod-skip.txt" ] && cat "$dir/prod-skip.txt"
        } > "$local_skip"
    fi

    build_local_carryover_csv "$dir" "$vpub" "$carry"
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
    CNAMES=("local-${CHAIN}-reset-node")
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

    local ntok=0 nutxo=0 big_n=0 big_total=0
    if [ "$CHAIN" = "l0" ]; then
        verify_big_ledger "$dir" || return 1
    else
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
    fi
    if [ -f "$dir/big-ledger.tsv" ]; then
        big_n="$(awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++ } END { print n+0 }' "$dir/big-ledger.tsv")"
        big_total="$(awk -F, 'NF >= 2 && $2 ~ /^[0-9]+$/ { t += $2 } END { print t+0 }' "$dir/big-ledger.tsv")"
    fi

    {
        echo "chain=${CHAIN}"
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
        echo "big_address_count=${big_n}"
        echo "big_total_sat=${big_total}"
    } > "$dir/local-test.env"
    chmod 600 "$dir/local-test.env" 2>/dev/null || true

    if [ "$CHAIN" = "l0" ]; then
        log "local-test PASS (chain=${CHAIN_LABEL}, source=${src}): ${big_n} BIG address(es), ${big_total} sat carried in genesis"
    else
        log "local-test PASS (chain=${CHAIN_LABEL}, source=${src}): ${ntok} token(s), ${nutxo} non-BIG UTXO(s), ${big_n} BIG address(es)"
    fi
    log "local-test: api=$(api_url) db=${ORDER_RESET_LOCAL_DB}@${LOCAL_PG_PORT} snapshot=${dir}"
    log "local-test: node log=${LOCAL_NODE_LOG}; stop/cleanup: $0 --chain ${CHAIN} local-test-down"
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
    backup) cmd_backup ;;
    reset) cmd_reset ;;
    carryover) cmd_carryover ;;
    verify) cmd_verify ;;
    local-test) cmd_local_test ;;
    local-test-down) cmd_local_test_down ;;
    *) die "unknown command: $CMD" ;;
esac
