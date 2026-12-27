package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.CasperService;

/**
 * H3 two-store convergence: two independent PostgreSQL stores apply the SAME
 * value-real inactivity leak. The bond set, the bonded UTXOs (burned originals
 * and the reduced replacement) and the stake row must be byte-identical, and a
 * revert must converge on the identical pre-leak state on both.
 *
 * <p>Skipped when no PostgreSQL is reachable (same convention as
 * {@link WithdrawalChurnConvergenceDbTest}).
 */
public class ValueRealLeakDigestDbTest {

    private static final String DB_X = "bigtangle_leak_value_x";
    private static final String DB_Y = "bigtangle_leak_value_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long EPOCH = 10;
    private static final BigInteger BOND = net.bigtai.core.StakeWeights.MIN_STAKE
            .multiply(BigInteger.TEN);

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private CasperService casperX;
    private CasperService casperY;
    private byte[] pubkey;
    private Sha256Hash bondBlock;
    private Sha256Hash bondTx;
    private Block boundaryX;
    private Block boundaryY;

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
        storeX = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        pubkey = PQKey.createNew().getPubKey();
        casperX = newCasper();
        casperY = newCasper();

        boundaryX = populate(storeX);
        boundaryY = populate(storeY);
        assertEquals(boundaryX.getHash(), boundaryY.getHash(),
                "both stores start from the same chain");
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void twoStoresApplyingTheSameLeakProduceIdenticalBondAndStakeRows() throws Exception {
        BigInteger before = storeX.getStakeDeposit(pubkey).getAmount();

        casperX.applyInactivityLeak(EPOCH, boundaryX, storeX);
        casperY.applyInactivityLeak(EPOCH, boundaryY, storeY);

        String digestX = digest(storeX, boundaryX);
        String digestY = digest(storeY, boundaryY);
        assertEquals(digestX, digestY,
                "two stores applying the same leak must hold identical bond/UTXO/stake rows");
        assertTrue(storeX.getStakeDeposit(pubkey).getAmount().compareTo(before) < 0,
                "the leak reduced the recorded weight");

        // Value conservation on each store: burned - re-bonded == weight removed.
        UTXO burned = storeX.getTransactionOutput(bondBlock, bondTx, 0);
        assertNotNull(burned);
        assertTrue(burned.isSpent() && Sha256Hash.ZERO_HASH.equals(burned.getSpenderBlockHash()),
                "the pre-leak bond is burned with the C1 marker");
        StakeBond replacement = storeX.getStakeBonds(pubkey).get(0);
        UTXO minted = storeX.getTransactionOutput(replacement.getBlockHash(),
                replacement.getTxHash(), replacement.getOutputIndex());
        assertNotNull(minted);
        BigInteger removed = before.subtract(storeX.getStakeDeposit(pubkey).getAmount());
        assertEquals(0, BOND.subtract(minted.getValue().getValue()).compareTo(removed),
                "burned - minted equals the weight removed (no value created)");
        assertEquals(minted.getValue().getValue(), storeX.getStakeDeposit(pubkey).getAmount(),
                "recorded stake weight and bonded value agree at exit");

        // H12/N4: the ancestry-derived election weight must read the REDUCED
        // replacement bond, not fall back to the original deposit output.
        java.util.List<StakeRecord> election = storeX.getActiveStakeDepositsOnAncestry(
                EPOCH + 1, boundaryX.getHash());
        assertEquals(1, election.size(), "the leaked validator is still electable");
        assertEquals(minted.getValue().getValue(), election.get(0).getAmount(),
                "the ancestry-derived weight equals the reduced bonded value");

        casperX.revertInactivityLeak(boundaryX, storeX);
        casperY.revertInactivityLeak(boundaryY, storeY);
        assertEquals(digest(storeX, boundaryX), digest(storeY, boundaryY),
                "the revert converges on the same pre-leak state on both stores");
        assertEquals(before, storeX.getStakeDeposit(pubkey).getAmount(),
                "the revert restores the exact pre-leak weight");
        assertEquals(BOND, sumBonds(storeX), "the revert restores the original bonded value");
    }

    private BigInteger sumBonds(PostgreSQLFullBlockStore store) throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (StakeBond bond : store.getStakeBonds(pubkey)) {
            sum = sum.add(bond.getAmount());
        }
        return sum;
    }

    /** Every row the leak writes, in a deterministic textual form. */
    private String digest(PostgreSQLFullBlockStore store, Block boundary) throws Exception {
        StringBuilder sb = new StringBuilder();
        StakeRecord deposit = store.getStakeDeposit(pubkey);
        sb.append("stake|").append(deposit.getAmount())
                .append('|').append(deposit.getBlockHash())
                .append('|').append(deposit.getTxHash())
                .append('|').append(deposit.getActivatedEpoch()).append('\n');
        for (StakeBond bond : store.getStakeBonds(pubkey)) {
            sb.append("bond|").append(bond.getBlockHash()).append('|').append(bond.getTxHash())
                    .append('|').append(bond.getOutputIndex()).append('|')
                    .append(bond.getAmount()).append('|').append(bond.getActivatedEpoch())
                    .append('\n');
            UTXO out = store.getTransactionOutput(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex());
            sb.append("out|").append(describe(out)).append('\n');
        }
        sb.append("burned|").append(describe(store.getTransactionOutput(bondBlock, bondTx, 0)))
                .append('\n');
        for (String key : new String[] { "applied_epoch_" + EPOCH, "delta_" + EPOCH + "_"
                + Utils.HEX.encode(pubkey) }) {
            byte[] value = store.getPosState(CasperService.LEAK_SERVICE, key);
            sb.append("leak|").append(key).append('|')
                    .append(value == null ? "-" : new String(value,
                            java.nio.charset.StandardCharsets.UTF_8))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String describe(UTXO out) {
        if (out == null) {
            return "-";
        }
        return out.getBlockHash() + "|" + out.getTxHash() + "|" + out.getIndex() + "|"
                + out.getValue().getValue() + "|" + out.getAddress() + "|"
                + (out.getScript() == null ? "-" : Utils.HEX.encode(out.getScript().getProgram()))
                + "|" + out.isSpent() + "|" + out.getSpenderBlockHash() + "|" + out.isConfirmed();
    }

    private CasperService newCasper() throws Exception {
        CasperService casper = new CasperService();
        Field f = CasperService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(casper, params);
        return casper;
    }

    /** The same chain + bonds in one store; returns the leak boundary. */
    private Block populate(PostgreSQLFullBlockStore store) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);

        // A REAL STAKE block referenced by the boundary's RewardInfo.blocks, so
        // the ancestry-derived election read (H12/N4) can place the bond on the
        // branch. Its parent is genesis, so its activation is epoch 0.
        net.bigtai.core.Address owner = net.bigtai.core.Address.fromHash160(params,
                Utils.sha256hash160(pubkey));
        Block stakeBlock = Block.createBlock(params, genesis, genesis);
        // Deterministic test fixture: createBlock() stamps the wall clock, so
        // two populate() calls that straddle a second boundary would otherwise
        // produce different boundaries and fail the two-store premise.
        stakeBlock.setTime(1532896110L);
        stakeBlock.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction stakeTx = new Transaction(params);
        stakeTx.addOutput(new Coin(BOND, NetworkParameters.BIGT_AI_TOKENID), owner);
        stakeBlock.addTransaction(stakeTx);
        store.put(stakeBlock);
        store.updateBlockEvaluationConfirmed(stakeBlock.getHash(), true);
        bondBlock = stakeBlock.getHash();
        bondTx = stakeTx.getHash();

        Block boundary = Block.createBlock(params, genesis, genesis);
        boundary.setTime(1532896111L);
        boundary.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength((EPOCH + 1) * params.getSlotsPerEpoch());
        ri.setPrevRewardHash(genesis.getHash());
        ri.setBlocks(new java.util.HashSet<>(java.util.List.of(stakeBlock.getHash())));
        rtx.setData(ri.toByteArray());
        boundary.addTransaction(rtx);
        store.put(boundary);
        BranchFactTestSupport.materializeSummary(boundary, store);
        store.updateBlockEvaluationConfirmed(boundary.getHash(), true);

        StakeRecord deposit = new StakeRecord(pubkey, BOND, null);
        deposit.setActivatedEpoch(0);
        store.saveStakeDeposit(deposit);
        store.saveStakeBond(new StakeBond(bondBlock, bondTx, 0, pubkey, BOND, 0));
        store.updateStakeDepositAmount(pubkey, BOND.longValue(), bondBlock, bondTx, 0);

        UTXO bond = new UTXO();
        bond.setBlockHash(bondBlock);
        bond.setHash(bondTx);
        bond.setIndex(0);
        bond.setValue(new Coin(BOND, NetworkParameters.BIGT_AI_TOKENID));
        bond.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        byte[] script = ScriptBuilder.createOutputScript(
                net.bigtai.core.PQKey.fromPublicOnly(pubkey)).getProgram();
        bond.setScript(new Script(script));
        bond.setAddress(owner.toBase58());
        bond.setCoinbase(true);
        bond.setConfirmed(true);
        bond.setSpent(false);
        store.addUnspentTransactionOutput(java.util.List.of(bond));
        return boundary;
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
}
