package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.MempoolService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;

/**
 * F6/F7: connect evicts mempool transactions only after solidifyBlock succeeds,
 * and a remotely connected unconfirmed block marks its inputs spend-pending.
 */
class BlockStoreServiceConnectOrderTest {

    private static final TestParams PARAMS = new TestParams();

    private static void set(Object target, String name, Object value) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignore) {
                // keep walking
            }
        }
        throw new IllegalStateException("missing field " + name);
    }

    private static Block blockWithInput(Sha256Hash fundingBlock, Sha256Hash fundingTx) {
        Transaction tx = new Transaction(PARAMS);
        tx.addInput(fundingBlock, fundingTx, 0, new Script(new byte[] { 0x51 }));
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private static void invokeConnect(BlockStoreService service, Block block, SolidityState state,
            BlockStoreInterface store, ServiceBaseConnect connector) throws Exception {
        Method connect = BlockStoreService.class.getDeclaredMethod("connect", Block.class,
                SolidityState.class, BlockStoreInterface.class, ServiceBaseConnect.class);
        connect.setAccessible(true);
        try {
            connect.invoke(service, block, state, store, connector);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (e.getCause() instanceof Exception checked) {
                throw checked;
            }
            throw new RuntimeException(e.getCause());
        }
    }

    private static BlockStoreService service(MempoolService mempool) throws Exception {
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", PARAMS);
        set(service, "cacheBlockService", mock(CacheBlockService.class));
        set(service, "mempoolService", mempool);
        @SuppressWarnings("unchecked")
        ObjectProvider<net.bigtai.server.service.StakeService> noStake = mock(ObjectProvider.class);
        when(noStake.getIfAvailable()).thenReturn(null);
        set(service, "stakeServiceProvider", noStake);
        return service;
    }

    @Test
    void failedSolidifyDoesNotEvictOrMarkInputsSpendPending() throws Exception {
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreService service = service(mempool);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash fundingBlock = Sha256Hash.of("fund-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("fund-tx".getBytes());
        Block block = blockWithInput(fundingBlock, fundingTx);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(new UTXO());

        ServiceBaseConnect failing = new ServiceBaseConnect(null, PARAMS, null, null,
                new BlockTypeHandlerRegistry()) {
            @Override
            public void solidifyBlock(Block b, SolidityState solidityState, boolean setChainlengthSuccess,
                    BlockStoreInterface blockStore) {
                throw new IllegalStateException("handler failed during connect");
            }
        };

        assertThrows(IllegalStateException.class,
                () -> invokeConnect(service, block, SolidityState.getSuccessState(), store, failing));

        verify(mempool, never()).evictIncluded(any());
        verify(store, never()).updateTransactionOutputSpendPending(anyList());
    }

    @Test
    void successfulUnconfirmedConnectEvictsMempoolAndMarksInputsSpendPending() throws Exception {
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreService service = service(mempool);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash fundingBlock = Sha256Hash.of("fund-block-2".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("fund-tx-2".getBytes());
        Block block = blockWithInput(fundingBlock, fundingTx);
        UTXO funding = new UTXO();
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);
        when(store.getBlockEvaluationsByhashs(block.getHash()))
                .thenReturn(BlockEvaluation.build(block.getHash(), 0L, 1L, 0L, 0L, 2L, false));

        ServiceBaseConnect succeeding = new ServiceBaseConnect(null, PARAMS, null, null,
                new BlockTypeHandlerRegistry()) {
            @Override
            public void solidifyBlock(Block b, SolidityState solidityState, boolean setChainlengthSuccess,
                    BlockStoreInterface blockStore) {
                // connects successfully
            }
        };

        invokeConnect(service, block, SolidityState.getSuccessState(), store, succeeding);

        verify(mempool).evictIncluded(block);
        verify(store).updateTransactionOutputSpendPending(List.of(funding));
    }
}
