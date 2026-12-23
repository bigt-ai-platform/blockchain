package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-2 (review 2026-12-05): a STAKE confirmed but deferred by the churn cap has
 * no bond row yet. Its output must stay guarded while the transition is still
 * queued, or the owner can spend it and the later apply writes no bond — leaving
 * election weight that cannot be slashed.
 */
class PendingStakeBondGuardTest {

    @Test
    void aConfirmedStakeWithAPendingTransitionStaysGuarded() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = Block.createBlock(params, genesis, genesis);
        stake.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(params);
        tx.addOutput(TransactionOutput.fromCoinKey(params, tx,
                Coin.valueOf(StakeService.MIN_STAKE.longValue(), NetworkParameters.BIGT_AI_TOKENID),
                PQKey.createNew()));
        stake.addTransaction(tx);

        assertTrue(StakeService.isGuardedBondOutput(stake.getHash(), tx.getHash(), 0,
                store(stake, tx, true), params.getSlotsPerEpoch()),
                "a deferred STAKE bond must not be spendable");
        assertFalse(StakeService.isGuardedBondOutput(stake.getHash(), tx.getHash(), 0,
                store(stake, tx, false), params.getSlotsPerEpoch()),
                "without a pending transition the confirmed row is authoritative");
    }

    private static BlockStoreInterface store(Block stake, Transaction tx, boolean pending) {
        elems(stake, tx);
        return (BlockStoreInterface) Proxy.newProxyInstance(
                PendingStakeBondGuardTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getStakeBondByOutput":
                            return null;
                        case "get":
                            return stake.getHash().equals(args[0]) ? stake : null;
                        case "getBlockEvaluationsByhashs":
                            return net.bigtai.core.BlockEvaluation.build(
                                    stake.getHash(), 0, 0, 0, 0, 0, true);
                        case "getRewardChainLength":
                            return 1L;
                        case "getRewardConfirmedAtHeight":
                            return new net.bigtai.core.TXReward(stake.getHash(), true, false,
                                    Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 1L);
                        case "getConfirmingBeacon":
                            return null;
                        case "getPosStateByServicePrefix": {
                            java.util.Map<String, byte[]> pendingRows = new java.util.HashMap<>();
                            if (pending && PosTransitionService.SERVICE.equals(args[0])
                                    && PosTransitionService.PENDING_PREFIX.equals(args[1])) {
                                String beaconHex = net.bigtai.core.Utils.HEX.encode(
                                        Sha256Hash.of("confirming-beacon".getBytes()).getBytes());
                                String stakeHex = net.bigtai.core.Utils.HEX.encode(stake.getHash().getBytes());
                                pendingRows.put(PosTransitionService.PENDING_PREFIX + beaconHex + "_" + stakeHex,
                                        new byte[] { 0, 0, 1 }); // churn-deferred flag
                            }
                            return pendingRows;
                        }
                        case "getPosState":
                            return null;
                        case "toString":
                            return "pending-stake-store";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == long.class) {
                                return 0L;
                            }
                            if (method.getReturnType() == int.class) {
                                return 0;
                            }
                            return null;
                    }
                });
    }

    private static void elems(Block stake, Transaction tx) {
        // Keep the locals referenced; the proxy closes over them.
        assert stake != null && tx != null;
    }
}
