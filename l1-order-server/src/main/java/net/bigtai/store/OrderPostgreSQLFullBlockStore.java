/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.store;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.Block;
import net.bigtai.core.OrderExecutionResult;
import net.bigtai.core.SecurityEntitlement;
import net.bigtai.core.SecuritySnapshot;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.l1.order.store.Orderresult;
import net.bigtai.params.NetworkParameters;

/**
 * PostgreSQL store provisioned for the <b>order</b> domain: the shared core
 * tables, the order-matching tables (orders, ordercancel, matching,
 * orderresult, paymultisign, price/ticker), the contract tables
 * (contractevent, contracteventcancel, contractresult) used by the prediction
 * market engine and the security snapshot/entitlement tables owned by
 * l1-order.
 */
public class OrderPostgreSQLFullBlockStore extends ContractStoreBase implements OrderBlockStore, DurableAdmissionStore {

	protected final String UPDATE_ORDERRESULT_CONFIRMED_SQL = getUpdate() + " orderresult SET confirmed = ? "
			+ " WHERE blockhash = ?";
	protected final String INSERT_ORDER_RESULT_SQL = getInsert()
			+ "  INTO orderresult (blockhash, confirmed, spent, spenderblockhash, "
			+ " orderresult, prevblockhash, inserttime,  rewardchainlength,chainlength) " + " VALUES (?, ?, ?, ?, ?, ?,?,?,?)"
			+ duplicateInsert();
	protected final String SELECT_ORDERRESULT = "  select blockhash, confirmed, spent, spenderblockhash, "
			+ " orderresult, prevblockhash, inserttime ,  rewardchainlength, chainlength" + " FROM orderresult ";
	protected final String SELECT_ORDERRESULT_MAX_CONFIRMED_SQL = SELECT_ORDERRESULT
			+ " WHERE confirmed = true   order by chainlength desc, blockhash asc limit 1  ";
	protected final String SELECT_ORDERRESULT_LOWER_CONFIRMED_SQL = SELECT_ORDERRESULT
			+ " WHERE confirmed = true and rewardchainlength < 0  and  chainlength  <=?  ";
	protected final String SELECT_ORDERRESULT_HASH_SQL = SELECT_ORDERRESULT + " WHERE blockhash=?";
	protected final String SELECT_ORDERRESULT_PREV_HASH_SQL = SELECT_ORDERRESULT + " WHERE prevblockhash=?";
	protected final String SELECT_ORDER_RESULT_MAX_CHAINLENGTH_SQL = SELECT_ORDERRESULT
			+ " WHERE confirmed = true and chainlength >0 and spent=false order by chainlength desc, blockhash asc limit 1";
	protected final String UPDATE_ORDERRESULT_CHAINLENGTH_SQL = getUpdate()
			+ " orderresult SET rewardchainlength = ?   WHERE blockhash = ?";

    private static final String CREATE_ORDER_RESULT_TABLE = "CREATE TABLE orderresult (\n"
            + "   blockhash BYTEA NOT NULL,\n"
            + "   orderresult BYTEA NOT NULL,\n"
            + "   prevblockhash BYTEA NOT NULL,\n"
            + "   confirmed boolean NOT NULL,\n"
            + "   spent boolean NOT NULL,\n"
            + "   spenderblockhash BYTEA,\n"
            + "    rewardchainlength bigint NOT NULL,\n"
            + "   chainlength bigint NOT NULL,\n"
            + "    inserttime bigint NOT NULL,\n"
            + "   PRIMARY KEY (blockhash) )";

    private static final String CREATE_SECURITY_SNAPSHOT_TABLE = "CREATE TABLE IF NOT EXISTS security_snapshot (\n"
            + "   actionid TEXT PRIMARY KEY,\n"
            + "   tokenid TEXT NOT NULL,\n"
            + "   recordchainlength BIGINT NOT NULL,\n"
            + "   blockhash BYTEA,\n"
            + "   holdercount BIGINT NOT NULL,\n"
            + "   totalamount BYTEA NOT NULL,\n"
            + "   merkleroot TEXT NOT NULL,\n"
            + "   registrarsignature TEXT,\n"
            + "   createdtime BIGINT NOT NULL\n"
            + ")";

    private static final String CREATE_SECURITY_ENTITLEMENT_TABLE = "CREATE TABLE IF NOT EXISTS security_entitlement (\n"
            + "   actionid TEXT NOT NULL,\n"
            + "   addresshash TEXT NOT NULL,\n"
            + "   address TEXT,\n"
            + "   amount BYTEA NOT NULL,\n"
            + "   proof TEXT,\n"
            + "   claimed boolean NOT NULL DEFAULT false,\n"
            + "   claimblockhash BYTEA,\n"
            + "   claimtxhash BYTEA,\n"
            + "   PRIMARY KEY (actionid, addresshash)\n"
            + ")";

    private static final String CREATE_SECURITY_ENTITLEMENT_ACTION_INDEX =
            "CREATE INDEX IF NOT EXISTS security_entitlement_action_idx ON security_entitlement (actionid)";
    private static final String CREATE_SECURITY_SNAPSHOT_TOKEN_INDEX =
            "CREATE INDEX IF NOT EXISTS security_snapshot_token_idx ON security_snapshot (tokenid, recordchainlength)";

    public OrderPostgreSQLFullBlockStore(NetworkParameters params, Connection conn) {
        super(params, conn);
        setStoreDomain(BlockStoreInterface.StoreDomain.ORDER);
    }

    @Override
    protected List<String> getCreateTablesSQL2() {
        List<String> sql = super.getCreateTablesSQL2();
        sql.add(CREATE_ORDER_RESULT_TABLE);
        sql.add(CREATE_SECURITY_SNAPSHOT_TABLE);
        sql.add(CREATE_SECURITY_ENTITLEMENT_TABLE);
        sql.add(ENSURE_OUTPUTS_SPENDPENDINGTXHASH);
        sql.add(CREATE_ACTION_ADMISSION_TABLE);
        sql.add(ENSURE_ACTION_ADMISSION_BLOCKHASH);
        return sql;
    }

    @Override
    protected List<String> getCreateIndexesSQL2() {
        List<String> sql = super.getCreateIndexesSQL2();
        sql.add(CREATE_SECURITY_ENTITLEMENT_ACTION_INDEX);
        sql.add(CREATE_SECURITY_SNAPSHOT_TOKEN_INDEX);
        return sql;
    }

    @Override
    protected List<String> getDropTablesSQL() {
        List<String> sql = super.getDropTablesSQL();
        sql.add("DROP TABLE IF EXISTS orderresult");
        sql.add("DROP TABLE IF EXISTS security_snapshot");
        sql.add("DROP TABLE IF EXISTS security_entitlement");
        sql.add("DROP TABLE IF EXISTS actionadmission");
        return sql;
    }

    @Override
    public void updateDatabse() throws BlockStoreException, SQLException {
        super.updateDatabse();
        // Existing order databases predate the security tables.
        updateTables(List.of(CREATE_SECURITY_SNAPSHOT_TABLE, CREATE_SECURITY_ENTITLEMENT_TABLE,
                CREATE_SECURITY_ENTITLEMENT_ACTION_INDEX, CREATE_SECURITY_SNAPSHOT_TOKEN_INDEX,
                ENSURE_OUTPUTS_SPENDPENDINGTXHASH, CREATE_ACTION_ADMISSION_TABLE,
                ENSURE_ACTION_ADMISSION_BLOCKHASH));
    }

    private static final String CREATE_ACTION_ADMISSION_TABLE = "CREATE TABLE IF NOT EXISTS actionadmission ("
            + " txhash BYTEA PRIMARY KEY, owner VARCHAR(16) NOT NULL, inserttime BIGINT NOT NULL,"
            + " blockhash BYTEA)";

    private static final String ENSURE_ACTION_ADMISSION_BLOCKHASH =
            "ALTER TABLE actionadmission ADD COLUMN IF NOT EXISTS blockhash BYTEA";

    private static final String ENSURE_OUTPUTS_SPENDPENDINGTXHASH =
            "ALTER TABLE outputs ADD COLUMN IF NOT EXISTS spendpendingtxhash BYTEA";

    private static final String CLAIM_OUTPUT_SPENDPENDING_SQL = "UPDATE outputs SET spendpending = true, "
            + "spendpendingtime = ?, spendpendingtxhash = ? WHERE hash = ? AND outputindex = ? AND blockhash = ? "
            + "AND spent = false AND (spendpending = false OR spendpendingtxhash = ?)";

    private static final String RELEASE_OUTPUT_SPENDPENDING_SQL = "UPDATE outputs SET spendpending = false, "
            + "spendpendingtime = 0, spendpendingtxhash = NULL WHERE hash = ? AND outputindex = ? AND blockhash = ? "
            + "AND spent = false AND spendpending = true AND spendpendingtxhash = ?";

    private static final String SELECT_OUTPUT_SPENDPENDINGTXHASH_SQL =
            "SELECT spendpendingtxhash FROM outputs WHERE hash = ? AND outputindex = ? AND blockhash = ?";

    @Override
    public boolean claimTransactionOutputSpendPending(UTXO utxo, Sha256Hash txHash) throws BlockStoreException {
        try (PreparedStatement s = getConnection().prepareStatement(CLAIM_OUTPUT_SPENDPENDING_SQL)) {
            s.setLong(1, System.currentTimeMillis());
            s.setBytes(2, txHash.getBytes());
            s.setBytes(3, utxo.getTxHash().getBytes());
            s.setLong(4, utxo.getIndex());
            s.setBytes(5, utxo.getBlockHash().getBytes());
            s.setBytes(6, txHash.getBytes());
            return s.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public boolean releaseTransactionOutputSpendPending(UTXO utxo, Sha256Hash txHash) throws BlockStoreException {
        try (PreparedStatement s = getConnection().prepareStatement(RELEASE_OUTPUT_SPENDPENDING_SQL)) {
            s.setBytes(1, utxo.getTxHash().getBytes());
            s.setLong(2, utxo.getIndex());
            s.setBytes(3, utxo.getBlockHash().getBytes());
            s.setBytes(4, txHash.getBytes());
            return s.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public ActionAdmissionClaim claimActionAdmission(Sha256Hash txHash, String owner) throws BlockStoreException {
        // A conflict followed by a missing row is a race with a concurrent
        // release (or with a delete that has just committed), NOT ownership:
        // returning "newly acquired" there made the caller believe it held a
        // claim that assertActionAdmissionOwner/publisherOwns then rejected. On
        // the micro path that mismatch silently drops a drained transaction
        // (batchTransactionGroup returns without requeueing). Retry until the
        // persisted row is actually observed.
        for (int attempt = 0; attempt < 4; attempt++) {
            long now = System.currentTimeMillis();
            try (PreparedStatement insert = getConnection().prepareStatement(
                    "INSERT INTO actionadmission (txhash, owner, inserttime) VALUES (?, ?, ?) "
                            + "ON CONFLICT (txhash) DO NOTHING")) {
                insert.setBytes(1, txHash.getBytes());
                insert.setString(2, owner);
                insert.setLong(3, now);
                if (insert.executeUpdate() > 0) {
                    return new ActionAdmissionClaim(owner, true, now);
                }
            } catch (SQLException e) {
                throw new BlockStoreException(e);
            }
            try (PreparedStatement select = getConnection()
                    .prepareStatement("SELECT owner, inserttime FROM actionadmission WHERE txhash = ?")) {
                select.setBytes(1, txHash.getBytes());
                try (ResultSet rs = select.executeQuery()) {
                    if (rs.next()) {
                        return new ActionAdmissionClaim(rs.getString(1), false, rs.getLong(2));
                    }
                }
            } catch (SQLException e) {
                throw new BlockStoreException(e);
            }
        }
        throw new BlockStoreException("actionadmission claim row vanished while claiming " + txHash);
    }

    @Override
    public boolean replaceActionAdmission(Sha256Hash txHash, String expectedOwner, String newOwner, long maxAgeMs)
            throws BlockStoreException {
        try (PreparedStatement s = getConnection().prepareStatement(
                "UPDATE actionadmission SET owner = ?, inserttime = ? WHERE txhash = ? AND owner = ? "
                        + "AND inserttime <= ?")) {
            long now = System.currentTimeMillis();
            s.setString(1, newOwner);
            s.setLong(2, now);
            s.setBytes(3, txHash.getBytes());
            s.setString(4, expectedOwner);
            s.setLong(5, now - maxAgeMs);
            return s.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void releaseActionAdmission(Sha256Hash txHash, String owner) throws BlockStoreException {
        try (PreparedStatement s = getConnection().prepareStatement(
                "DELETE FROM actionadmission WHERE txhash = ? AND owner = ?")) {
            s.setBytes(1, txHash.getBytes());
            s.setString(2, owner);
            s.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public String getActionAdmissionOwner(Sha256Hash txHash) throws BlockStoreException {
        try (PreparedStatement s = getConnection()
                .prepareStatement("SELECT owner FROM actionadmission WHERE txhash = ?")) {
            s.setBytes(1, txHash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public boolean assertActionAdmissionOwner(Sha256Hash txHash, String owner) throws BlockStoreException {
        try (PreparedStatement s = getConnection()
                .prepareStatement("SELECT owner FROM actionadmission WHERE txhash = ? FOR UPDATE")) {
            s.setBytes(1, txHash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() && owner.equals(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public boolean markActionPublished(Sha256Hash txHash, String owner, Sha256Hash blockHash)
            throws BlockStoreException {
        // inserttime restarts here so the stale-claim lease measures from
        // publication, not from the (possibly much earlier) admission.
        try (PreparedStatement s = getConnection().prepareStatement(
                "UPDATE actionadmission SET owner = 'PUBLISHED', blockhash = ?, inserttime = ? "
                        + "WHERE txhash = ? AND owner = ?")) {
            s.setBytes(1, blockHash == null ? null : blockHash.getBytes());
            s.setLong(2, System.currentTimeMillis());
            s.setBytes(3, txHash.getBytes());
            s.setString(4, owner);
            return s.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public boolean reclaimStalePublishedAction(Sha256Hash txHash, String newOwner, long maxAgeMs)
            throws BlockStoreException {
        // A PUBLISHED claim may only be retaken on authoritative evidence that
        // the original publication is no longer eligible:
        //  - its writing block is recorded invalidated (solid < 0) or was
        //    conflict-invalidated (chainlength < -1), or
        //  - a DROPPED claim has no recorded block, or that block is no longer
        //    eligible (missing/invalidated).
        // "confirmed = false" alone is NOT evidence: a valid block awaiting a
        // beacon for longer than the lease can still confirm afterwards, so
        // leasing it would publish the same action twice.
        //
        // A DROPPED claim whose block was re-adopted (confirmed again) keeps
        // its published ownership instead of being taken over by a retry.
        long now = System.currentTimeMillis();
        try (PreparedStatement restore = getConnection().prepareStatement(
                "UPDATE actionadmission a SET owner = 'PUBLISHED' WHERE a.txhash = ? AND a.owner = 'DROPPED' "
                        + "AND a.blockhash IS NOT NULL AND EXISTS (SELECT 1 FROM blocks b "
                        + "WHERE b.hash = a.blockhash AND b.confirmed = true)")) {
            restore.setBytes(1, txHash.getBytes());
            restore.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
        try (PreparedStatement s = getConnection().prepareStatement(
                "UPDATE actionadmission a SET owner = ?, inserttime = ? WHERE a.txhash = ? "
                        + "AND ((a.owner = 'PUBLISHED' AND a.blockhash IS NOT NULL AND a.inserttime <= ? "
                        + "AND EXISTS (SELECT 1 FROM blocks b WHERE b.hash = a.blockhash "
                        + "AND b.confirmed = false AND (b.solid < 0 OR b.chainlength < -1))) "
                        + "OR (a.owner = 'DROPPED' AND a.inserttime <= ? AND (a.blockhash IS NULL "
                        + "OR NOT EXISTS (SELECT 1 FROM blocks b WHERE b.hash = a.blockhash "
                        + "AND b.confirmed = true))))")) {
            s.setString(1, newOwner);
            s.setLong(2, now);
            s.setBytes(3, txHash.getBytes());
            s.setLong(4, now - maxAgeMs);
            s.setLong(5, now - maxAgeMs);
            return s.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public int invalidatePublishedActions(Block block) throws BlockStoreException {
        if (block == null || block.getTransactions() == null) {
            return 0;
        }
        try (PreparedStatement s = getConnection().prepareStatement(
                "UPDATE actionadmission SET owner = 'DROPPED', inserttime = ? WHERE owner = 'PUBLISHED' "
                        + "AND txhash = ? "
                        // Only the block that actually published the claim may
                        // drop it. An older unwound block must never invalidate
                        // a newer, still-live publication of the same action.
                        + "AND blockhash = ?")) {
            long now = System.currentTimeMillis();
            for (Transaction tx : block.getTransactions()) {
                s.setLong(1, now);
                s.setBytes(2, tx.getHash().getBytes());
                s.setBytes(3, block.getHash().getBytes());
                s.addBatch();
            }
            int rows = 0;
            for (int updated : s.executeBatch()) {
                if (updated > 0) {
                    rows += updated;
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public boolean adoptPublishedBlockFromStatus(Sha256Hash txHash) throws BlockStoreException {
        // Legacy rows were written before markActionPublished recorded the
        // block hash and could not be reclaimed or recognised as confirmed
        // residue. Prefer the transaction-status row; fall back to an output
        // row for a transaction whose status was never recorded.
        try {
            byte[] blockHash = null;
            try (PreparedStatement status = getConnection().prepareStatement(
                    "SELECT blockhash FROM transactionstatus WHERE txhash = ? AND blockhash IS NOT NULL")) {
                status.setBytes(1, txHash.getBytes());
                try (ResultSet rs = status.executeQuery()) {
                    if (rs.next()) {
                        blockHash = rs.getBytes(1);
                    }
                }
            }
            if (blockHash == null) {
                try (PreparedStatement outputs = getConnection().prepareStatement(
                        "SELECT o.blockhash FROM outputs o JOIN blocks b ON b.hash = o.blockhash "
                                + "WHERE o.hash = ? AND o.blockhash IS NOT NULL "
                                + "ORDER BY b.confirmed DESC LIMIT 1")) {
                    outputs.setBytes(1, txHash.getBytes());
                    try (ResultSet rs = outputs.executeQuery()) {
                        if (rs.next()) {
                            blockHash = rs.getBytes(1);
                        }
                    }
                }
            }
            if (blockHash == null) {
                // Inputless cancellations have neither a status row nor outputs.
                // Their transaction hash appears as the block's merkle root for
                // a singleton action block, so a bounded byte scan of the action
                // block types provides the publication evidence. Candidates are
                // re-verified by deserializing the block (a multi-tx block's
                // merkle root is not a transaction hash).
                java.util.List<Sha256Hash> candidates = new java.util.ArrayList<>();
                try (PreparedStatement scan = getConnection().prepareStatement(
                        "SELECT b.hash FROM blocks b WHERE b.blocktype IN "
                                + "('BLOCKTYPE_ORDER_OPEN','BLOCKTYPE_ORDER_CANCEL',"
                                + "'BLOCKTYPE_CONTRACT_EVENT','BLOCKTYPE_CONTRACTEVENT_CANCEL') "
                                // Block.writeHeader serializes the merkle root with
                                // getReversedBytes(); a singleton's root IS this
                                // transaction hash, so the stored bytes contain the
                                // reversed form. Search both spellings so older
                                // encodings are still found; the deserialization
                                // check below remains authoritative.
                                + "AND (position(CAST(? AS bytea) IN b.block) > 0 "
                                + "OR position(CAST(? AS bytea) IN b.block) > 0) "
                                + "ORDER BY b.confirmed DESC, b.height DESC LIMIT 20")) {
                    scan.setBytes(1, txHash.getBytes());
                    scan.setBytes(2, txHash.getReversedBytes());
                    try (ResultSet rs = scan.executeQuery()) {
                        while (rs.next()) {
                            candidates.add(Sha256Hash.wrap(rs.getBytes(1)));
                        }
                    }
                }
                for (Sha256Hash candidate : candidates) {
                    Block block = get(candidate);
                    if (block != null && block.getTransactions() != null
                            && block.getTransactions().stream()
                                    .anyMatch(tx -> txHash.equals(tx.getHash()))) {
                        blockHash = candidate.getBytes();
                        break;
                    }
                }
            }
            if (blockHash == null) {
                return false;
            }
            try (PreparedStatement update = getConnection().prepareStatement(
                    "UPDATE actionadmission SET blockhash = ? WHERE txhash = ? AND owner = 'PUBLISHED' "
                            + "AND blockhash IS NULL")) {
                update.setBytes(1, blockHash);
                update.setBytes(2, txHash.getBytes());
                return update.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public boolean isActionPublishedConfirmed(Sha256Hash txHash) throws BlockStoreException {
        try (PreparedStatement s = getConnection().prepareStatement(
                "SELECT 1 FROM actionadmission a JOIN blocks b ON b.hash = a.blockhash "
                        + "WHERE a.txhash = ? AND a.owner = 'PUBLISHED' AND b.confirmed = true LIMIT 1")) {
            s.setBytes(1, txHash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void resetActionAdmission(Sha256Hash txHash) throws BlockStoreException {
        try (PreparedStatement s = getConnection()
                .prepareStatement("DELETE FROM actionadmission WHERE txhash = ?")) {
            s.setBytes(1, txHash.getBytes());
            s.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void resetInvalidatedActionAdmission(Sha256Hash txHash) throws BlockStoreException {
        // Never delete a claim whose recorded block is confirmed or still a
        // live unconfirmed candidate: an older branch's unwind must not take
        // ownership away from a newer publication.
        try (PreparedStatement s = getConnection().prepareStatement(
                "DELETE FROM actionadmission a WHERE a.txhash = ? AND (a.blockhash IS NULL "
                        + "OR NOT EXISTS (SELECT 1 FROM blocks b WHERE b.hash = a.blockhash "
                        + "AND (b.confirmed = true OR (b.confirmed = false "
                        + "AND b.solid >= 0 AND b.chainlength >= -1))))")) {
            s.setBytes(1, txHash.getBytes());
            s.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public Sha256Hash getSpendPendingTxHash(UTXO utxo) throws BlockStoreException {
        try (PreparedStatement s = getConnection().prepareStatement(SELECT_OUTPUT_SPENDPENDINGTXHASH_SQL)) {
            s.setBytes(1, utxo.getTxHash().getBytes());
            s.setLong(2, utxo.getIndex());
            s.setBytes(3, utxo.getBlockHash().getBytes());
            try (ResultSet rs = s.executeQuery()) {
                if (rs.next()) {
                    byte[] owner = rs.getBytes(1);
                    return owner == null || owner.length == 0 ? null : Sha256Hash.wrap(owner);
                }
            }
            return null;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void insertSecuritySnapshot(SecuritySnapshot snapshot) throws BlockStoreException {
        String sql = "INSERT INTO security_snapshot (actionid, tokenid, recordchainlength, blockhash, holdercount, "
                + "totalamount, merkleroot, registrarsignature, createdtime) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (actionid) DO NOTHING";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            s.setString(1, snapshot.getActionId());
            s.setString(2, snapshot.getTokenId());
            s.setLong(3, snapshot.getRecordChainlength());
            s.setBytes(4, snapshot.getBlockHash() == null ? null : snapshot.getBlockHash().getBytes());
            s.setLong(5, snapshot.getHolderCount());
            s.setBytes(6, snapshot.getTotalAmount().toByteArray());
            s.setString(7, snapshot.getMerkleRoot());
            s.setString(8, snapshot.getRegistrarSignature());
            s.setLong(9, snapshot.getCreatedTime());
            s.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public SecuritySnapshot getSecuritySnapshot(String actionId) throws BlockStoreException {
        String sql = "SELECT actionid, tokenid, recordchainlength, blockhash, holdercount, totalamount, merkleroot, "
                + "registrarsignature, createdtime FROM security_snapshot WHERE actionid = ?";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            s.setString(1, actionId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return null;
                }
                SecuritySnapshot snapshot = new SecuritySnapshot();
                snapshot.setActionId(r.getString("actionid"));
                snapshot.setTokenId(r.getString("tokenid"));
                snapshot.setRecordChainlength(r.getLong("recordchainlength"));
                byte[] blockHash = r.getBytes("blockhash");
                snapshot.setBlockHash(blockHash == null ? null : Sha256Hash.wrap(blockHash));
                snapshot.setHolderCount(r.getLong("holdercount"));
                snapshot.setTotalAmount(new BigInteger(r.getBytes("totalamount")));
                snapshot.setMerkleRoot(r.getString("merkleroot"));
                snapshot.setRegistrarSignature(r.getString("registrarsignature"));
                snapshot.setCreatedTime(r.getLong("createdtime"));
                return snapshot;
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void insertSecurityEntitlements(List<SecurityEntitlement> entitlements) throws BlockStoreException {
        if (entitlements == null || entitlements.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO security_entitlement (actionid, addresshash, address, amount, proof, claimed, "
                + "claimblockhash, claimtxhash) VALUES (?, ?, ?, ?, ?, false, null, null) "
                + "ON CONFLICT (actionid, addresshash) DO NOTHING";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            for (SecurityEntitlement e : entitlements) {
                s.setString(1, e.getActionId());
                s.setString(2, e.getAddressHash());
                s.setString(3, e.getAddress());
                s.setBytes(4, e.getAmount().toByteArray());
                s.setString(5, e.getProof());
                s.addBatch();
            }
            s.executeBatch();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public List<SecurityEntitlement> getSecurityEntitlements(String actionId) throws BlockStoreException {
        List<SecurityEntitlement> list = new ArrayList<>();
        String sql = "SELECT actionid, addresshash, address, amount, proof, claimed, claimblockhash, claimtxhash "
                + "FROM security_entitlement WHERE actionid = ? ORDER BY addresshash";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            s.setString(1, actionId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    list.add(readEntitlement(r));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public SecurityEntitlement getSecurityEntitlement(String actionId, String addressHash)
            throws BlockStoreException {
        String sql = "SELECT actionid, addresshash, address, amount, proof, claimed, claimblockhash, claimtxhash "
                + "FROM security_entitlement WHERE actionid = ? AND addresshash = ?";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            s.setString(1, actionId);
            s.setString(2, addressHash);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? readEntitlement(r) : null;
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void markSecurityEntitlementClaimed(String actionId, String addressHash, Sha256Hash claimBlockHash,
            Sha256Hash claimTxHash) throws BlockStoreException {
        String sql = "UPDATE security_entitlement SET claimed = true, claimblockhash = ?, claimtxhash = ? "
                + "WHERE actionid = ? AND addresshash = ?";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            s.setBytes(1, claimBlockHash == null ? null : claimBlockHash.getBytes());
            s.setBytes(2, claimTxHash == null ? null : claimTxHash.getBytes());
            s.setString(3, actionId);
            s.setString(4, addressHash);
            s.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void unmarkSecurityEntitlementClaimed(String actionId, String addressHash) throws BlockStoreException {
        String sql = "UPDATE security_entitlement SET claimed = false, claimblockhash = null, claimtxhash = null "
                + "WHERE actionid = ? AND addresshash = ?";
        try (PreparedStatement s = getConnection().prepareStatement(sql)) {
            s.setString(1, actionId);
            s.setString(2, addressHash);
            s.executeUpdate();
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    private SecurityEntitlement readEntitlement(ResultSet r) throws SQLException {
        SecurityEntitlement e = new SecurityEntitlement();
        e.setActionId(r.getString("actionid"));
        e.setAddressHash(r.getString("addresshash"));
        e.setAddress(r.getString("address"));
        e.setAmount(new BigInteger(r.getBytes("amount")));
        e.setProof(r.getString("proof"));
        e.setClaimed(r.getBoolean("claimed"));
        byte[] blockHash = r.getBytes("claimblockhash");
        e.setClaimBlockHash(blockHash == null ? null : Sha256Hash.wrap(blockHash));
        byte[] txHash = r.getBytes("claimtxhash");
        e.setClaimTxHash(txHash == null ? null : Sha256Hash.wrap(txHash));
        return e;
    }

	@Override
	public void updateOrderConfirmedOnly(Sha256Hash blockhash, boolean confirm) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				"UPDATE orders SET confirmed = ? WHERE blockhash = ? AND collectinghash = ?")) {
			preparedStatement.setBoolean(1, confirm);
			preparedStatement.setBytes(2, blockhash.getBytes());
			preparedStatement.setBytes(3, Sha256Hash.ZERO_HASH.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateOrderDerivedFields(net.bigtai.core.OrderRecord order) throws BlockStoreException {
		if (order == null) {
			return;
		}
		String sql = getUpdate() + " orders SET offercoinvalue = ?, offertokenid = ?, targetcoinvalue = ?, "
				+ "targettokenid = ?, beneficiarypubkey = ?, validToTime = ?, validFromTime = ?, side = ?, "
				+ "beneficiaryaddress = ?, orderbasetoken = ?, price = ?, tokendecimals = ? "
				+ "WHERE blockhash = ? AND collectinghash = ?";
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setBigDecimal(1, new java.math.BigDecimal(order.getOfferValue()));
			preparedStatement.setString(2, order.getOfferTokenid());
			preparedStatement.setBigDecimal(3, order.getTargetValue() == null ? null
					: new java.math.BigDecimal(order.getTargetValue()));
			preparedStatement.setString(4, order.getTargetTokenid());
			preparedStatement.setBytes(5, order.getBeneficiaryPubKey());
			preparedStatement.setLong(6, order.getValidToTime());
			preparedStatement.setLong(7, order.getValidFromTime());
			preparedStatement.setString(8, order.getSide() == null ? null : order.getSide().name());
			preparedStatement.setString(9, order.getBeneficiaryAddress());
			preparedStatement.setString(10, order.getOrderBaseToken());
			preparedStatement.setBigDecimal(11, order.getPrice() == null ? null
					: new java.math.BigDecimal(order.getPrice()));
			preparedStatement.setInt(12, order.getTokenDecimals());
			preparedStatement.setBytes(13, order.getBlockHash().getBytes());
			preparedStatement.setBytes(14, order.getIssuingMatcherBlockHash() == null
					? Sha256Hash.ZERO_HASH.getBytes()
					: order.getIssuingMatcherBlockHash().getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public int clearOrderSettlementBySpender(Sha256Hash spenderBlockHash) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				"UPDATE orders SET spent = false, spenderblockhash = NULL WHERE spenderblockhash = ?")) {
			preparedStatement.setBytes(1, spenderBlockHash.getBytes());
			return preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void insertOrderResult(OrderExecutionResult record, Sha256Hash blockhash) throws BlockStoreException {
		if (record == null)
			return;

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_ORDER_RESULT_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());

			preparedStatement.setBoolean(2, record.isConfirmed());
			preparedStatement.setBoolean(3, record.isSpent());
			preparedStatement.setBytes(4,
					record.getSpenderBlockHash() != null ? record.getSpenderBlockHash().getBytes() : null);
			preparedStatement.setBytes(5, record.toByteArray());
			preparedStatement.setBytes(6,
					record.getPrevblockhash() != null ? record.getPrevblockhash().getBytes() : null);
			preparedStatement.setLong(7, record.getTime());
			preparedStatement.setLong(8, -1);
			preparedStatement.setLong(9, record.getChainlength());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);

		}

	}

	@Override
	public void updateOrderResultSpent(Sha256Hash blockhash, Sha256Hash spentBlock, boolean spent)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				getUpdate() + " orderresult SET spent = ?, spenderblockhash = ? " + " WHERE blockhash = ? ")) {

			preparedStatement.setBoolean(1, spent);
			preparedStatement.setBytes(2, spentBlock != null ? spentBlock.getBytes() : null);
			preparedStatement.setBytes(3, blockhash.getBytes());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateOrderResultConfirmed(Sha256Hash record, boolean confirm) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_ORDERRESULT_CONFIRMED_SQL)) {

			preparedStatement.setBoolean(1, confirm);
			preparedStatement.setBytes(2, record.getBytes());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Orderresult getOrderResult(Sha256Hash blockhash) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_ORDERRESULT_HASH_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return setOrderresult(resultSet);

			}
			return Orderresult.zeroOrderresult();

		} catch (Exception e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Orderresult> getOrderresultWithPrev(Sha256Hash prevhash) throws BlockStoreException {
		// one of the block is spent then, return Sha256Hash, otherwise null
		List<Orderresult> re = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_ORDERRESULT_PREV_HASH_SQL)) {

			preparedStatement.setBytes(1, prevhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				re.add(setOrderresult(resultSet));
			}
			return re;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Orderresult getMaxRewardChainlengthOrderresult() throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_ORDER_RESULT_MAX_CHAINLENGTH_SQL)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return setOrderresult(resultSet);
			} else
				return Orderresult.zeroOrderresult();

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public Orderresult getMaxConfirmedOrderresult() throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_ORDERRESULT_MAX_CONFIRMED_SQL)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				return setOrderresult(resultSet);
			}
			return Orderresult.zeroOrderresult();

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
		//
	}

	@Override
	public List<Orderresult> getLowerConfirmedOrderresult(long chainlength) throws BlockStoreException {
		List<Orderresult> result = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_ORDERRESULT_LOWER_CONFIRMED_SQL)) {
			preparedStatement.setLong(1, chainlength);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				result.add(setOrderresult(resultSet));
			}
			return result;

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
		//
	}

	private Orderresult setOrderresult(ResultSet resultSet) throws SQLException {
		return new Orderresult(Sha256Hash.wrap(resultSet.getBytes("blockhash")), resultSet.getBoolean("confirmed"),
				resultSet.getBoolean("spent"), Sha256Hash.wrap(resultSet.getBytes("prevblockhash")),
				Sha256Hash.wrap(resultSet.getBytes("spenderblockhash")), resultSet.getBytes("orderresult"),
				resultSet.getLong("rewardchainlength"), resultSet.getLong("chainlength"), resultSet.getLong("inserttime"));

	}

	@Override
	public void updateOrderresultChainlength(Sha256Hash blockhash, long rewardchainlength) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_ORDERRESULT_CHAINLENGTH_SQL)) {
			preparedStatement.setLong(1, rewardchainlength);
			preparedStatement.setBytes(2, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}
}
