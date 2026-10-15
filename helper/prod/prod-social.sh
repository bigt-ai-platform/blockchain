#!/usr/bin/env bash
# prod-social.sh — deploy l1-social-server on s1001 + s2001 (bigt.ai).
#
# One container per host (--network host), each with its own SOCIAL-chain
# database on the host's local postgres. The instances sync cross-layer via
# the local L0 requester and stream via the 3 prod Kafka mirrors:
#   kafkaeu1.bigtangle.org, kafkaeu2.bigtangle.org, kafkahk1.bigtangle.org.
#
# Public API per host (DNS A records): Caddy terminates TLS on 80/443 and
# reverse-proxies to the local server bound on 127.0.0.1:SOCIAL_PORT:
#   s1001.bigt.ai  →  https://socialeu1.bigtangle.org/
#   s2001.bigt.ai  →  https://socialeu2.bigtangle.org/
# Requires the system Caddy on each host (main Caddyfile imports
# Caddyfile.d/*.caddy, reload via `systemctl reload caddy`).
#
# Usage:
#   prod-social.sh up        rolling upgrade: pull everywhere, restart one host
#                            at a time (proposer last), verify API per host
#   prod-social.sh status    container state + API health per host
#   prod-social.sh logs [N]  tail container logs (default 50 lines)
#   prod-social.sh down      stop + remove containers (databases kept)
#   prod-social.sh up-one IDX  restart ONE node (pull image, ensure DB, verify
#                           API — no DB wipe; secrets unset locally are
#                           reused from the live container) — rolling-upgrade
#                           step used by upgrade.sh
#   prod-social.sh nodes       list nodes as "idx host advertised api-port container image"
#
# Env overrides:
#   SSH_USER SSH_OPTS JUMP_HOST, SOCIAL_HOSTS (default "s1001.bigt.ai,s2001.bigt.ai"),
#   SOCIAL_ADVERTISED (default "socialeu1.bigtangle.org,socialeu2.bigtangle.org",
#     same order as SOCIAL_HOSTS),
#   SOCIAL_IMAGE (default ghcr.io/bigt-ai-platform/l1-social-server),
#   IMAGE_TAG (default latest versioned GH tag, e.g. 0.6.20 — never `latest`),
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
#     postgres container per host; default auto-detects the first postgres
#     container, which is unreliable on shared hosts),
#   L0_REQUESTER (LEGACY single-value override of the per-host requester —
#     DEPRECATED: default requester is the peer SOCIAL node, see below),
#   SOCIAL_REQUESTERS (optional CSV parallel to SOCIAL_HOSTS overriding the
#     per-host block-sync requester; default = the OTHER node's advertised
#     https URL. The L0 node must NOT be the requester: a SOCIAL pair needs a
#     same-chain sync source to converge its head after tip forks, exactly like
#     the L0 pair in helper/prod/prod.sh),
#   SOCIAL_CONSUMERIDSUFFIX (optional CSV parallel to SOCIAL_HOSTS overriding
#     the kafka consumerIdSuffix per node; default derives the first DNS label
#     of each SOCIAL_ADVERTISED entry, e.g. socialeu1 from socialeu1.bigtangle.org),
#   READINESS_TIMEOUT_MINUTES (default 3 — -Dbigtangle.readinessTimeoutMinutes),
#   KAFKA_BOOTSTRAP (default the 3 prod mirrors), SERVER_APIKEY, JAVA_OPTS.
set -euo pipefail

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"

SOCIAL_HOSTS="${SOCIAL_HOSTS:-s1001.bigt.ai,s2001.bigt.ai}"
SOCIAL_ADVERTISED="${SOCIAL_ADVERTISED:-socialeu1.bigtangle.org,socialeu2.bigtangle.org}"
SOCIAL_IMAGE="${SOCIAL_IMAGE:-ghcr.io/bigt-ai-platform/l1-social-server}"
# Pin the latest versioned GH container tag (2026-09-22: 0.6.20); override to roll forward.
IMAGE_TAG="${IMAGE_TAG:-0.6.20}"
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
DB_PASSWORD="${DB_PASSWORD:-test1234}"
# Per-host postgres pinning (same order as SOCIAL_HOSTS).
# Default matches the live inventory (prod.md §10): s1001 dedicated social-pg,
# s2001 shared l0-pg. s1001 runs 8 pg containers, so auto-detect (first
# postgres container) picks the wrong DB — override explicitly via env only
# when the inventory changes.
PG_CONTAINERS="${PG_CONTAINERS:-social-pg,l0-pg}"
# Per-host SOCIAL block-sync requester (CSV parallel to SOCIAL_HOSTS). Default
# points each node at its PEER's public URL — the SOCIAL nodes must reconcile
# against a same-chain source (exactly what keeps the L0 pair on one head in
# prod.sh). Pointing requester at the local L0 (cross-chain) left a SOCIAL pair
# with no canonical source: after any tip fork the two branches grew forever
# and finality froze. The bridge still uses BRIDGE_L0_URL/ANCHOR_L0URL, so this
# requester must NOT be L0. Override only with a same-chain SOCIAL API.
SOCIAL_REQUESTERS="${SOCIAL_REQUESTERS:-}"
L0_REQUESTER="${L0_REQUESTER:-}"  # legacy single-value override; see requester_of()
# Per-node kafka consumer group suffix (optional CSV parallel to SOCIAL_HOSTS).
# Defaults to the first DNS label of the matching SOCIAL_ADVERTISED entry.
SOCIAL_CONSUMERIDSUFFIX="${SOCIAL_CONSUMERIDSUFFIX:-}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092}"
JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xlog:gc:stdout:time,uptime,level,tags}"
# Container readiness gate (matches the live boot flag -Dbigtangle.readinessTimeoutMinutes=3).
READINESS_TIMEOUT_MINUTES="${READINESS_TIMEOUT_MINUTES:-3}"
# Validator/bridge mode (all default off). POS_VALIDATOR_KEY turns this L1 node
# into a SOCIAL validator; BRIDGE_VAULT_PUBKEY + BRIDGE_L0_URL enable the
# bridge so the node mints L0 vault peg-ins (chainId SOCIAL) to the beneficiary.
# BRIDGE_ISSUANCE_PUBKEY/BRIDGE_ISSUANCE_PRIKEY (dedicated issuance pair, R4)
# sign that wrapped mint — without them finalized peg-ins are skipped.
# POS_VALIDATOR_KEYS (optional CSV parallel to SOCIAL_HOSTS) sets a distinct
# validator seed per host, falling back to POS_VALIDATOR_KEY for all hosts.
POS_VALIDATOR_KEY="${POS_VALIDATOR_KEY:-}"
POS_VALIDATOR_KEYS="${POS_VALIDATOR_KEYS:-}"
# Single-proposer split (CSV parallel to SOCIAL_HOSTS): the FIRST entry stays
# the proposer, later entries attest but never propose. On a 2-validator chain
# two independent producers each extend their own branch once their views
# diverge and (equal stake) neither ever reaches 2/3 — finality is frozen.
# Exactly ONE producer + the rest as attest-only validators keeps one linear
# chain both attest (2/2). Default "true,false,...".
SOCIAL_PROPOSE_ENABLED="${SOCIAL_PROPOSE_ENABLED:-}"
# Rolling upgrade order (default reverse host index so the proposer at index
# 0 restarts LAST). Override, e.g. UPGRADE_ORDER="1,0" or UPGRADE_ORDER="0".
UPGRADE_ORDER="${UPGRADE_ORDER:-}"
BRIDGE_VAULT_PUBKEY="${BRIDGE_VAULT_PUBKEY:-}"
BRIDGE_L0_URL="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
# Ordered L0 endpoints the bridge tries in turn (Spring list anchor.l0Urls via
# ANCHOR_L0URLS). One down L0 node (e.g. eu1) must not stall the L1 bridge.
ANCHOR_L0URLS="${ANCHOR_L0URLS:-https://eu1.bigtangle.org,https://eu2.bigtangle.org,https://eu3.bigtangle.org}"
BRIDGE_ISSUANCE_PUBKEY="${BRIDGE_ISSUANCE_PUBKEY:-}"
BRIDGE_ISSUANCE_PRIKEY="${BRIDGE_ISSUANCE_PRIKEY:-}"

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
propose_of() { # $1=idx → "true"/"false"; default: first host proposes, rest attest-only
    local idx="$1"
    if [ "${#PROPOSE[@]}" -gt 0 ]; then
        printf '%s' "${PROPOSE[$idx]}"; return 0
    fi
    if [ "$idx" -eq 0 ]; then printf 'true'; else printf 'false'; fi
}
# Single-proposer election (CONSENSUS): SOCIAL_SINGLE_PROPOSER is a CSV parallel
# to SOCIAL_HOSTS (default all-false). When true, EVERY slot's proposer is the
# first snapshot validator (not the stake-weighted rotation), so a chain
# deployed with one proposer fills every slot instead of leaving the slots it
# would have rotated to a non-proposing validator empty. Must match on all nodes.
SINGLE=()
if [ -n "${SOCIAL_SINGLE_PROPOSER:-}" ]; then
    IFS=',' read -ra SINGLE <<< "$SOCIAL_SINGLE_PROPOSER"
    [ "${#SINGLE[@]}" -eq "${#HOSTS[@]}" ] || die "SOCIAL_SINGLE_PROPOSER (${#SINGLE[@]}) must match SOCIAL_HOSTS (${#HOSTS[@]})"
fi
single_of() { # $1=idx → "true"/"false"; default false
    local idx="$1"
    if [ "${#SINGLE[@]}" -gt 0 ]; then printf '%s' "${SINGLE[$idx]}"; return 0; fi
    printf 'false'
}
# requester_of $idx → this node's SOCIAL sync source. Defaults to the PEER
# node's advertised https URL (same-chain, like L0); single-peer override via
# L0_REQUESTER (kept for backward compat); full per-host list via
# SOCIAL_REQUESTERS. >1 host: for 2 nodes each points at the other; for more,
# point at the next node so the mesh is connected.
requester_of() {
    local idx="$1" peer
    if [ "${#RQST[@]}" -gt 0 ]; then
        printf '%s' "${RQST[$idx]}"; return 0
    fi
    if [ -n "$L0_REQUESTER" ]; then
        printf '%s' "$L0_REQUESTER"; return 0
    fi
    peer=$(( (idx + 1) % ${#HOSTS[@]} ))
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

remote() { # $1=host  rest=command
    local host="$1"; shift
    # shellcheck disable=SC2086
    $(ssh_transport) "${SSH_USER}@${host}" "$*"
}

pg_container_of() { # $1=host-index → running postgres container name (empty if none)
    local idx="$1"
    local host="${HOSTS[$idx]}"
    if [ "${#PGCS[@]}" -gt 0 ]; then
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

# Phase 1 of a zero-downtime upgrade: fetch the image on every host BEFORE
# anything restarts (parallel pulls; any failure aborts while everything
# still serves the old version).
pull_all() {
    local i pids="" rc=0 p
    for i in "${!HOSTS[@]}"; do
        remote "${HOSTS[$i]}" "docker pull ${SOCIAL_IMAGE}:${IMAGE_TAG} >/dev/null" &
        pids="$pids $!"
    done
    for p in $pids; do wait "$p" || rc=1; done
    [ "$rc" -eq 0 ] || die "image pull failed on at least one host — aborting before any restart"
    log "images pulled on all hosts"
}

start_one() { # $1=host-index
    local idx="$1"
    local host="${HOSTS[$idx]}" adv="${ADVS[$idx]}"
    # Shadow the single-value globals with this node's per-index values so the
    # rest of the function (and the docker run args) stays single-node-shaped.
    local CONTAINER="${SCNames[$idx]}" SOCIAL_PORT="${SPORTS[$idx]}" \
        DB_NAME="${SDBNS[$idx]}" SOCIAL_GOSSIP_PORT="${SGOSSIP[$idx]}"
    local pk="" csfx="" req=""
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
    req="$(requester_of "$idx")"
    log "${host} (${adv}): pulling ${SOCIAL_IMAGE}:${IMAGE_TAG}"
    remote "$host" "docker pull ${SOCIAL_IMAGE}:${IMAGE_TAG} >/dev/null" \
        || die "${host}: image pull failed"
    ensure_db "$idx"
    if ! getent hosts "$adv" >/dev/null 2>&1; then
        log "WARN: ${adv} does not resolve locally — create the DNS A record"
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
        server_apikey="$(live_env_value "$host" "${CONTAINER}" SERVER_APIKEY)" || true
        [ -n "$server_apikey" ] && log "${host} (${adv}): inherited SERVER_APIKEY from live container"
    fi
    local vault_pub="${BRIDGE_VAULT_PUBKEY:-}" issue_pub="${BRIDGE_ISSUANCE_PUBKEY:-}" issue_pri="${BRIDGE_ISSUANCE_PRIKEY:-}"
    local l0url="${BRIDGE_L0_URL:-https://eu1.bigtangle.org}"
    if [ -z "${BRIDGE_VAULT_PUBKEY:-}" ]; then
        vault_pub="$(live_env_value "$host" "${CONTAINER}" BRIDGE_VAULTPUBKEYHEX)" || true
        [ -n "$vault_pub" ] && log "${host} (${adv}): inherited bridge vault pubkey from live container"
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
    local bridge_env=""
    local chainl_args=""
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
    remote "$host" "docker rm -f ${CONTAINER} >/dev/null 2>&1 || true"
    remote "$host" "docker run -d --name ${CONTAINER} --network host --restart unless-stopped" \
        "--init --stop-timeout 30" \
        "-e HEALTHCHECK_PORT=${SOCIAL_PORT}" \
        "-e SERVER_APIKEY='${server_apikey}'" \
        "-e JAVA_OPTS='${JAVA_OPTS}'" \
        "-e CONSUMERIDSUFFIX='${csfx}'" \
        "${validator_env}" \
        "${bridge_env}" \
        "${keystore_mount}" \
        "${keypass_mount}" \
        "--entrypoint java ${SOCIAL_IMAGE}:${IMAGE_TAG}" \
        "${JAVA_OPTS} -XX:+ExitOnOutOfMemoryError --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED -Dhazelcast.socket.bind.any=false -Dbigtangle.readinessTimeoutMinutes=${READINESS_TIMEOUT_MINUTES} -jar /app/app.jar" \
        "--server.port=${SOCIAL_PORT}" "--server.address=${SOCIAL_BIND}" "--server.net=${SERVER_NET}" \
        "--server.requester=${req}" \
        "--db.hostname=localhost --db.port=${DB_PORT} --db.dbName=${DB_NAME}" \
        "--db.username=${DB_USERNAME} --db.password=${DB_PASSWORD}" \
        "--server.createtable=true" \
        "--kafka.bootstrapServers=${KAFKA_BOOTSTRAP}" \
        "--gossip.port=${SOCIAL_GOSSIP_PORT}" \
        "--pos.proposeEnabled=$(propose_of "$idx")" \
        "--pos.singleProposer=$(single_of "$idx")" \
        "${chainl_args}" \
        ">/dev/null" \
        || die "${host}: container start failed"
    ensure_hazelcast_firewall "$host"
    ensure_peer_firewall "$host" "${SOCIAL_GOSSIP_PORT}" "30303"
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
    if [ "$DB_PASSWORD" = "test1234" ]; then
        log "WARN: default DB_PASSWORD in use — override DB_PASSWORD in prod"
    fi
    pull_all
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
        printf '%s %s %s %s %s %s\n' "$i" "${HOSTS[$i]}" "${ADVS[$i]}" "${SPORTS[$i]}" "${SCNames[$i]}" "${SOCIAL_IMAGE}"
    done
}

cmd_up_one() { # $1=node index — single-node rolling-upgrade step (no DB wipe)
    local idx="${1:-}"
    [[ "$idx" =~ ^[0-9]+$ ]] && [ "$idx" -lt "${#HOSTS[@]}" ] \
        || die "up-one requires a node index 0..$(( ${#HOSTS[@]} - 1 ))"
    start_one "$idx"
    wait_api "${HOSTS[$idx]}" "${ADVS[$idx]}" "${SPORTS[$idx]}"
}

usage() { sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'; }

case "${1:-}" in
    up) shift; cmd_up "$@" ;;
    status) shift; cmd_status "$@" ;;
    logs) shift; cmd_logs "$@" ;;
    down) shift; cmd_down "$@" ;;
    up-one) shift; cmd_up_one "$@" ;;
    nodes) shift; cmd_nodes "$@" ;;
    *) usage; exit 1 ;;
esac
