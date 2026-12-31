package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorFixture;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * CR-1/CR-4/CR-5/CR-6/CR-7/CR-8 (plan §16.30, §16.31, §16.32): a
 * snapshot-imported floor node must not propose, attest or build blocks until
 * its own chain is at least the deepest consensus lookback above the floor AND
 * the gated live fold is proven complete. The refusal must be observable
 * (deterministic reason, counter, state-change log) and the diagnostic must be
 * pure. Full-history nodes, verified local floors and no-floor stores are
 * unchanged; a raw floor flag is never trusted.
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
     * duty path reads is complete.
     */
    private static VerifiedFloorFixture provenLiveFoldAt(int seed, long chainEpoch)
            throws Exception {
        return seedLiveFold(snapshotFixtureAt(seed, chainEpoch), seed, chainEpoch, "V|2\n");
    }

    /**
     * A legacy/unproven fold at the same tip: the live walk must ignore it and
     * still defer.
     */
    private static VerifiedFloorFixture unprovenLiveFoldAt(int seed, long chainEpoch)
            throws Exception {
        return seedLiveFold(snapshotFixtureAt(seed, chainEpoch), seed, chainEpoch, "V|1\n");
    }

    private static VerifiedFloorFixture seedLiveFold(VerifiedFloorFixture f, int seed,
            long chainEpoch, String versionLine) {
        Sha256Hash tip = hash(seed + 100);
        String fold = versionLine
                + "H|" + Utils.HEX.encode(tip.getBytes()) + "|" + (chainEpoch * SLOTS)
                + "|" + chainEpoch + "|" + chainEpoch + "|1\n"
                + "G|1\n";
        f.pos.put("ancckpt/fold_" + Utils.HEX.encode(tip.getBytes()),
                fold.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private static long refusalDelta(long before) {
        return ImportedFloorValidatorGate.refusalCount() - before;
    }

    // ------------------------------------------------------------------
    // predicate: unchanged nodes are allowed
    // ------------------------------------------------------------------

    @Test
    void noSnapshotFloorCapabilityAllowsUnchanged() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString()))
                .thenThrow(new UnsupportedOperationException("no pos_state capability"));

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(store, SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(ImportedFloorValidatorGate.FLOOR_SOURCE_NONE, decision.floorSource());
    }

    @Test
    void noPersistedFloorAllowsUnchanged() throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(51), CL, EPOCH, SLOT).seed();
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(ImportedFloorValidatorGate.FLOOR_SOURCE_NONE, decision.floorSource());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    @Test
    void verifiedLocalFloorAllowsValidatorDutyWithCompleteHistory() throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(50), CL, EPOCH, SLOT).seed();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, decision.floorSource());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    // ------------------------------------------------------------------
    // predicate: snapshot-imported floors are refused until old enough AND
    // the live fold is proven complete
    // ------------------------------------------------------------------

    @Test
    void youngSnapshotFloorRefusesValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(10);
        long before = ImportedFloorValidatorGate.refusalCount();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(EPOCH, decision.floorCheckpointEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(0L, decision.chainEpoch());
        assertTrue(decision.reason().contains("snapshot-imported floor epoch " + EPOCH),
                decision.reason());
        assertTrue(decision.reason().contains("required epoch " + REQUIRED_EPOCH),
                decision.reason());
        assertEquals(1L, refusalDelta(before));
        assertEquals(decision.reason(), ImportedFloorValidatorGate.lastRefusalReason());
        assertNotNull(ImportedFloorValidatorGate.lastDecision());
        assertTrue(ImportedFloorValidatorGate.lastDecision().refused());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void snapshotFloorOneEpochShortOfTheDelayStillRefuses() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(11, REQUIRED_EPOCH - 1L);

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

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
        long before = ImportedFloorValidatorGate.refusalCount();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(REQUIRED_EPOCH, decision.chainEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(1L, refusalDelta(before));
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertFalse(decision.reason().contains("covers every consensus lookback"),
                "epoch age alone must not claim history coverage: " + decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
    }

    @Test
    void snapshotFloorAtTheDelayAllowsOnlyWithProvenLiveFold() throws Exception {
        VerifiedFloorFixture f = provenLiveFoldAt(30, REQUIRED_EPOCH);
        long before = ImportedFloorValidatorGate.refusalCount();
        long allowancesBefore = ImportedFloorValidatorGate.allowanceCount();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(REQUIRED_EPOCH, decision.chainEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(0L, refusalDelta(before));
        assertEquals(1L, ImportedFloorValidatorGate.allowanceCount() - allowancesBefore);
        assertTrue(decision.reason().contains("live history fold is proven complete"),
                decision.reason());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    @Test
    void snapshotFloorAtTheDelayStillDefersWhenOnlyAnUnprovenFoldExists() throws Exception {
        // CR-5/CR-2: a legacy V|1 fold is never usable for live consensus, so
        // the probe still defers instead of opening the gate.
        VerifiedFloorFixture f = unprovenLiveFoldAt(31, REQUIRED_EPOCH);

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("live history"), decision.reason());
        assertEquals(0, f.writes, "a refused evaluation must not write the store");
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

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(store, SLOTS);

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
        long before = ImportedFloorValidatorGate.refusalCount();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.refused(), decision.reason());
        assertTrue(decision.reason().contains("failed verification"), decision.reason());
        assertEquals(1L, refusalDelta(before));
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

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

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

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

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

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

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

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(store, SLOTS);

        assertTrue(decision.refused());
        assertTrue(decision.reason().contains("chain epoch is unreadable"), decision.reason());
    }

    @Test
    void nonPositiveSlotsPerEpochRefusesValidatorDuty() {
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(store, 0L);

        assertTrue(decision.refused());
        assertTrue(decision.reason().contains("slotsPerEpoch must be positive"),
                decision.reason());
    }

    @Test
    void eraMismatchOnSnapshotFloorRefusesValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(15, REQUIRED_EPOCH);

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS, 7L);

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
                ImportedFloorValidatorGate.evaluate(shortF.store(), 64L);
        assertTrue(shortD.refused(), shortD.reason());
        assertEquals(required, shortD.requiredEpoch());
        assertEquals(floorEpoch + 128L, shortD.chainEpoch());
        assertTrue(shortD.reason().contains("is 128 epochs short"), shortD.reason());

        VerifiedFloorFixture boundaryF = snapshotFixtureAt(p, 41, required);
        ImportedFloorValidatorGate.Decision boundaryD =
                ImportedFloorValidatorGate.evaluate(boundaryF.store(), 64L);
        assertTrue(boundaryD.refused(), boundaryD.reason());
        assertEquals(required, boundaryD.requiredEpoch());
        assertEquals(required, boundaryD.chainEpoch());
        assertFalse(boundaryD.reason().contains("epochs short"),
                "at the seat-lease boundary the age check passes: " + boundaryD.reason());
        assertTrue(boundaryD.reason().contains("live history"), boundaryD.reason());
    }

    // ------------------------------------------------------------------
    // CR-8: the diagnostic peek is pure
    // ------------------------------------------------------------------

    @Test
    void peekDoesNotCountOrPublishADecision() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(60);
        long refusalsBefore = ImportedFloorValidatorGate.refusalCount();
        long allowancesBefore = ImportedFloorValidatorGate.allowanceCount();
        ImportedFloorValidatorGate.Decision before = ImportedFloorValidatorGate.lastDecision();

        ImportedFloorValidatorGate.Decision peeked =
                ImportedFloorValidatorGate.peek(f.store(), SLOTS);

        assertTrue(peeked.refused(), peeked.reason());
        assertEquals(refusalsBefore, ImportedFloorValidatorGate.refusalCount());
        assertEquals(allowancesBefore, ImportedFloorValidatorGate.allowanceCount());
        assertSame(before, ImportedFloorValidatorGate.lastDecision());
        assertEquals(0, f.writes, "the diagnostic peek must not write the store");

        ImportedFloorValidatorGate.Decision evaluated =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);
        assertEquals(peeked.reason(), evaluated.reason());
        assertEquals(1L, refusalDelta(refusalsBefore));
    }

    // ------------------------------------------------------------------
    // enforcement: the duty and block-builder paths stop before signing
    // ------------------------------------------------------------------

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

    @Test
    void performDutyRefusesYoungImportedFloorBeforeSelectingAProposer() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(20);
        SlotService slotService = mock(SlotService.class);
        long slot = 100L;
        ValidatorDutyService duty = dutyOver(f.store(), slotService, slot);
        long before = ImportedFloorValidatorGate.refusalCount();

        duty.performDuty();

        assertEquals(1L, refusalDelta(before),
                "the gate is evaluated (and observed) once for the refused slot");
        assertEquals(slot, lastDutySlot(duty), "the refused slot is consumed, like the warmup skip");
        verify(slotService, never()).selectProposer(anyLong(), any());
        assertTrue(ImportedFloorValidatorGate.lastDecision().refused());

        // One evaluation per slot: a second tick in the same slot is a no-op.
        duty.performDuty();
        assertEquals(1L, refusalDelta(before));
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
        long before = ImportedFloorValidatorGate.refusalCount();

        duty.performDuty();

        assertEquals(1L, refusalDelta(before));
        assertEquals(slot, lastDutySlot(duty), "the deferred slot is consumed once");
        verify(slotService, never()).selectProposer(anyLong(), any());
        assertTrue(ImportedFloorValidatorGate.lastDecision().refused());
        assertTrue(ImportedFloorValidatorGate.lastRefusalReason().contains("live history"),
                ImportedFloorValidatorGate.lastRefusalReason());
        assertEquals(0, f.writes, "the enforcement path must not write the store");
    }

    @Test
    void isCurrentBlockBuilderRefusesYoungImportedFloorBeforeReadingTheSlot() throws Exception {
        VerifiedFloorFixture f = snapshotFixture(21);
        SlotService slotService = mock(SlotService.class);
        ValidatorDutyService duty = dutyOver(f.store(), slotService, 100L);
        long before = ImportedFloorValidatorGate.refusalCount();

        assertFalse(duty.isCurrentBlockBuilder());

        assertEquals(1L, refusalDelta(before), "the builder gate consults the same predicate");
        verify(slotService, never()).getCurrentSlot();
    }

    @Test
    void isCurrentBlockBuilderStillRunsForALocalFloor() throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(22), CL, EPOCH, SLOT).seed();
        SlotService slotService = mock(SlotService.class);
        ValidatorDutyService duty = dutyOver(f.store(), slotService, 100L);
        long before = ImportedFloorValidatorGate.refusalCount();

        duty.isCurrentBlockBuilder();

        assertEquals(0L, refusalDelta(before), "a local floor with complete history is not gated");
        verify(slotService).getCurrentSlot();
    }
}
