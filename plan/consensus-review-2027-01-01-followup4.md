# Consensus reset snapshot history: fourth follow-up review and fix plan Z-1 to Z-6, 2027-01-01

**Status: partially implemented in the working tree (not committed): Z-2, Z-4,
Z-5, Z-1 part 1 and the Z-6 records/tests. Z-1 part 2, Z-3 and M-7 remain open
for the operator's decision.**

Updated after a second pass on the same commit (`5779d5874`). It confirmed Z-1 with
the real deposit queue and raised Z-3 to High.

Scope: the X and Y fixes in `237a8f808`, their records in `5779d5874`, and the
open writer question from Y-1 step 4. Previous plan:
`plan/consensus-review-2027-01-01-followup3.md`. This is not a re-review of the
whole snapshot/import code.

## Verdict

Y-1 to Y-4 are fixed as described, and the recorded full `mvn verify` passed. I
found no path that lets an unproven imported floor sign. Nodes with no floor and no
snapshot authority key, which is the default, are not affected by any finding here.

Following up the writer question found a new snapshot defect (Z-1): a deposit that
is applied late disappears from the snapshot without any error. **Do not enable
`snapshot.localFloorAdvanceEnabled` or the snapshot authority key until Z-1
and Z-3 are decided.** Local floor advance is off by default, and `helper/prod/l0-reset.md`
keeps the snapshot runtime off for now.

## Findings

"Reproduced" means a test asserting the correct behaviour fails on `5779d5874`
(Appendix A).

| # | Severity | Finding | Evidence |
|---|---|---|---|
| Z-1 | High once snapshots are on | A deposit applied after a floor is built is silently dropped from snapshots, and the commitment changes | Reproduced on PostgreSQL; the real queue was run separately |
| Z-2 | Medium | While one probe runs, every 100 ms builder tick holds another database connection | Reproduced: 20 ticks, 20 open stores |
| Z-3 | High for floor nodes | The floor check grows with state size and takes longer than a slot at about 90,000 rows | Measured up to 32,000 rows, then extrapolated |
| Z-4 | Medium | Duty ticks inside the retry gap still run the full probe every time | Reproduced: 5 ticks, 5 probes |
| Z-5 | Low | The builder re-proves its reads if another role advanced the tip twice | Reproduced |
| Z-6 | Low | Records and one test claim more, or less, than they show | Code reading, one PostgreSQL test |

### Z-1. Late-applied deposits vanish from the snapshot

A confirmed deposit is written in two steps:

1. `applyConfirmed` writes `stakeconf` and `stakeact` with the confirming beacon.
2. `applyTransition` writes the `stake_bonds` and `stake_deposits` rows. If the
   epoch's join limit is used up, this step is queued (`postx/p_...`) for later.

If a floor is built between the two, its image has no bond or deposit row. Once the
deposit is applied, those rows belong to a block below the floor but are missing
from its image. `FloorView.check` treats that as "exclude", not "defer".

Same source database, snapshot at 4712:

| Floor used | `stake_bonds` | `stake_deposits` | Deferred | Commitment |
|---|---:|---:|---|---|
| None | 2 | 1 | None | `b834df83...` |
| Floor at 4704, built after the deposit was applied | 2 | 1 | None | `b834df83...` |
| Floor at 4704, built before it was applied | **1** | **0** | **None** | `8d4f10db...` |

Consequences:

- An importer never receives the validator's bond or deposit.
- `ServiceBaseCheck` compares a beacon's snapshot commitment with the local one
  when the authority key is configured. Nodes whose floors were built at different
  times can then disagree about the same beacon.
- No floor is needed for a mismatch. The commitment at 4704 itself also differed
  before and after the deposit was applied (`efb80a6e...`, `2985e59d...`), again
  with nothing deferred.

**How likely.** The limit is 4 joins per epoch at any realistic validator count. The
queue is retried once per confirmed beacon, and each retry moves a deposit to the
next epoch's allowance, so it drains 4 per beacon. A floor waits for finality, about
two epochs, or 16 beacons at 8 slots per epoch.

I ran the real queue through `PosTransitionService` on PostgreSQL with 80 joins
confirmed by one beacon:

| Beacons after confirmation | 0 | 8 | 16 | 18 | 19 |
|---|---:|---:|---:|---:|---:|
| Deposits still waiting | 76 | 44 | 12 | 4 | 0 |

All 80 `stakeconf` rows existed from the start. So more than 68 joins confirmed
together are enough at 8 slots per epoch, or sooner if earlier joins are still
queued. That is a mass join, not normal traffic.

The commitment test was repeated with the queue's own rows (`p_` while waiting, `x_`
and `b_` once applied). Still nothing is deferred, and the two `postx` rows are
dropped as well. The queue run and the snapshot run are separate tests; no single
test covers both yet.

**Fix.** Two parts; the second needs approval.
1. Do not build or advance a local floor while a `postx/p_...` row names a block at
   or below the checkpoint. This changes only when a floor is built.
2. Make snapshot computation **defer** in the same situation, and also when the
   floor image has a deposit's `stakeconf` row but not its bond. This covers floors
   that already exist. It changes when a commitment is available, so beacon
   validation waits while such a queue exists.

Do not turn every "missing from the image" result into a deferral. Some rows are
excluded that way on purpose.

**Decision for the operator.** Part 2 affects commitment validation. Approve it
before the snapshot authority key is configured on any chain. If it is already
configured on a running chain, this is a consensus change and needs a new genesis.

### Z-2. Builder ticks pile up behind a slow probe

`microBatch` is `@Async` every 100 ms. `currentBlockBuilderGate` opens a store and
then waits on `probeLock`. Until the first probe finishes, nothing is cached and no
failure is recorded, so each new tick does the same.

The L0 pool defaults to 50 connections (`HIKARI_MAX_POOL`). At the 5.3 s in Z-3
that is about 53 waiting ticks, enough to use up the pool and block the duty thread
and API. At 0.64 s it is about 7. None of the executor beans is named
`taskExecutor`, so by my reading Spring falls back to an unbounded executor for
`@Async`.

This needs a floor, pending transactions and an unproven tip, which occurs at least
once per epoch. It predates the Y fixes.

**Fix.** Allow one builder evaluation at a time. Other ticks answer "no,
retryable" before opening a store.

### Z-3. The floor check can take longer than a slot

I repeated the Y-5 PostgreSQL test with a new gate each round, on an otherwise idle
machine:

| Round | Floor check alone | First PROPOSE | First BUILD |
|---|---:|---:|---:|
| 1 | 1.85 s | 6.43 s | 1.96 s |
| 2 | 1.65 s | 5.34 s | 1.85 s |
| 3 | 1.59 s | 5.38 s | 1.85 s |
| 4 | 1.61 s | 5.28 s | 1.85 s |

So it is not a cold-start effect. The Y-5 record calls this "the same order of
magnitude" as W-4 (0.64 to 0.79 s). It is about 7 to 8 times slower. Stack sampling
shows two causes.

**Rebuilding the floor's hash tree.** `SnapshotFloorVerifier.verifyImage` recomputes
every module root from its rows, through 256 tree levels per row. Timing
`StateTree.rootFromKeyMaterialsAndValueHashes` alone:

| Rows | Time |
|---:|---:|
| 4,000 | 0.52 s |
| 8,000 | 1.10 s |
| 16,000 | 2.18 s |
| 32,000 | 4.28 s |

That is about 0.135 ms per row. If that holds, about 90,000 rows fill a 12 s slot. The code allows
8 million rows per module, which would be about 18 minutes. The result is cached
only until the floor changes, and local floor advance changes it as epochs finalize.
A node with enough state would therefore miss duties after every floor advance.

**One query per beacon.** `AncestryFold.walkFacts` and
`SlotService.canonicalSeatCopies` read one `pos_state` row per beacon, about 1,000
steps at a time. The Y-5 fixture removes the folds above the floor, so this part is
close to the worst case.

Cached checks also read and hash every membership image again
(`membershipImagesDigest`), on each duty and builder evaluation. This took 13 to
27 ms in the Y-5 run and, by code reading, also grows with state size.

**Fix.**
1. Verify a new floor in the background, and keep using the previous verified floor
   until that finishes. Refuse duty only when there is no verified floor at all.
   Duty must never start this check itself.
2. Replace the per-tick digest of all images with a cheap change check. Keep V-6's
   guarantee that a changed image is detected, for example with a full digest in the
   background.
3. Batch the per-beacon reads. Measure first on a production-shaped chain.
4. Correct the Y-5 record.

Item 1 changes when a floor node may sign, so it must be reviewed for safety before
it is implemented. In particular, an imported floor must never sign on an unverified
result.

### Z-4. The duty path still repeats the full probe

Y-2 limited the builder. `performDuty` only limits the **count**: inside the 3 s gap
it still runs, fails, and clears every cache, so the next tick starts from nothing.
Five ticks ran five full probes. `SlotTickService` then backs off for 10 ticks, so
later retries in that slot are usually lost. Clearing the caches also makes the
builder probe again.

**Fix.** Check `enforcedReadRetries` at the start of `performDuty`, as the builder
does, and return quietly while delayed so the tick is not counted as a failure. The
check must cover only the role that failed: a failed attestation read must not
block proposing, and a retry must never propose twice. Nodes without a floor must
not change.

### Z-5. Builder proof reuse misses one case

On a new tip, the gate compares the role's last result with the **shared** proven
tip. If PROPOSE advanced that tip and BUILD runs first on the next one, BUILD does
not match and reads again (about 1.9 s in Z-3), although its own proven tip is an
ancestor. This is safe, only slower.

**Fix.** After extending the shared fold, also try `roleProvenFold(role)`, as the
other branch already does.

### Z-6. Records and tests

- **Y-1 step 4 can be closed for `stakeconf`.** A late inactivity leak does not
  drop rows silently: it also marks the original bond as burned, which no longer
  matches the floor image, so export refuses with
  `stake_bonds:owner-below-floor-value-mismatch` (PostgreSQL test, simulated leak
  rows). Queued deposits do not write `stakeconf` late. I found no remaining writer
  that causes the silent zero-validator import.
- After such a leak, the node would probably refuse every later snapshot and floor
  advance too. Document how to recover, or hold the floor while `leak/pending_`
  rows exist, as in Z-1 part 1.
- `slotChangeDoesNotReturnThePreviousSlotsBuilderAnswer` calls the gate one tick at
  a time. The old, racy code would pass it too. The fix is right; the test does not
  prove it.
- The X and Y plans still say "open. Nothing in this plan is implemented".

## M-7

Evidence now supports the small scope: keep deferring, and document that a follower
importing a deposit below the window stalls visibly. No change to block acceptance
is needed for it. This remains the operator's decision.

## Work order

1. **Z-2 and Z-4** together, since both concern who may start a probe.
2. **Z-5**, one branch.
3. **Z-1 part 1**, including `leak/pending_` rows.
4. **Z-3** items 2 to 4, and **Z-6** records.
5. **Full verification**, commit, then record hashes.
6. **Stop** for the operator: Z-1 part 2, Z-3 item 1 and M-7.

Steps 1 to 4 must not change block acceptance, export rules, genesis rules, fold
format or schema.

## Acceptance

- The Z-2, Z-4 and Z-5 tests in Appendix A pass, and the 72 existing gate tests
  still pass.
- New test: a local floor is not built while a queued deposit or leak names a block
  at or below its checkpoint, and is built once the queue is empty.
- New test: one test that drives the real queue, builds a floor while deposits are
  waiting, and checks the snapshot.
- New test: duty stays available while a large new floor is being verified.
- The Z-1 commitment test passes only after part 2. Until then, do not commit it as
  a failing test.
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

- Scratch copies of `5779d5874`. `ImportedFloorValidatorGateTest` plus Appendix A:
  75 tests, 3 failures, all from Appendix A. The 72 existing tests passed.
- PostgreSQL, separate test databases, since removed: Z-1 failed as shown, the
  late-leak test passed, and the timing test ran four rounds.
- Second pass: the real queue test passed and gave the counts above; the Z-1 test
  with queue rows failed the same way; stack sampling ran beside other tests, so only
  its proportions were used. The hash-tree timing is a single run per size.
- `helper/check-layer-deps.sh`: OK.
- Not run for this review: `mvn verify`, the other PostgreSQL tests, and
  `layer0-server` tests. The suggested fixes have not been tried.

## Appendix A. Reproduction tests

Add to `ImportedFloorValidatorGateTest` (Z-2, Z-4 and Z-5):

```java
    // ---- Z-series reproductions ----

    @Test
    void z2OverlappingBuilderTicksDoNotEachHoldAStoreDuringOneProbe() throws Exception {
        LiveFixture live = provenLocalLiveFixture(271, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        var opened = new java.util.concurrent.atomic.AtomicInteger();
        StoreService stores = mock(StoreService.class);
        when(stores.getStore()).thenAnswer(inv -> {
            opened.incrementAndGet();
            return live.f().store();
        });
        set(duty, "storeService", stores);
        var inProbe = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) -> {
            inProbe.countDown();
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        java.util.List<Thread> ticks = new java.util.ArrayList<>();
        Thread first = new Thread(duty::currentBlockBuilderGate);
        first.start();
        ticks.add(first);
        assertTrue(inProbe.await(20, java.util.concurrent.TimeUnit.SECONDS));
        for (int i = 0; i < 19; i++) {
            Thread t = new Thread(duty::currentBlockBuilderGate);
            t.start();
            ticks.add(t);
        }
        Thread.sleep(1500);
        int whileProbing = opened.get();
        release.countDown();
        for (Thread t : ticks) {
            t.join(20_000);
        }
        assertTrue(whileProbing <= 2,
                "20 ticks during one slow probe hold " + whileProbing + " open stores");
    }

    @Test
    void z4DutyTicksInsideTheRetryGapDoNotRepeatTheFullProbe() throws Exception {
        LiveFixture live = provenLocalLiveFixture(272, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        duty.setClockMillis(() -> 0L);
        duty.validatorGate().setClockMillis(() -> 0L);
        int[] probes = new int[1];
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return null;
        });
        when(slotServiceOf(duty).selectProposer(anyLong(), any()))
                .thenThrow(new TransientCheckException("proposer read deferred"));
        for (int i = 0; i < 5; i++) {
            assertThrows(TransientCheckException.class, duty::performDuty);
        }
        assertEquals(1, probes[0], "5 duty ticks inside one retry gap ran full probes");
    }

    @Test
    void z5BuildReusesItsProofWhenAnotherRoleAdvancedTheFoldTwice() throws Exception {
        LiveFixture live = provenLocalLiveFixture(273, EPOCH);
        long slot = EPOCH * SLOTS;
        Block child = xExtend(live, hash(673));
        long cl = EPOCH * SLOTS;
        live.f().seedRewardChain(hash(674), cl + 2, child.getHash());
        seedBranchFact(live.f(), hash(674), cl + 2, child.getHash());
        Block grandchild = seedTipBeacon(live.f(), hash(674), cl + 2, EPOCH - 1L, child.getHash());
        Block[] tip = { live.tipBlock() };
        int[] build = new int[1];
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> {
                    if (role == ImportedFloorValidatorGate.DutyRole.BUILD) {
                        build[0]++;
                    }
                    return null;
                });
        var propose = ImportedFloorValidatorGate.DutyRole.PROPOSE;
        var builder = ImportedFloorValidatorGate.DutyRole.BUILD;
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot, propose).allowed());
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot, builder).allowed());
        tip[0] = child;
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot, propose).allowed());
        tip[0] = grandchild;
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot, builder).allowed());
        assertEquals(1, build[0], "BUILD's own proven tip is an ancestor of the new tip");
    }
```

Add to `SnapshotSyncDbTest`. `z1...` fails today; `z6LateLeak...` passes:

```java
    private String z1Tags(SnapshotComputation.Result r) {
        TreeMap<String, Integer> tags = new TreeMap<>();
        for (List<StateTree.Leaf> leaves : r.moduleLeaves().values()) {
            for (StateTree.Leaf leaf : leaves) {
                String tag = SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial()).domainTag();
                if (tag.contains("stake") || tag.contains("postx")) {
                    tags.merge(tag, 1, Integer::sum);
                }
            }
        }
        return tags.toString();
    }

    private SnapshotComputation.Result z1Compute(String label, long cl) throws Exception {
        try {
            SnapshotComputation.Result r = computeSourceSnapshotAt(beads.get(cl),
                    SnapshotFloor.FLOOR_SOURCE_LOCAL);
            System.out.println("Z-1 " + label + " commitment="
                    + Utils.HEX.encode(r.body().body().snapshotCommitment()).substring(0, 16)
                    + " deferred=" + r.collected().deferred() + " rows=" + z1Tags(r));
            return r;
        } catch (TransientCheckException e) {
            System.out.println("Z-1 " + label + " threw " + e.getMessage());
            return null;
        }
    }

    @Test
    void z1DepositAppliedAfterTheFloorKeepsTheSameSnapshotCommitment() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        // Confirming batch: applyConfirmed records stakeconf/stakeact; the join
        // limit defers applyTransition, so no bond or deposit row exists yet.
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
        SnapshotComputation.Result early = z1Compute("floor-before-apply", BELOW_WINDOW_EARLIER_FLOOR_CL);
        // The deferred transition is applied: bond and deposit rows appear.
        seedBelowWindowDeposit();
        sourceStore.deletePosState(PosTransitionService.SERVICE, "p_" + pair);
        byte[] marker = "BLOCKTYPE_STAKE|2".getBytes(StandardCharsets.UTF_8);
        sourceStore.savePosState(PosTransitionService.SERVICE,
                "x_" + belowWindowStakeBlock.getHash(), marker);
        sourceStore.savePosState(PosTransitionService.SERVICE, "b_" + pair, marker);
        SnapshotComputation.Result complete = z1Compute("floor-after-apply", BELOW_WINDOW_EARLIER_FLOOR_CL);
        SnapshotComputation.Result none = z1Compute("C-no-floor", BELOW_WINDOW_CHECKPOINT_CL);
        new SnapfloorCoreJournal(sourceStore).writeCompletion(complete.floorBundle().completion());
        SnapshotComputation.Result control = z1Compute("C-complete-floor", BELOW_WINDOW_CHECKPOINT_CL);
        // Test only: a store refuses a second floor at the same chainlength.
        sourceStore.deletePosState(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY);
        new SnapfloorCoreJournal(sourceStore).writeCompletion(early.floorBundle().completion());
        SnapshotComputation.Result late = z1Compute("C-early-floor", BELOW_WINDOW_CHECKPOINT_CL);
        assertArrayEquals(none.body().body().snapshotCommitment(),
                control.body().body().snapshotCommitment(), "control: a complete floor changes nothing");
        assertTrue(late == null || Arrays.equals(none.body().body().snapshotCommitment(),
                late.body().body().snapshotCommitment()),
                "a deposit applied after the floor must be exported or refused, not dropped");
    }

    @Test
    void z6LateLeakBelowTheFloorIsRefusedNotDroppedOnExport() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        seedBelowWindowDeposit();
        checkpoint = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        SnapshotComputation.Result floor = computeSourceSnapshotAt(checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertTrue(floor.collected().deferred().isEmpty());
        new SnapfloorCoreJournal(sourceStore).writeCompletion(floor.floorBundle().completion());

        // The rows applyLeakBondSwap writes, for a boundary at 4696 (leak epoch
        // 586) that is applied only after the floor at 4704 was built.
        long boundaryCl = 4696L;
        long leakEpoch = boundaryCl / SLOTS - 1L;
        Block boundary = beads.get(boundaryCl);
        Sha256Hash stake = belowWindowStakeBlock.getHash();
        Sha256Hash stakeTx = belowWindowStakeBlock.getTransactions().get(0).getHash();
        sourceStore.markStakeBondBurned(stake, stakeTx, 0, boundaryCl, boundary.getHash());
        sourceStore.saveStakeBond(new StakeBond(boundary.getHash(),
                CasperService.leakMintTxHash(leakEpoch, VALIDATOR_KEY.publicKey()),
                CasperService.LEAK_MINT_OUTPUT_INDEX, VALIDATOR_KEY.publicKey(),
                StakeService.MIN_STAKE.subtract(BigInteger.ONE), 0L));
        String key = boundary.getHash() + ":" + boundary.getHash();
        sourceStore.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, key,
                Long.toString(boundaryCl).getBytes(StandardCharsets.UTF_8));
        sourceStore.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, key,
                "0".getBytes(StandardCharsets.UTF_8));

        checkpoint = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        String outcome;
        boolean refused;
        try {
            sourceResult = computeSourceSnapshotAt(checkpoint, snapshotFloorSource);
            refused = !sourceResult.collected().deferred().isEmpty();
            outcome = "deferred=" + sourceResult.collected().deferred() + " mintConfExported="
                    + exportedPosStateRow(StakeService.STAKE_CONFIRMATION_SERVICE, key);
        } catch (TransientCheckException e) {
            refused = true;
            outcome = "threw " + e.getMessage();
        }
        System.out.println("Z-6 " + outcome);
        assertTrue(refused, outcome);
    }
```

Add to `ChurnReplayEquivalenceDbTest` (Z-1, real queue; prints the counts):

```java
    @Test
    public void z1RealQueueHoldsDepositsPastTheFinalityLag() throws Exception {
        final int joins = Integer.getInteger("z1.joins", 80);
        long slots = 8L;
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block parent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        put(parent, 64);
        List<Block> stakes = new ArrayList<>();
        List<Sha256Hash> hashes = new ArrayList<>();
        for (int i = 0; i < joins; i++) {
            Block stake = stakeBlock(parent, PQKey.createNew(), 65L);
            stakes.add(stake);
            hashes.add(stake.getHash());
        }
        Block confirming = beacon(parent, parent.getHash(), 65L, new HashSet<>(hashes));
        put(confirming, 65);
        store.updateBlockEvaluationConfirmedBatch(hashes,
                java.util.Collections.nCopies(joins, 65L),
                java.util.Collections.nCopies(joins, confirming.getHash()));
        List<BlockWrap> wraps = new ArrayList<>();
        for (Block b : stakes) {
            wraps.add(wrap(b));
        }
        PosTransitionService.applyConfirmed(stakeService, wraps, 65L / slots, slots, -1L,
                confirming, store);
        StringBuilder out = new StringBuilder("Q joins=" + joins + " waiting at beacon +0:" + waiting());
        int conf = store.getPosStateByServicePrefix(StakeService.STAKE_CONFIRMATION_SERVICE, "").size();
        Block prev = confirming;
        long afterLag = -1;
        for (int i = 1; i <= 24; i++) {
            Block next = beacon(prev, prev.getHash(), 65L + i, Set.of());
            put(next, 65L + i);
            PosTransitionService.applyConfirmed(stakeService, List.of(), (65L + i) / slots, slots, -1L,
                    next, store);
            long w = waiting();
            if (i == 16) {
                afterLag = w;
            }
            out.append(" +" + i + ":" + w);
            prev = next;
        }
        System.out.println(out + " stakeconfRowsAtConfirm=" + conf);
        assertTrue(afterLag >= 0);
    }

    private long waiting() throws Exception {
        return store.getPosStateByServicePrefix(PosTransitionService.SERVICE,
                PosTransitionService.PENDING_PREFIX).size();
    }
```
