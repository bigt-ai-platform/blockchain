package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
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
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;
import net.bigtai.utils.Json;

/**
 * Phase 6b (fold-first, ledger fallback): a validator whose STAKE block is
 * confirmed on the anchor's own reward ancestry is visible to the active-set
 * reader even when this node never applied a local stake row for it. That is
 * the H7/STK-N14 target: a branch this node did not confirm must still be
 * judgeable from its own blocks.
 *
 * <p>Runs against a scratch PostgreSQL database and is skipped when none is
 * reachable.
 */
public class FoldFirstActiveSetDbTest {

    private static final String SCRATCH_DB = "bigtangle_fold_active_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;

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
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aConfirmedStakeOnTheAnchorIsVisibleThroughTheLedger() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block depositParent = beacon(genesis, genesis.getHash(), 64L, java.util.Set.of());
        put(depositParent, 64);
        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(depositParent, key, 65L);
        Block beacon = beacon(depositParent, depositParent.getHash(), 100L, java.util.Set.of(stake.getHash()));
        put(beacon, 100);
        StakeService.recordStakeConfirmation(stake, beacon, 100L, store);

        StakeRecord decoded = StakeService.stakeRecordFromBlock(stake, store, params);
        assertNotNull(decoded, "precondition: the STAKE decodes");
        long activeEpoch = decoded.getActivatedEpoch();
        assertTrue(activeEpoch > 0, "precondition: the deposit has a real activation delay");
        // S1 (2026-12-17 review): a ledger-only stake is visible only with its
        // applied activation fact; a confirmed deposit always has one.
        store.savePosState(net.bigtai.server.service.StakeService.STAKE_ACTIVATION_SERVICE,
                stake.getHash().toString(),
                Long.toString(activeEpoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));

        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(activeEpoch, beacon.getHash());
        assertTrue(active.stream().anyMatch(r -> r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(Utils.HEX.encode(key.getPubKey()))),
                "the confirmed STAKE on the anchor's ancestry must be visible without a local row");

        // 6d: the election consumer reads the same API, so it sees the
        // branch-derived validator without any separate wiring.
        List<StakeRecord> viaElection = net.bigtai.server.service.SlotService
                .activeStakeDepositsAtAnchor(activeEpoch, beacon, store);
        assertTrue(viaElection.stream().anyMatch(r -> r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(Utils.HEX.encode(key.getPubKey()))),
                "the branch-derived validator must reach the election consumer");
    }

    @Test
    public void aConfirmedSlashOnTheAnchorExcludesTheValidator() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block depositParent = beacon(genesis, genesis.getHash(), 64L, java.util.Set.of());
        put(depositParent, 64);
        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(depositParent, key, 65L);
        Block slash = slashBlock(depositParent, key, 66L);
        Block beacon = beacon(depositParent, depositParent.getHash(), 100L,
                java.util.Set.of(stake.getHash(), slash.getHash()));
        put(beacon, 100);
        StakeRecord decoded = StakeService.stakeRecordFromBlock(stake, store, params);
        // A confirming node has applied the deposit; the ledger record needs the
        // generation the row supplies.
        StakeRecord local = new StakeRecord(key.getPubKey(), decoded.getAmount(), key.getPubKeyHash());
        local.setBlockHash(stake.getHash());
        local.setActivatedEpoch(decoded.getActivatedEpoch());
        store.saveStakeDeposit(local);
        StakeService.recordStakeConfirmation(stake, beacon, 100L, store);
        StakeService.recordSlashConfirmedAt(key.getPubKey(), 100L, beacon, store);
        long activeEpoch = decoded.getActivatedEpoch();

        net.bigtai.server.service.AncestryFold fold = net.bigtai.server.service.AncestryFold.walk(
                beacon.getHash(), beacon.getHeight(), store, params);
        String keyHex = Utils.HEX.encode(key.getPubKey());
        assertTrue(fold.stakeDeposits(store, params).containsKey(keyHex),
                "precondition: the fold derives the STAKE");
        assertTrue(fold.slashedPositions(store).containsKey(keyHex),
                "precondition: the fold derives the confirmed slash");

        long slashEpoch = beacon.getHeight() / Math.max(1, params.getSlotsPerEpoch());
        long queryEpoch = Math.max(activeEpoch, slashEpoch + 1);
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(queryEpoch, beacon.getHash());
        assertTrue(active.stream().noneMatch(r -> r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(Utils.HEX.encode(key.getPubKey()))),
                "a slash confirmed on the anchor's ancestry must exclude the fold-only validator");
    }

    private void put(Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            net.bigtai.server.service.BranchFactTestSupport.materializeSummary(block, store);
        }
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength, java.util.Set<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height) throws Exception {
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
            out.writeInt(depositor.getPubKeyHash().length);
            out.write(depositor.getPubKeyHash());
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(BigInteger.valueOf(StakeService.MIN_STAKE.longValue()),
                NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        put(block, height);
        return block;
    }

    private Block slashBlock(Block parent, PQKey offender, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        AttestationData att = new AttestationData();
        att.setValidatorPubkey(offender.getPubKey());
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", att);
        data.put("attestation2", att);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        put(block, height);
        return block;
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
