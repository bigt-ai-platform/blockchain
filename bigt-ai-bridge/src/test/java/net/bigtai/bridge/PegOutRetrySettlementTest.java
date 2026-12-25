package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.schedule.PegOutRetryService;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * N4 (2026-12-25 review): consensus confirmation only records the anchor.
 * PegOutRetryService settles it afterwards and a repeated retry reuses the
 * same pending release block instead of creating a second release.
 */
class PegOutRetrySettlementTest {

    private static final String CHAIN_ID = "L1";
    private static final String TOKEN_HEX = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);
    private static final long AMOUNT = 42_000L;

    private static final class FakeBlockSaveService extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();
        int broadcasts;
        TestBridgeStore fake;

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) {
            saved.add(block);
            if (fake != null) {
                fake.blocks.put(block.getHash(), block);
            }
        }

        @Override
        public void broadcastBlock(Block block) {
            broadcasts++;
        }
    }

    private static final class FakeBlockPrototype extends CacheBlockPrototypeService {
        private final NetworkParameters params;

        FakeBlockPrototype(NetworkParameters params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            return Block.setBlock7(params,
                    Sha256Hash.of(("n4-prev-" + System.nanoTime()).getBytes()),
                    Sha256Hash.of(("n4-branch-" + System.nanoTime()).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static byte[] seed(int marker) {
        byte[] seed = new byte[32];
        seed[0] = (byte) marker;
        for (int i = 1; i < seed.length; i++) {
            seed[i] = (byte) (marker * 31 + i);
        }
        return seed;
    }

    @Test
    void retrySettlesAConfirmedAnchorIntoExactlyOneReleaseBlock() throws Exception {
        TestParams params = new TestParams();
        byte[] vaultSeed = seed(7);
        PQKey vaultKey = PQKey.fromMLDSA(vaultSeed);
        TestBridgeStore fake = new TestBridgeStore();
        Block pegIn = Block.setBlock7(params,
                Sha256Hash.of("n4-pegin-prev".getBytes()),
                Sha256Hash.of("n4-pegin-branch".getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        fake.blocks.put(pegIn.getHash(), pegIn);
        fake.confirmedBlocks.add(pegIn.getHash());
        VaultRecord vault = new VaultRecord(CHAIN_ID, Sha256Hash.of("n4-source".getBytes()),
                0, pegIn.getHash(), AMOUNT, TOKEN_HEX, "owner", false);
        fake.vaults.add(vault);

        String recipient = Address.fromHash160(params, PQKey.createNew().getPubKeyHash())
                .toBase58();
        AnchorRecord anchor = new AnchorRecord(CHAIN_ID,
                Sha256Hash.of("n4-head".getBytes()), 5L,
                Sha256Hash.of("n4-root".getBytes()), "sig",
                Sha256Hash.of("n4-anchor-block".getBytes()), true);
        LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(
                VaultReleaseInfo.canonicalVaultRef(pegIn.getHash(), 0L),
                recipient, AMOUNT, TOKEN_HEX);
        anchor.setBurnJson(AnchorBurnList.toJson(List.of(burn)));
        fake.anchors.put(anchor.getBlockHash(), anchor);

        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaultPubKeyHex(Utils.HEX.encode(vaultKey.getPublicKeyBytes()));
        config.setVaultPriKeyHex(Utils.HEX.encode(vaultSeed));
        config.setRequireFinality(false);
        FakeBlockSaveService saver = new FakeBlockSaveService();
        saver.fake = fake;
        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        set(bridge, "networkParameters", params);
        set(bridge, "anchorConfiguration", new AnchorConfiguration());
        set(bridge, "blockSaveService", saver);
        set(bridge, "cacheBlockPrototypeService", new FakeBlockPrototype(params));

        PegOutRetryService retry = new PegOutRetryService();
        set(retry, "bridgeService", bridge);
        set(retry, "bridgeConfiguration", config);
        BlockStoreInterface[] currentStore = new BlockStoreInterface[1];
        set(retry, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                currentStore[0] = fake.proxy();
                return currentStore[0];
            }
        });
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setChainlength_active(true);
        set(retry, "scheduleConfiguration", schedule);
        ServerConfiguration server = new ServerConfiguration();
        server.setServiceReady(true);
        set(retry, "serverConfiguration", server);

        retry.retryPendingPegOuts();

        assertEquals(1, saver.saved.size(), "retry must create one release block");
        Block release = saver.saved.get(0);
        assertEquals(1, release.getTransactions().size());
        assertNotNull(VaultReleaseInfo.fromBytes(release.getTransactions().get(0).getData()),
                "the release block must carry the signed vault release burn binding");
        assertNotNull(release.getTransactions().get(0).getInput(0).getScriptSig());

        retry.retryPendingPegOuts();

        assertEquals(1, saver.saved.size(),
                "a second retry must reuse the pending release, never build another block");
        assertTrue(saver.broadcasts >= 1, "the settlement is submitted for broadcast");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
