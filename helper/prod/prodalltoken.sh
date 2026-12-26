#!/usr/bin/env bash
# prodalltoken.sh — audit every token on the production L0 network against
# every L0 node, with per-address unspent balances.
#
# Reads each node's PostgreSQL layer0 database over SSH (read-only), rebuilds
# unspent confirmed balances grouped by (tokenid, address), and verifies that
# all configured L0 nodes agree on:
#   * the token list and metadata (decimals, stop, revoked),
#   * each token's unspent output count and total raw supply,
#   * the per-address balance map for each token.
#
# This is the post-reset "all tokens" check. It does not touch L1 chains and
# does not mint or move funds.
#
# Usage:
#   ./prodalltoken.sh [options]
#
# Options:
#   -a, --addresses        print the per-address balance breakdown
#   -t, --token TOKENID    only audit one token (e.g. bc)
#   -h, --help             show this help
#
# Env overrides (defaults match helper/prod/topology.env L0):
#   L0_HOSTS      s1001.bigt.ai,s2001.bigt.ai,hk1003.bigt.ai
#   L0_ADVERTISED eu1.bigtangle.org,eu2.bigtangle.org,hk1.bigtangle.org
#   SSH_USER      root
#   SSH_OPTS      -o BatchMode=yes -o ConnectTimeout=10 -i ~/.ssh/oraclevpc.key
#   JUMP_HOST     (empty)
#   PG_CONTAINER  l0eu-pg
#   DB_NAME       layer0
#   DB_USER       root
#
# Exit code: 0 = every node read and all nodes agree, 1 = read failure or
# divergence, 2 = usage error.
set -euo pipefail

usage() {
    sed -n '2,/^set -euo pipefail$/{ /^set -euo pipefail$/d; s/^# \{0,1\}//; p }' "$0"
}

show_addresses=0
token_filter=""
while (($#)); do
    case $1 in
        -a|--addresses) show_addresses=1 ;;
        -t|--token)
            [[ ${2:-} ]] || { echo "--token needs a token id" >&2; exit 2; }
            token_filter=$2
            shift
            ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
    shift
done

SSH_USER="${SSH_USER:-root}"
SSH_OPTS="${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -i ${HOME}/.ssh/oraclevpc.key}"
JUMP_HOST="${JUMP_HOST-}"
L0_HOSTS="${L0_HOSTS:-s1001.bigt.ai,s2001.bigt.ai,hk1003.bigt.ai}"
L0_ADVERTISED="${L0_ADVERTISED:-eu1.bigtangle.org,eu2.bigtangle.org,hk1.bigtangle.org}"
PG_CONTAINER="${PG_CONTAINER:-l0eu-pg}"
DB_NAME="${DB_NAME:-layer0}"
DB_USER="${DB_USER:-root}"

for cmd in ssh python3; do
    command -v "$cmd" >/dev/null || { echo "Missing dependency: $cmd" >&2; exit 1; }
done

IFS=',' read -ra HOSTS <<< "$L0_HOSTS"
IFS=',' read -ra ADVS <<< "$L0_ADVERTISED"
if (( ${#HOSTS[@]} != ${#ADVS[@]} )); then
    echo "L0_HOSTS and L0_ADVERTISED must have the same number of entries" >&2
    exit 2
fi

ssh_transport() { # $1=host
    if [[ -n ${JUMP_HOST:-} ]]; then
        printf 'ssh %s -J %s -o StrictHostKeyChecking=accept-new' "$SSH_OPTS" "$JUMP_HOST"
    else
        printf 'ssh %s -o StrictHostKeyChecking=accept-new' "$SSH_OPTS"
    fi
}

remote() { # $1=host, rest=command
    local host=$1
    shift
    # shellcheck disable=SC2086
    $(ssh_transport "$host") "${SSH_USER}@${host}" "$@"
}

tmpdir=$(mktemp -d)
trap 'rm -rf -- "$tmpdir"' EXIT
manifest="$tmpdir/manifest.tsv"
: > "$manifest"

sql=$(cat <<'SQL'
COPY (
  SELECT 'T' AS kind, t.tokenid, COALESCE(t.tokenname, '') AS name,
         COALESCE(t.decimals::text, '') AS decimals, '' AS address,
         '' AS value_hex,
         'stop=' || COALESCE(t.tokenstop::text, '') || ',revoked=' ||
             COALESCE(t.revoked::text, '') AS flags
  FROM tokens t
  UNION ALL
  SELECT 'O', o.tokenid, '', '', COALESCE(o.toaddress, ''),
         encode(o.coinvalue, 'hex'), ''
  FROM outputs o
  WHERE o.confirmed AND NOT o.spent
  UNION ALL
  SELECT 'C', '', '', '', '', '', COALESCE(max(b.chainlength), 0)::text
  FROM blocks b
  WHERE b.confirmed
) TO STDOUT WITH (FORMAT csv)
SQL
)

for i in "${!HOSTS[@]}"; do
    host="${HOSTS[$i]}"
    adv="${ADVS[$i]}"
    label="${adv%%.*}"
    out="$tmpdir/node-$i.csv"
    if printf '%s\n' "$sql" | remote "$host" \
            "docker exec -i $PG_CONTAINER psql -U $DB_USER -d $DB_NAME -At" \
            > "$out" 2>"$tmpdir/node-$i.err"; then
        printf '%s\t%s\t%s\t%s\tok\n' "$label" "$host" "$adv" "$out" >> "$manifest"
    else
        err=$(tail -n 1 "$tmpdir/node-$i.err" 2>/dev/null || true)
        printf '%s\t%s\t%s\t%s\tfail\t%s\n' "$label" "$host" "$adv" "$out" "$err" >> "$manifest"
    fi
done

python3 - "$manifest" "$show_addresses" "$token_filter" <<'PY'
import csv
import hashlib
import sys

manifest_path, show_addresses_arg, token_filter = sys.argv[1:4]
show_addresses = show_addresses_arg == "1"

TOKEN_META_FIELDS = ("name", "decimals", "flags")


def decode_hex_int(hex_value):
    if not hex_value:
        return 0
    raw = bytes.fromhex(hex_value)
    return int.from_bytes(raw, "big", signed=True)


def fmt_amount(raw, decimals):
    if decimals < 0:
        raise ValueError("negative decimals")
    sign = "-" if raw < 0 else ""
    value = abs(raw)
    whole, frac = divmod(value, 10 ** decimals)
    if decimals == 0 or frac == 0:
        return f"{sign}{whole}" if decimals == 0 else f"{sign}{whole}"
    frac_text = str(frac).rjust(decimals, "0").rstrip("0")
    return f"{sign}{whole}.{frac_text}"


def address_digest(balances):
    lines = []
    for address in sorted(balances):
        lines.append(f"{address}\t{balances[address]}")
    payload = "\n".join(lines).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def load_node(path):
    node = {
        "tokens": {},       # tokenid -> {name, decimals, flags}
        "outputs": {},      # tokenid -> {address: raw sum}
        "output_count": {},  # tokenid -> number of unspent outputs
        "chainlength": None,
        "unknown_tokens": set(),
    }
    with open(path, newline="") as handle:
        for row in csv.reader(handle):
            if not row:
                continue
            kind = row[0]
            if kind == "C":
                try:
                    node["chainlength"] = int(row[6])
                except (ValueError, IndexError):
                    node["chainlength"] = None
            elif kind == "T":
                if len(row) < 7:
                    continue
                tokenid = row[1]
                decimals_text = row[3].strip()
                try:
                    decimals = int(decimals_text) if decimals_text else 0
                except ValueError:
                    decimals = 0
                node["tokens"][tokenid] = {
                    "name": row[2],
                    "decimals": decimals,
                    "flags": row[6],
                }
            elif kind == "O":
                if len(row) < 6:
                    continue
                tokenid = row[1]
                address = row[4]
                try:
                    amount = decode_hex_int(row[5])
                except ValueError:
                    print(f"FAIL: invalid coinvalue hex for token {tokenid}: {row[5]!r}",
                          file=sys.stderr)
                    raise
                if token_filter and tokenid != token_filter:
                    continue
                if tokenid not in node["tokens"]:
                    node["unknown_tokens"].add(tokenid)
                node["outputs"].setdefault(tokenid, {})
                node["outputs"][tokenid][address] = (
                    node["outputs"][tokenid].get(address, 0) + amount
                )
                node["output_count"][tokenid] = node["output_count"].get(tokenid, 0) + 1
            # Unknown record kinds are ignored; the query only emits T/O/C.
    if token_filter:
        node["tokens"] = {k: v for k, v in node["tokens"].items() if k == token_filter}
        node["outputs"] = {k: v for k, v in node["outputs"].items() if k == token_filter}
        node["output_count"] = {k: v for k, v in node["output_count"].items()
                                if k == token_filter}
        node["unknown_tokens"] = {k for k in node["unknown_tokens"] if k == token_filter}
    return node


nodes = []
failures = []
with open(manifest_path) as handle:
    for line in handle:
        parts = line.rstrip("\n").split("\t")
        label, host, adv, path, status = parts[:5]
        error = parts[5] if len(parts) > 5 else ""
        if status != "ok":
            failures.append((label, host, adv, "query failed: " + (error or "unknown")))
            continue
        try:
            data = load_node(path)
        except Exception as exc:  # noqa: BLE001 - report and keep checking other nodes
            failures.append((label, host, adv, f"parse failed: {exc}"))
            continue
        nodes.append({"label": label, "host": host, "adv": adv, "data": data})

print("prodalltoken: production L0 all-token audit")
print(f"nodes: {len(nodes)} ok, {len(failures)} failed")
if token_filter:
    print(f"token filter: {token_filter}")
print("")

for failure in failures:
    print(f"FAIL {failure[0]} ({failure[1]} / {failure[3]}): {failure[3]}")
    print(f"     host={failure[1]} adv={failure[2]}")

if not nodes:
    print("FAIL: no node could be read", file=sys.stderr)
    sys.exit(1)

for node in nodes:
    data = node["data"]
    tokens = sorted(set(data["tokens"]) | set(data["outputs"]) | data["unknown_tokens"])
    print(f"  {node['label']:<5} host={node['host']:<16} chainlength={data['chainlength']} "
          f"tokens={len(tokens)} unspent_outputs={sum(data['output_count'].values())}")
print("")

# Union of token ids across nodes (plus any token in one node's metadata).
all_tokens = set()
for node in nodes:
    data = node["data"]
    all_tokens |= set(data["tokens"])
    all_tokens |= set(data["outputs"])
    all_tokens |= data["unknown_tokens"]
if token_filter:
    all_tokens &= {token_filter}

if not all_tokens:
    print("FAIL: no tokens found" if token_filter else "FAIL: no tokens found on any node")
    sys.exit(1)

base = nodes[0]
base_data = base["data"]
first = True
for tokenid in sorted(all_tokens):
    meta = base_data["tokens"].get(tokenid)
    decimals = meta["decimals"] if meta else 0
    name = meta["name"] if meta else "(unknown)"
    flags = meta["flags"] if meta else "(unknown)"
    balances = base_data["outputs"].get(tokenid, {})
    total = sum(balances.values())
    count = base_data["output_count"].get(tokenid, 0)
    if first:
        print(f"{'token':<24} {'name':<18} {'dec':>4} {'addresses':>10} "
              f"{'outputs':>10} {'total_raw':>24} {'total':>24}  flags")
        first = False
    print(f"{tokenid:<24} {name:<18} {decimals:>4} {len(balances):>10} "
          f"{count:>10} {total:>24} {fmt_amount(total, decimals):>24}  {flags}")
    for node in nodes:
        data = node["data"]
        unknown = "" if tokenid not in data["unknown_tokens"] else " (token missing from tokens table)"
        if unknown:
            print(f"  WARN {node['label']}: token {tokenid} has unspent outputs but no tokens row{unknown}")
print("")

# Cross-node agreement.
diverged = False
for node in nodes:
    data = node["data"]
    if data["unknown_tokens"]:
        for tokenid in sorted(data["unknown_tokens"]):
            print(f"FAIL {node['label']}: unspent outputs for unknown token {tokenid}")
            diverged = True
    for tokenid in sorted(all_tokens):
        meta = data["tokens"].get(tokenid)
        base_meta = base_data["tokens"].get(tokenid)
        base_decimals = base_meta["decimals"] if base_meta else 0
        node_decimals = meta["decimals"] if meta else 0
        node_name = meta["name"] if meta else ""
        base_name = base_meta["name"] if base_meta else ""
        node_flags = meta["flags"] if meta else ""
        base_flags = base_meta["flags"] if base_meta else ""
        if (node_name, node_decimals, node_flags) != (base_name, base_decimals, base_flags):
            print(f"FAIL token metadata differs: {node['label']} vs {base['label']} token={tokenid}")
            diverged = True
        balances = data["outputs"].get(tokenid, {})
        base_balances = base_data["outputs"].get(tokenid, {})
        total = sum(balances.values())
        base_total = sum(base_balances.values())
        count = data["output_count"].get(tokenid, 0)
        base_count = base_data["output_count"].get(tokenid, 0)
        if total != base_total or count != base_count:
            print(f"FAIL token totals differ: {node['label']} vs {base['label']} token={tokenid} "
                  f"total={total}/{base_total} outputs={count}/{base_count}")
            diverged = True
        elif address_digest(balances) != address_digest(base_balances):
            print(f"FAIL per-address balances differ: {node['label']} vs {base['label']} token={tokenid}")
            diverged = True

if show_addresses:
    print("")
    for tokenid in sorted(all_tokens):
        meta = base_data["tokens"].get(tokenid)
        decimals = meta["decimals"] if meta else 0
        balances = base_data["outputs"].get(tokenid, {})
        print(f"=== {tokenid} ({len(balances)} addresses, base node {base['label']}) ===")
        print(f"{'address':<64} {'amount_raw':>24} {'amount':>24}")
        for address in sorted(balances, key=lambda a: (-balances[a], a)):
            raw = balances[address]
            print(f"{address:<64} {raw:>24} {fmt_amount(raw, decimals):>24}")
        total = sum(balances.values())
        print(f"{'TOTAL':<64} {total:>24} {fmt_amount(total, decimals):>24}")
        print("")

if failures or diverged:
    if failures and not diverged:
        print("FAIL: some nodes could not be read")
    elif failures and diverged:
        print("FAIL: nodes could not be read and nodes diverge")
    else:
        print("FAIL: L0 nodes disagree on token state")
    sys.exit(1)
print(f"OK: all {len(nodes)} L0 node(s) agree on tokens and unspent balances")
PY
