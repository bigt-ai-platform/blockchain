package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * N2 (2026-12-25 review): an L1 self-anchor checkpoint is derived from the
 * block's own branch reward ancestry, never from this node's confirmed-reward
 * table. Two nodes on different local forks must reach the same branch
 * verdict; missing ancestry defers; a checkpoint that differs from the branch
 * is rejected.
 */
class L1SelfAnchorBranchCheckpointTest {

    @BeforeEach
    void clearRewardStepCache() {
        net.bigtai.server.service.base.SettlementReferences.clearRewardStepCacheForTest();
    }

    private static Block rewardBeacon(TestParams params, Sha256Hash prevReward, long chainlength) {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), chainlength, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        beacon.addTransaction(tx);
        return beacon;
    }

    private static BlockStoreInterface store(TestParams params, Map<Sha256Hash, Block> blocks,
            Sha256Hash localForkAtHeight) {
        return store(params, blocks, 8L, localForkAtHeight);
    }

    private static BlockStoreInterface store(TestParams params, Map<Sha256Hash, Block> blocks,
            long localForkHeight, Sha256Hash localForkAtHeight) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L1SelfAnchorBranchCheckpointTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getRewardConfirmedAtHeight": {
                            long height = (Long) args[0];
                            if (localForkAtHeight != null && height == localForkHeight) {
                                TXReward fork = new TXReward();
                                fork.setBlockHash(localForkAtHeight);
                                fork.setChainLength(height);
                                return fork;
                            }
                            return null;
                        }
                        default:
                            Class<?> rt = method.getReturnType();
                            if (!rt.isPrimitive()) {
                                return null;
                            }
                            if (rt == boolean.class) {
                                return false;
                            }
                            if (rt == long.class) {
                                // A missing durable txreward row reports -1; the
                                // reward step then defers instead of reading it
                                // as a genesis (chainlength 0) row.
                                return -1L;
                            }
                            if (rt == int.class) {
                                return 0;
                            }
                            return null;
                    }
                });
    }

    private static Sha256Hash checkpointAtEpoch(L1CrosstangleHandler handler, long epoch,
            Sha256Hash candidate, Sha256Hash branchAnchor, BlockStoreInterface store) throws Exception {
        Method m = L1CrosstangleHandler.class.getDeclaredMethod("chainCheckpointAtEpoch",
                long.class, Sha256Hash.class, Sha256Hash.class, BlockStoreInterface.class);
        m.setAccessible(true);
        try {
            return (Sha256Hash) m.invoke(handler, epoch, candidate, branchAnchor, store);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error er) {
                throw er;
            }
            throw e;
        }
    }

    @Test
    void differentLocalForksYieldTheSameBranchCheckpointAndForgedCheckpointIsRejected()
            throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b1 = rewardBeacon(params, genesis.getHash(), 8L);
        Block b2 = rewardBeacon(params, b1.getHash(), 16L);
        Block b3 = rewardBeacon(params, b2.getHash(), 24L);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(b1.getHash(), b1);
        blocks.put(b2.getHash(), b2);
        blocks.put(b3.getHash(), b3);

        BlockStoreInterface storeX = store(params, blocks,
                Sha256Hash.of("local-fork-x".getBytes()));
        BlockStoreInterface storeY = store(params, blocks,
                Sha256Hash.of("local-fork-y".getBytes()));
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);

        Sha256Hash onX = checkpointAtEpoch(handler, 1L, b1.getHash(), b3.getHash(), storeX);
        Sha256Hash onY = checkpointAtEpoch(handler, 1L, b1.getHash(), b3.getHash(), storeY);
        assertEquals(b1.getHash(), onX,
                "the branch checkpoint wins over this node's local confirmed reward");
        assertEquals(onX, onY,
                "two nodes on different local forks reach the same branch checkpoint verdict");

        // A forged checkpoint claim at the same epoch is a proven mismatch.
        assertThrows(BlockInvalidException.class,
                () -> checkpointAtEpoch(handler, 1L,
                        Sha256Hash.of("forged-checkpoint".getBytes()), b3.getHash(), storeX),
                "a checkpoint that differs from the branch must be rejected");

        // Epoch 0 is also branch-independent: a node whose local reward row at
        // height 0 names a different fork still derives the chain genesis.
        BlockStoreInterface forkedAtGenesis = store(params, blocks, 0L,
                Sha256Hash.of("local-genesis-fork".getBytes()));
        assertEquals(genesis.getHash(),
                checkpointAtEpoch(handler, 0L, genesis.getHash(), b3.getHash(), forkedAtGenesis),
                "epoch 0 must use the deterministic genesis, not a local reward row");
    }

    @Test
    void epochZeroValidatorSetFallsBackToGenesisSegmentNotARecoveryCheckpoint()
            throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey genesisKey = PQKey.createNew();
        PQKey recoveryKey = PQKey.createNew();
        ValidatorSetSnapshot genesisSet = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(genesisKey.getPubKey(), BigInteger.TEN)));
        ValidatorSetSnapshot recoverySet = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(recoveryKey.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("self-anchor-epoch-zero-genesis".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("self-anchor-epoch-zero-recovery-5".getBytes());
        params.setBridgeBootstrapStates(Map.of(params.getChainId(),
                "0:" + cp0 + ":" + Utils.HEX.encode(genesisSet.toByteArray())
                        + "|5:" + cp5 + ":"
                        + Utils.HEX.encode(recoverySet.toByteArray())));
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(),
                params);
        // The store has no genesis active stake set, so the epoch-0 fallback
        // must select the configured epoch-0 segment, never the recovery set.
        BlockStoreInterface emptyActive = store(params, new HashMap<>(), null);
        Method method = L1CrosstangleHandler.class.getDeclaredMethod("chainValidatorSetAt",
                long.class, Sha256Hash.class, BlockStoreInterface.class);
        method.setAccessible(true);
        ValidatorSetSnapshot resolved = (ValidatorSetSnapshot) method.invoke(handler, 0L, cp0,
                emptyActive);
        assertEquals(genesisSet.getHash(), resolved.getHash(),
                "epoch-0 validation must use the configured epoch-0 genesis segment, "
                        + "not the highest configured recovery checkpoint");
    }

    @Test
    void missingAncestryDefersInsteadOfReadingLocalConfirmedReward() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b1 = rewardBeacon(params, genesis.getHash(), 8L);
        Block b2 = rewardBeacon(params, b1.getHash(), 16L);
        Block b3 = rewardBeacon(params, b2.getHash(), 24L);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        // Intermediate reward block b2 is missing from this node.
        blocks.put(b1.getHash(), b1);
        blocks.put(b3.getHash(), b3);

        BlockStoreInterface missing = store(params, blocks,
                Sha256Hash.of("local-fork-with-block-2".getBytes()));
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);

        assertThrows(VerificationException.MissingDependencyException.class,
                () -> checkpointAtEpoch(handler, 1L, b1.getHash(), b3.getHash(), missing),
                "missing reward ancestry must defer, not be answered by local confirmed state");
    }
}
