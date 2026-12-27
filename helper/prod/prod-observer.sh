#!/usr/bin/env bash
# prod-observer.sh — run a persistent, read-only L0 observer on THIS machine,
# alongside the remote production L0 managed by prod.sh.
#
# The observer is deliberately NOT part of the production mesh:
#   * no validator key and no PoS duties (pos.dutyEnabled=false);
#   * no Kafka consumer group (server.runKafkaStream=false), so it cannot
#     steal partitions from a live prod node;
#   * no P2P seeds and no advertised peer identity (p2p.enabled=false; the
#     legacy discovery socket still binds, but the observer never joins the
#     mesh or relays blocks);
#   * API bound to loopback, no write endpoints exposed;
#   * it syncs the production chain over the public HTTPS requester API and
#     keeps its own local PostgreSQL database.
#
# The production network is read-only for this script. The one exception is
# reading the source node's genesis CSV and image tag over SSH, so the local
# observer derives exactly the same genesis hash as prod.
#
# Usage:
#   prod-observer.sh up [--wait SECS | --no-wait]   create/start the observer
#   prod-observer.sh wait [SECS]                    wait for catch-up to the
#                                                   source tip (default 3600)
#   prod-observer.sh status                         local + source chain state
#   prod-observer.sh logs [N]                       tail observer logs (50)
#   prod-observer.sh down                           stop/remove observer
#                                                   (database + genesis kept)
#   prod-observer.sh reset --yes [--no-wait]        wipe the local database and
#                                                   resync from genesis
#   prod-observer.sh help
#
# Env overrides:
#   OBSERVER_CONTAINER (l0-observer), OBSERVER_PG_CONTAINER (l0-observer-pg),
#   OBSERVER_PG_VOLUME (l0-observer-pg-data),
#   OBSERVER_DB_NAME (layer0_observer), OBSERVER_DB_PORT (5442),
#   OBSERVER_DB_USER (root), OBSERVER_DB_PASSWORD (test1234),
#   OBSERVER_API_PORT (18082), OBSERVER_BIND (127.0.0.1),
#   OBSERVER_GOSSIP_PORT (19195), OBSERVER_PEER_UDP (31417),
#   OBSERVER_PEER_TCP (31418), OBSERVER_DATA_DIR
#     (~/.local/share/bigtangle/l0-observer),
#   OBSERVER_SOURCE (default: https://<the first two L0 advertised hosts from
#     `prod.sh nodes`>; a far/rate-limited third site can stall the sync worker,
#     so it is opt-in), OBSERVER_SOURCE_HOST / OBSERVER_SOURCE_CONTAINER
#     (default: first prod L0 node, used only for image/genesis inspection),
#   OBSERVER_IMAGE (ghcr.io/bigt-ai-platform/layer0-server), IMAGE_TAG
#     (default: the tag the source prod container runs now),
#   OBSERVER_GENESIS_CSV (local CSV override; verified against the source when
#     reachable), OBSERVER_GENESIS_SHA256 (optional pin),
#   OBSERVER_GENESIS_VALIDATORS (bootstrap <pubkey>:<amountRaw> list; defaults
#     to the source container's GENESIS_VALIDATORS — part of the genesis hash),
#   OBSERVER_ALLOW_GENESIS_MISMATCH (1 = keep an explicit OBSERVER_GENESIS_CSV
#     even when the source's mounted CSV differs, e.g. a source file refreshed
#     ahead of a chain re-cut),
#   OBSERVER_XMX (2g), OBSERVER_READINESS_MIN (180),
#   OBSERVER_API_KEY / OBSERVER_API_KEY_FILE (generated once, mode 600; the
#     observer guards write endpoints with X-Api-Key even on loopback),
#   OBSERVER_UP_WAIT (1800; 0 = start without waiting),
#   OBSERVER_WAIT (3600), OBSERVER_POLL (5), OBSERVER_STALL (900),
#   SSH_USER SSH_OPTS SSH_USER_MAP JUMP_HOST (source inspection only).
#
# The source default is production L0. To observe a different L0 source, set
# OBSERVER_SOURCE to its HTTPS URL and OBSERVER_SOURCE_HOST/CONTAINER to the
# matching prod.sh topology entry.
set -euo pipefail

PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
PROD_SH="${PROD_DIR}/prod.sh"

OBSERVER_CONTAINER="${OBSERVER_CONTAINER:-l0-observer}"
OBSERVER_PG_CONTAINER="${OBSERVER_PG_CONTAINER:-l0-observer-pg}"
OBSERVER_PG_VOLUME="${OBSERVER_PG_VOLUME:-l0-observer-pg-data}"
OBSERVER_DB_NAME="${OBSERVER_DB_NAME:-layer0_observer}"
OBSERVER_DB_PORT="${OBSERVER_DB_PORT:-5442}"
OBSERVER_DB_USER="${OBSERVER_DB_USER:-root}"
OBSERVER_DB_PASSWORD="${OBSERVER_DB_PASSWORD:-test1234}"
OBSERVER_API_PORT="${OBSERVER_API_PORT:-18082}"
OBSERVER_BIND="${OBSERVER_BIND:-127.0.0.1}"
OBSERVER_GOSSIP_PORT="${OBSERVER_GOSSIP_PORT:-19195}"
OBSERVER_PEER_UDP="${OBSERVER_PEER_UDP:-31417}"
OBSERVER_PEER_TCP="${OBSERVER_PEER_TCP:-31418}"
OBSERVER_DATA_DIR="${OBSERVER_DATA_DIR:-${HOME}/.local/share/bigtangle/l0-observer}"
OBSERVER_IMAGE="${OBSERVER_IMAGE:-ghcr.io/bigt-ai-platform/layer0-server}"
OBSERVER_GENESIS_CSV="${OBSERVER_GENESIS_CSV:-}"
OBSERVER_GENESIS_SHA256="${OBSERVER_GENESIS_SHA256:-}"
OBSERVER_GENESIS_VALIDATORS="${OBSERVER_GENESIS_VALIDATORS:-${GENESIS_VALIDATORS:-}}"
OBSERVER_ALLOW_GENESIS_MISMATCH="${OBSERVER_ALLOW_GENESIS_MISMATCH:-0}"
OBSERVER_XMX="${OBSERVER_XMX:-2g}"
OBSERVER_READINESS_MIN="${OBSERVER_READINESS_MIN:-180}"
OBSERVER_API_KEY="${OBSERVER_API_KEY:-}"
OBSERVER_API_KEY_FILE="${OBSERVER_API_KEY_FILE:-${OBSERVER_DATA_DIR}/api.key}"
OBSERVER_UP_WAIT="${OBSERVER_UP_WAIT:-1800}"
OBSERVER_WAIT="${OBSERVER_WAIT:-3600}"
OBSERVER_POLL="${OBSERVER_POLL:-5}"
OBSERVER_STALL="${OBSERVER_STALL:-900}"
OBSERVER_SOURCE="${OBSERVER_SOURCE:-}"
OBSERVER_SOURCE_HOST="${OBSERVER_SOURCE_HOST:-}"
OBSERVER_SOURCE_CONTAINER="${OBSERVER_SOURCE_CONTAINER:-}"
IMAGE_TAG="${IMAGE_TAG:-}"

GENESIS_FILE="${OBSERVER_DATA_DIR}/genesis.csv"
GENESIS_ACTIVE=0
SOURCE_IMAGE_TAG=""
SOURCE_GENESIS_PATH=""
SOURCE_GENESIS_VALIDATORS=""
SOURCE_INSPECTED=0

SSH_USER="${SSH_USER:-root}"
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"

log() { echo "[observer] $*"; }
die() { echo "[observer] FAIL: $*" >&2; exit 1; }

usage() { awk 'NR>=2 && /^set -euo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; }

map_get() { # $1=map "k=v,k=v" $2=key → value (empty if absent)
    local entry
    local IFS=','
    for entry in $1; do
        if [ "${entry%%=*}" = "$2" ]; then printf '%s' "${entry#*=}"; return 0; fi
    done
}

ssh_user_of() { # $1=host → ssh login user
    local u
    u="$(map_get "$SSH_USER_MAP" "$1")"
    printf '%s' "${u:-$SSH_USER}"
}

ssh_transport() {
    if [ -n "$JUMP_HOST" ]; then
        echo "ssh $SSH_OPTS -J $JUMP_HOST -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}

remote() { # $1=host rest=command (runs as root via sudo for non-root logins)
    local host="$1"; shift
    local user cmd="$*"
    user="$(ssh_user_of "$host")"
    if [ "$user" != root ]; then
        cmd="sudo -n bash -c $(printf '%q' "$cmd")"
    fi
    # shellcheck disable=SC2086
    $(ssh_transport) "${user}@${host}" "$cmd"
}

require_tools() {
    for t in docker curl python3; do
        command -v "$t" >/dev/null 2>&1 || die "required tool not found: $t"
    done
    docker info >/dev/null 2>&1 || die "docker daemon is not reachable (is $USER in the docker group?)"
}

resolve_source_defaults() {
    local line idx host adv port cname image
    local -a lines=()
    local srcs="" count=0

    if [ -x "$PROD_SH" ]; then
        mapfile -t lines < <("$PROD_SH" nodes 2>/dev/null || true)
    fi
    for line in "${lines[@]}"; do
        read -r idx host adv port cname image <<<"$line"
        [ -n "${host:-}" ] || continue
        # The requester probe walks EVERY source before syncing. A distant or
        # rate-limited site (e.g. the HK node serving a 1 MB genesis over a slow
        # link) can hold the single sync worker for its full read timeout, so
        # the default is the two EU sites; add more via OBSERVER_SOURCE.
        if [ "$count" -lt 2 ]; then
            srcs="${srcs}${srcs:+,}https://${adv}"
            count=$((count + 1))
        fi
        : "${OBSERVER_SOURCE_HOST:=$host}"
        : "${OBSERVER_SOURCE_CONTAINER:=$cname}"
    done

    if [ -z "$OBSERVER_SOURCE" ]; then
        if [ -n "$srcs" ]; then
            OBSERVER_SOURCE="$srcs"
        else
            OBSERVER_SOURCE="https://eu1.bigtangle.org,https://eu2.bigtangle.org"
        fi
    fi
    : "${OBSERVER_SOURCE_HOST:=s1001.bigt.ai}"
    : "${OBSERVER_SOURCE_CONTAINER:=l0-server}"
}

inspect_source() {
    local img envs
    SOURCE_INSPECTED=0
    img="$(remote "$OBSERVER_SOURCE_HOST" \
        "docker inspect -f '{{.Config.Image}}' '${OBSERVER_SOURCE_CONTAINER}'" 2>/dev/null || true)"
    if [ -z "$img" ]; then
        if [ -z "$IMAGE_TAG" ] || [ -z "$OBSERVER_GENESIS_CSV" ]; then
            die "cannot inspect ${OBSERVER_SOURCE_HOST}/${OBSERVER_SOURCE_CONTAINER} over SSH. Set IMAGE_TAG and OBSERVER_GENESIS_CSV explicitly, or fix SSH_OPTS."
        fi
        log "WARN: source container not inspectable over SSH — relying on explicit IMAGE_TAG + OBSERVER_GENESIS_CSV"
        return 0
    fi
    SOURCE_INSPECTED=1
    SOURCE_IMAGE_TAG="${img##*:}"
    SOURCE_GENESIS_PATH="$(remote "$OBSERVER_SOURCE_HOST" \
        "docker inspect -f '{{range .Mounts}}{{if eq .Destination \"/genesis.csv\"}}{{.Source}}{{end}}{{end}}' '${OBSERVER_SOURCE_CONTAINER}'" 2>/dev/null || true)"
    envs="$(remote "$OBSERVER_SOURCE_HOST" \
        "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' '${OBSERVER_SOURCE_CONTAINER}'" 2>/dev/null || true)"
    SOURCE_GENESIS_VALIDATORS="$(printf '%s\n' "$envs" | sed -n 's/^GENESIS_VALIDATORS=//p' | head -n 1)"
    [ -n "$SOURCE_GENESIS_VALIDATORS" ] \
        || SOURCE_GENESIS_VALIDATORS="$(printf '%s\n' "$envs" | sed -n 's/^L0_GENESIS_VALIDATORS=//p' | head -n 1)"
    if [ -n "$SOURCE_GENESIS_VALIDATORS" ]; then
        if [ -n "$OBSERVER_GENESIS_VALIDATORS" ] && [ "$OBSERVER_GENESIS_VALIDATORS" != "$SOURCE_GENESIS_VALIDATORS" ]; then
            die "GENESIS_VALIDATORS differs from source ${OBSERVER_SOURCE_HOST}/${OBSERVER_SOURCE_CONTAINER} — that is a different genesis hash. Unset OBSERVER_GENESIS_VALIDATORS to inherit the source list."
        fi
        OBSERVER_GENESIS_VALIDATORS="$SOURCE_GENESIS_VALIDATORS"
        log "source GENESIS_VALIDATORS inherited (${#OBSERVER_GENESIS_VALIDATORS} bytes; part of the genesis hash)"
    else
        log "source has no GENESIS_VALIDATORS env"
    fi
    [ -n "$IMAGE_TAG" ] || IMAGE_TAG="$SOURCE_IMAGE_TAG"
    log "source ${OBSERVER_SOURCE_HOST}/${OBSERVER_SOURCE_CONTAINER}: image ${OBSERVER_IMAGE}:${IMAGE_TAG}"
    if [ -n "$SOURCE_GENESIS_PATH" ]; then
        log "source genesis mount: ${SOURCE_GENESIS_PATH}"
    else
        log "source has no /genesis.csv mount (code-default genesis)"
    fi
}

stage_genesis() {
    local tmp="${GENESIS_FILE}.tmp.$$"
    local lsum rsum

    mkdir -p "$OBSERVER_DATA_DIR"

    if [ -n "$OBSERVER_GENESIS_CSV" ]; then
        [ -f "$OBSERVER_GENESIS_CSV" ] || die "OBSERVER_GENESIS_CSV not found: $OBSERVER_GENESIS_CSV"
        cp "$OBSERVER_GENESIS_CSV" "$tmp"
        if [ "$SOURCE_INSPECTED" = 1 ] && [ -n "$SOURCE_GENESIS_PATH" ]; then
            rsum="$(remote "$OBSERVER_SOURCE_HOST" "sha256sum '${SOURCE_GENESIS_PATH}'" 2>/dev/null | awk '{print $1}')"
            lsum="$(sha256sum "$tmp" | awk '{print $1}')"
            if [ "$rsum" != "$lsum" ]; then
                if [ "$OBSERVER_ALLOW_GENESIS_MISMATCH" = 1 ]; then
                    log "WARN: OBSERVER_GENESIS_CSV differs from source mount (local=${lsum}, source=${rsum:-unreadable}); keeping local override"
                else
                    die "genesis disagreement: OBSERVER_GENESIS_CSV sha256=${lsum} != source ${rsum:-unreadable} (set OBSERVER_ALLOW_GENESIS_MISMATCH=1 to keep an explicit override)"
                fi
            fi
        fi
    elif [ "$SOURCE_INSPECTED" = 1 ] && [ -n "$SOURCE_GENESIS_PATH" ]; then
        log "staging genesis from ${OBSERVER_SOURCE_HOST}:${SOURCE_GENESIS_PATH}"
        remote "$OBSERVER_SOURCE_HOST" "cat '${SOURCE_GENESIS_PATH}'" > "$tmp" \
            || die "cannot copy the source genesis CSV"
        [ -s "$tmp" ] || die "source genesis CSV is empty"
        lsum="$(sha256sum "$tmp" | awk '{print $1}')"
        rsum="$(remote "$OBSERVER_SOURCE_HOST" "sha256sum '${SOURCE_GENESIS_PATH}'" 2>/dev/null | awk '{print $1}')"
        [ "$lsum" = "$rsum" ] \
            || die "genesis checksum mismatch after copy (local=${lsum}, source=${rsum:-unreadable})"
    else
        rm -f "$tmp"
        GENESIS_ACTIVE=0
        log "no source genesis CSV — observer will use the code-default genesis"
        # Never mount a stale local CSV over a source that does not use one.
        rm -f "$GENESIS_FILE"
        return 0
    fi

    lsum="$(sha256sum "$tmp" | awk '{print $1}')"
    if [ -n "$OBSERVER_GENESIS_SHA256" ] && [ "$lsum" != "$OBSERVER_GENESIS_SHA256" ]; then
        rm -f "$tmp"
        die "genesis sha256=${lsum} != OBSERVER_GENESIS_SHA256=${OBSERVER_GENESIS_SHA256}"
    fi
    chmod 644 "$tmp"
    mv -f "$tmp" "$GENESIS_FILE"
    GENESIS_ACTIVE=1
    log "genesis staged at ${GENESIS_FILE} (sha256=${lsum})"
}

ensure_pg() {
    local cstate
    if docker inspect "$OBSERVER_PG_CONTAINER" >/dev/null 2>&1; then
        cstate="$(docker inspect -f '{{.State.Running}}' "$OBSERVER_PG_CONTAINER" 2>/dev/null || echo false)"
        if [ "$cstate" != "true" ]; then
            log "starting existing postgres ${OBSERVER_PG_CONTAINER}"
            docker start "$OBSERVER_PG_CONTAINER" >/dev/null
        else
            log "postgres ${OBSERVER_PG_CONTAINER} already running"
        fi
    else
        docker volume inspect "$OBSERVER_PG_VOLUME" >/dev/null 2>&1 \
            || docker volume create "$OBSERVER_PG_VOLUME" >/dev/null
        log "creating postgres ${OBSERVER_PG_CONTAINER} on 127.0.0.1:${OBSERVER_DB_PORT} (volume ${OBSERVER_PG_VOLUME})"
        docker run -d --name "$OBSERVER_PG_CONTAINER" --network host --restart unless-stopped \
            -e "POSTGRES_USER=${OBSERVER_DB_USER}" \
            -e "POSTGRES_PASSWORD=${OBSERVER_DB_PASSWORD}" \
            -e "POSTGRES_DB=postgres" \
            -e "PGPORT=${OBSERVER_DB_PORT}" \
            -v "${OBSERVER_PG_VOLUME}:/var/lib/postgresql/data" \
            postgres:16 -c "port=${OBSERVER_DB_PORT}" -c listen_addresses=localhost >/dev/null
    fi

    local _
    for _ in $(seq 1 30); do
        if docker exec "$OBSERVER_PG_CONTAINER" \
            pg_isready -U "$OBSERVER_DB_USER" -h 127.0.0.1 -p "$OBSERVER_DB_PORT" >/dev/null 2>&1; then
            return 0
        fi
        sleep 2
    done
    die "postgres ${OBSERVER_PG_CONTAINER} did not become ready on 127.0.0.1:${OBSERVER_DB_PORT}"
}

ensure_db() {
    local exists
    exists="$(docker exec "$OBSERVER_PG_CONTAINER" psql -U "$OBSERVER_DB_USER" -d postgres -tA \
        -c "SELECT 1 FROM pg_database WHERE datname='${OBSERVER_DB_NAME}'" 2>/dev/null || true)"
    if [ "$exists" != "1" ]; then
        log "creating database ${OBSERVER_DB_NAME}"
        docker exec "$OBSERVER_PG_CONTAINER" psql -U "$OBSERVER_DB_USER" -d postgres \
            -c "CREATE DATABASE \"${OBSERVER_DB_NAME}\";" >/dev/null \
            || die "cannot create database ${OBSERVER_DB_NAME}"
    fi
}

ensure_image() {
    if docker image inspect "${OBSERVER_IMAGE}:${IMAGE_TAG}" >/dev/null 2>&1; then
        return 0
    fi
    log "pulling ${OBSERVER_IMAGE}:${IMAGE_TAG}"
    docker pull "${OBSERVER_IMAGE}:${IMAGE_TAG}" >/dev/null \
        || die "cannot pull ${OBSERVER_IMAGE}:${IMAGE_TAG} — set IMAGE_TAG to an available tag"
}

ensure_api_key() {
    [ -n "$OBSERVER_API_KEY" ] && return 0
    mkdir -p "$OBSERVER_DATA_DIR"
    if [ -s "$OBSERVER_API_KEY_FILE" ]; then
        OBSERVER_API_KEY="$(tr -d '[:space:]' < "$OBSERVER_API_KEY_FILE")"
    fi
    if [ -z "$OBSERVER_API_KEY" ]; then
        OBSERVER_API_KEY="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
        (umask 077; printf '%s\n' "$OBSERVER_API_KEY" > "$OBSERVER_API_KEY_FILE")
        log "generated observer API key at ${OBSERVER_API_KEY_FILE} (mode 600)"
    fi
    [ -n "$OBSERVER_API_KEY" ] || die "cannot generate an observer API key"
}

start_observer() {
    local -a mounts=() genesis_arg=() genesis_env=() jvm=()
    if [ "$GENESIS_ACTIVE" = 1 ]; then
        mounts=(-v "${GENESIS_FILE}:/genesis.csv:ro")
        genesis_arg=(-Dbigtangle.genesis.csv=/genesis.csv)
    fi
    if [ -n "$OBSERVER_GENESIS_VALIDATORS" ]; then
        genesis_env=(-e "GENESIS_VALIDATORS=${OBSERVER_GENESIS_VALIDATORS}")
    fi
    jvm=("-Xmx${OBSERVER_XMX}" "-Xlog:gc:stdout:time,uptime,level,tags")

    log "starting ${OBSERVER_CONTAINER}: api ${OBSERVER_BIND}:${OBSERVER_API_PORT}, db ${OBSERVER_DB_NAME}@127.0.0.1:${OBSERVER_DB_PORT}"
    docker rm -f "$OBSERVER_CONTAINER" >/dev/null 2>&1 || true
    # shellcheck disable=SC2086
    docker run -d --name "$OBSERVER_CONTAINER" --network host --restart unless-stopped \
        --init --stop-timeout 30 \
        -e "HEALTHCHECK_PORT=${OBSERVER_API_PORT}" \
        -e "SERVER_APIKEY=${OBSERVER_API_KEY}" \
        -e "DB_PASSWORD=${OBSERVER_DB_PASSWORD}" \
        -e "CONSUMERIDSUFFIX=observer-${OBSERVER_API_PORT}" \
        "${genesis_env[@]}" \
        "${mounts[@]}" \
        --entrypoint java "${OBSERVER_IMAGE}:${IMAGE_TAG}" \
        "${jvm[@]}" -XX:+ExitOnOutOfMemoryError -Dhazelcast.socket.bind.any=false \
        "-Dbigtangle.readinessTimeoutMinutes=${OBSERVER_READINESS_MIN}" \
        "${genesis_arg[@]}" \
        --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
        --add-exports java.base/java.lang=ALL-UNNAMED \
        -jar /app/app.jar \
        "--server.port=${OBSERVER_API_PORT}" \
        "--server.address=${OBSERVER_BIND}" \
        --server.net=Mainnet \
        --server.chain=L0 \
        --store.domain=core \
        --db.hostname=localhost \
        "--db.port=${OBSERVER_DB_PORT}" \
        "--db.dbName=${OBSERVER_DB_NAME}" \
        "--db.username=${OBSERVER_DB_USER}" \
        --server.createtable=true \
        --server.runKafkaStream=false \
        "--server.requester=${OBSERVER_SOURCE}" \
        --service.schedule.chainlength=true \
        --service.schedule.blockbatch=true \
        --service.schedule.microbatch=true \
        --service.schedule.initsync=true \
        "--service.schedule.syncrate=15000" \
        "--peer.udpPort=${OBSERVER_PEER_UDP}" \
        "--peer.tcpPort=${OBSERVER_PEER_TCP}" \
        "--gossip.port=${OBSERVER_GOSSIP_PORT}" \
        --p2p.enabled=false \
        --pos.dutyEnabled=false \
        --pos.proposeEnabled=false \
        >/dev/null || die "observer container failed to start"
}

api_state() { # $1=base-url → "cl|fin|ready|finalizedHash"
    { curl -sS -m 10 -X POST "$1/getChainNumber" \
        -H 'Content-Type: application/json' -d '{}' 2>/dev/null || true; } \
        | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print("-|-|0|")
    sys.exit()
if not isinstance(d, dict) or d.get("errorcode"):
    print("-|-|0|")
    sys.exit()
r = d.get("txReward") or {}
if isinstance(r, str):
    try:
        r = json.loads(r)
    except Exception:
        r = {}
if not isinstance(r, dict):
    r = {}
cl = r.get("chainLength")
fin = d.get("finalizedChainLength")
fh = d.get("finalizedBlockHash") or ""
cl = "0" if cl is None else str(cl)
fin = "" if fin is None else str(fin)
print(f"{cl}|{fin}|1|{fh}")
'
}

source_state() { # → "cl|fin|ready|hash|url" from the first healthy source
    local u st cl fin ready fh
    local IFS=','
    for u in $OBSERVER_SOURCE; do
        st="$(api_state "$u")"
        IFS='|' read -r cl fin ready fh <<<"$st"
        if [ "$ready" = 1 ]; then
            printf '%s|%s\n' "$st" "$u"
            return 0
        fi
    done
    return 1
}

db_chainlength() {
    local v
    v="$(docker exec "$OBSERVER_PG_CONTAINER" psql -U "$OBSERVER_DB_USER" -d "$OBSERVER_DB_NAME" \
        -tA -c "SELECT COALESCE(max(chainlength),-1) FROM txreward WHERE confirmed" 2>/dev/null || true)"
    if [[ "$v" =~ ^-?[0-9]+$ ]]; then printf '%s' "$v"; else printf '%s' "-1"; fi
}

container_state() {
    local s
    s="$(docker inspect -f '{{.State.Status}}' "$OBSERVER_CONTAINER" 2>/dev/null || true)"
    printf '%s' "${s:-missing}"
}

container_restarts() {
    local s
    s="$(docker inspect -f '{{.RestartCount}}' "$OBSERVER_CONTAINER" 2>/dev/null || true)"
    printf '%s' "${s:-?}"
}

cmd_up() {
    local wait_secs="$OBSERVER_UP_WAIT"
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --wait|--timeout) [ "$#" -ge 2 ] || die "$1 requires seconds"; wait_secs="$2"; shift 2 ;;
            --wait=*|--timeout=*) wait_secs="${1#*=}"; shift ;;
            --no-wait) wait_secs=0; shift ;;
            *) die "unknown up option '$1' (see help)" ;;
        esac
    done
    [[ "$wait_secs" =~ ^[0-9]+$ ]] || die "--wait must be a non-negative integer"
    [[ "$OBSERVER_DB_NAME" =~ ^[A-Za-z0-9_]+$ ]] || die "OBSERVER_DB_NAME must match [A-Za-z0-9_]+"

    require_tools
    resolve_source_defaults
    inspect_source
    [ -n "$IMAGE_TAG" ] || die "IMAGE_TAG is empty (source inspection failed)"
    stage_genesis
    ensure_image
    ensure_api_key
    ensure_pg
    ensure_db
    start_observer
    log "observer container ${OBSERVER_CONTAINER} started"
    if [ "$wait_secs" -gt 0 ]; then
        cmd_wait "$wait_secs"
    else
        log "not waiting (OBSERVER_UP_WAIT=0); run '$0 status' / '$0 wait'"
    fi
}

cmd_wait() {
    local budget="${1:-$OBSERVER_WAIT}"
    [[ "$budget" =~ ^[0-9]+$ ]] || die "wait budget must be a positive integer"
    [[ "$OBSERVER_POLL" =~ ^[0-9]+$ ]] && [ "$OBSERVER_POLL" -gt 0 ] || die "OBSERVER_POLL must be positive"
    [[ "$OBSERVER_STALL" =~ ^[0-9]+$ ]] && [ "$OBSERVER_STALL" -gt 0 ] || die "OBSERVER_STALL must be positive"

    require_tools
    resolve_source_defaults
    local sst target_cl target_fin target_hash src_url
    if ! sst="$(source_state)"; then
        die "no source answers getChainNumber: ${OBSERVER_SOURCE}"
    fi
    IFS='|' read -r target_cl target_fin _ target_hash src_url <<<"$sst"
    [ "${target_cl:-0}" -gt 0 ] 2>/dev/null || die "source ${src_url} advertises no chain history (cl=${target_cl:-?})"
    target_fin="${target_fin:-0}"

    log "waiting up to ${budget}s for observer to reach source ${src_url}: cl>=${target_cl} fin>=${target_fin}"
    local waited=0 lastdb="" since_db=0 st cl fin ready fh dbcl
    while [ "$waited" -lt "$budget" ]; do
        st="$(api_state "http://127.0.0.1:${OBSERVER_API_PORT}")"
        IFS='|' read -r cl fin ready fh <<<"$st"
        dbcl="$(db_chainlength)"
        if [ "$ready" = 1 ] && [ "${cl:-0}" -ge "$target_cl" ] 2>/dev/null \
           && [ -n "$fin" ] && [ "${fin:-0}" -ge "$target_fin" ] 2>/dev/null; then
            log "observer caught up: cl=${cl} fin=${fin} db=${dbcl} (source was cl=${target_cl} fin=${target_fin})"
            cmd_status || true
            return 0
        fi
        if [ "$dbcl" != "$lastdb" ]; then lastdb="$dbcl"; since_db="$waited"; fi
        if [ "$waited" -gt 0 ] && [ $((waited - since_db)) -ge "$OBSERVER_STALL" ]; then
            die "observer DB tip frozen at cl=${dbcl} for $((waited - since_db))s (api_cl=${cl:-none} fin=${fin:-none}, source cl=${target_cl} fin=${target_fin}) — check '$0 logs'"
        fi
        if [ $((waited % 30)) -eq 0 ]; then
            log "  db_cl=${dbcl} api_cl=${cl:-none} fin=${fin:-none} ready=${ready} (target cl>=${target_cl} fin>=${target_fin}) ${waited}s"
        fi
        sleep "$OBSERVER_POLL"; waited=$((waited + OBSERVER_POLL))
    done
    die "observer did not catch up to cl>=${target_cl} fin>=${target_fin} in ${budget}s (db_cl=$(db_chainlength)) — raise the wait budget or check '$0 logs'"
}

cmd_status() {
    require_tools
    resolve_source_defaults
    local st restarts api_up ready chain src sst cl fin fh src_url dbcl rc=0 image_ref
    st="$(container_state)"
    restarts="$(container_restarts)"
    image_ref="$(docker inspect -f '{{.Config.Image}}' "$OBSERVER_CONTAINER" 2>/dev/null || true)"
    [ -n "$image_ref" ] || image_ref="${OBSERVER_IMAGE}:${IMAGE_TAG:-auto}"
    api_up="down"
    curl -sf -m 5 "http://127.0.0.1:${OBSERVER_API_PORT}/" >/dev/null 2>&1 && api_up="up"
    ready="down"
    curl -sf -m 5 "http://127.0.0.1:${OBSERVER_API_PORT}/readiness" 2>/dev/null \
        | grep -Eq '"status"[[:space:]]*:[[:space:]]*"OK"' && ready="OK"
    src="$(api_state "http://127.0.0.1:${OBSERVER_API_PORT}")"
    IFS='|' read -r cl fin _ fh <<<"$src"
    chain="down"; [ "${cl:-0}" -gt 0 ] 2>/dev/null && chain="up"
    dbcl="$(db_chainlength)"

    printf '  local  %-22s container=%-9s restarts=%-4s api=%-4s readiness=%-4s chain=%-4s db_cl=%s\n' \
        "${OBSERVER_BIND}:${OBSERVER_API_PORT}" "$st" "$restarts" "$api_up" "$ready" "$chain" "$dbcl"
    if [ "$st" = running ] && [ "$api_up" = up ] && [ "$ready" = OK ] && [ "$chain" = up ]; then
        printf '  chain  cl=%s finalized=%s finalized_hash=%s\n' "${cl:-?}" "${fin:-none}" "${fh:0:16}…"
    else
        rc=1
    fi
    if sst="$(source_state)"; then
        IFS='|' read -r _ _ _ _ src_url <<<"$sst"
        printf '  source %s\n' "$src_url"
    else
        printf '  source unreachable (%s)\n' "$OBSERVER_SOURCE"
    fi
    printf '  image  %s\n' "$image_ref"
    return "$rc"
}

cmd_logs() {
    local n="${1:-50}"
    docker logs --tail="$n" "$OBSERVER_CONTAINER" 2>&1 || true
}

cmd_down() {
    log "removing observer ${OBSERVER_CONTAINER} (database, volume and genesis kept)"
    docker rm -f "$OBSERVER_CONTAINER" >/dev/null 2>&1 || true
}

cmd_reset() {
    local yes=0 wait_arg="--wait"
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --yes|-y) yes=1; shift ;;
            --no-wait) wait_arg="--no-wait"; shift ;;
            --wait|--timeout) wait_arg="$1"; [ "$#" -ge 2 ] || die "$1 requires seconds"; wait_arg="$1 $2"; shift 2 ;;
            --wait=*|--timeout=*) wait_arg="$1"; shift ;;
            *) die "unknown reset option '$1' (see help)" ;;
        esac
    done
    if [ "$yes" != 1 ]; then
        if [ ! -t 0 ]; then
            die "reset drops the local observer database; pass --yes to confirm"
        fi
        printf 'Drop local observer database %s and resync from genesis? [y/N] ' "$OBSERVER_DB_NAME" >&2
        read -r ans
        case "$ans" in y | Y | yes) ;; *) log "reset aborted"; return 0 ;; esac
    fi
    require_tools
    resolve_source_defaults
    log "stopping ${OBSERVER_CONTAINER} and dropping ${OBSERVER_DB_NAME}"
    docker rm -f "$OBSERVER_CONTAINER" >/dev/null 2>&1 || true
    if docker inspect "$OBSERVER_PG_CONTAINER" >/dev/null 2>&1; then
        docker start "$OBSERVER_PG_CONTAINER" >/dev/null 2>&1 || true
        docker exec "$OBSERVER_PG_CONTAINER" psql -U "$OBSERVER_DB_USER" -d postgres \
            -c "DROP DATABASE IF EXISTS \"${OBSERVER_DB_NAME}\" WITH (FORCE);" >/dev/null \
            || die "cannot drop database ${OBSERVER_DB_NAME}"
    fi
    # shellcheck disable=SC2086
    cmd_up $wait_arg
}

case "${1:-help}" in
    up) shift; cmd_up "$@" ;;
    wait) shift; cmd_wait "${1:-$OBSERVER_WAIT}" ;;
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "${1:-50}" ;;
    down) shift; cmd_down "$@" ;;
    reset) shift; cmd_reset "$@" ;;
    help|-h|--help) usage ;;
    *) usage; exit 1 ;;
esac
