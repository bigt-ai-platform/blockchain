# Phase 5 rule implementation plan (approved 2026-12-13)

**Status: approved in principle, NOT implemented. `[rule]`. Ships only with one
coordinated image and a fresh L0/ORDER genesis.**

The four Phase 5 items were approved together on 2026-12-13 (see
`plan/consensus-review-2026-12-13.md`). This file is the file-level plan so the
implementation can be reviewed before any L0 consensus code changes. The
branch-derived reader they should share is specified in
`plan/branch-derived-state-design-2026-12-13.md`.

## Implementation status (2026-12-13)

- **VAL-N12 — implemented in the tree.** New durable `spend_index` table
  (`hash, outputindex, blockhash, spenderblockhash, confirmedchainlength`,
  PK on the outpoint, earliest confirmation wins), created from
  `getCreateTablesSQL()` and ensured additively from `updateDatabse()`. Written
  from the confirmation batch and the non-batch confirm path; removed by the
  matching unconfirm; pruned with the spent output below the finalized floor.
  The conflict check (`checkSpentByOther` / `spentByOther`) consults the index
  when the spender body is gone, and defers on an unreadable index.
  Tests: `SpendIndexConflictTest` (3) and `SpendIndexDbTest` (3, real
  PostgreSQL). Full servercore: **759 tests, 0 failures / 0 errors / 0
  skipped**; `layer-dependency guard: OK`.
- **STK-N15 — implemented in the tree.** The effective position is the
  confirming beacon's parent (`L - 1`), and the withdrawable epoch is derived
  from that position. One helper, `PosTransitionService.confirmationParentPosition`,
  is used by the live transition path, the `BlockStoreService` confirmation and
  re-promotion scans, and the `StakeService` re-promotion path. The branch and
  legacy slash/exit ledgers are force-written with the confirmed position, so a
  save-time container parent can no longer decide the epoch.
  Tests: `ConfirmationParentPositionTest` (3), updated
  `SlashConfirmingPositionTwoStoreDbTest` (now asserts the 640 / 641 parent
  case), updated `TransitionRetryDurabilityTest` (the retry re-derives from the
  original beacon's parent). Full servercore: **762 tests, 0 failures / 0
  errors / 0 skipped**; `layer-dependency guard: OK`.
- **Test isolation:** the durable `spend_index` is chain state, so
  `resetStore()` must drop it (added to `getDropTablesSQL`). Otherwise a reused
  store/test replays an outpoint the previous chain already spent. The L1 order
  schema guard also asserts the table is provisioned.
- **Verification:** `mvn -B verify` — **BUILD SUCCESS** across the reactor
  (servercore 762; layer0-server 208 surefire + 97 failsafe; l1-order-server
  201; all other modules green). `mvn -q -DskipTests package` passes.
- **STK-N20 — implemented in the tree.** The bond spend guard now waits for the
  **recorded release tranche**, not the nominal `withdrawableEpoch`. A
  churn-deferred withdrawal is released in a later tranche; `recordBondRelease`
  records the processing epoch (the tranche) and `bondReleaseEpoch` trusts only
  that marker (absent = still locked, falling back to the row/bond guard). A
  marker write failure now aborts the release instead of deleting the row
  without its release fact.
  Test: `BondReleaseFinalityHeightDbTest` (updated to the deferred-tranche
  case). Withdrawal churn/branch and two-store suites remain green.
- **STK-N16 — implemented in the tree.** A re-stake after withdrawal is a new
  **generation**. Slash/exit ledger values now carry `position:generation`
  (the earliest bond block of the current deposit); `isSlashedOnAncestry`,
  `isExitedOnAncestry`, `slashChainlengthOnAncestry` and the withdrawal-release
  reader ignore records whose generation differs, while legacy `position`-only
  rows keep their old meaning. `applyStakeBlock` already creates a fresh
  activation for the new generation (H6 still retires a slashed/exiting key
  while its row exists); this is now pinned by a DB test.
  Test: `ReStakeGenerationDbTest` (withdraw → re-stake: fresh activation, old
  slash/exit do not mark the new generation).
- **All four Phase 5 items are implemented.** Verification: `mvn -B verify` —
  **BUILD SUCCESS** across the reactor (servercore **763**; layer0-server 208
  surefire + 97 failsafe; l1-order-server 201; all other modules green).
  `helper/check-layer-deps.sh` OK; `mvn -q -DskipTests package` pass.

## Order and rationale

1. **VAL-N12** — money creation; the only item that lets value be duplicated.
2. **STK-N15** — loss of finality; the position rule the branch design also uses.
3. **STK-N16** — re-stake generation; depends on the STK-N15 position model.
4. **STK-N20** — bond spend gating; smallest, but shares the withdrawal/refund
   machinery touched by STK-N16.

If the Phase 6a `AncestryFold` extraction lands first, STK-N15/STK-N16 should be
written against it so the chain has one position/activation definition rather
than two.

## VAL-N12 — deep double spend beyond the lookback

**Root cause.** `ServiceBaseConfirmation.checkSpentByOther` and `spentByOther`
return `NoConflict` when the spender block is not stored locally or is outside
the reward window (`getBlockWrap(spender) == null`). The reward walk is bounded
by `CHAINLENGTH_CUTOFF = 40`, so a spender older than that is invisible and two
spends of one outpoint can both confirm.

**Approach: durable, branch-tagged spend index.**

- New durable row keyed by the spent outpoint:
  `(source_block, source_tx, source_index) -> (spender_block, confirming_beacon,
  confirmed_position)`. Earliest confirmation wins (VAL-N13 semantics); never
  overwritten by a later re-confirmation.
- Written when a spender is confirmed (reward reference set), not at block save,
  and kept until the outpoint falls below the finalized floor. It is not a cache
  and must survive the reward-window prune.
- Read in the conflict check *before* trusting `getBlockWrap`:
  - entry absent and spender not stored -> the existing sync-gap defer, not a
    verdict;
  - entry present and the confirming beacon is on the claimant's branch at or
    below `positionBound` -> definite conflict (the deep spend);
  - entry present but its beacon/branch is unreadable -> `TransientCheckException`
    (defer), never `NoConflict`.
- Branch tag is the confirming beacon hash, resolved with
  `SettlementReferences.beaconConfirmedOnAncestryAtOrBelow`; a spend on a
  sibling branch must not block this branch.
- Reorg removes the row when the spender is unconfirmed on the surviving branch
  (same unwind path that clears `spent`/`spenderblockhash`), so the outpoint is
  spendable again.

**Files.** `DatabaseFullBlockStoreBase` (DDL + SQL), `PostgreSQLFullBlockStore`
(`ensure*`), `BlockStoreInterface` (UTXO read/write), the confirmation write in
`BlockSaveService`/`ServiceBaseConfirmation`, and the conflict read in
`ServiceBaseConfirmation.checkSpentByOther` / `spentByOther`. Store schema stays
in the module store subclasses where a module owns it; this is core UTXO schema.

**Tests.** Deep spend (older than `CHAINLENGTH_CUTOFF`) on the same branch is a
conflict; a spend on a sibling branch is not; reorg of the spender frees the
output; pruned-spender lookup still conflicts; two-store PostgreSQL agreement;
idempotent re-confirmation keeps the earliest position.

**Risks.** Pruning vs. durability; not resurrecting a spent output on reorg; the
index must be written only from the confirmation set, never from unconfirmed
mempool/L1 state.

## STK-N15 — slash/exit position

**Root cause.** Apply paths derive the position from the container's parent in
some paths and from the confirming beacon in others. The approved rule: a
slash/exit applies at the **confirming beacon's parent position**, never the
submitter-chosen container parent.

**Approach.** One helper `confirmationPositionOf(Block confirmingBeacon)` used by
every path:

- `PosTransitionService.applyTransition` (SLASHING and EXIT),
- `StakeService.applySlashingBlockDeferred` / `applySlashingConfirmed` /
  `applyExitConfirmed`,
- `BlockStoreService.resetReferencedWithdrawables` /
  `findConfirmingEpochFromStore`.

The container parent may still be validated as structure, but it must not decide
the epoch. A missing confirming beacon stays a defer (STK-N2 behaviour).

**Tests.** A slash confirmed by beacon B applies at parent(B), including when the
container's parent is an earlier beacon; a late confirmation cannot lower an
earlier epoch's weight; the same for EXIT; two-store agreement; reorg restores
the pre-slash weight.

## STK-N16 — re-stake after withdrawal

**Root cause.** A key that withdraws and re-stakes can re-enter the active set
and its earlier offence can be counted against the new bond.

**Approach.** Bind validator generation to the originating STAKE block, not the
pubkey alone:

- a pubkey with a released/withdrawn generation stays inactive until a NEW bond
  is confirmed after the withdrawal release epoch;
- slash/exit correlation keys on `(pubkey, generation)` so an old offence cannot
  seize or re-slash a later bond;
- the active-set reader exposes the generation (the `BranchValidator` record in
  the branch design already carries `originStakeBlock`).

**Tests.** Withdraw then re-stake stays inactive until the new bond's activation;
an old slash does not touch the new bond; a re-stake does not re-open the old
offence; two-store agreement.

## STK-N20 — bond spend waits for the release tranche

**Root cause.** Spending a bonded output checks the refund lock but not the
recorded withdrawal release tranche, so a bond can be spent before its tranche.

**Approach.** The bonded-output spend guard reads the validator's recorded
`withdrawableEpoch`/release position and rejects a spend before it, in addition
to the existing refund lock. Missing/unreadable release state is a defer, not a
pass.

**Tests.** Spend before release rejected; spend after release accepted; a refund
lock and a normal bond follow the same gate; reorg of the withdrawal re-locks;
two-store agreement.

## Cross-cutting

- Schema: add columns/tables through `updateDatabse()` per-column `ensure*`
  probes; `getCreateTablesSQL()` only runs on a store with no `settings` table.
- Fresh genesis only; no migration of old node-local ledgers.
- Every change needs a two-store PostgreSQL test and the existing leak, slash,
  withdrawal and fork-choice suites.
- Run `mvn -B -pl bigt-ai-servercore -am test`, `mvn -B verify`,
  `helper/check-layer-deps.sh`, and `mvn -q -DskipTests package` before handoff.
- No L1 method on `BlockStoreInterface`; no new L1 block-type arm in a core
  `switch`; no import across the L0/L1 boundary.

## Open items to settle before coding

- VAL-N12: exact finality floor for retaining the spend index, and whether the
  index lives in `txreward` or a new table.
- STK-N15: confirm "parent position" means `position(confirmingBeacon) - 1` for
  every path, including the legacy 2-arg `applySlashingConfirmed` callers.
- STK-N16: whether a re-stake is a fully new generation or an explicit
  reactivation (this is the same question the branch design's §5 asks).
- STK-N20: whether the gate applies to genesis seeds and top-up bonds.
