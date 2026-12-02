package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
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
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;

/**
 * H-8/H-9 against TWO real PostgreSQL stores: finality must read the stake set
 * of the CHECKPOINT's chain, not each node's locally applied state.
 *
 * <p>Both nodes hold the same reward chain. Node X has confirmed through epoch
 * 3; node Y has confirmed through epoch 4 and has already applied a non-voter's
 * EXIT (the timing/apply difference). The legacy read
 * {@code getActiveStakeDeposits(2)} therefore returns 6 validators on X and 5 on
 * Y, so the same 4 votes are 4/6 (exactly 2/3, not justified) on X and 4/5
 * (justified) on Y. The checkpoint's ancestry does not contain the EXIT (it
 * lands after epoch 2), so both nodes must reach the SAME answer: not
 * justified.
 */
public class FinalityCheckpointStakeSetDbTest {

    private static final String DB_X = "bigtangle_finality_ckpt_x";
    private static final String DB_Y = "bigtangle_finality_ckpt_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        storeX = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        stakeService = new StakeService();
        setField(stakeService, "networkParameters", params);
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void aNonVotersLocalExitDoesNotChangeTheCheckpointJustification() throws Exception {
        long slots = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b1 = beacon(genesis, slots, List.of());
        Block b2 = beacon(b1, 2 * slots, List.of());

        List<PQKey> validators = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            validators.add(PQKey.createNew());
        }
        // Four of six vote for epoch 2: exactly 2/3, which the strict rule
        // refuses. The other two are non-voters.
        List<AttestationData> votes = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            votes.add(vote(validators.get(i), 2, 1, b2, b1, slots));
            net.bigtai.core.ValidatorPubkeyIndex.register(validators.get(i).getPubKey());
        }
        // Attach the votes to b3 so BOTH tips (3*slots and 4*slots) include them.
        Block b3WithVotes = beacon(b2, 3 * slots, votes);
        Block b4 = beacon(b3WithVotes, 4 * slots, List.of());

        Block exit = exitBlock(b4, validators.get(4));

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(b1);
            store.put(b2);
            store.put(b3WithVotes);
            store.put(b4);
            store.put(exit);
            for (PQKey v : validators) {
                StakeRecord r = new StakeRecord(v.getPubKey(), StakeService.MIN_STAKE, null);
                r.setActivatedEpoch(0);
                store.saveStakeDeposit(r);
            }
            confirmReward(store, genesis, Sha256Hash.ZERO_HASH, 0);
            confirmReward(store, b1, genesis.getHash(), slots);
            confirmReward(store, b2, b1.getHash(), 2 * slots);
            confirmReward(store, b3WithVotes, b2.getHash(), 3 * slots);
        }
        // Node Y is ahead: it confirmed epoch 4's beacon and applied the EXIT of
        // a non-voter. Node X has not.
        confirmReward(storeY, b4, b3WithVotes.getHash(), 4 * slots);
        // The applied EXIT is a chain fact at 4*slots, AFTER the epoch-2
        // checkpoint.
        stakeService.applyExitBlock(exit, storeY);
        stakeService.applyExitConfirmed(exit, 4, storeY);

        // Precondition: the legacy local reads diverge exactly as the defect says.
        assertEquals(6, storeX.getActiveStakeDeposits(2).size(),
                "node X has not applied the EXIT");
        assertEquals(5, storeY.getActiveStakeDeposits(2).size(),
                "node Y's applied EXIT hides the validator locally");
        assertEquals(6, storeX.getActiveStakeDepositsOnAncestry(2, b2.getHash()).size(),
                "the checkpoint's chain still contains the validator before its EXIT");
        assertEquals(6, storeY.getActiveStakeDepositsOnAncestry(2, b2.getHash()).size(),
                "the anchor read is independent of the local applied flags");

        CasperService casperX = newCasper(genesis);
        CasperService casperY = newCasper(genesis);
        casperX.finalizeCheckpoint(2, storeX);
        casperY.finalizeCheckpoint(2, storeY);

        boolean justifiedX = casperX.isCheckpointJustified(2);
        boolean justifiedY = casperY.isCheckpointJustified(2);
        assertEquals(justifiedX, justifiedY,
                "two stores differing only in tip/EXIT-apply timing must reach the same finality answer");
        assertFalse(justifiedX, "4 of 6 is exactly 2/3 and must not justify under the strict rule");
        assertFalse(justifiedY, "the EXIT is after the checkpoint and cannot shrink its stake set");
    }

    // ---- fixture helpers -------------------------------------------------

    private CasperService newCasper(Block genesis) throws Exception {
        CasperService casper = new CasperService();
        setField(casper, "networkParameters", params);
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        checkpoints.put(0L, checkpoint(genesis.getHash(), 0));
        return casper;
    }

    private static CasperService.Checkpoint checkpoint(Sha256Hash hash, long epoch) throws Exception {
        java.lang.reflect.Constructor<CasperService.Checkpoint> ctor =
                CasperService.Checkpoint.class.getDeclaredConstructor(Sha256Hash.class, long.class);
        ctor.setAccessible(true);
        CasperService.Checkpoint cp = ctor.newInstance(hash, epoch);
        for (String name : new String[] { "justified", "finalized" }) {
            Field f = CasperService.Checkpoint.class.getDeclaredField(name);
            f.setAccessible(true);
            f.setBoolean(cp, true);
        }
        return cp;
    }

    private static void confirmReward(PostgreSQLFullBlockStore store, Block block, Sha256Hash prev,
            long chainlength) throws Exception {
        store.insertReward(block.getHash(), prev, chainlength);
        store.updateRewardConfirmed(block.getHash(), true);
    }

    private AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch, Block target, Block source,
            long slots) {
        AttestationData a = new AttestationData();
        a.setSlot(targetEpoch * slots);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target.getHash());
        a.setSourceCheckpoint(source.getHash());
        a.setTargetCheckpoint(target.getHash());
        a.setValidatorPubkey(key.getPubKey());
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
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
            SlotData sd = new SlotData(chainlength, chainlength / params.getSlotsPerEpoch(), 0, prev.getHash());
            sd.setAttestations(attestations);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(attestations));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        return b;
    }

    /** A BLOCKTYPE_EXIT child of {@code parent} requesting {@code validator}'s exit. */
    private Block exitBlock(Block parent, PQKey validator) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_EXIT);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(validator.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
}
