#!/usr/bin/env bash
# prodmigration.sh — build the production genesis distribution CSV from the
# legacy BIG holder snapshot.
#
#   1. Snapshot the legacy `bc` holders from bigtangle-mysql via prodtoken.sh
#      into helper/prodsim/genesis/GenesisOutput1.csv (address + raw amount).
#   2. Merge that snapshot into helper/prodsim/genesis/GenesisOutput.csv:
#        - drop addresses listed in GenesisOutputExclude.csv
#        - add the addresses/amounts in GenesisOutputInclude.csv
#        - add the validator funding rows from /home/jcui/keys/validators/
#          (default: genesis-l0-5.csv, only rows at/below MAX_VALIDATOR_FUND_RAW;
#           that file's large "rest of supply" row is skipped)
#        - assign the remainder of BigtangleCoinTotal to REST_ADDRESS
#
# The output format is the one consumed by helper/prod/genesis-payout.sh and
# UtilGeneseBlock.loadGenesisOutputsFromCsv():
#
#     address,pubkey,value
#
# `value` is the raw amount in smallest units (10^6 per BIG). Rows are written
# largest allocation first (value descending, address/pubkey as tie-breaker).
#
# Usage:
#   ./helper/prod/prodmigration.sh                 # re-snapshot + rebuild
#   ./helper/prod/prodmigration.sh --skip-snapshot # rebuild from existing CSV
#   IMAGE_TAG=0.6.120 ./helper/prod/prodmigration.sh --skip-snapshot --reset
#       # after rebuilding, call: prod.sh reset --yes with GENESIS_CSV=<OUT_CSV>
#       # (destructive: wipes L0 DBs + purges L0 Kafka topics)
#   ... --reset --dry-run   # show the reset plan, do not call prod.sh
#
# Env overrides:
#   TOKENID                 legacy token id (default bc)
#   SSH_HOST                legacy MySQL host (default s1001.bigt.ai)
#   SSH_USER                SSH user (default root)
#   SSH_KEY                 SSH key (default ~/.ssh/oraclevpc.key)
#   SNAPSHOT_CSV            prodtoken output (default GenesisOutput1.csv)
#   OUT_CSV                 merged output (default GenesisOutput.csv)
#   EXCLUDE_CSV             exclusion list (default GenesisOutputExclude.csv)
#   INCLUDE_CSV             additions CSV (default GenesisOutputInclude.csv)
#   VALIDATORS_DIR          validator key dir (default /home/jcui/keys/validators)
#   VALIDATOR_FUNDS_CSV     validator funding rows (default genesis-l0-5.csv)
#   MAX_VALIDATOR_FUND_RAW  largest row treated as a fund (default 1e12)
#   REST_ADDRESS            remainder recipient
#                           (default 18WwgzVFPg9s2ssj4JSnWjgRb7cq4iTApa)
#   TOTAL_SUPPLY            BigtangleCoinTotal (default 1e17)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
GENESIS_DIR="${ROOT}/helper/prodsim/genesis"

TOKENID="${TOKENID:-bc}"
SSH_HOST="${SSH_HOST:-s1001.bigt.ai}"
SSH_USER="${SSH_USER:-root}"
SSH_KEY="${SSH_KEY:-$HOME/.ssh/oraclevpc.key}"

SNAPSHOT_CSV="${SNAPSHOT_CSV:-${GENESIS_DIR}/GenesisOutput1.csv}"
OUT_CSV="${OUT_CSV:-${GENESIS_DIR}/GenesisOutput.csv}"
EXCLUDE_CSV="${EXCLUDE_CSV:-${GENESIS_DIR}/GenesisOutputExclude.csv}"
INCLUDE_CSV="${INCLUDE_CSV:-${GENESIS_DIR}/GenesisOutputInclude.csv}"
VALIDATORS_DIR="${VALIDATORS_DIR:-/home/jcui/keys/validators}"
VALIDATOR_FUNDS_CSV="${VALIDATOR_FUNDS_CSV:-${VALIDATORS_DIR}/genesis-l0-5.csv}"
MAX_VALIDATOR_FUND_RAW="${MAX_VALIDATOR_FUND_RAW:-1000000000000}"
REST_ADDRESS="${REST_ADDRESS:-18WwgzVFPg9s2ssj4JSnWjgRb7cq4iTApa}"
TOTAL_SUPPLY="${TOTAL_SUPPLY:-100000000000000000}"

SKIP_SNAPSHOT=0
RESET=0
DRY_RUN=0
for arg in "$@"; do
    case "$arg" in
        --skip-snapshot) SKIP_SNAPSHOT=1 ;;
        --reset) RESET=1 ;;
        --dry-run) DRY_RUN=1 ;;
        -h|--help) sed -n '2,60p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "unknown argument: $arg (see --help)" >&2; exit 1 ;;
    esac
done

say() { echo "[prodmigration] $*" >&2; }
die() { echo "[prodmigration] ERROR: $*" >&2; exit 1; }

# ── 1. Snapshot legacy holders ───────────────────────────────────────────────
if [ "$SKIP_SNAPSHOT" -eq 1 ]; then
    say "skipping snapshot; using existing ${SNAPSHOT_CSV}"
    [ -s "$SNAPSHOT_CSV" ] || die "snapshot missing or empty: ${SNAPSHOT_CSV}"
else
    say "snapshotting tokenid=${TOKENID} from ${SSH_USER}@${SSH_HOST} → ${SNAPSHOT_CSV}"
    SSH_HOST="$SSH_HOST" SSH_USER="$SSH_USER" SSH_KEY="$SSH_KEY" \
        "${SCRIPT_DIR}/prodtoken.sh" "$TOKENID" > "$SNAPSHOT_CSV"
    [ -s "$SNAPSHOT_CSV" ] || die "prodtoken.sh produced an empty snapshot"
fi

[ -f "$EXCLUDE_CSV" ] || die "exclude CSV not found: ${EXCLUDE_CSV}"
[ -f "$INCLUDE_CSV" ] || die "include CSV not found: ${INCLUDE_CSV}"
[ -f "$VALIDATOR_FUNDS_CSV" ] || die "validator funds CSV not found: ${VALIDATOR_FUNDS_CSV}"

# ── 2. Merge snapshot + exclude/include + validator funds + remainder ───────
SNAPSHOT_CSV="$SNAPSHOT_CSV" \
OUT_CSV="$OUT_CSV" \
EXCLUDE_CSV="$EXCLUDE_CSV" \
INCLUDE_CSV="$INCLUDE_CSV" \
VALIDATOR_FUNDS_CSV="$VALIDATOR_FUNDS_CSV" \
MAX_VALIDATOR_FUND_RAW="$MAX_VALIDATOR_FUND_RAW" \
REST_ADDRESS="$REST_ADDRESS" \
TOTAL_SUPPLY="$TOTAL_SUPPLY" \
python3 - <<'PYEOF'
import csv
import os
import sys

snapshot_csv = os.environ["SNAPSHOT_CSV"]
out_csv = os.environ["OUT_CSV"]
exclude_csv = os.environ["EXCLUDE_CSV"]
include_csv = os.environ["INCLUDE_CSV"]
validator_csv = os.environ["VALIDATOR_FUNDS_CSV"]
max_validator_fund = int(os.environ["MAX_VALIDATOR_FUND_RAW"])
rest_address = os.environ["REST_ADDRESS"].strip()
total_supply = int(os.environ["TOTAL_SUPPLY"])

# address -> raw amount
legacy = {}
with open(snapshot_csv, encoding="utf-8") as f:
    for line in f:
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if parts[0].lower() == "address" or parts[0].upper() == "TOTAL":
            continue
        if len(parts) < 2 or not parts[1].isdigit():
            raise SystemExit(f"bad snapshot row: {line!r}")
        legacy[parts[0]] = legacy.get(parts[0], 0) + int(parts[1])

excluded = set()
with open(exclude_csv, encoding="utf-8") as f:
    for line in f:
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if line.lower() == "address":
            continue
        excluded.add(line.split(",")[0].strip())

include = {}
with open(include_csv, encoding="utf-8") as f:
    for line in f:
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = [p.strip() for p in line.replace(",", " ").split()]
        if len(parts) < 2 or parts[0].lower() == "address":
            continue
        if not parts[1].isdigit():
            raise SystemExit(f"bad include row (amount must be raw integer): {line!r}")
        include[parts[0]] = include.get(parts[0], 0) + int(parts[1])

validator_funds = []  # (address, pubkey, value)
validator_skipped = []
with open(validator_csv, encoding="utf-8") as f:
    for line in f:
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        cols = [c.strip() for c in line.split(",")]
        if cols[0].lower() == "address":
            continue
        if len(cols) < 3 or not cols[2]:
            continue
        address, pubkey, value = cols[0], cols[1], int(cols[2])
        if value > max_validator_fund:
            validator_skipped.append((address, pubkey, value))
            continue
        validator_funds.append((address, pubkey, value))

# Recipients are keyed by pubkey when present, otherwise by address. This
# keeps a pubkey-only funding row distinct from a same-address holder row and
# sums duplicate recipients.
rows = {}

def add(address, pubkey, value):
    if value <= 0:
        return
    key = ("pub", pubkey) if pubkey else ("addr", address)
    if key not in rows:
        rows[key] = [address, pubkey, 0]
    rows[key][2] += value

excluded_sum = 0
excluded_found = 0
excluded_missing = []
for address, value in legacy.items():
    if address in excluded:
        excluded_sum += value
        excluded_found += 1
        continue
    add(address, "", value)
for address in excluded:
    if address not in legacy:
        excluded_missing.append(address)

for address, value in include.items():
    add(address, "", value)

for address, pubkey, value in validator_funds:
    add(address, pubkey, value)

legacy_kept = sum(v for a, v in legacy.items() if a not in excluded)
include_sum = sum(include.values())
validator_sum = sum(v for _, _, v in validator_funds)
merged_sum = legacy_kept + include_sum + validator_sum

if merged_sum > total_supply:
    raise SystemExit(
        "merged distribution exceeds supply: "
        f"{merged_sum} > {total_supply} (over by {merged_sum - total_supply})"
    )

rest = total_supply - merged_sum
if rest > 0:
    add(rest_address, "", rest)

final_sum = sum(r[2] for r in rows.values())
if final_sum != total_supply:
    raise SystemExit(f"final sum {final_sum} != supply {total_supply}")

# Largest allocation first; address/pubkey is the deterministic tie-breaker.
ordered = sorted(rows.values(), key=lambda r: (-r[2], r[0], r[1]))
with open(out_csv, "w", encoding="utf-8", newline="") as f:
    f.write("address,pubkey,value\n")
    for address, pubkey, value in ordered:
        f.write(f"{address},{pubkey},{value}\n")

print(f"snapshot      : {snapshot_csv}", file=sys.stderr)
print(f"legacy rows   : {len(legacy)}  kept={len(legacy)-excluded_found}  "
      f"excluded={excluded_found} (sum {excluded_sum})", file=sys.stderr)
if excluded_missing:
    print(f"exclude missed: {len(excluded_missing)} not in snapshot "
          f"({', '.join(excluded_missing)})", file=sys.stderr)
print(f"include rows  : {len(include)} (sum {include_sum})", file=sys.stderr)
print(f"validator rows: {len(validator_funds)} (sum {validator_sum})", file=sys.stderr)
for address, pubkey, value in validator_skipped:
    print(f"  skip rest-sized validator row: address={address or '-'} "
          f"pubkey={pubkey[:24]}… value={value}", file=sys.stderr)
print(f"remainder     : {rest} → {rest_address}", file=sys.stderr)
print(f"output rows   : {len(ordered)} → {out_csv}", file=sys.stderr)
print(f"total         : {final_sum} (BigtangleCoinTotal={total_supply})", file=sys.stderr)
PYEOF

say "done: ${OUT_CSV}"

# ── 3. Optional destructive L0 reset with this genesis CSV ──────────────────
# prod.sh reset stops the L0 nodes, wipes every L0 database, purges the L0
# Kafka topics and redeploys with a fresh genesis. It requires a pinned
# IMAGE_TAG and resolvable validator keys (POS_VALIDATOR_KEY*
# or POS_VALIDATOR_KEYFILES). Opt-in only: pass --reset.
if [ "$RESET" -eq 1 ]; then
    [ -x "${SCRIPT_DIR}/prod.sh" ] || die "prod.sh not found: ${SCRIPT_DIR}/prod.sh"
    [ -n "${IMAGE_TAG:-}" ] || die "--reset requires IMAGE_TAG (e.g. IMAGE_TAG=0.6.120); reset is destructive and must pin an immutable image"

    # prod.sh reset removes the L0 containers before cmd_up, so it cannot
    # inherit these from the live container. Load them from the operator key
    # directory when they are not already in the environment.
    if [ -z "${SERVER_APIKEY:-}" ] && [ -s "${VALIDATORS_DIR}/SERVER_APIKEY" ]; then
        SERVER_APIKEY="$(tr -d '\r\n' < "${VALIDATORS_DIR}/SERVER_APIKEY")"
        export SERVER_APIKEY
        say "loaded SERVER_APIKEY from ${VALIDATORS_DIR}/SERVER_APIKEY"
    fi
    if [ -z "${BRIDGE_VAULT_PUBKEY:-}" ] && [ -s "${VALIDATORS_DIR}/pubkeys.env" ]; then
        BRIDGE_VAULT_PUBKEY="$(sed -n 's/^VALIDATOR_L0-OPERATOR-0_PUBKEY=//p' "${VALIDATORS_DIR}/pubkeys.env" | head -n 1)"
        [ -n "$BRIDGE_VAULT_PUBKEY" ] && export BRIDGE_VAULT_PUBKEY
        [ -n "$BRIDGE_VAULT_PUBKEY" ] && say "loaded BRIDGE_VAULT_PUBKEY (l0-operator-0) from ${VALIDATORS_DIR}/pubkeys.env"
    fi
    [ -n "${SERVER_APIKEY:-}" ] || die "no SERVER_APIKEY in the environment or ${VALIDATORS_DIR}/SERVER_APIKEY — prod.sh would wipe the DBs and then refuse to start"

    say "prod.sh reset --yes: GENESIS_CSV=${OUT_CSV} IMAGE_TAG=${IMAGE_TAG}"
    if [ "$DRY_RUN" -eq 1 ]; then
        say "dry-run: not calling prod.sh reset"
        exit 0
    fi
    GENESIS_CSV="$OUT_CSV" "${SCRIPT_DIR}/prod.sh" reset --yes
fi
