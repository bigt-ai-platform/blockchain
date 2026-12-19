package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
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
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * C2 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>A beacon that arrived before its reward parent was stored made
 * {@code storedAncestryAnchor} fall back to the beacon itself. The ancestry
 * active set was therefore empty, the genesis-validator fallback authenticated
 * "any seed signer", and the positive verdict was cached (prewarm and the live
 * check both cache POSITIVES). When the parent arrived the cached positive was
 * reused, so an UNELECTED signer was accepted forever.
 *
 * <p>Two obligations: a missing parent means "cannot decide yet" (do not run
 * the cache pre-check), and a verdict computed from a missing/empty election
 * set must never be cached.
 */
public class PrewarmElectionBypassIT {

    private static final String DB = "bigtangle_prewarm_c2";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        ServiceBaseCheck.clearVerificationCaches();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
        ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    public void anUnelectedSignerIsRejectedWhateverOrderBlocksArriveIn() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);

        // The election set: two active seeds. The unelected signer is a seed
        // whose activation is still in the future, so it is NOT in the parent's
        // active set once the parent exists.
        PQKey activeA = PQKey.createNew();
        PQKey activeB = PQKey.createNew();
        PQKey unelected = PQKey.createNew();
        saveSeed(activeA, 0);
        saveSeed(activeB, 0);
        saveSeed(unelected, 99);

        // A parent beacon that is NOT yet stored (this is the reordered arrival).
        Block parent = plainBeacon(genesis, 2);
        Block candidate = signedBeacon(parent, 3, unelected);

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                mock(CacheBlockService.class), Json.jsonmapper());

        // 1) The prewarm runs while the parent is missing. It must not cache a
        // verdict derived from the empty election set.
        check.prewarmBeaconCrypto(List.of(candidate), List.of(store));
        awaitPrewarm(candidate.getHash());

        assertFalse(proposerCache().containsKey(candidate.getHash()),
                "C2: no proposer verdict may be cached while the beacon's parent is not stored");
        assertFalse(slotDataCache().containsKey(candidate.getHash()),
                "C2: no SlotData verdict may be cached while the beacon's parent is not stored");

        // 2) The parent arrives. The signer is not the elected proposer, so the
        // gate must reject it — the cached positive must not survive.
        store.put(parent);
        assertTrue(store.get(parent.getHash()) != null, "precondition: the parent is now stored");

        assertFalse(check.verifyProposerSignature(candidate, store),
                "C2: an unelected genesis-seed signer must be rejected once the parent is stored");
    }

    private void saveSeed(PQKey key, long activatedEpoch) throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, key.getPubKeyHash());
        r.setBlockHash(null);
        r.setActivatedEpoch(activatedEpoch);
        store.saveStakeDeposit(r);
    }

    /** Waits briefly for the async prewarm pool to publish its verdicts. */
    private void awaitPrewarm(Sha256Hash hash) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (proposerCache().containsKey(hash) || slotDataCache().containsKey(hash)) {
                return;
            }
            Thread.sleep(20L);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Sha256Hash, Boolean> proposerCache() throws Exception {
        Field f = ServiceBaseCheck.class.getDeclaredField("PROPOSER_SIG_CACHE");
        f.setAccessible(true);
        return (Map<Sha256Hash, Boolean>) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<Sha256Hash, Boolean> slotDataCache() throws Exception {
        Field f = ServiceBaseCheck.class.getDeclaredField("SLOTDATA_CACHE");
        f.setAccessible(true);
        return (Map<Sha256Hash, Boolean>) f.get(null);
    }

    /** A structurally valid beacon, unsigned (only used as a parent). */
    private Block plainBeacon(Block parent, long slot) throws Exception {
        return beacon(parent, slot, null);
    }

    private Block signedBeacon(Block parent, long slot, PQKey signer) throws Exception {
        return beacon(parent, slot, signer);
    }

    private Block beacon(Block parent, long slot, PQKey signer) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(parent.getHeight() + 1);
        block.setTime(parent.getTimeSeconds() + slot);

        RewardInfo ri = new RewardInfo();
        ri.setChainlength(1);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        block.addTransaction(rtx);

        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        sd.setProposerSignature(new byte[0]);
        if (signer != null) {
            sd.setProposerReveal(net.bigtai.server.service.RandaoService
                    .bootstrapProposerReveal(signer.getPubKey(), sd.getSlot()));
            sd.setProposerSignature(signer.sign(BeaconCommitment.compute(block, sd)).serialize());
        }
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }
}
