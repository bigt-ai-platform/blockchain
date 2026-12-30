# Snapshot review follow-up S1-S5 (`2026-12-30`)

Baseline commit: `700bf290c` (`docs(verification): record R5 snapshot review
fixes`) on branch `consensus-reset`.
Implementation commit: `39efc8db3` (`fix(snapshot): close S1-S5 review
findings`).
Review record: `plan/consensus-review-2026-12-30-followup4.md`.
Plan disposition: `plan/consensus-state-snapshot-history-compaction.md`
§16.21 (with §16.20 R5 context and tracked deferrals).

Scope: code, tests and records for S1-S4; S5 remains an explicitly tracked
deferral. No production reset, upgrade, deployment, image push, chain re-cut,
or running-chain mutation was performed.

## Findings fixed

### S1. Trusted local chain expectation (`SnapshotImportCoordinator`)

`validateCompletionBundle` previously built `ChainIdentity` from the floor
being validated, and `importSnapshot` / `recover` did not compare the floor's
chainId/genesisHash/parametersDigest/eraId/schemaVersion/ruleVersion or the
pinned anchor with a trusted local expectation. `recover(Completion)` was
unprotected.

Fix:

- Added `SnapshotImportCoordinator.ChainExpectation` carrying chain identity
  (schema/rule/parameters/chain/era/genesis/slots), the pinned checkpoint
  hash/chainlength/slot/epoch, and strict construction/identity checks.
- `importSnapshot` and COMMITTED `recover` fail closed when no expectation is
  available. The floor's identity and checkpoint/anchor fields are compared
  with the expectation before `SnapshotFloorVerifier.verify`, and the
  expectation identity is used as the verifier identity instead of an identity
  copied from the floor.
- `SnapshotSyncService` derives the expectation from its configured chain
  identity plus the pinned trust anchor; `SnapshotRuntimeBootstrap` derives one
  from local chain parameters/genesis plus the configured trust anchor and
  returns null (fail closed) when unavailable.
- Added explicit-expectation overloads (`ImportRequest(..., expectation)`,
  `recover(Completion, ChainExpectation)`, coordinator constructor); legacy
  overloads leave the expectation absent and therefore still fail closed on
  import/COMMITTED recovery.

Tests: `SnapshotImportCoordinatorTest` covers mismatched chainId, genesis,
parameters, era, schema, rule, slots and pinned anchor checkpoint fields,
absent expectation on import/recovery, and COMMITTED recovery refusal that
leaves floor/journal/staging/markers/live stores byte-identical.
`SnapshotSyncServiceTest`, `SnapshotServingCredentialsTest`,
`SnapshotServingSourceRebuilderTest`, `LocalFloorServiceTest` and
`SnapshotFloorTerminatorDerivationTest` fixtures were updated.

### S2. Complete authenticated lookback evidence (`SnapshotFloorVerifier`)

`LookbackEvidence` carried only `ckpt`, `finality` and boundaries; it did not
check `ckpt.justified`, `finality.highestFinalizedCheckpointHash` or the
`lookback:just` records, so `finalized => !justified` and unjustified epoch-0
sets could pass.

Fix:

- Extended `LookbackEvidence` with checkpoint-epoch `JustEntry`,
  highest-finalized-epoch `CkptEntry` and its `JustEntry`; the old 3-arg
  constructor leaves them null and fails closed.
- `verifyLookbackEvidence` requires each authenticated `lookback:ckpt` and
  `lookback:just` leaf exactly once and enforces: `finalized => justified`,
  epoch-0 justification, justification source/target shape,
  `ckpt.justified` matching its `lookback:just`, finalized hash zero iff no
  finalized epoch, and otherwise equal to the finalized boundary checkpoint
  hash.
- `SnapshotFloorAssembler` collects `CKPT`/`JUST` entries by epoch and requires
  the checkpoint and finalized entries; verifier failures are wrapped as
  `BlockStoreException`. `LookbackStateBuilder` retains the highest-finalized
  boundary entry when it lags the lookback window. Added
  `LookbackCodec.JustEntry.toLeaf()`.

Tests: negative cases in `SnapshotFloorVerifierTest` (finalized-but-unjustified,
epoch-0 unjustified, nonzero finalized hash with no finalized epoch, zero hash
with finalized epoch, finalized hash mismatch, justification mismatch/target
mismatch, missing/duplicate/tampered leaves), `SnapshotFloorAssemblerTest` and
`SnapshotImportCoordinatorTest`; all lookback fixtures updated.

### S3. Validator module missed-slot witness (`ValidatorModuleBuilder`)

The epoch-aware builder accepted a missed-slot (`derivedEpoch + 1`) claim
without a witness.

Fix:

- Added witness-aware `build(..., logicalEpoch, SnapshotSelector.Witness)`.
  A `derivedEpoch + 1` claim requires a witness authenticated through
  `CasperService.witnessedEpochBoundaryHash` with actual reward-parent
  chainlength and must land on the checkpoint; missing, forged or
  non-landing witnesses defer with `TransientCheckException`.
- `SnapshotComputation` threads the collector-validated witness into validator
  build. Derived and mid-epoch behavior is unchanged.

Tests: `ValidatorModuleBuilderTest` covers missing witness on a missed-slot
claim, forged self witness, wrong-boundary witness, and valid witness path.

### S4. Review/disposition records

Added `plan/consensus-review-2026-12-30-followup3.md` (R5), plan §16.20 (R5
plus cross-cutting rule and tracked R5 deferrals), updated the followup2
cross-cutting rule with R5 details, and linked the R5 review/plan in
`plan/verification/2026-12-30-consensus-reset-review-followup3/README.md` after
recomputing its artifact hashes from `9706be9d0`. This pass adds
`plan/consensus-review-2026-12-30-followup4.md`, plan §16.21 and this record.

### S5. Tracked deferrals

The local-floor/terminator live-identity cross-check and optional Phase 5
monotonic ancestry hardening remain deferred and unchanged; they are recorded
in plan §16.21 and the R1-R5 verification records and are not claimed fixed.

## Commands and results

| Command | Tree | Exit | Result |
|---|---|---|---|
| `mvn -B -pl bigt-ai-servercore -am test -Dtest='SnapshotFloorVerifierTest,LookbackCodecTest,LookbackStateBuilderTest,SnapshotRuntimeBootstrapTest,SnapshotRuntimeCoordinatorTest,SnapshotServingCredentialsTest,SnapshotServingSourceRebuilderTest,SnapshotSyncServiceTest,ValidatorModuleBuilderTest,LocalFloorServiceTest,SnapshotComputationTest,SnapshotFloorAssemblerTest,SnapshotFloorTerminatorDerivationTest,SnapshotImportCoordinatorTest,SnapshotStateCollectorCanonicalTest' -Dsurefire.failIfNoSpecifiedTests=false` | `39efc8db3` | 0 | `BUILD SUCCESS`, 15 classes, 175 tests, 0 failures, 0 errors, 0 skipped (10.2 s) |
| `mvn -q -DskipTests package` | `39efc8db3` | 0 | package succeeded |
| `mvn -B verify` | `39efc8db3` | 0 | `BUILD SUCCESS`, all 8 modules SUCCESS, 35:13 min (13:39:45Z-14:15:00Z), 0 failures, 0 errors, 27 skipped |
| `helper/check-layer-deps.sh` | `39efc8db3` | 0 | `layer-dependency guard: OK` |
| `git diff --check` | `39efc8db3` | 0 | no whitespace errors |

Full verify module totals (from the Maven reactor log):

- `bigt-ai-core`: 677 tests (8 skipped), 0 failures/errors
- `bigt-ai-servercore`: 1846 surefire tests + 16 failsafe tests, 0 failures/errors
- `bigt-ai-bridge`: 294 tests, 0 failures/errors
- `layer0-server`: 292 surefire tests (10 skipped) + 98 failsafe tests (1 skipped), 0 failures/errors
- `l1-order-server`: 274 surefire tests (8 skipped) + 3 failsafe tests, 0 failures/errors
- `l1-payment-server`: 8 tests, 0 failures/errors
- `l1-social-server`: 66 tests, 0 failures/errors

Total: 3574 tests, 0 failures, 0 errors, 27 skipped.

Changed-class counts from the full verify run: `SnapshotFloorVerifierTest` 19,
`SnapshotFloorAssemblerTest` 6, `SnapshotImportCoordinatorTest` 32,
`ValidatorModuleBuilderTest` 6, `SnapshotSyncServiceTest` 21,
`LocalFloorServiceTest` 12, `SnapshotRuntimeBootstrapTest` 10,
`LookbackStateBuilderTest` 6, `SnapshotCommitmentServiceTest` 12,
`SnapshotCommitmentDbTest` 6 (30.14 s, PostgreSQL-backed), all 0
failures/errors/skipped.

Logs are under the local scratch path (`/tmp/review-verify.log`,
`/tmp/s1s5-targeted.log`, `/tmp/s1s5-package.log`).

## Artifact SHA-256 hashes (commit `39efc8db3`)

| File | SHA-256 |
|---|---|
| `bigt-ai-core/src/main/java/net/bigtai/state/LookbackCodec.java` | `ccd746ba4b050e3f6c543b5d4ca488b83ebda64f13fefbdd48c7484f0e32f8c6` |
| `bigt-ai-core/src/main/java/net/bigtai/state/SnapshotFloorVerifier.java` | `0c1fb25e8b0afece4c69efbe98df2e10da0143bd4c98fdda284a5f4582777a65` |
| `bigt-ai-core/src/test/java/net/bigtai/state/SnapshotFloorVerifierTest.java` | `cf211939c7c26539e89e9c3e2e0875a38c6fa9d6e12c130b529a055618e7bae4` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/LookbackStateBuilder.java` | `e7c1d5bd4713a947f9d4c4880f41a2cbd178d7b7be8520c02f78a4a8e5282136` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotRuntimeBootstrap.java` | `e674e0793230b5c2e3172a1781bd62875ed0eb301dd80b313eb161001f4d0e87` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/SnapshotSyncService.java` | `3b75fb8fda3742dd4b48ca007df5657f40cbf60bd358c8e339a86a93e4402dfc` |
| `bigt-ai-servercore/src/main/java/net/bigtai/server/service/ValidatorModuleBuilder.java` | `8cbb0e072283f34d428c86486bddca5082fdb9e1f9eac165965f15bcba0d0205` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotComputation.java` | `62ffdf1902abb1e2e912443edc83feb6a456055fc2c62d906a5b60d12038e270` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotFloorAssembler.java` | `532e751ac6bbc0f602f6514df90c06f8a59e42904ddfa2b0b2ca24d3c19d9719` |
| `bigt-ai-servercore/src/main/java/net/bigtai/store/SnapshotImportCoordinator.java` | `dcb123ef58ee7a976c55120652c2f7beeba4bd82fcf485328b9a873a26301572` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotServingCredentialsTest.java` | `23dec96281cd60219536a7b7f4adb48f6da81ce1bbd9055db5fbf4cfad1b1f0a` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotServingSourceRebuilderTest.java` | `79ef31cfad6862a204748f3d98a45154d63754d3355cef07840205cb2caf587b` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/SnapshotSyncServiceTest.java` | `25aec423dd836c44374fdd84c8abd142f42150d08bb350ca6270b515287d99ff` |
| `bigt-ai-servercore/src/test/java/net/bigtai/server/service/ValidatorModuleBuilderTest.java` | `5789b45f9cbd1603375bc763448d4bad7d84a0520a61b7e2c05935478aaaedab` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/LocalFloorServiceTest.java` | `c759c12eb685200e68bf03a60578c1f57d0e21d82ad7688e81e1317861f034da` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotFloorAssemblerTest.java` | `680ca677f9cb32a190d085c122311bed47f9bcfc3fb833f72e75a40259ec3f6e` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotFloorTerminatorDerivationTest.java` | `0dfc33e0d96760871c6b40d6c94b78dff81476e5d718027bee266ec194a1f4a6` |
| `bigt-ai-servercore/src/test/java/net/bigtai/store/SnapshotImportCoordinatorTest.java` | `ff7bbe5a089ba9ce8e44c42b91206218942f0db030db413143021907705616ab` |

Hashes were computed with `git show 39efc8db3:<file> | sha256sum`.

## Deliberate deferrals / gaps

- S5 remains deferred (tracked): the local-floor/terminator live-identity
  cross-check and optional Phase 5 monotonic ancestry hardening are unchanged.
- Earlier R1-R4 and R5 deferrals remain as recorded in plan §16.20 and the
  earlier verification records.
- Full verify included PostgreSQL-backed suite tests (for example
  `SnapshotCommitmentDbTest` passed 6 tests), but no multi-node snapshot
  exchange, fresh-genesis re-cut, production deployment, image push or
  production drill was performed.
