package net.bigtangle.l1.social;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Consensus-side group state machine coverage for {@link SocialGroupStore},
 * mirroring the aifeeds graph-indexer transition rules (services/graph-indexer
 * src/store.ts, test/indexer.test.ts). The same record matrix is exercised
 * node-level by aifeeds scripts/test-group-consensus.mts — keep the three in
 * sync: Java store, TS projection, live-node script.
 */
public class SocialGroupStoreTest {

    private SocialGroupStore store;
    private DataSource ds;

    @BeforeEach
    public void setUp() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:socialgroupstore;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds = h2;
        store = new SocialGroupStore();
        Field f = SocialGroupStore.class.getDeclaredField("dataSource");
        f.setAccessible(true);
        f.set(store, ds);
        // createTables() drops + recreates — a clean state per test
        store.createTables();
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static String gid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private String ok(String type, String from, String to, String groupId, String policy) throws Exception {
        String err = store.apply(type, from, to, groupId, policy);
        assertNull(err, type + " should be accepted but was rejected: " + err);
        return null;
    }

    private String memberColumn(String column, String groupId, String did) throws Exception {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT " + column + " FROM social_group_members WHERE group_id=? AND member_did=?")) {
            ps.setString(1, groupId);
            ps.setString(2, did);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private String status(String groupId, String did) throws Exception {
        return memberColumn("status", groupId, did);
    }

    private String role(String groupId, String did) throws Exception {
        return memberColumn("role", groupId, did);
    }

    private String groupPolicy(String groupId) throws Exception {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT policy FROM social_groups WHERE group_id=?")) {
            ps.setString(1, groupId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // ── create / join ───────────────────────────────────────────────────────

    @Test
    public void testCreateGroupAddsOwnerAsAdmin() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("admin", role(g, "did:alice"));
        assertEquals("active", status(g, "did:alice"));
        assertEquals("open", groupPolicy(g));
    }

    @Test
    public void testCreateGroupDefaultPolicyOpen() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, null);
        assertEquals("open", groupPolicy(g));
    }

    @Test
    public void testDuplicateCreateRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("group already exists",
                store.apply("social.group-create", "did:bob", g, null, "open"));
    }

    @Test
    public void testJoinOpenGroup() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("member", role(g, "did:bob"));
        assertEquals("active", status(g, "did:bob"));
    }

    @Test
    public void testJoinUnknownGroupRejected() throws Exception {
        assertEquals("unknown group", store.apply("social.group-join", "did:bob", gid(), gid(), null));
    }

    @Test
    public void testDoubleJoinRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("already a member", store.apply("social.group-join", "did:bob", g, g, null));
    }

    @Test
    public void testJoinInviteOnlyGroupRequiresInvite() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        assertEquals("join requires an invite", store.apply("social.group-join", "did:bob", g, g, null));
    }

    @Test
    public void testInviteThenJoinActivates() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        ok("social.group-invite", "did:alice", "did:bob", g, null);
        assertEquals("invited", status(g, "did:bob"));
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("active", status(g, "did:bob"));
        assertEquals("member", role(g, "did:bob"));
    }

    // ── invite ──────────────────────────────────────────────────────────────

    @Test
    public void testInviteRequiresAdmin() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertTrue(store.apply("social.group-invite", "did:bob", "did:carol", g, null)
                .endsWith("is not an active admin"));
    }

    @Test
    public void testInviteAlreadyActiveRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("already a member", store.apply("social.group-invite", "did:alice", "did:bob", g, null));
    }

    @Test
    public void testInviteIsIdempotent() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        ok("social.group-invite", "did:alice", "did:bob", g, null);
        ok("social.group-invite", "did:alice", "did:bob", g, null);
        assertEquals("invited", status(g, "did:bob"));
    }

    // ── kick ────────────────────────────────────────────────────────────────

    @Test
    public void testAdminKickWorks() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        ok("social.group-kick", "did:alice", "did:bob", g, null);
        assertEquals("kicked", status(g, "did:bob"));
    }

    @Test
    public void testNonAdminKickRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertTrue(store.apply("social.group-kick", "did:bob", "did:alice", g, null)
                .endsWith("is not an active admin"));
        // alice unaffected
        assertEquals("active", status(g, "did:alice"));
    }

    @Test
    public void testSelfKickRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("cannot kick yourself — use leave",
                store.apply("social.group-kick", "did:alice", "did:alice", g, null));
    }

    @Test
    public void testKickInactiveTargetRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("target is not an active member",
                store.apply("social.group-kick", "did:alice", "did:never-joined", g, null));
    }

    @Test
    public void testKickedMemberCanRejoinOnlyViaInvite() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        ok("social.group-kick", "did:alice", "did:bob", g, null);
        // kicked member rejoining an open group hits the member-row primary key
        // (same as the TS projection: a fresh INSERT into an existing slot) —
        // rejected either way; re-entry goes through an admin invite
        assertThrows(Exception.class, () -> store.apply("social.group-join", "did:bob", g, g, null));
        ok("social.group-invite", "did:alice", "did:bob", g, null);
        assertEquals("invited", status(g, "did:bob"));
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("active", status(g, "did:bob"));
    }

    // ── leave / last admin ──────────────────────────────────────────────────

    @Test
    public void testLeaveRequiresActiveMember() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("not an active member", store.apply("social.group-leave", "did:bob", g, g, null));
    }

    @Test
    public void testLastAdminCannotLeave() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("last admin cannot leave", store.apply("social.group-leave", "did:alice", g, g, null));
    }

    @Test
    public void testOwnerLeavesAfterPromotingAnotherAdmin() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        ok("social.group-add-admin", "did:alice", "did:bob", g, null);
        ok("social.group-leave", "did:alice", g, g, null);
        assertEquals("left", status(g, "did:alice"));
        // bob keeps the group alive
        ok("social.group-invite", "did:bob", "did:carol", g, null);
    }

    // ── add-admin / remove-admin ────────────────────────────────────────────

    @Test
    public void testAddAdminRequiresAdmin() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertTrue(store.apply("social.group-add-admin", "did:bob", "did:carol", g, null)
                .endsWith("is not an active admin"));
    }

    @Test
    public void testAddAdminTargetMustBeActive() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("target is not an active member",
                store.apply("social.group-add-admin", "did:alice", "did:never-joined", g, null));
    }

    @Test
    public void testRemoveAdminDemotes() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        ok("social.group-add-admin", "did:alice", "did:bob", g, null);
        ok("social.group-remove-admin", "did:alice", "did:bob", g, null);
        assertEquals("member", role(g, "did:bob"));
        // demoted bob lost admin powers
        assertTrue(store.apply("social.group-invite", "did:bob", "did:carol", g, null)
                .endsWith("is not an active admin"));
    }

    @Test
    public void testRemoveAdminRequiresAdmin() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        ok("social.group-join", "did:carol", g, g, null);
        ok("social.group-add-admin", "did:alice", "did:bob", g, null);
        // carol is a plain member — she cannot demote alice
        assertTrue(store.apply("social.group-remove-admin", "did:carol", "did:alice", g, null)
                .endsWith("is not an active admin"));
        assertEquals("admin", role(g, "did:alice"));
    }

    @Test
    public void testRemoveAdminSelfRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        ok("social.group-add-admin", "did:alice", "did:bob", g, null);
        assertTrue(store.apply("social.group-remove-admin", "did:bob", "did:bob", g, null)
                .startsWith("cannot demote yourself"));
    }

    @Test
    public void testRemoveAdminNonAdminTargetRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        assertTrue(store.apply("social.group-remove-admin", "did:alice", "did:bob", g, null)
                .endsWith("is not an admin"));
    }

    @Test
    public void testRemoveAdminRequiresActiveTarget() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("did:never-joined is not an active member",
                store.apply("social.group-remove-admin", "did:alice", "did:never-joined", g, null));
    }

    // ── join request / decline ──────────────────────────────────────────────

    @Test
    public void testRequestFlowOnInvitePolicyGroup() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        ok("social.group-request", "did:bob", g, g, null);
        assertEquals("requested", status(g, "did:bob"));
        // a direct join must not bypass admin approval
        assertEquals("join requires admin approval — ask an admin to invite you",
                store.apply("social.group-join", "did:bob", g, g, null));
        // double request rejected
        assertEquals("request already pending", store.apply("social.group-request", "did:bob", g, g, null));
        // an admin invite doubles as the approval: requested → active
        ok("social.group-invite", "did:alice", "did:bob", g, null);
        assertEquals("active", status(g, "did:bob"));
    }

    @Test
    public void testRequestOnOpenGroupRejected() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        assertEquals("open groups take direct joins, no request needed",
                store.apply("social.group-request", "did:bob", g, g, null));
    }

    @Test
    public void testRequestUnknownGroupRejected() throws Exception {
        assertEquals("unknown group", store.apply("social.group-request", "did:bob", gid(), gid(), null));
    }

    @Test
    public void testAlreadyActiveOrInvitedCannotRequest() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        ok("social.group-invite", "did:alice", "did:bob", g, null);
        assertEquals("you are already invited — join directly",
                store.apply("social.group-request", "did:bob", g, g, null));
        ok("social.group-join", "did:bob", g, g, null);
        assertEquals("already a member", store.apply("social.group-request", "did:bob", g, g, null));
    }

    @Test
    public void testRequestDeclineDeletesPendingRow() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        ok("social.group-request", "did:bob", g, g, null);
        ok("social.group-request-decline", "did:alice", "did:bob", g, null);
        assertNull(status(g, "did:bob"));
        // after the decline the invite-policy gate applies again
        assertEquals("join requires an invite", store.apply("social.group-join", "did:bob", g, g, null));
        // nothing left to decline
        assertEquals("no pending request from this user",
                store.apply("social.group-request-decline", "did:alice", "did:bob", g, null));
    }

    @Test
    public void testRequestDeclineRequiresAdmin() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "invite");
        ok("social.group-request", "did:bob", g, g, null);
        assertTrue(store.apply("social.group-request-decline", "did:bob", "did:bob", g, null)
                .endsWith("is not an active admin"));
        // pending request untouched
        assertEquals("requested", status(g, "did:bob"));
    }

    // ── pass-through ────────────────────────────────────────────────────────

    @Test
    public void testNonGroupAndUnknownSocialTypesPassThrough() throws Exception {
        assertNull(store.apply("social.follow", "did:alice", "did:bob", null, null));
        assertNull(store.apply("social.like", "did:alice", "cid1", null, null));
        assertNull(store.apply("social.post-anchor", "did:alice", "cid1", null, null));
        assertNull(store.apply("social.message", "did:alice", "did:bob", null, null));
        assertNull(store.apply("social.some-future-type", "did:alice", "did:bob", null, null));
    }

    @Test
    public void testRejectionsRollBackPartialState() throws Exception {
        String g = gid();
        ok("social.group-create", "did:alice", g, null, "open");
        ok("social.group-join", "did:bob", g, g, null);
        // non-admin kick must not mutate the kicker's own row
        store.apply("social.group-kick", "did:bob", "did:alice", g, null);
        assertEquals("active", status(g, "did:bob"));
        assertEquals("member", role(g, "did:bob"));
    }
}
