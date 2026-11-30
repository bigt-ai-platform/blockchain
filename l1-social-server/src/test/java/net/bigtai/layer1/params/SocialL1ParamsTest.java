package net.bigtai.layer1.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    private static SocialL1NetworkConfiguration configuration(String net, String chainId) throws Exception {
        ServerConfiguration serverConfiguration = new ServerConfiguration();
        serverConfiguration.setNet(net);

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
