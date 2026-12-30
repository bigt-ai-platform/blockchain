# Snapshot follow-up review 2, 2026-12-30

Scope: re-review of the F1-F8 snapshot/floor/lookback/validator-seat/import
implementation after commit `dce5dfa62`
(`plan/consensus-review-2026-12-30-followup.md`), on branch
`consensus-reset`. Baseline: `3c09a957e` (`docs(verification): record F1-F8
snapshot follow-up review fixes`).

Result: all four findings (R1-R4) are resolved in code and tests.

| # | Severity | Finding | Resolution |
|---|---|---|---|
| R1 | High | Witness proof was forgeable with a self-witness: `SnapshotStateCollector.requireMissedSlotBoundary` and `LookbackStateBuilder.BoundaryCache.requireWitnessBoundary` trusted the caller-supplied `Witness.chainlength()`. Passing `Witness(checkpoint, boundary + 1)` made `epochBoundaryHash` walk from the checkpoint itself and return it, accepting any checkpoint at or below the boundary. | Added `CasperService.witnessedEpochBoundaryHash(epoch, witness, slotsPerEpoch, store)`, which loads the witness hash's actual chain-state reward chainlength (`CanonicalConfirmation.rewardChainlengthOf`), requires it to equal the claimed chainlength and to lie strictly above `epoch * slotsPerEpoch`, then derives the boundary from the authenticated chainlength. Both call sites use it. Negative tests in `SnapshotStateCollectorCanonicalTest` and `LookbackStateBuilderTest` assert a forged self-witness (`Witness(checkpoint, boundary + 1)`) is refused. |
| R2 | High | The production local-floor path dropped the canonical logical epoch: `LocalFloorAdvanceHook.advanceWithLocalFloorService` called the epoch-less `LocalFloorService.computeAndAdvanceWithResult`, which called the six-argument `SnapshotComputation.compute`. A missed-slot finalized checkpoint silently used `chainlength / slotsPerEpoch`. | Added logical-epoch + witness overloads to `LocalFloorService` (row-source and PostgreSQL entry points); the hook passes `finalizedEpoch` and resolves a reward-ancestry witness from the current confirmed reward tip when the checkpoint sits below its logical epoch boundary (`resolveMissedSlotWitness`), deferring when no crossing witness exists. `SnapshotCommitmentDbTest.localFloorMissedSlotProductionPathUsesCanonicalEpochAndWitness` builds a real PostgreSQL chain that skips the epoch-3 boundary, proves the production hook writes floor/terminator epoch 3 (not derived epoch 2), and proves the no-witness computation defers without writing a floor. |
| R3 | Medium | `SnapshotImportCoordinator.recover()` validated only that staged rows matched the COMMITTED journal (`verifyStagedRowsMatchJournal`) before swapping; it did not bind staged rows to `completion.membershipImages()`, so jointly stale/tampered journal and staging could be applied. | `verifyStagedRowsMatchJournal` now also validates row hashes and returns the durable staged rows by store. Recovery calls the shared `validateStagedRowsMatchMembership(stagedByStore, completion.membershipImages())` before any staging discard, swap, marker or completion write. New test `committedRecoveryBindsStagingToMembershipImagesNotJustTheJournal` stages rows whose journal count/hash agree but whose value differs from the membership image and asserts no swap/marker/completion occurs and staging is preserved. |
| R4 | Medium | `SnapshotFloorVerifier.verifyLookbackEvidence` required `ckpt.boundaryChainlength == min(checkpointChainlength, epoch * slotsPerEpoch)`. For a mid-epoch checkpoint whose epoch boundary chainlength was skipped, the authentic boundary ancestor sits below `epoch * slotsPerEpoch` and was rejected. | Mid-epoch (`checkpointChainlength > epoch * slotsPerEpoch`) now accepts an authenticated boundary ancestor chainlength at or below the threshold and strictly below the checkpoint (still refusing the checkpoint hash itself as its own boundary); exact and missed-slot own-boundary checkpoints keep exact chainlength equality and checkpoint hash binding. Tests in `SnapshotFloorVerifierTest` accept a skipped boundary chainlength (`CL - 1`) and reject one above the threshold (`CL + 1`). |

## Cross-cutting rule after R1/R4 (R5 additions in
`plan/consensus-review-2026-12-30-followup3.md`)

A missed-slot logical epoch claim is only accepted when a reward-ancestry
witness hash names a reward block whose actual chain-state chainlength crosses
`logicalEpoch * slotsPerEpoch` and the canonical boundary walk from it lands on
the checkpoint. In the authenticated `lookback:ckpt` leaf, a checkpoint at or
below its logical epoch's threshold binds itself (hash and chainlength); a
mid-epoch checkpoint binds an ancestor chainlength at or below the threshold
and strictly below the checkpoint.

R5 extends the rule: on the candidate path the witness uses the stored reward
parent's actual chain-state chainlength (never the candidate beacon's declared
chainlength), and the mid-epoch boundary ancestor must carry a non-negative
chainlength and a non-zero boundary hash.
