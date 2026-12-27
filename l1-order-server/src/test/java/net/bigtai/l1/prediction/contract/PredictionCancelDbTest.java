package net.bigtai.l1.prediction.contract;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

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
import net.bigtai.l1.prediction.handler.PredictionContractEventHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.handler.ContractExecutionExtensionRegistry;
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
    private static final String YES = "aa0c";
    private static final String NO = "bb0d";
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
        ContractExecutionExtensionRegistry.register(new L1ContractExecutionConfirmation());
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
        ContractExecutionExtensionRegistry.clear();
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
        // The split declares COLLATERAL, so the BIG funding must also cover
        // the attached native fee under the hardened settlement rule.
        fundingTx.addOutput(new Coin(COLLATERAL.add(
                java.math.BigInteger.valueOf(PARAMS.getDefaultFee())), Utils.HEX.decode(BIG)),
                ownerScript);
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
        // The real connect pass indexes the event row as UNCONFIRMED; only the
        // block evaluation becomes confirmed later.
        net.bigtai.l1.contract.handler.ContractConnectHelper.connectContractEvent(event, store);

        // The wallet's cancellation format: inputless, dataSignature over the hash.
        Transaction cancelTx = new Transaction(PARAMS);
        cancelTx.setDataClassName("ContractEventCancelInfo");
        var authorization = owner.sign(ContractEventCancelInfo.authorizationHash(event.getHash()));
        cancelTx.setData(new ContractEventCancelInfo(event.getHash(), owner.getPubKey(), authorization.serialize())
                .toByteArray());
        cancelTx.setDataSignature(authorization.serialize());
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

        // Drive the full beacon confirmation path (the registered contract
        // extension runs from confirmBlockTransactionWithType), not the
        // extension in isolation: the beacon's own evaluation must be
        // confirmed for the virtual refund to read as confirmed.
        service.confirmBlocksSorted(store, 10, Set.of(wrap), new HashSet<>());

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
        assertTrue(refund.isConfirmed(), "the owning beacon is confirmed");
        UTXO fundingBefore = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 0);
        assertNotNull(fundingBefore);
        assertTrue(fundingBefore.isSpent(), "confirmation spends the event's funding outpoint");
        Sha256Hash payoutHash = payoutHash(result);

        // The event row stays unconfirmed (prediction confirmation writes the
        // BLOCK evaluation), yet payout recovery must resolve it from the
        // canonical event index without walking checkpoints.
        List<net.bigtai.core.ContractEventRecord> indexed =
                ContractBlockStore.of(store).getContractEventsByToken(CONTRACTID);
        assertEquals(1, indexed.size(), "the event index has the connected prediction event");
        assertFalse(indexed.get(0).isConfirmed(),
                "prediction confirmation updates the event block evaluation, not the event-row flag");
        assertTrue(store.getBlockEvaluationsByhashs(event.getHash()).isConfirmed());
        assertArrayEquals(ownerScript.getProgram(),
                new PredictionContractExecutor().recoverPayoutScript(store, result, ownerAddress, PARAMS),
                "a canonical event block is found even when its event-row flag is still false");

        // Rollback: the result and the event/cancel confirmations it performed
        // are undone so the replay can process the same references again.
        service.unconfirmBlocksSorted(store, Set.of(wrap), new HashSet<>());
        assertFalse(ContractBlockStore.of(store).getContractresult(resultKey).isConfirmed());
        assertFalse(store.getBlockEvaluationsByhashs(event.getHash()).isConfirmed());
        assertFalse(store.getBlockEvaluationsByhashs(cancel.getHash()).isConfirmed());
        // Rollback removes the event's canonical confirmation; the index must
        // not keep serving it as a payout destination.
        assertNull(new PredictionContractExecutor().recoverPayoutScript(store,
                new Contractresult(Sha256Hash.ZERO_HASH, false, false, Sha256Hash.ZERO_HASH, null, null,
                        CONTRACTID, -1, 0, 0),
                ownerAddress, PARAMS),
                "a rolled-back event is not canonical payout evidence");
        assertFalse(refundUtxo(beacon.getHash(), result).isConfirmed(),
                "the virtual refund is unconfirmed with its beacon");
        UTXO fundingAfterRollback = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 0);
        assertNotNull(fundingAfterRollback);
        assertFalse(fundingAfterRollback.isSpent(), "rollback restores the original funding outpoint");

        // Replay: identical refund, same payout hash, spendable again.
        service.confirmBlocksSorted(store, 10, Set.of(wrap), new HashSet<>());
        Contractresult replayed = ContractBlockStore.of(store).getContractresult(resultKey);
        assertTrue(replayed.isConfirmed());
        assertEquals(payoutHash, payoutHash(replayed));
        UTXO replayRefund = refundUtxo(beacon.getHash(), replayed);
        assertNotNull(replayRefund);
        assertEquals(COLLATERAL, replayRefund.getValue().getValue());
        assertArrayEquals(ownerScript.getProgram(), replayRefund.getScript().getProgram());
        assertFalse(replayRefund.isSpent());
        assertFalse(replayRefund.isSpendPending());
        assertTrue(replayRefund.isConfirmed());
        UTXO fundingAfterReplay = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 0);
        assertNotNull(fundingAfterReplay);
        assertTrue(fundingAfterReplay.isSpent(), "replay spends the funding outpoint again");
    }

    @Test
    void cancellationSettledBeforeItsTargetStillSuppressesTheLaterEvent() throws Exception {
        insertPredictionTokens();
        TestService service = new TestService();
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        String ownerAddress = owner.toAddressString(PARAMS);

        // A create would initialize the market if it executed; cancellation must
        // instead return both escrowed outcome-token legs.
        Block funding = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction fundingTx = new Transaction(PARAMS);
        fundingTx.addInput(Sha256Hash.of("deferred-funding".getBytes(StandardCharsets.UTF_8)),
                Sha256Hash.of("deferred-funding-tx".getBytes(StandardCharsets.UTF_8)), 0, new Script(new byte[] {}));
        fundingTx.addOutput(new Coin(SUPPLY, Utils.HEX.decode(YES)), ownerScript);
        fundingTx.addOutput(new Coin(SUPPLY, Utils.HEX.decode(NO)), ownerScript);
        funding.addTransaction(fundingTx);
        store.put(funding);
        service.connectUTXOs(funding, store);

        ContractEventInfo info = new ContractEventInfo(CONTRACTID, SUPPLY, YES, ownerAddress, null, null,
                "{\"action\":\"create\"}");
        Transaction eventTx = new Transaction(PARAMS);
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 0, new Script(new byte[] {}));
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 1, new Script(new byte[] {}));
        eventTx.setDataClassName("ContractEventInfo");
        eventTx.setData(info.toByteArray());
        Sha256Hash sighash = eventTx.hashForSignature(0, ownerScript.getProgram(), Transaction.SigHash.ALL, false);
        eventTx.getInputs().get(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));
        Block event = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        event.addTransaction(eventTx);
        store.put(event);

        Transaction cancelTx = new Transaction(PARAMS);
        cancelTx.setDataClassName("ContractEventCancelInfo");
        var authorization = owner.sign(ContractEventCancelInfo.authorizationHash(event.getHash()));
        cancelTx.setData(new ContractEventCancelInfo(event.getHash(), owner.getPubKey(), authorization.serialize())
                .toByteArray());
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

        // Beacon N carries only the cancellation; the event is deferred.
        Block cancelBeacon = beacon(prevBeacon.getHash(), Set.of(cancel.getHash()), 10);
        BlockWrap cancelWrap = new BlockWrap(cancelBeacon,
                BlockEvaluation.build(cancelBeacon.getHash(), 0, 10, 0, 0, 2, true), PARAMS);
        service.recordSettlementReferences(cancelBeacon.getHash(), Set.of(cancel.getHash()), store);
        service.confirmBlocksSorted(store, 10, Set.of(cancelWrap), new HashSet<>());
        assertTrue(store.getBlockEvaluationsByhashs(cancel.getHash()).isConfirmed());
        Contractresult cancelResult = ContractBlockStore.of(store).getContractresult(resultKey(cancelBeacon.getHash()));
        assertTrue(cancelResult.isConfirmed(), "the cancel-only beacon writes its result");
        assertTrue(ContractBlockStore.of(store).getContractEventCancelBlockHashes(event.getHash())
                .contains(cancel.getHash()), "the cancellation is persisted for the deferred target");

        // Beacon N+1 carries the target. The persisted, confirmed cancellation
        // must still suppress it and refund both outcome-token legs.
        Block eventBeacon = beacon(cancelBeacon.getHash(), Set.of(event.getHash()), 11);
        BlockWrap eventWrap = new BlockWrap(eventBeacon,
                BlockEvaluation.build(eventBeacon.getHash(), 0, 11, 0, 0, 2, true), PARAMS);
        service.recordSettlementReferences(eventBeacon.getHash(), Set.of(event.getHash()), store);
        service.confirmBlocksSorted(store, 11, Set.of(eventWrap), new HashSet<>());

        Contractresult result = ContractBlockStore.of(store).getContractresult(resultKey(eventBeacon.getHash()));
        assertTrue(result.isConfirmed());
        List<UTXO> refunds = refundUtxos(eventBeacon.getHash(), result);
        assertEquals(2, refunds.size(), "the cancelled create returns both outcome legs");
        assertEquals(Set.of(YES, NO), Set.of(Utils.HEX.encode(refunds.get(0).getValue().getTokenid()),
                Utils.HEX.encode(refunds.get(1).getValue().getTokenid())));
        for (UTXO refund : refunds) {
            assertEquals(SUPPLY, refund.getValue().getValue());
            assertArrayEquals(ownerScript.getProgram(), refund.getScript().getProgram());
            assertTrue(refund.isConfirmed());
            assertFalse(refund.isSpent());
        }
    }

    @Test
    void cancellingAnUnauthenticatedCreateLeavesItsFundingUnspent() throws Exception {
        insertPredictionTokens();
        TestService service = new TestService();
        PQKey owner = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        String ownerAddress = owner.toAddressString(PARAMS);

        Block funding = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction fundingTx = new Transaction(PARAMS);
        fundingTx.addInput(Sha256Hash.of("unauth-funding".getBytes(StandardCharsets.UTF_8)),
                Sha256Hash.of("unauth-funding-tx".getBytes(StandardCharsets.UTF_8)), 0, new Script(new byte[] {}));
        fundingTx.addOutput(new Coin(SUPPLY, Utils.HEX.decode(YES)), ownerScript);
        fundingTx.addOutput(new Coin(SUPPLY, Utils.HEX.decode(NO)), ownerScript);
        funding.addTransaction(fundingTx);
        store.put(funding);
        service.connectUTXOs(funding, store);

        // The beneficiary is the owner, but the event transaction is signed by
        // someone else: the engine has no verified refund destination.
        ContractEventInfo info = new ContractEventInfo(CONTRACTID, SUPPLY, YES, ownerAddress, null, null,
                "{\"action\":\"create\"}");
        Transaction eventTx = new Transaction(PARAMS);
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 0, new Script(new byte[] {}));
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 1, new Script(new byte[] {}));
        eventTx.setDataClassName("ContractEventInfo");
        eventTx.setData(info.toByteArray());
        Sha256Hash sighash = eventTx.hashForSignature(0, ownerScript.getProgram(), Transaction.SigHash.ALL, false);
        eventTx.getInputs().get(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(attacker.sign(sighash), attacker));
        Block event = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        event.addTransaction(eventTx);
        store.put(event);

        Transaction cancelTx = new Transaction(PARAMS);
        cancelTx.setDataClassName("ContractEventCancelInfo");
        var authorization = owner.sign(ContractEventCancelInfo.authorizationHash(event.getHash()));
        cancelTx.setData(new ContractEventCancelInfo(event.getHash(), owner.getPubKey(), authorization.serialize())
                .toByteArray());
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

        Block beacon = beacon(prevBeacon.getHash(), Set.of(event.getHash(), cancel.getHash()), 10);
        BlockWrap wrap = new BlockWrap(beacon,
                BlockEvaluation.build(beacon.getHash(), 0, 10, 0, 0, 2, true), PARAMS);
        service.recordSettlementReferences(beacon.getHash(), Set.of(event.getHash(), cancel.getHash()), store);
        service.confirmBlocksSorted(store, 10, Set.of(wrap), new HashSet<>());

        Contractresult result = ContractBlockStore.of(store).getContractresult(resultKey(beacon.getHash()));
        assertTrue(result.isConfirmed());
        assertTrue(refundUtxos(beacon.getHash(), result).isEmpty(),
                "an unauthenticated create must not receive a refund it cannot own");
        assertFalse(store.getBlockEvaluationsByhashs(event.getHash()).isConfirmed(),
                "the refused event is left out of the confirmed settlement");
        UTXO yes = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 0);
        UTXO no = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 1);
        assertNotNull(yes);
        assertNotNull(no);
        assertFalse(yes.isSpent(), "the refused create's funding stays with the sender");
        assertFalse(no.isSpent(), "the refused create's funding stays with the sender");
    }

    @Test
    void malformedActionJsonIsVetoedBeforeItsFundingIsSpent() throws Exception {
        insertPredictionTokens();
        TestService service = new TestService();
        service.handlerRegistry().register(BlockType.BLOCKTYPE_CONTRACT_EVENT, new PredictionContractEventHandler());
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        String ownerAddress = owner.toAddressString(PARAMS);

        Block funding = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction fundingTx = new Transaction(PARAMS);
        fundingTx.addInput(Sha256Hash.of("malformed-funding".getBytes(StandardCharsets.UTF_8)),
                Sha256Hash.of("malformed-funding-tx".getBytes(StandardCharsets.UTF_8)), 0, new Script(new byte[] {}));
        fundingTx.addOutput(new Coin(SUPPLY, Utils.HEX.decode(YES)), ownerScript);
        fundingTx.addOutput(new Coin(SUPPLY, Utils.HEX.decode(NO)), ownerScript);
        funding.addTransaction(fundingTx);
        store.put(funding);
        service.connectUTXOs(funding, store);

        ContractEventInfo info = new ContractEventInfo(CONTRACTID, SUPPLY, YES, ownerAddress, null, null,
                "{not valid json");
        Transaction eventTx = new Transaction(PARAMS);
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 0, new Script(new byte[] {}));
        eventTx.addInput(funding.getHash(), fundingTx.getHash(), 1, new Script(new byte[] {}));
        eventTx.setDataClassName("ContractEventInfo");
        eventTx.setData(info.toByteArray());
        Sha256Hash sighash = eventTx.hashForSignature(0, ownerScript.getProgram(), Transaction.SigHash.ALL, false);
        eventTx.getInputs().get(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));
        Block event = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        event.addTransaction(eventTx);
        store.put(event);
        BlockWrap eventWrap = new BlockWrap(event,
                BlockEvaluation.build(event.getHash(), 0, 0, 0, 0, 0, false), PARAMS);

        Block prevBeacon = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(PARAMS);
        prevTx.setData("previous-reward".getBytes(StandardCharsets.UTF_8));
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);

        Block beacon = beacon(prevBeacon.getHash(), Set.of(event.getHash()), 10);
        BlockWrap wrap = new BlockWrap(beacon,
                BlockEvaluation.build(beacon.getHash(), 0, 10, 0, 0, 2, true), PARAMS);
        service.recordSettlementReferences(beacon.getHash(), Set.of(event.getHash()), store);
        service.confirmBlocksSorted(store, 10, Set.of(eventWrap, wrap), new HashSet<>());

        assertTrue(store.getBlockEvaluationsByhashs(event.getHash()).getSolid() < 0,
                "malformed action data is vetoed before any spend");
        UTXO yes = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 0);
        UTXO no = store.getTransactionOutput(funding.getHash(), fundingTx.getHash(), 1);
        assertNotNull(yes);
        assertNotNull(no);
        assertFalse(yes.isSpent(), "the malformed event's funding stays with the sender");
        assertFalse(no.isSpent(), "the malformed event's funding stays with the sender");
    }

    private Block beacon(Sha256Hash prev, Set<Sha256Hash> refs, long chainlength) throws Exception {
        RewardInfo reward = new RewardInfo(prev, refs, chainlength);
        Block beacon = Block.setBlock7(PARAMS, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(PARAMS);
        tx.setData(reward.toByteArray());
        beacon.addTransaction(tx);
        store.put(beacon);
        return beacon;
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
        put(values, "committee", base58Address() + "," + base58Address() + "," + base58Address());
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

    private static String base58Address() {
        return new net.bigtai.core.ECKey().toAddress(PARAMS).toBase58();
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
        List<UTXO> utxos = refundUtxos(beacon, result);
        return utxos.isEmpty() ? null : utxos.get(0);
    }

    private List<UTXO> refundUtxos(Sha256Hash beacon, Contractresult result) throws Exception {
        Sha256Hash payoutHash = payoutHash(result);
        List<UTXO> utxos = new java.util.ArrayList<>();
        for (long index = 0; index < 16; index++) {
            UTXO utxo = store.getTransactionOutput(beacon, payoutHash, index);
            if (utxo != null) {
                utxos.add(utxo);
            }
        }
        return utxos;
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
