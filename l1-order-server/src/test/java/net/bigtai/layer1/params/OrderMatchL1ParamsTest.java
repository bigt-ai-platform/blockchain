package net.bigtai.layer1.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.ServiceBaseReward;

public class OrderMatchL1ParamsTest {

    /**
     * D3 (2026-12-02): the fresh ORDER chain has no pre-hardening history, so
     * the hardened rules (denylist-final payouts, store-error abort, security
     * claim settlement, prediction beneficiary binding/policy/durable payouts)
     * bind from block 0. {@code Long.MAX_VALUE} was the inactive sentinel for a
     * running chain and must never come back here.
     */
    /**
     * 2026-12-20 review items 12-13: ORDER keeps the stake-weighted rotation
     * and charges the normal fee, as CHAIN parameters.
     */
    @Test
    public void consensusClockAndFeeAreChainParameters() {
        OrderMatchL1Params params = new OrderMatchL1Params();
        assertFalse(params.isSingleProposer());
        assertEquals(12_000L, params.getSlotIntervalMs());
        assertTrue(params.isFeeScheduleActive(),
                "ORDER is a paid chain with the v1 fee schedule active");
        assertEquals(500_000L, params.getDefaultFee(),
                "the ORDER chain's consensus base fee is 0.5 BIG in smallest units");
        assertEquals(500_000L, params.getFeeSchedule().getBaseFee());
        assertEquals(10_000L, params.getFeeSchedule().getFeeRatePerKb());
    }

    @Test
    public void stablecoinPolicyDelayCoversAFinalityWindow() {
        OrderMatchL1Params params = new OrderMatchL1Params();
        assertEquals(2 * params.getSlotsPerEpoch(), params.getStablecoinPolicyDelay(),
                "a policy must age at least two epochs before it binds value");
        assertTrue(params.getStablecoinPolicyDelay() > 1,
                "production ORDER must not use the 1-block test default");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> params.setStablecoinPolicyDelay(0));
    }

    @Test
    public void hardeningBindsFromGenesisOnTheFreshChain() {
        assertEquals(0L, OrderMatchL1Params.HARDENING_ACTIVATION_CHAINLENGTH);
        assertTrue(new OrderMatchL1Params().isHardeningActive(0L));
        assertTrue(new OrderMatchL1TestParams().isHardeningActive(0L));
        assertTrue(new OrderMatchL1Params().isHardeningActive(1L));
        assertTrue(new OrderMatchL1TestParams().isHardeningActive(1L));
    }

    @Test
    public void moneyFormatBindsFromGenesisOnTheFreshChain() {
        assertEquals(0L, OrderMatchL1Params.MONEY_FORMAT_ACTIVATION_CHAINLENGTH);
        assertTrue(new OrderMatchL1Params().isMoneyFormatActive(0L));
        assertTrue(new OrderMatchL1TestParams().isMoneyFormatActive(0L));
        assertTrue(new OrderMatchL1Params().isMoneyFormatActive(1L));
        assertTrue(new OrderMatchL1TestParams().isMoneyFormatActive(1L));
    }

    /**
     * The guard is what keeps the legacy branches from coming back by
     * accident: a non-zero activation height must stop startup, not silently
     * change consensus on one node.
     */
    @Test
    public void aNonZeroActivationHeightIsRefused() {
        OrderMatchL1Params hardening = new OrderMatchL1Params();
        hardening.setHardeningChainlength(1L);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> OrderMatchL1Params.validateActivationHeights(hardening));

        OrderMatchL1Params money = new OrderMatchL1Params();
        money.setMoneyFormatChainlength(1L);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> OrderMatchL1Params.validateActivationHeights(money));

        OrderMatchL1Params stablecoin = new OrderMatchL1Params();
        stablecoin.setStablecoinPolicyActivationChainlength(1L);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> OrderMatchL1Params.validateActivationHeights(stablecoin));
        assertTrue(new OrderMatchL1Params().isStablecoinPolicyActive(0L));

        assertTrue(new OrderMatchL1Params().isHardeningActive(0L),
                "a valid instance still passes the guard");
    }

    @Test
    public void securityBlockTypesAreAllowed() {
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_ACTION));
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_CLAIM));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_ACTION));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_CLAIM));
    }

    @Test
    public void predictionContractBlockTypesAreAllowed() {
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACT_EVENT));
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACT_EVENT));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL));
    }

    @Test
    public void rewardEligibilityPreservesTheLegacyOrderSet() {
        for (NetworkParameters params : List.of(new OrderMatchL1Params(), new OrderMatchL1TestParams())) {
            Set<BlockType> actual = new HashSet<>(ServiceBaseReward.rewardEligibleBlockTypes(params));
            actual.retainAll(params.getAllowedBlockTypes());

            EnumSet<BlockType> expected = EnumSet.allOf(BlockType.class);
            expected.remove(BlockType.BLOCKTYPE_BEACON);
            expected.remove(BlockType.BLOCKTYPE_NFT);
            expected.retainAll(params.getAllowedBlockTypes());

            assertEquals(expected, actual);
        }
    }

    @Test
    public void chainIdParticipatesInParameterIdentity() {
        OrderMatchL1Params a = new OrderMatchL1Params("order-a");
        OrderMatchL1Params b = new OrderMatchL1Params("order-b");
        assertEquals("Mainnet-order-a", a.getId());
        assertEquals("Mainnet-order-b", b.getId());
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a.genesisTag(), b.genesisTag());
    }

    @Test
    public void productionPinsShippedIssuanceKeyAtGenesis() throws Exception {
        OrderMatchL1Params params = new OrderMatchL1Params();
        String shipped = ChainIssuanceKey.read(ChainIssuanceKey.resourceFor(params));
        assertEquals(List.of(shipped), params.getIssuanceChainPubKeys(params.getChainId()),
                "ORDER production must commit its shipped issuance key in genesis-fixed parameters");
        assertEquals(1, params.getIssuanceChainSignersRequired());
    }
}
