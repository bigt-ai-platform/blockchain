#!/usr/bin/env bash
# Stub-harness for the 2026-12-26 bridge reset-guard fixes (no docker/hosts).
# Covers: live-config capture, KEEP_BIG=0 non-BIG lock fixture, legacy reset
# retirement, L0 start_one keystore/key fallback, reset weak-subjectivity pin
# refusal, SOCIAL explicit image tag / image-pull-before-down / DB-password
# capture+refusal / API-key refusal, L0/ORDER preflight-before-down ordering,
# cached-image fallback/single pull reuse, and genesis5 explicit-tag refusal.
# Run from the repo root or any directory.
set -u

# Keep caller reset/deploy variables from leaking into the stub harness (an
# exported ORDER_GENESIS_CSV exits prod-order.sh during load, a stale
# L0_GENESIS_HASH_CMD/GENESIS_CSV/BRIDGE_VAULTS_* changes other tests).
for _v in GENESIS_CSV GENESIS_VALIDATORS L0_GENESIS_VALIDATORS L0_GENESIS_CSV \
    L0_GENESIS_HASH_CMD L0_EXEC_JAR IMAGE_TAG L0_IMAGE ORDER_IMAGE SOCIAL_IMAGE \
    ALLOW_GENESIS_CHANGE ALLOW_STALE_GENESIS ALLOW_NO_APIKEY ALLOW_NO_VALIDATOR \
    ALLOW_SINGLE_HOST_QUORUM ALLOW_KAFKA_PURGE_SKIP ALLOW_SKIP_BIG_SNAPSHOT \
    ALLOW_NO_L1_BOOTSTRAP ALLOW_CARRYOVER_UNSAFE ALLOW_BIG_SNAPSHOT_DIVERGENCE \
    L0_PREVIOUS_GENESIS_HASH L0_RESET_WITH_L1 ORDER_RESET_WITH_L0 \
    SOCIAL_RESET_WITH_L0 ORDER_RESET_KEEP_BIG ORDER_RESET_CARRYOVER \
    ORDER_GENESIS_CSV GENESIS_KEYDIR GENESIS_SEEDS GENESIS_PUBKEYS \
    BRIDGE_BOOTSTRAP_STATES L0_DUTY_MIGRATE_ARGS ORDER_DUTY_MIGRATE_ARGS \
    SOCIAL_DUTY_MIGRATE_ARGS SERVER_APIKEY SERVER_NET DB_PASSWORD DB_USERNAME \
    DB_NAME POS_VALIDATOR_KEY POS_VALIDATOR_KEYS POS_VALIDATOR_KEYFILE \
    POS_VALIDATOR_KEY_PASSWORD_FILE POS_DUTY RUN_KAFKA KAFKA_PURGE_SCRIPT \
    BRIDGE_VAULT_PUBKEY BRIDGE_VAULT_PRIKEY BRIDGE_VAULT_PUBKEYS \
    BRIDGE_VAULT_PRIKEYS BRIDGE_VAULT_M BRIDGE_VAULT_OPERATOR_PRIKEYS \
    BRIDGE_VAULT_OPERATOR_URLS BRIDGE_L0_URL BRIDGE_ISSUANCE_PUBKEY \
    BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE NOTIFY_ENABLED NOTIFY_CHAIN \
    NOTIFY_NODES NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE NOTIFY_REQUIRE_SIGNATURE \
    UPGRADE_ORDER L1_BOOTSTRAP_PUBKEYS L1_BOOTSTRAP_SAT ORDER_INIT_PEGIN \
    ORDER_PREVIOUS_L0_GENESIS SOCIAL_PREVIOUS_L0_GENESIS \
    POS_WEAKSUBJECTIVITYCHECKPOINT L0_GENESIS_ALLOW_JAR_MISMATCH; do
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
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

pass() { PASSED=$((PASSED + 1)); echo "PASS $1"; }
fail() { FAIL=1; echo "FAIL $1${2:+: $2}"; }

# Load a prod script's function definitions without running its dispatch.
load_funcs() { # $1=script $2=dest
    local script="$1" dest="$2" end
    end="$(grep -n '^case "${1:-}" in' "$script" | head -n 1 | cut -d: -f1)"
    [ -n "$end" ] || { echo "cannot find dispatch in $script" >&2; return 1; }
    sed -n "1,$((end - 1))p" "$script" > "$dest"
    # Genesis-hash preflight is covered by l0-reset-test.sh; keep this harness
    # focused on the older reset guards and preflight ordering.
    if [ "$(basename "$script")" = prod.sh ]; then
        printf '\ngenesis_hash_preflight() { :; }\n' >> "$dest"
    fi
}

# A Kafka purge helper that is executable but whose read-only broker check
# fails (simulates an unreachable broker / bad SSH). Records the check call.
make_fake_kafka_helper() { # $1=path $2=log
    mkdir -p "$(dirname "$1")"
    cat > "$1" <<EOF
#!/bin/sh
case "\$1" in
  check)
    echo "check:\${KAFKA_CHAINS}" >> "$2"
    echo "[prod-kafka] FAIL: no reachable broker (run: \$0 up)" >&2
    exit 1 ;;
  purge)
    echo "purge:\${KAFKA_CHAINS}" >> "$2"
    exit 0 ;;
esac
exit 0
EOF
    chmod +x "$1"
}

# A Kafka purge helper whose broker list would succeed but whose controller
# quorum check fails (two of three voters unreachable). Records the check.
make_fake_kafka_quorum_helper() { # $1=path $2=log
    mkdir -p "$(dirname "$1")"
    cat > "$1" <<EOF
#!/bin/sh
case "\$1" in
  check)
    echo "list-ok:\${KAFKA_CHAINS}" >> "$2"
    echo "quorum-fail:\${KAFKA_CHAINS}" >> "$2"
    echo "[prod-kafka] FAIL: controller quorum unavailable: only 1/3 voter controller(s) reachable (need majority 2)" >&2
    exit 1 ;;
  purge)
    echo "purge:\${KAFKA_CHAINS}" >> "$2"
    exit 0 ;;
esac
exit 0
EOF
    chmod +x "$1"
}

# ---- F3: snapshot_big KEEP_BIG=0 with a non-BIG lock ------------------------
t_keep_big_zero() {
    local wd out rc
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        remote() { return 1; }
        log() { :; }
        query_big_ledger() {
            local sql; sql="$(cat)"
            case "$sql" in
                *"FROM outputs o"*) printf 'addrA,1000000\n' ;;
                *"FROM vault"*) printf 'aaaa:0,500,mytok\n' ;;
                *) : ;;
            esac
        }
        ORDER_BIG_SNAPSHOT_DIR="$wd/snap"
        ORDER_BIG_SNAPSHOT_DIR="$wd/snap" ORDER_RESET_KEEP_BIG=0 ORDER_RESET_CARRYOVER=1 \
            ORDER_RESET_TOKENS_CARRIED=false
        snapshot_big 0
        printf 'rc=%s\nheader=%s\nrows=%s\n' "$?" \
            "$(head -n 1 "$BIG_BRIDGE_LOCKS_FILE" 2>/dev/null)" \
            "$(sed -n '2p' "$BIG_BRIDGE_LOCKS_FILE" 2>/dev/null)"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "0" ] \
        && printf '%s\n' "$out" | grep -qx 'header=outpoint,amount,token,status' \
        && printf '%s\n' "$out" | grep -qx 'rows=aaaa:0,500,mytok,carried'; then
        pass "F3 KEEP_BIG=0 non-BIG lock snapshot succeeds"
    else
        fail "F3 KEEP_BIG=0 non-BIG lock snapshot succeeds" "$out"
    fi
    rm -rf "$wd"
}

t_carryover_guard() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        remote() { return 1; }
        log() { :; }
        query_big_ledger() {
            local sql; sql="$(cat)"
            case "$sql" in
                *"FROM outputs o"*) printf 'addrA,1000000\n' ;;
                *"FROM vault"*) printf 'aaaa:0,500,mytok\n' ;;
                *) : ;;
            esac
        }
        ORDER_BIG_SNAPSHOT_DIR="$wd/snap"
        ORDER_RESET_KEEP_BIG=1 ORDER_RESET_CARRYOVER=1 ORDER_RESET_TOKENS_CARRIED=false
        snapshot_big 0 > "$wd/out1" 2>&1
        echo "rc1=$?" >> "$wd/out1"
        ORDER_RESET_KEEP_BIG=1 ORDER_RESET_CARRYOVER=1 ORDER_RESET_TOKENS_CARRIED=true
        snapshot_big 0 > "$wd/out2" 2>&1
        echo "rc2=$?" >> "$wd/out2"
        cat "$wd/out1" "$wd/out2"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -q 'rc1=1' \
        && printf '%s\n' "$out" | grep -q 'rc2=0'; then
        pass "F3 carry-over still refuses non-BIG lock unless tokens carried"
    else
        fail "F3 carry-over still refuses non-BIG lock unless tokens carried" "$out"
    fi
    rm -rf "$wd"
}

# ---- F4: legacy reset script is retired -------------------------------------
t_legacy_retired() {
    local wd out rc1 rc2
    wd="$(mktemp -d)"
    for mode in "--yes" "--yes --dry-run"; do
        out="$(ORDER_RESET_SNAPSHOT_DIR="$wd/snap" ORDER_RESET_WITH_L0=true \
            bash "$PROD/prod-order-reset.sh" reset $mode 2>&1)"
        rc=$?
        if [ "$rc" != "1" ] || ! printf '%s' "$out" | grep -q 'retired'; then
            fail "F4 prod-order-reset.sh reset $mode refuses immediately" "rc=$rc out=$out"
            rm -rf "$wd"; return
        fi
        if [ -d "$wd/snap" ]; then
            fail "F4 prod-order-reset.sh reset $mode touches no snapshot" "snapshot dir created"
            rm -rf "$wd"; return
        fi
    done
    pass "F4 prod-order-reset.sh reset is retired before any work"
    rm -rf "$wd"
}

# ---- F1: capture live container config before down --------------------------
t_social_capture() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset DB_PASSWORD SERVER_APIKEY BRIDGE_VAULT_PUBKEYS BRIDGE_VAULT_PUBKEY \
            BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE \
            NOTIFY_ENABLED NOTIFY_HMAC_KEY POS_VALIDATOR_KEY POS_VALIDATOR_KEYS
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        live_env_value() {
            case "$3" in
                SERVER_APIKEY) printf 'api-secret' ;;
                DB_PASSWORD) printf 'db-secret' ;;
                BRIDGE_VAULTPUBKEYHEXLIST) printf 'vpub1,vpub2' ;;
                BRIDGE_VAULTM) printf '2' ;;
                BRIDGE_ISSUANCEPUBKEYHEX) printf 'ipub' ;;
                BRIDGE_ISSUANCEPRIKEYHEX) printf 'ipri' ;;
                BRIDGE_TRUSTEDL0SOURCE) printf 'true' ;;
                NOTIFY_ENABLED) printf 'true' ;;
                NOTIFY_HMAC_KEY) printf 'notify-key' ;;
                POS_VALIDATOR_KEY) printf 'val-hex-seed' ;;
                *) : ;;
            esac
        }
        inherit_mount() { :; }
        capture_live_node_config 0
        printf 'api=%s\ndbpw=%s\nvpub=%s\nvm=%s\ni_pub=%s\ni_pri=%s\ntrusted=%s\nnotify=%s\nkey=%s\n' \
            "${SERVER_APIKEY:-}" "${DB_PASSWORD:-}" "${BRIDGE_VAULT_PUBKEYS:-}" "${BRIDGE_VAULT_M:-}" \
            "${BRIDGE_ISSUANCE_PUBKEY:-}" "${BRIDGE_ISSUANCE_PRIKEY:-}" \
            "${BRIDGE_TRUSTED_L0_SOURCE:-}" "${NOTIFY_ENABLED:-}" "${PKEYS[0]:-}"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'api=api-secret' \
        && printf '%s\n' "$out" | grep -qx 'dbpw=db-secret' \
        && printf '%s\n' "$out" | grep -qx 'vpub=vpub1,vpub2' \
        && printf '%s\n' "$out" | grep -qx 'vm=2' \
        && printf '%s\n' "$out" | grep -qx 'i_pub=ipub' \
        && printf '%s\n' "$out" | grep -qx 'i_pri=ipri' \
        && printf '%s\n' "$out" | grep -qx 'trusted=true' \
        && printf '%s\n' "$out" | grep -qx 'notify=true' \
        && printf '%s\n' "$out" | grep -qx 'key=val-hex-seed'; then
        pass "F1 SOCIAL capture preserves live bridge/API/validator config"
    else
        fail "F1 SOCIAL capture preserves live bridge/API/validator config" "$out"
    fi
    rm -rf "$wd"
}

t_order_capture() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        live_env_value() {
            case "$3" in
                SERVER_APIKEY) printf 'api-secret' ;;
                DB_PASSWORD) printf 'db-secret' ;;
                BRIDGE_VAULTPUBKEYHEXLIST) printf 'vpub1,vpub2' ;;
                BRIDGE_VAULTM) printf '2' ;;
                BRIDGE_ISSUANCEPUBKEYHEX) printf 'ipub' ;;
                BRIDGE_ISSUANCEPRIKEYHEX) printf 'ipri' ;;
                BRIDGE_TRUSTEDL0SOURCE) printf 'true' ;;
                NOTIFY_ENABLED) printf 'true' ;;
                NOTIFY_HMAC_KEY) printf 'notify-key' ;;
                POS_VALIDATOR_KEY) printf 'val-hex-seed' ;;
                *) : ;;
            esac
        }
        inherit_mount() { :; }
        capture_live_node_config 0
        printf 'api=%s\ndbpw=%s\nvpub=%s\nvm=%s\ni_pub=%s\ni_pri=%s\ntrusted=%s\nnotify=%s\nkey=%s\n' \
            "${SERVER_APIKEY:-}" "${DB_PASSWORD:-}" "${BRIDGE_VAULT_PUBKEYS:-}" "${BRIDGE_VAULT_M:-}" \
            "${BRIDGE_ISSUANCE_PUBKEY:-}" "${BRIDGE_ISSUANCE_PRIKEY:-}" \
            "${BRIDGE_TRUSTED_L0_SOURCE:-}" "${NOTIFY_ENABLED:-}" "${PKEYS[0]:-}"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'api=api-secret' \
        && printf '%s\n' "$out" | grep -qx 'dbpw=db-secret' \
        && printf '%s\n' "$out" | grep -qx 'vpub=vpub1,vpub2' \
        && printf '%s\n' "$out" | grep -qx 'vm=2' \
        && printf '%s\n' "$out" | grep -qx 'i_pub=ipub' \
        && printf '%s\n' "$out" | grep -qx 'i_pri=ipri' \
        && printf '%s\n' "$out" | grep -qx 'trusted=true' \
        && printf '%s\n' "$out" | grep -qx 'notify=true' \
        && printf '%s\n' "$out" | grep -qx 'key=val-hex-seed'; then
        pass "F1 ORDER capture preserves live bridge/API/DB/validator config"
    else
        fail "F1 ORDER capture preserves live bridge/API/DB/validator config" "$out"
    fi
    rm -rf "$wd"
}

t_prod_capture() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset POS_WEAKSUBJECTIVITYCHECKPOINT SERVER_APIKEY DB_PASSWORD \
            BRIDGE_VAULT_PUBKEYS BRIDGE_VAULT_PUBKEY POS_VALIDATOR_KEY POS_VALIDATOR_KEYS
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        live_env_value() {
            case "$3" in
                SERVER_APIKEY) printf 'api-secret' ;;
                DB_PASSWORD) printf 'db-secret' ;;
                BRIDGE_VAULTPUBKEYHEXLIST) printf 'vpub1,vpub2' ;;
                BRIDGE_VAULTM) printf '2' ;;
                BRIDGE_VAULTPRIKEYHEXLIST) printf 'one-node-key' ;;
                BRIDGE_VAULTOPERATORURLS) printf 'https://l0-a,https://l0-b' ;;
                POS_WEAKSUBJECTIVITYCHECKPOINT) printf '4:abc' ;;
                NOTIFY_ENABLED) printf 'true' ;;
                NOTIFY_HMAC_KEY) printf 'notify-key' ;;
                POS_VALIDATOR_KEY) printf 'val-hex-seed' ;;
                *) : ;;
            esac
        }
        inherit_mount() { :; }
        remote() {
            case "$*" in
                *"docker inspect -f"*)
                    printf 'BRIDGE_VAULTS_ORDERMATCH_VAULTPUBKEYHEXLIST=vpub-chain\n'
                    printf 'BRIDGE_VAULTS_ORDERMATCH_VAULTPRIKEYHEXLIST=chain-node-key\n'
                    ;;
            esac
            return 0
        }
        capture_live_node_config 0
        has_bridge_vault_config && has=yes || has=no
        printf 'api=%s\ndbpw=%s\nvpub=%s\nvm=%s\nvpri=%s\nopurls=%s\nwsc=%s\nnotify=%s\nkey=%s\ncapkey=%s\ntam=%s\nhas=%s\n' \
            "${SERVER_APIKEY:-}" "${DB_PASSWORD:-}" "${BRIDGE_VAULT_PUBKEYS:-}" "${BRIDGE_VAULT_M:-}" \
            "${CAPTURED_VAULTPRIKEYS[0]:-}" "${BRIDGE_VAULT_OPERATOR_URLS:-}" \
            "${POS_WEAKSUBJECTIVITYCHECKPOINT:-}" "${NOTIFY_ENABLED:-}" "${PKEYS[0]:-}" \
            "${CAPTURED_VAULTPRIKEYS[0]:-}" \
            "$(printf '%s' "${CAPTURED_PER_CHAIN_ENV[0]:-}" | tr '\n' ';')" "$has"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'api=api-secret' \
        && printf '%s\n' "$out" | grep -qx 'dbpw=db-secret' \
        && printf '%s\n' "$out" | grep -qx 'vpub=vpub1,vpub2' \
        && printf '%s\n' "$out" | grep -qx 'vm=2' \
        && printf '%s\n' "$out" | grep -qx 'vpri=one-node-key' \
        && printf '%s\n' "$out" | grep -qx 'opurls=https://l0-a,https://l0-b' \
        && printf '%s\n' "$out" | grep -qx 'wsc=' \
        && printf '%s\n' "$out" | grep -qx 'notify=true' \
        && printf '%s\n' "$out" | grep -qx 'key=val-hex-seed' \
        && printf '%s\n' "$out" | grep -q '^tam=.*BRIDGE_VAULTS_ORDERMATCH_VAULTPUBKEYHEXLIST=vpub-chain' \
        && printf '%s\n' "$out" | grep -qx 'has=yes'; then
        pass "F1 L0 capture preserves live bridge/API/DB/validator/per-chain config"
    else
        fail "F1 L0 capture preserves live bridge/API/DB/validator/per-chain config" "$out"
    fi
    rm -rf "$wd"
}

t_social_missing_vault_refused() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        SOCIAL_RESET_WITH_L0=true
        IMAGE_TAG=0.6.126
        SERVER_APIKEY=api
        GENESIS_VALIDATORS="validator:1"
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        capture_live_node_config() { :; }
        capture_live_genesis_bootstrap() { :; }
        node_has_validator_key() { return 0; }
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo db >> "$wd/trace"; }
        purge_kafka() { echo kafka >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) >"$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'no bridge vault configuration' \
        && [ ! -e "$wd/trace" ]; then
        pass "F1 SOCIAL reset refuses missing vault before cmd_down"
    else
        fail "F1 SOCIAL reset refuses missing vault before cmd_down" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_social_bootstrap_without_vault() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        POS_VALIDATOR_KEY=valkey
        L1_BOOTSTRAP_PUBKEYS=l1boot
        L1_BOOTSTRAP_SAT=1
        BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_PUBKEY=''
        live_env_value() { :; }
        inherit_mount() { :; }
        ensure_db() { :; }
        ensure_hazelcast_firewall() { :; }
        ensure_peer_firewall() { :; }
        ensure_caddy() { :; }
        remote() {
            case "$*" in
                *"docker run"*) printf '%s\n' "$*" > "$wd/run" ;;
            esac
            return 0
        }
        start_one 0 > "$wd/log" 2>&1
        echo "rc=$?" > "$wd/rc"
    )
    out="$(cat "$wd/rc" 2>/dev/null) $(grep -o "BRIDGE_BOOTSTRAP_STATES='[^']*'" "$wd/run" 2>/dev/null | head -1) $(grep -c "BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB='" "$wd/run" 2>/dev/null)"
    if [ "$out" = "rc=0 BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set' 1" ]; then
        pass "F1 SOCIAL start_one forwards bootstrap spec without a vault"
    else
        fail "F1 SOCIAL start_one forwards bootstrap spec without a vault" "$out $(tail -3 "$wd/log" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_order_bootstrap_without_vault() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        POS_VALIDATOR_KEY=valkey
        SERVER_APIKEY=api
        BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_PUBKEY=''
        live_env_value() { :; }
        inherit_mount() { :; }
        ensure_db() { :; }
        ensure_hazelcast_firewall() { :; }
        ensure_peer_firewall() { :; }
        ensure_caddy() { :; }
        remote() {
            case "$*" in
                *"docker run"*) printf '%s\n' "$*" > "$wd/run"; return 0 ;;
                *"docker inspect"*) return 0 ;;
                *"test -s"*) return 1 ;;
                *) return 0 ;;
            esac
        }
        start_one 0 > "$wd/log" 2>&1
        echo "rc=$?" > "$wd/rc"
    )
    out="$(cat "$wd/rc" 2>/dev/null) $(grep -o "BRIDGE_BOOTSTRAP_STATES='[^']*'" "$wd/run" 2>/dev/null | head -1)"
    if [ "$out" = "rc=0 BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'" ]; then
        pass "F1 ORDER start_one forwards bootstrap spec without a vault"
    else
        fail "F1 ORDER start_one forwards bootstrap spec without a vault" "$out $(tail -3 "$wd/log" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- Latest review: production L1 nodes enable anchor posting ------------
t_social_anchor_active() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        POS_VALIDATOR_KEY=valkey
        SERVER_APIKEY=api
        DB_PASSWORD=db-secret
        BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
        BRIDGE_TRUSTED_L0_SOURCE=true
        BRIDGE_ISSUANCE_PUBKEY=ipub
        BRIDGE_ISSUANCE_PRIKEY=ipri
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_M=''
        BRIDGE_VAULT_PUBKEY=''
        SOCIAL_IMAGE_PULLED=true
        live_env_value() { :; }
        inherit_mount() { :; }
        ensure_db() { :; }
        ensure_hazelcast_firewall() { :; }
        ensure_peer_firewall() { :; }
        ensure_caddy() { :; }
        remote() {
            case "$*" in
                *"docker run"*) printf '%s\n' "$*" > "$wd/run"; return 0 ;;
                *) return 0 ;;
            esac
        }
        {
            BRIDGE_VAULT_PUBKEYS='v1,v2'
            BRIDGE_VAULT_M=2
            start_one 0 > "$wd/log1" 2>&1
            echo "rc1=$?"
            echo "a1=$(grep -c -- '-e ANCHOR_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
            echo "b1=$(grep -c -- '-e BRIDGE_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
            BRIDGE_VAULT_PUBKEYS=''
            BRIDGE_VAULT_PUBKEY='vpub'
            rm -f "$wd/run"
            start_one 0 > "$wd/log2" 2>&1
            echo "rc2=$?"
            echo "a2=$(grep -c -- '-e ANCHOR_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
            echo "b2=$(grep -c -- '-e BRIDGE_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
        } > "$wd/out" 2>&1
    )
    out="$(cat "$wd/out" 2>/dev/null)"
    if printf '%s\n' "$out" | grep -qx 'rc1=0' \
        && printf '%s\n' "$out" | grep -qx 'a1=1' \
        && printf '%s\n' "$out" | grep -qx 'b1=1' \
        && printf '%s\n' "$out" | grep -qx 'rc2=0' \
        && printf '%s\n' "$out" | grep -qx 'a2=1' \
        && printf '%s\n' "$out" | grep -qx 'b2=1'; then
        pass "latest SOCIAL start_one enables anchor posting in both vault modes"
    else
        fail "latest SOCIAL start_one enables anchor posting in both vault modes" \
            "$out $(tail -3 "$wd/log1" 2>/dev/null) $(tail -3 "$wd/log2" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_order_anchor_active() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        POS_VALIDATOR_KEY=valkey
        SERVER_APIKEY=api
        DB_PASSWORD=db-secret
        BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
        BRIDGE_TRUSTED_L0_SOURCE=true
        BRIDGE_ISSUANCE_PUBKEY=ipub
        BRIDGE_ISSUANCE_PRIKEY=ipri
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_M=''
        BRIDGE_VAULT_PUBKEY=''
        ORDER_IMAGE_PULLED=true
        live_env_value() { :; }
        inherit_mount() { :; }
        ensure_db() { :; }
        ensure_hazelcast_firewall() { :; }
        ensure_peer_firewall() { :; }
        ensure_caddy() { :; }
        remote() {
            case "$*" in
                *"docker run"*) printf '%s\n' "$*" > "$wd/run"; return 0 ;;
                *"docker inspect"*) return 0 ;;
                *"test -s"*) return 1 ;;
                *) return 0 ;;
            esac
        }
        {
            BRIDGE_VAULT_PUBKEYS='v1,v2'
            BRIDGE_VAULT_M=2
            start_one 0 > "$wd/log1" 2>&1
            echo "rc1=$?"
            echo "a1=$(grep -c -- '-e ANCHOR_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
            echo "b1=$(grep -c -- '-e BRIDGE_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
            BRIDGE_VAULT_PUBKEYS=''
            BRIDGE_VAULT_PUBKEY='vpub'
            rm -f "$wd/run"
            start_one 0 > "$wd/log2" 2>&1
            echo "rc2=$?"
            echo "a2=$(grep -c -- '-e ANCHOR_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
            echo "b2=$(grep -c -- '-e BRIDGE_ACTIVE=true' "$wd/run" 2>/dev/null || true)"
        } > "$wd/out" 2>&1
    )
    out="$(cat "$wd/out" 2>/dev/null)"
    if printf '%s\n' "$out" | grep -qx 'rc1=0' \
        && printf '%s\n' "$out" | grep -qx 'a1=1' \
        && printf '%s\n' "$out" | grep -qx 'b1=1' \
        && printf '%s\n' "$out" | grep -qx 'rc2=0' \
        && printf '%s\n' "$out" | grep -qx 'a2=1' \
        && printf '%s\n' "$out" | grep -qx 'b2=1'; then
        pass "latest ORDER start_one enables anchor posting in both vault modes"
    else
        fail "latest ORDER start_one enables anchor posting in both vault modes" \
            "$out $(tail -3 "$wd/log1" 2>/dev/null) $(tail -3 "$wd/log2" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_prod_missing_vault_refused() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        unset BRIDGE_BOOTSTRAP_STATES BRIDGE_VAULT_PUBKEYS BRIDGE_VAULT_M BRIDGE_VAULT_PUBKEY POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        remote() { return 1; }
        cmd_down() { echo down >> "$wd/trace"; }
        ( cmd_reset --yes ) >"$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'no bridge vault configuration' \
        && [ ! -e "$wd/trace" ]; then
        pass "F1 L0 reset refuses missing vault before cmd_down"
    else
        fail "F1 L0 reset refuses missing vault before cmd_down" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

t_order_missing_vault_refused() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        ORDER_RESET_WITH_L0=true
        ORDER_RESET_KEEP_BIG=0
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        unset BRIDGE_BOOTSTRAP_STATES BRIDGE_VAULT_PUBKEYS BRIDGE_VAULT_M BRIDGE_VAULT_PUBKEY
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        require_apikey_gate() { :; }
        snapshot_big() { return 0; }
        capture_live_genesis_bootstrap() { :; }
        init_setup_preflight() { :; }
        init_setup_require_bootstrap() { :; }
        capture_live_node_config() { :; }
        pull_image() { :; }
        node_has_validator_key() { return 0; }
        cmd_down() { echo down >> "$wd/trace"; }
        ( cmd_reset --yes ) >"$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'no bridge vault configuration' \
        && [ ! -e "$wd/trace" ]; then
        pass "F1 ORDER reset refuses missing vault before cmd_down"
    else
        fail "F1 ORDER reset refuses missing vault before cmd_down" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F1 (sixteenth pass): L0 start_one keystore with no hex key -------------
t_prod_start_one_keystore_no_hex() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset POS_VALIDATOR_KEY POS_VALIDATOR_KEYS POS_VALIDATOR_KEYFILE POS_VALIDATOR_KEY_PASSWORD_FILE
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        PKEYS=()
        POS_DUTY=true
        SERVER_APIKEY=api
        BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_PUBKEY=''
        POS_WEAKSUBJECTIVITYCHECKPOINT=''
        live_env_value() { :; }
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
    out="$(cat "$wd/rc" 2>/dev/null) $(grep -o "POS_VALIDATORKEYFILE='[^']*'" "$wd/run" 2>/dev/null | head -1)"
    if [ "$out" = "rc=0 POS_VALIDATORKEYFILE='/validator-keystore.json'" ]; then
        pass "F1 L0 start_one uses a host keystore without a hex key"
    else
        fail "F1 L0 start_one uses a host keystore without a hex key" "$out $(tail -3 "$wd/log" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F2 (sixteenth pass): L0 reset refuses an exported weak-subjectivity pin -
t_prod_reset_refuses_wsc() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        POS_WEAKSUBJECTIVITYCHECKPOINT=4:abc
        unset BRIDGE_BOOTSTRAP_STATES
        cmd_down() { echo down >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'POS_WEAKSUBJECTIVITYCHECKPOINT' \
        && [ ! -e "$wd/trace" ]; then
        pass "F2 L0 reset refuses an exported weak-subjectivity checkpoint"
    else
        fail "F2 L0 reset refuses an exported weak-subjectivity checkpoint" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F3 (sixteenth pass): SOCIAL reset requires an explicit IMAGE_TAG ------
t_social_reset_requires_image_tag() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset IMAGE_TAG
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        SOCIAL_RESET_WITH_L0=true
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        cmd_down() { echo down >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'IMAGE_TAG is unset' \
        && [ ! -e "$wd/trace" ]; then
        pass "F3 SOCIAL reset requires an explicit IMAGE_TAG before any work"
    else
        fail "F3 SOCIAL reset requires an explicit IMAGE_TAG before any work" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F4 (sixteenth pass): SOCIAL passes the DB password as env, not CLI ----
t_social_start_one_db_password_env() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset DB_PASSWORD
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        DB_PASSWORD=db-secret
        POS_VALIDATOR_KEY=valkey
        SERVER_APIKEY=api
        BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
        BRIDGE_VAULT_PUBKEYS=''
        BRIDGE_VAULT_PUBKEY=''
        live_env_value() { :; }
        inherit_mount() { :; }
        ensure_db() { :; }
        ensure_hazelcast_firewall() { :; }
        ensure_peer_firewall() { :; }
        ensure_caddy() { :; }
        remote() {
            case "$*" in
                *"docker run"*) printf '%s\n' "$*" > "$wd/run"; return 0 ;;
            esac
            return 0
        }
        start_one 0 > "$wd/log" 2>&1
        echo "rc=$?" > "$wd/rc"
    )
    out="$(cat "$wd/rc" 2>/dev/null) $(grep -o "DB_PASSWORD='[^']*'" "$wd/run" 2>/dev/null | head -1) $(grep -c -- '--db.password=' "$wd/run" 2>/dev/null || true)"
    if [ "$out" = "rc=0 DB_PASSWORD='db-secret' 0" ]; then
        pass "F4 SOCIAL start_one passes DB_PASSWORD as env, not a CLI argument"
    else
        fail "F4 SOCIAL start_one passes DB_PASSWORD as env, not a CLI argument" "$out $(tail -3 "$wd/log" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F4 (sixteenth pass): SOCIAL capture recovers legacy --db.password -----
t_social_capture_db_password_from_args() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset DB_PASSWORD
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        DB_PASSWORD_EXPLICIT=false
        live_env_value() { :; }
        inherit_mount() { :; }
        remote() {
            case "$*" in
                *"Config.Cmd"*) printf '%s\n' '--db.username=root --db.password=arg-secret' ;;
            esac
            return 0
        }
        capture_live_node_config 0
        printf 'dbpw=%s\n' "${DB_PASSWORD:-}"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'dbpw=arg-secret'; then
        pass "F4 SOCIAL capture recovers DB_PASSWORD from legacy container args"
    else
        fail "F4 SOCIAL capture recovers DB_PASSWORD from legacy container args" "$out"
    fi
    rm -rf "$wd"
}

# ---- F4 (sixteenth pass): SOCIAL reset refuses unreadable live DB password --
t_social_missing_db_password_refused() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset DB_PASSWORD
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        DB_PASSWORD_EXPLICIT=false
        IMAGE_TAG=0.6.126
        SOCIAL_RESET_WITH_L0=true
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        live_env_value() { :; }
        remote() { return 1; }
        inherit_mount() { :; }
        cmd_down() { echo down >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'cannot read the live DB password' \
        && [ ! -e "$wd/trace" ]; then
        pass "F4 SOCIAL reset refuses an unreadable live DB password before cmd_down"
    else
        fail "F4 SOCIAL reset refuses an unreadable live DB password before cmd_down" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F5 (sixteenth pass): SOCIAL reset refuses a missing API key ------------
t_social_missing_api_key_refused() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        unset SERVER_APIKEY
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        IMAGE_TAG=0.6.126
        SOCIAL_RESET_WITH_L0=true
        GENESIS_VALIDATORS="validator:1"
        SERVER_NET=Mainnet
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        live_env_value() { :; }
        capture_live_node_config() { :; }
        node_has_validator_key() { return 0; }
        capture_live_genesis_bootstrap() { :; }
        cmd_down() { echo down >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    local rc; rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'no API key' \
        && [ ! -e "$wd/trace" ]; then
        pass "F5 SOCIAL reset refuses a missing API key before cmd_down"
    else
        fail "F5 SOCIAL reset refuses a missing API key before cmd_down" "out=$out trace=$(cat "$wd/trace" 2>/dev/null)"
    fi
    rm -rf "$wd"
}

# ---- F3 (sixteenth pass): SOCIAL reset pulls the image before cmd_down -----
t_social_pull_before_down() {
    local wd out rc trace
    wd="$(mktemp -d)"
    (
        set +e
        unset IMAGE_TAG
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        IMAGE_TAG=0.6.126
        SOCIAL_RESET_WITH_L0=true
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        DB_PASSWORD=explicit-secret
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        capture_live_node_config() { :; }
        node_has_validator_key() { return 0; }
        capture_live_genesis_bootstrap() { :; }
        kafka_purge_preflight() { :; }
        reset_pg_preflight() { :; }
        pull_all() { echo pull >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo db >> "$wd/trace"; }
        purge_kafka() { echo kafka >> "$wd/trace"; }
        cmd_up() {
            echo up >> "$wd/trace"
            printf '%s\n' "${SOCIAL_DUTY_MIGRATE_ARGS:-}" > "$wd/duty"
        }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    local pline dline bline kline uline
    pline="$(printf '%s\n' "$trace" | grep -n '^pull$' | head -1 | cut -d: -f1)"
    dline="$(printf '%s\n' "$trace" | grep -n '^down$' | head -1 | cut -d: -f1)"
    bline="$(printf '%s\n' "$trace" | grep -n '^db$' | head -1 | cut -d: -f1)"
    kline="$(printf '%s\n' "$trace" | grep -n '^kafka$' | head -1 | cut -d: -f1)"
    uline="$(printf '%s\n' "$trace" | grep -n '^up$' | head -1 | cut -d: -f1)"
    if [ "$rc" = "0" ] && [ -n "$pline" ] && [ -n "$dline" ] && [ -n "$bline" ] \
        && [ -n "$kline" ] && [ -n "$uline" ] \
        && [ "$pline" -lt "$dline" ] && [ "$dline" -lt "$bline" ] \
        && [ "$bline" -lt "$kline" ] && [ "$kline" -lt "$uline" ] \
        && grep -q 'pos.duty.migrateLegacy=true' "$wd/duty" \
        && grep -q 'pos.duty.migrateLegacyFloorEpoch=0' "$wd/duty"; then
        pass "F3 SOCIAL reset pulls the pinned image before cmd_down"
    else
        fail "F3 SOCIAL reset pulls the pinned image before cmd_down" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

# ---- Latest review: L0/ORDER preflights run before cmd_down -----------------
t_prod_reset_preflights_before_down() {
    local wd out rc hook trace
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        reset_pg_preflight() { :; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        validate_genesis_local() { echo genesis >> "$wd/trace"; }
        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        pg_container_of() { echo pg; }
        remote() { echo drop >> "$wd/trace"; }
        KAFKA_PURGE_SCRIPT="$wd/kafka.sh"
        cmd_up() {
            echo up >> "$wd/trace"
            printf '%s\n' "${L0_DUTY_MIGRATE_ARGS:-}" > "$wd/duty"
        }
        printf '#!/bin/sh\necho kafka_purge >> "%s"\n' "$wd/trace" > "$wd/kafka.sh"
        chmod +x "$wd/kafka.sh"
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    local gline qline pline kline dline sline dropline upline
    gline="$(printf '%s\n' "$trace" | grep -n '^genesis$' | head -1 | cut -d: -f1)"
    qline="$(printf '%s\n' "$trace" | grep -n '^quorum$' | head -1 | cut -d: -f1)"
    pline="$(printf '%s\n' "$trace" | grep -n '^pull$' | head -1 | cut -d: -f1)"
    kline="$(printf '%s\n' "$trace" | grep -n '^kafka_check$' | head -1 | cut -d: -f1)"
    dline="$(printf '%s\n' "$trace" | grep -n '^down$' | head -1 | cut -d: -f1)"
    sline="$(printf '%s\n' "$trace" | grep -n '^stage$' | head -1 | cut -d: -f1)"
    dropline="$(printf '%s\n' "$trace" | grep -n '^drop$' | head -1 | cut -d: -f1)"
    upline="$(printf '%s\n' "$trace" | grep -n '^up$' | head -1 | cut -d: -f1)"
    if [ "$rc" = "0" ] \
        && [ -n "$gline" ] && [ -n "$qline" ] && [ -n "$pline" ] && [ -n "$kline" ] \
        && [ -n "$dline" ] && [ -n "$sline" ] && [ -n "$dropline" ] && [ -n "$upline" ] \
        && [ "$gline" -lt "$qline" ] && [ "$qline" -lt "$pline" ] && [ "$pline" -lt "$kline" ] \
        && [ "$kline" -lt "$dline" ] && [ "$dline" -lt "$sline" ] && [ "$sline" -lt "$dropline" ] \
        && [ "$dropline" -lt "$upline" ] \
        && grep -q 'pos.duty.migrateLegacy=true' "$wd/duty" \
        && grep -q 'pos.duty.migrateLegacyFloorEpoch=0' "$wd/duty"; then
        pass "preflight L0 reset validates genesis/quorum/pull/Kafka before cmd_down, stages genesis after"
    else
        fail "preflight L0 reset validates genesis/quorum/pull/Kafka before cmd_down, stages genesis after" "out=$out trace=$trace"
    fi

    for hook in validate_genesis_local check_quorum_layout pull_all kafka_purge_preflight; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
            source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            L0_RESET_WITH_L1=true
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            GENESIS_CSV="$wd/genesis.csv"
            SERVER_APIKEY=api
            POS_VALIDATOR_KEY=val
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
            capture_live_node_config() { :; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            validate_genesis_local() { echo genesis >> "$wd/trace"; }
            stage_genesis_agreement() { echo stage >> "$wd/trace"; }
            pull_all() { echo pull >> "$wd/trace"; }
            kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            pg_container_of() { echo pg; }
            remote() { echo drop >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            case "$hook" in
                validate_genesis_local) validate_genesis_local() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
                check_quorum_layout) check_quorum_layout() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
                pull_all) pull_all() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
                kafka_purge_preflight) kafka_purge_preflight() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
            esac
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "injected $hook failure" \
            && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
            pass "preflight L0 $hook failure leaves containers/databases untouched"
        else
            fail "preflight L0 $hook failure leaves containers/databases untouched" "out=$out trace=$trace"
        fi
    done

    # Staging failure happens only after cmd_down (the live nodes are already
    # stopped) and still leaves every database and Kafka topic untouched.
    rm -f "$wd/trace" "$wd/out"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        reset_pg_preflight() { :; }
        validate_genesis_local() { echo genesis >> "$wd/trace"; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        stage_genesis_agreement() { echo stage_fail >> "$wd/trace"; die "injected stage failure"; }
        pg_container_of() { echo pg; }
        remote() { echo drop >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'injected stage failure' \
        && printf '%s\n' "$trace" | grep -qx 'down' \
        && ! printf '%s\n' "$trace" | grep -qE '^(drop|up)$'; then
        pass "L0 genesis staging failure after cmd_down leaves databases/topics untouched"
    else
        fail "L0 genesis staging failure after cmd_down leaves databases/topics untouched" "out=$out trace=$trace"
    fi

    # A failed image pull must not touch the staged genesis CSV on any host.
    rm -f "$wd/trace" "$wd/out"
    printf 'old-genesis-bytes\n' > "$wd/remote-genesis.csv"
    printf 'new-genesis-bytes\n' > "$wd/genesis.csv"
    local genesis_sum
    genesis_sum="$(sha256sum "$wd/genesis.csv" | awk '{print $1}')"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        GENESIS_EXPECTED_SHA256="$genesis_sum"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        ensure_genesis() { echo stage >> "$wd/trace"; cp "$GENESIS_CSV" "$wd/remote-genesis.csv"; }
        pull_all() { echo pull_fail >> "$wd/trace"; die "injected pull failure"; }
        kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        pg_container_of() { echo pg; }
        remote() { echo remote >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'injected pull failure' \
        && [ "$(cat "$wd/remote-genesis.csv")" = "old-genesis-bytes" ] \
        && ! printf '%s\n' "$trace" | grep -qE '^(stage|down|drop|up)$'; then
        pass "L0 failed image pull leaves the remote genesis CSV unchanged"
    else
        fail "L0 failed image pull leaves the remote genesis CSV unchanged" "out=$out trace=$trace remote=$(cat "$wd/remote-genesis.csv")"
    fi

    # A local CSV checksum mismatch is refused before any host is touched.
    rm -f "$wd/trace" "$wd/out"
    printf 'mismatch-genesis-bytes\n' > "$wd/genesis.csv"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        GENESIS_EXPECTED_SHA256="0000000000000000000000000000000000000000000000000000000000000000"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        ensure_genesis() { echo stage >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        remote() { echo remote >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'GENESIS_EXPECTED_SHA256' \
        && ! printf '%s\n' "$trace" | grep -qE '^(stage|pull|down|remote|up)$'; then
        pass "L0 local genesis checksum mismatch is refused before any host work"
    else
        fail "L0 local genesis checksum mismatch is refused before any host work" "out=$out trace=$trace"
    fi

    # Missing IMAGE_TAG is refused before any preflight or destructive step.
    rm -f "$wd/trace" "$wd/out"
    (
        set +e
        unset IMAGE_TAG
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        cmd_down() { echo down >> "$wd/trace"; }
        remote() { echo drop >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'IMAGE_TAG is unset' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
        pass "preflight L0 reset refuses a missing IMAGE_TAG before any work"
    else
        fail "preflight L0 reset refuses a missing IMAGE_TAG before any work" "out=$out trace=$trace"
    fi

    rm -f "$wd/trace" "$wd/out"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=true
        KAFKA_PURGE_SCRIPT="$wd/no-such-kafka.sh"
        unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
        capture_live_node_config() { :; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        check_genesis_agreement() { echo genesis >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        pg_container_of() { echo pg; }
        remote() { echo drop >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka purge helper not found' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
        pass "preflight L0 reset refuses a missing Kafka helper before cmd_down"
    else
        fail "preflight L0 reset refuses a missing Kafka helper before cmd_down" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

# ---- Latest review: L0 Kafka preflight refuses a silent purge skip --------
t_prod_kafka_preflight_before_down() {
    local wd out rc trace scenario
    wd="$(mktemp -d)"
    for scenario in deny allow; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT
            load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
            source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            L0_RESET_WITH_L1=true
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            GENESIS_CSV="$wd/genesis.csv"
            SERVER_APIKEY=api
            POS_VALIDATOR_KEY=val
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
            case "$scenario" in
                deny) RUN_KAFKA=false ;;
                allow) RUN_KAFKA=false; ALLOW_KAFKA_PURGE_SKIP=true ;;
            esac
            KAFKA_PURGE_SCRIPT="$wd/no-such-kafka.sh"
            capture_live_node_config() { :; }
            reset_pg_preflight() { :; }
            validate_genesis_local() { echo genesis >> "$wd/trace"; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            stage_genesis_agreement() { echo stage >> "$wd/trace"; }
            pull_all() { echo pull >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            pg_container_of() { echo pg; }
            remote() { echo drop >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        case "$scenario" in
            deny)
                if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka purge skipped' \
                    && printf '%s' "$out" | grep -q 'ALLOW_KAFKA_PURGE_SKIP=true' \
                    && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
                    pass "L0 reset refuses RUN_KAFKA=false without ALLOW_KAFKA_PURGE_SKIP before cmd_down"
                else
                    fail "L0 reset refuses RUN_KAFKA=false without ALLOW_KAFKA_PURGE_SKIP before cmd_down" "out=$out trace=$trace"
                fi ;;
            allow)
                if [ "$rc" = "0" ] \
                    && printf '%s' "$out" | grep -q 'WARN: Kafka purge skipped' \
                    && printf '%s\n' "$trace" | grep -qx 'down' \
                    && printf '%s\n' "$trace" | grep -qx 'drop' \
                    && printf '%s\n' "$trace" | grep -qx 'up'; then
                    pass "L0 reset allows RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true"
                else
                    fail "L0 reset allows RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true" "out=$out trace=$trace"
                fi ;;
        esac
    done
    rm -rf "$wd"
}

t_order_reset_preflights_before_down() {
    local wd out rc hook trace pull_line quorum_line kafka_line down_line drop_line purge_line up_line
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        ORDER_RESET_WITH_L0=true
        ORDER_RESET_KEEP_BIG=0
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        POS_VALIDATOR_KEY=val
        ORDER_INIT_PEGIN=0
        unset BRIDGE_BOOTSTRAP_STATES
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        require_apikey_gate() { :; }
        snapshot_big() { return 0; }
        capture_live_genesis_bootstrap() { :; }
        init_setup_preflight() { :; }
        init_setup_require_bootstrap() { :; }
        capture_live_node_config() { :; }
        reset_pg_preflight() { :; }
        pull_image() { echo pull >> "$wd/trace"; }
        node_has_validator_key() { return 0; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo drop >> "$wd/trace"; }
        remote() { echo remote >> "$wd/trace"; }
        purge_kafka() { echo kafka_purge >> "$wd/trace"; }
        cmd_up() {
            echo up >> "$wd/trace"
            printf '%s\n' "${ORDER_DUTY_MIGRATE_ARGS:-}" > "$wd/duty"
        }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    pull_line="$(printf '%s\n' "$trace" | grep -n '^pull$' | tail -1 | cut -d: -f1)"
    quorum_line="$(printf '%s\n' "$trace" | grep -n '^quorum$' | head -1 | cut -d: -f1)"
    kafka_line="$(printf '%s\n' "$trace" | grep -n '^kafka_check$' | head -1 | cut -d: -f1)"
    down_line="$(printf '%s\n' "$trace" | grep -n '^down$' | head -1 | cut -d: -f1)"
    drop_line="$(printf '%s\n' "$trace" | grep -n '^drop$' | head -1 | cut -d: -f1)"
    purge_line="$(printf '%s\n' "$trace" | grep -n '^kafka_purge$' | head -1 | cut -d: -f1)"
    up_line="$(printf '%s\n' "$trace" | grep -n '^up$' | head -1 | cut -d: -f1)"
    if [ "$rc" = "0" ] \
        && [ -n "$pull_line" ] && [ -n "$quorum_line" ] && [ -n "$kafka_line" ] \
        && [ -n "$down_line" ] && [ -n "$drop_line" ] && [ -n "$purge_line" ] \
        && [ "$pull_line" -lt "$quorum_line" ] && [ "$quorum_line" -lt "$kafka_line" ] \
        && [ "$kafka_line" -lt "$down_line" ] && [ "$down_line" -lt "$drop_line" ] \
        && [ "$drop_line" -lt "$purge_line" ] && [ "$purge_line" -lt "$up_line" ] \
        && grep -q 'pos.duty.migrateLegacy=true' "$wd/duty" \
        && grep -q 'pos.duty.migrateLegacyFloorEpoch=0' "$wd/duty"; then
        pass "preflight ORDER reset pulls and validates quorum/Kafka before cmd_down"
    else
        fail "preflight ORDER reset pulls and validates quorum/Kafka before cmd_down" "out=$out trace=$trace"
    fi

    for hook in pull_image check_quorum_layout kafka_purge_preflight; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
            source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            ORDER_RESET_WITH_L0=true
            ORDER_RESET_KEEP_BIG=0
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            SERVER_APIKEY=api
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            POS_VALIDATOR_KEY=val
            ORDER_INIT_PEGIN=0
            unset BRIDGE_BOOTSTRAP_STATES
            previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
            l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
            require_apikey_gate() { :; }
            snapshot_big() { return 0; }
            capture_live_genesis_bootstrap() { :; }
            init_setup_preflight() { :; }
            init_setup_require_bootstrap() { :; }
            capture_live_node_config() { :; }
            reset_pg_preflight() { :; }
            pull_image() { echo pull >> "$wd/trace"; }
            node_has_validator_key() { return 0; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            remote() { echo remote >> "$wd/trace"; }
            purge_kafka() { echo kafka_purge >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            case "$hook" in
                pull_image) pull_image() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
                check_quorum_layout) check_quorum_layout() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
                kafka_purge_preflight) kafka_purge_preflight() { echo fail >> "$wd/trace"; die "injected $hook failure"; } ;;
            esac
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "injected $hook failure" \
            && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
            pass "preflight ORDER $hook failure leaves containers/databases untouched"
        else
            fail "preflight ORDER $hook failure leaves containers/databases untouched" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: L0/ORDER exact DB password refusal -----------------------
t_prod_order_db_password_refusal() {
    local wd out rc script label
    label=""
    wd="$(mktemp -d)"
    for label in "prod.sh" "prod-order.sh"; do
        script="$PROD/$label"
        rm -f "$wd/out"
        out="$(
            set +e
            unset DB_PASSWORD
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            DB_PASSWORD_EXPLICIT=false
            DB_PASSWORD=test1234
            live_env_value() { :; }
            inherit_mount() { :; }
            remote() { return 1; }
            ( capture_live_node_config 0 ) > "$wd/out" 2>&1
            printf 'rc=%s\n' "$?"
            tail -1 "$wd/out"
        )"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        if [ "$rc" = "1" ] \
            && printf '%s' "$out" | grep -q 'cannot read the live DB password'; then
            pass "latest DB-password capture refuses an unreadable live container ($label)"
        else
            fail "latest DB-password capture refuses an unreadable live container ($label)" "$out"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: cached-image fallback and single reused pull ------------
t_order_social_cached_image_fallback() {
    local wd out script label
    wd="$(mktemp -d)"
    for label in "prod.sh" "prod-order.sh" "prod-social.sh"; do
        script="$PROD/$label"
        rm -f "$wd/log"
        out="$(
            set +e
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            IMAGE_TAG=0.6.126
            log() { printf '%s\n' "$*" >> "$wd/log"; }
            remote() {
                case "$*" in
                    *"docker pull"*) return 1 ;;
                    *"docker image inspect"*) return 0 ;;
                esac
                return 1
            }
            ensure_image host >/dev/null 2>&1
            printf 'rc=%s\n' "$?"
        )"
        if [ "$(printf '%s\n' "$out" | tail -1)" = "rc=0" ] \
            && grep -q 'WARN.*reusing the cached image' "$wd/log" 2>/dev/null; then
            pass "latest $label ensure_image falls back to the cached pinned tag"
        else
            fail "latest $label ensure_image falls back to the cached pinned tag" \
                "$out log=$(cat "$wd/log" 2>/dev/null)"
        fi
        # No cached image: both pull and inspect fail.
        out="$(
            set +e
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            IMAGE_TAG=0.6.126
            log() { :; }
            remote() { return 1; }
            ensure_image host >/dev/null 2>&1
            printf 'rc=%s\n' "$?"
        )"
        if [ "$(printf '%s\n' "$out" | tail -1)" = "rc=1" ]; then
            pass "latest $label ensure_image fails when neither pull nor cached tag exists"
        else
            fail "latest $label ensure_image fails when neither pull nor cached tag exists" "$out"
        fi
    done
    rm -rf "$wd"
}

t_order_social_start_one_reuses_image() {
    local wd out rc label script
    wd="$(mktemp -d)"
    for label in "prod-order.sh" "prod-social.sh"; do
        script="$PROD/$label"
        rm -f "$wd/trace"
        (
            set +e
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            POS_VALIDATOR_KEY=valkey
            SERVER_APIKEY=api
            BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
            BRIDGE_VAULT_PUBKEYS=''
            BRIDGE_VAULT_PUBKEY=''
            live_env_value() { :; }
            inherit_mount() { :; }
            ensure_db() { :; }
            ensure_hazelcast_firewall() { :; }
            ensure_peer_firewall() { :; }
            ensure_caddy() { :; }
            ensure_image() { echo pull >> "$wd/trace"; }
            if [ "$label" = "prod-order.sh" ]; then
                ORDER_IMAGE_PULLED=true
            else
                SOCIAL_IMAGE_PULLED=true
            fi
            remote() {
                case "$*" in
                    *"docker run"*) printf '%s\n' "$*" > "$wd/run"; return 0 ;;
                    *"docker inspect"*) return 0 ;;
                    *"test -s"*) return 1 ;;
                esac
                return 0
            }
            start_one 0 > "$wd/log" 2>&1
            echo "rc=$?" > "$wd/rc"
        )
        out="$(cat "$wd/rc" 2>/dev/null) $(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$out" = "rc=0 " ] \
            && ! grep -q 'pos.duty.migrateLegacy' "$wd/run" 2>/dev/null; then
            pass "latest $label start_one reuses the pre-down pinned image pull"
        else
            fail "latest $label start_one reuses the pre-down pinned image pull" "$out $(tail -3 "$wd/log" 2>/dev/null)"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: genesis5 never derives IMAGE_TAG from KEYTOOL_IMAGE ----
t_genesis5_requires_explicit_image_tag() {
    local wd out rc spec
    wd="$(mktemp -d)"
    for spec in "l0 up" "order up-one 0" "all reset --yes"; do
        out="$(env -u IMAGE_TAG \
            KEYTOOL_IMAGE="ghcr.io/bigt-ai-platform/layer0-server:0.6.46" \
            VALIDATORS_DIR="$wd/no-validators" \
            bash "$PROD/validators/genesis5.sh" $spec 2>&1)"
        rc=$?
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'IMAGE_TAG is unset' \
            && ! printf '%s' "$out" | grep -q 'missing .*keystore'; then
            pass "genesis5 $spec refuses an unpinned IMAGE_TAG instead of inheriting KEYTOOL_IMAGE"
        else
            fail "genesis5 $spec refuses an unpinned IMAGE_TAG instead of inheriting KEYTOOL_IMAGE" "rc=$rc out=$out"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: SOCIAL Kafka preflight before cmd_down -----------------
t_social_kafka_preflight_before_down() {
    local wd out rc trace scenario
    wd="$(mktemp -d)"
    for scenario in deny allow missing_helper; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT
            unset NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
                NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES UPGRADE_ORDER
            unset BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE
            load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
            source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            IMAGE_TAG=0.6.126
            SOCIAL_RESET_WITH_L0=true
            GENESIS_VALIDATORS="validator:1"
            SERVER_APIKEY=api
            DB_PASSWORD=explicit-secret
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            case "$scenario" in
                deny) RUN_KAFKA=false ;;
                allow) RUN_KAFKA=false; ALLOW_KAFKA_PURGE_SKIP=true; KAFKA_PURGE_SCRIPT="$wd/no-such-kafka.sh" ;;
                missing_helper) RUN_KAFKA=true; KAFKA_PURGE_SCRIPT="$wd/no-such-kafka.sh" ;;
            esac
            previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
            l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
            capture_live_node_config() { :; }
            reset_pg_preflight() { :; }
            node_has_validator_key() { return 0; }
            capture_live_genesis_bootstrap() { :; }
            pull_all() { echo pull >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        case "$scenario" in
            deny)
                if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka purge skipped' \
                    && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
                    pass "SOCIAL reset refuses RUN_KAFKA=false without ALLOW_KAFKA_PURGE_SKIP before cmd_down"
                else
                    fail "SOCIAL reset refuses RUN_KAFKA=false without ALLOW_KAFKA_PURGE_SKIP before cmd_down" "out=$out trace=$trace"
                fi ;;
            allow)
                if [ "$rc" = "0" ] \
                    && printf '%s\n' "$trace" | grep -qx 'down' \
                    && printf '%s\n' "$trace" | grep -qx 'drop' \
                    && printf '%s\n' "$trace" | grep -qx 'up'; then
                    pass "SOCIAL reset allows RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true"
                else
                    fail "SOCIAL reset allows RUN_KAFKA=false with ALLOW_KAFKA_PURGE_SKIP=true" "out=$out trace=$trace"
                fi ;;
            missing_helper)
                if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka purge helper' \
                    && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
                    pass "SOCIAL reset refuses a missing Kafka helper before cmd_down"
                else
                    fail "SOCIAL reset refuses a missing Kafka helper before cmd_down" "out=$out trace=$trace"
                fi ;;
        esac
    done
    rm -rf "$wd"
}

# ---- Latest review: ORDER validator keystore files checked before cmd_down --
t_order_keystore_preflight_before_down() {
    local wd out rc trace scenario
    wd="$(mktemp -d)"
    printf 'keystore-bytes\n' > "$wd/keystore.json"
    for scenario in missing_keystore missing_password; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset POS_VALIDATOR_KEYS POS_VALIDATOR_KEY UPGRADE_ORDER
            unset NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
                NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES
            unset BRIDGE_BOOTSTRAP_STATES BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY \
                BRIDGE_TRUSTED_L0_SOURCE
            load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
            source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            ORDER_RESET_WITH_L0=true
            ORDER_RESET_KEEP_BIG=0
            ORDER_INIT_PEGIN=0
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            SERVER_APIKEY=api
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            if [ "$scenario" = "missing_keystore" ]; then
                POS_VALIDATOR_KEYFILE="$wd/no-keystore.json"
                POS_VALIDATOR_KEY_PASSWORD_FILE="$wd/keystore.pass"
            else
                POS_VALIDATOR_KEYFILE="$wd/keystore.json"
                POS_VALIDATOR_KEY_PASSWORD_FILE="$wd/no-keystore.pass"
            fi
            previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
            l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
            require_apikey_gate() { :; }
            snapshot_big() { return 0; }
            capture_live_genesis_bootstrap() { :; }
            init_setup_preflight() { :; }
            init_setup_require_bootstrap() { :; }
            capture_live_node_config() { :; }
            pull_image() { echo pull >> "$wd/trace"; }
            node_has_validator_key() { return 0; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            remote() { echo remote >> "$wd/trace"; }
            purge_kafka() { echo kafka_purge >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$rc" = "1" ] \
            && { { [ "$scenario" = "missing_keystore" ] && printf '%s' "$out" | grep -q 'validator keystore file not found'; } \
                || { [ "$scenario" = "missing_password" ] && printf '%s' "$out" | grep -q 'validator keystore password file not found'; }; } \
            && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
            pass "ORDER reset refuses $scenario before cmd_down"
        else
            fail "ORDER reset refuses $scenario before cmd_down" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: UPGRADE_ORDER/notifier preflights in all reset scripts -
t_reset_extra_preflights() {
    local wd label scenario out rc trace pattern
    wd="$(mktemp -d)"
    printf 'genesis-bytes\n' > "$wd/genesis.csv"
    for label in "prod.sh" "prod-order.sh" "prod-social.sh"; do
        for scenario in upgrade_order notify_missing_file notify_short_key; do
            rm -f "$wd/trace" "$wd/out"
            out="$(
                set +e
                unset UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
                    NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES
                unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT \
                    POS_VALIDATOR_KEYFILE POS_VALIDATOR_KEY_PASSWORD_FILE \
                    POS_VALIDATOR_KEYFILES POS_VALIDATOR_KEY_PASSWORD_FILES \
                    BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE
                load_funcs "$PROD/$label" "$wd/funcs.sh" || exit 90
                source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
                set +e
                case "$label" in
                    prod.sh)
                        L0_RESET_WITH_L1=true
                        IMAGE_TAG=0.6.126
                        GENESIS_VALIDATORS="validator:1"
                        GENESIS_CSV="$wd/genesis.csv"
                        SERVER_APIKEY=api
                        POS_VALIDATOR_KEY=val
                        BRIDGE_VAULT_PUBKEYS=vpub
                        BRIDGE_VAULT_M=2
                        capture_live_node_config() { :; }
                        validate_genesis_local() { echo genesis >> "$wd/trace"; }
                        check_quorum_layout() { echo quorum >> "$wd/trace"; }
                        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
                        pull_all() { echo pull >> "$wd/trace"; }
                        kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
                        cmd_down() { echo down >> "$wd/trace"; }
                        pg_container_of() { echo pg; }
                        remote() { echo drop >> "$wd/trace"; }
                        cmd_up() { echo up >> "$wd/trace"; }
                        ;;
                    prod-order.sh)
                        ORDER_RESET_WITH_L0=true
                        ORDER_RESET_KEEP_BIG=0
                        ORDER_INIT_PEGIN=0
                        IMAGE_TAG=0.6.126
                        GENESIS_VALIDATORS="validator:1"
                        SERVER_APIKEY=api
                        POS_VALIDATOR_KEY=val
                        BRIDGE_VAULT_PUBKEYS=vpub
                        BRIDGE_VAULT_M=2
                        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
                        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
                        require_apikey_gate() { :; }
                        snapshot_big() { return 0; }
                        capture_live_genesis_bootstrap() { :; }
                        init_setup_preflight() { :; }
                        init_setup_require_bootstrap() { :; }
                        capture_live_node_config() { :; }
                        pull_image() { echo pull >> "$wd/trace"; }
                        node_has_validator_key() { return 0; }
                        check_quorum_layout() { echo quorum >> "$wd/trace"; }
                        kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
                        cmd_down() { echo down >> "$wd/trace"; }
                        reset_db() { echo drop >> "$wd/trace"; }
                        remote() { echo remote >> "$wd/trace"; }
                        purge_kafka() { echo kafka_purge >> "$wd/trace"; }
                        cmd_up() { echo up >> "$wd/trace"; }
                        ;;
                    prod-social.sh)
                        SOCIAL_RESET_WITH_L0=true
                        IMAGE_TAG=0.6.126
                        GENESIS_VALIDATORS="validator:1"
                        SERVER_APIKEY=api
                        DB_PASSWORD=explicit-secret
                        BRIDGE_VAULT_PUBKEYS=vpub
                        BRIDGE_VAULT_M=2
                        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
                        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
                        capture_live_node_config() { :; }
                        reset_pg_preflight() { :; }
                        node_has_validator_key() { return 0; }
                        capture_live_genesis_bootstrap() { :; }
                        pull_all() { echo pull >> "$wd/trace"; }
                        cmd_down() { echo down >> "$wd/trace"; }
                        reset_db() { echo drop >> "$wd/trace"; }
                        purge_kafka() { echo kafka_purge >> "$wd/trace"; }
                        cmd_up() { echo up >> "$wd/trace"; }
                        ;;
                esac
                case "$scenario" in
                    upgrade_order) UPGRADE_ORDER=9 ;;
                    notify_missing_file) NOTIFY_HMAC_KEY_FILE="$wd/no-such-key" ;;
                    notify_short_key)
                        NOTIFY_ENABLED=true
                        NOTIFY_REQUIRE_SIGNATURE=true
                        NOTIFY_HMAC_KEY=short ;;
                esac
                ( cmd_reset --yes ) > "$wd/out" 2>&1
                printf 'rc=%s\n' "$?"
                cat "$wd/out"
            )"
            rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
            trace="$(cat "$wd/trace" 2>/dev/null || true)"
            case "$scenario" in
                upgrade_order) pattern="bad UPGRADE_ORDER" ;;
                notify_missing_file) pattern="NOTIFY_HMAC_KEY_FILE not found" ;;
                notify_short_key) pattern="NOTIFY_REQUIRE_SIGNATURE=true requires" ;;
            esac
            if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "$pattern" \
                && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
                pass "reset $label refuses $scenario before cmd_down"
            else
                fail "reset $label refuses $scenario before cmd_down" "out=$out trace=$trace"
            fi
        done
    done
    rm -rf "$wd"
}

# ---- Latest review: PostgreSQL preflight on every host before cmd_down -----
t_prod_pg_preflight_before_down() {
    local wd out rc trace scenario pattern
    wd="$(mktemp -d)"
    for scenario in container_down psql_rejected; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT \
                BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE \
                UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
                NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES RUN_KAFKA KAFKA_PURGE_SCRIPT \
                ALLOW_KAFKA_PURGE_SKIP
            load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
            source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            HOSTS=(h1 h2)
            ADVS=(a1 a2)
            CNAMES=(c1 c2)
            DBNS=(db1 db2)
            APORTS=(8080 8080)
            PGCS=(pg1 pg2)
            L0_RESET_WITH_L1=true
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            GENESIS_CSV="$wd/genesis.csv"
            SERVER_APIKEY=api
            POS_VALIDATOR_KEY=val
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            capture_live_node_config() { :; }
            validate_genesis_local() { echo genesis >> "$wd/trace"; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            stage_genesis_agreement() { echo stage >> "$wd/trace"; }
            pull_all() { echo pull >> "$wd/trace"; }
            kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() {
                local host="$1"; shift
                case "$*" in
                    *"docker ps"*)
                        if [ "$host" = h2 ] && [ "$scenario" = container_down ]; then
                            return 1
                        fi
                        return 0 ;;
                    *"psql"*)
                        if [ "$host" = h2 ] && [ "$scenario" = psql_rejected ]; then
                            return 1
                        fi
                        echo 1
                        return 0 ;;
                esac
                echo drop >> "$wd/trace"
                return 0
            }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        case "$scenario" in
            container_down) pattern='postgres container pg2 is not running' ;;
            psql_rejected) pattern='cannot run psql as root in postgres pg2' ;;
        esac
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "$pattern" \
            && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
            pass "L0 reset refuses $scenario on a later host before cmd_down"
        else
            fail "L0 reset refuses $scenario on a later host before cmd_down" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

t_order_pg_preflight_before_down() {
    local wd out rc trace scenario pattern
    wd="$(mktemp -d)"
    for scenario in container_down psql_rejected; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset BRIDGE_BOOTSTRAP_STATES BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY \
                BRIDGE_TRUSTED_L0_SOURCE DB_PASSWORD UPGRADE_ORDER NOTIFY_ENABLED \
                NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES \
                RUN_KAFKA KAFKA_PURGE_SCRIPT ALLOW_KAFKA_PURGE_SKIP
            load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
            source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            HOSTS=(h1 h2)
            ADVS=(a1 a2)
            CNAMES=(c1 c2)
            DBNS=(db1 db2)
            PGCS=(pg1 pg2)
            ORDER_RESET_WITH_L0=true
            ORDER_RESET_KEEP_BIG=0
            ORDER_INIT_PEGIN=0
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            SERVER_APIKEY=api
            POS_VALIDATOR_KEY=val
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
            l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
            require_apikey_gate() { :; }
            snapshot_big() { return 0; }
            capture_live_genesis_bootstrap() { :; }
            init_setup_preflight() { :; }
            init_setup_require_bootstrap() { :; }
            capture_live_node_config() { :; }
            pull_image() { echo pull >> "$wd/trace"; }
            node_has_validator_key() { return 0; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            kafka_purge_preflight() { echo kafka_check >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            purge_kafka() { echo kafka_purge >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() {
                local host="$1"; shift
                case "$*" in
                    *"rm -f"*)
                        echo stage >> "$wd/trace"
                        return 0 ;;
                    *"docker ps"*)
                        if [ "$host" = h2 ] && [ "$scenario" = container_down ]; then
                            return 1
                        fi
                        return 0 ;;
                    *"psql"*)
                        if [ "$host" = h2 ] && [ "$scenario" = psql_rejected ]; then
                            return 1
                        fi
                        echo 1
                        return 0 ;;
                esac
                return 0
            }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        case "$scenario" in
            container_down) pattern='no running postgres container found' ;;
            psql_rejected) pattern='cannot run psql as root in postgres pg2' ;;
        esac
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "$pattern" \
            && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
            pass "ORDER reset refuses $scenario on a later host before cmd_down"
        else
            fail "ORDER reset refuses $scenario on a later host before cmd_down" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

t_order_pg_container_log_stderr() {
    local wd out
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2)
        PGCS=(pg1 pg2)
        remote() { return 1; }
        pg_container_of 1 > "$wd/stdout" 2> "$wd/stderr"
        printf 'stdout=%s\nstderr=%s\n' "$(cat "$wd/stdout")" "$(cat "$wd/stderr")"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    if printf '%s\n' "$out" | grep -qx 'stdout=' \
        && printf '%s\n' "$out" | grep -q 'pinned postgres pg2 not running'; then
        pass "ORDER pg_container_of logs a pinned-postgres failure to stderr"
    else
        fail "ORDER pg_container_of logs a pinned-postgres failure to stderr" "$out"
    fi
    rm -rf "$wd"
}

t_social_pg_preflight_before_down() {
    local wd out rc trace scenario pattern
    wd="$(mktemp -d)"
    for scenario in container_down psql_rejected; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset BRIDGE_BOOTSTRAP_STATES BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY \
                BRIDGE_TRUSTED_L0_SOURCE DB_PASSWORD UPGRADE_ORDER NOTIFY_ENABLED \
                NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES \
                RUN_KAFKA KAFKA_PURGE_SCRIPT ALLOW_KAFKA_PURGE_SKIP
            load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
            source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            HOSTS=(h1 h2)
            ADVS=(a1 a2)
            SCNames=(c1 c2)
            SDBNS=(db1 db2)
            SPORTS=(8080 8080)
            PGCS=(pg1 pg2)
            SOCIAL_RESET_WITH_L0=true
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            SERVER_APIKEY=api
            DB_PASSWORD=explicit-secret
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
            l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
            capture_live_node_config() { :; }
            node_has_validator_key() { return 0; }
            capture_live_genesis_bootstrap() { :; }
            kafka_purge_preflight() { :; }
            pull_all() { echo pull >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            purge_kafka() { echo kafka_purge >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() {
                local host="$1"; shift
                case "$*" in
                    *"docker ps -a"*)
                        return 0 ;;
                    *"docker start"*)
                        return 1 ;;
                    *"docker ps"*)
                        if [ "$host" = h2 ] && [ "$scenario" = container_down ]; then
                            return 1
                        fi
                        return 0 ;;
                    *"psql"*)
                        if [ "$host" = h2 ] && [ "$scenario" = psql_rejected ]; then
                            return 1
                        fi
                        echo 1
                        return 0 ;;
                    *"docker run"*)
                        return 1 ;;
                esac
                echo stage >> "$wd/trace"
                return 0
            }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        case "$scenario" in
            container_down) pattern='no running postgres container found' ;;
            psql_rejected) pattern='cannot run psql as root in postgres pg2' ;;
        esac
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "$pattern" \
            && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
            pass "SOCIAL reset refuses $scenario on a later host before cmd_down"
        else
            fail "SOCIAL reset refuses $scenario on a later host before cmd_down" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: Kafka broker preflight before cmd_down (all 3) ---------
t_l0_kafka_broker_preflight_before_down() {
    local wd out rc trace helper_log
    wd="$(mktemp -d)"
    printf 'genesis-bytes\n' > "$wd/genesis.csv"
    make_fake_kafka_helper "$wd/kafka-check.sh" "$wd/helper.log"
    (
        set +e
        unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT \
            BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT \
            BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE \
            UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
            NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2)
        ADVS=(a1 a2)
        CNAMES=(c1 c2)
        DBNS=(db1 db2)
        APORTS=(8080 8080)
        PGCS=(pg1 pg2)
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=true
        KAFKA_PURGE_SCRIPT="$wd/kafka-check.sh"
        capture_live_node_config() { :; }
        validate_genesis_local() { echo genesis >> "$wd/trace"; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
        reset_pg_preflight() { echo pg >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        pg_container_of() { echo pg1; }
        remote() { echo drop >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    helper_log="$(cat "$wd/helper.log" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka broker not reachable' \
        && printf '%s\n' "$helper_log" | grep -qx 'check:L0' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
        pass "L0 reset checks Kafka broker reachability before cmd_down"
    else
        fail "L0 reset checks Kafka broker reachability before cmd_down" "out=$out trace=$trace helper=$helper_log"
    fi
    rm -rf "$wd"
}

t_order_kafka_broker_preflight_before_down() {
    local wd out rc trace helper_log
    wd="$(mktemp -d)"
    make_fake_kafka_helper "$wd/order-prod/kafka/prod-kafka.sh" "$wd/helper.log"
    (
        set +e
        unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT \
            BRIDGE_BOOTSTRAP_STATES BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY \
            BRIDGE_TRUSTED_L0_SOURCE UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY \
            NOTIFY_HMAC_KEY_FILE NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        PROD_DIR="$wd/order-prod"
        HOSTS=(h1 h2)
        ADVS=(a1 a2)
        CNAMES=(c1 c2)
        DBNS=(db1 db2)
        PGCS=(pg1 pg2)
        ORDER_RESET_WITH_L0=true
        ORDER_RESET_KEEP_BIG=0
        ORDER_INIT_PEGIN=0
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=true
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        require_apikey_gate() { :; }
        snapshot_big() { return 0; }
        capture_live_genesis_bootstrap() { :; }
        init_setup_preflight() { :; }
        init_setup_require_bootstrap() { :; }
        capture_live_node_config() { :; }
        pull_image() { echo pull >> "$wd/trace"; }
        node_has_validator_key() { return 0; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        reset_pg_preflight() { echo pg >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo drop >> "$wd/trace"; }
        remote() { return 0; }
        purge_kafka() { echo kafka_purge >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    helper_log="$(cat "$wd/helper.log" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka broker not reachable' \
        && printf '%s\n' "$helper_log" | grep -qx 'check:ordermatch' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
        pass "ORDER reset checks Kafka broker reachability before cmd_down"
    else
        fail "ORDER reset checks Kafka broker reachability before cmd_down" "out=$out trace=$trace helper=$helper_log"
    fi
    rm -rf "$wd"
}

t_l0_kafka_quorum_preflight_before_down() {
    local wd out rc trace helper_log
    wd="$(mktemp -d)"
    printf 'genesis-bytes\n' > "$wd/genesis.csv"
    make_fake_kafka_quorum_helper "$wd/kafka-quorum.sh" "$wd/helper.log"
    (
        set +e
        unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT \
            BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT \
            BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE \
            UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
            NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2)
        ADVS=(a1 a2)
        CNAMES=(c1 c2)
        DBNS=(db1 db2)
        APORTS=(8080 8080)
        PGCS=(pg1 pg2)
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=true
        KAFKA_PURGE_SCRIPT="$wd/kafka-quorum.sh"
        capture_live_node_config() { :; }
        validate_genesis_local() { echo genesis >> "$wd/trace"; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
        reset_pg_preflight() { echo pg >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        pg_container_of() { echo pg1; }
        remote() { echo drop >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    helper_log="$(cat "$wd/helper.log" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'controller quorum unavailable' \
        && printf '%s\n' "$helper_log" | grep -qx 'list-ok:L0' \
        && printf '%s\n' "$helper_log" | grep -qx 'quorum-fail:L0' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
        pass "L0 reset refuses a broker list without a controller quorum before cmd_down"
    else
        fail "L0 reset refuses a broker list without a controller quorum before cmd_down" "out=$out trace=$trace helper=$helper_log"
    fi
    rm -rf "$wd"
}

t_social_kafka_broker_preflight_before_down() {
    local wd out rc trace helper_log
    wd="$(mktemp -d)"
    make_fake_kafka_helper "$wd/kafka-check.sh" "$wd/helper.log"
    (
        set +e
        unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT \
            BRIDGE_BOOTSTRAP_STATES BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY \
            BRIDGE_TRUSTED_L0_SOURCE UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY \
            NOTIFY_HMAC_KEY_FILE NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        HOSTS=(h1 h2)
        ADVS=(a1 a2)
        SCNames=(c1 c2)
        SDBNS=(db1 db2)
        SPORTS=(8080 8080)
        PGCS=(pg1 pg2)
        SOCIAL_RESET_WITH_L0=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        DB_PASSWORD=explicit-secret
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=true
        KAFKA_PURGE_SCRIPT="$wd/kafka-check.sh"
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        capture_live_node_config() { :; }
        node_has_validator_key() { return 0; }
        capture_live_genesis_bootstrap() { :; }
        reset_pg_preflight() { echo pg >> "$wd/trace"; }
        pull_all() { echo pull >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo drop >> "$wd/trace"; }
        purge_kafka() { echo kafka_purge >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        remote() { return 0; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out")"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    helper_log="$(cat "$wd/helper.log" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'Kafka broker not reachable' \
        && printf '%s\n' "$helper_log" | grep -qx 'check:SOCIAL' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
        pass "SOCIAL reset checks Kafka broker reachability before cmd_down"
    else
        fail "SOCIAL reset checks Kafka broker reachability before cmd_down" "out=$out trace=$trace helper=$helper_log"
    fi
    rm -rf "$wd"
}

# ---- Latest review: prod-kafka.sh read-only check command -------------------
t_prod_kafka_check_command() {
    local wd out calls
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/kafka/prod-kafka.sh" "$wd/kafka-funcs.sh" || exit 90
        source "$wd/kafka-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        remote() {
            echo "$*" >> "$wd/calls"
            case "$*" in
                *"kafka-topics --bootstrap-server localhost:9092 --list"*) return 0 ;;
                *"kafka-metadata-quorum --bootstrap-server localhost:9092 describe --status"*)
                    printf 'ClusterId:              test\nLeaderId:               1\nLeaderEpoch:            1\nHighWatermark:          1\nMaxFollowerLag:         0\nMaxFollowerLagTimeMs:   0\nCurrentVoters:          [1,2,3]\nCurrentObservers:       []\n'
                    return 0 ;;
                *"/dev/tcp/"*) return 0 ;;
            esac
            return 1
        }
        ( cmd_check ) >/dev/null 2>&1
        printf 'ok=%s\n' "$?"
        remote() {
            echo "$*" >> "$wd/calls"
            return 1
        }
        ( cmd_check ) >/dev/null 2>&1
        printf 'bad=%s\n' "$?"
    ) > "$wd/out" 2>&1
    out="$(cat "$wd/out")"
    calls="$(cat "$wd/calls" 2>/dev/null || true)"
    if printf '%s\n' "$out" | grep -qx 'ok=0' \
        && printf '%s\n' "$out" | grep -qx 'bad=1' \
        && printf '%s\n' "$calls" | grep -q 'kafka-topics --bootstrap-server localhost:9092 --list' \
        && ! printf '%s\n' "$calls" | grep -qE -- '--(delete|create|alter)'; then
        pass "prod-kafka.sh check succeeds on a reachable broker and fails otherwise without mutating topics"
    else
        fail "prod-kafka.sh check succeeds on a reachable broker and fails otherwise without mutating topics" "out=$out calls=$calls"
    fi
    rm -rf "$wd"
}

# ---- Latest review: prod-kafka.sh check requires a controller majority ----
t_prod_kafka_check_quorum_majority() {
    local wd scenario out calls rc expected
    wd="$(mktemp -d)"
    for scenario in status_fails no_leader leader_not_voter one_voter two_voters json_voters; do
        rm -f "$wd/out" "$wd/cmd.out" "$wd/calls"
        case "$scenario" in
            status_fails|no_leader|leader_not_voter|one_voter) expected=1 ;;
            two_voters|json_voters) expected=0 ;;
        esac
        (
            set +e
            load_funcs "$PROD/kafka/prod-kafka.sh" "$wd/kafka-funcs.sh" || exit 90
            source "$wd/kafka-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            remote() {
                echo "$*" >> "$wd/calls"
                case "$*" in
                    *"kafka-topics --bootstrap-server localhost:9092 --list"*) return 0 ;;
                    *"kafka-metadata-quorum --bootstrap-server localhost:9092 describe --status"*)
                        case "$scenario" in
                            status_fails) return 1 ;;
                            no_leader)
                                printf 'LeaderId:               -1\nCurrentVoters:          [1,2,3]\n'
                                return 0 ;;
                            leader_not_voter)
                                printf 'LeaderId:               9\nCurrentVoters:          [1,2,3]\n'
                                return 0 ;;
                            one_voter|two_voters)
                                printf 'LeaderId:               1\nCurrentVoters:          [1,2,3]\n'
                                return 0 ;;
                            json_voters)
                                printf 'LeaderId:               2\nCurrentVoters:          [{"id": 1, "directoryId": "a", "endpoints": ["CONTROLLER://kafkaeu1.bigtangle.org:9093"]},\n                         {"id": 2, "directoryId": "b", "endpoints": ["CONTROLLER://kafkaeu2.bigtangle.org:9093"]},\n                         {"id": 3, "directoryId": "c", "endpoints": ["CONTROLLER://kafkahk1.bigtangle.org:9093"]}]\n'
                                return 0 ;;
                        esac
                        return 1 ;;
                    *"/dev/tcp/"*)
                        case "$scenario" in
                            one_voter)
                                case "$*" in *kafkaeu1*) return 0 ;; *) return 1 ;; esac ;;
                            two_voters|json_voters)
                                case "$*" in *kafkahk1*) return 1 ;; *) return 0 ;; esac ;;
                            *) return 0 ;;
                        esac ;;
                esac
                return 1
            }
            ( cmd_check ) > "$wd/cmd.out" 2>&1
            printf 'rc=%s\n' "$?" >> "$wd/out"
            cat "$wd/cmd.out" >> "$wd/out"
        )
        out="$(cat "$wd/out" 2>/dev/null || true)"
        calls="$(cat "$wd/calls" 2>/dev/null || true)"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        if [ "$rc" = "$expected" ] \
            && if [ "$expected" = "1" ]; then printf '%s\n' "$out" | grep -q 'controller quorum unavailable'; else true; fi \
            && printf '%s\n' "$calls" | grep -q 'kafka-topics --bootstrap-server localhost:9092 --list' \
            && ! printf '%s\n' "$calls" | grep -qE -- '--(delete|create|alter)'; then
            pass "prod-kafka.sh check quorum case $scenario (rc=$expected)"
        else
            fail "prod-kafka.sh check quorum case $scenario (rc=$expected)" "out=$out calls=$calls"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: SOCIAL PG preflight never starts/creates containers -----
t_social_pg_preflight_readonly() {
    local wd scenario out rc trace
    wd="$(mktemp -d)"
    for scenario in stopped missing; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
            source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            HOSTS=(h1)
            SDBNS=(db1)
            PGCS=(pg1)
            PG_CONTAINER_MAP=""
            PG_AUTOCREATE=true
            DB_USERNAME=root
            remote() {
                local host="$1"; shift
                case "$*" in
                    *"docker ps -a"*)
                        if [ "$scenario" = stopped ]; then echo pg1; return 0; fi
                        return 1 ;;
                    *"docker ps"*) return 1 ;;
                    *"docker start"*) echo start >> "$wd/trace"; return 0 ;;
                    *"docker run"*) echo run >> "$wd/trace"; return 0 ;;
                    *"pg_isready"*) return 0 ;;
                    *"psql"*) echo 1; return 0 ;;
                esac
                return 1
            }
            ( reset_pg_preflight ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'no running postgres container found' \
            && ! printf '%s\n' "$trace" | grep -qE '^(start|run)$'; then
            pass "SOCIAL PG preflight refuses a $scenario postgres container without starting/creating it"
        else
            fail "SOCIAL PG preflight refuses a $scenario postgres container without starting/creating it" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: L0 genesis agreement checked before cmd_down ------------
t_prod_genesis_agreement_preflight_before_down() {
    local wd scenario out rc trace scan_sum
    wd="$(mktemp -d)"
    for scenario in differ agree partial; do
        rm -f "$wd/trace" "$wd/out"
        if [ "$scenario" = differ ] || [ "$scenario" = partial ]; then
            scan_sum=''
        else
            scan_sum="$(printf '%064d' 0 | tr '0' 'c')"
        fi
        (
            set +e
            unset RUN_KAFKA ALLOW_KAFKA_PURGE_SKIP KAFKA_PURGE_SCRIPT \
                BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT \
                BRIDGE_ISSUANCE_PUBKEY BRIDGE_ISSUANCE_PRIKEY BRIDGE_TRUSTED_L0_SOURCE \
                UPGRADE_ORDER NOTIFY_ENABLED NOTIFY_HMAC_KEY NOTIFY_HMAC_KEY_FILE \
                NOTIFY_REQUIRE_SIGNATURE NOTIFY_NODES GENESIS_EXPECTED_SHA256
            load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
            source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            HOSTS=(h1 h2)
            ADVS=(a1 a2)
            CNAMES=(c1 c2)
            DBNS=(db1 db2)
            APORTS=(8080 8080)
            PGCS=(pg1 pg2)
            L0_RESET_WITH_L1=true
            ALLOW_STALE_GENESIS=true
            GENESIS_CSV=""
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            SERVER_APIKEY=api
            POS_VALIDATOR_KEY=val
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            if [ "$scenario" = agree ]; then
                RUN_KAFKA=false
                ALLOW_KAFKA_PURGE_SKIP=true
            fi
            capture_live_node_config() { :; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            stage_genesis_agreement() { echo stage >> "$wd/trace"; }
            pull_all() { echo pull >> "$wd/trace"; }
            reset_pg_preflight() { echo pg >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            pg_container_of() { echo pg1; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() {
                local host="$1"; shift
                case "$*" in
                    *"sha256sum"*)
                        echo "scan:$host" >> "$wd/trace"
                        if [ "$scenario" = differ ]; then
                            if [ "$host" = h1 ]; then
                                printf '%064d\n' 0 | tr '0' 'a'
                            else
                                printf '%064d\n' 0 | tr '0' 'b'
                            fi
                        elif [ "$scenario" = partial ]; then
                            if [ "$host" = h1 ]; then
                                printf '%064d\n' 0 | tr '0' 'c'
                            fi
                        else
                            printf '%s\n' "$scan_sum"
                        fi
                        return 0 ;;
                    *"DROP DATABASE"*)
                        echo drop >> "$wd/trace"
                        return 0 ;;
                    *"test -s"*) return 0 ;;
                esac
                return 0
            }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out")"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$scenario" = differ ] || [ "$scenario" = partial ]; then
            if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'genesis CSV disagreement across hosts' \
                && printf '%s\n' "$trace" | grep -qx 'scan:h1' \
                && printf '%s\n' "$trace" | grep -qx 'scan:h2' \
                && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
                if [ "$scenario" = partial ]; then
                    pass "L0 reset refuses a partially staged kept genesis file before cmd_down"
                else
                    pass "L0 reset refuses divergent kept genesis files before cmd_down"
                fi
            else
                if [ "$scenario" = partial ]; then
                    fail "L0 reset refuses a partially staged kept genesis file before cmd_down" "out=$out trace=$trace"
                else
                    fail "L0 reset refuses divergent kept genesis files before cmd_down" "out=$out trace=$trace"
                fi
            fi
        else
            if [ "$rc" = "0" ] \
                && printf '%s\n' "$trace" | grep -qx 'down' \
                && printf '%s\n' "$trace" | grep -qx 'stage' \
                && printf '%s\n' "$trace" | grep -qx 'drop' \
                && printf '%s\n' "$trace" | grep -qx 'up'; then
                pass "L0 reset accepts identical kept genesis files across hosts"
            else
                fail "L0 reset accepts identical kept genesis files across hosts" "out=$out trace=$trace"
            fi
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: coordinated reset acknowledgement and L0 bridge bootstrap --
t_coordinated_ack_and_bootstrap_refusal() {
    local wd label script out rc trace pattern
    wd="$(mktemp -d)"
    for label in "prod.sh" "prod-order.sh" "prod-social.sh"; do
        script="$PROD/$label"
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() { echo remote >> "$wd/trace"; }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out" 2>/dev/null || true)"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        case "$label" in
            prod.sh) pattern='L0_RESET_WITH_L1' ;;
            prod-order.sh) pattern='ORDER_RESET_WITH_L0' ;;
            prod-social.sh) pattern='SOCIAL_RESET_WITH_L0' ;;
        esac
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q "$pattern" \
            && [ -z "$trace" ]; then
            pass "$label reset refuses the coordinated cut without its acknowledgement"
        else
            fail "$label reset refuses the coordinated cut without its acknowledgement" "out=$out trace=$trace"
        fi
    done
    rm -f "$wd/trace" "$wd/out"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        BRIDGE_BOOTSTRAP_STATES='ordermatch=0:aa:set'
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo drop >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        remote() { echo remote >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out" 2>/dev/null || true)"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'BRIDGE_BOOTSTRAP_STATES is still set' \
        && [ -z "$trace" ]; then
        pass "L0 reset refuses a carried-over BRIDGE_BOOTSTRAP_STATES before cmd_down"
    else
        fail "L0 reset refuses a carried-over BRIDGE_BOOTSTRAP_STATES before cmd_down" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

# ---- Latest review: stale staged genesis CSV is refused unless explicitly kept --
t_stale_genesis_gate() {
    local wd scenario out rc trace
    wd="$(mktemp -d)"
    for scenario in refuse allow; do
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
            source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            L0_RESET_WITH_L1=true
            IMAGE_TAG=0.6.126
            GENESIS_VALIDATORS="validator:1"
            GENESIS_CSV=""
            SERVER_APIKEY=api
            POS_VALIDATOR_KEY=val
            BRIDGE_VAULT_PUBKEYS=vpub
            BRIDGE_VAULT_M=2
            RUN_KAFKA=false
            unset ALLOW_STALE_GENESIS BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
            if [ "$scenario" = allow ]; then
                ALLOW_STALE_GENESIS=true
            fi
            capture_live_node_config() { :; }
            validate_genesis_local() { :; }
            check_quorum_layout() { echo quorum >> "$wd/trace"; }
            pull_all() { echo pull >> "$wd/trace"; }
            kafka_purge_preflight() { :; }
            reset_pg_preflight() { :; }
            stage_genesis_agreement() { echo stage >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            pg_container_of() { echo pg; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() {
                case "$*" in
                    *"test -s '/data/l0-genesis.csv'"*) return 0 ;;
                    *"DROP DATABASE"*) echo drop >> "$wd/trace"; return 0 ;;
                esac
                return 0
            }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out" 2>/dev/null || true)"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$scenario" = refuse ]; then
            if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'still has a staged' \
                && [ -z "$trace" ]; then
                pass "L0 reset refuses a stale staged genesis CSV before cmd_down"
            else
                fail "L0 reset refuses a stale staged genesis CSV before cmd_down" "out=$out trace=$trace"
            fi
        else
            if [ "$rc" = "0" ] \
                && printf '%s\n' "$trace" | grep -qx 'down' \
                && printf '%s\n' "$trace" | grep -qx 'drop' \
                && printf '%s\n' "$trace" | grep -qx 'stage' \
                && printf '%s\n' "$trace" | grep -qx 'up'; then
                pass "L0 reset keeps a stale staged genesis CSV when ALLOW_STALE_GENESIS=true"
            else
                fail "L0 reset keeps a stale staged genesis CSV when ALLOW_STALE_GENESIS=true" "out=$out trace=$trace"
            fi
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: the real mesh-wide quorum layout guard on Mainnet -------
t_real_quorum_layout_refusal() {
    local wd label script out rc
    wd="$(mktemp -d)"
    for label in "prod.sh" "prod-order.sh"; do
        script="$PROD/$label"
        for scenario in reduced reduced_optout balanced; do
            rm -f "$wd/out" "$wd/log"
            (
                set +e
                load_funcs "$script" "$wd/funcs.sh" || exit 90
                source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
                set +e
                HOSTS=(h1 h1 h2)
                ADVS=(a1 a2 a3)
                MODES=(validator validator validator)
                APORTS=(8080 8080 8080)
                PGCS=(pg1 pg2 pg3)
                CNAMES=(c1 c2 c3)
                SCNames=(c1 c2 c3)
                DBNS=(db1 db2 db3)
                SERVER_NET=Mainnet
                log() { printf '%s\n' "$*" >> "$wd/log"; }
                remote() { return 1; }
                if [ "$scenario" = balanced ]; then
                    HOSTS=(h1 h2 h3)
                fi
                if [ "$scenario" = reduced_optout ]; then
                    ALLOW_SINGLE_HOST_QUORUM=true
                fi
                ( check_quorum_layout ) > "$wd/out" 2>&1
                echo "rc=$?" >> "$wd/out"
            )
            out="$(cat "$wd/out" 2>/dev/null || true)"
            rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
            if [ "$scenario" = reduced ]; then
                if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'reduced quorum layout'; then
                    pass "$label real quorum layout refuses 3 nodes on 2 hosts on Mainnet"
                else
                    fail "$label real quorum layout refuses 3 nodes on 2 hosts on Mainnet" "out=$out"
                fi
            elif [ "$scenario" = reduced_optout ]; then
                if [ "$rc" = "0" ] && grep -q 'reduced quorum layout explicitly accepted' "$wd/log" 2>/dev/null; then
                    pass "$label real quorum layout accepts reduced hosts with ALLOW_SINGLE_HOST_QUORUM=true"
                else
                    fail "$label real quorum layout accepts reduced hosts with ALLOW_SINGLE_HOST_QUORUM=true" "out=$out"
                fi
            else
                if [ "$rc" = "0" ]; then
                    pass "$label real quorum layout accepts 3 distinct Mainnet hosts"
                else
                    fail "$label real quorum layout accepts 3 distinct Mainnet hosts" "out=$out"
                fi
            fi
        done
    done
    rm -rf "$wd"
}

# ---- Latest review: Mainnet API-key and validator-key reset gates -----------
t_mainnet_apikey_and_validator_refusals() {
    local wd label scenario out rc trace
    wd="$(mktemp -d)"
    : > "$wd/genesis.csv"
    for label in "prod.sh" "prod-order.sh"; do
        for scenario in no_apikey no_apikey_allow no_validator no_validator_allow; do
            rm -f "$wd/trace" "$wd/out"
            (
                set +e
                load_funcs "$PROD/$label" "$wd/funcs.sh" || exit 90
                source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
                set +e
                unset ALLOW_NO_APIKEY ALLOW_NO_VALIDATOR SERVER_APIKEY POS_VALIDATOR_KEY \
                    BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT
                SERVER_NET=Mainnet
                POS_DUTY=true
                if [ "$label" = "prod.sh" ]; then
                    L0_RESET_WITH_L1=true
                    IMAGE_TAG=0.6.126
                    GENESIS_VALIDATORS="validator:1"
                    GENESIS_CSV="$wd/genesis.csv"
                    BRIDGE_VAULT_PUBKEYS=vpub
                    BRIDGE_VAULT_M=2
                    RUN_KAFKA=false
                    capture_live_node_config() { :; }
                    validate_genesis_local() { :; }
                    check_quorum_layout() { echo quorum >> "$wd/trace"; }
                    pull_all() { echo pull >> "$wd/trace"; }
                    kafka_purge_preflight() { :; }
                    reset_pg_preflight() { :; }
                    stage_genesis_agreement() { echo stage >> "$wd/trace"; }
                    cmd_down() { echo down >> "$wd/trace"; }
                    pg_container_of() { echo pg; }
                    cmd_up() { echo up >> "$wd/trace"; }
                    remote() {
                        case "$*" in
                            *"test -s"*) return 1 ;;
                            *"DROP DATABASE"*) echo drop >> "$wd/trace"; return 0 ;;
                        esac
                        return 0
                    }
                else
                    ORDER_RESET_WITH_L0=true
                    ORDER_RESET_KEEP_BIG=0
                    ORDER_INIT_PEGIN=0
                    IMAGE_TAG=0.6.126
                    GENESIS_VALIDATORS="validator:1"
                    BRIDGE_VAULT_PUBKEYS=vpub
                    BRIDGE_VAULT_M=2
                    previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
                    l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
                    snapshot_big() { return 0; }
                    capture_live_genesis_bootstrap() { :; }
                    init_setup_preflight() { :; }
                    init_setup_require_bootstrap() { :; }
                    capture_live_node_config() { :; }
                    pull_image() { echo pull >> "$wd/trace"; }
                    check_quorum_layout() { echo quorum >> "$wd/trace"; }
                    kafka_purge_preflight() { :; }
                    reset_pg_preflight() { :; }
                    cmd_down() { echo down >> "$wd/trace"; }
                    reset_db() { echo drop >> "$wd/trace"; }
                    purge_kafka() { :; }
                    cmd_up() { echo up >> "$wd/trace"; }
                    remote() {
                        case "$*" in
                            *"test -s"*) return 1 ;;
                        esac
                        return 0
                    }
                fi
                case "$scenario" in
                    no_apikey) SERVER_APIKEY=""; POS_VALIDATOR_KEY=val ;;
                    no_apikey_allow) SERVER_APIKEY=""; POS_VALIDATOR_KEY=val; ALLOW_NO_APIKEY=true ;;
                    no_validator) SERVER_APIKEY=api; POS_VALIDATOR_KEY="" ;;
                    no_validator_allow) SERVER_APIKEY=api; POS_VALIDATOR_KEY=""; ALLOW_NO_VALIDATOR=true ;;
                esac
                ( cmd_reset --yes ) > "$wd/out" 2>&1
                echo "rc=$?" >> "$wd/out"
            )
            out="$(cat "$wd/out" 2>/dev/null || true)"
            rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
            trace="$(cat "$wd/trace" 2>/dev/null || true)"
            case "$scenario" in
                no_apikey)
                    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -qE 'has no API key from env or live container|SERVER_APIKEY is not set' \
                        && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
                        pass "$label Mainnet reset refuses a missing API key before cmd_down"
                    else
                        fail "$label Mainnet reset refuses a missing API key before cmd_down" "out=$out trace=$trace"
                    fi ;;
                no_apikey_allow)
                    if [ "$rc" = "0" ] && printf '%s\n' "$trace" | grep -qx 'down' \
                        && printf '%s\n' "$trace" | grep -qx 'drop' \
                        && printf '%s\n' "$trace" | grep -qx 'up'; then
                        pass "$label Mainnet reset continues without an API key with ALLOW_NO_APIKEY=true"
                    else
                        fail "$label Mainnet reset continues without an API key with ALLOW_NO_APIKEY=true" "out=$out trace=$trace"
                    fi ;;
                no_validator)
                    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'no resolvable validator key' \
                        && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up)$'; then
                        pass "$label Mainnet reset refuses a missing validator key before cmd_down"
                    else
                        fail "$label Mainnet reset refuses a missing validator key before cmd_down" "out=$out trace=$trace"
                    fi ;;
                no_validator_allow)
                    if [ "$rc" = "0" ] && printf '%s\n' "$trace" | grep -qx 'down' \
                        && printf '%s\n' "$trace" | grep -qx 'drop' \
                        && printf '%s\n' "$trace" | grep -qx 'up'; then
                        pass "$label Mainnet reset continues without a validator key with ALLOW_NO_VALIDATOR=true"
                    else
                        fail "$label Mainnet reset continues without a validator key with ALLOW_NO_VALIDATOR=true" "out=$out trace=$trace"
                    fi ;;
            esac
        done
    done
    rm -rf "$wd"
}

# ---- Latest review: ORDER reset refuses the retired KEEP_BIG=1 carry-over ----
t_order_keep_big_reset_refused() {
    local wd out rc trace
    wd="$(mktemp -d)"
    (
        set +e
        load_funcs "$PROD/prod-order.sh" "$wd/order-funcs.sh" || exit 90
        source "$wd/order-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        ORDER_RESET_WITH_L0=true
        ORDER_RESET_KEEP_BIG=1
        ORDER_RESET_CARRYOVER=1
        IMAGE_TAG=0.6.126
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo drop >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        remote() { echo remote >> "$wd/trace"; }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out" 2>/dev/null || true)"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'ORDER_RESET_KEEP_BIG=1' \
        && [ -z "$trace" ]; then
        pass "ORDER reset refuses ORDER_RESET_KEEP_BIG=1 before any destructive step"
    else
        fail "ORDER reset refuses ORDER_RESET_KEEP_BIG=1 before any destructive step" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

# ---- Latest review: GENESIS_VALIDATORS preflight in all three resets --------
t_validator_list_preflight_all_scripts() {
    local wd label script scenario out rc trace
    wd="$(mktemp -d)"
    for label in "prod.sh" "prod-order.sh" "prod-social.sh"; do
        script="$PROD/$label"
        for scenario in differ agree explicit; do
            rm -f "$wd/out"
            (
                set +e
                unset GENESIS_VALIDATORS L0_GENESIS_VALIDATORS
                load_funcs "$script" "$wd/funcs.sh" || exit 90
                source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
                set +e
                unset GENESIS_VALIDATORS L0_GENESIS_VALIDATORS
                HOSTS=(h1 h2)
                ADVS=(a1 a2)
                CNAMES=(c1 c2)
                SCNames=(c1 c2)
                if [ "$scenario" = agree ]; then
                    live_env_value() { echo shared:1; }
                elif [ "$scenario" = explicit ]; then
                    GENESIS_VALIDATORS="exported:1"
                    live_env_value() {
                        case "$1" in
                            h1) echo v1:1 ;;
                            *) echo v2:1 ;;
                        esac
                    }
                else
                    live_env_value() {
                        case "$1" in
                            h1) echo v1:1 ;;
                            *) echo v2:1 ;;
                        esac
                    }
                fi
                if [ "$scenario" = differ ]; then
                    ( preflight_genesis_validators ) > "$wd/out" 2>&1
                    rc=$?
                else
                    preflight_genesis_validators > "$wd/out" 2>&1
                    rc=$?
                fi
                printf 'rc=%s\nvalue=%s\n' "$rc" "${GENESIS_VALIDATORS:-}" >> "$wd/out"
            )
            out="$(cat "$wd/out" 2>/dev/null || true)"
            rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
            if [ "$scenario" = differ ]; then
                if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'GENESIS_VALIDATORS differs across'; then
                    pass "$label preflight refuses differing live GENESIS_VALIDATORS"
                else
                    fail "$label preflight refuses differing live GENESIS_VALIDATORS" "out=$out"
                fi
            elif [ "$scenario" = agree ]; then
                if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -qx 'value=shared:1' \
                    && printf '%s' "$out" | grep -q 'all 2 readable live node(s) agree'; then
                    pass "$label preflight inherits agreeing GENESIS_VALIDATORS from the live mesh"
                else
                    fail "$label preflight inherits agreeing GENESIS_VALIDATORS from the live mesh" "out=$out"
                fi
            else
                if [ "$rc" = "0" ] && printf '%s\n' "$out" | grep -qx 'value=exported:1' \
                    && printf '%s' "$out" | grep -q 'using exported GENESIS_VALIDATORS'; then
                    pass "$label preflight keeps the exported GENESIS_VALIDATORS authoritative"
                else
                    fail "$label preflight keeps the exported GENESIS_VALIDATORS authoritative" "out=$out"
                fi
            fi
        done
        # cmd_reset refuses a divergent live mesh before any destructive step.
        rm -f "$wd/trace" "$wd/out"
        (
            set +e
            unset GENESIS_VALIDATORS L0_GENESIS_VALIDATORS
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            unset GENESIS_VALIDATORS L0_GENESIS_VALIDATORS
            IMAGE_TAG=0.6.126
            HOSTS=(h1 h2)
            ADVS=(a1 a2)
            CNAMES=(c1 c2)
            SCNames=(c1 c2)
            MODES=(validator validator)
            APORTS=(8080 8080)
            DBNS=(db1 db2)
            PGCS=(pg1 pg2)
            case "$label" in
                prod.sh) L0_RESET_WITH_L1=true ;;
                prod-order.sh)
                    ORDER_RESET_WITH_L0=true
                    ORDER_RESET_KEEP_BIG=0
                    ORDER_INIT_PEGIN=0
                    SERVER_APIKEY=api
                    previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
                    l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; } ;;
                prod-social.sh)
                    SOCIAL_RESET_WITH_L0=true
                    previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
                    l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; } ;;
            esac
            live_env_value() {
                case "$1" in
                    h1) echo v1:1 ;;
                    *) echo v2:1 ;;
                esac
            }
            pull_all() { echo pull >> "$wd/trace"; }
            pull_image() { echo pull >> "$wd/trace"; }
            cmd_down() { echo down >> "$wd/trace"; }
            reset_db() { echo drop >> "$wd/trace"; }
            purge_kafka() { echo kafka >> "$wd/trace"; }
            stage_genesis_agreement() { echo stage >> "$wd/trace"; }
            cmd_up() { echo up >> "$wd/trace"; }
            remote() { echo remote >> "$wd/trace"; }
            ( cmd_reset --yes ) > "$wd/out" 2>&1
            echo "rc=$?" >> "$wd/out"
        )
        out="$(cat "$wd/out" 2>/dev/null || true)"
        rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
        trace="$(cat "$wd/trace" 2>/dev/null || true)"
        if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'GENESIS_VALIDATORS differs across' \
            && [ -z "$trace" ]; then
            pass "$label reset refuses differing live GENESIS_VALIDATORS before cmd_down"
        else
            fail "$label reset refuses differing live GENESIS_VALIDATORS before cmd_down" "out=$out trace=$trace"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: an explicit GENESIS_VALIDATORS reaches every node -------
t_explicit_validators_passed_to_every_node() {
    local wd label script out count
    wd="$(mktemp -d)"
    for label in "prod.sh" "prod-order.sh" "prod-social.sh"; do
        script="$PROD/$label"
        rm -f "$wd/runs"
        (
            set +e
            unset POS_VALIDATOR_KEY POS_VALIDATOR_KEYS POS_VALIDATOR_KEYFILE POS_VALIDATOR_KEY_PASSWORD_FILE
            load_funcs "$script" "$wd/funcs.sh" || exit 90
            source "$wd/funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            GENESIS_VALIDATORS="exported:1"
            POS_VALIDATOR_KEY=valkey
            SERVER_APIKEY=api
            BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
            BRIDGE_VAULT_PUBKEYS=''
            BRIDGE_VAULT_PUBKEY=''
            POS_WEAKSUBJECTIVITYCHECKPOINT=''
            PKEYS=()
            POS_DUTY=true
            live_env_value() { :; }
            inherit_mount() { :; }
            ensure_db() { :; }
            ensure_image() { :; }
            ensure_genesis() { :; }
            ensure_hazelcast_firewall() { :; }
            ensure_peer_firewall() { :; }
            ensure_caddy() { :; }
            if [ "$label" = "prod.sh" ]; then
                L0_IMAGE_PULLED=true
            elif [ "$label" = "prod-order.sh" ]; then
                ORDER_IMAGE_PULLED=true
            else
                SOCIAL_IMAGE_PULLED=true
            fi
            remote() {
                case "$*" in
                    *"docker run"*) printf '%s\n' "$*" >> "$wd/runs"; return 0 ;;
                    *"test -s"*) return 1 ;;
                esac
                return 0
            }
            start_one 0 > "$wd/log0" 2>&1 || echo "rc0=$?" >> "$wd/runs"
            start_one 1 > "$wd/log1" 2>&1 || echo "rc1=$?" >> "$wd/runs"
        )
        count="$(grep -c -- "-e GENESIS_VALIDATORS='exported:1'" "$wd/runs" 2>/dev/null || true)"
        if [ "$count" = "2" ] && ! grep -q '^rc[01]=' "$wd/runs" 2>/dev/null; then
            pass "$label start_one passes the exported GENESIS_VALIDATORS identically to every node"
        else
            fail "$label start_one passes the exported GENESIS_VALIDATORS identically to every node" \
                "count=$count runs=$(tail -3 "$wd/runs" 2>/dev/null) log0=$(tail -3 "$wd/log0" 2>/dev/null) log1=$(tail -3 "$wd/log1" 2>/dev/null)"
        fi
    done
    rm -rf "$wd"
}

# ---- Latest review: no-cache pull failure aborts before cmd_down (L0/SOCIAL) --
t_pull_nocache_and_social_failure_before_down() {
    local wd out rc trace
    wd="$(mktemp -d)"
    : > "$wd/genesis.csv"
    rm -f "$wd/trace" "$wd/out"
    (
        set +e
        load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
        source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        L0_RESET_WITH_L1=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        GENESIS_CSV="$wd/genesis.csv"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        RUN_KAFKA=false
        capture_live_node_config() { :; }
        validate_genesis_local() { :; }
        check_quorum_layout() { echo quorum >> "$wd/trace"; }
        kafka_purge_preflight() { :; }
        reset_pg_preflight() { :; }
        stage_genesis_agreement() { echo stage >> "$wd/trace"; }
        cmd_down() { echo down >> "$wd/trace"; }
        pg_container_of() { echo pg; }
        cmd_up() { echo up >> "$wd/trace"; }
        remote() {
            case "$*" in
                *"docker pull"*) return 1 ;;
                *"docker image inspect"*) return 1 ;;
                *"DROP DATABASE"*) echo drop >> "$wd/trace"; return 0 ;;
            esac
            return 0
        }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out" 2>/dev/null || true)"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'image pull failed' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|stage|drop|up)$'; then
        pass "L0 reset aborts before cmd_down when the pull fails and no cached image exists"
    else
        fail "L0 reset aborts before cmd_down when the pull fails and no cached image exists" "out=$out trace=$trace"
    fi
    rm -f "$wd/trace" "$wd/out"
    (
        set +e
        load_funcs "$PROD/prod-social.sh" "$wd/social-funcs.sh" || exit 90
        source "$wd/social-funcs.sh" >/dev/null 2>&1 || exit 91
        set +e
        SOCIAL_RESET_WITH_L0=true
        IMAGE_TAG=0.6.126
        GENESIS_VALIDATORS="validator:1"
        SERVER_APIKEY=api
        POS_VALIDATOR_KEY=val
        DB_PASSWORD=explicit-secret
        BRIDGE_VAULT_PUBKEYS=vpub
        BRIDGE_VAULT_M=2
        previous_l0_genesis_hash() { printf '%064d' 0 | tr '0' 'a'; }
        l0_live_bootstrap_spec() { printf '0:'; printf '%064d' 0 | tr '0' 'b'; printf ':set'; }
        capture_live_node_config() { :; }
        capture_live_genesis_bootstrap() { :; }
        kafka_purge_preflight() { :; }
        reset_pg_preflight() { :; }
        cmd_down() { echo down >> "$wd/trace"; }
        reset_db() { echo drop >> "$wd/trace"; }
        purge_kafka() { echo kafka >> "$wd/trace"; }
        cmd_up() { echo up >> "$wd/trace"; }
        remote() {
            case "$*" in
                *"docker pull"*) return 1 ;;
                *"docker image inspect"*) return 1 ;;
                *"test -s"*) return 1 ;;
            esac
            return 0
        }
        ( cmd_reset --yes ) > "$wd/out" 2>&1
        echo "rc=$?" >> "$wd/out"
    )
    out="$(cat "$wd/out" 2>/dev/null || true)"
    rc="$(printf '%s\n' "$out" | sed -n 's/^rc=//p' | head -1)"
    trace="$(cat "$wd/trace" 2>/dev/null || true)"
    if [ "$rc" = "1" ] && printf '%s' "$out" | grep -q 'image pull failed' \
        && ! printf '%s\n' "$trace" | grep -qE '^(down|drop|up|kafka)$'; then
        pass "SOCIAL reset aborts before cmd_down when pull_all fails and no cached image exists"
    else
        fail "SOCIAL reset aborts before cmd_down when pull_all fails and no cached image exists" "out=$out trace=$trace"
    fi
    rm -rf "$wd"
}

# ---- Latest review: duty-migration args apply to reset, not the next up ------
t_duty_migrate_args_removed_on_next_up() {
    local wd mode out rc run
    wd="$(mktemp -d)"
    for mode in absent present; do
        rm -f "$wd/run" "$wd/rc" "$wd/log"
        (
            set +e
            unset L0_DUTY_MIGRATE_ARGS POS_VALIDATOR_KEY POS_VALIDATOR_KEYS \
                POS_VALIDATOR_KEYFILE POS_VALIDATOR_KEY_PASSWORD_FILE \
                GENESIS_VALIDATORS L0_GENESIS_VALIDATORS
            if [ "$mode" = present ]; then
                L0_DUTY_MIGRATE_ARGS="-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0"
            fi
            load_funcs "$PROD/prod.sh" "$wd/prod-funcs.sh" || exit 90
            source "$wd/prod-funcs.sh" >/dev/null 2>&1 || exit 91
            set +e
            PKEYS=()
            POS_DUTY=true
            SERVER_APIKEY=api
            BRIDGE_BOOTSTRAP_STATES='L0=0:aa:set'
            BRIDGE_VAULT_PUBKEYS=''
            BRIDGE_VAULT_PUBKEY=''
            POS_WEAKSUBJECTIVITYCHECKPOINT=''
            live_env_value() { :; }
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
        rc="$(cat "$wd/rc" 2>/dev/null || true)"
        run="$(cat "$wd/run" 2>/dev/null || true)"
        if [ "$mode" = absent ]; then
            if [ "$rc" = "rc=0" ] && ! printf '%s' "$run" | grep -q 'pos.duty.migrateLegacy'; then
                pass "L0 start_one does not carry the reset duty-migration args into a normal up"
            else
                fail "L0 start_one does not carry the reset duty-migration args into a normal up" "rc=$rc run=$run"
            fi
        else
            if [ "$rc" = "rc=0" ] \
                && printf '%s' "$run" | grep -q 'pos.duty.migrateLegacy=true' \
                && printf '%s' "$run" | grep -q 'pos.duty.migrateLegacyFloorEpoch=0'; then
                pass "L0 start_one honors duty-migration args set by reset"
            else
                fail "L0 start_one honors duty-migration args set by reset" "rc=$rc run=$run"
            fi
        fi
    done
    rm -rf "$wd"
}

t_hostile_env_sanitized() {
    local out rc
    out="$(env ORDER_GENESIS_CSV=/x BRIDGE_VAULTS_X_VAULTPUBKEYHEX=deadbeef \
        BRIDGE_VAULTS_X_VAULTM=2 GENESIS_CSV=/nonexistent/genesis.csv \
        L0_GENESIS_HASH_CMD=/nonexistent/hash.sh GENESIS_VALIDATORS=hostile:1 \
        L0_EXEC_JAR=/nonexistent/jar \
        RESET_GUARDS_TEST_ONLY=t_keep_big_zero \
        bash "$0" 2>&1)" && rc=0 || rc=$?
    if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -q '^PASS F3 KEEP_BIG=0'; then
        pass "reset-guards-test sanitizes hostile caller reset variables"
    else
        fail "reset-guards-test sanitizes hostile caller reset variables" "rc=$rc out=$out"
    fi
}

if [ -n "${RESET_GUARDS_TEST_ONLY:-}" ]; then
    "$RESET_GUARDS_TEST_ONLY"
    echo "reset-guards-test: $PASSED passed, $([ "$FAIL" = 0 ] && echo 0 || echo failed)"
    exit "$FAIL"
fi

t_coordinated_ack_and_bootstrap_refusal
t_stale_genesis_gate
t_real_quorum_layout_refusal
t_mainnet_apikey_and_validator_refusals
t_order_keep_big_reset_refused
t_validator_list_preflight_all_scripts
t_explicit_validators_passed_to_every_node
t_pull_nocache_and_social_failure_before_down
t_duty_migrate_args_removed_on_next_up
t_hostile_env_sanitized
t_keep_big_zero
t_carryover_guard
t_legacy_retired
t_social_capture
t_order_capture
t_prod_capture
t_social_missing_vault_refused
t_prod_missing_vault_refused
t_order_missing_vault_refused
t_social_bootstrap_without_vault
t_order_bootstrap_without_vault
t_social_anchor_active
t_order_anchor_active
t_prod_start_one_keystore_no_hex
t_prod_reset_refuses_wsc
t_social_reset_requires_image_tag
t_social_start_one_db_password_env
t_social_capture_db_password_from_args
t_social_missing_db_password_refused
t_social_missing_api_key_refused
t_social_pull_before_down
t_prod_reset_preflights_before_down
t_prod_kafka_preflight_before_down
t_order_reset_preflights_before_down
t_prod_order_db_password_refusal
t_order_social_cached_image_fallback
t_order_social_start_one_reuses_image
t_genesis5_requires_explicit_image_tag
t_social_kafka_preflight_before_down
t_order_keystore_preflight_before_down
t_reset_extra_preflights
t_prod_pg_preflight_before_down
t_order_pg_preflight_before_down
t_order_pg_container_log_stderr
t_social_pg_preflight_before_down
t_l0_kafka_broker_preflight_before_down
t_order_kafka_broker_preflight_before_down
t_social_kafka_broker_preflight_before_down
t_prod_kafka_check_command
t_prod_kafka_check_quorum_majority
t_l0_kafka_quorum_preflight_before_down
t_social_pg_preflight_readonly
t_prod_genesis_agreement_preflight_before_down

echo "reset-guards-test: $PASSED passed, $([ "$FAIL" = 0 ] && echo 0 || echo failed)"
exit "$FAIL"
