package net.bigtai.core;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The genesis-validator configuration shared by every proof-of-stake chain.
 *
 * <p>A fresh chain has an empty stake table, so the first beacon has no elected
 * proposer and the STAKE blocks that would create one can never be confirmed.
 * The configured bootstrap list closes that loop. It lives in
 * {@code bigt-ai-core} because it is genesis content: {@link UtilGeneseBlock}
 * commits its digest into the genesis coinbase, so two nodes that configure
 * different lists produce different genesis hashes and cannot peer with each
 * other.
 *
 * <p>Format: comma-separated {@code <pubkeyHex>:<amountRaw>} entries. Entries
 * are independent of their order in the list (the digest sorts them).
 */
public final class GenesisValidators {

	/** Chain-neutral system property carrying the list. */
	public static final String PROPERTY = "genesis.validators";

	/** Chain-neutral environment variable equivalent of {@link #PROPERTY}. */
	public static final String ENV = "GENESIS_VALIDATORS";

	/** Pre-rename property, still honoured so an un-updated host keeps its list. */
	public static final String LEGACY_PROPERTY = "l0.genesis.validators";

	/** Pre-rename environment variable, still honoured. */
	public static final String LEGACY_ENV = "L0_GENESIS_VALIDATORS";

	private GenesisValidators() {
	}

	/** One configured genesis validator: bootstrap identity and bonded amount. */
	public static final class Entry {
		public final byte[] pubkey;
		public final BigInteger amount;

		public Entry(byte[] pubkey, BigInteger amount) {
			this.pubkey = pubkey;
			this.amount = amount;
		}
	}

	/**
	 * The raw configured list, or {@code null} when unset. The chain-neutral name
	 * wins over the legacy {@code L0_}-prefixed one, but two values of the same
	 * mechanism may not disagree: a host that still exports the old name would
	 * otherwise bootstrap a different validator set than its peers.
	 */
	public static String configuredRaw() {
		String fromProperty = resolve(PROPERTY, LEGACY_PROPERTY, System::getProperty);
		if (fromProperty != null) {
			return fromProperty;
		}
		return resolve(ENV, LEGACY_ENV, System::getenv);
	}

	private static String resolve(String name, String legacyName,
			java.util.function.Function<String, String> reader) {
		String current = normalize(reader.apply(name));
		String legacy = normalize(reader.apply(legacyName));
		if (current != null && legacy != null && !current.equals(legacy)) {
			throw new IllegalArgumentException("conflicting genesis validator configuration: " + name
					+ " and its legacy alias " + legacyName + " hold different lists");
		}
		return current != null ? current : legacy;
	}

	private static String normalize(String raw) {
		return raw == null || raw.trim().isEmpty() ? null : raw.trim();
	}

	/** The configured list, or an empty list when the mechanism is disabled. */
	public static List<Entry> configured() {
		return parse(configuredRaw());
	}

	/**
	 * Parse a seed list. Malformed entries are a configuration error, not a
	 * silent omission: a typo on one node would otherwise give that node a
	 * different bootstrap set and fork the mesh at the first beacon. Blank list
	 * elements (a trailing comma, whitespace) are ignored; any other
	 * malformed/duplicate/non-positive entry is rejected.
	 */
	public static List<Entry> parse(String raw) {
		List<Entry> entries = new ArrayList<>();
		if (raw == null || raw.trim().isEmpty()) {
			return entries;
		}
		Set<String> seen = new HashSet<>();
		for (String entry : raw.split(",")) {
			if (entry == null || entry.trim().isEmpty()) {
				continue;
			}
			String[] parts = entry.trim().split(":");
			if (parts.length != 2) {
				throw new IllegalArgumentException(
						"malformed genesis validator entry (expected <pubkey>:<amountRaw>): " + entry);
			}
			try {
				byte[] pubkey = Utils.HEX.decode(parts[0].trim());
				BigInteger amount = new BigInteger(parts[1].trim());
				if (pubkey.length == 0 || amount.signum() <= 0) {
					throw new IllegalArgumentException(
							"genesis validator entry needs a non-empty key and positive amount: " + entry);
				}
				String keyHex = Utils.HEX.encode(pubkey);
				if (!seen.add(keyHex)) {
					throw new IllegalArgumentException("duplicate genesis validator pubkey: " + keyHex);
				}
				entries.add(new Entry(pubkey, amount));
			} catch (IllegalArgumentException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("malformed genesis validator entry: " + entry, e);
			}
		}
		return entries;
	}

	/**
	 * Deterministic digest of a configured list, sorted by pubkey so the order of
	 * the configuration string does not matter. It is embedded in the genesis
	 * coinbase by {@link UtilGeneseBlock}, which is why it must not depend on
	 * anything but the list itself.
	 */
	public static String digest(List<Entry> entries) {
		if (entries == null || entries.isEmpty()) {
			return "";
		}
		List<Entry> sorted = new ArrayList<>(entries);
		sorted.sort(Comparator.comparing(e -> Utils.HEX.encode(e.pubkey)));
		StringBuilder sb = new StringBuilder();
		for (Entry entry : sorted) {
			sb.append(Utils.HEX.encode(entry.pubkey)).append(':').append(entry.amount).append(';');
		}
		return sha256Hex(sb.toString());
	}

	/** The digest of the configuration visible to this process, or "" when unset. */
	public static String configuredDigest() {
		return digest(configured());
	}

	/** True when this process has a non-empty genesis-validator list. */
	public static boolean isConfigured() {
		return !configured().isEmpty();
	}

	static String sha256Hex(String text) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest(text.getBytes(StandardCharsets.UTF_8));
			return Utils.HEX.encode(digest);
		} catch (Exception e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

}
