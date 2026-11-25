#!/usr/bin/env bash
# check-layer-deps.sh — guard the L0/L1 core split.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
fail=0

check_absent() {
    local description="$1" pattern="$2" path="$3"
    if grep -rInE "$pattern" "$ROOT/$path" --include='*.java' >/tmp/layer-deps.$$ 2>/dev/null; then
        echo "FAIL: $description" >&2
        sed 's/^/  /' /tmp/layer-deps.$$ >&2
        fail=1
    fi
}

check_absent "layer0-server must not depend on L1 code" \
    'net\.bigtai\.l1\.' 'layer0-server/src/main/java'
check_absent "l1-order-server must not depend on the L0 runnable app" \
    'net\.bigtai\.layer0\.server\.' 'l1-order-server/src/main/java'
check_absent "servercore must not depend on L1 modules" \
    'net\.bigtai\.l1\.' 'bigt-ai-servercore/src/main/java'

if [ -d "$ROOT/bigt-ai-servercore/src/main/java/net/bigtai/server/security" ]; then
    echo "FAIL: servercore still contains the L1 security package" >&2
    fail=1
fi
if [ -d "$ROOT/l1-pai-server" ]; then
    echo "FAIL: retired l1-pai-server module is present" >&2
    fail=1
fi

rm -f /tmp/layer-deps.$$
if [ "$fail" -ne 0 ]; then
    exit 1
fi
echo "layer-dependency guard: OK"
