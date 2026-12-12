package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-21 review item 3: the block merkle root commits transaction witness
 * fields, but a beacon has no use for them. A mutated dataSignature changed the
 * beacon hash while the proposer commitment stayed valid, producing a
 * higher-hash same-slot variant. Beacons must not carry witness fields.
 */
class BeaconWitnessRejectedTest {

    @Test
    void aBeaconTransactionWithADataSignatureIsInvalid() throws Exception {
        TestParams params = new TestParams();
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, new java.util.HashSet<>(), 1L).toByteArray());
        tx.setDataSignature(new byte[] { 9 });
        beacon.addTransaction(tx);

        ServiceBaseCheck check = new ServiceBaseCheck(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper());
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        assertThrows(InvalidTransactionDataException.class,
                () -> check.checkFullRewardSolidity(beacon, null, null, 0L, true, store));
        assertEquals(SolidityState.State.Invalid,
                check.checkFullRewardSolidity(beacon, null, null, 0L, false, store).getState());
    }
}
