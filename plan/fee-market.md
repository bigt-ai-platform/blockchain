# Resource-Weighted Transaction Fees and Fee Market

Status: **Draft design only. No code or consensus change in this document.**
Production L0 fee changes require explicit operator approval, one coordinated
image, and a fresh-genesis or formally designed upgrade plan. Do not run
production scripts from agent work.

## 1. Goal

Replace the current flat per-transaction fee with a deterministic fee that
prices the resources a transaction consumes:

- serialized block bytes and network bandwidth;
- persistent block, UTXO, state and index storage;
- signature and script verification cost;
- native execution work and EVM execution work;
- mempool and block inclusion priority.

The fee must protect the chain from cheap storage filling, oversized
transactions, free or low-fee spam, expensive signature verification, and
block-production CPU or memory attacks. It should behave like a Bitcoin-style
fee market for block space, with resource dimensions so a large or expensive
transaction pays more than a small payment.

This is not a plan to make fees a token sale or to change BIG's monetary policy.
Fees remain denominated in BIG and are paid through the native BIG
input-minus-output surplus unless a future approved design changes that.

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
| EVM path | `EVMTxProcessor` charges `gasPrice * gasLimit` in EVM world state and refunds unused gas | This is contract-state accounting, not a native BIG validator fee. It needs its own alignment decision |

Existing review notes already identify related risks:

- `plan/l0-mempool-payment-consensus-review.md` L5 and M4: the fee gate is per
  block rather than per transaction, and producer batch shortcuts can skip
  checks. Verify current status before changing anything.
- `plan/l0-mempool-payment-consensus-review.md` L8: fee accounting is
  accumulated and used in tests but must be reconciled with the epoch reward
  path.
- `FeeService` is disconnected from consensus and should not be treated as a
  working EIP-1559 implementation.
- The mempool has a count cap and FIFO queues but no fee-rate ordering,
  fee-based eviction, or package-aware ancestor selection.

## 3. Threat model and what must be protected

Attack or misuse cases:

1. **Large byte spam.** Many 1 MiB transactions or many small transactions fill
   blocks and the database because the fee is flat.
2. **Cheap persistent state.** `USERDATA`, `FILE`, token metadata, order,
   contract, anchor, vault and EVM state rows grow the database and indexes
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

### 5.1 Resource weight

Define one deterministic integer weight for every transaction. Do not use
wall-clock timing, node load or database latency in consensus. Use only fields
that every node derives identically from the transaction and chain state.

```text
weight(tx) =
    W_BASE
  + W_BYTE  * canonicalSerializedBytes(tx)
  + W_DATA  * dataPayloadBytes(tx)
  + W_IO    * (inputCount + outputCount)
  + W_SIGOP * sigOpCount(tx)
  + W_STATE * persistentStateBytes(tx)
  + W_EXEC  * deterministicExecutionUnits(tx)
```

All constants are non-negative integers defined in the chain fee schedule. The
serialization used for weight must be the canonical transaction encoding, not
the cached mutation-size field.

Initial weight terms:

- `W_BASE`: fixed per-transaction overhead, prevents zero-weight dust.
- `W_BYTE`: covers block storage, P2P relay and block propagation.
- `W_DATA`: covers arbitrary `data`, memo, user-data, file, token metadata and
  contract payload bytes. Payload bytes get a larger weight than ordinary
  serialized bytes because they are stored and indexed.
- `W_IO`: covers UTXO lookup, input scripts, output inserts and index writes.
- `W_SIGOP`: covers script signature verification. PQ signatures are much
  larger and more expensive than small hashes, so signature operations need
  meaningful weight.
- `W_STATE`: covers persistent rows created or updated, not just transaction
  bytes: UTXO entries, token rows, order rows, userdata rows, anchor or vault
  rows, stake rows, contract receipts and EVM code or storage. This is the key
  storage-protection term.
- `W_EXEC`: covers deterministic native execution where a bounded unit exists,
  such as matched order work or EVM gas. If no safe deterministic unit exists,
  use a conservative class weight and a hard cap rather than timing.

The actual constants must be calibrated from measurements in Phase 0. They are
chain parameters, not node properties.

### 5.2 Fee formula

Fee is still the BIG surplus of a transaction:

```text
rawBigSurplus = sum(BIG inputs) - sum(BIG outputs)
nonFeeBigBurn = declared order/contract escrow + bridge burn
feeSurplus = max(0, rawBigSurplus - nonFeeBigBurn)

weightFee = ceil(weight(tx) * minFeeRate / WEIGHT_UNIT)
requiredFee = max(minFeeFloor, weightFee)
```

`minFeeRate` is in BIG minor units per `WEIGHT_UNIT` weight. `minFeeFloor` can
retain the existing `defaultFee` value for small ordinary payments, but it is
not the only fee. A transaction above the weight threshold must pay the larger
weight fee.

Rules:

- Fee is paid in BIG, as a surplus of BIG inputs over outputs. A token transfer
  with no BIG input cannot pay the fee and must include a BIG fee input.
- Escrow and bridge burns are never counted as fee revenue. Preserve the
  existing `declaredBigEscrow` and `BridgeBurnFeePolicy` separation.
- All arithmetic uses `BigInteger` until the final bounded value. Check for
  overflow and reject a weight or fee overflow before accepting a block.
- A transaction cannot pay less than its required fee by splitting into
  several inputs or by attaching a fee in a separate transaction. Each
  non-exempt transaction pays its own fee; one payer cannot cover a batch.
- On a `defaultFee = 0` fee-free chain, the schedule is explicitly disabled and
  transactions are zero-fee as today, for example `L1-SOCIAL`. Do not
  accidentally apply a paid-chain floor to a fee-free chain.

### 5.3 Block and transaction resource ceilings

Fees do not replace hard ceilings. Without ceilings, a very cheap fee rate can
still consume unbounded disk and CPU.

Add consensus chain parameters for:

```text
maxTxBytes
maxTxWeight
maxTxDataBytes
maxBlockBytes
maxBlockWeight
maxBlockDataBytes
maxStateBytesPerBlock
maxBlockSigOps
maxExecutedSigOps
```

Use the existing 20 MiB block limit as a safety ceiling only after confirming
the expected validator hardware. The public network's current batch policy
(250 transactions and 2 MiB) is much smaller and is partly node-configurable.
The long-term consensus ceiling should be aligned with the smallest supported
validator, not set to the largest test configuration.

At minimum:

- every transaction has a weight and data-byte cap;
- every block has a total weight, data-byte and state-byte cap;
- signature and executed-sigop caps remain;
- `USERDATA`, `FILE`, order, contract and EVM payloads have per-transaction and
  per-block data caps, not just a 1 MiB transaction limit;
- a batch block cannot exceed the same ceiling as a non-batch block;
- the producer and every verifier enforce the same ceilings and fee rule.

Changing any consensus ceiling is a consensus change. Do not make the cap a
node-local property if two nodes could disagree on a block.

### 5.4 Mempool and block selection

Make the mempool a fee-rate market:

1. Reject transactions below `minRelayFeeRate` and `minFeeFloor`.
2. Store a derived fee rate: `feeSurplus / weight` using integer comparison.
3. When the mempool is full, evict the lowest fee-rate transactions first,
   after respecting dependency packages.
4. When a block or batch is built, select highest fee-rate packages first,
   subject to block weight, data, sigop and per-type constraints. Preserve
   parent-before-child order when a child pays a parent's fee (CPFP).
5. Add fee-based replacement only if the dapp/wallet needs it. RBF must require
   a higher fee rate and an explicit opt-in flag; do not silently replace a
   confirmed or non-opt-in payment.
6. Expose fee-rate estimation from the node or wallet using the same
   deterministic weight function.
7. Preserve per-token batch grouping and policy checks. A high-fee transaction
   must not bypass stablecoin or contract policy.

Do not put a mutable `baseFee` in a Spring singleton. If a dynamic base fee is
added later, it must be a deterministic chain state derived from previous block
weight and be identical on every node and every branch.

### 5.5 Fee distribution and accounting

For the first version keep the existing distribution model:

- fees are paid in BIG to the epoch validator reward pool;
- escrow and bridge burns are excluded;
- the fee pool is recomputed deterministically from confirmed blocks;
- no new burn or treasury split is introduced.

Changing fee distribution or burning the base fee is an economic and monetary
policy decision. It needs a separate proposal, clearly bounded totals and
consensus compatibility. Do not combine a fee-market change with a supply
change.

`SlotData.feePool` is currently a `long`. Cap total per-epoch fees or define a
bounded value so a fee spike cannot truncate the pool. If a future fee scale
needs wider values, change the wire field only as a separate planned consensus
change.

### 5.6 Protocol fee exemptions

Keep exemptions narrow and explicit. A protocol action is exempt only if the
block has the exact authorized shape and the handler verifies its authorization.
Never inspect only a data class name.

Expected exempt or specially handled paths to audit:

- epoch-start beacon rewards and reward transactions;
- stake, exit and slashing protocol messages;
- cross-chain anchors, peg-in/peg-out, bridge light-client updates and
  bridge-related vault spends;
- bridge burn amounts themselves, which are collateral, not fees;
- order opening and contract events with declared BIG escrow, where only the
  attached fee is revenue;
- input-less protocol mints, which must still have size, weight and block caps.

An exempt block gets no free extra transactions. A block carrying a fee-exempt
message plus an ordinary transfer must charge the ordinary transfer. Add tests
for every exemption shape.

## 6. Storage protection

Fees must price storage in addition to bytes in flight.

### 6.1 Persistent versus transient

Classify transaction data before assigning weight:

| Data class | Storage expectation | Fee treatment |
|---|---|---|
| Ordinary transfer | UTXO add and spend; block bytes | bytes, inputs/outputs, signature weight |
| Token transfer | UTXO token rows; may create policy state elsewhere | same plus token row and policy checks |
| `USERDATA` / `FILE` | Persistent payload and index rows | high per-byte data and state weight; per-block cap |
| Token creation | Token metadata and keys | base plus metadata/state weight; still capped |
| Order open/cancel | Order, matching and escrow rows | base plus order payload and state weight |
| Contract event / EVM | Receipts, code, storage and logs | EVM gas plus state weight; separate integration decision |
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
amplification. Calibrate `W_STATE` from measured database growth per 1,000
transactions, not from payload length alone. Use conservative multipliers and
document expected disk growth per block.

## 7. EVM and contract execution

The EVM path charges internal gas in EVM state, but the native block fee is a
separate BIG fee. Decide one of:

1. Treat EVM gas as the execution weight and map `gasUsed` into native
   transaction weight, collecting the resulting BIG fee in the normal fee pool.
2. Keep EVM gas as contract-level accounting and add a native base weight plus
   data state weight for every EVM transaction.
3. Run the EVM on a separately priced contract layer with its own fee rules and
   expose the fee explicitly.

Do not count the same gas twice or let an EVM transaction pay only an internal
token fee while consuming free native block production and storage. Add a
mismatch test: EVM deployment/call with low internal gas and large code or
storage must still pay native weight and meet block limits.

## 8. Parameter and code shape

The chain needs a versioned, genesis-defined fee schedule, not a collection of
Spring properties. Suggested shape:

```text
FeeSchedule {
  version
  enabled
  defaultFeeFloor
  weightUnit
  minFeeRate
  W_BASE, W_BYTE, W_DATA, W_IO, W_SIGOP, W_STATE, W_EXEC
  maxTxBytes, maxTxWeight, maxTxDataBytes
  maxBlockBytes, maxBlockWeight, maxBlockDataBytes, maxStateBytesPerBlock
  maxBlockSigOps, maxExecutedSigOps
  exemptProtocolTypes[]
}
```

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
- `bigt-ai-servercore/store`: account for state-row weight and verify schema
  writes for persistent data classes.
- `l1-order-server` and `l1-contract-server`: order, contract and EVM paths
  must declare deterministic execution and state units; do not leave them
  outside the fee policy.
- `layer0-server`: no production change without approval. Deploy the same
  policy in test or a new genesis only after the cross-chain and L0/L1 boundary
  tests pass.
- Remove or clearly mark `FeeService` as non-consensus if it remains as a
  diagnostic. Two fee models in the same JVM will drift.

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
  payments may be rejected once weight exceeds the floor.
- Do not silently change `MAX_DEFAULT_BLOCK_SIZE` or `MAX_TX_BYTES` in the same
  step without separate review and rollout planning.

## 10. Phased delivery

| Phase | Work | Consensus change | Exit criteria |
|---|---|---|---|
| 0. Measure | Profile transaction classes, serialized sizes, sigops, DB growth, CPU verification cost, mempool backlog and current fee distribution | No | Baseline report per data class; calibrated weight candidates; storage-growth per 1,000 transactions |
| 1. Policy and tooling | Add pure weight/fee policy, fee estimator, tests and metrics; keep consensus flat fee | No | Unit and property tests for weight/fee; estimator matches policy; no producer/verifier divergence |
| 2. Mempool market | Fee-rate admission, eviction, selection, package handling and RBF beyond consensus floor | Mempool only | High-fee package wins; low-fee spam evicted; no policy bypass; deterministic block choice |
| 3. Consensus weight fee | Per-transaction weight fee, block weight/data/state ceilings, batch parity, exemption audit, fee pool wire cap | Yes, test chain or approved fresh genesis | Old and new blocks have explicit acceptance rules; all nodes agree; L0 negative tests pass |
| 4. Storage and EVM alignment | Data-class caps, state weight calibration, EVM gas/native fee mapping, storage growth monitoring | Yes if consensus parameters change | Large data costs more; EVM cannot bypass native fee; per-block DB growth bounded |
| 5. Optional dynamic base fee | Deterministic base fee from block utilization, priority tip, distribution decision | Yes, separate proposal | Strong congestion tests; no node-local state; economic and security review |

Recommendation: stop before Phase 3 until the operator explicitly approves the
consensus change. The first deliverable should be Phase 0 measurements and a
pure policy that can be tested without altering block acceptance on any running
chain.

## 11. Tests

Consensus and policy tests:

- weight is deterministic from canonical serialization and chain state;
- fee is monotonic in bytes, data bytes, inputs, outputs, sigops, state bytes
  and execution units;
- zero, minimum, maximum, overflow and truncation cases;
- large `USERDATA`, `FILE`, token metadata, order, contract and EVM payloads
  pay materially more than a small transfer;
- a fee cannot be paid by escrow, bridge burn, coinbase, reward or another
  transaction;
- each non-exempt transaction in a batch pays its own fee;
- exactly shaped protocol exemptions remain free, and adding an ordinary
  transfer to an exempt block makes that transfer pay;
- block weight, data-byte, state-byte and sigop ceilings are checked by the
  producer and by every verifier;
- `defaultFee = 0` chains remain fully fee-free;
- fee pool equals the sum of collected fee surplus, with bounded overflow;
- a reorg or alternate branch cannot change fee acceptance between nodes.

Mempool and wallet tests:

- low fee-rate transaction rejected below relay minimum;
- full mempool evicts lowest fee rate first;
- block builder selects highest fee-rate packages and preserves parent-child
  order;
- RBF requires higher fee rate and explicit opt-in;
- fee estimator produces a fee accepted by the node and never understates the
  required weight fee;
- stablecoin, order, contract and bridge policy checks still run on high-fee
  transactions.

Storage and performance tests:

- measure database growth for batches of each data class before and after;
- benchmark signature verification and block validation for worst-case weight;
- verify database indexes and WAL do not exceed the chosen per-block caps;
- test the largest allowed transaction and block on the smallest supported
  validator.

## 12. Risks and open decisions

Open decisions before coding:

1. Should the first consensus change apply to L0 production, L1-order only, or
   both? L0 needs explicit operator approval and a fresh-genesis plan.
2. What are the target fees for small payments, large data, contract/EVM work
   and bridge messages? Calibrate against BIG price and validator cost.
3. Is the initial block ceiling still 20 MiB, or should the consensus ceiling
   align with the 2 MiB batch practice? Changing it is a separate high-risk
   consensus change.
4. One-time storage fee only, or a later storage rent or endowment model?
5. Fee distribution: all to the validator epoch pool, a base-fee burn, or a
   protocol treasury split?
6. Should EVM gas be mapped into native weight or remain contract-level
   accounting?
7. Is CPFP and RBF required in the first fee market, or only fee-rate ordering
   and eviction?
8. Which protocol messages are strictly fee-exempt, and what is the hard cap
   on each?
9. How is a fee schedule changed later? Genesis only, governed parameter
   change with a separately designed consensus rule, or off-chain coordination?
10. What is the bounds policy for `SlotData.feePool` and per-epoch fees?

Main risks:

- **Consensus divergence:** a node-local rate, mutable `baseFee`, differing
  serialization size or producer shortcut makes two nodes accept different
  blocks.
- **Overpaying and exclusion:** fee spikes could hurt small payments and
  stablecoin users; need an estimator, clear mempool metrics and perhaps
  low-priority transaction lanes.
- **Storage underpricing:** one-time fee may still be too low for indefinite
  disk growth; cap data aggressively and measure.
- **Mempool starvation:** fee-rate ordering can break parent-child or
  order-dependent transactions if package handling is wrong.
- **Economic change:** fee burn, redistribution or high minimum fees affects
  validator revenue and BIG supply; keep separate from the first fee fix.
- **Test churn:** many fixtures use `Coin.FEE_DEFAULT`; update them to a policy
  or chain parameter rather than silently keeping node-local defaults.

## 13. Recommendation

Adopt a **Bitcoin-style resource-weighted fee** first, not a full EIP-1559
rewrite:

1. Keep BIG as the fee asset and keep the existing fee-pool reward model.
2. Price serialized bytes, payload data, inputs/outputs, sigops and persistent
   state bytes, with calibrated integer weights.
3. Add hard per-transaction and per-block weight, data and state-byte ceilings.
4. Make the mempool fee-rate aware with eviction and package-aware selection.
5. Require each non-exempt transaction to pay its own fee, including inside
   batch blocks, and remove producer/verifier shortcuts.
6. Keep protocol exemptions narrow, exact-shaped and capped.
7. Add an optional deterministic base fee only later, after measuring real
   congestion and storage growth.

Do not combine this with a block-size change, fee burn, storage rent or token
economics change in the same step. Each one is a separate consensus or economic
decision.
