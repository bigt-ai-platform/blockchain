#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

SPECIFIC_TEST="${1:-}"
if [ -n "$SPECIFIC_TEST" ]; then
    TEST_ARG="-Dtest=${SPECIFIC_TEST}"
    echo "=== Running only ${SPECIFIC_TEST} in bigt-ai-servercore ==="
else
    TEST_ARG=""
fi

if [ -z "${JAVA_HOME:-}" ] && [ -x /home/jcui/.local/java-25/bin/java ]; then
    export JAVA_HOME=/home/jcui/.local/java-25
    export PATH=$JAVA_HOME/bin:$PATH
fi

# ML-DSA-87 is the only mandatory PQ scheme (genesis is ML-DSA-only). The
# dual-suite activation height was removed in the 2026-12-02 re-cut; SLH-DSA is
# an optional backstop whose signature is verified only when present, so there
# is no DUAL_H mode to select.
ARG_LINE="-Xmx512m --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED"
JVM_ARGS=(-DargLine="${ARG_LINE}")
FORK_ARGS=(-Dsurefire.forkCount=1)

# Local Kafka for the suite (same provisioning as testnodes.sh). The broker is
# always present so Kafka-capable tests have one; streams stay OFF by default
# (server default) because 100+ ITs sharing stream threads is flaky — set
# KAFKA_STREAMS=1 to opt the whole suite into streams-on.
# shellcheck disable=SC1091
source "${ROOT}/helper/kafka-local.sh"
export KAFKA_CONTAINER="${KAFKA_CONTAINER:-l0-unit-kafka}"
export KAFKA_HOST_PORT="${KAFKA_HOST_PORT:-9492}"
export KAFKA_CHAINS="${KAFKA_CHAINS:-L0}" KAFKA_FRESH_TOPICS=1
kafka_local_ensure || { echo "local kafka broker failed" >&2; exit 1; }
kafka_local_topics || { echo "local kafka topics failed" >&2; exit 1; }
# The unit broker is a detached container; remove it when this run ends so it
# does not leak across suites (the helper exposes ownership via
# KAFKA_LOCAL_STARTED).
cleanup() {
    if [ "${KAFKA_LOCAL_STARTED:-0}" = "1" ] && declare -F kafka_local_stop >/dev/null 2>&1; then
        kafka_local_stop
    fi
}
trap cleanup EXIT
export BOOT_STRAP_SERVERS="localhost:${KAFKA_HOST_PORT}"
KAFKA_SUITE_ARGS=()
if [ "${KAFKA_STREAMS:-0}" = "1" ]; then
    KAFKA_SUITE_ARGS=(-Dserver.runKafkaStream=true -Dkafka.bootstrapServers="$BOOT_STRAP_SERVERS")
    echo "=== Suite streams ON via $BOOT_STRAP_SERVERS ==="
fi

echo "=== Checking L0/L1 layer boundaries ==="
"${ROOT}/helper/check-layer-deps.sh"

echo "=== Running core tests ==="
mvn test -pl bigt-ai-core -q -f "$ROOT/pom.xml" "${JVM_ARGS[@]}" "${FORK_ARGS[@]}" "${KAFKA_SUITE_ARGS[@]}"
echo "=== Core tests passed ==="

echo "=== Building servercore module ==="
mvn install -DskipTests -q -f "$ROOT/pom.xml" -am -pl bigt-ai-servercore 2>&1 | tail -1
echo "=== Build done ==="

echo "=== Running PoS consensus and mempool tests ==="
mvn test -pl bigt-ai-servercore -f "$ROOT/pom.xml" "${JVM_ARGS[@]}" "${FORK_ARGS[@]}" "${KAFKA_SUITE_ARGS[@]}" -Dsurefire.failIfNoSpecifiedTests=false $TEST_ARG
echo "=== Component tests passed ==="

# Full-network e2e. The Docker L0 network is heavier than the component suite
# (three nodes + three postgres + Kafka), so it is opt-out rather than opt-in:
# RUN_FULLTEST=0 keeps the fast component-only path. A targeted -Dtest filter
# belongs to bigt-ai-servercore, so it skips the network stage.
if [ "${RUN_FULLTEST:-1}" != "1" ]; then
    echo "=== Full network tests skipped (RUN_FULLTEST=${RUN_FULLTEST}) ==="
elif [ -n "$SPECIFIC_TEST" ]; then
    echo "=== Full network tests skipped for targeted test run (${SPECIFIC_TEST}) ==="
else
    echo "=== Running full L0 Docker network tests ==="
    # Per-commit image tag: a changed Dockerfile/jar is rebuilt instead of
    # silently reusing an older local image.
    L0_IMAGE="${L0_IMAGE:-ghcr.io/bigt-ai-platform/layer0-server:testall-$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo local)}"
    export L0_IMAGE
    "${ROOT}/helper/fulltest/run-tests.sh"
    echo "=== Full network tests passed ==="
fi
echo "=== All tests passed ==="
