#!/usr/bin/env bash
# soak3d.sh — kept for existing runbooks. The implementation now lives in the
# single soak.sh driver; this provisions a fresh mesh and runs the 72h profile.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
exec env SOAK_MODE=3d "$DIR/soak.sh" "$@"
