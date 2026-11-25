/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.store;

import java.sql.Connection;

import net.bigtai.params.NetworkParameters;

/**
 * PostgreSQL store provisioned for the <b>contract</b> domain: the shared core
 * tables plus the contract/EVM tables (contractevent, contracteventcancel,
 * contractresult, evm_receipt). Order-matching tables are not created. Used by
 * the L1-contract layer.
 */
public class ContractPostgreSQLFullBlockStore extends ContractStoreBase {

    public ContractPostgreSQLFullBlockStore(NetworkParameters params, Connection conn) {
        super(params, conn);
        setStoreDomain(BlockStoreInterface.StoreDomain.CONTRACT);
    }
}
