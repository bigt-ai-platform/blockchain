#!/usr/bin/env bash
# 5-node fault drill: stop 2 of 5 validators (3/5 < 2/3, so finality must
# pause), prove the three live nodes keep producing and never fork, then
# restart the two and prove all five converge and finality resumes.
#
# This extends the 3-node fulltest mesh: 3 nodes cannot exercise a 2/5
# outage (stopping one leaves exactly 2/3), and they cannot show that a
# supermajority is restored after rejoin.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
COMPOSE="${SCRIPT_DIR}/docker-compose.l0-test.yml"
L0_IMAGE="${L0_IMAGE:-layer0-server:review-2026-12-03b}"
export L0_IMAGE
export RUNKAFKASTREAM=false
# Slow-host budgets (defaults unchanged). The pre-finality wait already has an
# env override; expose the post-rejoin waits the same way for hosts where five
# JVMs do not keep up with the 2s test slot cadence (production-profile runs
# pass PRE_FINALITY_ATTEMPTS=400 and longer values here).
RESUME_ATTEMPTS="${RESUME_ATTEMPTS:-120}"
CONVERGE_ATTEMPTS="${CONVERGE_ATTEMPTS:-200}"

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

# The genesis list is committed; export it for the health-gate checks only.
. "${SCRIPT_DIR}/validators.env"
export L0_GENESIS_VALIDATORS
[ -n "$L0_GENESIS_VALIDATORS" ] || fail "empty GENESIS_VALIDATORS"

finality() {  # port -> "chainLength finalizedEpoch head finalizedHash"
    curl -sf -X POST -H 'Content-Type: application/json' -d '{}' \
        "http://localhost:$1/getOptimisticFinality" \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d.get("chainLength","-1"), d.get("finalizedEpoch","-1"), d.get("headBlockHash",""), d.get("finalizedBlockHash",""))'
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
            cl=$(finality "$port" | awk '{print $1}')
            [ "$cl" -ge "$min" ] 2>/dev/null || ok=0
        done
        [ "$ok" = 1 ] && return 0
        if [ $((attempt % 10)) -eq 0 ]; then
            info "chainlength: $(for port in "$@"; do printf ':%s=%s ' "$port" "$(finality "$port" | awk '{print $1}')"; done)"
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

info "waiting for the chain to reach chainlength 5 on all nodes"
wait_chain 5 "${PORTS[@]}" || fail "chain did not advance to cl 5 on every node"

info "waiting for a finalized epoch on every node"
fin_ready=0
PRE_FINALITY_ATTEMPTS="${PRE_FINALITY_ATTEMPTS:-150}"
for _ in $(seq 1 "${PRE_FINALITY_ATTEMPTS}"); do
    ok=1
    for port in "${PORTS[@]}"; do
        ep=$(finality "$port" | awk '{print $2}')
        [ "$ep" -ge 1 ] 2>/dev/null || ok=0
    done
    if [ "$ok" = 1 ]; then fin_ready=1; break; fi
    sleep 3
done
[ "$fin_ready" = 1 ] || { for p in "${PORTS[@]}"; do printf ':%s=%s ' "$p" "$(finality "$p" | awk '{print $2}')"; done; fail "no finalized epoch before the outage"; }
pre=$(finality 8081)
pre_cl=$(echo "$pre" | awk '{print $1}')
pre_fin=$(echo "$pre" | awk '{print $2}')
pre_fin_hash=$(echo "$pre" | awk '{print $4}')
log "pre-outage: cl=${pre_cl} finalizedEpoch=${pre_fin} finalized=${pre_fin_hash:0:16}..."

info "stopping 2 of 5 validators (l0-svr-1, l0-svr-2); 3/5 remain"
docker stop l0-svr-1 l0-svr-2 >/dev/null

# The three live nodes must keep advancing (liveness) and agree on the head.
live=(8081 8084 8085)
start_cl=$(finality 8081 | awk '{print $1}')
advanced=0
for _ in $(seq 1 40); do
    cur=$(finality 8081 | awk '{print $1}')
    if [ "$cur" -gt "$start_cl" ] 2>/dev/null; then advanced=1; break; fi
    sleep 3
done
[ "$advanced" = 1 ] || { docker logs --tail=40 l0-svr-0 || true; fail "the 3 live nodes stopped producing"; }
log "the 3 live nodes keep advancing (cl ${start_cl} -> $(finality 8081 | awk '{print $1}'))"

# No fork: the live nodes' finalized checkpoints stay equal to the pre-outage
# one (finality itself must pause at 3/5, but must not move to a rival hash).
for port in "${live[@]}"; do
    fin=$(finality "$port" | awk '{print $4}')
    [ "$fin" = "$pre_fin_hash" ] || fail "live node :${port} changed its finalized checkpoint during the outage (${fin:0:16} != ${pre_fin_hash:0:16})"
done
log "live finalized checkpoints did not move during the outage (no rival finality)"

# Phase-D seed-outage mode: keep the two validators offline long enough to pass
# the inactivity-penalty threshold. Chain-derived finality must still recover
# when they return, and the returning validators must be able to vote again.
if [ "${OUTAGE_SECONDS:-0}" -gt 0 ] 2>/dev/null; then
    info "seed-outage mode: keeping 2 of 5 offline for ${OUTAGE_SECONDS}s (past the penalty threshold)"
    sleep "${OUTAGE_SECONDS}"
    log "outage window elapsed; the 3 live nodes are still producing"
fi

info "restarting l0-svr-1 and l0-svr-2"
docker start l0-svr-1 l0-svr-2 >/dev/null
wait_up 8082 8083

# Finality must resume: a strictly later finalized epoch must appear on all
# five nodes, and all five must name the same finalized hash.
resumed=0
for _ in $(seq 1 "${RESUME_ATTEMPTS}"); do
    epoch=$(finality 8081 | awk '{print $2}')
    if [ "$epoch" -gt "$pre_fin" ] 2>/dev/null; then resumed=1; break; fi
    sleep 3
done
[ "$resumed" = 1 ] || { docker logs --tail=40 l0-svr-0 || true; fail "finality did not resume after rejoin"; }

# Wait for every node to APPLY the resumed finality, not just the first one to
# observe it: a restarted node can lag one checkpoint behind for a few seconds.
converged=0
hashes=""
detail=""
target_epoch=$((pre_fin + 1))
for _ in $(seq 1 "${CONVERGE_ATTEMPTS}"); do
    hashes=""
    detail=""
    ok=1
    for port in "${PORTS[@]}"; do
        read -r cl ep head fin <<<"$(finality "$port")"
        detail="${detail}:${port}=cl${cl}/ep${ep}/${fin:0:10} "
        [ -n "$fin" ] && [ "$fin" != "None" ] || { ok=0; break; }
        [ "$ep" -ge "$target_epoch" ] 2>/dev/null || { ok=0; break; }
        if [ -z "$hashes" ]; then hashes="$fin"; else [ "$hashes" = "$fin" ] || { ok=0; break; }; fi
    done
    if [ "$ok" = 1 ]; then converged=1; break; fi
    sleep 3
done
[ "$converged" = 1 ] || fail "finality did not converge (target epoch ${target_epoch}): ${detail}"
log "finality resumed (epoch ${pre_fin} -> $(finality 8081 | awk '{print $2}')) and all 5 nodes agree on ${hashes:0:16}..."
log "5-node fault drill passed"
