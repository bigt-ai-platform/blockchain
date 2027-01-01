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

## Follow-up review C1-C8 verification (initial working tree, superseded by K1-K6)

Branch `consensus-reset`, baseline through `bde091125` plus the existing
uncommitted I1/I2 and C2-C8 working-tree changes. No commit was created by this
initial pass; the follow-up review K1-K6 below corrected it and committed the
tree as `6deeb536f`. **The preliminary imported stake-history seeding
(`ImportedStakeHistory`, `Fold.seeded`, import-completion seeding and
seeded-checkpoint acceptance) described in the initial bullets below was
removed in `6deeb536f` because C1/I3 was never approved.** The current
commit-bound hashes are in the K1-K6 section below; the hashes in this section
describe the superseded uncommitted tree. Review record:
`plan/consensus-review-2026-12-31.md`; plan disposition: plan §16.27.

C1 (I3) is **not implemented** because both candidate designs change block
acceptance and need explicit user approval. C2-C8 are validation/fail-closed
fixes in `bigt-ai-servercore`; no consensus-rule change, genesis change,
production reset, upgrade, deployment, image push or chain re-cut was performed.

### Findings fixed

- **C2:** `AncestryFold.fromFloor` records the floor window start as
  `historyStart`; `AncestryCheckpointIndex.ensureSnapshot` does not persist a
  fold with `historyStart > 0`. (The initial pass also added a `seeded` flag;
  it was removed by K1.)
- **C3:** live `checkpointFold` ignores a shortened `historyStart > 0`
  checkpoint and continues to cumulative history/genesis or defers at the
  floor; snapshot-root reads keep the verified floor window.
- **C4:** `completeHistoryBelow` requires a cumulative lower checkpoint,
  distinguishes pruned (`PrunedAncestryException`) from missing/unreadable
  (`TransientCheckException`) lower history and never falls back to the floor
  window; `floorAtOrBelow` uses era-aware `loadCurrentFloorBaseline` instead of
  raw `SnapfloorState.loadFloor()`.
- **C5:** `BranchIssuance` no longer trusts the node-local issuing index on
  imported history; imported issuers resolve from authenticated `tokens`
  membership of the verified current floor and defer on missing/mismatched
  membership. Follow-up K2 closed the present-block-row and missing-index
  cases.
- **C6:** `AncestryFold.walk` era overloads resolve the configured era through
  `AncestryCheckpointIndex.resolveExpectedEraId`; `BlockStoreInterface` and
  `DatabaseFullBlockStoreBase` carry `snapshotExpectedEraId()`;
  `StoreService` copies the configured `SnapshotRuntimeSettings` era onto every
  created store, covering `StakeService.branchFoldFor`, `SlotService`,
  `CasperService`, `DatabaseFullBlockStore` and `ensureSnapshot`.
- **C7:** `BlockService.isPreFloorKafkaRecord` only suppresses a non-fallback,
  partition-bound, valid positive-floor marker record whose block position is
  strictly below the floor. A floor-height beacon/container, floor+1 record,
  unbound partition and unknown chainlength are processed.
- **C8:** `completeHistoryBelow` uses the same confirmed-genesis criterion as
  `walkFacts` (`getRewardChainLength == 0` and
  `CanonicalConfirmation.isConfirmed(cursor, store, 0L)`).

### Fixture updates exposed by the broad run

The first broad non-DB servercore run surfaced five errors in
`LocalFloorServiceTest`, `KafkaFloorOffsetMarkerTest` and
`KafkaFloorOffsetTrackerTest`: their minimal fixture stores returned no
`NetworkParameters`, while that initial pass's (now removed) import-completion
seeding required `slotsPerEpoch`. The three fixtures now supply `TestParams`
with the fixture `SLOTS`; the current tree no longer seeds on import (K1).
No production behavior was relaxed for missing parameters.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -q -pl bigt-ai-servercore -am -Dtest='LocalFloorServiceTest,KafkaFloorOffsetMarkerTest,KafkaFloorOffsetTrackerTest,AncestryFoldFloorHistoryTest,BranchIssuanceFloorMembershipTest,BlockServiceKafkaMarkerTest,FloorTerminatorReadTest,AncestryCheckpointIndexFloorTest' -Dsurefire.failIfNoSpecifiedTests=false test` | working tree (initial pass) | 0 | 64 tests per its own per-class counts (the recorded "78" was inconsistent); corrected per-class counts for the current tree are in the K1-K6 table below) |
| `mvn -B -q -pl bigt-ai-servercore -am -Dtest='SnapshotLiveReadinessTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest,SnapshotSyncServiceTest,SnapshotImportCoordinatorTest,VerifiedFloorBaselineTest,SnapshotSyncDbTest,HistoryWindowPruneUnitTest' -Dsurefire.failIfNoSpecifiedTests=false test` | working tree | 0 | `BUILD SUCCESS`: 112 tests, 0 failures, 0 errors (7 + 15 + 13 + 21 + 35 + 10 + 3 + 8) |
| `mvn -B -q -DskipTests package` | working tree | 0 | all-module package succeeded |
| `helper/check-layer-deps.sh` | working tree | 0 | `layer-dependency guard: OK` |
| `git diff --check` | working tree | 0 | no whitespace errors |

The broad runtime verification `mvn -B verify` was not run in the initial pass
(it requires the PostgreSQL environment and is a long full-reactor run). It was
completed for the follow-up K1-K6 pass below.

### Artifact SHA-256 hashes (superseded initial uncommitted tree)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryFold.java` | `a70a1bcffc0401e5bc50bf692c5e570f984d139d37658f89a663be3359665b55` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `2df146c32c248f958fcb9402322028f1bd662e4012f7492a597dd5b58655234b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/BranchIssuance.java` | `3c3312584faee1db22aef41cd84d36fdbdd15587eef56c9c82a03690a51f3d0c` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/BlockService.java` | `fb98da87a1319844159daf36a219dc32b596c14a9612c9e7a4045aed62390ae0` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/StoreService.java` | `29253989985c2b5714854ddf646691c7b134e58c22c4b74bf59343bed6680cf3` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ImportedStakeHistory.java` | `755d064a0d5911d494c6aa9803a06f2a8be7987bf23143622297fb314c02187d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/BlockStoreInterface.java` | `5d633ff33b6785a03611216e0d88d89e7af5022af7dd5cfb3c774fd21df73c09` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/DatabaseFullBlockStoreBase.java` | `a4df6bafc6255adb3c37d18063f642d0c7be02f7f1086efcf69f2ba3fa3ee7dd` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryFoldFloorHistoryTest.java` | `4424a86c882627d1ca16dd6fed104751f55fa16bddd052cc757e673ad8b88f91` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryCheckpointIndexFloorTest.java` | `2ab9165f85bc688fd05b15dd5890c25abd74d9bef9ab24bdc31e15285aca07e7` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BlockServiceKafkaMarkerTest.java` | `cb8731ac58d6a9e65a2bba1df11f9b767a661aa0232c0690ce3df41e411a91b7` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BranchIssuanceFloorMembershipTest.java` | `90698c54a04549adf148dd51797863a75ccede2e151481a6d1f469bc3e516d20` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/FloorTerminatorReadTest.java` | `ad81d3ef911da194fdebb513d66c13457f7d3eff62c40bcb3cd30ce05259d48d` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorFixture.java` | `fc659f0eba4a8acafb987adc5c3491d73fa947459363d517b7beb99ee16af814` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/LocalFloorServiceTest.java` | `72ff36d2f8c2489cb4bdd3801699e98f9a42c21f77127186340c6e9a9457c454` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/KafkaFloorOffsetMarkerTest.java` | `1eb51e827386c106e419b9acd596fdcaf44c5e79d4fdb9ed0fe01fee934710fe` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/KafkaFloorOffsetTrackerTest.java` | `178c7eb76a000af5927fcfd10201f77552aef10130f5d024a9d134ec4f9be537` |

Logs: `c_nondb_tests.log` (first broad run with 5 fixture errors) and
`c_nondb_tests2.log` (rerun after the fixture fix, 275 test-class summaries,
0 failures, stopped at `PrewarmElectionBypassIT`) and `c_nondb_tests3.log`
(`!*IT` rerun, 482 test-class summaries, 0 failures, stopped at
`FullAttackSuite`) under the local scratch path.

### Open item

C1 (I3) remains the only open finding. Imported validators are unsupported
until the user approves either authenticated-membership seeding or the validator
exclusion window; both are block-acceptance-affecting and require a
fresh-genesis note. Separately, nodes that already ran with local floor advance
before this pass and hold shortened `ancckpt/fold_*` rows (including rows from
the removed preliminary seeded fold) must be rebuilt from full history before
validating.

## Follow-up review of the C1-C8 fixes: K1-K6 verification (commit `6deeb536f`)

A read-only review of the C1-C8 implementation found six follow-up issues
(K1-K6), dispositioned in plan §16.28 and fixed in commit `6deeb536f`
(`fix(consensus): tighten floor-history live reads and issuance membership`).
Review record: `plan/consensus-review-2026-12-31.md`. Scope remains
validation/fail-closed and chain-agnostic; no L0 deployment/consensus rule,
genesis rule, production script, image, chain reset or new activation epoch was
changed or pushed. **C1 (I3) remains open and needs explicit user design
approval.**

### Findings fixed

- **K1 (C1/I3 unapproved seeding):** Removed `ImportedStakeHistory`, the
  `SnapfloorCoreJournal.writeCompletion` seeding call, `Fold.seeded` and all
  seeded-checkpoint acceptance. Import completion writes only the verified
  floor terminator; a snapshot-imported floor now defers on live consensus
  reads (`AncestryFold.checkpointFold`), while snapshot-root
  `walkFromVerifiedFloor` keeps the authenticated floor window. Tests:
  `LocalFloorServiceTest.snapshotImportCompletionDoesNotSeedAStakeHistoryFold`
  (drives `SnapfloorCoreJournal.writeCompletion` and asserts no `fold_<C>`),
  `AncestryFoldFloorHistoryTest.snapshotImportedFloorDoesNotUseOrPersistAWindowedFold`
  (legacy `W|start|1` fold ignored and never persisted),
  `AncestryFoldFloorHistoryTest.snapshotImportDoesNotSeedPreWindowHistory`,
  `SnapshotSyncDbTest` (live fold defers after real PostgreSQL import;
  snapshot-root window still terminates at the floor).
- **K2 (C5 partial):** `BranchIssuance` now decides below-window only from the
  fold window (`historyStart > 0`) and authenticated floor `tokens` membership,
  never from local block absence. Every non-confirmed local issuer resolves
  through membership even when its block row is present; a missing local index
  scans the authenticated floor `token` module image for the unique matching
  token row, allows proven absence, and defers on unreadable/missing/ambiguous
  membership or baseline mismatch. Tests:
  `BranchIssuanceFloorMembershipTest` (7 tests).
- **K3 (C3 shared predicate):** Added
  `AncestryCheckpointIndex.Fold.usableForLiveConsensus()` (`historyStart == 0`)
  and applied it to live `AncestryFold.checkpointFold`,
  `DatabaseFullBlockStore` active-set ancestry, `HistoryWindowPruner` brfact
  coverage and `CasperService` finality scans. `ensureSnapshot` returns
  whether a cumulative snapshot is stored; `recordConfirmedBeacon` no longer
  writes a dangling pointer or propagates an unusable parent checkpoint. Tests:
  `HistoryWindowPruneUnitTest.shortenedFoldDoesNotAuthorizeBrfactCleanup`,
  `FoldLedgerEquivalenceTwoStoreDbTest.shortenedFoldDoesNotChangeActiveSetMembership`.
- **K4 (ImportedStakeHistory row trust):** Removed with K1; no imported
  pre-window lifecycle is trusted or derived. Imported issuance uses only the
  authenticated floor `tokens` image (K2).
- **K5 (C6 tests):** `StoreServiceFactoryTest` verifies the configured
  `SnapshotRuntimeSettings` era is copied onto created stores and absent
  settings leave it null; `DatabaseFullBlockStoreFloorEraDbTest` (real
  PostgreSQL) accepts an era-7 verified floor with no pre-floor bodies on
  `getActiveStakeDepositsOnAncestryForValidation`, fails closed on an era
  mismatch, and keeps era-0/no-era behavior unchanged.
- **K6 (evidence):** Committed the code/test tree as `6deeb536f`; full-reactor
  `mvn -B verify` with PostgreSQL, all-module package, layer guard and
  `git diff --check` are recorded below with commit-bound hashes and corrected
  per-class test counts.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -q -DskipTests package` | `6deeb536f` | 0 | package succeeded |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='AncestryFoldFloorHistoryTest,BranchIssuanceFloorMembershipTest,AncestryCheckpointIndexFloorTest,StoreServiceFactoryTest,HistoryWindowPruneUnitTest,LocalFloorServiceTest,BlockServiceKafkaMarkerTest,FloorTerminatorReadTest,KafkaFloorOffsetMarkerTest,KafkaFloorOffsetTrackerTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `6deeb536f` | 0 | `BUILD SUCCESS`: 81 tests, 0 failures, 0 errors, 0 skipped (AncestryFoldFloorHistory 10, BranchIssuanceFloorMembership 7, AncestryCheckpointIndexFloor 15, StoreServiceFactory 3, HistoryWindowPruneUnit 9, LocalFloorService 16, BlockServiceKafkaMarker 3, FloorTerminatorRead 5, KafkaFloorOffsetMarker 11, KafkaFloorOffsetTracker 2) |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='FoldLedgerEquivalenceTwoStoreDbTest,DatabaseFullBlockStoreFloorEraDbTest,SnapshotSyncDbTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `6deeb536f` | 0 | `BUILD SUCCESS`: 10 tests, 0 failures, 0 errors, 0 skipped (FoldLedgerEquivalenceTwoStoreDbTest 4, DatabaseFullBlockStoreFloorEraDbTest 3, SnapshotSyncDbTest 3) |
| `mvn -B verify` | `6deeb536f` | 0 | `BUILD SUCCESS` (36:37): core 681 (8 skipped); servercore 1918 unit + 16 IT; bridge 294; layer0-server 292 unit (10 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `6deeb536f` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `6deeb536f` + docs | 0 | no whitespace errors |

Logs: `verify_6deeb536f.log` (full reactor), `c_targeted.log` /
`c_targeted2.log` (pre-commit targeted runs, fixed after fixture adjustments),
`snapshot_sync_db.log` and `k_targeted.log` / `k_db_targeted.log` under the
local scratch path.

### Artifact SHA-256 hashes (commit `6deeb536f`)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `57d6950f523003c2f33f4ef892282f78de8e8347bc7c6c315044a6be1aa57603` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryFold.java` | `fc40e5855e9749a59d3bb106de9f5a8c5483d307744e3d3c1b512b02ab4bc9db` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/BlockService.java` | `fb98da87a1319844159daf36a219dc32b596c14a9612c9e7a4045aed62390ae0` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/BranchIssuance.java` | `3f001fe5aefd7748f8029f6a1bf415f2cda980b439af7785e6a40ca7b80097eb` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/CasperService.java` | `78462dd9a76ef2d1189404a4971f869f20fcd115ecf53904f5889af6e9d95d06` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/HistoryWindowPruner.java` | `424d6dd1ed220c0eaa44504a9aeb7ef494412b365391876f10506feb343cff84` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/StakeService.java` | `fdcd30aa550e711985497e6b567da8c5dcce13aa60ee2a96ebd8bd5ccf8f34bc` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/StoreService.java` | `29253989985c2b5714854ddf646691c7b134e58c22c4b74bf59343bed6680cf3` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/base/SettlementReferences.java` | `3c4a85d64d972023d2eb40ad89d02b64cd9f6b707e52317be3912eacd8c1942e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/BlockStoreInterface.java` | `5d633ff33b6785a03611216e0d88d89e7af5022af7dd5cfb3c774fd21df73c09` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/DatabaseFullBlockStore.java` | `67ba5595f39ae35b0a06ec9e2a55bbbfaf6d16776aee46f5199fd4e3ad616298` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/DatabaseFullBlockStoreBase.java` | `a4df6bafc6255adb3c37d18063f642d0c7be02f7f1086efcf69f2ba3fa3ee7dd` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotCanonicalPosRules.java` | `a8f4900eb0ff5d11dc989afe9e9a9851b11d2708d0cffef4f19bb4432ad60e13` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotComputation.java` | `b2ac73206a3974e459d1a9eeb40b0df0535e5cb3a388711287170d153a933845` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFeeAccounting.java` | `3cc8436120014368c924d65913a285c01d19b51d625bc145620af8e0a9a445ce` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `414bb0a105c5c79ee12d88cd27c4c9c2bd6d42722639fdefe0082af12503e110` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryCheckpointIndexFloorTest.java` | `2ab9165f85bc688fd05b15dd5890c25abd74d9bef9ab24bdc31e15285aca07e7` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryFoldFloorHistoryTest.java` | `98f48faf3e5cf0dcef08c989917ebda1e171d520b77126e063d593d2a33ff18a` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BlockServiceKafkaMarkerTest.java` | `cb8731ac58d6a9e65a2bba1df11f9b767a661aa0232c0690ce3df41e411a91b7` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BranchIssuanceFloorMembershipTest.java` | `9126fb5be359def3635500bd5fe4a5a1d786043b33431c1149d615dc059a3996` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/FloorTerminatorReadTest.java` | `ad81d3ef911da194fdebb513d66c13457f7d3eff62c40bcb3cd30ce05259d48d` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPruneUnitTest.java` | `00afd588cd839355c9bb1305777ee7a8f96d4f39d6cb9c1a153d46e82a16cda6` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotSyncDbTest.java` | `e62d108515776bc4a818e3afe056448965fd86fb5bf5792d18ddbed3f09ac371` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/StoreServiceFactoryTest.java` | `a525831f76d317d0138a685f181727f16f715044fbfc083be1ac22ddf8590871` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/DatabaseFullBlockStoreFloorEraDbTest.java` | `db5938ce42730fcf606b63d7b0246a0fb2c6d9700a103d67f2f43142a5e5c629` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/FoldLedgerEquivalenceTwoStoreDbTest.java` | `debf48cb5e36f86f0dd79fba9172a23dc39b727749af6674a4dcb0c5c1a4b33c` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/KafkaFloorOffsetMarkerTest.java` | `1eb51e827386c106e419b9acd596fdcaf44c5e79d4fdb9ed0fe01fee934710fe` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/KafkaFloorOffsetTrackerTest.java` | `178c7eb76a000af5927fcfd10201f77552aef10130f5d024a9d134ec4f9be537` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/LocalFloorServiceTest.java` | `07b188cc57a42790c3d1656c60fb9496a1ec2ebe49fa12f0703e307d38c314a4` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorFixture.java` | `fc659f0eba4a8acafb987adc5c3491d73fa947459363d517b7beb99ee16af814` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapfloorCoreJournal.java` | `26702db464d8b17d72c980d19ff4951eb5b6f3b38a5050306c0e81b151f42acd` |

Hashes were computed with `git show 6deeb536f:<file> | sha256sum`.

### Remaining open item

C1 (I3) remains open and is the only block-acceptance-affecting item: imported
validators are unsupported until the user approves authenticated-membership
seeding or the validator exclusion window (both need a fresh-genesis note).
Nodes holding any pre-fix shortened or seeded `ancckpt/fold_*` row must be
rebuilt from full history before validating.

## Consensus-reset review CR-1 to CR-4 verification (commit `701bef813`)

Baseline commit: `5663f48ec` (`docs(verification): record K1-K6 consensus-reset
review evidence`) on branch `consensus-reset`.
Implementation commit: `701bef813` (`fix(consensus): require fold completeness
proof and verify imported token rows`).
Follow-up fixture commit: `c4ccbc706` (`test(bridge): update fold fixtures to
proven V2 format`).
Review record: `plan/consensus-review-2026-12-31.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md` §16.29.

Scope: validation/fail-closed, chain-agnostic fixes for CR-2 and CR-3. No L0
deployment/consensus rule, genesis rule, activation epoch, production script,
image, chain reset or unrelated working-tree change was made. CR-1 and CR-4 are
block-acceptance-affecting and were not implemented pending explicit user
selection of design Option A (authenticated pre-window seeding) or Option B
(imported-floor validator exclusion gate with observable refusal).

### Findings fixed

#### CR-2. Legacy/unproven `fold_*` rows are never live checkpoints

- `AncestryCheckpointIndex.Fold` gained an explicit `completeHistory` proof.
  `saveFold` writes format `V|2` and the `G|1` completeness line only for a fold
  proven complete from genesis (or a proven cumulative checkpoint);
  `load` parses `V|1` rows as unproven and ignores `G|` outside `V|2`.
  `usableForLiveConsensus()` requires `completeHistory && historyStart == 0`.
- `AncestryFold` tracks the proof through the live block/fact walks
  (`fromFloor` never sets it; `fromCheckpoint` inherits it);
  `ensureSnapshot` refuses any fold lacking the proof. Snapshot-root checkpoint
  reads also use the shared eligibility predicate.
- `AncestryFold.checkpointFold`, `DatabaseFullBlockStore` active-set ancestry,
  `HistoryWindowPruner` brfact coverage and
  `CasperService.finalityOnAncestry` all consume the same predicate.
- Compatibility: every pre-fix `V|1` `ancckpt/fold_*` row is ignored by live
  consensus; operators holding one must rebuild from full history.

#### CR-3. Explicit floor membership and canonical token-row hash proof

- `BranchIssuance.authenticatedFloorMember` returns an explicit
  `MEMBER`/`NOT_MEMBER` result. Only proven key absence is `NOT_MEMBER`;
  unreadable baseline/module/row, local index/row disagreement, identity
  mismatch and value-hash mismatch propagate as `TransientCheckException`.
- Local canonical `tokens` rows are read through the `SnapshotStateRowSource`
  capability (the PostgreSQL production path uses the store connection) and are
  accepted only when their A.1 leaf value hash equals the authenticated floor
  membership image value. The issuance identity is decoded from that proven
  row. `floorTokenIssuer` applies the same proof to every candidate member.
- The indexed candidate loop continues past a genuine non-member sibling into
  the authenticated floor scan without swallowing other errors.

### Tests added / updated

- `AncestryFoldFloorHistoryTest` (14 tests): added
  `legacyWindowedFoldWithoutCompletenessProofIsIgnoredByLiveWalk`,
  `completeCumulativeFoldCarriesCompletenessProof`,
  `ensureSnapshotDoesNotWriteCompletenessProofForWindowedFold` and
  `legacyWindowedFoldWithoutCompletenessProofIsIgnoredByFinalityScan`.
- `HistoryWindowPruneUnitTest` (10 tests): added
  `legacyWindowedFoldWithoutCompletenessProofDoesNotAuthorizeBrfactCleanup`.
- `FoldLedgerEquivalenceTwoStoreDbTest` (4 tests): extended
  `shortenedFoldDoesNotChangeActiveSetMembership` with a legacy `V|1` no-marker
  fold check.
- `BranchIssuanceFloorMembershipTest` (11 tests): added
  `missingLocalIndexWithMismatchedFloorMemberDefers`,
  `missingLocalIndexWithUnreadableFloorMemberDefers`,
  `floorImageValueHashMismatchDefers` and
  `siblingNotMemberFallsThroughToAuthenticatedFloorScan`; existing membership
  tests now use canonical token row fixtures.
- `VerifiedFloorFixture` exposes a canonical `tokens` manifest row source for
  the existing mock-backed tests.
- Cumulative fold test fixtures across affected tests were updated to the
  proven `V|2` + `G|1` shape; shortened/windowed `V|1` fixtures were kept as
  legacy negative cases.
- The bridge `AnchorLightClientRebuildTest` / `AnchorL0StateFailoverTest` fold
  fixtures were updated to the proven `V|2` + `G|1` shape in follow-up commit
  `c4ccbc706` after the first full verify exposed the last legacy fixtures.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -q -DskipTests package` | `701bef813` | 0 | package succeeded |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='AncestryFoldFloorHistoryTest,BranchIssuanceFloorMembershipTest,HistoryWindowPruneUnitTest,AncestryCheckpointIndexFloorTest,ForkChoiceFinalityStillSafeTest,ReorgFinalityChainDerivedTest,BridgeBootstrapSupportTest,BridgeSidecarSlashAnchorParityTest,ForkChoiceTest,GhostForkChoiceTest,FloorTerminatorReadTest,AncestryFoldTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `701bef813` | 0 | `BUILD SUCCESS`: 79 tests, 0 failures, 0 errors, 0 skipped (AncestryCheckpointIndexFloor 15, AncestryFoldFloorHistory 14, BranchIssuanceFloorMembership 11, AncestryFold 11, HistoryWindowPruneUnit 10, BridgeBootstrapSupport 7, FloorTerminatorRead 5, ForkChoiceFinalityStillSafe 4, BridgeSidecarSlashAnchorParity 1, ReorgFinalityChainDerived 1) |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='FoldLedgerEquivalenceTwoStoreDbTest,DatabaseFullBlockStoreFloorEraDbTest,HistoryWindowPruneDbTest,SnapshotSyncDbTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `701bef813` | 0 | `BUILD SUCCESS`: 15 tests, 0 failures, 0 errors, 0 skipped (HistoryWindowPruneDb 5, FoldLedgerEquivalenceTwoStoreDb 4, SnapshotSyncDb 3, DatabaseFullBlockStoreFloorEraDb 3) |
| `mvn -B -pl bigt-ai-bridge -am -Dtest='AnchorLightClientRebuildTest,AnchorL0StateFailoverTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `c4ccbc706` | 0 | `BUILD SUCCESS`: 11 tests, 0 failures, 0 errors, 0 skipped (AnchorLightClientRebuild 4, AnchorL0StateFailover 7) |
| `mvn -B verify` | `c4ccbc706` | 0 | `BUILD SUCCESS` (46:07): core 681 (8 skipped); servercore 1927 unit + 16 IT; bridge 294; layer0-server 292 unit (10 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | `701bef813` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `701bef813` + docs | 0 | no whitespace errors |

Logs: `verify_701bef813.log` (first full run failed only on bridge legacy fold
fixtures) and `verify_c4ccbc706.log` (successful full run) under the local
scratch path.

### Artifact SHA-256 hashes (commit `701bef813`)

Hashes were computed with `git show 701bef813:<file> | sha256sum`.

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryCheckpointIndex.java` | `26d219fecc9c847a2fe16c012888bddff1542f317ff24a50f22040ef9ef94055` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/AncestryFold.java` | `43423f4988a5d17ffe5eeb159e837e0ed4c4621d2080ce531354cc4f0d0f1da4` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/BranchIssuance.java` | `06bb4af134342273fd6d5b658fefe1a2278d8dc8d1fe232ef0baebb0730ce903` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/AncestryFoldFloorHistoryTest.java` | `6555bf652b11d14b08d5699e4fb71b44f98d4558d9c8107a8d49ed4ece18c79c` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BranchIssuanceFloorMembershipTest.java` | `4044f2743cfac32befa8eb06352411e90c9a8e6ffb854642ac4081258a9adbe0` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BridgeBootstrapSupportTest.java` | `10a4e2c93481571d6e1b09084927f6fc8befbb363bd499456c144c37a2ceae50` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/BridgeSidecarSlashAnchorParityTest.java` | `11d5a52cc4057325f0bbacdee777980521306817567c6df9be928c7f7d1f8f90` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/ForkChoiceFinalityStillSafeTest.java` | `934001b9c23f930ebec671808e0a4500c0c1dca5b3f6f9f081351d04c2859bed` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/GhostForkChoiceTestSupport.java` | `9466cd15da62f37237cd04f7b45221e78fe5635c23ace86ebbf608b516ed7909` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPruneDbTest.java` | `19a02e70439f398dac4a64346e92f49e4b364ef038aa4e8fa5a492a11013bffd` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/HistoryWindowPruneUnitTest.java` | `e39a9851c5be1d9fd5646ae20b47d2088a7cf98db16656e7114cd7bd44587ab5` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotCommitmentDbTest.java` | `d312ab23bc26cd56d6516249e40844a8aadc3d5994a3ba08c27ca4b54ac668c8` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotSyncDbTest.java` | `b3485c2f4396a45f54ae677a4cf8e3dabcf8f72aec10719a4c03959337fad838` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/base/ReorgFinalityChainDerivedTest.java` | `fce0da544ca2761ce90bfb24dfe7f72f72b59c2a8bdfd8c1a503ed05983c2a20` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/DatabaseFullBlockStoreFloorEraDbTest.java` | `58385d62e0b7bdc5ace0004d33ab3ed0b5a005ae2bb78071690bb3e54d7e676b` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/FoldLedgerEquivalenceTwoStoreDbTest.java` | `888b94831a477a7d2007c842528b509722bb27b06dad23fda246a8be4e33e49b` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorFixture.java` | `917e46c2fbbf2d454afcffc58ba48f5c01e7dec226c05e73ad58c5403ec32e55` |
| `layer0-server/src/test/java/net/bigtai/server/test/FinalitySurvivesRestartIT.java` | `a6106a870216a23f2d3495ef8a0c04e2b77a8a3164c1805a8e3f8b02eb23f77a` |
| `layer0-server/src/test/java/net/bigtai/server/test/ReorgFinalityGuardIT.java` | `cbed0f75698d3e6d87ae130966e4fb4c3c5b92b94116b3133cb183f321c55349` |

### Follow-up bridge fixture SHA-256 hashes (commit `c4ccbc706`)

| File | SHA-256 |
|---|---|
| `bigt-ai-bridge/src/test/java/net/bigtai/bridge/AnchorL0StateFailoverTest.java` | `7629142706e23a48c58db54f5e7a7be4582a7adf4ce90cd2ea1e3ba6d3010740` |
| `bigt-ai-bridge/src/test/java/net/bigtai/bridge/AnchorLightClientRebuildTest.java` | `c2bb0f81ec78d8cb3a5a1dd47e84de630cb926443a4492d6399922c0d5bc6efa` |

### Remaining open item

At the time of the CR-1 to CR-4 pass, CR-1 (I3) and CR-4 remained open: a
snapshot-imported floor had no live stake history below its `W_confirmed`
window and no observable imported-floor validator exclusion gate existed. Both
candidate designs change block acceptance/validator eligibility and needed
explicit user selection before implementation. The operator selected Option B
on 2026-12-31; the implemented gate and its verification are recorded in
"CR-1/CR-4 Option B verification" at the end of this file and plan §16.31.

### Independent re-verification at `683f0a4f4` (docs-only pass, 2026-12-31)

Re-run in a working environment with Maven 3.9.9 / OpenJDK 25 and the local
PostgreSQL test container on port 55432, to confirm the recorded results are
reproducible from the committed tree. No source file changed in this pass.

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -q -DskipTests package` | `683f0a4f4` | 0 | package succeeded |
| `DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B -pl bigt-ai-servercore -am -Dtest='AncestryFoldFloorHistoryTest,BranchIssuanceFloorMembershipTest,HistoryWindowPrunerProductionEraTest,FoldLedgerEquivalenceTwoStoreDbTest,DatabaseFullBlockStoreFloorEraDbTest,HistoryWindowPruneUnitTest,HistoryWindowPruneDbTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `683f0a4f4` | 0 | `BUILD SUCCESS`: 52 tests, 0 failures, 0 errors, 0 skipped (AncestryFoldFloorHistory 14, BranchIssuanceFloorMembership 11, HistoryWindowPruneUnit 10, HistoryWindowPrunerProductionEra 5, HistoryWindowPruneDb 5, FoldLedgerEquivalenceTwoStoreDb 4, DatabaseFullBlockStoreFloorEraDb 3) |
| `helper/check-layer-deps.sh` | `683f0a4f4` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `683f0a4f4` | 0 | no whitespace errors |

`grep '"V|1'` over main sources finds only the legacy-reject branch in
`AncestryCheckpointIndex.load`; `V|1` fixtures remain only in tests. The
CR-1/CR-4 decision brief is plan §16.30.

## CR-1/CR-4 Option B verification (2026-12-31)

Operator decision: Option B, the imported-floor validator exclusion gate with
an observable refusal (plan §16.30 brief, §16.31 implementation record).
Implementation commit: `b4ac673ca`
(`fix(consensus): gate imported-floor validator duty until one withdrawal
delay`). Baseline for this pass: `ec3a730c8`.

Scope: validator eligibility only. No block acceptance rule, consensus rule,
genesis rule, activation epoch, fold format, storage schema, production script,
image, chain reset or deployment was changed. A read-only diagnostic field
addition was made to the L0 `getValidatorKey` HTTP response.

### Files changed (commit `b4ac673ca`)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ImportedFloorValidatorGate.java` | `353abd4b40dafea3bd92a15f83ab8ecf9785d040b6389e738b3c7601ff973822` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ValidatorDutyService.java` | `ee044b226e037c7ac79c8c1a4d7e5006bd7e0fa58733967fc864fa1cd1e4e258` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/ImportedFloorValidatorGateTest.java` | `b4e0d06ad0edcc173f2be0a57590b267916c79d4bc1397f87b7c79aba5860ca2` |
| `layer0-server/src/main/java/net/bigtai/server/DispatcherController.java` | `7199b1ca4d93f6c7d5b7c378836902885420808011cb2795022e3b503dc517c2` |

Hashes computed with `git show b4ac673ca:<file> | sha256sum`.

### Behaviour changed

- `ValidatorDutyService.performDuty`: the gate runs before
  `SlotService.selectionValidators`, proposer election and every signature. A
  refusal consumes the slot (one evaluation/counter increment per slot) and
  returns without proposing or attesting.
- `ValidatorDutyService.isCurrentBlockBuilder`: the same predicate runs before
  slot/proposer election, so non-beacon batch building
  (`BlockBatchService.builderGateWithWarmup`) and beacon proposals are both
  refused.
- `ImportedFloorValidatorGate`: ALLOW for no snapshot-floor capability, no
  persisted floor, or `FLOOR_SOURCE_LOCAL`. A `FLOOR_SOURCE_SNAPSHOT` floor is
  verified through `AncestryCheckpointIndex.loadCurrentFloorBaseline`
  (`VerifiedFloorBaseline`) and then compared by chain epoch
  (`SlotService.currentChainEpoch`) against
  `floor.checkpointEpoch + StakeService.withdrawalDelayEpochs(slotsPerEpoch)`.
  Unreadable/unverified floor, unreadable chain epoch, non-positive
  slotsPerEpoch and an era mismatch all REFUSE. Read-only in every branch.
- Observable status: `refusalCount()`, `allowanceCount()`, `lastDecision()`,
  `lastRefusalReason()`, one WARN per refused state change and one INFO when
  the gate opens; `DispatcherController.getValidatorKey` now returns
  `validatorDutyAllowed`, `validatorDutyGateReason` and
  `validatorDutyGateRefusalCount`.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -q -DskipTests package` | `b4ac673ca` | 0 | package succeeded (all modules) |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ImportedFloorValidatorGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | `b4ac673ca` | 0 | `BUILD SUCCESS`: 14 tests, 0 failures, 0 errors, 0 skipped |
| `DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B -pl bigt-ai-servercore -am -Dtest='ImportedFloorValidatorGateTest,DutySlashingFailClosedTest,DutyStateRetryTest,ValidatorDutyGuardRegressionTest,PosConsensusHardeningTest,DutyRestoredDatabaseReplayDbTest,AncestryCheckpointIndexFloorTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `b4ac673ca` | 0 | `BUILD SUCCESS`: 93 tests, 0 failures, 0 errors, 0 skipped (ImportedFloorValidatorGate 14, PosConsensusHardening 49, AncestryCheckpointIndexFloor 15, DutyRestoredDatabaseReplayDb 7, ValidatorDutyGuardRegression 4, DutySlashingFailClosed 2, DutyStateRetry 2) |
| `helper/check-layer-deps.sh` | `b4ac673ca` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `b4ac673ca` + docs | 0 | no whitespace errors |
| `DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B verify` | `b4ac673ca` | 0 | `BUILD SUCCESS` (32:04): core 681 (8 skipped); servercore 1941 unit + 16 IT; bridge 294; layer0-server 292 unit (10 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |

The servercore unit total rose from 1927 to 1941 by exactly the 14 new
`ImportedFloorValidatorGateTest` tests.

### Test-environment notes

- The first clean-DB attempt failed `l1-order-server` Spring ITs at context
  start with `ConsensusHistoryPreflight` "stored block(s) are rejected by the
  current parser/size rule": the test databases `layer0`, `ordermatch` and
  `payment` on the port-55432 PostgreSQL container held blocks left by the
  earlier verification run. Dropping and recreating those three databases
  cleared it; no code change was made.
- One clean run failed `UnconfirmedParentConflictTwoNodeDbTest`
  (`precondition: found a same-chainlength sibling Q with higher hash`), a
  hash-order precondition unrelated to the gate; it passed when re-run in
  isolation (1 test, 0 failures) and in the final full verify.
- A server reload orphaned one verify process mid-`layer0-server`; the final
  run above was launched detached and completed with exit 0.

## CR-5 to CR-8 verification (2026-12-31)

Follow-up review of the Option B imported-floor validator gate (`b4ac673ca`)
found four critics, CR-5 to CR-8 (review record
`plan/consensus-review-2026-12-31.md`, plan §16.32). Implementation commit:
`9ab0d6396`
(`fix(consensus): require proven live fold and verified floor for imported-floor duty`).
Baseline for this pass: `b7503707d`.

Scope: validator eligibility and read-only diagnostics only. No block
acceptance rule, consensus rule, genesis rule, activation epoch, fold format,
storage schema, production script, image, chain reset or deployment was
changed. No production command was run, and unrelated working-tree changes
were untouched.

### Files changed (commit `9ab0d6396`)

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ImportedFloorValidatorGate.java` | `3e9fd6493d65991a27b88b194b393366ba7991e252728bb30bef1c98c20dd4eb` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/ImportedFloorValidatorGateTest.java` | `d0762486e8b5955aaeadca4509b3d2a3a3b4392f624510e4a960878442bb5206` |
| `layer0-server/src/main/java/net/bigtai/server/DispatcherController.java` | `beaf63d77c7cfeefe31c52063c2c3f7e6c7a27caf5c2eb856a8e19f334df9d31` |
| `layer0-server/src/test/java/net/bigtai/server/ValidatorKeyDiagnosticTest.java` | `75d07eea964865724a871ee0c36f999200abdc6b832ee5b24fe52065955d7e40` |

Hashes computed with `git show 9ab0d6396:<file> | sha256sum`.

### Behaviour changed

- CR-5: `ImportedFloorValidatorGate.evaluate` no longer allows a
  `FLOOR_SOURCE_SNAPSHOT` floor on epoch arithmetic alone. After the age check
  it resolves the confirmed reward tip and runs the same live
  `AncestryFold.walk(anchor, tipChainlength, store, params, era)` the duty path
  uses, requiring `isComplete() && completeHistory() && historyStart() == 0`.
  Any deferral, incomplete or windowed fold refuses with a
  `live-history-deferral` reason and a stable log key; the probe is read-only
  and memoised per (floor checkpoint, chain epoch, slotsPerEpoch, era). The
  WARN/INFO text no longer promises resumption at an epoch unless the proof
  holds. A horizon-bounded/seeded fold that actually resumes duty remains
  unapproved Option A.
- CR-6: any persisted floor is verified through
  `AncestryCheckpointIndex.loadCurrentFloorBaseline` before its `floorSource`
  is used. Missing baseline or verification failure refuses
  (`baseline-missing` / `baseline-unverified`); only the verified source
  decides; an unknown source refuses (`unknown-floor-source`). Verified
  `FLOOR_SOURCE_LOCAL`, no persisted floor and no-floor capability still allow.
- CR-7: `requiredLookbackEpochs(slotsPerEpoch)` returns
  `max(withdrawalDelayEpochs(slotsPerEpoch), StakeWeights.SEAT_LEASE_EPOCHS)`
  (256 epochs at 32 slots, 1024 at 8 slots, 256 at 64 slots) and is the single
  gate threshold.
- CR-8: `evaluate` is the enforcing entry (counters, `lastDecision()`,
  one-time state-change log); `peek` shares the private decision method with no
  side effects or logging. L0 `DispatcherController.getValidatorKey` now
  null-guards `networkParameters`, reports `not-applicable` and skips
  evaluation without a validator key, and calls `peek`. Response field names
  `validatorDutyAllowed`, `validatorDutyGateReason` and
  `validatorDutyGateRefusalCount` are unchanged.
- The optional per-slot memo inside `ValidatorDutyService.isCurrentBlockBuilder`
  was not added: its only caller (`BlockBatchService.builderGateWithWarmup`)
  already memoises per slot, and reading the slot first would break the
  "refuses before reading the slot" invariant. The gate's own live-fold probe
  memo keeps the enforcing path cheap.

### Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -q -DskipTests package` | `9ab0d6396` | 0 | package succeeded (all modules) |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ImportedFloorValidatorGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | `9ab0d6396` | 0 | `BUILD SUCCESS`: 23 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl layer0-server -am -Dtest=ValidatorKeyDiagnosticTest -Dsurefire.failIfNoSpecifiedTests=false test` | `9ab0d6396` | 0 | `BUILD SUCCESS`: 3 tests, 0 failures, 0 errors, 0 skipped |
| `DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B -pl bigt-ai-servercore -am -Dtest='ImportedFloorValidatorGateTest,DutySlashingFailClosedTest,DutyStateRetryTest,ValidatorDutyGuardRegressionTest,PosConsensusHardeningTest,DutyRestoredDatabaseReplayDbTest,AncestryCheckpointIndexFloorTest,AncestryFoldFloorHistoryTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `9ab0d6396` | 0 | `BUILD SUCCESS`: 144 tests, 0 failures, 0 errors, 0 skipped (ImportedFloorValidatorGate 23, PosConsensusHardening 49, AncestryCheckpointIndexFloor 15, SnapshotRuntimeBootstrap 15, AncestryFoldFloorHistory 14, SnapshotRuntimeCoordinator 13, DutyRestoredDatabaseReplayDb 7, ValidatorDutyGuardRegression 4, DutySlashingFailClosed 2, DutyStateRetry 2) |
| `helper/check-layer-deps.sh` | `9ab0d6396` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `9ab0d6396` + docs | 0 | no whitespace errors |
| `DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B verify` | `9ab0d6396` | 0 | `BUILD SUCCESS` (30:42): core 681 (8 skipped); servercore 1950 unit + 16 IT; bridge 294; layer0-server 295 unit (9 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |

The servercore unit total rises from 1941 to 1950 by exactly the 9 new
`ImportedFloorValidatorGateTest` tests (14 to 23); `ValidatorKeyDiagnosticTest`
adds 3 layer0-server unit tests.

## F-1 and F-2 verification (commit `357dd75ac`) and V-1 to V-8 follow-up (commit `4050711e1`, 2027-01-01)

This section closes the missing evidence reference in the F-1/F-2 record
(`plan/consensus-state-snapshot-history-compaction.md` §16.33) from a real
PostgreSQL-backed run, and records the follow-up fixes for the 2027-01-01
review (`plan/consensus-review-2027-01-01.md`, V-1 to V-8).

**Commit boundary.** F-1/F-2 were delivered in commit `357dd75ac`
(`fix(consensus): log every gate refusal and prove the boundary-anchored live
fold`). The M-1 to M-6 follow-up and the V-1, V-2, V-3, V-6, V-7 and V-8 fixes
were delivered in commit `4050711e1`
(`fix(consensus): close V-1 to V-8 on the imported-floor duty gate and probe`)
on top of `357dd75ac`, after the operator authorised the M-series commit. Every
hash in the follow-up table below is commit-bound to that delivery commit, and
M-1 is closed by this section.

### F-1/F-2 commit-bound hashes (`357dd75ac`)

Hashes computed with `git show 357dd75ac:<file> | sha256sum`.

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ImportedFloorValidatorGate.java` | `c39ab193e033ca48091ed1aeea0b107a4d5eaf03fc8287e266a8b4a0fd1ce431` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/ImportedFloorValidatorGateTest.java` | `7b759c113977d08918c999753bb9a52fd31e7e354f51932bcfc09844b563117f` |

### V-1 to V-8 follow-up files (commit `4050711e1`)

Hashes computed with `git show 4050711e1:<file> | sha256sum`. Every change is
validator eligibility, read-probe parity, diagnostics or logging; no block
acceptance rule, consensus rule, genesis rule, activation epoch, fold format,
storage schema, production script, image, chain reset or L0 deployment
behaviour was changed, and no production command was run.

| File | SHA-256 |
|---|---|
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ImportedFloorValidatorGate.java` | `febc7b36f0c82cf9538fa386091edb298775f09bb7a49416ff21727a178a9d87` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ValidatorDutyReadProbe.java` (new) | `5377f36a5c92baf0be92c117579399ba8f53bc8e5d6fce1667a2c71c08c4637a` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ValidatorDutyService.java` | `93c67a5fd4ef950f645ca74593e64c325c8df5c8427ba5fc4d13111472b2afb7` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/ImportedFloorValidatorGateTest.java` | `ff8b2ae14c43a7270012cfe83f99de66e4e460d355f3cb6d96e80b2bc2bb4957` |
| `layer0-server/src/main/java/net/bigtai/server/DispatcherController.java` | `a9f53675d633e250ee18503410566410011c2b581b06e25da565dba3cba054f2` |
| `layer0-server/src/test/java/net/bigtai/server/ValidatorKeyDiagnosticTest.java` | `91ccbc18a0213906bdbf4e9fc7a57f493403ccaff7e7231b1a390b8615ae9747` |

### Behaviour changed by the follow-up

- V-1: probe successes are cached, failed probes at most once per slot; the
  memo key includes the confirmed tip hash, so a transient read failure and an
  in-epoch reorg re-probe.
- V-2: `recordEnforcedReadDeferral` takes the caller's decision; only a
  verified persisted floor and a `TransientCheckException` from a read publish
  a refusal. No-floor nodes publish nothing; proposal/signing/publish failures
  leave gate state unchanged.
- V-3: the read probe is role-split (`BUILD`, `PROPOSE`, `ATTEST`); `ATTEST`
  runs only in this validator's assigned slot and adds schedule/stake/Casper
  reads; GHOST reads are removed because attest and propose handle that
  failure per slot. Fold checks stay mandatory for every role.
- V-6: the baseline memo key digests the sorted membership-image keys and
  values, so a tampered image re-verifies and refuses.
- V-7: L0 `getValidatorKey` reports the last enforced decision and its slot,
  or `not-evaluated`; an HTTP poll never starts a probe.
- V-8: probes are single-flight per role under `probeLock`, and the gate no
  longer repeats the installed probe's `selectionValidators` call.
- V-4: M-1 was reopened in the 2026-12-31 record and §16.34 and M-2 to M-6
  were put in review; both records and this commit-bound section now close
  M-1 to M-6 for delivery commit `4050711e1`.
- V-5/M-7: the PostgreSQL experiment and rewritten decision brief are recorded
  in §16.34 and the 2027-01-01 review; the recommendation moved from "keep
  truncation" to "defer" because the missing-`stakeconf` state shortens the
  active set. The operator selected **defer** (Option A direction) on
  2027-01-01; no block-acceptance code has been changed yet.

### Commands and results (commit `4050711e1` tree on top of `357dd75ac`)

| Command | Exit | Result |
|---|---|---|
| `mvn -q -DskipTests package` | 0 | package succeeded (all modules) |
| `DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B verify` | 0 | `BUILD SUCCESS` (45:06): core 681 (8 skipped); servercore 1976 unit + 16 IT; bridge 294; layer0-server 296 unit (10 skipped) + 98 IT (1 skipped); l1-order-server 274 unit (8 skipped) + 3 IT; l1-payment-server 8; l1-social-server 66; 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | 0 | no whitespace errors |

Per-class counts from the same full run: `ImportedFloorValidatorGateTest` 49
tests, 0 failures, 0 errors, 0 skipped; `ValidatorKeyDiagnosticTest` 4 tests,
0 failures, 0 errors, 0 skipped. The servercore unit total rises from 1950 to
1976 (the 26 new gate tests); layer0-server unit rises from 295 to 296 (the
new diagnostic test).

The M-7/V-5 PostgreSQL experiment was run separately against the same test
server (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root
DB_PASSWORD=test1234`): 4 tests, 0 failures, 0 errors, 0 skipped. It is a
scratch experiment, not part of this tree; its evidence and the rewritten
brief are in plan §16.34 ("M-7 decision brief") and the 2027-01-01 review
(V-5). The operator selected defer on 2027-01-01; implementation of the
block-acceptance change is a separate follow-up.
