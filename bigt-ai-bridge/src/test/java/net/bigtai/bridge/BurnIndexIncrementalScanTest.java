package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 6 (2026-12-26 review): the L1 burn scan must be incremental and durable.
 * Past 2,000 anchors, placing a new burn in the next regular anchor may only
 * scan blocks above the verified cursor instead of every historical anchor.
 */
class BurnIndexIncrementalScanTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final String VAULT_REF =
            "1111111111111111111111111111111111111111111111111111111111111111:0";

    @Test
    void newBurnAfterManyAnchorsScansOnlyBlocksAboveTheCursor() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 2100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        Block firstBurn = burnBlock(params, "burn-2101", "recipient-a");
        fake.addBlock(2101, firstBurn);

        AnchorService service = service(params);
        List<LayerAnchor.AnchorBurn> first =
                collect(service, fake.proxy(), 2101L);
        assertEquals(1, first.size(), "the new burn must be placed in the next regular anchor");
        assertEquals(VAULT_REF, first.get(0).getVaultRef());
        assertEquals(0L, fake.intervalRequests.get(0)[0],
                "the first scan bootstraps the index from height 0");
        assertEquals(2101L, fake.intervalRequests.get(0)[1]);
        long firstScanReads = fake.blockReads;

        Block secondBurn = burnBlock(params, "burn-2102", "recipient-b");
        fake.addBlock(2102, secondBurn);
        long beforeSecond = fake.blockReads;
        List<LayerAnchor.AnchorBurn> second = collect(service, fake.proxy(), 2102L);
        assertEquals(2, second.size(),
                "both uncommitted burns must be included in the next regular anchor");
        assertEquals(2, fake.intervalRequests.size());
        long from = fake.intervalRequests.get(1)[0];
        long to = fake.intervalRequests.get(1)[1];
        assertTrue(from >= 2102L,
                "post work must resume above the verified cursor, not from height 0 (got "
                        + from + ".." + to + ")");
        assertEquals(2102L, to);
        assertTrue(fake.blockReads - beforeSecond <= 1L,
                "only the newly confirmed block may be read (read "
                        + (fake.blockReads - beforeSecond) + " blocks)");
        assertTrue(fake.blockReads - beforeSecond < firstScanReads,
                "incremental post work must be strictly smaller than the bootstrap scan");
    }

    @Test
    void durableCursorSurvivesAServiceRestart() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        fake.addBlock(101, burnBlock(params, "burn-101", "recipient-a"));
        collect(service(params), fake.proxy(), 101L);
        assertEquals(1, fake.intervalRequests.size());

        Block newBurn = burnBlock(params, "burn-102", "recipient-b");
        fake.addBlock(102, newBurn);
        AnchorService restarted = service(params);
        List<LayerAnchor.AnchorBurn> burns = collect(restarted, fake.proxy(), 102L);
        assertEquals(2, burns.size());
        assertEquals(102L, fake.intervalRequests.get(1)[0],
                "a restarted service must reuse the durable cursor");
        assertEquals(102L, fake.intervalRequests.get(1)[1]);
    }

    private static AnchorService service(TestParams params) throws Exception {
        AnchorService service = new AnchorService();
        Field f = AnchorService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private static List<LayerAnchor.AnchorBurn> collect(AnchorService service,
            BlockStoreInterface store, long upToHeight) throws Exception {
        Method collect = AnchorService.class.getDeclaredMethod("collectConfirmedBurns",
                BlockStoreInterface.class, long.class);
        collect.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<LayerAnchor.AnchorBurn> burns =
                (List<LayerAnchor.AnchorBurn>) collect.invoke(service, store, upToHeight);
        return burns;
    }

    private static Block emptyBlock(TestParams params, int height) {
        return Block.setBlock7(params, Sha256Hash.of(("prev-" + height).getBytes()),
                Sha256Hash.of(("branch-" + height).getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), height, 0);
    }

    private static Block burnBlock(TestParams params, String tag, String recipientLabel)
            throws Exception {
        String recipient = Address.fromHash160(params,
                PQKey.createNew().getPubKeyHash()).toBase58();
        Block block = Block.setBlock7(params, Sha256Hash.of((tag + "-prev").getBytes()),
                Sha256Hash.of((tag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        tx.setData(new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient, 1000L,
                TOKEN_HEX).toBytes());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static final class Fixture {
        private final TestParams params;
        private final Map<Long, Block> byHeight = new LinkedHashMap<>();
        private final Map<Sha256Hash, Block> blocks = new HashMap<>();
        private final Map<Long, Sha256Hash> rewardAtHeight = new HashMap<>();
        private final Map<Sha256Hash, Long> chainlengths = new HashMap<>();
        private final Map<String, byte[]> posState = new HashMap<>();
        private final List<long[]> intervalRequests = new ArrayList<>();
        private long blockReads;

        Fixture(TestParams params) {
            this.params = params;
        }

        void addBlock(long height, Block block) {
            byHeight.put(height, block);
            blocks.put(block.getHash(), block);
            rewardAtHeight.put(height, block.getHash());
            chainlengths.put(block.getHash(), height);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    BurnIndexIncrementalScanTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "get": {
                                blockReads++;
                                return blocks.get(args[0]);
                            }
                            case "isBlockConfirmed":
                                return blocks.containsKey(args[0]);
                            case "getBlocksInChainlengthInterval": {
                                long from = (Long) args[0];
                                long to = (Long) args[1];
                                intervalRequests.add(new long[] { from, to });
                                List<Sha256Hash> out = new ArrayList<>();
                                for (Map.Entry<Long, Block> e : byHeight.entrySet()) {
                                    if (e.getKey() >= from && e.getKey() <= to) {
                                        out.add(e.getValue().getHash());
                                    }
                                }
                                return out;
                            }
                            case "getBlockEvaluationsByhashs": {
                                Sha256Hash hash = (Sha256Hash) args[0];
                                Long chainlength = chainlengths.get(hash);
                                if (chainlength == null) {
                                    return null;
                                }
                                return BlockEvaluation.build(hash, chainlength, chainlength,
                                        0L, 0L, 2L, true);
                            }
                            case "getRewardConfirmedAtHeight": {
                                Long height = (Long) args[0];
                                Sha256Hash hash = rewardAtHeight.get(height);
                                if (hash == null) {
                                    return null;
                                }
                                TXReward reward = new TXReward();
                                reward.setBlockHash(hash);
                                reward.setChainLength(height);
                                return reward;
                            }
                            case "getPosState":
                                return posState.get(args[0] + "\u0000" + args[1]);
                            case "savePosState": {
                                byte[] value = (byte[]) args[2];
                                posState.put(args[0] + "\u0000" + args[1],
                                        value == null ? null
                                                : java.util.Arrays.copyOf(value, value.length));
                                return null;
                            }
                            case "deletePosState":
                                posState.remove(args[0] + "\u0000" + args[1]);
                                return null;
                            case "getPosStateByServicePrefix": {
                                String service = (String) args[0];
                                String prefix = (String) args[1];
                                Map<String, byte[]> out = new HashMap<>();
                                for (Map.Entry<String, byte[]> e : posState.entrySet()) {
                                    String key = e.getKey();
                                    int sep = key.indexOf('\u0000');
                                    if (sep <= 0) {
                                        continue;
                                    }
                                    if (key.substring(0, sep).equals(service)
                                            && key.substring(sep + 1).startsWith(prefix)) {
                                        out.put(key.substring(sep + 1), e.getValue());
                                    }
                                }
                                return out;
                            }
                            case "getParams":
                                return params;
                            default:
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
                        }
                    });
        }
    }
}
