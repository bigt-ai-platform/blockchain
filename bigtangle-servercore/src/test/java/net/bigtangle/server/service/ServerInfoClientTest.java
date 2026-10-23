package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.response.ServerInfo;

public class ServerInfoClientTest {

	private ServerInfo info(String url, String chain, String status) {
		ServerInfo s = new ServerInfo();
		s.setUrl(url);
		s.setChain(chain);
		s.setStatus(status);
		return s;
	}

	@Test
	public void chainMatchesHandlesBlanksAndCase() {
		assertTrue(ServerInfoClient.chainMatches(null, "L0"));
		assertTrue(ServerInfoClient.chainMatches("L0", null));
		assertTrue(ServerInfoClient.chainMatches("L0", ""));
		assertTrue(ServerInfoClient.chainMatches("L0", "l0"));
		assertFalse(ServerInfoClient.chainMatches("L0", "ordermatch"));
	}

	@Test
	public void activeUrlsFiltersByStatusAndChain() {
		List<ServerInfo> infos = List.of(
				info("https://eu1.bigtangle.org", "L0", "active"),
				info("https://eu2.bigtangle.org", "L0", "inactive"),
				info("https://ordereu1.bigtangle.org", "ordermatch", "active"),
				info("", "L0", "active"),
				info("https://legacy.bigtangle.org", "", "active"));

		// Chain-matched first; unlabelled entries are a fallback, never a
		// different chain's node.
		assertEquals(List.of("https://eu1.bigtangle.org", "https://legacy.bigtangle.org"),
				ServerInfoClient.activeUrlsForChain(infos, "L0"));
		assertEquals(List.of("https://ordereu1.bigtangle.org", "https://legacy.bigtangle.org"),
				ServerInfoClient.activeUrlsForChain(infos, "ordermatch"));
	}

	@Test
	public void fullNodesPrecedePrunedNodes() {
		ServerInfo pruned = info("https://pruned.bigtangle.org", "L0", "active");
		pruned.setServermode("fullpruned");
		ServerInfo full = info("https://full.bigtangle.org", "L0", "active");
		full.setServermode("fullnode");
		List<ServerInfo> infos = List.of(pruned, info("https://legacy.bigtangle.org", "", "active"), full,
				info("https://unmarked.bigtangle.org", "L0", "active"));

		assertEquals(List.of("https://full.bigtangle.org", "https://unmarked.bigtangle.org",
				"https://pruned.bigtangle.org", "https://legacy.bigtangle.org"),
				ServerInfoClient.activeUrlsForChain(infos, "L0"));
	}

	@Test
	public void blankRegistryAndNullListAreEmpty() throws Exception {
		assertTrue(ServerInfoClient.list("  ").isEmpty());
		assertTrue(ServerInfoClient.activeUrlsForChain(null, "L0").isEmpty());
	}
}
