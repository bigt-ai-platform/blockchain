#!/usr/bin/env bash
# fund-test-wallets.sh — fund the Remote*IT test wallets on the deployed prod
# chains from a funded validator account.
#
# The remote suite signs as the deterministic ML-DSA-87 seed 0x01 (genesis
# wallet) and 0x03 (yuan wallet) — see RemoteTestBase. On the 5-validator prod
# genesis those wallets are NOT minted, so RemoteTokenIT/RemoteFromAddressIT
# (L0) and RemoteOrderIT (L1-order) fail with empty balances. This sends bc
# from a validator keystore (which holds the genesis distribution) to the test
# pubkey hashes, using the password-protected keystore so the seed never
# touches argv/env (pass.md §1).
#
# Env overrides:
#   L0_URL         default https://eu1.bigtangle.org/
#   L1_URL         default https://ordereu1.bigtangle.org/   (empty = skip)
#   KEYDIR         default /home/jcui/keys/validators
#   MASTER_PASSWORD_FILE  default $KEYDIR/pass.txt
#   L0_SOURCE_KS   default $KEYDIR/l0-0-keystore.json
#   ORDER_SOURCE_KS default $KEYDIR/order-0-keystore.json
#   AMOUNT_SAT     amount per funding UTXO, default 50000000 (5e7)
#   FUND_UTXOS     UTXOs to create per test wallet, default 8 — the remote
#                  suite spends back-to-back and cannot reuse one UTXO until its
#                  change confirms, so it needs several (the local harness mints 64)
#   FUND_L0 / FUND_L1  set to 0 to skip a chain (default 1)
#
# NOTE: the source validator must have a *confirmed, non-spendpending* bc UTXO.
# If the node reports none (getOutputs empty — outputs unconfirmed/spendpending
# in the `outputs` table), the transfer exits NO_CANDIDATES and the chain must
# be re-confirmed before the remote suite can run.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
cd "$ROOT"

L0_URL="${L0_URL:-https://eu1.bigtangle.org/}"
L1_URL="${L1_URL:-https://ordereu1.bigtangle.org/}"
KEYDIR="${KEYDIR:-/home/jcui/keys/validators}"
MASTER_PASSWORD_FILE="${MASTER_PASSWORD_FILE:-${KEYDIR}/pass.txt}"
L0_SOURCE_KS="${L0_SOURCE_KS:-${KEYDIR}/l0-0-keystore.json}"
L0_YUAN_SOURCE_KS="${L0_YUAN_SOURCE_KS:-${KEYDIR}/l0-1-keystore.json}"
ORDER_SOURCE_KS="${ORDER_SOURCE_KS:-${KEYDIR}/order-0-keystore.json}"
AMOUNT_SAT="${AMOUNT_SAT:-50000000}"
FUND_UTXOS="${FUND_UTXOS:-8}"
FUND_L0="${FUND_L0:-1}"
FUND_L1="${FUND_L1:-1}"

TOOL="${SCRIPT_DIR}/validators/SendFromKeystore.java"

# Java 25 (single-file source mode) + a local maven fallback.
if [ -x /tmp/opencode/jdk25/bin/java ]; then
    export JAVA_HOME=/tmp/opencode/jdk25
    export PATH=$JAVA_HOME/bin:$PATH
elif [ -x /home/jcui/.local/java-25/bin/java ]; then
    export JAVA_HOME=/home/jcui/.local/java-25
    export PATH=$JAVA_HOME/bin:$PATH
fi
command -v openssl >/dev/null 2>&1 || { echo "openssl not found" >&2; exit 1; }
[ -x "$JAVA_HOME/bin/java" ] || { echo "java 25 not found (set JAVA_HOME)" >&2; exit 1; }
[ -f "$TOOL" ] || { echo "tool not found: $TOOL" >&2; exit 1; }
[ -f "$MASTER_PASSWORD_FILE" ] || { echo "master password file not found: $MASTER_PASSWORD_FILE" >&2; exit 1; }

# Classpath from the newest layer0 exec jar (BOOT-INF classes + lib), the same
# unpack cache the remote harness uses for the single-file Java tools.
CP_DIR="${FUND_CP_DIR:-$ROOT/target/fund-test-cp}"
if [ ! -d "$CP_DIR/BOOT-INF/classes" ]; then
    EXEC_JAR="$(ls -t "$ROOT"/layer0-server/target/layer0-server-*-exec.jar 2>/dev/null | head -1)"
    [ -n "$EXEC_JAR" ] || { echo "no layer0-server exec jar at layer0-server/target/ (run mvn package)" >&2; exit 1; }
    rm -rf "$CP_DIR"; mkdir -p "$CP_DIR"
    unzip -oq "$EXEC_JAR" 'BOOT-INF/*' -d "$CP_DIR"
fi
CP="$CP_DIR/BOOT-INF/classes:$CP_DIR/BOOT-INF/lib/*"

M2_REPO="$HOME/.m2/repository"
[ -d "$M2_REPO" ] || M2_REPO="/root/.m2/repository"
newest() { find "$M2_REPO" -name "$1-*.jar" ! -name '*sources*' ! -name '*javadoc*' ! -name '*android*' | sort -V | tail -1; }
KEYTOOL_CP="$ROOT/bigtangle-core/target/classes:$(newest slf4j-api):$(newest guava):$(newest bcprov-jdk18on)"

derive_hash() { # $1 = 64-hex seed
    "$JAVA_HOME/bin/java" -cp "$KEYTOOL_CP" net.bigtangle.tools.ValidatorKeyTool pubkey "$1" 2>/dev/null \
        | grep '^PUBKEY_HASH=' | cut -d= -f2
}
SEED_GENESIS="$(printf '01%.0s' {1..32})"
SEED_YUAN="$(printf '03%.0s' {1..32})"
GENESIS_HASH="$(derive_hash "$SEED_GENESIS")"
YUAN_HASH="$(derive_hash "$SEED_YUAN")"
[ -n "$GENESIS_HASH" ] && [ -n "$YUAN_HASH" ] || { echo "cannot derive test wallet pubkey hashes" >&2; exit 1; }

# Decrypt a keystore's password (openssl, same scheme as validatorpass.sh) into
# a transient file. Never written beside the keystore.
TMP="$(mktemp -d)"; chmod 700 "$TMP"
cleanup() { rm -rf "$TMP"; }
trap cleanup EXIT
master_file="$TMP/.master"; head -n1 "$MASTER_PASSWORD_FILE" > "$master_file"; chmod 600 "$master_file"
decrypt_pass() { # $1 = keystore path -> echoes path to plaintext password file
    local ks="$1" enc="$TMP/$(basename "${1%-keystore.json}")-pass"
    local encsrc="${ks%-keystore.json}-pass.enc"
    [ -f "$encsrc" ] || { echo "missing ${encsrc}" >&2; return 1; }
    rm -f "$enc"
    if ! openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -md sha256 \
            -pass "file:${master_file}" -in "$encsrc" -out "$enc" 2>/dev/null; then
        echo "wrong master password or corrupt ${encsrc}" >&2; return 1
    fi
    chmod 600 "$enc"; printf '%s' "$enc"
}

wait_source() { # $1 = api url, $2 = source pubkey hash; wait for confirmed change
    local url="$1" src="$2" i
    [ -n "$src" ] || return 1
    sleep 5
    for i in $(seq 1 80); do
        if curl -s -m 10 -X POST "${url%/}/getOutputs" -H 'Content-Type: application/json' -d "[\"$src\"]" \
                | grep -q '"blockHash"'; then
            return 0
        fi
        sleep 3
    done
    return 1
}

fund() { # $1 = label, $2 = api url, $3 = source keystore, $4 = target hash
    local label="$1" url="$2" ks="$3" to="$4"
    if [ ! -f "$ks" ]; then echo "SKIP $label: source keystore not found: $ks" >&2; return 0; fi
    local pw
    if ! pw="$(decrypt_pass "$ks")"; then echo "FAIL $label: cannot decrypt $ks" >&2; return 1; fi
    local i out tx src
    for i in $(seq 1 "$FUND_UTXOS"); do
        echo "--- $label [$i/$FUND_UTXOS]: ${ks##*/} -> $to ($AMOUNT_SAT sat) @ $url"
        if ! out="$("$JAVA_HOME/bin/java" -cp "$CP" "$TOOL" "$ks" "$pw" "$to" "$AMOUNT_SAT" "$url" 2>/dev/null)"; then
            echo "FAIL $label at UTXO $i: source has no confirmed spendable output (NO_CANDIDATES)" >&2
            return 1
        fi
        tx="$(printf '%s\n' "$out" | sed -n 's/^TXID=//p')"
        src="$(printf '%s\n' "$out" | sed -n 's/^SRC_HASH=//p')"
        echo "    TXID=$tx"
        [ -n "$tx" ] || { echo "FAIL $label: no TXID returned" >&2; return 1; }
        if [ "$i" -lt "$FUND_UTXOS" ]; then
            wait_source "$url" "$src" || { echo "FAIL $label: source change not confirmed after UTXO $i" >&2; return 1; }
        fi
    done
}

rc=0
if [ "$FUND_L0" = "1" ]; then
    fund "L0 genesis" "$L0_URL" "$L0_SOURCE_KS" "$GENESIS_HASH" || rc=1
    fund "L0 yuan"    "$L0_URL" "$L0_YUAN_SOURCE_KS" "$YUAN_HASH" || rc=1
fi
if [ "$FUND_L1" = "1" ] && [ -n "$L1_URL" ]; then
    fund "L1 genesis" "$L1_URL" "$ORDER_SOURCE_KS" "$GENESIS_HASH" || rc=1
fi

echo ""
echo "=== Verify (getOutputs; empty until the tx confirms) ==="
for chk in "L0 $L0_URL $GENESIS_HASH" "L0 $L0_URL $YUAN_HASH" "L1 $L1_URL $GENESIS_HASH"; do
    set -- $chk
    printf '%-3s %s -> ' "$1" "$3"
    curl -s -m 10 -X POST "${2%/}/getOutputs" -H 'Content-Type: application/json' -d "[\"$3\"]" \
        | tr -d '\n' | head -c 160
    echo
done

exit $rc
