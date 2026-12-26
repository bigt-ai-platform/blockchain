package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * Finding 2 (2026-12-26 review): a missing bootstrap is local state and defers
 * validation, but it must only defer for a chain the genesis-fixed vault map
 * knows. An anchor naming an invented chain is deterministically Invalid.
 */
class L0AnchorUnknownChainTest {

    private static final TestParams PARAMS = params();

    private static TestParams params() {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeVaultScripts(Map.of("ordermatch", "51"));
        params.setBridgeBootstrapStates(Map.of());
        return params;
    }

    private static AnchorService anchorService() throws Exception {
        AnchorService service = new AnchorService();
        Field field = AnchorService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(service, PARAMS);
        return service;
    }

    private static BlockStoreInterface emptyStore() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L0AnchorUnknownChainTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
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
    }

    private static SolidityContext ctx(Block block, BlockStoreInterface store) {
        return SolidityContext.builder().block(block).store(store)
                .blockHash(block.getHash()).confirmation(false)
                .branchAnchor(Sha256Hash.of("branch".getBytes())).build();
    }

    private static Block anchorBlock(String chainId) throws Exception {
        long epoch = 1L;
        long height = epoch * PARAMS.getSlotsPerEpoch();
        Sha256Hash head = Sha256Hash.of((chainId + "-head").getBytes());
        Sha256Hash root = Sha256Hash.of((chainId + "-root").getBytes());
        LayerAnchor anchor = new LayerAnchor(chainId, chainId + ":" + height, head, height,
                root, null, MerkleProof.buildProofFor(java.util.List.of(head), head), null);
        anchor.setCheckpointEpoch(epoch);
        anchor.setCertificates(java.util.List.of());
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        return block;
    }

    @Test
    void unknownChainAnchorIsInvalidNotADeferral() throws Exception {
        Block block = anchorBlock("invented-chain");
        L0AnchorHandler handler = new L0AnchorHandler(anchorService(), null);
        SolidityState state = handler.checkFull(ctx(block, emptyStore()));
        assertEquals(SolidityState.State.Invalid, state.getState(),
                "an anchor naming a chain with no genesis-fixed vault must be Invalid");
    }

    @Test
    void knownChainWithMissingBootstrapDefers() throws Exception {
        Block block = anchorBlock("ordermatch");
        L0AnchorHandler handler = new L0AnchorHandler(anchorService(), null);
        SolidityState state = handler.checkFull(ctx(block, emptyStore()));
        assertEquals(SolidityState.State.MissingCalculation, state.getState(),
                "a known chain whose configured bootstrap is missing must defer");
    }
}
