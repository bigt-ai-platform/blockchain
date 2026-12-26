/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.CorePostgreSQLFullBlockStore;

@Component
public class BeforeStartup {

	private static final Logger logger = LoggerFactory.getLogger(BeforeStartup.class);

	@PostConstruct
	public void run() throws Exception {

		logger.debug("server config: {}", serverConfiguration.toString());

		// V1 (2026-12-17 review): a production L0 whose anchor signer set is
		// genesis-fixed must pin the keys before the cut. An empty set fails
		// closed (no anchor is valid), which silently stops peg-outs; make that
		// deployment mistake loud at startup instead of discovering it later.
		if (!"Test".equals(serverConfiguration.getNet())
				&& networkParameters.anchorSignersGenesisFixed()
				&& networkParameters.getAnchorChainPubKeys().isEmpty()) {
			logger.error("V1 DEPLOYMENT: L0 anchor signers are genesis-fixed but "
					+ "Layer0Params.ANCHOR_CHAIN_PUBKEYS is empty; every CROSSTANGLE anchor "
					+ "will be rejected until the production keys are pinned.");
		}

		BlockStoreInterface store = new CorePostgreSQLFullBlockStore(networkParameters, dataSource.getConnection());
		try {
			if (serverConfiguration.getCreatetable()) {
				store.create();
				store.updateDatabse();
			}
			// C4: refuse to start on a surviving chain whose stored history
			// the current parser or transaction-size rule rejects on replay.
			net.bigtai.server.service.ConsensusHistoryPreflight
					.assertReplayCompatible(store, networkParameters);
			// C3 (2026-12-26 review): refuse to start with a changed bridge
			// bootstrap on a store that already holds light-client state.
			net.bigtai.bridge.lightclient.BridgeLightClientStore
					.assertStoredBootstrapMatches(store, networkParameters);
		} finally {
			store.close();
		}
	}

	@Autowired
	private ServerConfiguration serverConfiguration;
	@Autowired
	NetworkParameters networkParameters;
	@Autowired
	protected transient DataSource dataSource;

}
