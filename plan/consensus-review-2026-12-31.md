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

## Follow-up review I1-I3 (2026-12-31)

No genesis rule, activation epoch, production script or image is changed. With
no verified floor on the node (`snapshot.enabled=false`, the default), the
ancestry fold behaves exactly as before.

| Finding | Status | Summary |
|---|---|---|
| I1 (critical, floor nodes): live consensus used the windowed floor terminator as complete history | Fixed for locally produced floors | `AncestryFold.walk` stopped at `floor_<C>`, which carries only `W_confirmed` = 4688 chainlengths, while the withdrawal delay is 8192 slots. Older stake generations disappeared from the live fold used by withdrawals, slashing, replay checks and the active set, so a floor node could decide differently from a node without a floor. `AncestryCheckpointIndex.ensureSnapshot` then saved the shortened fold as a cumulative checkpoint. Live `walk` now continues below a `FLOOR_SOURCE_LOCAL` floor to the cumulative checkpoint or genesis, and an unreadable link defers. Snapshot-root code keeps the window through the separate `walkFromVerifiedFloor`. Test: `AncestryFoldFloorHistoryTest`. |
| I2 (high, floor nodes): Kafka offset marker dropped blocks beyond the floor | Fixed | Offsets are arrival order. A late or republished old block could bind the floor to an offset above newer blocks, which were then acknowledged without being stored. `BlockService.isPreFloorKafkaRecord` now also requires the block's own chainlength to be known and at/below the marker floor. Test: `BlockServiceKafkaMarkerTest`. |
| I3 (critical, snapshot-imported nodes): the same history loss as I1 | **Open: needs a design decision** | An imported node has no history below its floor, so the I1 fix cannot recover it. Pre-window generations must be seeded into the live fold from authenticated snapshot rows, or imported nodes must stay out of validation until a full withdrawal delay has passed since the floor. Do not run a snapshot-imported node as a validator until this is resolved. |

A node that already ran with `snapshot.localFloorAdvanceEnabled=true` before
this fix may hold shortened `ancckpt/fold_*` rows. The fix does not repair them;
rebuild such a node from full history before it validates.

## Follow-up review C1-C8 (2026-12-31)

A read-only follow-up review of the same tree restated I3 as C1 and added C2-C8
on the uncommitted I1/I2/floor-era work. Disposition is recorded in plan
§16.27; evidence is in
`plan/verification/2026-12-31-consensus-reset-review/README.md`. C1 is still
open and intentionally not implemented; C2-C8 are resolved in the working tree
as validation/fail-closed, chain-agnostic fixes. No production reset, upgrade,
deployment, image push or chain re-cut was performed.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| C1 | Critical | I3 remains open: a snapshot-imported floor ends live history at the `W_confirmed` window while the withdrawal delay is longer, so an imported validator can decide differently from a full node. | **open, design decision required** | Not implemented. Both candidate designs change block acceptance and need explicit user approval: (a) seed pre-window stake generations, exits/slashes and release state from authenticated `VerifiedFloorBaseline` membership plus canonical transitions above the floor, or (b) gate imported nodes out of validation/attestation/proposal until the floor is at least one withdrawal delay old. Do not run a snapshot-imported node as a validator until resolved. |
| C2 | Critical | A floor-window fold was persisted as a cumulative checkpoint (`historyStart == 0`) by `ensureSnapshot`. | resolved | `AncestryFold.fromFloor` records the window start as `historyStart`; `ensureSnapshot` skips any fold with `historyStart > 0` and reports whether a cumulative checkpoint exists; `Fold` has no seeded mode and `usableForLiveConsensus()` requires `historyStart == 0`. Follow-up K1 removed the unapproved seeded fold code. Tests: `snapshotImportedFloorDoesNotUseOrPersistAWindowedFold`, `snapshotImportDoesNotSeedPreWindowHistory`, `snapshotImportCompletionDoesNotSeedAStakeHistoryFold`. |
| C3 | High | Live walk trusted a shortened persisted `fold_*` checkpoint. | resolved | Live `checkpointFold` ignores every checkpoint not `usableForLiveConsensus()`; the same shared predicate gates `DatabaseFullBlockStore` active-set ancestry, `HistoryWindowPruner` coverage and `CasperService` finality; snapshot-root keeps the verified floor-window read. Follow-up K3 also fixed the dangling `recordConfirmedBeacon` index pointer. Pre-fix shortened rows are ignored and require an operator rebuild from full history. Tests: `shortenedPersistedCheckpointIsIgnoredByLiveWalk`, `localFloorDoesNotHideStakeHistoryBelowItsWindow`, `shortenedFoldDoesNotAuthorizeBrfactCleanup`, `shortenedFoldDoesNotChangeActiveSetMembership`. |
| C4 | High | `completeHistoryBelow` accepted any lower checkpoint and the local floor silently fell back to the window on missing history; snapshot-root floor identity was read raw. | resolved | Local floors continue below only through a cumulative (`historyStart == 0`) checkpoint; missing/pruned lower history throws `PrunedAncestryException`/`TransientCheckException` with no window fallback. Snapshot-root `floorAtOrBelow` verifies through `AncestryCheckpointIndex.loadCurrentFloorBaseline` (era-aware). A snapshot-imported floor without an approved live history defers. Tests: `floorWithoutLowerHistoryDefersAndSnapshotRootKeepsTheWindow`, `unreadableLowerHistoryDefersInsteadOfFallingBackToTheWindow`, `snapshotRootDoesNotTrustAnUnverifiedFloor`. |
| C5 | High | `BranchIssuance` trusted the node-local issuance index on imported windows. | resolved | Follow-up K2 removed all local-index decisions on a windowed fold: every non-confirmed local issuer resolves through authenticated `tokens` floor membership regardless of local block presence, and a missing local index scans the authenticated floor `token` image (unique match, proven absence, or deferral on unreadable/missing/ambiguous membership). Membership/baseline absence or mismatch defers. Tests: `BranchIssuanceFloorMembershipTest` (7 tests). |
| C6 | High | Configured snapshot era was not threaded into live `AncestryFold.walk`/branch-fold call sites. | resolved | `AncestryFold.walk` gained explicit era overloads; `resolveExpectedEraId` accepts explicit era, falls back to `store.snapshotExpectedEraId()`, keeps unknown/era-0 behavior unchanged, and wraps runtime failures as deferral. `StoreService` copies the configured era onto every created store. Explicit/configured mismatch fails closed. Follow-up K5 added `StoreServiceFactoryTest` era-propagation tests and `DatabaseFullBlockStoreFloorEraDbTest` for the real store live path. Tests: `storeConfiguredEraIsThreadedIntoLiveFoldAndEnsureSnapshot`, `slotServiceSeatBasisWalkUsesStoreConfiguredEra`, `storeConfiguredEraIsUsedByNoEraLiveFinalityAndMismatchFailsClosed`, `StoreServiceFactoryTest`, `DatabaseFullBlockStoreFloorEraDbTest`. |
| C7 | Medium | Kafka pre-floor skip used an unverified header claim and over-broad floor check. | resolved | Suppression now requires a non-fallback marker decision, a valid positive-floor marker bound to the record partition, and a known block position strictly below the floor (`0 <= lastMiningRewardBlock < floorChainlength`). Non-beacon blocks built on the floor, floor beacons, unbound partitions and unknown positions are never dropped. Tests: `BlockServiceKafkaMarkerTest`. |
| C8 | Low | `completeHistoryBelow` treated chainlength 0 as genesis without the `walkFacts` confirmed-genesis criterion. | resolved | Uses `getRewardChainLength == 0` plus `CanonicalConfirmation.isConfirmed(cursor, store, 0L)`, matching `walkFacts`; otherwise defers. Caching was considered and not added because floor advance or a late confirmation invalidates it and the cumulative checkpoint is at most one stride away. |

C1 remains the only open block-acceptance-affecting finding from this review. A
node that ran with local floor advance before this fix and holds shortened
`ancckpt/fold_*` rows (including rows from the removed preliminary seeded
fold) must be rebuilt from full history before it validates.

## Follow-up review of the C1-C8 fixes (2026-12-31): K1-K6

A read-only review of the C1-C8 implementation found six follow-up issues,
dispositioned in plan §16.28 and fixed in commit `6deeb536f`
(`fix(consensus): tighten floor-history live reads and issuance membership`).
Evidence, commands, counts and commit-bound SHA-256 hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`. Scope remains
validation/fail-closed and chain-agnostic; no L0 deployment/consensus rule,
genesis rule, production script, image, chain reset or new activation epoch
was changed.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| K1 | Critical | C1/I3 was implemented in the tree despite being documented open: `SnapfloorCoreJournal.writeCompletion` seeded `fold_<C>` via `ImportedStakeHistory`, live `checkpointFold` accepted `seeded` windowed checkpoints, and a snapshot floor without one threw. | resolved by removal; C1 still open | Removed `ImportedStakeHistory`, the import-completion call, `Fold.seeded` and all seeded-checkpoint acceptance. Import completion now writes only the verified floor terminator; a snapshot-imported floor defers on live reads. `LocalFloorServiceTest.snapshotImportCompletionDoesNotSeedAStakeHistoryFold` drives `SnapfloorCoreJournal.writeCompletion`; `AncestryFoldFloorHistoryTest.snapshotImportedFloorDoesNotUseOrPersistAWindowedFold` rejects even a legacy `W|start|1` fold. C1 still requires the user's design approval. |
| K2 | High | C5 was partial: an authenticated floor issuer whose block row was present locally fell through to `branchIsAuthoritative(...) -> null`; a null local index never consulted membership. | resolved | `BranchIssuance` now decides below-window from the fold window (`historyStart > 0`) plus authenticated `tokens` membership, never block absence. Every non-confirmed local issuer is membership-checked; a missing local index scans the authenticated floor `token` module image, allows proven absence, and defers on unreadable/missing/ambiguous rows. Tests: `BranchIssuanceFloorMembershipTest` (7 tests). |
| K3 | High | C3 was not applied to every live checkpoint reader: `DatabaseFullBlockStore` active-set ancestry and `HistoryWindowPruner` coverage loaded any `fold_*`; `recordConfirmedBeacon` left a dangling index pointer when `ensureSnapshot` refused. | resolved | Added shared `Fold.usableForLiveConsensus()` (`historyStart == 0`) and used it in live `checkpointFold`, active-set ancestry, brfact coverage and Casper finality. `ensureSnapshot` returns persistence status; `recordConfirmedBeacon` only points at a persisted cumulative checkpoint. Tests: `shortenedFoldDoesNotAuthorizeBrfactCleanup`, `shortenedFoldDoesNotChangeActiveSetMembership`. |
| K4 | High | `ImportedStakeHistory` trusted every pre-window `pos_state` row without proving confirming-beacon ancestry and validated only deposit rows. | resolved by removal | Moot after K1 removed the class. No imported pre-window lifecycle is trusted or derived. |
| K5 | Medium | C6 tests did not prove `StoreService` copies the configured era onto created stores and had no era-7/era-0 `DatabaseFullBlockStore` live-path test. | resolved | Added `StoreServiceFactoryTest` era-copy/absent tests and `DatabaseFullBlockStoreFloorEraDbTest` (real PostgreSQL: era-7 accepted, mismatch fails closed, era-0/no-era unchanged). |
| K6 | Medium | Full-reactor `mvn -B verify` was missing, the tree was uncommitted with no commit-bound hashes, and the targeted count did not match its per-class sum. | resolved | Committed `6deeb536f`; full `mvn -B verify` with PostgreSQL, all-module package, layer guard and `git diff --check` passed; README records corrected per-class counts and commit-bound SHA-256 hashes. |

C1 remains the only open block-acceptance-affecting item. The removed seeded
checkpoint path is gone from the tree; a node holding any pre-fix shortened or
seeded `ancckpt/fold_*` row must be rebuilt from full history before validating.

## Review CR-1 to CR-4 (2026-12-31)

A read-only review after `5663f48ec` found four critic classes. Disposition is
in plan §16.29; evidence and commit-bound hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`. CR-2 and CR-3
are resolved in commit `701bef813`
(`fix(consensus): require fold completeness proof and verify imported token rows`).
The bridge fold fixtures were updated to the proven `V|2` shape in follow-up
commit `c4ccbc706` (`test(bridge): update fold fixtures to proven V2 format`).
CR-1 and CR-4 were not implemented in that pass because both change block
acceptance / validator eligibility and needed the user to select design Option
A or Option B first. The operator selected Option B on 2026-12-31; the gate is
implemented and recorded in plan §16.31. No production reset/upgrade, image
push, chain re-cut, L0 consensus rule, genesis rule or activation gate was
changed.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| CR-2 | High | Legacy windowed `fold_*` rows written before the `W|` marker were read with `historyStart == 0` and trusted as cumulative live checkpoints by `checkpointFold`, `DatabaseFullBlockStore`, `HistoryWindowPruner` and `CasperService.finalityOnAncestry`. | resolved | Added explicit `completeHistory` proof and format `V|2` with a `G|1` line written only by a proven complete walk; `V|1` and unproven rows are never live-usable. `ensureSnapshot` refuses any fold without the proof. All four live consumers share `Fold.usableForLiveConsensus()`. Compatibility: every pre-fix `V|1` `fold_*` row is now ignored; rebuild from full history if needed. Tests: `legacyWindowedFoldWithoutCompletenessProofIsIgnoredByLiveWalk`, `completeCumulativeFoldCarriesCompletenessProof`, `ensureSnapshotDoesNotWriteCompletenessProofForWindowedFold`, `legacyWindowedFoldWithoutCompletenessProofIsIgnoredByFinalityScan`, `legacyWindowedFoldWithoutCompletenessProofDoesNotAuthorizeBrfactCleanup` and the active-set legacy check. |
| CR-3 | High | `BranchIssuance.importedIssuer` caught every `TransientCheckException` from `authenticatedFloorIssuer` as "not a member", and `authenticatedFloorIssuer` checked only the floor image value hash's presence rather than comparing the local token row canonical value hash. | resolved | Explicit `FloorMembership` result (`MEMBER`/`NOT_MEMBER`) where only proven key absence is `NOT_MEMBER`; unreadable baseline/module/row, index/row disagreement, identity mismatch and hash mismatch propagate as deferral. Local canonical `tokens` rows are read through `SnapshotStateRowSource` and accepted only when their A.1 leaf value hash matches the authenticated floor image value; identity is decoded from that proven row. Sibling non-members still fall through to the authenticated floor scan. Tests: `missingLocalIndexWithMismatchedFloorMemberDefers`, `missingLocalIndexWithUnreadableFloorMemberDefers`, `floorImageValueHashMismatchDefers`, `siblingNotMemberFallsThroughToAuthenticatedFloorScan` and the existing membership tests (11 total). |
| CR-1 (I3) | Critical | A snapshot-imported floor has no live stake history below its `W_confirmed` window; other consensus paths can still proceed from local tables. | resolved for validator eligibility (Option B) | Option B (chosen by the operator 2026-12-31): `ImportedFloorValidatorGate` refuses propose/attest/block building on a `FLOOR_SOURCE_SNAPSHOT` node until its chain epoch reaches `floor.checkpointEpoch + StakeService.withdrawalDelayEpochs(slotsPerEpoch)`, using the verified floor baseline and the chain-derived epoch; every unreadable/unverified floor refuses. Wired into `ValidatorDutyService.performDuty` and `isCurrentBlockBuilder()`. No block acceptance rule, genesis rule, activation epoch, fold format or storage schema changed; follower reads keep the fail-closed deferral. Tests: `ImportedFloorValidatorGateTest` (14) plus the 93-test duty regression set. Plan §16.30/§16.31. |
| CR-4 | Medium | No observable runtime status or operator enforcement for the imported-floor validator exclusion. | resolved | Deterministic reason on every gate decision, monotonic refusal/allow counters, `lastDecision()`/`lastRefusalReason()`, a WARN on a refused state change and an INFO when the gate opens, and `validatorDutyAllowed`/`validatorDutyGateReason`/`validatorDutyGateRefusalCount` in the L0 `getValidatorKey` diagnostic. Plan §16.31. |

## Compatibility note (CR-2)

Every `ancckpt/fold_*` row written before this pass is a legacy `V|1` row
without the completeness proof. Live consensus now ignores it (deferring or
walking past it to genesis/a proven checkpoint). Operators holding such rows
must rebuild the node from full history; no automatic migration trusts them.

## CR-1/CR-4 decision and resolution

The decision brief for CR-1 and CR-4 (what is enforced today, what Option A and
Option B each touch, blast radius, cost and a recommendation) is plan §16.30 in
`plan/consensus-state-snapshot-history-compaction.md`. The operator selected
Option B on 2026-12-31; the implemented gate, its observable refusal and its
tests are recorded in plan §16.31.

## Follow-up review CR-5 to CR-8 (2026-12-31)

A read-only review of the Option B gate implementation (`b4ac673ca`, record
above) found four remaining critics. All four are resolved in validation-only,
fail-closed code in commit `9ab0d6396`
(`fix(consensus): require proven live fold and verified floor for imported-floor duty`);
the plan record is §16.32 and evidence is in
`plan/verification/2026-12-31-consensus-reset-review/README.md`
("CR-5 to CR-8 verification"). No consensus rule, block acceptance rule,
genesis rule, activation epoch, fold format, storage schema, production script,
image, chain reset or L0 deployment behaviour changed, and no production
command was run.

| # | Severity | Finding | Status | Resolution |
|---|---|---|---|---|
| CR-5 | Critical | The Option B gate allowed on epoch arithmetic alone while `AncestryFold.checkpointFold` still threw `TransientCheckException` ("snapshot-imported floor has no live stake history ...") for every live walk on a `FLOOR_SOURCE_SNAPSHOT` floor. An "allowed" node logged promised resumption, then threw on every tick inside `performDuty` (`SlotTickService` backed off) and returned `false` in `isCurrentBlockBuilder`. | resolved (fail-closed) | `ImportedFloorValidatorGate` now proves the gated live read before allowing: it resolves the confirmed reward tip and runs `AncestryFold.walk(anchor, tipChainlength, store, params, era)`, requiring `isComplete() && completeHistory() && historyStart() == 0`. Any deferral, incomplete or windowed fold refuses with a stable `live-history-deferral` log key and a reason naming the deferral cause. The probe is read-only and memoised per (floor checkpoint, chain epoch, slotsPerEpoch, era). A refusal WARN says duty resumes only once the floor is past the required epoch AND a complete live fold is proven; the ALLOW log is only reached after that proof. Tests: `snapshotFloorAtTheWithdrawalDelayStillRefusesWithoutProvenLiveFold`, `snapshotFloorAtTheDelayAllowsOnlyWithProvenLiveFold`, `snapshotFloorAtTheDelayStillDefersWhenOnlyAnUnprovenFoldExists`, `performDutyRefusesImportedFloorWhoseLiveFoldStillDefers`. A horizon-bounded or seeded live fold that actually resumes duty on an imported floor is Option A and remains a separate, unapproved consensus change (plan §16.30/§16.32). |
| CR-6 | High | The gate trusted the raw persisted `floorSource` flag: any value other than `FLOOR_SOURCE_SNAPSHOT` (including `FLOOR_SOURCE_LOCAL` and unknown/corrupt ints) allowed without baseline verification, contradicting the pass-wide rule that a locally persisted floor is trusted only through `VerifiedFloorBaseline`. | resolved | Every persisted floor is loaded and verified through `AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch, eraId)` before the source is used; a missing baseline or a verification failure refuses (`baseline-missing` / `baseline-unverified`). Only the verified `floorSource` decides eligibility: verified `FLOOR_SOURCE_LOCAL`, no persisted floor and no snapshot-floor capability allow; any other source refuses (`unknown-floor-source`). Tests: `tamperedLocalFloorRefusesEvenThoughRawFlagSaysLocal`, `persistedUnknownFloorSourceTwoRefusesValidatorDuty`, `persistedFloorSourceNegativeOneRefusesValidatorDuty`, `verifiedLocalFloorAllowsValidatorDutyWithCompleteHistory`, `noPersistedFloorAllowsUnchanged`, `noSnapshotFloorCapabilityAllowsUnchanged`, each asserting zero store writes. |
| CR-7 | Medium | The gate threshold was `floorEpoch + withdrawalDelayEpochs(slotsPerEpoch)` (`ceil(8192/slotsPerEpoch)`), below the fixed-epoch `StakeWeights.SEAT_LEASE_EPOCHS = 256` when `slotsPerEpoch > 32` (64 slots gave 128 epochs). | resolved | Added `ImportedFloorValidatorGate.requiredLookbackEpochs(slotsPerEpoch) = max(withdrawalDelayEpochs(slots), SEAT_LEASE_EPOCHS)`, documented over the consensus horizons (`ATTESTATION_LOOKBACK_EPOCHS=10`, `INACTIVITY_WINDOW_EPOCHS=8`, `SLASHING_LOOKBACK_EPOCHS=8`, `PRUNE_LOOKBACK_EPOCHS=20`, withdrawal delay, seat lease), and used it for the threshold and reason. Tests: `requiredLookbackIsTheMaximumConsensusLookback` (32, 8 and 64 slots) and `seatLeaseLookbackDominatesAtSixtyFourSlots` (`floorEpoch + 128` refuses short, `floorEpoch + 256` reaches the CR-5 probe). |
| CR-8 | Medium | The L0 `getValidatorKey` diagnostic called `evaluate(...)`, so a read-only HTTP poll incremented the JVM-global counters, replaced `lastDecision()` and could emit the one-time state-change log; it also dereferenced `networkParameters` without the neighbouring null guard. | resolved | Split `evaluate` (enforcing entry: counters, `lastDecision()`, one state-change log) from `peek` (same private decision method, no counters, no `lastDecision()` replacement, no log). `DispatcherController.getValidatorKey` now null-guards `networkParameters`, skips evaluation and reports `not-applicable` without a validator key, and calls `peek`; the response field names `validatorDutyAllowed`, `validatorDutyGateReason` and `validatorDutyGateRefusalCount` are unchanged. Tests: `peekDoesNotCountOrPublishADecision` and `ValidatorKeyDiagnosticTest` (3). The optional per-slot memo in `isCurrentBlockBuilder` was not added because its only caller (`BlockBatchService.builderGateWithWarmup`) already memoises per slot and moving the slot read would break the "refuses before reading the slot" invariant. |

**Compatibility / operations (CR-5 to CR-8).** No-floor, no-capability and
verified local-floor nodes are unchanged. A snapshot-imported node past the
required epoch whose live fold still defers now receives an accurate,
observable refusal instead of a misleading `validatorDutyAllowed=true` that
threw on the first read; the node still follows the chain but remains out of
duty until a complete live fold is proven (rebuild from full history, or the
unapproved Option A design). Nodes whose persisted floor predates the durable
completion evidence now fail closed at gate evaluation, consistent with the
existing U3 compatibility rule.
