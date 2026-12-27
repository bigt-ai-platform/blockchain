package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeProofBundle;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Coin;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Latest review finding 1 regression: advancing the bridge bootstrap on an
 * existing store must preserve the pre-recovery bootstrap and branch ancestry.
 * Historical anchors/issuances (and their delayed vault releases) keep
 * validating while new proofs may start at the recovery checkpoint.
 */
class BridgeRecoveryHistoryReplayTest {

    @AfterEach
    void clearSnapshotCache() throws Exception {
        Field cache = BridgeLightClientStore.class.getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static BridgeCheckpointCertificate cert(String chainId, long prevEpoch,
            Sha256Hash prevCheckpoint, long epoch, Sha256Hash checkpoint, Sha256Hash root,
            ValidatorSetSnapshot set, PQKey signer) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, prevEpoch,
                prevCheckpoint, epoch, checkpoint, set.getHash(), root);
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevCheckpoint, epoch,
                checkpoint, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                        signer.sign(digest).serialize())));
    }

    private static LayerAnchor anchor(TestParams params, long epoch, Sha256Hash head,
            Sha256Hash root, List<BridgeCheckpointCertificate> certs) throws Exception {
        long height = epoch * params.getSlotsPerEpoch();
        LayerAnchor anchor = new LayerAnchor("L0", "L0:" + height, head, height, root, null,
                MerkleProof.buildProofFor(List.of(head), head), null);
        anchor.setCheckpointEpoch(epoch);
        anchor.setCertificates(new ArrayList<>(certs));
        return anchor;
    }

    private static Block anchorBlock(TestParams params, LayerAnchor anchor) throws Exception {
        Block block = Block.setBlock7(params,
                Sha256Hash.of(("recovery-anchor-parent-" + anchor.getCheckpointEpoch()).getBytes()),
                Sha256Hash.of(("recovery-anchor-branch-" + anchor.getCheckpointEpoch()).getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static Block rewardBeacon(TestParams params, Sha256Hash prevReward,
            long chainlength, List<Sha256Hash> refs) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        beacon.addTransaction(tx);
        beacon.invalidateTransactionHashes();
        return beacon;
    }

    private static void seedReferenceSummary(TestBridgeStore fake, Sha256Hash beacon,
            Sha256Hash accepted) {
        fake.posState.put("refout\u0000sum|" + Utils.HEX.encode(beacon.getBytes()),
                ReferenceVerdicts.frameSummary("B|1\nA|" + accepted + "\n"));
    }

    private static TestParams params(String bootstrapSpec) {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", bootstrapSpec));
        return params;
    }

    private static AnchorService anchorService(TestParams params) throws Exception {
        AnchorService service = new AnchorService();
        Field f = AnchorService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    @Test
    void recoveryAdvanceKeepsHistoricalAnchorsReplayableAndAcceptsRecoveryProofs()
            throws Exception {
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("rec-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("rec-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("rec-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("rec-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("rec-cp4".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("rec-cp5".getBytes());
        Sha256Hash cp6 = Sha256Hash.of("rec-cp6".getBytes());
        Sha256Hash cp7 = Sha256Hash.of("rec-cp7".getBytes());
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(cp2));
        Sha256Hash root3 = Sha256Hash.of("rec-root3".getBytes());
        Sha256Hash root4 = Sha256Hash.of("rec-root4".getBytes());
        Sha256Hash root6 = MerkleProof.computeRoot(List.of(cp6));
        Sha256Hash root7 = Sha256Hash.of("rec-root7".getBytes());

        String oldSpec = "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray());
        TestParams oldParams = params(oldSpec);
        TestParams recoveryParams = params("5:" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray()));

        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1, root1, set, validator);
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1, 2, cp2, root2, set, validator);
        BridgeCheckpointCertificate c23 = cert("L0", 2, cp2, 3, cp3, root3, set, validator);
        BridgeCheckpointCertificate c34 = cert("L0", 3, cp3, 4, cp4, root4, set, validator);
        BridgeCheckpointCertificate c56 = cert("L0", 5, cp5, 6, cp6, root6, set, validator);
        BridgeCheckpointCertificate c67 = cert("L0", 6, cp6, 7, cp7, root7, set, validator);
        LayerAnchor anchor1 = anchor(oldParams, 1, cp1, root1, List.of(c01, c12));
        LayerAnchor anchor2 = anchor(oldParams, 2, cp2, root2, List.of(c23, c34));
        LayerAnchor anchor3 = anchor(recoveryParams, 6, cp6, root6, List.of(c56, c67));

        Block genesis = UtilGeneseBlock.createGenesis(oldParams);
        Block anchorBlock1 = anchorBlock(oldParams, anchor1);
        Block anchorBlock2 = anchorBlock(oldParams, anchor2);
        Block anchorBlock3 = anchorBlock(recoveryParams, anchor3);
        Block beacon1 = rewardBeacon(oldParams, genesis.getHash(), 1,
                List.of(anchorBlock1.getHash()));
        Block beacon2 = rewardBeacon(oldParams, beacon1.getHash(), 2,
                List.of(anchorBlock2.getHash()));
        Block beacon3 = rewardBeacon(recoveryParams, beacon2.getHash(), 3,
                List.of(anchorBlock3.getHash()));

        TestBridgeStore fake = new TestBridgeStore();
        fake.params = oldParams;
        for (Block b : List.of(genesis, anchorBlock1, anchorBlock2, anchorBlock3,
                beacon1, beacon2, beacon3)) {
            fake.blocks.put(b.getHash(), b);
        }
        seedReferenceSummary(fake, beacon1.getHash(), anchorBlock1.getHash());
        seedReferenceSummary(fake, beacon2.getHash(), anchorBlock2.getHash());
        seedReferenceSummary(fake, beacon3.getHash(), anchorBlock3.getHash());
        BlockStoreInterface store = fake.proxy();

        // Pin the epoch-0 bootstrap, then advance to the recovery checkpoint.
        BridgeLightClientStore.assertStoredBootstrapMatches(store, oldParams);
        assertDoesNotThrow(
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        recoveryParams),
                "an existing store must accept a strictly newer recovery bootstrap");
        fake.params = recoveryParams;

        List<BridgeLightClientState> historicalStates = BridgeLightClientStore.branchStates(
                "L0", beacon2.getHash(), recoveryParams, store);
        assertEquals(0L, historicalStates.get(0).getEpoch(),
                "pre-recovery epoch-0 bootstrap must stay the branch ancestry base");
        assertEquals(cp0, historicalStates.get(0).getCheckpointHash());
        assertEquals(4L, historicalStates.get(historicalStates.size() - 1).getEpoch(),
                "historical anchors must still replay after the recovery advance");
        assertEquals(cp4, historicalStates.get(historicalStates.size() - 1)
                .getCheckpointHash());

        List<BridgeLightClientState> postRecoveryStates = BridgeLightClientStore.branchStates(
                "L0", beacon3.getHash(), recoveryParams, store);
        assertEquals(7L, postRecoveryStates.get(postRecoveryStates.size() - 1).getEpoch(),
                "a proof starting at the recovery checkpoint must advance the branch state");
        assertEquals(cp7, postRecoveryStates.get(postRecoveryStates.size() - 1)
                .getCheckpointHash());

        AnchorService service = anchorService(recoveryParams);
        // Delayed VaultReleaseInfo path: revalidate an already confirmed anchor
        // against the branch after the recovery advance.
        assertDoesNotThrow(() -> service.validateAnchor(anchor1, beacon1.getHash(), store),
                "a pre-recovery anchor must remain valid for a delayed vault release");
        // Fresh-sync path: validating the historical anchor block from genesis.
        assertDoesNotThrow(() -> service.validateNewAnchor(anchor1, genesis.getHash(), store),
                "a historical anchor block must still validate during a fresh sync");
        // A new anchor whose proof starts at the recovery checkpoint.
        assertDoesNotThrow(() -> service.validateNewAnchor(anchor3, beacon2.getHash(), store),
                "a proof starting at the recovery checkpoint must validate");
    }

    @Test
    void historicalIssuanceBlockStillValidatesAfterRecoveryAdvance() throws Exception {
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("rec-issuance-cp0".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("rec-issuance-cp5".getBytes());
        String oldSpec = "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray());
        TestParams oldParams = params(oldSpec);
        TestParams recoveryParams = params("5:" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray()));

        PQKey holder = PQKey.createNew();
        Address beneficiary = Address.fromHash160(oldParams, holder.getPubKeyHash());
        Address vault = Address.fromHash160(oldParams, PQKey.createNew().getPubKeyHash());
        Script vaultScript = ScriptBuilder.createOutputScript(vault);
        oldParams.setBridgeVaultScripts(Map.of(oldParams.getChainId(),
                Utils.HEX.encode(vaultScript.getProgram())));
        recoveryParams.setBridgeVaultScripts(oldParams.getBridgeVaultScripts());

        long amount = 1234L;
        Transaction lock = new Transaction(oldParams);
        lock.addInput(TransactionInput.fromScriptBytes(oldParams, lock, new byte[0]));
        lock.addOutput(Coin.valueOf(amount, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID),
                vault);
        lock.setDataClassName("PegInInfo");
        lock.setData(Json.jsonmapper().writeValueAsBytes(
                Map.of("chainId", oldParams.getChainId())));
        lock.setToAddressInSubtangle(beneficiary.getHash160());

        Block genesis = UtilGeneseBlock.createGenesis(oldParams);
        Block lockBlock = Block.createBlock(oldParams, genesis, genesis);
        lockBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        lockBlock.addTransaction(lock);
        Sha256Hash lockBlockHash = lockBlock.getHash();
        Sha256Hash root = MerkleProof.computeRoot(List.of(lockBlockHash));
        MerkleProof blockProof = MerkleProof.buildProofFor(List.of(lockBlockHash), lockBlockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(List.of(lock.getWitnessHash()), 0);
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest("L0", 0, cp0, 1,
                lockBlockHash, set.getHash(), root);
        BridgeCheckpointCertificate certificate = new BridgeCheckpointCertificate("L0", 0,
                cp0, 1, lockBlockHash, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest).serialize())));
        Sha256Hash checkpoint2 = Sha256Hash.of("rec-issuance-checkpoint2".getBytes());
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(checkpoint2));
        Sha256Hash digest2 = BridgeCheckpointDigest.signingDigest("L0", 1, lockBlockHash, 2,
                checkpoint2, set.getHash(), root2);
        BridgeCheckpointCertificate finalityLink = new BridgeCheckpointCertificate("L0", 1,
                lockBlockHash, 2, checkpoint2, set.getHash(), root2, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest2).serialize())));
        BridgeProofBundle bundle = new BridgeProofBundle("L0", 1, lockBlockHash, root,
                List.of(certificate, finalityLink), lockBlock.bitcoinSerialize(), 0, txProof,
                blockProof);
        String proofHex = Utils.HEX.encode(bundle.toByteArray());

        Map<String, Object> issuanceData = new HashMap<>();
        issuanceData.put("chainId", oldParams.getChainId());
        issuanceData.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, lockBlockHash.toString());
        issuanceData.put(L1CrosstangleHandler.LOCK_INDEX_KEY, 0);
        issuanceData.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, amount);
        issuanceData.put(L1CrosstangleHandler.LOCK_TOKEN_ID_KEY,
                Utils.HEX.encode(net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID));
        issuanceData.put(L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, beneficiary.toBase58());
        issuanceData.put(L1CrosstangleHandler.BRIDGE_PROOF_KEY, proofHex);
        Transaction mint = new Transaction(oldParams);
        mint.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        mint.setData(Json.jsonmapper().writeValueAsBytes(issuanceData));
        mint.addOutput(Coin.valueOf(amount,
                net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID), beneficiary);
        Block mintBlock = Block.createBlock(oldParams, genesis, genesis);
        mintBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        mintBlock.addTransaction(mint);
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(),
                recoveryParams);

        // Existing store: pinned epoch-0 bootstrap, advanced to recovery epoch 5.
        TestBridgeStore existing = new TestBridgeStore();
        existing.params = oldParams;
        existing.blocks.put(genesis.getHash(), genesis);
        existing.blocks.put(lockBlock.getHash(), lockBlock);
        existing.blocks.put(mintBlock.getHash(), mintBlock);
        BlockStoreInterface existingStore = existing.proxy();
        BridgeLightClientStore.assertStoredBootstrapMatches(existingStore, oldParams);
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(
                existingStore, recoveryParams));
        existing.params = recoveryParams;
        SolidityState accepted = handler.checkFull(SolidityContext.builder()
                .block(mintBlock).store(existingStore).branchAnchor(genesis.getHash())
                .throwExceptions(true).build());
        assertFalse(accepted.isFailState(),
                "a historical issuance block must still validate after a recovery bootstrap "
                        + "advance on an existing store");

        // Fresh node given both the original epoch-0 and recovery specs in the
        // configuration must reach the same verdict during genesis sync.
        TestBridgeStore fresh = new TestBridgeStore();
        fresh.params = recoveryParams;
        fresh.blocks.put(genesis.getHash(), genesis);
        fresh.blocks.put(lockBlock.getHash(), lockBlock);
        fresh.blocks.put(mintBlock.getHash(), mintBlock);
        TestParams multiSpec = params(oldSpec + "|5:" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray()));
        multiSpec.setBridgeVaultScripts(oldParams.getBridgeVaultScripts());
        L1CrosstangleHandler freshHandler = new L1CrosstangleHandler(
                new BridgeConfiguration(), multiSpec);
        SolidityState freshState = freshHandler.checkFull(SolidityContext.builder()
                .block(mintBlock).store(fresh.proxy()).branchAnchor(genesis.getHash())
                .throwExceptions(true).build());
        assertFalse(freshState.isFailState(),
                "a fresh node carrying both specs must validate historical issuance blocks");
        assertTrue(BridgeLightClientStore.trustedBootstraps("L0", multiSpec, fresh.proxy())
                        .size() == 2,
                "the multi-spec configuration must expose both trusted bootstraps");
    }
}
