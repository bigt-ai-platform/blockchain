# 2026-12-25 decentralized L0/L1 bridge review — fifth pass (partial)

Baseline: `main` at `f12f757ac` plus the uncommitted fourth-pass working tree
(21 modified files, 8 untracked files). All baseline changes were preserved.

## Fixes implemented (no consensus acceptance change)

| Finding | Fix | Tests |
|---|---|---|
| **C3** partial cumulative snapshot corrupted the confirmed root | `BridgeLightClientCommitments` (`bigt-ai-servercore`) never saves a partial cumulative snapshot: a missing per-beacon delta falls back to the full deterministic reward-ancestry walk, and if that is unavailable the snapshot is skipped and root derivation defers. The cumulative key is versioned (`cs2|`, legacy `cs|` rows are ignored and cleared on rollback). | `BridgeCumulativeSnapshotIntegrityTest` (3 tests) |
| **H1** votes for links without a certifiable bridge sidecar were retained forever | `BridgeProofService.captureLinkCertificatesBeforePrune` now checks valid bridge sidecar signatures before retaining an uncaptured link. A voting supermajority without a certifiable bridge sidecar supermajority is alerted and allowed to prune; an unreadable target boundary keeps the conservative retention. | `BridgeCertificateBudgetAndRetentionTest#votesWithoutBridgeSidecarSupermajorityAreNotRetainedForever` |
| **C4** design | Decentralized M-of-N vault custody design written before implementation (operator partial signatures, deterministic release tx, combiner, production startup guard, remaining liveness limit). | `plan/bridge-vault-custody-design-2026-12-25.md` |

These edits are inside the uncommitted fourth-pass feature set (cumulative
snapshot and vote-retention code); they do not change block acceptance, reward
selection or schema of any running chain.

## Verification

- Targeted tests before/after: `BridgeCumulativeSnapshotIntegrityTest` (3),
  `BridgeCertificateBudgetAndRetentionTest` (4), `BridgeConfirmedRootScaleTest`
  (1), `BridgeSnapshotScaleTest` (1) — all pass.
- Mutation checks:
  - reverting the C3 key/fallback change makes all 3
    `BridgeCumulativeSnapshotIntegrityTest` tests fail;
  - disabling the H1 sidecar-quorum guard makes
    `votesWithoutBridgeSidecarSupermajorityAreNotRetainedForever` fail.
- `mvn -B clean verify` with PostgreSQL
  (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234`)
  -> **BUILD SUCCESS**, 2668 tests, 0 failures, 0 errors:
  core 545 (8 skipped), servercore 1311 + 16, bridge 138, layer0-server 248 +
  98 (11 skipped), l1-order-server 243 (8 skipped) + 3 IT, l1-payment-server 4,
  l1-social-server 62. (A clean build was required because
  `target/test-classes` contained a stale `BridgeVaultSpendGuardTest.class`
  with no source.)
- Contract profile: `mvn -q -Pcontract -DskipTests package` exit 0; contract
  tests (`bigt-ai-evm`, `l1-contract-server`) 34 tests, 0 failures.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.

## Pending explicit operator decisions (not implemented)

1. **Decision 1 — Phase 1 L0 storage: H3.** Per-chain L0 vault resolution from
   the genesis map by chain id in `BridgeService.validatePegIn` /
   `processPegOutBurn`, recording locks for every chain, idempotent backfill,
   and rejecting duplicate vault scripts at startup. Touches L0 storage and
   startup; `AGENTS.md` requires confirmation before changing this.
2. **Decision 2 — Phase 2 consensus rules + fresh genesis:**
   - **C1** recent-start window / conflict rejection and one shared verifier
     for mint, update, anchor and confirmation;
   - **C2** reject vault-script spends outside a valid `VaultReleaseInfo`
     CROSSTANGLE in every block type via a chain-agnostic servercore hook;
   - **H1 votes** require a valid bridge sidecar on votes that count toward
     finality on light-client chains;
   - **H2** enforce one shared validator limit at activation (or split
     certificates at the verifier and consensus layer).
3. **C4 implementation** (slices 1-4, including the production startup guard)
   after the design is reviewed.

## Not run

- No production deployment (as required by `AGENTS.md`).
- No coordinated multi-node bridge drill; it needs the deployment harness and
  remains an operator step.

## Approved Phase 1 and Phase 2 implementation (2026-12-25)

The operator approved Decisions 1 and 2: per-chain L0 vault storage/backfill
and the Phase 2 consensus rules, on a fresh genesis with the same image on
every node.

| Finding | Implementation | Tests |
|---|---|---|
| **H3 (Phase 1)** | `BridgeService.vaultScriptForChain` resolves the genesis map by declared chain id; `validatePegIn`, `processPegOutBurn`, `restoreVaultsForBlock` and `vaultPaymentValue` use it. Startup rejects duplicate/invalid genesis vault scripts. `backfillVaultFromPegInBlock` reconstructs a missing vault row idempotently from the confirmed peg-in block. | `BridgePerChainVaultTest` (4) |
| **C1** | One shared `BridgeLightClientStore.verifyFinalizedFromStates` for mint, update, anchor, confirmation and branch replay: recent-start window of one validator withdrawal delay behind the target plus branch-checkpoint conflict rejection. Full-ancestry replay now receives the chain's `NetworkParameters`, so the window uses the chain's slots-per-epoch rather than the 32-slot default. | `BridgeLightClientStoreTest` (3 new), `L0AnchorHandlerLightClientOrderTest` |
| **C2** | Chain-agnostic `VaultSpendPolicy`/`VaultSpendPolicyRegistry` servercore hook enforced on normal and batch transactional validation; `BridgeVaultSpendPolicy` allows only a structurally valid `VaultReleaseInfo` CROSSTANGLE spend of that chain's vault script. Registered from `BridgeConfiguration` and `Layer0HandlerConfiguration`. | `BridgeVaultSpendPolicyTest` (4), `VaultSpendPolicyEnforcementTest` (2) |
| **H1 votes** | `CasperService.bridgeSidecarVerdict`; on light-client chains only a vote whose bridge sidecar verifies over the canonical source-to-target digest is accepted/counted toward justification/finality (missing signatures and unreadable target commitments are rejected at intake and excluded from counting). | `CasperBridgeSidecarFinalityTest` (2) |
| **H2** | `BridgeValidatorSetCommitment.MAX_VALIDATORS = 64` shared by `ValidatorSetSnapshot`, `BridgeCheckpointCertificate` and `BridgeProofService`; enforced at certificate activation; over-limit sets are deterministic invalid/uncertifiable. | `BridgeValidatorLimitTest` (3), updated `BridgeCertificateBudgetAndRetentionTest` |
| **C4** | Decentralized vault custody: `VaultReleaseTransactionBuilder` deterministic release tx/digest; `VaultReleaseRequest` / `VaultReleasePartialSignature` protocol and L0 `signVaultReleaseRequest` / `submitVaultReleasePartial` endpoints; verified request-keyed partial store and ordered P2SH combiner; coordinator collects one-key operator partials from `bridge.vaultOperatorUrls`; startup refuses `>= vaultM` matching keys on one active M-of-N node unless `bridge.allowColocatedVaultKeys=true` (dev/test only). No L0 consensus rule changed. | `VaultReleaseCustodyTest` (9) |

Targeted verification after the final fixes (including C4):

- `mvn -o -pl bigt-ai-bridge test` -> 165 tests, 0 failures
  (includes `VaultReleaseCustodyTest` 9 tests).
- `mvn -o -pl bigt-ai-bridge test -Dtest='BridgeLightClientStoreTest'` -> 16 tests, 0 failures (includes the chain-parameters replay window regression).
- `mvn -o -pl bigt-ai-servercore test -Dtest='CasperBridgeSidecarFinalityTest,VaultSpendPolicyEnforcementTest,BeaconBridgeSidecarVoteValidationTest,CrosstangleFeeExemptionTest,VaultSpendFeeExemptionTest,BridgeBootstrapSupportTest,Layer0ParamsCutInputsTest'` -> 17 tests, 0 failures.
- `mvn -o -pl layer0-server test -Dtest='BridgeServiceTest,L0AnchorHandlerLightClientOrderTest,L0AnchorHandlerFailureClassificationTest'` -> 28 tests, 0 failures (1 skipped).
- `mvn -o -q -DskipTests install` (full reactor, including l1 modules) -> success.
- `helper/check-layer-deps.sh` -> OK; `git diff --check` -> clean.

### Fresh genesis is required

These are consensus/storage rule changes from genesis: every L0 and L1 chain
must be re-cut with the same image on every node (`helper/prod/reset.md`,
`helper/prod/reset-order.md`, `BRIDGE_BOOTSTRAP_STATES` identical across
nodes). No production cut or multi-node drill is run from agent work; see the
handover procedures in those files.

### Fresh-genesis operator procedure and drill

Run this after the operator has cut every chain from the new genesis. It is a
handover checklist; agents do not run it on production.

1. **Same image everywhere.** Build once, publish the image, and confirm every
   L0 and L1 node reports the same image digest. The Phase 2 rules (C1, C2,
   H1 votes, H2) are consensus rules from genesis; a mixed image forks.
2. **Identical bridge inputs, split vault custody.** Every node of a chain must
   receive the same `BRIDGE_BOOTSTRAP_STATES`
   (`chainId=epoch:checkpointHash:validatorSet`), and each node's configured
   genesis vault script map must contain exactly one distinct script per chain.
   Startup fails closed on a missing, malformed or duplicate script
   (`BridgeService.validateVaultMatchesGenesis`). For the production M-of-N
   vault, each L0 operator node gets the public vault configuration plus ONE
   private key (`BRIDGE_VAULT_OPERATOR_PRIKEYS` per host or one
   `bridge.vaultPriKeyHexList` entry) and `BRIDGE_VAULT_OPERATOR_URLS` with the
   L0 operator API bases. Startup refuses a node holding `>= vaultM` matching
   keys; never set `bridge.allowColocatedVaultKeys=true` in production. Each L1
   node also needs `anchor.l0Url`/`anchor.l0Urls` pointing at the fresh L0.
3. **Verify the cut before moving funds.**
   - `getBridgeInfo` on every node returns the same genesis vault script for
     each chain and the expected `bridgeLightClientEnabled` flag.
   - `getBridgeState` advances on both chains after a few finalized epochs.
   - No node log contains `each chain needs a distinct vault script`, `does
     not match any genesis-fixed bridge vault script`, `must not be able to
     release alone`, or bootstrap mismatch.
4. **Run the bridge drill (lock, mint, burn, anchor, release)** against the
   deployed stack before opening the bridge:

   ```bash
   mvn -pl layer0-server -Dtest=RemoteBridgeDrillIT -Dbridge.drill=true \
       -Dserver.url=http://localhost:24089/ -Dl1.url=http://localhost:24086/ test
   ```

   Local harness stack: `helper/fulltest/remote.sh infra` with
   `BRIDGE_LIGHT_CLIENT=1` (both chains on the light-client path, distinct
   per-chain vault scripts, bootstrap states supplied). The drill pauses the
   L1 node for two finalized L0 epochs so the resume path exercises the C1
   recent-start window and certificate chain; it fails if any leg stops
   finalizing or if the light-client state does not advance across the gap.
5. **Negative checks on the drill stack (read-only).**
   - A plain L0 transfer spending a vault output is rejected (`C2`
     `vault spend outside a valid VaultReleaseInfo`).
   - A peg-in output paying a different chain's vault script is rejected.
   - A certificate or activation snapshot with more than 64 validators is
     rejected (`H2`).
   - A vote without a valid bridge sidecar on a light-client chain does not
     count toward finality (`H1`).
   - Stop one operator with a required key and confirm the burn does not
     release (withheld key), then resume it and confirm the release completes
     from independent partial signatures.
   - Confirm a node started with the full threshold key list refuses startup
     instead of signing alone (`C4` guard).
6. **Reconcile and open.** Compare the drill's locked/minted/burned/released
   amounts against the operator records, then enable user traffic. Keep one
   vault key per operator (C4); the M operators can still withhold a release
   (liveness censorship), which is the documented remaining limit.

## Sixth pass (2026-12-25): F1-F4 fixed, F6 fixed, F5 design

Baseline preserved. No production deployment was run.

| Finding | Fix | Tests |
|---|---|---|
| **F1 (critical)** old proof could mint on a far-advanced branch | recent-start window now uses `max(target, branch latest) - start`; applied to mint, update, anchor, confirmation and local proof fetch (`verifyFinalizedChain`). Already-confirmed anchors re-validated for vault release use `verifyConfirmedFromStates` (no window, conflict + finality kept). Full-history branch replay is now beacon-by-beacon in reward order, matching incremental snapshots; a parity test proves both paths return identical states. | `BridgeLightClientStoreTest` (old proof at branch 5000, in-flight window, local fetch, full-vs-incremental parity), `L1CrosstangleLightClientProofTest`, `AnchorServiceBranchStateTest` |
| **F2 (critical)** 65th validator halted boundary commitments | shared active-set derivations (confirmed tip + ancestry) cap at 64 through `StakeWeights.capActiveValidators`; deterministic activation/pubkey queue; exits activate next waiter, reorg restores set. | `ActiveValidatorCapTest`, `ActiveValidatorCapDbTest` |
| **F3 (high)** update validation and confirmation used different rules | `validateLightClientUpdate` uses `verifyFinalizedFromStates` (window + conflict) and keeps must-advance. | `L1CrosstangleLightClientProofTest#updateValidationEnforcesTheConfirmationWindowAndConflictRules` |
| **F4 (high)** unreadable sidecar silently excluded the vote | intake and counting raise `TransientCheckException` for unreadable data; only provably invalid sidecars are skipped. ORDER's bootstrap test votes now carry valid sidecars and re-sign after attaching them. | `CasperBridgeSidecarFinalityTest`, `OrderGenesisBootstrapDbTest` |
| **F6 (medium)** release blocks could be spammed after threshold | one shared `handlePendingRelease` + per-vault lock spans check and pending-marker write in both submission paths; repeated submissions rebroadcast one live release; obsolete rebuild retained. | `VaultReleaseCustodyTest#repeatedPartialSubmissionsAfterThresholdCreateOneLiveReleaseBlock` |
| **F5 (high)** bridge sidecar conflicts unslashable | design only, pending review: `plan/bridge-sidecar-slashing-design-2026-12-25.md`. | tests specified in the design |

F1-F4 and F6 are consensus/storage rules from genesis: every L0 and L1 chain
must be re-cut with the same image on every node. F5 implementation is not
included in this cut and awaits review.

## Sixth-pass verification (2026-12-25)

- `mvn -q -DskipTests package` -> exit 0.
- `mvn -q -Pcontract -DskipTests package` -> exit 0; contract tests
  (`bigt-ai-evm`, `l1-contract-server`) 34 tests, 0 failures.
- `mvn -B verify` with PostgreSQL (`DB_HOSTNAME=localhost DB_PORT=5432
  DB_USERNAME=root DB_PASSWORD=test1234`) -> core 547 (8 skipped), servercore
  1316 + 16, bridge 173, layer0-server 248 + 98 (1 skipped), all green. The
  first run found one stale ORDER fixture: `OrderGenesisBootstrapDbTest`
  expected finality from votes without bridge sidecars. Its fixture was updated
  to attach valid sidecars and re-sign the vote after attaching them (the
  sidecar is covered by the attestation message hash). `mvn -B verify -rf
  :l1-order-server` then passed: l1-order-server 243 (8 skipped) + 3 IT,
  l1-payment-server 4, l1-social-server 62 -> BUILD SUCCESS (2710 tests total,
  0 failures, 0 errors).
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- No production deployment; F5 remains design-only.

## Seventh pass (2026-12-25): follow-up fixes and mutation checks

No production deployment, fresh genesis cut or multi-node drill was run.

| Follow-up | Fix | Tests / evidence |
|---|---|---|
| **F4 ordering (critical follow-up)** invented or losing-fork target votes could reach the sidecar before canonical boundary checks, raising `TransientCheckException` on an active validator's bogus target | canonical source/target boundary checks now run before `bridgeSidecarCountsForFinality`, so non-canonical targets are skipped without consulting the sidecar | `CasperBridgeSidecarFoldTest` (invented target, unknown fork target; both votes carry real sidecar bytes) |
| **F4 pruned canonical target** pruned canonical boundary stayed `UNAVAILABLE` | missing target block reconstructs `validatorSetHash` from durable reward row (`getRewardChainLength`, `getRewardConfirmedAtHeight`, `getRewardPrevBlockHash`) plus the ancestry stake set; only unreadable durable data defers | `CasperBridgeSidecarFoldTest#prunedCanonicalTargetVerifiesFromDurableFacts`, `#canonicalBoundaryWithMissingDurableDataDefersThenConvergesWithPeers` |
| **F2 zero-weight records (medium)** kept places in the 64-validator cap and shrank the commitment | `capActiveValidators` drops zero effective balance before sorting/capping; funded queued validator takes the place | `ActiveValidatorCapTest#zeroWeightValidatorsDoNotHoldPlacesInTheCap`; DB acceptance `ActiveValidatorCapFinalityDbTest` (65 deposits -> 64 commitment, 43 votes justify vs 43/65 which would not) |
| **F6 concurrent submissions (medium)** | per-vault lock already spans pending check and marker write; concurrent evidence added | `VaultReleaseCustodyTest#oneHundredConcurrentPartialSubmissionsCreateOneLiveReleaseBlock` (100 parallel submissions, 16 workers, one saved release block, 99 rebroadcasts) |

### Mutation checks (working tree restored after each)

- F4: moving `bridgeSidecarCountsForFinality` before the canonical target
  boundary check made `CasperBridgeSidecarFoldTest` fail with
  `TransientCheckException: bridge checkpoint sidecar cannot be verified yet`
  (2 errors: invented and fork target).
- F2: removing the positive effective-balance filter from
  `capActiveValidators` made `ActiveValidatorCapTest` fail:
  `a zero-weight record must not occupy an active place` (1 failure).
- F6: replacing the per-vault lock with a fresh `new Object()` lock made the
  concurrent test fail deterministically (16 distinct release block hashes
  instead of 1).

### Outstanding

- **F5 bridge sidecar slashing** remains design-only:
  `plan/bridge-sidecar-slashing-design-2026-12-25.md`. Needs explicit operator
  review/approval before implementation and the shared genesis re-cut.
- Multi-node drill (lock/mint/burn/anchor/release plus pause/resume) has not
  been run; it requires an operator-driven deployment, not agent work.

### Seventh-pass verification (2026-12-25)

- Full `bigt-ai-bridge` suite: 174 tests, 0 failures, 0 errors.
- `CasperBridgeSidecarFoldTest` 4, `CasperBridgeSidecarFinalityTest` 2,
  `ActiveValidatorCapDbTest` 1, `ActiveValidatorCapFinalityDbTest` 1: all
  passed with PostgreSQL.
- `ActiveValidatorCapTest` 3: passed.
- `mvn -o -q -DskipTests package` (full reactor): exit 0.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `git diff --check`: clean.

## Eighth pass (2026-12-25): N1–N4 fixed; F5 remains design only

No production deployment, fresh genesis cut or multi-node drill was run.

| Finding | Fix | Tests / evidence |
|---|---|---|
| **N1 (critical)** anchor confirmation used node-local history and could abort a valid beacon | `L0AnchorHandler.confirm` derives branch states from the confirming beacon's reward parent and passes them to `AnchorService.processReceivedAnchor` / `validateAndSaveAnchor`; anchor validation, record save and light-client apply use those branch states. Missing branch state fails closed rather than consulting node-local rows. | `L0AnchorHandlerLightClientOrderTest#fullConfirmationUsesBranchStatesInEitherOrderAndRollsBack` (newer-first, older-first, third anchor starting from the older target, rollback parity) |
| **N2 (critical)** L1 self-anchor read node-local checkpoint | `L1CrosstangleHandler` walks reward ancestry from the block's branch anchor (`prevRewardHash`) to the target chainlength and checks the candidate against that branch checkpoint. Epoch 0 uses deterministic genesis. Missing block/header/incomplete ancestry throws `MissingDependencyException`; proven mismatch throws `BlockInvalidException`. No `getRewardConfirmedAtHeight` read remains in self-anchor checkpoint validation. | `L1SelfAnchorBranchCheckpointTest`: two different local forks yield same branch checkpoint, forged checkpoint rejected, missing ancestry defers, epoch-0 local row ignored |
| **N3 (high)** first decodable L0 reply could censor anchors or balances | `AnchorService` queries every L0 endpoint independently, collects all decodable states for the source chain, and `selectL0AnchorPlan` tries each against locally buildable certificate chains/checkpoint fields, skipping unusable/lying candidates. `BridgeService.getRemoteBalances` queries every endpoint and unions lock candidates by outpoint, preserving per-lock block/value/destination/light-client proof checks. | `AnchorL0StateFailoverTest` (lying first state skipped, honest second posts; only lying posts none), `BridgeBalanceEndpointMergeTest` (hiding first endpoint mints once from honest second; only bad endpoint mints nothing) |
| **N4 (high, confirmed)** peg-out work ran inside consensus confirmation | `L0AnchorHandler.confirm` records/confirms the anchor only; it no longer reads `getAnchorByBlockHash` or calls `BridgeService.processPegOut`. `PegOutRetryService` settles the confirmed anchor afterwards and a repeated retry reuses the pending release block. | `AnchorConfirmRetryTest` (confirmation makes zero calls to a failing operator HTTP endpoint / no `processPegOut`), `PegOutRetrySettlementTest` (retry creates one release block; second retry creates none) |
| **F5 (high)** bridge sidecar conflict slashing | Not implemented; remains design-only in `plan/bridge-sidecar-slashing-design-2026-12-25.md`. | no implementation |

### Mutation checks (working tree restored after each)

- N1: routing confirmation back through local-history `processReceivedAnchor(block, store)` made `L0AnchorHandlerLightClientOrderTest` fail (1 error, `fullConfirmationUsesBranchStatesInEitherOrderAndRollsBack`).
- N2: restoring the local `getRewardConfirmedAtHeight` checkpoint read made `L1SelfAnchorBranchCheckpointTest` fail (2 failures).
- N3 anchor: limiting `selectL0AnchorPlan` to the first candidate made `AnchorL0StateFailoverTest` fail (1 failure).
- N3 balances: limiting `getRemoteBalances` to the first endpoint made `BridgeBalanceEndpointMergeTest` fail (1 failure).
- N4: restoring `getAnchorByBlockHash` + `processPegOut` inside `confirm` made `AnchorConfirmRetryTest` fail (2 failures/errors, including the failing operator HTTP count).

### Eighth-pass verification (2026-12-25)

- `mvn -q -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- Targeted N1-N4 regressions (`AnchorL0StateFailoverTest`,
  `BridgeBalanceEndpointMergeTest`, `L1SelfAnchorBranchCheckpointTest`,
  `PegOutRetrySettlementTest`, `L0AnchorHandlerLightClientOrderTest`,
  `AnchorConfirmRetryTest`) -> all passed.
- Three pre-existing servercore DB fixtures were adjusted for the already
  shipped F2 zero-weight active-validator cap (an absent zero-effective-balance
  row means weight zero): `LeakedSeedWeightStoreDbTest`,
  `LeakBranchVisibilityDbTest`, `PrunedAnchorSeedParityDbTest`.
  `mvn -B verify` then passed the full `bigt-ai-core`, `bigt-ai-servercore`,
  and `bigt-ai-bridge` modules.
- Full `mvn -B verify` remains red in `layer0-server` on one pre-existing,
  unrelated L0 test: `AttestationStallReproIT#laggardVoteFarBelowChainEpochMustStillCount`
  (`chain stalled before reaching cl 320`). The chain stalls because a
  weight-only inactivity-leak delta (v2 record) is subtracted in
  `DatabaseFullBlockStore.applyWeightOnlyLeakDeltas` after
  `CasperService.applyInactivityLeak` already updated the stake row amount; the
  seed/bondless validator reaches zero weight and the F2 cap removes it. The
  failing path is in `CasperService` / `DatabaseFullBlockStore`, which this
  N1-N4 working tree does not modify. Fixing it changes L0 consensus weight
  derivation and therefore needs explicit approval plus the shared fresh-genesis
  cut; it was not included here.
