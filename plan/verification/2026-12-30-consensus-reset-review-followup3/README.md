# Snapshot review follow-up R5 (`2026-12-30`)

Baseline commit: `791479698` (`docs(verification): record R1-R4 snapshot
follow-up review fixes`) on branch `consensus-reset`.
Implementation commit: `9706be9d0` (`fix(snapshot): derive candidate witness
chainlength and validate mid-epoch ckpt`).
Review record: `plan/consensus-review-2026-12-30-followup3.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md` §16.20.

Scope: code and tests for the two latest review findings plus this evidence
document. No production reset, upgrade, image push, chain re-cut, or running
chain mutation was performed.

## Findings fixed

### 1. Candidate-path witness chainlength (`SnapshotCommitmentService`)

`defaultSelector` built `Witness(ancestryTip, beaconChainlength)` on the
candidate path, where `ancestryTip` is the stored reward parent but
`beaconChainlength` is the candidate's declared chainlength. The stored parent's
chain-state chainlength is normally one lower, so
`CasperService.witnessedEpochBoundaryHash` rejected the witness
(`actualChainlength != witness.chainlength()`) for every missed-slot finalized
anchor. Proposal assignment then deferred and skipped the epoch-start slot, and
validation deferred too.

Fix:

- On the candidate path, derive the ancestry-tip / witness chainlength from
  canonical chain state via `CanonicalConfirmation.rewardChainlengthOf`
  (`rewardParentChainlength`). Missing/unreadable parent state defers with a
  `DeferredSelectionException` instead of fabricating a witness.
- Pass that actual tip chainlength to the ancestry finality read as well as the
  witness.
- `witnessForAnchor` emits a derived `Witness` only when the tip chainlength
  strictly crosses the selected checkpoint's logical epoch boundary
  (`anchor.epoch() * slotsPerEpoch`). A missed-slot anchor whose tip does not
  cross the boundary defers. Exact/mid-epoch anchors that do not require a
  witness emit `null` when the supplied tip is inconsistent with the boundary.

Tests:

- `SnapshotCommitmentDbTest.candidateCommitmentOnMissedSlotAncestryUsesActualRewardParentChainlength`
  builds a real PostgreSQL chain that skips chainlength 24 (the epoch-3
  boundary), records finality at the later parent block 33, and runs
  `expectedCommitmentForCandidate` through `defaultSelector` and real
  `SnapshotComputation`: the selected checkpoint is block 23 at logical epoch 3
  and the candidate commitment equals the independent
  `SnapshotComputation.compute(..., 3L, witness)` commitment. The previous
  forged witness (`33` reached as `34`) would defer/fail here.
- `SnapshotCommitmentServiceTest.candidateWitnessUsesParentActualChainlengthAndDefersBelowMissedBoundary`
  proves the witness carries the parent's actual chainlength (33 rather than the
  candidate's 34) and that a parent at the boundary (24) defers without reaching
  the provider.

### 2. Mid-epoch `lookback:ckpt` boundary validation (`SnapshotFloorVerifier`)

The R4 mid-epoch relaxation accepted `ckpt.boundaryChainlength < 0` (and an
all-zero boundary hash) because it only checked the upper bound and
`< floor.checkpointChainlength`. The signed `i64` codec permits negative
values, so impossible mid-epoch evidence could pass floor verification.

Fix: the mid-epoch branch now rejects `boundaryChainlength < 0` and an all-zero
`checkpointHash` (the epoch boundary block hash) before the threshold checks.

Test: `SnapshotFloorVerifierTest.midEpochCheckpointBindsItsEpochBoundaryAncestor`
adds negative regressions for boundary chainlength `-1` and an all-zero boundary
hash while retaining the valid exact/mid/skipped/above-threshold/self cases.

## Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -q -pl bigt-ai-servercore -am test -Dtest='<31 targeted snapshot classes>' -Dsurefire.failIfNoSpecifiedTests=false` | `9706be9d0` | 0 | `BUILD SUCCESS`, 31 classes, 298 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -q -DskipTests package` | `9706be9d0` | 0 | package succeeded |
| `mvn -B verify` | `9706be9d0` | 0 | `BUILD SUCCESS`, all 8 modules SUCCESS, 34:49 min (12:22:30Z-12:57:20Z), 0 failures, 0 errors, 27 skipped |
| `helper/check-layer-deps.sh` | `9706be9d0` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `9706be9d0` | 0 | no whitespace errors |

Full verify module totals (from the Maven reactor log):

- `bigt-ai-core`: 675 tests (8 skipped), 0 failures/errors
- `bigt-ai-servercore`: 1840 surefire tests + 16 failsafe tests, 0 failures/errors
- `bigt-ai-bridge`: 294 tests, 0 failures/errors
- `layer0-server`: 292 surefire tests (10 skipped) + 98 failsafe tests (1 skipped), 0 failures/errors
- `l1-order-server`: 274 surefire tests (8 skipped) + 3 failsafe tests, 0 failures/errors
- `l1-payment-server`: 8 tests, 0 failures/errors
- `l1-social-server`: 66 tests, 0 failures/errors

Targeted classes: `SnapshotFloorVerifierTest`, `SnapshotSelectorTest`,
`LookbackCodecTest`, `SnapshotRecordsTest`, `StateTreeTest`,
`SnapshotStateCollectorTest`, `SnapshotStateCollectorCanonicalTest`,
`SnapshotStateCollectorDbTest`, `SnapshotStateRootParityDbTest`,
`SnapshotComputationTest`, `SnapshotFloorAssemblerTest`,
`SnapshotFloorTerminatorDerivationTest`, `SnapshotImportCoordinatorTest`,
`SnapshotImportStoreDbTest`, `SnapshotImportTableSwapDbTest`,
`SnapshotSyncServiceTest`, `SnapshotSyncDbTest`, `SnapshotRootCacheTest`,
`SnapshotRootCachePersistenceTest`, `LocalFloorServiceTest`,
`SnapshotCommitmentServiceTest`, `SnapshotCommitmentDbTest`,
`SlotServiceSnapshotCommitmentTest`, `BeaconSnapshotCommitmentValidationTest`,
`ValidatorModuleBuilderTest`, `LookbackStateBuilderTest`,
`AncestryCheckpointIndexFloorTest`, `FloorTerminatorReadTest`,
`SnapshotServingCredentialsTest`, `SnapshotServingCredentialToolTest`,
`SnapshotServingSourceRebuilderTest`.

Changed class test counts: `SnapshotFloorVerifierTest` 17,
`SnapshotCommitmentServiceTest` 12, `SnapshotCommitmentDbTest` 6, all 0
failures/errors/skipped.

Logs are under the local scratch path (`/tmp/r5-verify.log`,
`/tmp/r5-targeted-all.log`, `/tmp/db-r5.log`).

## Artifact SHA-256 hashes (commit `9706be9d0`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `fabb32aef8f6eef3a00e8d1173a45a08ebe44c6b26ca7713992cb32713db4d51` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotCommitmentService.java` | `04a13c3a2e44957ecbc542b03242cc4a54e20411367af92052d30ded18591d6a` |
| `bigt-ai-core/src/test/java/net/bigtai/state/SnapshotFloorVerifierTest.java` | `e40497c6e56522abad3248b8336e54a8c82b2dcec1b90f2c8e863dcbd52751de` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotCommitmentServiceTest.java` | `a68d631def22c57ac3b867bd81099a2f21e19b9c24885762adea969345c3b731` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotCommitmentDbTest.java` | `9e856cef2efde1c97942fd70e05474aeff321f537616a36c6c0d3618816423a8` |

These hashes were recomputed from commit `9706be9d0` and match the table.

## Deliberate deferrals / gaps

- The earlier R1-R4 deferrals (optional Phase 5 monotonic ancestry hardening and
  the "when available" terminator/floor-identity cross-check) are unchanged.
- Candidate selection with a reward parent that exists but has no readable
  chainlength now defers; a parent that has not crossed a missed-slot epoch
  boundary defers until a later block can witness it.
