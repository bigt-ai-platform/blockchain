# Shop-side receiver (reference)

A minimal merchant backend that accepts bigt-ai **`payment.finalized`** webhooks,
re-checks every payment against the chain, and marks the order paid. It is the
counterpart of the in-server finality notifier (see
`docs/payment-notifications.md`).

Zero dependencies — `node:crypto`, `node:http`, `node:fs` only — so the logic is
easy to read and port. It is a reference, not a production service: swap the
JSON file store for your database, put TLS in front of it, and wire the alerts
described below.

## Trust model

The callback is a **hint, never proof**. This receiver ignores the payload's
amount and treats the payload only as "something happened for memo X". Before an
order becomes `paid` it:

1. verifies `X-Bigt-ai-Signature` over the **raw** body (`t + "." + rawBody`,
   HMAC-SHA256, constant-time compare, 300 s skew),
2. deduplicates on `X-Bigt-ai-Event-Id` (at-least-once delivery),
3. calls the node's `getOutputsHistory` and requires a **confirmed** output that
   pays the shop address with the same `txHash`, `tokenId` and `memo`, and
4. credits only that on-chain amount, once per `txHash`.

A forged, replayed, optimistic or off-chain-invented callback therefore cannot
release goods.

## Run

```bash
NODE_URL=https://eu1.bigtangle.org:8082 \
SHOP_ADDRESS=1ShopAddress... \
NOTIFY_SECRET=whsec_... \
ORDER_FILE=./orders.json \
node receiver.mjs
```

| Variable | Default | Notes |
|---|---|---|
| `PORT` | `8080` | HTTP listener |
| `SHOP_ADDRESS` | — | required; the receiving address |
| `NODE_URL` | `https://eu1.bigtangle.org:8082` | chain node used for the re-check |
| `NOTIFY_SECRET` | — | required; the `secret` returned once by `/notify/register` |
| `HMAC_SKEW_SECONDS` | `300` | reject callbacks outside this window |
| `ORDER_FILE` | `orders.json` | durable order + dedupe state |
| `BASE_DECIMALS` | `6` | decimals of `bc` (`NetworkParameters.BIGT_AI_DECIMAL`) |
| `WALLET_WEB_BASE` | `https://wallet.bigt.ai` | used to build the payment link |
| `WALLET_SCHEME` | `bigtai://` | used to build the deep link |

Create an order and show the customer the QR/deep link:

```bash
curl -s localhost:8080/orders \
  -H 'content-type: application/json' \
  -d '{"amount":"12.50","tokenId":"bc","memo":"cart-1234"}'
```

```json
{
  "id": "ord_...",
  "memo": "cart-1234",
  "amountRaw": "12500000",
  "status": "pending",
  "request": {
    "json": "{\"address\":\"1Shop...\",\"quantity\":\"12.50\",\"tokenid\":\"bc\",\"memo\":\"cart-1234\"}",
    "webLink": "https://wallet.bigt.ai/home/payment?address=...&amount=12.50&tokenid=bc&memo=cart-1234",
    "deepLink": "bigtai:///home/payment?address=...&amount=12.50&tokenid=bc&memo=cart-1234"
  }
}
```

`request.json` is exactly what the wallet's scanner understands
(`lib/paymentRequest.ts` in the wallet repo); the links open the Send screen
prefilled. The customer pays; the wallet writes `memo` on-chain.

`GET /orders/:id` returns the current state.

## Register the callback (once per receiving address)

The registration must be signed by the key that controls `SHOP_ADDRESS`. With
the wallet SDK (`bigt-ai-ts`):

```js
import { Address, MainNetParams, PQKey, Sha256Hash, Utils } from 'bigt-ai-ts';

const params = new MainNetParams();
const key = PQKey.fromPrivateKeyHex(seedHex, 0 /* NETWORK_MAINNET */);
const address = Address.fromKey(params, key).toBase58();

const callbackUrl = 'https://shop.example/webhooks/bigtai';
const events = ['payment.finalized'];
const nonce = crypto.randomUUID();
const timestamp = Math.floor(Date.now() / 1000);

// Byte-exact canonical string (RegisterProof.canonicalRegister); events sorted.
const canonical = [
  'bigtangle-notify-register:v1',
  `address=${address}`,
  'txHash=',
  `callbackUrl=${callbackUrl}`,
  `events=${[...events].sort().join(',')}`,
  'finality=FINALIZED',
  `nonce=${nonce}`,
  `timestamp=${timestamp}`,
].join('\n');

const signature = key.sign(Sha256Hash.of(new TextEncoder().encode(canonical)));

const res = await fetch('https://notify.example/notify/register', {
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify({
    address,
    callbackUrl,
    events,
    finality: 'FINALIZED',
    tokenId: 'bc',                       // optional: only native-coin payments
    includeHistory: false,
    pubkey: Utils.HEX.encode(key.getPrefixedPublicKeyBytes()),
    signature: Utils.HEX.encode(signature.serialize()),
    nonce,
    timestamp,
  }),
});
// 200 -> { subscriptionId, secret, ... }; store `secret` as NOTIFY_SECRET.
```

The equivalent Java path (`PQKey` + `RegistrationProof`) is in
`docs/payment-notifications.md` §2.

## Webhook contract

`POST /webhooks/bigtai` — body is the notifier's JSON (see
`docs/payment-notifications.md` §3). Response status decides whether the
notifier retries:

| Status | Meaning | Notifier |
|---|---|---|
| `200` | accepted: paid, underpaid (partial), duplicate, or ignored (unknown memo / foreign payment) | stops retrying |
| `401` | bad HMAC or stale timestamp — investigate, this should never be legitimate | retries |
| `503` | cannot verify yet: node unreachable, or the output is not confirmed/indexed | retries with backoff |
| `400` | malformed body / missing event id | retries |

Retries are safe: crediting is idempotent per `txHash`, and an event id is only
remembered once it has been fully handled.

### Order lifecycle

```
pending ──payment < amount──> underpaid ──more payments──> paid (overpaid=false|true)
   └────────payment >= amount──────────────────────────────> paid
```

Payments accumulate across transactions (a customer may split a payment), keyed
by `txHash`, so replayed callbacks never double-credit.

## Production checklist

- Terminate TLS in front of this service and keep the URL stable; callback URLs
  must be `https` and publicly resolvable (the notifier rejects private ranges).
- Keep `NOTIFY_SECRET` in the same secret manager as the rest of the shop's keys.
- Replace `ORDER_FILE` with your database, in a single writer, with the order
  status transition and the event-id insert in **one transaction**.
- Make `memo` unique per order (the default `id` already is); it is the only
  correlation key that survives a shared receiving address.
- Decimals: `bc` is 6 (`1 bc = 1000000` raw). Other tokens default to 0 unless
  their metadata says otherwise — pass `decimals` when creating the order.
- Run a nightly reconciliation: `getOutputsHistory` for the shop address,
  compare with the order table, and alert on confirmed payments with no order.
- Alert on: repeated `401`, a `PENDING`/`underpaid` order older than its SLA, and
  a chain check that keeps returning `503`.

## Tests

```bash
node --test helper/notify-shop-example
```

The suite runs the receiver against a stub chain node and covers: exact amount
conversion, HMAC tampering/staleness, replay, unknown memo, chain-not-yet-
confirmed retry, memo mismatch (callback claims a payment the chain does not
show), and partial-payment accumulation.
