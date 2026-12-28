#!/usr/bin/env bash
# Print the L0 genesis hash the current build creates under GENESIS_VALIDATORS
# and L0_GENESIS_CSV (optional). Used by prod.sh reset preflight and by the
# runbook's go/no-go gate. Build the jar from the deployed commit first:
#   mvn -q package -DskipTests -am -pl layer0-server
#
# Provenance: the predictor runs from the local layer0-server exec jar. When
# IMAGE_TAG is set, the jar version must match that tag (the image and the jar
# must come from the same commit); set L0_GENESIS_ALLOW_JAR_MISMATCH=true only
# for a deliberate different-jar run. The unpacked class cache is keyed by the
# jar's SHA-256, so rebuilding a jar with the same file name refreshes it.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JAR="${L0_EXEC_JAR:-}"
if [ -z "${JAR}" ]; then
    JAR="$(ls "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
fi
[ -n "${JAR}" ] || { echo "genesis-hash: no layer0-server exec jar (run: mvn -q package -DskipTests -am -pl layer0-server)" >&2; exit 2; }
[ -f "${JAR}" ] || { echo "genesis-hash: layer0-server exec jar not found: ${JAR}" >&2; exit 2; }

jar_version() { # $1=jar → packaged version (empty when unknown)
    local jar="$1" base ver
    base="$(basename "$jar")"
    case "$base" in
        layer0-server-*-exec.jar)
            ver="${base#layer0-server-}"
            printf '%s' "${ver%-exec.jar}"
            return 0 ;;
    esac
    unzip -p "$jar" META-INF/maven/net.bigtai/layer0-server/pom.properties 2>/dev/null \
        | sed -n 's/^version=//p' | head -n 1 | tr -d '\r'
}

if [ -n "${IMAGE_TAG:-}" ]; then
    TAG_VERSION="${IMAGE_TAG%%@*}"
    TAG_VERSION="${TAG_VERSION#v}"
    JAR_VERSION="$(jar_version "${JAR}" || true)"
    if [ -z "${JAR_VERSION}" ] || [ "${JAR_VERSION}" != "${TAG_VERSION}" ]; then
        if [ "${L0_GENESIS_ALLOW_JAR_MISMATCH:-false}" = "true" ]; then
            echo "genesis-hash: WARN predictor jar version '${JAR_VERSION:-unknown}' != IMAGE_TAG=${IMAGE_TAG} (L0_GENESIS_ALLOW_JAR_MISMATCH=true)" >&2
        else
            echo "genesis-hash: predictor jar version '${JAR_VERSION:-unknown}' does not match IMAGE_TAG=${IMAGE_TAG} — build the incoming image's commit (mvn -q package -DskipTests -am -pl layer0-server) or set L0_GENESIS_ALLOW_JAR_MISMATCH=true if the mismatch is deliberate" >&2
            exit 2
        fi
    fi
fi

CACHE="${TMPDIR:-/tmp}/bigtangle-genesis-payout/cp-$(basename "${JAR}" .jar)"
JAR_SHA256="$(sha256sum "${JAR}" | awk '{print $1}')"
if [ ! -f "${CACHE}/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class" ] \
    || [ "$(cat "${CACHE}/.jar-sha256" 2>/dev/null || true)" != "${JAR_SHA256}" ]; then
    rm -rf "${CACHE}" && mkdir -p "$(dirname "${CACHE}")"
    unzip -q "${JAR}" -d "${CACHE}"
    printf '%s\n' "${JAR_SHA256}" > "${CACHE}/.jar-sha256"
fi
CP="${CACHE}/BOOT-INF/classes:${CACHE}/BOOT-INF/lib/*"
CSV="${L0_GENESIS_CSV:-${GENESIS_CSV:-}}"
if [ -n "${CSV}" ]; then
    [ -f "${CSV}" ] || { echo "genesis-hash: L0_GENESIS_CSV not found: ${CSV}" >&2; exit 2; }
    L0_GENESIS_CSV="${CSV}" GENESIS_VALIDATORS="${GENESIS_VALIDATORS:-}" \
        java -Dbigtangle.genesis.csv="${CSV}" -cp "${CP}" net.bigtai.layer0.server.tools.GenesisHashTool
else
    env -u BIGT_AI_GENESIS_CSV -u BIGTANGLE_GENESIS_CSV -u L0_GENESIS_CSV \
        GENESIS_VALIDATORS="${GENESIS_VALIDATORS:-}" java -cp "${CP}" net.bigtai.layer0.server.tools.GenesisHashTool
fi
