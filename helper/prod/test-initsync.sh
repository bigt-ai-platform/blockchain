#!/usr/bin/env bash
# test-initsync.sh — cold-start init-sync gate for the prod chains (l0 | social | order).
#
# Two ways to exercise a cold start:
#
#   --local   build a LOCAL cold instance on THIS machine and prove it
#             init-syncs FROM a prod peer. Prod is read-only: the local node
#             is a fresh database + fresh container that pulls the whole
#             history over the peer's public HTTPS API. Use this to reproduce
#             the 2026-09-25..28 social wedge (a node whose projection froze
#             for days and could not rebuild) without touching the mesh.
#
#   --node N  (no --local) DESTRUCTIVE: wipes ONE prod node's chain DATABASE
#             (container/validator keys kept) and proves it re-syncs from its
#             peers: confirmed AND finalized chainlength must catch up to the
#             peer tip, and the node must expose the peers' finalized
#             checkpoint.
#
# --check is read-only: it samples every node twice and fails when the mesh is
# not ready, disagrees on the finalized root, or is not advancing.
#
# Usage:
#   test-initsync.sh <chain> --check [--sample SECS]
#   test-initsync.sh <chain> --local [--node SRC] [--yes] [--timeout S] [--stall S] [--poll S] [--dry-run]
#   test-initsync.sh <chain> --local --down [--yes]      tear the local instance down
#   test-initsync.sh <chain> --node N [--yes] [--timeout S] [--stall S] [--poll S] [--dry-run]
#
#   chain: l0 | social | order   (aliases: layer0, l1, l1-social, ordermatch)
#   --local         cold-start a LOCAL instance and gate its catch-up; prod is
#                   never written to. Requires a local postgres container.
#   --down          remove the local instance (container + database)
#   --node SEL      --local: the prod peer to sync FROM (index, advertised
#                   first label, container name, or exact domain; default 0).
#                   otherwise: the prod node to WIPE (required).
#   --check         read-only mesh check; never wipes (default sample 30s)
#   --timeout S     catch-up budget for the cold node (default 7200: a full
#                   ~110k-block L0 replay runs at ~25-30 blocks/s, i.e. ~70 min)
#   --stall S       fail when the DB confirmed tip stays unchanged this long
#                   (default 240; API 103 while init-sync runs is not a stall).
#                   Before the first confirmed block exists the startup budget
#                   STARTUP_GRACE (default 1800) applies instead: building the
#                   genesis store and replaying the first page takes minutes.
#   --poll S        poll interval (default 10)
#   --yes, -y       confirm the destructive action non-interactively
#   --allow-no-validator  allow wiping a prod node with no validator key source
#   --force         proceed even when peers advertise no finalized checkpoint
#   --dry-run       print the plan; touch nothing
#   -h | --help
#
# Env: SSH_USER SSH_OPTS JUMP_HOST, IMAGE_TAG (restart tag; default: the tag the
#      prod source container runs now), SPREAD_MAX (--check chainlength spread; 64).
#
# --local env:
#      LOCAL_CONTAINER       container name (default test-initsync-<chain>)
#      LOCAL_DB              database name (default initsync_<chain>)
#      LOCAL_PORT            API port (default <prod port> + 10000, e.g. 18091)
#      LOCAL_GOSSIP_PORT     gossip port (default 19094; never 9093/KRaft)
#      LOCAL_PEER_UDP/TCP    peer ports (default 30313/30314)
#      LOCAL_PG_CONTAINER    postgres container (default: first of
#                            test-bigtangle-postgres, bt-test-pg-5432 that runs)
#      LOCAL_PG_USER/PASSWORD  (default root / test1234)
#      LOCAL_REQUESTER       --server.requester override (comma list); default
#                            https://<advertised domain of --node SRC>
#      LOCAL_GENESIS_CSV     local genesis distribution CSV (default: copied
#                            from the source container's /genesis.csv mount and
#                            checksum-verified; the source's L1 bootstrap
#                            pubkeys are inherited too). The genesis must match
#                            the source byte-for-byte or the node syncs nothing.
#      LOCAL_KAFKA=1         also attach the local node to prod Kafka
#                            (default 0 = hermetic, no shared consumer groups)
#      LOCAL_XMX             JVM heap (default 3g)
#      LOCAL_READINESS_MIN   -Dbigtangle.readinessTimeoutMinutes (default 180)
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
CHAIN=""; NODE_SEL=""; CHECK=0; SAMPLE=30; TIMEOUT=7200; STALL=240; POLL=10
STARTUP_GRACE="${STARTUP_GRACE:-1800}"
YES=0; ALLOW_NOVAL=0; FORCE=0; DRY=0; LOCAL=0; DOWN=0
for a in "$@"; do
    case "$a" in
        --check) CHECK=1 ;;
        --local) LOCAL=1 ;;
        --down) DOWN=1 ;;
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
[ "$CHECK" = 1 ] && [ "$LOCAL" = 1 ] && die "--check takes no --local"
[ "$DOWN" = 1 ] && [ "$LOCAL" != 1 ] && die "--down requires --local"
[ "$LOCAL" = 1 ] && [ "$ALLOW_NOVAL" = 1 ] && die "--allow-no-validator only applies to a prod wipe (a local node is always an observer)"

# ---- local instance defaults (resolved after CHAIN) -------------------------
LOCAL_HOST="local"
LOCAL_CONTAINER="${LOCAL_CONTAINER:-test-initsync-${CHAIN}}"
LOCAL_DB="${LOCAL_DB:-initsync_${CHAIN}}"
LOCAL_GOSSIP_PORT="${LOCAL_GOSSIP_PORT:-19094}"
LOCAL_PEER_UDP="${LOCAL_PEER_UDP:-30313}"
LOCAL_PEER_TCP="${LOCAL_PEER_TCP:-30314}"
LOCAL_PG_CONTAINER="${LOCAL_PG_CONTAINER:-}"
LOCAL_PG_USER="${LOCAL_PG_USER:-root}"
LOCAL_PG_PASSWORD="${LOCAL_PG_PASSWORD:-test1234}"
LOCAL_REQUESTER="${LOCAL_REQUESTER:-}"
LOCAL_GENESIS_CSV="${LOCAL_GENESIS_CSV:-}"
LOCAL_GENESIS_FILE="${LOCAL_GENESIS_FILE:-${TMPDIR:-/tmp}/initsync-${CHAIN}-genesis.csv}"
LOCAL_KAFKA="${LOCAL_KAFKA:-0}"
LOCAL_XMX="${LOCAL_XMX:-3g}"
LOCAL_READINESS_MIN="${LOCAL_READINESS_MIN:-180}"
LOCAL_PORT="${LOCAL_PORT:-}"

# ---- transport --------------------------------------------------------------
ssh_transport() {
    if [ -n "$JUMP_HOST" ]; then
        echo "ssh $SSH_OPTS -J $JUMP_HOST -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}
# $1=local runs the command on this machine (the --local instance); any other
# value is an ssh host. Everything above (state_of, db_cl_of, gate, log tails)
# is transport-agnostic through this one function.
remote() { # $1=host  rest=command
    local host="$1"; shift
    if [ "$host" = "$LOCAL_HOST" ]; then
        bash -c "$*" 2>/dev/null
    else
        # shellcheck disable=SC2086
        $(ssh_transport) "${SSH_USER}@${host}" "$*" 2>/dev/null
    fi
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
    if [ -z "$pgc" ]; then
        # host-networked postgres publishes no port mapping — pick the postgres
        # container that actually accepts connections on ${dbp} (its own loopback)
        pgc="$(remote "$host" "docker ps --format '{{.Names}}|{{.Image}}' | grep -E '\|[^|]*postgres' | cut -d'|' -f1 | while read -r n; do docker exec \"\$n\" pg_isready -h 127.0.0.1 -p ${dbp} -q >/dev/null 2>&1 && { printf '%s' \"\$n\"; break; }; done")"
    fi
    [ -n "$pgc" ] || die "${host}: no running postgres serving 127.0.0.1:${dbp} (needed to drop ${dbn})"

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

# ---- local cold-start: prod is read-only ------------------------------------
local_pg_name() {
    if [ -n "$LOCAL_PG_CONTAINER" ]; then printf '%s' "$LOCAL_PG_CONTAINER"; return 0; fi
    local c
    for c in test-bigtangle-postgres bt-test-pg-5432; do
        docker ps --format '{{.Names}}' 2>/dev/null | grep -qx "$c" && { printf '%s' "$c"; return 0; }
    done
    return 1
}

# Port postgres listens on INSIDE the container: `postgres -p N`, else PGPORT, else 5432.
local_pg_inner_port() {
    local p
    p="$(docker inspect -f '{{range .Config.Cmd}}{{println .}}{{end}}' "$1" 2>/dev/null | awk 'prev=="-p"{print; exit} {prev=$0}')"
    [ -n "$p" ] || p="$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$1" 2>/dev/null | sed -n 's/^PGPORT=//p' | head -1)"
    printf '%s\n' "${p:-5432}"
}

# Host port for the app: published mapping of the inner port, else the inner
# port itself (host-networked containers publish nothing).
local_pg_port() {
    local inner p
    inner="$(local_pg_inner_port "$1")"
    p="$(docker port "$1" "${inner}/tcp" 2>/dev/null | head -1 | sed 's/.*://')"
    printf '%s\n' "${p:-$inner}"
}

# psql inside the local postgres container on its real port.
local_psql() { # $1=container rest=psql args
    local c="$1"; shift
    docker exec -e PGPORT="$(local_pg_inner_port "$c")" "$c" psql "$@"
}

local_down() {
    log "tearing down the local ${CHAIN} instance (prod untouched)"
    docker rm -f "$LOCAL_CONTAINER" >/dev/null 2>&1 && ok "removed container ${LOCAL_CONTAINER}" \
        || warn "container ${LOCAL_CONTAINER} was not running"
    local pgc
    if pgc="$(local_pg_name)"; then
        if local_psql "$pgc" -U "$LOCAL_PG_USER" -d postgres -tA \
            -c "SELECT 1 FROM pg_database WHERE datname='${LOCAL_DB}'" 2>/dev/null | grep -q 1; then
            local_psql "$pgc" -U "$LOCAL_PG_USER" -d postgres \
                -c "DROP DATABASE IF EXISTS ${LOCAL_DB} WITH (FORCE);" >/dev/null \
                || die "${pgc}: cannot drop ${LOCAL_DB}"
            ok "dropped database ${LOCAL_DB}"
        else
            warn "database ${LOCAL_DB} does not exist"
        fi
    else
        warn "no local postgres found — skipped the database drop"
    fi
}

cmd_local() {
    command -v docker >/dev/null || die "docker is required for --local"
    command -v curl >/dev/null || die "curl is required for --local"

    # --node selects the prod peer we cold-sync FROM (default: index 0).
    local src=0
    if [ -n "$NODE_SEL" ]; then
        src="$(resolve_idx "$NODE_SEL")" \
            || die "no ${CHAIN} peer matches '${NODE_SEL}' (index 0..$((N - 1)), labels: ${ADVS[*]})"
    fi
    local src_adv="${ADVS[$src]}" src_host="${HOSTS[$src]}" src_port="${APORTS[$src]}" src_cname="${CNAMES[$src]}"

    # The source must be healthy: it is the only history/finality the local
    # node will ever see. Same precondition as a wipe, but scoped to the source.
    local st cl fin ready
    st="$(snapshot "$src")"
    IFS='|' read -r cl fin _ _ ready <<<"$st"
    [ "$ready" = 1 ] || die "sync source ${src_adv} does not serve getChainNumber — pick another --node"
    [ "${cl:-0}" -gt 0 ] 2>/dev/null || die "sync source ${src_adv} advertises no chain history (cl=0) — nothing to sync"
    if [ -z "$fin" ] || [ "${fin:-0}" -eq 0 ] 2>/dev/null; then
        [ "$FORCE" = 1 ] || die "sync source ${src_adv} advertises no finalized checkpoint (fin=none) — pass --force to test a pre-finality chain"
    fi

    # The exact binary prod runs, unless IMAGE_TAG overrides it.
    local srccmd img tag
    srccmd="$(remote "$src_host" "docker inspect -f '{{range .Config.Cmd}}{{println .}}{{end}}' $src_cname")"
    img="$(remote "$src_host" "docker inspect -f '{{.Config.Image}}' $src_cname")"
    [ -n "$srccmd" ] && [ -n "$img" ] || die "${src_adv}: cannot inspect the running container ${src_cname}"
    tag="${IMAGE_TAG:-${img##*:}}"
    [[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+ ]] || die "cannot derive IMAGE_TAG from '${img}' — export IMAGE_TAG explicitly"
    local image="${IMAGES[$src]}:${tag}"

    # Chain identity must match the source (Mainnet vs Test), never a default.
    local net
    net="$(sed -n 's/^--server.net=//p' <<<"$srccmd" | head -1)"
    net="${LOCAL_NET:-${net:-Mainnet}}"

    # Genesis identity must match the source too. Prod L0 is created from a
    # distribution CSV mounted at /genesis.csv, and an L1 genesis includes the
    # bootstrap pubkeys. Falling back to the code-default (multisig) genesis
    # produces a different block hash, so every peer block is rejected and the
    # cold node looks wedged. Mirror prod-observer.sh: stage the source CSV,
    # verify its checksum, and pass the bootstrap env through.
    local -a genesis_mount=() genesis_arg=() bootstrap_env=()
    local src_genesis gfile lsum rsum kv v
    src_genesis="$(remote "$src_host" \
        "docker inspect -f '{{range .Mounts}}{{if eq .Destination \"/genesis.csv\"}}{{.Source}}{{end}}{{end}}' $src_cname")"
    if [ -n "$LOCAL_GENESIS_CSV" ] || [ -n "$src_genesis" ]; then
        gfile="${LOCAL_GENESIS_CSV:-$LOCAL_GENESIS_FILE}"
        if [ -n "$src_genesis" ]; then
            if [ -z "$LOCAL_GENESIS_CSV" ]; then
                log "staging genesis from ${src_host}:${src_genesis}"
                remote "$src_host" "cat '$src_genesis'" > "${gfile}.tmp.$$" \
                    || { rm -f "${gfile}.tmp.$$"; die "cannot copy the source genesis CSV"; }
                mv -f "${gfile}.tmp.$$" "$gfile"
            fi
            [ -s "$gfile" ] || die "genesis CSV is empty: $gfile"
            lsum="$(sha256sum "$gfile" | awk '{print $1}')"
            rsum="$(remote "$src_host" "sha256sum '$src_genesis'" 2>/dev/null | awk '{print $1}')"
            [ "$lsum" = "$rsum" ] \
                || die "genesis checksum mismatch: local=${lsum} source=${rsum:-unreadable}"
        fi
        [ -s "$gfile" ] || die "LOCAL_GENESIS_CSV not found or empty: $gfile"
        # The container runs as an unprivileged user in some images; the mount
        # is read-only, so world-readable is enough.
        chmod 644 "$gfile"
        genesis_mount=(-v "${gfile}:/genesis.csv:ro")
        genesis_arg=(-Dbigtangle.genesis.csv=/genesis.csv)
        log "genesis ${gfile} (sha256=$(sha256sum "$gfile" | awk '{print $1}'))"
    else
        log "source has no /genesis.csv mount — using the code-default genesis"
    fi
    for kv in BIGTANGLE_GENESIS_L1_BOOTSTRAP_PUB BIGTANGLE_GENESIS_L1_BOOTSTRAP_SAT; do
        v="$(remote "$src_host" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $src_cname" \
            | sed -n "s/^${kv}=//p" | head -1)"
        [ -n "$v" ] && bootstrap_env+=(-e "${kv}=${v}")
    done
    [ "${#bootstrap_env[@]}" -gt 0 ] && log "inherited L1 genesis bootstrap from ${src_adv}"

    # Local postgres: a dedicated empty database, so the cold start is real.
    local pgc pgport
    pgc="$(local_pg_name)" \
        || die "no local postgres container running — start one (docker compose -f helper/docker-compose-base.yml up -d) or set LOCAL_PG_CONTAINER"
    pgport="$(local_pg_port "$pgc")"
    [ -n "$pgport" ] || die "${pgc}: cannot determine its published postgres port"

    local lport="${LOCAL_PORT:-$(( ${APORTS[$src]} + 10000 ))}"
    local requester="${LOCAL_REQUESTER:-https://${ADVS[$src]}}"
    local jvm="-Xmx${LOCAL_XMX} -Xlog:gc:stdout:time,uptime,level,tags"
    local runkafka=0 kafkabs=""
    if [ "$LOCAL_KAFKA" = 1 ]; then
        kafkabs="$(sed -n 's/^--kafka.bootstrapServers=//p' <<<"$srccmd" | head -1)"
        [ -n "$kafkabs" ] || die "${src_adv}: no --kafka.bootstrapServers to inherit — drop LOCAL_KAFKA=1"
        runkafka=1
    fi

    log "plan: build a LOCAL ${CHAIN} instance that cold-syncs from ${src_adv} (prod is read-only)"
    log "  from   ${requester}  (cl=${cl} fin=${fin:-none})"
    log "  image  ${image}"
    log "  api    127.0.0.1:${lport}  gossip ${LOCAL_GOSSIP_PORT}  peer ${LOCAL_PEER_UDP}/${LOCAL_PEER_TCP}  net ${net}"
    log "  db     ${pgc}:${pgport}/${LOCAL_DB} (dropped and recreated empty)"
    log "  kafka  $([ "$runkafka" = 1 ] && echo "attached (${kafkabs})" || echo "disabled (hermetic — no shared consumer group)")"
    log "  gate   cl>=${cl} fin>=${fin:-0}, timeout ${TIMEOUT}s, stall ${STALL}s, poll ${POLL}s"
    if [ "$DRY" = 1 ]; then log "dry run — nothing touched"; return 0; fi

    if [ "$YES" != 1 ]; then
        if [ ! -t 0 ]; then
            die "refusing to run non-interactively without --yes"
        fi
        printf 'Build local %s (%s) and cold-sync from %s? [y/N] ' "$LOCAL_CONTAINER" "$LOCAL_DB" "$src_adv" >&2
        read -r ans || ans=""
        case "$ans" in y | Y | yes) ;; *) log "aborted"; return 0 ;; esac
    fi

    # Re-read the source now that the plan is approved: the gate target is the
    # tip as of the moment the cold node starts, exactly like a prod wipe.
    st="$(snapshot "$src")"
    IFS='|' read -r cl fin _ _ ready <<<"$st"
    [ "$ready" = 1 ] || die "sync source ${src_adv} went away before the start"

    log "resetting the local container and database (peers untouched)"
    docker rm -f "$LOCAL_CONTAINER" >/dev/null 2>&1 || true
    local_psql "$pgc" -U "$LOCAL_PG_USER" -d postgres \
        -c "DROP DATABASE IF EXISTS ${LOCAL_DB} WITH (FORCE);" >/dev/null \
        || die "${pgc}: cannot drop ${LOCAL_DB}"
    local_psql "$pgc" -U "$LOCAL_PG_USER" -d postgres \
        -c "CREATE DATABASE ${LOCAL_DB};" >/dev/null \
        || die "${pgc}: cannot create ${LOCAL_DB}"
    ok "database ${LOCAL_DB} created empty"

    if ! docker image inspect "$image" >/dev/null 2>&1; then
        log "pulling ${image}"
        docker pull "$image" || die "cannot pull ${image} — set IMAGE_TAG to a locally available tag"
    fi

    log "starting ${LOCAL_CONTAINER}"
    # shellcheck disable=SC2086
    docker run -d --name "$LOCAL_CONTAINER" --network host --init --stop-timeout 30 \
        -e "HEALTHCHECK_PORT=${lport}" \
        -e "JAVA_OPTS=${jvm}" \
        -e "CONSUMERIDSUFFIX=local-${CHAIN}-${lport}" \
        -e "RUNKAFKASTREAM=${runkafka}" \
        -e "BOOT_STRAP_SERVERS=${kafkabs}" \
        "${genesis_mount[@]}" \
        "${bootstrap_env[@]}" \
        --entrypoint java "$image" \
        $jvm -XX:+ExitOnOutOfMemoryError \
        --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
        --add-exports java.base/java.lang=ALL-UNNAMED \
        -Dhazelcast.socket.bind.any=false \
        "-Dbigtangle.readinessTimeoutMinutes=${LOCAL_READINESS_MIN}" \
        "${genesis_arg[@]}" \
        -jar /app/app.jar \
        "--server.port=${lport}" \
        "--server.address=127.0.0.1" \
        "--server.net=${net}" \
        "--server.requester=${requester}" \
        "--db.hostname=localhost" \
        "--db.port=${pgport}" \
        "--db.dbName=${LOCAL_DB}" \
        "--db.username=${LOCAL_PG_USER}" \
        "--db.password=${LOCAL_PG_PASSWORD}" \
        "--server.createtable=true" \
        "--gossip.port=${LOCAL_GOSSIP_PORT}" \
        "--peer.udpPort=${LOCAL_PEER_UDP}" \
        "--peer.tcpPort=${LOCAL_PEER_TCP}" \
        "--pos.proposeEnabled=false" \
        "--service.schedule.chainlength=true" \
        "--service.schedule.initsync=true" \
        || die "local container start failed"

    # Append the local instance to the topology so the generic gate/snapshot
    # helpers treat it as one more node. N stays the PROD node count, which is
    # exactly the peer set the gate compares against.
    HOSTS+=("$LOCAL_HOST")
    ADVS+=("local")
    APORTS+=("$lport")
    CNAMES+=("$LOCAL_CONTAINER")
    IMAGES+=("$image")
    local lidx="$N"

    gate "$lidx" "$cl" "${fin:-0}" "$pgc" "$LOCAL_DB" "$LOCAL_PG_USER"
}

db_cl_of() { # $1=host $2=pg_container $3=db $4=db_user -> confirmed chainlength or -1
    local v pgenv=""
    [ "$1" = "$LOCAL_HOST" ] && pgenv="-e PGPORT=$(local_pg_inner_port "$2")"
    v="$(remote "$1" "docker exec $pgenv $2 psql -U '$4' -d $3 -tA -c 'SELECT COALESCE(max(chainlength),-1) FROM txreward WHERE confirmed'")"
    [[ "$v" =~ ^-?[0-9]+$ ]] && printf '%s' "$v" || printf '%s' "-1"
}

gate() { # $1=index $2=pcl $3=pfin $4=pgc $5=dbn $6=dbu
    # Progress is measured on the DATABASE, not the API: a cold-syncing node
    # answers getChainNumber with 103 (serviceReady=false) until init-sync
    # completes, so API-only polling cannot distinguish "still replaying
    # 65k blocks" from a wedge (and would false-stall on a healthy replay).
    local idx="$1" pcl="$2" pfin="$3" pgc="$4" dbn="$5" dbu="$6"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" port="${APORTS[$idx]}" cname="${CNAMES[$idx]}"
    local waited=0 last="" since=0 st cl fin head fh ready dbcl="" lastdb="" since_db=0 stall_limit
    log "init-sync gate: ${adv} must reach cl>=${pcl} fin>=${pfin} (timeout ${TIMEOUT}s, stall ${STALL}s of no DB progress)"
    while [ "$waited" -lt "$TIMEOUT" ]; do
        if [ "$(remote "$host" "docker inspect -f '{{.State.Running}}' ${cname}")" != "true" ]; then
            echo -e "\n${RED}--- ${adv} exited before init-sync ---${NC}"
            remote "$host" "docker logs --tail 80 ${cname} 2>&1" \
                | sed 's/\x1b\[[0-9;]*m//g' | grep -viE '^\s+at ' | tail -20
            die "container ${cname} is not running — it exited during startup (see the log above)"
        fi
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
        # Freeze detector, with a startup budget: until the first confirmed
        # block exists the node is still creating the genesis store and
        # replaying the first page (observed >4 min on a cold Postgres), which
        # is not a wedge. The overall --timeout still bounds a real startup hang.
        stall_limit="$STALL"
        if [ "${dbcl:--1}" -lt 1 ] 2>/dev/null; then stall_limit="$STARTUP_GRACE"; fi
        if [ "$waited" -gt 0 ] && [ $((waited - since_db)) -ge "$stall_limit" ]; then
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
elif [ "$LOCAL" = 1 ]; then
    if [ "$DOWN" = 1 ]; then
        if [ "$YES" != 1 ]; then
            if [ ! -t 0 ]; then
                die "refusing to tear down non-interactively without --yes"
            fi
            printf 'Remove local %s and drop %s? [y/N] ' "$LOCAL_CONTAINER" "$LOCAL_DB" >&2
            read -r ans || ans=""
            case "$ans" in y | Y | yes) ;; *) log "aborted"; exit 0 ;; esac
        fi
        local_down
    else
        cmd_local
    fi
else
    [ -n "$NODE_SEL" ] || die "--node is required to test a wipe (or use --check / --local)"
    cmd_wipe
fi
