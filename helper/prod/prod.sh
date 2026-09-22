#!/usr/bin/env bash
# prod.sh — deploy the Layer-0 (layer0-server) network, streamed over the
# 2-broker prod Kafka mirror and exposed through the system Caddy.
#
# The node set is the CSV overrides below, so the SAME script drives the
# default 3-node mesh (eu1/eu2/eu3), a 2-node pair, or N nodes — a host may
# appear more than once
# to run co-located L0 processes (each with its own API/gossip/peer port,
# validator key, consumer suffix and database). Nodes exchange blocks through
# the shared Kafka cluster (topics bigtangle-{blocks,transactions,attestations}-L0,
# see helper/prod/kafka/prod-kafka.sh), which is the PRIMARY transport; P2P
# gossip and the peer requester stay as sync/fallback.
#
#   s1001.bigt.ai  85.214.37.95   node eu1  API :8082  https://eu1.bigtangle.org/
#   s2001.bigt.ai  85.215.91.140  node eu2  API :8082  https://eu2.bigtangle.org/
#   s2001.bigt.ai  85.215.91.140  node eu3  API :8083  https://eu3.bigtangle.org/
#
# Caddy terminates TLS (auto Let's Encrypt) and reverse-proxies to each node's
# loopback API. The L0 API binds 0.0.0.0 so nodes reach each other over the
# public IPs (requester/gossip); open each API + gossip/peer port to every
# peer host's IP in the cloud security list. Co-located nodes on one host need
# distinct API ports and distinct gossip/peer ports.
#
# DB: one postgres 16 container per host (`l0eu-pg`, loopback 5441, volume
# /data/l0eu-pg) shared by all co-located nodes on that host; each node uses
# its own DATABASE (layer0 for the first node, layer0eu3 for a second, ...).
#
# Genesis: a fresh database mints the code-default genesis output (the total
# supply to the 2-of-3 ceremony multisig, MainNetParams.genesisPub) when
# GENESIS_CSV is empty (the default). Set GENESIS_CSV to a distribution CSV
# (staged byte-identical on every host) for prodsim-style per-address minting
# instead. After a key-mode reset, fund wallets with
# helper/prod/genesis-payout.sh (see reset.md §6).
#
# Usage:
#   prod.sh up        rolling upgrade: ensure postgres, pull everywhere,
#                     restart one L0 node at a time (index 0 last), wire
#                     Caddy HTTPS, verify each https://<adv> per node
#   prod.sh reset     stop nodes, wipe the L0 databases (fresh genesis), purge the
#                     L0 Kafka topics (stale pre-reset blocks otherwise replay
#                     forever), then up with the latest image (destructive — --yes)
#   prod.sh status    per-host container + API + HTTPS state
#   prod.sh logs [N]  tail node logs (default 50 lines)
#   prod.sh down      stop + remove L0 containers (postgres/data kept)
#   prod.sh up-one IDX  restart ONE node (ensure pg/db, pull image, verify
#                     API; secrets unset locally are reused from the live
#                     container) — rolling-upgrade step used by upgrade.sh
#   prod.sh nodes     list nodes as "idx host advertised api-port container image"
#
# Env overrides:
#   SSH_USER SSH_OPTS JUMP_HOST,
#   L0_HOSTS (default "s1001.bigt.ai,s2001.bigt.ai,s2001.bigt.ai" — eu3 is
#     co-located with eu2 on s2001),
#   L0_ADVERTISED (default "eu1.bigtangle.org,eu2.bigtangle.org,eu3.bigtangle.org",
#     same order),
#   L0_CONSUMERIDSUFFIX (optional CSV parallel to L0_HOSTS overriding the kafka
#     consumerIdSuffix per node; default derives the first DNS label of each
#     L0_ADVERTISED entry, e.g. eu1 from eu1.bigtangle.org). Every node MUST
#     have a distinct suffix: a shared one puts peers in ONE kafka consumer
#     group and partitions are served to a single member, starving the others
#     for votes/blocks (permanent head divergence — see
#     AbstractStreamHandler.getApplicationId).
#   L0_IMAGE (default ghcr.io/bigt-ai-platform/layer0-server), IMAGE_TAG
#     (default: latest numeric GH container tag, auto-detected e.g. 0.6.3;
#     override to pin — never use `latest`),
#   UPGRADE_ORDER (CSV host indices, default reverse order so index 0
#     restarts LAST; e.g. "2,1,0" or "0" for a single node),
#   CONTAINER (default l0-server — a host may repeat in L0_HOSTS to run N
#     co-located L0 nodes; give each a distinct name via L0_CONTAINERS),
#   L0_CONTAINERS (optional CSV parallel to L0_HOSTS naming the docker
#     container per node; default l0-server for the first node on a host,
#     l0-server-<n> for later nodes on the same host),
#   L0_API_PORTS (default "8082,8082,8083"), SERVER_NET (default Mainnet),
#   SERVER_CHAIN (default L0), STORE_DOMAIN (default core),
#   L0_JAVA_OPTS (default -Xmx5028m ...),
#   DB_PORT (default 5441 — loopback on every host), DB_NAME (default layer0),
#   L0_DB_PORTS / L0_DB_NAMES (optional CSVs parallel to L0_HOSTS — needed
#     when a host runs >1 node on ONE postgres: distinct databases, e.g.
#     "layer0,layer0,layer0eu3"), DB_USERNAME DB_PASSWORD (default root/
#     test1234 — override in prod), PG_CONTAINERS (optional per-node pinning
#     like "l0eu-pg,l0eu-pg"),
#   KAFKA_BOOTSTRAP (default the 2 prod mirrors), RUN_KAFKA (default true),
#   L0_PEER_UDP L0_PEER_TCP L0_GOSSIP (default 30317/30318/9195),
#   L0_PEER_UDP_PORTS / L0_PEER_TCP_PORTS / L0_GOSSIP_PORTS (optional CSVs
#     parallel to L0_HOSTS for co-located nodes — each process on a host needs
#     distinct gossip/peer ports),
#   POS_DUTY (default true; requires POS_VALIDATOR_KEY for beacon duties),
#   POS_VALIDATOR_KEYS (optional CSV parallel to L0_HOSTS for a distinct key
#     per node; falls back to POS_VALIDATOR_KEY for all),
#   POS_VALIDATOR_KEYFILES / POS_VALIDATOR_KEY_PASSWORD_FILES (optional CSVs
#     parallel to L0_HOSTS with local password-protected keystore + password
#     files, staged per host — pass.md §5; singular POS_VALIDATOR_KEYFILE /
#     POS_VALIDATOR_KEY_PASSWORD_FILE apply to all nodes; file mode wins over
#     hex, unset values are reused from the live container on restarts),
#   POS_WEAKSUBJECTIVITYCHECKPOINT (optional "epoch:hex-blockhash" finalized
#     floor passed to every node; empty disables the check),
#   BRIDGE_VAULT_PUBKEY (optional L0 vault pubkey; enables bridge peg-in
#     validation), BRIDGE_VAULT_PRIKEY (optional; enables peg-out signing),
#   GENESIS_CSV (default empty = code-default genesis to the ceremony 2-of-3
#     multisig; set to a CSV path for prodsim-style per-address minting, then
#     fund via helper/prod/genesis-payout.sh — see reset.md §6),
#   L0_SEEDS (optional "ip:port,ip:port" requester list; default derived from
#     L0_HOSTS by excluding each node's self), SERVER_APIKEY, JAVA_OPTS.
set -euo pipefail

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i /config/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${PROD_DIR}/../.." && pwd)"

# Default node set is the ACTUAL deployed mesh: eu1 on s1001, eu2 AND eu3
# co-located on s2001. L0_CONTAINERS / L0_DB_NAMES / gossip+peer ports for the
# co-located eu2/eu3 are auto-derived below (l0-server / l0-server-1,
# layer0 / layer0eu3, gossip 9195/9196, peer 30317+30318 / 30417+30418), which
# matches the running deployment. Override L0_HOSTS/L0_ADVERTISED/L0_API_PORTS
# for a 2-node pair or a different N-node mesh.
L0_HOSTS="${L0_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s2001.bigt.ai}"
L0_ADVERTISED="${L0_ADVERTISED:-eu1.bigtangle.org,eu2.bigtangle.org,eu3.bigtangle.org}"
L0_IMAGE="${L0_IMAGE:-ghcr.io/bigt-ai-platform/layer0-server}"
CONTAINER="${CONTAINER:-l0-server}"
L0_CONTAINERS="${L0_CONTAINERS:-}"
# Per-host kafka consumer group suffix (optional CSV parallel to L0_HOSTS).
# Defaults to the first DNS label of the matching L0_ADVERTISED entry.
L0_CONSUMERIDSUFFIX="${L0_CONSUMERIDSUFFIX:-}"
# Per-node L0 API listener ports. 8082 on both hosts; the co-located eu3 on
# s2001 uses 8083 (s1001 keeps 8081 for reg-europa; 30308 on s1001 is taken by
# the legacy bigtangle 0.3.5).
L0_API_PORTS="${L0_API_PORTS:-8082,8082,8083}"
SERVER_NET="${SERVER_NET:-Mainnet}"
SERVER_CHAIN="${SERVER_CHAIN:-L0}"
STORE_DOMAIN="${STORE_DOMAIN:-core}"
# Dedicated postgres per host: loopback 5441 (5432/5433/5434 are used by other
# products on s1001). Override DB_PORT/PG_CONTAINERS when reusing existing pg.
# Co-located nodes on one host share the postgres server but use DISTINCT
# databases — set L0_DB_NAMES parallel to L0_HOSTS for that layout.
DB_PORT="${DB_PORT:-5441}"
DB_NAME="${DB_NAME:-layer0}"
L0_DB_PORTS="${L0_DB_PORTS:-}"
L0_DB_NAMES="${L0_DB_NAMES:-}"
DB_USERNAME="${DB_USERNAME:-root}"
DB_PASSWORD="${DB_PASSWORD:-test1234}"
PG_CONTAINERS="${PG_CONTAINERS:-}"
PG_IMAGE="${PG_IMAGE:-postgres:16}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092}"
RUN_KAFKA="${RUN_KAFKA:-true}"
L0_PEER_UDP="${L0_PEER_UDP:-30317}"
L0_PEER_TCP="${L0_PEER_TCP:-30318}"
L0_GOSSIP="${L0_GOSSIP:-9195}"
L0_PEER_UDP_PORTS="${L0_PEER_UDP_PORTS:-}"
L0_PEER_TCP_PORTS="${L0_PEER_TCP_PORTS:-}"
L0_GOSSIP_PORTS="${L0_GOSSIP_PORTS:-}"
POS_DUTY="${POS_DUTY:-true}"
# Optional weak-subjectivity checkpoint ("epoch:hex-blockhash") pinned on every
# node at startup. Empty disables the check.
POS_WEAKSUBJECTIVITYCHECKPOINT="${POS_WEAKSUBJECTIVITYCHECKPOINT:-}"
CADDY_SITES_DIR="${CADDY_SITES_DIR:-/etc/caddy/Caddyfile.d}"
# Bridge/vault (L0 side): set BRIDGE_VAULT_PUBKEY to validate L0->L1 peg-ins
# that lock to this vault; BRIDGE_VAULT_PRIKEY additionally allows peg-out
# signing on L0. Empty = bridge off.
BRIDGE_VAULT_PUBKEY="${BRIDGE_VAULT_PUBKEY:-}"
BRIDGE_VAULT_PRIKEY="${BRIDGE_VAULT_PRIKEY:-}"
# Genesis distribution CSV (columns: address,pubkey,value). Default empty: a
# fresh DB mints the code-default genesis (total supply to the ceremony 2-of-3
# multisig, MainNetParams.genesisPub); wallets are funded afterwards with
# helper/prod/genesis-payout.sh (see reset.md §6). Set to a CSV path for
# prodsim-style per-address minting instead (see UtilGeneseBlock.createGenesis
# / helper/prod/genesis.sh) — the file must then be byte-identical on every
# node so all derive the same genesis hash. Staged per host at L0_GENESIS_REMOTE.
GENESIS_CSV="${GENESIS_CSV:-}"
L0_GENESIS_REMOTE="${L0_GENESIS_REMOTE:-/data/l0-genesis.csv}"
L0_JAVA_OPTS="${L0_JAVA_OPTS:--Xmx5028m --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED}"

log() { echo "[prod] $*"; }
die() { echo "[prod] FAIL: $*" >&2; exit 1; }

# Latest numeric GH container tag for L0_IMAGE (never `latest`, never `fix-*`).
# Uses the gh CLI when available; falls back to the last known version.
latest_image_tag() {
    local out=""
    if command -v gh >/dev/null 2>&1; then
        out="$(gh api "/orgs/bigt-ai-platform/packages/container/layer0-server/versions?per_page=50" 2>/dev/null | python3 -c '
import sys, json, re
try:
    d = json.load(sys.stdin)
except Exception:
    sys.exit(0)
tags = []
for v in d:
    for t in v.get("metadata", {}).get("container", {}).get("tags") or []:
        if re.fullmatch(r"[0-9]+(\.[0-9]+)*", t):
            tags.append(t)
if tags:
    print(sorted(tags, key=lambda s: [int(x) for x in s.split(".")])[-1])
' 2>/dev/null || true)"
    fi
    if [ -z "$out" ]; then out="0.6.3"; fi
    printf '%s' "$out"
}
# Latest versioned tag at runtime; IMAGE_TAG env override pins a specific one.
IMAGE_TAG="${IMAGE_TAG:-$(latest_image_tag)}"
# Rolling upgrade order (default reverse host index so index 0 restarts LAST).
# Override, e.g. UPGRADE_ORDER="2,1,0" or UPGRADE_ORDER="0".
UPGRADE_ORDER="${UPGRADE_ORDER:-}"

IFS=',' read -ra HOSTS <<< "$L0_HOSTS"
IFS=',' read -ra ADVS <<< "$L0_ADVERTISED"
IFS=',' read -ra APORTS <<< "$L0_API_PORTS"
[ "${#HOSTS[@]}" -ge 1 ] || die "L0_HOSTS is empty"
[ "${#HOSTS[@]}" -eq "${#ADVS[@]}" ] || die "L0_HOSTS (${#HOSTS[@]}) and L0_ADVERTISED (${#ADVS[@]}) must match"
[ "${#HOSTS[@]}" -eq "${#APORTS[@]}" ] || die "L0_HOSTS (${#HOSTS[@]}) and L0_API_PORTS (${#APORTS[@]}) must match"
PGCS=()
if [ -n "$PG_CONTAINERS" ]; then
    IFS=',' read -ra PGCS <<< "$PG_CONTAINERS"
    [ "${#PGCS[@]}" -eq "${#HOSTS[@]}" ] || die "PG_CONTAINERS (${#PGCS[@]}) must match L0_HOSTS (${#HOSTS[@]})"
fi
# Optional per-host validator keys (CSV, same order as L0_HOSTS).
PKEYS=()
if [ -n "${POS_VALIDATOR_KEYS:-}" ]; then
    IFS=',' read -ra PKEYS <<< "$POS_VALIDATOR_KEYS"
    [ "${#PKEYS[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEYS (${#PKEYS[@]}) must match L0_HOSTS (${#HOSTS[@]})"
fi
# Optional per-host validator keystore files + password files (CSV, same
# order as L0_HOSTS; pass.md §5). Singular POS_VALIDATOR_KEYFILE /
# POS_VALIDATOR_KEY_PASSWORD_FILE apply to every node when set.
KEYFILES=()
if [ -n "${POS_VALIDATOR_KEYFILES:-}" ]; then
    IFS=',' read -ra KEYFILES <<< "$POS_VALIDATOR_KEYFILES"
    [ "${#KEYFILES[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEYFILES (${#KEYFILES[@]}) must match L0_HOSTS (${#HOSTS[@]})"
fi
KEYPASSFILES=()
if [ -n "${POS_VALIDATOR_KEY_PASSWORD_FILES:-}" ]; then
    IFS=',' read -ra KEYPASSFILES <<< "$POS_VALIDATOR_KEY_PASSWORD_FILES"
    [ "${#KEYPASSFILES[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEY_PASSWORD_FILES (${#KEYPASSFILES[@]}) must match L0_HOSTS (${#HOSTS[@]})"
fi
CSUFFIX=()
if [ -n "$L0_CONSUMERIDSUFFIX" ]; then
    IFS=',' read -ra CSUFFIX <<< "$L0_CONSUMERIDSUFFIX"
    [ "${#CSUFFIX[@]}" -eq "${#HOSTS[@]}" ] || die "L0_CONSUMERIDSUFFIX (${#CSUFFIX[@]}) must match L0_HOSTS (${#HOSTS[@]})"
fi
# Per-node arrays (CSV, parallel to L0_HOSTS). Empty = derive: a host may run
# N co-located nodes, so the FIRST node on a host keeps the single-value
# defaults and later nodes on the same host auto-derive distinct
# container/gossip/peer/db values.
read_csv() { # $1=varname $2=raw CSV $3=fallback-per-node fn-index marker
    local __n="$1" __raw="$2"
    if [ -n "$__raw" ]; then
        IFS=',' read -ra "$__n" <<< "$__raw"
    else
        eval "$__n=()"
    fi
}
read_csv DBPS "$L0_DB_PORTS"
read_csv DBNS "$L0_DB_NAMES"
read_csv CNAMES "$L0_CONTAINERS"
read_csv GUDP "$L0_PEER_UDP_PORTS"
read_csv GTCP "$L0_PEER_TCP_PORTS"
read_csv GGOSSIP "$L0_GOSSIP_PORTS"
# CSV overrides must be full-length; derivation below only fills EMPTY arrays.
[ "${#DBPS[@]}" -eq 0 ] || [ "${#DBPS[@]}" -eq "${#HOSTS[@]}" ] || die "L0_DB_PORTS (${#DBPS[@]}) must match L0_HOSTS (${#HOSTS[@]})"
[ "${#DBNS[@]}" -eq 0 ] || [ "${#DBNS[@]}" -eq "${#HOSTS[@]}" ] || die "L0_DB_NAMES (${#DBNS[@]}) must match L0_HOSTS (${#HOSTS[@]})"
[ "${#CNAMES[@]}" -eq 0 ] || [ "${#CNAMES[@]}" -eq "${#HOSTS[@]}" ] || die "L0_CONTAINERS (${#CNAMES[@]}) must match L0_HOSTS (${#HOSTS[@]})"
[ "${#GUDP[@]}" -eq 0 ] || [ "${#GUDP[@]}" -eq "${#HOSTS[@]}" ] || die "L0_PEER_UDP_PORTS (${#GUDP[@]}) must match L0_HOSTS (${#HOSTS[@]})"
[ "${#GTCP[@]}" -eq 0 ] || [ "${#GTCP[@]}" -eq "${#HOSTS[@]}" ] || die "L0_PEER_TCP_PORTS (${#GTCP[@]}) must match L0_HOSTS (${#HOSTS[@]})"
[ "${#GGOSSIP[@]}" -eq 0 ] || [ "${#GGOSSIP[@]}" -eq "${#HOSTS[@]}" ] || die "L0_GOSSIP_PORTS (${#GGOSSIP[@]}) must match L0_HOSTS (${#HOSTS[@]})"
for i in "${!HOSTS[@]}"; do
    # first occurrence index of this host (co-located nodes share its postgres
    # server: same db host port, DISTINCT database name)
    fst_host="${HOSTS[$i]}" first_idx=-1
    for ((k2=0;k2<${#HOSTS[@]};k2++)); do
        if [ "${HOSTS[$k2]}" = "$fst_host" ]; then first_idx="$k2"; break; fi
    done
    occ=$(( i - first_idx ))
    if [ -z "${CNAMES[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then CNAMES[$i]="$CONTAINER"; else CNAMES[$i]="${CONTAINER}-${occ}"; fi
    fi
    if [ -z "${GGOSSIP[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then GGOSSIP[$i]="$L0_GOSSIP"; else GGOSSIP[$i]="$((L0_GOSSIP + occ))"; fi
    fi
    if [ -z "${GUDP[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then GUDP[$i]="$L0_PEER_UDP"; else GUDP[$i]="$((L0_PEER_UDP + occ*100))"; fi
    fi
    if [ -z "${GTCP[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then GTCP[$i]="$L0_PEER_TCP"; else GTCP[$i]="$((L0_PEER_TCP + occ*100))"; fi
    fi
    if [ -z "${DBPS[$i]:-}" ]; then
        # co-located nodes share the host postgres: same host port, distinct db
        if [ "$occ" -eq 0 ]; then DBPS[$i]="$DB_PORT"; else DBPS[$i]="${DBPS[$first_idx]}"; fi
    fi
    if [ -z "${DBNS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then DBNS[$i]="$DB_NAME"; else DBNS[$i]="${DB_NAME}${ADVS[$i]%%.*}"; fi
    fi
done
# Every node on the shared broker MUST get a distinct kafka consumerIdSuffix,
# else they join ONE consumer group and partitions are served to a single
# member (broadcast starvation → permanent head divergence, no finality).
# Derive the default and refuse to deploy an ambiguous layout.
declare -A SEEN_CSFX=()
for i in "${!HOSTS[@]}"; do
    local_csfx=""
    if [ "${#CSUFFIX[@]}" -gt 0 ]; then
        local_csfx="${CSUFFIX[$i]}"
    else
        local_csfx="${ADVS[$i]%%.*}"
    fi
    if [ -z "$local_csfx" ]; then
        die "cannot derive kafka consumerIdSuffix for ${HOSTS[$i]} — set L0_CONSUMERIDSUFFIX"
    fi
    if [ -n "${SEEN_CSFX[$local_csfx]:-}" ]; then
        die "duplicate kafka consumerIdSuffix '${local_csfx}' across nodes — every L0 node needs a distinct CONSUMERIDSUFFIX (shared suffix = one kafka consumer group = partition starvation)"
    fi
    SEEN_CSFX[$local_csfx]=1
done

ssh_transport() {
    if [ -n "${JUMP_HOST:-}" ]; then
        echo "ssh $SSH_OPTS -J ${JUMP_HOST} -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}

remote() { # $1=host  rest=command
    local host="$1"; shift
    # shellcheck disable=SC2086
    $(ssh_transport) "${SSH_USER}@${host}" "$*"
}

host_ip() { # $1=hostname → public IP (resolves s1001.bigt.ai -> 85.214.37.95)
    getent hosts "$1" | awk '{print $1; exit}'
}

# Requester / gossip mesh = every peer (excluding self). L0_SEEDS overrides.
# REQUESTER is the full peer list; validator_common excludes SELF at runtime —
# here we derive peers directly so each node points at the other node only.
# Co-located nodes on one host still peer over the host's public IP (each has
# a distinct API port), so a simple index-exclusion works for N>2 as well.
peer_list() { # $1=my-index → requester strings of the other nodes
    local me="$1" out=""
    if [ -n "${L0_SEEDS:-}" ]; then printf '%s' "$L0_SEEDS"; return 0; fi
    for j in "${!HOSTS[@]}"; do
        [ "$j" = "$me" ] && continue
        local ip
        ip="$(host_ip "${HOSTS[$j]}")"
        [ -n "$ip" ] || die "cannot resolve ${HOSTS[$j]}"
        out="${out}${out:+,}http://${ip}:${APORTS[$j]}"
    done
    printf '%s' "$out"
}

peer_ips() { # $1=my-index → "ip:gossip" of the other nodes (gossip.peers)
    local me="$1" out=""
    for j in "${!HOSTS[@]}"; do
        [ "$j" = "$me" ] && continue
        local ip
        ip="$(host_ip "${HOSTS[$j]}")"
        [ -n "$ip" ] || die "cannot resolve ${HOSTS[$j]}"
        out="${out}${out:+,}${ip}:${GGOSSIP[$j]}"
    done
    printf '%s' "$out"
}

# ---- Postgres --------------------------------------------------------------
pg_container_of() { # $1=host-index → pg container name (per-node; shared per host)
    local idx="$1"
    local host="${HOSTS[$idx]}"
    if [ "${#PGCS[@]}" -gt 0 ]; then
        printf '%s' "${PGCS[$idx]}"
        return 0
    fi
    # default: one dedicated pg per host (co-located nodes share it)
    printf '%s' "l0eu-pg"
}

ensure_pg() { # $1=host-index — create dedicated postgres when not pinned
    local idx="$1"
    local host="${HOSTS[$idx]}" pgc dbp
    pgc="$(pg_container_of "$idx")"
    dbp="${DBPS[$idx]}"
    if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '${pgc}'" 2>/dev/null; then
        log "${host}: postgres ${pgc} already running"
        return 0
    fi
    log "${host}: creating postgres ${pgc} on 127.0.0.1:${dbp}"
    remote "$host" "docker rm -f ${pgc} >/dev/null 2>&1 || true"
    remote "$host" "mkdir -p /data/${pgc} && docker run -d --name ${pgc} --restart unless-stopped" \
        "-e POSTGRES_USER='${DB_USERNAME}' -e POSTGRES_PASSWORD='${DB_PASSWORD}' -e POSTGRES_DB='postgres'" \
        "-p 127.0.0.1:${dbp}:5432 -v /data/${pgc}:/var/lib/postgresql/data ${PG_IMAGE} >/dev/null" \
        || die "${host}: cannot start postgres ${pgc}"
    for _ in $(seq 1 20); do
        remote "$host" "docker exec ${pgc} pg_isready -U '${DB_USERNAME}' -h 127.0.0.1 -p 5432 >/dev/null 2>&1" && { log "${host}: postgres ${pgc} ready"; return 0; }
        sleep 2
    done
    die "${host}: postgres ${pgc} not ready"
}

ensure_db() { # $1=host-index — CREATE DATABASE DBNS[i] when absent
    local idx="$1"
    local host="${HOSTS[$idx]}" pgc dbn
    pgc="$(pg_container_of "$idx")"
    dbn="${DBNS[$idx]}"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -tc \"SELECT 1 FROM pg_database WHERE datname='${dbn}'\" | grep -q 1" \
        || remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'CREATE DATABASE ${dbn};'" \
        || die "${host}: cannot create database ${dbn} in ${pgc}"
}

# ---- Caddy -----------------------------------------------------------------
ensure_caddy() { # $1=host $2=advertised $3=api-port
    local host="$1" adv="$2" port="$3" clean
    clean="${adv//./-}"
    if [ -z "$CADDY_SITES_DIR" ]; then
        log "${host}: Caddy step disabled (CADDY_SITES_DIR empty)"
        return 0
    fi
    if ! remote "$host" "command -v caddy >/dev/null 2>&1 && systemctl is-active caddy >/dev/null 2>&1"; then
        log "WARN ${host}: no active system Caddy — leaving ${adv} on plain http://:${port}"
        return 0
    fi
    remote "$host" "cat > ${CADDY_SITES_DIR}/${adv}.caddy <<'EOF'
${adv} {
    reverse_proxy 127.0.0.1:${port}
    header {
        Strict-Transport-Security \"max-age=31536000; includeSubDomains; preload\"
        X-Content-Type-Options \"nosniff\"
        X-Frame-Options \"DENY\"
    }
    log {
        output file /var/log/caddy/${clean}-access.log
    }
}
http://${adv} {
    redir https://${adv}{uri} permanent
}
EOF" || die "${host}: cannot write ${CADDY_SITES_DIR}/${adv}.caddy"
    log "${host}: wrote ${CADDY_SITES_DIR}/${adv}.caddy; reloading Caddy"
    remote "$host" "systemctl reload caddy" || die "${host}: caddy reload failed"
}

# Stage the genesis CSV byte-identical on a host (scp) for a ro mount.
ensure_genesis() { # $1=host
    local host="$1"
    if [ -z "${GENESIS_CSV:-}" ]; then
        log "${host}: genesis distribution disabled (GENESIS_CSV empty)"
        return 1
    fi
    if [ ! -f "$GENESIS_CSV" ]; then
        log "WARN ${host}: genesis CSV not found: ${GENESIS_CSV} — starting with code-default genesis"
        return 1
    fi
    # shellcheck disable=SC2029
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$GENESIS_CSV" "${SSH_USER}@${host}:${L0_GENESIS_REMOTE}" \
        || die "${host}: cannot stage genesis CSV"
    remote "$host" "chmod 644 ${L0_GENESIS_REMOTE}"
    log "${host}: staged ${GENESIS_CSV##*/} -> ${L0_GENESIS_REMOTE}"
}

# ---- Node ------------------------------------------------------------------
# Hazelcast runs STANDALONE per node (all joins disabled in CachingConfig) but
# still binds *:5701 (+auto-increment 5702.. on shared --network host hosts).
# Nothing ever connects remotely (no members/joins), so drop off-loopback TCP
# to the whole range. Idempotent via -C check; reapplied on every `up`.
ensure_hazelcast_firewall() { # $1=host
    local host="$1"
    local fw="iptables -C INPUT -p tcp --dport 5701:5710 ! -i lo -j DROP 2>/dev/null || iptables -I INPUT -p tcp --dport 5701:5710 ! -i lo -j DROP"
    if remote "$host" "$fw" 2>/dev/null; then
        log "${host}: Hazelcast ports 5701-5710 restricted to loopback"
    else
        log "WARN ${host}: iptables Hazelcast rule failed — restrict 5701:5710 manually"
    fi
    # Dual-stack JVMs also bind [::]:5701+ — mirror for IPv6 (best-effort).
    remote "$host" "ip6tables -C INPUT -p tcp --dport 5701:5710 ! -i lo -j DROP 2>/dev/null || ip6tables -I INPUT -p tcp --dport 5701:5710 ! -i lo -j DROP" >/dev/null 2>&1 || true
    # Persist across reboots when distro tooling exists (best-effort).
    remote "$host" "command -v netfilter-persistent >/dev/null && netfilter-persistent save >/dev/null 2>&1 || true" >/dev/null 2>&1 || true
}

# Peer-only firewall for the API + P2P ports. They stay bound to 0.0.0.0
# (peers fetch chain data over the public IP) but only this chain's own
# hosts — resolved once here — plus loopback may connect; everyone else gets
# DROP while public reads go through Caddy. Idempotent via -C checks;
# reapplied on every `up`. $1=host $2=space-separated TCP ports
# $3=space-separated UDP ports.
ensure_peer_firewall() {
    local host="$1" tcp_ports="$2" udp_ports="$3"
    local peer_ips="" h ip rules="" p a
    for h in "${HOSTS[@]}"; do
        ip="$(getent hosts "$h" 2>/dev/null | awk '{print $1}' | head -n 1)"
        [ -n "$ip" ] || continue
        case " $peer_ips " in *" $ip "*) ;; *) peer_ips="$peer_ips $ip" ;; esac
    done
    if [ -z "$peer_ips" ]; then
        log "WARN ${host}: cannot resolve peer IPs — skipping API firewall (fail-open)"
        return 0
    fi
    # NOTE: ACCEPTs are appended (-A) BEFORE the final DROP per port so
    # evaluation order stays accept-then-drop (-I would invert it).
    local proto
    for proto in tcp udp; do
        local ports="$tcp_ports"
        [ "$proto" = udp ] && ports="$udp_ports"
        # shellcheck disable=SC2086
        for p in $ports; do
            # shellcheck disable=SC2086
            for a in $peer_ips; do
                rules="$rules
iptables -C INPUT -p $proto --dport $p -s $a -j ACCEPT 2>/dev/null || iptables -A INPUT -p $proto --dport $p -s $a -j ACCEPT"
            done
            rules="$rules
iptables -C INPUT -p $proto --dport $p ! -i lo -j DROP 2>/dev/null || iptables -A INPUT -p $proto --dport $p ! -i lo -j DROP
ip6tables -C INPUT -p $proto --dport $p ! -i lo -j DROP 2>/dev/null || ip6tables -A INPUT -p $proto --dport $p ! -i lo -j DROP 2>/dev/null || true"
        done
    done
    if remote "$host" "$rules" 2>/dev/null; then
        log "${host}: API/P2P ports restricted to peers (${peer_ips} + loopback)"
    else
        log "WARN ${host}: peer firewall failed"
    fi
    remote "$host" "command -v netfilter-persistent >/dev/null && netfilter-persistent save >/dev/null 2>&1 || true" >/dev/null 2>&1 || true
}

# Rolling upgrade order, one host index per line. Default is reverse index
# order so index 0 — the primary by convention — restarts LAST: at least one
# node keeps serving while each upgraded node must pass its health gate
# before the next is touched. Override with UPGRADE_ORDER, e.g.
# UPGRADE_ORDER="2,1,0", UPGRADE_ORDER="0".
upgrade_order() {
    local o n="${#HOSTS[@]}" i
    if [ -n "${UPGRADE_ORDER:-}" ]; then
        # shellcheck disable=SC2086
        for o in ${UPGRADE_ORDER//,/ }; do
            case "$o" in
                ''|*[!0-9]*)
                    echo "upgrade_order: bad entry '${o}' (want CSV of host indices 0..$((n-1)))" >&2
                    return 1 ;;
            esac
            if [ "$o" -ge "$n" ]; then
                echo "upgrade_order: index ${o} out of range (0..$((n-1)))" >&2
                return 1
            fi
            printf '%s\n' "$o"
        done
        return 0
    fi
    for (( i=n-1; i>=0; i-- )); do printf '%s\n' "$i"; done
}

# Phase 1 of a zero-downtime upgrade: fetch the image on every host BEFORE
# anything restarts (parallel pulls; any failure aborts while everything
# still serves the old version).
pull_all() {
    local i pids="" rc=0 p
    for i in "${!HOSTS[@]}"; do
        remote "${HOSTS[$i]}" "docker pull ${L0_IMAGE}:${IMAGE_TAG} >/dev/null" &
        pids="$pids $!"
    done
    for p in $pids; do wait "$p" || rc=1; done
    [ "$rc" -eq 0 ] || die "image pull failed on at least one host — aborting before any restart"
    log "images pulled on all hosts"
}

start_one() { # $1=host-index
    local idx="$1"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" port="${APORTS[$idx]}" pgc pk csfx
    local cname="${CNAMES[$idx]}" dbp="${DBPS[$idx]}" dbn="${DBNS[$idx]}"
    local gudp="${GUDP[$idx]}" gtcp="${GTCP[$idx]}" ggossip="${GGOSSIP[$idx]}"
    if [ "${#CSUFFIX[@]}" -gt 0 ]; then
        csfx="${CSUFFIX[$idx]}"
    else
        csfx="${adv%%.*}"
    fi
    pgc="$(pg_container_of "$idx")"
    local requester gossip_seeds pos_peers
    requester="$(peer_list "$idx")"
    gossip_seeds="$(peer_ips "$idx")"
    pos_peers="$requester"
    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
    fi
    log "${host} (${adv}): pulling ${L0_IMAGE}:${IMAGE_TAG}"
    remote "$host" "docker pull ${L0_IMAGE}:${IMAGE_TAG} >/dev/null" || die "${host}: image pull failed"
    log "${host} (${adv}): starting ${cname} on 0.0.0.0:${port} (db=${dbn}@${pgc}:${dbp})"
    remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    # Secrets as container env vars, never CLI args (visible in ps).
    local kafka_args=("--server.runKafkaStream=false")
    if [ "$RUN_KAFKA" = "true" ] && [ -n "$KAFKA_BOOTSTRAP" ]; then
        kafka_args=("--server.runKafkaStream=true" "--kafka.bootstrapServers=${KAFKA_BOOTSTRAP}")
    fi
    # Validator key precedence (pass.md §5): explicit keystore file (staged
    # fresh) → live-mount reuse → explicit hex (POS_VALIDATOR_KEYS/KEY) →
    # live hex inheritance. File mode wins over hex whenever it resolves, so
    # a node can never silently come back with a different identity source.
    local keyfile="" keypassfile="" keystore_mount="" keypass_mount=""
    local want_kf="" want_kpf=""
    if [ "${#KEYFILES[@]}" -gt 0 ]; then want_kf="${KEYFILES[$idx]}"; else want_kf="${POS_VALIDATOR_KEYFILE:-}"; fi
    if [ "${#KEYPASSFILES[@]}" -gt 0 ]; then want_kpf="${KEYPASSFILES[$idx]}"; else want_kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"; fi
    if [ -n "$want_kf" ]; then
        [ -n "$want_kpf" ] || die "${host}: keystore file set without password file (POS_VALIDATOR_KEY_PASSWORD_FILE(S))"
        stage_keyfile "$want_kf" "$host" "/data/${cname}-keystore.json"
        stage_keyfile "$want_kpf" "$host" "/data/${cname}-keystore.pass"
        keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
        keystore_mount="-v /data/${cname}-keystore.json:/validator-keystore.json:ro"
        keypass_mount="-v /data/${cname}-keystore.pass:/validator-keystore.pass:ro"
    else
        local m1 m2
        m1="$(inherit_mount /validator-keystore.json "$host" "$cname")"
        m2="$(inherit_mount /validator-keystore.pass "$host" "$cname")"
        if [ -n "$m1" ] && [ -n "$m2" ]; then
            keystore_mount="$m1"; keypass_mount="$m2"
            keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
            log "${host} (${adv}): reusing live keystore mounts"
        fi
    fi
    if [ "${#PKEYS[@]}" -gt 0 ]; then
        pk="${PKEYS[$idx]}"
    else
        pk="${POS_VALIDATOR_KEY:-}"
    fi
    if [ -z "$keyfile" ] && [ -z "$pk" ]; then
        pk="$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY)"
        [ -n "$pk" ] && log "${host} (${adv}): inherited POS_VALIDATOR_KEY from live container"
    fi
    local validator_env=""
    if [ -n "$keyfile" ]; then
        validator_env="-e POS_VALIDATORKEYFILE='${keyfile}' -e POS_VALIDATORKEYPASSWORDFILE='${keypassfile}'"
        log "${host} (${adv}): validator keystore configured (${keyfile})"
    elif [ -n "$pk" ]; then
        validator_env="-e POS_VALIDATOR_KEY='${pk}'"
        if [ "${#PKEYS[@]}" -gt 0 ]; then
            log "${host} (${adv}): validator key #${idx} configured"
        fi
    fi
    # Non-secret settings resolve the same way (explicit env, else live) so
    # a restart reproduces the running config instead of drifting to defaults.
    local server_apikey="${SERVER_APIKEY:-}"
    if [ -z "$server_apikey" ]; then
        server_apikey="$(live_env_value "$host" "$cname" SERVER_APIKEY)"
        [ -n "$server_apikey" ] && log "${host} (${adv}): inherited SERVER_APIKEY from live container"
    fi
    local vault_pub="${BRIDGE_VAULT_PUBKEY:-}" vault_pri="${BRIDGE_VAULT_PRIKEY:-}"
    if [ -z "$vault_pub" ]; then
        vault_pub="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEX)"
        [ -n "$vault_pub" ] && log "${host} (${adv}): inherited bridge vault pubkey from live container"
    fi
    if [ -z "$vault_pri" ]; then
        vault_pri="$(live_env_value "$host" "$cname" BRIDGE_VAULTPRIKEYHEX)"
        [ -n "$vault_pri" ] && log "${host} (${adv}): inherited bridge vault prikey from live container"
    fi
    local wsc="${POS_WEAKSUBJECTIVITYCHECKPOINT:-}"
    if [ -z "$wsc" ]; then
        wsc="$(live_env_value "$host" "$cname" POS_WEAKSUBJECTIVITYCHECKPOINT)"
        [ -n "$wsc" ] && log "${host} (${adv}): inherited weak-subjectivity checkpoint from live container"
    fi
    local bridge_env=""
    if [ -n "$vault_pub" ]; then
        bridge_env="-e BRIDGE_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEX='${vault_pub}'"
        if [ -n "$vault_pri" ]; then
            bridge_env="${bridge_env} -e BRIDGE_VAULTPRIKEYHEX='${vault_pri}'"
        fi
        log "${host} (${adv}): bridge enabled (vault pubkey ${vault_pub:0:16}…)"
    fi
    # Genesis distribution: a chain minted from a per-address CSV needs that
    # file for its WHOLE lifetime, not only when the genesis block is first
    # created — the server calls UtilGeneseBlock.createGenesis at runtime (e.g.
    # for domain/token lookups), so a missing /genesis.csv makes the chain
    # driver fail and fork (non-chain beacon blocks).
    # Stage GENESIS_CSV when given, then mount the staged file whenever it is
    # present on the host so an `up` can never silently drop the mount.
    local genesis_mount="" genesis_arg=""
    ensure_genesis "$host" || true
    if remote "$host" "test -f ${L0_GENESIS_REMOTE}"; then
        genesis_mount="-v ${L0_GENESIS_REMOTE}:/genesis.csv:ro"
        genesis_arg="-Dbigtangle.genesis.csv=/genesis.csv"
        log "${host} (${adv}): genesis distribution mounted from ${L0_GENESIS_REMOTE}"
    fi
    remote "$host" "docker run -d --name ${cname} --network host --restart unless-stopped" \
        "--init --stop-timeout 30" \
        "${validator_env}" \
        "-e CONSUMERIDSUFFIX='${csfx}'" \
        "-e SERVER_APIKEY='${server_apikey}'" \
        "-e POS_WEAKSUBJECTIVITYCHECKPOINT='${wsc}'" \
        "-e HEALTHCHECK_PORT=${port}" \
        "-e JAVA_OPTS='${L0_JAVA_OPTS}'" \
        "${bridge_env}" \
        "${genesis_mount}" \
        "${keystore_mount}" \
        "${keypass_mount}" \
        "--entrypoint java ${L0_IMAGE}:${IMAGE_TAG}" \
        "${L0_JAVA_OPTS} -XX:+ExitOnOutOfMemoryError -Dhazelcast.socket.bind.any=false ${genesis_arg} -jar /app/app.jar" \
        "--server.port=${port}" "--server.address=0.0.0.0" \
        "--server.net=${SERVER_NET}" "--server.chain=${SERVER_CHAIN}" \
        "--store.domain=${STORE_DOMAIN}" \
        "--db.hostname=localhost --db.port=${dbp} --db.dbName=${dbn}" \
        "--db.username=${DB_USERNAME} --db.password=${DB_PASSWORD}" \
        "--server.createtable=true" \
        "${kafka_args[@]}" \
        "--server.requester=${requester}" \
        "--service.schedule.chainlength=true --service.schedule.blockbatch=true" \
        "--service.schedule.microbatch=true --service.schedule.initsync=true" \
        "--peer.udpPort=${gudp} --peer.tcpPort=${gtcp} --gossip.port=${ggossip}" \
        "--gossip.peers=${gossip_seeds}" \
        "--pos.dutyEnabled=${POS_DUTY}" \
        "--pos.gossipPeers=${pos_peers}" \
        ">/dev/null" || die "${host}: container start failed"
    ensure_hazelcast_firewall "$host"
    ensure_peer_firewall "$host" "${port} ${ggossip} ${gtcp}" "${gudp}"
    ensure_caddy "$host" "$adv" "$port"
}

wait_api() { # $1=host $2=adv $3=port $4=cname
    local host="$1" adv="$2" port="$3" cname="$4"
    for _ in $(seq 1 80); do
        if remote "$host" "curl -sf -m 3 http://127.0.0.1:${port}/ >/dev/null 2>&1"; then
            log "${host}: API up"
            if [ -n "$CADDY_SITES_DIR" ]; then
                for __ in $(seq 1 20); do
                    if curl -fsS -m 5 "https://${adv}/" >/dev/null 2>&1; then
                        log "${host}: HTTPS up (https://${adv}/)"
                        return 0
                    fi
                    sleep 3
                done
                log "WARN ${host}: API up but https://${adv}/ not answering (Caddy cert still issuing?)"
            fi
            return 0
        fi
        sleep 3
    done
    die "${host}: API not up — docker logs ${cname}"
}

cmd_up() {
    if [ "$DB_PASSWORD" = "test1234" ]; then
        log "WARN: default DB_PASSWORD in use — override DB_PASSWORD in prod"
    fi
    if [ "${POS_DUTY}" = "true" ] && [ -z "${POS_VALIDATOR_KEY:-}" ]; then
        log "WARN: POS_DUTY=true but POS_VALIDATOR_KEY is unset — node cannot propose/attest"
    fi
    for i in "${!HOSTS[@]}"; do
        ensure_pg "$i"
    done
    for i in "${!HOSTS[@]}"; do
        ensure_db "$i"
    done
    pull_all
    # Rolling restart (index 0 last): at least one node keeps serving while
    # each upgraded node must pass its health gate before the next is
    # touched. Any failure aborts with the remaining hosts still on the old
    # version instead of taking the whole layer down.
    local order i
    order="$(upgrade_order)" || die "bad UPGRADE_ORDER — aborting before any restart"
    # shellcheck disable=SC2086
    for i in $order; do
        start_one "$i"
        wait_api "${HOSTS[$i]}" "${ADVS[$i]}" "${APORTS[$i]}" "${CNAMES[$i]}" \
            || die "${HOSTS[$i]}: upgraded container unhealthy — aborting, remaining hosts still serve the old version"
    done
    cmd_status
}

cmd_status() {
    local rc=0 i host adv port cname st api https
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}" adv="${ADVS[$i]}" port="${APORTS[$i]}" cname="${CNAMES[$i]}"
        st="$(remote "$host" "docker inspect -f '{{.State.Status}}' ${cname} 2>/dev/null" || echo missing)"
        api="down"
        remote "$host" "curl -sf -m 5 http://127.0.0.1:${port}/ >/dev/null 2>&1" && api="up"
        https="-"
        curl -fsS -m 5 "https://${adv}/" >/dev/null 2>&1 && https="up"
        printf '  %-16s %-26s api:%-5s container=%-9s https=%s\n' "$host" "$adv" "127.0.0.1:$port" "$st" "$https"
        [ "$st" = "running" ] && [ "$api" = "up" ] || rc=1
    done
    return "$rc"
}

cmd_logs() { # [N]
    local n="${1:-50}" i host cname
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}" cname="${CNAMES[$i]}"
        echo "===== ${host} ${cname} ====="
        remote "$host" "docker logs --tail=${n} ${cname} 2>&1" || true
    done
}

cmd_down() {
    local i host cname
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}" cname="${CNAMES[$i]}"
        log "${host}: stopping ${cname} (postgres + data kept)"
        remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    done
}

reset_db() { # $1=host-index — wipe the L0 database so the chain restarts fresh
    local idx="$1"
    local host="${HOSTS[$idx]}" pgc cname="${CNAMES[$idx]}" dbn="${DBNS[$idx]}"
    pgc="$(pg_container_of "$idx")"
    log "${host}: stopping ${cname}"
    remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    if [ "${#PGCS[@]}" -eq 0 ]; then
        # Dedicated postgres created by this script: drop the container and
        # wipe its data dir; ensure_pg/up recreate both on next boot.
        log "${host}: wiping dedicated postgres ${pgc} (container + /data/${pgc})"
        remote "$host" "docker rm -f ${pgc} >/dev/null 2>&1 || true"
        remote "$host" "rm -rf /data/${pgc}" || die "${host}: cannot wipe /data/${pgc}"
    else
        # Pinned/external postgres: leave the server alone, drop + recreate DB.
        log "${host}: dropping + recreating database ${dbn} in ${pgc}"
        remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'DROP DATABASE IF EXISTS ${dbn};'" \
            || die "${host}: cannot drop database ${dbn}"
        ensure_db "$idx"
    fi
}

# Delete + recreate this chain's Kafka topics so pre-reset blocks (the mirror
# retains data forever, retention.ms=-1) cannot replay on the fresh chain. The
# L0 nodes are already stopped when this runs; only SERVER_CHAIN topics are
# touched, so a co-located L1 (SOCIAL) keeps its log and committed offsets.
purge_kafka() {
    if [ "$RUN_KAFKA" != "true" ]; then
        log "Kafka purge skipped (RUN_KAFKA=${RUN_KAFKA})"
        return 0
    fi
    local script="${PROD_DIR}/kafka/prod-kafka.sh"
    if [ ! -x "$script" ]; then
        log "WARN: ${script} not found — skipping Kafka purge (stale pre-reset blocks may replay)"
        return 0
    fi
    log "purging Kafka topics for chain ${SERVER_CHAIN} (drops pre-reset blocks that would otherwise replay forever)"
    KAFKA_CHAINS="${SERVER_CHAIN}" "$script" purge \
        || log "WARN: Kafka purge failed — continuing (nodes will replay stale pre-reset blocks)"
}

cmd_reset() {
    local yes=false
    [ "${1:-}" = "--yes" ] && yes=true
    if [ "$yes" = false ]; then
        if [ ! -t 0 ]; then
            die "reset wipes the L0 databases (fresh genesis to the ceremony multisig — fund wallets afterwards with genesis-payout.sh, then re-stake); pass --yes to confirm non-interactively"
        fi
        printf 'Wipe L0 databases on %s and redeploy? [y/N] ' "${HOSTS[*]}" >&2
        read -r ans
        case "$ans" in
            y | Y | yes) ;;
            *) log "reset aborted"; return 0 ;;
        esac
    fi
    for i in "${!HOSTS[@]}"; do
        reset_db "$i"
    done
    purge_kafka
    log "databases reset; redeploying with ${L0_IMAGE}:${IMAGE_TAG}"
    cmd_up
}

# One live-container value (deploy/upgrade separation: anything the operator
# left unset is reused from the running container, so restarts never need
# secrets on the workstation). $1=host $2=container $3=env-name → value/empty.
live_env_value() {
    remote "$1" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $2 2>/dev/null" | sed -n "s/^$3=//p" | head -n 1
}

# One bind-mount of the live container, re-applied when the operator did not
# stage a new file (keystore upgrades stay secretless). $1=container-dest
# $2=host $3=container → "-v src:dst:mode" or empty.
inherit_mount() {
    remote "$2" "docker inspect -f '{{range .Mounts}}{{println .Source .Destination .Mode}}{{end}}' $3 2>/dev/null" \
        | awk -v dst="$1" '$2 == dst {print "-v " $1 ":" $2 ":" $3; exit}'
}

# Stage a local key file onto a host for a read-only container mount
# (owner = container UID, mode 400 — host root can still read it, which is
# the documented boundary in pass.md). $1=local $2=host $3=remote-path.
stage_keyfile() {
    [ -f "$1" ] || die "key file not found: $1"
    # shellcheck disable=SC2029
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$1" "${SSH_USER}@${2}:${3}" \
        || die "$2: cannot stage $1"
    remote "$2" "chown 10001:10001 '${3}' && chmod 400 '${3}'" \
        || die "$2: cannot protect $3"
    log "$2: staged ${1##*/} -> $3 (uid 10001, mode 400)"
}

cmd_nodes() {
    local i
    for i in "${!HOSTS[@]}"; do
        printf '%s %s %s %s %s %s\n' "$i" "${HOSTS[$i]}" "${ADVS[$i]}" "${APORTS[$i]}" "${CNAMES[$i]}" "${L0_IMAGE}"
    done
}

cmd_up_one() { # $1=node index — single-node rolling-upgrade step (no DB wipe)
    local idx="${1:-}"
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "up-one requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
    ensure_pg "$idx"
    ensure_db "$idx"
    start_one "$idx"
    wait_api "${HOSTS[$idx]}" "${ADVS[$idx]}" "${APORTS[$idx]}" "${CNAMES[$idx]}"
}

usage() { awk 'NR>=2 && /^set -euo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; }

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    reset) shift; cmd_reset "$@" ;;
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "$@" ;;
    down) shift; cmd_down "$@" ;;
    up-one) shift; cmd_up_one "$@" ;;
    nodes) shift; cmd_nodes "$@" ;;
    *) usage; exit 1 ;;
esac
