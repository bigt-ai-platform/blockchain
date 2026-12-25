package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * Latest-review finding 1: a slashed, exited or weight-only-leaked genesis seed
 * must produce the same active set on a full node and on a node whose anchor
 * beacon bytes are pruned. Runs against a scratch PostgreSQL database; skipped
 * when none is reachable.
 */
public class PrunedAnchorSeedParityDbTest {

    private static final String SCRATCH_DB = "bigtangle_pruned_seed_parity";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private PQKey seed;
    private BigInteger seedAmount;
    private Block genesis;
    private long slots;

    @BeforeEach
    void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection probe = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            // PostgreSQL is reachable.
        } catch (SQLException e) {
            Assumptions.abort("no local PostgreSQL available - skipping");
        }
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        }
        try {
            store = new PostgreSQLFullBlockStore(params = new TestParams(),
                    DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD));
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        store.create();
        params.setSlotsPerEpoch(8L);
        slots = params.getSlotsPerEpoch();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);

        seed = PQKey.createNew();
        seedAmount = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(4));
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(seed.getPubKey()) + ":" + seedAmount);
        StakeRecord row = new StakeRecord(seed.getPubKey(), seedAmount, seed.getPubKeyHash());
        row.setActivatedEpoch(0L);
        row.setTxHash(GenesisValidatorSeeds.seedMarker(seed.getPubKey()));
        store.saveStakeDeposit(row);
    }

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void exitedSeedMatchesOnFullAndPrunedAnchors() throws Exception {
        Block exit = exitBlock(genesis, seed.getPubKey());
        store.put(exit);
        store.updateBlockEvaluationChainlength(exit.getHash(), 1L);
        store.updateBlockEvaluationConfirmed(exit.getHash(), true);
        long anchorCl = 4L * slots;
        Block anchor = beacon(genesis, genesis.getHash(), anchorCl, List.of(exit.getHash()));
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), anchorCl);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);
        BranchFactTestSupport.recordConfirmed(anchor, List.of(exit), store);
        StakeService.recordExitConfirmedAt(seed.getPubKey(), anchorCl - 1, anchor, store);

        assertParity(anchor, 4L, 0, null);
    }

    @Test
    public void slashedSeedMatchesOnFullAndPrunedAnchors() throws Exception {
        Block slashing = slashingBlock(genesis, seed);
        store.put(slashing);
        store.updateBlockEvaluationChainlength(slashing.getHash(), 2L);
        store.updateBlockEvaluationConfirmed(slashing.getHash(), true);
        long anchorCl = 4L * slots;
        Block anchor = beacon(genesis, genesis.getHash(), anchorCl, List.of(slashing.getHash()));
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), anchorCl);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);
        BranchFactTestSupport.recordConfirmed(anchor, List.of(slashing), store);
        StakeService.recordSlashConfirmedAt(seed.getPubKey(), anchorCl - 1, anchor.getHash(),
                Sha256Hash.of(seed.getPubKey()), store);

        assertParity(anchor, 4L, 0, null);
    }

    @Test
    public void leakedSeedMatchesOnFullAndPrunedAnchors() throws Exception {
        Block boundary = beacon(genesis, genesis.getHash(), 20L, List.of());
        store.put(boundary);
        store.updateBlockEvaluationChainlength(boundary.getHash(), 20L);
        store.updateBlockEvaluationConfirmed(boundary.getHash(), true);
        BranchFactTestSupport.recordConfirmed(boundary, List.of(), store);

        long anchorCl = 4L * slots;
        Block anchor = beacon(boundary, boundary.getHash(), anchorCl, List.of());
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), anchorCl);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);
        BranchFactTestSupport.recordConfirmed(anchor, List.of(), store);

        store.savePosState(CasperService.LEAK_SERVICE, "leakb_2",
                boundary.getHash().getBytes());
        store.savePosState(CasperService.LEAK_SERVICE,
                "delta_2_" + Utils.HEX.encode(seed.getPubKey()),
                ("v2:" + seedAmount + ":0:" + seedAmount)
                        .getBytes(StandardCharsets.UTF_8));

        // A seed leaked to zero effective balance is dropped from the active
        // set (the shared cap keeps only positive weights), so both nodes must
        // expose no active seed.
        assertParity(anchor, 4L, 0, null);
    }

    private void assertParity(Block anchor, long epoch, int expectedSize,
            BigInteger expectedSeedAmount) throws Exception {
        List<StakeRecord> full = store.getActiveStakeDepositsOnAncestryAtPosition(
                epoch, anchor.getHash(), -1L);
        List<StakeRecord> fullActive = positiveWeight(full);
        assertEquals(expectedSize, fullActive.size(), "full node active seed set");
        if (expectedSeedAmount != null) {
            assertEquals(0, seedAmount(full).compareTo(expectedSeedAmount),
                    "full node seed weight");
        }

        assertTrue(store.pruneBlockBytes(1, 1000) > 0,
                "precondition: the confirmed anchor beacon bytes were pruned");
        assertTrue(store.isBlockPruned(anchor.getHash()),
                "precondition: the anchor block is provably pruned");

        BlockStoreInterface pruned = AncestryFold.branchDerivedActiveStore(store, List.of(), slots);
        List<StakeRecord> prunedRows = pruned.getActiveStakeDepositsOnAncestry(epoch, anchor.getHash());
        List<StakeRecord> prunedActive = positiveWeight(prunedRows);
        assertEquals(expectedSize, prunedActive.size(), "pruned node active seed set");
        if (expectedSeedAmount != null) {
            assertEquals(0, seedAmount(prunedRows).compareTo(expectedSeedAmount),
                    "pruned node seed weight");
        }
    }

    /** F2: a zero-effective-balance row is not an active validator. */
    private static List<StakeRecord> positiveWeight(List<StakeRecord> rows) {
        return rows.stream()
                .filter(r -> r != null
                        && net.bigtai.core.StakeWeights.effectiveBalance(r).signum() > 0)
                .toList();
    }

    private BigInteger seedAmount(List<StakeRecord> rows) {
        String wanted = Utils.HEX.encode(seed.getPubKey());
        for (StakeRecord row : rows) {
            if (row != null && row.getPubkey() != null
                    && wanted.equals(Utils.HEX.encode(row.getPubkey()))) {
                return row.getAmount() == null ? BigInteger.ZERO : row.getAmount();
            }
        }
        throw new AssertionError("seed is missing from the active set");
    }

    private Block exitBlock(Block parent, byte[] pubkey) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(pubkey) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block slashingBlock(Block parent, PQKey key) throws Exception {
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(1L);
        a.setEpoch(0L);
        a.setSourceEpoch(0L);
        a.setTargetEpoch(1L);
        a.setBeaconBlockHash(Sha256Hash.of("slash-head".getBytes()));
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                Map.of("attestation1", a, "attestation2", a)));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            List<Sha256Hash> refs) throws Exception {
        Block block = BranchFactTestSupport.beacon(params, parent, prevReward, chainlength, refs);
        return block;
    }

}
