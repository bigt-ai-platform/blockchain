#!/usr/bin/env bash
# prod-kafka.sh — N-broker KRaft Kafka mirror cluster for prod (primary transport).
#
# One combined broker (+controller on the configured controller set) per host;
# every chain topic is replicated across the brokers, so each broker mirrors
# all data. Validators consume the full bootstrap list; P2P gossip stays a hard
# fallback only
# (see BlockSaveService.broadcastBytes: gossip fires only when Kafka is off or
# the publish fails).
#
#   s1001.bigt.ai   (node 1)  advertised kafkaeu1.bigtangle.org:9092  controller
#   s2001.bigt.ai   (node 2)  advertised kafkaeu2.bigtangle.org:9092  controller
#   hk1002.bigt.ai  (node 3)  advertised kafkahk1.bigtangle.org:9092  controller
#
# Usage:
#   prod-kafka.sh up          rolling upgrade: pull everywhere, restart one broker
#                             at a time with rejoin check, create topics
#   prod-kafka.sh add <idx>   start ONE additional broker (0-based index) on a
#                             live cluster — additive, existing brokers untouched
#   prod-kafka.sh topics      (re)create + verify chain topics and topic configs
#                             (raises replication factor to KAFKA_REPLICATION_FACTOR)
#   prod-kafka.sh purge       DELETE + recreate the chain topics (drops ALL retained
#                             data). Use on an L0 chain reset: the mirror retains
#                             KAFKA_RETENTION_MS (3 days by default), so recent
#                             pre-reset blocks otherwise replay on every node and can
#                             never connect. Only the chains in
#                             KAFKA_CHAINS/KAFKA_CHAIN are touched.
#   prod-kafka.sh check       read-only: find a reachable broker AND require an
#                             elected controller leader with a majority of the
#                             metadata-quorum voters reachable on their
#                             controller listeners, without changing topics
#                             (used by reset preflights before cmd_down).
#   prod-kafka.sh status      broker state + topic/URP overview per host
#   prod-kafka.sh bootstrap   print the client bootstrap string for
#                             KAFKA_BOOTSTRAP / BOOT_STRAP_SERVERS
#   prod-kafka.sh down [--wipe]  stop brokers (data kept unless --wipe)
#
# Env overrides:
#   SSH_USER SSH_OPTS JUMP_HOST, KAFKA_HOSTS, KAFKA_ADVERTISED,
#   KAFKA_CONTROLLER_IDS (0-based CSV of nodes that run a controller; default
#     probe the running cluster's KAFKA_CONTROLLER_QUORUM_VOTERS so a
#     broker-only mirror node stays broker-only, else the set recorded in
#     .controllers by the last approved start (so `down`+`up`, which removes
#     the containers, keeps the same set), else all hosts on a fresh cluster.
#     Set e.g. "0,1" to pin the set explicitly — in this Kafka build
#     `kafka-metadata-quorum` has no add-controller, so growing the static
#     controller quorum needs a coordinated restart and an explicit set that
#     differs from the live one (node ids or advertised addresses) is refused
#     unless ALLOW_QUORUM_CHANGE=1), KAFKA_IMAGE,
#   KAFKA_CONTAINER, KAFKA_DATA_DIR, KAFKA_CHAINS (default "L0,SOCIAL";
#   KAFKA_CHAIN still works as a single-chain override), KAFKA_PARTITIONS,
#   KAFKA_REPLICATION_FACTOR (default min(#hosts,3)), KAFKA_MAX_MESSAGE_BYTES,
#   KAFKA_RETENTION_MS, CLUSTER_ID (else read from a running broker, then
#   generated once and stored next to this script).
#   UPGRADE_ORDER (default "1 0" via reverse index — broker 2 restarts first;
#     e.g. UPGRADE_ORDER="0" touches only broker 1).
#
# Prerequisites per host: docker, open TCP 9092 (clients) + 9093 (controllers),
# DNS A records for every KAFKA_ADVERTISED name -> host public IPs.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"

KAFKA_HOSTS="${KAFKA_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,hk1002.bigt.ai}"
KAFKA_ADVERTISED="${KAFKA_ADVERTISED:-kafkaeu1.bigtangle.org,kafkaeu2.bigtangle.org,kafkahk1.bigtangle.org}"
# 0-based indices of the hosts that also run a KRaft controller. Empty = take
# the set from the running cluster (see resolve_controllers), else all hosts.
# Only set this when intentionally pinning the controller set: this Kafka
# build cannot add a controller online, and an explicit set that differs from
# the live quorum needs ALLOW_QUORUM_CHANGE=1.
KAFKA_CONTROLLER_IDS="${KAFKA_CONTROLLER_IDS:-}"
KAFKA_IMAGE="${KAFKA_IMAGE:-confluentinc/cp-kafka:7.7.1}"
KAFKA_CONTAINER="${KAFKA_CONTAINER:-bt-kafka}"
KAFKA_DATA_DIR="${KAFKA_DATA_DIR:-/data/kafka}"
# Chains to provision topics for (comma list, e.g. "L0,SOCIAL"). Every server
# derives its topics as bigtangle-{blocks,transactions,attestations}-<chainId>
# (KafkaConfiguration.chainTopic) and brokers run with auto-create OFF, so a
# chain without its topic set is completely isolated: no block/tx/attestation
# flow between its nodes. KAFKA_CHAIN (singular) is kept as a single-chain
# override for backward compatibility.
if [ -n "${KAFKA_CHAINS:-}" ]; then
    _CHAINS_CSV="$KAFKA_CHAINS"
elif [ -n "${KAFKA_CHAIN:-}" ]; then
    _CHAINS_CSV="$KAFKA_CHAIN"
else
    _CHAINS_CSV="L0,SOCIAL"
fi
KAFKA_PARTITIONS="${KAFKA_PARTITIONS:-1}"
# Must cover a full batch block of PQ-signed txs (~6 KB each); mirrors
# KafkaMessageProducer.KAFKA_MAX_MESSAGE_BYTES (32 MB) client-side.
KAFKA_MAX_MESSAGE_BYTES="${KAFKA_MAX_MESSAGE_BYTES:-33554432}"
# Mirror keeps 3 days of chain data (259200000 ms); set -1 for infinite (bounds
# disk). Old segments are deleted on every replica once the mirror catches up.
KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS:-259200000}"
KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS// /}"
CLUSTER_FILE="${SCRIPT_DIR}/.cluster_id"
# Controller set last approved for a start (0-based CSV, e.g. "0,1"). Needed
# because cmd_down removes the containers, so nothing can be probed afterwards.
CONTROLLERS_FILE="${SCRIPT_DIR}/.controllers"

log() { echo "[prod-kafka] $*"; }
die() { echo "[prod-kafka] FAIL: $*" >&2; exit 1; }

IFS=',' read -ra HOSTS <<< "$KAFKA_HOSTS"
IFS=',' read -ra ADVS <<< "$KAFKA_ADVERTISED"
N="${#HOSTS[@]}"
[ "$N" -ge 1 ] || die "KAFKA_HOSTS is empty"
[ "${#ADVS[@]}" -eq "$N" ] || die "KAFKA_ADVERTISED must list $N names (got ${#ADVS[@]})"

# Controller membership (0-based). An explicit KAFKA_CONTROLLER_IDS wins (and
# is validated right away); otherwise the set is resolved lazily from the
# running cluster before any container is (re)created, so a broker-only mirror
# is never silently promoted to a controller voter.
CONTROLLERS=()
CONTROLLERS_MODE="auto"
if [ -n "${KAFKA_CONTROLLER_IDS:-}" ]; then
    IFS=',' read -ra CONTROLLERS <<< "$KAFKA_CONTROLLER_IDS"
    CONTROLLERS_MODE="explicit"
fi
validate_controllers() {
    local c
    [ "${#CONTROLLERS[@]}" -gt 0 ] \
        || die "controller set is empty — set KAFKA_CONTROLLER_IDS to a CSV of 0..$((N-1))"
    for c in "${CONTROLLERS[@]}"; do
        case "$c" in
            ''|*[!0-9]*) die "bad controller index '${c}' — set KAFKA_CONTROLLER_IDS to a CSV of 0..$((N-1))" ;;
        esac
        [ "$c" -lt "$N" ] || die "controller index ${c} out of range (0..$((N-1)))"
    done
}
if [ "$CONTROLLERS_MODE" = "explicit" ]; then validate_controllers; fi
is_controller() { local x="$1" c; for c in "${CONTROLLERS[@]}"; do [ "$c" = "$x" ] && return 0; done; return 1; }

KAFKA_REPLICATION_FACTOR="${KAFKA_REPLICATION_FACTOR:-$(( N < 3 ? N : 3 ))}"

TOPICS=()
IFS=',' read -ra _CHAIN_ARR <<< "$_CHAINS_CSV"
for _c in "${_CHAIN_ARR[@]}"; do
    _c="${_c//[[:space:]]/}"
    [ -n "$_c" ] || continue
    TOPICS+=("bigtangle-blocks-${_c}" "bigtangle-transactions-${_c}" "bigtangle-attestations-${_c}")
done
unset _CHAIN_ARR _c _CHAINS_CSV
[ "${#TOPICS[@]}" -gt 0 ] || die "no chains to provision (KAFKA_CHAINS/KAFKA_CHAIN empty)"

ssh_transport() {
    if [ -n "${JUMP_HOST:-}" ]; then
        echo "ssh $SSH_OPTS -J ${JUMP_HOST} -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}

remote() { # $1=host-index  rest=command
    local i="$1"; shift
    # shellcheck disable=SC2086
    $(ssh_transport) "${SSH_USER}@${HOSTS[$i]}" "$*"
}

cluster_id() {
    if [ -n "${CLUSTER_ID:-}" ]; then printf '%s' "$CLUSTER_ID"; return 0; fi
    if [ -f "$CLUSTER_FILE" ]; then cat "$CLUSTER_FILE"; return 0; fi
    # Reuse the id of an already-running broker before ever generating a new
    # one: a fresh id would make the added broker a separate cluster and orphan
    # the existing topics/data.
    local i cid
    for i in "${!HOSTS[@]}"; do
        cid="$(remote "$i" "docker inspect ${KAFKA_CONTAINER} --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null | sed -n 's/^CLUSTER_ID=//p'" 2>/dev/null | tr -d ' \n' || true)"
        if [ -n "$cid" ]; then
            printf '%s' "$cid" > "$CLUSTER_FILE"; chmod 600 "$CLUSTER_FILE"
            printf '%s' "$cid"; return 0
        fi
    done
    local id=""
    id="$(docker run --rm "$KAFKA_IMAGE" kafka-storage random-uuid 2>/dev/null | tr -d ' \n' || true)"
    if [ -z "$id" ]; then
        id="$(python3 -c "import base64,os;print(base64.urlsafe_b64encode(os.urandom(16)).decode().rstrip('='))")"
    fi
    [ -n "$id" ] || die "could not generate CLUSTER_ID"
    printf '%s' "$id" > "$CLUSTER_FILE"
    chmod 600 "$CLUSTER_FILE"
    printf '%s' "$id"
}

UPGRADE_ORDER="${UPGRADE_ORDER:-}"

quorum_voters() { # 1@adv1:9093,2@adv2:9093 (controllers only)
    local out="" c
    for c in "${CONTROLLERS[@]}"; do
        out="${out}${out:+,}$((c + 1))@${ADVS[$c]}:9093"
    done
    printf '%s' "$out"
}

# KAFKA_CONTROLLER_QUORUM_VOTERS of an already-running broker
# ("1@adv1:9093,2@adv2:9093"); empty when no broker container exists (docker
# inspect also answers for a stopped one).
running_quorum_voters() {
    local i v
    for i in "${!HOSTS[@]}"; do
        v="$(remote "$i" "docker inspect ${KAFKA_CONTAINER} --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null | sed -n 's/^KAFKA_CONTROLLER_QUORUM_VOTERS=//p'" 2>/dev/null | tr -d ' \n' || true)"
        if [ -n "$v" ]; then printf '%s' "$v"; return 0; fi
    done
}

# "1@adv1:9093,2@adv2:9093" -> CONTROLLERS (node id == host index + 1).
parse_running_voters() { # $1 = voters string
    local live="$1" ent id
    local IFS=','
    for ent in $live; do
        id="${ent%%@*}"
        case "$id" in
            ''|*[!0-9]*) die "cannot parse running KAFKA_CONTROLLER_QUORUM_VOTERS '$live'" ;;
        esac
        [ "$id" -ge 1 ] && [ "$id" -le "$N" ] \
            || die "running voter node id ${id} outside 1..${N} — KAFKA_HOSTS reordered? Set KAFKA_CONTROLLER_IDS explicitly."
        CONTROLLERS+=("$((id - 1))")
    done
}

# Remember the set for runs with nothing to probe: cmd_down removes the
# containers, and without this record the next `up` would fall back to "every
# host is a controller" and silently promote a broker-only mirror.
save_controllers() {
    local out="" c
    for c in "${CONTROLLERS[@]}"; do out="${out}${out:+,}$c"; done
    printf '%s\n' "$out" > "$CONTROLLERS_FILE"
    chmod 600 "$CONTROLLERS_FILE"
}

# Resolve CONTROLLERS when KAFKA_CONTROLLER_IDS is unset: reuse the live
# cluster's controller set, so a broker-only mirror node stays broker-only
# across restarts instead of silently becoming a voter. Source order is the
# running cluster -> the recorded set -> every host (fresh cluster only).
resolve_controllers() {
    if [ "$CONTROLLERS_MODE" = "explicit" ]; then return 0; fi
    if [ "${#CONTROLLERS[@]}" -gt 0 ]; then return 0; fi
    local live saved chk i
    live="$(running_quorum_voters)"
    if [ -n "$live" ]; then
        parse_running_voters "$live"
        log "controller set probed from running cluster: ${CONTROLLERS[*]}"
    elif [ -s "$CONTROLLERS_FILE" ]; then
        saved="$(tr -d '[:space:]' < "$CONTROLLERS_FILE")"
        IFS=',' read -ra CONTROLLERS <<< "$saved"
        log "controller set read from ${CONTROLLERS_FILE##*/}: ${CONTROLLERS[*]}"
    else
        # Nothing to probe, nothing recorded: restarting now would make every
        # host a controller. Refuse when the hosts already hold cluster data
        # (a cluster predating this probe), otherwise treat it as a fresh one.
        for i in "${!HOSTS[@]}"; do
            chk="$(remote "$i" "if [ -f ${KAFKA_DATA_DIR}/meta.properties ]; then printf HASDATA; else printf NODATA; fi" 2>/dev/null || true)"
            case "$chk" in
                HASDATA)
                    die "no running broker and no ${CONTROLLERS_FILE}, but ${HOSTS[$i]} already has ${KAFKA_DATA_DIR}/meta.properties — restarting would turn every host into a controller. Set KAFKA_CONTROLLER_IDS to the existing 0-based controller set (e.g. KAFKA_CONTROLLER_IDS=0,1) and re-run." ;;
                NODATA) ;;
                *) log "WARN: could not check ${KAFKA_DATA_DIR} on ${HOSTS[$i]} (unreachable)" ;;
            esac
        done
        for (( i=0; i<N; i++ )); do CONTROLLERS+=("$i"); done
        log "no running broker found — defaulting all ${N} host(s) to controllers"
    fi
    validate_controllers
}

# Stable form of a voters string: "id@host:port" entries sorted by node id,
# so the comparison ignores only the entry order (an explicit
# KAFKA_CONTROLLER_IDS="1,0" is the same quorum) and still catches a changed
# advertised address.
norm_voters() {
    printf '%s' "$1" | tr ',' '\n' | sed -n '/^[0-9][0-9]*@/p' | sort -t@ -k1,1n | tr '\n' ','
}

# Approve the voter set about to be written, then record it. Rewriting
# quorum.voters on a running cluster splits the controller set unless every
# broker moves in one coordinated restart, so an explicit set that disagrees
# with the live one needs ALLOW_QUORUM_CHANGE=1.
assert_quorum_change_allowed() { # $1 = voters string about to be written
    if [ "$CONTROLLERS_MODE" = "explicit" ]; then
        local live live_norm want_norm
        live="$(running_quorum_voters)"
        if [ -n "$live" ]; then
            live_norm="$(norm_voters "$live")"
            want_norm="$(norm_voters "$1")"
            if [ "$live_norm" != "$want_norm" ]; then
                if [ "${ALLOW_QUORUM_CHANGE:-0}" != "1" ]; then
                    die "KAFKA_CONTROLLER_IDS=${KAFKA_CONTROLLER_IDS} yields voters '$1' but the running cluster has '$live' — restarting would rewrite the controller set (node ids or advertised addresses). Plan the change first, then re-run with ALLOW_QUORUM_CHANGE=1 (helper/prod/prod.md)."
                fi
                log "quorum change requested: ${live} -> $1 (ALLOW_QUORUM_CHANGE=1)"
            fi
        fi
    fi
    save_controllers
}

# Rolling upgrade order, one broker index per line (default reverse index).
# Override with UPGRADE_ORDER, e.g. UPGRADE_ORDER="0".
upgrade_order() {
    local o i
    if [ -n "${UPGRADE_ORDER:-}" ]; then
        # shellcheck disable=SC2086
        for o in ${UPGRADE_ORDER//,/ }; do
            case "$o" in
                ''|*[!0-9]*)
                    echo "upgrade_order: bad entry '${o}' (want CSV of broker indices 0..$((N-1)))" >&2
                    return 1 ;;
            esac
            if [ "$o" -ge "$N" ]; then
                echo "upgrade_order: index ${o} out of range (0..$((N-1)))" >&2
                return 1
            fi
            printf '%s\n' "$o"
        done
        return 0
    fi
    for (( i=N-1; i>=0; i-- )); do printf '%s\n' "$i"; done
}

# Phase 1 of a zero-downtime upgrade: fetch the image on all brokers BEFORE
# anything restarts (parallel pulls; any failure aborts while all serve).
pull_all() {
    local i pids="" rc=0 p
    for i in "${!HOSTS[@]}"; do
        remote "$i" "docker pull ${KAFKA_IMAGE} >/dev/null" &
        pids="$pids $!"
    done
    for p in $pids; do wait "$p" || rc=1; done
    [ "$rc" -eq 0 ] || die "image pull failed — aborting before any restart"
    log "images pulled on all brokers"
}

start_broker() { # $1=index $2=cluster-id $3=voters — (re)start ONE broker
    local i="$1" cid="$2" voters="$3" adv roles listeners ctrl_env
    adv="${ADVS[$i]}"
    # controller.listener.names must be non-empty in KRaft even for a
    # broker-only node: it names the controller connection, it need not bind it.
    # Broker-only mirror nodes therefore bind only the PLAINTEXT listener.
    ctrl_env="-e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER"
    if is_controller "$i"; then
        roles="broker,controller"
        listeners="PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093"
    else
        roles="broker"
        listeners="PLAINTEXT://0.0.0.0:9092"
    fi
    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
    fi
    log "starting broker $((i + 1))/${N} on ${HOSTS[$i]} (advertised ${adv}:9092, roles=${roles})"
    remote "$i" "docker rm -f ${KAFKA_CONTAINER} >/dev/null 2>&1 || true"
    # cp-kafka runs as appuser (1000); host dir must be writable or preflight fails.
    remote "$i" "mkdir -p ${KAFKA_DATA_DIR} && chown -R 1000:1000 ${KAFKA_DATA_DIR} && chmod 755 ${KAFKA_DATA_DIR}"
    # shellcheck disable=SC2086
    remote "$i" "docker run -d --name ${KAFKA_CONTAINER} --network host --restart unless-stopped" \
        "-v ${KAFKA_DATA_DIR}:/var/lib/kafka/data" \
        "-e CLUSTER_ID=\"$cid\"" \
        "-e KAFKA_NODE_ID=$((i + 1))" \
        "-e KAFKA_PROCESS_ROLES=${roles}" \
        "-e KAFKA_CONTROLLER_QUORUM_VOTERS=\"$voters\"" \
        $ctrl_env \
        "-e KAFKA_LISTENERS=\"${listeners}\"" \
        "-e KAFKA_ADVERTISED_LISTENERS=\"PLAINTEXT://${adv}:9092\"" \
        "-e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=\"CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT\"" \
        "-e KAFKA_INTER_BROKER_LISTENER_NAME=PLAINTEXT" \
        "-e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=2" \
        "-e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=2" \
        "-e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1" \
        "-e KAFKA_MESSAGE_MAX_BYTES=${KAFKA_MAX_MESSAGE_BYTES}" \
        "-e KAFKA_REPLICA_FETCH_MAX_BYTES=${KAFKA_MAX_MESSAGE_BYTES}" \
        "-e KAFKA_REPLICA_SOCKET_TIMEOUT_MS=${KAFKA_REPLICA_SOCKET_TIMEOUT_MS:-180000}" \
        "-e KAFKA_SOCKET_SEND_BUFFER_BYTES=${KAFKA_SOCKET_SEND_BUFFER_BYTES:-8388608}" \
        "-e KAFKA_SOCKET_RECEIVE_BUFFER_BYTES=${KAFKA_SOCKET_RECEIVE_BUFFER_BYTES:-8388608}" \
        "-e KAFKA_REPLICA_SOCKET_SEND_BUFFER_BYTES=${KAFKA_REPLICA_SOCKET_SEND_BUFFER_BYTES:-8388608}" \
        "-e KAFKA_REPLICA_SOCKET_RECEIVE_BUFFER_BYTES=${KAFKA_REPLICA_SOCKET_RECEIVE_BUFFER_BYTES:-8388608}" \
        "-e KAFKA_AUTO_CREATE_TOPICS_ENABLE=false" \
        "$KAFKA_IMAGE >/dev/null" \
        || die "broker start failed on ${HOSTS[$i]}"
}

wait_broker() { # $1=index — reachable AND fully caught up (no URP) before the peer restarts
    local i="$1" urp
    for _ in $(seq 1 60); do
        if remote "$i" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list >/dev/null 2>&1"; then
            urp="$(remote "$i" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --describe --under-replicated-partitions 2>/dev/null" || true)"
            if [ -z "$urp" ]; then
                log "${HOSTS[$i]}: broker rejoined, replication OK"
                return 0
            fi
        fi
        sleep 5
    done
    return 1
}

cmd_up() {
    local cid voters
    resolve_controllers
    cid="$(cluster_id)"
    voters="$(quorum_voters)"
    assert_quorum_change_allowed "$voters"
    log "cluster ${cid} voters ${voters}"
    pull_all
    # Rolling restart, one broker at a time: with RF>=2/minISR=1 the survivor
    # keeps the data plane up while the restarted broker must fully rejoin
    # before its peer is touched.
    # NOTE: with 3 controller voters one broker restart keeps the majority, so
    # metadata writes continue (a 2-voter quorum would stall during each restart).
    local order i
    order="$(upgrade_order)" || die "bad UPGRADE_ORDER — aborting before any restart"
    # shellcheck disable=SC2086
    for i in $order; do
        start_broker "$i" "$cid" "$voters"
        wait_broker "$i" \
            || die "broker on ${HOSTS[$i]} did not rejoin — aborting, peer still serves"
    done
    cmd_topics
    log "bootstrap: $(cmd_bootstrap)"
}

cmd_add() { # $1=index — start ONE new broker on a live cluster (no peer restarts)
    local idx="${1:-}"
    case "$idx" in
        ''|*[!0-9]*) die "usage: $0 add <index> (0..$((N-1)))" ;;
    esac
    [ "$idx" -lt "$N" ] || die "add: index ${idx} out of range (0..$((N-1)))"
    local cid voters
    resolve_controllers
    cid="$(cluster_id)"
    voters="$(quorum_voters)"
    assert_quorum_change_allowed "$voters"
    log "cluster ${cid} voters ${voters}"
    log "adding broker $((idx + 1))/${N} on ${HOSTS[$idx]}"
    remote "$idx" "docker pull ${KAFKA_IMAGE} >/dev/null"
    start_broker "$idx" "$cid" "$voters"
    wait_broker "$idx" \
        || die "broker on ${HOSTS[$idx]} did not join — existing brokers untouched"
    cmd_topics
    log "bootstrap: $(cmd_bootstrap)"
}

# kafka-topics --alter refuses --replication-factor in this Kafka build, so RF
# growth goes through an explicit partition reassignment onto brokers
# 1..KAFKA_REPLICATION_FACTOR (existing replicas are kept; the new broker is
# added). All topics go in ONE plan — Kafka rejects a second --execute while
# another reassignment is active unless --additional is set. stdin carries the
# plan into the broker container.
raise_replication_many() { # $1=admin host-index; rest=topics
    local h="$1"; shift
    [ "$#" -gt 0 ] || return 0
    local reps="" t pc plan p k first=1 extra=""
    for (( k=1; k<=KAFKA_REPLICATION_FACTOR; k++ )); do
        reps="${reps}${reps:+,}$k"
    done
    plan="{\"version\":1,\"partitions\":["
    for t in "$@"; do
        pc="$(remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --describe --topic $t 2>/dev/null | sed -n 's/.*PartitionCount: \\([0-9]*\\).*/\\1/p' | head -1")"
        [ -n "$pc" ] || pc=1
        for (( p=0; p<pc; p++ )); do
            [ "$first" -eq 0 ] && plan+=","
            first=0
            plan+="{\"topic\":\"$t\",\"partition\":$p,\"replicas\":[$reps]}"
        done
    done
    plan+="]}"
    if remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-reassign-partitions --bootstrap-server localhost:9092 --list 2>/dev/null" | grep -q 'replicas:'; then
        extra="--additional"
    fi
    log "reassigning $# topic(s) to replicas [${reps}]${extra:+ ($extra)}"
    $(ssh_transport) "${SSH_USER}@${HOSTS[$h]}" \
        "docker exec -i ${KAFKA_CONTAINER} bash -c 'cat > /tmp/reassign.json && kafka-reassign-partitions --bootstrap-server localhost:9092 --execute ${extra} --reassignment-json-file /tmp/reassign.json'" \
        <<< "$plan" || die "partition reassignment failed"
}

wait_reachable() { # $1=index — broker answers, regardless of replica catch-up
    local i="$1"
    for _ in $(seq 1 60); do
        if remote "$i" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list >/dev/null 2>&1"; then
            log "${HOSTS[$i]}: broker reachable"
            return 0
        fi
        sleep 5
    done
    return 1
}

cmd_restart() { # $1=index — recreate ONE broker in place (no topic changes)
    local idx="${1:-}"
    case "$idx" in
        ''|*[!0-9]*) die "usage: $0 restart <index> (0..$((N-1)))" ;;
    esac
    [ "$idx" -lt "$N" ] || die "restart: index ${idx} out of range (0..$((N-1)))"
    local cid voters
    resolve_controllers
    cid="$(cluster_id)"
    voters="$(quorum_voters)"
    assert_quorum_change_allowed "$voters"
    remote "$idx" "docker pull ${KAFKA_IMAGE} >/dev/null"
    start_broker "$idx" "$cid" "$voters"
    wait_reachable "$idx" || die "broker on ${HOSTS[$idx]} did not come back"
    log "broker $((idx + 1))/${N} restarted"
}

cmd_topics() {
    # Run topic admin against the first reachable broker.
    local h
    h="$(first_reachable_broker)" || die "no reachable broker (run: $0 up)"
    log "admin via ${HOSTS[$h]}"
    local existing t cur_rf
    local -a raise=()
    existing="$(remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list" 2>/dev/null || true)"
    for t in "${TOPICS[@]}"; do
        if printf '%s\n' "$existing" | grep -qx "$t"; then
            log "topic ${t} exists — enforcing configs"
            # NOTE: kafka-topics --alter --config was removed in Kafka 7.x;
            # topic configs go through kafka-configs.
            remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-configs --bootstrap-server localhost:9092 --alter --entity-type topics --entity-name $t --add-config max.message.bytes=${KAFKA_MAX_MESSAGE_BYTES},min.insync.replicas=1,retention.ms=${KAFKA_RETENTION_MS} >/dev/null" \
                || die "alter failed for ${t}"
            cur_rf="$(remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --describe --topic $t 2>/dev/null" | sed -n 's/.*ReplicationFactor: \([0-9]*\).*/\1/p' | head -1)"
            if [ -n "$cur_rf" ] && [ "$cur_rf" -lt "$KAFKA_REPLICATION_FACTOR" ]; then
                log "topic ${t} RF ${cur_rf} < ${KAFKA_REPLICATION_FACTOR} — queued for reassignment"
                raise+=("$t")
            fi
        else
            log "creating topic ${t} (partitions=${KAFKA_PARTITIONS} RF=${KAFKA_REPLICATION_FACTOR})"
            remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --create --topic $t" \
                "--partitions ${KAFKA_PARTITIONS} --replication-factor ${KAFKA_REPLICATION_FACTOR}" \
                "--config max.message.bytes=${KAFKA_MAX_MESSAGE_BYTES}" \
                "--config min.insync.replicas=1" \
                "--config retention.ms=${KAFKA_RETENTION_MS} >/dev/null" \
                || die "create failed for ${t}"
        fi
    done
    if [ "${#raise[@]}" -gt 0 ]; then
        raise_replication_many "$h" "${raise[@]}"
    fi
    remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --describe" 2>/dev/null \
        | grep -E '^(Topic|.*Leader)' || true
}

first_reachable_broker() { # prints the first host index whose broker answers
    local i
    for i in "${!HOSTS[@]}"; do
        if remote "$i" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list >/dev/null 2>&1"; then
            printf '%s' "$i"
            return 0
        fi
    done
    return 1
}

cmd_check() { # read-only broker + controller-quorum probe for reset preflights
    # kafka-topics --list is answered from a broker's cached metadata, so one
    # surviving broker can answer while the controller quorum cannot commit.
    # purge deletes + recreates topics through the controller, so require an
    # elected quorum leader and a majority of the listed voters reachable on
    # their controller listeners (the advertised address:9093 endpoint).
    local h status leader ids=() id idx need alive=0
    h="$(first_reachable_broker)" || die "no reachable broker (run: $0 up)"
    log "broker reachable via ${HOSTS[$h]}"
    status="$(remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-metadata-quorum --bootstrap-server localhost:9092 describe --status 2>/dev/null")" \
        || die "controller quorum unavailable: cannot describe metadata quorum via ${HOSTS[$h]}"
    leader="$(printf '%s\n' "$status" | sed -n 's/^LeaderId:[[:space:]]*\(-\{0,1\}[0-9][0-9]*\).*/\1/p' | head -n 1)"
    if [ -z "$leader" ] || [ "$leader" -lt 1 ]; then
        die "controller quorum unavailable: no elected leader in metadata-quorum status"
    fi
    mapfile -t ids < <(status_voter_ids "$status")
    [ "${#ids[@]}" -gt 0 ] \
        || die "controller quorum unavailable: no voters in metadata-quorum status"
    local leader_is_voter=false
    for id in "${ids[@]}"; do
        if [ "$id" = "$leader" ]; then leader_is_voter=true; fi
        if [ "$id" -lt 1 ] || [ "$id" -gt "$N" ]; then
            die "metadata-quorum voter id ${id} outside 1..${N} — KAFKA_HOSTS reordered? Set KAFKA_CONTROLLER_IDS explicitly."
        fi
    done
    [ "$leader_is_voter" = true ] \
        || die "controller quorum unavailable: leader ${leader} is not a current voter"
    need=$(( ${#ids[@]} / 2 + 1 ))
    for id in "${ids[@]}"; do
        idx=$((id - 1))
        if remote "$h" "timeout 2 bash -c '</dev/tcp/${ADVS[$idx]}/9093' >/dev/null 2>&1"; then
            alive=$((alive + 1))
        fi
    done
    [ "$alive" -ge "$need" ] \
        || die "controller quorum unavailable: only ${alive}/${#ids[@]} voter controller(s) reachable (need majority ${need})"
    log "controller quorum healthy (leader ${leader}, ${alive}/${#ids[@]} voters reachable)"
}

# Voter node ids from `kafka-metadata-quorum describe --status` output:
# `CurrentVoters: [1,2,3]` (Kafka 3.7) or the JSON object form (Kafka 4.x),
# possibly wrapped over several lines. Prints one numeric id per line.
status_voter_ids() {
    local block
    block="$(printf '%s\n' "$1" | awk '
        /^CurrentVoters:/ {
            s = $0
            sub(/^CurrentVoters:[[:space:]]*/, "", s)
            t = s
            depth = gsub(/\[/, "[", t) - gsub(/\]/, "]", t)
            while (depth > 0 && getline > 0) {
                s = s " " $0
                t = $0
                depth += gsub(/\[/, "[", t) - gsub(/\]/, "]", t)
            }
            print s
            exit
        }')"
    [ -n "$block" ] || return 0
    case "$block" in
        *'"id"'*)
            printf '%s\n' "$block" \
                | grep -o '"id"[[:space:]]*:[[:space:]]*[0-9][0-9]*' \
                | grep -o '[0-9][0-9]*$' || true
            ;;
        *)
            printf '%s\n' "$block" \
                | sed 's/.*\[//; s/\].*//; s/[[:space:]]//g' \
                | tr ',' '\n' | grep -E '^[0-9]+$' || true
            ;;
    esac
}

cmd_purge() { # delete + recreate the chain topics (drops ALL retained data)
    local h
    h="$(first_reachable_broker)" || die "no reachable broker (run: $0 up)"
    log "purging ${#TOPICS[@]} topic(s) via ${HOSTS[$h]} — ALL retained data dropped:"
    local t
    for t in "${TOPICS[@]}"; do
        if remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list 2>/dev/null | grep -qx '${t}'"; then
            remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --delete --topic ${t} >/dev/null" \
                || die "delete failed for ${t}"
            log "deleted ${t}"
        else
            log "topic ${t} absent — nothing to delete"
        fi
    done
    # deletion is asynchronous; wait until the topics are gone before recreating.
    for t in "${TOPICS[@]}"; do
        for _ in $(seq 1 30); do
            remote "$h" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list 2>/dev/null | grep -qx '${t}'" || break
            sleep 2
        done
    done
    cmd_topics
}

cmd_status() {
    local rc=0 i
    for i in "${!HOSTS[@]}"; do
        echo "--- ${HOSTS[$i]} (${ADVS[$i]}:9092) ---"
        remote "$i" "docker inspect -f '{{.Name}} {{.State.Status}} (restart={{.HostConfig.RestartPolicy.Name}})' ${KAFKA_CONTAINER} 2>/dev/null" \
            || { echo "  broker container missing"; rc=1; continue; }
        remote "$i" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --list 2>/dev/null | sort | tr '\n' ' '; echo" \
            || { echo "  broker unreachable"; rc=1; continue; }
        local urp
        urp="$(remote "$i" "docker exec ${KAFKA_CONTAINER} kafka-topics --bootstrap-server localhost:9092 --describe --under-replicated-partitions 2>/dev/null" || true)"
        if [ -n "$urp" ]; then echo "  UNDER-REPLICATED:"; echo "$urp"; rc=1; else echo "  replication OK (no URP)"; fi
    done
    return "$rc"
}

cmd_bootstrap() {
    local out="" i
    for i in "${!ADVS[@]}"; do
        out="${out}${out:+,}${ADVS[$i]}:9092"
    done
    printf '%s' "$out"
}

cmd_down() { # [--wipe]
    local wipe=false i
    [ "${1:-}" = "--wipe" ] && wipe=true
    for i in "${!HOSTS[@]}"; do
        log "stopping broker on ${HOSTS[$i]}"
        remote "$i" "docker rm -f ${KAFKA_CONTAINER} >/dev/null 2>&1 || true"
        if [ "$wipe" = true ]; then
            log "wiping ${KAFKA_DATA_DIR} on ${HOSTS[$i]}"
            remote "$i" "rm -rf ${KAFKA_DATA_DIR}/[^l]* ${KAFKA_DATA_DIR}/meta.properties 2>/dev/null || true"
        fi
    done
}

# Everything above the "set -euo pipefail" line is the header; keep usage in
# step with it automatically so a grown comment cannot truncate the help.
usage() { sed -n '2,/^set -euo pipefail/p' "$0" | sed '$d;s/^# \{0,1\}//'; }

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    add) shift; cmd_add "$@" ;;
    restart) shift; cmd_restart "$@" ;;
    topics) shift; cmd_topics "$@" ;;
    purge) shift; cmd_purge "$@" ;;
    check) shift; cmd_check "$@" ;;
    status) shift; cmd_status "$@" ;;
    bootstrap) shift; cmd_bootstrap "$@" ;;
    down) shift; cmd_down "$@" ;;
    *) usage; exit 1 ;;
esac
