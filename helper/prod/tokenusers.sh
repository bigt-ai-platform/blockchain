#!/usr/bin/env bash
# tokenusers.sh — enrich a genesis / token-holder list with the vmproject user
# identity (userid, email, screenname, fullname, public key) and write a ranked
# CSV sorted by balance descending.
#
# The vmproject app DB lives in the `mysql-cc` container on s1001 (database
# `info`). Three tables are pulled once and joined locally:
#
#   pubkey      (address, userid, publickey)
#   vm_deposit  (address, userid)            — secondary address→user mapping
#   Account     (id, email, screenname, firstName, lastName)
#
# Input is either comma-separated (GenesisOutput.old.csv: address,pubkey,value)
# or whitespace-aligned (GenesisOutput1.csv: address amount_raw amount). The
# balance column is auto-detected: value | value_raw | amount_raw.
#
# Output columns (same shape as the existing historyfunds.csv):
#   rank,address,value_raw,value_big,genesis_pubkey,userid,email,screenname,
#   fullname,publickey,source
#
# `source` is where the user match came from: pubkey | deposit |
# pubkey+deposit | none. Unmatched rows are kept with empty user columns.
#
# Usage:
#   ./tokenusers.sh [INPUT.csv] [-o OUTPUT.csv]
#
# Defaults:
#   INPUT   helper/prodsim/genesis/GenesisOutput1.csv when present,
#           otherwise helper/prodsim/genesis/GenesisOutput.old.csv
#   OUTPUT  historyfunds.csv next to INPUT
#
# Env overrides:
#   SSH_HOST          default s1001.bigt.ai
#   SSH_USER          default root
#   SSH_KEY           default ~/.ssh/oraclevpc.key (falls back to ~/.ssh/id_rsa)
#   MYSQL_CONTAINER   default mysql-cc
#   DB_NAME           default info
#   MYSQL_PASSWORD    default read from MYSQL_ROOT_PASSWORD inside the container
#   DECIMALS          default 6 (BIGTANGLE_DECIMAL)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
GENESIS_DIR="${ROOT}/helper/prodsim/genesis"

SSH_HOST="${SSH_HOST:-s1001.bigt.ai}"
SSH_USER="${SSH_USER:-root}"
if [ -z "${SSH_KEY:-}" ]; then
    if [ -f "$HOME/.ssh/oraclevpc.key" ]; then
        SSH_KEY="$HOME/.ssh/oraclevpc.key"
    else
        SSH_KEY="$HOME/.ssh/id_rsa"
    fi
fi
MYSQL_CONTAINER="${MYSQL_CONTAINER:-mysql-cc}"
DB_NAME="${DB_NAME:-info}"
DECIMALS="${DECIMALS:-6}"

usage() {
    sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'
    exit "${1:-0}"
}

INPUT=""
OUTPUT=""
while [ $# -gt 0 ]; do
    case "$1" in
        -o|--output) OUTPUT="${2:-}"; shift 2 ;;
        -h|--help) usage 0 ;;
        --) shift; break ;;
        -*) echo "Unknown option: $1" >&2; usage 2 ;;
        *) INPUT="$1"; shift ;;
    esac
done

if [ -z "$INPUT" ]; then
    if [ -f "${GENESIS_DIR}/GenesisOutput1.csv" ]; then
        INPUT="${GENESIS_DIR}/GenesisOutput1.csv"
    else
        INPUT="${GENESIS_DIR}/GenesisOutput.old.csv"
    fi
fi
[ -f "$INPUT" ] || { echo "Input file not found: $INPUT" >&2; exit 2; }
if [ -z "$OUTPUT" ]; then
    OUTPUT="$(cd "$(dirname "$INPUT")" && pwd)/historyfunds.csv"
fi

SSH_OPTS="-o BatchMode=yes -o ConnectTimeout=15 -o StrictHostKeyChecking=accept-new -i ${SSH_KEY}"

# Resolve the MySQL password from the container unless already provided, so no
# credential is baked into this file.
if [ -z "${MYSQL_PASSWORD:-}" ]; then
    MYSQL_PASSWORD="$(ssh ${SSH_OPTS} "${SSH_USER}@${SSH_HOST}" \
        "docker exec ${MYSQL_CONTAINER} printenv MYSQL_ROOT_PASSWORD" 2>/dev/null || true)"
    [ -n "$MYSQL_PASSWORD" ] || {
        echo "Could not read MYSQL_ROOT_PASSWORD from ${MYSQL_CONTAINER}; set MYSQL_PASSWORD." >&2
        exit 1
    }
fi

TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

# Run one SQL query against the app DB. The SQL is base64-encoded so quotes and
# newlines survive the SSH/docker-exec layers untouched.
remote_sql() {
    local sql="$1" b64
    b64="$(printf '%s' "$sql" | base64 -w0)"
    ssh ${SSH_OPTS} "${SSH_USER}@${SSH_HOST}" \
        "docker exec -e MYSQL_PWD=$(printf '%q' "$MYSQL_PASSWORD") ${MYSQL_CONTAINER} \
         sh -c 'printf %s ${b64} | base64 -d | mysql -uroot --default-character-set=utf8mb4 -N -B ${DB_NAME}'"
}

echo "Pulling vmproject user tables from ${SSH_HOST}:${MYSQL_CONTAINER}/${DB_NAME} ..." >&2

# Pull one query to a TSV, retrying a truncated stream. mysql batch mode writes
# one tab-separated row per line, so a short line means the transfer was cut
# (the s1001 uplink can drop a multi-MB pull); without the check a partial dump
# silently loses user matches.
pull_tsv() { # $1=out file $2=minimum field count $3=sql
    local out="$1" min="$2" sql="$3" attempt
    for attempt in 1 2 3; do
        remote_sql "$sql" > "$out" || true
        if [ -s "$out" ] &&
           awk -F'\t' -v n="$min" 'NF < n { bad++ } END { exit (bad ? 1 : 0) }' "$out"; then
            return 0
        fi
        echo "  dump attempt ${attempt} for $(basename "$out") was empty/truncated; retrying" >&2
        sleep 2
    done
    echo "giving up on $(basename "$out") after 3 attempts" >&2
    return 1
}

pull_tsv "${TMPDIR}/pubkeys.tsv" 3 \
    "SELECT address, userid, IFNULL(publickey,'') FROM pubkey"
pull_tsv "${TMPDIR}/deposit.tsv" 2 \
    "SELECT DISTINCT address, userid FROM vm_deposit WHERE address IS NOT NULL AND address <> ''"
pull_tsv "${TMPDIR}/accounts.tsv" 5 \
    "SELECT id, IFNULL(email,''), IFNULL(screenname,''), IFNULL(firstName,''), IFNULL(lastName,'') FROM Account"

echo "Input : $INPUT"
echo "Output: $OUTPUT"

python3 - "$INPUT" "$OUTPUT" "$TMPDIR" "$DECIMALS" <<'PYEOF'
import csv
import os
import sys
from collections import Counter

input_path, output_path, tmpdir, decimals = sys.argv[1:5]
decimals = int(decimals)

accounts = {}
with open(os.path.join(tmpdir, "accounts.tsv"), encoding="utf-8", errors="replace") as f:
    for line in f:
        p = line.rstrip("\n").split("\t")
        if len(p) >= 5:
            fullname = (p[3].strip() + " " + p[4].strip()).strip()
            accounts[p[0].strip()] = {
                "email": p[1],
                "screenname": p[2],
                "fullname": fullname,
            }

pubkeys = {}
with open(os.path.join(tmpdir, "pubkeys.tsv"), encoding="utf-8", errors="replace") as f:
    for line in f:
        p = line.rstrip("\n").split("\t")
        if len(p) < 2 or not p[0].strip():
            continue
        address, userid = p[0].strip(), p[1].strip()
        key = p[2] if len(p) > 2 else ""
        prev = pubkeys.get(address)
        # A stored public key wins over an empty one when an address repeats.
        if prev is None or (not prev[1] and key):
            pubkeys[address] = (userid, key)

deposits = {}
with open(os.path.join(tmpdir, "deposit.tsv"), encoding="utf-8", errors="replace") as f:
    for line in f:
        p = line.rstrip("\n").split("\t")
        if len(p) < 2 or not p[0].strip():
            continue
        deposits.setdefault(p[0].strip(), set()).add(p[1].strip())

# ---- read the input (comma CSV or whitespace-aligned) ---------------------
with open(input_path, encoding="utf-8-sig", errors="replace") as f:
    first = f.readline()
    if not first:
        sys.exit("input file is empty")
    f.seek(0)
    if "," in first:
        reader = list(csv.DictReader(f))
    else:
        # Whitespace-aligned (GenesisOutput1.csv): the file pointer is back at
        # 0, so consume the header line before iterating the data rows.
        header = f.readline().split()
        reader = [dict(zip(header, line.split())) for line in f if line.strip()]

if not reader:
    sys.exit("input file has no data rows")
if "address" not in reader[0]:
    sys.exit("input is missing the 'address' column")

value_col = next((c for c in ("value", "value_raw", "amount_raw") if c in reader[0]), None)
if value_col is None:
    sys.exit("input needs a balance column: value, value_raw or amount_raw")

def to_raw(v):
    v = (v or "").strip()
    if not v:
        return 0
    if "." in v:
        return int(round(float(v) * (10 ** decimals)))
    return int(v)

rows = []
deposit_conflicts = 0
skipped_footer = 0
# GenesisOutput1.csv ends with a "TOTAL" summary line; it is not a holder.
for r in reader:
    address = (r.get("address") or "").strip()
    if not address:
        continue
    if address.upper() in ("TOTAL", "SUM", "TOTAL:"):
        skipped_footer += 1
        continue
    raw = to_raw(r.get(value_col))
    uid = ""
    pub = ""
    source = "none"
    if address in pubkeys:
        uid, pub = pubkeys[address]
        source = "pubkey"
    if address in deposits:
        users = sorted(deposits[address])
        if not uid:
            # vm_deposit is the only mapping for this address. Flag it when the
            # address is linked to more than one user (the lowest is chosen),
            # since that is a genuine ambiguity rather than a pubkey override.
            if len(users) > 1:
                deposit_conflicts += 1
            uid = users[0]
        source = "pubkey+deposit" if source == "pubkey" else "deposit"
    acc = accounts.get(uid, {}) if uid else {}
    rows.append({
        "address": address,
        "value_raw": raw,
        "value_big": f"{raw / (10 ** decimals):.6f}",
        "genesis_pubkey": (r.get("pubkey") or "").strip(),
        "userid": uid,
        "email": acc.get("email", ""),
        "screenname": acc.get("screenname", ""),
        "fullname": acc.get("fullname", ""),
        "publickey": pub,
        "source": source,
    })

rows.sort(key=lambda r: r["value_raw"], reverse=True)

fields = ["rank", "address", "value_raw", "value_big", "genesis_pubkey",
          "userid", "email", "screenname", "fullname", "publickey", "source"]
with open(output_path, "w", newline="", encoding="utf-8") as f:
    w = csv.DictWriter(f, fieldnames=fields)
    w.writeheader()
    for i, r in enumerate(rows, 1):
        w.writerow({"rank": i, **r})

total = sum(r["value_raw"] for r in rows)
matched = [r for r in rows if r["userid"]]
with_email = sum(1 for r in matched if r["email"])
matched_value = sum(r["value_raw"] for r in matched)
print(f"rows              : {len(rows)}")
if skipped_footer:
    print(f"skipped footer    : {skipped_footer} summary row(s)")
print(f"matched to a user : {len(matched)} ({len(matched) / len(rows) * 100:.2f}% of addresses, "
      f"{matched_value / total * 100 if total else 0:.4f}% of value)")
print(f"with email        : {with_email}")
print(f"with public key   : {sum(1 for r in rows if r['publickey'])}")
print(f"source            : {dict(Counter(r['source'] for r in rows))}")
if deposit_conflicts:
    print(f"deposit conflicts : {deposit_conflicts} (picked the lowest userid)")
print(f"sorted descending : {all(rows[i]['value_raw'] >= rows[i+1]['value_raw'] for i in range(len(rows) - 1))}")
PYEOF

echo "Wrote $(wc -l < "$OUTPUT") lines to $OUTPUT" >&2
