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
requires the base side to cover `floor(price * quantity / 10^scale)` with the
settlement rounding (BUY: escrowed `offerValue`; SELL: declared `targetValue`).
Without this a partial fill can drive the remaining base below zero.

As defence in depth, fill application (`OrderFill.apply`, used by
`ServiceBaseOrder.processIncomingBuy/Sell`) computes every remaining
offer/target and throws rather than storing a negative remainder; the whole
matching aborts before the payout transaction is built.

**A completed bid refunds its remaining base escrow.** A bid escrows at its
limit price; when fills execute at a better price (or per-fill truncation
leaves dust), the buyer is owed the difference. `OrderFill` returns that
remainder as `refund`, and `ServiceBaseOrder` pays it to the beneficiary in the
same settlement when the bought quantity reaches zero. Without this the excess
was removed with the order and lost — independently of rounding.

## One eligibility decision

Confirmation and matching call the same
`StablecoinPolicySupport.orderOpenEligible`: when a policy is in force for
either side's token, it checks the **whole order-open transaction** (funding
input owners and outputs) and the **beneficiary's** own eligibility
(deny-final across both address encodings). Previously the matcher evaluated the
beneficiary only, so an order funded by one address for a different beneficiary
could be vetoed at confirmation yet still enter matching. A rejected open now
yields neither a payout nor a remaining order. With no policy in force the
decision is `true` without a block read.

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
- `OrderOpenEligibilityTest` proves the shared decision rejects a denylisted
  funding owner, rejects a denylisted beneficiary with a clean funder, accepts a
  clean pair, and short-circuits with no policy;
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
