package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.utils.Json;

/**
 * STK-N2 (2026-12-11 review): a slash whose container is packed under an early
 * parent (here: genesis) mints its refund and whistleblower reward only at
 * CONFIRMATION, computed at the confirming beacon's position.
 *
 * <p>Two independent PostgreSQL stores hold the same chain. The save half runs
 * on both, then the confirm half runs with the same confirming beacon. The
 * refund and reporter values must match the progress record and each other —
 * a node that re-derived the penalty from local state or minted at save time
 * would part ways.
 *
 * <p>Runs against scratch PostgreSQL databases; skipped when none is reachable.
 */
public class SlashConfirmingPositionTwoStoreDbTest {

    private static final String DB_X = "bigtangle_slash_confirm_x";
    private static final String DB_Y = "bigtangle_slash_confirm_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long CONFIRMING_CHAINLENGTH = 641L;
    private static final long BOND = net.bigtai.core.StakeWeights.MIN_STAKE.longValue();

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;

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
        params = TestParams.get();
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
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
    public void bothStoresMintTheSameRefundAndReporterRewardAtTheConfirmingPosition() throws Exception {
        PQKey validator = PQKey.createNew();
        PQKey reporter = PQKey.createNew();
        String[] payload = new String[2];
        Block[] slashing = new Block[2];
        Block[] confirming = new Block[2];

        List<PostgreSQLFullBlockStore> stores = List.of(storeX, storeY);
        for (int i = 0; i < stores.size(); i++) {
            PostgreSQLFullBlockStore store = stores.get(i);
            Block genesis = UtilGeneseBlock.createGenesis(params);
            Block head = beacon(store, genesis, 640);
            Block stakeBlock = stakeBlock(store, head, validator, BOND, 10);
            seedOffender(store, validator, stakeBlock);
            for (int n = 0; n < 48; n++) {
                StakeRecord other = new StakeRecord(
                        Sha256Hash.of(("stk-n2-other-" + n).getBytes()).getBytes(),
                        StakeService.MIN_STAKE, Sha256Hash.of(("stk-n2-creds-" + n).getBytes()).getBytes());
                other.setActivatedEpoch(0);
                store.saveStakeDeposit(other);
            }
            // The container's parent is genesis: its own position is 0, so a
            // save-time mint would use the wrong (earliest possible) position.
            slashing[i] = slashingBlock(store, genesis, validator, reporter);
            // STK-N15: the confirming beacon is at CONFIRMING_CHAINLENGTH; the
            // slash takes effect at its PARENT position (one less).
            confirming[i] = beaconReferencing(store, head, CONFIRMING_CHAINLENGTH, slashing[i]);
            long effectivePosition = CONFIRMING_CHAINLENGTH - 1;
            // Save half: confiscate + mark, mint deferred, scoped to the branch.
            stakeService.applySlashingBlockDeferred(slashing[i], store, effectivePosition,
                    confirming[i].getHash());
            stakeService.applySlashingConfirmed(slashing[i],
                    effectivePosition / params.getSlotsPerEpoch(), store,
                    confirming[i].getHash(), effectivePosition);
            payload[i] = progress(store, confirming[i], slashing[i]);
        }

        assertEquals(payload[0], payload[1],
                "two stores must persist the same seized/penalty/minted slash progress");
        assertTrue(payload[0].endsWith("|true"), "the confirming half must record the mint");

        String[] parts = payload[0].split("\\|", -1);
        BigInteger seized = new BigInteger(parts[0]);
        BigInteger penalty = new BigInteger(parts[1]);
        BigInteger expectedRefund = seized.subtract(penalty);
        BigInteger expectedReporter = penalty.divide(BigInteger.valueOf(32));
        assertTrue(expectedRefund.signum() > 0, "precondition: a partial slash leaves a refund");

        for (int i = 0; i < stores.size(); i++) {
            PostgreSQLFullBlockStore store = stores.get(i);
            Sha256Hash mintHash = stakeService.slashingMintTxHash(slashing[i], store);
            UTXO refund = store.getTransactionOutput(slashing[i].getHash(), mintHash,
                    StakeService.SLASHING_REFUND_OUTPUT_INDEX);
            UTXO reward = store.getTransactionOutput(slashing[i].getHash(), mintHash,
                    2L /* reporter output index */);
            assertNotNull(refund, "the deferred refund must be minted at confirmation");
            assertNotNull(reward, "the deferred reporter reward must be minted at confirmation");
            assertEquals(0, refund.getValue().getValue().compareTo(expectedRefund),
                    "the refund is the seized value minus the confirming-position penalty");
            assertEquals(0, reward.getValue().getValue().compareTo(expectedReporter),
                    "the reporter reward is a share of the confirming-position penalty");
            UTXO sink = store.getTransactionOutput(slashing[i].getHash(), mintHash,
                    StakeService.SLASHING_SINK_OUTPUT_INDEX);
            assertNotNull(sink, "the penalty remainder must be transferred to the protocol reserve");
            BigInteger expectedSink = penalty.subtract(expectedReporter);
            assertEquals(0, sink.getValue().getValue().compareTo(expectedSink),
                    "the reserve receives penalty minus whistleblower share");
            assertEquals(0, refund.getValue().getValue().add(reward.getValue().getValue())
                    .add(sink.getValue().getValue()).compareTo(seized),
                    "refund + reporter + reserve must equal the seized value");
        }
    }

    // ---- fixtures --------------------------------------------------------

    private void seedOffender(PostgreSQLFullBlockStore store, PQKey validator, Block stakeBlock)
            throws Exception {
        StakeRecord aggregate = new StakeRecord(validator.getPubKey(), BigInteger.valueOf(BOND),
                validator.getPubKeyHash());
        aggregate.setBlockHash(stakeBlock.getHash());
        aggregate.setTxHash(stakeBlock.getTransactions().get(0).getHash());
        aggregate.setActivatedEpoch(0);
        store.saveStakeDeposit(aggregate);
        store.saveStakeBond(new StakeBond(stakeBlock.getHash(), stakeBlock.getTransactions().get(0).getHash(),
                0, validator.getPubKey(), BigInteger.valueOf(BOND), 0));
        saveBondedOutput(store, stakeBlock, validator, 0, BOND);
    }

    private void saveBondedOutput(PostgreSQLFullBlockStore store, Block stakeBlock, PQKey owner,
            long index, long amount) throws Exception {
        Transaction tx = stakeBlock.getTransactions().get(0);
        Script script = ScriptBuilder.createOutputScript(Address.fromHash160(params, owner.getPubKeyHash()));
        UTXO utxo = new UTXO();
        utxo.setHash(tx.getHash());
        utxo.setIndex(index);
        utxo.setBlockHash(stakeBlock.getHash());
        utxo.setValue(new Coin(BigInteger.valueOf(amount), NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setScript(script);
        utxo.setAddress(Address.fromHash160(params, owner.getPubKeyHash()).toBase58());
        utxo.setCoinbase(false);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        store.addUnspentTransactionOutput(List.of(utxo));
    }

    private Block beacon(PostgreSQLFullBlockStore store, Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        BranchFactTestSupport.materializeSummary(block, store);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.insertReward(block.getHash(), parent.getHash(), chainlength);
        store.updateRewardConfirmed(block.getHash(), true);
        return block;
    }

    private Block beaconReferencing(PostgreSQLFullBlockStore store, Block parent, long chainlength,
            Block referenced) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        HashSet<Sha256Hash> refs = new HashSet<>();
        refs.add(referenced.getHash());
        tx.setData(new RewardInfo(parent.getHash(), refs, chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        BranchFactTestSupport.materializeSummary(block, store);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.insertReward(block.getHash(), parent.getHash(), chainlength);
        store.updateRewardConfirmed(block.getHash(), true);
        return block;
    }

    private Block stakeBlock(PostgreSQLFullBlockStore store, Block parent, PQKey depositor, long amount,
            long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(BigInteger.valueOf(amount), NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), height);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        return block;
    }

    private Block slashingBlock(PostgreSQLFullBlockStore store, Block parent, PQKey validator,
            PQKey reporter) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "attestation1", signedAttestation(store, validator, "stk-n2-a"),
                "attestation2", signedAttestation(store, validator, "stk-n2-b"),
                "reporter", net.bigtai.core.Utils.HEX.encode(reporter.getPubKey()))));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), 0);
        return block;
    }

    private AttestationData signedAttestation(PostgreSQLFullBlockStore store, PQKey key,
            String head) throws Exception {
        long slots = params.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        net.bigtai.server.service.AttestationScheduleService.View view =
                net.bigtai.server.service.AttestationScheduleService.forSlot(0L, null, store, slots);
        a.setSlot(view.validators().isEmpty() || view.assignedSlot(key.getPubKey()) < 0
                ? AttestationData.assignedSlot(key.getPubKey(), 0L, slots)
                : view.assignedSlot(key.getPubKey()));
        a.setEpoch(0);
        a.setSourceEpoch(0);
        a.setTargetEpoch(0);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    private String progress(PostgreSQLFullBlockStore store, Block confirming, Block slashing) throws Exception {
        String key = net.bigtai.core.Utils.HEX.encode(confirming.getHash().getBytes())
                + "|" + slashing.getHash();
        byte[] raw = store.getPosState("slashprogress", key);
        assertNotNull(raw, "the branch-scoped slash progress record must exist");
        return new String(raw, StandardCharsets.UTF_8);
    }

    private PostgreSQLFullBlockStore newStore(String url) throws Exception {
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(url, USER, PASSWORD));
        store.create();
        return store;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private Connection openOrSkip(String base) {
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
