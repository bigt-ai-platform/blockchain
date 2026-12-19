#!/usr/bin/env bash
# Docker CLI adapter for direct-daemon runs on this host.
# - injects the host-network compose override after the script's own -f file
# - resets the per-node host databases (test-bigtai-postgres) before `compose up`
# - maps `docker exec l0-pg-0 ...` to `docker exec test-bigtai-postgres ...`
set -euo pipefail
REAL=/usr/bin/docker
OVERRIDE="${OVERRIDE_FILE:?OVERRIDE_FILE must be set}"
RESET_DBS="${RESET_DBS:-1}"
PG_CONTAINER="${PG_CONTAINER:-test-bigtai-postgres}"
RESET_LOG="${RESET_LOG:-}"

args=("$@")
if [[ "${args[0]:-}" == "exec" && "${args[1]:-}" == "l0-pg-0" ]]; then
  exec "$REAL" exec -i "$PG_CONTAINER" "${args[@]:2}"
fi
if [[ "${args[0]:-}" == "compose" ]]; then
  out=(compose)
  inserted=0
  i=1
  while (( i < ${#args[@]} )); do
    a="${args[$i]}"
    out+=("$a")
    if [[ "$a" == "-f" && $inserted -eq 0 && $((i+1)) -lt ${#args[@]} ]]; then
      i=$((i+1))
      out+=("${args[$i]}")
      out+=("-f" "$OVERRIDE")
      inserted=1
    fi
    i=$((i+1))
  done
  is_up=0
  for a in "${args[@]}"; do
    [[ "$a" == "up" ]] && is_up=1
  done
  reset_dbs() {
    echo "reset $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    local d
    for d in layer0_0 layer0_1 layer0_2 layer0_3 layer0_4; do
      "$REAL" exec "$PG_CONTAINER" psql -U root -d postgres -v ON_ERROR_STOP=1 \
        -c "DROP DATABASE IF EXISTS $d WITH (FORCE);" \
        -c "CREATE DATABASE $d;" || return 1
      echo "recreated $d"
    done
  }
  if [[ $is_up -eq 1 && "$RESET_DBS" == "1" ]]; then
    if [[ -n "$RESET_LOG" ]]; then
      reset_dbs >> "$RESET_LOG" 2>&1 || exit 1
    else
      reset_dbs 2>&1 || exit 1
    fi
  fi
  exec "$REAL" "${out[@]}"
fi
exec "$REAL" "$@"
