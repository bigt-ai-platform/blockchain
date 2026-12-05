#!/usr/bin/env bash
# soak.sh — ONE sustained load / attack soak driver for the hermetic testnodes
# mesh. Replaces soak10.sh, soak3d.sh and soak3d-reuse.sh (kept as thin
# wrappers so existing runbooks keep working).
#
# Modes (SOAK_MODE, default: load):
#   load       long-window MeshBm waves only (the old soak.sh). Default 10 nodes.
#   attack     fast-cadence MeshBm waves + MeshAttack every cycle (old soak10.sh).
#   3d         provision a FRESH mesh, then 72 hourly waves + periodic attacks
#              (old soak3d.sh).
#   3d-reuse   same soak against an ALREADY-RUNNING mesh (old soak3d-reuse.sh).
#
# Unlike the old wrappers this one is AUTHORITATIVE: it uses `set -euo
# pipefail`, runs a 30-second strict health sampler (finalized-root agreement,
# canonical-hash agreement at a COMMON chainlength, per-node monotonicity and a
# stall bound), aborts after two consecutive bad samples, runs the MeshLoad V46
# endurance lane for the soak window, aggregates every wave/attack/V46 verdict,
# and returns non-zero if any of them or the final leave/join gate fails.
#
# Common env knobs (all optional):
#   MODE/NNODES/WAVE_SIZE/CLIENTS/BATCH/CYCLES/INTERVAL/CONFIRM_TIMEOUT/RATE
#   SOAK_START/BASELINE_START/BENCH_WALLETS/ATTACK_WALLETS/BENCH_FUND/ATTACK_FUND
#   IMAGE/XMX/PER_NODE_PG/WORKDIR/BATCH_TX_PER_BLOCK
#   ATTACK_EVERY/ATTACK_FIRST/ATTACK_SCALE/ATTACK_WALLETS_PER_RUN/ATTACK_TIMEOUT
#   HEALTH_SEC/STALL_SEC/WAVE_MIN_CONFIRM/FAIL_FAST/DRY_RUN

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
S="${ROOT}/helper/prod/testnodes.sh"
VALSRC="${ROOT}/helper/prod/validators"
MODE="${SOAK_MODE:-load}"

# ---- per-mode defaults (env always wins) ------------------------------------
case "$MODE" in
  load)
    NNODES="${NNODES:-10}"; WAVE_SIZE="${WAVE_SIZE:-3000}"
    CYCLES="${CYCLES:-${WAVE_COUNT:-20}}"; INTERVAL="${INTERVAL:-${WAVE_INTERVAL_SEC:-1200}}"
    ATTACK_EVERY="${ATTACK_EVERY:-0}"; ATTACK_FIRST="${ATTACK_FIRST:-0}"
    ATTACK_SCALE="${ATTACK_SCALE:-0}"; ATTACK_WALLETS_PER_RUN="${ATTACK_WALLETS_PER_RUN:-0}"
    PROVISION=0; LEAVE_JOIN=0; BASELINE=0
    ;;
  attack)
    NNODES="${NNODES:-3}"; WAVE_SIZE="${WAVE_SIZE:-150}"
    CYCLES="${CYCLES:-36}"; INTERVAL="${INTERVAL:-${CYCLE_SEC:-600}}"
    ATTACK_EVERY="${ATTACK_EVERY:-1}"; ATTACK_FIRST="${ATTACK_FIRST:-2}"
    ATTACK_SCALE="${ATTACK_SCALE:-0.25}"; ATTACK_WALLETS_PER_RUN="${ATTACK_WALLETS_PER_RUN:-200}"
    ATTACK_ADVANCE="${ATTACK_ADVANCE:-40}"
    PROVISION=0; LEAVE_JOIN=1; BASELINE=0
    ;;
  3d|3d-reuse)
    NNODES="${NNODES:-3}"; WAVE_SIZE="${WAVE_SIZE:-150}"
    CYCLES="${CYCLES:-${SOAK_HOURS:-72}}"; INTERVAL="${INTERVAL:-3600}"
    ATTACK_EVERY="${ATTACK_EVERY:-6}"; ATTACK_FIRST="${ATTACK_FIRST:-6}"
    ATTACK_SCALE="${ATTACK_SCALE:-1.0}"; ATTACK_WALLETS_PER_RUN="${ATTACK_WALLETS_PER_RUN:-400}"
    ATTACK_ADVANCE="${ATTACK_ADVANCE:-120}"
    LEAVE_JOIN=1; BASELINE=1
    [ "$MODE" = "3d" ] && PROVISION=1 || PROVISION=0
    ;;
  *)
    echo "unknown SOAK_MODE '$MODE' (load|attack|3d|3d-reuse)" >&2
    exit 2
    ;;
esac

CLIENTS="${CLIENTS:-4}"; BATCH="${BATCH:-20}"
SOAK_START="${SOAK_START:-40011}"; BASELINE_START="${BASELINE_START:-10011}"
BENCH_WALLETS="${BENCH_WALLETS:-51000}"; ATTACK_WALLETS="${ATTACK_WALLETS:-2000}"
BENCH_FUND="${BENCH_FUND:-50000}"; ATTACK_FUND="${ATTACK_FUND:-30000}"
CONFIRM_TIMEOUT="${CONFIRM_TIMEOUT:-900}"; RATE="${RATE:-0}"
IMAGE="${IMAGE:-layer0-server:soak}"; XMX="${XMX:-2g}"
# Consolidated default: the shared test DB. Per-node PG regressed batch
# confirmation on the 3-node mesh (see the old soak3d note); pass PER_NODE_PG=1
# to opt back in.
PER_NODE_PG="${PER_NODE_PG:-0}"; BATCH_TX_PER_BLOCK="${BATCH_TX_PER_BLOCK:-200}"
WORKDIR="${WORKDIR:-/tmp/bt4test}"
HEALTH_SEC="${HEALTH_SEC:-30}"; STALL_SEC="${STALL_SEC:-600}"
WAVE_MIN_CONFIRM="${WAVE_MIN_CONFIRM:-1}"
FAIL_FAST="${FAIL_FAST:-1}"; DRY_RUN="${DRY_RUN:-0}"
V46="${V46:-1}"; V46_SAMPLE_SEC="${V46_SAMPLE_SEC:-300}"; V46_MAX_LAG="${V46_MAX_LAG:-128}"
V46_PID=""

# Attack wallet index base matches testnodes.sh: NNODES+1+BENCH_WALLETS.
ATTACK_START="${ATTACK_START:-$((NNODES + 1 + BENCH_WALLETS))}"
ATTACK_TIMEOUT="${ATTACK_TIMEOUT:-300}"
ATTACK_ADVANCE="${ATTACK_ADVANCE:-0}"

LOG="${SOAK_LOG_FILE:-/tmp/opencode/soak-${MODE}.log}"
REPORT="${REPORT:-${WORKDIR}/soak-${MODE}_report.tsv}"
SOAK_LOG="${SOAK_LOG:-${WORKDIR}/soak-${MODE}_waves.log}"
ATTACK_LOG="${ATTACK_LOG:-${WORKDIR}/soak-${MODE}_attacks.log}"
HEALTH_TSV="${HEALTH_TSV:-${WORKDIR}/soak-${MODE}_health.tsv}"
BREACH_FILE="${WORKDIR}/.soak-${MODE}.breach"
V46_LOG="${V46_LOG:-${WORKDIR}/soak-${MODE}_v46.log}"
mkdir -p "${WORKDIR}"

log() { echo "[soak:${MODE} $(date -u +%F\ %H:%M:%S)] $*"; }
die() { log "FATAL: $*"; exit 1; }

if [ "$DRY_RUN" = "1" ]; then
  cat <<EOF
mode=$MODE nodes=$NNODES cycles=$CYCLES interval=${INTERVAL}s wave=$WAVE_SIZE
provision=$PROVISION baseline=$BASELINE leave_join=$LEAVE_JOIN
attack_every=$ATTACK_EVERY attack_first=$ATTACK_FIRST attack_scale=$ATTACK_SCALE
attack_wallets_per_run=$ATTACK_WALLETS_PER_RUN image=$IMAGE per_node_pg=$PER_NODE_PG
report=$REPORT health=${HEALTH_SEC}s stall=${STALL_SEC}s fail_fast=$FAIL_FAST
v46=$V46 v46_sample=${V46_SAMPLE_SEC}s v46_max_lag=$V46_MAX_LAG
EOF
  exit 0
fi

# ---- tooling ----------------------------------------------------------------
J=/tmp/opencode/jdk25/bin/java
[ -x "$J" ] || J=java

CP_DIR="${WORKDIR}/cp"
if [ ! -d "${CP_DIR}/BOOT-INF/classes" ]; then
  mkdir -p "${CP_DIR}"
  jar="$(ls -t "${ROOT}"/layer0-server/target/layer0-server-*-exec.jar | head -1)"
  [ -n "$jar" ] || die "no layer0-server exec jar; build with mvn -DskipTests package"
  unzip -oq "$jar" 'BOOT-INF/*' -d "${CP_DIR}"
fi
CP="${CP_DIR}/BOOT-INF/classes:${CP_DIR}/BOOT-INF/lib/*"

mesh_env() {
  env IMAGE="$IMAGE" XMX="$XMX" PER_NODE_PG="$PER_NODE_PG" "$@"
}

MON_PID=""
cleanup() {
  if [ -n "$MON_PID" ]; then
    kill "$MON_PID" 2>/dev/null || true
    wait "$MON_PID" 2>/dev/null || true
  fi
  if [ -n "$V46_PID" ]; then
    kill "$V46_PID" 2>/dev/null || true
    wait "$V46_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

# ---- mesh provisioning ------------------------------------------------------
provision_mesh() {
  log "down (clearing any prior mesh)"
  mesh_env bash "$S" down >>"$LOG" 2>&1 || true
  log "up: bench_wallets=$BENCH_WALLETS attack_wallets=$ATTACK_WALLETS nodes=$NNODES"
  mesh_env BENCH_WALLETS="$BENCH_WALLETS" BENCH_FUND="$BENCH_FUND" \
    ATTACK_WALLETS="$ATTACK_WALLETS" ATTACK_FUND="$ATTACK_FUND" \
    BATCH_TX_PER_BLOCK="$BATCH_TX_PER_BLOCK" \
    bash "$S" up >>"$LOG" 2>&1 || die "mesh up failed"
  log "stake"
  mesh_env bash "$S" stake >>"$LOG" 2>&1 || die "stake failed"
  log "waiting for finality >= 33"
  mesh_env bash "$S" finality 33 2400 >>"$LOG" 2>&1 || die "initial finality failed"
}

# ---- health monitor ---------------------------------------------------------
declare -A PREV_CL=()
PREV_FE=()
LAST_PROGRESS_TS=$(date +%s)
LAST_MAX_CL=-1
BAD_STREAK=0

# Canonical block hash(es) at exactly <cl>, sorted, or "" when unavailable.
# The block hash is sha256d of the first NetworkParameters.HEADER_SIZE (72) bytes,
# reversed; Jackson sends byte[] as base64.
common_hash_at() {
  local port=$1 cl=$2
  curl -sf -m 8 -X POST -H 'Content-Type: application/json' \
    -d "{\"start\":\"$cl\",\"end\":\"$((cl + 1))\"}" \
    "http://127.0.0.1:${port}/blocksFromChainLength" 2>/dev/null \
  | python3 -c 'import sys,json,base64,hashlib
try:
    d=json.load(sys.stdin); bl=d.get("blockbytelist") or []
    hs=[]
    for b in bl:
        raw=bytes(b) if isinstance(b,list) else base64.b64decode(b)
        hs.append(hashlib.sha256(hashlib.sha256(raw[:72]).digest()).digest()[::-1].hex())
    hs.sort(); print(",".join(hs))
except Exception: print("")' 2>/dev/null
}

sample_once() {
  local now; now=$(date +%s)
  local bad=0 maxcl=-1 mincl=999999999 hashes="" line=""
  local i port resp cl ep fh
  for i in $(seq 0 $((NNODES - 1))); do
    port=$((8281 + i))
    if ! resp=$(curl -sf -m 5 -X POST -H 'Content-Type: application/json' -d '{}' \
        "http://127.0.0.1:${port}/getOptimisticFinality" 2>/dev/null); then
      bad=1; line+="${port}:DOWN "; continue
    fi
    read -r cl ep fh < <(printf '%s' "$resp" | python3 -c '
import json,sys
try:
    d=json.load(sys.stdin)
    print(int(d.get("chainLength",-1)), int(d.get("finalizedEpoch",-1)), (d.get("finalizedBlockHash") or "-"))
except Exception:
    print(-1,-1,"-")
' 2>/dev/null) || true
    line+="${port}:${cl}/${ep} "
    if [ "${cl:--1}" -lt 0 ]; then bad=1; continue; fi
    if [ "${PREV_CL[$port]:-$cl}" -gt "$cl" ]; then
      log "health: node $port chainlength regressed ${PREV_CL[$port]} -> $cl"; bad=1
    fi
    if [ "${PREV_FE[$port]:-$ep}" -gt "$ep" ]; then
      log "health: node $port finalized epoch regressed ${PREV_FE[$port]} -> $ep"; bad=1
    fi
    PREV_CL[$port]=$cl; PREV_FE[$port]=$ep
    [ "$cl" -gt "$maxcl" ] && maxcl=$cl
    [ "$cl" -lt "$mincl" ] && mincl=$cl
    [ "$fh" != "-" ] && [ -n "$fh" ] && hashes+="$fh "
  done
  if [ -n "$hashes" ]; then
    local distinct; distinct=$(printf '%s\n' $hashes | sort -u | wc -l | tr -d ' ')
    if [ "$distinct" -gt 1 ]; then
      log "health: finalized roots disagree ($line)"; bad=1
    fi
  fi
  # Common-chainlength hash: compare the canonical block at the LOWEST head, so
  # one node's tip lag cannot look like a fork.
  if [ "$bad" -eq 0 ] && [ "$mincl" -gt 0 ]; then
    local expected="" h
    for i in $(seq 0 $((NNODES - 1))); do
      h=$(common_hash_at $((8281 + i)) "$mincl")
      if [ -z "$h" ]; then
        log "health: no canonical block at cl $mincl on node $((8281 + i))"; bad=1; break
      fi
      if [ -z "$expected" ]; then
        expected="$h"
      elif [ "$expected" != "$h" ]; then
        log "health: hash mismatch at common cl $mincl (node $((8281 + i))): $h != $expected"
        bad=1; break
      fi
    done
  fi
  if [ "$maxcl" -gt "$LAST_MAX_CL" ]; then
    LAST_MAX_CL=$maxcl; LAST_PROGRESS_TS=$now
  elif [ $((now - LAST_PROGRESS_TS)) -gt "$STALL_SEC" ]; then
    log "health: no chain progress for $((now - LAST_PROGRESS_TS))s (maxcl=$maxcl)"; bad=1
  fi
  printf '%s\t%s\t%s\n' "$now" "$maxcl" "$line" >>"$HEALTH_TSV"
  return "$bad"
}

monitor_loop() {
  echo -e "ts\tmaxCl\tnodes" >"$HEALTH_TSV"
  while :; do
    if sample_once; then BAD_STREAK=0; else
      BAD_STREAK=$((BAD_STREAK + 1))
      log "health: bad sample ${BAD_STREAK}/2"
      if [ "$BAD_STREAK" -ge 2 ]; then
        echo "breach $(date -u +%F\ %H:%M:%S)" >"$BREACH_FILE"
        log "health: MONITOR BREACH — two consecutive bad samples"
        return 1
      fi
    fi
    sleep "$HEALTH_SEC"
  done
}

check_breach() {
  [ -f "$BREACH_FILE" ] || return 0
  log "aborting: health monitor reported a breach"
  return 1
}

sleep_monitored() {
  local remaining=$1
  while [ "$remaining" -gt 0 ]; do
    check_breach || exit 1
    local s=$(( remaining > HEALTH_SEC ? HEALTH_SEC : remaining ))
    sleep "$s"
    remaining=$((remaining - s))
  done
  check_breach || exit 1
}

# ---- V46 endurance lane -----------------------------------------------------
start_v46() {
  [ "$V46" = "1" ] || { log "V46 disabled"; return 0; }
  local minutes=$(( CYCLES * INTERVAL / 60 )); [ "$minutes" -lt 1 ] && minutes=1
  log "starting V46 endurance lane: ${minutes}min, sample ${V46_SAMPLE_SEC}s"
  "$J" -Dload.enduranceMin="$minutes" -Dload.sampleSec="$V46_SAMPLE_SEC" \
    -Dload.maxFinalityLagEpochs="$V46_MAX_LAG" -Dload.maxSpread=32 \
    -cp "$CP" "${VALSRC}/MeshLoad.java" run 0 1 "$NNODES" "http://127.0.0.1:" 1.0 V46 \
    >"$V46_LOG" 2>&1 &
  V46_PID=$!
}

wait_v46() {
  [ -n "$V46_PID" ] || return 0
  local waited=0 cap=$(( INTERVAL + 300 ))
  while kill -0 "$V46_PID" 2>/dev/null && [ "$waited" -lt "$cap" ]; do
    sleep 5; waited=$(( waited + 5 ))
  done
  if kill -0 "$V46_PID" 2>/dev/null; then
    log "V46 did not finish within ${cap}s — killing"
    kill "$V46_PID" 2>/dev/null || true
    wait "$V46_PID" 2>/dev/null || true
    V46_PID=""
    return 1
  fi
  local rc=0
  wait "$V46_PID" || rc=$?
  V46_PID=""
  grep -E 'V46 endurance|ALL_LOAD_DEFLECTED|LOAD_BREACH_DETECTED' "$V46_LOG" >>"$LOG" 2>&1 || true
  [ "$rc" -eq 0 ] && grep -q 'ALL_LOAD_DEFLECTED' "$V46_LOG"
}

# ---- benchmark / attack runners --------------------------------------------
WAVE_LINE=""; WAVE_OK=1
run_wave() { # start index
  local start=$1 idx=$2 out rc=0
  out=$("$J" -Dbench.fund="$BENCH_FUND" -Dbench.pay=40000 \
    -Dbench.recvIdx="$idx" -Dbench.confirm=1 -Dbench.confirmNode=0 \
    -Dbench.confirmTimeoutSec="$CONFIRM_TIMEOUT" -Dbench.progressSec=30 \
    -Dbench.rate="$RATE" \
    -cp "$CP" "${VALSRC}/MeshBm.java" run \
    "$start" "$WAVE_SIZE" "$CLIENTS" "$BATCH" "$NNODES" "http://127.0.0.1:" 2>&1) || rc=$?
  echo "$out" >>"$SOAK_LOG"
  local sub drop conf stps ctps ptps p50 p95 p99
  sub=$(grep -oP 'SUBMITTED=\K[0-9]+' <<<"$out" | head -1 || true)
  drop=$(grep -oP 'DROPPED=\K[0-9]+' <<<"$out" | head -1 || true)
  conf=$(grep -oP 'CONFIRMED=\K[0-9]+' <<<"$out" | head -1 || true)
  stps=$(grep -oP 'SUBMIT_TPS=\K[0-9.]+' <<<"$out" | head -1 || true)
  ctps=$(grep -oP 'CONFIRM_TPS=\K[0-9.]+' <<<"$out" | head -1 || true)
  ptps=$(grep -oP 'PEAK_TPS=\K[0-9.]+' <<<"$out" | head -1 || true)
  p50=$(grep -oP 'P50_MS=\K[0-9]+' <<<"$out" | head -1 || true)
  p95=$(grep -oP 'P95_MS=\K[0-9]+' <<<"$out" | head -1 || true)
  p99=$(grep -oP 'P99_MS=\K[0-9]+' <<<"$out" | head -1 || true)
  WAVE_OK=1
  if [ "$rc" -ne 0 ] || [ "${sub:-0}" -eq 0 ] || [ "${conf:-0}" -lt "$WAVE_MIN_CONFIRM" ]; then
    WAVE_OK=0
  fi
  WAVE_LINE=$(printf '%d\t%d\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s' \
    "$idx" "$start" "${sub:-0}" "${drop:-0}" "${conf:-0}" \
    "${stps:-0}" "${ctps:-0}" "${ptps:-0}" "${p50:-0}" "${p95:-0}" "${p99:-0}")
}

ATTACK_VERDICT="skip"
run_attack() { # start tag
  local start=$1 tag=$2
  ATTACK_VERDICT=FAIL
  if "$J" -Dattack.fund="$ATTACK_FUND" -Dattack.pay=20000 \
      -Dattack.confirmTimeoutSec="$ATTACK_TIMEOUT" \
      -cp "$CP" "${VALSRC}/MeshAttack.java" run \
      "$start" "$ATTACK_WALLETS_PER_RUN" "$NNODES" "http://127.0.0.1:" "$ATTACK_SCALE" \
      >"${ATTACK_LOG}.${tag}" 2>&1; then
    ATTACK_VERDICT=PASS
  fi
  { grep -E '\[DEFLECTED\]|\[BREACH\]|ALL_ATTACKS_DEFLECTED|ATTACK_BREACH' "${ATTACK_LOG}.${tag}" || true; } >>"$LOG"
  tail -12 "${ATTACK_LOG}.${tag}" >>"$LOG" 2>&1 || true
  log "attack ${tag}: ${ATTACK_VERDICT} (scale=${ATTACK_SCALE} wallets=${ATTACK_WALLETS_PER_RUN})"
  ATTACK_START=$((ATTACK_START + ATTACK_ADVANCE))
}

# ---- provisioning + baseline ----------------------------------------------
[ "$PROVISION" = "1" ] && provision_mesh

if [ "$BASELINE" = "1" ]; then
  log "baseline benchmark: ${WAVE_SIZE} tx from ${BASELINE_START}"
  run_wave "$BASELINE_START" 99999
  [ "$WAVE_OK" = "1" ] || die "baseline benchmark failed"
fi

# ---- soak loop --------------------------------------------------------------
: >"$BREACH_FILE"
rm -f "$BREACH_FILE"
monitor_loop &
MON_PID=$!
log "health monitor pid ${MON_PID} (${HEALTH_SEC}s, stall ${STALL_SEC}s)"
start_v46

{
  echo -e "iteration\twaveStart\tsubmitted\tdropped\tconfirmed\tsubmitTps\tconfirmTps\tpeakTps\tp50Ms\tp95Ms\tp99Ms\tattack\tverdict"
} >"$REPORT"

FAILED=0
for c in $(seq 0 $((CYCLES - 1))); do
  check_breach || exit 1
  start=$((SOAK_START + c * WAVE_SIZE))
  if [ "$ATTACK_EVERY" -gt 0 ] && [ "$c" -ge "$ATTACK_FIRST" ] \
      && [ $((c % ATTACK_EVERY)) -eq 0 ]; then
    log "cycle ${c}: MeshAttack from ${ATTACK_START}"
    run_attack "$ATTACK_START" "$c"
    [ "$ATTACK_VERDICT" = "PASS" ] || FAILED=1
  else
    ATTACK_VERDICT="skip"
  fi

  log "cycle ${c}: MeshBm ${WAVE_SIZE} tx from ${start}"
  run_wave "$start" "$c"
  verdict="OK"; [ "$WAVE_OK" = "1" ] || { verdict="FAIL"; FAILED=1; }
  printf '%s\t%s\t%s\n' "$WAVE_LINE" "$ATTACK_VERDICT" "$verdict" >>"$REPORT"
  log "cycle ${c} done: $(awk -F'\t' '{print "submitted="$3" confirmed="$5}' <<<"$WAVE_LINE") attack=${ATTACK_VERDICT} verdict=${verdict}"

  if [ "$FAILED" = "1" ] && [ "$FAIL_FAST" = "1" ]; then
    log "FAIL_FAST: a wave or attack failed — aborting"
    exit 1
  fi
  if [ "$c" -lt $((CYCLES - 1)) ]; then
    sleep_monitored "$INTERVAL"
  fi
done

check_breach || exit 1
kill "$MON_PID" 2>/dev/null || true
wait "$MON_PID" 2>/dev/null || true
MON_PID=""
log "soak waves finished — report ${REPORT}"

if ! wait_v46; then
  log "V46 endurance lane FAILED"
  FAILED=1
fi

if [ "$FAILED" = "1" ]; then
  log "SOAK FAILED: at least one wave/attack/V46 verdict was FAIL"
  exit 1
fi

# ---- last: leave/join + final verify ---------------------------------------
if [ "$LEAVE_JOIN" = "1" ]; then
  log "=== LAST: leave 2 ==="
  mesh_env bash "$S" leave 2 >>"$LOG" 2>&1 || die "leave failed"
  sleep 30
  mesh_env EXPECTED=$((NNODES - 1)) bash "$S" verify >>"$LOG" 2>&1 || die "verify(after leave) failed"
  log "=== LAST: join 2 ==="
  mesh_env bash "$S" join 2 >>"$LOG" 2>&1 || die "join failed"
  log "=== LAST: finality >= 40 ==="
  mesh_env bash "$S" finality 40 2400 >>"$LOG" 2>&1 || die "finality(after join) failed"
  mesh_env EXPECTED="$NNODES" bash "$S" verify >>"$LOG" 2>&1 || die "final verify failed"
  mesh_env bash "$S" status >>"$LOG" 2>&1 || true
fi

log "SOAK COMPLETE (mode=${MODE})"
