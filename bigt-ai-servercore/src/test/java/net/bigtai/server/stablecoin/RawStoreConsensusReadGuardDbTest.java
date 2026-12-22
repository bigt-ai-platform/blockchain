package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.ConsensusConfirmTestSupport;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * M-1 (2026-12-23 re-review): the stablecoin policy confirmation reads and
 * SecurityActionSupport confirmation helpers are branch facts only when served
 * through the ReferenceVerdicts effects overlay. Two nodes holding the same
 * blocks but at different LOCAL confirmation positions must produce identical
 * pre-confirm verdicts, and a raw store passed to the shared verdict must be
 * wrapped in the branch-derived overlay rather than leaking the local
 * {@code confirmed} column.
 */
public class RawStoreConsensusReadGuardDbTest {

    private static final String DB_X = "bigtangle_raw_guard_x";
    private static final String DB_Y = "bigtangle_raw_guard_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private ServiceBaseCheck checkX;
    private ServiceBaseCheck checkY;
    private Block genesis;
    private Block policyBlock;
    private Block parentBeacon;
    private Block transfer;
    private String tokenid;
    private PQKey owner;
    private PQKey recipient;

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
        storeX = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        checkX = newChecker();
        checkY = newChecker();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void differentLocalConfirmationPositionsProduceIdenticalPreConfirmVerdicts() throws Exception {
        buildFixture();

        ReferenceVerdicts.Result x = ReferenceVerdicts.evaluate(10L,
                List.of(transfer.getHash()), storeX, checkX, parentBeacon.getHash(),
                parentBeacon.getHash());
        ReferenceVerdicts.Result y = ReferenceVerdicts.evaluate(10L,
                List.of(transfer.getHash()), storeY, checkY, parentBeacon.getHash(),
                parentBeacon.getHash());
        assertEquals(y.accepted(), x.accepted(),
                "nodes with different local confirmation positions must accept the same references");
        assertEquals(y.vetoed(), x.vetoed(),
                "nodes with different local confirmation positions must veto the same references");
        assertTrue(x.isAccepted(transfer.getHash()),
                "a policy confirmed only on the local node, not on the beacon ancestry, "
                        + "must not veto the transfer");

        boolean sharedRawX = ReferenceVerdicts.preConfirmAllows(transfer, 10L,
                parentBeacon.getHash(), Set.of(), storeX, checkX);
        boolean sharedRawY = ReferenceVerdicts.preConfirmAllows(transfer, 10L,
                parentBeacon.getHash(), Set.of(), storeY, checkY);
        assertEquals(sharedRawY, sharedRawX,
                "a raw-store consensus call must not bypass the branch-derived overlay");
        assertTrue(sharedRawX,
                "the shared verdict anchored on the parent beacon must ignore the local flag");

        // The unanchored raw-store consensus entry point must fail closed:
        // omitting the branch anchor can no longer leak local confirmation.
        assertThrows(IllegalStateException.class,
                () -> ReferenceVerdicts.evaluate(10L, List.of(transfer.getHash()), storeX, checkX),
                "an unanchored raw-store verdict must be rejected");
        assertThrows(IllegalStateException.class,
                () -> ReferenceVerdicts.evaluate(10L, List.of(transfer.getHash()), storeY, checkY),
                "an unanchored raw-store verdict must be rejected on both nodes");

        // Real confirmation path: a no-input transfer probe (the policy rules
        // only need its output) must be accepted identically on both nodes,
        // even though node X has the policy locally confirmed.
        Block probe = Block.setBlock7(params, parentBeacon.getHash(), parentBeacon.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1_700_000_300L, 2);
        String probeOwner = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey())).toBase58();
        Transaction probeTx = new Transaction(params);
        probeTx.addOutput(new Coin(BigInteger.valueOf(10), Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, probeOwner));
        probe.addTransaction(probeTx);
        probe.invalidateTransactionHashes();
        Block probeBeacon = Block.createBlock(params, parentBeacon, parentBeacon);
        probeBeacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        probeBeacon.setHeight(10L);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(new RewardInfo(parentBeacon.getHash(),
                new HashSet<>(List.of(probe.getHash())), 10L).toByteArray());
        probeBeacon.addTransaction(rewardTx);
        probeBeacon.invalidateTransactionHashes();
        String summaryKey = "sum|" + Utils.HEX.encode(probeBeacon.getHash().getBytes());
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(probe);
            store.put(probeBeacon);
            ServiceVerifyReward verifier = ConsensusConfirmTestSupport.confirmVerifier(params, store);
            verifier.handlerRegistry().register(BlockType.BLOCKTYPE_STABLECOIN_POLICY,
                    new StablecoinPolicyHandler());
            verifier.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER,
                    new StablecoinTransferHandler());
            verifier.verifyRewardChainConfirmReferenced(probeBeacon, store);
            assertTrue(store.getBlockEvaluationsByhashs(probe.getHash()).isConfirmed(),
                    "a locally confirmed policy outside the branch must not veto the probe");
            assertNotNull(store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey));
        }
        assertEquals(new String(storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                        java.nio.charset.StandardCharsets.UTF_8),
                new String(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                        java.nio.charset.StandardCharsets.UTF_8),
                "both nodes must record the same branch outcome for the probe");
    }

    private ServiceBaseCheck newChecker() {
        ServiceBaseCheck check = new ServiceBaseCheck(new ServerConfiguration(), params, null, Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_STABLECOIN_POLICY,
                new StablecoinPolicyHandler());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER,
                new StablecoinTransferHandler());
        return check;
    }

    private void buildFixture() throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
        }

        tokenid = Utils.HEX.encode(Sha256Hash.of("raw-guard-token".getBytes(StandardCharsets.UTF_8)).getBytes());
        owner = PQKey.createNew();
        recipient = PQKey.createNew();
        String ownerBase58 = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey())).toBase58();
        String recipientBase58 = Address.fromHash160(params, Utils.sha256hash160(recipient.getPubKey())).toBase58();

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(Sha256Hash.of("raw-guard-token-block".getBytes(StandardCharsets.UTF_8)));
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        List<byte[]> entries = List.of(StablecoinPolicy.addressHash(ownerBase58));
        policy.setEntries(entries);
        policy.setListRoot(StablecoinPolicy.computeListRoot(entries));
        policyBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 1_700_000_100L, 0);
        Transaction policyTx = new Transaction(params);
        policyTx.setDataClassName(StablecoinPolicy.DATA_CLASS_NAME);
        policyTx.setData(policy.toByteArray());
        policyBlock.addTransaction(policyTx);
        policyBlock.invalidateTransactionHashes();

        UserData row = new UserData();
        row.setBlockhash(policyBlock.getHash());
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setData(policy.toByteArray());
        row.setPubKey(tokenid);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(policyBlock);
            store.insertUserData(row);
        }
        // Node X has confirmed the policy locally at chainlength 5. Node Y has
        // not confirmed it (same row, different local confirmation position).
        storeX.updateBlockEvaluationChainlength(policyBlock.getHash(), 5L);
        storeX.updateBlockEvaluationConfirmed(policyBlock.getHash(), true);
        storeX.updateBlockEvaluationSolid(policyBlock.getHash(), 2L);
        storeY.updateBlockEvaluationChainlength(policyBlock.getHash(), -1L);
        storeY.updateBlockEvaluationConfirmed(policyBlock.getHash(), false);

        // The confirming beacon's parent ancestry does NOT contain the policy.
        parentBeacon = Block.createBlock(params, genesis, genesis);
        parentBeacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        parentBeacon.setHeight(9L);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(), 9L).toByteArray());
        parentBeacon.addTransaction(rewardTx);
        parentBeacon.invalidateTransactionHashes();
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(parentBeacon);
            store.updateBlockEvaluationChainlength(parentBeacon.getHash(), 9L);
            store.updateBlockEvaluationSolid(parentBeacon.getHash(), 2L);
            store.insertReward(parentBeacon.getHash(), genesis.getHash(), 9L);
            store.updateRewardConfirmed(parentBeacon.getHash(), true);
            BranchFactTestSupport.recordConfirmed(parentBeacon, List.of(), store);
        }

        Sha256Hash fundingTx = Sha256Hash.of("raw-guard-funding".getBytes(StandardCharsets.UTF_8));
        transfer = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1_700_000_200L, 1);
        Transaction tx = new Transaction(params);
        tx.addInput(genesis.getHash(), fundingTx, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(new Coin(BigInteger.valueOf(100), Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, recipientBase58));
        transfer.addTransaction(tx);
        transfer.invalidateTransactionHashes();

        UTXO utxo = new UTXO();
        utxo.setBlockHash(genesis.getHash());
        utxo.setHash(fundingTx);
        utxo.setIndex(0L);
        utxo.setAddress(ownerBase58);
        utxo.setValue(new Coin(BigInteger.valueOf(100), Utils.HEX.decode(tokenid)));
        utxo.setScript(net.bigtai.script.ScriptBuilder.createOutputScript(
                Address.fromBase58(params, ownerBase58)));
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(transfer);
            store.addUnspentTransactionOutput(List.of(utxo));
        }
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            throw new IllegalStateException("unreachable");
        }
    }
}
