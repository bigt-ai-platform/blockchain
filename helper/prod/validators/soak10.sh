#!/usr/bin/env bash
# soak10.sh — kept for existing runbooks. The implementation now lives in the
# single soak.sh driver; this is the 10-minute cadence load + attack profile.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
exec env SOAK_MODE=attack "$DIR/soak.sh" "$@"
