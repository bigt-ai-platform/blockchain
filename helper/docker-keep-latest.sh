#!/usr/bin/env bash
# helper/docker-keep-latest.sh — keep only the :latest tag for local builds.
#
# Every `tag.sh` release / `helper/deploy.sh` build tags each server module as
# both `<module>:latest` and `<module>:<version>`. The versioned tag stays
# locally forever, so a dev host that releases often accumulates dozens of
# ~1 GB layer0/l1 images and fills the docker data root. Pushed versions live
# in GHCR, so the local copies are disposable.
#
#   ./helper/docker-keep-latest.sh                      # all server modules
#   ./helper/docker-keep-latest.sh layer0-server        # only that module
#   ./helper/docker-keep-latest.sh --keep latest,0.6.121
#   ./helper/docker-keep-latest.sh --prune              # also drop dangling
#   ./helper/docker-keep-latest.sh --dry-run            # print what would go
#
# Repositories are matched by their LAST path component, so `layer0-server`,
# `ghcr.io/bigt-ai-platform/layer0-server` and any other registry prefix are
# handled by naming the module once. An image referenced by an existing (even
# stopped) container is kept and reported — deleting its tag would break that
# container's restart (the exited `bt4-node-*` / `finality*` fixtures in this
# repo do exactly that).
set -uo pipefail

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'

KEEP_TAGS="${KEEP_TAGS:-latest}"
PRUNE=0
DRY_RUN=0
REPOS=()

usages() {
    sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case "$1" in
        --keep)    KEEP_TAGS="${2:?--keep needs a comma-separated tag list}"; shift 2 ;;
        --prune)   PRUNE=1; shift ;;
        --dry-run) DRY_RUN=1; shift ;;
        -h|--help) usages; exit 0 ;;
        -*) echo -e "${RED}unknown option: $1${NC}" >&2; usages >&2; exit 2 ;;
        *)  REPOS+=("$1"); shift ;;
    esac
done

# Same module list as tag.sh / helper/deploy.sh.
[ ${#REPOS[@]} -eq 0 ] && REPOS=(
    layer0-server l1-pai-server l1-order-server l1-nft-server l1-payment-server
    l1-contract-server l1-evm-server l1-social-server l1-prediction-server
    notify-worker
)

command -v docker >/dev/null 2>&1 || { echo -e "${RED}docker not found${NC}" >&2; exit 1; }

# Image IDs referenced by any container (running or exited) must survive.
in_use() { [ -n "$(docker ps -aq --filter "ancestor=$1" 2>/dev/null)" ]; }

is_kept() {
    local tag="$1" keep
    for keep in ${KEEP_TAGS//,/ }; do
        [ "$tag" = "$keep" ] && return 0
    done
    return 1
}

removed=0
kept_names=0
skipped=0

while IFS=$'\t' read -r repo tag id; do
    [ -z "$repo" ] || [ "$repo" = "<none>" ] && continue
    [ "$tag" = "<none>" ] && continue

    base="${repo##*/}"
    match=0
    for r in "${REPOS[@]}"; do [ "$r" = "$base" ] && match=1 && break; done
    [ "$match" -eq 1 ] || continue

    if is_kept "$tag"; then
        echo -e "${GREEN}keep${NC}    ${repo}:${tag}"
        kept_names=$((kept_names + 1))
        continue
    fi

    if in_use "$id"; then
        echo -e "${YELLOW}in use${NC}  ${repo}:${tag} (container references ${id:0:12}, not removed)"
        skipped=$((skipped + 1))
        continue
    fi

    if [ "$DRY_RUN" -eq 1 ]; then
        echo "would rm ${repo}:${tag} (${id:0:12})"
        removed=$((removed + 1))
        continue
    fi

    if docker rmi "${repo}:${tag}" >/dev/null 2>&1; then
        echo -e "${RED}rm${NC}      ${repo}:${tag} (${id:0:12})"
        removed=$((removed + 1))
    else
        echo -e "${YELLOW}failed${NC}  ${repo}:${tag} (${id:0:12})"
        skipped=$((skipped + 1))
    fi
done < <(docker images --format '{{.Repository}}\t{{.Tag}}\t{{.ID}}' --no-trunc)

if [ "$PRUNE" -eq 1 ] && [ "$DRY_RUN" -eq 0 ]; then
    echo -e "${GREEN}--- docker image prune (dangling) ---${NC}"
    docker image prune -f
fi

verb=removed
[ "$DRY_RUN" -eq 1 ] && verb=would-remove
echo -e "${GREEN}=== ${verb} ${removed} tag(s); kept ${kept_names}; skipped ${skipped} ===${NC}"
