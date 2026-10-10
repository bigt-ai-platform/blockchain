/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.store;

import java.sql.Connection;

import net.bigtangle.params.NetworkParameters;

/**
 * PostgreSQL store provisioned for the <b>prediction</b> domain: the shared core
 * tables plus the order-matching tables (orders, ordercancel, matching,
 * orderresult, paymultisign, price/ticker) and the contract tables
 * (contractevent, contracteventcancel, contractresult). Used by the
 * L1-prediction layer.
 */
public class PredictionPostgreSQLFullBlockStore extends PostgreSQLFullBlockStore {

    public PredictionPostgreSQLFullBlockStore(NetworkParameters params, Connection conn) {
        super(params, conn);
        setStoreDomain(BlockStoreInterface.StoreDomain.PREDICTION);
    }
}
