# Consensus reset third follow-up Y1-Y5 verification (working tree, `2027-01-01`)

Baseline commit: `0491ba17f` (`docs(consensus): record W-1 to W-7 evidence and
correct stale review records`) on branch `consensus-reset`.
Implementation commit (code, tests, helper): `237a8f808`
(`fix(consensus): close X-1 to X-6 and Y-1 to Y-5 on the imported-floor duty
gate`). Evidence commit: the commit that adds this record.
Review record: `plan/consensus-review-2027-01-01-followup3.md`.
Previous record: `plan/verification/2027-01-01-consensus-reset-review-followup2/README.md`.

Scope: Y-1 to Y-5 on top of the uncommitted X-1 to X-6 work. No production
deployment, image push, chain reset/re-cut, consensus-rule change or
block-acceptance change was made. All changes are fail-closed diagnostics,
duty timing, tests and records. **M-7 remains defer** and no production code
was changed for X-5 or Y-1 step 4.

## Findings fixed

### Y-1. X-5 result and evidence corrected

- Added the real-order PostgreSQL regression
  `SnapshotSyncDbTest#y1BelowWindowDepositPresentBeforeTheEarlierFloorSurvives`:
  the below-window deposit at position 10/11 exists before the node builds its
  earlier local floor at 4704. Result (3-test run, 262 s, 0 failures/errors):
  export and import preserve `stakeconf` and `stakeact`; the full-history active
  set contains the validator; the imported active set visibly defers with
  `stake confirmation ancestry is not derivable`. It does not accept a short
  set.
- Converted the original earlier-floor test into
  `SnapshotSyncDbTest#realPostgresInconsistentSourceEarlierFloorBuiltBeforeDepositDropsRows`.
  It now passes as a characterisation of an inconsistent source (floor built
  before its own deposit rows): export drops both rows, import reports
  `IMPORTED`, full-history active set size 1 versus imported size 0.
- Corrected the X-5 record in
  `plan/verification/2027-01-01-consensus-reset-review-followup2/README.md`:
  the old failing result is not evidence that a consistent source loses
  validators; the real order stalls. The old "stop condition reached" wording
  and the failing-test status are removed.
- There is no intentionally failing test left in the tree.

**Y-1 step 4, read-only writer audit.** Callers of
`StakeService.recordStakeConfirmation` in production code are:

1. `PosTransitionService.applyConfirmed` -> `ServiceVerifyReward` confirming
   path and reorg reconnect. The normal confirm/reorg path is behind the
   monotone finality/floor guard (`CasperService` floor terminator), and reorg
   unwind only deletes `stakeconf`/`stakeact`; it does not write them.
2. `CasperService.applyLeakBondSwap` (a replacement bond minted by an
   inactivity leak) calls `recordStakeConfirmation(mintBlock, mintBlock,
   position, store)` with no floor check. It is reachable from the pending
   inactivity-leak drain/recovery (`PosTransitionService` ->
   `CasperService.applyInactivityLeak` / `CasperService.retryPendingInactivityLeaks`,
   with a legacy `BlockStoreService` caller). `pending_<epoch>` rows are
   deliberately never pruned and are excluded from snapshots
   (`SnapshotStateCollector`).

The store `savePosState` itself has no floor check. Snapshot import replaces the
whole `stakeconf` service from the verified floor, so those rows belong to the
new floor. Follow-up 4 closed the remaining `stakeconf` question: a late
inactivity leak does not drop rows silently. It also marks the original bond as
burned, which no longer matches the floor image, so export refuses with
`stake_bonds:owner-below-floor-value-mismatch`; queued deposits do not write
`stakeconf` late. Test `SnapshotSyncDbTest#z6LateLeakBelowTheFloorIsRefusedNotDroppedOnExport`
covers the simulated late-leak rows. No remaining writer that causes the silent
zero-validator import was found. Pending leak rows now hold local floor advance
(Z-1 part 1), so a later leak cannot leave a floor built before it; recovery is
to let the existing pending-leak retry/drain apply or clear the row before the
floor advances. M-7 evidence supports the small scope (document the visible
follower stall and defer); it remains the operator's decision and stays
**defer**, with no block-acceptance change.

### Y-2. Builder read failures are spaced and bounded, pre-store

- Added `RetryBudget.java` as the shared per-role/per-slot retry budget
  (attempt/delayed/exhausted admission, quarter-slot spacing, attempt bound,
  `System.nanoTime()` by default with test collision-free clock hook).
- `ImportedFloorValidatorGate.probeBudgets` and
  `ValidatorDutyService.enforcedReadRetries` both use `RetryBudget`.
- `ImportedFloorValidatorGate.preStoreAdmission` lets
  `ValidatorDutyService.currentBlockBuilderGate()` answer `DELAYED` or
  `EXHAUSTED` before opening a store or hashing membership images inside the
  retry gap/after the limit.
- `ImportedFloorValidatorGateTest#y2BuilderEnforcedDeferralsAreBounded` now
  checks the exact build failure sequence with a fake clock: 30 immediate
  ticks inside the 3 s gap run one probe and stay retryable; two spaced
  failures then the third is terminal; no further probe for the slot
  (`MAX_PROBES_PER_SLOT = 3`).
- Existing X/W spacing and bounded tests still pass.

### Y-3. Immutable builder answer record

- `BlockBatchService` replaced the three separate volatile cache fields with
  one immutable `BuilderGateCache(slot, answer, retryable)` behind a single
  volatile reference, so a slot change cannot publish the new slot with the
  old answer.
- `BlockBatchServiceBuilderGateTest#slotChangeDoesNotReturnThePreviousSlotsBuilderAnswer`
  and the existing retryable-ask-again test pass (2 tests, 0 failures/errors).
- The `isCurrentBlockBuilder` Javadoc in `ValidatorDutyService` is attached to
  the method; the Y-3 record Javadoc in `BlockBatchService` is attached to the
  record.

### Y-4. Schedule recovery restores the earlier attestation refusal

- `ImportedFloorValidatorGate` keeps the enforced-read refusal state separate
  from the role's normal gate decision (`enforcedRoleStates`). Clearing a
  recovered schedule read cannot erase an earlier ATTEST gate refusal.
- `ImportedFloorValidatorGateTest#y4ScheduleHiccupDoesNotEraseAnEarlierAttestGateRefusal`
  passes; X-4 tests still pass.

### Y-5. PostgreSQL timing and per-role proof reuse

- `ImportedFloorValidatorGate` remembers the last proven tip per role, so the
  second role reuses its own read proof on a strict extension too. Test
  `y5SecondRoleReusesItsReadProofOnAnExtension` passes.
- Mock timing is explicitly labelled a mock-only relative check in
  `helper/gate-timing.sh` and `ImportedFloorValidatorGateTest` now prints
  `GATE_TIMING_MOCK`; it is **not** the PostgreSQL production-cost timing.
- Added `SnapshotSyncDbTest#y5PostgresGateTimingProposeAndBuild` on real
  PostgreSQL: chainlength 4720/4721, local floor 3712, slot 4728, near-worst
  stride distance 1008 (the folds above the floor are removed), with both fold
  re-probes and the production-style read proof (election validator query and
  ancestry seed derivation) executed, not skipped. It measures PROPOSE and
  BUILD separately, including cached and extension cases. Result (1 test
  passed, 51.62 s):

```text
GATE_TIMING_PG tip=4720 extensionTip=4721 floor=3712 slot=4728
firstProposeMs=9344.837767 cachedProposeMs=27.334509 extensionProposeMs=15.363347
firstBuildMs=2509.929659 cachedBuildMs=13.059861 extensionBuildMs=15.974167
proposeReadProofs=1 buildReadProofs=1
```

  The first PROPOSE runs the two near-worst live fold walks and the baseline
  verification; the first BUILD on the same tip runs the read proof; both
  cached evaluations are low; both roles reuse their own proof on the extension
  (about 15-16 ms, read proof once per role across the extension). Follow-up 4
  corrected the comparison: the first-probe cost here is 6.5-9.3 s and the first
  BUILD read is 1.9-2.5 s, about 7-8 times slower than the W-4 0.64-0.79 s
  figure, not the same order of magnitude. The floor check alone was measured
  at about 1.6-1.9 s on this fixture, dominated by rebuilding the floor hash
  tree; Z-3 is High for floor nodes and its background-verification and
  batching fixes await operator approval. The Y-5 per-role proof reuse itself
  is stable: cached and extension evaluations stay in the 13-27 ms and
  14-16 ms ranges, with one read proof per role.

  The same test inside the full `mvn -B verify` run produced:
  `firstProposeMs=6585.628112 cachedProposeMs=18.913503
  extensionProposeMs=14.318 firstBuildMs=1899.299291 cachedBuildMs=13.266949
  extensionBuildMs=14.483338 proposeReadProofs=1 buildReadProofs=1`.
  The absolute first-probe number varies with host/DB cache; the cached and
  extension results and the one-read-proof-per-role bound are stable.

## Commands and results (working tree based on `0491ba17f`)

| Command | Exit | Result |
|---|---:|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ImportedFloorValidatorGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 72 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl layer0-server -am -Dtest=BlockBatchServiceBuilderGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 2 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='SnapshotSyncDbTest#realPostgresBelowWindowDepositSurvivesFirstSnapshotImport+y1BelowWindowDepositPresentBeforeTheEarlierFloorSurvives+realPostgresInconsistentSourceEarlierFloorBuiltBeforeDepositDropsRows' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 3 PostgreSQL tests, 0 failures, 0 errors, 0 skipped (262 s) |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='SnapshotSyncDbTest#y5PostgresGateTimingProposeAndBuild' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 1 PostgreSQL timing test, 0 failures/errors (51.62 s; output above) |
| `mvn -q -DskipTests package` | 0 | package succeeded |
| `helper/check-layer-deps.sh` | 0 | layer-dependency guard: OK |
| `git diff --check` | 0 | OK |
| `mvn -B verify` (with PostgreSQL) | 0 | `BUILD SUCCESS`: all 8 modules SUCCESS, reactor total 51:14 (command elapsed 51:20); 0 failures, 0 errors; servercore 2009 tests + 16 ITs, SnapshotSyncDbTest 8 tests / 327.4 s, gate 72 tests, builder gate 2 tests |
