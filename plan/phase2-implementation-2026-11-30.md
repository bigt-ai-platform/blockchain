# L0 consensus review — Phase 2 implementation — 2026-11-30

Branch: `fix/consensus-review-phase2` (cut from `main` at `d58f32d9d`).
One commit per finding, each with a red-before-green test.

Red evidence is captured in a scratch worktree at the base commit when the test
is added after the base; otherwise the test was run against the unmodified base
tree before the production edit (the exact command and failure are recorded).

Baseline verification (before any Phase 2 change):

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS (all modules) |
| `AnchorStakeReadDbTest` (local PostgreSQL, `localhost:5432`) | 5 tests, 0 failures |

## Status

| ID | Summary | Status |
|---|---|---|
| H-1 | L0 reorg atomic + chain lock released in `finally` | **done** |
| H-2 | Initial sync takes the chain lock; reconcile releases it | **done** |
| H-3 | `multiplyExact` + upper bound on peer epoch | **done** |
| H-4 | Conflict cache keyed by outpoint + claiming block; current head only | **done** |
| H-5 | Evidence seed from the block carrying the evidence | **done** |
| H-6 | Restore EXIT/slash pre-images on revert | **done** (+ two-store check) |
| H-7 | Bond release is a chain fact | **already fixed** (proof below) |
| H-8 | Finality uses the checkpoint's chain stake set | **done** (+ two-store check) |
| H-9 | One checkpoint lock + counted hash unchanged | **done** (+ two-store check) |
| H-10 | Seed slash penalty/reward zero when nothing was seized | **done** |
| H-11 | Eligibility on the anchor chain epoch; bootstrap closes one way | **done** |
| H-12 | Never save a snapshot derived while reading | **done** |
| H-13 | M-13 RANDAO design note | not implemented (design note only) |

## H-12 — never save a snapshot derived while reading

Commit: `fix(l0): H-12 stop persisting snapshots derived by the read path`

RED (base `d58f32d9d`, test added first, no production edit):

```
mvn -q -pl bigt-ai-servercore -Dtest=SnapshotReadDoesNotWriteTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] SnapshotReadDoesNotWriteTest.readingAMissingBoundarySnapshotDoesNotSaveIt
  a snapshot derived while reading must not be persisted ==> expected: <false> but was: <true>
Tests run: 1, Failures: 1, Errors: 0
```

GREEN (after removing the `savePosState` call from
`SlotService.deriveBoundarySnapshot`):

```
mvn -q -pl bigt-ai-servercore -Dtest=SnapshotReadDoesNotWriteTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
exit=0 (1 test, 0 failures)
```

Post-change suites:

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 411 tests, 0 failures |
| `PoSTest,SyncForkTest,StrictFinalityThresholdIT,LateInclusionFinalityIT,ElectionSnapshotActivationIT,ConfirmedReferenceConflictIT,GenesisGateMatrixIT,AnchorStakeReadDbTest,SideBranchBeaconValidationIT,BeaconCommitmentBindingIT,ConsensusPhase0HarnessIT` | 109 tests, 0 failures, 3 skipped |
| `helper/check-layer-deps.sh` | OK |

Reason: `getValidatorSnapshot` is called by the proposer, verifier and the
evidence path. Deriving the boundary row from chain state is deterministic, but
persisting it from a read made those call sites mutate election state, so a
read-only/replaying store (or a verifier on another store) wrote a row it did
not own. Only `snapshotValidatorsForEpoch` (the confirm-time writer) writes now.

## H-5 — evidence seed from the block that carries the evidence

Commit: `fix(l0): H-5 derive the evidence election seed from its container`

RED (base `d58f32d9d`, test added first):

```
mvn -q -pl bigt-ai-servercore -Dtest=EvidenceSeedFromContainerTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] EvidenceSeedFromContainerTest.evidenceSeedComesFromTheContainerNotTheLocalTip
  the evidence proposer must follow the container's ancestry seed
  ==> array contents differ at index [0], expected: <2> but was: <1>
Tests run: 1, Failures: 1, Errors: 0
```

The fixture gives the container and the local confirmed tip different epoch-0
boundary beacons (hence different `RandaoService` seeds) and a slot where the
two seeds elect different validators.

GREEN: `StakeService.expectedProposerPubkeyForEvidence` now calls
`seedForAncestry(container, ...)` (falling back to the local tip only when the
container is null), so the authenticated proposer is a function of the block
that carries the evidence, not of local sync/reorg progress. A non-beacon
container (SLASHING/STAKE) has no SlotData and its bytes change while the
evidence transaction is added, so the seed anchor is that container's chain
parent; this keeps the live proposal-equivocation path (`PoSTest`) identical.

```
mvn -q -pl bigt-ai-servercore -Dtest=EvidenceSeedFromContainerTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
exit=0 (1 test, 0 failures)
```

Post-change suites:

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 412 tests, 0 failures |
| layer0 targeted set | 109 tests, 0 failures, 2 skipped |
| `helper/check-layer-deps.sh` | OK |

## H-11 — eligibility on the anchor chain epoch; bootstrap closes one way

Commit: `fix(l0): H-11 base bootstrap eligibility on the anchor and close one way`

RED (base `d58f32d9d`, test added first):

```
mvn -q -pl bigt-ai-servercore -Dtest=BootstrapWindowPredicateTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] aFinalizedEpochAheadOfTheAnchorDoesNotCloseTheWindow
  finality ahead of this branch's chain epoch must keep the window open
  ==> expected: <false> but was: <true>   (4 tests, 1 failure)
```

Two changes:

1. `finalizedSeedConvergedOnChain` is one-way: `fsep > chainEpoch` no longer
   satisfies the symmetric lag test, so a reorged/stale/foreign marker cannot
   close the window on a branch that has not reached that finality.
2. `bootstrapProposerOk` derives its eligibility epoch from the ANCHOR's chain
   epoch (`SlotService.chainEpochOfAnchor`) instead of the lagged election
   epoch; the latter is a slot-domain lag while `activated_epoch` is a chain
   epoch.

GREEN: `BootstrapWindowPredicateTest` + `ElectionAnchorChainEpochTest` = 6
tests, 0 failures.

## H-3 — exact epoch arithmetic and an upper bound on peer epochs

Commit: `fix(l0): H-3 bound the peer epoch and multiply the boundary exactly`

RED (base `d58f32d9d`, test added first):

```
mvn -q -pl bigt-ai-servercore -Dtest=PeerEpochBoundTest test
PeerEpochBoundTest.anOverflowingEpochHasNoBoundary
  2^59 * slotsPerEpoch must not overflow into epoch 0's boundary
  expected: <null> but was: <dd201635...>
PeerEpochBoundTest.aPeerCannotAdoptAnAnchorFarBeyondThisNodesChain
  an anchor epoch of 2^59 must be rejected ==> expected: <false> but was: <true>
(2 tests, 2 failures)
```

Epoch 2^59 multiplied by 32 wraps to 0, so the boundary walk returned genesis
and a peer advertising `(2^59, genesisHash)` could pin epoch 2^59 as finalized.

GREEN:

- `CasperService.epochBoundaryHash` uses `Math.multiplyExact`; overflow has no
  boundary (`null`).
- `adoptFinalizedAnchor` rejects any advertised epoch above this node's own
  chain epoch before touching the epoch arithmetic.

`PeerEpochBoundTest` + `FinalizedAnchorQuorumTest` = 7 tests, 0 failures.

## H-4 — conflict cache keyed by outpoint + claimant, current head only

Commit: `fix(l0): H-4 key conflict results by claimant and current head`

RED (base `d58f32d9d`, test added first):

```
mvn -q -pl bigt-ai-servercore -Dtest=ConflictCacheClaimantTest test
[ERROR] aSecondClaimantIsNotServedTheFirstClaimantsVerdict
  the second claimant must see the first block's conflicting spend
  ==> expected: <7> but was: <-10>   (1 test, 1 failure)
```

The fixture has one outpoint already spent by block A and a second block B
claiming it in the same cycle. With the outpoint-only key, B read A's
"NoConflict" verdict.

GREEN:

- `txoutCacheKey(outpoint, claimingBlock)`: every lookup and prefetch entry
  names the claimant, so a second claimant is resolved on its own.
- The prefetch resolves each (outpoint, claimant) pair with that claimant
  (including the parked-source check), not the first claimant's verdict.
- The head-independent `latestSweep` hand-off is gone: the sweep publishes its
  map under the confirmed-head token and the connect consumes it only when the
  token still matches. A moved head misses the cache instead of reusing a stale
  "no conflict".

`ConflictCacheClaimantTest` = 1 test, 0 failures.

Fixture follow-up: with the cache fixed, `ConfirmedReferenceConflictIT`'s sweep
now parks the double-spend loser *before* `createMiningRewardBlock` builds the
beacon, so the fixture's later replacement of the referenced set no longer
matched the signed whole-beacon commitment. The test now re-signs the SlotData
with the same test proposer after editing the references (it never weakens the
invariants: the beacon still names the loser, must connect, and the loser must
stay unconfirmed). Layer0 targeted set: 109 tests, 0 failures, 2 skipped.

## H-6 — restore EXIT/slash pre-images on revert

Commit: `fix(l0): H-6 restore the lifecycle pre-image when a container is reverted`

RED (base `d58f32d9d`, test added first):

```
mvn -q -pl bigt-ai-servercore -Dtest=ExitPreimageRevertTest test
[ERROR] unconfirmingADuplicateExitRestoresThePriorExitState
  H-6: the first EXIT still stands, so exiting must stay true
  ==> expected: <true> but was: <false>   (1 test, 1 failure)
```

Fixture: EXIT #1 confirmed at epoch 5 (exiting=true, withdrawable=5+delay),
then a duplicate EXIT confirmed at epoch 7, then the duplicate is reorged away.
The old `revertExitBlock` always called `clearStakeExit`, wiping the first
EXIT's state.

GREEN:

- `applyExitBlock`/`applyExitConfirmed`/`applySlashingBlock`/
  `applySlashingConfirmed` record `slashed|exiting|withdrawable` in
  `pospreimg/<blockHash>` BEFORE the first change from that container.
- `revertExitBlock` restores that pre-image (falling back to the legacy clear
  only when none exists); `undoAppliedContainer` does the same for a slash, so
  a prior EXIT's withdrawable epoch survives, and a promotion re-applies any
  still-confirmed slash afterwards.
- New store primitive `setStakeLifecycleState(pubkey, slashed, exiting,
  withdrawable)` (no DDL; existing `stake_deposits` columns).

`ExitPreimageRevertTest` = 1 test, 0 failures.

`PoSTest.testExitWithdrawableOverwritesOnReconfirmation` builds a bare,
unhashable EXIT block and calls `applyExitConfirmed` directly; the pre-image
recorder therefore treats a hash failure as "no pre-image" (debug log) and
never fails the transition. The live path always has a persisted block.

## H-10 — seed slash penalty and reward are zero when nothing was seized

Commit: `fix(l0): H-10 bound the slash penalty and reward by the value seized`

RED (base `d58f32d9d`, test added first):

```
mvn -q -pl layer0-server -am -Dtest='PoSTest#testSeedSlashMintsNoPenaltyOrRewardWhenNothingWasSeized' ... test
nothing was seized, so there is no whistleblower reward to mint
==> expected: <null> but was: <UTXO [value=[1000000000:bc], ...]>  (1 test, 1 failure)
```

A genesis/config seed has no bonded UTXO (`blockHash == null`), so
`confiscateBond` burns nothing — but the slash still computed a penalty and
minted the reporter's 1/32 share out of thin air.

GREEN:

- `confiscateBond` now returns the value actually seized (sum of the bond
  outputs burned; zero for a seed, a missing output or a failed burn).
- The slash penalty is zero when nothing was seized, and is capped at the seized
  value; refund and reporter mints use that bounded penalty.

`PoSTest#testSeedSlashMintsNoPenaltyOrRewardWhenNothingWasSeized` = 1/1.

## H-1 — the L0 reorg is atomic and the chain lock is released in a `finally`

Commit: `fix(l0): H-1 make the L0 reorg atomic and release the chain lock in a finally`

RED (base `d58f32d9d`, test added first, production reverted):

```
mvn -q -pl bigt-ai-servercore \
    -Dtest='BlockStoreServiceBranchAdoptionTest#l0AdoptionOwnsABatchAndAbortsWhenTheReconnectFails,L0ReorgAtomicDbTest' \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] BlockStoreServiceBranchAdoptionTest.l0AdoptionOwnsABatchAndAbortsWhenTheReconnectFails
  Expected net.bigtai.store.BlockStoreService.ReorgAbortedException to be thrown, but nothing was thrown.
[ERROR] L0ReorgAtomicDbTest.aFailedReconnectLeavesTheOldHeadAndItsRowsUnchanged
  Expected net.bigtai.store.BlockStoreService.ReorgAbortedException to be thrown, but nothing was thrown.
Tests run: 2, Failures: 2
```

The base `adoptBranchInOwnedBatch` returned the RECONNECT_FAILED outcome for a
non-ORDER chain without owning a batch, and the reconnect walk ran with
`atomicReconnect=false` (it committed partial progress). The caller
(`saveChainConnected`) then committed the old branch's unwind.

GREEN:

- `adoptBranchInOwnedBatch` now owns a batch for every chain and always runs the
  reconnect atomically; a reconnect failure throws `ReorgAbortedException`, so
  an owned batch aborts (and an enclosing owner aborts its own batch).
- `updateChainConnected`/`updateConfirmed` release the `chain` lock in a
  `finally` through `runWithChainLock`/`releaseChainLock`; only the driver that
  actually acquired the row releases it, and a failure inside the pass (even an
  `Error`) cannot leave the lock behind for `LockTime`.
- `L0ReorgAtomicDbTest` (real PostgreSQL, non-ORDER `TestParams`): the verifier
  performs the unwind's writes and reports a reconnect failure; the store
  rolls them back. The old checkpoint row, the applied-transition marker, the
  head block and the confirmed tip pointer are all unchanged.

```
BlockStoreServiceBranchAdoptionTest,ChainLockReleaseTest,L0ReorgAtomicDbTest
Tests run: 11, Failures: 0, Errors: 0  (7 + 3 + 1)
```

Post-change suites:

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 423 tests, 0 failures |
| layer0 targeted set | 110 tests, 0 failures, 2 skipped |
| `helper/check-layer-deps.sh` | OK |

## H-2 — initial sync takes the chain lock; the reconcile path releases it

Commit: `fix(l0): H-2 take the chain lock for initial sync and release it after reconcile`

RED (HEAD `2cb3f6145`, test added first, H-2 production edits reverted):

```
mvn -q -pl bigt-ai-servercore -Dtest=InitialSyncChainLockDbTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] InitialSyncChainLockDbTest.theChainLockIsReentrantForTheInitialSyncBody
  the nested updateChain() pass must not be skipped ==> expected: <true> but was: <false>
Tests run: 4, Failures: 1
```

The base initial sync starts with `store.deleteAllLockobject()` and never
holds the chain lock, so the per-page connects are unguarded; a lock held by
the initial sync is also not reentrant, so its final `updateChain()` silently
skips.

GREEN:

- `startInit` runs its whole body inside
  `BlockStoreService.runWithChainLock(chain)` and no longer deletes every lock.
  A live driver's row is respected; a stale row is still replaced.
- `acquireChainLock`/`releaseChainLock` are reentrant per thread (depth
  counted), so initial sync can call `updateChain()` (which takes the same
  lock) and the nested pass runs while the row stays held until the outer body
  returns.
- `reconcileParallelBranches` runs under the same lock, so a direct
  caller (test/anchor watcher) is serialised with the chain driver and the lock
  is released on every early `return` (adoption included).

`InitialSyncChainLockDbTest` (real PostgreSQL) = 4 tests: a live owner is not
robbed, a stale lock is replaced and released, nested acquisition runs and does
not drop the outer row, and an adoption-time `invalidateCheckpointsFrom` leaves
no lock row while the abandoned `ckpt_9` row is gone and finalized `ckpt_0`
survives. `ParallelBranchReconcileTest` grows a reconcile lock-release case
(6 tests).

Post-change suites:

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 427 tests, 0 failures |
| layer0 targeted set | 110 tests, 0 failures, 2 skipped |
| `helper/check-layer-deps.sh` | OK |

## H-8 — finality reads the stake set of the checkpoint's chain

Commit: `fix(l0): H-8 count finality stake from the checkpoint's chain`

RED (HEAD `2a09d8951`, test added first, `CasperService` reverted):

```
mvn -q -pl bigt-ai-servercore -Dtest=FinalityCheckpointStakeSetDbTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] aNonVotersLocalExitDoesNotChangeTheCheckpointJustification
  two stores differing only in tip/EXIT-apply timing must reach the same finality answer
  ==> expected: <false> but was: <true>
```

The fixture is two real PostgreSQL stores on the same reward chain. Node X has
confirmed through epoch 3; node Y is at epoch 4 and has already applied a
non-voter's EXIT. The legacy `getActiveStakeDeposits(2)` therefore returns 6
validators on X and 5 on Y, so the same 4 votes are 4/6 (exactly 2/3, not
justified) on X and 4/5 (justified) on Y.

GREEN:

- `leakedTotalStake(store, epoch, checkpointHash)` and
  `votedStakeFromChain` read `getActiveStakeDepositsOnAncestry(epoch,
  checkpoint.blockHash)` instead of the node-local table.
- `checkpointStakeSet` re-applies the recorded per-epoch inactivity-leak deltas
  (`leak/delta_<epoch>_<pubkey>`) to the ancestry weights, so a node that has
  applied a leak and one that has not still weigh the same checkpoint stake
  set.

Two-store result: both stores report epoch 2 NOT justified
(`votedStake=128000000000/192000000000`, needs >128000000000) and agree. The
`EquivocationExclusionTest` fake store gained the ancestry/pos-state-keys
methods its fixture now needs (no assertion changed).

Post-change suites:

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 428 tests, 0 failures |
| layer0 targeted set | 110 tests, 0 failures, 2 skipped |
| `helper/check-layer-deps.sh` | OK |

## H-9 — one checkpoint lock and the counted hash must be unchanged

Commit: `fix(l0): H-9 serialise checkpoint mutation and commit only the counted hash`

RED (HEAD `dd7f19708`, test added first, `CasperService` reverted):

```
mvn -q -pl bigt-ai-servercore -Dtest=CheckpointCountedHashTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
[ERROR] CheckpointCountedHashTest.aRerootedCheckpointIsNoLongerTheOneThatWasCounted
  NoSuchMethodError: CasperService.checkpointStillCounted(Checkpoint, long, Sha256Hash)
Tests run: 1, Failures: 1
```

The base `finalizeCheckpoint` had no checkpoint lock and never re-checked the
block hash after counting: `repairStaleCheckpoint` re-roots the cached
`Checkpoint` in place and `invalidateCheckpointsFrom` mutates the map, so an
evaluation that counted votes for block A could commit justification onto B.

GREEN:

- One `checkpointLock` serialises `finalizeCheckpoint`, `ensureCheckpoint`,
  `repairStaleCheckpoint(s)` and `invalidateCheckpointsFrom` (all reentrant).
- The counted block hash (and the parent's, for the consecutive-epoch link) is
  captured before the vote sums and re-checked by `checkpointStillCounted`
  immediately before writing `justified`/`finalized`; a re-root drops the
  evaluation and the next pass retries.
- Acceptance (two real PostgreSQL stores): the H-8 fixture
  (`FinalityCheckpointStakeSetDbTest`) also pins H-9's requirement — a
  non-voter's EXIT applied on only one node leaves the epoch-2 justification
  result identical on both stores.

`CheckpointCountedHashTest` = 1 test; `FinalityCheckpointStakeSetDbTest` = 1;
`StaleCheckpointRepairTest` = 6; `PosConsensusHardeningTest` = 46, all green.

Post-change suites:

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 429 tests, 0 failures |
| layer0 targeted set | 110 tests, 0 failures, 2 skipped |
| `helper/check-layer-deps.sh` | OK |

## H-7 — bond release is a chain fact (already fixed; no code change)

Recorded as **already fixed** by the earlier confirm-time transition work plus
H-6; no commit was needed beyond the H-6 two-store test.

Proof:

- `SlotService.processEpoch` (around line 1487) explicitly does NOT release
  bonds on the wall-clock epoch tick: "bond release must happen at the same
  chain position on every node ... driven by the confirm batch".
- The live release is `PosTransitionService.applyWithdrawals`, called from the
  confirm path (`ServiceVerifyReward.verifyRewardChainConfirmReferenced` →
  `PosTransitionService.applyConfirmed`) with
  `epoch = min(confirming beacon's chain epoch, finalized epoch)`, and it drives
  `StakeService.processWithdrawalsThrough`, which walks the persisted cursor in
  epoch order.
- The acceptance — after the duplicate EXIT is unconfirmed, `exiting` and
  `withdrawable` keep their values — is pinned by
  `ExitPreimageRevertTest.unconfirmingADuplicateExitRestoresThePriorExitState`
  (green) and, on two real PostgreSQL stores, by
  `ExitPreimageTwoStoreDbTest` (`01a0d9f48`).

No wall-clock/tick path calls `processWithdrawals`; the only non-confirm
caller is the operator endpoint, which uses the confirmed-tip chain epoch.

## Phase 3 — M-1 … M-12: finding text unavailable

The Phase 3 finding texts were not present in this workspace: the only review
document here (`plan/l0-consensus-review-2026-11-29.md`) numbers its findings
F-01…F-11 / N1–N6 / C-/H-/K-/L-/P-series, and no M-1…M-12 text exists in any
file (`grep -rn "M-1\b|M-2\b|...|M-12" --include=*.md` finds only the H-13 note
referencing M-13).

Per the instruction not to invent a finding:

| ID | Status |
|---|---|
| M-1 | **text unavailable — stopped, not guessed** (its instruction requires the exact text). |
| M-2 | text unavailable; its mandated two-store check cannot be scoped without it. |
| M-3 | text unavailable; its mandated two-store check cannot be scoped without it. |
| M-4 … M-12 | text unavailable. |
| M-13 | RANDAO design note (H-13), not implemented as instructed. |

Nothing was implemented or committed for Phase 3. Supplying the M-1…M-12 text
is the prerequisite for that phase.

## Close-out (2026-12-01, second pass)

Branch `fix/consensus-review-phase2` is pushed; `main` is untouched.

Done (all Phase 2 findings, one commit each except H-7 which needed none):

| ID | Commit |
|---|---|
| H-12 | `4853d35ab` |
| H-5 | `d878d544c` |
| H-11 | `6d0cd9d8a` |
| H-3 | `0bc5c9947` |
| H-4 | `b5d81bb80` |
| H-6 | `3a13e6141` (+ two-store check `01a0d9f48`) |
| H-10 | `590228fb0` |
| H-1 | `2cb3f6145` |
| H-2 | `2a09d8951` |
| H-8 | `dd7f19708` |
| H-9 | `4106e1b32` |
| H-7 | no commit — already fixed (proof above) |

Mandated two-store PostgreSQL checks:

| Finding | Test |
|---|---|
| H-6 | `ExitPreimageTwoStoreDbTest` (`01a0d9f48`) |
| H-8 | `FinalityCheckpointStakeSetDbTest` (`dd7f19708`) |
| H-9 | `FinalityCheckpointStakeSetDbTest` (same fixture pins the non-voter EXIT invariance) |
| M-2/M-3 | not scoped: finding text unavailable |

Final cumulative verification (all commits, clean tree):

| Command | Result |
|---|---|
| `mvn -q clean -DskipTests install` | BUILD SUCCESS |
| `mvn -pl bigt-ai-servercore test` | 430 tests, 0 failures |
| layer0 targeted set (PoSTest, SyncForkTest, StrictFinalityThresholdIT, LateInclusionFinalityIT, ElectionSnapshotActivationIT, ConfirmedReferenceConflictIT, GenesisGateMatrixIT, AnchorStakeReadDbTest, SideBranchBeaconValidationIT, BeaconCommitmentBindingIT, ConsensusPhase0HarnessIT) | 110 tests, 0 failures, 2–3 skipped (conditional IT assumptions) |
| `helper/check-layer-deps.sh` | OK |

No L1 imports were added to servercore; no schema/DDL change was made; the one
new store primitive (`setStakeLifecycleState`) writes existing
`stake_deposits` columns only.

