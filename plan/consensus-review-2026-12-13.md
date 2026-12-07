# L0/ORDER consensus review — 2026-12-13 findings

Baseline: `041ab193e`. Review input: a fresh four-area pass over
finality/inactivity leak, fork choice/sync, beacon/reward validation and
staking/slashing, skipping everything the 2026-12-12 review fixed or the user
deferred.

**Status: Phase 1–4 local fixes are in the tree with tests. The Critical/High
rule items (Phase 5) and the branch-derived leak/slash/exit design (Phase 6)
are NOT implemented: `AGENTS.md` and the review plan require an explicit user
decision and a fresh L0/ORDER genesis before they may land. No unrelated
working-tree change was present to preserve.**

## Approval boundary

| Class | Meaning | This change |
|---|---|---|
| local | keeps the current rule; every node reads the same chain | implemented where listed below |
| rule | changes what the chain accepts | **blocked on user approval + fresh genesis** |

The local fixes below only turn a node-local read failure into a retry, make an
unwind the exact inverse of apply, or make two nodes derive the same chain
fact. They do not add a new block-type arm to a core `switch`, add no L1 method
to `BlockStoreInterface`, and stay inside `bigt-ai-servercore` extension points.

## Implemented local fixes

| ID | Severity | Reference | Change | Test |
|---|---|---|---|---|
| **LK-N5** | Critical | `PosTransitionService.applyUnconfirmed`, `CasperService.revertInactivityLeak` | Leaks and PoS transitions are reverted in ONE descending-chainlength stream, with the leak first at the same position (the exact reverse of apply). A "superseded" leak mint during an unwind is now an error that aborts, instead of skipping the restore and deleting the delta rows. | `LeakTopUpSlashTest`, `LeakRevertRestoresBondTest`, `LeakDeferralOrderTest` (existing), full servercore suite |
| **VAL-N13** | Critical | `DatabaseFullBlockStoreBase.UPDATE_BLOCKEVALUATION_CONFIRMED_CHAINLENGTH_SQL`, `ServiceVerifyReward` unwind | A re-confirmation keeps the EARLIEST chainlength (`LEAST` when the row is already confirmed) instead of overwriting it. The unwind also skips unconfirming a block the winning branch still references. A later epoch-start beacon can no longer move a mid-epoch-confirmed block into its own interval and take it down on reorg. | `ChainlengthReconfirmationDbTest`, full reorg suites |
| **LK-N6** | Critical | `CasperService.finalityOnAncestry`, `CasperService.leakFinality`, `applyInactivityLeak` | A `TransientCheckException` (or a `BlockStoreException`) from the finality/leak ancestry walk now aborts the confirm batch instead of returning an incomplete result that froze un-leaked weights. Applying an epoch's leak also drops the boundary-keyed validator snapshot so a later reader re-derives the post-leak set. | `ConsensusReadFailureTest.finalityOnAncestryDefersWhenTheBeaconWalkIsUnreadable`, leak suites |
| **STK-N13** | Critical | `DatabaseFullBlockStore.getActiveStakeDepositsOnAncestry` | The `onWalk` activation branch is gone. The reader uses the ONE stored activation epoch (which includes the churn delay, or 0 for a seed replacement); a queued STAKE with no activation stays out. | Covered by `WithdrawalChurnConvergenceDbTest`, `ElectionSnapshotDomainTest`, full suite |
| **FC-N13** | High | `BlockStoreService.connectFailureDisposition` | A plain `RuntimeException` now DEFERS and keeps the queue row; only a `VerificationException` verdict is archived. | `ConnectFailureDispositionTest` |
| **VAL-N14** | High | `BlockSaveService.saveBlockPermissive` | Client-submitted token creations use `batch=false`, taking the full UTXO/value-conservation/script check instead of the producer shortcut. CROSSTANGLE keeps its existing fail-closed anchor path. | Full `ServiceBaseCheck`/token suites |
| **VAL-N15** | High | `RandaoService.commitRevealSeedAtBoundary`, `preBoundaryAncestryComplete` | A failed anchor/inclusion/ancestry read now defers instead of silently falling back to the raw boundary hash. A positive seed is only cached after the complete-ancestry check. | `RandaoService` suites in the full servercore run |
| **VAL-N16** | High | `CasperService.includedAttestationsFrom` | A missing INTERMEDIATE confirmed ancestor defers. Only a pruned block, the walk's own unstored start (a beacon under validation), or the lookback limit ends the walk. | `BranchDerivedReferenceMembershipTest`, `IncludedAttestationsFaultInjectionTest` |
| **STK-N17** | High | `PosTransitionService.pendingKey` / `clearPendingTransition` | A durable churn requeue is keyed by the beacon that wrote it (`p_<beacon>_<block>`), so a later beacon cannot overwrite the earlier row. Unwinding the later beacon leaves the earlier queued apply intact. | `PendingTransitionKeyTest`, full `WithdrawalChurnDeterminismTest` / `WithdrawalChurnConvergenceDbTest` suites |
| **STK-N18** | High | `StakeService.depositActivationEpoch`, `SlotService.currentChainEpoch` | A read failure no longer falls back to the local confirmed tip or epoch 0; it defers. | `ConsensusReadFailureTest.currentChainEpochDefersOnATipReadFailure`, `...depositActivationDefersWhenTheParentPositionIsUnreadable` |
| **STK-N19** | High | `StakeService` proposal-equivocation apply | A `null` expected proposer at confirm time defers and writes no applied marker instead of making a validated slash a node-local no-op. | Full slashing suite |
| **STK-N21 / FC-N14** | Medium | `PosTransitionService.applyUnconfirmed` | A failed transition enumeration or referenced-block read rethrows `TransientCheckException`; only a store that genuinely cannot enumerate keys keeps the legacy no-index shape. | `ConsensusReadFailureTest.transitionEnumerationDefersOnAStoreFailure` |
| **FC-N15 / LK-N8** | Medium | `BlockPruneService` | A pending-leak read failure skips the prune pass. Pruning is capped at `pendingBoundary - FINALITY_WALK_STEPS`, keeping the ancestry the leak/finality walk descends. | `BlockPruneServiceTest`, updated `PruneConfigurationGuardTest` |
| **FC-N16** | Medium | `GhostService.preferCandidate` | A store failure rethrows instead of returning "no preference", so the reconcile and connect paths both defer. | `ForkChoiceReadFailureTest` |
| **VAL-N18** | Medium | `ServiceVerifyReward.unconfirmBeaconAndInterval` | Replacing a beacon at the same slot/height unconfirms its whole chainlength interval, not only the beacon. | Full reorg/supersession suites |
| **STK-N22** | Medium | `StakeService.slashChainlengthOnAncestry` | The correlation numerator reads branch-keyed slash records filtered by the confirming beacon's ancestry and position; the legacy per-pubkey row is only a fallback when no branch record exists. | `SlashChainlengthOnAncestryTest`, full slashing suite |
| **FC-N12** | High | `ServiceVerifyReward` finality guard, `BlockStoreService` connect/reconcile | The reorg guard refuses only when the finalized block is on the branch being unwound (`descendsFrom(newHead, finalized)`), not merely when the split height is below it. An adopt/extend whose pinned finalized checkpoint is not stored yet defers. | `ForkChoiceFinalityStillSafeTest`, `FinalizedAnchorChainLockTest`, full suite |

## Deferred — rule changes (Phase 5, blocked on user approval + fresh genesis)

These change what the chain accepts. They are NOT implemented. They need one
coordinated image and a fresh L0/ORDER genesis before they can ship.

| ID | Severity | Why it is a rule change |
|---|---|---|
| **VAL-N12** | Critical | The 40-beacon `CHAINLENGTH_CUTOFF` lookback cannot see an older spender. A branch-tagged spender index is required; the old window would accept a double spend more than 40 beacons deep. |
| **STK-N15** | Critical | Slash/exit records must use the confirming beacon's parent position, not the submitter-chosen container parent. Changes which epochs a slash applies to. |
| **STK-N16** | High | A key that re-stakes after withdrawing must stay inactive and its old offence must not be slashable again. Changes re-stake/slash admission. |
| **STK-N20** | Medium | Spending a bond must wait for the recorded withdrawal release tranche. |

## Deferred — design-sized (Phase 6, needs a new written design)

| ID | Severity | Why it is deferred |
|---|---|---|
| **STK-N14 / LK-N7** | Critical | Leaks, slashes and exits recorded on a branch this node has not confirmed are invisible to it. The branch-derived state design extends `plan/h7-branch-membership-2026-12-09.md`; the interim `jstate_` rule also needs a decision. |

## Remaining local gaps (recorded, not silently deferred)

These are explicitly listed so the next review does not have to rediscover
them. They are local and can be brought forward without a new genesis, but they
are not part of this change set:

- **LK-N6 / VAL-N17:** implemented for the leak apply path (the boundary-keyed
  snapshot row is dropped when its leak applies). A snapshot written before an
  epoch's leak is still pending is not pre-emptively invalidated; the next
  apply drops it.
- **STK-N13:** the snapshot prune still uses a wall-clock timer rather than a
  finalized-position bound.
- **STK-N17:** the legacy `p_<blockHash>` rows written by an older build are
  still read by the drain path; they are not migrated. Fresh genesis has none.
- **FC-N12:** `GhostService.descendsFromFinalizedAnchor` remains permissive when
  the pinned checkpoint is absent; the connect and reconcile adoption paths now
  defer, but the hybrid-vote path is not yet unified with them.
- **FC-N16:** only the `preferCandidate` read-failure rule was unified. The
  full reconcile-vs-connect adoption predicate remains two code paths.

## Verification performed

- `mvn -B -pl bigt-ai-servercore -am test` — **753 tests, 0 failures, 0 errors,
  0 skipped** (PostgreSQL reachable; the DB suites ran).
- New/re-run suites:
  - `ConsensusReadFailureTest` — 14/14 (4 new Phase-1 cases).
  - `ConnectFailureDispositionTest` — 3/3.
  - `BlockPruneServiceTest` — 2/2.
  - `ChainlengthReconfirmationDbTest` — 1/1 (DB assertion on the
    re-confirmation interval; `VAL-N13`).
  - `PendingTransitionKeyTest` — 1/1 (`STK-N17`).
  - `SlashChainlengthOnAncestryTest` — 1/1 (`STK-N22`).
  - `PruneConfigurationGuardTest` — 3/3 (updated for the new
    `boundary - FINALITY_WALK_STEPS` cap).
  - Existing leak, slash, fork-choice, withdrawal and two-store suites all
    green.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -q -DskipTests package` — pass.
- `mvn -B verify` — **BUILD SUCCESS** across the reactor:
  - `bigt-ai-core` 481 (8 skipped), `bigt-ai-servercore` 753 (0 skipped, DB
    suites ran), `bigt-ai-bridge` 17, `bigt-ai-evm` 27,
    `layer0-server` 208 surefire + 97 failsafe (9 + 1 skipped), `l1-order-server`
    201 (8 skipped), `l1-contract-server` 6, `l1-payment-server` 3,
    `l1-social-server` 60 — 0 failures / 0 errors.

## User decisions (2026-12-13)

The user answered the three open questions:

1. **Phase 5 rule changes — APPROVED, all four:** `VAL-N12`, `STK-N15`,
   `STK-N16`, `STK-N20`. They land in the same coordinated image and fresh
   L0/ORDER genesis; there is no second genesis planned for the deferred pair.
2. **STK-N14 / LK-N7 — START THE WRITTEN DESIGN NOW, NO CODE.** The design
   extends `plan/h7-branch-membership-2026-12-09.md` and is recorded in
   `plan/branch-derived-state-design-2026-12-13.md`. Code is gated on design
   review. The interim rule is to keep the existing freeze-hash
   `jstate_<epoch>_<freezeHash>` keying and treat it as a cache, derived on
   miss — never regress it to an epoch-only key.
3. **Release — BUNDLE.** Phases 1–4 ship with the same coordinated image and
   fresh genesis as the Phase 5 rules. They are **not** pushed to the current
   chain.

Consequence: the next milestone is one fresh-genesis release containing
Phases 1–5 plus the Phase 6 design (implementation to follow review). The
current tree stays exactly as verified above until that milestone is cut.

## Decisions needed from the user (historical, answered above)

1. **Approve the Phase 5 rule changes** for the next fresh genesis: `VAL-N12`,
   `STK-N15`, `STK-N16`, `STK-N20`. Recommendation unchanged: at least
   `VAL-N12` (money creation) and `STK-N15` (loss of finality).
2. **STK-N14 / LK-N7:** start the branch-derived design now, or ship only the
   `jstate_` interim fix this round?
3. **Release:** Phases 1–4 also change running behaviour on L0. Recommendation:
   ship them together with the next fresh genesis, not to the current chain.
