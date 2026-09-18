# Bigtangle Private Batch Payout

## 1. Goal

This design lets a user move funds from an existing address to a fresh address
controlled by the same wallet while reducing deterministic linkage by a
passive chain observer.

The service combines compatible requests into ordinary, collateralized payout
transactions. It may reuse the order engine's beneficiary aggregation pattern,
but every payout must spend real, confirmed UTXOs with normal signatures.

This is a trusted privacy service, not anonymous or trustless payment:

- the service knows each deposit-to-payout mapping;
- the chain still reveals token IDs, amounts and timing;
- sufficiently uniform batches obscure one exact mapping but do not prevent
   statistical analysis; and
- the service can censor, delay or steal funds while it has custody.

## 2. Safety Decision

Private payouts MUST NOT use the existing synthetic order-payout input. The
current order payout is backed by public order state from which validators can
derive the outputs. Validators cannot derive private payout requests, so an
operator-authorized synthetic input would give the operator mint-like power.

The first implementation therefore requires:

- no consensus changes;
- no synthetic, zero-hash or coinbase-like payout input;
- no reuse of the public `OrderOpenInfo` payload;
- normal UTXO ownership and value-conservation checks for every payout; and
- confirmed service reserves sufficient for every accepted liability.

The design must not borrow the order payout's synthetic input or its
per-beneficiary aggregation semantics. Only the deterministic output-ordering
pattern is reusable. `OrderMatchingEngine` is currently unwired and must not be
treated as production matching logic. Transaction creation must use ordinary
spendable inputs.

## 3. Trust and Privacy Boundary

### Hidden from a passive chain observer

- An explicit pointer from one deposit outpoint to one payout output.
- Reuse of the user's previous address in the payout.
- Private request identifiers and beneficiary registration data.

### Visible or inferable

- Deposits into service-controlled addresses.
- Payout transaction inputs, outputs, token IDs, amounts and timing.
- Likely mappings for rare tokens, unique values or small batches.
- Ownership revealed by later address reuse or output consolidation.

### Known to the service

- The exact deposit outpoint and payout address.
- Token, amount, request time and payout time.
- Network or account metadata that the client exposes.

Service compromise can disclose all retained mappings. Request records and
logs must therefore be minimized, encrypted at rest, access-controlled and
deleted after the payout, refund and reorganization windows expire.

## 4. Protocol

### 4.1 Obtain a signed quote

Before accepting funds, the service returns a signed quote containing:

```text
protocolVersion
networkId
serviceId
quoteId
depositAddress
tokenId
depositAmount
payoutAmount
fee
minimumBatchOutputs
expiry
```

The quote prevents a network intermediary from substituting the deposit
destination or payout terms. The service must reject expired or previously used
quotes.

### 4.2 Create and persist fresh keys

The wallet creates fresh payout and refund keys before broadcasting a deposit:

```text
payoutKey      = PQKey.createNew()
payoutPubKey   = payoutKey.getPubKey()
payoutAddress  = payoutKey.toAddress(network)
refundKey      = PQKey.createNew()
refundPubKey   = refundKey.getPubKey()
refundAddress  = refundKey.toAddress(network)
requestNonce   = random(32 bytes)
```

The wallet must persist or back up both private keys before funds leave the
existing address. Neither fresh address may be reused for another request.

### 4.3 Deposit and submit the private request

The user sends the quoted amount to the service deposit address using a normal
transaction. After the transaction ID is known, the wallet submits this request
over an authenticated encrypted channel:

```text
protocolVersion
networkId
serviceId
quoteId
depositOutpoint
tokenId
depositAmount
payoutAmount
payoutPubKey
payoutAddress
refundPubKey
refundAddress
expiry
requestNonce
requestSignature
```

`requestSignature` is a domain-separated signature over the canonical encoding
of every preceding field. It must be made by a key authorized by a funding
input. The service verifies that:

- the signature, network, service and quote are valid;
- the payout and refund addresses match their public keys;
- the finalized deposit matches the quote, token and amount;
- the outpoint, quote and nonce have not been accepted before; and
- the payout and refund keys differ from known funding and change keys.

The service returns a signed receipt over the request hash and accepted terms.
The request, fresh keys and receipt MUST NOT appear in the deposit transaction,
memo or any public identifier.

### 4.4 Record a collateralized liability

After the required confirmation depth, the service records exactly one pending
liability for the deposit outpoint. Accounting is independent for every token:

```text
confirmedAssets[token] >= pending[token]
                                    + reserved[token]
                                    + refundable[token]
```

A request follows one idempotent state path:

```text
quoted -> deposited -> pending -> reserved -> paid
                                                         |         |
                                                         +------> refunded
```

Database uniqueness constraints must prevent duplicate acceptance, payout and
refund. Moving requests to `reserved` and reserving payout UTXOs occur in one
atomic operation so concurrent batch builders cannot spend the same balance.

### 4.5 Build a payout batch

Each batch contains one token and one payout denomination. A batch is eligible
only when:

- it has at least `MIN_BATCH_OUTPUTS` compatible requests;
- all beneficiary outputs have the same value;
- no change or user-specific fee output joins the anonymity set;
- a bounded randomized delay has elapsed; and
- enough confirmed service UTXOs have been reserved.

Participant count is not a guaranteed anonymity set because one party may
control several requests. Product language must report the observable output
count and must not claim that all participants are independent.

The payout is a standard transaction:

```text
inputs:  confirmed service-controlled UTXOs with valid signatures
outputs: equal-value outputs to fresh beneficiary PQ public keys
change:  service-controlled change, if unavoidable
memo:    none
```

Payout inputs should come from a mature pooled reserve rather than directly
from the request's deposit when liquidity permits. Deposit sweeps and reserve
replenishment must not preserve request order or immediately mirror one deposit
into one payout.

Outputs are sorted canonically by their serialized bytes so request arrival
order is not leaked accidentally. No deposit tag, request nonce, outpoint,
account identifier or privacy marker may be serialized.

### 4.6 Fees

The signed quote defines a fixed fee for the denomination. The service pays the
network transaction fee from its own reserve. For non-BIG token payouts, the
service supplies any required BIG fee input; users must not create a separate
fee transaction linked to their request.

Fees, service revenue and network costs are separate ledger entries and are not
deducted from another token's reserve.

### 4.7 Finalization and reorganization

A request becomes `paid` only after the payout transaction reaches the required
confirmation depth. The stored record includes its transaction ID and output
index.

A reorganization reverses each affected transition exactly once. It releases
reserved inputs or returns requests to `pending` without duplicating assets,
liabilities or payouts.

## 5. Expiry and Refunds

Every quote has a maximum queue time. If a qualifying batch does not form, the
user chooses between continued waiting and a refund. The service must never
emit a one-user payout and describe it as private.

The preferred deposit mechanism permits the service to spend before expiry and
the user's fresh refund key to reclaim after expiry. This must use an existing,
audited chain capability; a new script or consensus rule is out of scope for
the first implementation.

If Bigtangle cannot provide a user-enforceable timeout, refunds remain
service-assisted and the product must disclose that funds can be lost or frozen
if the service fails. A direct emergency refund may reveal the deposit-to-refund
link; recovery of funds takes priority over privacy.

## 6. Operational Controls

- Cap the value accepted per request, token and service instance.
- Keep deposit, payout, receipt and administrative keys separate.
- Limit online payout reserves and replenish them under independent approval.
- Use established chain-supported multisignature custody where available; do
   not introduce custom threshold cryptography for the first release.
- Reconcile confirmed UTXOs, pending liabilities, payouts, refunds and fees for
   every token after each finalized block.
- Stop accepting deposits automatically when reserves or reconciliation fail.
- Rate-limit requests and reject dust to limit denial-of-service attacks.
- Never log private keys, full signed requests or deposit-to-payout mappings in
   general application logs.

## 7. Wallet Rules

- Generate and persist fresh payout and refund keys before deposit broadcast.
- Watch every outstanding fresh address through backup and restore.
- Keep payout outputs isolated from known coins through coin control.
- Warn before combining payouts with funding, change or identity-linked UTXOs.
- Avoid address queries that reveal all fresh addresses to one untrusted server.

Without these rules, later spending can undo the privacy gained by batching.

## 8. Implementation Touch Points

| Area | Existing anchor / required work |
| --- | --- |
| Fresh keys | `PQKey`; add wallet issuance, persistence and recovery |
| Address validation | Reuse `ServiceBaseCheck` key/address consistency checks |
| Output aggregation | Borrow only deterministic ordering from `ServiceBaseOrder`; aggregate by denomination, not beneficiary; do **not** reuse `OrderMatchingEngine` (unwired) or the synthetic payout input |
| Transaction creation | New standard transaction path using real signed UTXOs |
| Private request | New service-side payload; never serialize it as `OrderOpenInfo` |
| Accounting | Per-token asset, liability, reservation, payout and refund ledger |
| Wallet behavior | Monitoring, backup, restore and coin-control support |

## 9. Verification Checklist

- **No synthetic value:** every payout input references a confirmed spendable
   UTXO and passes normal signature validation.
- **Conservation:** input value covers outputs and network fees for each token;
   service assets cover all outstanding liabilities.
- **Request binding:** changing any signed request field invalidates its
   signature; cross-network and cross-service replay fail.
- **Idempotency:** one deposit outpoint can produce at most one payout or refund.
- **Concurrency:** competing batch builders cannot reserve the same request or
   UTXO.
- **Fresh ownership:** payout and refund addresses are distinct, recoverable and
   controlled only by the user's retained keys.
- **No public mapping:** deposits and payouts serialize no private request field
   or reversible identifier.
- **Uniform batch:** advertised private payouts meet the configured output count
   and denomination policy.
- **No carry-over:** output order, memo and change do not encode request order.
- **Fees:** service-funded BIG fees cannot be linked to one user's request.
- **Recovery:** timeout and emergency-refund behavior is tested, including the
   expected privacy loss.
- **Reorganization:** deposits, reservations, payouts and refunds roll backward
   and forward exactly once.
- **Wallet hygiene:** tests detect address reuse and prohibited consolidation.
- **Correlation:** simulations cover timing, rare tokens, Sybil requests,
   reserve replenishment and later spends.

## 10. Launch Criteria

The service is ready only when:

- payouts use ordinary UTXOs and require no consensus exception;
- per-token reserves and liabilities reconcile under failure and reorganization
   tests;
- request signatures and receipts use canonical, domain-separated encodings;
- timeout recovery is implemented and its custody limitation is disclosed;
- wallet backup, restore, monitoring and coin-control tests pass; and
- user-facing language says "trusted batch payout," not "anonymous,"
   "untraceable" or "trustless."
