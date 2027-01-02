package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Transaction;
import net.bigtai.layer1.params.SocialL1TestParams;
import net.bigtai.l1.social.SocialGroupStore;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Layer-specific ingestion gate of the L1-SOCIAL DispatcherController:
 * promoteSocialRecord must accept typed SocialRecord payloads and legacy
 * social.v1 MemoInfo memos, promote them to the typed data-class form, and
 * check group ops against the confirmed SocialGroupStore state (rejections
 * here never reach the mempool). The check is read-only: the state moves when
 * the block carrying the record is confirmed (SocialGroupConfirmation).
 */
public class DispatcherControllerSocialTest {

    private DispatcherController controller;
    private SocialGroupStore groupStore;

    @BeforeEach
    public void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:socialdispatcher;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");

        groupStore = new SocialGroupStore();
        Field dsField = SocialGroupStore.class.getDeclaredField("dataSource");
        dsField.setAccessible(true);
        dsField.set(groupStore, ds);
        groupStore.createTables();

        controller = new DispatcherController();
        Field storeField = DispatcherController.class.getDeclaredField("socialGroupStore");
        storeField.setAccessible(true);
        storeField.set(controller, groupStore);
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static String gid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static Transaction tx() {
        return new Transaction(new SocialL1TestParams("SOCIAL"));
    }

    private static void setMemo(Transaction tx, String memo) throws Exception {
        Field f = Transaction.class.getDeclaredField("memo");
        f.setAccessible(true);
        f.set(tx, memo);
    }

    private int opSeq = 0;

    /** Confirms one group op through the chain-derived store (block + position). */
    private void confirm(String type, String from, String to, String groupId, String policy)
            throws Exception {
        opSeq++;
        // unique per op: the (blockhash, txindex) key is the op identity, and the
        // H2 database is shared by every test in this class
        byte[] blockhash = java.security.MessageDigest.getInstance("SHA-256").digest(
                (UUID.randomUUID() + ":" + opSeq).getBytes(StandardCharsets.UTF_8));
        assertNull(groupStore.applyConfirmed(blockhash, 0, opSeq, type, from, to, groupId, policy));
    }

    private void promote(Transaction tx) throws Exception {
        Method m = DispatcherController.class.getDeclaredMethod("promoteSocialRecord",
                Transaction.class, BlockStoreInterface.class);
        m.setAccessible(true);
        try {
            m.invoke(controller, tx, (BlockStoreInterface) null);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // unwrap so assertThrows sees the original exception
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw e;
        }
    }

    private static String json(Object o) {
        try {
            return Json.jsonmapper().writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    // ── typed data-class path ───────────────────────────────────────────────

    @Test
    public void testTypedSocialRecordPromoted() throws Exception {
        String record = json(Map.of("type", "social.follow", "from", "did:alice", "to", "did:bob"));
        Transaction tx = tx();
        tx.setDataClassName("SocialRecord");
        tx.setData(record.getBytes(StandardCharsets.UTF_8));
        setMemo(tx, "unrelated memo text");

        promote(tx);

        assertEquals("SocialRecord", tx.getDataClassName());
        assertArrayEquals(record.getBytes(StandardCharsets.UTF_8), tx.getData());
        assertNull(tx.getMemo());
    }

    // ── legacy memo path ────────────────────────────────────────────────────

    @Test
    public void testMemoKvPathPromoted() throws Exception {
        String record = json(Map.of("type", "social.follow", "from", "did:alice", "to", "cid1"));
        Transaction tx = tx();
        setMemo(tx, json(Map.of("kv", List.of(
                Map.of("key", "memo", "value", "note"),
                Map.of("key", "social.v1", "value", record)))));

        promote(tx);

        assertEquals("SocialRecord", tx.getDataClassName());
        assertArrayEquals(record.getBytes(StandardCharsets.UTF_8), tx.getData());
        assertNull(tx.getMemo());
    }

    @Test
    public void testMemoWithoutSocialKeyIgnored() throws Exception {
        Transaction tx = tx();
        String memo = json(Map.of("kv", List.of(Map.of("key", "memo", "value", "mentions social.v1 in passing"))));
        setMemo(tx, memo);

        promote(tx);

        assertNull(tx.getDataClassName());
        assertNull(tx.getData());
        assertEquals(memo, tx.getMemo());
    }

    @Test
    public void testNonSocialMemoIgnored() throws Exception {
        Transaction tx = tx();
        setMemo(tx, "plain user memo");
        promote(tx);
        assertNull(tx.getDataClassName());
        assertEquals("plain user memo", tx.getMemo());
    }

    @Test
    public void testMalformedMemoKvRejected() throws Exception {
        Transaction tx = tx();
        // contains "social.v1" but the kv member is not a list
        setMemo(tx, json(Map.of("kv", "social.v1")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> promote(tx));
        assertEquals("malformed social memo", e.getMessage());
    }

    // ── schema gate ─────────────────────────────────────────────────────────

    @Test
    public void testUnknownSocialTypeRejected() throws Exception {
        Transaction tx = tx();
        tx.setDataClassName("SocialRecord");
        tx.setData(json(Map.of("type", "chat.v1", "from", "did:alice", "to", "did:bob"))
                .getBytes(StandardCharsets.UTF_8));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> promote(tx));
        assertEquals("unknown social type", e.getMessage());
    }

    @Test
    public void testMissingFromRejected() throws Exception {
        Transaction tx = tx();
        tx.setDataClassName("SocialRecord");
        tx.setData(json(Map.of("type", "social.follow", "to", "did:bob")).getBytes(StandardCharsets.UTF_8));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> promote(tx));
        assertEquals("from/to required", e.getMessage());
    }

    @Test
    public void testMissingToRejected() throws Exception {
        Transaction tx = tx();
        tx.setDataClassName("SocialRecord");
        tx.setData(json(Map.of("type", "social.follow", "from", "did:alice")).getBytes(StandardCharsets.UTF_8));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> promote(tx));
        assertEquals("from/to required", e.getMessage());
    }

    // ── group ops delegated to the consensus store ──────────────────────────

    @Test
    public void testGroupCreateIsCheckedAtAdmissionButAppliedAtConfirmation() throws Exception {
        String g = gid();
        Transaction tx = tx();
        tx.setDataClassName("SocialRecord");
        tx.setData(json(Map.of("type", "social.group-create", "from", "did:alice", "to", g, "policy", "open"))
                .getBytes(StandardCharsets.UTF_8));
        promote(tx);

        // admission only checks: the create is not in the confirmed state yet,
        // so a join still sees an unknown group
        assertEquals("unknown group", groupStore.validate("social.group-join", "did:bob", g, g, null));

        // the confirmed block applies it; then bob can join, nobody re-creates
        confirm("social.group-create", "did:alice", g, null, "open");
        assertNull(groupStore.validate("social.group-join", "did:bob", g, g, null));
        assertEquals("group already exists",
                groupStore.validate("social.group-create", "did:alice", g, null, "open"));
    }

    @Test
    public void testUnauthorizedGroupOpRejectedBeforeMempool() throws Exception {
        String g = gid();
        confirm("social.group-create", "did:alice", g, null, "open");
        confirm("social.group-join", "did:bob", g, g, null);

        Transaction tx = tx();
        tx.setDataClassName("SocialRecord");
        tx.setData(json(Map.of("type", "social.group-kick", "from", "did:bob", "to", "did:alice", "groupId", g))
                .getBytes(StandardCharsets.UTF_8));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> promote(tx));
        assertTrue(e.getMessage().endsWith("is not an active admin"), "got: " + e.getMessage());
    }

    @Test
    public void testGroupJoinRejectedThroughMemoPath() throws Exception {
        String g = gid();
        confirm("social.group-create", "did:alice", g, null, "invite");

        String record = json(Map.of("type", "social.group-join", "from", "did:bob", "to", g, "groupId", g));
        Transaction tx = tx();
        setMemo(tx, json(Map.of("kv", List.of(Map.of("key", "social.v1", "value", record)))));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> promote(tx));
        assertEquals("join requires an invite", e.getMessage());
        // nothing was promoted
        assertNull(tx.getDataClassName());
    }
}
