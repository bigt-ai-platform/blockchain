# L0/ORDER consensus review implementation — 2026-12-05 findings

Review input: the 2026-12-05 pass over finality, fork choice, block validation
and staking/slashing. Baseline: `2ada911f4`.

**Status: local fixes implemented in the working tree. The user approved the
follow-up and the rule changes ("do it"); VAL-1 and VAL-2 are now in this tree
and still require one coordinated image plus a fresh L0/ORDER genesis. The
earlier V1–S8 rule batch was not re-added (its descriptions are not in the
repo). No commit, image, genesis or deployment was produced.**

## Approval boundary

`AGENTS.md` requires explicit approval before an L0 consensus-rule change. The
plan's "Decisions needed" (Phase B/C approval, V3 key-reuse answer, S1 approach)
was never answered, so the rule changes that were previously staged in this
tree were reverted. They are **not** part of this change set:

- **Deferred `[rule]` items:** V1, F1, F3, F4, V2/S4, V4, S1, S2, S3, S6, S7,
  V3, F9, S8.
- The related production edits (`AttestationData`, `SlotDataCodec`,
  `StakeService`, `ServiceBaseCheck`, `DatabaseFullBlockStore`) and the
  `BeaconMalleabilityTest` / `LeakFinalityKeyRoundTripTest` tests were removed
  from the working tree.
- Consequently the S1/S2 acceptance cases ("genesis-parent STAKE activates at
  epoch >= 26", "slash -> withdraw -> re-stake is rejected") and the V3
  cross-genesis vote case remain **blocked**, not silently passed.

## Implemented local fixes (no consensus-rule change)

| ID | Class | Change | Test |
|---|---|---|---|
| **F2 / S5** | local | `PosTransitionService.applyUnconfirmed` rethrows a failed inactivity-leak revert (both `TransientCheckException` and a wrapped `BlockStoreException`). A half-reverted leak aborts the unwind instead of being committed. | `LeakDeferralOrderTest.applyUnconfirmedAbortsWhenTheLeakRevertFailsPartWay` |
| **R1** | local | The confirmed reward head is read from the store, not the cache, on the reorg/reward path; a missing/unconfirmed reward parent defers. Reward caches are cleared after both commit and rollback on the connect, owned-reorg and reconcile paths, and after the unconfirm batch. | real-PostgreSQL `L0ReorgAtomicDbTest.aFailedReorgLeavesTheTipUnchangedAndTheRetryConfirmsOnlyTheNewBranch`; existing `SpentCheckFailsClosedTest` |
| **R2** | local | A retryable reconcile abort now backs off that candidate and advances the rotating seed offset, so every pass no longer re-runs the same full unwind. | no new dedicated test (existing `ReconcileLockLossTest` / `BlockStoreServiceBranchAdoptionTest` cover adjacent paths) |
| **R3** | local | Abandoned-branch checkpoint invalidation is attached to the adoption's after-commit work, so a rolled-back reconnect cannot drop a justified checkpoint in memory. | existing reorg transaction tests |
| **F5** | local | `adoptFinalizedAnchor` runs under `ChainStateLock`, not only on the service instance. | `FinalizedAnchorChainLockTest.adoptionWaitsForTheSharedChainStateMonitor` |
| **F6** | local | A failed `pending_` read aborts the batch; a later leak epoch is re-queued while an earlier epoch is still pending. | `LeakDeferralOrderTest` pending-order cases |
| **F7** | local | Chain-equivocation rows are deduplicated on `(epoch, anchor, vkey)`, so a second branch's row is written for the same validator/epoch. | `EquivocationExclusionTest.theSameValidatorIsRecordedForEveryBranchAnchor` |
| **F8** | local | `FinalityOracle` requires the checkpoint's reward row to be confirmed and canonical at that chainlength. | `FinalityOracleTest` (schema/inserts updated to the confirmed columns) |
| **R5** | local | GHOST fork-point chainlength/reward-parent helpers propagate read failures as `TransientCheckException`; fork-order preference no longer turns a read error into a tie. | existing fork-choice tests |
| **R4** | local | The connect/check write path takes `ChainStateLock` before the first transaction write; a batch sets `lock_timeout` (`pos.db.lockTimeoutMs`, default 5 s); lock timeout (55P03) is retryable; `jstate_` writes are suppressed while a chain-write batch is open. | existing store/connect tests |
| **R6** | local | The attestation duty derives its target checkpoint read-only through `CasperService.attestationCheckpoint`, without waiting on the reorg monitor. | `FinalizedAnchorChainLockTest.attestationTargetDoesNotWaitForTheChainStateMonitor` |
| **V5** | local | `ValidatorPubkeyIndex` caches misses for a bounded TTL so a junk beacon cannot force a stake-table walk on every retry; a later registration still resolves. The bootstrap proposer loop remains capped and verifies only the elected proposer. | `ValidatorPubkeyIndexMissCacheTest` |
| **V6** | local | The sync beacon path verifies the transaction merkle root/body before queueing, so a tampered body cannot take the valid beacon's queue slot. | `SyncUnrequestedBlockTest.aTamperedBeaconBodyIsRejectedBeforeItCanTakeAQueueSlot` |

## Follow-up review (second pass, same day)

Four read-only reviews (finality, fork choice/sync, validation, staking)
re-checked the tree above. Fixed here, all `[local]`:

| ID | Change | Test |
|---|---|---|
| **FIN-1** (regression from R6) | The duty no longer caches the chain epoch's checkpoint, so the cache-only `isCanonicalCheckpoint` made validators abstain almost every slot. The duty now also accepts the boundary derived from the confirmed chain. | `FinalizedAnchorChainLockTest.anUncachedButDerivableChainEpochTargetIsCanonical` |
| **STK-1** | The unwind sets beacon chainlength to -1 before `PosTransitionService.ordered`, so reverts ran in hash order and a two-epoch leak revert could restore a burned bond. Order now falls back to the beacon's `RewardInfo`; a burned (not deleted) leak mint now counts as superseded. | `LeakDeferralOrderTest.unwindOrderUsesTheBeaconPositionAfterTheUnconfirmClearedIt`, `aBurnedLeakMintCountsAsSuperseded` |
| **STK-4** (regression from F6) | A `pending_` leak row whose boundary was unwound is dropped instead of applied from the dead branch or blocking later epochs. | `LeakDeferralOrderTest.aPendingLeakOnAnUnwoundBoundaryIsDropped` |
| **FC-3** (regression from R4) | 25P02 (transaction aborted after a swallowed lock timeout) is retryable, so the winning beacon is kept queued, not archived. | `ChainLockCrashRecoveryTest.anAbortedTransactionAfterASwallowedLockTimeoutIsDeferred` |
| **FC-4** (R2 incomplete) | Any failure escaping a reconcile candidate (unwind, fork-choice read, store) backs it off and advances the seed. | `ReconcileLockLossTest.aFailureOutsideTheOwnedBatchBacksOffAndAdvancesTheSeed` |
| **FIN-5 / FC-5** (R3 incomplete) | `repairStaleCheckpoints` / `demoteOrphanedJustified` after an adoption run in the after-commit work, under the chain-state monitor. | existing reorg tests |

Second batch (user approved the follow-up and the rule changes):

| ID | Class | Change | Test |
|---|---|---|---|
| **FIN-4 / FC-7** | local | An unreadable `finalizedEpochOnAncestry` / withdrawal finality aborts the batch instead of becoming `-1` (no release). A store failure in `applyWithdrawals` is a `TransientCheckException`. | `ReadFailureIsNotAVerdictTest.ancestryFinalityDefersOnAStoreFailure` |
| **FC-1** | local | The reconnect's conflict-cache token reads the batch connection's confirmed head, not the JVM-wide cache. | existing reconnect tests |
| **FC-2** | local | Parallel solidify is disabled inside an open chain-write batch, so verdicts use the batch connection. | existing reconnect tests |
| **FC-6** | local | A stored block that reaches FailState is deferred (kept queued), not dropped. | existing connect tests |
| **VAL-3** | local | The embedded-attestation verdict cache is keyed by block hash, not the incomplete `SlotData` message hash. | existing C5 tests |
| **VAL-4-ish / VAL-5 / VAL-8** | local | Slashing-evidence snapshot/proposer and stake chain-position reads defer on a store failure instead of returning null/epoch 0. | `ReadFailureIsNotAVerdictTest.stakeChainPositionDefersOnAStoreFailure` |
| **FIN-3** | local | Peer finalized-anchor adoption requires local checkpoint or chain-derived justification; the genesis-only exemption is gone. | `AdoptAnchorTest.aDerivableBoundaryWithoutLocalJustificationIsNotAdopted` |
| **VAL-1** | `[rule]` (tightening) | `Block.verifyTransactions` rejects duplicate transaction hashes and an outpoint spent twice in one block. | `BlockTest.aDuplicatedTransactionIsRejected` |
| **VAL-2** | `[rule]` | A beacon must carry exactly one SlotData; a second carrier is rejected by slot-data validation and both reward checks. | `MultipleSlotDataRejectedTest` |

Third batch:

| ID | Class | Change | Test |
|---|---|---|---|
| **FIN-2a** | `[rule]` | `fstate_` is keyed by the beacon that evaluates the epoch, `boundary(epoch+1)`, not the future lookback freeze block. The fast path now hits across passes. | `LeakDeferralOrderTest.leakFinalityKeyIsStableAcrossEvaluationBeacons` |
| **FIN-2b** | `[rule]` | A truncated ancestry walk that DID find a finalized epoch is usable evidence; only "not complete and nothing found" defers. | existing leak tests |
| **FIN-2c** | `[rule]` | A stall longer than the vote lookback carries the last finalized epoch forward and evaluates only the current epoch, instead of deferring forever. | `LeakDeferralOrderTest.aStallLongerThanTheVoteLookbackStillAppliesTheLeak` |
| **STK-2** | `[rule]` | A confirmed STAKE whose transition is still queued (churn deferral/retry) keeps its bond output guarded, so it cannot be spent before the apply writes the bond. | `PendingStakeBondGuardTest` |
| **C-10 follow-up** | local | The unwind now returns the epochs to invalidate; the reorg attaches the (in-memory) checkpoint invalidation to the after-commit work, under the chain-state monitor. A rolled-back batch keeps the restored branch's checkpoints. | existing reorg tests |
| **VAL-4 (local half)** | local | A store failure during `ValidatorPubkeyIndex` lookup throws `PubkeyLookupException` instead of being cached as a miss; `ServiceBaseCheck` converts it to a deferral. (The branch-membership half remains H7.) | `ValidatorPubkeyIndexMissCacheTest.aFailedLookupPropagatesAndIsNotMemoizedAsAMiss` |
| **STK-3** | `[rule]` | With a confirming beacon, each epoch's withdrawal set is read from the finalized boundary on that ancestry: the deposit must be confirmed there, and `withdrawableEpoch` is re-derived from the branch-keyed EXIT/SLASH ledgers (confirming beacon's epoch + delay). The stored row value is a legacy fallback only when no branch record exists. A boundary that is not derivable defers the batch. | `WithdrawalBranchDerivationTest` |
| **VAL-7** | `[rule]` | `SettlementReferences.confirmationChainlengthOnAncestry` returns the confirming beacon's chainlength from the spending block's reward ancestry; the refund guard uses it instead of this node's `blocks.chainlength`. Missing ancestry defers. | `ConfirmationPositionOnAncestryTest` |
| **VAL-6 (local half)** | local | A missing CROSSTANGLE input is a `MissingDependencyException`, and `L0AnchorHandler` maps transient/missing state to a deferral instead of `FailState`. (Config-driven signer/quorum sets remain an operator-consistency requirement.) | layer0 build |
| **VAL-4/H7 (key half)** | local | On an index miss, `ValidatorPubkeyStore` scans the confirmed-STAKE ledger and resolves the attester key from the stored STAKE block, so a branch this node never applied can still authenticate its votes. | `ValidatorPubkeyLedgerResolutionTest` |

## Review of the pushed commit `d843bc856`

Three read-only reviews of the pushed commit found regressions in it. Fixed:

| Finding | Fix | Test |
|---|---|---|
| C-10 invalidation lost on the same-slot/same-chainlength supersession paths | `unconfirmBlocks` records epochs into `deferredCheckpointEpochs`; `deferredMempoolAction` (the after-commit hook every adoption path already settles) runs them; a failed reconnect drops them | existing reorg tests |
| R4 `lock_timeout` applied to every batch write (mempool, API, sync) | new `BlockStoreInterface.boundChainWriteLockWait()`; only chain-connect and owned reorg batches set it | existing store tests |
| FC-2 disabled parallel solidify on the normal connect path | only during the reorg reconnect (`inReorgReconnect`) | existing reconnect tests |
| FC-4 failure before a candidate exists repeated the same seed; back-off map unbounded | next offset set before `walkBranchTip`; expired entries pruned | `ReconcileLockLossTest` |
| FIN-2 fast/slow leak paths could compute different amounts | incremental fast path removed: every node derives from the boundary's ancestry; a truncated walk counts only when it stopped at the shared step cap | `LeakDeferralOrderTest` |
| FIN-1 a stale cached checkpoint could be signed | the derived boundary is authoritative; a cached hash counts only when underivable AND still reward-confirmed | `FinalizedAnchorChainLockTest` |
| FIN-3 adoption refused for epochs deeper than the vote lookback | an epoch at least a lookback below our own chain epoch whose boundary is our confirmed block is adoptable | `AdoptAnchorTest` |
| FinalityOracle fallback bypassed the F8 canonical check | with a reward row, only the canonical check decides; two confirmed rows at one height are not canonical | `FinalityOracleTest` |
| STK-3 refund locks never released | lock rows pass through with their stored epoch | `WithdrawalBranchDerivationTest.aRefundLockIsStillReleasedOnTheBranchDerivedPath` |
| STK-3 same-key re-deposit inherited the old exit/slash | ledger records below the deposit's confirmation position are ignored | (logic) |
| STK-3 duplicate SLASHING pushed the release back; walks to genesis | earliest event per kind; walks bounded by the event's own position; a missing dependency now aborts instead of silently stalling the cursor | `WithdrawalBranchDerivationTest` |
| STK-2 node-local failure-retry marker guarded bonds | only the churn-deferral flag (last byte = 1) guards | `PendingStakeBondGuardTest` |
| VAL-7 parsed a non-beacon spender's tx 0 as `RewardInfo` (deferred forever / author-chosen branch); unbounded walk | anchor = parent beacon/genesis (`spendRewardAnchor`); walk bounded by the container's own position | `ConfirmationPositionOnAncestryTest` |
| VAL-4 key-lookup failure dropped votes in GHOST/justification | `PubkeyLookupException` → `TransientCheckException` in both readers; recognised by `isTransientFailure` | `ValidatorPubkeyIndexMissCacheTest` |
| VAL-4 per-miss ledger scan was a DoS amplifier | scan removed; the deposit key is indexed when a STAKE is confirmed | `ValidatorPubkeyLedgerResolutionTest` |
| VAL-1 merged batch blocks could repeat a tx / double-spend and wedge the queue | `admitToMergedBatch` first-wins de-duplication | `BlockSaveServiceBatchShapeTest.aMergedBatchDropsRepeatedTransactionsAndDoubleSpends` |

Not changed (reviewed and accepted, or deferred): 25P02 can retry a
deterministic swallowed SQL error while the row stays the next canonical beacon
(bounded only by cutoff eviction); the BlockEvaluation cache is still fully
cleared on every deferred row (correctness over performance); FC-1 is a no-op
because the cached reward lookup is a self-invocation; `leakMintSuperseded`
treats any burn as superseding (low, unlikely path); a leak stall longer than
the 4096-step cap with nothing found still defers.

Open from this pass: the full H7 branch-derived membership/election set
(`plan/h7-branch-membership-2026-12-09.md`), the config-to-chain-parameter move
for VAL-6's anchor signer/quorum/disabled-chain sets, and the FC lower-priority
notes.

## Verification run

- `mvn -q -DskipTests package` — pass.
- `mvn -B -pl bigt-ai-servercore -am test` — pass: core 481 (8 skipped),
  servercore 697, 0 failures/errors.
- `mvn -B verify` — core, servercore, bridge and evm pass; `layer0-server`
  ends at the known environment baseline (19 failing tests; 18F+1E without a
  database, 17F+2E with the local PostgreSQL). `SyncForkTest` 9/9 and
  `ValidatorDutyTest` 4/4 pass inside that run.
- PostgreSQL two-store determinism: `WithdrawalBranchDeterminismDbTest` — two
  stores with the same finalized chain but different local
  `withdrawableEpoch` values (100 vs 3) release the same deposit and record the
  same `rel_<epoch>` set. Run against the local PostgreSQL (root/test1234).
- Second-batch regression tests: `BlockTest.aDuplicatedTransactionIsRejected`,
  `MultipleSlotDataRejectedTest`, `ReadFailureIsNotAVerdictTest` (6),
  `AdoptAnchorTest` (4), `LeakDeferralOrderTest` (10),
  `ChainLockCrashRecoveryTest`, `ReconcileLockLossTest` — pass.
- `LateInclusionFinalityIT` — 2/2 pass.
- `helper/check-layer-deps.sh` — pass.

## Gaps / not run

- **Rule items:** all of V1, F1, F3, F4, V2/S4, V4, S1, S2, S3, S6, S7, V3,
  F9 and S8 remain unimplemented here. They need explicit approval, one
  coordinated image and a fresh L0/ORDER genesis. Their acceptance tests and
  the two-store real-PostgreSQL determinism checks were not added because the
  production changes are not in this tree.
- **Release drills:** the 5-node `run-tests.sh`, the fault/seed-outage drills
  and `helper/fulltest/leak-drill-5.sh` were not run. The leak drill is the gate
  for F1, which is not shipped in this change set.
- **R2:** the backoff/seed-advance path is implemented but has no dedicated
  regression test yet. **R3** is covered only by the existing reorg
  transaction tests, not by an injected mid-batch failure test.
- No commit, image, genesis or deployment was produced.
