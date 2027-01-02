package net.bigtai.l1.social;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Chain-derived group membership state for the L1-SOCIAL chain.
 *
 * <p>Mirrors the aifeeds graph-indexer transition rules (services/graph-indexer
 * src/store.ts). The rule set is unchanged (non-admin kick, join on invite-only
 * without invite, last-admin leave, ...), but the state is no longer optimistic:
 * it is derived from the confirmed chain so every node agrees.</p>
 *
 * <ul>
 *   <li>{@code social_group_ops} is the authoritative, append-only op log. One
 *       row per accepted {@code social.group*} record of a confirmed block,
 *       keyed by {@code (blockhash, txindex)} and positioned by
 *       {@code chainlength}. The A.8 manifest classifies it <b>Include,
 *       full-state</b>, so it is part of the snapshot root and a reset snapshot
 *       carries it; its rows are at-C filtered by the owning block
 *       ({@code SnapshotStateCollector}, owner predicate).</li>
 *   <li>{@code social_groups} / {@code social_group_members} are the
 *       <b>Derived-recompute</b> projection of that log (not in the root, never
 *       imported). {@link #ensureProjection()} rebuilds them whenever the log
 *       changed since the last build (after an import, after a restart, after a
 *       branch unwind), so a snapshot node reconstructs the same group state
 *       from the log it received.</li>
 *   <li>{@code social_group_projection} is the Node-local rebuild marker
 *       ({@code ops_count} plus position sums of the log the projection was
 *       built from).</li>
 * </ul>
 *
 * <p>Ops are written at <b>block confirmation</b>
 * ({@link SocialGroupConfirmation}), not at submission: a mempool admission
 * check ({@link #validate}) must never move consensus state, and an op that
 * reaches a block is re-validated at confirmation so an invalid op vetoes the
 * block on every node.</p>
 */
@Component
public class SocialGroupStore {

    private static final Logger log = LoggerFactory.getLogger(SocialGroupStore.class);

    @Autowired
    private DataSource dataSource;

    /** One group op carried by a confirmed block's transaction data. */
    public record Op(int txIndex, String type, String from, String to, String groupId,
            String policy) {
    }

    @PostConstruct
    public void createTables() throws Exception {
        try (Connection c = conn()) {
            // The op log is chain-derived snapshot state: never drop it.
            ddl(c, "CREATE TABLE IF NOT EXISTS social_group_ops (" +
                   "blockhash BYTEA NOT NULL," +
                   "txindex INTEGER NOT NULL," +
                   "chainlength BIGINT NOT NULL," +
                   "op_type VARCHAR(32) NOT NULL," +
                   "from_did TEXT NOT NULL," +
                   "to_ref TEXT NOT NULL," +
                   "group_id VARCHAR(64) NOT NULL," +
                   "policy VARCHAR(8)," +
                   "PRIMARY KEY (blockhash, txindex))");
            ddl(c, "CREATE INDEX IF NOT EXISTS social_group_ops_position" +
                   " ON social_group_ops (chainlength, txindex)");
            ddl(c, "CREATE TABLE IF NOT EXISTS social_group_projection (" +
                   "id INTEGER PRIMARY KEY," +
                   "ops_count BIGINT NOT NULL," +
                   "ops_chainlength_sum BIGINT NOT NULL," +
                   "ops_txindex_sum BIGINT NOT NULL)");
            // The projection is derived from the op log: recreate it empty and
            // rebuild on first use, so a restart can never keep a stale cache.
            // PQ DIDs are ~3.6k chars and exceed btree limits — key by sha256(did)
            ddl(c, "DROP TABLE IF EXISTS social_group_members");
            ddl(c, "CREATE TABLE social_group_members (" +
                   "group_id VARCHAR(64) NOT NULL," +
                   "member_hash VARCHAR(64) NOT NULL," +
                   "member_did TEXT NOT NULL," +
                   "role VARCHAR(8) NOT NULL DEFAULT 'member'," +
                   "status VARCHAR(16) NOT NULL DEFAULT 'active'," +
                   "PRIMARY KEY (group_id, member_hash))");
            ddl(c, "DROP TABLE IF EXISTS social_groups");
            ddl(c, "CREATE TABLE social_groups (" +
                   "group_id VARCHAR(64) PRIMARY KEY," +
                   "owner_did TEXT NOT NULL," +
                   "policy VARCHAR(8) NOT NULL DEFAULT 'open')");
            update(c, "DELETE FROM social_group_projection");
            log.info("social group tables ready");
        }
    }

    private static String h(String did) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(did.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ------------------------------------------------------------------
    // Confirmed-chain ingest (the authoritative path)
    // ------------------------------------------------------------------

    /**
     * Applies one confirmed op: appends it to the op log and advances the
     * projection. Idempotent per {@code (blockhash, txindex)}: a re-confirmed
     * block is a no-op. Returns null when applied (or already applied), else the
     * state machine's rejection reason (the caller must then veto the block; the
     * log row is not written).
     */
    public String applyConfirmed(byte[] blockhash, int txIndex, long chainlength, String type,
            String fromDid, String toRef, String groupId, String policy) throws Exception {
        requireBlockhash(blockhash);
        try (Connection c = conn()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                ensureProjectionLocked(c);
                if (opLogged(c, blockhash, txIndex)) {
                    c.commit();
                    return null;
                }
                String err = applyLocked(c, type, fromDid, toRef, groupId, policy);
                if (err != null) {
                    c.rollback();
                    return err;
                }
                insertOp(c, blockhash, txIndex, chainlength, type, fromDid, toRef, groupId, policy);
                // The projection must always be the canonical replay of the log
                // (chainlength, txindex, blockhash) whatever order the blocks were
                // confirmed in. The step above already applied this op, which is
                // the canonical result only when the new row sorts last.
                if (!isCanonicalLast(c, blockhash, txIndex, chainlength)) {
                    rebuildLocked(c);
                }
                writeMarker(c);
                c.commit();
                return null;
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
    }

    /**
     * Unwinds an unconfirmed block: drops its log rows and rebuilds the
     * projection from what is left. Idempotent when the block logged nothing.
     */
    public void unwindBlock(byte[] blockhash) throws Exception {
        requireBlockhash(blockhash);
        try (Connection c = conn()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                int removed;
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM social_group_ops WHERE blockhash=?")) {
                    ps.setBytes(1, blockhash);
                    removed = ps.executeUpdate();
                }
                if (removed > 0) {
                    rebuildLocked(c);
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
    }

    // ------------------------------------------------------------------
    // Admission gate (never mutates consensus state)
    // ------------------------------------------------------------------

    /**
     * Read-only validation of one submitted record: runs the state machine and
     * rolls back. Returns null when the op would be accepted.
     */
    public String validate(String type, String fromDid, String toRef, String groupId,
            String policy) throws Exception {
        return validateBlock(List.of(new Op(0, type, fromDid, toRef, groupId, policy)));
    }

    /**
     * Read-only validation of a whole ordered op sequence (one block's records,
     * or one submission) in a single rolled-back transaction, so later ops see
     * the effect of earlier ones. Returns the first rejection, or null.
     */
    public String validateBlock(List<Op> ops) throws Exception {
        if (ops == null || ops.isEmpty()) {
            return null;
        }
        ensureProjection();
        try (Connection c = conn()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                for (Op op : ops) {
                    String err = applyLocked(c, op.type(), op.from(), op.to(), op.groupId(),
                            op.policy());
                    if (err != null) {
                        return err;
                    }
                }
                return null;
            } finally {
                c.rollback();
                c.setAutoCommit(autoCommit);
            }
        }
    }

    /**
     * Applies a state machine step to the projection without logging it. Used by
     * the projection rebuild and by the state-machine unit tests; confirmed chain
     * ops must go through {@link #applyConfirmed}.
     */
    public String apply(String type, String fromDid, String toRef, String groupId, String policy)
            throws Exception {
        try (Connection c = conn()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                String err = applyLocked(c, type, fromDid, toRef, groupId, policy);
                if (err != null) c.rollback();
                else c.commit();
                return err;
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
    }

    // ------------------------------------------------------------------
    // Derived projection maintenance
    // ------------------------------------------------------------------

    /**
     * Rebuilds the projection when the op log moved since the last build: after
     * a snapshot import replaced the log, after a restart recreated the
     * projection, or after a branch unwind.
     */
    public void ensureProjection() throws Exception {
        try (Connection c = conn()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                ensureProjectionLocked(c);
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
    }

    private void ensureProjectionLocked(Connection c) throws Exception {
        long[] log = logAggregate(c);
        long[] marker = readMarker(c);
        if (marker == null || marker[0] != log[0] || marker[1] != log[1] || marker[2] != log[2]) {
            rebuildLocked(c);
        }
    }

    /** Replays the whole op log into an empty projection (deterministic order). */
    private void rebuildLocked(Connection c) throws Exception {
        update(c, "DELETE FROM social_group_members");
        update(c, "DELETE FROM social_groups");
        List<String[]> ops = new ArrayList<>();
        // Position order; blockhash breaks a same-chainlength tie so every node
        // replays the log in the same order.
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT op_type, from_did, to_ref, group_id, policy FROM social_group_ops"
                        + " ORDER BY chainlength ASC, txindex ASC, blockhash ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ops.add(new String[] {rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5)});
            }
        }
        for (String[] op : ops) {
            String err = applyLocked(c, op[0], op[1], op[2], op[3], op[4]);
            if (err != null) {
                throw new IllegalStateException("social op log replay rejected " + op[0]
                        + " in group " + op[3] + ": " + err);
            }
        }
        writeMarker(c);
    }

    private long[] logAggregate(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*), COALESCE(SUM(chainlength), 0), COALESCE(SUM(txindex), 0)"
                        + " FROM social_group_ops");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)};
        }
    }

    private long[] readMarker(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT ops_count, ops_chainlength_sum, ops_txindex_sum"
                        + " FROM social_group_projection WHERE id=1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            return new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)};
        }
    }

    private void writeMarker(Connection c) throws Exception {
        long[] agg = logAggregate(c);
        if (readMarker(c) == null) {
            update(c, "INSERT INTO social_group_projection"
                    + " (id, ops_count, ops_chainlength_sum, ops_txindex_sum) VALUES (1,?,?,?)",
                    agg[0], agg[1], agg[2]);
            return;
        }
        update(c, "UPDATE social_group_projection SET ops_count=?, ops_chainlength_sum=?,"
                + " ops_txindex_sum=? WHERE id=1", agg[0], agg[1], agg[2]);
    }

    /** True when {@code (chainlength, txindex, blockhash)} sorts last in the log. */
    private boolean isCanonicalLast(Connection c, byte[] blockhash, int txIndex, long chainlength)
            throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM social_group_ops WHERE chainlength > ?"
                        + " OR (chainlength = ? AND (txindex > ?"
                        + " OR (txindex = ? AND blockhash > ?))) LIMIT 1")) {
            ps.setLong(1, chainlength);
            ps.setLong(2, chainlength);
            ps.setInt(3, txIndex);
            ps.setInt(4, txIndex);
            ps.setBytes(5, blockhash);
            try (ResultSet rs = ps.executeQuery()) {
                return !rs.next();
            }
        }
    }

    private boolean opLogged(Connection c, byte[] blockhash, int txIndex) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM social_group_ops WHERE blockhash=? AND txindex=?")) {
            ps.setBytes(1, blockhash);
            ps.setInt(2, txIndex);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void insertOp(Connection c, byte[] blockhash, int txIndex, long chainlength,
            String type, String fromDid, String toRef, String groupId, String policy)
            throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO social_group_ops (blockhash, txindex, chainlength, op_type, from_did,"
                        + " to_ref, group_id, policy) VALUES (?,?,?,?,?,?,?,?)")) {
            ps.setBytes(1, blockhash);
            ps.setInt(2, txIndex);
            ps.setLong(3, chainlength);
            ps.setString(4, type);
            ps.setString(5, fromDid);
            ps.setString(6, toRef == null ? "" : toRef);
            ps.setString(7, groupId == null ? "" : groupId);
            ps.setString(8, policy);
            ps.executeUpdate();
        }
    }

    private static void requireBlockhash(byte[] blockhash) {
        if (blockhash == null || blockhash.length == 0) {
            throw new IllegalArgumentException("blockhash is required");
        }
    }

    // ------------------------------------------------------------------
    // State machine (unchanged rules)
    // ------------------------------------------------------------------

    private String applyLocked(Connection c, String type, String from, String to, String groupId, String policy)
            throws Exception {
        switch (type) {
            case "social.group-create": {
                if (exists(c, "SELECT 1 FROM social_groups WHERE group_id=?", to))
                    return "group already exists";
                update(c, "INSERT INTO social_groups (group_id, owner_did, policy) VALUES (?,?,?)",
                        to, from, policy == null ? "open" : policy);
                update(c, "INSERT INTO social_group_members (group_id, member_hash, member_did, role, status) VALUES (?,?,?,?,'active')",
                        to, h(from), from, "admin");
                return null;
            }
            case "social.group-join": {
                String gPolicy = scalar(c, "SELECT policy FROM social_groups WHERE group_id=?", groupId);
                if (gPolicy == null) return "unknown group";
                String status = memberStatus(c, groupId, from);
                if ("active".equals(status)) return "already a member";
                if ("invited".equals(status)) {
                    update(c, "UPDATE social_group_members SET status='active' WHERE group_id=? AND member_hash=?",
                            groupId, h(from));
                    return null;
                }
                if ("requested".equals(status))
                    return "join requires admin approval — ask an admin to invite you";
                if (!"open".equals(gPolicy)) return "join requires an invite";
                update(c, "INSERT INTO social_group_members (group_id, member_hash, member_did, role, status) VALUES (?,?,?,?,'active')",
                        groupId, h(from), from, "member");
                return null;
            }
            case "social.group-leave": {
                if (!"active".equals(memberStatus(c, groupId, from))) return "not an active member";
                if (!hasOtherAdmin(c, groupId, from)) return "last admin cannot leave";
                update(c, "UPDATE social_group_members SET status='left' WHERE group_id=? AND member_hash=?",
                        groupId, h(from));
                return null;
            }
            case "social.group-invite": {
                String e = adminError(c, groupId, from);
                if (e != null) return e;
                String targetStatus = memberStatus(c, groupId, to);
                if ("active".equals(targetStatus)) return "already a member";
                // an admin invite doubles as join-request approval (requested → active)
                if ("requested".equals(targetStatus)) {
                    update(c, "UPDATE social_group_members SET status='active' WHERE group_id=? AND member_hash=?",
                            groupId, h(to));
                    return null;
                }
                upsertStatus(c, "invited", groupId, to);
                return null;
            }
            case "social.group-kick": {
                String e = adminError(c, groupId, from);
                if (e != null) return e;
                if (from.equals(to)) return "cannot kick yourself — use leave";
                if (!"active".equals(memberStatus(c, groupId, to))) return "target is not an active member";
                update(c, "UPDATE social_group_members SET status='kicked' WHERE group_id=? AND member_hash=?",
                        groupId, h(to));
                return null;
            }
            case "social.group-add-admin": {
                String e = adminError(c, groupId, from);
                if (e != null) return e;
                if (!"active".equals(memberStatus(c, groupId, to))) return "target is not an active member";
                update(c, "UPDATE social_group_members SET role='admin' WHERE group_id=? AND member_hash=?",
                        groupId, h(to));
                return null;
            }
            case "social.group-remove-admin": {
                String e = adminError(c, groupId, from);
                if (e != null) return e;
                if (from.equals(to)) return "cannot demote yourself — use leave";
                if (!"active".equals(memberStatus(c, groupId, to))) return shortDid(to) + " is not an active member";
                if (!"admin".equals(memberRole(c, groupId, to))) return shortDid(to) + " is not an admin";
                if (!hasOtherAdmin(c, groupId, to)) return "cannot demote the last admin";
                update(c, "UPDATE social_group_members SET role='member' WHERE group_id=? AND member_hash=?",
                        groupId, h(to));
                return null;
            }
            case "social.group-request": {
                String gPolicy = scalar(c, "SELECT policy FROM social_groups WHERE group_id=?", groupId);
                if (gPolicy == null) return "unknown group";
                // open groups take direct joins — requests exist for the approval flow only
                if (!"invite".equals(gPolicy)) return "open groups take direct joins, no request needed";
                String status = memberStatus(c, groupId, from);
                if ("active".equals(status)) return "already a member";
                if ("invited".equals(status)) return "you are already invited — join directly";
                if ("requested".equals(status)) return "request already pending";
                upsertStatus(c, "requested", groupId, from);
                return null;
            }
            case "social.group-request-decline": {
                String e = adminError(c, groupId, from);
                if (e != null) return e;
                if (!"requested".equals(memberStatus(c, groupId, to))) return "no pending request from this user";
                update(c, "DELETE FROM social_group_members WHERE group_id=? AND member_hash=?", groupId, h(to));
                return null;
            }
            default:
                return null; // non-group records carry no state checks here
        }
    }

    private String adminError(Connection c, String groupId, String did) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM social_group_members WHERE group_id=? AND member_hash=? AND role='admin' AND status='active'")) {
            ps.setString(1, groupId);
            ps.setString(2, h(did));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return null;
            }
        }
        return shortDid(did) + " is not an active admin";
    }

    private boolean hasOtherAdmin(Connection c, String groupId, String leavingDid) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM social_group_members WHERE group_id=? AND role='admin' AND status='active' AND member_hash<>? LIMIT 1")) {
            ps.setString(1, groupId);
            ps.setString(2, h(leavingDid));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private String memberStatus(Connection c, String groupId, String did) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT status FROM social_group_members WHERE group_id=? AND member_hash=?")) {
            ps.setString(1, groupId);
            ps.setString(2, h(did));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("status") : null;
            }
        }
    }

    private String memberRole(Connection c, String groupId, String did) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT role FROM social_group_members WHERE group_id=? AND member_hash=?")) {
            ps.setString(1, groupId);
            ps.setString(2, h(did));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("role") : null;
            }
        }
    }

    private String scalar(Connection c, String sql, Object param) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private boolean exists(Connection c, String sql, Object param) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void update(Connection c, String sql, Object... params) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            ps.executeUpdate();
        }
    }

    /**
     * Upsert a member row's status: update in place, insert a fresh
     * member-role row when absent. Portable across PostgreSQL (production)
     * and H2 (tests) — H2 has no ON CONFLICT ... DO UPDATE. Concurrent
     * submissions race into a primary-key conflict, which rejects the loser's
     * transaction — the same outcome as the previous INSERT ... ON CONFLICT.
     */
    private void upsertStatus(Connection c, String status, String groupId, String did) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE social_group_members SET status=? WHERE group_id=? AND member_hash=?")) {
            ps.setString(1, status);
            ps.setString(2, groupId);
            ps.setString(3, h(did));
            if (ps.executeUpdate() > 0) return;
        }
        update(c, "INSERT INTO social_group_members (group_id, member_hash, member_did, role, status) VALUES (?,?,?,'member',?)",
                groupId, h(did), did, status);
    }

    private void ddl(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.executeUpdate();
        }
    }

    private Connection conn() throws Exception {
        return dataSource.getConnection();
    }

    private static String shortDid(String did) {
        return did != null && did.length() > 24 ? did.substring(0, 24) + "…" : String.valueOf(did);
    }
}
