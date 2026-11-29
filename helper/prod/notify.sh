#!/usr/bin/env bash
# notify.sh — deploy the payment-finality webhook worker (notify-worker).
#
# DEPRECATED for the bigt-ai L0/L1 mesh: the notifier now runs INSIDE each
# chain server (NOTIFY_ENABLED=true in prod.sh / prod-order.sh / prod-social.sh),
# so no standalone process is needed. Keep this script only for a chain whose
# deployment cannot enable the embedded beans.
#
# Separate from prod.sh on purpose: prod.sh's L0 deployment is unchanged, and
# the notifier is opt-in per operator. Run it after prod.sh has deployed the
# nodes, so each host already has its loopback postgres (port 5441).
#
#   helper/prod/notify.sh up       # pull + (re)start one worker per host
#   helper/prod/notify.sh status
#   helper/prod/notify.sh down
#
# The worker only reads the chain DB and POSTs callbacks to the URLs registered
# with POST /notify/register. It serves no chain RPC and is not on the validator
# request path.
#
# Env:
#   NOTIFY_TAG            required for `up`: image tag to run, e.g.
#                         bigt-ai-notify-worker-main-0.6.120. Do not use
#                         `-latest` on Mainnet; pin the version tag.
#   NOTIFY_IMAGE          default ghcr.io/bigt-ai-platform/blockchain
#   NOTIFY_REQUIRE_SIGNATURE  default false: callbacks are unsigned and the
#                         receiver verifies the payment itself. Set true to
#                         require HMAC-SHA256 signatures.
#   NOTIFY_HMAC_KEY       master key for per-subscription signatures; required
#                         only when NOTIFY_REQUIRE_SIGNATURE=true (>= 32 chars)
#   NOTIFY_HMAC_KEY_FILE  read NOTIFY_HMAC_KEY from this file instead
#   NOTIFY_HOSTS          default: unique hosts from L0_HOSTS
#   NOTIFY_CONTAINER      default notify-worker
#   NOTIFY_PORT           default 8092
#   NOTIFY_DB_PORT        default ${DB_PORT:-5441}
#   NOTIFY_DB_NAME        default layer0
#   NOTIFY_CHAIN          default L0 (use PAYMENT for an L1-payment worker)
#   NOTIFY_ALLOW_HTTP     default false
#   NOTIFY_ALLOW_PRIVATE  default false
#   NOTIFY_JAVA_OPTS      default -Xmx512m
set -euo pipefail

PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
TOPO_ENV="${TOPOLOGY_ENV:-${PROD_DIR}/topology.env}"
if [ ! -f "$TOPO_ENV" ]; then
    echo "missing production topology file: $TOPO_ENV" >&2
    exit 1
fi
. "$TOPO_ENV"

SSH_USER="${SSH_USER:-root}"
SSH_USER_MAP="${SSH_USER_MAP-hk1001.bigt.ai=ubuntu,hk1004.bigt.ai=ubuntu}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"

L0_HOSTS="${L0_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai,s2001.bigt.ai}"
NOTIFY_HOSTS="${NOTIFY_HOSTS:-$L0_HOSTS}"
NOTIFY_IMAGE="${NOTIFY_IMAGE:-ghcr.io/bigt-ai-platform/blockchain}"
NOTIFY_CONTAINER="${NOTIFY_CONTAINER:-notify-worker}"
NOTIFY_PORT="${NOTIFY_PORT:-8092}"
NOTIFY_DB_PORT="${NOTIFY_DB_PORT:-${DB_PORT:-5441}}"
NOTIFY_DB_NAME="${NOTIFY_DB_NAME:-layer0}"
NOTIFY_CHAIN="${NOTIFY_CHAIN:-L0}"
NOTIFY_REQUIRE_SIGNATURE="${NOTIFY_REQUIRE_SIGNATURE:-false}"
NOTIFY_ALLOW_HTTP="${NOTIFY_ALLOW_HTTP:-false}"
NOTIFY_ALLOW_PRIVATE="${NOTIFY_ALLOW_PRIVATE:-false}"
NOTIFY_JAVA_OPTS="${NOTIFY_JAVA_OPTS:--Xmx512m}"
SERVER_NET="${SERVER_NET:-Mainnet}"
DB_USERNAME="${DB_USERNAME:-root}"
DB_PASSWORD="${DB_PASSWORD:-test1234}"

log() { echo "[notify] $*"; }
die() { echo "[notify] FAIL: $*" >&2; exit 1; }

ssh_transport() {
    if [ -n "${JUMP_HOST:-}" ]; then
        echo "ssh $SSH_OPTS -J ${JUMP_HOST} -o StrictHostKeyChecking=accept-new"
    else
        echo "ssh $SSH_OPTS -o StrictHostKeyChecking=accept-new"
    fi
}

map_get() { # $1=map "k=v,k=v"  $2=key -> value (empty if absent)
    local entry
    local IFS=','
    for entry in $1; do
        if [ "${entry%%=*}" = "$2" ]; then printf '%s' "${entry#*=}"; return 0; fi
    done
}

ssh_user_of() { # $1=host -> ssh login user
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

unique_hosts() { # CSV -> newline list, first occurrence order kept
    local IFS=',' h seen=","
    for h in $1; do
        [ -z "$h" ] && continue
        case "$seen" in *",$h,"*) continue ;; esac
        seen="${seen}${h},"
        printf '%s\n' "$h"
    done
}

require_hmac_key() {
    if [ -z "${NOTIFY_HMAC_KEY:-}" ] && [ -n "${NOTIFY_HMAC_KEY_FILE:-}" ]; then
        [ -f "$NOTIFY_HMAC_KEY_FILE" ] || die "NOTIFY_HMAC_KEY_FILE not found: $NOTIFY_HMAC_KEY_FILE"
        NOTIFY_HMAC_KEY="$(tr -d '\n' < "$NOTIFY_HMAC_KEY_FILE")"
    fi
    if [ "$NOTIFY_REQUIRE_SIGNATURE" = "true" ]; then
        [ -n "${NOTIFY_HMAC_KEY:-}" ] || die "NOTIFY_REQUIRE_SIGNATURE=true requires NOTIFY_HMAC_KEY (or NOTIFY_HMAC_KEY_FILE)"
        [ "${#NOTIFY_HMAC_KEY}" -ge 32 ] || die "NOTIFY_HMAC_KEY must be at least 32 characters"
    fi
}

write_env_file() { # $1=local path
    umask 077
    cat > "$1" <<EOF
DB_HOSTNAME=localhost
DB_PORT=${NOTIFY_DB_PORT}
DB_NAME=${NOTIFY_DB_NAME}
DB_USERNAME=${DB_USERNAME}
DB_PASSWORD=${DB_PASSWORD}
NOTIFY_ENABLED=true
NOTIFY_CHAIN=${NOTIFY_CHAIN}
NOTIFY_PORT=${NOTIFY_PORT}
NOTIFY_HMAC_KEY=${NOTIFY_HMAC_KEY}
NOTIFY_REQUIRE_SIGNATURE=${NOTIFY_REQUIRE_SIGNATURE}
NOTIFY_ALLOW_HTTP=${NOTIFY_ALLOW_HTTP}
NOTIFY_ALLOW_PRIVATE=${NOTIFY_ALLOW_PRIVATE}
SERVER_NET=${SERVER_NET}
JAVA_OPTS=${NOTIFY_JAVA_OPTS}
EOF
}

stage_env_file() { # $1=local file $2=host $3=remote path
    local user tmp
    user="$(ssh_user_of "$2")"
    tmp="/tmp/.notify-$$-${3##*/}"
    # shellcheck disable=SC2029,SC2086
    scp $SSH_OPTS -q -o StrictHostKeyChecking=accept-new "$1" "${user}@${2}:${tmp}" \
        || die "$2: cannot stage $1"
    remote "$2" "install -D -m 400 '${tmp}' '${3}'; rc=\$?; rm -f '${tmp}'; exit \$rc" \
        || die "$2: cannot protect $3"
    log "$2: staged ${1##*/} -> $3 (mode 400)"
}

wait_healthy() { # $1=host $2=container
    local host="$1" cname="$2" st i
    for i in $(seq 1 30); do
        st="$(remote "$host" "docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' $cname 2>/dev/null" || true)"
        case "$st" in
            healthy) log "$host: $cname healthy"; return 0 ;;
            none) log "$host: $cname has no healthcheck (running)"; return 0 ;;
        esac
        sleep 2
    done
    remote "$host" "docker logs --tail 40 $cname" || true
    die "$host: $cname did not become healthy"
}

cmd_up() {
    [ -n "${NOTIFY_TAG:-}" ] || die "NOTIFY_TAG is required (pin the version tag, not -latest)"
    case "$NOTIFY_TAG" in *latest*) log "WARN: NOTIFY_TAG=$NOTIFY_TAG is not pinned" ;; esac
    require_hmac_key

    local envfile host image
    envfile="$(mktemp)"
    trap 'rm -f "$envfile"' EXIT
    write_env_file "$envfile"
    image="${NOTIFY_IMAGE}:${NOTIFY_TAG}"

    while read -r host; do
        [ -n "$host" ] || continue
        log "${host}: pulling ${image}"
        remote "$host" "docker pull -q ${image} >/dev/null" || die "$host: cannot pull ${image}"
        stage_env_file "$envfile" "$host" "/data/${NOTIFY_CONTAINER}.env"
        remote "$host" "docker rm -f ${NOTIFY_CONTAINER} >/dev/null 2>&1 || true"
        remote "$host" "docker run -d --name ${NOTIFY_CONTAINER} --network host --restart unless-stopped" \
            "--env-file /data/${NOTIFY_CONTAINER}.env ${image} >/dev/null" \
            || die "$host: cannot start ${NOTIFY_CONTAINER}"
        wait_healthy "$host" "$NOTIFY_CONTAINER"
    done < <(unique_hosts "$NOTIFY_HOSTS")
    log "notifier running on $(unique_hosts "$NOTIFY_HOSTS" | tr '\n' ' ')(${NOTIFY_CHAIN} / ${NOTIFY_DB_NAME})"
}

cmd_down() {
    local host
    while read -r host; do
        [ -n "$host" ] || continue
        remote "$host" "docker rm -f ${NOTIFY_CONTAINER} >/dev/null 2>&1 || true"
        log "${host}: ${NOTIFY_CONTAINER} removed"
    done < <(unique_hosts "$NOTIFY_HOSTS")
}

cmd_status() {
    local host
    while read -r host; do
        [ -n "$host" ] || continue
        printf '%s: ' "$host"
        remote "$host" "docker ps --filter name=^${NOTIFY_CONTAINER}\$ --format '{{.Image}} {{.Status}}'" \
            || printf 'unreachable\n'
    done < <(unique_hosts "$NOTIFY_HOSTS")
}

usage() {
    sed -n '2,32p' "$0" | sed 's/^# \{0,1\}//'
}

case "${1:-}" in
    up)     cmd_up ;;
    down)   cmd_down ;;
    status) cmd_status ;;
    -h|--help|help|"") usage ;;
    *) echo "unknown command: $1" >&2; usage; exit 2 ;;
esac
