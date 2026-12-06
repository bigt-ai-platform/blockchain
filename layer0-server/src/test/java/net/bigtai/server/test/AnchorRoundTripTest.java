package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.server.config.ScheduleConfiguration;

import net.bigtai.bridge.AnchorConfiguration;
import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.ReqCmd;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.MempoolService;
import net.bigtai.utils.OkHttp3Util;

public class AnchorRoundTripTest extends AbstractIntegrationTest {

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    @Autowired
    private AnchorService anchorService;

    @Autowired
    private AnchorConfiguration anchorConfiguration;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        scheduleConfiguration.setChainlength_active(true);
        // Reset any per-chain registry left by a previous test.
        anchorConfiguration.setChainPubKeys(new java.util.HashMap<>());
        anchorConfiguration.setChainSignersRequired(1);
    }

    @AfterEach
    public void restoreScheduler() {
        // The Spring context (and this singleton ScheduleConfiguration) is
        // shared across the whole suite. Leaving the chainlength schedule on
        // makes the health-check watchdog race the next class's resetStore():
        // it can observe the transient "relation settings does not exist" and
        // mark the server not-ready AFTER the reset re-asserts readiness, so a
        // later HTTP submit fails with 103 "service is not ready".
        scheduleConfiguration.setChainlength_active(false);
    }

    private void configureAnchorWithKey(PQKey key) {
        anchorConfiguration.setActive(true);
        anchorConfiguration.setPubKeyHex(Utils.HEX.encode(key.getPublicKeyBytes()));
    }

    /** Builds a signature- and SPV-valid anchor over the given head/root. */
    private LayerAnchor validAnchor(PQKey signKey, Sha256Hash head, long height, Sha256Hash root, MerkleProof proof) {
        LayerAnchor anchor = new LayerAnchor("L1", "L1:" + height, head, height, root, null, proof, null);
        anchor.setSignature(anchor.sign(signKey).serialize());
        return anchor;
    }

    @Test
    public void testUpsertAnchorPromotesOrReplacesLocallyObservedRow() throws Exception {
        Sha256Hash localHash = Sha256Hash.wrap("22".repeat(32));
        Sha256Hash canonicalHash = Sha256Hash.wrap("33".repeat(32));
        Sha256Hash localRoot = Sha256Hash.wrap("44".repeat(32));
        Sha256Hash canonicalRoot = Sha256Hash.wrap("55".repeat(32));

        // A locally posted/observed row at this height, unconfirmed.
        store.saveAnchor(new AnchorRecord("L1", localHash, 7, localRoot, "local-sig",
                UtilGeneseBlock.createGenesis(networkParameters).getHash(), false));

        AnchorRecord confirmed = new AnchorRecord("L1", canonicalHash, 7, canonicalRoot, "l0-sig",
                UtilGeneseBlock.createGenesis(networkParameters).getHash(), true);
        confirmed.setSpvProofHex("l0-proof");
        store.upsertAnchor(confirmed);

        AnchorRecord after = store.getAnchorByChainIdAndHeight("L1", 7);
        assertNotNull(after);
        assertEquals(canonicalHash, after.getL1RewardHeadHash(), "the L0-confirmed sibling replaces the local row");
        assertEquals(canonicalRoot, after.getConfirmedRoot());
        assertEquals("l0-proof", after.getSpvProofHex());
        assertTrue(after.isConfirmed());

        // Same-hash promotion also flips the existing row to confirmed.
        AnchorRecord same = new AnchorRecord("L1", canonicalHash, 7, canonicalRoot, "l0-sig-2",
                UtilGeneseBlock.createGenesis(networkParameters).getHash(), true);
        store.upsertAnchor(same);
        AnchorRecord promoted = store.getAnchorByChainIdAndHeight("L1", 7);
        assertEquals(canonicalHash, promoted.getL1RewardHeadHash());
        assertEquals("l0-sig-2", promoted.getSignatureHex());
        assertTrue(promoted.isConfirmed());
    }

    @Test
    public void testValidateAndSaveAnchor() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);

        LayerAnchor anchor = validAnchor(signKey, head, 1, root, proof);
        anchorService.validateAndSaveAnchor(anchor, UtilGeneseBlock.createGenesis(networkParameters).getHash(), store);

        AnchorRecord saved = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(saved, "Anchor should be saved and retrievable");
        assertEquals(root, saved.getConfirmedRoot());
    }

    @Test
    public void testProcessReceivedAnchor() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        LayerAnchor anchor = validAnchor(signKey, head, 1, root, proof);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block crosstangleBlock = UtilsTest.createBlock(networkParameters, genesis, genesis);
        crosstangleBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        crosstangleBlock.addTransaction(tx);

        anchorService.processReceivedAnchor(crosstangleBlock, store);

        AnchorRecord saved = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(saved, "Anchor should be saved after processing received CROSSTANGLE block");
    }

    @Test
    public void testConfirmAnchor() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Sha256Hash l1Hash = genesis.getHash();
        SignatureBundle sig = signKey.sign(l1Hash);
        LayerAnchor anchor = new LayerAnchor("L1", l1Hash, 1, null, sig.serialize(), null);

        Block crosstangleBlock = UtilsTest.createBlock(networkParameters, genesis, genesis);
        crosstangleBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toJson().getBytes(StandardCharsets.UTF_8));
        crosstangleBlock.addTransaction(tx);

        store.saveAnchor(new AnchorRecord("L1", l1Hash, 1, null,
                Utils.HEX.encode(sig.serialize()), crosstangleBlock.getHash(), false));

        AnchorRecord before = store.getAnchorByBlockHash(crosstangleBlock.getHash());
        assertNotNull(before);
        assertEquals(false, before.isConfirmed());

        anchorService.confirmAnchor(crosstangleBlock, true, store);

        AnchorRecord after = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(after);
        assertEquals(true, after.isConfirmed(), "Anchor must be marked confirmed after confirmAnchor");
    }

    @Test
    public void testUnconfirmAnchor() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Sha256Hash l1Hash = genesis.getHash();
        SignatureBundle sig = signKey.sign(l1Hash);
        LayerAnchor anchor = new LayerAnchor("L1", l1Hash, 1, null, sig.serialize(), null);

        Block crosstangleBlock = UtilsTest.createBlock(networkParameters, genesis, genesis);
        crosstangleBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toJson().getBytes(StandardCharsets.UTF_8));
        crosstangleBlock.addTransaction(tx);

        store.saveAnchor(new AnchorRecord("L1", l1Hash, 1, null,
                Utils.HEX.encode(sig.serialize()), crosstangleBlock.getHash(), true));

        anchorService.confirmAnchor(crosstangleBlock, false, store);

        AnchorRecord after = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(after);
        assertEquals(false, after.isConfirmed(),
                "Anchor must be marked unconfirmed after confirmAnchor(false)");
    }

    @Test
    public void testConfirmAnchorViaHandler() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        LayerAnchor anchor = validAnchor(signKey, head, 1, root, proof);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block crosstangleBlock = UtilsTest.createBlock(networkParameters, genesis, genesis);
        crosstangleBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        crosstangleBlock.addTransaction(tx);

        anchorService.processReceivedAnchor(crosstangleBlock, store);
        anchorService.confirmAnchor(crosstangleBlock, true, store);

        AnchorRecord saved = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(saved);
        assertEquals(true, saved.isConfirmed(),
                "After processReceivedAnchor + confirmAnchor, anchor must be confirmed");
    }

    @Test
    public void testAnchorOverBatchBlockHttpPreservesTypeAndRecords() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        LayerAnchor anchor = validAnchor(signKey, head, 1, root, proof);

        // The type mappings that previously dropped the CROSSTANGLE type on the
        // wire path (F4): without them an anchor is queued/batched as TRANSFER
        // and L0 never records it.
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        assertEquals(BlockType.BLOCKTYPE_CROSSTANGLE, MempoolService.getTransactionType(tx),
                "MempoolService.getTransactionType must map LayerAnchor -> CROSSTANGLE");

        // Full wire path: /batchBlock (HTTP) -> mempool typed queue -> batch
        // drain -> fail-closed save (the L0AnchorHandler now runs) -> bridge
        // records the anchor.
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block crosstangleBlock = Block.createBlock(networkParameters, genesis, genesis);
        crosstangleBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction anchorTx = new Transaction(networkParameters);
        anchorTx.setDataClassName("LayerAnchor");
        anchorTx.setData(anchor.toByteArray());
        crosstangleBlock.addTransaction(anchorTx);

        OkHttp3Util.post(contextRoot + ReqCmd.batchBlock.name(), crosstangleBlock.bitcoinSerialize());
        // M8 routes /batchBlock to exactly ONE consumer. Drain whichever one the
        // shared test context has active — the row batcher is the L0 default, the
        // micro batcher is only on when a test selects it.
        if (scheduleConfiguration.isMicroBatch_active()) {
            assertTrue(blockSaveService.batchBlocksFromMempool() >= 1,
                    "the anchor tx must be batched via the typed mempool queue");
        } else {
            assertFalse(store.getBatchBlockList().isEmpty(),
                    "the anchor tx must be queued as a typed batch row");
            blockSaveService.batchBlocks();
        }

        AnchorRecord saved = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(saved, "the anchor must be recorded on L0 after the wire path");
    }

    @Test
    public void testInvalidAnchorRejectedOnBatchReceivePath() throws Exception {
        PQKey correctKey = PQKey.createNew();
        configureAnchorWithKey(correctKey);
        PQKey wrongKey = PQKey.createNew();

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        // Valid structure, but signed by the WRONG key.
        LayerAnchor anchor = validAnchor(wrongKey, head, 1, root, proof);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block crosstangleBlock = Block.createBlock(networkParameters, genesis, genesis);
        crosstangleBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction anchorTx = new Transaction(networkParameters);
        anchorTx.setDataClassName("LayerAnchor");
        anchorTx.setData(anchor.toByteArray());
        crosstangleBlock.addTransaction(anchorTx);

        OkHttp3Util.post(contextRoot + ReqCmd.batchBlock.name(), crosstangleBlock.bitcoinSerialize());
        // The batch path may reject synchronously (throw) or quarantine the bad
        // block asynchronously; both are fail-closed. The security invariant is
        // that the invalid anchor is never recorded. Drain through whichever
        // consumer /batchBlock queued to (M8: exactly one).
        try {
            if (scheduleConfiguration.isMicroBatch_active()) {
                blockSaveService.batchBlocksFromMempool();
            } else {
                blockSaveService.batchBlocks();
            }
        } catch (Exception expected) {
            // fail-closed rejection
        }
        assertNull(store.getAnchorByChainIdAndHeight("L1", 1),
                "an invalid anchor must never be recorded");
    }

    @Test
    public void testGetAnchorByBlockHash() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        LayerAnchor anchor = validAnchor(signKey, head, 1, root, proof);

        anchorService.validateAndSaveAnchor(anchor, UtilGeneseBlock.createGenesis(networkParameters).getHash(), store);

        AnchorRecord byHash = store.getAnchorByBlockHash(UtilGeneseBlock.createGenesis(networkParameters).getHash());
        assertNotNull(byHash, "getAnchorByBlockHash should find the anchor");
        assertEquals("L1", byHash.getChainId());

        AnchorRecord notFound = store.getAnchorByBlockHash(Sha256Hash.ZERO_HASH);
        assertNull(notFound, "getAnchorByBlockHash should return null for non-existent block hash");
    }

    @Test
    public void testInvalidSignatureRejected() throws Exception {
        PQKey correctKey = PQKey.createNew();
        configureAnchorWithKey(correctKey);

        PQKey wrongKey = PQKey.createNew();
        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        // Valid structure, but signed by the WRONG key.
        LayerAnchor anchor = validAnchor(wrongKey, head, 1, root, proof);

        assertThrows(BlockStoreException.class,
                () -> anchorService.validateAndSaveAnchor(anchor, head, store));
    }

    @Test
    public void testRejectsMismatchedEventId() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        // Valid structure and signature, but the eventId does not match the
        // committed chainId:l1Height (N7).
        LayerAnchor anchor = new LayerAnchor("L1", "some-other-event", head, 1, root, null, proof, null);
        anchor.setSignature(anchor.sign(signKey).serialize());

        assertThrows(BlockStoreException.class,
                () -> anchorService.validateAndSaveAnchor(anchor, head, store),
                "an anchor whose eventId does not match chainId:l1Height must be rejected");
    }

    @Test
    public void testMofNQuorumPersistedAndRevalidated() throws Exception {
        // F6: the FULL M-of-N signature set must be persisted so a remote
        // AnchorRecord revalidates as a quorum, not just the primary signature.
        PQKey k1 = PQKey.createNew();
        PQKey k2 = PQKey.createNew();
        anchorConfiguration.setChainPubKeys(java.util.Map.of("L1",
                java.util.List.of(Utils.HEX.encode(k1.getPublicKeyBytes()),
                        Utils.HEX.encode(k2.getPublicKeyBytes()))));
        anchorConfiguration.setChainSignersRequired(2);
        // validateAnchor requires the global fallback key to be present even
        // when a per-chain registry is used.
        anchorConfiguration.setPubKeyHex(Utils.HEX.encode(k1.getPublicKeyBytes()));

        Sha256Hash head = Sha256Hash.wrap("4444444444444444444444444444444444444444444444444444444444444444");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);

        LayerAnchor anchor = new LayerAnchor("L1", "L1:1", head, 1, root, null, proof, null);
        anchor.setSignature(anchor.sign(k1).serialize()); // primary
        anchor.addSignature(k2);                          // second signer

        anchorService.validateAndSaveAnchor(anchor, head, store);

        AnchorRecord saved = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(saved);
        assertNotNull(saved.getSignatureHexList(), "the M-of-N signature set must be persisted (F6)");

        // The record must revalidate as a 2-of-2 quorum from the persisted list.
        assertTrue(anchorService.revalidateAnchorRecord(saved),
                "a persisted 2-of-2 anchor must revalidate as a quorum");
    }

    @Test
    public void testMerkleProofValid() {
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000001"));
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000002"));
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000003"));
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000004"));
        Collections.sort(leaves);

        Sha256Hash targetLeaf = leaves.get(2);
        MerkleProof.ProofResult result = MerkleProof.buildProof(leaves, 2);
        boolean valid = result.proof.verify(targetLeaf, result.root);
        assertTrue(valid, "Merkle proof must verify");
    }

    @Test
    public void testMerkleProofTampered() {
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(Sha256Hash.wrap("000000000000000000000000000000000000000000000000000000000000000a"));
        leaves.add(Sha256Hash.wrap("000000000000000000000000000000000000000000000000000000000000000b"));
        leaves.add(Sha256Hash.wrap("000000000000000000000000000000000000000000000000000000000000000c"));
        Collections.sort(leaves);

        Sha256Hash tamperedLeaf = Sha256Hash.wrap("ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff");
        MerkleProof.ProofResult result = MerkleProof.buildProof(leaves, 1);
        boolean valid = result.proof.verify(tamperedLeaf, result.root);
        assertEquals(false, valid, "Tampered leaf must not verify");
    }

    @Test
    public void testMerkleProofWrongRoot() {
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(Sha256Hash.wrap("00000000000000000000000000000000000000000000000000000000000000aa"));
        leaves.add(Sha256Hash.wrap("00000000000000000000000000000000000000000000000000000000000000bb"));
        Collections.sort(leaves);

        Sha256Hash targetLeaf = leaves.get(0);
        MerkleProof proof = MerkleProof.buildProof(leaves, 0).proof;
        Sha256Hash wrongRoot = Sha256Hash.wrap("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
        boolean valid = proof.verify(targetLeaf, wrongRoot);
        assertEquals(false, valid, "Wrong root must not verify");
    }

    @Test
    public void testSpvProofInAnchorAccepted() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        Sha256Hash targetHash = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        leaves.add(targetHash);
        Collections.sort(leaves);

        Sha256Hash confirmedRoot = MerkleProof.computeRoot(leaves);
        int leafIdx = leaves.indexOf(targetHash);
        MerkleProof spvProof = MerkleProof.buildProof(leaves, leafIdx).proof;

        LayerAnchor anchor = validAnchor(signKey, targetHash, 1, confirmedRoot, spvProof);

        anchorService.validateAndSaveAnchor(anchor, Sha256Hash.wrap("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"), store);

        AnchorRecord saved = store.getAnchorByChainIdAndHeight("L1", 1);
        assertNotNull(saved, "Anchor with valid SPV proof must be saved");
        assertEquals(confirmedRoot, saved.getConfirmedRoot());
    }

    @Test
    public void testSpvProofTamperedRejected() throws Exception {
        PQKey signKey = PQKey.createNew();
        configureAnchorWithKey(signKey);

        // The anchored head is genuinely in a tree with this root.
        Sha256Hash head = Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111");
        Sha256Hash other = Sha256Hash.wrap("3333333333333333333333333333333333333333333333333333333333333333");
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        leaves.add(head);
        Collections.sort(leaves);
        Sha256Hash confirmedRoot = MerkleProof.computeRoot(leaves);

        // A proof built from an unrelated leaf set does not bind head to root.
        List<Sha256Hash> wrongLeaves = new ArrayList<>();
        wrongLeaves.add(other);
        wrongLeaves.add(Sha256Hash.wrap("ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"));
        Collections.sort(wrongLeaves);
        MerkleProof wrongProof = MerkleProof.buildProofFor(wrongLeaves, other);

        // Signature is valid (covers the tampered proof), but the proof fails.
        LayerAnchor anchor = new LayerAnchor("L1", "L1:1", head, 1, confirmedRoot, null, wrongProof, null);
        anchor.setSignature(anchor.sign(signKey).serialize());

        assertThrows(BlockStoreException.class,
                () -> anchorService.validateAndSaveAnchor(anchor,
                        Sha256Hash.wrap("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"), store),
                "Anchor with tampered SPV proof must be rejected");
    }
}
