# Resource-Weighted Transaction Fees and Fee Market

Status: **v1 implemented on branch `fee-market`** (policy, wallet estimator,
`/fee/calculate`, mempool fee market, per-transaction consensus enforcement and
resource ceilings; baseline in `plan/verification/fee-market-v1-baseline.md`).
Post-merge review corrections are recorded in
`plan/verification/fee-market-v1-review.md`.
Production L0 fee changes still require explicit operator approval, one
coordinated image, and a fresh-genesis or formally designed upgrade plan. Do
not run production scripts from agent work.

## 1. Goal

Replace the current flat per-transaction fee with a deterministic fee that
prices the resources a transaction consumes:

- serialized block bytes and network bandwidth;
- persistent block, UTXO, state and index storage;
- signature and script verification cost;
- mempool and block inclusion priority.

The fee must protect the chain from cheap storage filling, oversized
transactions, free or low-fee spam, expensive signature verification, and
block-production CPU or memory attacks. It should behave like a Bitcoin-style
fee market for block space, with resource dimensions so a large or expensive
transaction pays more than a small payment.

This is not a plan to make fees a token sale or to change BIG's monetary policy.
Fees remain denominated in BIG and are paid through the native BIG
input-minus-output surplus unless a future approved design changes that.

## 1.1 Review outcome: simpler and fairer v1

The first draft was too complicated for a first change. It exposed seven
weight terms, ten chain parameters, a dynamic base fee, storage rent, package
CPFP, replacement-by-fee and contract execution metering all at once. That is
hard for validators to audit, hard for wallets to predict and likely to produce
parameter disputes or consensus bugs.

This revision makes v1 deliberately small:

- One billable-weight formula with four inputs: canonical bytes, persistent
  data bytes, signature operations and extra output processing beyond the
  first output.
- Two user-facing numbers: a base fee (`baseFee`, proposed 0.5 BIG) and a
  fee rate per 1000 weight (`feeRatePerKb`). All other weights are fixed
  constants of the fee policy version.
- Fees are still paid as the BIG surplus of the transaction. Wallets return
  excess over the required fee with a normal BIG change output; the protocol
  does not refund any BIG left in the fee surplus.
- No dynamic base fee, no fee burn, no storage rent, no CPFP or RBF requirement
  and no fee-asset change in v1.
- Every non-exempt payment pays the 0.5 BIG base. The first 13,000 weight is
  included in that base, which covers a standard ML-DSA-87 PQ-signed payment;
  weight above 13,000, another output and extra signatures pay above it.
- Fees go to the shared validator reward pool, not to a hidden operator.
- The wallet computes the fee automatically. Users see one network fee and
  one total; they do not choose weight terms, sigops or storage parameters.

The concrete rules are in section 5. The more complex features remain listed
later as separate future work, not hidden parts of the first rollout.

## 2. Current fee system and resource limits

The current tree has a mix of simple native fees and an unfinished Ethereum-like
fee service. Verify exact behaviour before implementation, but the relevant
shape is:

| Area | Current behaviour | Consequence |
|---|---|---|
| Chain fee | `NetworkParameters.defaultFee` is a flat BIG amount, default 1000, and is part of the canonical chain parameter hash | Small and large transactions pay the same amount; chain parameters are consensus-visible |
| Node fallback | `Coin.FEE_DEFAULT` comes from the local `bigtangle.fee.default` property | Must not decide consensus acceptance; current code comments already call this out |
| Native fee payment | Fee is the BIG input value minus BIG output value, excluding bridge burns and declared order or contract escrow | Keeps UTXO compatibility, but needs one canonical fee-surplus function for all paths |
| Mempool | Checks a flat `defaultFee` on admission; rejects some no-fee transactions; pending queue is FIFO | No fee-rate priority or eviction; cheap transactions can fill the queue before expensive ones |
| Block validation | `ServiceBaseCheck.checkTxInputOutput` tracks whether the block has a paying transaction; the block gate is effectively per block and `checkFee` is a boolean | One payer can cover other transactions in the same block unless the block shape is singleton; the producer batch path also takes shortcuts |
| Throughput caps | `MAX_DEFAULT_BLOCK_SIZE` is 20 MiB, `MAX_TX_BYTES` is 1 MiB, `MAX_BLOCK_SIGOPS` and `MAX_EXECUTED_SIGOPS` exist | Size and sigop caps exist, but fee does not price them; a 1 MiB data transaction can pay the same fee as a small payment |
| Batch production | Default 250 transactions and 2 MiB per batch block, both adjustable by node properties for some tests | The public network's practical block size is much smaller than the 20 MiB consensus ceiling; the cap must not cause producer/peer divergence |
| `FeeService` | A Spring service with a mutable `baseFee`, `GAS_LIMIT = 10_000_000`, `TARGET_GAS = 5_000_000`, and `updateBaseFee(gasUsed)` | `BlockSaveService` currently calls it with a transaction count, not gas; it is not a consensus fee calculation and is not used by the block validator. Do not build new consensus logic on it |
| Fee pool | `SlotService.computeFeeSurplus` sums non-coinbase BIG input minus output, then subtracts escrow and bridge burn; epoch reward logic pays the pool to validators | Fee formula changes must preserve escrow and burn separation and reward accounting |
| EVM path | EVM gas accounting exists in the code, but this plan does not use EVM | EVM block types stay disabled on the paid chains covered here; no EVM execution weight in v1 |

Existing review notes already identify related risks:

- `plan/l0-mempool-payment-consensus-review.md` L5 and M4: the fee gate is per
  block rather than per transaction, and producer batch shortcuts can skip
  checks. Verify current status before changing anything.
- `plan/l0-mempool-payment-consensus-review.md` L8: fee accounting is
  accumulated and used in tests but must be reconciled with the epoch reward
  path.
- `FeeService` is disconnected from consensus and should not be treated as a
  working EIP-1559 implementation.
- The mempool has a count cap and FIFO queues but no fee-rate ordering or
  fee-based eviction.

## 3. Threat model and what must be protected

Attack or misuse cases:

1. **Large byte spam.** Many 1 MiB transactions or many small transactions fill
   blocks and the database because the fee is flat.
2. **Cheap persistent state.** `USERDATA`, `FILE`, token metadata, order,
   contract, anchor and vault state rows grow the database and indexes
   without a storage price.
3. **Expensive verification.** Many signature operations, script checks,
   proof verification or bridge light-client checks cost CPU much more than a
   simple payment. `MAX_EXECUTED_SIGOPS` limits some paths but does not price
   them individually.
4. **Mempool flooding.** A low-fee FIFO queue fills before high-fee user
   transactions, causing denial of service and poor block revenue.
5. **Block producer shortcut.** A block producer includes cheap transactions
   that peers would reject if they ran the full mempool and fee rules.
6. **Free protocol exemption abuse.** A transaction disguised as an anchor,
   bridge update, vault spend, beacon, exit, slashing or epoch reward gets a
   fee exemption but carries unrelated data or value.
7. **Integer and accounting abuse.** Fee arithmetic overflows, negative
   surplus, fee reuse, escrow counted as fee, or a fee pool total that does not
   fit the `long` SlotData field.
8. **Storage lifetime gap.** A one-time fee does not naturally pay for
   indefinite block and state retention.

## 4. Design options

| Option | Protection | Complexity | Fit |
|---|---|---|---|
| Flat fee (current) | Blocks only the smallest abuse; large data is nearly free | Very low | Not sufficient |
| Bitcoin-style weight fee | Fee = fee rate times transaction weight; size, sigops and data weights; mempool picks highest fee rate | Medium, fits UTXO and BIG surplus | Recommended first step |
| Ethereum-style gas and EIP-1559 | Prices opcodes, storage and calldata; base fee changes with congestion; priority fee | High; needs deterministic execution metering, fee cap and base-fee state | Too large for a first change; consider later |
| Pure storage rent or expiry | Directly charges ongoing state cost | Very high; changes UTXO/state lifetime, wallet UX and consensus | Separate research topic, not first step |
| Fixed higher flat fee | Raises spam cost | Low but crude | Rejected: penalizes small users and does not scale with large data |

Bitcoin-style weight is the best first step because the chain is UTXO-based,
fees are already paid as BIG surplus, and the existing block size and sigop
limits already provide a foundation. Ethereum-style dynamic base fee is a
possible later extension after weight, mempool priority and storage pricing are
working.

## 5. Recommended model

### 5.1 Simple billable weight

Use one deterministic integer weight. Every node computes it from the
canonical transaction and chain state. Do not use wall-clock timing, node load
or database latency in consensus.

```text
extraOutputs = max(0, outputCount - 1)
weight(tx) = canonicalTxBytes
           + persistentPayloadBytes
           + 64 * sigOps

includedWeight = 13000
chargeableWeight = max(0, weight(tx) - includedWeight)
extraOutputWeight = 64 * extraOutputs
billableWeight = chargeableWeight + extraOutputWeight
```

Definitions:

- **canonicalTxBytes** is the transaction's canonical serialized byte length.
  It already prices inputs, outputs, signatures, PQ key/signature bundles and
  ordinary memo bytes.
- **persistentPayloadBytes** is the bytes of data that will be stored beyond
  the transaction's immediate UTXO effect: `USERDATA`, `FILE`, token metadata,
  order or contract payload, user data, notes and similar rows. It is counted
  a second time so persistent storage costs more than transient bytes. The
  exact classification is a fixed table in the fee policy version.
- **64 * sigOps** is a fixed signature-verification allowance. It is a
  protocol constant in v1, not a per-node setting. PQ signatures are large and
  expensive, and this makes many-signature transactions pay more even when
  their script bytes are small.
- **64 * extraOutputs** is a fixed per-output processing allowance beyond the
  first output. It is charged outside the included allowance so that a
  multi-payment transaction still pays for extra state writes even when its
  total weight is below 13,000. Every additional output, including change, a
  token recipient or an escrow output, adds 64 billable weight. Count every
  serialized output rather than classifying recipients versus change, because
  classification can be gamed and every output still writes state.
- **includedWeight = 13000** is a provisional fixed allowance that covers the
  measured 12,089-weight ML-DSA-87 single-input, single-output payment. It is
  fixed by the v1 policy version, not a node property; Phase 0 must freeze the
  measured value before activation.

There is no execution-unit term in v1. `executionUnits = 0` for every
transaction because these chains do not use EVM and no deterministic native
execution meter is added. Native order, contract and policy validation cost is
covered by canonical bytes, persistent bytes, signature weight and the hard
block limits. If a future chain adds a deterministic execution counter, it
uses a new fee schedule version; it must not be guessed from wall-clock timing.

This is deliberately simpler than the first draft. There are no separate
`W_IO`, `W_BASE`, `W_HEADER` or per-field parameters. Input/output bytes are
covered by canonical bytes, each additional output gets one fixed processing
allowance, persistent storage gets one clear surcharge, and signatures get one
fixed constant.

### 5.2 Fee formula

Fee is still the BIG surplus of the transaction:

```text
rawBigSurplus = sum(BIG inputs) - sum(BIG outputs)
nonFeeBigBurn = declared order/contract escrow + bridge burn
feeSurplus = max(0, rawBigSurplus - nonFeeBigBurn)

weightFee = ceil(billableWeight * feeRatePerKb / 1000)
requiredFee = baseFee + weightFee
```

`baseFee` is proposed at 500,000 BIG smallest units (0.5 BIG). `includedWeight`
is a fixed 13,000-weight allowance in v1. `feeRatePerKb` is the only market
rate parameter in v1, in BIG minor units per 1000 weight. The charge is additive
above the included allowance: every non-exempt transaction pays the 0.5 BIG
base, weight above 13,000 is charged, and extra outputs are always charged
through `64 * extraOutputs`. A simplest EC payment has weight 564 and a simple
ML-DSA-87 PQ payment has weight 12,089, so both pay exactly 0.5 BIG. A
dual-suite PQ payment, large-data transaction or multi-output transaction pays
0.5 BIG plus its excess billable weight.

Rules:

- Fee is paid in BIG as the surplus of BIG inputs over outputs. A token
  transfer with no BIG input cannot pay the fee and must include a BIG fee
  input or use an approved fee sponsor.
- Escrow and bridge burns are never counted as fee revenue. Preserve the
  existing `declaredBigEscrow` and `BridgeBurnFeePolicy` separation.
- All arithmetic uses `BigInteger` until the final bounded value. Reject a
  weight or fee overflow before accepting a block.
- Every non-exempt transaction pays its own fee. One payer cannot cover a
  whole batch, and splitting a payment into several inputs does not avoid the
  fee.
- On a `defaultFee = 0` chain, the schedule is explicitly disabled and
  transactions remain zero-fee, for example `L1-SOCIAL`.
- There is no dynamic base fee, burn, rent or tip in v1. The base fee is fixed
  by the chain schedule and the fee is predictable from the transaction and the
  two chain numbers.

### 5.3 Simple resource ceilings

Fees do not replace hard limits. Keep the existing consensus caps and add only
the limits needed to stop cheap large-payload abuse:

```text
maxTxBytes
maxTxPersistentBytes
maxBlockBytes
maxBlockPersistentBytes
maxBlockWeight
```

Keep the existing `MAX_BLOCK_SIGOPS` and `MAX_EXECUTED_SIGOPS` checks. The public
network's current batch policy (250 transactions and 2 MiB) is much smaller than
the 20 MiB consensus ceiling, partly node-configurable. The eventual consensus
ceiling should fit the smallest supported validator, not the largest test
machine. Changing those ceilings is a separate consensus decision.

Rules:

- A transaction and a block must meet both byte and weight limits.
- Persistent payload bytes have their own per-transaction and per-block cap in
  addition to the general byte cap.
- Batch blocks and non-batch blocks use the same ceilings. A producer must not
  create a block that a verifier rejects.
- The producer and every verifier compute the same weight and the same fee.

### 5.4 Simple mempool selection

Use fee rate only, with the simplest fair ordering:

1. Reject a transaction whose fee surplus is below `requiredFee`, or that
   exceeds byte or weight caps.
2. Order pending transactions by `feeSurplus / weight` from high to low.
3. When the mempool is full, evict the lowest fee-rate transaction first, but
   never evict a parent while a selected child depends on it.
4. Build blocks by highest fee-rate order subject to block weight, byte,
   persistent-byte, sigop and per-type limits.
5. Keep per-token batch grouping and all stablecoin, order and contract policy
   checks. A high fee never bypasses policy.

Leave CPFP, RBF and priority tips out of v1. Wallets can resubmit a transaction
with a higher fee under a future explicitly designed replacement rule. Do not
add a dynamic base fee until fee-rate ordering and real congestion data exist.

Ordering caveat: `feeSurplus / weight` includes the 0.5 BIG base, so a
minimum-fee simple payment (0.5 BIG for 564 weight) has much higher fee density
than a minimum-fee 1 MB transaction (about 10.37 BIG for 1,000,000 weight).
This is a consequence of the fixed base, not an accident. Before activation,
decide whether that bias toward small payments is acceptable or whether a large
native transaction must overpay to be selected when blocks are full. Compare
rates with integer cross-multiplication, not floating point, and define a
deterministic tie-break such as canonical txid.

### 5.5 Fees are shared, not hidden

Keep the existing distribution model:

- fees are paid in BIG to the epoch validator reward pool;
- escrow and bridge burns are excluded;
- the fee pool is recomputed deterministically from confirmed blocks;
- no burn, no treasury split and no operator cut in v1.

`SlotData.feePool` is currently a `long`. Bound the per-epoch fee total or
reject an overflowing payout so a fee spike cannot truncate the pool. A wider
wire field is a separate consensus change.

### 5.6 Only protocol messages are exempt

A transaction is fee-exempt only when its block has the exact authorized
protocol shape and the handler verifies authorization. Never exempt by data
class name alone.

Audit the existing exemptions: epoch-start beacon rewards, stake/exit/slashing
messages, cross-chain anchors, bridge light-client updates, vault spends,
protocol mints, and bridge burns themselves. An exempt message does not make
other transactions in the same block free. Every exempt path has a hard size
and weight cap.

### 5.7 Easy to use and fair

User-facing rules:

- The wallet estimates the fee from the same policy. The user sees one
  `Network fee` amount and one total before signing. The wallet adds BIG change
  and never asks the user to compute weight or sigops.
- For a small ordinary payment whose weight is at or below 13,000, the fee is
  exactly 0.5 BIG. This covers the standard ML-DSA-87 PQ payment. Weight above
  13,000, multiple payment outputs, dual-suite signatures and large data pay an
  additional weight fee. Extra outputs are charged even when total weight is
  under 13,000, so multi-payment transactions never avoid output processing
  cost.
- Overpayment is returned by the wallet as a normal BIG change output. The
  protocol treats the entire BIG input-minus-output surplus as fee; there is no
  automatic refund, so the wallet must create the change output.
- A token-only customer needs a small BIG fee input or a fee sponsor. The
  wallet or issuer must make this explicit and funded; do not silently fail a
  stablecoin payment because the user has no BIG.
- Fees go to all validators through the existing epoch pool, not to a single
  block producer or platform account. That keeps the fee market fair across
  block producers.
- Rejection messages must state the required fee for that transaction, not just
  `NoFeeException`. The asset API and wallet show the estimated fee and any
  sponsor.
- A fee-free chain stays visibly fee-free. No hidden global fee schedule is
  applied to `L1-SOCIAL` or test chains.

Fairness is proportional: a user who consumes one ordinary transfer pays the
base fee plus a small weight fee; a user who stores megabytes or runs expensive
code pays for that extra resource. Small users do not subsidize large data,
and no user pays a dynamic spike before the chain has real congestion data.

### 5.8 One ordinary payment transaction

Today a normal transfer pays the chain parameter `defaultFee`, which is 1000
BIG smallest units, or 0.001 BIG because BIG has 6 decimals. A fee-free chain
such as `L1-SOCIAL` pays 0.

Under the proposed v1 rule, a normal payment has no persistent payload bytes.
This example is a small EC-signed or witness-stripped baseline; see 5.8a for
the PQ-signed case, which is covered by the same 0.5 BIG base:

```text
example: 500 canonical bytes, 1 output, 1 input signature (1 sigop)
extraOutputs = max(0, 1 - 1) = 0
weight = 500 bytes + 0 persistent bytes + 64 * 1 sigop = 564
chargeableWeight = max(0, 564 - 13000) = 0
extraOutputWeight = 64 * 0 = 0
billableWeight = 0
fee = 500000 + 0 = 500000 units = 0.5 BIG
```

The base fee is 500,000 units (0.5 BIG) and includes the first 13,000 weight. The
simplest payment has weight 564, so it pays exactly 0.5 BIG at both illustrative
`feeRatePerKb = 1000` and `feeRatePerKb = 10,000`. The rate only affects weight
above 13,000 and extra outputs. The real `feeRatePerKb` is not chosen yet; it
will be calibrated in Phase 0. A payment with more inputs, outputs, signature
operations or data bytes that pushes weight above 13,000 pays an additional
weight fee above the same 0.5 BIG base.

Multiple payments in one transaction are priced explicitly. A transaction with
10 outputs has `extraOutputs = 9` and `extraOutputWeight = 576`, even if its
base weight stays under 13,000. At rate 10,000 that is 5,760 units (0.00576 BIG),
for a total of 505,760 units (0.50576 BIG). If the ten outputs also make the
canonical transaction large enough to cross 13,000 weight, that excess is
charged as well. The per-output weight is a first fixed allowance; Phase 0 must
measure real state-write and validation cost before activation.

### 5.8a PQ signatures and the 0.5 BIG baseline

The 500-byte, 564-weight example is a small EC-signed or witness-stripped
baseline, not the full signed size of a PQ transaction. Java
`Transaction.bitcoinSerializeToStream` writes the input scriptSig,
`dataSignature`, `pqKeyBundle` and `pqSignatureBundle` when the transaction
version is at least 2. The ML-DSA-87 signature alone is 4,627 bytes and the
SLH-DSA-SHA2-256s signature is 29,792 bytes; the bundle caps are 8 KiB for keys
and 64 KiB for signatures. The current signer puts the PQ signature bundle in
the input script and also stores it at transaction level.

A probe of the current Java tree for a simple 1-input, 1-output payment with
`dataClassName = TRANSFER` gives:

| Signing suite | Raw canonical bytes | SigOps | Weight |
|---|---|---|---|
| ML-DSA-87 only (default `PQKey.createNew()`) | 12,025 | 1 | 12,089 |
| ML-DSA-87 + SLH-DSA-SHA2-256s | 71,682 | 1 | 71,746 |

The proposed `includedWeight = 13,000` covers only the default ML-DSA-87
simple payment with margin, so that payment pays exactly 0.5 BIG. It does not
cover the optional SLH-DSA backstop. A dual-suite payment has 58,746 weight
above the allowance; at rate 10,000 that adds 587,460 units (0.58746 BIG), for
a total of 1.08746 BIG. **Decision: do not raise `includedWeight` to cover the
71,746-weight dual-suite payment in v1.** It pays the excess-weight fee. Phase
0 must repeat this measurement with the actual standard wallet transaction and
freeze the 13,000 allowance.

### 5.9 What changes if the base or floor fee is 1 BIG

One BIG is 1,000,000 BIG smallest units. A 1 BIG floor is a 1000x increase
over the current 1000-unit (0.001 BIG) floor; a 1 BIG additive base would be
even more expensive because the weight fee is added on top.

It changes the whole fee curve, not just the minimum:

- Every non-exempt payment pays at least 1 BIG per transaction, plus the weight
  fee when the base is additive. Small micro-payments may no longer be
  economical, and a stablecoin-only user needs at least 1 BIG per transaction
  or a fee sponsor.
- A 1 BIG floor would dominate the weight fee until `weight > 1000 * 1,000,000 /
  feeRatePerKb`. With `feeRatePerKb = 1000`, the weight fee stays below 1 BIG
  until weight reaches 1,000,000 (roughly a 1 MB transaction). That means almost
  every allowed 1 MB transaction would pay the same 1 BIG as a small payment.
- An additive base prices every transaction from the first byte: even a small
  payment pays 1 BIG plus its weight fee. That is why the proposed additive base
  is 0.5 BIG, not 1 BIG.
- To keep large data priced proportionally, raise `feeRatePerKb` together with
  the base. For example, with `feeRatePerKb = 10,000`, the simplest 500-byte
  EC payment (weight 564) and simple ML-DSA-87 PQ payment (weight 12,089) both
  stay at exactly 0.5 BIG because their weights are inside the included
  13,000-weight allowance, while a 1 MB transaction pays about 10.37 BIG.
- The fiat cost depends on BIG market value. If 0.5 BIG is a meaningful amount,
  the base may block small payments; if BIG is very cheap, it may be a good
  spam floor. Do not set it without measuring BIG price and target payment size.
- It is a consensus parameter change: old wallets that attach 1000 units will
  be rejected, tests and fee estimators must change, and an existing production
  chain needs explicit operator approval and a fresh-genesis or coordinated
  upgrade plan.
- Fee pool totals scale up by 500x relative to the current 1000-unit default.
  Keep the per-epoch and per-transaction bounds and overflow checks before
  enabling it.

If "base fee" means an additive 1 BIG plus weight fee, every transaction pays
1 BIG on top of its weight fee. That is the model chosen for the current
proposal, but at 0.5 BIG rather than 1 BIG. A 1 BIG additive base would be
twice as expensive and is not recommended; use 0.5 BIG as the base and let the
weight fee price the extra resource use.

### 5.10 Rough daily fee estimate at 100 TPS

At a sustained 100 transactions per second:

```text
100 tx/s * 86,400 s/day = 8,640,000 transactions/day
```

Because 1 BIG = 1,000,000 smallest units, the daily fee in BIG is:

```text
daily BIG = 8.64 * feePerTransactionInSmallestUnits
```

Illustrative cases, assuming every transaction pays the same fee:

| Fee rule | Fee per tx | Daily gross fees | Annual gross fees |
|---|---|---|---|
| Current 1000-unit floor | 0.001 BIG | 8,640 BIG | 3,153,600 BIG |
| 0.5 BIG base, simplest EC or ML-DSA-87 PQ payment (weight <= 13,000 included) | 0.5 BIG | 4,320,000 BIG | 1,576,800,000 BIG |
| 1 BIG floor | 1 BIG | 8,640,000 BIG | 3,153,600,000 BIG |
| 500-unit weight with illustrative rate 2000 and one sigop (1128 units) | 0.001128 BIG | 9,745.92 BIG | 3,557,260.8 BIG |
| 500-unit weight with illustrative rate 10,000 and one sigop (5640 units) | 0.00564 BIG | 48,729.6 BIG | 17,786,304 BIG |
| 1 BIG floor plus additive weight fee (example rate 10,000) | about 1.00564 BIG | about 8,688,729.6 BIG | about 3,171,386,304 BIG |

These are gross fees paid into the validator reward pool, not profit, burn or
net yield. Actual totals depend on transaction weight, signatures, persistent
payloads, fee-rate choice, failed or rejected transactions and real TPS. If the
1 BIG floor dominates, the network collects roughly 8.64 million BIG per day at
100 TPS regardless of small variations in payment size.

### 5.11 Is 0.01 BIG a better floor?

This section compares fee floors only; the selected v1 schedule is a 0.5 BIG
base with the first 13,000 weight included and the weight fee charged only above
that allowance (5.13), so every row below would have the excess-weight fee
added if it were adopted.

0.01 BIG is 10,000 smallest units, which is 10x the current 1000-unit floor and
100x smaller than a 1 BIG floor. At 100 TPS it produces about 86,400 BIG/day
(31,536,000 BIG/year) of gross fees.

It is a better middle ground for usability than 1 BIG:

- small payments pay 0.01 BIG instead of 1 BIG, so micro-payments and
  stablecoin-only users need far less BIG or a smaller sponsor;
- the spam floor is still 10x today's fee;
- the weight curve starts charging above the floor much earlier. With
  `feeRatePerKb = 10,000`, a 500-byte one-signature payment (weight 564) pays
  the 0.01 BIG floor, while a 1 MB transaction pays about 10 BIG. With a 1 BIG
  floor and the same rate, almost all transactions under roughly 100,000 weight
  would still pay only 1 BIG, so large data would be under-priced relative to
  the floor;
- the fee pool is less extreme: 86,400 BIG/day versus 8,640,000 BIG/day at the
  1 BIG floor.

It is not automatically better for security. If 0.01 BIG is worth very little,
it may not deter cheap storage spam; if BIG is expensive, 0.01 BIG may still be
too high for micro-payments. The right choice is a fiat-denominated target,
checked against the measured BIG market value and the Phase 0 cost model, then
set with the weight rate together. Do not change the floor alone.

### 5.12 Fee scale versus the fixed 100 billion BIG supply

BIG has a fixed total supply of 100,000,000,000 BIG and validator rewards are
fee-only, so the base fee is the core of the validator security budget. At 100
TPS there are 3,153,600,000 transactions per year:

| Base fee per tx | Daily gross base fees | Annual gross base fees | Annual share of 100B supply |
|---|---|---|---|
| 0.001 BIG | 8,640 BIG | 3,153,600 BIG | 0.00315% |
| 0.01 BIG | 86,400 BIG | 31,536,000 BIG | 0.0315% |
| 0.03 BIG | 259,200 BIG | 94,608,000 BIG | 0.0946% |
| 0.1 BIG | 864,000 BIG | 315,360,000 BIG | 0.315% |
| 0.3 BIG | 2,592,000 BIG | 946,080,000 BIG | 0.946% |
| 0.5 BIG | 4,320,000 BIG | 1,576,800,000 BIG | 1.58% |
| 1 BIG | 8,640,000 BIG | 3,153,600,000 BIG | 3.15% |

These are the base-fee component only; the weight fee is added only for weight
above the included 13,000 allowance (5.13). They are gross transfers from fee
payers to the validator reward pool, not a burn. The percentage is therefore a
transfer share, not a supply reduction.
Validator yield depends on how much BIG is actually staked. If 20% of supply is
staked, annual fee yield from the base alone is roughly:

- 0.1 BIG base: 1.58% on staked BIG;
- 0.3 BIG base: 4.73%;
- 0.5 BIG base: 7.88%;
- 1 BIG base: 15.8%.

With 10% staked, the 0.1 to 1 BIG base yields are 3.15% to 31.5%; with 30%
staked, they are 1.05% to 10.5%.

A 0.1 BIG base gives only about 1.05% to 1.58% validator yield at 20% to 30%
staked, which is too low for a fee-only security budget. A 0.5 BIG base gives
about 5.26% at 30% staked and 7.88% at 20% staked, at the cost of transferring
1.58% of supply per year at 100 TPS. 1 BIG transfers 3.15% of supply per year
and is likely too expensive for ordinary payments.

Under the stated assumptions, 100B fixed supply, fee-only rewards, sustained
100 TPS and a 5% target yield on 30% staked, **0.5 BIG is the best base fee**.
The 5% target on 30B BIG staked requires 1.5B BIG/year, about 0.48 BIG per
transaction at 100 TPS, which 0.5 BIG covers. This is still not a promise of
security: actual TPS, staked share, validator operating cost and BIG market
value must be measured. If average TPS is 10 instead of 100, base revenue is
one tenth of the table.

Keep the 0.5 BIG base with its included 13,000 weight, and charge the weight
fee only for excess above it, so large data and many-signature transactions
pay more than a small payment while the simplest ML-DSA-87 PQ payment stays
exactly 0.5 BIG. If real traffic is much lower than 100 TPS, a fixed 0.5 BIG
base may need a future deterministic base adjustment or a reviewed fee
schedule, not a silent node setting.

### 5.13 Additive 0.5 BIG base plus excess-weight fee

A simplest one-payment transaction must pay exactly 0.5 BIG. To cover a normal
ML-DSA-87 PQ-signed payment without charging it extra, the base includes the
first 13,000 weight:

```text
includedWeight = 13000
chargeableWeight = max(0, weight(tx) - includedWeight)
requiredFee = 500000
            + ceil((chargeableWeight + 64 * extraOutputs) * feeRatePerKb / 1000)
```

500,000 units is 0.5 BIG. Every non-exempt transaction pays this base, weight
above 13,000 pays the weight fee, and extra outputs are always charged through
`64 * extraOutputs`. The simplest EC payment (weight 564) and the measured
simple ML-DSA-87 PQ payment (weight 12,089) both have zero chargeable weight
and one output, so both pay exactly 500,000 units (0.5 BIG) at any
`feeRatePerKb`.

A dual-suite ML-DSA-87 plus SLH-DSA-SHA2-256s payment has weight 71,746. It has
58,746 chargeable weight; at rate 10,000 that adds 587,460 units (0.58746 BIG),
for a total of 1.08746 BIG. This suite is intentionally not covered by the
13,000 allowance and pays the excess fee in v1.

A 10-output EC transaction with `extraOutputs = 9` has 576 output billable
weight even while its base weight stays under 13,000. At rate 10,000 that adds
5,760 units (0.00576 BIG), for a total of 505,760 units (0.50576 BIG). If its
canonical bytes also push weight above 13,000, the excess is charged too.

At 100 TPS of simplest payments, the base collects exactly 4,320,000 BIG/day
and 1,576,800,000 BIG/year (1.58% of 100B). All excess-weight and extra-output
fees are added above this. A 1 MB transaction with weight about 1,000,000 has
987,000 chargeable weight; at rate 10,000 its fee is 0.5 + 9.87 = 10.37 BIG.

This is the simplest design that satisfies both constraints: a default
ML-DSA-87 PQ payment pays exactly 0.5 BIG, and only transactions that exceed
one standard payment envelope or add outputs pay the extra fee. Dual-suite
SLH-DSA is intentionally not covered and pays above the base.

## 6. Storage protection

Fees must price storage in addition to bytes in flight.

### 6.1 Persistent versus transient

Classify transaction data before assigning weight:

| Data class | Storage expectation | Fee treatment |
|---|---|---|
| Ordinary transfer | UTXO add and spend; block bytes | bytes, extra-output processing, signature weight |
| Token transfer | UTXO token rows; may create policy state elsewhere | same plus token row and policy checks |
| `USERDATA` / `FILE` | Persistent payload and index rows | high per-byte data and state weight; per-block cap |
| Token creation | Token metadata and keys | base plus metadata/state weight; still capped |
| Order open/cancel | Order, matching and escrow rows | base plus order payload and state weight |
| Contract event | Receipts, code and logs | canonical bytes, persistent payload and sigop weight; EVM disabled in v1 |
| Stake, exit, slashing | Stake and bond rows | protocol fee rule plus bounded size |
| Bridge anchor/update | Anchor, proof and light-client rows | protocol fee rule, exact-shape exemption, hard caps |
| `BEACON` / reward | Protocol messages | exempt only for valid protocol shapes; bounded weight |

Do not charge a low flat fee for `FILE` or `USERDATA` and expect the database
to remain small.

### 6.2 One-time fee versus storage rent

Bitcoin-style fees are paid once, while blocks and state can be stored
forever. That is acceptable only if:

- block and state byte limits are bounded;
- persistent data has a high enough one-time weight;
- operators accept the retention policy for block history and state;
- large data is either discouraged, pruned by an explicitly defined policy or
  paid at a level that covers expected storage.

Storage rent, expiration or deletion refunds are a larger design change. They
affect UTXO ownership, wallet recovery, archival nodes and consensus state.
Keep them out of the first change unless the chain explicitly chooses bounded
state retention. If indefinite retention is required, a future storage
endowment or rent model needs a separate plan.

### 6.3 Database amplification

Serialized bytes undercount database cost. Each UTXO, index row, user-data
row, order row or contract receipt has row headers, indexes, WAL and backup
amplification. Calibrate persistent-byte weighting from measured database
growth per 1,000 transactions, not from payload length alone. Use conservative
multipliers and document expected disk growth per block.

## 7. EVM and execution units

The paid chains covered by this plan do not use EVM. V1 therefore has no EVM
gas mapping, no execution-unit term and `executionUnits = 0` for every
transaction. Keep EVM block types disabled through the chain allow-set. If EVM
is ever enabled on a future chain, that chain needs a separate fee design
before activation; do not let EVM consume free block space.

Native order, contract and policy validation is priced through canonical
bytes, persistent payload bytes, sigOps and hard block limits. Do not add a
wall-clock execution counter. If a deterministic native execution meter is
introduced later, add it in a new fee schedule version with tests.

## 8. Parameter and code shape

The chain needs a small, versioned, genesis-defined fee schedule, not a
collection of Spring properties. Suggested v1 shape:

```text
FeeSchedule {
  version
  enabled
  baseFee
  feeRatePerKb
  maxTxBytes
  maxTxPersistentBytes
  maxBlockBytes
  maxBlockPersistentBytes
  maxBlockWeight
}
```

The signature constant `64 * sigOps`, the extra-output constant
`64 * extraOutputs`, the fixed `includedWeight = 13000`, the persistent-byte
double count and `executionUnits = 0` are fixed constants of the v1 policy
version. They must be covered by the canonical policy version and parameter
hash along with the `FeeSchedule` fields, not supplied by node-local
properties. EVM is not part of v1. Changing any constant or adding an execution
unit is a new schedule version, not a node-local property. Do not reuse the
mutable `FeeService.baseFee` as a consensus input.

Implementation direction:

- `bigt-ai-core`: a pure `TransactionFeePolicy` or `FeeSchedule` class and
  canonical transaction weight calculation. `NetworkParameters` carries the
  schedule in the canonical parameter hash. Do not make wallet preferences
  consensus inputs.
- `bigt-ai-servercore`: replace the consensus role of the mutable `FeeService`
  with the pure policy. Use it in `MempoolService`, `ServiceBaseCheck`,
  `ConsensusHistoryPreflight`, `BlockSaveService` and `SlotService`.
- `bigt-ai-core/wallet`: fee estimation from the same policy; remove assumptions
  that `Coin.FEE_DEFAULT` is the entire fee.
- `bigt-ai-servercore/store`: account for persistent-byte weight and verify
  schema writes for persistent data classes.
- `l1-order-server`: order and native contract validation are priced by
  canonical bytes, persistent payload and sigops; keep EVM block types disabled
  on these chains.
- `layer0-server`: no production change without approval. Test the same policy
  on a test chain or fresh test genesis first.
- Remove or clearly mark `FeeService` as non-consensus if it remains as a
  diagnostic. Two fee models in the same JVM will drift.

### 8.1 Cross-client parity (Java and TypeScript)

The fee schedule is simple enough to port, but the current draft is not yet
robust across Java and TypeScript unless the following are a shared contract and
tested. There is no TS fee implementation or shared golden fee vector set in
this repository, and the existing `PQCrossPlatformCompatTest` is disabled with a
TODO.

- **Canonical transaction bytes must be byte-for-byte identical.** Define the
  complete wire layout: version, input/output VarInts and entries, lockTime,
  dataClassName bytes and length, data bytes, address bytes, memo UTF-8 bytes,
  dataSignature and version 2 PQ key/signature bundles. TS must use DataView or
  BigInt for little-endian uint32 and VarInt, not JS bitwise operators or
  `JSON.stringify` of a decoded object.
- **Fix or constrain `dataClassName` encoding.** Java writes
  `dataClassName.length()` (UTF-16 chars) but `dataClassName.getBytes()` with the
  platform default charset. TS must not guess a charset. Require ASCII known
  class names, or use an explicit UTF-8 byte-length rule in a new genesis, and
  add a non-ASCII negative test.
- **SigOps must match the Java definition.** `Transaction.getSigOpCount()`
  sums `Script.getSigOpCount` over both input and output scripts, counts
  multisig as 20, and ignores partial parse errors in a specific way. TS must
  port the script chunk parser and test malformed and multisig scripts.
- **Persistent-byte classification must be published.** TS cannot derive
  `persistentPayloadBytes` from JSON semantics. Share the exact data-class
  mapping and byte ranges, and expose the policy version with the estimator.
- **Use BigInt everywhere in TS.** Fee values, input/output sums, `feeSurplus`,
  `weight`, `feeRatePerKb`, `baseFee`, `feePool` and uint64 fields can exceed
  `Number.MAX_SAFE_INTEGER`. Use integer ceiling arithmetic and serialize BIG
  amounts as decimal strings or hex in APIs. Java uses BigInteger or bounded
  long; TS must not use `Math.ceil` or floating division.
- **Count wire outputs, not semantic payments.** `extraOutputs` is
  `max(0, outputCount - 1)` on the canonical output list, including change,
  token, escrow and protocol outputs. Both clients must count the same list.
- **Fee surplus classification must match.** Bigint input minus output,
  excluding declared escrow and bridge burn, must have one shared spec and
  vectors. Wallet change is a normal output and is not a protocol refund.
- **PQ signature size must match before signing.** The full PQ signature and
  key bundles affect `canonicalTxBytes`; ML-DSA-87 is 4,627 bytes and
  SLH-DSA-SHA2-256s is 29,792 bytes. A TS wallet must estimate the signed size
  or sign and re-check before broadcasting, never understate the fee. If a
  witness-discounted weight is chosen, both clients must use the same stripped
  encoding.
- **Version and parameter hash are part of the contract.** Java and TS must
  load the same versioned chain policy and reject a node or RPC response with a
  different policy version or hash. Compare fee-rate ordering by integer
  cross-multiplication, with a deterministic tie-break.
- **Golden vectors must run in both codebases.** Store raw transaction hex or
  bytes plus expected `canonicalTxBytes`, output count, sigOps, persistent
  bytes, weight, required fee and transaction/witness hash. Cover simple and
  dual PQ transactions, version 1 and 2, multiple outputs, all persistent data
  classes, weight 13000/13001 boundaries, max-size and overflow cases, fee-free
  chains and malformed scripts. Include the measured 12,089-weight ML-DSA-87
  vector and the 71,746-weight dual-suite vector.

If TypeScript is only a wallet, a mismatch causes rejected or overpaid
transactions. If TypeScript also validates or indexes blocks, the same mismatch
is a consensus divergence.

### 8.2 Authoritative Java fee calculation fallback

The fee calculator must have one authoritative implementation in Java, used by
consensus and exposed to TypeScript clients. TypeScript must first match it with
the shared golden vectors in 8.1. If a TS wallet cannot reproduce the exact Java
result, it must use the server fee endpoint instead of guessing.

Proposed server endpoint:

```text
POST /fee/calculate
body: { rawTxHex, policyVersion }
response: {
  policyVersion, policyHash,
  canonicalTxBytes, outputCount, extraOutputs,
  sigOps, persistentPayloadBytes,
  weight, includedWeight, chargeableWeight, extraOutputWeight, billableWeight,
  baseFee, feeRatePerKb, requiredFee, breakdown
}
```

The endpoint calls the same pure Java `TransactionFeePolicy` used by mempool
and block validation, parses raw canonical transaction bytes, and rejects
non-canonical or malformed input. It must not use node-local fee properties or
the mutable `FeeService`. A response with a different policy version or hash is
a hard error for the wallet.

Rules for TypeScript clients:

- Use the server `requiredFee` for preflight and display, and mark any local TS
  estimate as advisory when it differs.
- Before signing, estimate with the fixed PQ signature sizes or a server
  template call; after signing, call `/fee/calculate` with the raw signed bytes
  and rebuild or adjust the change/fee output if the result differs.
- Never broadcast a transaction whose fee is below the server Java result.
- The server endpoint is authoritative for fee calculation but does not replace
  consensus validation. A TS validator or indexer must still implement the
  shared policy and golden vectors; it cannot call the endpoint for block
  validation.
- Log and test every Java/TS disagreement as a release blocker.

## 9. Rollout and consensus constraints

Fee validation changes which blocks are accepted. It is a consensus change,
not a mempool tweak.

- The chain has no activation-epoch escape hatch for consensus fixes. Do not
  add a hidden legacy path that lets old and new fee rules coexist on one
  production chain.
- A production change requires explicit operator approval, one image for every
  node, and a fresh-genesis or separately approved coordinated upgrade design.
  Agent work stops at a verified tree, tests and a written procedure.
- L0 production remains untouched until that approval. L1-order can prototype
  with a dedicated test chain or fresh test genesis.
- Fee-free chains such as `L1-SOCIAL` must remain fee-free by explicit chain
  configuration.
- Wallet and RPC compatibility: old wallets that pay `defaultFee` only must be
  updated before a chain starts using weight fees. Otherwise ordinary small
  payments may be rejected once the required base plus weight exceeds the old
  floor.
- Do not silently change `MAX_DEFAULT_BLOCK_SIZE` or `MAX_TX_BYTES` in the same
  step without separate review and rollout planning.

## 10. Phased delivery

| Phase | Work | Consensus change | Exit criteria |
|---|---|---|---|
| 0. Measure | Profile transaction classes, bytes, persistent bytes, sigops, outputs, DB growth, CPU cost, mempool backlog and current fees | No | Baseline report and simple two-number calibration (`baseFee`, `feeRatePerKb`) |
| 1. Policy and tooling | Add pure weight/fee policy, wallet estimator, required-fee error and metrics; keep consensus flat fee | No | Unit and property tests; estimator matches policy; no producer/verifier divergence |
| 2. Mempool market | Fee-rate admission, eviction and highest-fee-rate selection; no CPFP/RBF in v1 | Mempool only | Low-fee spam evicted; high-fee transactions win; policy checks unchanged |
| 3. Consensus weight fee | Per-transaction weight fee, block byte/persistent-byte/weight ceilings, batch parity, exemption audit and fee-pool overflow bound | Yes, test chain or approved fresh genesis | Every node agrees on fee and weight; no producer shortcut; L0 negative tests pass |
| 4. Persistent data alignment | Persistent-byte classification, large-data caps, storage growth monitoring and fee calibration | Yes if consensus parameters change | Large persistent data is priced and capped; no EVM block types enabled |
| 5. Optional future work | Dynamic base fee, CPFP/RBF, storage rent or fee split | Yes, separate proposal | Only after real congestion, usage data, security and economic review |

Recommendation: stop before Phase 3 until the operator explicitly approves the
consensus change. The first deliverable is Phase 0 measurements and a pure
policy tested without changing block acceptance on any running chain.

## 11. Tests

Consensus and policy tests:

- weight is deterministic from canonical serialization, persistent bytes,
  sigops and output count;
- a simplest EC payment of weight 564 and ML-DSA-87 PQ payment of weight 12,089
  each pay exactly 0.5 BIG at any fee rate;
- weight 13,000 pays exactly 0.5 BIG, and weight 13,001 starts charging above
  it;
- the dual-suite PQ example pays excess weight and the 10-output example pays
  576 output weight even below 13,000;
- Java and TypeScript golden vectors match raw bytes, weight, required fee and
  transaction/witness hash, including PQ and non-ASCII negative cases;
- the Java `/fee/calculate` endpoint returns the same breakdown as the pure
  policy and rejects malformed or non-canonical raw transactions;
- fee is monotonic in canonical bytes, persistent bytes, sigops and outputs;
- the first output has no extra-output charge, and each additional output adds
  64 weight, including change outputs;
- zero, minimum, maximum, overflow and truncation cases;
- large `USERDATA`, `FILE`, token metadata, order and contract payloads pay
  materially more than a small transfer;
- a fee cannot be paid by escrow, bridge burn, coinbase, reward or another
  transaction;
- each non-exempt transaction in a batch pays its own fee;
- exactly shaped protocol exemptions remain free, and adding an ordinary
  transfer to an exempt block makes that transfer pay;
- block byte, persistent-byte, weight and sigop ceilings are checked by the
  producer and by every verifier;
- `defaultFee = 0` chains remain fully fee-free;
- fee pool equals the sum of collected fee surplus, with bounded overflow;
- a reorg or alternate branch cannot change fee acceptance between nodes.

Mempool and wallet tests:

- low fee-rate transaction rejected below the required fee;
- full mempool evicts lowest fee rate first and never evicts a parent needed by
  a selected child;
- block builder selects highest fee-rate order subject to block and policy
  limits;
- fee estimator produces a fee accepted by the node and never understates the
  required weight fee;
- stablecoin, order, contract and bridge policy checks still run on high-fee
  transactions;
- token-only wallet shows the BIG fee requirement or an explicit sponsor.

Storage and performance tests:

- measure database growth for batches of each data class before and after;
- benchmark signature verification and block validation for worst-case weight;
- verify database indexes and WAL do not exceed the chosen per-block caps;
- test the largest allowed transaction and block on the smallest supported
  validator.

## 12. Risks and simplified decisions

Decisions still needed before coding:

1. Apply the first consensus change to L0 production, L1-order only, or both?
   L0 needs explicit operator approval and a fresh-genesis plan.
2. What are `baseFee` and `feeRatePerKb` after measuring real validator
   cost and BIG price? Start from the proposed 0.5 BIG base with the included
   13,000 weight and calibrate the weight rate; freeze the allowance from the
   measured standard wallet transaction. Do not keep the current 1000-unit
   default by assumption.
3. Should the consensus block ceiling remain 20 MiB or align with the 2 MiB
   batch practice? This is a separate high-risk consensus decision.
4. Is one-time storage pricing enough for v1, with hard caps, or is a later
   storage-rent design required? Do not mix rent into v1.
5. Keep all fees in the existing validator epoch pool, or later design a burn
   or treasury split? Keep the pool in v1.
6. Confirm EVM block types are disabled on the paid chains; any future EVM fee
   design is a separate proposal.
7. Which protocol messages are strictly fee-exempt and what are their hard
   caps?
8. How is a fee schedule changed later: genesis only or a separately designed
   governance rule?
9. What is the overflow bound for `SlotData.feePool` and per-epoch fees?

Not part of v1: dynamic base fee, CPFP, RBF, fee burn, storage rent, fee-asset
change and variable per-validator tips. Each needs a separate proposal after
real usage data.

Main risks:

- **Consensus divergence:** a node-local rate, mutable `baseFee`, differing
  serialization size or producer shortcut makes two nodes accept different
  blocks.
- **Cross-client divergence:** Java and TypeScript disagree on canonical bytes,
  sigOps, persistent bytes, PQ signature encoding or integer precision. Use
  shared golden vectors and BigInt before a wallet or validator relies on the
  fee.
- **Complexity regression:** adding more weight terms or dynamic parameters
  before basic usage is measured makes fees unpredictable and hard to audit.
  Keep the formula at four inputs and two chain numbers.
- **Overpaying and exclusion:** even with a base fee, a high `feeRatePerKb` or
  base could hurt large normal transactions or small payments; calibrate with
  real data and show the fee before signing.
- **Storage underpricing:** one-time fee may still be too low for indefinite
  disk growth; cap data aggressively and measure.
- **Token-only users:** stablecoin holders may have no BIG for fees; provide a
  funded sponsor or wallet BIG reserve, not a silent failure.
- **Economic change:** fee burn, redistribution or high minimum fees affects
  validator revenue and BIG supply; keep separate from the first fee fix.
- **Test churn:** many fixtures use `Coin.FEE_DEFAULT`; update them to the
  policy or chain parameter rather than silently keeping node-local defaults.

## 13. Robustness and economic assessment

**Robustness: good for v1 basic abuse protection, but not proven yet.**

The simple weight formula covers the main abuse vectors:

- large bytes and persistent payloads pay more and hit per-block caps;
- many signatures pay more through `64 * sigOps` and sigop caps;
- multiple payment outputs pay more through `64 * extraOutputs` and byte growth;
- the mempool can reject and evict low fee-rate spam;
- protocol exemptions are exact-shaped and capped;
- fee arithmetic is integer-based, bounded and paid only in BIG.

It is not automatically robust. These gaps must be closed before activation:

1. **Per-transaction fee enforcement.** The current fee gate is block-level and
   the batch producer path has shortcuts. If one paying transaction can cover a
   batch, the whole model leaks. Per-transaction enforcement and producer/peer
   parity are mandatory.
2. **Native validation cost without execution metering.** With no EVM and no
   execution units, native order, prediction, contract and bridge proof checks
   must be measured. If a low-byte transaction can consume high CPU, add a
   fixed per-block-type weight or a hard cap; do not use wall-clock time.
3. **Consensus block ceiling.** The 20 MiB consensus ceiling is much larger
   than the 2 MiB production batch. Until those are aligned, a malicious
   producer can force expensive 20 MiB validation on peers. Choose the ceiling
   deliberately and price it conservatively.
4. **Stuck transactions.** Simple fee-rate ordering with no replacement and no
   child-pays-for-parent means a low-fee transaction can remain stuck while
   blocks are full. Either add a minimal opt-in fee bump later or document the
   resubmission/eviction path and wallet behaviour clearly.
5. **Storage lifetime.** One-time fees plus hard caps limit growth but do not
   create a dedicated perpetual storage fund. Future validators still pay
   indefinite disk cost. Decide whether bounded retention or a later storage
   endowment is required.
6. **Fee schedule overflow and bounds.** `SlotData.feePool` is a `long`. Bound
   per-epoch fees, per-transaction fees and weight before activation.

**Economics: acceptable shape, not yet calibrated.**

The model is fair in structure:

- small ordinary payments within the 13,000 included weight pay exactly 0.5 BIG;
- large data and many-signature transactions pay for their extra resources;
- overpayment is handled by the wallet as a normal BIG change output; the
  protocol does not refund surplus left in the fee;
- fees go to all validators through the epoch pool, not to a hidden operator;
- protocol messages needed for consensus are exempt and capped, not paid by
  users through arbitrary hidden waivers.

Economic risks remain:

1. **Fee level is unknown until measured.** `baseFee` and `feeRatePerKb`
   must be set from validator CPU, bandwidth, database growth and BIG market
   value. If too low, spam is still cheap; if too high, ordinary payments and
   small users are excluded.
2. **BIG price volatility.** A static BIG fee means the real resource price
   changes when BIG price changes. v1 is predictable, but it needs periodic
   review or a future deterministic adjustment design.
3. **Proposer incentive.** Fees go to the shared epoch pool rather than the
   block producer. That is fair across validators, but it gives a producer less
   direct incentive to maximize fee-rate ordering. The node should still order
   by fee rate, and the network should monitor whether blocks fill in fee-rate
   order.
4. **Token-only users.** Stablecoin users may hold no BIG. A fee sponsor solves
   UX but creates a sponsor policy and liquidity decision. Document who pays,
   how the sponsor is repaid and what happens if sponsorship stops.
5. **Long-term storage.** One-time storage fees are simple and fair for current
   block production, but they are not a perpetual storage endowment. Keep hard
   caps conservative and revisit if archival cost becomes material.
6. **No dynamic congestion fee.** Static fees avoid complexity and sudden fee
   spikes, but users may overpay during quiet periods or underpay in a surge.
   Fee-rate ordering handles priority; revisit a deterministic base fee only
   after real congestion data.

Verdict: **good simple v1 foundation, conditional on measurement, per-tx
enforcement, block-ceiling review and a small fee-bump plan.** Do not describe
it as economically final until Phase 0 data and operator approval exist.

## 14. Recommendation

Adopt a **simple Bitcoin-style weight fee** first:

1. Keep BIG as the fee asset and the existing validator fee-pool distribution.
2. Use one weight: canonical bytes + persistent bytes + 64 * sigops. Charge
   extra outputs separately as `64 * extraOutputs` outside the included
   allowance. There is no execution-unit term in v1; keep EVM block types
   disabled.
3. Charge `baseFee + ceil((max(0, weight - 13000) + 64 * extraOutputs) *
   feeRatePerKb / 1000)`, with `baseFee` proposed at 0.5 BIG and the first
   13,000 weight included. The simplest EC and ML-DSA-87 PQ payments pay exactly
   0.5 BIG; dual-suite PQ, large data and multiple outputs pay more above it.
4. Add only five simple ceilings: transaction bytes, transaction persistent
   bytes, block bytes, block persistent bytes and block weight. Keep sigop
   caps.
5. Order the mempool by fee rate, with simple highest-fee-rate selection and
   low-fee eviction. No CPFP, RBF, dynamic base fee or fee burn in v1.
6. Require every non-exempt transaction to pay its own fee, including inside
   batch blocks, and remove producer/verifier shortcuts.
7. Keep protocol exemptions exact-shaped and capped.
8. Make the wallet compute and show one network fee, return BIG change and
   provide a fee sponsor path for token-only users.

Do not combine this with block-size reduction, fee burn, storage rent, fee
asset change or token economics in one step. Each is a separate consensus or
economic decision.
