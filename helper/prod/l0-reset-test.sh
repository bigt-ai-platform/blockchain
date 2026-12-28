#!/usr/bin/env bash
# Tests for the L0 reset runbook's executable preflights and genesis tooling.
# No docker/hosts; runs from any directory. The wrapper test needs the built
# layer0-server exec jar (mvn -q -DskipTests package -am -pl layer0-server).
set -u

# Keep caller reset/deploy variables from leaking into the stub harness (an
# exported ORDER_GENESIS_CSV, GENESIS_CSV, L0_GENESIS_HASH_CMD or
# BRIDGE_VAULTS_* would otherwise change what these tests source or run).
for _v in GENESIS_CSV GENESIS_VALIDATORS L0_GENESIS_VALIDATORS L0_GENESIS_CSV \
    L0_GENESIS_HASH_CMD L0_EXEC_JAR IMAGE_TAG L0_IMAGE ORDER_IMAGE SOCIAL_IMAGE \
    ALLOW_GENESIS_CHANGE ALLOW_STALE_GENESIS ALLOW_NO_APIKEY ALLOW_NO_VALIDATOR \
    ALLOW_SINGLE_HOST_QUORUM ALLOW_KAFKA_PURGE_SKIP L0_PREVIOUS_GENESIS_HASH \
    L0_RESET_WITH_L1 ORDER_RESET_WITH_L0 SOCIAL_RESET_WITH_L0 \
    ORDER_RESET_KEEP_BIG ORDER_RESET_CARRYOVER ORDER_GENESIS_CSV \
    GENESIS_KEYDIR GENESIS_SEEDS GENESIS_PUBKEYS BRIDGE_BOOTSTRAP_STATES \
    L0_DUTY_MIGRATE_ARGS ORDER_DUTY_MIGRATE_ARGS SOCIAL_DUTY_MIGRATE_ARGS \
    SERVER_APIKEY SERVER_NET DB_PASSWORD POS_VALIDATOR_KEY POS_VALIDATOR_KEYS \
    POS_VALIDATOR_KEYFILE POS_VALIDATOR_KEY_PASSWORD_FILE POS_DUTY RUN_KAFKA \
    KAFKA_PURGE_SCRIPT BRIDGE_VAULT_PUBKEY BRIDGE_VAULT_PRIKEY BRIDGE_VAULT_PUBKEYS \
    BRIDGE_VAULT_PRIKEYS BRIDGE_VAULT_M BRIDGE_VAULT_OPERATOR_PRIKEYS \
    BRIDGE_VAULT_OPERATOR_URLS BRIDGE_L0_URL BRIDGE_ISSUANCE_PUBKEY \
    BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE NOTIFY_ENABLED NOTIFY_HMAC_KEY \
    NOTIFY_HMAC_KEY_FILE UPGRADE_ORDER L1_BOOTSTRAP_PUBKEYS L1_BOOTSTRAP_SAT \
    L0_GENESIS_ALLOW_JAR_MISMATCH; do
    unset "$_v" 2>/dev/null || true
done
for _v in $(compgen -e 2>/dev/null | grep -E '^BRIDGE_VAULTS_' || true); do
    unset "$_v" 2>/dev/null || true
done
unset _v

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

predictor_pubkey() { # [$1=seed] → valid PQ validator pubkey hex from the built jar
    local jar cache
    jar="$(ls "$ROOT"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
    [ -n "$jar" ] || return 1
    cache="${TMPDIR:-/tmp}/bigtangle-genesis-payout/cp-$(basename "$jar" .jar)"
    java -cp "$cache/BOOT-INF/classes:$cache/BOOT-INF/lib/*" \
        net.bigtai.tools.ValidatorKeyTool pubkey "${1:-$(printf '44%.0s' $(seq 1 32))}" 2>/dev/null \
        | sed -n 's/^VALIDATOR_PUBKEY=//p' | head -n 1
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
    local wd out out2 a b csv hc1 hc2 rc csvpub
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
    # A genesis CSV changes the predicted hash deterministically.
    csv="$wd/genesis.csv"
    csvpub="$(predictor_pubkey || true)"
    [ -n "$csvpub" ] || csvpub="$a"
    printf 'address,pubkey,value\n,%s,5000\n' "$csvpub" > "$csv"
    out="$(L0_GENESIS_CSV="$csv" GENESIS_VALIDATORS="$a:32000000000" "$PROD/genesis-hash.sh" 2>&1)" || true
    hc1="$(printf '%s\n' "$out" | sed -n 's/^EXPECTED_GENESIS=//p' | head -1)"
    out2="$(L0_GENESIS_CSV="$csv" GENESIS_VALIDATORS="$a:32000000000" "$PROD/genesis-hash.sh" 2>&1)" || true
    hc2="$(printf '%s\n' "$out2" | sed -n 's/^EXPECTED_GENESIS=//p' | head -1)"
    if printf '%s\n' "$hc1" | grep -qE '^[0-9a-f]{64}$' \
        && [ -n "$h1" ] && [ "$hc1" != "$h1" ] && [ "$hc1" = "$hc2" ] \
        && printf '%s\n' "$out" | grep -q '^GENESIS_OUTPUTS=1$' \
        && printf '%s\n' "$out" | grep -q '^GENESIS_VALUE_SAT=5000$'; then
        pass "genesis-hash.sh predicts a deterministic CSV genesis that differs from the default"
    else
        fail "genesis-hash.sh predicts a deterministic CSV genesis that differs from the default" \
            "default=$h1 csv=$hc1 csv2=$hc2 out=$out"
    fi
    # The predictor jar must belong to IMAGE_TAG unless the override is set.
    out="$(IMAGE_TAG=9.9.9 GENESIS_VALIDATORS="$a:32000000000" "$PROD/genesis-hash.sh" 2>&1)" \
        && rc=0 || rc=$?
    if [ "$rc" -ne 0 ] && printf '%s\n' "$out" | grep -q 'does not match IMAGE_TAG'; then
        pass "genesis-hash.sh refuses a predictor jar that does not match IMAGE_TAG"
    else
        fail "genesis-hash.sh refuses a predictor jar that does not match IMAGE_TAG" "rc=$rc out=$out"
    fi
    out="$(IMAGE_TAG=9.9.9 L0_GENESIS_ALLOW_JAR_MISMATCH=true \
        GENESIS_VALIDATORS="$a:32000000000" "$PROD/genesis-hash.sh" 2>&1)" \
        && rc=0 || rc=$?
    if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -q 'EXPECTED_GENESIS=' \
        && printf '%s\n' "$out" | grep -q 'L0_GENESIS_ALLOW_JAR_MISMATCH=true'; then
        pass "genesis-hash.sh explicit override accepts a deliberate jar/IMAGE_TAG mismatch"
    else
        fail "genesis-hash.sh explicit override accepts a deliberate jar/IMAGE_TAG mismatch" "rc=$rc out=$out"
    fi
    out="$(L0_EXEC_JAR="$wd/missing.jar" "$PROD/genesis-hash.sh" 2>&1 || true)"
    if printf '%s\n' "$out" | grep -q 'not found:'; then
        pass "genesis-hash.sh reports a missing exec jar clearly"
    else
        fail "genesis-hash.sh reports a missing exec jar clearly" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_reads_any_readable_node() {
    local wd out rc old new
    wd="$(mktemp -d)"
    old="$(printf '%064d' 0 | tr '0' 'a')"
    new="$(printf '%064d' 0 | tr '0' 'b')"
    write_hash_stub "$wd/hash.sh" "$new"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2); CNAMES=(c1 c2); DBNS=(db1 db2); DB_USERNAME=root
        pg_container_of() { echo "pg$1"; }
        remote() {
            case "$1" in
                h1) return 0 ;;
                h2)
                    case "$*" in
                        *"SELECT encode(hash"*) printf '%s\n' "$old" ;;
                    esac
                    return 0 ;;
            esac
        }
        unset L0_PREVIOUS_GENESIS_HASH
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -q 'differs from old' \
        && printf '%s\n' "$out" | grep -q 'old hash from db2@h2 (1 readable database(s))'; then
        pass "L0 reset hash preflight reads the old hash from any readable node"
    else
        fail "L0 reset hash preflight reads the old hash from any readable node" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_previous_hash_override() {
    local wd scenario out rc old new override
    wd="$(mktemp -d)"
    old="$(printf '%064d' 0 | tr '0' 'a')"
    new="$(printf '%064d' 0 | tr '0' 'b')"
    override="$(printf '%064d' 0 | tr '0' 'c')"
    write_hash_stub "$wd/hash.sh" "$new"
    for scenario in missing-no-override missing-with-override conflict same malformed; do
        rm -f "$wd/out"
        (
            set +e
            load_prod_funcs "$wd/f.sh" || exit 90
            source "$wd/f.sh" >/dev/null 2>&1 || exit 91
            set +e
            HOSTS=(h1 h2); CNAMES=(c1 c2); DBNS=(db1 db2); DB_USERNAME=root
            pg_container_of() { echo pg; }
            unset L0_PREVIOUS_GENESIS_HASH
            case "$scenario" in
                missing-no-override) remote() { :; } ;;
                missing-with-override)
                    remote() { :; }
                    L0_PREVIOUS_GENESIS_HASH="$old" ;;
                conflict)
                    remote() { printf '%s\n' "$old"; }
                    L0_PREVIOUS_GENESIS_HASH="$override" ;;
                same)
                    remote() { :; }
                    L0_PREVIOUS_GENESIS_HASH="$new" ;;
                malformed)
                    remote() { printf '%s\n' "$old"; }
                    L0_PREVIOUS_GENESIS_HASH="not-a-hash" ;;
            esac
            L0_GENESIS_HASH_CMD="$wd/hash.sh"
            ( genesis_hash_preflight ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        case "$scenario" in
            missing-no-override)
                if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'cannot read the old L0 genesis hash'; then
                    pass "L0 reset hash preflight refuses when no database is readable and no override is set"
                else
                    fail "L0 reset hash preflight refuses when no database is readable and no override is set" "out=$out"
                fi ;;
            missing-with-override)
                if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -q 'differs from old'; then
                    pass "L0 reset hash preflight uses L0_PREVIOUS_GENESIS_HASH when every database is gone"
                else
                    fail "L0 reset hash preflight uses L0_PREVIOUS_GENESIS_HASH when every database is gone" "out=$out"
                fi ;;
            conflict)
                if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'conflicts with the readable L0 database'; then
                    pass "L0 reset hash preflight refuses L0_PREVIOUS_GENESIS_HASH conflicting with a readable database"
                else
                    fail "L0 reset hash preflight refuses L0_PREVIOUS_GENESIS_HASH conflicting with a readable database" "out=$out"
                fi ;;
            same)
                if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'SAME L0 genesis'; then
                    pass "L0 reset hash preflight refuses an override equal to the predicted genesis"
                else
                    fail "L0 reset hash preflight refuses an override equal to the predicted genesis" "out=$out"
                fi ;;
            malformed)
                if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'must be a 64-character hex'; then
                    pass "L0 reset hash preflight refuses a malformed L0_PREVIOUS_GENESIS_HASH"
                else
                    fail "L0 reset hash preflight refuses a malformed L0_PREVIOUS_GENESIS_HASH" "out=$out"
                fi ;;
        esac
    done
    rm -rf "$wd"
}

t_hash_preflight_refuses_conflicting_old_hashes() {
    local wd out rc old old2 new
    wd="$(mktemp -d)"
    old="$(printf '%064d' 0 | tr '0' 'a')"
    old2="$(printf '%064d' 0 | tr '0' 'c')"
    new="$(printf '%064d' 0 | tr '0' 'b')"
    write_hash_stub "$wd/hash.sh" "$new"
    (
        set +e
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2); CNAMES=(c1 c2); DBNS=(db1 db2); DB_USERNAME=root
        pg_container_of() { echo pg; }
        remote() {
            case "$1" in
                h1) printf '%s\n' "$old" ;;
                h2) printf '%s\n' "$old2" ;;
            esac
        }
        unset L0_PREVIOUS_GENESIS_HASH
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s\n' "$out" | grep -q 'disagree on the old genesis hash'; then
        pass "L0 reset hash preflight refuses conflicting readable old genesis hashes"
    else
        fail "L0 reset hash preflight refuses conflicting readable old genesis hashes" "out=$out"
    fi
    rm -rf "$wd"
}

t_hash_preflight_csv_alias_allow_change() {
    local wd out rc old new a
    wd="$(mktemp -d)"
    old="$(printf '%064d' 0 | tr '0' 'a')"
    new="$(printf '%064d' 0 | tr '0' 'b')"
    a="aa$(printf 'bb%.0s' $(seq 1 31))"
    printf 'address,pubkey,value\n,%s,5000\n' "$a" > "$wd/genesis.csv"
    cat > "$wd/hash.sh" <<EOS
#!/bin/sh
printf 'genesis_validators=%s\n' "\${GENESIS_VALIDATORS:-}" > "$wd/seen"
printf 'l0_genesis_csv=%s\n' "\${L0_GENESIS_CSV:-}" >> "$wd/seen"
case "\${L0_GENESIS_CSV:-}" in
    *genesis.csv) echo "EXPECTED_GENESIS=$new" ;;
    *) echo "EXPECTED_GENESIS=$old" ;;
esac
EOS
    chmod +x "$wd/hash.sh"
    (
        set +e
        unset GENESIS_VALIDATORS
        L0_GENESIS_VALIDATORS="alias:1"
        load_prod_funcs "$wd/f.sh" || exit 90
        source "$wd/f.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2); CNAMES=(c1 c2); DBNS=(db1 db2); DB_USERNAME=root
        GENESIS_CSV="$wd/genesis.csv"
        ALLOW_GENESIS_CHANGE=true
        pg_container_of() { echo pg; }
        remote() {
            case "$*" in
                *"SELECT encode(hash"*) printf '%s\n' "$old" ;;
            esac
            return 0
        }
        L0_GENESIS_HASH_CMD="$wd/hash.sh"
        ( genesis_hash_preflight ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
        printf 'resolved=%s\n' "${GENESIS_VALIDATORS:-}" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -q 'differs from old' \
        && printf '%s\n' "$out" | grep -qx 'resolved=alias:1' \
        && grep -qx 'genesis_validators=alias:1' "$wd/seen" \
        && grep -qx "l0_genesis_csv=$wd/genesis.csv" "$wd/seen"; then
        pass "L0 reset hash preflight honors L0_GENESIS_VALIDATORS alias, CSV and ALLOW_GENESIS_CHANGE"
    else
        fail "L0 reset hash preflight honors L0_GENESIS_VALIDATORS alias, CSV and ALLOW_GENESIS_CHANGE" \
            "out=$out seen=$(cat "$wd/seen" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_genesis_hash_cache_refresh() {
    local wd jar sha1 sha2 stamp
    wd="$(mktemp -d)"
    if ! command -v zip >/dev/null 2>&1; then
        fail "genesis-hash.sh refreshes its unpacked cache when the jar changes" "zip command missing"
        rm -rf "$wd"; return
    fi
    jar="$wd/layer0-server-0.6.126-exec.jar"
    mkdir -p "$wd/build1/BOOT-INF/classes/net/bigtai/layer0/server/tools" \
        "$wd/build1/META-INF/maven/net.bigtai/layer0-server"
    printf 'v1' > "$wd/build1/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class"
    printf 'version=0.6.126\n' > "$wd/build1/META-INF/maven/net.bigtai/layer0-server/pom.properties"
    ( cd "$wd/build1" && zip -qr "$jar" . )
    sha1="$(sha256sum "$jar" | awk '{print $1}')"
    TMPDIR="$wd/tmp" L0_EXEC_JAR="$jar" GENESIS_VALIDATORS="x:1" \
        "$PROD/genesis-hash.sh" >/dev/null 2>&1 || true
    stamp="$wd/tmp/bigtangle-genesis-payout/cp-layer0-server-0.6.126-exec"
    if [ "$(cat "$stamp/.jar-sha256" 2>/dev/null || true)" != "$sha1" ] \
        || [ "$(cat "$stamp/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class" 2>/dev/null || true)" != "v1" ]; then
        fail "genesis-hash.sh refreshes its unpacked cache when the jar changes" \
            "first cache unpack did not match jar sha ${sha1:0:12}"
        rm -rf "$wd"; return
    fi
    mkdir -p "$wd/build2/BOOT-INF/classes/net/bigtai/layer0/server/tools" \
        "$wd/build2/META-INF/maven/net.bigtai/layer0-server"
    printf 'v2' > "$wd/build2/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class"
    printf 'version=0.6.126\n' > "$wd/build2/META-INF/maven/net.bigtai/layer0-server/pom.properties"
    ( cd "$wd/build2" && zip -qr "$wd/jar2.zip" . )
    cp "$wd/jar2.zip" "$jar"
    sha2="$(sha256sum "$jar" | awk '{print $1}')"
    TMPDIR="$wd/tmp" L0_EXEC_JAR="$jar" GENESIS_VALIDATORS="x:1" \
        "$PROD/genesis-hash.sh" >/dev/null 2>&1 || true
    if [ "$sha1" != "$sha2" ] \
        && [ "$(cat "$stamp/.jar-sha256" 2>/dev/null || true)" = "$sha2" ] \
        && [ "$(cat "$stamp/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class" 2>/dev/null || true)" = "v2" ]; then
        pass "genesis-hash.sh refreshes its unpacked cache when the jar changes"
    else
        fail "genesis-hash.sh refreshes its unpacked cache when the jar changes" \
            "stamp=$(cat "$stamp/.jar-sha256" 2>/dev/null || true) sha1=$sha1 sha2=$sha2 class=$(cat "$stamp/BOOT-INF/classes/net/bigtai/layer0/server/tools/GenesisHashTool.class" 2>/dev/null || true)"
    fi
    rm -rf "$wd"
}

t_payout_tools_ignore_stale_genesis_env() {
    local wd jar cache cp gpub gv seed1 seed2 s1 s2 s3 p1 p2 p3 a1 a2 a3
    local out clean_hash clean_script stale_hash stale_script rc dout iout
    local stale tiny a
    wd="$(mktemp -d)"
    jar="$(ls "$ROOT"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | sort -V | tail -1 || true)"
    if [ -z "$jar" ]; then
        fail "payout tools ignore stale BIGT_AI_GENESIS_CSV aliases" "no layer0-server exec jar (run mvn -q -DskipTests package -am -pl layer0-server)"
        rm -rf "$wd"; return
    fi
    cache="${TMPDIR:-/tmp}/bigtangle-genesis-payout/cp-$(basename "$jar" .jar)"
    cp="$cache/BOOT-INF/classes:$cache/BOOT-INF/lib/*"
    gpub="$(sed -n 's/^.*genesisPub = "\(.*\)";/\1/p' "$ROOT/bigt-ai-core/src/main/java/net/bigtai/params/MainNetParams.java" | head -1)"
    if [ -z "$gpub" ]; then
        fail "payout tools ignore stale BIGT_AI_GENESIS_CSV aliases" "cannot read MainNet genesisPub"
        rm -rf "$wd"; return
    fi
    a="ab$(printf 'cd%.0s' $(seq 1 31))"
    stale="$wd/stale-genesis.csv"
    printf 'address,pubkey,value\n,%s,5000\n' "$a" > "$stale"
    mkdir -p "$wd/keys"
    printf 'GENESIS_PUBKEYS=%s\nEXPECTED_GENESIS=%064d\n' "$gpub" 0 > "$wd/keys/genesis-2of3.env"
    seed1="$(printf '11%.0s' $(seq 1 32))"
    seed2="$(printf '22%.0s' $(seq 1 32))"
    gv="ee$(printf 'ff%.0s' $(seq 1 31)):32000000000"
    out="$(GENESIS_KEYDIR="$wd/keys" GENESIS_SEEDS="$seed1,$seed2" \
        GENESIS_VALIDATORS="$gv" GENESIS_CSV="$stale" \
        "$PROD/genesis-payout.sh" genesis 2>&1)" || true
    clean_hash="$(printf '%s\n' "$out" | sed -n 's/^EXPECTED_GENESIS=//p' | head -1)"
    clean_script="$(printf '%s\n' "$out" | sed -n 's/^GENESIS_SCRIPT_HEX=//p' | head -1)"
    out="$(BIGT_AI_GENESIS_CSV="$stale" BIGTANGLE_GENESIS_CSV="$stale" \
        GENESIS_KEYDIR="$wd/keys" GENESIS_SEEDS="$seed1,$seed2" \
        GENESIS_VALIDATORS="$gv" GENESIS_CSV="$stale" \
        "$PROD/genesis-payout.sh" genesis 2>&1)" || true
    stale_hash="$(printf '%s\n' "$out" | sed -n 's/^EXPECTED_GENESIS=//p' | head -1)"
    stale_script="$(printf '%s\n' "$out" | sed -n 's/^GENESIS_SCRIPT_HEX=//p' | head -1)"
    if printf '%s\n' "$clean_hash" | grep -qE '^[0-9a-f]{64}$' \
        && [ -n "$clean_script" ] && [ "$clean_hash" = "$stale_hash" ] \
        && [ "$clean_script" = "$stale_script" ] \
        && printf '%s\n' "$out" | grep -q '^GENESIS_VALUE_SAT=100000000000000000$'; then
        pass "genesis-payout.sh genesis ignores stale BIGT_AI_GENESIS_CSV/BIGTANGLE_GENESIS_CSV"
    else
        fail "genesis-payout.sh genesis ignores stale BIGT_AI_GENESIS_CSV/BIGTANGLE_GENESIS_CSV" \
            "clean=$clean_hash/$clean_script stale=$stale_hash/$stale_script"
    fi

    # Generate three self-consistent ceremony-like key files for initprodtest.
    s1="$seed1"; s2="$seed2"; s3="$(printf '33%.0s' $(seq 1 32))"
    p1="$(java -cp "$cp" net.bigtai.tools.ValidatorKeyTool pubkey "$s1" 2>/dev/null | sed -n 's/^VALIDATOR_PUBKEY=//p' | head -1)"
    a1="$(java -cp "$cp" net.bigtai.tools.ValidatorKeyTool pubkey "$s1" 2>/dev/null | sed -n 's/^ADDRESS=//p' | head -1)"
    p2="$(java -cp "$cp" net.bigtai.tools.ValidatorKeyTool pubkey "$s2" 2>/dev/null | sed -n 's/^VALIDATOR_PUBKEY=//p' | head -1)"
    a2="$(java -cp "$cp" net.bigtai.tools.ValidatorKeyTool pubkey "$s2" 2>/dev/null | sed -n 's/^ADDRESS=//p' | head -1)"
    p3="$(java -cp "$cp" net.bigtai.tools.ValidatorKeyTool pubkey "$s3" 2>/dev/null | sed -n 's/^VALIDATOR_PUBKEY=//p' | head -1)"
    a3="$(java -cp "$cp" net.bigtai.tools.ValidatorKeyTool pubkey "$s3" 2>/dev/null | sed -n 's/^ADDRESS=//p' | head -1)"
    if [ -z "$p1" ] || [ -z "$p2" ] || [ -z "$p3" ]; then
        fail "payout tools ignore stale BIGT_AI_GENESIS_CSV aliases" "cannot derive fixture validator keys"
        rm -rf "$wd"; return
    fi
    for i in 1 2 3; do
        eval "seed=\$s$i pub=\$p$i addr=\$a$i"
        printf 'GENESIS_SEED=%s\nGENESIS_PUBKEY=%s\nGENESIS_ADDRESS=%s\n' "$seed" "$pub" "$addr" \
            > "$wd/keys/genesis-$((i - 1)).env"
        chmod 600 "$wd/keys/genesis-$((i - 1)).env"
    done
    printf 'GENESIS_PUBKEYS=%s\nEXPECTED_GENESIS=%s\n' "$gpub" "$clean_hash" > "$wd/keys/genesis-2of3.env"

    tiny="$wd/tiny.csv"
    printf 'address,pubkey,value\n,%s,1000000\n' "$p1" > "$tiny"
    dout="$(BIGT_AI_GENESIS_CSV="$stale" BIGTANGLE_GENESIS_CSV="$stale" \
        GENESIS_KEYDIR="$wd/keys" GENESIS_SEEDS="$seed1,$seed2" \
        GENESIS_VALIDATORS="$gv" GENESIS_CSV="$tiny" \
        "$PROD/genesis-payout.sh" dryrun 2>&1)" && rc=0 || rc=$?
    if [ "$rc" -ne 0 ] && printf '%s\n' "$dout" | grep -q 'CHANGE_SAT=99999999' \
        && ! printf '%s\n' "$dout" | grep -q 'exceeds the genesis value' \
        && printf '%s\n' "$dout" | grep -q 'of the 3 genesis seeds match'; then
        pass "genesis-payout.sh dryrun ignores stale genesis CSV env and uses the code-default genesis"
    else
        fail "genesis-payout.sh dryrun ignores stale genesis CSV env and uses the code-default genesis" \
            "rc=$rc out=$dout"
    fi

    iout="$(BIGT_AI_GENESIS_CSV="$stale" BIGTANGLE_GENESIS_CSV="$stale" \
        GENESIS_KEYDIR="$wd/keys" GENESIS_VALIDATORS="$gv" \
        "$PROD/initprodtest.sh" check 2>&1)" && rc=0 || rc=$?
    if printf '%s\n' "$iout" | grep -q 'PASS: recomputed genesis matches ceremony record' \
        && printf '%s\n' "$iout" | grep -q 'PASS: genesis value = 1e17 sat' \
        && printf '%s\n' "$iout" | grep -q 'PASS: single genesis output' \
        && ! printf '%s\n' "$iout" | grep -q 'genesis hash mismatch'; then
        pass "initprodtest.sh check ignores stale genesis CSV env and evaluates the code-default genesis"
    else
        fail "initprodtest.sh check ignores stale genesis CSV env and evaluates the code-default genesis" \
            "rc=$rc out=$iout"
    fi
    rm -rf "$wd"
}

t_payout_tool_jar_version_guard() {
    local wd out rc csv
    wd="$(mktemp -d)"
    csv="$wd/csv"
    mkdir -p "$wd/keys"
    printf 'GENESIS_PUBKEYS=x\nEXPECTED_GENESIS=%064d\n' 0 > "$wd/keys/genesis-2of3.env"
    printf 'address,pubkey,value\n' > "$csv"
    out="$(IMAGE_TAG=9.9.9 GENESIS_KEYDIR="$wd/keys" GENESIS_SEEDS=aa,bb \
        GENESIS_CSV="$csv" GENESIS_VALIDATORS=x:1 \
        "$PROD/genesis-payout.sh" genesis 2>&1)" && rc=0 || rc=$?
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'does not match IMAGE_TAG=9.9.9'; then
        pass "genesis-payout.sh refuses a predictor jar that does not match IMAGE_TAG"
    else
        fail "genesis-payout.sh refuses a predictor jar that does not match IMAGE_TAG" "rc=$rc out=$out"
    fi
    out="$(IMAGE_TAG=9.9.9 GENESIS_KEYDIR="$wd/keys" \
        "$PROD/initprodtest.sh" check 2>&1)" && rc=0 || rc=$?
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'predictor jar version' \
        && printf '%s' "$out" | grep -q 'does not match IMAGE_TAG=9.9.9'; then
        pass "initprodtest.sh refuses a predictor jar that does not match IMAGE_TAG"
    else
        fail "initprodtest.sh refuses a predictor jar that does not match IMAGE_TAG" "rc=$rc out=$out"
    fi
    rm -rf "$wd"
}

t_hostile_env_sanitized() {
    local out rc
    out="$(env ORDER_GENESIS_CSV=/x BRIDGE_VAULTS_X_VAULTPUBKEYHEX=deadbeef \
        BRIDGE_VAULTS_X_VAULTM=2 GENESIS_CSV=/nonexistent/genesis.csv \
        L0_GENESIS_HASH_CMD=/nonexistent/hash.sh \
        L0_RESET_TEST_ONLY=t_hash_preflight_accepts_different_genesis \
        bash "$0" 2>&1)" && rc=0 || rc=$?
    if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -q '^PASS L0 reset hash preflight accepts'; then
        pass "l0-reset-test sanitizes hostile caller reset variables"
    else
        fail "l0-reset-test sanitizes hostile caller reset variables" "rc=$rc out=$out"
    fi
}

if [ -n "${L0_RESET_TEST_ONLY:-}" ]; then
    for _t in ${L0_RESET_TEST_ONLY//,/ }; do "$_t"; done
else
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
    t_hash_preflight_reads_any_readable_node
    t_hash_preflight_previous_hash_override
    t_hash_preflight_refuses_conflicting_old_hashes
    t_hash_preflight_csv_alias_allow_change
    t_genesis_hash_cache_refresh
    t_payout_tools_ignore_stale_genesis_env
    t_payout_tool_jar_version_guard
    t_hostile_env_sanitized
fi

echo "l0-reset-test: $PASSED passed, $([ "$FAIL" = 0 ] && echo 0 || echo failed)"
exit "$FAIL"
