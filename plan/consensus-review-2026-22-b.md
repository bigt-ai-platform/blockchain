
## Fourth pass (2026-12-22 critic findings R-1 to R-7)

Baseline: the same uncommitted working tree described above (base commit
`40efb44c95982db3a4c62b69c64644cbc6d296e3`). No commit was created by this
pass, no activation epoch/height or legacy fallback was added, and no
`BlockStoreInterface` or schema change was made.

All new tests were written and run against the untouched tree first. The red
runs are saved under `plan/verification/2026-12-22-consensus-review/` and drive
real stores or the real stream/filter paths.

| ID | Finding | Fix | Red/green evidence |
|---|---|---|---|
| R-1 | Gossip frames were bounded one frame at a time only; 256 connections could pin ~5.4 GiB. `MSG_KAFKA_ADVERT` reached JSON parsing before the 16-entry cap. | `GossipProtocol` now has per-type caps (`MSG_KAFKA_ADVERT` 16 KiB pre-parse, `MSG_TRANSACTION` at `MAX_DEFAULT_BLOCK_SIZE`, `MSG_BLOCK` at `MAX_REWARD_BLOCK_SIZE`, unknown types rejected) and an aggregate in-flight byte budget (`gossip.maxInflightFrameBytes`, default 128 MiB) reserved before `new byte[len]` and released after dispatch. Advert dispatch repeats the cap as defence in depth. | `GossipFrameBudgetTest` failed on the baseline (`anOversizedKafkaAdvertIsRejectedBeforeParsing`, `concurrentInFlightFramesCannotExceedTheConfiguredBudget`) and passes after the fix. |
| R-2 | The 4 MiB body check ran after Spring had already read `@RequestBody byte[]`; no pre-allocation guard existed. | Added `RequestBodyLimit` and `RequestBodyLimitFilter` (`@Order(HIGHEST_PRECEDENCE)`). A declared oversized `Content-Length` is answered with 413 without reading; a chunked or unknown-length body is wrapped by a `ServletInputStream` that returns at most the limit, probes once for EOF, and turns overflow into an explicit 413. `getReader()` uses the same bounded stream. `BaseDispatcherController` keeps its length check through the shared constant. | `HttpRequestBodyBoundTest` failed on the baseline for declared and chunked bodies (`expected 413` / handler reached) and passes after the fix; the under-limit case passes on both. |
| R-3 | `SlotService.rewardVotersFor` required the parent block body; `CasperService.votersForEpoch` returned an empty set when the ancestry chainlength was unavailable. A pruned node could compute no voters while a full node computed the real set. | `rewardVotersFor` anchors on `RewardInfo.prevRewardHash` plus the durable reward row and never requires the parent body; `votersForEpoch` throws `TransientCheckException` when the ancestry position is unavailable instead of returning empty. `DatabaseFullBlockStore.activeStakeDepositsOnAncestry` reads the durable `BranchFacts` beacon fact for a pruned anchor (chainlength, references, previous reward) instead of requiring the block body; `BranchFacts.BeaconFact`/`read` are public for this read. | `RewardVoterPrunedParentDbTest` (real PostgreSQL, two stores: full and pruned parent body) failed on the baseline for full/pruned parity and for the unpositioned ancestry tip; all three tests pass after the fix. The missing-reward-row case defers with `TransientCheckException`. |
| R-4 | `revertInactivityLeak` silently returned on a missing owner row and wrapped a deterministic malformed owner value as a retryable `TransientCheckException`. | Owner read failures are explicitly transient and abort before any destructive write. A missing owner row is an explicit idempotent no-op with a debug log. A malformed or negative owner value logs a warning, deletes only that corrupt alias, and returns so the unconfirm batch cannot retry forever. Other epoch state is untouched. | `LeakRevertClassificationDbTest` (real PostgreSQL): the malformed-owner test failed on the baseline (`Unexpected TransientCheckException`); the missing-owner and unreadable-owner tests pass and cover the explicit outcomes. |
| R-5 | `leakFinalityKey` swallowed every exception and fell back to `boundaryBeacon.getHash()`, turning a read failure into a node-local cache key. | The method rethrows `TransientCheckException` and wraps other failures as one. The legitimate fallback remains only when the boundary derivation returns no freeze position (`null`). | `LeakFinalityKeyFailureTest`: read-failure case failed on the baseline (no exception, local key returned); the normal chain-derived freeze-key case also passes. |
| R-6 | `beaconTimeWindowValid` failed open on a malformed reward header because `rewardParentBlock` returned `null` for both malformed and absent parents. | The check now parses the reward header explicitly: malformed/missing reward data returns false; a missing parent still returns true (dependency solidity defers); genesis/legacy parent without `SlotData` still returns true and is documented as the first-beacon boundary. Configured network-parameter interval and skew are unchanged. | `BeaconTimeWindowMalformedParentTest`: the malformed-header case failed on the baseline (`expected false but was true`); the missing-parent and first-beacon cases pass. `BeaconTimeWindowConsensusTest` continues to cover interval/skew. |
| R-7 | `SecurityActionSupport.latestToken` still read the node-local `Token.confirmed` flag, and the C-1/H-1/H-2 working-tree repairs remained approval/deployment-gated. | `latestToken` now delegates to `StablecoinPolicySupport.latestTokenOnAncestry` with an optional branch anchor; `SecurityActionHandler` and `SecurityClaimHandler` pass `branchAnchorFor(ctx, store)`. `latestTokenForSnapshot` keeps the non-consensus snapshot fallback. The C-1/H-1/H-2 changes remain in the uncommitted working tree only, with no commit, no fresh genesis and no coordinated image; they must not be deployed to a running chain without explicit approval. | `SecurityTokenBranchConfirmationDbTest` (real PostgreSQL): stale raw-store local `confirmed=true` and branch-confirmed local `confirmed=false` cases both failed on the baseline and pass after the fix. `SecurityHandlerTest` fixtures now record canonical confirmation instead of relying on `Token.confirmed`; all 9 tests pass. |

### Fixture updates

- `SecurityHandlerTest.confirmToken` records confirming-beacon provenance and the
  canonical confirmed reward row at height 5 so its mocked stores model the
  consensus confirmation fact. No production behavior was changed for these
  fixtures.

### Verification

- **Red baseline (servercore targeted, first three findings + R-4/R-6):**
  `red-servercore-targeted.log`: `Tests run: 11, Failures: 5, Errors: 0`.
- **Red baseline (l1 security token):** `red-l1-security-token.log`:
  `Tests run: 2, Failures: 2, Errors: 0`.
- **Red baseline (R-1/R-2 hardening):** `red-hardening-targeted.log`:
  `Tests run: 5, Failures: 4, Errors: 0`.
- **Green targeted (new tests plus related security DB tests):**
  `green-targeted-2.log`: servercore `Tests run: 16, Failures: 0`, l1-order
  `Tests run: 13, Failures: 0` (includes `SecurityHandlerTest` 9,
  `SecurityClaimPayChainlengthZeroDbTest`, `SecurityUnconfirmedTokenPreConfirmDbTest`).
- **Green related regressions:** `green-related.log`: `Tests run: 87, Failures: 0,
  Errors: 0` across gossip/dispatcher caps, leak finality/revert, voter epoch/fold,
  stablecoin and security suites.
- **Package build:** `mvn -q -DskipTests package` -> exit 0 (`package.log`).
- **Layer dependency guard:** `helper/check-layer-deps.sh` ->
  `layer-dependency guard: OK` (`layer-deps.log`).
- **Full reactor verify:** **BUILD SUCCESS** in the second run
  (`verify-full-rerun.log`, `verify-full-rerun.exit`: `EXIT=0`), all 8 modules
  green in 27:37. Per-module totals: core 533 (8 skipped), servercore 1226 +
  16 IT, bridge 26, layer0-server 340 (10 skipped), l1-order-server 229
  (8 skipped), l1-payment-server 4, l1-social-server 62 (all 0 failures and 0
  errors; details in the log). The first run (`verify-full.log`,
  `verify-full.exit`: 1) had already passed core, servercore, bridge, layer0,
  l1-order and l1-payment and failed only `l1-social-server`
  `UserdataL1Test.testSaveUserDataWithECKey` with a null `contactInfo1` after
  the async non-chain batch; that test passed 3/3 in an isolated rerun
  (`green-social-rerun.log`) and passed in the full rerun. Treated as a
  pre-existing timing flake in the social test harness, not a consensus
  failure; the whole log is retained.
- **Built jar hashes:** `jars-sha256.txt` records the SHA-256 of the jars
  produced by the passing reactor verify. These are build outputs on this
  host only, not a multi-node image parity check.
- **Docker-only acceptance gates:** **OPEN / NOT RUN** on this host because
  `/var/run/docker.sock` is absent and the Docker API is unreachable
  (`docker-unavailable.log`). `helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
  `seed-outage-drill.sh`, `leak-drill-5.sh`, exact image/jar SHA-256 parity, and the
  production-`Layer0Params` mesh run beyond 4096 beacons remain unverified
  deployment gates.

### Acceptance criteria for this pass

| Criterion | Status |
|---|---|
| 1. Red/green evidence with saved logs | All findings have saved red and green runs under `plan/verification/2026-12-22-consensus-review/`. |
| 2. Gossip aggregate budget and pre-parse advert cap | `GossipFrameBudgetTest` passes; the cap is checked before allocation and before JSON/list conversion. |
| 3. HTTP pre-allocation body bound (declared and chunked) | `HttpRequestBodyBoundTest` passes for declared, chunked, and under-limit bodies. |
| 4. Voter parity and missing-state deferral | `RewardVoterPrunedParentDbTest` passes with real full and pruned stores; no missing-state path returns an empty set. |
| 5. Leak revert classification | `LeakRevertClassificationDbTest` passes for malformed, missing, and unreadable owner rows. |
| 6. Leak finality key classification | `LeakFinalityKeyFailureTest` passes for failure and normal derivation. |
| 7. Beacon window malformed/missing split | `BeaconTimeWindowMalformedParentTest` and `BeaconTimeWindowConsensusTest` pass. |
| 8. Token branch confirmation on raw and branch-scoped stores | `SecurityTokenBranchConfirmationDbTest` and updated `SecurityHandlerTest` pass. |
| 9. Governance for C-1/H-1/H-2 | Still **OPEN**: the repairs are present only in the uncommitted working tree; no commit, approval, fresh genesis record, or coordinated image exists. |
| 10. Repository gates | Package, full reactor verify, and layer guard recorded above; Docker gates remain explicitly open. |
