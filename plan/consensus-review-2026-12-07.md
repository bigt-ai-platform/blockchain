# L0/ORDER consensus review — 2026-12-07 implementation pass

This document records the review of the uncommitted 2026-12-07 work and the
implementation pass that followed it. The starting tree was the 12-06 tip plus
11 modified production files and 6 new tests. The uncommitted work was kept
(not reverted); the review findings below were then fixed on top of it.

Production changes are in `bigt-ai-servercore`, `bigt-ai-bridge` and the core
store interfaces. There are no `net.bigtai.l1.*` imports in servercore,
layer0 or the bridge.

## Release classes

**[rule]** changes what every node accepts, proposes or weights. It needs one
coordinated image/genesis; a mixed mesh forks:

- **C1** chain-derived justification state (replaces `ckpt_` seeding)
- **C2** burn visibility uses the stored burn position (SLASHING burns)
- **K4** a STAKE block must have a BEACON (or genesis) parent
- **H2** a failed validator-set ledger read is retryable, never a smaller set
- **H4** an L0 anchor reorg uses the same ordered-batch adoption path as ORDER

**[local]** changes only how one node behaves before it proposes/votes/connects:

- **C3** chain-lock fencing (commit refusal after lease loss)
- **C4** canonical reward-index conflict is a deferral, not a dropped block
- **H1** producer sweep skips one unreadable candidate
- **H3** fork-point read failures are retryable
- **K2/K3/K6** lease recovery, sync/connect serialisation and transient reads
- Medium bootstrap proposer-check cap

## Findings and disposition

### Critical

| ID | Finding | Class | Status |
|---|---|---|---|
| **C1** | `justificationSeed` read `casper/ckpt_<epoch>` rows, which are also written by local finality, peer adoption and weak-subjectivity restore. Two stores with the same chain could seed different justified epochs, charge different leak burns and fork. The cache did not key the seed. | `[rule]` | **Fixed.** `justifiedOnAncestry` no longer reads `ckpt_` rows. Justification is folded forward from votes embedded in the reward chain and persisted as `casper/jstate_<epoch>` with the boundary beacon hash and inclusion-tip hash. Only a COMPLETE walk is persisted (a partial/pruned walk still answers its caller but cannot freeze a later view). A state is usable only if its boundary is this ancestry's boundary and its inclusion tip is not later than the current view. The cache entry is one immutable object keyed by tip, chainlength, slots, inclusion digest and inclusion tip. |
| **C2** | `burnVisibleOnAncestry` used `getRewardChainLength(burnedBy)` for the position bound. A SLASHING container has no `txreward` row, so the lookup returned -1, the bound was skipped, and a slash at e+2 could change epoch e's weight. | `[rule]` | **Fixed.** New `BlockStoreInterface.getStakeBondBurnPosition(...)` reads `stake_bond_burns.burned_at` for the branch. A missing position raises `TransientCheckException` (defer), never "burn at any position". Covered by `StakeBurnPositionBoundTest`. |
| **C3** | The 60 s lease had no fencing. When the heartbeat lost the lease it only set `lost`; the owner kept writing. The heartbeat also used the API pool. | `[local]` | **Fixed.** Every owned-batch commit (`runInOwnedBatch`), `saveChainConnected` and `confirmDo` now calls `assertChainLockStillHeld`, which refuses the commit if the row token changed or the lease was marked lost. The heartbeat supplier enters `StoreService.enterPosContext()` so it draws from `posDataSource`. Covered by `ChainLockCrashRecoveryTest`. |
| **C4** | A unique-index violation (or a dropped connection) in `confirmReward` reached the generic connect-loop catch, which archived and removed the queued block — possibly the winning one. The conflict fired after the previous reward was marked spent. | `[local]` | **Fixed.** `confirmReward` checks `getRewardConfirmedAtHeight` before any write. `updateRewardConfirmed` translates `23505` on `txreward_chainlength_confirmed_uniq` into a retryable deferral. The connect loop treats SQL states `08*`, `40001`, `40P01`, `57014` as retryable and keeps the row queued. `TxRewardCanonicalIndexDbTest` covers a reorg (unconfirm old, confirm new at the same chainlength); `ConfirmRewardCanonicalConflictTest` proves the pre-check writes nothing. The layer0 `VoteDirectionReconcileTest` fixture now stands the previous sibling down before confirming the new one, matching the production unwind. |

### High

| ID | Finding | Class | Status |
|---|---|---|---|
| **H1** | New `TransientCheckException` throw sites were not handled at every caller. One failed candidate read in `addAllUnconfirmedBlocks` cancelled the whole proposal. | `[local]` | **Fixed.** Candidate load / `hasMissingDependency` / `hasSpentInputs` / `checkBestExecutionChain` are wrapped per candidate; one failure increments `skipTransient` and continues. Covered by `ProducerSweepTransientSkipTest`. |
| **H2** | `addLedgerStakeCandidates` returned quietly on a ledger read failure, shrinking the election set and the fork-choice denominator on that node only. | `[rule]` | **Fixed.** The failure now raises `TransientCheckException`. Only an implementation that does not support the ledger (`UnsupportedOperationException`) returns empty. |
| **H3** | The H2 fork-point helpers (`safeRewardChainLength`, `previousRewardHash`) swallowed read errors and fell back to a different anchor. | `[local]` | **Fixed.** They raise `TransientCheckException`; `forkChoiceDenominator` rethrows it and `shorterBranchWinsVotes` propagates it instead of returning "candidate loses". `ForkChoiceDenominatorDeterminismTest` now asserts deferral. |
| **H4** | The bridge sent L0 anchor reorgs through `adoptBranchInOwnedBatch` under the chain lock, changing L0 deployment behaviour with no test or record. | `[rule]` | **Fixed/recorded.** The L0 path is intentional and now pinned by `AnchorWatcherL0ReorgTest` (non-ORDER network takes the lock and the adoption seam). Both chain kinds keep their historical transaction boundary via the helper. |

### K items carried from the uncommitted pass

| ID | Change | Class | Status |
|---|---|---|---|
| **K1** | Justification must outlive the 10-epoch vote lookback; burns must respect the epoch position. | `[rule]` | Kept and reworked by C1/C2. |
| **K2** | Six-hour chain lock replaced by a 60 s leased lock with heartbeat and crash recovery. | `[local]` | Kept; fencing added by C3. |
| **K3** | Sync connect runs under the chain lock; unique confirmed `txreward(chainlength)` index. | `[local]` | Kept; index conflicts made retryable by C4. |
| **K4** | STAKE deposit requires a BEACON (or genesis) parent. | `[rule]` | Kept. `StakeParentRuleTest` covers transfer parent, beacon parent and unreadable parent. |
| **K5** | Justification cache key/value atomicity. | `[local]` | Kept; the cache now also keys the inclusion tip. |
| **K6** | Epoch-boundary, churn and STAKE-parent reads raise retryable errors instead of returning 0/null. | `[local]` | Kept; caller audit below. |

### Medium (still open from 12-06)

These remain open and are not claimed fixed:

1. Queued blocks with tied positions never expire. The queue is ordered by
   `chainlength` only; a head full of tied dead rows is still only cleaned by
   the stale-parallel-beacon eviction path. A deterministic tie-break plus a
   TTL/archival rule is a follow-up.
2. The reward row's chainlength is deliberately derived from the parent row
   (`solidifyReward`), not from `RewardInfo`. This is the safer choice (the
   block's own claim must not displace the chain), but a mismatch is only
   logged/corrected, not rejected. Kept as-is.
3. The bootstrap-window proposer check now has a deterministic cap
   (`BOOTSTRAP_MAX_PROPOSER_SIGNATURE_CHECKS = 1024`). A network larger than
   that should be past the bootstrap window; the cap is recorded here rather
   than silently checking every deposit.

## Caller audit for the 12-07 throw sites

The new retryable throws are `TransientCheckException` (unchecked). The
following paths used to turn them into a verdict and now propagate/defer:

| Throw site | Nearest result-shaped catch | Disposition |
|---|---|---|
| `CasperService.epochBoundaryHash` | finality / leak / slot paths | `TransientCheckException` is rethrown by both overloads; leak evaluation catches and defers, finality returns without a verdict. |
| `CasperService.chainJustificationState` | finality, leak, signer source | Throws when the bounded walk cannot reach the first needed epoch and no chain-derived state exists. Callers defer; no `Invalid` verdict. |
| `PosTransitionService.churnUsage` / `churnCapReachedUsed` | confirm-time transition | Rethrown before the durable deferral write, so the whole confirmation retries at the same epoch. |
| `StakeService.stakeRecordFromBlock` | activation / validator set | Rethrown instead of `depositEpoch = 0`. |
| `ServiceBaseConfirmation.hasSpentInputs` | producer sweep / confirm | Rethrown; producer sweep skips the candidate (`ProducerSweepTransientSkipTest`), confirm defers. |
| `ServiceBaseConfirmation.checkStakeDepositSolidity` (parent read) | formal validation | Rethrown; parent absence is a normal FailState, a read failure is retryable. |
| `StakeService.burnVisibleOnAncestry` | historical bond weight / active set | Rethrown; a missing burn position is a deferral. |
| `DatabaseFullBlockStore.addLedgerStakeCandidates` | active-set read | Rethrown; no partial validator set. |
| `BlockStoreService.safeRewardChainLength` / `previousRewardHash` | fork-choice denominator | Rethrown; no local fallback anchor. |

## Decisions

1. **C1:** chain-derived forward state, no wire change. No justified checkpoint
   is added to `RewardInfo`; no new genesis field is required. The state is
   `jstate_<epoch>` plus the boundary/inclusion hashes.
2. **C3:** lease plus fencing (the alternative in the plan), not PostgreSQL
   session advisory locks. The lease remains recoverable in one minute after a
   kill, and fencing refuses the stale owner's commit. Advisory locks would
   require owning a physical session from the pool for the whole pass; the
   fence gives the safety property without changing pool lifecycle.
3. **Approval:** the stand-down recorded on 12-06 is treated as covering the
   new `[rule]` items in this pass as well (C1, C2, K4, H2, H4). The tree is
   still un-deployed and no genesis is running; the reset ships one image to
   every node.

## Verification run

All commands were run in the working tree after the changes above.

- `mvn -q -DskipTests package` — **pass** (all modules).
- `mvn -q -pl bigt-ai-servercore -am test` — **pass**: 630 tests, 0
  failures/errors, 0 skipped. Includes the real-PostgreSQL
  `TxRewardCanonicalIndexDbTest` (3 tests, including the new reorg case),
  `LeakFinalityDeterminismDbTest`, `BondBurnBranchVisibilityDbTest` (including
  the new later-slash-position case), `JustificationWindowTest`,
  `StakeBurnPositionBoundTest`, `StakeParentRuleTest`,
  `ForkChoiceDenominatorDeterminismTest`, `ChainLockCrashRecoveryTest`,
  `SyncConnectLockTest`, `ProducerSweepTransientSkipTest` and
  `ConfirmRewardCanonicalConflictTest`.
- `mvn -q -pl bigt-ai-bridge -am test` — **pass**: 17 tests, 0 failures/errors.
  Includes `AnchorWatcherL0ReorgTest` (1 test).
- `mvn -B verify` — `bigt-ai-core`, `bigt-ai-servercore` (630 tests),
  `bigt-ai-bridge` (17) and `bigt-ai-evm` (27) pass. `layer0-server` reports
  **19 failures + 1 error (20 total)**, the same count and the same
  environment-dependent classes as the 12-06 baseline:
  `BridgeServiceTest` (10), `PaymentServiceTest` (2 failures + 1 error),
  `PoSTest` (3), `SyncForkTest` (1), `EcToPqMigrationTest` (1),
  `CrossChainFlowTest` (1), `RewardServiceTest` (1). The three `PoSTest`
  finalization failures are the pre-existing finality-timing cases recorded
  on the untouched `77f9af76f` worktree in the 12-06 doc. A later full run
  additionally showed `SyncForkTest.branchLocalJustifiedCheckpointDoesNotPinTheShorterNode`
  failing at fixture creation ("beacon 2 must be created"); the same test
  passes in isolation on this tree and `SyncForkTest` is already in the
  environment-dependent baseline list. No failure traces to the consensus
  changes in this pass.
- `helper/check-layer-deps.sh` — **pass** (`layer-dependency guard: OK`).
- No `net.bigtai.l1.*` imports were added to servercore, layer0 or the bridge.

The multi-node drills (3-node, 5-node, seed outage) were **not** run in this
environment. They remain the release gate on the coordinated image.

## Open items / gaps

1. Medium queue-tie expiry (above) is not implemented.
2. The reward-row chainlength vs `RewardInfo` mismatch is intentionally kept
   as the parent-derived value; no rejection rule was added.
3. Existing full-chain deployments need the new `jstate_` seed to be built as
   they confirm epochs. A chain that starts beyond the bounded walk with no
   persisted state will defer finality until one exists; the reset (fresh
   genesis, one image) avoids that migration case.
4. Multi-node drills remain to be run on the final image.

## Latest review follow-up (second 2026-12-07 pass)

The first pass left four findings. They were fixed on top of the same working
tree; no earlier uncommitted change was reverted.

### 1. A saved `jstate_` row could permanently miss late votes — fixed

A state was persisted for `lastEpoch` even while the tip was still inside that
epoch. A vote for that epoch embedded later was never counted again, so a node
that saved early disagreed with a node walking fresh (the C1 fork). The same
pass also returned a partial answer when the walk was incomplete.

- `JustificationScan` now records the earliest target epoch of any vote
  embedded ABOVE the saved state's inclusion tip (`minNewTargetEpoch`) and
  whether that tip was reached (`frontierReached`).
- If new votes target an epoch at/below the seed epoch, the justification set
  is re-derived from the earliest affected epoch by walking down to that
  epoch's boundary again. Epochs below it are unaffected because no new vote
  targets them.
- If the saved inclusion tip cannot be reached on the reward walk, the seed is
  discarded and the whole set is derived from chain data.
- Any incomplete walk now defers with `TransientCheckException`; it is never
  returned to a caller and never persisted. The deferral carries the reason
  (cycle, step cap, missing block, unreadable header, off-ancestry inclusion
  tip).
- `JustificationLateVoteTest` saves the early state, embeds a late vote in the
  same epoch, and proves the next view counts it. The
  `EquivocationExclusionTest` fixture now models its branch floor as an INITIAL
  block, because a genuinely missing middle block is now a deferral.

### 2. A lost lease aborted as mass block deletion — fixed

`ChainLockLostException` is now caught before the generic connect-loop catch
and rethrown. The whole pass stops with every queued row retained; no entry is
archived or deleted by a stale owner.

The remaining check-then-commit window is closed with a transactional fence:
`BlockStoreInterface.selectLockobjectForUpdate` reads the lock row
`FOR UPDATE` inside the committing transaction (implemented in
`DatabaseFullBlockStore`). `runInOwnedBatch`, `saveChainConnected` and
`confirmDo` use it before commit, so a reaper either commits first (the token
differs and the commit is refused) or blocks until our commit. Test/legacy
stores without transactional rows fall back to the plain read.
`ChainLockCrashRecoveryTest` pins the abort disposition and the in-transaction
fence.

### 3. C2 burn position used the slashing container's creation position — fixed

`confiscateBond` and `applySlashingBlock` now accept an explicit
`burnPosition`. `PosTransitionService` passes the confirming beacon's
chainlength; the promotion path passes the already-confirmed chainlength. A
position that cannot be derived is a retryable `TransientCheckException` and is
never stored as `-1` (which read as "not burned"). The legacy overload still
derives from the container for callers without confirmation context.
`BondBurnBranchVisibilityDbTest.aSlashConfirmedLateBurnsAtTheConfirmingPositionNotItsParent`
covers a slash built on an epoch-5 parent but confirmed at cl 15: epoch 5 keeps
its weight and the burn is visible only at 15.

### 4. `SyncForkTest` investigation — resolved

- `SyncForkTest.branchLocalJustifiedCheckpointDoesNotPinTheShorterNode` passes
  in isolation and in the full class on this tree.
- The full-class failure was a different, stale test:
  `foreignInitialBlockFromSyncIsStored` asserted the pre-R7 behaviour (a foreign
  INITIAL stored as solid/confirmed). R7 deliberately refuses it; the test is
  renamed to `foreignInitialBlockFromSyncIsRefused` and now asserts refusal.
  The full `SyncForkTest` class passes 9/9.
- The 3-node, 5-node and seed-outage drills were not run here (no drill
  environment); they remain the release gate on the coordinated image.

## Verification (second pass)

- `mvn -q -DskipTests package` — pass (all modules).
- `mvn -q -pl bigt-ai-servercore -am test` — **634 tests, 0 failures, 0
  errors, 0 skipped**, including the real-PostgreSQL
  `BondBurnBranchVisibilityDbTest` (3), `TxRewardCanonicalIndexDbTest` (3),
  `LeakFinalityDeterminismDbTest`, and the new `JustificationLateVoteTest`.
- `mvn -q -pl bigt-ai-bridge -am test` — 17 tests, 0 failures/errors, including
  `AnchorWatcherL0ReorgTest`.
- `mvn -B verify` — core/servercore/bridge/evm pass. `layer0-server` reports
  **18 failures + 1 error (19 total)**, one fewer than the 12-06 baseline
  because the stale `SyncForkTest` case is fixed. All remaining failures are in
  the known environment-dependent classes: `BridgeServiceTest` (10),
  `PaymentServiceTest` (2 failures + 1 error), `PoSTest` (3),
  `EcToPqMigrationTest` (1), `CrossChainFlowTest` (1),
  `RewardServiceTest` (1). `SyncForkTest` now passes (9/9).
- `helper/check-layer-deps.sh` — pass (`layer-dependency guard: OK`).
- No `net.bigtai.l1.*` imports were added to servercore, layer0 or the bridge.

## Still open

1. Medium queue-tie expiry and the reward-row chainlength/`RewardInfo` mismatch
   remain as recorded above.
2. Multi-node drills (3-node, 5-node, seed outage) remain unrun: the Docker
   daemon is unavailable in this environment (`/var/run/docker.sock` is
   absent). They are the final release gate on the coordinated image.

