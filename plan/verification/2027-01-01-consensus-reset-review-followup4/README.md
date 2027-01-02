# Consensus reset fourth follow-up Z1-Z6 verification (working tree, `2027-01-01`)

Baseline commit: `5779d5874` (`docs(consensus): record X-1 to X-6 and Y-1 to Y-5
evidence and correct X-5`) on branch `consensus-reset`.
Status: **working tree only, not committed** per the operator's instruction.
Review records: `plan/consensus-review-2027-01-01-followup4.md` and
`plan/consensus-review-2027-01-01-followup5.md`. The Z-tree result below was
verified before the AA-1 to AA-4 corrections; those corrections and their
verification are in `plan/verification/2027-01-01-consensus-reset-review-followup5/`.

Scope: Z-2, Z-4, Z-5, Z-1 part 1 and the Z-6 record/test corrections. Z-1 part 2
(snapshot computation defers/waits on queued deposits), Z-3 item 1 (background
floor verification and duty availability) and M-7 remain open for the
operator's decision; they were not implemented. No production deployment,
image push, chain reset/re-cut, consensus-rule or block-acceptance change was
made. `snapshot.localFloorAdvanceEnabled` and the snapshot authority key remain
off by default; with both off none of these findings affect a node.

## Implemented

### Z-2. One builder evaluation at a time, before opening a store

- `ValidatorDutyService.currentBlockBuilderGate()` now uses one in-progress
  guard around the whole evaluation. A tick that overlaps a running probe
  returns `BuilderGateDecision(false, true)` before opening a store or waiting
  on `probeLock`.
- Test `ImportedFloorValidatorGateTest#z2OverlappingBuilderTicksDoNotEachHoldAStoreDuringOneProbe`
  (20 overlapping ticks during one blocked probe) passes.

### Z-4. Duty retry gap returns quietly per role

- `performDuty` checks the PROPOSE enforced-read retry budget at the start;
  while delayed/exhausted it returns quietly without opening a store, repeating
  the probe, clearing caches or counting another failure. The ATTEST phase
  checks its own ATTEST budget before its schedule/Casper reads, so a failed
  attestation read does not block proposing, and `mayPropose`/`recordProposed`
  continues to prevent a second proposal.
- Nodes without a floor never record enforced-read attempts, so their retry
  behaviour is unchanged.
- Test `ImportedFloorValidatorGateTest#z4DutyTicksInsideTheRetryGapDoNotRepeatTheFullProbe`
  passes (first failure throws; the next four ticks return quietly; one probe).
  Existing duty retry tests were updated for the quiet in-gap return:
  `w1PersistentEnforcedReadDeferralConsumesTheSlotAfterTheLimit`,
  `x3EnforcedReadRetryAttemptsAreSpacedAndBounded` and
  `x3RecoveredScheduleReadClearsTheAttestRefusal`.

### Z-5. Builder proof reuse after another role advanced the fold

- `ImportedFloorValidatorGate` now also tries `roleProvenFold(role)` after
  extending the shared fold (the branch Z-5 identified). Test
  `ImportedFloorValidatorGateTest#z5BuildReusesItsProofWhenAnotherRoleAdvancedTheFoldTwice`
  passes; existing extension/X-2 tests still pass.

### Z-1 part 1. No local floor build/advance while queued work is at/below checkpoint

- `LocalFloorService` checks queued `postx/p_...` transitions (new and legacy
  payloads) and `leak/pending_...` rows before a local floor computation or
  advance. If either names a block at or below the checkpoint, it defers with
  `TransientCheckException` before writing any floor/marker/journal state. Rows
  above the checkpoint and malformed rows do not hold the floor.
- This changes only when a local floor is built/advanced; it does not change
  snapshot export rules, import acceptance, genesis/block validation, schema or
  fold format.
- Tests in `LocalFloorServiceTest`:
  - `localFloorAdvanceDefersWhileQueuedDepositOrLeakIsAtOrBelowCheckpoint`:
    a queued deposit at the checkpoint and a pending leak below it each hold
    the floor; the floor is built once both rows drain.
  - `localFloorAdvanceDoesNotHoldForQueuedWorkAboveTheCheckpoint`.
- Real-queue PostgreSQL test `ChurnReplayEquivalenceDbTest#z1RealQueueHoldsDepositsPastTheFinalityLag`
  (80 joins) passes: it prints the queue counts
  `+0:76 +8:44 +16:12 +19:0`, confirms 80 `stakeconf` rows, and proves
  `LocalFloorService.computeAndAdvanceWithResult` defers with
  `queued PoS transition` while the queue names the checkpoint block.

### Z-6. Records and tests

- Added PostgreSQL test
  `SnapshotSyncDbTest#z6LateLeakBelowTheFloorIsRefusedNotDroppedOnExport`:
  simulated late-leak rows make export defer with
  `deferred:stake_bonds:owner-below-floor-value-mismatch=1`; it passes.
  This closes the Y-1 step-4 `stakeconf` question in the Y verification record:
  a late leak refuses export rather than dropping rows silently, queued
  deposits do not write `stakeconf` late, and no remaining writer causing the
  silent zero-validator import was found. M-7 stays defer for the operator.
- Strengthened `BlockBatchServiceBuilderGateTest#slotChangeDoesNotReturnThePreviousSlotsBuilderAnswer`
  with a deterministic overlapping-tick race: the first slot-101 tick blocks
  inside the gate after moving to slot 101, and the second tick must ask the
  gate instead of reading slot 100's allow. The old half-updated cache would
  fail this test; the 2 builder tests pass.
- Corrected the X and Y plan status lines (implemented in `237a8f808` and
  `5779d5874`) and corrected the Y verification record's timing comparison
  (Y-5 first probe 6.5-9.3 s / first BUILD 1.9-2.5 s vs W-4 0.64-0.79 s, not the
  same order of magnitude) and Y-1 step-4 M-7 note.
- Z-6 also noted recovery for pending leak rows: local floor advance is held
  while `leak/pending_...` exists at/below the checkpoint; let the existing
  pending-leak retry/drain apply or clear the row before advancing.

### AA-4 record corrections (follow-up 5)

- **Missing required test recorded.** AA-3 added
  `SnapshotSyncDbTest#aa3HeldFloorIsBuiltAfterTheDrainAndKeepsTheCommitment`
  (seeded `postx/p_...` at/below the checkpoint holds the floor, the row is
  drained with a real stake confirmation, and the later floor leaves the
  checkpoint snapshot commitment byte-identical). The earlier Z record did not
  mention that the required hold + drain + floor-build + commitment test was
  not in the tree. `aa3` covers that path with **seeded** queue rows; a
  combined **real queue** + hold + floor-build + commitment test is still
  missing. The real-queue PostgreSQL test `z1RealQueueHoldsDepositsPastTheFinalityLag`
  only proves the hold refusal, not the post-drain commitment.
- **Z-3 item 1 test still missing.** The test "duty stays available while a
  large floor is verified" remains absent while Z-3 item 1 waits for the
  operator's decision.
- **Failed enforced reads now log full stack traces.** Z-4's quiet tick sits
  outside the failed read, so `SlotTickService` consecutive-failure state is
  reset by a quiet tick; an actual failed read still logs a `WARN` with stack
  trace, up to three attempts per role per slot. AA-4 accepted this increased
  log volume rather than suppressing traces; no duty test asserts the log
  volume.

## Deferred (awaiting operator approval)

- **Z-1 part 2**: snapshot computation must defer/wait when queued deposits or
  a missing bond exist. No failing Z-1 commitment test was added to the tree.
- **Z-3 item 1**: verify a new floor in the background and keep using the prior
  verified floor; changes when a floor node may sign. Its missing
  duty-availability test is noted above.
- **Z-3 items 2-4**: image digest change check, batched per-beacon reads and
  production-shaped measurement.
- **M-7**: remains **defer**.

## Commands and results (working tree based on `5779d5874`)

| Command | Exit | Result |
|---|---:|---|
| `mvn -B -pl bigt-ai-servercore -am -Dtest='ImportedFloorValidatorGateTest,LocalFloorServiceTest' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 93 tests: gate 75, LocalFloorService 18; 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl layer0-server -am -Dtest=BlockBatchServiceBuilderGateTest -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 2 tests, 0 failures, 0 errors, 0 skipped |
| `mvn -B -pl bigt-ai-servercore -am -Dtest='SnapshotSyncDbTest#z6LateLeakBelowTheFloorIsRefusedNotDroppedOnExport,ChurnReplayEquivalenceDbTest#z1RealQueueHoldsDepositsPastTheFinalityLag' -Dsurefire.failIfNoSpecifiedTests=false test` | 0 | 2 PostgreSQL tests, 0 failures/errors; `Z-6 threw snapshot state collection deferred: deferred:stake_bonds:owner-below-floor-value-mismatch=1`; queue output `Q joins=80 waiting at beacon +0:76 ... +16:12 ... +19:0 ... stakeconfRowsAtConfirm=80` |
| `mvn -q -DskipTests package` | 0 | package succeeded |
| `helper/check-layer-deps.sh` | 0 | layer-dependency guard: OK |
| `git diff --check` | 0 | OK |
| `mvn -B verify` (with PostgreSQL) | 0 | clean full rerun `BUILD SUCCESS`: all 8 modules SUCCESS, reactor total 45:16; 0 failures, 0 errors; SnapshotSyncDbTest 9/366.9 s, ChurnReplayEquivalenceDbTest 2/120.1 s, gate 75, LocalFloorService 18, builder gate 2 (Z-6 and Z-1 outputs above) |

An earlier full run hit one unrelated flake in
`l1-social-server` `UserdataL1Test.testSaveUserDataWithECKey`
(`contactInfo1` null); the isolated test and the `l1-social-server` module
reruns passed, and the clean full rerun above passed all 8 modules. No
`l1-social-server` or social code was touched by this change.
