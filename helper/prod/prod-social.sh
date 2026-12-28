#!/usr/bin/env bash
# prod-social.sh — deploy l1-social-server on s1001 + s2001 + hk1001 (bigt.ai).
#
# One container per host (--network host), each with its own SOCIAL-chain
# database on the host's local postgres. The instances sync from a same-chain
# SOCIAL peer (see SOCIAL_REQUESTERS) and stream via the 3 prod Kafka mirrors:
#   kafkaeu1.bigtangle.org, kafkaeu2.bigtangle.org, kafkahk1.bigtangle.org.
#
# Public API per host (DNS A records): Caddy terminates TLS on 80/443 and
# reverse-proxies to the local server bound on 127.0.0.1:SOCIAL_PORT:
#   s1001.bigt.ai   →  https://socialeu1.bigtangle.org/
#   s2001.bigt.ai   →  https://socialeu2.bigtangle.org/
#   hk1001.bigt.ai  →  https://socialhk1.bigtangle.org/   (attest-only validator,
#                      Tencent Lighthouse 2C4G: ssh as ubuntu+sudo, own social-pg,
#                      -Xmx1200m)
# Requires the system Caddy on each host (main Caddyfile imports
# Caddyfile.d/*.caddy, reload via `systemctl reload caddy`).
#
# Usage:
#   prod-social.sh up        rolling upgrade: pull everywhere, restart one host
#                            at a time (proposer last), verify API per host
#   prod-social.sh status    container state + API health per host
#   prod-social.sh logs [N]  tail container logs (default 50 lines)
#   prod-social.sh down      stop + remove containers (databases kept)
#   prod-social.sh reset [--yes]  coordinated fresh L0+SOCIAL genesis
#                           (requires SOCIAL_RESET_WITH_L0=true and an explicit
#                           IMAGE_TAG): capture and validate each live node's
#                           full config (API key, DB password from the live
#                           env or old --db.password argument, vault/issuance
#                           keys, validator key/keystore, notifier) BEFORE
#                           cmd_down, refuse a missing bridge vault config or
#                           API key, pull the pinned image on every host,
#                           DROP each node's SOCIAL database, purge the
#                           bigtangle-{blocks,transactions,attestations}-SOCIAL
#                           Kafka topics (never dai's social.v1), redeploy;
#                           stake the validators afterwards
#                           (genesis5.sh social stake)
#   prod-social.sh up-one IDX  restart ONE node (pull image, ensure DB, verify
#                           API — no DB wipe; secrets unset locally are
#                           reused from the live container) — rolling-upgrade
#                           step used by upgrade.sh
#   prod-social.sh key IDX KEYFILE PASSFILE  stage ONE node's validator keystore
#                           and password file without starting the node
#   prod-social.sh nodes       list nodes as "idx host advertised api-port container image"
#   prod-social.sh firewall    re-apply the Hazelcast + peer-gossip firewall on
#                              every host WITHOUT restarting anything (run after
#                              adding a host so the existing peers admit it)
#
# Env overrides:
#   SSH_USER SSH_OPTS JUMP_HOST, SOCIAL_HOSTS (default
#     "s1001.bigt.ai,s2001.bigt.ai,hk1001.bigt.ai"),
#   SSH_USER_MAP (comma list of host=user, default
#     "hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu";
#     unlisted hosts use SSH_USER). Non-root users run every remote command
#     through `sudo -n` (passwordless sudo required),
#   SOCIAL_ADVERTISED (default
#     "socialeu1.bigtangle.org,socialeu2.bigtangle.org,socialhk1.bigtangle.org",
#     same order as SOCIAL_HOSTS),
#   SOCIAL_IMAGE (default ghcr.io/bigt-ai-platform/l1-social-server),
#   IMAGE_TAG (REQUIRED: pin an explicit immutable version, e.g. 0.6.126 —
#     never `latest`; a baked-in default would redeploy an old image after a
#     reset drops the databases),
#   POS_VALIDATOR_KEYFILES / POS_VALIDATOR_KEY_PASSWORD_FILES (optional CSVs
#     parallel to SOCIAL_HOSTS with local password-protected keystore +
#     password files, staged per host — pass.md §5; file mode wins over hex,
#     unset values are reused from the live container on restarts),
#   SOCIAL_PORT (default 8091), SOCIAL_BIND (default 127.0.0.1 — the app is
#   only reachable through Caddy; set 0.0.0.0 only when no Caddy is present),
#   SOCIAL_GOSSIP_PORT (default 9094 — TCP gossip; must not clash with the
#     co-located Kafka CONTROLLER on 9093),
#   SOCIAL_PORTS / SOCIAL_CONTAINERS / SOCIAL_DB_NAMES / SOCIAL_GOSSIP_PORTS
#     (optional CSVs parallel to SOCIAL_HOSTS for co-located nodes — each node
#     on a host needs a distinct API port, container name, database and gossip
#     port; empty = derive like prod.sh: first node on a host keeps the
#     single-value default, later ones increment / suffix with the adv label),
#   CADDY_SITES_DIR (default /etc/caddy/Caddyfile.d — where per-domain site
#   files are dropped; empty disables the Caddy step),
#   SERVER_NET (default Mainnet), DB_NAME (default social — the yml default
#     `payment` is a copy-paste; always override so a future payment server on
#     the same postgres cannot collide), DB_PORT (default 5432),
#   DB_USERNAME DB_PASSWORD (default root/test1234 — override in prod),
#   PG_CONTAINERS (optional comma list parallel to SOCIAL_HOSTS pinning the
#     postgres container per host; wins over PG_CONTAINER_MAP),
#   PG_CONTAINER_MAP (host=container list, default
#     "s1001.bigt.ai=social-pg,s2001.bigt.ai=l0-pg,hk1001.bigt.ai=social-pg";
#     hosts in neither list auto-detect the first postgres container, which is
#     unreliable on shared hosts),
#   PG_AUTOCREATE (default true — when the PINNED postgres container does not
#     exist at all and nothing listens on DB_PORT, create it like s1001's
#     social-pg: PG_IMAGE (default postgres:16), --network host, localhost-only,
#     data in /data/<container>),
#   SOCIAL_XMX_MAP (host=heap list, default "hk1001.bigt.ai=1200m"; replaces
#     -Xmx in JAVA_OPTS for every node on that host),
#   L0_REQUESTER (LEGACY single-value override of the per-host requester —
#     DEPRECATED: default requester is the peer SOCIAL node, see below),
#   SOCIAL_REQUESTERS (optional CSV parallel to SOCIAL_HOSTS overriding the
#     per-host block-sync requester; default: nodes 0 and 1 (the original
#     pair) point at each other, every further node points at node 0. The L0
#     node must NOT be the requester: a SOCIAL pair needs a
#     same-chain sync source to converge its head after tip forks, exactly like
#     the L0 pair in helper/prod/prod.sh),
#   SOCIAL_PROPOSE_ENABLED (CSV, default true for nodes 0+1, false after),
#   SOCIAL_SINGLE_PROPOSER (CSV, default true on every node — consensus flag,
#     must match chain-wide; the live chain runs single-proposer),
#   SOCIAL_CONSUMERIDSUFFIX (optional CSV parallel to SOCIAL_HOSTS overriding
#     the kafka consumerIdSuffix per node; default derives the first DNS label
#     of each SOCIAL_ADVERTISED entry, e.g. socialeu1 from socialeu1.bigtangle.org),
#   FEE_DEFAULT_SAT (default 0 — SOCIAL is a fee-free chain; this is
#     -Dbigtangle.fee.default, read at JVM class init, so it applies only on
#     restart and MUST be identical on every validator. 1000 restores a fee),
#   READINESS_TIMEOUT_MINUTES (default 3 — -Dbigtangle.readinessTimeoutMinutes),
#   RUN_KAFKA (default true — false disables the Kafka producer + streams on
#     this chain and skips the reset purge; a reset then also needs
#     ALLOW_KAFKA_PURGE_SKIP=true),
#   KAFKA_BOOTSTRAP (default the 3 prod mirrors; ignored when RUN_KAFKA=false),
#   NOTIFY_ENABLED (default false — run the payment notifier inside the SOCIAL
#     server instead of a separate notifier process; requires NOTIFY_HMAC_KEY),
#   NOTIFY_HMAC_KEY / NOTIFY_HMAC_KEY_FILE  shared HMAC master key (>= 32 chars),
#   NOTIFY_REQUIRE_SIGNATURE (default false — unsigned callbacks; the receiver
#     verifies the payment itself. true requires NOTIFY_HMAC_KEY and signs),
#   NOTIFY_CHAIN (default SOCIAL — payload label),
#   NOTIFY_NODES (CSV of node indices/advertised labels that run the
#     embedded notifier; default 0 — subscriptions are local DB rows,
#     not chain state, so keep one notifier per chain DB)
#   NOTIFY_ALLOW_HTTP / NOTIFY_ALLOW_PRIVATE (default false; development only),
#   SERVER_APIKEY, JAVA_OPTS.
set -euo pipefail

TOPO_ENV="${TOPOLOGY_ENV:-$(cd "$(dirname "$0")" && pwd)/topology.env}"
if [ ! -f "$TOPO_ENV" ]; then
    echo "missing production topology file: $TOPO_ENV" >&2
    exit 1
fi
. "$TOPO_ENV"

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
# Tencent Lighthouse boxes refuse root logins; they are reached as ubuntu with
# passwordless sudo (pm/check/newserver/tc.sh provisioning convention).
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"

SOCIAL_HOSTS="${SOCIAL_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,hk1001.bigt.ai}"
SOCIAL_ADVERTISED="${SOCIAL_ADVERTISED:-socialeu1.bigtangle.org,socialeu2.bigtangle.org,socialhk1.bigtangle.org}"
SOCIAL_IMAGE="${SOCIAL_IMAGE:-ghcr.io/bigt-ai-platform/l1-social-server}"
# Pin an explicit versioned GH image tag (never `latest`). A baked-in default
# goes stale and a reset would drop the databases then restart the chain on an
# old image; `up`/`reset`/`up-one` refuse when IMAGE_TAG is unset. Read-only
# commands (status/logs/down) do not require it.
IMAGE_TAG="${IMAGE_TAG:-}"
require_image_tag() {
    if [ -n "$IMAGE_TAG" ]; then return 0; fi
    die "IMAGE_TAG is unset — refusing to deploy an unpinned image. Set IMAGE_TAG=<version> explicitly, e.g. IMAGE_TAG=0.6.126 $0 up"
}
CONTAINER="${CONTAINER:-l1-social-server}"
SOCIAL_PORT="${SOCIAL_PORT:-8091}"
# Bind loopback only: the public entrypoint is Caddy (TLS). This keeps the
# plaintext HTTP port off the wire entirely.
SOCIAL_BIND="${SOCIAL_BIND:-127.0.0.1}"
# P2P gossip TCP. Must NOT be 9093: that is the KRaft CONTROLLER port shared
# with bt-kafka on the same --network host (s1001/s2001). The app default is
# 9093, so leaving this unset made every social restart crash-loop Kafka
# (BindException on 0.0.0.0:9093). 9094 is free of L0 (9195+) / order / Kafka.
SOCIAL_GOSSIP_PORT="${SOCIAL_GOSSIP_PORT:-9094}"
# Bitcoin-style P2P transport (opt-in). P2P_PORT is the single inter-node port.
P2P_ENABLED="${P2P_ENABLED:-${SOCIAL_P2P_ENABLED:-false}}"
P2P_PORT="${P2P_PORT:-${SOCIAL_P2P_PORT:-0}}"
P2P_SEEDS="${P2P_SEEDS:-}"
P2P_MAX_PEERS="${P2P_MAX_PEERS:-64}"
# L1 genesis bootstrap: comma-separated validator pubkeys that each receive a
# small genesis output so a fresh chain can stake its first validators.
L1_BOOTSTRAP_PUBKEYS="${L1_BOOTSTRAP_PUBKEYS:-}"
# Genesis validators: the bootstrap set allowed to author the FIRST beacon.
# The bootstrap outputs only FUND stake; their STAKE blocks still need a beacon
# to confirm them, so a fresh SOCIAL chain without this list cannot leave
# genesis. Part of the genesis hash; identical on every node. The old L0_ name
# is an alias.
GENESIS_VALIDATORS="${GENESIS_VALIDATORS:-${L0_GENESIS_VALIDATORS:-}}"
# Left empty so a value from the live container can win; start_one falls back
# to 33000000000 when nothing is set (see the L1 genesis bootstrap block).
L1_BOOTSTRAP_SAT="${L1_BOOTSTRAP_SAT:-}"
# Per-host system Caddy site directory (imported by the main Caddyfile).
CADDY_SITES_DIR="${CADDY_SITES_DIR:-/etc/caddy/Caddyfile.d}"
SERVER_NET="${SERVER_NET:-Mainnet}"
DB_NAME="${DB_NAME:-social}"
# Per-node CSVs parallel to SOCIAL_HOSTS (co-located nodes need a distinct
# container name, API port, gossip port and DATABASE on the shared host
# postgres — same derivation as prod.sh/order). Empty = derive: the first node
# on a host keeps the single-value defaults, later co-located nodes increment.
SOCIAL_PORTS="${SOCIAL_PORTS:-}"
SOCIAL_CONTAINERS="${SOCIAL_CONTAINERS:-}"
SOCIAL_DB_NAMES="${SOCIAL_DB_NAMES:-}"
SOCIAL_GOSSIP_PORTS="${SOCIAL_GOSSIP_PORTS:-}"
DB_PORT="${DB_PORT:-5432}"
DB_USERNAME="${DB_USERNAME:-root}"
# Track whether the operator exported DB_PASSWORD: a reset whose live container
# cannot be read must refuse to guess the password unless it was supplied.
DB_PASSWORD_EXPLICIT=false
if [ -n "${DB_PASSWORD:-}" ]; then DB_PASSWORD_EXPLICIT=true; fi
DB_PASSWORD="${DB_PASSWORD:-test1234}"
# Per-host postgres pinning. PG_CONTAINERS (CSV parallel to SOCIAL_HOSTS)
# wins; otherwise PG_CONTAINER_MAP pins by host name (robust to any
# SOCIAL_HOSTS override). Default matches the live inventory (prod.md §10):
# s1001 dedicated social-pg, s2001 shared l0-pg, hk1001 its own social-pg.
# s1001 runs 8 pg containers, so auto-detect (first postgres container) picks
# the wrong DB — keep every host pinned.
PG_CONTAINERS="${PG_CONTAINERS:-}"
PG_CONTAINER_MAP="${PG_CONTAINER_MAP-${SOCIAL_PG_CONTAINER_MAP:-s1001.bigt.ai=social-pg,s2001.bigt.ai=l0-pg,hk1001.bigt.ai=social-pg}}"
PG_AUTOCREATE="${PG_AUTOCREATE:-true}"
PG_IMAGE="${PG_IMAGE:-postgres:16}"
# Small hosts get a smaller heap (hk1004: 3 GB RAM shared with MinIO + pg).
SOCIAL_XMX_MAP="${SOCIAL_XMX_MAP-hk1001.bigt.ai=1200m}"
# Per-host SOCIAL block-sync requester (CSV parallel to SOCIAL_HOSTS). Default:
# nodes 0 and 1 point at each other's public URL and every further node
# points at node 0 — the SOCIAL nodes must reconcile against a same-chain
# source (exactly what keeps the L0 pair on one head in prod.sh), and an
# added node must never become the sync source of the proven pair. Pointing
# requester at the local L0 (cross-chain) left a SOCIAL pair
# with no canonical source: after any tip fork the two branches grew forever
# and finality froze. The bridge still uses BRIDGE_L0_URL/ANCHOR_L0URL, so this
# requester must NOT be L0. Override only with a same-chain SOCIAL API.
SOCIAL_REQUESTERS="${SOCIAL_REQUESTERS:-}"
L0_REQUESTER="${L0_REQUESTER:-}"  # legacy single-value override; see requester_of()
# Per-node kafka consumer group suffix (optional CSV parallel to SOCIAL_HOSTS).
# Defaults to the first DNS label of the matching SOCIAL_ADVERTISED entry.
SOCIAL_CONSUMERIDSUFFIX="${SOCIAL_CONSUMERIDSUFFIX:-}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092}"
RUN_KAFKA="${RUN_KAFKA:-true}"
JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xlog:gc:stdout:time,uptime,level,tags}"
# Fresh-chain duty migration flags; reset sets floor 0 for the first start.
SOCIAL_DUTY_MIGRATE_ARGS="${SOCIAL_DUTY_MIGRATE_ARGS:-}"
# C2/C3 guard (2026-12-26 review): an L1-only SOCIAL reset is refused while
# the light-client bridge is enabled. Set true ONLY when L0 is re-cut together
# with this SOCIAL genesis and every node's bootstrap is updated in the same
# change.
SOCIAL_RESET_WITH_L0="${SOCIAL_RESET_WITH_L0:-false}"
# Handshake bootstrap for the light client. Inherited from the live container
# on a restart when not exported.
BRIDGE_BOOTSTRAP_STATES="${BRIDGE_BOOTSTRAP_STATES:-}"
# Old L0 genesis hash for a coordinated SOCIAL reset (never read from the new
# BRIDGE_BOOTSTRAP_STATES value). If the old container is gone, set this from
# the recorded pre-reset bootstrap.
SOCIAL_PREVIOUS_L0_GENESIS="${SOCIAL_PREVIOUS_L0_GENESIS:-}"
# Fee policy: SOCIAL is a fee-free chain. Coin.FEE_DEFAULT is a JVM system
# property read at class init, so it can only be changed by a restart, and
# EVERY validator must boot with the same value: a node still at 1000 rejects
# the fee-less blocks its peers accept (NoFeeException), so a rolling restart
# opens a split window — stop all SOCIAL nodes, then start them. 0 disables
# both the block-level fee gate and the mempool fee requirement; a client that
# still pays 1000 sat is accepted too (input >= output + 0).
FEE_DEFAULT_SAT="${FEE_DEFAULT_SAT:-0}"
# Container readiness gate (matches the live boot flag -Dbigtangle.readinessTimeoutMinutes=3).
READINESS_TIMEOUT_MINUTES="${READINESS_TIMEOUT_MINUTES:-3}"
# Validator/bridge mode (all default off). POS_VALIDATOR_KEY turns this L1 node
# into a SOCIAL validator; BRIDGE_VAULT_PUBKEYS + BRIDGE_VAULT_M (or the legacy
# single-key BRIDGE_VAULT_PUBKEY) plus BRIDGE_L0_URL enable the bridge so the
# node mints L0 vault peg-ins (chainId SOCIAL) to the beneficiary. In
# light-client mode BRIDGE_BOOTSTRAP_STATES carries the L0 genesis spec
# ("L0=0:<genesisHash>:<validatorSetHex>") and is forwarded to every SOCIAL
# container when set and inherited from the live container on a restart when
# not exported. A coordinated SOCIAL reset fetches the fresh L0 spec itself;
# SOCIAL_PREVIOUS_L0_GENESIS records the old L0 genesis hash for the guard.
# BRIDGE_ISSUANCE_PUBKEY/BRIDGE_ISSUANCE_PRIKEY (dedicated issuance pair, R4)
# sign that wrapped mint — without them finalized peg-ins are skipped.
# BRIDGE_TRUSTED_L0_SOURCE=true explicitly trusts BRIDGE_L0_URL as the lock
# existence/finality source; minting and the anchor watcher fail closed without
# it. It is passed to the container as BRIDGE_TRUSTEDL0SOURCE and inherited
# from the live container on restarts.
# POS_VALIDATOR_KEYS (optional CSV parallel to SOCIAL_HOSTS) sets a distinct
# validator seed per host, falling back to POS_VALIDATOR_KEY for all hosts.
POS_VALIDATOR_KEY="${POS_VALIDATOR_KEY:-}"
POS_VALIDATOR_KEYS="${POS_VALIDATOR_KEYS:-}"
# Single-proposer split (CSV parallel to SOCIAL_HOSTS): with
# SOCIAL_SINGLE_PROPOSER the lowest-pubkey snapshot validator proposes every
# slot. The live pair (nodes 0+1) both run proposeEnabled=true so whichever of
# them holds the lowest key keeps producing; further nodes are attest-only
# (their keys must sort ABOVE the current proposer or they take over
# production). On a 2-validator chain two independent producers each extend
# their own branch once their views diverge and (equal stake) neither ever
# reaches 2/3 — finality is frozen, hence single-proposer.
# Default "true,true,false,...".
SOCIAL_PROPOSE_ENABLED="${SOCIAL_PROPOSE_ENABLED:-}"
# Rolling upgrade order (default reverse host index so the proposer at index
# 0 restarts LAST). Override, e.g. UPGRADE_ORDER="1,0" or UPGRADE_ORDER="0".
UPGRADE_ORDER="${UPGRADE_ORDER:-}"
BRIDGE_VAULT_PUBKEY="${BRIDGE_VAULT_PUBKEY:-}"
BRIDGE_VAULT_PUBKEYS="${BRIDGE_VAULT_PUBKEYS:-}"
BRIDGE_VAULT_M="${BRIDGE_VAULT_M:-}"
BRIDGE_L0_URL="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
# Ordered L0 endpoints the bridge tries in turn (Spring list anchor.l0Urls via
# ANCHOR_L0URLS). One down L0 node (e.g. eu1) must not stall the L1 bridge.
ANCHOR_L0URLS="${ANCHOR_L0URLS:-https://eu1.bigtangle.org,https://eu2.bigtangle.org,https://eu3.bigtangle.org}"
BRIDGE_ISSUANCE_PUBKEY="${BRIDGE_ISSUANCE_PUBKEY:-}"
BRIDGE_ISSUANCE_PRIKEY="${BRIDGE_ISSUANCE_PRIKEY:-}"
BRIDGE_TRUSTED_L0_SOURCE="${BRIDGE_TRUSTED_L0_SOURCE:-}"
# ── embedded payment notifier ────────────────────────────────────────────
# Runs inside the SOCIAL server (no separate notifier process). Same contract
# as L0/ORDER: shared HMAC master key, reads this node's DB, serves /notify/*
# on the API port.
NOTIFY_ENABLED="${NOTIFY_ENABLED:-}"
NOTIFY_CHAIN="${NOTIFY_CHAIN:-SOCIAL}"
NOTIFY_NODES="${NOTIFY_NODES:-0}"
NOTIFY_REQUIRE_SIGNATURE="${NOTIFY_REQUIRE_SIGNATURE:-false}"
NOTIFY_HMAC_KEY="${NOTIFY_HMAC_KEY:-}"
NOTIFY_HMAC_KEY_FILE="${NOTIFY_HMAC_KEY_FILE:-}"
NOTIFY_ALLOW_HTTP="${NOTIFY_ALLOW_HTTP:-false}"
NOTIFY_ALLOW_PRIVATE="${NOTIFY_ALLOW_PRIVATE:-false}"

log() { echo "[prod-social] $*"; }
die() { echo "[prod-social] FAIL: $*" >&2; exit 1; }

IFS=',' read -ra HOSTS <<< "$SOCIAL_HOSTS"
IFS=',' read -ra ADVS <<< "$SOCIAL_ADVERTISED"
[ "${#HOSTS[@]}" -ge 1 ] || die "SOCIAL_HOSTS is empty"
[ "${#HOSTS[@]}" -eq "${#ADVS[@]}" ] || die "SOCIAL_HOSTS (${#HOSTS[@]}) and SOCIAL_ADVERTISED (${#ADVS[@]}) must list the same number of entries"
PGCS=()
if [ -n "$PG_CONTAINERS" ]; then
    IFS=',' read -ra PGCS <<< "$PG_CONTAINERS"
    [ "${#PGCS[@]}" -eq "${#HOSTS[@]}" ] || die "PG_CONTAINERS (${#PGCS[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
PKEYS=()
if [ -n "$POS_VALIDATOR_KEYS" ]; then
    IFS=',' read -ra PKEYS <<< "$POS_VALIDATOR_KEYS"
    [ "${#PKEYS[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEYS (${#PKEYS[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
# Optional per-host validator keystore files + password files (CSV, same
# order as SOCIAL_HOSTS; pass.md §5). Singular POS_VALIDATOR_KEYFILE /
# POS_VALIDATOR_KEY_PASSWORD_FILE apply to every node when set.
KEYFILES=()
if [ -n "${POS_VALIDATOR_KEYFILES:-}" ]; then
    IFS=',' read -ra KEYFILES <<< "$POS_VALIDATOR_KEYFILES"
    [ "${#KEYFILES[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEYFILES (${#KEYFILES[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
KEYPASSFILES=()
if [ -n "${POS_VALIDATOR_KEY_PASSWORD_FILES:-}" ]; then
    IFS=',' read -ra KEYPASSFILES <<< "$POS_VALIDATOR_KEY_PASSWORD_FILES"
    [ "${#KEYPASSFILES[@]}" -eq "${#HOSTS[@]}" ] || die "POS_VALIDATOR_KEY_PASSWORD_FILES (${#KEYPASSFILES[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
CSUFFIX=()
if [ -n "$SOCIAL_CONSUMERIDSUFFIX" ]; then
    IFS=',' read -ra CSUFFIX <<< "$SOCIAL_CONSUMERIDSUFFIX"
    [ "${#CSUFFIX[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_CONSUMERIDSUFFIX (${#CSUFFIX[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
RQST=()
if [ -n "$SOCIAL_REQUESTERS" ]; then
    IFS=',' read -ra RQST <<< "$SOCIAL_REQUESTERS"
    [ "${#RQST[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_REQUESTERS (${#RQST[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
PROPOSE=()
if [ -n "$SOCIAL_PROPOSE_ENABLED" ]; then
    IFS=',' read -ra PROPOSE <<< "$SOCIAL_PROPOSE_ENABLED"
    [ "${#PROPOSE[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_PROPOSE_ENABLED (${#PROPOSE[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
# Per-node arrays (CSV parallel to SOCIAL_HOSTS). Empty = derive: the first
# node on a host keeps the single-value defaults, later co-located nodes get
# distinct container/port/gossip/database values.
read_csv() { local __n="$1" __raw="$2"; if [ -n "$__raw" ]; then IFS=',' read -ra "$__n" <<< "$__raw"; else eval "$__n=()"; fi; }
read_csv SPORTS "$SOCIAL_PORTS"
read_csv SCNames "$SOCIAL_CONTAINERS"
read_csv SDBNS "$SOCIAL_DB_NAMES"
read_csv SGOSSIP "$SOCIAL_GOSSIP_PORTS"
[ "${#SPORTS[@]}" -eq 0 ] || [ "${#SPORTS[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_PORTS (${#SPORTS[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
[ "${#SCNames[@]}" -eq 0 ] || [ "${#SCNames[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_CONTAINERS (${#SCNames[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
[ "${#SDBNS[@]}" -eq 0 ] || [ "${#SDBNS[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_DB_NAMES (${#SDBNS[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
[ "${#SGOSSIP[@]}" -eq 0 ] || [ "${#SGOSSIP[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_GOSSIP_PORTS (${#SGOSSIP[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
for i in "${!HOSTS[@]}"; do
    first_host="${HOSTS[$i]}" first_idx=-1
    for ((k=0;k<${#HOSTS[@]};k++)); do
        if [ "${HOSTS[$k]}" = "$first_host" ]; then first_idx="$k"; break; fi
    done
    occ=$(( i - first_idx ))
    [ -n "${SCNames[$i]:-}" ] || { if [ "$occ" -eq 0 ]; then SCNames[$i]="$CONTAINER"; else SCNames[$i]="${CONTAINER}-${occ}"; fi; }
    [ -n "${SPORTS[$i]:-}" ]  || { if [ "$occ" -eq 0 ]; then SPORTS[$i]="$SOCIAL_PORT"; else SPORTS[$i]="$((SOCIAL_PORT + occ))"; fi; }
    [ -n "${SGOSSIP[$i]:-}" ] || { if [ "$occ" -eq 0 ]; then SGOSSIP[$i]="$SOCIAL_GOSSIP_PORT"; else SGOSSIP[$i]="$((SOCIAL_GOSSIP_PORT + occ))"; fi; }
    [ -n "${SDBNS[$i]:-}" ]   || { if [ "$occ" -eq 0 ]; then SDBNS[$i]="$DB_NAME"; else SDBNS[$i]="${DB_NAME}_${ADVS[$i]%%.*}"; fi; }
done
propose_of() { # $1=idx → "true"/"false"; default: nodes 0+1 propose, rest attest-only
    local idx="$1"
    if [ "${#PROPOSE[@]}" -gt 0 ]; then
        printf '%s' "${PROPOSE[$idx]}"; return 0
    fi
    if [ "$idx" -le 1 ]; then printf 'true'; else printf 'false'; fi
}
# Single-proposer election (CONSENSUS): SOCIAL_SINGLE_PROPOSER is a CSV parallel
# to SOCIAL_HOSTS (default all-true, matching the live chain). When true, EVERY
# slot's proposer is the first (lowest-pubkey) snapshot validator (not the
# stake-weighted rotation), so a chain deployed with one proposer fills every
# slot instead of leaving the slots it would have rotated to a non-proposing
# validator empty. Must match on all nodes — a node started with a different
# value disagrees on every slot's proposer.
SINGLE=()
if [ -n "${SOCIAL_SINGLE_PROPOSER:-}" ]; then
    IFS=',' read -ra SINGLE <<< "$SOCIAL_SINGLE_PROPOSER"
    [ "${#SINGLE[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_SINGLE_PROPOSER (${#SINGLE[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
single_of() { # $1=idx → "true"/"false"; default true
    local idx="$1"
    if [ "${#SINGLE[@]}" -gt 0 ]; then printf '%s' "${SINGLE[$idx]}"; return 0; fi
    printf 'true'
}
# requester_of $idx → this node's SOCIAL sync source. Defaults to a PEER
# node's advertised https URL (same-chain, like L0); single-peer override via
# L0_REQUESTER (kept for backward compat); full per-host list via
# SOCIAL_REQUESTERS. Nodes 0 and 1 point at each other; every further node
# points at node 0, so adding a node never changes the original pair's source.
requester_of() {
    local idx="$1" peer
    if [ "${#RQST[@]}" -gt 0 ]; then
        printf '%s' "${RQST[$idx]}"; return 0
    fi
    if [ -n "$L0_REQUESTER" ]; then
        printf '%s' "$L0_REQUESTER"; return 0
    fi
    if [ "$idx" -eq 0 ] && [ "${#HOSTS[@]}" -gt 1 ]; then peer=1; else peer=0; fi
    printf 'https://%s' "${ADVS[$peer]}"
}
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
        die "cannot derive kafka consumerIdSuffix for ${HOSTS[$i]} — set SOCIAL_CONSUMERIDSUFFIX"
    fi
    if [ -n "${SEEN_CSFX[$local_csfx]:-}" ]; then
        die "duplicate kafka consumerIdSuffix '${local_csfx}' across nodes — every SOCIAL node needs a distinct CONSUMERIDSUFFIX (shared suffix = one kafka consumer group = partition starvation)"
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

map_get() { # $1=map "k=v,k=v"  $2=key → value (empty if absent)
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

remote() { # $1=host  rest=command (runs as root: via sudo for non-root logins)
    local host="$1"; shift
    local user cmd="$*"
    user="$(ssh_user_of "$host")"
    if [ "$user" != root ]; then
        cmd="sudo -n bash -c $(printf '%q' "$cmd")"
    fi
    # shellcheck disable=SC2086
    $(ssh_transport) "${user}@${host}" "$cmd"
}

pinned_pg_of() { # $1=host-index → pinned postgres container name (empty = auto-detect)
    local idx="$1"
    if [ "${#PGCS[@]}" -gt 0 ]; then printf '%s' "${PGCS[$idx]}"; return 0; fi
    map_get "$PG_CONTAINER_MAP" "${HOSTS[$idx]}"
}

# Create the pinned postgres container when it does not exist at all (fresh
# host). Mirrors s1001's social-pg: host network, localhost-only listener on
# DB_PORT, data bind-mounted under /data. Refuses when anything already
# listens on DB_PORT (an unpinned/renamed postgres must never be shadowed).
create_pg() { # $1=host $2=container
    local host="$1" pgc="$2"
    if remote "$host" "ss -ltnH 'sport = :${DB_PORT}' | grep -q ." 2>/dev/null; then
        die "${host}: pinned postgres ${pgc} is missing but port ${DB_PORT} is in use — pin the running container via PG_CONTAINERS/PG_CONTAINER_MAP"
    fi
    log "${host}: creating postgres ${pgc} (${PG_IMAGE}, localhost:${DB_PORT}, /data/${pgc})"
    remote "$host" "mkdir -p /data/${pgc} && docker run -d --name ${pgc} --network host --restart unless-stopped" \
        "-e POSTGRES_USER='${DB_USERNAME}' -e POSTGRES_PASSWORD='${DB_PASSWORD}'" \
        "-v /data/${pgc}:/var/lib/postgresql/data ${PG_IMAGE}" \
        "-c port=${DB_PORT} -c listen_addresses=localhost >/dev/null" \
        || die "${host}: cannot create postgres ${pgc}"
    local _
    for _ in $(seq 1 30); do
        if remote "$host" "docker exec ${pgc} pg_isready -h localhost -p ${DB_PORT} -q" 2>/dev/null; then
            log "${host}: postgres ${pgc} ready"
            return 0
        fi
        sleep 2
    done
    die "${host}: postgres ${pgc} not ready — docker logs ${pgc}"
}

pg_container_of() { # $1=host-index → running postgres container name (empty if none)
    local idx="$1"
    local host="${HOSTS[$idx]}" want
    want="$(pinned_pg_of "$idx")"
    if [ -n "$want" ]; then
        if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '$want'" 2>/dev/null; then
            printf '%s' "$want"
        elif remote "$host" "docker ps -a --format '{{.Names}}' | grep -qx '$want'" 2>/dev/null; then
            log "${host}: pinned postgres ${want} stopped — starting it" >&2
            remote "$host" "docker start ${want} >/dev/null" && sleep 3 && printf '%s' "$want"
        elif [ "$PG_AUTOCREATE" = true ]; then
            create_pg "$host" "$want" >&2
            printf '%s' "$want"
        else
            log "${host}: pinned postgres ${want} not running" >&2
        fi
        return 0
    fi
    remote "$host" "docker ps --format '{{.Names}} {{.Image}}' | awk '\$2 ~ /postgres/ {print \$1; exit}'" 2>/dev/null || true
}

# Read-only lookup for preflights: returns ONLY an already-running postgres
# container. Unlike pg_container_of it never starts a stopped pinned container
# and never creates a missing one (PG_AUTOCREATE is for deploy, not preflight).
pg_running_container_of() { # $1=host-index → running postgres container name (empty if none)
    local idx="$1"
    local host="${HOSTS[$idx]}" want
    want="$(pinned_pg_of "$idx")"
    if [ -n "$want" ]; then
        if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '$want'" 2>/dev/null; then
            printf '%s' "$want"
        fi
        return 0
    fi
    remote "$host" "docker ps --format '{{.Names}} {{.Image}}' | awk '\$2 ~ /postgres/ {print \$1; exit}'" 2>/dev/null || true
}

ensure_db() { # $1=host-index — CREATE DATABASE when absent
    local idx="$1" db="${SDBNS[$1]}"
    local host="${HOSTS[$idx]}" pgc
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || die "${host}: no running postgres container found"
    log "${host}: ensuring database ${db} (via ${pgc})"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -tc \"SELECT 1 FROM pg_database WHERE datname='${db}'\" | grep -q 1" \
        || remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'CREATE DATABASE ${db};'" \
        || die "${host}: cannot create database ${db}"
}

ensure_caddy() { # $1=host $2=advertised domain $3=api-port → site file + reload
    local host="$1" adv="$2" port="${3:-$SOCIAL_PORT}" site="${2}.caddy" clean
    clean="${adv//./-}"
    if [ -z "$CADDY_SITES_DIR" ]; then
        log "${host}: Caddy step disabled (CADDY_SITES_DIR empty)"
        return 0
    fi
    if ! remote "$host" "command -v caddy >/dev/null 2>&1 && systemctl is-active caddy >/dev/null 2>&1"; then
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

# Peer-only firewall for the P2P ports. The API already binds 127.0.0.1, but
# gossip (UDP 30303) sits on 0.0.0.0 via --network host: only this chain's
# own hosts — resolved once here — plus loopback may connect; everyone else
# gets DROP while public reads go through Caddy. Idempotent via -C checks;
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
    # NOTE: peer ACCEPTs are INSERTED (-I, top of INPUT) and the per-port DROP
    # is APPENDED (-A), so accept-then-drop holds even when a re-run adds a
    # new peer after the DROP already exists (an appended ACCEPT would land
    # behind it and never match).
    local proto
    for proto in tcp udp; do
        local ports="$tcp_ports"
        [ "$proto" = udp ] && ports="$udp_ports"
        # shellcheck disable=SC2086
        for p in $ports; do
            # shellcheck disable=SC2086
            for a in $peer_ips; do
                rules="$rules
iptables -C INPUT -p $proto --dport $p -s $a -j ACCEPT 2>/dev/null || iptables -I INPUT -p $proto --dport $p -s $a -j ACCEPT"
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
# order so index 0 — the proposer by convention — restarts LAST: the chain
# keeps a live proposer and at least one serving API at all times. Override
# with UPGRADE_ORDER, e.g. UPGRADE_ORDER="1,0", UPGRADE_ORDER="0".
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

# Validate UPGRADE_ORDER before restarting or resetting anything.
upgrade_order_preflight() {
    upgrade_order >/dev/null || die "bad UPGRADE_ORDER: aborting before any restart"
}

notify_node_selected() {
    local n i
    for n in $(printf '%s' "${NOTIFY_NODES:-0}" | tr ',' ' '); do
        for i in "${!HOSTS[@]}"; do
            if [ "$n" = "$i" ] || [ "$n" = "${ADVS[$i]}" ] || [ "$n" = "${ADVS[$i]%%.*}" ]; then
                return 0
            fi
        done
    done
    return 1
}

# Mirror start_one's notifier validation before any destructive step.
notify_preflight() {
    local enabled="${NOTIFY_ENABLED:-false}"
    [ -n "$enabled" ] || enabled=false
    local key="${NOTIFY_HMAC_KEY:-}"
    if [ -z "$key" ] && [ -n "${NOTIFY_HMAC_KEY_FILE:-}" ]; then
        [ -f "$NOTIFY_HMAC_KEY_FILE" ] \
            || die "NOTIFY_HMAC_KEY_FILE not found: ${NOTIFY_HMAC_KEY_FILE}"
        key="$(tr -d '\n' < "$NOTIFY_HMAC_KEY_FILE")"
    fi
    if [ "$enabled" = "true" ] && notify_node_selected \
        && [ "${NOTIFY_REQUIRE_SIGNATURE:-false}" = "true" ]; then
        [ "${#key}" -ge 32 ] \
            || die "NOTIFY_REQUIRE_SIGNATURE=true requires NOTIFY_HMAC_KEY (>=32 chars) or NOTIFY_HMAC_KEY_FILE"
    fi
}

# Reset preflight: resolve the genesis-validator list from the live mesh before
# cmd_down removes the containers. An explicit export is authoritative for the
# re-cut; when unset, every readable live node must agree (a divergent mesh
# must not be silently normalized to node 0's value).
preflight_genesis_validators() {
    if [ -n "${GENESIS_VALIDATORS:-}" ]; then
        log "reset: using exported GENESIS_VALIDATORS (${#GENESIS_VALIDATORS} chars) for every node"
        return 0
    fi
    local i host cname v first="" first_src="" conflicts="" readable=0
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"; cname="${SCNames[$i]}"
        v="$(live_env_value "$host" "$cname" GENESIS_VALIDATORS 2>/dev/null || true)"
        [ -n "$v" ] || v="$(live_env_value "$host" "$cname" L0_GENESIS_VALIDATORS 2>/dev/null || true)"
        [ -n "$v" ] || continue
        readable=$((readable + 1))
        if [ -z "$first" ]; then
            first="$v"; first_src="${cname}@${host}"
        elif [ "$v" != "$first" ]; then
            conflicts="${conflicts} ${cname}@${host}"
        fi
    done
    if [ "$readable" -eq 0 ]; then
        die "reset: GENESIS_VALIDATORS is empty — a fresh SOCIAL chain cannot author its first beacon without the bootstrap validator list (<pubkey>:<amountRaw>, identical on every node). Export GENESIS_VALIDATORS or keep the live containers running so reset can inherit it"
    fi
    [ -z "$conflicts" ] \
        || die "reset refused: GENESIS_VALIDATORS differs across the live mesh (${first_src} vs${conflicts}) — a re-cut must not silently normalize a divergent mesh. Export the new GENESIS_VALIDATORS explicitly (or repair the mesh) before resetting"
    GENESIS_VALIDATORS="$first"
    log "reset: inherited GENESIS_VALIDATORS from ${first_src} (all ${readable} readable live node(s) agree)"
}

# Phase 1 of a zero-downtime upgrade: fetch the image on every host BEFORE
# anything restarts (parallel pulls; any failure aborts while everything
# still serves the old version).
# Always ask the registry, and only fall back to the cached image when the
# registry is unreachable and the tag is already present. Reset pulls before
# cmd_down, so a later registry outage must not strand a freshly cut DB.
ensure_image() { # $1=host
    local host="$1"
    if [ "${IMAGE_PULL:-always}" = "missing" ]; then
        remote "$host" "docker image inspect ${SOCIAL_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1 || docker pull ${SOCIAL_IMAGE}:${IMAGE_TAG} >/dev/null"
        return
    fi
    if remote "$host" "docker pull ${SOCIAL_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1"; then
        return 0
    fi
    if remote "$host" "docker image inspect ${SOCIAL_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1"; then
        log "WARN ${host}: pull of ${SOCIAL_IMAGE}:${IMAGE_TAG} failed — reusing the cached image (may be stale)"
        return 0
    fi
    return 1
}

pull_all() {
    local i pids="" rc=0 p
    for i in "${!HOSTS[@]}"; do
        ensure_image "${HOSTS[$i]}" &
        pids="$pids $!"
    done
    for p in $pids; do wait "$p" || rc=1; done
    [ "$rc" -eq 0 ] || die "image pull failed on at least one host — aborting before any restart"
    log "images pulled on all hosts"
}


# P2P seeds: explicit override, else every other SOCIAL node on P2P_PORT.
p2p_seed_list() { # $1=my-index → "ip:P2P_PORT,..."
    [ -n "$P2P_SEEDS" ] && { printf '%s' "$P2P_SEEDS"; return; }
    [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ] || { printf ''; return; }
    local me="$1" out="" j ip
    for j in "${!HOSTS[@]}"; do
        [ "$j" = "$me" ] && continue
        ip="$(getent hosts "${HOSTS[$j]}" | awk '{print $1; exit}')"
        [ -n "$ip" ] || continue
        out="${out}${out:+,}${ip}:${P2P_PORT}"
    done
    printf '%s' "$out"
}

start_one() { # $1=host-index
    local idx="$1"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}"
    local p2p_args=()
    if [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ]; then
        p2p_args=("--p2p.enabled=true" "--p2p.port=${P2P_PORT}"
            "--p2p.seeds=$(p2p_seed_list "$idx")"
            "--p2p.maxPeers=${P2P_MAX_PEERS}"
            "--p2p.addrFile=/tmp/p2p-SOCIAL.addr")
    fi
    # Shadow the single-value globals with this node's per-index values so the
    # rest of the function (and the docker run args) stays single-node-shaped.
    local CONTAINER="${SCNames[$idx]}" SOCIAL_PORT="${SPORTS[$idx]}" \
        DB_NAME="${SDBNS[$idx]}" SOCIAL_GOSSIP_PORT="${SGOSSIP[$idx]}"
    local JAVA_OPTS="$JAVA_OPTS" xmx
    xmx="$(map_get "$SOCIAL_XMX_MAP" "$host")"
    if [ -n "$xmx" ]; then
        JAVA_OPTS="$(printf '%s' "$JAVA_OPTS" | sed -E 's/(^| )-Xmx[^ ]*//g') -Xmx${xmx}"
        JAVA_OPTS="${JAVA_OPTS# }"
    fi
    local pk="" csfx="" req=""
    if [ "${#PKEYS[@]}" -gt 0 ]; then
        pk="${PKEYS[$idx]:-}"
    fi
    if [ -z "$pk" ]; then
        pk="${POS_VALIDATOR_KEY:-}"
    fi
    if [ "${#CSUFFIX[@]}" -gt 0 ]; then
        csfx="${CSUFFIX[$idx]}"
    else
        csfx="${adv%%.*}"
    fi
    req="$(requester_of "$idx")"
    if [ "${SOCIAL_IMAGE_PULLED:-false}" != "true" ]; then
        log "${host} (${adv}): pulling ${SOCIAL_IMAGE}:${IMAGE_TAG}"
        ensure_image "$host" || die "${host}: image pull failed (no cached ${SOCIAL_IMAGE}:${IMAGE_TAG})"
    fi
    ensure_db "$idx"
    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
    fi
    local kafka_args=("--server.runKafkaStream=false")
    if [ "$RUN_KAFKA" = "true" ] && [ -n "$KAFKA_BOOTSTRAP" ]; then
        kafka_args=("--server.runKafkaStream=true" "--kafka.bootstrapServers=${KAFKA_BOOTSTRAP}")
    fi
    log "${host} (${adv}): starting ${CONTAINER} bound to ${SOCIAL_BIND}:${SOCIAL_PORT} (requester=${req})"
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
        stage_keyfile "$want_kf" "$host" "/data/${CONTAINER}-keystore.json"
        stage_keyfile "$want_kpf" "$host" "/data/${CONTAINER}-keystore.pass"
        keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
        keystore_mount="-v /data/${CONTAINER}-keystore.json:/validator-keystore.json:ro"
        keypass_mount="-v /data/${CONTAINER}-keystore.pass:/validator-keystore.pass:ro"
    else
        local m1 m2
        m1="$(inherit_mount /validator-keystore.json "$host" "${CONTAINER}")" || true
        m2="$(inherit_mount /validator-keystore.pass "$host" "${CONTAINER}")" || true
        if [ -n "$m1" ] && [ -n "$m2" ]; then
            keystore_mount="$m1"; keypass_mount="$m2"
            keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
            log "${host} (${adv}): reusing live keystore mounts"
        fi
    fi
    if [ -z "$keyfile" ] && [ -z "$pk" ]; then
        pk="$(live_env_value "$host" "${CONTAINER}" POS_VALIDATOR_KEY)" || true
        [ -n "$pk" ] && log "${host} (${adv}): inherited POS_VALIDATOR_KEY from live container"
    fi
    # Last resort after an earlier restart dropped the mounts: the keystore staged on the host.
    if [ -z "$keyfile" ] && [ -z "$pk" ] \
        && remote "$host" "test -s /data/${CONTAINER}-keystore.json && test -s /data/${CONTAINER}-keystore.pass"; then
        keystore_mount="-v /data/${CONTAINER}-keystore.json:/validator-keystore.json:ro"
        keypass_mount="-v /data/${CONTAINER}-keystore.pass:/validator-keystore.pass:ro"
        keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
        log "${host} (${adv}): reusing keystore staged on the host (/data/${CONTAINER}-keystore.*)"
    fi
    local validator_env=""
    if [ -n "$keyfile" ]; then
        validator_env="-e POS_VALIDATORKEYFILE='${keyfile}' -e POS_VALIDATORKEYPASSWORDFILE='${keypassfile}'"
        log "${host} (${adv}): validator keystore configured (${keyfile})"
    elif [ -n "$pk" ]; then
        validator_env="-e POS_VALIDATOR_KEY='${pk}'"
        log "${host} (${adv}): validator key configured (pubkey-derived identity)"
    fi
    if [ -z "$validator_env" ] && [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ]; then
        die "${host} (${adv}): no validator key resolved (env, keystore or live container) — refusing to restart it as a non-validator; set ALLOW_NO_VALIDATOR=true if intended"
    fi
    # Non-secret settings resolve the same way (explicit env, else live) so
    # a restart reproduces the running config instead of drifting to defaults.
    local server_apikey="${SERVER_APIKEY:-}"
    if [ -z "$server_apikey" ]; then
        server_apikey="$(live_env_value "$host" "${CONTAINER}" SERVER_APIKEY)" || true
        [ -n "$server_apikey" ] && log "${host} (${adv}): inherited SERVER_APIKEY from live container"
    fi
    local db_pass="${DB_PASSWORD}"
    if [ "$db_pass" = "test1234" ]; then
        local live_dbp
        if live_dbp="$(live_db_password "$host" "${CONTAINER}")" && [ -n "$live_dbp" ]; then
            db_pass="$live_dbp"
            log "${host} (${adv}): inherited DB_PASSWORD from live container"
        fi
    fi
    local vault_pub="${BRIDGE_VAULT_PUBKEY:-}" issue_pub="${BRIDGE_ISSUANCE_PUBKEY:-}" issue_pri="${BRIDGE_ISSUANCE_PRIKEY:-}"
    local vault_pubs="${BRIDGE_VAULT_PUBKEYS:-}" vault_m="${BRIDGE_VAULT_M:-}"
    local l0url="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
    if [ -z "$vault_pubs" ] && [ -z "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        vault_pubs="$(live_env_value "$host" "${CONTAINER}" BRIDGE_VAULTPUBKEYHEXLIST)" || true
        [ -n "$vault_pubs" ] && log "${host} (${adv}): inherited bridge vault pubkey list from live container"
    fi
    if [ -z "$vault_pubs" ] && [ -z "$vault_pub" ]; then
        vault_pub="$(live_env_value "$host" "${CONTAINER}" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$vault_pub" ] && log "${host} (${adv}): inherited bridge vault pubkey from live container"
    fi
    if [ -n "$vault_pubs" ] && [ -z "$vault_m" ]; then
        vault_m="$(live_env_value "$host" "${CONTAINER}" BRIDGE_VAULTM)" || true
    fi
    if [ -n "$vault_pubs" ] && [ -z "$vault_m" ]; then
        vault_m=2
    fi
    if [ -z "${BRIDGE_L0_URL:-}" ]; then
        local live_url
        live_url="$(live_env_value "$host" "${CONTAINER}" ANCHOR_L0URL)" || true
        [ -n "$live_url" ] && l0url="$live_url" && log "${host} (${adv}): inherited anchor L0 URL from live container"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PUBKEY:-}" ]; then
        issue_pub="$(live_env_value "$host" "${CONTAINER}" BRIDGE_ISSUANCEPUBKEYHEX)" || true
        [ -n "$issue_pub" ] && log "${host} (${adv}): inherited issuance pubkey from live container"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PRIKEY:-}" ]; then
        issue_pri="$(live_env_value "$host" "${CONTAINER}" BRIDGE_ISSUANCEPRIKEYHEX)" || true
        [ -n "$issue_pri" ] && log "${host} (${adv}): inherited issuance prikey from live container"
    fi
    local trusted_l0="${BRIDGE_TRUSTED_L0_SOURCE:-}"
    if [ -z "$trusted_l0" ]; then
        trusted_l0="$(live_env_value "$host" "${CONTAINER}" BRIDGE_TRUSTEDL0SOURCE)" || true
        [ -n "$trusted_l0" ] && log "${host} (${adv}): inherited BRIDGE_TRUSTEDL0SOURCE from live container"
    fi
    local bridge_env=""
    local bootstrap_env=""
    # Finding 1 (2026-12-26 review): bootstrap specs are handshake facts and
    # must be forwarded even when no vault is configured, otherwise a node can
    # lose the L0 spec it was configured with. Explicit env wins; otherwise
    # reuse this container's live value, then a peer's live value.
    local bootstrap_states="${BRIDGE_BOOTSTRAP_STATES:-}"
    if [ -z "$bootstrap_states" ]; then
        bootstrap_states="$(live_env_value "$host" "${CONTAINER}" BRIDGE_BOOTSTRAP_STATES)" || true
        [ -n "$bootstrap_states" ] && log "${host} (${adv}): inherited BRIDGE_BOOTSTRAP_STATES from live container"
    fi
    if [ -z "$bootstrap_states" ]; then
        local bs_pi bs_ph bs_pc bs_peer
        for bs_pi in "${!HOSTS[@]}"; do
            [ "$bs_pi" = "$idx" ] && continue
            bs_ph="${HOSTS[$bs_pi]}"; bs_pc="${SCNames[$bs_pi]}"
            bs_peer="$(live_env_value "$bs_ph" "$bs_pc" BRIDGE_BOOTSTRAP_STATES)" || true
            if [ -n "$bs_peer" ]; then
                bootstrap_states="$bs_peer"
                log "${host} (${adv}): inherited BRIDGE_BOOTSTRAP_STATES from ${bs_pc} on ${bs_ph}"
                break
            fi
        done
    fi
    if [ -n "$bootstrap_states" ]; then
        bootstrap_env="-e BRIDGE_BOOTSTRAP_STATES='${bootstrap_states}'"
    fi
    # ── L1 genesis bootstrap: part of the GENESIS HASH ───────────────────
    # BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB/_SAT feed UtilGeneseBlock for a chain
    # that does not mint BIG in genesis, so the genesis block hash depends on
    # them. A node started without them advertises a DIFFERENT genesis to P2P
    # and every handshake dies with "genesis hash mismatch" — no peers, so
    # recovery runs through Kafka plus one HTTPS requester (orderhk1, ORDER,
    # 2026-11-16). Same guard as prod-order.sh.
    # Precedence: explicit env → this container's live value → a peer's.
    local boot_pub="${L1_BOOTSTRAP_PUBKEYS:-}" boot_sat="${L1_BOOTSTRAP_SAT:-}"
    local live_boot_pub live_boot_sat pi ph pc peer_pub
    live_boot_pub="$(live_env_value "$host" "$CONTAINER" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
    live_boot_sat="$(live_env_value "$host" "$CONTAINER" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
    if [ -z "$boot_pub" ] && [ -n "$live_boot_pub" ]; then
        boot_pub="$live_boot_pub"
        log "${host} (${adv}): inherited L1 genesis bootstrap from live container"
    fi
    if [ -z "$boot_sat" ]; then
        boot_sat="${live_boot_sat:-33000000000}"
    fi
    if [ -z "$boot_pub" ]; then
        for pi in "${!HOSTS[@]}"; do
            [ "$pi" = "$idx" ] && continue
            ph="${HOSTS[$pi]}"; pc="${SCNames[$pi]}"
            peer_pub="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
            [ -n "$peer_pub" ] || continue
            boot_pub="$peer_pub"
            boot_sat="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
            if [ -z "$boot_sat" ]; then boot_sat=33000000000; fi
            log "${host} (${adv}): inherited L1 genesis bootstrap from ${pc} on ${ph} (must match the mesh's genesis hash)"
            break
        done
    fi
    if [ -n "$boot_pub" ]; then
        if [ "${ALLOW_GENESIS_CHANGE:-false}" != "true" ]; then
            for pi in "${!HOSTS[@]}"; do
                [ "$pi" = "$idx" ] && continue
                ph="${HOSTS[$pi]}"; pc="${SCNames[$pi]}"
                peer_pub="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
                [ -n "$peer_pub" ] || continue
                if [ "$peer_pub" != "$boot_pub" ]; then
                    die "${host} (${adv}): L1 genesis bootstrap differs from ${pc} on ${ph} — that is a different genesis hash and would cut this node off P2P. Unset L1_BOOTSTRAP_PUBKEYS to inherit it, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain reset."
                fi
            done
        fi
        bootstrap_env="${bootstrap_env} -e BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB='${boot_pub}' -e BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT='${boot_sat}'"
        log "${host} (${adv}): L1 genesis bootstrap output for ${#boot_pub} bytes of pubkey config"
    else
        log "WARN ${host} (${adv}): no L1 genesis bootstrap configured and no peer advertises one — if the mesh has one, this node will advertise a different genesis hash and every P2P handshake will fail (genesis hash mismatch)"
    fi
    # ── Genesis validators: part of the GENESIS HASH ─────────────────────
    # Same rule as prod-order.sh: the bootstrap outputs only fund stake and the
    # first beacon (authorship) comes from this list. Precedence: explicit env
    # → this container's live value → a peer's live value.
    local gv="${GENESIS_VALIDATORS:-}" live_gv peer_gv
    if [ -z "$gv" ]; then
        live_gv="$(live_env_value "$host" "$CONTAINER" GENESIS_VALIDATORS)" || true
        [ -n "$live_gv" ] || live_gv="$(live_env_value "$host" "$CONTAINER" L0_GENESIS_VALIDATORS)" || true
        if [ -n "$live_gv" ]; then
            gv="$live_gv"
            log "${host} (${adv}): inherited GENESIS_VALIDATORS from live container"
        fi
    fi
    if [ -z "$gv" ]; then
        for pi in "${!HOSTS[@]}"; do
            [ "$pi" = "$idx" ] && continue
            ph="${HOSTS[$pi]}"; pc="${SCNames[$pi]}"
            peer_gv="$(live_env_value "$ph" "$pc" GENESIS_VALIDATORS)" || true
            [ -n "$peer_gv" ] || peer_gv="$(live_env_value "$ph" "$pc" L0_GENESIS_VALIDATORS)" || true
            [ -n "$peer_gv" ] || continue
            gv="$peer_gv"
            log "${host} (${adv}): inherited GENESIS_VALIDATORS from ${pc} on ${ph} (must match the mesh's genesis hash)"
            break
        done
    fi
    if [ -n "$gv" ] && [ "${ALLOW_GENESIS_CHANGE:-false}" != "true" ]; then
        for pi in "${!HOSTS[@]}"; do
            [ "$pi" = "$idx" ] && continue
            ph="${HOSTS[$pi]}"; pc="${SCNames[$pi]}"
            peer_gv="$(live_env_value "$ph" "$pc" GENESIS_VALIDATORS)" || true
            [ -n "$peer_gv" ] || continue
            if [ "$peer_gv" != "$gv" ]; then
                die "${host} (${adv}): GENESIS_VALIDATORS differs from ${pc} on ${ph} — that is a different genesis hash and would cut this node off P2P. Unset the local value to inherit the mesh's list, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain reset."
            fi
        done
    fi
    local genesis_env="-e GENESIS_VALIDATORS='${gv}'"
    if [ -z "$gv" ]; then
        log "WARN ${host} (${adv}): GENESIS_VALIDATORS is empty — a fresh SOCIAL chain cannot author its first beacon without it"
    fi
    # chainlength scheduling drives the node's consensus loop (updateChain +
    # slot tick: sync, propose, attest) — and the L1 PegInWatcher. Every
    # SOCIAL node needs it, bridge or not: without it a non-bridge validator
    # never leaves genesis.
    local chainl_args="--service.schedule.chainlength=true"
    if [ -n "$vault_pubs" ]; then
        # ANCHOR_ACTIVE: light-client withdrawals advance only when this node
        # posts burn anchors to L0; anchor.active defaults to false.
        bridge_env="-e BRIDGE_ACTIVE=true -e ANCHOR_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEXLIST='${vault_pubs}' -e BRIDGE_VAULTM='${vault_m}' -e ANCHOR_L0URL='${l0url}' -e ANCHOR_L0URLS='${ANCHOR_L0URLS}'"
        log "${host} (${adv}): bridge enabled (M-of-N vault M=${vault_m} → L0 ${l0url})"
    elif [ -n "$vault_pub" ]; then
        bridge_env="-e BRIDGE_ACTIVE=true -e ANCHOR_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEX='${vault_pub}' -e ANCHOR_L0URL='${l0url}' -e ANCHOR_L0URLS='${ANCHOR_L0URLS}'"
        log "${host} (${adv}): bridge enabled (vault ${vault_pub:0:16}… → L0 ${l0url})"
    fi
    if [ -n "$bridge_env" ]; then
        if [ "$trusted_l0" = "true" ]; then
            bridge_env="${bridge_env} -e BRIDGE_TRUSTEDL0SOURCE=true"
            log "${host} (${adv}): trusted L0 source configured (BRIDGE_TRUSTEDL0SOURCE=true)"
        elif [ -n "$trusted_l0" ] && [ "$trusted_l0" != "false" ]; then
            die "${host}: BRIDGE_TRUSTED_L0_SOURCE must be true or false (got '${trusted_l0}')"
        else
            log "WARN ${host} (${adv}): BRIDGE_TRUSTED_L0_SOURCE is not true — minting and anchor watching will fail closed against ${l0url}"
        fi
        if [ -n "$issue_pub" ] && [ -n "$issue_pri" ]; then
            bridge_env="${bridge_env} -e BRIDGE_ISSUANCEPUBKEYHEX='${issue_pub}' -e BRIDGE_ISSUANCEPRIKEYHEX='${issue_pri}'"
            if [ "$trusted_l0" = "true" ]; then
                log "${host} (${adv}): issuance keys configured (mint signing enabled)"
            else
                log "${host} (${adv}): issuance keys configured (mint signing disabled until BRIDGE_TRUSTED_L0_SOURCE=true)"
            fi
        elif [ -n "$issue_pub" ] || [ -n "$issue_pri" ]; then
            die "${host}: bridge issuance pubkey and prikey must be set together"
        else
            log "WARN ${host} (${adv}): bridge enabled WITHOUT issuance keys — finalized peg-ins will be skipped"
        fi
    fi
    # Embedded notifier: explicit env wins, otherwise inherit the live
    # container so a secretless rolling restart does not silently disable it.
    local notify_enabled="${NOTIFY_ENABLED:-}" notify_chain="${NOTIFY_CHAIN:-}"
    # One embedded notifier per chain DB: subscriptions are LOCAL DB rows, not
    # chain state, so running it on every validator would create independent,
    # non-replicated subscription stores. NOTIFY_NODES selects the designated
    # node(s) (indices or advertised labels); default node 0.
    local notify_on_node=false n
    for n in $(printf '%s' "$NOTIFY_NODES" | tr ',' ' '); do
        if [ "$n" = "$idx" ] || [ "$n" = "${ADVS[$idx]}" ] || [ "$n" = "${ADVS[$idx]%%.*}" ]; then
            notify_on_node=true
        fi
    done
    local notify_key="${NOTIFY_HMAC_KEY:-}" notify_env=""
    if [ -z "$notify_enabled" ]; then
        notify_enabled="$(live_env_value "$host" "$CONTAINER" NOTIFY_ENABLED)" || true
    fi
    notify_enabled="${notify_enabled:-false}"
    if [ -z "$notify_chain" ]; then
        notify_chain="$(live_env_value "$host" "$CONTAINER" NOTIFY_CHAIN)" || true
    fi
    notify_chain="${notify_chain:-SOCIAL}"
    if [ -z "$notify_key" ]; then
        notify_key="$(live_env_value "$host" "$CONTAINER" NOTIFY_HMAC_KEY)" || true
    fi
    if [ -z "$notify_key" ] && [ -n "$NOTIFY_HMAC_KEY_FILE" ]; then
        [ -f "$NOTIFY_HMAC_KEY_FILE" ] || die "${host}: NOTIFY_HMAC_KEY_FILE not found: ${NOTIFY_HMAC_KEY_FILE}"
        notify_key="$(tr -d '\n' < "$NOTIFY_HMAC_KEY_FILE")"
    fi
    if [ "$notify_enabled" = "true" ] && [ "$notify_on_node" = true ]; then
        if [ "$NOTIFY_REQUIRE_SIGNATURE" = "true" ]; then
            [ "${#notify_key}" -ge 32 ] \
                || die "${host} (${adv}): NOTIFY_REQUIRE_SIGNATURE=true requires NOTIFY_HMAC_KEY (>=32 chars) or NOTIFY_HMAC_KEY_FILE"
        fi
        notify_env="-e NOTIFY_ENABLED=true -e NOTIFY_MODE=embedded -e NOTIFY_NET='${SERVER_NET}' -e NOTIFY_REQUIRE_SIGNATURE='${NOTIFY_REQUIRE_SIGNATURE}' -e NOTIFY_CHAIN='${notify_chain}' -e NOTIFY_HMAC_KEY='${notify_key}' -e NOTIFY_ALLOW_HTTP='${NOTIFY_ALLOW_HTTP}' -e NOTIFY_ALLOW_PRIVATE='${NOTIFY_ALLOW_PRIVATE}'"
        log "${host} (${adv}): embedded notifier enabled (chain ${notify_chain}; /notify/* on this node)"
    else
        notify_env="-e NOTIFY_ENABLED=false"
    fi
    remote "$host" "docker rm -f ${CONTAINER} >/dev/null 2>&1 || true"
    remote "$host" "docker run -d --name ${CONTAINER} --network host --restart unless-stopped" \
        "--init --stop-timeout 30$(kafka_add_hosts "$host")" \
        "-e HEALTHCHECK_PORT=${SOCIAL_PORT}" \
        "-e SERVER_APIKEY='${server_apikey}'" \
        "-e DB_PASSWORD='${db_pass}'" \
        "-e JAVA_OPTS='${JAVA_OPTS}'" \
        "-e CONSUMERIDSUFFIX='${csfx}'" \
        "${validator_env}" \
        "${bridge_env}" \
        "${notify_env}" \
        "${genesis_env}" \
        "${bootstrap_env}" \
        "${keystore_mount}" \
        "${keypass_mount}" \
        "--entrypoint java ${SOCIAL_IMAGE}:${IMAGE_TAG}" \
        "${JAVA_OPTS} ${SOCIAL_DUTY_MIGRATE_ARGS} -XX:+ExitOnOutOfMemoryError --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED -Dhazelcast.socket.bind.any=false -Dbigtangle.fee.default=${FEE_DEFAULT_SAT} -Dbigtangle.readinessTimeoutMinutes=${READINESS_TIMEOUT_MINUTES} -jar /app/app.jar" \
        "--server.port=${SOCIAL_PORT}" "--server.address=${SOCIAL_BIND}" "--server.net=${SERVER_NET}" \
        "--server.requester=${req}" \
        "--db.hostname=localhost --db.port=${DB_PORT} --db.dbName=${DB_NAME}" \
        "--db.username=${DB_USERNAME}" \
        "--server.createtable=true" \
        "${kafka_args[@]}" \
        "--gossip.port=${SOCIAL_GOSSIP_PORT}" \
        "--pos.proposeEnabled=$(propose_of "$idx")" \
        "--pos.singleProposer=$(single_of "$idx")" \
        "${chainl_args}" \
        "${p2p_args[@]}" \
        ">/dev/null" \
        || die "${host}: container start failed"
    ensure_hazelcast_firewall "$host"
    local p2p_extra=""
    if [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ]; then p2p_extra=" ${P2P_PORT}"; fi
    ensure_peer_firewall "$host" "${SOCIAL_GOSSIP_PORT}${p2p_extra}" "30303"
    ensure_caddy "$host" "$adv" "${SOCIAL_PORT}"
}

wait_api() { # $1=host $2=adv $3=api-port — up to ~4 min for first boot
    local host="$1" adv="$2" port="${3:-$SOCIAL_PORT}"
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
    die "${host}: API not up — docker logs ${CONTAINER}"
}

cmd_up() {
    require_image_tag
    if [ "$DB_PASSWORD" = "test1234" ]; then
        log "WARN: default DB_PASSWORD in use — override DB_PASSWORD in prod"
    fi
    if [ "${SOCIAL_IMAGE_PULLED:-false}" != "true" ]; then
        pull_all
        SOCIAL_IMAGE_PULLED=true
    fi
    # Rolling restart (proposer last): at least one node keeps serving while
    # each upgraded node must pass its health gate before the next is
    # touched. Any failure aborts with the remaining hosts still on the old
    # version instead of taking the whole chain down.
    local order i
    order="$(upgrade_order)" || die "bad UPGRADE_ORDER — aborting before any restart"
    # shellcheck disable=SC2086
    for i in $order; do
        start_one "$i"
        wait_api "${HOSTS[$i]}" "${ADVS[$i]}" "${SPORTS[$i]}" \
            || die "${HOSTS[$i]}: upgraded container unhealthy — aborting, remaining hosts still serve the old version"
    done
    cmd_status
}

cmd_status() {
    local rc=0 i host adv st api https
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}" adv="${ADVS[$i]}"
        st="$(remote "$host" "docker inspect -f '{{.State.Status}}' ${SCNames[$i]} 2>/dev/null" || echo missing)"
        api="down"
        remote "$host" "curl -sf -m 5 http://127.0.0.1:${SPORTS[$i]}/ >/dev/null 2>&1" && api="up"
        https="-"
        curl -fsS -m 5 "https://${adv}/" >/dev/null 2>&1 && https="up"
        printf '  %-16s %-28s container=%-10s api=%-5s https=%s\n' "$host" "$adv" "$st" "$api" "$https"
        [ "$st" = "running" ] && [ "$api" = "up" ] || rc=1
    done
    return "$rc"
}

cmd_logs() { # [N]
    local n="${1:-50}" i
    for i in "${!HOSTS[@]}"; do
        echo "===== ${HOSTS[$i]} (${ADVS[$i]}) ====="
        remote "${HOSTS[$i]}" "docker logs --tail=${n} ${SCNames[$i]} 2>&1" || true
    done
}

cmd_down() {
    local i
    for i in "${!HOSTS[@]}"; do
        log "${HOSTS[$i]}: stopping ${SCNames[$i]} (database kept)"
        remote "${HOSTS[$i]}" "docker rm -f ${SCNames[$i]} >/dev/null 2>&1 || true"
    done
}

# Reuse one setting from the live container's environment when the operator
# left the matching script var unset (deploy/upgrade separation: upgrades
# need no secrets on the workstation; explicit exports always win).
# $1=script-var  $2=live container env name  $3=host  $4=container
# One live-container value (deploy/upgrade separation: anything the operator
# left unset is reused from the running container, so restarts never need
# secrets on the workstation). $1=host $2=container $3=env-name → value/empty.
live_env_value() {
    local env="" rc=255 try
    # ssh exit 255 = dropped connection (flaky HK hosts); must not read as "var unset".
    for try in 1 2 3 4 5; do
        env="$(remote "$1" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $2 2>/dev/null")" && rc=0 || rc=$?
        [ "$rc" -ne 255 ] && break
        sleep 3
    done
    [ "$rc" -eq 255 ] && echo "[prod-social] WARN $1: ssh failed reading live $3 after retries" >&2
    printf '%s\n' "$env" | sed -n "s/^$3=//p" | head -n 1
}

# Read the DB password a live container actually uses. New containers receive
# DB_PASSWORD as an env var; older containers carried --db.password=<value> in
# their command arguments. Prints the value (empty when the container used the
# default) and returns 1 when the container config cannot be read.
live_db_password() { # $1=host $2=container
    local host="$1" cname="$2" v args
    v="$(live_env_value "$host" "$cname" DB_PASSWORD)" || true
    if [ -n "$v" ]; then printf '%s' "$v"; return 0; fi
    args="$(remote "$host" "docker inspect -f '{{range .Config.Cmd}}{{println .}}{{end}}' $cname 2>/dev/null" 2>/dev/null)" || return 1
    v="$(printf '%s\n' "$args" | awk '
        {
            for (i = 1; i <= NF; i++) {
                if (index($i, "--db.password=") == 1) {
                    print substr($i, length("--db.password=") + 1); exit
                }
                if ($i == "--db.password" && i < NF) { print $(i + 1); exit }
            }
        }')"
    printf '%s' "$v"
    return 0
}

# Preserve an inherited keystore bind mount source as the host-local path
# start_one knows after the containers are removed.
stage_inherited_mount() { # $1=host $2="-v src:dst:mode" $3=host target path; 1 = NOT preserved
    [ -n "$2" ] || return 0
    local src
    src="$(printf '%s' "$2" | sed 's/^-v //; s/:.*//')"
    [ -n "$src" ] || return 0
    [ "$src" = "$3" ] && return 0
    remote "$1" "test -s '$3' || cp -p '$src' '$3'" >/dev/null 2>&1 || return 1
    log "$1: preserved inherited keystore source $src as $3"
}

# True when this node has a validator key from any source start_one can replay.
node_has_validator_key() { # $1=node-index
    local idx="$1"
    [ -n "${PKEYS[$idx]:-}" ] && return 0
    [ "${#KEYFILES[@]}" -gt 0 ] && [ -n "${KEYFILES[$idx]:-}" ] && return 0
    [ -n "${POS_VALIDATOR_KEYFILE:-}" ] && return 0
    [ -n "${POS_VALIDATOR_KEY:-}" ] && return 0
    remote "${HOSTS[$idx]}" "test -s /data/${SCNames[$idx]}-keystore.json && test -s /data/${SCNames[$idx]}-keystore.pass" >/dev/null 2>&1 && return 0
    return 1
}
node_has_apikey() { # $1=node-index
    [ -n "${SERVER_APIKEY:-}" ] && return 0
    [ -n "$(live_env_value "${HOSTS[$1]}" "${SCNames[$1]}" SERVER_APIKEY 2>/dev/null || true)" ] && return 0
    return 1
}

# Retain everything start_one would otherwise inherit from a LIVE container.
# reset removes every container first, so anything not captured here is lost:
# the node would restart with an empty API key, a default DB password, no
# bridge vault/issuance keys, no notifier, or a different validator identity.
capture_live_node_config() { # $1=node-index
    local idx="$1"
    local host="${HOSTS[$idx]}" cname="${SCNames[$idx]}" v h m
    if [ -z "${SERVER_APIKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" SERVER_APIKEY)" || true
        if [ -n "$v" ]; then SERVER_APIKEY="$v"; export SERVER_APIKEY; log "${host} (${ADVS[$idx]}): captured SERVER_APIKEY"; fi
    fi
    if [ "$DB_PASSWORD" = "test1234" ] && [ "${DB_PASSWORD_EXPLICIT:-false}" != "true" ]; then
        if v="$(live_db_password "$host" "$cname")"; then
            if [ -n "$v" ]; then
                DB_PASSWORD="$v"
                log "${host} (${ADVS[$idx]}): captured DB_PASSWORD"
            fi
        else
            die "reset refused: cannot read the live DB password of ${cname} on ${host} — export DB_PASSWORD before reset (or keep the container running so its environment or command arguments can be read)"
        fi
    fi
    if [ -z "${BRIDGE_VAULT_PUBKEYS:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEXLIST)" || true
        [ -n "$v" ] && BRIDGE_VAULT_PUBKEYS="$v" && log "${host} (${ADVS[$idx]}): captured bridge vault pubkey list"
    fi
    if [ -n "${BRIDGE_VAULT_PUBKEYS:-}" ] && [ -z "${BRIDGE_VAULT_M:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTM)" || true
        [ -n "$v" ] && BRIDGE_VAULT_M="$v"
    fi
    if [ -z "${BRIDGE_VAULT_PUBKEYS:-}" ] && [ -z "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$v" ] && BRIDGE_VAULT_PUBKEY="$v" && log "${host} (${ADVS[$idx]}): captured bridge vault pubkey"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PUBKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPUBKEYHEX)" || true
        [ -n "$v" ] && BRIDGE_ISSUANCE_PUBKEY="$v" && log "${host} (${ADVS[$idx]}): captured issuance pubkey"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PRIKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPRIKEYHEX)" || true
        [ -n "$v" ] && BRIDGE_ISSUANCE_PRIKEY="$v" && log "${host} (${ADVS[$idx]}): captured issuance prikey"
    fi
    if [ -z "${BRIDGE_TRUSTED_L0_SOURCE:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_TRUSTEDL0SOURCE)" || true
        [ -n "$v" ] && BRIDGE_TRUSTED_L0_SOURCE="$v" && log "${host} (${ADVS[$idx]}): captured BRIDGE_TRUSTEDL0SOURCE"
    fi
    if [ -z "${NOTIFY_ENABLED:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_ENABLED)" || true
        [ -n "$v" ] && NOTIFY_ENABLED="$v"
    fi
    if [ -z "${NOTIFY_HMAC_KEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_HMAC_KEY)" || true
        [ -n "$v" ] && NOTIFY_HMAC_KEY="$v"
    fi
    if [ -z "${PKEYS[$idx]:-}" ] \
        && { [ "${#KEYFILES[@]}" -eq 0 ] || [ -z "${KEYFILES[$idx]:-}" ]; } \
        && [ -z "${POS_VALIDATOR_KEYFILE:-}" ]; then
        v="$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY)" || true
        if [ -n "$v" ]; then
            if [ "${#PKEYS[@]}" -eq 0 ]; then
                for h in "${HOSTS[@]}"; do PKEYS+=(""); done
            fi
            PKEYS[$idx]="$v"
            log "${host} (${ADVS[$idx]}): captured POS_VALIDATOR_KEY"
        fi
    fi
    m="$(inherit_mount /validator-keystore.json "$host" "$cname" 2>/dev/null || true)"
    stage_inherited_mount "$host" "$m" "/data/${cname}-keystore.json" \
        || die "${host}: cannot preserve the live keystore mount (${m}) — stage it to /data/${cname}-keystore.json before reset"
    m="$(inherit_mount /validator-keystore.pass "$host" "$cname" 2>/dev/null || true)"
    stage_inherited_mount "$host" "$m" "/data/${cname}-keystore.pass" \
        || die "${host}: cannot preserve the live keystore password mount (${m}) — stage it to /data/${cname}-keystore.pass before reset"
}

# Preserve the L1 genesis bootstrap across a reset.
# `reset` removes every container before it redeploys, so start_one can no
# longer inherit the value from a live node (or from a peer). Capture it from
# the running mesh first: the bootstrap outputs are part of the genesis hash,
# so dropping them would silently create a different chain.
capture_live_genesis_bootstrap() {
    [ -n "${L1_BOOTSTRAP_PUBKEYS:-}" ] && return 0
    [ "${ALLOW_GENESIS_CHANGE:-false}" = "true" ] && return 0
    local i pub sat
    for i in "${!HOSTS[@]}"; do
        pub="$(live_env_value "${HOSTS[$i]}" "${SCNames[$i]}" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
        [ -n "$pub" ] || continue
        sat="$(live_env_value "${HOSTS[$i]}" "${SCNames[$i]}" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
        L1_BOOTSTRAP_PUBKEYS="$pub"
        L1_BOOTSTRAP_SAT="${sat:-33000000000}"
        log "reset: preserving the live L1 genesis bootstrap from ${SCNames[$i]} on ${HOSTS[$i]} (the genesis hash would change without it)"
        return 0
    done
    log "WARN reset: no live node advertises an L1 genesis bootstrap — the rebuilt chain will have none (export L1_BOOTSTRAP_PUBKEYS if that is wrong)"
}

# Reads L0's live bootstrap spec (0:<genesisHash>:<validatorSetHex>) from its
# getBridgeBootstrapState endpoint. Used by the coordinated-reset guard and
# to pass exactly L0's fresh spec to the re-cut SOCIAL nodes.
l0_live_bootstrap_spec() {
    local url="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
    local response spec
    response="$(curl -fsS -m 10 -X POST "${url%/}/getBridgeBootstrapState" \
        -H 'Content-Type: application/json' -d '{}' 2>/dev/null)" || return 1
    spec="$(printf '%s' "$response" | grep -oE '0:[0-9a-fA-F]{64}:[0-9a-fA-F]+' | head -n 1)"
    [ -n "$spec" ] || return 1
    printf '%s' "$spec"
}

# Previous L0 genesis hash for a coordinated reset. Never read from
# BRIDGE_BOOTSTRAP_STATES, which carries the NEW spec during the reset.
previous_l0_genesis_hash() {
    local hash="${SOCIAL_PREVIOUS_L0_GENESIS:-}" old_bootstrap
    if [ -z "$hash" ]; then
        old_bootstrap="$(live_env_value "${HOSTS[0]}" "${SCNames[0]}" BRIDGE_BOOTSTRAP_STATES 2>/dev/null || true)"
        if [ -n "$old_bootstrap" ]; then
            hash="$(printf '%s' "$old_bootstrap" | tr ';|' '\n\n' \
                | sed -n 's/^L0=0:\([0-9a-fA-F]\{64\}\):.*/\1/p' | head -n 1)"
        fi
    fi
    [ -n "$hash" ] || return 1
    printf '%s' "$hash"
}

# One bind-mount of the live container, re-applied when the operator did not
# stage a new file (keystore upgrades stay secretless). $1=container-dest
# $2=host $3=container → "-v src:dst:mode" or empty.
inherit_mount() {
    local out="" rc=255 try
    for try in 1 2 3 4 5; do
        out="$(remote "$2" "docker inspect -f '{{range .Mounts}}{{println .Source .Destination .Mode}}{{end}}' $3 2>/dev/null")" && rc=0 || rc=$?
        [ "$rc" -ne 255 ] && break
        sleep 3
    done
    printf '%s\n' "$out" | awk -v dst="$1" '$2 == dst {print "-v " $1 ":" $2 ":" $3; exit}'
}

# Stage a local key file onto a host for a read-only container mount
# (owner = container UID, mode 400 — host root can still read it, which is
# the documented boundary in pass.md). $1=local $2=host $3=remote-path.
stage_keyfile() {
    [ -f "$1" ] || die "key file not found: $1"
    local user tmp
    user="$(ssh_user_of "$2")"
    # Non-root logins cannot write /data directly: upload to a private temp
    # path first, then install it (as root via remote/sudo) and remove the copy.
    tmp="/tmp/.stage-$$-${3##*/}"
    # shellcheck disable=SC2029,SC2086
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$1" "${user}@${2}:${tmp}" \
        || die "$2: cannot stage $1"
    remote "$2" "install -D -m 400 '${tmp}' '${3}' && chown 10001:10001 '${3}'; rc=\$?; rm -f '${tmp}'; exit \$rc" \
        || die "$2: cannot protect $3"
    log "$2: staged ${1##*/} -> $3 (uid 10001, mode 400)"
}

cmd_firewall() { # re-apply firewall rules on every host (no restarts)
    local i
    for i in "${!HOSTS[@]}"; do
        ensure_hazelcast_firewall "${HOSTS[$i]}"
        local p2p_extra=""
        if [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ]; then p2p_extra=" ${P2P_PORT}"; fi
        ensure_peer_firewall "${HOSTS[$i]}" "${SGOSSIP[$i]}${p2p_extra}" "30303"
    done
}

cmd_deploy_key() { # $1=node-index $2=local keystore $3=local password file
    local idx="${1:-}" kf="${2:-}" kpf="${3:-}" host cname
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "key requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
    [ -n "$kf" ] && [ -f "$kf" ] || die "keystore file not found: ${kf:-<empty>}"
    [ -n "$kpf" ] && [ -f "$kpf" ] || die "password file not found: ${kpf:-<empty>}"
    host="${HOSTS[$idx]}"
    cname="${SCNames[$idx]}"
    stage_keyfile "$kf" "$host" "/data/${cname}-keystore.json"
    stage_keyfile "$kpf" "$host" "/data/${cname}-keystore.pass"
    log "${host} (${ADVS[$idx]}): staged validator key for ${cname}; no container started"
}

cmd_nodes() {
    local i
    for i in "${!HOSTS[@]}"; do
        printf '%s %s %s %s %s %s\n' "$i" "${HOSTS[$i]}" "${ADVS[$i]}" "${SPORTS[$i]}" "${SCNames[$i]}" "${SOCIAL_IMAGE}"
    done
}

cmd_up_one() { # $1=node index — single-node rolling-upgrade step (no DB wipe)
    local idx="${1:-}"
    require_image_tag
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "up-one requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
    start_one "$idx"
    wait_api "${HOSTS[$idx]}" "${ADVS[$idx]}" "${SPORTS[$idx]}"
}

reset_db() { # $1=host-index — drop the node's SOCIAL database
    local idx="$1" host="${HOSTS[$1]}" db="${SDBNS[$1]}" pgc
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || die "${host}: no running postgres container found"
    log "${host}: dropping database ${db} in ${pgc} (shared server — DB only)"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'DROP DATABASE IF EXISTS ${db} WITH (FORCE);'" \
        || die "${host}: cannot drop database ${db}"
}

# Reset preflight (2026-12-26 review): every host's postgres must be running
# and accept psql as DB_USERNAME BEFORE cmd_down/drop. A stopped, renamed or
# unreachable postgres on a later host used to abort only after every node was
# removed and the earlier hosts' databases were already dropped.
reset_pg_preflight() {
    local i host pgc db
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        db="${SDBNS[$i]}"
        pgc="$(pg_running_container_of "$i")"
        [ -n "$pgc" ] \
            || die "${host}: no running postgres container found — refusing reset before dropping ${db}"
        remote "$host" "docker ps --format '{{.Names}}' | grep -qx '${pgc}'" \
            || die "${host}: postgres container ${pgc} is not running — refusing reset before dropping ${db}"
        remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -tAc 'SELECT 1'" 2>/dev/null \
            | grep -qx '1' \
            || die "${host}: cannot run psql as ${DB_USERNAME} in postgres ${pgc} — refusing reset before dropping ${db}"
    done
}

SOCIAL_KAFKA_CHAINS="${SOCIAL_KAFKA_CHAINS:-SOCIAL}"

kafka_purge_preflight() {
    if [ "${RUN_KAFKA:-true}" != "true" ]; then
        if [ "${ALLOW_KAFKA_PURGE_SKIP:-false}" != "true" ]; then
            die "Kafka purge skipped (RUN_KAFKA=${RUN_KAFKA}): refusing reset: stale pre-reset blocks would replay forever. Set ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
        fi
        log "WARN: Kafka purge skipped by explicit operator opt-out (RUN_KAFKA=${RUN_KAFKA}, ALLOW_KAFKA_PURGE_SKIP=true): stale blocks may replay"
        return 0
    fi
    local script="${KAFKA_PURGE_SCRIPT:-$(cd "$(dirname "$0")" && pwd)/kafka/prod-kafka.sh}"
    [ -x "$script" ] || die "Kafka purge helper ${script} not found or not executable: refusing reset: stale pre-reset blocks (Kafka default retention 3 days, KAFKA_RETENTION_MS=259200000) could replay. Restore the helper or set RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
    KAFKA_CHAINS="${SOCIAL_KAFKA_CHAINS}" SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$script" check \
        || die "Kafka broker not reachable or controller quorum unavailable via ${script} — refusing reset: a purge after cmd_down would leave every node removed and every database dropped without a reachable broker/controller majority"
    log "Kafka broker and controller quorum healthy (checked before reset)"
    return 0
}

purge_kafka() { # chain topics only; dai's social.v1 is a different topic and is kept
    local script
    kafka_purge_preflight
    [ "${RUN_KAFKA:-true}" = "true" ] || return 0
    script="${KAFKA_PURGE_SCRIPT:-$(cd "$(dirname "$0")" && pwd)/kafka/prod-kafka.sh}"
    log "purging Kafka topics for chain ${SOCIAL_KAFKA_CHAINS}"
    KAFKA_CHAINS="${SOCIAL_KAFKA_CHAINS}" SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$script" purge \
        || die "Kafka purge failed — refusing reset"
}

cmd_reset() {
    [ "${1:-}" = "--yes" ] || die "reset drops the SOCIAL databases on ${HOSTS[*]} (new genesis) — pass --yes"
    # C2/C3 guard (2026-12-26 review): SOCIAL enables the decentralized bridge
    # light client from genesis. An L1-only reset while L0 keeps the old
    # bridge state double-mints carried-over locks and strands anchors, so
    # refuse before touching any container, database or topic.
    if [ "$SOCIAL_RESET_WITH_L0" != "true" ]; then
        die "reset refused: the SOCIAL light-client bridge is enabled from genesis. An L1-only reset double-mints carried-over locks and strands L0 anchors; reset L0 and SOCIAL together, update BRIDGE_BOOTSTRAP_STATES on every node, and set SOCIAL_RESET_WITH_L0=true to confirm."
    fi
    log "reset: SOCIAL_RESET_WITH_L0=true acknowledged — L0 must be re-cut together with this SOCIAL genesis"
    require_image_tag
    # The flag alone is not proof: verify L0's live genesis really differs from
    # the L0 genesis the running SOCIAL mesh was using, then pass exactly the
    # live L0 spec to the fresh SOCIAL nodes. The previous hash comes from
    # SOCIAL_PREVIOUS_L0_GENESIS or the live container, never from
    # BRIDGE_BOOTSTRAP_STATES (which carries the new spec).
    local old_l0_hash fresh_l0_spec
    old_l0_hash="$(previous_l0_genesis_hash)" \
        || die "reset refused: no previous L0 genesis hash is available. Record it from the running SOCIAL container or set SOCIAL_PREVIOUS_L0_GENESIS=<old L0 genesis hash> before resetting, so the re-cut can be verified."
    fresh_l0_spec="$(l0_live_bootstrap_spec)" \
        || die "reset refused: cannot read L0's current bootstrap from ${BRIDGE_L0_URL:-https://eu1.bigtangle.org}/getBridgeBootstrapState — bring the freshly re-cut L0 up before resetting SOCIAL"
    if [ "$(printf '%s' "$fresh_l0_spec" | cut -d: -f1)" != "0" ] \
        || [ "$(printf '%s' "$fresh_l0_spec" | cut -d: -f2 | tr 'A-F' 'a-f')" = "$(printf '%s' "$old_l0_hash" | tr 'A-F' 'a-f')" ]; then
        die "reset refused: L0 still serves its pre-reset genesis ${old_l0_hash} — re-cut L0 first (prod.sh reset with L0_RESET_WITH_L1=true), bring it up, then reset SOCIAL with SOCIAL_RESET_WITH_L0=true"
    fi
    BRIDGE_BOOTSTRAP_STATES="L0=${fresh_l0_spec}"
    log "reset: fresh L0 bootstrap for SOCIAL: L0=${fresh_l0_spec} (replaces previous L0 genesis ${old_l0_hash})"
    preflight_genesis_validators
    # Finding 1 (2026-12-26 review): capture and validate every per-node input
    # BEFORE cmd_down removes the live containers. Otherwise the fresh chain
    # comes up with no vault/issuance keys, an empty API key or no validator
    # identity, and only fails after the databases are already dropped.
    local ci kf kpf
    for ci in "${!HOSTS[@]}"; do
        if [ "${#KEYFILES[@]}" -gt 0 ]; then kf="${KEYFILES[$ci]:-}"; else kf="${POS_VALIDATOR_KEYFILE:-}"; fi
        if [ "${#KEYPASSFILES[@]}" -gt 0 ]; then kpf="${KEYPASSFILES[$ci]:-}"; else kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"; fi
        if [ -n "$kf" ]; then
            [ -n "$kpf" ] || die "reset refused: ${ADVS[$ci]} has a validator keystore file without a password file"
            [ -f "$kf" ] || die "reset refused: validator keystore file not found: ${kf}"
            [ -f "$kpf" ] || die "reset refused: validator keystore password file not found: ${kpf}"
        fi
        capture_live_node_config "$ci"
        if [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ] && ! node_has_validator_key "$ci"; then
            die "reset refused: ${ADVS[$ci]} has no resolvable validator key (keystore, POS_VALIDATOR_KEYS/KEY or live container) — it would come back as a non-validator. Export the key/keystore, or set ALLOW_NO_VALIDATOR=true if intended."
        fi
    done
    if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_NO_APIKEY:-false}" != "true" ]; then
        for ci in "${!HOSTS[@]}"; do
            node_has_apikey "$ci" \
                || die "reset refused: ${ADVS[$ci]} has no API key from env or live container (Mainnet requires SERVER_APIKEY; set ALLOW_NO_APIKEY=true to explicitly accept the risk)"
        done
    fi
    { [ -n "${BRIDGE_VAULT_PUBKEYS:-}" ] || [ -n "${BRIDGE_VAULT_PUBKEY:-}" ]; } \
        || die "reset refused: no bridge vault configuration is available (BRIDGE_VAULT_PUBKEYS/BRIDGE_VAULT_M or BRIDGE_VAULT_PUBKEY). Export it or keep the live container running so reset can capture it; a fresh SOCIAL chain with the genesis-fixed light-client bridge cannot start without it."
    if [ -n "${BRIDGE_ISSUANCE_PUBKEY:-}" ] || [ -n "${BRIDGE_ISSUANCE_PRIKEY:-}" ]; then
        [ -n "${BRIDGE_ISSUANCE_PUBKEY:-}" ] && [ -n "${BRIDGE_ISSUANCE_PRIKEY:-}" ] \
            || die "reset refused: bridge issuance pubkey and prikey must be set together"
    fi
    if [ -n "${BRIDGE_TRUSTED_L0_SOURCE:-}" ] \
        && [ "$BRIDGE_TRUSTED_L0_SOURCE" != "true" ] && [ "$BRIDGE_TRUSTED_L0_SOURCE" != "false" ]; then
        die "reset refused: BRIDGE_TRUSTED_L0_SOURCE must be true or false (got '${BRIDGE_TRUSTED_L0_SOURCE}')"
    fi
    upgrade_order_preflight
    notify_preflight
    kafka_purge_preflight
    reset_pg_preflight
    capture_live_genesis_bootstrap
    # Pull the pinned image on every host before anything is destroyed: a
    # failed pull must not leave the databases dropped with no image to boot.
    log "reset: pulling ${SOCIAL_IMAGE}:${IMAGE_TAG} on every host before cmd_down"
    pull_all
    SOCIAL_IMAGE_PULLED=true
    cmd_down
    local i
    for i in "${!HOSTS[@]}"; do
        reset_db "$i"
    done
    purge_kafka
    log "databases reset; redeploying ${SOCIAL_IMAGE}:${IMAGE_TAG}"
    if [ -z "${SOCIAL_DUTY_MIGRATE_ARGS:-}" ]; then
        SOCIAL_DUTY_MIGRATE_ARGS="-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0"
    fi
    cmd_up
}

usage() { sed -n '2,/^set -euo/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; }

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "$@" ;;
    down) shift; cmd_down "$@" ;;
    reset) shift; cmd_reset "$@" ;;
    up-one) shift; cmd_up_one "$@" ;;
    key) shift; cmd_deploy_key "$@" ;;
    nodes) shift; cmd_nodes "$@" ;;
    firewall) shift; cmd_firewall "$@" ;;
    *) usage; exit 1 ;;
esac
