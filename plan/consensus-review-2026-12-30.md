# Snapshot and state-root review C1-C7, 2026-12-30

Scope: the snapshot, floor, inactivity-leak, validator-seat and import
implementation in `plan/consensus-state-snapshot-history-compaction.md`.
Baseline: `33767a02f` on branch `consensus-reset`.
Fix commit: `426ebcaf1` (`fix(snapshot): close C1-C7 review findings`).
Evidence: `plan/verification/2026-12-30-consensus-reset-review/README.md`.

Result: C1-C7 are resolved in code and tests. The plan was updated to match
the resolved rules (R4, R24, Appendix A.7, A.10, §16.3 and disposition history
§16.17). No production chain was reset, deployed, upgraded or re-cut.

| Finding | Status | Resolution |
|---|---|---|
| C1 canonical checkpoint epoch | resolved | `SnapshotStateCollector.collect(checkpoint, logicalEpoch)` and `SnapshotComputation.compute(..., logicalCheckpointEpoch, ...)` validate and use the canonical logical epoch selected for the checkpoint, permitting only the missed-slot boundary case (`logicalEpoch == derivedEpoch + 1` with non-exact chainlength and matching canonical boundary hash). `SnapshotCommitmentService` and `SnapshotRootCache` pass the selected epoch. `LookbackStateBuilder` requires `highestFinalizedEpoch <= checkpointEpoch - 1`. |
| C2 candidate selector special case | resolved | Removed the candidate-only `epoch - 2` exact-boundary path. Candidate and stored-beacon paths now use one rule: latest finalized checkpoint strictly below `e = chainlength / slotsPerEpoch`, with inclusive upper bound `e - 1` and candidate tip `rewardParentHash` when present else beacon hash. Parity tests cover exact and off-boundary chainlengths for slots/epoch 8, 32 and 6. |
| C3 floor verification and recovery binding | resolved | `SnapshotFloorVerifier.verify` now requires non-null finality expectations, positive `slotsPerEpoch`, non-negative checkpoint fields and structural epoch/chainlength consistency. Verified expectations are threaded through `SnapshotFloorAssembler.Bundle`, `SnapshotImportCoordinator.ImportRequest`/`Completion`, `LocalFloorService` and `SnapshotSyncService`. |
| C4 fail-closed leak bond resolution | resolved | `bondExistsAtBoundary`, `beaconBondExistsAtBoundary` and `beaconOnBoundaryAncestry` throw `TransientCheckException` on unknown creation block/type, unknown confirmation position, missing ancestry step, terminal ancestry or cycles. Tests assert no `delta_` row and an explicit defer reason. |
| C5 shared epoch-basis seat identity | resolved | Added `EpochBasisStakeIdentity` and delegated `CasperService.canonicalBasisStake`/`basisGenerationAt` to it. `SlotService` fallback and derived boundary reads use `canonicalSeatCopies`, restoring canonical generation/seed identity and clearing mutable lifecycle flags. Synthetic anchors without a reward ancestry link use row-local hydration. Non-seed generation identity parity is covered through `canonicalLeakOutcome`. |
| C6 import floor monotonicity | resolved | `SnapfloorCoreJournal.validateFloorMonotonic` refuses a lower or conflicting floor, accepts an identical rewrite idempotently and accepts a strictly higher verified floor. Enforced in `SnapshotImportCoordinator` before staging/journal mutation and in `SnapfloorCoreJournal.writeCompletion`. |
| C7 staging replacement | resolved | `PostgreSQLSnapshotImportStore.stage` deletes existing rows for `(snapshotId, storeName)` before inserting the new set. A re-stage with fewer keys leaves no stale row and another snapshot id stays isolated. |

Verification summary:

- `mvn -B verify`: exit 0, all 8 modules SUCCESS, 3529 tests, 0 failures,
  0 errors, 27 skipped, 36:41 min.
- Targeted C1-C7 suite including Kafka and PostgreSQL-backed classes:
  exit 0, 226 tests across 25 classes, 0 failures, 0 errors, 0 skipped.
- `mvn -q -DskipTests package`: exit 0.
- `helper/check-layer-deps.sh`: exit 0 (`layer-dependency guard: OK`).
- `git diff --check`: exit 0.

Remaining limits are recorded in the evidence README. This is local
build/test evidence, not a multi-node fresh-genesis mesh, production-like
dataset run or production deployment approval.
