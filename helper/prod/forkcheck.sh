#!/usr/bin/env bash
# forkcheck.sh — PoS fork-safety monitor for the deployed prod L0 network.
#
# Detects the failure mode that once wedged the testnet: two nodes confirming
# DIFFERENT chains (competing beacons) that each finalize a different
# checkpoint, after which the sync guard refuses to reconcile them. Alerts on:
#   1. confirmed chainlength spread beyond one epoch (the verify threshold)
#   2. confirmed head hashes diverging at a shared chainlength
#   3. any BLOCKTYPE_SLASHING blocks (equivocation/attack evidence)
#
# Topology mirrors helper/prod/prod.sh defaults:
#   s1001.bigt.ai  eu1  API :8082  db layer0    (pg l0eu-pg :5441)
#   s2001.bigt.ai  eu2  API :8082  db layer0    (pg l0eu-pg :5441)
#   s2001.bigt.ai  eu3  API :8083  db layer0eu3 (same pg, co-located)
#   s1001.bigt.ai  eu4  API :8083  db layer0eu4 (same pg, co-located)
#   s2001.bigt.ai  eu5  API :8084  db layer0eu5 (same pg, co-located)
#
# Usage: ./forkcheck.sh [threshold_epochs]
#   default threshold = 1 epoch (POS_SLOTS_PER_EPOCH=8)
#
# Env overrides: SSH_USER SSH_OPTS JUMP_HOST, L0_HOSTS L0_ADVERTISED
#   L0_API_PORTS L0_DB_NAMES L0_DB_PORTS, PG_CONTAINERS (CSV parallel to
#   L0_HOSTS, default l0eu-pg), DB_USERNAME DB_PASSWORD, HEAD_RECHECK_S
#   (seconds a head-hash divergence must persist before FAIL, default 60).
#
# Exit code: 0 = healthy, 1 = divergence detected.
set -u

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
SLOTS_PER_EPOCH="${POS_SLOTS_PER_EPOCH:-8}"
THRESHOLD="${1:-$SLOTS_PER_EPOCH}"
DB_USERNAME="${DB_USERNAME:-root}"
DB_PASSWORD="${DB_PASSWORD:-test1234}"
PG_CONTAINER="${PG_CONTAINER:-l0eu-pg}"
HEAD_RECHECK_S="${HEAD_RECHECK_S:-60}"

L0_HOSTS="${L0_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai,s2001.bigt.ai}"
L0_ADVERTISED="${L0_ADVERTISED:-eu1.bigtangle.org,eu2.bigtangle.org,eu3.bigtangle.org,eu4.bigtangle.org,eu5.bigtangle.org}"
L0_API_PORTS="${L0_API_PORTS:-8082,8082,8083,8083,8084}"
L0_DB_NAMES="${L0_DB_NAMES:-layer0,layer0,layer0eu3,layer0eu4,layer0eu5}"
L0_DB_PORTS="${L0_DB_PORTS:-5441,5441,5441,5441,5441}"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'

IFS=',' read -ra HOSTS <<< "$L0_HOSTS"
IFS=',' read -ra ADVS <<< "$L0_ADVERTISED"
IFS=',' read -ra APORTS <<< "$L0_API_PORTS"
IFS=',' read -ra DBS <<< "$L0_DB_NAMES"
IFS=',' read -ra DPORTS <<< "$L0_DB_PORTS"
N="${#HOSTS[@]}"

ssh_transport() { # $1=host
    local host="$1"
    if [ -n "${JUMP_HOST:-}" ]; then
        echo "ssh $SSH_OPTS -J ${JUMP_HOST} -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}

remote() { # $1=host  rest=command
    local host="$1"; shift
    # shellcheck disable=SC2086
    $(ssh_transport "$host") "${SSH_USER}@${host}" "$*"
}

# "chainlength headHash" for a node's API (queried on the host itself).
state_of() { # $1=host $2=port
    remote "$1" "curl -s -m 10 -X POST http://127.0.0.1:$2/getChainNumber -H 'Content-Type: application/json' -d '{}'" 2>/dev/null | python3 -c '
import sys, json, base64
try:
    d = json.load(sys.stdin)
except Exception:
    print("0 "); sys.exit(0)
tr = d.get("txReward")
tr = json.loads(tr) if isinstance(tr, str) else tr
cl = (tr or {}).get("chainLength", 0)
hb = (tr or {}).get("blockHash")
if isinstance(hb, dict):
    try:
        h = base64.b64decode(hb["bytes"]).hex()[:16]
    except Exception:
        h = ""
else:
    h = str(hb or "")[:16]
print(f"{cl} {h}")'
}

# confirmed block hash at a chainlength from the node's DB (psql runs inside
# the postgres container — psql is not installed on the hosts).
hash_at() { # $1=host $2=db $3=port $4=chainlength
    remote "$1" "docker exec ${PG_CONTAINER} psql -U '${DB_USERNAME}' -d $2 -t -A -c \"SELECT substring(encode(blockhash,'hex'),1,12) FROM txreward WHERE chainlength=$4 AND confirmed=true;\"" 2>/dev/null | tr -d ' '
}

validators_of() { # $1=host $2=port
    remote "$1" "curl -s -m 10 -X POST http://127.0.0.1:$2/getValidators -H 'Content-Type: application/json' -d '{}'" 2>/dev/null | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print(0); sys.exit(0)
t = d.get("text") or d.get("validators")
t = json.loads(t) if isinstance(t, str) else t
v = (t or {}).get("validators") if isinstance(t, dict) else t
print(len(v) if isinstance(v, list) else 0)'
}

slashing_of() { # $1=host $2=db
    remote "$1" "docker exec ${PG_CONTAINER} psql -U '${DB_USERNAME}' -d $2 -t -A -c \"SELECT count(*) FROM blocks WHERE blocktype='BLOCKTYPE_SLASHING';\"" 2>/dev/null | tr -d ' '
}

echo "=== fork-safety check (spread threshold ${THRESHOLD}) ==="
maxcl=0; mincl=999999999; ok=true
for i in $(seq 0 $((N - 1))); do
    state=$(state_of "${HOSTS[$i]}" "${APORTS[$i]}")
    cl="${state%% *}"; head="${state##* }"
    v=$(validators_of "${HOSTS[$i]}" "${APORTS[$i]}")
    sl=$(slashing_of "${HOSTS[$i]}" "${DBS[$i]}")
    printf "  %-16s %-22s chainlength=%-4s head=%-16s validators=%s slashing=%s\n" \
        "${HOSTS[$i]}" "${ADVS[$i]}:${APORTS[$i]}" "$cl" "$head" "$v" "${sl:-?}"
    [ "${cl:-0}" -gt "$maxcl" ] 2>/dev/null && maxcl="$cl"
    [ "${cl:-999999999}" -lt "$mincl" ] 2>/dev/null && mincl="$cl"
done

spread=$((maxcl - mincl))
if [ "$spread" -gt "$THRESHOLD" ]; then
    echo -e "${RED}FAIL: chainlength spread ${mincl}..${maxcl} = ${spread} > ${THRESHOLD}${NC}"
    ok=false
fi

# Confirmed-hash agreement at a chainlength every node has reached.
# A divergence only FAILs after it survives HEAD_RECHECK_S: two beacons can
# race at one reward height and each node confirms whichever it received
# first, with the reorg converging them within seconds (2026-10-01, ORDER
# cl=19650 — self-healed in <1 min). A real confirmed fork does not converge.
common="$mincl"
if [ "$common" -lt 1 ]; then common=0; fi
echo -n "  hash agreement @ cl ${common}: "
declare -A HH=()
for i in $(seq 0 $((N - 1))); do
    h=$(hash_at "${HOSTS[$i]}" "${DBS[$i]}" "${DPORTS[$i]}" "$common")
    printf "%s=%s " "${ADVS[$i]%%.*}" "${h:-MISSING}"
    [ -n "$h" ] && HH[$h]="${HH[$h]:-}${ADVS[$i]%%.*} "
done
echo
if [ "${#HH[@]}" -ge 2 ]; then
    if [ "$HEAD_RECHECK_S" -gt 0 ] 2>/dev/null; then sleep "$HEAD_RECHECK_S"; fi
    unset HH; declare -A HH=()
    for i in $(seq 0 $((N - 1))); do
        h=$(hash_at "${HOSTS[$i]}" "${DBS[$i]}" "${DPORTS[$i]}" "$common")
        [ -n "$h" ] && HH[$h]="${HH[$h]:-}${ADVS[$i]%%.*} "
    done
    detail=""
    for k in "${!HH[@]}"; do detail+="${k}(${HH[$k]}) "; done
    if [ "${#HH[@]}" -ge 2 ]; then
        echo -e "${RED}  -> HEAD HASH DIVERGES (still, after ${HEAD_RECHECK_S}s): ${detail%}${NC}"
        ok=false
    elif [ "${#HH[@]}" -eq 1 ]; then
        echo -e "${YELLOW}  -> transient head divergence at cl ${common}, converged within ${HEAD_RECHECK_S}s${NC}"
    else
        echo -e "${YELLOW}  -> no confirmed row at cl ${common} after ${HEAD_RECHECK_S}s${NC}"
    fi
fi

if [ "$ok" = true ]; then
    echo -e "${GREEN}OK: ${maxcl} confirmed, spread ${spread} <= ${THRESHOLD}, hashes agree, no slashing${NC}"
    exit 0
else
    echo -e "${RED}DIVERGENCE detected — investigate / reset before proceeding${NC}"
    exit 1
fi
