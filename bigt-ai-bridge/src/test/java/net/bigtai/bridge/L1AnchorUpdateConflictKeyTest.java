package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientUpdate;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 3 (2026-12-26 review): self-anchors and standalone light-client updates
 * need a deterministic conflict identity, otherwise a valid payload can be
 * rewrapped in new blocks forever. Anchors are unique by (chainId, height) for
 * empty anchors and by burn identity when they carry burns; updates are unique
 * by (source chain, target checkpoint epoch). Parsing never verifies a
 * signature.
 */
class L1AnchorUpdateConflictKeyTest {

    private final TestParams params = new TestParams();

    @Test
    void emptyAnchorKeyIsStableAcrossWrappersAndVariesByHeight() throws Exception {
        LayerAnchor first = emptyAnchor("ordermatch", 100L);
        first.setSignature(new byte[] { 1, 2, 3 });
        LayerAnchor rewrapped = emptyAnchor("ordermatch", 100L);
        rewrapped.setSignature(new byte[] { 9, 8, 7, 6 });
        LayerAnchor otherHeight = emptyAnchor("ordermatch", 101L);
        LayerAnchor otherChain = emptyAnchor("other", 100L);

        List<String> firstKeys = L1CrosstangleHandler.layerAnchorConflictKeys(first.toByteArray());
        List<String> rewrappedKeys =
                L1CrosstangleHandler.layerAnchorConflictKeys(rewrapped.toByteArray());
        assertEquals(List.of("crosstangle-anchor-empty:ordermatch:100"), firstKeys);
        assertEquals(firstKeys, rewrappedKeys,
                "different wrapper signatures must share one conflict key");
        assertNotEquals(firstKeys,
                L1CrosstangleHandler.layerAnchorConflictKeys(otherHeight.toByteArray()));
        assertNotEquals(firstKeys,
                L1CrosstangleHandler.layerAnchorConflictKeys(otherChain.toByteArray()));

        Block block = anchorBlock(first.toByteArray());
        List<String> keys = new L1CrosstangleHandler(new BridgeConfiguration(), params)
                .referenceConflictKeys(block);
        assertTrue(keys.contains("crosstangle-anchor-empty:ordermatch:100"),
                "the block conflict keys must expose the anchor identity");
    }

    @Test
    void burnAnchorsAreKeyedByBurnIdentitySoDistinctBurnsCoexist() throws Exception {
        LayerAnchor first = burnAnchor("ordermatch", 100L,
                new LayerAnchor.AnchorBurn("aa:0", "recipient-a", 1000L, "token-1"));
        LayerAnchor second = burnAnchor("ordermatch", 100L,
                new LayerAnchor.AnchorBurn("bb:0", "recipient-b", 2000L, "token-2"));
        LayerAnchor twoBurns = burnAnchor("ordermatch", 100L,
                new LayerAnchor.AnchorBurn("aa:0", "recipient-a", 1000L, "token-1"),
                new LayerAnchor.AnchorBurn("bb:0", "recipient-b", 2000L, "token-2"));

        List<String> firstKeys = L1CrosstangleHandler.layerAnchorConflictKeys(first.toByteArray());
        List<String> secondKeys =
                L1CrosstangleHandler.layerAnchorConflictKeys(second.toByteArray());
        List<String> twoKeys = L1CrosstangleHandler.layerAnchorConflictKeys(twoBurns.toByteArray());
        assertEquals(1, firstKeys.size());
        assertEquals(1, secondKeys.size());
        assertNotEquals(firstKeys, secondKeys,
                "distinct burns at the same L1 height must not conflict");
        assertEquals(2, twoKeys.size());
        assertTrue(twoKeys.contains(firstKeys.get(0)));
        assertTrue(twoKeys.contains(secondKeys.get(0)));
        assertFalse(twoKeys.contains("crosstangle-anchor-empty:ordermatch:100"),
                "a burn-carrying anchor is not an empty anchor");
    }

    @Test
    void mixedCaseTokenIdCannotBypassTheBurnReplayKey() throws Exception {
        LayerAnchor lower = burnAnchor("ordermatch", 100L,
                new LayerAnchor.AnchorBurn("aa:0", "recipient-a", 1000L, "aabb"));
        LayerAnchor upper = burnAnchor("ordermatch", 100L,
                new LayerAnchor.AnchorBurn("aa:0", "recipient-a", 1000L, "AABB"));
        assertEquals(L1CrosstangleHandler.layerAnchorConflictKeys(lower.toByteArray()),
                L1CrosstangleHandler.layerAnchorConflictKeys(upper.toByteArray()),
                "token-id letter case must not create a fresh replay identity");
        assertFalse(BridgeBurnInfo.isCanonicalTokenId("AABB"),
                "a mixed-case burn token id is not canonical");
        assertTrue(BridgeBurnInfo.isCanonicalTokenId("aabb"));
    }

    @Test
    void updateKeyIsSourceChainAndCheckpointEpochOnly() throws Exception {
        byte[] first = update("src", 5L, Sha256Hash.of("checkpoint-a".getBytes()));
        byte[] rewrapped = update("src", 5L, Sha256Hash.of("checkpoint-b".getBytes()));
        byte[] otherEpoch = update("src", 6L, Sha256Hash.of("checkpoint-a".getBytes()));
        byte[] otherSource = update("other", 5L, Sha256Hash.of("checkpoint-a".getBytes()));

        String firstKey = L1CrosstangleHandler.lightClientUpdateConflictKey(first);
        assertEquals("crosstangle-update:src:5", firstKey);
        assertEquals(firstKey, L1CrosstangleHandler.lightClientUpdateConflictKey(rewrapped),
                "two updates for the same source epoch must conflict");
        assertNotEquals(firstKey,
                L1CrosstangleHandler.lightClientUpdateConflictKey(otherEpoch));
        assertNotEquals(firstKey,
                L1CrosstangleHandler.lightClientUpdateConflictKey(otherSource));

        Block block = updateBlock(first);
        assertTrue(new L1CrosstangleHandler(new BridgeConfiguration(), params)
                .referenceConflictKeys(block).contains(firstKey));
    }

    @Test
    void malformedAnchorOrUpdateProducesNoKeyInsteadOfThrowing() {
        assertTrue(L1CrosstangleHandler.layerAnchorConflictKeys(new byte[] { 1, 2, 3 }).isEmpty());
        assertNull(L1CrosstangleHandler.lightClientUpdateConflictKey(new byte[] { 1, 2, 3 }));
    }

    @Test
    void branchWinnerSummaryRejectsOnlyTheRecordedReplay() throws Exception {
        LayerAnchor distinct = burnAnchor("ordermatch", 100L,
                new LayerAnchor.AnchorBurn("aa:0", "recipient-a", 1000L, "token-1"));
        Sha256Hash anchorBlock = Sha256Hash.of("branch-anchor".getBytes());
        Sha256Hash winner = Sha256Hash.of("accepted-anchor".getBytes());
        String key = "crosstangle-anchor-empty:ordermatch:100";
        String keyHash = Sha256Hash.of(key.getBytes(StandardCharsets.UTF_8)).toString();

        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        String summary = new String(ReferenceVerdicts.frameSummary(
                "B|1\nW|" + keyHash + "|" + winner + "\nA|" + winner + "\n"),
                StandardCharsets.UTF_8);
        fake.posState.put(ReferenceVerdicts.OUTCOME_SERVICE + "\u0000sum|"
                + Utils.HEX.encode(anchorBlock.getBytes()), summary.getBytes(StandardCharsets.UTF_8));
        BlockStoreInterface branchStore = ReferenceVerdicts.branchView(fake.proxy(), 10L,
                anchorBlock, null);

        assertEquals(winner, ReferenceVerdicts.branchConflictWinner(branchStore,
                anchorBlock, key),
                "the branch summary names the accepted anchor as the key winner");
        assertNull(ReferenceVerdicts.branchConflictWinner(branchStore, anchorBlock,
                L1CrosstangleHandler.layerAnchorConflictKeys(distinct.toByteArray()).get(0)),
                "a distinct burn anchor at the same height has no conflicting winner");
    }

    private static LayerAnchor emptyAnchor(String chainId, long height) {
        LayerAnchor anchor = new LayerAnchor(chainId, chainId + ":" + height,
                Sha256Hash.of("head".getBytes()), height, Sha256Hash.of("root".getBytes()),
                null, MerkleProof.buildProofFor(List.of(Sha256Hash.of("head".getBytes())),
                        Sha256Hash.of("head".getBytes())));
        return anchor;
    }

    private static LayerAnchor burnAnchor(String chainId, long height,
            LayerAnchor.AnchorBurn... burns) {
        LayerAnchor anchor = emptyAnchor(chainId, height);
        anchor.setBurns(List.of(burns));
        return anchor;
    }

    private Block anchorBlock(byte[] payload) throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block block = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(payload);
        block.addTransaction(tx);
        return block;
    }

    private Block updateBlock(byte[] payload) throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block block = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.BRIDGE_UPDATE_DATA_CLASS);
        tx.setData(payload);
        block.addTransaction(tx);
        return block;
    }

    private static byte[] update(String sourceChainId, long epoch, Sha256Hash checkpoint1)
            throws Exception {
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash checkpoint0 = Sha256Hash.of(("genesis-" + sourceChainId).getBytes());
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(checkpoint1));
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(sourceChainId, epoch - 1,
                checkpoint0, epoch, checkpoint1, set.getHash(), root1);
        BridgeCheckpointCertificate cert = new BridgeCheckpointCertificate(sourceChainId,
                epoch - 1, checkpoint0, epoch, checkpoint1, set.getHash(), root1, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest).serialize())));
        return new BridgeLightClientUpdate(sourceChainId, epoch, checkpoint1, root1,
                List.of(cert)).toByteArray();
    }
}
