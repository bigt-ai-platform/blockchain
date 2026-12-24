package net.bigtai.store;

import java.math.BigInteger;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.core.ContractEventCancel;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.ProtocolException;
import net.bigtai.exception.VerificationException;
import net.bigtai.l1.contract.data.Contractresult;

/**
 * Contract/EVM storage shared by the l1-order and l1-contract runtimes. The
 * core {@link PostgreSQLFullBlockStore} stays chain-agnostic; only stores that
 * provision the contract domain extend this class.
 */
public abstract class ContractStoreBase extends PostgreSQLFullBlockStore implements ContractBlockStore {

	protected final String INSERT_CONTRACT_EVENT_SQL = getInsert()
			+ "  INTO contractevent (blockhash, contracttokenid, confirmed, spent, spenderblockhash, "
			+ "targetcoinvalue, targettokenid,    beneficiaryaddress, collectinghash) "
			+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?,?)" + duplicateInsert();
	protected final String CONTRACT_TEMPLATE = " blockhash, collectinghash, contracttokenid, confirmed, spent, spenderblockhash,  "
			+ "targetcoinvalue, targettokenid,    beneficiaryaddress";

	protected final String SELECT_PREV_CONTRACT_SQL = "SELECT " + CONTRACT_TEMPLATE
			+ " FROM contractevent WHERE contracttokenid = ? AND  collectinghash=? ";

	protected final String SELECT_CONTRACT_SQL = "SELECT " + CONTRACT_TEMPLATE
			+ " FROM contractevent WHERE blockhash = ? AND  collectinghash=? ";
	protected final String SELECT_OPEN_CONTRACT_EVENT_SQL = "SELECT " + CONTRACT_TEMPLATE
			+ " FROM contractevent WHERE confirmed=true AND spent=false AND targettokenid= ? ";

	protected final String UPDATE_CONTRACTRESULT_CONFIRMED_SQL = getUpdate() + " contractresult SET confirmed = ? "
			+ " WHERE blockhash = ?";

	protected final String INSERT_CONTRACT_RESULT_SQL = getInsert()
			+ "  INTO contractresult (blockhash,  contracttokenid, confirmed, spent, spenderblockhash, "
			+ " contractresult, prevblockhash, inserttime, rewardchainlength,chainlength) "
			+ " VALUES (?, ?, ?, ?, ?, ?,?,?,?,?)" + duplicateInsert();
	protected final String SELECT_CONTRACTRESULT = "SELECT  blockhash,  contracttokenid, confirmed, spent, spenderblockhash,  "
			+ " contractresult, prevblockhash, inserttime, rewardchainlength, chainlength" + " FROM contractresult ";
	protected final String SELECT_CONTRACTRESULT_HASH_SQL = SELECT_CONTRACTRESULT + "  WHERE blockhash=?   ";
	protected final String SELECT_CONTRACTRESULT_PREV_HASH_SQL = SELECT_CONTRACTRESULT + "  WHERE prevblockhash=?   ";

	protected final String SELECT_CONTRACTRESULT_MAX_CHAINLENGTH_SQL = SELECT_CONTRACTRESULT
			+ " WHERE confirmed = true and contracttokenid=?  and spent=false  and rewardchainlength >0 order by chainlength desc, blockhash asc limit 1 ";
	protected final String SELECT_CONTRACTRESULT_MAX_CONFIRMED_SQL = SELECT_CONTRACTRESULT
			+ " WHERE confirmed = true and contracttokenid=?   order by chainlength desc, blockhash asc limit 1   ";
	protected final String SELECT_CONTRACTRESULT_LOWER_CONFIRMED_SQL = SELECT_CONTRACTRESULT
			+ " WHERE rewardchainlength < 0 and  confirmed = true and contracttokenid=? and chainlength <=?   ";

	protected final String UPDATE_CONTRACTRESULT_CHAINLENGTH_SQL = getUpdate()
			+ " contractresult SET rewardchainlength = ?   WHERE blockhash = ?";

	protected final String INSERT_EVM_RECEIPT_SQL = getInsert() + "  INTO evm_receipt (blockhash, contracttokenid, "
			+ " receipt, inserttime) " + " VALUES (?, ?, ?, ?)" + duplicateInsert();
	protected final String SELECT_EVM_RECEIPT_SQL = "SELECT contracttokenid, receipt FROM evm_receipt WHERE blockhash = ?";
	protected final String SELECT_EVM_RECEIPTS_BY_TOKEN_SQL = "SELECT receipt FROM evm_receipt WHERE contracttokenid = ? ORDER BY inserttime DESC";


	protected final String CONTRACTEVENTCANCEL_UPDATE_SPENT_SQL = "UPDATE contracteventcancel SET spent = ?, spenderblockhash=?  WHERE blockhash = ? ";
	protected final String SELECT_CONTRACTEVENTCANCEL_BY_EVENT_SQL =
			"SELECT blockhash FROM contracteventcancel WHERE eventblockhash = ?";
	protected final String INSERT_CONTRACTEVENTCANCEL_SQL = getInsert()
			+ " INTO contracteventcancel (blockhash, eventblockhash, confirmed, spent, spenderblockhash, time) "
			+ " VALUES (?, ?, ?, ?, ?, ?)" + duplicateInsert();

    protected ContractStoreBase(net.bigtai.params.NetworkParameters params, java.sql.Connection conn) {
        super(params, conn);
    }

	@Override
	public void updateContractEventCancelSpent(Set<Sha256Hash> cancels, Sha256Hash blockhash, Boolean spent)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(CONTRACTEVENTCANCEL_UPDATE_SPENT_SQL)) {
			for (Sha256Hash o : cancels) {
				preparedStatement.setBoolean(1, spent);
				preparedStatement.setBytes(2, blockhash != null ? blockhash.getBytes() : null);
				preparedStatement.setBytes(3, o.getBytes());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void insertContractEvent(Collection<ContractEventRecord> records) throws BlockStoreException {
		if (records == null)
			return;

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_CONTRACT_EVENT_SQL)) {
			for (ContractEventRecord record : records) {
				preparedStatement.setBytes(1, record.getBlockHash().getBytes());

				preparedStatement.setString(2, record.getContractTokenid());
				preparedStatement.setBoolean(3, record.isConfirmed());
				preparedStatement.setBoolean(4, record.isSpent());
				preparedStatement.setBytes(5,
						record.getSpenderBlockHash() != null ? record.getSpenderBlockHash().getBytes() : null);
				preparedStatement.setBytes(6, record.getTargetValue().toByteArray());
				preparedStatement.setString(7, record.getTargetTokenid());
				preparedStatement.setString(8, record.getBeneficiaryAddress());
				preparedStatement.setBytes(9, record.getCollectinghash().getBytes());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();

		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);

		}

	}

	@Override
	public void updateContractEventBlockhash(Sha256Hash blockhash, Sha256Hash collectinghash, boolean confirm,
			boolean spent, Sha256Hash spenderBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(getUpdate() + " contractevent SET spent = ?, spenderblockhash = ?, confirmed =? "
						+ " WHERE collectinghash=? and blockhash=? ")) {

			preparedStatement.setBoolean(1, spent);
			preparedStatement.setBytes(2, spenderBlockHash != null ? spenderBlockHash.getBytes() : null);
			preparedStatement.setBoolean(3, confirm);
			preparedStatement.setBytes(4, collectinghash.getBytes());
			preparedStatement.setBytes(5, blockhash.getBytes());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateContractEventPrevhash(Sha256Hash collectinghash, boolean confirm, boolean spent,
			Sha256Hash spenderBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(getUpdate()
				+ " contractevent SET spent = ?, spenderblockhash = ?, confirmed =? " + " WHERE collectinghash=?   ")) {
			preparedStatement.setBoolean(1, spent);
			preparedStatement.setBytes(2, spenderBlockHash != null ? spenderBlockHash.getBytes() : null);
			preparedStatement.setBoolean(3, confirm);
			preparedStatement.setBytes(4, collectinghash.getBytes());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateContractEventSpent(Collection<ContractEventRecord> records) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(getUpdate() + " contractevent SET spent = ?, spenderblockhash = ? , confirmed=?"
						+ " WHERE blockhash = ? and collectinghash=? ")) {

			for (ContractEventRecord o : records) {
				preparedStatement.setBoolean(1, o.isSpent());
				preparedStatement.setBytes(2,
						o.getSpenderBlockHash() != null ? o.getSpenderBlockHash().getBytes() : null);
				preparedStatement.setBoolean(3, o.isConfirmed());
				preparedStatement.setBytes(4, o.getBlockHash().getBytes());
				preparedStatement.setBytes(5, o.getCollectinghash().getBytes());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Map<Sha256Hash, ContractEventRecord> getContractEventPrev(String contractid, Sha256Hash prevHash)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_PREV_CONTRACT_SQL)) {
			preparedStatement.setString(1, contractid);
			preparedStatement.setBytes(2, prevHash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			Map<Sha256Hash, ContractEventRecord> list = new HashMap<>();
			while (resultSet.next()) {
				ContractEventRecord contractEventRecord = setContractEventRecord(resultSet);
				list.put(contractEventRecord.getBlockHash(), contractEventRecord);
			}
			return list;

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<ContractEventRecord> getContractEvents(Sha256Hash hash) throws BlockStoreException {
		List<ContractEventRecord> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("SELECT " + CONTRACT_TEMPLATE + " FROM contractevent WHERE  blockhash = ?   ")) {
			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();

			while (resultSet.next()) {
				list.add(setContractEventRecord(resultSet));
			}
			return list;

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<ContractEventRecord> getContractEventsByToken(String contracttokenid) throws BlockStoreException {
		List<ContractEventRecord> list = new ArrayList<>();
		if (contracttokenid == null) {
			return list;
		}
		try (PreparedStatement preparedStatement = getConnection().prepareStatement("SELECT " + CONTRACT_TEMPLATE
				+ " FROM contractevent WHERE md5(contracttokenid) = md5(cast(? as text)) ORDER BY blockhash, collectinghash")) {
			preparedStatement.setString(1, contracttokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				list.add(setContractEventRecord(resultSet));
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public ContractEventRecord getContractEvent(Sha256Hash blockhash, Sha256Hash collectinghash)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_CONTRACT_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			preparedStatement.setBytes(2, collectinghash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();

			if (resultSet.next()) {
				return setContractEventRecord(resultSet);
			}
			return null;

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void insertContractResult(ContractExecutionResult record, Sha256Hash blockhash) throws BlockStoreException {
		if (record == null)
			return;

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_CONTRACT_RESULT_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			preparedStatement.setString(2, record.getContracttokenid());
			preparedStatement.setBoolean(3, record.isConfirmed());
			preparedStatement.setBoolean(4, record.isSpent());
			preparedStatement.setBytes(5,
					record.getSpenderBlockHash() != null ? record.getSpenderBlockHash().getBytes() : null);
			preparedStatement.setBytes(6, record.toByteArray());
			preparedStatement.setBytes(7,
					record.getPrevblockhash() != null ? record.getPrevblockhash().getBytes() : null);
			preparedStatement.setLong(8, record.getTime());
			preparedStatement.setLong(9, -1);
			preparedStatement.setLong(10, record.getChainlength());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);

		}

	}

	@Override
	public void insertEVMReceipt(Sha256Hash blockhash, String contracttokenid, byte[] receipt)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_EVM_RECEIPT_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			preparedStatement.setString(2, contracttokenid);
			preparedStatement.setBytes(3, receipt);
			preparedStatement.setLong(4, Utils.currentTimeSeconds());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);
		}
	}

	@Override
	public byte[] getEVMReceipt(Sha256Hash blockhash) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_EVM_RECEIPT_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			try (ResultSet rs = preparedStatement.executeQuery()) {
				if (rs.next()) {
					return rs.getBytes(2);
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return null;
	}

	@Override
	public List<byte[]> getEVMReceiptsByToken(String contracttokenid) throws BlockStoreException {
		List<byte[]> receipts = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_EVM_RECEIPTS_BY_TOKEN_SQL)) {
			preparedStatement.setString(1, contracttokenid);
			try (ResultSet rs = preparedStatement.executeQuery()) {
				while (rs.next()) {
					receipts.add(rs.getBytes(1));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return receipts;
	}

	@Override
	public void updateContractResultSpent(Sha256Hash contractResult, Sha256Hash spentBlock, boolean spent)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				getUpdate() + " contractresult SET spent = ?, spenderblockhash = ? " + " WHERE blockhash = ? ")) {

			preparedStatement.setBoolean(1, spent);
			preparedStatement.setBytes(2, spentBlock != null ? spentBlock.getBytes() : null);
			preparedStatement.setBytes(3, contractResult.getBytes());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateContractResultConfirmed(Sha256Hash record, boolean confirm) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(UPDATE_CONTRACTRESULT_CONFIRMED_SQL)) {

			preparedStatement.setBoolean(1, confirm);
			preparedStatement.setBytes(2, record.getBytes());
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Contractresult getContractresult(Sha256Hash blockhash) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_CONTRACTRESULT_HASH_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return setContractresult(resultSet);

			}
			return Contractresult.firstContractresult();

		} catch (Exception e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Contractresult> getContractresultWithPrev(Sha256Hash prev) throws BlockStoreException {

		List<Contractresult> re = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_CONTRACTRESULT_PREV_HASH_SQL)) {
			preparedStatement.setBytes(1, prev.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				re.add(setContractresult(resultSet));
			}
			return re;

		} catch (Exception e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Sha256Hash> getContractEventCancelBlockHashes(Sha256Hash eventBlockHash) throws BlockStoreException {
		List<Sha256Hash> hashes = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_CONTRACTEVENTCANCEL_BY_EVENT_SQL)) {
			preparedStatement.setBytes(1, eventBlockHash.getBytes());
			try (ResultSet resultSet = preparedStatement.executeQuery()) {
				while (resultSet.next()) {
					hashes.add(Sha256Hash.wrap(resultSet.getBytes(1)));
				}
			}
			return hashes;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void insertContractEventCancel(ContractEventCancel orderCancel) throws BlockStoreException {
		// As with ordercancel, `confirmed` here is a legacy row-validity flag:
		// the row is inserted by connect once the cancel block is connected and
		// is always true. Chain confirmation comes from the block evaluation /
		// reward ancestry, not this column. Repeated connect is idempotent
		// (duplicate primary key is ignored).

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_CONTRACTEVENTCANCEL_SQL)) {
			// "blockhash, eventblockhash, confirmed, spent, spenderblockhash,time";
			preparedStatement.setBytes(1, orderCancel.getBlockHash().getBytes());
			preparedStatement.setBytes(2, orderCancel.getEventBlockHash().getBytes());
			preparedStatement.setBoolean(3, true);
			preparedStatement.setBoolean(4, orderCancel.isSpent());
			preparedStatement.setBytes(5,
					orderCancel.getSpenderBlockHash() != null ? orderCancel.getSpenderBlockHash().getBytes() : null);
			preparedStatement.setLong(6, orderCancel.getTime());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);

		}
		//
	}

	@Override
	public Contractresult getMaxRewardChainlengthContractresult(String contracttokenid) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_CONTRACTRESULT_MAX_CHAINLENGTH_SQL)) {
			preparedStatement.setString(1, contracttokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				return setContractresult(resultSet);
			}
			return Contractresult.firstContractresult();

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public Contractresult getMaxConfirmedContractresult(String contracttokenid) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_CONTRACTRESULT_MAX_CONFIRMED_SQL)) {
			preparedStatement.setString(1, contracttokenid);
			ResultSet resultSet = preparedStatement.executeQuery();

			while (resultSet.next()) {
				return setContractresult(resultSet);
			}
			return Contractresult.firstContractresult();

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<Contractresult> getLowerConfirmedContractresult(String contracttokenid, long chainlenght)
			throws BlockStoreException {
		List<Contractresult> result = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_CONTRACTRESULT_LOWER_CONFIRMED_SQL)) {
			preparedStatement.setString(1, contracttokenid);
			preparedStatement.setLong(2, chainlenght);
			ResultSet resultSet = preparedStatement.executeQuery();

			while (resultSet.next()) {
				result.add(setContractresult(resultSet));
			}
			return result;

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<ContractEventRecord> getContractEventRecordOpen(String tokenid) throws BlockStoreException {
		List<ContractEventRecord> result = new ArrayList<>();

		String sql = SELECT_OPEN_CONTRACT_EVENT_SQL + " ORDER BY blockhash, collectinghash ";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			// log.debug(sql);
			preparedStatement.setString(1, tokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				ContractEventRecord c = setContractEventRecord(resultSet);
				result.add(c);
			}
			return result;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} catch (ProtocolException e) {
			// Corrupted database.
			throw new BlockStoreException(e);
		} catch (VerificationException e) {
			// Should not be able to happen unless the database contains bad
			// blocks.
			throw new BlockStoreException(e);
		}

	}

	private ContractEventRecord setContractEventRecord(ResultSet resultSet) throws SQLException {
		return new ContractEventRecord(Sha256Hash.wrap(resultSet.getBytes("blockhash")),
				Sha256Hash.wrap(resultSet.getBytes("collectinghash")), resultSet.getString("contractTokenid"),
				resultSet.getBoolean("confirmed"), resultSet.getBoolean("spent"),
				resultSet.getBytes("spenderblockhash") == null ? null
						: Sha256Hash.wrap(resultSet.getBytes("spenderblockhash")),
				new BigInteger(resultSet.getBytes("targetcoinvalue")), resultSet.getString("targetTokenid"),
				resultSet.getString("beneficiaryaddress"));

	}

	private Contractresult setContractresult(ResultSet resultSet) throws SQLException {
		return new Contractresult(Sha256Hash.wrap(resultSet.getBytes("blockhash")), resultSet.getBoolean("confirmed"),
				resultSet.getBoolean("spent"), Sha256Hash.wrap(resultSet.getBytes("prevblockhash")),
				Sha256Hash.wrap(resultSet.getBytes("spenderblockhash")), resultSet.getBytes("contractresult"),
				resultSet.getString("contracttokenid"), resultSet.getLong("rewardchainlength"),
				resultSet.getLong("chainlength"), resultSet.getLong("inserttime"));

	}

	@Override
	public void updateContractresultChainlength(Sha256Hash blockhash, long rewardchainlength) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(UPDATE_CONTRACTRESULT_CHAINLENGTH_SQL)) {
			preparedStatement.setLong(1, rewardchainlength);
			preparedStatement.setBytes(2, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

    private static final String CREATE_CONTRACT_EVENT_TABLE = "CREATE TABLE contractevent (\n"
            + "    blockhash BYTEA NOT NULL,\n" 
            + "    collectinghash BYTEA NOT NULL,\n" 
            + "    contracttokenid TEXT NOT NULL,\n" 
             + "   targetcoinvalue BYTEA,\n" 
            + "    targettokenid TEXT,\n" 
                // public address  will receive the targettokens
                // on completion or returned   tokens on cancels 
            + "    beneficiaryaddress varchar(255) NOT NULL,\n" 
            // true if a order block of this order is confirmed
            + "    confirmed boolean NOT NULL,\n" 
            // true if used by a confirmed  block (either
            // returned or used for another  )
            + "    spent boolean NOT NULL,\n" 
            + "    spenderblockhash  BYTEA,\n" 
            + "    CONSTRAINT contractevent_pk PRIMARY KEY (blockhash, collectinghash) "
            + "  \n" + ") \n";

    private static final String CREATE_CONTRACTEVENT_CANCEL_TABLE = "CREATE TABLE contracteventcancel (\n"
            + "   blockhash BYTEA NOT NULL,\n" 
            + "   eventblockhash BYTEA NOT NULL,\n"
            + "   confirmed boolean NOT NULL,\n" 
            + "   spent boolean NOT NULL,\n"
            + "   spenderblockhash BYTEA,\n" 
            + "   time bigint NOT NULL,\n"
            + "   PRIMARY KEY (blockhash) )";

    // the contract execution result
    private static final String CREATE_CONTRACT_RESULT_TABLE = "CREATE TABLE contractresult (\n"
            + "   blockhash BYTEA NOT NULL,\n"  
            + "   contracttokenid TEXT  NOT NULL,\n" 
            + "   contractresult BYTEA NOT NULL,\n" 
            + "   prevblockhash BYTEA NOT NULL,\n" 
            + "   confirmed boolean NOT NULL,\n" 
            + "   spent boolean NOT NULL,\n"
            + "   spenderblockhash BYTEA,\n" 
            + "    rewardchainlength bigint NOT NULL,\n"
            + "   chainlength bigint NOT NULL,\n" 
            + "    inserttime bigint NOT NULL,\n"
            + "   PRIMARY KEY (blockhash) )";

    // one EVM receipt per EVM transaction block (EVM world state is persisted
    // in the contractresult blob as the engine's extraData)
    private static final String CREATE_EVM_RECEIPT_TABLE = "CREATE TABLE IF NOT EXISTS evm_receipt (\n"
            + "   blockhash BYTEA NOT NULL,\n"  
            + "   contracttokenid TEXT  NOT NULL,\n" 
            + "   receipt BYTEA NOT NULL,\n" 
            + "   inserttime bigint NOT NULL,\n"
            + "   PRIMARY KEY (blockhash) )";


    private static final String CREATE_CONTRACT_EVENT_CONTRACTTOKENID_TABLE_INDEX = "CREATE INDEX contractevent_contracttokenid_idx ON contractevent (md5(contracttokenid)) ";
    private static final String CREATE_CONTRACT_EVENT_COLLECTINGHASH_TABLE_INDEX = "CREATE INDEX contractevent_collectinghash_idx ON contractevent (collectinghash)";
    private static final String CREATE_CONTRACT_EXECUTION_CONTRACTTOKENID_TABLE_INDEX = "CREATE INDEX contractresult_contracttokenid_idx ON contractresult (md5(contracttokenid)) ";

    @Override
    protected java.util.List<String> getCreateTablesSQL2() {
        java.util.List<String> sqlStatements = super.getCreateTablesSQL2();
        sqlStatements.add(CREATE_CONTRACT_EVENT_TABLE);
        sqlStatements.add(CREATE_CONTRACTEVENT_CANCEL_TABLE);
        sqlStatements.add(CREATE_CONTRACT_RESULT_TABLE);
        sqlStatements.add(CREATE_EVM_RECEIPT_TABLE);
        return sqlStatements;
    }

    @Override
    protected java.util.List<String> getCreateIndexesSQL2() {
        java.util.List<String> sqlStatements = super.getCreateIndexesSQL2();
        sqlStatements.add(CREATE_CONTRACT_EVENT_CONTRACTTOKENID_TABLE_INDEX);
        sqlStatements.add(CREATE_CONTRACT_EVENT_COLLECTINGHASH_TABLE_INDEX);
        sqlStatements.add(CREATE_CONTRACT_EXECUTION_CONTRACTTOKENID_TABLE_INDEX);
        return sqlStatements;
    }

    /**
     * Existing order databases predate the contract domain (or predate the
     * l1-prediction merge). Provision the contract tables once; fresh stores
     * already created them via {@link #create()}.
     */
    @Override
    protected void ensureContractTables() throws BlockStoreException, SQLException {
        if (tableExists("contractevent")) {
            return;
        }
        java.util.List<String> tables = new java.util.ArrayList<String>();
        tables.add(CREATE_CONTRACT_EVENT_TABLE);
        tables.add(CREATE_CONTRACTEVENT_CANCEL_TABLE);
        tables.add(CREATE_CONTRACT_RESULT_TABLE);
        tables.add(CREATE_EVM_RECEIPT_TABLE);
        updateTables(tables);
        java.util.List<String> indexes = new java.util.ArrayList<String>();
        indexes.add(CREATE_CONTRACT_EVENT_CONTRACTTOKENID_TABLE_INDEX);
        indexes.add(CREATE_CONTRACT_EVENT_COLLECTINGHASH_TABLE_INDEX);
        indexes.add(CREATE_CONTRACT_EXECUTION_CONTRACTTOKENID_TABLE_INDEX);
        updateTables(indexes);
        log.info("contract tables: provisioned contractevent/contractresult on this store");
    }


    @Override
    protected java.util.List<String> getDropTablesSQL() {
        java.util.List<String> sqlStatements = super.getDropTablesSQL();
        sqlStatements.add("DROP TABLE IF EXISTS contractevent");
        sqlStatements.add("DROP TABLE IF EXISTS contracteventcancel");
        sqlStatements.add("DROP TABLE IF EXISTS contractresult");
        sqlStatements.add("DROP TABLE IF EXISTS evm_receipt");
        return sqlStatements;
    }

}
