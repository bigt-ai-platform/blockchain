# bugorder.md — ORDER chain: finalized head, missing block bodies, unprovable spends

- **Status:** open
- **Severity:** high — the BIG/USDT token/order flow is halted
- **Date:** 2026-10-29
- **Component:** `l1-order-server` / `bigtangle-servercore`
- **Environment:** ORDER chain (ordereu1, ordereu2, orderhk1), L0 `eu2`, image `0.6.109`
- **Decision:** **the whole chain will NOT be reset.** No DB drop, no re-genesis, no Kafka purge. See [Policy](#policy-we-never-reset-the-whole-chain).

## Summary

All three ORDER nodes are **missing the same block bodies** while their finalized
heads and attestations continue to advance. New blocks that reference the missing
ancestry — in particular the USDT token-creation block — are rejected by
`checkReferencedBlockRequirements` with `MissingPredecessor`, so `signToken` never
saves the token and the fee UTXO cannot be spent anywhere.

This is **not** a BIG/USDT test bug, a decimals problem, or a fee-amount problem.
It is a **data-availability gap in the DAG block store** combined with a
**finality-vs-ancestry validation asymmetry**.

## Impact

- `RemoteOrderIT#testBigUsdtTrade` fails at `createOrderTokenIfMissing` after the
  10-minute token-index wait.
- The seller's 10 BIG mint UTXO (`06b0…:0` in block `ab18…`) is present,
  `spent=false`, but unspendable: the token block that spends it is invalid.
- Seller 14's earlier 10 BIG remains spend-pending from the dead seed-19 block
  (`2c3f…`).
- Beacons/finality keep advancing, so the chain looks alive while order/token
  activity on the affected branch is frozen.

## Evidence

### Server rejection

```
checkReferencedBlockRequirements is failed:
SolidityState [state=MissingPredecessor,
  missingDependency=9ee0fdd8506f18783ef87a2dc83dbcc9b94ca5eaee9b6cd91094d3537c50d869,
  directlyMissing=true]
```

Later the missing hash moved:

```
Beacon isDirectlyMissing (SolidityState [state=MissingPredecessor,
  missingDependency=e0f532c5cc70a99f529b233fbd396d15c970b2bd76c7dde66b12b510087a152f,
  directlyMissing=true]), deferring for sync
addAllUnconfirmedBlocks: 1 candidate(s) skipped for a locally missing dependency
```

Also observed earlier: `92654c31…`, `bbe4a8…`, `47a0de…`, `6f76…`, `4a7c…`.

### Missing rows on every node

`select count(*) from blocks where encode(hash,'hex') = '<hash>'` is **0** for
`9ee0…` and `e0f532c5…` on:

| Node | Host | DB container | 9ee0 | e0f5 |
| --- | --- | --- | --- | --- |
| ordereu1 | s1001 | `social-pg` | 0 | — |
| ordereu2 | s2001 | `l0-pg` (not `social-pg`) | — | 0 |
| orderhk1 | hk1004 | `social-pg` | 0 | — |

The nodes otherwise hold ~16k–25k `blocks` rows, and their `getTips` heads
converge (observed 15900 → 15940 → 15996 → 16000).

### The spend in question

- Seller 21's mint output: `06b0fdb5…:0`, block `ab18e43c…`,
  `confirmed=true`, `solid=2`, `spent=false`.
- `ab18…` is `BLOCKTYPE_CROSSTANGLE`, `prev=632ed755…`.
- The fee input's ancestry includes the absent `9ee0…`.
- The token block spends `06b0…:0` and is rejected. The output is never marked
  spent; the `spendPending=true` seen after each attempt is only the mempool
  lock from the rejected block, not a consensus spend.

### Why this is not ordinary pruning

`DatabaseFullBlockStore.pruneBlockBytes(...)` keeps the row and only blanks
`TRANSFER`/`BEACON` bytes. The affected hashes have **no row at all**, so this is
not the normal pruning path. The bodies never landed on any node.

### Kafka evidence

- `bt-kafka` runs `confluentinc/cp-kafka:7.7.1` with
  `KAFKA_AUTO_CREATE_TOPICS_ENABLE=false`.
- A node logged:
  `Topic bigtangle-attestations-ordermatch not present in metadata after 250 ms`.
- The required topics now exist (`bigtangle-attestations-ordermatch`,
  `bigtangle-blocks-ordermatch`, `bigtangle-transactions-ordermatch`).
- Attestations/votes (finality, small) and block bodies (larger) travel
  different topics. The votes/hashes kept flowing; the block bodies lost in the
  stream are absent on **all** nodes. This is the common-cause signature.

### Image timing

- The live `0.6.103` image was built at `2026-10-28T16:03Z`.
- `3f132860f` ("never reference a block whose dependency is missing locally")
  and `f8b9eac75` ("dead tip siblings must not starve the chain-connect window")
  landed at `16:28Z` — **25 minutes after** that build.
- `0.6.104`–`0.6.109` were built and rolled with those fixes plus a
  `CacheBlockPrototypeService` ancestry guard; the missing data persists because
  code cannot recreate bodies that never arrived.
- The Kafka health-gate fix is **not** in `0.6.109`; it needs a `0.6.110` build.

## Root cause

Two independent gaps combine:

1. **Block-body loss on the shared delivery path.** The same bodies are missing
   on all three nodes, so this is not a single lagging peer. The attestations
   topic was absent at least once, and the broker does not auto-create topics.
   Finality data (hashes/votes) survived; block bodies did not.
2. **Finality and spend validation use different rules.**
   - `hasMissingDependency` returns `false` for a block with `solid >= 2`
     ("already passed solidity").
   - `checkReferencedBlockRequirements` independently walks the input's block
     ancestry and requires the bodies locally.
   - Therefore block `ab18…` is **final** for the sweep/finality layer but its
     spend is **unprovable** for the token path. The same finality that lets the
     chain advance does not let the spend proceed.

## Reproduction

1. Observe the live state:
   ```sh
   curl -s -X POST https://ordereu1.bigtangle.org/getBalances \
     -H 'Content-Type: application/json' \
     -d '["f3e31beb5fb9f0750d3b682a88b0007cb1890ba0"]'
   # 06b0…:0, 10,000,000 sat, confirmed, spent=false
   ```
2. Run the opt-in BIG/USDT test:
   ```sh
   ORDER_BIG_USDT=1 \
   PROD_URL=https://eu2.bigtangle.org/ \
   PROD_L1_URL=https://ordereu1.bigtangle.org/ \
   ./helper/prod/testorder.sh testBigUsdtTrade
   ```
3. It fails at `createOrderTokenIfMissing` with
   `Token … should exist after creation`; the server log shows
   `MissingPredecessor` on the token `signToken`.

## Policy: we never reset the whole chain

**Reset is explicitly rejected.** Do not run, propose as the default, or
schedule:

- `prod-order.sh reset` / any DB drop of `ordermatch`,
- any Kafka purge of the `bigtangle-*` topics,
- any re-genesis or chain re-creation,
- any "start over" that discards the existing chain.

A single-node `resync` is also not a fix here: it rebuilds one node **from its
peers**, and every peer lacks the same bodies.

The chain stays. Any remediation must be non-destructive and forward-compatible.

## Remediation (non-destructive, in priority order)

1. **Recover the missing bodies from the block stream / archive.**
   - `bigtangle-blocks-ordermatch` has long retention; the records may still be
     in the Kafka log even though the nodes' consumers skipped them.
   - Search Kafka, block-store backups, and any L0/bridge archive for the hashes
     (`9ee0…`, `e0f532c5…`, and the earlier range).
   - Replay them into `blocks`/`chainblockqueue` in ancestor order through the
     normal connect path so the existing tip is repairable.
2. **If the bodies are unrecoverable, make the referential check
   finality-aware.**
   - `hasMissingDependency` already trusts `solid >= 2`; align
     `checkReferencedBlockRequirements` / `getAllRequiredBlockHashes` so a
     **finalized** ancestor (solid/confirmed, or below the justified checkpoint)
     satisfies the reference via the finalized chain/checkpoint hash.
   - This is a consensus-rule change: ship as a new image, coordinate the
     rollout, and add a dedicated test (e.g.
     `FinalizedAncestorReferentialCheckTest`) before enabling it.
   - Document the durability assumption: finality must imply a durable archive
     of the finalized block/hash.
3. **Make block delivery durable and fail loudly.**
   - Pre-create or auto-create `bigtangle-blocks-<chain>`,
     `bigtangle-transactions-<chain>`, **and**
     `bigtangle-attestations-<chain>`.
   - Keep the health gate that requires the attestations topic (added; see
     tests) and make deploy readiness fail when any required topic is missing.
   - Pin deploys to an image that contains the missing-dependency fixes; refuse
     an image built before `3f132860f`/`f8b9eac75`.
4. **Keep the prototype ancestry guard.**
   `CacheBlockPrototypeService` must never attach a new block to a tip or
   checkpoint whose ancestry is absent (done in `0.6.104`+).
5. **Observability.**
   - Alert on `MissingPredecessor`, `Beacon isDirectlyMissing`,
     `addAllUnconfirmedBlocks … skipped for a locally missing dependency`.
   - Add an audit that compares `getTips`/finalized checkpoints against the
     local `blocks` rows and reports a gap before it freezes user traffic.

## Tests added

- `KafkaTopicsHealthIndicatorTest#attestationTopicIsRequired` — a missing
  attestations topic can no longer report healthy.
  The indicator now requires block + transaction + attestations topics.
- `CacheBlockPrototypeServiceTest` — missing DAG root falls back to a fully
  ancestored solid block; a present root is used; no present anchor fails closed.
- `SweepMissingDependencyIT#testChildOfAbsentParentIsNotReferable` — a block
  whose **parent** is absent is not referable (not just a missing input source).
- Existing `RemoteOrderIT#testBigUsdtTrade` — end-to-end BIG/USDT order/matching,
  opt-in against the external ORDER chain.

Suggested follow-ups if option 2 is chosen:

- `FinalizedAncestorReferentialCheckTest` — finalized ancestor satisfies the
  referential check without the local body.
- `KafkaTopicDeployTest` / deploy assertion — all three topics exist before a
  node is marked ready.
- `BlocksGapAuditTest` — `getTips`/checkpoint hashes are present in the local
  `blocks` store.

## Why the old tests missed it

1. The Kafka health test only covered "Kafka off ⇒ UP"; no test asserted the
   required-topic set, and the attestations topic was omitted from the inline
   set in two places.
2. `CacheBlockPrototypeService` had no test; tip/checkpoint selection was
   unverified.
3. `SweepMissingDependencyIT` covered an absent **input source**, not an absent
   **parent**.
4. `testBigUsdtTrade` is opt-in/manual against the external chain, not CI.
5. `prod-order.sh` readiness trusted the incomplete health endpoint; no deploy
   check that the required topics exist.

## Current state

- ORDER nodes: `0.6.109` (contains the missing-dependency fixes and the
  prototype guard; **not** the Kafka health-gate fix).
- `0.6.110` should be built with the health-gate fix before the readiness claim
  is trusted.
- Seller 21's 10 BIG remains unspent at `ab18…`; the `spendPending` flag from
  rejected attempts can be cleared but the spend stays unprovable until the
  ancestry is recovered or rule 2 is adopted.
- Seller 14's 10 BIG is pending from the dead seed-19 block.
- BIG/USDT test: blocked at token creation; no orders placed.
- No whole-chain reset has been performed and none will be.

## References

- `bigtangle-servercore/src/main/java/net/bigtangle/server/service/base/ServiceBaseConfirmation.java:832` (`hasMissingDependency`)
- `bigtangle-servercore/src/main/java/net/bigtangle/server/service/CacheBlockPrototypeService.java`
- `bigtangle-servercore/src/main/java/net/bigtangle/health/KafkaTopicsHealthIndicator.java`
- `bigtangle-servercore/src/main/java/net/bigtangle/store/DatabaseFullBlockStore.java:1991` (`pruneBlockBytes`)
- `layer0-server/src/test/java/net/bigtangle/server/remote/RemoteOrderIT.java`
- `layer0-server/src/test/java/net/bigtangle/server/service/base/SweepMissingDependencyIT.java`
- `helper/prod/testorder.sh`
- Logs: `/tmp/opencode/bigusdt-run5.log` … `run15.log`
