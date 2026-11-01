#!/usr/bin/env bash
# add-validator.sh — user-facing onboarding for a new L0 or L1 validator.
#
# The flow has four stages:
#
#   1. keygen    generate the validator identity (POS_VALIDATOR_KEY, pubkey,
#                address) into a private env file;
#   2. node      start/configure YOUR OWN node with that key and let it sync
#                (done with the existing prod*.sh / validators scripts — see
#                the keygen "next steps" output; this script does not deploy);
#   3. fund      send the minimum stake (default 33,000 BIG) to the validator
#                address: a plain L0 transfer for L0, or an L0->L1 vault peg-in
#                for SOCIAL / ordermatch / prediction;
#   4. register  stakeDeposit + activateValidator through the validator node's
#                own API (the STAKE tx must be signed by that node's key),
#                then wait until the validator appears active on chain.
#
# `status` is read-only and can be run against any public node.
#
# Usage:
#   add-validator.sh keygen   --chain <l0|l1|social|order|prediction>
#                              [--name NAME] [--out DIR] [--tool-image IMAGE]
#   add-validator.sh fund     --chain <...> --validator FILE --wallet FILE
#                              [--amount-big N | --amount-sat N] [--wait SECS]
#                              [--url TARGET_API] [--l0-url URL] [--dry-run]
#   add-validator.sh register --chain <...> --url NODE_API
#                              [--validator FILE | --pubkey HEX]
#                              [--api-key KEY | --api-key-file FILE]
#                              [--stake-sat N] [--epoch N] [--wait SECS]
#                              [--dry-run]
#   add-validator.sh status   --chain <...> [--url API] [--pubkey HEX | --validator FILE]
#   add-validator.sh guide    [--chain <...>]
#
#   l1 is an alias for the live SOCIAL L1 chain. Use `social`, `order`
#   (ordermatch) or `prediction` explicitly for those chains.
#
# The key file is a KEY=VALUE env file (mode 600):
#   CHAIN, NAME, POS_VALIDATOR_KEY, VALIDATOR_PUBKEY, PUBKEY_HASH, ADDRESS
# Keep POS_VALIDATOR_KEY secret. The pubkey/address are public.
#
# Env overrides:
#   VALIDATOR_DIR       default ~/.bigtangle/validators
#   TOOL_IMAGE          layer0-server image providing ValidatorKeyTool
#                       (default: newest numeric local layer0-server tag)
#   IMAGE_TAG           used to pull the tool image when TOOL_IMAGE is unset
#   API_KEY             X-Api-Key for stake/activate (or use --api-key-file)
#   L0_URL              L0 API for funding (default https://eu1.bigtangle.org)
#   STAKE_SAT           minimum stake (default 32000000000 sat = 32,000 BIG)
#   FUND_SAT            amount to fund (default 33000000000 sat = 33,000 BIG)
#   WAIT_SECS           catch-up/activation budget in seconds (default 600)
#   CURL_INSECURE=1     pass -k to curl (self-signed node API)
#
# Prerequisites: bash, docker, curl, python3. `fund` also needs the
# layer0-server exec jar and jq (prod-social-fund.sh builds/uses them).
set -euo pipefail

PROD_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${PROD_DIR}/../.." && pwd)"
FUND_HELPER="${PROD_DIR}/prod-social-fund.sh"

VALIDATOR_DIR="${VALIDATOR_DIR:-${HOME}/.bigtangle/validators}"
TOOL_IMAGE="${TOOL_IMAGE:-}"
IMAGE_TAG="${IMAGE_TAG:-}"
API_KEY="${API_KEY:-${SERVER_APIKEY:-}}"
API_KEY_FILE="${API_KEY_FILE:-}"
L0_URL="${L0_URL:-https://eu1.bigtangle.org}"
STAKE_SAT="${STAKE_SAT:-32000000000}"
FUND_SAT="${FUND_SAT:-33000000000}"
WAIT_SECS="${WAIT_SECS:-600}"
CURL_INSECURE="${CURL_INSECURE:-0}"

CHAIN=""
CHAIN_KIND=""
CHAIN_ID=""
NODE_URL_DEFAULT=""
PUBLIC_URL=""
L1_CHAIN_ID=""

HTTP_CODE=""
HTTP_BODY=""

export PATH="${PATH}"

log()  { echo "[add-validator] $*"; }
warn() { echo "[add-validator] WARN: $*" >&2; }
die()  { echo "[add-validator] FAIL: $*" >&2; exit 1; }

usage() { awk 'NR>=2 && /^set -euo pipefail/{exit} NR>=2' "$0" | sed 's/^# \{0,1\}//'; }

require_tools() {
    local t
    for t in docker curl python3; do
        command -v "$t" >/dev/null 2>&1 || die "required tool not found: $t"
    done
    docker info >/dev/null 2>&1 || die "docker daemon is not reachable"
}

require_http_tools() {
    command -v curl >/dev/null 2>&1 || die "required tool not found: curl"
    command -v python3 >/dev/null 2>&1 || die "required tool not found: python3"
}

resolve_chain() { # $1=chain name
    case "${1,,}" in
        l0|layer0)
            CHAIN="L0"; CHAIN_KIND="l0"; CHAIN_ID="L0"
            NODE_URL_DEFAULT="http://127.0.0.1:8082"
            PUBLIC_URL="https://eu1.bigtangle.org"
            L1_CHAIN_ID=""
            ;;
        l1|l1-social|social)
            CHAIN="SOCIAL"; CHAIN_KIND="l1"; CHAIN_ID="SOCIAL"
            NODE_URL_DEFAULT="http://127.0.0.1:8091"
            PUBLIC_URL="https://socialeu1.bigtangle.org"
            L1_CHAIN_ID="SOCIAL"
            ;;
        order|ordermatch|l1-order)
            CHAIN="ordermatch"; CHAIN_KIND="l1"; CHAIN_ID="ordermatch"
            NODE_URL_DEFAULT="http://127.0.0.1:8086"
            PUBLIC_URL="https://ordereu1.bigtangle.org"
            L1_CHAIN_ID="ordermatch"
            ;;
        prediction|predict|l1-prediction)
            CHAIN="prediction"; CHAIN_KIND="l1"; CHAIN_ID="prediction"
            NODE_URL_DEFAULT="http://127.0.0.1:8089"
            PUBLIC_URL="https://predicteu1.bigtangle.org"
            L1_CHAIN_ID="prediction"
            ;;
        *)
            die "unknown chain '$1' (want l0 | l1 | social | order | prediction)"
            ;;
    esac
}

trim_url() { printf '%s' "${1%/}"; }

curl_opts() {
    local -a o=(-sS -m 30)
    [ "$CURL_INSECURE" = 1 ] && o+=(-k)
    printf '%s\n' "${o[@]}"
}

http_post() { # $1=base-url $2=command $3=body [$4=api-key]
    local url cmd body key raw
    url="$(trim_url "$1")"; cmd="$2"; body="$3"; key="${4:-}"
    local -a hdr=(-H 'Content-Type: application/json') opts=()
    [ -n "$key" ] && hdr+=(-H "X-Api-Key: ${key}")
    while IFS= read -r x; do opts+=("$x"); done < <(curl_opts)
    raw="$(curl "${opts[@]}" -w $'\n%{http_code}' -X POST "${url}/${cmd}" \
        "${hdr[@]}" -d "$body" 2>/dev/null || true)"
    HTTP_CODE="${raw##*$'\n'}"
    HTTP_BODY="${raw%$'\n'*}"
    [[ "$HTTP_CODE" =~ ^[0-9]+$ ]] || HTTP_CODE=0
}

json_error() { # stdin=response body; prints "code|message" or "0|"
    python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print("0|")
    sys.exit(0)
if not isinstance(d, dict):
    print("0|")
    sys.exit(0)
code = d.get("errorcode") or 0
msg = str(d.get("message") or "").replace("\n", " ")
print(f"{code}|{msg}")
'
}

api_ok() { # $1=command (for error text); reads $HTTP_CODE/$HTTP_BODY
    local cmd="$1" err code msg
    if [ "$HTTP_CODE" = 200 ]; then
        err="$(printf '%s' "$HTTP_BODY" | json_error)"
        code="${err%%|*}"; msg="${err#*|}"
        [ "${code:-0}" = 0 ] && return 0
        die "${cmd} rejected by node (errorcode=${code}${msg:+: ${msg}})"
    fi
    err="$(printf '%s' "$HTTP_BODY" | json_error)"
    code="${err%%|*}"; msg="${err#*|}"
    if [ "$HTTP_CODE" = 403 ]; then
        die "${cmd} got HTTP 403 — check X-Api-Key, and make sure the node's configured validator key matches the requested pubkey"
    elif [ "$HTTP_CODE" = 404 ]; then
        die "${cmd} got HTTP 404 — the validator has no confirmed BIG UTXO >= the stake amount (fund it first)"
    fi
    die "${cmd} failed (http=${HTTP_CODE}${code:+ errorcode=${code}}${msg:+: ${msg}})"
}

api_has_error() { # reads $HTTP_BODY
    local err
    err="$(printf '%s' "$HTTP_BODY" | json_error)"
    [ "${err%%|*}" != 0 ]
}

api_text_json() { # reads $HTTP_BODY; unwraps {text:"...json..."} to inner JSON
    python3 -c '
import sys, json
d = json.load(sys.stdin)
t = d.get("text") if isinstance(d, dict) else None
if isinstance(t, str):
    d = json.loads(t)
print(json.dumps(d))
'
}

validators_json() { # $1=base-url; prints unwrapped validators JSON
    http_post "$1" getValidators '{}'
    [ "$HTTP_CODE" = 200 ] || return 1
    printf '%s' "$HTTP_BODY" | api_text_json
}

validator_state() { # $1=base-url $2=pubkey-hex → active|exiting|gone|unknown
    local body
    if ! body="$(validators_json "$1" 2>/dev/null)"; then
        printf 'unknown'
        return 0
    fi
    printf '%s' "$body" | PUBKEY="$2" python3 -c '
import sys, json, base64, os
want = os.environ["PUBKEY"].lower()
try:
    d = json.load(sys.stdin)
except Exception:
    print("unknown"); sys.exit(0)
vs = d.get("validators") if isinstance(d, dict) else d
for s in vs or []:
    pk = (s or {}).get("pubkey") or ""
    try:
        h = base64.b64decode(pk).hex()
    except Exception:
        h = str(pk).lower()
    if h == want:
        print("exiting" if (s or {}).get("exiting") else "active")
        sys.exit(0)
print("gone")
'
}

validators_report() { # $1=base-url [$2=pubkey-hex]; prints rows, returns 1 if pubkey not active
    local body pub="${2:-}"
    if ! body="$(validators_json "$1" 2>/dev/null)"; then
        die "getValidators failed on $1"
    fi
    printf '%s' "$body" | PUBKEY="$pub" python3 -c '
import sys, json, base64, os
want = (os.environ.get("PUBKEY") or "").lower()
d = json.load(sys.stdin)
vs = d.get("validators") if isinstance(d, dict) else d
vs = vs or []
print(f"validators: {len(vs)}")
found_active = False
for s in vs:
    pk = (s or {}).get("pubkey") or ""
    try:
        h = base64.b64decode(pk).hex()
    except Exception:
        h = str(pk)
    amount = int((s or {}).get("amount") or 0)
    big = amount / 1_000_000
    ex = bool((s or {}).get("exiting"))
    act = (s or {}).get("activatedEpoch")
    print(f"  {h[:24]}…  {big:,.6f} BIG  activated={act}  exiting={str(ex).lower()}")
    if want and h.lower() == want and not ex:
        found_active = True
if want and not found_active:
    sys.exit(1)
'
}

balance_sat() { # $1=base-url $2=pubkey-hash-hex
    http_post "$1" getBalances "[\"$2\"]"
    [ "$HTTP_CODE" = 200 ] || { printf '0'; return 0; }
    printf '%s' "$HTTP_BODY" | python3 -c '
import sys, json, base64
try:
    d = json.load(sys.stdin)
except Exception:
    print(0); sys.exit(0)
total = 0
for u in d.get("outputs") or []:
    if (u or {}).get("spent") or not (u or {}).get("confirmed", True):
        continue
    v = (u or {}).get("value") or {}
    try:
        token = base64.b64decode(v.get("tokenid") or "")
    except Exception:
        token = b""
    if token == b"\xbc":
        total += int(v.get("value") or 0)
print(total)
'
}

pubkey_hash_hex() { # $1=pubkey-hex
    printf '%s' "$1" | python3 -c '
import sys, hashlib, binascii
try:
    raw = bytes.fromhex(sys.stdin.read().strip())
except Exception:
    sys.exit(2)
print(hashlib.new("ripemd160", hashlib.sha256(raw).digest()).hexdigest())
'
}

node_chain() { # $1=base-url; prints "cl finalized epoch"
    http_post "$1" getChainNumber '{}'
    [ "$HTTP_CODE" = 200 ] || return 1
    printf '%s' "$HTTP_BODY" | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print("? ? ?"); sys.exit(0)
r = d.get("txReward") or {}
if isinstance(r, str):
    try: r = json.loads(r)
    except Exception: r = {}
cl = (r or {}).get("chainLength")
fin = d.get("finalizedChainLength")
ep = d.get("finalizedEpoch")
cl_s = "?" if cl is None else str(cl)
fin_s = "-" if fin is None else str(fin)
ep_s = "-" if ep is None else str(ep)
print(cl_s + " " + fin_s + " " + ep_s)
'
}

get_node_validator_key() { # $1=base-url; prints "configured pubkey"; returns 2 if unsupported
    http_post "$1" getValidatorKey '{}'
    [ "$HTTP_CODE" = 200 ] || return 2
    if api_has_error; then return 2; fi
    printf '%s' "$HTTP_BODY" | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print("unknown "); sys.exit(2)
t = d.get("text") if isinstance(d, dict) else None
if isinstance(t, str):
    d = json.loads(t)
configured = "true" if d.get("configured") else "false"
pubkey = d.get("pubkey") or ""
print(configured + " " + pubkey)
'
}

field_of() { # $1=file $2=key
    sed -n "s/^$2=//p" "$1" | head -1 | sed 's/^"//; s/"$//'
}

load_validator() { # $1=file → VALIDATOR_PUBKEY/PUBKEY_HASH/ADDRESS/FILE_CHAIN
    [ -f "$1" ] || die "validator env file not found: $1"
    VALIDATOR_PUBKEY="$(field_of "$1" VALIDATOR_PUBKEY)"
    PUBKEY_HASH="$(field_of "$1" PUBKEY_HASH)"
    ADDRESS="$(field_of "$1" ADDRESS)"
    FILE_CHAIN="$(field_of "$1" CHAIN)"
    [ -n "$VALIDATOR_PUBKEY" ] || die "$1 has no VALIDATOR_PUBKEY"
    if [ -z "$PUBKEY_HASH" ]; then
        PUBKEY_HASH="$(pubkey_hash_hex "$VALIDATOR_PUBKEY")" || die "cannot derive PUBKEY_HASH"
    fi
    if [ -n "$FILE_CHAIN" ] && [ "${FILE_CHAIN^^}" != "${CHAIN^^}" ]; then
        die "$1 is for chain ${FILE_CHAIN}, not ${CHAIN}"
    fi
}

resolve_api_key() { # $1=explicit --api-key, $2=--api-key-file
    local explicit="${1:-}" file="${2:-${API_KEY_FILE:-}}"
    if [ -n "$explicit" ]; then API_KEY="$explicit"; return 0; fi
    if [ -n "$file" ]; then
        [ -f "$file" ] || die "API key file not found: $file"
        API_KEY="$(sed -n 's/^API_KEY=//p; s/^SERVER_APIKEY=//p' "$file" | head -1)"
        [ -n "$API_KEY" ] || API_KEY="$(tr -d '[:space:]' < "$file")"
    fi
}

wait_for_balance() { # $1=url $2=hash $3=min-sat $4=timeout
    local url="$1" hash="$2" min="$3" budget="$4" waited=0 bal
    while :; do
        bal="$(balance_sat "$url" "$hash")"
        if [ "${bal:-0}" -ge "$min" ] 2>/dev/null; then
            printf '%s' "$bal"
            return 0
        fi
        if [ "$waited" -ge "$budget" ]; then
            warn "last observed balance=${bal:-0} sat < ${min} sat"
            return 1
        fi
        if [ $((waited % 30)) -eq 0 ]; then
            log "  waiting for target-chain balance: ${bal:-0} / ${min} sat (${waited}s)"
        fi
        sleep 5; waited=$((waited + 5))
    done
}

resolve_tool_image() {
    local tag=""
    if [ -n "$TOOL_IMAGE" ]; then
        docker image inspect "$TOOL_IMAGE" >/dev/null 2>&1 || die "TOOL_IMAGE not available locally: $TOOL_IMAGE"
        printf '%s' "$TOOL_IMAGE"
        return 0
    fi
    tag="$(docker images --filter=reference='ghcr.io/bigt-ai-platform/layer0-server:*' \
        --format '{{.Tag}}' 2>/dev/null | grep -E '^[0-9]+(\.[0-9]+)*$' | sort -V | tail -1 || true)"
    if [ -z "$tag" ] && [ -n "$IMAGE_TAG" ]; then
        if ! docker image inspect "ghcr.io/bigt-ai-platform/layer0-server:${IMAGE_TAG}" >/dev/null 2>&1; then
            log "pulling layer0-server:${IMAGE_TAG} for ValidatorKeyTool"
            docker pull "ghcr.io/bigt-ai-platform/layer0-server:${IMAGE_TAG}" >/dev/null \
                || die "cannot pull layer0-server:${IMAGE_TAG}"
        fi
        tag="$IMAGE_TAG"
    fi
    [ -n "$tag" ] || die "no local layer0-server image with a numeric tag; set TOOL_IMAGE or IMAGE_TAG"
    printf 'ghcr.io/bigt-ai-platform/layer0-server:%s' "$tag"
}

cmd_keygen() {
    local name="" out="$VALIDATOR_DIR" tool="" force=0
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --chain) [ "$#" -ge 2 ] || die "--chain needs a value"; resolve_chain "$2"; shift 2 ;;
            --chain=*) resolve_chain "${1#*=}"; shift ;;
            --name) [ "$#" -ge 2 ] || die "--name needs a value"; name="$2"; shift 2 ;;
            --name=*) name="${1#*=}"; shift ;;
            --out) [ "$#" -ge 2 ] || die "--out needs a value"; out="$2"; shift 2 ;;
            --out=*) out="${1#*=}"; shift ;;
            --tool-image) [ "$#" -ge 2 ] || die "--tool-image needs a value"; TOOL_IMAGE="$2"; shift 2 ;;
            --tool-image=*) TOOL_IMAGE="${1#*=}"; shift ;;
            --force) force=1; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown keygen option '$1'" ;;
        esac
    done
    [ -n "$CHAIN" ] || die "keygen requires --chain <l0|l1|social|order|prediction>"
    require_tools
    [ -n "$name" ] || name="${CHAIN,,}-$(date -u +%Y%m%d-%H%M%S)"
    [[ "$name" =~ ^[A-Za-z0-9_.-]+$ ]] || die "invalid --name '$name' (use letters, digits, _ . -)"
    local dir="${out%/}/${name}" file="${out%/}/${name}/validator.env"
    if [ -e "$file" ] && [ "$force" != 1 ]; then
        die "$file already exists (use --force to overwrite; this destroys the identity)"
    fi
    tool="$(resolve_tool_image)"
    log "generating validator key with ${tool}"
    local output key pub hash addr
    output="$(docker run --rm --network none --hostname localhost --entrypoint java "$tool" \
        -Dloader.main=net.bigtangle.tools.ValidatorKeyTool \
        -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher generate 2>/dev/null)" \
        || die "ValidatorKeyTool failed"
    key="$(printf '%s\n' "$output" | grep '^POS_VALIDATOR_KEY=' | cut -d= -f2- || true)"
    pub="$(printf '%s\n' "$output" | grep '^VALIDATOR_PUBKEY=' | cut -d= -f2- || true)"
    hash="$(printf '%s\n' "$output" | grep '^PUBKEY_HASH=' | cut -d= -f2- || true)"
    addr="$(printf '%s\n' "$output" | grep '^ADDRESS=' | cut -d= -f2- || true)"
    unset output
    [ -n "$key" ] && [ -n "$pub" ] && [ -n "$hash" ] && [ -n "$addr" ] \
        || die "ValidatorKeyTool did not return a complete identity"
    mkdir -p "$dir"
    chmod 700 "$dir"
    (umask 077; cat > "$file" <<EOF
# Validator credentials generated by add-validator.sh — KEEP SECRET (mode 600).
CHAIN=${CHAIN}
CHAIN_KIND=${CHAIN_KIND}
CHAIN_ID=${CHAIN_ID}
NAME=${name}
CREATED_UTC=$(date -u +%Y-%m-%dT%H:%M:%SZ)
POS_VALIDATOR_KEY=${key}
VALIDATOR_PUBKEY=${pub}
PUBKEY_HASH=${hash}
ADDRESS=${addr}
EOF
    )
    chmod 600 "$file"
    log "wrote ${file} (mode 600)"
    log "chain=${CHAIN} address=${addr}"
    log "pubkey=${pub:0:32}… (${#pub} hex chars)"
    cat <<EOF

Next steps:
  1. Start YOUR OWN ${CHAIN} node with this validator key and let it sync.
     Do not send the private key to a public API. For local/test nodes see
     helper/prod/validators/; for the production topology use the matching
     helper/prod/prod*.sh script with POS_VALIDATOR_KEY/POS_VALIDATOR_KEYFILE.
  2. Fund the validator address ${addr}:
       $0 fund --chain ${CHAIN,,} --validator ${file} --wallet <wallet.json>
     (L0 sends a plain L0 transfer; L1 does an L0->${L1_CHAIN_ID:-L1} vault peg-in.)
  3. Register it through that node's own loopback API:
       $0 register --chain ${CHAIN,,} --validator ${file} \\
         --url http://127.0.0.1:<node-port> --api-key-file <file>
  4. Verify:
       $0 status --chain ${CHAIN,,} --validator ${file}
EOF
}

cmd_fund() {
    local vfile="" wallet="" amount_sat="$FUND_SAT" wait_secs="$WAIT_SECS" target_url="" l0_url="$L0_URL" dry=0
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --chain) [ "$#" -ge 2 ] || die "--chain needs a value"; resolve_chain "$2"; shift 2 ;;
            --chain=*) resolve_chain "${1#*=}"; shift ;;
            --validator) [ "$#" -ge 2 ] || die "--validator needs a value"; vfile="$2"; shift 2 ;;
            --validator=*) vfile="${1#*=}"; shift ;;
            --wallet) [ "$#" -ge 2 ] || die "--wallet needs a value"; wallet="$2"; shift 2 ;;
            --wallet=*) wallet="${1#*=}"; shift ;;
            --amount-sat) [ "$#" -ge 2 ] || die "--amount-sat needs a value"; amount_sat="$2"; shift 2 ;;
            --amount-sat=*) amount_sat="${1#*=}"; shift ;;
            --amount-big)
                [ "$#" -ge 2 ] || die "--amount-big needs a value"
                amount_sat="$(python3 -c 'import sys; print(int(float(sys.argv[1])*1_000_000))' "$2" 2>/dev/null)" \
                    || die "--amount-big must be numeric"
                shift 2 ;;
            --amount-big=*)
                amount_sat="$(python3 -c 'import sys; print(int(float(sys.argv[1])*1_000_000))' "${1#*=}" 2>/dev/null)" \
                    || die "--amount-big must be numeric"
                shift ;;
            --wait) [ "$#" -ge 2 ] || die "--wait needs seconds"; wait_secs="$2"; shift 2 ;;
            --wait=*) wait_secs="${1#*=}"; shift ;;
            --url) [ "$#" -ge 2 ] || die "--url needs a value"; target_url="$2"; shift 2 ;;
            --url=*) target_url="${1#*=}"; shift ;;
            --l0-url) [ "$#" -ge 2 ] || die "--l0-url needs a value"; l0_url="$2"; shift 2 ;;
            --l0-url=*) l0_url="${1#*=}"; shift ;;
            --dry-run) dry=1; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown fund option '$1'" ;;
        esac
    done
    [ -n "$CHAIN" ] || die "fund requires --chain <l0|l1|social|order|prediction>"
    [ -n "$vfile" ] || die "fund requires --validator FILE (from keygen)"
    [ -n "$wallet" ] || die "fund requires --wallet FILE (exported PQ wallet JSON)"
    [[ "$amount_sat" =~ ^[0-9]+$ ]] && [ "$amount_sat" -gt 0 ] || die "--amount must be a positive integer"
    [[ "$wait_secs" =~ ^[0-9]+$ ]] || die "--wait must be a non-negative integer"
    require_http_tools
    load_validator "$vfile"
    [ -n "$ADDRESS" ] || die "$vfile has no ADDRESS"
    [ -f "$wallet" ] || die "wallet not found: $wallet"
    [ -x "$FUND_HELPER" ] || die "funding helper not executable: $FUND_HELPER"
    command -v jq >/dev/null 2>&1 || die "fund requires jq"
    target_url="${target_url:-$PUBLIC_URL}"
    local amount_big
    amount_big="$(python3 -c "print((int('$amount_sat') + 999_999)//1_000_000)")"

    if [ "$CHAIN_KIND" = l0 ]; then
        log "L0 transfer: ${amount_sat} sat ($(python3 -c "print(int('$amount_sat')/1_000_000)")) BIG -> ${ADDRESS}"
        if [ "$dry" = 1 ]; then
            log "DRY RUN: WALLET=${wallet} L0_URL=${l0_url} $FUND_HELPER give ${ADDRESS} ${amount_sat}"
            return 0
        fi
        WALLET="$wallet" L0_URL="$l0_url" "$FUND_HELPER" give "$ADDRESS" "$amount_sat"
    else
        log "L1 peg-in: ${amount_big} BIG from L0 -> ${CHAIN_ID}, beneficiary pubkey ${VALIDATOR_PUBKEY:0:24}…"
        if [ "$dry" = 1 ]; then
            log "DRY RUN: WALLET=${wallet} L0_URL=${l0_url} CHAIN_ID=${L1_CHAIN_ID} BENEFICIARY_PUBKEY=<validator pubkey> AMOUNT_BIG=${amount_big} $FUND_HELPER check"
            log "DRY RUN: ... split ; ... pegin"
            return 0
        fi
        export WALLET="$wallet" L0_URL="$l0_url"
        export CHAIN_ID="$L1_CHAIN_ID" BENEFICIARY_PUBKEY="$VALIDATOR_PUBKEY" AMOUNT_BIG="$amount_big"
        "$FUND_HELPER" check
        "$FUND_HELPER" split
        "$FUND_HELPER" pegin
    fi

    if [ "$wait_secs" -gt 0 ]; then
        log "waiting for the target chain to show the funded balance on ${target_url}"
        local bal
        if bal="$(wait_for_balance "$target_url" "$PUBKEY_HASH" "$amount_sat" "$wait_secs")"; then
            log "funded: balance=${bal} sat ($(python3 -c "print(int('$bal')/1_000_000)")) BIG)"
        else
            die "funding transaction submitted, but ${ADDRESS} did not reach ${amount_sat} sat on ${target_url} within ${wait_secs}s — check bridge/pegin progress, then run '$0 register ...'"
        fi
    fi
}

cmd_register() {
    local url="" vfile="" pubkey="" stake="$STAKE_SAT" epoch=0 wait_secs="$WAIT_SECS" dry=0
    local explicit_key="" keyfile="" bal count state configured node_pub
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --chain) [ "$#" -ge 2 ] || die "--chain needs a value"; resolve_chain "$2"; shift 2 ;;
            --chain=*) resolve_chain "${1#*=}"; shift ;;
            --url) [ "$#" -ge 2 ] || die "--url needs a value"; url="$2"; shift 2 ;;
            --url=*) url="${1#*=}"; shift ;;
            --validator) [ "$#" -ge 2 ] || die "--validator needs a value"; vfile="$2"; shift 2 ;;
            --validator=*) vfile="${1#*=}"; shift ;;
            --pubkey) [ "$#" -ge 2 ] || die "--pubkey needs a value"; pubkey="$2"; shift 2 ;;
            --pubkey=*) pubkey="${1#*=}"; shift ;;
            --api-key) [ "$#" -ge 2 ] || die "--api-key needs a value"; explicit_key="$2"; shift 2 ;;
            --api-key=*) explicit_key="${1#*=}"; shift ;;
            --api-key-file) [ "$#" -ge 2 ] || die "--api-key-file needs a value"; keyfile="$2"; shift 2 ;;
            --api-key-file=*) keyfile="${1#*=}"; shift ;;
            --stake-sat) [ "$#" -ge 2 ] || die "--stake-sat needs a value"; stake="$2"; shift 2 ;;
            --stake-sat=*) stake="${1#*=}"; shift ;;
            --epoch) [ "$#" -ge 2 ] || die "--epoch needs a value"; epoch="$2"; shift 2 ;;
            --epoch=*) epoch="${1#*=}"; shift ;;
            --wait) [ "$#" -ge 2 ] || die "--wait needs seconds"; wait_secs="$2"; shift 2 ;;
            --wait=*) wait_secs="${1#*=}"; shift ;;
            --dry-run) dry=1; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown register option '$1'" ;;
        esac
    done
    [ -n "$CHAIN" ] || die "register requires --chain <l0|l1|social|order|prediction>"
    [ -n "$vfile" ] || [ -n "$pubkey" ] || die "register requires --validator FILE (or --pubkey HEX)"
    [[ "$stake" =~ ^[0-9]+$ ]] || die "--stake-sat must be an integer"
    [ "$stake" -ge "$STAKE_SAT" ] || die "--stake-sat ${stake} is below the minimum ${STAKE_SAT}"
    [[ "$wait_secs" =~ ^[0-9]+$ ]] || die "--wait must be a non-negative integer"
    require_http_tools
    if [ -n "$vfile" ]; then
        load_validator "$vfile"
        pubkey="$VALIDATOR_PUBKEY"
    else
        PUBKEY_HASH="$(pubkey_hash_hex "$pubkey")" || die "invalid --pubkey hex"
        ADDRESS=""
    fi
    [ -n "$pubkey" ] || die "empty validator pubkey"
    url="${url:-$NODE_URL_DEFAULT}"
    url="$(trim_url "$url")"
    resolve_api_key "$explicit_key" "$keyfile"

    log "checking ${CHAIN} node ${url}"
    local chain_state
    chain_state="$(node_chain "$url")" || die "node API unreachable: ${url}/getChainNumber"
    log "node chain: cl=${chain_state%% *} finalized=$(echo "$chain_state" | awk '{print $2}') epoch=$(echo "$chain_state" | awk '{print $3}')"

    state="$(validator_state "$url" "$pubkey")"
    if [ "$state" = exiting ]; then
        die "validator ${pubkey:0:24}… is already registered and EXITING; wait for the withdrawable epoch before re-registering"
    elif [ "$state" = active ]; then
        log "validator ${pubkey:0:24}… is already ACTIVE — nothing to do"
        validators_report "$url" "$pubkey"
        return 0
    fi
    validators_report "$url" >/dev/null || true

    if [ "$CHAIN_KIND" = l0 ]; then
        if configured="$(get_node_validator_key "$url" 2>/dev/null)"; then
            node_pub="${configured#* }"
            [ "${configured%% *}" = true ] || die "node ${url} has no configured validator key — start it with POS_VALIDATOR_KEY/POS_VALIDATOR_KEYFILE first"
            [ "$node_pub" = "$pubkey" ] || die "node ${url} is configured for a DIFFERENT validator key (${node_pub:0:24}…) — the STAKE tx must be signed by the validator's own key"
            log "node validator key matches the requested pubkey"
        else
            die "cannot read getValidatorKey from ${url} — is this an L0 node API?"
        fi
    else
        if configured="$(get_node_validator_key "$url" 2>/dev/null)"; then
            node_pub="${configured#* }"
            if [ "${configured%% *}" = true ] && [ -n "$node_pub" ] && [ "$node_pub" != "$pubkey" ]; then
                die "node ${url} is configured for a DIFFERENT validator key (${node_pub:0:24}…) — the STAKE tx must be signed by the validator's own key"
            fi
        else
            warn "getValidatorKey is not exposed by this L1 node; stakeDeposit will reject a key mismatch with HTTP 403"
        fi
    fi

    bal="$(balance_sat "$url" "$PUBKEY_HASH")"
    log "validator balance: ${bal} sat ($(python3 -c "print(int('${bal:-0}')/1_000_000)")) BIG); stake=${stake} sat ($(python3 -c "print(int('$stake')/1_000_000)")) BIG)"
    if [ "${bal:-0}" -lt "$stake" ] 2>/dev/null; then
        if [ "$dry" = 1 ]; then
            warn "dry run: balance is below the stake; register would fail until funded"
        else
            die "insufficient balance on ${url}: ${bal} sat < ${stake} sat. Fund ${ADDRESS:-${pubkey:0:24}…} first ($0 fund --chain ${CHAIN,,} --validator ${vfile:-FILE} --wallet <wallet.json>)"
        fi
    fi
    if [ -z "$API_KEY" ]; then
        if [ "$dry" = 1 ]; then
            warn "dry run: no API key; register would fail with HTTP 403"
        else
            die "no API key: set API_KEY, pass --api-key, or use --api-key-file"
        fi
    fi

    log "plan: stakeDeposit(${stake}) + activateValidator(epoch=${epoch}) on ${url} for ${pubkey:0:24}…"
    if [ "$dry" = 1 ]; then
        log "DRY RUN: no transaction submitted"
        return 0
    fi

    log "submitting stakeDeposit"
    http_post "$url" stakeDeposit "{\"pubkey\":\"${pubkey}\",\"amount\":\"${stake}\"}" "$API_KEY"
    api_ok stakeDeposit
    log "stakeDeposit accepted; waiting for it to confirm before activation"
    sleep 5

    local i
    for i in $(seq 1 40); do
        http_post "$url" activateValidator "{\"pubkey\":\"${pubkey}\",\"epoch\":${epoch}}" "$API_KEY"
        if [ "$HTTP_CODE" = 200 ] && ! api_has_error; then
            log "activateValidator accepted"
            break
        fi
        if [ "$HTTP_CODE" = 403 ]; then
            api_ok activateValidator
        fi
        [ "$i" -eq 40 ] && die "activateValidator did not succeed after retries (http=${HTTP_CODE})"
        sleep 3
    done

    log "waiting up to ${wait_secs}s for ${pubkey:0:24}… to become active"
    local waited=0
    while [ "$waited" -lt "$wait_secs" ]; do
        state="$(validator_state "$url" "$pubkey")"
        case "$state" in
            active)
                log "validator is ACTIVE"
                validators_report "$url" "$pubkey"
                return 0
                ;;
            exiting)
                die "validator is marked EXITING immediately after activation — check the node logs"
                ;;
        esac
        if [ $((waited % 30)) -eq 0 ]; then
            log "  state=${state} (${waited}s)"
        fi
        sleep 5; waited=$((waited + 5))
    done
    die "validator did not become active within ${wait_secs}s (last state=${state}) — check 'getValidators' and the node log"
}

cmd_status() {
    local url="" pubkey="" vfile=""
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --chain) [ "$#" -ge 2 ] || die "--chain needs a value"; resolve_chain "$2"; shift 2 ;;
            --chain=*) resolve_chain "${1#*=}"; shift ;;
            --url) [ "$#" -ge 2 ] || die "--url needs a value"; url="$2"; shift 2 ;;
            --url=*) url="${1#*=}"; shift ;;
            --pubkey) [ "$#" -ge 2 ] || die "--pubkey needs a value"; pubkey="$2"; shift 2 ;;
            --pubkey=*) pubkey="${1#*=}"; shift ;;
            --validator) [ "$#" -ge 2 ] || die "--validator needs a value"; vfile="$2"; shift 2 ;;
            --validator=*) vfile="${1#*=}"; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown status option '$1'" ;;
        esac
    done
    [ -n "$CHAIN" ] || die "status requires --chain <l0|l1|social|order|prediction>"
    require_http_tools
    if [ -n "$vfile" ]; then
        load_validator "$vfile"
        pubkey="$VALIDATOR_PUBKEY"
    fi
    url="${url:-$PUBLIC_URL}"
    local chain_state
    chain_state="$(node_chain "$url")" || die "API unreachable: ${url}/getChainNumber"
    log "chain=${CHAIN} url=${url} cl=${chain_state%% *} finalized=$(echo "$chain_state" | awk '{print $2}') epoch=$(echo "$chain_state" | awk '{print $3}')"
    if [ -n "$pubkey" ]; then
        validators_report "$url" "$pubkey" || die "pubkey ${pubkey:0:24}… is not ACTIVE on ${CHAIN}"
    else
        validators_report "$url"
    fi
}

cmd_guide() {
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --chain) [ "$#" -ge 2 ] || die "--chain needs a value"; resolve_chain "$2"; shift 2 ;;
            --chain=*) resolve_chain "${1#*=}"; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown guide option '$1'" ;;
        esac
    done
    local c="${CHAIN:-l0}"; c="${c,,}"
    cat <<EOF
Validator onboarding (${CHAIN:-L0 or L1})
=========================================
1. Generate the identity (private key stays in the printed file):
     $0 keygen --chain ${c} --name <your-name>

2. Start YOUR OWN ${CHAIN:-L0/L1} node with that key and let it sync.
   The node must expose getChainNumber and hold POS_VALIDATOR_KEY.
   L0:       helper/prod/prod.sh / helper/prod/validators/
   SOCIAL:   helper/prod/prod-social.sh
   ORDER:    helper/prod/prod-order.sh
   PREDICTION: helper/prod/prod-prediction.sh

3. Fund the validator address:
     $0 fund --chain ${c} --validator <validator.env> --wallet <wallet.json>
   L0: plain L0 transfer. L1: L0->L1 vault peg-in to the validator pubkey.

4. Register through the validator's OWN node API:
     $0 register --chain ${c} --validator <validator.env> \\
       --url http://127.0.0.1:<node-port> --api-key-file <file>

5. Verify from any public node:
     $0 status --chain ${c} --validator <validator.env>

Minimum stake: ${STAKE_SAT} sat = 32,000 BIG. This script never sends the
private key over HTTP and never prints it.
EOF
}

main() {
    local cmd="${1:-help}"
    [ "$#" -gt 0 ] && shift
    case "$cmd" in
        keygen) cmd_keygen "$@" ;;
        fund) cmd_fund "$@" ;;
        register) cmd_register "$@" ;;
        status|verify) cmd_status "$@" ;;
        guide) cmd_guide "$@" ;;
        help|-h|--help) usage ;;
        *) usage; exit 1 ;;
    esac
}

main "$@"
