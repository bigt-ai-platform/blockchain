package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeService;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.bridge.VaultReleaseInfo;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F3 regression: vault-release validation must judge the burn anchor's
 * confirmation from the RELEASE BLOCK's branch ancestry, never from this
 * node's local {@code blocks.confirmed} flag. Two stores with identical chain
 * data and different local flags must reach the same verdict; an anchor whose
 * confirmation is not yet provable defers; an anchor confirmed only on an
 * incompatible branch is rejected; store read failures defer.
 */
public class VaultReleaseAnchorConfirmDeterminismDbTest {

    private static final String DB_X = "bigtangle_vault_release_x";
    private static final String DB_Y = "bigtangle_vault_release_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final String CHAIN_ID = "ordermatch";
    private static final long AMOUNT = 100_000L;

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private PQKey vaultKey;
    private PQKey recipientKey;
    private PQKey anchorKey;
    private Block genesis;
    private Block pegInBlock;
    private UTXO vaultUtxo;
    private Block anchorBlock;
    private L0AnchorHandler handler;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = new TestParams();
        vaultKey = PQKey.createNew();
        recipientKey = PQKey.createNew();
        anchorKey = PQKey.createNew();
        Address vaultAddress = Address.fromHash160(params, vaultKey.getPubKeyHash());
        params.setBridgeVaultScripts(Map.of(CHAIN_ID,
                Utils.HEX.encode(ScriptBuilder.createOutputScript(vaultAddress).getProgram())));

        storeX = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();

        genesis = UtilGeneseBlock.createGenesis(params);
        pegInBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), genesis.getTimeSeconds() + 1, 0);
        pegInBlock.setTime(genesis.getTimeSeconds() + 1);
        pegInBlock.invalidateTransactionHashes();
        vaultUtxo = vaultUtxo(pegInBlock, vaultKey, params, AMOUNT);
        anchorBlock = anchorBlock(genesis, anchorKey, "ordermatch:7", 7L,
                pegInBlock.getHash() + ":0", recipientKey, AMOUNT,
                Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        handler = new L0AnchorHandler(mock(AnchorService.class), mock(BridgeService.class));
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void differentLocalConfirmedFlagsYieldTheSameAcceptedVerdict() throws Exception {
        Block confirmingBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of(anchorBlock.getHash()));
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installBase(store);
            put(store, confirmingBeacon, 100L);
            BranchFactTestSupport.materializeSummary(confirmingBeacon, store);
        }
        // Identical chain data; only the node-local blocks.confirmed flag differs.
        storeX.updateBlockEvaluationConfirmed(anchorBlock.getHash(), true);
        storeY.updateBlockEvaluationConfirmed(anchorBlock.getHash(), false);

        Block release = releaseBlock();
        SolidityState onX = handler.checkFull(ctx(release, storeX, confirmingBeacon.getHash()));
        SolidityState onY = handler.checkFull(ctx(release, storeY, confirmingBeacon.getHash()));
        assertEquals(SolidityState.State.Success, onX.getState(),
                "node with local confirmed flag true must accept");
        assertEquals(SolidityState.State.Success, onY.getState(),
                "node with local confirmed flag false must reach the same valid verdict");
    }

    @Test
    public void storedButNotProvablyConfirmedAnchorDefers() throws Exception {
        Block emptyBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L, List.of());
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installBase(store);
            put(store, emptyBeacon, 100L);
            BranchFactTestSupport.materializeSummary(emptyBeacon, store);
        }
        SolidityState state = handler.checkFull(ctx(releaseBlock(), storeX, emptyBeacon.getHash()));
        assertEquals(SolidityState.State.MissingCalculation, state.getState(),
                "an anchor whose confirmation cannot be proven from ancestry must defer, not invalidate");
    }

    @Test
    public void anchorConfirmedOnlyOnAnIncompatibleBranchDefersUntilTheBranchAdvances() throws Exception {
        Block anchorBranchBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of(anchorBlock.getHash()));
        Block otherBranchBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of());
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installBase(store);
            put(store, anchorBranchBeacon, 100L);
            put(store, otherBranchBeacon, 100L);
            BranchFactTestSupport.materializeSummary(anchorBranchBeacon, store);
            BranchFactTestSupport.materializeSummary(otherBranchBeacon, store);
            // Durable confirmation index proves the anchor was confirmed by a
            // beacon that is not on the release branch's ancestry.
            store.updateBlockEvaluationConfirmedBatch(
                    List.of(anchorBlock.getHash()), List.of(100L),
                    List.of(anchorBranchBeacon.getHash()));
        }
        // The local confirmation index names a beacon on another branch, but
        // the release branch itself has not decided the anchor yet. Both a
        // node with and a node without that local index must defer (item 4).
        Block release = releaseBlock();
        SolidityState onX = handler.checkFull(ctx(release, storeX, otherBranchBeacon.getHash()));
        SolidityState onY = handler.checkFull(ctx(release, storeY, otherBranchBeacon.getHash()));
        assertEquals(SolidityState.State.MissingCalculation, onX.getState(),
                "a node whose local index points at another branch must defer, not invalidate");
        assertEquals(onX.getState(), onY.getState(),
                "nodes with and without the later local confirming beacon must agree");

        // Once the release branch itself confirms the anchor, the same release
        // succeeds on both stores.
        Block laterBeacon = BranchFactTestSupport.beacon(params, otherBranchBeacon,
                otherBranchBeacon.getHash(), 101L, List.of(anchorBlock.getHash()));
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            put(store, laterBeacon, 101L);
            BranchFactTestSupport.materializeSummary(laterBeacon, store);
        }
        SolidityState advancedX = handler.checkFull(ctx(release, storeX, laterBeacon.getHash()));
        SolidityState advancedY = handler.checkFull(ctx(release, storeY, laterBeacon.getHash()));
        assertEquals(SolidityState.State.Success, advancedX.getState(),
                "the release succeeds once the branch confirms the anchor");
        assertEquals(SolidityState.State.Success, advancedY.getState());
    }

    @Test
    public void anchorRecordedVetoedOnTheReleaseBranchIsInvalid() throws Exception {
        Block vetoBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of());
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installBase(store);
            put(store, vetoBeacon, 100L);
            store.savePosState(
                    net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(vetoBeacon.getHash().getBytes()),
                    net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(
                            "B|1\nL|" + anchorBlock.getHash() + "\n"));
        }
        SolidityState state = handler.checkFull(ctx(releaseBlock(), storeX, vetoBeacon.getHash()));
        assertEquals(SolidityState.State.Invalid, state.getState(),
                "a branch that recorded the anchor as vetoed rejects the release deterministically");
    }

    @Test
    public void prunedBeaconBodiesDoNotChangeTheReleaseVerdict() throws Exception {
        Block confirmingBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of(anchorBlock.getHash()));
        installBase(storeX);
        put(storeX, confirmingBeacon, 100L);
        BranchFactTestSupport.materializeSummary(confirmingBeacon, storeX);
        // Simulate a fullpruned node: the old beacon body is gone, but the
        // branch outcome summary and the anchor body remain readable.
        BlockStoreInterface pruned = nullOnGet(storeX, confirmingBeacon.getHash());
        SolidityState state = handler.checkFull(ctx(releaseBlock(), pruned,
                confirmingBeacon.getHash()));
        assertEquals(SolidityState.State.Success, state.getState(),
                "a pruned beacon body must not defer or invalidate a release whose branch summary "
                        + "accepted the anchor");
    }

    @Test
    public void storeReadFailureDuringConfirmationDefers() throws Exception {
        Block confirmingBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of(anchorBlock.getHash()));
        installBase(storeX);
        put(storeX, confirmingBeacon, 100L);
        // No materialized summary: resolving the branch outcome must read the
        // confirming beacon's reward ancestry, which fails here.
        BlockStoreInterface flaky = flakyOnGet(storeX, confirmingBeacon.getHash());
        SolidityState state = handler.checkFull(ctx(releaseBlock(), flaky, confirmingBeacon.getHash()));
        assertEquals(SolidityState.State.MissingCalculation, state.getState(),
                "a store read failure must defer, never become a permanent Invalid verdict");
    }

    @Test
    public void missingOrPrunedAnchorBodyDefers() throws Exception {
        Block confirmingBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of(anchorBlock.getHash()));
        installBase(storeX);
        put(storeX, confirmingBeacon, 100L);
        BranchFactTestSupport.materializeSummary(confirmingBeacon, storeX);
        BlockStoreInterface pruned = nullOnGet(storeX, anchorBlock.getHash());
        SolidityState state = handler.checkFull(ctx(releaseBlock(), pruned, confirmingBeacon.getHash()));
        assertEquals(SolidityState.State.MissingCalculation, state.getState(),
                "a missing or pruned anchor body must defer, never become a permanent Invalid verdict");
    }

    // ---- fixture helpers ---------------------------------------------------

    private void installBase(PostgreSQLFullBlockStore store) throws Exception {
        put(store, genesis, 0L);
        put(store, pegInBlock, 0L);
        put(store, anchorBlock, 0L);
        store.addUnspentTransactionOutput(List.of(vaultUtxo));
    }

    private SolidityContext ctx(Block release, BlockStoreInterface store, Sha256Hash branchAnchor) {
        ServiceBaseCheck base = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        return SolidityContext.builder().block(release).store(store)
                .blockHash(release.getHash()).confirmation(false).chainlength(0L)
                .branchAnchor(branchAnchor).base(base).build();
    }

    private Block releaseBlock() throws Exception {
        Transaction tx = new Transaction(params);
        tx.setVersion(net.bigtai.crypto.pq.PQConstants.TX_PQ_VERSION);
        net.bigtai.wallet.FreeStandingTransactionOutput co =
                new net.bigtai.wallet.FreeStandingTransactionOutput(params, vaultUtxo);
        tx.addInput(vaultUtxo.getBlockHash(), co);
        tx.getInputs().get(0).getOutpoint().connectedOutput = co;
        Address recipient = Address.fromHash160(params, recipientKey.getPubKeyHash());
        tx.addOutput(new Coin(BigInteger.valueOf(AMOUNT), NetworkParameters.BIGT_AI_TOKENID), recipient);
        tx.setDataClassName(VaultReleaseInfo.DATA_CLASS);
        tx.setData(new VaultReleaseInfo(CHAIN_ID, anchorBlock.getHash().toString(),
                pegInBlock.getHash().toString() + ":0", recipient.toBase58(), AMOUNT,
                Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID)).toBytes());
        Sha256Hash sighash = tx.hashForSignature(0, vaultUtxo.getScript().getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(vaultKey.sign(sighash), vaultKey));

        Block release = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), genesis.getTimeSeconds() + 2, 0);
        release.setTime(genesis.getTimeSeconds() + 2);
        release.addTransaction(tx);
        release.invalidateTransactionHashes();
        return release;
    }

    private UTXO vaultUtxo(Block pegIn, PQKey key, NetworkParameters params, long amount) {
        Address vault = Address.fromHash160(params, key.getPubKeyHash());
        UTXO utxo = new UTXO();
        utxo.setHash(Sha256Hash.of("vault-release-peg-in-tx".getBytes()));
        utxo.setIndex(0);
        utxo.setBlockHash(pegIn.getHash());
        utxo.setValue(new Coin(BigInteger.valueOf(amount), NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setScript(ScriptBuilder.createOutputScript(vault));
        utxo.setAddress(vault.toBase58());
        utxo.setCoinbase(false);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        return utxo;
    }

    private Block anchorBlock(Block parent, PQKey signer, String eventId, long height,
            String vaultRef, PQKey recipient, long amount, String tokenIdHex) throws Exception {
        Sha256Hash head = Sha256Hash.of(("anchor-head-" + eventId).getBytes());
        List<Sha256Hash> leaves = new ArrayList<>();
        leaves.add(head);
        leaves.add(Sha256Hash.wrap("0000000000000000000000000000000000000000000000000000000000000000"));
        java.util.Collections.sort(leaves);
        Sha256Hash root = MerkleProof.computeRoot(leaves);
        MerkleProof proof = MerkleProof.buildProofFor(leaves, head);
        String recipientAddress = Address.fromHash160(params, recipient.getPubKeyHash()).toBase58();
        LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(vaultRef, recipientAddress, amount,
                tokenIdHex);
        LayerAnchor anchor = new LayerAnchor(CHAIN_ID, eventId, head, height, root, null, proof, burn);
        anchor.setSignature(signer.sign(anchor.canonicalDigest()).serialize());
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), parent.getTimeSeconds() + 1, 0);
        block.setTime(parent.getTimeSeconds() + 1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private void put(PostgreSQLFullBlockStore store, Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), false);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
    }

    private static BlockStoreInterface flakyOnGet(PostgreSQLFullBlockStore delegate, Sha256Hash throwingHash) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                VaultReleaseAnchorConfirmDeterminismDbTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("get".equals(method.getName()) && args != null && args.length == 1
                            && throwingHash.equals(args[0])) {
                        throw new BlockStoreException("injected store read failure");
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static BlockStoreInterface nullOnGet(PostgreSQLFullBlockStore delegate, Sha256Hash missingHash) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                VaultReleaseAnchorConfirmDeterminismDbTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("get".equals(method.getName()) && args != null && args.length == 1
                            && missingHash.equals(args[0])) {
                        return null;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }
}
