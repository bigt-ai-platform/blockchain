package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorFixture;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * CR-1/CR-4/CR-5/CR-6/CR-7/CR-8 (plan §16.30 - §16.32), F-1/F-2 and the
 * M-series fixes (§16.34): a snapshot-imported floor node must not propose,
 * attest or build blocks until its own chain is at least the deepest consensus
 * lookback above the floor AND the gated live reads are proven complete at the
 * slot the duty would act on. A verified local floor must be proven live too
 * (M-4). The refusal is observable (deterministic reason, per-node counter,
 * state-change log), the diagnostic is pure and does not populate a memo
 * (M-5), the baseline verification is memoised per unchanged floor (M-6) and a
 * deferral in any enforced duty read refuses naming that call (M-3). A node
 * without a persisted floor, without the capability, or with a proven live
 * local floor is allowed unchanged; a raw floor flag is never trusted.
 */
class ImportedFloorValidatorGateTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;
    private static final long EPOCH = CL / SLOTS;
    private static final long SLOT = CL * SLOTS;
    private static final long DELAY_EPOCHS = ImportedFloorValidatorGate.requiredLookbackEpochs(SLOTS);
    private static final long REQUIRED_EPOCH = EPOCH + DELAY_EPOCHS;

    private static TestParams params() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 31 + i + 1);
        }
        return Sha256Hash.wrap(out);
    }

    private static ImportedFloorValidatorGate gate() {
        return new ImportedFloorValidatorGate();
    }

    /** Snapshot-imported verified floor, chain tip at genesis (young). */
    private static VerifiedFloorFixture snapshotFixture(NetworkParameters params, int seed)
            throws Exception {
        long slots = params.getSlotsPerEpoch();
        return VerifiedFloorFixture.snapshot(params, hash(seed), CL, CL / slots, CL * slots).seed();
    }

    private static VerifiedFloorFixture snapshotFixture(int seed) throws Exception {
        return snapshotFixture(params(), seed);
    }

    /** Same snapshot floor with the chain tip advanced to {@code chainEpoch}. */
    private static VerifiedFloorFixture snapshotFixtureAt(NetworkParameters params, int seed,
            long chainEpoch) throws Exception {
        VerifiedFloorFixture f = snapshotFixture(params, seed);
        f.seedRewardChain(hash(seed + 100), chainEpoch * params.getSlotsPerEpoch(), null);
        return f;
    }

    private static VerifiedFloorFixture snapshotFixtureAt(int seed, long chainEpoch)
            throws Exception {
        return snapshotFixtureAt(params(), seed, chainEpoch);
    }

    /**
     * CR-5: same snapshot floor with a proven cumulative ({@code V|2} +
     * {@code G|1}) live checkpoint at the confirmed tip, so the live fold the
     * duty path reads is complete. The confirmed tip is also a stored beacon
     * whose slot epoch is one below the evaluated slot epoch, so the selection
     * path resolves its boundary beacon to that same tip (one proven fold
     * covers the confirmed-tip walk and the boundary-anchored walk).
     */
    private static LiveFixture provenLiveFixture(int seed, long chainEpoch) throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(seed, chainEpoch);
        Sha256Hash tip = hash(seed + 100);
        seedLiveFold(f, tip, chainEpoch * SLOTS, chainEpoch, "V|2\n");
        Block tipBlock = seedTipBeacon(f, tip, chainEpoch * SLOTS, chainEpoch - 1L, null);
        return new LiveFixture(f, tipBlock);
    }

    private static VerifiedFloorFixture provenLiveFoldAt(int seed, long chainEpoch) throws Exception {
        return provenLiveFixture(seed, chainEpoch).f();
    }

    /** Verified local floor with the same proven live fold and stored tip beacon. */
    private static LiveFixture provenLocalLiveFixture(int seed, long chainEpoch) throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(seed), CL, EPOCH, SLOT).seed();
        Sha256Hash tip = hash(seed + 100);
        f.seedRewardChain(tip, chainEpoch * SLOTS, null);
        seedLiveFold(f, tip, chainEpoch * SLOTS, chainEpoch, "V|2\n");
        Block tipBlock = seedTipBeacon(f, tip, chainEpoch * SLOTS, chainEpoch - 1L, null);
        return new LiveFixture(f, tipBlock);
    }

    private record LiveFixture(VerifiedFloorFixture f, Block tipBlock) {
    }

    /**
     * A legacy/unproven fold at the same tip: the live walk must ignore it and
     * still defer.
     */
    private static VerifiedFloorFixture unprovenLiveFoldAt(int seed, long chainEpoch)
            throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(seed, chainEpoch);
        seedLiveFold(f, hash(seed + 100), chainEpoch * SLOTS, chainEpoch, "V|1\n");
        seedTipBeacon(f, hash(seed + 100), chainEpoch * SLOTS, chainEpoch - 1L, null);
        return f;
    }

    private static VerifiedFloorFixture seedLiveFold(VerifiedFloorFixture f, Sha256Hash checkpoint,
            long chainlength, long chainEpoch, String versionLine) {
        String fold = versionLine
                + "H|" + Utils.HEX.encode(checkpoint.getBytes()) + "|" + chainlength
                + "|" + chainEpoch + "|" + chainEpoch + "|1\n"
                + "G|1\n";
        f.pos.put("ancckpt/fold_" + Utils.HEX.encode(checkpoint.getBytes()),
                fold.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    /**
     * Seeds a stored beacon block carrying the reward position and the slot data
     * the selection boundary walk reads. {@code prevRewardHash} is the reward
     * ancestry link, i.e. the beacon the boundary walk steps to.
     */
    private static Block seedTipBeacon(VerifiedFloorFixture f, Sha256Hash beacon,
            long chainlength, long slotEpoch, Sha256Hash prevRewardHash) throws Exception {
        TestParams params = params();
        Block block = mock(Block.class);
        when(block.getHash()).thenReturn(beacon);
        when(block.getBlockType()).thenReturn(BlockType.BLOCKTYPE_BEACON);
        RewardInfo reward = new RewardInfo(
                prevRewardHash == null ? Sha256Hash.ZERO_HASH : prevRewardHash,
                new java.util.HashSet<>(), chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(reward.toByteArray());
        SlotData slotData = new SlotData(slotEpoch * params.getSlotsPerEpoch(), slotEpoch, 0L,
                Sha256Hash.ZERO_HASH);
        java.util.List<Transaction> txs = new java.util.ArrayList<>();
        txs.add(rewardTx);
        txs.add(SlotDataCodec.toTransaction(params, slotData));
        when(block.getTransactions()).thenReturn(txs);
        when(f.store().get(beacon)).thenReturn(block);
        return block;
    }

    private static void seedBranchFact(VerifiedFloorFixture f, Sha256Hash hash, long chainlength,
            Sha256Hash prevReward) {
        String fact = "C|1\nR|" + chainlength + "|0|"
                + (prevReward == null ? "-" : prevReward) + "\n";
        f.pos.put("brfact/b_" + Utils.HEX.encode(hash.getBytes()),
                fact.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static long baselineVerifications(BlockStoreInterface store) {
        // V-6: the baseline memo key digests every snapfloor/mtree_ row by
        // listing the keys and reading each value with getPosState(), so
        // loadMembershipImages() remains the only values-prefix reader per
        // baseline verification.
        return org.mockito.Mockito.mockingDetails(store).getInvocations().stream()
                .filter(inv -> "getPosStateByServicePrefix".equals(inv.getMethod().getName())
                        && "snapfloor".equals(inv.getArgument(0))
                        && "mtree_".equals(inv.getArgument(1)))
                .count();
    }

    // ------------------------------------------------------------------
    // predicate: unchanged nodes are allowed
    // ------------------------------------------------------------------

    @Test
    void noSnapshotFloorCapabilityAllowsUnchanged() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString()))
                .thenThrow(new UnsupportedOperationException("no pos_state capability"));
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(store, SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(ImportedFloorValidatorGate.FLOOR_SOURCE_NONE, decision.floorSource());
        assertEquals(0L, gate.refusalCount());
        assertEquals(1L, gate.allowanceCount());
    }

    @Test
    void noPersistedFloorAllowsUnchanged() throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(51), CL, EPOCH, SLOT).seed();
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(ImportedFloorValidatorGate.FLOOR_SOURCE_NONE, decision.floorSource());
        assertEquals(0, f.writes, "the gate is a read-only check");
        assertEquals("ALLOW|no-floor", gate.lastLoggedState());
    }

    @Test
    void verifiedLocalFloorAllowsValidatorDutyWithCompleteHistory() throws Exception {
        // M-4: a local floor is allowed only with a proven live history at the
        // slot the duty would act on.
        LiveFixture live = provenLocalLiveFixture(50, EPOCH);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(live.f().store(), SLOTS,
                null, EPOCH * SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, decision.floorSource());
        assertEquals(EPOCH * SLOTS, decision.slot(), "the decision carries the duty slot");
        assertEquals(0, live.f().writes, "the gate is a read-only check");
        assertEquals("ALLOW|local-floor", gate.lastLoggedState());
    }

    // ------------------------------------------------------------------
    // predicate: snapshot-imported floors are refused until old enough AND
    // the live reads are proven complete at the duty slot
    // ------------------------------------------------------------------

    @Test
    void youngSnapshotFloorRefusesValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(10);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(EPOCH, decision.floorCheckpointEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(0L, decision.chainEpoch());
        assertTrue(decision.reason().contains("snapshot-imported floor epoch " + EPOCH),
                decision.reason());
        assertTrue(decision.reason().contains("required epoch " + REQUIRED_EPOCH),
                decision.reason());
        assertEquals(1L, gate.refusalCount());
        assertEquals(decision.reason(), gate.lastRefusalReason());
        assertNotNull(gate.lastDecision());
        assertTrue(gate.lastDecision().refused());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void snapshotFloorOneEpochShortOfTheDelayStillRefuses() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(11, REQUIRED_EPOCH - 1L);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertEquals(REQUIRED_EPOCH - 1L, decision.chainEpoch());
        assertTrue(decision.reason().contains("is 1 epochs short"), decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void snapshotFloorAtTheWithdrawalDelayStillRefusesWithoutProvenLiveFold() throws Exception {
        // CR-5: epoch arithmetic alone never opens the gate. The bare fixture
        // has no pre-floor bodies and no proven cumulative fold, so the live
        // read the duty path would perform still defers.
        VerifiedFloorFixture f = snapshotFixtureAt(12, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(REQUIRED_EPOCH, decision.chainEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(1L, gate.refusalCount());
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertFalse(decision.reason().contains("covers every consensus lookback"),
                "epoch age alone must not claim history coverage: " + decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void snapshotFloorAtTheDelayAllowsOnlyWithProvenLiveFold() throws Exception {
        VerifiedFloorFixture f = provenLiveFoldAt(30, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(REQUIRED_EPOCH, decision.chainEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(0L, gate.refusalCount());
        assertEquals(1L, gate.allowanceCount());
        assertTrue(decision.reason().contains("live history folds are proven complete"),
                decision.reason());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    @Test
    void snapshotFloorAtTheDelayStillDefersWhenOnlyAnUnprovenFoldExists() throws Exception {
        // CR-5/CR-2: a legacy V|1 fold is never usable for live consensus, so
        // the probe still defers instead of opening the gate.
        VerifiedFloorFixture f = unprovenLiveFoldAt(31, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void snapshotFloorRefusesWhenTheDutySlotIsUnknown() throws Exception {
        // M-2: the live-read probe must anchor on the slot the duty would act
        // on; without it the boundary-anchored read is unprovable.
        VerifiedFloorFixture f = provenLiveFoldAt(33, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("current slot is unavailable"),
                decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    // ------------------------------------------------------------------
    // M-2: the probe anchors on the slot-derived selection boundary, not on a
    // chain-epoch walk
    // ------------------------------------------------------------------

    @Test
    void slotAnchoredBoundaryAllowsWhenTheSlotEpochLeadsTheChainEpoch() throws Exception {
        // M-2: the duty read resolves its selection boundary with
        // RandaoService.boundaryHashForSnapshot at slot/slotsPerEpoch - 1. When
        // the wall-clock slot epoch leads the chain epoch (the normal case on a
        // young chain or after a stall) the chain-epoch walk the old probe used
        // points at a deeper beacon an imported floor cannot resolve.
        long chainEpoch = REQUIRED_EPOCH;
        long slotEpoch = REQUIRED_EPOCH + 400L;
        VerifiedFloorFixture f = snapshotFixtureAt(36, chainEpoch);
        Sha256Hash tip = hash(136);
        Sha256Hash boundary = hash(137);
        seedLiveFold(f, tip, chainEpoch * SLOTS, chainEpoch, "V|2\n");
        seedLiveFold(f, boundary, chainEpoch * SLOTS - SLOTS, chainEpoch - 1L, "V|2\n");
        seedTipBeacon(f, tip, chainEpoch * SLOTS, slotEpoch, boundary);
        seedTipBeacon(f, boundary, chainEpoch * SLOTS - SLOTS, slotEpoch - 1L, null);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                slotEpoch * SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertTrue(decision.reason().contains("live history folds are proven complete"),
                decision.reason());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    @Test
    void slotAnchoredBoundaryRefusesWhenThatFoldsHistoryIsUnproven() throws Exception {
        // M-2: the same slot-anchored boundary, whose own fold is not proven,
        // must refuse naming the selection boundary (a proven tip fold says
        // nothing about the read that actually runs).
        long chainEpoch = REQUIRED_EPOCH;
        long slotEpoch = REQUIRED_EPOCH + 400L;
        VerifiedFloorFixture f = snapshotFixtureAt(36, chainEpoch);
        Sha256Hash tip = hash(136);
        Sha256Hash boundary = hash(137);
        seedLiveFold(f, tip, chainEpoch * SLOTS, chainEpoch, "V|2\n");
        seedTipBeacon(f, tip, chainEpoch * SLOTS, slotEpoch, boundary);
        seedTipBeacon(f, boundary, chainEpoch * SLOTS - SLOTS, slotEpoch - 1L, null);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                slotEpoch * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertTrue(decision.reason().contains("selection boundary"), decision.reason());
        assertFalse(decision.reason().contains("folds are proven complete"),
                decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void provenTipFoldStillRefusesWhenTheSelectionBoundaryWalkDefers() throws Exception {
        // F-2: the duty path folds from the boundary beacon it resolves from the
        // confirmed tip, never from the tip itself. A proven cumulative fold at
        // the tip must not open the gate while the boundary-anchored walk still
        // descends into the imported floor.
        VerifiedFloorFixture f = snapshotFixtureAt(36, REQUIRED_EPOCH);
        Sha256Hash tip = hash(136);
        Sha256Hash boundary = hash(137);
        seedLiveFold(f, tip, REQUIRED_EPOCH * SLOTS, REQUIRED_EPOCH, "V|2\n");
        // The tip beacon's slot epoch matches the chain epoch, so the selection
        // boundary is the previous beacon, not the tip.
        seedTipBeacon(f, tip, REQUIRED_EPOCH * SLOTS, REQUIRED_EPOCH, boundary);
        // The boundary beacon is above the floor but its reward ancestry descends
        // straight into the snapshot-imported floor terminator.
        seedTipBeacon(f, boundary, REQUIRED_EPOCH * SLOTS - 8L, REQUIRED_EPOCH - 1L,
                f.checkpoint);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(REQUIRED_EPOCH, decision.chainEpoch());
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertTrue(decision.reason().contains("selection boundary"), decision.reason());
        assertTrue(decision.reason().contains("snapshot-imported floor has no live stake history"),
                "the probe must name the deferral the duty path would hit: "
                        + decision.reason());
        assertFalse(decision.reason().contains("folds are proven complete"),
                decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void provenTipFoldWithoutAStoredTipRefusesBecauseTheBoundaryIsUnprovable() throws Exception {
        // Fail-closed: with no stored tip block the selection boundary cannot be
        // resolved, so the boundary-anchored read is unproven.
        VerifiedFloorFixture f = snapshotFixtureAt(37, REQUIRED_EPOCH);
        seedLiveFold(f, hash(137), REQUIRED_EPOCH * SLOTS, REQUIRED_EPOCH, "V|2\n");
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("confirmed reward tip"),
                decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    // ------------------------------------------------------------------
    // M-3: a deferral in any enforced duty read refuses naming that call
    // ------------------------------------------------------------------

    @Test
    void deferralInSelectionValidatorsRefusesNamingThatCall() throws Exception {
        // M-3: both folds prove complete, but the gated read itself (the
        // active-set snapshot read behind selectionValidators) defers.
        VerifiedFloorFixture f = provenLiveFoldAt(81, REQUIRED_EPOCH);
        BlockStoreInterface store = f.store();
        when(store.getPosState(eq("posvalidators"), anyString()))
                .thenThrow(new TransientCheckException("validators row is unreadable"));
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(store, SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertTrue(decision.reason().contains("selectionValidators"),
                "the refusal must name the failing read: " + decision.reason());
        assertTrue(decision.reason().contains("validators row is unreadable"),
                decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void deferralInGetEffectiveStakeRefusesNamingThatCall() throws Exception {
        // M-3/V-3: the ATTEST role's stake read defers while both ancestry
        // folds prove complete; the PROPOSE role does not read stake.
        LiveFixture live = provenLiveFixture(82, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        StakeService stakeService = mock(StakeService.class);
        when(stakeService.getEffectiveStake(any(), any()))
                .thenThrow(new TransientCheckException("stake history below the floor"));
        set(duty, "stakeService", stakeService);

        ImportedFloorValidatorGate gate = duty.validatorGate();
        ImportedFloorValidatorGate.Decision propose = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(propose.allowed(), propose.reason());

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.ATTEST);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(gate.lastDecision().refused(), gate.lastDecision().toString());
        assertTrue(gate.lastRefusalReason().contains("live history"),
                gate.lastRefusalReason());
        assertTrue(gate.lastRefusalReason().contains("getEffectiveStake"),
                "the refusal must name the failing read: " + gate.lastRefusalReason());
        assertEquals(1L, gate.refusalCount());
        assertEquals(1L, gate.allowanceCount(), "the propose role was proven");
        assertEquals(0, live.f().writes, "the probe is read-only");
    }

    @Test
    void deferralInCasperAttestationReadRefusesNamingThatCall() throws Exception {
        // M-3/V-3: the ATTEST role's Casper read defers while both ancestry
        // folds prove complete.
        LiveFixture live = provenLiveFixture(83, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        CasperService casperService = mock(CasperService.class);
        when(casperService.getJustifiedCheckpoint(any()))
                .thenThrow(new TransientCheckException("justified checkpoint unreadable"));
        set(duty, "casperService", casperService);

        ImportedFloorValidatorGate gate = duty.validatorGate();
        ImportedFloorValidatorGate.Decision decision = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.ATTEST);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(gate.lastDecision().refused(), gate.lastDecision().toString());
        assertTrue(gate.lastRefusalReason().contains("getJustifiedCheckpoint"),
                "the refusal must name the failing read: " + gate.lastRefusalReason());
        assertEquals(0, live.f().writes, "the probe is read-only");
    }

    @Test
    void ghostHeadReadDeferralIsToleratedByTheGate() throws Exception {
        // V-3: GHOST reads are dropped from the probe; proposing and attesting
        // already handle a GHOST failure per slot, so it must not stop duty.
        LiveFixture live = provenLiveFixture(84, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        GhostService ghostService = mock(GhostService.class);
        when(ghostService.getDagRoot(any()))
                .thenThrow(new TransientCheckException("ghost root deferred at the floor"));
        when(ghostService.executeGhost(any(), any()))
                .thenThrow(new TransientCheckException("ghost deferred at the floor"));
        set(duty, "ghostService", ghostService);

        ImportedFloorValidatorGate gate = duty.validatorGate();
        ImportedFloorValidatorGate.Decision decision = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.ATTEST);

        assertTrue(decision.allowed(), decision.reason());
        assertFalse(decision.reason().contains("ghost"), decision.reason());
        assertEquals(0, live.f().writes, "the probe is read-only");
    }

    @Test
    void deferralAfterTheGateAllowedPublishesARefusalState() throws Exception {
        // M-3 (minimum reduction): the gate allowed duty, then an enforced read
        // deferred. The builder check must publish a refusal state instead of a
        // debug line, and the next evaluation must not reuse the allowed memo.
        LiveFixture live = provenLiveFixture(85, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        SlotService slotService = slotServiceOf(duty);
        when(slotService.selectProposer(anyLong(), any()))
                .thenReturn(0L)
                .thenThrow(new TransientCheckException("proposer seed is unreadable"));

        assertFalse(duty.isCurrentBlockBuilder(), "the deferred read must not build");

        ImportedFloorValidatorGate gate = duty.validatorGate();
        assertTrue(gate.lastDecision().refused(), gate.lastDecision().toString());
        assertTrue(gate.lastRefusalReason().contains("isCurrentBlockBuilder"),
                gate.lastRefusalReason());
        assertTrue(gate.lastRefusalReason().contains("enforced duty read"),
                gate.lastRefusalReason());
        assertTrue(gate.lastRefusalReason().contains("proposer seed is unreadable"),
                gate.lastRefusalReason());
        assertEquals(1L, gate.refusalCount());
        assertEquals(1L, gate.allowanceCount());
        assertEquals(0, live.f().writes, "the probe is read-only");
    }

    // ------------------------------------------------------------------
    // M-4: a verified local floor must prove its live history too
    // ------------------------------------------------------------------

    @Test
    void localFloorWithoutProvenLiveHistoryRefusesWithLocalFloorDeferral() throws Exception {
        // M-4: a verified FLOOR_SOURCE_LOCAL floor whose store lacks the live
        // history (its pruner may have removed it) must not be allowed on the
        // source flag alone.
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(52), CL, EPOCH, SLOT).seed();
        f.seedRewardChain(hash(152), EPOCH * SLOTS, null);
        seedTipBeacon(f, hash(152), EPOCH * SLOTS, EPOCH - 1L, null);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, decision.floorSource());
        assertTrue(decision.reason().contains("local-floor-deferral"), decision.reason());
        assertTrue(decision.reason().contains("live"), decision.reason());
        assertEquals("REFUSE|local-floor-deferral|" + EPOCH, gate.lastLoggedState(),
                "the refused local floor must announce a WARN state change");
        assertEquals(1L, gate.refusalCount());
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    // ------------------------------------------------------------------
    // F-1: every refusal is observable in the state-change log
    // ------------------------------------------------------------------

    @Test
    void tamperedLocalFloorAnnouncesItsRefusalStateChange() throws Exception {
        // F-1: CR-6 made an unverifiable LOCAL floor fail closed. That refusal
        // must log a state transition, not only move the counter, otherwise a
        // validator silently goes out of duty.
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(35), CL, EPOCH, SLOT).seed();
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertEquals(1L, gate.refusalCount());
        assertEquals("REFUSE|baseline-unverified|" + EPOCH, gate.lastLoggedState(),
                "the refused local floor must announce a WARN state change");
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    @Test
    void allowedLocalFloorRecordsItsStateSoALaterRefusalLogsAgain() throws Exception {
        // F-1: an allowed node without an imported floor stays out of the log, but
        // its state is recorded so a later refusal of that same floor logs again.
        LiveFixture live = provenLocalLiveFixture(39, EPOCH);
        VerifiedFloorFixture f = live.f();
        BlockStoreInterface store = f.store();
        ImportedFloorValidatorGate gate = gate();
        long slot = EPOCH * SLOTS;

        assertTrue(gate.evaluate(store, SLOTS, null, slot).allowed());
        assertEquals("ALLOW|local-floor", gate.lastLoggedState());

        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY);

        assertTrue(gate.evaluate(store, SLOTS, null, slot).refused());
        assertEquals("REFUSE|baseline-unverified|" + EPOCH, gate.lastLoggedState());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    // ------------------------------------------------------------------
    // predicate: a persisted floor is trusted only through the verified
    // baseline; unreadable, unknown or tampered floors fail closed
    // ------------------------------------------------------------------

    @Test
    void unreadableFloorRefusesValidatorDuty() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString()))
                .thenThrow(new RuntimeException("pos_state unavailable"));

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(store, SLOTS);

        assertTrue(decision.refused());
        assertTrue(decision.reason().contains("snapfloor floor is unreadable"),
                decision.reason());
    }

    @Test
    void unverifiedSnapshotFloorRefusesValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(13, REQUIRED_EPOCH);
        // Remove the persisted completion evidence: the floor is still present
        // but no longer verifiable, so the gate must fail closed even though
        // the chain epoch is far past the delay.
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY);
        ImportedFloorValidatorGate gate = gate();

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(f.store(), SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("failed verification"), decision.reason());
        assertEquals(1L, gate.refusalCount());
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    @Test
    void tamperedLocalFloorRefusesEvenThoughRawFlagSaysLocal() throws Exception {
        // CR-6: the raw persisted floorSource says LOCAL, but the floor cannot
        // be verified without its completion evidence. The flag is never
        // trusted on its own.
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(35), CL, EPOCH, SLOT).seed();
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY);

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(f.store(), SLOTS, null,
                EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("failed verification"), decision.reason());
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    @Test
    void persistedUnknownFloorSourceTwoRefusesValidatorDuty() throws Exception {
        // CR-6: a persisted row claiming an unknown source 2 must never allow.
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(33), CL, EPOCH, SLOT).seed();
        byte[] raw = f.pos.get(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        assertNotNull(raw);
        raw[raw.length - 2] = 2;

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(f.store(), SLOTS, null,
                EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("floorSource"), decision.reason());
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    @Test
    void persistedFloorSourceNegativeOneRefusesValidatorDuty() throws Exception {
        // CR-6: tamper the persisted source byte to 0xFF (-1 as u8).
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(34), CL, EPOCH, SLOT).seed();
        byte[] raw = f.pos.get(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        assertNotNull(raw);
        raw[raw.length - 2] = (byte) 0xFF;

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(f.store(), SLOTS, null,
                EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("floorSource"), decision.reason());
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    @Test
    void unreadableChainEpochRefusesValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(14, REQUIRED_EPOCH);
        BlockStoreInterface store = f.store();
        when(store.getMaxConfirmedReward())
                .thenThrow(new TransientCheckException("reward tip is unreadable"));

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(store, SLOTS, null,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused());
        assertTrue(decision.reason().contains("chain epoch is unreadable"), decision.reason());
    }

    @Test
    void nonPositiveSlotsPerEpochRefusesValidatorDuty() {
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(store, 0L);

        assertTrue(decision.refused());
        assertTrue(decision.reason().contains("slotsPerEpoch must be positive"),
                decision.reason());
    }

    @Test
    void eraMismatchOnSnapshotFloorRefusesValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(15, REQUIRED_EPOCH);

        ImportedFloorValidatorGate.Decision decision = gate().evaluate(f.store(), SLOTS, 7L,
                REQUIRED_EPOCH * SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("failed verification"), decision.reason());
    }

    // ------------------------------------------------------------------
    // CR-7: the threshold is the maximum consensus lookback
    // ------------------------------------------------------------------

    @Test
    void requiredLookbackIsTheMaximumConsensusLookback() {
        assertEquals(256L, ImportedFloorValidatorGate.requiredLookbackEpochs(32L),
                "32 slots: withdrawal delay and seat lease both 256 epochs");
        assertEquals(1024L, ImportedFloorValidatorGate.requiredLookbackEpochs(8L),
                "8 slots: withdrawal delay 1024 dominates the 256-epoch seat lease");
        assertEquals(256L, ImportedFloorValidatorGate.requiredLookbackEpochs(64L),
                "64 slots: withdrawal delay 128, seat lease 256 dominates");
        assertEquals(0L, ImportedFloorValidatorGate.requiredLookbackEpochs(0L));
    }

    @Test
    void seatLeaseLookbackDominatesAtSixtyFourSlots() throws Exception {
        TestParams p = new TestParams();
        p.setSlotsPerEpoch(64L);
        long floorEpoch = CL / 64L;
        long required = floorEpoch + ImportedFloorValidatorGate.requiredLookbackEpochs(64L);
        assertEquals(floorEpoch + 256L, required,
                "the required epoch must use the 256-epoch seat lease, not the 128-epoch delay");

        VerifiedFloorFixture shortF = snapshotFixtureAt(p, 40, floorEpoch + 128L);
        ImportedFloorValidatorGate.Decision shortD =
                gate().evaluate(shortF.store(), 64L, null, (floorEpoch + 128L) * 64L);
        assertTrue(shortD.refused(), shortD.reason());
        assertEquals(required, shortD.requiredEpoch());
        assertEquals(floorEpoch + 128L, shortD.chainEpoch());
        assertTrue(shortD.reason().contains("is 128 epochs short"), shortD.reason());

        VerifiedFloorFixture boundaryF = snapshotFixtureAt(p, 41, required);
        ImportedFloorValidatorGate.Decision boundaryD =
                gate().evaluate(boundaryF.store(), 64L, null, required * 64L);
        assertTrue(boundaryD.refused(), boundaryD.reason());
        assertEquals(required, boundaryD.requiredEpoch());
        assertEquals(required, boundaryD.chainEpoch());
        assertFalse(boundaryD.reason().contains("epochs short"),
                "at the seat-lease boundary the age check passes: " + boundaryD.reason());
        assertTrue(boundaryD.reason().contains("live history"), boundaryD.reason());
    }

    // ------------------------------------------------------------------
    // CR-8 / M-5: the gate is per node and the diagnostic peek is pure
    // ------------------------------------------------------------------

    @Test
    void peekDoesNotCountPublishLogOrPopulateAMemo() throws Exception {
        LiveFixture live = provenLiveFixture(60, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();
        long slot = REQUIRED_EPOCH * SLOTS;

        ImportedFloorValidatorGate.Decision peeked1 =
                gate.peek(live.f().store(), SLOTS, null, slot);
        ImportedFloorValidatorGate.Decision peeked2 =
                gate.peek(live.f().store(), SLOTS, null, slot);

        assertTrue(peeked1.allowed(), peeked1.reason());
        assertEquals(peeked1.reason(), peeked2.reason());
        assertEquals(0L, gate.refusalCount());
        assertEquals(0L, gate.allowanceCount());
        assertNull(gate.lastDecision());
        assertEquals("", gate.lastLoggedState());
        assertEquals(0, live.f().writes, "the diagnostic peek must not write the store");
        // Each peek verified the baseline and neither populated a memo.
        assertEquals(2L, baselineVerifications(live.f().store()),
                "peeks must not populate the probe or baseline memo");

        ImportedFloorValidatorGate.Decision evaluated =
                gate.evaluate(live.f().store(), SLOTS, null, slot);
        assertTrue(evaluated.allowed(), evaluated.reason());
        assertEquals(peeked1.reason(), evaluated.reason());
        assertEquals(1L, gate.allowanceCount());
        assertEquals(3L, baselineVerifications(live.f().store()),
                "the enforcement path verified the baseline once (peeks wrote nothing)");

        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).allowed());
        assertEquals(3L, baselineVerifications(live.f().store()),
                "a second evaluation in the same slot reuses the memo");
    }

    @Test
    void twoGatesInOneJvmKeepIndependentCountersAndDecisions() throws Exception {
        // M-5: two stores/chains in one JVM must not share a verdict.
        VerifiedFloorFixture young = snapshotFixture(61);
        VerifiedFloorFixture none = VerifiedFloorFixture
                .local(params(), hash(62), CL, EPOCH, SLOT).seed();
        none.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        ImportedFloorValidatorGate gateA = gate();
        ImportedFloorValidatorGate gateB = gate();

        ImportedFloorValidatorGate.Decision a = gateA.evaluate(young.store(), SLOTS);
        ImportedFloorValidatorGate.Decision b = gateB.evaluate(none.store(), SLOTS);

        assertTrue(a.refused(), a.reason());
        assertTrue(b.allowed(), b.reason());
        assertEquals(1L, gateA.refusalCount());
        assertEquals(0L, gateA.allowanceCount());
        assertEquals(0L, gateB.refusalCount());
        assertEquals(1L, gateB.allowanceCount());
        assertEquals("REFUSE|young-floor|" + EPOCH + "|" + REQUIRED_EPOCH,
                gateA.lastLoggedState());
        assertEquals("ALLOW|no-floor", gateB.lastLoggedState());
        assertTrue(gateA.lastDecision().refused());
        assertTrue(gateB.lastDecision().allowed());
        assertEquals(0, young.writes);
        assertEquals(0, none.writes);
    }

    @Test
    void probeReEvaluatesWhenTheSlotEpochAdvances() throws Exception {
        // M-5: the probe memo key carries the slot epoch, so a refusal cached
        // for one slot epoch never decides a later one: the boundary beacon the
        // gated read resolves moves with the slot epoch.
        long chainEpoch = REQUIRED_EPOCH;
        long slotEpoch = REQUIRED_EPOCH + 400L;
        VerifiedFloorFixture f = snapshotFixtureAt(63, chainEpoch);
        Sha256Hash tip = hash(163);
        Sha256Hash middle = hash(164);
        Sha256Hash boundary = hash(165);
        seedLiveFold(f, tip, chainEpoch * SLOTS, chainEpoch, "V|2\n");
        // Proven fold at the tip only; the ancestry below it has no fold and
        // ends at a missing block, so a boundary resolved below the tip defers.
        seedTipBeacon(f, tip, chainEpoch * SLOTS, slotEpoch + 2L, middle);
        seedTipBeacon(f, middle, chainEpoch * SLOTS - SLOTS, slotEpoch + 1L, boundary);
        seedTipBeacon(f, boundary, chainEpoch * SLOTS - 2 * SLOTS, slotEpoch, null);
        ImportedFloorValidatorGate gate = gate();
        BlockStoreInterface store = f.store();

        // Slot epoch slotEpoch + 1: boundary slot epoch slotEpoch resolves to
        // the fold-less boundary beacon, so the gate refuses.
        ImportedFloorValidatorGate.Decision first =
                gate.evaluate(store, SLOTS, null, (slotEpoch + 1L) * SLOTS);
        assertTrue(first.refused(), first.reason());
        ImportedFloorValidatorGate.Decision second =
                gate.evaluate(store, SLOTS, null, (slotEpoch + 1L) * SLOTS);
        assertTrue(second.refused(), second.reason());
        assertEquals(first.reason(), second.reason(),
                "the second evaluation in the same slot epoch reuses the memo");
        assertEquals(1L, baselineVerifications(store));

        // Later slot epoch: the boundary moves to the proven tip itself, so the
        // memoised refusal must not decide the new slot epoch.
        ImportedFloorValidatorGate.Decision next =
                gate.evaluate(store, SLOTS, null, (slotEpoch + 3L) * SLOTS);
        assertTrue(next.allowed(), next.reason());
        assertEquals(1L, baselineVerifications(store),
                "the floor baseline memo is unchanged (the floor did not move)");
    }

    // ------------------------------------------------------------------
    // M-6: the verified baseline is memoised per unchanged floor
    // ------------------------------------------------------------------

    @Test
    void repeatedEvaluationsInOneSlotVerifyTheBaselineOnce() throws Exception {
        VerifiedFloorFixture f = provenLiveFoldAt(64, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();
        BlockStoreInterface store = f.store();

        for (int i = 0; i < 3; i++) {
            assertTrue(gate.evaluate(store, SLOTS, null, REQUIRED_EPOCH * SLOTS).allowed());
        }

        assertEquals(3L, gate.allowanceCount());
        assertEquals(1L, baselineVerifications(store),
                "three evaluations in one slot must verify the floor baseline once");
    }

    @Test
    void tamperedFloorReVerifiesAndRefuses() throws Exception {
        VerifiedFloorFixture f = provenLiveFoldAt(65, REQUIRED_EPOCH);
        ImportedFloorValidatorGate gate = gate();
        BlockStoreInterface store = f.store();
        long slot = REQUIRED_EPOCH * SLOTS;

        assertTrue(gate.evaluate(store, SLOTS, null, slot).allowed());
        assertEquals(1L, baselineVerifications(store));

        // Tamper the durable header-chain anchor: its row digest is part of the
        // memo key, so the cached verification is invalidated and the floor is
        // verified (and refused) again.
        f.pos.put(SnapfloorState.SERVICE + "/"
                + net.bigtai.state.SnapshotRecords.HeaderChainAnchor
                        .stateKey(f.anchor.anchorChainlength),
                new byte[] {1, 2, 3});

        ImportedFloorValidatorGate.Decision decision = gate.evaluate(store, SLOTS, null, slot);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("failed verification"), decision.reason());
        assertEquals(2L, baselineVerifications(store),
                "a tampered floor must re-verify instead of reusing the memo");
        assertEquals(1L, gate.refusalCount());
        assertEquals(0, f.writes, "a refused floor evaluation must not write the store");
    }

    // ------------------------------------------------------------------
    // enforcement: the duty and block-builder paths stop before signing
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // V-1 to V-8 review (2027-01-01): reproducibility and regression tests
    // ------------------------------------------------------------------

    @Test
    void reproTransientTipMissLastsOneEvaluation() throws Exception {
        // V-1: one failed probe (a transient unreadable confirmed tip) must not
        // poison the rest of the slot epoch; the next slot re-probes.
        LiveFixture live = provenLocalLiveFixture(201, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        SlotService ss = slotServiceOf(duty);
        when(ss.confirmedTipBlock(any())).thenReturn(null).thenReturn(live.tipBlock());
        ImportedFloorValidatorGate gate = duty.validatorGate();
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).refused());
        ImportedFloorValidatorGate.Decision d = gate.evaluate(live.f().store(), SLOTS, null,
                slot + 1);
        assertTrue(d.allowed(), "store healthy again: " + d.reason());
    }

    @Test
    void reproNoFloorNodeNeverPublishesFloorRefusal() throws Exception {
        // V-2: a duty exception on a node with no verified floor must not be
        // published as a floor refusal (previously 3 refusals in 3 ticks).
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params(), hash(202), CL, EPOCH,
                SLOT).seed();
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        ValidatorDutyService duty = dutyOverLive(f.store(), 100L, null);
        when(slotServiceOf(duty).selectProposer(anyLong(), any()))
                .thenThrow(new java.io.IOException("connection reset"));
        for (int i = 0; i < 3; i++) {
            try {
                duty.performDuty();
            } catch (Exception expected) {
                // the read failure still propagates
            }
        }
        ImportedFloorValidatorGate gate = duty.validatorGate();
        assertEquals(0L, gate.refusalCount(),
                gate.lastDecision() + " state=" + gate.lastLoggedState());
    }

    @Test
    void reproGhostFailureToleratedByAttestDoesNotStopLocalFloorNode() throws Exception {
        // V-3: a GHOST deferral must not stop a healthy local-floor node.
        LiveFixture live = provenLocalLiveFixture(203, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        GhostService ghost = mock(GhostService.class);
        when(ghost.getDagRoot(any())).thenReturn(hash(5));
        when(ghost.executeGhost(any(), any()))
                .thenThrow(new TransientCheckException("ghost deferred"));
        set(duty, "ghostService", ghost);
        ImportedFloorValidatorGate.Decision d = duty.validatorGate()
                .evaluate(live.f().store(), SLOTS, null, slot);
        assertTrue(d.allowed(), d.reason());
    }

    @Test
    void reproTamperedMembershipImageReVerifies() throws Exception {
        // V-6: a tampered membership image must invalidate the memoised floor
        // baseline verification, exactly like a fresh gate.
        LiveFixture live = provenLocalLiveFixture(204, EPOCH);
        long slot = EPOCH * SLOTS;
        ImportedFloorValidatorGate gate = gate();
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).allowed());
        String key = live.f().pos.keySet().stream()
                .filter(k -> k.startsWith("snapfloor/mtree_")).findFirst().orElseThrow();
        live.f().pos.put(key, new byte[] { 1, 2, 3 });
        assertTrue(gate().evaluate(live.f().store(), SLOTS, null, slot).refused(),
                "fresh gate control");
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).refused(),
                "memoised gate");
    }

    @Test
    void failedProbeRunsAtMostThreePerSlot() throws Exception {
        // W-1: a failed probe retries within its slot up to the fixed limit,
        // then consumes the slot; X-3 spaces those failures a quarter slot
        // apart and the next slot gets a fresh budget.
        VerifiedFloorFixture f = provenLiveFoldAt(206, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        int[] probes = new int[1];
        long[] now = { 1_000L };
        ImportedFloorValidatorGate gate = gate().setReadProbe(
                (st, sl, spe, era, role) -> {
                    probes[0]++;
                    return "probe deferred: store busy";
                });
        gate.setClockMillis(() -> now[0]);
        ImportedFloorValidatorGate.Decision first = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        ImportedFloorValidatorGate.Decision spaced = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(first.refused(), first.reason());
        assertEquals(first.reason(), spaced.reason());
        assertTrue(first.retryable(), first.toString());
        assertTrue(spaced.retryable(), spaced.toString());
        assertEquals(1, probes[0], "X-3: the retry is delayed by the quarter slot gap");

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision second = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(second.refused(), second.reason());
        assertTrue(second.retryable(), second.toString());
        assertEquals(2, probes[0], "the spaced retry runs in its slot");

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision third = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(third.refused(), third.reason());
        assertFalse(third.retryable(), "the third failure consumes the slot");
        assertEquals(3, probes[0]);
        ImportedFloorValidatorGate.Decision exhausted = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(exhausted.refused());
        assertEquals(3, probes[0], "the budget stays exhausted within the slot");

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision next = gate.evaluate(f.store(), SLOTS, null, slot + 1,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(next.refused(), next.reason());
        assertTrue(next.retryable(), next.toString());
        assertEquals(4, probes[0], "the next slot must re-probe");
        assertEquals(0, f.writes, "the probe is read-only");
    }

    @Test
    void inEpochTipChangeReProbes() throws Exception {
        // V-1: the probe memo key carries the confirmed tip hash, so a tip
        // change inside the same slot epoch re-probes instead of reusing the
        // earlier success.
        LiveFixture live = provenLiveFixture(207, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        Block tipA = live.tipBlock();
        Sha256Hash tipBHash = hash(407);
        Block tipB = seedTipBeacon(live.f(), tipBHash, REQUIRED_EPOCH * SLOTS,
                REQUIRED_EPOCH - 1L, null);
        Block[] tip = { tipA };
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0]);

        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot).allowed());
        assertEquals(1L, baselineVerifications(live.f().store()));

        tip[0] = tipB;
        ImportedFloorValidatorGate.Decision changed = gate.evaluate(live.f().store(), SLOTS, null,
                slot);
        assertTrue(changed.refused(), changed.reason());
        assertTrue(changed.reason().contains(tipBHash.toString()), changed.reason());
        assertEquals(1L, baselineVerifications(live.f().store()),
                "the floor baseline did not move; only the tip did");
    }

    @Test
    void attestationOnlyDeferralStillAllowsProposing() throws Exception {
        // V-3: schedule/stake/Casper deferrals belong to ATTEST only; the
        // PROPOSE role stays allowed and its success memo is reused.
        VerifiedFloorFixture f = provenLiveFoldAt(209, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate().setReadProbe(
                (st, sl, spe, era, role) -> {
                    probes[0]++;
                    return role == ImportedFloorValidatorGate.DutyRole.ATTEST
                            ? "AttestationScheduleService.forSlot deferred: schedule unreadable"
                            : null;
                });

        ImportedFloorValidatorGate.Decision propose = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(propose.allowed(), propose.reason());
        assertEquals(1, probes[0]);

        ImportedFloorValidatorGate.Decision attest = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.ATTEST);
        assertTrue(attest.refused(), attest.reason());
        assertTrue(attest.reason().contains("AttestationScheduleService.forSlot"),
                attest.reason());
        assertEquals(2, probes[0], "ATTEST re-probes its own additional reads");

        ImportedFloorValidatorGate.Decision again = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(again.allowed(), again.reason());
        assertEquals(2, probes[0], "the PROPOSE success memo is reused");
        assertEquals(0, f.writes, "the probe is read-only");
    }

    @Test
    void unprovenFoldStillRefusedForEveryRoleWithZeroWrites() throws Exception {
        // Acceptance: an imported floor with an unproven fold is refused for
        // every role and writes nothing.
        VerifiedFloorFixture f = snapshotFixtureAt(210, REQUIRED_EPOCH);
        for (ImportedFloorValidatorGate.DutyRole role : ImportedFloorValidatorGate.DutyRole
                .values()) {
            ImportedFloorValidatorGate.Decision decision = gate().evaluate(f.store(), SLOTS, null,
                    REQUIRED_EPOCH * SLOTS, role);
            assertTrue(decision.refused(), role + ": " + decision.reason());
            assertTrue(decision.reason().contains("live history"), role + ": " + decision.reason());
            assertEquals(0, f.writes, role + ": a refused evaluation must not write the store");
        }
    }

    @Test
    void proposeFailureLeavesGateStateUnchanged() throws Exception {
        // V-2: a TransientCheckException thrown while proposing (not by a read)
        // must not publish a floor refusal or change the gate state.
        LiveFixture live = provenLiveFixture(211, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        BlockStoreInterface store = live.f().store();
        StakeRecord record = new StakeRecord(duty.getValidatorKey().getPubKey(),
                java.math.BigInteger.TEN, new byte[32]);
        when(store.getActiveStakeDepositsOnAncestry(anyLong(), any()))
                .thenReturn(java.util.List.of(record));
        SlotService slotService = slotServiceOf(duty);
        when(slotService.selectProposer(anyLong(), any())).thenReturn(0L);
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any()))
                .thenReturn(new net.bigtai.core.TXReward(hash(311), true, false, null, null,
                        REQUIRED_EPOCH * SLOTS));
        set(duty, "cacheBlockService", cache);
        org.mockito.Mockito.doThrow(new TransientCheckException("proposal deferred"))
                .when(slotService).proposeBeaconBlock(anyLong(), any(), any());
        ImportedFloorValidatorGate gate = duty.validatorGate();

        assertThrows(TransientCheckException.class, duty::performDuty);

        assertTrue(gate.lastDecision().allowed(), gate.lastDecision().toString());
        assertEquals(ImportedFloorValidatorGate.DutyRole.PROPOSE,
                gate.lastDecision().role());
        assertEquals(0L, gate.refusalCount(), "a proposal failure is not a floor refusal");
        assertEquals(1L, gate.allowanceCount(), "only the gate's allow was recorded");
    }

    // ------------------------------------------------------------------
    // W-1 to W-5 follow-up review (2027-01-01 second pass)
    // ------------------------------------------------------------------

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
        long[] now = { 0L };
        duty.validatorGate().setClockMillis(() -> now[0]);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenReturn(assigned(duty, slot));
            for (int i = 0; i < 2; i++) {
                try {
                    duty.performDuty();
                } catch (Exception e) {
                    // tick failure; the slot tick retries
                }
                now[0] += 3_000L;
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
        long[] now = { 0L };
        duty.validatorGate().setClockMillis(() -> now[0]);
        for (int i = 0; i < 2; i++) {
            try {
                duty.performDuty();
            } catch (Exception e) {
                // ignored
            }
            now[0] += 3_000L;
        }
        verify(slotServiceOf(duty), atLeastOnce()).selectProposer(anyLong(), any());
    }

    @Test
    void w2AttestRefusalStaysVisibleAfterProposeAllow() throws Exception {
        LiveFixture live = provenLocalLiveFixture(225, EPOCH);
        long slot = EPOCH * SLOTS;
        ImportedFloorValidatorGate gate = gate().setReadProbe((st, sl, spe, era, role) ->
                role == ImportedFloorValidatorGate.DutyRole.ATTEST ? "casper deferred" : null);
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.ATTEST).refused());
        gate.evaluate(live.f().store(), SLOTS, null, slot + 1,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(gate.lastDecision().refused(), "status reports " + gate.lastDecision());
        assertEquals(ImportedFloorValidatorGate.DutyRole.ATTEST,
                gate.lastDecision().role());
        assertFalse(gate.lastDecision(DutyRoleOf("PROPOSE")).refused(),
                "the proposer role's latest decision stays allowed");
    }

    @Test
    void w3ScheduleDeferralAfterProposeAllowIsPublished() throws Exception {
        LiveFixture live = provenLocalLiveFixture(224, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("schedule deferred"));
            assertThrows(TransientCheckException.class, duty::performDuty);
        }
        ImportedFloorValidatorGate.Decision last = duty.validatorGate().lastDecision();
        assertTrue(last.refused(), "duty threw, gate still reports " + last);
        assertEquals(ImportedFloorValidatorGate.DutyRole.ATTEST, last.role(),
                "the schedule read belongs to ATTEST: " + last);
        assertTrue(last.reason().contains("AttestationScheduleService.forSlot"),
                last.reason());
        assertTrue(last.retryable(), "a transient schedule deferral retries in the slot");
        assertEquals(-1L, lastDutySlot(duty), "the retry slot was not consumed");
    }

    @Test
    void w1PersistentEnforcedReadDeferralConsumesTheSlotAfterTheLimit() throws Exception {
        LiveFixture live = provenLocalLiveFixture(228, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        long[] now = { 0L };
        duty.setClockMillis(() -> now[0]);
        int[] scheduleReads = new int[1];
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenAnswer(inv -> {
                        scheduleReads[0]++;
                        throw new TransientCheckException("schedule deferred");
                    });
            assertThrows(TransientCheckException.class, duty::performDuty);
            assertTrue(duty.validatorGate().lastDecision().retryable());
            assertEquals(-1L, lastDutySlot(duty));
            assertEquals(1, scheduleReads[0]);

            // X-3/Z-4: a second tick inside the quarter-slot gap returns
            // quietly: it neither repeats the read nor counts an attempt.
            duty.performDuty();
            assertTrue(duty.validatorGate().lastDecision().retryable());
            assertEquals(-1L, lastDutySlot(duty));
            assertEquals(1, scheduleReads[0]);

            now[0] += 3_000L;
            assertThrows(TransientCheckException.class, duty::performDuty);
            assertTrue(duty.validatorGate().lastDecision().retryable());
            assertEquals(-1L, lastDutySlot(duty));
            assertEquals(2, scheduleReads[0]);

            now[0] += 3_000L;
            assertThrows(TransientCheckException.class, duty::performDuty);
            ImportedFloorValidatorGate.Decision terminal = duty.validatorGate().lastDecision();
            assertTrue(terminal.refused());
            assertFalse(terminal.retryable(),
                    "the third failure consumes the slot: " + terminal);
            assertEquals(slot, lastDutySlot(duty));
            assertEquals(3, scheduleReads[0]);

            duty.performDuty();
            assertEquals(3, scheduleReads[0],
                    "a consumed slot must not keep retrying the failing read");
        }
    }

    @Test
    void w1ProbeRetriesStopAtTheSlotLimit() throws Exception {
        VerifiedFloorFixture f = provenLiveFoldAt(226, REQUIRED_EPOCH);
        long slot = REQUIRED_EPOCH * SLOTS;
        int[] probes = new int[1];
        long[] now = { 0L };
        ImportedFloorValidatorGate gate = gate().setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return "probe deferred: store busy";
        });
        gate.setClockMillis(() -> now[0]);
        ImportedFloorValidatorGate.Decision first = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(first.refused() && first.retryable(), first.toString());
        ImportedFloorValidatorGate.Decision spaced = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(spaced.refused() && spaced.retryable(), spaced.toString());
        assertEquals(1, probes[0], "X-3: the retry is not immediate");

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision second = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(second.refused() && second.retryable(), second.toString());
        assertEquals(2, probes[0], "the spaced retry runs");

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision terminal = gate.evaluate(f.store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(terminal.refused());
        assertFalse(terminal.retryable(), "the third failure consumes the slot: " + terminal);
        assertEquals(3, probes[0], "a failing probe runs at most three times per slot");
        ImportedFloorValidatorGate.Decision after = gate.evaluate(f.store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(after.refused());
        assertEquals(3, probes[0], "the budget stays exhausted in the same slot");
        now[0] += 3_000L;
        gate.evaluate(f.store(), SLOTS, null, slot + 1,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertEquals(4, probes[0], "the next slot gets a fresh budget");
    }

    @Test
    void w4ExtensionReusesTheProvenTipAndAReorgReProbes() throws Exception {
        LiveFixture live = provenLocalLiveFixture(229, EPOCH);
        long cl = EPOCH * SLOTS;
        Sha256Hash oldTipHash = live.tipBlock().getHash();
        seedBranchFact(live.f(), oldTipHash, cl, null);
        Block[] tip = { live.tipBlock() };
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate()
                .setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> {
                    probes[0]++;
                    return null;
                });
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, cl,
                ImportedFloorValidatorGate.DutyRole.PROPOSE).allowed());
        assertEquals(1, probes[0]);

        Sha256Hash previous = oldTipHash;
        for (int i = 1; i <= SLOTS - 1; i++) {
            Sha256Hash childHash = hash(530 + i);
            live.f().seedRewardChain(childHash, cl + i, previous);
            seedBranchFact(live.f(), childHash, cl + i, previous);
            tip[0] = seedTipBeacon(live.f(), childHash, cl + i, EPOCH - 1L, previous);
            previous = childHash;
            ImportedFloorValidatorGate.Decision extended = gate.evaluate(live.f().store(), SLOTS,
                    null, cl, ImportedFloorValidatorGate.DutyRole.PROPOSE);
            assertTrue(extended.allowed(), extended.toString());
            assertEquals(1, probes[0], "a strict tip extension reuses the proven proof");
        }

        // A same-height sibling is a reorg, not an extension: full re-probe.
        Sha256Hash siblingHash = hash(531);
        live.f().seedRewardChain(siblingHash, cl + SLOTS - 1L, null);
        seedLiveFold(live.f(), siblingHash, cl + SLOTS - 1L, EPOCH, "V|2\n");
        tip[0] = seedTipBeacon(live.f(), siblingHash, cl + SLOTS - 1L, EPOCH - 1L, null);
        ImportedFloorValidatorGate.Decision reorg = gate.evaluate(live.f().store(), SLOTS, null,
                cl, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(reorg.allowed(), reorg.toString());
        assertEquals(2, probes[0], "a reorg must re-probe fully");
    }

    @Test
    void w1RetryAfterProposalNeverProposesTwice() throws Exception {
        LiveFixture live = provenLocalLiveFixture(227, EPOCH);
        long slot = EPOCH * SLOTS;
        CasperService casper = mock(CasperService.class);
        when(casper.getJustifiedCheckpoint(any()))
                .thenThrow(new TransientCheckException("casper deferred"))
                .thenReturn(null);
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                casper);
        StakeRecord record = new StakeRecord(duty.getValidatorKey().getPubKey(),
                java.math.BigInteger.TEN, new byte[32]);
        BlockStoreInterface store = live.f().store();
        when(store.getActiveStakeDepositsOnAncestry(anyLong(), any()))
                .thenReturn(java.util.List.of(record));
        SlotService slotService = slotServiceOf(duty);
        when(slotService.selectProposer(anyLong(), any())).thenReturn(0L);
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any()))
                .thenReturn(new net.bigtai.core.TXReward(hash(327), true, false, null, null,
                        1_000_000L));
        set(duty, "cacheBlockService", cache);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenReturn(assigned(duty, slot));
            for (int i = 0; i < 2; i++) {
                try {
                    duty.performDuty();
                } catch (Exception e) {
                    // ignored
                }
            }
        }
        verify(slotService, times(1)).proposeBeaconBlock(anyLong(), any(), any());
    }

    private static ImportedFloorValidatorGate.DutyRole DutyRoleOf(String name) {
        return ImportedFloorValidatorGate.DutyRole.valueOf(name);
    }

    private static void set(Object target, String field, Object value) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static long lastDutySlot(ValidatorDutyService duty) throws Exception {
        java.lang.reflect.Field f = ValidatorDutyService.class.getDeclaredField("lastDutySlot");
        f.setAccessible(true);
        return f.getLong(duty);
    }

    private static SlotService slotServiceOf(ValidatorDutyService duty) throws Exception {
        java.lang.reflect.Field f = ValidatorDutyService.class.getDeclaredField("slotService");
        f.setAccessible(true);
        return (SlotService) f.get(duty);
    }

    private static ValidatorDutyService dutyOver(BlockStoreInterface store,
            SlotService slotService, long slot) throws Exception {
        ValidatorDutyService duty = new ValidatorDutyService();
        duty.setValidatorKey(PQKey.createNew());
        duty.markDutyStateReliable();
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        when(slotService.getCurrentSlot()).thenReturn(slot);
        when(slotService.getEpochForSlot(slot)).thenReturn(slot / SLOTS);
        set(duty, "storeService", storeService);
        set(duty, "slotService", slotService);
        set(duty, "networkParameters", params());
        return duty;
    }

    private static ValidatorDutyService dutyOverLive(BlockStoreInterface store, long slot,
            Block tipBlock) throws Exception {
        SlotService slotService = mock(SlotService.class);
        ValidatorDutyService duty = dutyOver(store, slotService, slot);
        when(slotService.confirmedTipBlock(any())).thenReturn(tipBlock);
        return duty;
    }

    @Test
    void performDutyRefusesYoungImportedFloorBeforeSelectingAProposer() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(20);
        SlotService slotService = mock(SlotService.class);
        long slot = 100L;
        ValidatorDutyService duty = dutyOver(f.store(), slotService, slot);
        ImportedFloorValidatorGate gate = duty.validatorGate();

        duty.performDuty();

        assertEquals(1L, gate.refusalCount(),
                "the gate is evaluated (and observed) once for the refused slot");
        assertEquals(slot, lastDutySlot(duty), "the refused slot is consumed, like the warmup skip");
        verify(slotService, never()).selectProposer(anyLong(), any());
        assertTrue(gate.lastDecision().refused());

        // One evaluation per slot: a second tick in the same slot is a no-op.
        duty.performDuty();
        assertEquals(1L, gate.refusalCount());
    }

    @Test
    void performDutyRefusesImportedFloorWhoseLiveFoldStillDefers() throws Exception {
        // CR-5: past the withdrawal delay the gate still refuses because the
        // live fold is not proven; the duty path takes the refusal path and
        // never reaches proposer selection.
        VerifiedFloorFixture f = snapshotFixtureAt(32, REQUIRED_EPOCH);
        SlotService slotService = mock(SlotService.class);
        long slot = 100L;
        ValidatorDutyService duty = dutyOver(f.store(), slotService, slot);
        ImportedFloorValidatorGate gate = duty.validatorGate();
        long[] now = { 0L };
        gate.setClockMillis(() -> now[0]);

        duty.performDuty();

        assertEquals(1L, gate.refusalCount());
        assertEquals(-1L, lastDutySlot(duty), "W-1: a live-fold deferral retries in the slot");
        verify(slotService, never()).selectProposer(anyLong(), any());
        assertTrue(gate.lastDecision().refused());
        assertTrue(gate.lastRefusalReason().contains("live history"),
                gate.lastRefusalReason());
        assertEquals(0, f.writes, "the enforcement path must not write the store");

        now[0] += 3_000L;
        duty.performDuty();
        assertEquals(2L, gate.refusalCount(), "second probe in the same slot");
        now[0] += 3_000L;
        duty.performDuty();
        assertEquals(3L, gate.refusalCount(), "third probe consumes the slot");
        assertEquals(slot, lastDutySlot(duty));
        duty.performDuty();
        assertEquals(3L, gate.refusalCount(), "the slot is consumed after the limit");
    }

    @Test
    void isCurrentBlockBuilderRefusesYoungImportedFloorBeforeReadingTheSlot() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(21);
        SlotService slotService = mock(SlotService.class);
        ValidatorDutyService duty = dutyOver(f.store(), slotService, 100L);
        ImportedFloorValidatorGate gate = duty.validatorGate();

        assertFalse(duty.isCurrentBlockBuilder());

        assertEquals(1L, gate.refusalCount(), "the builder gate consults the same predicate");
        verify(slotService, never()).getCurrentSlot();
    }

    @Test
    void isCurrentBlockBuilderStillRunsForAProvenLocalFloor() throws Exception {
        // M-4: a local floor with a proven live history is not gated.
        LiveFixture live = provenLocalLiveFixture(22, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());

        duty.isCurrentBlockBuilder();

        assertEquals(0L, duty.validatorGate().refusalCount(),
                "a local floor with complete live history is not gated");
        assertEquals(0L, duty.validatorGate().allowanceCount() - 1L,
                "the gate allowed exactly once");
        verify(slotServiceOf(duty), atLeastOnce()).getCurrentSlot();
    }

    // ------------------------------------------------------------------
    // X-1 to X-6 second follow-up review (2027-01-01)
    // ------------------------------------------------------------------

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

    private static Block xExtend(LiveFixture live, Sha256Hash child) throws Exception {
        long cl = EPOCH * SLOTS;
        Sha256Hash old = live.tipBlock().getHash();
        seedBranchFact(live.f(), old, cl, null);
        live.f().seedRewardChain(child, cl + 1, old);
        seedBranchFact(live.f(), child, cl + 1, old);
        return seedTipBeacon(live.f(), child, cl + 1, EPOCH - 1L, old);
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
        long[] now = { 0L };
        duty.setClockMillis(() -> now[0]);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            AttestationScheduleService.View notAssigned = xView(duty, slot, slot + 3);
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("one schedule failure"))
                    .thenReturn(notAssigned);
            assertThrows(TransientCheckException.class, duty::performDuty);
            now[0] += 3_000L;
            duty.performDuty();
        }
        assertEquals(slot, lastDutySlot(duty), "control: the retry succeeded");
        assertTrue(duty.validatorGate().lastDecision().allowed(),
                "recovered, but status is " + duty.validatorGate().lastDecision());
    }

    @Test
    void x4AttestGateRefusalSurvivesScheduleRecovery() throws Exception {
        LiveFixture live = provenLocalLiveFixture(246, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = xDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) ->
                role == ImportedFloorValidatorGate.DutyRole.ATTEST ? "casper deferred" : null);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            AttestationScheduleService.View assigned = xView(duty, slot, slot);
            AttestationScheduleService.View notAssigned = xView(duty, slot, slot + 3);
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenReturn(assigned)
                    .thenReturn(notAssigned);
            duty.performDuty();
            ImportedFloorValidatorGate.Decision refused = duty.validatorGate().lastDecision();
            assertTrue(refused.refused(), refused.toString());
            assertEquals(ImportedFloorValidatorGate.DutyRole.ATTEST, refused.role());

            duty.performDuty();
        }
        ImportedFloorValidatorGate.Decision after = duty.validatorGate().lastDecision();
        assertTrue(after.refused(), "ATTEST gate refusal was cleared: " + after);
        assertEquals(ImportedFloorValidatorGate.DutyRole.ATTEST, after.role());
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

    @Test
    void x6ProbeBudgetIsPerRoleSlot() throws Exception {
        LiveFixture live = provenLocalLiveFixture(247, EPOCH);
        long slot = EPOCH * SLOTS;
        long[] now = { 0L };
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate().setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return "probe deferred";
        });
        gate.setClockMillis(() -> now[0]);
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.BUILD).retryable());
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot + 1,
                ImportedFloorValidatorGate.DutyRole.PROPOSE).retryable());
        now[0] += 3_000L;
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.BUILD).retryable());
        assertTrue(gate.evaluate(live.f().store(), SLOTS, null, slot + 1,
                ImportedFloorValidatorGate.DutyRole.PROPOSE).retryable());
        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision terminal = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.BUILD);
        assertFalse(terminal.retryable(),
                "the other role's slot changes must not reset this role's budget: " + terminal);
        assertEquals(5, probes[0]);
    }

    @Test
    void x3BuilderGateReportsRetryableRefusal() throws Exception {
        LiveFixture live = provenLocalLiveFixture(248, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) ->
                role == ImportedFloorValidatorGate.DutyRole.BUILD ? "builder read deferred" : null);
        long[] now = { 0L };
        duty.validatorGate().setClockMillis(() -> now[0]);
        ValidatorDutyService.BuilderGateDecision first = duty.currentBlockBuilderGate();
        assertFalse(first.builder());
        assertTrue(first.retryable(), "BUILD retryable refusal is distinguishable");
        now[0] += 3_000L;
        ValidatorDutyService.BuilderGateDecision second = duty.currentBlockBuilderGate();
        assertTrue(second.retryable());
        now[0] += 3_000L;
        ValidatorDutyService.BuilderGateDecision third = duty.currentBlockBuilderGate();
        assertFalse(third.retryable(), "the third BUILD failure is final for the slot");
    }

    @Test
    void x3GateRetryAttemptsAreSpacedAndBounded() throws Exception {
        LiveFixture live = provenLocalLiveFixture(250, EPOCH);
        long slot = EPOCH * SLOTS;
        long[] now = { 0L };
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate().setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return "probe deferred";
        });
        gate.setClockMillis(() -> now[0]);

        ImportedFloorValidatorGate.Decision first = gate.evaluate(live.f().store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(first.refused() && first.retryable(), first.toString());
        assertEquals(1, probes[0]);
        ImportedFloorValidatorGate.Decision delayed = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(delayed.refused() && delayed.retryable(), delayed.toString());
        assertEquals(1, probes[0], "an immediate tick is delayed, not retried");

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision second = gate.evaluate(live.f().store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(second.refused() && second.retryable(), second.toString());
        assertEquals(2, probes[0]);

        now[0] += 3_000L;
        ImportedFloorValidatorGate.Decision third = gate.evaluate(live.f().store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertTrue(third.refused());
        assertFalse(third.retryable(), "the third spaced failure consumes the slot");
        assertEquals(3, probes[0]);
        gate.evaluate(live.f().store(), SLOTS, null, slot,
                ImportedFloorValidatorGate.DutyRole.PROPOSE);
        assertEquals(3, probes[0], "the bound holds for the rest of the slot");
    }

    @Test
    void x3EnforcedReadRetryAttemptsAreSpacedAndBounded() throws Exception {
        LiveFixture live = provenLocalLiveFixture(251, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        long[] now = { 0L };
        duty.setClockMillis(() -> now[0]);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("schedule deferred"));
            assertThrows(TransientCheckException.class, duty::performDuty);
            assertTrue(duty.validatorGate().lastDecision().retryable());
            assertEquals(-1L, lastDutySlot(duty));
            duty.performDuty();
            assertTrue(duty.validatorGate().lastDecision().retryable());
            assertEquals(-1L, lastDutySlot(duty), "inside the gap the attempt is not counted");

            now[0] += 3_000L;
            assertThrows(TransientCheckException.class, duty::performDuty);
            assertTrue(duty.validatorGate().lastDecision().retryable());
            assertEquals(-1L, lastDutySlot(duty));

            now[0] += 3_000L;
            assertThrows(TransientCheckException.class, duty::performDuty);
            assertFalse(duty.validatorGate().lastDecision().retryable(),
                    "the third spaced failure consumes the slot");
            assertEquals(slot, lastDutySlot(duty));
        }
    }

    @Test
    void x6W4GateTimingIsRepeatableFromTheTestTree() throws Exception {
        LiveFixture live = provenLocalLiveFixture(249, EPOCH);
        long slot = EPOCH * SLOTS;
        Sha256Hash oldTip = live.tipBlock().getHash();
        seedBranchFact(live.f(), oldTip, slot, null);
        Block[] tip = { live.tipBlock() };
        int[] probes = new int[1];
        ImportedFloorValidatorGate gate = gate().setConfirmedTipReader(st -> tip[0])
                .setReadProbe((st, sl, spe, era, role) -> {
                    probes[0]++;
                    return null;
                });

        long start = System.nanoTime();
        ImportedFloorValidatorGate.Decision first = gate.evaluate(live.f().store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        long firstNanos = System.nanoTime() - start;
        assertTrue(first.allowed(), first.toString());
        assertEquals(1, probes[0]);

        start = System.nanoTime();
        ImportedFloorValidatorGate.Decision cached = gate.evaluate(live.f().store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        long cachedNanos = System.nanoTime() - start;
        assertTrue(cached.allowed(), cached.toString());
        assertEquals(1, probes[0], "same-tip cached evaluation reuses the proof");

        Sha256Hash child = hash(649);
        live.f().seedRewardChain(child, slot + 1, oldTip);
        seedBranchFact(live.f(), child, slot + 1, oldTip);
        tip[0] = seedTipBeacon(live.f(), child, slot + 1, EPOCH - 1L, oldTip);
        start = System.nanoTime();
        ImportedFloorValidatorGate.Decision extended = gate.evaluate(live.f().store(), SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        long extensionNanos = System.nanoTime() - start;
        assertTrue(extended.allowed(), extended.toString());
        assertEquals(1, probes[0], "X-2: the same role's proven reads are reused on an extension");

        Sha256Hash sibling = hash(650);
        live.f().seedRewardChain(sibling, slot + 1, null);
        seedLiveFold(live.f(), sibling, slot + 1, EPOCH, "V|2\n");
        tip[0] = seedTipBeacon(live.f(), sibling, slot + 1, EPOCH - 1L, null);
        start = System.nanoTime();
        ImportedFloorValidatorGate.Decision full = gate.evaluate(live.f().store(), SLOTS, null,
                slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        long fullNanos = System.nanoTime() - start;
        assertTrue(full.allowed(), full.toString());
        assertEquals(2, probes[0], "a sibling reorg runs the full re-probe");

        System.out.println("GATE_TIMING_MOCK chainlength=" + slot + " firstMs="
                + (firstNanos / 1_000_000.0) + " cachedMs=" + (cachedNanos / 1_000_000.0)
                + " extensionMs=" + (extensionNanos / 1_000_000.0) + " fullReprobeMs="
                + (fullNanos / 1_000_000.0));
    }

    // ---- Y-series reproductions ----

    @Test
    void y2BuilderEnforcedDeferralsAreBounded() throws Exception {
        LiveFixture live = provenLocalLiveFixture(261, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = dutyOverLive(live.f().store(), slot, live.tipBlock());
        long[] now = { 0L };
        int[] probes = new int[1];
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return null;
        });
        duty.validatorGate().setClockMillis(() -> now[0]);
        duty.setClockMillis(() -> now[0]);
        when(slotServiceOf(duty).selectProposer(anyLong(), any()))
                .thenThrow(new TransientCheckException("builder read deferred"));
        ValidatorDutyService.BuilderGateDecision first = duty.currentBlockBuilderGate();
        assertFalse(first.builder());
        assertTrue(first.retryable(), first.toString());
        assertEquals(1, probes[0]);
        for (int i = 0; i < 30; i++) {
            ValidatorDutyService.BuilderGateDecision insideGap = duty.currentBlockBuilderGate();
            assertFalse(insideGap.builder());
            assertTrue(insideGap.retryable(),
                    "inside the retry gap a builder tick answers before a store/probe");
        }
        assertEquals(1, probes[0], "30 immediate ticks inside the 3 s gap do not re-probe");

        now[0] += 3_000L;
        ValidatorDutyService.BuilderGateDecision second = duty.currentBlockBuilderGate();
        assertFalse(second.builder());
        assertTrue(second.retryable());
        assertEquals(2, probes[0]);

        now[0] += 3_000L;
        ValidatorDutyService.BuilderGateDecision third = duty.currentBlockBuilderGate();
        assertFalse(third.builder());
        assertFalse(third.retryable(), "the third spaced BUILD read failure is final for the slot");
        assertEquals(3, probes[0]);
        now[0] += 3_000L;
        assertFalse(duty.currentBlockBuilderGate().retryable());
        assertEquals(3, probes[0],
                "at most " + ImportedFloorValidatorGate.MAX_PROBES_PER_SLOT
                        + " BUILD probes run in the slot");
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
        assertThrows(TransientCheckException.class, duty::performDuty);
        for (int i = 0; i < 4; i++) {
            // Z-4: inside the gap the duty path returns quietly; no probe, no
            // exception, and the slot is not consumed as a failure.
            duty.performDuty();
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

    // ---- AA-series reproductions ----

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
                out.append(" t=" + t + "s:" + r + ",probes=" + probes[0]
                        + ",stores=" + opened.get());
                now[0] += 1000L;
            }
        }
        System.out.println(out);
        assertEquals(1, probes[0], "a failed attestation read must not repeat the PROPOSE probe");
    }

    @Test
    void aa1FailingAttestReadStillProposesExactlyOnce() throws Exception {
        LiveFixture live = provenLocalLiveFixture(282, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        long[] now = { 0L };
        duty.setClockMillis(() -> now[0]);
        duty.validatorGate().setClockMillis(() -> now[0]);
        StakeRecord record = new StakeRecord(duty.getValidatorKey().getPubKey(),
                java.math.BigInteger.TEN, new byte[32]);
        BlockStoreInterface store = live.f().store();
        when(store.getActiveStakeDepositsOnAncestry(anyLong(), any()))
                .thenReturn(java.util.List.of(record));
        SlotService slotService = slotServiceOf(duty);
        when(slotService.selectProposer(anyLong(), any())).thenReturn(0L);
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any()))
                .thenReturn(new net.bigtai.core.TXReward(hash(382), true, false, null, null,
                        1_000_000L));
        set(duty, "cacheBlockService", cache);
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("schedule deferred"));
            for (int t = 0; t < 5; t++) {
                try {
                    duty.performDuty();
                } catch (TransientCheckException ignored) {
                    // retryable duty failure
                }
                now[0] += 3_000L;
            }
        }
        verify(slotService, times(1)).proposeBeaconBlock(anyLong(), any(), any());
    }

    @Test
    void aa1SkippedProposeStillCountsAndPublishesAttestScheduleRefusal() throws Exception {
        LiveFixture live = provenLocalLiveFixture(283, EPOCH);
        long slot = EPOCH * SLOTS;
        ValidatorDutyService duty = attestingDuty(live.f().store(), slot, live.tipBlock(),
                mock(CasperService.class));
        long[] now = { 0L };
        duty.setClockMillis(() -> now[0]);
        duty.validatorGate().setClockMillis(() -> now[0]);
        int[] proposeProbes = new int[1];
        duty.validatorGate().setReadProbe((st, sl, spe, era, role) -> {
            if (role == ImportedFloorValidatorGate.DutyRole.PROPOSE) {
                proposeProbes[0]++;
            }
            return null;
        });
        try (var st = org.mockito.Mockito.mockStatic(AttestationScheduleService.class)) {
            st.when(() -> AttestationScheduleService.forSlot(anyLong(), any(), any(), anyLong()))
                    .thenThrow(new TransientCheckException("schedule deferred"));
            assertThrows(TransientCheckException.class, duty::performDuty);
            ImportedFloorValidatorGate.Decision first = duty.validatorGate().lastDecision();
            assertTrue(first.refused());
            assertEquals(ImportedFloorValidatorGate.DutyRole.ATTEST, first.role());
            assertTrue(first.retryable());
            assertEquals(1, proposeProbes[0]);

            now[0] += 3_000L;
            assertThrows(TransientCheckException.class, duty::performDuty);
            ImportedFloorValidatorGate.Decision second = duty.validatorGate().lastDecision();
            assertTrue(second.refused(), second.toString());
            assertEquals(ImportedFloorValidatorGate.DutyRole.ATTEST, second.role());
            assertTrue(second.retryable(), second.toString());
            assertEquals(1, proposeProbes[0],
                    "after the proposer part, an ATTEST retry goes straight to attest");

            now[0] += 3_000L;
            assertThrows(TransientCheckException.class, duty::performDuty);
            ImportedFloorValidatorGate.Decision third = duty.validatorGate().lastDecision();
            assertTrue(third.refused(), third.toString());
            assertFalse(third.retryable(), "third ATTEST failure consumes the slot");
            assertEquals(slot, lastDutySlot(duty));
            assertEquals(1, proposeProbes[0]);
        }
    }
}
