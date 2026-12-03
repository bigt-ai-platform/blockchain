package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * F3 (2026-12-04 review): EXIT eligibility read the block's own first
 * transaction as reward info. An EXIT's tx 0 is the exit payload, not a
 * {@code RewardInfo}, so the parse threw, the position became {@code -1}, and
 * the caller checked epoch 0 — every validator that joined later could never
 * exit and the slashed-at check was skipped.
 */
class ExitEligibilityAfterBootstrapTest {

    @Test
    void anExitUsesItsParentsChainPosition() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash genesis = Sha256Hash.of("genesis".getBytes());
        Sha256Hash beaconHash = Sha256Hash.of("beacon".getBytes());

        Block beacon = Block.setBlock7(params, genesis, genesis, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction rtx = new Transaction(params);
        rtx.setDataClassName("RewardInfo");
        rtx.setData(new RewardInfo(genesis, new HashSet<>(), 64L).toByteArray());
        beacon.addTransaction(rtx);

        Block exit = Block.setBlock7(params, beaconHash, beaconHash, BlockType.BLOCKTYPE_EXIT.name(), 0, 0);
        Transaction etx = new Transaction(params);
        etx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        etx.setData(new byte[] { 1, 2, 3 });
        exit.addTransaction(etx);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(beaconHash)).thenReturn(beacon);

        assertEquals(64L, StakeService.evaluationChainlength(exit, store),
                "an EXIT is evaluated at its parent's reward position, not epoch 0");
        assertEquals(64L / params.getSlotsPerEpoch(),
                StakeService.evaluationEpoch(exit, store, params.getSlotsPerEpoch()));
    }
}
