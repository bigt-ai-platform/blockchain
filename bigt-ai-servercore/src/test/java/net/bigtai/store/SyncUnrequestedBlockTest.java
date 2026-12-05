package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.SyncBlockService;

/**
 * R7 (2026-12-04 review): sync ingested whatever a peer returned, and any
 * genesis-type block was stored solid+confirmed regardless of which chain it
 * belonged to.
 *
 * <ul>
 *   <li>A hash-list fetch must accept only the hashes it asked for.</li>
 *   <li>Only THIS chain's root may be stored as a genesis; a foreign root must
 *       not become our chain's confirmed genesis.</li>
 * </ul>
 */
class SyncUnrequestedBlockTest {

    @Test
    void onlyRequestedHashesAreAccepted() {
        NetworkParameters params = TestParams.get();
        Block requested = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Block unsolicited = Block.setBlock7(params, Sha256Hash.of("other".getBytes()),
                Sha256Hash.of("other".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);

        Set<Sha256Hash> pending = new HashSet<>();
        pending.add(requested.getHash());

        assertTrue(SyncBlockService.wasRequested(pending, requested));
        assertFalse(SyncBlockService.wasRequested(pending, unsolicited),
                "a peer may not inject a block this fetch did not ask for");
    }

    @Test
    void aForeignGenesisTypeBlockIsNotStoredAsOurRoot() throws Exception {
        NetworkParameters params = TestParams.get();
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        ServerConfiguration cfg = mock(ServerConfiguration.class);
        when(cfg.isPrunedServermode()).thenReturn(false);
        set(service, "serverConfiguration", cfg);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block foreign = Block.setBlock7(params, Sha256Hash.of("foreign-prev".getBytes()),
                Sha256Hash.of("foreign-prev".getBytes()), BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);

        service.addFromSync(foreign, true, store);

        verify(store, never()).put(any(Block.class));
        verify(store, never()).updateBlockEvaluationConfirmed(any(), org.mockito.ArgumentMatchers.eq(true));
    }

    @Test
    void theLocalGenesisIsStillAccepted() throws Exception {
        NetworkParameters params = TestParams.get();
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        ServerConfiguration cfg = mock(ServerConfiguration.class);
        when(cfg.isPrunedServermode()).thenReturn(false);
        set(service, "serverConfiguration", cfg);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block genesis = UtilGeneseBlock.createGenesis(params);

        service.addFromSync(genesis, true, store);

        verify(store).put(genesis);
        verify(store).updateBlockEvaluationSolid(genesis.getHash(), 2);
        verify(store).updateBlockEvaluationConfirmed(genesis.getHash(), true);
    }

    @Test
    void aTamperedBeaconBodyIsRejectedBeforeItCanTakeAQueueSlot() throws Exception {
        NetworkParameters params = TestParams.get();
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        ServerConfiguration cfg = mock(ServerConfiguration.class);
        when(cfg.isPrunedServermode()).thenReturn(false);
        set(service, "serverConfiguration", cfg);

        Block beacon = Block.setBlock7(params, Sha256Hash.of("parent".getBytes()),
                Sha256Hash.of("parent".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        beacon.addTransaction(new net.bigtai.core.Transaction(params));
        set(beacon, "merkleRoot", Sha256Hash.of("tampered".getBytes()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.MerkleRootMismatchException.class,
                () -> service.addFromSync(beacon, true, store));
        verify(store, never()).put(any(Block.class));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
