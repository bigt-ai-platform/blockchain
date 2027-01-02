#!/usr/bin/env bash
# resetsimu.sh — local simulation of the consensus-reset snapshot history
# from production L0 data, compared against production L1.
#
# What it does (step by step):
#   1. reads production L0 data READ-ONLY (block headers, consensus
#      pos_state rows and the few checkpoint block bodies needed for the
#      retained slot) into a local export directory;
#   2. reads production L1's recorded L0 consensus checkpoint history
#      (bridge_light_client history/current/bootstrap rows) READ-ONLY;
#   3. restores the export into a disposable local PostgreSQL database;
#   4. walks the L0 finality checkpoints in ascending epoch order and builds
#      the local consensus-reset snapshot history one step at a time
#      (checkpoint -> header -> retained slot -> active validator set ->
#      canonical step digest), persisting each step in
#      simu_snapshot_history and in history.tsv / history.jsonl;
#   5. compares every step with production L1's stored L0 checkpoint history
#      (checkpoint hash and canonical validator set) and reports
#      match/mismatch/generation/no-overlap.
#
# Safety: production is only ever queried with
#   SET default_transaction_read_only = on
# and SELECTs. Nothing is written to prod. All state lives under
# RESETSIMU_WORK (default helper/prod/reset-sim/, gitignored) and in the
# disposable local database RESETSIMU_LOCAL_DB on RESETSIMU_LOCAL_PG.
#
# Usage:
#   helper/prod/resetsimu.sh [run] [options]     # export -> restore -> simulate -> compare
#   helper/prod/resetsimu.sh export [options]    # read-only prod export only
#   helper/prod/resetsimu.sh simulate --dir DIR  # rebuild local history from an export
#   helper/prod/resetsimu.sh compare  --dir DIR  # re-run only the L1 comparison
#   helper/prod/resetsimu.sh selftest            # synthetic end-to-end self-test (no prod)
#   helper/prod/resetsimu.sh down                # drop the local simulation database
#   helper/prod/resetsimu.sh help
#
# Options:
#   --dir DIR            export/simulation directory (default newest under
#                        RESETSIMU_WORK, or a fresh timestamped dir for export)
#   --l0-dump FILE       build the L0 source from a snapshot of an L0 generation
#                        (pg_dump custom archive, optionally .gz, or plain SQL)
#                        instead of reading production L0. The snapshot is
#                        imported into the local container; L1 stays prod.
#   --l0-max-chainlength N  truncate the imported L0 source at chainlength N
#                        (e.g. 183 keeps epochs 1..22)
#   --from-epoch N       first checkpoint epoch to simulate (default: all retained)
#   --to-epoch N         last checkpoint epoch to simulate (default: all retained)
#   --max-steps N        simulate only the newest N retained checkpoints
#   --window N           L0 header window below the confirmed tip
#                        (default RESETSIMU_WINDOW=8192 chainlengths)
#   --slots N            slots per epoch (default RESETSIMU_SLOTS=8)
#   --slot-ms N          slot interval in ms for the inserttime slot check
#                        (default RESETSIMU_SLOT_MS=12000)
#   --max-effective-balance N  StakeWeights.MAX_EFFECTIVE_BALANCE of the L0
#                        generation under test (default 32000000000000; the
#                        pre-reset generations used 32000000000)
#   --min-stake N        StakeWeights.MIN_STAKE of the generation under test
#                        (default 0: every eligible stake record counts)
#   --no-local-db        keep results in files only (skip the local PostgreSQL load)
#   --allow-no-overlap   exit 0 when L1 has no epoch in common with the local history
#   --json               print the summary as JSON
#   -h | --help
#
# Environment (all optional):
#   RESETSIMU_WORK            default helper/prod/reset-sim
#   RESETSIMU_L0_HOST         default s2001.bigt.ai   (prod L0 host)
#   RESETSIMU_L0_PG           default l0eu-pg         (prod L0 postgres container)
#   RESETSIMU_L0_DB           default layer0
#   RESETSIMU_L1_HOST         default s2001.bigt.ai   (prod L1/ORDER host)
#   RESETSIMU_L1_PG           default l0-pg           (prod L1 postgres container)
#   RESETSIMU_L1_DB           default ordermatch
#   RESETSIMU_DB_USER         default root
#   RESETSIMU_SSH_USER        default root
#   RESETSIMU_SSH_OPTS        default "-o BatchMode=yes -o ConnectTimeout=10
#                             -i $HOME/.ssh/oraclevpc.key"
#   RESETSIMU_LOCAL_PG        default test-bigtai-postgres (local container)
#   RESETSIMU_LOCAL_DB        default resetsimu
#   RESETSIMU_L0_SRC_DB       default resetsimu_l0src (--l0-dump import target)
#   RESETSIMU_LOCAL_PG_USER   default root
#   RESETSIMU_WINDOW          default 8192
#   RESETSIMU_SLOTS           default 8
#   RESETSIMU_MAX_STEPS       default 0 (all epochs)
#   RESETSIMU_SLOT_MS         default 12000 (slot interval for the slot/time check)
#   RESETSIMU_MAX_EFFECTIVE_BALANCE  default 32000000000000
#   RESETSIMU_MIN_STAKE       default 0
#
# Exit codes: 0 ok/all compared steps match; 1 mismatch; 2 no comparable
# epoch (e.g. L1 tracks another L0 generation); 3 usage/preflight failure.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PROD_DIR="$ROOT/helper/prod"

RESETSIMU_WORK="${RESETSIMU_WORK:-$PROD_DIR/reset-sim}"
RESETSIMU_L0_HOST="${RESETSIMU_L0_HOST:-s2001.bigt.ai}"
RESETSIMU_L0_PG="${RESETSIMU_L0_PG:-l0eu-pg}"
RESETSIMU_L0_DB="${RESETSIMU_L0_DB:-layer0}"
RESETSIMU_L1_HOST="${RESETSIMU_L1_HOST:-s2001.bigt.ai}"
RESETSIMU_L1_PG="${RESETSIMU_L1_PG:-l0-pg}"
RESETSIMU_L1_DB="${RESETSIMU_L1_DB:-ordermatch}"
RESETSIMU_DB_USER="${RESETSIMU_DB_USER:-root}"
RESETSIMU_SSH_USER="${RESETSIMU_SSH_USER:-root}"
RESETSIMU_SSH_OPTS="${RESETSIMU_SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i $HOME/.ssh/oraclevpc.key}"
RESETSIMU_LOCAL_PG="${RESETSIMU_LOCAL_PG:-test-bigtai-postgres}"
RESETSIMU_LOCAL_DB="${RESETSIMU_LOCAL_DB:-resetsimu}"
RESETSIMU_L0_SRC_DB="${RESETSIMU_L0_SRC_DB:-resetsimu_l0src}"
RESETSIMU_LOCAL_PG_USER="${RESETSIMU_LOCAL_PG_USER:-root}"
RESETSIMU_WINDOW="${RESETSIMU_WINDOW:-8192}"
RESETSIMU_SLOTS="${RESETSIMU_SLOTS:-8}"
RESETSIMU_MAX_STEPS="${RESETSIMU_MAX_STEPS:-0}"
RESETSIMU_SLOT_MS="${RESETSIMU_SLOT_MS:-12000}"
RESETSIMU_MAX_EFFECTIVE_BALANCE="${RESETSIMU_MAX_EFFECTIVE_BALANCE:-32000000000000}"
RESETSIMU_MIN_STAKE="${RESETSIMU_MIN_STAKE:-0}"

FROM_EPOCH=""
TO_EPOCH=""
MAX_STEPS="$RESETSIMU_MAX_STEPS"
SLOTS="$RESETSIMU_SLOTS"
SLOT_MS="$RESETSIMU_SLOT_MS"
WINDOW="$RESETSIMU_WINDOW"
MAX_EFFECTIVE_BALANCE="$RESETSIMU_MAX_EFFECTIVE_BALANCE"
MIN_STAKE="$RESETSIMU_MIN_STAKE"
WORK_DIR=""
L0_DUMP=""
L0_MAX_CHAINLENGTH=0
USE_LOCAL_DB=1
ALLOW_NO_OVERLAP=0
JSON_OUT=0

log() { echo "[resetsimu] $*"; }
warn() { echo "[resetsimu] WARN: $*" >&2; }
die() { echo "[resetsimu] FAIL: $*" >&2; exit 3; }

usage() { sed -n '2,70p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

# ── remote read-only psql ─────────────────────────────────────────────────
# remote_psql HOST CONTAINER DB  (SQL on stdin, -At unaligned rows on stdout)
# Every session sets default_transaction_read_only=on before the caller SQL.
remote_psql() {
    local host="$1" pg="$2" db="$3"
    if [ "$host" = "local" ]; then
        # Local source (--l0-dump import) uses the same read-only contract.
        docker exec -i "$pg" psql -U "$RESETSIMU_DB_USER" -d "$db" -qAt -v ON_ERROR_STOP=1 <<SQL
SET default_transaction_read_only = on;
$(cat)
SQL
        return $?
    fi
    ssh $RESETSIMU_SSH_OPTS -o StrictHostKeyChecking=accept-new \
        "${RESETSIMU_SSH_USER}@${host}" "bash -s" <<EOS
set -e
docker exec -i '$pg' psql -U '$RESETSIMU_DB_USER' -d '$db' -qAt -v ON_ERROR_STOP=1 <<'SQL'
SET default_transaction_read_only = on;
$(cat)
SQL
EOS
}

remote_preflight() {
    local host="$1" pg="$2" db="$3"
    log "preflight: ${RESETSIMU_SSH_USER}@${host} ${pg}/${db} (read-only)"
    local out
    out="$(printf 'select current_database() || '"'"'|'"'"' || current_setting('"'"'default_transaction_read_only'"'"');\n' | remote_psql "$host" "$pg" "$db" 2>&1)" || {
        die "cannot reach ${host} ${pg}/${db}: $out"
    }
    case "$out" in
        *'|on') ;;
        *) die "remote session is not read-only (${out}); refusing" ;;
    esac
}

# ── local PostgreSQL helpers ──────────────────────────────────────────────
local_pg_ok() {
    docker inspect -f '{{.State.Running}}' "$RESETSIMU_LOCAL_PG" 2>/dev/null | grep -qx true \
        && docker exec "$RESETSIMU_LOCAL_PG" psql -U "$RESETSIMU_LOCAL_PG_USER" -d postgres -Atc 'select 1' >/dev/null 2>&1
}

local_psql() { # DB  (SQL on stdin)
    local db="$1"
    docker exec -i "$RESETSIMU_LOCAL_PG" psql -U "$RESETSIMU_LOCAL_PG_USER" -d "$db" \
        -v ON_ERROR_STOP=1 -q -At
}

local_scalar() { # DB SQL
    docker exec "$RESETSIMU_LOCAL_PG" psql -U "$RESETSIMU_LOCAL_PG_USER" -d "$1" -qAt -c "$2" 2>/dev/null
}

# l0_dump_import FILE [MAX_CHAINLENGTH]
# Load a snapshot of some L0 generation (pg_dump custom archive, optionally
# gzipped, or plain SQL) into the local container so `export` can read it like
# production. Used to verify the simulation against an L1 reference that still
# points at an older L0 generation.
l0_dump_import() {
    local file="$1" maxcl="${2:-0}"
    [ -f "$file" ] || die "L0 snapshot not found: ${file}"
    local_pg_ok || die "--l0-dump needs the local postgres container '${RESETSIMU_LOCAL_PG}'"
    log "local: importing L0 snapshot ${file} into ${RESETSIMU_L0_SRC_DB} on ${RESETSIMU_LOCAL_PG}"
    local_psql postgres <<SQL || die "cannot create ${RESETSIMU_L0_SRC_DB}"
DROP DATABASE IF EXISTS "${RESETSIMU_L0_SRC_DB}" WITH (FORCE);
CREATE DATABASE "${RESETSIMU_L0_SRC_DB}";
SQL
    local is_archive=0
    case "$file" in
        *.dump|*.dump.gz|*.pgdump|*.pgdump.gz) is_archive=1 ;;
        *) [ "$(head -c 5 "$file")" = "PGDMP" ] && is_archive=1 ;;
    esac
    if [ "$is_archive" = "1" ]; then
        local decomp="cat"
        case "$file" in *.gz) decomp="gzip -dc" ;; esac
        $decomp "$file" \
            | docker exec -i "$RESETSIMU_LOCAL_PG" pg_restore --no-owner --no-privileges -f - \
            | grep -v -e '^\\restrict' -e '^\\unrestrict' \
            | local_psql "$RESETSIMU_L0_SRC_DB" >/dev/null \
            || die "cannot import L0 archive ${file}"
    else
        # Plain SQL, optionally gzipped: decompress before filtering so the
        # `\restrict` filter actually sees text (grepping the gzip bytes
        # silently imports nothing and the truncate step then fails).
        local decomp="cat"
        case "$file" in *.gz) decomp="gzip -dc" ;; esac
        $decomp "$file" \
            | grep -v -e '^\\restrict' -e '^\\unrestrict' \
            | local_psql "$RESETSIMU_L0_SRC_DB" >/dev/null \
            || die "cannot import L0 SQL ${file}"
    fi
    if [ "${maxcl:-0}" -gt 0 ] 2>/dev/null; then
        log "local: truncating ${RESETSIMU_L0_SRC_DB} at chainlength ${maxcl}"
        local_psql "$RESETSIMU_L0_SRC_DB" <<SQL || die "cannot truncate ${RESETSIMU_L0_SRC_DB}"
delete from blocks where chainlength > ${maxcl};
delete from txreward where chainlength > ${maxcl};
SQL
    fi
    log "local: source rows blocks=$(local_scalar "$RESETSIMU_L0_SRC_DB" 'select count(*) from blocks') txreward=$(local_scalar "$RESETSIMU_L0_SRC_DB" 'select count(*) from txreward') pos_state=$(local_scalar "$RESETSIMU_L0_SRC_DB" 'select count(*) from pos_state') stake_deposits=$(local_scalar "$RESETSIMU_L0_SRC_DB" 'select count(*) from stake_deposits')"
}

local_db_create() {
    local_pg_ok || die "local postgres container '${RESETSIMU_LOCAL_PG}' is not running (start it or pass --no-local-db)"
    log "local: recreating database ${RESETSIMU_LOCAL_DB} on ${RESETSIMU_LOCAL_PG}"
    local_psql postgres <<SQL
DROP DATABASE IF EXISTS "${RESETSIMU_LOCAL_DB}" WITH (FORCE);
CREATE DATABASE "${RESETSIMU_LOCAL_DB}";
SQL
    local_psql "$RESETSIMU_LOCAL_DB" <<'SQL'
CREATE TABLE simu_meta (k text PRIMARY KEY, v text);
CREATE TABLE simu_blocks (
    hash text PRIMARY KEY, height bigint, blocktype text, chainlength bigint,
    prevblockhash text, prevbranchblockhash text, confirmed boolean, solid bigint,
    inserttime bigint, slot bigint);
CREATE TABLE simu_chain (chainlength bigint PRIMARY KEY, blockhash text, prevblockhash text);
CREATE TABLE simu_epochs (
    epoch bigint PRIMARY KEY, chainlength bigint, hash text, height bigint, inserttime bigint);
CREATE TABLE simu_stake (
    pubkey text, amount numeric, activated_epoch bigint, slashed boolean,
    exiting boolean, refund_lock boolean);
CREATE TABLE simu_pos_state (
    service text, key text, value bytea);
CREATE TABLE simu_l1_light_client (key text PRIMARY KEY, value bytea);
CREATE TABLE simu_snapshot_history (
    step integer PRIMARY KEY, epoch bigint, checkpoint_hash text, chainlength bigint,
    height bigint, blocktype text, slot bigint, slot_epoch bigint, chain_epoch bigint,
    justified boolean, finalized boolean, validator_count integer,
    validator_total_weight text, validator_set_digest text, prev_step_digest text,
    step_digest text, blocks_synced integer, status text, note text);
CREATE TABLE simu_compare (
    epoch bigint PRIMARY KEY, local_checkpoint text, ref_checkpoint text,
    checkpoint_match boolean, validator_match boolean, result text, note text);
SQL
}

# load_tsv_into TABLE FILE  (tab-separated text COPY; column order = table)
load_tsv_into() {
    local table="$1" file="$2" cols="$3"
    [ -s "$file" ] || return 0
    {
        printf 'COPY %s (%s) FROM STDIN;\n' "$table" "$cols"
        cat "$file"
        printf '\\.\n'
    } | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load ${file} into ${table}"
}

load_export_into_local_db() {
    local dir="$1"
    local_db_create
    # meta (k, v)
    { printf 'COPY simu_meta (k, v) FROM STDIN;\n'; cat "$dir/l0/meta.tsv"; printf '\\.\n'; } \
        | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load l0 meta"
    { printf 'COPY simu_meta (k, v) FROM STDIN;\n'
      awk -F'\t' '{print "l1."$1"\t"$2}' "$dir/l1/meta.tsv"
      printf '\\.\n'; } \
        | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load l1 meta"
    load_tsv_into simu_blocks "$dir/l0/blocks.tsv" \
        'hash, height, blocktype, chainlength, prevblockhash, prevbranchblockhash, confirmed, solid, inserttime'
    load_tsv_into simu_chain "$dir/l0/chain.tsv" 'chainlength, blockhash, prevblockhash'
    load_tsv_into simu_epochs "$dir/l0/epochs.tsv" 'epoch, chainlength, hash, height, inserttime'
    load_tsv_into simu_stake "$dir/l0/stake.tsv" 'pubkey, amount, activated_epoch, slashed, exiting, refund_lock'
    # pos_state: service, key, \x<hex>
    if [ -s "$dir/l0/pos_state.tsv" ]; then
        { printf 'CREATE INDEX simu_pos_state_service_idx ON simu_pos_state (service);\n'
          printf 'COPY simu_pos_state (service, key, value) FROM STDIN;\n'
          awk -F'\t' '{printf "%s\t%s\t\\\\x%s\n", $1, $2, $3}' "$dir/l0/pos_state.tsv"
          printf '\\.\n'; } \
            | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load l0 pos_state"
    fi
    if [ -s "$dir/l1/light_client.tsv" ]; then
        { printf 'COPY simu_l1_light_client (key, value) FROM STDIN;\n'
          awk -F'\t' '{printf "%s\t\\\\x%s\n", $1, $2}' "$dir/l1/light_client.tsv"
          printf '\\.\n'; } \
            | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load l1 light client"
    fi
    if [ -s "$dir/history.tsv" ]; then
        # history.tsv header row is skipped; columns match simu_snapshot_history
        { printf 'COPY simu_snapshot_history (step, epoch, checkpoint_hash, chainlength, height, blocktype, slot, slot_epoch, chain_epoch, justified, finalized, validator_count, validator_total_weight, validator_set_digest, prev_step_digest, step_digest, blocks_synced, status, note) FROM STDIN;\n'
          sed '1d' "$dir/history.tsv"
          printf '\\.\n'; } \
            | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load history"
    fi
    if [ -s "$dir/compare.tsv" ]; then
        { printf 'COPY simu_compare (epoch, local_checkpoint, ref_checkpoint, checkpoint_match, validator_match, result, note) FROM STDIN;\n'
          sed '1d' "$dir/compare.tsv"
          printf '\\.\n'; } \
            | local_psql "$RESETSIMU_LOCAL_DB" >/dev/null || die "cannot load compare"
    fi
}

# ── export from production (read-only) ────────────────────────────────────
cmd_export() {
    [ -n "$WORK_DIR" ] || WORK_DIR="$RESETSIMU_WORK/$(date -u +%Y%m%dT%H%M%SZ)"
    mkdir -p "$WORK_DIR/l0" "$WORK_DIR/l1" || die "cannot create $WORK_DIR"
    if [ -n "$L0_DUMP" ]; then
        l0_dump_import "$L0_DUMP" "$L0_MAX_CHAINLENGTH"
        RESETSIMU_L0_HOST="local"
        RESETSIMU_L0_PG="$RESETSIMU_LOCAL_PG"
        RESETSIMU_L0_DB="$RESETSIMU_L0_SRC_DB"
        log "export: local L0 snapshot $(basename "$L0_DUMP") via ${RESETSIMU_LOCAL_PG}/${RESETSIMU_L0_SRC_DB}"
    else
        log "export: prod L0 ${RESETSIMU_L0_HOST} ${RESETSIMU_L0_PG}/${RESETSIMU_L0_DB} (read-only)"
    fi
    remote_preflight "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB"

    # 1. L0 meta: confirmed tip + genesis hash.
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/meta_raw.tsv" <<'SQL' || die "L0 meta export failed"
select 'max_chainlength' || chr(9) || coalesce(max(chainlength), 0)::text from blocks where chainlength >= 0 and confirmed;
select 'genesis_hash' || chr(9) || coalesce((select encode(hash, 'hex') from blocks where height = 0 order by chainlength limit 1), '');
SQL
    local maxcl window_start
    maxcl="$(awk -F'\t' '$1=="max_chainlength"{print $2}' "$WORK_DIR/l0/meta_raw.tsv")"
    [ -n "$maxcl" ] && [ "$maxcl" -gt 0 ] 2>/dev/null || die "cannot read prod L0 max chainlength"
    if [ -n "$L0_DUMP" ]; then
        L0_SOURCE_LABEL="dump:$(basename "$L0_DUMP")"
    else
        L0_SOURCE_LABEL="${RESETSIMU_L0_HOST} ${RESETSIMU_L0_PG}/${RESETSIMU_L0_DB}"
    fi
    window_start=$(( maxcl - WINDOW )); [ "$window_start" -lt 0 ] && window_start=0
    log "export: L0 confirmed tip chainlength=${maxcl}, header window start=${window_start}"
    {
        awk -F'\t' '{print $1"\t"$2}' "$WORK_DIR/l0/meta_raw.tsv"
        printf 'window_start\t%s\n' "$window_start"
        printf 'slots_per_epoch\t%s\n' "$SLOTS"
        printf 'slot_interval_ms\t%s\n' "$SLOT_MS"
        printf 'max_effective_balance\t%s\n' "$MAX_EFFECTIVE_BALANCE"
        printf 'min_stake\t%s\n' "$MIN_STAKE"
        printf 'source_l0\t%s\n' "$L0_SOURCE_LABEL"
        printf 'exported_at\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    } > "$WORK_DIR/l0/meta.tsv"
    rm -f "$WORK_DIR/l0/meta_raw.tsv"

    # 2. L0 block headers in the retained window (no bodies: 3.2 GB on prod).
    log "export: L0 block headers chainlength >= ${window_start}"
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/blocks.tsv" <<SQL || die "L0 header export failed"
select encode(hash, 'hex') || chr(9) || height || chr(9) || blocktype || chr(9) || chainlength
       || chr(9) || encode(prevblockhash, 'hex') || chr(9) || encode(prevbranchblockhash, 'hex')
       || chr(9) || confirmed || chr(9) || solid || chr(9) || inserttime
from blocks
where chainlength >= ${window_start} and chainlength >= 0
order by chainlength, hash;
SQL
    [ -s "$WORK_DIR/l0/blocks.tsv" ] || die "empty L0 header export"

    # 3. L0 consensus pos_state (whole service set is ~1.5 MB on prod).
    log "export: L0 pos_state (consensus snapshot rows)"
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/pos_state.tsv" <<'SQL' || die "L0 pos_state export failed"
select service || chr(9) || key || chr(9) || encode(value, 'hex')
from pos_state
order by service, key;
SQL
    [ -s "$WORK_DIR/l0/pos_state.tsv" ] || die "empty L0 pos_state export"

    # 4. Bodies of the checkpoint blocks (small: one body per retained
    #    casper/ckpt_<epoch> row) so the retained slot can be parsed even
    #    when the node-local slotmap no longer holds the beacon.
    log "export: L0 checkpoint block bodies (slot extraction)"
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/ckpt_bodies.tsv" <<'SQL' || die "L0 checkpoint body export failed"
with ck as (
    select split_part(convert_from(value, 'UTF8'), ',', 1) as h
    from pos_state
    where service = 'casper' and key like 'ckpt_%'
)
select encode(b.hash, 'hex') || chr(9) || encode(b.block, 'base64')
from blocks b
join ck on ck.h = encode(b.hash, 'hex')
where b.block is not null and length(b.block) > 0
order by b.chainlength;
SQL

    # 4b. Full confirmed reward chain (block sync order) and the per-epoch
    #     boundary beacons. The reward chain drives the step-by-step block
    #     sync; the boundary beacons give height/inserttime for the epoch
    #     checkpoint so the production-interval history can be rebuilt for
    #     every epoch (not only the retained casper/ckpt rows).
    log "export: L0 confirmed reward chain and epoch-boundary beacons (full history)"
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/chain.tsv" <<'SQL' || die "L0 reward chain export failed"
select chainlength || chr(9) || encode(blockhash, 'hex') || chr(9) || encode(prevblockhash, 'hex')
from txreward
where confirmed and chainlength > 0
order by chainlength;
SQL
    [ -s "$WORK_DIR/l0/chain.tsv" ] || die "empty L0 reward chain export"
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/epochs.tsv" <<SQL || die "L0 epoch beacon export failed"
select (chainlength / ${SLOTS})::text || chr(9) || chainlength || chr(9) || encode(hash, 'hex')
       || chr(9) || height || chr(9) || inserttime
from blocks
where blocktype = 'BLOCKTYPE_BEACON' and chainlength > 0 and chainlength % ${SLOTS} = 0 and confirmed
order by chainlength;
SQL
    [ -s "$WORK_DIR/l0/epochs.tsv" ] || die "empty L0 epoch beacon export"
    log "export: L0 stake deposits (active validator set source)"
    remote_psql "$RESETSIMU_L0_HOST" "$RESETSIMU_L0_PG" "$RESETSIMU_L0_DB" > "$WORK_DIR/l0/stake.tsv" <<'SQL' || die "L0 stake export failed"
select encode(pubkey, 'hex') || chr(9) || amount::text || chr(9) || activated_epoch
       || chr(9) || slashed || chr(9) || exiting || chr(9) || refund_lock
from stake_deposits
order by id;
SQL

    # 5. L1 (ORDER) reference: its recorded L0 consensus checkpoint history.
    log "export: prod L1 ${RESETSIMU_L1_HOST} ${RESETSIMU_L1_PG}/${RESETSIMU_L1_DB} light-client history (read-only)"
    remote_preflight "$RESETSIMU_L1_HOST" "$RESETSIMU_L1_PG" "$RESETSIMU_L1_DB"
    remote_psql "$RESETSIMU_L1_HOST" "$RESETSIMU_L1_PG" "$RESETSIMU_L1_DB" > "$WORK_DIR/l1/light_client.tsv" <<'SQL' || die "L1 light-client export failed"
select key || chr(9) || encode(value, 'hex')
from pos_state
where service = 'bridge_light_client'
order by key;
SQL
    remote_psql "$RESETSIMU_L1_HOST" "$RESETSIMU_L1_PG" "$RESETSIMU_L1_DB" > "$WORK_DIR/l1/meta.tsv" <<'SQL' || die "L1 meta export failed"
select 'max_chainlength' || chr(9) || coalesce(max(chainlength), 0)::text from blocks where chainlength >= 0;
select 'genesis_hash' || chr(9) || coalesce((select encode(hash, 'hex') from blocks where height = 0 order by chainlength limit 1), '');
SQL
    {
        printf 'source_l1\t%s %s/%s\n' "$RESETSIMU_L1_HOST" "$RESETSIMU_L1_PG" "$RESETSIMU_L1_DB"
        printf 'exported_at\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    } >> "$WORK_DIR/l1/meta.tsv"

    ( cd "$WORK_DIR" && find l0 l1 -type f | sort | xargs sha256sum > MANIFEST.sha256 ) \
        || die "cannot write MANIFEST.sha256"
    log "export: wrote ${WORK_DIR} ($(wc -l < "$WORK_DIR/l0/chain.tsv") reward blocks, $(wc -l < "$WORK_DIR/l0/epochs.tsv") epoch beacons, $(wc -l < "$WORK_DIR/l0/blocks.tsv") window headers, $(wc -l < "$WORK_DIR/l0/pos_state.tsv") pos_state rows, $(wc -l < "$WORK_DIR/l1/light_client.tsv") L1 light-client rows)"
}

# ── simulate + compare (embedded python) ──────────────────────────────────
run_python() { # MODE DIR [extra...]
    python3 - "$@" <<'PY'
import base64
import bisect
import hashlib
import json
import os
import struct
import sys

DOMAIN = b"bigtai/validator-set/v1"
MAX_EFFECTIVE_BALANCE = 32_000_000 * 1_000_000
MIN_STAKE = 0
MAX_VALIDATORS = 1024
ZERO32 = b"\x00" * 32
SLOT_GENESIS_MS = 1532896109000


def sha256(b):
    return hashlib.sha256(b).digest()


def to_min_bytes(n):
    if n == 0:
        return b"\x00"
    return n.to_bytes((n.bit_length() + 8) // 8, "big")


def effective_balance(amount):
    if amount is None or amount <= 0:
        return 0
    return min(amount, MAX_EFFECTIVE_BALANCE)


def encode_validator_set(entries):
    """Canonical BridgeValidatorSetCommitment.encode (sorted by pubkey hex)."""
    merged = {}
    for pk, weight in entries:
        if weight <= 0:
            continue
        merged[pk] = merged.get(pk, 0) + weight
    items = sorted((pk, effective_balance(w)) for pk, w in merged.items())
    items = [(pk, w) for pk, w in items if w > 0]
    if not items:
        raise ValueError("empty validator set")
    if len(items) > MAX_VALIDATORS:
        raise ValueError("too many validators: %d" % len(items))
    out = bytearray(DOMAIN)
    out += struct.pack(">I", len(items))
    for pk, w in items:
        key = bytes.fromhex(pk)
        wb = to_min_bytes(w)
        out += struct.pack(">I", len(key)) + key
        out += struct.pack(">I", len(wb)) + wb
    return bytes(out)


def decode_validator_set(data):
    """Parse + validate the canonical BridgeValidatorSetCommitment encoding."""
    if not data.startswith(DOMAIN):
        raise ValueError("unsupported validator set domain")
    off = len(DOMAIN)
    count = struct.unpack(">I", data[off:off + 4])[0]
    off += 4
    if count == 0 or count > MAX_VALIDATORS:
        raise ValueError("invalid validator count %d" % count)
    entries = []
    for _ in range(count):
        klen = struct.unpack(">I", data[off:off + 4])[0]
        off += 4
        pk = data[off:off + klen].hex()
        off += klen
        wlen = struct.unpack(">I", data[off:off + 4])[0]
        off += 4
        wb = data[off:off + wlen]
        off += wlen
        entries.append((pk, int.from_bytes(wb, "big", signed=True)))
    if off != len(data):
        raise ValueError("trailing bytes in validator set")
    return entries


def parse_validator_snapshot(raw):
    """SlotService.encodeValidatorSnapshot: pubkey:amount:...;... (ASCII)."""
    entries = []
    text = raw.decode("utf-8")
    for part in text.split(";"):
        part = part.strip()
        if not part:
            continue
        fields = part.split(":")
        pk = fields[0].strip().lower()
        amount = int(fields[1]) if len(fields) > 1 and fields[1].strip() else 0
        if not pk:
            continue
        entries.append((pk, amount))
    return entries


def parse_ckpt(raw):
    """CasperService ckpt_<epoch> value: '<hash>,<justified>,<finalized>'."""
    parts = raw.decode("utf-8").split(",")
    if len(parts) != 3:
        raise ValueError("malformed checkpoint row")
    return parts[0].strip().lower(), parts[1].strip() == "true", parts[2].strip() == "true"


def parse_l1_state(raw):
    """BridgeLightClientStore state (FORMAT_VERSION 1). None for journals."""
    if raw is None or len(raw) < 4:
        return None
    version = struct.unpack(">i", raw[:4])[0]
    if version != 1:
        return None
    off = 4
    n = struct.unpack(">i", raw[off:off + 4])[0]
    off += 4
    chain = raw[off:off + n].decode("utf-8")
    off += n
    epoch = struct.unpack(">q", raw[off:off + 8])[0]
    off += 8
    checkpoint = raw[off:off + 32].hex()
    off += 32
    root = raw[off:off + 32].hex()
    off += 32
    slen = struct.unpack(">i", raw[off:off + 4])[0]
    off += 4
    set_bytes = raw[off:off + slen]
    return {
        "chain": chain,
        "epoch": epoch,
        "checkpoint": checkpoint,
        "root": root,
        "validator_set": set_bytes,
    }


def read_varint(b, off):
    value = 0
    shift = 0
    while True:
        if off >= len(b):
            raise ValueError("truncated varint")
        c = b[off]
        off += 1
        value |= (c & 0x7F) << shift
        if not (c & 0x80):
            return value, off
        shift += 7


def slot_from_body(b64):
    """Extract (slot, slotdata_version) from a stored block body (v5 or v6)."""
    raw = base64.b64decode(b64)
    i = raw.find(b"SlotData2")
    while i >= 0:
        try:
            off = i + len(b"SlotData2")
            n, off = read_varint(raw, off)
            if 0 < n <= len(raw) - off:
                data = raw[off:off + n]
                if len(data) >= 9 and data[0] in (5, 6):
                    slot = struct.unpack(">q", data[1:9])[0]
                    if slot > 0:
                        return slot, data[0]
        except Exception:
            pass
        i = raw.find(b"SlotData2", i + 1)
    return -1, -1


def load_kv(path):
    out = {}
    if not os.path.exists(path):
        return out
    with open(path) as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            parts = line.split("\t")
            if len(parts) >= 2:
                out[parts[0]] = parts[1]
    return out


def load_rows(path):
    rows = []
    if not os.path.exists(path):
        return rows
    with open(path) as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            rows.append(line.split("\t"))
    return rows


def slot_from_time(inserttime, slot_ms):
    if slot_ms <= 0 or inserttime <= 0:
        return -1
    slot = (inserttime - SLOT_GENESIS_MS) // slot_ms
    return slot if slot >= 0 else -1


def load_export(directory):
    global MAX_EFFECTIVE_BALANCE, MIN_STAKE
    l0 = os.path.join(directory, "l0")
    meta = load_kv(os.path.join(l0, "meta.tsv"))
    slots = int(meta.get("slots_per_epoch", "8"))
    slot_ms = int(meta.get("slot_interval_ms", "12000"))
    if slots <= 0:
        raise ValueError("invalid slots_per_epoch")
    genesis = meta.get("genesis_hash", "").lower()
    # Per-generation stake parameters (StakeWeights.MAX_EFFECTIVE_BALANCE /
    # MIN_STAKE of the chain under test; recorded by the export).
    if meta.get("max_effective_balance"):
        MAX_EFFECTIVE_BALANCE = int(meta["max_effective_balance"])
    if meta.get("min_stake"):
        MIN_STAKE = int(meta["min_stake"])

    blocks = {}
    for r in load_rows(os.path.join(l0, "blocks.tsv")):
        if len(r) < 9:
            continue
        blocks[r[0].lower()] = {
            "hash": r[0].lower(),
            "height": int(r[1]),
            "blocktype": r[2],
            "chainlength": int(r[3]),
            "inserttime": int(r[8]),
        }

    pos = {}
    for r in load_rows(os.path.join(l0, "pos_state.tsv")):
        if len(r) < 3:
            continue
        try:
            pos[(r[0], r[1])] = bytes.fromhex(r[2])
        except ValueError:
            pos[(r[0], r[1])] = b""

    slot_by_hash = {}
    for (svc, key), val in pos.items():
        if svc == "slotmap" and key.startswith("beacon_") and len(val) == 32:
            try:
                slot_by_hash[val.hex()] = int(key[len("beacon_"):])
            except ValueError:
                pass

    bodies = {}
    for r in load_rows(os.path.join(l0, "ckpt_bodies.tsv")):
        if len(r) >= 2:
            bodies[r[0].lower()] = r[1]

    ckpts = {}
    for (svc, key), val in pos.items():
        if svc == "casper" and key.startswith("ckpt_"):
            try:
                epoch = int(key[len("ckpt_"):])
                ckpts[epoch] = parse_ckpt(val)
            except (ValueError, UnicodeDecodeError):
                pass

    # full reward chain (confirmed txreward rows, chainlength -> hash/prev)
    chain = []
    for r in load_rows(os.path.join(l0, "chain.tsv")):
        if len(r) < 3:
            continue
        try:
            chain.append((int(r[0]), r[1].lower(), r[2].lower()))
        except ValueError:
            pass
    chain.sort(key=lambda x: x[0])

    # confirmed epoch-boundary beacons (chainlength % slots == 0)
    epoch_beacons = {}
    for r in load_rows(os.path.join(l0, "epochs.tsv")):
        if len(r) < 5:
            continue
        try:
            epoch_beacons[int(r[0])] = {
                "epoch": int(r[0]),
                "chainlength": int(r[1]),
                "hash": r[2].lower(),
                "height": int(r[3]),
                "inserttime": int(r[4]),
            }
        except ValueError:
            pass

    stake = []
    for r in load_rows(os.path.join(l0, "stake.tsv")):
        if len(r) < 6:
            continue
        try:
            stake.append({
                "pubkey": r[0].strip().lower(),
                "amount": int(r[1]),
                "activated_epoch": int(r[2]),
                "slashed": r[3] in ("t", "true"),
                "exiting": r[4] in ("t", "true"),
                "refund_lock": r[5] in ("t", "true"),
            })
        except ValueError:
            pass

    # leak/delta_<epoch>_<pubkey> = v2:<prev>:<new>:<leaked>: retained per-epoch
    # balance deltas that let the export's tip stake state be rolled back to
    # the balance a validator held at an earlier epoch.
    stake_deltas = stake_deltas_from_pos(pos)

    return {
        "l0": l0,
        "meta": meta,
        "slots": slots,
        "slot_ms": slot_ms,
        "genesis": genesis,
        "blocks": blocks,
        "pos": pos,
        "slot_by_hash": slot_by_hash,
        "bodies": bodies,
        "ckpts": ckpts,
        "chain": chain,
        "epoch_beacons": epoch_beacons,
        "stake": stake,
        "stake_deltas": stake_deltas,
    }


def stake_deltas_from_pos(pos):
    """pos_state leak/delta rows -> {pubkey: [(epoch, prev, new, leaked)]}."""
    out = {}
    for (svc, key), val in pos.items():
        if svc != "leak" or not key.startswith("delta_"):
            continue
        rest = key[len("delta_"):]
        cut = rest.find("_")
        if cut <= 0:
            continue
        try:
            delta_epoch = int(rest[:cut])
            text = val.decode("utf-8")
        except (ValueError, UnicodeDecodeError):
            continue
        if not text.startswith("v2:"):
            continue
        parts = text.split(":")
        if len(parts) < 4:
            continue
        try:
            prev, new, leaked = int(parts[1]), int(parts[2]), int(parts[3])
        except ValueError:
            continue
        pk = rest[cut + 1:].strip().lower()
        out.setdefault(pk, []).append((delta_epoch, prev, new, leaked))
    for pk in out:
        out[pk].sort()
    return out


def stake_amount_at(record, epoch, deltas):
    """Balance of a stake record at `epoch`, undoing later leak deltas."""
    history = deltas.get(record["pubkey"]) if deltas else None
    amount = record["amount"]
    if not history:
        return amount
    for delta_epoch, prev, _new, _leaked in reversed(history):
        if delta_epoch > epoch:
            amount = prev
        else:
            break
    return amount


def active_stake_entries(stake, epoch, deltas=None):
    """Canonical active set from stake_deposits (BridgeValidatorSetCommitment
    .fromStakeRecords rules: positive balance, not slashed/exiting/refund-lock,
    activated by the epoch; weight = capped effective balance)."""
    entries = []
    for s in stake:
        if s["slashed"] or s["exiting"] or s["refund_lock"]:
            continue
        if s["activated_epoch"] < 0 or s["activated_epoch"] > epoch:
            continue
        weight = effective_balance(stake_amount_at(s, epoch, deltas))
        if weight <= 0 or weight < MIN_STAKE:
            continue
        entries.append((s["pubkey"], weight))
    return entries


def make_step(idx, epoch, ckpt_hash, chainlength, height, blocktype, slot, slot_source,
              entries, set_source, justified, finalized, notes, status, blocks_synced,
              prev_digest):
    set_bytes = b""
    if entries:
        try:
            set_bytes = encode_validator_set(entries)
        except ValueError as e:
            notes.append("validator-set-error:" + str(e))
            status = "defer"
            set_bytes = b""
    else:
        notes.append("no-validator-set")
        if status == "ok":
            status = "defer"
    set_digest = sha256(set_bytes).hex() if set_bytes else ""
    total_weight = sum(effective_balance(w) for _, w in entries) if entries else 0
    canonical = "\t".join([
        str(idx), str(epoch), ckpt_hash, str(chainlength), str(slot),
        "1" if justified else "0", "1" if finalized else "0",
        str(len(entries)), str(total_weight), set_digest,
    ]).encode("utf-8")
    step_digest = sha256(b"BIGT-RESETSIMU-STEP-V1" + prev_digest + canonical)
    return {
        "step": idx,
        "epoch": epoch,
        "checkpoint_hash": ckpt_hash,
        "chainlength": chainlength,
        "height": height,
        "blocktype": blocktype,
        "slot": slot,
        "slot_epoch": -1,
        "chain_epoch": -1,
        "justified": justified,
        "finalized": finalized,
        "validator_count": len(entries),
        "validator_total_weight": str(total_weight),
        "validator_set_digest": set_digest,
        "validator_set_bytes": set_bytes,
        "validator_set_source": set_source,
        "slot_source": slot_source,
        "blocks_synced": blocks_synced,
        "prev_step_digest": prev_digest.hex(),
        "step_digest": step_digest.hex(),
        "status": status,
        "note": ";".join(notes),
    }


def read_validator_set(st, ckpt_hash, slot_epoch, chain_epoch=-1):
    """Retained posvalidators row first, else derived from stake_deposits."""
    if slot_epoch >= 0:
        for key in ("validators_%d_%s_chain" % (slot_epoch, ckpt_hash),
                    "validators_%d" % slot_epoch):
            raw = st["pos"].get(("posvalidators", key))
            if raw:
                try:
                    entries = parse_validator_snapshot(raw)
                except (ValueError, UnicodeDecodeError):
                    entries = []
                if entries:
                    return entries, "retained:" + key
    if st["stake"]:
        epoch = chain_epoch if chain_epoch >= 0 else slot_epoch
        entries = active_stake_entries(st["stake"], epoch, st.get("stake_deltas"))
        if entries:
            return entries, "derived:stake_deposits"
    return [], ""


def simulate(directory, from_epoch=None, to_epoch=None, max_steps=0):
    st = load_export(directory)
    slots = st["slots"]
    slot_ms = st["slot_ms"]
    ckpts = st["ckpts"]
    chain = st["chain"]
    epoch_beacons = st["epoch_beacons"]

    full_history = bool(chain and epoch_beacons)
    highest_finalized = -1
    for epoch, (_h, _j, finalized) in ckpts.items():
        if finalized:
            highest_finalized = max(highest_finalized, epoch)

    if full_history:
        chain_cl = [c[0] for c in chain]
        epochs = sorted(epoch_beacons)
    else:
        epochs = sorted(ckpts)
    if from_epoch is not None:
        epochs = [e for e in epochs if e >= from_epoch]
    if to_epoch is not None:
        epochs = [e for e in epochs if e <= to_epoch]
    if max_steps and max_steps > 0:
        epochs = epochs[-max_steps:]

    steps = []
    prev_digest = ZERO32
    for idx, epoch in enumerate(epochs, start=1):
        notes = []
        status = "ok"
        blocks_synced = 0
        boundary = epoch * slots
        if full_history:
            pos_idx = bisect.bisect_right(chain_cl, boundary) - 1
            if pos_idx < 0:
                ckpt_hash = ""
                chainlength = -1
                blocks_synced = 0
                notes.append("no-checkpoint-block")
                status = "defer"
            else:
                chainlength, ckpt_hash, _prev = chain[pos_idx]
                blocks_synced = pos_idx + 1
        else:
            # retained-window mode: the casper checkpoint row is authoritative
            if epoch not in ckpts:
                continue
            ckpt_hash = ckpts[epoch][0]
            chainlength = -1
            blocks_synced = 0

        # header / beacon metadata
        beacon = epoch_beacons.get(epoch)
        header = st["blocks"].get(ckpt_hash)
        if beacon is not None and beacon["hash"] != ckpt_hash:
            notes.append("boundary-beacon-differs")
        height = -1
        blocktype = ""
        inserttime = -1
        if header is not None:
            chainlength = header["chainlength"]
            height = header["height"]
            blocktype = header["blocktype"]
            inserttime = header["inserttime"]
        if beacon is not None and beacon["hash"] == ckpt_hash:
            height = beacon["height"]
            blocktype = blocktype or "BLOCKTYPE_BEACON"
            inserttime = beacon["inserttime"]
        if not ckpt_hash:
            height, blocktype = -1, ""
        elif height < 0 and not full_history:
            notes.append("no-header-in-window")
            status = "defer"
        if ckpt_hash and blocktype and blocktype != "BLOCKTYPE_BEACON":
            # A data block (TRANSFER/STAKE/CROSSTANGLE/...) became the
            # epoch-boundary reward block. L0 keeps data blocks off the reward
            # chain, so this is a rule change worth surfacing: the step is
            # still recorded, but the checkpoint is not the boundary beacon.
            notes.append("checkpoint-not-beacon:" + blocktype)
        if ckpt_hash and full_history and beacon is None:
            # No confirmed BLOCKTYPE_BEACON at epoch * slots in the export, i.e.
            # a data block took the boundary chainlength on the reward chain.
            notes.append("no-boundary-beacon")

        # retained slot: slotmap -> body payload -> inserttime formula
        slot = -1
        slot_source = ""
        if ckpt_hash:
            slot = st["slot_by_hash"].get(ckpt_hash, -1)
            if slot >= 0:
                slot_source = "slotmap"
            elif ckpt_hash in st["bodies"]:
                slot, sd_version = slot_from_body(st["bodies"][ckpt_hash])
                if slot >= 0:
                    slot_source = "body-v%d" % sd_version
            if slot < 0 and inserttime > 0:
                slot = slot_from_time(inserttime, slot_ms)
                if slot >= 0:
                    slot_source = "inserttime"
            else:
                derived = slot_from_time(inserttime, slot_ms) if inserttime > 0 else -1
                if derived >= 0 and slot >= 0 and derived != slot:
                    notes.append("slot-time-differs")
        if slot < 0:
            notes.append("no-retained-slot")
            if status == "ok":
                status = "defer"

        chain_epoch = chainlength // slots if chainlength >= 0 else -1
        slot_epoch = slot // slots if slot >= 0 else -1

        entries, set_source = ([], "")
        if ckpt_hash:
            entries, set_source = read_validator_set(st, ckpt_hash, slot_epoch, chain_epoch)
            if set_source.startswith("derived:"):
                notes.append("validator-set-derived")

        # finality flags: retained casper row, else monotone finality below it
        retained = ckpts.get(epoch)
        if retained is not None:
            justified = retained[1]
            finalized = retained[2]
            if full_history and retained[0] != ckpt_hash:
                notes.append("retained-ckpt-differs")
        else:
            justified = epoch <= highest_finalized
            finalized = epoch <= highest_finalized
            notes.append("finality-derived")

        if ckpt_hash == "":
            chain_epoch = -1
            slot_epoch = -1
            entries, set_source = ([], "")

        step = make_step(idx, epoch, ckpt_hash, chainlength, height, blocktype, slot,
                         slot_source, entries, set_source, justified, finalized,
                         notes, status, blocks_synced, prev_digest)
        # fix the epoch positions computed in make_step (slot/slots, cl/slots)
        if chainlength >= 0:
            step["chain_epoch"] = chainlength // slots
        else:
            step["chain_epoch"] = -1
        if slot >= 0:
            step["slot_epoch"] = slot // slots
        else:
            step["slot_epoch"] = -1
        steps.append(step)
        prev_digest = bytes.fromhex(step["step_digest"])

    os.makedirs(directory, exist_ok=True)
    with open(os.path.join(directory, "history.tsv"), "w") as f:
        f.write("step\tepoch\tcheckpoint_hash\tchainlength\theight\tblocktype\tslot\t"
                "slot_epoch\tchain_epoch\tjustified\tfinalized\tvalidator_count\t"
                "validator_total_weight\tvalidator_set_digest\tprev_step_digest\t"
                "step_digest\tblocks_synced\tstatus\tnote\n")
        for s in steps:
            f.write("\t".join([
                str(s["step"]), str(s["epoch"]), s["checkpoint_hash"],
                str(s["chainlength"]), str(s["height"]), s["blocktype"],
                str(s["slot"]), str(s["slot_epoch"]), str(s["chain_epoch"]),
                "t" if s["justified"] else "f", "t" if s["finalized"] else "f",
                str(s["validator_count"]), s["validator_total_weight"],
                s["validator_set_digest"], s["prev_step_digest"], s["step_digest"],
                str(s["blocks_synced"]), s["status"], s["note"],
            ]) + "\n")
    with open(os.path.join(directory, "history.jsonl"), "w") as f:
        for s in steps:
            rec = {k: v for k, v in s.items() if k != "validator_set_bytes"}
            f.write(json.dumps(rec, sort_keys=True) + "\n")
    with open(os.path.join(directory, "history_sets.tsv"), "w") as f:
        for s in steps:
            f.write("%d\t%s\t%s\t%s\n" % (
                s["epoch"], s["checkpoint_hash"], s["validator_set_digest"],
                s["validator_set_bytes"].hex()))
    return {
        "steps": steps,
        "genesis": st["genesis"],
        "meta": st["meta"],
        "slots": slots,
        "full_history": full_history,
    }


def compare(directory, allow_no_overlap=False):
    st = load_export(directory)
    l1 = os.path.join(directory, "l1")
    genesis = st["genesis"]

    # local history (re-read the step files so `compare` works standalone)
    local = {}
    local_by_ckpt = {}
    local_order = []
    hist = os.path.join(directory, "history.tsv")
    if not os.path.exists(hist):
        raise SystemExit("[resetsimu] no history.tsv in %s; run simulate first" % directory)
    with open(hist) as f:
        header = f.readline().rstrip("\n").split("\t")
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            row = dict(zip(header, line.split("\t")))
            epoch = int(row["epoch"])
            rec = {
                "epoch": epoch,
                "checkpoint": row["checkpoint_hash"],
                "status": row["status"],
                "note": row["note"],
                "validator_count": int(row["validator_count"]),
                "validator_set_digest": row["validator_set_digest"],
                "validator_set_bytes": b"",
                "slot": int(row["slot"]),
                "step_digest": row["step_digest"],
            }
            local[epoch] = rec
            local_order.append(epoch)
            local_by_ckpt[row["checkpoint_hash"]] = rec
    sets = os.path.join(directory, "history_sets.tsv")
    if os.path.exists(sets):
        with open(sets) as f:
            for line in f:
                parts = line.rstrip("\n").split("\t")
                if len(parts) == 4 and int(parts[0]) in local:
                    local[int(parts[0])]["validator_set_bytes"] = bytes.fromhex(parts[3])

    # prod L1 reference: bridge_light_client state rows
    ref_hist = {}
    ref_current = None
    ref_bootstrap = None
    for r in load_rows(os.path.join(l1, "light_client.tsv")):
        if len(r) < 2:
            continue
        key = r[0]
        try:
            raw = bytes.fromhex(r[1])
        except ValueError:
            continue
        state = parse_l1_state(raw)
        if state is None:
            continue
        if key.startswith("history:"):
            ref_hist[state["epoch"]] = state
        elif key.startswith("current:"):
            ref_current = state
        elif key.startswith("bootstrap:"):
            if ref_bootstrap is None or state["epoch"] < ref_bootstrap["epoch"]:
                ref_bootstrap = state

    ref_genesis = ref_bootstrap["checkpoint"] if ref_bootstrap else ""
    generation = "UNKNOWN"
    if ref_genesis and genesis:
        generation = "MATCH" if ref_genesis == genesis else "MISMATCH"

    rows = []
    matched = mismatched = local_only = ref_only = 0
    for epoch in sorted(ref_hist):
        ref = ref_hist[epoch]
        loc = local.get(epoch)
        if loc is None:
            other = local_by_ckpt.get(ref["checkpoint"])
            if other is not None:
                mismatched += 1
                rows.append({
                    "epoch": epoch,
                    "local_checkpoint": other["checkpoint"],
                    "ref_checkpoint": ref["checkpoint"],
                    "checkpoint_match": True,
                    "validator_match": False,
                    "result": "epoch-mismatch",
                    "note": "same checkpoint at local epoch %d" % other["epoch"],
                })
                continue
            ref_only += 1
            rows.append({
                "epoch": epoch,
                "local_checkpoint": "",
                "ref_checkpoint": ref["checkpoint"],
                "checkpoint_match": False,
                "validator_match": False,
                "result": "ref-only",
                "note": "epoch not in local history",
            })
            continue
        ckpt_match = loc["checkpoint"] == ref["checkpoint"]
        try:
            ref_set = encode_validator_set(decode_validator_set(ref["validator_set"]))
        except ValueError:
            ref_set = ref["validator_set"]
        set_match = bool(loc["validator_set_bytes"]) and loc["validator_set_bytes"] == ref_set
        if loc["status"] != "ok":
            result = "defer"
            note = loc["note"]
        elif ckpt_match and set_match:
            result = "match"
            note = ""
            matched += 1
        else:
            diffs = []
            if not ckpt_match:
                diffs.append("checkpoint")
            if not set_match:
                diffs.append("validator-set")
            result = "generation-mismatch" if generation == "MISMATCH" else "mismatch"
            note = ",".join(diffs)
            mismatched += 1
        rows.append({
            "epoch": epoch,
            "local_checkpoint": loc["checkpoint"],
            "ref_checkpoint": ref["checkpoint"],
            "checkpoint_match": ckpt_match,
            "validator_match": set_match,
            "result": result,
            "note": note,
        })
    ref_epochs = set(ref_hist)
    for epoch in sorted(local):
        if epoch in ref_epochs:
            continue
        local_only += 1
        rows.append({
            "epoch": epoch,
            "local_checkpoint": local[epoch]["checkpoint"],
            "ref_checkpoint": "",
            "checkpoint_match": False,
            "validator_match": False,
            "result": "local-only",
            "note": local[epoch]["note"],
        })

    with open(os.path.join(directory, "compare.tsv"), "w") as f:
        f.write("epoch\tlocal_checkpoint\tref_checkpoint\tcheckpoint_match\t"
                "validator_match\tresult\tnote\n")
        for r in rows:
            f.write("\t".join([
                str(r["epoch"]), r["local_checkpoint"], r["ref_checkpoint"],
                "t" if r["checkpoint_match"] else "f",
                "t" if r["validator_match"] else "f",
                r["result"], r["note"],
            ]) + "\n")

    overlapping = matched + mismatched
    if mismatched:
        code = 1
        verdict = "MISMATCH"
    elif overlapping:
        code = 0
        verdict = "MATCH"
    else:
        code = 0 if allow_no_overlap else 2
        verdict = "NO-OVERLAP"

    # final verification: the last local (ok) step against prod L1 current
    local_head = None
    for epoch in reversed(local_order):
        if local[epoch]["status"] == "ok":
            local_head = local[epoch]
            break
    final_result = "UNAVAILABLE"
    final_note = ""
    if local_head is not None and ref_current is not None:
        try:
            ref_cur_set = encode_validator_set(decode_validator_set(ref_current["validator_set"]))
        except ValueError:
            ref_cur_set = ref_current["validator_set"]
        head_ckpt = local_head["checkpoint"] == ref_current["checkpoint"]
        head_epoch = local_head["epoch"] == ref_current["epoch"]
        head_set = (bool(local_head["validator_set_bytes"])
                    and local_head["validator_set_bytes"] == ref_cur_set)
        if head_ckpt and head_epoch and head_set:
            final_result = "MATCH"
        else:
            diffs = []
            if not head_epoch:
                diffs.append("epoch")
            if not head_ckpt:
                diffs.append("checkpoint")
            if not head_set:
                diffs.append("validator-set")
            final_result = "MISMATCH"
            final_note = ",".join(diffs)

    summary = {
        "verdict": verdict,
        "exit_code": code,
        "l0_genesis": genesis,
        "l1_bootstrap_genesis": ref_genesis,
        "generation": generation,
        "l0_slots_per_epoch": st["slots"],
        "l0_max_chainlength": int(st["meta"].get("max_chainlength", "0") or 0),
        "l0_chain_blocks_synced": st["chain"][-1][0] if st["chain"] else 0,
        "local_steps": len(local),
        "local_ok": sum(1 for v in local.values() if v["status"] == "ok"),
        "local_deferred": sum(1 for v in local.values() if v["status"] != "ok"),
        "local_head_epoch": local_head["epoch"] if local_head else None,
        "local_head_checkpoint": local_head["checkpoint"] if local_head else None,
        "local_head_validator_digest": local_head["validator_set_digest"] if local_head else None,
        "local_history_digest": local_head["step_digest"] if local_head else None,
        "ref_history_rows": len(ref_hist),
        "ref_current_epoch": ref_current["epoch"] if ref_current else None,
        "ref_current_checkpoint": ref_current["checkpoint"] if ref_current else None,
        "ref_bootstrap_epoch": ref_bootstrap["epoch"] if ref_bootstrap else None,
        "ref_bootstrap_checkpoint": ref_genesis,
        "final_result": final_result,
        "final_note": final_note,
        "matched": matched,
        "mismatched": mismatched,
        "local_only": local_only,
        "ref_only": ref_only,
    }
    with open(os.path.join(directory, "summary.txt"), "w") as f:
        for k in sorted(summary):
            f.write("%s=%s\n" % (k, summary[k]))
    with open(os.path.join(directory, "compare.json"), "w") as f:
        json.dump({"summary": summary, "rows": rows}, f, indent=2, sort_keys=True)
    return summary


def make_selftest_export(directory, tamper=False):
    """Build a deterministic synthetic export: 3 L0 epochs + matching L1 ref."""
    l0 = os.path.join(directory, "l0")
    l1 = os.path.join(directory, "l1")
    os.makedirs(l0, exist_ok=True)
    os.makedirs(l1, exist_ok=True)
    slots = 8
    slot_ms = 12000
    genesis = sha256(b"genesis").hex()
    pubkeys = [sha256(b"v1").hex(), sha256(b"v2").hex(), sha256(b"v3").hex()]
    amounts = [40_000_000_000, 32_000_000_000, 10_000_000_000]
    # Tip stake state after an inactivity leak at epoch 5 (delta rows below):
    # v1 leaked 10e9. The active set for epochs 1..3 must still use the
    # pre-leak balance capped at MAX_EFFECTIVE_BALANCE.
    tip_amounts = [30_000_000_000, 32_000_000_000, 10_000_000_000]
    cap = 32_000_000_000
    expected_weights = [min(a, cap) for a in amounts]

    def vset_ascii():
        return ";".join("%s:%d:::%d::%d:1" % (pk, amt, 1, 0)
                        for pk, amt in zip(pubkeys, expected_weights))

    blocks = []
    pos_rows = []
    bodies = []
    ref_rows = []
    chain_rows = []
    epoch_rows = []
    stake_rows = [(pk, str(amt), "0", "f", "f", "f")
                  for pk, amt in zip(pubkeys, tip_amounts)]
    meta = [
        ("max_chainlength", str(3 * slots)),
        ("genesis_hash", genesis),
        ("window_start", "0"),
        ("slots_per_epoch", str(slots)),
        ("slot_interval_ms", str(slot_ms)),
        ("max_effective_balance", str(cap)),
        ("min_stake", "0"),
        ("source_l0", "selftest"),
        ("exported_at", "selftest"),
    ]
    blocks.append((genesis, 0, "BLOCKTYPE_INITIAL", 0, "00" * 32, "00" * 32, "t", 0, 0))
    ckpt_hashes = {e: sha256(("ckpt-%d" % e).encode()).hex() for e in (1, 2, 3)}
    prev_hash = ""
    for cl in range(1, 3 * slots + 1):
        h = ckpt_hashes.get(cl // slots) if cl % slots == 0 else None
        h = h or sha256(("reward-%d" % cl).encode()).hex()
        chain_rows.append((cl, h, prev_hash))
        prev_hash = h
    for epoch in (1, 2, 3):
        cl = epoch * slots
        h = ckpt_hashes[epoch]
        slot = epoch * 10 * slots  # slot epoch = epoch * 10
        inserttime = SLOT_GENESIS_MS + slot * slot_ms
        blocks.append((h, cl, "BLOCKTYPE_BEACON", cl,
                       sha256(("prev-%d" % epoch).encode()).hex(),
                       sha256(("branch-%d" % epoch).encode()).hex(),
                       "t", cl, inserttime))
        epoch_rows.append((epoch, cl, h, cl, inserttime))
        # casper ckpt row (ASCII <hash>,<justified>,<finalized>)
        pos_rows.append(("casper", "ckpt_%d" % epoch,
                         ("%s,true,true" % h).encode().hex()))
        # chainlen row cl_<cl> -> hash
        pos_rows.append(("chainlen", "cl_%d" % cl, bytes.fromhex(h).hex()))
        # slotmap row beacon_<slot> -> hash
        pos_rows.append(("slotmap", "beacon_%d" % slot, bytes.fromhex(h).hex()))
        # posvalidators shared row for the slot epoch (only epochs 1 and 2;
        # epoch 3 must fall back to the stake derivation + leak rollback)
        if epoch <= 2:
            pos_rows.append(("posvalidators", "validators_%d" % (slot // slots),
                             vset_ascii().encode().hex()))
        pos_rows.append(("leak", "delta_5_%s" % pubkeys[0],
                         ("v2:%d:%d:%d" % (amounts[0], tip_amounts[0],
                                           amounts[0] - tip_amounts[0])).encode().hex()))
        # block body carrying a compact SlotData payload (version 5) with slot
        payload = bytes([5]) + struct.pack(">q", slot) + b"\x00" * 16
        tx = (b"\x01\x00\x00\x00" + b"\x09SlotData2"
              + bytes([len(payload)]) + payload + b"\x00" * 8)
        bodies.append((h, base64.b64encode(tx).decode()))
        # L1 reference state for this epoch (matching checkpoint + validator set)
        set_bytes = encode_validator_set(list(zip(pubkeys, expected_weights)))
        if tamper and epoch == 3:
            set_bytes = encode_validator_set(list(zip(pubkeys, [expected_weights[0], expected_weights[1], 1])))
        state = (struct.pack(">i", 1) + struct.pack(">i", 2) + b"L0"
                 + struct.pack(">q", epoch) + bytes.fromhex(h) + bytes.fromhex(h)
                 + struct.pack(">i", len(set_bytes)) + set_bytes)
        ref_rows.append(("history:L0:%d:%s" % (epoch, h), state.hex()))
        if epoch == 3:
            boot = (struct.pack(">i", 1) + struct.pack(">i", 2) + b"L0"
                    + struct.pack(">q", 0) + bytes.fromhex(genesis) + bytes.fromhex(genesis)
                    + struct.pack(">i", len(set_bytes)) + set_bytes)
            ref_rows.append(("bootstrap:L0", boot.hex()))
            cur = (struct.pack(">i", 1) + struct.pack(">i", 2) + b"L0"
                   + struct.pack(">q", epoch) + bytes.fromhex(h) + bytes.fromhex(h)
                   + struct.pack(">i", len(set_bytes)) + set_bytes)
            ref_rows.append(("current:L0", cur.hex()))

    with open(os.path.join(l0, "meta.tsv"), "w") as f:
        for k, v in meta:
            f.write("%s\t%s\n" % (k, v))
    with open(os.path.join(l0, "blocks.tsv"), "w") as f:
        for b in blocks:
            f.write("\t".join(str(x) for x in b) + "\n")
    with open(os.path.join(l0, "pos_state.tsv"), "w") as f:
        for svc, key, val in pos_rows:
            f.write("%s\t%s\t%s\n" % (svc, key, val))
    with open(os.path.join(l0, "ckpt_bodies.tsv"), "w") as f:
        for h, b64 in bodies:
            f.write("%s\t%s\n" % (h, b64))
    with open(os.path.join(l0, "chain.tsv"), "w") as f:
        for cl, h, prev in chain_rows:
            f.write("%d\t%s\t%s\n" % (cl, h, prev))
    with open(os.path.join(l0, "epochs.tsv"), "w") as f:
        for e, cl, h, height, inserttime in epoch_rows:
            f.write("%d\t%d\t%s\t%d\t%d\n" % (e, cl, h, height, inserttime))
    with open(os.path.join(l0, "stake.tsv"), "w") as f:
        for r in stake_rows:
            f.write("\t".join(r) + "\n")
    with open(os.path.join(l1, "light_client.tsv"), "w") as f:
        for key, val in ref_rows:
            f.write("%s\t%s\n" % (key, val))
    with open(os.path.join(l1, "meta.tsv"), "w") as f:
        f.write("max_chainlength\t24\n")
        f.write("genesis_hash\t%s\n" % sha256(b"l1-genesis").hex())
        f.write("source_l1\tselftest\n")


def rewrite_l1_as_other_generation(directory):
    """Rewrite the synthetic L1 reference to another epoch set/generation."""
    path = os.path.join(directory, "l1", "light_client.tsv")
    out = []
    with open(path) as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) != 2:
                continue
            key, hexval = parts
            if not key.startswith("history:"):
                out.append((key, hexval))
                continue
            raw = bytearray(bytes.fromhex(hexval))
            off = 4 + 4 + 2  # version + chainId "L0"
            epoch = struct.unpack(">q", raw[off:off + 8])[0]
            fake_epoch = 900 + epoch
            raw[off:off + 8] = struct.pack(">q", fake_epoch)
            fake_ckpt = sha256(("other-generation-%d" % epoch).encode())
            raw[off + 8:off + 40] = fake_ckpt
            raw[off + 40:off + 72] = fake_ckpt
            out.append(("history:L0:%d:%s" % (fake_epoch, fake_ckpt.hex()), raw.hex()))
    with open(path, "w") as f:
        for key, hexval in out:
            f.write("%s\t%s\n" % (key, hexval))


def print_summary(summary, as_json):
    if as_json:
        print(json.dumps(summary, indent=2, sort_keys=True))
        return
    print("[resetsimu] verdict: %s (exit %d)" % (summary["verdict"], summary["exit_code"]))
    print("[resetsimu] generation: %s (L0 genesis %s, L1 bootstrap %s)" % (
        summary["generation"], summary["l0_genesis"] or "-",
        summary["l1_bootstrap_genesis"] or "-"))
    print("[resetsimu] synced reward chain: %d block(s); local history: %d step(s), %d ok, %d deferred" % (
        summary["l0_chain_blocks_synced"], summary["local_steps"],
        summary["local_ok"], summary["local_deferred"]))
    print("[resetsimu] local head: epoch %s checkpoint %s digest %s" % (
        summary["local_head_epoch"], summary["local_head_checkpoint"],
        summary["local_history_digest"]))
    print("[resetsimu] prod L1: %d history row(s), current epoch %s checkpoint %s, bootstrap epoch %s" % (
        summary["ref_history_rows"], summary["ref_current_epoch"],
        summary["ref_current_checkpoint"], summary["ref_bootstrap_epoch"]))
    print("[resetsimu] compare: matched=%d mismatched=%d local-only=%d ref-only=%d" % (
        summary["matched"], summary["mismatched"], summary["local_only"],
        summary["ref_only"]))
    print("[resetsimu] final result vs prod L1 current: %s%s" % (
        summary["final_result"],
        (" (" + summary["final_note"] + ")") if summary["final_note"] else ""))
    if summary["generation"] == "MISMATCH":
        print("[resetsimu] NOTE: prod L1 tracks a different L0 generation "
              "(bootstrap %s, local L0 genesis %s); epochs cannot match."
              % (summary["l1_bootstrap_genesis"], summary["l0_genesis"]))
        print("[resetsimu] NOTE: verify the L1 reference against its own generation with "
              "--l0-dump <snapshot of %s> (helper/prod/resetsimu.md); prod L1 "
              "needs a re-bootstrap on the current L0 genesis before this run can match."
              % (summary["l1_bootstrap_genesis"][:16] or "that generation"))


def main(argv):
    mode = argv[1] if len(argv) > 1 else ""
    directory = argv[2] if len(argv) > 2 else ""
    if mode == "selftest-make":
        make_selftest_export(directory, tamper=(len(argv) > 3 and argv[3] == "tamper"))
        return 0
    if mode == "selftest-nooverlap":
        rewrite_l1_as_other_generation(directory)
        return 0
    from_epoch = int(argv[3]) if len(argv) > 3 and argv[3] else None
    to_epoch = int(argv[4]) if len(argv) > 4 and argv[4] else None
    max_steps = int(argv[5]) if len(argv) > 5 and argv[5] else 0
    allow_no_overlap = len(argv) > 6 and argv[6] == "1"
    as_json = len(argv) > 7 and argv[7] == "1"
    if mode == "simulate":
        result = simulate(directory, from_epoch, to_epoch, max_steps)
        print("[resetsimu] simulated %d step(s) into %s (mode=%s)" % (
            len(result["steps"]), os.path.join(directory, "history.tsv"),
            "full-sync" if result["full_history"] else "retained"))
        return 0
    if mode == "compare":
        summary = compare(directory, allow_no_overlap)
        print_summary(summary, as_json)
        return summary["exit_code"]
    print("unknown mode " + mode, file=sys.stderr)
    return 3


if __name__ == "__main__":
    sys.exit(main(sys.argv))
PY
}

cmd_simulate() {
    local dir="$1"
    [ -d "$dir/l0" ] || die "missing export directory ${dir}/l0"
    log "simulate: building the local consensus-reset snapshot history from ${dir}"
    run_python simulate "$dir" "${FROM_EPOCH:-}" "${TO_EPOCH:-}" "$MAX_STEPS" || die "simulate failed"
    log "simulate: history steps written to ${dir}/history.tsv"
}

cmd_compare() {
    local dir="$1"
    local rc
    run_python compare "$dir" "${FROM_EPOCH:-}" "${TO_EPOCH:-}" "$MAX_STEPS" \
        "$ALLOW_NO_OVERLAP" "$JSON_OUT"
    rc=$?
    return "$rc"
}

cmd_run() {
    [ -n "$WORK_DIR" ] || WORK_DIR="$RESETSIMU_WORK/$(date -u +%Y%m%dT%H%M%SZ)"
    cmd_export
    cmd_simulate "$WORK_DIR"
    local rc
    cmd_compare "$WORK_DIR"
    rc=$?
    if [ "$USE_LOCAL_DB" = "1" ]; then
        if local_pg_ok; then
            log "local: loading the export and history into ${RESETSIMU_LOCAL_DB} on ${RESETSIMU_LOCAL_PG}"
            load_export_into_local_db "$WORK_DIR"
        else
            warn "local postgres '${RESETSIMU_LOCAL_PG}' is not running; results are file-only in ${WORK_DIR}"
        fi
    fi
    log "artifacts: ${WORK_DIR}"
    return "$rc"
}

cmd_down() {
    if ! local_pg_ok; then
        log "local postgres '${RESETSIMU_LOCAL_PG}' not running; nothing to drop"
        return 0
    fi
    log "local: dropping database ${RESETSIMU_LOCAL_DB} on ${RESETSIMU_LOCAL_PG}"
    local_psql postgres <<SQL
DROP DATABASE IF EXISTS "${RESETSIMU_LOCAL_DB}" WITH (FORCE);
SQL
}

cmd_selftest() {
    local tmp rc
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' RETURN
    log "selftest: synthetic L0 export + matching L1 reference"
    run_python selftest-make "$tmp/pos" || die "cannot build synthetic export"
    run_python simulate "$tmp/pos" "" "" "" || die "selftest simulate failed"
    local steps
    steps="$(awk 'END{print NR-1}' "$tmp/pos/history.tsv")"
    [ "$steps" = "3" ] || die "selftest expected 3 history steps, got ${steps}"
    run_python compare "$tmp/pos" "" "" "" 0 0
    rc=$?
    [ "$rc" = "0" ] || die "selftest expected exit 0 (match), got ${rc}"
    grep -q '^verdict=MATCH$' "$tmp/pos/summary.txt" || die "selftest verdict is not MATCH"
    grep -q 'validator-set-derived' "$tmp/pos/history.tsv" \
        || die "selftest did not exercise the stake-derived validator set"
    log "selftest: positive case PASS (3 steps, MATCH, derived set + leak rollback)"

    log "selftest: tampered L1 validator set must be detected"
    run_python selftest-make "$tmp/neg" tamper || die "cannot build tampered export"
    run_python simulate "$tmp/neg" "" "" "" || die "selftest negative simulate failed"
    run_python compare "$tmp/neg" "" "" "" 0 0 >/dev/null
    rc=$?
    [ "$rc" = "1" ] || die "selftest expected exit 1 (mismatch), got ${rc}"
    grep -q '^verdict=MISMATCH$' "$tmp/neg/summary.txt" || die "selftest verdict is not MISMATCH"
    grep -q 'validator-set' "$tmp/neg/compare.tsv" || die "selftest did not report validator-set diff"
    log "selftest: negative case PASS (mismatch detected)"

    log "selftest: missing overlap must be reported as NO-OVERLAP"
    run_python selftest-nooverlap "$tmp/pos" || die "cannot rewrite L1 reference"
    run_python compare "$tmp/pos" "" "" "" 0 0 >/dev/null
    rc=$?
    [ "$rc" = "2" ] || die "selftest expected exit 2 (no overlap), got ${rc}"
    grep -q '^verdict=NO-OVERLAP$' "$tmp/pos/summary.txt" || die "selftest verdict is not NO-OVERLAP"
    log "selftest: no-overlap case PASS"

    log "selftest: two independent simulations must be byte-identical (determinism)"
    local i
    for i in 1 2; do
        run_python selftest-make "$tmp/det${i}" || die "cannot build determinism export ${i}"
        run_python simulate "$tmp/det${i}" "" "" "" >/dev/null || die "determinism simulate ${i} failed"
    done
    cmp -s "$tmp/det1/history.tsv" "$tmp/det2/history.tsv" \
        || die "history.tsv differs between two independent simulations"
    cmp -s "$tmp/det1/history_sets.tsv" "$tmp/det2/history_sets.tsv" \
        || die "history_sets.tsv differs between two independent simulations"
    cmp -s "$tmp/det1/history.jsonl" "$tmp/det2/history.jsonl" \
        || die "history.jsonl differs between two independent simulations"
    log "selftest: determinism case PASS (identical history.tsv, history.jsonl, history_sets.tsv)"
    log "selftest: ALL PASS"
}

# ── argument parsing ──────────────────────────────────────────────────────
CMD="run"
[ $# -gt 0 ] && case "$1" in
    run|export|simulate|compare|selftest|down|help|-h|--help) CMD="$1"; shift ;;
esac
while [ $# -gt 0 ]; do
    case "$1" in
        --dir) WORK_DIR="${2:-}"; shift 2 ;;
        --from-epoch) FROM_EPOCH="${2:-}"; shift 2 ;;
        --to-epoch) TO_EPOCH="${2:-}"; shift 2 ;;
        --max-steps) MAX_STEPS="${2:-}"; shift 2 ;;
        --window) WINDOW="${2:-}"; shift 2 ;;
        --slots) SLOTS="${2:-}"; shift 2 ;;
        --slot-ms) SLOT_MS="${2:-}"; shift 2 ;;
        --max-effective-balance) MAX_EFFECTIVE_BALANCE="${2:-}"; shift 2 ;;
        --min-stake) MIN_STAKE="${2:-}"; shift 2 ;;
        --no-local-db) USE_LOCAL_DB=0; shift ;;
        --l0-dump) L0_DUMP="${2:-}"; shift 2 ;;
        --l0-max-chainlength) L0_MAX_CHAINLENGTH="${2:-}"; shift 2 ;;
        --allow-no-overlap) ALLOW_NO_OVERLAP=1; shift ;;
        --json) JSON_OUT=1; shift ;;
        -h|--help) CMD="help"; shift ;;
        *) die "unknown argument: $1" ;;
    esac
done

case "$CMD" in
    help) usage ;;
    selftest) cmd_selftest ;;
    down) cmd_down ;;
    export)
        cmd_export
        log "export artifacts: ${WORK_DIR}"
        ;;
    simulate)
        [ -n "$WORK_DIR" ] || WORK_DIR="$(ls -1dt "$RESETSIMU_WORK"/*/ 2>/dev/null | head -n 1 | sed 's:/*$::')"
        [ -n "$WORK_DIR" ] || die "--dir is required (no export found under $RESETSIMU_WORK)"
        cmd_simulate "$WORK_DIR"
        if [ "$USE_LOCAL_DB" = "1" ] && local_pg_ok; then
            load_export_into_local_db "$WORK_DIR"
        fi
        ;;
    compare)
        [ -n "$WORK_DIR" ] || WORK_DIR="$(ls -1dt "$RESETSIMU_WORK"/*/ 2>/dev/null | head -n 1 | sed 's:/*$::')"
        [ -n "$WORK_DIR" ] || die "--dir is required (no export found under $RESETSIMU_WORK)"
        cmd_compare "$WORK_DIR"
        rc=$?
        exit "$rc"
        ;;
    run)
        cmd_run
        rc=$?
        exit "$rc"
        ;;
    *)
        die "unknown command: $CMD"
        ;;
esac
