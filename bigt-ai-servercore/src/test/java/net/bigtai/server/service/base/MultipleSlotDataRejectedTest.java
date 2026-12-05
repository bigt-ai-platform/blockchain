package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;

/**
 * VAL-2 (review 2026-12-05): validation used to read only the first SlotData,
 * while the fork-choice/justification readers take the first non-null one. A
 * second, unchecked SlotData could therefore carry votes nobody validated.
 */
class MultipleSlotDataRejectedTest {

    @Test
    void aBeaconWithTwoSlotDataTransactionsIsRejected() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        beacon.addTransaction(SlotDataCodec.toTransaction(params,
                new SlotData(32, 1, 0, genesis.getHash())));
        beacon.addTransaction(SlotDataCodec.toTransaction(params,
                new SlotData(32, 1, 0, genesis.getHash())));

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        assertFalse(check.verifyBeaconSlotData(beacon, mock(BlockStoreInterface.class)),
                "a second SlotData carrier must invalidate the beacon");
    }

}
