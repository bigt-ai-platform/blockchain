#!/usr/bin/env bash
# prod.sh — deploy the Layer-0 (layer0-server) network, streamed over the
# 3-broker prod Kafka mirror and exposed through the system Caddy.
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
# The container runs `--network host` like the nodes (a loopback `-p` publish
# gets a docker-proxy that busy-loops on the host) with
# `-c port=<DB_PORT> -c listen_addresses=localhost`, so it stays loopback-only,
# and `PGPORT=<DB_PORT>` so the scripts' bare `docker exec … psql` still finds
# the socket.
#
# Genesis: a fresh database mints the code-default genesis output (the total
# supply to the 2-of-3 ceremony multisig, MainNetParams.genesisPub) when
# GENESIS_CSV is empty (the default). Set GENESIS_CSV to a distribution CSV
# (staged byte-identical on every host) for prodsim-style per-address minting
# instead. After a key-mode reset, fund wallets with
# helper/prod/genesis-payout.sh (see l0-reset.md §6).
#
# Usage:
#   prod.sh up        rolling upgrade: ensure postgres, pull everywhere,
#                     restart one L0 node at a time (index 0 last), wire
#                     Caddy HTTPS, verify each https://<adv> per node
#   prod.sh status    per-host container + API + HTTPS state
#   prod.sh logs [N]  tail node logs (default 50 lines)
#   prod.sh down      stop + remove L0 containers (postgres/data kept)
#   prod.sh reset --yes  FRESH GENESIS (coordinated L0+L1 cut; requires
#                     L0_RESET_WITH_L1=true): capture and validate each live
#                     node's full config (API key, vault/per-chain custody
#                     keys, validator key/keystore, notifier, DB password)
#                     BEFORE cmd_down, refuse a missing vault/API/validator
#                     config, drop every L0 database, purge the L0 Kafka topics
#                     (resets consumer offsets), refuse a stale staged genesis
#                     CSV, prove the incoming image's genesis hash differs from
#                     the live chain, then redeploy the same pinned image.
#                     Requires GENESIS_VALIDATORS and a bridge vault
#                     configuration.
#   prod.sh up-one IDX  restart ONE node (ensure pg/db, pull image, verify
#                     API; secrets unset locally are reused from the live
#                     container) — rolling-upgrade step used by upgrade.sh
#   prod.sh key IDX KEYFILE PASSFILE  stage ONE node's validator keystore and
#                     password file without starting the node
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
#     (REQUIRED: pin an explicit immutable version, e.g. IMAGE_TAG=0.6.20 —
#     never `latest`; run latest_image_tag to discover the newest numeric tag),
#   UPGRADE_ORDER (CSV host indices, default reverse order so index 0
#     restarts LAST; e.g. "2,1,0" or "0" for a single node),
#   CONTAINER (default l0-server — a host may repeat in L0_HOSTS to run N
#     co-located L0 nodes; give each a distinct name via L0_CONTAINERS),
#   L0_CONTAINERS (optional CSV parallel to L0_HOSTS naming the docker
#     container per node; default l0-server for the first node on a host,
#     l0-server-<n> for later nodes on the same host),
#   L0_API_PORTS (default "8082,8082,8083"), SERVER_NET (default Mainnet),
#   SERVER_CHAIN (default L0), STORE_DOMAIN (default core),
#   L0_JAVA_OPTS (default -Xmx3g ...),
#   DB_PORT (default 5441 — loopback on every host), DB_NAME (default layer0),
#   L0_DB_PORTS / L0_DB_NAMES (optional CSVs parallel to L0_HOSTS — needed
#     when a host runs >1 node on ONE postgres: distinct databases, e.g.
#     "layer0,layer0,layer0eu3"), DB_USERNAME DB_PASSWORD (default root/
#     test1234 — WARN-only on Mainnet (postgres is loopback-bound, see
#     ensure_pg); passed to the app as a container env var, never a CLI arg),
#   PG_CONTAINERS (optional per-node pinning like "l0eu-pg,l0eu-pg"),
#   KAFKA_BOOTSTRAP (default the 3 prod mirrors), RUN_KAFKA (default true —
#     false disables the Kafka producer + streams on this chain and skips the
#     reset purge; a reset then also needs ALLOW_KAFKA_PURGE_SKIP=true),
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
#     floor passed to every node; empty disables the check. Never carried
#     across a reset: prod.sh reset refuses an exported value so a fresh
#     genesis cannot inherit the old chain's pin),
#   BRIDGE_VAULT_PUBKEYS (optional CSV of M-of-N vault pubkeys; enables the
#     bridge; BRIDGE_VAULT_M defaults to 2), BRIDGE_VAULT_OPERATOR_PRIKEYS
#     (optional CSV parallel to L0_HOSTS with ONE vault signing key per node;
#     preferred for C4 custody), BRIDGE_VAULT_OPERATOR_URLS (optional CSV of L0
#     API bases used to collect C4 operator partial signatures), and legacy
#     BRIDGE_VAULT_PRIKEYS (all signing keys on one node: dev/legacy only; the
#     C4 startup guard refuses >= M matching keys in production). The legacy
#     BRIDGE_VAULT_PUBKEY / BRIDGE_VAULT_PRIKEY single-key form is still
#     accepted for old/test chains,
#   BRIDGE_VAULTS_<CHAIN>_VAULTPUBKEYHEX / _VAULTPRIKEYHEX /
#     _VAULTPUBKEYHEXLIST / _VAULTPRIKEYHEXLIST / _VAULTM / _VAULTOPERATORURLS
#     (optional per-destination-chain vault custody, e.g. ORDERMATCH and
#     SOCIAL on one L0 mesh; each entry overrides the global vault settings for
#     that chain and absent entries inherit them. Values are preserved from the
#     live container on a restart when not supplied),
#   BRIDGE_VAULTS_<CHAIN>_OPERATOR_PRIKEYS (optional CSV parallel to L0_HOSTS
#     with ONE per-chain operator signing key per node; forwarded as that
#     chain's VAULTPRIKEYHEXLIST so one L0 mesh can hold distinct M-of-N
#     custody keys for several destination chains),
#   BRIDGE_BOOTSTRAP_STATES (light-client mode; on L0 one entry per source L1
#     chain "chainId=0:<genesisHash>:<validatorSetHex>" separated by ';',
#     sourced from each chain's getBridgeBootstrapState and identical on every
#     node; forwarded to every L0 container when set and inherited from the
#     live container/peer on a restart when not exported; `reset` refuses a
#     stale exported value and starts empty),
#   L0_RESET_WITH_L1 (default false; `reset` refuses a standalone L0 re-cut
#     while the light-client bridge is enabled because every L1 chain stores
#     L0's bootstrap in its branch snapshots. Reset L0 together with every L1
#     chain, update BRIDGE_BOOTSTRAP_STATES on every node, and set
#     L0_RESET_WITH_L1=true to confirm the coordinated cut),
#   NOTIFY_ENABLED (default false — run the payment notifier inside the L0
#     server instead of a separate notifier process; requires NOTIFY_HMAC_KEY),
#   NOTIFY_HMAC_KEY / NOTIFY_HMAC_KEY_FILE  shared HMAC master key (>= 32 chars)
#   NOTIFY_REQUIRE_SIGNATURE (default false — unsigned callbacks; the receiver
#     verifies the payment itself. true requires NOTIFY_HMAC_KEY and signs),
#     for every L0 node; subscriptions live in the shared DB,
#   NOTIFY_CHAIN (default L0 — payload label),
#   NOTIFY_NODES (CSV of node indices/advertised labels that run the
#     embedded notifier; default 0 — subscriptions are local DB rows,
#     not chain state, so keep one notifier per chain DB)
#   NOTIFY_ALLOW_HTTP / NOTIFY_ALLOW_PRIVATE (default false; development only),
#   GENESIS_CSV (default empty = code-default genesis to the ceremony 2-of-3
#     multisig; set to a CSV path for prodsim-style per-address minting, then
#     fund via helper/prod/genesis-payout.sh — see l0-reset.md §6),
#   L0_SEEDS (optional "ip:port,ip:port" requester list; default derived from
#     L0_HOSTS by excluding each node's self), SERVER_APIKEY, JAVA_OPTS.
#   Launch gates (fail-closed on Mainnet unless noted; each accepts an explicit
#   opt-out for test/emergency use): IMAGE_TAG (required, no default),
#   ALLOW_NO_VALIDATOR, ALLOW_NO_APIKEY, ALLOW_PLAIN_HTTP,
#   ALLOW_SINGLE_HOST_QUORUM, GENESIS_EXPECTED_SHA256
#   (optional pinned genesis checksum). DB_PASSWORD default is WARN-only
#   (loopback postgres, not remotely exploitable).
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
PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${PROD_DIR}/../.." && pwd)"

# Default node set is the ACTUAL deployed mesh (5 nodes):
#   eu1, eu4 on s1001   eu2, eu3, eu5 on s2001
# Databases auto-derive to the running layout (layer0 / layer0euN); containers
# and gossip+peer ports are pinned because the positional auto-derivation only
# matches co-located nodes that are listed contiguously (eu4/eu5 are not).
# Override L0_HOSTS/L0_ADVERTISED/L0_API_PORTS for a different N-node mesh.
L0_HOSTS="${L0_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai,s2001.bigt.ai}"
L0_ADVERTISED="${L0_ADVERTISED:-eu1.bigtangle.org,eu2.bigtangle.org,eu3.bigtangle.org,eu4.bigtangle.org,eu5.bigtangle.org}"
L0_IMAGE="${L0_IMAGE:-ghcr.io/bigt-ai-platform/layer0-server}"
# L0 consensus fixes are unconditional: the activation-epoch/height gates were
# removed when L0/ORDER were re-cut from genesis (plan/fresh-reset-l0-order.md).
# Nothing in this section is forwarded to the container.
# Genesis bootstrap validators (2026-11-30 review finding 1). A seedless fresh
# chain has no elected proposer for the first beacon, and the first beacon is
# what confirms the first STAKE blocks. Format is a comma-separated
# <pubkeyHex>:<amountRaw> list, identical on every node. EMPTY = disabled, so a
# running chain that does not configure it is unchanged. The reset deploy must
# set it (see plan/fresh-reset-l0-order.md §3) before the first start.
# Chain-neutral since the 2026-12-02 re-cut: every PoS chain (L0, ORDER,
# SOCIAL) needs the list, and it is part of the genesis hash. The old
# L0_GENESIS_VALIDATORS name is still accepted as an alias.
GENESIS_VALIDATORS="${GENESIS_VALIDATORS:-${L0_GENESIS_VALIDATORS:-}}"
BRIDGE_BOOTSTRAP_STATES="${BRIDGE_BOOTSTRAP_STATES:-}"
CONTAINER="${CONTAINER:-l0-server}"
L0_CONTAINERS="${L0_CONTAINERS:-l0-server,l0-server,l0-server-1,l0-server-1,l0-server-2}"
# Per-host kafka consumer group suffix (optional CSV parallel to L0_HOSTS).
# Defaults to the first DNS label of the matching L0_ADVERTISED entry.
L0_CONSUMERIDSUFFIX="${L0_CONSUMERIDSUFFIX:-}"
# Per-node L0 API listener ports. 8082 on both hosts; co-located nodes use
# 8083 (eu4 on s1001, eu3 on s2001) and 8084 (eu5 on s2001). s1001 keeps 8081
# for reg-europa; 30308 on s1001 is taken by the legacy bigtangle 0.3.5.
L0_API_PORTS="${L0_API_PORTS:-8082,8082,8083,8083,8084}"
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
DB_PASSWORD_EXPLICIT=false
if [ -n "${DB_PASSWORD:-}" ]; then DB_PASSWORD_EXPLICIT=true; fi
DB_PASSWORD="${DB_PASSWORD:-test1234}"
PG_CONTAINERS="${PG_CONTAINERS:-${L0_PG_CONTAINERS:-}}"
PG_IMAGE="${PG_IMAGE:-postgres:16}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092}"
RUN_KAFKA="${RUN_KAFKA:-true}"
# Bitcoin-style P2P transport (opt-in). P2P_PORT is the single inter-node port;
# seeds default to the other chain hosts on that port. Kafka stays optional.
P2P_ENABLED="${P2P_ENABLED:-${L0_P2P_ENABLED:-false}}"
P2P_PORT="${P2P_PORT:-${L0_P2P_PORT:-0}}"
P2P_SEEDS="${P2P_SEEDS:-}"
P2P_MAX_PEERS="${P2P_MAX_PEERS:-64}"
L0_PEER_UDP="${L0_PEER_UDP:-30317}"
L0_PEER_TCP="${L0_PEER_TCP:-30318}"
L0_GOSSIP="${L0_GOSSIP:-9195}"
L0_PEER_UDP_PORTS="${L0_PEER_UDP_PORTS:-30317,30317,30417,30417,30617}"
L0_PEER_TCP_PORTS="${L0_PEER_TCP_PORTS:-30318,30318,30418,30418,30618}"
L0_GOSSIP_PORTS="${L0_GOSSIP_PORTS:-9195,9195,9196,9196,9197}"
POS_DUTY="${POS_DUTY:-true}"
# Optional weak-subjectivity checkpoint ("epoch:hex-blockhash") pinned on every
# node at startup. Empty disables the check.
POS_WEAKSUBJECTIVITYCHECKPOINT="${POS_WEAKSUBJECTIVITYCHECKPOINT:-}"
CADDY_SITES_DIR="${CADDY_SITES_DIR:-/etc/caddy/Caddyfile.d}"
# Bridge/vault (L0 side). Production Layer0Params publishes a per-chain
# 2-of-3 P2SH vault script, so configure the exact chain signer subset with
# BRIDGE_VAULT_PUBKEYS (CSV), BRIDGE_VAULT_M (threshold; default 2) and
# BRIDGE_VAULT_PRIKEYS (CSV of signing keys) to validate locks and sign
# releases. The legacy single-key BRIDGE_VAULT_PUBKEY / BRIDGE_VAULT_PRIKEY
# remain for test/old chains. Empty = bridge off.
BRIDGE_VAULT_PUBKEY="${BRIDGE_VAULT_PUBKEY:-}"
BRIDGE_VAULT_PRIKEY="${BRIDGE_VAULT_PRIKEY:-}"
BRIDGE_VAULT_PUBKEYS="${BRIDGE_VAULT_PUBKEYS:-}"
BRIDGE_VAULT_PRIKEYS="${BRIDGE_VAULT_PRIKEYS:-}"
BRIDGE_VAULT_M="${BRIDGE_VAULT_M:-}"
BRIDGE_VAULT_OPERATOR_PRIKEYS="${BRIDGE_VAULT_OPERATOR_PRIKEYS:-}"
BRIDGE_VAULT_OPERATOR_URLS="${BRIDGE_VAULT_OPERATOR_URLS:-}"
# Per-node configuration captured from the live container before reset/down
# (start_one can no longer inherit it once cmd_down has removed the containers).
CAPTURED_PER_CHAIN_ENV=()
CAPTURED_VAULTPRIKEYS=()
CAPTURED_VAULTPRIKEY=()
# ── embedded payment notifier ────────────────────────────────────────────
# Runs inside the L0 server (no separate notifier process). It reads this
# node's chain DB and serves /notify/* on the API port. Every node must use
# the same HMAC master key: subscriptions live in the shared DB, and any node
# may deliver them. NOTIFY_ENABLED defaults off; when enabled the key is
# required (>= 32 chars) and is inherited from the live container on restarts.
NOTIFY_ENABLED="${NOTIFY_ENABLED:-}"
NOTIFY_CHAIN="${NOTIFY_CHAIN:-L0}"
NOTIFY_NODES="${NOTIFY_NODES:-0}"
NOTIFY_REQUIRE_SIGNATURE="${NOTIFY_REQUIRE_SIGNATURE:-false}"
NOTIFY_HMAC_KEY="${NOTIFY_HMAC_KEY:-}"
NOTIFY_HMAC_KEY_FILE="${NOTIFY_HMAC_KEY_FILE:-}"
NOTIFY_ALLOW_HTTP="${NOTIFY_ALLOW_HTTP:-false}"
NOTIFY_ALLOW_PRIVATE="${NOTIFY_ALLOW_PRIVATE:-false}"
# Genesis distribution CSV (columns: address,pubkey,value). Default empty: a
# fresh DB mints the code-default genesis (total supply to the ceremony 2-of-3
# multisig, MainNetParams.genesisPub); wallets are funded afterwards with
# helper/prod/genesis-payout.sh (see l0-reset.md §6). Set to a CSV path for
# prodsim-style per-address minting instead (see UtilGeneseBlock.createGenesis
# / helper/prod/genesis.sh) — the file must then be byte-identical on every
# node so all derive the same genesis hash. Staged per host at L0_GENESIS_REMOTE.
GENESIS_CSV="${GENESIS_CSV:-}"
L0_GENESIS_REMOTE="${L0_GENESIS_REMOTE:-/data/l0-genesis.csv}"
L0_JAVA_OPTS="${L0_JAVA_OPTS:--Xmx3g --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED -Xlog:gc:stdout:time,uptime,level,tags}"
# Fresh-chain duty migration: `reset` starts every node with the explicit
# floor-0 migration flags once (a genesis seed cannot sign its first vote
# without them and the chain never finalizes). Leave unset on an established
# chain; remove it once each seed holds its first guard row.
L0_DUTY_MIGRATE_ARGS="${L0_DUTY_MIGRATE_ARGS:-}"
# Public/validator-run block defaults are conservative (250 tx / 2 MiB). A
# larger mesh can override per rollout to trade block size for throughput.
L0_BATCH_TX_PER_BLOCK="${L0_BATCH_TX_PER_BLOCK:-250}"
L0_BATCH_MAX_BLOCK_BYTES="${L0_BATCH_MAX_BLOCK_BYTES:-2097152}"
L0_BATCH_MIN_TX="${L0_BATCH_MIN_TX:-250}"
# C3 guard (2026-12-26 review): the light-client bridge is enabled from
# genesis, and L1 chains persist L0's bootstrap state in their branch
# snapshots. Re-cutting L0 alone leaves the old bootstrap in place (every new
# L0 proof is rejected) or forces a changed bootstrap that creates conflicting
# epoch-0 states. `reset` therefore requires an explicit coordinated-cut
# acknowledgement. Set true ONLY when every L1 chain is re-cut in the same
# window and every node gets the new BRIDGE_BOOTSTRAP_STATES.
L0_RESET_WITH_L1="${L0_RESET_WITH_L1:-false}"
# wait_api readiness poll budget (iterations × 3 s). Kafka Streams rebalance
# after a node restart can exceed the old hard-coded 120 s, which aborted the
# health gate on a node that was actually serving (DB already OK). 200 × 3 s.
READINESS_WAIT_ITER="${READINESS_WAIT_ITER:-200}"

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
# IMAGE_TAG must be pinned explicitly for any mutating deploy (up/upgrade):
# an auto-resolved "latest numeric" tag (or the stale 0.6.3 fallback) can
# silently downgrade production. Discover with latest_image_tag, then export
# IMAGE_TAG=<tag> (or <tag>@sha256:<digest>). Read-only commands
# (status/logs/down) do not require it.
IMAGE_TAG="${IMAGE_TAG:-}"
require_image_tag() {
    if [ -n "$IMAGE_TAG" ]; then return 0; fi
    local _hint=""
    if command -v gh >/dev/null 2>&1; then
        _hint="$(latest_image_tag || true)"
        [ -n "$_hint" ] && _hint=" (newest numeric tag seen: ${_hint})"
    fi
    die "IMAGE_TAG is unset — refusing to deploy an unpinned image${_hint}. Set IMAGE_TAG=<version> explicitly, e.g. IMAGE_TAG=0.6.20 $0 up"
}
# True once this invocation has already passed a reset preflight; cmd_up then
# skips the duplicate check/pull after the old containers are gone.
L0_IMAGE_PULLED=false
L0_QUORUM_CHECKED=false
L0_GENESIS_CHECKED=false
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
# Optional per-host C4 operator vault keys (CSV, same order as L0_HOSTS):
# each node holds one operator key; never export the full threshold list to a
# production node (BridgeService.validateColocatedVaultKeys refuses startup).
VAULT_OPERATOR_PRIKEYS=()
if [ -n "$BRIDGE_VAULT_OPERATOR_PRIKEYS" ]; then
    IFS=',' read -ra VAULT_OPERATOR_PRIKEYS <<< "$BRIDGE_VAULT_OPERATOR_PRIKEYS"
    [ "${#VAULT_OPERATOR_PRIKEYS[@]}" -eq "${#HOSTS[@]}" ] || die "BRIDGE_VAULT_OPERATOR_PRIKEYS (${#VAULT_OPERATOR_PRIKEYS[@]}) must match L0_HOSTS (${#HOSTS[@]})"
fi
# Optional per-host, per-chain C4 operator vault keys (CSV parallel to
# L0_HOSTS for each BRIDGE_VAULTS_<CHAIN>_OPERATOR_PRIKEYS).
BRIDGE_VAULT_CHAIN_OPERATOR_CHAINS=()
if command -v compgen >/dev/null 2>&1; then
    while IFS= read -r _chain_key_var; do
        [ -n "$_chain_key_var" ] || continue
        _chain_name="${_chain_key_var#BRIDGE_VAULTS_}"
        _chain_name="${_chain_name%_OPERATOR_PRIKEYS}"
        IFS=',' read -ra _chain_keys <<< "${!_chain_key_var}"
        [ "${#_chain_keys[@]}" -eq "${#HOSTS[@]}" ] || die "$_chain_key_var (${#_chain_keys[@]}) must match L0_HOSTS (${#HOSTS[@]})"
        BRIDGE_VAULT_CHAIN_OPERATOR_CHAINS+=("$_chain_name")
    done < <(compgen -e | grep -E '^BRIDGE_VAULTS_[A-Za-z0-9]+_OPERATOR_PRIKEYS$' | sort)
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
        if remote "$host" "docker inspect -f '{{.HostConfig.NetworkMode}}' ${pgc}" 2>/dev/null | grep -qx host; then
            log "${host}: postgres ${pgc} already running"
            return 0
        fi
        # legacy `-p 127.0.0.1:...:5432` publish: its docker-proxy busy-loops on
        # the host. Recreate with host networking (data is the bind mount).
        log "${host}: postgres ${pgc} is bridge-published — recreating on host network"
        remote "$host" "docker stop -t 60 ${pgc} >/dev/null 2>&1; docker rm ${pgc} >/dev/null 2>&1 || true"
    fi
    log "${host}: creating postgres ${pgc} on 127.0.0.1:${dbp} (host network)"
    # PGPORT so bare `docker exec ${pgc} psql …` (no -h/-p) opens the unix
    # socket of ${dbp}, not 5432; the `-c` server flags must follow the image.
    remote "$host" "mkdir -p /data/${pgc} && docker run -d --name ${pgc} --network host --restart unless-stopped" \
        "-e POSTGRES_USER='${DB_USERNAME}' -e POSTGRES_PASSWORD='${DB_PASSWORD}' -e POSTGRES_DB='postgres'" \
        "-e PGPORT='${dbp}' -v /data/${pgc}:/var/lib/postgresql/data ${PG_IMAGE} -c port=${dbp} -c listen_addresses=localhost >/dev/null" \
        || die "${host}: cannot start postgres ${pgc}"
    for _ in $(seq 1 20); do
        remote "$host" "docker exec ${pgc} pg_isready -U '${DB_USERNAME}' -h 127.0.0.1 -p ${dbp} >/dev/null 2>&1" && { log "${host}: postgres ${pgc} ready"; return 0; }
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
        if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_PLAIN_HTTP:-false}" != "true" ]; then
            die "${host}: no active system Caddy — refusing to leave ${adv} on plain http://:${port} on Mainnet. Enable Caddy (TLS) or set ALLOW_PLAIN_HTTP=true to explicitly accept cleartext API"
        fi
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
# A set-but-missing GENESIS_CSV is fatal: falling back to code-default genesis
# while peers mint per-address would fork the chain at genesis.
ensure_genesis() { # $1=host
    local host="$1"
    if [ -z "${GENESIS_CSV:-}" ]; then
        log "${host}: genesis distribution disabled (GENESIS_CSV empty)"
        return 1
    fi
    if [ ! -f "$GENESIS_CSV" ]; then
        die "${host}: GENESIS_CSV is set but file not found: ${GENESIS_CSV} — refusing to start with code-default genesis (peers would derive a different genesis hash). Unset GENESIS_CSV for ceremony genesis, or fix the path"
    fi
    local local_sum
    local_sum="$(sha256sum "$GENESIS_CSV" | awk '{print $1}')"
    if [ -n "${GENESIS_EXPECTED_SHA256:-}" ] && [ "$local_sum" != "$GENESIS_EXPECTED_SHA256" ]; then
        die "local genesis CSV sha256=${local_sum} != GENESIS_EXPECTED_SHA256=${GENESIS_EXPECTED_SHA256} — refusing to stage a divergent genesis"
    fi
    # shellcheck disable=SC2029
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$GENESIS_CSV" "${SSH_USER}@${host}:${L0_GENESIS_REMOTE}" \
        || die "${host}: cannot stage genesis CSV"
    remote "$host" "chmod 644 ${L0_GENESIS_REMOTE}"
    local remote_sum
    remote_sum="$(remote "$host" "sha256sum ${L0_GENESIS_REMOTE} | awk '{print \$1}'" 2>/dev/null || true)"
    if [ "$remote_sum" != "$local_sum" ]; then
        die "${host}: staged genesis checksum mismatch (local=${local_sum} remote=${remote_sum:-unreadable}) — hosts would derive different genesis hashes"
    fi
    log "${host}: staged ${GENESIS_CSV##*/} -> ${L0_GENESIS_REMOTE} (sha256=${local_sum})"
}

# Validate the local GENESIS_CSV before any remote file is touched. Reset uses
# this as its pre-down check: a missing file or checksum mismatch must abort
# while the old chain still serves, without overwriting the live mounted CSV.
validate_genesis_local() {
    if [ -z "${GENESIS_CSV:-}" ]; then
        # Even with GENESIS_CSV empty (code-default or deliberately kept stale
        # CSV), the kept files must agree across hosts. Compare read-only before
        # cmd_down; a divergent layout used to surface only in the post-down
        # stage_genesis_agreement, leaving every L0 node stopped.
        genesis_agreement_scan check
        return 0
    fi
    [ -f "$GENESIS_CSV" ] \
        || die "GENESIS_CSV is set but file not found: ${GENESIS_CSV}: refusing to start with code-default genesis (peers would derive a different genesis hash). Unset GENESIS_CSV for ceremony genesis, or fix the path"
    local local_sum
    local_sum="$(sha256sum "$GENESIS_CSV" | awk '{print $1}')"
    if [ -n "${GENESIS_EXPECTED_SHA256:-}" ] && [ "$local_sum" != "$GENESIS_EXPECTED_SHA256" ]; then
        die "local genesis CSV sha256=${local_sum} != GENESIS_EXPECTED_SHA256=${GENESIS_EXPECTED_SHA256}: refusing to stage a divergent genesis"
    fi
}

# Every host that mounts a genesis CSV must mount the SAME bytes: collect the
# staged-file checksum (or MISSING) per host and refuse a divergent layout.
# Partial presence (some hosts mount, others mint code-default) is also fatal.
# stage mode copies GENESIS_CSV first; check mode only reads (safe while live).
genesis_agreement_scan() { # $1=stage|check
    local mode="$1" i host sums=() s
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        if [ "$mode" = "stage" ] && [ -n "${GENESIS_CSV:-}" ]; then
            ensure_genesis "$host"
        fi
        s="$(remote "$host" "sha256sum ${L0_GENESIS_REMOTE} 2>/dev/null | awk '{print \$1}'" 2>/dev/null || true)"
        [ -n "$s" ] || s="MISSING"
        sums+=("$s")
        log "${host}: genesis ${L0_GENESIS_REMOTE} sha256=${s}"
    done
    local first="${sums[0]}"
    for s in "${sums[@]}"; do
        if [ "$s" != "$first" ]; then
            die "genesis CSV disagreement across hosts (${sums[*]}) — refusing deploy: nodes would derive different genesis hashes. Stage one byte-identical CSV everywhere (GENESIS_CSV) or remove ${L0_GENESIS_REMOTE} from all hosts for ceremony genesis"
        fi
    done
    if [ -n "${GENESIS_EXPECTED_SHA256:-}" ] && [ "$first" != "MISSING" ] && [ "$first" != "$GENESIS_EXPECTED_SHA256" ]; then
        die "mounted genesis sha256=${first} != GENESIS_EXPECTED_SHA256=${GENESIS_EXPECTED_SHA256} — refusing deploy"
    fi
    if [ "$first" = "MISSING" ] && [ -n "${GENESIS_EXPECTED_SHA256:-}" ]; then
        die "GENESIS_EXPECTED_SHA256 is set but no host stages ${L0_GENESIS_REMOTE} — refusing deploy with code-default genesis"
    fi
}

# Stage GENESIS_CSV on every host and verify identical bytes. Reset calls this
# only after cmd_down so a live container never sees the new file mid-run.
stage_genesis_agreement() {
    genesis_agreement_scan stage
}

check_genesis_agreement() {
    validate_genesis_local
    stage_genesis_agreement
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

# Tags are treated as immutable, so a tag already present on the host is NOT
# evidence that it is current: re-publishing a tag (or a locally built image
# with the same name) leaves the host running the old bits. Always ask the
# registry; only fall back to the cached image when the registry is unreachable
# (and say so — an unreachable registry means a possibly stale deploy).
# IMAGE_PULL=missing restores the old "pull only when the tag is absent".
ensure_image() { # $1=host
    local host="$1"
    if [ "${IMAGE_PULL:-always}" = "missing" ]; then
        remote "$host" "docker image inspect ${L0_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1 || docker pull ${L0_IMAGE}:${IMAGE_TAG} >/dev/null"
        return
    fi
    if remote "$host" "docker pull ${L0_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1"; then
        return 0
    fi
    if remote "$host" "docker image inspect ${L0_IMAGE}:${IMAGE_TAG} >/dev/null 2>&1"; then
        log "WARN ${host}: pull of ${L0_IMAGE}:${IMAGE_TAG} failed — reusing the cached image (may be stale)"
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

# Resolve the genesis-validator list for one node without changing the
# process environment. Explicit env wins, then the container's live value,
# then a peer's live value. A deliberate re-cut sets ALLOW_GENESIS_CHANGE=true
# to allow a changed list; otherwise a peer mismatch is fatal.
resolve_genesis_validators() { # $1=node-index; sets RESOLVED_GENESIS_VALIDATORS
    local idx="$1"
    local host="${HOSTS[$idx]}" cname="${CNAMES[$idx]}" adv="${ADVS[$idx]:-${HOSTS[$idx]}}"
    local gv="${GENESIS_VALIDATORS:-}" live_gv pi ph pc peer_gv
    if [ -z "$gv" ]; then
        live_gv="$(live_env_value "$host" "$cname" GENESIS_VALIDATORS)" || true
        [ -n "$live_gv" ] || live_gv="$(live_env_value "$host" "$cname" L0_GENESIS_VALIDATORS)" || true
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
            [ -n "$peer_gv" ] || peer_gv="$(live_env_value "$ph" "$pc" L0_GENESIS_VALIDATORS)" || true
            [ -n "$peer_gv" ] || continue
            if [ "$peer_gv" != "$gv" ]; then
                die "${host} (${adv}): GENESIS_VALIDATORS differs from ${pc} on ${ph} — that is a different genesis hash and would cut this node off P2P. Unset the local value to inherit the mesh's list, or set ALLOW_GENESIS_CHANGE=true for a deliberate chain reset."
            fi
        done
    fi
    if [ -z "$gv" ]; then
        log "WARN ${host} (${adv}): GENESIS_VALIDATORS is empty — a fresh L0 chain cannot author its first beacon without it"
    fi
    RESOLVED_GENESIS_VALIDATORS="$gv"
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
        die "reset: GENESIS_VALIDATORS is empty — a fresh L0 chain cannot author its first beacon without the bootstrap validator list (<pubkey>:<amountRaw>, identical on every node). Export GENESIS_VALIDATORS or keep the live containers running so reset can inherit it"
    fi
    [ -z "$conflicts" ] \
        || die "reset refused: GENESIS_VALIDATORS differs across the live mesh (${first_src} vs${conflicts}) — a re-cut must not silently normalize a divergent mesh. Export the new GENESIS_VALIDATORS explicitly (or repair the mesh) before resetting"
    GENESIS_VALIDATORS="$first"
    log "reset: inherited GENESIS_VALIDATORS from ${first_src} (all ${readable} readable live node(s) agree)"
}

start_one() { # $1=host-index
    local idx="$1"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}" port="${APORTS[$idx]}" pgc csfx
    local pk=""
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
    local p2p_args=()
    if [ "$P2P_ENABLED" = "true" ] && [ "$P2P_PORT" -gt 0 ]; then
        p2p_args=("--p2p.enabled=true" "--p2p.port=${P2P_PORT}"
            "--p2p.seeds=$(p2p_seed_list "$idx")"
            "--p2p.maxPeers=${P2P_MAX_PEERS}"
            "--p2p.addrFile=/tmp/p2p-L0.addr")
    fi

    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
    fi
    if [ "${L0_IMAGE_PULLED:-false}" != "true" ]; then
        log "${host} (${adv}): pulling ${L0_IMAGE}:${IMAGE_TAG}"
        ensure_image "$host" || die "${host}: image pull failed (no cached ${L0_IMAGE}:${IMAGE_TAG})"
    fi
    log "${host} (${adv}): starting ${cname} on 0.0.0.0:${port} (db=${dbn}@${pgc}:${dbp})"
    # NOTE: the live container is the inheritance source for everything
    # resolved below, so it is removed only just before `docker run`.
    # Secrets as container env vars, never CLI args (visible in ps).
    local kafka_args=("--server.runKafkaStream=false")
    if [ "$RUN_KAFKA" = "true" ] && [ -n "$KAFKA_BOOTSTRAP" ]; then
        kafka_args=("--server.runKafkaStream=true" "--kafka.bootstrapServers=${KAFKA_BOOTSTRAP}")
    fi
    # Validator key precedence (pass.md §5): explicit keystore file (staged
    # fresh) → live-mount reuse → explicit hex (POS_VALIDATOR_KEYS/KEY) →
    # live hex inheritance. File mode wins over hex whenever it resolves, so
    # a node can never silently come back with a different identity source.
    # Substitutions against a missing container (fresh deploy) must fall
    # through empty, never abort: every remote-inspect call carries `|| true`.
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
    # container, so a restart issued while the container is gone (crash loop,
    # failed deploy, host outage) silently dropped the validator key: the node
    # came back a plain fullnode, only 3 of 9 validators signed, and L0 stopped
    # finalizing while its chainlength kept growing. The staged file is the same
    # one an earlier start put there, so using it is a no-op when present.
    if [ -z "$keyfile" ] && remote "$host" "test -s /data/${cname}-keystore.json && test -s /data/${cname}-keystore.pass" 2>/dev/null; then
        keystore_mount="-v /data/${cname}-keystore.json:/validator-keystore.json:ro"
        keypass_mount="-v /data/${cname}-keystore.pass:/validator-keystore.pass:ro"
        keyfile=/validator-keystore.json; keypassfile=/validator-keystore.pass
        log "${host} (${adv}): using the host-local keystore /data/${cname}-keystore.json"
    fi
    if [ "${#PKEYS[@]}" -gt 0 ]; then
        pk="${PKEYS[$idx]:-}"
    fi
    if [ -z "$pk" ]; then
        pk="${POS_VALIDATOR_KEY:-}"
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
    resolve_genesis_validators "$idx"
    local gv="$RESOLVED_GENESIS_VALIDATORS"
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
    if [ -z "$validator_env" ] && [ "$POS_DUTY" = "true" ] && [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ]; then
        die "${host} (${adv}): no validator key resolved (env, keystore or live container) — refusing to restart it as a non-validator; set ALLOW_NO_VALIDATOR=true if intended"
    fi
    # Non-secret settings resolve the same way (explicit env, else live) so
    # a restart reproduces the running config instead of drifting to defaults.
    local server_apikey="${SERVER_APIKEY:-}"
    if [ -z "$server_apikey" ]; then
        server_apikey="$(live_env_value "$host" "$cname" SERVER_APIKEY)" || true
        [ -n "$server_apikey" ] && log "${host} (${adv}): inherited SERVER_APIKEY from live container"
    fi
    local vault_pub="${BRIDGE_VAULT_PUBKEY:-}" vault_pri="${BRIDGE_VAULT_PRIKEY:-}"
    local vault_pubs="${BRIDGE_VAULT_PUBKEYS:-}" vault_pris="${BRIDGE_VAULT_PRIKEYS:-}"
    local vault_m="${BRIDGE_VAULT_M:-}"
    if [ "${#VAULT_OPERATOR_PRIKEYS[@]}" -gt 0 ]; then
        vault_pris="${VAULT_OPERATOR_PRIKEYS[$idx]}"
    fi
    if [ -z "$vault_pubs" ]; then
        vault_pubs="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEXLIST)" || true
        [ -n "$vault_pubs" ] && log "${host} (${adv}): inherited bridge vault pubkey list from live container"
    fi
    if [ -z "$vault_pubs" ] && [ -z "$vault_pub" ]; then
        vault_pub="$(live_env_value "$host" "$cname" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$vault_pub" ] && log "${host} (${adv}): inherited bridge vault pubkey from live container"
    fi
    if [ -z "$vault_pris" ]; then
        vault_pris="$(live_env_value "$host" "$cname" BRIDGE_VAULTPRIKEYHEXLIST)" || true
        [ -n "$vault_pris" ] && log "${host} (${adv}): inherited bridge vault prikey list from live container"
    fi
    if [ -z "$vault_pris" ] && [ -z "$vault_pri" ]; then
        vault_pri="$(live_env_value "$host" "$cname" BRIDGE_VAULTPRIKEYHEX)" || true
        [ -n "$vault_pri" ] && log "${host} (${adv}): inherited bridge vault prikey from live container"
    fi
    if [ -z "$vault_pris" ] && [ -z "$vault_pri" ] \
        && [ "${#CAPTURED_VAULTPRIKEYS[@]}" -gt 0 ] && [ -n "${CAPTURED_VAULTPRIKEYS[$idx]:-}" ]; then
        vault_pris="${CAPTURED_VAULTPRIKEYS[$idx]}"
        log "${host} (${adv}): using captured bridge vault prikey list"
    fi
    if [ -z "$vault_pris" ] && [ -z "$vault_pri" ] \
        && [ "${#CAPTURED_VAULTPRIKEY[@]}" -gt 0 ] && [ -n "${CAPTURED_VAULTPRIKEY[$idx]:-}" ]; then
        vault_pri="${CAPTURED_VAULTPRIKEY[$idx]}"
        log "${host} (${adv}): using captured bridge vault prikey"
    fi
    if [ -n "$vault_pubs" ]; then
        if [ -z "$vault_m" ]; then
            vault_m="$(live_env_value "$host" "$cname" BRIDGE_VAULTM)" || true
        fi
        vault_m="${vault_m:-2}"
    fi
    local wsc="${POS_WEAKSUBJECTIVITYCHECKPOINT:-}"
    if [ -z "$wsc" ]; then
        wsc="$(live_env_value "$host" "$cname" POS_WEAKSUBJECTIVITYCHECKPOINT)" || true
        [ -n "$wsc" ] && log "${host} (${adv}): inherited weak-subjectivity checkpoint from live container"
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
    local bridge_env=""
    # Bootstrap specs are handshake facts, not secrets, but dropping them on a
    # restart makes the node unable to validate that source chain (or lets the
    # startup guard refuse it). Explicit env wins; otherwise reuse this
    # container's live value, then a peer's live value.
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
    local bootstrap_env=""
    if [ -n "$bootstrap_states" ]; then
        bootstrap_env="-e BRIDGE_BOOTSTRAP_STATES='${bootstrap_states}'"
    fi
    if [ -n "$vault_pubs" ]; then
        bridge_env="-e BRIDGE_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEXLIST='${vault_pubs}' -e BRIDGE_VAULTM='${vault_m}'"
        if [ -n "$vault_pris" ]; then
            bridge_env="${bridge_env} -e BRIDGE_VAULTPRIKEYHEXLIST='${vault_pris}'"
        fi
        if [ -n "$BRIDGE_VAULT_OPERATOR_URLS" ]; then
            bridge_env="${bridge_env} -e BRIDGE_VAULTOPERATORURLS='${BRIDGE_VAULT_OPERATOR_URLS}'"
        fi
        log "${host} (${adv}): bridge enabled (M-of-N vault M=${vault_m})"
    elif [ -n "$vault_pub" ]; then
        bridge_env="-e BRIDGE_ACTIVE=true -e BRIDGE_VAULTPUBKEYHEX='${vault_pub}'"
        if [ -n "$vault_pri" ]; then
            bridge_env="${bridge_env} -e BRIDGE_VAULTPRIKEYHEX='${vault_pri}'"
        fi
        log "${host} (${adv}): bridge enabled (vault pubkey ${vault_pub:0:16}…)"
    fi
    local per_chain_bridge_env
    per_chain_bridge_env="$(per_chain_vault_env_args "$host" "$idx" "$cname")"
    if [ -n "$per_chain_bridge_env" ]; then
        if [ -z "$bridge_env" ]; then
            bridge_env="-e BRIDGE_ACTIVE=true"
        fi
        bridge_env="${bridge_env} ${per_chain_bridge_env}"
        log "${host} (${adv}): per-chain bridge vault custody configuration passed"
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
        local gsum
        gsum="$(remote "$host" "sha256sum ${L0_GENESIS_REMOTE} | awk '{print \$1}'" 2>/dev/null || true)"
        if [ -n "${GENESIS_EXPECTED_SHA256:-}" ] && [ "${gsum:-}" != "$GENESIS_EXPECTED_SHA256" ]; then
            die "${host} (${adv}): mounted genesis sha256=${gsum:-unreadable} != GENESIS_EXPECTED_SHA256 — refusing to start (genesis divergence)"
        fi
        if [ -z "${GENESIS_CSV:-}" ]; then
            log "WARN ${host} (${adv}): GENESIS_CSV empty but a stale ${L0_GENESIS_REMOTE} is present (sha256=${gsum:-?}) — mounting it to avoid dropping the lifetime mount. Remove it from ALL hosts for ceremony genesis"
        else
            log "${host} (${adv}): genesis distribution mounted from ${L0_GENESIS_REMOTE} (sha256=${gsum:-?})"
        fi
    else
        if [ -n "${GENESIS_EXPECTED_SHA256:-}" ]; then
            die "${host} (${adv}): GENESIS_EXPECTED_SHA256 is set but ${L0_GENESIS_REMOTE} is absent — refusing to start with code-default genesis"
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
    notify_chain="${notify_chain:-L0}"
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
        "${validator_env}" \
        "-e CONSUMERIDSUFFIX='${csfx}'" \
        "-e SERVER_APIKEY='${server_apikey}'" \
        "-e DB_PASSWORD='${db_pass}'" \
        "-e POS_WEAKSUBJECTIVITYCHECKPOINT='${wsc}'" \
        "-e HEALTHCHECK_PORT=${port}" \
        "-e GENESIS_VALIDATORS='${gv}'" \
        "${bootstrap_env}" \
        "-e JAVA_OPTS='${L0_JAVA_OPTS}'" \
        "${bridge_env}" \
        "${notify_env}" \
        "${genesis_mount}" \
        "${keystore_mount}" \
        "${keypass_mount}" \
        "--entrypoint java ${L0_IMAGE}:${IMAGE_TAG}" \
        "${L0_JAVA_OPTS} ${L0_DUTY_MIGRATE_ARGS} -XX:+ExitOnOutOfMemoryError -Dhazelcast.socket.bind.any=false -Dbatch.txPerBlock=${L0_BATCH_TX_PER_BLOCK} -Dbatch.maxBlockBytes=${L0_BATCH_MAX_BLOCK_BYTES} -Dbatch.minTx=${L0_BATCH_MIN_TX} ${genesis_arg} -jar /app/app.jar" \
        "--server.port=${port}" "--server.address=0.0.0.0" \
        "--server.net=${SERVER_NET}" "--server.chain=${SERVER_CHAIN}" \
        "--store.domain=${STORE_DOMAIN}" \
        "--db.hostname=localhost --db.port=${dbp} --db.dbName=${dbn}" \
        "--db.username=${DB_USERNAME}" \
        "--server.createtable=true" \
        "${kafka_args[@]}" \
        "--server.requester=${requester}" \
        "--service.schedule.chainlength=true --service.schedule.blockbatch=true" \
        "--service.schedule.microbatch=true --service.schedule.initsync=true" \
        "--peer.udpPort=${gudp} --peer.tcpPort=${gtcp} --gossip.port=${ggossip}" \
        "--gossip.peers=${gossip_seeds}" \
        "--pos.dutyEnabled=${POS_DUTY}" \
        "--pos.gossipPeers=${pos_peers}" \
        "${p2p_args[@]}" \
        ">/dev/null" || die "${host}: container start failed"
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

# getChainNumber must answer with a chainLength — proves the dispatcher serves
# chain data, not just the root page / lifecycle controller.
check_chain() { # $1=host $2=port
    remote "$1" "curl -sf -m 10 -X POST http://127.0.0.1:$2/getChainNumber -H 'Content-Type: application/json' -d '{}' 2>/dev/null | grep -q 'chainLength'" 2>/dev/null
}

wait_api() { # $1=host $2=adv $3=port $4=cname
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

# A 3-validator chain needs 3 failure domains: with 2 of 3 nodes on one host
# (the default eu2+eu3 co-location) or fewer than 3 nodes, losing one host can
# stop finality. Fail closed on Mainnet unless explicitly accepted.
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

# Effective per-node secret resolution mirrors start_one (explicit env, else
# live inheritance) so the launch gates never false-positive on secretless
# rolling upgrades. $1=node-index → 0 when the node would start guarded.
node_has_validator_key() { # $1=node-index
    local idx="$1"
    local host="${HOSTS[$idx]}" cname="${CNAMES[$idx]}"
    if [ "${#KEYFILES[@]}" -gt 0 ] && [ -n "${KEYFILES[$idx]:-}" ]; then return 0; fi
    if [ -n "${POS_VALIDATOR_KEYFILE:-}" ]; then return 0; fi
    if [ "${#PKEYS[@]}" -gt 0 ] && [ -n "${PKEYS[$idx]:-}" ]; then return 0; fi
    if [ -n "${POS_VALIDATOR_KEY:-}" ]; then return 0; fi
    if [ -n "$(inherit_mount /validator-keystore.json "$host" "$cname" 2>/dev/null || true)" ]; then return 0; fi
    if [ -n "$(live_env_value "$host" "$cname" POS_VALIDATOR_KEY 2>/dev/null || true)" ]; then return 0; fi
    # Staged on the host and left there by an earlier deploy. This is the only
    # surviving source after `reset`/`resync` removed the container, and
    # start_one mounts exactly these files — without this check a reset would
    # wipe the databases and then refuse to start any node.
    if remote "$host" "test -s /data/${cname}-keystore.json && test -s /data/${cname}-keystore.pass" 2>/dev/null; then return 0; fi
    return 1
}
node_has_apikey() { # $1=node-index
    if [ -n "${SERVER_APIKEY:-}" ]; then return 0; fi
    if [ -n "$(live_env_value "${HOSTS[$1]}" "${CNAMES[$1]}" SERVER_APIKEY 2>/dev/null || true)" ]; then return 0; fi
    return 1
}

cmd_up() {
    require_image_tag
    if [ "${L0_QUORUM_CHECKED:-false}" != "true" ]; then
        check_quorum_layout
        L0_QUORUM_CHECKED=true
    fi
    if [ "$DB_PASSWORD" = "test1234" ]; then
        # Deliberately WARN-only: postgres is loopback-bound (127.0.0.1, see
        # ensure_pg), so the default is not remotely exploitable. Residual risk
        # is host-local only: the default is repo-known, --network host
        # containers share loopback, and one shared postgres holds several
        # chains. Rotate with ALTER USER + app restart when convenient.
        log "WARN: default DB_PASSWORD in use (loopback-only postgres, not remotely exploitable — rotate to a unique password when convenient)"
    fi
    if [ "${POS_DUTY}" = "true" ]; then
        for i in "${!HOSTS[@]}"; do
            if ! node_has_validator_key "$i"; then
                if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ]; then
                    die "refusing deploy: ${ADVS[$i]} has no validator key from any source (keystore file, POS_VALIDATOR_KEYS/KEY, or live inheritance) with POS_DUTY=true — it cannot propose/attest. Export the validator keys, or set ALLOW_NO_VALIDATOR=true if this deploy is intentionally non-validating"
                fi
                log "WARN: ${ADVS[$i]} has no validator key — node cannot propose/attest"
            fi
        done
    fi
    if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_NO_APIKEY:-false}" != "true" ]; then
        for i in "${!HOSTS[@]}"; do
            if ! node_has_apikey "$i"; then
                die "refusing deploy: ${ADVS[$i]} has no API key from env or live inheritance on Mainnet — stakeDeposit/activateValidator/processWithdrawal/setValidatorKey would be reachable without an API key. Set SERVER_APIKEY (or ALLOW_NO_APIKEY=true to explicitly accept the risk)"
            fi
        done
    fi
    for i in "${!HOSTS[@]}"; do
        ensure_pg "$i"
    done
    for i in "${!HOSTS[@]}"; do
        ensure_db "$i"
    done
    if [ "${L0_IMAGE_PULLED:-false}" != "true" ]; then
        pull_all
        L0_IMAGE_PULLED=true
    fi
    if [ "${L0_GENESIS_CHECKED:-false}" != "true" ]; then
        check_genesis_agreement
        L0_GENESIS_CHECKED=true
    fi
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
    local rc=0 i host adv port cname st api https ready chain restarts
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}" adv="${ADVS[$i]}" port="${APORTS[$i]}" cname="${CNAMES[$i]}"
        st="$(remote "$host" "docker inspect -f '{{.State.Status}}' ${cname} 2>/dev/null" || echo missing)"
        restarts="$(remote "$host" "docker inspect -f '{{.RestartCount}}' ${cname} 2>/dev/null" || echo ?)"
        api="down"
        remote "$host" "curl -sf -m 5 http://127.0.0.1:${port}/ >/dev/null 2>&1" && api="up"
        ready="down"
        check_readiness "$host" "$port" && ready="OK"
        chain="down"
        check_chain "$host" "$port" && chain="up"
        https="-"
        curl -fsS -m 5 "https://${adv}/" >/dev/null 2>&1 && https="up"
        printf '  %-16s %-26s api:%-5s container=%-9s restarts=%-4s readiness=%-4s chain=%-4s https=%s\n' "$host" "$adv" "127.0.0.1:$port" "$st" "$restarts" "$ready" "$chain" "$https"
        if [ "$st" != "running" ] || [ "$api" != "up" ] || [ "$ready" != "OK" ] || [ "$chain" != "up" ]; then
            rc=1
        fi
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
    # Sweep the whole name family ("${CONTAINER}", "${CONTAINER}-<n>") on each
    # distinct host: auto-derived names can drift between deploys, and a missed
    # stale container keeps running old code against the shared DB/Kafka.
    # Explicit CNAMES removal above already covers custom ORDER_CONTAINERS-style
    # names; the family sweep catches drifted auto-derived ones.
    local uhost seen_hosts=""
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        case " $seen_hosts " in
            *" $host "*) continue ;;
        esac
        seen_hosts="${seen_hosts} ${host}"
        uhost="$host"
        remote "$uhost" "docker ps -aq --filter name=^/${CONTAINER}\$ --filter name=^/${CONTAINER}-[0-9]+\$ | xargs -r docker rm -f >/dev/null 2>&1 || true"
    done
}

# One live-container value (deploy/upgrade separation: anything the operator
# left unset is reused from the running container, so restarts never need
# secrets on the workstation). $1=host $2=container $3=env-name → value/empty.
# Best-effort by design (always returns 0): an absent container simply yields
# empty, and under `set -euo pipefail` a non-zero return here would otherwise
# kill the script silently inside $(...) on fresh deploys. Genuinely dead
# hosts still fail fast at pull/ensure steps, and the cmd_up preflight gates
# (node_has_*) refuse to start unguarded nodes.
live_env_value() {
    local env="" rc=255 try
    # ssh exit 255 = dropped connection (flaky HK hosts); must not read as "var unset".
    for try in 1 2 3 4 5; do
        env="$(remote "$1" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $2 2>/dev/null")" && rc=0 || rc=$?
        [ "$rc" -ne 255 ] && break
        sleep 3
    done
    [ "$rc" -eq 255 ] && echo "[prod] WARN $1: ssh failed reading live $3 after retries" >&2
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

# Retain everything start_one would otherwise inherit from a LIVE container.
# reset removes every container first, so anything not captured here is lost:
# the node would restart without its API key, DB password, bridge vault keys,
# notifier or validator identity. The weak-subjectivity checkpoint is
# deliberately NOT captured: a fresh genesis must never inherit the old
# chain's finality pin.
capture_live_node_config() { # $1=node-index
    local idx="$1"
    local host="${HOSTS[$idx]}" cname="${CNAMES[$idx]}" v h m lines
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
    if [ -z "${BRIDGE_VAULT_PRIKEYS:-}" ] && [ -z "${BRIDGE_VAULT_PRIKEY:-}" ] \
        && [ "${#VAULT_OPERATOR_PRIKEYS[@]}" -eq 0 ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTPRIKEYHEXLIST)" || true
        if [ -n "$v" ]; then
            CAPTURED_VAULTPRIKEYS[$idx]="$v"
            log "${host} (${ADVS[$idx]}): captured bridge vault prikey list"
        fi
        if [ -z "${CAPTURED_VAULTPRIKEYS[$idx]:-}" ]; then
            v="$(live_env_value "$host" "$cname" BRIDGE_VAULTPRIKEYHEX)" || true
            if [ -n "$v" ]; then
                CAPTURED_VAULTPRIKEY[$idx]="$v"
                log "${host} (${ADVS[$idx]}): captured bridge vault prikey"
            fi
        fi
    fi
    if [ -z "${BRIDGE_VAULT_OPERATOR_URLS:-}" ]; then
        v="$(live_env_value "$host" "$cname" BRIDGE_VAULTOPERATORURLS)" || true
        [ -n "$v" ] && BRIDGE_VAULT_OPERATOR_URLS="$v"
    fi
    if [ -z "${POS_WEAKSUBJECTIVITYCHECKPOINT:-}" ]; then
        v="$(live_env_value "$host" "$cname" POS_WEAKSUBJECTIVITYCHECKPOINT)" || true
        [ -n "$v" ] && log "${host} (${ADVS[$idx]}): old weak-subjectivity checkpoint is not carried into the fresh genesis"
    fi
    if [ -z "${NOTIFY_ENABLED:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_ENABLED)" || true
        [ -n "$v" ] && NOTIFY_ENABLED="$v"
    fi
    if [ -z "${NOTIFY_HMAC_KEY:-}" ]; then
        v="$(live_env_value "$host" "$cname" NOTIFY_HMAC_KEY)" || true
        [ -n "$v" ] && NOTIFY_HMAC_KEY="$v"
    fi
    lines="$(remote "$host" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $cname 2>/dev/null | grep -E '^BRIDGE_VAULTS_[A-Za-z0-9]+_(VAULTPUBKEYHEX|VAULTPRIKEYHEX|VAULTPUBKEYHEXLIST|VAULTPRIKEYHEXLIST|VAULTM|VAULTOPERATORURLS)=' || true" 2>/dev/null || true)"
    [ -n "$lines" ] && CAPTURED_PER_CHAIN_ENV[$idx]="$lines"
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

# True when any exported or captured vault configuration enables the bridge.
has_bridge_vault_config() {
    if [ -n "${BRIDGE_VAULT_PUBKEYS:-}" ] || [ -n "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        return 0
    fi
    if command -v compgen >/dev/null 2>&1 \
        && compgen -e | grep -qE '^BRIDGE_VAULTS_[A-Za-z0-9]+_(VAULTPUBKEYHEX|VAULTPUBKEYHEXLIST)$'; then
        return 0
    fi
    local i
    for i in "${!CAPTURED_PER_CHAIN_ENV[@]}"; do
        if printf '%s\n' "${CAPTURED_PER_CHAIN_ENV[$i]}" \
            | grep -qE '^BRIDGE_VAULTS_[A-Za-z0-9]+_(VAULTPUBKEYHEX|VAULTPUBKEYHEXLIST)='; then
            return 0
        fi
    done
    return 1
}

# Per-chain bridge vault custody: pass every BRIDGE_VAULTS_<CHAIN>_<FIELD>
# variable through to the container, or preserve the live container's values on
# a restart/upgrade when the operator did not supply them again. Values are
# never logged.
per_chain_vault_env_args() {
    local host=$1 idx=$2 cname=$3 v out="" live line
    if command -v compgen >/dev/null 2>&1; then
        while IFS= read -r v; do
            [ -n "$v" ] || continue
            out="${out} -e ${v}='${!v}'"
        done < <(compgen -e | grep -E '^BRIDGE_VAULTS_[A-Za-z0-9]+_(VAULTPUBKEYHEX|VAULTPRIKEYHEX|VAULTPUBKEYHEXLIST|VAULTPRIKEYHEXLIST|VAULTM|VAULTOPERATORURLS)$' | sort)
    fi
    if [ -z "$out" ]; then
        if [ "${#CAPTURED_PER_CHAIN_ENV[@]}" -gt 0 ] && [ -n "${CAPTURED_PER_CHAIN_ENV[$idx]:-}" ]; then
            while IFS= read -r line; do
                [ -n "$line" ] || continue
                v=${line%%=*}
                out="${out} -e ${v}='${line#*=}'"
            done <<< "${CAPTURED_PER_CHAIN_ENV[$idx]}"
        else
            live="$(remote "$host" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $cname 2>/dev/null | grep -E '^BRIDGE_VAULTS_[A-Za-z0-9]+_(VAULTPUBKEYHEX|VAULTPRIKEYHEX|VAULTPUBKEYHEXLIST|VAULTPRIKEYHEXLIST|VAULTM|VAULTOPERATORURLS)='" || true)"
            while IFS= read -r line; do
                [ -n "$line" ] || continue
                v=${line%%=*}
                out="${out} -e ${v}='${line#*=}'"
            done <<< "$live"
        fi
    fi
    local chain key_var keys key
    for chain in "${BRIDGE_VAULT_CHAIN_OPERATOR_CHAINS[@]}"; do
        key_var="BRIDGE_VAULTS_${chain}_OPERATOR_PRIKEYS"
        keys=()
        IFS=',' read -ra keys <<< "${!key_var}"
        key="${keys[$idx]:-}"
        if [ -n "$key" ]; then
            out="${out} -e BRIDGE_VAULTS_${chain}_VAULTPRIKEYHEXLIST='${key}'"
        fi
    done
    printf '%s' "$out"
}

# One bind-mount of the live container, re-applied when the operator did not
# stage a new file (keystore upgrades stay secretless). $1=container-dest
# $2=host $3=container → "-v src:dst:mode" or empty. Best-effort (see above).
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
        printf '%s %s %s %s %s %s\n' "$i" "${HOSTS[$i]}" "${ADVS[$i]}" "${APORTS[$i]}" "${CNAMES[$i]}" "${L0_IMAGE}"
    done
}

cmd_up_one() { # $1=node index — single-node rolling-upgrade step (no DB wipe)
    local idx="${1:-}"
    require_image_tag
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "up-one requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
    ensure_pg "$idx"
    ensure_db "$idx"
    start_one "$idx"
    wait_api "${HOSTS[$idx]}" "${ADVS[$idx]}" "${APORTS[$idx]}" "${CNAMES[$idx]}"
}

# Validate the Kafka purge helper before removing containers or dropping any
# database: a missing helper is fatal and must not surface after the old chain
# is already gone.
kafka_purge_preflight() {
    if [ "${RUN_KAFKA:-true}" != "true" ]; then
        if [ "${ALLOW_KAFKA_PURGE_SKIP:-false}" != "true" ]; then
            die "Kafka purge skipped (RUN_KAFKA=${RUN_KAFKA:-true}): refusing reset: stale pre-reset blocks would replay forever. Set ALLOW_KAFKA_PURGE_SKIP=true to explicitly accept the replay risk"
        fi
        log "WARN: Kafka purge skipped by explicit operator opt-out (RUN_KAFKA=${RUN_KAFKA:-true}, ALLOW_KAFKA_PURGE_SKIP=true): stale blocks may replay"
        return 0
    fi
    local helper="${KAFKA_PURGE_SCRIPT:-${PROD_DIR}/kafka/prod-kafka.sh}"
    [ -x "$helper" ] || die "Kafka purge helper not found: ${helper} — refusing reset (pre-reset blocks would replay)"
    KAFKA_CHAINS=L0 SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$helper" check \
        || die "Kafka broker not reachable or controller quorum unavailable via ${helper} — refusing reset: a purge after cmd_down would leave every node removed and every database dropped without a reachable broker/controller majority"
    log "Kafka broker and controller quorum healthy (checked before reset)"
    return 0
}

# Offline predictor of the genesis the incoming image will create. Override the
# command only for tests (e.g. a stub printing EXPECTED_GENESIS=...).
l0_genesis_hash_tool() { # [$1=genesis CSV override]
    local tool="${L0_GENESIS_HASH_CMD:-${PROD_DIR}/genesis-hash.sh}"
    local csv="${1:-${GENESIS_CSV:-}}"
    L0_GENESIS_CSV="$csv" GENESIS_VALIDATORS="${GENESIS_VALIDATORS:-}" "$tool" 2>/dev/null \
        | sed -n 's/^EXPECTED_GENESIS=//p' | head -n 1
}

# Normalize a genesis hash to lowercase 64-hex; returns 1 on malformed input.
normalize_genesis_hash() { # $1=hash → lowercase 64-hex
    local h
    h="$(printf '%s' "${1:-}" | tr -d '[:space:]' | tr 'A-F' 'a-f')"
    [[ "$h" =~ ^[0-9a-f]{64}$ ]] || return 1
    printf '%s' "$h"
}

# Collect the old L0 genesis hash (blocks.height=0) from every READABLE L0
# database. A retry after a partial reset may find some databases already
# dropped; every readable node must still agree, otherwise the old chain is
# diverged and the reset is refused. Sets OLD_L0_GENESIS_HASH and
# OLD_L0_GENESIS_SOURCE (empty when no database is readable).
collect_old_l0_genesis_hash() {
    local i host pgc dbn raw candidate first="" first_src="" conflicts="" readable=0
    OLD_L0_GENESIS_HASH=""
    OLD_L0_GENESIS_SOURCE=""
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        dbn="${DBNS[$i]:-${DB_NAME:-layer0}}"
        pgc="$(pg_container_of "$i" 2>/dev/null || true)"
        [ -n "$pgc" ] || continue
        raw="$(remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d '${dbn}' -tAc \"SELECT encode(hash,'hex') FROM blocks WHERE height=0\"" 2>/dev/null | tr -d '[:space:]')" || true
        [ -n "$raw" ] || continue
        if ! candidate="$(normalize_genesis_hash "$raw")"; then
            die "reset refused: unreadable old L0 genesis hash from ${dbn} on ${host} (got '${raw}')"
        fi
        readable=$((readable + 1))
        if [ -z "$first" ]; then
            first="$candidate"; first_src="${dbn}@${host}"
        elif [ "$candidate" != "$first" ]; then
            conflicts="${conflicts} ${dbn}@${host}=${candidate:0:16}…"
        fi
    done
    [ "$readable" -gt 0 ] || return 1
    if [ -n "$conflicts" ]; then
        die "reset refused: the readable L0 databases disagree on the old genesis hash (${first_src}=${first:0:16}… vs${conflicts}) — refusing to reset a diverged mesh"
    fi
    OLD_L0_GENESIS_HASH="$first"
    OLD_L0_GENESIS_SOURCE="${first_src} (${readable} readable database(s))"
    return 0
}

# Reset must create a DIFFERENT genesis. The genesis time is a constant, so
# re-running the same inputs reproduces the old hash: old blocks and old
# signed payouts would be valid again, and ORDER/SOCIAL refuse the new spec
# after L0 is already gone. Compare the predicted hash (from the incoming
# image's classes, see genesis-hash.sh) with every readable live L0 database.
# A retry after a partial reset that already dropped every database needs
# L0_PREVIOUS_GENESIS_HASH=<old hash> (validated 64-hex, must agree with any
# readable database and must differ from the prediction).
genesis_hash_preflight() {
    local old_hash="" new_hash override="${L0_PREVIOUS_GENESIS_HASH:-}" old_src=""
    local csv_for_hash="${GENESIS_CSV:-}" kept_csv=""
    if [ -n "$override" ]; then
        old_hash="$(normalize_genesis_hash "$override" || true)"
        [ -n "$old_hash" ] \
            || die "reset refused: L0_PREVIOUS_GENESIS_HASH must be a 64-character hex L0 genesis hash (got '${override}')"
        old_src="L0_PREVIOUS_GENESIS_HASH"
    fi
    local old_from_db="" db_src=""
    if collect_old_l0_genesis_hash; then
        old_from_db="$OLD_L0_GENESIS_HASH"
        db_src="$OLD_L0_GENESIS_SOURCE"
    fi
    if [ -n "$old_from_db" ] && [ -n "$old_hash" ] && [ "$old_from_db" != "$old_hash" ]; then
        die "reset refused: L0_PREVIOUS_GENESIS_HASH=${old_hash:0:16}… conflicts with the readable L0 database ${db_src}=${old_from_db:0:16}… — refusing to reset with a wrong old genesis hash"
    fi
    if [ -z "$old_hash" ]; then
        old_hash="$old_from_db"
        old_src="$db_src"
    fi
    [ -n "$old_hash" ] \
        || die "reset refused: cannot read the old L0 genesis hash from any L0 database (${HOSTS[*]}) — refusing to reset without proving the new genesis differs. On a retry after a partial reset, export L0_PREVIOUS_GENESIS_HASH=<old L0 genesis hash>"
    # A deliberately kept /data/l0-genesis.csv (ALLOW_STALE_GENESIS=true) is
    # still mounted by start_one, so the predicted hash must include its bytes.
    if [ -z "$csv_for_hash" ] && [ "${ALLOW_STALE_GENESIS:-false}" = "true" ]; then
        local i kept_host saw_kept=false
        for i in "${!HOSTS[@]}"; do
            kept_host="${HOSTS[$i]}"
            remote "$kept_host" "test -s '${L0_GENESIS_REMOTE}'" 2>/dev/null || continue
            saw_kept=true
            kept_csv="$(mktemp "${TMPDIR:-/tmp}/l0-reset-kept-genesis.XXXXXX")"
            remote "$kept_host" "cat '${L0_GENESIS_REMOTE}'" > "$kept_csv" 2>/dev/null || true
            if [ -s "$kept_csv" ]; then
                csv_for_hash="$kept_csv"
                break
            fi
            rm -f "$kept_csv"; kept_csv=""
        done
        if [ "$saw_kept" = true ] && [ -z "$kept_csv" ]; then
            die "reset refused: cannot read kept ${L0_GENESIS_REMOTE} on any host for the genesis hash check"
        fi
    fi
    new_hash="$(l0_genesis_hash_tool "$csv_for_hash" || true)"
    [ -z "$kept_csv" ] || rm -f "$kept_csv"
    if [ -n "$new_hash" ]; then
        new_hash="$(normalize_genesis_hash "$new_hash" || true)"
    fi
    [ -n "$new_hash" ] || die "reset refused: cannot predict the new L0 genesis hash (run helper/prod/genesis-hash.sh with the incoming image classes, or set L0_GENESIS_HASH_CMD for a deliberate override)"
    if [ "$old_hash" = "$new_hash" ]; then
        die "reset refused: the incoming image would create the SAME L0 genesis ${new_hash} — a reset must change the genesis hash (change genesisTag(), the validator list, vault/anchor config or GENESIS_CSV)"
    fi
    log "reset: new L0 genesis ${new_hash:0:16}… differs from old ${old_hash:0:16}… (old hash from ${old_src:-unknown})"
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

# ── reset: fresh L0 genesis (D6, 2026-12-02) ────────────────────────────
# One-way: drops every node's L0 database, purges the L0 Kafka topics (which
# also resets consumer offsets), refuses a stale staged genesis CSV, and
# redeploys the SAME pinned image. The chain state is gone afterwards; see
# l0-reset.md for the pre-flight and the post-reset verification.
cmd_reset() {
    local yes=false i host pgc dbn ans=""
    [ "${1:-}" = "--yes" ] && yes=true
    # C3 guard (2026-12-26 review): rely on no state from a kept L1 chain. An
    # L0-only reset strands every L1 chain's stored L0 bootstrap (keeping it
    # rejects all new L0 proofs; changing it puts two different epoch-0
    # checkpoints in the same branch history). Refuse before touching any
    # container, database or topic unless the coordinated cut is confirmed.
    if [ "$L0_RESET_WITH_L1" != "true" ]; then
        die "reset refused: the L0 light-client bridge is enabled from genesis. An L0-only reset strands the bootstrap state stored by every L1 chain (ORDER and SOCIAL) and forks freshly synced nodes. Reset L0 and all L1 chains together, update BRIDGE_BOOTSTRAP_STATES on every node, and set L0_RESET_WITH_L1=true to confirm the coordinated cut."
    fi
    log "reset: L0_RESET_WITH_L1=true acknowledged — ORDER and SOCIAL must be re-cut together with this L0 genesis"
    # A reset starts from an empty store. A stale L0 source-chain bootstrap
    # (for example an exported value from the old chain) would be pinned as the
    # new store's bootstrap and then refuse the real post-cut specs. Clear it
    # (refuse until the operator unsets it) before any destructive step; add
    # the fresh L1 specs after the L1 chains are re-cut.
    if [ -n "${BRIDGE_BOOTSTRAP_STATES:-}" ]; then
        die "reset refused: BRIDGE_BOOTSTRAP_STATES is still set (${BRIDGE_BOOTSTRAP_STATES}). Unset it before the coordinated L0 reset; fresh L1 bootstrap specs must be added only after every L1 chain is re-cut."
    fi
    log "reset: L0 starts with no L1 bootstrap specs; add the fresh specs after the L1 cuts"
    # A weak-subjectivity checkpoint from the old chain pins a block that does
    # not exist in the fresh genesis. CasperService installs it as justified and
    # finalized (an epoch-0 pin refuses startup entirely), so never carry it
    # across a reset and refuse an exported value up front.
    if [ -n "${POS_WEAKSUBJECTIVITYCHECKPOINT:-}" ]; then
        die "reset refused: POS_WEAKSUBJECTIVITYCHECKPOINT is set (${POS_WEAKSUBJECTIVITYCHECKPOINT}). A fresh genesis must not inherit the old chain's finality pin. Unset it before reset."
    fi
    if [ "$yes" = false ]; then
        if [ ! -t 0 ]; then
            die "reset drops every L0 database and purges the L0 Kafka topics (new genesis) — pass --yes to confirm non-interactively"
        fi
        printf 'Drop the L0 databases on %s, purge L0 topics and redeploy? [y/N] ' "${HOSTS[*]}" >&2
        read -r ans
        case "$ans" in
            y | Y | yes) ;;
            *) log "reset aborted"; return 0 ;;
        esac
    fi
    require_image_tag
    # A fresh PoS chain cannot author its first beacon without the bootstrap
    # list, and the list is part of the genesis hash. Inherit the running
    # mesh's value when the operator did not export one, then refuse to drop
    # anything without it: the app would fail at startup on every node after
    # the old chain is already gone. Every readable live node must agree.
    preflight_genesis_validators
    # A stale staged distribution is the classic reset mistake: GENESIS_CSV is
    # empty, but /data/l0-genesis.csv still holds the PREVIOUS distribution and
    # start_one mounts it. Refuse unless the operator deliberately keeps it.
    if [ "${ALLOW_STALE_GENESIS:-false}" != "true" ] && [ -z "${GENESIS_CSV:-}" ]; then
        for i in "${!HOSTS[@]}"; do
            host="${HOSTS[$i]}"
            if remote "$host" "test -s '${L0_GENESIS_REMOTE}'" >/dev/null 2>&1; then
                die "reset: ${host} still has a staged ${L0_GENESIS_REMOTE} but GENESIS_CSV is empty — that file would become the new genesis. Remove it on every host, or set ALLOW_STALE_GENESIS=true to keep it deliberately"
            fi
        done
    fi
    # Finding 1 (2026-12-26 review): capture and validate every per-node input
    # BEFORE cmd_down removes the live containers. Otherwise cmd_up refuses on
    # Mainnet for a missing API key or the fresh chain silently loses inherited
    # vault/validator settings after the databases are already gone.
    local kf kpf
    for i in "${!HOSTS[@]}"; do
        if [ "${#KEYFILES[@]}" -gt 0 ]; then kf="${KEYFILES[$i]:-}"; else kf="${POS_VALIDATOR_KEYFILE:-}"; fi
        if [ "${#KEYPASSFILES[@]}" -gt 0 ]; then kpf="${KEYPASSFILES[$i]:-}"; else kpf="${POS_VALIDATOR_KEY_PASSWORD_FILE:-}"; fi
        if [ -n "$kf" ]; then
            [ -n "$kpf" ] || die "reset refused: ${ADVS[$i]} has a validator keystore file without a password file"
            [ -f "$kf" ] || die "reset refused: validator keystore file not found: ${kf}"
            [ -f "$kpf" ] || die "reset refused: validator keystore password file not found: ${kpf}"
        fi
        capture_live_node_config "$i"
    done
    if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_NO_APIKEY:-false}" != "true" ]; then
        for i in "${!HOSTS[@]}"; do
            node_has_apikey "$i" \
                || die "reset refused: ${ADVS[$i]} has no API key from env or live container (Mainnet requires SERVER_APIKEY; set ALLOW_NO_APIKEY=true to explicitly accept the risk)"
        done
    fi
    if [ "$POS_DUTY" = "true" ]; then
        for i in "${!HOSTS[@]}"; do
            if ! node_has_validator_key "$i"; then
                if [ "$SERVER_NET" = "Mainnet" ] && [ "${ALLOW_NO_VALIDATOR:-false}" != "true" ]; then
                    die "reset refused: ${ADVS[$i]} has no resolvable validator key (keystore, POS_VALIDATOR_KEYS/KEY or live container) — it would come back as a non-validator. Staging/exporting it first, or set ALLOW_NO_VALIDATOR=true if intended."
                fi
                log "WARN reset: ${ADVS[$i]} has no validator key — node cannot propose/attest"
            fi
        done
    fi
    upgrade_order_preflight
    notify_preflight
    has_bridge_vault_config \
        || die "reset refused: no bridge vault configuration is available (BRIDGE_VAULT_PUBKEYS/BRIDGE_VAULT_M, BRIDGE_VAULT_PUBKEY or BRIDGE_VAULTS_<CHAIN>_VAULTPUBKEYHEX/LIST). Export it or keep the live containers running so reset can capture it; the L0 light-client bridge needs its vault keys after the cut."
    # Finding 1 (latest review): every fatal image, quorum, genesis and Kafka
    # preflight must complete while the old chain is still intact. cmd_up
    # repeats none of these checks when cmd_reset has already passed them.
    validate_genesis_local
    check_quorum_layout
    L0_QUORUM_CHECKED=true
    pull_all
    L0_IMAGE_PULLED=true
    kafka_purge_preflight
    reset_pg_preflight
    genesis_hash_preflight
    cmd_down
    # Stage the new genesis CSV only after the containers are stopped: the
    # running nodes bind-mount it and re-read it at runtime, so writing it
    # before the pull/Kafka checks passed could poison the old chain.
    stage_genesis_agreement
    L0_GENESIS_CHECKED=true
    for i in "${!HOSTS[@]}"; do
        host="${HOSTS[$i]}"
        dbn="${DBNS[$i]}"
        pgc="$(pg_container_of "$i")"
        [ -n "$pgc" ] || die "${host}: no postgres container found — cannot drop ${dbn}"
        log "${host}: dropping database ${dbn} in ${pgc} (shared server — DB only)"
        remote "$host" "docker exec ${pgc} psql -U '${DB_USERNAME}' -d postgres -c 'DROP DATABASE IF EXISTS ${dbn} WITH (FORCE);'" \
            || die "${host}: cannot drop database ${dbn}"
    done
    if [ "${RUN_KAFKA:-true}" = "true" ]; then
        local kafka_helper="${KAFKA_PURGE_SCRIPT:-${PROD_DIR}/kafka/prod-kafka.sh}"
        KAFKA_CHAINS=L0 SSH_OPTS="${SSH_OPTS}" SSH_USER="${SSH_USER}" "$kafka_helper" purge \
            || die "Kafka purge failed — refusing reset"
    fi
    log "databases reset and L0 topics purged; redeploying ${L0_IMAGE}:${IMAGE_TAG}"
    if [ -z "${L0_DUTY_MIGRATE_ARGS:-}" ]; then
        L0_DUTY_MIGRATE_ARGS="-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0"
    fi
    cmd_up
}

usage() { awk 'NR>=2 && /^set -euo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; }

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "$@" ;;
    down) shift; cmd_down "$@" ;;
    up-one) shift; cmd_up_one "$@" ;;
    reset) shift; cmd_reset "$@" ;;
    key) shift; cmd_deploy_key "$@" ;;
    nodes) shift; cmd_nodes "$@" ;;
    *) usage; exit 1 ;;
esac
