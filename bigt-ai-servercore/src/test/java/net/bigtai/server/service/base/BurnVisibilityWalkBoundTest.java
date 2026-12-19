package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H4 (2026-12-09 review): burn visibility walked a burned bond's ancestry back
 * to genesis, once per bond. A block confirmed at chainlength L cannot be
 * referenced by a beacon below L, so the walk must stop there. The bounded
 * verdict must equal the unbounded one, and the read count must not scale with
 * the whole history.
 */
class BurnVisibilityWalkBoundTest {

    @Test
    void theAncestryWalkStopsAtTheBurningBlocksChainlength() throws Exception {
        NetworkParameters params = TestParams.get();
        int length = 5_000;

        Block candidate = Block.setBlock7(params, Sha256Hash.of("candidate-prev".getBytes()),
                Sha256Hash.of("candidate-prev".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
        blocks.put(candidate.getHash(), candidate);

        Block prev = genesis;
        Block last = genesis;
        for (int i = 1; i <= length; i++) {
            Block b = Block.createBlock(params, prev, prev);
            b.setBlockType(BlockType.BLOCKTYPE_BEACON);
            Transaction tx = new Transaction(params);
            HashSet<Sha256Hash> refs = new HashSet<>();
            if (i == length) {
                refs.add(candidate.getHash());
            }
            tx.setData(new RewardInfo(prev.getHash(), refs, i).toByteArray());
            b.addTransaction(tx);
            b.invalidateTransactionHashes();
            blocks.put(b.getHash(), b);
            prev = b;
            last = b;
        }

        AtomicInteger reads = new AtomicInteger();
        BlockStoreInterface store = countingStore(blocks, reads, candidate.getHash());

        // The candidate was confirmed by the tip beacon (chainlength length).
        assertTrue(SettlementReferences.confirmedOnAncestry(candidate.getHash(), last.getHash(),
                length, store), "the bounded walk must find the confirming reference");

        int bounded = reads.getAndSet(0);
        assertTrue(bounded <= 10,
                "the bounded walk must stop at the burning position, not reach genesis (reads=" + bounded + ")");

        assertTrue(SettlementReferences.confirmedOnAncestry(candidate.getHash(), last.getHash(), store),
                "the unbounded verdict must be identical");
        int unbounded = reads.get();
        assertTrue(unbounded > 1_000,
                "precondition: the unbounded walk really does traverse the history (reads=" + unbounded + ")");
        assertEquals(true, bounded < unbounded);
    }

    private static BlockStoreInterface countingStore(Map<Sha256Hash, Block> blocks, AtomicInteger reads,
            Sha256Hash confirmedHash) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BurnVisibilityWalkBoundTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            reads.incrementAndGet();
                            return blocks.get(args[0]);
                        case "getPosState":
                            return net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(
                                    "B|1\nA|" + confirmedHash + "\n");
                        case "toString":
                            return "counting-store";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
