package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import net.bigtai.exception.BlockStoreException;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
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

    @Test
    void indexedBurnBuildsItsProofFromConfirmedHashes() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        Block burn = burnBlock(params, "burn-proof", "recipient-p");
        fake.addBlock(101, burn);
        AnchorService service = service(params);
        List<Sha256Hash> confirmed = List.of(burn.getHash());
        Object plan = collectPlan(service, fake.proxy(), 101L, confirmed);
        List<?> regular = regularPlanEntries(plan);
        assertEquals(1, regular.size(), "the indexed burn must be in the regular plan");
        assertNotNull(proofOf(regular.get(0)),
                "confirmed hashes must exercise proof building, not skip it");
    }

    @Test
    void reorgedBurnIsReindexedInsteadOfKeptForever() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        Block original = burnBlock(params, "burn-reorg-a", "recipient-a");
        fake.addBlock(101, original);
        AnchorService service = service(params);
        List<LayerAnchor.AnchorBurn> before = collect(service, fake.proxy(), 101L);
        assertEquals(1, before.size());
        String oldRecipient = before.get(0).getRecipient();
        String oldVaultRef = before.get(0).getVaultRef();
        assertEquals(0L, fake.intervalRequests.get(0)[0]);

        Block replacement = burnBlock(params, "burn-reorg-b", "recipient-b");
        fake.replaceBlock(101, original, replacement);
        List<LayerAnchor.AnchorBurn> afterReorg = collect(service, fake.proxy(), 102L);
        assertEquals(1, afterReorg.size(), "the reorged block's burn must replace the old one");
        assertTrue(!oldRecipient.equals(afterReorg.get(0).getRecipient())
                        || !oldVaultRef.equals(afterReorg.get(0).getVaultRef()),
                "the reorged burn must come from the replacement block");
        assertEquals(0L, fake.intervalRequests.get(fake.intervalRequests.size() - 1)[0],
                "a cursor whose reward hash changed must reset and rescan");
    }

    @Test
    void missingBlockBodyDefersWithoutAdvancingTheCursor() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        Block burn = burnBlock(params, "burn-missing-body", "recipient-a");
        fake.addBlock(101, burn);
        fake.hideBody(burn.getHash());
        AnchorService service = service(params);
        assertThrows(BlockStoreException.class, () -> collect(service, fake.proxy(), 101L),
                "a missing body must defer instead of skipping the block");
        fake.restoreBody(burn.getHash(), burn);
        List<LayerAnchor.AnchorBurn> recovered = collect(service, fake.proxy(), 101L);
        assertEquals(1, recovered.size(),
                "the deferred height must be rescanned once the body is readable");
    }

    @Test
    void confirmationReadErrorDefersAndKeepsTheIndexedBurn() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        Block burn = burnBlock(params, "burn-read-error", "recipient-a");
        fake.addBlock(101, burn);
        AnchorService service = service(params);
        assertEquals(1, collect(service, fake.proxy(), 101L).size());
        fake.failIsBlockConfirmed = true;
        assertThrows(Exception.class, () -> collect(service, fake.proxy(), 102L),
                "a temporary confirmation read error must defer, not delete the burn");
        fake.failIsBlockConfirmed = false;
        assertEquals(1, collect(service, fake.proxy(), 102L).size(),
                "the indexed burn must remain after the read error clears");
    }

    @Test
    void committedAnchorsAreIndexedIncrementallyAndNeverLoadedAllAtOnce() throws Exception {
        TestParams params = new TestParams();
        Fixture fake = new Fixture(params);
        for (int height = 1; height <= 100; height++) {
            fake.addBlock(height, emptyBlock(params, height));
        }
        Block firstBurn = burnBlock(params, "burn-committed", "recipient-c");
        fake.addBlock(101, firstBurn);
        LayerAnchor.AnchorBurn first = BridgeBurnInfo.fromBytes(
                firstBurn.getTransactions().get(0).getData()).toAnchorBurn();
        AnchorRecord firstAnchor = new AnchorRecord(params.getChainId(),
                Sha256Hash.of("anchor-head-1".getBytes()), 50L,
                Sha256Hash.of("anchor-root-1".getBytes()), "sig",
                Sha256Hash.of("anchor-block-1".getBytes()), true);
        firstAnchor.setBurnJson(AnchorBurnList.toJson(List.of(first)));
        fake.addAnchor(firstAnchor);

        AnchorService service = service(params);
        assertEquals(0, collect(service, fake.proxy(), 101L).size(),
                "a burn already committed by a confirmed anchor record must be excluded");
        assertEquals(0, fake.getAllAnchorsCalls,
                "posting must never call getAllAnchors() over all history");

        Block secondBurn = burnBlock(params, "burn-after-anchor", "recipient-d");
        fake.addBlock(102, secondBurn);
        AnchorService restarted = service(params);
        assertEquals(1, collect(restarted, fake.proxy(), 102L).size(),
                "only the new uncommitted burn must remain after a restart");
        assertEquals(0, fake.getAllAnchorsCalls,
                "the committed-burn index must scan anchor rows incrementally");
        assertTrue(fake.anchorPageRequests.size() >= 2);
        long resumeHeight = fake.anchorPageRequests.get(
                fake.anchorPageRequests.size() - 1);
        assertTrue(resumeHeight >= 50L,
                "anchor row scanning must resume from the durable cursor, not height 0 (got "
                        + resumeHeight + ")");
    }

    private static Object collectPlan(AnchorService service, BlockStoreInterface store,
            long upToHeight, List<Sha256Hash> confirmedHashes) throws Exception {
        Method method = AnchorService.class.getDeclaredMethod("collectBurnPlan",
                BlockStoreInterface.class, long.class, List.class);
        method.setAccessible(true);
        return method.invoke(service, store, upToHeight, confirmedHashes);
    }

    private static List<?> regularPlanEntries(Object plan) throws Exception {
        Method method = plan.getClass().getDeclaredMethod("regular");
        method.setAccessible(true);
        return (List<?>) method.invoke(plan);
    }

    private static Object proofOf(Object confirmedBurn) throws Exception {
        Field field = confirmedBurn.getClass().getDeclaredField("proof");
        field.setAccessible(true);
        return field.get(confirmedBurn);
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
        try {
            @SuppressWarnings("unchecked")
            List<LayerAnchor.AnchorBurn> burns =
                    (List<LayerAnchor.AnchorBurn>) collect.invoke(service, store, upToHeight);
            return burns;
        } catch (java.lang.reflect.InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw failure;
        }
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
        private final Map<Sha256Hash, AnchorRecord> anchorsByBlockHash = new LinkedHashMap<>();
        private final List<AnchorRecord> anchorRows = new ArrayList<>();
        private final List<Long> anchorPageRequests = new ArrayList<>();
        private int getAllAnchorsCalls;
        private long blockReads;
        private boolean failIsBlockConfirmed;
        private final java.util.Set<Sha256Hash> hiddenBodies = new java.util.HashSet<>();

        Fixture(TestParams params) {
            this.params = params;
        }

        void addBlock(long height, Block block) {
            byHeight.put(height, block);
            blocks.put(block.getHash(), block);
            rewardAtHeight.put(height, block.getHash());
            chainlengths.put(block.getHash(), height);
        }

        void replaceBlock(long height, Block previous, Block replacement) {
            blocks.remove(previous.getHash());
            chainlengths.remove(previous.getHash());
            addBlock(height, replacement);
        }

        void addAnchor(AnchorRecord anchor) {
            anchorsByBlockHash.put(anchor.getBlockHash(), anchor);
            anchorRows.add(anchor);
        }

        private List<AnchorRecord> anchorsByChainId(String chainId, long sinceHeight,
                String sinceBlockHash, int limit) {
            anchorPageRequests.add(sinceHeight);
            List<AnchorRecord> out = new ArrayList<>();
            for (AnchorRecord anchor : anchorRows) {
                if (!anchor.getChainId().equals(chainId)) {
                    continue;
                }
                String hash = anchor.getBlockHash().toString();
                if (sinceHeight < 0) {
                    out.add(anchor);
                } else if (sinceBlockHash == null) {
                    if (anchor.getL1Height() >= sinceHeight) {
                        out.add(anchor);
                    }
                } else if (anchor.getL1Height() > sinceHeight
                        || (anchor.getL1Height() == sinceHeight
                                && hash.compareTo(sinceBlockHash) > 0)) {
                    out.add(anchor);
                }
            }
            out.sort(java.util.Comparator.comparingLong(AnchorRecord::getL1Height)
                    .thenComparing(a -> a.getBlockHash().toString()));
            return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
        }

        void hideBody(Sha256Hash hash) {
            hiddenBodies.add(hash);
        }

        void restoreBody(Sha256Hash hash, Block block) {
            hiddenBodies.remove(hash);
            blocks.put(hash, block);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    BurnIndexIncrementalScanTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "get": {
                                blockReads++;
                                Sha256Hash requested = (Sha256Hash) args[0];
                                if (hiddenBodies.contains(requested)) {
                                    return null;
                                }
                                return blocks.get(requested);
                            }
                            case "isBlockConfirmed":
                                if (failIsBlockConfirmed) {
                                    throw new BlockStoreException("temporary read failure");
                                }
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
                            case "getAnchorsByChainId": {
                                String chainId = (String) args[0];
                                long sinceHeight = (Long) args[1];
                                if (args.length >= 4) {
                                    return anchorsByChainId(chainId, sinceHeight,
                                            (String) args[2], (Integer) args[3]);
                                }
                                return anchorsByChainId(chainId, sinceHeight, null,
                                        (Integer) args[2]);
                            }
                            case "getAnchorByBlockHash":
                                return anchorsByBlockHash.get(args[0]);
                            case "getAllAnchors":
                                getAllAnchorsCalls++;
                                return new ArrayList<AnchorRecord>();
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
