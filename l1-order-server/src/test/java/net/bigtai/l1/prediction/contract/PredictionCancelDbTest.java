package net.bigtai.l1.prediction.contract;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.KeyValue;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.l1.contract.confirmation.L1ContractExecutionConfirmation;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;

/**
 * Database-backed acceptance sequence for a correctly authorized cancellation
 * of a funded prediction event: the event is still confirmed/spent, so its
 * collateral must come back as a spendable virtual refund. The same beacon is
 * then unconfirmed and replayed and must produce the identical payout.
 */
class PredictionCancelDbTest {

    private static final String SCRATCH_DB = "bigtangle_prediction_cancel_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private static final String CONTRACTID = "prediction-cancel-contract";
    private static final String YES = "prediction-cancel-yes";
    private static final String NO = "prediction-cancel-no";
    private static final BigInteger SUPPLY = new BigInteger("1000");
    private static final BigInteger COLLATERAL = new BigInteger("100");

    private static NetworkParameters params() {
        OrderMatchL1Params p = new OrderMatchL1Params();
        // This fixture exercises the activated prediction rules.
        p.setHardeningChainlength(0L);
        return p;
    }

    private static final NetworkParameters PARAMS = params();
    private static final CacheBlockService CACHE = mock(CacheBlockService.class);

    private static class TestService extends ServiceBaseConnect {
        TestService() {
            super(null, PARAMS, CACHE, null);
        }

        @Override
        public Block getBlock(Sha256Hash hash, BlockStoreInterface blockStore) {
            try {
                return blockStore.get(hash);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface blockStore) {
            try {
                return blockStore.getBlockWrap(hash);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public ServiceBaseConnect newServiceBaseConnect() {
            return new TestService();
        }
    }

    private Connection conn;
    private OrderPostgreSQLFullBlockStore store;

    @BeforeEach
    void setUp() throws Exception {
        Connection maintenance = openOrSkip();
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        }
        maintenance.close();
        conn = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);
        store = new OrderPostgreSQLFullBlockStore(PARAMS, conn);
        store.create();
        net.bigtai.l1.contract.executor.ContractExecutorRegistry.register(
                PredictionContractExecutor.CLASSNAME, new PredictionContractExecutor());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
            store = null;
        }
        if (conn != null) {
            conn.close();
            conn = null;
        }
    }

    @Test
    void ownerCancelledSplitRefundsCollateralAcrossRollbackAndReplay() throws Exception {
        insertPredictionTokens();
        TestService service = new TestService();
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        String ownerAddress = owner.toAddressString(PARAMS);

        // Funding output the split event spends.
        Block funding = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction fundingTx = new Transaction(PARAMS);
        fundingTx.addInput(Sha256Hash.of("funding-anchor".getBytes(StandardCharsets.UTF_8)),
                Sha256Hash.of("funding-anchor-tx".getBytes(StandardCharsets.UTF_8)), 0, new Script(new byte[] {}));
        fundingTx.addOutput(new Coin(COLLATERAL, Utils.HEX.decode(BIG)), ownerScript);
        funding.addTransaction(fundingTx);
        store.put(funding);
        service.connectUTXOs(funding, store);

        // Funded split event, authorized by the owner.
        ContractEventInfo info = new ContractEventInfo(CONTRACTID, COLLATERAL, BIG, ownerAddress, null, null,
                "{\"action\":\"split\"}");
        Transaction eventTx = new Transaction(PARAMS);
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 0, new Script(new byte[] {}));
        eventTx.setDataClassName("ContractEventInfo");
        eventTx.setData(info.toByteArray());
        Sha256Hash sighash = eventTx.hashForSignature(0, ownerScript.getProgram(), Transaction.SigHash.ALL, false);
        eventTx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));
        Block event = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        event.addTransaction(eventTx);
        store.put(event);

        // The wallet's cancellation format: inputless, dataSignature over the hash.
        Transaction cancelTx = new Transaction(PARAMS);
        cancelTx.setDataClassName("ContractEventCancelInfo");
        cancelTx.setData(new ContractEventCancelInfo(event.getHash()).toByteArray());
        cancelTx.setDataSignature(owner.sign(cancelTx.getHash()).serialize());
        Block cancel = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL.name(), 0, 0);
        cancel.addTransaction(cancelTx);
        store.put(cancel);

        Block prevBeacon = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(PARAMS);
        prevTx.setData("previous-reward".getBytes(StandardCharsets.UTF_8));
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);

        RewardInfo reward = new RewardInfo(prevBeacon.getHash(), Set.of(event.getHash(), cancel.getHash()), 10);
        Block beacon = Block.setBlock7(PARAMS, prevBeacon.getHash(), prevBeacon.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction beaconTx = new Transaction(PARAMS);
        beaconTx.setData(reward.toByteArray());
        beacon.addTransaction(beaconTx);
        store.put(beacon);
        BlockWrap wrap = new BlockWrap(beacon,
                BlockEvaluation.build(beacon.getHash(), 0, 10, 0, 0, 2, true), PARAMS);
        service.recordSettlementReferences(beacon.getHash(), Set.of(event.getHash(), cancel.getHash()), store);
        assertNotNull(store.getBlockEvaluationsByhashs(event.getHash()), "event evaluation");
        assertFalse(store.getBlockEvaluationsByhashs(event.getHash()).isConfirmed());
        assertEquals(Set.of(event.getHash(), cancel.getHash()), service.settlementReferences(beacon.getHash(), store));

        L1ContractExecutionConfirmation confirmation = new L1ContractExecutionConfirmation();
        confirmation.confirmContractExecution(service, wrap, true, store);

        Sha256Hash resultKey = resultKey(beacon.getHash());
        Contractresult result = ContractBlockStore.of(store).getContractresult(resultKey);
        assertNotNull(result, "the beacon writes a prediction result");
        assertTrue(result.isConfirmed());
        UTXO refund = refundUtxo(beacon.getHash(), result);
        assertNotNull(refund, "the cancelled split's collateral is refunded");
        assertEquals(COLLATERAL, refund.getValue().getValue());
        assertEquals(BIG, Utils.HEX.encode(refund.getValue().getTokenid()));
        assertArrayEquals(ownerScript.getProgram(), refund.getScript().getProgram());
        assertFalse(refund.isSpent(), "the refund is spendable");
        assertFalse(refund.isSpendPending());
        Sha256Hash payoutHash = payoutHash(result);

        // Rollback: the result and the event/cancel confirmations it performed
        // are undone so the replay can process the same references again.
        confirmation.confirmContractExecution(service, wrap, false, store);
        assertFalse(ContractBlockStore.of(store).getContractresult(resultKey).isConfirmed());
        assertFalse(store.getBlockEvaluationsByhashs(event.getHash()).isConfirmed());
        assertFalse(store.getBlockEvaluationsByhashs(cancel.getHash()).isConfirmed());

        // Replay: identical refund, same payout hash, spendable again.
        confirmation.confirmContractExecution(service, wrap, true, store);
        Contractresult replayed = ContractBlockStore.of(store).getContractresult(resultKey);
        assertTrue(replayed.isConfirmed());
        assertEquals(payoutHash, payoutHash(replayed));
        UTXO replayRefund = refundUtxo(beacon.getHash(), replayed);
        assertNotNull(replayRefund);
        assertEquals(COLLATERAL, replayRefund.getValue().getValue());
        assertArrayEquals(ownerScript.getProgram(), replayRefund.getScript().getProgram());
        assertFalse(replayRefund.isSpent());
        assertFalse(replayRefund.isSpendPending());
    }

    private void insertPredictionTokens() throws Exception {
        Token contract = new Token(CONTRACTID, "Prediction");
        contract.setAmount(BigInteger.ONE);
        contract.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
        TokenKeyValues values = new TokenKeyValues();
        put(values, "classname", PredictionContractExecutor.CLASSNAME);
        put(values, "S", SUPPLY.toString());
        put(values, "collateralTokenid", BIG);
        put(values, "yesTokenid", YES);
        put(values, "noTokenid", NO);
        put(values, "resolutionTimeSec", "1000");
        put(values, "disputeWindowSec", "100");
        put(values, "autoInvalidSec", "500");
        put(values, "committee", "r1,r2,r3");
        contract.setTokenKeyValues(values);
        store.insertToken(Sha256Hash.of("cancel-contract-token".getBytes(StandardCharsets.UTF_8)), contract);

        for (String outcome : List.of(YES, NO)) {
            Token token = new Token(outcome, outcome);
            token.setAmount(SUPPLY);
            token.setTokenstop(true);
            token.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
            store.insertToken(Sha256Hash.of((outcome + "-token").getBytes(StandardCharsets.UTF_8)), token);
        }
    }

    private static void put(TokenKeyValues values, String key, String value) {
        KeyValue kv = new KeyValue();
        kv.setKey(key);
        kv.setValue(value);
        values.addKeyvalue(kv);
    }

    private static Sha256Hash resultKey(Sha256Hash beacon) {
        return Sha256Hash.of((beacon.toString() + ":" + CONTRACTID).getBytes(StandardCharsets.UTF_8));
    }

    private static Sha256Hash payoutHash(Contractresult result) {
        return new ContractExecutionResult().parseChecked(result.getContractExecutionResult()).getOutputTxHash();
    }

    private UTXO refundUtxo(Sha256Hash beacon, Contractresult result) throws Exception {
        Sha256Hash payoutHash = payoutHash(result);
        for (long index = 0; index < 8; index++) {
            UTXO utxo = store.getTransactionOutput(beacon, payoutHash, index);
            if (utxo != null) {
                return utxo;
            }
        }
        return null;
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://" + HOST + ":" + PORT + "/" + SCRATCH_DB;
    }

    private static Connection openOrSkip() {
        try {
            return DriverManager.getConnection("jdbc:postgresql://" + HOST + ":" + PORT + "/postgres", USER,
                    PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("no PostgreSQL at " + HOST + ":" + PORT + ": " + e.getMessage());
            throw new IllegalStateException(e);
        }
    }
}
