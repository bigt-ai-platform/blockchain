# Consensus reset snapshot review U1-U6, 2026-12-31

Scope: follow-up review of the consensus-reset snapshot/floor/import work on
branch `consensus-reset` after commit `43539dfd3`
(`docs(snapshot): record second-pass review verification commit`). The review
was read-only and identified U1-U6. Implementation and verification evidence:
`plan/verification/2026-12-31-consensus-reset-review/README.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md` §16.23.
Implementation commit (code and tests): `d64fe3335`
(`fix(snapshot): close U1-U6 consensus-reset review findings`).
Follow-up test fixture commits: `63f0e39e8`, `9e7767729`, `1acf2d3c6`.

Result: U1-U6 are resolved in code and tests. No consensus rule, consensus
gate, genesis rule, production script, image, chain reset or deployment was
changed, and no L0 deployment behaviour was altered. All fixes are
validation-only and chain-agnostic.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| U1 | High | Serving/source validation paths (`SnapshotServingSourceRebuilder`, `SnapshotRuntimeBootstrap`, `SnapshotRuntimeCoordinator`, and `SnapshotCommitmentService.retainedSlotOrNull`) trusted a persisted floor by its `FLAG_VERIFIED` bit or partial fields instead of the centralized `VerifiedFloorBaseline` (chain identity, parameters, genesis, schema/rule, epoch/era, membership images, anchor, terminator, authenticated lookback and completion evidence). | resolved | All four paths now load through `VerifiedFloorBaseline` using locally expected parameters/genesis/era and clear serving without writes on refusal. `SnapshotRuntimeService`/`SnapshotRuntimeCoordinator` accept the configured snapshot era and `SnapshotRuntimeBootstrap` propagates it. `SnapshotCommitmentService.retainedSlotOrNull` has an era-aware overload used by the service. Tests cover coherent acceptance, era-0 vs era-7 floors, tampered chain identity, missing evidence and zero store writes in `SnapshotRuntimeCoordinatorTest`, `SnapshotRuntimeBootstrapTest`, `SnapshotServingSourceRebuilderTest`, `SnapshotCommitmentServiceTest` and `VerifiedFloorBaselineTest`. |
| U2 | High | Snapshot commitment production assumed era 0: `SnapshotCommitmentService` provider/computation, cache key, default selector retained-slot lookup and `SnapshotRootCache.snapshotCommitment` ignored the configured snapshot era. | resolved | `CommitmentProvider` gained an era-aware overload (legacy providers fail closed for non-default eras), the service threads the configured era from `SnapshotRuntimeSettings`/explicit configuration into cache keys, retained-slot baseline lookups and PostgreSQL computation, and `SnapshotRootCache.snapshotCommitment` includes era in its key, persisted lookup and computation. Tests cover provider era propagation, era-isolated cache entries, fail-closed legacy providers, negative-era validation and root-cache key separation in `SnapshotCommitmentServiceTest` and `SnapshotRootCacheTest`. |
| U3 | High | Live floor verification did not bind the durable header-chain anchor to the authenticated `lookback:hdrchain` singleton, did not reject non-empty keys on `lookback:finality`/`hdrchain`/`floorterm` singletons, and persisted floors lacked durable evidence to re-verify finality/terminator binding after restart. | resolved | `SnapshotFloorVerifier.LookbackEvidence` gained the `hdrchain` component; live verification requires it, binds anchor chainlength/digest, and checks the authenticated `lookback:hdrchain` leaf. `verifyLookbackEpochLeaves` now rejects non-empty keys for all three singleton domains alongside duplicate/non-canonical `ckpt`/`just` epochs. `SnapshotCompletionRecord` is version 2 (legacy v1 decodes without hdrchain and fails closed at live verification), `SnapfloorState` persists `floorevidence` atomically with completion in `SnapfloorCoreJournal`, and `VerifiedFloorBaseline` requires evidence matching the stored floor/membership/images/anchor/terminator. Tests cover missing/mismatched hdrchain, non-empty singleton keys on the live path, persisted evidence round-trip, legacy v1 decode, missing/corrupt/mismatched evidence and duplicate/non-canonical leaves in `SnapshotFloorVerifierTest`, `SnapfloorStateTest` and `VerifiedFloorBaselineTest`. |
| U4 | Medium | `SnapshotImportCoordinator.importSnapshot` assigned `slotsPerEpoch` and `expectation` before preconditions and before the durable COMMITTED journal, so a refused import poisoned the coordinator's trust expectation for later recovery. | resolved | The assignment now happens only after all preconditions and the durable PREPARED/COMMITTED journal write. Tests in `SnapshotImportCoordinatorTest` refuse a lower floor and a mismatched expectation, assert no staging/journal/floor mutation and unchanged `chainExpectation()`/`slotsPerEpoch()`, then verify a fresh coordinator refuses `COMMITTED` recovery without an explicit expectation while an accepted import adopts its expectation. |
| U5 | Medium | Local (`floorSource=0`) missed-slot floors claiming `derivedEpoch + 1` relied on the verifier proof without re-checking the witness against the store before writes; a pinned/self/forged/non-crossing/wrong-ancestry witness could not be distinguished locally. | resolved | `LocalFloorService.verifyLocalBoundaryProof` rejects missing or pinned-anchor proofs and self-witnesses, resolves the witness's actual reward-chain chainlength, rebuilds the canonical witness and requires `CasperService.witnessedEpochBoundaryHash` to land on the floor checkpoint before any marker/journal/floor write. Tests cover canonical acceptance and missing/pinned/self/forged/non-crossing/wrong-ancestry refusal with zero writes in `LocalFloorServiceTest`. |
| U6 | Medium | `AncestryCheckpointIndex.loadFloor` could use a `floor_<C>` terminator that belonged to an orphan/stale checkpoint or a floor no longer current, and resolved slots without local parameters. | resolved | `loadFloor` now resolves only the terminator belonging to the current verified floor baseline, validates canonical terminator rules including the authenticated lookback binding, returns `null` for stale/orphan terminators, fails closed on mismatches/corrupt records and resolves slots from local `NetworkParameters`. Tests cover orphan/stale shortcut refusal, missing current floor, tampered finality/digest/rows and canonical terminator loading in `AncestryCheckpointIndexFloorTest` and `FloorTerminatorReadTest`. |

## Cross-cutting rule after U1-U6

A locally persisted floor is trusted only through the centralized fail-closed
`VerifiedFloorBaseline` (chain/genesis/parameters/schema/rule/era, bundle,
durable anchor/terminator, authenticated lookback evidence and persisted
completion evidence), never by `FLAG_VERIFIED` alone. Every consumer that
compares a floor with snapshot state (serving source rebuilder, runtime
bootstrap/coordinator, commitment retained-slot resolution and terminator
index) validates through that baseline with the locally configured identity
and era, and every refusal writes nothing. The floor-terminator loader takes
the configured era explicitly (threaded through finality, fold, lookback,
window-pruner, computation, collector and fee-accounting reads); an explicit
era mismatch fails closed, while a caller with no established era leaves a
non-default-era terminator unused so the deterministic walk remains the
fallback instead of throwing. A serving rebuild refusal clears the installed
source/advertisement and cached rebuild artifacts. Snapshot commitment
production threads the configured era through provider, cache, persisted
lookup and computation. Local missed-slot floors require a non-pinned,
non-self crossing witness whose canonical store walk lands on the floor
checkpoint. Import expectations are adopted only once an import is durably
accepted.

## Follow-up review after d64fe3335 (2026-12-31)

A post-implementation read-only review of the U1-U6 tree identified two
remaining defects. Both are resolved in commit `ab8560c5e`
(`fix(snapshot): thread configured era into floor terminator reads`); evidence
is in `plan/verification/2026-12-31-consensus-reset-review/README.md`, plan
§16.24.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| F1 | High | `AncestryCheckpointIndex.loadFloor` hardcoded era `0L` while validating the current floor through `VerifiedFloorBaseline`, so an era-N chain threw on every finality/fold/lookback/window-pruner read instead of using or safely declining the terminator. | resolved | Added `loadFloor` overloads taking an explicit `expectedEraId` (and a nullable "no configured era" form): explicit mismatch fails closed, unknown era leaves non-default-era floors unused and returns `null` so the deterministic walk runs, and era-0 legacy behavior is unchanged. Threaded the configured era through `CasperService.finalityOnAncestry`, `AncestryFold.walk`/derive, `LookbackStateBuilder.build`, `HistoryWindowPruner.pruneFinalizedWindow`, `SnapshotComputation`, `SnapshotStateCollector`, `SnapshotCanonicalPosRules` and `SnapshotFeeAccounting`. Tests in `AncestryCheckpointIndexFloorTest` cover era-7 acceptance (loader, finality, fold), explicit era mismatch refusal, non-default-era unknown-era fallback without throwing, and era-0 unchanged; `HistoryWindowPruneUnitTest` covers era-7 coverage and unknown-era deferral. |
| F2 | High | `SnapshotRuntimeBootstrap.rebuildServingFromFloor` refusal paths returned `false` without clearing a previously installed serving source/advertisement or cached rebuild artifacts, so a tampered persisted floor after a successful rebuild left serving advertised. | resolved | Every refusal path in `rebuildServingFromFloor` and the public `rebuildServingFromPersistedFloor` error/absence paths now call `clearServingOnRefusal`: cache fields are dropped and `runtimeService.onFloorCleared()` clears the installed source/advertisement; zero store writes. New test `SnapshotRuntimeBootstrapTest.explicitRebuildRefusalClearsPreviouslyInstalledServingWithoutWrites` installs serving, tampers the floor, asserts `false`, no advertisement, one clear hook call and zero writes. |

## Follow-up review after ab8560c5e (2026-12-31)

A second post-implementation read-only review of the consensus-reset tree
identified two remaining era-threading defects: the finality-anchor wrappers
used by snapshot commitment and the collector's randao singleton still ignored
the configured era, and both production `HistoryWindowPruner` callers still
used the no-era overload. Both are resolved in commit `a849f6b63`
(`fix(snapshot): thread configured era into finality anchors and pruner
callers`); evidence is in
`plan/verification/2026-12-31-consensus-reset-review/README.md`, plan
§16.25.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| G1 | High | `CasperService.finalizedAnchorOnAncestry` (Block and hash forms) and `finalizedAnchorOnAncestryBelow` had no era overload, and `SnapshotCommitmentService.defaultAncestryProvider`/`SnapshotStateCollector.produceCanonicalSingletons` did not pass the configured era. On an era-N chain with a verified floor and no pre-floor bodies the anchor read ignored the floor, deferred, and zeroed the proposal commitment / randao singleton. | resolved | Added `long` and nullable `Long` `expectedEraId` overloads to all three wrappers with the `loadFloor` rules: explicit mismatch fails closed, `null` keeps the deterministic-walk fallback. Threaded `expectedEra.getAsLong()` through the default commitment provider (anchor and retained-slot lookup) and `ctx.eraId` into the collector's randao singleton. `AncestryCheckpointIndex.loadFloorBaseline` exposes the verified baseline, `VerifiedFloorBaseline` exposes the authenticated lookback finality anchor, and pruned-store anchors use that fact instead of reading pre-floor blocks/branch facts. Era-0 behavior is unchanged. Tests: `CasperServiceFinalizedAnchorEraTest` (era-7 anchor with no pre-floor bodies, era 0 unchanged, default selector era-7 + era-0 fail-closed, explicit mismatch), `SnapshotStateCollectorTest.eraNVerifiedFloorProducesRandaoFinalitySingletonWithoutDeferral`. |
| G2 | Medium | `BlockPruneService.prune` and `BlockStoreService.cleanUpDo` called the no-era `HistoryWindowPruner.pruneFinalizedWindow`, so an era-N verified floor terminator never covered the brfact window in production and cleanup deferred on every pass. | resolved | Both callers take an optional `SnapshotRuntimeSettings` injection (default era 0) and pass the configured era to the era-aware pruner. `BlockPruneService.pruneFinalizedWindow` is the single helper used by the scheduled pass. New `HistoryWindowPrunerProductionEraTest` drives both production callers and verifies era-7 deletion, era-0 deferral and absent-settings default deferral. |

## Follow-up review after 9e7f6f206 (2026-12-31)

A third post-implementation read-only review of the consensus-reset tree found
that both production `HistoryWindowPruner` callers still resolved the
finalized checkpoint through the no-era
`CasperService.getLastFinalizedCheckpoint(BlockStoreInterface)`, so the G2
fix did not work on an era-N pruned/snapshot-imported store: the no-era
finality read ignored the era-N floor, failed incomplete on missing pre-floor
bodies, and cleanup aborted before reaching the era-aware pruner. Resolved in
commit `bde091125` (`fix(snapshot): resolve pruner finalized checkpoint with
configured era`); evidence is in
`plan/verification/2026-12-31-consensus-reset-review/README.md`, plan §16.26.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| H1 | High | `BlockPruneService.prune` and `BlockStoreService.cleanUpDo` still called the no-era `CasperService.getLastFinalizedCheckpoint(BlockStoreInterface)`, so an era-N verified floor was ignored before the era-aware pruner call and the deterministic walk failed incomplete, deferring cleanup before the pruner ran. The mocked-`CasperService` production test did not exercise this path. | resolved | Added era-aware `CasperService.getLastFinalizedCheckpoint` overloads (`(store, expectedEraId)` and `(store, params, slotsPerEpoch, expectedEraId)`) that delegate to the era-aware `finalizedAnchorOnAncestry`; `BlockPruneService.prune` and `BlockStoreService.cleanUpDo` pass the configured snapshot era (default 0), and `cleanUpDo` defers on `TransientCheckException`. A finalized anchor resolved from the verified floor's authenticated `lookback:finality` boundary lies below the floor checkpoint, so `HistoryWindowPruner` accepts that boundary as brfact coverage only through the current `VerifiedFloorBaseline` (`loadCurrentFloorBaseline`) with an exact finality-boundary hash/chainlength match. `HistoryWindowPrunerProductionEraTest` now uses a real `CasperService` over an era-N `VerifiedFloorFixture` store with no pre-floor bodies and asserts both production callers delete the pre-window brfact row, era 0/absent settings defer on the era-N floor, and an era-0 floor keeps default behavior. |

## Compatibility note

Existing nodes with a persisted floor written before this pass lack the
`snapfloor/floorevidence` record and now fail closed at baseline load. That is
the intended fail-closed behaviour for U3; applying this build to an existing
chain's node-local `snapfloor` state requires explicit operator confirmation
(re-seeding or re-importing a verified floor) and was not performed here.
