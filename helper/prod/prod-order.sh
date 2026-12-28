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
#     BRIDGE_VAULT_PUBKEYS (CSV of the chain's vault signer pubkeys) and
#     BRIDGE_VAULT_M (threshold) configure the production 2-of-3 P2SH vault;
#     the legacy single-key BRIDGE_VAULT_PUBKEY remains for old/test chains.
#     BRIDGE_BOOTSTRAP_STATES carries the L0 genesis bootstrap spec
#     ("L0=0:<genesisHash>:<validatorSetHex>") in light-client mode and is
#     forwarded to every ORDER node when set.
#   Example deploy:
#     k=/home/jcui/keys/validators
#     export POS_VALIDATOR_KEYS="$(grep -h ^POS_VALIDATOR_KEY= $k/ordermatch-0.env $k/ordermatch-1.env | cut -d= -f2 | paste -sd, -)"
#     set -a; . $k/issuance-order.env; set +a
#     BRIDGE_VAULT_PUBKEYS=<csv of chain vault pubkeys> BRIDGE_VAULT_M=2 prod-order.sh up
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
#   prod-order.sh reset     coordinated fresh cut of L0 + ORDER: stop nodes,
#                           capture the full per-node config from the live
#                           containers, validate it, DROP the ordermatch
#                           databases, purge the ordermatch Kafka topics, then up
#                           (destructive — requires --yes, ORDER_RESET_WITH_L0=true,
#                           ORDER_RESET_KEEP_BIG=0 and ORDER_PREVIOUS_L0_GENESIS or
#                           a running live container that still has the old
#                           BRIDGE_BOOTSTRAP_STATES). The fresh genesis carries
#                           nothing over; fund it from the fresh L0 with
#                           init-setup or peg-ins. Legacy carry-over reset modes
#                           (ORDER_RESET_KEEP_BIG=1 / ORDER_RESET_CARRYOVER=1)
#                           are retired: every current ORDER chain enables the
#                           bridge light client from genesis, so old BIG has no
#                           L0 vault collateral to burn against.
#   prod-order.sh init-setup  peg NEW L0 BIG into the running chain (explicit top-up;
#                           re-runnable, needs an active validator, a configured
#                           bridge vault, and the L0 wallet)
#   prod-order.sh big-snapshot  write the current unspent BIG ledger (address,sat),
#                           the genesis carry-over CSV (address,pubkey,value) and the
#                           bridge peg-in skip list, each with a sha256, under
#                           ORDER_BIG_SNAPSHOT_DIR (read-only diagnostic)
#   prod-order.sh big-report [CSV]  compare the live BIG total with a snapshot
#                           (default: the newest snapshot)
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
#   prod-order.sh key IDX KEYFILE PASSFILE  stage ONE node's validator keystore
#                           and password file without starting the node
#   prod-order.sh nodes       list nodes as "idx host advertised api-port container image"
#
# Genesis funding: ORDER's genesis mints no BIG (only L0 does). A supported
# reset is a coordinated fresh cut that carries nothing over; `init-setup`
# (or fresh peg-ins from the fresh L0) funds the chain explicitly. Legacy
# genesis carry-over / bridge re-mint modes are retired because the
# light-client bridge is genesis-fixed on every current L1 chain. Neither
# staking nor init-setup stakes the validators — run
# `add-validator.sh register --chain order` afterwards. ORDER_GENESIS_CSV is
# rejected (only L0 genesis mints the full supply).
#
#   ORDER_INIT_PEGIN=1        run the init-setup (0 disables it)
#   ORDER_INIT_BIG=33000      whole BIG per beneficiary
#   ORDER_INIT_WALLET         L0 PQ wallet holding the BIG
#                             (default /home/jcui/keys/validators/v1.json)
#   ORDER_INIT_L0_URL         L0 API for the lock (default BRIDGE_L0_URL)
#   ORDER_INIT_PUBKEYS        CSV override; otherwise VALIDATOR_PUBKEY= is
#                             read from ORDER_VALIDATOR_ENV_DIR/ordermatch-*.env
#   ORDER_VALIDATOR_ENV_DIR   default /home/jcui/keys/validators
#   ORDER_INIT_WAIT_SEC=1800  L0-finality + L1-mint wait per beneficiary
#   ORDER_RESET_KEEP_BIG=0    REQUIRED for the supported coordinated fresh cut
#                             (1 = retired legacy carry-over, refused)
#   ORDER_RESET_CARRYOVER     retired legacy flag (ignored by reset; carry-over
#                             is refused via ORDER_RESET_KEEP_BIG=1)
#   ORDER_BIG_SNAPSHOT_DIR    where the pre-drop audit snapshot is written
#                             (default helper/prod/big-snapshots)
#   ORDER_CARRYOVER_HOST_FILE / ORDER_PEG_IN_SKIP_HOST_FILE /
#   ORDER_BRIDGE_LOCKS_HOST_FILE
#                             host paths bind-mounted into every node
#                             (default /data/ordermatch-genesis-carryover.csv,
#                             /data/ordermatch-peg-in-skip.txt and
#                             /data/ordermatch-bridge-locks.csv)
#   ORDER_RESET_VERIFY_SEC    how long reset waits for the ledger to reappear
#                             (default 600)
#   ORDER_PREVIOUS_L0_GENESIS old L0 genesis hash recorded before a coordinated
#                             reset; validates the fresh L0 spec when the old
#                             container is already gone
#   ORDER_RESET_WITH_L0=true  acknowledge the coordinated L0+ORDER fresh cut
#                             (requires ORDER_RESET_KEEP_BIG=0; no collateral
#                             preservation override exists)
#   ORDER_RESET_TOKENS_CARRIED=true
#                             legacy carry-over guard override; only relevant to
#                             the standalone big-snapshot diagnostic
#   ORDER_RESET_VERIFY_STRICT  legacy verification flag (no carry-over to verify)
#   ALLOW_SKIP_BIG_SNAPSHOT   proceed even if the pre-drop ledger cannot be read
#                             (default false: fail closed)
#   ALLOW_CARRYOVER_UNSAFE    legacy big-snapshot guard override (no effect on a
#                             coordinated fresh cut)
#   ALLOW_BIG_SNAPSHOT_DIVERGENCE
#                             legacy big-snapshot guard override
#
# A coordinated fresh cut stages no carry-over/skip/lock-list files and removes
# any stale ones after the old containers stop. The carry-over and the lock list
# (when present from an old cut) are part of the GENESIS HASH; the skip list is
# the producer-side guard. Every node must mount the SAME files, and they must
# persist under
# /data so a later restart/adopt does not change the genesis. The lock list
# records each pre-reset L1 lock as carried or consumed; L1 consensus rejects
# minting any listed lock and allows exactly one burn of a carried lock.
#
# The init-setup refuses to start unless the bridge vault is configured
# (BRIDGE_VAULT_PUBKEYS for the production 2-of-3 P2SH vault, or legacy
# BRIDGE_VAULT_PUBKEY) and an L1 genesis bootstrap is configured: with no
# genesis BIG no proposer can be elected, so the peg-in mint could never
# confirm (ALLOW_NO_L1_BOOTSTRAP=true overrides deliberately). A carry-over
# reset needs neither: its genesis already funds the chain.
#
# L1 genesis bootstrap: L1_BOOTSTRAP_PUBKEYS (CSV of validator pubkeys) plus
# L1_BOOTSTRAP_SAT (default 33000000000) become the genesis coinbase outputs
# BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB/_SAT. They are part of the GENESIS HASH:
# a node without them advertises a different genesis and every P2P handshake
# fails with "genesis hash mismatch" (no peers, Kafka/requester-only recovery).
# When unset, the value is inherited from the node's live container and then
# from a peer's live container; a value that disagrees with a peer is refused
# unless ALLOW_GENESIS_CHANGE=true (deliberate chain reset). A genesis
# carry-over replaces the bootstrap (the bootstrap env is suppressed).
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
#   ORDER_FEE_DEFAULT (default 1000 — the chain-parameter fee the code uses; the JVM
#     -Dbigtangle.fee.default for every ORDER node; all nodes MUST use the
#     same value or their fee validation diverges),
#   NOTIFY_ENABLED (default false — run the payment notifier inside the ORDER
#     server instead of a separate notifier process; requires NOTIFY_HMAC_KEY),
#   NOTIFY_HMAC_KEY / NOTIFY_HMAC_KEY_FILE  shared HMAC master key (>= 32 chars)
#   NOTIFY_REQUIRE_SIGNATURE (default false — unsigned callbacks; the receiver
#     verifies the payment itself. true requires NOTIFY_HMAC_KEY and signs),
#     for every ORDER node; subscriptions live in the shared DB,
#   NOTIFY_CHAIN (default ORDER — payload label),
#   NOTIFY_NODES (CSV of node indices/advertised labels that run the
#     embedded notifier; default 0 — subscriptions are local DB rows,
#     not chain state, so keep one notifier per chain DB)
#   NOTIFY_ALLOW_HTTP / NOTIFY_ALLOW_PRIVATE (default false; development only),
#   ORDER_KAFKA_CHAINS (default ordermatch — KAFKA_CHAINS for the purge step),
#   RUN_KAFKA (default true — false disables the Kafka producer + streams on
#     this chain and skips the reset purge; a reset then also needs
#     ALLOW_KAFKA_PURGE_SKIP=true),
#   KAFKA_BOOTSTRAP (default the 3 prod mirrors; ignored when RUN_KAFKA=false),
#   ORDER_XMX_MAP (host=heap list, default "hk1004.bigt.ai=1200m"; replaces
#     -Xmx in JAVA_OPTS for every node on that host — the 3.7 GiB HK box also
#     runs SOCIAL, PostgreSQL and MinIO, and a 2500m ORDER heap swapped ~1 GiB
#     there and stalled block connects on 2026-11-16),
#   SERVER_APIKEY, JAVA_OPTS.
#   UPGRADE_ORDER (CSV host indices, default reverse order so index 0
#     restarts LAST; e.g. "1,0" or "0" for a single node).
#   Launch gates (fail-closed on Mainnet unless noted; each accepts an explicit
#   opt-out for test/emergency use): IMAGE_TAG (required, no default),
#   ALLOW_NO_APIKEY, ALLOW_NO_VALIDATOR (resync), ALLOW_PLAIN_HTTP,
#   ALLOW_KAFKA_PURGE_SKIP, ALLOW_SINGLE_HOST_QUORUM.
#   DB_PASSWORD default is WARN-only (host-local postgres).
set -euo pipefail

TOPO_ENV="${TOPOLOGY_ENV:-$(cd "$(dirname "$0")" && pwd)/topology.env}"
if [ ! -f "$TOPO_ENV" ]; then
    echo "missing production topology file: $TOPO_ENV" >&2
    exit 1
fi
. "$TOPO_ENV"

SSH_USER="${SSH_USER:-root}"
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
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
# True once reset has already passed the pre-down quorum/image checks; cmd_up
# then does not repeat them after the old containers are gone.
ORDER_IMAGE_PULLED=false
ORDER_QUORUM_CHECKED=false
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
DB_PASSWORD_EXPLICIT=false
if [ -n "${DB_PASSWORD:-}" ]; then DB_PASSWORD_EXPLICIT=true; fi
DB_PASSWORD="${DB_PASSWORD:-test1234}"
# Per-host postgres pinning (CSV parallel to ORDER_HOSTS; default derives
# social-pg on s1001, l0-pg on s2001 — the order nodes share those servers
# with the social nodes under a different database; a co-located 2nd node on
# a host reuses that host's postgres with a DISTINCT database).
# s1001 runs 8 pg containers, so auto-detect (first postgres container) picks
# the wrong DB — override explicitly via env only when the inventory changes.
PG_CONTAINERS="${PG_CONTAINERS:-${ORDER_PG_CONTAINERS:-}}"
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
# Fresh-chain duty migration (see prod.sh L0_DUTY_MIGRATE_ARGS): reset sets
# the floor-0 flags for the first start of every fresh ORDER seed; unset on a
# running chain.
ORDER_DUTY_MIGRATE_ARGS="${ORDER_DUTY_MIGRATE_ARGS:-}"
# Per-host heap cap (host=size CSV), same mechanism as SOCIAL_XMX_MAP: the HK
# Lighthouse node has 3.7 GiB total and co-hosts SOCIAL, PostgreSQL and MinIO.
ORDER_XMX_MAP="${ORDER_XMX_MAP:-hk1004.bigt.ai=1200m}"
# Container readiness gate (matches the live boot flag -Dbigtangle.readinessTimeoutMinutes=3).
READINESS_TIMEOUT_MINUTES="${READINESS_TIMEOUT_MINUTES:-3}"
# ORDER transaction fee in the token's smallest unit (6 decimals): 1 BIG.
# Coin.FEE_DEFAULT is a static final read at JVM startup, so this must be a
# -D flag and identical on every ORDER node. Override only for a deliberate
# chain-wide fee change (all nodes together).
ORDER_FEE_DEFAULT="${ORDER_FEE_DEFAULT:-1000}"
# wait_api readiness poll budget (iterations × 3 s). Kafka Streams rebalance
# after a node restart can exceed the old hard-coded 120 s, which aborted the
# health gate on a node that was actually serving (DB already OK). 200 × 3 s.
READINESS_WAIT_ITER="${READINESS_WAIT_ITER:-200}"
# Validator/bridge mode (all default off). POS_VALIDATOR_KEY turns this L1 node
# into an ordermatch validator; BRIDGE_VAULT_PUBKEYS + BRIDGE_VAULT_M (or the
# legacy single-key BRIDGE_VAULT_PUBKEY) plus BRIDGE_L0_URL enable the bridge
# so the node mints L0 vault peg-ins (chainId ordermatch) to the beneficiary.
# BRIDGE_ISSUANCE_PUBKEY/BRIDGE_ISSUANCE_PRIKEY (dedicated issuance pair, R4)
# sign that wrapped mint — without them finalized peg-ins are skipped.
# BRIDGE_TRUSTED_L0_SOURCE=true explicitly trusts BRIDGE_L0_URL as the lock
# existence/finality source; minting and the anchor watcher fail closed without
# it. It is passed to the container as BRIDGE_TRUSTEDL0SOURCE and inherited
# from the live container on restarts.
# POS_VALIDATOR_KEYS (optional CSV parallel to ORDER_HOSTS) sets a distinct
# validator seed per host, falling back to POS_VALIDATOR_KEY for all hosts.
# ALLOW_NO_VALIDATOR (default false) lets `resync` restart a node whose validator
# key is not configured (it would return as a non-validator). Only for nodes
# that are intentionally not validating.
POS_VALIDATOR_KEY="${POS_VALIDATOR_KEY:-}"
POS_VALIDATOR_KEYS="${POS_VALIDATOR_KEYS:-}"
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
# Runs inside the ORDER server (no separate notifier process). It reads this
# node's chain DB and serves /notify/* on the API port. Every ORDER node must
# use the same HMAC master key: subscriptions live in the shared DB, and any
# node may deliver them. NOTIFY_ENABLED defaults off; when enabled the key is
# required (>= 32 chars) and is inherited from the live container on restarts.
NOTIFY_ENABLED="${NOTIFY_ENABLED:-}"
NOTIFY_CHAIN="${NOTIFY_CHAIN:-ORDER}"
NOTIFY_NODES="${NOTIFY_NODES:-0}"
NOTIFY_REQUIRE_SIGNATURE="${NOTIFY_REQUIRE_SIGNATURE:-false}"
NOTIFY_HMAC_KEY="${NOTIFY_HMAC_KEY:-}"
NOTIFY_HMAC_KEY_FILE="${NOTIFY_HMAC_KEY_FILE:-}"
NOTIFY_ALLOW_HTTP="${NOTIFY_ALLOW_HTTP:-false}"
NOTIFY_ALLOW_PRIVATE="${NOTIFY_ALLOW_PRIVATE:-false}"

log() { echo "[prod-order] $*"; }
die() { echo "[prod-order] FAIL: $*" >&2; exit 1; }

PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
# Chain reset controls (see cmd_reset): drop the ordermatch databases, purge
# the bigtangle-*-ordermatch Kafka topics (the mirror retains data for 3 days
# by default, KAFKA_RETENTION_MS default 259200000 ms — pre-reset blocks would
# otherwise replay within that window), then cmd_up.
RUN_KAFKA="${RUN_KAFKA:-true}"
# Bitcoin-style P2P transport (opt-in). P2P_PORT is the single inter-node port;
# seeds default to the other chain hosts on that port. Kafka stays optional.
P2P_ENABLED="${P2P_ENABLED:-${ORDER_P2P_ENABLED:-false}}"
P2P_PORT="${P2P_PORT:-${ORDER_P2P_PORT:-0}}"
P2P_SEEDS="${P2P_SEEDS:-}"
P2P_MAX_PEERS="${P2P_MAX_PEERS:-64}"
# L1 genesis bootstrap: comma-separated validator pubkeys that each receive a
# small genesis output so a fresh chain can stake its first validators.
L1_BOOTSTRAP_PUBKEYS="${L1_BOOTSTRAP_PUBKEYS:-}"
# Genesis validators: the bootstrap set that may author the FIRST beacon. The
# bootstrap outputs above only FUND stake; the resulting STAKE blocks still
# need a beacon to confirm them, so a fresh ORDER chain without this list can
# never leave genesis. It is part of the genesis hash (UtilGeneseBlock), so
# every node must use the identical list. The old L0_ name is an alias.
GENESIS_VALIDATORS="${GENESIS_VALIDATORS:-${L0_GENESIS_VALIDATORS:-}}"
# P7 (token creation) is unconditional since the genesis re-cut.
# Left empty so a value from the live container can win; start_one falls back
# to 33000000000 when nothing is set (see the L1 genesis bootstrap block).
L1_BOOTSTRAP_SAT="${L1_BOOTSTRAP_SAT:-}"
ORDER_KAFKA_CHAINS="${ORDER_KAFKA_CHAINS:-ordermatch}"
# ── reset init-setup: fund a fresh ORDER chain from L0 ────────────────────
# ORDER genesis mints no BIG, so after a coordinated fresh cut the chain has no
# BIG token until something mints it. reset pegs NEW BIG from the fresh L0 for
# the validators (when ORDER_INIT_PEGIN=1). No staking: stake with
# add-validator.sh register.
FUND_HELPER="${PROD_DIR}/prod-social-fund.sh"
ORDER_INIT_PEGIN="${ORDER_INIT_PEGIN:-1}"        # 0 = skip the init-setup
ORDER_INIT_BIG="${ORDER_INIT_BIG:-33000}"        # whole BIG per beneficiary
ORDER_INIT_WALLET="${ORDER_INIT_WALLET:-${WALLET:-/home/jcui/keys/validators/v1.json}}"
ORDER_INIT_L0_URL="${ORDER_INIT_L0_URL:-${BRIDGE_L0_URL:-https://eu1.bigtangle.org}}"
ORDER_INIT_PUBKEYS="${ORDER_INIT_PUBKEYS:-}"     # CSV override
ORDER_VALIDATOR_ENV_DIR="${ORDER_VALIDATOR_ENV_DIR:-/home/jcui/keys/validators}"
ORDER_INIT_WAIT_SEC="${ORDER_INIT_WAIT_SEC:-1800}"
# ── BIG snapshot across reset ─────────────────────────────────────────────
# Legacy genesis carry-over / bridge re-mint modes are retired while the
# light-client bridge is enabled from genesis. A coordinated reset still writes
# the pre-drop BIG snapshot (and big-snapshot can write the lock-list artifacts)
# for audit/reporting, but ORDER_RESET_KEEP_BIG=0 is required and nothing is
# carried into the fresh genesis. The carry-over and lock-list paths below are
# exercised only by the standalone read-only `big-snapshot` diagnostic; its
# non-BIG guard applies only when a carry-over would happen (KEEP_BIG=1 and
# CARRYOVER=1).
ORDER_CHAIN_ID="${ORDER_CHAIN_ID:-ordermatch}"
ORDER_BIG_SNAPSHOT_DIR="${ORDER_BIG_SNAPSHOT_DIR:-${PROD_DIR}/big-snapshots}"
ORDER_RESET_KEEP_BIG="${ORDER_RESET_KEEP_BIG:-1}"        # 0 = old fixed peg-in
# Legacy bridge re-mint flag (0 = re-mint). Retained for the standalone
# big-snapshot diagnostics; `reset` ignores it because carry-over is refused
# through ORDER_RESET_KEEP_BIG=1. It does not enable carry-over on a fresh cut.
ORDER_RESET_CARRYOVER="${ORDER_RESET_CARRYOVER:-1}"      # 0 = bridge re-mint
ORDER_RESET_VERIFY_SEC="${ORDER_RESET_VERIFY_SEC:-600}"
ORDER_RESET_VERIFY_STRICT="${ORDER_RESET_VERIFY_STRICT:-false}"
ALLOW_SKIP_BIG_SNAPSHOT="${ALLOW_SKIP_BIG_SNAPSHOT:-false}"
# C2/C3 guard (2026-12-26 review): an L1-only reset is refused while the
# light-client bridge is enabled. Set true ONLY when L0 is re-cut together
# with this ORDER genesis and every node's bootstrap is updated in the same
# change.
ORDER_RESET_WITH_L0="${ORDER_RESET_WITH_L0:-false}"
ALLOW_CARRYOVER_UNSAFE="${ALLOW_CARRYOVER_UNSAFE:-false}"
# Host paths are bind-mounted read-only into every node. They must be identical
# mesh-wide: the carry-over is part of the genesis hash and the skip list keeps
# the bridge from re-minting its locks.
ORDER_CARRYOVER_HOST_FILE="${ORDER_CARRYOVER_HOST_FILE:-/data/ordermatch-genesis-carryover.csv}"
ORDER_PEG_IN_SKIP_HOST_FILE="${ORDER_PEG_IN_SKIP_HOST_FILE:-/data/ordermatch-peg-in-skip.txt}"
ORDER_BRIDGE_LOCKS_HOST_FILE="${ORDER_BRIDGE_LOCKS_HOST_FILE:-/data/ordermatch-bridge-locks.csv}"
ORDER_CARRYOVER_CONTAINER_FILE="${ORDER_CARRYOVER_CONTAINER_FILE:-/genesis-carryover.csv}"
ORDER_PEG_IN_SKIP_CONTAINER_FILE="${ORDER_PEG_IN_SKIP_CONTAINER_FILE:-/bridge-peg-in-skip.txt}"
ORDER_BRIDGE_LOCKS_CONTAINER_FILE="${ORDER_BRIDGE_LOCKS_CONTAINER_FILE:-/genesis-bridge-locks.csv}"
# Handshake bootstrap for the light client. Inherited from the live container
# on a restart when not exported; never treated as a secret.
BRIDGE_BOOTSTRAP_STATES="${BRIDGE_BOOTSTRAP_STATES:-}"
# The L0 genesis hash this ORDER mesh was built on, recorded before a
# coordinated reset. Separate from BRIDGE_BOOTSTRAP_STATES (which carries the
# NEW spec during the reset); if the old container is already gone this is
# the only way to prove L0 really moved to a new genesis.
ORDER_PREVIOUS_L0_GENESIS="${ORDER_PREVIOUS_L0_GENESIS:-}"
# True only when the caller also carries over every non-BIG token value (the
# genesis lock list must not mark an uncarried token lock as carried).
ORDER_RESET_TOKENS_CARRIED="${ORDER_RESET_TOKENS_CARRIED:-false}"
# Set true by reset while it deploys the fresh chain; start_one also detects it
# from a live container / the staged host file so later restarts keep the same
# genesis.
ORDER_CARRYOVER_ENABLED="${ORDER_CARRYOVER_ENABLED:-false}"
if [ -n "${ORDER_GENESIS_CSV:-}" ]; then
    echo "[prod-order] FAIL: ORDER_GENESIS_CSV is not supported — only L0 genesis mints BIG; a supported reset is a coordinated fresh cut (ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0) funded from the fresh L0 with init-setup" >&2
    exit 1
fi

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


# P2P seeds: explicit override, else every other chain node on P2P_PORT.
p2p_seed_list() { # $1=my-index → "ip:P2P_PORT,..."
    [ -n "$P2P_SEEDS" ] && { printf '%s' "$P2P_SEEDS"; return; }
    [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ] || { printf ''; return; }
    local me="$1" out="" j ip
    for j in "${!HOSTS[@]}"; do
        [ "$j" = "$me" ] && continue
        ip="$(host_ip "${HOSTS[$j]}")" || continue
        [ -n "$ip" ] || continue
        out="${out}${out:+,}${ip}:${P2P_PORT}"
    done
    printf '%s' "$out"
}

pg_container_of() { # $1=host-index → running postgres container name (empty if none)
    local idx="$1"
    local host="${HOSTS[$idx]}"
    if [ "${#PGCS[@]}" -gt 0 ] && [ -n "${PGCS[$idx]:-}" ]; then
        local want="${PGCS[$idx]}"
        if remote "$host" "docker ps --format '{{.Names}}' | grep -qx '$want'" 2>/dev/null; then
            printf '%s' "$want"
        else
            # stderr: callers capture pg_container_of's stdout as the container
            # name, so a log line there was mistaken for a non-empty name.
            log "${host}: pinned postgres ${want} not running" >&2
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
        host="${HOSTS[$i]}"; cname="${CNAMES[$i]}"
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
        die "reset: GENESIS_VALIDATORS is empty — a fresh ORDER chain cannot author its first beacon without the bootstrap validator list (<pubkey>:<amountRaw>, identical on every node). Export GENESIS_VALIDATORS or keep the live containers running so reset can inherit it"
    fi
    [ -z "$conflicts" ] \
        || die "reset refused: GENESIS_VALIDATORS differs across the live mesh (${first_src} vs${conflicts}) — a re-cut must not silently normalize a divergent mesh. Export the new GENESIS_VALIDATORS explicitly (or repair the mesh) before resetting"
    GENESIS_VALIDATORS="$first"
    log "reset: inherited GENESIS_VALIDATORS from ${first_src} (all ${readable} readable live node(s) agree)"
}

# Always ask the registry, and only fall back to the cached image when the
# registry is unreachable and the tag is already present. Reset pulls before
# cmd_down, so a later registry outage must not strand a freshly cut DB.
ensure_image() { # $1=host
    local host="$1"
    if [ "${IMAGE_PULL:-always}" = "missing" ]; then
        remote "$host" "docker image inspect ${ORDER_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1 || docker pull ${ORDER_IMAGE}:${IMAGE_TAG} >/dev/null"
        return
    fi
    if remote "$host" "docker pull ${ORDER_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1"; then
        return 0
    fi
    if remote "$host" "docker image inspect ${ORDER_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1"; then
        log "WARN ${host}: pull of ${ORDER_IMAGE}:${IMAGE_TAG} failed — reusing the cached image (may be stale)"
        return 0
    fi
    return 1
}

# Phase 1 of a zero-downtime upgrade: fetch the image on every host BEFORE
# anything restarts (parallel pulls; any failure aborts while everything
# still serves the old version).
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

start_one() { # $1=host-index
    local idx="$1"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}"
    local port="${APORTS[$idx]}" cname="${CNAMES[$idx]}" dbn="${DBNS[$idx]}"
    local gudp="${GUDP[$idx]}" gtcp="${GTCP[$idx]}" ggossip="${GGOSSIP[$idx]}"
    local pos_peers gossip_seeds requester
    pos_peers="$(peer_list "$idx")"
    local p2p_args=()
    if [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ]; then
        p2p_args=("--p2p.enabled=true" "--p2p.port=${P2P_PORT}"
            "--p2p.seeds=$(p2p_seed_list "$idx")"
            "--p2p.maxPeers=${P2P_MAX_PEERS}"
            "--p2p.addrFile=/tmp/p2p-ordermatch.addr")
    fi

    gossip_seeds="$(peer_ips "$idx")"
    # Per-host heap cap: shadow the global JAVA_OPTS so every docker run arg
    # below (and the -e JAVA_OPTS env) carries this node's -Xmx. Without it a
    # small co-hosted node swaps its heap and block connects stall.
    local JAVA_OPTS="$JAVA_OPTS" xmx
    xmx="$(map_get "$ORDER_XMX_MAP" "$host")"
    if [ -n "$xmx" ]; then
        JAVA_OPTS="$(printf '%s' "$JAVA_OPTS" | sed -E 's/(^| )-Xmx[^ ]*//g') -Xmx${xmx}"
        JAVA_OPTS="${JAVA_OPTS# }"
    fi
    requester="${L0_REQUESTER:-}"
    if [ -z "$requester" ] && [ "${#ADVS[@]}" -gt 1 ]; then
        # The node API ports are firewalled between sites (only 443 is open),
        # so the reachable path for the legacy HTTP sync is the peer's public
        # HTTPS endpoint. The other L1 scripts already do this.
        local rpeer=0
        [ "$idx" -eq 0 ] && rpeer=1
        requester="https://${ADVS[$rpeer]}"
    fi
    requester="${requester:-$pos_peers}"
    local pk="" csfx=""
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
    if [ "${ORDER_IMAGE_PULLED:-false}" != "true" ]; then
        log "${host} (${adv}): pulling ${ORDER_IMAGE}:${IMAGE_TAG}"
        ensure_image "$host" || die "${host}: image pull failed (no cached ${ORDER_IMAGE}:${IMAGE_TAG})"
    fi
    ensure_db "$idx"
    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
    fi
    local kafka_args=("--server.runKafkaStream=false")
    if [ "$RUN_KAFKA" = "true" ] && [ -n "$KAFKA_BOOTSTRAP" ]; then
        kafka_args=("--server.runKafkaStream=true" "--kafka.bootstrapServers=${KAFKA_BOOTSTRAP}")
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
    # Fallback: the host-local staged copy. inherit_mount reads the LIVE
    # container, so a restart issued while it is gone (crash loop, failed deploy,
    # host outage) silently drops the validator key and the node comes back a
    # plain fullnode — blocks keep being produced, the node stops voting.
    # ordereu1 ran keyless for a day this way.
    if [ -z "$keyfile" ] && remote "$host" "test -s /data/${cname}-keystore.json && test -s /data/${cname}-keystore.pass" >/dev/null 2>&1; then
        keystore_mount="-v /data/${cname}-keystore.json:/validator-keystore.json:ro"
        keypass_mount="-v /data/${cname}-keystore.pass:/validator-keystore.pass:ro"
        keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
        log "${host} (${adv}): using the host-local keystore /data/${cname}-keystore.json"
    fi
    if [ -z "$keyfile" ] && [ -z "$pk" ]; then
        pk="$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY)" || true
        [ -n "$pk" ] && log "${host} (${adv}): inherited POS_VALIDATOR_KEY from live container"
    fi
    # Last resort after an earlier restart dropped the mounts: the keystore staged on the host.
    if [ -z "$keyfile" ] && [ -z "$pk" ] \
        && remote "$host" "test -s /data/${cname}-keystore.json && test -s /data/${cname}-keystore.pass"; then
        keystore_mount="-v /data/${cname}-keystore.json:/validator-keystore.json:ro"
        keypass_mount="-v /data/${cname}-keystore.pass:/validator-keystore.pass:ro"
        keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
        log "${host} (${adv}): reusing keystore staged on the host (/data/${cname}-keystore.*)"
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
        server_apikey="$(live_env_value "$host" "$cname" SERVER_APIKEY)" || true
        [ -n "$server_apikey" ] && log "${host} (${adv}): inherited SERVER_APIKEY from live container"
    fi
    # The common restart path enforces the Mainnet key gate itself. Before this
    # check lived only in cmd_up, so up-one/resync could replace a container
    # with an empty key and expose stakeDeposit/activateValidator.
    if [ "$SERVER_NET" = "Mainnet" ] && [ -z "$server_apikey" ] && [ "${ALLOW_NO_APIKEY:-false}" != "true" ]; then
        die "${host} (${adv}): no SERVER_APIKEY from env or live container — refusing to start a Mainnet node whose stakeDeposit/activateValidator would be unauthenticated (set SERVER_APIKEY or ALLOW_NO_APIKEY=true)"
    fi
    # DB password travels as env (never --db.password CLI). When the operator
    # leaves the default unset, reuse the live container's value so secretless
    # rolling upgrades never downgrade a rotated password back to test1234.
    local db_pass="${DB_PASSWORD}"
    if [ "$db_pass" = "test1234" ]; then
        local live_dbp=""
        if live_dbp="$(live_db_password "$host" "$cname")" && [ -n "$live_dbp" ]; then
            db_pass="$live_dbp"
            log "${host} (${adv}): inherited DB_PASSWORD from live container"
        fi
    fi
    local vault_pub="${BRIDGE_VAULT_PUBKEY:-}" issue_pub="${BRIDGE_ISSUANCE_PUBKEY:-}" issue_pri="${BRIDGE_ISSUANCE_PRIKEY:-}"
    local vault_pubs="${BRIDGE_VAULT_PUBKEYS:-}" vault_m="${BRIDGE_VAULT_M:-}"
    local l0url="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
    if [ -z "$vault_pubs" ] && [ -z "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        vault_pubs="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEXLIST)" || true
        [ -n "$vault_pubs" ] && log "${host} (${adv}): inherited bridge vault pubkey list from live container"
    fi
    if [ -z "$vault_pubs" ] && [ -z "$vault_pub" ]; then
        vault_pub="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$vault_pub" ] && log "${host} (${adv}): inherited bridge vault pubkey from live container"
    fi
    if [ -n "$vault_pubs" ] && [ -z "$vault_m" ]; then
        vault_m="$(live_env_value "$host" "$cname" BRIDGE_VAULTM)" || true
    fi
    if [ -n "$vault_pubs" ] && [ -z "$vault_m" ]; then
        vault_m=2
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
    local trusted_l0="${BRIDGE_TRUSTED_L0_SOURCE:-}"
    if [ -z "$trusted_l0" ]; then
        trusted_l0="$(live_env_value "$host" "$cname" BRIDGE_TRUSTEDL0SOURCE)" || true
        [ -n "$trusted_l0" ] && log "${host} (${adv}): inherited BRIDGE_TRUSTEDL0SOURCE from live container"
    fi
    local bridge_env=""
    local bootstrap_env=""
    # ── L1 genesis carry-over: also part of the GENESIS HASH ─────────────
    # A ledger-preserving reset puts the pre-reset BIG ledger in genesis. The
    # carry-over CSV and the bridge skip list are mounted from /data on every
    # node. Both must be identical mesh-wide and must survive restarts: reuse a
    # live container's env, or the staged host file after a `down`, so a restart
    # never silently advertises a different genesis hash.
    local carry_active=false live_carry container_id container_running=false
    live_carry="$(live_env_value "$host" "$cname" BIGT_AI_GENESIS_L1_CARRYOVER_CSV)" || true
    container_id="$(remote "$host" "docker inspect -f '{{.Id}}' ${cname} 2>/dev/null" || true)"
    if [ -n "$container_id" ] \
        && remote "$host" "docker inspect -f '{{.State.Running}}' ${cname} 2>/dev/null | grep -qx true" >/dev/null 2>&1; then
        container_running=true
    fi
    if [ "$ORDER_CARRYOVER_ENABLED" = "true" ] || [ -n "$live_carry" ]; then
        carry_active=true
    elif [ "$container_running" = false ] \
        && remote "$host" "test -s '${ORDER_CARRYOVER_HOST_FILE}'" >/dev/null 2>&1; then
        # No running container to inherit from (down/up, stopped node): the
        # staged file IS this chain's genesis and must be reused, or P2P
        # rejects every peer.
        carry_active=true
    fi
    if [ "$carry_active" = true ] && [ "${ALLOW_GENESIS_CHANGE:-false}" != "true" ]; then
        local pi ph pc peer_carry peer_running
        for pi in "${!HOSTS[@]}"; do
            [ "$pi" = "$idx" ] && continue
            ph="${HOSTS[$pi]}"; pc="${CNAMES[$pi]}"
            peer_carry="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_CARRYOVER_CSV)" || true
            [ -n "$peer_carry" ] && continue
            peer_running=false
            if remote "$ph" "docker inspect -f '{{.State.Running}}' ${pc} 2>/dev/null | grep -qx true" >/dev/null 2>&1; then
                peer_running=true
            fi
            if [ "$peer_running" = true ]; then
                die "${host} (${adv}): this node would start with the genesis carry-over but ${pc} on ${ph} is running without it — that is a different genesis hash and would cut the node off P2P. Restart the peer with the same carry-over files, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain change."
            fi
        done
    fi
    local carry_mount="" carry_env="" skip_mount="" skip_env="" locks_mount="" locks_env=""
    if [ "$carry_active" = true ]; then
        remote "$host" "test -s '${ORDER_CARRYOVER_HOST_FILE}'" >/dev/null 2>&1 \
            || die "${host} (${adv}): genesis carry-over is active but ${ORDER_CARRYOVER_HOST_FILE} is missing — stage this chain's carry-over CSV (an absent/different genesis cuts the node off P2P)"
        remote "$host" "test -f '${ORDER_PEG_IN_SKIP_HOST_FILE}'" >/dev/null 2>&1 \
            || die "${host} (${adv}): genesis carry-over is active but ${ORDER_PEG_IN_SKIP_HOST_FILE} is missing — the bridge would re-mint locks already carried over by genesis"
        remote "$host" "test -f '${ORDER_BRIDGE_LOCKS_HOST_FILE}'" >/dev/null 2>&1 \
            || die "${host} (${adv}): genesis carry-over is active but ${ORDER_BRIDGE_LOCKS_HOST_FILE} is missing — L1 consensus needs the genesis-committed lock list (carried/consumed) for every pre-reset mint"
        carry_mount="-v ${ORDER_CARRYOVER_HOST_FILE}:${ORDER_CARRYOVER_CONTAINER_FILE}:ro"
        carry_env="-e BIGT_AI_GENESIS_L1_CARRYOVER_CSV='${ORDER_CARRYOVER_CONTAINER_FILE}'"
        skip_mount="-v ${ORDER_PEG_IN_SKIP_HOST_FILE}:${ORDER_PEG_IN_SKIP_CONTAINER_FILE}:ro"
        skip_env="-e BRIDGE_PEG_IN_SKIP_OUTPOINTS_FILE='${ORDER_PEG_IN_SKIP_CONTAINER_FILE}'"
        locks_mount="-v ${ORDER_BRIDGE_LOCKS_HOST_FILE}:${ORDER_BRIDGE_LOCKS_CONTAINER_FILE}:ro"
        locks_env="-e BIGT_AI_GENESIS_L1_BRIDGE_LOCKS='${ORDER_BRIDGE_LOCKS_CONTAINER_FILE}'"
        log "${host} (${adv}): genesis carry-over active (${ORDER_CARRYOVER_HOST_FILE}); bootstrap env suppressed"
    fi
    # ── L1 genesis bootstrap: part of the GENESIS HASH ───────────────────
    # BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB/_SAT feed UtilGeneseBlock for a chain
    # that does not mint BIG in genesis, so the genesis block hash depends on
    # them. A node started without them advertises a DIFFERENT genesis to P2P
    # and every handshake dies with "genesis hash mismatch" — it then has no
    # P2P peers at all and can only recover through Kafka plus its HTTPS
    # requester. orderhk1 lost its mesh exactly this way on the 2026-11-16
    # heap-cap roll (the container was re-created without the operator's
    # L1_BOOTSTRAP_PUBKEYS) and nobody noticed until the 2026-11-20 HK outage,
    # when replaying a 6h gap took ~50 min instead of seconds.
    # Precedence: explicit env → this container's live value → a peer's live
    # value (the value must be identical mesh-wide, so a peer is authoritative).
    local boot_pub="${L1_BOOTSTRAP_PUBKEYS:-}" boot_sat="${L1_BOOTSTRAP_SAT:-}"
    local live_boot_pub live_boot_sat pi ph pc peer_pub
    live_boot_pub="$(live_env_value "$host" "$cname" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
    live_boot_sat="$(live_env_value "$host" "$cname" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
    if [ -z "$boot_pub" ] && [ -n "$live_boot_pub" ]; then
        boot_pub="$live_boot_pub"
        log "${host} (${adv}): inherited L1 genesis bootstrap from live container"
    fi
    if [ -z "$boot_sat" ]; then
        boot_sat="${live_boot_sat:-33000000000}"
    fi
    if [ -z "$boot_pub" ]; then
        # No value on this node: a peer that has one proves the mesh's genesis.
        for pi in "${!HOSTS[@]}"; do
            [ "$pi" = "$idx" ] && continue
            ph="${HOSTS[$pi]}"; pc="${CNAMES[$pi]}"
            peer_pub="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
            [ -n "$peer_pub" ] || continue
            boot_pub="$peer_pub"
            boot_sat="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
            if [ -z "$boot_sat" ]; then boot_sat=33000000000; fi
            log "${host} (${adv}): inherited L1 genesis bootstrap from ${pc} on ${ph} (must match the mesh's genesis hash)"
            break
        done
    fi
    # The carry-over replaces the bootstrap distribution. createGenesis ignores
    # the bootstrap when a carry-over is set, and the peer-consistency check
    # below must not compare a value that no longer feeds the genesis hash.
    if [ "$carry_active" = true ]; then
        boot_pub=""
        boot_sat=""
    fi
    if [ -n "$boot_pub" ]; then
        # Never change a running mesh's genesis as a side effect of a restart:
        # a different value is a different chain hash and cuts the node off P2P.
        # A deliberate chain reset sets ALLOW_GENESIS_CHANGE=true with the new
        # value (same escape-hatch style as ALLOW_NO_VALIDATOR).
        if [ "${ALLOW_GENESIS_CHANGE:-false}" != "true" ]; then
            for pi in "${!HOSTS[@]}"; do
                [ "$pi" = "$idx" ] && continue
                ph="${HOSTS[$pi]}"; pc="${CNAMES[$pi]}"
                peer_pub="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
                [ -n "$peer_pub" ] || continue
                if [ "$peer_pub" != "$boot_pub" ]; then
                    die "${host} (${adv}): L1 genesis bootstrap differs from ${pc} on ${ph} — that is a different genesis hash and would cut this node off P2P. Unset L1_BOOTSTRAP_PUBKEYS to inherit it, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain reset."
                fi
                # The AMOUNT is genesis input too: identical pubkeys with a
                # different saturation mint a different genesis block. Compare
                # the effective value, defaulting like the resolution above.
                local peer_sat
                peer_sat="$(live_env_value "$ph" "$pc" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
                [ -n "$peer_sat" ] || peer_sat=33000000000
                if [ "$peer_sat" != "$boot_sat" ]; then
                    die "${host} (${adv}): L1 genesis bootstrap AMOUNT differs from ${pc} on ${ph} (${boot_sat} vs ${peer_sat}) — the pubkeys match but the genesis hash would not. Unset L1_BOOTSTRAP_SAT to inherit it, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain reset."
                fi
            done
        fi
        bootstrap_env="-e BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB='${boot_pub}' -e BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT='${boot_sat}'"
        log "${host} (${adv}): L1 genesis bootstrap output for ${#boot_pub} bytes of pubkey config, amount ${boot_sat} (both compared with peers)"
    else
        if [ "$carry_active" != true ]; then
            log "WARN ${host} (${adv}): no L1 genesis bootstrap configured and no peer advertises one — if the mesh has one, this node will advertise a different genesis hash and every P2P handshake will fail (genesis hash mismatch)"
        fi
    fi
    # ── Genesis validators: part of the GENESIS HASH ─────────────────────
    # The bootstrap outputs above only FUND stake. The first beacon that can
    # confirm those STAKE blocks is authored by this list, so a fresh chain
    # without it cannot leave genesis at all. Precedence: explicit env → this
    # container's live value → a peer's live value.
    local gv="${GENESIS_VALIDATORS:-}" live_gv pi ph pc peer_gv
    if [ -z "$gv" ]; then
        live_gv="$(live_env_value "$host" "$cname" GENESIS_VALIDATORS)" || true
        if [ -z "$live_gv" ]; then
            live_gv="$(live_env_value "$host" "$cname" L0_GENESIS_VALIDATORS)" || true
        fi
        if [ -n "$live_gv" ]; then
            gv="$live_gv"
            log "${host} (${adv}): inherited GENESIS_VALIDATORS from live container"
        fi
    fi
    if [ -z "$gv" ]; then
        for pi in "${!HOSTS[@]}"; do
            [ "$pi" = "$idx" ] && continue
            ph="${HOSTS[$pi]}"; pc="${CNAMES[$pi]}"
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
            ph="${HOSTS[$pi]}"; pc="${CNAMES[$pi]}"
            peer_gv="$(live_env_value "$ph" "$pc" GENESIS_VALIDATORS)" || true
            [ -n "$peer_gv" ] || continue
            if [ "$peer_gv" != "$gv" ]; then
                die "${host} (${adv}): GENESIS_VALIDATORS differs from ${pc} on ${ph} — that is a different genesis hash and would cut this node off P2P. Unset the local value to inherit the mesh's list, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain reset."
            fi
        done
    fi
    local genesis_env="-e GENESIS_VALIDATORS='${gv}'"
    if [ -n "$gv" ]; then
        log "${host} (${adv}): genesis validators configured (${#gv} bytes of <pubkey>:<amountRaw> config; part of the genesis hash)"
    else
        log "WARN ${host} (${adv}): GENESIS_VALIDATORS is empty — a fresh ORDER chain cannot author its first beacon without it"
    fi
    local chainl_args=""
    if [ -n "$vault_pubs" ]; then
        # ANCHOR_ACTIVE: light-client withdrawals advance only when this node
        # posts burn anchors to L0; anchor.active defaults to false.
        bridge_env="-e BRIDGE_ACTIVE=true -e ANCHOR_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEXLIST='${vault_pubs}' -e BRIDGE_VAULTM='${vault_m}' -e ANCHOR_L0URL='${l0url}' -e ANCHOR_L0URLS='${ANCHOR_L0URLS}'"
        log "${host} (${adv}): bridge enabled (M-of-N vault M=${vault_m} → L0 ${l0url})"
    elif [ -n "$vault_pub" ]; then
        bridge_env="-e BRIDGE_ACTIVE=true -e ANCHOR_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEX='${vault_pub}' -e ANCHOR_L0URL='${l0url}' -e ANCHOR_L0URLS='${ANCHOR_L0URLS}'"
        log "${host} (${adv}): bridge enabled (vault ${vault_pub:0:16}… → L0 ${l0url})"
    fi
    # Finding 1 (2026-12-26 review): a bootstrap spec is a handshake fact and
    # must be forwarded whether or not a vault is configured. Explicit env wins;
    # otherwise reuse this container's live value, then a peer's live value.
    local bootstrap_states="${BRIDGE_BOOTSTRAP_STATES:-}"
    if [ -z "$bootstrap_states" ]; then
        bootstrap_states="$(live_env_value "$host" "$cname" BRIDGE_BOOTSTRAP_STATES)" || true
        [ -n "$bootstrap_states" ] && log "${host} (${adv}): inherited BRIDGE_BOOTSTRAP_STATES from live container"
    fi
    if [ -z "$bootstrap_states" ]; then
        local bs_pi bs_ph bs_pc bs_peer
        for bs_pi in "${!HOSTS[@]}"; do
            [ "$bs_pi" = "$idx" ] && continue
            bs_ph="${HOSTS[$bs_pi]}"; bs_pc="${CNAMES[$bs_pi]}"
            bs_peer="$(live_env_value "$bs_ph" "$bs_pc" BRIDGE_BOOTSTRAP_STATES)" || true
            if [ -n "$bs_peer" ]; then
                bootstrap_states="$bs_peer"
                log "${host} (${adv}): inherited BRIDGE_BOOTSTRAP_STATES from ${bs_pc} on ${bs_ph}"
                break
            fi
        done
    fi
    if [ -n "$bootstrap_states" ]; then
        bootstrap_env="${bootstrap_env} -e BRIDGE_BOOTSTRAP_STATES='${bootstrap_states}'"
    fi
    if [ -n "$bridge_env" ]; then
        # The L1 PegInWatcher only mints when chainlength scheduling is active.
        # chainlength is already in the base args; a second --flag makes
        # Spring bind “true,true” and fail boolean conversion.
        chainl_args=""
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
        notify_enabled="$(live_env_value "$host" "$cname" NOTIFY_ENABLED)" || true
    fi
    notify_enabled="${notify_enabled:-false}"
    if [ -z "$notify_chain" ]; then
        notify_chain="$(live_env_value "$host" "$cname" NOTIFY_CHAIN)" || true
    fi
    notify_chain="${notify_chain:-ORDER}"
    if [ -z "$notify_key" ]; then
        notify_key="$(live_env_value "$host" "$cname" NOTIFY_HMAC_KEY)" || true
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
    remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    remote "$host" "docker run -d --name ${cname} --network host --restart unless-stopped" \
        "--init --stop-timeout 30$(kafka_add_hosts "$host")" \
        "-e HEALTHCHECK_PORT=${port}" \
        "-e SERVER_APIKEY='${server_apikey}'" \
        "-e DB_PASSWORD='${db_pass}'" \
        "-e JAVA_OPTS='${JAVA_OPTS}'" \
        "-e CONSUMERIDSUFFIX='${csfx}'" \
        "${validator_env}" \
        "${bridge_env}" \
        "${notify_env}" \
        "${genesis_env}" \
        "${bootstrap_env}" \
        "${carry_env}" \
        "${skip_env}" \
        "${locks_env}" \
        "${keystore_mount}" \
        "${keypass_mount}" \
        "${carry_mount}" \
        "${skip_mount}" \
        "${locks_mount}" \
        "--entrypoint java ${ORDER_IMAGE}:${IMAGE_TAG}" \
        "${JAVA_OPTS} ${ORDER_DUTY_MIGRATE_ARGS} -XX:+ExitOnOutOfMemoryError --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED -Dhazelcast.socket.bind.any=false -Dbigtangle.readinessTimeoutMinutes=${READINESS_TIMEOUT_MINUTES} -Dbigtangle.fee.default=${ORDER_FEE_DEFAULT} -jar /app/app.jar" \
        "--server.port=${port}" "--server.address=${ORDER_BIND}" "--server.net=${SERVER_NET}" \
        "--server.requester=${requester}" \
        "--db.hostname=localhost --db.port=${DB_PORT} --db.dbName=${dbn}" \
        "--db.username=${DB_USERNAME}" \
        "--server.createtable=true" \
        "${kafka_args[@]}" \
        "--peer.udpPort=${gudp} --peer.tcpPort=${gtcp} --gossip.port=${ggossip}" \
        "--gossip.peers=${gossip_seeds}" \
        "--service.schedule.chainlength=true --service.schedule.blockbatch=true" \
        "--service.schedule.microbatch=true --service.schedule.initsync=true" \
        "--pos.gossipPeers=${pos_peers}" \
        "${chainl_args}" \
        "${p2p_args[@]}" \
        ">/dev/null" \
        || die "${host}: container start failed"
    ensure_hazelcast_firewall "$host"
    local p2p_extra=""
    if [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ]; then p2p_extra=" ${P2P_PORT}"; fi
    ensure_peer_firewall "$host" "${port} ${ggossip} ${gtcp}${p2p_extra}" "${gudp}"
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

# Raw getChainNumber body from the node (empty when unreachable). It carries
# the confirmed head (chainLength) plus the node's justified/finalized
# checkpoints, which is what a real post-restart gate needs.
chain_json() { # $1=host $2=port
    remote "$1" "curl -sf -m 10 -X POST http://127.0.0.1:$2/getChainNumber -H 'Content-Type: application/json' -d '{}' 2>/dev/null" 2>/dev/null
}

json_num() { # $1=json $2=field -> first numeric value, empty when absent
    printf '%s' "$1" | sed -n "s/.*\"$2\"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p" | head -n 1
}

json_str() { # $1=json $2=field -> first string value, empty when absent
    printf '%s' "$1" | sed -n "s/.*\"$2\"[[:space:]]*:[[:space:]]*\"\([^\"]*\)\".*/\1/p" | head -n 1
}

# getChainNumber must answer with a numeric chainLength — proves the dispatcher
# serves chain data, not just the root page / lifecycle controller.
check_chain() { # $1=host $2=port
    local body
    body="$(chain_json "$1" "$2")" || return 1
    [ -n "$(json_num "$body" chainLength)" ]
}

# A rolling upgrade may only touch the next validator once the restarted node
# has proven it is on the mesh's finalized chain, is still advancing, and is
# actually voting with its configured validator key. /readiness plus a
# chainLength field proves only that the API answers: a stale, forked or
# non-voting container answers the same way.
#
# The gate requires an explicit common finalized checkpoint (same epoch AND
# hash as a peer) rather than comparing hashes only when two sampled epochs
# happen to be equal. A chain that has no finality yet has its own path:
# ALLOW_FRESH_CHAIN=true (set internally by `reset`, or by the operator on a
# first deploy). It never silently weakens a live-chain rollout.
FINALITY_PROGRESS_WAIT="${FINALITY_PROGRESS_WAIT:-120}"
FINALITY_POLL_SECONDS="${FINALITY_POLL_SECONDS:-3}"

# True when the node is configured with a validator key and cast an attestation
# in one of the last few slots. The active-stake table is replicated, so only
# the node's own attestation rows prove this container signs.
node_attested() { # $1=host $2=port
    local body text
    body="$(remote "$1" "curl -sf -m 10 -X POST http://127.0.0.1:$2/getFinalityEvidence -H 'Content-Type: application/json' -d '{}' 2>/dev/null" 2>/dev/null)" || return 1
    [ -n "$body" ] || return 1
    text="$(printf '%s' "$body" | sed 's/\\"/"/g')"
    printf '%s' "$text" | grep -q '"validatorConfigured"[[:space:]]*:[[:space:]]*true' || return 1
    # A non-empty slot list starts with a digit right after the bracket.
    printf '%s' "$text" | grep -qE '"attestedSlots"[[:space:]]*:[[:space:]]*\[[[:space:]]*[0-9]'
}

# True when a hex hash is present and not all zeros.
nonzero_hash() {
    [ -n "$1" ] || return 1
    case "$1" in *[!0]*) return 0 ;; esac
    return 1
}

verify_finality() { # $1=node-index (after its container restarted)
    local idx="$1"
    local host="${HOSTS[$idx]}" port="${APORTS[$idx]}"
    local fresh=false
    [ "${ALLOW_FRESH_CHAIN:-false}" = "true" ] && fresh=true

    # Vote evidence first: an up-but-not-signing container must never advance
    # the rollout, and this does not depend on peers.
    if [ "$fresh" = true ]; then
        log "WARN ${host}: ALLOW_FRESH_CHAIN=true — skipping the vote-evidence and finalized-checkpoint gates (fresh chain)"
    elif [ "${ALLOW_NO_VALIDATOR:-false}" = "true" ]; then
        log "WARN ${host}: ALLOW_NO_VALIDATOR=true — this node is intentionally not a validator; skipping the vote-evidence check"
    else
        local voted=false _
        for _ in 1 2 3 4 5; do
            if node_attested "$host" "$port"; then voted=true; break; fi
            sleep "$FINALITY_POLL_SECONDS"
        done
        [ "$voted" = true ] || die "${host}: no recent attestation from this node's own validator key (getFinalityEvidence) — the container answers but is not voting; refusing to upgrade the next validator"
    fi

    local start_json start_cl own_json own_cl own_epoch own_hash last_epoch="" last_final_cl=""
    start_json="$(chain_json "$host" "$port")" || start_json=""
    start_cl="$(json_num "$start_json" chainLength)"
    [ -n "$start_cl" ] || die "${host}: getChainNumber has no numeric chainLength — cannot prove the node serves a chain"

    local deadline=$((SECONDS + FINALITY_PROGRESS_WAIT))
    local progressed=false
    while [ "$SECONDS" -lt "$deadline" ]; do
        own_json="$(chain_json "$host" "$port")" || own_json=""
        own_cl="$(json_num "$own_json" chainLength)"
        own_epoch="$(json_num "$own_json" finalizedEpoch)"
        own_hash="$(json_str "$own_json" finalizedBlockHash)"
        if [ -n "$own_cl" ]; then
            [ "$own_cl" -gt "$start_cl" ] && progressed=true
            if [ -n "$last_epoch" ] && [ -n "$own_epoch" ] && [ "$own_epoch" -lt "$last_epoch" ]; then
                die "${host}: finalized epoch went backwards (${last_epoch} -> ${own_epoch}) after the restart"
            fi
            local own_final_cl
            own_final_cl="$(json_num "$own_json" finalizedChainLength)"
            if [ -n "$last_final_cl" ] && [ -n "$own_final_cl" ] && [ "$own_final_cl" -lt "$last_final_cl" ]; then
                die "${host}: finalized chainlength went backwards (${last_final_cl} -> ${own_final_cl}) after the restart"
            fi
            [ -n "$own_epoch" ] && last_epoch="$own_epoch"
            [ -n "$own_final_cl" ] && last_final_cl="$own_final_cl"
        fi

        local peer_final_seen=false agreed=false j ph pp pj pcl pepoch phash
        local peer_answered=false
        for j in "${!HOSTS[@]}"; do
            [ "$j" = "$idx" ] && continue
            ph="${HOSTS[$j]}"; pp="${APORTS[$j]}"
            pj="$(chain_json "$ph" "$pp")" || continue
            pcl="$(json_num "$pj" chainLength)"
            [ -n "$pcl" ] || continue
            peer_answered=true
            pepoch="$(json_num "$pj" finalizedEpoch)"
            phash="$(json_str "$pj" finalizedBlockHash)"
            if [ -n "$pepoch" ] && nonzero_hash "$phash"; then peer_final_seen=true; fi
            if [ -n "$own_epoch" ] && [ -n "$pepoch" ] && [ "$own_epoch" = "$pepoch" ] \
                && nonzero_hash "$own_hash" && [ "$own_hash" = "$phash" ]; then
                agreed=true
            fi
            if [ -n "$own_epoch" ] && [ -n "$pepoch" ] && [ "$own_epoch" = "$pepoch" ] \
                && nonzero_hash "$own_hash" && nonzero_hash "$phash" && [ "$own_hash" != "$phash" ]; then
                die "${host}: finalized checkpoint ${own_epoch} is ${own_hash:0:12}… but ${ph} reports ${phash:0:12}… — the node is on a different finalized chain; refusing to upgrade the next validator"
            fi
        done

        if [ "$fresh" = true ]; then
            if [ "$progressed" = true ]; then
                log "${host}: fresh-chain bootstrap verified (chainLength ${start_cl} -> ${own_cl})"
                return 0
            fi
            # A fresh chain cannot advance on its own: the first node of a
            # 3-validator chain has no quorum until a peer is started, so the
            # progress gate can never pass for the first node. Continue the
            # bootstrap while NO peer answers at all; the moment one does, the
            # usual progress + agreement gate applies again.
            if [ "$peer_answered" = false ]; then
                log "${host}: fresh-chain bootstrap — no peer is up yet, continuing (chainLength ${start_cl})"
                return 0
            fi
        elif [ "$peer_final_seen" = false ]; then
            # No peer has finality: only a bootstrap may pass, and only
            # explicitly. A live rollout must never fall into this branch.
            if [ "$progressed" = true ]; then
                die "${host}: no peer reports a finalized checkpoint and ALLOW_FRESH_CHAIN is not true — refusing to treat a live-chain restart as a bootstrap (set ALLOW_FRESH_CHAIN=true only for a fresh chain)"
            fi
        elif [ "$agreed" = true ] && [ "$progressed" = true ]; then
            log "${host}: finality verified (chainLength ${start_cl}->${own_cl}, common finalized epoch ${own_epoch} ${own_hash:0:12}…)"
            return 0
        fi
        sleep "$FINALITY_POLL_SECONDS"
    done
    die "${host}: no common finalized checkpoint with a peer and/or no chain progress within ${FINALITY_PROGRESS_WAIT}s — refusing to upgrade the next validator (raise FINALITY_PROGRESS_WAIT on a very quiet chain)"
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
# single-host loss without risking finality. Hosts alone are not quorum: three
# containers can run two validator identities (or none, if a restart dropped a
# key), so when the mesh answers, also require >= 3 distinct active validator
# identities. Fail closed on Mainnet unless explicitly accepted.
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
    check_validator_identities
}

# Distinct active validator identities reported across the mesh (getValidators).
# Pubkeys are base64 in the StakeRecord JSON, which the ORDER dispatcher wraps
# in {text:"..."}; unescape the inner JSON and collect the pubkey values.
mesh_validator_pubkeys() {
    local i body
    for i in "${!HOSTS[@]}"; do
        body="$(remote "${HOSTS[$i]}" "curl -sf -m 10 -X POST http://127.0.0.1:${APORTS[$i]}/getValidators -H 'Content-Type: application/json' -d '{}' 2>/dev/null" 2>/dev/null)" || body=""
        [ -n "$body" ] || continue
        printf '%s' "$body" | sed 's/\\"/"/g' \
            | grep -o '"pubkey"[[:space:]]*:[[:space:]]*"[^"]*"' \
            | sed 's/.*"\([^"]*\)"$/\1/' || true
    done | sort -u || true
}

check_validator_identities() {
    local ids count
    ids="$(mesh_validator_pubkeys)" || ids=""
    count="$(printf '%s\n' "$ids" | sed '/^$/d' | wc -l | tr -d ' ')"
    if [ "$count" -eq 0 ]; then
        # Fresh chain (reset/initial deploy) or every API down: the hostname
        # layout above is all that can be checked. Warn rather than guess.
        log "WARN: no node reported active validators — cannot verify validator identities (fresh chain or APIs unreachable)"
        return 0
    fi
    if [ "$count" -lt 3 ] && [ "${ALLOW_SINGLE_HOST_QUORUM:-false}" != "true" ]; then
        die "refusing deploy: the mesh reports only ${count} distinct active validator identities — 3 containers are not 3 validators, so losing one can stop finality. Activate the missing validators, or set ALLOW_SINGLE_HOST_QUORUM=true to explicitly accept the risk"
    fi
    log "validator identities: ${count} distinct active across the mesh"
}

# Effective per-node API-key resolution mirrors start_one (explicit env, else
# live inheritance) so the launch gate never false-positives on secretless
# rolling upgrades. $1=node-index → 0 when the node would start guarded.
node_has_apikey() { # $1=node-index
    if [ -n "${SERVER_APIKEY:-}" ]; then return 0; fi
    if [ -n "$(live_env_value "${HOSTS[$1]}" "${CNAMES[$1]}" SERVER_APIKEY 2>/dev/null || true)" ]; then return 0; fi
    return 1
}

# Mainnet requires an API key on every ORDER node: stakeDeposit /
# activateValidator are otherwise reachable unauthenticated. Mode "strict"
# requires the key in the environment, for destructive paths (reset) that
# remove the live containers the key could otherwise be inherited from.
require_apikey_gate() { # [$1="strict"]
    [ "$SERVER_NET" = "Mainnet" ] || return 0
    [ "${ALLOW_NO_APIKEY:-false}" = "true" ] && return 0
    local i
    for i in "${!HOSTS[@]}"; do
        if [ "${1:-}" = "strict" ]; then
            [ -n "${SERVER_APIKEY:-}" ] \
                || die "refusing reset: SERVER_APIKEY is not set and the operation removes the live ${ADVS[$i]} container it would otherwise be inherited from — stakeDeposit/activateValidator would be left unauthenticated. Export SERVER_APIKEY (or ALLOW_NO_APIKEY=true to explicitly accept the risk)"
        elif ! node_has_apikey "$i"; then
            die "refusing deploy: ${ADVS[$i]} has no API key from env or live inheritance on Mainnet — stakeDeposit/activateValidator would be reachable without an API key. Set SERVER_APIKEY (or ALLOW_NO_APIKEY=true to explicitly accept the risk)"
        fi
    done
}

cmd_up() {
    require_image_tag
    if [ "${ORDER_QUORUM_CHECKED:-false}" != "true" ]; then
        check_quorum_layout
        ORDER_QUORUM_CHECKED=true
    fi
    if [ "$DB_PASSWORD" = "test1234" ]; then
        # Deliberately WARN-only: the postgres servers are host-local
        # (loopback / docker-internal), so the default is not remotely
        # exploitable. Residual risk is host-local only: the default is
        # repo-known and one shared postgres holds several chains. Rotate with
        # ALTER USER + app restart when convenient.
        log "WARN: default DB_PASSWORD in use (host-local postgres, not remotely exploitable — rotate to a unique password when convenient)"
    fi
    require_apikey_gate
    if [ "${ORDER_IMAGE_PULLED:-false}" != "true" ]; then
        pull_all
        ORDER_IMAGE_PULLED=true
    fi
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
        verify_finality "$i" \
            || die "${HOSTS[$i]}: restarted container did not establish finality — aborting, remaining hosts still serve the old version"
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

# Reset preflight (2026-12-26 review): every host's postgres must be running
# and accept psql as DB_USERNAME BEFORE cmd_down/drop. A stopped, renamed or
# unreachable postgres on a later host used to abort only after every node was
# removed and the earlier hosts' databases were already dropped.
reset_pg_preflight() {
    local i host pgc dbn
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        dbn="${DBNS[$i]}"
        pgc="$(pg_container_of "$i")"
        [ -n "$pgc" ] \
            || die "${host}: no running postgres container found — refusing reset before dropping ${dbn}"
        remote "$host" "docker ps --format '{{.Names}}' | grep -qx '${pgc}'" \
            || die "${host}: postgres container ${pgc} is not running — refusing reset before dropping ${dbn}"
        remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -tAc 'SELECT 1'" 2>/dev/null \
            | grep -qx '1' \
            || die "${host}: cannot run psql as ${DB_USERNAME} in postgres ${pgc} — refusing reset before dropping ${dbn}"
    done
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


# ── reset init-setup ──────────────────────────────────────────────────────
# The fresh ORDER chain has no BIG token until something mints it, and the
# only supply-backed source is L0. reset therefore pegs the EXISTING L0 BIG
# into chainId ordermatch for the validators before it reports success.

# Validator pubkeys for the init-setup. ORDER_INIT_PUBKEYS (CSV) wins;
# otherwise read VALIDATOR_PUBKEY from the per-validator env files
# (${ORDER_VALIDATOR_ENV_DIR}/ordermatch-*.env). Fails when neither yields one.
init_targets() { # fills INIT_PUBKEYS (deduplicated)
    INIT_PUBKEYS=()
    local pk f known
    if [ -n "${ORDER_INIT_PUBKEYS:-}" ]; then
        local IFS=','
        for pk in $ORDER_INIT_PUBKEYS; do
            pk="$(printf '%s' "$pk" | tr -d '[:space:]')"
            [ -n "$pk" ] || continue
            known=0
            for f in "${INIT_PUBKEYS[@]}"; do [ "$f" = "$pk" ] && known=1; done
            [ "$known" -eq 1 ] || INIT_PUBKEYS+=("$pk")
        done
        [ "${#INIT_PUBKEYS[@]}" -gt 0 ]
        return
    fi
    local files=()
    if [ -d "$ORDER_VALIDATOR_ENV_DIR" ]; then
        shopt -s nullglob
        files=("$ORDER_VALIDATOR_ENV_DIR"/ordermatch-*.env)
        shopt -u nullglob
    fi
    for f in "${files[@]}"; do
        pk="$(sed -n 's/^VALIDATOR_PUBKEY=//p' "$f" | head -n 1 | tr -d '\r[:space:]')"
        [ -n "$pk" ] || continue
        known=0
        for f in "${INIT_PUBKEYS[@]}"; do [ "$f" = "$pk" ] && known=1; done
        [ "$known" -eq 1 ] || INIT_PUBKEYS+=("$pk")
    done
    [ "${#INIT_PUBKEYS[@]}" -gt 0 ]
}

# Everything the peg-in needs, checked BEFORE the destructive step.
init_setup_preflight() {
    [ "$ORDER_INIT_PEGIN" = "1" ] || { log "init-setup: disabled (ORDER_INIT_PEGIN=0) — the fresh chain will have no BIG"; return 0; }
    [ -x "$FUND_HELPER" ] || die "init-setup: ${FUND_HELPER} not found or not executable"
    [ -f "$ORDER_INIT_WALLET" ] || die "init-setup: L0 funding wallet not found: ${ORDER_INIT_WALLET} (set ORDER_INIT_WALLET or ORDER_INIT_PEGIN=0)"
    case "$ORDER_INIT_BIG" in ''|*[!0-9]*) die "init-setup: ORDER_INIT_BIG must be a positive whole number of BIG (got '$ORDER_INIT_BIG')" ;; esac
    if [ -z "${BRIDGE_VAULT_PUBKEY:-}" ] && [ -z "${BRIDGE_VAULT_PUBKEYS:-}" ]; then
        local live_vault
        live_vault="$(live_env_value "${HOSTS[0]}" "${CNAMES[0]}" BRIDGE_VAULTPUBKEYHEXLIST)" || true
        if [ -n "$live_vault" ]; then
            BRIDGE_VAULT_PUBKEYS="$live_vault"
            log "init-setup: BRIDGE_VAULT_PUBKEYS inherited from ${CNAMES[0]} on ${HOSTS[0]}"
        else
            live_vault="$(live_env_value "${HOSTS[0]}" "${CNAMES[0]}" BRIDGE_VAULTPUBKEYHEX)" || true
            if [ -n "$live_vault" ]; then
                BRIDGE_VAULT_PUBKEY="$live_vault"
                log "init-setup: BRIDGE_VAULT_PUBKEY inherited from ${CNAMES[0]} on ${HOSTS[0]}"
            fi
        fi
    fi
    { [ -n "${BRIDGE_VAULT_PUBKEYS:-}" ] || [ -n "${BRIDGE_VAULT_PUBKEY:-}" ]; } \
        || die "init-setup: no bridge vault configured; export BRIDGE_VAULT_PUBKEYS (chain's 2-of-3 P2SH signer pubkeys) + BRIDGE_VAULT_M, or legacy BRIDGE_VAULT_PUBKEY. The ORDER nodes cannot mint a peg-in without a vault matching L0 processPegIn. Or set ORDER_INIT_PEGIN=0."
    init_targets \
        || die "init-setup: no validator pubkeys — set ORDER_INIT_PUBKEYS or provide VALIDATOR_PUBKEY= in ${ORDER_VALIDATOR_ENV_DIR}/ordermatch-*.env, or set ORDER_INIT_PEGIN=0"
    local missing=""
    if [ -n "${L1_BOOTSTRAP_PUBKEYS:-}" ]; then
        local p known
        for p in "${INIT_PUBKEYS[@]}"; do
            known=0
            local IFS=','
            for f in $L1_BOOTSTRAP_PUBKEYS; do
                [ "$(printf '%s' "$f" | tr -d '[:space:]')" = "$p" ] && known=1
            done
            [ "$known" -eq 1 ] || missing="$missing ${p:0:16}…"
        done
    fi
    [ -z "$missing" ] || log "WARN init-setup: peg-in target(s) not in the genesis bootstrap:${missing} — the peg-in still mints, but those keys cannot propose until staked"
    log "init-setup: ${#INIT_PUBKEYS[@]} target(s), ${ORDER_INIT_BIG} BIG each, L0 ${ORDER_INIT_L0_URL} -> chainId ordermatch"
}

# A rebuilt chain with no genesis BIG has no proposer at all, so a peg-in mint
# could never confirm. Only the reset path needs this (a running chain already
# has a genesis); it must be checked BEFORE the destructive step.
init_setup_require_bootstrap() {
    [ "$ORDER_INIT_PEGIN" = "1" ] || return 0
    if [ -z "${L1_BOOTSTRAP_PUBKEYS:-}" ] && [ "${ALLOW_NO_L1_BOOTSTRAP:-false}" != "true" ]; then
        die "init-setup: the rebuilt chain has no L1 genesis bootstrap (L1_BOOTSTRAP_PUBKEYS empty) — without genesis BIG no node can stake, so the chain never produces a block and a peg-in mint can never confirm. Set L1_BOOTSTRAP_PUBKEYS (part of the genesis hash), or ALLOW_NO_L1_BOOTSTRAP=true to proceed deliberately."
    fi
}

# True when the fresh chain already has an active validator, i.e. its peg-in
# mint can be included in a block. On a brand-new chain the operator must stake
# first (add-validator.sh register), which needs the genesis bootstrap.
init_setup_ready() {
    local ids count
    ids="$(mesh_validator_pubkeys)" || ids=""
    count="$(printf '%s\n' "$ids" | sed '/^$/d' | wc -l | tr -d ' ')"
    [ "$count" -gt 0 ]
}

# Peg the existing L0 BIG in for each target and wait for the L1 mint.
init_setup_pegin() {
    [ "$ORDER_INIT_PEGIN" = "1" ] || return 0
    [ "${#INIT_PUBKEYS[@]}" -gt 0 ] || die "init-setup: no targets resolved (call init_setup_preflight first)"
    local pk api sat
    api="https://${ADVS[0]}"
    sat=$(( ORDER_INIT_BIG * 1000000 ))
    [ "$sat" -gt 0 ] || die "init-setup: ORDER_INIT_BIG must be a positive whole number of BIG"
    for pk in "${INIT_PUBKEYS[@]}"; do
        log "init-setup: peg-in ${ORDER_INIT_BIG} BIG -> ${pk:0:16}… (chainId ordermatch)"
        WALLET="$ORDER_INIT_WALLET" L0_URL="$ORDER_INIT_L0_URL" CHAIN_ID=ordermatch \
            BENEFICIARY_PUBKEY="$pk" AMOUNT_BIG="$ORDER_INIT_BIG" \
            "$FUND_HELPER" check
        WALLET="$ORDER_INIT_WALLET" L0_URL="$ORDER_INIT_L0_URL" CHAIN_ID=ordermatch \
            BENEFICIARY_PUBKEY="$pk" AMOUNT_BIG="$ORDER_INIT_BIG" \
            "$FUND_HELPER" split
        WALLET="$ORDER_INIT_WALLET" L0_URL="$ORDER_INIT_L0_URL" CHAIN_ID=ordermatch \
            BENEFICIARY_PUBKEY="$pk" AMOUNT_BIG="$ORDER_INIT_BIG" \
            "$FUND_HELPER" pegin
        WALLET="$ORDER_INIT_WALLET" "$FUND_HELPER" waitmint "$api" "$pk" "$sat" "$ORDER_INIT_WAIT_SEC"
        log "init-setup: minted ${ORDER_INIT_BIG} BIG for ${pk:0:16}… on ordermatch"
    done
    log "init-setup: BIG is on l1-order. Next: add-validator.sh register --chain order --url ${api} --validator <file> --api-key <SERVER_APIKEY>"
}

# ── BIG ledger snapshot / verification across reset ───────────────────────
# output.coinvalue is BigInteger.toByteArray() (big-endian two's complement).
# Every BIG amount stays below 2^63, so the low 64 bits are exact; the quoted
# hex -> bit(64) cast is the only lossless way psql can turn bytea into an int.
big_ledger_sql() {
    cat <<'SQL'
SELECT address, SUM(sat) AS sat FROM (
    SELECT DISTINCT ON (o.hash, o.outputindex)
           COALESCE(o.toaddress, '') AS address,
           ('x' || lpad(right(encode(o.coinvalue, 'hex'), 16), 16, '0'))::bit(64)::bigint AS sat
    FROM outputs o
    JOIN blocks b ON b.hash = o.blockhash
    WHERE b.confirmed = true
      AND o.spent = false
      AND o.tokenid = 'bc'
    ORDER BY o.hash, o.outputindex, o.blockhash
) d
GROUP BY address
ORDER BY address;
SQL
}

# Every L0 vault lock this L1 already minted. The genesis carry-over replays the
# resulting ledger, so the bridge must skip exactly these outpoints (and only
# these: an outstanding lock that was never minted must still mint). The C1
# genesis lock list additionally records amount, token and whether the lock was
# carried into genesis or already consumed by a burn.
big_skip_sql() {
    printf "SELECT utxoblockhash || ':' || utxoindex || ',' || amount || ',' || lower(COALESCE(NULLIF(tokenidhex, ''), 'bc')) FROM vault WHERE chainid = '%s' ORDER BY lower(utxoblockhash), utxoindex;\n" \
        "$ORDER_CHAIN_ID"
}

# Confirmed burns on this L1 (the C1 one-burn marker). Their lock outpoints are
# `consumed`; every other previously-minted lock is `carried` (mint forbidden,
# one burn allowed so the carried wrapped value can still release L0 collateral).
big_burn_sql() {
    printf "SELECT key FROM pos_state WHERE service = 'pos' AND key LIKE 'bridgeburn_crosstangle-burn:%s:%%' ORDER BY key;\n" \
        "$ORDER_CHAIN_ID"
}

query_big_ledger() { # $1=node-index, SQL on stdin -> "address,sat" rows
    local idx="$1" host pgc sql
    # Read the SQL BEFORE any ssh call: pg_container_of runs a remote
    # `docker ps`, and that ssh consumes this function's stdin — the piped
    # query then reached psql as EOF and every ledger read came back empty
    # (an empty carry-over would have dropped the whole BIG ledger).
    sql="$(cat)"
    host="${HOSTS[$idx]}"
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || { echo "${host}: no running postgres container" >&2; return 1; }
    printf '%s\n' "$sql" \
        | remote "$host" "docker exec -i ${pgc} psql -U '${DB_USERNAME}' -d '${DBNS[$idx]}' -A -F, -t -v ON_ERROR_STOP=1"
}

sum_big_sat() { # stdin=address,sat rows -> total sat (bash ints: supply is 1e17 < 2^63)
    local total=0 addr sat
    while IFS=, read -r addr sat; do
        case "$sat" in ''|*[!0-9]*) continue ;; esac
        total=$(( total + sat ))
    done
    printf '%s' "$total"
}

# "total sha256" of one node's BIG ledger. The carry-over is only as good as
# the snapshot it starts from, so reset refuses to proceed when the nodes do
# not agree on the exact per-address ledger.
big_ledger_digest() { # $1=node-index -> "<total> <sha256|empty>"
    local idx="$1" rows err total digest
    err="$(mktemp)"
    if ! rows="$(big_ledger_sql | query_big_ledger "$idx" 2>"$err")"; then
        if grep -qi 'does not exist' "$err"; then
            rm -f "$err"; printf '0 empty'; return 0
        fi
        sed -n '1,5p' "$err" >&2; rm -f "$err"; return 1
    fi
    rm -f "$err"
    total="$(printf '%s\n' "$rows" | sum_big_sat)"
    if [ "$total" -eq 0 ] && [ -z "$(printf '%s\n' "$rows" | sed '/^$/d')" ]; then
        digest="empty"
    else
        digest="$(printf '%s\n' "$rows" | sed '/^$/d' | sha256sum | awk '{print $1}')"
        [ -n "$digest" ] || digest="empty"
    fi
    printf '%s %s' "$total" "$digest"
}

# Fail closed: the caller must be able to prove what BIG existed before it is
# dropped. A missing database is a fresh deploy, not a loss.
snapshot_big() { # $1=node-index -> BIG_SNAPSHOT_*, BIG_CARRYOVER_FILE, BIG_SKIP_FILE
    BIG_SNAPSHOT_FILE=""; BIG_SNAPSHOT_TOTAL=0
    BIG_CARRYOVER_FILE=""; BIG_SKIP_FILE=""
    BIG_BRIDGE_LOCKS_FILE=""
    BIG_CARRYOVER_ADDRS=0; BIG_SKIP_OUTPOINTS=0; BIG_CARRYOVER_SAFE=true; BIG_CARRYOVER_MAX=0
    local idx="$1" host="${HOSTS[$1]}" rows err total f base carry skip locks skip_rows burn_rows
    local burn_file blanks prev_locks_file locks_raw non_big_carried
    err="$(mktemp)"
    if ! rows="$(big_ledger_sql | query_big_ledger "$idx" 2>"$err")"; then
        if grep -qi 'does not exist' "$err"; then
            log "${host}: no ${DBNS[$idx]} database — fresh chain, nothing to snapshot"
            rm -f "$err"; return 0
        fi
        sed -n '1,5p' "$err" >&2; rm -f "$err"; return 1
    fi
    # The vault table is part of the same schema. A missing table means no lock
    # was ever minted on this database: a valid empty skip list, not a failure.
    if ! skip_rows="$(big_skip_sql | query_big_ledger "$idx" 2>"$err")"; then
        if grep -qi 'does not exist' "$err"; then
            skip_rows=""
        else
            sed -n '1,5p' "$err" >&2; rm -f "$err"; return 1
        fi
    fi
    if ! burn_rows="$(big_burn_sql | query_big_ledger "$idx" 2>"$err")"; then
        if grep -qi 'does not exist' "$err"; then
            burn_rows=""
        else
            sed -n '1,5p' "$err" >&2; rm -f "$err"; return 1
        fi
    fi
    rm -f "$err"
    total="$(printf '%s\n' "$rows" | sum_big_sat)"
    # Fail closed on a snapshot that cannot be right: a chain with confirmed
    # blocks but no BIG at all means the read was wrong (the 2026-12-24 reset
    # read outputs.confirmed, which the store does not maintain, and swallowed
    # the piped SQL on its own ssh call). Carrying that empty ledger into the
    # fresh genesis would destroy every holder's balance.
    if [ "$total" -le 0 ] && [ "${ALLOW_EMPTY_BIG_LEDGER:-false}" != "true" ]; then
        local blocks
        blocks="$(printf 'SELECT count(*) FROM blocks WHERE confirmed = true;\n' \
            | query_big_ledger "$idx" 2>/dev/null | tr -d '[:space:]')"
        case "$blocks" in
            ''|*[!0-9]*) blocks=0 ;;
        esac
        if [ "$blocks" -gt 0 ]; then
            echo "${host}: BIG ledger read returned no rows but ${blocks} confirmed blocks exist — refusing to snapshot an empty ledger (set ALLOW_EMPTY_BIG_LEDGER=true to accept it)" >&2
            return 1
        fi
    fi
    mkdir -p "$ORDER_BIG_SNAPSHOT_DIR"
    f="${ORDER_BIG_SNAPSHOT_DIR}/ordermatch-big-$(date +%Y%m%dT%H%M%S).csv"
    {
        echo "address,sat"
        printf '%s\n' "$rows"
        echo "TOTAL,${total}"
    } > "$f"
    sha256sum "$f" | awk '{print $1}' > "${f}.sha256"

    # Genesis carry-over (address,pubkey,value) and the bridge skip list.
    # Both are deterministic and staged identically on every node: the
    # carry-over is part of the genesis hash.
    base="${f%.csv}"
    carry="${base}.genesis.csv"
    skip="${base}.peg-in-skip.txt"
    locks="${base}.bridge-locks.csv"
    burn_file="$(mktemp)"
    prev_locks_file="$(mktemp)"
    locks_raw="$(mktemp)"
    printf '%s\n' "$burn_rows" | sed '/^$/d' \
        | sed 's/^bridgeburn_crosstangle-burn:[^:]*://' | sort -u > "$burn_file"
    # A second carry-over must not lose locks that the previous genesis lock
    # list already carried but that have no vault row on this L1 (their value
    # lives in the carried BIG ledger). Merge the staged previous lock list
    # with the current vault rows, preserving consumed status and applying any
    # burn confirmed since.
    if remote "$host" "test -f '${ORDER_BRIDGE_LOCKS_HOST_FILE}'" >/dev/null 2>&1; then
        remote "$host" "cat '${ORDER_BRIDGE_LOCKS_HOST_FILE}'" > "$prev_locks_file" 2>/dev/null \
            || { echo "${host}: cannot read the previous genesis lock list ${ORDER_BRIDGE_LOCKS_HOST_FILE}" >&2; rm -f "$burn_file" "$prev_locks_file" "$locks_raw"; return 1; }
    fi
    {
        echo "address,pubkey,value"
        printf '%s\n' "$rows" | awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ { print $1 ",," $2 }'
    } > "$carry"
    {
        echo "outpoint,amount,token,status"
        printf '%s\n' "$skip_rows" | sed '/^$/d' \
            | awk -F, -v bf="$burn_file" -v pf="$prev_locks_file" '
                BEGIN {
                    while ((getline line < bf) > 0) {
                        gsub(/[[:space:]]/, "", line)
                        if (line != "") burned[tolower(line)] = 1
                    }
                    close(bf)
                    while ((getline line < pf) > 0) {
                        sub(/^[[:space:]]+/, "", line); sub(/[[:space:]]+$/, "", line)
                        if (line == "" || line ~ /^#/) continue
                        if (tolower(line) == "outpoint,amount,token,status") continue
                        if (split(line, c, ",") != 4) {
                            print "malformed previous lock row: " line > "/dev/stderr"
                            bad = 1; continue
                        }
                        op = tolower(c[1]); amt = c[2] + 0; tok = tolower(c[3]); st = tolower(c[4])
                        if (op == "" || amt <= 0 || tok == "" || (st != "carried" && st != "consumed")) {
                            print "invalid previous lock row: " line > "/dev/stderr"
                            bad = 1; continue
                        }
                        if ((op in seen)) {
                            print "duplicate previous lock row: " op > "/dev/stderr"
                            bad = 1; continue
                        }
                        seen[op] = 1; prior[op] = 1
                        amount[op] = c[2]; token[op] = tok; order[++count] = op
                        if (st == "consumed") status[op] = "consumed"
                        else status[op] = ((op in burned) ? "consumed" : "carried")
                    }
                    close(pf)
                    if (bad) exit 2
                }
                {
                    line = $0
                    sub(/^[[:space:]]+/, "", line); sub(/[[:space:]]+$/, "", line)
                    if (line == "") next
                    if (split(line, c, ",") != 3) {
                        print "malformed vault lock row: " line > "/dev/stderr"
                        bad2 = 1; next
                    }
                    op = tolower(c[1]); tok = tolower(c[3])
                    if (!(op in seen)) {
                        seen[op] = 1; amount[op] = c[2]; token[op] = tok; order[++count] = op
                        status[op] = ((op in burned) ? "consumed" : "carried")
                    } else if (amount[op] + 0 != c[2] + 0 || token[op] != tok) {
                        print "previous lock row disagrees with vault row for " op > "/dev/stderr"
                        bad2 = 1
                    }
                }
                END {
                    if (bad || bad2) exit 2
                    for (i = 1; i <= count; i++) {
                        op = order[i]
                        print op "," amount[op] "," token[op] "," status[op]
                    }
                }'
    } > "$locks_raw"
    if [ $? -ne 0 ]; then
        rm -f "$burn_file" "$prev_locks_file" "$locks_raw"
        echo "${host}: cannot build the genesis bridge lock list" >&2
        return 1
    fi
    {
        head -n 1 "$locks_raw"
        tail -n +2 "$locks_raw" | LC_ALL=C sort
    } > "$locks"
    rm -f "$burn_file" "$prev_locks_file" "$locks_raw"
    # This reset carries only BIG. A non-BIG lock whose value is not carried
    # would be marked carried with no wrapped token to burn, so refuse unless
    # the caller (prod-order-reset.sh) also carries every non-BIG token value.
    non_big_carried="$(awk -F, 'NR > 1 && tolower($3) != "bc" && $4 == "carried" { n++ } END { print n + 0 }' "$locks")"
    # Finding 3 (2026-12-26 review): only a reset that actually replays the old
    # ledger into genesis can strand a non-BIG lock. A fresh coordinated cut
    # (ORDER_RESET_KEEP_BIG=0) carries nothing over, so the non-BIG guard must
    # not block it before L0 is wiped. Standalone `big-snapshot` keeps the
    # default KEEP_BIG=1/CARRYOVER=1 and therefore still fails closed.
    if [ "$non_big_carried" -gt 0 ] \
        && [ "${ORDER_RESET_KEEP_BIG:-1}" = "1" ] \
        && [ "${ORDER_RESET_CARRYOVER:-1}" = "1" ] \
        && [ "${ORDER_RESET_TOKENS_CARRIED:-false}" != "true" ]; then
        echo "${host}: ${non_big_carried} non-BIG vault lock(s) are not carried by this BIG-only carry-over reset; their wrapped token value would be lost. Carry the non-BIG tokens too (prod-order-reset.sh sets ORDER_RESET_TOKENS_CARRIED=true after snapshotting them), or use ORDER_RESET_KEEP_BIG=0 for a fresh coordinated cut." >&2
        return 1
    fi
    {
        echo "# L0 ${ORDER_CHAIN_ID} vault outpoints represented in the genesis carry-over"
        tail -n +2 "$locks" | cut -d, -f1
    } > "$skip"
    sha256sum "$carry" | awk '{print $1}' > "${carry}.sha256"
    sha256sum "$skip" | awk '{print $1}' > "${skip}.sha256"
    sha256sum "$locks" | awk '{print $1}' > "${locks}.sha256"

    BIG_CARRYOVER_ADDRS="$(printf '%s\n' "$rows" | awk -F, 'NF >= 2 && $1 != "" && $2 ~ /^[0-9]+$/ { n++ } END { print n+0 }')"
    BIG_SKIP_OUTPOINTS="$(sed '/^#/d;/^$/d' "$skip" | wc -l | tr -d ' ')"
    BIG_BRIDGE_LOCKS_COUNT="$BIG_SKIP_OUTPOINTS"
    BIG_CARRYOVER_MAX="$(printf '%s\n' "$rows" | awk -F, 'NF >= 2 && $2 ~ /^[0-9]+$/ && $2+0 > m { m = $2+0 } END { print m+0 }')"
    blanks="$(printf '%s\n' "$rows" | awk -F, 'NF >= 2 && $1 == "" && $2 ~ /^[0-9]+$/ && $2+0 > 0 { n++ } END { print n+0 }')"
    if [ "$blanks" -gt 0 ]; then
        BIG_CARRYOVER_SAFE=false
        echo "[prod-order] WARN ${host}: ${blanks} unspent BIG row(s) have no base58 address — a genesis carry-over cannot encode them" >&2
    fi

    BIG_SNAPSHOT_FILE="$f"; BIG_SNAPSHOT_TOTAL="$total"
    BIG_CARRYOVER_FILE="$carry"; BIG_SKIP_FILE="$skip"; BIG_BRIDGE_LOCKS_FILE="$locks"
    log "${host}: BIG snapshot: ${BIG_CARRYOVER_ADDRS} addresses, ${total} sat -> ${f}"
    log "${host}: carry-over genesis ${carry} (${BIG_CARRYOVER_ADDRS} outputs), skip list ${skip} (${BIG_SKIP_OUTPOINTS} locks)"
    log "${host}: bridge lock list ${locks} (${BIG_BRIDGE_LOCKS_COUNT} locks)"
}

# The re-mint needs the bridge active AND a signing key; without them the fresh
# chain would only hold the genesis bootstrap.
bridge_can_remint() { # $1=node-index
    local idx="$1" host="${HOSTS[$1]}" cname="${CNAMES[$1]}" active pri
    active="${BRIDGE_ACTIVE:-$(live_env_value "$host" "$cname" BRIDGE_ACTIVE 2>/dev/null || true)}"
    pri="${BRIDGE_ISSUANCE_PRIKEY:-$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPRIKEYHEX 2>/dev/null || true)}"
    [ "$active" = "true" ] && [ -n "$pri" ]
}

# Reads L0's live bootstrap spec (0:<genesisHash>:<validatorSetHex>) from its
# getBridgeBootstrapState endpoint. Used by the coordinated-reset guard and
# to pass exactly L0's fresh spec to the re-cut ORDER nodes.
l0_live_bootstrap_spec() {
    local url="${ORDER_INIT_L0_URL:-${BRIDGE_L0_URL:-https://eu1.bigtangle.org}}"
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
    local hash="${ORDER_PREVIOUS_L0_GENESIS:-}" old_bootstrap
    if [ -z "$hash" ]; then
        old_bootstrap="$(live_env_value "${HOSTS[0]}" "${CNAMES[0]}" BRIDGE_BOOTSTRAP_STATES 2>/dev/null || true)"
        if [ -n "$old_bootstrap" ]; then
            hash="$(printf '%s' "$old_bootstrap" | tr ';|' '\n\n' \
                | sed -n 's/^L0=0:\([0-9a-fA-F]\{64\}\):.*/\1/p' | head -n 1)"
        fi
    fi
    [ -n "$hash" ] || return 1
    printf '%s' "$hash"
}

# Wait for the fresh chain's BIG total to reach the snapshot (the bridge mints
# the outstanding locks in its own time, or genesis already carries the ledger).
# Per-address drift is reported; a carry-over reset additionally fails when a
# snapshot address ends up below its pre-reset balance.
verify_big_after_reset() { # [$1=label for the wait message]
    [ -n "${BIG_SNAPSHOT_FILE:-}" ] && [ "${BIG_SNAPSHOT_TOTAL:-0}" -gt 0 ] || return 0
    local deadline now rows actual tmp missing label="${1:-the bridge to re-mint the existing locks}"
    deadline=$(( $(date +%s) + ORDER_RESET_VERIFY_SEC ))
    log "reset: waiting up to ${ORDER_RESET_VERIFY_SEC}s for ${label} (target ${BIG_SNAPSHOT_TOTAL} sat)"
    while :; do
        rows="$(big_ledger_sql | query_big_ledger 0 2>/dev/null || true)"
        actual="$(printf '%s\n' "$rows" | sum_big_sat)"
        if [ "$actual" -ge "$BIG_SNAPSHOT_TOTAL" ]; then
            log "reset: BIG total ${actual} sat >= snapshot ${BIG_SNAPSHOT_TOTAL} sat — preserved"
            break
        fi
        now=$(date +%s)
        if [ "$now" -ge "$deadline" ]; then
            echo "[prod-order] WARN reset: BIG total ${actual} sat < snapshot ${BIG_SNAPSHOT_TOTAL} sat — not everything re-minted yet" >&2
            return 1
        fi
        sleep 10
    done
    tmp="$(mktemp)"
    printf '%s\n' "$rows" > "$tmp"
    awk -F, 'NR == FNR { if (FNR > 1 && $1 != "TOTAL") want[$1] = $2; next }
             { got[$1] = $2 }
             END { for (a in want) if (want[a] != got[a])
                       printf "  %s: was %s sat, now %s sat\n", a, want[a], (a in got ? got[a] : 0) }' \
        "$BIG_SNAPSHOT_FILE" "$tmp" | sed -n '1,20p' >&2
    if [ "${BIG_CARRYOVER_ACTIVE:-false}" = "true" ]; then
        missing="$(awk -F, 'NR == FNR { if (FNR > 1 && $1 != "TOTAL") want[$1] = $2 + 0; next }
             { got[$1] = $2 + 0 }
             END { for (a in want) if ((a in got ? got[a] : 0) < want[a])
                       printf "  %s: was %s sat, now %s sat\n", a, want[a], (a in got ? got[a] : 0) }' \
            "$BIG_SNAPSHOT_FILE" "$tmp")"
        if [ -n "$missing" ]; then
            echo "[prod-order] WARN reset: carry-over address(es) are below the snapshot — later holders were not preserved:" >&2
            printf '%s\n' "$missing" | sed -n '1,20p' >&2
            rm -f "$tmp"
            return 1
        fi
    fi
    rm -f "$tmp"
    return 0
}

cmd_big_snapshot() {
    snapshot_big 0 || die "cannot read the ordermatch BIG ledger"
    log "wrote ${BIG_SNAPSHOT_FILE} (${BIG_SNAPSHOT_TOTAL} sat)"
    log "genesis carry-over: ${BIG_CARRYOVER_FILE} (${BIG_CARRYOVER_ADDRS} outputs)"
    log "peg-in skip list:   ${BIG_SKIP_FILE} (${BIG_SKIP_OUTPOINTS} locks)"
    log "bridge lock list:   ${BIG_BRIDGE_LOCKS_FILE} (${BIG_BRIDGE_LOCKS_COUNT:-0} locks)"
}

cmd_big_report() { # [$1=snapshot CSV] — default: newest under ORDER_BIG_SNAPSHOT_DIR
    local snap="${1:-}" want rows got
    if [ -z "$snap" ]; then
        snap="$(ls -1t "$ORDER_BIG_SNAPSHOT_DIR"/ordermatch-big-*.csv 2>/dev/null | head -n 1 || true)"
    fi
    [ -n "$snap" ] && [ -f "$snap" ] || die "no BIG snapshot found (run: $0 big-snapshot, or pass a CSV)"
    want="$(sed -n 's/^TOTAL,//p' "$snap" | tail -n 1)"
    [ -n "$want" ] || die "${snap} has no TOTAL row"
    rows="$(big_ledger_sql | query_big_ledger 0)" || die "cannot read the ordermatch BIG ledger"
    got="$(printf '%s\n' "$rows" | sum_big_sat)"
    log "snapshot ${snap}: ${want} sat"
    log "live ledger: ${got} sat"
    if [ "$got" -ge "$want" ]; then
        log "BIG preserved (live total >= snapshot)"
    else
        log "WARN BIG below the snapshot: $(( want - got )) sat missing"
        return 1
    fi
}

# Pull the pinned image on one host before anything destructive, so a bad or
# missing tag fails while the old container is still there to fall back to.
pull_image() { # $1=host
    ensure_image "$1" \
        || die "${1}: image pull failed for ${ORDER_IMAGE}:${IMAGE_TAG} (no cached image)"
}

# Keep an inherited keystore bind mount discoverable after the container is
# removed: start_one only knows the host-local /data/<cname>-keystore.* path.
stage_inherited_mount() { # $1=host $2="-v src:dst:mode" $3=host target path; 1 = NOT preserved
    [ -n "$2" ] || return 0
    local src
    src="$(printf '%s' "$2" | sed 's/^-v //; s/:.*//')"
    [ -n "$src" ] || return 0
    [ "$src" = "$3" ] && return 0
    remote "$1" "test -s '$3' || cp -p '$src' '$3'" >/dev/null 2>&1 || return 1
    log "$1: preserved inherited keystore source $src as $3"
}

# Retain everything start_one would otherwise inherit from a LIVE container.
# reset/resync remove that container first, so anything not captured here is
# lost: the node would restart with an empty API key/DB password or a different
# validator identity. Fills the per-node PKEYS entry rather than a single
# exported key, which could be borrowed by another node.
capture_live_node_config() { # $1=node-index
    # `local a="$1" b="${X[$a]}"` expands every word BEFORE assigning, so the
    # second assignment sees the caller's (unset) `idx` under `set -u`.
    local idx="$1"
    local host="${HOSTS[$idx]}" cname="${CNAMES[$idx]}" v m h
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
        [ -n "$v" ] && BRIDGE_VAULT_PUBKEYS="$v"
    fi
    if [ -z "${BRIDGE_VAULT_M:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTM)" || true
        [ -n "$v" ] && BRIDGE_VAULT_M="$v"
    fi
    if [ -z "${BRIDGE_VAULT_PUBKEYS:-}" ] && [ -z "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$v" ] && BRIDGE_VAULT_PUBKEY="$v"
    fi
    if [ -z "${BRIDGE_L0_URL:-}" ]; then
        v="$(live_env_value "$host" "$cname" ANCHOR_L0URL)" || true
        [ -n "$v" ] && BRIDGE_L0_URL="$v"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PUBKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPUBKEYHEX)" || true
        [ -n "$v" ] && BRIDGE_ISSUANCE_PUBKEY="$v"
    fi
    if [ -z "${BRIDGE_ISSUANCE_PRIKEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_ISSUANCEPRIKEYHEX)" || true
        [ -n "$v" ] && BRIDGE_ISSUANCE_PRIKEY="$v"
    fi
    if [ -z "${BRIDGE_TRUSTED_L0_SOURCE:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_TRUSTEDL0SOURCE)" || true
        [ -n "$v" ] && BRIDGE_TRUSTED_L0_SOURCE="$v"
    fi
    # Preserve the embedded notifier across reset/down: after cmd_down there is
    # no live container left to inherit NOTIFY_ENABLED / NOTIFY_HMAC_KEY from.
    if [ -z "${NOTIFY_ENABLED:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_ENABLED)" || true
        [ -n "$v" ] && NOTIFY_ENABLED="$v"
    fi
    if [ -z "${NOTIFY_HMAC_KEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_HMAC_KEY)" || true
        [ -n "$v" ] && NOTIFY_HMAC_KEY="$v"
    fi
    if [ -z "${NOTIFY_CHAIN:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_CHAIN)" || true
        [ -n "$v" ] && NOTIFY_CHAIN="$v"
    fi
    if [ "${#PKEYS[@]}" -eq 0 ]; then
        for h in "${HOSTS[@]}"; do PKEYS+=(""); done
    fi
    if [ -z "${PKEYS[$idx]:-}" ] \
        && { [ "${#KEYFILES[@]}" -eq 0 ] || [ -z "${KEYFILES[$idx]:-}" ]; } \
        && [ -z "${POS_VALIDATOR_KEYFILE:-}" ]; then
        v="$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY)" || true
        if [ -n "$v" ]; then PKEYS[$idx]="$v"; log "${host} (${ADVS[$idx]}): captured POS_VALIDATOR_KEY"; fi
    fi
    m="$(inherit_mount /validator-keystore.json "$host" "$cname" 2>/dev/null || true)"
    stage_inherited_mount "$host" "$m" "/data/${cname}-keystore.json" \
        || die "${host}: cannot preserve the live keystore mount (${m}) — stage it to /data/${cname}-keystore.json before reset/resync"
    m="$(inherit_mount /validator-keystore.pass "$host" "$cname" 2>/dev/null || true)"
    stage_inherited_mount "$host" "$m" "/data/${cname}-keystore.pass" \
        || die "${host}: cannot preserve the live keystore password mount (${m}) — stage it to /data/${cname}-keystore.pass before reset/resync"
}

# True when this node has a validator key from any source start_one can replay.
node_has_validator_key() { # $1=node-index
    local idx="$1" kf="" kpf=""
    [ -n "${PKEYS[$idx]:-}" ] && return 0
    [ -n "${POS_VALIDATOR_KEY:-}" ] && return 0
    if [ "${#KEYFILES[@]}" -gt 0 ] && [ -n "${KEYFILES[$idx]:-}" ]; then
        kf="${KEYFILES[$idx]}"
    else
        kf="${POS_VALIDATOR_KEYFILE:-}"
    fi
    if [ -n "$kf" ]; then
        if [ "${#KEYPASSFILES[@]}" -gt 0 ] && [ -n "${KEYPASSFILES[$idx]:-}" ]; then
            kpf="${KEYPASSFILES[$idx]}"
        else
            kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"
        fi
        [ -n "$kpf" ] && [ -f "$kf" ] && [ -f "$kpf" ]
        return $?
    fi
    remote "${HOSTS[$idx]}" "test -s /data/${CNAMES[$idx]}-keystore.json && test -s /data/${CNAMES[$idx]}-keystore.pass" >/dev/null 2>&1 && return 0
    return 1
}

cmd_resync() { # $1 = node selector
    local sel="${1:-}" idx=-1 i kf kpf
    [ -n "$sel" ] || die "resync requires a node selector (advertised label, preferred because db/container names repeat across hosts)"
    # ORDER_DB_NAMES / ORDER_CONTAINERS are identical on every host, so those
    # selectors match all nodes. Silently taking the first match resynced the
    # wrong node; require exactly one match.
    local matches=()
    for i in "${!HOSTS[@]}"; do
        if [ "${ADVS[$i]%%.*}" = "$sel" ] || [ "${DBNS[$i]}" = "$sel" ] || [ "${CNAMES[$i]}" = "$sel" ]; then
            matches+=("$i")
        fi
    done
    [ "${#matches[@]}" -gt 0 ] || die "no ORDER node matches '${sel}' among advertised[${ADVS[*]}] db[${DBNS[*]}] container[${CNAMES[*]}]"
    if [ "${#matches[@]}" -gt 1 ]; then
        local labels=""
        for i in "${matches[@]}"; do labels+=" ${ADVS[$i]%%.*}"; done
        die "resync selector '${sel}' is ambiguous (matches:${labels}) — db and container names repeat across hosts. Use the advertised label, e.g. 'resync ${ADVS[${matches[0]}]%%.*}'"
    fi
    idx="${matches[0]}"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" cname="${CNAMES[$idx]}" dbn="${DBNS[$idx]}" pgc
    # Guard: a resynced validator must come back with its validator key, or it
    # returns as a non-validator and finality cannot recover. Refuse unless the
    # operator explicitly says this node is not a validator. Key resolution
    # mirrors start_one: keystore file → live-mount reuse → hex env → live hex.
    local pk="" has_key=false
    if [ "${#KEYFILES[@]}" -gt 0 ] && [ -n "${KEYFILES[$idx]:-}" ]; then
        kf="${KEYFILES[$idx]}"
        if [ "${#KEYPASSFILES[@]}" -gt 0 ]; then kpf="${KEYPASSFILES[$idx]:-}"; else kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"; fi
        [ -n "$kpf" ] && [ -f "$kf" ] && [ -f "$kpf" ] && has_key=true
    elif [ -n "${POS_VALIDATOR_KEYFILE:-}" ]; then
        kf="${POS_VALIDATOR_KEYFILE}"
        kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"
        [ -n "$kpf" ] && [ -f "$kf" ] && [ -f "$kpf" ] && has_key=true
    fi
    if [ "${#PKEYS[@]}" -gt 0 ]; then pk="${PKEYS[$idx]}"; else pk="${POS_VALIDATOR_KEY:-}"; fi
    if [ -n "$pk" ]; then has_key=true; fi
    if [ "$has_key" = false ]; then
        if [ -n "$(inherit_mount /validator-keystore.json "$host" "$cname" 2>/dev/null || true)" ]; then has_key=true; fi
    fi
    # Every destructive prerequisite is resolved BEFORE anything is removed:
    # image pulled, and all live-only settings (API key, DB password, bridge
    # keys, genesis bootstrap, validator key/keystore) retained in the shell.
    require_image_tag
    require_apikey_gate
    capture_live_genesis_bootstrap
    capture_live_node_config "$idx"
    pull_image "$host"
    if [ -n "${PKEYS[$idx]:-}" ]; then pk="${PKEYS[$idx]}"; has_key=true; fi
    if [ "$has_key" = false ] && [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ] \
        && ! node_has_validator_key "$idx"; then
        die "resync ${adv}: no validator key from any source (keystore file, POS_VALIDATOR_KEYS/POS_VALIDATOR_KEY, or live inheritance) — ${adv} would return as a non-validator. Export the deploy env (see resync-order-node.md), or set ALLOW_NO_VALIDATOR=true if this node is intentionally not a validator."
    fi
    pgc="$(pg_container_of "$idx")"
    [ -n "$pgc" ] || die "${host}: no running postgres container found"
    log "resync ${adv} (${host}): removing container ${cname} and dropping database ${dbn} in ${pgc} (peers untouched)"
    remote "$host" "docker rm -f ${cname} >/dev/null 2>&1 || true"
    remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'DROP DATABASE IF EXISTS ${dbn} WITH (FORCE);'" \
        || die "${host}: cannot drop database ${dbn}"
    start_one "$idx"
    wait_api "$host" "$adv" "${APORTS[$idx]}" "$cname"
    verify_finality "$idx"
    cmd_status
}

# Delete + recreate this chain's Kafka topics so pre-reset blocks (the mirror
# retains data for 3 days by default, KAFKA_RETENTION_MS=259200000) cannot
# replay on the fresh chain.
kafka_purge_preflight() {
    if [ "$RUN_KAFKA" != "true" ]; then
        if [ "${ALLOW_KAFKA_PURGE_SKIP:-false}" != "true" ]; then
            die "Kafka purge skipped (RUN_KAFKA=${RUN_KAFKA}) — refusing reset: stale pre-reset blocks would replay forever. Set ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
        fi
        log "WARN: Kafka purge skipped by explicit operator opt-out (RUN_KAFKA=${RUN_KAFKA}, ALLOW_KAFKA_PURGE_SKIP=true) — stale blocks may replay"
        return 0
    fi
    local script="${PROD_DIR}/kafka/prod-kafka.sh"
    if [ ! -x "$script" ]; then
        die "Kafka purge helper ${script} not found or not executable — refusing reset: stale pre-reset blocks (Kafka default retention 3 days, KAFKA_RETENTION_MS=259200000) could replay. Restore the helper or set RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
    fi
    KAFKA_CHAINS="${ORDER_KAFKA_CHAINS}" SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$script" check \
        || die "Kafka broker not reachable or controller quorum unavailable via ${script} — refusing reset: a purge after cmd_down would leave every node removed and every database dropped without a reachable broker/controller majority"
    log "Kafka broker and controller quorum healthy (checked before reset)"
    return 0
}

purge_kafka() {
    kafka_purge_preflight
    [ "$RUN_KAFKA" = "true" ] || return 0
    local script="${PROD_DIR}/kafka/prod-kafka.sh"
    log "purging Kafka topics for chain ${ORDER_KAFKA_CHAINS} (drops pre-reset blocks that would otherwise replay forever)"
    KAFKA_CHAINS="${ORDER_KAFKA_CHAINS}" SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$script" purge \
        || die "Kafka purge failed — refusing reset: nodes would replay stale pre-reset blocks. Fix the broker/topic state, or set RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
}

cmd_reset() {
    local yes=false
    [ "${1:-}" = "--yes" ] && yes=true
    # C2/C3 guard (2026-12-26 review): the ORDER chain enables the
    # decentralized bridge light client from genesis. Resetting ORDER alone
    # while L0 keeps the old bridge state re-mints carried-over locks (the
    # skip list is only enforced by the mint producer) and leaves L0 with the
    # old bootstrap, which rejects every later anchor from the fresh chain and
    # forks nodes that resync. Until per-generation bootstraps exist, refuse
    # an L1-only reset before touching any container, database or topic.
    if [ "$ORDER_RESET_WITH_L0" != "true" ]; then
        die "reset refused: the ORDER light-client bridge is enabled from genesis. An L1-only reset double-mints carried-over locks and strands L0 anchors; reset L0 and ORDER together, update BRIDGE_BOOTSTRAP_STATES on every node, and set ORDER_RESET_WITH_L0=true to confirm."
    fi
    log "reset: ORDER_RESET_WITH_L0=true acknowledged — L0 must be re-cut together with this ORDER genesis"
    # Coordinated reset: L0 is re-cut, so the old L0 vault collateral and lock
    # records are gone. Legacy carry-over of the old BIG ledger (or bridge
    # re-mint of old locks) is retired: it would create wrapped BIG without L0
    # collateral to burn against. Only a fresh chain (ORDER_RESET_KEEP_BIG=0)
    # is supported; there is no disabled-bridge carve-out on this image.
    if [ "$ORDER_RESET_KEEP_BIG" = "1" ]; then
        die "reset refused: legacy carry-over reset is retired — every current ORDER chain enables the bridge light client from genesis, so ORDER_RESET_KEEP_BIG=1 has no matching L0 vault collateral. ORDER_RESET_CARRYOVER is a retired flag ignored by reset. Use ORDER_RESET_KEEP_BIG=0 for a coordinated fresh cut (fund from the fresh L0 with init-setup)."
    fi
    # The flag alone is not proof: verify L0's live genesis really differs from
    # the L0 genesis the running ORDER mesh was using, then pass exactly the
    # live L0 spec to the fresh ORDER nodes. The previous hash comes from
    # ORDER_PREVIOUS_L0_GENESIS or the live container, never from
    # BRIDGE_BOOTSTRAP_STATES (which may already hold the new spec).
    local old_l0_hash fresh_l0_spec
    old_l0_hash="$(previous_l0_genesis_hash)" \
        || die "reset refused: no previous L0 genesis hash is available. Record it from the running ORDER container or set ORDER_PREVIOUS_L0_GENESIS=<old L0 genesis hash> before resetting, so the re-cut can be verified."
    fresh_l0_spec="$(l0_live_bootstrap_spec)" \
        || die "reset refused: cannot read L0's current bootstrap from ${ORDER_INIT_L0_URL:-${BRIDGE_L0_URL:-https://eu1.bigtangle.org}}/getBridgeBootstrapState — bring the freshly re-cut L0 up before resetting ORDER"
    if [ "$(printf '%s' "$fresh_l0_spec" | cut -d: -f1)" != "0" ] \
        || [ "$(printf '%s' "$fresh_l0_spec" | cut -d: -f2 | tr 'A-F' 'a-f')" = "$(printf '%s' "$old_l0_hash" | tr 'A-F' 'a-f')" ]; then
        die "reset refused: L0 still serves its pre-reset genesis ${old_l0_hash} — re-cut L0 first (prod.sh reset with L0_RESET_WITH_L1=true), bring it up, then reset ORDER with ORDER_RESET_WITH_L0=true"
    fi
    BRIDGE_BOOTSTRAP_STATES="L0=${fresh_l0_spec}"
    log "reset: fresh L0 bootstrap for ORDER: L0=${fresh_l0_spec} (replaces previous L0 genesis ${old_l0_hash})"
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
    # Recovery must not destroy state it needs to come back. Validate the image
    # tag and the Mainnet API key BEFORE removing containers or dropping
    # databases: cmd_up performs the same checks, but by then the old
    # containers (and any group/password the operator relied on) are gone.
    require_image_tag
    require_apikey_gate strict
    # The fresh chain cannot author its first beacon without a bootstrap
    # validator set, and the list is part of the genesis hash. Inherit the
    # running mesh's value when the operator did not export one (a reset keeps
    # the chain's validator set unless deliberately changed), then refuse to
    # drop the databases without it: the app would fail at startup instead, on
    # every node, after the old chain is already gone. Every readable live node
    # must agree.
    preflight_genesis_validators
    # Snapshot the BIG ledger BEFORE anything destructive for the audit trail
    # (big-report). A coordinated fresh cut never carries it into genesis.
    if ! snapshot_big 0; then
        [ "$ALLOW_SKIP_BIG_SNAPSHOT" = "true" ] \
            || die "cannot snapshot the BIG ledger — refusing reset (set ALLOW_SKIP_BIG_SNAPSHOT=true to accept the loss)"
        log "WARN reset: BIG snapshot failed; continuing because ALLOW_SKIP_BIG_SNAPSHOT=true"
    fi
    # Resolve and retain the complete per-node configuration and pull the
    # image BEFORE removing anything: after cmd_down the live containers are
    # gone and their API key, DB password, bridge keys, genesis bootstrap and
    # validator keys can no longer be inherited.
    capture_live_genesis_bootstrap
    init_setup_preflight
    init_setup_require_bootstrap
    local ri kf kpf
    for ri in "${!HOSTS[@]}"; do
        if [ "${#KEYFILES[@]}" -gt 0 ]; then kf="${KEYFILES[$ri]:-}"; else kf="${POS_VALIDATOR_KEYFILE:-}"; fi
        if [ "${#KEYPASSFILES[@]}" -gt 0 ]; then kpf="${KEYPASSFILES[$ri]:-}"; else kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"; fi
        if [ -n "$kf" ]; then
            [ -n "$kpf" ] || die "reset refused: ${ADVS[$ri]} has a validator keystore file without a password file"
            [ -f "$kf" ] || die "reset refused: validator keystore file not found: ${kf}"
            [ -f "$kpf" ] || die "reset refused: validator keystore password file not found: ${kpf}"
        fi
        capture_live_node_config "$ri"
        pull_image "${HOSTS[$ri]}"
        if [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ] && ! node_has_validator_key "$ri"; then
            die "refusing reset: ${ADVS[$ri]} has no resolvable validator key — it would come back as a non-validator. Staging a keystore or exporting POS_VALIDATOR_KEYS/POS_VALIDATOR_KEY first (or ALLOW_NO_VALIDATOR=true if intended)."
        fi
    done
    # Finding 1 (2026-12-26 review): validate the captured configuration
    # BEFORE cmd_down/drop, so an incomplete reset cannot fail only after the
    # old chain is gone.
    { [ -n "${BRIDGE_VAULT_PUBKEYS:-}" ] || [ -n "${BRIDGE_VAULT_PUBKEY:-}" ]; } \
        || die "refusing reset: no bridge vault configuration is available (BRIDGE_VAULT_PUBKEYS/BRIDGE_VAULT_M or BRIDGE_VAULT_PUBKEY). Export it or keep the live container running so reset can capture it; the ORDER light-client bridge cannot mint without it."
    if [ -n "${BRIDGE_ISSUANCE_PUBKEY:-}" ] || [ -n "${BRIDGE_ISSUANCE_PRIKEY:-}" ]; then
        [ -n "${BRIDGE_ISSUANCE_PUBKEY:-}" ] && [ -n "${BRIDGE_ISSUANCE_PRIKEY:-}" ] \
            || die "refusing reset: bridge issuance pubkey and prikey must be set together"
    fi
    if [ -n "${BRIDGE_TRUSTED_L0_SOURCE:-}" ] \
        && [ "$BRIDGE_TRUSTED_L0_SOURCE" != "true" ] && [ "$BRIDGE_TRUSTED_L0_SOURCE" != "false" ]; then
        die "refusing reset: BRIDGE_TRUSTED_L0_SOURCE must be true or false (got '${BRIDGE_TRUSTED_L0_SOURCE}')"
    fi
    upgrade_order_preflight
    notify_preflight
    # Every fatal image, quorum and Kafka preflight must complete while the old
    # chain is still serving: cmd_up skips none of them after the drop.
    ORDER_IMAGE_PULLED=true
    check_quorum_layout
    ORDER_QUORUM_CHECKED=true
    kafka_purge_preflight
    reset_pg_preflight
    # Stop every node first so no connection holds the databases open.
    cmd_down
    # Remove any stale carry-over/skip/lock-list files: a coordinated fresh cut
    # carries nothing over and those paths are part of the old chain's identity.
    for ri in "${!HOSTS[@]}"; do
        remote "${HOSTS[$ri]}" "rm -f '${ORDER_CARRYOVER_HOST_FILE}' '${ORDER_PEG_IN_SKIP_HOST_FILE}' '${ORDER_BRIDGE_LOCKS_HOST_FILE}'" \
            || die "${HOSTS[$ri]}: could not remove stale genesis carry-over files — a later start would reuse them as this chain's genesis"
    done
    for i in "${!HOSTS[@]}"; do
        reset_db "$i"
    done
    purge_kafka
    log "databases reset; redeploying with ${ORDER_IMAGE}:${IMAGE_TAG}"
    # A reset is the explicit fresh-chain bootstrap: finality and votes do not
    # exist yet, and validators are staked afterwards.
    if [ -z "${ORDER_DUTY_MIGRATE_ARGS:-}" ]; then
        ORDER_DUTY_MIGRATE_ARGS="-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0"
    fi
    ORDER_CARRYOVER_ENABLED=false
    ALLOW_FRESH_CHAIN=true cmd_up
    if [ "$ORDER_INIT_PEGIN" = "1" ] && init_setup_ready; then
        init_setup_pegin
    elif [ "$ORDER_INIT_PEGIN" = "1" ]; then
        log "WARN reset: no active ORDER validator yet — the BIG peg-in cannot confirm."
        log "      Stake first: add-validator.sh register --chain order --url https://${ADVS[0]} --validator <file> --api-key <SERVER_APIKEY>"
        log "      Then run:   $0 init-setup"
    fi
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
    [ "$rc" -eq 255 ] && echo "[prod-order] WARN $1: ssh failed reading live $3 after retries" >&2
    printf '%s\n' "$env" | sed -n "s/^$3=//p" | head -n 1
    return 0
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
        pub="$(live_env_value "${HOSTS[$i]}" "${CNAMES[$i]}" BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB)" || true
        [ -n "$pub" ] || continue
        sat="$(live_env_value "${HOSTS[$i]}" "${CNAMES[$i]}" BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT)" || true
        L1_BOOTSTRAP_PUBKEYS="$pub"
        L1_BOOTSTRAP_SAT="${sat:-33000000000}"
        log "reset: preserving the live L1 genesis bootstrap from ${CNAMES[$i]} on ${HOSTS[$i]} (the genesis hash would change without it)"
        return 0
    done
    log "WARN reset: no live node advertises an L1 genesis bootstrap — the rebuilt chain will have none (export L1_BOOTSTRAP_PUBKEYS if that is wrong)"
}

# One bind-mount of the live container, re-applied when the operator did not
# stage a new file (keystore upgrades stay secretless). $1=container-dest
# $2=host $3=container → "-v src:dst:mode" or empty. Best-effort: always
# returns 0 so an absent container yields empty instead of killing the script
# silently inside $(...) under `set -euo pipefail` on fresh deploys.
inherit_mount() {
    local out="" rc=255 try
    for try in 1 2 3 4 5; do
        out="$(remote "$2" "docker inspect -f '{{range .Mounts}}{{println .Source .Destination .Mode}}{{end}}' $3 2>/dev/null")" && rc=0 || rc=$?
        [ "$rc" -ne 255 ] && break
        sleep 3
    done
    printf '%s\n' "$out" | awk -v dst="$1" '$2 == dst {print "-v " $1 ":" $2 ":" $3; exit}'
    return 0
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

# Stage a world-readable, non-secret file (genesis carry-over / peg-in skip
# list) and verify the remote sha256 matches the local one. Identical content
# on every host is consensus-critical: the carry-over is part of the genesis
# hash and the skip list decides which locks must not be re-minted.
stage_public_file() { # $1=local $2=host $3=remote-path
    [ -f "$1" ] || die "file not found: $1"
    local user tmp want got
    user="$(ssh_user_of "$2")"
    want="$(sha256sum "$1" | awk '{print $1}')"
    tmp="/tmp/.stage-$$-${3##*/}"
    # shellcheck disable=SC2029,SC2086
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$1" "${user}@${2}:${tmp}" \
        || die "$2: cannot stage $1"
    remote "$2" "install -D -m 444 '${tmp}' '${3}'; rc=\$?; rm -f '${tmp}'; exit \$rc" \
        || die "$2: cannot install $3"
    got="$(remote "$2" "sha256sum '${3}' | awk '{print \$1}'" 2>/dev/null || true)"
    [ "$got" = "$want" ] \
        || die "$2: ${3} checksum mismatch after staging (${got:-missing} != ${want}) — all nodes must share the identical genesis input"
    log "$2: staged ${1##*/} -> $3 (mode 444, sha256 ${want:0:16}…)"
}

cmd_deploy_key() { # $1=node-index $2=local keystore $3=local password file
    local idx="${1:-}" kf="${2:-}" kpf="${3:-}" host cname
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "key requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
    [ -n "$kf" ] && [ -f "$kf" ] || die "keystore file not found: ${kf:-<empty>}"
    [ -n "$kpf" ] && [ -f "$kpf" ] || die "password file not found: ${kpf:-<empty>}"
    host="${HOSTS[$idx]}"
    cname="${CNAMES[$idx]}"
    stage_keyfile "$kf" "$host" "/data/${cname}-keystore.json"
    stage_keyfile "$kpf" "$host" "/data/${cname}-keystore.pass"
    log "${host} (${ADVS[$idx]}): staged validator key for ${cname}; no container started"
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
    # Single-node path takes the same gates as `up`: the key is validated
    # inside start_one before the old container is replaced, and the node must
    # establish finality before it is considered a good rolling-upgrade step.
    require_apikey_gate
    start_one "$idx"
    wait_api "${HOSTS[$idx]}" "${ADVS[$idx]}" "${APORTS[$idx]}" "${CNAMES[$idx]}"
    verify_finality "$idx"
}

# Run the reset init-setup on an existing chain: peg the EXISTING L0 BIG into
# chainId ordermatch for the configured beneficiaries and wait for the mint.
cmd_init_setup() {
    init_setup_preflight
    if ! init_setup_ready; then
        log "init-setup: no active ORDER validator yet — the peg-in mint cannot confirm."
        log "            Stake first: add-validator.sh register --chain order --url https://${ADVS[0]} --validator <file> --api-key <SERVER_APIKEY>"
        return 1
    fi
    init_setup_pegin
}

usage() { awk 'NR>=2 && /^set -euo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; }

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    reset) shift; cmd_reset "$@" ;;
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "$@" ;;
    down) shift; cmd_down "$@" ;;
    resync) shift; cmd_resync "$@" ;;
    init-setup) shift; cmd_init_setup "$@" ;;
    big-snapshot) shift; cmd_big_snapshot "$@" ;;
    big-report) shift; cmd_big_report "$@" ;;
    up-one) shift; cmd_up_one "$@" ;;
    key) shift; cmd_deploy_key "$@" ;;
    nodes) shift; cmd_nodes "$@" ;;
    *) usage; exit 1 ;;
esac
