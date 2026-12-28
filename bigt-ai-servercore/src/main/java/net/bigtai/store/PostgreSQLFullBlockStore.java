/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.ordermatch.MatchLastdayResult;
import net.bigtai.params.NetworkParameters;
 

/**
 * <p>
 * A full block store using the PostgresSQL database engine.
 * </p>
 */

public class PostgreSQLFullBlockStore extends DatabaseFullBlockStore {

    private static final String DUPLICATE_KEY_ERROR_CODE = "23505";
 
    public static final String DATABASE_CONNECTION_URL_PREFIX = "jdbc:postgresql://";

    // create table SQL
    private static final String CREATE_SETTINGS_TABLE = "CREATE TABLE settings (\n" 
            + "    name varchar(32) NOT NULL,\n"
            + "    settingvalue BYTEA,\n" 
            + "    CONSTRAINT setting_pk PRIMARY KEY (name)  \n" 
            + ")\n";


    private static final String CREATE_BLOCKS_TABLE = "CREATE TABLE blocks (\n" 
            + "    hash BYTEA NOT NULL,\n"
            + "    height bigint NOT NULL,\n" 
            + "    block BYTEA NOT NULL,\n"
            + "    prevblockhash  BYTEA NOT NULL,\n"
            + "    prevbranchblockhash  BYTEA NOT NULL,\n" 
            + "    blocktype VARCHAR(50) NOT NULL,\n" 
            //reward block chain length is here
            + "    chainlength bigint NOT NULL,\n"
            + "    chainlengthlastupdate bigint NOT NULL,\n"  
            + "    confirmed boolean NOT NULL,\n"
      
            //solid is result of validation of the block, 
            + "    solid bigint NOT NULL,\n"
            + "    inserttime bigint NOT NULL,\n"
            + "    confirmingbeacon BYTEA,\n"
            // R4/R27 retained selector source: signed SlotData slot for BEACON,
            // canonical -1 for every non-BEACON block.
            + "    slot bigint NOT NULL DEFAULT -1,\n"
            + "     PRIMARY KEY (hash) \n" 
            + ") ";

    
    private static final String CREATE_OUTPUT_TABLE = "CREATE TABLE outputs (\n" 
            + "    blockhash BYTEA NOT NULL,\n" 
            + "    hash BYTEA NOT NULL,\n"
            + "    outputindex bigint NOT NULL,\n" 
            + "    coinvalue BYTEA NOT NULL,\n"
            + "    scriptbytes BYTEA NOT NULL,\n" 
            + "    toaddress varchar(255),\n"
            + "    addresstargetable bigint,\n" 
            + "    coinbase boolean,\n" 
            + "    tokenid TEXT,\n" 
            + "    fromaddress varchar(255),\n" 
            + "    memo TEXT,\n"
            + "    minimumsign bigint NOT NULL,\n"
            + "    time bigint,\n" 
            //begin the derived value of the output from block
            //this is for track the spent, spent = true means spenderblock is confirmed
            + "    spent boolean NOT NULL,\n" 
            + "    spenderblockhash  BYTEA,\n"
            //confirmed = the block of this output is confirmed
            + "    confirmed boolean NOT NULL,\n"
            //this is indicator for wallet to minimize conflict, is set for create at spender block
            + "    spendpending boolean NOT NULL,\n" 
            + "    spendpendingtime bigint\n" 
            + "   ) \n";


    //This is table for output with possible multi sign address
    private static final String CREATE_OUTPUT_MULTI_TABLE = "CREATE TABLE outputsmulti (\n"
            + "    hash BYTEA NOT NULL,\n" 
            + "    outputindex bigint NOT NULL,\n"
            + "    toaddress varchar(255) NOT NULL,\n" 
            + "    CONSTRAINT outputsmulti_pk PRIMARY KEY (hash, outputindex, toaddress) \n" 
            + ") \n";

    
    private static final String CREATE_TX_REWARD_TABLE = "CREATE TABLE txreward (\n"
            + "   blockhash BYTEA NOT NULL,\n" 
            + "   confirmed boolean NOT NULL,\n" 
            + "   spent boolean NOT NULL,\n"
            + "   spenderblockhash BYTEA,\n" 
            + "   prevblockhash BYTEA NOT NULL,\n" 
            + "   chainlength bigint NOT NULL,\n" 
            + "   PRIMARY KEY (blockhash) )";

    private static final String CREATE_ORDERS_TABLE = "CREATE TABLE orders (\n"
                // initial issuing block  hash
            + "    blockhash BYTEA NOT NULL,\n" 
                // ZEROHASH if confirmed by order blocks,
                // issuing ordermatch blockhash if issued by ordermatch block
            + "    collectinghash BYTEA NOT NULL,\n" 
            + "    offercoinvalue __MONEY__ NOT NULL,\n" 
            + "    offertokenid TEXT,\n" 
             + "   targetcoinvalue __MONEY__,\n" 
            + "    targettokenid TEXT,\n" 
                // buy or sell
            + "    side varchar(255),\n" 
                // public address
            + "    beneficiaryaddress TEXT,\n" 
                // the pubkey that will receive the targettokens
                // on completion or returned   tokens on cancels 
            + "    beneficiarypubkey BYTEA,\n"
               // order is valid untill this time
            + "    validToTime bigint,\n" 
                // a number used to track operations on the
                // order, e.g. increasing by one when refreshing
                // order is valid after this time
            + "    validFromTime bigint,\n"            
               // order base token
            + "    orderbasetoken TEXT,\n" 
            + "    tokendecimals int ,\n" 
             + "   price __MONEY__,\n" 
            // true iff a order block of this order is confirmed
            + "    confirmed boolean NOT NULL,\n" 
            // true if used by a confirmed  ordermatch block (either
            // returned or used for another orderoutput/output)
            + "    spent boolean NOT NULL,\n" 
            + "    spenderblockhash  BYTEA,\n" 
            + "    CONSTRAINT orders_pk PRIMARY KEY (blockhash, collectinghash) "
            + "  \n" + ") \n";

    private static final String CREATE_ORDER_CANCEL_TABLE = "CREATE TABLE ordercancel (\n"
            + "   blockhash BYTEA NOT NULL,\n" 
            + "   orderblockhash BYTEA NOT NULL,\n"
            + "   confirmed boolean NOT NULL,\n" 
            + "   spent boolean NOT NULL,\n"
            + "   spenderblockhash BYTEA,\n" 
            + "   time bigint NOT NULL,\n"
            + "   PRIMARY KEY (blockhash) )";
    
    private static final String CREATE_MATCHING_TABLE = "CREATE TABLE matching (\n"
            + "    id   SERIAL,\n" 
            + "    txhash varchar(255) NOT NULL,\n"
            + "    tokenid TEXT NOT NULL,\n" 
            + "    basetokenid TEXT NOT NULL,\n" 
            + "    price __MONEY__ NOT NULL,\n"
            + "    executedQuantity __MONEY__ NOT NULL,\n" 
            + "    inserttime bigint NOT NULL,\n"
            // R18/A.6 additive owner columns (nullable; populated at confirm).
            + "    blockhash BYTEA,\n"
            + "    chainlength bigint,\n"
            + "    PRIMARY KEY (id) \n" 
            + ")\n";

    private static final String CREATE_MATCHINGDAILY_TABLE = "CREATE TABLE matchingdaily (\n"
    		   + "    id SERIAL,\n" // Changed AUTO_INCREMENT to SERIAL
    		   + "    matchday varchar(255) NOT NULL,\n"
    		   + "    tokenid TEXT NOT NULL,\n"
    		   + "    basetokenid TEXT NOT NULL,\n"
    		   + "    avgprice __MONEY__ NOT NULL,\n"
    		   + "    totalQuantity __MONEY__ NOT NULL,\n"
    		   + "    highprice __MONEY__ NOT NULL,\n"
    		   + "    lowprice __MONEY__ NOT NULL,\n"
    		   + "    open __MONEY__ NOT NULL,\n"
    		   + "    close __MONEY__ NOT NULL,\n"
    		   + "    matchinterval varchar(255) NOT NULL,\n"
    		   + "    inserttime bigint NOT NULL,\n"
    		   + "    PRIMARY KEY (id) \n"
    		   + ")\n";
    
    private static final String CREATE_MATCHING_LAST_TABLE = "CREATE TABLE matchinglast (\n" 
            + "    id SERIAL PRIMARY KEY,\n"
            + "    txhash varchar(255) NOT NULL,\n"
            + "    tokenid TEXT NOT NULL,\n" 
            + "    basetokenid TEXT NOT NULL,\n" 
            + "    price __MONEY__ NOT NULL,\n"
            + "    executedQuantity __MONEY__ NOT NULL,\n" 
            + "    inserttime bigint NOT NULL,\n"
            + "    token_basetoken_md5 UUID NOT NULL,\n"
            + "    CONSTRAINT matchinglast_unique UNIQUE (token_basetoken_md5)\n"
            + ")\n";
    private static final String CREATE_MATCHING_LAST_DAY_TABLE = "CREATE TABLE matchinglastday (\n" 
            + "    txhash varchar(255) NOT NULL,\n"
            + "    tokenid TEXT NOT NULL,\n" 
            + "    basetokenid TEXT NOT NULL,\n" 
            + "    price __MONEY__ NOT NULL,\n"
            + "    executedQuantity __MONEY__ NOT NULL,\n" 
            + "    inserttime bigint NOT NULL,\n"
            + "    PRIMARY KEY ( tokenid,basetokenid) \n" 
            + ")\n";
    
    private static final String CREATE_TOKENS_TABLE = "CREATE TABLE tokens (\n"
    	    + "    blockhash BYTEA NOT NULL,\n"
    		+ "    confirmed boolean NOT NULL,\n"
    	    + "    tokenid TEXT NOT NULL  ,\n"
    		+ "    tokenindex bigint NOT NULL   ,\n"
    	    + "    amount BYTEA ,\n"
    	    + "    tokenname varchar(100) ,\n"
    	    + "    description varchar(5000) ,\n"
    	    + "    domainname varchar(100) ,\n"
    	    + "    signnumber bigint NOT NULL   ,\n"
    	    + "    tokentype int,\n"   //Removed (11) from int
    	    + "    tokenstop boolean,\n"
    	    + "    prevblockhash BYTEA,\n"
    	    + "    spent boolean NOT NULL,\n"
    	    + "    spenderblockhash  BYTEA,\n"
    	    + "    tokenkeyvalues  BYTEA,\n"
    	    + "    revoked boolean   ,\n"
    	    + "    language char(2)   ,\n"
    	    + "    classification varchar(255)   ,\n"
    	    + "    domainpredblockhash varchar(255) NOT NULL,\n"
    	    + "    decimals int ,\n"
    	    + "    PRIMARY KEY (blockhash) \n)";
    // Helpers
    private static final String CREATE_MULTISIGNADDRESS_TABLE = "CREATE TABLE multisignaddress (\n"
    	    + "    id SERIAL PRIMARY KEY,\n"
    	    + "    blockhash BYTEA NOT NULL,\n"
    	    + "    tokenid TEXT NOT NULL  ,\n"
    	    + "    address varchar(255),\n"
    	    + "    pubKeyHex TEXT,\n"
    	    + "    posIndex int,\n"
    	    + "    tokenHolder int NOT NULL DEFAULT 0\n"
    	    + ")";
    private static final String CREATE_MULTISIGNADDRESS_UNIQ_INDEX = "CREATE UNIQUE INDEX multisignaddress_uniq ON multisignaddress (blockhash, md5(tokenid), md5(pubKeyHex))";
    private static final String CREATE_MULTISIGNADDRESS_TOKENID_INDEX = "CREATE INDEX multisignaddress_tokenid_idx ON multisignaddress (md5(tokenid))";

 
    private static final String CREATE_MULTISIGN_TABLE = "CREATE TABLE multisign (\n"
    	    + "    id varchar(255) NOT NULL  ,\n"
    	    + "    tokenid TEXT NOT NULL  ,\n"
    	    + "    tokenindex bigint NOT NULL   ,\n"
    	    + "    address varchar(255),\n"
    	    + "    blockhash  BYTEA NOT NULL,\n"
    	    + "    sign int NOT NULL,\n" // Removed (11) from int
    	    + "    PRIMARY KEY (id) \n)";

    private static final String CREATE_PAYMULTISIGN_TABLE = "CREATE TABLE paymultisign (\n"
            + "    orderid varchar(255) NOT NULL  ,\n" 
            + "    tokenid TEXT NOT NULL  ,\n"
            + "    toaddress varchar(255) NOT NULL,\n" 
            + "    blockhash BYTEA NOT NULL,\n"
            + "    amount BYTEA ,\n" 
            + "    minsignnumber bigint,\n" 
            + "    outputHashHex varchar(255) ,\n"
            + "    outputindex bigint ,\n" + "    PRIMARY KEY (orderid) \n)";

    private static final String CREATE_PAYMULTISIGNADDRESS_TABLE = "CREATE TABLE paymultisignaddress (\n"
            + "    id SERIAL PRIMARY KEY,\n"
            + "    orderid varchar(255) NOT NULL  ,\n" 
            + "    pubKey TEXT,\n" 
            + "    sign int NOT NULL,\n"
            + "    signIndex int NOT NULL,\n" 
            + "    signInputData BYTEA\n"
            + ")";
    //aggregate of utxo for view only
    private static final String CREATE_ACCOUNT_TABLE = "CREATE TABLE accountBalance (\n" 
            + "    id SERIAL PRIMARY KEY,\n"
            + "    address varchar(255),\n"
            + "    tokenid TEXT,\n" 
            + "    coinvalue BYTEA NOT NULL,\n" 
            + "    time bigint,\n" 
            + "    lastblockhash  BYTEA NOT NULL,\n" 
            + "    address_tokenid_md5 UUID NOT NULL,\n"
            + "    CONSTRAINT account_unique UNIQUE (address_tokenid_md5)\n"
            + "   ) \n";

    
    private static final String CREATE_USERDATA_TABLE = "CREATE TABLE userdata (\n"
            + "    id SERIAL PRIMARY KEY,\n"
            + "    blockhash BYTEA NOT NULL,\n" 
            + "    dataclassname varchar(255) NOT NULL,\n"
            + "    data BYTEA NOT NULL,\n" 
            + "    pubKey TEXT,\n" 
            + "    blocktype bigint\n"
            + ")";

 
    private static final String CREATE_POS_STATE_TABLE = "CREATE TABLE pos_state (\n"
            + "    id SERIAL PRIMARY KEY,\n"
            + "    service VARCHAR(64) NOT NULL,\n"
            + "    key TEXT NOT NULL,\n"
            + "    value BYTEA,\n"
            + "    service_key_md5 UUID NOT NULL,\n"
            + "    CONSTRAINT pos_state_unique UNIQUE (service_key_md5)\n"
            + ")";

    // Node-local snapshot import staging (A.10, R24). Created in every store
    // implementing the import capability; never in the root or imported, never
    // deleted by time cleanup.
    private static final String CREATE_SNAPSHOT_STAGING_TABLE = "CREATE TABLE IF NOT EXISTS snapshot_staging (\n"
            + "    snapshot_id BYTEA NOT NULL,\n"
            + "    store_name VARCHAR(64) NOT NULL,\n"
            + "    domain VARCHAR(64) NOT NULL,\n"
            + "    row_ordinal BIGINT NOT NULL,\n"
            + "    leaf_key BYTEA NOT NULL,\n"
            + "    leaf_value BYTEA NOT NULL,\n"
            + "    row_hash BYTEA NOT NULL,\n"
            + "    PRIMARY KEY (snapshot_id, store_name, domain, leaf_key)\n"
            + ")";

    private static final String CREATE_SNAPSHOT_APPLY_STATE_TABLE = "CREATE TABLE IF NOT EXISTS snapshot_apply_state (\n"
            + "    store_name VARCHAR(64) PRIMARY KEY,\n"
            + "    applied_snapshot_id BYTEA NOT NULL,\n"
            + "    applied_checkpoint_hash BYTEA NOT NULL,\n"
            + "    applied_checkpoint_chainlength BIGINT NOT NULL\n"
            + ")";

    private static final String CREATE_ATTESTATION_VOTES_TABLE = "CREATE TABLE attestation_votes (\n"
            + "    id SERIAL PRIMARY KEY,\n"
            + "    blockhash BYTEA NOT NULL,\n"
            + "    pubkey BYTEA NOT NULL,\n"
            + "    weight BIGINT NOT NULL,\n"
            + "    slot BIGINT NOT NULL,\n"
            + "    inserted TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
            + "    pubkey_blockhash_md5 UUID NOT NULL,\n"
            + "    CONSTRAINT attestation_votes_unique UNIQUE (pubkey_blockhash_md5)\n"
            + ")";

    private static final String CREATE_STAKE_DEPOSITS_TABLE = "CREATE TABLE stake_deposits (\n"
    		+ "    id SERIAL PRIMARY KEY,\n"
    		+ "    pubkey BYTEA NOT NULL,\n"
    		+ "    amount BIGINT NOT NULL,\n"
    		+ "    withdrawal_credentials BYTEA,\n"
    		+ "    activated_epoch BIGINT DEFAULT -1,\n"
    		+ "    slashed BOOLEAN DEFAULT FALSE,\n"
    		+ "    exiting BOOLEAN DEFAULT FALSE,\n"
    		+ "    withdrawable_epoch BIGINT DEFAULT -1,\n"
    		+ "    blockhash BYTEA,\n"
    		+ "    txhash BYTEA,\n"
    		+ "    refund_lock BOOLEAN DEFAULT FALSE,\n"
            + "    randao_commitment BYTEA,\n"
    		+ "    pubkey_md5 UUID NOT NULL,\n"
    		+ "    CONSTRAINT stake_deposits_unique UNIQUE (pubkey_md5)\n"
    		+ ")";

    /**
     * C6: one row per bonded output. Additive table: {@code stake_deposits}
     * stays the aggregate a validator is selected by, so a rollback (drop this
     * table) restores the legacy read paths without a destructive ALTER.
     */
    private static final String CREATE_STAKE_BONDS_TABLE = "CREATE TABLE IF NOT EXISTS stake_bonds (\n"
            + "    blockhash BYTEA NOT NULL,\n"
            + "    txhash BYTEA NOT NULL,\n"
            + "    outputindex bigint NOT NULL,\n"
            + "    pubkey BYTEA NOT NULL,\n"
            + "    amount bigint NOT NULL,\n"
            + "    activated_epoch bigint NOT NULL DEFAULT -1,\n"
            + "    burned_at bigint DEFAULT NULL,\n"
            + "    burned_by bytea DEFAULT NULL,\n"
            + "    PRIMARY KEY (blockhash, txhash, outputindex)\n"
            + ")";

    private static final String CREATE_STAKE_BONDS_PUBKEY_INDEX =
            "CREATE INDEX IF NOT EXISTS stake_bonds_pubkey_idx ON stake_bonds (pubkey)";

    /**
     * VAL-N12: durable spend index. The outpoint is the primary key; a spend is
     * recorded once (earliest confirmation wins) and removed only by the
     * matching unconfirm or by the same below-finality prune that drops the
     * spent output. It exists so a deep spend stays visible after the spender's
     * bytes are blanked by {@code fullpruned} and after the 40-beacon reward
     * window has moved on.
     */
    private static final String CREATE_SPEND_INDEX_TABLE = "CREATE TABLE IF NOT EXISTS spend_index (\n"
            + "    hash BYTEA NOT NULL,\n"
            + "    outputindex bigint NOT NULL,\n"
            + "    blockhash BYTEA NOT NULL,\n"
            + "    spenderblockhash BYTEA NOT NULL,\n"
            + "    confirmedchainlength bigint NOT NULL,\n"
            + "    confirmingbeacon BYTEA NOT NULL,\n"
            + "    PRIMARY KEY (hash, outputindex, blockhash, confirmingbeacon)\n"
            + ")";

    private static final String CREATE_SPEND_INDEX_SPENDER_INDEX =
            "CREATE INDEX IF NOT EXISTS spend_index_spender_idx ON spend_index (spenderblockhash)";

    /**
     * C2 (latest review): every branch that burned one bond. The single
     * {@code stake_bonds.burned_by} column can only hold the newest writer, so
     * a burn on a competing branch would otherwise be lost.
     */
    private static final String CREATE_STAKE_BOND_BURNS_TABLE = "CREATE TABLE IF NOT EXISTS stake_bond_burns (\n"
            + "    blockhash BYTEA NOT NULL,\n"
            + "    txhash BYTEA NOT NULL,\n"
            + "    outputindex bigint NOT NULL,\n"
            + "    burned_by BYTEA NOT NULL,\n"
            + "    burned_at bigint NOT NULL,\n"
            + "    PRIMARY KEY (blockhash, txhash, outputindex, burned_by)\n"
            + ")";

    private static final String CREATE_BATCHBLOCK_TABLE = "CREATE TABLE batchblock (\n"
    		+ "    hash BYTEA NOT NULL,\n"
    		+ "    block BYTEA NOT NULL,\n"
    		+ "    inserttime TIMESTAMP NOT NULL,\n"
    		+ "   CONSTRAINT batchblock_pk PRIMARY KEY (hash)  \n"
    		+ ")";
    private static final String CREATE_TRANSACTIONSTATUS_TABLE = "CREATE TABLE transactionstatus (\n"
            + "    txhash BYTEA NOT NULL,\n"
            + "    status varchar(20) NOT NULL,\n"
            + "    blockhash BYTEA,\n"
            + "    chainlength bigint,\n"
            + "    address varchar(64),\n"
            + "    createdtime bigint NOT NULL,\n"
            + "    updatedtime bigint NOT NULL,\n"
            + "    CONSTRAINT transactionstatus_pk PRIMARY KEY (txhash)\n"
            + ")";
    private static final String CREATE_SUBTANGLE_PERMISSION_TABLE = "CREATE TABLE subtangle_permission (\n"
            + "    pubkey varchar(255) NOT NULL,\n" 
            + "    userdataPubkey varchar(255) NOT NULL,\n"
            + "    status varchar(255) NOT NULL,\n"
            + "   CONSTRAINT subtangle_permission_pk PRIMARY KEY (pubkey)  \n" 
            + ")";

        
    /*
     * indicate of a server created block
     */
    private static final String CREATE_MYSERVERBLOCKS_TABLE = "CREATE TABLE myserverblocks (\n"
            + "    prevhash BYTEA NOT NULL,\n" 
            + "    hash BYTEA NOT NULL,\n" 
            + "    inserttime bigint,\n"
            + "    CONSTRAINT myserverblocks_pk PRIMARY KEY (prevhash, hash)  \n" 
            + ")";
    
 
    
    private static final String CREATE_ACCESS_PERMISSION_TABLE = 
            "CREATE TABLE access_permission (\n"
          + "   accessToken varchar(255) ,\n" 
          + "   pubKey TEXT,\n"
          + "   refreshTime bigint,\n"
          + "   PRIMARY KEY (accessToken) )";
    
    private static final String CREATE_ACCESS_GRANT_TABLE = 
            "CREATE TABLE access_grant (\n"
          + "   address varchar(255),\n"
          + "   createTime bigint,\n"
          + "   PRIMARY KEY (address) )";

    

    private static final String CREATE_CHAINBLOCKQUEUE_TABLE = "CREATE TABLE chainblockqueue (\n" 
            + "    hash BYTEA NOT NULL,\n" 
            + "    block BYTEA NOT NULL,\n" 
            + "    chainlength bigint NOT NULL,\n " 
            + "    orphan boolean,\n " 
            + "    inserttime bigint NOT NULL,\n"
            + "    parent BYTEA,\n"
            + "    source BYTEA,\n"
            + "    qpriority integer DEFAULT 1,\n"
            + "    CONSTRAINT chainblockqueue_pk PRIMARY KEY (hash)  \n" + ") \n";
    private static final String CREATE_LOCKOBJECT_TABLE = "CREATE TABLE lockobject (\n" 
            + "    lockobjectid varchar(255) NOT NULL,\n"  
            + "    locktime bigint NOT NULL,\n"
            + "    CONSTRAINT lockobject_pk PRIMARY KEY (lockobjectid)  \n" + ") \n";

    private static final String CREATE_ANCHOR_TABLE = "CREATE TABLE IF NOT EXISTS anchor (\n"
            + "    chainId varchar(255) NOT NULL,\n"
            + "    eventId varchar(255),\n"
            + "    l1RewardHeadHash varchar(255) NOT NULL,\n"
            + "    l1Height bigint NOT NULL,\n"
            + "    confirmedRoot varchar(255),\n"
            + "    signatureHex TEXT,\n"
            + "    signatureHexList TEXT,\n"
            + "    spvProofHex TEXT,\n"
            + "    burnJson TEXT,\n"
            + "    blockHash varchar(255) NOT NULL,\n"
            + "    confirmed boolean NOT NULL DEFAULT false,\n"
            + "    PRIMARY KEY (blockHash)\n)";

    private static final String CREATE_VAULT_TABLE = "CREATE TABLE IF NOT EXISTS vault (\n"
            + "    chainId varchar(255) NOT NULL,\n"
            + "    utxoBlockHash varchar(255) NOT NULL,\n"
            + "    utxoIndex bigint NOT NULL,\n"
            + "    pegInBlockHash varchar(255),\n"
            + "    amount bigint NOT NULL,\n"
            + "    tokenIdHex TEXT,\n"
            + "    ownerAddress varchar(255),\n"
            + "    spent boolean NOT NULL DEFAULT false,\n"
            + "    PRIMARY KEY (chainId, utxoBlockHash, utxoIndex)\n)";

    // Some indexes to speed up stuff
    private static final String CREATE_OUTPUTS_BRIN_INDEX = "CREATE INDEX outputs_blockhash_brin_idx ON outputs USING brin(blockhash) WITH (pages_per_range=32) ";
    private static final String CREATE_OUTPUTS_ADDRESS_MULTI_INDEX = "CREATE INDEX outputs_hash_index_toaddress_idx ON outputs (hash, outputindex, toaddress) ";
    // Matches the batched outpoint lookup predicate
    // (outputs.hash, outputs.outputindex, outputs.blockhash) IN (...), so the
    // conflict prefetch and confirm reads use the index instead of a seq scan.
    private static final String CREATE_OUTPUTS_HASH_INDEX = "CREATE INDEX IF NOT EXISTS outputs_hash_blockhash_idx ON outputs (hash, outputindex, blockhash) ";
    // `outputs` is the only table without a primary key, so duplicateInsert()'s
    // "ON CONFLICT DO NOTHING" was a silent no-op there: every re-connect of an
    // already-indexed block appended another copy of the same outpoint and every
    // balance/spend-candidate query summed the copies (2026-10-03 prod audit of
    // the ORDER chain: 62132 duplicated outpoints, up to 204 copies, 13944 extra
    // spendable BC rows). One row per (hash, outputindex, blockhash) makes the
    // conflict clause real; blockhash is NOT NULL in the table DDL.
    private static final String CREATE_OUTPUTS_UNIQUE_INDEX = "CREATE UNIQUE INDEX IF NOT EXISTS outputs_hash_outputindex_blockhash_uniq ON outputs (hash, outputindex, blockhash) ";
    // One-time cleanup that has to run BEFORE the unique index can be built on
    // an existing database. Keep one copy per outpoint, preferring the copy that
    // shows the outpoint consumed (spent / spend-pending / spender known) so the
    // migration can never resurrect a spent output as spendable. The copies are
    // otherwise byte-identical (verified against prod: 62131 of 62132 groups).
    private static final String DEDUPE_OUTPUTS_SQL = "DELETE FROM outputs WHERE ctid IN (SELECT ctid FROM (SELECT ctid, row_number() OVER ("
            + " PARTITION BY hash, outputindex, blockhash ORDER BY spent DESC, spendpending DESC,"
            + " (spenderblockhash IS NOT NULL) DESC, ctid) rn FROM outputs) ranked WHERE rn > 1) ";
    private static final String CREATE_OUTPUTS_TOADDRESS_INDEX = "CREATE INDEX outputs_toaddress_idx ON outputs (toaddress) ";
    
    private static final String CREATE_PREVBRANCH_HASH_INDEX = "CREATE INDEX blocks_prevbranchblockhash_idx ON blocks (prevbranchblockhash) ";
    private static final String CREATE_PREVTRUNK_HASH_INDEX = "CREATE INDEX blocks_prevblockhash_idx ON blocks (prevblockhash) ";
    
    private static final String CREATE_ORDERS_COLLECTINGHASH_TABLE_INDEX = "CREATE INDEX orders_collectinghash_idx ON orders (collectinghash) ";
    private static final String CREATE_BLOCKS_CHAINLENGTH_INDEX = "CREATE INDEX blocks_chainlength_idx ON blocks (chainlength)   ";
    private static final String CREATE_BLOCKS_HEIGHT_INDEX = "CREATE INDEX blocks_height_idx ON blocks (height)   ";
    private static final String CREATE_BLOCKS_SOLID_HEIGHT_INDEX = "CREATE INDEX blocks_solid_height_idx ON blocks (solid, height)   ";
    private static final String CREATE_TXREARD_CHAINLENGTH_INDEX = "CREATE INDEX txreard_chainlength_idx ON txreward (chainlength, confirmed)  ";
    /**
     * K3 (2026-12-07 review): a chain position can have at most ONE confirmed
     * reward block. Two confirmed siblings at the same chainlength break the
     * single-path assumption in {@code descendsFrom}; the sync worker and the
     * chain driver both connect, so the invariant is also enforced here.
     * Partial on {@code confirmed} so parallel (unconfirmed) branches may share
     * a chainlength, as they legitimately do before fork choice decides.
     */
    private static final String CREATE_TXREWARD_CANONICAL_UNIQ_INDEX =
            "CREATE UNIQUE INDEX IF NOT EXISTS txreward_chainlength_confirmed_uniq ON txreward (chainlength) WHERE confirmed";
    private static final String CREATE_TXREWARD_PREVBLOCKHASH_INDEX = "CREATE INDEX IF NOT EXISTS txreward_prevblockhash_idx ON txreward (prevblockhash, blockhash)  ";
    private static final String CREATE_ORDERS_SPENT_TABLE_INDEX = "CREATE INDEX orders_spent_idx ON orders (confirmed, spent) ";
    private static final String CREATE_MATCHING_TOKEN_TABLE_INDEX = "CREATE INDEX matching_inserttime_idx ON matching (inserttime) ";
      
    private static final String CREATE_TOKEN_TOKENID_TABLE_INDEX = "CREATE INDEX tokens_tokenid_idx ON tokens (md5(tokenid)) ";
    private static final String CREATE_BLOCKS_CHAINLENGTH_CONFIRMED_INDEX = "CREATE INDEX blocks_chainlength_confirmed_idx ON blocks (chainlength, confirmed)   ";

    // pos_state keys are multi-KB TOAST values, above the btree row-size
    // limit: the whole key cannot be indexed, so equality reads go through
    // md5(key) and prefix reads through the (service, key-head) index.
    private static final String CREATE_POS_STATE_MD5KEY_INDEX = "CREATE INDEX IF NOT EXISTS pos_state_md5key_idx ON pos_state (md5(key)) ";
    private static final String CREATE_POS_STATE_SERVICE_KEYHEAD_INDEX = "CREATE INDEX IF NOT EXISTS pos_state_service_keyhead_idx ON pos_state (service, (left(key, "
            + POS_STATE_KEY_HEAD_LEN + ")) text_pattern_ops) ";
    
    
  
    public PostgreSQLFullBlockStore(NetworkParameters params, Connection conn )  {
        super(  params,   conn);
    }

    @Override
    protected String getDuplicateKeyErrorCode() {
        return DUPLICATE_KEY_ERROR_CODE;
    }

    protected String	duplicateInsert() {
		return " ON CONFLICT DO NOTHING ";
	}
	
    @Override
    protected List<String> getCreateTablesSQL() {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.addAll( getCreateTablesSQL1());
        sqlStatements.addAll( getCreateTablesSQL2());
        return sqlStatements;
    }

    protected List<String> getCreateTablesSQL1() {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_BLOCKS_TABLE); 
        sqlStatements.add(CREATE_OUTPUT_TABLE);
        sqlStatements.add(CREATE_OUTPUT_MULTI_TABLE);
        sqlStatements.add(CREATE_TOKENS_TABLE);
        // The reward pipeline (epoch rewards via generateOrderMatching) reads
        // the order book on every layer, so the order tables are always created.
        sqlStatements.add(money(CREATE_MATCHING_TABLE));
        sqlStatements.add(CREATE_MULTISIGNADDRESS_TABLE); 
        sqlStatements.add(CREATE_MULTISIGN_TABLE);
        sqlStatements.add(CREATE_TX_REWARD_TABLE);
        sqlStatements.add(CREATE_USERDATA_TABLE);
        sqlStatements.add(CREATE_PAYMULTISIGN_TABLE);
        sqlStatements.add(CREATE_PAYMULTISIGNADDRESS_TABLE);
        sqlStatements.add(CREATE_ORDER_CANCEL_TABLE);
        sqlStatements.add(CREATE_STAKE_DEPOSITS_TABLE);
        sqlStatements.add(CREATE_STAKE_BONDS_TABLE);
        sqlStatements.add(CREATE_STAKE_BONDS_PUBKEY_INDEX);
        sqlStatements.add(CREATE_STAKE_BOND_BURNS_TABLE);
        sqlStatements.add(CREATE_SPEND_INDEX_TABLE);
        sqlStatements.add(CREATE_SPEND_INDEX_SPENDER_INDEX);
        sqlStatements.add(CREATE_ATTESTATION_VOTES_TABLE);
        sqlStatements.add(CREATE_POS_STATE_TABLE);
        sqlStatements.add(CREATE_SNAPSHOT_STAGING_TABLE);
        sqlStatements.add(CREATE_SNAPSHOT_APPLY_STATE_TABLE);
        sqlStatements.add(CREATE_BATCHBLOCK_TABLE);
        sqlStatements.add(CREATE_TRANSACTIONSTATUS_TABLE);
        sqlStatements.add(CREATE_SUBTANGLE_PERMISSION_TABLE);
        sqlStatements.add(money(CREATE_ORDERS_TABLE));
        sqlStatements.add(CREATE_MYSERVERBLOCKS_TABLE);
        sqlStatements.add(CREATE_SETTINGS_TABLE);
 
        sqlStatements.add(money(CREATE_MATCHING_LAST_TABLE));
        sqlStatements.add(money(CREATE_MATCHING_LAST_DAY_TABLE));
        sqlStatements.add(CREATE_ANCHOR_TABLE);
        sqlStatements.add(CREATE_VAULT_TABLE);
        // Existing databases do NOT run this list (see tablesExists()); new
        // columns are added by ensureAdditiveColumns() from updateDatabse().
        return sqlStatements;
    }

    protected List<String> getCreateTablesSQL2() {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_ACCESS_PERMISSION_TABLE);
        sqlStatements.add(CREATE_ACCESS_GRANT_TABLE);
        sqlStatements.add(CREATE_CHAINBLOCKQUEUE_TABLE);
        sqlStatements.add(CREATE_LOCKOBJECT_TABLE);
        sqlStatements.add(money(CREATE_MATCHINGDAILY_TABLE));
        sqlStatements.add(CREATE_ACCOUNT_TABLE);
        return sqlStatements;
    }

 
    public  void updateDatabse() throws BlockStoreException, SQLException  {
    
       byte[] settingValue = getSettingValue("version");
       String ver = "";
       if(settingValue!=null) ver= new String(settingValue);
       
       if("03".equals(ver)) {
           updateTables(getCreateTablesSQL2());
           updateTables(getCreateIndexesSQL2());
           dbupdateversion("05");
       }
       if("05".equals(ver)) {
           List<String> anchorTable = new ArrayList<String>();
           anchorTable.add(CREATE_ANCHOR_TABLE);
           updateTables(anchorTable);
           dbupdateversion("06");
       }
       if("06".equals(ver)) {
           List<String> vaultTable = new ArrayList<String>();
           vaultTable.add(CREATE_VAULT_TABLE);
           updateTables(vaultTable);
           dbupdateversion("07");
       }
        if("07".equals(ver)) {
            List<String> posStateIndexes = new ArrayList<String>();
            posStateIndexes.add(CREATE_POS_STATE_MD5KEY_INDEX);
            posStateIndexes.add(CREATE_POS_STATE_SERVICE_KEYHEAD_INDEX);
            updateTables(posStateIndexes);
            dbupdateversion("08");
        }
        ensureContractTables();
        ensureSnapshotTables();
        ensureOutputsUniqueIndex();
        ensureAdditiveColumns();
        ensureMoneyColumns();
        // K3: at most one confirmed reward block per chainlength.
        ensureTxRewardCanonicalIndex();
        // C6: additive table, so it must also be created on an EXISTING database.
        // getCreateTablesSQL() only runs when `settings` is absent.
        ensureStakeBondsTable();
        // B0/H5: the burn position column is added AFTER the table exists, or a
        // fresh database fails the ALTER before the CREATE.
        ensureColumn("stake_bonds", "burned_at", "bigint");
        // C2: the burning block identifies the branch the burn belongs to.
        ensureColumn("stake_bonds", "burned_by", "bytea");
        ensureStakeBondBurnsTable();
        // VAL-N12: additive spend index (see ensureStakeBondsTable for the
        // existing-database reasoning).
        ensureSpendIndexTable();
        // 2026-12-19 review: the anchor record is identified by its CONTAINING
        // block, not (chainId, l1Height). A copied anchor at the same height could
        // otherwise flip the original record. Existing databases still carry the
        // old primary key; replace it and key on the block hash.
        ensureAnchorRecordKey();

     }

    /**
     * Idempotent: drop a primary key on (chainid, l1height) and key the table on
     * the containing block hash instead. New databases already have it.
     */
    protected void ensureAnchorRecordKey() throws BlockStoreException, SQLException {
        try (java.sql.PreparedStatement probe = getConnection().prepareStatement(
                "SELECT 1 FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid "
                        + "WHERE t.relname = 'anchor' AND c.contype = 'p' "
                        + "AND (SELECT array_agg(a.attname ORDER BY a.attname) FROM pg_attribute a "
                        + "WHERE a.attrelid = t.oid AND a.attnum = ANY(c.conkey)) "
                        + "= ARRAY['chainid','l1height']::name[]")) {
            try (java.sql.ResultSet rs = probe.executeQuery()) {
                if (!rs.next()) {
                    return; // already keyed elsewhere (or no table yet)
                }
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add("ALTER TABLE anchor DROP CONSTRAINT anchor_pkey");
        sqlStatements.add("CREATE UNIQUE INDEX IF NOT EXISTS anchor_blockhash_uq ON anchor (blockhash)");
        updateTables(sqlStatements);
    }

    /** VAL-N12: create the durable {@code spend_index} table on an existing database. */
    protected void ensureSpendIndexTable() throws BlockStoreException, SQLException {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_SPEND_INDEX_TABLE);
        sqlStatements.add(CREATE_SPEND_INDEX_SPENDER_INDEX);
        updateTables(sqlStatements);
        // N7: an existing database predates the per-beacon key column. The old
        // primary key still exists; the insert uses ON CONFLICT DO NOTHING, and
        // a null beacon is treated as missing state by the reader.
        ensureColumn("spend_index", "confirmingbeacon", "bytea");
    }

    /** C2: additive burn history table (one row per burning branch). */
    protected void ensureStakeBondBurnsTable() throws BlockStoreException, SQLException {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_STAKE_BOND_BURNS_TABLE);
        updateTables(sqlStatements);
    }

    /**
     * C6: create the additive {@code stake_bonds} table on an existing database.
     * Idempotent (IF NOT EXISTS) so a half-applied migration simply retries on
     * the next open, like every other {@code ensure*} probe.
     */
    protected void ensureStakeBondsTable() throws BlockStoreException, SQLException {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_STAKE_BONDS_TABLE);
        sqlStatements.add(CREATE_STAKE_BONDS_PUBKEY_INDEX);
        updateTables(sqlStatements);
    }

    /**
     * R24/A.10: create the Node-local snapshot staging and applied-marker
     * tables on an existing database. Module stores share this
     * {@code updateDatabse()} (Order/Contract call {@code super}), so the one
     * hook provisions every store implementing snapshot import.
     */
    protected void ensureSnapshotTables() throws BlockStoreException, SQLException {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_SNAPSHOT_STAGING_TABLE);
        sqlStatements.add(CREATE_SNAPSHOT_APPLY_STATE_TABLE);
        updateTables(sqlStatements);
    }

    /**
     * Additive-column migrations for a database created by an earlier release.
     *
     * <p>
     * {@link #getCreateTablesSQL()} runs ONLY when the database is brand new
     * ({@code tablesExists()} is false), so a column added to a CREATE TABLE
     * statement never reaches a running store. Every new column must also be
     * ensured here, or the upgraded server reads it from {@code SELECT *} and
     * fails with "column ... was not found" (prod L0, 2026-11-17:
     * {@code stake_deposits.refund_lock}). Each column is probed separately so
     * a skipped or half-applied migration retries on the next start.
     */
    protected void ensureAdditiveColumns() throws BlockStoreException, SQLException {
        ensureColumn("vault", "pegInBlockHash", "varchar(255)");
        ensureColumn("anchor", "signatureHexList", "TEXT");
        ensureColumn("stake_deposits", "refund_lock", "BOOLEAN DEFAULT FALSE");
        ensureColumn("stake_deposits", "randao_commitment", "BYTEA");
        // N9: the confirming beacon lets a re-confirmation tell a same-branch
        // idempotent re-reference (keep the earliest position) from a reorg
        // re-confirmation on the winning branch (take the new position).
        ensureColumn("blocks", "confirmingbeacon", "bytea");
        ensureColumn("blocks", "slot", "bigint NOT NULL DEFAULT -1");
        // R18/A.6 additive matching owner columns (nullable; confirm-time
        // writes populate them, legacy rows stay NULL).
        ensureColumn("matching", "blockhash", "bytea");
        ensureColumn("matching", "chainlength", "bigint");
        ensureColumn("chainblockqueue", "parent", "bytea");
        ensureColumn("chainblockqueue", "source", "bytea");
        ensureColumn("chainblockqueue", "qpriority", "integer DEFAULT 1");
    }

    /**
     * Widening of money columns from bigint to numeric(78,0). Amounts are
     * BigInteger in the wire format and the Java model (Coin/UTXO, order
     * values, match quantities); a 64-bit column would silently truncate them.
     * The widening is lossless and idempotent, and runs on every store open so
     * a half-applied migration retries.
     */
    /** Money columns are widened on L1 ORDER only; L0's tables stay bigint. */
    private boolean isOrderChain() {
        return params != null && "ordermatch".equals(params.getChainId());
    }

    /** Replace the money placeholder in a CREATE TABLE string for this chain. */
    private String money(String ddl) {
        return ddl.replace("__MONEY__", isOrderChain() ? "numeric(78,0)" : "bigint");
    }

    protected void ensureMoneyColumns() throws BlockStoreException, SQLException {
        if (!isOrderChain()) {
            return;
        }
        ensureNumericColumn("orders", "offercoinvalue");
        ensureNumericColumn("orders", "targetcoinvalue");
        ensureNumericColumn("orders", "price");
        ensureNumericColumn("matching", "executedquantity");
        ensureNumericColumn("matching", "price");
        ensureNumericColumn("matchinglast", "executedquantity");
        ensureNumericColumn("matchinglast", "price");
        ensureNumericColumn("matchinglastday", "executedquantity");
        ensureNumericColumn("matchinglastday", "price");
        ensureNumericColumn("matchingdaily", "totalquantity");
        ensureNumericColumn("matchingdaily", "avgprice");
        ensureNumericColumn("matchingdaily", "highprice");
        ensureNumericColumn("matchingdaily", "lowprice");
        ensureNumericColumn("matchingdaily", "open");
        ensureNumericColumn("matchingdaily", "close");
    }

    private void ensureNumericColumn(String table, String column) throws BlockStoreException, SQLException {
        String type = columnDataType(table, column);
        if (type == null || "numeric".equalsIgnoreCase(type)) {
            return;
        }
        List<String> sqlStatements = new ArrayList<String>();
        // Table/column names are compile-time constants, never user input.
        sqlStatements.add("ALTER TABLE " + table + " ALTER COLUMN " + column
                + " TYPE numeric(78,0) USING " + column + "::numeric");
        updateTables(sqlStatements);
        log.info("schema: widened {}.{} from {} to numeric(78,0)", table, column, type);
    }

    private String columnDataType(String table, String column) throws SQLException {
        try (PreparedStatement s = getConnection().prepareStatement(
                "SELECT data_type FROM information_schema.columns"
                        + " WHERE table_schema = current_schema() AND table_name = ? AND column_name = ?")) {
            s.setString(1, table);
            s.setString(2, column);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void ensureColumn(String table, String column, String ddl)
            throws BlockStoreException, SQLException {
        if (columnExists(table, column)) {
            return;
        }
        List<String> sqlStatements = new ArrayList<String>();
        // The table/column names are compile-time constants, never user input.
        sqlStatements.add("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS " + column + " " + ddl);
        updateTables(sqlStatements);
        log.info("schema: added {}.{}", table, column);
    }

    protected boolean columnExists(String table, String column) throws SQLException {
        // CREATE TABLE/ALTER TABLE write unquoted identifiers lowercased, while
        // the Java-side names keep camelCase (pegInBlockHash, signatureHexList).
        // Compare case-insensitively so the probe matches what PostgreSQL stored.
        try (PreparedStatement ps = getConnection().prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_schema = current_schema()"
                        + " AND lower(table_name) = lower(?) AND lower(column_name) = lower(?)")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Hook for contract-capable stores (l1-order / l1-contract) to provision
     * their own schema on an existing database. The core store has no contract
     * tables to migrate.
     */
    protected void ensureContractTables() throws BlockStoreException, SQLException {
    }

    protected boolean tableExists(String tableName) throws SQLException {
        try (PreparedStatement ps = getConnection()
                .prepareStatement("SELECT 1 FROM pg_class WHERE relname = ? AND relkind IN ('r', 'p')")) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Dedupe + uniquely index {@code outputs} on databases that predate the
     * constraint. Deliberately keyed off the index's presence rather than the
     * settings version: the version chain above advances one step per startup,
     * and a half-applied migration must retry on the next start instead of
     * leaving {@code outputs} unconstrained (where duplicateInsert() silently
     * does nothing again). No-op once the index exists — the probe is a
     * pg_indexes lookup.
     */
    protected void ensureOutputsUniqueIndex() throws BlockStoreException, SQLException {
        if (indexExists("outputs_hash_outputindex_blockhash_uniq")) {
            return;
        }
        updateTables(outputsMigrationSQL());
        log.info("outputs: removed duplicated outpoint rows and created "
                + "outputs_hash_outputindex_blockhash_uniq");
    }

    /**
     * K3: guard the canonical-chain invariant {@code txreward(chainlength)
     * WHERE confirmed} is unique. Idempotent and probed by index name.
     *
     * <p>On a database that already contains two confirmed siblings the index
     * build fails. That pre-existing corruption must not abort startup (the
     * node still needs to run and repair), so it is reported loudly and the
     * application-level chain lock remains the primary guard; the next clean
     * start retries the index.
     */
    protected void ensureTxRewardCanonicalIndex() throws BlockStoreException, SQLException {
        if (indexExists("txreward_chainlength_confirmed_uniq")) {
            return;
        }
        List<String> sql = new ArrayList<String>();
        sql.add(CREATE_TXREWARD_CANONICAL_UNIQ_INDEX);
        try {
            updateTables(sql);
            log.info("schema: ensured unique confirmed txreward chainlength index");
        } catch (SQLException e) {
            log.error("schema: could not create txreward_chainlength_confirmed_uniq; "
                    + "existing database already has two confirmed reward rows at one chainlength. "
                    + "The chain lock still serialises connect passes; resolve the duplicate and restart.", e);
        }
    }

    protected boolean indexExists(String indexName) throws SQLException {
        try (PreparedStatement ps = getConnection().prepareStatement(
                "SELECT 1 FROM pg_indexes WHERE indexname = ?")) {
            ps.setString(1, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Dedupe first, then the unique index — order matters: the index build fails on duplicates. */
    protected List<String> outputsMigrationSQL() {
        List<String> sql = new ArrayList<String>();
        sql.add(DEDUPE_OUTPUTS_SQL);
        sql.add(CREATE_OUTPUTS_UNIQUE_INDEX);
        return sql;
    }

    /**
     * The legacy implementation aggregated {@code matchingdaily} with MySQL-only
     * date functions ({@code datediff(curdate(), str_to_date(...))}), which on
     * PostgreSQL fails with "function curdate() does not exist" — the wallet
     * chart's "1m" (30 day) window came back as error 101. {@code matchingdaily}
     * also has no writer in this server, so aggregate the raw {@code matching}
     * rows for the trailing 30 days directly: one point per UTC day, price is
     * the day's average. Same result shape as the legacy query
     * (txhash empty, inserttime = day start in epoch seconds).
     */
    @Override
    public List<MatchLastdayResult> getTimeAVGBetweenMatchingEvents(String tokenid, String basetoken, Long startDate,
            Long endDate, int count) throws BlockStoreException {
        String sql = "SELECT tokenid, basetokenid, (inserttime / 86400) * 86400 AS dayepoch,"
                // No bigint casts: price and volume are BigInteger now, and an
                // aggregate volume can exceed any single order's maximum.
                + " round(avg(price)) AS avgprice, sum(executedquantity) AS quantity"
                + " FROM matching WHERE basetokenid = ? AND tokenid = ?"
                + " AND inserttime >= extract(epoch from now())::bigint - 2592000"
                + " GROUP BY tokenid, basetokenid, dayepoch ORDER BY dayepoch DESC LIMIT " + count;
        try (PreparedStatement preparedStatement = getConnection().prepareStatement(sql)) {
            preparedStatement.setString(1, basetoken);
            preparedStatement.setString(2, tokenid);
            try (ResultSet resultSet = preparedStatement.executeQuery()) {
                List<MatchLastdayResult> list = new ArrayList<>();
                while (resultSet.next()) {
                    java.math.BigDecimal price = resultSet.getBigDecimal(4);
                    java.math.BigDecimal quantity = resultSet.getBigDecimal(5);
                    list.add(new MatchLastdayResult("", resultSet.getString(1), resultSet.getString(2),
                            price == null ? null : price.toBigIntegerExact(),
                            quantity == null ? null : quantity.toBigIntegerExact(), resultSet.getLong(3)));
                }
                return list;
            }
        } catch (SQLException ex) {
            throw new BlockStoreException(ex);
        }
    }

    @Override
    protected List<String> getCreateIndexesSQL() {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.addAll(getCreateIndexesSQL1());
        sqlStatements.addAll(getCreateIndexesSQL2());
        return sqlStatements;
    }
    
    protected List<String> getCreateIndexesSQL1() {
        List<String> sqlStatements = new ArrayList<String>();
        sqlStatements.add(CREATE_OUTPUTS_BRIN_INDEX);
        sqlStatements.add(CREATE_OUTPUTS_HASH_INDEX); 
        sqlStatements.add(CREATE_OUTPUTS_UNIQUE_INDEX);
        sqlStatements.add(CREATE_BLOCKS_HEIGHT_INDEX);
        sqlStatements.add(CREATE_BLOCKS_SOLID_HEIGHT_INDEX);
        sqlStatements.add(CREATE_OUTPUTS_TOADDRESS_INDEX);
        sqlStatements.add(CREATE_PREVBRANCH_HASH_INDEX);
        sqlStatements.add(CREATE_PREVTRUNK_HASH_INDEX);

        sqlStatements.add(CREATE_ORDERS_COLLECTINGHASH_TABLE_INDEX);
        sqlStatements.add(CREATE_TXREARD_CHAINLENGTH_INDEX);
        sqlStatements.add(CREATE_TXREWARD_CANONICAL_UNIQ_INDEX);
        sqlStatements.add(CREATE_TXREWARD_PREVBLOCKHASH_INDEX);

        return sqlStatements;
    }
    protected List<String> getCreateIndexesSQL2() {
        List<String> sqlStatements = new ArrayList<String>(); 
        sqlStatements.add(CREATE_ORDERS_SPENT_TABLE_INDEX);
        sqlStatements.add(CREATE_MATCHING_TOKEN_TABLE_INDEX);
        sqlStatements.add(CREATE_TOKEN_TOKENID_TABLE_INDEX);
        sqlStatements.add(CREATE_MULTISIGNADDRESS_UNIQ_INDEX);
        sqlStatements.add(CREATE_MULTISIGNADDRESS_TOKENID_INDEX);
        sqlStatements.add(CREATE_BLOCKS_CHAINLENGTH_CONFIRMED_INDEX);
        sqlStatements.add(CREATE_POS_STATE_MD5KEY_INDEX);
        sqlStatements.add(CREATE_POS_STATE_SERVICE_KEYHEAD_INDEX);
        return sqlStatements;
    }


}
