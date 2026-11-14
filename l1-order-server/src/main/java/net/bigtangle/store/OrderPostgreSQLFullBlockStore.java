/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.store;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import net.bigtangle.core.SecurityEntitlement;
import net.bigtangle.core.SecuritySnapshot;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.params.NetworkParameters;

/**
 * PostgreSQL store provisioned for the <b>order</b> domain: the shared core
 * tables, the order-matching tables (orders, ordercancel, matching,
 * orderresult, paymultisign, price/ticker), the contract tables
 * (contractevent, contracteventcancel, contractresult) used by the prediction
 * market engine and the security snapshot/entitlement tables owned by
 * l1-order.
 */
public class OrderPostgreSQLFullBlockStore extends PostgreSQLFullBlockStore implements OrderBlockStore {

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
        sql.add(CREATE_SECURITY_SNAPSHOT_TABLE);
        sql.add(CREATE_SECURITY_ENTITLEMENT_TABLE);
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
    public void updateDatabse() throws BlockStoreException, SQLException {
        super.updateDatabse();
        // Existing order databases predate the security tables.
        updateTables(List.of(CREATE_SECURITY_SNAPSHOT_TABLE, CREATE_SECURITY_ENTITLEMENT_TABLE,
                CREATE_SECURITY_ENTITLEMENT_ACTION_INDEX, CREATE_SECURITY_SNAPSHOT_TOKEN_INDEX));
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
}
