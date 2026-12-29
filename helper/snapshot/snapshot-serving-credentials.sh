#!/usr/bin/env bash
# Operator-only wrapper for net.bigtai.server.service.SnapshotServingCredentialTool.
# Never invoked by node startup. Run `mvn -q -DskipTests package -am -pl
# bigt-ai-core,bigt-ai-servercore` first so target/classes are current.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ ! -d "$ROOT/bigt-ai-servercore/target/classes" || ! -d "$ROOT/bigt-ai-core/target/classes" ]]; then
  echo "snapshot serving credential wrapper: build first with" >&2
  echo "  mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore" >&2
  exit 2
fi

CP_FILE="$ROOT/bigt-ai-servercore/target/snapshot-tool.classpath"
if [[ ! -s "$CP_FILE" ]]; then
  (cd "$ROOT" && mvn -q -pl bigt-ai-servercore dependency:build-classpath \
    -Dmdep.outputFile="$CP_FILE")
fi

CP="$ROOT/bigt-ai-servercore/target/classes:$ROOT/bigt-ai-core/target/classes:$(cat "$CP_FILE")"
exec java ${JAVA_OPTS:-} -cp "$CP" \
  net.bigtai.server.service.SnapshotServingCredentialTool "$@"
