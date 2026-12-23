package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-2 regression: a reorged-out lock block must not leave a stale vault row
 * that blocks a legitimate re-lock or is returned by a later peg-out lookup.
 */
class VaultReorgRollbackTest {

    private final NetworkParameters params = TestParams.get();

    private Block crosstangle(String seed) {
        return Block.setBlock7(params, Sha256Hash.of((seed + "-parent").getBytes()),
                Sha256Hash.of((seed + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
    }

    @Test
    void reorgRollbackClearsStaleVaultAndAllowsRelock() throws Exception {
        BridgeService bridge = new BridgeService();
        Field field = BridgeService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(bridge, params);

        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        Block lockBlock = crosstangle("lock-one");
        fake.blocks.put(lockBlock.getHash(), lockBlock);
        fake.confirmedBlocks.add(lockBlock.getHash());
        Sha256Hash sourceBlock = Sha256Hash.of("source-utxo".getBytes());
        String tokenId = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);
        VaultRecord vault = new VaultRecord("L1", sourceBlock, 0, lockBlock.getHash(),
                10_000L, tokenId, "owner", false);
        store.saveVaultUTXO(vault);

        assertTrue(bridge.vaultExists(store, "L1", sourceBlock, 0));
        assertNotNull(bridge.findVault("L1", lockBlock.getHash() + ":0", store));

        // Reorg unconfirms the lock block -> rollback removes the row.
        bridge.rollbackVaultsForBlock(lockBlock, store);
        assertFalse(bridge.vaultExists(store, "L1", sourceBlock, 0),
                "a reorged lock block must not keep vaultExists true");
        assertNull(bridge.findVault("L1", lockBlock.getHash() + ":0", store),
                "no stale row may be returned by a later peg-out lookup");

        // The same source outpoint can be locked again under a new block.
        Block relockBlock = crosstangle("lock-two");
        fake.blocks.put(relockBlock.getHash(), relockBlock);
        fake.confirmedBlocks.add(relockBlock.getHash());
        store.saveVaultUTXO(new VaultRecord("L1", sourceBlock, 0, relockBlock.getHash(),
                10_000L, tokenId, "owner", false));
        assertTrue(bridge.vaultExists(store, "L1", sourceBlock, 0));
        assertNotNull(bridge.findVault("L1", relockBlock.getHash() + ":0", store));
    }

    @Test
    void aRowWhoseContainingBlockIsGoneIsNotTreatedAsLive() throws Exception {
        BridgeService bridge = new BridgeService();
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        Sha256Hash missingBlock = Sha256Hash.of("gone".getBytes());
        Sha256Hash sourceBlock = Sha256Hash.of("source".getBytes());
        store.saveVaultUTXO(new VaultRecord("L1", sourceBlock, 0, missingBlock,
                500L, Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID), "owner", false));

        assertFalse(bridge.vaultExists(store, "L1", sourceBlock, 0),
                "a row whose peg-in block no longer exists is stale");
        assertNull(bridge.findVault("L1", missingBlock + ":0", store));
    }

    @Test
    void aRowWhoseContainingBlockIsSavedButNotConfirmedIsNotLive() throws Exception {
        BridgeService bridge = new BridgeService();
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        Block orphan = crosstangle("saved-never-confirmed");
        fake.blocks.put(orphan.getHash(), orphan);
        Sha256Hash sourceBlock = Sha256Hash.of("source-orphan".getBytes());
        store.saveVaultUTXO(new VaultRecord("L1", sourceBlock, 0, orphan.getHash(),
                500L, Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID), "owner", false));

        assertFalse(bridge.vaultExists(store, "L1", sourceBlock, 0),
                "a saved-but-unconfirmed peg-in block must not keep vaultExists true");
        assertNull(bridge.findVault("L1", orphan.getHash() + ":0", store),
                "an unconfirmed peg-in row must not be returned by a peg-out lookup");

        // Once the block confirms, the same row is live again.
        fake.confirmedBlocks.add(orphan.getHash());
        assertTrue(bridge.vaultExists(store, "L1", sourceBlock, 0));
        assertNotNull(bridge.findVault("L1", orphan.getHash() + ":0", store));
    }
}
