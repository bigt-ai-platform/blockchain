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
 * A fresh proof-of-stake chain — L0 or an L1 — has an empty stake table at
 * genesis, so the very first BEACON has no elected proposer. The first BEACON
 * is also what confirms the first STAKE blocks, so a chain that starts from
 * zero cannot bootstrap itself: every beacon signature is rejected and no STAKE
 * block is ever confirmed. An L1 genesis bootstrap (see
 * {@code UtilGeneseBlock.L1_BOOTSTRAP_PUB_PROPERTY}) only funds stake outputs;
 * it does not make anyone a validator, because the resulting STAKE blocks still
 * need a beacon to confirm them. The previous test-only workaround
 * ({@code RewardService.ensureTestProposer}) has no production equivalent.
 *
 * <p>
 * This class is the production mechanism. A configured, identical list of
 * validators is written as genesis stake records (a row with no STAKE block)
 * when the database is created. They are the only identities allowed to author
 * the bootstrap beacons under G5; once the first STAKE blocks confirm, the
 * normal ancestry-derived active set takes over.
 *
 * <p>
 * Since the 2026-12-02 re-cut the list is CHAIN-NEUTRAL and part of the genesis
 * hash ({@link net.bigtai.core.GenesisValidators}): every PoS chain needs it,
 * two different lists derive two different genesis hashes, and a fresh store
 * with no list and no stake refuses to start. A running chain that created its
 * genesis before this change and does not configure the list keeps its
 * historical genesis hash (the digest datum is only added when the list is
 * non-empty).
 *
 * <p>
 * Format: comma-separated {@code <pubkeyHex>:<amountRaw>} entries. The amount is
 * the bonded BIG value in the smallest unit.
 */
public final class GenesisValidatorSeeds {

	/**
	 * Chain-neutral system property carrying the seed list. It applies to every
	 * proof-of-stake chain (L0, ORDER, SOCIAL, ...), because every one of them
	 * needs a bootstrap validator set to author its first beacon. The canonical
	 * definition lives in {@link net.bigtai.core.GenesisValidators}, which also
	 * commits the list's digest into the genesis hash.
	 */
	public static final String PROPERTY = net.bigtai.core.GenesisValidators.PROPERTY;

	/** Chain-neutral environment variable equivalent of {@link #PROPERTY}. */
	public static final String ENV = net.bigtai.core.GenesisValidators.ENV;

	/** Pre-rename property, still honoured so an un-updated host keeps its list. */
	public static final String LEGACY_PROPERTY = net.bigtai.core.GenesisValidators.LEGACY_PROPERTY;

	/** Pre-rename environment variable, still honoured. */
	public static final String LEGACY_ENV = net.bigtai.core.GenesisValidators.LEGACY_ENV;

	/**
	 * Test-only opt-out from the genesis-validator requirement.
	 *
	 * <p>Unit and integration tests create thousands of fresh stores with no
	 * stake table and do not run a beacon duty. Production deployments are real
	 * meshes and must still configure the list: the flag is only set by the
	 * Maven test configuration, never by a launcher or a container image. The
	 * tests that assert the guard set it to {@code false} explicitly.
	 */
	public static final String OPTIONAL_PROPERTY = "genesis.validators.optional";

	/** Environment equivalent of {@link #OPTIONAL_PROPERTY}. */
	public static final String OPTIONAL_ENV = "GENESIS_VALIDATORS_OPTIONAL";

	private GenesisValidatorSeeds() {
	}

	/** The raw configured list (see {@link net.bigtai.core.GenesisValidators}). */
	public static String configuredRaw() {
		return net.bigtai.core.GenesisValidators.configuredRaw();
	}

	/** True when this process is allowed to start a fresh store without seeds. */
	static boolean testOptOut() {
		String raw = System.getProperty(OPTIONAL_PROPERTY);
		if (raw == null || raw.trim().isEmpty()) {
			raw = System.getenv(OPTIONAL_ENV);
		}
		return raw != null && Boolean.parseBoolean(raw.trim());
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
		return parse(configuredRaw());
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
		for (net.bigtai.core.GenesisValidators.Entry entry : net.bigtai.core.GenesisValidators.parse(raw)) {
			seeds.add(new Seed(entry.pubkey, entry.amount));
		}
		return seeds;
	}

	/** pos_state service/key holding the digest of the configured seed set. */
	public static final String STATE_SERVICE = "genesis";
	public static final String DIGEST_KEY = "validators_digest";

	/** Deterministic digest of a configured seed set (sorted by pubkey). */
	public static String digest(List<Seed> seeds) {
		List<net.bigtai.core.GenesisValidators.Entry> entries = new ArrayList<>();
		if (seeds != null) {
			for (Seed seed : seeds) {
				entries.add(new net.bigtai.core.GenesisValidators.Entry(seed.pubkey, seed.amount));
			}
		}
		return net.bigtai.core.GenesisValidators.digest(entries);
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
	 * Fail-fast configuration check for a fresh proof-of-stake store: with the
	 * bootstrap election unconditional, a chain that starts with no configured
	 * seed and no stake rows has no elected proposer for its first beacon and can
	 * never leave genesis. This applies to L0 AND every L1: an L1 genesis
	 * bootstrap funds stake outputs, but the STAKE blocks it funds still need a
	 * beacon to confirm them, and that beacon needs a genesis validator.
	 *
	 * <p>Every network is enforced, including {@code Test}: prodsim and staging
	 * are real meshes. Only the Maven test configuration sets
	 * {@value #OPTIONAL_PROPERTY}; a launcher or image must not.
	 */
	public static void requireForFreshChain(net.bigtai.params.NetworkParameters params,
			java.util.Collection<?> existingStakeRows) throws BlockStoreException {
		if (params == null) {
			return;
		}
		if (testOptOut()) {
			return; // Maven test configuration only; a launcher/image never sets this
		}
		requireSeedsForChain(params.getChainId(), params.getId(), configured(), existingStakeRows);
	}

	/** Pre-rename entry point; still enforced on L0 and now on every chain. */
	public static void requireForFreshL0(net.bigtai.params.NetworkParameters params,
			java.util.Collection<?> existingStakeRows) throws BlockStoreException {
		requireForFreshChain(params, existingStakeRows);
	}

	/**
	 * Seam for {@link #requireForFreshChain} so the rule can be tested directly.
	 * It does not consult the {@code Test}-net opt-out: callers have already
	 * decided whether to enforce.
	 */
	public static void requireSeedsForChain(String chainId, String netId, List<Seed> seeds,
			java.util.Collection<?> existingStakeRows) throws BlockStoreException {
		if (seeds != null && !seeds.isEmpty()) {
			return;
		}
		if (existingStakeRows != null && !existingStakeRows.isEmpty()) {
			return;
		}
		throw new BlockStoreException("chain " + chainId + " has no genesis validators: "
				+ PROPERTY + "/" + ENV
				+ " is empty and the chain has no stake rows. A fresh proof-of-stake chain cannot"
				+ " author its first beacon without a bootstrap validator set; set the same"
				+ " <pubkey>:<amountRaw> list on every node");
	}

	/** Pre-rename seam, kept for callers that still use the L0-only name. */
	public static void requireSeedsForL0(String chainId, String netId, List<Seed> seeds,
			java.util.Collection<?> existingStakeRows) throws BlockStoreException {
		requireSeedsForChain(chainId, netId, seeds, existingStakeRows);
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
