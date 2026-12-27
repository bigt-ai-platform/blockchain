package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import net.bigtai.utils.Json;

/**
 * C2 (2026-12-09 review): a bond becomes spendable at {@code withdrawableEpoch}
 * before its stake row is released. If it is spent in that gap, the old
 * {@code confiscateBond} still counted it (minting a refund/whistleblower
 * reward from nothing) and wrote {@code ZERO_HASH} over the real spender. A
 * later unconfirm then re-opened the confirmed spend.
 *
 * <p>A real {@link PostgreSQLFullBlockStore} is used so the output row, the
 * bond row and the revert path are exercised together. Skipped when PostgreSQL
 * is not reachable.
 */
public class SpentBondNotConfiscatedDbTest {

    private static final String SCRATCH_DB = "bigtangle_spent_bond_slash";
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
            } catch (SQLException ignored) {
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
    public void aSpentBondIsNotSeizedAndTheSpenderSurvivesUnconfirm() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 640);
        PQKey validator = PQKey.createNew();
        Block stakeBlock = stakeBlock(beacon, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);
        Sha256Hash txHash = stakeBlock.getTransactions().get(0).getHash();

        StakeRecord aggregate = new StakeRecord(validator.getPubKey(),
                net.bigtai.core.StakeWeights.MIN_STAKE, validator.getPubKeyHash());
        aggregate.setBlockHash(stakeBlock.getHash());
        aggregate.setTxHash(txHash);
        aggregate.setActivatedEpoch(0);
        aggregate.setWithdrawableEpoch(5); // releasable in this chain view
        store.saveStakeDeposit(aggregate);
        store.saveStakeBond(new StakeBond(stakeBlock.getHash(), txHash, 0,
                validator.getPubKey(), net.bigtai.core.StakeWeights.MIN_STAKE, 0));
        saveBondedOutput(stakeBlock, validator, 0,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue());

        // The validator spends the bond in the withdrawable-but-not-yet-released
        // gap. This is a REAL spend, not a confiscation marker.
        Sha256Hash realSpender = Sha256Hash.of("real-spend".getBytes());
        store.updateTransactionOutputSpent(stakeBlock.getHash(), txHash, 0, true, realSpender);

        Block slashing = slashingBlock(beacon, signedAttestation(validator, "c2-a"),
                signedAttestation(validator, "c2-b"), 20);

        BigInteger seized = stakeService.confiscateBond(validator.getPubKey(), aggregate,
                slashing, 20L, store);
        assertEquals(0, seized.signum(),
                "an already-spent bond must not be counted as seized");
        assertSpender(stakeBlock.getHash(), txHash, realSpender, "confiscate");

        // The full apply path must not mint a refund or a reporter reward from
        // a seizure that took nothing.
        stakeService.applySlashingBlock(slashing, store);
        Sha256Hash mintHash = stakeService.slashingMintTxHash(slashing, store);
        assertNull(store.getTransactionOutput(slashing.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "a slash that seized nothing must not mint a refund");
        assertNull(store.getTransactionOutput(slashing.getHash(), mintHash, 2L),
                "a slash that seized nothing must not mint a whistleblower reward");
        assertNull(store.getTransactionOutput(slashing.getHash(), mintHash,
                StakeService.SLASHING_SINK_OUTPUT_INDEX),
                "a slash that seized nothing must not mint to the reserve");
        assertSpender(stakeBlock.getHash(), txHash, realSpender, "apply");

        // Unconfirming the slash must leave the real spend in place.
        stakeService.revertSlashingBlock(slashing, store);
        assertSpender(stakeBlock.getHash(), txHash, realSpender, "revert");
    }

    private void assertSpender(Sha256Hash blockHash, Sha256Hash txHash, Sha256Hash expected, String phase)
            throws Exception {
        UTXO out = store.getTransactionOutput(blockHash, txHash, 0);
        assertNotNull(out, "the bond output must still exist after " + phase);
        assertTrue(out.isSpent(), "the bond output must stay spent after " + phase);
        assertEquals(expected, out.getSpenderBlockHash(),
                "the real spender must never be overwritten during " + phase);
    }

    // ---- fixtures --------------------------------------------------------

    private void saveBondedOutput(Block stakeBlock, PQKey owner, long index, long amount) throws Exception {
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

    private AttestationData signedAttestation(PQKey key, String head) throws Exception {
        long slots = params.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), 0, slots));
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
