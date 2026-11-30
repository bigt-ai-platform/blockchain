package net.bigtai.store;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;

/**
 * Production genesis-validator seeds (2026-11-30 review, finding 1).
 *
 * <p>
 * A fresh L0 chain has an empty stake table at genesis, so the very first
 * BEACON has no elected proposer. The first BEACON is also what confirms the
 * first STAKE blocks, so a chain that starts from zero cannot bootstrap itself:
 * every beacon signature is rejected and no STAKE block is ever confirmed. The
 * previous test-only workaround ({@code RewardService.ensureTestProposer}) has
 * no production equivalent.
 *
 * <p>
 * This class is the production mechanism. A configured, identical list of
 * validators is written as genesis stake records (a row with no STAKE block)
 * when the database is created. They are the only identities allowed to author
 * the bootstrap beacons under G5; once the first STAKE blocks confirm, the
 * normal ancestry-derived active set takes over. Because the list is
 * configuration and not a block, every node that receives the same value
 * authenticates the same bootstrap beacons.
 *
 * <p>
 * Format: comma-separated {@code <pubkeyHex>:<amountRaw>} entries. The amount is
 * the bonded BIG value in the smallest unit. An unset/empty value disables the
 * mechanism entirely, so a running chain that does not configure it is
 * byte-identical to today.
 */
public final class GenesisValidatorSeeds {

	/** System property carrying the seed list. */
	public static final String PROPERTY = "l0.genesis.validators";

	/** Environment variable equivalent of {@link #PROPERTY}. */
	public static final String ENV = "L0_GENESIS_VALIDATORS";

	private GenesisValidatorSeeds() {
	}

	/** One configured genesis validator. */
	public static final class Seed {
		public final byte[] pubkey;
		public final BigInteger amount;

		Seed(byte[] pubkey, BigInteger amount) {
			this.pubkey = pubkey;
			this.amount = amount;
		}
	}

	/** The configured seeds, or an empty list when the mechanism is disabled. */
	public static List<Seed> configured() {
		String raw = System.getProperty(PROPERTY);
		if (raw == null || raw.trim().isEmpty()) {
			raw = System.getenv(ENV);
		}
		return parse(raw);
	}

	/**
	 * The configured seed identity for {@code pubkey}, or {@code null} when it is
	 * not a genesis validator.
	 *
	 * <p>2026-11-30 review finding 1: seed membership and the seed amount are a
	 * genesis fact, not a property of the row's CURRENT block hash. A seed that
	 * has submitted its first real STAKE replaces its row with one that points at
	 * that STAKE block. When an election anchor does not descend from the beacon
	 * that confirmed that STAKE, the row is not "confirmed on the anchor's
	 * branch" — but the validator still exists on that branch as the configured
	 * genesis identity from the genesis block onward. Callers use this to fall
	 * back to the seed amount instead of dropping the validator.
	 */
	public static Seed configuredSeed(byte[] pubkey) {
		if (pubkey == null) {
			return null;
		}
		for (Seed seed : configured()) {
			if (Arrays.equals(seed.pubkey, pubkey)) {
				return seed;
			}
		}
		return null;
	}

	/**
	 * Parse a seed list. Malformed entries are a configuration error, not a
	 * silent omission: a typo on one node would otherwise give that node a
	 * different bootstrap set and fork the mesh at the first beacon (review
	 * finding 4). Blank list elements (a trailing comma, whitespace) are
	 * ignored; any other malformed/duplicate/non-positive entry is rejected.
	 */
	public static List<Seed> parse(String raw) {
		List<Seed> seeds = new ArrayList<>();
		if (raw == null || raw.trim().isEmpty()) {
			return seeds;
		}
		java.util.Set<String> seen = new java.util.HashSet<>();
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
				seeds.add(new Seed(pubkey, amount));
			} catch (IllegalArgumentException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("malformed genesis validator entry: " + entry, e);
			}
		}
		return seeds;
	}

	/** pos_state service/key holding the digest of the configured seed set. */
	public static final String STATE_SERVICE = "genesis";
	public static final String DIGEST_KEY = "validators_digest";

	/** Deterministic digest of a configured seed set (sorted by pubkey). */
	public static String digest(List<Seed> seeds) {
		List<Seed> sorted = new ArrayList<>(seeds);
		sorted.sort(java.util.Comparator.comparing(s -> Utils.HEX.encode(s.pubkey)));
		StringBuilder sb = new StringBuilder();
		for (Seed seed : sorted) {
			sb.append(Utils.HEX.encode(seed.pubkey)).append(':').append(seed.amount).append(';');
		}
		try {
			byte[] d = MessageDigest.getInstance("SHA-256")
					.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return Utils.HEX.encode(d);
		} catch (Exception e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	/** The digest of the configuration visible to this process. */
	public static String configuredDigest() {
		return digest(configured());
	}

	/**
	 * Compare the configured seed set with the digest persisted when this store
	 * was created. They must match exactly. A missing row on an older store is
	 * tolerated (the mechanism was not configured then), but a mismatched row is
	 * fatal, so a node cannot silently start with a different bootstrap set.
	 * The digest is persisted on creation so operators can compare it across
	 * nodes before the cut.
	 */
	public static void verify(BlockStoreInterface store) throws BlockStoreException {
		if (store == null) {
			return;
		}
		byte[] stored;
		try {
			stored = store.getPosState(STATE_SERVICE, DIGEST_KEY);
		} catch (Exception e) {
			return; // an older/partial store without pos_state: nothing to compare
		}
		if (stored == null || stored.length == 0) {
			return;
		}
		String actual = new String(stored, java.nio.charset.StandardCharsets.UTF_8).trim();
		String expected = configuredDigest();
		if (!actual.equals(expected)) {
			throw new BlockStoreException("genesis validator configuration does not match this chain: stored="
					+ actual + " configured=" + expected + " (" + PROPERTY + "/" + ENV + ")");
		}
	}

	/**
	 * Writes the configured seeds as genesis stake records, but ONLY on a chain
	 * that has no stake rows and no confirmed block beyond genesis. This keeps an
	 * accidental setting on a running chain from changing its validator set.
	 * Idempotent: a row that already exists is left untouched.
	 *
	 * @return the number of rows inserted
	 */
	public static int seed(BlockStoreInterface store) throws BlockStoreException {
		List<Seed> seeds = configured();
		if (store == null) {
			return 0;
		}
		// Verify BEFORE writing: a store that already committed a different set
		// must fail closed instead of being silently re-seeded.
		verify(store);
		if (seeds.isEmpty() || !isGenesisOnly(store)) {
			return 0;
		}
		int inserted = 0;
		for (Seed seed : seeds) {
			if (store.getStakeDeposit(seed.pubkey) != null) {
				continue;
			}
			StakeRecord record = new StakeRecord(seed.pubkey, seed.amount, withdrawalCredentials(seed.pubkey));
			// No block hash: this is a genesis seed, not a deposit awaiting
			// confirmation. activated_epoch 0 makes it selectable at genesis.
			// The synthetic tx hash MARKS the row as a genesis seed (a legacy
			// off-chain base deposit has NO txHash); when the validator's real
			// STAKE block confirms, the seed amount is REPLACED by the bonded
			// amount instead of being added to it, so the bootstrap identity does
			// not carry phantom voting weight.
			record.setActivatedEpoch(0L);
			record.setTxHash(seedMarker(seed.pubkey));
			store.saveStakeDeposit(record);
			inserted++;
		}
		store.savePosState(STATE_SERVICE, DIGEST_KEY,
				digest(seeds).getBytes(java.nio.charset.StandardCharsets.UTF_8));
		return inserted;
	}

	/**
	 * Fail-fast configuration check for a fresh L0 store: with the bootstrap
	 * election unconditional, a chain that starts with no configured seed and no
	 * stake rows has no elected proposer for its first beacon and can never leave
	 * genesis. L1 chains bootstrap from their genesis outputs, and unit-test
	 * stores ({@code Test} net) are exempt so they can start from an empty stake
	 * table.
	 */
	public static void requireForFreshL0(net.bigtai.params.NetworkParameters params,
			java.util.Collection<?> existingStakeRows) throws BlockStoreException {
		if (params == null) {
			return;
		}
		requireSeedsForL0(params.getChainId(), params.getId(), configured(), existingStakeRows);
	}

	/** Seam for {@link #requireForFreshL0} so the rule can be tested directly. */
	public static void requireSeedsForL0(String chainId, String netId, List<Seed> seeds,
			java.util.Collection<?> existingStakeRows) throws BlockStoreException {
		if (!"L0".equals(chainId)
				|| net.bigtai.params.NetworkParameters.ID_UNITTESTNET.equals(netId)) {
			return;
		}
		if (seeds != null && !seeds.isEmpty()) {
			return;
		}
		if (existingStakeRows != null && !existingStakeRows.isEmpty()) {
			return;
		}
		throw new BlockStoreException("L0 genesis validators are not configured: "
				+ PROPERTY + "/" + ENV
				+ " is empty and the chain has no stake rows; set the same genesis validator list on every node");
	}

	/** True when this store has never confirmed a block beyond genesis. */
	private static boolean isGenesisOnly(BlockStoreInterface store) throws BlockStoreException {
		try {
			if (!store.getAllStakeDeposits().isEmpty()) {
				return false;
			}
		} catch (Exception e) {
			return false;
		}
		try {
			TXReward tip = store.getMaxConfirmedReward();
			return tip == null || tip.getChainLength() <= 0;
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * Synthetic tx hash identifying a genesis-seed row. It is deterministic per
	 * pubkey and cannot collide with a real transaction hash (it commits to a
	 * domain string). {@link net.bigtai.server.service.StakeService} uses its
	 * presence, together with a null block hash, to recognise a seed.
	 */
	public static Sha256Hash seedMarker(byte[] pubkey) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest(("bigtai.genesis.validator:" + Utils.HEX.encode(pubkey))
							.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return Sha256Hash.wrap(digest);
		} catch (Exception e) {
			return null;
		}
	}

	/** Deterministic 20-byte withdrawal credential for a seed key. */
	public static byte[] withdrawalCredentials(byte[] pubkey) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(pubkey);
			byte[] credentials = new byte[20];
			System.arraycopy(digest, 0, credentials, 0, credentials.length);
			return credentials;
		} catch (Exception e) {
			return pubkey;
		}
	}
}
