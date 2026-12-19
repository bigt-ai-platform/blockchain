package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * C2: confirmation and unwind write paths must abort on non-deterministic
 * failures instead of logging and continuing, so one node can never commit a
 * partial stake, leak or slash state that differs from its peers.
 */
class ConsensusWriteFailureAbortsTest {

    @Test
    void applyUnconfirmedAbortsOnANonStoreLeakRevertFailure() throws Exception {
        TestParams params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0L, true);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 10L, List.of());
        store.putBlock(beacon, 10L, true);
        BlockWrap wrap = new BlockWrap(beacon, store.proxy().getBlockEvaluationsByhashs(beacon.getHash()),
                params);

        CasperService failingRevert = new CasperService() {
            @Override
            public void revertInactivityLeak(Block boundaryBeacon, BlockStoreInterface s) {
                throw new IllegalStateException("injected non-store revert failure");
            }
        };
        StakeService stake = new StakeService();

        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyUnconfirmed(stake, failingRevert, List.of(wrap), 32L,
                        store.proxy()),
                "a partial leak revert must abort the unwind, not be skipped");
    }

    @Test
    void applyConfirmedAbortsOnANonStoreWithdrawalFailure() throws Exception {
        TestParams params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0L, true);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 10L, List.of());
        store.putBlock(beacon, 10L, true);

        StakeService failingWithdrawals = new StakeService() {
            @Override
            public void processWithdrawalsThrough(long safeEpoch, CasperService casperService,
                    Block confirmingBeacon, BlockStoreInterface s) {
                throw new IllegalStateException("injected non-store withdrawal failure");
            }
        };

        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyConfirmed(failingWithdrawals, List.of(),
                        4L, params.getSlotsPerEpoch(), 4L, beacon, store.proxy()),
                "a partial withdrawal release must abort the confirmation");
    }

    @Test
    void bondReleasedOnAncestryAbortsOnAGenericReadFailure() {
        TestParams params = TestParams.get();
        BlockStoreInterface failing = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("toString".equals(name)) {
                            return "failing-bond-store";
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(name)) {
                            return proxy == args[0];
                        }
                        if ("getRewardChainLength".equals(name)) {
                            throw new IllegalStateException("injected generic ancestry read failure");
                        }
                        Class<?> type = method.getReturnType();
                        if (type == boolean.class) {
                            return false;
                        }
                        if (type == long.class) {
                            return -1L;
                        }
                        if (type == int.class) {
                            return 0;
                        }
                        if (type == List.class) {
                            return new ArrayList<>();
                        }
                        if (type == Map.class) {
                            return new HashMap<>();
                        }
                        return null;
                    }
                });

        assertThrows(TransientCheckException.class,
                () -> StakeService.bondReleasedOnAncestry(new byte[] { 1, 2, 3 },
                        Sha256Hash.of("generation".getBytes()), Sha256Hash.of("anchor".getBytes()),
                        failing),
                "an unreadable release ancestry is missing chain state, not a no-release verdict");
    }
}
