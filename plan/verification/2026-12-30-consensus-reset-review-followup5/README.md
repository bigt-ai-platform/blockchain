# Snapshot review follow-up T1-T6 (`2026-12-30`)

Baseline commit: `151f59520` (`docs(verification): record S1-S5 snapshot
review fixes`) on branch `consensus-reset`.
Implementation commit (code and tests, T1-T5): `1657f7393`
(`fix(snapshot): close T1-T5 review findings`).
Test-alignment commit (existing collector/bootstrap fixtures):
`d97f4650e` (`test(snapshot): align fixtures with verified floor baseline`).
Review record: `plan/consensus-review-2026-12-30-followup5.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md`
§16.22 (with §16.20/§16.21 context).

Scope: validation-only fail-closed fixes for T1-T5 plus the T6 documentation
correction. No production reset, upgrade, deployment, image push, chain re-cut,
consensus-rule change or running-chain mutation was performed. All code
changes are chain-agnostic (`bigt-ai-core`/`bigt-ai-servercore`).

## Findings fixed

### T1. `COMMITTED` import recovery completion source

- `SnapshotImportCoordinator.CoreJournal` gained default pending-completion
  hooks (`savePendingCompletion`, `loadPendingCompletion`,
  `clearPendingCompletion`). `importSnapshot` persists the verified completion
  before writing the PREPARED/COMMITTED journal, and recovery clears it on
  discard/cleanup paths.
- Added canonical `SnapshotCompletionRecord` state codec (version 1; strict
  codec decode and re-validation) and `SnapfloorState` `pendingcompletion`
  persistence; `SnapfloorCoreJournal` writes/clears it atomically with the
  completion transaction.
- `SnapshotRuntimeBootstrap` resolves COMMITTED recovery from the persisted
  completion through the journal writer instead of passing a `null` resolver.
- Tests: `SnapshotImportCoordinatorTest` configured-resolver roll-forward and
  fail-closed missing resolver/artifact (asserting floor/journal/staging/
  markers/live stores unchanged); `SnapfloorStateTest` round-trip, clear and
  corrupt bytes.

### T2. Verified floor baseline validation

- Added centralized fail-closed `VerifiedFloorBaseline.load`:
  chainId, parameters digest, schema/rule/era, genesis (height-0 reward or
  deterministic genesis), floor/membership/images/anchor/terminator bundle
  verification (including the stored-bundle verifier), missed-slot boundary
  witness, and reward-chain ancestry walk from C to the floor; rejects floors
  above C or older than `W_confirmed`.
- `SnapshotStateCollector.FloorView` and `SnapshotFeeAccounting` load through
  `VerifiedFloorBaseline`; collector threads the configured era and canonical
  position baseline reads use the verified view.
- Added `SnapshotFloorVerifier.verifyStoredFloorBundle`.
- Tests: `VerifiedFloorBaselineTest` covers every identity mismatch,
  off-ancestry/above-C/older-than-window floor, tampered image leaf/root/
  keySetDigest/leafCount, missing membership/anchor/terminator, missed-slot
  witness failures, and asserts zero live-store writes on every rejected path.
  Existing fee/canonical tests were updated to use valid floor bundles and
  reject tampered images with `TransientCheckException`.

### T3. Lookback boundary, highest-finalized and duplicate-leaf validation

- `LookbackCodec.CkptEntry` rejects negative `boundaryChainlength` at
  construction/decode.
- `SnapshotFloorVerifier` validates highest-finalized `boundaryChainlength`
  range, rejects all-zero floor/anchor/highest-finalized/terminator hashes, and
  rejects duplicate/non-canonical/negative `lookback:ckpt`/`lookback:just`
  leaves.
- Tests: `LookbackCodecTest` negative boundary decode/constructor;
  `SnapshotFloorVerifierTest.highestFinalizedBoundaryAndZeroHashesAreValidated`
  and `duplicateOrNonCanonicalLookbackEpochLeavesAreRejected`.

### T4. `derivedEpoch + 1` boundary proof

- Added `SnapshotFloorVerifier.BoundaryProof` (`Witness` crossing the boundary
  or an explicit pinned-anchor proof); one-epoch-forward claims without a proof
  fail closed. Witness hash must be non-zero, strictly cross the boundary and
  differ from the floor checkpoint hash.
- `SnapshotFloorAssembler`, `SnapshotImportCoordinator`, `SnapshotComputation`,
  `LocalFloorService`, `SnapshotSyncService` and `VerifiedFloorBaseline` thread
  the proof; verifier tests cover null/wrong/self witness rejection and witness
  plus pinned-anchor acceptance.

### T5. Bootstrap/sync expectation and local-floor era parity

- `SnapshotRuntimeSettings` carries `eraId`, `schemaVersion`, `ruleVersion`
  with compiled/params defaults and non-negative era validation.
- `SnapshotRuntimeBootstrap.resolveChainExpectation` derives schema/rule/era
  from settings, validates the configured trust anchor identity against them,
  and validates anchor freshness/identity through `TrustAnchorCodec.validate`.
- `LocalFloorAdvanceHook` gained an `EraAdvancer` seam and passes the
  configured era; the legacy `Advancer` remains compatible.
- Tests: `SnapshotRuntimeBootstrapTest` asserts bootstrap/sync expectation
  parity for default and non-default era/rule/schema and fail-closed handling
  of anchor disagreement/absence; `LocalFloorAdvanceHookTest` asserts era
  propagation for default and non-default values.

### T6. Stale reset documentation

- `plan/fresh-reset-l0-order.md` is marked superseded as an operating
  procedure: §2–§8 are stale/unsafe, with a disposition table pointing to
  `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`, `AGENTS.md`,
  `plan/staking-economics-100b.md` and
  `plan/staking-bridge-committee-design.md`. It calls out the missing
  mandatory fixed-100B supply, staking and bridge genesis inputs.
- Added `plan/consensus-review-2026-12-30-followup5.md`, plan §16.22 and this
  card.

## Latest review follow-up (second pass, 2026-12-30)

The latest review of the T1-T6 tree raised four remaining critiques; all are
resolved. No consensus rule, genesis rule, production script, deployment,
chain reset, image push or running-chain mutation is involved.
Implementation commit: `b07409f92` (`fix(snapshot): close latest
consensus-reset review findings`).

### Finding 1: stored floor baseline lookback binding

- `SnapshotFloorVerifier.verifyStoredFloorBundle` now runs
  `verifyLookbackEpochLeaves` and requires exactly one `lookback:finality`,
  `lookback:floorterm`, `lookback:hdrchain`, checkpoint-epoch `lookback:ckpt`
  and checkpoint-epoch `lookback:just` leaf in the authenticated lookback
  membership image (non-zero value hashes).
- The stored `floor_<C>` terminator rows are re-encoded through
  `LookbackCodec.FloorTermEntry` and the durable header-chain anchor through
  `LookbackCodec.HdrchainEntry`; their value hashes must equal the matching
  lookback membership leaves.
- `VerifiedFloorBaselineTest` now builds coherent core+lookback bundles
  (including the `lookback:hdrchain` leaf) and rejects tampered terminator
  rows, tampered floor/anchor header-chain digests, missing required
  finality/floorterm/hdrchain/checkpoint leaves and a missing lookback image
  with zero live-store writes. `SnapshotStateCollectorTest` and
  `SnapshotStateCollectorCanonicalTest` fixtures install coherent lookback
  metadata, and the canonical terminator installer rewrites the floorterm leaf
  and bundle roots atomically. `LookbackCodec.HdrchainEntry` gained the same
  `toLeaf()` helper as the other codec entries.

### Finding 2: unsupported non-default schema/rule settings fail fast

- `CoverageManifest` fixes the compiled schema version and
  `NetworkParameters.consensusDigest()` commits the snapshot rule version, so
  an explicit `SnapshotRuntimeSettings` override that disagrees cannot be
  produced or verified by the floor/body/serving paths. The fail-fast option
  was chosen instead of threading an identity that no installed producer or
  credential validator can emit.
- Added `SnapshotRuntimeSettings.validateSupportedProtocolVersions`:
  defaults (`< 0`) and explicit values equal to the compiled/parameter values
  are accepted; conflicting schema/rule overrides are rejected.
  `SnapshotRuntimeBootstrap.wireAndRecover` validates before loading the floor
  or journal (failing closed with `FAILED`, no store writes and no attach), and
  `LocalFloorAdvanceHook` refuses before invoking an advancer.
- Tests: bootstrap/sync expectation parity now uses default or explicitly
  equal schema/rule values and covers configured eras; new bootstrap and hook
  tests assert fail-fast rejection with zero writes/no advancer call; a
  `VerifiedFloorBaselineTest` round trip uses a non-default
  `NetworkParameters.getSnapshotRuleVersion()` (5), proving a supported
  non-default chain rule version round-trips through floor production identity
  and baseline verification.

### Finding 3: fresh-reset plan rewritten as historical record

- `plan/fresh-reset-l0-order.md` is now an explicitly historical decision
  record. The removed gate matrix, obsolete gate/open-decision rows, retired
  carry-over enabling default, manual database/topic reset procedure and stale
  verification checklist are gone; D5/D6 and the open decisions carry current
  dispositions.
- The file states the current mandatory inputs (fixed 100B supply,
  `GENESIS_VALIDATORS`, bridge vault/`BRIDGE_BOOTSTRAP_STATES`, coordinated
  L0+ORDER+SOCIAL reset with `ORDER_RESET_KEEP_BIG=0`) and points to
  `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`, `AGENTS.md`,
  `plan/staking-economics-100b.md` and
  `plan/staking-bridge-committee-design.md`.

### Finding 4: lookback-leaf and corrupt pending-completion tests

- `SnapshotFloorVerifierTest.duplicateOrNonCanonicalLookbackEpochLeavesAreRejected`
  now builds complete coherent membership/floor bundles for non-canonical and
  negative epoch-key rejection through the public verifier, asserting the
  specific epoch-key errors. Same-epoch duplicate `ckpt`/`just` leaves are
  exercised directly through the package-private
  `verifyLookbackEpochLeaves` and assert the specific duplicate-epoch error;
  the earlier incoherent duplicate-image fixtures were removed.
- `SnapfloorStateTest.corruptStoredBytesAreReportedNotTreatedAsAbsent` now
  includes corrupt `pendingcompletion` bytes.

### Second-pass commands and results

| Command | Exit | Result |
|---|---|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='SnapshotFloorVerifierTest,LookbackCodecTest,SnapshotImportCoordinatorTest,SnapfloorStateTest,SnapshotStateCollectorCanonicalTest,VerifiedFloorBaselineTest,LocalFloorServiceTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotRuntimeBootstrapTest,LocalFloorAdvanceHookTest,SnapshotSyncServiceTest,SnapshotServingCredentialsTest,SnapshotServingSourceRebuilderTest,SnapshotComputationTest,ValidatorModuleBuilderTest,LookbackStateBuilderTest,SnapshotRuntimeCoordinatorTest,SnapshotStateCollectorTest' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | `BUILD SUCCESS`; bigt-ai-core 29 tests + bigt-ai-servercore 223 tests = 252 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -q -DskipTests package` | 0 | package succeeded |
| `helper/check-layer-deps.sh` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | 0 | no whitespace errors |
| `mvn -B verify` | 0 | `BUILD SUCCESS` across the 8-module reactor (`bigt-ai-core` 679, `bigt-ai-servercore` 1863 + 16 failsafe, `bigt-ai-bridge` 294, `layer0-server` 292 + 98 failsafe, `l1-order-server` 274 + 3 failsafe, `l1-payment-server` 8, `l1-social-server` 66 = 3593 tests, 0 failures, 0 errors, 27 skipped; 41m51s) |

### Second-pass artifact SHA-256 hashes

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/LookbackCodec.java` | `28d19e6a14d548b2702bc52a76c53c096fd5a95cc4534e7d0cd23e8262795f47` |
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `814f09d55c59b5bd80561bf40582a37ba8ffce06bddcc0d8b0b55eb83bfb827d` |
| `bigt-ai-core/src/test/java/net/bigtai/state/SnapshotFloorVerifierTest.java` | `eab5c6ae3366d007e9b23556116bc2ba1571a9b10cee19b4b04fb3d2c694da70` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LocalFloorAdvanceHook.java` | `ba9c6b6b5d32a83c51aef4fb3320554ad44bbe1d80c129a5632e9a3b0c49c31e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeBootstrap.java` | `bc6fc21d0c06a3d25f9b0a7d9dc2d7fe03a715055a43d4066733709493654b78` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeSettings.java` | `ac4267c6007c0f315ca22f0bd8d080218bf1b7b29f50d7114aefd57a67cc8dc5` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/LocalFloorAdvanceHookTest.java` | `e99f1b97e84843575d79c4b944fe958e6ed5127c1d5886bac47f0232a894bc9a` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotRuntimeBootstrapTest.java` | `771bd8f4c97df7a671942540d39ae1282f35d7afff8b2f4ae5c289cc3a69587d` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/LocalFloorServiceTest.java` | `1c72ad9e6113f70aea5a747466981fbb28b424c1d07b03c43c623277ad441de6` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapfloorStateTest.java` | `d233cdb46348f1ce29cb76cffcfaa8cb8fa7e3165efcaf3e62cfc419af505828` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorCanonicalTest.java` | `05196c7a0211f173b03c85c89aed8e473bc0d96276a878e6de56b293ec666ea8` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorTest.java` | `6fb95a108a135100507e7a05b304097086acdb4500d8568454454f1757499e25` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorBaselineTest.java` | `91f10325142a7200ab5d89ebf92e6c910e137eacd7ba62aa068d519ceed39509` |
| `plan/fresh-reset-l0-order.md` | `903e985eeb2bdf0bbe12d80a499ded3f07741c4176af117fd2fb441d61f131c8` |
| `plan/consensus-review-2026-12-30-followup5.md` | `d730db05e94d42c74c584f69954abf53748d7496ab4e6ed59b5256e22621bcd1` |
| `plan/consensus-state-snapshot-history-compaction.md` | `57d7d632197a0fc3235ad486c210ac36d4973ce417f5489f6bc2c841d2c2bafc` |

## Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='SnapshotFloorVerifierTest,LookbackCodecTest,SnapshotImportCoordinatorTest,SnapfloorStateTest,SnapshotStateCollectorCanonicalTest,VerifiedFloorBaselineTest,LocalFloorServiceTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotRuntimeBootstrapTest,LocalFloorAdvanceHookTest,SnapshotSyncServiceTest,SnapshotServingCredentialsTest,SnapshotServingSourceRebuilderTest,SnapshotComputationTest,ValidatorModuleBuilderTest,LookbackStateBuilderTest,SnapshotRuntimeCoordinatorTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `1657f7393` | 0 | `BUILD SUCCESS`, 18 classes, core 29 tests + servercore 203 tests = 232 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=SnapshotStateCollectorTest,SnapshotRuntimeBootstrapTest -Dsurefire.failIfNoSpecifiedTests=false test` | `d97f4650e` | 0 | `BUILD SUCCESS`, 27 tests (15 collector + 12 bootstrap), 0 failures, 0 errors, 0 skipped |
| `mvn -B verify` | `d97f4650e` | 1 | `BUILD FAILURE`: `bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`, `l1-order-server`, `l1-payment-server` all `SUCCESS`; `l1-social-server` failed on the pre-existing full-run timing flake `UserdataL1Test.testSaveUserDataWithECKey` (`contactInfo1` null). All snapshot/floor/import and collector tests passed inside the full run (including `SnapshotStateCollectorTest` 15/15) |
| `mvn -B -pl l1-social-server -am -Dtest='UserdataL1Test,SocialL1ServerStartTest,SocialGroupStoreTest,SocialL1ParamsTest,SocialIssuanceTest,DispatcherControllerSocialTest,DispatcherControllerPrunedHistoryTest' -Dsurefire.failIfNoSpecifiedTests=false test` | `d97f4650e` | 0 | `BUILD SUCCESS`, 66 tests, 0 failures, 0 errors, 0 skipped (social module rerun; `UserdataL1Test` 3/3) |
| `mvn -q -DskipTests package` | `d97f4650e` | 0 | package succeeded |
| `helper/check-layer-deps.sh` | `d97f4650e` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `d97f4650e` + docs | 0 | no whitespace errors |

Full-run test totals: bigt-ai-core 679 (8 skipped), bigt-ai-servercore 1874,
bigt-ai-bridge 294, layer0-server 390 (10 skipped), l1-order-server 277
(8 skipped), l1-payment-server 8, l1-social-server 66 (1 error) = 3588 tests,
0 failures, 1 error, 26 skipped. The single error is the pre-existing
`UserdataL1Test.testSaveUserDataWithECKey` flake (recorded in
`plan/consensus-review-2026-12-17.md` and
`plan/verification/2026-12-25-bridge-review/README.md`); the social module
rerun below passed all 66 tests.

Logs are under the local scratch path
(`/goal-home/.jcode/scratch/targeted-final.log`, `test9.log`, `verify.log`,
`verify2.log`, `social9.log`, `social-module.log`, `package-final.log`).

## Artifact SHA-256 hashes (code/test tree `d97f4650e`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/LookbackCodec.java` | `23ddea7e9db3cea7d8e59d1c2031fcfa3179aff4fce2740194be95cd118c343a` |
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `58ea9818abbaf99bd946dd6851d3668f4fa6c83372fab466cb89c0e56bb4b898` |
| `bigt-ai-core/src/test/java/net/bigtai/state/LookbackCodecTest.java` | `aeb56afacd158036d9e5dab0172bee1d315e618d08b58c5b5ab5486eacdd4cb4` |
| `bigt-ai-core/src/test/java/net/bigtai/state/SnapshotFloorVerifierTest.java` | `280708d36a38e58eb6dd732a1100b8b4dc932e0b25412819287211ae1ae2213b` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LocalFloorAdvanceHook.java` | `55c43f041f7d241ae2e03e0c925b274a62a940d417207fa4f342da8be61e4a1e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeBootstrap.java` | `c5ba042be82d5f46f227697a8ccc7873f1ca58d89a794f100484a4d7c7c2733e` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeSettings.java` | `9f0fb1f596cafe295e2d527c784901089dcc80b18938272c1d54851c4bafd2c8` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotSyncService.java` | `115ff9c022f5ba58e64276eb6935d12b08c0676be50d1c65e1edfa0834180fcf` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/LocalFloorService.java` | `b1fee3c1a8415b66a2f16556024fd1dae453be3ea38f2c270b78a421886d62f9` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapfloorCoreJournal.java` | `ef3fcab33d222e085b08ff8404d2c7942b57f2367928304840f7e47b2188ecae` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapfloorState.java` | `393140229c2fab8078bad410d5a918a5aac267ac48b1352f03440e923915ebd1` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotCompletionRecord.java` | `fbb61fa8d0a9f8e1ddd0d9748d0df4ed44cb920009da8be04eaeab5ba3cd763a` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotComputation.java` | `63d75ddb2db1c6c2b897d52b1d1f99126490db4c1dd12d043a541423765caf06` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFeeAccounting.java` | `cfa0e6716a382f5cece5e0b08cf5445597d4e2e63bf51dac4c176395eda15b4d` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFloorAssembler.java` | `3fee6cc5ad60c61e59d25c04457099200158137fe735ffed9e86c9ac22099bb6` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotImportCoordinator.java` | `25d0664ac1096171045d3c6804686f631ff52ff9fd450ced8cfe35d8a0a2be81` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotStateCollector.java` | `700b60e8bc4c85967ccc048729cf9540b55646bd1565236d76121fdd2aa950fc` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/VerifiedFloorBaseline.java` | `f703fb8a66ad154746cf387ed49b2ebbe6c3d9f60fbe28ae0a2491b370eb872a` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/LocalFloorAdvanceHookTest.java` | `d4fda67a99e945389914906187aee4345ad702061f6d813c88ea27ff3ff2e33b` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotRuntimeBootstrapTest.java` | `d987087c70f65935f519529b030c2d0bcd1b007a51e6ddcb8c0dd8389916957f` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapfloorStateTest.java` | `bbe32979c1f549ff006cc975cec40f0e0195d61aa6c6194f509c5a54e60c0e8a` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotImportCoordinatorTest.java` | `1f1fa490d706c381064d49d00d198f0ea2cbabcf5aef7863b9d4a2cc0e5d1597` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorCanonicalTest.java` | `4ee568054d6a177d77edafaf7de8ed58a162017cf755501ba938fdeba10e01ac` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotStateCollectorTest.java` | `4086e1687127b10855497ba4c28a5f920a6930d8ae26e071ef31047dacae7129` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/VerifiedFloorBaselineTest.java` | `71e3d93293a9cea5713c0a817ad7a4f2b1244b932912180f96191cc77652a162` |

Hashes were computed with `git show d97f4650e:<file> | sha256sum`. Only the
collector and bootstrap test files differ between `1657f7393` and
`d97f4650e`.

## Deliberate deferrals / gaps

- Earlier R1-R5 and S1-S5 tracked deferrals remain as recorded in plan
  §16.20/§16.21 and earlier verification records; this pass did not change
  their design or claim them fixed.
- No consensus-rule, genesis-rule, L0 deployment or production-script change
  was made. No fresh-genesis re-cut, production drill, image push, multi-node
  snapshot exchange or running-chain mutation was performed.
- `mvn -B verify` was run against the implementation commit tree; PostgreSQL-
  backed tests only pass when the documented `DB_*` environment is available,
  and any environment limitation is recorded in the command result above.
