package net.bigtangle.server.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import net.bigtangle.response.ServerInfo;
import net.bigtangle.response.ServerinfoResponse;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;

/**
 * Client for a {@code bigtangle-seeds} discovery registry.
 *
 * <p>DNS/registry is only a <em>bootstrap</em>: the node queries the registry
 * for the live node URLs of its own chain, then health-checks and ranks those
 * candidates itself (see {@link RequesterSeedDiscovery} and
 * {@code SyncBlockService.syncChain}). The registry speaks plain JSON, which
 * {@link OkHttp3Util} handles as-is.
 */
public final class ServerInfoClient {

	private ServerInfoClient() {
	}

	/**
	 * Registered nodes from one registry ({@code POST /serverinfolist}).
	 *
	 * @param registryUrl registry base, e.g. {@code http://92.5.34.128:8089}
	 * @return the parsed list; never null
	 * @throws IOException on transport/parse failure (caller decides fallback)
	 */
	public static List<ServerInfo> list(String registryUrl) throws IOException {
		String base = registryUrl == null ? "" : registryUrl.trim().replaceAll("/+$", "");
		if (base.isEmpty()) {
			return List.of();
		}
		byte[] response = OkHttp3Util.postString(base + "/serverinfolist", "{}");
		ServerinfoResponse parsed = Json.jsonmapper().readValue(response, ServerinfoResponse.class);
		if (parsed == null || parsed.getServerInfoList() == null) {
			return List.of();
		}
		return parsed.getServerInfoList();
	}

	/**
	 * Active node URLs from a registry list, ordered for {@code chain}:
	 * chain-matched entries first (full-history nodes before pruned ones), then
	 * unlabelled (legacy) entries as a fallback. An entry advertising a
	 * <em>different</em> chain is never returned (a node must not be handed
	 * another chain's requester).
	 */
	public static List<String> activeUrlsForChain(List<ServerInfo> infos, String chain) {
		List<String> matched = new ArrayList<>();
		List<String> pruned = new ArrayList<>();
		List<String> unknown = new ArrayList<>();
		if (infos == null) {
			return matched;
		}
		for (ServerInfo info : infos) {
			if (info == null || info.getUrl() == null || info.getUrl().isBlank()) {
				continue;
			}
			if (info.getStatus() != null && !"active".equalsIgnoreCase(info.getStatus())) {
				continue;
			}
			String entryChain = info.getChain();
			if (entryChain == null || entryChain.isBlank()) {
				unknown.add(info.getUrl().trim());
			} else if (chainMatches(chain, entryChain)) {
				("fullpruned".equalsIgnoreCase(info.getServermode()) ? pruned : matched).add(info.getUrl().trim());
			}
		}
		matched.addAll(pruned);
		matched.addAll(unknown);
		return matched;
	}

	/**
	 * Whether a registry entry's chain matches this node's chain. A node without
	 * a chain accepts anything; an entry that advertises a different chain never
	 * matches.
	 */
	static boolean chainMatches(String nodeChain, String entryChain) {
		if (nodeChain == null || nodeChain.isBlank()) {
			return true;
		}
		if (entryChain == null || entryChain.isBlank()) {
			return true;
		}
		return nodeChain.trim().equalsIgnoreCase(entryChain.trim());
	}
}
