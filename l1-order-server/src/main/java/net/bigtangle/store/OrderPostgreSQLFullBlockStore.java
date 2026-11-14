/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.store;

import java.sql.Connection;

import net.bigtangle.params.NetworkParameters;

/**
 * PostgreSQL store provisioned for the <b>order</b> domain: the shared core
 * tables, the order-matching tables (orders, ordercancel, matching,
 * orderresult, paymultisign, price/ticker) and the contract tables
 * (contractevent, contracteventcancel, contractresult) used by the prediction
 * market engine merged from l1-prediction. Used by the L1-order layer.
 */
public class OrderPostgreSQLFullBlockStore extends PostgreSQLFullBlockStore {

    public OrderPostgreSQLFullBlockStore(NetworkParameters params, Connection conn) {
        super(params, conn);
        setStoreDomain(BlockStoreInterface.StoreDomain.ORDER);
    }
}
