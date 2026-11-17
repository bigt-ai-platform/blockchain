#!/usr/bin/env bash
# upgrade.sh — rolling, zero-downtime upgrade of the prod chains.
#
# Upgrades L0 (prod.sh), ordermatch (prod-order.sh) and SOCIAL
# (prod-social.sh) to a pinned image tag, ONE NODE AT A TIME. At most one
# node per chain is ever restarting, so every chain keeps serving while its
# nodes roll forward:
#   L0 / order   nodes restart in listed order (eu1 → eu2 → eu3, …).
#   SOCIAL       nodes restart in REVERSE order, so attest-only nodes go
#                first and the single proposer (index 0 by default) last.
#
# Per node the gates are, in order:
#   1. pre-read chainlength + finalized length via getChainNumber (fail
#      closed when the node is unreachable — never roll a mesh blind);
#   2. `<script> up-one <idx>`: pull the pinned image, restart ONLY that
#      container (databases, Kafka offsets and all other nodes untouched),
#      wait for its API;
#   3. prove the running container is the pinned image (container image ID
#      == pulled image ID on that host);
#   4. wait until the node catches back up to its pre-restart chainlength
#      and finalized length (poll 10 s, up to ~15 min).
# Before a chain rolls, all nodes must already agree on one finalized root.
# After each node, its finalized root must equal the MESH's current agreed
# root. A normal finality advance during the restart is accepted only after
# every node reports the same new root; a divergence aborts before the next
# node is touched. After each chain the full finalized-root agreement check
# runs again.
#
# A bare `<script> up` restarts every node of a chain at once — that is the
# downtime path. This script never calls it.
#
# Usage:
#   upgrade.sh [--yes] [--dry-run] [chain ...]
#     chain ∈ {l0, order, social}; default is all three, in that order.
#     --dry-run prints the plan (chains, tags, node order) and exits.
#
# Env: IMAGE_TAG (all chains) or L0_TAG / ORDER_TAG / SOCIAL_TAG
# (per-chain, wins over IMAGE_TAG), each defaulting to the
# latest numeric GH container tag for its image (needs the gh CLI; export
# explicit tags without it);
# SSH_USER SSH_OPTS SSH_USER_MAP JUMP_HOST (same defaults as the prod scripts);
# REQUIRE_AGREEMENT (default true — die when a chain's nodes disagree on
#   the finalized root after the roll; set false to only warn);
# FINALITY_CONVERGE_S (default 300 — how long the agreement gate waits for a
#   transient one-epoch finality lag to converge before treating distinct
#   finalized roots as a fork);
# ALLOW_NO_VALIDATOR (default false — set true only when a chain is
#   intentionally run without validator keys);
# POS_DUTY (L0 only — when false, L0 validator keys are not required).
#
# Per-chain validator keys are read from POS_VALIDATOR_KEY(S)/KEYFILE(S); the
# container env var the servers read is always POS_VALIDATOR_KEY.
#
# Deploy/upgrade separation: an upgrade needs NO secrets on the workstation.
# up-one reuses the live container's validator key (hex or keystore mounts),
# API key and bridge keys for anything left unset (explicit exports always
# win — use them to rotate or reconfigure). Only SSH access, the topology env (*_HOSTS/*_ADVERTISED,
# ports, DB credentials when non-default) and the tag are required. Fresh
# deploys (`up`) stay fully explicit — see the prod-*.sh headers and
# resync-order-node.md §2 for that env.
set -euo pipefail

TOPO_ENV="${TOPOLOGY_ENV:-$(cd "$(dirname "$0")" && pwd)/topology.env}"
if [ ! -f "$TOPO_ENV" ]; then
    echo "missing production topology file: $TOPO_ENV" >&2
    exit 1
fi
. "$TOPO_ENV"

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
# Hosts that refuse root logins (Tencent Lighthouse): host=user CSV. The same
# map is used by prod-social.sh; sudo -n is added for non-root logins below.
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"
JUMP_HOST="${JUMP_HOST-}"
PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
REQUIRE_AGREEMENT="${REQUIRE_AGREEMENT:-true}"
FINALITY_CONVERGE_S="${FINALITY_CONVERGE_S:-300}"
EXPECTED_ROOT="NA"

log() { echo "[upgrade] $*"; }
die() { echo "[upgrade] FAIL: $*" >&2; exit 1; }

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

# ---- image tags -------------------------------------------------------------
image_tags() { # $1=image (ghcr.io/org/pkg) → numeric tags, one per line
    local pkg="${1##*/}"
    command -v gh >/dev/null 2>&1 || return 1
    gh api "/orgs/bigt-ai-platform/packages/container/${pkg}/versions?per_page=100" 2>/dev/null | python3 -c '
import sys, json
try:
    data = json.load(sys.stdin)
except Exception:
    sys.exit(1)
tags = set()
for v in data:
    for t in (v.get("metadata", {}).get("container", {}).get("tags") or []):
        if t and t.replace(".", "").isdigit() and t.count(".") == 2:
            tags.add(t)
print("\n".join(sorted(tags, key=lambda s: [int(x) for x in s.split(".")])))
' || return 1
}

# ---- chain reads ------------------------------------------------------------
node_json() { # $1=host $2=port → raw getChainNumber body (via host loopback)
    remote "$1" "curl -sf -m 8 -X POST http://127.0.0.1:${2}/getChainNumber -H 'Content-Type: application/json' -d '{}' 2>/dev/null"
}

# $1=json → "cl fin root" (fin/root are NA when the chain exposes no finality,
# e.g. an L1 order node; empty when unparseable)
parse_heights() {
    python3 -c '
import sys, json, base64
try:
    d = json.load(sys.stdin)
    # chainLength lives on the txReward sub-object (a dict, or a JSON
    # string); finalized length/root are top-level.
    r = d.get("txReward")
    if isinstance(r, str):
        try:
            r = json.loads(r)
        except Exception:
            r = {}
    r = r or {}
    cl = r.get("chainLength"); fin = d.get("finalizedChainLength")
    f = d.get("finalizedBlockHash"); root = ""
    if isinstance(f, dict):
        b = f.get("bytes")
        if b:
            root = base64.b64decode(b).hex()
    elif isinstance(f, str):
        root = f
    if cl is None:
        raise ValueError("incomplete")
    # L1 chains (e.g. order) expose no finalized height/root; mark
    # them NA so callers can roll those chains on chainlength progress alone.
    finv = int(fin) if fin is not None else "NA"
    rootv = root if root else "NA"
    print(int(cl), finv, rootv)
except Exception:
    print("")
' <<< "${1:-}"
}

# ---- per-node gates ---------------------------------------------------------
# remote() that retries ssh transport drops (exit 255) — flaky HK hosts made
# "connection lost" read as "image/key absent" and abort rollouts mid-node.
remote_retry() {
    local out="" rc=255 try
    for try in 1 2 3 4 5; do
        out="$(remote "$@")" && rc=0 || rc=$?
        [ "$rc" -ne 255 ] && break
        sleep 3
    done
    printf '%s\n' "$out"
    return "$rc"
}

live_env_of() { # $1=host $2=container $3=name → live env value (empty when absent)
    local env
    env="$(remote_retry "$1" "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $2 2>/dev/null")" || true
    printf '%s\n' "$env" | sed -n "s/^$3=//p" | head -n 1
}
wait_catchup() { # $1=host $2=port $3=pre_cl $4=pre_fin $5=label
    local host="$1" port="$2" pre_cl="$3" pre_fin="$4" label="$5"
    for _ in $(seq 1 90); do
        local out="" cl="" fin=""
        if out="$(node_json "$host" "$port" 2>/dev/null)"; then
            read -r cl fin _ <<< "$(parse_heights "$out")" || true
        fi
        local fin_ok=false
        if [ "$pre_fin" = "NA" ]; then
            fin_ok=true
        elif [ -n "$fin" ] && [ "$fin" -ge "$pre_fin" ] 2>/dev/null; then
            fin_ok=true
        fi
        if [ -n "$cl" ] && [ "$cl" -ge "$pre_cl" ] 2>/dev/null && [ "$fin_ok" = true ]; then
            log "${label}: caught up (cl=${cl} fin=${fin})"
            return 0
        fi
        sleep 10
    done
    die "${label}: did not catch up to cl=${pre_cl} fin=${pre_fin} within ~15 min — investigate before continuing"
}

check_image() { # $1=host $2=container $3=image $4=tag $5=label
    local running want
    running="$(remote_retry "$1" "docker inspect -f '{{.Image}}' ${2} 2>/dev/null")" \
        || die "${5}: cannot inspect container ${2}"
    want="$(remote_retry "$1" "docker inspect -f '{{.Id}}' ${3}:${4} 2>/dev/null")" \
        || die "${5}: image ${3}:${4} not present on host after pull"
    [ "$running" = "$want" ] \
        || die "${5}: running image ${running} != pinned ${3}:${4} (${want})"
    log "${5}: running pinned image ${3}:${4}"
}

# True when the live container already runs exactly the pinned image (digest
# match). Lets a re-run finish an interrupted rollout without re-restarting
# nodes that are already on the target — set FORCE_RESTART=true to override.
image_matches() { # $1=host $2=container $3=image $4=tag
    local running want
    running="$(remote_retry "$1" "docker inspect -f '{{.Image}}' ${2} 2>/dev/null")" || return 1
    want="$(remote_retry "$1" "docker inspect -f '{{.Id}}' ${3}:${4} 2>/dev/null")" || return 1
    [ -n "$running" ] && [ -n "$want" ] && [ "$running" = "$want" ]
}

CURRENT_CHAIN=""
upgrade_node() { # $1=script $2=tag $3=node-line $4=need_keys(true/false)
    local script="$1" tag="$2" need_keys="${4:-true}"
    local idx host adv port cname image
    read -r idx host adv port cname image <<< "$3"
    local label="${adv} (${host})"
    log "--- ${label}: pre-read (must be reachable before touching it)"
    local pre="" pre_cl="" pre_fin=""
    pre="$(node_json "$host" "$port")" \
        || die "${label}: getChainNumber unreachable — refusing to roll a node that cannot be read"
    read -r pre_cl pre_fin _ <<< "$(parse_heights "$pre")" || true
    [ -n "$pre_cl" ] \
        || die "${label}: unparseable getChainNumber — refusing to roll blind"
    [ "$pre_fin" = "NA" ] && log "${label}: chain exposes no finalized root — gating on chainlength only"
    if [ "${FORCE_RESTART:-false}" != "true" ] && image_matches "$host" "$cname" "$image" "$tag"; then
        log "${label}: already on ${image}:${tag} (digest match) — skipping restart"
        wait_catchup "$host" "$port" "$pre_cl" "$pre_fin" "$label"
        return 0
    fi
    log "${label}: pre cl=${pre_cl} fin=${pre_fin}; restarting on ${image}:${tag}"
    # The live container env var the servers read is always
    # POS_VALIDATOR_KEY / POS_VALIDATORKEYFILE.
    local kp="${KEY_PREFIX:-POS_VALIDATOR}" ev_key ev_keys ev_kf ev_kfs
    eval "ev_key=\${${kp}_KEY:-}"
    eval "ev_keys=\${${kp}_KEYS:-}"
    eval "ev_kf=\${${kp}_KEYFILE:-}"
    eval "ev_kfs=\${${kp}_KEYFILES:-}"
    if [ "$need_keys" = "true" ] && [ -z "$ev_key" ] && [ -z "$ev_keys" ] \
        && [ -z "$ev_kf" ] && [ -z "$ev_kfs" ]; then
        # No keys on the workstation: up-one reuses the live container's hex
        # key or keystore mounts, so prove one of them exists — otherwise
        # this restart would silently drop PoS duties.
        if [ -z "$(live_env_of "$host" "$cname" POS_VALIDATOR_KEY)" ] \
            && [ -z "$(live_env_of "$host" "$cname" POS_VALIDATORKEYFILE)" ]; then
            die "${label}: no validator key in env or live container — export ${kp}_KEY(S)/keystore files or set ALLOW_NO_VALIDATOR=true"
        fi
        log "${label}: validator key continuity proven (inherited from live container)"
    fi
    IMAGE_TAG="$tag" "$script" up-one "$idx"
    check_image "$host" "$cname" "$image" "$tag" "$label"
    wait_catchup "$host" "$port" "$pre_cl" "$pre_fin" "$label"
    if [ "${EXPECTED_ROOT:-NA}" != "NA" ]; then
        local post="" post_cl="" post_fin="" post_root=""
        post="$(node_json "$host" "$port")" \
            || die "${label}: getChainNumber unreadable after restart — aborting before further nodes"
        read -r post_cl post_fin post_root <<< "$(parse_heights "$post")" || true
        [ -n "$post_root" ] \
            || die "${label}: cannot read finalized root after restart — aborting before further nodes"
        if [ "$post_root" != "$EXPECTED_ROOT" ]; then
            log "WARN ${label}: finalized root advanced after restart (${EXPECTED_ROOT} -> ${post_root}); verifying mesh agreement"
            # Re-read THIS node after the mesh converges: the value above is a
            # pre-check sample and is stale once finality advances again. A
            # transient unreadable/NA sample (API busy right after restart) must
            # be retried, not treated as divergence.
            local attempt verify_body="" verify_root="" verified=false
            for attempt in 1 2 3; do
                check_agreement "$script" "$CURRENT_CHAIN"
                verify_body="$(node_json "$host" "$port" 2>/dev/null)"
                verify_root="$(parse_heights "$verify_body" | awk '{print $3}')"
                if [ -n "$verify_root" ] && [ "$verify_root" != "NA" ] \
                    && [ "$verify_root" = "$EXPECTED_ROOT" ]; then
                    verified=true
                    break
                fi
                sleep 5
            done
            [ "$verified" = true ] \
                || die "${label}: post-restart root '${verify_root:-unreadable}' is not the mesh's agreed root ${EXPECTED_ROOT} — aborting"
            log "${label}: accepted new agreed root (${verify_root})"
        else
            log "${label}: finalized root preserved (${post_root})"
        fi
    fi
}

check_agreement() { # $1=script $2=label — one mesh, one finalized root
    local script="$1" label="$2" line idx host adv port cname image
    # Finality can legitimately advance by one epoch on the node just restarted
    # while its peers are still a few slots behind (2026-11-17 L0 roll: hk1 at
    # 114240/fc69…, eu1/eu2 at 114232/46bb…). That is lag, not a fork: wait for
    # the mesh to converge instead of aborting on a transient height mismatch.
    local deadline=$(( $(date +%s) + FINALITY_CONVERGE_S ))
    while :; do
        local roots="" root
        while IFS= read -r line; do
            [ -n "$line" ] || continue
            read -r idx host adv port cname image <<< "$line"
            local body=""
            body="$(node_json "$host" "$port" 2>/dev/null)" \
                || die "${label} ${adv}: getChainNumber unreachable in agreement check"
            root="$(parse_heights "$body" | awk '{print $3}')"
            [ -n "$root" ] || die "${label} ${adv}: unparseable getChainNumber in agreement check"
            roots="${roots}${root} ${adv}\n"
        done < <("$script" nodes)
        local n na total
        total="$(printf '%b' "$roots" | grep -c . || true)"
        na="$(printf '%b' "$roots" | awk '{print $1}' | grep -c '^NA$' || true)"
        if [ "$na" -eq "$total" ]; then
            EXPECTED_ROOT="NA"
            log "WARN ${label}: chain exposes no finalized root (e.g. an L1 chain) — skipping finalized-root gate; verify chain progress manually"
            return 0
        fi
        if [ "$na" -gt 0 ]; then
            printf '%b' "$roots" >&2
            die "${label}: some nodes expose a finalized root and others do not — inconsistent, escalate"
        fi
        n="$(printf '%b' "$roots" | awk '{print $1}' | sort -u | grep -c . || true)"
        if [ "$n" -le 1 ]; then
            EXPECTED_ROOT="$(printf '%b' "$roots" | awk '{print $1}' | sort -u)"
            log "${label}: finalized roots agree (${EXPECTED_ROOT})"
            return 0
        fi
        if [ "$(date +%s)" -ge "$deadline" ]; then
            printf '%b' "$roots" >&2
            die "${label}: ${n} distinct finalized roots after ${FINALITY_CONVERGE_S}s — mesh diverged, escalate (bug.md), do not continue"
        fi
        log "${label}: finalized-root lag (${n} distinct) — waiting up to ${FINALITY_CONVERGE_S}s for convergence"
        sleep 10
    done
}

# ---- chain driver -----------------------------------------------------------
upgrade_chain() { # $1=chain $2=script $3=tag $4=order (asc|desc)
    local chain="$1" script="$2" tag="$3" order="$4"
    log "=== chain ${chain} → ${tag} (${order}ending node order)"
    CURRENT_CHAIN="$chain"
    KEY_PREFIX="POS_VALIDATOR"
    local need_keys=true
    if [ "${ALLOW_NO_VALIDATOR:-false}" = "true" ]; then
        need_keys=false
        log "WARN ${chain}: ALLOW_NO_VALIDATOR=true — nodes may return as non-validators"
    elif [ "$chain" = "l0" ] && [ "${POS_DUTY:-true}" != "true" ]; then
        need_keys=false
    fi
    if [ "$REQUIRE_AGREEMENT" = "true" ]; then
        log "=== chain ${chain}: pre-roll finalized-root compatibility gate"
        check_agreement "$script" "$chain"
    else
        EXPECTED_ROOT="NA"
        log "WARN ${chain}: REQUIRE_AGREEMENT=false — skipping the pre-roll finalized-root gate"
    fi
    mapfile -t lines < <("$script" nodes)
    [ "${#lines[@]}" -ge 1 ] || die "${chain}: no nodes listed by ${script} nodes"
    if [ "$order" = "desc" ]; then
        local rev=() i
        for ((i = ${#lines[@]} - 1; i >= 0; i--)); do rev+=("${lines[$i]}"); done
        lines=("${rev[@]}")
    fi
    local line
    for line in "${lines[@]}"; do
        [ -n "$line" ] || continue
        upgrade_node "$script" "$tag" "$line" "$need_keys"
    done
    log "=== chain ${chain}: all nodes on ${tag}; verifying"
    "$script" status || die "${chain}: status unhealthy after upgrade"
    if [ "$REQUIRE_AGREEMENT" = "true" ]; then
        check_agreement "$script" "$chain"
    else
        log "WARN ${chain}: REQUIRE_AGREEMENT=false — skipping finalized-root agreement check"
    fi
}

# ---- main -------------------------------------------------------------------
YES=false
DRY_RUN=false
CHAINS=()
for arg in "$@"; do
    case "$arg" in
        --yes) YES=true ;;
        --dry-run) DRY_RUN=true ;;
        l0 | order | social) CHAINS+=("$arg") ;;
        -h | --help) awk 'NR>=2 && /^set -euo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "unknown argument '${arg}' (want --yes, --dry-run, or a chain: l0, order, social)" ;;
    esac
done
[ "${#CHAINS[@]}" -gt 0 ] || CHAINS=(l0 order social)
# Canonical order, deduplicated (a repeated chain would otherwise roll twice).
ordered=()
for c in l0 order social; do
    for x in "${CHAINS[@]}"; do
        if [ "$x" = "$c" ]; then ordered+=("$c"); break; fi
    done
done
CHAINS=("${ordered[@]}")

declare -A SCRIPT_FOR=([l0]="${PROD_DIR}/prod.sh" [order]="${PROD_DIR}/prod-order.sh" [social]="${PROD_DIR}/prod-social.sh")
declare -A ORDER_FOR=([l0]="asc" [order]="asc" [social]="desc")
declare -A TAGENV_FOR=([l0]="L0_TAG" [order]="ORDER_TAG" [social]="SOCIAL_TAG")

# Resolve every tag up front so a mid-rollout surprise is impossible.
declare -A TAG_FOR=()
for chain in "${CHAINS[@]}"; do
    script="${SCRIPT_FOR[$chain]}"
    [ -x "$script" ] || die "missing executable ${script}"
    mapfile -t nodelines < <("$script" nodes)
    [ "${#nodelines[@]}" -ge 1 ] || die "${chain}: no nodes listed by ${script} nodes"
    image="$(awk '{print $6}' <<< "${nodelines[0]}")"
    [ -n "$image" ] || die "${chain}: cannot determine image from ${script} nodes"
    tagvar="${TAGENV_FOR[$chain]}"
    if [ -n "${!tagvar:-}" ]; then
        TAG_FOR[$chain]="${!tagvar}"
    elif [ -n "${IMAGE_TAG:-}" ]; then
        TAG_FOR[$chain]="$IMAGE_TAG"
    else
        command -v gh >/dev/null 2>&1 \
            || die "${chain}: gh CLI not found — export ${tagvar} or IMAGE_TAG explicitly"
        mapfile -t avail < <(image_tags "$image")
        [ "${#avail[@]}" -ge 1 ] || die "${chain}: no numeric GH tags found for ${image}"
        TAG_FOR[$chain]="${avail[-1]}"
    fi
    # Pinned tags must exist; fail here, before any node is touched.
    if [ -n "${!tagvar:-}" ] || [ -n "${IMAGE_TAG:-}" ]; then
        mapfile -t avail < <(image_tags "$image" 2>/dev/null) || avail=()
        if [ "${#avail[@]}" -eq 0 ]; then
            log "WARN ${chain}: gh unavailable — cannot pre-verify tag ${TAG_FOR[$chain]}; the first node's docker pull fails fast (before any container is touched) if it is missing"
        elif ! printf '%s\n' "${avail[@]}" | grep -qx "${TAG_FOR[$chain]}"; then
            die "${chain}: tag ${TAG_FOR[$chain]} not found in GHCR for ${image}"
        fi
    fi
done

echo "upgrade plan (rolling — one node per chain at a time, no DB/Kafka wipe):"
for chain in "${CHAINS[@]}"; do
    script="${SCRIPT_FOR[$chain]}"
    echo "  ${chain} → ${TAG_FOR[$chain]}  [order: ${ORDER_FOR[$chain]}]"
    "$script" nodes | sed 's/^/    /'
done

if [ "$DRY_RUN" = true ]; then
    log "dry run — no node touched"
    exit 0
fi
if [ "$YES" = false ]; then
    if [ ! -t 0 ]; then
        die "refusing to upgrade non-interactively without --yes"
    fi
    printf 'Roll the chains above, one node at a time? [y/N] ' >&2
    read -r ans || ans=""
    case "$ans" in
        y | Y | yes) ;;
        *) log "upgrade aborted"; exit 0 ;;
    esac
fi

# SSH must work everywhere BEFORE the first container is touched.
hosts="$(for chain in "${CHAINS[@]}"; do "${SCRIPT_FOR[$chain]}" nodes; done | awk '{print $2}' | sort -u)"
for host in $hosts; do
    remote "$host" "true" || die "SSH to ${host} failed — fix SSH_USER/SSH_OPTS/JUMP_HOST first"
    log "SSH ok: ${host}"
done

for chain in "${CHAINS[@]}"; do
    upgrade_chain "$chain" "${SCRIPT_FOR[$chain]}" "${TAG_FOR[$chain]}" "${ORDER_FOR[$chain]}"
done

log "all chains upgraded:"
for chain in "${CHAINS[@]}"; do
    log "  ${chain} → ${TAG_FOR[$chain]}"
done
