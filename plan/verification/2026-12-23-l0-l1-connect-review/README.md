# L0/L1 connect review fixes (2026-12-23)

## Previously implemented scope (before the 2026-12-24 approval)

| Finding | Change |
|---|---|
| C2 (startup guard) | `BridgeService.validateIssuanceMatchesChain`: an active bridge refuses to start with M-of-N issuance keys or an issuance key that does not match `ChainIssuanceKey`. |
| H1 (retry isolation) | `PegOutRetryService` catches failures per anchor and logs chain, height and block hash; one malformed burn no longer blocks later peg-outs. |
| H2 (watcher trust) | `AnchorWatcherService` refuses to poll/adopt/downgrade L0 anchors unless `bridge.trustedL0Source=true` (fail closed when unset). |
| M1 (L0-visible change, approved 2026-12-24) | `BridgeService.findVault` resolves only the exact canonical `<pegInBlockHash>:0` (or `<utxoBlockHash>:0` for legacy rows without a containing block) vault output reference. Its production caller is `BridgeService.processPegOut`, which runs on L0 through `L0AnchorHandler`, `DispatcherController` and `PegOutRetryService`; the user approved this L0 behaviour change under `AGENTS.md`. |
| M2 (chain-derived finality) | `AnchorWatcherService` replaced the in-memory Casper checkpoint check with `CasperService.finalizedAnchorOnAncestry` on the local confirmed tip; unreadable ancestry defers the reorg. |
| M3 (decoder bounds) | `L1CrosstangleHandler.decodeSignatureList` bounds signature count, per-signature length and total size, and rejects truncated containers before allocating. |

## Verification run

- `mvn -q -pl bigt-ai-bridge -am -DskipTests package` -> exit 0
- `mvn -q -pl bigt-ai-bridge test` -> exit 0, 56 tests, 0 failures (includes new tests:
  `BridgeIssuanceConfigGuardTest`, `PegOutRetryIsolationTest`,
  `AnchorWatcherTrustTest`, `AnchorWatcherFinalityTest`,
  `BridgeVaultRefCanonicalTest`, expanded `IssuanceSignatureListTest`)
- `mvn -q -DskipTests package` (all modules, test compilation included) -> exit 0
- `mvn -pl l1-order-server -Dtest=OrderCrosstangleHandlerTest test` -> exit 0, 5 tests, 0 failures
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`

## Approved L0/consensus implementation (2026-12-24)

The user explicitly approved the pending items (L0 `findVault`, C3 pending-release storage, C1/H3 burn design, C2/M1/M4 consensus changes with a new genesis, and the production trust-flag rollout). These are implemented in this working tree:

| Item | Implementation |
|---|---|
| C1 burn transaction | New `BridgeBurnInfo` data payload (chainId, canonical vaultRef, L0 recipient, amount, tokenIdHex). `L1CrosstangleHandler.validateConservation` requires a burn tx to destroy EXACTLY the declared amount of the declared token, conserve every other token exactly, and have an input supplying the burned amount. `MempoolService`/`BlockSaveService` classify and batch `BridgeBurnInfo` as `BLOCKTYPE_CROSSTANGLE` so burns reach the L1 handler. |
| H3 multi-burn anchors | `LayerAnchor` binary format is v2 with a bounded burn list (v1 still readable); `AnchorBurnList` stores one legacy burn as a JSON object and multiple burns as a JSON array. `AnchorService.postAnchor` scans confirmed CROSSTANGLE blocks after the last L0-confirmed anchor through the new anchor height, deterministically collects/deduplicates valid `BridgeBurnInfo` txs, and embeds all burns in one signed anchor. `BridgeService.processPegOut` settles each burn in isolation; `L0AnchorHandler` matches a `VaultReleaseInfo` against any burn in the committed list. |
| M1 burn reference canonicalisation | `AnchorService.validateBurn` and `BridgeBurnInfo.validate` require the exact canonical lower-hex 64-character `<blockHash>:0` vault reference (`BridgeVaultRefCanonicalTest`, `L1BridgeBurnValidationTest`). |
| C2 genesis-fixed M-of-N issuance | `NetworkParameters` adds `issuanceChainPubKeys` per chain id and `issuanceChainSignersRequired`; both are part of `canonicalGenesisFixed()`. `ChainIssuanceKey.resolveRule` makes the genesis-fixed rule override node-local `bridge.issuance*` config; when unset it keeps the legacy shipped single-key 1-of-1 rule. `L1CrosstangleHandler` verifies quorum against the resolved rule. `BridgeService` refuses to start an active producer whose configured key set/threshold does not match the chain rule, and rejects single-key config on an M-of-N chain. Production L1 parameter classes pin their shipped single issuance key into the fixed map at construction (1-of-1); custom/test chains with no shipped resource keep the legacy resolver. Paths without a configured fixed rule remain legacy. |
| C3 pending-release storage | `BridgeService` records `<chainId>|<utxoBlockHash>|<utxoIndex>` in `pos_state` service `bridge_pending_release` before saving a release block. The vault stays unspent until confirmation; a retry resubmits the same pending block (or heals an already-confirmed one), a failed save clears the marker, confirmation marks the vault spent and clears the marker, and unconfirmation restores the vault and clears the matching marker. |
| M4 chain script flags | `L0AnchorHandler` owner `scriptSig.correctlySpends` now uses `params.getTransactionVerificationFlags()` instead of `Script.ALL_VERIFY_FLAGS` (`L0CrosstangleFlagsTest`). |
| Trust-flag deployment plumbing | `helper/prod/prod-order.sh` and `helper/prod/prod-social.sh` accept `BRIDGE_TRUSTED_L0_SOURCE=true`, pass it as `BRIDGE_TRUSTEDL0SOURCE=true`, inherit it from the live container on restarts, warn when unset, and only report mint-signing enabled when true. Operators must set it explicitly for production L1 nodes that should mint. |

### New genesis required

C2 adds `issuanceChainPubKeys` and `issuanceChainSignersRequired` to the canonical genesis-fixed parameter digest in `NetworkParameters`, and the bridge uses the v2 `LayerAnchor` burn-list wire format. Every L0 and L1 chain built from this tree must be re-cut from genesis; an existing chain cannot adopt this build in place. Production L1 parameter classes pin their shipped single issuance key into that map (1-of-1), while test/custom chains without a shipped resource keep the legacy resolver.

### Verification run for the approved implementation

- `mvn -q -pl bigt-ai-bridge -am -DskipTests package` -> exit 0.
- `mvn -q -pl bigt-ai-bridge -am -Dtest='net.bigtai.bridge.**' -Dsurefire.failIfNoSpecifiedTests=false test` -> exit 0; includes new `VaultPendingReleaseTest`, `L1BridgeBurnValidationTest`, `BridgeVaultRefCanonicalTest`, `BridgeIssuanceConfigGuardTest`, updated `L1IssuanceLockReferenceValidationTest`.
- `mvn -q -pl l1-order-server,l1-payment-server,l1-social-server -am -Dtest='OrderMatchL1ParamsTest,OrderCrosstangleHandlerTest,PaymentL1ParamsTest,ChainIssuanceKeyTest,SocialL1ParamsTest,SocialIssuanceTest' -Dsurefire.failIfNoSpecifiedTests=false test` -> exit 0.
- Core genesis tests (`ConsensusParameterDigestTest`, `AnchorSignersGenesisTest`, `BridgeVaultGenesisTest`) -> exit 0.
- L0 targeted `BridgeServiceTest,L0CrosstangleFlagsTest` -> exit 0 (new `L0CrosstangleFlagsTest` checks a CLTV-disabled chain accepts a tx that a flags-enabled chain rejects).
- Core classification test updated (`MempoolServiceTest` now asserts `BridgeBurnInfo` maps to `CROSSTANGLE`).
- `mvn -B verify` (all default modules) -> BUILD SUCCESS, 0 test failures/errors; core, servercore, bridge, layer0-server, l1-order-server, l1-payment-server and l1-social-server all passed.
- `mvn -q -Pcontract -DskipTests package` -> exit 0; contract `ContractL1ParamsTest,ChainIssuanceKeyTest` -> exit 0.
- `helper/check-layer-deps.sh` -> `layer-dependency guard: OK`; `bash -n helper/prod/prod-order.sh helper/prod/prod-social.sh` -> exit 0; `git diff --check` -> clean.

### Remaining operational actions / not run

- Re-cut all L0/L1 chains from a new genesis with the new build. Existing chains are incompatible with the C2 genesis digest and v2 anchor format.
- Production L1 nodes that should run the anchor watcher/minting must explicitly set `bridge.trustedL0Source=true` (via `BRIDGE_TRUSTED_L0_SOURCE=true` in the prod scripts) after the rollout. It has no default-true fallback.
- The Docker/user-flow drills require the coordinated deployment image/hosts; those drills were not run on this host.

## Follow-up from the 2026-12-23 review

- `layer0-server` `BridgeServiceTest`: the four vault-guard tests now use the canonical `<pegInBlockHash>:0` vault reference, so the cross-token, partial-burn, frozen-chain and finality checks are reached instead of passing because `findVault` returned null. `testPegOutRejectsCrossTokenBurn` also seeds live foreign-token collateral so the per-token flow backstop cannot mask the token-mismatch guard. Disabling each of the four guards individually makes its target test fail.
- `DispatcherController` manual `processPegOut`: each confirmed anchor burn is now isolated in its own `try`/`catch`; one throwing release no longer aborts the remaining anchors.
- `BRIDGE_TRUSTED_L0_SOURCE` deploy-script plumbing is described above; minting is only logged as enabled when the trust flag is true.
- Nested perm-save deadlock found during verification: `BlockSaveService.saveBlockPermissive` called `updateTransactionOutputSpendPendingDo`, which opens a second database connection even when the caller is already inside an outer connect batch. `BridgeServiceTest#testPegOutReplayCannotDoubleRelease` hung because `L0AnchorHandler.confirm` calls `processPegOut` inside the outer batch and the second connection waited on output row locks held by the outer batch. `BlockStoreService.updateTransactionOutputSpendPendingForBlock` now uses the caller's store/connection when a batch is already active. This is a chain-agnostic block-save transaction-path fix and should be reviewed as such.
- `NestedBatchBlockSaveTest` covers both the nested and standalone spend-pending connection choices.
- Invalid-block recovery with the F7 spend-pending guard: `DoubleBatchStatusIT#testReSubmitFromInvalidBlockBypassesSealedGuard` failed because the transaction's own batch block had marked its input spend-pending, and a non-durable store records no owning transaction hash to distinguish that from a stranger's claim. `MempoolService.reSubmitUnsealed` now lets the recovery-only verification ignore an unattributed live spend-pending claim; the normal submit path still rejects it and durable claims owned by another transaction are still rejected. `DoubleBatchStatusIT` and `MempoolDedupTest` both pass.

### Follow-up verification run

- `mvn -q -pl bigt-ai-bridge -am -Dtest='net.bigtai.bridge.**' -Dsurefire.failIfNoSpecifiedTests=false test` -> 56 tests, 0 failures, 0 errors.
- `mvn -q -pl layer0-server -am -Dtest=net.bigtai.server.test.BridgeServiceTest -Dsurefire.failIfNoSpecifiedTests=false test` -> 21 tests, 0 failures, 0 errors, 1 skipped (the existing quarantined per-token test).
- Guard mutation check on the four updated `BridgeServiceTest` cases: each case fails when its own guard is disabled.
- `mvn -q -pl bigt-ai-servercore -am -Dtest='NestedBatchBlockSaveTest,BlockStoreServiceConnectOrderTest,ConnectFailureDispositionTest' -Dsurefire.failIfNoSpecifiedTests=false test` -> 14 tests, 0 failures, 0 errors.
- `mvn -q -Pcontract -DskipTests package` -> exit 0. Contract-profile tests (`bigt-ai-evm` and `l1-contract-server`) -> 34 tests, 0 failures, 0 errors.
- `mvn -B verify` -> core, servercore, bridge, layer0-server, l1-order-server and l1-payment-server passed. `l1-social-server` had one flaky `UserdataL1Test.testSaveUserDataWithECKey` failure; rerunning all 62 `l1-social-server` tests passed with 0 failures.
- `bash -n helper/prod/prod-order.sh helper/prod/prod-social.sh` -> OK.
- Still not run: the Docker/user-flow drills (require the coordinated deployment image/hosts).
