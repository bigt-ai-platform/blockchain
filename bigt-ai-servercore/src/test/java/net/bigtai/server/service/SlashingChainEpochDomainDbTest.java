package net.bigtai.server.service;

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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Production-shaped slots: an attestation's slot/epoch are wall-clock derived
 * (here 2,000,000+ epochs ahead of chainlength), while targetEpoch is the
 * CHAIN epoch. Slashing applicability/apply must derive the offence chain
 * epoch from targetEpoch, never from the slot epoch.
 *
 * <p>Regression: with the old slot-derived epoch, evidence for an offence at
 * chain epoch 1 saw a bound millions of epochs in the future; after the
 * validator exited, the live generation looked ended there, so the reference
 * verdict vetoed the evidence and confirmation consumed a no-op instead of
 * slashing the validator.
 */
public class SlashingChainEpochDomainDbTest {

    private static final String DB = "bigtangle_slash_epoch_domain_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final long WALL_CLOCK_OFFSET = 2_000_000L;

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore store;
    private Block genesis;
    private PQKey offender;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                maintenance = DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                return;
            }
        }
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            maintenance.close();
        }
        params = new TestParams();
        params.setSlotsPerEpoch(32L); // long withdrawal delay: exit is not released before evidence
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        offender = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void wallClockSlotEpochDoesNotHideTheGenerationActiveAtTheOffence() throws Exception {
        put(genesis, 0L);
        Block stake = stakeBlock(genesis, offender);
        put(stake, 1L);

        Block b1 = beacon(genesis, spe, Set.of(stake.getHash()), 11);
        put(b1, spe);
        BranchFactTestSupport.recordConfirmed(b1, List.of(stake), store);

        Block exit = exitBlock(genesis, offender);
        put(exit, 2L);
        Block b2 = beacon(b1, 2L * spe, Set.of(exit.getHash()), 12);
        put(b2, 2L * spe);
        BranchFactTestSupport.recordConfirmed(b2, List.of(exit), store);

        AttestationData a1 = vote(offender, 1L, genesis.getHash(), b1.getHash(), "head-a");
        AttestationData a2 = vote(offender, 1L, genesis.getHash(), b1.getHash(), "head-b");
        Block slashing = slashingBlock(b2, a1, a2);
        put(slashing, 20L);
        Block b3 = beacon(b2, 3L * spe, Set.of(slashing.getHash()), 13);
        put(b3, 3L * spe);
        BranchFactTestSupport.materializeSummary(b3, store);

        StakeRecord live = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                offender.getPubKeyHash());
        live.setBlockHash(stake.getHash());
        live.setActivatedEpoch(0L);
        store.saveStakeDeposit(live);
        store.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));

        assertTrue(StakeService.slashingAppliesOnBranch(slashing, b3.getHash(), store),
                "the reference verdict must use chain epoch 1, not the wall-clock slot epoch");

        StakeService service = newStakeService();
        BlockWrap wrap = new BlockWrap(slashing, BlockEvaluation.buildInitial(slashing), params);
        PosTransitionService.applyConfirmed(service, List.of(wrap), 2L, spe, -1L, b3, store);

        assertTrue(store.getStakeDeposit(offender.getPubKey()).isSlashed(),
                "confirmation must slash the generation active at the offence instead of no-op");
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private void put(Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
    }

    private Block stakeBlock(Block parent, PQKey key) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = key.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = key.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(key);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), key);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block exitBlock(Block parent, PQKey key) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + net.bigtai.core.Utils.HEX.encode(key.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> refs, int salt) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        RewardInfo ri = new RewardInfo(parent.getHash(), new java.util.HashSet<>(refs), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        block.addTransaction(rtx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block slashingBlock(Block parent, AttestationData a1, AttestationData a2) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(20);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData vote(PQKey key, long targetEpoch, Sha256Hash source, Sha256Hash target,
            String head) throws Exception {
        AttestationData a = new AttestationData();
        long slotEpoch = targetEpoch + WALL_CLOCK_OFFSET;
        long slot = AttestationData.assignedSlot(key.getPubKey(), slotEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(slotEpoch);
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1));
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }
}
