package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * C3 (2026-12-23 review): a peg-out release stays PENDING until its release
 * block confirms. The vault is not marked spent at save time; retries resubmit
 * the same pending release block; confirmation marks spent and unconfirm/failed
 * save clears the pending marker so the burn can be retried.
 */
class VaultPendingReleaseTest {

    private static final String CHAIN_ID = "L1";
    private static final String TOKEN_HEX = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);

    private final NetworkParameters params = new TestParams();

    private static final class FakeBlockSaveService extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();
        int broadcasts;
        boolean failNextSave;
        TestBridgeStore fake;

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) throws Exception {
            if (failNextSave) {
                failNextSave = false;
                throw new IllegalStateException("simulated save failure");
            }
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
                    Sha256Hash.of(("proto-prev-" + System.nanoTime()).getBytes()),
                    Sha256Hash.of(("proto-branch-" + System.nanoTime()).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static final class Fixture {
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        FakeBlockSaveService saver = new FakeBlockSaveService();
        BridgeService bridge = new BridgeService();
    }

    private static byte[] seed(int marker) {
        byte[] seed = new byte[32];
        seed[0] = (byte) marker;
        for (int i = 1; i < seed.length; i++) {
            seed[i] = (byte) (marker * 31 + i);
        }
        return seed;
    }

    private Fixture fixture(PQKey vaultKey) throws Exception {
        Fixture f = new Fixture();
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaultPubKeyHex(Utils.HEX.encode(vaultKey.getPublicKeyBytes()));
        config.setVaultPriKeyHex(Utils.HEX.encode(seed(7)));
        config.setRequireFinality(false);
        set(f.bridge, "bridgeConfiguration", config);
        set(f.bridge, "networkParameters", params);
        set(f.bridge, "anchorConfiguration", new AnchorConfiguration());
        f.saver.fake = f.fake;
        set(f.bridge, "blockSaveService", f.saver);
        set(f.bridge, "cacheBlockPrototypeService", new FakeBlockPrototype(params));
        return f;
    }

    private VaultRecord makeVault(Fixture f, String seedTag, long amount) throws Exception {
        // A unique peg-in block per vault gives each canonical vaultRef a distinct hash.
        Block pegIn = Block.setBlock7(params,
                Sha256Hash.of((seedTag + "-prev").getBytes()),
                Sha256Hash.of((seedTag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        f.fake.blocks.put(pegIn.getHash(), pegIn);
        f.fake.confirmedBlocks.add(pegIn.getHash());
        Sha256Hash sourceBlock = Sha256Hash.of((seedTag + "-source").getBytes());
        VaultRecord vault = new VaultRecord(CHAIN_ID, sourceBlock, 0, pegIn.getHash(),
                amount, TOKEN_HEX, "owner", false);
        f.store.saveVaultUTXO(vault);
        return vault;
    }

    private String recipient() {
        return Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
    }

    private AnchorRecord anchorWith(VaultRecord... vaults) {
        AnchorRecord anchor = new AnchorRecord(CHAIN_ID, Sha256Hash.of("head".getBytes()), 5,
                Sha256Hash.of("root".getBytes()), "sig",
                Sha256Hash.of("anchor-block".getBytes()), true);
        List<LayerAnchor.AnchorBurn> burns = new ArrayList<>();
        for (VaultRecord vault : vaults) {
            burns.add(new LayerAnchor.AnchorBurn(
                    VaultReleaseInfo.canonicalVaultRef(vault.getPegInBlockHash(), 0L),
                    recipient(), vault.getAmount(), TOKEN_HEX));
        }
        anchor.setBurnJson(AnchorBurnList.toJson(burns));
        return anchor;
    }

    private static String pendingKey(VaultRecord vault) {
        return CHAIN_ID + "|" + vault.getUtxoBlockHash() + "|" + vault.getUtxoIndex();
    }

    @Test
    void pendingReleaseKeepsVaultUnspentUntilConfirmationAndResubmitsSameBlock() throws Exception {
        Fixture f = fixture(PQKey.fromMLDSA(seed(7)));
        VaultRecord vault = makeVault(f, "one", 10_000L);
        AnchorRecord anchor = anchorWith(vault);

        f.bridge.processPegOut(anchor, f.store);
        assertEquals(1, f.saver.saved.size(), "one pending release block must be saved");
        Block releaseBlock = f.saver.saved.get(0);
        assertNotNull(f.bridge.findVault(CHAIN_ID,
                VaultReleaseInfo.canonicalVaultRef(vault.getPegInBlockHash(), 0L), f.store),
                "the vault must stay unspent while its release is pending");
        assertTrue(f.fake.vaults.stream().noneMatch(VaultRecord::isSpent));
        assertEquals(releaseBlock.getHash().toString(),
                new String(f.store.getPosState(BridgeService.PENDING_RELEASE_SERVICE, pendingKey(vault)),
                        StandardCharsets.UTF_8));

        // Retry: the same pending block is resubmitted, no competing release built.
        f.bridge.processPegOut(anchor, f.store);
        assertEquals(1, f.saver.saved.size(), "retry must not create a second release block");
        assertEquals(1, f.saver.broadcasts, "retry must rebroadcast the same pending release");

        // Confirm the release block -> mark vault spent and clear the marker.
        f.fake.confirmedBlocks.add(releaseBlock.getHash());
        f.bridge.restoreVaultsForBlock(releaseBlock, f.store);
        assertTrue(f.fake.vaults.get(0).isSpent(), "confirmation must mark the vault spent");
        assertNull(f.store.getPosState(BridgeService.PENDING_RELEASE_SERVICE, pendingKey(vault)),
                "confirmation must clear the pending marker");
        assertNull(f.bridge.findVault(CHAIN_ID,
                VaultReleaseInfo.canonicalVaultRef(vault.getPegInBlockHash(), 0L), f.store));
    }

    @Test
    void unconfirmingReleaseClearsSpentAndPendingSoBurnCanBeRetried() throws Exception {
        Fixture f = fixture(PQKey.fromMLDSA(seed(7)));
        VaultRecord vault = makeVault(f, "two", 20_000L);
        AnchorRecord anchor = anchorWith(vault);
        f.bridge.processPegOut(anchor, f.store);
        Block releaseBlock = f.saver.saved.get(0);

        // Confirm then reorg the release block out.
        f.fake.confirmedBlocks.add(releaseBlock.getHash());
        f.bridge.restoreVaultsForBlock(releaseBlock, f.store);
        assertTrue(f.fake.vaults.get(0).isSpent());
        f.fake.confirmedBlocks.remove(releaseBlock.getHash());
        f.bridge.rollbackVaultsForBlock(releaseBlock, f.store);
        assertFalse(f.fake.vaults.get(0).isSpent(), "unconfirmed release must restore the vault");

        f.bridge.processPegOut(anchor, f.store);
        assertEquals(2, f.saver.saved.size(),
                "after rollback a fresh release block must be created");
    }

    @Test
    void failedSaveClearsPendingMarker() throws Exception {
        Fixture f = fixture(PQKey.fromMLDSA(seed(7)));
        VaultRecord vault = makeVault(f, "three", 30_000L);
        AnchorRecord anchor = anchorWith(vault);
        f.saver.failNextSave = true;
        assertThrows(IllegalStateException.class, () -> f.bridge.processPegOut(anchor, f.store));
        assertNull(f.store.getPosState(BridgeService.PENDING_RELEASE_SERVICE, pendingKey(vault)),
                "a failed save must not leave a dangling pending marker");
        assertFalse(f.fake.vaults.get(0).isSpent());
    }

    @Test
    void multipleBurnsInOneAnchorCreateIndependentPendingReleases() throws Exception {
        Fixture f = fixture(PQKey.fromMLDSA(seed(7)));
        VaultRecord one = makeVault(f, "m1", 10_000L);
        VaultRecord two = makeVault(f, "m2", 20_000L);
        AnchorRecord anchor = anchorWith(one, two);
        f.bridge.processPegOut(anchor, f.store);
        assertEquals(2, f.saver.saved.size(), "both burns must produce release blocks");
        for (VaultRecord v : List.of(one, two)) {
            assertNotNull(f.store.getPosState(BridgeService.PENDING_RELEASE_SERVICE, pendingKey(v)));
            assertFalse(f.fake.vaults.stream()
                    .filter(x -> x.getUtxoBlockHash().equals(v.getUtxoBlockHash()))
                    .findFirst().orElseThrow().isSpent());
        }
        for (Block release : f.saver.saved) {
            f.fake.confirmedBlocks.add(release.getHash());
            f.bridge.restoreVaultsForBlock(release, f.store);
        }
        assertTrue(f.fake.vaults.stream().allMatch(VaultRecord::isSpent));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
