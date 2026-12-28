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

## Pending explicit operator decisions at the fifth pass (superseded below)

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

## Not run at the fifth pass (historical; current gaps are recorded in the fourteenth pass)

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

## Ninth pass (2026-12-25): N3 failover follow-up and N4 leak-once fix

The N3 fixes are client-side; the approved N4 fix changes L0 consensus weight
derivation from genesis.

| Finding | Fix | Tests |
|---|---|---|
| **N3 anchor posting:** first `200 {}` endpoint swallowed the anchor | `AnchorService.postAnchorToL0Endpoints` posts the anchor to every configured endpoint independently and logs per-endpoint failure | `AnchorL0StateFailoverTest` asserts the honest endpoint receives the anchor; mutation to first-success posting fails 3 tests |
| **N3 stale/too-new L0 state:** only the first buildable plan was submitted | `selectL0AnchorPlans` returns one plan per distinct usable L0 state (bounded to 8); `postAnchor` builds and submits an anchor for each plan | `AnchorL0StateFailoverTest#staleFirstStateStillOffersTheHonestStateAnchor`, `#tooNewFirstStateStillOffersTheHonestStateAnchor`; mutation to first-plan-only fails both |
| **N3 lying balance/block endpoint:** first per-outpoint reply shadowed the honest lock; a wrong/missing block aborted the poll | `getRemoteBalances` retains all candidates and `processPegInFromL0` stops after the first issued candidate per outpoint; `getRemoteBlock` verifies each endpoint independently and fails over on wrong hash or missing `dataHex` | `BridgeBalanceEndpointMergeTest` false `confirmed`, wrong value, wrong block; mutation to first-reply-per-outpoint fails 2 tests |
| **N4 (approved) inactivity-leak double subtraction:** a bondless validator with no configured genesis seed had its stored lowered amount returned by `branchBondAmount`, then the same `v2` leak delta was subtracted again by `applyWeightOnlyLeakDeltas` | active-set derivation marks rows whose base comes from the mutable bondless stake row (no block hash and no configured genesis seed) and skips re-applying weight-only leak deltas to them; configured genesis seeds keep subtracting their deltas from the genesis amount | `BondlessLeakOnceDbTest` (stored lowered row stays 600, not 200); `AttestationStallReproIT` 4/4; existing seed leak tests still pass; mutation removing the skip fails `BondlessLeakOnceDbTest` |

N4 verification: `mvn -B verify` -> BUILD SUCCESS, including `l1-order-server`,
`l1-payment-server`, and `l1-social-server` (31:30 total). No production
deployment or fresh-genesis cut was run from agent work; the N4 consensus
change requires the shared fresh-genesis cut on every node.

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

## Tenth pass (2026-12-25): R1-R6 review findings

Baseline preserved. No production deployment, fresh-genesis cut or multi-node
drill was run from agent work.

| Finding | Fix | Tests |
|---|---|---|
| **R1** empty anchor behind the latest light-client state starved the burn anchor | `AnchorService.validateNewAnchorPosition` is shared by validation and confirmation: an anchor behind the latest epoch is accepted only when it carries at least one burn; an empty lagging anchor is rejected, and a same-epoch checkpoint fork is always rejected. Recent-start, branch-conflict and finality checks still run. | existing anchor validation tests (`AnchorServiceLightClientValidationTest`, `AnchorServiceBranchStateTest`, `L0AnchorHandlerLightClientOrderTest`) |
| **R2** first L0 endpoint reply could hide anchors/burns | new `L0AnchorFetcher` queries and pages every endpoint independently, dedupes exact duplicate rows by value while retaining conflicting copies (e.g. confirmed vs unconfirmed for one block hash), and sorts deterministically. `AnchorService.fetchConfirmedL0BurnIdentities` and `AnchorWatcherService` (page scan and targeted by-block lookup) use it; watcher unconfirmation downgrades only when a reported row exists and none is confirmed. | `L0AnchorFetcherTest` (2), plus existing `AnchorL0StateFailoverTest`, `AnchorWatcher*Test`, `BridgeBalanceEndpointMergeTest` |
| **R3** orphaned justified checkpoint E+1 froze L0 proofs until a fresh bootstrap | `BridgeLightClientStore.recentTrustedStates` returns a bounded newest-first list of current, verified history and bootstrap states; `ReqCmd.getBridgeStates` exposes it on L0 and L1 dispatchers; `fetchL0LightClientStates`, anchor inclusion verification, lock proof fetch and light-client updates fall back through the list. Recent-start window still rejects out-of-window starts. | `BridgeLightClientStoreTest#recentTrustedStatesExposeOlderTrustedCheckpointsNewestFirst`; existing `BridgeLightClientStoreTest` window/conflict tests |
| **R4** oversized snapshot row silently truncated history | snapshot encoding never drops states: rows are partitioned by state/validator-set limits and byte limit into linked chunks under synthetic keys, with only the newest chunk at the branch anchor and rollback of written chunks on failure. Loader reconstructs identical state; oldest burn anchors remain releasable. | `BridgeLightClientStoreTest#oversizedSnapshotSplitsAcrossLinkedChunksWithoutDroppingHistory`, `BridgeSnapshotScaleTest` |
| **R5** bridge sidecar conflicts were unslashable (F5 design) | implemented the F5 design: `BridgeSigningRecord` recomputes the digest and verifies ML-DSA; `SlashingService.isSlashableBridgeSidecar` and `contradictsFinalizedCheckpoint` implement the two predicates (chain-bound, same signer/epoch, recomputed digest; canonical finalized boundary); `ServiceBaseCheck`/`StakeService` accept and apply the new `SlashingProof` JSON shape through the existing slash-outcome/evidence-marker/reorg path; `submitSlashingProof` accepts it; `ValidatorDutyService` records the signed digest per signer/chain/target epoch and refuses a different digest. | `BridgeSidecarSlashingTest` (5); existing `SlashingEvidenceIdentityTest`, `ValidatorDutyGuardRegressionTest` |
| **R6** hanging operator held the vault lock; unbounded balance reply; open processPegOut | operator partial collection runs outside the per-vault lock on a daemon pool with a short deadline and early return once threshold is reached; the pending-release marker is rechecked under the lock before combining/submitting; balance candidates capped per endpoint (`MAX_BALANCE_OUTPUTS_PER_ENDPOINT=1000`); `processPegOut` requires the admin/API-key gate (sensitive command) and is single-flight/rate-limited (2s) in `DispatcherController`. | `VaultReleaseCustodyTest#hangingOperatorDoesNotBlockWhenOtherOperatorsRespond`, existing 100-concurrent-single-release test |

R1 and R5 change consensus/storage acceptance rules and require the same
fresh-genesis, same-image rollout as the Phase 2 rules above. R2, R3, R4 and R6
are client/storage/availability fixes; R4 is an additive snapshot format using
synthetic keys (existing single-row format still loads).

### Tenth-pass verification

- `mvn -q -pl bigt-ai-bridge test` -> 190 tests, 0 failures, 0 errors.
- `mvn -q -pl bigt-ai-servercore test -Dtest='BridgeSidecarSlashingTest,CasperBridgeSidecarFinalityTest,CasperBridgeSidecarFoldTest,SlashingEvidenceIdentityTest,ValidatorDutyGuardRegressionTest'` -> all passed.
- `mvn -q -pl layer0-server test -Dtest='SlashingProofDedupTest,BridgeServiceTest'` -> passed.
- `mvn -q -DskipTests package` -> exit 0.
- `mvn -q -Pcontract -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`; `git diff --check` -> clean.
- `mvn -B verify` (PostgreSQL available) ran the full reactor: `bigt-ai-core`,
  `bigt-ai-servercore`, `bigt-ai-bridge` and `layer0-server` passed, then the
  overall command hit the 30-minute tool timeout inside `l1-order-server`.
  After installing the latest reactor artifacts, `mvn -B verify -rf
  :l1-order-server` -> **BUILD SUCCESS** (l1-order-server, l1-payment-server,
  l1-social-server 62 tests).
- No production deployment, fresh-genesis cut or multi-node drill was run from
  agent work.

## Triage of the 11:05 UTC chainscheck alert (2026-12-26, 10 FAIL / 20 WARN)

Read-only investigation; no production change was made. The chain state is
healthy: L0 nodes agree (chainlength 355840, same head hash, finalized epoch
44478), `helper/prod/forkcheck.sh` reports `OK: spread 1 <= 8, hashes agree, no
slashing`; ORDER 2070/2070/2068 (finalized epoch 256); SOCIAL 359018 on all
three (finalized epoch 44874). No L0/ORDER/SOCIAL ERROR or WARN lines apart
from the L0 noise below; disks at 75%/55%/79%/78%.

The three shown `eu1`/`eu2`/`hk1 logs: 10110 error lines >= 20 (since 1h)`
FAILs are log noise from one image skew, in two parts:

- **6740 `Merkle tree did not verify` per L0 node** (10:21-10:23 UTC only):
  0.6.125 replaying the 0.6.126-produced fresh-chain messages still in Kafka
  when the restored pre-cut L0 databases were started at 10:20-10:22 UTC. It
  ages out of the one-hour window and repeats only on an L0 restart.
- **~285/h `No enum constant net.bigtangle.params.ReqCmd.getBridgeUpdate`**:
  `getBridgeUpdate` exists only since `ecb5f8ec6` (0.6.126). ORDER is on
  `l1-order-server:0.6.126` (started 2026-12-24 22:33 UTC) and its
  `PegInWatcherService` polls L0 every 15-30s; L0 is on
  `layer0-server:0.6.125` because 0.6.126's beacon header merkle rule rejects
  the 355,499 restored old-chain blocks in the consensus replay preflight.
  The old node logs the enum lookup with a full stack trace at ERROR.

Fixed on `main`: `BaseDispatcherController` now treats an unknown `ReqCmd` as
version skew (404 response, DEBUG, no stack trace) instead of an ERROR
(`DispatcherErrorSanitizationTest#unknownRequestCommandIsANotFoundNotAnInternalError`).

Operator options, none run by the agent: restore/run the matching-generation
ORDER/SOCIAL images and databases so all chains are on the same image as their
restored data, or pause ORDER's bridge polling/L0 URLs until a build that
supports the restored L0 chain is rolled. The L0 old-chain database cannot run
under 0.6.126 as-is.

## Eleventh pass (2026-12-26): review follow-up items 1-7

Baseline was `8d57339e8` (F2-F6) with `869d989c0` (unknown `ReqCmd` 404) as the
then-tip. No production deployment, fresh-genesis cut or multi-node drill was
run from agent work.

| Item | Fix | Tests / evidence |
|---|---|---|
| **1 and 4** vault release confirmation re-walked the whole ancestry and failed on pruned nodes or when the confirming beacon body was missing locally | `L0AnchorHandler.requireAnchorConfirmedOnReleaseBranch` now reads `ReferenceVerdicts.recordedOnBranch`: accepted is success, a recorded branch veto is a deterministic `BlockInvalidException`, and undecided is a retryable `MissingDependencyException`. The verdict is independent of this node's local confirming-beacon body. | `VaultReleaseAnchorConfirmDeterminismDbTest` (incompatible branch deferral, recorded veto, pruned confirming body, store read failure), existing `VaultReleaseCustodyTest` |
| **2** proof and certificate reads materialized the whole certificate table and had no request bound | `BridgeProofService` pages certificate rows (`CERTIFICATE_PAGE_SIZE = 4`, `MAX_CERTIFICATE_ROWS_PER_REQUEST = 256`), checks existence exactly and prunes saved certificates while retaining the furthest-advancing path from recent trusted states (cap 512, newest-512 fallback). `BlockStoreInterface.getPosStateByServicePrefixLimit` pushes `ORDER BY key LIMIT ?` into SQL. `DispatcherController` throttles bridge proof and update requests to one in flight per 250 ms and returns HTTP 429 inside the interval. | `BridgeCertificateRetentionTest`, `BridgeProofThrottleTest`, existing light-client and bridge proof tests |
| **3** L1 crosstangle conflict keys missed empty anchors, burn anchors and light-client updates, allowing branch replay | conflict keys cover all three forms. `L1CrosstangleHandler.rejectBranchReplay` uses `ReferenceVerdicts.branchConflictWinner` and `checkFull` passes the branch anchor explicitly. | `L1AnchorUpdateConflictKeyTest`, existing crosstangle lock and branch tests |
| **5** vault-paying outputs were not a policy boundary and a peg-in lock could carry arbitrary shape | `VaultSpendPolicy` exposes vault-output detection and allowance checks. `ServiceBaseCheck.enforceVaultSpendPolicy` rejects any output paying the vault unless a policy allows it. `BridgeVaultSpendPolicy` allows only a CROSSTANGLE `PegInInfo` lock with one input and one output, a 20-byte beneficiary, a positive `long`-representable amount, a non-empty chain id and the chain's genesis-fixed vault script. `L0AnchorHandler.validatePegInLockShape` enforces the same shape. | `BridgeVaultSpendPolicyTest`, `VaultSpendPolicyEnforcementTest`, existing vault spend and peg-in tests |
| **6** the anchor burn index was rebuilt by an unbounded scan on every request | `AnchorService` keeps a durable `anchor_burn_index` pos-state cursor with reorg checks, indexed burn candidates and proof reconstruction. L0 anchor fetch resumes from the smaller of the source chainlength and latest anchor height. | `BurnIndexIncrementalScanTest` (bootstrap then one-block incremental scan, durable cursor across restart), existing anchor and burn tests |
| **7** one vault configuration was shared by every destination chain | `BridgeConfiguration.vaults` adds an optional per-chain map (`vaultPubKeyHex`, `vaultPriKeyHex`, key lists, `vaultM` where 0 inherits the global threshold, operator URLs). An absent entry inherits the legacy global configuration. `BridgeService` resolves `VaultSettings` per chain and the co-located-key guard names the offending chain. | `PerChainVaultConfigTest`, existing bridge vault tests |

The two layer0 finality integration tests, `FinalitySurvivesRestartIT` and
`ReorgFinalityGuardIT`, were adapted to the chain-derived finality contract
introduced in `8d57339e8`. The persisted `ckpt_<epoch>` ledger is still asserted
after a restart through the in-memory checkpoint accessor, while consensus
finality assertions now seed a durable ancestry checkpoint snapshot and check
the chain-derived accessor. This removes the baseline test failures caused by
the older tests asserting that a node-local checkpoint map decided consensus
finality.

### Eleventh-pass verification

- `mvn -B -Pcontract verify` with PostgreSQL -> `BUILD SUCCESS` in 32:30.
  Test results: `bigt-ai-core` 548 (8 skipped), `bigt-ai-servercore` 1353 + 16,
  `bigt-ai-bridge` 236, `layer0-server` 255 (10 skipped) + 98 (1 skipped),
  `l1-order-server` 243 (8 skipped) + 3, `l1-payment-server` 4,
  `l1-social-server` 62, `bigt-ai-evm` 27, `l1-contract-server` 7. No failures
  or errors.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- No production deployment, fresh-genesis cut or multi-node drill was run from
  agent work.

## Twelfth pass (2026-12-26): review follow-up on `00536e228`

Baseline was `00536e228` ("fix(bridge): close 2026-12-26 review items 1-7").
No production deployment, fresh-genesis cut or multi-node drill was run from
agent work.

| Finding | Fix | Tests / evidence |
|---|---|---|
| **1** a failed L0 post stranded the accepted L1 self-anchor (L1 branch replay rejected the duplicate before delivery) | `AnchorService` records the saved self-anchor hash in durable pos-state `anchor_post_pending` until at least one L0 endpoint accepts it. A retry reposts that accepted block instead of building a duplicate; a failed delivery stops further anchor emission in the same pass. The pre-save branch precheck also looks up the accepted winner at the branch-view/nearest-beacon/light-client reward-head anchors, reposts already accepted burn anchors, and filters their burns from a fresh anchor. | `AnchorL0StateFailoverTest#failedL0PostIsRepostedOnRetryWithoutReplayingTheSelfAnchor` |
| **2** certificate retention dropped catch-up paths beyond 512 epochs | `BridgeProofService.pruneSavedCertificates` walks forward from every recent trusted state **and** from genesis-rooted links (epoch 0 with no incoming edge), retaining the full reachable path with no 512-hop cap; the newest-bounded fallback applies only when no usable path exists. | `BridgeCertificateRetentionTest#pruningKeepsTheUsablePathAndDeletesUnrelatedCertificates` (50,000 unrelated rows), `#catchUpBeyond512EpochsKeepsTheWholeGenesisPathEvenWithoutOwnBootstrap` (600 epochs), `#withoutAnyUsablePathPruningKeepsOnlyTheNewestBoundedRows` |
| **3** token-id case enabled replay-key bypass | `BridgeBurnInfo.isCanonicalTokenId`/`normalizeTokenId` are shared by L1/L0 burn conflict keys and burn identities in `AnchorService`; anchor burn validation requires a canonical lowercase token id, so a case variant cannot obtain a fresh replay key. | `L1AnchorUpdateConflictKeyTest#mixedCaseTokenIdCannotBypassTheBurnReplayKey` |
| **4** a temporary read error or missing body could permanently drop an indexed burn | `collectIndexedBurnCandidates` rethrows `isBlockConfirmed` read failures instead of deleting the entry; `scanIntoBurnIndex` throws on a missing block body or unreadable body so the cursor does not advance. | `BurnIndexIncrementalScanTest#confirmationReadErrorDefersAndKeepsTheIndexedBurn`, `#missingBlockBodyDefersWithoutAdvancingTheCursor` |
| **5** per-post work still depended on history | removed the stale-height full rescan (older heights are served from the index); replaced `getAllAnchors()` with a durable incremental `anchor_burn_committed` index (cursor, per-anchor burn identities, pending/confirmed tracking, one-row floor probe for out-of-order anchor rows). | `BurnIndexIncrementalScanTest#committedAnchorsAreIndexedIncrementallyAndNeverLoadedAllAtOnce`, existing burn-index tests |
| **6** global 429 slot starved other bridge callers and the client did not back off | `DispatcherController` throttles per `(reqCmd, caller)` with a bounded `ConcurrentHashMap` (1024 slots, idle/least-recent eviction); `BaseDispatcherController` exposes the request caller via a cleared `ThreadLocal`. `BridgeHttp` retries HTTP 429 up to 2 times with 100 ms exponential backoff inside the remaining deadline. | `BridgeProofThrottleTest` (per-caller isolation), `BridgeHttpTest#http429IsRetriedWithBackoffBeforeFailingOver` |
| **7** per-chain vaults were not wired into deployment | `prod.sh` forwards/preserves `BRIDGE_VAULTS_<CHAIN>_<FIELD>` settings and maps per-host `BRIDGE_VAULTS_<CHAIN>_OPERATOR_PRIKEYS` CSV to that chain's key list; `BridgeService` resolves map keys case-insensitively (Spring lowercases env-bound map keys, chain ids include uppercase `SOCIAL`); `reset.md` documents the settings. | `PerChainVaultConfigTest#envLowercasedPerChainMapResolvesTwoChainCustody`, `#twoChainsSignAndCombineReleasesWithTheirOwnCustodyKeys` |
| **8** missing acceptance tests | added the scale/read/wiring tests above: constant store reads (100 vs 10,000 beacons), 50,000-row retention and >512-epoch catch-up, reorg + proof building + deferred read errors in the burn index, 429 retry, per-caller throttle and two-chain release signing. | `ReferenceSummaryConstantReadsTest#storeReadsAreConstantBetweenHundredAndTenThousandBeacons`, plus tests above |

The adapted `FinalitySurvivesRestartIT` and `ReorgFinalityGuardIT` from
`00536e228` were re-read: the restart/reorg assertions remain, the chain-derived
finality accessor is asserted directly, and the temporary `slotsPerEpoch(1L)`
fixture is restored in `finally` / `@AfterEach`.

Finding 3 adds a bridge consensus validation rule (canonical lowercase burn
token ids) on top of the normalized replay keys. As with items 3-5 of the
eleventh pass, it requires explicit operator approval and the shared
same-image/fresh-genesis rollout before any production cut; no production
change was made from agent work.

### Twelfth-pass verification

- `mvn -q -o -pl bigt-ai-bridge test` -> 247 tests, 0 failures, 0 errors.
- `mvn -q -o -pl bigt-ai-servercore test -Dtest='ReferenceSummaryConstantReadsTest,DispatcherErrorSanitizationTest'` -> 3 tests, 0 failures.
- `mvn -q -o -pl layer0-server test -Dtest='BridgeProofThrottleTest'` -> 4 tests, 0 failures.
- `mvn -q -o -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`; `git diff --check` -> clean.
- Full `mvn -B -Pcontract verify` ran core, servercore (12:18) and bridge as
  `SUCCESS`; `layer0-server` then failed on two pre-existing `BridgeServiceTest`
  fixtures that used an over-long PQ public key as a stand-in token id, which the
  new canonical token-id rule correctly rejects. Those fixtures now use canonical
  token ids. `mvn -B -Pcontract verify -rf :layer0-server` passed `layer0-server`
  (256 tests), `l1-order-server` and `l1-payment-server`; `l1-social-server` hit
  an unrelated flaky `UserdataL1Test.testSaveUserDataWithECKey` NPE once and
  passed on rerun (3 tests); `bigt-ai-evm` (27) and `l1-contract-server` (7)
  passed.

## Thirteenth pass (2026-12-26): C1-C3 review

Baseline was `a55fb3cfa` (twelfth pass). No production deployment,
fresh-genesis cut or multi-node drill was run from agent work.

| Finding | Status | Fix / evidence |
|---|---|---|
| **C2** hostile or dropped L1 anchor blocked withdrawals | fixed (Phase 1, L1 producer only) | Light-client `AnchorService` skips saving self-anchors on L1, skips the L1 branch-winner/repost precheck and never writes or trusts `anchor_post_pending`; each pass rebuilds from fresh L0 state and posts every plan to each L0 endpoint until the burn is `VERIFIED`. Legacy pending rows are retired. Tests: `AnchorLightClientRebuildTest` (hostile confirmed L1 anchor not reposted; HTTP 200 then drop retried with a fresh block still carrying the burn; lying + honest endpoint), updated `AnchorL0StateFailoverTest`. |
| **C2/C3 reset guard** | fixed (Phase 2 scripts/docs, no consensus change) | `helper/prod/prod-order.sh`, `prod-order-reset.sh` and `prod-social.sh` refuse an L1-only reset before any container, database or topic work (a coordinated L0+L1 cut acknowledges with `ORDER_RESET_WITH_L0=true` / `SOCIAL_RESET_WITH_L0=true`); `reset-order.md` and `reset.md` require L0+ORDER to be re-cut together and warn against changing L0's stored L1 bootstrap on a running chain. |
| **C1** carried/consumed locks mint again; carried BIG cannot burn | fixed in `6034664f3`, verified here | Consensus-committed lock list at L1 genesis (`BridgeGenesisLock`, `BIGT_AI_GENESIS_L1_BRIDGE_LOCKS`), mint rejection, one exact carried burn, non-BIG lock guard and previous-list merge. Tests: `BridgeGenesisLockGenesisTest`, `C1GenesisLockConsensusTest`. |
| **C3** changing L1 bootstrap on a running L0 forks/rejects anchors | fixed in `8545fb761`, verified here | L0/L1 startup refusal for changed bootstrap; per-generation replay (Phase 4) remains approval-gated and not implemented; L1-only resets stay refused. Tests: `BridgeBootstrapStartupTest` (8). |

### Thirteenth-pass verification

- `mvn -o -q -pl bigt-ai-bridge test` -> all bridge tests pass (including the
  3 new `AnchorLightClientRebuildTest` cases and the 7 `AnchorL0StateFailoverTest`
  cases).
- Mutation check: reverting only `AnchorService.java` to the twelfth-pass
  version fails 5 of those 10 tests (hostile anchor reposted, dropped anchor not
  rebuilt, and L1 self-anchors saved); restoring the fix makes them pass.
- `bash -n` on the three edited scripts -> OK; running each reset command exits
  non-zero with the guard message before any side effect.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`; `git diff --check`
  -> clean.
- Full `mvn -q -DskipTests package` and `mvn -q -Pcontract -DskipTests package`
  -> exit 0.
- PostgreSQL was not available in the thirteenth-pass environment, so
  `mvn -B -Pcontract verify` was not run there; the bridge suite ran against
  the unit/fixture stores. See the fourteenth-pass verification below for the
  current recorded results.

## Fourteenth pass (2026-12-26): outstanding findings 1-7 closed

Final implementation commit: `042508080` (`fix(bridge): close fourteenth-pass
review findings 1-7`). No production deployment, fresh-genesis cut or
multi-node drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1** stale bootstrap pinned by a coordinated reset | `prod.sh reset` refuses a non-empty `BRIDGE_BOOTSTRAP_STATES` before destructive work; a fresh L0 starts empty and receives L1 specs after the L1 cuts. `reset.md` (section 1 and coordinated sequence) and `reset-order.md` record the old hash and unset the stale variable. |
| **2** ORDER re-cut check used `BRIDGE_BOOTSTRAP_STATES` as the old spec | `ORDER_PREVIOUS_L0_GENESIS` (or the live container) supplies the old hash; `l0_live_bootstrap_spec` reads L0's live `0:<hash>:<set>` and `cmd_reset` refuses while its hash equals the old one, then passes exactly that fresh spec to the fresh ORDER nodes. |
| **3** missing/partial bootstrap bypassed the guard; missing bootstrap rejected valid mints | `assertStoredBootstrapMatches` scans persisted `bridge_light_client` keys and refuses a stored source chain with no configured bootstrap (empty or partial specs); `prod.sh`/`prod-order.sh`/`prod-social.sh` inherit `BRIDGE_BOOTSTRAP_STATES` from the live container (then a peer) on restart; `branchStatesInternal` throws `MissingDependencyException` so validation defers. Tests: `BridgeBootstrapStartupTest` (8) and `L1CrosstangleLightClientProofTest` (5, missing-bootstrap valid mint defers). |
| **4** unsound `ORDER_L0_COLLATERAL_PRESERVED` and incomplete lock list | override removed from `prod-order.sh`, `prod-order-reset.sh` and docs; coordinated resets require `ORDER_RESET_KEEP_BIG=0`. `snapshot_big` merges the prior staged genesis lock list with current `vault` rows and confirmed burns, and refuses non-BIG carried locks unless `ORDER_RESET_TOKENS_CARRIED=true` (set by `prod-order-reset.sh` after token snapshot). |
| **5** SOCIAL reset guard was only an assertion | `prod-social.sh reset` reads L0's live spec, compares its genesis hash with `SOCIAL_PREVIOUS_L0_GENESIS` (or live container), refuses an unchanged L0, then passes the fresh `L0=<spec>`. |
| **6** verification record contradicted the implementation | thirteenth-pass C1/C3 status and PostgreSQL note corrected above; this section records the current commit, commands, counts, mutations and approval basis. |
| **7** `reset-order.md` mixed coordinated and legacy procedures | rewrote into a coordinated section and a separate legacy carry-over/token-recreation section; coordinated sequence has no untaken snapshot or optional carryover, and `big-report` is required only for legacy carry-over. |

### Verification (this pass)

- `mvn -q -DskipTests install` -> exit 0 (full reactor, all modules).
- `mvn -q -pl bigt-ai-bridge test` -> **265 tests, 0 failures, 0 errors,
  0 skipped** (includes `BridgeBootstrapStartupTest` 8 and
  `L1CrosstangleLightClientProofTest` 5).
- `mvn -q -Pcontract -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh` and
  `prod-order-reset.sh` -> OK; `git diff --check` -> clean.
- Script guards run before any destructive side effect:
  - `prod-order.sh reset --yes` (L1-only), `prod-social.sh reset --yes`, and
    `prod.sh reset --yes` -> exit 1 with the guard message.
  - `L0_RESET_WITH_L1=true BRIDGE_BOOTSTRAP_STATES=... prod.sh reset --yes`
    -> exit 1, stale bootstrap refused.
  - `ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=1` with and without the
    removed `ORDER_L0_COLLATERAL_PRESERVED=true` -> exit 1.
  - `prod-order-reset.sh reset --yes` with `ORDER_RESET_WITH_L0=true` -> exit 1
    (carry-over + L0 re-cut refused unconditionally).
  - `prod-order.sh` and `prod-social.sh` coordinated resets against a fake L0
    endpoint serving the old genesis -> exit 1 with the old-genesis refusal.
- Lock-list merge awk program exercised on a synthetic fixture: prior carried
  lock kept, prior consumed lock kept, prior carried lock with a new burn
  marker became consumed, a new vault lock was added, and a non-BIG carried
  lock was detected for the carry check.
- Mutation checks:
  - reverting the missing-bootstrap `MissingDependencyException` makes
    `BridgeBootstrapStartupTest#missingBootstrapDefersBranchReplayInsteadOfPermanentlyFailing`
    and `L1CrosstangleLightClientProofTest#validLightClientProofAuthorizesIssuanceAndTamperingFails`
    fail (observed reports);
  - disabling the stored-chain/config scan makes
    `missingBootstrapForStoredSnapshotIsRefused` and
    `partlyMissingBootstrapForStoredMarkerIsRefused` fail.

### Approval record and remaining gaps

- **Owner approval:** the 2026-12-26 operator instruction for this working-tree
  session directed implementing the goal and addressing every outstanding
  review finding (including the already-committed C1/C3 implementation). No
  production deployment was authorised or performed. The fresh-genesis cut
  and the deployed-stack drill remain operator work under `AGENTS.md`.
- **Not run (environment gap):** PostgreSQL is not available in this
  environment (`psql`/`pg_isready` absent, `DB_HOSTNAME`/`DB_PORT` unset), so
  `mvn -B -Pcontract verify` and PostgreSQL-backed ITs were not run. Only the
  bridge module suite plus compile/package, layer-dependency guard, script
  syntax and script guard checks were verified here.
- **Finding 8 owner actions (open):** Phase 4 per-generation bootstrap replay
  bound to the L1 genesis hash remains approval-gated and unimplemented; L1-only
  resets remain refused. `RemoteBridgeDrillIT` with the C2 attack must still be
  run on a deployed stack before the bridge opens.

## Fifteenth pass (2026-12-26): latest review findings 1-7 addressed

Baseline: `29708f3a9` plus the fifteenth-pass working tree (no production
deployment, fresh-genesis cut or multi-node drill was run from agent work).

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1** SOCIAL/L0 reset lost bridge config or dropped a fresh L0 spec | `prod-social.sh`, `prod-order.sh` and `prod.sh` capture and validate each live node's full configuration before `cmd_down` (API key, DB password, vault + per-chain/per-node custody keys, issuance pair, trusted L0 source, notifier, validator key/keystore staged to the host path; the weak-subjectivity checkpoint is deliberately not carried into a fresh genesis, corrected in the sixteenth pass). All three refuse a missing bridge vault configuration before any container, database or topic work. `BRIDGE_BOOTSTRAP_STATES` is forwarded by `start_one` whether or not a vault is configured (social and order moved out of the `bridge_env` conditional; social appends rather than overwriting the L1 genesis bootstrap env). `reset.md` now says never to run `down` first and lists the required exports per script. Fixture: `helper/prod/reset-guards-test.sh` (capture for all three, missing-vault refusal before `cmd_down` for all three, bootstrap forwarding without a vault for social/order). |
| **2** unknown-chain anchors became `MissingCalculation` | `AnchorService.requireKnownBridgeSourceChain` rejects any chain absent from the genesis-fixed `getBridgeVaultScripts()` map with `BlockInvalidException` before branch-state replay, SPV and position checks; a known chain whose bootstrap is missing still defers. Tests: `L0AnchorUnknownChainTest` (unknown `Invalid`, known missing bootstrap `MissingCalculation`) plus the existing anchor suites. |
| **3** supported ORDER reset failed on any unburned non-BIG lock | `snapshot_big` now applies the non-BIG refusal only when a carry-over will happen (`ORDER_RESET_KEEP_BIG=1` **and** `ORDER_RESET_CARRYOVER=1`); `ORDER_RESET_KEEP_BIG=0` succeeds. Also fixed the lock-list header redirect that wrote `outpoint,amount,token,status` to stdout and made the awk row count skip the first lock. Fixture: `reset-guards-test.sh` KEEP_BIG=0 with a non-BIG lock (header + row verified) and carry-over refusal/tokens-carried override. |
| **4** documented legacy reset could not run | `prod-order-reset.sh reset` (including `--dry-run`) exits immediately with a retired message before snapshot/preflight/chain work; dead `ORDER_RESET_WITH_L0`/`DRY_RUN` code removed. `prod-order.sh` removed unreachable carry-over branches from `cmd_reset`, refuses `ORDER_RESET_KEEP_BIG=1` unconditionally, and help says legacy modes are retired. `reset-order.md` replaces the legacy procedure with retirement text and keeps `snapshot`/`carryover`/`verify` read-only diagnostics. Fixture covers immediate refusal and no snapshot directory. |
| **5** required verification missing; SQL scan unproven | Added `BridgeBootstrapStartupDbTest` on real PostgreSQL (empty-prefix `pos_state` scan proves stored-current + missing config is refused and configured bootstrap passes). Full `mvn -B -Pcontract verify` passed against PostgreSQL 16.4 with `DB_NAME=layer0` (CI parity); counts below. |
| **6** documentation claims | `reset.md` §3a now states the node checks only its configured value against persisted state and cannot see the live container; the scripts inherit/export the value. Approval status for the L0 startup check and C1 genesis change is recorded separately below instead of implied by a general instruction. |
| **7** open owner actions | Phase 4 per-generation bootstrap replay remains unimplemented/approval-gated and L1-only resets remain refused. Deployed-stack `RemoteBridgeDrillIT` with the C2 attack remains an operator gate before opening the bridge. |

### Verification (this pass)

- `mvn -q -DskipTests package` -> exit 0.
- `mvn -q -Pcontract -DskipTests package` -> exit 0.
- `mvn -B -Pcontract verify` with PostgreSQL 16.4
  (`DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234
  DB_NAME=layer0`) -> **BUILD SUCCESS**, 30:47 min. Counts from the surefire
  and failsafe XML reports:
  - bigt-ai-core: 555 tests, 0 failures, 0 errors, 8 skipped
  - bigt-ai-servercore: 1370 tests, 0 failures, 0 errors, 0 skipped
  - bigt-ai-bridge: 267 tests, 0 failures, 0 errors, 0 skipped
    (`BridgeBootstrapStartupDbTest` 2/2; `AnchorServiceLightClientValidationTest`
    2/2; `AnchorServiceBranchStateTest` 3/3)
  - layer0-server: 360 tests, 0 failures, 0 errors, 11 skipped
    (`L0AnchorUnknownChainTest` 2/2)
  - l1-order-server: 246 tests, 0 failures, 0 errors, 8 skipped
  - l1-payment-server: 4 tests, 0 failures, 0 errors, 0 skipped
  - l1-social-server: 62 tests, 0 failures, 0 errors, 0 skipped
  - bigt-ai-evm: 27 tests, 0 failures, 0 errors, 0 skipped
  - l1-contract-server: 7 tests, 0 failures, 0 errors, 0 skipped
  - **Total: 2898 tests, 0 failures, 0 errors, 27 skipped.**
  - Note: a first invocation failed in `layer0-server` because the local
    PostgreSQL had no `layer0` database (CI creates it via `POSTGRES_DB`);
    after creating `layer0` the full reactor passed. No code change was made
    for that setup.
- `helper/prod/reset-guards-test.sh` -> **11 passed, 0 failed**.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh`,
  `prod-order-reset.sh` and `reset-guards-test.sh` -> OK;
  `git diff --check` -> clean.
- Mutation check: disabling `requireKnownBridgeSourceChain` makes
  `L0AnchorUnknownChainTest#unknownChainAnchorIsInvalidNotADeferral` fail with
  `expected: <Invalid> but was: <MissingCalculation>`; restoring the guard
  makes the test pass.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained in
  the working tree. The owner instruction for this session directed
  implementing the plan and addressing every outstanding review finding; it
  did not contain a separate item-specific approval line for this check, and
  no production deployment or fresh-genesis cut was authorised or performed.
- **C1 genesis-committed lock list (Phase 3):** implemented in the prior
  thirteenth-pass commit and retained. The owner instruction likewise
  directed addressing every finding but did not contain a separate
  item-specific approval line; no fresh-genesis cut was run.
- **Phase 4 (per-L1-generation bootstrap replay):** no approval recorded; not
  implemented. L1-only resets remain refused in `prod-order.sh`,
  `prod-social.sh`, `prod-order-reset.sh` and `reset-order.md`. Owner decision
  needed if L1-only resets should ever be supported; otherwise the Phase 2
  guards remain the supported path.
- **Deployed-stack bridge drill (finding 7):** `RemoteBridgeDrillIT` with the
  C2 attack has not been run on a deployed stack and remains required before
  opening the bridge.

## Sixteenth pass (2026-12-26): latest review findings 1-5 addressed

Baseline: `3f020116c` plus the sixteenth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.
This pass changed shell reset scripts, their fixtures and runbooks only; the
Java tree was not modified.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1** L0 reset aborted after dropping every database (`pk` unset under `set -u`; undefined `ssh_run`) | `prod.sh start_one` now declares `local pk=""` and uses `remote` for the host-staged keystore probe. Fixture: `t_prod_start_one_keystore_no_hex` (keystore on the host, no hex key, `PKEYS=()`); reverting either change makes it fail. |
| **2** L0 reset carried the old chain's weak-subjectivity pin into the fresh genesis | `prod.sh reset` refuses an exported `POS_WEAKSUBJECTIVITYCHECKPOINT` before any destructive step and `capture_live_node_config` no longer captures the live pin. Fixtures: `t_prod_reset_refuses_wsc` and the capture fixture now expects an empty `wsc`. `reset.md` lists the pin as unset for a coordinated reset and explains why. |
| **3** Documented SOCIAL reset deployed the stale `0.6.87` default image | `prod-social.sh` requires an explicit `IMAGE_TAG` for `up`/`up-one`/`reset` (no default) and pulls it on every host before `cmd_down`; `cmd_up` and `start_one` reuse that pull (one pull per host, not one global pull), and a later registry failure falls back to the cached pinned tag only when present. Fixtures: `t_social_reset_requires_image_tag`, `t_social_pull_before_down`, `t_order_social_cached_image_fallback` and `t_order_social_start_one_reuses_image`. `reset.md` and `reset-order.md` add `IMAGE_TAG` to the SOCIAL reset commands. |
| **4** SOCIAL reset lost a non-default DB password passed as `--db.password` | `start_one` forwards `-e DB_PASSWORD` (no `--db.password` CLI argument); `capture_live_node_config` recovers the live env or legacy `--db.password=...` argument and refuses an unreadable live container before `cmd_down` unless `DB_PASSWORD` was exported. Fixtures: `t_social_start_one_db_password_env`, `t_social_capture_db_password_from_args`, `t_social_missing_db_password_refused`, plus the capture fixture's `DB_PASSWORD` env case. This also makes the fifteenth-pass SOCIAL DB-password capture claim true. |
| **5** SOCIAL reset accepted a missing API key | `cmd_reset` checks `SERVER_APIKEY` per node on Mainnet before `cmd_down` (`ALLOW_NO_APIKEY=true` opt-out), like L0/ORDER. Fixture: `t_social_missing_api_key_refused`. |

### Verification (this pass)

- `helper/prod/reset-guards-test.sh` -> **19 passed, 0 failed** (8 new
  fixtures covering findings 1-5).
- Mutation checks (temporary copies; each reverted fix makes its fixture fail):
  - reverting `pk=""`/`remote` in `prod.sh start_one` -> `t_prod_start_one_keystore_no_hex` fails;
  - re-enabling the weak-subjectivity capture and removing the reset refusal ->
    `t_prod_capture` / `t_prod_reset_refuses_wsc` fail;
  - restoring the `0.6.87` default and removing the pre-`cmd_down` pull ->
    `t_social_reset_requires_image_tag` / `t_social_pull_before_down` fail;
  - restoring `--db.password` CLI forwarding, removing DB capture, or removing
    the unreadable-password refusal -> the three finding-4 fixtures fail;
  - removing the API-key gate -> `t_social_missing_api_key_refused` fails.
- `bash -n` on `prod.sh`, `prod-social.sh` and `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -q -DskipTests package` -> exit 0.
- **Not run (environment gap):** PostgreSQL is not available in this
  environment (`psql`/`pg_isready` absent, `DB_HOSTNAME`/`DB_PORT` unset), so
  `mvn -B -Pcontract verify` and PostgreSQL-backed ITs were not rerun. The
  fifteenth-pass full PostgreSQL run (2898 tests, 0 failures, 27 skipped) is
  still the last full-suite record; no Java code changed since it.

### Approval record and remaining gaps

- No separate item-specific approval was given in this session beyond the
  owner instruction to implement the plan and address every outstanding review
  finding; no production deployment or fresh-genesis cut was performed.
- **Phase 4 (per-L1-generation bootstrap replay):** still unimplemented and
  approval-gated; L1-only resets remain refused.
- **Deployed-stack bridge drill (finding 7):** `RemoteBridgeDrillIT` with the
  C2 attack has not been run on a deployed stack and remains required before
  opening the bridge.

## Seventeenth pass (2026-12-26): latest review findings 1-5 addressed

Baseline: `144c531f6` plus the seventeenth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

| Finding | Fix / evidence |
|---|---|
| **1** L0/ORDER reset ran fatal image, quorum, genesis and Kafka checks only after dropping databases | `prod.sh reset` now runs `check_quorum_layout`, `check_genesis_agreement`, `pull_all` and `kafka_purge_preflight` before `cmd_down`; `prod-order.sh reset` runs `pull_image`, `check_quorum_layout` and `kafka_purge_preflight` before `cmd_down`. Both set checked/pulled flags so the post-reset `cmd_up` skips duplicate checks and pulls. Fixtures assert the preflight trace order and that an injected quorum/genesis/pull/Kafka failure leaves `cmd_down`/drop/up untouched; L0 also asserts a missing IMAGE_TAG and missing Kafka helper are refused before `cmd_down`. |
| **2** `genesis5.sh` silently derived `IMAGE_TAG` from `KEYTOOL_IMAGE` | The derivation is removed: `up`, `up-one` and `reset` (including `all reset`) require an explicit `IMAGE_TAG` and fail before materializing keys or touching a chain. Fixtures run all three forms with `KEYTOOL_IMAGE` set and no `IMAGE_TAG`. `prod.md`'s SOCIAL `up` example now pins `IMAGE_TAG=0.6.20`. |
| **3** `RemoteBridgeDrillIT` lacked the C2 attack | The drill now pauses L0 at the burn, builds a hostile L1 CROSSTANGLE self-anchor whose certificate chain starts at an untrusted checkpoint and carries the same burn (via the new read-only L1 `getBridgeProof` parity endpoint), confirms it on L1, resumes L0, and asserts a different signed anchor reaches L0 and the burn is released once. `verifyRelease` rejects a second credit and the accepted-anchor count must be one. |
| **4** L0/ORDER `capture_live_node_config` did not refuse an unreadable live DB password | Both scripts now track `DB_PASSWORD_EXPLICIT`, reuse the shared `live_db_password` helper (env or legacy `--db.password` argument), and refuse an unreadable live container before `cmd_down`. Fixtures cover both scripts. |
| **5** SOCIAL/ORDER still pulled from the registry inside `start_one` after reset | `ensure_image` asks the registry and falls back to the cached pinned tag only when present; reset pulls once per host before `cmd_down`, `cmd_up`/`start_one` reuse that pull, and `start_one` skips the duplicate pull when the flag is set (L0 too). Fixtures cover cached fallback, no-cache failure, and the single reused pull for ORDER and SOCIAL. Runbooks/README now describe one pull per host rather than one global pull. |

### Verification (this pass)

- `helper/prod/reset-guards-test.sh` -> **41 passed, 0 failed** (22 new fixtures).
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh`,
  `validators/genesis5.sh` and `reset-guards-test.sh` -> OK.
- `mvn -q -DskipTests package` -> exit 0 (including the modified
  `OrderMatchDispatcherController` and `RemoteBridgeDrillIT` test compilation).
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`;
  `git diff --check` -> clean.
- **Not run (environment gap):** PostgreSQL-backed `mvn -B verify` and the
  opt-in `RemoteBridgeDrillIT` against a real L0/L1 stack were not run here.
  The deployed-stack C2 drill remains the operator gate before opening the
  bridge.

## Eighteenth pass (2026-12-26): latest review findings 1-5 addressed

Baseline: `82d27ebaf` plus the eighteenth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

| Finding | Fix / evidence |
|---|---|
| **1** `RemoteBridgeDrillIT` asserted a signer signature on an unsigned light-client anchor and did not prove the hostile anchor was untrusted | Removed the signature assertion; the accepted anchor is identified by its certificate chain starting at a checkpoint in L0's trusted state list (`getBridgeStates`) and containing the anchor's finality link. The C2 hostile anchor now also asserts `anchorEpoch > L0 trusted epoch` before the hostile chain is built. |
| **2** `prod.sh` genesis preflight overwrote the live mounted `/data/l0-genesis.csv` before the reset committed | Split `validate_genesis_local` (local file + `GENESIS_EXPECTED_SHA256` only, no host writes) from `stage_genesis_agreement` (copy + identical-checksum scan). `cmd_reset` validates locally before `pull_all`/`kafka_purge_preflight` and stages only after `cmd_down` and before any database drop. `check_genesis_agreement` for rolling upgrades keeps both steps. Fixtures cover stage-after-down, a stage failure leaving databases/topics untouched, a failed image pull leaving the remote CSV unchanged, and a local checksum mismatch refused before any host work. |
| **3** fatal checks still ran after databases were dropped | SOCIAL now implements `kafka_purge_preflight` before `cmd_down` and honors `RUN_KAFKA=false` with `ALLOW_KAFKA_PURGE_SKIP=true` in the reset; ORDER validates configured keystore/password files before `cmd_down` (and `node_has_validator_key`/resync no longer trust missing paths); all three reset scripts run `upgrade_order_preflight` and `notify_preflight` (missing `NOTIFY_HMAC_KEY_FILE`, short key under `NOTIFY_REQUIRE_SIGNATURE=true`) before `cmd_down`. Fixtures cover every case and assert no container/database work on refusal. |
| **4** drill returned at the first balance/supply match and could miss a second release | `verifyRelease` now waits for two further L0 finalized epochs and rechecks the wallet balance bound, vault collateral stability, and the count of confirmed `VaultReleaseInfo` transactions for the `vaultRef` (scanned from the pre-lock chainlength). `verifyWrappedSupplyMatchesVault` likewise waits for further finality and requires supply and vault collateral to stay equal and unchanged. |
| **5** corrected SOCIAL documentation example pinned `0.6.20` and a two-entry `PG_CONTAINERS` | `prod.md` now uses `IMAGE_TAG=<version>` (example `0.6.126`), removes the two-entry `PG_CONTAINERS` override, and documents the default per-host `PG_CONTAINER_MAP` plus the full-list `PG_CONTAINERS` requirement. |

### Verification (this pass)

- `helper/prod/reset-guards-test.sh` -> **58 passed, 0 failed** (17 new
  fixtures: genesis staging/checksum, SOCIAL Kafka preflight/opt-out/helper,
  ORDER keystore/password, and UPGRADE_ORDER/notifier preflights in all three
  reset scripts).
- `mvn -B -Pcontract verify` with PostgreSQL (`DB_HOSTNAME=localhost
  DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234`) -> **BUILD SUCCESS**,
  32:26 min:
  - bigt-ai-core: 555 tests, 0 failures, 0 errors, 8 skipped
  - bigt-ai-servercore: 1370 tests, 0 failures, 0 errors, 0 skipped
  - bigt-ai-bridge: 267 tests, 0 failures, 0 errors, 0 skipped
  - layer0-server: 360 tests, 0 failures, 0 errors, 10 skipped
  - l1-order-server: 246 tests, 0 failures, 0 errors, 8 skipped
  - l1-payment-server: 4 tests, 0 failures, 0 errors, 0 skipped
  - l1-social-server: 62 tests, 0 failures, 0 errors, 0 skipped
  - bigt-ai-evm: 27 tests, 0 failures, 0 errors, 0 skipped
  - l1-contract-server: 7 tests, 0 failures, 0 errors, 0 skipped
  - **Total: 2898 tests, 0 failures, 0 errors, 26 skipped.**
- `mvn -q -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh` and
  `reset-guards-test.sh` -> OK; `git diff --check` -> clean.
- **Not run (operator gate):** `RemoteBridgeDrillIT` with the C2 attack still
  requires a deployed L0/L1 stack; no production deployment or fresh-genesis
  cut was performed.

### Approval record and remaining gaps

- No separate item-specific approval was given in this session beyond the
  owner instruction to implement the plan and address every outstanding review
  finding; no production deployment or fresh-genesis cut was performed.
- **Phase 4 (per-L1-generation bootstrap replay):** still unimplemented and
  approval-gated; L1-only resets remain refused.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  remains required before opening the bridge.

## Nineteenth pass (2026-12-26): latest review findings 1-3 addressed

Baseline: `f1d0c5dcd` plus the nineteenth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1** L0 reset skipped the Kafka purge with `RUN_KAFKA=false` without the required opt-out | `prod.sh kafka_purge_preflight` now refuses `RUN_KAFKA=false` unless `ALLOW_KAFKA_PURGE_SKIP=true` (logs a warning when explicitly opted out) and still requires an executable helper when `RUN_KAFKA=true`, matching ORDER/SOCIAL. `reset.md` documents the explicit opt-out and the replay risk instead of saying `RUN_KAFKA=false` alone is enough. Fixture `t_prod_kafka_preflight_before_down` covers refusal before `cmd_down`/staging/database/topic work and success with the opt-out; reverting the guard makes both new cases fail. |
| **2** drill `confirmedReleaseCount` counted unconfirmed/orphaned blocks and hid duplicate deterministic releases | It now counts distinct containing block hashes for matching `VaultReleaseInfo` transactions and keeps only blocks that `searchBlockByBlockHashs` reports `confirmed`. Two confirmed blocks carrying the same deterministic release transaction now count as two; an unconfirmed or orphaned containing block counts zero. |
| **3** release-gate items | No code change was possible for the open owner/operator items here. The deployed-stack `RemoteBridgeDrillIT` with the C2 attack remains unrun (no Docker daemon available; no PostgreSQL); item-specific owner approval for the L0 startup bootstrap check and C1 genesis lock list remains unrecorded; Phase 4 per-generation bootstrap replay remains approval-gated and unimplemented, with L1-only resets still refused. |

### Verification (this pass)

- `helper/prod/reset-guards-test.sh` -> **60 passed, 0 failed** (2 new L0
  fixtures).
- Mutation check: restoring the baseline `prod.sh` preflight made both new L0
  cases fail (refusal returned rc 0 with no guard; opt-out case lacked the
  warning), and restoring the fix made all 60 pass.
- `mvn -q -DskipTests package` -> exit 0 (includes compiling the edited
  `RemoteBridgeDrillIT`).
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `bash -n` on `prod.sh` and `reset-guards-test.sh` -> OK;
  `git diff --check` -> clean.
- **Not run (environment gap):** PostgreSQL is unavailable (`psql`/
  `pg_isready` absent, `DB_HOSTNAME`/`DB_PORT` unset), so
  `mvn -B -Pcontract verify` and PostgreSQL-backed ITs were not run.
  Docker is unavailable (`/var/run/docker.sock` absent), so the opt-in
  `RemoteBridgeDrillIT` was not run against a deployed stack.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented in the earlier
  working tree and retained; no item-specific owner approval line has been
  recorded for it.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded for it.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge.

## Twentieth pass (2026-12-26): latest review findings 1-3 addressed

Baseline: `68b8217e9` plus the twentieth-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1 (medium)** all three resets checked PostgreSQL only after the old chain was stopped | `prod.sh`, `prod-order.sh` and `prod-social.sh` now define `reset_pg_preflight`: on every host it resolves the postgres container, verifies the container is running, and verifies `docker exec <pgc> psql -U <DB_USERNAME> -d postgres -tAc 'SELECT 1'` returns `1`, all before `cmd_down`. A stopped, renamed or unreachable postgres on a later host now refuses the reset before any node is stopped or any database is dropped. `prod-order.sh pg_container_of` sends its pinned-postgres "not running" log line to stderr so command substitution cannot mistake it for a container name. `reset.md` and `reset-order.md` document the preflight. Fixtures: L0/ORDER/SOCIAL `container_down` and `psql_rejected` on the second host assert no `down`, `stage` or `drop`; `t_order_pg_container_log_stderr` asserts an empty stdout and the message on stderr. |
| **2 (low)** drill contradicted its own documentation about pausing L0 | Confirmed by code reading: `BlockBatchService` and `BlockSaveService.batchBlocks`/`batchBlocksFromMempool` never consult L0 or the bridge light-client state; `L1CrosstangleHandler.validateBurnAgainstIssuedLock` reads only the L1 branch store; `ValidatorDutyService.signBridgeCheckpoint` derives L1 vote sidecars from L1's own boundary, not L0. An L1 burn therefore batches and confirms from L1's own chain state while L0 is paused. Corrected the stale statement in `RemoteBridgeDrillIT` (`BURN_TIMEOUT_SEC` comment) and `plan/verification/2026-12-24-bridge-review/README.md`; this remains code-reading evidence, not a deployed pause run. |
| **3 (release gate)** bridge goal still not proven or fully approved | No code change was possible for the open owner/operator items. See "Approval record and remaining gaps" below. |

### Verification (this pass)

- `helper/prod/reset-guards-test.sh` -> **67 passed, 0 failed** (7 new
  fixtures: L0/ORDER/SOCIAL second-host postgres down and psql rejected, plus
  ORDER's stderr log fixture).
- Mutation check in a scratch copy: removing the three `reset_pg_preflight`
  calls and restoring the ORDER stdout log made all 7 new fixtures fail while
  the other 60 passed; restoring the fixes made all 67 pass.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh` and
  `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -q -DskipTests package` -> exit 0.
- Targeted L1 bridge tests -> exit 0:
  `L1BridgeBurnValidationTest` 18 tests, `BlockSaveServiceBatchShapeTest`
  9 tests, 0 failures.
- **Not run (environment gap):** PostgreSQL is unavailable (`psql`/
  `pg_isready` absent, `DB_HOSTNAME`/`DB_PORT` unset), so
  `mvn -B -Pcontract verify` and PostgreSQL-backed ITs were not run.
  Docker is unavailable (`/var/run/docker.sock` absent), so the opt-in
  `RemoteBridgeDrillIT` was not run against a deployed stack.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.

## Twenty-first pass (2026-12-26): latest review findings 1-3 addressed

Baseline: `fa3c0a433` plus the twenty-first-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1 (medium)** all three resets discovered an unreachable Kafka broker only after dropping the databases | `prod-kafka.sh` now has a read-only `check` command (`first_reachable_broker` / `cmd_check`) that probes brokers with `kafka-topics --list` only and fails when none answers. `prod.sh`, `prod-order.sh` and `prod-social.sh` `kafka_purge_preflight` call it after the executable-helper check and before `cmd_down`, with the same environment as the purge (`KAFKA_CHAINS`, `SSH_OPTS`, `SSH_USER`; L0's purge call now passes the SSH environment too). `reset.md` and `reset-order.md` document the broker check. Fixtures: L0/ORDER/SOCIAL resets with an executable helper whose `check` fails assert rc=1, no `down`/`stage`/`drop`/`up`, and that `check` ran with the chain list; `t_prod_kafka_check_command` covers the helper's success/failure and asserts no `--delete`/`--create`/`--alter` call. |
| **2 (low)** SOCIAL PostgreSQL preflight could start or auto-create a stopped/missing container | SOCIAL now has `pg_running_container_of`, a read-only lookup used by `reset_pg_preflight`: it never runs `docker start` and never calls `create_pg`/`docker run` (`PG_AUTOCREATE` stays for deploy, not preflight). A stopped or missing pinned server is refused with `no running postgres container found`. Fixtures `t_social_pg_preflight_readonly` cover stopped and missing containers, enable `PG_AUTOCREATE=true`, make `docker start`/`docker run` succeed if called, and assert rc=1 with no `start`/`run` call. `reset.md`/`reset-order.md` state the preflight is read-only. |
| **3 (low)** L0 could find mismatched kept genesis files only after its nodes were removed | `validate_genesis_local` now runs `genesis_agreement_scan check` whenever `GENESIS_CSV` is empty (also without `GENESIS_EXPECTED_SHA256`, e.g. `ALLOW_STALE_GENESIS=true`), comparing the staged CSV checksum on every host read-only before `cmd_down`. Fixture `t_prod_genesis_agreement_preflight_before_down` covers two hosts with different checksums (refused before `down`/`stage`/`drop`/`up`) and identical checksums (reset proceeds). `reset.md` documents the pre-down comparison. |
| **4 (release gate)** bridge goal still not proven or fully approved | No code change was possible for the open owner/operator items. See "Approval record and remaining gaps" below. |

### Verification (this pass)

- `helper/prod/reset-guards-test.sh` -> **75 passed, 0 failed** (8 new
  fixtures: three reset Kafka broker preflights, direct `prod-kafka.sh check`,
  two SOCIAL read-only PG cases, two L0 kept-genesis agreement cases).
- Mutation check in a scratch copy: reverting the three Kafka preflight calls,
  the SOCIAL read-only lookup and the unconditional L0 genesis scan made those
  6 new fixtures fail while the other tests passed; restoring the fixes made
  all pass. The pre-existing SOCIAL image-pull fixture now stubs
  `kafka_purge_preflight` alongside its other preflight stubs.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh`,
  `kafka/prod-kafka.sh` and `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -q -DskipTests package` -> exit 0.
- **Not run (environment gap):** PostgreSQL is unavailable (`psql`/
  `pg_isready` absent, `DB_HOSTNAME`/`DB_PORT` unset), so
  `mvn -B -Pcontract verify` and PostgreSQL-backed ITs were not run.
  Docker is unavailable (`/var/run/docker.sock` absent), so the opt-in
  `RemoteBridgeDrillIT` with the C2 attack was not run against a deployed
  stack.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.
- **Full PostgreSQL verification** has not been repeated on this commit
  (database unavailable in this environment).

## Twenty-second pass (2026-12-26): latest review finding 1 fixed, release gate refreshed

Baseline: `b8e104249` plus the twenty-second-pass working tree. No production
deployment, fresh-genesis cut or multi-node drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1 (low)** the Kafka preflight could pass while two of three controllers were down, so a purge could fail after every node and database was gone | `prod-kafka.sh check` now verifies more than a broker answering `kafka-topics --list` (cached metadata survives a dead controller majority). After finding the broker it runs the read-only `kafka-metadata-quorum --bootstrap-server localhost:9092 describe --status`, requires a numeric elected `LeaderId` that is one of the `CurrentVoters` (parses both the Kafka 3.7 `[1,2,3]` and 4.x JSON `{"id":...}` forms, including multi-line output), and probes each voter's advertised `:9093` controller listener from that broker host (`timeout 2 bash -c '</dev/tcp/...'`). At least `N/2+1` voters must answer. The helper remains read-only (no `--delete`, `--create` or `--alter`). The three reset wrappers now name both broker reachability and controller quorum in their failure/success messages. Fixtures: `t_prod_kafka_check_quorum_majority` covers status failure, `LeaderId -1`, a non-voter leader, only 1/3 reachable (all refused) and 2/3 reachable in list and JSON forms (accepted), asserting no mutating calls; `t_l0_kafka_quorum_preflight_before_down` runs a helper whose broker list succeeds but quorum check fails and asserts rc=1 with no `down`/`stage`/`drop`/`up`; the existing `t_prod_kafka_check_command` now answers status and TCP probes too. `reset.md`, `reset-order.md` and `prod.md` document the leader/majority requirement. |
| **2 (release gate)** bridge goal still not proven or fully approved | Full `mvn -B -Pcontract verify` with PostgreSQL was repeated on this tree (results below), closing the stale-test portion. The two items needing owner approval and the deployed-stack drill remain open below. |

### Prior findings status

- **1 (Kafka checked too late):** closed for the unreachable-broker, bad-SSH,
  renamed-container, no-leader and lost-controller-majority cases; the direct
  and reset fixtures assert the refusal happens before `down`/`stage`/`drop`/`up`.
- **2 (SOCIAL PostgreSQL preflight changes the host):** unchanged, closed
  (read-only stopped/missing fixtures still pass).
- **3 (L0 genesis mismatch found after shutdown):** unchanged, closed
  (`validate_genesis_local` before `cmd_down` fixtures still pass).
- **4 (release gate):** remains open solely for owner approvals, the Phase 4
  decision and the deployed-stack drill.
- No new defect was found in the C1, C2 or C3 bridge code.

### Verification (this pass)

- `bash helper/prod/reset-guards-test.sh` -> **82 passed, 0 failed** (7 new
  PASS lines: six `prod-kafka.sh check` quorum cases plus one L0 reset
  quorum-failure preflight).
- Mutation check in a scratch copy: replacing `cmd_check` with the old
  broker-only body made the four `t_prod_kafka_check_quorum_majority` refusal
  cases (`status_fails`, `no_leader`, `leader_not_voter`, `one_voter`) fail
  (`78 passed, 4 failed`) while the existing fixtures still passed; restoring
  the fix made all **82** pass.
- `bash -n` on `helper/prod/kafka/prod-kafka.sh`, `helper/prod/prod.sh`,
  `helper/prod/prod-order.sh`, `helper/prod/prod-social.sh` and
  `helper/prod/reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -q -DskipTests package` -> exit 0.
- `mvn -B -Pcontract verify` with PostgreSQL 16.4
  (`DB_HOSTNAME=localhost DB_PORT=55432 DB_USERNAME=root DB_PASSWORD=test1234
  DB_NAME=layer0`) -> **BUILD SUCCESS**, 30:43 min. Counts from the surefire
  and failsafe XML reports (current run only):
  - bigt-ai-core: 555 tests, 0 failures, 0 errors, 8 skipped
  - bigt-ai-servercore: 1370 tests, 0 failures, 0 errors, 0 skipped
  - bigt-ai-bridge: 267 tests, 0 failures, 0 errors, 0 skipped
  - layer0-server: 356 tests (258 surefire + 98 failsafe), 0 failures,
    0 errors, 11 skipped
  - l1-order-server: 246 tests (243 + 3 IT), 0 failures, 0 errors, 8 skipped
  - l1-payment-server: 4 tests, 0 failures, 0 errors, 0 skipped
  - l1-social-server: 62 tests, 0 failures, 0 errors, 0 skipped
  - bigt-ai-evm: 27 tests, 0 failures, 0 errors, 0 skipped
  - l1-contract-server: 7 tests, 0 failures, 0 errors, 0 skipped
  - **Total: 2894 tests, 0 failures, 0 errors, 27 skipped.**
- **Not run (environment gap):** Docker is unavailable
  (`/var/run/docker.sock` absent), so the opt-in `RemoteBridgeDrillIT` with
  the C2 attack was not run against a deployed stack.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.
- **Do not run an ORDER-only or SOCIAL-only reset** with the light-client
  bridge enabled until the Phase 4 decision and approvals are recorded.

## Twenty-sixth pass (2026-12-27): latest review finding 1 addressed

Baseline: `1861e96e3` plus the twenty-sixth-pass working tree. No production
deployment, fresh-genesis cut or deployed-stack drill was run from agent work.

### Finding addressed

| Finding | Fix / evidence |
|---|---|
| **1 (medium)** `RemoteBridgeDrillIT` could fail its final supply check even when the bridge worked, because `verifyWrappedSupplyMatchesVault` required wrapped L1 supply to equal L0 vault collateral exactly | `EpochRewardService.planEpochRewards` pays nothing when the rewarded epoch has no eligible voter; `SlotService` adds no reward outputs and the beacon is accepted; `previousEpochRewarded` treats its referenced blocks as rewarded so the fee is never paid later. The drill now records a settled pre-lock `vault - supply` baseline (`measureSupplyBaseline`: waits until both L0 and L1 finalized epochs advance with unchanged vault collateral and wrapped supply, up to 3 attempts, and rejects an unbacked baseline). At the end it requires `supply <= vault`, the gap not to fall below the settled baseline, and gap growth no larger than the L1 fees the drill paid (the burn fee); it then waits two further finalized L0 epochs and rechecks the same bound. The exact burn-amount check (`L1 balance - (AMOUNT + fee)`) and the single-release checks in `verifyRelease` are unchanged. New `BridgeSupplyInvariant` and `BridgeSupplyInvariantTest` (10 tests) cover a returned fee, a lost fee, a preserved prior lost-fee gap, gap growth beyond paid fees, unbacked mint above the vault, unbacked mint that only shrinks a prior gap, an unbacked baseline, negative fees, and the tolerance window. This supersedes the eighteenth-pass statement that the supply check required equality. |

### Verification (this pass)

- `mvn -q -pl layer0-server -am -Dtest=BridgeSupplyInvariantTest
  -Dsurefire.failIfNoSpecifiedTests=false test` -> `BridgeSupplyInvariantTest`
  **10 tests, 0 failures, 0 errors**.
- Mutation check: adding the old exact `finalGap == baselineGap` check to
  `BridgeSupplyInvariant.verifyFinal` made `BridgeSupplyInvariantTest` fail
  (**10 tests, 4 failures**: `lostFeeLeavesSupplyBelowVaultByTheFee`,
  `priorLostFeeGapPlusANewLostFeeWithinThePaidFeesPasses`,
  `gapGrowthBeyondTheFeesPaidFails`, and
  `unbackedMintThatOnlyShrinksAPriorGapStillFails`); restoring the fix made
  all 10 pass.
- `mvn -q -DskipTests package` -> exit 0.
- `mvn -B -Pcontract verify` with PostgreSQL 16.9
  (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234
  DB_NAME=layer0`) -> **BUILD SUCCESS**, 32:19 min, **2911 tests, 0 failures,
  0 errors, 27 skipped**:
  - bigt-ai-core: 555 (8 skipped)
  - bigt-ai-servercore: 1370 (1354 surefire + 16 failsafe)
  - bigt-ai-bridge: 267
  - layer0-server: 373 (275 surefire + 98 failsafe, 11 skipped; includes
    `BridgeSupplyInvariantTest` 10/10)
  - l1-order-server: 246 (243 surefire + 3 IT, 8 skipped)
  - l1-payment-server: 4
  - l1-social-server: 62
  - bigt-ai-evm: 27
  - l1-contract-server: 7
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean; the two new Java files have no trailing
  whitespace.
- **Not run (operator/environment):** Docker is unavailable
  (`/var/run/docker.sock` absent) and no deployed L0/L1 stack is reachable, so
  `RemoteBridgeDrillIT` with `-Dbridge.drill=true` and the C2 attack was not
  run. Acceptance criterion 10 remains open.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.
- **Do not run an ORDER-only or SOCIAL-only reset** with the light-client
  bridge enabled until the Phase 4 decision and approvals are recorded.

## Twenty-third pass (2026-12-26): verification rerun and release gate

Baseline: `9befbe398` with a clean working tree. No production deployment,
fresh-genesis cut or multi-node drill was run. No Java or shell source change
was required: the latest review found no code defect in the C1/C2/C3 paths,
and this pass reproduced the script fixtures, mutation check and full
PostgreSQL build.

### Verification (this pass)

- `bash helper/prod/reset-guards-test.sh` -> **82 passed, 0 failed**.
- Mutation check in a scratch copy (replacing `prod-kafka.sh` `cmd_check` with
  a broker-only probe and no metadata-quorum/controller-majority check):
  **78 passed, 4 failed**. The four failures are the
  `t_prod_kafka_check_quorum_majority` refusal cases (`status_fails`,
  `no_leader`, `leader_not_voter`, `one_voter`). The baseline scratch copy
  passed 82/82; the repository was not modified. This reproduces the
  twenty-second-pass mutation claim.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh`,
  `prod-order-reset.sh`, `kafka/prod-kafka.sh`, `validators/genesis5.sh` and
  `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -q -DskipTests package` -> exit 0.
- `mvn -B -Pcontract verify` with PostgreSQL 16.9
  (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234
  DB_NAME=layer0`) -> **BUILD SUCCESS**, 34:03 min, **2894 tests, 0 failures,
  0 errors, 27 skipped**:
  - bigt-ai-core: 555 (8 skipped)
  - bigt-ai-servercore: 1370 (1354 surefire + 16 failsafe)
  - bigt-ai-bridge: 267
  - layer0-server: 356 (258 surefire + 98 failsafe, 11 skipped)
  - l1-order-server: 246 (243 surefire + 3 IT, 8 skipped)
  - l1-payment-server: 4
  - l1-social-server: 62
  - bigt-ai-evm: 27
  - l1-contract-server: 7
- Report-count audit (resolves the review's 262 vs 258 question):
  `layer0-server/target/surefire-reports` has 42 XML files and 262 tests only
  because one stale 4-test report from 2026-12-25
  (`TEST-net.bigtai.server.test.AttestationStallReproIT.xml`, produced by an
  explicit `-Dtest=AttestationStallReproIT` surefire run) remains in `target`.
  The current run has 41 fresh surefire reports and 258 tests, and the same
  IT's current report is in `failsafe-reports` (4 tests). `bigt-ai-servercore`
  totals 1354 surefire + 16 failsafe = 1370 tests. `target` is git-ignored and
  the working tree is clean.
- **Not run (operator/environment):** Docker is unavailable
  (`/var/run/docker.sock` absent) and no deployed L0/L1 stack is reachable, so
  `RemoteBridgeDrillIT` with `-Dbridge.drill=true` and the C2 attack was not
  run. Acceptance criterion 10 remains open.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained. An
  item-specific owner approval line is still required.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained. An
  item-specific owner approval line is still required because it changes
  consensus rules.
- **Phase 4 (per-L1-generation bootstrap replay):** unimplemented and
  approval-gated. L1-only resets remain refused.
- **Deployed-stack bridge drill:** required before opening the bridge.
- No production deployment, fresh-genesis cut or deployed-stack drill was
  performed.

## Twenty-fourth pass (2026-12-26): latest review findings 1-2 addressed

Baseline: `8ff779548` plus the twenty-fourth-pass working tree. No production
deployment, fresh-genesis cut or deployed-stack drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1 (high)** production ORDER/SOCIAL scripts enabled the bridge but never `anchor.active`, so withdrawals would stall | `prod-order.sh` and `prod-social.sh` now pass `-e ANCHOR_ACTIVE=true` in both the M-of-N vault list branch and the legacy single-vault branch (`anchor.active` defaults to `false`). `reset-guards-test.sh` fixtures `t_order_anchor_active` and `t_social_anchor_active` run `start_one` in both modes and assert the `docker run` args contain exactly one `ANCHOR_ACTIVE=true` alongside `BRIDGE_ACTIVE=true`. Removing `ANCHOR_ACTIVE=true` from both scripts made both new fixtures fail (`82 passed, 2 failed`); restoring it made all 84 pass. |
| **2 (medium)** the drill read only the oldest 100 `getAnchors` rows | `RemoteBridgeDrillIT` now calls new test helper `AnchorPages.fetchAll`, which follows the endpoint's `(l1Height, blockHash)` cursor (`sinceHeight` + `sinceBlockHash`) until a page is short, detects a non-advancing cursor, and decodes anchor JSON into typed `AnchorRecord` rows instead of raw maps. `confirmedBurnAnchorCount` and `waitForBurnAnchor` both scan every page. This also fixes an adjacent drill defect the old raw-map code masked: `AnchorRecord` serializes `Sha256Hash` as a `{bytes, reversedBytes}` JSON object, so the previous `String.valueOf(anchor.get("blockHash"))` passed a map dump to `anchorInBlock` and could not build a valid cursor. New `AnchorPagesTest` (3 tests) covers 235 rows requiring three pages, a page boundary inside one height using `sinceBlockHash`, and the real `AnchorRecord` JSON round-trip. Replacing the page tail with a single-page return made the new tests fail (`expected: <235> but was: <100>`, `expected: <8> but was: <3>`); restoring it made the tests pass. |

### Verification (this pass)

- `bash helper/prod/reset-guards-test.sh` -> **84 passed, 0 failed** (2 new
  anchor-active fixtures).
- Mutation check in the working tree (temporarily removing `ANCHOR_ACTIVE=true`
  from both scripts) -> **82 passed, 2 failed**, both new fixtures; scripts
  restored.
- `mvn -q -pl layer0-server -am -Dtest=AnchorPagesTest
  -Dsurefire.failIfNoSpecifiedTests=false test` -> exit 0, **3 tests, 0
  failures**. Mutation to single-page behavior -> exit 1, **2 failures**;
  restored -> exit 0. `mvn -q -DskipTests package` -> exit 0.
- `bash -n` on `prod-order.sh`, `prod-social.sh`, `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- **Not run (environment gap):** PostgreSQL is unavailable (`psql`/
  `pg_isready` absent, `DB_HOSTNAME`/`DB_PORT` unset), so
  `mvn -B -Pcontract verify` and PostgreSQL-backed ITs were not run. Docker is
  unavailable (`/var/run/docker.sock` absent), so the opt-in
  `RemoteBridgeDrillIT` with the C2 attack was not run against a deployed
  stack.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.
- **Do not run an ORDER-only or SOCIAL-only reset** with the light-client
  bridge enabled until the Phase 4 decision and approvals are recorded.

## Twenty-fifth pass (2026-12-26): latest review finding 1 addressed

Baseline: `3a9b6b714` plus the twenty-fifth-pass working tree. No production
deployment, fresh-genesis cut or deployed-stack drill was run from agent work.

### Finding addressed

| Finding | Fix / evidence |
|---|---|
| **1 (high)** `RemoteBridgeDrillIT` called L1 `getBridgeProof` twice back to back, so the head-proof call landed inside the server's 250 ms per-caller throttle window and aborted with 429 before the C2 attack was built | New test helper `BridgeProofRetry.on429` retries only `ServerErrorException` with code 429, waits `RETRY_DELAY_MS = 500` (above the 250 ms throttle) between attempts, stops at a bounded deadline (`bridge.drill.proofRetryTimeoutMs`, default 60000 ms), and rethrows every other error immediately. `RemoteBridgeDrillIT.requestL1BridgeProof` now builds the request map once and wraps `fetchL1BridgeProof` in that retry, so retries keep the same target epoch and the burn and head proof calls both benefit. New `BridgeProofRetryTest` (4 tests) covers: first call returns 429 then success with the same target epoch; a non-429 error fails immediately without sleeping; repeated 429 stops at the time limit; a retry delay at or below 250 ms is rejected. Mutation check: disabling the 429 branch (rethrow all errors) made `BridgeProofRetryTest` fail with 4 tests, 1 failure and 1 error (`stopsRetryingWhenTheTimeLimitIsReached` expected 3 calls but was 1; `retries429ThenReturnsTheHeadProofWithTheSameRequest` propagated the 429); restoring it made all 4 pass. |

### Verification (this pass)

- `bash helper/prod/reset-guards-test.sh` -> **84 passed, 0 failed**.
- `bash -n` on `prod-order.sh`, `prod-social.sh`, `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean for tracked changes; the two new Java files have
  no trailing whitespace or conflict markers.
- `mvn -q -DskipTests package` -> exit 0.
- `mvn -B -Pcontract verify` with PostgreSQL 16.9
  (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234
  DB_NAME=layer0`) -> **BUILD SUCCESS**, 32:38 min, **2901 tests, 0 failures,
  0 errors, 26 skipped** (counts from fresh surefire/failsafe reports; one
  stale 2026-12-25 `AttestationStallReproIT` surefire report in `target` was
  excluded):
  - bigt-ai-core: 555 (8 skipped)
  - bigt-ai-servercore: 1370 (1354 surefire + 16 failsafe)
  - bigt-ai-bridge: 267
  - layer0-server: 363 (265 surefire + 98 failsafe, 10 skipped)
  - l1-order-server: 246 (243 surefire + 3 failsafe, 8 skipped)
  - l1-payment-server: 4
  - l1-social-server: 62
  - bigt-ai-evm: 27
  - l1-contract-server: 7
- **Not run (operator/environment):** Docker is unavailable
  (`/var/run/docker.sock` absent) and no deployed L0/L1 stack is reachable, so
  `RemoteBridgeDrillIT` with `-Dbridge.drill=true` and the C2 attack was not
  run. Acceptance criterion 10 remains open.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.
- **Do not run an ORDER-only or SOCIAL-only reset** with the light-client
  bridge enabled until the Phase 4 decision and approvals are recorded.

## Twenty-seventh pass (2026-12-27): latest review findings 1-2 addressed

Baseline: `b072c6b99` plus the twenty-seventh-pass working tree. No production
deployment, fresh-genesis cut or deployed-stack drill was run from agent work.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **1 (high)** `RemoteBridgeDrillIT` now always failed before locking anything because `measureSupplyBaseline` called `finalizedEpoch(l1Url)`, which posted `getOptimisticFinality` to L1; only L0's dispatcher handles that command, so L1 answered error code 100 and `OkHttp3Util.checkResponse` aborted the drill. | New test helper `BridgeDrillChainInfo` reads `finalizedEpoch` and the confirmed reward-chain length from the shared `getChainNumber` command (`GetTXRewardResponse`, including `txReward.chainLength`) for both chains. A missing `finalizedEpoch` now fails closed with a clear message instead of being treated as epoch 0. The drill's `finalizedEpoch`, `chainLength` and baseline loop all use this helper. New `BridgeDrillChainInfoTest` (3 tests) runs an in-process stub that rejects every command except `getChainNumber` with error code 100 (mirroring the L1 dispatcher), asserts epoch 42 and chain length 199 are read from `getChainNumber`, asserts a missing `finalizedEpoch` fails clearly, and accepts a valid epoch 0. Mutation: changing the helper back to `getOptimisticFinality` made all 3 tests fail (1 failure, 2 errors, error code 100); restoring it made all 3 pass. |
| **2 (low)** the pre-lock supply baseline could settle after one unchanged finalized epoch while an earlier L1 fee was still eligible for a later epoch-start beacon, so that delayed payout could later shrink the gap and trigger a false "unbacked supply" failure. | New `BridgeBaselineSettler` accepts the baseline only after the same vault collateral and wrapped L1 supply are observed unchanged across several L1 finalized epochs (default 3, property `bridge.drill.baselineEpochs`, minimum 2) **and** at least one confirmed L1 epoch-start beacon after the baseline chainlength. A changed reading replaces the baseline and restarts the stable-epoch count. New `L1EpochStartScan` binary-searches the confirmed reward chain (`getAllConfirmedReward`) to skip to the rows after the baseline chainlength, then batch-fetches the new beacon blocks (`getBlocksByHashList`) and checks `SlotData` for `slot % slotsPerEpoch == 0`. The drill wires both helpers into `measureSupplyBaseline` with overall timeout `bridge.drill.baselineTimeoutSec` (default 3600). Tests: `BridgeBaselineSettlerTest` (5 tests: one/two epochs insufficient, missing epoch-start beacon, delayed payout resets baseline and window, unbacked baseline rejected, minimum window) and `L1EpochStartScanTest` (3 tests: newest epoch-start after the floor, old/non-start slots ignored, reward-list JSON blockHash round-trip, binary search stays under 40 requests for 1000 rows). Mutations: dropping the epoch-start requirement made 1/5 settle tests fail; lowering the stable window to one epoch made 2/5 fail; restored, all 5 pass. |

### Verification (this pass)

- `mvn -q -pl layer0-server -am -Dtest='BridgeDrillChainInfoTest,BridgeBaselineSettlerTest,L1EpochStartScanTest,BridgeSupplyInvariantTest' -Dsurefire.failIfNoSpecifiedTests=false test` -> initial targeted run **20 tests, 0 failures, 0 errors**; after adding the reward-list JSON test, `L1EpochStartScanTest` -> **3 tests, 0 failures, 0 errors**.
- `mvn -q -DskipTests package` -> exit 0.
- `mvn -B -Pcontract verify` with PostgreSQL 16.9
  (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234
  DB_NAME=layer0`) -> **BUILD SUCCESS**, 32:25 min, **2922 tests, 0 failures,
  0 errors, 27 skipped** (counts from fresh surefire/failsafe reports):
  - bigt-ai-core: 555 (8 skipped)
  - bigt-ai-servercore: 1370 (1354 surefire + 16 failsafe)
  - bigt-ai-bridge: 267
  - layer0-server: 384 (286 surefire + 98 failsafe, 11 skipped; includes the
    new `BridgeDrillChainInfoTest` 3, `BridgeBaselineSettlerTest` 5 and
    `L1EpochStartScanTest` 3, plus `BridgeSupplyInvariantTest` 10)
  - l1-order-server: 246 (243 surefire + 3 failsafe, 8 skipped)
  - l1-payment-server: 4
  - l1-social-server: 62
  - bigt-ai-evm: 27
  - l1-contract-server: 7
- `bash helper/prod/reset-guards-test.sh` -> **84 passed, 0 failed**.
- `bash -n` on `prod.sh`, `prod-order.sh`, `prod-social.sh`,
  `prod-order-reset.sh`, `kafka/prod-kafka.sh`, `validators/genesis5.sh` and
  `reset-guards-test.sh` -> OK.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- **Not run (operator/environment):** Docker is unavailable
  (`/var/run/docker.sock` absent) and no deployed L0/L1 stack is reachable
  (`localhost:24089` / `localhost:24086` refused), so
  `RemoteBridgeDrillIT` with `-Dbridge.drill=true` and the C2 attack was not
  run. Acceptance criterion 10 remains open.

### Approval record and remaining gaps

- **L0 startup bootstrap check (Phase 2 C3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **C1 genesis-committed lock list (Phase 3):** implemented and retained; no
  item-specific owner approval line has been recorded in this session.
- **Phase 4 (per-L1-generation bootstrap replay):** remains unimplemented and
  approval-gated; L1-only resets remain refused pending an owner decision.
- **Deployed-stack bridge drill:** `RemoteBridgeDrillIT` with the C2 attack
  still must be run before opening the bridge; acceptance criterion 10 remains
  open.
- **Do not run an ORDER-only or SOCIAL-only reset** with the light-client
  bridge enabled until the Phase 4 decision and approvals are recorded.

## Twenty-eighth pass (2026-12-27): connect review C1-C5 fixed; C6-C8 open

Baseline: `9e21ac25d` plus this pass's working tree. No production
deployment, fresh-genesis cut, image push, node reset or deployed-stack drill
was run from agent work. No consensus acceptance rule or schema changed.

### Findings addressed

| Finding | Fix / evidence |
|---|---|
| **C1 (high)** endpoint `confirmed` flags gated light-client verification. | `AnchorWatcherService.watchAnchors` no longer skips `!isConfirmed()` rows in light-client mode: confirmed rows are verified first, then unconfirmed rows newest-first, capped at 16 unconfirmed checks per pass with a rotation cursor across passes, and a `VERIFIED` record is stored locally as confirmed. `BridgeService.processPegInFromL0` keeps the `!isConfirmed()` skip only on the legacy path; light-client mints are gated by `fetchVerifiedL0Proof` and the existing block/value/destination checks. Tests: `AnchorWatcherLightClientTest` (3: confirmed=false plus valid proof adopted; confirmed=true without proof rejected; unconfirmed flood bounded and rotated to the honest row) and `BridgeLightClientProducerTest` (unconfirmed lock minted with a valid proof, confirmed claim without proof not minted, lying endpoint cannot suppress the honest lock). Mutations: restoring the watcher skip failed 2/3; restoring the peg-in skip failed 3/5. |
| **C2 (high)** L1 producers verified against node-local state instead of branch state. | `BridgeService.bridgeBranchStates` now derives `branchIssuanceStates` at the current confirmed beacon (`getMaxConfirmedReward().getBlockHash()`), exactly as L1 validation does. `postLightClientUpdate` and `fetchVerifiedL0Proof` verify candidates with the shared `verifyFinalizedFromStates` (recent-start window + branch-conflict rejection) over bounded newest-first branch-state starts inside the window; an update must strictly advance the branch latest. The node-local `current`/`recentTrustedStates` row is no longer used for producer decisions. Tests: `BridgeLightClientProducerTest` seeds an orphaned epoch-5000 local `current` row and asserts both producers fall back to the branch bootstrap state and emit an update/mint block that passes `L1CrosstangleHandler.checkFull`. Mutation: reverting `bridgeBranchStates` to `recentTrustedStates` failed 2/5. |
| **C3 (medium)** `verifyChainTo` empty-chain path did not bind `expectedRoot`. | Every empty-chain match (current, bootstrap, history) now passes through `requireExpectedRoot`; a non-zero expected root must equal the matched state's `confirmedBlocksRoot`, while `ZERO_HASH` keeps the legacy "not supplied" meaning. The non-empty path shares the helper. Audit: `verifyChain` has no root parameter; `verifyFinalizedFrom`, `verifyFinalizedFromStates`, `verifyConfirmedFromStates` and `verifyFinalizedChain` enforce the supplied root on the finality link. Test: `BridgeLightClientStoreTest#emptyChainVerificationStillBindsTheExpectedConfirmedRoot`. Mutation: removing the empty-path check failed it. |
| **C4 (medium)** bootstrap spec derivation differed from consensus active-set derivation. | `BridgeBootstrapSupport.currentChainSpec(params, store)` reads the store-backed genesis active set (`getActiveStakeDepositsOnAncestryAtPosition(0, genesis, 0/-1)`) and encodes via `BridgeValidatorSetCommitment.fromStakeRecords`. The config-only fallback builds the same `activatedEpoch=0` seed records and applies `StakeWeights.capActiveValidators` before encoding. `BaseDispatcherController.getBridgeBootstrapState` passes the store. Tests: `BridgeBootstrapSupportTest` (existing raw-weight case unchanged; 65 configured validators match the consensus-capped 64 set; store-backed set follows consensus rather than raw configuration). Mutations: dropping the cap failed with `too many validators: 65`; ignoring the store failed the store-backed case. |
| **C5 (high)** no supported recovery bootstrap beyond epoch 0. | `BridgeBootstrapSupport.checkpointSpec` derives `epoch:checkpointHash:validatorSetHex` for an existing checkpoint from the boundary reward and `BridgeLightClientCommitments.activeValidatorsForBoundary`, validating the committed `validatorSetHash`. `specForRequest` keeps empty/`{}` as the epoch-0 genesis spec and accepts `{"epoch":N}` or `{"latestFinalized":true}` (`CasperService.finalizedAnchorOnAncestry`). `BridgeLightClientStore.bootstrap` parsing is unchanged and accepts the non-zero epoch with the documented `ZERO_HASH` root; a proof must finalize a later epoch. Tests: `BridgeBootstrapSupportTest#checkpointSpecDerivesCheckpointHashAndValidatorSetInExistingFormat` and `BridgeCheckpointBootstrapRecoveryTest` (fresh light client verifies a proof starting at epoch 5; zero-root bootstrap semantics; finalizing the bootstrap epoch itself fails). Mutation: reverting epoch > 0 to the genesis spec failed the derivation test. |

### C6/C7/C8 remain open (not implemented in this pass)

- **C6 (release blocker):** Phase 4 per-L1-generation bootstrap replay
  (`(sourceChainId, sourceGenesisHash)` keying with old-generation anchor
  replay) remains approval-gated and unimplemented; L1-only resets remain
  refused.
- **C7 (release gate):** `RemoteBridgeDrillIT -Dbridge.drill=true` with the C2
  attack and the negative checks above has not been run on a deployed stack.
  No agent deployment was performed.
- **C8 (known limit):** M-of-N vault operators can still withhold release
  signatures (liveness trust point); vault releases still spend the
  genesis-fixed P2SH vault script. Removing this requires the separate keyless
  vault design.

### Verification (this pass)

- `mvn -q -pl bigt-ai-bridge -am test -Dsurefire.failIfNoSpecifiedTests=false`
  -> all green: bigt-ai-core 556 (8 skipped), bigt-ai-servercore 1357,
  bigt-ai-bridge 279 (includes new `AnchorWatcherLightClientTest` 3,
  `BridgeLightClientProducerTest` 5, `BridgeCheckpointBootstrapRecoveryTest`
  1, the new `BridgeLightClientStoreTest` case, and
  `BridgeBootstrapSupportTest` 4); 0 failures, 0 errors.
- `mvn -q -pl layer0-server -am test -Dtest='BridgeServiceTest,L1CrosstangleHandlerTest,L0AnchorHandlerLightClientOrderTest' -Dsurefire.failIfNoSpecifiedTests=false`
  -> green: BridgeServiceTest 21 (1 skipped), L1CrosstangleHandlerTest 17,
  L0AnchorHandlerLightClientOrderTest 4; 0 failures, 0 errors.
- `mvn -q -DskipTests package` -> exit 0 (full reactor).
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- **Not run (environment):** PostgreSQL is not available (no `postgres`/
  `psql` binaries and no Docker daemon socket), so `mvn -B -Pcontract verify`
  with PostgreSQL was not rerun; the last full PostgreSQL record remains the
  twenty-seventh pass. l1-order-server, l1-payment-server, l1-social-server
  and the contract modules were compiled by the package build but their tests
  were not rerun in this pass.

## Twenty-ninth pass (2026-12-27): latest review findings 1-4 addressed

Baseline: `fb605256a` plus this pass's working tree. No production
deployment, fresh-genesis cut, image push or deployed-stack drill was run
from agent work. No consensus acceptance rule or schema changed.

| Finding | Fix / evidence |
|---|---|
| **1 (high)** C1 light-client anchor verification still let a fabricated `confirmed=true` flood consume the budget, and a changing-hash flood reset the unconfirmed rotation cursor | `AnchorWatcherService.watchAnchors` now puts ALL light-client rows (confirmed and unconfirmed, flag ignored) into one deterministic newest-first order and applies one bounded, rotated budget (`MAX_LIGHT_CLIENT_ANCHOR_CHECKS = 16`) per pass. The rotation resumes after the last checked row hash when present, and advances by the saved sorted position when the previous hash is absent. Tests: `AnchorWatcherLightClientTest` (5: confirmed flood shares the budget and rotates to the honest unconfirmed row; changing-hash unconfirmed flood advances by sorted position; existing confirmed=false/confirmed=true-unproven/unconfirmed-flood cases). Mutations: disabling the budget failed 3/5 tests; resetting the absent-hash cursor to position 0 failed `changingHashUnconfirmedFloodAdvancesBySortedPosition`. |
| **2 (high)** C1 peg-in candidates were appended endpoint by endpoint, so a lying first endpoint's fake outputs or slow block replies consumed the poll budget before the honest lock | `BridgeService.getRemoteBalances` now round-robin interleaves every endpoint's candidates (rotating which endpoint leads each poll) and tags each candidate with its source endpoint. `processPegInFromL0` charges each candidate to its source endpoint's fair work share (`max(L0_REQUEST_TIMEOUT_MS, remaining / sourceEndpoints)`) and bounds each candidate's block/proof deadline, so the honest lock is minted promptly and a lying endpoint cannot consume the whole budget. Test: `BridgeBalanceEndpointMergeTest#lyingEndpointFakeFloodDoesNotStarveTheHonestLock` (1000 fabricated UTXOs after a slow lying endpoint; honest lock still mints once). Mutation: reverting both the interleave and the fair work share made the flood test fail with an 8s timeout; the interleave alone already moves the honest candidate to the second processing slot while the share guard bounds the residual lying work. |
| **3 (medium)** C5 accepted zero-root finalization at a non-zero recovery bootstrap | `BridgeLightClientStore.verifyFinalizedFromInternal` now rejects `finalizedRoot == null || ZERO_HASH.equals(finalizedRoot)`; `verifyChainTo`'s empty-chain ZERO-as-absent behavior is unchanged. `BridgeCheckpointBootstrapRecoveryTest#updateCannotClaimZeroRootFinalizationAtTheRecoveryBootstrapEpoch` exercises both the shared verifier and L1 `L1CrosstangleHandler.checkFull` update validation. The DB drill fixture `BridgeLightClientDrillDbTest` was updated to finalize a later epoch with a real root instead of finalizing epoch 0 against the zero bootstrap placeholder. Mutation: removing the zero-root check failed the new update-path test (`Expected BridgeLightClientException ... nothing was thrown`). |
| **4 (medium)** C5 explicit `{"epoch":N}` bootstrap did not require a finalized checkpoint | `BridgeBootstrapSupport.checkpointSpec` now requires `epoch > 0` to be at/below `latestFinalizedEpoch(params, store)` before deriving any checkpoint spec. Epoch-0 and `{"latestFinalized":true}` behavior is unchanged. Test: `BridgeBootstrapSupportTest#explicitEpochBootstrapRejectsAnUnfinalizedCheckpoint` (finalized epoch 3, explicit epoch 4 refused with `not finalized`). Mutation: removing the finality gate failed that test because the old path reported `checkpoint is unavailable at epoch 4` instead of a finality refusal. |

### Verification (this pass)

- Targeted bridge regressions:
  `mvn -q -pl bigt-ai-bridge -am -Dtest='AnchorWatcherLightClientTest,BridgeCheckpointBootstrapRecoveryTest,BridgeBalanceEndpointMergeTest,BridgeLightClientProducerTest' -Dsurefire.failIfNoSpecifiedTests=false test`
  -> 25 tests, 0 failures, 0 errors.
- `mvn -q -pl bigt-ai-servercore -am -Dtest='BridgeBootstrapSupportTest' -Dsurefire.failIfNoSpecifiedTests=false test`
  -> 5 tests, 0 failures, 0 errors.
- `mvn -q -pl bigt-ai-bridge -am -Dtest='BridgeLightClientDrillDbTest' -Dsurefire.failIfNoSpecifiedTests=false test`
  -> passed after the drill fixture stopped finalizing epoch 0 against the zero root.
- Mutations: see the finding rows above; all four fixes were reverted individually
  (the C1 peg-in fix as its interleave + work-share unit) and each new
  regression failed before restoring the tree.
- `mvn -q -DskipTests package` -> exit 0 (full reactor).
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -B -Pcontract verify` with PostgreSQL (local PostgreSQL reachable for
  the Java tests) -> **BUILD SUCCESS**, 32:32 min, **2943 tests, 0 failures,
  0 errors, 27 skipped** (fresh surefire/failsafe reports; one stale
  04:01-session `RemoteBridgeDrillIT` surefire report was excluded):
  bigt-ai-core 556 (8 skipped), bigt-ai-servercore 1374, bigt-ai-bridge 283,
  layer0-server 384 (11 skipped), l1-order-server 246 (8 skipped),
  l1-payment-server 4, l1-social-server 62, bigt-ai-evm 27,
  l1-contract-server 7.
- No production scripts changed, so `helper/prod/reset-guards-test.sh` was not
  rerun; no production deployment, fresh-genesis cut or deployed-stack drill
  was performed. `BridgeLightClientDrillDbTest` ran against PostgreSQL and
  passed.

## Thirtieth pass (2026-12-27): latest review findings 1-2 addressed

Baseline: `71e4de2a4` plus unrelated working-tree changes and this pass's
bridge edits. No production deployment, fresh-genesis cut, image push or
deployed-stack drill was run from agent work. No consensus acceptance rule or
schema changed.

| Finding | Fix / evidence |
|---|---|
| **1 (high)** C1 light-client anchor verification could still be starved by promoting the last-checked row to the front (endpoint-controlled `l1Height` ordering + hash-reset rotation), and foreign-chain rows entered the budget | `AnchorWatcherService` filters rows to this chain before ordering/budgeting, drops the endpoint-height sort and hash-reset cursor, and schedules by its own per-candidate state: established identities first, then least-recently-attempted pass, first-seen pass and a stable per-row identity key. A promoted/replaced row is a new identity behind established rows. Tests: `AnchorWatcherLightClientTest` (7: promoted-last-checked-hash every pass, foreign-chain filter, plus bounded adoption for existing flood/changing-hash cases). Mutations: restoring `l1Height` ordering failed `promotingTheLastCheckedHashToTheFrontEveryPassCannotStarveTheHonestRow`; removing the chain filter failed `rowsForAnotherChainAreDroppedBeforeTheVerificationBudget`. |
| **2 (medium)** C5 recovery bootstrap was only usable on a fresh store because `assertStoredBootstrapMatches` refused every changed marker/current/snapshot | `BridgeLightClientStore.storedBootstrapMismatch` now accepts a strictly newer recovery bootstrap on an existing store when no persisted state at its epoch conflicts and no proven state is ahead of it; same-epoch forks, backward moves after an advance and recovery epochs behind a proven state remain refused. The startup preflight then pins the new marker. Operator procedure documented in `helper/prod/reset.md` "Recovery bootstrap advance" and `helper/prod/reset-order.md`. Tests: `BridgeBootstrapStartupTest` (11: stale store starts with recovery epoch 5 and verifies a proof from it, same-epoch fork and backward advance refused, branch-state conflict refused, bootstrap behind proven state refused). Mutation: restoring the old marker refusal failed `staleStoreStartsWithNewerRecoveryBootstrapAndVerifiesAProofFromIt`. |

### Verification (this pass)

- `mvn -q -pl bigt-ai-bridge -Dtest='AnchorWatcherLightClientTest,BridgeBootstrapStartupTest' test` -> 18 tests, 0 failures (7 + 11).
- Broader targeted run including all `AnchorWatcher*` tests, `BridgeBootstrapStartupDbTest` (real PostgreSQL), `BridgeCheckpointBootstrapRecoveryTest`, `BridgeLightClientStoreTest` and `BridgeLightClientProducerTest` -> 0 failures.
- `mvn -q -pl bigt-ai-bridge test` -> 288 tests, 0 failures, 0 errors, 0 skipped (includes `BridgeBootstrapStartupDbTest` on PostgreSQL).
- `mvn -q -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `mvn -B -Pcontract verify` with PostgreSQL: core 571 tests passed (8 skipped); the run then hit an unrelated `bigt-ai-servercore` failure in `LeakTopUpSlashTest#aClampedLeakRetriesAfterACrashWithoutOverRestoring` (the file is not touched by this review; it passes in isolation) before the bridge/later modules ran. A second full run was stopped when unrelated concurrent working-tree edits changed `bigt-ai-core`/`bigt-ai-servercore` sources and produced unrelated servercore failures (`OrderFillValueTest` missing `OrderBookEvents`, fee/order/sync tests). The bridge module suite above passed separately.
- No script changed, so `helper/prod/reset-guards-test.sh` was not rerun. C6/C7/C8 remain open.

## Thirty-first pass (2026-12-27): latest review findings 1-3

Baseline: `575284c43` plus unrelated concurrent working-tree changes and this
pass's bridge edits. No production deployment, fresh-genesis cut, image push
or node reset was run from agent work. No consensus acceptance rule or schema
changed.

| Finding | Fix / evidence |
|---|---|
| **1 (high)** C5 recovery-bootstrap advance discarded pre-recovery ancestry, so historical anchors, delayed `VaultReleaseInfo` releases, historical issuance blocks and fresh-node sync broke | `BridgeLightClientStore` now keeps all trusted bootstraps: configured multi-spec values (`0:<hash>:<set>|N:<hash>:<set>`, validated by `NetworkParameters.configuredBridgeBootstrapStates`), the persisted marker, and a persisted `bootstrap_history:` row written before a recovery advance replaces the marker. `trustedBootstraps` merges them ascending by epoch, rejects same-epoch conflicts, and is threaded into `AnchorService`, `L0AnchorHandler`, `L1CrosstangleHandler` and `BridgeService` candidate starts. Branch replay uses the earliest trusted checkpoint as base; snapshot loading prefixes earlier trusted bootstraps instead of discarding history; `verifyFromStates`, `verifyChain`/`verifyChainTo` and `verifyFinalizedChain` search every trusted start. `rememberBootstrap` invalidates cached branch snapshots when the active marker moves. Tests: `BridgeRecoveryHistoryReplayTest` (2: existing store advance keeps epoch-0 base, historical anchors and issuance blocks validate, recovery proofs verify, delayed anchor works, fresh node with multi-spec config syncs), `BridgeBootstrapStartupTest#recoveryAdvancePreservesPreRecoveryBootstrapForHistoricalReplay`, `L0VaultReleaseRecoveryHistoryTest#vaultReleaseRevalidatesPreRecoveryAnchorAfterRecoveryAdvance`. Mutation: disabling `bootstrap_history:` persistence failed all 3 recovery tests. Operator docs updated in `helper/prod/reset.md` and `helper/prod/reset-order.md`. |
| **2 (medium)** `StoredBootstrapCheck.unresolvedConflict` let a matching historical checkpoint bypass the behind-proven-state refusal | `unresolvedConflict` now refuses any configured recovery epoch (`> 0`) with an `aheadState`, without consulting `matchingAtConfiguredEpoch`. Test: `BridgeBootstrapStartupTest#recoveryBootstrapBehindProvenStateWithMatchingHistoryIsRefused`. Mutation: restoring the `matchingAtConfiguredEpoch ||` short-circuit failed that test. |
| **3 (medium)** global contract verification not cleanly recorded | Full `mvn -B -Pcontract verify` with PostgreSQL was attempted against the current tree. It failed in `bigt-ai-servercore` on unrelated concurrent staking work (`ConfirmSnapshotLeakDomainTest`, `SlashConfirmingPositionTwoStoreDbTest`, `AnchorStakeReadDbTest`, `LeakedSeedWeightStoreDbTest`, `ConfirmLeakEpochDomainDbTest`) while the concurrent staking files were still being edited; that run was stopped. The bridge and downstream modules were verified from `:bigt-ai-bridge` onward; result recorded below. |

### Verification (this pass)

- Targeted bridge regressions:
  `mvn -q -pl bigt-ai-bridge -Dtest='BridgeRecoveryHistoryReplayTest,BridgeBootstrapStartupTest,BridgeLightClientStoreTest,BridgeLightClientProducerTest,AnchorServiceBranchStateTest,AnchorServiceLightClientValidationTest,L1CrosstangleLightClientProofTest,BridgeCheckpointBootstrapRecoveryTest,AnchorWatcherLightClientTest' test`
  -> 64 tests, 0 failures, 0 errors.
- Targeted layer0 regressions:
  `mvn -q -pl layer0-server -Dtest='L0VaultReleaseRecoveryHistoryTest,L0AnchorHandlerLightClientOrderTest,L0AnchorUnknownChainTest' test`
  -> 7 tests, 0 failures, 0 errors.
- `git diff --check` -> clean; `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- Full contract verification with PostgreSQL:
  `DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B -Pcontract verify`
  started from the full reactor; `bigt-ai-core` passed, then `bigt-ai-servercore`
  failed on the unrelated concurrent staking tests listed above (files changed
  during the run). The run was stopped rather than recording a mixed-tree
  result.
- Bridge/downstream verification:
  `DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234 mvn -B -Pcontract -rf :bigt-ai-bridge verify`
  -> `bigt-ai-bridge` passed **292 tests, 0 failures, 0 errors, 0 skipped**
  (fresh reports; includes `BridgeRecoveryHistoryReplayTest`,
  `BridgeBootstrapStartupTest` 13 and `BridgeBootstrapStartupDbTest` on
  PostgreSQL). `layer0-server` then failed on unrelated concurrent staking
  slash behavior (`PoSTest#testSoloValidatorSlashBurnsWholeBond`,
  `PoSTest#testUncorrelatedSlashPaysFloorAndLocksRefund`:
  `slash outcome is not recorded on this branch`); that run was stopped after
  the failure. The targeted layer0 bridge tests above stayed green, including
  `L0VaultReleaseRecoveryHistoryTest` in the module run.
- Full-reactor core result before the servercore failures: `bigt-ai-core`
  590 tests, 0 failures, 0 errors, 8 skipped.
- No production script changed, so `helper/prod/reset-guards-test.sh` was not
  rerun. C6/C7/C8 remain open.

## Thirty-second pass (2026-12-27): latest review findings 1-3

Baseline: `7791e5ebe` plus unrelated concurrent working-tree changes and this
pass's bridge commits `f20e1b212` and `baa83e3d0`. No production deployment,
fresh-genesis cut, image push or node reset was run from agent work. No
consensus acceptance rule or schema changed.

| Finding | Fix / evidence |
|---|---|
| **1 (high)** global contract verification not cleanly recorded | The complete `mvn -B -Pcontract verify` run was recorded below, including the unrelated failures that keep the global all-green criterion open. The bridge module and all earlier modules passed. |
| **2 (medium)** repeated recovery advances left fresh nodes unable to reproduce the retained trusted-start list (`0\|10` missing epoch 5) | `BridgeLightClientStore.bootstrapSpecList` emits every retained bootstrap checkpoint (configured segments, pinned marker and `bootstrap_history`) pipe-separated oldest first; `recentTrustedStates` also includes every trusted bootstrap so the fallback proof builders see each trusted start. `BridgeBootstrapListProvider` registers a servercore `BridgeRetainedBootstrapProvider` so `getBridgeBootstrapState` with `{"sourceChainId":"<id>","retained":true}` returns that list, and `BridgeBootstrapSupport.specForRequest` accepts the retained request only with a `sourceChainId` (rejecting epoch/latestFinalized combinations). `helper/prod/reset.md` and `helper/prod/reset-order.md` now require listing every retained checkpoint oldest first and setting the exact full value on every node. |
| **3 (low)** `bootstrap()` returns the highest configured segment but L1 epoch-0 validation used it as the genesis set | Added `BridgeLightClientStore.genesisBootstrap` (explicit epoch-0 segment selector); `L1CrosstangleHandler.chainValidatorSetAt` epoch-0 fallback uses it, and `bootstrap()` is documented as the active (highest-epoch) trust anchor. |

### Verification (this pass)

- Targeted bridge regressions:
  `BridgeBootstrapSupportTest` 6 tests, `BridgeBootstrapStartupTest` 14 tests,
  `L1SelfAnchorBranchCheckpointTest` 3 tests, `BridgeRecoveryHistoryReplayTest`
  2 tests, `BridgeCheckpointBootstrapRecoveryTest` and
  `BridgeLightClientStoreTest` passed, 0 failures/errors.
- `BridgeBootstrapStartupTest#repeatedRecoveryAdvancesRetainEveryCheckpointAndFreshNodeVerifiesIntermediateProof`
  advances twice (`0|5|10`), checks the retained-list endpoint output, has a
  fresh node configured from that list verify a proof starting at epoch 5, and
  confirms `0|10` fails the same proof; it also asserts `recentTrustedStates`
  carries epochs `[10,5,0]`.
  `BridgeBootstrapSupportTest#retainedBootstrapRequestListsSegmentsAndValidatesArguments`
  covers the retained request validation.
- Mutations: emitting only the active bootstrap segment failed the new
  multi-advance test; reverting the epoch-0 fallback from `genesisBootstrap` to
  `bootstrap()` failed
  `L1SelfAnchorBranchCheckpointTest#epochZeroValidatorSetFallsBackToGenesisSegmentNotARecoveryCheckpoint`.
- `mvn -q -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `helper/prod/reset-guards-test.sh` -> pass.
- Full contract verification with an isolated PostgreSQL 16 instance:
  `DB_HOSTNAME=127.0.0.1 DB_PORT=61543 DB_USERNAME=root DB_PASSWORD=test1234 DB_NAME=layer0v32 mvn -B -Pcontract -Dmaven.test.failure.ignore=true verify`
  ran all 10 modules in 31:33 min. Totals **3019 tests, 2 failures, 1 error,
  27 skipped**: bigt-ai-core 590 (8 skipped), bigt-ai-servercore 1386 + 16 IT,
  bigt-ai-bridge 294, layer0-server 287 (10 skipped) + 98 IT (1 skipped),
  l1-order-server 245 (8 skipped) + 3 IT, l1-payment-server 4,
  l1-social-server 62, bigt-ai-evm 27, l1-contract-server 7.
  `-Dmaven.test.failure.ignore=true` was required so the modules after
  layer0-server would run; the run is therefore not a clean all-green verify.
  The three failures are outside the bridge code:
  - `AttestationStallReproIT#laggardVoteFarBelowChainEpochMustStillCount`
    (`chain stalled before reaching cl 320`). It reproduces in isolation. At
    chainlength 193 the inactivity leak applied at epoch 5 has lowered both
    test validators' `stake_deposits.amount` from `MIN_STAKE` (1e12) to
    719,101,123,595, below `MIN_STAKE`; `StakeWeights.capActiveValidators`
    filters both out, so the bootstrap active set is empty and every following
    beacon is rejected. This is in the concurrent staking seat/leak work, not
    the bridge.
  - `GenesisGateMatrixIT#theWholeMatrixIsGenesisCorrectAndConvergent`
    (`one real STAKE applies at epoch 0 under the churn cap, plus the genesis
    seed ==> expected: <2> but was: <5>`). It also reproduces in isolation; it
    is in the concurrent staking genesis/active-set changes.
  - `UserdataL1Test#testSaveUserDataWithECKey` (NPE `contactInfo1` is null)
    passed when rerun alone (`mvn -B -Pcontract -pl l1-social-server -am
    -Dtest=UserdataL1Test ... test`, 3 tests, 0 failures/errors), so it is a
    full-run timing/ordering flake rather than a bridge regression.

## Thirty-third pass (2026-12-27): latest review finding 1 addressed

Baseline: `5b550e98e` (HEAD after the concurrent staking edits settled:
`8302afff2`, `73471ebc6`, `951a831d3`, `a59557395`, `ad57ff1fa`, `5b550e98e`).
No production deployment, fresh-genesis cut, image push or node reset was run
from agent work. No consensus acceptance rule or schema changed by this pass.

| Finding | Fix / evidence |
|---|---|
| **1 (high)** acceptance criterion 7 still unmet: full contract verification was recorded with failures | The concurrent staking edits that produced the three failures settled and committed. `8302afff2` funds `AttestationStallReproIT`'s validator at `MAX_EFFECTIVE_BALANCE` so the inactivity leak cannot reduce it below `MIN_STAKE`, and updates `GenesisGateMatrixIT` to the shared minimum churn of 4 (all four real STAKEs apply at epoch 0 plus the genesis seed = 5 rows, none churn-deferred). Targeted reruns passed: `AttestationStallReproIT#laggardVoteFarBelowChainEpochMustStillCount` and `GenesisGateMatrixIT#theWholeMatrixIsGenesisCorrectAndConvergent` -> 2 tests, 0 failures/errors; the full `l1-social-server` module -> 62 tests, 0 failures/errors including `UserdataL1Test#testSaveUserDataWithECKey`. A clean full `mvn -B -Pcontract verify` with PostgreSQL and no failure-ignore flag then passed as recorded below. |

### Verification (this pass)

- Full contract verification against PostgreSQL 16.9, fresh database
  `layer0v36`, **without** `-Dmaven.test.failure.ignore=true`:
  `DB_HOSTNAME=127.0.0.1 DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234 DB_NAME=layer0v36 mvn -B -Pcontract verify`
  -> **BUILD SUCCESS**, 34:32 min, all 10 modules SUCCESS, **3022 tests,
  0 failures, 0 errors, 27 skipped**: bigt-ai-core 590 (8 skipped),
  bigt-ai-servercore 1389 + 16 IT, bigt-ai-bridge 294, layer0-server 287
  (10 skipped) + 98 IT (1 skipped), l1-order-server 245 (8 skipped) + 3 IT,
  l1-payment-server 4, l1-social-server 62, bigt-ai-evm 27,
  l1-contract-server 7. (A stale 04:01 `RemoteBridgeDrillIT` surefire report,
  excluded by the pom and not executed by this run, was excluded from the
  report counts; Maven's own per-module summaries match the totals above.)
- `mvn -q -DskipTests package` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`.
- `git diff --check` -> clean.
- `helper/prod/reset-guards-test.sh` -> 84 passed, 0 failed.
- Earlier in this pass, while the penaltysink wave was still settling, an
  isolated worktree at `a59557395` also completed a clean
  `mvn -B -Pcontract clean verify` against a fresh PostgreSQL database:
  3021 tests, 0 failures, 0 errors, 27 skipped. The final result above is on
  the settled HEAD including the later staking commits.
- C6, C7 and C8 remain explicitly open approval/operator release gates:
  per-L1-generation bootstrap replay, the deployed-stack
  `RemoteBridgeDrillIT -Dbridge.drill=true` drill, and vault M-of-N
  withholding liveness. No production cut, reset, image push or deployment
  was performed from agent work.

## Triage of the 19:06 UTC chainscheck alert (2026-12-27, 1 FAIL / 19 WARN)

Read-only production investigation; no production deployment, image push or
node reset was run from agent work. Re-running
`checkchains.sh --no-email --no-kafka --no-rate --since 1h` at 19:43 UTC showed
the same critical condition plus the warnings below.

### Critical: `orderhk1` API timeout, not a dead Caddy/TLS endpoint

`curl https://orderhk1.bigtangle.org/` succeeded (HTTP 200) and hk1004's Caddy
was active with both sites loaded, while `POST /getChainNumber` took 9-15 s
and Caddy logged client-aborted `499` responses at ~9.5 s. `checkchains.sh`
uses a 10 s curl deadline, so it reported `000 (connect/TLS failed)` and then
`ORDER orderhk1: no chain head reported`. The ORDER container was healthy and
its store accepted connections.

The real cause is ORDER CPU/GC saturation in the deployed `0.6.128` image:
`jstack` on s1001 showed `pos-epoch-1` and `pos-chain-driver` both inside
`SettlementReferences.rewardStep` walking reward ancestry by reading and
parsing full beacon blocks from PostgreSQL. GC ran ~8 young pauses/s
(~700 MiB allocated per 120 ms), keeping 2-3 cores busy and delaying
`getChainNumber` to 7-13 s on all ORDER nodes. The memoization fix
`7ae2acb44 perf(pos): memoize immutable reward-chain ancestry steps` is on
`main` but was authored after the running `0.6.128` images were built, so it
is not deployed. A new ORDER image with that commit (rolled one node at a
time) removes the blocking walks.

### Warnings

- **`eu1`/`eu2 api: 1866 failed requests >= 100`**: counts on L0 `0.6.125`
  were 1380/h `getBridgeUpdate` + 486/h `getBalances`. L0 `0.6.125` is the
  old branch (no `ReqCmd.getBridgeUpdate`; returns errorcode 100 with a stack
  trace) while ORDER `0.6.128` sends the new paged `getBalances` map body,
  which the old L0 rejects with `MismatchedInputException` (errorcode 100).
  `eu3.bigtangle.org` (also in `ANCHOR_L0URLS`) points at s2001 where Caddy
  answers 502; it is not a monitored L0 node, so its failures are not in this
  warning.
- **Fixed on `main`**: `BridgeService.getRemoteBalances` now falls back once
  from the paged map body to the legacy JSON-array body when an endpoint
  answers with an unsupported-request errorcode; the legacy response branch
  (no `hasMore`) was already present. New test:
  `BridgeBalanceEndpointMergeTest#legacyArrayOnlyL0FallsBackFromPagedBodyAndMints`.
  The remaining `getBridgeUpdate` errors are inherent to old L0 lacking the
  command; they stop when L0 runs an image with the RPC (`0.6.126+`, which
  returns 404 at DEBUG for unknown commands) or after the coordinated reset.
- **API latency (`ordereu1`/2 ~7 s, social ~3-4 s, hk1)**: same ORDER
  GC/CPU pressure above; SOCIAL is bumped on the shared hosts.
- **ORDER forks ~48-50 sibling chainlengths in last 100** on all three nodes:
  consistent across nodes, no `>=2 confirmed` row at one height; tracked as
  the existing fork-metric warning, not a divergence.
- **`hk1003` / `hk1004` root disk 80% / 82%**: operator cleanup item.

### Verification (this pass)

- `mvn -q -pl bigt-ai-bridge -am -Dtest=BridgeBalanceEndpointMergeTest
  -Dsurefire.failIfNoSpecifiedTests=false test` -> 14 tests, 0 failures,
  0 errors (includes the new legacy-L0 fallback test).
- `git diff --check` -> clean.
- No production deployment, image push or node reset was performed.

## Triage of the 21:05 UTC checkinfra `LOAD HIGH` on hk1004 (2026-12-27, read-only)

`checkinfra.sh` paged `[LOAD HIGH] hk1004 (43.135.48.72): load1 4.37 > 2x2 cores`
at 21:05 UTC. Read-only investigation ran 21:54-21:59 UTC; no deployment, image
push or node reset was performed. This is the same root cause as the 19:06 UTC
chainscheck triage above: the deployed ORDER `0.6.128` predates
`7ae2acb44 perf(pos): memoize immutable reward-chain ancestry steps`.

### Evidence

- **hk1004 host (2 cores)**: load1 2.35-3.61 (15-min 3.3-3.4), CPU 60-70 %
  user + 22-24 % system (~12 % idle), mem 2.94/3.72 GiB, MemAvailable
  780-850 MiB, swap 1.32/4.03 GiB, root disk 82 % (54/69 G).
- **Top processes**: `l1-order-server` (`0.6.128`, started 16:30:32Z, restarts
  0) 88-96 % of one core and 651 MiB; `l1-social-server` ~2-6 % / 1.0 GiB;
  `minio` ~4 % / 464 MiB; `social-pg` bursts up to ~31 % during the 5-min
  checkpoints.
- **Rising trend (`sar` daily averages)**: load1 0.93 (12-24) -> 1.50 (12-25)
  -> 2.00 (12-26) -> 4.27 (12-27); CPU %user 13 -> 31 -> 45 -> 64. Growth
  tracks the ORDER chain, matching the un-memoized reward-ancestry walks.
- **ORDER nodes all under pressure**: ordereu1 142 % CPU / API 6.1 s,
  ordereu2 206 % / 6.4 s, orderhk1 96 % / API timed out at the 10 s probe
  deadline.
- **No divergence/outage**: `checkchains.sh --chains ORDER,SOCIAL --no-kafka
  --no-email --rate-window 30` (21:56-21:59 UTC, rate stage cut by the 180 s
  timeout): ORDER cl 3648..3650 spread 2 <= 8, confirmed heads agree at
  cl 3648; SOCIAL cl 367457..367459 spread 0; 0 mempool, 0 slashing, 0 log
  errors, no container restarts.

### Operator follow-up (not run from agent work)

Build and push an ORDER image containing `7ae2acb44` (version bump plus
`tag.sh`), then roll `IMAGE_TAG=<new> helper/prod/prod-order.sh up` one node at
a time. hk1004 root disk at 82 % is a separate cleanup item.

## Rollout of ORDER `0.6.128-hotfix1` and hk1004 recovery (2026-12-27/28 UTC)

The first deploy attempt built `main` as `0.6.129`; that branch carried unrelated
fee-market/consensus changes, hk1004 never attested under it (`consensus
parameter mismatch`) and forked locally. The `0.6.129` tag was therefore not a
valid release. The corrected hotfix is built from `v0.6.127^{commit}` plus only
`89c67d654`, `7ae2acb44` and the `0.6.128` version bump
(local branch `hotfix/order-0.6.128-memo`, commits `a80f09426`, `c74544c51`,
`832fade8f`), published as
`ghcr.io/bigt-ai-platform/l1-order-server:0.6.128-hotfix1`; `:latest` now
points at it. The bad GHCR `0.6.129` tag must not be used. Local tag `v0.6.129`
was deleted and its version-bump commit reverted on `main`.

Recovery used the pre-change canonical backup
`/var/backups/ordermatch-pre-0.6.129-20261227T2220Z.dump.gz` (all three hosts,
gzip/pg_restore verified). Notes for future restores:

- the backup contains a stale `lockobject` `sync` row; it blocks periodic sync
  for `syncrate*100` ms (~83 min at 50000). Delete the `sync` row after restoring
  / after replacing a container, and never delete the live `chain` row.
- after restore hk1004 briefly reconnected old fork blocks (3664 `9b5fcc20…`)
  served by peers as referenced DAG blocks; GHOST oscillated until canonical sync
  reached ~3701 and the finality anchor advanced. Avoid letting a restored node
  become service-ready behind the finalized head (readiness timeout is 3 min in
  `prod-order.sh`) or it can propose/sign on a stale branch.

Rollout order and verification:

- `hk1004` (index 2) restored from the 22:20 backup and started on
  `0.6.128-hotfix1`; it caught up and matched the mesh finality.
- `s1001` (index 0) rolled first (its validator stake is 28.875B; stopping it
  keeps the other two above the 2/3 effective-stake threshold), then
  `s2001` (index 1). Both `up-one` runs passed the finality gate after clearing
  the stale `sync` lock row.
- Final snapshot 00:19:57 UTC: all three nodes run `0.6.128-hotfix1`;
  common finalized epoch 465, block `b056f9e2…`, finalized chainlength 3720,
  justified epoch 466; confirmed heads 3738/3736/3737 (s1001/s2001/hk1004) along
  one parent chain. Loads 2.38 (8 cores, s1001), 3.32 (8 cores, s2001),
  2.05 (2 cores, hk1004), down from 4.37 alert / 7-9 earlier. s1001/s2001
  attestations resumed at slots 22126731/22126724.
- **Slashing consequence:** the 22:20 backup had all three stake deposits
  `slashed=f`; during the recovery hk1004 signed a conflicting attestation at
  slot 22126586 on the old fork `9b5fcc20…`, and peers produced two
  `BLOCKTYPE_SLASHING` blocks at height 3710 (~23:45:45 UTC). The hk1004
  validator deposit (`050101010a20ce00…`, raw stake 25265624235) is now
  `slashed=t` with withdrawable epoch 1487 on all nodes, effective stake 0;
  hk1004 continues as a healthy observer (`deposit not active yet` for duty
  attestations). Active validators are s1001 and s2001; a replacement validator
  must be registered/staked or the slashed validator identity replaced. This
  cannot be undone by hotfixing software.

Follow-ups: delete/ignore GHCR `0.6.129`; monitor hk1004 load and hk1004 root
disk (82 %); register a replacement validator; keep `hotfix/order-0.6.128-memo`
for audit (not pushed to origin).

## 2026-12-28 09:07 UTC follow-up: hk1004 catch-up and historical slashing alert

The next `chainscheck` run raised CRITICAL on two independent signals:

- **Two permanent slashing blocks** (chainlengths 3711 and 3712, block hashes
  `2d2265…` and `d956b8…`). These are the same canonical evidence blocks from
  the 2026-12-27 fork/equivocation incident described above, not a new
  equivocation; peers still have the matching `txreward` rows.
- **hk1004 about 692 blocks behind** (chainlength ~4975 vs 5672). Since hk1004
  is the slashed observer (effective stake 0), live reconnection could not
  close the gap quickly: logs showed `chain-connect deferred`, missing
  referenced blocks, and roughly 2 s per block connect while the mesh advanced.

Recovery (2026-12-28 UTC):

- Backed up hk1004's stale database to
  `/home/cui/hk1004-pre-catchup-20261228.dump` (179 MB).
- Dumped canonical state from s2001 to
  `/home/cui/ordermatch-s2001-canonical-20261228.dump` (187 MB).
- Restored the s2001 dump into hk1004, dropped/recreated `ordermatch`,
  analyzed, cleared the stale `sync` row in `lockobject`, and restarted
  `0.6.128-hotfix1`.
- During index warm-up hk1004 logged transient `PubkeyLookupException`
  (`attester key not indexed yet`); these stopped by 09:20:12 UTC.
- At 09:23:36 UTC all three nodes reported confirmed chainlength 5717 with
  empty queue. At 09:24 consensus was 5718/5719/5719
  (s1001/s2001/hk1004), finality agreed at finalized epoch 711 / finalized
  chainlength 5688. The 09:26 ORDER check reported nodes at 5728..5729
  (spread 1), confirmed heads all at 5728, finalized chainlength 5712
  (finalized epoch 714), 4.0 blocks/min, mempool 0; hk1004 disk remains a WARN
  at 82%.

Monitoring adjustment:

- `checkchains.sh` now limits the slashing FAIL count to
  `SLASHING_WINDOW` chainlengths (default 1000). Historical canonical slashing
  evidence (3711/3712) no longer pages every run; any new slashing block inside
  the window still FAILs. The 09:24 check shows `slashing 0` under this window
  and passes consensus/advance checks.
- The remaining 1 h log FAIL for hk1004 was the warm-up
  `PubkeyLookupException` burst; a `--since 5m` rerun showed 0 errors and left
  only the hk1004 disk WARN. The 1 h alert clears by about 10:20 UTC.

Disk cleanup and final verification (09:32-09:33 UTC):

- Reclaimed hk1004 root disk with `journalctl --vacuum-size=300M` (1.2 GB),
  `docker image prune -af` (10.58 GB unused images), and `docker builder prune`
  (82 MB). Root usage dropped 82 % -> 64 % (43 GB / 69 GB); the five running
  containers (l1-order-server, l1-social-server, social-pg, dai-vpn, minio)
  stayed healthy.
- Final `checkchains.sh --chains ORDER --since 5m` at 09:33 UTC:
  `All chains healthy (ORDER, 3 nodes)`. All three nodes at chainlength 5752
  (spread 0, confirmed heads agree), s2001/hk1004 finalized chainlength 5736
  epoch 717 (s1001 one epoch behind), 6.0 blocks/min, mempool 0, slashing 0
  under `SLASHING_WINDOW`, logs 0 errors, hk1004 disk 64 %.

Unrelated L0 warning triage: the earlier `eu1 api` warning was still present
under the ANSI-stripped 1 h scan (2214 errors, 30-40/min) and is external
client noise from `85.214.37.95` and `85.215.91.140`: legacy
`ReqCmd.getBridgeUpdate` has no enum constant on this server, and `getBalances`
sends a JSON object where an array is expected. The L0 container is healthy
(`l0-server Up 47 hours (healthy)`), and no L0 deployment change was made.
