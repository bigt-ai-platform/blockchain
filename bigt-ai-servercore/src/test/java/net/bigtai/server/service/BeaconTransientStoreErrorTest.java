package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-5 (2026-12-04 review): a store failure while reading the beacon's reward
 * parent is missing chain state, not "this beacon has no parent".
 *
 * <p>{@code verifyProposerSignature} used to turn every exception into
 * {@code false}. The caller then fell through to the authenticity check and
 * finally returned {@code Invalid}, permanently rejecting a block the rest of
 * the mesh had confirmed. The predicate must instead surface a retryable
 * condition, which {@code checkSolidity} maps to {@code MissingCalculation}.
 */
class BeaconTransientStoreErrorTest {

    @Test
    void aParentReadFailureIsRetryableNotInvalid() throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Sha256Hash prev = Sha256Hash.of("reward-parent".getBytes(StandardCharsets.UTF_8));
        Block beacon = beacon(params, prev);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(prev)).thenThrow(new BlockStoreException("connection reset"));

        assertThrows(TransientCheckException.class,
                () -> check.verifyProposerSignature(beacon, store),
                "a read failure must not be reported as a negative election verdict");
    }

    @Test
    void aGenuinelyMissingParentStaysANegativeVerdict() throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Sha256Hash prev = Sha256Hash.of("reward-parent".getBytes(StandardCharsets.UTF_8));
        Block beacon = beacon(params, prev);

        // The store answers normally: the row is simply absent. This is the
        // ordinary out-of-order case and must remain a false verdict (the
        // dependency machinery defers on it), not a transient exception.
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(prev)).thenReturn(null);

        assertFalse(check.verifyProposerSignature(beacon, store));
    }

    private static Block beacon(NetworkParameters params, Sha256Hash prev) throws Exception {
        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), 5L).toByteArray());
        beacon.addTransaction(reward);

        SlotData sd = new SlotData(10L, 0L, 0L, prev);
        sd.setProposerSignature(new byte[] { 1 });
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return beacon;
    }
}
