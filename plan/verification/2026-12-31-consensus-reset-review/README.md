# Consensus reset review U1-U6 verification (`2026-12-31`)

Baseline commit: `43539dfd3` (`docs(snapshot): record second-pass review
verification commit`) on branch `consensus-reset`.
Implementation commit (code and tests): `d64fe3335`
(`fix(snapshot): close U1-U6 consensus-reset review findings`).
Follow-up test fixture commits:

- `63f0e39e8` (`test(snapshot): seed verified floors in history-window pruner
  tests`)
- `9e7767729` (`test(floor): allow extra modules in verified floor fixture`)
- `1acf2d3c6` (`test(security): seed verified floors in L1 security fixtures`)

Review record: `plan/consensus-review-2026-12-31.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md` §16.23.

Scope: validation-only fail-closed fixes for U1-U6. No production reset,
upgrade, deployment, image push, chain re-cut, consensus-rule change or
running-chain mutation was performed. All code changes are chain-agnostic
(`bigt-ai-core`/`bigt-ai-servercore`).

## Findings fixed

### U1. Every serving/source floor consumer uses `VerifiedFloorBaseline`

- `SnapshotServingSourceRebuilder.rebuild` (including the era-aware overload)
  loads the persisted floor through `VerifiedFloorBaseline` with local
  parameters, genesis and configured era, then re-computes and compares the
  floor byte-for-byte. Refusals perform no writes.
- `SnapshotRuntimeBootstrap.rebuildServingFromPersistedFloor` validates the
  floor milestone before rebuilding/installing the source; refusal clears
  serving/advertisement without store writes.
- `SnapshotRuntimeCoordinator.onFloorIndexed`/`refreshFromPersistedFloor`
  re-validate the full baseline (with the configured era from
  `SnapshotRuntimeService`/`SnapshotRuntimeBootstrap`) before installing a
  source.
- `SnapshotCommitmentService.retainedSlotOrNull` now verifies a snapfloor
  fallback through `VerifiedFloorBaseline` (era-aware overload) instead of
  reading `FLAG_VERIFIED`/slot fields directly.
- Tests: `SnapshotRuntimeCoordinatorTest` (coherent acceptance, era-0 vs era-7
  refusal, tampered chain identity, zero writes), `SnapshotRuntimeBootstrapTest`
  (tampered identity refused with no rebuild/writes), `SnapshotServingSourceRebuilderTest`
  (tampered identity refused with no compute/writes), `SnapshotCommitmentServiceTest`
  (missing evidence/corrupt floor defers, era mismatch defers) and
  `VerifiedFloorBaselineTest` (persisted evidence required/must match bundle).

### U2. Snapshot commitment era is threaded through production and cache

- `SnapshotCommitmentService.CommitmentProvider` gained an era-aware
  `snapshotCommitment(..., long eraId)` overload; the legacy implementation
  fails closed for non-default eras. The service takes the configured era from
  `SnapshotRuntimeSettings`/explicit configuration, includes it in cache keys,
  retained-slot baseline lookups and PostgreSQL computation.
- `SnapshotRootCache.snapshotCommitment` gained an era overload; era is part of
  `Key`, persisted lookup and `SnapshotComputation.compute` (negative era is
  rejected). `SnapshotRootCachePersistence` serializes the era in its key.
- Tests: `SnapshotCommitmentServiceTest.configuredEraIsThreadedIntoProviderAndIsolatesTheCache`
  and `providerWithoutEraSupportFailsClosedForNonDefaultEra`; `SnapshotRootCacheTest.configuredEraIsPartOfTheRootCacheKeyAndIsolation`.

### U3. Authenticated `lookback:hdrchain`, singleton canonicality and durable floor evidence

- `SnapshotFloorVerifier.LookbackEvidence` now carries the `lookback:hdrchain`
  entry (with compatibility constructors). Live verification requires it,
  binds anchor chainlength/header-chain digest and checks the authenticated
  leaf. `verifyLookbackEpochLeaves` rejects non-empty keys for the
  `finality`/`hdrchain`/`floorterm` singleton domains in addition to
  duplicate/non-canonical `ckpt`/`just` epochs.
- `SnapshotCompletionRecord` is version 2 (encodes optional hdrchain; legacy v1
  decodes for compatibility but fails closed at live verification).
  `SnapfloorState` persists `floorevidence` and `SnapfloorCoreJournal` writes it
  atomically with completion. `VerifiedFloorBaseline` requires persisted
  evidence matching the stored floor/membership/images/anchor/terminator.
- Tests: `SnapshotFloorVerifierTest` (missing/mismatched hdrchain and
  non-empty singleton keys through the live path),
  `SnapfloorStateTest.floorEvidenceRoundTripsHdrchainAndLegacyV1Decodes`,
  `VerifiedFloorBaselineTest.persistedFloorEvidenceIsRequiredAndMustMatchTheStoredBundle`,
  plus existing duplicate/non-canonical lookback leaf tests.

### U4. Refused import never poisons chain expectation or recovery trust

- `SnapshotImportCoordinator.importSnapshot` now adopts `slotsPerEpoch` and
  `expectation` only after every precondition and the durable
  PREPARED/COMMITTED journal write.
- Tests: `SnapshotImportCoordinatorTest.refusedImportDoesNotPoisonChainExpectationOrRecoveryTrust`
  refuses a lower floor and a mismatched expectation, asserts unchanged
  expectation/slots/staging/journal/floor, then verifies a fresh coordinator
  fails closed on `COMMITTED` recovery without an explicit expectation and an
  accepted import adopts its expectation.

### U5. Local missed-slot floors verify the witness against the store

- `LocalFloorService.verifyLocalBoundaryProof` rejects missing/pinned/self
  proofs, resolves the witness's actual reward-chain chainlength, rebuilds a
  canonical witness and requires `CasperService.witnessedEpochBoundaryHash` to
  land on the floor checkpoint before any marker/journal/floor write.
- Tests: `LocalFloorServiceTest.localMissedSlotFloorAcceptsCanonicalCrossingWitness`,
  `localMissedSlotFloorRefusesMissingOrPinnedProofWithoutWrites`,
  `localMissedSlotFloorRefusesSelfForgedNonCrossingAndWrongAncestryWitnesses`
  (zero writes asserted via untouched floor/marker).

### U6. Terminator index only uses the current verified floor terminator

- `AncestryCheckpointIndex.loadFloor` returns the terminator belonging to the
  current verified floor baseline only, validates canonical terminator rules
  and authenticated lookback binding, returns null for stale/orphan
  terminators, fails closed on mismatch/corruption, and resolves slots from
  local parameters.
- Tests: `AncestryCheckpointIndexFloorTest` stale/orphan refusal, missing
  current floor, tampered finality/digest/rows and canonical loading;
  `FloorTerminatorReadTest` rewritten around the verified floor fixture.

## Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -q -DskipTests package` | `d64fe3335` | 0 | package succeeded |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='AncestryCheckpointIndexFloorTest,BlockStreamHandlerFloorOffsetTest,FloorTerminatorReadTest,KafkaFloorOffsetBootstrapTest,KafkaFloorOffsetMarkerTest,KafkaFloorOffsetTrackerTest,KafkaFloorReplayGuardTest,LocalFloorAdvanceHookTest,LocalFloorServiceTest,LookbackCodecTest,LookbackStateBuilderTest,SnapfloorStateTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotFloorVerifierTest,SnapshotImportCoordinatorTest,SnapshotLiveReadinessTest,SnapshotP2PHandlerTest,SnapshotP2PSyncTransportTest,SnapshotReadDoesNotWriteTest,SnapshotRecordsTest,SnapshotRootCachePersistenceTest,SnapshotRootCacheTest,SnapshotRuntimeBootstrapRootCacheTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest,SnapshotSelectorTest,SnapshotServingCredentialsTest,SnapshotServingCredentialToolTest,SnapshotServingLifecycleTest,SnapshotServingSourceRebuilderTest,SnapshotStateCollectorCanonicalTest,SnapshotStateCollectorTest,SnapshotSyncServiceTest,SnapshotVoteCodecTest,SnapshotVoteCollectorTest,SnapshotVoteGuardTest,StateSnapshotBuilderTest,VerifiedFloorBaselineTest,SnapshotCommitmentServiceTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `d64fe3335` | 0 | `BUILD SUCCESS`, core 60 tests + servercore 352 tests = 412 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=HistoryWindowPruneUnitTest,HistoryWindowPruneDbTest -Dsurefire.failIfNoSpecifiedTests=false test` | `63f0e39e8` | 0 | `HistoryWindowPruneUnitTest` 7/7 and `HistoryWindowPruneDbTest` 5/5 passed |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=AncestryCheckpointIndexFloorTest,FloorTerminatorReadTest,VerifiedFloorBaselineTest,SnapshotFloorAssemblerTest,SnapshotCommitmentServiceTest,SnapshotRuntimeCoordinatorTest -Dsurefire.failIfNoSpecifiedTests=false test` | `1acf2d3c6` | 0 | 60 tests passed after the fixture module-support change |
| `mvn -B verify` | `1acf2d3c6` + docs | 0 | `BUILD SUCCESS`: core 681 (8 skipped); servercore 1878 unit + 16 IT; bridge 294; layer0-server 292 unit (10 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `1acf2d3c6` + docs | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `1acf2d3c6` + docs | 0 | no whitespace errors |

The final clean full-reactor run above supersedes two earlier full-reactor
attempts of `63f0e39e8`: one passed core/servercore/bridge and failed only the
pre-existing probabilistic `ParallelBranchReconcileTest.lowerHashSameChainlengthSiblingIsRefused`
fixture (64 candidate timestamps with no lower-hash sibling; an isolated rerun
of that test passed 6/6), and one passed core/servercore/bridge/layer0-server
and failed only four L1 security errors caused by the old minimal floor
fixtures (fixed by `9e7767729` and `1acf2d3c6`; targeted runs of
`SecurityActionSupportTest` 8/8 and `SecurityQueryServiceTest` 7/7 passed).

Logs are under the local scratch path (`verify5.log` for the final run, plus
`verify2.log`, `verify4.log`, `verify_l1.log`, `hwp2.log`, `sec.log` and
`fixture_backcompat.log` for earlier/targeted runs).

## Artifact SHA-256 hashes (code/test tree `1acf2d3c6`; unchanged entries from `d64fe3335`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `98be7e8b632ba9a8a1b22751f91aad2c6ff85c475dfa7ece75d55a170b64c7ed` |
| `bigt-ai-core/src/test/java/net/bigtai/state/SnapshotFloorVerifierTest.java` | `7fec55779fbdbf4ae66afdeeb322cb95ccf767acc77041c0100ff7bbd046142b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `b2984511c1f9659a3f9f21689f79d2ee13eb56163670e627a5817d3b5c9c1a23` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotCommitmentService.java` | `c7542b5098980ce9fed47cac4123d8ae1663a88bcf1751cd9afc5ae6551df4b6` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeBootstrap.java` | `e6d4ee5195b66e8db3c9ccf2406ec24e509f60222cacf45543f458c6740efecf` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeCoordinator.java` | `b0dab728ff06266b7ac7f9f2a89a69af3c240df3df79168af8b12fb3cd32c72d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeService.java` | `60dece8da78f97ca89842c238324b6c953bd7522a4fddf9e271a6181306f1c45` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotServingSourceRebuilder.java` | `9a278e5d525e90569123fd2031058d909ee1c38a88c496a199f2be43a5b1aff7` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/LocalFloorService.java` | `664bcf2954a8fb36528b3112b74bf59074de9e7436875df188b32abae86e35f2` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapfloorCoreJournal.java` | `26702db464d8b17d72c980d19ff4951eb5b6f3b38a5050306c0e81b151f42acd` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapfloorState.java` | `b53166daad6e34a36ac9bca10efa721831f35e00895d0854556ce2acda195231` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotCompletionRecord.java` | `16f308aa12ce94c0088fc3b98e48bc892a83df63dda5740d2195677334181a22` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFloorAssembler.java` | `26ebaf1c98c41bff8df0978a0c804c0f675ec572ec2578cf846dd6fbbe9f73f6` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotImportCoordinator.java` | `01fafb87083749fa012baf6a5bddb76db7f3e7e96f36ad8c53fb1abb11cf2e08` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotRootCache.java` | `624a15a00e6f6aa93f8319fc7487c0b20cd0e6dd2aa08111015d617c5982c11a` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/VerifiedFloorBaseline.java` | `a75476641ae7bbb8776ad5d99a23a7fed057316fbb7ab55ba0176c656afc7350` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryCheckpointIndexFloorTest.java` | `b0973bb32176cf9b2c95bdeb90c8d9fe6263eaabf9d71b0eb32a0ba8dbc859e0` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/FloorTerminatorReadTest.java` | `50c571ea669e2fe7f85719a708a98d721bb78089cb2c6163d8b45f3c5061bf96` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotCommitmentServiceTest.java` | `314a74c821175723a97beab39f4eed7c9e1466115cec3f8f688ba7cf9683a464` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotRuntimeBootstrapTest.java` | `baf5fcbcc65a46c0c8fcfa0de7ff5a93912927ded1d0dab05a06f021eb4e828b` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotRuntimeCoordinatorTest.java` | `0724c613d26bfa054bdf57336bbe444c02109b1677f6d0d5f591bb36eb4e454c` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotServingCredentialsTest.java` | `96d5456ded346490dff778eebb9421bba464593c61693bc3ed2274205792700e` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotServingSourceRebuilderTest.java` | `4e76dfbf482deaf2f6c1b16daf302a26a8ef2ddf9c9c592a4455c2c371ad7975` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/LocalFloorServiceTest.java` | `51c8874817303e16636d91a576b57fb7c0144eb5f40da901c051251ea093cc08` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapfloorStateTest.java` | `63bc0ac2e5ba22f77a0ecc9402ede3ed701d79b31e93544760aa6d6afaa01ce3` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotFloorAssemblerTest.java` | `1c9da6e92ea12ba8067b6b5d5437d881f02b3cb35fdecbc1b3d735d36e6a21c4` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotFloorTerminatorDerivationTest.java` | `6d6eb360fee4f058aea6d910d6d1a4168450a1fadd208e2f7d7a4d3776cbec9f` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotImportCoordinatorTest.java` | `6e966ad1c9af876c5787407ba294eba0fef1cbef72f8c8514f5af6e2bb2b461f` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotRootCacheTest.java` | `7e97a6d919e3cd338e317268cd3a25b217b80df902cce40836ea31c421c4ab62` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorCanonicalTest.java` | `a16c66742904db819881b267bdff0bd5fba7a09a3ee9458e1280380974bd5f4b` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorTest.java` | `48391b767c3bef9c225f9c554b6e4ad981bc26639af9456c89cb1a9f282b2b78` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorBaselineTest.java` | `6d71d134263a8ddc21e354eb847f223a27644eeac5b81f75743d0a73a6db1fdc` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorFixture.java` | `73428b1f7e912ac182621124aaaff0fdb8faa0f5eea73ed04b2f9144babb1b17` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPruneUnitTest.java` | `41130a1b1b7f58fc86d321ad621a53848c6147c1ecab49f6b32169ddb2946a9c` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPruneDbTest.java` | `c97d24031ad4f371bbb845657705a97ea728ff7a3d837d7da28b0baa417b01c5` |
| `l1-order-server/src/test/java/net/bigtai/l1/order/security/SecurityActionSupportTest.java` | `2689fb5013bc05dfd479e1f41e11f2e40f47fc2a732b4e2c4be1e1fbded361ff` |
| `l1-order-server/src/test/java/net/bigtai/layer1/service/SecurityQueryServiceTest.java` | `c9f0e96301cbb09b47a8e7a5b5a5a43ba65c40ed79f2f4c1740af2cdb32c2f4c` |

Hashes were computed with `git show <commit>:<file> | sha256sum`; the
history-window fixture tests were recomputed at `63f0e39e8`, the floor fixture
at `9e7767729`, and the L1 security fixtures at `1acf2d3c6`.

## Follow-up review F1-F2 verification (commit `ab8560c5e`)

Post-U1-U6 review findings F1 (configured snapshot era was hardcoded to `0L` in
the floor-terminator loader) and F2 (a refused serving rebuild left the
installed source/advertisement and cache in place) were fixed in commit
`ab8560c5e` (`fix(snapshot): thread configured era into floor terminator
reads`). Scope remains validation/refusal-only and chain-agnostic; no
consensus rule, genesis rule, production script, image, chain reset or
deployment was changed. Review record and plan disposition:
`plan/consensus-review-2026-12-31.md`, plan §16.24.

### Findings fixed

- **F1:** `AncestryCheckpointIndex.loadFloor` gained explicit
  `expectedEraId` and nullable no-era overloads. Explicit mismatch fails
  closed; with no established era a non-default-era terminator is not used
  and `null` is returned so the deterministic walk remains the fallback;
  era-0 legacy behavior is unchanged. The configured era is threaded through
  `CasperService.finalityOnAncestry`, `AncestryFold.walk`/derive,
  `LookbackStateBuilder.build`, `HistoryWindowPruner.pruneFinalizedWindow`,
  `SnapshotComputation`, `SnapshotStateCollector`, `SnapshotCanonicalPosRules`
  and `SnapshotFeeAccounting`.
- **F2:** Every refusal path in `SnapshotRuntimeBootstrap.rebuildServingFromFloor`
  and the public hook's absence/error paths now call
  `clearServingOnRefusal`, which drops `cachedServingSource`/
  `cachedFloorEncoding` and asks `runtimeService.onFloorCleared()` to clear
  the installed source/advertisement, with zero store writes.

### Tests added

- `AncestryCheckpointIndexFloorTest`:
  `eraNVerifiedFloorTerminatorAcceptedWithConfiguredEra` (era-7 loader,
  finality shortcut and fold), `eraMismatchRefusedWithoutPoisoningDeterministicWalk`
  (explicit era mismatch refusal, unknown-era `null` fallback without throwing,
  era-0 legacy acceptance).
- `HistoryWindowPruneUnitTest`:
  `eraNFlooredCoverageRequiresConfiguredEraAndUnknownEraDefers` (era-7
  coverage accepted with explicit era; unknown-era defers without writes).
- `SnapshotRuntimeBootstrapTest`:
  `explicitRebuildRefusalClearsPreviouslyInstalledServingWithoutWrites`
  (installed source cleared, no advertisement, zero writes).

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='HistoryWindowPruneUnitTest,AncestryCheckpointIndexFloorTest,SnapshotRuntimeBootstrapTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `ab8560c5e` | 0 | `BUILD SUCCESS`: 37 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='AncestryCheckpointIndexFloorTest,FloorTerminatorReadTest,SnapshotRuntimeBootstrapTest,LookbackStateBuilderTest,SnapshotComputationTest,HistoryWindowPruneUnitTest,SnapshotStateCollectorCanonicalTest,VerifiedFloorBaselineTest,SnapshotFloorAssemblerTest,SnapshotFloorVerifierTest,SnapshotImportCoordinatorTest,SnapshotCommitmentServiceTest,SnapshotRootCacheTest,LocalFloorServiceTest,LocalFloorAdvanceHookTest,SnapshotRuntimeCoordinatorTest,SnapshotServingSourceRebuilderTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `ab8560c5e` (pre-extra HistoryWindow test) | 0 | `BUILD SUCCESS`: 224 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B verify` | `ab8560c5e` | 0 | `BUILD SUCCESS` (35:46): core 681 (8 skipped); servercore 1882 unit + 16 IT; bridge 294; layer0-server 292 unit (9 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `mvn -q -DskipTests package` | `ab8560c5e` + docs | 0 | package succeeded |
| `helper/check-layer-deps.sh` | `ab8560c5e` + docs | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `ab8560c5e` + docs | 0 | no whitespace errors |

Logs: `verify6.log` (full reactor), `targeted.log`, `targeted2.log` and
`package_final.log` under the local scratch path.

### Artifact SHA-256 hashes (commit `ab8560c5e`)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `6829f05b99dd049b71850becf7196c2edcafcdd57b16d69e484464099903407c` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryFold.java` | `69c8c2a887be660f02de7014c012d0a09e96bc431fc6552770afb31f0adc5092` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `a09cb1108ca4c21384ac791b00ac95cfa8c011e88750876d8dff7a46244506d0` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/HistoryWindowPruner.java` | `21f2430bd842957c163ec5ab76316c61b2358f4f179dbf77a7a7f9a01ec6be9e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LookbackStateBuilder.java` | `65e1a8e893533e16de29fa16f84a2f4a35ecb37c05ead14add80abb10c53e99d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeBootstrap.java` | `ec1e7f20425b623934ee1aaa53eb73b019bae19e4fdc7fe3127a46a63f20b93b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotCanonicalPosRules.java` | `562ee940bbd2e45e21f53cb7b5678524afa0a087c928ddcbe47664c29f0f5cba` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotComputation.java` | `3624d9f89609bfc550330f9ca492509237cff5373d67647226542852c51cbb67` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFeeAccounting.java` | `19e67b8dd0771d6e3e233af55db45b9c58d75ca8608e80fa87af9399fd70f1b4` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `0b1f2b00d067f308b7ab3002db03bb79146805f35e111735924ffb6f70d3f9fc` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryCheckpointIndexFloorTest.java` | `dbe94ae55110aeeb1c7aebea4c96e95fd54f96d72094d2cd3bea9c32ab9d0bc1` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPruneUnitTest.java` | `0e6f46757e8298f9fa313c7150c88d94c64cedfb3e8807507ecc3066ff526564` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotRuntimeBootstrapTest.java` | `e1bab229598e42b201a4bded9023705ef0ed58b67c84ee86a812c9b8688d8532` |

## Follow-up review G1-G2 verification (commit `a849f6b63`)

A second post-F1-F2 review identified G1 (the configured snapshot era was not
threaded into the finality-anchor wrappers used by snapshot commitment and
the collector's randao singleton) and G2 (both production
`HistoryWindowPruner` callers used the no-era overload). Both were fixed in
commit `a849f6b63` (`fix(snapshot): thread configured era into finality
anchors and pruner callers`). Scope remains validation/refusal-only and
chain-agnostic; no consensus rule, genesis rule, production script, image,
chain reset or deployment was changed. Review record and plan disposition:
`plan/consensus-review-2026-12-31.md`, plan §16.25.

### Findings fixed

- **G1:** `CasperService.finalizedAnchorOnAncestry` (Block and hash forms) and
  `finalizedAnchorOnAncestryBelow` gained `long` and nullable `Long`
  `expectedEraId` overloads with `loadFloor` semantics: an explicit mismatch
  fails closed, `null` keeps the deterministic-walk fallback, and era-0
  behavior is unchanged. `SnapshotCommitmentService.defaultAncestryProvider`
  passes the configured era to the anchor read and the retained-slot lookup;
  `SnapshotStateCollector.produceCanonicalSingletons` passes `ctx.eraId` for
  the randao `fseed`/`fsep` singletons. `AncestryCheckpointIndex.loadFloorBaseline`
  exposes the verified baseline, `VerifiedFloorBaseline` exposes the
  authenticated lookback finality anchor, and the anchor wrappers use that
  fact when the ancestry scan terminates at the verified floor, so a pruned
  store with no pre-floor blocks or branch facts produces the anchor without
  deferral.
- **G2:** `BlockPruneService` and `BlockStoreService` now take an optional
  `SnapshotRuntimeSettings` injection (era 0 when absent) and pass its
  configured era into `HistoryWindowPruner.pruneFinalizedWindow`, so an era-N
  verified floor terminator covers the brfact window. `BlockPruneService`'s
  scheduled pass calls the shared `pruneFinalizedWindow` helper.

### Tests added

- `CasperServiceFinalizedAnchorEraTest` (4 tests):
  `eraNVerifiedFloorProducesAnchorWithoutPreFloorBodies` (era-7 anchor and
  strict-below wrapper from the authenticated floor finality fact with no
  blocks/branch facts), `eraZeroFloorAnchorBehaviorIsUnchanged`,
  `defaultCommitmentSelectorUsesEraNFloorAnchor` (era-7 acceptance plus
  era-0 fail-closed), `explicitEraMismatchFailsClosed`.
- `SnapshotStateCollectorTest`:
  `eraNVerifiedFloorProducesRandaoFinalitySingletonWithoutDeferral` (era-7
  floor produces `fseed`/`fsep` leaves without deferral; an era-0 collector
  fails closed).
- `HistoryWindowPrunerProductionEraTest` (2 tests): both production callers
  delete a pre-window brfact row under an era-7 floor, and neither deletes
  under era-0 settings or absent settings.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='CasperServiceFinalizedAnchorEraTest,HistoryWindowPrunerProductionEraTest,SnapshotFloorVerifierTest,LookbackCodecTest,SnapshotImportCoordinatorTest,VerifiedFloorBaselineTest,SnapshotFloorAssemblerTest,SnapshotServingSourceRebuilderTest,SnapshotRuntimeCoordinatorTest,SnapshotRuntimeBootstrapTest,SnapshotCommitmentServiceTest,SnapshotRootCacheTest,LocalFloorServiceTest,LocalFloorAdvanceHookTest,AncestryCheckpointIndexFloorTest,SnapshotComputationTest,LookbackStateBuilderTest,HistoryWindowPruneUnitTest,SnapshotStateCollectorTest,SnapshotStateCollectorCanonicalTest,AncestryFoldTest,FloorTerminatorReadTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `a849f6b63` tree | 0 | `BUILD SUCCESS`: 258 tests, 0 failures, 0 errors, 0 skipped (core 31, servercore 227) |
| `mvn -q -DskipTests package` | `a849f6b63` tree | 0 | package succeeded |
| `mvn -B verify` | `a849f6b63` tree | 0 | `BUILD SUCCESS` (36:21): core 681 (8 skipped); servercore 1889 unit + 16 IT; bridge 294; layer0-server 292 unit (10 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `a849f6b63` tree | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `a849f6b63` tree | 0 | no whitespace errors |

Logs: `targeted.log`, `package.log` and `verify.log` under the local scratch
path.

### Artifact SHA-256 hashes (commit `a849f6b63`)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `16414587135c07eaaa357351fb4cd1688802716ca523556e3fcabbb8b4b3c092` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `c72175aa33e4bde27cf9d8284ea1a6684081ca610da45ab0f8365d3d67613876` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotCommitmentService.java` | `13b6f254fd6ec57d86ba5b56ed3adbedd8be2726c01f24d64a0a3f9e4fbef15e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/schedule/BlockPruneService.java` | `e524f072fb87d4cf3bd7ed87e48410b9b11b1abe900a206bd24cb01c384c8a2b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/BlockStoreService.java` | `749ea432c984fb6899cfb71d7234dd37f556c076b058b18c8fd0fa3031b9cf55` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `ca348df96860cf51c07417f03158fda8ce9df92be13fcc3352efc91b3e1b950c` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/VerifiedFloorBaseline.java` | `47677a60ff8f0aa8a58678dfd3da99ac2a05ed2e179cbd76b7290152da99dacd` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/CasperServiceFinalizedAnchorEraTest.java` | `19aa631542836e79116ba10a82d479828a94d08eba8d98fd16b884674d806dab` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPrunerProductionEraTest.java` | `7e5a3fb550a857f56671468ebdfec6dcce6e0c3c7049c38a25c9212f5955d0b2` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorTest.java` | `c1ff8aab4e5d5ab7307ec4ee283d982bdbb47169f5eefef093c883952e3910b0` |

## Follow-up review H1 verification (commit `bde091125`)

A third post-G1-G2 review found that both production `HistoryWindowPruner`
callers still resolved the finalized checkpoint through the no-era
`CasperService.getLastFinalizedCheckpoint(BlockStoreInterface)`, so the
era-aware pruner fix did not reach an era-N pruned/snapshot-imported store.
Resolved in commit `bde091125` (`fix(snapshot): resolve pruner finalized
checkpoint with configured era`). Scope remains validation/refusal-only and
chain-agnostic; no consensus rule, genesis rule, production script, image,
chain reset, deployment or new consensus activation epoch was added. Review
record and plan disposition: `plan/consensus-review-2026-12-31.md`, plan
§16.26.

### Finding fixed

- **H1:** Added era-aware `CasperService.getLastFinalizedCheckpoint` overloads
  (`(store, expectedEraId)` and `(store, params, slotsPerEpoch, expectedEraId)`)
  that delegate to the era-aware `finalizedAnchorOnAncestry`.
  `BlockPruneService.prune` and `BlockStoreService.cleanUpDo` now pass the
  configured snapshot era (default 0), and `BlockStoreService.cleanUpDo` defers
  on `TransientCheckException` instead of aborting. A finalized anchor resolved
  from a verified floor's authenticated `lookback:finality` boundary lies
  strictly below the floor checkpoint, so `AncestryCheckpointIndex` gained
  `loadCurrentFloorBaseline` (verifies the current floor at its own checkpoint
  through `VerifiedFloorBaseline`) and `HistoryWindowPruner` accepts a
  below-floor finalized anchor as brfact coverage only when its hash and
  chainlength exactly match that verified finality boundary. `BlockStoreService`
  retains its previous era-0/absent-settings deferral on era-N floors.

### Tests added / updated

- Replaced the mocked-`CasperService` production test with a real
  `CasperService` over an era-7 `VerifiedFloorFixture` store with no pre-floor
  bodies (`HistoryWindowPrunerProductionEraTest`, 5 tests):
  `blockPruneServiceRealCasperEraNDeletesPreWindowBifact`,
  `blockStoreServiceRealCasperEraNDeletesPreWindowBifact`,
  `blockPruneServiceEraZeroAndAbsentSettingsDeferOnEraNFloor`,
  `blockStoreServiceEraZeroAndAbsentSettingsDeferOnEraNFloor`,
  `eraZeroFloorKeepsDefaultBehaviorForBothCallers`.
- Updated `CleanUpFinalityBoundTest` (4 tests) to stub the era-aware
  `getLastFinalizedCheckpoint` overload used by `BlockStoreService.cleanUpDo`;
  the first full verify run exposed the stale one-argument Mockito stub.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='CleanUpFinalityBoundTest,HistoryWindowPrunerProductionEraTest,CasperServiceFinalizedAnchorEraTest,HistoryWindowPruneUnitTest,SnapshotFloorVerifierTest,LookbackCodecTest,SnapshotImportCoordinatorTest,VerifiedFloorBaselineTest,SnapshotFloorAssemblerTest,SnapshotServingSourceRebuilderTest,SnapshotRuntimeCoordinatorTest,SnapshotRuntimeBootstrapTest,SnapshotCommitmentServiceTest,SnapshotRootCacheTest,LocalFloorServiceTest,LocalFloorAdvanceHookTest,AncestryCheckpointIndexFloorTest,SnapshotComputationTest,LookbackStateBuilderTest,AncestryFoldTest,FloorTerminatorReadTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `bde091125` tree | 0 | `BUILD SUCCESS`: 230 tests, 0 failures, 0 errors, 0 skipped (core 31, servercore 199) |
| `mvn -q -DskipTests package` | `bde091125` tree | 0 | package succeeded |
| `mvn -B verify` | `bde091125` tree | 0 | `BUILD SUCCESS` (35:54): core 681 (8 skipped); servercore 1892 unit + 16 IT; bridge 294; layer0-server 292 unit (9 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `bde091125` tree | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `bde091125` tree | 0 | no whitespace errors |

Logs: `targeted-final.log`, `package-final.log` and `verify2.log` under the
local scratch path.

### Artifact SHA-256 hashes (commit `bde091125`)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `3eca7d05b5003eb6defdd14dc0168ffe6e37060b78209797f32cc97308aa49a4` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `4f9f33586b39434ec0188c448e688d16998c5f2bd56117d84ee951370fe69923` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/HistoryWindowPruner.java` | `572f2e3089b012b6870104f9976f043705d537241c6f7f393a33f95888a3b1b5` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/schedule/BlockPruneService.java` | `e675edb1986365825da2bd45935403a17db785f5f9c1640185aacb387104b9b2` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/BlockStoreService.java` | `f6b674caaae360688c1044ef4ff6e140df5c7e70c74ecc357d82000c06b65f20` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPrunerProductionEraTest.java` | `64b9fb98460ed117674fdf173a410e50eff6a7a0a2b33bf8b2dfe7497552c3aa` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/CleanUpFinalityBoundTest.java` | `2ae772ff089e29ab4695345cd82934791fe46ceb8225319fe47a5a47472fee4e` |

## Deliberate deferrals / gaps

- Earlier R1-R5, S1-S5 and T1-T6 tracked deferrals remain as recorded in plan
  §16.20-§16.22 and earlier verification records; this pass did not change
  their design or claim them fixed.
- No consensus-rule, genesis-rule, L0 deployment or production-script change
  was made. No fresh-genesis re-cut, production drill, image push, multi-node
  snapshot exchange or running-chain mutation was performed.
- Compatibility note: node-local floors written before this pass lack
  `snapfloor/floorevidence` and now fail closed at baseline load. Applying this
  build to an existing chain requires explicit operator confirmation and was
  not performed here.
- PostgreSQL-backed tests were exercised by `mvn -B verify`; any environment
  limitation or full-run failure is recorded in the command result above.
