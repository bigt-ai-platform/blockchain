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
| H-1 | L0 reorg atomic + chain lock released in `finally` | pending |
| H-2 | Initial sync takes the chain lock; reconcile releases it | pending |
| H-3 | `multiplyExact` + upper bound on peer epoch | pending |
| H-4 | Conflict cache keyed by outpoint + claiming block; current head only | pending |
| H-5 | Evidence seed from the block carrying the evidence | pending |
| H-6 | Restore EXIT/slash pre-images on revert | pending |
| H-7 | Bond release is a chain fact | pending |
| H-8 | Finality uses the checkpoint's chain stake set | pending |
| H-9 | One checkpoint lock + counted hash unchanged | pending |
| H-10 | Seed slash penalty/reward zero when nothing was seized | pending |
| H-11 | Eligibility on the anchor chain epoch; bootstrap closes one way | pending |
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
