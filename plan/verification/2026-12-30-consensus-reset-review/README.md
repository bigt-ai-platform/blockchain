# Snapshot review C1-C7 verification evidence (2026-12-30)

Plan: `plan/consensus-state-snapshot-history-compaction.md` (implementation
detail updates in R4, R24, Appendix A.7, A.10, §16.3 and disposition history
§16.17).

Review record: `plan/consensus-review-2026-12-30.md`.

Implementation commit: `426ebcaf1` (`fix(snapshot): close C1-C7 review
findings`).
Branch: `consensus-reset`.

Scope: code and tests only for the seven snapshot review findings C1-C7, plus
plan/evidence artifacts. Nothing in this change was deployed, pushed as an
image, or applied to a running chain. No production reset, upgrade or
fresh-genesis re-cut was performed.

## What changed

- **C1 canonical checkpoint epoch.** Added
  `SnapshotStateCollector.collect(checkpoint, logicalEpoch)` and
  `SnapshotComputation.compute(..., logicalCheckpointEpoch, ...)` overloads.
  `resolveContext` validates a non-negative canonical logical epoch, allowing
  only the missed-slot boundary case (`logicalEpoch == derivedEpoch + 1` with a
  non-exact chainlength and matching canonical boundary hash), then uses it.
  `SnapshotCommitmentService` and `SnapshotRootCache` pass the selected logical
  epoch. `LookbackStateBuilder` requires
  `highestFinalizedEpoch <= checkpointEpoch - 1`. A missed-slot DB test was
  added to `SnapshotCommitmentDbTest`.
- **C2 single selector rule.** Removed the candidate-only `epoch - 2`
  exact-boundary special case. Candidate and stored paths both select strictly
  below `e = chainlength / slotsPerEpoch` using inclusive upper bound `e - 1`,
  with the candidate tip `rewardParentHash` when present else the beacon hash.
  Parity tests cover exact and off-boundary chainlengths for slots/epoch 8, 32
  and 6 in `SnapshotCommitmentServiceTest`.
- **C3 floor verification and recovery binding.**
  `SnapshotFloorVerifier.verify` now requires non-null
  `expectedHighestFinalizedEpoch` and `expectedFinalityComplete`, positive
  `slotsPerEpoch`, non-negative checkpoint fields and structural
  epoch/chainlength consistency (including the bounded missed-slot case).
  Verified finality expectations flow through
  `SnapshotFloorAssembler.Bundle`, `SnapshotImportCoordinator.ImportRequest`
  and `Completion`, `LocalFloorService` and `SnapshotSyncService`. Structural,
  null-finality and `COMMITTED`-recovery mismatch tests were added.
- **C4 fail-closed leak bond resolution.** `bondExistsAtBoundary`,
  `beaconBondExistsAtBoundary` and `beaconOnBoundaryAncestry` now throw
  `TransientCheckException` on unknown creation block/type, unknown position,
  missing ancestry step, terminal ancestry and cycles. Tests assert no
  `delta_` row and an explicit defer reason for those cases.
- **C5 shared epoch-basis seat identity.** Added
  `EpochBasisStakeIdentity` and delegated
  `CasperService.canonicalBasisStake`/`basisGenerationAt` to it.
  `SlotService` fallback and derived boundary reads use `canonicalSeatCopies`,
  restoring canonical generation/seed identity and clearing lifecycle flags.
  Synthetic/bootstrapless anchors without a reward ancestry link keep row-local
  hydration while a linked anchor still fails closed on ancestry holes.
  Snapshot validation only probes confirmation position when a configured seed
  needs it. Seed fallback assertions were expanded and
  `fallbackSeatRowHydratesActiveGenerationIdentity` covers non-seed generation
  identity through `canonicalLeakOutcome`.
- **C6 import floor monotonicity.** Added
  `SnapfloorCoreJournal.validateFloorMonotonic`. A lower checkpoint
  chainlength or same-chainlength conflicting floor is refused, an identical
  floor is an idempotent rewrite, and a strictly higher verified floor is
  accepted. Enforced in `SnapshotImportCoordinator` before staging/journal
  mutation and in `SnapfloorCoreJournal.writeCompletion`. Coordinator and
  journal tests cover refusal, identical rewrite and higher-floor import.
- **C7 staging replacement.** `PostgreSQLSnapshotImportStore.stage` deletes
  existing rows for `(snapshotId, storeName)` before inserting the new set so
  re-staging a smaller set cannot retain stale keys. DB test covers
  superset-to-smaller re-stage and isolation from another snapshot id.

## Commands and results

| Command | Commit/tree | Exit | Result |
|---|---|---|---|
| `mvn -B verify` | working tree whose code/test content equals `426ebcaf1` | 0 | `BUILD SUCCESS`, all 8 modules SUCCESS, 36:41 min, 3529 tests, 0 failures, 0 errors, 27 skipped, 796 test-record entries / 795 unique classes |
| `mvn -q -DskipTests package` | `426ebcaf1` | 0 | package succeeded |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotFloorVerifierTest,SnapshotRecordsTest,StateTreeTest,SnapshotSelectorTest,SnapshotCommitmentServiceTest,SnapshotCommitmentDbTest,SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotStateRootParityDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotImportCoordinatorTest,SnapshotImportStoreDbTest,SnapshotImportTableSwapDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotRootCacheTest,KafkaFloorOffsetMarkerTest,KafkaFloorOffsetTrackerTest,KafkaFloorOffsetBootstrapTest,LeakTopUpSlashTest,ValidatorSnapshotRevealCommitmentTest,BridgeSidecarVoteIntakeTest,CasperBridgeSidecarFoldTest' -Dsurefire.failIfNoSpecifiedTests=false` | `426ebcaf1` | 0 | 226 tests across 25 classes (33 in `bigt-ai-core`, 193 in `bigt-ai-servercore`), 0 failures, 0 errors, 0 skipped |
| `helper/check-layer-deps.sh` | `426ebcaf1` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `426ebcaf1` | 0 | no whitespace errors |

Full verify module totals:

- `bigt-ai-core`: 662 tests, 0 failures/errors, 8 skipped
- `bigt-ai-servercore`: 1816 surefire tests + 16 failsafe tests, 0 failures/errors
- `bigt-ai-bridge`: 294 tests, 0 failures/errors
- `layer0-server`: 292 surefire tests + 98 failsafe tests, 0 failures/errors, 11 skipped
- `l1-order-server`: 274 surefire tests + 3 failsafe tests, 0 failures/errors, 8 skipped
- `l1-payment-server`: 8 tests, 0 failures/errors
- `l1-social-server`: 66 tests, 0 failures/errors

Targeted classes of interest (all passing):

- `SnapshotFloorVerifierTest` 9, `SnapshotRecordsTest` 11, `StateTreeTest` 10,
  `SnapshotSelectorTest` 3
- `SnapshotStateCollectorCanonicalTest` 49, `SnapshotStateCollectorTest` 15
- `SnapshotCommitmentServiceTest` 10, `SnapshotCommitmentDbTest` 4
- `SnapshotImportCoordinatorTest` 19, `SnapshotImportStoreDbTest` 2,
  `SnapshotImportTableSwapDbTest` 6
- `SnapshotSyncServiceTest` 21, `SnapshotSyncDbTest` 3
- `KafkaFloorOffsetMarkerTest` 11, `KafkaFloorOffsetTrackerTest` 2,
  `KafkaFloorOffsetBootstrapTest` 6
- `LeakTopUpSlashTest` 11, `ValidatorSnapshotRevealCommitmentTest` 4,
  `BridgeSidecarVoteIntakeTest` 3, `CasperBridgeSidecarFoldTest` 4

An earlier full verify run on the pre-fix working tree exited 1 on six
`TransientCheck` errors in fixture tests (bridge sidecar vote intake, bridge
sidecar fold, leak top-up/slash and validator snapshot reveal). The cause was
C5 ancestry hydration probing synthetic anchors that had no reward ancestry
link, plus an unconditional seed-confirmation probe. The final tree fixed both
and passed the full verify above.

## Verification environment

- Local PostgreSQL test instance was used by the DB-backed classes
  (`SnapshotCommitmentDbTest`, `SnapshotImportStoreDbTest`,
  `SnapshotImportTableSwapDbTest`, `SnapshotSyncDbTest`,
  `SnapshotStateCollectorDbTest`, `SnapshotStateRootParityDbTest`).
- Full verify log: `/goal-home/.jcode/scratch/verify2.log`.
- Targeted suite log: `/goal-home/.jcode/scratch/targeted-c1-c7.log`.
- Package log: `/goal-home/.jcode/scratch/package-c1-c7.log`.
- `mvn-verify.exit` in this directory records the full and targeted summaries.

## Artifact SHA-256 hashes (commit `426ebcaf1`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `43afff63910ff045d232848660529dd9585dc922ae337dd73c91ad3cdb4dca95` |
| `bigt-ai-core/src/test/java/net/bigtai/state/SnapshotFloorVerifierTest.java` | `5f0fff2d2fbcb3f244b68cd30f9317bcfcc352b59cb615d5174847a97565fb50` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `4d202f34b232ae81896abfc004398ccb7152c634a3813f806c70d93daef63190` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/EpochBasisStakeIdentity.java` | `97f75fc0ae112c2a94b46b7b264662a3e9d97b168d91fed552890e837191208d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LookbackStateBuilder.java` | `1145334cc535518c78382bcac43c9bd3b02f117d07f8edc985aaaee0cb8622da` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SlotService.java` | `97c309d411da64bbb0a169d1927ebdba0f85571d1fa5db1b25f834c291966733` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotCommitmentService.java` | `5ca00ffd95c3cc903a3978acbcd1c95d85c3d78e2b5c38d8bb931a5881dac808` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotSyncService.java` | `9b2698ff78f7779387122a4d278857dee22915d343492a033b3aa4382b09efd0` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/LocalFloorService.java` | `54d0873cfee65eada2735ecedba2bda217f50434c3edf3317021c9f75b3b1e0a` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLSnapshotImportStore.java` | `4b21443afee8a600ba69329a1b2f904a08885199b6db725a1635075bed622ce2` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapfloorCoreJournal.java` | `b097f8bbe9f7f671c51e2e2498f82fdcc0b1276da20786090a9b5e37c0540527` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotComputation.java` | `a410efbb948012e79119ca9552a021491ba58140fdd93532e5e072992d4ee9a0` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFloorAssembler.java` | `fb85a6608d51f6a20b50f3a58d918e8eaae78e23a0627caa980a5f95156a8522` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotImportCoordinator.java` | `247f84e953f8c5a0fff54dfbd6286bfb0442be14f37fe772b898047b78d2f132` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotRootCache.java` | `84417c78285d28ce73518fb8f64e06dcd3a93f20e5379bda7aeaada3e6ebfb9d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `f3c564e14df19ba6fa36bc0bfd780983ba320b89b3cd2e88612891b3507f95f4` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotCommitmentDbTest.java` | `01c7262b1100bb21c02f526ec8607dc0f61b4ba48cc500a55d48a5be2e1b5c2e` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotCommitmentServiceTest.java` | `71db83f6b813f5127d3e6d133e3baf632ed5b36b86327ab94dfc5a4ceda2c546` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/KafkaFloorOffsetMarkerTest.java` | `8b2f2438116f5347966149c64c1220de3d149e22b5aada321c1339020a322740` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/KafkaFloorOffsetTrackerTest.java` | `e9b16c3cd2287ccf2512cb9ef9eec56a487134ffc561d9efec023a476109d14a` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotImportCoordinatorTest.java` | `4a4c8c7cce18aff1674c19d52491464975ad49c384e9a3ac5f359ccb95fa3b88` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotImportStoreDbTest.java` | `791ba2e961dddab0a15272278e7bddd3243dc1b96afb07eafa1ac86013bb73cf` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorCanonicalTest.java` | `fa5f095f75d8841ba4ceb5aa37b690f2aee9bd39942eee0dc39ab5db22900a1e` |

## Gaps and limits

- This evidence is local build/unit/DB-test evidence only. It is not a
  multi-node fresh-genesis mesh, not a production drill, and not a production
  deployment or reset.
- The full verify ran against local PostgreSQL, not a production-like dataset
  or long-running network sync.
- Existing operator handover gaps in
  `plan/verification/2026-12-28-snapshot-implementation/README.md` remain
  unchanged, including real-network P2P snapshot serving/import, multi-DB
  module splitting, live Kafka broker integration and the L0 release-boundary
  evidence decision.
- C3 intentionally allows `checkpointEpoch == derivedEpoch + 1` only for the
  bounded missed-slot boundary case where the canonical logical epoch selected
  by the boundary beacon is one above the chainlength-derived epoch. A lower
  epoch, a gap above one epoch or an exact-boundary epoch with a `+1` claim is
  refused.
