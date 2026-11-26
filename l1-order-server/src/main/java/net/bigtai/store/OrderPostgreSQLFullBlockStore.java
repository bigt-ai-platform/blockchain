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

import net.bigtai.core.OrderExecutionResult;
import net.bigtai.core.SecurityEntitlement;
import net.bigtai.core.SecuritySnapshot;
import net.bigtai.core.Sha256Hash;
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
public class OrderPostgreSQLFullBlockStore extends ContractStoreBase implements OrderBlockStore {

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
