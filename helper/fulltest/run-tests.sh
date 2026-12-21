#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'

log()   { echo -e "${GREEN}[OK]${NC} $1"; }
fail()  { echo -e "${RED}[FAIL]${NC} $1"; exit 1; }
info()  { echo -e "${YELLOW}[INFO]${NC} $1"; }

# The staging compose files run the fresh-reset matrix (G5 active from
# genesis). A seedless fresh chain cannot author its first beacon, so fail here
# instead of waiting for servers that (correctly) refuse to start.
if [ -z "${L0_GENESIS_VALIDATORS:-}" ]; then
    # The committed harness identities: three deterministic beacon duties and
    # the shared bootstrap list (part of the genesis hash). Exported for the
    # health-gate checks; the compose services read the same files via
    # env_file, so a plain `docker compose up` is self-contained too.
    # shellcheck disable=SC1091
    . "${SCRIPT_DIR}/validators.env"
    export L0_GENESIS_VALIDATORS
fi
[ -n "${L0_GENESIS_VALIDATORS:-}" ] \
    || fail "L0_GENESIS_VALIDATORS is empty and ${SCRIPT_DIR}/validators.env has no list"

# Never leave nodes, postgres, Kafka or the Kafka network behind on failure: a
# stale mesh owns the API/DB ports and the next run races it on the same
# database. Local Kafka is a detached container (not a compose service), so it
# must be removed explicitly BEFORE compose down: while it is attached to the
# compose network, compose cannot remove that network either.
cleanup() {
    if [ "${KAFKA_LOCAL_STARTED:-0}" = "1" ] && declare -F kafka_local_stop >/dev/null 2>&1; then
        kafka_local_stop
    fi
    docker compose -f "$SCRIPT_DIR/docker-compose.l0-test.yml" down -v --remove-orphans \
        >/dev/null 2>&1 || true
}
trap cleanup EXIT

# Use Java 25 if available
if [ -x /home/jcui/.local/java-25/bin/java ]; then
    export JAVA_HOME=/home/jcui/.local/java-25
    export PATH=$JAVA_HOME/bin:$PATH
fi

# testall.sh calls this directly, so the image must not be a manual
# prerequisite. Build it from the local tree when it is absent; an existing
# image is kept (rebuild explicitly with L0_IMAGE=<tag> or docker build).
L0_IMAGE="${L0_IMAGE:-ghcr.io/bigt-ai-platform/layer0-server}"
export L0_IMAGE
if ! docker image inspect "$L0_IMAGE" >/dev/null 2>&1; then
    info "L0 image ${L0_IMAGE} not found; building it..."
    if ! ls "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar >/dev/null 2>&1; then
        info "Building the layer0-server executable jar..."
        mvn -q -DskipTests package -pl layer0-server -am -f "${ROOT}/pom.xml" \
            || fail "layer0-server build failed"
    fi
    VERSION="$(mvn -q -f "${ROOT}/pom.xml" help:evaluate -Dexpression=project.version -DforceStdout)"
    [ -n "$VERSION" ] || fail "cannot resolve the project version"
    docker build --build-arg BIG_AI_VERSION="$VERSION" -t "$L0_IMAGE" \
        -f "${ROOT}/helper/bigt-ai/Dockerfile" "${ROOT}" \
        || fail "cannot build ${L0_IMAGE}"
    log "built ${L0_IMAGE} (version ${VERSION})"
fi

info "Starting L0 Docker network..."
# Clean up a previous failed/aborted run first: `up -d` would otherwise restart
# an exited container that still points at the old image/config.
docker compose -f "$SCRIPT_DIR/docker-compose.l0-test.yml" down -v --remove-orphans 2>/dev/null || true
# Kafka streams for the test net (KAFKA_STREAMS=0 keeps the old streams-off
# behavior). The broker is provisioned like testnodes.sh does — local docker,
# hermetic topics — and attached to the compose network so the servers reach
# it as <container>:9094 (host tools use localhost:<port>).
KAFKA_STREAMS="${KAFKA_STREAMS:-1}"
BOOTSTRAP_HOST=""
if [ "$KAFKA_STREAMS" = "1" ]; then
    export RUNKAFKASTREAM=true
    export KAFKA_CONTAINER="${KAFKA_CONTAINER:-l0-test-kafka}"
    export KAFKA_HOST_PORT="${KAFKA_HOST_PORT:-9192}"
    export BOOT_STRAP_SERVERS="${KAFKA_CONTAINER}:9094"
fi
# Create the network/containers (but do not start them) so the broker can be
# provisioned on the compose network BEFORE the servers boot and look for it.
docker compose -f "$SCRIPT_DIR/docker-compose.l0-test.yml" create

if [ "$KAFKA_STREAMS" = "1" ]; then
    info "Provisioning local Kafka for the test net..."
    # shellcheck disable=SC1091
    source "${ROOT}/helper/kafka-local.sh"
    export KAFKA_NETWORK
    KAFKA_NETWORK="$(docker network ls --format '{{.Name}}' | grep -E '(^|_)l0-test-net$' | head -1)"
    [ -n "$KAFKA_NETWORK" ] || { echo "l0-test-net not found" >&2; exit 1; }
    export KAFKA_CHAINS="${KAFKA_CHAINS:-L0}" KAFKA_FRESH_TOPICS=1
    kafka_local_ensure || fail "local kafka broker failed"
    kafka_local_topics || fail "local kafka topics failed"
    BOOTSTRAP_HOST="$(kafka_local_bootstrap_host)"
    log "test net streams via ${BOOT_STRAP_SERVERS} (host tests: ${BOOTSTRAP_HOST})"
fi

docker compose -f "$SCRIPT_DIR/docker-compose.l0-test.yml" up -d

# The host test JVM must NOT share a database with the running nodes: with
# genesis-validator seeds the nodes hold stake rows and drive their own chain,
# and a test that asserts its own active set then sees the nodes' identities.
# Give the suite its own database on the same server.
info "Resetting the host-test database ${L0_TEST_DB_NAME:-layer0_selftest}..."
docker exec l0-pg-0 psql -U root -d postgres -c \
  "DROP DATABASE IF EXISTS ${L0_TEST_DB_NAME:-layer0_selftest} WITH (FORCE);" >/dev/null
docker exec l0-pg-0 psql -U root -d postgres -c \
  "CREATE DATABASE ${L0_TEST_DB_NAME:-layer0_selftest}" >/dev/null

info "Waiting for L0 server nodes to be healthy..."
SERVER_PORTS=(8081 8082 8083 8084 8085)
for port in "${SERVER_PORTS[@]}"; do
  for i in $(seq 1 60); do
    if curl -sf "http://localhost:$port/" >/dev/null 2>&1; then
      log "server :${port} ready"
      break
    fi
    if [ "$i" -eq 60 ]; then
      docker logs --tail=30 "l0-svr-0" 2>/dev/null || true
      fail "server :${port} not ready after 180s"
    fi
    sleep 3
  done
done

info "Using Java: $(java -version 2>&1 | head -1)"
info "Running integration tests..."

cd "$ROOT"

# Install core modules locally first, then run tests
# (avoids stale .m2 cache issues with compiled MinIO references)
mvn install -DskipTests -pl bigt-ai-core,bigt-ai-servercore,bigt-ai-bridge -am -q

# Run the standard integration test suite against the Docker network. The
# test JVM is a HOST process: use the broker's published listener
# (localhost:<port>), not the compose-network name the servers use.
# The node bootstrap list must NOT reach the test JVM: a fresh store created
# by a test would be seeded with the nodes' identities, and slot elections in
# the test would pick keys the test does not hold. The compose services already
# read it from env_file, so drop it from the child environment.
BOOT_STRAP_SERVERS="${BOOTSTRAP_HOST}" \
  env -u L0_GENESIS_VALIDATORS -u GENESIS_VALIDATORS \
  mvn test -pl layer0-server -q \
  -DDB_HOSTNAME=localhost \
  -DDB_PORT="${L0_TEST_DB_PORT:-55432}" \
  -DDB_USERNAME=root \
  -DDB_PASSWORD=test1234 \
  -DDB_NAME="${L0_TEST_DB_NAME:-layer0_selftest}" \
  -Dkafka.bootstrapServers="${BOOTSTRAP_HOST}" \
  "$@"

log "All tests passed."

log "Done."
