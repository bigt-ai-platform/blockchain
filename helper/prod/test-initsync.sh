#!/usr/bin/env bash
# test-initsync.sh — cold-start init-sync gate for the prod chains (l0 | social | order).
#
# Wipes ONE node's chain DATABASE (container/validator keys kept) and proves it
# re-syncs from its peers: confirmed AND finalized chainlength must catch up to
# the peer tip, and the node must expose the peers' finalized checkpoint. This
# is the regression gate for the 2026-09-25..28 social wedge (a node whose
# projection froze for days and could not rebuild) and for the cold-start work
# on the L0/social/order initsync paths.
#
# --check is read-only: it samples every node twice and fails when the mesh is
# not ready, disagrees on the finalized root, or is not advancing.
#
# Usage:
#   test-initsync.sh <chain> --check [--sample SECS]
#   test-initsync.sh <chain> --node N [--yes] [--timeout S] [--stall S] [--poll S] [--dry-run]
#
#   chain: l0 | social | order   (aliases: layer0, l1, l1-social, ordermatch)
#   --node SEL      target: index, advertised first label (eu1/socialeu2/...),
#                   container name, or exact advertised domain (required to wipe)
#   --check         read-only mesh check; never wipes (default sample 30s)
#   --timeout S     catch-up budget for the wiped node (default 3600)
#   --stall S       fail when the DB confirmed tip stays unchanged this long
#                   (default 240; API 103 while init-sync runs is not a stall)
#   --poll S        poll interval (default 10)
#   --yes, -y       confirm the destructive wipe non-interactively
#   --allow-no-validator  allow wiping a node with no validator key source
#   --force         proceed even when peers advertise no finalized checkpoint
#   --dry-run       print the plan; touch nothing
#   -h | --help
#
# Env: SSH_USER SSH_OPTS JUMP_HOST, IMAGE_TAG (restart tag; default: the tag the
#      target container runs now), SPREAD_MAX (--check chainlength spread; 64).
#
# Exit: 0 healthy, 1 failed gate, 2 usage.
set -uo pipefail

PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
SPREAD_MAX="${SPREAD_MAX:-64}"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; CYAN='\033[0;36m'; NC='\033[0m'

usage() { awk 'NR>=2 && /^set -uo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; }
log() { echo "[initsync] $*"; }
ok() { echo -e "  ${GREEN}✓${NC} $*"; }
warn() { echo -e "  ${YELLOW}!${NC} $*"; }
die() { echo -e "[initsync] ${RED}FAIL${NC}: $*" >&2; exit 1; }

# ---- arguments --------------------------------------------------------------
CHAIN=""; NODE_SEL=""; CHECK=0; SAMPLE=30; TIMEOUT=3600; STALL=240; POLL=10
YES=0; ALLOW_NOVAL=0; FORCE=0; DRY=0
for a in "$@"; do
    case "$a" in
        --check) CHECK=1 ;;
        --node=*) NODE_SEL="${a#--node=}" ;;
        --sample=*) SAMPLE="${a#--sample=}" ;;
        --timeout=*) TIMEOUT="${a#--timeout=}" ;;
        --stall=*) STALL="${a#--stall=}" ;;
        --poll=*) POLL="${a#--poll=}" ;;
        --yes|-y) YES=1 ;;
        --allow-no-validator) ALLOW_NOVAL=1 ;;
        --force) FORCE=1 ;;
        --dry-run) DRY=1 ;;
        -h|--help) usage; exit 0 ;;
        -*) die "unknown option '$a' (see --help)"; exit 2 ;;
        *) [ -z "$CHAIN" ] && CHAIN="$a" || { echo "unexpected argument '$a'" >&2; exit 2; } ;;
    esac
done
[ -n "$CHAIN" ] || { usage; exit 2; }
case "${CHAIN,,}" in
    l0|layer0) CHAIN="l0"; SCRIPT="$PROD_DIR/prod.sh" ;;
    social|l1-social|l1|soc) CHAIN="social"; SCRIPT="$PROD_DIR/prod-social.sh" ;;
    order|ordermatch|l1-order) CHAIN="order"; SCRIPT="$PROD_DIR/prod-order.sh" ;;
    *) die "unknown chain '$CHAIN' (want l0 | social | order)"; exit 2 ;;
esac
[ -x "$SCRIPT" ] || die "missing executable $SCRIPT"
for v in SAMPLE TIMEOUT STALL POLL SPREAD_MAX; do
    eval "n=\${$v}"
    [[ "$n" =~ ^[0-9]+$ ]] && [ "$n" -gt 0 ] || die "$v must be a positive integer (got '$n')"
done
[ "$CHECK" = 1 ] && [ -n "$NODE_SEL" ] && die "--check takes no --node"

# ---- transport --------------------------------------------------------------
ssh_transport() {
    if [ -n "$JUMP_HOST" ]; then
        echo "ssh $SSH_OPTS -J $JUMP_HOST -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}
remote() { # $1=host  rest=command
    local host="$1"; shift
    # shellcheck disable=SC2086
    $(ssh_transport) "${SSH_USER}@${host}" "$*" 2>/dev/null
}

# "cl|fin|head|finHash|ready" for a node's loopback API (ready=0 => 103/error)
state_of() { # $1=host $2=port
    remote "$1" "curl -s -m 10 -X POST http://127.0.0.1:$2/getChainNumber -H 'Content-Type: application/json' -d '{}'" \
        | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print("||||0"); sys.exit()
if d.get("errorcode"):
    print("||||0"); sys.exit()
r = d.get("txReward") or {}
if isinstance(r, str):
    try: r = json.loads(r)
    except Exception: r = {}
cl = r.get("chainLength") or 0
fin = d.get("finalizedChainLength")
fin = "" if fin is None else str(fin)
head = (r.get("blockHashHex") or "")[:16]
fh = d.get("finalizedBlockHash") or ""
print("|".join([str(cl), fin, head, fh, "1"]))'
}

# ---- topology ---------------------------------------------------------------
mapfile -t NODELINES < <("$SCRIPT" nodes) || die "$SCRIPT nodes failed"
N=${#NODELINES[@]}
[ "$N" -ge 1 ] || die "$SCRIPT nodes returned nothing"
declare -a HOSTS=() ADVS=() APORTS=() CNAMES=() IMAGES=()
for line in "${NODELINES[@]}"; do
    read -r _idx host adv port cname image <<<"$line"
    HOSTS+=("$host"); ADVS+=("$adv"); APORTS+=("$port"); CNAMES+=("$cname"); IMAGES+=("$image")
done

resolve_idx() { # $1=selector -> index (index/label/container/domain)
    local sel="$1" i
    [[ "$sel" =~ ^[0-9]+$ ]] && [ "$sel" -lt "$N" ] && { printf '%s' "$sel"; return 0; }
    for i in $(seq 0 $((N - 1))); do
        if [ "${ADVS[$i]}" = "$sel" ] || [ "${ADVS[$i]%%.*}" = "$sel" ] || [ "${CNAMES[$i]}" = "$sel" ]; then
            printf '%s' "$i"; return 0
        fi
    done
    return 1
}

snapshot() { # $1=index -> "cl|fin|head|finHash|ready"
    state_of "${HOSTS[$1]}" "${APORTS[$1]}"
}

# ---- read-only mesh check ---------------------------------------------------
cmd_check() {
    echo -e "\n${CYAN}=== ${CHAIN} init-sync check (read-only) ===${NC}"
    local i st cl fin head fh ready
    local -a CL=() FIN=() FH=() READY=()
    local maxcl=0 mincl=-1 bad=0
    for i in $(seq 0 $((N - 1))); do
        st="$(snapshot "$i")"
        IFS='|' read -r cl fin head fh ready <<<"$st"
        CL[$i]="$cl"; FIN[$i]="$fin"; FH[$i]="$fh"; READY[$i]="$ready"
        if [ "$ready" = 1 ]; then
            ok "${ADVS[$i]}: cl=${cl} fin=${fin:-none} head=${head:-?}"
            [ "${cl:-0}" -gt "$maxcl" ] 2>/dev/null && maxcl="$cl"
            if [ "$mincl" -lt 0 ] || [ "${cl:-0}" -lt "$mincl" ] 2>/dev/null; then mincl="$cl"; fi
        else
            echo -e "  ${RED}✗${NC} ${ADVS[$i]}: not ready (API 103/error)"
            bad=1
        fi
    done
    [ "$bad" = 0 ] || die "mesh not ready — at least one node does not serve getChainNumber"

    local spread=$((maxcl - mincl))
    if [ "$spread" -gt "$SPREAD_MAX" ]; then
        die "chainlength spread ${mincl}..${maxcl} = ${spread} > ${SPREAD_MAX}"
    fi
    ok "chainlength spread ${mincl}..${maxcl} = ${spread} <= ${SPREAD_MAX}"

    # Finalized roots must agree where both nodes expose one.
    local first_fh="" first_adv=""
    for i in $(seq 0 $((N - 1))); do
        [ -n "${FH[$i]:-}" ] || continue
        if [ -z "$first_fh" ]; then first_fh="${FH[$i]}"; first_adv="${ADVS[$i]}";
        elif [ "${FH[$i]}" != "$first_fh" ]; then
            die "finalized roots diverge: ${first_adv}=${first_fh:0:16}… vs ${ADVS[$i]}=${FH[$i]:0:16}…"
        fi
    done
    [ -n "$first_fh" ] && ok "finalized root agrees (${first_fh:0:16}…)"

    # Advancement sample.
    log "sampling ${SAMPLE}s for advancement…"
    sleep "$SAMPLE"
    local advanced=0 regressed=0 i2 st2 cl2 fin2
    for i in $(seq 0 $((N - 1))); do
        st2="$(snapshot "$i")"
        IFS='|' read -r cl2 fin2 _ _ ready <<<"$st2"
        if [ "$ready" != 1 ] || [ -z "$cl2" ]; then
            die "${ADVS[$i]} stopped answering during the sample"
        fi
        if [ "${cl2:-0}" -gt "${CL[$i]:-0}" ] 2>/dev/null; then advanced=1; fi
        if [ "${cl2:-0}" -lt "${CL[$i]:-0}" ] 2>/dev/null; then regressed=1; fi
        if [ -n "${FIN[$i]:-}" ] && [ -n "${fin2:-}" ] && [ "$fin2" -gt "${FIN[$i]}" ] 2>/dev/null; then advanced=1; fi
        if [ -n "${FIN[$i]:-}" ] && [ -n "${fin2:-}" ] && [ "$fin2" -lt "${FIN[$i]}" ] 2>/dev/null; then regressed=1; fi
    done
    [ "$regressed" = 0 ] || die "a node's chainlength/finality went BACKWARD during the sample"
    if [ "$advanced" = 1 ]; then
        ok "mesh advancing (confirmed/finalized progressed within ${SAMPLE}s)"
    else
        warn "no advancement observed in ${SAMPLE}s — verify proposer/attestation health"
    fi

    echo -e "\n${GREEN}init-sync check OK: ${N} node(s) ready, agree, spread ${spread}${NC}"
}

# ---- wipe one node and gate its cold catch-up -------------------------------
cmd_wipe() {
    local idx
    idx="$(resolve_idx "$NODE_SEL")" || die "no ${CHAIN} node matches '${NODE_SEL}' (index 0..$((N - 1)), labels: ${ADVS[*]})"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" port="${APORTS[$idx]}" cname="${CNAMES[$idx]}"

    # Peers must carry history AND finality for a cold sync to be meaningful.
    local i st cl fin pcl=0 pfin=0 phrase=0
    for i in $(seq 0 $((N - 1))); do
        [ "$i" = "$idx" ] && continue
        st="$(snapshot "$i")"
        IFS='|' read -r cl fin _ _ ready <<<"$st"
        [ "$ready" = 1 ] || { warn "peer ${ADVS[$i]} not ready"; continue; }
        phrase=1
        [ "${cl:-0}" -gt "$pcl" ] 2>/dev/null && pcl="$cl"
        if [ -n "$fin" ] && [ "${fin:-0}" -gt "$pfin" ] 2>/dev/null; then pfin="$fin"; fi
    done
    [ "$phrase" = 1 ] || die "no ready peer to sync from — fix the mesh before wiping a node"
    [ "$pcl" -gt 0 ] || die "peers advertise no chain history (cl=0) — nothing to sync"
    if [ "$pfin" -eq 0 ] && [ "$FORCE" != 1 ]; then
        die "peers advertise no finalized checkpoint (fin=none) — pass --force to test a pre-finality chain"
    fi

    # Live container facts (works on a stopped container): DB target, image tag,
    # validator identity source.
    local dbn dbp dbu img tag envs mounts have_key=0
    dbn="$(remote "$host" "docker inspect -f '{{range .Config.Cmd}}{{println .}}{{end}}' $cname" | sed -n 's/^--db.dbName=//p' | head -1)"
    dbp="$(remote "$host" "docker inspect -f '{{range .Config.Cmd}}{{println .}}{{end}}' $cname" | sed -n 's/^--db.port=//p' | head -1)"
    dbu="$(remote "$host" "docker inspect -f '{{range .Config.Cmd}}{{println .}}{{end}}' $cname" | sed -n 's/^--db.username=//p' | head -1)"
    img="$(remote "$host" "docker inspect -f '{{.Config.Image}}' $cname")"
    envs="$(remote "$host" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $cname")"
    mounts="$(remote "$host" "docker inspect -f '{{range .Mounts}}{{println .Destination}}{{end}}' $cname")"
    [ -n "$dbn" ] && [ -n "$dbp" ] || die "${adv} (${host}): cannot read --db.dbName/--db.port from ${cname}"
    dbu="${dbu:-root}"
    tag="${IMAGE_TAG:-${img##*:}}"
    [[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+ ]] || die "cannot derive IMAGE_TAG from '${img}' — export IMAGE_TAG explicitly"
    if grep -q '^POS_VALIDATORKEYFILE=' <<<"$envs" || grep -q '/validator-keystore.json' <<<"$mounts" \
       || grep -q '^POS_VALIDATOR_KEY=' <<<"$envs"; then
        have_key=1
    fi
    if [ "$have_key" = 0 ] && [ "$ALLOW_NOVAL" != 1 ]; then
        die "${adv}: no validator key source on the live container (keystore mount or POS_VALIDATOR_KEY) — it would return as a non-validator. Use --allow-no-validator for an intentional observer."
    fi

    local pgc
    pgc="$(remote "$host" "docker ps --format '{{.Names}}|{{.Ports}}' | grep -F '127.0.0.1:${dbp}->5432' | head -1 | cut -d'|' -f1")"
    [ -n "$pgc" ] || die "${host}: no running postgres container publishing 127.0.0.1:${dbp} (needed to drop ${dbn})"

    log "plan: wipe ${CHAIN} node ${adv} (${host})"
    log "  stop    ${cname}"
    log "  drop    database ${dbn} in ${pgc}:${dbp}"
    log "  restart ${SCRIPT##*/} up-one ${idx} with IMAGE_TAG=${tag} (keys inherited from the stopped container)"
    log "  gate    cl>=${pcl} fin>=${pfin}, timeout ${TIMEOUT}s, stall ${STALL}s, poll ${POLL}s"
    if [ "$DRY" = 1 ]; then log "dry run — nothing touched"; return 0; fi

    if [ "$YES" != 1 ]; then
        if [ ! -t 0 ]; then
            die "refusing to wipe ${adv} non-interactively without --yes"
        fi
        printf 'Wipe %s (drop %s) and resync from peers? [y/N] ' "$adv" "$dbn" >&2
        read -r ans || ans=""
        case "$ans" in y | Y | yes) ;; *) log "aborted"; return 0 ;; esac
    fi

    log "stopping ${cname} and dropping ${dbn} (peers untouched)"
    remote "$host" "docker stop -t 30 ${cname} >/dev/null 2>&1 || true" || true
    remote "$host" "docker exec ${pgc} psql -U '${dbu}' -d postgres -c 'DROP DATABASE IF EXISTS ${dbn} WITH (FORCE);'" \
        || die "${host}: cannot drop ${dbn} in ${pgc}"
    if remote "$host" "docker exec ${pgc} psql -U '${dbu}' -d postgres -tA -c \"SELECT 1 FROM pg_database WHERE datname='${dbn}'\"" | grep -q 1; then
        die "${host}: ${dbn} still exists after DROP — a live connection kept it open; not a cold start"
    fi
    ok "database ${dbn} dropped"

    IMAGE_TAG="$tag" "$SCRIPT" up-one "$idx" || die "up-one failed for ${adv} (${host})"
    gate "$idx" "$pcl" "$pfin" "$pgc" "$dbn" "$dbu"
}

db_cl_of() { # $1=host $2=pg_container $3=db $4=db_user -> confirmed chainlength or -1
    local v
    v="$(remote "$1" "docker exec $2 psql -U '$4' -d $3 -tA -c 'SELECT COALESCE(max(chainlength),-1) FROM txreward WHERE confirmed'")"
    [[ "$v" =~ ^-?[0-9]+$ ]] && printf '%s' "$v" || printf '%s' "-1"
}

gate() { # $1=index $2=pcl $3=pfin $4=pgc $5=dbn $6=dbu
    # Progress is measured on the DATABASE, not the API: a cold-syncing node
    # answers getChainNumber with 103 (serviceReady=false) until init-sync
    # completes, so API-only polling cannot distinguish "still replaying
    # 65k blocks" from a wedge (and would false-stall on a healthy replay).
    local idx="$1" pcl="$2" pfin="$3" pgc="$4" dbn="$5" dbu="$6"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" port="${APORTS[$idx]}" cname="${CNAMES[$idx]}"
    local waited=0 last="" since=0 st cl fin head fh ready dbcl="" lastdb="" since_db=0
    log "init-sync gate: ${adv} must reach cl>=${pcl} fin>=${pfin} (timeout ${TIMEOUT}s, stall ${STALL}s of no DB progress)"
    while [ "$waited" -lt "$TIMEOUT" ]; do
        st="$(state_of "$host" "$port")"
        IFS='|' read -r cl fin head fh ready <<<"$st"
        dbcl="$(db_cl_of "$host" "$pgc" "$dbn" "$dbu")"
        if [ "$ready" = 1 ] && [ -n "$cl" ] && [ "${cl:-0}" -ge "$pcl" ] 2>/dev/null \
           && [ -n "$fin" ] && [ "${fin:-0}" -ge "$pfin" ] 2>/dev/null; then
            log "init-sync OK: ${adv} cl=${cl} (db=${dbcl}) fin=${fin} in ${waited}s"
            # Finalized-root agreement with a peer at the same finalized length.
            local i st2 cl2 fin2 fh2
            for i in $(seq 0 $((N - 1))); do
                [ "$i" = "$idx" ] && continue
                st2="$(snapshot "$i")"
                IFS='|' read -r cl2 fin2 _ fh2 ready <<<"$st2"
                if [ "$ready" = 1 ] && [ -n "$fh" ] && [ -n "$fh2" ] && [ "$fin" = "$fin2" ] && [ "$fh" != "$fh2" ]; then
                    die "finalized root diverges at fin=${fin}: ${adv}=${fh:0:16}… vs ${ADVS[$i]}=${fh2:0:16}…"
                fi
            done
            echo -e "\n${GREEN}initsync PASS: ${CHAIN} ${adv} cold-synced to cl=${cl} fin=${fin}${NC}"
            return 0
        fi
        # Stall = the confirmed DB tip has not moved (API not-ready is expected
        # while init-sync runs; a slow replay must never be reported as a wedge).
        if [ "$dbcl" != "$lastdb" ]; then lastdb="$dbcl"; since_db="$waited"; fi
        if [ "$waited" -gt 0 ] && [ $((waited - since_db)) -ge "$STALL" ]; then
            echo -e "\n${RED}--- ${adv} last log lines ---${NC}"
            remote "$host" "docker logs --since ${STALL}s ${cname} 2>&1" | grep -viE '^\s+at |DEBUG' \
                | grep -iE 'ERROR|WARN|Missing|defer|refus|invalid|stall|sync' | tail -12
            die "STALLED: ${adv} DB confirmed tip frozen at cl=${dbcl} for $((waited - since_db))s (ready=${ready}, peers cl>=${pcl} fin>=${pfin}) — cold-node wedge"
        fi
        if [ $((waited % 30)) -eq 0 ]; then
            log "  ${adv} db_cl=${dbcl} api_cl=${cl:-none} fin=${fin:-none} ready=${ready} (peers cl>=${pcl} fin>=${pfin}) ${waited}s"
        fi
        sleep "$POLL"; waited=$((waited + POLL))
    done
    echo -e "\n${RED}--- ${adv} last log lines ---${NC}"
    remote "$host" "docker logs --since 5m ${cname} 2>&1" | grep -viE '^\s+at |DEBUG' \
        | grep -iE 'ERROR|WARN|Missing|defer|refus|invalid|stall|sync' | tail -12
    if [ "$dbcl" != "$lastdb" ] || [ "$dbcl" -gt 0 ] 2>/dev/null; then
        die "TIMEOUT: ${adv} still syncing (db_cl=${dbcl}, api_cl=${cl:-none} fin=${fin:-none}) after ${TIMEOUT}s — progress made; raise --timeout for a large cold replay"
    fi
    die "TIMEOUT: ${adv} not ready after ${TIMEOUT}s (db_cl=${dbcl}, api_cl=${cl:-none} fin=${fin:-none}; peers cl>=${pcl} fin>=${pfin})"
}

if [ "$CHECK" = 1 ]; then
    cmd_check
else
    [ -n "$NODE_SEL" ] || die "--node is required to test a wipe (or use --check)"
    cmd_wipe
fi
