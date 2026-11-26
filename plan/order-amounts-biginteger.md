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
evaluation value and never a per-comparison database query. It then takes the
selected order-open block's unconfirmed funding blocks with it: an order may
consume an output created by a referenced block that would otherwise fall
outside the ranked 40, so `SettlementReferences.select` pulls that block into
the settled set. The set is capped at 40 ranked blocks plus at most 40 funding
companions; if no room remains, the order-open block is deferred (left
unconfirmed) and retried by a later beacon, by which time the funding block has
confirmed. `SettlementReferences.select` is called by **both**
`ServiceVerifyReward` (what confirmation confirms) and `ServiceBaseOrder` (what
the matcher and virtual payout generation see), so an order can no longer be
matched and paid while its funding block sits outside the confirmed set, and
two nodes with different arrival order settle the same set. A missing block row
throws `MissingDependencyException` (retry the beacon) instead of re-ranking.

The rule is bound to the **chain parameters** (`NetworkParameters.
orderSettlementChain()`, true for `OrderMatchL1Params`/`OrderMatchL1TestParams`,
false for L0), not to a process-wide handler registry: two Spring contexts in
one JVM cannot select the wrong rule. With it false,
`SettlementReferences.selectOldest` keeps the historical insertion-time order
and the matcher keeps the full reference set, so an L1 change cannot decide
which ordinary L0 blocks confirm.

The settled set is dependency-closed for ORDER blocks. A selected order's
funding block that is in the reference set is pulled in (at most 40 companions);
a funding block outside the set must be **already confirmed**, otherwise the
order is deferred. After any removal the closure is re-applied transitively, so
a child is never returned after its funding block was removed, and an
unconfirmed dependent is left unconfirmed for a later beacon rather than
settled unfunded. A funding companion that is itself vetoed during confirmation
(`solid < 0`) is rejected by `OrderOpenHandler.checkPreConfirm`, so the
dependent order does not settle against a value the chain rejected.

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
  `PriceLevel` list, so time priority is unchanged.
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
  input iteration order, that exactly the 40 smallest hashes settle while the
  41st waits, that repeated selection yields the same payout inputs, that an
  order's in-set funding block settles with it, that an already-confirmed
  out-of-set funding block is accepted, that an unconfirmed out-of-set funding
  block defers the order, and that the L0 insertion-time path is still
  different and intact;
- `OrderValidationSupportTest` proves a sell target above the limit's yield is
  rejected while one at or below it is accepted;
- `OrderSettlementAdmissionTest` proves a beacon referencing both an already
  settled order and a fresh one admits only the fresh order, an already resting
  order is never re-read or re-added, a spent order is not credited twice, and a
  genuinely new order is admitted;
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
