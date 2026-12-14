# L0 consensus review — 2026-12-21

This record follows a read-only review of `a387f6692` (branch `main`). It
audits the fix commits `9b13050c9..a387f6692` that answered the 2026-12-20
record and adds findings that are in none of the earlier records.

**Result: not safe to cut.** Five of the 24 fix commits introduced a new
defect (items 1, 3, 5, 7, 13), and two halts/mint bugs that predate the range
were found (items 2, 4).

Method: code reading only, split by area (token/witness/proposer,
stake/slashing/activation, Casper finality/leak/duty, sync/p2p, fork
choice/rewards/scripts/config, bridge/anchor/params). **Nothing was built, run
or changed, and no finding has been reproduced.** Every fix below therefore
starts with a failing test.

Status column: **re-read** = the cited code was checked a second time against
the claim; **reported** = rests on one area review only.

## Why the last round regressed

Same pattern as the previous two rounds: the fix was covered by a test of a
pure helper, a mock store or a hand-written row, so the test passed while the
real path was wrong.

| Fix | Test | What the test misses |
|---|---|---|
| `f2122215a` | (anchor-copy rule) | no reorg case: a node that confirmed copy X1 never sees a beacon naming copy X2 |
| `99b2be21a` | `TransactionWitnessCommitmentTest` | sets the signature before the first hash call; no beacon case, no mutate-after-cache, no serialize→parse round trip |
| `6741004e4` | `ChurnReplayEquivalenceDbTest`, `DeepChainActivationFactDbTest` | passes the parent epoch as `chainEpoch` (`:116-119`), forcing an equivalence the live path does not have; asserts only `activation >= confirmingEpoch` with one stake |
| `9997d1ade` | `SlashingHistoryEvictionTest` | `new SlashingService()` with a null store; only a conflict against the first vote, no surround or later-same-target case |
| `0753274f4` | `ChainlengthCursorPagingDbTest`, `SyncDenseChainlengthPagingTest` | store only / honest in-memory server; no hostile `limit`, range or page |
| `aa9c305f6` | `ProducerSweepSkipsVerifierRejectedBlockTest`, `ProducerSweepTransientSkipTest` | Proxy store; `checkReferencedBlockForSweep` is overridden, so the real predicate never runs |
| `db397e6ba` | `SlashingApplicabilityDbTest` | static helper on a seeded row; no SLASHING block, no beacon, no EXIT-first case |
| `c036f90a4` | `LeakVoterWindowTest`, `ValueRealLeakExitTest` | mock store, hand-built votes placed in the window by construction, not built by `ValidatorDutyService` |
| `a03e1cb9a` | `PoSTest` slashing cases | `seeded.setBlockHash(...)` removed: no test now slashes a validator bonded by a real STAKE block |

The recorded gate (image `layer0-server:review-2026-12-20a`) ran about
130–160 blocks on `Layer0TestParams` with `bridge.requireFinality=false`. It
has no adversarial block, no reorg across an anchor and no chain beyond 4096
beacons, so it could not have caught any item below.

**Rule for this round:** every item gets a database-backed test that builds
the block through the real proposer and passes it through the real verifier
(or the real sync/p2p entry point), with an adversarial input, written first
and seen to fail.

## Decisions (pending — none approved yet)

1. **Rule changes / running chain:** Phase B changes block validity on L0,
   ORDER and SOCIAL. Has L0 already been cut on this image? If yes, Phase B
   needs a new genesis or an explicitly designed mechanism (`AGENTS.md`:
   consensus fixes carry no activation heights).
2. **ORDER fee (item 10):** is the intended fee 1000 (params) or 1,000,000
   (`helper/prod/prod-order.sh`)? Have BIG-offer orders been placed since the
   re-cut? If so, item 4 has already inflated supply.
3. **Item 8, definition of "online":** the 12-20 record chose (a) "embedding
   beacon's chainlength falls in the window". Item 8 shows (a) lets a stalling
   coalition escape the leak. Approve reversing to (b): the vote targets the
   canonical boundary on the confirming beacon's ancestry, ±1 epoch.
4. **Bridge at the cut:** on or off, and the threat model for the single-key
   vault (12-20 items 20–22 are still open).
5. **Item 3, beacon witness:** (a) reject non-empty `dataSignature` /
   `pqSignatureBundle` on every beacon transaction, or (b) use witness leaves
   in `BeaconCommitment`. Recommended: (a) — smaller, and beacons have no use
   for those fields.

## Critical

### 1. The anchor-copy rule reads a node-local table

- **Origin:** regression from `f2122215a` (12-20 fee-free shapes).
- **Status:** re-read.
- **Cause:** `L0AnchorHandler.validateCrosstangle` (174-181) fails a
  CROSSTANGLE block when `store.getAnchorByChainIdAndHeight` returns a row for
  a different block. Rows are written only at confirm (`processReceivedAnchor`,
  handler `confirm` 187-204), kept on unconfirm (`confirmAnchor(false)` only
  flips the flag), and the check ignores `isConfirmed()`. The SQL is
  `ORDER BY confirmed DESC, blockHash ASC LIMIT 1`
  (`DatabaseFullBlockStoreBase.java:517`).
- **Scenario (a):** a node that confirmed copy X1 on branch A rejects every
  beacon on branch B naming copy X2, so it cannot follow the reorg.
- **Scenario (b):** both copies in the pool pass the proposer check and the
  verifier (all references are validated at `ServiceVerifyReward.java:727`
  before any confirm at 807). On a later reconnect of that beacon the
  higher-hash copy fails.
- **Cost:** anyone can copy an anchor transaction into a fee-exempt
  sole-anchor block.
- **Fix:** make (chainId, L1 height) a conflict point resolved on the beacon's
  ancestry, not a local-table read.
- **Type:** L0 rule change.
- **Test first:** two copies of one anchor on two branches; reorg a node from
  one to the other through the real connect path.

### 2. An unvalidatable reference halts the chain

- **Origin:** predates the range; `aa9c305f6` kept it on purpose
  (`ServiceBaseConfirmation.java:914-919`, "keep the reference and let the
  beacon defer").
- **Status:** each link re-read; not reproduced. Not confirmed: the `solid`
  value written on connect, and whether such rows ever age out.
- **Scenario:**
  1. An attacker with no stake gossips a TRANSFER X whose input is
     `(existing block E, fabricated txhash, 0)`.
  2. The gossip path stores it: `ServiceBaseCheck.java:495` returns
     `SolidityState.from(op, true)` and `BlockStoreService.java:1976-1999`
     accepts a non-success state when `allowUnsolid`.
  3. The sweep query takes `solid > -1`
     (`DatabaseFullBlockStoreBase.java:251-253`). `hasMissingDependency`
     (`ServiceBaseConfirmation.java:1012-1027`) checks block rows only, and an
     absent output is `NoConflict` (`:2353`).
  4. `checkReferencedBlockForSweep` returns not-success, which is not a
     FailState, so X is named (`:921-937`).
  5. Every verifier throws `MissingDependencyException`
     (`ServiceVerifyReward.java:732-735`) and defers the beacon.
  6. The next proposer builds on the same head and names X again. The cutoff
     cannot advance because nothing confirms.
- **Fix:** (local) the proposer skips not-success candidates; (rule change) an
  output absent from a block that is confirmed on the beacon's ancestry is
  Invalid, not missing.
- **Test first:** gossip such a block into a 1-node real-DB chain and run two
  propose→confirm cycles.

### 3. Third-party beacon hash malleability

- **Origin:** regression from `99b2be21a` (12-20 item 19).
- **Status:** leaf mismatch, same-slot gate and the absence of any rejection
  re-read; end-to-end liveness effect reported.
- **Cause:** `Block.calculateMerkleRoot` uses `getWitnessHash()`
  (`Block.java:545`), but `BeaconCommitment.compute` still uses `tx.getHash()`
  (`BeaconCommitment.java:65`). The commit message says both use the same
  leaves; they do not.
- **Scenario:** take a valid beacon B, set any `dataSignature` on its
  RewardInfo or reward-output transaction. The block hash changes; the
  commitment and therefore the proposer signature stay valid.
  `getDataSignature` is read only in token checks
  (`ServiceBaseCheck.java:3210,4001`), and `slotDataTransactionCanonical`
  (1165-1177) covers only the SlotData transaction. A variant with a higher
  hash supersedes the confirmed same-slot beacon
  (`ServiceVerifyReward.java:323-327`). It is not slashable: equal commitments
  return false (`StakeService.java:2995`). Repeatable every slot, no stake.
- **Consequence (not traced):** votes and children built on B are orphaned;
  epoch-boundary variants split the target checkpoint.
- **Fix:** decision 5.
- **Type:** L0 rule change.
- **Test first:** mutate a confirmed beacon's reward transaction witness and
  submit it through the real connect path.

### 4. BIG order escrow is minted to validators as fee (ORDER chain)

- **Origin:** predates the range.
- **Status:** mint side re-read; payout side reported (UTXO insertion site not
  traced).
- **Cause:** `SlotService.computeFeeSurplus` (1187-1262; callers
  `SlotService.java:1575`, `ServiceBaseCheck.java:2912`,
  `ServiceVerifyReward.java:1876`) counts BIG in − BIG out for every
  non-coinbase transaction with no block-type or escrow filter, and
  `ServiceBaseCheck.java:2918` requires the epoch reward to equal the sum. A
  BIG-offer `ORDER_OPEN` must burn `offerValue + Coin.FEE_DEFAULT`
  (`OrderValidationSupport.java:103-109`). `generateOrderMatching` /
  `payoutCancelledOrders` (`ServiceBaseOrder.java:890-899`) pays `offerValue`
  out again.
- **Effect:** supply grows by `offerValue` per order. A validator can
  self-fund by opening and cancelling its own orders. The stake cap
  (`ServiceBaseCheck.java:2984`) only bounds the mint per epoch.
- **Fix:** subtract declared escrow/collateral inside `computeFeeSurplus`,
  reusing `BlockSaveService.declaredBigOffer` (477, 493). Same shape for
  BIG-collateral `CONTRACT_EVENT`.
- **Type:** rule change on ORDER. Not traced: whether an L0 CROSSTANGLE burn
  has the same shape.
- **Test first:** open and cancel a BIG-offer order across an epoch boundary
  and assert total BIG supply.

## High

### Stake and finality

#### 5. An old-parent STAKE bypasses the activation delay and the churn cap

- **Origin:** regression from `6741004e4` (12-20 item 6).
- **Status:** fact computation re-read; old-parent admissibility reported
  (`ServiceBaseCheck.java:2361-2362` has no parent-age rule; the reward cutoff
  checks block height only, `ServiceVerifyReward.java:1032`).
- **Cause:** `AncestryFold.activationFromWindow` derives `applyEpoch` and the
  churn bucket from the STAKE's own parent (`:435`, `:483`) and floors the
  base activation at `confirmingEpoch` with no delay (`:491`).
  `stakeRecordFromBlock` gives activation 0 for a genesis parent
  (`StakeService.java:669`). `recordStakeConfirmation` writes the fact before
  apply (`:1041-1047`) and `applyStakeBlock` then uses it (`:770-773`).
- **Scenario A:** a STAKE parented on genesis or a beacon ≥ 5 epochs old and
  confirmed at epoch E is active in E. N such stakes with distinct parent
  epochs each see an empty bucket and all activate at E.
- **Scenario B:** two genesis-parent STAKEs confirmed late: the second takes
  the deferred branch `epoch + delay` (`AncestryChurnReplay.java:99-101`),
  which ignores the floor, so its fact is epoch 6 and it carries weight in
  historic epochs 6..E−1 (the original item-6 bug).
- **Fix:** bucket and floor on the confirming epoch (`confirmingEpoch +
  delay`), apply the floor after the churn result, and never let the fact
  undercut apply. Add a parent-age rule for STAKE.
- **Type:** L0 rule change.

#### 6. An EXIT inside the offence epoch makes the offender unslashable

- **Origin:** `db397e6ba` incomplete (12-20 item 3).
- **Status:** bound and call site re-read; exit timing end to end reported.
- **Cause:** the verdict reads the active set at the offence epoch with
  `positionBound = min(anchor, end of epoch)`
  (`BlockStoreInterface.java:1044-1051`,
  `DatabaseFullBlockStore.java:3948-3957`), anchored on the container's
  reporter-chosen parent (`ServiceBaseCheck.java:1051-1052`), not the
  confirming beacon as the javadoc says (4032-4033).
- **Scenario:** equivocate in epoch T, confirm an EXIT inside T. Any container
  parented at or after the exit fails with "does not apply to an active
  validator at that epoch". `submitSlashing` always parents on the max
  confirmed tip, so an honest reporter can never slash. By the same mechanism
  a second container after the first slash is FailState, not the documented
  no-op (`StakeService.java:3345-3349`).
- **Fix:** judge applicability at the offence position; exited-but-not-
  withdrawn stays slashable (as `applyExitBlock`'s javadoc already claims).
- **Type:** L0 rule change.

#### 7. The slashing history drops evidence

- **Origin:** regression from `9997d1ade` (12-20 item 10).
- **Status:** re-read.
- **Cause:** `recordVote` keeps the first vote per `(targetEpoch,
  targetCheckpoint)` (`SlashingService.java:259-317`, `sameVote` 314-317).
- **Scenario (double vote):** D = (slot s1, head H1, target (10,X)) recorded;
  A = (s2, H2, (10,X)) dropped; A2 = (s2, H3, (10,X)) is compared only with D
  and no evidence is produced.
- **Scenario (surround):** decoy D = (9→10, X) recorded; A = (1→10, X)
  dropped; B = (5→6) is not flagged. Detection depends on arrival order.
- **Fix:** include slot and source epoch in the vote identity, or keep min/max
  source per target plus one entry per slot; bound the count another way.
- **Type:** local hardening (decides which SLASHING blocks get produced).

#### 8. Leak "online" accepts any embedded vote

- **Origin:** `c036f90a4` incomplete (12-20 item 1, decision 2(a)).
- **Status:** first part re-read; honest-offline arithmetic reported.
- **Cause:** `votersInEpochWindow` (`CasperService.java:5892-5954`) counts
  every vote embedded in the chainlength window and ignores target, source and
  slot. `votersForEpoch` (5956-5970) checks only the target epoch.
- **Scenario A:** a coalition with ≥ 1/3 stake stalls finality by voting a
  wrong target, or re-embeds old votes inside the 10-epoch inclusion window.
  It is never leaked and still earns voter rewards.
- **Scenario B:** an honest validator votes once per wall epoch; its single
  embedding falls outside the chain window with probability about 11% when
  aligned and 25% at S=8, offset 5. Honest stake drains while Byzantine stake
  does not.
- **Fix:** decision 3; also reject cross-beacon duplicate votes in the
  verifier.
- **Type:** L0 rule change.

#### 9. The election seed can be ground with a late commitment

- **Status:** reported (seed derivation traced; gossip timing plausible). Moot
  where `singleProposer` is true.
- **Cause:** `RandaoService.java:506-653` builds the seed from embedded
  (pubkey, commitment, reveal) entries. Nothing bounds where a
  commitment-bearing vote is embedded (latest slot wins, `:580`), and the
  reveal is a bare preimage not tied to the key. `verifyEmbeddedAttestations`
  (`ServiceBaseCheck.java:1676-1727`) has no commitment rule.
- **Scenario:** the attacker withholds its commitment, then as proposer of the
  boundary's parent embeds a back-dated vote with a commitment chosen after
  other reveals are public. About 390k hash trials to own all 8 slots with 20%
  stake.
- **Related:** the boundary is cut on the wall axis but the epoch on the chain
  axis; with the boundary at B·S+r, r ≤ 2, no reveal enters the seed.
- **Fix:** accept a commitment for B only when embedded below chainlength B·S,
  first one wins; make the reveal verifiable and unique per key; cut the
  boundary on the chain axis.
- **Type:** L0 rule change.

### Configuration that can fork

#### 10. The fee threshold is still a JVM property

- **Origin:** `0112f6349` incomplete (12-20 item 13).
- **Status:** re-read.
- **Cause:** only the on/off gate (`ServiceBaseCheck.java:625`) uses
  `networkParameters.getDefaultFee()`. The threshold at 727 and 741, the order
  burn equality (`OrderValidationSupport.java:104`, 447),
  `PredictionContractExecutor` 636/669 and `StakeService.java:573` read
  `Coin.FEE_DEFAULT` (`Coin.java:62-64`, property `bigtangle.fee.default`).
- **Effect:** ORDER params say 1000; `helper/prod/prod-order.sh:330,1205` sets
  1,000,000. A node started without the flag forks. Latent on L0 (default
  equals the parameter). No startup check ties the two.
- **Fix:** read `getDefaultFee()` in every verdict path and set the ORDER
  parameter to the real value (decision 2), or fail startup on disagreement.
- **Type:** rule change on ORDER; hardening on L0.

Other properties checked: clock, single-proposer and fork-order lead are now
params (startup throws on mismatch). Still node-local and worth a pass:
`pos.forkOrderLengthLead` no-arg callers (`GhostService.java:428`),
`pos.maxClockSkewMs`, `pos.anchorMinResponders`, `sync.*`,
`p2p.maxMessageBytes` (a value below 20 MB partitions block relay),
non-final `NetworkParameters.MAX_DEFAULT_BLOCK_SIZE`. Not committed by the
genesis hash: slots per epoch, slot interval, single-proposer, fork lead,
default fee, block types, stake params, verify flags.

### Proposer and validation

#### 11. The fee-free vault shape is still too wide

- **Origin:** `f2122215a` incomplete.
- **Status:** re-read.
- **Cause:** `ServiceBaseCheck.isVaultSpend` (4241-4281) now requires output
  == spent input, but accepts any token, `BRIDGE_VAULT_MIN_AMOUNT = 1` and no
  `PegInInfo`.
- **Scenario:** one paid transaction splits a self-issued token into 1-unit
  outputs; each buys a fee-free block.
- **Fix:** require a valid `PegInInfo`, a bridge-listed token and a real
  minimum.
- **Type:** L0 rule change.

#### 12. A thrown verdict empties the whole reference set

- **Origin:** `aa9c305f6` incomplete (12-20 item 2).
- **Status:** catch sites re-read; storage route reported.
- **Cause:** the sweep catches only `TransientCheckException |
  BlockStoreException` (`ServiceBaseConfirmation.java:929`).
  `checkFullTransactionalSolidity` throws `InvalidTransactionException`
  unconditionally at `ServiceBaseCheck.java:399, 419, 475, 483`. The throw
  reaches `catch (Exception)` at `SlotService.java:1555`, which sets an empty
  reference set, and the block is never parked.
- **Scenario:** gossip a block spending a bonded stake output with an
  unpublished parent (stored `solid=0`), then publish the parent. Every
  proposer holding it emits zero-reference beacons until it falls below the
  cutoff. No fee is paid.
- **Also:** the verifier additionally runs `transactionSignaturesValid` and
  `embeddedAuthorizationValid` (`ServiceVerifyReward.java:692-718`), which the
  sweep does not; the trunk/branch walk and the deadlock-break winner
  (`ServiceBaseConfirmation.java:509-560`, 957-981) have no verifier check.
- **Fix:** catch `VerificationException` per candidate, park and continue;
  make those checks return FailState when `throwExceptions=false`; run the
  full verifier predicate set in the sweep.
- **Type:** local hardening.

### Sync and p2p

#### 13. The paged range endpoint and client loop are unbounded

- **Origin:** regression from `0753274f4` (12-20 item 17).
- **Status:** re-read.
- **Server:** the paged `blocksFromChainLength` has no range cap and takes the
  caller's `limit` unclamped (`BaseDispatcherController.java:488-496`,
  `BlockService.java:278-284`, `DatabaseFullBlockStoreBase.java:1031-1049`).
  `MAX_CHAINLENGTH_RANGE` applies only to the unpaged method (`:1072`). One
  request with `start=0`, a huge `end` and `limit=2147483647` loads the chain
  into heap on any node. Permission/ipcheck are off by default.
- **Client:** once the step reaches 1, `fetchChainRangePaged`
  (`SyncBlockService.java:558-602`, 2114-2129) loops on the one preferred peer
  with no page count, byte total, validation or fallback. The trigger is a
  substring match on peer-supplied error text (`:2452-2458`), rethrown without
  `recordFailure` (2274-2275). A requester advertising slightly above the
  honest tip becomes that peer (`:1527-1541`, reported).
- **Fix:** clamp `limit` and the range on the server; bound pages and bytes,
  validate each page and fall back on the client; match on a typed error code.
- **Type:** local hardening.

#### 14. A byte-heavy window cannot be synced

- **Status:** reported.
- **Cause:** a page of ≤ 2000 rows above about 48 MiB exceeds the 64 MiB
  client cap (`OkHttp3Util.java:150-168`). The over-cap `IOException` is not
  recognised as dense (case-sensitive `contains("chainlength")` vs
  `blocksFromChainLength`), so every honest peer is quarantined. No attacker
  is needed; a few 20 MB blocks in one window suffice.
- **Fix:** treat the over-cap error as dense; add a byte budget to the server
  page.
- **Type:** local hardening.

### Verification cost and proposer election

#### 15. Verification cost is unbounded for a flat fee

- **Status:** reported (components read; arbitrary output-script creation not
  traced).
- **Cause:** every `OP_CHECKSIG` re-serialises and double-hashes the whole
  transaction (`Script.java:1447-1477`, `Transaction.java:1154,1252-1259`).
  The static sigop limit (`Block.java:515-527`) counts only the block's own
  scripts, not the executed previous-output scripts. Every block type allows
  20 MB; `server.maxTxBytes` and `batch.maxBlockBytes` are not acceptance
  rules. `BlockSaveService.java:232-235` records 10–14 MB blocks already
  OOM-ing a 3 GB node.
- **Fix:** count executed sigops per input, cap transaction size in consensus,
  lower per-type block sizes, size-proportional fee.
- **Type:** rule change (a node-local inbound cap alone would fork).

#### 16. The SOCIAL single proposer is always index 0

- **Status:** reported (list ordering and permissionless staking not traced).
- **Cause:** `SlotService.selectProposerForSlot` (1142-1149) returns index 0
  for every slot with no missed-slot fallback.
- **Effect:** that validator offline halts the chain (the leak is applied by
  beacons, so it cannot rotate out). If index 0 is the lowest pubkey, a staker
  can grind a lower key and take over.
- **Fix:** deterministic fallback proposer after N empty slots; do not derive
  the sole proposer from key order.
- **Type:** rule change, SOCIAL only.

## Medium (reported unless marked)

Local hardening:

17. **Parked candidates are re-validated every slot.** `parkInvalid` only adds
    to the static `conflictParked`; the sweep never excludes on it, `solid`
    stays ≥ 0, invalid candidates do not count toward
    `MAX_NEW_REFS_PER_BEACON`, `MAX_SWEEP_CANDIDATES` is unused
    (`ServiceBaseConfirmation.java:663-671`, 835-944).
18. **Stale `witnessHash` cache** (regression from `99b2be21a`; re-read).
    `Transaction.unCache()` (579-582) clears only `hash`. Any
    `setDataSignature` / `setScriptSig` after the first root computation
    serialises a wrong root. `a03e1cb9a` papers over it in
    `ValidatorServiceTest.java:453-456`.
19. **Activation-fact write is best effort** (re-read:
    `StakeService.java:1048-1057` logs at debug). A node with a transient read
    error gets no fact and uses apply's `E+5` while peers use the fact; also
    the `-1` returns at `AncestryFold.java:451-452,464-466,520-522`.
20. **Leak state is node-local but feeds the ancestry-derived set.**
    `persistLeakFinality` swallows write errors (`CasperService.java:4043-4054`),
    `readLeakFinality` returns null on any exception (4056); that node keeps
    `pending_<e>` forever and derives different weights.
21. **Slashing apply reads the node-local stake row**
    (`StakeService.java:3376,3417,3443-3445,3953`): a missing or
    other-generation row returns with no marker and no retry; penalty and mint
    amounts can differ per node. Writer/reader generation key mismatch in
    `recordSlashConfirmedAt` / `recordExitConfirmedAt`.
22. **`checkExitSolidity` maps store errors to a permanent Invalid**
    (`ServiceBaseCheck.java:846-945`); the beacon is then Invalid on that node
    only.
23. **`L0AnchorHandler.confirm` retries forever** (re-read): non-store
    failures are wrapped as `BlockStoreException("anchor confirmation
    failed")`, with no quarantine.
24. **Unbounded ancestry walk per STAKE confirmation**
    (`AncestryFold.java:444`): a genesis parent gives `floor = 0`, up to 4096
    beacons with a `store.get` per reference; silent at the cap. Closed by the
    parent-age rule in item 5.
25. **Sync progress and target:** one fabricated in-window beacon passes
    `isValidRangePage` (`SyncBlockService.java:2338-2371`) and earns
    `recordSuccess` with no progress; two equal low adverts cap the target
    (`:2412-2426`, re-read: `[0, 0, N, N+1, N+2]` returns 0).
26. **Vote relay:** `processVote` returns false for stale/duplicate
    (`CasperService.java:1666-1669`) and slashable votes, so the relay
    un-caches the key and valid-but-known votes are neither relayed nor
    de-duplicated (replay at full ML-DSA cost, no peer penalty).
    `latestVotes` is updated before persistence.
27. **HTTP/P2P resource bounds:** `staticsticCalls` grows unbounded with
    `ipcheck=false`, unsynchronised `HashMap`, spoofable `X-FORWARDED-FOR`
    (`UserDataService.java:78-123`); `submitTransactions` allocates
    `new byte[dis.readInt()]` (`BaseDispatcherController.java:259-262`);
    `submitSlashingProof` verifies before dedup; unauthenticated
    `MSG_KAFKA_ADVERT` poisons `KafkaSeedDiscovery`
    (`GossipProtocol.java:154-196`).
28. **Failed PoS transition is skipped while the beacon confirms**
    (`PosTransitionService.java:1050-1058`): a node-local failure leaves a
    different validator set until the drain succeeds.
29. **Proposer builds beacons every verifier rejects:** skips
    `referenced == null` (`SlotService.java:1573-1576`),
    `previousEpochRewarded` breaks silently (1295), verifier defers or throws.
30. **Reward check catch-all is a permanent verdict**
    (`ServiceBaseCheck.java:3007`).
31. **Checksig null-message NPE** (`Script.java:1471`) rejects instead of
    pushing false.
32. **Withholding slash after a key-format change** (speculative):
    `RandaoService.java:175-184` derives the secret from the seed hex if
    present, else the raw private key.

Rule changes:

33. **EXIT has no replay protection:** the nonce is bound only to the
    wrapper's parent chainlength ±1 (`ServiceBaseCheck.java:922-933,
    2268-2274`).
34. **A confirmed STAKE is silently dropped at apply** when the local row is
    slashed/exiting or the credentials differ (`StakeService.java:740-749`,
    re-read); no matching solidity rule.
35. **ECDSA spends are malleable:** only `P2SH` and `CHECKLOCKTIMEVERIFY`
    flags; high-S, non-DER and the `SIGHASH_SINGLE` bug accepted;
    `getHash()` covers input scripts.
36. **Election seed falls back to the boundary beacon hash** when no
    commit/reveal set exists (`RandaoService.java:486`).
37. **Equivocation evidence seed is submitter-steerable**
    (`StakeService.java:2607-2636`, `RandaoService.java:825-827`).
38. **`ccff6d4d5` across branches:** `earliestStakeConfirmationPosition` takes
    the minimum over all branches' rows (`StakeService.java:1195-1219`).
39. **Token name+domain uniqueness (L1 only):** no ancestry-based check; the
    DOMAINISSUANCE arm is dead (`ServiceBaseConfirmation.java:1707-1769`).

## Still open from earlier records

- R4 unvalidated fetch paths: `requestBlock` hash unchecked
  (`SyncBlockService.java:423-456`), `requestNonChainBlocks` (666-744),
  `remoteOnOurChain` true on non-404 errors (1721-1737).
- Orphan pool 5000 × 16 MiB with no byte bound; 16 MiB P2P cap vs 20 MiB
  consensus max; legacy gossip has no connection cap or rate limit.
- `peerFinalizedChainLength` raised by any single peer; finalized-checkpoint
  quorum keyed by URL string, not stake-weighted, self not excluded.
- `adoptFinalizedAnchorLocked` sets `finalized = true` on justification-only
  local evidence plus a peer quorum (`CasperService.java:1314-1388`).
- `guardWouldRefuse` surround abstention after a reorg across a justified
  checkpoint (liveness).
- 12-20 item 8 deep-anchor fold; the active-set walk stops silently at 4096
  (`DatabaseFullBlockStore.java:3865-3867`); `walkBranchTip` returns an
  interior block at 256 steps; `rejectedBlocks` cleared wholesale at 8192;
  `descendsFromFinalizedAnchor` true when the finalized block is not stored.
- Withdrawals iterate node-local rows; `rel_<epoch>` and the cursor are
  global; `activateValidator` reachable from the order and payment
  dispatchers; evidence snapshot node-local fallback
  (`StakeService.java:2714`).
- Bridge items 20–22: 5-of-5 anchor signers = validator keys, all seven
  `BRIDGE_VAULT_SCRIPTS` are one P2PKH script, no burn path.
- The Medium list of the 12-20 record (not in its implementation table).

## Fix audit (`9b13050c9..a387f6692`)

| Commit | 12-20 item | Verdict |
|---|---|---|
| `f2122215a` fee-free shapes | bridge | Regression (item 1), incomplete (item 11) |
| `99b2be21a` witness in merkle root | 19 | Regression (items 3, 18) |
| `6741004e4`, `b4acb3003`, `65d82882b` activation fact | 6 | Wrong (item 5) |
| `9997d1ade` slashing history | 10 | Regression (item 7) |
| `0753274f4` cursor paging | 17 | Regression (item 13) |
| `aa9c305f6` proposer applies verifier check | 2 | Incomplete (items 2, 12, 17) |
| `db397e6ba` slashing applicability | 3 | Incomplete (items 6, 21) |
| `c036f90a4` leak online-ness | 1 | Unit mismatch fixed; incomplete (item 8) |
| `0112f6349` clock/fee params | 11–13 | Clock correct; fee incomplete (item 10) |
| `69c738eb3` sync pages | 4 | Honest pages accepted; junk side open (item 25) |
| `bb30bc26f` peer fallback, low adverts | sync | Incomplete (item 25) |
| `9e5561b64` relay accepted votes | p2p | Correct for the bug; incomplete (item 26) |
| `ccff6d4d5` F6 branch key | 7 | Correct on one branch (item 38) |
| `3ffbf8a95` leak carry-forward | 1 | Correct on the main path; fragile (item 20) |
| `92c982629` reissue replay | 5 | Rule sound; test has no beacon path and skips without PostgreSQL |
| `209c1f8ef` duty-state retry | duty | Correct; a corrupt `proposed_slot` row silences the validator |
| `90cc3b1c8` peg-in guard | bridge | Reads as correct |
| `85d515a9d` vault/genesis startup check | bridge | Reads as correct |
| `5adbb7b29` fork-order lead in params | 12 | Reads as correct |
| `a03e1cb9a` fixtures | — | Works around item 18; narrows slashing coverage |

## Plan

One commit per item; the failing test lands first in the same commit series.

### Phase 0 — reproduce

Failing database-backed tests through the real proposer and verifier for items
1, 2, 3, 5, 6, 7. Items 2 and 3 are not reproduced and may turn out narrower
than described; if a test cannot be made to fail, record why and drop or
downgrade the item.

### Phase A — local hardening (no rule change)

- Item 2 (proposer half): skip not-success candidates in the sweep.
- Item 12: per-candidate catch, park, continue; full verifier predicate set.
- Item 17: exclude parked hashes or persist `solid=-1`.
- Item 7: slashing history identity.
- Items 13, 14, 25: clamp the paged endpoint; bound, validate and fall back in
  the client; typed dense error.
- Item 18: clear `witnessHash` in `unCache()` and `calculateSignature`.
- Items 19, 20, 21, 22, 23, 28: a failed consensus-state read or write is a
  `TransientCheckException`, never a silent fallback or a permanent verdict.
- Items 26, 27, 29–32.

### Phase B — rule changes (decision 1; one image for all nodes)

- L0: items 1, 2 (verifier half), 3, 5, 6, 8, 9, 11, 15, 24, 33–38.
- ORDER: items 4, 10 (decision 2).
- SOCIAL: item 16.
- L1 token: item 39.

### Phase C — bridge (decision 4)

12-20 items 20–22 and item 23.

### Gate after each phase

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
helper/fulltest/run-tests.sh      # 5 nodes
helper/fulltest/fault-drill-5.sh
```

New harness cases, required before Phase B is called done:

- reorg across an anchor (item 1);
- mutated-beacon replay and a fabricated-input TRANSFER on gossip (items 2, 3);
- old-parent STAKE and EXIT-then-slash (items 5, 6);
- a chain longer than 4096 beacons on production `Layer0Params`, not
  `Layer0TestParams`.

## Not covered

- `scanJustificationChain`, `isEpochFinalized`,
  `highestJustifiedEpochOnAncestry`, `chainEquivocators` internals.
- `GhostService` fork choice beyond the residue list; the connect-path twin of
  the justified-descent veto (`BlockStoreService` ~2281); reorg/unconfirm
  symmetry in `ServiceVerifyReward`.
- `bootstrapProposerOk`, `deriveBoundarySnapshot`, `evidenceSnapshot`,
  `preBoundaryAncestryComplete`, `recordWithholding`.
- `votersForEpoch` recipient set vs split set; double reward across the
  40-beacon window.
- Withdrawal accounting; seed resurrection in `GenesisValidatorSeeds`.
- `checkSlashingSolidity` and `checkStakeDepositSolidity` bodies; callers of
  `checkTokenUnique`; disabled-opcode handling; `PQScriptUtils` verify-cache
  key.
- `FilteredBlock` / `PartialMerkleTree` consumers after the witness-leaf
  change; whether order, social and payment chains register a CROSSTANGLE
  handler.
- `MainNetParams.java` and `Layer0Params.java` beyond grep; L1 contract/EVM
  execution.

## Implementation status — 2026-12-21 (first pass)

Implemented on `main`, each with a test that was seen to fail before the fix:

| Item | Commit | Test |
|---|---|---|
| 1 anchor copy on a branch | `e2286ad45` | `AnchorCopyBranchTest` (real store, two branches) |
| 2/12/17 sweep hardening | `81c7cbf55` | `ProducerSweepSkipsVerifierRejectedBlockTest` (thrown verdict) |
| 3 beacon witness fields | `d53ce7b3c` | `BeaconWitnessRejectedTest` |
| 18 witness cache | `d53ce7b3c` | `WitnessCacheInvalidationTest` |
| 4 BIG escrow as fee | `df38c33d2` | `OrderEscrowFeeSurplusTest` |
| 5 old-parent activation | `48563c7de` | `DeepChainActivationFactDbTest` (two genesis-parent stakes) |
| 6 EXIT inside the offence epoch | `ad77afefa` | `SlashingApplicabilityDbTest` (exit after the offence) |
| 7 slashing evidence | `b61f9d251` | `SlashingHistoryEvidenceTest` |
| 8 canonical-target leak | `c936e9402` | `LeakVoterWindowTest` (non-canonical target) |
| 9 RANDAO commitment bound | `1f6ced286`, `e75892e3f` | `RandaoCommitmentBoundTest` (predicate only) |
| 10 fee threshold | `8dc36d0fd` | `OrderEscrowFeeSurplusTest`, ORDER params test |
| 11 vault shape | `ae2976428` | `VaultSpendFeeExemptionTest` (no PegInInfo) |
| 13/14 paging bounds | `7b1178215` | `SyncDenseChainlengthPagingTest` (short pages), `ChainlengthCursorPagingDbTest` |
| 16 SOCIAL proposer rotation | `7b4df811f` | `SingleProposerRotationTest` |
| 19/20/22/30/31 transient verdicts | `1b4d47633` | activation/leak/exit/reward/script suites |
| 26 relay known/slashable votes | `1b4d47633` | `P2PRelayVoteKeyTest`, `CasperVoteFloodTest` |
| 2 verifier / 21 / 25 / 27 | `1dce8a1bf` | `ConfirmedSourceMissingDbTest`, `SyncTargetSelectionTest` |
| 23 anchor quarantine | `00896b7b5` | `AnchorConfirmQuarantineTest` |
| 32 RANDAO key material | `00896b7b5` | `RandaoKeyMaterialStabilityTest` |
| 33 EXIT replay | `072219026` | `ExitNonceReplayDbTest` |
| 34 STAKE lifecycle / 39 domain identity | `8aeb22d20` | `StakeLifecycleRejectionTest`, `DomainIssuanceReplayDbTest` |
| 15 tx-size / executed sigops | `54387a85f` | `TransactionSizeCapTest` |
| 29 proposer provable references | `f574e6446` | `SlotReferenceResolvabilityTest` |
| 36 pre-boundary seed fallback | `f574e6446` | `RandaoMissingCommitRevealFallbackTest`, `RandaoBoundaryProposerCannotChooseSeedTest`, `ConsensusPhase0HarnessIT` |

### Still open

- **2 verifier half:** fixed in `1dce8a1bf`.
- **9 enforcement:** the "commitment below B*S" predicate is implemented and
  tested but NOT enforced: the current duty commits for target+1 exactly at the
  boundary, so enforcing it rejected the honest boundary vote and stalled
  finality on the 5-node drill (`review-2026-12-21a`). Enforce it together with
  moving the commitment one block earlier.
- **15 verification cost:** executed-sigop counting, consensus tx-size cap,
  per-type block caps, size-proportional fee.
- **24** is closed by the item-5 confirming-epoch change (the walk is now
  bounded to the last two epochs, not genesis).
- **28** already records a durable pending transition; the divergence is
  eventually reconciled by the drain. **29** is fixed in `f574e6446`: the
  proposer drops a reference whose block or evaluation row it cannot read, and
  the previous-reward walk fails closed instead of returning a partial set.
- Remaining local/medium: none; everything in 19–32 is fixed.
- **33** (EXIT replay) is fixed in `072219026`.
- **36** is fixed in `f574e6446`: without a commit/reveal set the seed is mixed
  from the boundary's COMMITTED pre-boundary hash, not the boundary hash its
  proposer can grind. **37:** the ACCEPTANCE path already recomputes the
  proposer from the evidence container's ancestry
  (`expectedProposerPubkeyForEvidence`); the legacy tip-seeded method only
  gates local evidence submission, so a peer cannot authenticate a different
  proposer from the submitter's choice. (33, 34, 35 and 39 are fixed; 35 was
  already closed by `ALL_VERIFY_FLAGS`.)
- **Bridge 20–22:** unchanged from the 12-20 record (5-of-5 signers, single-key
  vault, no burn/peg-out path).

### Decisions taken in this pass

- **Decision 1:** L0 is still pre-cut on this image; the rule changes ship in
  the fresh genesis (no activation heights).
- **Decision 2:** the ORDER fee stays **1000** — the code's documented value
  (`Coin.FEE_DEFAULT` and the params default). `helper/prod/prod-order.sh` now
  sets 1000 too, instead of moving the chain to 1,000,000 without an explicit
  economic decision. The fee is read from `NetworkParameters` in every verdict
  path; manual/test mempools without params keep the historical fallback.
- **Decision 3:** leak "online" uses the canonical boundary of the target epoch
  on the confirming beacon's ancestry (+/-1 epoch), as item 8 recommends.
- **Decision 5:** beacons reject non-empty `dataSignature` /
  `pqSignatureBundle` outright (option a).


### Gate and mesh

- `mvn -B verify -Dsurefire.excludes='**/benchmark/**'` passes.
- `helper/check-layer-deps.sh` reports OK.
- `layer0-server:review-2026-12-21b` … `…21h`:
  - `run-tests.sh`: all tests passed on both.
  - `fault-drill-5.sh`: passed on both — `21c`: 2/5 down kept the live nodes
    advancing 105→106 with no rival finality; restart resumed epoch 1→4 and all
    five agree on `07364ddbf731f26b…`; `21d`: harness passed and the drill
    passed (`run-tests.sh` + `fault-drill-5.sh`); `21e`, `21f`, `21g` and
    `21h`: harness and drill passed again.
