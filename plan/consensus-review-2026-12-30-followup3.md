# Snapshot review R5, 2026-12-30

Scope: review of the snapshot commitment/floor implementation in
`plan/consensus-state-snapshot-history-compaction.md` after the R1-R4 fixes
(`plan/consensus-review-2026-12-30-followup2.md`, implementation commit
`3f4d2f9cc`). Baseline: `791479698` (`docs(verification): record R1-R4 snapshot
follow-up review fixes`) on branch `consensus-reset`. Implementation commit:
`9706be9d0` (`fix(snapshot): derive candidate witness chainlength and validate
mid-epoch ckpt`). Evidence: `plan/verification/2026-12-30-consensus-reset-review-followup3/README.md`.

Result: both R5 findings are resolved in code and tests. No production chain was
reset, deployed, upgraded or re-cut.

| # | Severity | Finding | Resolution |
|---|---|---|---|
| R5.1 | High | `SnapshotCommitmentService.defaultSelector` built the candidate-path witness from the stored reward parent hash but the candidate beacon's declared chainlength, one above the parent's actual chain-state chainlength. `CasperService.witnessedEpochBoundaryHash` therefore rejected the witness for every missed-slot finalized anchor, deferring assignment and validation and skipping the epoch-start slot. | The candidate path derives the reward parent chainlength from canonical chain state through `CanonicalConfirmation.rewardChainlengthOf` (`rewardParentChainlength`), defers when unavailable, passes that actual tip chainlength to ancestry finality and the witness, and emits a witness only when the tip chainlength strictly crosses the selected checkpoint's logical epoch boundary (`witnessForAnchor`). `SnapshotCommitmentServiceTest` and the real-PostgreSQL `SnapshotCommitmentDbTest` missed-slot production-path test exercise the accepted and deferred cases. |
| R5.2 | Medium | `SnapshotFloorVerifier`'s R4 mid-epoch `lookback:ckpt` relaxation accepted a negative boundary chainlength and an all-zero boundary hash because it only checked the upper bound and `boundaryChainlength < floor.checkpointChainlength`. | The mid-epoch branch rejects `boundaryChainlength < 0` and an all-zero boundary `checkpointHash` before the ancestor threshold checks; `SnapshotFloorVerifierTest.midEpochCheckpointBindsItsEpochBoundaryAncestor` covers both negative regressions alongside valid exact, mid-epoch, skipped boundary, above-threshold and self-boundary cases. |

## Cross-cutting rule after R1/R4/R5

A missed-slot logical epoch claim is only accepted when a reward-ancestry
witness hash names a reward block whose **actual chain-state** chainlength
crosses `logicalEpoch * slotsPerEpoch` and the canonical boundary walk from it
lands on the checkpoint. On the candidate path that actual chainlength is the
reward parent's chain-state chainlength, never the candidate beacon's declared
chainlength; a parent that has not crossed the boundary defers. In the
authenticated `lookback:ckpt` leaf, a checkpoint at or below its logical epoch's
threshold binds itself (hash and chainlength); a mid-epoch checkpoint binds an
ancestor with a non-negative chainlength at or below the threshold and strictly
below the checkpoint, with a non-zero block hash; a negative chainlength or
all-zero boundary hash is refused.

## Deliberate deferrals / gaps

- The earlier R1-R4 deferrals (optional Phase 5 monotonic ancestry hardening and
  the "when available" terminator/floor-identity cross-check) remain open and
  unchanged.
- A reward parent that exists but has no readable chainlength defers; a parent
  that has not crossed a missed-slot epoch boundary defers until a later block
  can witness it.
