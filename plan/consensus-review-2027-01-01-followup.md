# Consensus reset snapshot history: follow-up review and fix plan W-1 to W-7, 2027-01-01

**Status (2027-01-01): W-1 to W-7 implemented; targeted tests pass; full
verification is recorded below.**

Scope: the V-1 to V-8 fixes in `4050711e1`, their records in `1dcba0e6f`, and
the open M-7 decision. Previous plan: `plan/consensus-review-2027-01-01.md`.
This is not a re-review of the whole snapshot/import code.

## Verdict

The original V-1, V-2, V-3, V-6 and V-7 reproductions now pass. I found no path
that lets an unproven imported floor sign, and no change to block acceptance.

One high-severity liveness defect remains (W-1): a single transient read failure
still costs a node with a persisted floor its proposal, or its only vote of the
epoch. The gate's status can also report "allowed" while the node is not
attesting (W-2, W-3).

Exposure: W-1 to W-4 affect only nodes with a persisted floor.
`snapshot.localFloorAdvanceEnabled` defaults to false. W-5 affects every
validator, but only its logging.

## Resolution and evidence (2027-01-01)

- **W-1 implemented.** `ImportedFloorValidatorGate.Decision` carries
  `retryable`; live-read refusals are retryable, while young-floor,
  unverified-baseline and unknown-source refusals remain final. The duty path
  does not set `lastDutySlot` on a retryable refusal; `attest` now returns
  whether the slot was consumed. Probe attempts are bounded to three per slot
  per role and enforced reads that defer after an allow have the same bound;
  the third failure consumes the slot. `mayPropose`/`recordProposed` and
  `mayAttest`/slashing protection still prevent a retry from proposing or
  attesting twice. Tests: `w1ControlNoFloorRetriesAttestationInTheSameSlot`,
  `w1TransientAttestReadIsRetriedInTheAssignedSlot`,
  `w1TransientTipMissIsRetriedInTheProposerSlot`,
  `w1PersistentEnforcedReadDeferralConsumesTheSlotAfterTheLimit`,
  `w1ProbeRetriesStopAtTheSlotLimit`, `w1RetryAfterProposalNeverProposesTwice`;
  `failedProbeRunsAtMostThreePerSlot` replaces the old once-per-slot
  expectation.
- **W-2 implemented.** The gate keeps the last decision and last logged state
  per `DutyRole`; `lastDecision()` returns the latest refusal when any role is
  refused (otherwise the latest decision), and `lastDecision(role)` exposes
  each role. `DispatcherController.getValidatorKey` reports the refusing role
  as `validatorDutyGateRole` (`not-applicable`, `unavailable`,
  `not-evaluated`, or the role name). Early decisions already carry a known
  slot where the caller has one. Tests:
  `w2AttestRefusalStaysVisibleAfterProposeAllow`,
  `ValidatorKeyDiagnosticTest` (4).
- **W-3 implemented.** `ValidatorDutyService` replaced the boolean read phase
  with a `ReadPhase` carrying the active role and call name; the attestation
  schedule read is an `ATTEST` / `AttestationScheduleService.forSlot` read, so
  its deferral publishes an attestation refusal. Test:
  `w3ScheduleDeferralAfterProposeAllowIsPublished` and the bounded retry test
  above.
- **W-4 implemented after measurement.** Measured on PostgreSQL (snapshot
  floor epoch 1, 32 slots, cumulative fold checkpoint at chainlength 8192, tip
  at 9200, near-worst stride distance 1008): first evaluation 788 ms (including
  baseline verification), same-tip cached evaluation 8 ms, and a same-epoch
  tip extension 3 ms after the fix. A full re-probe (a tip change across an
  epoch boundary, where extension reuse must not apply) measured 640-652 ms in
  the same setup, roughly 5.4% of the 12 s slot, so the cost was material. The
  gate now remembers the proven tip
  and reuses its proof only while the new tip strictly descends from it in the
  same floor checkpoint, chain epoch, slot epoch, slotsPerEpoch and era; a
  reorg or epoch change fails that ancestry check and re-probes fully. The tip
  hash remains in the memo key. Test:
  `w4ExtensionReusesTheProvenTipAndAReorgReProbes`. The Appendix
  `w4HealthyEpochProbesPerTip` fixture swaps in an unrelated same-chainlength
  tip hash each slot (a reorg under the V-1 rule), so it must re-probe; the
  committed test exercises strict extensions over an epoch and a reorg
  separately.
- **W-5 implemented.** `isCurrentBlockBuilder` logs every failure at debug
  before the enforced-deferral publish call, so a node without a floor or with
  a non-transient failure keeps a trace.
- **W-6 completed.** The V-5 experiment is committed as
  `ImportedFollowerActiveSetDbTest` (4 real-PostgreSQL cases, 0 failures,
  0 skipped). `SnapshotSyncDbTest.realPostgresSnapshotSyncPreservesAPreFloorStakeconfRow`
  exports and imports a real snapshot with a pre-floor deposit and proves its
  `stakeconf` and `stakeact` rows survive. The tested valid path does not
  produce the absent-row truncation state; it remains reachable only if the
  source/import lacks the row. Defer remains the operator's selected direction
  for M-7; no block-acceptance change was made, and any narrowed rejection scope
  or block-acceptance change still needs explicit operator approval and a new
  genesis where applicable.
- **W-7 implemented.** Corrected the CR-8 test name and diagnostic description,
  removed `getDagRoot`/`executeGhost` from the M-3 probe records and cited
  `ghostHeadReadDeferralIsToleratedByTheGate`, added the tip hash and W-4 reuse
  to the M-5 record, added membership images to the M-6 baseline key record,
  and replaced the stale "Do not commit" opening in
  `plan/consensus-review-2027-01-01.md`.
- **Verification (2027-01-01).** `mvn -q -DskipTests package` exited 0
  (6.34 s). `mvn -B verify` with PostgreSQL exited 0 with BUILD SUCCESS:
  reactor total 44:08 (verify command elapsed 44:10), all 8 modules SUCCESS.
  Targeted results: `ImportedFloorValidatorGateTest` 58/0/0/0,
  `ValidatorKeyDiagnosticTest` 4/0/0/0, `ImportedFollowerActiveSetDbTest`
  4/0/0/0, `SnapshotSyncDbTest` 4/0/0/0. `helper/check-layer-deps.sh` OK;
  `git diff --check` OK.

## Findings

"Reproduced" means a test asserting the correct behaviour fails on `1dcba0e6f`
(Appendix A).

| # | Severity | Finding | Evidence |
|---|---|---|---|
| W-1 | High | One transient failure loses the proposer slot, or the epoch's only attestation | Reproduced, with a no-floor control that retries |
| W-2 | Medium | An attestation refusal is hidden by the next slot's proposer "allow" | Reproduced (gate), code reading (HTTP) |
| W-3 | Medium | A schedule read that defers is never reported, so the gate still says "allowed" | Reproduced |
| W-4 | Medium | The probe now re-runs for every new tip, and its cost is still unmeasured | Reproduced (8 probes in 8 slots), cost not measured |
| W-5 | Low-Medium | Builder read failures are now completely silent without a floor | Code reading |
| W-6 | Medium (record) | The M-7 decision rests on a test that is not in the tree and a row state not shown to be reachable | Checked in the tree, code reading |
| W-7 | Low (record) | Records describe removed behaviour and cite tests that do not exist | Checked in the files |

### W-1. A transient failure still consumes the slot

Two things combine:

- `performDutyAtSlot` sets `lastDutySlot` on a PROPOSE refusal, and again after
  `attest` returns, including when `attest` returned because of a refusal.
- `ProbeMemo` reuses a failure for the rest of the slot.

So later ticks in the slot never retry. A validator has one assigned attestation
slot per epoch, so "re-probe on the next slot" cannot recover the vote.

Reproduction: one `getJustifiedCheckpoint` failure, then a healthy store, two
ticks in one slot.

| Node | Casper reads | Slot consumed |
|---|---|---|
| No floor (control) | 2, retried | No |
| Verified local floor | 1, not retried | Yes, vote lost for the epoch |

An unreadable confirmed tip loses the proposer slot in the same way.

V-1 in the previous plan asked for "at most once per slot". That limit was wrong
for duties that occur once per slot or once per epoch.

**Fix.**
1. Mark a live-read refusal as retryable. Keep young-floor, unverified-baseline
   and unknown-source refusals final for the slot.
2. Do not set `lastDutySlot` on a retryable refusal. `attest` must report it to
   its caller, since it currently returns `void`.
3. Allow a small fixed number of probes per slot (suggested: 3), then consume the
   slot. An unproven imported fold also surfaces as a deferral, so the limit is
   what bounds the work on a node that can never pass.
4. Retrying after a proposal must not propose twice. `mayPropose` and
   `recordProposed` already guard this; add a test.

### W-2. The status hides attestation refusals

All roles share one `lastDecision`. ATTEST runs in one slot per epoch; PROPOSE
runs every slot and BUILD runs on L0. A node whose Casper reads always defer
therefore never votes, while `getValidatorKey` reports
`validatorDutyAllowed: true` for almost the whole epoch. The response also omits
the role. The same sharing makes the state log alternate once per epoch.

A related gap: decisions made before the slot is read (no floor, young floor)
carry slot `-1`, the value also used for "not evaluated".

**Fix.** Keep the last decision and last logged state per role. Keep the existing
fields, but make `validatorDutyAllowed` false when any role's latest decision is
a refusal, and add the role to the response. Record the slot on early decisions
where the caller already has it, without reading it just for that.

### W-3. Schedule deferrals are not published

`attest` calls `AttestationScheduleService.forSlot` before the ATTEST gate, with
`readPhase[0]` still false from the proposal phase. If that read throws,
`performDuty` skips `recordEnforcedReadDeferral`. The gate keeps reporting the
earlier PROPOSE "allow". This is the M-3 symptom for this one read. The probe's
own `forSlot` step cannot catch it, because it only runs after the first call
succeeded.

**Fix.** Set `readPhase[0] = true` around the schedule read and attribute it to
ATTEST. Keep the in-slot retry, which works today.

### W-4. Probe cost grew and is not measured

The success key now includes the confirmed tip hash, as the previous plan asked.
On a healthy chain the tip changes about every slot, so the "cached" proof runs
about once per slot instead of once per epoch: 8 probes in 8 slots in the
reproduction. Each one runs two folds and selection. `selectProposer` also calls
`selectionValidators` internally, so V-8's duplicate call is only partly gone.
Every evaluation also re-reads and hashes all `mtree_*` images for the V-6 key.

The previous plan asked for a timing on a long-chain store. None is recorded.

**Fix.** Measure first: gate time per slot on a PostgreSQL store with a long
chain and a real floor, for the first evaluation and after a tip change. If it is
a material share of the 12 s slot, reuse a proof when the new tip extends the
proven tip, and re-probe fully on a reorg or epoch change. Do not simply drop the
tip from the key: that would bring back the reorg half of V-1.

### W-5. Builder failures lost their log line

`isCurrentBlockBuilder` used to log every failure at debug. That line was
replaced by `recordEnforcedReadDeferral`, which returns without logging when
there is no floor or the cause is not a `TransientCheckException`. The method
then returns `false`, so a node can stop building blocks with no trace.

**Fix.** Restore the debug line for every failure, and keep the publish call.

### W-6. The M-7 decision lacks reproducible evidence

The operator chose **defer** because the V-5 experiment showed truncation when
the `stakeconf` row is absent. Two gaps:

- `ImportedFollowerActiveSetDbTest` is cited but is not in the tree, so nobody
  can re-run it.
- Nothing shows that a valid import can produce that state. The coverage manifest
  includes `stakeconf`, and `SnapshotStateCollector.stakeLedgerRow` exports rows
  whose stake block and confirming beacon are on the snapshot's ancestry. The
  test appears to remove the row by hand.

Deferring is still the safe direction, so this does not reverse the decision. It
affects the scope: if the state is unreachable, rejecting such an import may be
enough, without changing block acceptance.

**Fix.** Commit the experiment as a PostgreSQL test. Add a case that exports and
imports a real snapshot with a pre-floor deposit and checks whether its
`stakeconf` row survives. Then scope M-7. Any block-acceptance change still needs
**explicit operator approval** and a new genesis.

### W-7. Stale records

- The M-3 rows in `consensus-review-2026-12-31.md` and §16.34 still say the gate
  probes `getDagRoot` and `executeGhost`, and cite
  `deferralInGhostHeadReadRefusesNamingThatCall`. V-3 removed both; the test is
  now `ghostHeadReadDeferralIsToleratedByTheGate`.
- The M-5 rows say `getValidatorKey` reads the gate through `peek`, and omit the
  tip hash from the probe key. The M-6 rows omit the membership images.
- The CR-8 record cites `peekDoesNotCountOrPublishADecision`, which no longer
  exists under that name.
- `consensus-review-2027-01-01.md` still opens its verdict with "Do not commit".

**Fix.** Correct these rows together with the W-series evidence.

## Checked and not raised

- The baseline cache key omits the genesis row and the missed-slot witness tip.
  The loader uses the floor's own checkpoint as its anchor, so a normal tip
  change or reorg does not invalidate the result. No action.
- The recorded hashes for the V-series files match `4050711e1`.

## Work order

1. **W-1 and W-3** together; both change the retry and read-phase flow.
2. **W-2 and W-5**, diagnostics and logging.
3. **W-4** measurement, then optimise only if the number justifies it.
4. **W-6** tests; independent, can run in parallel. Stop for the operator if the
   result changes the M-7 scope.
5. **Full verification, then W-7** and the evidence record.

Steps 1 to 3 may change validator eligibility timing, diagnostics and logs only.
They must not change block acceptance, genesis rules, fold format or schema.

## Acceptance

- All Appendix A tests pass except `w4HealthyEpochProbesPerTip`, which applies
  only if W-4 is optimised. The 49 existing gate tests pass; list any test whose
  asserted behaviour changes (`failedProbeRunsAtMostOncePerSlot` will).
- New tests: retries stop at the limit; a retry after a proposal never proposes
  twice; an unproven imported floor is still refused for every role with zero
  writes.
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

- Scratch copy of `1dcba0e6f`, `ImportedFloorValidatorGateTest` plus Appendix A:
  55 tests, 5 failures, all from Appendix A. The 49 existing tests and the
  no-floor control passed.
- `helper/check-layer-deps.sh`: OK.
- Not run for this review: `mvn verify`, PostgreSQL tests, any timing.

## Appendix A. Reproduction tests

Add to `ImportedFloorValidatorGateTest`; they use its existing helpers.

```java
    // ---- W-series reproductions (2027-01-01 second pass) ----

    private static ValidatorDutyService attestingDuty(BlockStoreInterface store, long slot,
            Block tip, CasperService casper) throws Exception {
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

    private static AttestationScheduleService.View assigned(ValidatorDutyService duty, long slot) {
        return new AttestationScheduleService.View(slot / SLOTS, SLOTS, new byte[32],
                java.util.List.of(), java.util.List.of(),
                java.util.Map.of(Utils.HEX.encode(duty.getValidatorKey().getPubKey()), slot));
    }

    private static int casperReadsAfterTwoTicks(boolean withFloor, int seed) throws Exception {
        LiveFixture live = provenLocalLiveFixture(seed, EPOCH);
        if (!withFloor) {
            live.f().pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        }
        long slot = EPOCH * SLOTS;
        int[] reads = new int[1];
        CasperService casper = mock(CasperService.class);
        when(casper.getJustifiedCheckpoint(any())).thenAnswer(inv -> {
            if (++reads[0] == 1) {
                throw new TransientCheckException("one transient read failure");
            }
            return null;
        });
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(), casper);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenReturn(assigned(duty, slot));
            for (int i = 0; i < 2; i++) {
                try {
                    duty.performDuty();
                } catch (Exception e) {
                    // tick failure; the slot tick retries
                }
            }
        }
        System.out.println("W1 withFloor=" + withFloor + " casperReads=" + reads[0]
                + " lastDutySlot=" + lastDutySlot(duty) + " slot=" + slot
                + " last=" + duty.validatorGate().lastDecision());
        return reads[0];
    }

    @Test
    void w1ControlNoFloorRetriesAttestationInTheSameSlot() throws Exception {
        assertTrue(casperReadsAfterTwoTicks(false, 221) >= 2);
    }

    @Test
    void w1TransientAttestReadIsRetriedInTheAssignedSlot() throws Exception {
        assertTrue(casperReadsAfterTwoTicks(true, 222) >= 2,
                "the only assigned slot of the epoch was consumed by one transient failure");
    }

    @Test
    void w1TransientTipMissIsRetriedInTheProposerSlot() throws Exception {
        LiveFixture live = provenLocalLiveFixture(223, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        when(slotServiceOf(duty).confirmedTipBlock(any())).thenReturn(null)
                .thenReturn(live.tipBlock());
        for (int i = 0; i < 2; i++) {
            try {
                duty.performDuty();
            } catch (Exception e) {
                // ignored
            }
        }
        verify(slotServiceOf(duty), atLeastOnce()).selectProposer(anyLong(), any());
    }

    @Test
    void w2ScheduleDeferralAfterProposeAllowIsPublished() throws Exception {
        LiveFixture live = provenLocalLiveFixture(224, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("schedule deferred"));
            assertThrows(TransientCheckException.class, duty::performDuty);
        }
        assertTrue(duty.validatorGate().lastDecision().refused(),
                "duty threw, gate still reports " + duty.validatorGate().lastDecision());
    }

    @Test
    void w3AttestRefusalStaysVisibleAfterProposeAllow() throws Exception {
        LiveFixture live = provenLocalLiveFixture(225, EPOCH);
        long slot = EPOCH * SLOTS;
        ImportedFloorValidatorGate gate = gate().setReadProbe((st, sl, spe, era, role) ->
                role == ImportedFloorValidatorGate.DutyRole.ATTEST ? "casper deferred" : null);
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.ATTEST).refused());
        gate.evaluate(live.f().store(), SLOTS, null, slot + 1,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(gate.lastDecision().refused(), "status reports " + gate.lastDecision());
    }

    @Test
    void w4HealthyEpochProbesPerTip() throws Exception {
        LiveFixture live = provenLocalLiveFixture(226, EPOCH);
        Block[] tip = { live.tipBlock() };
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> {
                    probes[0]++;
                    return null;
                });
        for (int i = 0; i < SLOTS; i++) {
            Sha256Hash h = hash(500 + i);
            live.f().seedRewardChain(h, EPOCH * SLOTS, null);
            seedLiveFold(live.f(), h, EPOCH * SLOTS, EPOCH, "V|2\n");
            tip[0] = seedTipBeacon(live.f(), h, EPOCH * SLOTS, EPOCH - 1L, null);
            assertTrue(gate.evaluate(live.f().store(), SLOTS, null, EPOCH * SLOTS + i,
                    ImportedFloorValidatorGate.DutyRole.PROPOSE).allowed());
        }
        System.out.println("W4 slots=" + SLOTS + " probes=" + probes[0]);
        assertEquals(1, probes[0], "one healthy epoch, one role");
    }
```
