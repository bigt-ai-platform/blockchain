#!/usr/bin/env bash
# prod-order.sh — deploy l1-order-server on s1001 + s2001 (bigt.ai).
#
# One container per host (--network host), each with its own ordermatch-chain
# database on the host's local postgres. The instances sync cross-layer via
# the local L0 requester and stream via the 3 prod Kafka mirrors:
#   kafkaeu1.bigtangle.org, kafkaeu2.bigtangle.org, kafkahk1.bigtangle.org.
#
# Public API per host (DNS A records): Caddy terminates TLS on 80/443 and
# reverse-proxies to the local server bound on 127.0.0.1:ORDER_PORT:
#   s1001.bigt.ai  →  https://ordereu1.bigtangle.org/ (:8086)
#   s2001.bigt.ai  →  https://ordereu2.bigtangle.org/ (:8086)
#   s1001.bigt.ai  →  https://ordereu3.bigtangle.org/ (:8087)
# A host may appear more than once in ORDER_HOSTS to run co-located ORDER
# processes (each with its own API port, container, database, P2P ports,
# validator key and consumer suffix) — e.g. a 3rd instance on s1001:
#   ORDER_HOSTS="s1001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai"
#   ORDER_ADVERTISED="ordereu1.bigtangle.org,ordereu2.bigtangle.org,ordereu3.bigtangle.org"
#   (ports/containers/databases/P2P ports for the co-located node auto-derive
#   unless pinned via the ORDER_*_PORTS / ORDER_CONTAINERS / ORDER_DB_NAMES
#   CSVs below).
# Requires the system Caddy on each host (main Caddyfile imports
# Caddyfile.d/*.caddy, reload via `systemctl reload caddy`).
#
# Keys & funds (all under /home/jcui/keys/validators — never commit, never log):
#   Validators (one seed per host, POS_VALIDATOR_KEYS parallel to ORDER_HOSTS):
#     ordermatch-0.env (s1001) + ordermatch-1.env (s2001), each holding
#     POS_VALIDATOR_KEY / VALIDATOR_PUBKEY / PUBKEY_HASH / ADDRESS.
#   Bridge + API (issuance-order.env): BRIDGE_ISSUANCE_PUBKEY /
#     BRIDGE_ISSUANCE_PRIKEY (mint signer for chainId ordermatch peg-ins) and
#     SERVER_APIKEY (guards the PoS endpoints on both nodes).
#   Example deploy:
#     k=/home/jcui/keys/validators
#     export POS_VALIDATOR_KEYS="$(grep -h ^POS_VALIDATOR_KEY= $k/ordermatch-0.env $k/ordermatch-1.env | cut -d= -f2 | paste -sd, -)"
#     set -a; . $k/issuance-order.env; set +a
#     BRIDGE_VAULT_PUBKEY=<L0 vault pubkey> prod-order.sh up
#   Funds for the peg-in → stake flow live in the exported PQ wallets
#     /home/jcui/keys/validators/v1.json (+ v2.json) — the order analog of the
#     prod-social-fund.sh flow (split → pegin for chainId ordermatch →
#     stake/activate on https://ordereu1.bigtangle.org /
#     https://ordereu2.bigtangle.org).
#   NOTE: older helpers still default to the pre-move path /home/jcui/validators
#   (e.g. prod-social-fund.sh WALLET); override with
#   WALLET=/home/jcui/keys/validators/v1.json until they are updated.
#
# Usage:
#   prod-order.sh up        rolling upgrade: pull everywhere, restart one host
#                             at a time (index 0 last), verify API per host
#   prod-order.sh reset     stop nodes, DROP the ordermatch databases (fresh genesis),
#                           purge the ordermatch Kafka topics, then up (destructive — --yes)
#   prod-order.sh status    container state + API health per host
#   prod-order.sh logs [N]  tail container logs (default 50 lines)
#   prod-order.sh down      stop + remove containers (databases kept)
#   prod-order.sh resync NODE  resync ONE node from its peers (targeted — the other
#                           nodes are untouched): remove that node's container, DROP
#                           only that node's database, restart it, and let
#                           initsync/SyncBlockService rebuild from the requester
#                           peers. Use when a single node forked/wedged and the
#                           others are healthy. NODE = advertised label (ordereu3),
#                           database (ordermatch_ordereu3) or container
#                           (l1-order-server-2).
#   prod-order.sh up-one IDX  restart ONE node (pull image, ensure DB, verify
#                           API — no DB wipe; secrets unset locally are
#                           reused from the live container) — rolling-upgrade
#                           step used by upgrade.sh
#   prod-order.sh nodes       list nodes as "idx host advertised api-port container image"
#
# Genesis funding (the PoS bootstrap): a fresh ordermatch chain mints the
# code-default genesis to the ceremony multisig, which cannot pay the
# validator stake — and validators cannot be paid before the chain produces
# blocks (payout needs finality, finality needs validators). Set
# ORDER_GENESIS_CSV to a distribution CSV (address,pubkey,value — staged
# byte-identical on every host, like prod.sh GENESIS_CSV) so the genesis
# mints directly to the validator/issuance wallets; then stake+activate
# (validator_common.sh phase_stake flow). ORDER is at cl=0 until its
# validators are staked.
#
# Env overrides:
#   SSH_USER SSH_OPTS JUMP_HOST, ORDER_HOSTS (default
#     "s1001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai" — ordereu3 co-located on
#     s1001), ORDER_ADVERTISED (default "ordereu1.bigtangle.org,
#     ordereu2.bigtangle.org,ordereu3.bigtangle.org", same order as ORDER_HOSTS),
#   ORDER_IMAGE (default ghcr.io/bigt-ai-platform/l1-order-server),
#   IMAGE_TAG (REQUIRED: pin an explicit immutable version, e.g. IMAGE_TAG=0.6.20 —
#     never `latest`),
#   POS_VALIDATOR_KEYFILES / POS_VALIDATOR_KEY_PASSWORD_FILES (optional CSVs
#     parallel to ORDER_HOSTS with local password-protected keystore +
#     password files, staged per host — pass.md §5; file mode wins over hex,
#     unset values are reused from the live container on restarts),
#   ORDER_PORT (default 8086), ORDER_BIND (default 0.0.0.0 — peers fetch
#   chain data cross-host via the requester list, so the API must listen on all
#   interfaces; 127.0.0.1 breaks cross-host sync. Because of this, Caddy TLS +
#   firewall + SERVER_APIKEY are mandatory on Mainnet — plain HTTP is refused
#   unless ALLOW_PLAIN_HTTP=true),
#   ORDER_PORTS (optional CSV parallel to ORDER_HOSTS pinning the API port per
#     node; default derives 8086 for the first node on a host, 8086+N for
#     later co-located nodes on the same host),
#   ORDER_CONTAINERS (optional CSV parallel to ORDER_HOSTS naming the docker
#     container per node; default l1-order-server for the first node on a
#     host, l1-order-server-<n> for later co-located nodes),
#   ORDER_DB_NAMES (optional CSV parallel to ORDER_HOSTS; default ordermatch
#     for the first node on a host, ordermatch_<adv-label> for later ones —
#     co-located nodes share the host postgres but need DISTINCT databases),
#   ORDER_PEER_UDP / ORDER_PEER_TCP / ORDER_GOSSIP (default 30517/30518/9295 —
#     MUST NOT collide with the L0 (30317/30318/9195…) or SOCIAL (30303)
#     P2P ports on the same host; the old default (unset → 30303) crash-looped
#     every order node with BindException),
#   ORDER_PEER_UDP_PORTS / ORDER_PEER_TCP_PORTS / ORDER_GOSSIP_PORTS (optional
#     CSVs parallel to ORDER_HOSTS for co-located nodes),
#   CADDY_SITES_DIR (default /etc/caddy/Caddyfile.d — where per-domain site
#   files are dropped; empty disables the Caddy step),
#   SERVER_NET (default Mainnet), DB_NAME (default ordermatch — matches the
#     yml default; keep explicit so a future chain on the same postgres cannot
#     collide), DB_PORT (default 5432),
#   DB_USERNAME DB_PASSWORD (default root/test1234 — WARN-only on Mainnet
#     (host-local postgres, not remotely exploitable); passed to the app as a
#     container env var, never a CLI arg),
#   PG_CONTAINERS (optional comma list parallel to ORDER_HOSTS pinning the
#     postgres container per host; default auto-detects the first postgres
#     container, which is unreliable on shared hosts),
#   L0_REQUESTER (optional override — by default each node's requester is the
#     OTHER ORDER NODES (peer_list), which is what SyncBlockService needs; do
#     NOT point it at an L0 server or the node syncs the L0 chain),
#   ORDER_CONSUMERIDSUFFIX (optional CSV parallel to ORDER_HOSTS overriding
#     the kafka consumerIdSuffix per node; default derives the first DNS label
#     of each ORDER_ADVERTISED entry, e.g. ordereu1 from ordereu1.bigtangle.org),
#   READINESS_TIMEOUT_MINUTES (default 3 — -Dbigtangle.readinessTimeoutMinutes),
#   ORDER_GENESIS_CSV (optional distribution CSV staged to every host and
#     mounted at /genesis.csv — a fresh DB then mints per-address instead of
#     the ceremony multisig; REQUIRED for the PoS bootstrap, see header),
#   ORDER_GENESIS_REMOTE (default /data/order-genesis.csv — staged CSV path),
#   ORDER_KAFKA_CHAINS (default ordermatch — KAFKA_CHAINS for the purge step),
#   RUN_KAFKA (default true — set false to skip the Kafka purge on reset),
#   KAFKA_BOOTSTRAP (default the 3 prod mirrors), SERVER_APIKEY, JAVA_OPTS.
#   UPGRADE_ORDER (CSV host indices, default reverse order so index 0
#     restarts LAST; e.g. "1,0" or "0" for a single node).
#   Launch gates (fail-closed on Mainnet unless noted; each accepts an explicit
#   opt-out for test/emergency use): IMAGE_TAG (required, no default),
#   ALLOW_NO_APIKEY, ALLOW_NO_VALIDATOR (resync), ALLOW_PLAIN_HTTP,
#   ALLOW_KAFKA_PURGE_SKIP, ALLOW_SINGLE_HOST_QUORUM,
#   ORDER_GENESIS_EXPECTED_SHA256 (optional pinned genesis checksum).
#   DB_PASSWORD default is WARN-only (host-local postgres).
set -euo pipefail

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"

# Default node set is the ACTUAL deployed order mesh (5 nodes):
#   eu1, eu3, eu4 on s1001   eu2, eu5 on s2001
# The co-located containers, API ports and P2P ports are pinned below because
# the generic auto-derivation would not reproduce the running deployment:
# eu3 is the SECOND l1-order-server-2 container on s1001 (occ 2) but uses the
# occ-1 API port, and eu4 mixes an occ-2 API port with the occ-1 container and
# occ-4 peer UDP/TCP. eu3 and eu4 also share gossip 9297 on s1001 — a
# pre-existing clash kept here for fidelity; fixing it needs a coordinated
# re-roll of all five nodes. Override for a different N-node mesh.
ORDER_HOSTS="${ORDER_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai,s1001.bigt.ai,s2001.bigt.ai}"
ORDER_ADVERTISED="${ORDER_ADVERTISED:-ordereu1.bigtangle.org,ordereu2.bigtangle.org,ordereu3.bigtangle.org,ordereu4.bigtangle.org,ordereu5.bigtangle.org}"
ORDER_IMAGE="${ORDER_IMAGE:-ghcr.io/bigt-ai-platform/l1-order-server}"
# IMAGE_TAG must be pinned explicitly for any mutating deploy (up/reset/resync/upgrade):
# a baked-in default goes stale and an unpinned `up` would silently downgrade
# the chain. Read-only commands (status/logs/down) do not require it.
IMAGE_TAG="${IMAGE_TAG:-}"
require_image_tag() {
    if [ -n "$IMAGE_TAG" ]; then return 0; fi
    die "IMAGE_TAG is unset — refusing to deploy an unpinned image. Set IMAGE_TAG=<version> explicitly, e.g. IMAGE_TAG=0.6.20 $0 up"
}
# Rolling upgrade order (default reverse host index so index 0 restarts LAST).
# Override, e.g. UPGRADE_ORDER="1,0" or UPGRADE_ORDER="0".
UPGRADE_ORDER="${UPGRADE_ORDER:-}"
CONTAINER="${CONTAINER:-l1-order-server}"
ORDER_PORT="${ORDER_PORT:-8086}"
# Per-node API ports / container names / databases (CSVs parallel to
# ORDER_HOSTS; empty = auto-derive for co-located nodes on one host).
ORDER_PORTS="${ORDER_PORTS:-8086,8086,8087,8088,8087}"
ORDER_CONTAINERS="${ORDER_CONTAINERS:-l1-order-server,l1-order-server,l1-order-server-2,l1-order-server-1,l1-order-server-1}"
ORDER_DB_NAMES="${ORDER_DB_NAMES:-}"
# P2P gossip ports: dedicated values so --network host order nodes never bind
# the L0 (30317/30318/9195…) or SOCIAL (30303) ports on the same host.
ORDER_PEER_UDP="${ORDER_PEER_UDP:-30517}"
ORDER_PEER_TCP="${ORDER_PEER_TCP:-30518}"
ORDER_GOSSIP="${ORDER_GOSSIP:-9295}"
ORDER_PEER_UDP_PORTS="${ORDER_PEER_UDP_PORTS:-30517,30517,30717,30917,30717}"
ORDER_PEER_TCP_PORTS="${ORDER_PEER_TCP_PORTS:-30518,30518,30718,30918,30718}"
# eu3/eu4 share 9297 on s1001 (pre-existing; see the header note).
ORDER_GOSSIP_PORTS="${ORDER_GOSSIP_PORTS:-9295,9295,9297,9297,9296}"
# 8086 is the l1-order yml default and is free on both hosts alongside the
# L0 API (:8082) and l1-social (:8091) under --network host.
# Bind all interfaces: peers reach each other's API over the host public IP
# (SyncBlockService requestMissingReferenced / initsync pull chain data from
# the requester list, which points at the other ORDER nodes). 127.0.0.1 makes
# every cross-host requester fetch fail with Connection refused (observed) and
# leaves Kafka as the only transport. Mutations require X-Api-Key, matching
# the L0 deployment.
ORDER_BIND="${ORDER_BIND:-0.0.0.0}"
# Per-host system Caddy site directory (imported by the main Caddyfile).
CADDY_SITES_DIR="${CADDY_SITES_DIR:-/etc/caddy/Caddyfile.d}"
SERVER_NET="${SERVER_NET:-Mainnet}"
DB_NAME="${DB_NAME:-ordermatch}"
DB_PORT="${DB_PORT:-5432}"
DB_USERNAME="${DB_USERNAME:-root}"
DB_PASSWORD="${DB_PASSWORD:-test1234}"
# Per-host postgres pinning (CSV parallel to ORDER_HOSTS; default derives
# social-pg on s1001, l0-pg on s2001 — the order nodes share those servers
# with the social nodes under a different database; a co-located 2nd node on
# a host reuses that host's postgres with a DISTINCT database).
# s1001 runs 8 pg containers, so auto-detect (first postgres container) picks
# the wrong DB — override explicitly via env only when the inventory changes.
PG_CONTAINERS="${PG_CONTAINERS:-}"
L0_REQUESTER="${L0_REQUESTER:-}"
# --server.requester is the node's CHAIN-DATA source (SyncBlockService pulls
# missing blocks from it) — for an L1 chain that MUST be the other L1 nodes.
# Defaulting it to the local L0 server makes the order nodes sync the L0 chain
# into their own DBs (observed: L0 genesis + L0 beacons inserted at chainlength
# 0/-1, then stake blocks built on the L0 head). The bridge talks to L0 via
# ANCHOR_L0URL, which is independent.
# Per-node kafka consumer group suffix (optional CSV parallel to ORDER_HOSTS).
# Defaults to the first DNS label of the matching ORDER_ADVERTISED entry.
ORDER_CONSUMERIDSUFFIX="${ORDER_CONSUMERIDSUFFIX:-}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092}"
# An OOM exits fast via -XX:+ExitOnOutOfMemoryError (no more half-dead JVMs)
# and Docker restarts the container.
JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xlog:gc:stdout:time,uptime,level,tags}"
# Container readiness gate (matches the live boot flag -Dbigtangle.readinessTimeoutMinutes=3).
READINESS_TIMEOUT_MINUTES="${READINESS_TIMEOUT_MINUTES:-3}"
# wait_api readiness poll budget (iterations × 3 s). Kafka Streams rebalance
# after a node restart can exceed the old hard-coded 120 s, which aborted the
# health gate on a node that was actually serving (DB already OK). 200 × 3 s.
READINESS_WAIT_ITER="${READINESS_WAIT_ITER:-200}"
# Validator/bridge mode (all default off). POS_VALIDATOR_KEY turns this L1 node
# into an ordermatch validator; BRIDGE_VAULT_PUBKEY + BRIDGE_L0_URL enable the
# bridge so the node mints L0 vault peg-ins (chainId ordermatch) to the beneficiary.
# BRIDGE_ISSUANCE_PUBKEY/BRIDGE_ISSUANCE_PRIKEY (dedicated issuance pair, R4)
# sign that wrapped mint — without them finalized peg-ins are skipped.
# POS_VALIDATOR_KEYS (optional CSV parallel to ORDER_HOSTS) sets a distinct
# validator seed per host, falling back to POS_VALIDATOR_KEY for all hosts.
# ALLOW_NO_VALIDATOR (default false) lets `resync` restart a node whose validator
# key is not configured (it would return as a non-validator). Only for nodes
# that are intentionally not validating.
POS_VALIDATOR_KEY="${POS_VALIDATOR_KEY:-}"
POS_VALIDATOR_KEYS="${POS_VALIDATOR_KEYS:-}"
BRIDGE_VAULT_PUBKEY="${BRIDGE_VAULT_PUBKEY:-}"
BRIDGE_L0_URL="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
# Ordered L0 endpoints the bridge tries in turn (Spring list anchor.l0Urls via
# ANCHOR_L0URLS). One down L0 node (e.g. eu1) must not stall the L1 bridge.
ANCHOR_L0URLS="${ANCHOR_L0URLS:-https://eu1.bigtangle.org,https://eu2.bigtangle.org,https://eu3.bigtangle.org}"
BRIDGE_ISSUANCE_PUBKEY="${BRIDGE_ISSUANCE_PUBKEY:-}"
BRIDGE_ISSUANCE_PRIKEY="${BRIDGE_ISSUANCE_PRIKEY:-}"

log() { echo "[prod-order] $*"; }
die() { echo "[prod-order] FAIL: $*" >&2; exit 1; }

PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
# Chain reset controls (see cmd_reset): drop the ordermatch databases, purge
# the bigtangle-*-ordermatch Kafka topics (the mirror retains data forever —
# pre-reset blocks would replay forever otherwise), then cmd_up.
RUN_KAFKA="${RUN_KAFKA:-true}"
ORDER_KAFKA_CHAINS="${ORDER_KAFKA_CHAINS:-ordermatch}"
# Genesis distribution CSV (address,pubkey,value). Empty = code-default
# genesis to the ceremony multisig (validators then cannot stake — see header).
ORDER_GENESIS_CSV="${ORDER_GENESIS_CSV:-}"
ORDER_GENESIS_REMOTE="${ORDER_GENESIS_REMOTE:-/data/order-genesis.csv}"

IFS=',' read -ra HOSTS <<< "$ORDER_HOSTS"
IFS=',' read -ra ADVS <<< "$ORDER_ADVERTISED"
[ "${#HOSTS[@]}" -ge 1 ] || die "ORDER_HOSTS is empty"
[ "${#HOSTS[@]}" -eq "${#ADVS[@]}" ] || die "ORDER_HOSTS (${#HOSTS[@]}) and ORDER_ADVERTISED (${#ADVS[@]}) must list the same number of entries"
PGCS=()
if [ -n "$PG_CONTAINERS" ]; then
    IFS=',' read -ra PGCS <<< "$PG_CONTAINERS"
    [ "${#PGCS[@]}" -eq "${#HOSTS[@]}" ] || die "PG_CONTAINERS (${#PGCS[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
fi
# Per-node arrays (CSV, parallel to ORDER_HOSTS). Empty = derive: a host may
# run N co-located nodes, so the FIRST node on a host keeps the single-value
# defaults and later nodes on the same host auto-derive distinct
# port/container/db/p2p values.
read_csv() { # $1=varname $2=raw CSV
    local __n="$1" __raw="$2"
    if [ -n "$__raw" ]; then
        IFS=',' read -ra "$__n" <<< "$__raw"
    else
        eval "$__n=()"
    fi
}
read_csv APORTS "$ORDER_PORTS"
read_csv CNAMES "$ORDER_CONTAINERS"
read_csv DBNS "$ORDER_DB_NAMES"
read_csv GUDP "$ORDER_PEER_UDP_PORTS"
read_csv GTCP "$ORDER_PEER_TCP_PORTS"
read_csv GGOSSIP "$ORDER_GOSSIP_PORTS"
[ "${#APORTS[@]}" -eq 0 ] || [ "${#APORTS[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_PORTS (${#APORTS[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
[ "${#CNAMES[@]}" -eq 0 ] || [ "${#CNAMES[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_CONTAINERS (${#CNAMES[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
[ "${#DBNS[@]}" -eq 0 ] || [ "${#DBNS[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_DB_NAMES (${#DBNS[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
[ "${#GUDP[@]}" -eq 0 ] || [ "${#GUDP[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_PEER_UDP_PORTS (${#GUDP[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
[ "${#GTCP[@]}" -eq 0 ] || [ "${#GTCP[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_PEER_TCP_PORTS (${#GTCP[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
[ "${#GGOSSIP[@]}" -eq 0 ] || [ "${#GGOSSIP[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_GOSSIP_PORTS (${#GGOSSIP[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
for i in "${!HOSTS[@]}"; do
    fst_host="${HOSTS[$i]}" first_idx=-1
    for ((k2=0;k2<${#HOSTS[@]};k2++)); do
        if [ "${HOSTS[$k2]}" = "$fst_host" ]; then first_idx="$k2"; break; fi
    done
    occ=$(( i - first_idx ))
    if [ -z "${APORTS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then APORTS[$i]="$ORDER_PORT"; else APORTS[$i]="$((ORDER_PORT + occ))"; fi
    fi
    if [ -z "${CNAMES[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then CNAMES[$i]="$CONTAINER"; else CNAMES[$i]="${CONTAINER}-${occ}"; fi
    fi
    if [ -z "${DBNS[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then DBNS[$i]="$DB_NAME"; else DBNS[$i]="${DB_NAME}_${ADVS[$i]%%.*}"; fi
    fi
    if [ -z "${GUDP[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then GUDP[$i]="$ORDER_PEER_UDP"; else GUDP[$i]="$((ORDER_PEER_UDP + occ*100))"; fi
    fi
    if [ -z "${GTCP[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then GTCP[$i]="$ORDER_PEER_TCP"; else GTCP[$i]="$((ORDER_PEER_TCP + occ*100))"; fi
    fi
    if [ -z "${GGOSSIP[$i]:-}" ]; then
        if [ "$occ" -eq 0 ]; then GGOSSIP[$i]="$ORDER_GOSSIP"; else GGOSSIP[$i]="$((ORDER_GOSSIP + occ))"; fi
    fi
    # Postgres pinning default: co-located nodes share the host postgres.
    if [ -z "${PGCS[$i]:-}" ]; then
        case "${HOSTS[$i]}" in
            s1001.bigt.ai) PGCS[$i]="social-pg" ;;
            s2001.bigt.ai) PGCS[$i]="l0-pg" ;;
            *) PGCS[$i]="" ;;
        esac
    fi
done
PKEYS=()
if [ -n "$POS_VALIDATOR_KEYS" ]; then
    IFS=',' read -ra PKEYS <<< "$POS_VALIDATOR_KEYS"
    [ "${#PKEYS[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEYS (${#PKEYS[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
fi
# Optional per-host validator keystore files + password files (CSV, same
# order as ORDER_HOSTS; pass.md §5). Singular POS_VALIDATOR_KEYFILE /
# POS_VALIDATOR_KEY_PASSWORD_FILE apply to every node when set.
KEYFILES=()
if [ -n "${POS_VALIDATOR_KEYFILES:-}" ]; then
    IFS=',' read -ra KEYFILES <<< "$POS_VALIDATOR_KEYFILES"
    [ "${#KEYFILES[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEYFILES (${#KEYFILES[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
fi
KEYPASSFILES=()
if [ -n "${POS_VALIDATOR_KEY_PASSWORD_FILES:-}" ]; then
    IFS=',' read -ra KEYPASSFILES <<< "$POS_VALIDATOR_KEY_PASSWORD_FILES"
    [ "${#KEYPASSFILES[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEY_PASSWORD_FILES (${#KEYPASSFILES[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
fi
CSUFFIX=()
if [ -n "$ORDER_CONSUMERIDSUFFIX" ]; then
    IFS=',' read -ra CSUFFIX <<< "$ORDER_CONSUMERIDSUFFIX"
    [ "${#CSUFFIX[@]}" -eq "${#HOSTS[@]}" ] || die "ORDER_CONSUMERIDSUFFIX (${#CSUFFIX[@]}) must match ORDER_HOSTS (${#HOSTS[@]})"
fi
# Every node on the shared broker MUST get a distinct kafka consumerIdSuffix,
# else they join ONE consumer group and partitions are served to a single
# member (broadcast starvation → permanent head divergence, no finality).
declare -A SEEN_CSFX=()
for i in "${!HOSTS[@]}"; do
    local_csfx=""
    if [ "${#CSUFFIX[@]}" -gt 0 ]; then
        local_csfx="${CSUFFIX[$i]}"
    else
        local_csfx="${ADVS[$i]%%.*}"
    fi
    if [ -z "$local_csfx" ]; then
        die "cannot derive kafka consumerIdSuffix for ${HOSTS[$i]} — set ORDER_CONSUMERIDSUFFIX"
    fi
    if [ -n "${SEEN_CSFX[$local_csfx]:-}" ]; then
        die "duplicate kafka consumerIdSuffix '${local_csfx}' across nodes — every ORDER node needs a distinct CONSUMERIDSUFFIX (shared suffix = one kafka consumer group = partition starvation)"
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

pg_container_of() { # $1=host-index → running postgres container name (empty if none)
    local idx="$1"
    local host="${HOSTS[$idx]}"
    if [ "${#PGCS[@]}" -gt 0 ] && [ -n "${PGCS[$idx]:-}" ]; then
        local want="${PGCS[$idx]}"
        if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '$want'" 2>/dev/null; then
            printf '%s' "$want"
        else
            log "${host}: pinned postgres ${want} not running"
        fi
        return 0
    fi
    remote "$host" "docker ps --format '{{.Names}} {{.Image}}' | awk '\$2 ~ /postgres/ {print \$1; exit}'" 2>/dev/null || true
}

host_ip() { # $1=hostname → public IP (resolves s1001.bigt.ai -> 85.214.37.95)
    getent hosts "$1" | awk '{print $1; exit}'
}

peer_list() { # $1=my-index → http://ip:port of the other ORDER nodes
    local me="$1" out=""
    for j in "${!HOSTS[@]}"; do
        [ "$j" = "$me" ] && continue
        local ip
        ip="$(host_ip "${HOSTS[$j]}")"
        [ -n "$ip" ] || die "cannot resolve ${HOSTS[$j]}"
        out="${out}${out:+,}http://${ip}:${APORTS[$j]}"
    done
    printf '%s' "$out"
}

peer_ips() { # $1=my-index → "ip:gossipPort" of the other ORDER nodes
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

ensure_db() { # $1=host-index — CREATE DATABASE DBNS[i] when absent
    local idx="$1"
    local host="${HOSTS[$idx]}" pgc dbn="${DBNS[$idx]}"
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || die "${host}: no running postgres container found"
    log "${host}: ensuring database ${dbn} (via ${pgc})"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -tc \"SELECT 1 FROM pg_database WHERE datname='${dbn}'\" | grep -q 1" \
        || remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'CREATE DATABASE ${dbn};'" \
        || die "${host}: cannot create database ${dbn}"
}

ensure_caddy() { # $1=host $2=advertised domain $3=api-port → write site file + reload system Caddy
    local host="$1" adv="$2" port="$3" site="${2}.caddy" clean
    clean="${adv//./-}"
    if [ -z "$CADDY_SITES_DIR" ]; then
        log "${host}: Caddy step disabled (CADDY_SITES_DIR empty)"
        return 0
    fi
    if ! remote "$host" "command -v caddy >/dev/null 2>&1 && systemctl is-active caddy >/dev/null 2>&1"; then
        if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_PLAIN_HTTP:-false}" != "true" ]; then
            die "${host}: no active system Caddy — refusing to leave ${adv} on plain http://:${port} on Mainnet. Enable Caddy (TLS) or set ALLOW_PLAIN_HTTP=true to explicitly accept cleartext API"
        fi
        log "WARN ${host}: no active system Caddy — leaving ${adv} on plain http://:${port}"
        return 0
    fi
    remote "$host" "cat > ${CADDY_SITES_DIR}/${site} <<'EOF'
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
EOF" || die "${host}: cannot write ${CADDY_SITES_DIR}/${site}"
    log "${host}: wrote ${CADDY_SITES_DIR}/${site}; reloading Caddy"
    remote "$host" "systemctl reload caddy" || die "${host}: caddy reload failed"
}

# Stage the genesis CSV byte-identical on a host (scp) for a ro mount.
# A set-but-missing ORDER_GENESIS_CSV is fatal: falling back to code-default
# genesis while peers mint per-address would fork the chain at genesis.
ensure_genesis() { # $1=host
    local host="$1"
    if [ -z "${ORDER_GENESIS_CSV:-}" ]; then
        log "${host}: genesis distribution disabled (ORDER_GENESIS_CSV empty)"
        return 1
    fi
    if [ ! -f "$ORDER_GENESIS_CSV" ]; then
        die "${host}: ORDER_GENESIS_CSV is set but file not found: ${ORDER_GENESIS_CSV} — refusing to start with code-default genesis (peers would derive a different genesis hash). Unset ORDER_GENESIS_CSV for ceremony genesis, or fix the path"
    fi
    local local_sum
    local_sum="$(sha256sum "$ORDER_GENESIS_CSV" | awk '{print $1}')"
    if [ -n "${ORDER_GENESIS_EXPECTED_SHA256:-}" ] && [ "$local_sum" != "$ORDER_GENESIS_EXPECTED_SHA256" ]; then
        die "local order genesis CSV sha256=${local_sum} != ORDER_GENESIS_EXPECTED_SHA256=${ORDER_GENESIS_EXPECTED_SHA256} — refusing to stage a divergent genesis"
    fi
    # shellcheck disable=SC2029
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$ORDER_GENESIS_CSV" "${SSH_USER}@${host}:${ORDER_GENESIS_REMOTE}" \
        || die "${host}: cannot stage genesis CSV"
    remote "$host" "chmod 644 ${ORDER_GENESIS_REMOTE}"
    local remote_sum
    remote_sum="$(remote "$host" "sha256sum ${ORDER_GENESIS_REMOTE} | awk '{print \$1}'" 2>/dev/null || true)"
    if [ "$remote_sum" != "$local_sum" ]; then
        die "${host}: staged order genesis checksum mismatch (local=${local_sum} remote=${remote_sum:-unreadable}) — hosts would derive different genesis hashes"
    fi
    log "${host}: staged ${ORDER_GENESIS_CSV##*/} -> ${ORDER_GENESIS_REMOTE} (sha256=${local_sum})"
}

# Every host that mounts a genesis CSV must mount the SAME bytes: collect the
# staged-file checksum (or MISSING) per host and refuse a divergent layout.
# Partial presence (some hosts mount, others mint code-default) is also fatal.
check_genesis_agreement() {
    local i host sums=() s
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        if [ -n "${ORDER_GENESIS_CSV:-}" ]; then
            ensure_genesis "$host"
        fi
        s="$(remote "$host" "sha256sum ${ORDER_GENESIS_REMOTE} 2>/dev/null | awk '{print \$1}'" 2>/dev/null || true)"
        [ -n "$s" ] || s="MISSING"
        sums+=("$s")
        log "${host}: order genesis ${ORDER_GENESIS_REMOTE} sha256=${s}"
    done
    local first="${sums[0]}"
    for s in "${sums[@]}"; do
        if [ "$s" != "$first" ]; then
            die "order genesis CSV disagreement across hosts (${sums[*]}) — refusing deploy: nodes would derive different genesis hashes. Stage one byte-identical CSV everywhere (ORDER_GENESIS_CSV) or remove ${ORDER_GENESIS_REMOTE} from all hosts for ceremony genesis"
        fi
    done
    if [ -n "${ORDER_GENESIS_EXPECTED_SHA256:-}" ] && [ "$first" != "MISSING" ] && [ "$first" != "$ORDER_GENESIS_EXPECTED_SHA256" ]; then
        die "mounted order genesis sha256=${first} != ORDER_GENESIS_EXPECTED_SHA256=${ORDER_GENESIS_EXPECTED_SHA256} — refusing deploy"
    fi
    if [ "$first" = "MISSING" ] && [ -n "${ORDER_GENESIS_EXPECTED_SHA256:-}" ]; then
        die "ORDER_GENESIS_EXPECTED_SHA256 is set but no host stages ${ORDER_GENESIS_REMOTE} — refusing deploy with code-default genesis"
    fi
}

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
# UPGRADE_ORDER="1,0", UPGRADE_ORDER="0".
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
        remote "${HOSTS[$i]}" "docker pull ${ORDER_IMAGE}:${IMAGE_TAG} >/dev/null" &
        pids="$pids $!"
    done
    for p in $pids; do wait "$p" || rc=1; done
    [ "$rc" -eq 0 ] || die "image pull failed on at least one host — aborting before any restart"
    log "images pulled on all hosts"
}

start_one() { # $1=host-index
    local idx="$1"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}"
    local port="${APORTS[$idx]}" cname="${CNAMES[$idx]}" dbn="${DBNS[$idx]}"
    local gudp="${GUDP[$idx]}" gtcp="${GTCP[$idx]}" ggossip="${GGOSSIP[$idx]}"
    local pos_peers gossip_seeds requester
    pos_peers="$(peer_list "$idx")"
    gossip_seeds="$(peer_ips "$idx")"
    requester="${L0_REQUESTER:-$pos_peers}"
    local pk="" csfx=""
    if [ "${#PKEYS[@]}" -gt 0 ]; then
        pk="${PKEYS[$idx]}"
    else
        pk="${POS_VALIDATOR_KEY:-}"
    fi
    if [ "${#CSUFFIX[@]}" -gt 0 ]; then
        csfx="${CSUFFIX[$idx]}"
    else
        csfx="${adv%%.*}"
    fi
    log "${host} (${adv}): pulling ${ORDER_IMAGE}:${IMAGE_TAG}"
    remote "$host" "docker pull ${ORDER_IMAGE}:${IMAGE_TAG} >/dev/null" \
        || die "${host}: image pull failed"
    ensure_db "$idx"
    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
    fi
    log "${host} (${adv}): starting ${cname} bound to ${ORDER_BIND}:${port} (db=${dbn}, p2p=${gudp}/${gtcp}/${ggossip}, requester=${requester})"
    # NOTE: the live container is the inheritance source for everything
    # resolved below, so it is removed only just before `docker run`.
    # Secrets travel as env vars, never CLI args (visible in ps).
    # Validator key precedence (pass.md §5): explicit keystore file (staged
    # fresh) → live-mount reuse → explicit hex (POS_VALIDATOR_KEYS/KEY) →
    # live hex inheritance. File mode wins over hex whenever it resolves.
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
        m1="$(inherit_mount /validator-keystore.json "$host" "$cname")" || true
        m2="$(inherit_mount /validator-keystore.pass "$host" "$cname")" || true
        if [ -n "$m1" ] && [ -n "$m2" ]; then
            keystore_mount="$m1"; keypass_mount="$m2"
            keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
            log "${host} (${adv}): reusing live keystore mounts"
        fi
    fi
    if [ -z "$keyfile" ] && [ -z "$pk" ]; then
        pk="$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY)" || true
        [ -n "$pk" ] && log "${host} (${adv}): inherited POS_VALIDATOR_KEY from live container"
    fi
    local validator_env=""
    if [ -n "$keyfile" ]; then
        validator_env="-e POS_VALIDATORKEYFILE='${keyfile}' -e POS_VALIDATORKEYPASSWORDFILE='${keypassfile}'"
        log "${host} (${adv}): validator keystore configured (${keyfile})"
    elif [ -n "$pk" ]; then
        validator_env="-e POS_VALIDATOR_KEY='${pk}'"
        log "${host} (${adv}): validator key configured (pubkey-derived identity)"
    fi
    # Non-secret settings resolve the same way (explicit env, else live) so
    # a restart reproduces the running config instead of drifting to defaults.
    local server_apikey="${SERVER_APIKEY:-}"
    if [ -z "$server_apikey" ]; then
        server_apikey="$(live_env_value "$host" "$cname" SERVER_APIKEY)" || true
        [ -n "$server_apikey" ] && log "${host} (${adv}): inherited SERVER_APIKEY from live container"
    fi
    # DB password travels as env (never --db.password CLI). When the operator
    # leaves the default unset, reuse the live container's value so secretless
    # rolling upgrades never downgrade a rotated password back to test1234.
    local db_pass="${DB_PASSWORD}"
    if [ "$db_pass" = "test1234" ]; then
        _live_db="$(live_env_value "$host" "$cname" DB_PASSWORD || true)"
        if [ -n "${_live_db:-}" ]; then
            db_pass="$_live_db"
            log "${host} (${adv}): inherited DB_PASSWORD from live container"
        fi
    fi
    local vault_pub="${BRIDGE_VAULT_PUBKEY:-}" issue_pub="${BRIDGE_ISSUANCE_PUBKEY:-}" issue_pri="${BRIDGE_ISSUANCE_PRIKEY:-}"
    local l0url="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
    if [ -z "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        vault_pub="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$vault_pub" ] && log "${host} (${adv}): inherited bridge vault pubkey from live container"
    fi
    if [ -z "${BRIDGE_L0_URL:-}" ]; then
        local live_url
        live_url="$(live_env_value "$host" "$cname" ANCHOR_L0URL)" || true
        [ -n "$live_url" ] && l0url="$live_url" && log "${host} (${adv}): inherited anchor L0 URL from live container"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PUBKEY:-}" ]; then
        issue_pub="$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPUBKEYHEX)" || true
        [ -n "$issue_pub" ] && log "${host} (${adv}): inherited issuance pubkey from live container"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PRIKEY:-}" ]; then
        issue_pri="$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPRIKEYHEX)" || true
        [ -n "$issue_pri" ] && log "${host} (${adv}): inherited issuance prikey from live container"
    fi
    local bridge_env=""
    local chainl_args=""
    # Genesis distribution: a chain minted from a per-address CSV needs that
    # file for its WHOLE lifetime (the server recomputes the genesis at
    # runtime), so stage when given and mount whenever present on the host —
    # an `up` can never silently drop the mount.
    local genesis_mount="" genesis_arg=""
    ensure_genesis "$host" || true
    if remote "$host" "test -f ${ORDER_GENESIS_REMOTE}"; then
        genesis_mount="-v ${ORDER_GENESIS_REMOTE}:/genesis.csv:ro"
        genesis_arg="-Dbigtangle.genesis.csv=/genesis.csv"
        local gsum
        gsum="$(remote "$host" "sha256sum ${ORDER_GENESIS_REMOTE} | awk '{print \$1}'" 2>/dev/null || true)"
        if [ -n "${ORDER_GENESIS_EXPECTED_SHA256:-}" ] && [ "${gsum:-}" != "$ORDER_GENESIS_EXPECTED_SHA256" ]; then
            die "${host} (${adv}): mounted order genesis sha256=${gsum:-unreadable} != ORDER_GENESIS_EXPECTED_SHA256 — refusing to start (genesis divergence)"
        fi
        if [ -z "${ORDER_GENESIS_CSV:-}" ]; then
            log "WARN ${host} (${adv}): ORDER_GENESIS_CSV empty but a stale ${ORDER_GENESIS_REMOTE} is present (sha256=${gsum:-?}) — mounting it to avoid dropping the lifetime mount. Remove it from ALL hosts for ceremony genesis"
        else
            log "${host} (${adv}): genesis distribution mounted from ${ORDER_GENESIS_REMOTE} (sha256=${gsum:-?})"
        fi
    else
        if [ -n "${ORDER_GENESIS_EXPECTED_SHA256:-}" ]; then
            die "${host} (${adv}): ORDER_GENESIS_EXPECTED_SHA256 is set but ${ORDER_GENESIS_REMOTE} is absent — refusing to start with code-default genesis"
        fi
    fi
    if [ -n "$vault_pub" ]; then
        bridge_env="-e BRIDGE_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEX='${vault_pub}' -e ANCHOR_L0URL='${l0url}' -e ANCHOR_L0URLS='${ANCHOR_L0URLS}'"
        # The L1 PegInWatcher only mints when chainlength scheduling is active.
        chainl_args="--service.schedule.chainlength=true"
        log "${host} (${adv}): bridge enabled (vault ${vault_pub:0:16}… → L0 ${l0url})"
        if [ -n "$issue_pub" ] && [ -n "$issue_pri" ]; then
            bridge_env="${bridge_env} -e BRIDGE_ISSUANCEPUBKEYHEX='${issue_pub}' -e BRIDGE_ISSUANCEPRIKEYHEX='${issue_pri}'"
            log "${host} (${adv}): issuance keys configured (mint signing enabled)"
        elif [ -n "$issue_pub" ] || [ -n "$issue_pri" ]; then
            die "${host}: bridge issuance pubkey and prikey must be set together"
        else
            log "WARN ${host} (${adv}): bridge enabled WITHOUT issuance keys — finalized peg-ins will be skipped"
        fi
    fi
    remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    remote "$host" "docker run -d --name ${cname} --network host --restart unless-stopped" \
        "--init --stop-timeout 30" \
        "-e HEALTHCHECK_PORT=${port}" \
        "-e SERVER_APIKEY='${server_apikey}'" \
        "-e DB_PASSWORD='${db_pass}'" \
        "-e JAVA_OPTS='${JAVA_OPTS}'" \
        "-e CONSUMERIDSUFFIX='${csfx}'" \
        "${validator_env}" \
        "${bridge_env}" \
        "${genesis_mount}" \
        "${keystore_mount}" \
        "${keypass_mount}" \
        "--entrypoint java ${ORDER_IMAGE}:${IMAGE_TAG}" \
        "${JAVA_OPTS} -XX:+ExitOnOutOfMemoryError --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED -Dhazelcast.socket.bind.any=false -Dbigtangle.readinessTimeoutMinutes=${READINESS_TIMEOUT_MINUTES} ${genesis_arg} -jar /app/app.jar" \
        "--server.port=${port}" "--server.address=${ORDER_BIND}" "--server.net=${SERVER_NET}" \
        "--server.requester=${requester}" \
        "--db.hostname=localhost --db.port=${DB_PORT} --db.dbName=${dbn}" \
        "--db.username=${DB_USERNAME}" \
        "--server.createtable=true" \
        "--kafka.bootstrapServers=${KAFKA_BOOTSTRAP}" \
        "--peer.udpPort=${gudp} --peer.tcpPort=${gtcp} --gossip.port=${ggossip}" \
        "--gossip.peers=${gossip_seeds}" \
        "--service.schedule.chainlength=true --service.schedule.blockbatch=true" \
        "--service.schedule.microbatch=true --service.schedule.initsync=true" \
        "--pos.gossipPeers=${pos_peers}" \
        "${chainl_args}" \
        ">/dev/null" \
        || die "${host}: container start failed"
    ensure_hazelcast_firewall "$host"
    ensure_peer_firewall "$host" "${port} ${ggossip} ${gtcp}" "${gudp}"
    ensure_caddy "$host" "$adv" "$port"
}

# /readiness must report status OK (DB + Kafka). Root-page 200 alone only
# proves the HTTP listener is up, not that the node can serve chain data.
check_readiness() { # $1=host $2=port
    # The lifecycle JSON is pretty-printed ("status" : "OK"), so tolerate
    # arbitrary whitespace around the colon — the exact-match pattern this
    # replaced never matched and made the gate fail on healthy nodes.
    remote "$1" "curl -sf -m 5 http://127.0.0.1:$2/readiness 2>/dev/null | grep -Eq '\"status\"[[:space:]]*:[[:space:]]*\"OK\"'" 2>/dev/null
}

# getChainNumber must answer with a chainLength — proves the dispatcher serves
# chain data, not just the root page / lifecycle controller.
check_chain() { # $1=host $2=port
    remote "$1" "curl -sf -m 10 -X POST http://127.0.0.1:$2/getChainNumber -H 'Content-Type: application/json' -d '{}' 2>/dev/null | grep -q 'chainLength'" 2>/dev/null
}

wait_api() { # $1=host $2=adv $3=port $4=cname — up to READINESS_WAIT_ITER*3s (default 10 min) for first boot (schema creation + readiness)
    local host="$1" adv="$2" port="$3" cname="$4"
    for _ in $(seq 1 80); do
        if remote "$host" "curl -sf -m 3 http://127.0.0.1:${port}/ >/dev/null 2>&1"; then
            log "${host}: API up"
            for __ in $(seq 1 "$READINESS_WAIT_ITER"); do
                if check_readiness "$host" "$port"; then
                    log "${host}: readiness OK (DB + Kafka)"
                    break
                fi
                sleep 3
                if [ "$((__ % 20))" -eq 0 ]; then
                    log "${host}: waiting for readiness (${__}/${READINESS_WAIT_ITER}; DB + Kafka still coming up)"
                fi
                if [ "$__" -eq "$READINESS_WAIT_ITER" ]; then
                    die "${host}: API up but /readiness never OK after $((READINESS_WAIT_ITER * 3))s — docker logs ${cname} (DB/Kafka not ready; raise READINESS_WAIT_ITER if Kafka rebalance is slow)"
                fi
            done
            # /readiness can be OK (DB/Kafka up) while the dispatcher still
            # answers 103 "service is not ready": the one-time init-sync sets
            # serviceReady only after executing to the peers' finalized
            # checkpoint (bounded by -Dbigtangle.readinessTimeoutMinutes).
            # Poll the chain endpoint through that window.
            local chain_ok=false
            for __ in $(seq 1 "$READINESS_WAIT_ITER"); do
                if check_chain "$host" "$port"; then chain_ok=true; break; fi
                sleep 3
                if [ "$((__ % 20))" -eq 0 ]; then
                    log "${host}: waiting for chain API (init-sync; ${__}/${READINESS_WAIT_ITER})"
                fi
            done
            [ "$chain_ok" = true ] \
                || die "${host}: /readiness OK but getChainNumber never answered after $((READINESS_WAIT_ITER * 3))s — docker logs ${cname}"
            log "${host}: chain API answering (getChainNumber)"
            if [ -n "$CADDY_SITES_DIR" ]; then
                for __ in $(seq 1 20); do
                    if curl -fsS -m 5 "https://${adv}/" >/dev/null 2>&1; then
                        log "${host}: HTTPS up (https://${adv}/)"
                        return 0
                    fi
                    sleep 3
                done
                if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_PLAIN_HTTP:-false}" != "true" ]; then
                    die "${host}: API up but https://${adv}/ not answering on Mainnet — refusing to declare success (Caddy cert still issuing?). Fix TLS or set ALLOW_PLAIN_HTTP=true to explicitly accept cleartext API"
                fi
                log "WARN ${host}: API up but https://${adv}/ not answering (Caddy cert still issuing?)"
            fi
            return 0
        fi
        sleep 3
    done
    die "${host}: API not up — docker logs ${cname}"
}

# An ORDER chain with fewer than 3 nodes / failure domains cannot survive a
# single-host loss without risking finality. Fail closed on Mainnet unless
# explicitly accepted.
check_quorum_layout() {
    local distinct n
    distinct="$(printf '%s\n' "${HOSTS[@]}" | sort -u | wc -l | tr -d ' ')"
    n="${#HOSTS[@]}"
    if [ "$SERVER_NET" != "Mainnet" ]; then
        if [ "$distinct" -lt 3 ] || [ "$n" -lt 3 ]; then
            log "WARN: reduced quorum layout (${n} nodes on ${distinct} distinct host(s)) — losing one host can stop finality"
        fi
        return 0
    fi
    if [ "$distinct" -lt 3 ] || [ "$n" -lt 3 ]; then
        if [ "${ALLOW_SINGLE_HOST_QUORUM:-false}" != "true" ]; then
            die "refusing deploy: reduced quorum layout (${n} nodes on ${distinct} distinct host(s): ${HOSTS[*]}) — losing one host can stop finality. Add a third failure domain, or set ALLOW_SINGLE_HOST_QUORUM=true to explicitly accept the risk"
        fi
        log "WARN: reduced quorum layout explicitly accepted (${n} nodes on ${distinct} distinct host(s)) — losing one host can stop finality"
    fi
}

# Effective per-node API-key resolution mirrors start_one (explicit env, else
# live inheritance) so the launch gate never false-positives on secretless
# rolling upgrades. $1=node-index → 0 when the node would start guarded.
node_has_apikey() { # $1=node-index
    if [ -n "${SERVER_APIKEY:-}" ]; then return 0; fi
    if [ -n "$(live_env_value "${HOSTS[$1]}" "${CNAMES[$1]}" SERVER_APIKEY 2>/dev/null || true)" ]; then return 0; fi
    return 1
}

cmd_up() {
    require_image_tag
    check_quorum_layout
    if [ "$DB_PASSWORD" = "test1234" ]; then
        # Deliberately WARN-only: the postgres servers are host-local
        # (loopback / docker-internal), so the default is not remotely
        # exploitable. Residual risk is host-local only: the default is
        # repo-known and one shared postgres holds several chains. Rotate with
        # ALTER USER + app restart when convenient.
        log "WARN: default DB_PASSWORD in use (host-local postgres, not remotely exploitable — rotate to a unique password when convenient)"
    fi
    if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_NO_APIKEY:-false}" != "true" ]; then
        for i in "${!HOSTS[@]}"; do
            if ! node_has_apikey "$i"; then
                die "refusing deploy: ${ADVS[$i]} has no API key from env or live inheritance on Mainnet — stakeDeposit/activateValidator would be reachable without an API key. Set SERVER_APIKEY (or ALLOW_NO_APIKEY=true to explicitly accept the risk)"
            fi
        done
    fi
    check_genesis_agreement
    pull_all
    # Rolling restart (index 0 last): at least one node keeps serving while
    # each upgraded node must pass its health gate before the next is
    # touched. Any failure aborts with the remaining hosts still on the old
    # version instead of taking the whole chain down.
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
    local rc=0 i host adv st api https ready chain restarts
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}" adv="${ADVS[$i]}"
        st="$(remote "$host" "docker inspect -f '{{.State.Status}}' ${CNAMES[$i]} 2>/dev/null" || echo missing)"
        restarts="$(remote "$host" "docker inspect -f '{{.RestartCount}}' ${CNAMES[$i]} 2>/dev/null" || echo ?)"
        api="down"
        remote "$host" "curl -sf -m 5 http://127.0.0.1:${APORTS[$i]}/ >/dev/null 2>&1" && api="up"
        ready="down"
        check_readiness "$host" "${APORTS[$i]}" && ready="OK"
        chain="down"
        check_chain "$host" "${APORTS[$i]}" && chain="up"
        https="-"
        curl -fsS -m 5 "https://${adv}/" >/dev/null 2>&1 && https="up"
        printf '  %-16s %-28s container=%-10s restarts=%-4s api=%-5s readiness=%-4s chain=%-4s https=%s\n' "$host" "$adv" "$st" "$restarts" "$api" "$ready" "$chain" "$https"
        if [ "$st" != "running" ] || [ "$api" != "up" ] || [ "$ready" != "OK" ] || [ "$chain" != "up" ]; then
            rc=1
        fi
    done
    return "$rc"
}

cmd_logs() { # [N]
    local n="${1:-50}"
    for i in "${!HOSTS[@]}"; do
        echo "===== ${HOSTS[$i]} ${CNAMES[$i]} ====="
        remote "${HOSTS[$i]}" "docker logs --tail=${n} ${CNAMES[$i]} 2>&1" || true
    done
}

cmd_down() {
    local i host seen_hosts=""
    for i in "${!HOSTS[@]}"; do
        log "${HOSTS[$i]}: stopping ${CNAMES[$i]} (database kept)"
        # Remove the configured name explicitly first: custom ORDER_CONTAINERS
        # entries may not match the "${CONTAINER}" family pattern below.
        remote "${HOSTS[$i]}" "docker rm -f ${CNAMES[$i]} >/dev/null 2>&1 || true"
    done
    # Sweep the whole name family ("${CONTAINER}", "${CONTAINER}-<n>") on each
    # distinct host: auto-derived names can drift between deploys, and a missed
    # stale container keeps running old code against the shared DB/Kafka.
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        case " $seen_hosts " in
            *" $host "*) continue ;;
        esac
        seen_hosts="${seen_hosts} ${host}"
        remote "$host" "docker ps -aq --filter name=^/${CONTAINER}\$ --filter name=^/${CONTAINER}-[0-9]+\$ | xargs -r docker rm -f >/dev/null 2>&1 || true"
    done
}

# ORDER postgres servers are SHARED (social-pg / l0-pg also hold the social
# chain) — reset drops the ordermatch DATABASE only, never the server or its
# data volume.
reset_db() { # $1=host-index — drop the node's ordermatch database
    local idx="$1"
    local host="${HOSTS[$idx]}" pgc dbn="${DBNS[$idx]}"
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || die "${host}: no running postgres container found"
    log "${host}: dropping database ${dbn} in ${pgc} (shared server — DB only)"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'DROP DATABASE IF EXISTS ${dbn} WITH (FORCE);'" \
        || die "${host}: cannot drop database ${dbn}"
}

# Resync ONE node (targeted recovery for a single forked/wedged node whose peers
# are healthy). Removes only that node's container and DROPS only that node's
# database, then restarts it so initsync/SyncBlockService rebuilds the canonical
# chain from the requester peers. The other nodes and the shared postgres server
# are untouched, so this is safe to run while the chain is live. The node keeps
# its Kafka CONSUMERIDSUFFIX, so it resumes from committed offsets and backfills
# the fresh DB from the requester peers. NODE is matched against the advertised
# label (ordereu3), the database (ordermatch_ordereu3) or the container name
# (l1-order-server-2).
cmd_resync() { # $1 = node selector
    local sel="${1:-}" idx=-1 i
    [ -n "$sel" ] || die "resync requires a node selector (advertised label, db name, or container name)"
    for i in "${!HOSTS[@]}"; do
        if [ "${ADVS[$i]%%.*}" = "$sel" ] || [ "${DBNS[$i]}" = "$sel" ] || [ "${CNAMES[$i]}" = "$sel" ]; then
            idx="$i"; break
        fi
    done
    [ "$idx" -ge 0 ] || die "no ORDER node matches '${sel}' among advertised[${ADVS[*]}] db[${DBNS[*]}] container[${CNAMES[*]}]"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" cname="${CNAMES[$idx]}" dbn="${DBNS[$idx]}" pgc
    # Guard: a resynced validator must come back with its validator key, or it
    # returns as a non-validator and finality cannot recover. Refuse unless the
    # operator explicitly says this node is not a validator. Key resolution
    # mirrors start_one: keystore file → live-mount reuse → hex env → live hex.
    local pk="" has_key=false
    if [ "${#KEYFILES[@]}" -gt 0 ] && [ -n "${KEYFILES[$idx]:-}" ]; then has_key=true; fi
    if [ -n "${POS_VALIDATOR_KEYFILE:-}" ]; then has_key=true; fi
    if [ "${#PKEYS[@]}" -gt 0 ]; then pk="${PKEYS[$idx]}"; else pk="${POS_VALIDATOR_KEY:-}"; fi
    if [ -n "$pk" ]; then has_key=true; fi
    if [ "$has_key" = false ]; then
        if [ -n "$(inherit_mount /validator-keystore.json "$host" "$cname" 2>/dev/null || true)" ]; then has_key=true; fi
    fi
    if [ "$has_key" = false ]; then
        if [ -n "$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY 2>/dev/null || true)" ]; then has_key=true; fi
    fi
    if [ "$has_key" = false ] && [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ]; then
        die "resync ${adv}: no validator key from any source (keystore file, POS_VALIDATOR_KEYS/POS_VALIDATOR_KEY, or live inheritance) — ${adv} would return as a non-validator. Export the deploy env (see resync-order-node.md), or set ALLOW_NO_VALIDATOR=true if this node is intentionally not a validator."
    fi
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || die "${host}: no running postgres container found"
    require_image_tag
    log "resync ${adv} (${host}): removing container ${cname} and dropping database ${dbn} in ${pgc} (peers untouched)"
    remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'DROP DATABASE IF EXISTS ${dbn} WITH (FORCE);'" \
        || die "${host}: cannot drop database ${dbn}"
    start_one "$idx"
    wait_api "$host" "$adv" "${APORTS[$idx]}" "$cname"
    cmd_status
}

# Delete + recreate this chain's Kafka topics so pre-reset blocks (the mirror
# retains data forever, retention.ms=-1) cannot replay on the fresh chain.
purge_kafka() {
    if [ "$RUN_KAFKA" != "true" ]; then
        if [ "${ALLOW_KAFKA_PURGE_SKIP:-false}" != "true" ]; then
            die "Kafka purge skipped (RUN_KAFKA=${RUN_KAFKA}) — refusing reset: stale pre-reset blocks would replay forever. Set ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
        fi
        log "WARN: Kafka purge skipped by explicit operator opt-out (RUN_KAFKA=${RUN_KAFKA}, ALLOW_KAFKA_PURGE_SKIP=true) — stale blocks may replay"
        return 0
    fi
    local script="${PROD_DIR}/kafka/prod-kafka.sh"
    if [ ! -x "$script" ]; then
        die "Kafka purge helper ${script} not found or not executable — refusing reset: stale pre-reset blocks (retention.ms=-1) would replay forever. Restore the helper or set RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
    fi
    log "purging Kafka topics for chain ${ORDER_KAFKA_CHAINS} (drops pre-reset blocks that would otherwise replay forever)"
    KAFKA_CHAINS="${ORDER_KAFKA_CHAINS}" SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$script" purge \
        || die "Kafka purge failed — refusing reset: nodes would replay stale pre-reset blocks. Fix the broker/topic state, or set RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
}

cmd_reset() {
    local yes=false
    [ "${1:-}" = "--yes" ] && yes=true
    if [ "$yes" = false ]; then
        if [ ! -t 0 ]; then
            die "reset drops the ordermatch databases (fresh genesis; stake the validators afterwards) — pass --yes to confirm non-interactively"
        fi
        printf 'Drop ordermatch databases on %s and redeploy? [y/N] ' "${HOSTS[*]}" >&2
        read -r ans
        case "$ans" in
            y | Y | yes) ;;
            *) log "reset aborted"; return 0 ;;
        esac
    fi
    # Stop every node first so no connection holds the databases open.
    cmd_down
    for i in "${!HOSTS[@]}"; do
        reset_db "$i"
    done
    purge_kafka
    log "databases reset; redeploying with ${ORDER_IMAGE}:${IMAGE_TAG}"
    cmd_up
}

# Reuse one setting from the live container's environment when the operator
# left the matching script var unset (deploy/upgrade separation: upgrades
# need no secrets on the workstation; explicit exports always win).
# $1=script-var  $2=live container env name  $3=host  $4=container
# One live-container value (deploy/upgrade separation: anything the operator
# left unset is reused from the running container, so restarts never need
# secrets on the workstation). $1=host $2=container $3=env-name → value/empty.
live_env_value() {
    remote "$1" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $2 2>/dev/null" | sed -n "s/^$3=//p" | head -n 1
    return 0
}

# One bind-mount of the live container, re-applied when the operator did not
# stage a new file (keystore upgrades stay secretless). $1=container-dest
# $2=host $3=container → "-v src:dst:mode" or empty. Best-effort: always
# returns 0 so an absent container yields empty instead of killing the script
# silently inside $(...) under `set -euo pipefail` on fresh deploys.
inherit_mount() {
    remote "$2" "docker inspect -f '{{range .Mounts}}{{println .Source .Destination .Mode}}{{end}}' $3 2>/dev/null" \
        | awk -v dst="$1" '$2 == dst {print "-v " $1 ":" $2 ":" $3; exit}'
    return 0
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
        printf '%s %s %s %s %s %s\n' "$i" "${HOSTS[$i]}" "${ADVS[$i]}" "${APORTS[$i]}" "${CNAMES[$i]}" "${ORDER_IMAGE}"
    done
}

cmd_up_one() { # $1=node index — single-node rolling-upgrade step (no DB wipe)
    local idx="${1:-}"
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "up-one requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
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
    resync) shift; cmd_resync "$@" ;;
    up-one) shift; cmd_up_one "$@" ;;
    nodes) shift; cmd_nodes "$@" ;;
    *) usage; exit 1 ;;
esac
