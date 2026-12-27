package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.service.StakeService;
import net.bigtai.utils.Json;

/**
 * M3 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>The slashing refund was minted to output 0 of the STAKE transaction. The
 * bonded output is the first BIG output, which is not necessarily index 0, and
 * output 0 can carry an unrelated token paid to an attacker. The refund then
 * paid the attacker instead of the chain-recorded depositor.
 *
 * <p>The fix pays the recorded owner (the STAKE deposit's withdrawal
 * credentials) and never a script that does not match that record.
 */
public class RefundPayeeTest {

    private static final String SCRATCH_DB = "bigtangle_refund_payee";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;
    private StakeService stakeService;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException e) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void theRefundPaysTheRecordedDepositorNotOutputZero() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block depositBeacon = beacon(genesis, 64);
        Block slashBeacon = beacon(depositBeacon, 640);
        PQKey depositor = PQKey.createNew();
        PQKey attacker = PQKey.createNew();

        // Output 0 is an unrelated token paid to the attacker; the bonded BIG
        // output is index 1. A refund must follow the chain-recorded depositor,
        // never "output 0 of the stake transaction".
        Block stakeBlock = stakeBlock(depositBeacon, depositor,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);
        Transaction stakeTx = stakeBlock.getTransactions().get(0);
        Script attackerScript = ScriptBuilder.createOutputScript(
                Address.fromHash160(params, attacker.getPubKeyHash()));
        saveTransactionOutput(stakeBlock, 0, BigInteger.ONE,
                Sha256Hash.of("m3-unrelated-token".getBytes()).getBytes(),
                attackerScript, Address.fromHash160(params, attacker.getPubKeyHash()).toBase58());
        Script depositorScript = ScriptBuilder.createOutputScript(
                Address.fromHash160(params, depositor.getPubKeyHash()));
        saveTransactionOutput(stakeBlock, 1, net.bigtai.core.StakeWeights.MIN_STAKE,
                NetworkParameters.BIGT_AI_TOKENID, depositorScript,
                Address.fromHash160(params, depositor.getPubKeyHash()).toBase58());

        stakeService.applyStakeBlock(stakeBlock, store);
        StakeRecord record = store.getStakeDeposit(depositor.getPubKey());
        assertNotNull(record, "precondition: the STAKE block records the depositor");
        assertEquals(1, store.getStakeBonds(depositor.getPubKey()).get(0).getOutputIndex(),
                "precondition: the bonded output is index 1, not the attacker's output 0");

        // 48 honest validators keep the correlation penalty at the 1/16 floor.
        for (int i = 0; i < 48; i++) {
            StakeRecord other = new StakeRecord(Sha256Hash.of(("m3-other-" + i).getBytes()).getBytes(),
                    StakeService.MIN_STAKE, Sha256Hash.of(("m3-creds-" + i).getBytes()).getBytes());
            other.setActivatedEpoch(0);
            store.saveStakeDeposit(other);
        }

        AttestationData a1 = signedAttestation(store, depositor, "m3-head-a");
        AttestationData a2 = signedAttestation(store, depositor, "m3-head-b");
        Block slashing = slashingBlock(slashBeacon, a1, a2, 20);

        stakeService.applySlashingBlock(slashing, store);

        Sha256Hash mintHash = stakeService.slashingMintTxHash(slashing, store);
        UTXO refund = store.getTransactionOutput(slashing.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(refund, "precondition: the graded slash leaves a spendable refund");

        String depositorAddress = Address.fromHash160(params, depositor.getPubKeyHash()).toBase58();
        String attackerAddress = Address.fromHash160(params, attacker.getPubKeyHash()).toBase58();
        assertEquals(depositorAddress, refund.getAddress(),
                "M3: the refund must pay the chain-recorded depositor, not the front-runnable output 0");
        assertTrue(!attackerAddress.equals(refund.getAddress()),
                "M3: an output-0 script controlled by another party can never receive the refund");
        assertEquals(Utils.HEX.encode(depositorScript.getProgram()),
                Utils.HEX.encode(refund.getScript().getProgram()),
                "M3: the refund script is derived from the recorded withdrawal credentials");
    }

    // ---- fixtures --------------------------------------------------------

    private void saveTransactionOutput(Block block, long index, BigInteger amount, byte[] tokenId,
            Script script, String address) throws Exception {
        UTXO utxo = new UTXO();
        utxo.setHash(block.getTransactions().get(0).getHash());
        utxo.setIndex(index);
        utxo.setBlockHash(block.getHash());
        utxo.setValue(new Coin(amount, tokenId));
        utxo.setTokenid(Utils.HEX.encode(tokenId));
        utxo.setScript(script);
        utxo.setAddress(address);
        utxo.setCoinbase(false);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        store.addUnspentTransactionOutput(List.of(utxo));
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new java.util.HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long amount, long height) throws Exception {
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
        // Output 0: an unrelated token (the front-runnable output).
        tx.addOutput(new Coin(BigInteger.ONE, Sha256Hash.of("m3-unrelated-token".getBytes()).getBytes()),
                depositor);
        // Output 1: the bonded BIG output.
        tx.addOutput(new Coin(BigInteger.valueOf(amount), NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), height);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        return block;
    }

    private Block slashingBlock(Block parent, AttestationData a1, AttestationData a2, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("attestation1", a1, "attestation2", a2)));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), height);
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
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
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
