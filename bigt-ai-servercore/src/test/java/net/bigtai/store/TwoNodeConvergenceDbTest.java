package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * Two-node convergence for the confirm-time PoS transitions.
 *
 * <p>
 * The plan's phase-0 definition of done asks for two nodes against two schemas
 * that end byte-identical. This test is the store-level form of that: two
 * INDEPENDENT PostgreSQL schemas, two stores, and the same blocks applied in
 * different arrival orders through the same service code, compared after every
 * stage. It covers exactly what the new code makes order-sensitive: the bond
 * SET (C6), the applying-container choice (C5), the slash ledger, and the
 * revert halves.
 *
 * <p>
 * Deliberately not a second Spring context: the PoS services take the store as a
 * parameter, so one service instance driving two stores is the same code path
 * without the harness weight. The block set is identical by construction (same
 * objects), so a digest difference can only come from the store logic.
 *
 * <p>
 * Skipped when no PostgreSQL is reachable (same convention as
 * {@link AdditiveSchemaMigrationDbTest}).
 */
public class TwoNodeConvergenceDbTest {

    private static final String DB_X = "bigtangle_conv_node_x";
    private static final String DB_Y = "bigtangle_conv_node_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    /** First deposit: an epoch early enough that the deposit is ACTIVE by the slashing epoch. */
    private static final long DEPOSIT_BEACON_CHAINLENGTH = 64;
    /** Slashing position: 20 epochs later, so the activation delay has elapsed. */
    private static final long SLASH_BEACON_CHAINLENGTH = 640;

    private NetworkParameters params;
    private Connection connX;
    private Connection connY;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;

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
            } catch (SQLException e) {
                // best effort
            }
        }
        connX = DriverManager.getConnection(base + DB_X, USER, PASSWORD);
        connY = DriverManager.getConnection(base + DB_Y, USER, PASSWORD);
        params = TestParams.get();
        storeX = new PostgreSQLFullBlockStore(params, connX);
        storeY = new PostgreSQLFullBlockStore(params, connY);
        storeX.create();
        storeY.create();
        stakeService = newStakeService();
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

    /**
     * The whole point: the same blocks, two arrival orders, identical state after
     * every stage — including the two reverts, where the order of the unwinds is
     * reversed relative to the applies.
     */
    @Test
    public void twoSchemasConvergeUnderDifferentApplicationOrders() throws Exception {

        // ---- The shared block set. Built once: both nodes see the same bytes.
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();
        Block deposit = stakeBlock(genesis, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);
        Block topUp = stakeBlock(genesis, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 11);
        Block depositBeacon = beacon(genesis, DEPOSIT_BEACON_CHAINLENGTH,
                java.util.Set.of(deposit.getHash(), topUp.getHash()));
        AttestationData a1 = signedAttestation(validator, "head-a");
        AttestationData a2 = signedAttestation(validator, "head-b");
        Block slashing = slashingBlock(depositBeacon, a1, a2, 20);
        Block slashBeacon = beacon(depositBeacon, SLASH_BEACON_CHAINLENGTH,
                java.util.Set.of(slashing.getHash()));

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            seed(store, genesis, depositBeacon, slashBeacon, deposit, topUp, slashing);
            net.bigtai.server.service.BranchFactTestSupport.recordConfirmed(depositBeacon,
                    List.of(deposit, topUp), store);
            net.bigtai.server.service.BranchFactTestSupport.recordConfirmed(slashBeacon,
                    List.of(slashing), store);
        }
        assertEquals(fingerprint(storeX), fingerprint(storeY), "precondition: identical starting state");

        // ---- Node X: deposit, then top-up, then slash (chainlength order).
        stakeService.applyStakeBlock(deposit, storeX);
        stakeService.applyStakeBlock(topUp, storeX);
        // ---- Node Y: the TOP-UP arrives first (it was gossiped ahead), then the
        // original deposit, then the slash. Chainlength order is respected per
        // block; only the arrival order differs.
        stakeService.applyStakeBlock(topUp, storeY);
        stakeService.applyStakeBlock(deposit, storeY);

        assertEquals(fingerprint(storeX), fingerprint(storeY),
                "C6: the bond set and aggregate must not depend on arrival order");
        StakeRecord yStake = storeY.getStakeDeposit(validator.getPubKey());
        assertNotNull(yStake);
        assertEquals(deposit.getHash(), yStake.getBlockHash(),
                "the aggregate identity is the EARLIEST bond on both orders");
        assertEquals(2, storeY.getStakeBonds(validator.getPubKey()).size());

        // ---- Slash on both (same block, same confirming epoch).
        long slashPosition = SLASH_BEACON_CHAINLENGTH - 1;
        long slashEpoch = slashPosition / params.getSlotsPerEpoch();
        stakeService.applySlashingBlockDeferred(slashing, storeX, slashPosition, slashBeacon.getHash());
        stakeService.applySlashingBlockDeferred(slashing, storeY, slashPosition, slashBeacon.getHash());
        stakeService.applySlashingConfirmed(slashing, slashEpoch, storeX,
                slashBeacon.getHash(), slashPosition);
        stakeService.applySlashingConfirmed(slashing, slashEpoch, storeY,
                slashBeacon.getHash(), slashPosition);

        assertTrue(storeX.getStakeDeposit(validator.getPubKey()).isSlashed());
        assertEquals(fingerprint(storeX), fingerprint(storeY),
                "C5: the slashed state, ledger and mints must agree");

        // ---- Reverts, in the reverse order, on both nodes.
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.updateBlockEvaluationConfirmed(slashing.getHash(), false);
            store.updateBlockEvaluationConfirmed(slashBeacon.getHash(), false);
            store.updateRewardConfirmed(slashBeacon.getHash(), false);
            StakeService.clearBranchEffectFactsForBeacon(slashBeacon.getHash(), store);
            stakeService.revertSlashingBlock(slashing, store);
        }
        assertEquals(fingerprint(storeX), fingerprint(storeY), "reverting the slash must converge");
        assertFalse(storeX.getStakeDeposit(validator.getPubKey()).isSlashed());

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.updateBlockEvaluationConfirmed(topUp.getHash(), false);
            stakeService.revertStakeBlock(topUp, store);
        }
        assertEquals(fingerprint(storeX), fingerprint(storeY), "reverting the top-up must converge");
        assertEquals(0, storeX.getStakeDeposit(validator.getPubKey()).getAmount()
                .compareTo(StakeService.MIN_STAKE), "only the original bond is left");
        assertTrue(storeX.getStakeDeposit(validator.getPubKey()).getActivatedEpoch() >= 0,
                "the validator is still bonded by the original deposit");

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.updateBlockEvaluationConfirmed(deposit.getHash(), false);
            stakeService.revertStakeBlock(deposit, store);
        }
        assertEquals(fingerprint(storeX), fingerprint(storeY), "reverting the last bond must converge");
        assertNull(storeX.getStakeDeposit(validator.getPubKey()),
                "C3: reverting the last bond removes the reverted deposit instead of leaving a "
                        + "released row with stale credentials");
    }

    /**
     * C3 (2026-12-09 review): S1 confirm -> unconfirm -> S2 must leave the same
     * stake row as a node that only ever saw S2. Before the fix the unconfirm
     * left a released row carrying S1's credentials, and the H6 credential
     * guard then silently dropped S2 on that node only.
     */
    @Test
    public void revertedStakeDoesNotPoisonALaterDepositWithNewCredentials() throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, DEPOSIT_BEACON_CHAINLENGTH);
        PQKey validator = PQKey.createNew();
        byte[] oldCreds = Sha256Hash.of("c3-old-creds".getBytes()).getBytes();
        byte[] newCreds = Sha256Hash.of("c3-new-creds".getBytes()).getBytes();
        Block s1 = stakeBlockWithCreds(beacon, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10, oldCreds);
        Block s2 = stakeBlockWithCreds(beacon, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 11, newCreds);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            seed(store, genesis, beacon, s1, s2);
        }

        // X saw the losing branch and reorged it away, then saw S2.
        stakeService.applyStakeBlock(s1, storeX);
        stakeService.revertStakeBlock(s1, storeX);
        assertNull(storeX.getStakeDeposit(validator.getPubKey()),
                "the reverted deposit must not leave a released row behind");
        stakeService.applyStakeBlock(s2, storeX);

        // Y never saw S1.
        stakeService.applyStakeBlock(s2, storeY);

        StakeRecord x = storeX.getStakeDeposit(validator.getPubKey());
        StakeRecord y = storeY.getStakeDeposit(validator.getPubKey());
        assertNotNull(x);
        assertNotNull(y);
        assertArrayEquals(y.getWithdrawalCredentials(), x.getWithdrawalCredentials(),
                "the later deposit's credentials must apply on both nodes");
        assertEquals(0, x.getAmount().compareTo(y.getAmount()));
        assertEquals(y.getActivatedEpoch(), x.getActivatedEpoch());
        assertEquals(y.getBlockHash(), x.getBlockHash());
        assertEquals(y.getTxHash(), x.getTxHash());
        assertEquals(fingerprint(storeX), fingerprint(storeY),
                "the two branch histories must converge on the same stake state");

        long spe = params.getSlotsPerEpoch();
        for (long spendingEpoch : new long[] { 4, 8, 20 }) {
            assertEquals(
                    StakeService.isGuardedBondOutputAtPosition(s1.getHash(),
                            s1.getTransactions().get(0).getHash(), 0, storeX, spe, spendingEpoch),
                    StakeService.isGuardedBondOutputAtPosition(s1.getHash(),
                            s1.getTransactions().get(0).getHash(), 0, storeY, spe, spendingEpoch),
                    "the spend verdict for S1's output must not depend on the branch history");
        }
    }

    /**
     * H6 (2026-12-09 review): re-staking a slashed key locks the new bond
     * forever (the slash state never clears) and lets old evidence be replayed
     * against it. The key is retired instead.
     */
    @Test
    public void aSlashedKeyCannotRestake() throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, DEPOSIT_BEACON_CHAINLENGTH);
        PQKey key = PQKey.createNew();
        Block s1 = stakeBlock(beacon, key, net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);
        Block s2 = stakeBlock(beacon, key, net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 11);
        seed(storeX, genesis, beacon, s1, s2);
        stakeService.applyStakeBlock(s1, storeX);
        storeX.updateStakeSlashing(key.getPubKey(), 5L);

        stakeService.applyStakeBlock(s2, storeX);

        assertEquals(1, storeX.getStakeBonds(key.getPubKey()).size(),
                "H6: a slashed key must not add a new bond");
        assertEquals(0, storeX.getStakeDeposit(key.getPubKey()).getAmount()
                .compareTo(StakeService.MIN_STAKE), "the aggregate must not grow");
    }

    /** H6: an exited key is retired for the same reason. */
    @Test
    public void anExitedKeyCannotRestake() throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, DEPOSIT_BEACON_CHAINLENGTH);
        PQKey key = PQKey.createNew();
        Block s1 = stakeBlock(beacon, key, net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);
        Block s2 = stakeBlock(beacon, key, net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 11);
        seed(storeX, genesis, beacon, s1, s2);
        stakeService.applyStakeBlock(s1, storeX);
        storeX.updateStakeExit(key.getPubKey(), 5L);

        stakeService.applyStakeBlock(s2, storeX);

        assertEquals(1, storeX.getStakeBonds(key.getPubKey()).size(),
                "H6: an exited key must not add a new bond");
    }

    // ---- digest ----------------------------------------------------------

    /**
     * Everything the two nodes must agree on: the stake aggregate, the bond set,
     * the two slash ledgers, and every output row these blocks touched (spend
     * flags and spenders included).
     */
    /** Short, stable summary of {@link #digest} so a failure is readable. */
    private String fingerprint(PostgreSQLFullBlockStore store) throws Exception {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(digest(store).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return Utils.HEX.encode(d);
    }

    private String digest(PostgreSQLFullBlockStore store) throws Exception {
        List<String> lines = new ArrayList<>();

        try (PreparedStatement s = store.getConnection().prepareStatement(
                "SELECT pubkey, amount, activated_epoch, slashed, exiting, withdrawable_epoch, refund_lock, " + "blockhash, txhash "
                        + "FROM stake_deposits ORDER BY pubkey");
                ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                lines.add("stake:" + Utils.HEX.encode(rs.getBytes("pubkey"))
                        + ":" + rs.getLong("amount")
                        + ":" + rs.getLong("activated_epoch")
                        + ":" + rs.getBoolean("slashed")
                        + ":" + rs.getBoolean("exiting")
                        + ":" + rs.getLong("withdrawable_epoch")
                        + ":" + rs.getBoolean("refund_lock")
                        + ":" + hexOrNull(rs.getBytes("blockhash"))
                        + ":" + hexOrNull(rs.getBytes("txhash")));
            }
        }
        try (PreparedStatement s = store.getConnection().prepareStatement(
                "SELECT blockhash, txhash, outputindex, pubkey, amount, activated_epoch FROM stake_bonds");
                ResultSet rs = s.executeQuery()) {
            List<String> bonds = new ArrayList<>();
            while (rs.next()) {
                bonds.add("bond:" + Utils.HEX.encode(rs.getBytes("blockhash"))
                        + ":" + Utils.HEX.encode(rs.getBytes("txhash"))
                        + ":" + rs.getLong("outputindex")
                        + ":" + Utils.HEX.encode(rs.getBytes("pubkey"))
                        + ":" + rs.getLong("amount")
                        + ":" + rs.getLong("activated_epoch"));
            }
            Collections.sort(bonds);
            lines.addAll(bonds);
        }
        for (String service : new String[] { "posslash", "posslash_ev" }) {
            java.util.Map<String, byte[]> rows = store.getPosStateByService(service);
            List<String> keys = new ArrayList<>(rows.keySet());
            Collections.sort(keys);
            for (String key : keys) {
                lines.add(service + ":" + key + "=" + Utils.HEX.encode(rows.get(key)));
            }
        }
        try (PreparedStatement s = store.getConnection().prepareStatement(
                "SELECT hash, outputindex, blockhash, spent, spenderblockhash FROM outputs "
                        + "ORDER BY hash, outputindex, blockhash");
                ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                byte[] spender = rs.getBytes("spenderblockhash");
                lines.add("out:" + Utils.HEX.encode(rs.getBytes("hash"))
                        + ":" + rs.getLong("outputindex")
                        + ":" + Utils.HEX.encode(rs.getBytes("blockhash"))
                        + ":" + rs.getBoolean("spent")
                        + ":" + (spender == null ? "-" : Utils.HEX.encode(spender)));
            }
        }
        Collections.sort(lines);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    // ---- fixtures --------------------------------------------------------

    private void seed(PostgreSQLFullBlockStore store, Block... blocks) throws Exception {
        for (Block block : blocks) {
            store.put(block);
            store.updateBlockEvaluationConfirmed(block.getHash(), true);
            store.updateBlockEvaluationChainlength(block.getHash(), block.getHeight());
            store.updateBlockEvaluationSolid(block.getHash(), 0);
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                store.insertReward(block.getHash(), block.getHash(), 0L);
                store.updateRewardConfirmed(block.getHash(), true);
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    && !block.getTransactions().isEmpty()) {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
                store.insertReward(block.getHash(), ri.getPrevRewardHash(), ri.getChainlength());
                store.updateRewardConfirmed(block.getHash(), true);
            }
        }
    }

    /** A confirmed beacon carrying the RewardInfo the epoch derivations read. */
    private Block beacon(Block parent, long chainlength) throws Exception {
        return beacon(parent, chainlength, java.util.Set.of());
    }

    private Block beacon(Block parent, long chainlength, java.util.Set<Sha256Hash> refs) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long amount, long height) throws Exception {
        return stakeBlockWithCreds(parent, depositor, amount, height, depositor.getPubKeyHash());
    }

    private Block stakeBlockWithCreds(Block parent, PQKey depositor, long amount, long height, byte[] creds)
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
        tx.addOutput(new Coin(BigInteger.valueOf(amount), NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block slashingBlock(Block parent, AttestationData a1, AttestationData a2, long height)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData signedAttestation(PQKey key, String head) {
        long slots = params.getSlotsPerEpoch();
        long targetEpoch = 10L;
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), targetEpoch, slots));
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    /**
     * StakeService is a Spring bean with field injection; the transition methods
     * are store-parameterised, so one instance drives both nodes. Only the two
     * fields those paths read are required.
     */
    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        set(service, "networkParameters", params);
        // null is handled by isCorrelationSlashingActive (activation 0) and by
        // every other optional use; avoids depending on its constructor.
        set(service, "serverConfiguration", null);
        return service;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static String hexOrNull(byte[] value) {
        return value == null ? "-" : Utils.HEX.encode(value);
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
