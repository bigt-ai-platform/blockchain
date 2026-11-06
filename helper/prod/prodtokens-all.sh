#!/usr/bin/env bash
# prodtokens-all.sh — dump every token except BIG ("bc") to its own CSV.
#
# For each token on the prod BIG node, writes
#   tokens/<tokenname>.csv   with one row per address: address,amount_raw,amount
#
# The aggregation is exactly prodtoken.sh's: unspent + confirmed outputs
# (spent=0 AND confirmed=1) are summed per toaddress, then formatted with the
# token's own decimals and trailing zeros trimmed. Instead of one SSH+MySQL
# call per tokenid (~11k round trips) this pulls the whole non-bc output set
# once and splits it locally, which produces identical numbers.
#
# Env overrides (same names/defaults as prodtoken.sh):
#   SSH_HOST        node host, default p.bigtangle.org
#   SSH_USER        default root
#   SSH_KEY         default ~/.ssh/id_rsa
#   MYSQL_CONTAINER docker mysql container, default bigtangle-mysql
#   MYSQL_USER      default root
#   MYSQL_PASSWORD  default test1234
#   DB_NAME         default info
#   OUTDIR          default <script dir>/tokens
#   EXCLUDE_TOKEN   default bc (the BIG token)
#   MIN_ADDRESSES   only write tokens held by > this many addresses
#                   (default 0 = every token with at least one holder)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SSH_HOST="${SSH_HOST:-p.bigtangle.org}"
SSH_USER="${SSH_USER:-root}"
SSH_KEY="${SSH_KEY:-$HOME/.ssh/id_rsa}"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-bigtangle-mysql}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-test1234}"
DB_NAME="${DB_NAME:-info}"
OUTDIR="${OUTDIR:-$SCRIPT_DIR/tokens}"
EXCLUDE_TOKEN="${EXCLUDE_TOKEN:-bc}"
MIN_ADDRESSES="${MIN_ADDRESSES:-0}"

SSH_OPTS="-o BatchMode=yes -o ConnectTimeout=15 -o StrictHostKeyChecking=accept-new -i $SSH_KEY"
MYSQL="docker exec $MYSQL_CONTAINER mysql -u$MYSQL_USER -p$MYSQL_PASSWORD --batch -N --default-character-set=utf8mb4"

tmpdir=$(mktemp -d)
trap 'rm -rf "$tmpdir"' EXIT

echo "Querying $SSH_HOST:$DB_NAME token metadata + non-$EXCLUDE_TOKEN outputs" >&2

ssh $SSH_OPTS "${SSH_USER}@${SSH_HOST}" \
  "$MYSQL -e \"USE $DB_NAME; SELECT tokenid, tokenname, decimals, tokenindex FROM tokens;\"" \
  2>/dev/null > "$tmpdir/tokens.tsv"

ssh $SSH_OPTS "${SSH_USER}@${SSH_HOST}" \
  "$MYSQL -e \"USE $DB_NAME; SELECT tokenid, toaddress, HEX(coinvalue) FROM outputs WHERE spent=0 AND confirmed=1 AND tokenid<>'$EXCLUDE_TOKEN';\"" \
  2>/dev/null > "$tmpdir/outputs.tsv"

mkdir -p "$OUTDIR"

python3 - "$tmpdir/tokens.tsv" "$tmpdir/outputs.tsv" "$OUTDIR" "$EXCLUDE_TOKEN" "$MIN_ADDRESSES" <<'PYEOF'
import csv, os, re, sys

tokens_path, outputs_path, outdir, exclude, min_addrs = sys.argv[1:6]
min_addrs = int(min_addrs)

# --- token metadata: latest definition wins (highest tokenindex) -----------
meta = {}
dupe_counts = {}
with open(tokens_path, encoding="utf-8", errors="replace") as f:
    for line in f:
        parts = line.rstrip("\n").split("\t")
        if len(parts) < 4:
            continue
        tokenid, name, dec, idx = parts[0], parts[1], parts[2], parts[3]
        if tokenid == exclude:
            continue
        try:
            dec = int(dec)
        except ValueError:
            dec = 0
        try:
            idx = int(idx)
        except ValueError:
            idx = 0
        prev = meta.get(tokenid)
        if prev is None or idx > prev[0]:
            meta[tokenid] = (idx, name, dec)

# --- aggregate raw outputs per (tokenid, address) --------------------------
totals = {}
with open(outputs_path, encoding="utf-8", errors="replace") as f:
    for line in f:
        parts = line.rstrip("\n").split("\t")
        if len(parts) < 3:
            continue
        tokenid, addr, hexval = parts[0], parts[1], parts[2]
        try:
            raw = int.from_bytes(bytes.fromhex(hexval), "big", signed=True)
        except ValueError:
            continue
        if raw <= 0:
            continue
        key = (tokenid, addr)
        totals[key] = totals.get(key, 0) + raw

def fmt(raw, d):
    if d <= 0:
        return str(raw)
    numbers, rem = divmod(raw, 10 ** d)
    if rem == 0:
        return str(numbers)
    return "%s.%s" % (numbers, str(rem).rjust(d, "0").rstrip("0"))

def safe_name(name):
    name = (name or "").strip().replace("/", "_").replace("\\", "_")
    name = re.sub(r"[^0-9A-Za-z._\-\u4e00-\u9fff]+", "_", name)
    name = name.strip("._") or "token"
    return name[:120]

# --- choose unique filenames ----------------------------------------------
by_token = {}
for (tokenid, addr), raw in totals.items():
    by_token.setdefault(tokenid, []).append((addr, raw))

skipped_small = sum(1 for rows in by_token.values() if len(rows) <= min_addrs)
by_token = {t: rows for t, rows in by_token.items() if len(rows) > min_addrs}

used = set()
files = {}
for tokenid in sorted(by_token):
    name = meta.get(tokenid, (0, tokenid, 0))[1]
    base = safe_name(name)
    cand = base
    if cand.lower() in used:
        cand = "%s_%s" % (base, tokenid[:8])
    n = 2
    while cand.lower() in used:
        cand = "%s_%s_%d" % (base, tokenid[:8], n)
        n += 1
    used.add(cand.lower())
    files[tokenid] = cand + ".csv"

index_rows = []
for tokenid in sorted(by_token):
    idx, name, dec = meta.get(tokenid, (0, tokenid, 0))
    rows = sorted(by_token[tokenid], key=lambda r: r[0])
    grand = 0
    path = os.path.join(outdir, files[tokenid])
    with open(path, "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh, lineterminator="\n")
        w.writerow(["address", "amount_raw", "amount"])
        for addr, raw in rows:
            grand += raw
            w.writerow([addr, raw, fmt(raw, dec)])
    index_rows.append([tokenid, name, dec, files[tokenid], len(rows), grand, fmt(grand, dec)])

with open(os.path.join(outdir, "index.csv"), "w", newline="", encoding="utf-8") as fh:
    w = csv.writer(fh, lineterminator="\n")
    w.writerow(["tokenid", "tokenname", "decimals", "file", "addresses", "amount_raw", "amount"])
    w.writerows(index_rows)

print("wrote %d token CSVs to %s (%d tokens with <=%d addresses skipped)"
      % (len(files), outdir, skipped_small, min_addrs))
PYEOF
