package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * C1 (2026-12-09 review): on the {@code allowUnsolid} gossip/sync/Kafka/batch
 * paths, a {@code checkSolidity} exception was swallowed and the default
 * {@code Success} state was connected. The block was then stored solid=2, and
 * confirmation skipped re-checking it. A node that threw deferred while a node
 * that did not accepted, splitting balances.
 */
class BlockCheckExceptionIsNotSuccessTest {

    @Test
    void aThrowingSolidityCheckIsNeverStoredAsValid() throws Exception {
        NetworkParameters params = TestParams.get();
        ServerConfiguration cfg = mock(ServerConfiguration.class);
        when(cfg.isPrunedServermode()).thenReturn(false);

        Block block = Block.setBlock7(params, Sha256Hash.of("c1-prev".getBytes()),
                Sha256Hash.of("c1-prev".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        ThrowingBlockStoreService service = new ThrowingBlockStoreService(params, cfg);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> service.addNonChain(block, true, store, true, true),
                "an exception from checkSolidity must not be swallowed on the allowUnsolid path");
        assertEquals("c1-forced-check-failure", thrown.getMessage());
        verify(store, never()).put(any(Block.class));
        verify(store, never()).updateBlockEvaluationSolid(eq(block.getHash()), eq(2));
    }

    private static final class ThrowingBlockStoreService extends BlockStoreService {
        ThrowingBlockStoreService(NetworkParameters params, ServerConfiguration cfg) {
            this.networkParameters = params;
            this.serverConfiguration = cfg;
        }

        @Override
        protected ServiceBaseCheck newSolidityChecker() {
            return new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper) {
                @Override
                public SolidityState checkSolidity(Block candidate, boolean throwExceptions,
                        BlockStoreInterface candidateStore, boolean allowMissingPredecessor, boolean batch) {
                    throw new IllegalStateException("c1-forced-check-failure");
                }
            };
        }
    }
}
