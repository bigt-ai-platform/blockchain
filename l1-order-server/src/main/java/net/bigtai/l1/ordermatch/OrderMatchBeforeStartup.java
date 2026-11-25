/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.l1.ordermatch;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;

@Component
public class OrderMatchBeforeStartup {

	private static final Logger logger = LoggerFactory.getLogger(OrderMatchBeforeStartup.class);

	@PostConstruct
	public void run() throws Exception {

		logger.debug("server config: {}", serverConfiguration.toString());

		// set false in test
		if (serverConfiguration.getCreatetable()) {
			BlockStoreInterface store = new OrderPostgreSQLFullBlockStore(networkParameters, dataSource.getConnection());
			try {
				store.create();
				// update tables to new version after initial setup
				store.updateDatabse();
			} finally {
				store.close();
			}
		}

	}

	@Autowired
	private ServerConfiguration serverConfiguration;
	@Autowired
	NetworkParameters networkParameters;
	@Autowired
	protected transient DataSource dataSource;
}
