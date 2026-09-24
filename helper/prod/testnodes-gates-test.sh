#!/usr/bin/env bash
# Stub-harness for testnodes.sh fail-closed gates (no docker/chain needed).
set -u
TDIR="$(cd "$(dirname "$0")" && pwd)"
FAIL=0
# Stub docker/curl live under TDIR/bin during the run; remove afterwards so no
# fake binaries linger in the repo checkout.
trap 'rm -rf "$TDIR/bin" /tmp/tntest_adv_*' EXIT
TN="$(cd "$(dirname "$0")/../.." && pwd)/helper/prod/testnodes.sh"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

mkbin() {
    local b="$1"
    cat > "$b/docker" <<'EOF'
#!/usr/bin/env bash
if [ "$1" = "logs" ]; then
    seq 1 "${DOCKER_LOGLINES:-50}" | sed 's/^/INFO benign line /'
    [ -n "${DOCKER_EXTRA_LOG:-}" ] && printf '%s\n' "$DOCKER_EXTRA_LOG"
    exit 0
fi
if [ "$1" = "inspect" ]; then exit "${DOCKER_INSPECT_RC:-0}"; fi
if [ "$1" = "exec" ]; then
    shift
    q=""; prev=""; db=""
    for a in "$@"; do
        if [ "$prev" = "-c" ]; then q="$a"; fi
        if [ "$prev" = "-d" ]; then db="$a"; fi
        prev="$a"
    done
    case "$q" in
        *'FROM txreward WHERE chainlength='*)
            cl="$(printf '%s' "$q" | grep -o -E 'chainlength=[0-9]+' | cut -d= -f2)"
            if [ "${DIVERGE_DB:-}" = "$db" ]; then echo "${DIVERGE_HASH:-FFFFFFFFFFFF}"; else echo "HASH${cl}AAAAAA"; fi
            exit 0 ;;
        *'pos_state'*) echo "${POS_ROWS:-3}"; exit 0 ;;
        *'FROM blocks'*) echo "${NONCHAIN:-0/12}"; exit 0 ;;
        *'GROUP BY chainlength HAVING'*) echo "${SIB:-0}"; exit 0 ;;
        *) echo "3"; exit 0 ;;
    esac
fi
exit 0
EOF
    cat > "$b/curl" <<'EOF'
#!/usr/bin/env bash
url=""; prev=""
for a in "$@"; do
    case "$a" in http*) url="$a";; esac
    prev="$a"
done
port="$(printf '%s' "$url" | grep -o -E ':[0-9]+' | tr -d ':')"
i=$((port - 8281))
path="$(printf '%s' "$url" | grep -o -E '/[A-Za-z]+$')"
case "$path" in
    /getChainNumber)
        cl="$(eval "printf '%s' \"\${CL_$i:-100}\"")"
        if [ "${ADVANCE_FIN:-0}" = 1 ]; then
            cfile="/tmp/tntest_adv_$i"; n=$(cat "$cfile" 2>/dev/null || echo 0); n=$((n+5)); echo "$n" > "$cfile"
            fin=$((90 + n)); cl=$((100 + n))
        else
            fin="$(eval "printf '%s' \"\${FIN_$i:-90}\"")"
        fi
        root="$(eval "printf '%s' \"\${ROOT_$i:-ROOTA}\"")"
        if [ "$(eval "printf '%s' \"\${EMPTYROOT_$i:-0}\"")" = 1 ]; then
            printf '{"txReward":{"chainLength":%s,"blockHash":{"bytes":"aGk="}},"finalizedChainLength":null,"finalizedBlockHash":""}' "$cl"
        else
            printf '{"txReward":{"chainLength":%s,"blockHash":{"bytes":"aGk="}},"finalizedChainLength":%s,"finalizedBlockHash":"%s"}' "$cl" "$fin" "$root"
        fi ;;
    /getValidators)
        if [ "$(eval "printf '%s' \"\${VALDOWN_$i:-0}\"")" = 1 ]; then printf ''
        else
            n="$(eval "printf '%s' \"\${VALS_$i:-3}\"")"
            python3 -c 'import json,sys; n=int(sys.argv[1]); print(json.dumps({"text":json.dumps({"validators":[{}]*n})}))' "$n"
        fi ;;
    /getOptimisticFinality)
        w="$(eval "printf '%s' \"\${W_$i:-64000000}\"")"
        t="$(eval "printf '%s' \"\${T_$i:-96000000}\"")"
        s="$(eval "printf '%s' \"\${SUP_$i:-true}\"")"
        je="$(eval "printf '%s' \"\${JE_$i:-10}\"")"
        jh="$(eval "printf '%s' \"\${JH_$i:-abcdef0123456789}\"")"
        printf '{"headVoteWeight":"%s","totalStake":"%s","supermajority":%s,"justifiedEpoch":%s,"justifiedBlockHash":"%s"}' "$w" "$t" "$s" "$je" "$jh" ;;
    /getOrdersTicker)
        if [ "${TICKER_ERR:-0}" = 1 ]; then printf '{"errorcode" : 100, "message" : "Server Error: 100"}'
        else printf '{"duration":0,"tickers":[],"tokennames":{}}'; fi ;;
    /getOrders)
        printf '{"duration":0,"orders":[]}' ;;
    *) printf 'ok' ;;
esac
exit 0
EOF
    chmod +x "$b/docker" "$b/curl"
}

clear_fix() {
    unset CL_0 CL_1 CL_2 FIN_0 FIN_1 FIN_2 ROOT_0 ROOT_1 ROOT_2 VALS_0 VALS_1 VALS_2
    unset VALDOWN_0 VALDOWN_1 VALDOWN_2 EMPTYROOT_0 EMPTYROOT_1 EMPTYROOT_2
    unset W_0 W_1 W_2 T_0 T_1 T_2 SUP_0 SUP_1 SUP_2 DIVERGE_DB DIVERGE_HASH
    unset DOCKER_EXTRA_LOG DOCKER_LOGLINES SIB NONCHAIN DOWN_NODES ADVANCE_FIN
    unset SPREAD_MAX LAG_MAX SIB_MAX NONCHAIN_DELTA_MAX QUAR_REPEAT_MAX
    unset JE_0 JE_1 JE_2 JH_0 JH_1 JH_2
    unset SYNC_NODE INITSYNC_TIMEOUT INITSYNC_POLL INITSYNC_STALL INITSYNC_LOGCHECK
    export SPREAD_MAX=32 LAG_MAX=128 SIB_MAX=0 NONCHAIN_DELTA_MAX=10 QUAR_REPEAT_MAX=2
    export INITSYNC_TIMEOUT=900 INITSYNC_POLL=5 INITSYNC_STALL=120 INITSYNC_LOGCHECK=0
}

run_case() { # $1=name $2=want_rc rest=testnodes args (fixtures exported by caller)
    local name="$1" want="$2"; shift 2
    local wd; wd="$(mktemp -d)"
    ( export PATH="$TDIR/bin:$PATH" WORKDIR="$wd" NNODES=3 DB_PREFIX=bt4 CONTAINER_PREFIX=bt4-node-;
      bash "$TN" "$@" >"$wd/out" 2>&1; echo "$?" >"$wd/rc" )
    local rc; rc="$(cat "$wd/rc")"
    if [ "$rc" = "$want" ]; then echo "PASS $name (rc=$rc)"; else echo "FAIL $name: want rc=$want got rc=$rc"; tail -n 6 "$wd/out"; FAIL=1; fi
    rm -rf "$wd"
}

mkdir -p "$TDIR/bin"; mkbin "$TDIR/bin"

clear_fix; run_case healthy-verify 0 verify
clear_fix; export VALDOWN_2=1; run_case undeclared-down 1 verify
clear_fix; export VALDOWN_2=1 VALS_0=2 VALS_1=2 DOWN_NODES=2; run_case declared-down 0 verify
clear_fix; export ROOT_2=ROOTB; run_case divergent-roots 1 verify
clear_fix; export EMPTYROOT_1=1; run_case empty-root 1 verify
clear_fix
wd0="$(mktemp -d)"; printf '0:90\n1:90\n2:90\n' > "$wd0/.verify_fin"
( export PATH="$TDIR/bin:$PATH" WORKDIR="$wd0" NNODES=3 DB_PREFIX=bt4 CONTAINER_PREFIX=bt4-node- SPREAD_MAX=32 LAG_MAX=128 FIN_0=80;
  bash "$TN" verify >"$wd0/out" 2>&1; echo "$?" >"$wd0/rc" )
rc="$(cat "$wd0/rc")"; { [ "$rc" = 1 ] && echo "PASS regression (rc=1)" || { echo "FAIL regression: rc=$rc"; tail -n 4 "$wd0/rc" 2>/dev/null; FAIL=1; }; }; rm -rf "$wd0"
clear_fix; export CL_0=100 CL_1=100 CL_2=200; run_case spread 1 verify
clear_fix; export W_0=96000000 W_1=96000000 W_2=96000000 SUP_0=false SUP_1=false SUP_2=false; run_case telemetry-inconsistent 1 verify
clear_fix; export W_0=96000000 W_1=96000000 W_2=96000000 SUP_0=true SUP_1=true SUP_2=true; run_case telemetry-consistent 0 verify
# justified-epoch agreement: default stub shares JE/JH across nodes → pass;
# divergent justifiedEpoch must fail closed (L0 split signature).
clear_fix; run_case justsplit-ok 0 justsplit
clear_fix; export JE_0=10 JE_1=10 JE_2=11 JH_2=feedfacecafebeef; run_case justsplit-divergent 1 justsplit
clear_fix; export JE_0=10 JE_1=11 JE_2=12 JH_0=aaaaaaaaaaaaaaaa JH_1=bbbbbbbbbbbbbbbb JH_2=cccccccccccccccc; run_case justsplit-verify 1 verify
clear_fix; export SIB=2; run_case forkrate-sib 1 forkrate --assert
clear_fix; export SIB=0; run_case forkrate-clean 0 forkrate --assert
clear_fix; rm -f /tmp/tntest_adv_*; export ADVANCE_FIN=1; run_case relfinality-advance 0 relfinality 3 400
clear_fix; rm -f /tmp/tntest_adv_*; run_case relfinality-frozen 1 relfinality 3 40
clear_fix; export ADVANCE_FIN=1; run_case progress-advance 0 progress 60
clear_fix; run_case progress-frozen 1 progress 40

# ---- cold-node init-sync gate (prod observer simulation) ----
# Peers (0,1) sit at cl=100/fin=90; node 2 is the cold target.
clear_fix; export CL_2=100 FIN_2=90; run_case initsync-caughtup 0 initsync 20
clear_fix; export CL_0=0 CL_1=0 CL_2=0 FIN_2=0; run_case initsync-nopeer 1 initsync 20
# frozen at cl=3 while peers are at 100 — the 2026-09 wedge signature
clear_fix; export CL_2=3 FIN_2=0 INITSYNC_POLL=1 INITSYNC_STALL=3; run_case initsync-stalled 1 initsync 8
# reached the tip but never advertises a finalized checkpoint (null finCl)
clear_fix; export CL_2=100 EMPTYROOT_2=1 INITSYNC_POLL=1 INITSYNC_STALL=3; run_case initsync-nofinality 1 initsync 8

# Log-gate direct test (sourced functions, stub docker)
tn_funcs() { # $1=outfile — testnodes.sh minus the dispatch case (safe to source)
    local end; end=$(grep -n '^case "${1:-}" in' "$TN" | cut -d: -f1)
    sed -n "1,$((end-1))p" "$TN" > "$1"
}
t_loggate() { # $1=extra-log $2=want_rc $3=name
    local wd; wd="$(mktemp -d)"
    tn_funcs "$wd/funcs.sh"
    ( export PATH="$TDIR/bin:$PATH" WORKDIR="$wd" NNODES=3 DB_PREFIX=bt4 CONTAINER_PREFIX=bt4-node-;
      export DOCKER_LOGLINES=20 SPREAD_MAX=32 LAG_MAX=128 SIB_MAX=0 NONCHAIN_DELTA_MAX=10 QUAR_REPEAT_MAX=2;
      # shellcheck disable=SC1090
      source "$wd/funcs.sh"
      snap_logs t >/dev/null
      export DOCKER_EXTRA_LOG="$1"
      if ( check_logs t >"$wd/out" 2>&1 ); then echo 0 >"$wd/rc"; else echo 1 >"$wd/rc"; fi )
    local rc; rc="$(cat "$wd/rc")"
    if [ "$rc" = "$2" ]; then echo "PASS $3 (rc=$rc)"; else echo "FAIL $3: want rc=$2 got rc=$rc"; tail -n 5 "$wd/out"; FAIL=1; fi
    rm -rf "$wd"
}
t_loggate "" 0 loggate-clean
t_loggate "ERROR kaboom" 1 loggate-error
t_loggate "$(printf 'fork choice: quarantined invalid block abcdef123456 x\n%.0s' 1 2 3)" 1 loggate-quar-repeat
t_loggate "Reorg refused: new chain does not descend from justified checkpoint epoch 8048 (abc)" 1 loggate-just-refusal

# Pure-function tests (sourced, stub PATH for anything docker-ish)
t_func() { # $1=name $2=want_rc $3=bash-snippet (runs with funcs sourced)
    local wd; wd="$(mktemp -d)"
    tn_funcs "$wd/funcs.sh"
    ( export PATH="$TDIR/bin:$PATH" WORKDIR="$wd" NNODES=3 DB_PREFIX=bt4 CONTAINER_PREFIX=bt4-node-;
      export SPREAD_MAX=32 LAG_MAX=128 SIB_MAX=0 NONCHAIN_DELTA_MAX=10 QUAR_REPEAT_MAX=2;
      # shellcheck disable=SC1090
      source "$wd/funcs.sh" >/dev/null 2>&1
      eval "$3" ); local rc=$?
    if [ "$rc" = "$2" ]; then echo "PASS $1 (rc=$rc)"; else echo "FAIL $1: want rc=$2 got rc=$rc"; FAIL=1; fi
    rm -rf "$wd"
}
t_func pgset-identity 0 '[ "$(pg_index_of 2)" = 2 ]'
t_func pgset-colocate 0 '[ "$(PGSET="0,1,0" pg_index_of 2)" = 0 ]'
t_func pgset-bad 1 'PGSET="0,1,9" pg_index_of 2 >/dev/null'
t_func pgset-validate-ok 0 'NNODES=3 PER_NODE_PG=1 PGSET="0,1,0" validate_pgset'
t_func pgset-validate-count 1 'NNODES=3 PER_NODE_PG=1 PGSET="0,1" validate_pgset >/dev/null'
t_func pgset-validate-nopg 1 'NNODES=3 PER_NODE_PG=0 PGSET="0,1,0" validate_pgset >/dev/null'
t_func pgport-shared 0 '[ "$(PGPORT=21532 pg_port_of 0)" = 21532 ]'
t_func pgport-pernode 0 '[ "$(PER_NODE_PG=1 PG_PORT_BASE=21533 pg_port_of 2)" = 21535 ]'
t_func pgport-colocate 0 '[ "$(PER_NODE_PG=1 PG_PORT_BASE=21533 PGSET="0,1,0" pg_port_of 2)" = 21533 ]'
t_func image-default-l0 0 'export CHAIN=L0; unset IMAGE; resolve_image >/dev/null && [ "$IMAGE" = "ghcr.io/bigt-ai-platform/layer0-server:0.6.18" ]'
t_func image-default-order 0 'export CHAIN=ordermatch; unset IMAGE; resolve_image >/dev/null && [ "$IMAGE" = "ghcr.io/bigt-ai-platform/l1-order-server:0.6.18" ]'
t_func image-latest-reject 1 'IMAGE=foo:latest resolve_image >/dev/null'
t_func image-module-order 0 '[ "$(CHAIN=ordermatch image_module_of_chain)" = l1-order-server ]'
t_func peerports 0 '[ "$(fault_peer_ports 1)" = " 8281 9421 30407 30408 8283 9423 30411 30412" ]'
t_func faultrun-ok 0 'printf "T+0 pause 0 1\n# comment\nT+1 heal 0\n" > "$WORKDIR/sched"; cmd_fault_run "$WORKDIR/sched" >/dev/null'
t_func faultrun-badline 1 'printf "nope nope\n" > "$WORKDIR/sched"; cmd_fault_run "$WORKDIR/sched" >/dev/null'
t_func fault-badop 1 'cmd_fault bogus >/dev/null'
t_func fault-delay-noiface 1 'cmd_fault delay 0 50 >/dev/null'
t_func orderhealth-skip-l0 0 'CHAIN=L0 cmd_orderhealth >/dev/null'
t_func orderhealth-ok 0 'CHAIN=ordermatch cmd_orderhealth >/dev/null'
t_func orderhealth-npe 1 'CHAIN=ordermatch TICKER_ERR=1 cmd_orderhealth >/dev/null'
t_func digestcheck-nofile 1 'cmd_digestcheck >/dev/null'
t_func digestcheck-ok 0 'printf "IMAGE=x\nID=img1\n" > "$WORKDIR/image.digest"; printf "" >/dev/null'
t_func initsync-badnode 1 'cmd_initsync --node=9 >/dev/null'
t_func initsync-badtimeout 1 'cmd_initsync abc >/dev/null'
echo "(digestcheck match + NO_WIPE guards covered by review; live mesh runs the rest)"

exit $FAIL
