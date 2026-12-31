/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.store;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.annotation.Nullable;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.MultiSign;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.OutputsMulti;
import net.bigtai.core.PayMultiSign;
import net.bigtai.core.PayMultiSignAddress;
import net.bigtai.core.Sha256Hash;
import java.util.HashMap;
import java.util.Map;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Token;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.UTXOProviderException;
import net.bigtai.exception.ProtocolException;
import net.bigtai.exception.VerificationException;
import net.bigtai.ordermatch.AVGMatchResult;
import net.bigtai.ordermatch.MatchLastdayResult;
import net.bigtai.ordermatch.MatchResult;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.data.BatchBlock;
import net.bigtai.server.data.ChainBlockQueue;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.service.AncestryFold;
/**
 * <p>
 * A generic full block store for a relational database. This generic class
 * requires certain table structures for the block store.
 * </p>
 * 
 */
public abstract class DatabaseFullBlockStore extends DatabaseFullBlockStoreBase
		implements BlockStoreInterface.ValidationAncestryReader, StakeEligibilityReader {

	/**
	 * <p>
	 * Create a new DatabaseFullBlockStore, using the full connection URL instead of
	 * a hostname and password, and optionally allowing a schema to be specified.
	 * </p>
	 */
	public DatabaseFullBlockStore(NetworkParameters params, Connection conn) {
		super(params, conn);
	}

	@Override
	public List<MultiSignAddress> getMultiSignAddressListByTokenidAndBlockHashHex(String tokenid,
			Sha256Hash prevblockhash) throws BlockStoreException {

		List<MultiSignAddress> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_MULTISIGNADDRESS_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.setBytes(2, prevblockhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				String tokenid0 = resultSet.getString("tokenid");
				String address = resultSet.getString("address");
				String pubKeyHex = resultSet.getString("pubKeyHex");
				MultiSignAddress multiSignAddress = new MultiSignAddress(tokenid0, address, pubKeyHex);
				int posIndex = resultSet.getInt("posIndex");
				multiSignAddress.setPosIndex(posIndex);
				int tokenHolder = resultSet.getInt("tokenHolder");
				multiSignAddress.setTokenHolder(tokenHolder);
				// TODO if(multiSignAddress.getTokenHolder() > 0)
				list.add(multiSignAddress);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void insertMultiSignAddress(MultiSignAddress multiSignAddress) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_MULTISIGNADDRESS_SQL)) {
			preparedStatement.setString(1, multiSignAddress.getTokenid());
			preparedStatement.setString(2, multiSignAddress.getAddress());
			preparedStatement.setString(3, multiSignAddress.getPubKeyHex());
			preparedStatement.setInt(4, multiSignAddress.getPosIndex());
			preparedStatement.setBytes(5, multiSignAddress.getBlockhash().getBytes());
			preparedStatement.setInt(6, multiSignAddress.getTokenHolder());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			if (!(getDuplicateKeyErrorCode().equals(e.getSQLState())))
				throw new BlockStoreException(e);
		}
		//
	}

	@Override
	public Token getCalMaxTokenIndex(String tokenid) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(COUNT_TOKENSINDEX_SQL)) {
			preparedStatement.setString(1, tokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			Token tokens = new Token();
			if (resultSet.next()) {
				tokens.setBlockHash(Sha256Hash.wrap(resultSet.getBytes("blockhash")));
				tokens.setTokenindex(resultSet.getInt("tokenindex"));
				return tokens;
			} else {
				// tokens.setBlockhash("");
				tokens.setTokenindex(-1);
			}
			return tokens;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Token getTokenByBlockHash(Sha256Hash blockhash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKEN_SQL)) {

			preparedStatement.setBytes(1, blockhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			Token tokens = null;
			if (resultSet.next()) {
				tokens = new Token();
				setToken(resultSet, tokens);
			}
			return tokens;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<Token> getTokenID(String tokenid) throws BlockStoreException {
		List<Token> list = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKENID_SQL)) {
			preparedStatement.setString(1, tokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Token tokens = new Token();
				setToken(resultSet, tokens);
				list.add(tokens);
			}
			return list;
		} catch (Exception ex) {

			throw new BlockStoreException(ex);

		}

	}

	@Override
	public List<MultiSign> getMultiSignListByAddress(String address) throws BlockStoreException {
		List<MultiSign> list = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_MULTISIGN_ADDRESS_SQL)) {
			preparedStatement.setString(1, address);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				setMultisign(list, resultSet);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	private void setMultisign(List<MultiSign> list, ResultSet resultSet) throws SQLException {
		String id = resultSet.getString("id");
		String tokenid = resultSet.getString("tokenid");
		long tokenindex = resultSet.getLong("tokenindex");
		String address0 = resultSet.getString("address");
		byte[] blockhash = resultSet.getBytes("blockhash");
		int sign = resultSet.getInt("sign");

		MultiSign multiSign = new MultiSign();
		multiSign.setId(id);
		multiSign.setTokenindex(tokenindex);
		multiSign.setTokenid(tokenid);
		multiSign.setAddress(address0);
		multiSign.setBlockbytes(blockhash);
		multiSign.setSign(sign);

		list.add(multiSign);
	}

	public List<MultiSign> getMultiSignListByTokenidAndAddress(final String tokenid, String address)
			throws BlockStoreException {
		List<MultiSign> list = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_MULTISIGN_TOKENID_ADDRESS_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.setString(2, address);

			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				setMultisign(list, resultSet);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<MultiSign> getMultiSignListByTokenid(String tokenid, int tokenindex, Set<String> addresses,
			boolean isSign) throws BlockStoreException {
		List<MultiSign> list = new ArrayList<>();

		PreparedStatement preparedStatement = null;
		String sql = "SELECT id, tokenid, tokenindex, address, blockhash, sign FROM multisign WHERE 1 = 1 ";
		if (addresses != null && !addresses.isEmpty()) {
			sql += " AND address IN( " + placeholders(addresses.size()) + " ) ";
		}
		if (tokenid != null && !tokenid.trim().isEmpty()) {
			sql += " AND tokenid=?  ";
			if (tokenindex != -1) {
				sql += "  AND tokenindex = ? ";
			}
		}

		if (!isSign) {
			sql += " AND sign = 0";
		}
		sql += " ORDER BY tokenid,tokenindex DESC";
		try {
			log.info("sql : {}", sql);
			preparedStatement = getConnection().prepareStatement(sql);
			int p = 1;
			if (addresses != null && !addresses.isEmpty()) {
				for (String address : addresses) {
					preparedStatement.setString(p++, address);
				}
			}
			if (tokenid != null && !tokenid.isEmpty()) {
				preparedStatement.setString(p++, tokenid.trim());
				if (tokenindex != -1) {
					preparedStatement.setInt(p, tokenindex);
				}
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				setMultisign(list, resultSet);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	@Override
	public int getCountMultiSignAlready(String tokenid, long tokenindex, String address) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_COUNT_MULTISIGN_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.setLong(2, tokenindex);
			preparedStatement.setString(3, address);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getInt("count");
			}
			return 0;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	public int countMultiSign(String tokenid, long tokenindex, int sign) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_COUNT_ALL_MULTISIGN_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.setLong(2, tokenindex);
			preparedStatement.setInt(3, sign);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getInt("count");
			}
			return 0;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void saveMultiSign(MultiSign multiSign) throws BlockStoreException {

		if (multiSign.getTokenid() == null || "".equals(multiSign.getTokenid())) {
			return;
		}

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_MULTISIGN_SQL)) {
			preparedStatement.setString(1, multiSign.getTokenid());
			preparedStatement.setLong(2, multiSign.getTokenindex());
			preparedStatement.setString(3, multiSign.getAddress());
			preparedStatement.setBytes(4, multiSign.getBlockbytes());
			preparedStatement.setInt(5, multiSign.getSign());
			preparedStatement.setString(6, multiSign.getId());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateMultiSign(String tokenid, long tokenIndex, String address, byte[] blockhash, int sign)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_MULTISIGN_SQL)) {
			preparedStatement.setBytes(1, blockhash);
			preparedStatement.setInt(2, sign);
			preparedStatement.setString(3, tokenid);
			preparedStatement.setLong(4, tokenIndex);
			preparedStatement.setString(5, address);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void deleteMultiSign(String tokenid) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(DELETE_MULTISIGN_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public boolean getRewardSpent(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TX_REWARD_SPENT_SQL)) {
			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			resultSet.next();
			return resultSet.getBoolean(1);
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public Sha256Hash getRewardSpender(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TX_REWARD_SPENDER_SQL)) {
			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			return resultSet.getBytes(1) == null ? null : Sha256Hash.wrap(resultSet.getBytes(1));
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public Sha256Hash getRewardPrevBlockHash(Sha256Hash blockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TX_REWARD_PREVBLOCKHASH_SQL)) {
			preparedStatement.setBytes(1, blockHash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			// Null-safe on a rowless beacon: reconnecting a stored-but-archived
			// beacon (queue replay after row archival) reaches the confirm path
			// BEFORE its row is rebuilt. A missing row used to surface as
			// "ResultSet not positioned properly" here, aborting the batch and
			// rolling back the reconnect (see StaleBacklogIT).
			if (!resultSet.next()) {
				return null;
			}
			return resultSet.getBytes(1) == null ? null : Sha256Hash.wrap(resultSet.getBytes(1));
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
		//
	}

	@Override
	public List<Sha256Hash> getRewardChainChildren(Sha256Hash hash) throws BlockStoreException {
		List<Sha256Hash> result = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT blockhash FROM txreward WHERE prevblockhash = ? AND blockhash <> ? ORDER BY blockhash DESC")) {
			s.setBytes(1, hash.getBytes());
			s.setBytes(2, hash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.add(Sha256Hash.wrap(rs.getBytes(1)));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	@Override
	public long getRewardChainLength(Sha256Hash blockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TX_REWARD_CHAINLENGTH_SQL)) {
			preparedStatement.setBytes(1, blockHash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getLong(1);
			} else {
				return -1;
			}

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public boolean getRewardConfirmed(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TX_REWARD_CONFIRMED_SQL)) {
			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			// No txreward row = never entered the reward chain = not confirmed.
			return resultSet.next() && resultSet.getBoolean(1);
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void insertReward(Sha256Hash hash, Sha256Hash prevBlockHash, long chainLength)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_TX_REWARD_SQL)) {
			preparedStatement.setBytes(1, hash.getBytes());
			preparedStatement.setBoolean(2, false);
			preparedStatement.setBoolean(3, false);
			preparedStatement.setBytes(4, null);
			preparedStatement.setBytes(5, prevBlockHash.getBytes());
			preparedStatement.setLong(6, chainLength);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			if (!(getDuplicateKeyErrorCode().equals(e.getSQLState())))
				throw new BlockStoreException(e);
		}

	}

	@Override
	public boolean hasUnconfirmedRewardChild(Sha256Hash prevBlockHash, long nextChainlength) throws BlockStoreException {
		if (prevBlockHash == null) {
			return false;
		}
		// A pending child is either CONNECTED but unconfirmed (txreward row), or
		// still in the connect queue with no reward row yet — the latter is how
		// freshly gossiped beacons appear to a proposer that runs before its own
		// connect pass, and a txreward-only check misses exactly that window.
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				"SELECT 1 FROM txreward WHERE prevblockhash = ? AND confirmed = false "
						+ "UNION ALL SELECT 1 FROM chainblockqueue c WHERE c.chainlength = ? "
						+ "AND NOT EXISTS (SELECT 1 FROM txreward t WHERE t.blockhash = c.hash) LIMIT 1")) {
			preparedStatement.setBytes(1, prevBlockHash.getBytes());
			preparedStatement.setLong(2, nextChainlength);
			try (ResultSet rs = preparedStatement.executeQuery()) {
				return rs.next();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateRewardConfirmed(Sha256Hash hash, boolean b) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_TX_REWARD_CONFIRMED_SQL)) {
			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, hash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			// C4 (2026-12-07 review): a sibling already confirmed at this
			// chainlength is a DEFERRAL, not a bad block. The connect loop must
			// keep the winner queued and let a reorg unconfirm the old row on
			// the next pass; archiving it lost the winning block forever.
			if (getDuplicateKeyErrorCode().equals(e.getSQLState())
					&& e.getMessage() != null
					&& e.getMessage().contains("txreward_chainlength_confirmed_uniq")) {
				log.warn("Confirmed reward chain already has a block at this chainlength; deferring {}",
						hash);
				throw new net.bigtai.server.data.TransientCheckException(
						"another confirmed reward row occupies this chainlength", e);
			}
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateRewardSpent(Sha256Hash hash, boolean b, @Nullable Sha256Hash spenderBlockHash)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_TX_REWARD_SPENT_SQL)) {
			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, spenderBlockHash == null ? null : spenderBlockHash.getBytes());
			preparedStatement.setBytes(3, hash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateRewardChainlength(Sha256Hash hash, long minChainlength) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(UPDATE_TX_REWARD_CHAINLENGTH_SQL)) {
			preparedStatement.setLong(1, minChainlength);
			preparedStatement.setBytes(2, hash.getBytes());
			preparedStatement.setLong(3, minChainlength);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void upsertTransactionStatus(net.bigtai.server.data.TransactionStatusRecord record)
			throws BlockStoreException {
		if (record == null || record.getTxHash() == null) {
			return;
		}
		try (PreparedStatement update = getConnection().prepareStatement(UPDATE_TRANSACTIONSTATUS_SQL)) {
			update.setString(1, record.getStatus().name());
			update.setBytes(2, record.getBlockHash() == null ? null : record.getBlockHash().getBytes());
			if (record.getChainlength() != null) {
				update.setLong(3, record.getChainlength());
			} else {
				update.setNull(3, java.sql.Types.BIGINT);
			}
			update.setString(4, record.getAddress());
			update.setLong(5, record.getUpdatedTime());
			update.setBytes(6, record.getTxHash().getBytes());
			update.setString(7, record.getStatus().name());
			if (update.executeUpdate() == 0) {
				try (PreparedStatement insert = getConnection().prepareStatement(INSERT_TRANSACTIONSTATUS_SQL)) {
					insert.setBytes(1, record.getTxHash().getBytes());
					insert.setString(2, record.getStatus().name());
					insert.setBytes(3, record.getBlockHash() == null ? null : record.getBlockHash().getBytes());
					if (record.getChainlength() != null) {
						insert.setLong(4, record.getChainlength());
					} else {
						insert.setNull(4, java.sql.Types.BIGINT);
					}
					insert.setString(5, record.getAddress());
					insert.setLong(6, record.getCreatedTime());
					insert.setLong(7, record.getUpdatedTime());
					insert.executeUpdate();
				}
			}
		} catch (SQLException e) {
			if (!getDuplicateKeyErrorCode().equals(e.getSQLState())) {
				throw new BlockStoreException(e);
			}
		}
	}

	/** Dialect-specific multi-row upsert suffix for transactionstatus. */
	protected String getBatchUpsertStatusSuffix() {
		return " ON CONFLICT (txhash) DO UPDATE SET status = EXCLUDED.status,"
				+ " blockhash = EXCLUDED.blockhash, chainlength = EXCLUDED.chainlength,"
				+ " address = EXCLUDED.address, updatedtime = EXCLUDED.updatedtime"
				// M10: the bulk submit path must not downgrade a SEALED status
				// (BATCHED/IN_BLOCK/SOLID/CONFIRMED) back to MEMPOOL either.
				+ " WHERE transactionstatus.status NOT IN ('BATCHED', 'IN_BLOCK', 'SOLID', 'CONFIRMED')"
				+ " OR EXCLUDED.status <> 'MEMPOOL'";
	}

	@Override
	public void upsertTransactionStatuses(java.util.List<net.bigtai.server.data.TransactionStatusRecord> records)
			throws BlockStoreException {
		if (records == null || records.isEmpty()) {
			return;
		}
		java.util.List<net.bigtai.server.data.TransactionStatusRecord> valid = new java.util.ArrayList<>();
		for (net.bigtai.server.data.TransactionStatusRecord r : records) {
			if (r != null && r.getTxHash() != null) {
				valid.add(r);
			}
		}
		if (valid.isEmpty()) {
			return;
		}
		// Deduplicate by txhash: PostgreSQL rejects an INSERT .. ON CONFLICT
		// whose VALUES list contains the same key twice ("cannot affect row a
		// second time"), which aborted the entire status write whenever a
		// block carried duplicated tx entries (dual-path delivery).
		java.util.LinkedHashMap<String, net.bigtai.server.data.TransactionStatusRecord> byTx =
				new java.util.LinkedHashMap<>(valid.size() * 2);
		for (net.bigtai.server.data.TransactionStatusRecord r : valid) {
			byTx.put(r.getTxHash().toString(), r);
		}
		if (byTx.isEmpty()) {
			return;
		}
		valid = new java.util.ArrayList<>(byTx.values());
		// Chunk so a single multi-row INSERT stays far below PostgreSQL's
		// 65,535-parameter limit (7 params per row). A block can hold thousands
		// of transactions (large benchmark batches); one unbounded INSERT
		// exceeds the limit and the whole status write is silently dropped.
		final int CHUNK = 5000;
		for (int off = 0; off < valid.size(); off += CHUNK) {
			java.util.List<net.bigtai.server.data.TransactionStatusRecord> chunk = valid.subList(off,
					Math.min(valid.size(), off + CHUNK));
			StringBuilder sql = new StringBuilder(128 + chunk.size() * 70);
			sql.append("INSERT INTO transactionstatus (txhash, status, blockhash, chainlength, address, createdtime, updatedtime) VALUES ");
			for (int i = 0; i < chunk.size(); i++) {
				if (i > 0) {
					sql.append(", ");
				}
				sql.append("(?, ?, ?, ?, ?, ?, ?)");
			}
			sql.append(getBatchUpsertStatusSuffix());
			try (PreparedStatement ps = getConnection().prepareStatement(sql.toString())) {
				int idx = 1;
				for (net.bigtai.server.data.TransactionStatusRecord r : chunk) {
					ps.setBytes(idx++, r.getTxHash().getBytes());
					ps.setString(idx++, r.getStatus().name());
					ps.setBytes(idx++, r.getBlockHash() == null ? null : r.getBlockHash().getBytes());
					if (r.getChainlength() != null) {
						ps.setLong(idx++, r.getChainlength());
					} else {
						ps.setNull(idx++, java.sql.Types.BIGINT);
					}
					ps.setString(idx++, r.getAddress());
					ps.setLong(idx++, r.getCreatedTime());
					ps.setLong(idx++, r.getUpdatedTime());
				}
				ps.executeUpdate();
			} catch (SQLException e) {
				if (!getDuplicateKeyErrorCode().equals(e.getSQLState())) {
					throw new BlockStoreException(e);
				}
			}
		}
	}

	@Override
	public net.bigtai.server.data.TransactionStatusRecord getTransactionStatus(Sha256Hash txhash)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TRANSACTIONSTATUS_SQL)) {
			preparedStatement.setBytes(1, txhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return setTransactionStatus(resultSet);
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<net.bigtai.server.data.TransactionStatusRecord> getTransactionStatusesByStatus(
			net.bigtai.server.data.TransactionStatus status) throws BlockStoreException {
		List<net.bigtai.server.data.TransactionStatusRecord> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TRANSACTIONSTATUS_BY_STATUS_SQL)) {
			preparedStatement.setString(1, status.name());
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				list.add(setTransactionStatus(resultSet));
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<net.bigtai.server.data.TransactionStatusRecord> getTransactionStatusesByAddress(String address)
			throws BlockStoreException {
		List<net.bigtai.server.data.TransactionStatusRecord> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TRANSACTIONSTATUS_BY_ADDRESS_SQL)) {
			preparedStatement.setString(1, address);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				list.add(setTransactionStatus(resultSet));
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	private net.bigtai.server.data.TransactionStatusRecord setTransactionStatus(ResultSet resultSet)
			throws SQLException {
		net.bigtai.server.data.TransactionStatusRecord record = new net.bigtai.server.data.TransactionStatusRecord();
		record.setTxHash(Sha256Hash.wrap(resultSet.getBytes("txhash")));
		record.setStatus(net.bigtai.server.data.TransactionStatus.valueOf(resultSet.getString("status")));
		byte[] blockHashBytes = resultSet.getBytes("blockhash");
		record.setBlockHash(blockHashBytes == null ? null : Sha256Hash.wrap(blockHashBytes));
		long chainlength = resultSet.getLong("chainlength");
		record.setChainlength(resultSet.wasNull() ? null : chainlength);
		record.setAddress(resultSet.getString("address"));
		record.setCreatedTime(resultSet.getLong("createdtime"));
		record.setUpdatedTime(resultSet.getLong("updatedtime"));
		return record;
	}

	@Override
	public TXReward getRewardConfirmedAtHeight(long chainlength) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TX_REWARD_CONFIRMED_AT_HEIGHT_REWARD_SQL)) {
			preparedStatement.setLong(1, chainlength);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return setReward(resultSet);
			} else
				return null;

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public TXReward getMaxConfirmedReward() throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TX_REWARD_MAX_CONFIRMED_REWARD_SQL)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {

				return setReward(resultSet);
			} else
				return null;

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<TXReward> getAllConfirmedReward() throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TX_REWARD_ALL_CONFIRMED_REWARD_SQL)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			List<TXReward> list = new ArrayList<>();
			while (resultSet.next()) {
				list.add(setReward(resultSet));
			}

			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<TXReward> getAllConfirmedReward(int offset, int limit) throws BlockStoreException {
		if (offset < 0 || limit <= 0) {
			return new ArrayList<>();
		}
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TX_REWARD_ALL_CONFIRMED_REWARD_SQL + " limit ? offset ?")) {
			preparedStatement.setInt(1, limit);
			preparedStatement.setInt(2, offset);
			ResultSet resultSet = preparedStatement.executeQuery();
			List<TXReward> list = new ArrayList<>();
			while (resultSet.next()) {
				list.add(setReward(resultSet));
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	private TXReward setReward(ResultSet resultSet) throws SQLException {
		return new TXReward(Sha256Hash.wrap(resultSet.getBytes("blockhash")), resultSet.getBoolean("confirmed"),
				resultSet.getBoolean("spent"), Sha256Hash.wrap(resultSet.getBytes("prevblockhash")),
				Sha256Hash.wrap(resultSet.getBytes("spenderblockhash")), resultSet.getLong("chainlength"));
	}

	@Override
	public void updateMultiSignBlockBitcoinSerialize(String tokenid, long tokenindex, byte[] bytes)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_MULTISIGN1_SQL)) {
			preparedStatement.setBytes(1, bytes);
			preparedStatement.setString(2, tokenid);
			preparedStatement.setLong(3, tokenindex);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void insertOutputsMulti(OutputsMulti outputsMulti) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_OUTPUTSMULTI_SQL)) {
			preparedStatement.setBytes(1, outputsMulti.getHash().getBytes());
			preparedStatement.setString(2, outputsMulti.getToAddress());
			preparedStatement.setLong(3, outputsMulti.getOutputIndex());

			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			if (!(getDuplicateKeyErrorCode().equals(e.getSQLState())))
				throw new BlockStoreException(e);
		}

	}

	public List<OutputsMulti> queryOutputsMultiByHashAndIndex(byte[] hash, long index) throws BlockStoreException {

		List<OutputsMulti> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_OUTPUTSMULTI_SQL)) {
			preparedStatement.setBytes(1, hash);
			preparedStatement.setLong(2, index);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Sha256Hash sha256Hash = Sha256Hash.of(resultSet.getBytes("hash"));
				String address = resultSet.getString("toaddress");
				long outputindex = resultSet.getLong("outputindex");

				OutputsMulti outputsMulti = new OutputsMulti(sha256Hash, address, outputindex);
				list.add(outputsMulti);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public UserData queryUserDataWithPubKeyAndDataclassname(String dataclassname, String pubKey)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_USERDATA_SQL)) {
			preparedStatement.setString(1, dataclassname);
			preparedStatement.setString(2, pubKey);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			UserData userData = new UserData();
			Sha256Hash blockhash = resultSet.getBytes("blockhash") != null
					? Sha256Hash.wrap(resultSet.getBytes("blockhash"))
					: null;
			userData.setBlockhash(blockhash);
			userData.setData(resultSet.getBytes("data"));
			userData.setDataclassname(resultSet.getString("dataclassname"));
			userData.setPubKey(resultSet.getString("pubKey"));
			userData.setBlocktype(resultSet.getLong("blocktype"));
			return userData;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void insertUserData(UserData userData) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_USERDATA_SQL)) {
			preparedStatement.setBytes(1, userData.getBlockhash().getBytes());
			preparedStatement.setString(2, userData.getDataclassname());
			preparedStatement.setBytes(3, userData.getData());
			preparedStatement.setString(4, userData.getPubKey());
			preparedStatement.setLong(5, userData.getBlocktype());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<UserData> getUserDataListWithBlocktypePubKeyList(int blocktype, List<String> pubKeyList)
			throws BlockStoreException {
		if (pubKeyList.isEmpty()) {
			return new ArrayList<>();
		}

		PreparedStatement preparedStatement = null;
		try {
			String sql = "select blockhash, dataclassname, data, pubKey, blocktype from userdata where blocktype = ? and pubKey in "
					+ "(" + placeholders(pubKeyList.size()) + ")";

			preparedStatement = getConnection().prepareStatement(sql);
			preparedStatement.setLong(1, blocktype);
			int p = 2;
			for (String pubKey : pubKeyList) {
				preparedStatement.setString(p++, pubKey);
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			List<UserData> list = new ArrayList<>();
			while (resultSet.next()) {
				UserData userData = new UserData();
				Sha256Hash blockhash = resultSet.getBytes("blockhash") != null
						? Sha256Hash.wrap(resultSet.getBytes("blockhash"))
						: null;
				userData.setBlockhash(blockhash);
				userData.setData(resultSet.getBytes("data"));
				userData.setDataclassname(resultSet.getString("dataclassname"));
				userData.setPubKey(resultSet.getString("pubKey"));
				userData.setBlocktype(resultSet.getLong("blocktype"));
				list.add(userData);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	@Override
	public List<UserData> getUserDataListByBlocktype(int blocktype) throws BlockStoreException {
		List<UserData> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("select blockhash, dataclassname, data, pubKey, blocktype from userdata where blocktype = ?")) {
			preparedStatement.setLong(1, blocktype);
			try (ResultSet resultSet = preparedStatement.executeQuery()) {
				while (resultSet.next()) {
					UserData userData = new UserData();
					byte[] hash = resultSet.getBytes("blockhash");
					userData.setBlockhash(hash == null ? null : Sha256Hash.wrap(hash));
					userData.setData(resultSet.getBytes("data"));
					userData.setDataclassname(resultSet.getString("dataclassname"));
					userData.setPubKey(resultSet.getString("pubKey"));
					userData.setBlocktype(resultSet.getLong("blocktype"));
					list.add(userData);
				}
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public void updateUserData(UserData userData) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_USERDATA_SQL)) {
			preparedStatement.setBytes(1, userData.getBlockhash().getBytes());
			preparedStatement.setBytes(2, userData.getData());
			preparedStatement.setString(3, userData.getDataclassname());
			preparedStatement.setString(4, userData.getPubKey());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void insertPayPayMultiSign(PayMultiSign payMultiSign) throws BlockStoreException {
		String sql = "insert into paymultisign (orderid, tokenid, toaddress, blockhash, amount, minsignnumber,"
				+ " outputHashHex,  outputindex) values (?, ?, ?, ?, ?, ?, ?,?)";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, payMultiSign.getOrderid());
			preparedStatement.setString(2, payMultiSign.getTokenid());
			preparedStatement.setString(3, payMultiSign.getToaddress());
			preparedStatement.setBytes(4, payMultiSign.getBlockhash());
			preparedStatement.setBytes(5, payMultiSign.getAmount().toByteArray());
			preparedStatement.setLong(6, payMultiSign.getMinsignnumber());
			preparedStatement.setString(7, payMultiSign.getOutputHashHex());
			preparedStatement.setLong(8, payMultiSign.getOutputindex());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void insertPayMultiSignAddress(PayMultiSignAddress payMultiSignAddress) throws BlockStoreException {
		String sql = "insert into paymultisignaddress (orderid, pubKey, sign, signInputData, signIndex) values (?, ?, ?, ?, ?)";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, payMultiSignAddress.getOrderid());
			preparedStatement.setString(2, payMultiSignAddress.getPubKey());
			preparedStatement.setInt(3, payMultiSignAddress.getSign());
			preparedStatement.setBytes(4, payMultiSignAddress.getSignInputData());
			preparedStatement.setInt(5, payMultiSignAddress.getSignIndex());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updatePayMultiSignAddressSign(String orderid, String pubKey, int sign, byte[] signInputData)
			throws BlockStoreException {
		String sql = "update paymultisignaddress set sign = ?, signInputData = ? where orderid = ? and pubKey = ?";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setInt(1, sign);
			preparedStatement.setBytes(2, signInputData);
			preparedStatement.setString(3, orderid);
			preparedStatement.setString(4, pubKey);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public PayMultiSign getPayMultiSignWithOrderid(String orderid) throws BlockStoreException {
		String sql = "select orderid, tokenid, toaddress, blockhash, amount, minsignnumber, outputHashHex, outputindex from paymultisign where orderid = ?";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, orderid.trim());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			PayMultiSign payMultiSign = new PayMultiSign();
			payMultiSign.setAmount(new BigInteger(resultSet.getBytes("amount")));
			payMultiSign.setBlockhash(resultSet.getBytes("blockhash"));
			payMultiSign.setMinsignnumber(resultSet.getLong("minsignnumber"));
			payMultiSign.setOrderid(resultSet.getString("orderid"));
			payMultiSign.setToaddress(resultSet.getString("toaddress"));
			payMultiSign.setTokenid(resultSet.getString("tokenid"));
			payMultiSign.setBlockhashHex(Utils.HEX.encode(payMultiSign.getBlockhash()));
			payMultiSign.setOutputHashHex(resultSet.getString("outputHashHex"));
			payMultiSign.setOutputindex(resultSet.getLong("outputindex"));
			return payMultiSign;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<PayMultiSignAddress> getPayMultiSignAddressWithOrderid(String orderid) throws BlockStoreException {
		String sql = "select orderid, pubKey, sign, signInputData, signIndex from paymultisignaddress where orderid = ? ORDER BY signIndex ASC";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, orderid.trim());
			ResultSet resultSet = preparedStatement.executeQuery();
			List<PayMultiSignAddress> list = new ArrayList<>();
			while (resultSet.next()) {
				PayMultiSignAddress payMultiSignAddress = new PayMultiSignAddress();
				payMultiSignAddress.setOrderid(resultSet.getString("orderid"));
				payMultiSignAddress.setPubKey(resultSet.getString("pubKey"));
				payMultiSignAddress.setSign(resultSet.getInt("sign"));
				payMultiSignAddress.setSignInputData(resultSet.getBytes("signInputData"));
				payMultiSignAddress.setSignIndex(resultSet.getInt("signIndex"));
				list.add(payMultiSignAddress);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void updatePayMultiSignBlockhash(String orderid, byte[] blockhash) throws BlockStoreException {
		String sql = "update paymultisign set blockhash = ? where orderid = ?";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setBytes(1, blockhash);
			preparedStatement.setString(2, orderid);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<PayMultiSign> getPayMultiSignList(List<String> pubKeys) throws BlockStoreException {
		if (pubKeys.isEmpty()) {
			return new ArrayList<>();
		}
		// CX-1: never concatenate caller values into SQL.
		StringBuilder placeholders = new StringBuilder();
		for (int i = 0; i < pubKeys.size(); i++) {
			if (i > 0) {
				placeholders.append(',');
			}
			placeholders.append('?');
		}
		String sql = "SELECT paymultisign.orderid, tokenid, toaddress, blockhash, amount, minsignnumber, outputHashHex,"
				+ "outputindex, sign,(select count(1) from  paymultisignaddress t where t.orderid=paymultisign.orderid AND sign!=0) as signcount "
				+ " FROM paymultisign LEFT JOIN paymultisignaddress ON paymultisign.orderid = paymultisignaddress.orderid "
				+ " WHERE paymultisignaddress.pubKey IN (" + placeholders + ")";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			for (int i = 0; i < pubKeys.size(); i++) {
				preparedStatement.setString(i + 1, pubKeys.get(i));
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			List<PayMultiSign> list = new ArrayList<>();
			while (resultSet.next()) {
				PayMultiSign payMultiSign = new PayMultiSign();
				payMultiSign.setAmount(new BigInteger(resultSet.getBytes("amount")));
				payMultiSign.setBlockhash(resultSet.getBytes("blockhash"));
				payMultiSign.setMinsignnumber(resultSet.getLong("minsignnumber"));
				payMultiSign.setOrderid(resultSet.getString("orderid"));
				payMultiSign.setToaddress(resultSet.getString("toaddress"));
				payMultiSign.setTokenid(resultSet.getString("tokenid"));
				payMultiSign.setBlockhashHex(Utils.HEX.encode(payMultiSign.getBlockhash()));
				payMultiSign.setOutputHashHex(resultSet.getString("outputHashHex"));
				payMultiSign.setOutputindex(resultSet.getLong("outputindex"));
				payMultiSign.setSign(resultSet.getInt("sign"));
				payMultiSign.setSigncount(resultSet.getInt("signcount"));
				list.add(payMultiSign);
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public int getCountPayMultiSignAddressStatus(String orderid) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("select count(*) as count from paymultisignaddress where orderid = ? and sign = 1")) {
			preparedStatement.setString(1, orderid);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getInt("count");
			}
			return 0;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public UTXO getOutputsWithHexStr(byte[] hash, long outputindex) throws BlockStoreException {
		String sql = "SELECT coinvalue, scriptbytes, coinbase, toaddress,"
				+ " addresstargetable, blockhash, tokenid, fromaddress, memo, minimumsign, time, spent, confirmed, "
				+ " spendpending, spendpendingtime, spenderblockhash FROM outputs WHERE hash = ? and outputindex = ?";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setBytes(1, hash);
			preparedStatement.setLong(2, outputindex);
			ResultSet results = preparedStatement.executeQuery();
			if (!results.next()) {
				return null;
			}

			Coin amount = new Coin(new BigInteger(results.getBytes("coinvalue")), results.getString("tokenid"));
			byte[] scriptBytes = results.getBytes("scriptbytes");
			boolean coinbase = results.getBoolean("coinbase");
			String address = results.getString("toaddress");
			Sha256Hash blockhash = Sha256Hash.wrap(results.getBytes("blockhash"));
			Sha256Hash spenderblockhash = Sha256Hash.wrap(results.getBytes("spenderblockhash"));
			String fromaddress = results.getString("fromaddress");
			String memo = results.getString("memo");
			boolean spent = results.getBoolean("spent");
			boolean confirmed = results.getBoolean("confirmed");
			boolean spendPending = results.getBoolean("spendpending");
			String tokenid = results.getString("tokenid");

			return new UTXO(Sha256Hash.wrap(hash), outputindex, amount, coinbase, new Script(scriptBytes), address,
					blockhash, fromaddress, memo, tokenid, spent, confirmed, spendPending, 0,
					results.getLong("spendpendingtime"), results.getLong("time"), spenderblockhash);
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public byte[] getSettingValue(String name) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(getSelectSettingsSQL())) {
			preparedStatement.setString(1, name);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			return resultSet.getBytes(1);
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void saveSettingValue(String name, byte[] value) throws BlockStoreException {
		if (name == null || name.isEmpty() || name.length() > 32) {
			throw new BlockStoreException("settings name must be 1..32 characters: " + name);
		}
		try {
			int updated;
			try (PreparedStatement update = getConnection().prepareStatement(UPDATE_SETTINGS_SQL)) {
				update.setBytes(1, value);
				update.setString(2, name);
				updated = update.executeUpdate();
			}
			if (updated == 0) {
				try (PreparedStatement insert = getConnection().prepareStatement(getInsertSettingsSQL())) {
					insert.setString(1, name);
					insert.setBytes(2, value);
					insert.executeUpdate();
				}
				// A concurrent writer may have inserted the same name first and
				// ON CONFLICT DO NOTHING swallowed our insert: re-apply the value so
				// the write is genuinely idempotent/last-writer-wins.
				try (PreparedStatement update = getConnection().prepareStatement(UPDATE_SETTINGS_SQL)) {
					update.setBytes(1, value);
					update.setString(2, name);
					update.executeUpdate();
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void insertBatchBlock(Block block) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_BATCHBLOCK_SQL)) {
			preparedStatement.setBytes(1, block.getHash().getBytes());
			preparedStatement.setBytes(2, block.bitcoinSerialize());
			preparedStatement.setTimestamp(3, new java.sql.Timestamp(System.currentTimeMillis()));
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void deleteBatchBlock(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(DELETE_BATCHBLOCK_SQL)) {
			preparedStatement.setBytes(1, hash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<BatchBlock> getBatchBlockList() throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_BATCHBLOCK_SQL)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			List<BatchBlock> list = new ArrayList<>();
			while (resultSet.next()) {
				BatchBlock batchBlock = new BatchBlock();
				batchBlock.setHash(Sha256Hash.wrap(resultSet.getBytes("hash")));
				batchBlock.setBlock(resultSet.getBytes("block"));
				batchBlock.setInsertTime(resultSet.getDate("inserttime"));
				list.add(batchBlock);
			}
			return list;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void insertSubtanglePermission(String pubkey, String userdatapubkey, String status)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_SUBTANGLE_PERMISSION_SQL)) {
			preparedStatement.setString(1, pubkey);
			preparedStatement.setString(2, userdatapubkey);
			preparedStatement.setString(3, status);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void deleteSubtanglePermission(String pubkey) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(DELETE_SUBTANGLE_PERMISSION_SQL)) {
			preparedStatement.setString(1, pubkey);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateSubtanglePermission(String pubkey, String userdataPubkey, String status)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(UPATE_ALL_SUBTANGLE_PERMISSION_SQL)) {
			preparedStatement.setString(1, status);
			preparedStatement.setString(2, userdataPubkey);
			preparedStatement.setString(3, pubkey);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Map<String, String>> getAllSubtanglePermissionList() throws BlockStoreException {

		List<Map<String, String>> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_ALL_SUBTANGLE_PERMISSION_SQL)) {

			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Map<String, String> map = new HashMap<>();
				map.put("pubkey", resultSet.getString("pubkey"));
				map.put("userdataPubkey", resultSet.getString("userdataPubkey"));
				map.put("status", resultSet.getString("status"));
				list.add(map);
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Map<String, String>> getSubtanglePermissionListByPubkey(String pubkey) throws BlockStoreException {

		List<Map<String, String>> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_ALL_SUBTANGLE_PERMISSION_SQL)) {
			preparedStatement.setString(1, pubkey);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Map<String, String> map = new HashMap<>();
				map.put("pubkey", resultSet.getString("pubkey"));
				map.put("userdataPubkey", resultSet.getString("userdataPubkey"));
				map.put("status", resultSet.getString("status"));
				list.add(map);
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Map<String, String>> getSubtanglePermissionListByPubkeys(List<String> pubkeys)
			throws BlockStoreException {
		if (pubkeys == null || pubkeys.isEmpty()) {
			return new ArrayList<>();
		}
		StringBuilder placeholders = new StringBuilder();
		for (int i = 0; i < pubkeys.size(); i++) {
			if (i > 0) {
				placeholders.append(',');
			}
			placeholders.append('?');
		}
		String sql = SELECT_SUBTANGLE_PERMISSION_BY_PUBKEYS_SQL + " AND pubkey IN (" + placeholders + ")";

		List<Map<String, String>> list = new ArrayList<>();
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			for (int i = 0; i < pubkeys.size(); i++) {
				preparedStatement.setString(i + 1, pubkeys.get(i));
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Map<String, String> map = new HashMap<>();
				map.put("pubkey", resultSet.getString("pubkey"));
				map.put("userdataPubkey", resultSet.getString("userdataPubkey"));
				map.put("status", resultSet.getString("status"));
				list.add(map);
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public HashMap<Sha256Hash, OrderRecord> getOrderMatchingIssuedOrders(Sha256Hash issuingMatcherBlockHash)
			throws BlockStoreException {

		HashMap<Sha256Hash, OrderRecord> result = new HashMap<>();
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_ORDERS_BY_ISSUER_SQL)) {
			preparedStatement.setBytes(1, issuingMatcherBlockHash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				result.put(Sha256Hash.wrap(resultSet.getBytes(1)), setOrder(resultSet));
			}
			return result;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public OrderRecord getOrder(Sha256Hash txHash, Sha256Hash issuingMatcherBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_ORDER_SQL)) {
			preparedStatement.setBytes(1, txHash.getBytes());
			preparedStatement.setBytes(2, issuingMatcherBlockHash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next())
				return null;

			return setOrder(resultSet);
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void insertCancelOrder(OrderCancel orderCancel) throws BlockStoreException {
		// The `confirmed` column on ordercancel is a row-validity flag for the
		// legacy schema, not chain confirmation: a cancellation row exists only
		// once connect has persisted the block and is always inserted with
		// confirmed=true. Chain confirmation is read from the block evaluation
		// and reward ancestry, never from this column. Repeated connect is
		// idempotent (duplicate primary key is ignored).

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_OrderCancel_SQL)) {
			// "blockhash, orderblockhash, confirmed, spent, spenderblockhash,time";
			preparedStatement.setBytes(1, orderCancel.getBlockHash().getBytes());
			preparedStatement.setBytes(2, orderCancel.getOrderBlockHash().getBytes());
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

	}


	@Override
	public void insertOrder(Collection<OrderRecord> records) throws BlockStoreException {
		if (records == null)
			return;

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_ORDER_SQL)) {
			for (OrderRecord record : records) {
				preparedStatement.setBytes(1, record.getBlockHash().getBytes());
				preparedStatement.setBytes(2, record.getIssuingMatcherBlockHash().getBytes());
				preparedStatement.setBigDecimal(3, new java.math.BigDecimal(record.getOfferValue()));
				preparedStatement.setString(4, record.getOfferTokenid());
				preparedStatement.setBoolean(5, record.isConfirmed());
				preparedStatement.setBoolean(6, record.isSpent());
				preparedStatement.setBytes(7,
						record.getSpenderBlockHash() != null ? record.getSpenderBlockHash().getBytes() : null);
				preparedStatement.setBigDecimal(8, record.getTargetValue() == null ? null
						: new java.math.BigDecimal(record.getTargetValue()));
				preparedStatement.setString(9, record.getTargetTokenid());
				preparedStatement.setBytes(10, record.getBeneficiaryPubKey());
				preparedStatement.setLong(11, record.getValidToTime());
				preparedStatement.setLong(12, record.getValidFromTime());
				preparedStatement.setString(13, record.getSide() == null ? null : record.getSide().name());
				preparedStatement.setString(14, record.getBeneficiaryAddress());
				preparedStatement.setString(15, record.getOrderBaseToken());
				preparedStatement.setBigDecimal(16,
						record.getPrice() == null ? null : new java.math.BigDecimal(record.getPrice()));
				preparedStatement.setInt(17, record.getTokenDecimals());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();

		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);

		}

	}

	@Override
	public void updateOrderConfirmed(Collection<OrderRecord> orderRecords, boolean confirm) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_ORDER_CONFIRMED_SQL)) {
			for (OrderRecord o : orderRecords) {
				preparedStatement.setBoolean(1, confirm);
				preparedStatement.setBytes(2, o.getBlockHash().getBytes());
				preparedStatement.setBytes(3, o.getIssuingMatcherBlockHash().getBytes());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}


	@Override
	public void updateOrderSpent(Collection<OrderRecord> orderRecords) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_ORDER_SPENT_SQL)) {
			for (OrderRecord o : orderRecords) {
				preparedStatement.setBoolean(1, o.isSpent());
				preparedStatement.setBytes(2,
						o.getSpenderBlockHash() != null ? o.getSpenderBlockHash().getBytes() : null);
				preparedStatement.setBytes(3, o.getBlockHash().getBytes());
				preparedStatement.setBytes(4, o.getIssuingMatcherBlockHash().getBytes());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}


	@Override
	public void updateOrderBlockhash(Sha256Hash blockhash, Sha256Hash collectinghash, boolean confirm, boolean spent,
			Sha256Hash spenderBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(getUpdate() + " orders SET spent = ?, spenderblockhash = ?, confirmed =? "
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
	public void updateOrderPrevhash(Sha256Hash collectinghash, boolean confirm, boolean spent,
			Sha256Hash spenderBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(getUpdate()
				+ " orders SET spent = ?, spenderblockhash = ?, confirmed =? " + " WHERE collectinghash=?   ")) {

			preparedStatement.setBoolean(1, spent);
			preparedStatement.setBytes(2, spenderBlockHash != null ? spenderBlockHash.getBytes() : null);
			preparedStatement.setBoolean(3, confirm);
			preparedStatement.setBytes(4, collectinghash.getBytes());

			preparedStatement.executeUpdate();

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}






















	/*
	 * all spent order and older than a month will be deleted from order table.
	 */
	@Override
	public void prunedClosedOrders(Long beforetime) throws BlockStoreException {

		try (PreparedStatement deleteStatement = getConnection().prepareStatement("DELETE FROM orders\n"
				+ "    WHERE blockhash IN (\n" + "        SELECT blockhash\n" + "        FROM orders\n"
				+ "       WHERE spent = true\n" + "       AND validToTime < ?\n" + "       LIMIT 1000\n" + "    ); ")) {

			deleteStatement.setLong(1, beforetime - 100 * NetworkParameters.ORDER_TIMEOUT_MAX);
			deleteStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	/**
	 * R7/R15: the same bounded order cleanup, additionally restricted to orders
	 * whose spender block is below the finalized-checkpoint window.
	 */
	@Override
	public void prunedClosedOrders(Long beforetime, long maxSpenderChainLength) throws BlockStoreException {
		try (PreparedStatement deleteStatement = getConnection().prepareStatement("DELETE FROM orders\n"
				+ "    WHERE blockhash IN (\n" + "        SELECT blockhash\n" + "        FROM orders\n"
				+ "       WHERE spent = true\n" + "       AND validToTime < ?\n"
				+ "       AND spenderblockhash IN (\n"
				+ "           SELECT hash FROM blocks WHERE chainlength > 0 AND chainlength < ?)\n"
				+ "       LIMIT 1000\n" + "    ); ")) {

			deleteStatement.setLong(1, beforetime - 100 * NetworkParameters.ORDER_TIMEOUT_MAX);
			deleteStatement.setLong(2, maxSpenderChainLength);
			deleteStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	/*
	 * Only TRANSFER and BEACON bytes are pruned: other types (tokens, stake,
	 * orders, contracts, crosstangle) are re-read by later validation.
	 */
	@Override
	public int pruneBlockBytes(long fromChainLength, long belowChainLength) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement("UPDATE blocks SET block = ? "
				+ " WHERE chainlength >= ? AND chainlength < ? AND confirmed = true AND blocktype IN ('"
				+ BlockType.BLOCKTYPE_TRANSFER.name() + "', '" + BlockType.BLOCKTYPE_BEACON.name() + "')"
				+ " AND octet_length(block) > 0")) {
			s.setBytes(1, new byte[0]);
			s.setLong(2, Math.max(1, fromChainLength));
			s.setLong(3, belowChainLength);
			return s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	/**
	 * R20/B23 pre-window header cleanup. Deletes a bounded, deterministic page of
	 * {@code blocks} header rows below the caller-verified window boundary. Rows
	 * with negative chainlength (unconfirmed proposal conflicts / side-branch
	 * markers) are not reward-chain headers and are left alone.
	 */
	@Override
	public int pruneHeaderRowsBelow(long belowChainLength, int maxRows) throws BlockStoreException {
		if (belowChainLength <= 0 || maxRows <= 0) {
			return 0;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM blocks WHERE ctid IN ("
						+ "SELECT ctid FROM blocks WHERE chainlength >= 0 AND chainlength < ? "
						+ "ORDER BY chainlength ASC, hash ASC LIMIT ?)")) {
			s.setLong(1, belowChainLength);
			s.setInt(2, maxRows);
			return s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	/**
	 * R20/B23 pre-window reward-ledger cleanup. Deletes a bounded, deterministic
	 * page of {@code txreward} rows below the caller-verified window boundary.
	 */
	@Override
	public int pruneRewardRowsBelow(long belowChainLength, int maxRows) throws BlockStoreException {
		if (belowChainLength <= 0 || maxRows <= 0) {
			return 0;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM txreward WHERE ctid IN ("
						+ "SELECT ctid FROM txreward WHERE chainlength >= 0 AND chainlength < ? "
						+ "ORDER BY chainlength ASC, blockhash ASC LIMIT ?)")) {
			s.setLong(1, belowChainLength);
			s.setInt(2, maxRows);
			return s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public boolean isBlockPruned(Sha256Hash hash) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT 1 FROM blocks WHERE hash = ? AND octet_length(block) = 0")) {
			s.setBytes(1, hash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				return rs.next();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	/*
	 * all spent UTXO History and older than the maxRewardblock can be pruned.
	 */
	@Override
	public void prunedHistoryUTXO(Long maxRewardblock) throws BlockStoreException {

		try (PreparedStatement deleteStatement = getConnection()
				.prepareStatement(" delete FROM outputs WHERE  spent=true AND "
						+ "spenderblockhash in (select hash from blocks where chainlength < ? and chainlength > 0 ) ")) {
			deleteStatement.setLong(1, maxRewardblock);
			deleteStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		// VAL-N12/N20: the durable spend index follows the output it describes,
		// with the SAME predicate (no independent LIMIT that could pick a
		// different row set and stall).
		try (PreparedStatement deleteStatement = getConnection()
				.prepareStatement(" delete FROM spend_index WHERE spenderblockhash in "
						+ "(select hash from blocks where chainlength < ? and chainlength > 0 ) ")) {
			deleteStatement.setLong(1, maxRewardblock);
			deleteStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	/*
	 * all spent UTXO History and older than the before time, minimum 60 days
	 */
	@Override
	public void prunedPriceTicker(Long beforetime) throws BlockStoreException {

		PreparedStatement deleteStatement = null;
		try {

			long minTime = Math.min(beforetime, System.currentTimeMillis() / 1000 - 60 * 24 * 60 * 60);
			deleteStatement = getConnection()
					.prepareStatement(" delete FROM matching WHERE inserttime < ?  limit 1000 ");
			deleteStatement.setLong(1, minTime);
			// System.currentTimeMillis() / 1000 - 10 *
			// NetworkParameters.ORDER_TIMEOUT_MAX);
			deleteStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		} finally {

			if (deleteStatement != null) {
				try {
					deleteStatement.close();
				} catch (SQLException e) {

				}
			}
		}

	}

	@Override
	public List<OrderRecord> getAllOpenOrdersSorted(List<String> addresses, String tokenid) throws BlockStoreException {
		List<OrderRecord> result = new ArrayList<>();

		String sql = SELECT_OPEN_ORDERS_SORTED_SQL;
		String orderby = " ORDER BY blockhash, collectinghash";

		if (tokenid != null && !tokenid.trim().isEmpty()) {
			sql += " AND (offertokenid=? or targettokenid=?)";
		}
		if (addresses != null && !addresses.isEmpty()) {
			sql += " AND beneficiaryaddress in (" + placeholders(addresses.size()) + ")";
		}
		sql += orderby;
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			// log.debug(sql);
			int i = 1;

			if (tokenid != null && !tokenid.trim().isEmpty()) {
				s.setString(i++, tokenid);
				s.setString(i++, tokenid);
			}
			if (addresses != null && !addresses.isEmpty()) {
				for (String address : addresses) {
					s.setString(i++, address);
				}
			}
			ResultSet resultSet = s.executeQuery();
			while (resultSet.next()) {
				OrderRecord order = setOrder(resultSet);
				result.add(order);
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

	/** Exact read of a numeric money column; never narrows to long. */
	private static BigInteger bigInteger(ResultSet resultSet, String column) throws SQLException {
		java.math.BigDecimal value = resultSet.getBigDecimal(column);
		return value == null ? null : value.toBigIntegerExact();
	}

	private static BigInteger bigInteger(ResultSet resultSet, int column) throws SQLException {
		java.math.BigDecimal value = resultSet.getBigDecimal(column);
		return value == null ? null : value.toBigIntegerExact();
	}

	private OrderRecord setOrder(ResultSet resultSet) throws SQLException {
		return new OrderRecord(Sha256Hash.wrap(resultSet.getBytes("blockhash")),
				Sha256Hash.wrap(resultSet.getBytes("collectinghash")), bigInteger(resultSet, "offercoinvalue"),
				resultSet.getString("offertokenid"), resultSet.getBoolean("confirmed"), resultSet.getBoolean("spent"),
				resultSet.getBytes("spenderblockhash") == null ? null
						: Sha256Hash.wrap(resultSet.getBytes("spenderblockhash")),
				bigInteger(resultSet, "targetcoinvalue"), resultSet.getString("targetTokenid"),
				resultSet.getBytes("beneficiarypubkey"), resultSet.getLong("validToTime"),
				resultSet.getLong("validFromTime"), resultSet.getString("side"),
				resultSet.getString("beneficiaryaddress"), resultSet.getString("orderbasetoken"),
				bigInteger(resultSet, "price"), resultSet.getInt("tokendecimals"));

	}


	@Override
	public List<UTXO> getAllAvailableUTXOsSorted() throws BlockStoreException {
		List<UTXO> result = new ArrayList<>();

		try (PreparedStatement s = getConnection().prepareStatement(SELECT_AVAILABLE_UTXOS_SORTED_SQL)) {
			ResultSet resultSet = s.executeQuery();
			while (resultSet.next()) {
				// Parse it.
				Coin amount = new Coin(new BigInteger(resultSet.getBytes("coinvalue")), resultSet.getString("tokenid"));

				byte[] scriptBytes = resultSet.getBytes(2);
				boolean coinbase = resultSet.getBoolean(3);
				String address = resultSet.getString(4);
				Sha256Hash blockhash = resultSet.getBytes(6) != null ? Sha256Hash.wrap(resultSet.getBytes(6)) : null;

				String fromaddress = resultSet.getString(8);
				String memo = resultSet.getString(9);
				boolean spent = resultSet.getBoolean(10);
				boolean confirmed = resultSet.getBoolean(11);
				boolean spendPending = resultSet.getBoolean(12);
				String tokenid = resultSet.getString("tokenid");
				byte[] hash = resultSet.getBytes("hash");
				long index = resultSet.getLong("outputindex");
				Sha256Hash spenderblockhash = Sha256Hash.wrap(resultSet.getBytes("spenderblockhash"));
				UTXO txout = new UTXO(Sha256Hash.wrap(hash), index, amount, coinbase, new Script(scriptBytes), address,
						blockhash, fromaddress, memo, tokenid, spent, confirmed, spendPending, 0,
						resultSet.getLong("spendpendingtime"), resultSet.getLong("time"), spenderblockhash);
				result.add(txout);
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

	@Override
	public void insertMyserverblocks(Sha256Hash prevhash, Sha256Hash hash, Long inserttime) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" insert into myserverblocks (prevhash, hash, inserttime) values (?,?,?) ")) {
			preparedStatement.setBytes(1, prevhash.getBytes());
			preparedStatement.setBytes(2, hash.getBytes());
			preparedStatement.setLong(3, inserttime);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);
		}

	}

	@Override
	public void deleteMyserverblocks(Sha256Hash prevhash) throws BlockStoreException {
		// delete only one, but anyone

		PreparedStatement preparedStatement = null;
		PreparedStatement p2 = null;
		try {
			preparedStatement = getConnection().prepareStatement(" select hash from myserverblocks where prevhash = ?");
			preparedStatement.setBytes(1, prevhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				byte[] hash = resultSet.getBytes(1);
				p2 = getConnection().prepareStatement(" delete  from  myserverblocks  where prevhash = ?  and hash =?");
				p2.setBytes(1, prevhash.getBytes());
				p2.setBytes(2, hash);
				p2.executeUpdate();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
			if (p2 != null) {
				try {
					p2.close();
				} catch (SQLException e) {

				}
			}
		}

	}

	@Override
	public boolean existBlock(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" select hash from blocks where hash = ?")) {
			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			return resultSet.next();
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public boolean existMyserverblocks(Sha256Hash prevhash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" select hash from myserverblocks where prevhash = ?")) {
			preparedStatement.setBytes(1, prevhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			return resultSet.next();
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public void insertMatchingEvent(List<MatchResult> matchs) throws BlockStoreException {

		// log.debug("insertMatchingEvent: " + matchs.size());
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_MATCHING_EVENT_SQL)) {

			for (MatchResult match : matchs) {
				preparedStatement.setString(1, match.getTxhash());
				preparedStatement.setString(2, match.getTokenid());
				preparedStatement.setString(3, match.getBasetokenid());
				preparedStatement.setBigDecimal(4, new java.math.BigDecimal(match.getPrice()));
				preparedStatement.setBigDecimal(5, new java.math.BigDecimal(match.getExecutedQuantity()));
				preparedStatement.setLong(6, match.getInserttime());
				// Additive R18 owner columns; NULL for legacy/direct inserts
				// without a known confirming block.
				if (match.getBlockhash() != null) {
					preparedStatement.setBytes(7, match.getBlockhash());
				} else {
					preparedStatement.setNull(7, java.sql.Types.BINARY);
				}
				if (match.getChainlength() != null) {
					preparedStatement.setLong(8, match.getChainlength());
				} else {
					preparedStatement.setNull(8, java.sql.Types.BIGINT);
				}
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
			insertMatchingEventLast(filterMatch(matchs));
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	public void insertMatchingEventLast(List<MatchResult> matchs) throws BlockStoreException {

		PreparedStatement preparedStatement = null;
		PreparedStatement deleteStatement = null;
		try {
			deleteStatement = getConnection().prepareStatement(DELETE_MATCHING_EVENT_LAST_BY_KEY);
			for (MatchResult match : matchs) {

				deleteStatement.setString(1, match.getTokenid());
				deleteStatement.setString(2, match.getBasetokenid());
				deleteStatement.addBatch();
			}
			assert deleteStatement != null;
			deleteStatement.executeBatch();

			preparedStatement = getConnection().prepareStatement(INSERT_MATCHING_EVENT_LAST_SQL);
			for (MatchResult match : matchs) {
				preparedStatement.setString(1, match.getTxhash());
				preparedStatement.setString(2, match.getTokenid());
				preparedStatement.setString(3, match.getBasetokenid());
				preparedStatement.setBigDecimal(4, new java.math.BigDecimal(match.getPrice()));
				preparedStatement.setBigDecimal(5, new java.math.BigDecimal(match.getExecutedQuantity()));
				preparedStatement.setLong(6, match.getInserttime());
				String combined = match.getTokenid() + "\0" + match.getBasetokenid();
				preparedStatement.setObject(7, java.util.UUID.nameUUIDFromBytes(
						combined.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		} finally {
			if (deleteStatement != null) {
				try {
					deleteStatement.close();
				} catch (SQLException e) {

				}
			}

			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	public List<MatchResult> filterMatch(List<MatchResult> matchs) {
		List<MatchResult> re = new ArrayList<>();
		for (MatchResult match : matchs) {
			if (re.stream().noneMatch(element -> element.getBasetokenid().equals(match.getBasetokenid())
					&& element.getTokenid().equals(match.getTokenid()))) {
				re.add(match);
			}
		}

		return re;
	}

	@Override
	public List<MatchLastdayResult> getLastMatchingEvents(Set<String> tokenIds, String basetoken)
			throws BlockStoreException {

		PreparedStatement preparedStatement = null;
		try {
			String sql = "SELECT  ml.txhash txhash,ml.tokenid tokenid ,ml.basetokenid basetokenid,  ml.price price, ml.executedQuantity executedQuantity,ml.inserttime inserttime, "
					+ "mld.price lastdayprice,mld.executedQuantity lastdayQuantity "
					+ "FROM matchinglast ml LEFT JOIN matchinglastday mld ON ml.tokenid=mld.tokenid AND  ml.basetokenid=mld.basetokenid";
			sql += " where ml.basetokenid=?";
			if (tokenIds != null && !tokenIds.isEmpty()) {
				sql += "  and ml.tokenid IN ( " + placeholders(tokenIds.size()) + " )";
			}
			preparedStatement = getConnection().prepareStatement(sql);
			preparedStatement.setString(1, basetoken);
			int p = 2;
			if (tokenIds != null) {
				for (String tokenId : tokenIds) {
					preparedStatement.setString(p++, tokenId);
				}
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			List<MatchLastdayResult> list = new ArrayList<>();
			while (resultSet.next()) {
				list.add(new MatchLastdayResult(resultSet.getString(1), resultSet.getString(2), resultSet.getString(3),
						bigInteger(resultSet, 4), bigInteger(resultSet, 5), resultSet.getLong(6),
						bigInteger(resultSet, 7), bigInteger(resultSet, 8)));
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	@Override
	public void deleteMatchingEvents(String hash) throws BlockStoreException {
		try {
			// Remember which pairs this transaction touched before deleting it.
			List<String[]> pairs = new ArrayList<>();
			try (PreparedStatement query = getConnection()
					.prepareStatement("SELECT DISTINCT tokenid, basetokenid FROM matching WHERE txhash = ?")) {
				query.setString(1, hash);
				try (ResultSet resultSet = query.executeQuery()) {
					while (resultSet.next()) {
						pairs.add(new String[] { resultSet.getString(1), resultSet.getString(2) });
					}
				}
			}
			try (PreparedStatement delete = getConnection().prepareStatement(DELETE_MATCHING_EVENT_BY_HASH)) {
				// matching.txhash stores Transaction#getHashAsString() (already hex).
				delete.setString(1, hash);
				delete.executeUpdate();
			}
			// matchinglast is a one-row-per-pair ticker. Restore the previous
			// surviving fill, or remove the row when the rolled-back fill was
			// the only one; otherwise the latest-price API keeps reporting a
			// trade that history no longer contains.
			//
			// Forward insertion keeps the FIRST fill per pair of the last
			// inserted batch (filterMatch), and every fill of one beacon shares
			// its payout txhash and timestamp. Timestamp+txhash therefore
			// cannot distinguish two fills at different prices: pick the last
			// inserted batch by its highest serial id (the insertion-order fill
			// ordinal) and then the first fill of that same batch by its lowest
			// id. That is exactly the row the forward pass chose.
			for (String[] pair : pairs) {
				MatchResult previous = null;
				String lastBatch = null;
				try (PreparedStatement query = getConnection().prepareStatement(
						"SELECT txhash FROM matching WHERE tokenid = ? AND basetokenid = ?"
								+ " ORDER BY id DESC LIMIT 1")) {
					query.setString(1, pair[0]);
					query.setString(2, pair[1]);
					try (ResultSet resultSet = query.executeQuery()) {
						if (resultSet.next()) {
							lastBatch = resultSet.getString(1);
						}
					}
				}
				if (lastBatch != null) {
					try (PreparedStatement query = getConnection().prepareStatement(
							"SELECT txhash, tokenid, basetokenid, price, executedQuantity, inserttime FROM matching"
									+ " WHERE tokenid = ? AND basetokenid = ? AND txhash = ?"
									+ " ORDER BY id ASC LIMIT 1")) {
						query.setString(1, pair[0]);
						query.setString(2, pair[1]);
						query.setString(3, lastBatch);
						try (ResultSet resultSet = query.executeQuery()) {
							if (resultSet.next()) {
								previous = new MatchResult(resultSet.getString(1), resultSet.getString(2),
										resultSet.getString(3), bigInteger(resultSet, "price"),
										bigInteger(resultSet, "executedQuantity"), resultSet.getLong(6));
							}
						}
					}
				}
				if (previous != null) {
					insertMatchingEventLast(List.of(previous));
				} else {
					try (PreparedStatement delete = getConnection()
							.prepareStatement(DELETE_MATCHING_EVENT_LAST_BY_KEY)) {
						delete.setString(1, pair[0]);
						delete.setString(2, pair[1]);
						delete.executeUpdate();
					}
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public Token queryDomainnameToken(Sha256Hash domainNameBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKENS_BY_DOMAINNAME_SQL)) {
			preparedStatement.setBytes(1, domainNameBlockHash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				Token tokens = new Token();
				tokens.setBlockHash(Sha256Hash.wrap(resultSet.getBytes("blockhash")));
				tokens.setTokenid(resultSet.getString("tokenid"));
				return tokens;
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Token getTokensByDomainname(String domainname) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKENS_BY_DOMAINNAME_SQL0)) {
			preparedStatement.setString(1, domainname);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				Token tokens = new Token();
				tokens.setBlockHash(Sha256Hash.wrap(resultSet.getBytes("blockhash")));
				tokens.setTokenid(resultSet.getString("tokenid"));
				return tokens;
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Sha256Hash> blocksNotChainlengthFromHeigth(long cutoffHeight) throws BlockStoreException {
		List<Sha256Hash> storedBlockHashes = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_BLOCKS_FROM_AND_NOT_CHAINLENGTH_SQL)) {
			preparedStatement.setLong(1, cutoffHeight);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				storedBlockHashes.add(Sha256Hash.wrap(resultSet.getBytes(1)));
			}
			return storedBlockHashes;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<OrderCancel> getOrderCancelByOrderBlockHash(HashSet<String> orderBlockHashs)
			throws BlockStoreException {
		if (orderBlockHashs.isEmpty()) {
			return new ArrayList<>();
		}
		List<OrderCancel> orderCancels = new ArrayList<>();

		PreparedStatement preparedStatement = null;
		try {
			preparedStatement = getConnection()
					.prepareStatement(SELECT_ORDERCANCEL_SQL + " AND encode(orderblockhash, 'hex') IN ("
							+ placeholders(orderBlockHashs.size()) + ")");
			int p = 1;
			for (String orderBlockHash : orderBlockHashs) {
				preparedStatement.setString(p++, orderBlockHash);
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				OrderCancel orderCancel = new OrderCancel();
				orderCancel.setBlockHash(Sha256Hash.wrap(resultSet.getBytes("blockhash")));
				orderCancel.setOrderBlockHash(Sha256Hash.wrap(resultSet.getBytes("orderblockhash")));
				orderCancel.setConfirmed(resultSet.getBoolean("confirmed"));
				orderCancel.setSpent(resultSet.getBoolean("spent"));
				byte[] spender = resultSet.getBytes("spenderblockhash");
				if (spender != null) {
					orderCancel.setSpenderBlockHash(Sha256Hash.wrap(spender));
				}
				orderCancel.setTime(resultSet.getLong("time"));
				orderCancels.add(orderCancel);
			}
			return orderCancels;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}


	@Override
	public void updateOrderCancelSpent(Set<Sha256Hash> cancels, Sha256Hash blockhash, Boolean spent)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(ORDERCANCEL_UPDATE_SPENT_SQL)) {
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
	public List<MatchLastdayResult> getTimeBetweenMatchingEvents(String tokenid, String basetoken, Long startDate,
			Long endDate, int count) throws BlockStoreException {

		PreparedStatement preparedStatement = null;
		try {
			String sql = SELECT_MATCHING_EVENT + " where  basetokenid = ? and  tokenid = ? ";

			if (startDate != null)
				sql += " AND inserttime >= " + startDate;
			sql += "  ORDER BY inserttime DESC " + "LIMIT   " + count;
			preparedStatement = getConnection().prepareStatement(sql);
			preparedStatement.setString(1, basetoken);
			preparedStatement.setString(2, tokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			List<MatchLastdayResult> list = new ArrayList<>();
			while (resultSet.next()) {
				list.add(new MatchLastdayResult(resultSet.getString(1), resultSet.getString(2), resultSet.getString(3),
						bigInteger(resultSet, 4), bigInteger(resultSet, 5), resultSet.getLong(6)));
			}
			return list;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	@Override
	public List<MatchLastdayResult> getTimeAVGBetweenMatchingEvents(String tokenid, String basetoken, Long startDate,
			Long endDate, int count) throws BlockStoreException {

		PreparedStatement preparedStatement = null;
		try {
			String SELECT_AVG = "select tokenid,basetokenid,  avgprice, totalQuantity,matchday "
					+ "from matchingdaily where datediff(curdate(),str_to_date(matchday,'%Y-%m-%d'))<=30";
			String sql = SELECT_AVG + " AND  basetokenid = ? AND  tokenid = ? ";

			sql += "  ORDER BY inserttime DESC " + "LIMIT   " + count;
			preparedStatement = getConnection().prepareStatement(sql);
			preparedStatement.setString(1, basetoken);
			preparedStatement.setString(2, tokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			List<MatchLastdayResult> list = new ArrayList<>();
			DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
			while (resultSet.next()) {
				list.add(
						new MatchLastdayResult("", resultSet.getString(1), resultSet.getString(2),
								bigInteger(resultSet, 3), bigInteger(resultSet, 4),
								dateFormat.parse(resultSet.getString(5)).getTime() / 1000));
			}
			return list;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	@Override

	public void insertAccessPermission(String pubKey, String accessToken) throws BlockStoreException {
		String sql = "insert into access_permission (pubKey, accessToken, refreshTime) values (?,?,?)";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, pubKey);
			preparedStatement.setString(2, accessToken);
			preparedStatement.setLong(3, System.currentTimeMillis());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public int getCountAccessPermissionByPubKey(String pubKey, String accessToken) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				"select count(1) as count from access_permission where pubKey = ? and accessToken = ?")) {
			preparedStatement.setString(1, pubKey);
			preparedStatement.setString(2, accessToken);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getInt("count");
			}
			return 0;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void insertAccessGrant(String address) throws BlockStoreException {
		String sql = "insert into access_grant (address, createTime) VALUES (?,?)" + duplicateInsert();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, address);
			preparedStatement.setLong(2, System.currentTimeMillis());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void deleteAccessGrant(String address) throws BlockStoreException {
		String sql = "delete from access_grant where address = ?";

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			preparedStatement.setString(1, address);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public int getCountAccessGrantByAddress(String address) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("select count(1) as count from access_grant where address = ?")) {
			preparedStatement.setString(1, address);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getInt("count");
			}
			return 0;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	public List<Block> findRetryBlocks(long minHeigth) throws BlockStoreException {

		String sql = "SELECT hash,  "
				+ " height, chainlength, chainlengthlastupdate,  inserttime,  blocktype, solid, confirmed , block"
				+ "  FROM   blocks ";
		sql += " where solid >=0 and confirmed=false and height >= " + minHeigth;
		sql += " ORDER BY insertTime desc ";
		List<Block> result = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Block block = params.getDefaultSerializer().makeZippedBlock(resultSet.getBytes("block"));

				result.add(block);
			}
			return result;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	/** 2026-12-23 review item 7: local resource limits, not validator admission. */
	private static final int MAX_QUEUE_PER_CHAINLENGTH =
			Integer.getInteger("pos.maxQueuePerChainlength", 128);
	private static final int MAX_QUEUE_PER_SOURCE =
			Integer.getInteger("pos.maxQueuePerSource", 64);

	/**
	 * Resource caps are not validator admission: elected/priority-0 and
	 * suspicious non-elected rows cannot consume the capacity reserved for
	 * unknown/parent-known candidates. This keeps a one-key flood from
	 * excluding an unknown honest validator.
	 */
	private static int effectiveQueueCap(int cap, int priority) {
		if (cap <= 1) {
			return 1;
		}
		if (priority == 0) {
			return Math.max(1, cap - Math.max(1, cap / 4));
		}
		// Unverified candidates (priority 1/2) and validated non-elected
		// self-signed candidates (priority >= 3) each get a bounded half-cap
		// bucket. A flood in one class cannot consume the other's capacity.
		return Math.max(1, cap / 2);
	}

	/** Quota decision: null when rejected; empty when admitted without eviction. */
	private byte[] beginQuotaCheck(String where, Object[] bindValues, int priority, long inserttime, int cap)
			throws SQLException {
		// Eligible (0), unverified (1/2) and validated non-elected (>=3)
		// candidates each have their own quota bucket. A flood in one class can
		// neither consume nor evict another class's capacity.
		String bucket = priority == 0 ? " and qpriority = 0"
				: (priority <= 2 ? " and qpriority in (1, 2)" : " and qpriority >= 3");
		where = where + bucket;
		String countSql = "select count(*) from chainblockqueue where " + where;
		try (PreparedStatement count = getConnection().prepareStatement(countSql)) {
			bind(count, 1, bindValues);
			try (ResultSet rs = count.executeQuery()) {
				if (!rs.next() || rs.getLong(1) < cap) {
					return new byte[0];
				}
			}
		}
		String worstSql = "select hash, qpriority, inserttime from chainblockqueue where " + where
				+ " order by qpriority desc, inserttime asc, hash asc limit 1";
		try (PreparedStatement worst = getConnection().prepareStatement(worstSql)) {
			bind(worst, 1, bindValues);
			try (ResultSet rs = worst.executeQuery()) {
				if (!rs.next()) {
					return new byte[0];
				}
				int worstPriority = rs.getInt("qpriority");
				long worstTime = rs.getLong("inserttime");
				// Higher priority always evicts. Within the bounded unverified
				// bucket an equal-priority newer arrival rotates the oldest
				// anonymous row, so a flood of distinct unknown signatures
				// cannot permanently reject the next honest unclassified beacon.
				// Validated buckets stay strict (an equal-priority flood must not
				// displace an existing validated candidate).
				boolean better = priority < worstPriority;
				boolean rotateUnverified = priority == worstPriority && priority <= 2
						&& inserttime >= worstTime;
				if (!better && !rotateUnverified) {
					return null;
				}
				return rs.getBytes("hash");
			}
		}
	}

	private static void bind(PreparedStatement ps, int start, Object[] values) throws SQLException {
		for (int i = 0; i < values.length; i++) {
			Object v = values[i];
			if (v instanceof byte[]) {
				ps.setBytes(start + i, (byte[]) v);
			} else if (v instanceof Boolean) {
				ps.setBoolean(start + i, (Boolean) v);
			} else if (v instanceof Long) {
				ps.setLong(start + i, (Long) v);
			} else {
				ps.setObject(start + i, v);
			}
		}
	}

	private static boolean isRejectedQuota(byte[] result) {
		return result == null;
	}

	private void evictQueueHashes(java.util.Set<Sha256Hash> hashes) throws SQLException {
		if (hashes.isEmpty()) {
			return;
		}
		try (PreparedStatement del = getConnection()
				.prepareStatement("delete from chainblockqueue where hash = ?")) {
			for (Sha256Hash hash : hashes) {
				del.setBytes(1, hash.getBytes());
				del.executeUpdate();
			}
		}
	}

	@Override
	public void insertChainBlockQueue(ChainBlockQueue chainBlockQueue) throws BlockStoreException {
		try {
			// Duplicate insertion is a no-op; do not let it evict another row.
			try (PreparedStatement exists = getConnection()
					.prepareStatement("select 1 from chainblockqueue where hash = ?")) {
				exists.setBytes(1, chainBlockQueue.getHash());
				try (ResultSet rs = exists.executeQuery()) {
					if (rs.next()) {
						return;
					}
				}
			}
			int chainCap = effectiveQueueCap(MAX_QUEUE_PER_CHAINLENGTH, chainBlockQueue.getPriority());
			int sourceCap = effectiveQueueCap(MAX_QUEUE_PER_SOURCE, chainBlockQueue.getPriority());
			byte[] chainEvict = beginQuotaCheck("chainlength = ? and orphan = ?",
					new Object[] { chainBlockQueue.getChainlength(), chainBlockQueue.isOrphan() },
					chainBlockQueue.getPriority(), chainBlockQueue.getInserttime(),
					chainCap);
			if (isRejectedQuota(chainEvict)) {
				return;
			}
			byte[] sourceEvict = new byte[0];
			if (chainBlockQueue.getSource() != null && chainBlockQueue.getSource().length > 0) {
				sourceEvict = beginQuotaCheck("source = ? and orphan = ?",
						new Object[] { chainBlockQueue.getSource(), chainBlockQueue.isOrphan() },
						chainBlockQueue.getPriority(), chainBlockQueue.getInserttime(),
						sourceCap);
				if (isRejectedQuota(sourceEvict)) {
					return; // all quota checks pass before any eviction
				}
			}
			// All quota checks passed. Evict the union of the selected worst rows,
			// then insert; no partial eviction on a rejected admission.
			java.util.Set<Sha256Hash> evict = new java.util.HashSet<>();
			if (chainEvict.length == 32) {
				evict.add(Sha256Hash.wrap(chainEvict));
			}
			if (sourceEvict.length == 32) {
				evict.add(Sha256Hash.wrap(sourceEvict));
			}
			evictQueueHashes(evict);
			try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_CHAINBLOCKQUEUE)) {
				preparedStatement.setBytes(1, chainBlockQueue.getHash());
				preparedStatement.setBytes(2, chainBlockQueue.getBlock());
				preparedStatement.setLong(3, chainBlockQueue.getChainlength());
				preparedStatement.setBoolean(4, chainBlockQueue.isOrphan());
				preparedStatement.setLong(5, chainBlockQueue.getInserttime());
				preparedStatement.setBytes(6, chainBlockQueue.getParent());
				preparedStatement.setBytes(7, chainBlockQueue.getSource());
				preparedStatement.setInt(8, chainBlockQueue.getPriority());
				preparedStatement.executeUpdate();
			}
		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);
		}
	}

	@Override
	public List<ChainBlockQueue> selectChainblockqueueUnrewardedPrioritized(boolean orphan, int limit,
			long tipChainlength, boolean aboveTip) throws BlockStoreException {
		String rewardFilter = " and not exists (select 1 from txreward t where t.blockhash = chainblockqueue.hash) ";
		String chainlengthFilter = (aboveTip ? " and chainlength > " : " and chainlength <= ") + tipChainlength;
		String sql = SELECT_CHAINBLOCKQUEUE + " where orphan = ? " + rewardFilter + chainlengthFilter
				+ " order by case when qpriority = 0 then 0"
				+ " when parent is not null and exists (select 1 from blocks b where b.hash = chainblockqueue.parent)"
				+ " then 1 else 2 end asc,"
				+ " qpriority asc, chainlength asc, inserttime asc, hash asc limit " + limit;
		List<ChainBlockQueue> list = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setBoolean(1, orphan);
			try (ResultSet resultSet = s.executeQuery()) {
				while (resultSet.next()) {
					list.add(setChainBlockQueue(resultSet));
				}
			}
			return list;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public void deleteAllChainBlockQueue() throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(" delete from chainblockqueue ")) {
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void deleteChainBlockQueue(List<ChainBlockQueue> chainBlockQueues) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" delete from chainblockqueue  where hash = ?")) {

			for (ChainBlockQueue chainBlockQueue : chainBlockQueues) {
				preparedStatement.setBytes(1, chainBlockQueue.getHash());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<ChainBlockQueue> selectChainblockqueue(boolean orphan, int limit) throws BlockStoreException {
		return selectChainblockqueue(orphan, limit, null);
	}

	@Override
	public List<ChainBlockQueue> selectChainblockqueueUnrewarded(boolean orphan, int limit)
			throws BlockStoreException {
		return selectChainblockqueue(orphan, limit, Boolean.FALSE);
	}

	@Override
	public List<ChainBlockQueue> selectChainblockqueueUnrewarded(boolean orphan, int limit, long tipChainlength,
			boolean aboveTip) throws BlockStoreException {
		return selectChainblockqueue(orphan, limit, Boolean.FALSE,
				(aboveTip ? " and chainlength > " : " and chainlength <= ") + tipChainlength);
	}

	@Override
	public List<ChainBlockQueue> selectChainblockqueueConnected(boolean orphan, int limit)
			throws BlockStoreException {
		return selectChainblockqueue(orphan, limit, Boolean.TRUE);
	}

	/**
	 * @param inRewardChain {@code null} selects every queued row; otherwise the
	 *        window is restricted to rows present ({@code TRUE}) or absent
	 *        ({@code FALSE}) in {@code txreward}.
	 */
	private List<ChainBlockQueue> selectChainblockqueue(boolean orphan, int limit, Boolean inRewardChain)
			throws BlockStoreException {
		return selectChainblockqueue(orphan, limit, inRewardChain, "");
	}

	private List<ChainBlockQueue> selectChainblockqueue(boolean orphan, int limit, Boolean inRewardChain,
			String chainlengthFilter) throws BlockStoreException {

		String rewardFilter = inRewardChain == null ? ""
				: (inRewardChain.booleanValue()
						? " and exists (select 1 from txreward t where t.blockhash = chainblockqueue.hash) "
						: " and not exists (select 1 from txreward t where t.blockhash = chainblockqueue.hash) ");
		PreparedStatement s = null;
		List<ChainBlockQueue> list = new ArrayList<>();
		try {
			s = getConnection().prepareStatement(
					SELECT_CHAINBLOCKQUEUE + " where orphan =? " + rewardFilter + chainlengthFilter
							+ " order by chainlength asc, inserttime asc, hash asc"
							+ " limit " + limit);
			s.setBoolean(1, orphan);
			ResultSet resultSet = s.executeQuery();
			while (resultSet.next()) {
				list.add(setChainBlockQueue(resultSet));
			}
			return list;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {

				}
		}
	}

	private ChainBlockQueue setChainBlockQueue(ResultSet resultSet) throws SQLException {
		ChainBlockQueue q = new ChainBlockQueue(resultSet.getBytes("hash"), resultSet.getBytes("block"),
				resultSet.getLong("chainlength"), resultSet.getBoolean("orphan"), resultSet.getLong("inserttime"));
		q.setParent(resultSet.getBytes("parent"));
		q.setSource(resultSet.getBytes("source"));
		q.setPriority(resultSet.getInt("qpriority"));
		return q;
	}

	@Override
	public void insertLockobject(LockObject lockObject) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" insert into lockobject (lockobjectid, locktime) values (?, ?)  ")) {
			preparedStatement.setString(1, lockObject.getLockobjectid());
			preparedStatement.setLong(2, lockObject.getLocktime());
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public boolean updateLockobject(String lockobjectid, long expectedTime, long updatedTime)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" update lockobject set locktime = ? where lockobjectid = ? and locktime = ? ")) {
			preparedStatement.setLong(1, updatedTime);
			preparedStatement.setString(2, lockobjectid);
			preparedStatement.setLong(3, expectedTime);
			return preparedStatement.executeUpdate() == 1;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteLockobject(String lockobjectid) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" delete from lockobject  where lockobjectid = ?")) {
			preparedStatement.setString(1, lockobjectid);
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public boolean supportsConditionalLockDelete() {
		return true;
	}

	@Override
	public boolean deleteLockobject(String lockobjectid, long expectedTime)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				" delete from lockobject where lockobjectid = ? and locktime = ? ")) {
			preparedStatement.setString(1, lockobjectid);
			preparedStatement.setLong(2, expectedTime);
			return preparedStatement.executeUpdate() == 1;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteAllLockobject() throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(" delete from lockobject ")) {
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void saveAvgPrice(AVGMatchResult matchResult) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				" insert into matchingdaily(matchday,tokenid,basetokenid,avgprice,totalQuantity,highprice,lowprice,inserttime) values(?,?,?,?,?,?,?,?) ")) {
			preparedStatement.setString(1, matchResult.getMatchday());
			preparedStatement.setString(2, matchResult.getTokenid());
			preparedStatement.setString(3, matchResult.getBasetokenid());
			preparedStatement.setBigDecimal(4, new java.math.BigDecimal(matchResult.getPrice()));
			preparedStatement.setBigDecimal(5, new java.math.BigDecimal(matchResult.getExecutedQuantity()));
			preparedStatement.setBigDecimal(6, new java.math.BigDecimal(matchResult.getHignprice()));
			preparedStatement.setBigDecimal(7, new java.math.BigDecimal(matchResult.getLowprice()));
			preparedStatement.setLong(8, new Date().getTime());
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void batchAddAvgPrice() throws Exception {
		List<Long> times = selectTimesUntilNow();
		for (Long time : times) {
			Date date = new Date(time * 1000);
			DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
			String day = dateFormat.format(date);
			if (getCountMatching(day) == 0) {
				DateFormat dateFormat0 = new SimpleDateFormat("yyyy-MM-dd-HH:mm:ss:SSS");
				Date startDate = dateFormat0.parse(day + "-00:00:00:000");
				Date endDate = dateFormat0.parse(day + "-23:59:59:999");
				List<AVGMatchResult> list = queryTickerByTime(startDate.getTime(), endDate.getTime());
				if (list != null && !list.isEmpty()) {
					List<String> tokenids = new ArrayList<>();
					for (AVGMatchResult matchResult : list) {
						tokenids.add(matchResult.getTokenid() + "-" + matchResult.getBasetokenid());
						saveAvgPrice(matchResult);

					}
					addLastdayPrice(tokenids);
				}
			}
		}

	}

	public void addLastdayPrice(List<String> tokenids) throws Exception {
		if (tokenids != null && !tokenids.isEmpty()) {
			Date yesterdayDate = new Date(System.currentTimeMillis() - 86400000L);
			DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
			String yesterday = dateFormat.format(yesterdayDate);
			DateFormat dateFormat0 = new SimpleDateFormat("yyyy-MM-dd-HH:mm:ss:SSS");
			long starttime = dateFormat0.parse(yesterday + "-00:00:00:000").getTime();
			long endtime = dateFormat0.parse(yesterday + "-23:59:59:999").getTime();
			for (String tokenid : tokenids) {
				MatchResult tempMatchResult = queryTickerLast(starttime, endtime, tokenid.split("-")[0],
						tokenid.split("-")[1]);
				if (tempMatchResult != null) {
					deleteLastdayPrice(tempMatchResult);
					saveLastdayPrice(tempMatchResult);
				}

			}
		}

	}

	public void saveLastdayPrice(MatchResult matchResult) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				" insert into matchinglastday(tokenid,basetokenid,price,executedQuantity ,inserttime) values(?,?,?,?,? ) ")) {

			preparedStatement.setString(1, matchResult.getTokenid());
			preparedStatement.setString(2, matchResult.getBasetokenid());
			preparedStatement.setBigDecimal(3, new java.math.BigDecimal(matchResult.getPrice()));
			preparedStatement.setBigDecimal(4, new java.math.BigDecimal(matchResult.getExecutedQuantity()));

			preparedStatement.setLong(5, new Date().getTime());
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	public void deleteLastdayPrice(MatchResult matchResult) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("delete from  matchinglastday where tokenid=? and basetokenid=? ")) {

			preparedStatement.setString(1, matchResult.getTokenid());
			preparedStatement.setString(2, matchResult.getBasetokenid());
			preparedStatement.execute();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	public List<Long> selectTimesUntilNow() throws BlockStoreException {
		PreparedStatement preparedStatement = null;
		Date yesterdayDate = new Date(System.currentTimeMillis() - 86400000L);
		DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
		String yesterday = dateFormat.format(yesterdayDate);
		DateFormat dateFormat0 = new SimpleDateFormat("yyyy-MM-dd-HH:mm:ss:SSS");

		try {
			long time = dateFormat0.parse(yesterday + "-23:59:59:999").getTime();
			preparedStatement = getConnection()
					.prepareStatement(" select inserttime from matching where inserttime<=? order by  inserttime asc");
			preparedStatement.setLong(1, time / 1000);
			ResultSet resultSet = preparedStatement.executeQuery();
			List<Long> times = new ArrayList<>();
			while (resultSet.next()) {
				times.add(resultSet.getLong(1));

			}
			return times;
		} catch (Exception e) {
			throw new BlockStoreException(e);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	public int getCountMatching(String matchday) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" select count(1) from matchingdaily where matchday=?  ")) {
			preparedStatement.setString(1, matchday);
			ResultSet resultSet = preparedStatement.executeQuery();
			int count = 0;
			if (resultSet.next()) {
				count = resultSet.getInt(1);
			}
			return count;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<AVGMatchResult> queryTickerByTime(long starttime, long endtime) throws BlockStoreException {
		PreparedStatement preparedStatement = null;

		DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");

		String matchday = dateFormat.format(starttime);
		try {
			preparedStatement = getConnection().prepareStatement(" select tokenid,basetokenid,sum(price),count(price),"
					+ "max(price),min(price),sum(executedQuantity)"
					+ " from matching where inserttime>=? and inserttime<=? group by tokenid,basetokenid  ");
			preparedStatement.setLong(1, starttime / 1000);
			preparedStatement.setLong(2, endtime / 1000);
			ResultSet resultSet = preparedStatement.executeQuery();
			List<AVGMatchResult> orderTickers = new ArrayList<>();
			while (resultSet.next()) {
				AVGMatchResult matchResult = new AVGMatchResult();
				matchResult.setTokenid(resultSet.getString(1));
				matchResult.setBasetokenid(resultSet.getString(2));
				java.math.BigInteger priceSum = bigInteger(resultSet, 3);
				java.math.BigInteger tradeCount = bigInteger(resultSet, 4);
				matchResult.setPrice(priceSum.divide(tradeCount));
				BigDecimal avgprice = new BigDecimal(priceSum).divide(new BigDecimal(tradeCount),
						RoundingMode.HALF_DOWN);
				matchResult.setAvgprice(avgprice);
				matchResult.setMatchday(matchday);
				matchResult.setHignprice(bigInteger(resultSet, 5));
				matchResult.setLowprice(bigInteger(resultSet, 6));
				matchResult.setExecutedQuantity(bigInteger(resultSet, 7));
				orderTickers.add(matchResult);

			}
			return orderTickers;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}
	}

	public MatchResult queryTickerLast(long starttime, long endtime, String tokenid, String basetokenid)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" select tokenid,basetokenid,  price,  executedQuantity "
						+ " from matching where inserttime>=? and inserttime<=?   and  tokenid=? and basetokenid=?  ")) {
			preparedStatement.setLong(1, starttime / 1000);
			preparedStatement.setLong(2, endtime / 1000);
			preparedStatement.setString(3, tokenid);
			preparedStatement.setString(4, basetokenid);
			ResultSet resultSet = preparedStatement.executeQuery();
			MatchResult matchResult = null;
			if (resultSet.next()) {
				matchResult = new MatchResult();
				matchResult.setTokenid(resultSet.getString(1));
				matchResult.setBasetokenid(resultSet.getString(2));
				matchResult.setPrice(bigInteger(resultSet, 3));
				matchResult.setExecutedQuantity(bigInteger(resultSet, 4));
			}
			return matchResult;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public LockObject selectLockobject(String lockobjectid) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(" select lockobjectid, locktime from lockobject  where lockobjectid = ?")) {
			preparedStatement.setString(1, lockobjectid);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return new LockObject(lockobjectid, resultSet.getLong("locktime"));
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public LockObject selectLockobjectForUpdate(String lockobjectid) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				" select lockobjectid, locktime from lockobject where lockobjectid = ? for update")) {
			preparedStatement.setString(1, lockobjectid);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return new LockObject(lockobjectid, resultSet.getLong("locktime"));
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<Coin> getAccountBalance(String address, String tokenid) throws BlockStoreException {
		PreparedStatement preparedStatement = null;
		List<Coin> list = new ArrayList<>();
		try {
			String sql = " select address, tokenid,coinvalue from accountBalance  where 1=1 ";

			if (address != null && !address.trim().isEmpty()) {
				sql += " and address = ?";
			}
			if (tokenid != null && !tokenid.trim().isEmpty()) {
				sql += " and tokenid = ?";
			}
			preparedStatement = getConnection().prepareStatement(sql);
			int i = 1;

			if (address != null && !address.trim().isEmpty()) {
				preparedStatement.setString(i++, address);
			}
			if (tokenid != null && !tokenid.trim().isEmpty()) {
				preparedStatement.setString(i, tokenid);
			}

			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Coin coin = new Coin(new BigInteger(resultSet.getBytes("coinvalue")), resultSet.getString("tokenid"));
				list.add(coin);
			}
			return list;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}

	}

	public Map<String, Map<String, Coin>> queryOutputsMap(String address, String tokenid) throws BlockStoreException {
		PreparedStatement preparedStatement = null;
		Map<String, Map<String, Coin>> map = new HashMap<>();
		try {
			String sql = " select toaddress, tokenid,coinvalue,fromaddress from outputs  where spent = false";
			if (address != null && !address.trim().isEmpty()) {
				sql += " and toaddress = ?";
			}
			if (tokenid != null && !tokenid.trim().isEmpty()) {
				sql += " and tokenid = ?";
			}
			preparedStatement = getConnection().prepareStatement(sql);
			int i = 1;

			if (address != null && !address.trim().isEmpty()) {
				preparedStatement.setString(i++, address);
			}
			if (tokenid != null && !tokenid.trim().isEmpty()) {
				preparedStatement.setString(i, tokenid);
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {

				String tempTokenid = resultSet.getString("tokenid");
				String tempAddress = resultSet.getString("toaddress");
				if (!map.containsKey(tempAddress)) {
					Map<String, Coin> tokenMap = new HashMap<>();
					map.put(tempAddress, tokenMap);
				}
				Map<String, Coin> tempMap = map.get(tempAddress);
				Coin amount = new Coin(new BigInteger(resultSet.getBytes("coinvalue")), tempTokenid);
				if (tempMap.containsKey(tempTokenid)) {
					amount = amount.add(tempMap.get(tempTokenid));
				}
				tempMap.put(tempTokenid, amount);
				map.put(tempAddress, tempMap);
			}
			return map;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {

				}
			}
		}

	}

	public void addAccountCoinBatch(Map<String, Map<String, Coin>> toAddressMap) throws BlockStoreException {

		PreparedStatement s = null;
		try {
			s = getConnection().prepareStatement(
					"insert into accountBalance (address, tokenid,coinvalue,lastblockhash,address_tokenid_md5) values(?,?,?,?,?)");

			for (String toaddress : toAddressMap.keySet()) {
				for (String tokenid : toAddressMap.get(toaddress).keySet()) {
					s.setString(1, toaddress);
					s.setString(2, tokenid);
					s.setBytes(3, toAddressMap.get(toaddress).get(tokenid).getValue().toByteArray());
					s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
					s.setObject(5, java.util.UUID.nameUUIDFromBytes(
							(toaddress + "\0" + tokenid).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
					s.addBatch();

				}

			}

			s.executeBatch();
			s.close();
		} catch (SQLException e) {
			if (!(getDuplicateKeyErrorCode().equals(e.getSQLState())))
				throw new BlockStoreException(e);
		} finally {
			if (s != null) {
				try {
					if (s.getConnection() != null)
						s.close();
				} catch (SQLException e) {
					// throw new BlockStoreException(e);
				}
			}
		}
	}

	public void deleteAccountCoin(String address, String tokenid) throws BlockStoreException {

		PreparedStatement preparedStatement = null;
		try {
			String sql = " delete  from accountBalance  where 1=1 ";
			if (address != null && !address.trim().isEmpty()) {
				sql += " and  address = ?";
			}
			if (tokenid != null && !tokenid.trim().isEmpty()) {
				sql += " and tokenid = ?";
			}
			preparedStatement = getConnection().prepareStatement(sql);
			int i = 1;

			if (address != null && !address.trim().isEmpty()) {
				preparedStatement.setString(i++, address);
			}
			if (tokenid != null && !tokenid.trim().isEmpty()) {
				preparedStatement.setString(i, tokenid);
			}

			preparedStatement.executeUpdate();
			preparedStatement.close();
		} catch (SQLException e) {
			if (!(getDuplicateKeyErrorCode().equals(e.getSQLState())))
				throw new BlockStoreException(e);
		} finally {
			if (preparedStatement != null) {
				try {
					if (preparedStatement.getConnection() != null)
						preparedStatement.close();
				} catch (SQLException e) {
					// throw new BlockStoreException(e);
				}
			}
		}
	}

	/*
	 * UTXO 100 output record -> pay 30 -> update 100, address1 spent, add new 30
	 * address2 and 70 address1 from =address1 List
	 */
	@Override
	public void calculateAccount(String address, String tokenid) throws BlockStoreException {
		// collect all different address and tokenid as list and calculate the account

		deleteAccountCoin(address, tokenid);
		Map<String, Map<String, Coin>> toAddressMap = queryOutputsMap(address, tokenid);
		addAccountCoinBatch(toAddressMap);
	}








	@Override
	public void saveAnchor(AnchorRecord anchor) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(INSERT_ANCHOR_SQL)) {
			s.setString(1, anchor.getChainId());
			s.setString(2, anchor.getEventId());
			s.setString(3, anchor.getL1RewardHeadHash().toString());
			s.setLong(4, anchor.getL1Height());
			s.setString(5, anchor.getConfirmedRoot() != null ? anchor.getConfirmedRoot().toString() : null);
			s.setString(6, anchor.getSignatureHex());
			s.setString(7, anchor.getSignatureHexList());
			s.setString(8, anchor.getSpvProofHex());
			s.setString(9, anchor.getBurnJson());
			s.setString(10, anchor.getBlockHash().toString());
			s.setBoolean(11, anchor.isConfirmed());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void upsertAnchor(AnchorRecord anchor) throws BlockStoreException {
		final String sql = "INSERT INTO anchor (chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, "
				+ "signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
				+ "ON CONFLICT (blockhash) DO UPDATE SET eventId = EXCLUDED.eventId, "
				+ "l1RewardHeadHash = EXCLUDED.l1RewardHeadHash, confirmedRoot = EXCLUDED.confirmedRoot, "
				+ "signatureHex = EXCLUDED.signatureHex, signatureHexList = EXCLUDED.signatureHexList, "
				+ "spvProofHex = EXCLUDED.spvProofHex, burnJson = EXCLUDED.burnJson, "
				+ "blockHash = EXCLUDED.blockHash, confirmed = EXCLUDED.confirmed";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setString(1, anchor.getChainId());
			s.setString(2, anchor.getEventId());
			s.setString(3, anchor.getL1RewardHeadHash().toString());
			s.setLong(4, anchor.getL1Height());
			s.setString(5, anchor.getConfirmedRoot() != null ? anchor.getConfirmedRoot().toString() : null);
			s.setString(6, anchor.getSignatureHex());
			s.setString(7, anchor.getSignatureHexList());
			s.setString(8, anchor.getSpvProofHex());
			s.setString(9, anchor.getBurnJson());
			s.setString(10, anchor.getBlockHash().toString());
			s.setBoolean(11, anchor.isConfirmed());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public AnchorRecord getAnchorByChainIdAndHeight(String chainId, long l1Height) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_ANCHOR_BY_CHAINID_HEIGHT_SQL)) {
			s.setString(1, chainId);
			s.setLong(2, l1Height);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) {
					return setAnchorRecord(rs);
				}
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<AnchorRecord> getAnchorsByChainId(String chainId, long sinceHeight, int limit)
			throws BlockStoreException {
		List<AnchorRecord> result = new ArrayList<>();
		String sql = SELECT_ANCHORS_BY_CHAINID_SQL + " LIMIT ?";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setString(1, chainId);
			s.setLong(2, sinceHeight);
			s.setInt(3, limit);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.add(setAnchorRecord(rs));
				}
			}
			return result;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<AnchorRecord> getAnchorsByChainId(String chainId, long sinceHeight, String sinceBlockHash,
			int limit) throws BlockStoreException {
		if (sinceBlockHash == null || sinceBlockHash.isBlank()) {
			return getAnchorsByChainId(chainId, sinceHeight, limit);
		}
		List<AnchorRecord> result = new ArrayList<>();
		String sql = SELECT_ANCHORS_BY_CHAINID_AFTER_SQL + " LIMIT ?";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setString(1, chainId);
			s.setLong(2, sinceHeight);
			s.setLong(3, sinceHeight);
			s.setString(4, sinceBlockHash);
			s.setInt(5, limit);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.add(setAnchorRecord(rs));
				}
			}
			return result;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public AnchorRecord getLatestAnchorByChainId(String chainId) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_LATEST_ANCHOR_BY_CHAINID_SQL)) {
			s.setString(1, chainId);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) {
					return setAnchorRecord(rs);
				}
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public AnchorRecord getLatestConfirmedAnchorByChainId(String chainId) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_LATEST_CONFIRMED_ANCHOR_BY_CHAINID_SQL)) {
			s.setString(1, chainId);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) {
					return setAnchorRecord(rs);
				}
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public AnchorRecord getAnchorByBlockHash(Sha256Hash blockHash) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_ANCHOR_BY_BLOCKHASH_SQL)) {
			s.setString(1, blockHash.toString());
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) {
					return setAnchorRecord(rs);
				}
			}
			return null;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<AnchorRecord> getAllAnchors() throws BlockStoreException {
		List<AnchorRecord> result = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_ALL_ANCHORS_SQL)) {
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.add(setAnchorRecord(rs));
				}
			}
			return result;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateAnchorConfirmed(String chainId, long l1Height, boolean confirmed) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(UPDATE_ANCHOR_CONFIRMED_SQL)) {
			s.setBoolean(1, confirmed);
			s.setString(2, chainId);
			s.setLong(3, l1Height);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateAnchorConfirmedByBlockHash(Sha256Hash blockHash, boolean confirmed)
			throws BlockStoreException {
		if (blockHash == null) {
			return;
		}
		try (PreparedStatement s = getConnection()
				.prepareStatement(UPDATE_ANCHOR_CONFIRMED_BY_BLOCK_SQL)) {
			s.setBoolean(1, confirmed);
			s.setString(2, blockHash.toString());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void saveVaultUTXO(VaultRecord vault) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(INSERT_VAULT_SQL)) {
			s.setString(1, vault.getChainId());
			s.setString(2, vault.getUtxoBlockHash().toString());
			s.setLong(3, vault.getUtxoIndex());
			s.setString(4, vault.getPegInBlockHash() != null ? vault.getPegInBlockHash().toString() : null);
			s.setLong(5, vault.getAmount());
			s.setString(6, vault.getTokenIdHex());
			s.setString(7, vault.getOwnerAddress());
			s.setBoolean(8, vault.isSpent());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public boolean isVaultOutput(Sha256Hash blockHash, long index) throws BlockStoreException {
		// V3: the peg-in transaction's output 0 is the vault output; the release
		// spends (pegInBlockHash, 0).
		if (blockHash == null || index != 0) {
			return false;
		}
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT 1 FROM vault WHERE (pegInBlockHash = ? OR utxoBlockHash = ?) LIMIT 1")) {
			// Legacy rows have no pegInBlockHash; processPegOut then spends the
			// original utxoBlockHash, so accept either form for output 0.
			String hash = blockHash.toString();
			s.setString(1, hash);
			s.setString(2, hash);
			try (ResultSet rs = s.executeQuery()) {
				return rs.next();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<VaultRecord> getVaultUTXOsByChainId(String chainId, boolean spent) throws BlockStoreException {
		List<VaultRecord> result = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_VAULT_BY_CHAINID_SQL)) {
			s.setString(1, chainId);
			s.setBoolean(2, spent);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.add(setVaultRecord(rs));
				}
			}
			return result;
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void markVaultUTXOSpent(String chainId, Sha256Hash utxoBlockHash, long utxoIndex) throws BlockStoreException {
		setVaultUTXOSpent(chainId, utxoBlockHash, utxoIndex, true);
	}

	@Override
	public void setVaultUTXOSpent(String chainId, Sha256Hash utxoBlockHash, long utxoIndex, boolean spent)
			throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(UPDATE_VAULT_SPENT_SQL)) {
			s.setBoolean(1, spent);
			s.setString(2, chainId);
			s.setString(3, utxoBlockHash.toString());
			s.setLong(4, utxoIndex);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteVaultUTXO(String chainId, Sha256Hash utxoBlockHash, long utxoIndex)
			throws BlockStoreException {
		if (chainId == null || utxoBlockHash == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(DELETE_VAULT_SQL)) {
			s.setString(1, chainId);
			s.setString(2, utxoBlockHash.toString());
			s.setLong(3, utxoIndex);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteVaultUTXOsByPegInBlockHash(Sha256Hash pegInBlockHash) throws BlockStoreException {
		if (pegInBlockHash == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(DELETE_VAULT_BY_PEG_IN_BLOCK_SQL)) {
			s.setString(1, pegInBlockHash.toString());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	private VaultRecord setVaultRecord(ResultSet rs) throws SQLException {
		VaultRecord v = new VaultRecord();
		v.setChainId(rs.getString("chainId"));
		String hash = rs.getString("utxoBlockHash");
		if (hash != null) v.setUtxoBlockHash(Sha256Hash.wrap(hash));
		v.setUtxoIndex(rs.getLong("utxoIndex"));
		String pegHash = rs.getString("pegInBlockHash");
		if (pegHash != null && !pegHash.isEmpty()) v.setPegInBlockHash(Sha256Hash.wrap(pegHash));
		v.setAmount(rs.getLong("amount"));
		v.setTokenIdHex(rs.getString("tokenIdHex"));
		v.setOwnerAddress(rs.getString("ownerAddress"));
		v.setSpent(rs.getBoolean("spent"));
		return v;
	}

	@Override
	public void saveStakeDeposit(StakeRecord stake) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("INSERT INTO stake_deposits "
					+ "(pubkey, amount, withdrawal_credentials, activated_epoch, slashed, withdrawable_epoch, blockhash, txhash, refund_lock, randao_commitment, pubkey_md5) "
					+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (pubkey_md5) DO NOTHING")) {
			s.setBytes(1, stake.getPubkey());
			s.setLong(2, stake.getAmount().longValue());
			s.setBytes(3, stake.getWithdrawalCredentials());
			s.setLong(4, stake.getActivatedEpoch());
			s.setBoolean(5, stake.isSlashed());
			s.setLong(6, stake.getWithdrawableEpoch());
			s.setBytes(7, stake.getBlockHash() != null ? stake.getBlockHash().getBytes() : null);
			s.setBytes(8, stake.getTxHash() != null ? stake.getTxHash().getBytes() : null);
			s.setBoolean(9, stake.isRefundLock());
			s.setBytes(10, stake.getRandaoCommitment());
			s.setObject(11, java.util.UUID.nameUUIDFromBytes(stake.getPubkey()));
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateStakeDepositAmount(byte[] pubkey, long newAmount, Sha256Hash blockHash, Sha256Hash txHash,
			long activatedEpoch) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_deposits SET amount = ?, blockhash = ?, txhash = ?, activated_epoch = ? WHERE pubkey = ?")) {
			s.setLong(1, newAmount);
			s.setBytes(2, blockHash != null ? blockHash.getBytes() : null);
			s.setBytes(3, txHash != null ? txHash.getBytes() : null);
			s.setLong(4, activatedEpoch);
			s.setBytes(5, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateStakeDepositCredentials(byte[] pubkey, byte[] withdrawalCredentials)
			throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_deposits SET withdrawal_credentials = ? WHERE pubkey = ?")) {
			s.setBytes(1, withdrawalCredentials);
			s.setBytes(2, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateStakeDepositRandaoCommitment(byte[] pubkey, byte[] randaoCommitment)
			throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_deposits SET randao_commitment = ? WHERE pubkey = ?")) {
			s.setBytes(1, randaoCommitment);
			s.setBytes(2, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<StakeRecord> getStakeDepositsByBlockHash(Sha256Hash blockHash) throws BlockStoreException {
		List<StakeRecord> list = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT * FROM stake_deposits WHERE blockhash = ?")) {
			s.setBytes(1, blockHash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) list.add(setStakeRecord(rs));
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	@Override
	public StakeRecord getStakeDepositByOutput(Sha256Hash blockHash, Sha256Hash txHash) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT * FROM stake_deposits WHERE blockhash = ? AND txhash = ? LIMIT 1")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) return setStakeRecord(rs);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return null;
	}

	@Override
	public void replaceStoredBlockBytes(Block block) throws BlockStoreException {
		if (block == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE blocks SET block = ? WHERE hash = ? AND solid < 0 AND block IS DISTINCT FROM ?")) {
			byte[] raw = block.unsafeBitcoinSerialize();
			s.setBytes(1, raw);
			s.setBytes(2, block.getHash().getBytes());
			s.setBytes(3, raw);
			if (s.executeUpdate() > 0) {
				log.info("P5: replaced unvalidated stored bytes of block {}", block.getHashAsString());
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	// ---- C6: bonded outputs as a set -------------------------------------

	@Override
	public void saveStakeBond(StakeBond bond) throws BlockStoreException {
		if (bond == null || bond.getBlockHash() == null || bond.getTxHash() == null
				|| bond.getPubkey() == null || bond.getAmount() == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"INSERT INTO stake_bonds (blockhash, txhash, outputindex, pubkey, amount, activated_epoch) "
						+ "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (blockhash, txhash, outputindex) DO NOTHING")) {
			s.setBytes(1, bond.getBlockHash().getBytes());
			s.setBytes(2, bond.getTxHash().getBytes());
			s.setLong(3, bond.getOutputIndex());
			s.setBytes(4, bond.getPubkey());
			s.setLong(5, bond.getAmount().longValue());
			s.setLong(6, bond.getActivatedEpoch());
			if (s.executeUpdate() > 0) {
				net.bigtai.server.service.base.ConsensusFixMetrics.noteBondRowWritten();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<StakeBond> getStakeBonds(byte[] pubkey) throws BlockStoreException {
		return stakeBonds(pubkey, true);
	}

	@Override
	public List<StakeBond> getStakeBondsIncludingBurned(byte[] pubkey) throws BlockStoreException {
		return stakeBonds(pubkey, false);
	}

	/**
	 * B0/H5 (2026-12-05 review): a bond is LIVE while its burn position is NULL.
	 * The STAKE block's branch-keyed confirmation ledger is the chain fact; the
	 * node-local {@code confirmed} flag is only a fast path, so a replaying node
	 * whose flag has not caught up still sees a confirmed bond.
	 */
	private List<StakeBond> stakeBonds(byte[] pubkey, boolean liveOnly) throws BlockStoreException {
		List<StakeBond> list = new ArrayList<>();
		String sql = "SELECT sb.*, b.confirmed AS blk_confirmed FROM stake_bonds sb "
				+ "LEFT JOIN blocks b ON b.hash = sb.blockhash "
				+ "WHERE sb.pubkey = ?" + (liveOnly ? " AND sb.burned_at IS NULL" : "")
				+ " ORDER BY b.height ASC NULLS FIRST, sb.blockhash ASC, sb.outputindex ASC";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setBytes(1, pubkey);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					StakeBond bond = setStakeBond(rs);
					if (!liveOnly) {
						list.add(bond);
						continue;
					}
					boolean confirmed = false;
					try {
						confirmed = rs.getBoolean("blk_confirmed");
					} catch (SQLException ignore) {
						// no blocks row
					}
					if (confirmed || net.bigtai.server.service.StakeService
							.earliestStakeConfirmationPosition(bond.getBlockHash(), this) >= 0) {
						list.add(bond);
					}
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	@Override
	public void markStakeBondBurned(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			long burnedAt, Sha256Hash burnedBy) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_bonds SET burned_at = ?, burned_by = ? "
						+ "WHERE blockhash = ? AND txhash = ? AND outputindex = ?")) {
			s.setLong(1, burnedAt);
			s.setBytes(2, burnedBy == null ? null : burnedBy.getBytes());
			s.setBytes(3, blockHash.getBytes());
			s.setBytes(4, txHash.getBytes());
			s.setLong(5, outputIndex);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		if (burnedBy != null) {
			// C2: keep every branch's burn, not just the newest writer.
			try (PreparedStatement s = getConnection().prepareStatement(
					"INSERT INTO stake_bond_burns (blockhash, txhash, outputindex, burned_by, burned_at) "
							+ "VALUES (?, ?, ?, ?, ?) ON CONFLICT "
							+ "(blockhash, txhash, outputindex, burned_by) DO NOTHING")) {
				s.setBytes(1, blockHash.getBytes());
				s.setBytes(2, txHash.getBytes());
				s.setLong(3, outputIndex);
				s.setBytes(4, burnedBy.getBytes());
				s.setLong(5, burnedAt);
				s.executeUpdate();
			} catch (SQLException e) {
				throw new BlockStoreException(e);
			}
		}
	}

	@Override
	public List<Sha256Hash> getStakeBondBurns(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException {
		List<Sha256Hash> burns = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT burned_by FROM stake_bond_burns "
						+ "WHERE blockhash = ? AND txhash = ? AND outputindex = ? ORDER BY burned_at ASC")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					byte[] burnedBy = rs.getBytes(1);
					if (burnedBy != null) {
						burns.add(Sha256Hash.wrap(burnedBy));
					}
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return burns;
	}

	@Override
	public long getStakeBondBurnPosition(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			Sha256Hash burnedBy) throws BlockStoreException {
		if (blockHash == null || txHash == null || burnedBy == null) {
			return -1L;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT burned_at FROM stake_bond_burns "
						+ "WHERE blockhash = ? AND txhash = ? AND outputindex = ? AND burned_by = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			s.setBytes(4, burnedBy.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) {
					long position = rs.getLong(1);
					return rs.wasNull() ? -1L : position;
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return -1L;
	}

	@Override
	public void clearStakeBondBurned(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_bonds SET burned_at = NULL, burned_by = NULL "
						+ "WHERE blockhash = ? AND txhash = ? AND outputindex = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM stake_bond_burns WHERE blockhash = ? AND txhash = ? AND outputindex = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void clearStakeBondBurnedBy(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			Sha256Hash burnedBy) throws BlockStoreException {
		clearStakeBondBurnRow(blockHash, txHash, outputIndex, burnedBy);
	}

	/** Removes ONE branch's burn history row; other branches' burns remain. */
	private void clearStakeBondBurnRow(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			Sha256Hash burnedBy) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM stake_bond_burns WHERE blockhash = ? AND txhash = ? AND outputindex = ? "
						+ "AND burned_by = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			s.setBytes(4, burnedBy == null ? null : burnedBy.getBytes());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		// If the newest writer was this branch, fall back to any remaining
		// branch's burn so stake_bonds.burned_by is still a real burn marker.
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT burned_at, burned_by FROM stake_bond_burns "
						+ "WHERE blockhash = ? AND txhash = ? AND outputindex = ? "
						+ "ORDER BY burned_at DESC LIMIT 1")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) {
					try (PreparedStatement u = getConnection().prepareStatement(
							"UPDATE stake_bonds SET burned_at = ?, burned_by = ? "
									+ "WHERE blockhash = ? AND txhash = ? AND outputindex = ?")) {
						u.setLong(1, rs.getLong(1));
						u.setBytes(2, rs.getBytes(2));
						u.setBytes(3, blockHash.getBytes());
						u.setBytes(4, txHash.getBytes());
						u.setLong(5, outputIndex);
						u.executeUpdate();
					}
					return;
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		clearStakeBondBurned(blockHash, txHash, outputIndex);
	}

	@Override
	public List<StakeBond> getStakeBondsByBlock(Sha256Hash blockHash) throws BlockStoreException {
		List<StakeBond> list = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT * FROM stake_bonds WHERE blockhash = ? ORDER BY outputindex ASC")) {
			s.setBytes(1, blockHash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) list.add(setStakeBond(rs));
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	@Override
	public StakeBond getStakeBondByOutput(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException {
		if (blockHash == null || txHash == null) {
			return null;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT * FROM stake_bonds WHERE blockhash = ? AND txhash = ? AND outputindex = ? LIMIT 1")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) return setStakeBond(rs);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return null;
	}

	@Override
	public void deleteStakeBond(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException {
		if (blockHash == null || txHash == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM stake_bonds WHERE blockhash = ? AND txhash = ? AND outputindex = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, outputIndex);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteStakeBondsByBlock(Sha256Hash blockHash) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM stake_bonds WHERE blockhash = ?")) {
			s.setBytes(1, blockHash.getBytes());
			int removed = s.executeUpdate();
			for (int i = 0; i < removed; i++) {
				net.bigtai.server.service.base.ConsensusFixMetrics.noteBondRowReverted();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteStakeBondsByPubkey(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement("DELETE FROM stake_bonds WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<Block> getStakeBlocksAbove(long afterHeight, int limit) throws BlockStoreException {
		List<Block> list = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				// Confirmed and validated only: an unconfirmed or invalid (solid < 2)
				// STAKE block is gossip, not a bond — seeding it would let anyone
				// plant guarded outputs on this node.
				"SELECT block FROM blocks WHERE blocktype = ? AND height > ? AND confirmed = TRUE AND solid = 2 "
						+ "ORDER BY height ASC LIMIT ?")) {
			s.setString(1, net.bigtai.core.BlockType.BLOCKTYPE_STAKE.name());
			s.setLong(2, afterHeight);
			s.setInt(3, limit);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					Block b = parseStoredBlock(rs);
					if (b != null) list.add(b);
				}
			}
		} catch (SQLException | java.io.IOException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	/** Maps a {@code stake_bonds} row (optionally joined to {@code blocks}). */
	private StakeBond setStakeBond(ResultSet rs) throws SQLException {
		StakeBond bond = new StakeBond();
		bond.setBlockHash(Sha256Hash.wrap(rs.getBytes("blockhash")));
		bond.setTxHash(Sha256Hash.wrap(rs.getBytes("txhash")));
		bond.setOutputIndex(rs.getLong("outputindex"));
		bond.setPubkey(rs.getBytes("pubkey"));
		bond.setAmount(java.math.BigInteger.valueOf(rs.getLong("amount")));
		bond.setActivatedEpoch(rs.getLong("activated_epoch"));
		try {
			long burnedAt = rs.getLong("burned_at");
			bond.setBurnedAt(rs.wasNull() ? -1L : burnedAt);
		} catch (SQLException missing) {
			bond.setBurnedAt(-1L);
		}
		try {
			byte[] burnedBy = rs.getBytes("burned_by");
			bond.setBurnedBy(burnedBy == null ? null : Sha256Hash.wrap(burnedBy));
		} catch (SQLException missing) {
			bond.setBurnedBy(null);
		}
		return bond;
	}

	@Override
	public StakeRecord getStakeDeposit(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT * FROM stake_deposits WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) return setStakeRecord(rs);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return null;
	}

	@Override
 	public List<StakeRecord> getActiveStakeDeposits() throws BlockStoreException {
 		return getActiveStakeDeposits(Long.MAX_VALUE);
 	}

 	@Override
 	public List<StakeRecord> getActiveStakeDeposits(long currentEpoch) throws BlockStoreException {
 		// C1: a deposit counts as active only once its STAKE block is CONFIRMED.
 		// Without this, a stake that may still be reverted — unconfirmed, or
 		// parked by a conflict — already counts toward proposer selection,
 		// quorum and rewards, so the "active set" is not a chain fact.
 		return net.bigtai.core.StakeWeights.capActiveValidators(
 				queryActiveStakeDepositsRaw(currentEpoch, true));
 	}

 	@Override
 	public List<StakeRecord> getEligibleStakeDeposits(long currentEpoch) throws BlockStoreException {
 		// Same confirmation fallback as getActiveStakeDeposits, but without the
 		// active-seat cap: seat selection needs the complete waiting/challenger
 		// pool as well as the incumbents.
 		return queryActiveStakeDepositsRaw(currentEpoch, true);
 	}

	/**
	 * N4: active set as of the anchor's chain. A deposit is included when it has
	 * no block (a genesis seed) or when its STAKE block was confirmed on the
	 * anchor's branch — either the block is on the walked reward ancestry, or the
	 * STAKE-confirmation ledger records a confirming reward position at or below
	 * the anchor's own position.
	 *
	 * <p>
	 * 2026-11-30 review finding 2: activation, slashing and exit are chain facts,
	 * not this node's mutable columns. The candidate query is UNFILTERED (the
	 * old query applied {@code activated_epoch}/{@code slashed}/{@code exiting}
	 * to the whole table), activation is re-derived from the STAKE block's own
	 * position when the block is on the walk, and slashing/exit are read from
	 * position ledgers written from the SLASHING/EXIT blocks. Two nodes that hold
	 * the same anchor therefore see the same set even when their local confirmed
	 * tip, {@code blocks.confirmed} flags or replayed state differ.
	 *
	 * <p>
	 * 2026-11-30 review finding 3: the walk no longer guesses "settled" from a
	 * DAG height. A candidate outside the bounded walk is included only when the
	 * confirmation ledger proves it was confirmed at or before the anchor's
	 * reward position. An orphaned STAKE block that no beacon ever referenced is
	 * never included, however deep it sits.
	 */
	@Override
	public List<StakeRecord> getActiveStakeDepositsOnAncestry(long currentEpoch, Sha256Hash anchorHash)
			throws BlockStoreException {
		return getActiveStakeDepositsOnAncestryAtPosition(currentEpoch, anchorHash, -1L);
	}

	@Override
	public List<StakeRecord> getActiveStakeDepositsOnAncestryAtPosition(long currentEpoch, Sha256Hash anchorHash,
			long positionBoundOverride) throws BlockStoreException {
		return activeStakeDepositsOnAncestry(currentEpoch, anchorHash, positionBoundOverride, false, null,
				true);
	}

	@Override
	public List<StakeRecord> getEligibleStakeDepositsOnAncestry(long currentEpoch,
			Sha256Hash anchorHash) throws BlockStoreException {
		return activeStakeDepositsOnAncestry(currentEpoch, anchorHash, -1L, false, null, false);
	}

	@Override
	public List<StakeRecord> getActiveStakeDepositsOnAncestryForValidation(long currentEpoch,
			Sha256Hash anchorHash, net.bigtai.server.service.base.ServiceBase base)
			throws BlockStoreException {
		return activeStakeDepositsOnAncestry(currentEpoch, anchorHash, -1L, true, base, true);
	}

	@Override
	public List<StakeRecord> getActiveStakeDepositsOnAncestryAtPositionForValidation(long currentEpoch,
			Sha256Hash anchorHash, long positionBoundOverride,
			net.bigtai.server.service.base.ServiceBase base) throws BlockStoreException {
		return activeStakeDepositsOnAncestry(currentEpoch, anchorHash, positionBoundOverride, true, base,
				true);
	}

	private List<StakeRecord> activeStakeDepositsOnAncestry(long currentEpoch, Sha256Hash anchorHash,
			long positionBoundOverride, boolean allowUnconfirmedParent,
			net.bigtai.server.service.base.ServiceBase base, boolean applySeatCap)
			throws BlockStoreException {
		BlockStoreInterface contextStore = allowUnconfirmedParent
				? net.bigtai.server.service.base.ReferenceVerdicts.validationView(this, base) : this;
		if (anchorHash == null) {
			return new ArrayList<>();
		}
		Block anchor = get(anchorHash);
		net.bigtai.server.service.BranchFacts.BeaconFact anchorFact = null;
		if (anchor == null) {
			// A pruned anchor body is not missing chain state when its durable
			// branch fact still carries the position and reward ancestry. The
			// vote fold and the reward split must read the same active set on a
			// pruned node as on an archive node.
			anchorFact = net.bigtai.server.service.BranchFacts.read(anchorHash, contextStore);
		}
		if (anchor == null && anchorFact == null) {
			// 2026-12-12 review: an unreadable/missing anchor is missing chain
			// state, not an empty validator set. Returning empty made the finality
			// denominator and the slashing correlation denominator collapse — a
			// slash then burned the WHOLE bond instead of the 1/16 floor on this
			// node only. Defer instead.
			throw new net.bigtai.server.data.TransientCheckException(
					"stake ancestry anchor is not available: " + anchorHash);
		}
		long anchorChainlength = anchor != null ? anchorChainlength(anchor) : anchorFact.chainlength();
		if (anchorChainlength < 0) {
			throw new net.bigtai.server.data.TransientCheckException(
					"stake ancestry anchor position is unavailable: " + anchorHash);
		}
		long positionBound = positionBoundOverride >= 0 ? positionBoundOverride
				: BlockStoreInterface.activeSetPositionBound(anchorChainlength, currentEpoch,
						params.getSlotsPerEpoch());
		AncestryFold.Derived validationLifecycle = null;
		java.util.Map<String, BigInteger> validationFoldedAmounts = java.util.Collections.emptyMap();
		if (allowUnconfirmedParent && requiresValidationLifecycle(contextStore, anchorHash, anchor,
				anchorFact != null)) {
			validationLifecycle = validationLifecycle(anchorHash, positionBound, contextStore);
		}
		List<StakeRecord> candidates = new ArrayList<>();
		java.util.Set<String> localPubkeys = new HashSet<>();
		for (StakeRecord r : getAllStakeDeposits()) {
			if (r != null && !r.isRefundLock()) {
				candidates.add(r);
				if (r.getPubkey() != null) {
					localPubkeys.add(net.bigtai.core.Utils.HEX.encode(r.getPubkey()));
				}
			}
		}
		// R1 (2026-12-04 review): a validator that staked ONLY on another branch
		// has no row in THIS node's stake table (applyStakeBlock never ran for
		// it), so it was invisible and that branch could never win an election.
		// The confirmation ledger is a chain fact independent of the local
		// table/confirmed flags: enumerate its STAKE blocks and add any pubkey
		// the local table does not know.
		//
		// 2026-12-14 review (decision): the fold-first reader is switched OFF
		// until N3/N10-N15 and 6c are fixed. Keep the durable ledger path.
		addLedgerStakeCandidates(candidates, localPubkeys, anchorHash, anchorChainlength, contextStore);
		validationFoldedAmounts = mergeValidationStakeCandidates(candidates, validationLifecycle,
				contextStore);
		if (candidates.isEmpty()) {
			return new ArrayList<>();
		}
		Set<Sha256Hash> candidateHashes = new HashSet<>();
		for (StakeRecord r : candidates) {
			if (r.getBlockHash() != null && !net.bigtai.server.service.StakeService
					.stakeConfirmedOnAncestry(r.getBlockHash(), anchorHash, anchorChainlength,
							contextStore)) {
				// Only blocks the ledger cannot place on THIS anchor's branch
				// need the walk. A confirmed deposit resolves in O(1), so a
				// mature chain never walks the full ancestor window for it.
				candidateHashes.add(r.getBlockHash());
			}
		}
		Set<Sha256Hash> onBranch = new HashSet<>();
		if (!candidateHashes.isEmpty()) {
			Sha256Hash cursorHash = anchorHash;
			Block cursor = anchor;
			int steps = 0;
			int segments = 0;
			Set<Sha256Hash> visited = new HashSet<>();
			while (cursorHash != null) {
				if (!visited.add(cursorHash)) {
					break; // cycle guard (a malformed ancestry must not loop)
				}
				if (steps >= MAX_ANCESTRY_WALK) {
					steps = 0;
					if (++segments >= 1024) {
						throw new net.bigtai.server.data.TransientCheckException(
								"stake active-set ancestry exceeds segmented walk budget at " + anchorHash);
					}
				}
				// Durable finalized-checkpoint index shortcut: a checkpoint
				// snapshot carries the cumulative confirmed-reference set of
				// this exact branch from genesis through the checkpoint, so
				// the reader stops there instead of walking every ancestor.
				net.bigtai.server.service.AncestryCheckpointIndex.Fold checkpoint =
						net.bigtai.server.service.AncestryCheckpointIndex.load(contextStore,
								cursorHash);
				if (checkpoint != null && checkpoint.usableForLiveConsensus()) {
					onBranch.addAll(checkpoint.confirmed().keySet());
					for (net.bigtai.server.service.AncestryFold.Beacon b : checkpoint.beacons()) {
						if (b != null && b.hash() != null) {
							onBranch.add(b.hash());
						}
					}
					break;
				}
				steps++;
				onBranch.add(cursorHash);
				net.bigtai.core.RewardInfo ri = rewardInfoOf(cursor);
				net.bigtai.server.service.BranchFacts.BeaconFact fact = null;
				if (ri == null) {
					fact = net.bigtai.server.service.BranchFacts.read(cursorHash, contextStore);
				}
				Collection<Sha256Hash> refs = ri != null ? ri.getBlocks()
						: (fact != null ? fact.references() : null);
				if (refs != null) {
					onBranch.addAll(allowUnconfirmedParent
							? net.bigtai.server.service.base.ReferenceVerdicts
									.acceptedReferencesOnBranchForValidation(contextStore,
											cursorHash, refs, base)
							: net.bigtai.server.service.base.ReferenceVerdicts
									.acceptedReferencesOnBranch(contextStore, cursorHash, refs));
				}
				if (onBranch.containsAll(candidateHashes)) {
					break; // every candidate already located on this branch
				}
				Sha256Hash prev = ri != null && ri.getPrevRewardHash() != null
						? ri.getPrevRewardHash()
						: (cursor != null ? cursor.getPrevBlockHash()
								: (fact != null ? fact.prevReward() : null));
				if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
					break;
				}
				cursorHash = prev;
				cursor = get(prev);
			}
		}
		List<StakeRecord> list = new ArrayList<>();
		java.util.Set<String> mutableBasePubkeys = new java.util.HashSet<>();
		// C-7 (2026-12-04 review): the active set for epoch E must be the set
		// as it stood at E's BOUNDARY, not at this anchor's tip. Otherwise an
		// exit or slash applied LATER removes the validator from every earlier
		// epoch too, the recomputed finality at those epochs drops below 2/3,
		// and the bootstrap window reopens on a chain that already finalized.
		for (StakeRecord r : candidates) {
			if (r.getPubkey() == null) {
				continue;
			}
			BigInteger seedFallbackAmount = null;
			if (r.getBlockHash() != null) {
				boolean confirmedOnAnchor = bondConfirmedOnAncestry(r, anchorHash, anchorChainlength,
						onBranch, contextStore);
				if (confirmedOnAnchor) {
					// STK-N13 (2026-12-13 review): use the ONE stored activation
					// epoch, which already includes the churn delay (or 0 for a
					// seed replacement). Re-deriving it from the STAKE block's
					// parent ignored the churn delay, so a reader that walked the
					// chain saw a different active set than one that read the row.
					// A queued (not yet applied) STAKE has no activation and stays
					// out of the set.
					long activation = r.getActivatedEpoch();
					if (activation < 0 || activation > currentEpoch) {
						continue;
					}
					// F6: a seed that re-staked keeps activation 0, but its row
					// amount is the NEW bond. A read for an earlier epoch must
					// keep the genesis weight, or the old epoch's weight changes
					// retroactively.
					BigInteger genesisAmount = genesisSeedAmount(r.getPubkey(), contextStore);
					BigInteger historical = historicalSeedWeight(genesisAmount,
							chainEpochOfBlock(r.getBlockHash()), currentEpoch, r.getAmount());
					if (historical != null) {
						seedFallbackAmount = historical;
					}
				} else {
					// 2026-11-30 review finding 1: the row points at a STAKE
					// block that this anchor's branch does not contain (the
					// anchor predates its confirmation, or it is a sibling that
					// split off before the re-stake). If the validator is a
					// configured genesis seed, its membership and amount are a
					// GENESIS fact and must not vanish with the row's current
					// block hash. Count it at the configured seed amount.
					seedFallbackAmount = genesisSeedAmount(r.getPubkey(), contextStore);
					if (seedFallbackAmount == null) {
						continue;
					}
				}
			} else if (r.getActivatedEpoch() < 0 || r.getActivatedEpoch() > currentEpoch) {
				// Genesis seed: no block to derive from, activation comes from the
				// seeded row. It is still subject to a slash/exit at the anchor.
				continue;
			}
			// C-7 (2026-12-04 review): the active set for epoch E must be the set
			// as it stood at E's BOUNDARY, not at this anchor's tip. Otherwise an
			// exit or slash applied LATER removes the validator from every earlier
			// epoch too, the recomputed finality at those epochs drops below 2/3,
			// and the bootstrap window reopens on a chain that already finalized.
			Sha256Hash generation = net.bigtai.server.service.StakeService.generationOf(r);
			if (validationLifecycle != null
					&& (validationLifecycle.isSlashedOnBranch(r.getPubkey(), generation, positionBound)
							|| validationLifecycle.isExitedOnBranch(r.getPubkey(), generation,
									positionBound))) {
				// Validation mode derives the branch lifecycle from the
				// validation-mode ancestry facts, including accepted STAKE/
				// EXIT/SLASHING transitions on an unconfirmed parent whose
				// confirmation side-effect ledgers do not exist locally yet.
				continue;
			}
			// Durable branch ledgers are still authoritative for lifecycle
			// facts the fold cannot represent (for example proposal-equivocation
			// slashes). Read the plain store here so the validation fold is not
			// re-entered recursively.
			if (net.bigtai.server.service.StakeService.isSlashedOnAncestry(r.getPubkey(), generation,
					anchorHash, positionBound, this)) {
				continue;
			}
			if (net.bigtai.server.service.StakeService.isExitedOnAncestry(r.getPubkey(), generation,
					anchorHash, positionBound, this)) {
				continue;
			}
			// Finding 3: weights must be the bonds confirmed on the anchor's
			// branch, not this node's combined main-chain aggregate. A replaced
			// seed whose STAKE is off this branch weighs its genesis amount.
			//
			// K1 (2026-12-07 review): the WEIGHT is read at the same epoch-end
			// position as membership. Reading it at the anchor tip let a slash
			// or burn two epochs later reduce the weight used to re-derive an
			// already-justified epoch, un-justifying it on some nodes only.
			BigInteger foldedAmount = validationFoldedAmounts.get(
					net.bigtai.core.Utils.HEX.encode(r.getPubkey()));
			BigInteger branchAmount = branchBondAmount(r, anchorHash, positionBound, contextStore);
			r.setAmount(seedFallbackAmount != null ? seedFallbackAmount
					: foldedAmount != null ? foldedAmount : branchAmount);
			if (seedFallbackAmount == null && foldedAmount == null
					&& r.getBlockHash() == null
					&& genesisSeedAmount(r.getPubkey(), contextStore) == null) {
				// N4 (2026-12-25 review): a bondless row with no configured
				// genesis seed derives its weight from its mutable stored
				// amount, and applyInactivityLeak already lowered that row
				// (recording a v2 delta for revert/visibility). Subtracting
				// the same weight-only delta again would apply the leak twice.
				mutableBasePubkeys.add(net.bigtai.core.Utils.HEX.encode(r.getPubkey()));
			}
			list.add(r);
		}
		// H3 (2026-12-09 review): the amount above is the chain-derived PRE-leak
		// value for a weight-only leak (a genesis seed, or a bond that was not
		// replaced). Apply the recorded weight-only deltas for epochs at or below
		// this read, or a leaked seed keeps full weight forever and the 2/3
		// finality threshold can never be met.
		//
		// FIN-N1 (2026-12-11 review): only deltas whose own boundary is on THIS
		// anchor's ancestry (and within the read's position bound) may reduce the
		// weight. A delta recorded on a different branch used to reduce the same
		// validator here, so two nodes computed different proposer weights.
		applyWeightOnlyLeakDeltas(list, currentEpoch, anchorHash, positionBound, contextStore,
				mutableBasePubkeys);
		// Deterministic order: the election index is computed over this list, so
		// every node must hand it to selectProposerForSlot in the same order.
		// F2: ONE shared active-validator derivation, applied after lifecycle
		// filtering. The snapshot writer asks for the uncapped eligible pool.
		// Returned in public-key order, the canonical election order.
		return applySeatCap ? net.bigtai.core.StakeWeights.capActiveValidators(list) : list;
	}

	/**
	 * True when validation of this anchor has to derive lifecycle facts from
	 * the validation-mode ancestry rather than only from the durable
	 * confirmation ledgers. An unconfirmed beacon (the candidate parent being
	 * validated) has not run confirmation, so its accepted STAKE/EXIT/SLASHING
	 * references have no stakeconf/stakeact/posexit/posslash rows on this node.
	 */
	private boolean requiresValidationLifecycle(BlockStoreInterface contextStore, Sha256Hash anchorHash,
			Block anchor, boolean beaconFactPresent) {
		boolean isBeacon = anchor != null ? anchor.getBlockType() == BlockType.BLOCKTYPE_BEACON
				: beaconFactPresent;
		if (!isBeacon) {
			return false;
		}
		try {
			return !net.bigtai.server.service.CanonicalConfirmation
					.isConfirmed(anchorHash, contextStore);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"validation lifecycle confirmation state is not readable at " + anchorHash, e);
		}
	}

	private AncestryFold.Derived validationLifecycle(Sha256Hash anchorHash, long positionBound,
			BlockStoreInterface contextStore) throws BlockStoreException {
		try {
			AncestryFold fold = AncestryFold.walk(anchorHash, positionBound, contextStore, params);
			return fold.derive(contextStore);
		} catch (BlockStoreException e) {
			throw e;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"validation lifecycle ancestry is not derivable at " + anchorHash, e);
		}
	}

	/**
	 * Overlay the branch-folded accepted generations on the local/ledger
	 * candidates. A validator accepted by an unconfirmed parent has no local
	 * row or stakeconf entry on this node; the fold supplies both membership
	 * and the confirming-beacon activation the confirmed node has.
	 */
	private java.util.Map<String, BigInteger> mergeValidationStakeCandidates(
			List<StakeRecord> candidates, AncestryFold.Derived derived,
			BlockStoreInterface contextStore) {
		java.util.Map<String, BigInteger> foldedAmounts = new java.util.HashMap<>();
		if (derived == null || derived.stakes() == null || derived.stakes().isEmpty()) {
			return foldedAmounts;
		}
		java.util.Map<String, Integer> indexByPubkey = new java.util.HashMap<>();
		for (int i = 0; i < candidates.size(); i++) {
			StakeRecord r = candidates.get(i);
			if (r != null && r.getPubkey() != null) {
				indexByPubkey.put(net.bigtai.core.Utils.HEX.encode(r.getPubkey()), i);
			}
		}
		for (java.util.Map.Entry<String, StakeRecord> e : derived.stakes().entrySet()) {
			StakeRecord folded = e.getValue();
			if (folded == null || folded.getPubkey() == null) {
				continue;
			}
			StakeRecord copy = new StakeRecord(folded.getPubkey(), folded.getAmount(),
					folded.getWithdrawalCredentials());
			copy.setBlockHash(folded.getBlockHash());
			copy.setTxHash(folded.getTxHash());
			copy.setRandaoCommitment(folded.getRandaoCommitment());
			// A genesis-seed replacement keeps its bootstrap activation 0 on
			// every node; never let the churn delay hide the seed while its
			// STAKE is still unconfirmed locally.
			boolean seedIdentity = net.bigtai.server.service.StakeService
					.isGenesisSeedIdentity(folded.getPubkey(), contextStore)
					|| net.bigtai.server.service.StakeService
							.isSeedReplacement(folded.getBlockHash(), contextStore);
			copy.setActivatedEpoch(seedIdentity ? 0L : folded.getActivatedEpoch());
			Integer index = indexByPubkey.get(e.getKey());
			if (index == null) {
				indexByPubkey.put(e.getKey(), candidates.size());
				candidates.add(copy);
			} else {
				candidates.set(index, copy);
			}
			foldedAmounts.put(e.getKey(), copy.getAmount() == null
					? BigInteger.ZERO : copy.getAmount());
		}
		return foldedAmounts;
	}

	/** H3: this store applies the weight-only leak deltas in the ancestry read. */
	@Override
	public boolean appliesLeakDeltasOnAncestry() {
		return true;
	}

	/**
	 * H3: subtract the weight-only inactivity-leak deltas recorded at or below
	 * {@code currentEpoch}. Value-real ({@code v3}) records are skipped because
	 * the bond rows they replaced already carry the reduction, and subtracting
	 * them again counted every value-real leak twice. The delta keys are
	 * epoch+pubkey; a losing branch's deltas are removed by
	 * {@code revertInactivityLeak}, so the remaining rows belong to the applied
	 * chain.
	 */
	private void applyWeightOnlyLeakDeltas(List<StakeRecord> active, long currentEpoch,
			Sha256Hash anchorHash, long positionBound, BlockStoreInterface contextStore,
			java.util.Set<String> mutableBasePubkeys) {
		if (active == null || active.isEmpty() || currentEpoch < 0 || anchorHash == null) {
			return;
		}
		Map<String, BigInteger> applied = new HashMap<>();
		java.util.Map<Long, Boolean> visibleByEpoch = new java.util.HashMap<>();
		try {
			for (Map.Entry<String, byte[]> e : getPosStateByServicePrefix(
					net.bigtai.server.service.CasperService.LEAK_SERVICE, "delta_").entrySet()) {
				String key = e.getKey();
				if (!key.startsWith("delta_")) {
					continue;
				}
				int sep = key.indexOf('_', "delta_".length());
				if (sep < 0) {
					continue;
				}
				long deltaEpoch;
				try {
					deltaEpoch = Long.parseLong(key.substring("delta_".length(), sep));
				} catch (NumberFormatException bad) {
					continue;
				}
				if (deltaEpoch > currentEpoch) {
					continue; // a later leak is not part of this read
				}
				boolean visible = visibleByEpoch.computeIfAbsent(deltaEpoch,
						epoch -> leakBoundaryOnAncestry(epoch, anchorHash, positionBound, contextStore));
				if (!visible) {
					continue; // a delta from another branch must not reduce this weight
				}
				BigInteger delta = weightOnlyLeakApplied(e.getValue());
				if (delta == null || delta.signum() <= 0) {
					continue;
				}
				applied.merge(key.substring(sep + 1), delta, BigInteger::add);
			}
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"inactivity-leak deltas are not readable", e);
		}
		if (applied.isEmpty()) {
			return;
		}
		for (StakeRecord r : active) {
			if (r == null || r.getPubkey() == null) {
				continue;
			}
			String pubkeyHex = net.bigtai.core.Utils.HEX.encode(r.getPubkey());
			if (mutableBasePubkeys != null && mutableBasePubkeys.contains(pubkeyHex)) {
				continue; // N4: the mutable row already reflects its applied leak
			}
			BigInteger delta = applied.get(pubkeyHex);
			if (delta == null || delta.signum() <= 0) {
				continue;
			}
			BigInteger amount = r.getAmount() == null ? BigInteger.ZERO : r.getAmount();
			r.setAmount(amount.subtract(delta).max(BigInteger.ZERO));
		}
	}

	/**
	 * FIN-N1 (2026-12-11 review, tightened 2026-12-12): true only when the leak
	 * epoch's recorded boundary was confirmed on {@code anchorHash}'s reward
	 * ancestry at or below {@code positionBound}. A missing boundary marker is
	 * NOT visible: every leak applied on the fresh chain records one, so a delta
	 * with no marker cannot be attributed to this anchor. A boundary block this
	 * node has not stored yet is a MISSING DEPENDENCY, not "off-branch" — the
	 * read defers so every node derives the same weight once it has the block.
	 */
	private boolean leakBoundaryOnAncestry(long epoch, Sha256Hash anchorHash, long positionBound,
			BlockStoreInterface contextStore) {
		try {
			byte[] raw = getPosState(net.bigtai.server.service.CasperService.LEAK_SERVICE,
					"leakb_" + epoch);
			if (raw == null || raw.length != 32) {
				return false;
			}
			return net.bigtai.server.service.base.SettlementReferences
					.beaconConfirmedOnAncestryAtOrBelow(Sha256Hash.wrap(raw), anchorHash,
							positionBound, contextStore);
		} catch (net.bigtai.exception.VerificationException.MissingDependencyException missing) {
			// The boundary block is not stored yet. Reading "false" here would
			// make this node skip a reduction its peers apply.
			throw new net.bigtai.server.data.TransientCheckException(
					"inactivity-leak boundary block is not available for epoch " + epoch, missing);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"inactivity-leak boundary is not readable", e);
		}
	}

	/** H3: the applied amount of a weight-only ({@code v2}) leak record, else null. */
	private static BigInteger weightOnlyLeakApplied(byte[] raw) {
		if (raw == null) {
			return null;
		}
		String text;
		try {
			text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
		} catch (Exception e) {
			return null;
		}
		if (!text.startsWith("v2:")) {
			return null; // v3 already replaced the bonds; legacy rows are unused
		}
		String[] parts = text.split(":", -1);
		if (parts.length < 4) {
			return null;
		}
		try {
			return new BigInteger(parts[3]);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/** N4: maximum reward-ancestry blocks walked per election/snapshot read. */
	static final int MAX_ANCESTRY_WALK = 4096;

	/**
	 * C-7: the reward position at which epoch {@code currentEpoch}'s active set
	 * is evaluated. An exit/slash applied after this boundary must not remove
	 * the validator from the epoch, or historical finality is recomputed with a
	 * smaller set and the bootstrap window reopens.
	 *
	 * @deprecated use {@link BlockStoreInterface#activeSetPositionBound} so the
	 *             store read and the service-side leak fold cannot drift.
	 */
	@Deprecated
	static long activeSetPositionBound(long anchorChainlength, long currentEpoch, long slotsPerEpoch) {
		return BlockStoreInterface.activeSetPositionBound(anchorChainlength, currentEpoch, slotsPerEpoch);
	}

	/**
	 * R1: add one candidate for each validator whose STAKE block is confirmed on
	 * this anchor's branch but absent from the local stake table. Deterministic:
	 * for a pubkey with several confirmed deposits the earliest activation wins
	 * (ties by stake-block hash), so every node builds the same election list.
	 */
	private void addLedgerStakeCandidates(List<StakeRecord> candidates, java.util.Set<String> knownPubkeys,
			Sha256Hash anchorHash, long anchorChainlength, BlockStoreInterface contextStore)
			throws BlockStoreException {
		Map<String, byte[]> ledger;
		try {
			ledger = getPosStateByServicePrefix(
					net.bigtai.server.service.StakeService.STAKE_CONFIRMATION_SERVICE, "");
		} catch (UnsupportedOperationException notSupported) {
			// Store implementation without the ledger: there is nothing to add,
			// and this is a stable property of that implementation, not a read
			// failure that could shrink a real validator set.
			return;
		} catch (Exception e) {
			// H2 (2026-12-07 review): returning quietly made the election set,
			// and therefore the fork-choice denominator, depend on this node's
			// DB health. Surface a retryable read instead.
			throw new net.bigtai.server.data.TransientCheckException(
					"stake confirmation ledger is not readable", e);
		}
		java.util.TreeSet<String> stakeHashes = new java.util.TreeSet<>();
		for (String key : ledger.keySet()) {
			int sep = key.indexOf(':');
			if (sep > 0) {
				stakeHashes.add(key.substring(0, sep));
			}
		}
		Map<String, StakeRecord> best = new HashMap<>();
		for (String hex : stakeHashes) {
			Sha256Hash stakeHash;
			try {
				stakeHash = Sha256Hash.wrap(hex);
			} catch (Exception e) {
				continue;
			}
			Block block = get(stakeHash);
			if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
				continue;
			}
			if (!net.bigtai.server.service.StakeService.stakeConfirmedOnAncestry(stakeHash, anchorHash,
					anchorChainlength, contextStore)) {
				continue;
			}
			StakeRecord record = net.bigtai.server.service.StakeService.stakeRecordFromBlock(block,
					contextStore, params);
			if (record == null || record.getPubkey() == null) {
				continue;
			}
			String pubkeyHex = net.bigtai.core.Utils.HEX.encode(record.getPubkey());
			StakeRecord existing = best.get(pubkeyHex);
			if (existing == null || record.getActivatedEpoch() < existing.getActivatedEpoch()
					|| (record.getActivatedEpoch() == existing.getActivatedEpoch()
							&& record.getBlockHash().toString().compareTo(existing.getBlockHash().toString()) < 0)) {
				best.put(pubkeyHex, record);
			}
		}
		// N14 (2026-12-14 review): a local row must not hide the anchor's own
		// STAKE. The old code skipped every pubkey already in the local table,
		// so a row naming a DIFFERENT branch's generation made the anchor's
		// confirmed deposit invisible and its validator dropped from the set.
		// Keep the local row only when its generation is confirmed on THIS
		// anchor; otherwise replace it with the branch record. A record with no
		// applied activation fact (a churn-queued transition) stays out, exactly
		// like a local queued row.
		java.util.Map<String, Integer> indexByPubkey = new java.util.HashMap<>();
		for (int i = 0; i < candidates.size(); i++) {
			StakeRecord r = candidates.get(i);
			if (r != null && r.getPubkey() != null) {
				indexByPubkey.put(net.bigtai.core.Utils.HEX.encode(r.getPubkey()), i);
			}
		}
		for (Map.Entry<String, StakeRecord> e : best.entrySet()) {
			String pubkeyHex = e.getKey();
			Integer index = indexByPubkey.get(pubkeyHex);
			if (index == null) {
				// S1 (2026-12-17 review): a LEDGER-only stake (no local row yet)
				// must also carry an applied activation fact. Adding it with its
				// default activation counted a churn-queued deposit as active from
				// genesis and bypassed the per-epoch limit on nodes that read
				// before the apply.
				long fact = net.bigtai.server.service.StakeService
						.stakeActivationOf(e.getValue().getBlockHash(), contextStore);
				if (fact < 0) {
					continue; // never applied here (quorum-queued): not active
				}
				e.getValue().setActivatedEpoch(fact);
				candidates.add(e.getValue());
				knownPubkeys.add(pubkeyHex);
				continue;
			}
			StakeRecord local = candidates.get(index);
			if (local.getBlockHash() != null
					&& bondConfirmedOnAncestry(local, anchorHash, anchorChainlength,
							new HashSet<>(), contextStore)) {
				continue; // the local row's generation is a fact on this branch
			}
			long fact = net.bigtai.server.service.StakeService
					.stakeActivationOf(e.getValue().getBlockHash(), contextStore);
			if (fact < 0) {
				continue; // never applied here (quorum-queued): not active
			}
			e.getValue().setActivatedEpoch(fact);
			candidates.set(index, e.getValue());
		}
	}

	/**
	 * 2026-11-30 review finding 1: true when the validator's row block OR any of
	 * its bond blocks is a confirmed fact on the anchor's branch (walked ancestry
	 * or the branch-keyed confirmation ledger). Checking the bonds too means an
	 * unconfirmed top-up block does not hide an earlier bond that this branch
	 * already confirmed.
	 */
	private boolean bondConfirmedOnAncestry(StakeRecord record, Sha256Hash anchorHash, long anchorChainlength,
			Set<Sha256Hash> onBranch, BlockStoreInterface contextStore) throws BlockStoreException {
		if (record == null || record.getPubkey() == null) {
			return false;
		}
		if (record.getBlockHash() != null
				&& (onBranch.contains(record.getBlockHash())
						|| net.bigtai.server.service.StakeService.stakeConfirmedOnAncestry(record.getBlockHash(),
								anchorHash, anchorChainlength, contextStore))) {
			return true;
		}
		List<StakeBond> bonds = getStakeBonds(record.getPubkey());
		if (bonds != null) {
			for (StakeBond bond : bonds) {
				if (bond == null || bond.getBlockHash() == null) {
					continue;
				}
				if (onBranch.contains(bond.getBlockHash())
						|| net.bigtai.server.service.StakeService.stakeConfirmedOnAncestry(bond.getBlockHash(),
								anchorHash, anchorChainlength, contextStore)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 2026-11-30 review finding 1: the genesis seed amount for {@code pubkey}.
	 * The configured set is identical on every node (its digest is checked at
	 * startup), so this is a genesis fact and does not depend on whether THIS
	 * node has applied the replacing STAKE block. The locally recorded
	 * replacement marker is a deterministic fallback for a store whose
	 * configuration is unavailable.
	 */
	private BigInteger genesisSeedAmount(byte[] pubkey, BlockStoreInterface store) {
		GenesisValidatorSeeds.Seed seed = GenesisValidatorSeeds.configuredSeed(pubkey);
		if (seed != null) {
			return seed.amount;
		}
		return net.bigtai.server.service.StakeService.seedReplacementAmountForPubkey(pubkey, store);
	}

	/**
	 * F6 (2026-12-18 review): the weight to use for a seed that re-staked, for a
	 * read at {@code currentEpoch}. Before the replacing STAKE's epoch the seed
	 * still carried its genesis weight; from that epoch on the row holds the new
	 * bond. Returns {@code null} when the caller should use the row as-is.
	 */
	static BigInteger historicalSeedWeight(BigInteger genesisAmount, long restakeEpoch, long currentEpoch,
			BigInteger rowAmount) {
		if (genesisAmount == null || restakeEpoch < 0) {
			return null;
		}
		return currentEpoch < restakeEpoch ? genesisAmount : null;
	}

	/**
	 * Chain epoch at which a STAKE block was confirmed, from the confirmation
	 * ledger; -1 when the ledger does not place it. A STAKE block is not a
	 * beacon, so its own bytes carry no reward chainlength — parsing them as a
	 * reward record is wrong (it can yield garbage) and a seed replacement is
	 * recorded with activation 0. The confirmation position is the chain fact.
	 */
	private long chainEpochOfBlock(Sha256Hash blockHash) throws BlockStoreException {
		if (blockHash == null) {
			return -1L;
		}
		// 2026-12-20 review item 7: normal confirmation writes the
		// branch-keyed <stake>:<beacon> row; the legacy single-key reader always
		// returned -1, so F6 never fired. Read the earliest branch-keyed
		// position (with the legacy fallback).
		long chainlength = net.bigtai.server.service.StakeService
				.earliestStakeConfirmationPosition(blockHash, this);
		if (chainlength < 0) {
			return -1L;
		}
		long slots = params.getSlotsPerEpoch();
		return slots > 0 ? chainlength / slots : chainlength;
	}

	/** Reward chainlength of an anchor beacon (0 for genesis), or -1 when unknown. */
	private long anchorChainlength(Block anchor) {
		if (anchor == null) {
			return -1L;
		}
		if (anchor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
			return 0L;
		}
		net.bigtai.core.RewardInfo ri = rewardInfoOf(anchor);
		return ri != null ? ri.getChainlength() : -1L;
	}

	/**
	 * Bond weight of {@code record} as confirmed on the anchor's branch: only
	 * bond rows whose STAKE block is confirmed on this anchor count.
	 *
	 * <p>H12 (2026-12-01 review): when no bond row is confirmed the weight is
	 * derived from the STAKE block/output STORED ON THE BRANCH, never from
	 * {@code record.getAmount()} (this node's mutable aggregate). A local-only
	 * top-up that no branch block carries used to change the election weight on
	 * one node and not another. A genesis seed with no block keeps its genesis
	 * amount (configured seed first, seeded row second) because there is no
	 * block/output to read.
	 */
	private BigInteger branchBondAmount(StakeRecord record, Sha256Hash anchorHash, long anchorChainlength,
			BlockStoreInterface contextStore) throws BlockStoreException {
		if (record == null || record.getPubkey() == null) {
			return BigInteger.ZERO;
		}
		List<StakeBond> bonds = getStakeBondsIncludingBurned(record.getPubkey());
		BigInteger sum = BigInteger.ZERO;
		boolean any = false;
		if (bonds != null) {
			for (StakeBond bond : bonds) {
				if (bond == null || bond.getBlockHash() == null) {
					continue;
				}
				if (net.bigtai.server.service.StakeService.burnVisibleOnAncestry(bond, anchorHash,
						anchorChainlength, contextStore)) {
					continue; // burned on this anchor's branch: no longer weight
				}
				// R5-REG (2026-12-16 review): never decide weight from this
				// node's local spent flag. Only a real spender confirmed on the
				// anchor's ancestry removes the bond.
				if (net.bigtai.server.service.StakeService.bondSpentOnAncestry(bond, anchorHash,
						anchorChainlength, contextStore)) {
					continue;
				}
				if (net.bigtai.server.service.StakeService.stakeConfirmedOnAncestry(bond.getBlockHash(),
						anchorHash, anchorChainlength, contextStore)) {
					sum = sum.add(bond.getAmount() == null ? BigInteger.ZERO : bond.getAmount());
					any = true;
				}
			}
		}
		if (any) {
			return sum;
		}
		if (record.getBlockHash() == null) {
			// Genesis identity: configured seed amount first, seeded row second.
			BigInteger seed = genesisSeedAmount(record.getPubkey(), contextStore);
			if (seed != null) {
				return seed;
			}
			return record.getAmount() == null ? BigInteger.ZERO : record.getAmount();
		}
		// No confirmed bond row: derive the bonded value from the STAKE block's
		// own output(s), which every node storing the branch can read.
		BigInteger fromBlock = bondedOutputAmount(record, anchorHash, anchorChainlength, contextStore);
		return fromBlock != null ? fromBlock : BigInteger.ZERO;
	}

	/**
	 * H12: the bonded BIG output(s) of {@code record}'s STAKE transaction, read
	 * from the stored block. Deterministic from blocks/outputs; {@code null}
	 * when the block or transaction is not available (the caller must not fall
	 * back to the local aggregate).
	 */
	private BigInteger bondedOutputAmount(StakeRecord record, Sha256Hash anchorHash, long anchorChainlength,
			BlockStoreInterface contextStore) throws BlockStoreException {
		if (record == null || record.getBlockHash() == null) {
			return null;
		}
		Block block = get(record.getBlockHash());
		if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_STAKE
				|| block.getTransactions() == null) {
			return null;
		}
		Sha256Hash wantedTx = record.getTxHash();
		for (net.bigtai.core.Transaction tx : block.getTransactions()) {
			if (tx == null || tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
				continue;
			}
			if (wantedTx != null && !wantedTx.equals(tx.getHash())) {
				continue;
			}
			// Output 0 is the bonded deposit of a STAKE transaction (see
			// isGuardedBondOutput); change/other outputs are not bond weight.
			net.bigtai.core.TransactionOutput bonded = tx.getOutput(0);
			if (bonded == null || bonded.getValue() == null || !bonded.getValue().isBIG()) {
				return null;
			}
			BigInteger value = bonded.getValue().getValue();
			if (value == null || value.signum() <= 0) {
				return null;
			}
			// R5-REG: only a spender confirmed on the anchor's ancestry removes
			// the weight; a sibling-branch spend does not.
			if (net.bigtai.server.service.StakeService.bondSpentOnAncestry(block.getHash(), tx.getHash(), 0,
					anchorHash, anchorChainlength, contextStore)) {
				return null;
			}
			return value;
		}
		return null;
	}

	/** True when the ledger proves the STAKE block was confirmed at/before the anchor position. */
	private boolean confirmedByPosition(Sha256Hash stakeBlockHash, long anchorChainlength) {
		if (anchorChainlength < 0) {
			return false;
		}
		long confirmedAt = net.bigtai.server.service.StakeService
				.earliestStakeConfirmationPosition(stakeBlockHash, this);
		return confirmedAt >= 0 && confirmedAt <= anchorChainlength;
	}

	/**
	 * Activation epoch re-derived from the STAKE block's own parent position, so
	 * the answer never depends on this node's {@code activated_epoch} column.
	 * Returns {@code -1} when the parent is unavailable; the caller then falls
	 * back to the stored row.
	 */
	private long activationEpochOfStakeBlock(Sha256Hash stakeBlockHash) {
		try {
			Block block = get(stakeBlockHash);
			if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
				return -1L;
			}
			// Finding 1: the first STAKE for a genesis seed replaces the seed
			// identity but keeps its epoch-0 activation, even when the STAKE
			// itself is in a later epoch. Without this a re-staked seed would
			// disappear from the election set and can halt a seed-only mesh.
			if (net.bigtai.server.service.StakeService.isSeedReplacement(stakeBlockHash, this)) {
				return 0L;
			}
			Block parent = block.getPrevBlockHash() == null ? null : get(block.getPrevBlockHash());
			if (parent == null) {
				return -1L;
			}
			long depositEpoch;
			if (parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				depositEpoch = 0L;
			} else if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
				net.bigtai.core.RewardInfo ri = rewardInfoOf(parent);
				if (ri == null || ri.getChainlength() < 0) {
					return -1L;
				}
				depositEpoch = params.getSlotsPerEpoch() > 0
						? ri.getChainlength() / params.getSlotsPerEpoch()
						: 0L;
			} else {
				return -1L;
			}
			if (depositEpoch <= 0) {
				return 0L; // genesis bootstrap window — activate immediately
			}
			return depositEpoch + net.bigtai.server.service.StakeService.MAX_SEED_LOOKAHEAD + 1;
		} catch (Exception e) {
			return -1L;
		}
	}

	private static net.bigtai.core.RewardInfo rewardInfoOf(Block block) {
		if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
			return null;
		}
		try {
			return new net.bigtai.core.RewardInfo().parseChecked(block.getTransactions().get(0).getData());
		} catch (Exception e) {
			return null;
		}
	}

 	private List<StakeRecord> queryActiveStakeDepositsRaw(long currentEpoch, boolean requireConfirmed)
 			throws BlockStoreException {
 		// C1: a deposit counts as active only once its STAKE block is CONFIRMED.
 		// Without this, a stake that may still be reverted — unconfirmed, or
 		// parked by a conflict — already counts toward proposer selection,
 		// quorum and rewards, so the "active set" is not a chain fact.
 		List<StakeRecord> list = queryStakeDeposits(currentEpoch, requireConfirmed);
 		if (requireConfirmed && list.isEmpty()) {
 			// Liveness: filtering must never empty the validator set, or the chain
 			// has no proposer at all. Cold start (every deposit still unconfirmed)
 			// and a reorg that unconfirms the last depositor both land here.
 			net.bigtai.server.service.base.ConsensusFixMetrics.noteConfirmedStakeFallback();
 			list = queryStakeDeposits(currentEpoch, false);
 		}
 		return list;
 	}

 	private List<StakeRecord> queryStakeDeposits(long currentEpoch, boolean requireConfirmed)
 			throws BlockStoreException {
 		List<StakeRecord> list = new ArrayList<>();
 		String sql = "SELECT * FROM stake_deposits WHERE activated_epoch >= 0 "
 				+ "AND activated_epoch <= ? "
 				+ "AND slashed = FALSE AND exiting = FALSE "
 				+ "AND (withdrawable_epoch < 0 OR withdrawable_epoch > 0) "
 				// A row with no block (genesis / bootstrap deposit) stays eligible:
 				// there is no block that could confirm it.
 				+ (requireConfirmed
 						? "AND (blockhash IS NULL OR EXISTS (SELECT 1 FROM blocks b "
 								+ "WHERE b.hash = stake_deposits.blockhash AND b.confirmed = TRUE)) "
 						: "")
 				+ "ORDER BY pubkey ASC";
 		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
 			s.setLong(1, currentEpoch);
 			try (ResultSet rs = s.executeQuery()) {
 				while (rs.next()) list.add(setStakeRecord(rs));
 			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
 	}

	@Override
	public void updateStakeActivation(byte[] pubkey, long epoch) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("UPDATE stake_deposits SET activated_epoch = ? WHERE pubkey = ?")) {
			s.setLong(1, epoch);
			s.setBytes(2, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateStakeSlashing(byte[] pubkey, long withdrawableEpoch) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("UPDATE stake_deposits SET slashed = TRUE, withdrawable_epoch = ? WHERE pubkey = ?")) {
			s.setLong(1, withdrawableEpoch);
			s.setBytes(2, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateStakeExit(byte[] pubkey, long withdrawableEpoch) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("UPDATE stake_deposits SET exiting = TRUE, withdrawable_epoch = ? WHERE pubkey = ?")) {
			s.setLong(1, withdrawableEpoch);
			s.setBytes(2, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void clearStakeExit(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("UPDATE stake_deposits SET exiting = FALSE, withdrawable_epoch = -1 WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void setStakeLifecycleState(byte[] pubkey, boolean slashed, boolean exiting, long withdrawableEpoch)
			throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_deposits SET slashed = ?, exiting = ?, withdrawable_epoch = ? WHERE pubkey = ?")) {
			s.setBoolean(1, slashed);
			s.setBoolean(2, exiting);
			s.setLong(3, withdrawableEpoch);
			s.setBytes(4, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<StakeRecord> getAllStakeDeposits() throws BlockStoreException {
		List<StakeRecord> list = new ArrayList<>();
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT * FROM stake_deposits")) {
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) list.add(setStakeRecord(rs));
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	@Override
	public void releaseStakeDeposit(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("UPDATE stake_deposits SET slashed = FALSE, "
					+ "withdrawable_epoch = -1, activated_epoch = -1 WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteStakeDeposit(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement("DELETE FROM stake_deposits WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void clearStakeSlashing(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_deposits SET slashed = FALSE, withdrawable_epoch = -1 WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void clearStakeWithdrawable(byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE stake_deposits SET withdrawable_epoch = -1 WHERE pubkey = ?")) {
			s.setBytes(1, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void saveAttestationVote(Sha256Hash blockHash, byte[] pubkey, long weight, long slot) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("INSERT INTO attestation_votes (blockhash, pubkey, weight, slot, pubkey_blockhash_md5) "
					+ "VALUES (?, ?, ?, ?, ?) ON CONFLICT (pubkey_blockhash_md5) DO UPDATE SET weight = ?, slot = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, pubkey);
			s.setLong(3, weight);
			// The CONSENSUS slot (genesis-offset), supplied by the caller —
			// computing a wall-clock slot here used a different epoch domain and
			// made getAttestationsForSlot(consensusSlot) never match.
			s.setLong(4, slot);
			byte[] combined = new byte[pubkey.length + 32];
			System.arraycopy(pubkey, 0, combined, 0, pubkey.length);
			System.arraycopy(blockHash.getBytes(), 0, combined, pubkey.length, 32);
			s.setObject(5, java.util.UUID.nameUUIDFromBytes(combined));
			s.setLong(6, weight);
			s.setLong(7, slot);
			s.executeUpdate();
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public Map<Sha256Hash, Long> getSummedAttestationVotes() throws BlockStoreException {
		Map<Sha256Hash, Long> result = new HashMap<>();
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT blockhash, SUM(weight) as total FROM attestation_votes GROUP BY blockhash")) {
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.put(Sha256Hash.wrap(rs.getBytes("blockhash")), rs.getLong("total"));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	@Override
	public void deleteAttestationVote(Sha256Hash blockHash, byte[] pubkey) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("DELETE FROM attestation_votes WHERE blockhash = ? AND pubkey = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, pubkey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<net.bigtai.store.BlockStoreInterface.LatestVote> getLatestAttestationVotes()
			throws BlockStoreException {
		List<net.bigtai.store.BlockStoreInterface.LatestVote> list = new ArrayList<>();
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT pubkey, blockhash, weight, slot FROM attestation_votes")) {
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					list.add(new net.bigtai.store.BlockStoreInterface.LatestVote(
							rs.getBytes("pubkey"), Sha256Hash.wrap(rs.getBytes("blockhash")),
							rs.getLong("weight"), rs.getLong("slot")));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	@Override
	public List<AttestationData> getAttestationsForSlot(long slot) throws BlockStoreException {
		List<AttestationData> list = new ArrayList<>();
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT * FROM attestation_votes WHERE slot = ?")) {
			s.setLong(1, slot);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					AttestationData att = new AttestationData();
					att.setBeaconBlockHash(Sha256Hash.wrap(rs.getBytes("blockhash")));
					att.setValidatorPubkey(rs.getBytes("pubkey"));
					att.setSlot(slot);
					list.add(att);
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return list;
	}

	private StakeRecord setStakeRecord(ResultSet rs) throws SQLException {
		StakeRecord r = new StakeRecord();
		r.setPubkey(rs.getBytes("pubkey"));
		r.setAmount(BigInteger.valueOf(rs.getLong("amount")));
		r.setWithdrawalCredentials(rs.getBytes("withdrawal_credentials"));
		r.setActivatedEpoch(rs.getLong("activated_epoch"));
		r.setSlashed(rs.getBoolean("slashed"));
		r.setExiting(rs.getBoolean("exiting"));
		r.setWithdrawableEpoch(rs.getLong("withdrawable_epoch"));
		r.setRefundLock(rs.getBoolean("refund_lock"));
		r.setRandaoCommitment(rs.getBytes("randao_commitment"));
		byte[] hashBytes = rs.getBytes("blockhash");
		if (hashBytes != null) r.setBlockHash(Sha256Hash.wrap(hashBytes));
		byte[] txHashBytes = rs.getBytes("txhash");
		if (txHashBytes != null) r.setTxHash(Sha256Hash.wrap(txHashBytes));
		return r;
	}

	private AnchorRecord setAnchorRecord(ResultSet rs) throws SQLException {
		AnchorRecord anchor = new AnchorRecord();
		anchor.setChainId(rs.getString("chainId"));
		anchor.setEventId(rs.getString("eventId"));
		String l1RewardHeadHash = rs.getString("l1RewardHeadHash");
		if (l1RewardHeadHash != null) {
			anchor.setL1RewardHeadHash(Sha256Hash.wrap(l1RewardHeadHash));
		}
		anchor.setL1Height(rs.getLong("l1Height"));
		String confirmedRoot = rs.getString("confirmedRoot");
		if (confirmedRoot != null) {
			anchor.setConfirmedRoot(Sha256Hash.wrap(confirmedRoot));
		}
		anchor.setSignatureHex(rs.getString("signatureHex"));
		anchor.setSignatureHexList(rs.getString("signatureHexList"));
		anchor.setSpvProofHex(rs.getString("spvProofHex"));
		anchor.setBurnJson(rs.getString("burnJson"));
		String blockHash = rs.getString("blockHash");
		if (blockHash != null) {
			anchor.setBlockHash(Sha256Hash.wrap(blockHash));
		}
		anchor.setConfirmed(rs.getBoolean("confirmed"));
		return anchor;
	}

	/**
	 * Head length indexed for pos_state key reads. Keys are multi-KB TOAST
	 * values, above the btree row-size limit, so the whole key cannot be
	 * indexed; the (service, head) index narrows a prefix read to the rows
	 * sharing the head and the exact LIKE recheck keeps it precise. Covers
	 * att_<20-digit-slot>_ (25 chars); longer prefixes stay correct via the
	 * recheck. Must match the pos_state_service_keyhead_idx definition.
	 */
	public static final int POS_STATE_KEY_HEAD_LEN = 32;

	@Override
	public void savePosState(String service, String key, byte[] value) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("INSERT INTO pos_state (service, key, value, service_key_md5) VALUES (?, ?, ?, ?) "
					+ "ON CONFLICT (service_key_md5) DO UPDATE SET value = EXCLUDED.value")) {
			s.setString(1, service);
			s.setString(2, key);
			s.setBytes(3, value);
			s.setObject(4, java.util.UUID.nameUUIDFromBytes((service + "\0" + key).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
			s.executeUpdate();
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public byte[] getPosState(String service, String key) throws BlockStoreException {
		// Legacy rows written by older md5 schemes keep their original
		// service_key_md5, so an upsert cannot reach them and duplicates per
		// (service, key) can exist. Latest row wins.
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT value FROM pos_state WHERE service = ? AND key = ? AND md5(key) = md5(?) ORDER BY id DESC LIMIT 1")) {
			s.setString(1, service);
			s.setString(2, key);
			s.setString(3, key);
			try (ResultSet rs = s.executeQuery()) {
				if (rs.next()) return rs.getBytes("value");
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return null;
	}

	@Override
	public Map<String, byte[]> getPosStateByService(String service) throws BlockStoreException {
		Map<String, byte[]> result = new HashMap<>();
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT key, value FROM pos_state WHERE service = ?")) {
			s.setString(1, service);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.put(rs.getString("key"), rs.getBytes("value"));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	/**
	 * Escapes {@code s} for a LIKE pattern with {@code ESCAPE '\'} so '%', '_'
	 * and the escape character match literally. pos_state keys contain '_'
	 * heavily (att_<slot>_<pubkey>, pre_<hash>_<pubkey>).
	 */
	private static String escapeLikePattern(String s) {
		StringBuilder sb = new StringBuilder(s.length() + 8);
		for (int i = 0; i < s.length(); i++) {
			char ch = s.charAt(i);
			if (ch == '\\' || ch == '%' || ch == '_') {
				sb.append('\\');
			}
			sb.append(ch);
		}
		return sb.toString();
	}

	/**
	 * Exact-prefix read. Implemented with LIKE (character-by-character, no
	 * collation weights) instead of a <code>key &gt;= prefix AND key &lt;
	 * prefix + "\uffff"</code> range: under glibc/ICU collations (e.g.
	 * PostgreSQL en_US.utf8) unassigned codepoints such as U+FFFF sort BEFORE
	 * ASCII letters/digits, so the synthetic upper bound excluded every row and
	 * prefix reads silently returned nothing. The redundant
	 * <code>left(key, N) LIKE</code> predicate is sargable on the
	 * (service, key-head) index; the full-key LIKE recheck keeps the result
	 * exact for prefixes of any length.
	 */
	@Override
	public Map<String, byte[]> getPosStateByServicePrefix(String service, String keyPrefix)
			throws BlockStoreException {
		Map<String, byte[]> result = new HashMap<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT key, value FROM pos_state WHERE service = ? AND left(key, " + POS_STATE_KEY_HEAD_LEN
						+ ") LIKE ? ESCAPE '\\' AND key LIKE ? ESCAPE '\\'")) {
			s.setString(1, service);
			String head = keyPrefix.length() > POS_STATE_KEY_HEAD_LEN
					? keyPrefix.substring(0, POS_STATE_KEY_HEAD_LEN)
					: keyPrefix;
			s.setString(2, escapeLikePattern(head) + "%");
			s.setString(3, escapeLikePattern(keyPrefix) + "%");
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.put(rs.getString("key"), rs.getBytes("value"));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	@Override
	public Map<String, byte[]> getPosStateByServicePrefixLimit(String service, String keyPrefix,
			int limit) throws BlockStoreException {
		Map<String, byte[]> result = new java.util.LinkedHashMap<>();
		if (limit <= 0) {
			return result;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT key, value FROM pos_state WHERE service = ? AND left(key, "
						+ POS_STATE_KEY_HEAD_LEN
						+ ") LIKE ? ESCAPE '\\' AND key LIKE ? ESCAPE '\\' ORDER BY key LIMIT ?")) {
			s.setString(1, service);
			String head = keyPrefix.length() > POS_STATE_KEY_HEAD_LEN
					? keyPrefix.substring(0, POS_STATE_KEY_HEAD_LEN)
					: keyPrefix;
			s.setString(2, escapeLikePattern(head) + "%");
			s.setString(3, escapeLikePattern(keyPrefix) + "%");
			s.setInt(4, limit);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.put(rs.getString("key"), rs.getBytes("value"));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	@Override
	public Set<String> getPosStateKeysByServicePrefix(String service, String keyPrefix) throws BlockStoreException {
		Set<String> result = new HashSet<>();
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT key FROM pos_state WHERE service = ? AND left(key, " + POS_STATE_KEY_HEAD_LEN
						+ ") LIKE ? ESCAPE '\\' AND key LIKE ? ESCAPE '\\'")) {
			s.setString(1, service);
			String head = keyPrefix.length() > POS_STATE_KEY_HEAD_LEN
					? keyPrefix.substring(0, POS_STATE_KEY_HEAD_LEN)
					: keyPrefix;
			s.setString(2, escapeLikePattern(head) + "%");
			s.setString(3, escapeLikePattern(keyPrefix) + "%");
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					result.add(rs.getString("key"));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	/**
	 * Range delete constrained through the {@code (service, left(key,32))}
	 * text_pattern_ops index: pos_state keys are multi-KB, above the btree
	 * row-size limit, so a plain {@code key >= ? AND key < ?} scan cannot be
	 * index-backed and seq-scans the whole table. The head bounds prune via the
	 * index and the {@code COLLATE "C"} full-key recheck keeps the range exact
	 * (C ordering matches the key encoding, {@code att_<20-digit slot>_<...>}).
	 * The head upper bound is inclusive ({@code ~<=~}): truncating
	 * {@code beforeKey} to the head length makes an exclusive head bound drop
	 * every key that shares the truncated head while still being
	 * {@code < beforeKey} (they would leak); the full-key recheck below keeps
	 * the delete exact either way, and a truncated head can only over-select.
	 */
	@Override
	public void deletePosStateByServiceKeyRange(String service, String fromKey, String beforeKey)
			throws BlockStoreException {
		String headFrom = fromKey.length() > POS_STATE_KEY_HEAD_LEN
				? fromKey.substring(0, POS_STATE_KEY_HEAD_LEN)
				: fromKey;
		String headBefore = beforeKey.length() > POS_STATE_KEY_HEAD_LEN
				? beforeKey.substring(0, POS_STATE_KEY_HEAD_LEN)
				: beforeKey;
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM pos_state WHERE service = ? "
						+ "AND left(key, " + POS_STATE_KEY_HEAD_LEN + ") ~>=~ ? "
						+ "AND left(key, " + POS_STATE_KEY_HEAD_LEN + ") ~<=~ ? "
						+ "AND key COLLATE \"C\" >= ? AND key COLLATE \"C\" < ?")) {
			s.setString(1, service);
			s.setString(2, headFrom);
			s.setString(3, headBefore);
			s.setString(4, fromKey);
			s.setString(5, beforeKey);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deletePosState(String service, String key) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("DELETE FROM pos_state WHERE service = ? AND key = ? AND md5(key) = md5(?)")) {
			s.setString(1, service);
			s.setString(2, key);
			s.setString(3, key);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

}
