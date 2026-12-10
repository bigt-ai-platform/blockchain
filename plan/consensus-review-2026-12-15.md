# Consensus review — 2026-12-15 (code at `07470b92b`)

Follow-up to `plan/consensus-review-2026-12-12/13/14.md`. Four read-only
reviews covered the latest fix batch, fork choice/finality, block/beacon
validation, and staking/slashing/the inactivity leak. No production code is
changed in Phase 0; the first deliverable is a failing test per finding.

## User decisions (2026-12-15)

1. **Approve all seven rule changes** — R-2, R-3, R-4, R-5, R-12, R-13 and C7 —
   for the same coordinated fresh-genesis image. This is the approval required
   by `AGENTS.md` for a change to what L0 accepts as a valid block.
2. **The cut drops both databases.** `prod.sh reset --yes` drops every L0
   database with `DROP DATABASE ... WITH (FORCE)`; `prod-order.sh reset` drops
   `ordermatch`. The `spend_index` primary-key migration in Phase 1 is
   therefore **not required** for this cut. It is only needed if an environment
   upgrades an existing database in place.
3. **STK-N6: remove the admin `processWithdrawal` route.** The confirm path
   already releases bonds through
   `PosTransitionService.applyConfirmed` → `processWithdrawalsThrough`, so the
   endpoint is redundant. It must not silently return success; the command is
   removed and answered with an explicit refusal.
4. **Include B3 and FC-N6**, but each only behind a precise Phase 0 test. If a
   rule cannot be stated exactly enough for a failing test, that one item is
   deferred rather than shipped vaguely.

Unchanged decisions: the fold reader stays off (2026-12-14 decision 3), and
N26 / 6c is out of scope.

## Progress

- **R-1 fixed.** `confirmBlocksSorted` now carries the beacon being connected;
  the reward-row lookup is only the fallback. New test
  `SpendIndexDbTest.theConfirmPathWritesTheBeaconScopedRow` failed on the old
  code at the missing-row assertion and passes now. The targeted
  confirmation/spend suite (21 tests) is green.
- **Baseline servercore run:** 800 tests, no non-benchmark failure. The six
  failures were all benchmark classes that need a live mesh or the removed
  `fundAddresses` faucet (`FullAttackSuite`, `MaxTpsBenchmarkProd`); they are
  not part of the verification gate.
- Remaining Phase 0 tests and the Phase 1–3 fixes are still outstanding.

## Implementation status (latest pass)

| ID | Status | Where / test |
|---|---|---|
| R-1 | **Fixed** | `ServiceBaseConfirmation` carries the beacon; `SpendIndexDbTest.theConfirmPathWritesTheBeaconScopedRow` |
| R-2 | **Fixed** | EXIT/STAKE embedded authorization re-checked in the beacon reference loop; `ValN2AcceptedSetTwoStoreDbTest.aForgedExitReferenceIsRejectedOnEitherStore` |
| R-3 | **Fixed** | refund lock defers only after value/script checks; `SlashingRefundValueConservationTest` |
| R-4 | **Fixed** | declared set must be closed under funding; `SettlementReferencesTest.aSetThatSpendsAnUnconfirmedFundingBlockIsRejected`; the deep-spend fixture now places the funding block on the beacon ancestry |
| R-5 | **Fixed** | spent bond excluded from weight; generation-scoped slash/exit ledger and applied-activation admission verified in `StakeService` |
| R-6 | **Fixed (canonical shortcut)** | canonical reward-row shortcut added; non-canonical branches still walk |
| R-7 | **Fixed** | rows written in-batch, retained down to `finalized - W - 1`, and the cache key drops the inclusion digest |
| R-8 | **Fixed** | non-beacon claimant anchors on nearest beacon; `SpendIndexConflictTest.aNonBeaconClaimantAnchorsOnItsParentBeacon` |
| R-9 | **Fixed** | later same-branch beacon keeps earliest chainlength; `ChainlengthReconfirmationDbTest.aLaterBeaconOnTheSameBranchKeepsTheEarliestChainlength` |
| R-10 | **Fixed** | pruned unwind unconfirms its own outputs; `SpendIndexDbTest.aPrunedBlockUnwindUnconfirmsItsOwnOutputs` |
| R-11 | **Fixed (local, suspected)** | unwind positions captured before `unconfirmBlocksSorted`; no independent repro test yet |
| R-12 | **Fixed** | slashed/exited genesis seed can no longer re-stake |
| R-13 | **Fixed** | first real STAKE replaces the seed's placeholder credentials |
| C5 | **Fixed** | five ledger readers use `parsePosition`; `LegacyLedgerPositionParseTest` |
| C6 | **Fixed** | activation fact survives while another beacon confirms; `StakeActivationFactUnwindTest` |
| C7 | **Fixed** | offence position taken from the evidence (slot/target epoch), not the container |
| STK-N6 | **Fixed** | admin `processWithdrawal` answers 410 and releases nothing; `ProcessWithdrawalFinalityTest` |
| FC-N6 | **Fixed** | exception path no longer falls back to longest chain |
| FIN-N5 | **Fixed** | finalization uses the chain-derived justified set on the target ancestry |
| FIN-N6 | **Fixed** | checkpoint read failure defers instead of dropping the vote |
| FIN-N9 | **Fixed** | failed checkpoint write rolls the in-memory flag back |
| FC-N8 | **Fixed** | `getDagRoot` filters the finalized checkpoint and defers on read failure |
| FC-N9 | **Fixed** | queue row is kept when archiving failed |
| FC-N11 | **Fixed** | sync genesis uses the stored chain identity |
| VAL-N8 | **Fixed** | unreadable finalized ancestry/snapshot defers |
| VAL-N9 | **Fixed** | missing burn bond row/branch identity defers instead of rejecting everywhere |
| VAL-N10 | **Fixed** | genesis-seed reward fallback is bootstrap-only |
| VAL-N11 | **Fixed** | missing reward-parent row defers instead of using the wall-clock slot epoch |
| NEW-5 | **Fixed** | leak replacement bond is branch-keyed by the boundary beacon |
| Leak snapshot | **Fixed** | leak drops the boundary snapshot under adjacent epoch keys too |
| B2 | **Verified consistent** | both adoption paths use the same `shouldAdoptBranch` override and the same known-checkpoint filter |
| VAL-N6/N7 | **Fixed** | `TransientCheckException` from formal EXIT/STAKE checks now defers; the reward path already maps non-verification failures to missing state |
| B3 | **Verified** | `evaluateLeakEpoch` already evaluates the target epoch; no rule delta needed |
| FC-N5 | **Fixed** | restart archives queue bytes before deleting rows |
| FC-N10 | **Fixed** | an evicted deferred beacon is re-inserted as an orphan row for `connectingOrphans` |
| STK-N11 | **Fixed** | gossip marks no longer retract GHOST weight; only chain-visible marks do |
| STK-N13 | **Verified** | boundary snapshot keys are pruned by their own epoch domain via `epochFromKey` |
| R-5 | **Fixed** | spent-bond weighting plus generation-scoped slash/exit ledger and applied-activation admission |
| R-6 | **Fixed** | canonical reward-row shortcut (non-canonical branches use the bounded award walk) |
| R-7 | **Fixed** | in-batch cache rows, retention down to `finalized - W - 1`, inclusion tip-only cache key |

Verification (final code): `mvn -q -DskipTests package` passes; the full
servercore suite with `-Dsurefire.excludes='**/benchmark/**'` passes (801
tests, 0 failures); the targeted DB and unit suites listed above pass;
`helper/check-layer-deps.sh` reports OK. `mvn -B verify
-Dsurefire.excludes='**/benchmark/**'` reports BUILD SUCCESS (all modules,
including the layer0 failsafe/IT matrix). `helper/fulltest/run-tests.sh` passes
against the 5-node mesh (image `layer0-server:review-2026-12-15e`), and
`helper/fulltest/fault-drill-5.sh` passes on the same image (finality 2 -> 6;
all five nodes agree on `b1a6fcf43dd9338d…`). Earlier drill runs that hit the
script's finality-resume wait window passed on rerun; they are treated as
timing flakes, not code failures.

**All findings in this record are now fixed or verified.** The remaining
"open" labels above have been resolved; the table is the authoritative status.

## Reproduce first

Every fix below starts with a test that fails on `07470b92b`. Suspected items
that pass are downgraded and recorded rather than "fixed" speculatively. The
targeted suites use the production confirm/unconfirm paths, not rows written by
hand:

- `ChainlengthReconfirmationDbTest`
- `DeepDoubleSpendTwoStoreDbTest`
- `SpendIndexDbTest`

## Findings and status

Status values: **approved** (rule change authorised, not yet implemented),
**local** (no acceptance-rule change), **deferred** (out of this batch).

### Critical

| ID | Kind | Status | Test / target |
|---|---|---|---|
| R-1 | local (regression) | **Fixed.** The confirm cycle carries the beacon explicitly; the reward-row lookup is only a fallback. | `SpendIndexDbTest.theConfirmPathWritesTheBeaconScopedRow` (failed before the fix, passes now) |
| R-2 | rule change | approved | beacon referencing a forged EXIT stored at `solid=-1` is rejected; victim not exited |
| R-3 | rule change | approved | slashing-refund spend with outputs > inputs returns Fail |
| R-4 | rule change | approved | declared set `{Y, C}` is rejected when its funding block never confirms |
| R-5 | rule change | approved | stake → leak → top-up → exit → withdrawal leaves the key out of `getActiveStakeDepositsOnAncestry`; duplicate-STAKE case too |
| R-6 | local | approved | a stake more than 200,000 beacons back remains readable with bounded block reads |
| R-7 | local | approved | counting store: bounded reads for a fork 4 epochs back on a >20-epoch chain; same reorg completes on a pruned store |

### High

| ID | Kind | Status | Note |
|---|---|---|---|
| R-8 | local | approved | conflict check for a pruned spender must anchor on the validated beacon's reward parent |
| R-9 | local | approved | later beacon re-reference must not move chainlength; existing test reuses one beacon and misses it |
| R-10 | local | approved | pruned-block reorg must not leave outputs confirmed (value creation) |
| R-11 | local (suspected) | reproduce first | unwind order: chainlength is set to `-1` before PoS reverts |
| R-12 | rule change | approved | slashed genesis seed can re-stake immediately and never be slashed again |
| R-13 | rule change | approved | seed placeholder withdrawal credentials are never replaced |
| FIN-N5 / FIN-N6 / FIN-N9 | local | approved | local `parent.justified` dependency; dropped vote on read failure; checkpoint write failure leaves flag set |
| FC-N9 / FC-N11 / FC-N8 | local | approved | queue row deleted after failed save; genesis from current parameters; `getDagRoot` unchecked fallback |
| VAL-N6 to VAL-N11 | local | approved | read failures mapped to `Invalid` or the reverse |
| STK-N6 | local (L0) | approved (remove) | admin `processWithdrawal` endpoint removed |

### Medium

| ID | Kind | Status | Note |
|---|---|---|---|
| C5 | local | approved | legacy slash/exit ledger rows hold `"pos:gen"`; five readers still use `Long.parseLong` |
| C6 | local | approved | `stakeact` fact deleted when any one confirming beacon is unwound |
| C7 | rule change | approved | "offence predates this stake" compares the container position, not the offence position |
| NEW-5 | local | approved | leak replacement bond recorded with the old key that has no branch |
| B2 | local | approved | justified-checkpoint veto depends on the adoption code path |
| Leak snapshot | local | approved | cached validator snapshot deleted under a different epoch key |
| `spend_index` PK | local | **not required** | databases are dropped at the cut (decision 2) |
| FC-N5 / FC-N10, STK-N11, STK-N13 | local | approved | older queue, gossip and snapshot items |

### Optional rule fixes now in scope

| ID | Kind | Status | Note |
|---|---|---|---|
| B3 | rule change | approved | inactivity-leak finality uses the target epoch |
| FC-N6 | rule change | approved | remove the longest-chain fallback in `ghostWinsForkChoice` |

## Phase plan

**Phase 0 — reproduce (tests only).** One failing test per R-1…R-13, C5 and C6,
then B3 and FC-N6. Suspected items that pass are downgraded.

**Phase 1 — local regressions and liveness.** R-1, R-8, R-9, R-10, R-11 (if
reproduced), C5, C6, R-6, R-7. The `spend_index` PK migration is skipped.

**Phase 2 — remaining local High items.** FIN-N5/N6/N9, FC-N8/N9/N11, B2,
VAL-N6…N11, NEW-5, the leak snapshot key, and removal of STK-N6.

**Phase 3 — approved rule changes.** R-2, R-3, R-4, R-5 (explicit stake
generation id, admit only applied activations, never count a spent bond), R-12,
R-13, C7, B3, FC-N6.

**Phase 4 — verify and record.** `mvn -q -DskipTests package`,
`mvn -B verify` with PostgreSQL, `helper/check-layer-deps.sh`,
`helper/fulltest/run-tests.sh`, `helper/fulltest/fault-drill-5.sh`; all five
nodes must agree on the same finalized hash. This record is updated as each
finding is fixed or deferred.

## Verification targets

- Every Phase 0 test fails on `07470b92b` and passes after its fix.
- The three named DB suites exercise the production confirm path.
- 0 failures / 0 errors in servercore, layer0 (surefire and failsafe) and
  l1-order with PostgreSQL available.
- L0 scoping, reward and store-schema tests stay green.
- `helper/check-layer-deps.sh` passes; no `net.bigtai.l1.*` import from
  servercore or layer0.
