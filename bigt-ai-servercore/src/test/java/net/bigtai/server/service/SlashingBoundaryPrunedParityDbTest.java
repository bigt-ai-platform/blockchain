package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F1 (2026-12-26 review): the bridge slashing boundary check runs on a real
 * node whose block bodies have been pruned. Before pruning the boundary body is
 * present and must reach the same verdict as after pruning, where the canonical
 * validator-set hash has to be reconstructed from durable reward rows. Deleting
 * the durable row still defers.
 */
public class SlashingBoundaryPrunedParityDbTest {

    private static final String DB = "bigtangle_slash_boundary_prune";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final long SLOTS = 4L;

    private TestParams params;
    private PostgreSQLFullBlockStore store;
    private PQKey validator;
    private Block genesis;
    private Block boundary;
    private Sha256Hash boundaryHash;
    private Sha256Hash setHash;
    private CasperService.ChainFinalityAnchor anchor;

    @BeforeEach
    void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (Exception unavailable) {
            Assumptions.abort("no local PostgreSQL available - skipping");
            throw new IllegalStateException("unreachable");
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
        params.setSlotsPerEpoch(SLOTS);
        params.setBridgeLightClientEnabled(true);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        buildFixture();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    private void buildFixture() throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        validator = PQKey.createNew();
        StakeRecord stake = new StakeRecord(validator.getPubKey(),
                BigInteger.valueOf(1_000_000_000_000L), validator.getPubKeyHash());
        stake.setActivatedEpoch(0L);
        stake.setTxHash(GenesisValidatorSeeds.seedMarker(validator.getPubKey()));
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        store.saveStakeDeposit(stake);

        setHash = BridgeValidatorSetCommitment.hashStakeRecords(
                store.getActiveStakeDepositsOnAncestryAtPosition(0L, genesis.getHash(), 0L));

        long chainlength = SLOTS;
        boundary = Block.createBlock(params, genesis, genesis);
        boundary.setBlockType(BlockType.BLOCKTYPE_BEACON);
        boundary.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        RewardInfo info = new RewardInfo(genesis.getHash(), new HashSet<>(), chainlength);
        info.setValidatorSetHash(setHash);
        tx.setData(info.toByteArray());
        boundary.addTransaction(tx);
        boundary.invalidateTransactionHashes();
        boundaryHash = boundary.getHash();

        store.put(boundary);
        store.updateBlockEvaluationChainlength(boundaryHash, chainlength);
        store.updateBlockEvaluationConfirmed(boundaryHash, true);
        store.insertReward(boundaryHash, genesis.getHash(), chainlength);
        store.updateRewardConfirmed(boundaryHash, true);
        BridgeLightClientCommitments.recordConfirmedReferences(boundary,
                java.util.List.of(), params, store);
        store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(boundaryHash.getBytes()),
                ReferenceVerdicts.frameSummary("B|1\n"));
        anchor = new CasperService.ChainFinalityAnchor(1L, boundaryHash, chainlength);
    }

    private BridgeSigningRecord record(Sha256Hash claimedSetHash) {
        Sha256Hash root = MerkleProof.computeRoot(java.util.List.of(boundaryHash));
        Sha256Hash previousCheckpoint = Sha256Hash.of("bridge-prev".getBytes());
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(), 0,
                previousCheckpoint, 1, boundaryHash, claimedSetHash, root);
        BridgeSigningRecord record = new BridgeSigningRecord();
        record.setChainId(params.getChainId());
        record.setPreviousEpoch(0);
        record.setPreviousCheckpoint(previousCheckpoint.toString());
        record.setEpoch(1);
        record.setCheckpoint(boundaryHash.toString());
        record.setValidatorSetHash(claimedSetHash.toString());
        record.setConfirmedBlocksRoot(root.toString());
        record.setSignerPubkey(Utils.HEX.encode(validator.getPubKey()));
        record.setSignature(Utils.HEX.encode(validator.sign(digest).serialize()));
        return record;
    }

    @Test
    public void archiveAndPrunedBoundaryAgreeAndMissingDurableRowDefers() throws Exception {
        BridgeSigningRecord wrongSetHash =
                record(Sha256Hash.of("claimed-wrong-validator-set".getBytes()));
        assertTrue(SlashingService.contradictsFinalizedCheckpoint(
                wrongSetHash, anchor, store, params),
                "archive store with the boundary body sees the validator-set mismatch");

        store.pruneBlockBytes(1L, Long.MAX_VALUE);
        assertTrue(store.isBlockPruned(boundaryHash), "the boundary body must be pruned");

        assertTrue(SlashingService.contradictsFinalizedCheckpoint(
                wrongSetHash, anchor, store, params),
                "F1: the pruned node reaches the same conflicting verdict from durable rows");
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(
                record(setHash), anchor, store, params),
                "a matching validator-set hash is not slashing evidence after pruning");

        try (PreparedStatement delete = store.getConnection().prepareStatement(
                "DELETE FROM txreward WHERE blockhash = ?")) {
            delete.setBytes(1, boundaryHash.getBytes());
            delete.executeUpdate();
        }
        assertThrows(TransientCheckException.class,
                () -> SlashingService.contradictsFinalizedCheckpoint(
                        wrongSetHash, anchor, store, params),
                "a missing durable reward row must defer, never return not-conflicting");
    }
}
