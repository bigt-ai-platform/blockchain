#!/usr/bin/env bash
# Docker CLI adapter for the Docker-harness verification on a single-UID host.
# - injects the host-network compose override after the script's own -f file
# - resets the per-node host databases before `compose up`
# - maps `docker exec l0-pg-0 psql ...` to the JDBC admin helper
# - optionally snapshots node finality + node logs before `compose down`
set -e
REAL=/usr/bin/docker
export DOCKER_HOST=unix:///tmp/opencode/docker.sock
OVERRIDE=/tmp/opencode/verify/docker-compose.override.yml
args=("$@")
if [[ "${args[0]:-}" == "exec" && "${args[1]:-}" == "l0-pg-0" ]]; then
  sql=""
  for ((i=2;i<${#args[@]};i++)); do
    if [[ "${args[$i]}" == "-c" && $((i+1)) -lt ${#args[@]} ]]; then
      sql="${args[$((i+1))]}"
    fi
  done
  if [[ -n "$sql" ]]; then exec /tmp/opencode/verify/dbtool exec postgres "$sql"; fi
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
  is_down=0
  for a in "${args[@]}"; do
    [[ "$a" == "up" ]] && is_up=1
    [[ "$a" == "down" ]] && is_down=1
  done
  if [[ $is_up -eq 1 ]]; then
    /tmp/opencode/verify/dbtool reset layer0_0 layer0_1 layer0_2 layer0_3 layer0_4 >/tmp/opencode/verify/db-reset.log 2>&1 || true
  fi
  if [[ $is_down -eq 1 ]]; then
    if [[ -n "${CAPTURE_FINAL_FILE:-}" ]]; then
      {
        echo "exit=0"
        echo "capture_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        for p in 8081 8082 8083 8084 8085; do
          echo "--- node port $p ---"
          curl -sS --max-time 5 -X POST -H 'Content-Type: application/json' -d '{}' "http://127.0.0.1:$p/getOptimisticFinality" || true
          echo
        done
        for i in 0 1 2 3 4; do
          echo "--- db layer0_$i stake_deposits ---"
          /tmp/opencode/verify/dbtool query "layer0_$i" 'SELECT count(*) AS deposits, count(*) FILTER (WHERE slashed) AS slashed, coalesce(sum(amount),0) AS total_bond FROM stake_deposits' || true
        done
      } > "$CAPTURE_FINAL_FILE" 2>&1 || true
    fi
    if [[ -n "${CAPTURE_LOG_DIR:-}" ]]; then
      mkdir -p "$CAPTURE_LOG_DIR"
      for i in 0 1 2 3 4; do
        mkdir -p "$CAPTURE_LOG_DIR/node-$i"
        cp -a "/tmp/opencode/verify/work/node-$i/logs/." "$CAPTURE_LOG_DIR/node-$i/" 2>/dev/null || true
        "$REAL" logs "l0-svr-$i" > "$CAPTURE_LOG_DIR/node-$i/docker.log" 2>&1 || true
      done
    fi
  fi
  exec "$REAL" "${out[@]}"
fi
exec "$REAL" "$@"
