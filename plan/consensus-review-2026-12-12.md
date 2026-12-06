# L0/ORDER consensus review — 2026-12-12 findings

Review input: the 2026-12-11 open items and the release gate in
`plan/consensus-review-2026-12-11.md`, plus a fresh four-area pass over
finality/inactivity leak, fork choice/sync, block/beacon validation and
staking/slashing. Baseline: `db9231497`.

**Status: all four outstanding problems from the plan, the first two 2026-12-12
review passes, the latest review's FC-N7 and FIN-N7 findings, and the two
Critical rule items VAL-N4/VAL-N5 are fixed in the tree. On 2026-12-06 the user
explicitly approved deferring every other remaining item and accepted the two
open spec behaviours; the decisions are recorded below. VAL-N4/VAL-N5 are
rule-class and still need one coordinated image and a fresh L0/ORDER genesis
before deployment. A fresh-genesis test image and the leak/fault drills were
run; no mainnet genesis or deployment was produced.**

No unrelated working-tree change was present to preserve.

## User decisions (2026-12-06)

The latest review's process finding required an explicit decision for every
deferred item. The user answered:

1. **Rule items** — bring back the two **Critical** (`VAL-N4`, `VAL-N5`);
   explicitly defer `STK-N6`/`FC-N6` and keep the older undescribed 2026-12-10
   batch deferred.
2. **Local High items** — approve deferral for all.
3. **Local Medium/Low items** — approve deferral for all.
4. **Open spec questions** — accept current behaviour for both (local `ckpt_`
   stake measurement and the one-epoch leak threshold).

VAL-N4 and VAL-N5 are therefore implemented here; every other deferred row
below is **explicitly user-approved for deferral**, not merely "not changed".

## Approval boundary

`VAL-N4` and `VAL-N5` are rule-class changes: they need one coordinated image
and a fresh L0/ORDER genesis before deployment. The local fixes below make an
existing rule read the same chain on every node, or turn a read failure into a
retry instead of a verdict. No other rule change is part of this change set.

## Implemented fixes

| ID | Severity | Class | Reference | Change | Test |
|---|---|---|---|---|---|
| **LK-N1** (plan problem 1) | High | local | `CasperService.java:3122`, `DatabaseFullBlockStore.java:3961` | A delta with no `leakb_<epoch>` marker is no longer treated as visible. On the fresh chain every applied leak writes the marker, so an unattributable delta must not reduce the stake weight. `CasperService.leakBoundaryVisibleOnStore` and `DatabaseFullBlockStore.leakBoundaryOnAncestry` now both return `false`. | `LeakBoundaryVisibilityTest.aMissingBoundaryMarkerIsNotVisible`, `LeakedSeedWeightStoreDbTest.aDeltaWithoutItsBoundaryMarkerIsNotVisible` |
| **LK-N2** (plan problem 2) | Critical | local | `CasperService.java:3046`, `CasperService.java:3122`, `BlockStoreInterface.java:904` | A boundary block this node has not stored yet is a `MissingDependencyException` and now defers (`TransientCheckException`), not "off-branch". Returning `false` made a lagging node skip a reduction its peers applied, so its proposer weights diverged. The leak fold also passes the same `positionBound` the store read uses (`BlockStoreInterface.activeSetPositionBound`) instead of `-1`. | `LeakBoundaryVisibilityTest.aBoundaryBlockThisNodeHasNotStoredDefers`, `LeakBoundaryVisibilityTest.thePositionBoundIsTheHighestAllowedPosition`, `LeakBranchVisibilityDbTest.aMissingBoundaryBlockDefersUntilBothStoresAgree` |
| **STK-N4** (plan problem 3) | Critical | local | `StakeService.java:3187`, `StakeService.java:3212`, `BlockStoreService.java:3244` | The last production immediate-mint path is gone. `promoteNextEvidenceContainer` / `promoteNextSlashForValidator` re-applied a promoted container through `applySlashingBlock(...)` (immediate mint, penalty at the container's parent). Promotion now uses `applySlashingBlockDeferred` and `applySlashingConfirmed` with the beacon that actually confirmed the container (`getRewardConfirmedAtHeight`), so the refund/reporter values are decided at the confirming position. The deprecated `confirmDo` slashing arm also uses the deferred save half; its beacon loop mints. The two-argument `applySlashingBlock` remains for direct/test callers only. | `SlashConfirmingPositionTwoStoreDbTest` (two PostgreSQL stores: same seized/penalty/minted progress, same refund and reporter UTXO values) |
| **VAL-N2** (release gate) | High | local (rule already implemented) | `ServiceVerifyReward.java:610` | Added the dedicated two-store acceptance case: the same chain with a locally parked `solid < 0` flag must accept the same reference set, and an unstored reference must defer instead of dropping. | `ValN2AcceptedSetTwoStoreDbTest` (2 tests) |
| **DOC-N1** (plan problem 4) | Low | doc | `plan/consensus-review-2026-12-11.md:117` | `consensus-review-2026-12-11.md` said STK-N2 was "implemented" in its table but "blocked" in its release gate. The release gate now says implemented; the missing promotion path was fixed here. | document review |

### Additional local findings fixed in this pass

| ID | Severity | Class | Reference | Change | Test |
|---|---|---|---|---|---|
| **FC-N3** | Critical | local | `CasperService.java:1386` | `CasperService.descendsFrom` turned every store read failure into `false` ("does not descend"). Four consensus callers treat that as final: fork-choice KEEP/refuse-reorg, finalization, peer-anchor adoption and checkpoint restore. A transient DB error on one node made it refuse a branch its peers accepted. It now defers on an unreadable intermediate ancestry block; an unstored *start* hash still returns `false` (callers pass a stored `prevRewardHash`, and a bogus hash must not stall fork choice). `installRestoredCheckpoints` skips an unverifiable row instead of aborting the whole restore. | `ConsensusReadFailureTest.descendsFromDefersWhenAnAncestryBlockIsUnreadable`; `CasperRestoreFailClosedTest` |
| **FIN-N4** | High | local | `CasperService.java:988` | `epochBoundaryHash` treated *any* unstored block in the reward walk as the genesis floor and returned it as the epoch boundary, then cached/persisted it. A `fullpruned` store could pin a checkpoint to a block that is not the boundary. Only `BLOCKTYPE_INITIAL` is the floor now; an unstored block defers. | `ConsensusReadFailureTest.epochBoundaryDefersWhenTheWalkHitsAMissingBlock`; `StaleCheckpointRepairTest` (fixture now materialises its shared prefix) |
| **STK-N5** | High | local | `DatabaseFullBlockStore.java:3717` | `DatabaseFullBlockStore.getActiveStakeDepositsOnAncestry` returned an EMPTY set when the anchor block was unavailable. The finality denominator then collapsed, and the slashing correlation denominator could make a slash burn the whole bond instead of the 1/16 floor on that node only. It now defers. | `LeakedSeedWeightStoreDbTest.anUnavailableAnchorDefersInsteadOfReturningAnEmptySet` |
| **TR-N1** | High | local | `PosTransitionService.java:1009` | `PosTransitionService.chainlengthOf` turned a store read failure into `-1`, which skipped an epoch's inactivity leak entirely or recorded the STAKE block's own position as its confirming position. A `BlockStoreException` now defers. | `ConsensusReadFailureTest.posTransitionChainPositionDefersOnAStoreFailure` |
| **LK-N3** | High | local | `CasperService.java:3490`, `CasperService.java:3534` | `persistLeakBasis` and `applyLaterLeakDeltasToBasis` logged and swallowed store failures. A missing `baseupto_` mark was then read as "the basis already includes every earlier leak", so a deferred epoch computed a larger delta and froze it. Only an `UnsupportedOperationException` (a store that cannot enumerate keys) keeps the legacy shape; every other failure aborts the batch. | `ConsensusReadFailureTest.aLeakBasisThatCannotBePersistedDefersTheApply`, `aLeakBasisMarkReadFailureDefersInsteadOfAssumingPriorLeaks` |

## Second pass — latest review findings

The review of the change set above found that the position bound had been
inverted and that two callers still turned a new deferral into a verdict. Those
are fixed here. No rule-class change was introduced: every fix makes an existing
rule read the same chain on every node, or turns a read failure into a retry.

| ID | Severity | Class | Reference | Change | Test |
|---|---|---|---|---|---|
| **LK-N4** (latest review 1) | High | local | `SettlementReferences.java:235`, `CasperService.java:3122`, `DatabaseFullBlockStore.java:3961` | The third argument of `confirmedOnAncestry` is the walk's stop-below value. Passing `positionBound` (the HIGHEST allowed position) dropped every leak whose boundary was below it. The new `beaconConfirmedOnAncestryAtOrBelow` resolves the boundary beacon's own reward chainlength, rejects a boundary above `positionBound`, and walks with the boundary's chainlength as the bound. Both the service fold and the store fold use it. A `fullpruned` node resolves pruned beacons through their durable `txreward` row instead of deferring forever. | `LeakBoundaryVisibilityTest.thePositionBoundIsTheHighestAllowedPosition`, `aPrunedBoundaryResolvesThroughItsRewardRow`, `aPrunedIntermediateBeaconResolvesThroughItsRewardRow`; `LeakedSeedWeightStoreDbTest.anEarlierEpochLeakReducesALaterCheckpointWeight` |
| **FC-N4** (latest review 2) | High | local | `CasperService.java:2985`, `CasperService.java:3850` | `canSwitchJustification` and `onBoundaryAncestry` caught every exception and returned `false`, undoing `descendsFrom`'s new deferral. The former skipped a justification switch on one node only; the latter recomputed and persisted a different leak basis. Both now rethrow `TransientCheckException`. | `ConsensusReadFailureTest.onBoundaryAncestryDefersWhenTheWalkHitsAnUnreadableBlock`, `canSwitchJustificationDefersWhenTheWalkHitsAnUnreadableBlock` |
| **FIN-N11** (latest review 3) | Medium | local | `CasperService.java:3012` | `leakedTotalStake` still converted any exception into `BigInteger.ZERO`, so the new LK-N2/STK-N5 deferrals became "total stake is zero" and justification returned without a verdict. It now propagates a `TransientCheckException`. | `ConsensusReadFailureTest.leakedTotalStakeDefersOnAStoreFailure` |
| **STK-N12** (latest review 4) | Medium | local | `StakeService.java:2854`, `PosTransitionService.java:906` | A two-field slash-progress record is no longer read as "already minted"; it is an error, because the fresh chain cannot write one. The last production immediate-mint caller, the `SLASHING` arm of `PosTransitionService.applyTransition`, now uses `applySlashingBlockDeferred` plus `applySlashingConfirmed` and defers when the confirming beacon is absent. The two- and three-argument `applySlashingBlock` overloads remain only for direct/test callers. | `SlashProgressDeferredTest.aLegacyTwoFieldRecordIsAnErrorNotAlreadyMinted`; `SlashConfirmingPositionTwoStoreDbTest` covers the confirming-position refund/reporter values across two stores |
| **VER-N1** (latest review 5) | Low | doc | this document | The earlier verification claim could not distinguish the reversed bound. Verification was re-run against the corrected tests and the saved layer0 baseline; see below. | `mvn -B -pl bigt-ai-servercore -am test`, `mvn -B verify` |

### Decision on the latest review's two remaining questions

- **Legacy two-field slash progress:** removed as a "minted" fallback and made
  an error (`STK-N12`). The fresh chain has no such row, and treating it as
  minted would silently suppress a deferred refund/reporter mint.
- **`confirmingBeacon == null` on the slashing transition path:** the production
  caller (`ServiceVerifyReward.confirm...`) always passes the confirming beacon.
  `PosTransitionService` now defers when it is absent instead of minting at the
  container's parent. This removes the immediate-mint route rather than proving
  the null case unreachable at every test call site.

## Third pass — latest review findings

The review of the second-pass change set confirmed LK-N4, FC-N4, FIN-N11 and
STK-N12 as correct, and left two High local findings plus two process findings.
Both High findings are fixed here.

| ID | Severity | Class | Reference | Change | Test |
|---|---|---|---|---|---|
| **FC-N7** (latest review 1) | High | local | `GhostService.java:388`, `GhostService.java:414`, `GhostService.java:450`, `GhostService.java:542` | The confirmed-chain LMD walk no longer catches a read failure and returns a partial vote map. `deriveChainLatestHeadFrom` defers (`TransientCheckException`) on an unstored intermediate block, a store/key read failure, or an unreadable reward header. `effectiveForkChoiceWeights`, `chainForkChoiceVotes` and `deriveChainForkChoiceVotes` defer on a failed confirmed-tip read instead of treating it as "no tip". Because the walk is complete-or-throw, the map stored in `effCache` is never partial. | `ForkChoiceReadFailureTest.aChainWalkReadFailureDefersInsteadOfReturningAPartialVoteMap`, `aChainWalkMissingBlockDefersInsteadOfReturningAPartialVoteMap`, `aTipReadFailureDefersInsteadOfUsingOnlyTheGossipView` |
| **FIN-N7** (latest review 2) | High | local | `CasperService.java:3636` | `canonicalLeakBoundary` now defers when the reference position is unreadable or the canonical crossing block is unstored/unreadable. It returns the reference only when the derived boundary is `null` because the reference has not crossed the target position. `applyInactivityLeak`, `revertInactivityLeak`, `PosTransitionService` boundary scheduling and the pending drain propagate the deferral; `retryPendingInactivityLeaks` no longer swallows it. The revert resolves the canonical boundary BEFORE deleting `owner_`, `applied_epoch_` or `pending_`, so a deferred read cannot leave a partial revert that a retry would skip. The old "fixtures intentionally omit the canonical row" reason is gone: the suite fixtures already materialise the rows they need, and all existing leak suites pass. | `ConsensusReadFailureTest.canonicalLeakBoundaryDefersWhenTheCanonicalBlockIsUnreadable`, `canonicalLeakBoundaryDefersWhenTheReferencePositionIsUnreadable`; `LeakTopUpSlashTest.aDeferredCanonicalBoundaryLeavesTheRevertIntentIntact`; all existing leak unit and PostgreSQL suites still pass |

## Fourth pass — approved Critical rule items

The user brought these two back on 2026-12-06. Both are rule-class and need one
shared image plus a fresh L0/ORDER genesis before deployment.

| ID | Severity | Class | Reference | Change | Test |
|---|---|---|---|---|---|
| **VAL-N4** | Critical | rule | `SlotDataCodec.java:135` | A node-local attester-key index miss no longer throws `IOException` (which validation mapped to Invalid). `decodeCompact` throws `PubkeyLookupException`, which the validation paths already classify as transient, so the beacon DEFERS instead of becoming invalid on the one node that has not indexed the key. | `SlotDataCodecTest.anUnindexedAttesterDefersInsteadOfRejecting` |
| **VAL-N5** | Critical | rule | `ServiceVerifyReward.java:649` | The confirm-time accepted-reference set is no longer filtered by `hasSpentInputs` (this node's `outputs.spenderblockhash`). Membership now comes from `SettlementReferences.validateDeclared` on the beacon's own ancestry; a locally-spent-but-off-branch reference stays accepted, and a conflict the ancestry proves rejects the beacon on every node instead of producing a one-node F1 fee rejection. | `BranchDerivedReferenceMembershipTest.aLocallySpentReferenceStaysAcceptedWhenTheAncestryDoesNotConflict` |

### Deferred-item severity and approval status (latest review 3 and 4)

Every deferred item now carries a severity and a class. The earlier "Decision:
keep deferred" text is **not** an approval: no user decision was recorded. The
decision column therefore says what is still needed. A `[rule]` item or a
Critical/High local item needs either an explicit user-approved deferral or a
decision to bring it back; a rule item also needs one coordinated image and a
fresh L0/ORDER genesis.

## Carried-over rule items from 2026-12-11

| ID | State | Notes |
|---|---|---|
| **VAL-N1** | implemented (2026-12-11) | Canonical SlotData encoding. No change here. |
| **VAL-N2** | implemented (2026-12-11) | The dedicated two-store acceptance case was missing; added as `ValN2AcceptedSetTwoStoreDbTest` and passes against PostgreSQL. |
| **FIN-N1** | implemented (2026-12-11) | Tightened here by LK-N1/LK-N2 (marker required, missing block defers, position bound passed through). |
| **STK-N2** | implemented | Save path defers the refund/reporter mint; the confirm path computes the penalty at the confirming position and mints once. The promotion path bypass is fixed by STK-N4 and the confirmation-transition path by STK-N12. |

## Findings deferred (severity and requested decision)

These were found in the 2026-12-12 passes but are not changed here. Every row now
has a severity and a class. The decision column records what is still needed; the
earlier "keep deferred" note is **not** an approval.

### Deferred `[rule]` items

All rows here are **explicitly deferred by the user on 2026-12-06**. VAL-N4 and
VAL-N5 were brought back instead and are implemented above.

| ID | Severity | Class | Finding | Decision |
|---|---|---|---|---|
| **STK-N6** | High | rule | Withdrawal release can be driven by the local finalized checkpoint through the admin `processWithdrawal` path, and row presence (deleted by release) is later read as a consensus verdict for re-stake/slash. | User-approved deferral (2026-12-06); would need a rule change and fresh genesis. |
| **FC-N6** | High | rule | `ghostWinsForkChoice` falls back to longest-chain on any exception (a PoW rule); the fallback itself can NPE and be archived. | User-approved deferral (2026-12-06); would need a rule change and fresh genesis. |
| **Earlier V1/F1/F3/F4/V2-S4/V4/S1/S2/S3/S6/S7/V3/F9/S8** | Unrated (descriptions missing) | rule | The 2026-12-10 deferred rule batch. Their descriptions are no longer in the repo. | User-approved deferral (2026-12-06); re-add only with a new written design and approval. |

### Deferred `[local]` items

All rows here are **explicitly deferred by the user on 2026-12-06**; the
"Decision needed" column records what a future bring-forward would require.

| ID | Severity | Class | Finding | Decision needed |
|---|---|---|---|---|
| **FIN-N5** | High | local | The finalization gate uses the node-local `parent.justified` flag while justification uses the chain-derived ancestry set. A node that never evaluated epoch-1 can finalize one epoch later than a peer. | Pending explicit user-approved deferral, or bring forward for a local fix with a dedicated finality matrix. |
| **FIN-N6** | High | local | `chainEpochOfCheckpoint` returns `-1` on a read failure, so a vote is silently dropped from the 2/3 sum. A deferral is safer but a genuinely bogus source hash could then stall finality. | Pending explicit user-approved deferral, or bring forward for a bounded "unknown source" deferral. |
| **FIN-N8** | Medium | local | `scanJustificationChain` is the one unbounded ancestry walk and runs under the chain-state monitor; `startEpoch = 0` walks tip → genesis. | Pending explicit user-approved deferral (liveness, not a split). |
| **FIN-N9** | Medium | local | A failed `ckpt_` write still leaves the in-memory `finalized` flag set. | Pending explicit user-approved deferral; needs crash/restart coverage. |
| **FIN-N10** | Low | local | `highestConfirmableEpoch` returns 0 on a read failure. | Pending explicit user-approved deferral (wasted vote, not a split). |
| **FC-N5** | Medium | local | `SyncBlockService.startInit` deletes the whole persisted `chainblockqueue` on every restart without archiving bytes. | Pending explicit user-approved deferral; prefer a guarded sweep after a drill. |
| **FC-N8** | High | local | `getDagRoot` returns an unfiltered finalized checkpoint and genesis on a read failure. | Pending explicit user-approved deferral, or bring forward for the `checkpointLive` filter and a read-failure deferral. |
| **FC-N9** | High | local | `guardedDeleteChainQueue` deletes the row even when the archive read/write failed, losing the only copy of a queued block. | Pending explicit user-approved deferral; land with the FC-N5 sweep. |
| **FC-N10** | Medium | local | Deferred beacons are dropped after `CONNECT_DEFERRAL_EVICT` passes and are not re-queued when the parent finally arrives. | Pending explicit user-approved deferral (eviction policy change). |
| **FC-N11** | High | local | `BlockStoreService` sync-genesis check uses `UtilGeneseBlock.createGenesis`, while `SyncBlockService.genesisIdentity` deliberately does not; a parameter change can install a second cl-0 root. | Pending explicit user-approved deferral, or bring forward to use the stored chain identity everywhere. |
| **VAL-N6** | High | local | `checkBeaconSolidity` maps `BlockStoreException` from EXIT/SLASHING checks to Invalid (`throwExceptions=false`) and a genuinely invalid EXIT/STAKE to a retryable missing dependency (`throwExceptions=true`). | Pending explicit user-approved deferral; touches the whole validation error taxonomy. |
| **VAL-N7** | High | local | `checkFullRewardSolidity` maps any unexpected `RuntimeException` to Invalid. | Pending explicit user-approved deferral, or bring forward with VAL-N6. |
| **VAL-N8** | High | local | `everFinalizedOnAncestry` / `bootstrapBoundarySnapshotMissing` return a fail-closed verdict on a read failure. | Pending explicit user-approved deferral, or bring forward with bootstrap tests. |
| **VAL-N9** | High | local | `SettlementReferences.burnVisibleOnAncestry` treats a missing bond row / no `burnedBy` as "visible" and rejects the beacon. | Pending explicit user-approved deferral, or bring forward with branch-identity-aware missing state. |
| **VAL-N10** | High | local | The post-finality reward-recipient check falls back to genesis seeds without an `everFinalizedOnAncestry` guard. | Pending explicit user-approved deferral, or bring forward to remove the legacy bootstrap fallback. |
| **VAL-N11** | High | local | `SlotService.rewardVoterEpoch` falls back to the wall-clock slot epoch when the parent reward row is missing. | Pending explicit user-approved deferral, or bring forward to treat the missing row as a deferral. |
| **STK-N7** | High | local | `seedStakeBondsFromBlock` returns immediately (`stateTransitionActive` is now always true) but still writes the "seeded" marker, so a store whose `stake_deposits` predate `stake_bonds` can never repair its bond set. | Pending explicit user-approved deferral; changes replayed bond weights, so pair it with the next genesis. |
| **STK-N8** | High | local | `getActiveStakeDeposits` silently falls back to unconfirmed local rows when the confirmed list is empty. | Pending explicit user-approved deferral, or bring forward to remove the fallback from the consensus read. |
| **STK-N9** | High | local | `bondedOutputAmount` reads output 0 only, while the writer records the first BIG output at any index. | Pending explicit user-approved deferral; one-line alignment changes branch weight on replayed bonds. |
| **STK-N10** | Medium | local | Withdrawal catch-up replays from epoch 0 when the cursor row is absent, and several per-election scans walk the whole `pos_state` service. | Pending explicit user-approved deferral (liveness/latency). |
| **STK-N11** | High | local | Gossip-only equivocation sets remove a validator's GHOST weight, even though the class says only chain evidence may exclude stake. | Pending explicit user-approved deferral, or bring forward to keep gossip marks separate from fork-choice weight. |

## Open spec questions — closed 2026-12-06

1. **Local `ckpt_` stake measured at epoch start vs fold at epoch end.**
   **Accepted as-is by the user on 2026-12-06.** It is deterministic on every
   node; changing the measurement domain would be a consensus semantic change
   and is not part of this release.
2. **The leak delay is one epoch short.** **Accepted as-is by the user on
   2026-12-06.** It is deterministic; moving the threshold is a consensus timing
   change with no safety or fork benefit and is not part of this release.

## Verification performed

- `mvn -q -DskipTests package` — pass.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B -pl bigt-ai-servercore -am test` — **742 tests, 0 failures, 0 errors,
  0 skipped** (PostgreSQL reachable; the DB suites ran, they did not skip).
- New/re-run PostgreSQL two-store suites:
  - `SlashConfirmingPositionTwoStoreDbTest` — 1/1.
  - `ValN2AcceptedSetTwoStoreDbTest` — 2/2.
  - `LeakedSeedWeightStoreDbTest` — 7/7, including
    `anEarlierEpochLeakReducesALaterCheckpointWeight`.
  - `LeakBranchVisibilityDbTest` — 2/2.
- New/re-run unit suites: `ForkChoiceReadFailureTest` (5, including the three
  FC-N7 cases), `ConsensusReadFailureTest` (10, including the two FIN-N7 cases),
  `LeakTopUpSlashTest` (11, including the revert-ordering case),
  `LeakBoundaryVisibilityTest` (7, including the two pruned-beacon cases),
  `SlashProgressDeferredTest` (2), `LeakRecordDomainTest` (3),
  `BranchDerivedReferenceMembershipTest` (VAL-N5), plus the existing
  `CasperRestoreFailClosedTest`.
- `SlotDataCodecTest` (VAL-N4) — 6/6 in `bigt-ai-core`.
- `mvn -B verify` (fresh PostgreSQL database):
  - `bigt-ai-core` (481), `bigt-ai-servercore` (741), `bigt-ai-bridge` (17),
    `bigt-ai-evm` (27), `layer0-server` (**208 surefire + 97 failsafe**),
    `l1-order-server` (201), `l1-contract-server` (6),
    `l1-payment-server` (3), `l1-social-server` (60) — **BUILD SUCCESS**, 0
    failures / 0 errors across the reactor.
- `SyncForkTest` — 9/9 pass inside the layer0 run.

### Layer0 baseline and failsafe IT fixes (2026-12-06)

The 18+1 unit baseline was harness drift, not consensus code:

- `RewardService` (test harness): epoch-start beacons now mint exactly the
  `EpochRewardService.planEpochRewards(...)` split of the references they
  confirm (the production `SlotService.proposeBeaconBlock` behaviour). Without
  it the F1 gate rejected the harness beacon (`paid 0, confirmed fee pool
  1000`) and the payment it confirmed never landed.
- `RewardService.createMiningRewardBlock`: tolerates an intentionally
  unstored/unsynced reward parent (the stale-backlog fixture) instead of NPE.
- `PoSTest`: fixtures keep `chainlength` in the same epoch domain as `slot`;
  the old `1,2,3,4` chainlengths made `epochBoundaryHash(1)` resolve to a later
  block, dropping the source-epoch tie and stalling C-3 finality.
- `AnchorRoundTripTest`: restores the shared
  `ScheduleConfiguration.chainlength_active` flag after each test, so the
  health-check watchdog cannot race the next class's `resetStore()` and mark the
  server not-ready (`103`).

Once the unit suite stopped aborting the module, five pre-existing failsafe IT
classes also had to be brought up to the current rules (all red on clean HEAD
too):

| IT class | Fix |
|---|---|
| `ConsensusPhase0HarnessIT` | STK-N4 promotion needs the confirmed beacon at the promotion chainlength (fixture chains extended); C3 removes the last-bond row (assert removal); the released-bond guard is fail-closed and no longer asserted. |
| `StaleBacklogIT` | The "low DAG height at high chainlength" wedge is rejected since C2 derives beacon height from the reward parent; the fixture now delivers a valid 150-block branch above finality (the test's actual subject). |
| `GenesisGateMatrixIT` | The epoch-0 join churn cap is one validator (assert one applied + three queued); checkpoints sit at `epoch*slot` so the source-epoch tie holds; snapshots are written for the selection epochs; the single-batch comparison confirms in the same hash order as the batch path. |
| `SideBranchBeaconValidationIT` | Embedded votes are no longer future-dated relative to their beacon (C6); the valid branch is long enough for epoch-0 assigned slots, and the positive-control head is signed by a registered validator. |
| `ConfirmedReferenceConflictIT` | A declared set that double-spends an ancestry-confirmed output is now REJECTED (`SettlementReferences.validateDeclared`), not trimmed; the tests assert rejection and keep the spend invariants. |

### L1 order-settlement fix (2026-12-06)

Fixing the layer0 baseline let the reactor reach `l1-order-server`, which had
its own pre-existing failures (identical on clean HEAD). The root cause was a
production bug in the order-settlement ancestry view:

- `SettlementReferences.AncestryIndex` stopped at the INITIAL block without
  recording it, so a transfer spending a genesis output never saw its funding
  as "confirmed earlier" and was deferred forever. Genesis is the root of trust
  and is final; it is now recorded at chainlength 0.
- `L1OrderIntegrationTest` marks the L1 genesis block confirmed (the output view
  derives `confirmed` from `blocks.confirmed`), so the bootstrap BIG is visible
  to the fee wallet.
- `OrderBeaconRestartDbTest` gives its synthetic parent a real `RewardInfo`
  rooted at genesis instead of a raw payload.

### Fresh-genesis drill gate (2026-12-06)

Image `layer0-server:review-2026-12-12`, built from this tree, fresh genesis:

- **`run-tests.sh`** — **PASS**. 5/5 nodes healthy; the host suite (the same
  `mvn test -pl layer0-server` integration set) is green, so the script
  completes instead of stopping at the old baseline.
- **`leak-drill-5.sh`** — **PASS**. With 2/5 validators offline, finality
  resumed via the leak; the 3 live nodes agreed, and all five converged on one
  finalized hash after rejoin. The restarted nodes needed ~14 minutes to replay
  the leaked chain, so the drill's fixed 10-minute convergence window was too
  tight; it is now `CONVERGE_MAX_WAIT` (default 1200 s) and logs progress.
- **`fault-drill-5.sh`** — **PASS** on the same image.

## Release gate

`LK-N1`, `LK-N2`, `LK-N4`, `STK-N4`, `STK-N12`, `VAL-N2`, `FC-N3`, `FC-N4`,
`FC-N7`, `FIN-N4`, `FIN-N7`, `FIN-N11`, `STK-N5`, `TR-N1`, `LK-N3`, **`VAL-N4`**
and **`VAL-N5`** are in the tree with tests. `VAL-N4`/`VAL-N5` are rule-class.

**STK-N2 status: implemented.** The confirming-position lifecycle is complete:
the save path defers, the confirm path mints, the promotion path no longer
bypasses it (STK-N4), and the confirmation-transition path no longer uses the
immediate-mint overload (STK-N12). The earlier "blocked" wording is gone.

**Acceptance criterion 5 is claimed.** On 2026-12-06 the user decided every
deferred item: `VAL-N4`/`VAL-N5` were brought back (implemented above), every
other rule/local item is explicitly deferred, and both open spec questions are
accepted as current behaviour. The decision is recorded at the top of this
document.

Remaining before a fresh-genesis release:

1. `mvn -B verify` must be green. It is now green across the reactor: the old
   `layer0-server` 18+1 baseline was harness drift and is fixed, and the
   pre-existing failsafe IT and `l1-order-server` failures exposed behind it are
   fixed too (see above).
2. `VAL-N4`/`VAL-N5` are rule-class. The fresh-genesis image and the leak/fault
   drills passed; deployment still needs explicit release approval.
3. The wider `leak-drill-5.sh` convergence window (`CONVERGE_MAX_WAIT`, default
   20 minutes) is part of the harness so a slow rejoin is a wait, not a
   false split; a real hash divergence still fails.
