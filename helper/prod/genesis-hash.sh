#!/usr/bin/env bash
# Print the L0 genesis hash the current build creates under GENESIS_VALIDATORS
# and L0_GENESIS_CSV (optional). Used by prod.sh reset preflight and by the
# runbook's go/no-go gate. Build the jar from the deployed commit first:
#   mvn -q package -DskipTests -am -pl layer0-server
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JAR="${L0_EXEC_JAR:-}"
if [ -z "${JAR}" ]; then
    JAR="$(ls "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
fi
[ -n "${JAR}" ] || { echo "genesis-hash: no layer0-server exec jar (run: mvn -q package -DskipTests -am -pl layer0-server)" >&2; exit 2; }
[ -f "${JAR}" ] || { echo "genesis-hash: layer0-server exec jar not found: ${JAR}" >&2; exit 2; }
CACHE="${TMPDIR:-/tmp}/bigtangle-genesis-payout/cp-$(basename "${JAR}" .jar)"
if [ ! -f "${CACHE}/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class" ]; then
    rm -rf "${CACHE}" && mkdir -p "$(dirname "${CACHE}")"
    unzip -q "${JAR}" -d "${CACHE}"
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
