package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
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
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.L0ConsensusFixGate;

/**
 * Review finding (4th pass, High) against a real PostgreSQL store: the leak's
 * finality delay must be a function of the confirming beacon's ancestry, not the
 * per-process checkpoint map. Two stores receive the identical chain (finality
 * through epoch 4, then a stall) but DIFFERENT local checkpoint maps; the leaked
 * {@code stake_deposits} rows must be identical.
 *
 * <p>Fourth review: the seed now comes from PERSISTED {@code ckpt_} rows (a
 * chain fact), not the in-memory map, and the fixture uses boundary 11 — the
 * first distance the {@code ATTESTATION_LOOKBACK_EPOCHS} guard rejects with a
 * genesis seed.
 *
 * <p>Skipped when no PostgreSQL is reachable.
 */
public class LeakFinalityDeterminismDbTest {

    private static final long FINALIZED_EPOCH = 4;
    private static final long LEAK_EPOCH = 11;

    private static final String[] DB = { "bigtangle_leak_det_a", "bigtangle_leak_det_b" };
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long slots;
    private PQKey v1;
    private PQKey v2;
    private PQKey v3;
    private final List<PostgreSQLFullBlockStore> stores = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        System.setProperty(L0ConsensusFixGate.INACTIVITY_LEAK_EPOCH_PROPERTY, "0");
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
        v1 = PQKey.createNew();
        v2 = PQKey.createNew();
        v3 = PQKey.createNew();
    }

    @AfterEach
    public void tearDown() {
        System.clearProperty(L0ConsensusFixGate.INACTIVITY_LEAK_EPOCH_PROPERTY);
        for (PostgreSQLFullBlockStore store : stores) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void differentLocalFinalityMapsLeakTheSameStake() throws Exception {
        BigInteger lagging = runNode(DB[0], -1);
        BigInteger caughtUp = runNode(DB[1], FINALIZED_EPOCH);
        assertEquals(caughtUp, lagging,
                "the leak delay must follow the persisted checkpoint, not local tick progress");
    }

    private BigInteger runNode(String database, long finalizedEpoch) throws Exception {
        PostgreSQLFullBlockStore store = openStore(database);
        saveDeposit(store, v1);
        saveDeposit(store, v2);
        saveDeposit(store, v3);
        Block beacon = buildChain(store);
        persistCheckpoint(store, 0);
        persistCheckpoint(store, FINALIZED_EPOCH);
        CasperService casper = newCasper(store, finalizedEpoch);
        casper.applyInactivityLeak(LEAK_EPOCH, beacon, store);
        return store.getStakeDeposit(v3.getPubKey()).getAmount();
    }

    /** Persists a finalized checkpoint exactly as {@code persistCheckpoint} does. */
    private void persistCheckpoint(PostgreSQLFullBlockStore store, long epoch) throws Exception {
        Sha256Hash hash = blockHashByEpoch.get(epoch);
        if (hash == null) {
            return;
        }
        store.savePosState("casper", "ckpt_" + epoch,
                (hash.toString() + ",true,true").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void saveDeposit(PostgreSQLFullBlockStore store, PQKey key) throws Exception {
        StakeRecord record = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, null);
        record.setActivatedEpoch(0);
        store.saveStakeDeposit(record);
    }

    private CasperService newCasper(PostgreSQLFullBlockStore store, long finalizedEpoch) throws Exception {
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        checkpoints.put(0L, checkpoint(UtilGeneseBlock.createGenesis(params).getHash(), 0));
        if (finalizedEpoch > 0) {
            Block boundary = store.get(blockHashByEpoch.get(finalizedEpoch));
            checkpoints.put(finalizedEpoch, checkpoint(boundary.getHash(), finalizedEpoch));
        }
        return casper;
    }

    /** Checkpoint's constructor/fields are package-private to the service package. */
    private CasperService.Checkpoint checkpoint(Sha256Hash hash, long epoch) throws Exception {
        java.lang.reflect.Constructor<CasperService.Checkpoint> ctor =
                CasperService.Checkpoint.class.getDeclaredConstructor(Sha256Hash.class, long.class);
        ctor.setAccessible(true);
        CasperService.Checkpoint cp = ctor.newInstance(hash, epoch);
        Field justified = CasperService.Checkpoint.class.getDeclaredField("justified");
        justified.setAccessible(true);
        justified.setBoolean(cp, true);
        Field finalized = CasperService.Checkpoint.class.getDeclaredField("finalized");
        finalized.setAccessible(true);
        finalized.setBoolean(cp, true);
        return cp;
    }

    private final Map<Long, Sha256Hash> blockHashByEpoch = new java.util.HashMap<>();

    /**
     * genesis &lt;- b1 &lt;- ... &lt;- b11 &lt;- beacon(cl 12*slots). Votes for epochs 1..4
     * (two of three validators) are embedded in the beacon, so finality reaches
     * 4 and then stalls.
     */
    private Block buildChain(PostgreSQLFullBlockStore store) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        blockHashByEpoch.put(0L, genesis.getHash());
        Block prev = genesis;
        for (long e = 1; e <= 11; e++) {
            Block b = beacon(prev, e * slots, List.of());
            store.put(b);
            blockHashByEpoch.put(e, b.getHash());
            prev = b;
        }
        List<AttestationData> votes = new ArrayList<>();
        for (long e = 1; e <= FINALIZED_EPOCH; e++) {
            votes.add(vote(v1, e, store.get(blockHashByEpoch.get(e)),
                    store.get(blockHashByEpoch.get(e - 1))));
            votes.add(vote(v2, e, store.get(blockHashByEpoch.get(e)),
                    store.get(blockHashByEpoch.get(e - 1))));
        }
        Block beacon = beacon(prev, 12 * slots, votes);
        store.put(beacon);
        return beacon;
    }

    private Block beacon(Block prev, long chainlength, List<AttestationData> attestations) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prev.getHash());
        ri.setBlocks(new HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (attestations != null && !attestations.isEmpty()) {
            for (AttestationData a : attestations) {
                net.bigtai.core.ValidatorPubkeyIndex.register(a.getValidatorPubkey());
            }
            SlotData sd = new SlotData(chainlength, chainlength / slots, 0, prev.getHash());
            sd.setAttestations(attestations);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(attestations));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        return b;
    }

    private AttestationData vote(PQKey key, long targetEpoch, Block target, Block source) {
        AttestationData a = new AttestationData();
        a.setSlot(targetEpoch * slots);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target.getHash());
        a.setSourceCheckpoint(source.getHash());
        a.setTargetCheckpoint(target.getHash());
        a.setValidatorPubkey(key.getPubKey());
        a.setSignature(key.sign(a.getMessageHash()).serialize());
        return a;
    }

    private PostgreSQLFullBlockStore openStore(String database) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + database);
            s.execute("CREATE DATABASE " + database);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + database, USER, PASSWORD));
        store.create();
        stores.add(store);
        return store;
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

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
