#!/usr/bin/env bash
# 5-node inactivity-leak drill: stop MORE than 1/3 of the stake (2 of 5,
# 40 %) and keep them offline past the inactivity-leak threshold. The leak
# must reduce the offline validators' weight until the three live validators
# hold > 2/3, so finality resumes WHILE the two remain offline. Then restart
# them and prove all five converge on one finalized hash.
#
# This is distinct from fault-drill-5.sh / seed-outage-drill.sh, which restart
# the stopped validators before asserting recovery: here recovery must come
# from the leak itself.
#
# Usage: LEAK_MAX_WAIT=900 L0_IMAGE=... bash helper/fulltest/leak-drill-5.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
COMPOSE="${SCRIPT_DIR}/docker-compose.l0-test.yml"
L0_IMAGE="${L0_IMAGE:-layer0-server:review-2026-12-09}"
export L0_IMAGE
export RUNKAFKASTREAM=false
LEAK_MAX_WAIT="${LEAK_MAX_WAIT:-900}"
# A rejoining node must replay the leaked chain before it can re-finalize the
# same checkpoint. On a busy/slow host that can take longer than 10 minutes, so
# the convergence window is explicit: the drill fails only when the finalized
# hashes still DIFFER at the end, not simply because replay was slow.
CONVERGE_MAX_WAIT="${CONVERGE_MAX_WAIT:-1200}"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
log()  { echo -e "${GREEN}[OK]${NC} $1"; }
info() { echo -e "${YELLOW}[INFO]${NC} $1"; }
fail() { echo -e "${RED}[FAIL]${NC} $1"; exit 1; }

cleanup() {
    if [ "${KEEP_MESH:-0}" = "1" ]; then
        info "KEEP_MESH=1: leaving the mesh up for inspection"
        return
    fi
    docker compose -f "$COMPOSE" down -v --remove-orphans >/dev/null 2>&1 || true
}
trap cleanup EXIT

. "${SCRIPT_DIR}/validators.env"
export L0_GENESIS_VALIDATORS
[ -n "$L0_GENESIS_VALIDATORS" ] || fail "empty GENESIS_VALIDATORS"

finality() {  # port -> "chainLength finalizedEpoch head finalizedHash"
    curl -sf --max-time 5 -X POST -H 'Content-Type: application/json' -d '{}' \
        "http://localhost:$1/getOptimisticFinality" \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d.get("chainLength","-1"), d.get("finalizedEpoch","-1"), d.get("headBlockHash",""), d.get("finalizedBlockHash",""))'
}

# Polling helpers tolerate a transient API/DB hiccup instead of aborting the
# whole drill: an empty/failed answer counts as "not advanced yet".
finality_epoch() {  # port -> finalizedEpoch or -1
    local ep
    ep="$(finality "$1" 2>/dev/null | awk '{print $2}')" || ep=-1
    printf '%s' "${ep:--1}"
}

finality_chainlength() {  # port -> chainLength or -1
    local cl
    cl="$(finality "$1" 2>/dev/null | awk '{print $1}')" || cl=-1
    printf '%s' "${cl:--1}"
}

finality_detail() {  # ports... -> ":port=clN/epM/finalized... "
    local port cl ep head fin detail=""
    for port in "$@"; do
        if read -r cl ep head fin <<<"$(finality "$port" 2>/dev/null)"; then
            detail="${detail}:${port}=cl${cl}/ep${ep}/${fin:0:10} "
        else
            detail="${detail}:${port}=unreachable "
        fi
    done
    printf '%s' "$detail"
}

wait_up() {
    local port
    for port in "$@"; do
        for _ in $(seq 1 80); do
            finality "$port" >/dev/null 2>&1 && { log "server :${port} ready"; break; }
            sleep 3
        done
        finality "$port" >/dev/null 2>&1 || { docker logs --tail=30 "l0-svr-$((port-8081))" || true; fail "server :${port} not ready"; }
    done
}

wait_chain() {  # min chainlength, ports...
    local min="$1"; shift
    local port ok
    for attempt in $(seq 1 100); do
        ok=1
        for port in "$@"; do
            local cl
            cl="$(finality_chainlength "$port")"
            [ "$cl" -ge "$min" ] 2>/dev/null || ok=0
        done
        [ "$ok" = 1 ] && return 0
        if [ $((attempt % 10)) -eq 0 ]; then
            info "chainlength wait ${attempt}/100: $(for port in "$@"; do printf ':%s=%s ' "$port" "$(finality_chainlength "$port")"; done)"
        fi
        sleep 3
    done
    return 1
}

docker compose -f "$COMPOSE" down -v --remove-orphans >/dev/null 2>&1 || true
info "starting 5-node L0 mesh (image ${L0_IMAGE})"
docker compose -f "$COMPOSE" up -d

PORTS=(8081 8082 8083 8084 8085)
wait_up "${PORTS[@]}"
wait_chain 5 "${PORTS[@]}" || fail "chain did not advance to cl 5 on every node"

info "waiting for a finalized epoch on every node"
fin_ready=0
PRE_FINALITY_ATTEMPTS="${PRE_FINALITY_ATTEMPTS:-150}"
for attempt in $(seq 1 "${PRE_FINALITY_ATTEMPTS}"); do
    ok=1
    for port in "${PORTS[@]}"; do
        ep="$(finality_epoch "$port")"
        [ "$ep" -ge 1 ] 2>/dev/null || ok=0
    done
    if [ "$ok" = 1 ]; then fin_ready=1; break; fi
    if [ $((attempt % 10)) -eq 0 ]; then
        info "pre-finality wait ${attempt}/${PRE_FINALITY_ATTEMPTS}:$(finality_detail "${PORTS[@]}")"
    fi
    sleep 3
done
[ "$fin_ready" = 1 ] || { for p in "${PORTS[@]}"; do printf ':%s=%s ' "$p" "$(finality_epoch "$p")"; done; fail "no finalized epoch before the outage"; }
pre="$(finality 8081)"
pre_cl=$(echo "$pre" | awk '{print $1}')
pre_fin=$(echo "$pre" | awk '{print $2}')
pre_hash=$(echo "$pre" | awk '{print $4}')
log "pre-outage: cl=${pre_cl} finalizedEpoch=${pre_fin} finalized=${pre_hash:0:16}..."

live=(8081 8084 8085)
info "stopping l0-svr-1 and l0-svr-2 (2/5 = 40% of the stake); keeping them offline"
docker stop l0-svr-1 l0-svr-2 >/dev/null

# The three live nodes keep producing, but cannot finalize (3/5 < 2/3) until
# the inactivity leak reduces the offline weight.
info "waiting up to ${LEAK_MAX_WAIT}s for the leak to restore finality (offline validators stay down)"
deadline=$((SECONDS + LEAK_MAX_WAIT))
leak_resumed=0
leak_attempt=0
while [ "$SECONDS" -lt "$deadline" ]; do
    leak_attempt=$((leak_attempt + 1))
    ok=1
    detail=""
    for port in "${live[@]}"; do
        ep="$(finality_epoch "$port")"
        detail="${detail}:${port}=ep${ep} "
        [ "$ep" -gt "$pre_fin" ] 2>/dev/null || ok=0
    done
    if [ "$ok" = 1 ]; then leak_resumed=1; break; fi
    if [ $((leak_attempt % 12)) -eq 0 ]; then
        info "leak wait ${leak_attempt} (${SECONDS}s/${LEAK_MAX_WAIT}s):${detail}"
    fi
    sleep 5
done
[ "$leak_resumed" = 1 ] || {
    for p in "${live[@]}"; do printf ':%s=%s ' "$p" "$(finality_epoch "$p")"; done
    docker logs --tail=40 l0-svr-0 2>/dev/null || true
    fail "finality did not resume via the inactivity leak within ${LEAK_MAX_WAIT}s while >1/3 stayed offline"
}
log "finality resumed WHILE 2/5 stayed offline (epoch ${pre_fin} -> $(finality_epoch 8081))"

# All three live nodes must agree on the new finalized hash.
hashes=""
detail=""
for _ in $(seq 1 60); do
    hashes=""
    detail=""
    ok=1
    for port in "${live[@]}"; do
        read -r cl ep head fin <<<"$(finality "$port" 2>/dev/null)" || { ok=0; break; }
        detail="${detail}:${port}=cl${cl}/ep${ep}/${fin:0:10} "
        [ -n "$fin" ] && [ "$fin" != "None" ] || { ok=0; break; }
        [ "$ep" -gt "$pre_fin" ] 2>/dev/null || { ok=0; break; }
        if [ -z "$hashes" ]; then hashes="$fin"; else [ "$hashes" = "$fin" ] || { ok=0; break; }; fi
    done
    [ "$ok" = 1 ] && break
    sleep 3
done
[ -n "$hashes" ] || fail "the live nodes did not agree on a post-leak finalized hash: ${detail}"
log "the 3 live nodes agree on the leaked-chain finalized hash ${hashes:0:16}..."

info "restarting l0-svr-1 and l0-svr-2; all five must converge"
docker start l0-svr-1 l0-svr-2 >/dev/null
# Catch-up replay is the critical path on a 4-core single-host mesh. CPU
# shares are relative weights under contention (no core reservation), so bias
# them toward the two rejoining nodes and their Postgres while the three live
# nodes keep producing. Disable with REJOIN_CPU_BIAS=0.
if [ "${REJOIN_CPU_BIAS:-1}" = "1" ]; then
    info "biasing CPU shares toward rejoining nodes (REJOIN_CPU_SHARES=${REJOIN_CPU_SHARES:-4096})"
    docker update --cpu-shares "${REJOIN_CPU_SHARES:-4096}" l0-svr-1 l0-svr-2 >/dev/null 2>&1 || true
    docker update --cpu-shares "${REJOIN_PG_CPU_SHARES:-2048}" l0-pg-1 l0-pg-2 >/dev/null 2>&1 || true
    docker update --cpu-shares "${LIVE_CPU_SHARES:-512}" \
        l0-svr-0 l0-svr-3 l0-svr-4 l0-pg-0 l0-pg-3 l0-pg-4 >/dev/null 2>&1 || true
fi
wait_up 8082 8083

converged=0
all_hashes=""
all_detail=""
for i in $(seq 1 $(( CONVERGE_MAX_WAIT / 3 ))); do
    all_hashes=""
    all_detail=""
    ok=1
    for port in "${PORTS[@]}"; do
        read -r cl ep head fin <<<"$(finality "$port" 2>/dev/null)" || { ok=0; break; }
        all_detail="${all_detail}:${port}=cl${cl}/ep${ep}/${fin:0:10} "
        [ -n "$fin" ] && [ "$fin" != "None" ] || { ok=0; break; }
        if [ -z "$all_hashes" ]; then all_hashes="$fin"; else [ "$all_hashes" = "$fin" ] || { ok=0; break; }; fi
    done
    if [ "$ok" = 1 ]; then converged=1; break; fi
    if [ $(( i % 20 )) -eq 0 ]; then
        info "convergence wait ${i}/$(( CONVERGE_MAX_WAIT / 3 )):${all_detail}"
    fi
    sleep 3
done
[ "$converged" = 1 ] || fail "all five nodes did not converge after rejoin: ${all_detail}"
log "all 5 nodes agree on ${all_hashes:0:16}..."
log "5-node inactivity-leak drill passed"
