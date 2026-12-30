# Consensus reset snapshot review S1-S5, 2026-12-30

Scope: review of the consensus-reset snapshot/floor/import/validator work and
the R1-R5 disposition trail on branch `consensus-reset` after commit `700bf290c`
(`docs(verification): record R5 snapshot review fixes`). Implementation commit:
`39efc8db3` (`fix(snapshot): close S1-S5 review findings`). Evidence:
`plan/verification/2026-12-30-consensus-reset-review-followup4/README.md`.

Result: S1-S4 are resolved in code, tests and records; S5 remains an explicitly
tracked deferral and is not claimed fixed. No production reset, deployment,
upgrade, image push or fresh-genesis re-cut was performed, and no live chain was
changed.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| S1 | High | Import/recovery chain identity was self-referential: `SnapshotImportCoordinator.validateCompletionBundle` built `ChainIdentity` from the floor being validated; `importSnapshot` and `recover` never compared chainId/genesisHash/parametersDigest/eraId/schemaVersion/ruleVersion or the pinned anchor with a trusted local expectation, and `recover(Completion)` was unprotected. | resolved | Added `SnapshotImportCoordinator.ChainExpectation` and fail-closed resolution from the request/coordinator. `SnapshotSyncService` derives it from config + pinned trust anchor; `SnapshotRuntimeBootstrap` derives it from local parameters/genesis + configured trust anchor; commit recovery uses the configured or explicit expectation. Floors are compared to the expectation (identity, schema/rule/parameters, checkpoint hash/chainlength/slot/epoch) before `SnapshotFloorVerifier.verify`, which uses the expectation identity. Tests cover every mismatched field, absent expectation, and COMMITTED recovery refusal with byte-identical floor/journal/staging/markers/live stores. |
| S2 | Medium | Authenticated `lookback:ckpt`/finality evidence was incomplete: `ckpt.justified`, `finality.highestFinalizedCheckpointHash` and `lookback:just` were not checked, so semantically impossible `finalized => !justified` or unjustified epoch-0 sets could pass. | resolved | `LookbackEvidence` carries checkpoint justification, highest-finalized ckpt and its justification; verification requires each leaf exactly once and enforces builder invariants (`finalized => justified`, epoch-0 justification, `ckpt.justified == just.justified`, justification target/source shape, finalized hash zero iff epoch < 0 and otherwise equal to the finalized boundary ckpt hash). `SnapshotFloorAssembler` collects ckpt/just entries by epoch; `LookbackStateBuilder` includes the highest-finalized boundary when outside the window. Negative tests added to `SnapshotFloorVerifierTest`, `SnapshotFloorAssemblerTest` and `SnapshotImportCoordinatorTest`; fixtures updated. |
| S3 | Medium | `ValidatorModuleBuilder.build(..., logicalEpoch)` accepted a missed-slot `derivedEpoch + 1` claim without a witness. | resolved | Added `build(..., logicalEpoch, witness)` and threaded the collector witness from `SnapshotComputation`. A missed-slot claim requires `CasperService.witnessedEpochBoundaryHash` with actual chain-state chainlength and must land on the checkpoint; missing/forged/non-landing witnesses defer. Existing derived and mid-epoch behavior is unchanged. `ValidatorModuleBuilderTest` covers missing, forged self, wrong-boundary and valid witness paths. |
| S4 | Medium | R5 review/disposition trail was missing: no R5 review record, no plan §16.20, followup3 README lacked the review record, and the cross-cutting rule lacked R5 details. | resolved | Added `plan/consensus-review-2026-12-30-followup3.md`, plan §16.20 (R5 table and cross-cutting rule), updated `plan/consensus-review-2026-12-30-followup2.md` cross-cutting rule with R5, and `plan/verification/2026-12-30-consensus-reset-review-followup3/README.md` now links the review record/§16.20 and its artifact hashes were recomputed against `9706be9d0` and match. |
| S5 | Low (tracked residual) | Local-floor/terminator live-identity cross-check and optional Phase 5 monotonic ancestry hardening remain deferred. | deferred (tracked) | Recorded in plan §16.21 and the R1-R5 verification records; this pass did not change their design and does not claim them fixed. |

## Verification summary

Full `mvn -B verify`, `mvn -q -DskipTests package`, `helper/check-layer-deps.sh`,
`git diff --check`, targeted snapshot/floor/import/validator tests and
targeted DB snapshot tests were run for this pass; commands, timestamps, exit
codes, test totals and artifact SHA-256 hashes are in
`plan/verification/2026-12-30-consensus-reset-review-followup4/README.md`.

## Cross-cutting rule after S1-S3

A snapshot import or recovery floor is only valid against an explicit trusted
local `ChainExpectation` (chain identity/schema/rule/parameters/era/genesis,
slots and pinned anchor checkpoint), never against an identity copied from the
floor. Authenticated lookback evidence must include the checkpoint and
highest-finalized ckpt/just records with all builder invariants, and a
missed-slot validator seat epoch requires an authenticated reward-ancestry
witness.
