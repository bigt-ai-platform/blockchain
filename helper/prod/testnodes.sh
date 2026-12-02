#!/usr/bin/env bash
# testnodes.sh — hermetic local testnet (default 3 nodes, NNODES env to vary)
# for fast sync/kafka/finality/leave/join
# iteration. Runs everything on ONE host against the real validator_common.sh,
# on dedicated ports (82xx/93xx/94xx/304xx) so it never touches a live mesh.
#
# Usage:
#   testnodes.sh up        start pg+kafka (if needed) + N fresh nodes (wipe state
#                          unless NO_WIPE=1); records image digest
#   testnodes.sh digestcheck verify running containers match recorded digest
#   testnodes.sh fault ...   chaos controls: pause N SECS | cpu N CPUS [SECS] |
#                          partition N [SECS] | loss N 0.01-1.0 [SECS] |
#                          delay N MS [JITTER] [SECS] (needs NET_IFACE) | heal N.
#                          every action lands in WORKDIR/fault-schedule.log
#   testnodes.sh fault-run FILE  run a "T+<secs> <fault args>" schedule
#                          (lines starting with # are comments)
#   testnodes.sh stake     fund + stakeDeposit + activateValidator on all nodes
#   testnodes.sh status    tips + finalized length per node (+ container states)
#   testnodes.sh verify    cross-node acceptance: exact expected membership,
#                          per-node validators + finalized roots (all equal,
#                          non-empty, non-regressing), chain spread + lag limits,
#                          common-height hash agreement, vote telemetry check.
#                          Intentional outages MUST be declared via DOWN_NODES
#                          (csv of indices, e.g. DOWN_NODES=2); the expected
#                          count is never reduced from observations.
#   testnodes.sh finality [MIN]   wait until finalizedChainLength >= MIN (default 33)
#   testnodes.sh relfinality [EPOCHS] [TIMEOUT]
#                          relative gate: every expected node advances finality
#                          past its snapshot within EPOCHS (default 3)
#   testnodes.sh progress [SECS]   every expected node's chainlength must grow
#                          within SECS (default 240) — a healthy majority must
#                          not hide one wedged process
#   testnodes.sh forkrate [--assert]  per-node non-chain beacons, sibling heights, pos_state
#                          selection state + checkpoint counts (fork-rate metric).
#                          --assert fails closed on sibling_hts > SIB_MAX and on
#                          nonchain growth past NONCHAIN_DELTA_MAX vs baseline.
#   testnodes.sh justsplit  justified-epoch agreement gate (getOptimisticFinality):
#                          fail when any two expected-up nodes disagree on
#                          justifiedEpoch or justifiedBlockHash — the L0
#                          justified-checkpoint split signature (2026-09-23).
#   testnodes.sh repro-justified [--mode=stagger|split|inject] [--force]
#                          [--observe=SECS]
#                          Reproduce the prod justified-checkpoint deadlock on
#                          a live local mesh (must already be `up`+`staked`
#                          with finality ≥33). Modes:
#                            stagger — rolling NO_WIPE restarts spaced across
#                                      epoch boundaries (prod upgrade shape);
#                            split   — rotate quorum pairs (stop 2 → nodes 0/1
#                                      justify, swap) then heal;
#                            inject  — deterministic SQL: write divergent
#                                      ckpt_<epoch> rows into pos_state and
#                                      bounce nodes (--force implies inject).
#                          Exit 0 = deadlock signature reproduced (divergent
#                          justified epochs + refusal log or frozen finality),
#                          2 = not reproduced (mesh still healthy), 1 = setup
#                          failure. Observe window defaults to 600s.
#   testnodes.sh leave N   signed BLOCKTYPE_EXIT for node N, stop it, drop from seeds
#   testnodes.sh join N    (re-)create node N with FRESH keys, seed it, stake it
#   testnodes.sh transfer  submit one transfer via node-0, require visibility on all
#   testnodes.sh orderhealth order-lane gate: getOrdersTicker chart paths (the
#                          NPE regression) + getOrders must answer without an
#                          errorcode on every expected-up node (no-op on L0)
#   testnodes.sh down      stop everything, drop test databases
#   testnodes.sh all       up → stake → finality → transfer → forkrate --assert →
#                          leave 2 → verify → join 2 → stake 2 → relfinality →
#                          verify → forkrate --assert → transfer → progress →
#                          initsync (full fail-closed regression; log gates
#                          throughout)
#   testnodes.sh initsync [--node=N] [SECS]
#                          COLD-NODE INIT-SYNC gate — the prod observer
#                          simulation. Wipes node N's chain database (default:
#                          the last node, SYNC_NODE=N overrides), restarts it
#                          empty, and requires it to catch up to the peers'
#                          confirmed tip AND their finalized checkpoint within
#                          SECS (default INITSYNC_TIMEOUT=900). Fail-closed on:
#                            • timeout  — never reaches the peer tip;
#                            • stall    — chainlength frozen while behind (the
#                                         2026-09 wedge: a fresh node parked at
#                                         cl=3 with finalizedChainLength=null
#                                         because the referenced parallel-beacon
#                                         repair ran only AFTER the whole chain
#                                         pull and the readiness loop never
#                                         started);
#                            • no peer history — mesh not up/staked yet.
#                          Env: SYNC_NODE, INITSYNC_TIMEOUT (900),
#                          INITSYNC_POLL (5s), INITSYNC_STALL (120s without
#                          chainlength movement), INITSYNC_LOGCHECK=1 to also
#                          fail on new suspicious lines during the catch-up
#                          window (cold-boot retry noise makes this opt-in).
#
# Env overrides: WORKDIR (default /tmp/bt4test), IMAGE (server image; default
# PINNED per CHAIN lane — :latest needs IMAGE_ALLOW_LATEST=1),
# IMAGE_BUILD=1 (build from checked-out git SHA instead of pulling),
# CHAIN=L0|ordermatch (server chain + store domain + kafka topics + image),
# PGPORT (local postgres port, default 21532),
# PGDATA_ROOT (host path backing the postgres datadir,
#   default /data/vm/test-bigtai-postgres/var/lib/postgresql/data — survives
#   container recreation and lives on the big disk, not the root fs),
# KAFKA (default localhost:9092),
# SLOT_MS (pos.slotIntervalMs, default 12000 — prod value. With the 8-slot
# epochs of MainNetParams finality ≈ 2 epochs ≈ 3.2 min. 6 s slots were
# tried for speed but split the mesh three times (nodes freeze on short
# forks at 3-5 nodes; 2 s forks even 3 nodes) — the receive→connect pipeline
# needs the full 12 s to adopt each proposer block reliably),
#   READINESS_MIN (bigtangle.readinessTimeoutMinutes, default 10),
#   PER_NODE_PG=1 (dedicated postgres per node) + PGSET="0,1,0" (node 2 shares
#   node 0's postgres = co-location stress lane), NO_WIPE=1 (restart from
#   long-lived state: keep DBs/keys/genesis/offsets), DOWN_NODES/SPREAD_MAX/
#   LAG_MAX/SIB_MAX/NONCHAIN_DELTA_MAX/QUAR_REPEAT_MAX (fail-closed gates),
#   FAULTS via `fault`/`fault-run` (schedule artifact: fault-schedule.log),
#   NET_IFACE (dedicated iface for delay faults; unset = delay refuses),
# XMX (per-node JVM heap, default 3g — 3 nodes ≈ 11G RSS, sized for a 16G host;
#   lower it on smaller machines, e.g. XMX=1200m testnodes.sh up).
# Fail-closed health gates (2026-09-20 finality incident follow-up):
#   DOWN_NODES (default empty) — csv of node indices INTENTIONALLY down
#     (e.g. DOWN_NODES=2 after `leave 2`). verify requires every other node
#     reachable and fails on any undeclared outage; the count is never
#     lowered from observations.
#   SPREAD_MAX (default 32) — max allowed max(cl)-min(cl) across expected nodes.
#   LAG_MAX (default 128) — max allowed per-node cl-finalized (production
#     alert outer bounds; tighten where deterministic).
#   SIB_MAX (default 0) — max tolerated confirmed sibling heights in
#     `forkrate --assert`.
#   NONCHAIN_DELTA_MAX (default 10) — max tolerated growth of unconfirmed
#     beacons between `forkrate --assert` baselines.
#   QUAR_REPEAT_MAX (default 2) — fail when one block hash is quarantined more
#     than this many times inside one log window (wedged reconnect loop).
DOWN_NODES="${DOWN_NODES:-}"
SPREAD_MAX="${SPREAD_MAX:-32}"
LAG_MAX="${LAG_MAX:-128}"
SIB_MAX="${SIB_MAX:-0}"
NONCHAIN_DELTA_MAX="${NONCHAIN_DELTA_MAX:-10}"
QUAR_REPEAT_MAX="${QUAR_REPEAT_MAX:-2}"
# cold-node init-sync gate (`initsync`)
SYNC_NODE="${SYNC_NODE:-}"
INITSYNC_TIMEOUT="${INITSYNC_TIMEOUT:-900}"
INITSYNC_POLL="${INITSYNC_POLL:-5}"
INITSYNC_STALL="${INITSYNC_STALL:-120}"
INITSYNC_LOGCHECK="${INITSYNC_LOGCHECK:-0}"
set -euo pipefail

# Use Java 25 if available (classes are compiled for class file version 69)
if [ -x /tmp/opencode/jdk25/bin/java ]; then
    export JAVA_HOME=/tmp/opencode/jdk25
    export PATH=$JAVA_HOME/bin:$PATH
elif [ -x /home/jcui/.local/java-25/bin/java ]; then
    export JAVA_HOME=/home/jcui/.local/java-25
    export PATH=$JAVA_HOME/bin:$PATH
fi

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
VALSRC="${ROOT}/helper/prod/validators"
WORKDIR="${WORKDIR:-/tmp/bt4test}"
IMAGE="${IMAGE:-}"
# Resolve the default image from the chain lane (never hardcode :latest as
# the silent default — IMAGE_ALLOW_LATEST=1 opts back into it explicitly).
resolve_image() {
    if [ -z "${IMAGE:-}" ]; then
        case "${CHAIN:-L0}" in
            ordermatch) IMAGE="ghcr.io/bigt-ai-platform/l1-order-server:0.6.18" ;;
            *) IMAGE="ghcr.io/bigt-ai-platform/layer0-server:0.6.18" ;;
        esac
        log "IMAGE unset — defaulting to ${IMAGE} (pin via IMAGE= or IMAGE_BUILD=1)"
    fi
    case "$IMAGE" in
        *:latest) [ "${IMAGE_ALLOW_LATEST:-0}" = "1" ] || \
            die "IMAGE ${IMAGE} uses :latest — pin a version (or IMAGE_ALLOW_LATEST=1); digest recorded at up" ;;
    esac
}

image_module_of_chain() { # docker build module for IMAGE_BUILD
    case "${CHAIN:-L0}" in ordermatch) printf 'l1-order-server';; *) printf 'layer0-server';; esac
}

maybe_build_image() { # IMAGE_BUILD=1: build from the checked-out git SHA
    [ "${IMAGE_BUILD:-0}" = "1" ] || return 0
    local sha module tag jar
    sha="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo nogit)"
    module="$(image_module_of_chain)"
    tag="test-${sha}"
    jar="$(ls -t "${ROOT}/${module}/target/${module}-"*-exec.jar 2>/dev/null | head -1 || true)"
    if [ -z "$jar" ]; then
        log "building ${module} exec jar from source (prereq for IMAGE_BUILD)"
        ( export JAVA_HOME="${JAVA_HOME:-/opt/jdk25}"; export PATH="$JAVA_HOME/bin:$PATH";
          mvn -q -DskipTests package -pl "$module" -am -f "${ROOT}/pom.xml" ) || die "mvn package failed"
        jar="$(ls -t "${ROOT}/${module}/target/${module}-"*-exec.jar 2>/dev/null | head -1 || true)"
        [ -n "$jar" ] || die "no exec jar after package"
    fi
    log "building test image ${module}:${tag} from ${jar}"
    docker build -t "ghcr.io/bigt-ai-platform/${module}:${tag}" \
        -f "${ROOT}/${module}/Dockerfile" "${ROOT}/${module}" >/dev/null || die "docker build failed"
    IMAGE="ghcr.io/bigt-ai-platform/${module}:${tag}"
}

record_digest() { # pin the exact runtime bits started by `up`
    local iid digests
    iid="$(docker inspect "${IMAGE}" --format '{{.Id}}' 2>/dev/null || true)"
    digests="$(docker inspect "${IMAGE}" --format '{{join .RepoDigests ","}}' 2>/dev/null || true)"
    [ -n "$iid" ] || die "cannot inspect image ${IMAGE} — pull/build it first"
    { echo "IMAGE=${IMAGE}"; echo "ID=${iid}"; echo "DIGESTS=${digests}";
      echo "SHA=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo nogit)"; } > "${WORKDIR}/image.digest"
    log "image pinned: ${IMAGE} ${iid} ${digests}"
}

cmd_digestcheck() { # every running node must match the recorded digest
    [ -f "${WORKDIR}/image.digest" ] || die "no ${WORKDIR}/image.digest — run up first"
    local want i iid
    want="$(grep '^ID=' "${WORKDIR}/image.digest" 2>/dev/null | cut -d= -f2- || true)"
    [ -n "$want" ] || die "image.digest has no ID"
    for i in $(seq 0 $((NNODES - 1))); do
        docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || continue
        iid="$(docker inspect "${CONTAINER_PREFIX}node-${i}-server" --format '{{.Image}}' 2>/dev/null || true)"
        [ "$iid" = "$want" ] || die "node-${i} runs ${iid}, want ${want} — source/runtime differ"
    done
    log "digestcheck clean: all running nodes match ${want}"
}
PGPORT="${PGPORT:-21532}"
PGDATA_ROOT="${PGDATA_ROOT:-/data/vm/test-bigtai-postgres/var/lib/postgresql/data}"
KAFKA="${KAFKA:-localhost:9092}"
SLOT_MS="${SLOT_MS:-12000}"
READINESS_MIN="${READINESS_MIN:-10}"
XMX="${XMX:-3g}"
NNODES="${NNODES:-3}"
BENCH_WALLETS="${BENCH_WALLETS:-0}"
BENCH_FUND="${BENCH_FUND:-50000}"
# Isolatable mesh identity: a DIFFERENT container/db prefix than the default
# lets a concurrent mesh (e.g. another agent's /tmp/bt4test run) not wipe this
# one via docker rm -f bt4-* / DROP DATABASE bt4_*.
CONTAINER_PREFIX="${CONTAINER_PREFIX:-bt4-node-}"
DB_PREFIX="${DB_PREFIX:-bt4}"
# Per-node PostgreSQL isolation (docs/performance.md: "dedicated DB per node is
# mandatory for scale"). With PER_NODE_PG=1 each node i gets its OWN postgres
# container ${DB_PREFIX}-pg-${i} on port PG_PORT_BASE+i instead of all nodes
# hammering one shared instance. Measured on the 5-node mesh: shared-DB
# contention stalled beacon connects -> stale heads -> 359 orphaned beacons vs
# 105 confirmed; per-node DBs -> 26 vs 36 with confirmations flowing.
PER_NODE_PG="${PER_NODE_PG:-0}"
PG_PORT_BASE="${PG_PORT_BASE:-21533}"
# Co-location lane: PGSET maps node -> postgres index (csv, one entry per
# node), so a node can share another node's postgres while keeping its own
# database — the production ordereu1/ordereu3 shape (shared pg, distinct DBs).
# Requires PER_NODE_PG=1. Example (3 nodes, node 2 on node 0's postgres):
#   PER_NODE_PG=1 PGSET="0,1,0". Default (empty) = identity mapping.
PGSET="${PGSET:-}"
# Production chain shape: CHAIN=L0 (default) or ordermatch. Sets SERVER_CHAIN,
# STORE_DOMAIN, the default server image and the Kafka topic chain suffix, so
# the SAME harness drives an L1 release gate (the L0-only harness is not
# sufficient for an L1 release — 2026-09-20 incident).
CHAIN="${CHAIN:-L0}"
# Retained-state mode: NO_WIPE=1 keeps databases, keys, genesis CSV and Kafka
# offsets across `up` (restart-from-long-lived-state instead of always wiping).
# Node dirs with validator.env must already exist from a previous run.
NO_WIPE="${NO_WIPE:-0}"
# Image provenance: IMAGE_BUILD=1 builds the server image from the
# checked-out git SHA (TAG=test-<shortsha>) instead of pulling; the digest of
# whatever image `up` starts is recorded to WORKDIR/image.digest and
# `digestcheck` fails the run if a running container drifts from it — :latest
# must never make source and runtime differ silently.
IMAGE_BUILD="${IMAGE_BUILD:-0}"
PGCONT=test-bigtai-postgres

# Postgres container serving node i (per-node isolation, PGSET co-location,
# or the shared one).
pg_of() { # $1=node-index
    if [ -n "${PGSET:-}" ]; then
        [ "${PER_NODE_PG:-0}" = "1" ] || { echo "PGSET needs PER_NODE_PG=1" >&2; return 1; }
        local idx; idx="$(printf '%s' "$PGSET" | cut -d, -f$(($1 + 1)))"
        [[ "$idx" =~ ^[0-9]+$ ]] || { echo "PGSET has no index for node $1" >&2; return 1; }
        echo "${DB_PREFIX}-pg-${idx}"
        return 0
    fi
    if [ "${PER_NODE_PG:-0}" = "1" ]; then
        echo "${DB_PREFIX}-pg-${1}"
    else
        echo "${PGCONT}"
    fi
}

# Host port of the postgres serving node i (nodes reach it via localhost).
pg_port_of() { # $1=node-index
    if [ -n "${PGSET:-}" ]; then
        local idx; idx="$(printf '%s' "$PGSET" | cut -d, -f$(($1 + 1)))"
        echo $((PG_PORT_BASE + idx)); return 0
    fi
    if [ "${PER_NODE_PG:-0}" = "1" ]; then echo $((PG_PORT_BASE + $1)); else echo "${PGPORT}"; fi
}

# pg index (0-based) serving node i, for validation (pure: no docker).
pg_index_of() { # $1=node-index [$2=PGSET] [$3=NNODES]
    local set="${2:-${PGSET:-}}" n="${3:-${NNODES:-3}}"
    if [ -n "$set" ]; then
        local idx; idx="$(printf '%s' "$set" | cut -d, -f$(($1 + 1)))"
        [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "$n" ] && printf '%s' "$idx" && return 0
        return 1
    fi
    printf '%s' "$1"
}

validate_pgset() { # fail closed on bad co-location maps
    [ -z "${PGSET:-}" ] && return 0
    [ "${PER_NODE_PG:-0}" = "1" ] || die "PGSET needs PER_NODE_PG=1"
    local i n=0
    n="$(printf '%s' "$PGSET" | tr -cd ',' | wc -c)"; n=$((n + 1))
    [ "$n" -eq "$NNODES" ] || die "PGSET has ${n} entries, need ${NNODES} (one per node)"
    for i in $(seq 0 $((NNODES - 1))); do
        pg_index_of "$i" >/dev/null || die "PGSET entry $i invalid (need 0..$((NNODES - 1)))"
    done
}

# psql against the postgres serving node i.
pg_exec() { # $1=node-index  rest=psql args
    local i="$1"; shift
    local cont; cont="$(pg_of "$i")"
    local inner="${PGINNER:-}"
    # Inner port detection: PGINNER is only set by ensure_pg, which runs inside
    # the `up` process — every other command is its OWN process, so an empty
    # PGINNER silently psql'd the wrong port (the DROP DATABASE `|| true`
    # swallowed it, making a "cold wipe" a no-op). Detect once and cache, the
    # way cmd_forkrate already did inline.
    if [ "${PER_NODE_PG:-0}" = "1" ]; then
        # host-networked per-node postgres listens on its own port (pg_port_of),
        # not the image default 5432
        inner="$(pg_port_of "$i")"
    elif [ -z "$inner" ]; then
        if docker exec "$cont" psql -p "${PGPORT}" -U root -d postgres -tc 'SELECT 1' >/dev/null 2>&1; then
            inner="${PGPORT}"
        elif docker exec "$cont" psql -p 5432 -U root -d postgres -tc 'SELECT 1' >/dev/null 2>&1; then
            inner=5432
        else
            inner="${PGPORT}"
        fi
        PGINNER="$inner"
    fi
    docker exec "$cont" psql -p "${inner}" -U root -d postgres "$@"
}
PGINNER="${PGINNER:-}"

log()  { echo "[nodes] $*"; }
die()  { echo "[nodes] FAIL: $*" >&2; exit 1; }

api() { # $1=node-index $2=path $3=json-body → body or empty
    curl -s -m 5 -X POST "http://127.0.0.1:$((8281 + $1))${2}" \
        -H 'Content-Type: application/json' -d "${3}" 2>/dev/null || true
}
jget() { python3 -c "
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print('-'); sys.exit(0)
r = d.get('txReward'); r = json.loads(r) if isinstance(r, str) else (r or {})
key = '$1'
if key == 'chainLength': print(r.get('chainLength', 0))
elif key == 'finalized': print(d.get('finalizedChainLength') if d.get('finalizedChainLength') is not None else '-')
elif key == 'validators':
    v = d.get('text') or d.get('validators')
    v = json.loads(v) if isinstance(v, str) else v
    v = (v or {}).get('validators') if isinstance(v, dict) else v
    print(len(v or []))
else: print('-')" 2>/dev/null || echo -; }

cl_of()       { api "$1" /getChainNumber '{}' | jget chainLength; }
fin_of()      { api "$1" /getChainNumber '{}' | jget finalized; }
valcount_of() { api "$1" /getValidators '{}' | jget validators; }
head_of() { # confirmed head hash (short hex) of node $1
    api "$1" /getChainNumber '{}' | python3 -c "
import sys, json, base64
try:
    d = json.load(sys.stdin); r = d.get('txReward') or {}
    b = (r.get('blockHash') or {}).get('bytes')
    print(base64.b64decode(b).hex()[:16] if b else '-')
except Exception:
    print('-')" 2>/dev/null || echo -
}

pg_mount_ok() { # true when the running container already binds PGDATA_ROOT
    docker inspect "${PGCONT}" --format '{{range .Mounts}}{{.Source}}
{{end}}' 2>/dev/null | grep -Fxq "${PGDATA_ROOT}"
}

ensure_pg() {
    # Per-node mode: one postgres per node so DB contention never stalls the
    # beacon connect pipeline (the documented multi-node fork-churn root cause).
    # With PGSET only the referenced indices are started (a co-location lane
    # like PGSET="0,1,0" needs just pg-0 and pg-1, not a spare pg-2).
    if [ "${PER_NODE_PG:-0}" = "1" ]; then
        local want=" " k
        for k in $(seq 0 $((NNODES - 1))); do want="${want}$(pg_index_of "$k") "; done
        for i in $(seq 0 $((NNODES - 1))); do
            case "$want" in *" $i "*) ;; *) continue;; esac
            local pgc="$(pg_of "$i")" port="$(pg_port_of "$i")"
            if ! (echo > /dev/tcp/127.0.0.1/"${port}") 2>/dev/null; then
                log "starting per-node postgres ${pgc} on :${port} (host network)"
                docker rm -f "${pgc}" >/dev/null 2>&1 || true
                docker run -d --name "${pgc}" --network host \
                    -e POSTGRES_USER=root -e POSTGRES_PASSWORD=test1234 -e POSTGRES_DB=info \
                    -e PGPORT="${port}" \
                    postgres:16 -c port="${port}" -c listen_addresses=localhost -c max_connections=500 >/dev/null
            fi
        done
        sleep 6
        # host network: the in-container port is the node's port — pg_exec
        # derives it per node (pg_port_of), so no shared PGINNER
        PGINNER=""
        return 0
    fi
    # Recreate unless the container is up AND persists its datadir on
    # PGDATA_ROOT: an ephemeral postgres silently loses all chain state on
    # restart, which turns every later run into a confusing full resync.
    if ! pg_mount_ok || ! (echo > /dev/tcp/127.0.0.1/"${PGPORT}") 2>/dev/null; then
        log "starting local postgres (${PGCONT} on :${PGPORT}, datadir ${PGDATA_ROOT}, host network)"
        docker rm -f ${PGCONT} >/dev/null 2>&1 || true
        mkdir -p "${PGDATA_ROOT}"
        docker run -d --name ${PGCONT} --network host \
            -v "${PGDATA_ROOT}:/var/lib/postgresql/data" \
            -e POSTGRES_USER=root -e POSTGRES_PASSWORD=test1234 -e POSTGRES_DB=info \
            -e PGPORT="${PGPORT}" \
            postgres:16 -c port="${PGPORT}" -c listen_addresses=localhost -c max_connections=500 >/dev/null
        sleep 6
    fi
    # existing containers may listen on a non-5432 internal port (e.g. 21532)
    if docker exec ${PGCONT} psql -p "${PGPORT}" -U root -d postgres -tc 'SELECT 1' >/dev/null 2>&1; then
        PGINNER="${PGPORT}"
    elif docker exec ${PGCONT} psql -p ${PGINNER:-5432} -U root -d postgres -tc 'SELECT 1' >/dev/null 2>&1; then
        PGINNER=5432
    else
        die "postgres on :${PGPORT} unreachable"
    fi
}

ensure_kafka() {
    # Local hermetic broker via the shared provisioner (helper/kafka-local.sh):
    # same apache/kafka:3.9.0 image and bt4-kafka/:9092 identity as before,
    # but the broker config is a mounted server.properties — the old
    # `--override` CLI flags are rejected by the image entrypoint and the
    # 1 MB broker default used to silently drop full batch blocks (mesh fork).
    export KAFKA_CONTAINER="${KAFKA_CONTAINER:-bt4-kafka}" KAFKA_HOST_PORT=9092
    case "${CHAIN:-L0}" in
        ordermatch) export KAFKA_CHAINS="${KAFKA_CHAINS:-ordermatch}" ;;
        *) export KAFKA_CHAINS="${KAFKA_CHAINS:-L0}" ;;
    esac
    # shellcheck disable=SC1091
    source "${ROOT}/helper/kafka-local.sh"
    # Retained-state mode keeps offsets (restart-from-long-lived-state);
    # default recreates topics so each run starts hermetic.
    export KAFKA_FRESH_TOPICS="$([ "${NO_WIPE:-0}" = "1" ] && echo 0 || echo 1)"
    kafka_local_ensure || die "local kafka broker failed"
    kafka_local_topics || die "local kafka topics failed"
}

gen_keys() { # → ValidatorKeyTool output lines (uses exec jar, falls back to image)
    local jar
    jar="$(ls -t "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | head -1 || true)"
    if [ -n "$jar" ]; then
        local dir="${WORKDIR}/cp"
        mkdir -p "$dir"
        if [ ! -f "${dir}/.stamp" ] || [ "$jar" -nt "${dir}/.stamp" ]; then
            rm -rf "${dir}/BOOT-INF" "${dir}/.stamp"
            unzip -oq "$jar" 'BOOT-INF/*' -d "$dir" && touch "${dir}/.stamp"
        fi
        java -cp "${dir}/BOOT-INF/classes:${dir}/BOOT-INF/lib/*" net.bigtai.tools.ValidatorKeyTool generate
    else
        docker run --rm --network none --entrypoint java "$IMAGE" \
            -cp /app/app.jar net.bigtai.tools.ValidatorKeyTool generate
    fi
}

gen_keys_for_seed() { # $1=seedHex → ValidatorKeyTool pubkey output lines (fixed identity)
    local jar
    jar="$(ls -t "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | head -1 || true)"
    if [ -n "$jar" ]; then
        local dir="${WORKDIR}/cp"
        mkdir -p "$dir"
        if [ ! -f "${dir}/.stamp" ] || [ "$jar" -nt "${dir}/.stamp" ]; then
            rm -rf "${dir}/BOOT-INF" "${dir}/.stamp"
            unzip -oq "$jar" 'BOOT-INF/*' -d "$dir" && touch "${dir}/.stamp"
        fi
        java -cp "${dir}/BOOT-INF/classes:${dir}/BOOT-INF/lib/*" net.bigtai.tools.ValidatorKeyTool pubkey "$1"
    else
        docker run --rm --network none --entrypoint java "$IMAGE" \
            -cp /app/app.jar net.bigtai.tools.ValidatorKeyTool pubkey "$1"
    fi
}

make_node_env() { # $1=index
    local i="$1" out key pub hash addr
    out="$(gen_keys)"
    key="$(echo "$out" | grep '^POS_VALIDATOR_KEY=' | cut -d= -f2-)"
    pub="$(echo "$out" | grep '^VALIDATOR_PUBKEY=' | cut -d= -f2-)"
    hash="$(echo "$out" | grep '^PUBKEY_HASH=' | cut -d= -f2-)"
    addr="$(echo "$out" | grep '^ADDRESS=' | cut -d= -f2-)"
    [ -n "$key" ] || die "key generation failed"
    cat > "${WORKDIR}/node-${i}/validator.env" <<EOF
NODE_INDEX=${i}
NODE_HOST=127.0.0.1
CONTAINER_PREFIX=${CONTAINER_PREFIX}
# Distinct per node: a shared Kafka consumer-group suffix makes all nodes
# compete for the single-partition chain topics, so only one is served and the
# rest starve (head divergence + zero finality). See AbstractStreamHandler.
CONSUMERIDSUFFIX=node-${i}
POS_VALIDATOR_KEY=${key}
VALIDATOR_PUBKEY=${pub}
PUBKEY_HASH=${hash}
ADDRESS=${addr}
SERVER_PORT=$((8281 + i))
MCMC_PORT=$((8381 + i))
SERVER_PEER_UDP=$((30407 + i * 2))
SERVER_PEER_TCP=$((30408 + i * 2))
SERVER_GOSSIP=$((9421 + i))
DB_NAME=${DB_PREFIX}_${i}
DB_PORT=$(pg_port_of "$i")
KAFKA_BOOTSTRAP=${KAFKA}
JAVA_OPTS_SERVER="-Xmx${XMX} -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=256m -Dbigtangle.readinessTimeoutMinutes=${READINESS_MIN} -Dpos.slotIntervalMs=${SLOT_MS} -Dpos.warmupSlots=${WARMUP_SLOTS:-0} -Ddb.pool.mainMaxSize=${DBPOOL_MAIN:-48} -Ddb.pool.posMaxSize=${DBPOOL_POS:-24}${MEMPOOL_MAX_TX:+ -Dserver.mempoolMaxTx=${MEMPOOL_MAX_TX}}${BATCH_TX_PER_BLOCK:+ -Dbatch.txPerBlock=${BATCH_TX_PER_BLOCK}}"
EOF
    chmod 600 "${WORKDIR}/node-${i}/validator.env"
}

cmd_up() {
    mkdir -p "$WORKDIR"
    validate_pgset
    resolve_image
    maybe_build_image
    # stop leftover node containers FIRST: they keep producing to the kafka
    # topics (resurrecting them mid delete/create) and hold the old DBs.
    for i in $(seq 0 $((NNODES - 1))); do
        docker rm -f "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true
    done
    ensure_pg; ensure_kafka
    # hermetic common.env — same shape as prod, localhost-only
    seeds=""; gossip=""
    for i in $(seq 0 $((NNODES - 1))); do
        seeds="${seeds}${seeds:+,}127.0.0.1:$((8281 + i))"
        gossip="${gossip}${gossip:+,}127.0.0.1:$((9421 + i))"
    done
    # Chain lane: SERVER_CHAIN/STORE_DOMAIN follow CHAIN (ordermatch runs the
    # L1 order server image against the order store domain + ordermatch Kafka
    # topics). Chain-specific scheduler flags stay in start_server (already
    # production-shaped: chainlength/blockbatch/microbatch/initsync on).
    _chain="${CHAIN:-L0}"; _domain=core
    [ "$_chain" = "ordermatch" ] && _domain=order
    cat > "${WORKDIR}/common.env" <<EOF
SERVER_NET=Mainnet
SERVER_CHAIN=${_chain}
STORE_DOMAIN=${_domain}
SERVER_IMAGE=${IMAGE%%:*}
IMAGE_TAG=${IMAGE##*:}
DB_HOSTNAME=localhost
DB_USERNAME=root
DB_PASSWORD=test1234
DB_PORT=${PGPORT}
PG_CONTAINER=${PGCONT}
DOCKER_NETWORK=host
SEED_HOSTS="${seeds}"
GOSSIP_SEEDS="${gossip}"
STAKE_AMOUNT=32000000000
FUND_AMOUNT=160000000
GENESIS_CSV=
# MUST match the nodes' params: SERVER_NET=Mainnet -> MainNetParams has
# slotsPerEpoch=8 (TestParams would be 32). Drives the leave poll timeout,
# the join stamp gate and verify_network's epoch math.
POS_SLOTS_PER_EPOCH=8
JAVA_OPTS_SERVER="-Xmx${XMX} -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=256m -Dpos.warmupSlots=${WARMUP_SLOTS:-0} -Ddb.pool.mainMaxSize=${DBPOOL_MAIN:-48} -Ddb.pool.posMaxSize=${DBPOOL_POS:-24}"
EOF
    # the test drives the REAL shared machinery
    cp "${VALSRC}/validator_common.sh" "${WORKDIR}/validator_common.sh"
    if [ "${NO_WIPE:-0}" = "1" ]; then
        # Retained-state mode: keep keys, genesis CSV and databases. Every
        # node dir must already exist from a previous run (else identities
        # would silently change under the retained chain state).
        for i in $(seq 0 $((NNODES - 1))); do
            [ -f "${WORKDIR}/node-${i}/validator.env" ] || \
                die "NO_WIPE=1 needs ${WORKDIR}/node-${i}/validator.env from a previous run"
        done
        [ -f "${WORKDIR}/genesis.csv" ] || die "NO_WIPE=1 needs ${WORKDIR}/genesis.csv from a previous run"
        log "NO_WIPE: keeping keys, genesis CSV, databases and Kafka offsets"
    else
    for i in $(seq 0 $((NNODES - 1))); do
        rm -rf "${WORKDIR}/node-${i}"; mkdir -p "${WORKDIR}/node-${i}"
        make_node_env "$i"
    done
    fi
    # Genesis validators (D1, 2026-12-02): every fresh PoS node needs the SAME
    # bootstrap <pubkey>:<amountRaw> list — it is written as genesis stake rows
    # and committed to the genesis hash. Without it a fresh node refuses to
    # start. Derive it from the node keys unless the operator supplied one.
    if [ -z "${GENESIS_VALIDATORS:-}" ]; then
        local _gv="" _gpk
        for i in $(seq 0 $((NNODES - 1))); do
            _gpk="$(grep '^VALIDATOR_PUBKEY=' "${WORKDIR}/node-${i}/validator.env" | cut -d= -f2-)"
            [ -n "$_gpk" ] || die "node-${i}: VALIDATOR_PUBKEY missing — cannot build GENESIS_VALIDATORS"
            _gv="${_gv:+${_gv},}${_gpk}:${STAKE_AMOUNT:-32000000000}"
        done
        GENESIS_VALIDATORS="$_gv"
    fi
    export GENESIS_VALIDATORS
    for i in $(seq 0 $((NNODES - 1))); do
        grep -q '^GENESIS_VALIDATORS=' "${WORKDIR}/node-${i}/validator.env" \
            || echo "GENESIS_VALIDATORS=${GENESIS_VALIDATORS}" >> "${WORKDIR}/node-${i}/validator.env"
    done
    # Kafka consumer-group collision guard (mirrors prod.sh): every node MUST
    # carry a distinct CONSUMERIDSUFFIX. A shared one puts all nodes in one
    # consumer group; single-partition topics then serve only one member and
    # the rest starve (permanent head divergence, zero finality).
    local _sfx_list="" _sfx
    for i in $(seq 0 $((NNODES - 1))); do
        _sfx="$(grep '^CONSUMERIDSUFFIX=' "${WORKDIR}/node-${i}/validator.env" | cut -d= -f2-)"
        [ -n "$_sfx" ] || die "node-${i}: CONSUMERIDSUFFIX missing — every node needs a distinct value"
        case ",${_sfx_list}," in
            *",${_sfx},"*) die "duplicate CONSUMERIDSUFFIX '${_sfx}' — shared suffix = one kafka consumer group = partition starvation" ;;
        esac
        _sfx_list="${_sfx_list}${_sfx_list:+,}${_sfx}"
    done
    if [ "${NO_WIPE:-0}" = "1" ]; then
        log "NO_WIPE: reusing existing genesis.csv and test wallet"
    else
    # The /fundAddresses faucet has been removed — wallets must be funded at
    # GENESIS via a genesis distribution CSV (see UtilGeneseBlock). Every node
    # boots the SAME shared CSV so the genesis block is identical chain-wide.
    GENESIS_FUND="${GENESIS_FUND:-1000000000000}"
    # A staked validator's funds are BONDED (locked) until exit, so transfers /
    # join-funding must come from a dedicated non-staked wallet. Fund a fixed
    # test wallet (seed below) at genesis; testnodes holds its seed to sign.
    TESTWALLET_SEED="${TESTWALLET_SEED:-0707070707070707070707070707070707070707070707070707070707070707}"
    TESTWALLET_FUND="${TESTWALLET_FUND:-1000000000000000}"
    {
        echo "POS_VALIDATOR_KEY=${TESTWALLET_SEED}"
        gen_keys_for_seed "$TESTWALLET_SEED" | grep -E '^(VALIDATOR_PUBKEY|PUBKEY_HASH|ADDRESS)='
    } > "${WORKDIR}/testwallet.env"
    tw_pub="$(grep '^VALIDATOR_PUBKEY=' "${WORKDIR}/testwallet.env" | cut -d= -f2-)"
    [ -n "$tw_pub" ] || die "test wallet key derivation failed"
    {
        echo "address,pubkey,value"
        for i in $(seq 0 $((NNODES - 1))); do
            pub="$(grep '^VALIDATOR_PUBKEY=' "${WORKDIR}/node-${i}/validator.env" | cut -d= -f2-)"
            echo ",${pub},${GENESIS_FUND}"
        done
        echo ",${tw_pub},${TESTWALLET_FUND}"
        # Optional load wallets (one seed hex per line in $LOAD_SEEDS): each is
        # funded at genesis so TransferLoadTool/load scripts have confirmed,
        # spendable sources without the removed /fundAddresses faucet.
        LOAD_FUND="${LOAD_FUND:-1000000000000000}"
        if [ -n "${LOAD_SEEDS:-}" ] && [ -f "$LOAD_SEEDS" ]; then
            while read -r lseed; do
                [ -z "${lseed// /}" ] && continue
                lp="$(gen_keys_for_seed "${lseed// /}" | grep '^VALIDATOR_PUBKEY=' | cut -d= -f2-)"
                [ -n "$lp" ] && echo ",${lp},${LOAD_FUND}"
            done < "$LOAD_SEEDS"
        fi
    } > "${WORKDIR}/genesis.csv"
    sed -i "s#^GENESIS_CSV=.*#GENESIS_CSV=${WORKDIR}/genesis.csv#" "${WORKDIR}/common.env"
    # Optional benchmark wallets: deterministic single-spend wallets minted at
    # genesis (the /fundAddresses faucet was removed), so the mesh can be load-
    # tested purely over HTTP. Derived by helper/prod/validators/MeshBm.java
    # (same seed formula the driver uses to re-derive spenders), appended AFTER
    # the validator + test-wallet rows so the genesis output index of bench
    # wallet i is NNODES+1+i == MeshBm startIndex+i.
    if [ "${BENCH_WALLETS:-0}" -gt 0 ] 2>/dev/null; then
        log "adding ${BENCH_WALLETS} genesis-funded benchmark wallets (${BENCH_FUND} sat each)"
        sign_exit_for_cp
        java -Dbench.fund="${BENCH_FUND}" \
            -cp "${WORKDIR}/cp/BOOT-INF/classes:${WORKDIR}/cp/BOOT-INF/lib/*" \
            "${VALSRC}/MeshBm.java" genesis $((NNODES + 1)) "${BENCH_WALLETS}" \
            >> "${WORKDIR}/genesis.csv"
    fi
    # Optional attack wallets for MeshAttack.java (deterministic single-spend
    # wallets minted at genesis, same pattern as BENCH_WALLETS). They are
    # appended AFTER the bench wallets so their genesis output indices do not
    # collide; MeshAttack re-derives them from the same seed formula.
    if [ "${ATTACK_WALLETS:-0}" -gt 0 ] 2>/dev/null; then
        log "adding ${ATTACK_WALLETS} genesis-funded attack wallets (${ATTACK_FUND:-30000} sat each)"
        sign_exit_for_cp
        java -Dattack.fund="${ATTACK_FUND:-30000}" \
            -cp "${WORKDIR}/cp/BOOT-INF/classes:${WORKDIR}/cp/BOOT-INF/lib/*" \
            "${VALSRC}/MeshAttack.java" genesis $((NNODES + 1 + BENCH_WALLETS)) "${ATTACK_WALLETS}" \
            >> "${WORKDIR}/genesis.csv"
    fi
    # Optional load-lane wallets for MeshLoad.java (V37-V50 sustained-load /
    # soak vectors, same deterministic seed formula). Appended AFTER the attack
    # wallets so nothing collides; MeshLoad derives them from LOAD_START =
    # NNODES+1+BENCH_WALLETS+ATTACK_WALLETS. Default 0 = genesis unchanged.
    if [ "${LOAD_WALLETS:-0}" -gt 0 ] 2>/dev/null; then
        log "adding ${LOAD_WALLETS} genesis-funded load-lane wallets (${LOAD_FUND:-30000} sat each)"
        sign_exit_for_cp
        java -Dload.fund="${LOAD_FUND:-30000}" \
            -cp "${WORKDIR}/cp/BOOT-INF/classes:${WORKDIR}/cp/BOOT-INF/lib/*" \
            "${VALSRC}/MeshLoad.java" genesis $((NNODES + 1 + BENCH_WALLETS + ATTACK_WALLETS)) "${LOAD_WALLETS}" \
            >> "${WORKDIR}/genesis.csv"
    fi
    fi # end: fresh genesis block (skipped under NO_WIPE)
    # stop leftover node containers FIRST: DROP DATABASE silently fails
    # while a previous run's servers still hold connections, resurrecting
    # stale chain state on the "fresh" databases.
    for i in $(seq 0 $((NNODES - 1))); do
        docker rm -f "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true
    done
    for i in $(seq 0 $((NNODES - 1))); do
        if [ "${NO_WIPE:-0}" != "1" ]; then
            pg_exec "$i" -c "DROP DATABASE IF EXISTS ${DB_PREFIX}_${i};" >/dev/null 2>&1 || true
        fi
        pg_exec "$i" -c "CREATE DATABASE ${DB_PREFIX}_${i};" >/dev/null 2>&1 || true
    done
    # Boot nodes in WAVES (NODES_PER_WAVE at a time, default 2): every node's
    # JVM balloons well past Xmx during init-sync/cache build, and starting a
    # large mesh all at once OOM-kills the host (10 nodes -> kernel oom_kill).
    # Staggering keeps the memory peak bounded. Use NODES_PER_WAVE=$NNODES for
    # the old all-parallel boot.
    local ok=0 wave_size="${NODES_PER_WAVE:-2}"
    log "starting ${NNODES} nodes (image ${IMAGE}, slots ${SLOT_MS}ms, wave=${wave_size})"
    for wave_start in $(seq 0 "$wave_size" $((NNODES - 1))); do
        local wave_end=$((wave_start + wave_size - 1))
        [ "$wave_end" -ge "$NNODES" ] && wave_end=$((NNODES - 1))
        for i in $(seq "$wave_start" "$wave_end"); do
            ( cd "${WORKDIR}/node-${i}" && bash -c "
                set -euo pipefail
                source ../common.env; source ./validator.env
                source ../validator_common.sh
                start_server" ) > "${WORKDIR}/node-${i}/start.log" 2>&1 &
        done
        wait
        # Poll THIS wave's APIs until they answer (up to ~5 min per wave).
        local pending=""
        for i in $(seq "$wave_start" "$wave_end"); do pending="${pending} $i"; done
        local wave_ok=0
        for _ in $(seq 1 100); do
            local still=""
            for i in $pending; do
                if [ "$(curl -s -m 2 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$((8281 + i))/" 2>/dev/null)" = "200" ]; then
                    wave_ok=$((wave_ok + 1))
                else
                    still="${still} $i"
                fi
            done
            pending="$still"
            [ -z "$pending" ] && break
            sleep 3
        done
        ok=$((ok + wave_ok))
        [ "$wave_ok" -eq $((wave_end - wave_start + 1)) ] ||
            die "only ${ok}/${NNODES} APIs up — see ${WORKDIR}/node-*/start.log"
        log "wave $((wave_start / wave_size + 1)) up: nodes ${wave_start}..${wave_end}"
        # Settle: a freshly-booted node's JVM spikes well past its steady RSS
        # during init-sync/cache build. Wait until this wave's containers drop
        # under NODE_SETTLE_MB before booting the next wave, or the overlapping
        # spikes OOM the host on big meshes.
        local settle=0 settle_mb="${NODE_SETTLE_MB:-1500}"
        while [ "$settle" -lt 900 ]; do
            local cur=0
            for i in $(seq "$wave_start" "$wave_end"); do
                m="$(docker stats --no-stream --format '{{.MemUsage}}' "${CONTAINER_PREFIX}node-${i}-server" 2>/dev/null \
                    | awk '{print $1}' | python3 -c "import sys; s=sys.stdin.read().strip()
try:
    print(int(float(s[:-3])*1024) if s.endswith('GiB') else int(float(s[:-3])) if s.endswith('MiB') else 0)
except Exception: print(0)")"
                [ -n "${m:-0}" ] && [ "$m" -gt "$cur" ] 2>/dev/null && cur="$m"
            done
            [ "${cur:-0}" -le "$settle_mb" ] && { log "wave $((wave_start / wave_size + 1)) settled (${cur}MiB < ${settle_mb})"; break; }
            sleep 10; settle=$((settle + 10))
        done
    done
    [ "$ok" = "$NNODES" ] || die "only ${ok}/${NNODES} APIs up — see ${WORKDIR}/node-*/start.log"
    log "up: ${NNODES} nodes serving"
    record_digest
}

# ---- fault injection (deterministic chaos controls) ----
# Every action is appended with a timestamp to WORKDIR/fault-schedule.log so
# the fault schedule ships in the test artifact. Scoping rules: pause/cpu are
# container-scoped (always safe); partition/loss are iptables rules scoped to
# 127.0.0.1 peer ports only (safe on the shared host network); delay/jitter
# need tc on a DEDICATED interface (NET_IFACE) and refuse otherwise — silently
# degrading would invalidate the lane.
fault_log() { echo "ts=$(date +%s) action=\"$*\"" >> "${WORKDIR}/fault-schedule.log"; log "fault: $*"; }

fault_peer_ports() { # $1=node → "apiport gossipport peerudp peertcp ..." of OTHERS
    local i="$1" j out=""
    for j in $(seq 0 $((NNODES - 1))); do
        [ "$j" = "$i" ] && continue
        out="${out} $((8281 + j)) $((9421 + j)) $((30407 + j * 2)) $((30408 + j * 2))"
    done
    printf '%s' "$out"
}

fault_mark() { echo "$2" >> "${WORKDIR}/iptables.$1"; }

fault_heal() { # $1=node — remove this node's fault iptables rules
    local i="$1" f="${WORKDIR}/iptables.$1" line
    [ -f "$f" ] || return 0
    while IFS= read -r line; do
        [ -n "$line" ] && iptables $line 2>/dev/null || true
    done < "$f"
    rm -f "$f"
    fault_log "heal $1"
}

cmd_fault() { # pause|cpu|partition|loss|delay|heal ...
    local op="${1:-}"; shift || true
    case "$op" in
        pause) # fault pause N SECS — freeze the process, then resume
            local i="$1" secs="${2:-60}"
            docker pause "${CONTAINER_PREFIX}node-${i}-server" || die "pause node-${i} failed"
            fault_log "pause node=${i} secs=${secs}"; sleep "$secs"
            docker unpause "${CONTAINER_PREFIX}node-${i}-server" || die "unpause node-${i} failed"
            fault_log "unpause node=${i}" ;;
        cpu) # fault cpu N CPUS [SECS] — constrain CPUs, optionally restore
            local i="$1" cpus="$2" secs="${3:-0}" old
            old="$(docker inspect "${CONTAINER_PREFIX}node-${i}-server" --format '{{.HostConfig.NanoCpus}}' 2>/dev/null || echo 0)"
            docker update --cpus="$cpus" "${CONTAINER_PREFIX}node-${i}-server" || die "cpulimit failed"
            fault_log "cpu node=${i} cpus=${cpus} secs=${secs} (was ${old})"
            if [ "$secs" -gt 0 ] 2>/dev/null; then
                sleep "$secs"
                if [ "$old" = "0" ] || [ -z "$old" ]; then docker update --cpus=0 "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true
                # NanoCpus -> cpu-quota (µs per 100ms period): quota = nanos/10000
                else docker update --cpu-period=100000 --cpu-quota=$((old / 10000)) "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true; fi
                fault_log "cpu-restore node=${i}"
            fi ;;
        partition|loss) # fault partition N [SECS] | fault loss N PCT [SECS]
            local i="$1" pct="" secs=60
            if [ "$op" = "loss" ]; then pct="$2"; secs="${3:-60}"; else secs="${2:-60}"; fi
            command -v iptables >/dev/null 2>&1 || die "iptables not found — cannot scope $op"
            local p rule
            : > "${WORKDIR}/iptables.$i"
            for p in $(fault_peer_ports "$i"); do
                if [ "$op" = "partition" ]; then
                    rule="-A OUTPUT -d 127.0.0.1 -p tcp --dport $p -j DROP"
                    iptables $rule || die "iptables $op failed"
                    fault_mark "$i" "-D OUTPUT -d 127.0.0.1 -p tcp --dport $p -j DROP"
                    rule="-A INPUT -s 127.0.0.1 -p tcp --sport $p -j DROP"
                    iptables $rule || die "iptables $op failed"
                    fault_mark "$i" "-D INPUT -s 127.0.0.1 -p tcp --sport $p -j DROP"
                    rule="-A OUTPUT -d 127.0.0.1 -p udp --dport $p -j DROP"
                    iptables $rule 2>/dev/null || true
                    fault_mark "$i" "-D OUTPUT -d 127.0.0.1 -p udp --dport $p -j DROP"
                    rule="-A INPUT -s 127.0.0.1 -p udp --sport $p -j DROP"
                    iptables $rule 2>/dev/null || true
                    fault_mark "$i" "-D INPUT -s 127.0.0.1 -p udp --sport $p -j DROP"
                else
                    rule="-A OUTPUT -d 127.0.0.1 -p tcp --dport $p -m statistic --mode random --probability $pct -j DROP"
                    iptables $rule || die "iptables $op failed"
                    fault_mark "$i" "-D OUTPUT -d 127.0.0.1 -p tcp --dport $p -m statistic --mode random --probability $pct -j DROP"
                fi
            done
            fault_log "$op node=${i} pct=${pct:-100} secs=${secs}"
            sleep "$secs"; fault_heal "$i" ;;
        delay) # fault delay N MS [JITTER] [SECS] — needs a dedicated iface
            [ -n "${NET_IFACE:-}" ] || die "delay needs NET_IFACE (host-network has no per-node iface; refusing silent no-op)"
            local i="$1" ms="$2" jit="${3:-0}" secs="${4:-60}"
            tc qdisc add dev "$NET_IFACE" root netem delay "${ms}ms" "${jit}ms" 2>/dev/null || \
                die "tc netem failed on ${NET_IFACE}"
            fault_log "delay iface=${NET_IFACE} ms=${ms} jit=${jit} secs=${secs} (all nodes share host net!)"
            sleep "$secs"
            tc qdisc del dev "$NET_IFACE" root 2>/dev/null || true
            fault_log "delay-clear iface=${NET_IFACE}" ;;
        heal) fault_heal "$1" ;;
        *) die "fault op: pause|cpu|partition|loss|delay|heal (got '$op')" ;;
    esac
}

cmd_fault_run() { # $1=schedule file — lines "T+<secs> <fault args>", "#" comments
    local f="$1" start now
    [ -f "$f" ] || die "schedule file missing: $f"
    start="$(date +%s)"
    log "fault schedule $f ($(grep -c -E '^T\+' "$f") actions)"
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in ''|\#*) continue;; esac
        local at args
        at="$(printf '%s' "$line" | grep -o -E '^T\+[0-9]+' | tr -d 'T+' || true)"
        args="$(printf '%s' "$line" | sed -E 's/^T\+[0-9]+ +//')"
        [ -n "$at" ] || die "bad schedule line (want T+<secs> ...): $line"
        now="$(date +%s)"; [ $((now - start)) -lt "$at" ] && sleep $((at - (now - start)))
        # shellcheck disable=SC2086
        cmd_fault $args || die "scheduled fault failed: $args"
    done < "$f"
    log "fault schedule done — artifact: ${WORKDIR}/fault-schedule.log"
}

wait_synced() { # $1=index — block until node $1's confirmed tip reaches the
    # best tip of the other running nodes. Staking/activating an UNSYNCED
    # node makes it propose beacons on its own short fork (observed: a
    # rejoined node at cl 2-3 proposing into a cl-500 mesh), and its
    # minted balance only becomes visible once sync reconnects the caches.
    local i="$1" target=0 j cl waited=0
    for j in $(seq 0 $((NNODES - 1))); do
        [ "$j" = "$i" ] && continue
        docker inspect "${CONTAINER_PREFIX}node-${j}-server" >/dev/null 2>&1 || continue
        cl="$(cl_of "$j")"
        [ -n "$cl" ] && [ "$cl" != "-" ] && [ "$cl" -gt "$target" ] 2>/dev/null && target="$cl"
    done
    [ "$target" -le 0 ] && return 0
    log "node-${i}: waiting for chain sync to peer tip ${target}"
    cl=0
    while [ "$waited" -lt 600 ]; do
        cl="$(cl_of "$i")"
        [ -n "$cl" ] && [ "$cl" != "-" ] && [ "$cl" -ge "$target" ] 2>/dev/null && \
            { log "node-${i} synced (cl=${cl}) after ${waited}s"; return 0; }
        sleep 10; waited=$((waited + 10))
    done
    log "node-${i} did not reach peer tip ${target} in 600s (cl=${cl})"
    return 1
}

phase_stake_one() { # $1=index
    wait_synced "$1"
    ( cd "${WORKDIR}/node-$1" && bash -c "
        set -euo pipefail
        source ../common.env; source ./validator.env
        source ../validator_common.sh
        wait_api
        wait_balance \${STAKE_AMOUNT}
        stake_validator >/dev/null; sleep 2; activate_validator >/dev/null" )
}

cmd_stake() {
    # Nodes stake independently (own key, own fund index) — fund+stake them
    # concurrently instead of serializing three ~1 min bootstrap cycles.
    local i pids=""
    for i in $(seq 0 $((NNODES - 1))); do
        log "staking node-${i}"
        phase_stake_one "$i" &
        pids="${pids} $!"
    done
    local rc=0 p
    for p in $pids; do wait "$p" || rc=1; done
    [ "$rc" = 0 ] || die "one or more stake phases failed"
    sleep 5
    log "staked: $(for i in $(seq 0 $((NNODES - 1))); do printf '%s ' "$(valcount_of "$i")"; done)validators seen"
}

justsplit_check() { # fail closed on divergent justified epochs/hashes
    local i ref="" jh pairs="" n=0
    for i in $(up_nodes); do
        jh="$(justified_of "$i")"
        [ -n "$jh" ] || die "node-${i}: empty justified checkpoint (getOptimisticFinality)"
        n=$((n+1))
        [ -z "$ref" ] && ref="$jh"
        if [ "$jh" != "$ref" ]; then
            printf '%-8s justified=%s\n' "node-$i" "$jh" >&2
            die "justified split: node-${i} ${jh} != first ${ref}"
        fi
        pairs="${pairs}${pairs:+ }${i}=${jh}"
    done
    [ "$n" -ge 2 ] || die "justsplit: need ≥2 expected-up nodes (got ${n})"
    log "justsplit OK: ${n} nodes share justified ${ref} (${pairs})"
}

cmd_justsplit() { justsplit_check; }

# Restart a single node in place (NO_WIPE shape: keep DB/keys, bounce container).
restart_node() { # $1=index — stop container, start_server, wait API
    local i="$1"
    docker rm -f "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true
    ( cd "${WORKDIR}/node-${i}" && bash -c "
        set -euo pipefail
        source ../common.env; source ./validator.env
        source ../validator_common.sh
        start_server" ) > "${WORKDIR}/node-${i}/start.log" 2>&1 &
    local waited=0
    while [ "$waited" -lt 600 ]; do
        if curl -s -m 2 -o /dev/null "http://127.0.0.1:$((8281 + i))/" 2>/dev/null; then
            log "node-${i} API back up after ${waited}s"
            return 0
        fi
        sleep 5; waited=$((waited + 5))
    done
    die "node-${i} API did not return after restart — see ${WORKDIR}/node-${i}/start.log"
}

# Write (or overwrite) a casper ckpt_<epoch> row: value "<hashHex>,<just>,<fin>".
inject_ckpt() { # $1=node-index $2=epoch $3=hashHex $4=justified(true|false) $5=finalized
    local i="$1" ep="$2" hash="$3" just="${4:-true}" fin="${5:-false}"
    local val="${hash},${just},${fin}"
    local uuid
    uuid="$(python3 -c '
import hashlib, uuid, sys
service, key = sys.argv[1], sys.argv[2]
h = bytearray(hashlib.md5((service + "\0" + key).encode()).digest())
h[6] = (h[6] & 0x0f) | 0x30  # version 3 (nameUUIDFromBytes)
h[8] = (h[8] & 0x3f) | 0x80  # RFC 4122 variant
print(uuid.UUID(bytes=bytes(h)))' casper "ckpt_${ep}")"
    pg_exec "$i" -d "${DB_PREFIX}_${i}" -c \
        "INSERT INTO pos_state (service, key, value, service_key_md5)
           VALUES ('casper', 'ckpt_${ep}', convert_to('${val}', 'UTF8'), '${uuid}'::uuid)
         ON CONFLICT (service_key_md5) DO UPDATE SET value = EXCLUDED.value;" \
        || die "inject_ckpt node-${i} ckpt_${ep} failed"
    log "inject node-${i}: ckpt_${ep} = ${val}"
}

# Pick a real confirmed hash at (or just below) tip on node $1 for inject anchors.
pick_confirmed_hash() { # $1=node $2=optional chainlength → hex hash or empty
    local i="$1" cl="${2:-}"
    if [ -n "$cl" ]; then
        pg_exec "$i" -d "${DB_PREFIX}_${i}" -t -A -c \
            "SELECT encode(blockhash,'hex') FROM txreward WHERE chainlength=${cl} AND confirmed LIMIT 1;" \
            2>/dev/null | tr -d ' \n' || true
    else
        pg_exec "$i" -d "${DB_PREFIX}_${i}" -t -A -c \
            "SELECT encode(blockhash,'hex') FROM txreward WHERE confirmed ORDER BY chainlength DESC LIMIT 1;" \
            2>/dev/null | tr -d ' \n' || true
    fi
}

# Non-canonical / fork-block hash on node $1 (for divergent justified anchor):
# prefer a confirmed sibling at the same height, else an unconfirmed beacon.
pick_divergent_hash() { # $1=node → hex hash or empty
    local i="$1" h
    h="$(pg_exec "$i" -d "${DB_PREFIX}_${i}" -t -A -c \
        "SELECT encode(blockhash,'hex') FROM txreward WHERE confirmed
           AND chainlength IN (SELECT chainlength FROM txreward WHERE confirmed
                               GROUP BY chainlength HAVING count(*) > 1)
         ORDER BY chainlength DESC LIMIT 1;" 2>/dev/null | tr -d ' \n' || true)"
    [ -n "$h" ] && { printf '%s' "$h"; return 0; }
    h="$(pg_exec "$i" -d "${DB_PREFIX}_${i}" -t -A -c \
        "SELECT encode(blockhash,'hex') FROM blocks
           WHERE blocktype='BLOCKTYPE_BEACON' AND chainlength = -1
           ORDER BY id DESC LIMIT 1;" 2>/dev/null | tr -d ' \n' || true)"
    printf '%s' "$h"
}

# Poll for the prod signature: divergent justified epochs across expected nodes.
justsplit_now() { # → 0 when any two up nodes disagree on justified "epoch hash"
    local i ref="" jh
    for i in $(up_nodes); do
        jh="$(justified_of "$i")"
        [ -n "$jh" ] || continue
        if [ -z "$ref" ]; then ref="$jh"; continue; fi
        [ "$jh" != "$ref" ] && return 0
    done
    return 1
}

wait_justsplit() { # $1=timeout-secs → 0 when split observed on 2 consecutive samples
    local t="${1:-300}" waited=0 i j ref="" jh
    log "watching for justified-epoch split (timeout ${t}s)"
    while [ "$waited" -lt "$t" ]; do
        ref=""; 
        for i in $(up_nodes); do
            jh="$(justified_of "$i")"
            [ -n "$jh" ] || continue
            if [ -z "$ref" ]; then ref="$jh"; continue; fi
            if [ "$jh" != "$ref" ]; then
                # Confirm: one sample can be epoch-boundary lag (node one
                # epoch ahead while peers catch up) — require it still split
                # after a 15s re-check before calling it a real split.
                sleep 15; waited=$((waited + 15))
                if justsplit_now; then
                    log "justified split confirmed at ${waited}s:"
                    for j in $(up_nodes); do
                        printf '  node-%d justified=%s\n' "$j" "$(justified_of "$j")"
                    done
                    return 0
                fi
                log "justified split transient at ${waited}s — healed on re-check"
                ref=""
                break
            fi
        done
        [ -n "$ref" ] || { sleep 15; waited=$((waited + 15)); continue; }
        sleep 15; waited=$((waited + 15))
    done
    log "no persistent justified split within ${t}s (last ref='${ref}')"
    return 1
}

# Look for "does not descend from justified" in post-snapshot docker logs.
just_refusal_seen() { # → 0 when refusal line found on any expected node
    local i mark new
    for i in $(up_nodes); do
        [ -f "${WORKDIR}/logmark-repro-$i" ] || continue
        mark="$(tr -dc '0-9' < "${WORKDIR}/logmark-repro-$i")"
        new="$(docker logs "${CONTAINER_PREFIX}node-${i}-server" 2>&1 | tail -n "+$((mark + 1))" \
            | grep -F 'does not descend from justified' || true)"
        if [ -n "$new" ]; then
            log "refusal log on node-${i}:"
            printf '%s\n' "$new" | head -n 5 >&2
            return 0
        fi
    done
    return 1
}

# Frozen finality: no expected node advanced finalized length over $1 seconds.
finality_frozen() { # $1=window-secs → 0 when frozen (deadlock signature)
    local t="${1:-120}" i f waited=0
    declare -A base
    for i in $(up_nodes); do base[$i]="$(fin_cl_of "$i" || true)"; done
    log "checking finality freeze over ${t}s"
    while [ "$waited" -lt "$t" ]; do
        sleep 15; waited=$((waited + 15))
        for i in $(up_nodes); do
            f="$(fin_cl_of "$i" || true)"
            if [ -n "${f:-}" ] && [ -n "${base[$i]:-}" ] && [ "$f" -gt "${base[$i]}" ] 2>/dev/null; then
                log "finality advanced on node-${i} (${base[$i]} -> ${f}) — not frozen"
                return 1
            fi
        done
    done
    log "finality frozen for ${t}s (signature)"
    return 0
}

cmd_repro_justified() { # [--mode=stagger|split|inject] [--force] [--observe=SECS]
    local mode=stagger force=0 observe=600 a
    for a in "$@"; do
        case "$a" in
            --mode=*) mode="${a#--mode=}" ;;
            --force) force=1; mode=inject ;;
            --observe=*) observe="${a#--observe=}" ;;
            *) die "repro-justified: unknown arg '$a' (use --mode=|--force|--observe=)" ;;
        esac
    done
    case "$mode" in stagger|split|inject) ;; *) die "repro-justified: bad mode '$mode'" ;; esac

    # Preconditions: mesh up with finality — a cold mesh cannot form justified
    # checkpoints to diverge.
    local i fin_ok=0
    for i in $(up_nodes); do
        local f; f="$(fin_cl_of "$i" || true)"
        [ -n "${f:-}" ] && [ "$f" -ge 33 ] 2>/dev/null && fin_ok=1
    done
    [ "$fin_ok" = 1 ] || die "repro-justified needs finality ≥33 on at least one node (run: up → stake → finality 33)"

    snap_logs repro
    local epoch_ms=$(( SLOT_MS * ${POS_SLOTS_PER_EPOCH:-8} ))
    local epoch_s=$(( epoch_ms / 1000 ))
    log "repro-justified mode=${mode} observe=${observe}s epoch≈${epoch_s}s"

    case "$mode" in
        stagger)
            # Prod upgrade shape: bounce nodes one-by-one, spaced ~half an epoch,
            # keeping NO_WIPE so Casper restoreState reloads diverging ckpt_ rows.
            for i in $(seq 0 $((NNODES - 1))); do
                docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || continue
                log "stagger: bounce node-${i} (epoch-aligned ~$((epoch_s / 2))s gap)"
                restart_node "$i"
                sleep $(( epoch_s / 2 ))
            done
            ;;
        split)
            # Rotate quorum pairs: with equal 1/3 stake, 2/3 is exactly two nodes.
            # Stop node 2 → 0/1 justify; then stop 0, start 2 → 1/2 may justify a
            # different tip; heal all and observe mutual refusal on reconnect.
            local last=$((NNODES - 1))
            [ "$last" -ge 2 ] || die "split mode needs ≥3 nodes"
            log "split: isolating node-${last} for one epoch (${epoch_s}s) so 0/1 justify alone"
            docker pause "${CONTAINER_PREFIX}node-${last}-server" 2>/dev/null || \
                docker stop "${CONTAINER_PREFIX}node-${last}-server" >/dev/null 2>&1 || true
            fault_log "repro-split pause node=${last} secs=${epoch_s}"
            sleep "$epoch_s"
            log "split: swap — restore node-${last}, pause node-0 so 1/${last} form quorum"
            docker unpause "${CONTAINER_PREFIX}node-${last}-server" 2>/dev/null || true
            if docker inspect "${CONTAINER_PREFIX}node-${last}-server" >/dev/null 2>&1; then
                # If pause wasn't used (stopped), bounce it back.
                docker inspect "${CONTAINER_PREFIX}node-${last}-server" --format '{{.State.Running}}' 2>/dev/null | grep -q true || \
                    restart_node "$last"
            fi
            sleep 10
            docker pause "${CONTAINER_PREFIX}node-0-server" 2>/dev/null || \
                docker stop "${CONTAINER_PREFIX}node-0-server" >/dev/null 2>&1 || true
            fault_log "repro-split pause node=0 secs=${epoch_s}"
            sleep "$epoch_s"
            log "split: heal all"
            fault_heal "$last" 2>/dev/null || true
            docker unpause "${CONTAINER_PREFIX}node-0-server" 2>/dev/null || true
            docker unpause "${CONTAINER_PREFIX}node-${last}-server" 2>/dev/null || true
            docker inspect "${CONTAINER_PREFIX}node-0-server" --format '{{.State.Running}}' 2>/dev/null | grep -q true || restart_node 0
            docker inspect "${CONTAINER_PREFIX}node-${last}-server" --format '{{.State.Running}}' 2>/dev/null | grep -q true || restart_node "$last"
            sleep 30
            ;;
        inject)
            # Deterministic: pin each node's highest justified ckpt_ to a DIFFERENT
            # real block hash so getJustifiedCheckpoint() diverges after bounce.
            # Prefer confirmed siblings / unconfirmed beacons (true fork anchors);
            # fall back to distinct confirmed heights on the shared chain.
            local n0=$((NNODES - 1)) ep_base
            ep_base=$(( $(fin_cl_of 0 || echo 0) + 4 ))
            [ "$ep_base" -lt 1 ] && ep_base=4
            for i in $(seq 0 $((NNODES - 1))); do
                docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || continue
                local ep hash
                ep=$(( ep_base + i ))
                hash="$(pick_divergent_hash "$i")"
                [ -z "$hash" ] && hash="$(pick_confirmed_hash "$i")"
                [ -n "$hash" ] || die "inject: no block hash on node-${i}"
                inject_ckpt "$i" "$ep" "$hash" true false
            done
            log "inject: bouncing every node to load diverging ckpt_ rows"
            for i in $(seq 0 $((NNODES - 1))); do
                docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || continue
                restart_node "$i"
                sleep 5
            done
            ;;
    esac

    # Exit-0 contract (header): divergent justified epochs PLUS refusal log
    # OR frozen finality. A transient bounce-lag split/freezes within ~1 epoch
    # (96s) then heals on 0.6.35+ (shorter justified branch adoption) — require
    # freeze across ≥2 epoch boundaries (192s) OR refusal, and reconfirm the
    # split is still present after the freeze window before calling reproduced.
    local reproduced=0 corrob=0
    if wait_justsplit "$observe"; then
        if just_refusal_seen; then
            corrob=1
            log "corroboration: refusal log"
        fi
        if finality_frozen 192; then
            if justsplit_now; then
                corrob=1
                log "corroboration: finality frozen 192s and split still present"
            else
                log "finality frozen 192s but split healed — bounce lag, not deadlock"
            fi
        fi
        if [ "$corrob" = 1 ]; then
            reproduced=1
        else
            log "split observed but healed (finality advanced / no refusal) — not deadlock"
        fi
    elif just_refusal_seen; then
        reproduced=1
        log "justified refusal log present without epoch split (partial signature)"
    elif finality_frozen 192; then
        # Frozen finality alone after our mutation = deadlock without visible
        # epoch split (e.g. inject pinned same-hash different-epochs that later
        # collapsed) — still the failure class under test.
        reproduced=1
    fi

    if [ "$reproduced" = 1 ]; then
        cmd_status || true
        log "REPRODUCED: justified-checkpoint deadlock signature observed (mode=${mode})"
        exit 0
    fi
    cmd_status || true
    log "NOT REPRODUCED: mesh healthy after mode=${mode} (exit 2)"
    exit 2
}

cmd_status() {
    local heads="" i h
    for i in $(seq 0 $((NNODES - 1))); do
        h="$(head_of "$i")"
        printf '  node-%d  cl=%-6s finalized=%-6s validators=%s head=%s\n' "$i" "$(cl_of "$i")" "$(fin_of "$i")" "$(valcount_of "$i")" "$h"
        [ -n "$h" ] && [ "$h" != "-" ] && heads="${heads}${h}
"
    done
    # DIVERGENCE BANNER: distinct confirmed heads at this moment = the mesh is
    # split; every distinct head is one conflicting version of the chain.
    local distinct
    distinct=$(printf '%s' "$heads" | sort -u | grep -c . || true)
    if [ "${distinct:-0}" -gt 1 ]; then
        echo "  ============================================================"
        echo "  ⚠ DIVERGENCE: ${distinct} conflicting chain heads detected!"
        for i in $(seq 0 $((NNODES - 1))); do
            h="$(head_of "$i")"
            [ -n "$h" ] && [ "$h" != "-" ] && printf '    conflict: node-%d holds %s\n' "$i" "$h"
        done
        echo "    (reconciliation/finality must converge these — see logs)"
        echo "  ============================================================"
    fi
}

wait_finality() { # $1=min finalized length, $2=timeout-seconds
    # ABSOLUTE-target mode — bootstrap only. Post-join flows must use
    # wait_finality_rel: an absolute target may already be exceeded before
    # the join, returning immediately without proving recovered finality.
    local min="${1:-33}" t="${2:-900}" waited=0 best f i
    log "waiting for finalized >= ${min} (timeout ${t}s)"
    while [ "$waited" -lt "$t" ]; do
        best=0
        for i in $(seq 0 $((NNODES - 1))); do
            f="$(fin_cl_of "$i" || true)"
            if [ -n "${f:-}" ] && [ "$f" -gt "$best" ] 2>/dev/null; then best="$f"; fi
        done
        if [ "$best" -ge "$min" ]; then log "finality OK: ${best}"; return 0; fi
        if [ $((waited % 60)) -eq 0 ]; then
            local tips="" j
            for j in $(seq 0 $((NNODES - 1))); do tips="${tips}$(cl_of "$j")/"; done
            log "  finalized=${best} cl=${tips%/} (${waited}s)"
        fi
        sleep 10; waited=$((waited + 10))
    done
    die "finality did not reach ${min} in ${t}s"
}

# ---- fail-closed health primitives (2026-09-20 incident) ----

down_declared() { # $1=index → 0 when intentionally down
    case ",${DOWN_NODES:-}," in *",$1,"*) return 0;; esac; return 1
}

fin_cl_of() { # numeric finalized chainlength or empty (never "-")
    local f; f="$(fin_of "$1")"
    case "$f" in ''|-) return 1;; *) [[ "$f" =~ ^[0-9]+$ ]] && printf '%s' "$f" || return 1;; esac
}

# justified epoch / hash from getOptimisticFinality (empty on failure).
justified_of() { # $1=node-index → "epoch hash16" or empty
    api "$1" /getOptimisticFinality '{}' | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
    e = d.get("justifiedEpoch")
    h = (d.get("justifiedBlockHash") or "").strip()
    if e is None or not h:
        print("")
    else:
        print(f"{int(e)} {h[:16]}")
except Exception:
    print("")' 2>/dev/null || true
}

num_or_empty() { # cl_of output → number or empty
    case "$1" in ''|-) return 1;; *) [[ "$1" =~ ^[0-9]+$ ]] && printf '%s' "$1" || return 1;; esac
}

hash_at_cl() { # $1=node $2=chainlength → 12-hex confirmed hash or empty
    pg_exec "$1" -d "${DB_PREFIX}_$1" -t -A -c \
        "SELECT substring(encode(blockhash,'hex'),1,12) FROM txreward WHERE chainlength=$2 AND confirmed=true LIMIT 1;" \
        2>/dev/null | tr -d ' \n' || true
}

up_nodes() { # prints indices of expected-up nodes (all minus DOWN_NODES)
    local i; for i in $(seq 0 $((NNODES - 1))); do down_declared "$i" || printf '%s\n' "$i"; done
}

wait_finality_rel() { # [$1=epochs] [$2=timeout] — every expected node must
    # advance finality past its entry snapshot (≥1 new checkpoint each).
    local epochs="${1:-3}" t="${2:-2400}" waited=0 i f ok
    declare -A base
    for i in $(up_nodes); do base[$i]="$(fin_cl_of "$i" || true)"; done
    log "waiting for per-node finality advance within ${epochs} epochs (timeout ${t}s)"
    while [ "$waited" -lt "$t" ]; do
        ok=1
        for i in $(up_nodes); do
            f="$(fin_cl_of "$i" || true)"
            [ -n "${f:-}" ] && [ -n "${base[$i]:-}" ] && [ "$f" -gt "${base[$i]}" ] 2>/dev/null || ok=0
        done
        [ "$ok" = 1 ] && { log "relative finality OK (every node advanced)"; return 0; }
        sleep 15; waited=$((waited + 15))
    done
    die "not every node advanced finality in ${t}s"
}

cmd_progress() { # [$1=seconds] — every expected node's chainlength must grow
    local secs="${1:-240}" waited=0 i cl ok
    declare -A base
    for i in $(up_nodes); do base[$i]="$(num_or_empty "$(cl_of "$i")" || true)"; done
    log "requiring per-node chain growth within ${secs}s"
    while [ "$waited" -lt "$secs" ]; do
        ok=1
        for i in $(up_nodes); do
            cl="$(num_or_empty "$(cl_of "$i")" || true)"
            [ -n "${cl:-}" ] && [ -n "${base[$i]:-}" ] && [ "$cl" -gt "${base[$i]}" ] 2>/dev/null || ok=0
        done
        [ "$ok" = 1 ] && { log "progress OK (every node advanced)"; return 0; }
        sleep 15; waited=$((waited + 15))
    done
    die "not every node advanced its chain in ${secs}s (wedged process hidden?)"
}

# ---- cold-node init-sync gate (prod observer simulation, 2026-09) ----
# A node starting from an EMPTY database must pull the whole chain before any
# confirmed reward advances, and it takes three different pulls to do it:
#   1. blocksFromChainLength      — the canonical reward chain (the bulk pull);
#   2. blocksFromNonChainHeight   — non-beacon blocks (pagination used to stop
#                                   after 300/peer: `height >= ? AND ... <>'BEACON'
#                                   ASC LIMIT` with a fixed cutoff);
#   3. requestMissingReferenced   — the PARALLEL beacons a queued beacon's
#                                   RewardInfo references. Those are neither
#                                   canonical (1) nor non-beacon (2), so without
#                                   them every page defers "awaiting referenced
#                                   blocks" and the confirmed tip never moves.
# The prod observer sat at cl=3 with finalizedChainLength=null for hours because
# (3) ran only after the WHOLE pull in startInit and the readiness retry loop
# was skipped (getMaxPeerFinalizedChainLength returned -1 while requester
# discovery was still empty). This gate fails closed on both the timeout and a
# stall, so that wedge class cannot regress silently.

initsync_gate() { # $1=node $2=peer_cl $3=peer_fin $4=timeout-secs
    local i="$1" pcl="$2" pfin="$3" t="${4:-${INITSYNC_TIMEOUT:-900}}"
    local poll="${INITSYNC_POLL:-5}" stall="${INITSYNC_STALL:-120}"
    local waited=0 last="" since=0 cl fin cl_reached=0
    [[ "$t" =~ ^[0-9]+$ ]] || die "initsync: bad timeout '${t}'"
    [[ "$poll" =~ ^[0-9]+$ ]] && [ "$poll" -gt 0 ] || poll=5
    [[ "$stall" =~ ^[0-9]+$ ]] && [ "$stall" -gt 0 ] || stall=120
    log "init-sync gate: node-${i} must reach cl>=${pcl} fin>=${pfin} (timeout ${t}s, stall ${stall}s)"
    while [ "$waited" -lt "$t" ]; do
        cl="$(num_or_empty "$(cl_of "$i")" || true)"
        fin="$(fin_cl_of "$i" || true)"
        if [ -n "${cl:-}" ] && [ "${cl:-0}" -ge "$pcl" ] 2>/dev/null; then
            cl_reached=1
            if [ -n "${fin:-}" ] && [ "${fin:-0}" -ge "$pfin" ] 2>/dev/null; then
                log "init-sync OK: node-${i} cl=${cl} fin=${fin} caught up to peers in ${waited}s"
                return 0
            fi
        else
            cl_reached=0
        fi
        if [ "${cl:-}" != "$last" ]; then last="${cl:-}"; since="$waited"; fi
        if [ "$waited" -gt 0 ] && [ $((waited - since)) -ge "$stall" ]; then
            if [ "$cl_reached" = 1 ]; then
                die "init-sync STALLED: node-${i} reached cl=${cl:-none} but advertised no finalized checkpoint (fin=${fin:-none}) after ${waited}s — cold node synced blocks but never finality"
            fi
            die "init-sync STALLED: node-${i} cl=${cl:-none} fin=${fin:-none} frozen for $((waited - since))s while peers are cl>=${pcl}/fin>=${pfin} — cold-node wedge (empty-DB sync stopped advancing)"
        fi
        if [ $((waited % 30)) -eq 0 ]; then
            log "  node-${i} cl=${cl:-none} fin=${fin:-none} (peers cl>=${pcl}/fin>=${pfin}) ${waited}s"
        fi
        sleep "$poll"; waited=$((waited + poll))
    done
    die "init-sync TIMEOUT: node-${i} cl=${cl:-none} fin=${fin:-none} did not reach cl>=${pcl}/fin>=${pfin} in ${t}s"
}

cmd_initsync() { # [--node=N] [timeout-secs] — wipe a node, cold-restart, catch up
    local node="${SYNC_NODE:-$((NNODES - 1))}" t="${INITSYNC_TIMEOUT:-900}" a
    for a in "$@"; do
        case "$a" in
            --node=*) node="${a#--node=}" ;;
            *) t="$a" ;;
        esac
    done
    [[ "$node" =~ ^[0-9]+$ ]] || die "initsync: bad --node '${node}'"
    [ "$node" -lt "$NNODES" ] || die "initsync: --node ${node} out of range (NNODES=${NNODES})"
    [[ "$t" =~ ^[0-9]+$ ]] || die "initsync: bad timeout '${t}'"
    # Peers' tip snapshot (the target excluded): a cold sync is only meaningful
    # against a mesh that already carries history.
    local j cl f pcl=0 pfin=0
    for j in $(seq 0 $((NNODES - 1))); do
        [ "$j" = "$node" ] && continue
        docker inspect "${CONTAINER_PREFIX}node-${j}-server" >/dev/null 2>&1 || continue
        cl="$(num_or_empty "$(cl_of "$j")" || true)"
        f="$(fin_cl_of "$j" || true)"
        [ -n "${cl:-}" ] && [ "${cl:-0}" -gt "$pcl" ] 2>/dev/null && pcl="$cl"
        [ -n "${f:-}" ] && [ "${f:-0}" -gt "$pfin" ] 2>/dev/null && pfin="$f"
    done
    [ "$pcl" -gt 0 ] || die "initsync: no peer with chain history (peers all cl=0) — run 'up' 'stake' 'finality' first"
    log "initsync: wiping node-${node} to a cold empty start (peers cl>=${pcl} fin>=${pfin})"
    # Keys/identity are kept — only chain state is wiped (a validator restored
    # from backup, or the prod co-located observer). Stop the container BEFORE
    # dropping the DB: a live server holds the connections and the DROP silently
    # fails, resurrecting stale state on the "fresh" database.
    docker rm -f "${CONTAINER_PREFIX}node-${node}-server" >/dev/null 2>&1 || true
    pg_exec "$node" -c "DROP DATABASE IF EXISTS ${DB_PREFIX}_${node};" >/dev/null 2>&1 || true
    # CREATE must succeed: if the DROP was silently swallowed above (live
    # connections) the database still exists and this fails — a cold start
    # cannot be claimed on stale state.
    local pgerr
    if ! pgerr="$(pg_exec "$node" -c "CREATE DATABASE ${DB_PREFIX}_${node};" 2>&1)"; then
        die "initsync: could not recreate ${DB_PREFIX}_${node}: ${pgerr}"
    fi
    mkdir -p "${WORKDIR}/node-${node}"
    local t0="$SECONDS"
    restart_node "$node"
    snap_logs "initsync${node}"
    initsync_gate "$node" "$pcl" "$pfin" "$t"
    local el=$((SECONDS - t0))
    cl="$(num_or_empty "$(cl_of "$node")" || true)"
    if [ "${INITSYNC_LOGCHECK:-0}" = "1" ]; then
        check_logs "initsync${node}"
    fi
    [ "$el" -gt 0 ] || el=1
    log "initsync OK: node-${node} cold-started from an empty DB and caught up to cl=${cl:-?} (peers were cl>=${pcl} fin>=${pfin}) in ${el}s"
}

telemetry_check() { # independently recompute supermajority per expected node
    local i body
    for i in $(up_nodes); do
        body="$(api "$i" /getOptimisticFinality '{}')"
        [ -n "$body" ] || die "node-${i}: getOptimisticFinality unreachable (telemetry missing)"
        printf '%s' "$body" | python3 -c "
import sys, json
d = json.load(sys.stdin)
w = int(d.get('headVoteWeight') or 0); t = int(d.get('totalStake') or 0)
rep = bool(d.get('supermajority'))
calc = (t > 0 and 3 * w >= 2 * t)
if rep != calc:
    print(f'INCONSISTENT node w={w} t={t} reported={rep} recomputed={calc}')
    sys.exit(3)
" || die "node-${i}: inconsistent finality telemetry (see above — monitor/server bug, not a vote count)"
    done
    log "telemetry consistent on every expected node"
}

spread_lag_check() { # spread ≤ SPREAD_MAX, lag ≤ LAG_MAX, hash agreement at min cl
    local i cl fin min="" max=0
    declare -A cls fins
    for i in $(up_nodes); do
        cl="$(num_or_empty "$(cl_of "$i")")" || die "node-${i}: no chainlength reading"
        fin="$(fin_cl_of "$i")" || die "node-${i}: empty/invalid finalized root"
        cls[$i]="$cl"; fins[$i]="$fin"
        { [ -z "$min" ] || [ "$cl" -lt "$min" ]; } && min="$cl"
        { [ "$cl" -gt "$max" ]; } && max="$cl"
    done
    [ $((max - min)) -le "$SPREAD_MAX" ] || \
        die "chainlength spread ${min}..${max} = $((max - min)) > ${SPREAD_MAX}"
    for i in $(up_nodes); do
        [ $((cls[$i] - fins[$i])) -le "$LAG_MAX" ] || \
            die "node-${i}: finality lag $((cls[$i] - fins[$i])) > ${LAG_MAX} (cl=${cls[$i]} fin=${fins[$i]})"
    done
    local ref="" h
    for i in $(up_nodes); do
        h="$(hash_at_cl "$i" "$min")" || h=""
        [ -n "$h" ] || die "node-${i}: no confirmed hash at common height ${min}"
        [ -z "$ref" ] && ref="$h"
        [ "$h" = "$ref" ] || die "hash divergence at common height ${min}: ${ref} vs node-${i} ${h}"
    done
    log "spread/lag/hash OK (spread=$((max - min)) min-cl=${min} hash=${ref})"
}

cmd_verify() { # strict membership + roots + spread + telemetry, fail closed
    # node_down: true when the API is unreachable or answers garbage — a
    # stopped/left node returns "-" from valcount_of, NOT 0, so a plain
    # zero-check lets dead nodes through.
    node_down() {
        local vv="$(valcount_of "$1")"
        [ -z "$vv" ] || [ "$vv" = "-" ] || [ "$vv" = "0" ] || \
            ! curl -s -m 2 -o /dev/null "http://127.0.0.1:$((8281 + $1))/"
    }
    local i v up=0 n_down=0 roots="" f
    for i in $(seq 0 $((NNODES - 1))); do
        if node_down "$i"; then
            down_declared "$i" || die "node-${i} unreachable but not declared in DOWN_NODES"
            n_down=$((n_down+1)); continue
        fi
        down_declared "$i" && die "node-${i} reachable but declared down in DOWN_NODES"
        up=$((up+1))
    done
    [ "$up" -gt 0 ] || die "zero nodes reachable — verify can never pass on an empty mesh"
    for i in $(up_nodes); do
        node_down "$i" && die "node-${i}: membership drift (re-check raced)"
        v="$(valcount_of "$i")"
        [ -n "$v" ] && [ "$v" != "-" ] && [ "$v" -eq "$up" ] 2>/dev/null || \
            die "node-${i} has ${v:-?}/${up} validators"
        f="$(curl -s -m 5 -X POST "http://127.0.0.1:$((8281 + i))/getChainNumber" -H 'Content-Type: application/json' -d '{}' |
            python3 -c 'import sys,json; d=json.load(sys.stdin); f=d.get("finalizedBlockHash") or ""; print((f["bytes"] if isinstance(f,dict) else str(f)).strip())' 2>/dev/null || echo none)"
        { [ -z "$f" ] || [ "$f" = "none" ]; } && die "node-${i}: empty/invalid finalized root"
        roots="${roots}${f}\n"
    done
    local n; n=$(printf '%b' "$roots" | sort -u | grep -c . || true)
    [ "$n" -gt 1 ] && { printf '%b' "$roots" >&2; die "divergent finalized checkpoints"; }
    [ "$n" -lt 1 ] && die "no finalized root collected from any node"
    # persisted monotonicity: finalized lengths must never regress
    local snap="${WORKDIR}/.verify_fin" prev cur
    for i in $(up_nodes); do
        cur="$(fin_cl_of "$i" || true)"
        [ -n "$cur" ] || die "node-${i}: empty finalized length"
        if [ -f "$snap" ]; then
            prev="$(grep -E "^${i}:" "$snap" 2>/dev/null | cut -d: -f2- || true)"
            { [ -n "${prev:-}" ] && [ -n "${cur:-}" ] && [ "$cur" -lt "$prev" ]; } 2>/dev/null && \
                die "node-${i}: finalized regressed ${prev} -> ${cur}"
        fi
        if [ -f "$snap" ]; then grep -v -E "^${i}:" "$snap" > "${snap}.tmp" 2>/dev/null || true; mv "${snap}.tmp" "$snap"; fi
        echo "${i}:${cur}" >> "$snap"
    done
    spread_lag_check
    justsplit_check
    telemetry_check
    log "verify OK: ${up} up (declared down: ${n_down}), one finalized root, spread/lag/hash/justified/telemetry clean"
}

# log-window gate: snapshot line counts, then fail on NEW suspicious lines
# "does not descend from justified" is the L0 prod deadlock signature (eu1/eu2/eu3
# mutual refusal after divergent justified checkpoints).
LOG_FAIL_RE='ERROR|Exception|checkSolidity is failed|backward reorg refused|does not descend from justified|connection leak|quarantined invalid block|reconnect failed|UNCAUGHT|OutOfMemory|FATAL'
LOG_IGNORE_RE='KafkaAdminClient|DnsDiscovery|service is not ready|DescribeTopicPartitions'
snap_logs() { # $1=tag
    local i n; for i in $(seq 0 $((NNODES - 1))); do
        n="$(docker logs "${CONTAINER_PREFIX}node-${i}-server" 2>&1 | wc -l)"; echo "$n" > "${WORKDIR}/logmark-$1-$i"
    done; log "log snapshot [$1] taken"
}
check_logs() { # $1=tag — fail on new suspicious lines since snap_logs $1
    local i mark new bad=0 cnt h
    for i in $(seq 0 $((NNODES - 1))); do
        [ -f "${WORKDIR}/logmark-$1-$i" ] || continue
        mark="$(cat "${WORKDIR}/logmark-$1-$i" | tr -dc '0-9')"
        new="$(docker logs "${CONTAINER_PREFIX}node-${i}-server" 2>&1 | tail -n "+$((mark + 1))" | grep -E "$LOG_FAIL_RE" | grep -v -E "$LOG_IGNORE_RE" || true)"
        if [ -n "$new" ]; then
            bad=1; echo "--- node-${i} new suspicious lines since [$1]:" >&2
            printf '%s\n' "$new" | head -n 15 >&2
        fi
        # same-hash quarantine repeat = wedged reconnect loop, not recovery
        cnt="$(printf '%s\n' "$new" | grep -o -E 'quarantined invalid block [0-9a-f]+' | sort | uniq -c | sort -rn | head -n 1 | awk '{print $1}' || true)"
        { [ -n "${cnt:-}" ] && [ "$cnt" -gt "$QUAR_REPEAT_MAX" ]; } 2>/dev/null && \
            { bad=1; echo "node-${i}: one hash quarantined ${cnt}x in window (reconnect loop)" >&2; }
        # same failing reorg hash repeating
        h="$(printf '%s\n' "$new" | grep -o -E 'Reorg reconnect failed at [0-9a-f]+' | sort | uniq -c | sort -rn | head -n 1 | awk '{print $1}' || true)"
        { [ -n "${h:-}" ] && [ "$h" -gt "$QUAR_REPEAT_MAX" ]; } 2>/dev/null && \
            { bad=1; echo "node-${i}: one reorg hash failing ${h}x in window" >&2; }
    done
    [ "$bad" = 0 ] || die "log gate [$1] failed (see lines above)"
    log "log gate [$1] clean"
}

cmd_transfer() {
    local from=0 to=1 ph addr attempt bal
    ph="$(grep '^PUBKEY_HASH=' "${WORKDIR}/testwallet.env" | cut -d= -f2-)"
    addr="$(grep '^ADDRESS=' "${WORKDIR}/testwallet.env" | cut -d= -f2-)"
    # The /fundAddresses faucet has been removed. Staked validators' coins are
    # BONDED (locked), so the transfer source is the dedicated non-staked TEST
    # wallet funded at genesis (GENESIS_CSV) — its UTXOs are confirmed chain
    # state on every node. Just wait for them, then submit ONE real transfer.
    sleep 5
    local seed rph
    seed="$(grep '^POS_VALIDATOR_KEY=' "${WORKDIR}/testwallet.env" | cut -d= -f2-)"
    rph="$(grep '^PUBKEY_HASH=' "${WORKDIR}/node-${to}/validator.env" | cut -d= -f2-)"
    sign_exit_for_cp
    java -cp "${WORKDIR}/cp/BOOT-INF/classes:${WORKDIR}/cp/BOOT-INF/lib/*" \
        "${VALSRC}/TransferOnce.java" "$seed" "$rph" 50000 "http://127.0.0.1:$((8281 + from))/" \
        "${WORKDIR}/walletctx-transfer" || die "transfer tx build/submit failed"
    for attempt in 1 2 3 4 5 6 7 8 9; do
        sleep 10
        bal=999999999
        for i in $(seq 0 $((NNODES - 1))); do
            # skip a node that was intentionally stopped (leave test)
            docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || continue
            bal=$(api "$i" /getBalances "[\"${rph}\"]" | python3 -c '
import sys, json, base64
try: d=json.load(sys.stdin)
except Exception: print(0); sys.exit(0)
t=0
for u in d.get("outputs") or []:
    v=(u or {}).get("value") or {}
    if isinstance(v,dict) and base64.b64decode(v.get("tokenid") or "")==b"\xbc": t+=int(v.get("value") or 0)
print(t)')
            [ "${bal:-0}" -ge 50000 ] || break
        done
        [ "${bal:-0}" -ge 50000 ] && { log "transfer visible on all running nodes"; return 0; }
    done
    die "transfer not visible everywhere (kafka/sync broken)"
}

cmd_orderhealth() { # order-lane endpoint gate: chart/reads must never 5xx
    # Regression for the cc explorer chart outage (getOrdersTicker NPE on
    # absent tokenids → "Server Error: 100"): exercise the exact chart paths
    # plus the order list on every expected-up node. Only meaningful on the
    # ordermatch lane; elsewhere it is a no-op (transfer covers value flow).
    [ "${CHAIN:-L0}" = "ordermatch" ] || { log "orderhealth: L0 lane — skipped"; return 0; }
    local i body
    for i in $(up_nodes); do
        for body in '{}' '{"basetoken":"bc"}' '{"basetoken":"bc","startDate":1758336000000,"endDate":1758422400000}'; do
            orderhealth_one "$i" /getOrdersTicker "$body" || return 1
        done
        orderhealth_one "$i" /getOrders '{}' || return 1
    done
    log "orderhealth clean on every expected node"
}

orderhealth_one() { # $1=node $2=path $3=body — fail on transport or errorcode
    local out ec
    out="$(api "$1" "$2" "$3")"
    [ -n "$out" ] || { log "node-$1 $2: empty response"; return 1; }
    ec="$(printf '%s' "$out" | python3 -c '
import sys, json
try: d = json.load(sys.stdin)
except Exception: print("badjson"); sys.exit(0)
e = d.get("errorcode")
print("ok" if e in (None, 0) else f"errorcode={e}")')"
    [ "$ec" = "ok" ] || { log "node-$1 $2 $3 -> $ec"; printf '%s\n' "$out" | head -c 300 >&2; return 1; }
}

sign_exit_for_cp() { # ensure the exec-jar classpath is unpacked for tool runs
    local cpdir="${WORKDIR}/cp"
    if [ ! -d "${cpdir}/BOOT-INF/classes" ]; then
        mkdir -p "${cpdir}"
        local jar; jar="$(ls -t "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar | head -1)"
        unzip -oq "$jar" 'BOOT-INF/*' -d "${cpdir}"
    fi
}

sign_exit_for() { # $1=index, $2=nonce → PUBKEY=/SIGNATURE= lines
    sign_exit_for_cp
    java -cp "${WORKDIR}/cp/BOOT-INF/classes:${WORKDIR}/cp/BOOT-INF/lib/*" \
        "${VALSRC}/SignExit.java" \
        "$(grep '^POS_VALIDATOR_KEY=' "${WORKDIR}/node-$1/validator.env" | cut -d= -f2-)" "$2"
}

seed_env_drop() { # $1=varname $2=port — remove host:port from a seed list in common.env
    python3 - "${WORKDIR}/common.env" "$1" "$2" <<'PYEOF'
import re, sys
path, var, port = sys.argv[1], sys.argv[2], sys.argv[3]
s = open(path).read()
m = re.search(rf'^{var}="([^"]*)"$', s, re.M)
if m:
    kept = [x for x in m.group(1).split(',') if x and not x.endswith(':' + port)]
    s = re.sub(rf'^{var}="[^"]*"$', f'{var}="{",".join(kept)}"', s, count=1, flags=re.M)
    open(path, 'w').write(s)
PYEOF
}

cmd_leave() { # $1=index — signed BLOCKTYPE_EXIT, stop it, drop from seeds
    local i="$1" out pub sig resp ok=0 nonce
    [ -n "$i" ] || die "leave N"
    # The exit signature binds to the node's max-confirmed chainLength at
    # submission time; retry when the chain advances in between.
    for _ in $(seq 1 6); do
        nonce="$(cl_of "$i")"
        if [ -z "${nonce:-}" ] || [ "$nonce" = "-" ]; then sleep 5; continue; fi
        out="$(sign_exit_for "$i" "$nonce")" || { sleep 5; continue; }
        pub="$(printf '%s\n' "$out" | grep '^PUBKEY=' | cut -d= -f2-)"
        sig="$(printf '%s\n' "$out" | grep '^SIGNATURE=' | cut -d= -f2-)"
        [ -n "$sig" ] || { sleep 5; continue; }
        resp="$(api "$i" /requestValidatorExit "{\"pubkey\":\"${pub}\",\"signature\":\"${sig}\"}")"
        printf '%s' "$resp" | grep -q '"errorcode" : 0' && { ok=1; break; }
        log "exit rejected — retrying ($(printf '%s' "$resp" | tr '\n' ' ' | head -c 120))"
        sleep 8
    done
    [ "$ok" = 1 ] || die "requestValidatorExit failed for node-${i}"
    # STAMP the exit: cmd_join refuses re-keying until this cl + 2 epochs is
    # confirmed (else old deposit + fresh deposit BOTH stay active — measured
    # validators=5->6->7 voting-weight inflation across join-storm cycles).
    cl_of "$i" > "${WORKDIR}/node-${i}.leave_stamp" 2>/dev/null || true
    # Poll for the deposit ACTUALLY dropping out of the validator set instead
    # of a blind 2-epoch sleep: inclusion takes a slot and finalization needs
    # ~2 more epochs, so allow 3 — and fail loudly here rather than letting a
    # still-active old deposit inflate the validator set at join time.
    local waited=0 timeout=$(( SLOT_MS * ${POS_SLOTS_PER_EPOCH:-8} * 4 / 1000 )) vc
    log "exit accepted; waiting for the BLOCKTYPE_EXIT to finalize (validator set ${NNODES} -> $((NNODES - 1)))"
    while [ "$waited" -lt "$timeout" ]; do
        vc="$(valcount_of "$i")"
        [ -n "$vc" ] && [ "$vc" != "-" ] && [ "$vc" -lt "$NNODES" ] 2>/dev/null && \
            { log "old deposit left the validator set after ${waited}s"; break; }
        sleep 15; waited=$((waited + 15))
        [ $((waited % 60)) -eq 0 ] && log "  validators=${vc:--} (${waited}s)"
    done
    vc="$(valcount_of "$i")"
    [ -n "$vc" ] && [ "$vc" != "-" ] && [ "$vc" -ge "$NNODES" ] 2>/dev/null && \
        die "old deposit still active after ${timeout}s (validators=${vc}) — join would inflate the set"
    docker rm -f "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true
    seed_env_drop SEED_HOSTS "$((8281 + i))"
    seed_env_drop GOSSIP_SEEDS "$((9421 + i))"
    log "node-${i} exited: container stopped, seeds updated"
}

cmd_join() { # $1=index — fresh keys, seed, start, stake
    local i="$1"
    # ENFORCEMENT: a fresh-key join re-activates voting weight. If the OLD
    # deposit's exit has not finalized, old + new BOTH count — an operator
    # shortcut (kill instead of finalized leave) silently inflates the
    # validator set (audited: validators 5->6->7 across join-storm rounds).
    local stamp="${WORKDIR}/node-${i}.leave_stamp"
    if [ -f "$stamp" ]; then
        local left_cl now_cl need
        left_cl=$(cat "$stamp" | tr -dc '0-9')
        # query ANY reachable node (the joining node may be the one queried
        # otherwise — e.g. NNODES=1 or node-0 churn — and answer garbage)
        now_cl=""
        for _j in $(seq 0 $((NNODES - 1))); do
            now_cl=$(cl_of "$_j")
            [ -n "${now_cl:-}" ] && [ "${now_cl:-0}" -gt 0 ] 2>/dev/null && break
            now_cl=""
        done
        need=$(( left_cl + 2 * ${POS_SLOTS_PER_EPOCH:-8} ))
        # The exit must finalize (cl advances ~2 epochs) before a fresh-key
        # join reactivates voting weight; otherwise old + new deposits both
        # count. Wait it out instead of requiring a manual re-run (the `all`
        # flow calls join right after leave).
        if [ "${now_cl:-0}" -lt "$need" ] && [ "${JOIN_FORCE:-0}" != "1" ]; then
            local waited=0
            log "join node-${i}: waiting for exit finalization (cl=${now_cl:-0}, need>=$need)..."
            while [ "$waited" -lt 900 ] && [ "${now_cl:-0}" -lt "$need" ]; do
                sleep 15; waited=$((waited + 15))
                now_cl=""
                for _j in $(seq 0 $((NNODES - 1))); do
                    now_cl=$(cl_of "$_j")
                    [ -n "${now_cl:-0}" ] && [ "${now_cl:-0}" -gt 0 ] 2>/dev/null && break
                    now_cl=""
                done
            done
            [ "${now_cl:-0}" -ge "$need" ] ||
                die "join node-${i}: exit not finalized after ${waited}s (cl=${now_cl:-0}, need>=$need) — JOIN_FORCE=1 to override"
        fi
        rm -f "$stamp"
    elif [ -d "${WORKDIR}/node-${i}.old" ] || docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1; then
        # JOIN_FORCE also covers a consumed stamp with a stale node dir: the
        # previous join attempt may have died AFTER consuming the stamp
        # (e.g. at the sync gate), leaving no way back without this escape.
        [ "${JOIN_FORCE:-0}" = "1" ] || die "join node-${i} blocked: no finalized leave stamp (run 'leave ${i}' first, or JOIN_FORCE=1)"
        log "join node-${i}: JOIN_FORCE — overriding missing leave stamp"
    fi
    rm -rf "${WORKDIR}/node-${i}.old" && mv "${WORKDIR}/node-${i}" "${WORKDIR}/node-${i}.old" 2>/dev/null || true
    mkdir -p "${WORKDIR}/node-${i}"; make_node_env "$i"
    pg_exec "$i" -c "DROP DATABASE IF EXISTS ${DB_PREFIX}_${i};" >/dev/null
    pg_exec "$i" -c "CREATE DATABASE ${DB_PREFIX}_${i};" >/dev/null
    ( cd "${WORKDIR}/node-${i}" && bash -c "
        set -euo pipefail
        source ../common.env; source ./validator.env
        source ../validator_common.sh
        start_server" ) > "${WORKDIR}/node-${i}/start.log" 2>&1 &
    sleep 5
    # The joining validator has NO genesis funding (the chain is already live),
    # so fund it from the dedicated non-staked TEST wallet (its funds are not
    # bonded) via a real signed transfer, then stake it.
    local funder seed2 rph2
    for funder in $(seq 0 $((NNODES - 1))); do
        docker inspect "bt4-node-node-${funder}-server" >/dev/null 2>&1 && break
    done
    seed2="$(grep '^POS_VALIDATOR_KEY=' "${WORKDIR}/testwallet.env" | cut -d= -f2-)"
    rph2="$(grep '^PUBKEY_HASH=' "${WORKDIR}/node-${i}/validator.env" | cut -d= -f2-)"
    sign_exit_for_cp
    java -cp "${WORKDIR}/cp/BOOT-INF/classes:${WORKDIR}/cp/BOOT-INF/lib/*" \
        "${VALSRC}/TransferOnce.java" "$seed2" "$rph2" "${JOIN_FUND:-40000000}" \
        "http://127.0.0.1:$((8281 + funder))/" "${WORKDIR}/walletctx-join" \
        || die "join funding transfer for node-${i} failed"
    phase_stake_one "$i" >&2
    log "node-${i} rejoined with fresh identity"
}

cmd_down() {
    for i in $(seq 0 $((NNODES - 1))); do docker rm -f "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || true; done
    for i in $(seq 0 $((NNODES - 1))); do
        pg_exec "$i" -c "DROP DATABASE IF EXISTS ${DB_PREFIX}_${i};" >/dev/null 2>&1 || true
    done
    if [ "${PER_NODE_PG:-0}" = "1" ]; then
        for i in $(seq 0 $((NNODES - 1))); do
            docker rm -f "$(pg_of "$i")" >/dev/null 2>&1 || true
        done
        log "down (per-node postgres removed)"
        return 0
    fi
    log "down"
}

cmd_all() {
    local last=$((NNODES - 1))
    cmd_up
    cmd_digestcheck
    cmd_stake
    wait_finality 33 2400
    snap_logs pre
    cmd_status
    cmd_transfer
    cmd_orderhealth
    cmd_forkrate --assert
    log "=== leave ${last} ==="
    cmd_leave "$last"
    sleep 30
    DOWN_NODES="$last" cmd_verify
    check_logs pre-leave
    snap_logs post-leave
    log "=== join ${last} (fresh keys) ==="
    cmd_join "$last"
    cmd_digestcheck
    wait_finality_rel 3 2400
    DOWN_NODES="" cmd_verify
    cmd_forkrate --assert
    cmd_transfer
    cmd_orderhealth
    cmd_progress 240
    check_logs post-leave
    log "=== initsync (cold empty-DB node) ==="
    # Own log window: the post-leave snapshot must not be judged against the
    # cold boot's retry noise, and the wiped container restarts its log from 0.
    cmd_initsync
    DOWN_NODES="" cmd_verify
    cmd_forkrate --assert
    cmd_status
    log "ALL PASSED"
}

cmd_forkrate() { # [--assert] — with --assert, fail closed on forks
    local assert=0
    [ "${1:-}" = "--assert" ] && assert=1
    # Per-node beacon fork-rate + PoS selection-state snapshot (plan
    # plan/fix-pos-beacon-forks.md §1). A healthy post-warmup mesh shows
    # nonchain/total ~ 0/0 (or a few bootstrap beacons), sibling_hts == 0, and
    # non-zero mixfinal_/validators_ counts on every node. Sample repeatedly
    # during a soak to get the canonical-advance rate from the cl column.
    printf '%-8s %-7s %-10s %-13s %-11s %-9s %-10s %s\n' \
        node cl finalized nonchain/total sibling_hts fseed validators ckpt
    # Detect the postgres INNER port (a reused container may listen on a
    # non-5432 port, e.g. 21532) exactly like ensure_pg does, so this command
    # works standalone instead of printing "?".
    if [ -z "$PGINNER" ]; then
        if docker exec "${PGCONT}" psql -p "${PGPORT}" -U root -d postgres -tc 'SELECT 1' >/dev/null 2>&1; then
            PGINNER="${PGPORT}"
        else
            PGINNER=5432
        fi
    fi
    local i db counts sib rnd pv ck
    for i in $(seq 0 $((NNODES - 1))); do
        docker inspect "${CONTAINER_PREFIX}node-${i}-server" >/dev/null 2>&1 || continue
        db="${DB_PREFIX}_${i}"
        counts=$(pg_exec "$i" -d "$db" -t -A -c \
            "SELECT count(*) FILTER (WHERE chainlength = -1) || '/' || count(*) FROM blocks WHERE blocktype = 'BLOCKTYPE_BEACON';" \
            2>/dev/null || true)
        sib=$(pg_exec "$i" -d "$db" -t -A -c \
            "SELECT count(*) FROM (SELECT chainlength FROM txreward WHERE confirmed GROUP BY chainlength HAVING count(*) > 1) s;" \
            2>/dev/null || true)
        rnd=$(pg_exec "$i" -d "$db" -t -A -c \
            "SELECT count(*) FROM pos_state WHERE service='randao' AND key='fseed';" \
            2>/dev/null || true)
        pv=$(pg_exec "$i" -d "$db" -t -A -c \
            "SELECT count(*) FROM pos_state WHERE service='posvalidators' AND key LIKE 'validators_%';" \
            2>/dev/null || true)
        ck=$(pg_exec "$i" -d "$db" -t -A -c \
            "SELECT count(*) FROM pos_state WHERE service='casper' AND key LIKE 'ckpt_%';" \
            2>/dev/null || true)
        printf '%-8s %-7s %-10s %-13s %-11s %-9s %-10s %s\n' \
            "node-$i" "$(cl_of "$i")" "$(fin_of "$i")" "${counts:-?}" "${sib:-?}" \
            "${rnd:-?}" "${pv:-?}" "${ck:-?}"
        if [ "$assert" = 1 ]; then
            [ -n "${sib:-}" ] && [ "$sib" != "?" ] && [ "$sib" -gt "$SIB_MAX" ] 2>/dev/null && \
                die "node-$i: ${sib} confirmed sibling heights (fork!) > SIB_MAX=${SIB_MAX}"
            local nc="${counts%%/*}" prev
            if [ -f "${WORKDIR}/.forkrate_base" ]; then
                prev="$(grep -E "^${i}:" "${WORKDIR}/.forkrate_base" 2>/dev/null | cut -d: -f2- || true)"
                { [ -n "${prev:-}" ] && [ -n "${nc:-}" ] && [ "$nc" != "?" ] && [ "$nc" -gt $((prev + NONCHAIN_DELTA_MAX)) ]; } 2>/dev/null && \
                    die "node-$i: unconfirmed beacons ${prev} -> ${nc} (growth > ${NONCHAIN_DELTA_MAX})"
                grep -v -E "^${i}:" "${WORKDIR}/.forkrate_base" > "${WORKDIR}/.forkrate_base.tmp" 2>/dev/null || true
                mv "${WORKDIR}/.forkrate_base.tmp" "${WORKDIR}/.forkrate_base"
            fi
            [ -n "${nc:-}" ] && [ "$nc" != "?" ] && echo "${i}:${nc}" >> "${WORKDIR}/.forkrate_base"
        fi
    done
    [ "$assert" = 1 ] && log "forkrate assert clean (siblings ≤ ${SIB_MAX}, nonchain delta ≤ ${NONCHAIN_DELTA_MAX})"
}

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    digestcheck) shift; cmd_digestcheck "$@" ;;
    fault) shift; cmd_fault "$@" ;;
    fault-run) shift; cmd_fault_run "$1" ;;
    stake) shift; cmd_stake "$@" ;;
    status) shift; cmd_status ;;
    verify) shift; cmd_verify "$@" ;;
    finality) shift; wait_finality "$@" ;;
    relfinality) shift; wait_finality_rel "$@" ;;
    progress) shift; cmd_progress "$@" ;;
    initsync) shift; cmd_initsync "$@" ;;
    forkrate) shift; cmd_forkrate "$@" ;;
    justsplit) shift; cmd_justsplit "$@" ;;
    repro-justified) shift; cmd_repro_justified "$@" ;;
    transfer) shift; cmd_transfer ;;
    orderhealth) shift; cmd_orderhealth ;;
    leave) [ $# -ge 2 ] || die "leave N"; cmd_leave "$2" ;;
    join) [ $# -ge 2 ] || die "join N"; cmd_join "$2" ;;
    down) shift; cmd_down ;;
    all) shift; cmd_all "$@" ;;
    *) awk 'NR > 1 && !/^#/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "$0"; exit 1 ;;
esac
