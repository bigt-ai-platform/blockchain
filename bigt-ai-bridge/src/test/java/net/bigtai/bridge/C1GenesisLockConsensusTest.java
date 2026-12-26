package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeProofBundle;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeGenesisLock;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Coin;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * C1 (2026-12-26 review), Phase 0 reproduction.
 *
 * <p>The pre-reset lock list is committed into the L1 genesis hash. A listed
 * CARRIED lock may be burned once for its exact amount/token so its still
 * locked L0 collateral can be released, but it must never mint again. A
 * CONSUMED lock may neither mint nor burn. An unlisted lock behaves exactly as
 * before and still mints from a valid light-client proof.
 */
class C1GenesisLockConsensusTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final Sha256Hash BURN_ANCHOR =
            Sha256Hash.of("c1-burn-branch-anchor".getBytes());

    @AfterEach
    void clearSnapshotCache() throws Exception {
        Field cache = BridgeLightClientStore.class.getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static BlockStoreInterface posStore(Map<String, byte[]> pos,
            Map<Sha256Hash, Block> blocks) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                C1GenesisLockConsensusTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getPosState":
                            return pos.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] value = (byte[]) args[2];
                            pos.put(args[0] + "\u0000" + args[1],
                                    value == null ? null
                                            : java.util.Arrays.copyOf(value, value.length));
                            return null;
                        }
                        case "getPosStateByServicePrefix":
                            return java.util.Collections.emptyMap();
                        case "deletePosState":
                            pos.remove(args[0] + "\u0000" + args[1]);
                            return null;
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

    private static Transaction issuance(NetworkParameters params, Address beneficiary, long amount,
            Sha256Hash lockBlockHash, String proofHex) throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("chainId", params.getChainId());
        data.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, lockBlockHash.toString());
        data.put(L1CrosstangleHandler.LOCK_INDEX_KEY, 0);
        data.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, amount);
        data.put(L1CrosstangleHandler.LOCK_TOKEN_ID_KEY,
                Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        data.put(L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, beneficiary.toBase58());
        if (proofHex != null) {
            data.put(L1CrosstangleHandler.BRIDGE_PROOF_KEY, proofHex);
        }
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        tx.addOutput(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID), beneficiary);
        return tx;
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

    /** L0 lock block and a valid finality proof for it, on an L0-side params. */
    private static final class LockProof {
        final Sha256Hash lockBlockHash;
        final String proofHex;
        final long amount;
        final Address vault;
        final Address beneficiary;

        LockProof(Sha256Hash lockBlockHash, String proofHex, long amount, Address vault,
                Address beneficiary) {
            this.lockBlockHash = lockBlockHash;
            this.proofHex = proofHex;
            this.amount = amount;
            this.vault = vault;
            this.beneficiary = beneficiary;
        }
    }

    private static LockProof buildValidLockProof() throws Exception {
        TestParams l0 = new TestParams();
        l0.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set0 = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash checkpoint0 = Sha256Hash.of("c1-l0-checkpoint-0".getBytes());
        l0.setBridgeBootstrapStates(Map.of("L0",
                "0:" + checkpoint0 + ":" + Utils.HEX.encode(set0.toByteArray())));

        Address beneficiary = Address.fromHash160(l0, PQKey.createNew().getPubKeyHash());
        Address vault = Address.fromHash160(l0, PQKey.createNew().getPubKeyHash());
        long amount = 1234L;
        Transaction lock = new Transaction(l0);
        lock.addInput(TransactionInput.fromScriptBytes(l0, lock, new byte[0]));
        lock.addOutput(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID), vault);
        lock.setDataClassName("PegInInfo");
        lock.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", l0.getChainId())));
        lock.setToAddressInSubtangle(beneficiary.getHash160());

        Block genesis = UtilGeneseBlock.createGenesis(l0);
        Block lockBlock = Block.createBlock(l0, genesis, genesis);
        lockBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        lockBlock.addTransaction(lock);
        Sha256Hash lockBlockHash = lockBlock.getHash();
        Sha256Hash root = MerkleProof.computeRoot(List.of(lockBlockHash));
        MerkleProof blockProof = MerkleProof.buildProofFor(List.of(lockBlockHash), lockBlockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(List.of(lock.getWitnessHash()), 0);
        BridgeCheckpointCertificate certificate = cert("L0", 0, checkpoint0, 1, lockBlockHash,
                root, set0, validator);
        Sha256Hash checkpoint2 = Sha256Hash.of("c1-l0-checkpoint-2".getBytes());
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(checkpoint2));
        BridgeCheckpointCertificate finalityLink = cert("L0", 1, lockBlockHash, 2, checkpoint2,
                root2, set0, validator);
        BridgeProofBundle bundle = new BridgeProofBundle("L0", 1, lockBlockHash, root,
                List.of(certificate, finalityLink), lockBlock.bitcoinSerialize(), 0, txProof,
                blockProof);
        return new LockProof(lockBlockHash, Utils.HEX.encode(bundle.toByteArray()), amount, vault,
                beneficiary);
    }

    private static TestParams l1Params(LockProof proof, List<BridgeGenesisLock> locks)
            throws Exception {
        TestParams l1 = new TestParams();
        l1.setBridgeLightClientEnabled(true);
        if (locks != null) {
            l1.setBridgeGenesisLocks(locks);
        }
        // L1 bootstraps the same L0 checkpoint and validator set as the proof:
        // extract them from the certificate itself.
        BridgeProofBundle parsed = BridgeProofBundle.parse(Utils.HEX.decode(proof.proofHex));
        BridgeCheckpointCertificate cert0 = parsed.getCertificates().get(0);
        ValidatorSetSnapshot set = cert0.getNextValidatorSet();
        Sha256Hash cp0 = cert0.getPreviousCheckpointHash();
        l1.setBridgeBootstrapStates(Map.of("L0",
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        Script vaultScript = ScriptBuilder.createOutputScript(proof.vault);
        l1.setBridgeVaultScripts(Map.of(l1.getChainId(),
                Utils.HEX.encode(vaultScript.getProgram())));
        return l1;
    }

    private static SolidityState mint(TestParams l1, LockProof proof, Address beneficiary) {
        Block genesis = UtilGeneseBlock.createGenesis(l1);
        Map<String, byte[]> pos = new HashMap<>();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), l1);
        Block mintBlock = Block.createBlock(l1, genesis, genesis);
        mintBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        try {
            mintBlock.addTransaction(issuance(l1, beneficiary, proof.amount,
                    proof.lockBlockHash, proof.proofHex));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return handler.checkFull(SolidityContext.builder().block(mintBlock)
                .store(posStore(pos, blocks)).branchAnchor(genesis.getHash())
                .throwExceptions(true).build());
    }

    private static Address beneficiary(NetworkParameters params) {
        return Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
    }

    @Test
    void carriedGenesisLockCannotBeMintedEvenWithValidProof() throws Exception {
        LockProof proof = buildValidLockProof();
        TestParams l1 = l1Params(proof, List.of(new BridgeGenesisLock(proof.lockBlockHash, 0,
                proof.amount, TOKEN_HEX, BridgeGenesisLock.Status.CARRIED)));
        assertTrue(mint(l1, proof, proof.beneficiary).isFailState(),
                "C1: a carried lock must never mint again on the fresh L1 chain");
    }

    @Test
    void consumedGenesisLockCannotBeMinted() throws Exception {
        LockProof proof = buildValidLockProof();
        TestParams l1 = l1Params(proof, List.of(new BridgeGenesisLock(proof.lockBlockHash, 0,
                proof.amount, TOKEN_HEX, BridgeGenesisLock.Status.CONSUMED)));
        assertTrue(mint(l1, proof, proof.beneficiary).isFailState(),
                "C1: a consumed lock must never mint again");
    }

    @Test
    void unlistedLockStillMintsOnceWithTheLockListPresent() throws Exception {
        LockProof proof = buildValidLockProof();
        // The list is non-empty but names another outpoint, so this lock is
        // not a carry-over and still mints exactly as before.
        TestParams l1 = l1Params(proof, List.of(new BridgeGenesisLock(
                Sha256Hash.of("some-other-lock".getBytes()), 0, proof.amount, TOKEN_HEX,
                BridgeGenesisLock.Status.CARRIED)));
        assertFalse(mint(l1, proof, proof.beneficiary).isFailState(),
                "C1: an unlisted lock must still mint from a valid proof");
    }

    // ------------------------------------------------------------------
    // Burn side of C1
    // ------------------------------------------------------------------

    private static Block blockFor(NetworkParameters params, Transaction tx) {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);
        return b;
    }

    private static Transaction burnTx(NetworkParameters params, TestBridgeStore fake,
            long declaredAmount, String tokenHex, String vaultRef) throws Exception {
        PQKey owner = PQKey.createNew();
        Address ownerAddress = Address.fromHash160(params, owner.getPubKeyHash());
        Script ownerScript = ScriptBuilder.createOutputScript(ownerAddress);
        Sha256Hash sourceBlock = Sha256Hash.of("c1-burn-source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("c1-burn-source-tx".getBytes());
        byte[] tokenId = Utils.HEX.decode(tokenHex);
        UTXO source = new UTXO();
        source.setBlockHash(sourceBlock);
        source.setHash(sourceTx);
        source.setIndex(1);
        source.setValue(Coin.valueOf(declaredAmount, tokenId));
        source.setTokenid(tokenHex);
        source.setAddress(ownerAddress.toBase58());
        source.setScript(ownerScript);
        source.setConfirmed(true);
        source.setSpent(false);
        fake.outputs.put(sourceBlock + ":" + sourceTx + ":1", source);

        Transaction tx = new Transaction(params);
        tx.setVersion(net.bigtai.crypto.pq.PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(ownerAddress.getHash160());
        tx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        tx.setData(new BridgeBurnInfo(params.getChainId(), vaultRef,
                Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58(),
                declaredAmount, tokenHex).toBytes());
        FreeStandingTransactionOutput connected =
                new FreeStandingTransactionOutput(params, source);
        tx.addInput(sourceBlock, connected);
        tx.getInputs().get(0).getOutpoint().connectedOutput = connected;
        Sha256Hash sighash = tx.hashForSignature(0, ownerScript.getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));
        return tx;
    }

    private static void writeEmptyBranchSummary(TestBridgeStore fake) {
        String key = ReferenceVerdicts.OUTCOME_SERVICE + "\u0000" + "sum|"
                + Utils.HEX.encode(BURN_ANCHOR.getBytes());
        fake.posState.put(key, ReferenceVerdicts.frameSummary("B|1\n"));
    }

    private static void seedBurnWinner(TestBridgeStore fake, BridgeBurnInfo info,
            Sha256Hash winner) {
        String burnKey = "crosstangle-burn:" + info.getChainId() + ":"
                + info.getVaultRef().toLowerCase(java.util.Locale.ROOT);
        String keyHash = Sha256Hash.of(burnKey.getBytes(
                java.nio.charset.StandardCharsets.UTF_8)).toString();
        String key = ReferenceVerdicts.OUTCOME_SERVICE + "\u0000" + "sum|"
                + Utils.HEX.encode(BURN_ANCHOR.getBytes());
        fake.posState.put(key, ReferenceVerdicts.frameSummary(
                "B|1\nW|" + keyHash + "|" + winner + "\nA|" + winner + "\n"));
    }

    private static SolidityState checkBurn(TestParams params, TestBridgeStore fake,
            Transaction tx) {
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(),
                params);
        return handler.checkFull(SolidityContext.builder()
                .block(blockFor(params, tx)).store(fake.proxy())
                .branchAnchor(BURN_ANCHOR).throwExceptions(true).build());
    }

    private static TestParams carryParams(LockProof proof, BridgeGenesisLock.Status status) {
        TestParams p = new TestParams();
        p.setBridgeGenesisLocks(List.of(new BridgeGenesisLock(proof.lockBlockHash, 0,
                proof.amount, TOKEN_HEX, status)));
        return p;
    }

    @Test
    void carriedLockBurnsExactlyOnceForItsLockedAmountAndToken() throws Exception {
        LockProof proof = buildValidLockProof();
        TestParams p = carryParams(proof, BridgeGenesisLock.Status.CARRIED);
        TestBridgeStore fake = new TestBridgeStore();
        writeEmptyBranchSummary(fake);
        String vaultRef = proof.lockBlockHash + ":0";
        Transaction tx = burnTx(p, fake, proof.amount, TOKEN_HEX, vaultRef);
        assertFalse(checkBurn(p, fake, tx).isFailState(),
                "C1: a carried lock must be burnable once to release its L0 collateral");

        BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());
        seedBurnWinner(fake, info, Sha256Hash.of("another-burner".getBytes()));
        assertTrue(checkBurn(p, fake, tx).isFailState(),
                "C1: a carried lock must burn at most once");
    }

    @Test
    void consumedGenesisLockCannotBurn() throws Exception {
        LockProof proof = buildValidLockProof();
        TestParams p = carryParams(proof, BridgeGenesisLock.Status.CONSUMED);
        TestBridgeStore fake = new TestBridgeStore();
        writeEmptyBranchSummary(fake);
        Transaction tx = burnTx(p, fake, proof.amount, TOKEN_HEX,
                proof.lockBlockHash + ":0");
        assertTrue(checkBurn(p, fake, tx).isFailState(),
                "C1: a consumed lock must never burn again");
    }

    @Test
    void carriedLockBurnMustMatchTheLockedAmountAndToken() throws Exception {
        LockProof proof = buildValidLockProof();
        TestParams p = carryParams(proof, BridgeGenesisLock.Status.CARRIED);
        TestBridgeStore wrongAmount = new TestBridgeStore();
        writeEmptyBranchSummary(wrongAmount);
        Transaction badAmount = burnTx(p, wrongAmount, proof.amount + 1, TOKEN_HEX,
                proof.lockBlockHash + ":0");
        assertTrue(checkBurn(p, wrongAmount, badAmount).isFailState(),
                "C1: a carried lock burn must match its locked amount");

        TestBridgeStore wrongToken = new TestBridgeStore();
        writeEmptyBranchSummary(wrongToken);
        Transaction badToken = burnTx(p, wrongToken, proof.amount, "bc",
                proof.lockBlockHash + ":0");
        assertTrue(checkBurn(p, wrongToken, badToken).isFailState(),
                "C1: a carried lock burn must match its locked token");
    }
}
