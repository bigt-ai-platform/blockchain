# L0 consensus review — 2026-12-22 follow-up (canonical confirmation)

Baseline: `40efb44c95982db3a4c62b69c64644cbc6d296e3` (branch `main`).
Working tree: uncommitted local-hardening pass on top of that baseline.
Untracked `helper/prod/order-reset-snapshots/` and
`helper/prod/reset-snapshots/` were left untouched.

Scope and method: reviewed the current consensus code against the open items
from `plan/consensus-review-2026-12-23.md` and the 2026-12-22 candidates, split
by area: beacon identity/validation, stake/slashing/exit, Casper
finality/leak/RANDAO, sync/HTTP/P2P, rewards/sweep/fork choice, anchor/bridge.
Every fixed item below has a PostgreSQL-backed reproduction in
`CanonicalConfirmationConsensusDbTest` that drives the real `CasperService`,
`PosTransitionService`, `StakeService` and `ServiceVerifyReward` paths (no
mock store for the fixed verdict). Evidence logs are retained in
`plan/verification/2026-12-22-review-canonical/`.

**Result: two Critical findings reproduced and fixed as local hardening; no
new consensus rule, activation epoch/height, or legacy fallback was added.**
The carried approval-gated items (C-1/H-1/H-2 deployment closure, bridge
signer/vault redesign), P2P/Kafka perimeter bounds, 12-22 Mediums 25/26/27/30,
and the Docker-only acceptance gates remain open as listed below.
The later follow-up review findings (two High, two Medium) are fixed in the
second-pass section below with PostgreSQL red/green tests; criterion 8
(Docker harness gates on one exact final image) remains explicitly open.

## Critical findings fixed

### C-1. Node-local confirmation flags still decided consensus verdicts

- **Origin:** 2026-12-22 candidate 1; re-read on baseline.
- **Type:** local hardening (chain-derived read; no acceptance rule change in
  the fixed paths).
- **Status:** fixed in this tree.
- **Cause (baseline):**
  - `CasperService.descendsFrom` (`CasperService.java:1400-1470`) fast-pathed
    descent using `getRewardConfirmed(chainAncestor)` and
    `getRewardConfirmed(cursor)`. A stale local `txreward.confirmed` flag makes
    a node accept or refuse a fork-choice descent that peers decide the other
    way.
  - `PosTransitionService.stillConfirmed` (`PosTransitionService.java:352-363`,
    called during unwind and pending-transition drain) read
    `BlockEvaluation.isConfirmed()` to decide whether a STAKE/SLASHING/EXIT is
    still confirmed on another branch. A stale evaluation flag reverts or
    keeps a transition on one node only.
  - `CasperService.revertInactivityLeak.anotherConfirmedOwner`
    (`CasperService.java:6447-6469`) read
    `getBlockEvaluationsByhashs(hash).isConfirmed()` and swallowed every
    exception (`catch (Exception ignored)`). A store read error became "no
    confirmed sibling" and allowed a destructive leak revert (deleting
    `applied_epoch_`/delta rows) while a confirmed sibling still owned the
    epoch.
  - Other consensus-visible sites converted in the same pass:
    `CasperService` checkpoint/finality/mint/leak walk reads (596, 669, 828,
    891, 1144, 1209, 1291, 1307, 6134, 6461, 6722, 7165 on baseline),
    `ReferenceVerdicts` branch summary/validation reads (653, 1025, 1168),
    `ServiceBaseConfirmation` reward-issuance used check (1998),
    `StakeService` validation lifecycle/guard/marker reads (2668, 4289, 4720,
    5836, 6869), `SlotService` proposer parent gate (1609),
    `AncestryFold` genesis terminal checks (457, 1416),
    `ValidatorDutyService` duty-history walk (453),
    `BlockStoreService` confirmed-parent/reference gates (2467, 4224),
    `DatabaseFullBlockStore.requiresValidationLifecycle` (4266).
- **Adversarial scenario:** node A has a stale `txreward.confirmed` or
  `blocks.confirmed` row (mid-supersession/rollback/cache stale). Node A
  answers a fork-choice descent or unwind verdict differently from node B.
  In the leak case a transient DB read failure is converted to a `false`
  verdict and performs a destructive revert that changes stake weights on A
  only. Result: permanent single-node fork / stuck finality / stake divergence.
- **Cost:** none for an attacker; one ordinary node-local state divergence or
  read error is enough.
- **Fix:** added `net.bigtai.server.service.CanonicalConfirmation`, which
  derives confirmation from the unique canonical confirmed reward row at the
  block's own `RewardInfo` chainlength (or the durable reward-row chainlength
  when the body is pruned), never from a per-hash mutable flag. For a
  non-beacon block it uses durable `confirmingbeacon` provenance and requires
  that beacon to be canonically confirmed. Store/read failures throw
  `TransientCheckException`; only malformed or non-reward rows are `false`.
  All listed verdict sites now call this helper. `descendsFrom` also only
  short-circuits on a canonically confirmed cursor/anchor; its ancestry walk
  still reads `prevRewardHash` only.
- **Test first:** `CanonicalConfirmationConsensusDbTest`:
  - `descendsFromIgnoresAStaleLocalConfirmedFlag` (stale flag wrapper over a
    real PostgreSQL store with two branches; baseline returned `true`, fixed
    returns `false`).
  - `descendsFromDefersWhenCanonicalConfirmationIsUnreadable` (canonical read
    failure must throw `TransientCheckException`).
  - `unwindKeepsATransitionConfirmedByCanonicalProvenanceWhenTheLocalFlagIsStale`
    (real store, STAKE confirmed by a canonical beacon, evaluation flag
    cleared, `PosTransitionService.applyUnconfirmed`; baseline deleted the
    applied marker, fixed keeps it).
  - `leakRevertDefersWhenAnotherOwnerConfirmationIsUnreadable` (real store
    owner markers, sibling evaluation/canonical read failure; baseline
    swallowed and deleted `applied_epoch_`/`owner_`/delta rows, fixed defers
    and leaves them intact).
- **Red/green evidence:** red baseline run and green targeted run in
  `plan/verification/2026-12-22-review-canonical/` (see table below).

### C-2. A pruned marker body was misclassified as unconfirmed

- **Origin:** 2026-12-22 candidate 2; re-read on baseline.
- **Type:** local hardening.
- **Status:** fixed in this tree.
- **Cause (baseline):** `ServiceVerifyReward.rewardConfirmedOnCanonicalChain`
  (`ServiceVerifyReward.java:375-405`) returned `false` when
  `store.get(hash)` was null, before consulting the confirmed-at-height row.
  `sameSlotGateEntry` passed `-1L`, so a canonically confirmed marker whose
  bytes had been pruned by `fullpruned` was treated as stale/unconfirmed and a
  competing slot beacon was recorded instead of deferring/using the
  confirmed-marker rule.
- **Adversarial scenario:** a `fullpruned` node (or any store that blanks
  confirmed block bytes) sees a same-slot sibling for an already-confirmed,
  pruned marker. It misclassifies the marker as unconfirmed and proceeds down
  the supersede path, diverging from archive nodes; the reverse case can
  overwrite a marker on one node only.
- **Fix:** `rewardConfirmedOnCanonicalChain` delegates to
  `CanonicalConfirmation.isConfirmed`. When the block body is absent/pruned,
  the helper reads the durable reward-row chainlength through
  `getRewardChainLength` and compares the canonical confirmed row at that
  height. Read failures still throw `TransientCheckException`; malformed
  headers are non-reward (`-1`).
- **Test first:** `CanonicalConfirmationConsensusDbTest.prunedConfirmedMarkerIsStillRecognizedByTheSlotGate`
  creates a real confirmed beacon, prunes its bytes with
  `PostgreSQLFullBlockStore.pruneBlockBytes`, seeds the slot marker, and
  invokes `ServiceVerifyReward.sameSlotGateEntry`. Baseline returned the
  candidate hash (recorded the competing slot); fixed defers with
  `MissingDependencyException` because the confirmed pruned marker cannot be
  proven to lose.

## Remaining direct confirmation-flag audit

Searched `bigt-ai-servercore/src/main`, `layer0-server/src/main`,
`l1-order-server/src/main` and `l1-contract-server/src/main` on the final tree
after the follow-up pass:

- `getRewardConfirmed(` direct calls: **none** outside the
  `BlockStoreInterface` declaration/implementation. Consensus-visible verdicts
  use `CanonicalConfirmation` (canonical confirmed-at-height row or durable
  confirming-beacon provenance).
- `store.isBlockConfirmed(` remaining call sites (fixed follow-up sites
  `ServiceBaseCheck.confirmedSourceMissing` and `StakeService.betterContainer`
  no longer appear):
  - `BaseDispatcherController.java:1075`: transaction-status response
    derivation for API clients; local-only display/status view (failure is
    only logged), no consensus verdict.
  - `l1-order-server/.../SecurityActionSupport.java:218` (`confirmedOrQueued`):
    residual L1-order pre-confirm duplicate guard using the local flag plus the
    queued-confirmation set; outside this L0 hardening pass and part of the
    L1-order security follow-up.
  - `l1-order-server/.../SecurityQueryService.java:32,49,67`: read-only
    security API projection filters; residual L1-order local-flag query view.
- Remaining direct `BlockEvaluation.isConfirmed()` reads (all local
  batch/cache evaluations, not cross-node branch facts, except where noted as
  residual; none is a new review-introduced verdict):
  - `ServiceBaseConfirmation.java:467, 867, 1644, 1804, 1969, 2114, 2153,
    2590`: reads the evaluation attached to a `BlockWrap` already loaded for
    the current confirmation/unwind batch under `ChainStateLock`; used to
    avoid duplicate recursion or stop the current-batch collection. Not a
    cross-node verdict input in the reviewed paths. Residual follow-up if
    validation-time branch-independent normalization is required.
  - `ReferenceVerdicts.java:2140, 2155, 2209, 2221`: M-1 branch overlay
    deliberately reads a real local evaluation only to detect and normalize
    away a stale local confirmed/Invalid flag; returned branch facts come
    from `acceptedOnBranch`/branch summary. Local-only by design.
  - `ServiceBaseOrder.java:563`: order-cancel carry-forward confirmation check
    for `newOrders` admission on `orderSettlementChain`; residual L1-order
    follow-up, not changed here.
  - `SettlementReferences.java:1114, 1124`: fallback only when no ancestry
    index is supplied (legacy/tests); anchored callers use the branch index.
  - `MempoolService.java:859`: mempool inclusion-cache retention heuristic
    (local cache lifetime, no consensus verdict).
  - `BaseDispatcherController.java:376`: JSON output detail display.
  - `StablecoinPolicySupport.java:267, 292`: stablecoin policy active/checked
    views still read local evaluation rows; residual follow-up for a future
    chain-derived policy view (the H-2 continuity fix in this tree uses the
    confirmed-ancestry view at `StablecoinPolicyHandler.checkPreConfirm`).
    Lines 84/105 read the local `Token.confirmed` flag; same residual.
  - `l1-order-server/.../PredictionContractExecutor.java:544, 1493` and
    `L1ContractExecutionConfirmation.java:231, 273, 378, 390`: L1 contract
    confirmation/execution local evaluation checks, outside the L0 critical
    path; recorded residual for the L1 contract follow-up. Other
    `.isConfirmed()` call sites in those modules are UTXO/Token/SpentBlock/
    SpentBlockData/OrderRecord/Contract record flags (persistence, query or
    display), not `BlockEvaluation` branch verdicts.

## Carried items not changed in this pass

These remain recorded in `plan/consensus-review-2026-12-23.md` and are not
closed by this round:

- `revertInactivityLeak` deterministic malformed/superseded error
  classification and owner-row canonicalization beyond the unreadable-owner
  fix (requires a rule/state design review; overlaps C-1 error handling).
- Bootstrap/beacon-window parameter values and chain-epoch vs wall-clock checks.
- P2P/Kafka perimeter bounds: orphan pool byte/per-IP caps, gossip connection
  caps, `MSG_KAFKA_ADVERT` bounds, validation-before-`knownInventory`,
  unauthenticated mutating HTTP commands when `permissioned=false`.
- 12-22 Mediums 25/26/27/30: anchor quarantine, SOCIAL rotation stake
  weighting, replay caps, vault fee exemption.
- Approval-gated consensus acceptance items C-1/H-1/H-2 deployment closure
  (fresh L0/ORDER genesis or approved migration and one coordinated image) and
  the bridge signer/vault redesign.
- Docker-only acceptance gates on one exact final image:
  `helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
  `seed-outage-drill.sh`, `leak-drill-5.sh`, jar/image SHA-256 parity, and a
  production `Layer0Params` mesh run longer than 4096 beacons. Docker is not
  available on this host (no `/var/run/docker.sock`).

## Test-fixture updates for canonical confirmation semantics

Production behavior is unchanged by these edits; fixtures that previously
encoded confirmation only in the node-local `getRewardConfirmed` /
`BlockEvaluation.isConfirmed` surface now record the durable canonical fact
(or explicitly return the same verdict from their fake store):

- `GhostForkChoiceTestSupport`, `LeakTopUpSlashTest`,
  `StakeActivationFactDbTest`, `CanonicalConfirmationConsensusDbTest`: initial
  targeted fixtures for canonical reward length/confirmed-at-height/provenance.
- `BranchTestStore`, `BootstrapWindowTestSupport`,
  `PendingStakeBondGuardTest`, `StaleCheckpointRepairTest`,
  `EquivocationExclusionTest`, `LeakBondFixture`, `LeakDeferralOrderTest`,
  `AdoptAnchorTest`, `SlashingPositionRulesTest`, `ChurnReplayEquivalenceDbTest`,
  `SlashingRefundLockOwnershipDbTest`: fake/DB stores answer
  `getRewardConfirmedAtHeight`/`getConfirmingBeacon` and record canonical
  reward rows or confirming-beacon provenance when they mark a block confirmed.
- `ConsensusPhase0HarnessIT`: `confirmStored` records canonical confirming
  provenance for SLASHING containers (the only assertion path that depended on
  a non-beacon block's local confirmed flag).

## Verification

- **Red baseline:** detached baseline worktree at `40efb44c9` with only
  `CanonicalConfirmationConsensusDbTest` copied in:
  `Tests run: 5, Failures: 5, Errors: 0` (all five new tests fail).
  Evidence: `plan/verification/2026-12-22-review-canonical/red-baseline.log`.
- **Green targeted (servercore):** `CanonicalConfirmationConsensusDbTest`
  5/5, `ConsensusReadFailureTest` 14/14, `LeakTopUpSlashTest` 11/11,
  `ForkChoiceFinalityStillSafeTest` 3/3,
  `UnconfirmBeaconIntervalProvenanceTest` 1/1,
  `SiblingDecisionUnknownOnUnreadableCountTest` 4/4 (40 tests total).
  Evidence: `green-targeted.log`, `green-stake-canonical.log`.
- **Servercore full unit suite:** inside the full reactor verify run,
  `bigt-ai-servercore` passed `Tests run: 1194, Failures: 0, Errors: 0` unit
  tests and `Tests run: 16, Failures: 0` failsafe ITs.
- **Top-level package build:** `mvn -q -DskipTests package` -> exit 0
  (also rerun after the final layer0 fixture fix; log: `package.log`).
- **Full reactor verify:** `mvn -B verify` passed
  `bigt-ai-core` (532 unit), `bigt-ai-servercore` (1194 unit + 16 IT),
  and `bigt-ai-bridge` (26 unit), then stopped at `layer0-server` with one
  failure in `ConsensusPhase0HarnessIT.duplicateSlashingContainersApplyOnceAndAreNoops`
  (fixture missing confirming-beacon provenance; see fixture updates).
  Evidence: `verify-before-l0-fixture-summary.log`.
- **Fixed layer0 IT:** isolated rerun of that method passed
  (`Tests run: 1, Failures: 0`; log: `l0-target-slashing-it.log`).
- **Resumed full reactor verify:** `mvn -B verify -rf :layer0-server`
  completed with `BUILD SUCCESS`: `layer0-server` 242 unit + 98 IT,
  `l1-order-server` 224 unit + 3 IT, `l1-payment-server` 4 unit,
  `l1-social-server` 62 unit; all failures/errors 0.
  Evidence: `verify-resume-layer0-onward-summary.log`. The full raw logs were
  retained only as summaries in the workspace.
- **Layer dependency guard:** `helper/check-layer-deps.sh` ->
  `layer-dependency guard: OK` (`layer-deps.log`).
- **Docker-only gates:** not run on this host because Docker is unavailable
  (`/var/run/docker.sock` missing). They remain open as listed above.

Correction (second pass): the full-then-resumed pair above is retained as
history, not as a single full-reactor success. The single full-reactor
`BUILD SUCCESS` on the final tree is recorded in the follow-up section below
(`review2-verify-full.log.gz`, exit 0). Docker-only gates remain unrun.

## Follow-up review findings (2026-12-22 second pass)

The latest review findings are fixed on the same working tree. No activation
epoch/height, legacy fallback, or module schema change was added. All new
reproductions are PostgreSQL-backed and drive the real store/component path.

| Finding | Fix | Red/green evidence |
|---|---|---|
| **High** `ServiceBaseCheck.confirmedSourceMissing` trusted node-local `blocks.confirmed` (`ServiceBaseCheck.java:258-267`). | Now derives confirmation from `CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(op.getBlockHash(), store)` (canonical confirmed-at-height row or confirming-beacon provenance; read failures throw `TransientCheckException`). | `ConfirmedSourceMissingDbTest` now has 4 tests: `aConfirmedSourceMakesAnAbsentOutputInvalid` (canonical provenance with local flag cleared), `aStaleLocalConfirmedFlagAloneDoesNotMakeASourceConfirmed`, `anUnreadableConfirmationDefersInsteadOfBecomingFalse`, and `anUnknownSourceIsAMissingDependency`. The first three failed on baseline (`review2-red.log`) and all 4 pass after the fix (`review2-green-targeted.log`, `review2-outcome-green.log`). |
| **High** `OrderFundingSupport.spendsVetoedFunding` anchored the funding walk on `BlockEvaluation.isConfirmed()` (`OrderFundingSupport.java:83,98`) and let store reads escape/was omitted from the audit. | The accepted-history anchor now uses `CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch`; `getBlockEvaluationsByhashs`, canonical confirmation and `getBlockWrap` read failures are classified as `TransientCheckException`. Class comment corrected. | New `OrderFundingSupportDbTest` (real store): `canonicallyConfirmedFundingAnchorsEvenWhenTheLocalFlagIsClear`, `aStaleLocalConfirmedFlagDoesNotAnchorAVetoedFundingChain`, `anUnreadableFundingEvaluationDefers`, `anUnreadableCanonicalFundingConfirmationDefers`; all 4 failed on baseline (`review2-red.log`) and pass after (`review2-green-targeted.log`, `review2-outcome-green.log`). Existing `OrderFundingSupportTest.confirmedFundingIsAnAcceptedAnchor` fixture now records the canonical reward row and passes 3/3. |
| **Medium** `StakeService.betterContainer`/`blockPositionOf` converted body/position read failures and missing bodies into ownership verdicts (`StakeService.java:5737-5766`). | `betterContainer` resolves confirmation from `CanonicalConfirmation` by hash (no block body needed), `blockPositionOf` reads the durable `blocks` position by hash and throws `TransientCheckException` for unreadable/unavailable positions (never `Long.MAX_VALUE`), and the adjacent previous-outcome read now uses the hash-keyed outcome row instead of swallowing `store.get` failures into a no-op. | New `SlashContainerOwnershipDbTest` (real store, real `applySlashingBlock`): `aPrunedAppliedContainerStillComparesByCanonicalPosition`, `anUnreadableContainerPositionDefersTheSlashingApply`, and `aBetterContainerCopiesTheRecordedOutcomeWhenThePreviousBodyIsPruned`. The first two failed on baseline (`review2-red.log`); the third failed on the intermediate tree (`review2-outcome-red.log`) and passes after the outcome-read fix; all 3 pass in `review2-green-targeted.log` / `review2-outcome-green.log`. |
| **Medium** Audit and verification claims were incomplete / not supported by a single full-reactor log; Docker gates were not run. | The audit section above now lists remaining `store.isBlockConfirmed` and `BlockEvaluation.isConfirmed` call sites, including the previously omitted `ServiceBaseCheck`, `OrderFundingSupport` and `StakeService` paths (now fixed). A single full-reactor `mvn -B -ntp verify` was run on the final tree; raw log and exit code are retained as `plan/verification/2026-12-22-review-canonical/review2-verify-full.log.gz` and `.exit`. Docker gates remain explicitly **open**, not claimed. | Verification table below; `docker-unavailable.log` records the missing `/var/run/docker.sock` and daemon connection error. |

### Follow-up verification

- **Red baseline (new findings):** `review2-red.log`:
  `Tests run: 13, Failures: 9, Errors: 0` across
  `ConfirmedSourceMissingDbTest`, `OrderFundingSupportDbTest` and
  `SlashContainerOwnershipDbTest`; `OrderFundingSupportTest` passed 3/3.
- **Red baseline (pruned previous outcome):** `review2-outcome-red.log`:
  `Tests run: 1, Failures: 1, Errors: 0` for
  `SlashContainerOwnershipDbTest.aBetterContainerCopiesTheRecordedOutcomeWhenThePreviousBodyIsPruned`.
- **Green targeted (final tree):** `review2-outcome-green.log`:
  `Tests run: 33, Failures: 0, Errors: 0` (6 classes including all new DB
  tests and `ConsensusReadFailureTest` 14/14,
  `CanonicalConfirmationConsensusDbTest` 5/5).
- **Servercore full unit suite (after the three live fixes):**
  `review2-servercore-unit.log.gz`: `Tests run: 1202, Failures: 0, Errors: 0`,
  `BUILD SUCCESS`, exit 0. (The extra pruned-outcome test/fix was added after
  this run and is covered by the targeted green run and the final full-reactor
  run below.)
- **Final full reactor verify:** `mvn -B -ntp verify` -> **BUILD SUCCESS**,
  exit 0, 27:03 min, all 8 reactor modules (`review2-verify-full.log.gz`,
  `review2-verify-full.exit`). Totals: core 532 (8 skipped), servercore
  1203 unit (0 skipped) + 16 IT, bridge 26, layer0 242 unit (9 skipped) +
  98 IT (1 skipped), l1-order 224 unit (8 skipped) + 3 IT, l1-payment 4,
  l1-social 62; failures 0, errors 0. This run includes the added
  `SlashContainerOwnershipDbTest` pruned-outcome regression.
- **Top-level package build:** `mvn -q -DskipTests package` -> exit 0
  (`review2-package.log`, `review2-package.exit`). Final jar SHA-256 values
  are in `review2-jars-sha256.txt` (for example layer0
  `layer0-server-0.6.120.jar` `ddcc4fc4...e3f3`, servercore
  `bigt-ai-servercore-0.6.120-exec.jar` `f2f49f5c...470a`). Docker image/jar
  parity is still part of the open criterion 8 gate.
- **Layer dependency guard:** `helper/check-layer-deps.sh` ->
  `layer-dependency guard: OK` (`layer-deps-review2.log`).
- **Docker-only acceptance gates (criterion 8):** **OPEN / NOT RUN** on this
  host. `/var/run/docker.sock` is absent and the Docker API is unreachable
  (`docker-unavailable.log`), so `helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`, exact
  image/jar SHA-256 parity, and the production-`Layer0Params` mesh run beyond
  4096 beacons remain unverified deployment gates.

### Acceptance status

| Criterion | Status |
|---|---|
| 1. Review record with scope/findings/evidence | Updated here and in `review2-*` logs. |
| 2. Critical findings red/green | C-1/C-2 recorded above; no new Critical in this pass. |
| 3. High findings fixed with red/green or dispositioned | Both follow-up High findings fixed with real-store red/green tests; carried items remain separately listed. |
| 4. Audit of remaining direct confirmation-flag reads | Corrected audit section above; no review-introduced verdict reads `getRewardConfirmed` or `BlockEvaluation.isConfirmed`. |
| 5. Read failures classified | Fixed paths produce chain-derived verdicts or throw `TransientCheckException`; no swallowed read failure remains in the changed verdict paths. |
| 6. Rule changes approval/genesis | None in this pass; C-1/H-1/H-2 remain approval/deployment-gated. |
| 7. Gates on final tree | `mvn -B verify`, `mvn -q -DskipTests package`, and layer guard recorded below/above; see final log. |
| 8. Harness gates on exact final image | **OPEN** (Docker unavailable; not run). |
| 9. Architecture guard | `layer-dependency guard: OK`; no core import of `net.bigtai.l1.*`; no `BlockStoreInterface` additions. |
| 10. Definition of done | Zero open Critical; High fixed/dispositioned; criterion 8 remains explicitly open and must run on one coordinated final image. |

## Pending decisions (unchanged)

1. Beacon identity (items 3, 16 in 12-23): commitment vs exact canonical
   encoding.
2. Vote rule (item 4): first embedded vote + slashable conflicting target.
3. RANDAO (item 5): chain-axis boundary + per-block proposer reveal.
4. Veto (items 8, 9): one predicate at confirm.
5. Released validators (item 1): verify-time ancestry proof vs deterministic
   no-op.
6. Withdrawal release (item 6): chain fact at verify.
7. Bridge on/off at the cut; leak start before first finalized epoch;
   verification cost.

## Latest review C1 fixture regression follow-up (2026-12-22 third pass)

Finding: `StablecoinPolicyDelayContinuityDbTest` seeded the stablecoin token
row with only the node-local `confirmed=true` flag and never confirmed the
token issuance block on `b1`/`b2`'s reward ancestry. After
`StablecoinPolicySupport.latestTokenOnAncestry` became branch-confirmed-only,
`StablecoinPolicyHandler.validateFull` filters that token out on the branch.

Fix (test fixture and assertions only; no production consensus rule changed):

- The fixture now creates beacon `b0` at chainlength 1 whose
  `RewardInfo.blocks` names the token issuance block, records its branch
  summary with `BranchFactTestSupport.recordConfirmed`, links `b1`'s reward
  parent and DAG parent to `b0`, and keeps the local token row
  `confirmed=false` so only the branch confirmation counts.
- The test now asserts directly that
  `latestTokenOnAncestry(store, tokenid, b1)` finds the token and that the
  real `StablecoinPolicyHandler.checkFull(ctx)` succeeds at chainlength 5
  before the existing continuity and delayed-transfer assertions.
  (`ConsensusConfirmTestSupport.confirmVerifier` overrides
  `checkReferencedSolidity`, which is why the previous fixture could pass
  without exercising this branch-derived validation.)

Fixture audit for `insertToken(..., true, ...)`:

- `L1CrosstangleBranchReadDbTest`: already creates branch summaries with
  `materializeSummary` and deliberately tests both stale local `true`
  (outside the branch) and branch accepted with local `false`.
- `StablecoinPolicyStoreDbTest`: `confirmAtBeacon` seeds the confirmed beacon
  reward row and confirming-beacon provenance consumed by
  `CanonicalConfirmation`.
- `StablecoinPolicyHandlerTest`, `StablecoinPolicySupportTest`,
  `SecurityHandlerTest`, `PredictionEventAuthenticationTest`: mock stores
  answer canonical confirmation through confirming-beacon and reward rows (or
  branch summaries).
- `DomainIssuanceReplayDbTest`, `TokenReissueReplayDbTest`,
  `BranchDerivedValidityDbTest`: issuance/domain replay rules, not stablecoin
  branch queries; `TokenReissueReplayDbTest` also seeds a confirming beacon.
- `SecurityClaimPayChainlengthZeroDbTest`: equity security action path, not
  stablecoin classification. `SecurityUnconfirmedTokenPreConfirmDbTest` uses
  `confirmed=false` intentionally.

Verification on the final tree:

- Targeted stablecoin suite: 38 tests, 0 failures, 0 errors
  (`c1-targeted-stablecoin.log`, `c1-targeted-stablecoin.exit`):
  `StablecoinPolicyDelayContinuityDbTest` 1,
  `RawStoreConsensusReadGuardDbTest` 1,
  `StablecoinPolicyStoreDbTest` 2,
  `StablecoinPolicyHandlerTest` 9,
  `StablecoinPolicySupportTest` 12,
  `OrderOpenEligibilityTest` 9,
  `StablecoinTransferFundingTest` 4.
- PostgreSQL-backed suite: all DB tests ran in the full reactor verify; no
  test was skipped for database unavailability.
- `mvn -q -DskipTests package`: exit 0 (`c1-package.log`,
  `c1-package.exit`).
- Full `mvn -B -ntp verify`: **BUILD SUCCESS**, exit 0, 27:31 min, all 8
  reactor modules (`c1-verify-full.log.gz`, `c1-verify-full.exit`). Totals:
  core 533 (8 skipped), servercore 1210 unit + 16 IT, bridge 26, layer0
  242 unit (9 skipped) + 98 IT (1 skipped), l1-order 224 unit (8 skipped) +
  3 IT, l1-payment 4, l1-social 62; failures 0, errors 0.
- Final jar hashes for this tree are in `c1-jars-sha256.txt` (servercore
  `6d794b85...a05ba7`, exec `09c36c94...8bf0ae`; layer0
  `ddcc4fc4...e3f3`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Docker-only acceptance gates and exact image/jar parity remain **OPEN /
  NOT RUN** on this host because `/var/run/docker.sock` is unavailable.

## Follow-up pass — 2026-12-22 C1–C4, batch path, Kafka/P2P perimeter

This pass addressed the outstanding C1–C4 review items plus the producer batch
path and network/Kafka/P2P perimeter hardening. No activation epoch, height or
legacy fallback was introduced.

- **C1 — slashing-evidence authentication.** `StakeService.evidenceSnapshot`
  now fails closed with `TransientCheckException` when the ancestry anchor,
  chain boundary, chain-domain position or snapshot is unavailable, instead of
  falling back to the node-local `validators_<epoch>` row. A null
  `electionSeedForAncestry` result also defers.
  `SlashingEvidenceSeedFallbackTest` expects deferral; new
  `SlashingEvidenceNoLocalSnapshotFallbackDbTest` uses two real stores with
  different shared rows and asserts both defer.
- **C2 — bootstrap seed derivation.** `AncestryFold.bootstrapSeedRows(...)`
  derives live genesis seeds from `GenesisValidatorSeeds.configured()` plus
  branch lifecycle facts, never local stake-row presence.
  `ServiceBaseCheck.genesisSeedDeposits` uses it and throws on missing or
  unreadable ancestry. `BootstrapSeedSetBranchDerivedDbTest` uses two real
  stores with different local rows and asserts the same derived seed set.
  Test fixtures register seeds in `genesis.validators`;
  `GenesisPropertyIsolationExtension` is service-loaded and auto-detection is
  enabled by `bigt-ai-servercore/src/test/java/junit-platform.properties`
  (the root POM's `testResources` includes `src/test/java`, not
  `src/test/resources`).
- **C3 — inactivity-leak revert.** `CasperService.revertInactivityLeak`
  defers a missing stake row unless the unwound branch proves the generation
  was withdrawn (`releaseEpoch >= 0`). A missing `owner_` row checks durable
  leak state (`pending_`, `leakb_`, `base_`, `baseupto_`, applied markers) and
  throws `TransientCheckException` when ambiguous; otherwise it is an
  idempotent no-op. `LeakRevertClassificationDbTest`,
  `LeakRevertMissingStakeRowDbTest` (missing-row defer plus positive
  branch-withdrawal cleanup) and `LeakRevertMissingOwnerRowDbTest` cover the
  real PostgreSQL paths.
- **C4 — replay compatibility.** `ConsensusHistoryPreflight` re-parses every
  stored block body with the wire parser and applies the transaction/block
  size rules; `assertReplayCompatible` refuses startup when stored history is
  rejected. It is wired into L0, ORDER, SOCIAL, PAYMENT and CONTRACT
  before-startup classes after optional create/update.
  `NonResetChainReplayAuditTest` covers clean history, a non-minimal stored
  header and a historical transaction above `MAX_TX_BYTES` on a real store.
- **Producer batch path.** `ServiceBaseCheck` enforces the actual serialized
  block-size ceiling, block sigop ceiling and transaction-size cap before the
  batch shortcut skips the UTXO/script pass.
  `BatchShortcutConsensusLimitsTest` covers an oversized transaction and an
  over-sigop transaction through the real batch method.
- **Kafka/P2P perimeter.** `AbstractStreamHandler.foreignChainRecord` rejects
  unstamped/null keys; block, transaction and attestation handlers drop
  out-of-bounds records before parsing. `BlockStreamHandler` has a byte-bounded
  retry queue (`RETRY_MAX_BYTES`, default 256 MiB) with oldest-entry eviction
  and diagnostics. `P2PHandshake.perform` has no fail-open overload and
  requires a non-zero expected genesis hash. `VersionMessage.parse` rejects
  truncated optional fields and trailing bytes. `AddrMan` rejects non-routable
  addresses in `add`/`markTried`. New/updated tests:
  `KafkaRecordBoundTest`, `KafkaConfigurationTest`, `StreamKeyRoutingTest`,
  `P2PMessageTest`, `P2PHandshakeTest`, `P2PNodeTest`, `AddrManTest`.

### Verification

- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`
  (`c1c4-layer-deps.log`).
- `mvn -q -DskipTests package`: exit 0 (`c1c4-package.log`).
- Targeted core P2P/perimeter run: 44 tests, 0 failures
  (`c1c4-core-p2p-tests.log`).
- Targeted servercore C1/C2/C3/C4/batch/Kafka run: 34 tests, 0 failures
  (`c1c4-servercore-targeted.log`).
- `mvn -B verify`: attempt 1 and attempt 2 failed because
  `src/test/resources` was not on the POM's test-resource path, so the
  genesis-property isolation extension was not active and 28 test seeds leaked
  into later branch-stake tests (`c1c4-verify-full-attempt1.log.gz`,
  `c1c4-verify-full-attempt2.log.gz`). Moving the JUnit config/service file to
  the POM's configured `src/test/java` test-resource root fixed it; the
  `AnchorStakeReadDbTest` + bootstrap-window + three previously failing tests
  then passed together (`c1c4-property-isolation.log`).
- Final `mvn -B verify`: **BUILD SUCCESS**, exit 0, 28:21, all 8 default
  reactor modules (`c1c4-verify-full.log.gz`, `c1c4-verify-full.exit`).
  Totals from surefire/failsafe reports: core 536 (8 skipped),
  servercore 1247 unit + 16 IT, bridge 26, layer0 246 unit (9 skipped) + 98 IT
  (1 skipped), l1-order 229 unit (8 skipped) + 3 IT, l1-payment 4,
  l1-social 62; failures 0, errors 0.
- Optional contract profile (`-Pcontract`): package exit 0; targeted
  l1-contract 7 tests and bigt-ai-evm 27 tests passed, failures 0/errors 0.
- Final jar SHA-256 values are in `c1c4-jars-sha256.txt` (for example
  servercore exec `1980241b...c590b`, layer0 exec `9709cd8d...a18c67`,
  l1-order exec `35c93076...3aa23`, l1-contract exec `96f5dec8...a06da`).
- Docker-only acceptance gates remain **OPEN / NOT RUN** because
  `/var/run/docker.sock` is unavailable on this host.

### Surviving-chain replay audit (C4)

A read-only audit ran `ConsensusHistoryPreflight.audit` across all 227 local
PostgreSQL databases that contain a `blocks` table (params `TestParams`). No
database was modified. Reports: `c4-replay-audit-all.log`,
`c4-replay-audit-surviving.log`, `c4-replay-audit-auxiliary.log`.

- Clean: `layer0`, `payment`, `ordermatch`.
- Offending historical blocks present: `info` 26 (heights 1–26, beacon
  chainlengths 1–26), `info_order` 7 (beacon heights 1–7), `info_social` 2
  (beacon heights 2 and 4). Every offending block in those three databases is
  rejected by the current parser with
  `beacon header merkle root does not match its transactions`; exact hashes,
  heights, types and chainlengths are in `c4-replay-audit-surviving.log`.
- Auxiliary test/simulation/earlier-mesh databases with offending history are
  listed in `c4-replay-audit-auxiliary.log` (total 1377 offending records,
  including unsupported compact SlotData v3 in older fixture/mesh chains).
- Because offending history exists on those surviving-chain candidate
  databases, remediation (an explicitly approved chain-scoped migration/rule
  with one coordinated image, or a fresh genesis) requires explicit approval.
  No data or consensus rule was changed to mask it.

### Dispositions of carried items

- **Medium 25 — anchor quarantine:** still open. The failure counter/confirm
  path hardening was not changed in this pass.
- **Medium 26 — SOCIAL rotation residuals:** per-key vs stake-weighted turns
  remains an open consensus rule change requiring explicit approval, a fresh
  genesis and one coordinated image; not applied. C1 removed the
  `evidenceSnapshot` local-row fallback and made a null evidence seed defer;
  rotation enforcement in the bootstrap window remains open.
- **Medium 27 — replay caps:** this pass adds the C4 replay preflight and
  enforces batch-path byte/sigop/transaction ceilings. Historical offending
  blocks were found by the audit above; full remediation remains
  approval-gated.
- **Medium 30 — vault fee exemption:** remains open and approval-gated
  (bridge/economics redesign).
- **Other carried perimeter residuals:** orphan-pool byte/per-IP caps, gossip
  connection caps, `MSG_KAFKA_ADVERT` bounds, validation-before-`knownInventory`
  and unauthenticated mutating HTTP commands remain open; this pass only
  closed the implemented record/retry/handshake/address/version bounds.
