# Order money as BigInteger: amounts and price (ORDER)

**Status:** implemented; enabled at an agreed ORDER chainlength.
**Scope:** `bigt-ai-core` (wire + records + math), `bigt-ai-servercore` (matching + store), `l1-order-server` (validation, activation gate).

## Model

| Field | Type | Wire (v3) | DB (ORDER) |
|---|---|---|---|
| `offerValue`, `targetValue`, quantities, match quantity, aggregate volume | `BigInteger`, `1 .. 2^256-1` | exactly 32 unsigned big-endian bytes | `numeric(78,0)` |
| `price` (scaled rate) | `BigInteger`, `1 .. 2^256-1` | exactly 32 unsigned big-endian bytes | `numeric(78,0)` |
| Decimals, timestamps, indices | `long`/`int` | unchanged | unchanged |

One bound, `OrderLimits.isValid`, is used by **both** the mempool validator
(`OrderTransactionValidator`) and block validation (`OrderValidationSupport`).

## Wire: `OrderOpenInfo` v3

- Version 3 writes `targetValue`, `price` and `offerValue` as fixed 32-byte
  unsigned big-endian fields (`writeUint256`/`readUint256`). Serializing a value
  above `2^256-1` fails loudly; decoding 32 bytes is always in range.
- **v1/v2 decoding and settlement are preserved** (long fields). Only v3 is new.
- **Activation:** v3 is valid only at/above
  `NetworkParameters.moneyFormatChainlength`
  (`OrderMatchL1Params.MONEY_FORMAT_ACTIVATION_CHAINLENGTH`). The gate is in
  `OrderOpenHandler.checkPreConfirm`, i.e. before confirmation records spends,
  so a v3 order confirmed below the agreed height is invalid on every node.
  Below the height, v1/v2 orders keep working.

## Escrow coverage

An order must be backed by its stated limit price, not just by "declared offer
equals the burned funds". At open, `OrderValidationSupport.coversLimitPrice`
applies the settlement rounding to the side that holds money:

- **BUY** escrows base, so `offerValue >= floor(price * targetValue / 10^scale)`.
  Without this a partial fill can drive the remaining escrow below zero.
- **SELL** escrows tokens; `targetValue` is the expected base at the stated
  limit, not funds. The limit price is the executable guarantee, so the
  expectation may not exceed what that limit can yield:
  `targetValue <= floor(price * offerValue / 10^scale)`. A seller demanding more
  than its own limit produces is rejected as inconsistent. Below that bound the
  target is informational.

A sell's target is therefore **not** a funded total minimum. A total minimum is
not implementable with integer units and truncation across independent buyers:
one buyer of 2 units at price 15/scale 1 escrows `floor(30/10) = 3`, but two
1-unit buyers escrow `floor(15/10) + floor(15/10) = 2`; paying 3 would create a
unit nobody funded. Settlement pays the rounded per-fill proceeds (the limit
price is the guarantee), and `OrderFill` tracks the actual proceeds: a better
execution clamps the expectation at zero, a split leaves a positive expectation
that is not a debt, and a completed sell is removed regardless.

As defence in depth, fill application (`OrderFill.apply`, used by
`ServiceBaseOrder.processIncomingBuy/Sell`) computes every remaining
offer/target and throws rather than storing a negative remainder; the whole
matching aborts before the payout transaction is built.

**A fill that moves no base value is not settled.** Price and quantity can both
be positive while the rounded base leg is zero — the scale is larger than
`price * quantity`. Settling such a fill would hand the seller's tokens to the
buyer for nothing. The check is made by the order book **before it mutates
either side**: `OrderBook.enter(..., FillPolicy)` passes a policy built from
`OrderMath.movesBase` down to `PriceLevel.match`, which leaves a rejected
resting order untouched and continues with the next order/price level. A later,
larger incoming order can therefore trade the same resting quantity (a 2-unit
ask at tick 5 survives a 1-unit bid and is fully bought by a 2-unit bid).
Skipping after the book had already reduced the order is not acceptable: it
silently removes the seller's ability to fill. The rule uses only the execution
price/quantity and the settlement scale, so confirmation and virtual payout
generation agree, and only payable matches reach `processOrderBook`

**A price-improved fill splits by rounded difference.** The buyer's escrow is
debited the rounded limit cost; the seller receives the rounded execution cost;
the improvement is `limitDebit - executionCost`, not a separately rounded price
gap. With scale 1, quantity 1, bid 20 and execution 15 the debit 2 becomes 1
for the seller and 1 for the buyer (rounding the gap alone gives 0 and loses a
unit). `OrderMath.buyFill` owns this split.

**A completed bid refunds its remaining base escrow.** A bid escrows at its
limit price; when fills execute at a better price (or per-fill truncation
leaves dust), the buyer is owed the difference. `OrderFill` returns that
remainder as `refund`, and `ServiceBaseOrder` pays it to the beneficiary in the
same settlement when the bought quantity reaches zero. Without this the excess
was removed with the order and lost — independently of rounding.

## Deterministic settlement set

A beacon ranks at most 40 referenced blocks on an ORDER chain, by **block hash
only** — a stable order over the immutable reward payload, never a mutable
evaluation value and never a per-comparison database query.

An order-open block settles only when the value that funds it was confirmed by
an **earlier** beacon. `SettlementReferences.select` walks the order's input
dependencies: every source block must have `confirmed = true` with a reward
chainlength strictly lower than this beacon's. A funding block that is merely
referenced by the same beacon, or that is still unconfirmed, defers the order —
it stays unconfirmed and a later beacon retries it once the funding block has
confirmed. There are no funding "companions" and no companion cap: a deferred
order requires no extra slots, so shared funding cannot exhaust a budget.

The same rule applies to **TRANSFER** blocks, because a transfer is exactly what
an order spends as funding. A transfer is deferred until its own sources were
confirmed by an earlier beacon. This closes the case where T confirms while its
pending source U is later vetoed: T never becomes a confirmed anchor for a value
the chain rejected. A transaction spending another transaction of the same block
does not make the block depend on itself.

This is deliberately stricter than settling an order and its funding together.
Virtual payout generation runs during solidification (`calculateBlockOrderMatchingResult`),
while the referenced blocks are confirmed and their pre-confirm vetoes run
later in `ServiceVerifyReward`. If the order depended on one of those blocks, a
veto in between would invalidate a payout that was already written. Requiring
earlier confirmation removes that window: virtual generation, confirmation and
reversal all read the same funding state because none of the funding blocks is
settled by this beacon.

A veto anywhere in the chain therefore also defers the order: a vetoed block is
never confirmed, so it can never be an "earlier confirmed" source, and a child
cannot be confirmed while its parent is missing. As a backstop to the selector's
deferral, `StablecoinTransferHandler.checkPreConfirm` on an ORDER chain also
vetoes a transfer that spends a block already marked vetoed (`solid < 0`). The
handler uses the stable veto flag rather than "source confirmed", so it does not
depend on the confirmation order of same-height siblings; a pending source is
deferred by selection, not permanently vetoed. `OrderFundingSupport.spendsVetoedFunding` additionally walks
the funding chain transitively (stopping at confirmed blocks, which are now
accepted anchors by that rule) and is the single predicate used by
`OrderOpenHandler.checkPreConfirm` and the matcher, so both reach the same
verdict for legacy rows too.

The rule is bound to the **chain parameters** (`NetworkParameters.
orderSettlementChain()`, true for `OrderMatchL1Params`/`OrderMatchL1TestParams`,
false for L0), not to a process-wide handler registry: two Spring contexts in
one JVM cannot select the wrong rule. With it false,
`SettlementReferences.selectOldest` keeps the historical insertion-time order
and the matcher keeps the full reference set, so an L1 change cannot decide
which ordinary L0 blocks confirm. `SettlementReferences.select` is called by
**both** `ServiceVerifyReward` (what confirmation confirms) and
`ServiceBaseOrder` (what the matcher and virtual payout generation see), with
the same effective beacon chainlength.

Confirmation derives and records the **final accepted set** before
solidification can materialise virtual payout outputs, and uses the same set for
`confirmBlocksSorted`. Virtual payout generation and order matching therefore
cannot run a second, divergent selection after the conflict check removed a
reference. The set is persisted per beacon in `pos_state`
(`recordSettlementReferences`), so a rollback after the in-memory context is
gone recovers the original decision instead of recomputing against mutated
funding heights. On an ORDER chain the reorg unwind also processes the newest
beacon first, undoing a later settlement before the funding it depends on.

The set is derived from the post-conflict candidates, but per-block pre-confirm
handlers still run inside `confirmBlocksSorted`. The production veto branch
calls `settlementReferenceVetoed`, which removes the block from the in-memory
set and rewrites the persisted record, so the saved membership is the
**post-veto** settlement outcome, not the candidate list. (The callback is wired
in `confirmBlockTransactionWithType`, not only in tests.) Matching and prediction also check
`solid < 0` as defence in depth; prediction refuses to apply a result that
references a vetoed or unaccepted event (its inputs are not spent and no
position/payout is written) and skips already-confirmed events so their
original height stays.

A truncated persisted record (`length % 32 != 0`) is rejected instead of being
decoded into a smaller valid-looking set; rollback retries rather than using a
silently reduced settlement.

Undoing a fill also restores the `matchinglast` ticker: its previous surviving
fill for the affected pair is put back, or the ticker row is removed when the
rolled-back fill was the only one. Otherwise history and the latest-price API
disagree.

Unconfirmation of a prediction beacon undoes the result keyed by
`beaconHash:contractid`: it marks the result unconfirmed and its reward height
`-1`, and restores the predecessor's spent flag only when that result is the
recorded spender. If an event or a cancellation's original event cannot be
read, rollback fails with a retryable `MissingDependencyException` instead of
silently skipping that contract. Prediction participates in the enclosing beacon transaction
when one is already open (`isDatabaseBatchWrite`), so it never commits the
order/prediction/settlement writes early; only a standalone caller opens and
owns its batch.

A contract/prediction event that the selector deferred is therefore not
executed, and a historical event is not re-confirmed. A missing block row throws
`MissingDependencyException` (retry the beacon) instead of re-ranking.

Confirmation can still drop a block already confirmed by an earlier reward after
its spent-input check. The matcher applies the equivalent final decision at the
order level: a referenced order-open block is never re-admitted if its order is
already resting (carried by the previous beacon) or its original row was spent
by an **earlier** beacon. A row spent by the beacon currently being undone is
still processed — unconfirmation regenerates that beacon's match to restore it.
That is the only removal confirmation performs here — fresh blocks
(chainlength <= 0) stay — and both facts are written only by a beacon's own
matching, so they are identical during virtual payout generation and during
confirmation.

Rollback also clears the persisted settlement directly: before regenerating the
beacon's match, `OrderMatchingConfirmation` calls
`clearOrderSettlementBySpender(beacon)` so every order row that beacon marked
spent becomes unspent (by beacon hash). A rollback therefore does not depend on
the recomputed match reproducing the same spent set, and the recomputed payout
hash matches the original so the beacon's trade events are removed.

## Prediction settlement

Confirmation records the spend of every accepted event independently of the
engine, so an event is only safe to accept if its state transition actually
happened. `applyEvent` now reports success; when a value-moving action cannot
take effect (a split competing for vault stock that is already gone, a merge of
an incomplete set, a late vote, a repeated create, a redeem before a final
outcome), every net burn of that event is paid back to its authenticated
beneficiary in the same payout transaction. The losing split therefore keeps its
collateral instead of silently losing it. `PredictionEngineTest` covers two
valid splits competing for the last shares.

A tied staked vote now refunds every participant: both bonds and every voter
stake. Previously the tie branch returned only the proposer/challenger bonds, so
voters whose stakes created the tie lost their collateral with no outcome to
redeem. A tied vote is a void market, so all stakes are returned rather than
burned.

A cancellation must be signed by the target event's owner. The authorization
bytes are committed in the cancellation payload
(`ContractEventCancelInfo`: target hash, signer public key, SignatureBundle over
`authorizationHash(target)`), so the transaction hash and block Merkle root
commit to the exact bytes the consensus pre-confirm verifies.
`dataSignature` is excluded from the transaction hash and is not used for the
decision; the wallet writes the same committed fields. A cancelled funded event
is kept in the execution set as an internal `cancel-refund` event, so the input
that confirmation still spends returns its net burns to the owner instead of
disappearing with the suppressed action.

A cancellation that settles before its target is not forgotten: `collect`
consults the persisted `contracteventcancel` rows for each referenced event and
honours only cancels whose block evaluation is confirmed, not vetoed, and was
confirmed at/after the hardening activation height. The height rule is the
upgrade/replay decision: a pre-activation cancellation does not carry forward
(an upgraded store has no row for it, and a replayed store ignores it), so the
two databases cannot refund one node and execute on the other. The committed
authorization is re-checked from the cancel block, so an old unauthenticated
cancel cannot acquire new authority. A rolled-back cancellation is unconfirmed
and no longer suppresses the target.
`insertContractEventCancel` now writes the `contracteventcancel` table (it had
written `ordercancel`, so the lookup table was always empty), and confirming a
cancel through the prediction path ensures the mapping exists even without a
separate connect pass.

Each hardened prediction payout transaction commits to its contract id in
`data` (`PredictionPayout`), which is part of `Transaction.getHash()`. Two
markets that refund the same amount of the same token to the same owner in one
beacon therefore still produce distinct payout hashes and distinct UTXO
outpoints. Memo is not used because it is excluded from the hash; below
activation the payout hash is unchanged for replay.

Every value-moving event, including `create` (which escrows outcome tokens),
must be authorized by its beneficiary. A create without a verified refund
destination is rejected before confirmation. As a second line of defence the
engine leaves any event it refuses out of the result's referenced set, so
confirmation does not spend that event's input; a cancelled unauthenticated
create therefore keeps its tokens with the sender.

`ContractEventCancelInfo` parses its committed signer key and signature with a
bounded reader that rejects a declared length above the protocol cap or above
the remaining payload before allocating. This runs during ordinary block
connection, including below activation.

A persisted confirmed cancellation whose block body is unavailable is not
treated as unauthorized. `collect` throws a retryable
`MissingDependencyException`; only a readable cancellation receives an
authorization verdict. A node that has the body and one that does not therefore
cannot execute versus refund the same target.

Malformed or missing prediction action JSON is rejected by the event
pre-confirm before the generic confirmation queues its input spend. The executor
cannot apply (or refund) an event whose JSON it cannot parse; a DB test drives
`confirmBlocksSorted` and asserts the original funding outpoints stay unspent.

A hardened `create` must name a committee whose members have usable payout
destinations. Resolver identity and payout destination are separate: `committee`
stores the authenticating PQ addresses and the optional `committeePayout`
parallel list maps each identity to a Base58 payout address. A PQ member can
therefore sign its resolution event (the beneficiary must equal its PQ address)
while its slash share is paid to the configured Base58 destination. A PQ
identity without a payout entry is still rejected at create because a
never-active resolver has no reversible script.

For markets created before the mapping rule, hardened `executeContract` resolves
each committee member's destination through `recoverPayoutScript` before
deciding whether a share is payable. A resolver who voted before activation is
paid from its historical script; only a destination with no script and no
Base58 form is burned. The dispute split pays the configured destination, and
the two-of-three attendance case still settles. Destination mapping and recovery
are gated by the confirming beacon's hardening height: a pre-activation replay
uses the resolver identity and the historical payout/checkpoint bytes.

`recoverPayoutScript` distinguishes a completed search from missing history. A
missing predecessor checkpoint, unreadable result, missing referenced event
body, or scan-limit exhaustion throws `MissingDependencyException` instead of
returning "no destination". Only reaching the history root with no match means
the resolver has no recoverable script.

Base58 payout destinations must be P2PKH. `isBase58Address` checks the encoded
version rather than letting `Address.fromBase58` substitute the ordinary
header; P2SH is rejected at hardened market creation and payout construction,
so a script-hash address can never silently become a P2PKH output. The
historical fallback below activation is unchanged.

All of these prediction rules are behind the existing hardening activation
height (`NetworkParameters.isHardeningActive(beacon chainlength)`), which is the
agreed boundary for prediction consensus changes: below it the historical
result (drop a cancelled event, refund no failed action, refund only bonds on a
tie, auto-invalidate regardless of a pending quorum) is preserved exactly. The
checked-in L1 height stays at `Long.MAX_VALUE` so an unset value cannot alter a
mixed-version or historical replay; a prod-test genesis reset can set it to `0`,
or an existing chain sets the agreed rollout height.

Liveness resolves a `PENDING` quorum first, at its dispute deadline, and only
auto-invalidates a market that never reached quorum. Previously a quiet market
that reached quorum could finalize its voted outcome before the auto-invalid
deadline but become invalid when first touched after it, depending only on when
the next event arrived.

Rollback of a prediction beacon retries when a cancellation's target block
cannot be read. It also releases the event/cancel blocks this beacon itself
confirmed (matched by beacon chainlength) and their input spends, so the same
references can be replayed. The shared `unconfirm` propagates the L1-specific
`L1RollbackDependencyException` while preserving L0's historical tolerance of a
plain `MissingDependencyException`.

An ORDER rollback that hits a missing cancellation target/owner after clearing
the beacon's spend records wraps it in `L1RollbackDependencyException`. The
shared unwind therefore aborts and retries instead of reporting success with
spend flags cleared and trade history still applied. L0 does not use this
extension and keeps its historical swallow behaviour. The scheduled
parallel-branch reconciler now runs its adoption in an owned database batch
when the caller has none, so the same failure aborts atomically instead of
leaving the cleared spends committed; an enclosing sync transaction is left to
its owner.

## Admission and surviving orders

A newly referenced order is admitted **before** it enters `sortedNewOrders` or
`toBeSpentOrders`: `ServiceBaseOrder.newOrderAdmissible` applies the format gate
and the shared policy decision to the block, so a vetoed open is never carried
into the next beacon (where a later policy change could match or refund it). An
already-funded resting order that later becomes frozen is different: it stays in
`remainingOrders` (escrow retained, not refunded) but is kept out of the book.

A referenced **cancellation** is admitted the same way: the matcher calls
`StablecoinPolicySupport.orderCancelEligible`, the same predicate as
`OrderCancelHandler.checkPreConfirm`, over every transaction in the cancel
block. A cancellation vetoed by policy is not applied, so the order and its
escrow stay intact instead of being refunded by the matcher.

An inputless cancellation can confirm while its funded order is deferred. When
that order is finally admitted, the matcher also consults persisted
`ordercancel` rows for the newly admitted order hashes and applies every cancel
whose block is confirmed, not vetoed, and itself confirmed at/after activation.
The order is therefore cancelled and refunded in the beacon where it settles
instead of resting and trading. This remembered-cancel rule is gated by the
ORDER hardening height and the order-settlement chain: below activation the
historical matcher result is preserved, and L0 is unchanged.

The matcher applies the same authorization verdict as the pre-confirm
**before** building the virtual payout, through the shared
`OrderCancelAuthorization` helper. A cancellation the confirmation will veto is
skipped, so no refund outpoint is written; the order stays available. A missing
target order/owner is a retryable dependency in both paths, so the matcher and
confirmation cannot disagree. The regression test asserts both the absent
refund and the surviving order.

ORDER cancellation authorization has the same committed/historical split as
prediction. The wallet writes the legacy `dataSignature` over the transaction
hash **and** a committed owner authorization in `OrderCancelInfo` data
(`authorizationHash(orderBlockHash)`). Full validation no longer inspects the
uncommitted signature at all; the shared verdict chooses the legacy rule below
activation and the committed rule at/above it. Above activation a committed-only
block is valid; below activation the legacy signature is required, preserving
old-validator acceptance.

Funding eligibility is checked **once**, at admission/confirmation, while the
funding UTXOs exist. A resting order's per-beacon verdict is payout-only
(`orderPayoutEligible`: pause on both tokens + the beneficiary), reading policy
state and never the order block or its spent inputs. Cleanup that prunes spent
UTXOs therefore cannot change the verdict — previously a pruned node silently
skipped the missing input and matched an order a retaining node froze.

Policy height: the matcher uses the same effective beacon height as
confirmation, `max(RewardInfo.getChainlength(), stored reward chainlength)`, so a
pause or list update falling between the two values cannot produce opposite
verdicts.

## One eligibility decision

Confirmation and matching call the same
`StablecoinPolicySupport.orderOpenEligible`, which checks **every transaction in
the order block** (funding input owners and outputs, including a sibling
transaction or a token outside the declared pair), the **pause flag** on both
declared tokens independently of address membership (a paused target never moves
in the funding transaction), and the **beneficiary's** own eligibility
(deny-final across both address encodings). The v1 offer token is derived from
the burned funds when the payload omits it, so confirmation and matching resolve
the same token. A rejected open yields neither a payout nor a remaining order.
A block whose history is missing is a dependency to fetch/retry, not an
ineligible order.

## Matching

- `OrderBook` keys prices in `Object2ObjectRBTreeMap<BigInteger, PriceLevel>`
  (reverse for bids, natural for asks). Orders at the same price stay in one
  `PriceLevel` list, so time priority is unchanged. Matching traverses levels
  lazily in price order through the entry-set iterator and removes exhausted
  levels there; rebuilding the book does not copy the whole opposite side.
- `Order`, `PriceLevel`, events and `MatchResult` carry BigInteger quantities
  and prices.
- `OrderMath.matchedValue(price, amount, scale)` computes
  `price * amount / 10^scale` entirely in BigInteger (scale is
  `BigInteger.TEN.pow(decimals)`), truncating the remainder — the historical
  rounding rule — so a token scale larger than long arithmetic allows works.

## Storage (ORDER only)

- ORDER creates `orders`/`matching`/`matchinglast`/`matchinglastday`/
  `matchingdaily` money columns as `numeric(78,0)`; L0 and other chains keep
  `bigint` (`money()` in `PostgreSQLFullBlockStore` selects by chain id).
- `ensureMoneyColumns()` widens existing ORDER columns idempotently on store
  open and is a no-op on L0 — L0 tables are never migrated.
- The monthly ticker query no longer casts `sum(executedquantity)::bigint` (an
  aggregate volume can exceed any single order's maximum) or
  `round(avg(price))::bigint`; both are read as numeric → BigInteger.

## API and display

Order amounts **and** prices serialize as decimal strings
(`OrderRecord`, `MatchResult`, `MatchLastdayResult`, `AVGMatchResult`), so a JS
`BigInt` client is exact.

`MonetaryFormat.format(BigInteger, ...)` computes `10^(decimals-shift)` in
BigInteger. An 18-decimal quote with the six-place price shift needs 10^24,
which the old signed-long power of ten could not hold, so `Wallet.getLastPrice`
could throw even though the trade itself was representable.

## Verification

`OrderMoneyDbTest` (PostgreSQL, skipped without a server):
- persists the acceptance case: price 10^20, quantity 10^20, scale 6, quote
  escrow 10^34 (both price and quantity exceed `Long.MAX_VALUE`, the escrow fits
  uint256, and `price*quantity/scale` is exact); re-reads it exactly, partially
  fills it, cancels the rest, and replays the same fill from the re-read row —
  identical fill, cancel, payout and payout digest;
- the same escrow minus one unit is rejected by `coversLimitPrice`;
- an overfunded bid (cost + 1) fully fills: `OrderFill` refunds the unit and
  `filled cost + refund == escrowed`, so no unit disappears; a partial fill
  leaves exactly the unspent escrow (refunded on cancel);
- `OrderMathTest` proves the price-improved split (debit 2 → seller 1 + buyer 1,
  and `executionCost + improvement == limitDebit` at 10^20/10^20/10^6);
- `SellSettlementRoundingTest` documents why a sell total minimum cannot be
  funded across independent buyers, and `OrderFillTest` proves the expectation
  tracks actual proceeds (split remainder is not a debt, better execution clamps
  at zero);
- `OrderOpenEligibilityTest` proves the shared decision rejects a denylisted
  funding owner, a denylisted beneficiary with a clean funder, a policy movement
  in a **sibling transaction with a clean transaction zero**, and a paused target
  token that never moves, accepts a clean governed pair, and shows payout
  eligibility needs no block;
- `SettlementReferencesTest` proves the subset is bounded to 40, independent of
  input iteration order, that exactly the 40 smallest eligible hashes settle
  while the 41st waits, that 40 deferred orders (each spending a distinct real
  output of the transfer) do NOT starve the transfer that funds them (it gets a
  slot) and that after it confirms the next beacon selects all 40 orders it
  backs, that a transfer with a pending source is deferred until the source
  confirms, that an input-bearing CROSSTANGLE block is covered (the rule is
  generic, not a type whitelist), that a stablecoin-policy block with a pending
  BIG fee input is deferred, that an inputless issuance stays eligible, that a
  re-referenced confirmed funding block is not selected again (its original
  height is preserved across replay), that an order funded by confirmed history
  is settled, that a funding block confirmed by the **same** beacon defers the
  order (the virtual-payout/confirmation race), that an unconfirmed or vetoed
  funding block defers it, and that the L0 insertion-time path is still
  different and intact;
- `StablecoinTransferFundingTest` proves the ORDER-chain handler vetoes a
  transfer on a vetoed source (the backstop); a pending source is not vetoed
  there because selection defers it until it confirms;
- `OrderFillValueTest` proves a fill that rounds its base leg to zero is not
  settled and, in the reviewer's 2/1/2 scenario, does not consume the ask: the
  later 2-unit bid buys both units;
- `OrderBookBigIntegerTest` proves multi-level matches traverse in price order
  and leave untouched levels resting;
- `OrderFundingSupportTest` proves a veto on `U` reaches an order funded through
  unconfirmed transfer `T`, while a confirmed block is an accepted anchor;
- `OrderValidationSupportTest` proves a sell target above the limit's yield is
  rejected while one at or below it is accepted, and that the shared ORDER
  cancellation verdict uses the legacy signature below activation and the
  committed payload at/above it (committed-only is valid above, not below),
  with a missing target owner retryable in both;
- `OrderMatchingConfirmationTest` proves that a missing ORDER dependency after
  the beacon's spend records were cleared aborts the unwind with the L1
  retryable exception instead of reporting partial success;
- `OrderSettlementAdmissionTest` proves a beacon referencing both an already
  settled order and a fresh one admits only the fresh order, an already resting
  order is never re-read or re-added, a spent order is not credited twice, a
  genuinely new order is admitted, a pre-confirm veto is not matched, the
  persisted set is amended by a veto and rejects a truncated record;
- `PredictionRollbackTest` proves unconfirmation unconfirms the result keyed by
  beacon/contract and restores the predecessor only when this result spent it;
- `OrderBeaconRestartDbTest` (PostgreSQL) is the acceptance sequence: confirm a
  fill whose price, quantity and payout all exceed `Long.MAX_VALUE`, derive the
  accepted set with the production selector, close/reopen the store (all
  in-memory settlement context lost), unconfirm, and reconfirm. It compares each
  payout outpoint by exact value, recipient script and spendability, the payout
  transaction hash, the `matching` trade-event rows and the restored
  `matchinglast` ticker, the restored/refilled order rows, and the prediction
  result plus predecessor spend. It also pins that rollback deletes trade events
  by the exact hex tx hash (the store used to double-encode it); a second case
  proves a cancellation confirmed while its order was deferred cancels and
  refunds the order when it finally settles, and that a legacy-only local
  cancellation is vetoed by the hardened pre-confirm, writes no refund and
  leaves the order available; the PostgreSQL case also proves a failed owned
  batch restores a cleared order spend flag and spender;
- `OrderCancelInfoTest` proves the committed cancellation payload round-trips,
  the legacy target-only payload parses, and an oversized declared key length is
  rejected before allocation;
- `SettlementVetoConfirmationTest` drives the real `confirmBlocksSorted` veto
  branch and proves the persisted set loses the vetoed block;
- `PredictionRollbackTest` also proves a missing event and a missing
  cancellation target fail rollback with the L1-specific retryable dependency
  instead of silently succeeding;
- `SettlementVetoConfirmationTest` proves `unconfirm` propagates that
  L1-specific dependency while still tolerating a plain missing dependency for
  L0/historical unwinds;
- `PredictionEngineTest` proves an unfillable split refunds its collateral, a
  tied vote with equal voter stakes refunds every stake, a market with a quorum
  finalizes its voted outcome even when first touched after the auto-invalid
  deadline, an unequal merge or invalid-market redemption is refused and every
  burned outcome token is returned instead of silently paying only the minimum,
  a two-of-three PQ resolver committee reaches PENDING while paying
  its configured payout addresses, a pre-activation replay ignores the
  configured payout mapping and keeps the resolver identity as the payout key,
  and a dispute split skips a committee member with no payout destination;
- `PredictionEventAuthenticationTest` proves a cancellation is accepted only
  when the target event's owner signed the committed payload (a tampered
  `dataSignature` does not change the decision, and the old uncommitted format
  is rejected), that a cancelled funded split returns its collateral, that a
  cancellation settled in an earlier beacon still suppresses a deferred
  target, that a pre-activation cancellation and an uncommitted persisted
  cancellation do not acquire authority, that a missing confirmed cancellation
  body defers settlement retryably, that an unauthenticated create is rejected,
  that malformed action JSON is vetoed before its funding is spent, that a
  create naming a PQ committee member without a payout script is rejected, a
  PQ resolver identity with a configured payout destination is admitted, the
  committee payout recovery uses that destination, a missing historical body
  or predecessor is retryable rather than "no destination", a pruned spent
  signing output is retryable instead of an unpayable destination, a configured
  Base58 P2PKH destination is paid without walking history, a committee payout
  is recovered from the persistent contract-event index using the event block's
  canonical confirmed evaluation (not the event-row flag, which prediction
  confirmation leaves false), the never-active member's negative result is only
  authoritative after a completed scan, a different starting checkpoint does
  not reuse it, a rolled-back event is no longer canonical evidence, a P2SH
  payout address is rejected while P2PKH produces the configured script, and
  payout hashes commit to the contract id under activation while the legacy
  hash is unchanged; multi-transaction prediction blocks are rejected;
- `OrderValidationSupportTest` rejects multi-transaction ORDER_OPEN and
  ORDER_CANCEL blocks, which otherwise validate tx zero but connect only one
  order;
- `OrderSettlementAdmissionTest` proves the matcher applies the same
  singleton/activation shape check before selecting an order, so a block that
  crossed activation writes no fill or refund;
- Full and formal handler contexts now receive the block's authoritative reward
  chainlength when it is known locally; when it is not, the height-dependent
  singleton decision is deferred to hardened pre-confirm instead of guessing
  from DAG height;
- `OrderBeaconRestartDbTest` also proves the persisted payout outpoint is absent
  for that vetoed multi-transaction order block;
- `BlockSaveServiceBatchShapeTest` drains two ORDER_OPEN and two prediction
  events through `batchBlocksFromMempool` and proves each action is emitted in
  its own block, so batching can no longer combine different beneficiaries. It
  also exercises persisted `BatchBlock` rows and proves their type and funding
  outpoint survive, while an L0 parameter set keeps the historical consolidated
  composition. A failed singleton save retains the original row so the next
  consolidation pass still sees the action;
- `BlockServiceSingleQueueTest` proves an ORDER submission enters only the
  durable persisted batch queue, so it survives a restart and does not depend
  on the independently configurable micro-batcher; L0 keeps its historical
  mempool+persisted path;
- `OrderBeaconRestartDbTest` (PostgreSQL) proves an owned branch adoption that
  unwinds the old ORDER beacon and then fails to reconnect its winner aborts
  the batch: the order spend/spender, the trade ticker and the confirmed head
  are all restored, so a retry does not start from a partially unwound chain.
  The same failure inside an already-owned batch (the connect path, whose
  `saveChainConnected` owner aborts) restores the same state. A missing DAG
  parent is also covered: it must report `DEFERRED` (not an adoption), leave
  the head, order spend and ticker untouched, and skip abandoned-branch
  checkpoint cleanup. The new outcome-aware checkpoint cleanup is ORDER-only;
  L0 keeps its historical reconcile/connect behaviour. A connect-path
  reconnect abort is translated to `MissingDependencyException` when the winner
  is still valid, so `processChainConnected` retains it, and to a quarantining
  non-retryable failure when an invalid block was identified. A readable
  referenced block whose own prerequisite is missing is covered explicitly: it
  must restore the old head and remain retryable, never reach
  `ghost.rejectBlock`; this retry classification is ORDER-only and L0 keeps its
  historical boundary. The failed-reconnect case also proves that transactions
  from the abandoned branch are not re-submitted to the pending pool until an
  adoption commits, and same-slot/same-height supersession uses the same
  post-commit deferral. Re-admission now reports whether it was admitted, so a
  transaction already sealed on the winning branch is not relabelled MEMPOOL;
- `AnchorWatcherService` now distinguishes an observed L0 anchor from an
  adopted one: on ORDER chains it uses the outcome-aware owned adoption path,
  checks the confirmed reward hash at the anchor chainlength, and saves/advances
  the anchor height only after that hash is canonical. A deferred, missing-head,
  failed reconnect, or same-height sibling leaves the anchor unsaved so the next
  watcher pass retries. The watcher also always polls L0 for newer anchors even
  when the saved anchor height is at/above the local tip, and its fetch floor is
  the latest CONFIRMED row (never a locally observed/posted row). After
  adoption the revalidated L0 record is upserted by (chain,height), replacing a
  local same-height row even when its hash differs;
- `PredictionCancelDbTest` (PostgreSQL) drives the full beacon confirmation
  path: a correctly authorized cancellation and its funded split refund the
  owner, the virtual refund and the original funding outpoint are asserted
  before rollback, after rollback (refund unconfirmed, funding restored) and
  after replay (same payout hash, both spend states restored). It also connects
  the event through the real event index, confirms it through prediction
  confirmation (leaving the event-row confirmed flag false) and proves payout
  recovery resolves it from the block's canonical evaluation, while rollback
  makes it non-canonical; a second case
  settles the cancellation in beacon N and the target in beacon N+1, proving
  the persisted cancellation still suppresses a create that would otherwise
  initialize the market; a third cancels a create whose beneficiary did not
  sign the event transaction and proves both funding legs stay unspent;
- `ContractEventCancelInfoTest` proves the committed payload round-trips, the
  legacy target-only payload still parses, and an oversized or overlong
  declared field is rejected before allocation;
- full validation rejects a zero offer independently of the fee/rounding path;
- accepts `2^256-1` and rejects `2^256`, zero and negatives through the shared
  bound;
- proves an old-bigint ORDER database is widened on open while an L0 database
  stays `bigint` through the startup migration;
- checks the money-format height gate.

## Cap note

The cap is `2^256-1` per field, matching the fixed 32-byte wire field. If the
requirement is instead "any valid UTXO amount may be traded", the cap (and the
32-byte field) must be revisited — a UTXO `Coin` is an unbounded BigInteger.
The Java type is not the constraint; the agreed wire width is.
