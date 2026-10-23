package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.utils.Json;

public class SeedRegistryRegistrarTest {

	private NetworkParameters params(String[] registrySeeds, String serverUrl) {
		return new NetworkParameters() {
			@Override
			public String[] serverSeeds() {
				return new String[0];
			}

			@Override
			public String[] registrySeeds() {
				return registrySeeds;
			}
		};
	}

	private SeedRegistryRegistrar registrar(NetworkParameters p, ServerConfiguration c) {
		SeedRegistryRegistrar r = new SeedRegistryRegistrar();
		r.networkParameters = p;
		r.serverConfiguration = c;
		return r;
	}

	@Test
	public void registrationBodyCarriesUrlServertypeChain() throws Exception {
		SeedRegistryRegistrar r = registrar(params(new String[0], null), new ServerConfiguration());
		String body = r.registrationBody("https://eu1.bigtangle.org", "bigtangle", "L0", "fullpruned");
		JsonNode node = Json.jsonmapper().readTree(body);
		assertEquals("https://eu1.bigtangle.org", node.get("url").asText());
		assertEquals("bigtangle", node.get("servertype").asText());
		assertEquals("L0", node.get("chain").asText());
		assertEquals("fullpruned", node.get("servermode").asText());
	}

	@Test
	public void registrySeedsPreferConfigThenParams() {
		ServerConfiguration c = new ServerConfiguration();
		SeedRegistryRegistrar r = registrar(params(new String[] { "http://param:8089" }, null), c);
		assertEquals("http://param:8089", r.registrySeeds()[0]);

		c.getSeeds().setUrls("http://cfg:8089,http://cfg2:8089");
		assertEquals(2, r.registrySeeds().length);
		assertEquals("http://cfg:8089", r.registrySeeds()[0]);
	}

	@Test
	public void enabledFollowsConfigFlag() {
		ServerConfiguration c = new ServerConfiguration();
		SeedRegistryRegistrar r = registrar(params(new String[0], null), c);
		assertTrue(r.enabled());
		c.getSeeds().setRegister(false);
		assertFalse(r.enabled());
	}

	@Test
	public void registerOnceSkipsWithoutUrlOrRegistries() {
		ServerConfiguration c = new ServerConfiguration();
		// No serverurl -> no network attempt.
		assertEquals(0, registrar(params(new String[] { "http://reg:8089" }, null), c).registerOnce());

		// serverurl set but no registry -> nothing to do.
		c.setServerurl("https://eu1.bigtangle.org");
		assertEquals(0, registrar(params(new String[0], null), c).registerOnce());

		// registration disabled -> no attempt even with a registry.
		c.getSeeds().setRegister(false);
		assertEquals(0, registrar(params(new String[] { "http://reg:8089" }, null), c).registerOnce());
	}
}
