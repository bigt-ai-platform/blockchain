package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;

/**
 * C1 (review: consensus critic) reproduction at the chain/finality fold level:
 * five validators, a finalized epoch 1, an epoch whose votes fell below strict
 * 2/3 during a 2/5 outage, then all five validators back and voting with the
 * chain-derived source. Finality must resume (a strictly later epoch finalized)
 * rather than sticking at the pre-outage checkpoint.
 *
 * <p>Uses the REAL {@link CasperService#finalizeCheckpoint} path against a real
 * PostgreSQL store; the chain has one beacon per epoch boundary with the
 * epoch's embedded attestations in the following beacon, the same shape the
 * live commit/attestation pipeline produces.
 */
public class SeedOutageFinalityRecoveryDbTest {

    private static final String DB = "bigtangle_seed_outage_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long WALL_EPOCH = 50_000L;

    private NetworkParameters params;
    private long slots;
    private PostgreSQLFullBlockStore store;
    private CasperService casper;
    private final List<PQKey> validators = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        for (int i = 0; i < 5; i++) {
            PQKey k = PQKey.createNew();
            validators.add(k);
            StakeRecord record = new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, null);
            record.setActivatedEpoch(0);
            store.saveStakeDeposit(record);
        }
        casper = new CasperService();
        set(casper, "networkParameters", params);
        CasperService.useAttestationPolicy(params);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void finalityResumesAfterTwoOfFiveValidatorsRejoin() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        casper.ensureCheckpoint(0, store);
        boundaries.put(0L, genesis);
        Block prev = genesis;

        // Epoch 1 boundary, then its five votes embedded in the next beacon.
        prev = addBoundaryBeacon(prev, 1, List.of());
        boundaries.put(1L, prev);
        prev = addBoundaryBeacon(prev, 2, votesForEpoch(1, 0, 5));
        boundaries.put(2L, prev);
        casper.finalizeCheckpoint(1, store);

        // Epoch 2 votes embed in the epoch-3 boundary beacon; target 2
        // justifies and its consecutive link finalizes epoch 1.
        prev = addBoundaryBeacon(prev, 3, votesForEpoch(2, 1, 5));
        boundaries.put(3L, prev);
        casper.finalizeCheckpoint(2, store);
        CasperService.Checkpoint preOutage = casper.getLastFinalizedCheckpoint();
        assertEquals(1L, preOutage.getEpoch(),
                "precondition: epoch 1 is finalized before the outage");

        // Outage: epoch 3 has only 3 of 5 validators (3/5 < 2/3), so it must
        // NOT justify/finalize.
        prev = addBoundaryBeacon(prev, 4, votesForEpoch(3, 2, 3));
        boundaries.put(4L, prev);
        casper.finalizeCheckpoint(3, store);

        // Rejoin: all five validators are back. They keep voting the chain-top
        // target with the highest justified source on its ancestry. Epoch 4
        // still sources epoch 2 (epoch 3 was never justified); epoch 5 sees
        // epoch 4 justified and sources it, supplying the consecutive link.
        prev = addBoundaryBeacon(prev, 5, votesForEpoch(4, 2, 5));
        boundaries.put(5L, prev);
        casper.finalizeCheckpoint(4, store);
        prev = addBoundaryBeacon(prev, 6, votesForEpoch(5, 4, 5));
        boundaries.put(6L, prev);
        casper.finalizeCheckpoint(5, store);

        CasperService.Checkpoint resumed = casper.getLastFinalizedCheckpoint();
        assertTrue(resumed != null && resumed.getEpoch() > preOutage.getEpoch(),
                "finality must resume after rejoin: pre-outage finalized epoch "
                        + preOutage.getEpoch() + " but finality stayed at "
                        + (resumed == null ? "none" : resumed.getEpoch()));
        assertTrue(resumed.getEpoch() >= 4L,
                "the consecutive-epoch link from target 5 to justified epoch 4 must finalize epoch 4"
                        + " after the outage gap at epoch 3");
    }

    private Block addBoundaryBeacon(Block prev, long epoch, List<AttestationData> attestations)
            throws Exception {
        long chainlength = epoch * slots;
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prev.getHash(), new HashSet<>(), chainlength).toByteArray());
        b.addTransaction(rtx);
        if (!attestations.isEmpty()) {
            for (AttestationData a : attestations) {
                ValidatorPubkeyIndex.register(a.getValidatorPubkey());
            }
            SlotData sd = new SlotData(chainlength, chainlength / slots, 0, prev.getHash());
            sd.setAttestations(attestations);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(attestations));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        store.put(b);
        store.insertReward(b.getHash(), prev.getHash(), chainlength);
        store.updateRewardConfirmed(b.getHash(), true);
        return b;
    }

    private List<AttestationData> votesForEpoch(long targetEpoch, long sourceEpoch, int voterCount) {
        List<AttestationData> out = new ArrayList<>();
        for (int i = 0; i < voterCount; i++) {
            out.add(vote(validators.get(i), targetEpoch, sourceEpoch));
        }
        return out;
    }

    private AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch) {
        // Checkpoint boundary hashes are derivable from the boundary blocks at
        // chainlength = epoch * slots; the block hashes are stored in the chain.
        Block target = boundaryBlock(targetEpoch);
        Block source = boundaryBlock(sourceEpoch);
        AttestationData a = new AttestationData();
        a.setEpoch(WALL_EPOCH);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target.getHash());
        a.setSourceCheckpoint(source.getHash());
        a.setTargetCheckpoint(target.getHash());
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), WALL_EPOCH, slots));
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    private final java.util.Map<Long, Block> boundaries = new java.util.HashMap<>();

    private Block boundaryBlock(long epoch) {
        Block b = boundaries.get(epoch);
        if (b == null) {
            throw new IllegalStateException("boundary block for epoch " + epoch + " not built yet");
        }
        return b;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
