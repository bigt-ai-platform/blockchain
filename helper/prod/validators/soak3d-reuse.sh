#!/usr/bin/env bash
# soak3d-reuse.sh — kept for existing runbooks. The implementation now lives in
# the single soak.sh driver; this runs the 72h profile on an already-up mesh.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
exec env SOAK_MODE=3d-reuse "$DIR/soak.sh" "$@"
