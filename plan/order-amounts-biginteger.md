# Order amounts as BigInteger (ORDER numeric model)

**Status:** implemented for the l1-order prod-test reset.
**Scope:** `bigt-ai-core` (wire + records), `bigt-ai-servercore` (matching + store), `l1-order-server` (validation).

## Decision

One rule per kind of number:

| Field | Type | Wire | DB |
|---|---|---|---|
| Order amount (`offerValue`, `targetValue`, quantities, match quantity) | `BigInteger`, `0 < v < 2^256` | `OrderOpenInfo` v3, length-prefixed minimal two's complement | `numeric(78,0)` |
| Price (scaled tick) | `long`, `> 0` | `writeLong` (v2/v3) | `bigint` |
| Decimals, timestamps, indices | `long`/`int` | unchanged | unchanged |

Amounts are money: the same value a `Coin` carries, and the block format already
encodes coin values as length-prefixed `BigInteger`. The order domain was the
only place that narrowed them to 64 bits. Prices are ordering ticks, not money;
the book key stays a `long` (fastutil `Long2ObjectRBTreeMap`, no boxing).

## Wire

`OrderOpenInfo` version 3 writes `targetValue`/`offerValue` as
`Utils.writeNBytes(v.toByteArray())` (minimal two's complement, canonical).
Versions 1 and 2 still parse (long amounts), so a replay of an older chain or a
tool that builds v2 remains readable. New orders are always v3.

Bounds: `OrderValidationSupport.isValidAmount` requires positive and at most 256
bits, which keeps the envelope bounded and matches the money model.

## Store

`orders.offercoinvalue/targetcoinvalue`, `matching.executedquantity`,
`matchinglast.executedquantity`, `matchinglastday.executedquantity` and
`matchingdaily.totalquantity` are `numeric(78,0)`.

Existing databases are widened idempotently on store open by
`PostgreSQLFullBlockStore.ensureMoneyColumns()` (probe
`information_schema.columns`, `ALTER COLUMN ... TYPE numeric(78,0) USING ...`).
The widening is lossless and retries on the next start if interrupted.

## API

`OrderRecord`, `MatchResult`, `MatchLastdayResult` and `AVGMatchResult`
serialize amounts **and prices** as decimal strings
(`@JsonSerialize(ToStringSerializer)`). A JS client parses them with `BigInt`;
a JSON number would already be a lossy double above 2^53.

## Validation

- amounts: positive, ≤ 2^256; escrow equality is `Coin` (BigInteger) equality, never a `long` cast;
- legacy v1 price derivation uses `longValueExact()` and rejects an out-of-range/zero price instead of wrapping;
- the previous dead check `value.longValue() > Long.MAX_VALUE` is gone.

## Rollout

The l1-order prod-test chain is reset for this change, so there is no dual-format
window on the chain. Deploy all nodes of the release together anyway: the schema
and payload version are consensus-visible. The Java `Wallet` keeps `long`
convenience overloads (bounded) next to the `BigInteger` methods.

## Not in scope

- Widen the price tick to 128/256 bits: only if a pair's scaled tick cannot fit a
  long; today it is bounded and validated.
- `Token.amount` and `Coin` JSON were already BigInteger but are serialized as
  numbers by the shared mapper; converting all of them to strings is a separate
  client-contract change.
