#!/usr/bin/env bash
# Local-process 5-node production-parameter L0 mesh drill.
#
# This is the reproducible harness behind plan/verification/2026-12-16-production-mesh.
# It runs the same layer0-server executable jar on five independent processes
# with production Layer0Params (SERVER_NET=Mainnet, 12s slots, 8-slot epochs),
# separate PostgreSQL databases, the committed fulltest validator keys, and the
# full HTTP/gossip mesh. It records every command, node log, API response,
# head/finalized hash, and database assertion under RUN_DIR.
#
# It does not replace helper/fulltest/*.sh on a Docker-capable host. It is the
# retained local-process evidence for the production-parameter restart,
# 2/5-partition, rejoin, convergence, and fresh-replay checks.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${HERE}/../../.." && pwd)"
JAR="${L0_EXEC_JAR:-$(ls -t "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar | head -1)}"
[ -f "${JAR}" ] || { echo "executable jar not found: ${JAR}" >&2; exit 1; }

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
RUN_DIR="${RUN_DIR:-${HERE}/run-${STAMP}}"
NODE_LOGS="${RUN_DIR}/node-logs"
API_DIR="${RUN_DIR}/api"
DB_DIR="${RUN_DIR}/db"
RUNTIME="${RUN_DIR}/runtime"
mkdir -p "${NODE_LOGS}" "${API_DIR}" "${DB_DIR}" "${RUNTIME}"
CMD_LOG="${RUN_DIR}/commands.log"
exec > >(tee -a "${CMD_LOG}") 2>&1

say() { echo "[$(date -u +%Y-%m-%dT%H:%M:%SZ)] $*"; }

# PostgreSQL JDBC driver is bundled in the executable jar; extract it once.
PG_JAR="${RUNTIME}/postgresql-jdbc.jar"
unzip -p "${JAR}" 'BOOT-INF/lib/postgresql-*.jar' > "${PG_JAR}"
db_admin() { java -cp "${PG_JAR}" "${HERE}/DbAdmin.java" "$@"; }

# The committed test identities used by helper/fulltest/docker-compose.l0-test.yml.
# shellcheck disable=SC1091
. "${ROOT}/helper/fulltest/validators.env"
export L0_GENESIS_VALIDATORS

PORTS=(28081 28082 28083 28084 28085)
GOSSIP_PORTS=(29093 29094 29095 29096 29097)
DBS=(l0_verify_20261216_1 l0_verify_20261216_2 l0_verify_20261216_3 l0_verify_20261216_4 l0_verify_20261216_5)
declare -a PIDS=("" "" "" "" "")
declare -a CONSOLE_FILES=("" "" "" "" "")

kill_pid() {
    local pid="$1"
    [ -n "${pid}" ] || return 0
    if kill -0 "${pid}" 2>/dev/null; then
        kill -9 "${pid}" 2>/dev/null || true
    fi
    for _ in $(seq 1 50); do
        kill -0 "${pid}" 2>/dev/null || return 0
        sleep 0.2
    done
    return 0
}

cleanup() {
    local rc=$?
    for i in 0 1 2 3 4; do
        if [ -n "${PIDS[$i]}" ]; then
            kill_pid "${PIDS[$i]}" || true
        fi
    done
    exit "${rc}"
}
trap cleanup EXIT

archive_node_logs() {
    local phase="$1"
    for i in 0 1 2 3 4; do
        local src="${RUNTIME}/node-$i/logs"
        local dst="${NODE_LOGS}/node-$i"
        mkdir -p "${dst}"
        if [ -d "${src}" ]; then
            for f in "${src}"/*; do
                [ -f "$f" ] || continue
                local target="${dst}/${phase}-$(basename "$f")"
                [ "$f" = "$target" ] || cp "$f" "$target"
            done
        fi
        if [ -n "${CONSOLE_FILES[$i]:-}" ] && [ -f "${CONSOLE_FILES[$i]}" ]; then
            local ctarget="${dst}/${phase}-console.log"
            [ "${CONSOLE_FILES[$i]}" = "${ctarget}" ] || cp "${CONSOLE_FILES[$i]}" "${ctarget}"
            CONSOLE_FILES[$i]=""
        fi
    done
}

start_node() {
    local i="$1" phase="$2" group="${3:-0 1 2 3 4}"
    local port="${PORTS[$i]}"
    local db="${DBS[$i]}"
    local work="${RUNTIME}/node-$i"
    mkdir -p "${work}"
    # shellcheck disable=SC1090
    . "${ROOT}/helper/fulltest/validator-${i}.env"
    local req="" peers="" gossip_peers="" j
    for j in ${group}; do
        if [ "$j" != "$i" ]; then
            req="${req}${req:+,}http://127.0.0.1:${PORTS[$j]}"
        fi
        peers="${peers}${peers:+,}http://127.0.0.1:${PORTS[$j]}"
        gossip_peers="${gossip_peers}${gossip_peers:+,}127.0.0.1:${GOSSIP_PORTS[$j]}"
    done
    mkdir -p "${NODE_LOGS}/node-${i}"
    local console="${NODE_LOGS}/node-${i}/${phase}-console.log"
    CONSOLE_FILES[$i]="${console}"
    say "starting node-$((i+1)) port=${port} db=${db} gossip=${GOSSIP_PORTS[$i]} phase=${phase}"
    (
        cd "${work}"
        export POS_VALIDATOR_KEY
        export L0_GENESIS_VALIDATORS
        # Keep the first election warmup beacon deterministic (one confirmed
        # bootstrap beacon before free election) so concurrent first slots
        # cannot seed a same-height sibling fork; production Layer0Params and
        # all consensus rules are unchanged.
        exec java -Xmx1g -Dpos.warmupSlots=1 -jar "${JAR}" \
            --server.port="${port}" \
            --server.address=127.0.0.1 \
            --server.net=Mainnet \
            --server.requester="${req}" \
            --server.createtable=true \
            --server.runKafkaStream=false \
            --db.hostname=localhost \
            --db.port=5432 \
            --db.dbName="${db}" \
            --db.username=root \
            --db.password=test1234 \
            --service.schedule.chainlength=true \
            --service.schedule.blockbatch=true \
            --service.schedule.microbatch=true \
            --service.schedule.initsync=true \
            --service.schedule.syncrate=2000 \
            --service.schedule.upchainrate=1000 \
            --service.schedule.blockbatchrate=1000 \
            --gossip.port="${GOSSIP_PORTS[$i]}" \
            --gossip.peers="${gossip_peers}" \
            --peer.udpPort="$((39307 + i * 2))" \
            --peer.tcpPort="$((39308 + i * 2))" \
            --pos.dutyEnabled=true \
            --pos.gossipPeers="${peers}"
    ) > "${console}" 2>&1 &
    PIDS[$i]=$!
}

stop_node_hard() {
    local i="$1"
    say "killing node-$((i+1)) (pid ${PIDS[$i]})"
    kill_pid "${PIDS[$i]}"
    PIDS[$i]=""
}

stop_all_nodes_now() {
    local i pid
    for i in 0 1 2 3 4; do
        pid="${PIDS[$i]}"
        if [ -n "${pid}" ]; then
            kill -9 "${pid}" 2>/dev/null || true
        fi
    done
    sleep 2
    for i in 0 1 2 3 4; do
        PIDS[$i]=""
    done
}

wait_single_chainlength() {
    local port="$1" min="$2" timeout_s="$3"
    local deadline=$((SECONDS + timeout_s))
    while [ "${SECONDS}" -lt "${deadline}" ]; do
        local cl
        cl="$(finality_tuple "${port}" 2>/dev/null | awk '{print $1}')"
        if [ "${cl:-0}" -ge "${min}" ] 2>/dev/null; then
            return 0
        fi
        sleep 1
    done
    say "ERROR timeout waiting for node on port ${port} to reach chainlength >= ${min}"
    return 1
}

finality_raw() {
    local port="$1"
    curl -sf --max-time 5 -X POST -H 'Content-Type: application/json' -d '{}' \
        "http://127.0.0.1:${port}/getOptimisticFinality"
}

finality_tuple() {
    local port="$1"
    finality_raw "${port}" | python3 -c '
import json,sys
d=json.load(sys.stdin)
print(d.get("chainLength","-1"), d.get("finalizedEpoch","-1"),
      d.get("justifiedEpoch","-1"), d.get("finalizedBlockHash",""),
      d.get("justifiedBlockHash",""), d.get("headBlockHash",""))
'
}

wait_up() {
    local i port
    local indices=("$@")
    if [ "${#indices[@]}" -eq 0 ]; then
        indices=(0 1 2 3 4)
    fi
    for i in "${indices[@]}"; do
        port="${PORTS[$i]}"
        local ok=0
        for _ in $(seq 1 120); do
            if finality_raw "${port}" >/dev/null 2>&1; then ok=1; break; fi
            sleep 2
        done
        if [ "${ok}" != 1 ]; then
            say "ERROR node-$((i+1)) API not ready"
            tail -80 "${NODE_LOGS}/node-${i}/$(ls -t "${NODE_LOGS}/node-${i}" | head -1)" 2>/dev/null || true
            exit 1
        fi
        say "node-$((i+1)) API ready"
    done
}

wait_finalized_epoch() {
    local min="$1" timeout_s="${2:-1200}"
    local deadline=$((SECONDS + timeout_s)) next_log=0
    while [ "${SECONDS}" -lt "${deadline}" ]; do
        local ok=1 detail=""
        for i in 0 1 2 3 4; do
            local tuple cl ep
            tuple="$(finality_tuple "${PORTS[$i]}" 2>/dev/null || true)"
            cl="$(echo "${tuple}" | awk '{print $1}')"
            ep="$(echo "${tuple}" | awk '{print $2}')"
            detail="${detail} n$((i+1))=cl${cl:-?}/ep${ep:-?}"
            if ! [ "${ep:-0}" -ge "${min}" ] 2>/dev/null; then ok=0; fi
        done
        if [ "${ok}" = 1 ]; then
            say "all 5 nodes reached finalized epoch >= ${min}:${detail}"
            return 0
        fi
        if [ "${SECONDS}" -ge "${next_log}" ]; then
            say "waiting for finalized epoch >= ${min}:${detail}"
            next_log=$((SECONDS + 60))
        fi
        sleep 5
    done
    say "ERROR timeout waiting for finalized epoch >= ${min}"
    return 1
}

wait_chainlength_live() {
    local min="$1" timeout_s="$2"
    shift 2
    local ports=("$@")
    local deadline=$((SECONDS + timeout_s))
    while [ "${SECONDS}" -lt "${deadline}" ]; do
        local ok=1 detail=""
        for port in "${ports[@]}"; do
            local cl
            cl="$(finality_tuple "${port}" 2>/dev/null | awk '{print $1}')"
            detail="${detail} :${port}=cl${cl:-?}"
            if ! [ "${cl:-0}" -ge "${min}" ] 2>/dev/null; then ok=0; fi
        done
        if [ "${ok}" = 1 ]; then
            say "live nodes advanced to chainlength >= ${min}:${detail}"
            return 0
        fi
        sleep 5
    done
    say "ERROR timeout waiting for live chainlength >= ${min}"
    return 1
}

wait_converge_finalized() {
    local min_epoch="$1" timeout_s="${2:-1200}"
    local deadline=$((SECONDS + timeout_s)) next_log=0
    while [ "${SECONDS}" -lt "${deadline}" ]; do
        local ok=1 hash="" headhash="" detail=""
        for i in 0 1 2 3 4; do
            local tuple ep fin head
            tuple="$(finality_tuple "${PORTS[$i]}" 2>/dev/null || true)"
            ep="$(echo "${tuple}" | awk '{print $2}')"
            fin="$(echo "${tuple}" | awk '{print $4}')"
            head="$(echo "${tuple}" | awk '{print $6}')"
            detail="${detail} n$((i+1))=ep${ep:-?}/${fin:0:12}/${head:0:8}"
            if [ -z "${fin}" ] || [ -z "${head}" ] || ! [ "${ep:-0}" -ge "${min_epoch}" ] 2>/dev/null; then
                ok=0; continue
            fi
            if [ -z "${hash}" ]; then hash="${fin}"; elif [ "${hash}" != "${fin}" ]; then ok=0; fi
            if [ -z "${headhash}" ]; then headhash="${head}"; elif [ "${headhash}" != "${head}" ]; then ok=0; fi
        done
        if [ "${ok}" = 1 ]; then
            say "all 5 nodes converged at finalized epoch >= ${min_epoch}, finalized=${hash}, head=${headhash}:${detail}"
            return 0
        fi
        if [ "${SECONDS}" -ge "${next_log}" ]; then
            say "waiting for convergence:${detail}"
            next_log=$((SECONDS + 60))
        fi
        sleep 5
    done
    say "ERROR timeout waiting for convergence at epoch >= ${min_epoch}"
    return 1
}

snapshot() {
    local name="$1"
    local dir="${API_DIR}/${name}"
    mkdir -p "${dir}"
    say "snapshot ${name}"
    # Capture all five API responses concurrently so the snapshot is a single
    # point in time even while the chain is advancing.
    local snap_pids=()
    for i in 0 1 2 3 4; do
        (
            local port="${PORTS[$i]}"
            if finality_raw "${port}" > "${dir}/node-$((i+1)).json" 2>/dev/null; then
                :
            else
                rm -f "${dir}/node-$((i+1)).json"
            fi
        ) &
        snap_pids+=("$!")
    done
    local sp
    for sp in "${snap_pids[@]}"; do
        wait "${sp}" || true
    done
    for i in 0 1 2 3 4; do
        if [ -f "${dir}/node-$((i+1)).json" ]; then
            db_admin query "${DBS[$i]}" \
                "SELECT count(*) AS deposits, count(*) FILTER (WHERE slashed) AS slashed, coalesce(sum(amount),0) AS total_bond FROM stake_deposits" \
                > "${DB_DIR}/${name}-node-$((i+1)).tsv" 2>&1 || true
        fi
    done
    python3 - "${dir}" "${DB_DIR}" "${name}" "${RUN_DIR}/hashes-${name}.txt" <<'PY'
import json, os, sys, glob
api_dir, db_dir, name, out = sys.argv[1:5]
rows = []
for i in range(1, 6):
    p = os.path.join(api_dir, f"node-{i}.json")
    d = {}
    if os.path.exists(p):
        with open(p) as f:
            d = json.load(f)
    dbp = os.path.join(db_dir, f"{name}-node-{i}.tsv")
    db = ""
    if os.path.exists(dbp):
        db = open(dbp).read().strip().replace("\n", " | ")
    rows.append({"node": i, **d, "db": db})
result = {"snapshot": name, "nodes": rows}
run_dir = os.path.dirname(os.path.dirname(api_dir))
with open(os.path.join(run_dir, f"snapshot-{name}.json"), "w") as f:
    json.dump(result, f, indent=2, sort_keys=True)
with open(out, "w") as f:
    for r in rows:
        f.write(
            f"node={r['node']} chainLength={r.get('chainLength')} "
            f"justifiedEpoch={r.get('justifiedEpoch')} finalizedEpoch={r.get('finalizedEpoch')} "
            f"headBlockHash={r.get('headBlockHash')} justifiedBlockHash={r.get('justifiedBlockHash')} "
            f"finalizedBlockHash={r.get('finalizedBlockHash')} db={r.get('db')}\n"
        )
PY
}

trap cleanup EXIT

say "jar=${JAR}"
say "sha256=$(sha256sum "${JAR}" | awk '{print $1}')"
say "run_dir=${RUN_DIR}"
say "docker socket check: $( [ -S /var/run/docker.sock ] && echo present || echo absent )"

# Reset all five databases.
say "resetting PostgreSQL databases ${DBS[*]}"
db_admin reset "${DBS[@]}"

# Stage 1: start the 5-node production-parameter mesh and reach finality.
say "=== stage 1: fresh 5-node mesh ==="
# Startup barrier for the local fresh-genesis mesh: with -Dpos.warmupSlots=1
# only the first-election validator (node-5 here) may propose the initial
# warmup beacon. Bring the four attesting peers up first so they probe an
# empty mesh (no peer chain) and become ready without entering the readiness
# wait on the warmup proposer's first unconfirmed beacon. Otherwise a fast
# node-5 can propose before peers are ready, peers wait for a confirmed length
# that requires their votes, and the fresh mesh stalls until the 30-minute
# readiness timeout. This is a harness startup ordering fix only; production
# Layer0Params, consensus rules and the production code path are unchanged.
for i in 0 1 2 3; do start_node "$i" "stage1-start"; done
wait_up 0 1 2 3
start_node 4 "stage1-start"
sleep 1
wait_up
wait_finalized_epoch 1 1800
snapshot "stage1-fresh-finality"
archive_node_logs "stage1-fresh-finality"

# Stage 2: kill -9 one node, restart it, and prove recovery.
say "=== stage 2: kill -9 node-3 and restart ==="
stop_node_hard 2
archive_node_logs "stage2-kill-node3"
sleep 5
start_node 2 "stage2-restart"
wait_up
wait_converge_finalized 1 600
snapshot "stage2-restart"
archive_node_logs "stage2-restart"

# Stage 3: stop 2/5 (the 3 live nodes must advance without moving finality).
say "=== stage 3: 2/5 outage ==="
pre_tuple="$(finality_tuple 28081)"
pre_cl="$(echo "${pre_tuple}" | awk '{print $1}')"
pre_fin_epoch="$(echo "${pre_tuple}" | awk '{print $2}')"
pre_fin_hash="$(echo "${pre_tuple}" | awk '{print $4}')"
say "pre-outage node-1: cl=${pre_cl} finalizedEpoch=${pre_fin_epoch} finalizedHash=${pre_fin_hash}"
stop_node_hard 1
stop_node_hard 2
archive_node_logs "stage3-kill-nodes2-3"
wait_chainlength_live $((pre_cl + 2)) 300 28081 28084 28085
for port in 28081 28084 28085; do
    tuple="$(finality_tuple "${port}")"
    ep="$(echo "${tuple}" | awk '{print $2}')"
    fin="$(echo "${tuple}" | awk '{print $4}')"
    if [ "${ep}" -gt "${pre_fin_epoch}" ] 2>/dev/null && [ "${fin}" != "${pre_fin_hash}" ]; then
        say "ERROR live node ${port} moved finality during 2/5 outage (${fin} != ${pre_fin_hash})"
        exit 1
    fi
    if [ "${fin}" != "${pre_fin_hash}" ]; then
        say "ERROR live node ${port} changed finalized checkpoint during outage (${fin} != ${pre_fin_hash})"
        exit 1
    fi
done
say "live finalized checkpoint stayed ${pre_fin_hash} during 2/5 outage"
snapshot "stage3-outage"

# Stage 4: restart the 2 nodes; finality resumes and all five converge.
say "=== stage 4: restart nodes 2 and 3 ==="
start_node 1 "stage4-restart"
start_node 2 "stage4-restart"
wait_up
wait_converge_finalized $((pre_fin_epoch + 1)) 2400
snapshot "stage4-rejoin-converged"
archive_node_logs "stage4-rejoin-converged"

# Stage 5: recreate node-5 from an empty database and replay from genesis.
say "=== stage 5: fresh replay of node-5 from empty database ==="
stop_node_hard 4
archive_node_logs "stage5-stop-node5"
db_admin drop "${DBS[4]}"
db_admin create "${DBS[4]}"
start_node 4 "stage5-fresh-replay"
wait_up
wait_converge_finalized $((pre_fin_epoch + 1)) 2400
snapshot "stage5-fresh-replay"
archive_node_logs "stage5-fresh-replay"

# Stage 6: equal-length competing branches on production parameters.
# The five databases share one concrete confirmed base. Node 1 and node 2 are
# started one at a time, fully isolated from every peer, so each extends the
# common base by exactly one beacon with a different hash. The full mesh is then
# healed and must converge (and resume finality) without any conflicting
# finalized checkpoint.
say "=== stage 6: equal-length competing branches ==="
base_fin_epoch="$(finality_tuple 28081 | awk '{print $2}')"
say "common pre-fork finalizedEpoch=${base_fin_epoch}"
stop_all_nodes_now
archive_node_logs "stage6-pre-fork-stop"

# kill -9 can land while one node has confirmed the next slot's beacon and
# another has not. Find the minimum confirmed head across the stopped nodes;
# it must be present on every branch, then clone that exact database state to
# all five nodes so the isolated branch builders start from one common base.
min_cl=""
src_index=0
declare -a STOPPED_CL=("" "" "" "" "")
declare -a STOPPED_HASH=("" "" "" "" "")
for i in 0 1 2 3 4; do
    line="$(db_admin query "${DBS[$i]}" \
        "SELECT chainlength, encode(blockhash,'hex') FROM txreward WHERE confirmed ORDER BY chainlength DESC LIMIT 1" \
        | tail -n 1)"
    cl="$(echo "${line}" | awk '{print $1}')"
    hash="$(echo "${line}" | awk '{print $2}')"
    [ -n "${cl}" ] && [ -n "${hash}" ] || { say "ERROR cannot read stopped node-$((i+1)) head"; exit 1; }
    STOPPED_CL[$i]="${cl}"
    STOPPED_HASH[$i]="${hash}"
    if [ -z "${min_cl}" ] || [ "$((10#$cl))" -lt "$((10#$min_cl))" ]; then
        min_cl="${cl}"
        src_index="${i}"
    fi
done
base_cl="${STOPPED_CL[$src_index]}"
base_hash="${STOPPED_HASH[$src_index]}"
say "stopped heads: n1=${STOPPED_CL[0]}/${STOPPED_HASH[0]} n2=${STOPPED_CL[1]}/${STOPPED_HASH[1]} n3=${STOPPED_CL[2]}/${STOPPED_HASH[2]} n4=${STOPPED_CL[3]}/${STOPPED_HASH[3]} n5=${STOPPED_CL[4]}/${STOPPED_HASH[4]}"
for i in 0 1 2 3 4; do
    found="$(db_admin query "${DBS[$i]}" \
        "SELECT count(*) FROM txreward WHERE confirmed AND chainlength = ${base_cl} AND encode(blockhash,'hex') = '${base_hash}'" \
        | tail -n 1)"
    if [ "${found:-0}" != "1" ]; then
        say "ERROR node-$((i+1)) database does not confirm common base cl=${base_cl} hash=${base_hash}"
        exit 1
    fi
done
say "common confirmed base chainlength=${base_cl} hash=${base_hash} (source node-$((src_index+1)))"
db_admin copy-keep-duty "${DBS[$src_index]}" "${DBS[0]}" "${DBS[1]}" "${DBS[2]}" "${DBS[3]}" "${DBS[4]}"
for i in 0 1 2 3 4; do
    line="$(db_admin query "${DBS[$i]}" \
        "SELECT chainlength, encode(blockhash,'hex') FROM txreward WHERE confirmed ORDER BY chainlength DESC LIMIT 1" \
        | tail -n 1)"
    cl="$(echo "${line}" | awk '{print $1}')"
    hash="$(echo "${line}" | awk '{print $2}')"
    if [ "${cl}" != "${base_cl}" ] || [ "${hash}" != "${base_hash}" ]; then
        say "ERROR cloned node-$((i+1)) database head cl=${cl} hash=${hash} expected cl=${base_cl} hash=${base_hash}"
        exit 1
    fi
done
say "cloned common base to all five node databases (preserved each node local duty guard)"

mkdir -p "${API_DIR}/stage6-competing-branches"
start_node 0 "stage6-branch-a" "0 4"
wait_single_chainlength 28081 $((base_cl + 1)) 300 || { say "ERROR branch A did not advance"; exit 1; }
branch_a_tuple="$(finality_tuple 28081)"
branch_a_cl="$(echo "${branch_a_tuple}" | awk '{print $1}')"
branch_a_head="$(echo "${branch_a_tuple}" | awk '{print $6}')"
finality_raw 28081 > "${API_DIR}/stage6-competing-branches/branch-a-node-1.json"
stop_node_hard 0
archive_node_logs "stage6-branch-a"

start_node 1 "stage6-branch-b" "1 4"
wait_single_chainlength 28082 $((base_cl + 1)) 300 || { say "ERROR branch B did not advance"; exit 1; }
branch_b_tuple="$(finality_tuple 28082)"
branch_b_cl="$(echo "${branch_b_tuple}" | awk '{print $1}')"
branch_b_head="$(echo "${branch_b_tuple}" | awk '{print $6}')"
finality_raw 28082 > "${API_DIR}/stage6-competing-branches/branch-b-node-2.json"
stop_node_hard 1
archive_node_logs "stage6-branch-b"

if [ "${branch_a_cl}" != "$((base_cl + 1))" ] || [ "${branch_b_cl}" != "$((base_cl + 1))" ]; then
    say "ERROR competing branches are not both exactly one beacon above base: A=${branch_a_cl} B=${branch_b_cl} base=${base_cl}"
    exit 1
fi
if [ -z "${branch_a_head}" ] || [ -z "${branch_b_head}" ] || [ "${branch_a_head}" = "${branch_b_head}" ]; then
    say "ERROR competing branches do not have distinct heads: A=${branch_a_head} B=${branch_b_head}"
    exit 1
fi
cat > "${RUN_DIR}/competing-branches.txt" <<EOF
base_chainlength=${base_cl}
base_hash=${base_hash}
branch_a_chainlength=${branch_a_cl}
branch_a_head=${branch_a_head}
branch_b_chainlength=${branch_b_cl}
branch_b_head=${branch_b_head}
EOF
say "equal-length competing branches: A cl=${branch_a_cl} hash=${branch_a_head}; B cl=${branch_b_cl} hash=${branch_b_head}"

say "=== stage 6 heal: full 5-node mesh resolves the equal-length branches ==="
for i in 0 1 2 3 4; do start_node "$i" "stage6-heal"; done
sleep 2
wait_up
wait_converge_finalized $((base_fin_epoch + 1)) 2400
snapshot "stage6-heal-converged"
archive_node_logs "stage6-heal-converged"

# Final state checks and summary. The chain is live, so retake the point-in-time
# snapshot until all five nodes are observed on the same head/finalized state.
say "=== final summary ==="
final_ok=0
for attempt in $(seq 1 30); do
    snapshot "stage5-final"
    if python3 - "${RUN_DIR}" <<'PY'
import json, sys, os
run_dir = sys.argv[1]
p = os.path.join(run_dir, "snapshot-stage5-final.json")
if not os.path.exists(p):
    raise SystemExit(1)
d = json.load(open(p))
nodes = d.get("nodes", [])
if len(nodes) != 5:
    raise SystemExit(1)
heads = {n.get("headBlockHash") for n in nodes}
fins = {n.get("finalizedBlockHash") for n in nodes}
eps = {n.get("finalizedEpoch") for n in nodes}
if len(heads) != 1 or len(fins) != 1 or len(eps) != 1 or None in heads or None in fins:
    raise SystemExit(1)
slashed = 0
for n in nodes:
    segments = (n.get("db") or "").split("|")
    if len(segments) >= 2:
        parts = segments[1].strip().split("\t")
        if len(parts) >= 2 and parts[1].isdigit():
            slashed += int(parts[1])
if slashed != 0:
    raise SystemExit(1)
PY
    then
        final_ok=1
        break
    fi
    sleep 3
done
[ "${final_ok}" = 1 ] || { say "ERROR final snapshot did not converge"; exit 1; }
python3 - "${RUN_DIR}" "${JAR}" <<'PY'
import hashlib, json, os, sys, glob, datetime
run_dir, jar = sys.argv[1:3]
snaps = {}
for p in sorted(glob.glob(os.path.join(run_dir, "snapshot-*.json"))):
    with open(p) as f:
        d = json.load(f)
    snaps[d["snapshot"]] = d
summary = {
    "generated_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "jar": jar,
    "jar_sha256": hashlib.sha256(open(jar, "rb").read()).hexdigest(),
    "network": "Mainnet (Layer0Params: 12s slots, 8-slot epochs)",
    "snapshots": snaps,
}
with open(os.path.join(run_dir, "summary.json"), "w") as f:
    json.dump(summary, f, indent=2, sort_keys=True)
last = snaps.get("stage5-final", {}).get("nodes", [])
heads = {n.get("headBlockHash") for n in last}
fins = {n.get("finalizedBlockHash") for n in last}
eps = {n.get("finalizedEpoch") for n in last}
slashed_total = 0
for n in last:
    db = n.get("db") or ""
    segments = db.split("|")
    if len(segments) >= 2:
        parts = segments[1].strip().split("\t")
        if len(parts) >= 2 and parts[1].isdigit():
            slashed_total += int(parts[1])
print("summary.json written")
print("final head hashes:", sorted(str(x) for x in heads))
print("final finalized hashes:", sorted(str(x) for x in fins))
print("final finalized epochs:", sorted(str(x) for x in eps))
print("slashed total:", slashed_total)
if len(heads) != 1 or len(fins) != 1 or len(eps) != 1 or slashed_total != 0:
    raise SystemExit("final convergence/slashing assertion failed")
PY
say "PASS: local 5-node production-parameter mesh drill"
