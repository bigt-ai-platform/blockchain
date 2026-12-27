package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.BranchFactTestSupport;

/**
 * N4 (2026-11-30 review), against a REAL PostgreSQL store: the empty-snapshot
 * election fallback must be a function of the election anchor's ancestry, not
 * of each node's confirmed-tip progress.
 *
 * <p>Node X has confirmed both deposit blocks; node Y has observed the same
 * blocks on the anchor's ancestry but has only confirmed the first. The legacy
 * {@code getActiveStakeDeposits} returns a different set on the two nodes, so
 * their bootstrap election diverges. The anchor query must return the same set
 * on both. It must also never fall back to a deposit that is not on the anchor's
 * ancestry.
 */
public class AnchorStakeReadDbTest {

    private static final String DB_X = "bigtangle_anchor_x";
    private static final String DB_Y = "bigtangle_anchor_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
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
        params = TestParams.get();
        storeX = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        System.clearProperty(net.bigtai.store.GenesisValidatorSeeds.PROPERTY);
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void anchorReadIgnoresEachNodesConfirmationProgress() throws Exception {

        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey first = PQKey.createNew();
        PQKey second = PQKey.createNew();
        Block stake1 = stakeBlock(genesis, first, 1);
        Block stake2 = stakeBlock(genesis, second, 2);
        // A beacon confirms both batch blocks by referencing them; they are not
        // on its prev chain. This is how a real STAKE block is confirmed.
        Block anchor = beacon(genesis, 1, stake1.getHash(), stake2.getHash());

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(stake1);
            store.put(stake2);
            store.put(anchor);
            BranchFactTestSupport.materializeSummary(anchor, store);
            saveDeposit(store, stake1, first);
            saveDeposit(store, stake2, second);
        }
        // Both nodes hold the same chain. They differ only in how far their own
        // confirmation sweep has progressed.
        markConfirmed(storeX, genesis, stake1, stake2, anchor);
        markConfirmed(storeY, genesis, stake1);

        List<StakeRecord> anchorX = storeX.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        List<StakeRecord> anchorY = storeY.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        assertEquals(pubkeys(anchorX), pubkeys(anchorY),
                "the anchor's chain view must not depend on local confirmation progress");
        assertEquals(2, anchorX.size(), "both deposits are ancestors of the anchor");

        List<StakeRecord> localX = storeX.getActiveStakeDeposits(0);
        List<StakeRecord> localY = storeY.getActiveStakeDeposits(0);
        assertEquals(2, localX.size());
        assertEquals(1, localY.size(),
                "legacy tip-flag read sees only what THIS node has confirmed");
    }

    @Test
    public void anchorReadHasNoUnconfirmedFallback() throws Exception {

        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey onBranch = PQKey.createNew();
        PQKey sibling = PQKey.createNew();
        Block onBranchStake = stakeBlock(genesis, onBranch, 1);
        Block anchor = beacon(genesis, 1, onBranchStake.getHash());
        Block siblingStake = stakeBlock(genesis, sibling, 3);

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(onBranchStake);
            store.put(anchor);
            BranchFactTestSupport.materializeSummary(anchor, store);
            store.put(siblingStake);
            saveDeposit(store, onBranchStake, onBranch);
            saveDeposit(store, siblingStake, sibling);
        }
        // NOTHING is confirmed on either node. The legacy query falls back to
        // unconfirmed rows; the anchor query must include only ancestry.
        List<StakeRecord> legacy = storeX.getActiveStakeDeposits(0);
        assertEquals(2, legacy.size(), "precondition: the legacy unconfirmed fallback includes both");

        List<StakeRecord> anchorSet = storeX.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        assertEquals(1, anchorSet.size(), "only the deposit on the anchor's ancestry is eligible");
        assertEquals(Utils.HEX.encode(onBranch.getPubKey()), Utils.HEX.encode(anchorSet.get(0).getPubkey()));
        assertFalse(pubkeys(anchorSet).contains(Utils.HEX.encode(sibling.getPubKey())),
                "a sibling-branch deposit must never be selected");
    }

    @Test
    public void selectionFallbackUsesTheAnchorSetOnBothNodes() throws Exception {

        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey first = PQKey.createNew();
        PQKey second = PQKey.createNew();
        Block stake1 = stakeBlock(genesis, first, 1);
        Block stake2 = stakeBlock(genesis, second, 2);
        // A beacon confirms both batch blocks by referencing them; they are not
        // on its prev chain. This is how a real STAKE block is confirmed.
        Block anchor = beacon(genesis, 1, stake1.getHash(), stake2.getHash());
        long spe = params.getSlotsPerEpoch();

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(stake1);
            store.put(stake2);
            store.put(anchor);
            BranchFactTestSupport.materializeSummary(anchor, store);
            saveDeposit(store, stake1, first);
            saveDeposit(store, stake2, second);
        }
        markConfirmed(storeX, genesis, stake1, stake2, anchor);
        markConfirmed(storeY, genesis, stake1);

        long slot = 2 * spe + 1;
        List<StakeRecord> x = SlotService.selectionValidators(slot, anchor, storeX, spe);
        List<StakeRecord> y = SlotService.selectionValidators(slot, anchor, storeY, spe);
        assertEquals(pubkeys(x), pubkeys(y), "the empty-snapshot fallback must elect from the same set");
        assertNotNull(x);

        List<StakeRecord> anchorX = storeX.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        assertEquals(pubkeys(anchorX), pubkeys(x),
                "selection fallback reads the anchor set, not the local confirmed flags");
    }

    /**
     * Finding 3 (2026-11-30 review): a confirmation/slash/exit recorded on a
     * competing sibling must not leak into the anchor's election set. The same
     * deposit is confirmed on BOTH siblings; only the side branch slashes it.
     */
    @Test
    public void branchLedgersDoNotLeakOntoTheAnchor() throws Exception {

        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey first = PQKey.createNew();
        Block stake1 = stakeBlock(genesis, first, 1);
        Block anchor = beacon(genesis, 1, stake1.getHash());
        // Same parent, different chainlength so this is a distinct sibling.
        Block side = beacon(genesis, 2, stake1.getHash());
        assertEquals(side.getPrevBlockHash(), anchor.getPrevBlockHash());

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(stake1);
            store.put(anchor);
            BranchFactTestSupport.materializeSummary(anchor, store);
            store.put(side);
            BranchFactTestSupport.materializeSummary(side, store);
            saveDeposit(store, stake1, first);
            markConfirmed(store, genesis, stake1, anchor, side);
            // Confirmed on both branches, but the side branch also slashed it.
            StakeService.recordStakeConfirmation(stake1, side, 1, store);
            StakeService.recordSlashConfirmedAt(first.getPubKey(), 1, side, store);
        }

        List<StakeRecord> onAnchor = storeX.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        List<StakeRecord> onSide = storeX.getActiveStakeDepositsOnAncestry(0, side.getHash());
        assertEquals(1, onAnchor.size(),
                "a slash confirmed only on the sibling must not remove the anchor's validator");
        assertEquals(Utils.HEX.encode(first.getPubKey()), Utils.HEX.encode(onAnchor.get(0).getPubkey()));
        assertTrue(onSide.isEmpty(),
                "the side branch's own slash must still exclude the validator there");
    }

    /**
     * Latest-review finding 1: a genesis seed that has submitted its first real
     * STAKE is a row pointing at that STAKE block. On an anchor that does not
     * descend from the beacon confirming that STAKE — either an anchor from
     * BEFORE the confirmation, or a sibling branch that split off before the
     * re-stake — the seed identity still exists at its configured genesis
     * amount. It must not disappear, and a node that has not applied the
     * re-stake yet must reach the same verdict.
     */
    @Test
    public void aReStakedSeedKeepsItsGenesisIdentityOffTheConfirmationBranch() throws Exception {
        java.math.BigInteger seedAmount = net.bigtai.core.StakeWeights.MIN_STAKE;
        java.math.BigInteger realAmount = net.bigtai.core.StakeWeights.MIN_STAKE
                .multiply(java.math.BigInteger.TWO);
        PQKey seed = PQKey.createNew();
        System.setProperty(net.bigtai.store.GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(seed.getPubKey()) + ":" + seedAmount);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = stakeBlock(genesis, seed, 1, realAmount);
        Block beforeConfirmation = beacon(genesis, 1);
        Block confirming = beacon(stake, 2, stake.getHash());
        Block sibling = beacon(genesis, 2);

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(stake);
            store.put(beforeConfirmation);
            BranchFactTestSupport.materializeSummary(beforeConfirmation, store);
            store.put(confirming);
            BranchFactTestSupport.materializeSummary(confirming, store);
            store.put(sibling);
            BranchFactTestSupport.materializeSummary(sibling, store);
            markConfirmed(store, genesis);
            // The confirming beacon is the branch-keyed fact, recorded exactly
            // as the confirm vehicle records it.
            StakeService.recordStakeConfirmation(stake, confirming, 2, store);
        }
        // Node X applied the re-stake: the row points at the STAKE block.
        saveDeposit(storeX, stake, seed, realAmount);
        // Node Y has not applied it yet: the seed row is still the no-block
        // identity. Both nodes must judge the same pre-confirmation anchor alike.
        saveSeedDeposit(storeY, seed, seedAmount);

        for (Block anchor : List.of(beforeConfirmation, sibling)) {
            List<StakeRecord> x = storeX.getActiveStakeDepositsOnAncestry(1, anchor.getHash());
            List<StakeRecord> y = storeY.getActiveStakeDepositsOnAncestry(1, anchor.getHash());
            assertEquals(1, x.size(),
                    "the re-staked seed must remain a validator when the anchor does not contain its STAKE");
            assertEquals(pubkeys(x), pubkeys(y),
                    "a node that applied the re-stake and one that has not must agree off the confirmation branch");
            assertEquals(seedAmount, x.get(0).getAmount(),
                    "off the confirmation branch the seed weighs its configured genesis amount");
        }

        // On the branch that DOES contain the confirmation, the real bond wins.
        List<StakeRecord> after = storeX.getActiveStakeDepositsOnAncestry(2, confirming.getHash());
        assertEquals(1, after.size());
        assertEquals(realAmount, after.get(0).getAmount(),
                "a confirmed re-stake replaces the seed amount on its own branch");
    }

    private static void markConfirmed(PostgreSQLFullBlockStore store, Block... blocks) throws Exception {
        for (Block block : blocks) {
            store.updateBlockEvaluationConfirmed(block.getHash(), true);
        }
    }

    private static void saveDeposit(PostgreSQLFullBlockStore store, Block stakeBlock, PQKey key) throws Exception {
        saveDeposit(store, stakeBlock, key, StakeService.MIN_STAKE);
    }

    private static void saveDeposit(PostgreSQLFullBlockStore store, Block stakeBlock, PQKey key,
            java.math.BigInteger amount) throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), amount, key.getPubKeyHash());
        r.setBlockHash(stakeBlock.getHash());
        r.setTxHash(stakeBlock.getTransactions().get(0).getHash());
        r.setActivatedEpoch(0);
        store.saveStakeDeposit(r);
    }

    private static void saveSeedDeposit(PostgreSQLFullBlockStore store, PQKey key,
            java.math.BigInteger amount) throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), amount, key.getPubKeyHash());
        r.setBlockHash(null);
        r.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(key.getPubKey()));
        r.setActivatedEpoch(0);
        store.saveStakeDeposit(r);
    }

    private static List<String> pubkeys(List<StakeRecord> records) {
        List<String> keys = new ArrayList<>();
        for (StakeRecord r : records) {
            keys.add(Utils.HEX.encode(r.getPubkey()));
        }
        keys.sort(String::compareTo);
        return keys;
    }

    private Block beacon(Block parent, long chainlength, Sha256Hash... referenced) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(),
                new HashSet<>(java.util.Arrays.asList(referenced)), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height) throws Exception {
        return stakeBlock(parent, depositor, height, StakeService.MIN_STAKE);
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height, java.math.BigInteger amount)
            throws Exception {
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
        tx.addOutput(new Coin(amount, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static Connection openOrSkip(String base) throws Exception {
        return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
    }
}
