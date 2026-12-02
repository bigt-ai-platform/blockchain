#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# Use Java 25 if available
if [ -x /home/jcui/.local/java-25/bin/java ]; then
    export JAVA_HOME=/home/jcui/.local/java-25
    export PATH=$JAVA_HOME/bin:$PATH
fi

PG_PORT=5432
COMPOSE_FILE="$ROOT/helper/docker-compose-base.yml"

cleanup() {
    echo "=== Shutting down Docker PostgreSQL ==="
    docker compose -f "$COMPOSE_FILE" down -v 2>/dev/null || true
    echo "=== Cleanup done ==="
}
trap cleanup EXIT INT TERM

echo "=== Starting Docker PostgreSQL ==="
docker compose -f "$COMPOSE_FILE" down -v 2>/dev/null || true
docker compose -f "$COMPOSE_FILE" up -d || {
    echo "WARNING: docker compose up failed, trying docker start"
    docker start test-bigtai-postgres 2>/dev/null || true
}

echo "=== Waiting for PostgreSQL to be healthy ==="
for i in $(seq 1 30); do
    if docker exec test-bigtai-postgres pg_isready -U root -d info >/dev/null 2>&1; then
        echo "PostgreSQL ready"
        break
    fi
    if [ "$i" -eq 30 ]; then
        echo "PostgreSQL not ready after 90s"
        docker compose -f "$COMPOSE_FILE" logs
        exit 1
    fi
    sleep 3
done

echo "=== Recreating databases ==="
for db in info_nft info_order info_contract info_payment info_social; do
    docker exec test-bigtai-postgres psql -U root -d postgres -c "DROP DATABASE IF EXISTS $db;" 2>/dev/null || true
    docker exec test-bigtai-postgres psql -U root -d postgres -c "CREATE DATABASE $db;" 2>/dev/null || true
done

JVM_ARGS=(-DargLine="-Xmx512m --add-exports java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/java.lang=ALL-UNNAMED")
FORK_ARGS=(-Dsurefire.forkCount=1)
DB_ARGS="-DDB_HOSTNAME=localhost -DDB_PORT=$PG_PORT -DDB_USERNAME=root -DDB_PASSWORD=test1234"

echo "=== Building modules ==="
mvn install -DskipTests -q -f "$ROOT/pom.xml" -am \
  -pl l1-contract-server,l1-order-server,l1-social-server,l1-payment-server 2>&1 | tail -1
echo "=== Modules built ==="

EXIT_CODE=0

echo "=== Running Contract tests ==="
mvn test -pl l1-contract-server -q -f "$ROOT/pom.xml" "${JVM_ARGS[@]}" "${FORK_ARGS[@]}" \
  -Dsurefire.failIfNoSpecifiedTests=false $DB_ARGS -DDB_NAME=info_contract || { echo "Contract tests FAILED"; EXIT_CODE=1; }

echo "=== Running Order tests ==="
mvn test -pl l1-order-server -q -f "$ROOT/pom.xml" "${JVM_ARGS[@]}" "${FORK_ARGS[@]}" \
  -Dsurefire.failIfNoSpecifiedTests=false $DB_ARGS -DDB_NAME=info_order || { echo "Order tests FAILED"; EXIT_CODE=1; }

echo "=== Running Payment tests ==="
mvn test -pl l1-payment-server -q -f "$ROOT/pom.xml" "${JVM_ARGS[@]}" "${FORK_ARGS[@]}" \
  -Dsurefire.failIfNoSpecifiedTests=false $DB_ARGS -DDB_NAME=info_payment || { echo "Payment tests FAILED"; EXIT_CODE=1; }

echo "=== Running Social tests ==="
mvn test -pl l1-social-server -q -f "$ROOT/pom.xml" "${JVM_ARGS[@]}" "${FORK_ARGS[@]}" \
  -Dsurefire.failIfNoSpecifiedTests=false $DB_ARGS -DDB_NAME=info_social || { echo "Social tests FAILED"; EXIT_CODE=1; }

if [ "$EXIT_CODE" -eq 0 ]; then
    echo "=== All L1 tests passed ==="
else
    echo "=== Some L1 tests FAILED ==="
fi
exit $EXIT_CODE
