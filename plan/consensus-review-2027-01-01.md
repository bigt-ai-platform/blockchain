# Consensus reset snapshot history: review and fix plan V-1 to V-8, 2027-01-01

**Status (2027-01-01): V-1, V-2, V-3, V-6, V-7 and V-8 are implemented and
verified in delivery commit `4050711e1`; V-4 is closed by that commit and the
README "F-1 and F-2 verification" section; V-5's PostgreSQL experiment is
complete, the M-7 brief is rewritten, and the operator selected **defer**
(Option A direction) on 2027-01-01. The M-7 block-acceptance implementation is
a separate follow-up and is not in `4050711e1`.**

Scope: the M-1 to M-6 work on branch `consensus-reset` (delivered in
`4050711e1` on top of `357dd75ac`), its records, and the open M-7 brief in
`plan/consensus-state-snapshot-history-compaction.md` §16.34. This is not a
re-review of the whole snapshot/import code.

## Verdict

This review is superseded by delivery commit `4050711e1` and the follow-up
W-1 to W-7 fixes; the M-series tree was not committed as it stood. The findings
below are retained as the record against the reviewed tree. The gate still
fails closed, and I found no path that lets an unproven imported floor sign.
The new problems were the opposite: it stopped healthy local-floor validators,
and raised false floor alarms on validators that have no floor.

Two records also need correcting: M-1 is marked resolved but is not (V-4), and
the M-7 decision should not be taken on its current brief (V-5).

Exposure: V-1 and V-3 stop duty only on nodes with a persisted floor
(`snapshot.localFloorAdvanceEnabled` defaults to false). V-2 affects every
validator, including the default configuration.

## Findings

"Reproduced" means a test asserting the correct behaviour fails on this tree
(Appendix A). "Code reading" means no test was run.

| # | Severity | Finding | Evidence |
|---|---|---|---|
| V-1 | High | One transient read failure stops a healthy floor node for the rest of the epoch | Reproduced |
| V-3 | High | The gate refuses duty for reads that the duty tolerates or does not need | Reproduced (GHOST), code reading (rest) |
| V-4 | High (record) | M-1 is recorded as resolved, but its evidence section does not exist | Checked in the file |
| V-5 | High (decision) | The M-7 brief says imported followers truncate; the code appears to defer instead | Code reading |
| V-2 | Medium | Any duty exception is published as a floor refusal, even with no floor | Reproduced |
| V-6 | Medium | A tampered membership image passes the cached baseline check | Reproduced |
| V-7 | Medium | Each `getValidatorKey` poll can run the full probe | Reproduced (gate), code reading (HTTP) |
| V-8 | Low-Medium | The probe runs on the duty thread and repeats work | Code reading, cost not measured |

### V-1. Transient deferrals are cached for the epoch

`ImportedFloorValidatorGate.liveHistoryDeferral` (`:577-580`) caches the probe
result whether it succeeded or failed. The key has no tip or slot, so a cached
failure lasts until the slot epoch or chain epoch changes.

`SlotService.confirmedTip` (`:999-1006`) turns any read exception into `null`,
so one database error becomes a cached "no confirmed reward tip" refusal.
`performDutyAtSlot` also sets `lastDutySlot` on a refusal, which removes the
in-slot retry that a thrown read used to get. Before the M-series, a local-floor
node recovered on the next tick.

**Fix.** Cache successes only. Re-probe after a failure, at most once per slot.
Keep the key fields and add the confirmed tip hash, so a reorg within the epoch
also re-probes. Keep the original exception in the refusal reason.

### V-2. Every duty exception becomes a floor refusal

`performDuty` (`ValidatorDutyService:965-972`) catches all exceptions, including
those from `proposeBeaconBlock` and vote processing, and calls
`recordEnforcedReadDeferral`. That method (`ImportedFloorValidatorGate:352-364`)
acts on any previous ALLOW, including `no-floor`.

Result on a node with no floor: the operator is told the "persisted floor state
is not usable". Duty itself is not blocked, because the next evaluation allows
again. That ALLOW/REFUSE alternation also defeats the log-once check, so a
repeating error logs a WARN per attempt. The reproduction counted 3 refusals in
3 ticks. This contradicts the record's "`no-floor` unchanged" claim.

The method also reads the shared `lastDecision`, which the builder thread and
the duty thread both write, so it can attribute a failure to the other thread's
decision.

**Fix.** Pass in the `Decision` the caller received. Publish only when that
decision has a verified floor and the cause is a `TransientCheckException`
raised by a read, not by proposing, signing or publishing. Rethrow everything
else unchanged. Use a log key without the free-text cause.

### V-3. The probe is stricter than the duty

- `attest` catches GHOST failures and votes for the confirmed head
  (`ValidatorDutyService:1116-1124`). The probe refuses all duty for the same
  failure (`:836-846`).
- `proposeBeaconBlock` also handles a GHOST failure itself: it skips that one
  slot (`SlotService:1999-2016`). It normally walks from the confirmed tip, while
  the probe walks from the justified root, so the two are not the same read.
- The Casper reads are needed only to attest, and only in this validator's
  assigned slot. The probe requires them for proposing and block building too.
- `isCurrentBlockBuilder` uses only selection, but is gated on everything.

With V-1, one GHOST deferral costs a local-floor validator its proposals, votes
and block building for the epoch.

**Fix.** Split the probe by role: `BUILD` and `PROPOSE` check selection and
proposer reads; `ATTEST` adds schedule, stake and Casper reads. Evaluate
`ATTEST` only in the assigned slot. Drop the GHOST reads from the probe:
both users already handle that failure per slot. The two fold checks stay mandatory
for every role on a **snapshot** floor.

### V-4. M-1 is not resolved

The review record and §16.34 both say the verification README "now carries"
a section "F-1 and F-2 verification" with commands, counts and hashes. The
README's last section is "CR-5 to CR-8 verification", it has no F-1/F-2 or M
entry, and it is unmodified in the working tree. This repeats the defect M-1
described. The "delivery commit" cited for M-1 to M-6 does not exist yet either.

**Fix.** Set M-1 back to open now. Write the section only from a real run after
V-1 to V-3, V-6 and V-7 land, then record the commit hash and file hashes.

**Result (2027-01-01).** M-1 is reopened in the 2026-12-31 review record and
plan §16.34, and M-2 to M-6 are marked in review. The verification README now
carries "F-1 and F-2 verification" with the commit-bound `357dd75ac` hashes and
the real PostgreSQL full-verify result. The operator then authorised the
M-series delivery: commit `4050711e1` carries the V-series fixes, the README
section now records its commit-bound file hashes, and M-1 to M-6 are resolved
in both records.

### V-5. The M-7 brief may describe the wrong failure

The brief says a follower silently drops pre-floor validators, and recommends
keeping that. The ancestry walk in
`DatabaseFullBlockStore.activeStakeDepositsOnAncestry` does stop quietly at a
missing block. But the later check, `bondConfirmedOnAncestry`, consults the
`stakeconf` ledger, which the snapshot manifest imports (Appendix A.3, Include).

For a pre-floor deposit with that row, `SettlementReferences.confirmedOnAncestry`
(`:716-727`) raises a missing dependency when the confirming beacon is absent,
and `StakeService.stakeConfirmedOnAncestry` converts it to a deferral. So the
likely outcome is that the node **stalls**, not that it accepts a block against
a short set. Truncation still looks possible when the `stakeconf` row is absent.

The two outcomes need different decisions. A stall is a liveness limit that can
be documented. Truncation is a consensus divergence, and then "keep it and fix
the note" is not an acceptable recommendation.

**Fix.** Before asking for a decision, test a real PostgreSQL store imported from
a snapshot, with a deposit confirmed below the floor:
1. `stakeconf` present, confirming beacon row absent;
2. `stakeconf` present, reward rows present, bodies absent;
3. `stakeconf` absent.

Compare the active set and the beacon verdict with a full-history node, then
rewrite the brief. If any case truncates, the recommendation becomes "defer".
That changes block acceptance and **needs explicit operator approval**.

**Result (2027-01-01).** A scratch PostgreSQL test ran the three row states
against a real store (`DB_HOSTNAME=localhost DB_PORT=5432 DB_USERNAME=root
DB_PASSWORD=test1234`): 4 tests, 0 failures, 0 errors, 0 skipped. Row state 1
(`stakeconf` present, confirming beacon row absent below the window) throws
`TransientCheckException` and **stalls** the imported follower. Row state 2
(`stakeconf` present, reward/branch-fact rows present, bodies pruned within
the window) **matches** the full-history active set. Row state 3 (`stakeconf`
absent, within and below the window) **shortens** the active set: the bond
weight is zero and `capActiveValidators` drops the validator. Because row
state 3 truncates, the rewritten M-7 brief in plan §16.34 recommends **defer**
(Option A direction), not "keep truncation", and states the explicit operator
approval requirement. The operator selected **defer** on 2027-01-01.
Implementation of the block-acceptance change is a separate follow-up; no
block-acceptance code changed and it is not part of `4050711e1`.

### V-6. The baseline cache ignores membership images

`baselineKey` (`:525-545`) covers the floor, evidence, membership, terminator and
anchor rows, but not the `mtree_*` image rows that `VerifiedFloorBaseline.load`
verifies. After one success, a corrupted image is accepted until another keyed
row changes. A fresh gate refuses the same store. A test comment calls the
omission deliberate, while the class comment and §16.34 promise that a tampered
floor re-verifies.

**Fix.** Include a digest over the sorted image keys and values. If reading the
images costs too much, limit the cache to one slot instead. Either way, make the
comments and the record match.

### V-7. Diagnostic polls run the full probe

`peek` never stores a result, so it re-probes unless the duty path has already
cached one. On a node with a key but `pos.dutyEnabled=false` (the split-node
setup) the duty path never does. Five polls ran five full probes.
`getValidatorKey` is in neither API-key command list in
`BaseDispatcherController`, so a remote caller may be able to trigger this.

**Fix.** Have the diagnostic return the last enforced decision with its slot, and
"not evaluated" when there is none. An HTTP request should never start a probe.

### V-8. Probe cost at the epoch's first slot

The first evaluation of each epoch runs two folds, selection, the Casper reads
and GHOST before the slot's own work. `selectionValidators` runs in both the gate
(`:654`) and the installed probe (`:773`), and the builder and duty threads can
probe at the same time.

**Fix.** Remove the duplicate call, and let one thread probe while the other
waits for its result. Measure probe time on a long-chain store before doing more.

## Work order

1. **Correct the records (V-4).** Reopen M-1 and mark the M-series "in review".
2. **Cache and attribution (V-1, V-2, V-6).** Contained in the gate and the two
   catch blocks.
3. **Role split (V-3), then V-8.** The split changes what the probe runs.
4. **Diagnostic (V-7).** Uses the decision published in step 2.
5. **Verification and evidence**, then commit and record hashes (closes V-4).
6. **M-7 experiment (V-5).** Independent of 1 to 5 and can run in parallel. Stop
   for the operator's decision afterwards.

Steps 1 to 5 change validator eligibility, diagnostics and logs only. They must
not change block acceptance, genesis rules, fold format or storage schema.

## Acceptance

- The five tests in Appendix A pass, and the existing 40 gate tests still pass
  except where a test asserts behaviour this plan changes
  (`ghostHeadReadDeferralIsToleratedByTheGate` replaces the V-3-era GHOST
  refusal expectation). List each changed test.
- New tests: a failed probe runs at most once per slot; an in-epoch tip change
  re-probes; an attestation-only deferral still allows proposing; a failure in
  `proposeBeaconBlock` leaves the gate state unchanged.
- An imported floor with an unproven fold is still refused for every role, with
  zero store writes.
- Full verification with PostgreSQL:

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
git diff --check
```

## Out of scope

- No production deployment, image push, chain reset or re-cut.
- C1 / Option A (authenticated stake history below an imported floor) stays open
  and unapproved. Do not run a snapshot-imported node as a validator.

## Appendix A. Reproduction

Run on 2027-01-01 in a scratch copy of the working tree: these five tests were
added to `ImportedFloorValidatorGateTest`. Result: 45 run, 5 failed (exactly
these), 40 existing tests passed. The repository's tests were not modified. The
full `mvn verify` was not run for this review.

| Test | Finding | Failure |
|---|---|---|
| `reproTransientTipMissLastsOneEvaluation` | V-1 | still refused after the tip is readable |
| `reproNoFloorNodeNeverPublishesFloorRefusal` | V-2 | 3 refusals, expected 0 |
| `reproGhostFailureToleratedByAttestDoesNotStopLocalFloorNode` | V-3 | refused: `executeGhost deferred` |
| `reproTamperedMembershipImageReVerifies` | V-6 | cached gate allows, fresh gate refuses |
| `reproPeekReusesProbeWithinASlot` | V-7 | 5 probes, expected 1 |

The last test shows the cost only. With the V-7 fix, replace it with one that
expects zero probes from a diagnostic read.

```java
    @Test
    void reproTransientTipMissLastsOneEvaluation() throws Exception {
        LiveFixture live = provenLocalLiveFixture(201, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        SlotService ss = slotServiceOf(duty);
        when(ss.confirmedTipBlock(any())).thenReturn(null).thenReturn(live.tipBlock());
        ImportedFloorValidatorGate gate = duty.validatorGate();
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).refused());
        ImportedFloorValidatorGate.Decision d = gate.evaluate(live.f().store(), SLOTS, null, slot + 1);
        assertTrue(d.allowed(), "store healthy again: " + d.reason());
    }

    @Test
    void reproNoFloorNodeNeverPublishesFloorRefusal() throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params(), hash(202), CL, EPOCH, SLOT).seed();
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        ValidatorDutyService duty = dutyOverLive(f.store(), 100L, null);
        when(slotServiceOf(duty).selectProposer(anyLong(), any()))
                .thenThrow(new java.io.IOException("connection reset"));
        for (int i = 0; i < 3; i++) {
            try { duty.performDuty(); } catch (Exception expected) { }
        }
        ImportedFloorValidatorGate gate = duty.validatorGate();
        assertEquals(0L, gate.refusalCount(), gate.lastDecision() + " state=" + gate.lastLoggedState());
    }

    @Test
    void reproGhostFailureToleratedByAttestDoesNotStopLocalFloorNode() throws Exception {
        LiveFixture live = provenLocalLiveFixture(203, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        GhostService ghost = mock(GhostService.class);
        when(ghost.getDagRoot(any())).thenReturn(hash(5));
        when(ghost.executeGhost(any(), any())).thenThrow(new TransientCheckException("ghost deferred"));
        set(duty, "ghostService", ghost);
        ImportedFloorValidatorGate.Decision d = duty.validatorGate()
                .evaluate(live.f().store(), SLOTS, null, slot);
        assertTrue(d.allowed(), d.reason());
    }

    @Test
    void reproTamperedMembershipImageReVerifies() throws Exception {
        LiveFixture live = provenLocalLiveFixture(204, EPOCH);
        long slot = EPOCH * SLOTS;
        ImportedFloorValidatorGate gate = gate();
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).allowed());
        String key = live.f().pos.keySet().stream()
                .filter(k -> k.startsWith("snapfloor/mtree_")).findFirst().orElseThrow();
        live.f().pos.put(key, new byte[] {1, 2, 3});
        assertTrue(gate().evaluate(live.f().store(), SLOTS, null, slot).refused(), "fresh gate control");
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).refused(), "memoised gate");
    }

    @Test
    void reproPeekReusesProbeWithinASlot() throws Exception {
        LiveFixture live = provenLocalLiveFixture(205, EPOCH);
        long slot = EPOCH * SLOTS;
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate().setReadProbe((st, sl, spe, era) -> { probes[0]++; return null; });
        for (int i = 0; i < 5; i++) gate.peek(live.f().store(), SLOTS, null, slot);
        assertEquals(1, probes[0], "full probes for 5 polls");
    }
```
