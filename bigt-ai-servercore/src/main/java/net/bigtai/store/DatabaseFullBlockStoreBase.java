/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.store;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;

import jakarta.annotation.Nullable;

import org.postgresql.copy.CopyIn;
import org.postgresql.copy.CopyManager;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockEvaluationDisplay;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.OutputsMulti;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.SpentBlockData;
import net.bigtai.core.TXReward;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.UTXOProviderException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
/**
 * <p>
 * A generic full block store for a relational database. This generic class
 * requires certain table structures for the block store.
 * </p>
 * 
 */
public abstract class DatabaseFullBlockStoreBase implements BlockStoreInterface {

	private static final String LIMIT_500 = " limit 500 ";

	// 3 params per outpoint keeps a batched IN query far below PostgreSQL's
	// 65,535-parameter ceiling.
	private static final int BATCH_CHUNK_SIZE = 1500;

	protected static final Logger log = LoggerFactory.getLogger(DatabaseFullBlockStoreBase.class);

	public static final String VERSION_SETTING = "version";

	/** The layer domain this store is provisioned for. Defaults to all domains. */
	private BlockStoreInterface.StoreDomain storeDomain = BlockStoreInterface.StoreDomain.ALL;

	/** Node-local configured snapshot era for verified-floor reads; null = none. */
	private Long snapshotExpectedEraId;

	/** The layer domain this store is provisioned for. */
	@Override
	public BlockStoreInterface.StoreDomain getStoreDomain() {
		return storeDomain;
	}

	/** Set the layer domain; controls which tables are created and which reads run. */
	public void setStoreDomain(BlockStoreInterface.StoreDomain storeDomain) {
		this.storeDomain = storeDomain == null ? BlockStoreInterface.StoreDomain.ALL : storeDomain;
	}

	/** The locally configured snapshot era for this store connection, or null. */
	@Override
	public Long snapshotExpectedEraId() {
		return snapshotExpectedEraId;
	}

	/** Set the locally configured snapshot era (null = no era established). */
	public void setSnapshotExpectedEraId(Long snapshotExpectedEraId) {
		if (snapshotExpectedEraId != null && snapshotExpectedEraId < 0L) {
			throw new IllegalArgumentException("snapshotExpectedEraId must be >= 0");
		}
		this.snapshotExpectedEraId = snapshotExpectedEraId;
	}

	// Drop table SQL.
	private static final String DROP_SETTINGS_TABLE = "DROP TABLE IF EXISTS settings";
	private static final String DROP_OPEN_OUTPUT_TABLE = "DROP TABLE IF EXISTS outputs";
	private static final String DROP_OUTPUTSMULTI_TABLE = "DROP TABLE IF EXISTS outputsmulti";
	private static final String DROP_TOKENS_TABLE = "DROP TABLE IF EXISTS tokens";
	private static final String DROP_MATCHING_TABLE = "DROP TABLE IF EXISTS matching";
	private static final String DROP_MULTISIGNADDRESS_TABLE = "DROP TABLE IF EXISTS multisignaddress";
	private static final String DROP_MULTISIGNBY_TABLE = "DROP TABLE IF EXISTS multisignby";
	private static final String DROP_MULTISIGN_TABLE = "DROP TABLE IF EXISTS multisign";
	private static final String DROP_TX_REWARDS_TABLE = "DROP TABLE IF EXISTS txreward";
	private static final String DROP_USERDATA_TABLE = "DROP TABLE IF EXISTS userdata";
	private static final String DROP_PAYMULTISIGN_TABLE = "DROP TABLE IF EXISTS paymultisign";
	private static final String DROP_PAYMULTISIGNADDRESS_TABLE = "DROP TABLE IF EXISTS paymultisignaddress";

	private static final String DROP_ORDERCANCEL_TABLE = "DROP TABLE IF EXISTS ordercancel";
	private static final String DROP_STAKE_DEPOSITS_TABLE = "DROP TABLE IF EXISTS stake_deposits";
	private static final String 		DROP_BATCHBLOCK_TABLE = "DROP TABLE IF EXISTS batchblock";
	private static final String DROP_TRANSACTIONSTATUS_TABLE = "DROP TABLE IF EXISTS transactionstatus";
	private static final String DROP_SUBTANGLE_PERMISSION_TABLE = "DROP TABLE IF EXISTS subtangle_permission";
	private static final String DROP_ORDERS_TABLE = "DROP TABLE IF EXISTS orders";

	private static final String DROP_MYSERVERBLOCKS_TABLE = "DROP TABLE IF EXISTS myserverblocks";

	private static final String DROP_ACCESS_PERMISSION_TABLE = "DROP TABLE  IF EXISTS access_permission";
	private static final String DROP_ACCESS_GRANT_TABLE = "DROP TABLE  IF EXISTS access_grant";
	private static final String DROP_CHAINBLOCKQUEUE_TABLE = "DROP TABLE  IF EXISTS chainblockqueue";

	private static final String DROP_LOCKOBJECT_TABLE = "DROP TABLE  IF EXISTS lockobject";
	private static final String DROP_TIPSQUEUE_TABLE = "DROP TABLE  IF EXISTS tipsqueue";
	private static final String DROP_MATCHING_LAST_TABLE = "DROP TABLE  IF EXISTS matchinglast";
	private static final String DROP_MATCHINGDAILY_TABLE = "DROP TABLE  IF EXISTS matchingdaily";
	private static final String DROP_MATCHINGLASTDAY_TABLE = "DROP TABLE  IF EXISTS matchinglastday";
	private static final String DROP_ACCOUNT_TABLE = "DROP TABLE  IF EXISTS accountBalance";
	// Queries SQL.
	protected final String SELECT_SETTINGS_SQL = "SELECT settingvalue FROM settings WHERE name = ?";
	protected final String INSERT_SETTINGS_SQL = getInsert() + "  INTO settings(name, settingvalue) VALUES(?, ?)"
			+ duplicateInsert();

	protected final String SELECT_BLOCKS_TEMPLATE = "  blocks.hash, block,  "
			+ "  height, chainlength, chainlengthlastupdate,  inserttime,   solid, confirmed";

	protected final String SELECT_BLOCKS_SQL = " select " + SELECT_BLOCKS_TEMPLATE + " FROM blocks WHERE hash = ?";

	protected final String SELECT_BLOCKS_CHAINLENGTH_SQL = "SELECT block, height FROM blocks WHERE height "
			+ " >= (select min(height) from blocks where  chainlength >= ? and  chainlength <=?)"
			+ " and height <= (select max(height) from blocks where  chainlength >= ? and  chainlength <=?) "
			+ " order by height asc LIMIT 2001";

	protected final String SELECT_NOT_INVALID_APPROVER_BLOCKS_SQL = "SELECT " + SELECT_BLOCKS_TEMPLATE
			+ "  FROM blocks WHERE (prevblockhash = ? or prevbranchblockhash = ?) AND solid >= 0 ";

	protected final String SELECT_APPROVER_HASHES_SQL = "SELECT hash FROM blocks "
			+ "WHERE blocks.prevblockhash = ? or blocks.prevbranchblockhash = ?";

	protected final String INSERT_BLOCKS_SQL = getInsert() + "  INTO blocks(hash,  height, block,  prevblockhash,"
			+ "prevbranchblockhash,blocktype,  "
			+ "chainlength, chainlengthlastupdate,  inserttime,  solid, confirmed, slot  )"
			+ " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ? ,  ?, ?, ? )" + duplicateInsert();

	protected final String INSERT_OUTPUTS_SQL = getInsert()
			+ " INTO outputs (hash, outputindex, coinvalue, scriptbytes, toaddress, addresstargetable,"
			+ " coinbase, blockhash, tokenid, fromaddress, memo, spent, confirmed, spendpending,time, spendpendingtime, minimumsign)"
			+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,?,?)" + duplicateInsert();

	protected final String OUTPUTS_CONFIRMED = "(SELECT b.confirmed FROM blocks b WHERE b.hash = outputs.blockhash)";

	protected final String SELECT_OUTPUTS_SQL = "SELECT coinvalue, scriptbytes, coinbase, toaddress,"
			+ " addresstargetable, blockhash, tokenid, fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, "
			+ "spendpending , spendpendingtime, minimumsign, time, spenderblockhash FROM outputs WHERE hash = ? AND outputindex = ? AND blockhash = ? ";

	protected final String SELECT_OUTPUTS_SPENTBLOCK_SQL = "SELECT " + " spent, " + OUTPUTS_CONFIRMED + " AS confirmed, "
			+ " spenderblockhash FROM outputs WHERE hash = ? AND outputindex = ? AND blockhash = ? ";

	protected final String SELECT_TRANSACTION_OUTPUTS_SQL_BASE = "SELECT " + "outputs.hash, coinvalue, scriptbytes, "
			+ " outputs.outputindex, coinbase, " + "  outputs.toaddress  as  toaddress,"
			+ " outputsmulti.toaddress  as multitoaddress, " + "  addresstargetable, blockhash, tokenid, "
			+ " fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, "
			+ "spendpending,spendpendingtime,  minimumsign, time , spenderblockhash "
			+ " FROM outputs LEFT JOIN outputsmulti " + " ON outputs.hash = outputsmulti.hash"
			+ " AND outputs.outputindex = outputsmulti.outputindex ";

	/**
	 * Lean base without the {@code outputsmulti} join: the multisig display
	 * address is only needed by user-facing output listing
	 * ({@link #getOpenTransactionOutputsWithMultiSig}); every balance/spend path
	 * matches on {@code outputs.toaddress} alone, so paying for the join there
	 * is wasted query time on the hot path.
	 */
	protected final String SELECT_TRANSACTION_OUTPUTS_SQL_BASE_NO_MULTI = "SELECT " + "outputs.hash, coinvalue, "
			+ " scriptbytes, outputs.outputindex, coinbase, outputs.toaddress as toaddress, addresstargetable,"
			+ " blockhash, tokenid, fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, "
			+ "spendpending, spendpendingtime, minimumsign, time , spenderblockhash"
			+ " FROM outputs ";

	protected final String SELECT_OPEN_TRANSACTION_OUTPUTS_SQL = SELECT_TRANSACTION_OUTPUTS_SQL_BASE
			+ " WHERE  " + OUTPUTS_CONFIRMED + " = true and spent= false and outputs.toaddress = ? " + " OR outputsmulti.toaddress = ?";

	protected final String SELECT_OPEN_TRANSACTION_OUTPUTS_NO_MULTI_SQL = SELECT_TRANSACTION_OUTPUTS_SQL_BASE_NO_MULTI
			+ " WHERE  " + OUTPUTS_CONFIRMED + " = true and spent= false and outputs.toaddress = ?";

	protected final String SELECT_OPEN_TRANSACTION_OUTPUTS_TOKEN_SQL = "SELECT " + " outputs.hash, coinvalue, "
			+ " scriptbytes, outputs.outputindex, coinbase, outputs.toaddress as toaddress , addresstargetable,"
			+ " blockhash, tokenid, fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, spendpending, spendpendingtime, minimumsign, time , spenderblockhash"
			+ " , outputsmulti.toaddress  as multitoaddress" + " FROM outputs LEFT JOIN outputsmulti "
			+ " ON outputs.hash = outputsmulti.hash AND outputs.outputindex = outputsmulti.outputindex "
			+ " WHERE   (outputs.toaddress = ? " + " OR outputsmulti.toaddress = ?) " + " AND tokenid = ?";
	public final String SELECT_ALL_OUTPUTS_TOKEN_SQL = "SELECT " + " outputs.hash, coinvalue, "
			+ " scriptbytes, outputs.outputindex, coinbase, outputs.toaddress, addresstargetable,"
			+ " blockhash, tokenid, fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, spendpending, spendpendingtime , minimumsign, time , spenderblockhash"
			+ " FROM outputs  WHERE  " + OUTPUTS_CONFIRMED + " = true and spent= false and tokenid = ?";

	// Tables exist SQL.
	protected final String SELECT_CHECK_TABLES_EXIST_SQL = "SELECT * FROM settings WHERE 1 = 2";

	protected final String SELECT_BLOCKS_SOLID_INTERVAL_SQL = "SELECT" + SELECT_BLOCKS_TEMPLATE
			+ " FROM blocks WHERE solid=2 AND chainlength = -1 AND confirmed = false AND height > ?"
			+ " AND height <= ?";

	protected final String SELECT_BLOCKS_TO_UNCONFIRM_SQL = "SELECT" + SELECT_BLOCKS_TEMPLATE
			+ "  FROM blocks WHERE solid=2 AND chainlength = -1 AND confirmed = true";

	protected final String SELECT_BLOCKS_IN_CHAINLENGTH_INTERVAL_SQL = "SELECT hash "
			+ "  FROM blocks WHERE chainlength >= ? AND chainlength <= ?";

	protected final String SELECT_SOLID_BLOCKS_IN_INTERVAL_SQL = "SELECT   " + SELECT_BLOCKS_TEMPLATE
			+ " FROM blocks WHERE   height > ? AND height <= ? AND solid = 2 ";

	protected final String SELECT_SOLID_BLOCK_TOPOLOGY_INTERVAL_SQL = "SELECT hash, prevblockhash, prevbranchblockhash, "
			+ " height, chainlength, chainlengthlastupdate, inserttime, solid, confirmed "
			+ " FROM blocks WHERE height > ? AND height <= ? AND solid = 2 ";

	protected final String SELECT_BLOCKS_FROM_AND_NOT_CHAINLENGTH_SQL = "SELECT hash, block "
			+ "FROM blocks WHERE chainlength = -1 AND height >= ? AND solid > -1 order by height desc ";

	/** Bulk repair sweep: all non-beacon blocks above the cutoff, connected or not. */
	protected final String SELECT_NONCHAIN_BLOCKS_FROM_HEIGHT_SQL = "SELECT hash, block "
			+ "FROM blocks WHERE height >= ? AND solid > -1 "
			+ "AND blocktype <> 'BLOCKTYPE_BEACON' order by height desc ";

	/**
	 * Paged variant of the bulk repair sweep: ascending by height within
	 * [minHeight, maxHeight], at most {@code limit} rows per page, so a full
	 * catch-up never produces a single response that overflows JSON limits.
	 */
	protected final String SELECT_NONCHAIN_BLOCKS_PAGE_SQL = "SELECT hash, block "
			+ "FROM blocks WHERE height >= ? AND height <= ? AND solid > -1 "
			+ "AND blocktype <> 'BLOCKTYPE_BEACON' order by height asc limit ?";

	/**
	 * 2026-12-23 review item 23: stable (height, hash) cursor order for the
	 * paged sweep. Ordering by height alone made the client's "highest + 1"
	 * cursor skip every block at that height beyond the page limit.
	 */
	protected final String SELECT_NONCHAIN_BLOCKS_PAGED_SQL = "SELECT hash, block, height "
			+ "FROM blocks WHERE height >= ? AND height <= ? AND solid > -1 "
			+ "AND blocktype <> 'BLOCKTYPE_BEACON' "
			+ "AND (height > ? OR (height = ? AND hash > ?)) "
			+ "ORDER BY height ASC, hash ASC LIMIT ?";
	/** Height-only cursor variant (no hash at the cursor position). */
	protected final String SELECT_NONCHAIN_BLOCKS_PAGED_HEIGHT_SQL = "SELECT hash, block, height "
			+ "FROM blocks WHERE height >= ? AND height <= ? AND solid > -1 "
			+ "AND blocktype <> 'BLOCKTYPE_BEACON' AND height > ? "
			+ "ORDER BY height ASC, hash ASC LIMIT ?";

	// Boundary contract: checkRewardReferencedBlocks (ServiceBaseCheck) REJECTS
	// any referenced block with height <= cutoff, and dagBlockHashesFrom skips
	// at-or-below-cutoff blocks too. A block whose height EQUALS the cutoff must
	// therefore never enter the candidate set: with `height >= ?` such a block
	// was re-included by the proposer but rejected by every verifier, and since
	// the confirmed tip (hence the cutoff) cannot advance, the same rejection
	// repeated every slot — a permanent confirmation deadlock (observed on the
	// prod L0 mesh, 3 stranded transfers at exactly the cutoff height).
	protected final String SELECT_HASHES_FROM_AND_NOT_CHAINLENGTH_SQL = "SELECT hash "
			+ "FROM blocks WHERE chainlength < 0 AND height > ? AND solid > -1 "
			+ "AND blocktype <> 'BLOCKTYPE_BEACON' order by height desc ";

	/**
	 * Orphaned (non-chain) blocks currently marked invalid. The reference sweep
	 * excludes these via {@code solid > -1}; this query feeds the bounded-retry
	 * rehabilitation so a block that failed one re-validation during a reorg
	 * gets another chance instead of starving forever.
	 */
	// chainlength < 0, not = -1: conflict invalidation stores -<conflict
	// chainlength> (e.g. -10059), so an equality filter never re-offered those
	// blocks. Include every solidity value too: a sibling batch block can be
	// solid=2 yet chainlength=-1 (its transactions are valid, but no beacon
	// referenced it). Excluding solid=2 left exactly those blocks waiting for
	// an unrelated conflict event — measured as a 4-minute 172-tx tail on prod.
	protected final String SELECT_INVALID_NONCHAIN_HASHES_SQL = "SELECT hash "
			+ "FROM blocks WHERE chainlength < 0 AND confirmed = false AND solid >= -1 AND height >= ? "
			+ "ORDER BY height DESC LIMIT ?";

	/**
	 * Non-chain blocks stored but never solidified: the connect-time check ran
	 * before their predecessor was solid, so {@code solidifyBlock} left them at
	 * solid = 0. Their bytes are present, which made every re-delivery an
	 * "echo" (see BlockService.addConnectedBlock), and the reference sweep
	 * cannot use them — so nothing ever re-checks them and the block (e.g. a
	 * token creation) never confirms on any node.
	 */
	protected final String SELECT_DEFERRED_NONCHAIN_HASHES_SQL = "SELECT hash "
			+ "FROM blocks WHERE chainlength < 0 AND confirmed = false AND solid = 0 "
			+ "AND blocktype <> 'BLOCKTYPE_BEACON' AND height >= ? "
			+ "ORDER BY height DESC LIMIT ?";

	protected final String UPDATE_ORDER_SPENT_SQL = getUpdate() + " orders SET spent = ?, spenderblockhash = ? "
			+ " WHERE blockhash = ? AND collectinghash = ?";

	protected final String UPDATE_ORDER_CONFIRMED_SQL = getUpdate() + " orders SET confirmed = ? "
			+ " WHERE blockhash = ? AND collectinghash = ?";

	protected final String ORDER_TEMPLATE = "  blockhash, collectinghash, offercoinvalue, offertokenid, "
			+ "confirmed, spent, spenderblockhash, targetcoinvalue, targettokenid, "
			+ "beneficiarypubkey, validToTime, validFromTime, side , beneficiaryaddress, orderbasetoken, price, tokendecimals ";
	protected final String SELECT_ORDERS_BY_ISSUER_SQL = "SELECT " + ORDER_TEMPLATE
			+ " FROM orders WHERE collectinghash = ?";

	protected final String SELECT_ORDERS_NotSpent_BY_ISSUER_SQL = "SELECT " + ORDER_TEMPLATE
			+ " FROM orders WHERE collectinghash = ? and spent=false";

	protected final String SELECT_ORDER_SQL = "SELECT " + ORDER_TEMPLATE
			+ " FROM orders WHERE blockhash = ? AND collectinghash = ?";
	protected final String INSERT_ORDER_SQL = getInsert()
			+ "  INTO orders (blockhash, collectinghash, offercoinvalue, offertokenid, confirmed, spent, spenderblockhash, "
			+ "targetcoinvalue, targettokenid, beneficiarypubkey, validToTime, validFromTime, side, beneficiaryaddress, orderbasetoken, price, tokendecimals) "
			+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,  ?,?,?,?,?,?,?)" + duplicateInsert();

	protected final String INSERT_OrderCancel_SQL = getInsert()
			+ " INTO ordercancel (blockhash, orderblockhash, confirmed, spent, spenderblockhash,time) "
			+ " VALUES (?, ?, ?, ?, ?,?)" + duplicateInsert();

	protected final String INSERT_TOKENS_SQL = getInsert()
			+ " INTO tokens (blockhash, confirmed, tokenid, tokenindex, amount, "
			+ "tokenname, description, domainname, signnumber,tokentype, tokenstop,"
			+ " prevblockhash, spent, spenderblockhash, tokenkeyvalues, revoked,language,classification, decimals, domainpredblockhash) "
			+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,?,?,?,?,?)" + duplicateInsert();

	protected String SELECT_TOKENS_SQL_TEMPLATE = "SELECT blockhash, confirmed, tokenid, tokenindex, amount, tokenname, description, domainname, signnumber,tokentype, tokenstop ,"
			+ "tokenkeyvalues, revoked,language,classification,decimals, domainpredblockhash ";

	protected final String SELECT_TOKEN_SPENT_BY_BLOCKHASH_SQL = "SELECT confirmed, spent,spenderblockhash FROM tokens WHERE blockhash = ?";

	protected final String SELECT_TOKEN_ANY_CONFIRMED_SQL = "SELECT confirmed FROM tokens WHERE tokenid = ? AND tokenindex = ? AND confirmed = true";

	protected final String SELECT_TOKEN_ISSUING_CONFIRMED_BLOCK_SQL = "SELECT blockhash FROM tokens WHERE tokenid = ? AND tokenindex = ? AND confirmed = true";

	protected final String SELECT_DOMAIN_ISSUING_CONFIRMED_BLOCK_SQL = "SELECT blockhash FROM tokens WHERE tokenname = ? AND domainpredblockhash = ? AND tokenindex = ? AND confirmed = true";

	protected final String SELECT_TOKEN_PREVBLOCKHASH_SQL = "SELECT prevblockhash FROM tokens WHERE blockhash = ?";

	protected final String SELECT_TOKEN_SQL = SELECT_TOKENS_SQL_TEMPLATE + " FROM tokens WHERE blockhash = ?";

	protected final String SELECT_TOKENID_SQL = SELECT_TOKENS_SQL_TEMPLATE + " FROM tokens WHERE tokenid = ?";

	protected final String UPDATE_TOKEN_SPENT_SQL = getUpdate() + " tokens SET spent = ?, spenderblockhash = ? "
			+ " WHERE blockhash = ?";

	protected final String UPDATE_TOKEN_CONFIRMED_SQL = getUpdate() + " tokens SET confirmed = ? "
			+ " WHERE blockhash = ?";

	protected final String SELECT_CONFIRMED_TOKENS_SQL = SELECT_TOKENS_SQL_TEMPLATE
			+ " FROM tokens WHERE confirmed = true";

	protected final String SELECT_TOKENS_TYPE_SQL = SELECT_TOKENS_SQL_TEMPLATE
			+ " FROM tokens WHERE tokentype = ? and confirmed = true";

	protected final String SELECT_TOKENS_ACOUNT_MAP_SQL = "SELECT tokenid, amount  as amount "
			+ "FROM tokens WHERE confirmed = true ";

	protected final String COUNT_TOKENSINDEX_SQL = "SELECT blockhash, tokenindex FROM tokens"
			+ " WHERE tokenid = ? AND confirmed = true ORDER BY tokenindex DESC limit 1";

	protected final String SELECT_TOKENS_BY_DOMAINNAME_SQL = "SELECT blockhash, tokenid FROM tokens WHERE blockhash = ? limit 1";

	protected final String SELECT_TOKENS_BY_DOMAINNAME_SQL0 = "SELECT blockhash, tokenid "
			+ "FROM tokens WHERE tokenname = ?  AND confirmed = true limit 1";

	protected final String UPDATE_SETTINGS_SQL = getUpdate() + " settings SET settingvalue = ? WHERE name = ?";

	protected final String UPDATE_OUTPUTS_SPENT_SQL = getUpdate()
			+ " outputs SET spent = ?, spenderblockhash = ?, spendpending = ?, spendpendingtime = ? WHERE hash = ? AND outputindex= ? AND blockhash = ?";

	protected final String UPDATE_OUTPUTS_CONFIRMED_SQL = getUpdate()
			+ " outputs SET confirmed = ? WHERE hash = ? AND outputindex= ? AND blockhash = ?";

	protected final String UPDATE_ALL_OUTPUTS_CONFIRMED_SQL = getUpdate()
			+ " outputs SET confirmed = ? WHERE blockhash = ?";

	protected final String UPDATE_OUTPUTS_SPENDPENDING_SQL = getUpdate()
			+ " outputs SET spendpending = ?, spendpendingtime=? WHERE hash = ? AND outputindex= ? AND blockhash = ?";

	// VAL-N12: durable spend index. Earliest confirmation wins, so a later
	// re-confirmation can never move the position.
	protected static final String INSERT_SPEND_INDEX_SQL = "INSERT INTO spend_index "
			+ "(hash, outputindex, blockhash, spenderblockhash, confirmedchainlength, confirmingbeacon) "
			+ "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";

	protected static final String SELECT_SPEND_INDEX_SQL = "SELECT spenderblockhash, confirmedchainlength, "
			+ "confirmingbeacon FROM spend_index WHERE hash = ? AND outputindex = ? AND blockhash = ?";

	protected static final String DELETE_SPEND_INDEX_SQL = "DELETE FROM spend_index "
			+ "WHERE hash = ? AND outputindex = ? AND blockhash = ? AND spenderblockhash = ?";

	protected final String UPDATE_BLOCKEVALUATION_CHAINLENGTH_SQL = getUpdate()
			+ " blocks SET chainlength = ?, chainlengthlastupdate= ?  WHERE hash = ?";

	protected final String UPDATE_BLOCKEVALUATION_CONFIRMED_SQL = getUpdate()
			+ " blocks SET confirmed = ? WHERE hash = ?";

	protected final String UPDATE_BLOCKEVALUATION_CONFIRMED_CHAINLENGTH_SQL = getUpdate()
			+ " blocks SET confirmed = true,"
			+ " chainlength = CASE WHEN confirmed AND chainlength >= 0"
			+ "   AND (? IS NULL OR confirmingbeacon IS NOT DISTINCT FROM ?)"
			+ "   THEN LEAST(chainlength, ?) ELSE ? END,"
			+ " chainlengthlastupdate = CASE WHEN confirmed AND chainlength >= 0"
			+ "   AND (? IS NULL OR confirmingbeacon IS NOT DISTINCT FROM ?)"
			+ "   THEN chainlengthlastupdate ELSE ? END,"
			+ " confirmingbeacon = COALESCE(?, confirmingbeacon)"
			+ " WHERE hash = ?";

	protected final String UPDATE_BLOCKEVALUATION_SOLID_SQL = getUpdate() + " blocks SET solid = ? WHERE hash = ?";
	protected final String RESET_CHAINLENGTH_SOLID_SQL = getUpdate() + " blocks SET solid = 0 WHERE chainlength = ?";

	protected final String SELECT_MULTISIGNADDRESS_SQL = "SELECT blockhash, tokenid, address, pubKeyHex, posIndex, tokenHolder FROM multisignaddress WHERE tokenid = ? AND blockhash = ?";
	protected final String INSERT_MULTISIGNADDRESS_SQL = "INSERT INTO multisignaddress (tokenid, address, pubKeyHex, posIndex,blockhash,tokenHolder) VALUES (?, ?, ?, ?,?,?)"
			+ duplicateInsert();

	protected final String SELECT_MULTISIGN_ADDRESS_SQL = "SELECT id, tokenid, tokenindex, address, blockhash, sign FROM multisign WHERE address = ? ORDER BY tokenindex ASC";
	protected final String SELECT_MULTISIGN_TOKENID_ADDRESS_SQL = "SELECT id, tokenid, tokenindex, address, blockhash, sign FROM multisign WHERE tokenid = ? and address = ? ORDER BY tokenindex ASC";

	protected final String INSERT_MULTISIGN_SQL = "INSERT INTO multisign (tokenid, tokenindex, address, blockhash, sign, id) VALUES (?, ?, ?, ?, ?, ?)"
			+ duplicateInsert();
	protected final String UPDATE_MULTISIGN_SQL = "UPDATE multisign SET blockhash = ?, sign = ? WHERE tokenid = ? AND tokenindex = ? AND address = ?";
	protected final String UPDATE_MULTISIGN1_SQL = "UPDATE multisign SET blockhash = ? WHERE tokenid = ? AND tokenindex = ?";
	protected final String SELECT_COUNT_MULTISIGN_SQL = "SELECT COUNT(*) as count FROM multisign WHERE tokenid = ? AND tokenindex = ? AND address = ? ";
	protected final String SELECT_COUNT_ALL_MULTISIGN_SQL = "SELECT COUNT(*) as count FROM multisign WHERE tokenid = ? AND tokenindex = ?  AND sign=?";

	protected final String DELETE_MULTISIGN_SQL = "DELETE FROM multisign WHERE tokenid = ?";

	/* REWARD */
	protected final String INSERT_TX_REWARD_SQL = getInsert()
			+ "  INTO txreward (blockhash, confirmed, spent, spenderblockhash, prevblockhash, chainlength) VALUES (?, ?, ?, ?, ?, ?)"
			+ duplicateInsert();
	protected final String SELECT_TX_REWARD_MAX_CONFIRMED_REWARD_SQL = "SELECT blockhash, confirmed, spent, spenderblockhash, prevblockhash, chainlength FROM txreward"
			+ " WHERE confirmed = true  order by chainlength desc, blockhash asc limit 1";
	protected final String SELECT_TX_REWARD_CONFIRMED_AT_HEIGHT_REWARD_SQL = "SELECT blockhash, confirmed, spent, spenderblockhash, prevblockhash, chainlength FROM txreward"
			+ " WHERE confirmed = true AND chainlength=?  order by blockhash asc limit 1";
	protected final String SELECT_TX_REWARD_ALL_CONFIRMED_REWARD_SQL = "SELECT blockhash, confirmed, "
			+ "spent, spenderblockhash, prevblockhash, chainlength FROM txreward "
			+ "WHERE confirmed = true order by chainlength, blockhash";

	protected final String SELECT_TX_REWARD_CONFIRMED_SQL = "SELECT confirmed " + "FROM txreward WHERE blockhash = ?";
	protected final String SELECT_TX_REWARD_CHAINLENGTH_SQL = "SELECT chainlength "
			+ "FROM txreward WHERE blockhash = ?";
	protected final String SELECT_TX_REWARD_SPENT_SQL = "SELECT spent " + "FROM txreward WHERE blockhash = ?";
	protected final String SELECT_TX_REWARD_SPENDER_SQL = "SELECT spenderblockhash "
			+ "FROM txreward WHERE blockhash = ?";
	protected final String SELECT_TX_REWARD_PREVBLOCKHASH_SQL = "SELECT prevblockhash "
			+ "FROM txreward WHERE blockhash = ?";
	protected final String UPDATE_TX_REWARD_CONFIRMED_SQL = "UPDATE txreward SET confirmed = ? WHERE blockhash = ?";
	protected final String UPDATE_TX_REWARD_SPENT_SQL = "UPDATE txreward SET spent = ?, spenderblockhash = ? WHERE blockhash = ?";
	protected final String UPDATE_TX_REWARD_CHAINLENGTH_SQL = "UPDATE txreward SET chainlength = ? WHERE blockhash = ? AND chainlength < ?";

	/* TRANSACTION STATUS */
	protected final String INSERT_TRANSACTIONSTATUS_SQL = getInsert()
			+ " INTO transactionstatus (txhash, status, blockhash, chainlength, address, createdtime, updatedtime)"
			+ " VALUES (?, ?, ?, ?, ?, ?, ?)";
	protected final String UPDATE_TRANSACTIONSTATUS_SQL = getUpdate()
			+ " transactionstatus SET status = ?, blockhash = ?, chainlength = ?, address = ?, updatedtime = ?"
			// M10: never downgrade a SEALED status back to MEMPOOL. A client
			// retry of an already-batched transaction used to overwrite the row
			// with MEMPOOL and a null block hash, so the transaction read MEMPOOL
			// forever and reconcileInvalidatedBlock could no longer find it.
			+ " WHERE txhash = ? AND (status NOT IN ('BATCHED', 'IN_BLOCK', 'SOLID', 'CONFIRMED')"
			+ " OR CAST(? AS VARCHAR) <> 'MEMPOOL')";
	protected final String SELECT_TRANSACTIONSTATUS_SQL = "SELECT txhash, status, blockhash, chainlength, address, createdtime, updatedtime"
			+ " FROM transactionstatus WHERE txhash = ?";
	protected final String SELECT_TRANSACTIONSTATUS_BY_STATUS_SQL = "SELECT txhash, status, blockhash, chainlength, address, createdtime, updatedtime"
			+ " FROM transactionstatus WHERE status = ?";
	protected final String SELECT_TRANSACTIONSTATUS_BY_ADDRESS_SQL = "SELECT txhash, status, blockhash, chainlength, address, createdtime, updatedtime"
			+ " FROM transactionstatus WHERE address = ?";

	/* MATCHING EVENTS */
	protected final String INSERT_MATCHING_EVENT_SQL = getInsert()
			+ " INTO matching (txhash, tokenid, basetokenid, price, executedQuantity, inserttime, blockhash, chainlength)"
			+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
			+ duplicateInsert();
	protected final String SELECT_MATCHING_EVENT = "SELECT txhash, tokenid,basetokenid,  price, executedQuantity, inserttime "
			+ "FROM matching ";
	protected final String DELETE_MATCHING_EVENT_BY_HASH = "DELETE FROM matching WHERE txhash = ?";
	// lastest MATCHING EVENTS
	protected final String INSERT_MATCHING_EVENT_LAST_SQL = getInsert()
			+ " INTO matchinglast (txhash, tokenid, basetokenid, price, executedQuantity, inserttime, token_basetoken_md5) VALUES (?, ?, ?, ?, ?, ?, ?)"
			+ duplicateInsert();
	protected final String DELETE_MATCHING_EVENT_LAST_BY_KEY = "DELETE FROM matchinglast WHERE tokenid = ? and basetokenid=?";

	/* OTHER */
	protected final String INSERT_OUTPUTSMULTI_SQL = "insert into outputsmulti (hash, toaddress, outputindex) values (?, ?, ?)"
			+ duplicateInsert();
	protected final String SELECT_OUTPUTSMULTI_SQL = "select hash, toaddress, outputindex from outputsmulti where hash=? and outputindex=?";

	protected final String SELECT_USERDATA_SQL = "SELECT blockhash, dataclassname, data, pubKey, blocktype FROM userdata WHERE dataclassname = ? and pubKey = ?";
	protected final String INSERT_USERDATA_SQL = "INSERT INTO userdata (blockhash, dataclassname, data, pubKey, blocktype) VALUES (?, ?, ?, ?, ?)"
			+ duplicateInsert();
	protected final String UPDATE_USERDATA_SQL = "UPDATE userdata SET blockhash = ?, data = ? WHERE dataclassname = ? and pubKey = ?";

	protected final String INSERT_BATCHBLOCK_SQL = "INSERT INTO batchblock (hash, block, inserttime) VALUES (?, ?, ?)"
			+ duplicateInsert();
	protected final String DELETE_BATCHBLOCK_SQL = "DELETE FROM batchblock WHERE hash = ?";
	protected final String SELECT_BATCHBLOCK_SQL = "SELECT hash, block, inserttime FROM batchblock order by inserttime ASC";

	protected final String INSERT_SUBTANGLE_PERMISSION_SQL = "INSERT INTO  subtangle_permission (pubkey, userdataPubkey , status) VALUES (?, ?, ?)"
			+ duplicateInsert();

	protected final String DELETE_SUBTANGLE_PERMISSION_SQL = "DELETE FROM  subtangle_permission WHERE pubkey=?";
	protected final String UPATE_ALL_SUBTANGLE_PERMISSION_SQL = "UPDATE   subtangle_permission set status=? ,userdataPubkey=? WHERE  pubkey=? ";

	protected final String SELECT_ALL_SUBTANGLE_PERMISSION_SQL = "SELECT   pubkey, userdataPubkey , status FROM subtangle_permission ";

	protected final String SELECT_SUBTANGLE_PERMISSION_BY_PUBKEYS_SQL = "SELECT   pubkey, userdataPubkey , status FROM subtangle_permission WHERE 1=1 ";

	protected final String SELECT_OPEN_ORDERS_SORTED_SQL = "SELECT " + ORDER_TEMPLATE
			+ " FROM orders WHERE confirmed=true AND spent=false ";

	protected final String SELECT_AVAILABLE_UTXOS_SORTED_SQL = "SELECT coinvalue, scriptbytes, coinbase, toaddress, "
			+ "addresstargetable, blockhash, tokenid, fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, spendpending,spendpendingtime, minimumsign, time, hash, outputindex, spenderblockhash "
			+ " FROM outputs WHERE " + OUTPUTS_CONFIRMED + " = true AND spent=false ORDER BY hash, outputindex";

	protected final String SELECT_ORDERCANCEL_SQL = "SELECT blockhash, orderblockhash, confirmed, spent, spenderblockhash,time"
			+ " FROM ordercancel WHERE 1 = 1";
	protected final String ORDERCANCEL_UPDATE_SPENT_SQL = "UPDATE ordercancel SET spent = ?, spenderblockhash=?  WHERE blockhash = ? ";

	protected final String ChainBlockQueueColumn =
			" hash, block, chainlength, orphan, inserttime, parent, source, qpriority";
	protected final String INSERT_CHAINBLOCKQUEUE = getInsert() + "  INTO chainblockqueue (" + ChainBlockQueueColumn
			+ ") " + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)" + duplicateInsert();
	protected final String SELECT_CHAINBLOCKQUEUE = " select " + ChainBlockQueueColumn + " from chainblockqueue  ";

	protected final String INSERT_ANCHOR_SQL = "INSERT INTO anchor (chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
			+ duplicateInsert();
	protected final String SELECT_ANCHOR_BY_CHAINID_HEIGHT_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor WHERE chainId = ? AND l1Height = ? ORDER BY confirmed DESC, blockHash ASC LIMIT 1";
	protected final String SELECT_ANCHORS_BY_CHAINID_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor WHERE chainId = ? AND l1Height >= ? ORDER BY l1Height ASC, blockHash ASC";
	protected final String SELECT_ANCHORS_BY_CHAINID_AFTER_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor WHERE chainId = ? AND (l1Height > ? OR (l1Height = ? AND blockHash > ?)) ORDER BY l1Height ASC, blockHash ASC";
	protected final String SELECT_LATEST_ANCHOR_BY_CHAINID_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor WHERE chainId = ? ORDER BY l1Height DESC LIMIT 1";
	protected final String SELECT_LATEST_CONFIRMED_ANCHOR_BY_CHAINID_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor WHERE chainId = ? AND confirmed = true ORDER BY l1Height DESC LIMIT 1";
	protected final String SELECT_ANCHOR_BY_BLOCKHASH_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor WHERE blockHash = ?";
	protected final String SELECT_ALL_ANCHORS_SQL = "SELECT chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatureHex, signatureHexList, spvProofHex, burnJson, blockHash, confirmed FROM anchor";
	protected final String UPDATE_ANCHOR_CONFIRMED_SQL = "UPDATE anchor SET confirmed = ? WHERE chainId = ? AND l1Height = ?";
	/** Item: the containing block hash is the anchor record's identity. */
	protected final String UPDATE_ANCHOR_CONFIRMED_BY_BLOCK_SQL = "UPDATE anchor SET confirmed = ? WHERE blockHash = ?";
	protected final String INSERT_VAULT_SQL = "INSERT INTO vault (chainId, utxoBlockHash, utxoIndex, pegInBlockHash, amount, tokenIdHex, ownerAddress, spent) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
	protected final String SELECT_VAULT_BY_CHAINID_SQL = "SELECT chainId, utxoBlockHash, utxoIndex, pegInBlockHash, amount, tokenIdHex, ownerAddress, spent FROM vault WHERE chainId = ? AND spent = ?";
	protected final String UPDATE_VAULT_SPENT_SQL = "UPDATE vault SET spent = ? WHERE chainId = ? AND utxoBlockHash = ? AND utxoIndex = ?";
	protected final String DELETE_VAULT_SQL = "DELETE FROM vault WHERE chainId = ? AND utxoBlockHash = ? AND utxoIndex = ?";
	protected final String DELETE_VAULT_BY_PEG_IN_BLOCK_SQL = "DELETE FROM vault WHERE pegInBlockHash = ?";

	protected NetworkParameters params;
	protected Connection conn;

	public Connection getConnection() throws SQLException {

		return conn;
	}

	/**
	 * Highest claimed chainlength in the chain-block queue (see
	 * {@link BlockStoreInterface#getMaxChainblockqueueChainlength(boolean)}).
	 * Computed in SQL so it is independent of the ordering and LIMIT used by
	 * {@code selectChainblockqueue}: retained stale/sub-tip entries must never
	 * make a connect pass think there is no longer chain waiting.
	 */
	@Override
	public long getMaxChainblockqueueChainlength(boolean orphan) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				" select coalesce(max(chainlength), -1) from chainblockqueue where orphan = ?")) {
			s.setBoolean(1, orphan);
			try (ResultSet resultSet = s.executeQuery()) {
				return resultSet.next() ? resultSet.getLong(1) : -1;
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void setBatchDurability(boolean asyncCommit) throws BlockStoreException {
		// synchronous_commit is PostgreSQL-only; other drivers are left as-is (no-op).
		if (!(conn instanceof org.postgresql.PGConnection)) {
			return;
		}
		try {
			try (PreparedStatement s = getConnection()
					.prepareStatement("SET synchronous_commit = " + (asyncCommit ? "off" : "on"))) {
				s.execute();
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	/**
	 * <p>
	 * Create a new DatabaseFullBlockStore, using the full connection URL instead of
	 * a hostname and password, and optionally allowing a schema to be specified.
	 * </p>
	 */
	public DatabaseFullBlockStoreBase(NetworkParameters params, Connection conn) {
		this.params = params;
		this.conn = conn;
	}

	public void create() throws BlockStoreException {

		try {
			// Create tables if needed
			if (!tablesExists()) {
				createTables();
			} else {
				log.info("setting table   Exists");
			}
			// Finding 4: a node whose configured bootstrap set differs from the
			// digest committed when this store was created must not start.
			GenesisValidatorSeeds.verify(this);
		} catch (Exception e) {
			log.warn("create table error", e);
			throw new BlockStoreException(e);
		}
	}

	protected String afterSelect() {
		return "";
	}

	protected String getInsert() {
		return "insert ";
	}

	protected String getUpdate() {
		return "update ";
	}

	protected String duplicateInsert() {
		return "";
	}

	/**
	 * Get the SQL statements that create the tables (DDL).
	 * 
	 * @return The list of SQL statements.
	 */
	protected abstract List<String> getCreateTablesSQL();

	/**
	 * Get the SQL statements that create the indexes (DDL).
	 * 
	 * @return The list of SQL statements.
	 */
	protected abstract List<String> getCreateIndexesSQL();

	/**
	 * Get the database specific error code that indicated a duplicate key error
	 * when inserting a record.
	 * <p>
	 * This is the code returned by {@link java.sql.SQLException#getSQLState()}
	 * </p>
	 * 
	 * @return The database duplicate error code.
	 */
	protected abstract String getDuplicateKeyErrorCode();

	/**
	 * Get the SQL statement that checks if tables exist.
	 * 
	 * @return The SQL prepared statement.
	 */
	protected String getTablesExistSQL() {
		return SELECT_CHECK_TABLES_EXIST_SQL;
	}

	/**
	 * Get the SQL to drop all the tables (DDL).
	 * 
	 * @return The SQL drop statements.
	 */
	protected List<String> getDropTablesSQL() {
		List<String> sqlStatements = new ArrayList<>();
		sqlStatements.add(DROP_SETTINGS_TABLE);
		String DROP_BLOCKS_TABLE = "DROP TABLE IF EXISTS blocks";
		sqlStatements.add(DROP_BLOCKS_TABLE);
		sqlStatements.add(DROP_OPEN_OUTPUT_TABLE);
		sqlStatements.add(DROP_OUTPUTSMULTI_TABLE);
		sqlStatements.add(DROP_TOKENS_TABLE);
		sqlStatements.add(DROP_MATCHING_TABLE);
		sqlStatements.add(DROP_MULTISIGNADDRESS_TABLE);
		sqlStatements.add(DROP_MULTISIGNBY_TABLE);
		sqlStatements.add(DROP_MULTISIGN_TABLE);
		sqlStatements.add(DROP_TX_REWARDS_TABLE);
		sqlStatements.add(DROP_USERDATA_TABLE);
		sqlStatements.add(DROP_PAYMULTISIGN_TABLE);
		sqlStatements.add(DROP_PAYMULTISIGNADDRESS_TABLE);
		sqlStatements.add(DROP_ORDERCANCEL_TABLE);
		sqlStatements.add("DROP TABLE IF EXISTS pos_state");
		sqlStatements.add("DROP TABLE IF EXISTS attestation_votes");
		sqlStatements.add(DROP_STAKE_DEPOSITS_TABLE);
		sqlStatements.add(DROP_BATCHBLOCK_TABLE);
		sqlStatements.add(DROP_TRANSACTIONSTATUS_TABLE);
		sqlStatements.add(DROP_SUBTANGLE_PERMISSION_TABLE);
		sqlStatements.add(DROP_ORDERS_TABLE);
		sqlStatements.add(DROP_MYSERVERBLOCKS_TABLE);
		sqlStatements.add(DROP_ACCESS_PERMISSION_TABLE);
		sqlStatements.add(DROP_ACCESS_GRANT_TABLE);
		sqlStatements.add(DROP_CHAINBLOCKQUEUE_TABLE);
		sqlStatements.add(DROP_LOCKOBJECT_TABLE);
		sqlStatements.add(DROP_TIPSQUEUE_TABLE);
		sqlStatements.add(DROP_MATCHING_LAST_TABLE);
		sqlStatements.add(DROP_MATCHINGDAILY_TABLE);
		sqlStatements.add(DROP_MATCHINGLASTDAY_TABLE);
		sqlStatements.add(DROP_ACCOUNT_TABLE);
		sqlStatements.add("DROP TABLE IF EXISTS anchor");
		sqlStatements.add("DROP TABLE IF EXISTS vault");
		// VAL-N12: the durable spend index is chain state, not a cache; a store
		// reset must drop it or a later test/replay reuses an outpoint the old
		// chain already spent.
		sqlStatements.add("DROP TABLE IF EXISTS spend_index");
		sqlStatements.add("DROP TABLE IF EXISTS snapshot_staging");
		sqlStatements.add("DROP TABLE IF EXISTS snapshot_apply_state");
		return sqlStatements;
	}

	/**
	 * Get the SQL to select a setting coinvalue.
	 * 
	 * @return The SQL select statement.
	 */
	protected String getSelectSettingsSQL() {
		return SELECT_SETTINGS_SQL;
	}

	/**
	 * Get the SQL to insert a settings record.
	 * 
	 * @return The SQL insert statement.
	 */
	protected String getInsertSettingsSQL() {
		return INSERT_SETTINGS_SQL;
	}

	@Override
	public void close() {
		if (conn == null) return;
		try {
			if (!conn.getAutoCommit()) {
				conn.rollback();
			}
		} catch (Exception e) {
			// Ignore rollback failures but still close
		}
		try {
			conn.close();
		} catch (Exception e) {
			// Ignore
		}
		conn = null;
	}

	/**
	 * <p>
	 * Check if a tables exists within the database.
	 * </p>
	 *
	 * <p>
	 * This specifically checks for the 'settings' table and if it exists makes an
	 * assumption that the rest of the data structures are present.
	 * </p>
	 *
	 * @return If the tables exists.
	 */
	private boolean tablesExists() throws SQLException {
		PreparedStatement ps = null;
		try {
			ps = getConnection().prepareStatement(getTablesExistSQL());
			ResultSet results = ps.executeQuery();
			results.close();
			return true;
		} catch (SQLException ex) {
			return false;
		} finally {
			if (ps != null && !ps.isClosed()) {
				ps.close();
			}
		}
	}

	/**
	 * Create the tables/block store in the database and
	 * 
	 * @throws java.sql.SQLException If there is a database error.
	 */
	private synchronized void createTables() throws SQLException, BlockStoreException {
		// beginDatabaseBatchWrite();
		// create all the database tables
		updateTables(getCreateTablesSQL());
		// create all the database indexes
		updateTables(getCreateIndexesSQL());
		// insert the initial settings for this store
		dbversion();
		createNewStore(params);
	}

	/*
	 * initial ps.setBytes(2, "03".getBytes());
	 */
	private void dbversion() throws SQLException {
		PreparedStatement ps = getConnection().prepareStatement(getInsertSettingsSQL());
		ps.setString(1, VERSION_SETTING);
		ps.setBytes(2, "05".getBytes());
		ps.execute();
		ps.close();
	}

	protected void dbupdateversion(String version) throws SQLException {
		PreparedStatement ps = getConnection().prepareStatement(UPDATE_SETTINGS_SQL);
		ps.setString(2, VERSION_SETTING);
		ps.setBytes(1, version.getBytes());
		ps.execute();
		ps.close();
	}

	/*
	 * check version and update the tables
	 */
	protected synchronized void updateTables(List<String> sqls) throws SQLException {

		try (Statement s = getConnection().createStatement()) {
			for (String sql : sqls) {
				s.addBatch(sql);
			}
			s.executeBatch();
		}

	}

	/**
	 * Create a new store for the given
	 * {@link net.bigtai.params.NetworkParameters}.
	 * 
	 * @param params The network.
	 * @throws BlockStoreException If the store couldn't be created.
	 */
	private void createNewStore(NetworkParameters params) throws BlockStoreException {
		try {

			Block genesisBlock = UtilGeneseBlock.createGenesis( params );
			saveNewStore(genesisBlock);
			// L0 mints the full supply; a reset L1 may carry a small bootstrap
			// output so its first validators can stake. With no outputs this is
			// a no-op.
			saveGenesisTransactionOutput(genesisBlock);

			// Just fill the tables with some valid data
			// Reward output table
			insertReward(genesisBlock.getHash(), Sha256Hash.ZERO_HASH, 0);
			updateRewardConfirmed(genesisBlock.getHash(), true);

			// create bigtangle Token output table
			Token bigtangle = Token.genesisToken(params);
			insertToken(bigtangle.getBlockHash(), bigtangle);
			updateTokenConfirmed(genesisBlock.getHash(), true);

			// 2026-11-30 review finding 1: a configured genesis-validator list
			// seeds the bootstrap identities on a brand-new chain. Unset means
			// no rows and unchanged behaviour. The guard inside seed() refuses a
			// non-genesis store even if the setting leaks into a running node.
			int seeded = GenesisValidatorSeeds.seed(this);
			if (seeded > 0) {
				log.info("Seeded {} genesis validator(s) from {} (digest {})", seeded,
						GenesisValidatorSeeds.PROPERTY, GenesisValidatorSeeds.configuredDigest());
			}
			// Finding 2 (latest review): a fresh PoS chain with no seed and no
			// stake has no elected proposer for its first beacon, and the first
			// beacon is what confirms the first STAKE blocks. Fail at startup
			// with an explicit configuration error instead of producing a meshed
			// chain that can never leave genesis. This is chain-neutral: an L1
			// genesis bootstrap only funds the stake outputs, it does not create
			// validators, so ORDER/SOCIAL/PAYMENT need the same list. The Test
			// net is enforced as well; only the Maven test configuration may
			// opt out (see GenesisValidatorSeeds.OPTIONAL_TESTNET_PROPERTY).
			GenesisValidatorSeeds.requireForFreshChain(params, getAllStakeDeposits());

		} catch (VerificationException e) {
			throw new RuntimeException(e); // Cannot happen.
		}
	}

	private void saveNewStore(Block b) throws BlockStoreException {
		put(b);

		updateBlockEvaluationChainlength(b.getHash(), 0);

		updateBlockEvaluationSolid(b.getHash(), 2);
		updateBlockEvaluationConfirmed(b.getHash(), true);

	}

	public void saveGenesisTransactionOutput(Block block) throws BlockStoreException {

		for (TransactionOutput out : block.getTransactions().get(0).getOutputs()) {
			// For each output, add it to the set of unspent outputs so
			// it can be consumed
			// in future.
			Script script = new Script(out.getScriptBytes());
			int minsignnumber = 1;
			if (script.isSentToMultiSig()) {
				minsignnumber = script.getNumberOfSignaturesRequiredToSpend();
			}

			String address;
			try {
				address = script.getToAddress(params, true).toString();
			} catch (RuntimeException notPayToAddress) {
				// Production genesis distributions can be M-of-N multisig or
				// other non-pay-to-address scripts; such an output is still a
				// valid UTXO row and must not fail store creation.
				address = "";
			}
			UTXO newOut = new UTXO(block.getTransactions().get(0).getHash(), out.getIndex(), out.getValue(), true,
					script, address, block.getHash(), "",
					block.getTransactions().get(0).getMemo(), Utils.HEX.encode(out.getValue().getTokenid()), false,
					true, false, minsignnumber, 0, block.getTimeSeconds(), null);
			List<UTXO> a = new ArrayList<>();
			a.add(newOut);
			addUnspentTransactionOutput(a);
			if (script.isSentToMultiSig()) {

				for (PQKey ecKey : script.getPubKeys()) {
					String toaddress = ecKey.toAddress(params).toBase58();
					OutputsMulti outputsMulti = new OutputsMulti(newOut.getTxHash(), toaddress, newOut.getIndex());
					this.insertOutputsMulti(outputsMulti);
				}
			}

		}
	}

	/** Pruned rows keep their metadata but carry zero-length block bytes. */
	protected static boolean isPrunedBytes(byte[] raw) {
		return raw == null || raw.length == 0;
	}

	/** The block in the result set's {@code block} column, or null when pruned. */
	protected Block parseStoredBlock(ResultSet rs) throws SQLException, IOException {
		byte[] raw = rs.getBytes("block");
		return isPrunedBytes(raw) ? null : params.getDefaultSerializer().makeZippedBlock(raw);
	}

	protected void putUpdateStoredBlock(Block block, BlockEvaluation blockEvaluation) throws SQLException {
		try {
			PreparedStatement s = getConnection().prepareStatement(INSERT_BLOCKS_SQL);
			s.setBytes(1, block.getHash().getBytes());
			s.setLong(2, block.getHeight());
			byte[] rawBlock = block.unsafeBitcoinSerialize();
			s.setBytes(3, rawBlock);

			s.setBytes(4, block.getPrevBlockHash().getBytes());
			s.setBytes(5, block.getPrevBranchBlockHash().getBytes());
			s.setString(6, block.getBlockType().name());

			int j = 1;
			s.setLong(j + 6, blockEvaluation.getChainlength());
			s.setLong(j + 7, blockEvaluation.getChainlengthLastUpdateTime());
			s.setLong(j + 8, blockEvaluation.getInsertTime());
			s.setLong(j + 9, blockEvaluation.getSolid());
			s.setBoolean(j + 10, blockEvaluation.isConfirmed());
			s.setLong(j + 11, headerSlotOf(block));

			s.executeUpdate();
			s.close();
		} catch (SQLException e) {
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw e;
		}
	}

	/**
	 * Retained header slot for {@code blocks.slot} (R4/R27). A BEACON block
	 * stores the signed SlotData slot (must be {@code >= 0}); every other
	 * block type stores exactly {@code -1} and its body is never read. A
	 * missing or unparseable BEACON slot also stores {@code -1}, which the
	 * selector/root treats as missing state (defer), never as a valid slot.
	 */
	protected static long headerSlotOf(Block block) {
		if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return -1L;
		}
		try {
			long slot = SlotDataCodec.slotOf(block);
			return slot >= 0 ? slot : -1L;
		} catch (Exception unparseableOrMissing) {
			return -1L;
		}
	}

	/** Convert a blocktype DB string value to ordinal. */
	protected static int blockTypeFromDB(ResultSet rs) throws SQLException {
		String bt = rs.getString("blocktype");
		if (bt == null) return 0;
		return net.bigtai.core.BlockType.valueOf(bt).ordinal();
	}

	/** Thread-local flag to skip cache operations (put/evict) during batch.
	 *  Batch blocks are transient mempool dumps — caching is unnecessary. */
	private static final ThreadLocal<Boolean> SKIP_CACHE = ThreadLocal.withInitial(() -> false);

	public static AutoCloseable skipCacheForBatch() {
		SKIP_CACHE.set(true);
		return () -> SKIP_CACHE.remove();
	}

	public static boolean isCacheSkipped() {
		return SKIP_CACHE.get();
	}

	/** Thread-local flag to use PostgreSQL COPY instead of batch INSERT
	 *  for UTXO bulk loading.  COPY streams raw data directly to PG
	 *  without SQL parsing, 2-5x faster for large batches. */
	private static final ThreadLocal<Boolean> USE_PG_COPY = ThreadLocal.withInitial(() -> false);

	public static AutoCloseable usePgCopyForBatch() {
		USE_PG_COPY.set(true);
		return () -> USE_PG_COPY.remove();
	}

	public void put(Block block) throws BlockStoreException {
		try {
			BlockEvaluation blockEval = BlockEvaluation.buildInitial(block);
			putUpdateStoredBlock(block, blockEval);
			net.bigtai.server.service.BranchFacts.recordActionFact(block, this, params);
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
				net.bigtai.server.service.BranchFacts.recordRawBeaconFactPublic(block, this, params);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public Block get(Sha256Hash hash) throws BlockStoreException {
		// log.info("find block hexStr : " + hash.toString());
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_BLOCKS_SQL)) {
			s.setBytes(1, hash.getBytes());
			ResultSet results = s.executeQuery();
			if (!results.next()) {
				return null;
			}
			return parseStoredBlock(results);

		} catch (Exception e) {
			throw new BlockStoreException(e);
		}

	}

	/** R4/R27: retained {@code blocks.slot} header value, independent of a pruned body. */
	@Override
	public long getBlockSlot(Sha256Hash hash) throws BlockStoreException {
		if (hash == null) {
			return -1L;
		}
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT slot FROM blocks WHERE hash = ?")) {
			s.setBytes(1, hash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				if (!rs.next()) {
					return -1L;
				}
				long slot = rs.getLong(1);
				return slot >= 0 ? slot : -1L;
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public byte[] getByte(Sha256Hash hash) throws BlockStoreException {

		// log.info("find block hexStr : " + hash.toString());
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_BLOCKS_SQL)) {
			s.setBytes(1, hash.getBytes());
			ResultSet results = s.executeQuery();
			if (!results.next()) {
				return null;
			}
			byte[] raw = results.getBytes(2);
			return isPrunedBytes(raw) ? null : raw;

		} catch (Exception e) {
			throw new BlockStoreException(e);
		}

	}

	/** CX-4 (2026-12-17 review): hard cap on one range-sync response. */
	public static final long MAX_CHAINLENGTH_RANGE = 2000L;
	/** 2026-12-21 item 14: byte budget for one paged response. */
	public static final long MAX_PAGE_BYTES = 32L * 1024L * 1024L;

	/** 2026-12-20 item 17: paged form of the height-window query. */
	private static final String SELECT_BLOCKS_CHAINLENGTH_PAGED_SQL = "SELECT block, height FROM blocks WHERE "
			+ "(height > ? OR (height = ? AND hash > ?)) "
			+ "AND height >= (SELECT min(height) FROM blocks WHERE chainlength >= ? AND chainlength <= ?)"
			+ " AND height <= (SELECT max(height) FROM blocks WHERE chainlength >= ? AND chainlength <= ?)"
			+ " ORDER BY height ASC, hash ASC LIMIT ?";

	@Override
	public List<byte[]> blocksFromChainLength(long start, long end, long afterHeight, byte[] afterHash,
			int limit) throws BlockStoreException {
		if (start < 0 || end < start) {
			throw new BlockStoreException(new IllegalArgumentException(
					"invalid chainlength range " + start + ".." + end));
		}
		// 2026-12-21 review item 13: the paged form is a public endpoint. Clamp
		// the caller's range and limit exactly like the unpaged form; otherwise
		// one request (start=0, huge end, limit=MAX_INT) loads the chain.
		if (end - start > MAX_CHAINLENGTH_RANGE) {
			throw new net.bigtai.exception.DensePageException(
					"chainlength range " + start + ".." + end + " exceeds " + MAX_CHAINLENGTH_RANGE);
		}
		if (limit <= 0) {
			throw new BlockStoreException(new IllegalArgumentException("invalid page limit " + limit));
		}
		limit = (int) Math.min((long) limit, MAX_CHAINLENGTH_RANGE);
		List<byte[]> re = new ArrayList<>();
		long pageBytes = 0;
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_BLOCKS_CHAINLENGTH_PAGED_SQL)) {
			s.setLong(1, afterHeight);
			s.setLong(2, afterHeight);
			s.setBytes(3, afterHash == null ? new byte[0] : afterHash);
			s.setLong(4, start);
			s.setLong(5, end);
			s.setLong(6, start);
			s.setLong(7, end);
			s.setInt(8, limit);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				byte[] raw = results.getBytes("block");
				if (isPrunedBytes(raw)) {
					continue;
				}
				// 2026-12-21 review item 14: a page of 2000 large blocks can
				// exceed the client's response cap. Cap the BYTES too; the client
				// keeps paging on the cursor until the window is exhausted.
				if (!re.isEmpty() && pageBytes + raw.length > MAX_PAGE_BYTES) {
					break;
				}
				re.add(raw);
				pageBytes += raw.length;
			}
			return re;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public List<byte[]> blocksFromChainLength(long start, long end) throws BlockStoreException {
		// CX-4: a public endpoint must not dump an arbitrary range. Reject a
		// malformed or oversized request instead of streaming the chain (or
		// returning a silent partial result).
		if (start < 0 || end < start) {
			throw new BlockStoreException(new IllegalArgumentException(
					"invalid chainlength range " + start + ".." + end));
		}
		if (end - start > MAX_CHAINLENGTH_RANGE) {
			throw new net.bigtai.exception.DensePageException(
					"chainlength range " + start + ".." + end + " exceeds " + MAX_CHAINLENGTH_RANGE);
		}
		List<byte[]> re = new ArrayList<>();
		long pageBytes = 0L;
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_BLOCKS_CHAINLENGTH_SQL)) {
			s.setLong(1, start);
			s.setLong(2, end);
			s.setLong(3, start);
			s.setLong(4, end);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				byte[] raw = results.getBytes("block");
				if (!isPrunedBytes(raw)) {
					pageBytes += raw.length;
					if (pageBytes > MAX_PAGE_BYTES) {
						throw new net.bigtai.exception.DensePageException(
								"chainlength page exceeds the byte budget");
					}
					re.add(raw);
				}
				if (re.size() > MAX_CHAINLENGTH_RANGE) {
					throw new net.bigtai.exception.DensePageException(
							"chainlength range " + start + ".." + end + " returned too many blocks");
				}
			}
			return re;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public List<byte[]> blocksFromNonChainHeigth(long heigth) throws BlockStoreException {
		return blocksFromNonChainHeigth(heigth, Long.MAX_VALUE, Integer.MAX_VALUE);
	}

	@Override
	public List<byte[]> blocksFromNonChainHeigth(long heigth, long maxHeight, int limit)
			throws BlockStoreException {
		long initialAfter = heigth == Long.MIN_VALUE ? Long.MIN_VALUE : heigth - 1L;
		return blocksFromNonChainHeigth(heigth, maxHeight, initialAfter, null, limit);
	}

	@Override
	public List<byte[]> blocksFromNonChainHeigth(long minHeight, long maxHeight, long afterHeight,
			byte[] afterHash, int limit) throws BlockStoreException {
		// Bulk repair for a lagging node: serve every non-beacon block above
		// its cutoff, CONNECTED or not. The previous chainlength = -1 filter
		// made this endpoint useless on healthy peers (they have no unconnected
		// blocks left), so a node behind the mesh could never pull the
		// referenced transfer blocks its queued beacons depend on. Paged so a
		// full catch-up never overflows JSON string limits in one response.
		if (maxHeight < minHeight) {
			return new ArrayList<>();
		}
		if (limit <= 0) {
			throw new net.bigtai.exception.BlockStoreException(
					new IllegalArgumentException("invalid page limit " + limit));
		}
		limit = Math.min(limit, (int) MAX_CHAINLENGTH_RANGE);
		List<byte[]> re = new ArrayList<>();
		long pageBytes = 0L;
		long cursorHeight = afterHeight;
		byte[] cursorHash = afterHash;
		// A page can consist solely of pruned rows (the SQL LIMIT counts them).
		// Advance internally a bounded number of times so a pruned page is not
		// mistaken for the end of the sweep.
		for (int attempt = 0; attempt < 64; attempt++) {
			boolean sawRow = false;
			long lastSeenHeight = Long.MIN_VALUE;
			byte[] lastSeenHash = null;
			boolean hashCursor = cursorHash != null && cursorHash.length > 0;
			String sql = hashCursor ? SELECT_NONCHAIN_BLOCKS_PAGED_SQL
					: SELECT_NONCHAIN_BLOCKS_PAGED_HEIGHT_SQL;
			try {
				Connection connection = getConnection();
				if (connection == null) {
					throw new net.bigtai.exception.BlockStoreException(
							"store connection is not available");
				}
				try (PreparedStatement s = connection.prepareStatement(sql)) {
					s.setLong(1, minHeight);
					s.setLong(2, maxHeight);
					s.setLong(3, cursorHeight);
					if (hashCursor) {
						s.setLong(4, cursorHeight);
						s.setBytes(5, cursorHash);
						s.setInt(6, limit);
					} else {
						s.setInt(4, limit);
					}
					ResultSet results = s.executeQuery();
					while (results.next()) {
						sawRow = true;
						lastSeenHeight = results.getLong("height");
						lastSeenHash = results.getBytes("hash");
						byte[] raw = results.getBytes("block");
						if (isPrunedBytes(raw)) {
							continue;
						}
						if (!re.isEmpty() && pageBytes + raw.length > MAX_PAGE_BYTES) {
							return re;
						}
						re.add(raw);
						pageBytes += raw.length;
						if (raw.length >= MAX_PAGE_BYTES) {
							return re;
						}
					}
				}
			} catch (net.bigtai.exception.BlockStoreException ex) {
				throw ex;
			} catch (Exception ex) {
				throw new net.bigtai.exception.BlockStoreException(ex);
			}
			if (!re.isEmpty() || !sawRow) {
				return re;
			}
			// Every row in this page was pruned; continue after the last row.
			if (lastSeenHeight == cursorHeight && lastSeenHash != null
					&& cursorHash != null
					&& java.util.Arrays.compareUnsigned(lastSeenHash, cursorHash) <= 0) {
				return re;
			}
			cursorHeight = lastSeenHeight;
			cursorHash = lastSeenHash;
		}
		return re;
	}

	@Override
	public List<Sha256Hash> hashesFromNonChainHeigth(long heigth) throws BlockStoreException {
		List<Sha256Hash> re = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_HASHES_FROM_AND_NOT_CHAINLENGTH_SQL)) {
			s.setLong(1, heigth);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				re.add(Sha256Hash.wrap(results.getBytes("hash")));
			}
			return re;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public List<Sha256Hash> invalidNonChainHashes(long cutoffHeight, int limit) throws BlockStoreException {
		List<Sha256Hash> re = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_INVALID_NONCHAIN_HASHES_SQL)) {
			s.setLong(1, cutoffHeight);
			s.setInt(2, limit);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				re.add(Sha256Hash.wrap(results.getBytes("hash")));
			}
			return re;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public List<Sha256Hash> deferredNonChainHashes(long cutoffHeight, int limit) throws BlockStoreException {
		List<Sha256Hash> re = new ArrayList<>();
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_DEFERRED_NONCHAIN_HASHES_SQL)) {
			s.setLong(1, cutoffHeight);
			s.setInt(2, limit);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				re.add(Sha256Hash.wrap(results.getBytes("hash")));
			}
			return re;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	private boolean verifyHeader(Block block) {
		try {
			block.verifyHeader();
			return true;
		} catch (VerificationException e) {
			return false;
		}
	}

	@Override
	public List<BlockWrap> getNotInvalidApproverBlocks(Sha256Hash hash) throws BlockStoreException {
		List<BlockWrap> storedBlocks = new ArrayList<>();

		try (PreparedStatement s = getConnection().prepareStatement(SELECT_NOT_INVALID_APPROVER_BLOCKS_SQL)) {
			s.setBytes(1, hash.getBytes());
			s.setBytes(2, hash.getBytes());
			ResultSet resultSet = s.executeQuery();
			while (resultSet.next()) {
				BlockEvaluation blockEvaluation = setBlockEvaluationNumber(resultSet);
				Block block = parseStoredBlock(resultSet);
				if (block != null && verifyHeader(block)) {
					storedBlocks.add(new BlockWrap(block, blockEvaluation, params));
				}
			}
			return storedBlocks;
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Sha256Hash> getApproverBlockHashes(Sha256Hash hash) throws BlockStoreException {
		List<Sha256Hash> storedBlockHash = new ArrayList<>();

		try (PreparedStatement s = getConnection().prepareStatement(SELECT_APPROVER_HASHES_SQL)) {
			s.setBytes(1, hash.getBytes());
			s.setBytes(2, hash.getBytes());
			ResultSet results = s.executeQuery();
			while (results.next()) {
				storedBlockHash.add(Sha256Hash.wrap(results.getBytes(1)));
			}
			return storedBlockHash;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public boolean getOutputConfirmation(Sha256Hash blockHash, Sha256Hash hash, long index) throws BlockStoreException {

		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT  confirmed " + "FROM blocks WHERE hash = ? ")) {
			s.setBytes(1, blockHash.getBytes());
			ResultSet results = s.executeQuery();
			if (!results.next()) {
				return false;
			}
			return results.getBoolean("confirmed");

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public boolean isBlockConfirmed(Sha256Hash blockHash) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT confirmed " + "FROM blocks WHERE hash = ? ")) {
			s.setBytes(1, blockHash.getBytes());
			ResultSet results = s.executeQuery();
			return results.next() && results.getBoolean("confirmed");
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public long countSpentOutputs(Sha256Hash txHash) throws BlockStoreException {
		try (PreparedStatement s = getConnection()
				.prepareStatement("SELECT count(*) FROM outputs WHERE hash = ? AND spent = true")) {
			s.setBytes(1, txHash.getBytes());
			ResultSet results = s.executeQuery();
			results.next();
			return results.getLong(1);
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public Sha256Hash getConfirmedBlockForTransaction(Sha256Hash txHash) throws BlockStoreException {
		// The same transaction can be included in several blocks (a
		// double-batched twin). The outputs rows for the tx carry their
		// containing block hash; join with blocks.confirmed to find the block
		// that actually confirmed the transaction.
		try (PreparedStatement s = getConnection().prepareStatement(
				"SELECT o.blockhash FROM outputs o JOIN blocks b ON b.hash = o.blockhash "
						+ "WHERE o.hash = ? AND b.confirmed = true LIMIT 1")) {
			s.setBytes(1, txHash.getBytes());
			try (ResultSet results = s.executeQuery()) {
				if (results.next()) {
					return Sha256Hash.wrap(results.getBytes(1));
				}
			}
			return null;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public SpentBlockData getTransactionSpentBlock(Sha256Hash blockHash, Sha256Hash hash, long index)
			throws BlockStoreException {

		try (PreparedStatement s = getConnection().prepareStatement(SELECT_OUTPUTS_SPENTBLOCK_SQL)) {
			s.setBytes(1, hash.getBytes());
			// index is actually an unsigned int
			s.setLong(2, index);
			s.setBytes(3, blockHash.getBytes());
			ResultSet results = s.executeQuery();
			if (results.next()) {
				return setSpentBlock(blockHash, results);
			}
			return null;

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public UTXO getTransactionOutput(Sha256Hash blockHash, Sha256Hash hash, long index) throws BlockStoreException {

		try (PreparedStatement s = getConnection().prepareStatement(SELECT_OUTPUTS_SQL)) {
			s.setBytes(1, hash.getBytes());
			s.setLong(2, index);
			s.setBytes(3, blockHash.getBytes());
			ResultSet results = s.executeQuery();
			if (!results.next()) {
				return null;
			}
			return setUTXO(hash, index, results);

		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public Map<Long, UTXO> getTransactionOutputs(Sha256Hash blockHash, Sha256Hash hash, Collection<Long> indices)
			throws BlockStoreException {
		Map<Long, UTXO> result = new HashMap<>();
		if (indices.isEmpty()) return result;
		StringBuilder sql = new StringBuilder(
				"SELECT outputindex, coinvalue, scriptbytes, coinbase, toaddress, addresstargetable, blockhash, tokenid, fromaddress, memo, spent, " + OUTPUTS_CONFIRMED + " AS confirmed, spendpending, spendpendingtime, minimumsign, time, spenderblockhash FROM outputs WHERE hash = ? AND blockhash = ? AND outputindex IN (");
		Iterator<Long> iter = indices.iterator();
		while (iter.hasNext()) {
			iter.next();
			sql.append("?");
			if (iter.hasNext()) sql.append(",");
		}
		sql.append(")");
		try (PreparedStatement s = getConnection().prepareStatement(sql.toString())) {
			int param = 1;
			s.setBytes(param++, hash.getBytes());
			s.setBytes(param++, blockHash.getBytes());
			for (long idx : indices) {
				s.setLong(param++, idx);
			}
			ResultSet rs = s.executeQuery();
			while (rs.next()) {
				long idx = rs.getLong("outputindex");
				result.put(idx, setUTXO(hash, idx, rs));
			}
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
		return result;
	}

	@Override
	public Map<TransactionOutPoint, UTXO> getTransactionOutputs(Collection<TransactionOutPoint> outpoints)
			throws BlockStoreException {
		Map<TransactionOutPoint, UTXO> result = new HashMap<>();
		if (outpoints.isEmpty())
			return result;
		// De-duplicate: the same outpoint may be spent by several blocks.
		LinkedHashSet<TransactionOutPoint> distinct = new LinkedHashSet<>(outpoints);
		// Chunk to stay far below PostgreSQL's 65,535-parameter limit: 3 params
		// per outpoint -> 1500 outpoints per chunk.
		List<TransactionOutPoint> chunk = new ArrayList<>(BATCH_CHUNK_SIZE);
		for (TransactionOutPoint op : distinct) {
			chunk.add(op);
			if (chunk.size() == BATCH_CHUNK_SIZE) {
				batchGetTransactionOutputs(chunk, result);
				chunk = new ArrayList<>(BATCH_CHUNK_SIZE);
			}
		}
		if (!chunk.isEmpty()) {
			batchGetTransactionOutputs(chunk, result);
		}
		return result;
	}

	@Override
	public Map<TransactionOutPoint, OutputSpentStatus> getOutputSpentStatus(Collection<TransactionOutPoint> outpoints)
			throws BlockStoreException {
		Map<TransactionOutPoint, OutputSpentStatus> result = new HashMap<>();
		if (outpoints.isEmpty()) {
			return result;
		}
		LinkedHashSet<TransactionOutPoint> distinct = new LinkedHashSet<>(outpoints);
		List<TransactionOutPoint> chunk = new ArrayList<>(BATCH_CHUNK_SIZE);
		for (TransactionOutPoint op : distinct) {
			chunk.add(op);
			if (chunk.size() == BATCH_CHUNK_SIZE) {
				batchGetOutputSpentStatus(chunk, result);
				chunk = new ArrayList<>(BATCH_CHUNK_SIZE);
			}
		}
		if (!chunk.isEmpty()) {
			batchGetOutputSpentStatus(chunk, result);
		}
		return result;
	}

	private void batchGetOutputSpentStatus(List<TransactionOutPoint> distinct,
			Map<TransactionOutPoint, OutputSpentStatus> result) throws BlockStoreException {
		Map<String, TransactionOutPoint> byKey = new HashMap<>();
		int n = distinct.size();
		String[] txHex = new String[n];
		Object[] idxArr = new Object[n];
		String[] blkHex = new String[n];
		int i = 0;
		for (TransactionOutPoint op : distinct) {
			byKey.put(outpointKey(op), op);
			txHex[i] = Utils.HEX.encode(op.getTxHash().getBytes());
			idxArr[i] = op.getIndex();
			blkHex[i] = Utils.HEX.encode(op.getBlockHash().getBytes());
			i++;
		}
		// Outpoint probe via unnest-array join. A row-value "(a,b,c) IN ((..),..)"
		// with thousands of tuples costs the planner ~600ms per statement even
		// on an idle database (planning dominates); the array join plans in ms
		// and executes ~10x faster overall.
		String sql = "SELECT o.hash AS hash, o.outputindex AS outputindex, o.blockhash AS blockhash, "
				+ "o.spent AS spent, b.confirmed AS confirmed, b.chainlength AS sourcechainlength, "
				+ "o.spenderblockhash AS spenderblockhash "
				+ "FROM outputs o JOIN (SELECT decode(t.h,'hex') h, t.i i, decode(t.b,'hex') b "
				+ "FROM unnest(?::text[], ?::bigint[], ?::text[]) AS t(h,i,b)) u "
				+ "ON o.hash=u.h AND o.outputindex=u.i AND o.blockhash=u.b "
				+ "LEFT JOIN blocks b ON b.hash=o.blockhash";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setArray(1, getConnection().createArrayOf("text", txHex));
			s.setArray(2, getConnection().createArrayOf("bigint", idxArr));
			s.setArray(3, getConnection().createArrayOf("text", blkHex));
			long execStart = System.currentTimeMillis();
			ResultSet rs = s.executeQuery();
			int rows = 0;
			while (rs.next()) {
				rows++;
				long idx = rs.getLong("outputindex");
				Sha256Hash blockHash = Sha256Hash.wrap(rs.getBytes("blockhash"));
				Sha256Hash txHash = Sha256Hash.wrap(rs.getBytes("hash"));
				TransactionOutPoint op = byKey.get(outpointKey(txHash, blockHash, idx));
				if (op != null) {
					Sha256Hash spender = rs.getBytes("spenderblockhash") == null ? null
							: Sha256Hash.wrap(rs.getBytes("spenderblockhash"));
					// No blocks row (foreign/not yet synced source): keep the
					// strict sentinel so the caller fails closed (M7/H7).
					long sourceChainlength = -2;
					if (rs.getObject("sourcechainlength") != null) {
						sourceChainlength = rs.getLong("sourcechainlength");
					}
					result.put(op, new OutputSpentStatus(rs.getBoolean("confirmed"), spender, sourceChainlength));
				}
			}
			long ms = System.currentTimeMillis() - execStart;
			if (ms > 500 || n >= 1000) {
				log.info("batchGetOutputSpentStatus: n={} rows={} execute={}ms", n, rows, ms);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	private void batchGetTransactionOutputs(List<TransactionOutPoint> distinct, Map<TransactionOutPoint, UTXO> result)
			throws BlockStoreException {
		Map<String, TransactionOutPoint> byKey = new HashMap<>();
		int n = distinct.size();
		String[] txHex = new String[n];
		Object[] idxArr = new Object[n];
		String[] blkHex = new String[n];
		int i = 0;
		for (TransactionOutPoint op : distinct) {
			byKey.put(outpointKey(op), op);
			txHex[i] = Utils.HEX.encode(op.getTxHash().getBytes());
			idxArr[i] = op.getIndex();
			blkHex[i] = Utils.HEX.encode(op.getBlockHash().getBytes());
			i++;
		}
		// unnest-array join — see batchGetOutputSpentStatus for why not row-value IN.
		String sql = "SELECT o.hash AS hash, o.outputindex AS outputindex, coinvalue, scriptbytes, coinbase, "
				+ "o.toaddress AS toaddress, addresstargetable, o.blockhash AS blockhash, tokenid, fromaddress, memo, spent, "
				+ "b.confirmed AS confirmed, spendpending, spendpendingtime, minimumsign, time, spenderblockhash, NULL as multitoaddress "
				+ "FROM outputs o JOIN (SELECT decode(t.h,'hex') h, t.i i, decode(t.b,'hex') b "
				+ "FROM unnest(?::text[], ?::bigint[], ?::text[]) AS t(h,i,b)) u "
				+ "ON o.hash=u.h AND o.outputindex=u.i AND o.blockhash=u.b "
				+ "LEFT JOIN blocks b ON b.hash=o.blockhash";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setArray(1, getConnection().createArrayOf("text", txHex));
			s.setArray(2, getConnection().createArrayOf("bigint", idxArr));
			s.setArray(3, getConnection().createArrayOf("text", blkHex));
			ResultSet rs = s.executeQuery();
			while (rs.next()) {
				long idx = rs.getLong("outputindex");
				Sha256Hash blockHash = Sha256Hash.wrap(rs.getBytes("blockhash"));
				Sha256Hash txHash = Sha256Hash.wrap(rs.getBytes("hash"));
				TransactionOutPoint op = byKey.get(outpointKey(txHash, blockHash, idx));
				if (op != null) {
					result.put(op, setUTXO(txHash, idx, rs));
				}
			}
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	private static String outpointKey(TransactionOutPoint op) {
		return outpointKey(op.getTxHash(), op.getBlockHash(), op.getIndex());
	}

	private static String outpointKey(Sha256Hash txHash, Sha256Hash blockHash, long index) {
		return Utils.HEX.encode(txHash.getBytes()) + ":" + Utils.HEX.encode(blockHash.getBytes()) + ":" + index;
	}

	protected SpentBlockData setSpentBlock(Sha256Hash blockHash, ResultSet results) throws SQLException {

		boolean spent = results.getBoolean("spent");
		Sha256Hash spenderblockhash = Sha256Hash.wrap(results.getBytes("spenderblockhash"));
		boolean confirmed = results.getBoolean("confirmed");

		return new SpentBlockData(blockHash, spent, confirmed, spenderblockhash);
	}

	private UTXO setUTXO(Sha256Hash hash, long index, ResultSet results) throws SQLException {
		return setUTXO(hash, index, results, true);
	}

	/**
	 * @param withMultiAddress when false the result set has no
	 *        {@code multitoaddress} column (lean no-join queries); a
	 *        {@code minimumsign > 1} output keeps its raw toaddress and callers
	 *        needing the multisig display address must use the
	 *        {@code ...WithMultiSig} queries.
	 */
	private UTXO setUTXO(Sha256Hash hash, long index, ResultSet results, boolean withMultiAddress) throws SQLException {
		// Parse it.
		Coin coinvalue = new Coin(new BigInteger(results.getBytes("coinvalue")), results.getString("tokenid"));
		byte[] scriptBytes = results.getBytes("scriptbytes");
		boolean coinbase = results.getBoolean("coinbase");
		String address = results.getString("toaddress");
		Sha256Hash blockhash = Sha256Hash.wrap(results.getBytes("blockhash"));

		String fromaddress = results.getString("fromaddress");
		String memo = results.getString("memo");
		boolean spent = results.getBoolean("spent");

		Sha256Hash spenderblockhash = Sha256Hash.wrap(results.getBytes("spenderblockhash"));
		boolean confirmed = results.getBoolean("confirmed");
		boolean spendPending = results.getBoolean("spendpending");
		long spendPendingTime = results.getLong("spendpendingtime");
		String tokenid = results.getString("tokenid");
		long minimumsign = results.getLong("minimumsign");
		long time = results.getLong("time");
		if (withMultiAddress && minimumsign > 1) {
			address = results.getString("multitoaddress");
		}
		return new UTXO(hash, index, coinvalue, coinbase, new Script(scriptBytes), address, blockhash, fromaddress,
				memo, tokenid, spent, confirmed, spendPending, minimumsign, spendPendingTime, time, spenderblockhash);
	}

	@Override
	public void addUnspentTransactionOutput(List<UTXO> utxos) throws BlockStoreException {
		// A block's outputs get connected more than once over a node's life: a
		// beacon solidifies at solid=1 first and re-runs the whole Success body
		// for solid=2, a TRANSFER solidified as MissingCalculation is re-connected
		// by the confirming beacon, forks unconfirm/re-confirm, and batch
		// re-ingest replays blocks. (hash, outputindex, blockhash) identifies
		// exactly one row, so skip what is already indexed rather than appending
		// another copy — every balance/spend-candidate query sums the copies.
		List<UTXO> pending = filterAlreadyIndexed(utxos);
		if (pending.isEmpty()) {
			return;
		}
		if (USE_PG_COPY.get() && conn instanceof PGConnection) {
			try {
				addUnspentTransactionOutputCopy(pending);
				return;
			} catch (BlockStoreException e) {
				// Lost a race with a concurrent connect of the same block: COPY
				// aborts the whole statement on a unique violation, so re-filter
				// and retry the remainder through the conflict-tolerant batch.
				pending = filterAlreadyIndexed(pending);
				if (pending.isEmpty()) {
					return;
				}
			}
		}
		addUnspentTransactionOutputBatch(pending);
	}

	/**
	 * Drops outpoints that already have a row in {@code outputs}, plus repeats
	 * inside {@code utxos} itself (first occurrence wins, order preserved).
	 * Grouped by blockhash so the lookup rides outputs_hash_blockhash_idx, and
	 * chunked so a 2k-tx batch block never builds one unbounded IN list.
	 */
	private List<UTXO> filterAlreadyIndexed(List<UTXO> utxos) throws BlockStoreException {
		if (utxos.isEmpty()) {
			return utxos;
		}
		Map<Sha256Hash, List<UTXO>> byBlock = new HashMap<>();
		for (UTXO out : utxos) {
			if (out.getBlockHash() == null) {
				continue;
			}
			byBlock.computeIfAbsent(out.getBlockHash(), k -> new ArrayList<>()).add(out);
		}
		Set<String> existing = new HashSet<>();
		try {
			for (Map.Entry<Sha256Hash, List<UTXO>> entry : byBlock.entrySet()) {
				Set<Sha256Hash> txHashes = new LinkedHashSet<>();
				for (UTXO out : entry.getValue()) {
					txHashes.add(out.getTxHash());
				}
				List<Sha256Hash> chunk = new ArrayList<>(512);
				for (Sha256Hash txHash : txHashes) {
					chunk.add(txHash);
					if (chunk.size() >= 512) {
						loadIndexedOutpoints(entry.getKey(), chunk, existing);
						chunk.clear();
					}
				}
				if (!chunk.isEmpty()) {
					loadIndexedOutpoints(entry.getKey(), chunk, existing);
				}
			}
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
		List<UTXO> pending = new ArrayList<>(utxos.size());
		Set<String> seen = new HashSet<>();
		for (UTXO out : utxos) {
			// blockhash is NOT NULL in the table, so a null one cannot match an
			// existing row (and the insert itself will reject it); keep the
			// in-batch dedupe only.
			String key = out.getBlockHash() == null
					? "noblock:" + Utils.HEX.encode(out.getTxHash().getBytes()) + ":" + out.getIndex()
					: outpointKey(out.getTxHash(), out.getBlockHash(), out.getIndex());
			if (existing.contains(key) || !seen.add(key)) {
				continue;
			}
			pending.add(out);
		}
		return pending;
	}

	private void loadIndexedOutpoints(Sha256Hash blockHash, List<Sha256Hash> txHashes, Set<String> existing)
			throws SQLException {
		StringBuilder sql = new StringBuilder("SELECT hash, outputindex FROM outputs WHERE blockhash = ? AND hash IN (?");
		for (int i = 1; i < txHashes.size(); i++) {
			sql.append(",?");
		}
		sql.append(')');
		try (PreparedStatement s = getConnection().prepareStatement(sql.toString())) {
			s.setBytes(1, blockHash.getBytes());
			int idx = 2;
			for (Sha256Hash txHash : txHashes) {
				s.setBytes(idx++, txHash.getBytes());
			}
			try (ResultSet results = s.executeQuery()) {
				while (results.next()) {
					existing.add(
							outpointKey(Sha256Hash.wrap(results.getBytes("hash")), blockHash, results.getLong("outputindex")));
				}
			}
		}
	}

	private void addUnspentTransactionOutputBatch(List<UTXO> utxos) throws BlockStoreException {
		PreparedStatement s = null;
		try {
			s = getConnection().prepareStatement(INSERT_OUTPUTS_SQL);
			for (UTXO out : utxos) {
				if (out.getValue().isPositive()) {
					s.setBytes(1, out.getTxHash().getBytes());
					s.setLong(2, out.getIndex());
					s.setBytes(3, out.getValue().getValue().toByteArray());
					s.setBytes(4, out.getScript().getProgram());
					s.setString(5, out.getAddress());
					s.setNull(6, java.sql.Types.BIGINT);
					s.setBoolean(7, out.isCoinbase());
					s.setBytes(8, out.getBlockHash() != null ? out.getBlockHash().getBytes() : null);
					s.setString(9, Utils.HEX.encode(out.getValue().getTokenid()));
					s.setString(10, out.getFromaddress());
					s.setString(11, out.getMemo());
					s.setBoolean(12, out.isSpent());
					s.setBoolean(13, out.isConfirmed());
					s.setBoolean(14, out.isSpendPending());
					s.setLong(15, out.getTime());
					s.setLong(16, out.getSpendPendingTime());
					s.setLong(17, out.getMinimumsign());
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
				}
			}
		}
	}

	/** COPY-based bulk load — streams UTXO rows directly to PostgreSQL
	 *  without SQL parsing overhead (~3-5x faster than batch INSERT). */
	private void addUnspentTransactionOutputCopy(List<UTXO> utxos) throws BlockStoreException {
		StringBuilder sb = new StringBuilder(65536);
		try {
			CopyManager cm = ((PGConnection) conn).getCopyAPI();
			CopyIn copyIn = cm.copyIn(
					"COPY outputs (hash, outputindex, coinvalue, scriptbytes, toaddress, addresstargetable,"
					+ " coinbase, blockhash, tokenid, fromaddress, memo, spent, confirmed, spendpending,"
					+ " time, spendpendingtime, minimumsign) FROM STDIN");
			for (UTXO out : utxos) {
				if (!out.getValue().isPositive()) continue;
				sb.setLength(0);
				copyHexBytes(sb, out.getTxHash().getBytes()); sb.append('\t');
				sb.append(out.getIndex()); sb.append('\t');
				copyHexBytes(sb, out.getValue().getValue().toByteArray()); sb.append('\t');
				copyHexBytes(sb, out.getScript().getProgram()); sb.append('\t');
				copyTextString(sb, out.getAddress()); sb.append('\t');
				sb.append("\\N"); sb.append('\t');  // addresstargetable — unused
				sb.append(out.isCoinbase() ? 't' : 'f'); sb.append('\t');
				if (out.getBlockHash() != null) {
					copyHexBytes(sb, out.getBlockHash().getBytes());
				}
				sb.append('\t');
				sb.append(Utils.HEX.encode(out.getValue().getTokenid())); sb.append('\t');
				copyTextString(sb, out.getFromaddress()); sb.append('\t');
				copyTextString(sb, out.getMemo()); sb.append('\t');
				sb.append(out.isSpent() ? 't' : 'f'); sb.append('\t');
				sb.append(out.isConfirmed() ? 't' : 'f'); sb.append('\t');
				sb.append(out.isSpendPending() ? 't' : 'f'); sb.append('\t');
				sb.append(out.getTime()); sb.append('\t');
				sb.append(out.getSpendPendingTime()); sb.append('\t');
				sb.append(out.getMinimumsign());
				sb.append('\n');
				copyIn.writeToCopy(sb.toString().getBytes(StandardCharsets.UTF_8),
						0, sb.length());
			}
			copyIn.endCopy();
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
	}

	/** Append a bytea value in PostgreSQL hex format (\x...) for COPY. */
	private static void copyHexBytes(StringBuilder sb, byte[] data) {
		sb.append("\\x");
		sb.append(Utils.HEX.encode(data));
	}

	/** Append a text value for COPY, escaping special characters and handling null. */
	private static void copyTextString(StringBuilder sb, String s) {
		if (s == null) {
			sb.append("\\N");
			return;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
			case '\\': sb.append("\\\\"); break;
			case '\t': sb.append("\\t"); break;
			case '\n': sb.append("\\n"); break;
			case '\r': sb.append("\\r"); break;
			default:   sb.append(c);
			}
		}
	}

	@Override
	public void beginDatabaseBatchWrite() throws BlockStoreException {

		try {
			getConnection().setAutoCommit(false);
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void boundChainWriteLockWait() throws BlockStoreException {
		// R4 (2026-12-05 review): a chain write must never wait forever for a
		// row lock while it holds the chain-state monitor. A bound turns a
		// lock-order inversion into the retryable 55P03/lock-timeout path
		// instead of a permanent hang. SET LOCAL scopes it to this batch, and
		// only chain-connect/reorg batches call it; other writers keep the
		// default unbounded wait (L0 deployment behaviour unchanged for them).
		try {
			if (getConnection().getAutoCommit()) {
				return; // no open batch: nothing to scope
			}
			long timeoutMs = Long.getLong("pos.db.lockTimeoutMs", 5_000L);
			try (Statement st = getConnection().createStatement()) {
				st.execute("SET LOCAL lock_timeout = " + Math.max(1L, timeoutMs));
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public boolean isDatabaseBatchWrite() throws BlockStoreException {
		try {
			return !getConnection().getAutoCommit();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void commitDatabaseBatchWrite() throws BlockStoreException {
		try {
			if (!getConnection().getAutoCommit())
				getConnection().commit();
			getConnection().setAutoCommit(true);
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void abortDatabaseBatchWrite() throws BlockStoreException {
		try {
			if (log.isDebugEnabled())
				log.debug("Rollback database batch write with connection: {}", getConnection().toString());

			if (!getConnection().getAutoCommit()) {
				getConnection().rollback();
				getConnection().setAutoCommit(true);
			} else {
				log.warn("Warning: Rollback attempt without transaction");
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void defaultDatabaseBatchWrite() throws BlockStoreException {
		try {
			if (!getConnection().getAutoCommit()) {
				// R1 (2026-12-17 review): this is the finally/error SAFETY NET,
				// not a success commit. Every success path calls
				// commitDatabaseBatchWrite() explicitly. An open transaction here
				// means a JVM Error skipped catch(Exception), so roll it back
				// instead of committing a half-switched reorg.
				getConnection().rollback();
				getConnection().setAutoCommit(true);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public NetworkParameters getParams() {
		return params;
	}

	/**
	 * Resets the store by deleting the contents of the tables and reinitialising
	 * them.
	 * 
	 * @throws BlockStoreException If the tables couldn't be cleared and
	 *                             initialised.
	 */
	public void resetStore() throws BlockStoreException {

		defaultDatabaseBatchWrite();
		try {
			deleteStore();
			createTables();
		} catch (SQLException | BlockStoreException ex) {
			log.warn("Warning: deleteStore", ex);
			throw new RuntimeException(ex);
		}
	}

	/**
	 * Deletes the store by deleting the tables within the database.
	 *
	 */
	public void deleteStore() {
		Statement s = null;
		try {
			s = getConnection().createStatement();
			for (String sql : getDropTablesSQL()) {
			//	log.info("drop table : {}", sql);
				s.addBatch(sql);
			}
			s.executeBatch();
			s.close();
		} catch (Exception e) {
			log.info("drop table : ", e);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}
	}

	@Override
	public List<UTXO> getOpenAllOutputs(String tokenid) throws UTXOProviderException {

		PreparedStatement s = null;
		List<UTXO> outputs = new ArrayList<>();
		try {

			// Must be sorted for hash checkpoint
			s = getConnection().prepareStatement(SELECT_ALL_OUTPUTS_TOKEN_SQL + " order by hash, outputindex ");
			s.setString(1, tokenid);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				outputs.add(
						setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"), results));
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}

	}

	@Override
	public List<UTXO> getOpenAllOutputs(String tokenid, int offset, int limit) throws UTXOProviderException {
		if (offset < 0 || limit <= 0) {
			return new ArrayList<>();
		}
		PreparedStatement s = null;
		List<UTXO> outputs = new ArrayList<>();
		try {
			// Must be sorted for hash checkpoint and stable paging.
			s = getConnection().prepareStatement(
					SELECT_ALL_OUTPUTS_TOKEN_SQL + " order by hash, outputindex limit ? offset ?");
			s.setString(1, tokenid);
			s.setInt(2, limit);
			s.setInt(3, offset);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				outputs.add(
						setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"), results));
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}
	}

	@Override
	public List<UTXO> getOutputsAsOf(String tokenid, long chainlength) throws UTXOProviderException {
		List<UTXO> outputs = new ArrayList<>();
		String sql = "SELECT outputs.hash, coinvalue, scriptbytes, outputs.outputindex, coinbase, "
				+ "outputs.toaddress, addresstargetable, blockhash, tokenid, fromaddress, memo, spent, "
				+ "outputs.confirmed AS confirmed, spendpending, spendpendingtime, minimumsign, time, spenderblockhash "
				+ "FROM outputs JOIN blocks b ON outputs.blockhash = b.hash "
				+ "LEFT JOIN blocks sb ON outputs.spenderblockhash = sb.hash "
				+ "WHERE outputs.tokenid = ? AND outputs.confirmed = true AND b.chainlength > 0 "
				+ "AND b.chainlength <= ? AND (outputs.spent = false OR (sb.hash IS NOT NULL AND sb.chainlength > ?)) "
				+ "ORDER BY outputs.hash, outputs.outputindex";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setString(1, tokenid);
			s.setLong(2, chainlength);
			s.setLong(3, chainlength);
			try (ResultSet results = s.executeQuery()) {
				while (results.next()) {
					outputs.add(setUTXO(Sha256Hash.wrap(results.getBytes("hash")),
							results.getLong("outputindex"), results));
				}
			}
			return outputs;
		} catch (SQLException e) {
			throw new UTXOProviderException(e);
		}
	}

	@Override
	public List<UTXO> getOpenTransactionOutputs(List<Address> addresses) throws UTXOProviderException {
		if (addresses == null || addresses.isEmpty()) {
			return new ArrayList<>();
		}
		PreparedStatement s = null;
		List<UTXO> outputs = new ArrayList<>();
		try {
			// Single query for all addresses instead of one round-trip per
			// address (a 5k-address getOutputs previously issued 5k queries on
			// the shared connection and took minutes). No outputsmulti join:
			// spend-candidate resolution matches outputs.toaddress only —
			// multisig display needs getOpenTransactionOutputsWithMultiSig.
			StringBuilder sql = new StringBuilder(SELECT_TRANSACTION_OUTPUTS_SQL_BASE_NO_MULTI);
			sql.append(" WHERE ").append(OUTPUTS_CONFIRMED).append(" = true and spent = false and outputs.toaddress IN (");
			for (int i = 0; i < addresses.size(); i++) {
				sql.append("?,");
			}
			sql.setLength(sql.length() - 1);
			sql.append(")");

			s = getConnection().prepareStatement(sql.toString());
			int idx = 1;
			for (Address address : addresses) {
				s.setString(idx++, address.toString());
			}
			ResultSet results = s.executeQuery();
			while (results.next()) {
				outputs.add(setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"),
						results, false));
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}
	}

	@Override
	public List<UTXO> getOpenTransactionOutputs(List<Address> addresses,
			Sha256Hash afterTxHash, long afterIndex, int limit) throws UTXOProviderException {
		if (addresses == null || addresses.isEmpty() || limit <= 0) {
			return new ArrayList<>();
		}
		int boundedLimit = Math.min(limit, 5000);
		List<UTXO> outputs = new ArrayList<>();
		try {
			StringBuilder sql = new StringBuilder(SELECT_TRANSACTION_OUTPUTS_SQL_BASE_NO_MULTI);
			sql.append(" WHERE ").append(OUTPUTS_CONFIRMED)
					.append(" = true and spent = false and outputs.toaddress IN (");
			for (int i = 0; i < addresses.size(); i++) {
				sql.append("?,");
			}
			sql.setLength(sql.length() - 1);
			sql.append(")");
			if (afterTxHash != null) {
				sql.append(" AND (outputs.hash > ? OR (outputs.hash = ? AND outputs.outputindex > ?))");
			}
			sql.append(" ORDER BY outputs.hash, outputs.outputindex LIMIT ?");

			try (PreparedStatement s = getConnection().prepareStatement(sql.toString())) {
				int idx = 1;
				for (Address address : addresses) {
					s.setString(idx++, address.toString());
				}
				if (afterTxHash != null) {
					s.setBytes(idx++, afterTxHash.getBytes());
					s.setBytes(idx++, afterTxHash.getBytes());
					s.setLong(idx++, afterIndex);
				}
				s.setInt(idx, boundedLimit);
				try (ResultSet results = s.executeQuery()) {
					while (results.next()) {
						outputs.add(setUTXO(Sha256Hash.wrap(results.getBytes("hash")),
								results.getLong("outputindex"), results, false));
					}
				}
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		}
	}

	/**
	 * Multisig display variant: joins {@code outputsmulti} so a
	 * {@code minimumsign > 1} output reports its multi address, matching an
	 * output owned via either its raw or its multisig toaddress. Slower than
	 * {@link #getOpenTransactionOutputs(List)} — user-facing output display only.
	 */
	@Override
	public List<UTXO> getOpenTransactionOutputsWithMultiSig(List<Address> addresses) throws UTXOProviderException {
		if (addresses == null || addresses.isEmpty()) {
			return new ArrayList<>();
		}
		PreparedStatement s = null;
		List<UTXO> outputs = new ArrayList<>();
		try {
			// Single query for all addresses; the multitoaddress branch must ALSO
			// require confirmed/spent (the old "? OR ?" form ignored both).
			StringBuilder sql = new StringBuilder(SELECT_TRANSACTION_OUTPUTS_SQL_BASE);
			sql.append(" WHERE ").append(OUTPUTS_CONFIRMED).append(" = true and spent = false and ( outputs.toaddress IN (");
			for (int i = 0; i < addresses.size(); i++) {
				sql.append("?,");
			}
			sql.setLength(sql.length() - 1);
			sql.append(") OR outputsmulti.toaddress IN (");
			for (int i = 0; i < addresses.size(); i++) {
				sql.append("?,");
			}
			sql.setLength(sql.length() - 1);
			sql.append(") )");

			s = getConnection().prepareStatement(sql.toString());
			int idx = 1;
			for (Address address : addresses) {
				s.setString(idx++, address.toString());
			}
			for (Address address : addresses) {
				s.setString(idx++, address.toString());
			}
			ResultSet results = s.executeQuery();
			while (results.next()) {
				outputs.add(setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"),
						results));
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}
	}

	@Override
	public List<UTXO> getOpenTransactionOutputs(String address) throws UTXOProviderException {
		PreparedStatement s = null;
		List<UTXO> outputs = new ArrayList<>();
		try {

			s = getConnection().prepareStatement(SELECT_OPEN_TRANSACTION_OUTPUTS_NO_MULTI_SQL);

			s.setString(1, address);
			ResultSet results = s.executeQuery();
			int cnt = 0;
			while (results.next()) {
				cnt++;
				outputs.add(setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"),
						results, false));
			}
			if (cnt == 0) {
				log.warn("getOpenTransactionOutputs: 0 rows for address={}", address);
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}
	}

	/**
	 * Multisig display variant of {@link #getOpenTransactionOutputs(String)}
	 * (see {@link #getOpenTransactionOutputsWithMultiSig(List)}).
	 */
	@Override
	public List<UTXO> getOpenTransactionOutputsWithMultiSig(String address) throws UTXOProviderException {
		PreparedStatement s = null;
		List<UTXO> outputs = new ArrayList<>();
		try {

			s = getConnection().prepareStatement(SELECT_OPEN_TRANSACTION_OUTPUTS_SQL);

			s.setString(1, address);
			s.setString(2, address);
			ResultSet results = s.executeQuery();
			while (results.next()) {
				outputs.add(setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"),
						results));
			}
			return outputs;
		} catch (SQLException ex) {
			throw new UTXOProviderException(ex);
		} finally {
			if (s != null)
				try {
					s.close();
				} catch (SQLException e) {
					//
				}
		}
	}

	@Override
	public BlockWrap getBlockWrap(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_BLOCKS_SQL)) {
			preparedStatement.setBytes(1, hash.getBytes());

			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			BlockEvaluation blockEvaluation = setBlockEvaluation(resultSet);

			Block block = parseStoredBlock(resultSet);
			return block == null ? null : new BlockWrap(block, blockEvaluation, params);
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<BlockWrap> getBlockWraps(Collection<Sha256Hash> hashes) throws BlockStoreException {
		if (hashes == null || hashes.isEmpty()) {
			return new ArrayList<>();
		}
		try {
			StringBuilder sql = new StringBuilder("SELECT " + SELECT_BLOCKS_TEMPLATE + " FROM blocks WHERE hash IN (");
			for (int i = 0; i < hashes.size(); i++) {
				if (i > 0) sql.append(",");
				sql.append("?");
			}
			sql.append(")");
			try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql.toString())) {
				int idx = 1;
				for (Sha256Hash hash : hashes) {
					preparedStatement.setBytes(idx++, hash.getBytes());
				}
				ResultSet resultSet = preparedStatement.executeQuery();
				List<BlockWrap> result = new ArrayList<>(hashes.size());
				while (resultSet.next()) {
					BlockEvaluation blockEvaluation = setBlockEvaluation(resultSet);
					Block block = parseStoredBlock(resultSet);
					if (block != null) {
						result.add(new BlockWrap(block, blockEvaluation, params));
					}
				}
				return result;
			}
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public List<UTXO> getOutputsHistory(String fromaddress, String toaddress, Long starttime, Long endtime)
			throws BlockStoreException {
		List<UTXO> outputs = new ArrayList<>();

		PreparedStatement preparedStatement = null;
		try {
			// Confirmation is block-derived (OUTPUTS_CONFIRMED); the raw
			// outputs.confirmed column is stale/unused in the PoS codebase, so
			// filter on the block's confirmed state like getOpenTransactionOutputs.
			String sql = SELECT_TRANSACTION_OUTPUTS_SQL_BASE + "WHERE " + OUTPUTS_CONFIRMED + " = true ";

			if (fromaddress != null && !fromaddress.trim().isEmpty()) {
				sql += " AND outputs.fromaddress=?";
			}
			if (toaddress != null && !toaddress.trim().isEmpty()) {
				sql += " AND outputs.toaddress=?";
			}
			if (starttime != null) {
				sql += " AND time>=?";
			}
			if (endtime != null) {
				sql += " AND time<=?";
			}
			preparedStatement = getConnection().prepareStatement(sql);
			int i = 1;
			if (fromaddress != null && !fromaddress.trim().isEmpty()) {
				preparedStatement.setString(i++, fromaddress);
			}
			if (toaddress != null && !toaddress.trim().isEmpty()) {
				preparedStatement.setString(i++, toaddress);
			}
			if (starttime != null) {
				preparedStatement.setLong(i++, starttime);
			}
			if (endtime != null) {
				preparedStatement.setLong(i, endtime);
			}
			ResultSet results = preparedStatement.executeQuery();
			while (results.next()) {
				outputs.add(
						setUTXO(Sha256Hash.wrap(results.getBytes("hash")), results.getLong("outputindex"), results));

			}
			return outputs;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		} finally {
			if (preparedStatement != null) {
				try {
					preparedStatement.close();
				} catch (SQLException e) {
					//
				}
			}
		}
	}

	@Override
	public TreeSet<BlockWrap> getBlocksToConfirm(long cutoffHeight, long maxHeight) throws BlockStoreException {
		Comparator<BlockWrap> comparator = Comparator.comparingLong((BlockWrap b) -> b.getBlock().getHeight())
				.thenComparing((BlockWrap b) -> b.getBlock().getHash());
		TreeSet<BlockWrap> storedBlockHashes = new TreeSet<>(comparator);

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_BLOCKS_SOLID_INTERVAL_SQL)) {
			preparedStatement.setLong(1, cutoffHeight);
			preparedStatement.setLong(2, maxHeight);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				BlockEvaluation blockEvaluation = setBlockEvaluation(resultSet);

				Block block = parseStoredBlock(resultSet);
				if (block != null && verifyHeader(block))
					storedBlockHashes.add(new BlockWrap(block, blockEvaluation, params));
			}
			return storedBlockHashes;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public HashSet<BlockEvaluation> getBlocksToUnconfirm() throws BlockStoreException {
		HashSet<BlockEvaluation> storedBlockHashes = new HashSet<>();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_BLOCKS_TO_UNCONFIRM_SQL)) {
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				BlockEvaluation blockEvaluation = setBlockEvaluation(resultSet);

				storedBlockHashes.add(blockEvaluation);
			}
			return storedBlockHashes;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public PriorityQueue<BlockWrap> getSolidBlocksInIntervalDescending(long cutoffHeight, long maxHeight)
			throws BlockStoreException {
		PriorityQueue<BlockWrap> blocksByDescendingHeight = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()).reversed());

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_SOLID_BLOCKS_IN_INTERVAL_SQL)) {
			preparedStatement.setLong(1, cutoffHeight);
			preparedStatement.setLong(2, maxHeight);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				BlockEvaluation blockEvaluation = setBlockEvaluation(resultSet);

				Block block = parseStoredBlock(resultSet);
				if (block != null && verifyHeader(block))
					blocksByDescendingHeight.add(new BlockWrap(block, blockEvaluation, params));
			}
			return blocksByDescendingHeight;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public PriorityQueue<BlockWrap> getSolidBlockTopologyInInterval(long cutoffHeight, long maxHeight)
			throws BlockStoreException {
		// Lightweight version: no block bytes deserialization, only topology fields
		PriorityQueue<BlockWrap> blocksByDescendingHeight = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()).reversed());

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_SOLID_BLOCK_TOPOLOGY_INTERVAL_SQL)) {
			preparedStatement.setLong(1, cutoffHeight);
			preparedStatement.setLong(2, maxHeight);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				BlockEvaluation blockEvaluation = BlockEvaluation.build(
						Sha256Hash.wrap(resultSet.getBytes("hash")), resultSet.getLong("height"),
						resultSet.getLong("chainlength"), resultSet.getLong("chainlengthlastupdate"),
						resultSet.getLong("inserttime"), resultSet.getLong("solid"),
						resultSet.getBoolean("confirmed"));

				// Create a minimal Block with only topology fields — no block bytes loaded
				long blockHeight = resultSet.getLong("height");
				Block block = new Block(params);
				block.setHeight(blockHeight);
				block.setPrevBlockHash(Sha256Hash.wrap(resultSet.getBytes("prevblockhash")));
				byte[] prevBranchBytes = resultSet.getBytes("prevbranchblockhash");
				if (prevBranchBytes != null) {
					block.setPrevBranchBlockHash(Sha256Hash.wrap(prevBranchBytes));
				}
				// Set minimal time to avoid time-reversion validation errors
				long insertTime = resultSet.getLong("inserttime");
				block.setTime(Math.max(insertTime / 1000, 1));

				blocksByDescendingHeight.add(new BlockWrap(block, blockEvaluation, params));
			}
			return blocksByDescendingHeight;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public List<Sha256Hash> getBlocksInChainlengthInterval(long minChainLength, long currChainLength)
			throws BlockStoreException {
		List<Sha256Hash> resultQueue = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_BLOCKS_IN_CHAINLENGTH_INTERVAL_SQL)) {
			preparedStatement.setLong(1, minChainLength);
			preparedStatement.setLong(2, currChainLength);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				resultQueue.add(Sha256Hash.wrap(resultSet.getBytes(1)));
			}
			return resultQueue;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}

	}

	public List<Sha256Hash> getBlocksByPrevHash(Sha256Hash prev) throws BlockStoreException {
		List<Sha256Hash> result = new ArrayList<>();
		String sql = "SELECT hash FROM blocks WHERE prevblockhash = ? OR prevbranchblockhash = ?";
		try (PreparedStatement s = getConnection().prepareStatement(sql)) {
			s.setBytes(1, prev.getBytes());
			s.setBytes(2, prev.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) result.add(Sha256Hash.wrap(rs.getBytes(1)));
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return result;
	}

	private BlockEvaluation setBlockEvaluationNumber(ResultSet resultSet) throws SQLException {

		return BlockEvaluation.build(Sha256Hash.wrap(resultSet.getBytes(1)), resultSet.getLong(3), resultSet.getLong(4),
				resultSet.getLong(5), resultSet.getLong(6), resultSet.getLong(7), resultSet.getBoolean(8));
	}

	private BlockEvaluation setBlockEvaluation(ResultSet resultSet) throws SQLException {
		return BlockEvaluation.build(Sha256Hash.wrap(resultSet.getBytes("hash")), resultSet.getLong("height"),
				resultSet.getLong("chainlength"), resultSet.getLong("chainlengthlastupdate"),
				resultSet.getLong("inserttime"), resultSet.getLong("solid"), resultSet.getBoolean("confirmed"));
	}

	@Override
	public void updateBlockEvaluationChainlength(Sha256Hash blockhash, long b) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(UPDATE_BLOCKEVALUATION_CHAINLENGTH_SQL)) {
			preparedStatement.setLong(1, b);
			preparedStatement.setLong(2, System.currentTimeMillis());
			preparedStatement.setBytes(3, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateBlockEvaluationChainlengthIfUnconfirmed(Sha256Hash blockhash, long b)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(getUpdate()
				+ " blocks SET chainlength = ?, chainlengthlastupdate = ? WHERE hash = ? AND confirmed = false")) {
			preparedStatement.setLong(1, b);
			preparedStatement.setLong(2, System.currentTimeMillis());
			preparedStatement.setBytes(3, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateBlockEvaluationSolidIfUnconfirmed(Sha256Hash blockhash, long solid)
			throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(getUpdate()
				+ " blocks SET solid = ? WHERE hash = ? AND confirmed = false")) {
			preparedStatement.setLong(1, solid);
			preparedStatement.setBytes(2, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateBlockEvaluationConfirmed(Sha256Hash blockhash, boolean b) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(UPDATE_BLOCKEVALUATION_CONFIRMED_SQL)) {
			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public Sha256Hash getConfirmingBeacon(Sha256Hash blockHash) throws BlockStoreException {
		if (blockHash == null) {
			return null;
		}
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("SELECT confirmingbeacon FROM blocks WHERE hash = ?")) {
			preparedStatement.setBytes(1, blockHash.getBytes());
			try (ResultSet resultSet = preparedStatement.executeQuery()) {
				if (!resultSet.next()) {
					return null;
				}
				byte[] beacon = resultSet.getBytes("confirmingbeacon");
				return beacon == null ? null : Sha256Hash.wrap(beacon);
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateBlockEvaluationConfirmedBatch(List<Sha256Hash> blockHashes, List<Long> chainlengths)
			throws BlockStoreException {
		updateBlockEvaluationConfirmedBatch(blockHashes, chainlengths, null);
	}

	@Override
	public void updateBlockEvaluationConfirmedBatch(List<Sha256Hash> blockHashes, List<Long> chainlengths,
			List<Sha256Hash> confirmingBeacons) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(UPDATE_BLOCKEVALUATION_CONFIRMED_CHAINLENGTH_SQL)) {
			long now = System.currentTimeMillis();
			for (int i = 0; i < blockHashes.size(); i++) {
				long chainlength = chainlengths.get(i);
				Sha256Hash beacon = confirmingBeacons != null && i < confirmingBeacons.size()
						? confirmingBeacons.get(i) : null;
				Sha256Hash beaconForUpdate = beacon;
				byte[] beaconBytes = beacon != null ? beacon.getBytes() : null;
				// VAL-N13/N9: keep the earliest position only when this is the
				// same confirming branch (or the caller supplied no beacon); a
				// different (winning) beacon takes the new position.
				long effectiveChainlength = chainlength;
				if (beacon != null) {
					// R-9: a LATER beacon on the same reward ancestry is still
					// the same branch, so it must keep the earliest position.
					// Only a confirmation off the new beacon's ancestry (a
					// reorg re-confirmation) may move the block.
					Sha256Hash existingBeacon = null;
					long existingChainlength = -1L;
					boolean existingConfirmed = false;
					try (PreparedStatement probe = getConnection().prepareStatement(
							"SELECT chainlength, confirmingbeacon, confirmed FROM blocks WHERE hash = ?")) {
						probe.setBytes(1, blockHashes.get(i).getBytes());
						try (ResultSet rs = probe.executeQuery()) {
							if (rs.next()) {
								existingChainlength = rs.getLong("chainlength");
								byte[] existingBytes = rs.getBytes("confirmingbeacon");
								existingBeacon = existingBytes == null ? null : Sha256Hash.wrap(existingBytes);
								existingConfirmed = rs.getBoolean("confirmed");
							}
						}
					}
					if (existingConfirmed && existingChainlength >= 0 && existingBeacon != null
							&& !existingBeacon.equals(beacon)
							&& rewardAncestryContains(beacon, existingBeacon)) {
						// R9-BEACON (2026-12-16 review): when the earlier
						// position wins, keep the ORIGINAL confirming beacon too.
						// Overwriting it let a later beacon's unwind unconfirm the
						// block on this node only.
						if (existingChainlength <= chainlength) {
							effectiveChainlength = existingChainlength;
							beaconForUpdate = null;
						} else {
							effectiveChainlength = chainlength;
						}
					}
				}
				byte[] updateBeaconBytes = beaconForUpdate != null ? beaconForUpdate.getBytes() : null;
				s.setBytes(1, updateBeaconBytes);
				s.setBytes(2, updateBeaconBytes);
				s.setLong(3, effectiveChainlength);
				s.setLong(4, effectiveChainlength);
				s.setBytes(5, updateBeaconBytes);
				s.setBytes(6, updateBeaconBytes);
				s.setLong(7, now);
				s.setBytes(8, updateBeaconBytes);
				s.setBytes(9, blockHashes.get(i).getBytes());
				s.addBatch();
			}
			s.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	/**
	 * R-9: true when {@code ancestor} is on {@code descendant}'s reward
	 * ancestry (including itself). Reads the beacon body first so a fresh beacon
	 * whose {@code txreward} row has not been written yet still answers; falls
	 * back to the durable reward link when the bytes are pruned.
	 */
	private boolean rewardAncestryContains(Sha256Hash descendant, Sha256Hash ancestor)
			throws BlockStoreException {
		if (descendant == null || ancestor == null) {
			return false;
		}
		Sha256Hash cursor = descendant;
		Set<Sha256Hash> visited = new HashSet<>();
		while (cursor != null && visited.add(cursor)) {
			if (cursor.equals(ancestor)) {
				return true;
			}
			Sha256Hash prev = null;
			Block beacon = get(cursor);
			if (beacon != null && beacon.getTransactions() != null && !beacon.getTransactions().isEmpty()) {
				try {
					RewardInfo info = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
					prev = info == null ? null : info.getPrevRewardHash();
				} catch (Exception ignored) {
					// Fall back to the durable link below.
				}
			}
			if (prev == null) {
				prev = getRewardPrevBlockHash(cursor);
			}
			if (prev == null) {
				return false;
			}
			cursor = prev;
		}
		return false;
	}

	@Override
	public void updateBlockEvaluationSolid(Sha256Hash blockhash, long solid) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_BLOCKEVALUATION_SOLID_SQL)) {
			preparedStatement.setLong(1, solid);
			preparedStatement.setBytes(2, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void resetChainlengthSolid(long chainlength) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(RESET_CHAINLENGTH_SOLID_SQL)) {
			preparedStatement.setLong(1, chainlength);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public BlockEvaluation getTransactionOutputSpender(Sha256Hash blockHash, Sha256Hash hash, long index)
			throws BlockStoreException {
		PreparedStatement preparedStatement = null;

		try {
			UTXO u = getTransactionOutput(blockHash, hash, index);
			if (u == null || u.getSpenderBlockHash() == null)
				return null;
			preparedStatement = getConnection().prepareStatement(SELECT_BLOCKS_SQL);
			preparedStatement.setBytes(1, u.getSpenderBlockHash().getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			return setBlockEvaluation(resultSet);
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

	@Override
	public void updateTransactionOutputValue(Sha256Hash blockHash, Sha256Hash txHash, long index,
			java.math.BigInteger value) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE outputs SET coinvalue = ? WHERE hash = ? AND outputindex = ? AND blockhash = ?")) {
			s.setBytes(1, value.toByteArray());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, index);
			s.setBytes(4, blockHash.getBytes());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void deleteTransactionOutput(Sha256Hash blockHash, Sha256Hash txHash, long index)
			throws BlockStoreException {
		if (blockHash == null || txHash == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"DELETE FROM outputs WHERE blockhash = ? AND hash = ? AND outputindex = ?")) {
			s.setBytes(1, blockHash.getBytes());
			s.setBytes(2, txHash.getBytes());
			s.setLong(3, index);
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateTransactionOutputSpent(Sha256Hash prevBlockHash, Sha256Hash prevTxHash, long index, boolean b,
			@Nullable Sha256Hash spenderBlockHash) throws BlockStoreException {

		// Keep the spend-pending claim in sync with the spent flag: confirming
		// a spender supersedes the pending claim, and UNconfirming it (reorg)
		// must RELEASE the claim — otherwise the output stays hidden from
		// getOutputs forever even though its spending block is gone.
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_OUTPUTS_SPENT_SQL)) {
			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, spenderBlockHash != null ? spenderBlockHash.getBytes() : null);
			preparedStatement.setBoolean(3, !b);
			preparedStatement.setLong(4, b ? 0 : System.currentTimeMillis());
			preparedStatement.setBytes(5, prevTxHash.getBytes());
			preparedStatement.setLong(6, index);
			preparedStatement.setBytes(7, prevBlockHash.getBytes());
			// log.debug(preparedStatement.toString());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateTransactionOutputSpentBatch(List<Sha256Hash> prevBlockHashes, List<Sha256Hash> prevTxHashes,
			List<Long> indexes, Sha256Hash spenderBlockHash) throws BlockStoreException {
		List<Sha256Hash> spenderBlockHashes = new ArrayList<>(prevBlockHashes.size());
		for (int i = 0; i < prevBlockHashes.size(); i++) {
			spenderBlockHashes.add(spenderBlockHash);
		}
		updateTransactionOutputSpentBatch(prevBlockHashes, prevTxHashes, indexes, spenderBlockHashes);
	}

	@Override
	public void updateTransactionOutputSpentBatch(List<Sha256Hash> prevBlockHashes, List<Sha256Hash> prevTxHashes,
			List<Long> indexes, List<Sha256Hash> spenderBlockHashes) throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(UPDATE_OUTPUTS_SPENT_SQL)) {
			for (int i = 0; i < prevBlockHashes.size(); i++) {
				s.setBoolean(1, true);
				s.setBytes(2, spenderBlockHashes.get(i).getBytes());
				// confirming supersedes any pending claim
				s.setBoolean(3, false);
				s.setLong(4, 0);
				s.setBytes(5, prevTxHashes.get(i).getBytes());
				s.setLong(6, indexes.get(i));
				s.setBytes(7, prevBlockHashes.get(i).getBytes());
				s.addBatch();
			}
			s.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateTransactionOutputConfirmed(Sha256Hash prevBlockHash, Sha256Hash prevTxHash, long index, boolean b)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_OUTPUTS_CONFIRMED_SQL)) {
			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, prevTxHash.getBytes());
			preparedStatement.setLong(3, index);
			preparedStatement.setBytes(4, prevBlockHash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateAllTransactionOutputsConfirmed(Sha256Hash prevBlockHash, boolean b) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_ALL_OUTPUTS_CONFIRMED_SQL)) {
			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, prevBlockHash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateAllTransactionOutputsConfirmedBatch(List<Sha256Hash> blockHashes, boolean b)
			throws BlockStoreException {
		try (PreparedStatement s = getConnection().prepareStatement(UPDATE_ALL_OUTPUTS_CONFIRMED_SQL)) {
			for (Sha256Hash h : blockHashes) {
				s.setBoolean(1, b);
				s.setBytes(2, h.getBytes());
				s.addBatch();
			}
			s.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void saveSpendIndexBatch(List<SpendIndexRow> rows) throws BlockStoreException {
		if (rows == null || rows.isEmpty()) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(INSERT_SPEND_INDEX_SQL)) {
			for (SpendIndexRow r : rows) {
				if (r == null || r.sourceBlockHash() == null || r.sourceTxHash() == null
						|| r.spenderBlockHash() == null || r.confirmingBeaconHash() == null
						|| r.confirmedChainlength() < 0) {
					// A spend with no resolved confirming beacon is not a
					// branch-scoped fact yet; skipping it makes the deep-spend
					// check defer rather than guess a branch.
					continue;
				}
				s.setBytes(1, r.sourceTxHash().getBytes());
				s.setLong(2, r.index());
				s.setBytes(3, r.sourceBlockHash().getBytes());
				s.setBytes(4, r.spenderBlockHash().getBytes());
				s.setLong(5, r.confirmedChainlength());
				s.setBytes(6, r.confirmingBeaconHash().getBytes());
				s.addBatch();
			}
			s.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public List<SpendIndexEntry> getSpendIndexes(Sha256Hash sourceBlockHash, Sha256Hash sourceTxHash, long index)
			throws BlockStoreException {
		List<SpendIndexEntry> out = new ArrayList<>();
		if (sourceBlockHash == null || sourceTxHash == null) {
			return out;
		}
		try (PreparedStatement s = getConnection().prepareStatement(SELECT_SPEND_INDEX_SQL)) {
			s.setBytes(1, sourceTxHash.getBytes());
			s.setLong(2, index);
			s.setBytes(3, sourceBlockHash.getBytes());
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					byte[] spender = rs.getBytes("spenderblockhash");
					if (spender == null) {
						continue;
					}
					byte[] beacon = rs.getBytes("confirmingbeacon");
					out.add(new SpendIndexEntry(Sha256Hash.wrap(spender),
							rs.getLong("confirmedchainlength"),
							beacon != null ? Sha256Hash.wrap(beacon) : null));
				}
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		return out;
	}

	@Override
	public void deleteSpendIndexBatch(List<SpendIndexRow> rows) throws BlockStoreException {
		if (rows == null || rows.isEmpty()) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(DELETE_SPEND_INDEX_SQL)) {
			for (SpendIndexRow r : rows) {
				if (r == null || r.sourceBlockHash() == null || r.sourceTxHash() == null
						|| r.spenderBlockHash() == null) {
					continue;
				}
				s.setBytes(1, r.sourceTxHash().getBytes());
				s.setLong(2, r.index());
				s.setBytes(3, r.sourceBlockHash().getBytes());
				s.setBytes(4, r.spenderBlockHash().getBytes());
				s.addBatch();
			}
			s.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void releaseSpendsByBlock(Sha256Hash spenderBlockHash) throws BlockStoreException {
		if (spenderBlockHash == null) {
			return;
		}
		try (PreparedStatement s = getConnection().prepareStatement(
				"UPDATE outputs SET spent = false, spenderblockhash = NULL, spendpending = true,"
						+ " spendpendingtime = ? WHERE spenderblockhash = ?")) {
			s.setLong(1, System.currentTimeMillis());
			s.setBytes(2, spenderBlockHash.getBytes());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
		try (PreparedStatement s = getConnection()
				.prepareStatement("DELETE FROM spend_index WHERE spenderblockhash = ?")) {
			s.setBytes(1, spenderBlockHash.getBytes());
			s.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}
	}

	@Override
	public void updateTransactionOutputSpendPending(List<UTXO> utxos) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_OUTPUTS_SPENDPENDING_SQL)) {
			for (UTXO u : utxos) {
				preparedStatement.setBoolean(1, true);
				preparedStatement.setLong(2, System.currentTimeMillis());
				preparedStatement.setBytes(3, u.getTxHash().getBytes());
				preparedStatement.setLong(4, u.getIndex());
				preparedStatement.setBytes(5, u.getBlockHash().getBytes());
				preparedStatement.addBatch();
			}
			preparedStatement.executeBatch();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<Token> getTokensList(Set<String> tokenids) throws BlockStoreException {
		List<Token> list = new ArrayList<>();
		if (tokenids.isEmpty())
			return list;

		PreparedStatement preparedStatement = null;
		try {
			String sql = SELECT_CONFIRMED_TOKENS_SQL;
			if (!tokenids.isEmpty()) {
				sql += "  and tokenid in ( " + placeholders(tokenids.size()) + " )";
			}
			sql += LIMIT_500;
			preparedStatement = getConnection().prepareStatement(sql);
			int p = 1;
			for (String tokenid : tokenids) {
				preparedStatement.setString(p++, tokenid);
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {

				Token tokens = new Token();
				setToken(resultSet, tokens);
				list.add(tokens);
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
	public List<Token> getTokenTypeList(int type) throws BlockStoreException {
		List<Token> list = new ArrayList<>();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKENS_TYPE_SQL)) {
			preparedStatement.setInt(1, type);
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

	public Map<String, BigInteger> getTokenAmountMap() throws BlockStoreException {
		Map<String, BigInteger> map = new HashMap<>();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKENS_ACOUNT_MAP_SQL)) {

			ResultSet resultSet = preparedStatement.executeQuery();

			while (resultSet.next()) {
				BigInteger id = map.get(resultSet.getString("tokenid"));
				if (id == null) {
					map.put(resultSet.getString("tokenid"), new BigInteger(resultSet.getBytes("amount")));
				} else {
					map.put(resultSet.getString("tokenid"), id.add(new BigInteger(resultSet.getBytes("amount"))));

				}
			}
			return map;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<Token> getTokensList(String name) throws BlockStoreException {
		List<Token> list = new ArrayList<>();

		PreparedStatement preparedStatement = null;
		try {
			String sql = SELECT_CONFIRMED_TOKENS_SQL;
			if (name != null && !name.trim().isEmpty()) {
				sql += " AND (tokenname LIKE ? OR description LIKE ? OR domainname LIKE ?)";
			}
			sql += LIMIT_500;
			preparedStatement = getConnection().prepareStatement(sql);
			if (name != null && !name.trim().isEmpty()) {
				String like = "%" + name + "%";
				preparedStatement.setString(1, like);
				preparedStatement.setString(2, like);
				preparedStatement.setString(3, like);
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Token tokens = new Token();
				setToken(resultSet, tokens);
				list.add(tokens);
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
	public List<Token> getTokensByNameOrId(String keyword) throws BlockStoreException {
		List<Token> list = new ArrayList<>();
		PreparedStatement preparedStatement = null;
		try {
			String sql = SELECT_CONFIRMED_TOKENS_SQL;
			if (keyword != null && !keyword.trim().isEmpty()) {
				sql += " AND (tokenname ILIKE ? OR tokenid ILIKE ? OR description ILIKE ? OR domainname ILIKE ?)";
			}
			sql += LIMIT_500;
			preparedStatement = getConnection().prepareStatement(sql);
			if (keyword != null && !keyword.trim().isEmpty()) {
				String like = "%" + keyword.trim() + "%";
				preparedStatement.setString(1, like);
				preparedStatement.setString(2, like);
				preparedStatement.setString(3, like);
				preparedStatement.setString(4, like);
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				Token tokens = new Token();
				setToken(resultSet, tokens);
				list.add(tokens);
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

	protected void setToken(ResultSet resultSet, Token tokens) throws SQLException, IOException {
		tokens.setBlockHash(Sha256Hash.wrap(resultSet.getBytes("blockhash")));
		tokens.setConfirmed(resultSet.getBoolean("confirmed"));
		tokens.setTokenid(resultSet.getString("tokenid"));
		tokens.setTokenindex(resultSet.getInt("tokenindex"));
		tokens.setAmount(new BigInteger(resultSet.getBytes("amount")));
		tokens.setTokenname(resultSet.getString("tokenname"));
		tokens.setDescription(resultSet.getString("description"));

		tokens.setSignnumber(resultSet.getInt("signnumber"));

		tokens.setTokentype(resultSet.getInt("tokentype"));
		tokens.setTokenstop(resultSet.getBoolean("tokenstop"));
		tokens.setDomainName(resultSet.getString("domainname"));
		tokens.setDecimals(resultSet.getInt("decimals"));
		tokens.setRevoked(resultSet.getBoolean("revoked"));
		tokens.setLanguage(resultSet.getString("language"));
		tokens.setClassification(resultSet.getString("classification"));
		tokens.setDomainNameBlockHash(resultSet.getString("domainpredblockhash"));
		byte[] buf = resultSet.getBytes("tokenkeyvalues");
		if (buf != null) {
			try {
				tokens.setTokenKeyValues(TokenKeyValues.parse(buf));
			} catch (Exception e) {
				log.warn("Token {}", tokens, e);
			}
		}
	}

	@Override
	public void insertToken(Sha256Hash blockhash, Token token) throws BlockStoreException {
		boolean confirmed = false;
		String tokenid = token.getTokenid();
		long tokenindex = token.getTokenindex();
		String tokenname = token.getTokenname();
		String description = token.getDescription();

		int signnumber = token.getSignnumber();

		int tokentype = token.getTokentype();
		boolean tokenstop = token.isTokenstop();
		Sha256Hash prevblockhash = token.getPrevblockhash();
		byte[] tokenkeyvalues = null;
		if (token.getTokenKeyValues() != null) {
			tokenkeyvalues = token.getTokenKeyValues().toByteArray();
		}
		this.insertToken(blockhash, confirmed, tokenid, tokenindex, token.getAmount(), tokenname, description,
				token.getDomainName(), signnumber, tokentype, tokenstop, prevblockhash, tokenkeyvalues,
				token.getRevoked(), token.getLanguage(), token.getClassification(), token.getDecimals(),
				token.getDomainNameBlockHash());
	}

	public void insertToken(Sha256Hash blockhash, boolean confirmed, String tokenid, long tokenindex, BigInteger amount,
			String tokenname, String description, String domainname, int signnumber, int tokentype, boolean tokenstop,
			Sha256Hash prevblockhash, byte[] tokenkeyvalues, Boolean revoked, String language, String classification,
			int decimals, String domainNameBlockHash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(INSERT_TOKENS_SQL)) {

			preparedStatement.setBytes(1, blockhash.getBytes());
			preparedStatement.setBoolean(2, confirmed);
			preparedStatement.setString(3, tokenid);
			preparedStatement.setLong(4, tokenindex);
			preparedStatement.setBytes(5, amount.toByteArray());
			preparedStatement.setString(6, tokenname);
			preparedStatement.setString(7, description);
			preparedStatement.setString(8, domainname);
			preparedStatement.setInt(9, signnumber);

			preparedStatement.setInt(10, tokentype);
			preparedStatement.setBoolean(11, tokenstop);
			preparedStatement.setBytes(12, prevblockhash == null ? null : prevblockhash.getBytes());
			preparedStatement.setBoolean(13, false);
			preparedStatement.setBytes(14, null);
			preparedStatement.setBytes(15, tokenkeyvalues);
			preparedStatement.setBoolean(16, revoked);
			preparedStatement.setString(17, language);
			preparedStatement.setString(18, classification);
			preparedStatement.setLong(19, decimals);
			preparedStatement.setString(20, domainNameBlockHash);
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			// It is possible we try to add a duplicate Block
			if (!(e.getSQLState().equals(getDuplicateKeyErrorCode())))
				throw new BlockStoreException(e);
		}

	}

	@Override
	public Sha256Hash getTokenPrevblockhash(Sha256Hash blockhash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKEN_PREVBLOCKHASH_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return Sha256Hash.wrap(resultSet.getBytes(1));
			} else {
				return null;
			}
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public SpentBlockData getTokenSpent(Sha256Hash blockhash) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TOKEN_SPENT_BY_BLOCKHASH_SQL)) {
			preparedStatement.setBytes(1, blockhash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return setSpentBlock(blockhash, resultSet);
			}

			return null;

		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public boolean getTokenAnyConfirmed(String tokenid, long tokenIndex) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(SELECT_TOKEN_ANY_CONFIRMED_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.setLong(2, tokenIndex);
			ResultSet resultSet = preparedStatement.executeQuery();
			return resultSet.next();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public boolean getTokennameAndDomain(String tokenname, String domainpre) throws BlockStoreException {
		PreparedStatement preparedStatement = null;

		try {
			String sql = "SELECT confirmed FROM tokens WHERE tokenname = ? AND domainpredblockhash = ?  ";
			preparedStatement = getConnection().prepareStatement(sql);
			preparedStatement.setString(1, tokenname);
			preparedStatement.setString(2, domainpre);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return resultSet.getBoolean("confirmed");
			} else {
				return false;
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
		}
	}

	@Override
	public BlockWrap getTokenIssuingConfirmedBlock(String tokenid, long tokenIndex) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_TOKEN_ISSUING_CONFIRMED_BLOCK_SQL)) {
			preparedStatement.setString(1, tokenid);
			preparedStatement.setLong(2, tokenIndex);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			return getBlockWrap(Sha256Hash.wrap(resultSet.getBytes(1)));
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public BlockWrap getDomainIssuingConfirmedBlock(String tokenName, String domainPred, long index)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement(SELECT_DOMAIN_ISSUING_CONFIRMED_BLOCK_SQL)) {
			preparedStatement.setString(1, tokenName);
			preparedStatement.setString(2, domainPred);
			preparedStatement.setLong(3, index);
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			return getBlockWrap(Sha256Hash.wrap(resultSet.getBytes(1)));
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateTokenSpent(Sha256Hash blockhash, boolean b, Sha256Hash spenderBlockHash)
			throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_TOKEN_SPENT_SQL)) {

			preparedStatement.setBoolean(1, b);
			preparedStatement.setBytes(2, spenderBlockHash == null ? null : spenderBlockHash.getBytes());
			preparedStatement.setBytes(3, blockhash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public void updateTokenConfirmed(Sha256Hash blockHash, boolean confirmed) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(UPDATE_TOKEN_CONFIRMED_SQL)) {

			preparedStatement.setBoolean(1, confirmed);
			preparedStatement.setBytes(2, blockHash.getBytes());
			preparedStatement.executeUpdate();
		} catch (SQLException e) {
			throw new BlockStoreException(e);
		}

	}

	@Override
	public List<BlockEvaluationDisplay> getSearchBlockEvaluations(List<String> address, String lastestAmount,
			long height, long maxblocks) throws BlockStoreException {

		String sql = "";
		if (!"0".equalsIgnoreCase(lastestAmount) && !"".equalsIgnoreCase(lastestAmount)) {
			sql += "SELECT hash,  "
					+ " height, chainlength, chainlengthlastupdate,  inserttime,  blocktype, solid, confirmed "
					+ "  FROM  blocks ";
			sql += " where height >= " + height;
			sql += " ORDER BY insertTime desc ";
			long a = Long.parseLong(lastestAmount);
			if (a > maxblocks) {
				a = maxblocks;
			}
			sql += " LIMIT " + a;
		} else {
			if (address == null || address.isEmpty()) {
				return new ArrayList<>();
			}
			StringBuilder placeholders = new StringBuilder();
			for (int i = 0; i < address.size(); i++) {
				if (i > 0) {
					placeholders.append(',');
				}
				placeholders.append('?');
			}
			sql += "SELECT blocks.hash, "
					+ " blocks.height, chainlength, chainlengthlastupdate,  inserttime,  blocktype, solid, blocks.confirmed"
					+ " FROM outputs JOIN blocks " + "ON outputs.blockhash = blocks.hash  ";
			sql += " where height >= " + height;
			sql += " and  outputs.toaddress IN (" + placeholders + ")";

			sql += " ORDER BY insertTime desc ";
		}
		List<BlockEvaluationDisplay> result = new ArrayList<>();
		TXReward maxConfirmedReward = getMaxConfirmedReward();

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			if (("0".equalsIgnoreCase(lastestAmount) || "".equalsIgnoreCase(lastestAmount))
					&& address != null) {
				for (int i = 0; i < address.size(); i++) {
					preparedStatement.setString(i + 1, address.get(i));
				}
			}
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				BlockEvaluationDisplay blockEvaluation = BlockEvaluationDisplay.build(
						Sha256Hash.wrap(resultSet.getBytes("hash")), resultSet.getLong("height"),
						resultSet.getLong("chainlength"), resultSet.getLong("chainlengthlastupdate"),
						resultSet.getLong("inserttime"), blockTypeFromDB(resultSet), resultSet.getLong("solid"),
						resultSet.getBoolean("confirmed"), maxConfirmedReward.getChainLength());
				blockEvaluation.setRatingWithDefault();
				result.add(blockEvaluation);
			}
			return result;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public net.bigtai.core.BlockType getBlockType(Sha256Hash hash) throws BlockStoreException {
		try (PreparedStatement preparedStatement = getConnection()
				.prepareStatement("SELECT blocktype FROM blocks WHERE hash = ?")) {
			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			String type = resultSet.getString(1);
			return type == null ? null : net.bigtai.core.BlockType.valueOf(type);
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}
	}

	@Override
	public BlockEvaluation getBlockEvaluationsByhashs(Sha256Hash hash) throws BlockStoreException {

		try (PreparedStatement preparedStatement = getConnection().prepareStatement(
				"SELECT hash,  " + " height, chainlength, chainlengthlastupdate,  inserttime,  blocktype, solid, confirmed "
						+ "  FROM  blocks WHERE hash = ? ")) {

			preparedStatement.setBytes(1, hash.getBytes());
			ResultSet resultSet = preparedStatement.executeQuery();
			if (resultSet.next()) {
				return BlockEvaluation.build(hash, resultSet.getLong("height"), resultSet.getLong("chainlength"),
						resultSet.getLong("chainlengthlastupdate"), resultSet.getLong("inserttime"),
						resultSet.getLong("solid"), resultSet.getBoolean("confirmed"));

			}

			return null;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	@Override
	public List<BlockEvaluationDisplay> getSearchBlockEvaluationsByhashs(List<String> blockhashs)
			throws BlockStoreException {

		List<BlockEvaluationDisplay> result = new ArrayList<>();
		if (blockhashs == null || blockhashs.isEmpty()) {
			return result;
		}
		String sql = "";

		sql += "SELECT hash,  " + " height, chainlength, chainlengthlastupdate,  inserttime,  blocktype, solid, confirmed "
				+ "  FROM  blocks WHERE hash = ? ";

		TXReward maxConfirmedReward = getMaxConfirmedReward();
		try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
			for (String hash : blockhashs) {

				preparedStatement.setBytes(1, Utils.HEX.decode(hash));
				ResultSet resultSet = preparedStatement.executeQuery();
				while (resultSet.next()) {
					BlockEvaluationDisplay blockEvaluation = BlockEvaluationDisplay.build(
							Sha256Hash.wrap(resultSet.getBytes("hash")), resultSet.getLong("height"),
							resultSet.getLong("chainlength"), resultSet.getLong("chainlengthlastupdate"),
						resultSet.getLong("inserttime"), blockTypeFromDB(resultSet), resultSet.getLong("solid"),
							resultSet.getBoolean("confirmed"), maxConfirmedReward.getChainLength());
					blockEvaluation.setRatingWithDefault();
					result.add(blockEvaluation);
				}
			}
			return result;
		} catch (SQLException ex) {
			throw new BlockStoreException(ex);
		}

	}

	protected String buildINList(Collection<String> datalist) {
		if (datalist == null || datalist.isEmpty())
			return "";
		StringBuilder stringBuffer = new StringBuilder();
		for (String str : datalist)
			stringBuffer.append(",").append("'").append(str).append("'");
		return stringBuffer.substring(1);
	}

	/**
	 * CX-1: build a comma-separated list of JDBC placeholders. Callers bind the
	 * values with {@code setString}/{@code setBytes}; request values must never be
	 * concatenated into SQL.
	 */
	protected String placeholders(int count) {
		if (count <= 0) {
			return "";
		}
		StringBuilder builder = new StringBuilder(count * 2);
		for (int i = 0; i < count; i++) {
			if (i > 0) {
				builder.append(',');
			}
			builder.append('?');
		}
		return builder.toString();
	}


}
