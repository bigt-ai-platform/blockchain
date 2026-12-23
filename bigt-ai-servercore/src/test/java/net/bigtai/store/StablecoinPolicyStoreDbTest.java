package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Transaction;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;

/**
 * Store-level integration for the stablecoin policy's {@code userdata}
 * persistence and confirmed-only latest-policy lookup.
 *
 * <p>Runs against a scratch PostgreSQL database and is skipped when no local
 * PostgreSQL is reachable, like {@link OutputsIdempotencyDbTest}.</p>
 */
public class StablecoinPolicyStoreDbTest {

    private static final String SCRATCH_DB = "bigtangle_stablecoin_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private TestParams params;
    private int blockSeq;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base + "postgres");
        try (Statement s = maintenance.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } catch (SQLException e) {
            // leftovers from a previous run are acceptable
        }
        try {
            maintenance.close();
        } catch (SQLException e) {
            // best effort
        }
        Connection conn;
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
            return;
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
    public void latestConfirmedPolicyWinsAndUnconfirmedIsIgnored() throws Exception {
        String tokenid = Utils.HEX.encode(Sha256Hash.of("stablecoin-token".getBytes(StandardCharsets.UTF_8)).getBytes());

        Block v1Block = policyBlock();
        store.put(v1Block);
        confirmAtBeacon(v1Block, 1L);
        insertPolicyRow(tokenid, v1Block, policy(tokenid, 1, false));

        StablecoinPolicy latest = StablecoinPolicySupport.latestPolicy(store, tokenid, true);
        assertEquals(1, latest.getPolicyversion());

        Block v2Block = policyBlock();
        store.put(v2Block);
        confirmAtBeacon(v2Block, 2L);
        insertPolicyRow(tokenid, v2Block, policy(tokenid, 2, true));

        latest = StablecoinPolicySupport.latestPolicy(store, tokenid, true);
        assertEquals(2, latest.getPolicyversion());
        assertEquals(true, latest.isPaused());

        Block v3Block = policyBlock();
        store.put(v3Block);
        // deliberately NOT confirmed
        insertPolicyRow(tokenid, v3Block, policy(tokenid, 3, false));

        latest = StablecoinPolicySupport.latestPolicy(store, tokenid, true);
        assertEquals(2, latest.getPolicyversion(),
                "an unconfirmed policy must not be used for transfer enforcement");

        latest = StablecoinPolicySupport.latestPolicy(store, tokenid, false);
        assertEquals(3, latest.getPolicyversion(),
                "the all-policies view still reports the pending version");
    }

    @Test
    public void noPolicyReturnsNull() throws Exception {
        String tokenid = Utils.HEX.encode(Sha256Hash.of("no-policy".getBytes(StandardCharsets.UTF_8)).getBytes());
        assertNull(StablecoinPolicySupport.latestPolicy(store, tokenid, true));
    }

    private Block policyBlock() {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StablecoinPolicy.DATA_CLASS_NAME);
        // Unique payload so each policy block has a distinct hash.
        tx.setData(new byte[] { 1, (byte) ++blockSeq });
        block.addTransaction(tx);
        return block;
    }

    private void confirmAtBeacon(Block block, long chainlength) throws Exception {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(Sha256Hash.ZERO_HASH,
                new java.util.HashSet<>(List.of(block.getHash())), chainlength).toByteArray());
        beacon.addTransaction(tx);
        beacon.invalidateTransactionHashes();
        store.put(beacon);
        store.updateBlockEvaluationChainlength(beacon.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
        store.updateBlockEvaluationSolid(beacon.getHash(), 2L);
        store.insertReward(beacon.getHash(), Sha256Hash.ZERO_HASH, chainlength);
        store.updateRewardConfirmed(beacon.getHash(), true);
        store.updateBlockEvaluationConfirmedBatch(List.of(block.getHash()), List.of(chainlength),
                List.of(beacon.getHash()));
    }

    private void insertPolicyRow(String tokenid, Block block, StablecoinPolicy policy) throws Exception {
        UserData row = new UserData();
        row.setBlockhash(block.getHash());
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setData(policy.toByteArray());
        row.setPubKey(tokenid);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
        store.insertUserData(row);
    }

    private StablecoinPolicy policy(String tokenid, long version, boolean paused) {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(Sha256Hash.of(("token-" + version).getBytes(StandardCharsets.UTF_8)));
        policy.setPolicyversion(version);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setPaused(paused);
        policy.setEntries(List.of());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        return policy;
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open PostgreSQL at " + base + ": " + e.getMessage());
            return null;
        }
    }
}
