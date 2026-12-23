package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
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

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * Review 2026-12-22: consensus-visible verdicts must derive confirmation from
 * the canonical chain, never from node-local mutable confirmation flags
 * (txreward.confirmed / block evaluation). Read failures defer; pruned marker
 * bodies retain their canonical position.
 */
public class CanonicalConfirmationConsensusDbTest {

    private static final String DB = "bigtangle_canonical_confirmation";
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
            return;
        }
        params = new TestParams();
        genesis = UtilGeneseBlock.createGenesis(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        CasperService.useAttestationPolicy(params);
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void descendsFromIgnoresAStaleLocalConfirmedFlag() throws Exception {
        Block anchor = beacon(genesis, 1L, 5L, 1);
        Block other = beacon(genesis, 1L, 6L, 2);
        Block cursor = beacon(other, 2L, 7L, 3);
        putReward(anchor, genesis.getHash(), 1L, false);
        putReward(other, genesis.getHash(), 1L, true);
        putReward(cursor, other.getHash(), 2L, true);

        // Node-local stale flag: the losing sibling claims to be confirmed via
        // txreward.confirmed, while the canonical height-1 row is `other`.
        BlockStoreInterface stale = intercept(store, (name, args) -> {
            if ("getRewardConfirmed".equals(name) && anchor.getHash().equals(args[0])) {
                return true;
            }
            return DELEGATE;
        });
        assertFalse(CasperService.descendsFrom(cursor.getHash(), anchor.getHash(), stale),
                "a stale local confirmed flag must not make a sibling branch descend from the anchor");
    }

    @Test
    public void descendsFromDefersWhenCanonicalConfirmationIsUnreadable() throws Exception {
        Block anchor = beacon(genesis, 1L, 5L, 1);
        Block other = beacon(genesis, 1L, 6L, 2);
        Block cursor = beacon(other, 2L, 7L, 3);
        putReward(anchor, genesis.getHash(), 1L, false);
        putReward(other, genesis.getHash(), 1L, true);
        putReward(cursor, other.getHash(), 2L, true);

        BlockStoreInterface failing = intercept(store, (name, args) -> {
            if ("getRewardConfirmedAtHeight".equals(name)) {
                throw new BlockStoreException("injected canonical read failure");
            }
            return DELEGATE;
        });
        assertThrows(TransientCheckException.class,
                () -> CasperService.descendsFrom(cursor.getHash(), anchor.getHash(), failing),
                "an unreadable canonical confirmation must defer, not answer false");
    }

    @Test
    public void prunedConfirmedMarkerIsStillRecognizedByTheSlotGate() throws Exception {
        Block marker = beacon(genesis, 6L, 10L, 50);
        putReward(marker, genesis.getHash(), 6L, true);
        store.pruneBlockBytes(1L, 10L);
        assertNull(store.get(marker.getHash()), "precondition: marker body is pruned");
        assertTrue(store.isBlockPruned(marker.getHash()));

        Block candidate = beacon(genesis, 6L, 10L, 51);
        store.put(candidate);
        store.updateBlockEvaluationChainlength(candidate.getHash(), 6L);
        store.savePosState("slotmap", "beacon_10", marker.getHash().getBytes());

        ServiceVerifyReward verifier = new ServiceVerifyReward(
                new ServerConfiguration(), params, null, Json.jsonmapper());
        Method gate = ServiceVerifyReward.class.getDeclaredMethod(
                "sameSlotGateEntry", Block.class, BlockStoreInterface.class);
        gate.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> gate.invoke(verifier, candidate, store));
        assertEquals(VerificationExceptionType.MISSING_DEPENDENCY, VerificationExceptionType.of(thrown.getCause()),
                "a pruned canonically confirmed marker must defer, not be misread as unconfirmed: "
                        + thrown.getCause());
    }

    @Test
    public void unwindKeepsATransitionConfirmedByCanonicalProvenanceWhenTheLocalFlagIsStale()
            throws Exception {
        Block beacon = beacon(genesis, 1L, 32L, 1);
        putReward(beacon, genesis.getHash(), 1L, true);

        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(genesis, key);
        store.put(stake);
        store.updateBlockEvaluationChainlength(stake.getHash(), 1L);
        store.updateBlockEvaluationConfirmedBatch(List.of(stake.getHash()), List.of(1L),
                List.of(beacon.getHash()));
        // Simulate a stale/cleared node-local evaluation flag while the durable
        // confirming beacon and canonical reward row still confirm the STAKE.
        store.updateBlockEvaluationConfirmed(stake.getHash(), false);

        store.savePosState(PosTransitionService.SERVICE, PosTransitionService.key(stake),
                new byte[] { 1 });
        StakeService stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        BlockWrap wrap = new BlockWrap(stake, store.getBlockEvaluationsByhashs(stake.getHash()), params);

        PosTransitionService.applyUnconfirmed(stakeService, null, List.of(wrap),
                params.getSlotsPerEpoch(), store);

        assertNotNull(store.getPosState(PosTransitionService.SERVICE, PosTransitionService.key(stake)),
                "a transition still confirmed by a canonical beacon must keep its applied marker");
    }

    @Test
    public void leakRevertDefersWhenAnotherOwnerConfirmationIsUnreadable() throws Exception {
        long epoch = 1L;
        Block boundary = beacon(genesis, 1L, 1L, 11);
        Block sibling = beacon(genesis, 1L, 2L, 12);
        store.put(boundary);
        store.put(sibling);
        store.updateBlockEvaluationChainlength(boundary.getHash(), 1L);
        store.updateBlockEvaluationChainlength(sibling.getHash(), 1L);
        store.savePosState(CasperService.LEAK_SERVICE, "owner_" + boundary.getHashAsString(),
                String.valueOf(epoch).getBytes(StandardCharsets.UTF_8));
        store.savePosState(CasperService.LEAK_SERVICE, "owner_" + sibling.getHashAsString(),
                String.valueOf(epoch).getBytes(StandardCharsets.UTF_8));
        store.savePosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch, new byte[] { 1 });
        store.savePosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_aa",
                "1".getBytes(StandardCharsets.UTF_8));

        BlockStoreInterface unreadableSibling = intercept(store, (name, args) -> {
            if ("getBlockEvaluationsByhashs".equals(name)
                    && sibling.getHash().equals(args[0])) {
                throw new BlockStoreException("injected evaluation read failure");
            }
            if ("getRewardConfirmedAtHeight".equals(name)
                    && Long.valueOf(1L).equals(args[0])) {
                throw new BlockStoreException("injected canonical read failure");
            }
            return DELEGATE;
        });
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, unreadableSibling),
                "an unreadable sibling-owner confirmation must defer the leak revert");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch),
                "the applied marker survives a deferred revert");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "owner_" + boundary.getHashAsString()),
                "the owner marker survives a deferred revert");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_aa"),
                "delta rows survive a deferred revert");
    }

    private void putReward(Block block, Sha256Hash prev, long chainlength, boolean confirmed)
            throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationSolid(block.getHash(), 0L);
        store.insertReward(block.getHash(), prev, chainlength);
        if (confirmed) {
            store.updateRewardConfirmed(block.getHash(), true);
            store.updateBlockEvaluationConfirmed(block.getHash(), true);
        }
    }

    private Block beacon(Block prev, long chainlength, long slot, int salt) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), salt, prev.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private Block stakeBlock(Block parent, PQKey key) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(1);
        block.setTime(1_700_100_000L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = key.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = key.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0);
            byte[] randaoCommitment = RandaoService.proposerCommitment(key);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), key);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private interface Interceptor {
        Object intercept(String method, Object[] args) throws Throwable;
    }

    private static final Object DELEGATE = new Object();

    private static BlockStoreInterface intercept(BlockStoreInterface delegate, Interceptor interceptor) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                CanonicalConfirmationConsensusDbTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    Object override = interceptor.intercept(method.getName(), args);
                    if (override != DELEGATE) {
                        return override;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** Small local mapping so the assertion is readable without importing all exception types. */
    private enum VerificationExceptionType {
        MISSING_DEPENDENCY, FORK_CHOICE_LOSS, OTHER;

        static VerificationExceptionType of(Throwable t) {
            if (t instanceof net.bigtai.exception.VerificationException.MissingDependencyException) {
                return MISSING_DEPENDENCY;
            }
            if (t instanceof net.bigtai.exception.VerificationException.ForkChoiceLossException) {
                return FORK_CHOICE_LOSS;
            }
            return OTHER;
        }
    }
}
