package net.bigtai.layer1.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.EnumSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.l1.social.SocialL1NetworkConfiguration;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

/**
 * L1-SOCIAL chain identity: the parameter classes pin the allowed block types
 * of the chain (layers.md §"L1-social") and the network configuration maps
 * SERVER_NET onto the right params with the CHAIN_ID env value.
 */
public class SocialL1ParamsTest {

    private static final EnumSet<BlockType> SOCIAL_BLOCK_TYPES = EnumSet.of(
            BlockType.BLOCKTYPE_INITIAL,
            BlockType.BLOCKTYPE_TRANSFER,
            BlockType.BLOCKTYPE_BEACON,
            BlockType.BLOCKTYPE_USERDATA,
            BlockType.BLOCKTYPE_CROSSTANGLE,
            BlockType.BLOCKTYPE_STAKE,
            BlockType.BLOCKTYPE_SLASHING,
            BlockType.BLOCKTYPE_EXIT);

    @Test
    public void testMainParamsBlockTypes() {
        assertEquals(SOCIAL_BLOCK_TYPES, new SocialL1Params().getAllowedBlockTypes());
    }

    @Test
    public void testTestParamsBlockTypes() {
        assertEquals(SOCIAL_BLOCK_TYPES, new SocialL1TestParams().getAllowedBlockTypes());
    }

    @Test
    public void testGenesisDoesNotMint() {
        assertFalse(new SocialL1Params().genesisMintsBIG());
        assertFalse(new SocialL1TestParams().genesisMintsBIG());
    }

    /**
     * 2026-12-20 review items 12-13: SOCIAL's single-proposer election and
     * fee-free rule are CHAIN parameters (not node-local properties), so every
     * node derives the same proposer and fee verdict.
     */
    @Test
    public void consensusClockAndFeeAreChainParameters() {
        SocialL1Params params = new SocialL1Params();
        assertTrue(params.isSingleProposer());
        assertEquals(12_000L, params.getSlotIntervalMs());
        assertEquals(0L, params.getDefaultFee());
        assertEquals(0L, new SocialL1TestParams().getDefaultFee());
        assertFalse(params.isFeeScheduleActive(), "SOCIAL stays explicitly fee-free");
        assertFalse(new SocialL1TestParams().isFeeScheduleActive());
    }

    @Test
    public void testChainIdDefaultsToSocial() {
        assertEquals("SOCIAL", new SocialL1Params().getChainId());
        assertEquals("SOCIAL", new SocialL1TestParams().getChainId());
    }

    @Test
    public void testChainIdOverride() {
        assertEquals("SOCIAL-TEST-1", new SocialL1Params("SOCIAL-TEST-1").getChainId());
        assertEquals("SOCIAL-TEST-1", new SocialL1TestParams("SOCIAL-TEST-1").getChainId());
    }

    @Test
    public void testNetworkConfigurationSelectsTestParams() throws Exception {
        SocialL1NetworkConfiguration config = configuration("Test", "SOCIAL-LOCAL");
        NetworkParameters params = config.networkParameters();
        assertTrue(params instanceof SocialL1TestParams, "SERVER_NET=Test must select the test params");
        assertEquals("SOCIAL-LOCAL", params.getChainId());
    }

    @Test
    public void testNetworkConfigurationSelectsMainParams() throws Exception {
        SocialL1NetworkConfiguration config = configuration("main", "SOCIAL");
        NetworkParameters params = config.networkParameters();
        assertTrue(params instanceof SocialL1Params, "non-test SERVER_NET must select the main params");
        assertFalse(params instanceof SocialL1TestParams);
        assertEquals("SOCIAL", params.getChainId());
    }

    @Test
    public void chainIdParticipatesInParameterIdentity() {
        SocialL1Params a = new SocialL1Params("SOCIAL");
        SocialL1Params b = new SocialL1Params("SOCIAL-B");
        assertEquals("Mainnet-SOCIAL", a.getId());
        assertEquals("Mainnet-SOCIAL-B", b.getId());
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a.genesisTag(), b.genesisTag());
    }

    private static SocialL1NetworkConfiguration configuration(String net, String chainId) throws Exception {
        ServerConfiguration serverConfiguration = new ServerConfiguration();
        serverConfiguration.setNet(net);
        // SOCIAL is a single-proposer chain, so its production parameters
        // require the node property to confirm that value.
        serverConfiguration.setSingleProposer(true);

        SocialL1NetworkConfiguration config = new SocialL1NetworkConfiguration();
        Field sf = SocialL1NetworkConfiguration.class.getDeclaredField("serverConfiguration");
        sf.setAccessible(true);
        sf.set(config, serverConfiguration);
        Field cf = SocialL1NetworkConfiguration.class.getDeclaredField("chainId");
        cf.setAccessible(true);
        cf.set(config, chainId);
        return config;
    }
}
