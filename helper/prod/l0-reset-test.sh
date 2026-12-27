#!/usr/bin/env bash
# Tests for the L0 reset runbook's executable preflights and genesis tooling.
# No docker/hosts; runs from any directory. The wrapper test needs the built
# layer0-server exec jar (mvn -q -DskipTests package -am -pl layer0-server).
set -u
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PROD="$ROOT/helper/prod"
export TOPOLOGY_ENV="${TOPOLOGY_ENV:-$PROD/topology.env}"
FAIL=0
PASSED=0

pass() { PASSED=$((PASSED + 1)); echo "PASS $1"; }
fail() { FAIL=1; echo "FAIL $1${2:+: $2}"; }

load_prod_funcs() { # $1=dest (real functions, including genesis_hash_preflight)
    local script="$PROD/prod.sh" dest="$1" end
    end="$(grep -n '^case "${1:-}" in' "$script" | head -n 1 | cut -d: -f1)"
    [ -n "$end" ] || { echo "cannot find dispatch in $script" >&2; return 1; }
    sed -n "1,$((end - 1))p" "$script" > "$dest"
}

write_hash_stub() { # $1=path $2=hash [$3=trace]
    cat > "$1" <<EOS
#!/bin/sh
${3:+echo hash >> "$3"}
echo "EXPECTED_GENESIS=$2"
EOS
    chmod +x "$1"
}

t_hash_preflight_refuses_same_genesis() {
    local wd out h
    wd="$(mktemp -d)"; h="$(printf '%064d' 0 | tr '0' 'a')"
    cat > "$wd/hash.sh" <<EOS
#!/bin/sh
echo called > "$wd/called"
echo "EXPECTED_GENESIS=$h"
EOS
    chmod +x "$wd/hash.sh"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1); CNAMES=(l0-server); DBNS=(layer0); DB_USERNAME=root
        pg_container_of() { echo pg; }
        remote() { printf '%s\n' "$h"; }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'SAME L0 genesis' \
        && [ -f "$wd/called" ]; then
        pass "L0 reset hash preflight refuses the same genesis"
    else
        fail "L0 reset hash preflight refuses the same genesis" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_refuses_unreadable_old_hash() {
    local wd out
    wd="$(mktemp -d)"
    write_hash_stub "$wd/hash.sh" "$(printf '%064d' 0 | tr '0' 'b')"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1); CNAMES=(l0-server); DBNS=(layer0); DB_USERNAME=root
        pg_container_of() { echo pg; }
        remote() { :; }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'cannot read the old L0 genesis hash'; then
        pass "L0 reset hash preflight refuses an unreadable old genesis"
    else
        fail "L0 reset hash preflight refuses an unreadable old genesis" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_refuses_unpredictable_new_hash() {
    local wd out
    wd="$(mktemp -d)"
    cat > "$wd/hash.sh" <<'EOS'
#!/bin/sh
exit 2
EOS
    chmod +x "$wd/hash.sh"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1); CNAMES=(l0-server); DBNS=(layer0); DB_USERNAME=root
        pg_container_of() { echo pg; }
        remote() { printf '%s\n' "$(printf '%064d' 0 | tr '0' 'a')"; }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'cannot predict the new L0 genesis hash'; then
        pass "L0 reset hash preflight refuses an unpredictable new genesis"
    else
        fail "L0 reset hash preflight refuses an unpredictable new genesis" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_accepts_different_genesis() {
    local wd out
    wd="$(mktemp -d)"
    write_hash_stub "$wd/hash.sh" "$(printf '%064d' 0 | tr '0' 'b')"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1); CNAMES=(l0-server); DBNS=(layer0); DB_USERNAME=root
        pg_container_of() { echo pg; }
        remote() { printf '%s\n' "$(printf '%064d' 0 | tr '0' 'a')"; }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -q 'differs from old'; then
        pass "L0 reset hash preflight accepts a different genesis"
    else
        fail "L0 reset hash preflight accepts a different genesis" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_uses_kept_stale_csv() {
    local wd out old new
    wd="$(mktemp -d)"; old="$(printf '%064d' 0 | tr '0' 'a')"; new="$(printf '%064d' 0 | tr '0' 'b')"
    cat > "$wd/hash.sh" <<EOS
#!/bin/sh
if [ -n "\${L0_GENESIS_CSV:-}" ] && [ -s "\${L0_GENESIS_CSV}" ]; then
    echo "EXPECTED_GENESIS=$new"
else
    echo "EXPECTED_GENESIS=$old"
fi
EOS
    chmod +x "$wd/hash.sh"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1); CNAMES=(l0-server); DBNS=(layer0); DB_USERNAME=root
        GENESIS_CSV=""
        ALLOW_STALE_GENESIS=true
        pg_container_of() { echo pg; }
        remote() {
            case "$*" in
                *"SELECT encode(hash"*) printf '%s\n' "$old" ;;
                *"cat '/data/l0-genesis.csv'"*) printf 'address,pubkey,value\na,b,1\n' ;;
                *"test -s '/data/l0-genesis.csv'"*) return 0 ;;
                *) return 0 ;;
            esac
        }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -q 'differs from old'; then
        pass "L0 reset hash preflight includes a deliberately kept stale genesis CSV"
    else
        fail "L0 reset hash preflight includes a deliberately kept stale genesis CSV" "out=$out"
    fi
    rm -rf "$wd"
}

t_reset_aborts_same_hash_before_any_work() {
    local wd out rc trace h
    wd="$(mktemp -d)"; h="$(printf '%064d' 0 | tr '0' 'a')"
    write_hash_stub "$wd/hash.sh" "$h" "$wd/trace"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.127
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=false
        ALLOW_KAFKA_PURGE_SKIP=true
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        check_quorum_layout() { :; }
        validate_genesis_local() { :; }
        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
        pull_all() { :; }
        kafka_purge_preflight() { :; }
        reset_pg_preflight() { :; }
        cmd_down() { echo down >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        pg_container_of() { echo pg; }
        remote() {
            case "$*" in
                *"SELECT encode(hash"*) printf '%s\n' "$h" ;;
                *"DROP DATABASE"*) echo drop >> "$wd/trace" ;;
                *"test -s"*) return 1 ;;
                *) return 0 ;;
            esac
        }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'SAME L0 genesis' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|stage|up)$'; then
        pass "L0 reset refuses the same genesis before cmd_down/drop/purge"
    else
        fail "L0 reset refuses the same genesis before cmd_down/drop/purge" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

t_reset_accepts_different_hash_and_runs_gate_first() {
    local wd out rc trace h old new
    wd="$(mktemp -d)"; old="$(printf '%064d' 0 | tr '0' 'a')"; new="$(printf '%064d' 0 | tr '0' 'b')"
    write_hash_stub "$wd/hash.sh" "$new" "$wd/trace"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.127
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=false
        ALLOW_KAFKA_PURGE_SKIP=true
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        check_quorum_layout() { :; }
        validate_genesis_local() { :; }
        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
        pull_all() { :; }
        kafka_purge_preflight() { :; }
        reset_pg_preflight() { :; }
        cmd_down() { echo down >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        pg_container_of() { echo pg; }
        remote() {
            case "$*" in
                *"SELECT encode(hash"*) printf '%s\n' "$old" ;;
                *"DROP DATABASE"*) echo drop >> "$wd/trace" ;;
                *"test -s"*) return 1 ;;
                *) return 0 ;;
            esac
        }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    local hline dline
    hline="$(printf '%s\n' "$trace" | grep -nx 'hash' | head -1 | cut -d: -f1)"
    dline="$(printf '%s\n' "$trace" | grep -nx 'down' | head -1 | cut -d: -f1)"
    if [ "$rc" = "0" ] && [ -n "$hline" ] && [ -n "$dline" ] && [ "$hline" -lt "$dline" ] \
        && printf '%s\n' "$trace" | grep -qx 'drop' \
        && printf '%s\n' "$trace" | grep -qx 'up'; then
        pass "L0 reset runs the genesis-hash gate before cmd_down and proceeds"
    else
        fail "L0 reset runs the genesis-hash gate before cmd_down and proceeds" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

t_resolve_validators_live_and_peer() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2); CNAMES=(l0-server l0-server); ADVS=(eu1 eu2)
        # live container wins
        GENESIS_VALIDATORS=""
        live_env_value() { case "$1:$3" in h1:GENESIS_VALIDATORS) echo "live:1";; esac; }
        resolve_genesis_validators 0
        echo "live=$RESOLVED_GENESIS_VALIDATORS"
        # no live value: peer wins
        live_env_value() { case "$1:$3" in h2:GENESIS_VALIDATORS) echo "peer:1";; esac; }
        resolve_genesis_validators 0
        echo "peer=$RESOLVED_GENESIS_VALIDATORS"
        # legacy alias on the live container
        live_env_value() { case "$1:$3" in h1:L0_GENESIS_VALIDATORS) echo "legacy:1";; esac; }
        resolve_genesis_validators 0
        echo "legacy=$RESOLVED_GENESIS_VALIDATORS"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'live=live:1' \
        && printf '%s\n' "$out" | grep -qx 'peer=peer:1' \
        && printf '%s\n' "$out" | grep -qx 'legacy=legacy:1'; then
        pass "L0 GENESIS_VALIDATORS inherits from live container, peer, and legacy alias"
    else
        fail "L0 GENESIS_VALIDATORS inherits from live container, peer, and legacy alias" "out=$out"
    fi
    rm -rf "$wd"
}

t_resolve_validators_refuses_peer_mismatch() {
    local wd out rc
    wd="$(mktemp -d)"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2); CNAMES=(l0-server l0-server); ADVS=(eu1 eu2)
        GENESIS_VALIDATORS="local:1"
        live_env_value() { case "$1:$3" in h2:GENESIS_VALIDATORS) echo "peer:2";; esac; }
        ( resolve_genesis_validators 0 ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'GENESIS_VALIDATORS differs from'; then
        pass "L0 GENESIS_VALIDATORS mismatch with a peer is refused"
    else
        fail "L0 GENESIS_VALIDATORS mismatch with a peer is refused" "out=$out"
    fi

    # ALLOW_GENESIS_CHANGE is the deliberate-reset escape hatch.
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2); CNAMES=(l0-server l0-server); ADVS=(eu1 eu2)
        GENESIS_VALIDATORS="local:1"
        ALLOW_GENESIS_CHANGE=true
        live_env_value() { case "$1:$3" in h2:GENESIS_VALIDATORS) echo "peer:2";; esac; }
        resolve_genesis_validators 0
        echo "resolved=$RESOLVED_GENESIS_VALIDATORS"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'resolved=local:1'; then
        pass "ALLOW_GENESIS_CHANGE allows a deliberate L0 validator-list change"
    else
        fail "ALLOW_GENESIS_CHANGE allows a deliberate L0 validator-list change" "out=$out"
    fi
    rm -rf "$wd"
}

t_start_one_forwards_inherited_validators() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset GENESIS_VALIDATORS POS_VALIDATOR_KEY POS_VALIDATOR_KEYS POS_VALIDATOR_KEYFILE POS_VALIDATOR_KEY_PASSWORD_FILE
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        PKEYS=()
        POS_DUTY=true
        SERVER_APIKEY=api
        BRIDGE_BOOTSTRAP_STATES=''
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_PUBKEY=''
        POS_WEAKSUBJECTIVITYCHECKPOINT=''
        GENESIS_VALIDATORS=''
        live_env_value() {
            if [ "$1:$2:$3" = "${HOSTS[0]}:${CNAMES[0]}:GENESIS_VALIDATORS" ]; then
                echo "inherited:1"
            fi
        }
        inherit_mount() { :; }
        ensure_image() { :; }
        ensure_genesis() { :; }
        ensure_hazelcast_firewall() { :; }
        ensure_peer_firewall() { :; }
        ensure_caddy() { :; }
        remote() {
            case "$*" in
                *"test -s /data/"*"keystore.json"*) return 0 ;;
                *"docker run"*) printf '%s\n' "$*" > "$wd/run"; return 0 ;;
            esac
            return 0
        }
        start_one 0 > "$wd/log" 2>&1
        echo "rc=$?" > "$wd/rc"
    )
    if [ "$(cat "$wd/rc" 2>/dev/null)" = "rc=0" ] \
        && grep -q -- "-e GENESIS_VALIDATORS='inherited:1'" "$wd/run" 2>/dev/null; then
        pass "L0 start_one forwards the inherited GENESIS_VALIDATORS"
    else
        fail "L0 start_one forwards the inherited GENESIS_VALIDATORS" \
            "$(cat "$wd/rc" 2>/dev/null) $(tail -3 "$wd/log" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_genesis_hash_wrapper() {
    local wd out out2 a b
    wd="$(mktemp -d)"
    if [ -z "$(ls "$ROOT"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null || true)" ]; then
        fail "genesis-hash.sh uses the built L0 genesis predictor" "no layer0-server exec jar (run mvn -q -DskipTests package -am -pl layer0-server)"
        return
    fi
    a="aa$(printf 'bb%.0s' $(seq 1 31))"
    out="$(GENESIS_VALIDATORS="$a:32000000000" "$PROD/genesis-hash.sh" 2>&1)" \
        || { fail "genesis-hash.sh uses the built L0 genesis predictor" "$out"; rm -rf "$wd"; return; }
    local h1 h2
    h1="$(printf '%s\n' "$out" | sed -n 's/^EXPECTED_GENESIS=//p' | head -1)"
    out2="$(GENESIS_VALIDATORS="$a:32000000001" "$PROD/genesis-hash.sh" 2>&1)" || true
    h2="$(printf '%s\n' "$out2" | sed -n 's/^EXPECTED_GENESIS=//p' | head -1)"
    if printf '%s\n' "$out" | grep -q '^EXPECTED_GENESIS=[0-9a-f]\{64\}$' \
        && printf '%s\n' "$out" | grep -q '^GENESIS_OUTPUTS=1$' \
        && printf '%s\n' "$out" | grep -q '^GENESIS_VALUE_SAT=100000000000000000$' \
        && [ -n "$h1" ] && [ -n "$h2" ] && [ "$h1" != "$h2" ]; then
        pass "genesis-hash.sh predicts a deterministic L0 genesis and changes with the list"
    else
        fail "genesis-hash.sh predicts a deterministic L0 genesis and changes with the list" \
            "out=$out out2=$out2"
    fi
    out="$(L0_EXEC_JAR="$wd/missing.jar" "$PROD/genesis-hash.sh" 2>&1 || true)"
    if printf '%s\n' "$out" | grep -q 'not found:'; then
        pass "genesis-hash.sh reports a missing exec jar clearly"
    else
        fail "genesis-hash.sh reports a missing exec jar clearly" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_refuses_same_genesis
t_hash_preflight_refuses_unreadable_old_hash
t_hash_preflight_refuses_unpredictable_new_hash
t_hash_preflight_accepts_different_genesis
t_hash_preflight_uses_kept_stale_csv
t_reset_aborts_same_hash_before_any_work
t_reset_accepts_different_hash_and_runs_gate_first
t_resolve_validators_live_and_peer
t_resolve_validators_refuses_peer_mismatch
t_genesis_hash_wrapper
t_start_one_forwards_inherited_validators

echo "l0-reset-test: $PASSED passed, $([ "$FAIL" = 0 ] && echo 0 || echo failed)"
exit "$FAIL"
