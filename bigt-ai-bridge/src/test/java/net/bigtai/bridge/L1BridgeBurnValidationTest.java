package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.core.MerkleProof;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * C1/H3: L1 consensus validates the burn transaction itself. A burn destroys
 * exactly the declared token amount, conserves every other token and requires
 * canonical chain/vault/recipient/token fields. Only then can an anchor embed
 * it as an AnchorBurn.
 */
class L1BridgeBurnValidationTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final String VAULT_REF =
            "1111111111111111111111111111111111111111111111111111111111111111:0";

    private final NetworkParameters params = TestParams.get();

    private Block blockFor(Transaction tx) {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);
        return b;
    }

    private static final class Fixture {
        TestBridgeStore fake = new TestBridgeStore();
        TestBridgeStoreHolder holder = new TestBridgeStoreHolder(fake);
        BlockStoreInterface store = fake.proxy();
    }

    private static final class TestBridgeStoreHolder {
        final TestBridgeStore fake;

        TestBridgeStoreHolder(TestBridgeStore fake) {
            this.fake = fake;
        }
    }

    private Transaction burnTx(TestBridgeStore fake, long inputAmount, long outputAmount,
            long declaredAmount, String vaultRef, String tokenHex, String recipientAddress,
            String chainId, boolean signInput) throws Exception {
        PQKey owner = PQKey.createNew();
        Address ownerAddress = Address.fromHash160(params, owner.getPubKeyHash());
        Script ownerScript = ScriptBuilder.createOutputScript(ownerAddress);
        Sha256Hash sourceBlock = Sha256Hash.of("burn-source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("burn-source-tx".getBytes());
        byte[] tokenId = Utils.HEX.decode(tokenHex);

        UTXO source = new UTXO();
        source.setBlockHash(sourceBlock);
        source.setHash(sourceTx);
        source.setIndex(1);
        source.setValue(Coin.valueOf(inputAmount, tokenId));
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
        tx.setData(new BridgeBurnInfo(chainId,
                vaultRef != null ? vaultRef : VAULT_REF,
                recipientAddress, declaredAmount, tokenHex).toBytes());
        if (outputAmount > 0) {
            tx.addOutput(Coin.valueOf(outputAmount, tokenId), ownerAddress);
        }
        FreeStandingTransactionOutput connected = new FreeStandingTransactionOutput(params, source);
        tx.addInput(sourceBlock, connected);
        tx.getInputs().get(0).getOutpoint().connectedOutput = connected;
        if (signInput) {
            Sha256Hash sighash = tx.hashForSignature(0, ownerScript.getProgram(),
                    Transaction.SigHash.ALL, false);
            tx.getInputs().get(0).setScriptSig(
                    ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));
        }
        return tx;
    }

    private SolidityState check(Transaction tx) {
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        TestBridgeStore fake = new TestBridgeStore();
        // Fixture outputs were placed by the caller's burnTx into the passed fake.
        return handler.checkFull(SolidityContext.builder()
                .block(blockFor(tx)).store(fake.proxy()).throwExceptions(true).build());
    }

    private SolidityState checkWith(TestBridgeStore fake, Transaction tx) {
        seedIssuedLockFor(fake, tx);
        return checkRaw(fake, tx);
    }

    private SolidityState checkRaw(TestBridgeStore fake, Transaction tx) {
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        return handler.checkFull(SolidityContext.builder()
                .block(blockFor(tx)).store(fake.proxy())
                .branchAnchor(branchAnchor(fake))
                .throwExceptions(true).build());
    }

    private static final java.util.Map<TestBridgeStore,
            java.util.LinkedHashMap<String, Sha256Hash>> BRANCH_WINNERS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final Sha256Hash BURN_BRANCH_ANCHOR =
            Sha256Hash.of("burn-branch-anchor".getBytes());

    private Sha256Hash branchAnchor(TestBridgeStore fake) {
        if (!BRANCH_WINNERS.containsKey(fake)) {
            BRANCH_WINNERS.put(fake, new java.util.LinkedHashMap<>());
            writeSummary(fake);
        }
        return BURN_BRANCH_ANCHOR;
    }

    private void writeSummary(TestBridgeStore fake) {
        java.util.LinkedHashMap<String, Sha256Hash> winners = BRANCH_WINNERS.get(fake);
        StringBuilder sb = new StringBuilder("B|1\n");
        java.util.Set<Sha256Hash> accepted = new java.util.LinkedHashSet<>();
        if (winners != null) {
            for (java.util.Map.Entry<String, Sha256Hash> e : winners.entrySet()) {
                String keyHash = Sha256Hash.of(e.getKey().getBytes(
                        java.nio.charset.StandardCharsets.UTF_8)).toString();
                sb.append("W|").append(keyHash).append('|').append(e.getValue()).append('\n');
                accepted.add(e.getValue());
            }
        }
        for (Sha256Hash h : accepted) {
            sb.append("A|").append(h).append('\n');
        }
        fake.posState.put(
                net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE + "\u0000"
                        + "sum|" + Utils.HEX.encode(BURN_BRANCH_ANCHOR.getBytes()),
                net.bigtai.server.service.base.ReferenceVerdicts
                        .frameSummary(sb.toString()));
    }

    private void seedBranchWinner(TestBridgeStore fake, String conflictKey,
            Sha256Hash blockHash) {
        branchAnchor(fake);
        BRANCH_WINNERS.get(fake).put(conflictKey, blockHash);
        writeSummary(fake);
    }

    private void clearBranchWinner(TestBridgeStore fake, String conflictKey) {
        branchAnchor(fake);
        BRANCH_WINNERS.get(fake).remove(conflictKey);
        writeSummary(fake);
    }

    /** H1 fixture: baseline conservation tests seed the matching issued lock. */
    private void seedIssuedLockFor(TestBridgeStore fake, Transaction tx) {
        if (tx == null || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())
                || tx.getData() == null) {
            return;
        }
        try {
            BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());
            seedIssuedLock(fake, info, info.getAmount(), info.getTokenIdHex());
        } catch (Exception ignored) {
            // negative fixtures expect a different rejection reason
        }
    }

    private void seedIssuedLock(TestBridgeStore fake, BridgeBurnInfo info, long amount,
            String tokenIdHex) {
        if (info == null || !BridgeBurnInfo.isCanonicalVaultRef(info.getVaultRef())
                || info.getChainId() == null) {
            return;
        }
        try {
            String[] parts = info.getVaultRef().split(":");
            String lockKey = L1CrosstangleHandler.issuedLockKey(info.getChainId(),
                    Sha256Hash.wrap(parts[0]), Long.parseLong(parts[1]));
            if (lockKey == null) {
                return;
            }
            Transaction issuance = new Transaction(params);
            issuance.setDataClassName("IssueWrappedToken");
            issuance.setData(Utils.HEX.decode("01"));
            issuance.addOutput(Coin.valueOf(amount, Utils.HEX.decode(tokenIdHex)),
                    Address.fromHash160(params, PQKey.createNew().getPubKeyHash()));
            java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("chainId", info.getChainId());
            data.put("lockBlockHash", parts[0]);
            data.put("lockIndex", Long.parseLong(parts[1]));
            data.put("lockAmount", amount);
            data.put("lockTokenId", tokenIdHex);
            issuance.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
            Block issuer = blockFor(issuance);
            fake.blocks.put(issuer.getHash(), issuer);
            seedBranchWinner(fake, "crosstangle-lock:" + lockKey, issuer.getHash());
        } catch (Exception ignored) {
            // negative fixtures expect a different rejection reason
        }
    }

    private static String burnMarkerKey(BridgeBurnInfo info) {
        return L1CrosstangleHandler.BURN_PREFIX + "crosstangle-burn:" + info.getChainId()
                + ":" + info.getVaultRef().toLowerCase(java.util.Locale.ROOT);
    }

    private String address() {
        return Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
    }

    @Test
    void burnDestroyingDeclaredAmountPasses() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        assertFalse(checkWith(fake, tx).isFailState(),
                "a valid burn transaction must pass L1 CROSSTANGLE consensus");
    }

    @Test
    void burnOfTheNativeWrappedBcTokenPasses() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, "bc", address(),
                params.getChainId(), true);
        assertFalse(checkWith(fake, tx).isFailState(),
                "wrapped bc carries the native 1-byte token id 'bc'");
    }

    @Test
    void burnTokenIdMustBeCanonicalLowercaseHex() throws Exception {
        String recipient = address();
        for (String bad : new String[] { "BC", "b", "0xbc", "zz", "", null }) {
            BridgeBurnInfo info = new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient,
                    1000, bad);
            assertThrows(net.bigtai.exception.BlockInvalidException.class,
                    () -> info.validate(params), "must reject token id " + bad);
        }
        new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient, 1000, "bc").validate(params);
        new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient, 1000, TOKEN_HEX)
                .validate(params);
    }

    @Test
    void burnWithChangeOutputPasses() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 400, 600, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        assertFalse(checkWith(fake, tx).isFailState());
    }

    @Test
    void burnDeclaringMoreThanDestroyedFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 400, 700, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        assertTrue(checkWith(fake, tx).isFailState());
    }

    @Test
    void burnWithoutActuallyDestroyingFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 1000, 10, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        assertTrue(checkWith(fake, tx).isFailState());
    }

    @Test
    void burnWithNonCanonicalVaultRefFails() throws Exception {
        for (String bad : new String[] { "deadbeef:0", "not-a-ref",
                "ABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCD:0",
                "1111111111111111111111111111111111111111111111111111111111111111:1" }) {
            TestBridgeStore fake = new TestBridgeStore();
            Transaction tx = burnTx(fake, 1000, 0, 1000, bad, TOKEN_HEX, address(),
                    params.getChainId(), true);
            assertTrue(checkWith(fake, tx).isFailState(), "non-canonical vaultRef must fail: " + bad);
        }
    }

    @Test
    void burnWithWrongChainIdFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                "other-chain", true);
        assertTrue(checkWith(fake, tx).isFailState());
    }

    @Test
    void burnWithInvalidSignatureFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), false);
        assertTrue(checkWith(fake, tx).isFailState());
    }


    @Test
    void burnOfUnknownIssuedLockFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        assertTrue(checkRaw(fake, tx).isFailState(),
                "H1: a burn for a lock that was never issued must be rejected");
    }

    @Test
    void burnWithWrongLockedAmountFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        seedIssuedLock(fake, BridgeBurnInfo.fromBytes(tx.getData()), 999, TOKEN_HEX);
        assertTrue(checkRaw(fake, tx).isFailState(),
                "H1: a burn amount that differs from the issued lock must be rejected");
    }

    @Test
    void burnWithWrongLockedTokenFails() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        seedIssuedLock(fake, BridgeBurnInfo.fromBytes(tx.getData()), 1000, "bc");
        assertTrue(checkRaw(fake, tx).isFailState(),
                "H1: a burn token that differs from the issued lock must be rejected");
    }

    @Test
    void nodeLocalBurnMarkersDoNotChangeTheBranchBurnVerdict() throws Exception {
        TestBridgeStore nodeA = new TestBridgeStore();
        TestBridgeStore nodeB = new TestBridgeStore();
        Transaction tx = burnTx(nodeA, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        nodeB.outputs.putAll(nodeA.outputs);
        seedIssuedLockFor(nodeA, tx);
        seedIssuedLockFor(nodeB, tx);
        BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());

        // Same branch facts, different local confirmation rows.
        nodeA.posState.put(L1CrosstangleHandler.ISSUED_LOCK_SERVICE + "\u0000"
                        + burnMarkerKey(info),
                Sha256Hash.of("node-a-local-burn".getBytes()).getBytes());

        assertFalse(checkRaw(nodeA, tx).isFailState(),
                "a node-local burn marker must not veto a branch-valid burn (node A)");
        assertFalse(checkRaw(nodeB, tx).isFailState(),
                "a branch-valid burn must pass on a node without the local marker (node B)");

        // Conversely, the branch fact vetoes identically on both nodes even
        // when one node's local marker is absent.
        String burnKey = "crosstangle-burn:" + info.getChainId() + ":"
                + info.getVaultRef().toLowerCase(java.util.Locale.ROOT);
        Sha256Hash branchBurner = Sha256Hash.of("branch-other-burner".getBytes());
        seedBranchWinner(nodeA, burnKey, branchBurner);
        seedBranchWinner(nodeB, burnKey, branchBurner);
        assertTrue(checkRaw(nodeA, tx).isFailState());
        assertTrue(checkRaw(nodeB, tx).isFailState());
    }

    @Test
    void repeatedBurnFailsAndMarkerIsUndoneOnReorg() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        Transaction tx = burnTx(fake, 1000, 0, 1000, VAULT_REF, TOKEN_HEX, address(),
                params.getChainId(), true);
        BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());
        seedIssuedLockFor(fake, tx);
        Block block = blockFor(tx);
        fake.blocks.put(block.getHash(), block);
        String burnKey = "crosstangle-burn:" + info.getChainId() + ":"
                + info.getVaultRef().toLowerCase(java.util.Locale.ROOT);
        seedBranchWinner(fake, burnKey, Sha256Hash.of("other-burn-block".getBytes()));
        assertTrue(checkRaw(fake, tx).isFailState(),
                "H1: a lock already burned by another block must not burn twice");
        clearBranchWinner(fake, burnKey);

        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        SolidityContext confirmCtx = SolidityContext.builder().block(block)
                .blockHash(block.getHash()).chainlength(1).confirmation(true)
                .store(fake.proxy()).build();
        handler.confirm(confirmCtx);
        assertEquals(block.getHash(), Sha256Hash.wrap(fake.posState.get(
                L1CrosstangleHandler.ISSUED_LOCK_SERVICE + "\u0000" + burnMarkerKey(info))));
        seedBranchWinner(fake, burnKey, block.getHash());
        assertTrue(handler.checkPreConfirm(SolidityContext.builder().block(blockFor(tx))
                .blockHash(Sha256Hash.of("second-burn-block".getBytes())).chainlength(2)
                .confirmation(true).branchAnchor(branchAnchor(fake))
                .store(fake.proxy()).build()) == false,
                "H1: a second confirmed burn for the same lock must be vetoed");

        SolidityContext reorgCtx = SolidityContext.builder().block(block)
                .blockHash(block.getHash()).chainlength(1).confirmation(false)
                .store(fake.proxy()).build();
        handler.confirm(reorgCtx);
        assertFalse(fake.posState.containsKey(L1CrosstangleHandler.ISSUED_LOCK_SERVICE
                + "\u0000" + burnMarkerKey(info)),
                "H1: unconfirm must clear the burn marker so a reorged burn can be retried");
    }

    @Test
    void multipleBurnsRoundTripInOneAnchor() throws Exception {
        LayerAnchor anchor = new LayerAnchor("L1", "L1:9",
                Sha256Hash.of("head".getBytes()), 9, Sha256Hash.of("root".getBytes()),
                "sig".getBytes(), new net.bigtai.core.MerkleProof(), null);
        LayerAnchor.AnchorBurn one = new LayerAnchor.AnchorBurn(VAULT_REF, address(), 1000, TOKEN_HEX);
        LayerAnchor.AnchorBurn two = new LayerAnchor.AnchorBurn(
                "2222222222222222222222222222222222222222222222222222222222222222:0",
                address(), 2000, TOKEN_HEX);
        List<LayerAnchor.AnchorBurn> burns = new ArrayList<>();
        burns.add(one);
        burns.add(two);
        anchor.setBurns(burns);
        LayerAnchor parsed = LayerAnchor.parseCanonical(anchor.toByteArray());
        assertEquals(2, parsed.getBurns().size());
        assertEquals(one, parsed.getBurns().get(0));
        assertEquals(two, parsed.getBurns().get(1));
        String json = AnchorBurnList.toJson(anchor.getBurns());
        assertEquals(2, AnchorBurnList.parse(json).size());
    }

    @Test
    void anchorSignatureCoversAllBurns() throws Exception {
        PQKey signer = PQKey.createNew();
        LayerAnchor one = new LayerAnchor("L1", "L1:9",
                Sha256Hash.of("head".getBytes()), 9, Sha256Hash.of("root".getBytes()),
                null, new net.bigtai.core.MerkleProof());
        one.setBurns(List.of(
                new LayerAnchor.AnchorBurn(VAULT_REF, address(), 1000, TOKEN_HEX),
                new LayerAnchor.AnchorBurn(
                        "2222222222222222222222222222222222222222222222222222222222222222:0",
                        address(), 2000, TOKEN_HEX)));
        one.setSignature(signer.sign(one.canonicalDigest()).serialize());
        assertTrue(one.verifySignature(signer));

        LayerAnchor tampered = LayerAnchor.parseCanonical(one.toByteArray());
        // Add a third burn after signing: the signature must no longer verify.
        tampered.addBurn(new LayerAnchor.AnchorBurn(
                "3333333333333333333333333333333333333333333333333333333333333333:0",
                address(), 3000, TOKEN_HEX));
        assertFalse(tampered.verifySignature(signer),
                "the anchor signature must cover the full burn list");
    }

    @Test
    void anchorValidationRequiresCanonicalBurnVaultRef() throws Exception {
        PQKey signer = PQKey.createNew();
        NetworkParameters custom = new TestParams();
        custom.setAnchorChainPubKeys(java.util.Map.of(custom.getChainId(),
                List.of(Utils.HEX.encode(signer.getPublicKeyBytes()))));
        custom.setAnchorChainSignersRequired(1);
        AnchorService service = new AnchorService();
        set(service, "networkParameters", custom);
        set(service, "anchorConfiguration", new AnchorConfiguration());

        Sha256Hash head = Sha256Hash.of("anchor-head".getBytes());
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.ZERO_HASH);
        java.util.Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);

        for (String bad : new String[] { "deadbeef:0", "not-a-ref",
                "ABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCDEFABCD:0",
                "1111111111111111111111111111111111111111111111111111111111111111:1" }) {
            LayerAnchor anchor = new LayerAnchor(custom.getChainId(), custom.getChainId() + ":5",
                    head, 5, root, null, proof,
                    new LayerAnchor.AnchorBurn(bad, address(), 1000, TOKEN_HEX));
            anchor.setSignature(signer.sign(anchor.canonicalDigest()).serialize());
            assertThrows(Exception.class, () -> service.validateAnchor(anchor),
                    "L0 consensus must reject non-canonical vaultRef " + bad);
        }
        LayerAnchor ok = new LayerAnchor(custom.getChainId(), custom.getChainId() + ":5",
                head, 5, root, null, proof,
                new LayerAnchor.AnchorBurn(VAULT_REF, address(), 1000, TOKEN_HEX));
        ok.setSignature(signer.sign(ok.canonicalDigest()).serialize());
        service.validateAnchor(ok);
    }

    @Test
    void anchorPostingCollectsOnlyConfirmedBurnTransactions() throws Exception {
        NetworkParameters custom = new TestParams();
        AnchorService service = new AnchorService();
        set(service, "networkParameters", custom);
        set(service, "anchorConfiguration", new AnchorConfiguration());

        Block confirmed = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction first = new Transaction(custom);
        first.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        first.setData(new BridgeBurnInfo(custom.getChainId(), VAULT_REF, address(), 1000,
                TOKEN_HEX).toBytes());
        Transaction second = new Transaction(custom);
        second.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        second.setData(new BridgeBurnInfo(custom.getChainId(),
                "2222222222222222222222222222222222222222222222222222222222222222:0",
                address(), 2000, TOKEN_HEX).toBytes());
        confirmed.addTransaction(first);
        confirmed.addTransaction(second);
        confirmed.invalidateTransactionHashes();

        Block unconfirmed = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction ignored = new Transaction(custom);
        ignored.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        ignored.setData(new BridgeBurnInfo(custom.getChainId(), VAULT_REF, address(), 3000,
                TOKEN_HEX).toBytes());
        unconfirmed.addTransaction(ignored);
        unconfirmed.invalidateTransactionHashes();

        java.util.Map<Sha256Hash, Block> blocks = new java.util.HashMap<>();
        blocks.put(confirmed.getHash(), confirmed);
        blocks.put(unconfirmed.getHash(), unconfirmed);
        BlockStoreInterface store = (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxyObj, method, args) -> {
                    switch (method.getName()) {
                        case "getLatestConfirmedAnchorByChainId":
                            return null;
                        case "getBlocksInChainlengthInterval":
                            return new ArrayList<>(blocks.keySet());
                        case "isBlockConfirmed":
                            return confirmed.getHash().equals(args[0]);
                        case "get":
                            return blocks.get(args[0]);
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
        java.lang.reflect.Method collect = AnchorService.class
                .getDeclaredMethod("collectConfirmedBurns", BlockStoreInterface.class, long.class);
        collect.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<LayerAnchor.AnchorBurn> collected = (List<LayerAnchor.AnchorBurn>) collect.invoke(service, store, 10L);
        assertEquals(2, collected.size(), "only confirmed BridgeBurnInfo transactions are embedded");
        assertEquals(VAULT_REF, collected.get(0).getVaultRef());
        assertEquals(1000, collected.get(0).getAmount());
        assertEquals(
                "2222222222222222222222222222222222222222222222222222222222222222:0",
                collected.get(1).getVaultRef());
        assertEquals(2000, collected.get(1).getAmount());
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
