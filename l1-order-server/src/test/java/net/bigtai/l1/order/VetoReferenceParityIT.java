package net.bigtai.l1.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.layer1.handler.OrderCancelHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.server.stablecoin.StablecoinTransferHandler;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;

/** 2026-12-23 review item 4/8: ordered reference verdict parity over PostgreSQL. */
public class VetoReferenceParityIT {

    private static final String DB = "bigtangle_veto_reference_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private NetworkParameters params;
    private OrderPostgreSQLFullBlockStore store;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
        }
        params = new OrderParams();
        store = new OrderPostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void localParkedVetoOfFundingSourceOutsideReferenceSetIsIgnored() throws Exception {
        Block source = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        source.addTransaction(new Transaction(params));
        source.invalidateTransactionHashes();
        store.put(source);
        store.updateBlockEvaluationChainlength(source.getHash(), 1L);
        store.updateBlockEvaluationSolid(source.getHash(), -1L);

        Block transfer = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(source.getHash(), source.getTransactions().get(0).getHash(), 0,
                new net.bigtai.script.Script(new byte[] {}));
        transfer.addTransaction(tx);
        transfer.invalidateTransactionHashes();
        store.put(transfer);

        ServiceVerifyReward verifier = new ServiceVerifyReward(null, params, null, null);
        verifier.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER, new StablecoinTransferHandler());
        // The spending block is the ONLY reference in this beacon: the prior
        // veto on its outside funding source must not be normalized away.
        ReferenceVerdicts.Result result = ReferenceVerdicts.evaluate(10L,
                List.of(transfer.getHash()), store, verifier, genesis.getHash(), genesis.getHash());
        assertTrue(result.isAccepted(transfer.getHash()),
                "a node-local solid<0 parking flag is not a branch veto; only a recorded rejecting effect is");
        assertFalse(result.isVetoed(transfer.getHash()));
    }

    @Test
    public void twoTransactionOrderCancelIsVetoedAtTheBeaconsChainlength() throws Exception {
        Block cancel = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        Transaction tx1 = new Transaction(params);
        tx1.setDataClassName("OrderCancelInfo");
        OrderCancelInfo info = new OrderCancelInfo(Sha256Hash.of("target-order".getBytes()));
        tx1.setData(info.toByteArray());
        cancel.addTransaction(tx1);
        cancel.addTransaction(new Transaction(params));
        cancel.invalidateTransactionHashes();
        store.put(cancel);

        ServiceVerifyReward verifier = new ServiceVerifyReward(null, params, null, null);
        verifier.handlerRegistry().register(BlockType.BLOCKTYPE_ORDER_CANCEL, new OrderCancelHandler());
        ReferenceVerdicts.Result result = ReferenceVerdicts.evaluate(10L,
                List.of(cancel.getHash()), store, verifier, genesis.getHash(), genesis.getHash());
        assertTrue(result.isVetoed(cancel.getHash()),
                "a two-transaction ORDER_CANCEL is vetoed by the same handler at the beacon chainlength");
        assertFalse(result.isAccepted(cancel.getHash()));
    }

    @Test
    public void delayedStablecoinPolicyBindsAtTheBeaconChainlengthNotAtReferenceChainlength() throws Exception {
        PQKey owner = PQKey.createNew();
        String tokenid = Utils.HEX.encode(Sha256Hash.of("stable-token".getBytes()).getBytes());
        byte[] tokenBytes = Utils.HEX.decode(tokenid);
        Address ownerAddress = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey()));
        String ownerBase58 = ownerAddress.toBase58();

        Sha256Hash policyBlockHash = Sha256Hash.of("policy-block".getBytes());
        Block policyBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 0, 0);
        Transaction policyTx = new Transaction(params);
        policyTx.setDataClassName(StablecoinPolicy.DATA_CLASS_NAME);
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(Sha256Hash.of("token-block".getBytes()));
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of(StablecoinPolicy.addressHash(ownerBase58)));
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        policyTx.setData(policy.toByteArray());
        policyBlock.addTransaction(policyTx);
        policyBlock.invalidateTransactionHashes();
        store.put(policyBlock);
        store.updateBlockEvaluationChainlength(policyBlock.getHash(), 5L);
        store.updateBlockEvaluationConfirmed(policyBlock.getHash(), true);
        UserData row = new UserData();
        row.setBlockhash(policyBlock.getHash());
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setData(policy.toByteArray());
        row.setPubKey(tokenid);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
        store.insertUserData(row);

        // The policy was confirmed by a beacon on the branch. Materialize its
        // branch summary so the anchored verdict derives confirmation from the
        // branch rather than from a node-local confirmed flag.
        Block policyBeacon = Block.createBlock(params, genesis, genesis);
        policyBeacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        policyBeacon.setHeight(5L);
        Transaction policyRewardTx = new Transaction(params);
        policyRewardTx.setData(new net.bigtai.core.RewardInfo(genesis.getHash(),
                new HashSet<>(List.of(policyBlock.getHash())), 5L).toByteArray());
        policyBeacon.addTransaction(policyRewardTx);
        policyBeacon.invalidateTransactionHashes();
        store.put(policyBeacon);
        BranchFactTestSupport.recordConfirmed(policyBeacon, List.of(policyBlock), store);

        Sha256Hash fundingBlock = Sha256Hash.of("funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("funding-tx".getBytes());
        UTXO utxo = new UTXO();
        utxo.setHash(fundingTx);
        utxo.setBlockHash(fundingBlock);
        utxo.setIndex(0L);
        utxo.setValue(new Coin(BigInteger.valueOf(100), tokenBytes));
        utxo.setAddress(ownerBase58);
        utxo.setScript(net.bigtai.script.ScriptBuilder.createOutputScript(ownerAddress));
        utxo.setSpent(false);
        utxo.setConfirmed(true);
        store.addUnspentTransactionOutput(List.of(utxo));

        Block transfer = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(fundingBlock, fundingTx, 0, new net.bigtai.script.Script(new byte[] {}));
        tx.addOutput(TransactionOutput.fromAddress(params, tx,
                new Coin(BigInteger.valueOf(100), tokenBytes), ownerAddress));
        transfer.addTransaction(tx);
        transfer.invalidateTransactionHashes();
        store.put(transfer);

        ServiceVerifyReward verifier = new ServiceVerifyReward(null, params, null, null);
        verifier.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER, new StablecoinTransferHandler());

        // Policy confirmed at chainlength 5 is delayed one block: at beacon
        // chainlength 5 (limit 4) it is not yet in force; at 6 (limit 5) it is.
        ReferenceVerdicts.Result beforeBinding = ReferenceVerdicts.evaluate(5L,
                List.of(transfer.getHash()), store, verifier,
                policyBeacon.getHash(), policyBeacon.getHash());
        ReferenceVerdicts.Result afterBinding = ReferenceVerdicts.evaluate(6L,
                List.of(transfer.getHash()), store, verifier,
                policyBeacon.getHash(), policyBeacon.getHash());
        assertTrue(beforeBinding.isAccepted(transfer.getHash()),
                "the policy is delayed at its own confirmation chainlength");
        assertTrue(afterBinding.isVetoed(transfer.getHash()),
                "the same reference is vetoed once the delayed policy is in force at the beacon chainlength");
    }
}
