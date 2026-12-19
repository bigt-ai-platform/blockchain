package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * A missing block inside the fixed RANDAO vote window is missing chain state.
 * It must defer the election seed instead of silently falling back to the
 * chain-independent deterministic seed on this node only.
 */
class RandaoSeedMissingBlockDefersTest {

    @Test
    void aMissingBlockBetweenTheAnchorAndTheFixedWindowDefersTheSeed() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        Block tip = support.chainWithRandao(7);
        long spe = support.spe;
        long missingChainlength = 6L * spe;
        Block missing = null;
        for (Block b : support.blocks.values()) {
            try {
                RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
                if (ri != null && ri.getChainlength() == missingChainlength) {
                    missing = b;
                    break;
                }
            } catch (Exception ignore) {
                // genesis / non-reward block
            }
        }
        assertNotNull(missing, "precondition: fixture has the block at the fixed window edge");
        support.blocks.remove(missing.getHash());

        // slot epoch 7 on an anchor at chainlength 8*S-1 fixes the vote window
        // at chainlength 6*S-1; the missing block at 6*S lies between the anchor
        // and that fixed position, on the walk down to it.
        long slot = 7L * spe + 1L;
        assertThrows(TransientCheckException.class,
                () -> RandaoService.seedForAncestry(tip, slot, spe, support.store()),
                "a node missing ancestry inside the fixed window must defer, not derive another seed");
    }

    @Test
    void anAnchorWithoutARewardChainlengthFactDefersProposalAndVerification() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        // A non-reward block (no RewardInfo): neither the store row nor the
        // block itself carries a reward-chainlength fact.
        Block anchor = Block.setBlock7(support.params, support.genesis.getHash(),
                support.genesis.getHash(), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        support.blocks.put(anchor.getHash(), anchor);
        long slot = 7L * support.spe + 1L;

        assertThrows(TransientCheckException.class,
                () -> RandaoService.seedForAncestry(anchor, slot, support.spe, support.store()),
                "the production strict seed entry must defer without a chain position");

        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new TXReward(anchor.getHash(), true, false, null, null, 1L));
        SlotService slotService = new SlotService();
        set(slotService, "networkParameters", support.params);
        set(slotService, "cacheBlockService", cache);
        assertThrows(TransientCheckException.class,
                () -> slotService.selectProposer(slot, support.store()),
                "proposal election must defer rather than use a chain-independent fallback seed");

        ServiceBaseCheck check = support.check();
        Block candidate = support.signedBeacon(anchor, slot, 5L, 7, support.deterministicKey(1),
                java.util.Collections.emptyList());
        assertThrows(TransientCheckException.class,
                () -> check.verifyProposerSignature(candidate, support.store()),
                "verification must defer on the same absent chain fact");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
