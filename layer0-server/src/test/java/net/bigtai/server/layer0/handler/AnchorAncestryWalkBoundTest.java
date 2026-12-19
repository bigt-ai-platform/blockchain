package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-18 review: the production reference-branch walk resolves mature
 * ancestries in bounded 4096-step segments and uses a materialized summary
 * found along the segmented walk. The old local anchor helper that duplicated
 * this walk has been removed; these tests exercise {@link ReferenceVerdicts}
 * directly.
 */
class AnchorAncestryWalkBoundTest {

    @Test
    void ancestryLongerThanOneWalkSegmentResolvesWithoutAFalseOutcome() throws Exception {
        NetworkParameters params = TestParams.get();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Block genesis = initial(params);
        blocks.put(genesis.getHash(), genesis);
        Block tip = extendBeacons(params, blocks, genesis, 4097);

        ReferenceVerdicts.BranchRecorded recorded = ReferenceVerdicts.recordedOnBranch(
                store(blocks, Map.of()), tip.getHash());
        Sha256Hash absent = Sha256Hash.of("absent-anchor".getBytes(StandardCharsets.UTF_8));
        assertFalse(recorded.isAccepted(absent),
                "a segmented ancestry walk must not invent accepted outcomes");
        assertFalse(recorded.isVetoed(absent),
                "a segmented ancestry walk must not invent vetoed outcomes");
    }

    @Test
    void branchSummaryBeyondTheFirstSegmentIsUsed() throws Exception {
        NetworkParameters params = TestParams.get();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Block genesis = initial(params);
        blocks.put(genesis.getHash(), genesis);
        Block tip = extendBeacons(params, blocks, genesis, 5000);
        Block summaryAt = blocks.get(tip.getHash());
        for (int i = 0; i < 4500; i++) {
            summaryAt = blockAtRewardParent(params, summaryAt, blocks);
        }
        Sha256Hash accepted = Sha256Hash.of("accepted-anchor".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> posState = new HashMap<>();
        posState.put(summaryKey(summaryAt.getHash()),
                ReferenceVerdicts.frameSummary("B|1\nA|" + accepted + "\n"));

        ReferenceVerdicts.BranchRecorded recorded = ReferenceVerdicts.recordedOnBranch(
                store(blocks, posState), tip.getHash());
        assertTrue(recorded.isAccepted(accepted),
                "a summary beyond the first 4096-step segment is authoritative");
        assertFalse(recorded.isVetoed(accepted));
    }

    @Test
    void branchSummaryWithinTheBoundIsUsed() throws Exception {
        NetworkParameters params = TestParams.get();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Block genesis = initial(params);
        blocks.put(genesis.getHash(), genesis);
        Block tip = extendBeacons(params, blocks, genesis, 10);
        // Place the materialized summary ten beacons back, still within bound.
        Block summaryAt = blocks.get(tip.getHash());
        for (int i = 0; i < 5; i++) {
            summaryAt = blockAtRewardParent(params, summaryAt, blocks);
        }
        Sha256Hash accepted = Sha256Hash.of("accepted-anchor".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> posState = new HashMap<>();
        posState.put(summaryKey(summaryAt.getHash()),
                ReferenceVerdicts.frameSummary("B|1\nA|" + accepted + "\n"));

        ReferenceVerdicts.BranchRecorded recorded = ReferenceVerdicts.recordedOnBranch(
                store(blocks, posState), tip.getHash());
        assertTrue(recorded.isAccepted(accepted),
                "a summary inside the walk bound is authoritative");
        assertFalse(recorded.isVetoed(accepted));
    }

    @Test
    void shortChainWithoutSummaryIsEmptyNotDeferred() throws Exception {
        NetworkParameters params = TestParams.get();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Block genesis = initial(params);
        blocks.put(genesis.getHash(), genesis);
        Block tip = extendBeacons(params, blocks, genesis, 10);
        Sha256Hash anchor = Sha256Hash.of("absent-anchor".getBytes(StandardCharsets.UTF_8));

        ReferenceVerdicts.BranchRecorded recorded = ReferenceVerdicts.recordedOnBranch(
                store(blocks, Map.of()), tip.getHash());
        assertFalse(recorded.isAccepted(anchor));
        assertFalse(recorded.isVetoed(anchor));
    }

    private static String summaryKey(Sha256Hash beacon) {
        return "sum|" + Utils.HEX.encode(beacon.getBytes());
    }

    private static Block blockAtRewardParent(NetworkParameters params, Block block,
            Map<Sha256Hash, Block> blocks) {
        RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
        return blocks.get(ri.getPrevRewardHash());
    }

    private static Block initial(NetworkParameters params) {
        Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        genesis.setTime(1);
        return genesis;
    }

    private static Block extendBeacons(NetworkParameters params, Map<Sha256Hash, Block> blocks,
            Block genesis, int count) {
        Block prev = genesis;
        long time = 2;
        for (int i = 1; i <= count; i++) {
            Block b = Block.setBlock7(params, prev.getHash(), prev.getHash(),
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            b.setTime(time++);
            Transaction tx = new Transaction(params);
            tx.setData(new RewardInfo(prev.getHash(), java.util.Set.of(), i).toByteArray());
            b.addTransaction(tx);
            blocks.put(b.getHash(), b);
            prev = b;
        }
        return prev;
    }

    private static BlockStoreInterface store(Map<Sha256Hash, Block> blocks,
            Map<String, byte[]> posState) {
        Map<String, byte[]> state = new LinkedHashMap<>(posState);
        return (BlockStoreInterface) Proxy.newProxyInstance(
                AnchorAncestryWalkBoundTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "get" -> blocks.get(args[0]);
                    case "getPosState" -> state.get(args[1]);
                    case "getRewardConfirmed" -> false;
                    case "getParams" -> TestParams.get();
                    case "toString" -> "anchor-walk-test-store";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> {
                        if (method.getReturnType() == boolean.class) {
                            yield false;
                        }
                        if (method.getReturnType() == long.class) {
                            yield 0L;
                        }
                        if (method.getReturnType() == int.class) {
                            yield 0;
                        }
                        if (method.getReturnType() == java.util.List.class) {
                            yield new java.util.ArrayList<>();
                        }
                        if (method.getReturnType() == java.util.Set.class) {
                            yield new java.util.HashSet<>();
                        }
                        if (method.getReturnType() == java.util.Map.class) {
                            yield new HashMap<>();
                        }
                        yield null;
                    }
                });
    }
}
