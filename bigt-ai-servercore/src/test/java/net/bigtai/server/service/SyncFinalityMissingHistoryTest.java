package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.store.BlockStoreInterface;

/**
 * Production-drill regression: a fresh node syncing a chain that has already
 * finalized must not treat the remote finalized checkpoint as a sibling fork
 * merely because its intermediate reward ancestors have not been downloaded
 * yet.
 */
class SyncFinalityMissingHistoryTest {

    private final TestParams params = new TestParams();

    @Test
    void missingIntermediateAncestryIsUnknownNotAConflict() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block remoteFinalized = beacon(Sha256Hash.of("local-genesis".getBytes()), 2L);
        Map<Sha256Hash, Block> known = new HashMap<>();
        known.put(remoteFinalized.getHash(), remoteFinalized);

        SyncBlockService service = service(store, known, Sha256Hash.of("local-genesis".getBytes()));
        assertFalse(conflicts(service, store, remoteFinalized.getHash()),
                "an unreadable intermediate ancestor must not block sync");
    }

    @Test
    void provenSiblingFinalityStillConflictsWhenBothChainsAreKnown() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block localGenesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        Block remoteGenesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 1);
        Map<Sha256Hash, Block> known = new HashMap<>();
        known.put(localGenesis.getHash(), localGenesis);
        known.put(remoteGenesis.getHash(), remoteGenesis);
        Block remoteFinalized = beacon(remoteGenesis.getHash(), 2L);
        known.put(remoteFinalized.getHash(), remoteFinalized);

        SyncBlockService service = service(store, known, localGenesis.getHash());
        assertFalse(localGenesis.getHash().equals(remoteGenesis.getHash()));
        assertTrue(conflicts(service, store, remoteFinalized.getHash()),
                "two known disconnected initial roots are a real finality conflict");
    }

    private Block beacon(Sha256Hash rewardParent, long chainlength) {
        Block b = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(rewardParent, new HashSet<>(), chainlength).toByteArray());
        b.addTransaction(tx);
        return b;
    }

    private SyncBlockService service(BlockStoreInterface store, Map<Sha256Hash, Block> known,
            Sha256Hash localFinalizedHash) throws Exception {
        BlockService blockService = mock(BlockService.class);
        when(blockService.getBlock(any(), eq(store))).thenAnswer(invocation -> {
            Object arg = invocation.getArgument(0);
            return known.get(arg);
        });
        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(store)).thenReturn(
                new CasperService.Checkpoint(localFinalizedHash, 0L));
        @SuppressWarnings("unchecked")
        ObjectProvider<CasperService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(casper);

        SyncBlockService service = new SyncBlockService();
        set(service, "blockService", blockService);
        set(service, "casperServiceProvider", provider);
        return service;
    }

    private boolean conflicts(SyncBlockService service, BlockStoreInterface store,
            Sha256Hash remoteFinalizedHash) throws Exception {
        GetTXRewardResponse response = new GetTXRewardResponse();
        response.setFinalizedBlockHash(remoteFinalizedHash.toString());
        Method m = SyncBlockService.class.getDeclaredMethod("finalityConflicts",
                String.class, GetTXRewardResponse.class, BlockStoreInterface.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(service, "peer", response, store);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
