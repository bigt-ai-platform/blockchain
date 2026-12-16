package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.utils.Json;

/**
 * Latest review item 2 end-to-end regression: deterministic invalidity thrown
 * from the real ServiceBaseCheck validation entry points (as BlockStoreException
 * subclasses or wrapped by a catch-all) is classified CONSENSUS_INVALID, turns
 * a reconnect into a quarantine candidate, and leaves a durable rejection that
 * survives retry, restart and redelivery. A genuine store I/O failure stays
 * retryable and is never recorded as a verdict.
 */
class BlockInvalidVerdictEndToEndTest {

    private final NetworkParameters params = TestParams.get();
    private final Block genesis = UtilGeneseBlock.createGenesis(params);

    @Test
    void invalidExitIsQuarantinedAndStaysRejectedAcrossRetryAndRestart() throws Exception {
        PQKey key = PQKey.createNew();
        Block exit = BranchFactTestSupport.exitBlock(params, genesis, key.getPubKey(), 1);
        Throwable failure = validateExit(exit, healthyStore().proxy());
        assertConsensusInvalid(failure);
        assertQuarantinedAcrossRetryAndRestart(exit, () -> validateExit(exit, healthyStore().proxy()), failure);
    }

    @Test
    void invalidStakeIsQuarantinedAndStaysRejectedAcrossRetryAndRestart() throws Exception {
        PQKey depositor = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, depositor,
                StakeService.MIN_STAKE, 1);
        Throwable failure = validateStake(stake, healthyStore().proxy());
        assertConsensusInvalid(failure);
        assertQuarantinedAcrossRetryAndRestart(stake, () -> validateStake(stake, healthyStore().proxy()), failure);
    }

    @Test
    void invalidBeaconIsQuarantinedAndStaysRejectedAcrossRetryAndRestart() throws Exception {
        Block beacon = beaconWithNegativeHeight();
        Throwable failure = validateBeacon(beacon, healthyStore().proxy());
        assertConsensusInvalid(failure);
        assertQuarantinedAcrossRetryAndRestart(beacon, () -> validateBeacon(beacon, healthyStore().proxy()), failure);
    }

    @Test
    void snapshotReadFailureDuringSlashingValidationIsRetryableAndNotQuarantined() throws Exception {
        Block evidenceParent = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                java.util.List.of());
        Block b1 = evidenceBeacon(evidenceParent, 8L);
        Block b2 = evidenceBeacon(evidenceParent, 8L);
        Block slashing = proposalSlashingBlock(evidenceParent, b1, b2);

        BranchTestStore backing = healthyStore();
        backing.putBlock(evidenceParent, 1L, true);
        backing.putBlock(slashing, 2L, true);
        BlockStoreInterface failing = (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("get".equals(method.getName()) && args != null && args.length == 1
                            && evidenceParent.getHash().equals(args[0])) {
                        throw new BlockStoreException(new java.io.IOException("snapshot parent read failed"));
                    }
                    if ("toString".equals(method.getName())) {
                        return "SnapshotFailingStore";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("getParams".equals(method.getName())) {
                        return params;
                    }
                    if ("getBlockWrap".equals(method.getName())) {
                        Block b = backing.blocks.get((Sha256Hash) args[0]);
                        return b == null ? null : new net.bigtai.server.core.BlockWrap(b,
                                net.bigtai.core.BlockEvaluation.build(b.getHash(), b.getHeight(), 1L,
                                        0L, 0L, 2L, true), params);
                    }
                    if ("isBlockPruned".equals(method.getName())) {
                        return false;
                    }
                    if ("getRewardChainLength".equals(method.getName())) {
                        return 1L;
                    }
                    return null;
                });

        Throwable failure = validateSlashing(slashing, failing);
        assertEquals(ServiceVerifyReward.FailureVerdict.RETRYABLE,
                ServiceVerifyReward.classifyFailure(failure),
                "a snapshot/parent read failure during SLASHING validation must stay retryable: " + failure);
        assertFalse(BlockStoreService.isConsensusInvalid(slashing, backing.proxy()),
                "a retryable slashing snapshot failure must not become a permanent consensus verdict");
        assertFalse(BlockStoreService.isRejected(slashing, backing.proxy()),
                "a retryable slashing snapshot failure must not record a rejection");

        ServiceVerifyReward.ReorgOutcome outcome = reconnectAttempt(slashing, failure);
        assertTrue(outcome.reconnectFailed());
        assertNull(outcome.rejected(),
                "a retryable slashing snapshot failure must not yield a rejection candidate");
        assertNull(outcome.rejectionReason());
    }

    @Test
    void storeIoFailureDuringBeaconValidationIsRetryableAndNotQuarantined() throws Exception {
        Block beacon = beaconWithNegativeHeight();
        BranchTestStore broken = healthyStore();
        BlockStoreInterface failing = (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        throw new BlockStoreException(new java.io.IOException("read failed"));
                    }
                    if ("toString".equals(method.getName())) {
                        return "FailingStore";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    return null;
                });
        Throwable failure = validateBeacon(beacon, failing);
        assertEquals(ServiceVerifyReward.FailureVerdict.RETRYABLE,
                ServiceVerifyReward.classifyFailure(failure),
                "a store read failure during beacon validation must stay retryable: " + failure);
        assertFalse(BlockStoreService.isConsensusInvalid(beacon, broken.proxy()),
                "a retryable store failure must not become a permanent consensus verdict");
    }

    private void assertConsensusInvalid(Throwable failure) {
        assertEquals(ServiceVerifyReward.FailureVerdict.CONSENSUS_INVALID,
                ServiceVerifyReward.classifyFailure(failure),
                "a deterministic validation failure must classify as consensus invalid: " + failure);
    }

    private void assertQuarantinedAcrossRetryAndRestart(Block invalid, Validation retry,
            Throwable failure) throws Exception {
        BranchTestStore store = healthyStore();
        // The production reconnect outcome must hand back the block as a
        // quarantine candidate, not a retryable reconnect failure.
        ServiceVerifyReward.ReorgOutcome outcome = reconnectAttempt(invalid, failure);
        assertTrue(outcome.reconnectFailed());
        assertNotNull(outcome.rejected(),
                "a deterministic validation failure must yield a quarantine candidate");
        assertNotNull(outcome.rejectionReason());
        BlockStoreService.markConsensusInvalid(invalid, store.proxy(),
                outcome.rejectionReason());

        BlockStoreInterface proxy = store.proxy();
        assertTrue(BlockStoreService.isConsensusInvalid(invalid, proxy));
        assertTrue(BlockStoreService.isRejected(invalid, proxy));

        // Retry: revalidation still classifies the block as invalid and the
        // durable verdict remains (no archive/resurrection).
        Throwable retryFailure = retry.validate();
        assertConsensusInvalid(retryFailure);
        assertTrue(BlockStoreService.isRejected(invalid, proxy));

        // Restart: a new store over the same durable tables still has both the
        // context-bound verdict and the exact-wire rejection.
        BranchTestStore restarted = new BranchTestStore(params);
        restarted.blocks.putAll(store.blocks);
        restarted.pos.putAll(store.pos);
        BlockStoreInterface restartedProxy = restarted.proxy();
        assertTrue(BlockStoreService.isConsensusInvalid(invalid, restartedProxy),
                "context-bound verdict must survive restart");
        assertTrue(BlockStoreService.isRejected(invalid, restartedProxy),
                "exact-wire rejection must survive restart");

        // Redelivery after restart must not re-queue or store the block.
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        assertFalse(service.addNonChain(invalid, false, restartedProxy),
                "rejected block must not be accepted on redelivery after restart");
        assertNull(restarted.blocks.get(invalid.getHash()),
                "rejected block bytes must not enter the store again");
    }

    private ServiceVerifyReward.ReorgOutcome reconnectAttempt(Block invalid, Throwable failure)
            throws Exception {
        Block head = Block.createBlock(params, genesis, genesis);
        head.setBlockType(BlockType.BLOCKTYPE_BEACON);
        head.setHeight(1);
        head.setLastMiningRewardBlock(1);
        head.setTime(genesis.getTimeSeconds() + 1);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(), 1).toByteArray());
        head.addTransaction(tx);
        head.invalidateTransactionHashes();

        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0, true);
        store.putBlock(head, 1, false);
        TXReward tip = new TXReward();
        tip.setBlockHash(genesis.getHash());
        tip.setChainLength(0L);
        store.maxConfirmedReward = tip;

        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class),
                params, mock(CacheBlockService.class), Json.jsonmapper()) {
            @Override
            public Block findSplit(Block newChainHead, Block oldChainHead, BlockStoreInterface s) {
                return genesis;
            }

            @Override
            protected LinkedList<Block> getPartialChain(Block higher, Block lower,
                    BlockStoreInterface s) {
                LinkedList<Block> out = new LinkedList<>();
                if (higher.getHash().equals(head.getHash())) {
                    out.add(head);
                }
                return out;
            }

            @Override
            protected SolidityState probeWinnerSolidity(Block winning, BlockStoreInterface s) {
                return SolidityState.getSuccessState();
            }

            @Override
            public void verifyRewardChainConfirmReferenced(Block block, BlockStoreInterface s)
                    throws BlockStoreException {
                if (failure instanceof BlockStoreException checked) {
                    throw checked;
                }
                if (failure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new RuntimeException(failure);
            }
        };
        return verifier.handleNewBestChainAttempt(head, store.proxy(), null, false);
    }

    private BranchTestStore healthyStore() {
        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0, true);
        return store;
    }

    private Throwable validateExit(Block exit, BlockStoreInterface store) {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        try {
            check.checkChainSolidity(exit, true, store);
            throw new AssertionError("invalid EXIT block must be rejected");
        } catch (Throwable t) {
            return t;
        }
    }

    private Throwable validateSlashing(Block slashing, BlockStoreInterface store) {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        try {
            check.checkChainSolidity(slashing, true, store);
            throw new AssertionError("SLASHING block validation should not succeed without its snapshot");
        } catch (Throwable t) {
            return t;
        }
    }

    private Block evidenceBeacon(Block parent, long slot) throws Exception {
        Block beacon = Block.createBlock(params, parent, parent);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        beacon.setHeight(1);
        beacon.setTime(parent.getTimeSeconds() + 1);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(1L);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        beacon.addTransaction(rewardTx);
        SlotData sd = new SlotData(slot, slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));
        beacon.invalidateTransactionHashes();
        return beacon;
    }

    private Block proposalSlashingBlock(Block parent, Block b1, Block b2) throws Exception {
        Block slashing = Block.createBlock(params, parent, parent);
        slashing.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        slashing.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("proposal", Boolean.TRUE);
        data.put("beacon1", StakeService.evidenceBeaconHex(b1));
        data.put("beacon2", StakeService.evidenceBeaconHex(b2));
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        slashing.addTransaction(tx);
        slashing.invalidateTransactionHashes();
        return slashing;
    }

    private Throwable validateStake(Block stake, BlockStoreInterface store) {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        try {
            check.checkChainSolidity(stake, true, store);
            throw new AssertionError("invalid STAKE block must be rejected");
        } catch (Throwable t) {
            return t;
        }
    }

    private Block beaconWithNegativeHeight() throws Exception {
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        beacon.setHeight(-1);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(), -1L).toByteArray());
        beacon.addTransaction(tx);
        beacon.invalidateTransactionHashes();
        return beacon;
    }

    private Throwable validateBeacon(Block beacon, BlockStoreInterface store) {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        try {
            check.checkFullRewardSolidity(beacon, null, null, -1L, true, store);
            throw new AssertionError("invalid beacon must be rejected");
        } catch (Throwable t) {
            return t;
        }
    }

    @FunctionalInterface
    private interface Validation {
        Throwable validate() throws Exception;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
