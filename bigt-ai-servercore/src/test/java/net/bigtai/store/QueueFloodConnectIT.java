package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

import net.bigtai.core.BeaconCommitment;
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
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;

/** 2026-12-23 review item 7: flooded connect queue still admits the honest beacon. */
public class QueueFloodConnectIT {

    private static final String DB = "bigtangle_queue_flood_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
        }
        params = TestParams.get();
        CasperService.useAttestationPolicy(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void honestBeaconIsAdmittedAfterAFloodAtTheSameChainlength() throws Exception {
        PQKey honestKey = PQKey.createNew();
        PQKey attackerKey = PQKey.createNew();
        StakeRecord honestStake = new StakeRecord(honestKey.getPubKey(), StakeService.MIN_STAKE,
                honestKey.getPubKeyHash());
        honestStake.setActivatedEpoch(0L);
        store.saveStakeDeposit(honestStake);

        Block tip = plainBeacon(genesis, 1L, 1L);
        store.put(tip);
        store.updateBlockEvaluationChainlength(tip.getHash(), 1L);
        store.updateBlockEvaluationConfirmed(tip.getHash(), true);

        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", new ServerConfiguration());

        // Fill both queue caps with self-signed junk at tip+1, deliberately
        // sharing the reward parent and reusing one unknown signature so the
        // old parent-as-source fallback would collapse all rows into one bucket.
        byte[] attackerSig = attackerKey.sign(Sha256Hash.of("attacker-fixed".getBytes())).serialize();
        for (int i = 0; i < 200; i++) {
            Block junk = beacon(tip, 2L, 32L + 2L, attackerKey, attackerSig, 1000 + i);
            service.addFromSync(junk, false, store);
        }
        Block honest = beacon(tip, 2L, 32L + 2L, honestKey, null, 9000);
        service.addFromSync(honest, false, store);

        long queued = store.selectChainblockqueueUnrewardedPrioritized(false, 1000, 1L, true)
                .stream().filter(q -> java.util.Arrays.equals(q.getHash(), honest.getHash().getBytes()))
                .count();
        assertEquals(1L, queued, "the honest beacon is present in the prioritized connect view");
        int total;
        try (java.sql.ResultSet rs = store.getConnection().createStatement().executeQuery(
                "select count(*) from chainblockqueue where orphan = false")) {
            rs.next();
            total = rs.getInt(1);
        }
        assertTrue(total <= 128, "the queue stays bounded under flood: " + total);
    }

    @Test
    public void unknownHonestValidatorSurvivesAnActiveKeyPriorityZeroFlood() throws Exception {
        PQKey honestKey = PQKey.createNew();
        PQKey attackerA = PQKey.createNew();
        PQKey attackerB = PQKey.createNew();
        for (PQKey attacker : new PQKey[] { attackerA, attackerB }) {
            StakeRecord record = new StakeRecord(attacker.getPubKey(), StakeService.MIN_STAKE,
                    attacker.getPubKeyHash());
            record.setActivatedEpoch(0L);
            store.saveStakeDeposit(record);
        }
        // The honest proposer is deliberately unknown to this node's local
        // stake table: it must still survive a priority-0 active-key flood.
        Block tip = plainBeacon(genesis, 1L, 1L);
        store.put(tip);
        store.updateBlockEvaluationChainlength(tip.getHash(), 1L);
        store.updateBlockEvaluationConfirmed(tip.getHash(), true);

        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", new ServerConfiguration());

        for (int i = 0; i < 200; i++) {
            PQKey signer = (i % 2 == 0) ? attackerA : attackerB;
            Block junk = beacon(tip, 2L, 32L + 2L, signer, null, 1000 + i);
            service.addFromSync(junk, false, store);
        }
        Block honest = beacon(tip, 2L, 32L + 2L, honestKey, null, 9000);
        service.addFromSync(honest, false, store);

        long queued = store.selectChainblockqueueUnrewardedPrioritized(false, 1000, 1L, true)
                .stream().filter(q -> java.util.Arrays.equals(q.getHash(), honest.getHash().getBytes()))
                .count();
        assertEquals(1L, queued, "unknown honest validator must be admitted and prioritized");
        int total;
        try (java.sql.ResultSet rs = store.getConnection().createStatement().executeQuery(
                "select count(*) from chainblockqueue where orphan = false")) {
            rs.next();
            total = rs.getInt(1);
        }
        assertTrue(total <= 128, "active-key flood must stay bounded: " + total);
    }

    @Test
    public void distinctUnknownSignatureFloodAdmitsAnUnknownHonestProposer() throws Exception {
        assertUnverifiedFloodAdmitsHonest(false);
    }

    @Test
    public void missingSignatureFloodAdmitsAnUnknownHonestProposer() throws Exception {
        assertUnverifiedFloodAdmitsHonest(true);
    }

    private void assertUnverifiedFloodAdmitsHonest(boolean missingSignatures) throws Exception {
        PQKey attackerKey = PQKey.createNew();
        PQKey honestKey = PQKey.createNew();
        Block tip = plainBeacon(genesis, 1L, 1L);
        store.put(tip);
        store.updateBlockEvaluationChainlength(tip.getHash(), 1L);
        store.updateBlockEvaluationConfirmed(tip.getHash(), true);

        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", new ServerConfiguration());

        // Distinct unknown signatures (or empty signatures): the old source
        // derivation keyed each row by signature bytes/parent+hash and filled
        // the 128-row chainlength bucket so the honest unknown proposer was
        // silently rejected by saveChainBlockQueue.
        for (int i = 0; i < 200; i++) {
            Block junk = missingSignatures
                    ? beacon(tip, 2L, 32L + 2L, attackerKey, new byte[0], 1000 + i)
                    : beacon(tip, 2L, 32L + 2L, attackerKey, null, 1000 + i);
            service.addFromSync(junk, false, store);
        }
        Block honest = beacon(tip, 2L, 32L + 2L, honestKey, null, 9000);
        service.addFromSync(honest, false, store);

        long queued = store.selectChainblockqueueUnrewardedPrioritized(false, 1000, 1L, true)
                .stream().filter(q -> java.util.Arrays.equals(q.getHash(), honest.getHash().getBytes()))
                .count();
        assertEquals(1L, queued, "the honest unknown proposer must survive the distinct-signature flood");
        int total;
        try (java.sql.ResultSet rs = store.getConnection().createStatement().executeQuery(
                "select count(*) from chainblockqueue where orphan = false")) {
            rs.next();
            total = rs.getInt(1);
        }
        assertTrue(total <= 128, "unverified flood must stay bounded: " + total);
    }

    @Test
    public void rejectedBeaconIsNotArchivedOrRequeuedAfterRestart() throws Exception {
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", new ServerConfiguration());
        PQKey key = PQKey.createNew();
        Block honest = beacon(genesis, 1L, 4L, key, null, 42);
        BlockStoreService.markRejected(honest, store, "invalid test beacon");
        service.addFromSync(honest, false, store);
        assertTrue(store.get(honest.getHash()) == null, "rejected beacon must not be archived");
        int queued;
        try (java.sql.ResultSet rs = store.getConnection().createStatement().executeQuery(
                "select count(*) from chainblockqueue")) {
            rs.next();
            queued = rs.getInt(1);
        }
        assertEquals(0, queued, "rejected beacon must not enter the connect queue");

        // Restart: a fresh store over the same database keeps the durable rejection.
        store.close();
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(
                "jdbc:postgresql://" + HOST + ":" + PORT + "/" + DB, USER, PASSWORD));
        assertTrue(BlockStoreService.isRejected(honest, store),
                "restart must preserve the definitive rejection verdict");
        service.addFromSync(honest, false, store);
        assertTrue(store.get(honest.getHash()) == null);
        try (java.sql.ResultSet rs = store.getConnection().createStatement().executeQuery(
                "select count(*) from chainblockqueue")) {
            rs.next();
            assertEquals(0, rs.getInt(1), "rejected beacon must not be requeued after restart");
        }
    }

    private Block plainBeacon(Block parent, long chainlength, long slot) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setLastMiningRewardBlock(chainlength);
        block.setTime(1_700_000_000L + chainlength);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        block.addTransaction(rtx);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0L, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction st = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(st);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block beacon(Block parent, long chainlength, long slot, PQKey key, byte[] fixedSig, int salt)
            throws Exception {
        Block block = plainBeacon(parent, chainlength, slot);
        // unique transaction content without a new slot identity
        Transaction nonce = new Transaction(params);
        nonce.setData(("n" + salt).getBytes());
        block.addTransaction(nonce);
        SlotData sd = SlotDataCodec.of(block);
        if (key != null) {
            sd.setProposerReveal(net.bigtai.server.service.RandaoService
                    .bootstrapProposerReveal(key.getPubKey(), sd.getSlot()));
        }
        sd.setProposerSignature(new byte[0]);
        Transaction slotTx = null;
        for (Transaction tx : block.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                slotTx = tx;
                break;
            }
        }
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        byte[] sig = fixedSig != null ? fixedSig
                : key.sign(BeaconCommitment.compute(block, sd)).serialize();
        sd.setProposerSignature(sig);
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
