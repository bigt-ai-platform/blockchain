# Consensus reset snapshot history: third follow-up review and fix plan Y-1 to Y-5, 2027-01-01

**Status: implemented in `237a8f808` (code/tests/helper) and `5779d5874`
(records/plans). Follow-up 4 records the Z-series.**

Scope: the **uncommitted** X-1 to X-6 work on top of `0491ba17f`, its evidence in
`plan/verification/2027-01-01-consensus-reset-review-followup2/README.md`, and the
open M-7 decision. Previous plan: `plan/consensus-review-2027-01-01-followup2.md`.
This is not a re-review of the whole snapshot/import code.

## Verdict

X-1, X-2, X-3 (gate retries) and X-4 are fixed as described, and validators with
no floor are back to their earlier retry behaviour. I found no path that lets an
unproven imported floor sign. Block acceptance is unchanged.

Do not commit the tree yet, for two reasons:

- It contains a test that fails, so `mvn verify` cannot pass (Y-1).
- The record draws the wrong conclusion from that test (Y-1). The reported loss
  of all validators comes from the order in which the test creates its data.

## Findings

"Reproduced" means a test asserting the correct behaviour fails on the current
working tree (Appendix A).

| # | Severity | Finding | Evidence |
|---|---|---|---|
| Y-1 | High (record) | The X-5 "zero validators" result is a test artifact, and the failing test blocks verification | Real-order PostgreSQL test run beside it |
| Y-2 | Medium | A failing block-builder read re-runs the full probe every 100 ms, with no limit | Reproduced: 30 probes in 30 ticks |
| Y-3 | Medium | The builder answer is published in the wrong order, so a tick can use the last slot's answer | Code reading |
| Y-4 | Low-Medium | A schedule hiccup still erases an earlier attestation refusal from the status | Reproduced |
| Y-5 | Low-Medium | The timing script does not measure production cost, and the second role still re-probes on every tip | Reproduced (re-probe), code reading |

### Y-1. The X-5 result does not show that imports lose validators

`realPostgresBelowWindowDepositSurvivesSnapshotOnEarlierFloor` builds the earlier
floor at 4704 **before** it writes the deposit rows. The deposit is confirmed at
position 11. A node that processed the chain in order would have those rows when
it built the floor, so the floor image would contain them.

The same test with the deposit written first:

| Order | `stakeconf` exported | Import | Imported active set |
|---|---|---|---|
| Floor, then deposit (current test) | No | `IMPORTED` | 0 of 1, silently short |
| Deposit, then floor (real order) | Yes | `IMPORTED` | Defers: "stake confirmation ancestry is not derivable" |

The real order behaves like the first-snapshot case: the follower **stalls**
visibly and does not accept a short set. So no realistic import tested so far
produces the truncating state.

What the current test does show is narrower. If a source node has a stake row for
a pre-floor position that its own floor image lacks, the exporter drops the row
silently and the import still succeeds. That needs a source whose rows changed
after its floor was built. I did not find or rule out a way for that to happen.

**Fix.**
1. Add the real-order test (Appendix A) as the regression for X-5.
2. Turn the current test into a characterisation of an inconsistent source: rename
   it and assert the observed result, so the suite passes and a change is noticed.
3. Correct the "stop condition reached" text in the X evidence.
4. Check whether any writer can add or repair a `stakeconf` row below an existing
   floor. Start with callers of `StakeService.recordStakeConfirmation` and the
   reorg paths in `PosTransitionService`.

**Decision for the operator (M-7).** Deferring stays the safe choice. If step 4
finds no such writer, the evidence supports a small scope: document the stall, and
have the exporter refuse an inconsistent source. Changing export or import
acceptance still needs explicit approval. Changing block acceptance also needs a
new genesis.

### Y-2. Builder read failures are retried without a limit

X-3 made `BlockBatchService` ask again on the next tick when a refusal is
retryable. Gate probe failures are limited and spaced. But when the gate allows
and the builder's own read then defers, `currentBlockBuilderGate` uses the
`recordEnforcedReadDeferral` overload that always reports `retryable = true`. It
has no count and no spacing, and it clears every probe cache.

So each 100 ms tick runs the folds and reads again, up to 120 times in a 12 s
slot. The W-series measured a full probe at about 640 ms on PostgreSQL. The probe
holds `probeLock`, so it can also delay the duty thread. `performDuty` has the
same cache clearing but is limited by the slot tick's own backoff.

This needs a floor, pending transactions, and a read that fails after its probe
passed. Before X-3 it cost one probe per slot.

Even inside the retry gap, each tick opens a store and hashes the membership
images again (about 8 ms in the W-series measurement).

**Fix.** Apply the same per-slot limit and quarter-slot spacing to BUILD read
failures. Inside the gap, answer "no, retryable" before opening a store. Share one
retry helper between the gate and the duty service, which now each have a copy.

### Y-3. Stale builder answer across a slot change

`microBatch` is `@Async` on a 100 ms schedule, so ticks can overlap.
`builderGateWithWarmup` now writes `gatedSlot` **before** `gatedAnswer`. Between
the two writes, another tick sees the new slot with the previous slot's answer. If
that was "yes", a node that is no longer the proposer builds a batch, which is the
competing-builder case this gate exists to prevent. The old code wrote the answer
first.

The window is very short, but it affects every L0 validator, including those with
no floor. I did not reproduce it.

**Fix.** Hold slot, answer and retryable flag in one immutable record behind a
single volatile field.

### Y-4. Recovery can still hide an attestation refusal

X-4 clears only a refusal published by the schedule read. But that refusal has
already **replaced** the role's previous state. Sequence: the ATTEST gate refuses
because Casper reads fail; a later slot has one schedule failure; the schedule
recovers. The state becomes empty and the status returns to "allowed", although
the Casper reads never recovered.

**Fix.** Keep the schedule-read refusal separately from the role's gate decision,
or restore the decision it replaced. `lastDecision()` then considers both.

### Y-5. Cost evidence

- `helper/gate-timing.sh` runs an in-memory mock with a one-line fold. It reports
  4 ms for a full re-probe where PostgreSQL took 640-652 ms. It repeats, but it
  does not measure the cost that W-4 was about.
- X-2 asked for a new PostgreSQL timing because the 3 ms extension figure was
  taken while reads were skipped. None is recorded.
- On each new tip, the first role to run moves the shared proven tip. The second
  role then no longer matches it and re-runs its reads, so proof reuse helps only
  one of PROPOSE and BUILD. This is safe, only slower.

**Fix.** Make the timing a PostgreSQL test and record PROPOSE and BUILD
separately. If the second role's reads are a material cost, remember the last
proven tip per role. Label the current script as a mock check, or remove it.

## Smaller notes

- The Javadoc for `isCurrentBlockBuilder` now sits above the new record, so the
  "MUST be gated" warning is detached from the method.
- Retry spacing uses the wall clock. A backwards clock step can suppress retries
  for the slot; `System.nanoTime()` avoids that.

## Work order

1. **Y-1 steps 1 to 3**, so the suite can pass and the record is right.
2. **Y-3**, small and affects every L0 validator.
3. **Y-2 and Y-4**.
4. **Y-5** timing, then optimise only if the number justifies it.
5. **Full verification**, commit, then record hashes.
6. **Y-1 step 4**, independent. Then stop for the operator's M-7 decision.

Steps 1 to 4 may change duty timing on floor nodes, diagnostics, tests and logs
only. They must not change block acceptance, export rules, genesis rules, fold
format or schema.

## Acceptance

- All Appendix A tests pass, except `y5SecondRoleReusesItsReadProofOnAnExtension`,
  which applies only if Y-5 is optimised. The 69 existing gate tests still pass.
- New tests: BUILD read failures are spaced and limited; a slot change never
  returns the previous slot's builder answer.
- No test in the tree fails by design.
- Full verification with PostgreSQL:

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
git diff --check
```

## Out of scope

- No production deployment, image push, chain reset or re-cut.
- C1 / Option A stays open. Do not run a snapshot-imported node as a validator.

## Evidence for this review

- Scratch copy of the working tree, `ImportedFloorValidatorGateTest` plus
  Appendix A: 72 tests, 3 failures, all from Appendix A. The 69 existing tests
  passed.
- Scratch copy, real PostgreSQL, separate test databases: the current
  earlier-floor test failed as recorded; the real-order test passed.
- `helper/check-layer-deps.sh` and `git diff --check`: OK.
- Not run for this review: `mvn verify`, the other PostgreSQL tests,
  `layer0-server` tests, any PostgreSQL timing. The suggested fixes have not been
  tried.

## Appendix A. Reproduction tests

Add to `ImportedFloorValidatorGateTest` (Y-2, Y-4 and Y-5):

```java
    // ---- Y-series reproductions ----

    @Test
    void y2BuilderEnforcedDeferralsAreBounded() throws Exception {
        LiveFixture live = provenLocalLiveFixture(261, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        int[] probes = new int[1];
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return null;
        });
        duty.validatorGate().setClockMillis(() -> 0L);
        when(slotServiceOf(duty).selectProposer(anyLong(), any()))
                .thenThrow(new TransientCheckException("builder read deferred"));
        int retryable = 0;
        for (int i = 0; i < 30; i++) {
            if (duty.currentBlockBuilderGate().retryable()) {
                retryable++;
            }
        }
        assertTrue(probes[0] <= ImportedFloorValidatorGate.MAX_PROBES_PER_SLOT,
                "30 builder ticks (3 s) ran " + probes[0] + " full probes, retryable=" + retryable);
    }

    @Test
    void y4ScheduleHiccupDoesNotEraseAnEarlierAttestGateRefusal() throws Exception {
        LiveFixture live = provenLocalLiveFixture(262, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = xDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        ImportedFloorValidatorGate gate = duty.validatorGate();
        gate.setReadProbe((st, sl, spe, era, role) ->
                role == ImportedFloorValidatorGate.DutyRole.ATTEST ? "casper deferred" : null);
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot - 1,
                ImportedFloorValidatorGate.DutyRole.ATTEST).refused(), "control");
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            AttestationScheduleService.View notAssigned = xView(duty, slot, slot + 3);
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("one schedule failure"))
                    .thenReturn(notAssigned);
            assertThrows(TransientCheckException.class, duty::performDuty);
            duty.performDuty();
        }
        assertTrue(gate.lastDecision().refused(),
                "attestation reads never recovered, but status is " + gate.lastDecision());
    }

    @Test
    void y5SecondRoleReusesItsReadProofOnAnExtension() throws Exception {
        LiveFixture live = provenLocalLiveFixture(263, EPOCH);
        long slot = EPOCH * SLOTS;
        Block child = xExtend(live, hash(663));
        Block[] tip = { live.tipBlock() };
        int[] build = new int[1];
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> {
                    if (role == ImportedFloorValidatorGate.DutyRole.BUILD) {
                        build[0]++;
                    }
                    return null;
                });
        for (Block t : new Block[] { live.tipBlock(), child }) {
            tip[0] = t;
            for (var role : new ImportedFloorValidatorGate.DutyRole[] {
                    ImportedFloorValidatorGate.DutyRole.PROPOSE,
                    ImportedFloorValidatorGate.DutyRole.BUILD }) {
                assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot, role).allowed());
            }
        }
        assertEquals(1, build[0], "BUILD was proven at the previous tip");
    }
```

Add to `SnapshotSyncDbTest` (Y-1, real order; passes today):

```java
    @Test
    void y1BelowWindowDepositPresentBeforeTheEarlierFloorSurvives() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        // Real order: the deposit is confirmed at 11, so its rows exist when
        // the node builds its floor at 4704.
        seedBelowWindowDeposit();
        checkpoint = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        SnapshotComputation.Result earlierFloor = computeSourceSnapshotAt(checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertTrue(earlierFloor.collected().deferred().isEmpty(),
                "earlier-floor computation deferred: " + earlierFloor.collected().deferred());
        new SnapfloorCoreJournal(sourceStore)
                .writeCompletion(earlierFloor.floorBundle().completion());
        assertNotNull(AncestryCheckpointIndex.loadCurrentFloorBaseline(sourceStore, SLOTS, 0L));
        checkpoint = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        buildSourceSnapshot();
        assertBelowWindowDepositRoundTrip("Y-1 deposit before earlier floor");
    }
```
