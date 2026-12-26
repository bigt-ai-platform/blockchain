package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * C4: burn settlement must track individual burns by identity, not by the
 * height of the latest anchor. An empty anchor recorded at a higher height by
 * a third party must not hide an earlier confirmed burn from a later anchor,
 * and once that burn is committed it must not be embedded again.
 */
class C4EmptyAnchorBurnRetentionTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final String VAULT_REF =
            "1111111111111111111111111111111111111111111111111111111111111111:0";

    private static final class FakeStore {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<Sha256Hash, AnchorRecord> anchors = new java.util.LinkedHashMap<>();
        final List<Block> saved = new ArrayList<>();

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "get":
                                return blocks.get(args[0]);
                            case "isBlockConfirmed":
                                return confirmed.contains(args[0]);
                            case "getBlocksInChainlengthInterval":
                                return new ArrayList<>(blocks.keySet());
                            case "getAllAnchors":
                                return new ArrayList<>(anchors.values());
                            case "getAnchorsByChainId": {
                                String chainId = (String) args[0];
                                long sinceHeight = (Long) args[1];
                                String sinceHash = args.length >= 4 ? (String) args[2] : null;
                                int limit = (Integer) args[args.length - 1];
                                List<AnchorRecord> out = new ArrayList<>();
                                for (AnchorRecord a : anchors.values()) {
                                    if (!a.getChainId().equals(chainId)) {
                                        continue;
                                    }
                                    String hash = a.getBlockHash().toString();
                                    if (sinceHeight < 0
                                            || (sinceHash == null
                                                    ? a.getL1Height() >= sinceHeight
                                                    : (a.getL1Height() > sinceHeight
                                                            || (a.getL1Height() == sinceHeight
                                                                    && hash.compareTo(
                                                                            sinceHash) > 0)))) {
                                        out.add(a);
                                    }
                                }
                                out.sort(java.util.Comparator.comparingLong(
                                        AnchorRecord::getL1Height)
                                        .thenComparing(a -> a.getBlockHash().toString()));
                                return out.size() > limit
                                        ? new ArrayList<>(out.subList(0, limit)) : out;
                            }
                            case "getAnchorByBlockHash":
                                return anchors.get(args[0]);
                            case "getLatestConfirmedAnchorByChainId": {
                                AnchorRecord best = null;
                                for (AnchorRecord a : anchors.values()) {
                                    if (a.getChainId().equals(args[0]) && a.isConfirmed()
                                            && (best == null
                                                    || a.getL1Height() > best.getL1Height())) {
                                        best = a;
                                    }
                                }
                                return best;
                            }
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

    private static final class FakeCacheBlockService extends CacheBlockService {
        TXReward reward;

        @Override
        public TXReward getMaxConfirmedReward(BlockStoreInterface store) {
            return reward;
        }
    }

    private static final class FakeBlockPrototype extends CacheBlockPrototypeService {
        private final NetworkParameters params;
        private int next;

        FakeBlockPrototype(NetworkParameters params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            next++;
            return Block.setBlock7(params,
                    Sha256Hash.of(("c4-prev-" + next).getBytes()),
                    Sha256Hash.of(("c4-branch-" + next).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static final class FakeBlockSaveService extends BlockSaveService {
        private final FakeStore fake;

        FakeBlockSaveService(FakeStore fake) {
            this.fake = fake;
        }

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) {
            fake.saved.add(block);
            fake.blocks.put(block.getHash(), block);
        }
    }

    private static Block rewardBlock(NetworkParameters params, long chainlength,
            Sha256Hash prevRewardHash, String tag) {
        Block block = Block.setBlock7(params,
                Sha256Hash.of((tag + "-prev").getBytes()),
                Sha256Hash.of((tag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prevRewardHash, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static void addBurn(Block block, NetworkParameters params, long amount)
            throws Exception {
        String recipient = net.bigtai.core.Address
                .fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
        Transaction tx = new Transaction(params);
        tx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        tx.setData(new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient, amount, TOKEN_HEX)
                .toBytes());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
    }

    private static AnchorRecord anchorRecord(String chainId, long height, Sha256Hash blockHash,
            List<LayerAnchor.AnchorBurn> burns) {
        AnchorRecord record = new AnchorRecord(chainId, Sha256Hash.of("head".getBytes()), height,
                Sha256Hash.of("root".getBytes()), "sig", blockHash, true);
        record.setBurnJson(AnchorBurnList.toJson(burns));
        return record;
    }

    private static LayerAnchor savedAnchor(FakeStore fake, int index) throws Exception {
        Block block = fake.saved.get(index);
        assertEquals(1, block.getTransactions().size());
        Transaction tx = block.getTransactions().get(0);
        assertEquals("LayerAnchor", tx.getDataClassName());
        return LayerAnchor.parseCanonical(tx.getData());
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void emptyAnchorAtHigherHeightDoesNotHideEarlierConfirmedBurn() throws Exception {
        NetworkParameters params = new TestParams();
        String chainId = params.getChainId();
        FakeStore fake = new FakeStore();
        BlockStoreInterface store = fake.proxy();

        Block reward1 = rewardBlock(params, 5L, Sha256Hash.ZERO_HASH, "reward1");
        // The confirmed burn is carried by the reward block so the anchor's
        // Merkle proof includes the block that holds the burn transaction.
        addBurn(reward1, params, 1000L);
        fake.blocks.put(reward1.getHash(), reward1);
        fake.confirmed.add(reward1.getHash());

        // A third party posted an EMPTY anchor at a much later height.
        Block emptyAnchorBlock = Block.setBlock7(params,
                Sha256Hash.of("empty-anchor-prev".getBytes()),
                Sha256Hash.of("empty-anchor-branch".getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        fake.blocks.put(emptyAnchorBlock.getHash(), emptyAnchorBlock);
        fake.confirmed.add(emptyAnchorBlock.getHash());
        fake.anchors.put(emptyAnchorBlock.getHash(),
                anchorRecord(chainId, 9L, emptyAnchorBlock.getHash(), new ArrayList<>()));

        FakeCacheBlockService rewards = new FakeCacheBlockService();
        rewards.reward = new TXReward(reward1.getHash(), true, false, Sha256Hash.ZERO_HASH,
                Sha256Hash.ZERO_HASH, 5L);

        PQKey key = PQKey.createNew();
        AnchorConfiguration config = new AnchorConfiguration();
        config.setActive(true);
        config.setPriKeyHex(key.getPrivateKeySeedAsHex());
        config.setPubKeyHex(key.getPublicKeyAsHex());

        AnchorService service = new AnchorService();
        set(service, "anchorConfiguration", config);
        set(service, "networkParameters", params);
        set(service, "cacheBlockService", rewards);
        set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(params));
        set(service, "blockSaveService", new FakeBlockSaveService(fake));

        service.postAnchor(store);

        assertEquals(1, fake.saved.size(), "the later anchor must be built");
        LayerAnchor first = savedAnchor(fake, 0);
        assertEquals(5L, first.getL1Height());
        assertEquals(1, first.getBurns().size(),
                "the earlier confirmed burn must survive the later empty anchor");
        assertEquals(VAULT_REF, first.getBurns().get(0).getVaultRef());
        assertEquals(1000L, first.getBurns().get(0).getAmount());
        assertEquals(TOKEN_HEX, first.getBurns().get(0).getTokenIdHex());

        // Record the anchor that committed the burn, then advance to a later
        // reward height. The burn must not be embedded a second time.
        fake.anchors.put(Sha256Hash.of("first-anchor-block".getBytes()),
                anchorRecord(chainId, 5L, Sha256Hash.of("first-anchor-block".getBytes()),
                        first.getBurns()));

        Block reward2 = rewardBlock(params, 6L, reward1.getHash(), "reward2");
        fake.blocks.put(reward2.getHash(), reward2);
        fake.confirmed.add(reward2.getHash());
        rewards.reward = new TXReward(reward2.getHash(), true, false, reward1.getHash(),
                Sha256Hash.ZERO_HASH, 6L);

        service.postAnchor(store);

        assertEquals(2, fake.saved.size(), "a later anchor must still be built");
        LayerAnchor second = savedAnchor(fake, 1);
        assertEquals(6L, second.getL1Height());
        assertTrue(second.getBurns().isEmpty(),
                "a burn already committed by an AnchorRecord must not be repeated");
        assertEquals(1, fake.saved.stream()
                .mapToInt(block -> {
                    try {
                        return LayerAnchor.parseCanonical(
                                block.getTransactions().get(0).getData()).getBurns().size();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }).sum(), "the confirmed burn is embedded exactly once across anchors");
    }
}
