package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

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
 * M1 (2026-12-23 review): L0 requires the burn's vaultRef and the release
 * record to equal the canonical peg-in OUTPUT outpoint (<pegInBlockHash>:0).
 * A legacy source outpoint or a non-canonical spelling must not resolve and
 * cause the node to build an L0-invalid release.
 */
class BridgeVaultRefCanonicalTest {

    private final NetworkParameters params = TestParams.get();
    private final String chainId = params.getChainId();
    private final String tokenId = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);

    @Test
    void onlyTheExactCanonicalVaultOutputRefResolves() throws Exception {
        BridgeService bridge = new BridgeService();
        Field field = BridgeService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(bridge, params);

        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        Block pegInBlock = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        fake.blocks.put(pegInBlock.getHash(), pegInBlock);
        fake.confirmedBlocks.add(pegInBlock.getHash());
        Sha256Hash sourceBlock = Sha256Hash.of("source-outpoint".getBytes());
        store.saveVaultUTXO(new VaultRecord(chainId, sourceBlock, 0, pegInBlock.getHash(),
                10_000L, tokenId, "owner", false));

        String canonical = VaultReleaseInfo.canonicalVaultRef(pegInBlock.getHash(), 0L);
        assertNotNull(bridge.findVault(chainId, canonical, store),
                "the canonical pegInBlockHash:0 reference must resolve");
        assertNull(bridge.findVault(chainId, sourceBlock + ":0", store),
                "the legacy source outpoint must not resolve to the vault");
        assertNull(bridge.findVault(chainId, canonical.toUpperCase(java.util.Locale.ROOT), store),
                "a non-canonical spelling must not resolve: L0 compares the exact string");
    }
}
