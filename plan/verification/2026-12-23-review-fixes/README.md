# 2026-12-23 re-review fixes (baseline `799348cc4`)

PostgreSQL-backed red tests were written and run first for all five findings.
Local-hardening C-2 and M-1 are merged on `main`; the three acceptance-rule
repairs C-1, H-1 and H-2 are implemented with their tests on
`consensus/2026-12-23-review-pending-approval` and are NOT merged because
`AGENTS.md` requires explicit user approval for a consensus rule change on an
existing chain.

| Item | Status | Commit | Red log | Green log |
|---|---|---|---|---|
| C-2 GHOST local stake/tip/clock | Merged `main` | `6e8e39c7e` | `red-c2-m1.log` | `green-c2-m1.log`, `green-related.log` |
| M-1 raw-store confirmation reads | Merged `main` | `b78448322`, `91cb32fb7` | `red-c2-m1.log` | `green-c2-m1.log`, `green-related.log`, `green-m1-followup.log` |
| C-1 unconfirmed security token | Pending approval branch | `799afb3e9` | `red-c1-h1.log` | `pending-branch-targeted-green.log`, `pending-branch-related-green.log`, `pending-branch-rebased-green.log` |
| H-1 claim pay gate at chainlength 0 | Pending approval branch | `e2e591cdf` | `red-c1-h1.log` | `pending-branch-targeted-green.log`, `pending-branch-related-green.log`, `pending-branch-rebased-green.log` |
| H-2 policy continuity vs delayed binding | Pending approval branch | `3436b5f01` | `red-h2.log` | `pending-branch-targeted-green.log`, `pending-branch-related-green.log`, `pending-branch-rebased-green.log` |

Red assertions (baseline `799348cc4` or pending branch without the fix):

- C-1 `SecurityUnconfirmedTokenPreConfirmDbTest`: `accepted expected: <[]> but was: <[85df126d...]>`.
- C-2 `GhostForkChoiceLocalStateDbTest`: `expected childB head ... but was: branchA head` (node X with a local unconfirmed STAKE row, different confirmed tip and wall-clock slotsight chose A).
- H-1 `SecurityClaimPayChainlengthZeroDbTest`: `expected: <false> but was: <true>` at chainlength 0.
- H-2 `StablecoinPolicyDelayContinuityDbTest`: `expected: <true> but was: <false>` for v2 naming confirmed v1 while v1 is not yet binding.
- M-1 `RawStoreConsensusReadGuardDbTest`: `accepted expected: <[policy-accepted]> but was: <[]>` (node X's local confirmed policy row vetoed a transfer that node Y accepted).

Fixes:

- **C-2:** `GhostService.executeGhost` derives LMD votes from the stored reward
  DAG below the chain-derived fork-choice root instead of the node's confirmed
  tip, weights each vote by the active stake of the branch its target names
  instead of the local stake row, uses the same branch-derived authority in
  `processAttestation`/`observeBeacon`, and no longer applies the wall-clock
  `slotsight` proposer boost. The confirmed-tip read remains only as a
  readability probe (FC-N7). No activation gate.
- **M-1:** `ReferenceVerdicts.effectiveStore` now exposes only branch-confirmed
  facts: local confirmed/Invalid flags for blocks not accepted on the branch are
  normalized away, branch-accepted references derive their confirming
  chainlength from the cumulative branch summary, and direct
  `preConfirmAllows` calls wrap raw stores in the same overlay using the branch
  summary at the ancestry anchor. Follow-up `91cb32fb7` preserves the previous
  raw-store read for legacy callers that supply no ancestry anchor. No
  activation gate.
- **C-1 (pending):** `SecurityActionSupport.latestToken` returns only a
  confirmed token; the unconfirmed local-row fallback is removed.
- **H-1 (pending):** `SecurityClaimHandler.validate` applies the pay-chainlength
  gate for every non-negative chainlength, including 0.
- **H-2 (pending):** `StablecoinPolicyHandler.checkPreConfirm` compares
  `previousPolicyHash`/version against the highest confirmed policy on the
  ancestry (`activePolicy(..., Long.MAX_VALUE, ...)`), while transfer
  enforcement keeps the delayed binding view.

Verification:

- Related servercore suites: 79 tests, 0 failures (`green-related.log`).
- Pending branch (rebased onto the verified `main`): targeted 4 tests incl.
  `RawStoreConsensusReadGuardDbTest`, 0 failures (`pending-branch-rebased-green.log`);
  related suites 31 tests, 0 failures (`pending-branch-related-green.log`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0 (`package.exit`, `package.log`).
- `mvn -B -ntp clean verify` on `main` (`91cb32fb7`): **BUILD SUCCESS**, exit 0,
  all 8 modules (`mvn-verify.exit`, `mvn-verify.log.gz`). Executable jar SHA-256
  `81acea483616a1cd11705bf9b34c4ddb9205345b7a9f6fd9abebfa105ff3b04c`
  (`jar-sha256.txt`). The intermediate red full verify that exposed the
  unanchored `VetoReferenceParityIT` regression is retained in
  `failed-full-verify-before-m1-followup.log.gz`.
- Docker acceptance gates (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`) were NOT run:
  Docker daemon is unavailable on this host. They remain open acceptance items.
  C-2/M-1 touch the shared L0/ORDER image and require one coordinated image on
  every node; no activation epoch/height was added.

## Working-tree remediation - 2026-12-22 (all five findings + carried audit first pass)

Working tree on `main` (baseline `c677aaa84`) now contains all five fixes and
the first local-hardening remediation pass from the carried "Not covered"
audit. **C-1, H-1 and H-2 are still consensus acceptance-rule repairs**: they
are implemented and tested here but require explicit user approval, a fresh
L0/ORDER genesis (or an explicitly designed migration) and one coordinated
image before merge/deployment. C-2 and M-1 are local hardening. No activation
gate was added.

Evidence in `working-tree-20261222/`:

- `targeted-audit-regressions.log` - targeted run covering the updated
  real-path regressions and audit fixes: `P2PRelayVoteKeyTest` 3/0/0/0,
  `SlashingHistoryPruningTest` 3/0/0/0, `AttestationVoteKeyTest` 2/0/0/0,
  `PoSTest#testCasperProcessVote+testFarFutureGateUsesConfiguredSlotInterval`
  2/0/0/0, `AttestationStallReproIT#laggardVoteFarBelowChainEpochMustStillCount`
  1/0/0/0, `L1CrosstangleHandlerTest` 16/0/0/0,
  `AttestationPersistenceRetryDbTest` 1/0/0/0,
  `CrosstangleIssuanceReplayDbTest` 2/0/0/0.
- `bridge-replay.log` - first green bridge replay/quarantine run.
- `check-layer-deps.log` - `layer-dependency guard: OK`.
- `mvn-verify-final.log.gz`, `mvn-verify-final.exit` - final full Maven gate:
  **BUILD SUCCESS**, exit 0, 28:13 min, all 8 reactor modules (core 529,
  servercore 1180 + 16 failsafe, bridge 26, layer0 238 + 97 failsafe,
  l1-order 223 + 3 failsafe, l1-payment 3, l1-social 61; failures 0,
  errors 0). Final layer0 jar SHA-256
  `ddcc4fc4123799559cb9799a03d8c9fbb04165214db5efc9d4fa51619192e3f3`
  (`layer0-jar-sha256.txt`). Two earlier full runs were red: the first on
  `VetoedReferenceCapTest` (missing branch anchor after M-1), the second on
  `PoSTest.testLmdSameHeadRevoteDoesNotDoubleCount` (unstored vote target now
  carries zero weight under C-2). The test was anchored on real stored reward
  blocks and the final full run is green.

Current per-finding regression status: `SecurityUnconfirmedTokenPreConfirmDbTest`
1/0/0/0, `SecurityClaimPayChainlengthZeroDbTest` 1/0/0/0,
`StablecoinPolicyDelayContinuityDbTest` 1/0/0/0,
`RawStoreConsensusReadGuardDbTest` 1/0/0/0,
`GhostForkChoiceLocalStateDbTest` 1/0/0/0,
`GhostForkChoiceRealPathIntegrationTest` 2/0/0/0. The real-path tests use the
real proposer/`ServiceVerifyReward` confirm path on PostgreSQL; `PoSTest`
(including the LMD same-head-revote test, anchored on two stored reward
blocks) and `AttestationStallReproIT` were updated to vote for stored branch
blocks because C-2 now gives unstored gossip targets zero weight.

Audit findings fixed in this pass: `processVote` dedup commits after durable
writes; `SlashingService` does not prune against a newest target when the chain
epoch read fails; Kafka/P2P vote dedupe keys are bounded signature digests,
checked after `withinByteBounds`, and P2P no longer drops relays on the local
pubkey cache or chain-tip window; `L1CrosstangleHandler` classifies deterministic
vs store failures, defers missing input UTXOs, rejects duplicate inputs, runs the
issuance replay guard in shared pre-confirm, and cannot overwrite a recorded
issuer. Remaining audit findings (node-local confirmation gates in
`ServiceVerifyReward`, bootstrap/beacon-window values, `revertInactivityLeak`
unwind classification, P2P/Kafka perimeter bounds, genesis-fixed bridge/parameter
values) are recorded in `plan/consensus-review-2026-12-23.md` with their
approval/design gates; they are not silently changed.

## Residual M-1, C-2 and local-cache follow-up

The residual node-local leaks in the working tree were fixed after the full
run above, so `mvn-verify-final` is superseded for current artifact identity.
The current evidence is in `working-tree-20261222/`:

- M-1: `ReferenceVerdicts` sets or clears token confirmation from branch facts
  only for every row, including missing local issuance bytes. New
  `ReferenceVerdictsTokenConfirmationOverlayTest` failed on baseline and
  passes in `residual-m1-c2-red.log` and `residual-m1-c2-green.log`.
- C-2: observed votes retain their source beacon hash, merge into GHOST only
  when the source beacon is stored in the reward DAG, are observed only after
  connect, and are purged on `GhostService.rejectBlock`.
  `GhostForkChoiceLocalStateDbTest.unstoredAndRejectedSourceBeaconsCannotChangeGhost`
  failed on baseline and passes in the same red/green logs.
- Local cache shortcuts: `ServiceVerifyReward` no longer skips required-block
  dependency checks for locally validated transactions, and
  `ServiceBaseConfirmation` no longer returns early from missing-dependency
  checks on the local validation cache. `SweepMissingDependencyIT` failed on
  baseline in `residual-cache-shortcut-red.log` and passes 3 tests in
  `residual-cache-shortcut-green.log`.
- Fixtures `StablecoinPolicyDelayContinuityDbTest`,
  `UnconfirmedParentConflictTwoNodeDbTest` and
  `SecurityClaimPayChainlengthZeroDbTest` now create real stored token blocks
  required by the stricter dependency check. The first residual full verify
  was red on those fixtures (`mvn-verify-residual-failed.log.gz`).
- Final full `mvn -B -ntp verify`: **BUILD SUCCESS**, exit 0, 27:26 min, all 8
  modules, failures 0 and errors 0 (`mvn-verify-residual2.log.gz`,
  `mvn-verify-residual2.exit`). Totals: core 529 (8 skipped), servercore 1182
  surefire + 16 failsafe, bridge 26, layer0 238 (10 skipped) + 98 failsafe
  (1 skipped), l1-order 223 (8 skipped) + 3 failsafe, l1-payment 3,
  l1-social 61.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`
  (`check-layer-deps.log`).
- Final jars: `review-fix-jars-sha256.txt` records servercore
  `66431d1e687f9ab96de372b8f7d8d6e142828c741887ec415c52df7eccc3f873` and
  layer0 `ddcc4fc4123799559cb9799a03d8c9fbb04165214db5efc9d4fa51619192e3f3`.
- Docker-only acceptance gates and exact image/jar parity remain unrun on this
  host. C-1, H-1 and H-2 remain approval-gated. Other carried consensus-visible
  reads and parameter/genesis findings remain open as listed in
  `plan/consensus-review-2026-12-23.md`.

## Carried bridge node-local read fixes

- `ReferenceVerdicts.branchView` now exposes a branch-scoped store view.
  `L1CrosstangleHandler.checkFull` uses it (explicit branch anchor or nearest
  stored beacon/genesis) so `rejectStablecoinToken` sees branch-confirmed token
  facts only. `L1CrosstangleBranchReadDbTest` covers both directions on
  PostgreSQL: locally confirmed but not branch-accepted (accept), and branch
  accepted with local flag clear (reject).
- `L1CrosstangleHandler.validateConservation` uses
  `networkParameters.getTransactionVerificationFlags()` and the chain-derived
  `StakeService.isGuardedBondOutputAtPosition` with `evaluationEpoch` instead
  of `Script.ALL_VERIFY_FLAGS` and the live `stake_deposits` row.
  `L1CrosstangleBranchReadTest` covers both changes with mocks.
- Evidence: `working-tree-20261222/residual-bridge-reads-red.log` (4 failures
  on baseline) and `residual-bridge-reads-green.log` (20 tests, 0 failures,
  including existing `L1CrosstangleHandlerTest` 16/16).
- Full verify: `mvn -B -ntp verify` **BUILD SUCCESS**, exit 0, 27:37 min, all 8
  modules (`mvn-verify-residual3.log.gz`, `mvn-verify-residual3.exit`). Totals:
  core 529 (8 skipped), servercore 1182 + 16 failsafe, bridge 26, layer0 242
  (10 skipped) + 98 failsafe (1 skipped), l1-order 223 (8 skipped) + 3
  failsafe, l1-payment 3, l1-social 61.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Final jars in `review-fix-jars-sha256.txt`: servercore
  `164d471db46c90861a6cbf8bf2f2b3206d5e629b54a4b4fa54ec6a6b45abcac5`, bridge
  `ced2915ab53e2cfee164e8a4d0e494e353569682e36b9b4dd512ac51be333289`, layer0
  `ddcc4fc4123799559cb9799a03d8c9fbb04165214db5efc9d4fa51619192e3f3`.
- Docker acceptance gates and exact image/jar parity remain unrun. Remaining
  `ServiceVerifyReward` gates, parameter/genesis values, approval-gated C-1,
  H-1 and H-2, and other carried findings remain open as recorded in
  `plan/consensus-review-2026-12-23.md`.

## Remaining chain-derived finality gates and parameter identity/genesis/DNS - 2026-12-22

The user explicitly approved the remaining described consensus/parameter work
in conversation on 2026-12-22 (`aproved`). This pass implements that described
scope: the remaining chain-derived `ServiceVerifyReward` finality/marker gates
and `Layer0Params`/`MainNetParams` shared identity, genesis-tag and DNS values.
No activation epoch, height or legacy path was introduced. These are
genesis-correct changes: every node must run one coordinated image with the new
genesis identity, never a mixed mesh. C-1/H-1/H-2 deployment closure and the
other carried findings listed above remain separately recorded; this pass does
not claim they are closed.

### Fixes

| Area | Fix | Red/green evidence |
|---|---|---|
| Parameter identity | `NetworkParameters.genesisTag()` is now `"pq-2026-10-" + chainId` (with `L0` fallback); `equals`/`hashCode` include class, `id`, `chainId` and `genesisTag`. `Layer0Params`, `Layer0TestParams`, `OrderMatchL1*`, `PaymentL1*`, `SocialL1*` and `ContractL1*` derive chain-specific ids from the mainnet/test id plus `chainId`. `Layer0Params.ANCHOR_CHAIN_PUBKEYS` keys are canonicalized to `SOCIAL`, `PAYMENT` and `L1-contract`. | `ParameterIdentityGenesisDnsTest` (2 failures on baseline), `Layer0ParamsTest` (1), `OrderMatchL1ParamsTest` (1), `PaymentL1ParamsTest` (1), `SocialL1ParamsTest` (1), `ContractL1ParamsTest` (1) failed in `residual-param-finality-red.log` / `residual-contract-param-red.log`; green in `residual-param-finality-green2.log` / `residual-contract-param-green.log`. |
| DNS bootstrap values | `MainNetParams` and `TestParams` ship no all-zero enrtree DNS placeholder. `PeerManagerTest` asserts shipped params have no seed, while a chain-configured seed still falls through to bootstrap. | Baseline `ParameterIdentityGenesisDnsTest` placeholder check failed; `PeerManagerTest` failed in `mvn-verify-param-finality-failed.log.gz`; both pass in `residual-param-finality-green2.log`. |
| Chain-derived finality anchor | Added `CasperService.ChainFinalityAnchor` and `finalizedAnchorOnAncestry(tip, store, slotsPerEpoch)`. It derives the finalized epoch from the tip's own reward ancestry, resolves the epoch-boundary block and fails closed with `TransientCheckException` on an incomplete/unreadable read. Genesis (`BLOCKTYPE_INITIAL`) is its shared position-0 floor. | `ForkChoiceFinalityStillSafeTest` (2 baseline failures) and `ReorgFinalityChainDerivedTest` (expected `DEFERRED`, baseline `ADOPTED` in `residual-reorg-finality-red.log`) are green in `residual-param-finality-green2.log`. The first full verify exposed a genesis-tip regression in `ReorgOutcomeClassificationTest` (2 failures in `reorg-outcome-red.log`); the genesis-floor fix is green. |
| Sibling finality without local Casper state | `GhostService.decideSiblingPreference(store, currentTip, candidateTip, totalValidators, params)` uses `chainDerivedFinalityOnly`; `descendsFromFinalizedAnchor(store, currentTip, candidateTip)` derives the anchor from the current tip's ancestry instead of `getLastFinalizedCheckpoint(store)`. The legacy overload delegates without consulting its `CasperService`. | `ForkChoiceFinalityStillSafeTest.staticSiblingPreferenceIgnoresAnInMemoryFinalizedCheckpoint` and `.chainDerivedFinalizedAnchorVetoesNonDescendantSibling` were red on baseline and pass. |
| Canonical marker and reward-confirmation gates | `ServiceVerifyReward.rewardConfirmedOnCanonicalChain` reads the block's own reward chainlength and `getRewardConfirmedAtHeight`. Replaced local `getRewardConfirmed` marker paths in same-slot, same-chainlength, sibling, branch-awaiting and reorg pre-unwind checks. Reorg monotone-finality guard uses `finalizedAnchorOnAncestry` and static `CasperService.descendsFrom`, not the in-memory checkpoint. | New canonical-row-vs-local-flag cases in `SiblingDecisionUnknownOnUnreadableCountTest` were red with `MissingDependency` on baseline and green; `ReorgFinalityChainDerivedTest` was red on baseline (`ADOPTED`) and green after the guard. |
| `unconfirmBeaconAndInterval` provenance | Only blocks whose `getConfirmingBeacon` names the superseded marker are unconfirmed, plus the marker itself; unbounded height-only unconfirmation is removed. | `UnconfirmBeaconIntervalProvenanceTest` failed on baseline (3 unconfirmed blocks instead of 2) in `residual-param-finality-red.log` and passes green. |

### Verification

- Red-before evidence: `residual-param-finality-red.log` (2 parameter tests, 1 Layer0 id, 1 unconfirm provenance, 2 fork-choice finality tests plus 4 tests/6 errors in sibling gates, 1 order id, 1 payment id, 1 social id), `residual-contract-param-red.log` (contract id), `residual-reorg-finality-red.log` (reorg guard), `reorg-outcome-red.log` (genesis finality regression), and `mvn-verify-param-finality-failed.log.gz` (first full run: 3 servercore failures).
- Targeted green on the final sources: `residual-param-finality-green2.log` - core 6, servercore 32 (`Layer0ParamsTest` 4, `Layer0ParamsCutInputsTest` 2, `PeerManagerTest` 9, `SiblingDecisionUnknownOnUnreadableCountTest` 4, `ReorgFinalityChainDerivedTest` 1, `UnconfirmBeaconIntervalProvenanceTest` 1, `SameChainlengthGateTest` 6, `ReorgOutcomeClassificationTest` 2, `ForkChoiceFinalityStillSafeTest` 3), l1-order 9, l1-payment 1, l1-social 9; all 0 failures/errors. `residual-contract-param-green.log` - contract profile 2 tests, 0 failures.
- The contract module is outside the default reactor; its final probe ran under `-Pcontract`: `residual-contract-param-green.log` (`BUILD SUCCESS`, exit 0), and `contract-package-final.log` / `.exit` packaged the fixed contract profile (`BUILD SUCCESS`, exit 0).
- A server reload interrupted an intermediate full run; it is retained as
  `mvn-verify-param-finality2-interrupted.log.gz` and is not a test result.
- Final full `mvn -B -ntp verify` on the exact source tree: **BUILD SUCCESS**,
  exit 0, 33:20 min, all 8 reactor modules (`mvn-verify-param-finality3.log.gz`,
  `mvn-verify-param-finality3.exit`). Totals: core 532 (8 skipped), servercore
  1189 + 16 failsafe, bridge 26, layer0 242 (10 skipped) + 98 failsafe
  (1 skipped), l1-order 224 (8 skipped) + 3 failsafe, l1-payment 4, l1-social
  62; failures 0, errors 0.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`, exit 0
  (`check-layer-deps-param.log`, `.exit`).
- Final jar SHA-256 values (thin and deployable exec artifacts, including the
  contract profile) are recorded in `review-fix-jars-sha256.txt`. Servercore
  exec `adc0601eca2ca19780ffdfe34a03f0a3ae98cda82a2593f6a358e1a65ad50dfe`,
  layer0 exec `ef0aed2e9f538536833afc3d416c900086be0dfbdc9901b4952e345f22e751f7`,
  order exec `8fbd66d6f1871d45cba259e0aafa4da5fff1e7603b30b04a2b0f181d677b8b9f`,
  contract exec `4774add558bf725ae53728c09635649c3477a3b8aace45eba7d89f40d18231d1`.

Docker-only acceptance gates (`helper/fulltest/run-tests.sh`,
`fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`) and exact
host/container image parity remain **unrun** because Docker is unavailable on
this host. They must run on one coordinated image containing these final jars
before deployment. The all-zero DNS placeholder removal means operators that
need DNS discovery must configure `peer.dnsSeeds` or chain DNS seeds on every
node; no shipped placeholder seed remains.
