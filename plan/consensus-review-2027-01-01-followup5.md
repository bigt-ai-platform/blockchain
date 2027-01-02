# Consensus reset snapshot history: fifth follow-up review and fix plan AA-1 to AA-4, 2027-01-01

**Status: AA-1 to AA-4 implemented in the working tree, not committed. Full
`mvn -B verify` passed (8/8 modules); evidence:
`plan/verification/2027-01-01-consensus-reset-review-followup5/README.md`.**

Scope: the **uncommitted** Z-series work on top of `5779d5874` and its record in
`plan/verification/2027-01-01-consensus-reset-review-followup4/README.md`. Previous
plan: `plan/consensus-review-2027-01-01-followup4.md`. This is not a re-review of the
whole snapshot/import code.

## Verdict

**The Z work can be committed once AA-1 is fixed.** I found no path that lets an
unproven floor sign, and no change to block acceptance, export rules or schema. With
no floor and no snapshot authority key, which is the default, AA-1 to AA-3 do not
affect a node.

The two blockers for turning snapshots on are unchanged and still need the operator:
**Z-1 part 2** and **Z-3 item 1**. Keep `snapshot.localFloorAdvanceEnabled` and the
snapshot authority key off until both are decided.

| Z item | Result of this review |
|---|---|
| Z-1 part 1 | Works. The floor is held while a deposit is queued, and once it is applied the later snapshot matches the one computed with no floor. Edge case: AA-2 |
| Z-2 | Fixed |
| Z-4 | Fixed for PROPOSE, **incomplete for ATTEST**: AA-1 |
| Z-5 | Fixed. Reuse needs the same floor and epoch and a proven ancestor; a deferred read clears it |
| Z-6 | The strengthened slot-change test does catch the old race: it fails when that race is put back |

## Findings

| # | Severity | Finding | Evidence |
|---|---|---|---|
| AA-1 | Medium | A failed attestation read still makes the next duty tick repeat the full PROPOSE probe | Reproduced |
| AA-2 | Low | The floor hold skips queued work whose position is unknown | Reproduced with seeded rows |
| AA-3 | Low | A floor that stays held is hard to notice, and nothing limits how long | Code reading |
| AA-4 | Low | The record leaves out an acceptance test that was not written, and a logging change | Code reading |

### AA-1. The attestation gap still repeats the PROPOSE probe

`performDuty` checks the PROPOSE budget first. ATTEST is checked only inside
`attest`, after the whole proposer part has run. A failed attestation read also
clears every role's cache (`recordEnforcedReadDeferral`), so the next tick proves
PROPOSE again from nothing, only for `attest` to return at once.

One slot, one tick per second, attestation schedule read always failing:

| Second | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 |
|---|---|---|---|---|---|---|---|---|
| Result | fails | quiet | quiet | fails | quiet | quiet | fails, slot used up | quiet |
| PROPOSE probes so far | 1 | **2** | 2 | 2 | **3** | 3 | 3 | 3 |
| Stores opened so far | 2 | 3 | 4 | 6 | 7 | 8 | 10 | 10 |

Three probes where one is enough. The Z-3 fixture measured 5.3 to 6.4 s for a first
PROPOSE. At that cost the two extra probes take about as long as the 12 s slot, so
the attestation retries would mostly be lost. The builder's proof is cleared too.

If a repeated PROPOSE probe ends in a final refusal, it also consumes the slot
and drops an attestation that could still have been retried (code reading).

**Fix.**
1. Remember that the proposer part has finished for this slot. Set it only after
   the proposal was attempted, or the node was found not to be the proposer.
2. When it has finished and ATTEST is delayed, return before opening a store. When
   ATTEST may run, go straight to `attest` with its own gate evaluation.
3. Keep `mayPropose`/`recordProposed` as the protection against signing twice. The
   new marker saves work; it is not a safety check.

`attest` currently relies on the PROPOSE decision to attribute a failed schedule
read. Skipping the proposer part must keep the last allowed decision for the slot, or
that failure would no longer be counted or published.

Do not fix this by clearing fewer caches. After a deferred read, the old proofs are
not trustworthy.

### AA-2. Queued work with an unknown position does not hold the floor

`LocalFloorService.requireNoQueuedFloorWork` defers when a read fails, but skips a
row when its position comes back as `-1`:

- **Pending leak** whose boundary has no reward row and no evaluation.
  `drainPendingLeaks` still applies such a leak, placing it at
  `(epoch + 1) * slotsPerEpoch`. So the floor can be built and the leak applied
  below it afterwards.
- **Queued transition** stored with chainlength `-1`. `drainPendingTransitions`
  replays it without checking the position.

Both tests build a floor where they should be held. I seeded these rows and did not
find a normal run that creates them. The leak case looks possible if a leak stays
stuck for a long time: `BlockPruneService` keeps block bytes for a pending leak,
but `HistoryWindowPruner` has no such rule for reward rows.

A leak that slips through makes later exports refuse, as the Z-6 test shows. A
deposit that slips through is dropped silently, as in Z-1.

`LocalFloorService` also keeps its own copies of the `p_` prefix and payload sizes. If
the format in `PosTransitionService` changes, the hold would silently stop working.

**Fix.**
1. Treat an unknown position as "at or below the checkpoint" and hold. For a leak,
   first use the same fallback position as the drain.
2. Keep skipping malformed rows, because the drain never applies them.
3. Move the row parsing into `PosTransitionService` and use it in both places.

### AA-3. A held floor is hard to notice

The hold is one INFO line per attempt. There is no counter, age or warning. While it
lasts, no new floor is built and no new snapshot is registered for serving.

- **Queued deposits:** the queue drains 4 per beacon, so a normal burst clears
  itself. Joins arriving faster than that hold the floor for as long as they
  continue. Each needs the minimum stake, so this is costly, not free.
- **Pending leaks:** a leak waits until its finality can be derived. If it never can,
  the floor is held forever. I did not reproduce this.

**Fix.** Record the reason and the finalized epoch when the hold began, and log one
WARN when it lasts longer than a set number of epochs (suggested: 8). Describe the
recovery in the operator notes. Do not add a timeout that builds the floor anyway.

### AA-4. Record corrections

- The Z plan asked for **one** test that drives the real queue, builds a floor
  around it and checks the snapshot. The record does not say it is missing. The
  PostgreSQL queue test only proves that the floor is refused. `aa3...` in
  Appendix A covers hold, drain, build and commitment, using seeded queue rows. Add
  it; it passes. Then either extend it to the real queue or record that gap.
- The new test "duty stays available while a large floor is verified" belongs to
  Z-3 item 1. Record it as waiting for that decision.
- Since Z-4, a quiet tick resets `SlotTickService`'s failure count. That is good:
  the 10-tick backoff no longer eats the retries. But every failed read is now the
  "first" failure and logs a WARN with a stack trace, up to 3 per role per slot.
  Log the trace once per slot, or record this as accepted.

## Still open for the operator

- **Z-1 part 2.** Confirmed again: with no floor at all, the commitment for the same
  checkpoint changes when the queued deposit is applied (`7e54b9ee...`, then
  `1ce56fbd...`), with nothing deferred. Part 1 cannot fix this. It matters as soon as
  the authority key is configured, because nodes compare these commitments.
- **Z-3 item 1.** Verify new floors in the background. Without it, a node with enough
  state misses duties after each floor advance.
- **Z-3 items 2 to 4** are deferred in the record. Item 2 (a cheaper per-tick
  change check) and item 3 (batched reads) do not need approval.
- **M-7.** The recommendation is still to keep deferring.

## Work order

1. **AA-1**, with its test.
2. **AA-2**, with both tests.
3. **AA-4**: add the `aa3...` test and correct the record.
4. **AA-3** logging and operator note.
5. **Full verification**, commit together with the Z work, then record hashes.
6. **Stop** for the operator: Z-1 part 2, Z-3 item 1 and M-7.

Steps 1 to 4 must not change block acceptance, export rules, genesis rules, fold
format or schema.

## Acceptance

- All tests in Appendix A pass, and the 75 gate tests and 18 `LocalFloorService`
  tests still pass.
- New test: with a failing attestation read, the validator still proposes exactly
  once in that slot.
- New test: after the proposer part is skipped, a failed schedule read is still
  counted and published as an ATTEST refusal.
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

- Scratch copy of the working tree: 97 tests, 3 failures, all from Appendix A
  (`aa1`, and both `aa2`). The existing 75 gate tests and 18 `LocalFloorService` tests
  passed, and so did `aa3` on PostgreSQL.
- Second scratch copy with the old slot-change race put back into
  `BlockBatchService`: `slotChangeDoesNotReturnThePreviousSlotsBuilderAnswer` fails
  as it should.
- `helper/check-layer-deps.sh` and `git diff --check`: OK.
- Not run for this review: `mvn verify`. The Z record reports a full pass on this
  working tree, after one unrelated failure in `UserdataL1Test` that passed on rerun.
  The suggested fixes have not been tried.

## Appendix A. Reproduction tests

Add to `ImportedFloorValidatorGateTest` (AA-1, fails today):

```java
    @Test
    void aa1AttestRetryGapDoesNotRepeatTheProposeProbe() throws Exception {
        LiveFixture live = provenLocalLiveFixture(281, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        long[] now = { 0L };
        duty.setClockMillis(() -> now[0]);
        duty.validatorGate().setClockMillis(() -> now[0]);
        var opened = new java.util.concurrent.atomic.AtomicInteger();
        StoreService stores = mock(StoreService.class);
        when(stores.getStore()).thenAnswer(inv -> {
            opened.incrementAndGet();
            return live.f().store();
        });
        set(duty, "storeService", stores);
        int[] probes = new int[1];
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) -> {
            if (role == ImportedFloorValidatorGate.DutyRole.PROPOSE) {
                probes[0]++;
            }
            return null;
        });
        StringBuilder out = new StringBuilder("AA1");
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("schedule deferred"));
            for (int t = 0; t < 9; t++) {
                String r = "quiet";
                try {
                    duty.performDuty();
                } catch (TransientCheckException e) {
                    r = "threw";
                }
                out.append(" t=" + t + "s:" + r + ",probes=" + probes[0] + ",stores=" + opened.get());
                now[0] += 1000L;
            }
        }
        System.out.println(out);
        assertEquals(1, probes[0], "a failed attestation read must not repeat the PROPOSE probe");
    }
```

Add to `LocalFloorServiceTest` (AA-2, both fail today):

```java
    @Test
    void aa2PendingLeakWithUnresolvedBoundaryHoldsTheFloor() throws Exception {
        FakeStore core = new FakeStore("core");
        core.save(CasperService.LEAK_SERVICE, "pending_623", checkpoint(13).getBytes());
        assertThrows(TransientCheckException.class,
                () -> service(core).advance(checkpoint(10), localBundle(10, 5000L)));
    }

    @Test
    void aa2QueuedTransitionWithUnknownPositionHoldsTheFloor() throws Exception {
        FakeStore core = new FakeStore("core");
        core.save(PosTransitionService.SERVICE, "p_unknown", ByteBuffer.allocate(89)
                .putLong(-1L).putLong(0L).putLong(0L).put(h(11)).put(h(12)).put((byte) 1).array());
        assertThrows(TransientCheckException.class,
                () -> service(core).advance(checkpoint(10), localBundle(10, 5000L)));
    }
```

Add to `SnapshotSyncDbTest` (AA-4, passes today):

```java
    @Test
    void aa3HeldFloorIsBuiltAfterTheDrainAndKeepsTheCommitment() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS, BELOW_WINDOW_CHECKPOINT_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        Block beacon = beads.get(BELOW_WINDOW_CONFIRMING_CL);
        String key = belowWindowStakeBlock.getHash() + ":" + beacon.getHash();
        sourceStore.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, key,
                Long.toString(beacon.getHeight()).getBytes(StandardCharsets.UTF_8));
        sourceStore.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, key,
                "0".getBytes(StandardCharsets.UTF_8));
        String pair = Utils.HEX.encode(beacon.getHash().getBytes()) + "_"
                + Utils.HEX.encode(belowWindowStakeBlock.getHash().getBytes());
        sourceStore.savePosState(PosTransitionService.SERVICE, "p_" + pair,
                java.nio.ByteBuffer.allocate(89).putLong(BELOW_WINDOW_DEPOSIT_CL).putLong(2L)
                        .putLong(1L).put(belowWindowStakeBlock.getHash().getBytes())
                        .put(beacon.getHash().getBytes()).put((byte) 1).array());
        Block at = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        net.bigtai.store.LocalFloorService floors = new net.bigtai.store.LocalFloorService(sourceStore,
                List.of(new net.bigtai.store.PostgreSQLSnapshotImportStore(sourceStore,
                        net.bigtai.store.SnapshotImportStore.CORE_STORE_NAME)));
        try {
            floors.computeAndAdvanceWithResult(sourceStore, params, at.getHash(), ERA,
                    genesis.getHash().getBytes());
            throw new AssertionError("floor was built while queued");
        } catch (TransientCheckException e) {
            System.out.println("AA3 queued: " + e.getMessage());
        }
        byte[] q0 = computeSourceSnapshotAt(at, SnapshotFloor.FLOOR_SOURCE_LOCAL).body().body().snapshotCommitment();
        seedBelowWindowDeposit();
        sourceStore.deletePosState(PosTransitionService.SERVICE, "p_" + pair);
        byte[] marker = "BLOCKTYPE_STAKE|2".getBytes(StandardCharsets.UTF_8);
        sourceStore.savePosState(PosTransitionService.SERVICE,
                "x_" + belowWindowStakeBlock.getHash(), marker);
        sourceStore.savePosState(PosTransitionService.SERVICE, "b_" + pair, marker);
        byte[] q1 = computeSourceSnapshotAt(at, SnapshotFloor.FLOOR_SOURCE_LOCAL).body().body().snapshotCommitment();
        System.out.println("AA3 no-floor commitment at floor cl queued/drained "
                + Utils.HEX.encode(q0).substring(0, 16) + " " + Utils.HEX.encode(q1).substring(0, 16));
        Block c = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        byte[] none = computeSourceSnapshotAt(c, SnapshotFloor.FLOOR_SOURCE_LOCAL).body().body().snapshotCommitment();
        floors.computeAndAdvanceWithResult(sourceStore, params, at.getHash(), ERA,
                genesis.getHash().getBytes());
        SnapshotComputation.Result with = computeSourceSnapshotAt(c, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        System.out.println("AA3 none=" + Utils.HEX.encode(none).substring(0, 16) + " with="
                + Utils.HEX.encode(with.body().body().snapshotCommitment()).substring(0, 16)
                + " deferred=" + with.collected().deferred());
        assertArrayEquals(none, with.body().body().snapshotCommitment());
    }
```
