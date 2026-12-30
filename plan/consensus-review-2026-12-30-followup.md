# Snapshot follow-up review, 2026-12-30

Scope: the snapshot, floor, lookback, validator-seat and import implementation
in `plan/consensus-state-snapshot-history-compaction.md`, reviewed after the
C1-C7 pass (`plan/consensus-review-2026-12-30.md`, commit `426ebcaf1`).
Baseline: `9e7da9352` on branch `consensus-reset`.
Fix commit: `dce5dfa62` (`fix(snapshot): close F1-F8 follow-up snapshot review
findings`).
Evidence: `plan/verification/2026-12-30-consensus-reset-review-followup/README.md`.

Result: findings F1-F8 are resolved in code and tests. The findings were
code-reading based (five blockers for snapshot/floor safety). No production
chain was reset, deployed, upgraded or re-cut.

| Finding | Status | Resolution |
|---|---|---|
| F1 missed-slot logical epoch check was vacuous | resolved | `SnapshotStateCollector.collect` takes a `SnapshotSelector.Witness`; `resolveContext` accepts the canonical logical epoch only at an exact chainlength boundary, at the ordinary mid-epoch derived epoch, or at a missed-slot boundary proven by `CasperService.canonicalEpochBoundaryHash` from a witness above the boundary (`SnapshotStateCollector.resolveContext`, `requireMissedSlotBoundary`). Without that proof the claim defers. `SnapshotComputation` threads the witness through the collector and the lookback builder. |
| F2 validator module ignored the canonical logical epoch | resolved | `ValidatorModuleBuilder.build(..., logicalEpoch)` validates the epoch against the checkpoint chainlength (exact, mid-epoch and witnessed missed-slot) and seats validators for that epoch; `SnapshotComputation` passes the collector's canonical epoch. |
| F3 floor terminator and finality were not authenticated against lookback state | resolved | `SnapshotFloorVerifier.verify` now requires `LookbackEvidence` (the decoded `lookback:finality`, `lookback:floorterm` and checkpoint-epoch `lookback:ckpt` entries), recomputes their value hashes, and requires exactly one matching leaf each in the authenticated leaf-only `lookback` membership image. The `floor_<C>` terminator rows must equal the authenticated `lookback:floorterm` rows, the finality expectations must equal `lookback:finality`, and the ckpt entry must bind the epoch boundary. `SnapshotFloorAssembler`, `SnapshotImportCoordinator.Completion`/`ImportRequest`, `LocalFloorService` and `SnapshotSyncService` carry the evidence. |
| F4 import recovery swapped live stores before floor monotonicity was checked | resolved | `SnapshotImportCoordinator.recover()` validates `SnapfloorCoreJournal.validateFloorMonotonic` (and staged-row integrity, see F5) before any staging discard, store swap or marker write. A refused roll-forward leaves every live store, marker, journal and the installed floor unchanged. |
| F5 staged rows and journal entries were not bound before swap | resolved | `validateStagedStoreNames` rejects staged rows for a store key the coordinator does not own; `validateStagedRowsMatchMembership` requires the union of staged rows to equal the floor membership images exactly (domain to module mapping, recomputed key material and value hash, no missing/extra/duplicate row); durable staging must equal the request's staged rows and the `COMMITTED` journal's `stagedRowCount`/`stagedHash` before any swap (`verifyStagedRowsMatchJournal`). `cleanupPreCommitted` keeps staging and the verified completion when the journal is `COMMITTED` or unreadable, and clears the journal only when it is confirmed `PREPARED`. |
| F6 local floor terminator load trusted weak parsing and fed consensus finality | resolved | `AncestryCheckpointIndex.loadFloor(store, checkpoint, slotsPerEpoch)` validates through `SnapshotFloorVerifier.verifyTerminator` (canonical round-trip, mandatory hashes, header ranges, R15 window bounds, strict row order, duplicates) and fails closed with `TransientCheckException`; `B\|` rows sort by canonical `BEACON_ORDER` (chainlength, then unsigned hash), never a chainlength-only sort. `CasperService`, `AncestryFold`, `HistoryWindowPruner` and `LookbackStateBuilder` pass `slotsPerEpoch`. |
| F7 `SnapshotSelector.select` had an off-by-one cap | resolved | `select` passes `epoch` as the exclusive cap, so the latest finalized epoch `epoch - 1` is selectable and matches `SnapshotCommitmentService.defaultSelector`; `Selection` carries the witness. Parity tests cover exact and off-boundary chainlengths for slots/epoch 8, 32 and 6. |
| F8 lookback boundary cache could not resolve the missed-slot logical epoch boundary | resolved | `LookbackStateBuilder` accepts the witness and the logical checkpoint epoch; `BoundaryCache.resolve` resolves the checkpoint's own logical epoch to the checkpoint itself only when a witness proves the missed-slot boundary, returns null (fail closed) when the epoch is unreached, and defers when the boundary cannot be proven. |

Cross-cutting rule that F1 and F8 share: a checkpoint's *canonical logical
epoch* is `chainlength / slotsPerEpoch` at an ordinary or mid-epoch checkpoint,
`logicalEpoch * slotsPerEpoch` exactly at an epoch boundary, and one epoch above
the derived epoch only at a missed-slot boundary that a reward-ancestry witness
proves. `SnapshotFloorVerifier` binds the authenticated `lookback:ckpt` entry
to the boundary position (`min(chainlength, epoch * slotsPerEpoch)`), requiring
the checkpoint hash itself at or below the boundary and refusing a
self-boundary claim above it.

Verification summary is recorded in the evidence README, together with the
deliberate deferrals (Phase 5 optional monotonic ancestry hardening and the
"when available" terminator/floor-identity cross-check).
