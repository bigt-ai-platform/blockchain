# Chain finality notifications (webhooks)

A notifier that sends a signed HTTP callback when a payment, trade order, P2P
order, or prediction-market action becomes **FINALIZED** on a bigt-ai chain.

It is built into `bigt-ai-servercore` and, in the production mesh, runs
**embedded in each L0/L1 chain server**. It is gated by `notify.enabled`
(default `false`) and serves `/notify/*` on the node's normal API port. It does
not run consensus, does not serve chain RPC, and does not sit on the validator's
request path. The standalone `notify-worker` module (and `helper/prod/notify.sh`) was removed
on 2026-11-30, so only the embedded mode below is supported; the historical
standalone sections are kept as a decision record.

Historical note: the removed module scanned only `net.bigtai.notify` and read
one chain DB.

- Chain placement: one notifier per chain database. Embedded mode runs it in
  the designated node(s) of that chain (`NOTIFY_NODES`, default node 0); the
  legacy standalone mode runs one worker per chain DB.
- Trigger: Casper **finalized** checkpoint only. `CONFIRMED` (revertible) is
  deliberately not supported.
- Delivery: at-least-once, retried with backoff, disabled after repeated
  failures. HMAC-SHA256 signatures are **opt-in** (`NOTIFY_REQUIRE_SIGNATURE=true`);
  the default is unsigned because the receiver verifies the payment itself
  against a node before crediting.

---

## 1. Why this design

### Native payments live on L0

`layers.md` defines L0 as the settlement chain: it is the only chain that mints
`bc` and hosts native token transfer/payment. L1 chains have their own genesis,
validators and database, do not mint `bc`, and carry wrapped value through the
vault. A notifier installed only on L1-payment would never see the common
"user sends `bc`" payment, which is why L0 is the primary deployment.

### Finality comes from the chain, not from a timer

`CONFIRMED` means "in confirmed chain history" and is still revertible: the
store has a `DROPPED` + re-mempool path for reorgs. `FINALIZED` means the
containing block is at or below the last Casper finalized checkpoint. Reorgs
that do not descend from that checkpoint are refused by consensus, so a payment
reported at this level cannot be rolled back without breaking the chain's
safety assumptions.

The check mirrors `BridgeService.isAnchorFinalized(...)`:

```text
finalizedChainLength = txreward.chainlength of the highest finalized ckpt_<epoch>
payment is final  <=>  0 < blocks.chainlength <= finalizedChainLength
```

### Why `outputs` and not `transactionstatus`

`transactionstatus.address` is derived from the **first** parseable output.
For a normal payment with change, that is often the sender's change address,
not the merchant. It also has no per-output token/amount data.

The `outputs` table is a durable history (spent rows are kept) with
`toaddress`, `tokenid`, `coinvalue`, `confirmed`, `coinbase`, an index on
`toaddress`, and an index starting with `hash`. Address matching is therefore
exact and cheap, and a payment split over several outputs is summed correctly.

A confirmed-but-not-final block is simply not scanned yet, so no reorg
bookkeeping is needed: the cursor only ever advances over immutable blocks.

### Pipeline

```text
Casper finalized checkpoint (pos_state)
        │
        ▼
NotificationScanner ── outputs JOIN blocks ──► notification_delivery (PENDING)
   (per subscription, keyset cursor)                    │
                                                        ▼
                                              NotificationDispatcher
                                        (bounded pool, per-host limit)
                                                        │
                                                        ▼
                                          signed HTTPS callback + retries
```

Registration, list and delete are served by the worker on `/notify/*`. The
chain's `/{reqCmd}` dispatcher is untouched: no new `ReqCmd` value and no
widening of the consensus RPC surface.

---

## 2. Registration API

The worker listens on `NOTIFY_PORT` (default `8092`). Put it behind TLS; callback
URLs themselves must be `https` unless `notify.allow-http-callbacks=true` (local
development only).

### `POST /notify/register`

Exactly one of `address` or `txHash` is required.

```json
{
  "address": "1Merchant...",
  "callbackUrl": "https://merchant.example/webhooks/bigtangle",
  "events": ["payment.finalized"],
  "finality": "FINALIZED",
  "tokenId": "bc",
  "includeHistory": false,
  "pubkey": "<hex prefixed PQ public key bundle>",
  "signature": "<hex serialized SignatureBundle>",
  "nonce": "8f2c...",
  "timestamp": 1761500000
}
```

- `address` subscriptions must be signed by the key that controls the address.
  The server derives the address from `pubkey` and rejects a mismatch. This
  stops a third party from silently watching someone else's payment history.
- `txHash` subscriptions prove knowledge of the hash only (the hash is public
  after broadcast). They are rate-limited.
- `tokenId` is optional; use `"bc"` to notify only native coin payments.
- `events` must contain exactly one of:
  - `payment.finalized` — payment outputs to an `address`, or a specific `txHash`
  - `order.finalized` — a trade order transaction identified by `txHash`
  - `p2p.finalized` — a P2P order/swap transaction identified by `txHash`
  - `prediction.finalized` — a prediction-market action identified by `txHash`
- Address subscriptions are only available for `payment.finalized`; the other
  events use `txHash` because their final state is the transaction itself.
- `includeHistory=false` starts the cursor at the current finalized height, so
  only later payments are reported. Set `true` to scan history (bounded by
  `notify.scan-batch-size` per tick).

Response (HTTP 200):

```json
{
  "subscriptionId": "sub_...",
  "secret": "whsec_...",
  "signatureRequired": false,
  "event": "payment.finalized",
  "finality": "FINALIZED",
  "chain": "L0",
  "cursorChainLength": 123456
}
```

`secret` is only present when signatures are enabled (`signatureRequired=true`).
It is returned **once** and is not retrievable later. Store it in the merchant's
secret manager. It is derived as
`HMAC-SHA256(masterKey, subscriptionId)`, so the server holds no per-subscription
secret at rest. When `signatureRequired=false`, the callback carries no
signature header and the receiver must verify the payment against a node.

### Signing the registration request

The canonical string is versioned and newline-separated:

```text
bigtangle-notify-register:v1
address=<address or empty>
txHash=<txHash or empty>
callbackUrl=<url>
events=<sorted, comma-joined events>
finality=FINALIZED
nonce=<nonce>
timestamp=<unix seconds>
```

Sign `Sha256Hash.of(canonical.getBytes(UTF_8))` with the address key using the
same path as a transaction (`PQKey.sign`). Example:

```java
PQKey key = PQKey.fromPrivateKeyHex(seedHex);
String address = Address.fromHash160(params, Utils.sha256hash160(key.getPubKey())).toBase58();
List<String> events = List.of("payment.finalized");
long timestamp = System.currentTimeMillis() / 1000;
String nonce = UUID.randomUUID().toString();
String canonical = RegistrationProof.canonicalRegister(
        address, null, callbackUrl, events, "FINALIZED", nonce, timestamp);
SignatureBundle signature = key.sign(Sha256Hash.of(canonical.getBytes(StandardCharsets.UTF_8)));

String body = Json.jsonmapper().writeValueAsString(Map.of(
        "address", address,
        "callbackUrl", callbackUrl,
        "events", events,
        "finality", "FINALIZED",
        "pubkey", key.getPublicKeyAsHex(),          // prefixed bundle, not getKeyBundleBytes()
        "signature", Utils.HEX.encode(signature.serialize()),
        "nonce", nonce,
        "timestamp", timestamp));
// POST body to /notify/register
```

The nonce is one-shot (replay rejected) and the timestamp must be within
`notify.registration-proof-max-skew-seconds` (default 300s).

### `POST /notify/list`

Same nonce/timestamp/signature pattern over:

```text
bigtangle-notify-list:v1
nonce=<nonce>
timestamp=<unix seconds>
```

Returns `{ "subscriptions": [ ... ] }` for the supplied `pubkey`. Secrets are
not returned.

### `POST /notify/delete`

Canonical string:

```text
bigtangle-notify-delete:v1
subscriptionId=<id>
nonce=<nonce>
timestamp=<unix seconds>
```

The signature is verified with the pubkey stored on the subscription. Returns
`{ "deleted": true }` or 404.

### `GET /notify/status`

Public, no subscription data:

```json
{ "chain": "L0", "enabled": true,
  "finality": { "finality": "FINALIZED", "epoch": 1842,
                "checkpointHash": "...", "checkpointChainLength": 123456 } }
```

---

## 3. Callback

`POST` to the registered `callbackUrl`, `Content-Type: application/json`.

```json
{
  "eventId": "evt_01J...",
  "event": "payment.finalized",
  "createdAt": 1761500000,
  "subscriptionId": "sub_...",
  "chain": "L0",
  "txHash": "ab12...",
  "blockHash": "cd34...",
  "chainLength": 123456,
  "finality": "FINALIZED",
  "checkpointEpoch": 1842,
  "checkpointHash": "9f0e...",
  "checkpointChainLength": 123468,
  "finalityDepth": 12,
  "payments": [
    { "address": "1Merchant...", "tokenId": "bc", "amount": "1000000", "outputIndex": 0,
      "memo": "order-42" }
  ]
}
```

- `amount` is the raw token base-unit amount as a decimal string (no decimals,
  no fiat conversion).
- For an address subscription, `payments` contains only outputs paying that
  address. For a `txHash` subscription it contains all outputs of the tx.
- `memo` is the sender-supplied note on that output — the value a wallet puts
  in a payment request's `memo` field — so a merchant can match a payment to its
  own order id instead of deriving one address per order. It is omitted when the
  output has no memo. Treat it as a matching hint, never as proof that the
  amount or the goods were agreed.
- `finalityDepth` is `checkpointChainLength - chainLength`; it is the number of
  finalized reward chainlengths after the payment, not a generic confirmation
  count.
- `FINALIZED` is the only finality level. For `order.finalized`,
  `p2p.finalized` and `prediction.finalized`, the txHash subscription resolves
  when that transaction reaches finality; `payments` contains any parseable
  outputs and may be empty for contract/order-only transactions.

### Headers

```text
X-Bigt-ai-Event-Id: evt_01J...              (stable across retries; dedupe key)
X-Bigt-ai-Signature: t=1761500000,v1=<hex>  (only when signatures are required)
X-Bigt-ai-Delivery-Attempt: 1
X-Bigt-ai-Chain: L0
User-Agent: bigtangle-notifier/1.0
Content-Type: application/json
```

When `signatureRequired=true`, `v1 = HMAC-SHA256(secret, "<t>." + rawRequestBody)`,
where the HMAC key is the UTF-8 bytes of the `secret` string returned at
registration. When it is false (the default), the signature header is absent.

### Receiver requirements

1. Read the **raw** body bytes before JSON parsing.
2. **Always** verify the transaction/block (or the finalized checkpoint) against
   a node before crediting. The callback is a hint, not proof.
3. If `signatureRequired=true`, parse `t` from the signature header and reject
   if `|now - t| > 300` seconds; recompute the HMAC and compare in constant
   time (`MessageDigest.isEqual`, `crypto.timingSafeEqual`).
4. Deduplicate on `eventId` (or `(txHash, event)`); delivery is at-least-once
   and can duplicate after a crash.
5. Respond `2xx` only after durably accepting the event. Any other status is
   retried.

A runnable reference receiver implementing these rules — raw-body HMAC,
event-id dedupe, and an independent `getOutputsHistory` re-read before
crediting — lives in `helper/notify-shop-example/` (`node --test` covers it).

Java sketch:

```java
String header = request.getHeader("X-Bigt-ai-Signature");
long t = Long.parseLong(header.substring(header.indexOf("t=") + 2, header.indexOf(',')));
String v1 = header.substring(header.indexOf("v1=") + 3);
Mac mac = Mac.getInstance("HmacSHA256");
mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
byte[] expected = mac.doFinal((t + "." + rawBody).getBytes(StandardCharsets.UTF_8));
if (Math.abs(Instant.now().getEpochSecond() - t) > 300
        || !MessageDigest.isEqual(expected, hexDecode(v1))) {
    response.setStatus(401);
    return;
}
if (!idempotencyStore.firstSeen(event.eventId())) {
    response.setStatus(200);   // already processed
    return;
}
// ... credit the payment after verifying txHash/blockHash on-chain ...
```

Node sketch:

```js
const crypto = require('crypto');
const [tPart, v1Part] = req.get('X-Bigt-ai-Signature').split(',');
const t = Number(tPart.slice(2));
const v1 = v1Part.slice(3);
const expected = crypto.createHmac('sha256', secret)
  .update(`${t}.${rawBody}`)
  .digest('hex');
if (Math.abs(Date.now() / 1000 - t) > 300 ||
    !crypto.timingSafeEqual(Buffer.from(expected), Buffer.from(v1))) {
  return res.sendStatus(401);
}
```

### Retry policy

- Retryable: `408`, `429`, `5xx`, connect/read timeout.
- Permanent: other `4xx`, SSRF policy violation, redirect (`3xx` is never
  followed).
- Backoff: `60s, 5m, 30m, 2h, 6h, 24h`, ±20% jitter, then terminal `FAILED`.
- A subscription is deactivated after `notify.deactivate-after-failures`
  consecutive failed attempts (default 20).
- Rows stuck in `DELIVERING` for `notify.stale-delivery-ms` (default 120s) are
  requeued (worker crash recovery).

---

## 4. Security model

**The callback is a hint, not proof.** A merchant should treat the callback as
a low-latency trigger and verify the transaction/block (or the finalized
checkpoint) against a node before crediting. With that rule, a compromised or
buggy notifier can delay or suppress notifications but cannot cause a wrong
credit.

| Threat | Mitigation | Residual risk |
|---|---|---|
| **SSRF** from a user-supplied callback URL into the private network (Postgres, admin/metrics, cloud metadata) | HTTPS only; reject credentials/fragments; reject localhost/mDNS/`.internal`/metadata names; resolve and reject loopback, private, link-local, CGNAT, multicast, ULA, documentation and 6to4 addresses; re-check at connect time via OkHttp `Dns` (DNS rebinding); redirects disabled; connect/read/call timeouts | The resolver logic must stay correct; keep the operator's egress firewall as defense in depth |
| **Forged callback** | When `require-signature=true`: HMAC-SHA256 over `t + "." + rawBody`, per-subscription secret derived from a master key, constant-time comparison on the receiver. When false (default): the receiver verifies the transaction/block against a node before crediting | Secret leakage when enabled; a receiver that skips chain verification is spoofable |
| **Replay** | `t=` timestamp window + `eventId` idempotency on the receiver; nonce replay protection on registration | Receiver must actually enforce both |
| **Watching someone else's address** | Registration signed by the address key; server derives the address from the pubkey and rejects a mismatch | `txHash` subscriptions need no key (public after broadcast) and are rate-limited |
| **Callback URL abuse / DDoS on a third party** | Per-IP registration limit, per-subscription caps, per-host concurrency, global delivery pool | An attacker who controls an address can still point it at their own host |
| **Retry storm** | Exponential backoff + jitter, terminal state, auto-deactivate, bounded queue, stale requeue | A receiver that always returns `5xx` gets bounded retries until deactivation |
| **TLS downgrade / MITM** | Dedicated OkHttp client with the default trust store; **never** reused `OkHttp3Util` (it installs a trust-all trust manager) | The worker's own `/notify` endpoint must be behind TLS |
| **Resource exhaustion on the validator** | Separate process; bounded DB pool, bounded delivery pool, short timeouts, `scan-batch-size` | Same-host deployment shares CPU/memory with the node |
| **Data leakage in logs** | Secrets/signatures never logged; callback URLs are not logged (host only in error paths); addresses masked in registration logs | Log aggregation access control |
| **Wrong finality** | Only `blocks.chainlength <=` the persisted Casper finalized checkpoint; fail-closed when no checkpoint exists | Finality assumes >2/3 honest stake |
| **Amount spoofing** | Amounts/token ids read from `outputs`, never from the request; outputs summed per tx; coinbase excluded | — |
| **Pre-registration history leak** | New address subscriptions start at the current finalized height (`includeHistory=false`) | `includeHistory=true` is explicit |

### Non-goals / limitations

- **At-least-once**, not exactly-once. Receivers must be idempotent.
- **No payload encryption.** HMAC authenticates and integrity-protects; HTTPS
  protects transit. The merchant endpoint must protect the data at rest.
- **L1-payment finality is L1 consensus finality** (that chain's own validator
  set and Casper checkpoints). For L0-settled / peg-out-grade certainty, also
  require the covering L1 anchor to be confirmed and finalized on L0 (the same
  predicate as `BridgeService.isAnchorFinalized`). This is a follow-up; the v1
  L1 worker reports L1 finalized state.
- **No fiat conversion, no decimal formatting.** Amounts are raw base units.
- **No delivery to private callback URLs** unless the operator explicitly opts
  in for development.
- **Multisig addresses.** Registration derives a single-key P2PKH address from
  the supplied pubkey. A P2SH/multisig merchant address cannot be proven that
  way; use a `txHash` subscription for it (or add a multisig-aware proof).
- **Per-IP limits behind a proxy.** `remoteAddr` is the proxy address, so all
  merchants share one bucket. Put the worker behind a trusted proxy that
  enforces its own per-client limits, or add a trusted `X-Forwarded-For` mode
  before exposing it directly.
- **Point the worker at a full (non-pruned) node / replica.** The scanner reads
  `outputs` for the subscription's lifetime; a pruned node may have removed the
  rows for older `includeHistory=true` subscriptions.

---

## 5. Deployment

### Embedded deployment (default for the mesh)

The notifier is part of the chain server image. Enable it per chain in the
deployment script:

| Chain | Script | Settings |
|---|---|---|
| L0 | `prod.sh` | `NOTIFY_ENABLED=true`, `NOTIFY_CHAIN=L0` |
| ORDER | `prod-order.sh` | `NOTIFY_ENABLED=true`, `NOTIFY_CHAIN=ORDER` |
| SOCIAL | `prod-social.sh` | `NOTIFY_ENABLED=true`, `NOTIFY_CHAIN=SOCIAL` |

`NOTIFY_REQUIRE_SIGNATURE` defaults to `false`: callbacks are unsigned and the
receiver verifies the payment against a node itself. Set it to `true` only when
you also set `NOTIFY_HMAC_KEY` (or `NOTIFY_HMAC_KEY_FILE`, >= 32 chars); the key
must then be identical on every node that runs the notifier. The scripts inherit
the enabled flag, signature mode and key from a live container on a rolling
restart; a reset needs them exported (or in the file).

`NOTIFY_NODES` selects the designated node(s) that run the embedded notifier
(default `0`: the first node). Subscriptions are **local DB rows, not chain
state**, so they are not replicated between nodes; keep one notifier per chain
DB and send `/notify/register` to that node's API URL. Running it on every
validator would create independent, non-replicated subscription stores.

```bash
export NOTIFY_ENABLED=true
# optional: export NOTIFY_REQUIRE_SIGNATURE=true NOTIFY_HMAC_KEY_FILE=~/.secrets/notify-hmac
IMAGE_TAG=<version> helper/prod/prod.sh up
IMAGE_TAG=<version> helper/prod/prod-order.sh up
```

The node reads its own chain DB and serves `/notify/*` on the normal API port,
so no extra container, port or DB user is needed. `notify.create-tables=true`
creates `notification_*` on first start (set `NOTIFY_CREATE_TABLES=false` after
the DBA pre-creates them). Keep `NOTIFY_ALLOW_PRIVATE=false` on validators.

Trade-off: embedded mode adds the scanner/dispatcher and outbound HTTPS to the
validator JVM. It is off by default and only starts when `NOTIFY_ENABLED=true`;
the standalone worker remains the isolation option.

### Standalone fallback (legacy)

CI still builds the worker from the same Maven reactor:

```
ghcr.io/bigt-ai-platform/blockchain:bigt-ai-notify-worker-<branch>-<version>
ghcr.io/bigt-ai-platform/blockchain:bigt-ai-notify-worker-<branch>-latest
```

Use it only for a chain that cannot enable the embedded beans:

```bash
NOTIFY_TAG=bigt-ai-notify-worker-main-0.6.120 \
NOTIFY_HMAC_KEY_FILE=~/.secrets/notify-hmac \
helper/prod/notify.sh up        # one worker per host, --network host
helper/prod/notify.sh status
helper/prod/notify.sh down
```

It connects to the host's loopback postgres (`NOTIFY_DB_PORT`, default `5441`,
the instance `prod.sh` creates) and reads `NOTIFY_DB_NAME` (default `layer0`).
`NOTIFY_TAG` must be pinned; `-latest` is warned about. The worker needs no
validator key and serves no chain RPC.

### Env

| Variable | Default | Notes |
|---|---|---|
| `NOTIFY_PORT` | `8092` | HTTP API port |
| `DB_HOSTNAME`, `DB_PORT`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD` | `localhost:5432/layer0` | Point at the chain DB |
| `NOTIFY_CHAIN` | `L0` | `L0` or `PAYMENT` (payload label) |
| `SERVER_NET` | `Mainnet` | `Test` selects test address headers |
| `NOTIFY_REQUIRE_SIGNATURE` | `false` | Require HMAC signatures; receivers otherwise verify the payment against a node |
| `NOTIFY_HMAC_KEY` | — | Required only when `NOTIFY_REQUIRE_SIGNATURE=true`; long random secret from a secret manager |
| `NOTIFY_ALLOW_HTTP` | `false` | Development only |
| `NOTIFY_ALLOW_PRIVATE` | `false` | Development only; never on a validator host |
| `NOTIFY_CREATE_TABLES` | `true` | Set `false` after the DBA pre-creates tables |
| `NOTIFY_POLL_MS` | `2000` | Scanner + dispatcher tick |
| `NOTIFY_SCAN_BATCH` | `200` | Subscriptions per tick (each may return up to this many txs) |
| `NOTIFY_SCAN_TX_BUDGET` | `2000` | Global txs examined per tick (backpressure) |
| `NOTIFY_DELIVERY_BATCH` | `50` | Rows claimed per tick |
| `NOTIFY_DELIVERY_THREADS` | `8` | Outbound HTTP threads |
| `NOTIFY_PER_HOST` | `4` | In-flight deliveries per callback host |
| `NOTIFY_MAX_ATTEMPTS` | `12` | Terminal after this many attempts |
| `NOTIFY_FINALITY_CACHE_MS` | `5000` | Finalized-checkpoint cache |
| `NOTIFY_DEACTIVATE_AFTER` | `20` | Consecutive failures before deactivation |

### Database permissions

Run with a dedicated role. The worker only needs:

```sql
CREATE ROLE notify_worker LOGIN PASSWORD '...';
GRANT CONNECT ON DATABASE layer0 TO notify_worker;
GRANT USAGE ON SCHEMA public TO notify_worker;

-- read-only chain state
GRANT SELECT ON outputs, blocks, txreward, pos_state, transactionstatus TO notify_worker;

-- notifier state
GRANT SELECT, INSERT, UPDATE, DELETE
    ON notification_subscription, notification_delivery, notification_nonce
    TO notify_worker;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO notify_worker;
```

For production, pre-create the tables (run the worker once with
`NOTIFY_CREATE_TABLES=true`, then set it to `false`) and remove `CREATE` from the
role.

### Egress

Allow outbound `443` to the internet; deny RFC1918, loopback, link-local,
CGNAT and IPv6 ULA. The application enforces this too, but the network policy is
the backstop. Do not expose the worker's `/notify` port to the public internet
without TLS and rate limiting at the edge.

### Process placement

- One notifier per chain database (`NOTIFY_NODES`), embedded in the designated
  node or run as the legacy standalone worker.
- Embedded mode adds the scanner and outbound HTTPS to that node's JVM; keep
  `NOTIFY_ALLOW_PRIVATE=false` and the node's egress firewall in place.
- The notifier never needs `POS_VALIDATOR_KEY`, `anchor.priKeyHex`, or any
  issuance key.

### Master key rotation (signature mode only)

When `NOTIFY_REQUIRE_SIGNATURE=true`,
`secret = HMAC-SHA256(NOTIFY_HMAC_KEY, subscriptionId)`. Rotating the master key
changes every existing subscription's secret. Notify merchants, rotate with
overlap, and have them re-register (or add a key-version/dual-signing scheme
before rotating in production). Unsigned mode has no master key to rotate.

### Monitoring

- `GET /actuator/health` — liveness.
- `GET /notify/status` — chain + observed finalized checkpoint.
- Delivery backlog:

```sql
SELECT state, COUNT(*) FROM notification_delivery GROUP BY state;
SELECT id, subscriptionid, txhash, attempts, lasterror
FROM notification_delivery
WHERE state <> 'DELIVERED'
ORDER BY createdtime DESC
LIMIT 20;
```

- Alert on `state='FAILED'`, a growing `PENDING` backlog, no finalized
  checkpoint progress, and repeated SSRF-policy rejections.

---

## 6. Tests

```bash
mvn -pl bigt-ai-servercore -am -Dtest='net.bigtai.notify.*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
mvn -pl notify-worker -am -Dtest='net.bigtai.notify.NotifyWorkerContextTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

The suite covers the HMAC vector, tamper/stale rejection, SSRF address ranges
and URL policy, signed registration + address ownership, idempotent enqueue and
exclusive claim, cursor pagination, finalized-only filtering, coinbase
exclusion, nonce replay, finality checkpoint selection, and worker context
startup with an in-memory PostgreSQL-mode database.
