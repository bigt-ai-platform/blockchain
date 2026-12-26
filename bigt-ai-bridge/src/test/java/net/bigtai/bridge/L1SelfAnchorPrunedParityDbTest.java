package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F2 (2026-12-26 review): an L1 self-anchor certificate chain must validate on
 * an archive node and on a fullpruned node whose beacon bodies are gone but
 * whose durable {@code txreward} rows remain. Missing durable rows still defer.
 */
public class L1SelfAnchorPrunedParityDbTest {

    private static final String DB_ARCHIVE = "bigtangle_l1_selfanchor_archive";
    private static final String DB_PRUNED = "bigtangle_l1_selfanchor_pruned";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final long SLOTS = 8L;
    private static final long ANCHOR_EPOCH = 2L;
    private static final long ANCHOR_HEIGHT = ANCHOR_EPOCH * SLOTS;

    /** L1 chain parameters with a small epoch and the light-client path on. */
    private static final class L1Params extends TestParams {
        L1Params() {
            this.chainId = "L1";
        }
    }

    private TestParams params;
    private PostgreSQLFullBlockStore archive;
    private PostgreSQLFullBlockStore pruned;
    private LayerAnchor anchor;
    private Block anchorBlock;
    private Sha256Hash branchAnchor;
    private Sha256Hash [] checkpointHashes;
    private Sha256Hash [] roots;
    private Block [] beacons;
    private PQKey validator;
    private ValidatorSetSnapshot snapshot;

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
            for (String db : new String[] { DB_ARCHIVE, DB_PRUNED }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            maintenance.close();
        }
        params = new L1Params();
        params.setSlotsPerEpoch(SLOTS);
        params.setBridgeLightClientEnabled(true);
        archive = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_ARCHIVE, USER, PASSWORD));
        archive.create();
        pruned = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_PRUNED, USER, PASSWORD));
        pruned.create();
        buildFixture();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (archive != null) {
            archive.close();
        }
        if (pruned != null) {
            pruned.close();
        }
    }

    private void buildFixture() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        validator = PQKey.createNew();
        StakeRecord stake = new StakeRecord(validator.getPubKey(),
                BigInteger.valueOf(1_000_000_000_000L), validator.getPubKeyHash());
        stake.setActivatedEpoch(0L);
        stake.setTxHash(GenesisValidatorSeeds.seedMarker(validator.getPubKey()));

        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { archive, pruned }) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            store.saveStakeDeposit(stake);
        }
        List<StakeRecord> active = archive.getActiveStakeDepositsOnAncestryAtPosition(
                0L, genesis.getHash(), 0L);
        assertFalse(active.isEmpty(), "the seeded validator must be active at genesis");
        snapshot = ValidatorSetSnapshot.fromStakeRecords(active);
        Sha256Hash setHash = snapshot.getHash();

        checkpointHashes = new Sha256Hash[4];
        roots = new Sha256Hash[4];
        beacons = new Block[4];
        checkpointHashes[0] = genesis.getHash();
        roots[0] = Sha256Hash.ZERO_HASH;
        beacons[0] = genesis;
        Sha256Hash prev = genesis.getHash();
        for (int epoch = 1; epoch <= 3; epoch++) {
            Block beacon = beacon(prev, epoch * SLOTS, setHash);
            beacons[epoch] = beacon;
            checkpointHashes[epoch] = beacon.getHash();
            roots[epoch] = MerkleProof.computeRoot(List.of(beacon.getHash()));
            prev = beacon.getHash();
        }

        List<BridgeCheckpointCertificate> certs = List.of(
                certificate(0, 1), certificate(1, 2), certificate(2, 3));
        Sha256Hash head = checkpointHashes[(int) ANCHOR_EPOCH];
        anchor = new LayerAnchor(params.getChainId(),
                params.getChainId() + ":" + ANCHOR_HEIGHT, head, ANCHOR_HEIGHT,
                roots[(int) ANCHOR_EPOCH], null,
                MerkleProof.buildProofFor(List.of(head), head), null);
        anchor.setCheckpointEpoch(ANCHOR_EPOCH);
        anchor.setCertificates(certs);
        anchorBlock = Block.createBlock(params, beacons[3], beacons[3]);
        anchorBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        anchorBlock.addTransaction(tx);
        anchorBlock.invalidateTransactionHashes();
        branchAnchor = checkpointHashes[3];

        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { archive, pruned }) {
            writeChain(store);
        }
        // Prune only the beacon bodies (no bytes); the txreward rows, deltas and
        // branch summaries stay.
        pruned.pruneBlockBytes(1L, Long.MAX_VALUE);
        for (int epoch = 1; epoch <= 3; epoch++) {
            assertTrue(pruned.isBlockPruned(checkpointHashes[epoch]),
                    "beacon epoch " + epoch + " must be pruned");
        }
    }

    private void writeChain(PostgreSQLFullBlockStore store) throws Exception {
        for (int epoch = 1; epoch <= 3; epoch++) {
            Block beacon = beacons[epoch];
            store.put(beacon);
            store.updateBlockEvaluationChainlength(beacon.getHash(), epoch * SLOTS);
            store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
            store.insertReward(beacon.getHash(), checkpointHashes[epoch - 1], epoch * SLOTS);
            store.updateRewardConfirmed(beacon.getHash(), true);
            BridgeLightClientCommitments.recordConfirmedReferences(beacon, List.of(),
                    params, store);
            store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(beacon.getHash().getBytes()),
                    ReferenceVerdicts.frameSummary("B|1\n"));
        }
    }

    private Block beacon(Sha256Hash prevReward, long chainlength, Sha256Hash setHash)
            throws Exception {
        Block parent = beacons[(int) (chainlength / SLOTS) - 1];
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        RewardInfo info = new RewardInfo(prevReward, new HashSet<>(), chainlength);
        info.setValidatorSetHash(setHash);
        tx.setData(info.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private BridgeCheckpointCertificate certificate(int previousEpoch, int epoch)
            throws Exception {
        BridgeCheckpointCertificate unsigned = new BridgeCheckpointCertificate(
                params.getChainId(), previousEpoch, checkpointHashes[previousEpoch],
                epoch, checkpointHashes[epoch], snapshot.getHash(), roots[epoch], snapshot,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        new byte[] { 1 })));
        List<BridgeCheckpointCertificate.Signature> signatures = List.of(
                new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(unsigned.signingDigest()).serialize()));
        return new BridgeCheckpointCertificate(params.getChainId(), previousEpoch,
                checkpointHashes[previousEpoch], epoch, checkpointHashes[epoch],
                snapshot.getHash(), roots[epoch], snapshot, signatures);
    }

    private SolidityState validate(PostgreSQLFullBlockStore store) {
        L1CrosstangleHandler handler = new L1CrosstangleHandler(
                new BridgeConfiguration(), params);
        return handler.checkFull(SolidityContext.builder()
                .block(anchorBlock)
                .store(store)
                .branchAnchor(branchAnchor)
                .throwExceptions(true)
                .build());
    }

    @Test
    public void archiveAndFullprunedStoresAcceptTheSameSelfAnchor() throws Exception {
        SolidityState onArchive = validate(archive);
        SolidityState onPruned = validate(pruned);
        assertFalse(onArchive.notSuccessState(),
                "archive store must accept the self-anchor: " + onArchive.getState());
        assertFalse(onPruned.notSuccessState(),
                "F2: fullpruned store must accept the same self-anchor: " + onPruned.getState());
        assertEquals(onArchive.getState(), onPruned.getState(),
                "archive and fullpruned stores must reach the same verdict");
    }

    @Test
    public void missingDurableRewardRowStillDefers() throws Exception {
        try (PreparedStatement delete = pruned.getConnection().prepareStatement(
                "DELETE FROM txreward WHERE blockhash = ?")) {
            delete.setBytes(1, checkpointHashes[1].getBytes());
            delete.executeUpdate();
        }
        SolidityState deferred = validate(pruned);
        assertTrue(deferred.notSuccessState(),
                "a missing durable reward row must defer, not accept");
        assertFalse(deferred.isFailState(),
                "a missing durable reward row is missing state, not a deterministic rejection");
    }
}
