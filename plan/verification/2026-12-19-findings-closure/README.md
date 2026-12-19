# Verification closure: 2026-12-23 review findings F1/F2/F3 (exact final tree)

This directory records the closure of the L0 consensus-review findings closed by
`e73a76e01` (F1/F5, F2, F3, F4) and `b1e693e9f` (F1/F2/F3 regressions and the
unhashable-fixture hardening), and the acceptance-gate reruns on the exact final
tree and image. It does not cut a production chain.

## Final tree and image

- Final source tree at gate completion: `a8d7632bf2456096532e4ba0f79c3a31d91d5cdc`
  (`chore: remove leaked Cloudflare tunnel credentials from tracking`; the
  only diff from the closure commit `b1e693e9fdbcc51919a689996046bdb463e0ab92`
  is deleting tracked `helper/cloudflare/credentials.json`, no Java/source or
  jar change). Closure fixes are in `b1e693e9f`, parent
  `e73a76e01f147eafa7e3aef84e7f246a70742e8a`.
- Executable jar: `layer0-server/target/layer0-server-0.6.120-exec.jar`
  SHA-256 `94d28e3c9abea8eb93c847bc8259d78a61506782499696fc9fb1f7f9612efad8`.
- Docker image: `layer0-server:review-2026-12-19-findings-closure`, image ID
  `sha256:a705f2498a969e0a7fe55aed32a5200880db285b656980b1989cf1b315e06d90`
  (built 2026-12-19T22:04:08+01:00 from `helper/bigtai/Dockerfile`; build log
  `image-build.log`). `/app/app.jar` inside the image has the same SHA-256 as
  the host executable jar.

## Closed findings

| Finding | Defect before fix | Fix in final tree | Regressions |
|---|---|---|---|
| F1 validator election snapshot lost proposer identity | Snapshot encoding wrote only `pubkey:amount`; decoding produced a `StakeRecord` with null stake block hash and null RANDAO commitment. A committed validator therefore looked like an uncommitted genesis seed on the proposer/verifier path, accepting the bootstrap reveal on one node while a chain-derived node required the committed preimage. | `SlotService` encodes the full `pubkey:amount:stakeBlockHash:randaoCommitment` tuple. `decodeSnapshot` fails closed (`TransientCheckException`) on a legacy two-field or malformed record, a malformed stake block hash, or a commitment of the wrong length; it never downgrades a malformed commitment to "uncommitted". | `ValidatorSnapshotRevealCommitmentTest.legacyTwoFieldSnapshotRowFailsClosedInsteadOfDecodingAsUncommitted`; `ValidatorSnapshotRevealCommitmentTest` (3 tests), `ProposerCommitmentMissingStakeBlockDefersTest` (4), `ElectionSnapshotReadPathTest` (4), `BootstrapWindowPredicateTest` (7), `SlashingEvidenceSeedFallbackTest` (2). |
| F2 swallowed stake-transition store writes | `StakeService.recordSeedReplacement`, `recordSlashAt`, `recordExitAt` and `recordLifecyclePreimage` logged and continued after a store failure. A partial transition could commit the local flag/ledger without the marker, leaving this node's stake or slash state different from peers. Unwind helpers (`clearExitAt`, pre-image restore) had the same failure shape. | Those writes propagate `net.bigtai.server.data.TransientCheckException` so `PosTransitionService` aborts the batch with no applied marker and no partial pending continuation. Unwind reads/deletes/restores also abort on real store failures; only an unhashable bare test fixture block (null `prevBlockHash`) is skipped so a live path never fails on fixture setup. | `PosTransitionStoreFailureRollbackDbTest` (5): injected failures at lifecycle pre-image, exit ledger, seed replacement and slash ledger each assert full rollback, no partial row, no applied marker and no pending marker. |
| F3 missing/pruned vault-release anchor body became Invalid | `L0AnchorHandler.validateVaultRelease` mapped a missing local anchor block body to `BlockInvalidException`, a permanent node-local verdict; a peer holding the anchor accepts the release. Anchor confirmation also read local `blocks.confirmed` instead of release-branch ancestry. | A missing anchor body now throws `VerificationException.MissingDependencyException` (defer); only a stored block that is not `BLOCKTYPE_CROSSTANGLE` is invalid. Anchor confirmation is derived from the release block's branch ancestry. Missing ancestry/read failures defer; an anchor confirmed only on a provably incompatible branch is deterministic Invalid. | `VaultReleaseAnchorConfirmDeterminismDbTest` (5), including `missingOrPrunedAnchorBodyDefers` with a `nullOnGet` store proxy that asserts the deferral. |

Related changes shipped by `e73a76e01` (same review closure) are the F4
branch-derived EXIT ledger generation and F5/fixture updates; their regressions
also ran in the final `mvn -B verify` below.

## Gate results on the final tree and image

### Build and tests

- `mvn -q -DskipTests package` — exit 0; outputs the executable jar above.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`
  (`layer-deps.txt`).
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 27:12 min,
  finished `2026-12-19T21:38:57+01:00`, failures 0, errors 0
  (`mvn-verify.exit` = `0`, `mvn-verify.log.gz`). Modules: `bigt-ai-core`,
  `bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`, `l1-order-server`,
  `l1-payment-server`, `l1-social-server`.
- Retained failed first full-verify attempt: `mvn-verify-attempt1-failed.log.gz`
  (exit 1) failed at `PoSTest.testExitWithdrawableOverwritesOnReconfirmation`
  with `NullPointerException ... "this.prevBlockHash" is null` while hashing a
  bare fixture block in the new pre-image write. The final tree skips hashing
  only that unhashable fixture and still aborts on a real store failure; the
  rerun passed.

### Production-parameter local 5-node mesh

- Driver: `plan/verification/2026-12-16-production-mesh/run-local-mesh-drill.sh`
  on the final jar, Mainnet 12s slots / 8-slot epochs,
  `POS_SINGLEPROPOSER=false`, `-Dpos.warmupSlots=1`.
  `production-mesh.exit` = `0`; driver log `production-mesh-driver.log`;
  artifacts under `production-mesh/run-20261219T203929Z/`.
- Result: PASS (`2026-12-19T20:39:29Z`-`20:55:53Z`), all 5 nodes converged at
  finalized epoch 6 / `91af377382c34bc19d3f105f5b02432664c76d0bd94da80a8e2b9a30a439b7cd`
  (head `75d514dd64ed118a…`); every db snapshot `5|0|160000000000`. Stages:
  fresh finality (`stage1`, cl24 finalized epoch1), kill/restart node 3
  (`stage2`), 2/5 outage (`stage3`), rejoin convergence (`stage4`), empty-DB
  replay (`stage5`, fresh replay cl43 finalized epoch2 then final cl65 epoch6),
  equal-length competing branches at cl44 (`stage6`, branch A
  `48fe2d16…`, branch B `a07c6b36…`, base `d42e8bf9…`) healed on finalized
  epoch6 / `91af3773…` at cl64, all five agreeing.

### Docker fulltest harness (`helper/fulltest/run-tests.sh`, 2s test profile)

- Host Docker daemon with host-network compose override and host PostgreSQL
  container `test-bigtai-postgres` (`layer0_0`..`layer0_4` reset per run),
  `KAFKA_STREAMS=0`, `L0_TEST_DB_PORT=5432`, image
  `layer0-server:review-2026-12-19-findings-closure`.
- `exit-code.txt` = `0`, started `2026-12-19T21:04:16Z`, ended
  `2026-12-19T21:10:03Z`; `commands.log` ends with `All tests passed.` and
  `Done.`.
- Two retained failed attempts (exit 1, `server :8081 not ready after 180s`):
  `commands-attempt1-failed.log` (built from `layer0-server/Dockerfile`, whose
  command looked for `-jar app.jar` relative to `/work`, so the process never
  started; rebuilt from `helper/bigtai/Dockerfile`) and
  `commands-attempt2-failed.log` (node work volumes needed writable
  permissions; fixed with `chmod 777` on the per-node work dirs).

### Docker production `fault-drill-5` (production profile, 2/5 outage)

- Command: `KEEP_MESH=1 RUNKAFKASTREAM=false PRE_FINALITY_ATTEMPTS=400
  L0_IMAGE=layer0-server:review-2026-12-19-findings-closure bash
  helper/fulltest/fault-drill-5.sh`; exited `0`, started
  `2026-12-19T21:10:24Z`, ended `2026-12-19T21:34:14Z` (`exit-code.txt` = `0`,
  `commands.log`).
- Result: pre-outage all five nodes reached chainlength 89 / finalized epoch 8
  (`79f861a111e9d908…`); stopping `l0-svr-1` and `l0-svr-2` (2/5 of stake) kept
  the three live nodes advancing cl90 -> cl91 without moving the finalized
  checkpoint; restarting them resumed finality (epoch 8 -> 11) and all five
  agreed on finalized
  `0457499145596d3e5fecd970b4b13ee39d293755745bd531617987f2950e5d84`
  (justified epoch 12, finalized via consecutive-epoch link). Node logs and
  snapshot artifacts are retained; `final-snapshot.txt` contains only the
  capture-script usage error because the post-run capture was invoked without
  its output argument, so the convergence evidence for this run is
  `commands.log` plus `docker-node-*.log`.

### Docker production `leak-drill-5` (production profile, 2/5 offline past leak)

- Command: `KEEP_MESH=1 RUNKAFKASTREAM=false PRE_FINALITY_ATTEMPTS=400
  LEAK_MAX_WAIT=7200 CONVERGE_MAX_WAIT=1800
  L0_IMAGE=layer0-server:review-2026-12-19-findings-closure bash
  helper/fulltest/leak-drill-5.sh`; exited `0`, started
  `2026-12-19T21:34:48Z`, ended `2026-12-19T23:03:53Z` (`exit-code.txt` = `0`,
  `commands.log`).
- Result: pre-outage all five nodes at chainlength 32 / finalized epoch 1
  (`49753c2dc2254a6c…`). With `l0-svr-1` and `l0-svr-2` stopped (2/5 = 40% of
  stake), total stake leaked from `160000000000` to `140104690344`; finality
  resumed while they stayed offline (epoch 1 -> 22, justified epoch 22
  `38cc94b29b1d0f6b…` at voted stake `96000000000/143435860310`, then epoch 23
  finalized at `96000000000/140104690344`) and the three live nodes agreed on
  leaked-chain finalized hash `38cc94b29b1d0f6bb32043ba935d0cab3afe9d6c9a67211f9cf744622346d69b`.
  After restarting `l0-svr-1` and `l0-svr-2`, all five converged on finalized
  epoch 24 /
  `9d98a7e4124f70a0f578138c87bd531399ae6f57076209e0f6cf3fce3cac2e38`
  (justified epoch 25-27 on the live nodes; final snapshot chainlength
  212-225). `totalStake` and `headVoteWeight` were `140104690344` (3/5 leaked
  stake still reaches supermajority) and every final snapshot showed
  `supermajority=true`; all five nodes reported the same finalized hash.

### Deep-reorg / restart / divergent-sync PostgreSQL suites

- Run on the final tree (`a8d7632bf`; same jar SHA-256 as above) against
  local PostgreSQL `localhost:5432/layer0`, started `2026-12-19T23:04:30Z`,
  ended `2026-12-19T23:09:10Z`; `layer0_rc=0`, `servercore_rc=0`
  (`run-metadata.txt`, `driver.log`, command logs and copied surefire XML
  under `deep-reorg/`).
- `layer0-server` ITs (`NodeWedgeReorgIT`, `ReorgFinalityGuardIT`,
  `StaleBacklogIT`, `FinalitySurvivesRestartIT`, `DivergedSyncCutoffIT`,
  `SideBranchBeaconValidationIT`, `BlockPruneIT`, `SyncForkTest`): **30 tests,
  0 failures, 0 errors, 0 skipped, BUILD SUCCESS** (2:27 min).
- `bigt-ai-servercore` DB tests (`L0ReorgAtomicDbTest`,
  `DeepDoubleSpendTwoStoreDbTest`, `TwoNodeConvergenceDbTest`,
  `WithdrawalBranchDeterminismDbTest`, `WithdrawalChurnConvergenceDbTest`,
  `PrunedAnchorSeedParityDbTest`, `DeepChainActivationFactDbTest`,
  `LeakBranchVisibilityDbTest`, `BondBurnBranchVisibilityDbTest`,
  `ReStakeGenerationDbTest`): **26 tests, 0 failures, 0 errors, 0 skipped,
  BUILD SUCCESS** (2:09 min).

## Fresh-genesis and coordinated-image requirement

This tree includes the approved 2026-12-23 fresh-genesis rule changes
(`c72408356`: C3 beacon identity, C4 exact RANDAO field lengths, C5 deferred
EXIT, mandatory per-block proposer RANDAO reveal, bridge signer/vault 2-of-3
P2SH shape) plus the closure fixes above. It is not a drop-in upgrade for a
running L0/ORDER chain.

- The production L0/ORDER genesis must be re-cut from this final tree; every
  node must run one coordinated image built from this tree. A mixed mesh with
  an older image or an older genesis can fork. The image and jar SHA-256 must be
  identical on every node.
- Bridge-enabled nodes must configure the chain's `bridge.vaultPubKeyHexList`,
  `bridge.vaultM`, and `bridge.vaultPriKeyHexList` (2-of-3 P2SH) matching the
  genesis script; the single legacy `bridge.vaultPubKeyHex` is not the
  production shape.
- No fresh production genesis, coordinated production image rollout, or
  production-chain cut has been performed by this verification pass. The local
  mesh and Docker drills above use committed TEST validator identities only.

## Retained failed/partial artifacts

- `mvn-verify-attempt1-failed.log.gz` / `.exit`.
- `docker/run-tests/commands-attempt1-failed.log` and
  `commands-attempt2-failed.log` with exit-code files.
- `docker/fault-drill-5/final-snapshot.txt` usage error described above; the
  passing run's evidence is `commands.log` and node logs.
