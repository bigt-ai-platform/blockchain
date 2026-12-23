package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlotService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F-5 (2026-12-23 review): lock down the beacon time-window boundaries.
 * Missing state defers explicitly; the first beacon after genesis is the only
 * beacon without a signed slot anchor; slot offsets 0/1/2 are bounded; local
 * clock configuration below/at/above the consensus maximum cannot move the
 * verdict.
 */
public class BeaconTimeWindowBoundaryDbTest {

    private static final String DB = "bigtangle_beacon_window_boundary";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private ServiceBaseCheck check;
    private Block genesis;
    private long savedInterval;
    private long savedSkew;
    private boolean clockSaved;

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
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        genesis = UtilGeneseBlock.createGenesis(params);
        genesis.setTime(1_700_000_000L);
        store.put(genesis);
        savedInterval = SlotService.configuredSlotIntervalMs();
        savedSkew = SlotService.configuredMaxClockSkewMs();
        clockSaved = true;
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (clockSaved) {
            setStatic("CONFIGURED_SLOT_INTERVAL_MS", savedInterval);
            setStatic("CONFIGURED_MAX_CLOCK_SKEW_MS", savedSkew);
        }
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void missingParentDefersExplicitlyInsteadOfFailingOpen() throws Exception {
        Block child = windowBeacon(Sha256Hash.of("missing-parent".getBytes()), 11L, 1_700_000_012L);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> windowValid(child));
        assertInstanceOf(TransientCheckException.class, thrown.getCause(),
                "a reward parent this node has not stored is missing chain state and must defer");
    }

    @Test
    public void onlyTheFirstBeaconAfterGenesisSkipsTheSignedSlotAnchor() throws Exception {
        Block first = windowBeacon(genesis.getHash(), 11L, 1_700_000_012L);
        assertTrue(windowValid(first), "genesis has no SlotData; the first beacon is the sole unchecked case");

        Block legacyParent = plainParentBeacon(genesis, 1L, 1_700_000_001L);
        store.put(legacyParent);
        Block child = windowBeacon(legacyParent.getHash(), 11L, 1_700_000_012L);
        assertFalse(windowValid(child),
                "a non-genesis parent without SlotData is not a valid unchecked anchor");
    }

    @Test
    public void slotOffsetsZeroOneAndTwoAreBounded() throws Exception {
        long parentTime = 1_700_000_000L;
        Block parent = windowBeacon(genesis.getHash(), 10L, parentTime);
        parent.setHeight(1);
        store.put(parent);
        long periodSeconds = params.getMaxSlotIntervalMs() / 1000L;
        long skewSeconds = params.getBeaconClockSkewMs() / 1000L;

        assertFalse(windowValid(windowBeacon(parent.getHash(), 10L, parentTime + periodSeconds)),
                "slot offset 0 is rejected");
        assertTrue(windowValid(windowBeacon(parent.getHash(), 11L, parentTime + periodSeconds)),
                "slot offset 1 at the consensus period is accepted");
        assertTrue(windowValid(windowBeacon(parent.getHash(), 11L,
                        parentTime + periodSeconds + skewSeconds)),
                "slot offset 1 at the upper skew boundary is accepted");
        assertFalse(windowValid(windowBeacon(parent.getHash(), 11L,
                        parentTime + periodSeconds + skewSeconds + 1L)),
                "slot offset 1 beyond the upper skew boundary is rejected");
        assertTrue(windowValid(windowBeacon(parent.getHash(), 12L,
                        parentTime + 2L * periodSeconds)),
                "slot offset 2 at two consensus periods is accepted");
        assertFalse(windowValid(windowBeacon(parent.getHash(), 12L,
                        parentTime + 2L * periodSeconds + skewSeconds + 1L)),
                "slot offset 2 beyond the upper skew boundary is rejected");
        assertFalse(windowValid(windowBeacon(parent.getHash(), 11L,
                        parentTime - skewSeconds - 1L)),
                "a time older than the lower skew boundary is rejected");
    }

    @Test
    public void localSlotConfigurationBelowAtAndAboveMaximumCannotMoveTheVerdict() throws Exception {
        long parentTime = 1_700_000_000L;
        Block parent = windowBeacon(genesis.getHash(), 10L, parentTime);
        parent.setHeight(1);
        store.put(parent);
        long maxPeriod = params.getMaxSlotIntervalMs();
        long skew = params.getBeaconClockSkewMs();
        long insideSeconds = parentTime + (maxPeriod + skew) / 1000L;
        long outsideSeconds = insideSeconds + 1L;
        Block inside = windowBeacon(parent.getHash(), 11L, insideSeconds);
        Block outside = windowBeacon(parent.getHash(), 11L, outsideSeconds);

        for (long localInterval : new long[] { 1_000L, maxPeriod, maxPeriod + 8_000L }) {
            setStatic("CONFIGURED_SLOT_INTERVAL_MS", localInterval);
            setStatic("CONFIGURED_MAX_CLOCK_SKEW_MS", localInterval);
            assertTrue(windowValid(inside),
                    "local interval " + localInterval + " must not tighten the consensus window");
            assertFalse(windowValid(outside),
                    "local interval " + localInterval + " must not widen the consensus window");
        }
    }

    @Test
    public void realBeaconSlotDataVerificationRejectsNonAnchorParentsAndDefersOnUnreadableParent()
            throws Exception {
        long parentTime = 1_700_000_000L;
        Block parent = windowBeacon(genesis.getHash(), 10L, parentTime);
        store.put(parent);
        long periodSeconds = params.getMaxSlotIntervalMs() / 1000L;
        Block child = beaconOn(parent, 11L, parentTime + periodSeconds);
        // The window is valid: verification proceeds past the time window and
        // fails later only because this fixture has no electable validators.
        assertFalse(check.verifyBeaconSlotData(child, store),
                "a window-valid beacon reaches election with no validators and is not accepted");

        Block legacyParent = plainParentBeacon(genesis, 1L, parentTime);
        store.put(legacyParent);
        Block legacyChild = beaconOn(legacyParent, 11L, parentTime + periodSeconds);
        assertFalse(check.verifyBeaconSlotData(legacyChild, store),
                "a non-genesis parent without SlotData is not a valid unchecked anchor");

        AtomicInteger parentReads = new AtomicInteger();
        BlockStoreInterface unreadable = (BlockStoreInterface) java.lang.reflect.Proxy
                .newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                            if ("get".equals(method.getName())
                                    && parent.getHash().equals(args[0])
                                    && parentReads.incrementAndGet() >= 2) {
                                throw new TransientCheckException(
                                        "injected unreadable window parent");
                            }
                            try {
                                return method.invoke(store, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
        assertThrows(TransientCheckException.class,
                () -> check.verifyBeaconSlotData(child, unreadable),
                "an unreadable parent timeline must defer the real slot-data verification");
    }

    private boolean windowValid(Block beacon) throws Exception {
        Method m = ServiceBaseCheck.class.getDeclaredMethod("beaconTimeWindowValid", Block.class,
                net.bigtai.core.SlotData.class, BlockStoreInterface.class);
        m.setAccessible(true);
        return (boolean) m.invoke(check, beacon, SlotDataCodec.of(beacon), store);
    }

    private Block windowBeacon(Sha256Hash prevReward, long slot, long timeSeconds) throws Exception {
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setTime(timeSeconds);
        RewardInfo ri = new RewardInfo(prevReward, new HashSet<>(), 1L);
        Transaction reward = new Transaction(params);
        reward.setData(ri.toByteArray());
        b.addTransaction(reward);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, prevReward);
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(net.bigtai.server.service.CasperService
                .computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private Block plainParentBeacon(Block parent, long chainlength, long timeSeconds) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(timeSeconds);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        Transaction reward = new Transaction(params);
        reward.setData(ri.toByteArray());
        b.addTransaction(reward);
        b.invalidateTransactionHashes();
        return b;
    }

    private Block beaconOn(Block parent, long slot, long timeSeconds) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setTime(timeSeconds);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), 1L);
        Transaction reward = new Transaction(params);
        reward.setData(ri.toByteArray());
        b.addTransaction(reward);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private static void setStatic(String name, long value) throws Exception {
        Field f = SlotService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setLong(null, value);
    }
}
