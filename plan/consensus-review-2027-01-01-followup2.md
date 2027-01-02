# Consensus reset snapshot history: second follow-up review and fix plan X-1 to X-6, 2027-01-01

**Status: implemented in `237a8f808` (code/tests/helper) and `5779d5874`
(records/plans). Y-1 correction: see follow-up 3.**

Scope: the W-1 to W-7 fixes in `d03ab42e7`, their records in `0491ba17f`, and
the open M-7 decision. Previous plan:
`plan/consensus-review-2027-01-01-followup.md`. This is not a re-review of the
whole snapshot/import code.

## Verdict

The W-1, W-2, W-3 and W-5 defects are fixed as described. Two of the fixes
introduced new defects:

- The W-1 retry limit also applies to validators with **no floor**, which is the
  default configuration (X-1).
- The W-4 proof reuse can report "allowed" for reads that were never checked, or
  that just failed (X-2).

I found no path that lets an unproven imported floor sign. In X-2 the folds are
still proven, and the real duty read still throws if it cannot complete. Block
acceptance is unchanged.

Fix X-1 before this branch is released. It changes duty timing on every
validator, including L0, which the W plan said would not happen.

## Findings

"Reproduced" means a test asserting the correct behaviour fails on `0491ba17f`
(Appendix A).

| # | Severity | Finding | Evidence |
|---|---|---|---|
| X-1 | High | Validators without a floor now give up a slot after three read failures | Reproduced; passes on `1dcba0e6f`, so a regression |
| X-2 | Medium | Proof reuse allows a role whose reads were never checked, or just failed | Reproduced (both cases) |
| X-3 | Medium | The three retries are used up in about 3 s of a 12 s slot, and block building never retries | Code reading |
| X-4 | Medium | After one recovered schedule failure the status stays "not allowed" for up to an epoch | Reproduced |
| X-5 | Medium (record) | The W-6 import test does not cover a deposit below the confirmed window | Checked in the test and constants |
| X-6 | Low | Small state and evidence gaps | One reproduced, rest code reading |

### X-1. The retry limit reaches validators with no floor

`performDuty` calls `recordEnforcedReadAttempt` for **any** exception in a read
phase and sets `lastDutySlot` on the third. It checks neither for a floor nor for
a `TransientCheckException`. `recordEnforcedReadDeferral` has both checks, but it
runs afterwards and only controls what is published.

So three database errors in the assigned slot cost a default-configuration
validator its only vote of the epoch. Nothing is published, because there is no
floor.

Size of the change: the tick runs every second (`pos.slotTickRateMs`) and
`SlotTickService` backs off after 5 consecutive failures. Starting from a clean
counter, a node used to get about 5 attempts in the slot and now gets 3.

**Fix.** Count attempts and consume the slot only when the caller's decision has a
verified floor and the cause is a `TransientCheckException`. Otherwise rethrow
and leave `lastDutySlot` alone, as before `d03ab42e7`.

### X-2. Proof reuse skips reads that were never proven

When a new tip extends the proven tip, `liveHistoryDeferral` stores success for
both the folds and **the current role's reads**. But `provenFold` is set as soon
as the folds pass, before any reads, and is shared by all roles.

- PROPOSE proves tip A. The tip extends to B. ATTEST is then allowed with no
  Casper, stake or schedule check.
- PROPOSE is refused at A because a read fails. The tip extends to B. PROPOSE is
  allowed while the same read still fails.

The tip advances about once per slot, so this is the normal path. The duty then
throws on the real read, which is the CR-5 symptom the gate exists to prevent.

**Fix.** On an extension, reuse the fold proof only. Reuse the read proof only if
this role's own read memo holds a success for the proven tip; otherwise run
`probeReads`. Re-measure afterwards, because the W-4 figure of 3 ms includes
skipping these reads.

### X-3. Retries are bunched together, and building gets none

- Attempts run on consecutive ticks, so a 4-second database stall still loses the
  slot on a floor node, with about 8 seconds left.
- `BlockBatchService.builderGateWithWarmup` caches the builder answer for the
  whole slot. A retryable BUILD refusal is therefore cached as "no", and the BUILD
  retry limit is never used. This caching is older than the W-series.

**Fix.** Keep the limit but space the attempts across the slot, for example at
least a quarter slot apart. For BUILD, do not cache an answer that came from a
retryable refusal. That needs a way to tell it apart from "not the proposer".

### X-4. A recovered failure leaves the status refused

W-3 publishes a schedule failure as an ATTEST refusal, in any slot. When the
retry succeeds and this is not the assigned slot, `attest` returns without
recording an ATTEST result. `lastDecision()` prefers any refusal, so
`getValidatorKey` reports `validatorDutyAllowed: false` until the next assigned
slot. For a validator that is no longer seated, that never comes.

**Fix.** When the schedule read succeeds, clear an ATTEST refusal that came from
that read. Do not clear refusals from the ATTEST gate itself, or W-2 returns.

### X-5. The import test does not settle the M-7 scope

`realPostgresSnapshotSyncPreservesAPreFloorStakeconfRow` uses an 80-beacon chain.
The confirmed window is over 4,000 beacons, so its deposit is below the floor but
**inside** the window. M-7 is about deposits below the window.

That case takes a different path in `SnapshotStateCollector.ownerDecision`:

- without an earlier floor, the row defers;
- with one, the floor membership image decides, and by the code comment a row
  absent from the image is **excluded**.

The second case could produce the missing-`stakeconf` state that shortens the
validator set. I have not shown that it does. The records now suggest that
rejecting such an import "may suffice"; the evidence does not support that yet.

**Fix.** Add two PostgreSQL cases with a deposit below the window: a first
snapshot with no earlier floor, and a snapshot taken on top of an earlier floor.
Check the exported row, the imported row, and the active set against a
full-history node. Until then, mark the narrower scope as unproven. Any
block-acceptance change still needs **explicit operator approval** and a new
genesis.

### X-6. Small gaps

- `peek` clears `provenFold` when the baseline fails verification, although it is
  documented as having no side effects. It has no production caller today.
  Guard both `provenFold.set(null)` calls in `verifyFloorBaseline` with `memoize`.
- The probe budget keeps one slot for all roles. If the builder and duty threads
  are briefly on different slots, each clears the other's count. Keep the slot per
  role.
- The W-4 timings have no test or script in the tree, so they cannot be repeated.
- `plan/verification/` has no W-series section or commit hashes. The evidence is
  only in the W plan, unlike every earlier series.

## Work order

1. **X-1**, on its own, with the no-floor regression test.
2. **X-2**, then repeat the W-4 timing and commit the measurement.
3. **X-3 and X-4**, plus the two code items in X-6.
4. **X-5**, independent, can run in parallel. Stop for the operator if a real
   import can lose the row.
5. **Full verification**, then the evidence section and hashes.

Steps 1 to 3 may change validator duty timing on floor nodes, diagnostics and
logs only. No-floor nodes must behave as they did at `1dcba0e6f`.

## Acceptance

- All Appendix A tests pass, and the existing 58 gate tests still pass.
- New tests: attempts are spaced and bounded; a retryable BUILD refusal is asked
  again in the same slot; an ATTEST gate refusal stays visible after a successful
  schedule read.
- An unproven imported floor is still refused for every role with zero writes.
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

- Scratch copy of `0491ba17f`, `ImportedFloorValidatorGateTest` plus Appendix A:
  63 tests, 5 failures, all from Appendix A. The 58 existing tests passed.
- Scratch copy of `1dcba0e6f` plus the X-1 test: all passed.
- The saved `mvn verify` reports (12:51 to 13:35) contain no failures or errors,
  and the changed Java files have not been modified since that run started.
- `helper/check-layer-deps.sh` and `git diff --check`: OK.
- Not run for this review: `mvn verify`, PostgreSQL tests, any timing. The
  suggested fixes have not been tried.

## Appendix A. Reproduction tests

Add to `ImportedFloorValidatorGateTest`; they use its existing helpers.

```java
    // ---- X-series: runs on both 1dcba0e6f and HEAD ----
    private static ValidatorDutyService xDuty(BlockStoreInterface store, long slot, Block tip,
            CasperService casper) throws Exception {
        ValidatorDutyService duty = dutyOverLive(store, slot, tip);
        StakeService stake = mock(StakeService.class);
        when(stake.getEffectiveStake(any(byte[].class), any())).thenReturn(1L);
        set(duty, "stakeService", stake);
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any())).thenReturn(new net.bigtai.core.TXReward(
                hash(5), true, false, null, null, slot));
        set(duty, "cacheBlockService", cache);
        set(duty, "ghostService", mock(GhostService.class));
        set(duty, "casperService", casper);
        return duty;
    }

    private static AttestationScheduleService.View xView(ValidatorDutyService duty, long slot,
            long assigned) {
        return new AttestationScheduleService.View(slot / SLOTS, SLOTS, new byte[32],
                java.util.List.of(), java.util.List.of(),
                java.util.Map.of(Utils.HEX.encode(duty.getValidatorKey().getPubKey()), assigned));
    }

    @Test
    void x1NoFloorNodeKeepsRetryingItsAssignedSlot() throws Exception {
        LiveFixture live = provenLocalLiveFixture(241, EPOCH);
        live.f().pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        long slot = EPOCH * SLOTS;
        int[] reads = new int[1];
        CasperService casper = mock(CasperService.class);
        when(casper.getJustifiedCheckpoint(any())).thenAnswer(inv -> {
            if (++reads[0] <= 3) {
                throw new java.io.IOException("connection reset");
            }
            return null;
        });
        ValidatorDutyService duty = xDuty(live.f().store(), slot, live.tipBlock(), casper);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenReturn(xView(duty, slot, slot));
            for (int i = 0; i < 4; i++) {
                try {
                    duty.performDuty();
                } catch (Exception e) {
                    // the slot tick retries
                }
            }
        }
        assertEquals(4, reads[0], "no-floor node stopped retrying; lastDutySlot="
                + lastDutySlot(duty) + " slot=" + slot);
    }

    private static Block xExtend(LiveFixture live, Sha256Hash child) throws Exception {
        long cl = EPOCH * SLOTS;
        Sha256Hash old = live.tipBlock().getHash();
        seedBranchFact(live.f(), old, cl, null);
        live.f().seedRewardChain(child, cl + 1, old);
        seedBranchFact(live.f(), child, cl + 1, old);
        return seedTipBeacon(live.f(), child, cl + 1, EPOCH - 1L, old);
    }

    @Test
    void x2ExtensionDoesNotProveAnotherRolesReads() throws Exception {
        LiveFixture live = provenLocalLiveFixture(242, EPOCH);
        long slot = EPOCH * SLOTS;
        Block child = xExtend(live, hash(642));
        Block[] tip = { live.tipBlock() };
        int[] attestProbes = new int[1];
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> {
                    if (role == ImportedFloorValidatorGate.DutyRole.ATTEST) {
                        attestProbes[0]++;
                        return "casper deferred";
                    }
                    return null;
                });
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE).allowed());
        tip[0] = child;
        ImportedFloorValidatorGate.Decision d = gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.ATTEST);
        assertTrue(d.refused(), "attest probes run=" + attestProbes[0] + " " + d);
    }

    @Test
    void x2ExtensionDoesNotTurnAFailedReadIntoAnAllow() throws Exception {
        LiveFixture live = provenLocalLiveFixture(243, EPOCH);
        long slot = EPOCH * SLOTS;
        Block child = xExtend(live, hash(643));
        Block[] tip = { live.tipBlock() };
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> "selectProposer deferred");
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE).refused(), "control: refused at tip A");
        tip[0] = child;
        ImportedFloorValidatorGate.Decision d = gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(d.refused(), "read still fails, but " + d);
    }

    @Test
    void x3RecoveredScheduleReadClearsTheAttestRefusal() throws Exception {
        LiveFixture live = provenLocalLiveFixture(244, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = xDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            AttestationScheduleService.View notAssigned = xView(duty, slot, slot + 3);
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("one schedule failure"))
                    .thenReturn(notAssigned);
            assertThrows(TransientCheckException.class, duty::performDuty);
            duty.performDuty();
        }
        assertEquals(slot, lastDutySlot(duty), "control: the retry succeeded");
        assertTrue(duty.validatorGate().lastDecision().allowed(),
                "recovered, but status is " + duty.validatorGate().lastDecision());
    }

    @Test
    void x4PeekDoesNotDropTheProvenTip() throws Exception {
        LiveFixture live = provenLocalLiveFixture(245, EPOCH);
        long slot = EPOCH * SLOTS;
        ImportedFloorValidatorGate gate = gate();
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE).allowed());
        java.lang.reflect.Field pf = ImportedFloorValidatorGate.class.getDeclaredField("provenFold");
        pf.setAccessible(true);
        var ref = (java.util.concurrent.atomic.AtomicReference<?>) pf.get(gate);
        assertNotNull(ref.get(), "control");
        String key = live.f().pos.keySet().stream()
                .filter(k -> k.startsWith("snapfloor/mtree_")).findFirst().orElseThrow();
        live.f().pos.put(key, new byte[] { 1 });
        gate.peek(live.f().store(), SLOTS, null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertNotNull(ref.get(), "peek cleared enforcing state");
    }
```
