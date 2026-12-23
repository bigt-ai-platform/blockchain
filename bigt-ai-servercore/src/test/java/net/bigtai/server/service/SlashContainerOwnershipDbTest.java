package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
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
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * Review 2026-12-22 follow-up: slashing container ownership reads canonical
 * confirmation by hash (the body may be pruned) and durable chain positions;
 * an unreadable position or confirmation defers the apply instead of choosing
 * a winner from a sentinel or a local flag.
 */
class SlashContainerOwnershipDbTest {

    private static final String DB = "bigtangle_slash_container_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;
    private String jdbcUrl;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        jdbcUrl = base + DB;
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
                DriverManager.getConnection(jdbcUrl, USER, PASSWORD));
        store.create();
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
    public void aPrunedAppliedContainerStillComparesByCanonicalPosition() throws Exception {
        PQKey validator = PQKey.createNew();
        AttestationData a1 = vote(validator, 1L, "head-a");
        AttestationData a2 = vote(validator, 1L, "head-b");
        byte[] data = slashData(a1, a2);

        Block applied = slashingBlock(data, 10);
        Block candidate = slashingBlock(data, 20);
        putSlashing(applied, 10L);
        putSlashing(candidate, 20L);
        confirmByBeacon(applied, 10L);
        // Applied container was canonically confirmed, but its body bytes are
        // gone (fullpruned). The candidate is later in (chainlength, hash)
        // order, so it must not promote itself over the applied owner.
        blankBlockBytes(applied.getHash());
        assertNull(store.get(applied.getHash()), "precondition: applied body is pruned");

        Sha256Hash evidence = evidenceOf(data);
        String markerKey = "a_" + Utils.HEX.encode(evidence.getBytes());
        store.savePosState(StakeService.SLASH_EVIDENCE_SERVICE, markerKey,
                applied.getHash().getBytes());

        StakeService service = service();
        service.applySlashingBlock(candidate, store);

        assertArrayEquals(applied.getHash().getBytes(),
                store.getPosState(StakeService.SLASH_EVIDENCE_SERVICE, markerKey),
                "a pruned but canonically confirmed better container keeps ownership");
    }

    @Test
    public void anUnreadableContainerPositionDefersTheSlashingApply() throws Exception {
        PQKey validator = PQKey.createNew();
        AttestationData a1 = vote(validator, 1L, "head-c");
        AttestationData a2 = vote(validator, 1L, "head-d");
        byte[] data = slashData(a1, a2);

        Block applied = slashingBlock(data, 30);
        Block candidate = slashingBlock(data, 40);
        putSlashing(applied, 10L);
        putSlashing(candidate, 20L);
        confirmByBeacon(applied, 10L);

        Sha256Hash evidence = evidenceOf(data);
        String markerKey = "a_" + Utils.HEX.encode(evidence.getBytes());
        store.savePosState(StakeService.SLASH_EVIDENCE_SERVICE, markerKey,
                applied.getHash().getBytes());

        BlockStoreInterface unreadable = intercept(store, (name, args) -> {
            if ("getBlockEvaluationsByhashs".equals(name)
                    && candidate.getHash().equals(args[0])) {
                throw new BlockStoreException("injected container position read failure");
            }
            return DELEGATE;
        });
        StakeService service = service();
        assertThrows(TransientCheckException.class,
                () -> service.applySlashingBlock(candidate, unreadable),
                "an unreadable container position must defer the apply, not choose a winner");
        assertArrayEquals(applied.getHash().getBytes(),
                store.getPosState(StakeService.SLASH_EVIDENCE_SERVICE, markerKey),
                "the applied owner stays unchanged when the apply defers");
    }

    @Test
    public void aBetterContainerCopiesTheRecordedOutcomeWhenThePreviousBodyIsPruned()
            throws Exception {
        PQKey validator = PQKey.createNew();
        AttestationData a1 = vote(validator, 1L, "head-e");
        AttestationData a2 = vote(validator, 1L, "head-f");
        byte[] data = slashData(a1, a2);

        Block applied = slashingBlock(data, 50);
        Block candidate = slashingBlock(data, 60);
        putSlashing(applied, 20L);
        putSlashing(candidate, 10L); // earlier position: the candidate is the better container
        confirmByBeacon(applied, 20L);
        confirmByBeacon(candidate, 10L);

        String pubHex = Utils.HEX.encode(validator.getPubKey());
        String credsHex = Utils.HEX.encode(validator.getPubKeyHash());
        Sha256Hash mintHash = Sha256Hash.of("mint-prev".getBytes(StandardCharsets.UTF_8));
        String previousOutcome = "applied|" + pubHex + "|" + applied.getHash() + "|1|" + credsHex
                + "|0|-1|false|true|-|1000|100|false|10|10|20|900|0|" + mintHash + "|"
                + applied.getHash();
        store.savePosState("slashout", applied.getHash().toString(),
                previousOutcome.getBytes(StandardCharsets.UTF_8));
        blankBlockBytes(applied.getHash());
        assertNull(store.get(applied.getHash()), "precondition: previous body is pruned");

        Sha256Hash evidence = evidenceOf(data);
        String markerKey = "a_" + Utils.HEX.encode(evidence.getBytes());
        store.savePosState(StakeService.SLASH_EVIDENCE_SERVICE, markerKey,
                applied.getHash().getBytes());

        StakeService service = service();
        service.applySlashingBlock(candidate, store);

        byte[] outcome = store.getPosState("slashout", candidate.getHash().toString());
        assertNotNull(outcome, "precondition: the promoted container records its outcome");
        String outcomeText = new String(outcome, StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertTrue(outcomeText.startsWith("applied|"),
                "the promoted container must copy the applied outcome from the recorded row, not "
                        + "invent a no-op because the previous body is pruned: " + outcomeText);
    }

    private StakeService service() throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private Block slashingBlock(byte[] data, int ordinal) throws Exception {
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(2);
        block.setTime(1_700_200_000L + ordinal * 1_000L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(data);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private void putSlashing(Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationSolid(block.getHash(), 0L);
    }

    private void confirmByBeacon(Block block, long chainlength) throws Exception {
        Sha256Hash beacon = Sha256Hash.of("confirming-beacon".getBytes(StandardCharsets.UTF_8));
        store.insertReward(beacon, Sha256Hash.ZERO_HASH, 1L);
        store.updateRewardConfirmed(beacon, true);
        store.updateBlockEvaluationConfirmedBatch(List.of(block.getHash()), List.of(chainlength),
                List.of(beacon));
        // Stale local flag: confirmation must come from the canonical beacon,
        // not blocks.confirmed.
        store.updateBlockEvaluationConfirmed(block.getHash(), false);
    }

    private void blankBlockBytes(Sha256Hash hash) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbcUrl, USER, PASSWORD);
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE blocks SET block = ? WHERE hash = ?")) {
            statement.setBytes(1, new byte[0]);
            statement.setBytes(2, hash.getBytes());
            statement.executeUpdate();
        }
    }

    private byte[] slashData(AttestationData a1, AttestationData a2) throws Exception {
        return Json.jsonmapper().writeValueAsBytes(Map.of("attestation1", a1, "attestation2", a2));
    }

    private Sha256Hash evidenceOf(byte[] data) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = Json.jsonmapper().readValue(data, Map.class);
        Sha256Hash evidence = StakeService.evidenceHashOf(parsed, params);
        assertNotNull(evidence, "precondition: slashing evidence identity is derivable");
        return evidence;
    }

    private AttestationData vote(PQKey key, long epoch, String head) {
        long slots = params.getSlotsPerEpoch();
        long slot = AttestationData.assignedSlot(key.getPubKey(), epoch, slots);
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(Math.max(0L, epoch - 1));
        a.setTargetEpoch(epoch);
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + head).getBytes(StandardCharsets.UTF_8)));
        a.setTargetCheckpoint(Sha256Hash.of(("target-" + head).getBytes(StandardCharsets.UTF_8)));
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        a.setSignature(Sha256Hash.of(("sig-" + head).getBytes(StandardCharsets.UTF_8)).getBytes());
        return a;
    }

    private interface Interceptor {
        Object intercept(String method, Object[] args) throws Throwable;
    }

    private static final Object DELEGATE = new Object();

    private static BlockStoreInterface intercept(BlockStoreInterface delegate, Interceptor interceptor) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                SlashContainerOwnershipDbTest.class.getClassLoader(),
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
}
