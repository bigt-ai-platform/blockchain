# Consensus reset second follow-up X1-X6 verification (working tree, `2027-01-01`)

Baseline commit: `0491ba17f` (`docs(consensus): record W-1 to W-7 evidence and
correct stale review records`) on branch `consensus-reset`.
Implementation commit (code, tests, helper): `237a8f808`
(`fix(consensus): close X-1 to X-6 and Y-1 to Y-5 on the imported-floor duty
gate`). Evidence commit: the commit that adds this record.
Review record: `plan/consensus-review-2027-01-01-followup2.md`.

Scope: X-1 to X-4 fixes, X-6 code/evidence gaps and the two X-5 PostgreSQL
tests. No production deployment, image push, chain reset/re-cut, consensus-rule
change or block-acceptance change was made. M-7 remains **defer** and no
production code was changed for X-5.

## Findings addressed

### X-1. No-floor validators keep their prior retry behaviour

- `ValidatorDutyService.performDuty` counts and consumes the slot for an
  enforced-read failure only when the call's gate decision allowed duty with a
  verified floor and the failure is a `TransientCheckException`. Without a
  floor (including default/L0 configuration) or with another cause the slot is
  left open and the gate state is unchanged, as before `d03ab42e7`.
- Tests: `x1NoFloorNodeKeepsRetryingItsAssignedSlot`,
  `w1ControlNoFloorRetriesAttestationInTheSameSlot`.

### X-2. Extension proof reuse is per role

- On a strict tip extension the gate reuses the shared fold proof but reuses a
  role's read proof only when that role's own read memo proved the previous tip;
  otherwise it runs that role's `probeReads`. Reorg/epoch/floor/era changes
  still run the full probe.
- Tests: `x2ExtensionDoesNotProveAnotherRolesReads`,
  `x2ExtensionDoesNotTurnAFailedReadIntoAnAllow`,
  `w4ExtensionReusesTheProvenTipAndAReorgReProbes`.

### X-3. Retry attempts are spaced and bounded; BUILD retries are not cached

- Gate and duty enforced-read retry budgets are per role and per slot; failures
  are at least a quarter slot apart (`retryGapMillis` / `retryGapMillis()`), and
  the three-failure bound is unchanged. Successful probes do not burn the
  failure budget.
- `ValidatorDutyService.currentBlockBuilderGate()` returns
  `BuilderGateDecision(builder, retryable)`, and `BlockBatchService` re-asks the
  gate on the next tick while a BUILD refusal is retryable, caching only a
  definite answer.
- Tests: `x3GateRetryAttemptsAreSpacedAndBounded`,
  `x3EnforcedReadRetryAttemptsAreSpacedAndBounded`,
  `x3BuilderGateReportsRetryableRefusal`, `failedProbeRunsAtMostThreePerSlot`,
  `w1ProbeRetriesStopAtTheSlotLimit`,
  `w1PersistentEnforcedReadDeferralConsumesTheSlotAfterTheLimit`,
  `BlockBatchServiceBuilderGateTest.retryableBuilderRefusalIsAskedAgainInTheSameSlot`.
  Existing W-1 tests were updated to advance the test clock between spaced
  attempts.

### X-4. A recovered schedule read clears only its own refusal

- `ImportedFloorValidatorGate.clearEnforcedReadDeferral(role, call)` clears a
  role's published refusal only when its log key is
  `live-history-deferral|<call>` for that call. `ValidatorDutyService.attest`
  calls it after the schedule read succeeds, so an ATTEST gate refusal remains
  visible.
- Tests: `x3RecoveredScheduleReadClearsTheAttestRefusal`,
  `x4AttestGateRefusalSurvivesScheduleRecovery`.

### X-5. Below-window deposits: scope narrowed (corrected by Y-1)

Two real-PostgreSQL tests were added to `SnapshotSyncDbTest` with a 4720-beacon
chain, checkpoint 4712, earlier floor 4704, below-window deposit/confirming
positions 10/11 (confirmed window starts at 24):

- `realPostgresBelowWindowDepositSurvivesFirstSnapshotImport`: **passed**
  (1 test, 0 failures/errors). Export and import both preserved the
  `stakeconf` and `stakeact` rows; the full-history active set has size 1 with
  the validator, and the imported active set visibly deferred with
  `stake confirmation ancestry is not derivable`.
- The original earlier-floor test (`realPostgresBelowWindowDepositSurvivesSnapshotOnEarlierFloor`)
  **fails on the exported-row invariant** in the inconsistent-source order it
  used:
  `snapshot on top of an earlier floor: exported stakeconf=false stakeact=false;`
  `syncOutcome=IMPORTED imported stakeconf=false stakeact=false;`
  `fullActive size=1 hasValidator=true; importedActive=size=0 matchesFullHistory=false`.
  The earlier floor membership image excludes the below-window rows (built
  before the deposit rows existed), `SnapshotStateCollector` returns `EXCLUDE`,
  and an `IMPORTED` snapshot leaves the imported node with zero active
  validators versus one on the full-history node.

**Y-1 correction (2027-01-01 follow-up review).** The original test built the
floor at 4704 **before** writing the deposit rows confirmed at position 11. A
node processing the chain in order has those rows when it builds the floor, so
that order describes an inconsistent source, not real chain order. The real
order test added by Y-1,
`y1BelowWindowDepositPresentBeforeTheEarlierFloorSurvives`, **passes**:
export and import preserve `stakeconf` and `stakeact`, the full active set
contains the validator, and the imported active set visibly defers with
`stake confirmation ancestry is not derivable`. The importer stalls instead of
accepting a short set.

The original test was renamed to
`realPostgresInconsistentSourceEarlierFloorBuiltBeforeDepositDropsRows` and now
passes as a characterisation that asserts the observed inconsistent-source
result (export drops both rows, import `IMPORTED`, imported active set size 0
versus full-history size 1). It is no longer a failing test and is not evidence
that an import of a consistent source loses validators. No production code or
block-acceptance change was made for X-5; **M-7 remains defer** and the narrow
rejection scope is still unproven. The Y-1 step-4 writer audit is recorded in
`plan/verification/2027-01-01-consensus-reset-review-followup3/README.md`.

### X-6. State and evidence gaps

- Both `provenFold.set(null)` calls in `verifyFloorBaseline` are inside the
  `memoize` guard, so `peek` has no side effect on the proven tip; test
  `x4PeekDoesNotDropTheProvenTip`.
- The gate probe budget stores its slot, attempts and last-failure time per
  role; test `x6ProbeBudgetIsPerRoleSlot`.
- W-series verification and commit hashes are recorded in
  `plan/verification/2027-01-01-consensus-reset-review-followup/README.md`.
- The W-4 timing is repeatable from the tree:
  `bash helper/gate-timing.sh` runs
  `ImportedFloorValidatorGateTest#x6W4GateTimingIsRepeatableFromTheTestTree`.
  Current run:
  `GATE_TIMING chainlength=10000 firstMs=48.056306 cachedMs=6.24622 extensionMs=1.186786 fullReprobeMs=4.253326`.

## Commands and results (working tree based on `0491ba17f`)

| Command | Exit | Result |
|---|---:|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest=ImportedFloorValidatorGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 69 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl layer0-server -am -Dtest=BlockBatchServiceBuilderGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 1 test, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=SnapshotSyncDbTest#realPostgresBelowWindowDepositSurvivesFirstSnapshotImport -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 1 PostgreSQL test passed |
| `mvn -B -pl bigt-ai-servercore -am -Dtest=SnapshotSyncDbTest#realPostgresBelowWindowDepositSurvivesSnapshotOnEarlierFloor -Dsurefire.failIfNoSpecifiedTests=false test` | 1 | 1 failure before Y-1: exported below-window `stakeconf` row missing; import outcome `IMPORTED`, imported active set size 0 vs full-history size 1 (inconsistent-source characterization above; renamed and passing under Y-1) |
| `bash helper/gate-timing.sh` | 0 | timing printed (above) |
| `mvn -q -DskipTests package` | 0 | all modules compile/package; tests skipped |
| `helper/check-layer-deps.sh` | 0 | OK |
| `git diff --check` | 0 | OK |
