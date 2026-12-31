package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorFixture;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * CR-1/CR-4 (plan §16.30, Option B): a snapshot-imported floor node must not
 * propose, attest or build blocks until its own chain is at least one
 * withdrawal delay above the floor, and the refusal must be observable
 * (deterministic reason, counter, state-change log). Full-history nodes, local
 * floors and no-floor stores are unchanged.
 */
class ImportedFloorValidatorGateTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;
    private static final long EPOCH = CL / SLOTS;
    private static final long SLOT = CL * SLOTS;
    private static final long DELAY_EPOCHS = StakeService.withdrawalDelayEpochs(SLOTS);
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
    private static VerifiedFloorFixture snapshotFixture(int seed) throws Exception {
        return VerifiedFloorFixture.snapshot(params(), hash(seed), CL, EPOCH, SLOT).seed();
    }

    /** Same snapshot floor with the chain tip advanced to {@code chainEpoch}. */
    private static VerifiedFloorFixture snapshotFixtureAt(int seed, long chainEpoch)
            throws Exception {
        VerifiedFloorFixture f = snapshotFixture(seed);
        f.seedRewardChain(hash(seed + 100), chainEpoch * SLOTS, null);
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

        assertTrue(decision.allowed());
        assertEquals(ImportedFloorValidatorGate.FLOOR_SOURCE_NONE, decision.floorSource());
    }

    @Test
    void noPersistedFloorAllowsUnchanged() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(store, SLOTS);

        assertTrue(decision.allowed());
        assertEquals(ImportedFloorValidatorGate.FLOOR_SOURCE_NONE, decision.floorSource());
    }

    @Test
    void localFloorAllowsValidatorDutyWithCompleteHistory() throws Exception {
        VerifiedFloorFixture f = VerifiedFloorFixture
                .local(params(), hash(50), CL, EPOCH, SLOT).seed();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, decision.floorSource());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    // ------------------------------------------------------------------
    // predicate: snapshot-imported floors are refused until old enough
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
    }

    @Test
    void snapshotFloorAtTheWithdrawalDelayAllowsValidatorDuty() throws Exception {
        VerifiedFloorFixture f = snapshotFixtureAt(12, REQUIRED_EPOCH);
        long before = ImportedFloorValidatorGate.refusalCount();

        ImportedFloorValidatorGate.Decision decision =
                ImportedFloorValidatorGate.evaluate(f.store(), SLOTS);

        assertTrue(decision.allowed(), decision.reason());
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, decision.floorSource());
        assertEquals(REQUIRED_EPOCH, decision.chainEpoch());
        assertEquals(REQUIRED_EPOCH, decision.requiredEpoch());
        assertEquals(0L, refusalDelta(before));
        assertTrue(decision.reason().contains("local history covers every consensus lookback"),
                decision.reason());
        assertEquals(0, f.writes, "the gate is a read-only check");
    }

    // ------------------------------------------------------------------
    // predicate: unreadable or unverified floor fails closed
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
