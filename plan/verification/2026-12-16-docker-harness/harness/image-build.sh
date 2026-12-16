#!/bin/sh
# Build the minimal base image used when the host cannot map subordinate UIDs.
# The image rootfs contains the layer0-server executable jar and directory
# symlinks; /usr and /etc are bind-mounted read-only by the compose override so
# the host Java 25 and CA configuration are available inside the container.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
JAR="${L0_EXEC_JAR:-$(ls -t "$ROOT"/layer0-server/target/layer0-server-*-exec.jar | head -1)}"
WORK="${WORK:-/tmp/opencode}"
mkdir -p "$WORK/imageroot"/{app,usr,etc,tmp,root,proc,dev,sys,var,run,home,logs}
cp "$JAR" "$WORK/imageroot/app/app.jar"
ln -sfn usr/bin "$WORK/imageroot/bin"
ln -sfn usr/sbin "$WORK/imageroot/sbin"
ln -sfn usr/lib "$WORK/imageroot/lib"
ln -sfn usr/lib64 "$WORK/imageroot/lib64"
chmod 1777 "$WORK/imageroot/tmp"
(cd "$WORK/imageroot" && tar --numeric-owner --owner=0 --group=0 -cf "$WORK/l0base.tar" .)
DOCKER_HOST="${DOCKER_HOST:-unix:///tmp/opencode/docker.sock}" docker import \
  --change 'ENTRYPOINT ["/bin/sh","-c","java ${JAVA_OPTS} --add-exports java.base/sun.nio.ch=ALL-UNNAMED -jar /app/app.jar"]' \
  "$WORK/l0base.tar" local/l0base:latest
for tag in ghcr.io/bigt-ai-platform/layer0-server \
           layer0-server:review-2026-12-03b \
           layer0-server:review-2026-12-09; do
  DOCKER_HOST="${DOCKER_HOST:-unix:///tmp/opencode/docker.sock}" docker tag local/l0base:latest "$tag"
done
