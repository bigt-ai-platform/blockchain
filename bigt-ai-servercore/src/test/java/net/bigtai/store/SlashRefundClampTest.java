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
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.core.Address;
import net.bigtai.server.service.StakeService;
import net.bigtai.utils.Json;

/**
 * M2 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>The graded-slash refund must be the bond value the ledger actually seized
 * minus the penalty, never {@code stake.amount - penalty}. The aggregate
 * {@code stake_deposits} row can carry value that no bond output describes (a
 * genesis base or a re-derived bond set), so computing the refund from the
 * aggregate mints value that was never confiscated: the slashed validator keeps
 * more than its remaining bond.
 *
 * <p>The test seeds an aggregate of 64 BIG whose bond set contains exactly one
 * 32 BIG output. A slash seizes 32; the refund must therefore be
 * {@code 32 - penalty}. Before the fix it is {@code 64 - penalty} — more than
 * was ever seized.
 */
public class SlashRefundClampTest {

    private static final String SCRATCH_DB = "bigtangle_slash_refund_clamp";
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
    public void aClampedSlashRefundsOnlyWhatWasSeized() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 640);
        PQKey validator = PQKey.createNew();
        Block stakeBlock = stakeBlock(beacon, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);

        // A possible chain state: the aggregate carries more than the bond set
        // describes (the code's own C6 seeding comment allows a base with no
        // bond row). Only the 32 BIG bonded output can actually be seized.
        StakeRecord aggregate = new StakeRecord(validator.getPubKey(),
                net.bigtai.core.StakeWeights.MIN_STAKE.multiply(BigInteger.TWO),
                validator.getPubKeyHash());
        aggregate.setBlockHash(stakeBlock.getHash());
        aggregate.setTxHash(stakeBlock.getTransactions().get(0).getHash());
        aggregate.setActivatedEpoch(0);
        store.saveStakeDeposit(aggregate);
        store.saveStakeBond(new StakeBond(stakeBlock.getHash(), stakeBlock.getTransactions().get(0).getHash(),
                0, validator.getPubKey(), net.bigtai.core.StakeWeights.MIN_STAKE, 0));
        saveBondedOutput(stakeBlock, validator, 0,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue());

        // 48 honest validators keep the correlation penalty at the 1/16 floor.
        for (int i = 0; i < 48; i++) {
            StakeRecord other = new StakeRecord(Sha256Hash.of(("m2-other-" + i).getBytes()).getBytes(),
                    StakeService.MIN_STAKE, Sha256Hash.of(("m2-creds-" + i).getBytes()).getBytes());
            other.setActivatedEpoch(0);
            store.saveStakeDeposit(other);
        }

        AttestationData a1 = signedAttestation(store, validator, "m2-head-a");
        AttestationData a2 = signedAttestation(store, validator, "m2-head-b");
        Block slashing = slashingBlock(beacon, a1, a2, 20);

        BigInteger seized = stakeService.confiscateBond(validator.getPubKey(), aggregate, slashing, store);
        assertEquals(0, seized.compareTo(net.bigtai.core.StakeWeights.MIN_STAKE),
                "precondition: only the minimum-bond output is actually seized");
        // The bond is burned by the probe above; restore it for the real apply.
        store.updateTransactionOutputSpent(stakeBlock.getHash(), stakeBlock.getTransactions().get(0).getHash(),
                0, false, null);

        BigInteger penalty = stakeService.slashingPenalty(aggregate, slashing, store);
        assertTrue(penalty.signum() > 0 && penalty.compareTo(seized) < 0,
                "precondition: the floor penalty is smaller than the seized bond; penalty=" + penalty
                        + " seized=" + seized);

        stakeService.applySlashingBlock(slashing, store);

        Sha256Hash mintHash = stakeService.slashingMintTxHash(slashing, store);
        UTXO refund = store.getTransactionOutput(slashing.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(refund, "a partially-slashed validator keeps its remaining bond");
        assertEquals(0, refund.getValue().getValue().compareTo(seized.subtract(penalty)),
                "M2: the refund is the SEIZED value minus the penalty, not the nominal bond minus the penalty"
                        + " (refund=" + refund.getValue().getValue() + " seized=" + seized
                        + " penalty=" + penalty + ")");
        assertTrue(refund.getValue().getValue().compareTo(seized) <= 0,
                "M2: a refund can never exceed the amount actually seized; refund="
                        + refund.getValue().getValue() + " seized=" + seized);

        StakeRecord lock = store.getStakeDeposit(mintHash.getBytes());
        assertNotNull(lock, "the refund must be locked for the forced-exit delay");
        assertEquals(0, lock.getAmount().compareTo(seized.subtract(penalty)),
                "M2: the refund lock records the same clamped amount as the mint");
    }

    /**
     * L0-5: the correlation denominator is the active set on the slashing
     * block's chain. This node's mutable exiting column (a local, unconfirmed
     * view) used to shrink it, so the same slashing burned the 1/16 floor on
     * one node and the whole bond on another.
     */
    @Test
    public void thePenaltyIgnoresThisNodesMutableExitColumns() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 640);
        PQKey validator = PQKey.createNew();
        StakeRecord offender = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                validator.getPubKeyHash());
        offender.setActivatedEpoch(0);
        store.saveStakeDeposit(offender);
        List<byte[]> honest = new java.util.ArrayList<>();
        for (int i = 0; i < 48; i++) {
            StakeRecord other = new StakeRecord(Sha256Hash.of(("l05-other-" + i).getBytes()).getBytes(),
                    StakeService.MIN_STAKE, Sha256Hash.of(("l05-creds-" + i).getBytes()).getBytes());
            other.setActivatedEpoch(0);
            store.saveStakeDeposit(other);
            honest.add(other.getPubkey());
        }
        Block slashing = slashingBlock(beacon, signedAttestation(store, validator, "l05-a"),
                signedAttestation(store, validator, "l05-b"), 22);

        BigInteger floor = StakeService.MIN_STAKE.divide(BigInteger.valueOf(16));
        assertEquals(0, stakeService.slashingPenalty(offender, slashing, store).compareTo(floor),
                "precondition: one offender among 49 pays the 1/16 floor");

        // This node alone believes every honest validator is exiting.
        for (byte[] pubkey : honest) {
            store.updateStakeExit(pubkey, 1_000);
        }
        assertEquals(0, stakeService.slashingPenalty(offender, slashing, store).compareTo(floor),
                "a node-local exit view must not change the penalty another node computes");
    }

    @Test
    public void aNoOpSlashRefundsNothing() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 640);
        PQKey seed = PQKey.createNew();

        // A genesis/config seed has no bonded output: confiscation seizes zero.
        StakeRecord record = new StakeRecord(seed.getPubKey(), StakeService.MIN_STAKE, seed.getPubKeyHash());
        record.setActivatedEpoch(0);
        store.saveStakeDeposit(record);

        AttestationData a1 = signedAttestation(store, seed, "m2-seed-a");
        AttestationData a2 = signedAttestation(store, seed, "m2-seed-b");
        Block slashing = slashingBlock(beacon, a1, a2, 21);

        stakeService.applySlashingBlock(slashing, store);

        Sha256Hash mintHash = stakeService.slashingMintTxHash(slashing, store);
        assertNull(store.getTransactionOutput(slashing.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "M2: a slash that seized nothing must refund nothing");
        assertNull(store.getStakeDeposit(mintHash.getBytes()),
                "M2: a no-op slash must not create a refund lock");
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
