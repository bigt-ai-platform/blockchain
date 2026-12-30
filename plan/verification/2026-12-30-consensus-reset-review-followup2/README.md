# Snapshot follow-up review 2 (R1-R4) verification evidence (2026-12-30)

Plan: `plan/consensus-state-snapshot-history-compaction.md` (§16.19; this
supersedes the F1/F8 witness detail in §16.18 with the authenticated-witness
rule and refines the F3/F5 recovery and mid-epoch lookback-ckpt details).

Review record: `plan/consensus-review-2026-12-30-followup2.md`.

Baseline commit: `3c09a957e` (`docs(verification): record F1-F8 snapshot
follow-up review fixes`) on branch `consensus-reset`.
Implementation commit: `3f4d2f9cc` (`fix(snapshot): close R1-R4 follow-up
snapshot review findings`).

Scope: code and tests for the four findings R1-R4 plus the plan/review/evidence
documents. Nothing here was deployed, pushed as an image, or applied to a
running chain. No production reset, upgrade, image push or fresh-genesis
re-cut was performed.

## What changed

- **R1 authenticated missed-slot witness.** Added
  `CasperService.witnessedEpochBoundaryHash(epoch, witness, slotsPerEpoch,
  store)`: it loads the witness hash's actual chain-state reward chainlength
  through `CanonicalConfirmation.rewardChainlengthOf`, requires it to equal the
  claimed `Witness.chainlength()` and to lie strictly above
  `epoch * slotsPerEpoch`, then walks the canonical epoch boundary from the
  authenticated chainlength. `SnapshotStateCollector.requireMissedSlotBoundary`
  and `LookbackStateBuilder.BoundaryCache.requireWitnessBoundary` use it, so a
  forged self-witness `Witness(checkpoint, boundary + 1)` is refused (the
  checkpoint's real chainlength is below the boundary). Negative self-witness
  tests were added to `SnapshotStateCollectorCanonicalTest` and
  `LookbackStateBuilderTest`.
- **R2 local-floor logical epoch and witness.** `LocalFloorService` gained
  logical-checkpoint-epoch + witness overloads for both the row-source and
  PostgreSQL compute/advance entry points; the existing overloads delegate
  with `-1L, null`. `LocalFloorAdvanceHook.advanceWithLocalFloorService` now
  passes `finalizedEpoch` and resolves a crossing reward-tip witness when the
  finalized checkpoint sits below its logical epoch chainlength threshold
  (`resolveMissedSlotWitness`); without a crossing witness the computation
  defers. `SnapshotCommitmentDbTest` gained
  `localFloorMissedSlotProductionPathUsesCanonicalEpochAndWitness`, which builds
  a real PostgreSQL chain skipping the epoch-3 boundary at chainlength 24 and
  proves: (a) direct missed-slot computation without a witness defers and
  writes no floor; (b) the production hook advances with floor/terminator epoch
  3 (not derived epoch 2), checkpoint chainlength 23, and persisted floor and
  `ancckpt/floor_<C>` terminator matching.
- **R3 recovery binds staging to membership images.** The membership check in
  `SnapshotImportCoordinator` now has a shared
  `validateStagedRowsMatchMembership(stagedRowsByStore, membershipImages)`
  form; `verifyStagedRowsMatchJournal` re-validates row hashes and returns the
  durable staged rows by store. The `COMMITTED` recovery branch calls the
  membership check before any staging discard, swap, marker write or completion
  write, so jointly stale/tampered journal and staging that disagree with
  `completion.membershipImages()` are refused. New test
  `committedRecoveryBindsStagingToMembershipImagesNotJustTheJournal` asserts no
  swap/marker/completion and preserved staging. The mismatched-finality
  recovery fixture was updated to stage the fixture rows it recovers.
- **R4 mid-epoch skipped boundary ancestor.** `SnapshotFloorVerifier`
  `verifyLookbackEvidence` now requires ckpt epoch equality, and for a
  mid-epoch checkpoint accepts an authenticated boundary ancestor chainlength
  at or below `epoch * slotsPerEpoch` and strictly below the checkpoint
  (still refusing the checkpoint hash as its own boundary). Exact and
  missed-slot own-boundary checkpoints keep exact chainlength equality and
  checkpoint-hash binding. `SnapshotFloorVerifierTest` accepts a skipped
  boundary chainlength (`CL - 1`) and rejects one above the threshold
  (`CL + 1`).

## Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B verify` | `3f4d2f9cc` code/test content | 0 | `BUILD SUCCESS`, all 8 modules SUCCESS, 34:57 min (11:25:42Z-12:00:41Z), 0 failures, 0 errors, 26 skipped |
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotFloorVerifierTest,SnapshotSelectorTest,LookbackCodecTest,SnapshotRecordsTest,StateTreeTest,SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorDbTest,SnapshotStateRootParityDbTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotImportCoordinatorTest,SnapshotImportStoreDbTest,SnapshotImportTableSwapDbTest,SnapshotSyncServiceTest,SnapshotSyncDbTest,SnapshotRootCacheTest,SnapshotRootCachePersistenceTest,LocalFloorServiceTest,SnapshotCommitmentServiceTest,SnapshotCommitmentDbTest,SlotServiceSnapshotCommitmentTest,BeaconSnapshotCommitmentValidationTest,ValidatorModuleBuilderTest,LookbackStateBuilderTest,AncestryCheckpointIndexFloorTest,FloorTerminatorReadTest,SnapshotServingCredentialsTest,SnapshotServingCredentialToolTest,SnapshotServingSourceRebuilderTest' -Dsurefire.failIfNoSpecifiedTests=false` | `3f4d2f9cc` | 0 | `BUILD SUCCESS`, 296 tests (54 `bigt-ai-core`, 242 `bigt-ai-servercore`), 0 failures, 0 errors, 0 skipped |
| `mvn -q -DskipTests package` | `3f4d2f9cc` | 0 | package succeeded |
| `helper/check-layer-deps.sh` | `3f4d2f9cc` + these docs | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `3f4d2f9cc` + these docs | 0 | no whitespace errors |

Full verify module totals (from the Maven reactor log):

- `bigt-ai-core`: 675 tests (8 skipped), 0 failures/errors
- `bigt-ai-servercore`: 1838 surefire tests + 16 failsafe tests, 0 failures/errors
- `bigt-ai-bridge`: 294 tests, 0 failures/errors
- `layer0-server`: 292 surefire tests (9 skipped) + 98 failsafe tests (1 skipped), 0 failures/errors
- `l1-order-server`: 274 surefire tests (8 skipped) + 3 failsafe tests, 0 failures/errors
- `l1-payment-server`: 8 tests, 0 failures/errors
- `l1-social-server`: 66 tests, 0 failures/errors

Logs are under the local scratch directory (`r-fix-target-all.log`,
`r-fix-target.log`, `r-fix-db.log`, `r-fix-package.log`, `r-fix-verify.log`).

## Test coverage added / updated

- `SnapshotStateCollectorCanonicalTest`: forged self-witness
  `Witness(checkpoint, boundary + 1)` refused in addition to the existing
  no-witness, uncrossed-witness, wrong-boundary and accepted-witness cases.
- `LookbackStateBuilderTest`: forged self-witness with claimed chainlength 105
  at checkpoint chainlength 103 refused alongside the existing witness cases.
- `SnapshotCommitmentDbTest`: real-PostgreSQL missed-slot local-floor
  production path (`localFloorMissedSlotProductionPathUsesCanonicalEpochAndWitness`)
  including no-witness deferral.
- `SnapshotImportCoordinatorTest`:
  `committedRecoveryBindsStagingToMembershipImagesNotJustTheJournal` proves
  recovery refuses jointly stale journal+staging before any swap.
- `SnapshotFloorVerifierTest`: authentic skipped mid-epoch boundary chainlength
  accepted; above-threshold boundary chainlength refused.

## Artifact SHA-256 hashes (commit `3f4d2f9cc`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `b30dbe6fbd3bb70d5c44bcd2183a15923271cced93d00d287d2fbb805621339b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `b790287e35385b417eda0c6362b20eb3478b3b14f040cec7e862e63473216f5e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LocalFloorAdvanceHook.java` | `500eed574d5b162be5847f9135e8840dfa930dfded309e55108693f687223168` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LookbackStateBuilder.java` | `219d82246e76293b1e28c3d8dd01fc07773e830cb13a90909a433a8e72b8cbfc` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/LocalFloorService.java` | `216fd0b7a9fcbc502a1561f13ea9c4dd6e2f88ce15e13be964440df7507e7061` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotImportCoordinator.java` | `e74ebf789fa7dd3b66a22ce36abda4233632cba5c409633d5f0c9950aefed18c` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `2781c66cc1b014cd4f86f7590a6f4d0d9043e90635bb613cf91616ea857f4794` |

## Deliberate deferrals / gaps

- The earlier F1-F8 pass deferred Phase 5 (optional monotonic ancestry
  hardening for local floor terminator/floor-list checks) and the "when
  available" terminator/floor-identity cross-check; this pass does not change
  those deferrals.
- No other production caller of the local-floor compute path exists; the hook
  is the sole compute-and-advance caller. `SnapshotServingSourceRebuilder`
  remains a read-only rebuild path keyed by the persisted floor identity and
  was not in the R1-R4 findings.
