package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * M5 (2026-12-03 review): the consensus clock/election values come from
 * {@link net.bigtai.params.NetworkParameters} only. A node-local property that
 * disagrees must refuse to start rather than silently accept a different set of
 * slots.
 */
class SlotServiceNetworkParameterTest {

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @AfterEach
    void restoreElectionFlag() {
        SlotService.setSingleProposer(false);
    }

    @Test
    void aDisagreeingSlotIntervalRefusesToStart() throws Exception {
        SlotService service = new SlotService();
        set(service, "networkParameters", TestParams.get());
        set(service, "slotIntervalMs", 5_000L);
        assertThrows(IllegalStateException.class, service::publishClockConfiguration);
    }

    @Test
    void theChainIntervalIsPublishedWhenThePropertyAgrees() throws Exception {
        TestParams params = TestParams.get();
        params.setSlotIntervalMs(12_000L);
        SlotService service = new SlotService();
        set(service, "networkParameters", params);
        set(service, "slotIntervalMs", 12_000L);
        assertDoesNotThrow(service::publishClockConfiguration);
        assertEquals(12_000L, SlotService.configuredSlotIntervalMs());
    }

    @Test
    void singleProposerComesFromTheParametersAndADisagreementRefuses() throws Exception {
        TestParams params = TestParams.get();
        params.setSingleProposer(true);
        SlotService agree = new SlotService();
        set(agree, "networkParameters", params);
        set(agree, "singleProposerProperty", "true");
        assertDoesNotThrow(agree::initSingleProposer);
        assertTrue(SlotService.isSingleProposer());

        SlotService disagree = new SlotService();
        set(disagree, "networkParameters", params);
        set(disagree, "singleProposerProperty", "false");
        assertThrows(IllegalStateException.class, disagree::initSingleProposer);

        // Parameters alone decide; an absent property never flips them off.
        SlotService absent = new SlotService();
        set(absent, "networkParameters", params);
        set(absent, "singleProposerProperty", "");
        assertDoesNotThrow(absent::initSingleProposer);
        assertTrue(SlotService.isSingleProposer());
    }
}
