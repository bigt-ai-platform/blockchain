package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * 2026-12-19 review: the material fork-order length lead fed `decideAdoptBranch`
 * from a per-node JVM property, so two nodes could adopt different branches.
 * It is a chain parameter now.
 */
class ForkOrderLengthLeadTest {

    @Test
    void theLeadIsReadFromTheChainParameters() {
        TestParams params = new TestParams();
        params.setForkOrderLengthLead(64L);
        assertEquals(64L, GhostService.forkOrderLengthLead(params));
        assertEquals(64L, params.getForkOrderLengthLead());
    }

    @Test
    void theDefaultMatchesTheShippedPropertyDefault() {
        TestParams params = new TestParams();
        assertEquals(Long.getLong("pos.forkOrderLengthLead", 128L),
                params.getForkOrderLengthLead());
    }

    @Test
    void aNegativeLeadIsClampedToZero() {
        TestParams params = new TestParams();
        params.setForkOrderLengthLead(-5L);
        assertEquals(0L, params.getForkOrderLengthLead());
    }
}
