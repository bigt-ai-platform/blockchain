#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; CYAN='\033[0;36m'; NC='\033[0m'
log()    { echo -e "${GREEN}[OK]${NC} $1"; }
warn()   { echo -e "${YELLOW}[WARN]${NC} $1"; }
fail()   { echo -e "${RED}[FAIL]${NC} $1"; exit 1; }
info()   { echo -e "${CYAN}[INFO]${NC} $1"; }
header() { echo -e "\n${CYAN}════════════════════════════════════════════${NC}"; echo -e "${CYAN}  $1${NC}"; echo -e "${CYAN}════════════════════════════════════════════${NC}"; }

# ── Config ────────────────────────────────────────────────────────────────
VERSION_ARG=""
BUMP="patch"
MODULE=""
PUSH=true
GIT_TAG=false
DRY_RUN=false
CLEANUP=true

usage() {
    echo "Usage: $0 [bump-type] [options]"
    echo ""
    echo "  bump-type   patch (default) | minor | major   semver component to increment"
    echo ""
    echo "Options:"
    echo "  -v, --version X.Y.Z   Set an explicit version instead of auto-bumping"
    echo "  -m, --module NAME     Only build/push one module (e.g. layer0-server)"
    echo "      --no-push         Build docker images locally but do not push"
    echo "  -g, --git-tag         Commit the version bump and create annotated git tag v<version>"
    echo "      --no-cleanup        Skip post-release cleanup (default: prune old versions,"
    echo "                          keeping the newest KEEP_VERSIONS)"
    echo "      --dry-run         Print what would change without modifying anything"
    echo "  -h, --help            Show this help"
    echo ""
    echo "Environment: REGISTRY (ghcr.io), OWNER (bigt-ai-platform), GITHUB_TOKEN,"
    echo "             KEEP_VERSIONS (2): newest X.Y.Z releases retained (git tags,"
    echo "             GHCR versions); the version just built is always retained."
    echo "             Local docker images keep ONLY :latest (the built tag too with"
    echo "             --no-push); KEEP_LOCAL_VERSIONS=1 restores the old behaviour,"
    echo "             PRUNE_DANGLING_IMAGES=1 also drops untagged layers."
    echo "             Remote cleanup runs only when pushing."
    echo ""
    echo "Example: $0 minor          # 0.6.0 -> 0.7.0, build & push images"
    echo "         $0 -v 0.6.1 -m layer0-server"
    exit 0
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        patch|minor|major) BUMP="$1"; shift ;;
        -v|--version)      VERSION_ARG="$2"; shift 2 ;;
        -m|--module)       MODULE="$2"; shift 2 ;;
        --no-push)         PUSH=false; shift ;;
        -g|--git-tag)      GIT_TAG=true; shift ;;
        --no-cleanup)      CLEANUP=false; shift ;;
        --dry-run)         DRY_RUN=true; shift ;;
        -h|--help)         usage ;;
        *)                 echo "Unknown option: $1"; usage ;;
    esac
done

KEEP_VERSIONS="${KEEP_VERSIONS:-2}"
[[ "$KEEP_VERSIONS" =~ ^[1-9][0-9]*$ ]] || fail "Invalid KEEP_VERSIONS: $KEEP_VERSIONS (expected positive integer)"

# ── Read current version from the root pom ────────────────────────────────
read_version() {
    awk '/<artifactId>bigtangle<\/artifactId>/{f=1} f && /<version>[0-9]+\.[0-9]+\.[0-9]+<\/version>/{gsub(/.*<version>|<\/version>.*/, ""); print; exit}' pom.xml
}

semver_valid() { [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; }

compute_version() {
    local v="$1" bump="$2"
    local IFS='.'; read -ra parts <<< "$v"
    local major="${parts[0]}" minor="${parts[1]}" patch="${parts[2]}"
    case "$bump" in
        major) major=$((major+1)); minor=0; patch=0 ;;
        minor) minor=$((minor+1)); patch=0 ;;
        patch) patch=$((patch+1)) ;;
    esac
    echo "$major.$minor.$patch"
}

CUR="$(read_version)"
[[ -n "$CUR" ]] || fail "Could not determine current version from pom.xml"

if [[ -n "$VERSION_ARG" ]]; then
    semver_valid "$VERSION_ARG" || fail "Invalid version: $VERSION_ARG (expected X.Y.Z)"
    NEW="$VERSION_ARG"
    [[ "$NEW" != "$CUR" ]] || fail "New version equals current version ($CUR)"
else
    NEW="$(compute_version "$CUR" "$BUMP")"
fi

log "Version: $CUR -> $NEW"

# ── Files that embed the version ──────────────────────────────────────────
# All pom.xml + Dockerfile under version control, plus helper/deploy.sh.
mapfile -t FILES < <(git ls-files | grep -E '(pom\.xml|Dockerfile)$')
FILES+=("helper/deploy.sh")

changed=()
for f in "${FILES[@]}"; do
    if grep -q "$CUR" "$f"; then
        changed+=("$f")
    fi
done

if [[ "${#changed[@]}" -eq 0 ]]; then
    fail "No files reference version $CUR to update"
fi

info "Files to update (${#changed[@]}):"
printf '  %s\n' "${changed[@]}"

# ── Apply version bump ────────────────────────────────────────────────────
header "Bumping version to $NEW"
if [[ "$DRY_RUN" = true ]]; then
    info "Dry run — files untouched (would update ${#changed[@]} files)"
else
    for f in "${changed[@]}"; do
        perl -pi -e "s/\Q$CUR\E/$NEW/g" "$f"
    done
    log "Updated ${#changed[@]} files"
    info "Changed files:"
    git diff --stat -- "${changed[@]}"
fi

# ── Optional commit + git tag ─────────────────────────────────────────────
if [[ "$GIT_TAG" = true ]]; then
    header "Committing and tagging v$NEW"
    if [[ "$DRY_RUN" = true ]]; then
        info "Dry run — would commit the bump and create annotated tag v$NEW"
    else
        if ! git diff --quiet; then
            git add -A
            git commit -m "release: bump version to $NEW"
            log "Committed version bump"
        else
            warn "No changes to commit (version files already committed)"
        fi
        if git rev-parse "v$NEW" >/dev/null 2>&1; then
            warn "Tag v$NEW already exists; skipping tag creation"
        else
            git tag -a "v$NEW" -m "Release v$NEW"
            log "Created annotated tag v$NEW"
        fi
    fi
fi

# ── Build and publish docker images ───────────────────────────────────────
header "Building docker images"
DEPLOY_ARGS=()
[[ "$PUSH" = true ]] && DEPLOY_ARGS+=("-p")
[[ -n "$MODULE" ]] && DEPLOY_ARGS+=("-m" "$MODULE")

if [[ "$DRY_RUN" != true ]]; then
    TAG="$NEW" "${ROOT}/helper/deploy.sh" "${DEPLOY_ARGS[@]}"
else
    info "Dry run — deploy skipped"
fi

if [[ "$PUSH" = true ]]; then
    log "Done. Version $NEW built and pushed: ${REGISTRY:-ghcr.io}/${OWNER:-bigt-ai-platform}/<module>:$NEW (+ :latest)"
else
    log "Done. Version $NEW built locally (not pushed): ${REGISTRY:-ghcr.io}/${OWNER:-bigt-ai-platform}/<module>:$NEW"
fi

# ── Retain newest versions, delete the rest ───────────────────────────────
# Keeps the KEEP_VERSIONS newest X.Y.Z releases (the version just built is
# always retained) and deletes older ones:
#   git tags vX.Y.Z ... local always; origin only when pushing
#   local images ...... only :latest (built tag too with --no-push); scoped to
#                        -m MODULE when set; KEEP_LOCAL_VERSIONS=1 opts out
#   GHCR versions ..... only when pushing (needs gh + packages scope)
# Preview everything with --dry-run; opt out with --no-cleanup.
if [[ "$CLEANUP" = true ]]; then
    header "Cleaning up old versions (keep newest $KEEP_VERSIONS, always keep $NEW)"
    DRY_PREFIX=""; [[ "$DRY_RUN" = true ]] && DRY_PREFIX="Dry run — would delete "

    # --- git tags ---
    mapfile -t ALL_VERS < <(git tag --list | sed -n 's/^v\([0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\)$/\1/p' | sort -V -u || true)
    if [[ "${#ALL_VERS[@]}" -eq 0 ]]; then
        info "No version tags found."
    else
        KEEP_VERS="$(printf '%s\n' "${ALL_VERS[@]}" "$NEW" | sort -V -u | tail -n "$KEEP_VERSIONS"; echo "$NEW")"
        for t in "${ALL_VERS[@]}"; do
            grep -qxF "$t" <<< "$KEEP_VERS" && continue
            if [[ "$DRY_RUN" = true ]]; then
                info "${DRY_PREFIX}git tag v$t (local + origin)"
                continue
            fi
            log "Deleting git tag v$t (local)"
            git tag -d "v$t" >/dev/null
            if [[ "$PUSH" = true ]] && git ls-remote --tags origin "v$t" 2>/dev/null | grep -q .; then
                log "Deleting git tag v$t (origin)"
                git push origin ":refs/tags/v$t" >/dev/null 2>&1 \
                    || warn "Could not delete remote tag v$t"
            fi
        done
    fi

    # --- module scope for image cleanup (mirrors helper/deploy.sh) ---
    CLEAN_MODULES=()
    if [[ -n "$MODULE" ]]; then
        CLEAN_MODULES=("$MODULE")
    else
        CLEAN_MODULES=(layer0-server l1-pai-server l1-order-server l1-nft-server
            l1-payment-server l1-contract-server l1-evm-server l1-social-server
            l1-prediction-server notify-worker)
    fi
    CREG="${REGISTRY:-ghcr.io}"
    COWN="${OWNER:-bigt-ai-platform}"

    # --- local docker images (only :latest, plus the built tag when --no-push) ---
    if [[ "${KEEP_LOCAL_VERSIONS:-0}" = "1" ]]; then
        info "KEEP_LOCAL_VERSIONS=1 — keeping local version tags"
    elif ! command -v docker >/dev/null 2>&1; then
        warn "docker not found — skipping local image cleanup"
    else
        KEEP_IMG_ARGS=()
        [[ "$DRY_RUN" = true ]] && KEEP_IMG_ARGS+=(--dry-run)
        [[ "${PRUNE_DANGLING_IMAGES:-0}" = "1" ]] && KEEP_IMG_ARGS+=(--prune)
        # With --no-push the freshly built numeric tag is the only artifact
        # (nothing went to GHCR), so keep it alongside :latest.
        KEEP_IMG_TAGS="latest"
        [[ "$PUSH" != true ]] && KEEP_IMG_TAGS="latest,$NEW"
        KEEP_TAGS="$KEEP_IMG_TAGS" "$ROOT/helper/docker-keep-latest.sh" \
            ${KEEP_IMG_ARGS[@]+"${KEEP_IMG_ARGS[@]}"} "${CLEAN_MODULES[@]}" \
            || warn "local image cleanup failed (non-fatal)"
    fi

    # --- GHCR package versions (remote, newest KEEP_VERSIONS numeric tags kept) ---
    if [[ "$PUSH" != true ]]; then
        info "Skipping GHCR cleanup (--no-push leaves the registry untouched)"
    elif ! command -v gh >/dev/null 2>&1; then
        warn "gh CLI not found — skipping GHCR cleanup"
    elif ! command -v python3 >/dev/null 2>&1; then
        warn "python3 not found — skipping GHCR cleanup"
    else
        for m in "${CLEAN_MODULES[@]}"; do
            DEL_IDS="$(gh api "orgs/$COWN/packages/container/$m/versions?per_page=100" 2>/dev/null \
                | KEEP_VERSIONS="$KEEP_VERSIONS" NEW_VERSION="$NEW" python3 -c '
import sys, json, os, re
keep_n = int(os.environ.get("KEEP_VERSIONS", "2"))
new = os.environ.get("NEW_VERSION", "")
try:
    versions = json.load(sys.stdin)
except Exception:
    sys.exit(0)
num = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")
alltags = set()
vtags = []
for v in versions:
    try:
        tags = v.get("metadata", {}).get("container", {}).get("tags") or []
    except Exception:
        tags = []
    nt = sorted({t for t in tags if t and num.fullmatch(t)})
    if nt:
        vtags.append((v.get("id"), nt))
        alltags.update(nt)
keep = set(sorted(alltags, key=lambda s: [int(x) for x in s.split(".")])[-keep_n:])
if new:
    keep.add(new)
for vid, nt in vtags:
    if vid is not None and not (set(nt) & keep):
        print(vid)
' || true)"
            if [[ -z "${DEL_IDS:-}" ]]; then
                info "$m: no GHCR versions to delete"
                continue
            fi
            for vid in $DEL_IDS; do
                if [[ "$DRY_RUN" = true ]]; then
                    info "${DRY_PREFIX}GHCR $m version id $vid"
                    continue
                fi
                log "Deleting GHCR $m version id $vid"
                gh api -X DELETE "orgs/$COWN/packages/container/$m/versions/$vid" >/dev/null 2>&1 \
                    || warn "Could not delete $m version $vid (needs packages:delete scope?)"
            done
        done
    fi
    [[ "$DRY_RUN" = true ]] && info "Dry run — nothing was deleted."
fi

if [[ "$GIT_TAG" = true ]]; then
    info "Git tag v$NEW is local only. Push it with: git push origin v$NEW"
fi
