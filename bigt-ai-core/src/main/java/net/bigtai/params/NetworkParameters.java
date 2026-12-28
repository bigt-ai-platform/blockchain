/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
/*
 * Copyright 2011 Google Inc.
 * Copyright 2014 Andreas Schildbach
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.bigtai.params;

import static net.bigtai.core.Utils.HEX;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import jakarta.annotation.Nullable;

import java.util.Objects;
import com.google.common.math.LongMath;

import net.bigtai.core.BitcoinSerializer;
import net.bigtai.core.BlockType;
import net.bigtai.core.FeeSchedule;
import net.bigtai.core.MessageSerializer;
import net.bigtai.core.PermissionDomainname;
import net.bigtai.script.Script;

/**
 * <p>
 * NetworkParameters contains the data needed for working with an instantiation
 * of a BigTangle.
 * </p>
 *
 * <p>
 * This is an abstract class, concrete instantiations can be found in the params
 * package. There are two: one for the main network ({@link MainNetParams}), one
 * for the public test network. Although this class contains some aliases for
 * them, you are encouraged to call the static get() methods on each specific
 * params class directly.
 * </p>
 */
public abstract class NetworkParameters {

	/**
	 * The string returned by getId() for the main, production network where people
	 * trade things.
	 */
	public static final String ID_MAINNET = "Mainnet";

	/** Unit test network. */
	public static final String ID_UNITTESTNET = "Test";

	protected int addressHeader;
	protected int p2shHeader;
	protected int dumpedPrivateKeyHeader;
	protected int[] acceptableAddressCodes;
	protected int bip32HeaderPub;
	protected int bip32HeaderPriv;
	protected long packetMagic; // Indicates message origin network and is used
	// to seek to the next message when stream state
	// is unknown.
    protected byte[] alertSigningKey;
	/**
	 * See getId(). This may be null for old deserialized wallets. In that case we
	 * derive it heuristically by looking at the port number.
	 */
	protected String id;

	/**
	 * The depth of blocks required for a coinbase transaction to be spendable.
	 */
	protected int spendableCoinbaseDepth;

	protected String[] dnsSeeds;

	protected transient MessageSerializer defaultSerializer = null;

	public String genesisPub;
	// List of root permissionDomainname
	protected List<String> permissionDomainname;

	/**
	 * Identifier of the chain these parameters belong to. Layer 0 (the
	 * settlement chain) is "L0"; each Layer 1 sub-chain (ordermatch, contract,
	 * ...) gets its own id. Used to scope block storage, validation and
	 * discovery to a single chain. See LAYERING-PLAN.md.
	 */
	protected String chainId = "L0";

	/**
	 * Consensus activation height of this chain's defect-hardening rules
	 * (stablecoin payout verdicts, security-claim settlement, prediction
	 * beneficiary binding/policy/settlement durability).
	 *
	 * <p>Default {@link Long#MAX_VALUE}: the hardened rules are inert, so a
	 * chain that has not opted in keeps computing the original result at every
	 * height — this is what makes the upgrade safe to replay and to roll out
	 * across a mixed-version window. A chain opts in by pinning the agreed
	 * beacon chainlength in its parameters subclass (see
	 * {@code OrderMatchL1Params}); below that height every validator computes
	 * the pre-hardening result.</p>
	 */
	protected long hardeningChainlength = Long.MAX_VALUE;

	/** First chainlength at which this chain's hardening rules bind. */
	public long getHardeningChainlength() {
		return hardeningChainlength;
	}

	public void setHardeningChainlength(long chainlength) {
		this.hardeningChainlength = chainlength;
	}

	/** True when the hardening rules bind at {@code chainlength}. */
	public boolean isHardeningActive(long chainlength) {
		return chainlength >= hardeningChainlength;
	}

	/**
	 * First chainlength at which the fixed-width (32-byte) order money format
	 * (version-3 {@code OrderOpenInfo}) is valid. Below it only v1/v2 payloads
	 * are accepted, so a v3 block confirmed earlier is invalid.
	 *
	 * <p>Default 0: the wallet always builds v3, and the disposable ORDER
	 * prod-test chain is reset for this change, so genesis is the post-rollout
	 * chain. A chain that is NOT reset must pin the agreed rollout height in
	 * its {@link NetworkParameters} subclass (all validators the same build) —
	 * otherwise v3 orders would be admitted and then vetoed at confirmation.</p>
	 */
	protected long moneyFormatChainlength = 0L;

	public long getMoneyFormatChainlength() {
		return moneyFormatChainlength;
	}

	public void setMoneyFormatChainlength(long chainlength) {
		this.moneyFormatChainlength = chainlength;
	}

	public boolean isMoneyFormatActive(long chainlength) {
		return chainlength >= moneyFormatChainlength;
	}

	/**
	 * Chainlength delay between a confirmed stablecoin policy block and the
	 * point where that policy binds transfers, mints and orders. This is a
	 * CONSENSUS parameter: every node on the chain must ship the same value.
	 *
	 * <p>Default 1 preserves the original test-chain behaviour. Production
	 * chains should pin this to at least their finality depth (see
	 * {@code OrderMatchL1Params}), so a policy queued for confirmation at N
	 * cannot race a transfer confirmed before the policy is irreversible.</p>
	 */
	protected int stablecoinPolicyDelay = 1;

	public int getStablecoinPolicyDelay() {
		return stablecoinPolicyDelay;
	}

	public void setStablecoinPolicyDelay(int chainlength) {
		if (chainlength < 1) {
			throw new IllegalArgumentException("stablecoinPolicyDelay must be >= 1, got " + chainlength);
		}
		this.stablecoinPolicyDelay = chainlength;
	}

	/**
	 * First chainlength at which {@code BLOCKTYPE_STABLECOIN_POLICY} blocks are
	 * valid. Chains re-cut from genesis pin 0; a running chain pins the agreed
	 * coordinated-upgrade height. Default 0 keeps the fresh-chain behaviour.
	 */
	protected long stablecoinPolicyActivationChainlength = 0L;

	public long getStablecoinPolicyActivationChainlength() {
		return stablecoinPolicyActivationChainlength;
	}

	public void setStablecoinPolicyActivationChainlength(long chainlength) {
		if (chainlength < 0) {
			throw new IllegalArgumentException(
					"stablecoinPolicyActivationChainlength must be >= 0, got " + chainlength);
		}
		this.stablecoinPolicyActivationChainlength = chainlength;
	}

	public boolean isStablecoinPolicyActive(long chainlength) {
		return chainlength >= stablecoinPolicyActivationChainlength;
	}

	/**
	 * The set of {@link BlockType}s that a node running these parameters will
	 * accept. Layer 0 accepts the full settlement set; a Layer 1 sub-chain
	 * accepts only the types that belong to it. Enforced in
	 * {@code ServiceBaseCheck.checkBlockBeforeSave} so a node never ingests a
	 * block type from another layer.
	 */
	public EnumSet<BlockType> getAllowedBlockTypes() {
		return EnumSet.allOf(BlockType.class);
	}

	/** The chain id (e.g. "L0", "ordermatch"). Never null. */
	public String getChainId() {
		return chainId;
	}

	/** Whether this chain's genesis block should mint the native BIG token.
	 *  Only Layer 0 should mint BIG. L1 chains get BIG via bridge peg only. */
	public boolean genesisMintsBIG() {
		return true;
	}

	/**
	 * Whether this chain may replay a pre-reset ledger in genesis (an L1
	 * carry-over). Default false: only a chain that explicitly opts in can mint
	 * a caller-supplied genesis distribution, so setting the carry-over env on
	 * an unrelated non-minting chain fails closed instead of creating unbacked
	 * BIG.
	 */
	public boolean genesisCarryoverAllowed() {
		return false;
	}

	/**
	 * Whether this chain settles an ORDER book and therefore uses the ORDER
	 * settlement rules (hash-ordered bounded reference set, funding companions).
	 * It is a property of the chain parameters, not of a process-wide handler
	 * registry, so two contexts sharing a JVM cannot select the wrong rule.
	 */
	public boolean orderSettlementChain() {
		return false;
	}

	/** Genesis coinbase tag; changing it gives a reset chain a genesis hash distinct from its predecessor. */
	public String genesisTag() {
		return "pq-2026-10-" + (getChainId() == null ? "L0" : getChainId());
	}

	/**
	 * R12: snapshot rule version. This is a protocol constant (2), not an
	 * activation height or toggle: the rule set applies from genesis.
	 */
	public static final int SNAPSHOT_RULE_VERSION = 2;

	public int getSnapshotRuleVersion() {
		return SNAPSHOT_RULE_VERSION;
	}

	/**
	 * R12/A.13: genesis-pinned 2592-byte ML-DSA-87 public key of the
	 * module-set authority that signs the mandatory {@code
	 * ModuleSelectionManifest}. Supplied at genesis through the
	 * genesis/chain-parameter bundle (a parameter subclass setter); it has no
	 * activation height and cannot change without a fresh genesis. The
	 * private key is held out of band and never belongs in node config.
	 *
	 * <p>The default is the all-zero 2592-byte value so existing construction
	 * paths compile and an unpinned chain still commits a stable value; a
	 * chain that requires manifests must set the real genesis key and treat an
	 * all-zero key as unconfigured.</p>
	 */
	protected byte[] moduleSetAuthorityPubkey =
			new byte[net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES];

	public byte[] getModuleSetAuthorityPubkey() {
		return moduleSetAuthorityPubkey == null
				? new byte[net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES]
				: moduleSetAuthorityPubkey.clone();
	}

	public void setModuleSetAuthorityPubkey(byte[] pubkey) {
		if (pubkey == null) {
			throw new IllegalArgumentException("moduleSetAuthorityPubkey must not be null");
		}
		if (pubkey.length != net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES) {
			throw new IllegalArgumentException("moduleSetAuthorityPubkey must be "
					+ net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES
					+ " bytes, got " + pubkey.length);
		}
		this.moduleSetAuthorityPubkey = pubkey.clone();
	}

	/** True when a non-zero genesis module-set authority key has been pinned. */
	public boolean isModuleSetAuthorityPubkeyConfigured() {
		byte[] key = getModuleSetAuthorityPubkey();
		for (byte b : key) {
			if (b != 0) {
				return true;
			}
		}
		return false;
	}

	/**
	 * VX-5 (2026-12-17 review): authorized CROSSTANGLE/LayerAnchor signer public
	 * keys per L1 chain id, FIXED AT GENESIS. When non-empty for a chain, every
	 * node derives the same authorized set from its parameters and the genesis
	 * hash commits it; a node whose local Spring {@code anchor.*} config differs
	 * can no longer disagree about whether an anchor block is valid.
	 *
	 * <p>Empty (the default) keeps the legacy node-config behaviour so existing
	 * tests and non-CROSSTANGLE chains are unchanged. A production L0 pins the
	 * set in its {@link NetworkParameters} subclass.</p>
	 */
	protected java.util.Map<String, java.util.List<String>> anchorChainPubKeys =
			new java.util.LinkedHashMap<>();

	/** M-of-N quorum for the genesis-fixed anchor signer set (default 1). */
	protected int anchorChainSignersRequired = 1;

	/**
	 * C2 (2026-12-23 connect review): authorized wrapped-token issuance public
	 * keys per L1 chain id and the M-of-N quorum required, FIXED AT GENESIS.
	 * When non-empty for this chain, every node derives the same issuance rule
	 * from its parameters and the genesis hash commits it, so a node's local
	 * {@code bridge.issuance*} configuration can no longer validate a mint
	 * that another node rejects. Empty keeps the legacy shipped single-key
	 * resource / local configuration for tests and non-bridge chains.
	 */
	protected java.util.Map<String, java.util.List<String>> issuanceChainPubKeys =
			new java.util.LinkedHashMap<>();

	/** M-of-N quorum for the genesis-fixed issuance key set (default 1). */
	protected int issuanceChainSignersRequired = 1;

	/**
	 * When true this chain validates bridge anchors/issuance with the
	 * decentralized light-client proof rules and no longer accepts the legacy
	 * fixed-signer authority. Fresh-genesis production chains enable it; unit
	 * test harnesses keep the legacy fixtures until they opt in.
	 */
	protected boolean bridgeLightClientEnabled = false;

	/**
	 * Genesis-fixed bootstrap light-client state per source chain id. The
	 * value format is
	 * {@code epoch:<checkpointHashHex>:<validatorSetHex>} where validatorSetHex
	 * is the canonical {@code ValidatorSetCommitment} encoding. Empty entries
	 * mean no bootstrap trust for that source chain (fail closed).
	 */
	protected java.util.Map<String, String> bridgeBootstrapStates = new java.util.HashMap<>();

	/**
	 * C1 (2026-12-26 review): pre-reset L1 bridge locks committed into genesis.
	 * Keyed by canonical {@code <lower-hex-blockhash>:<index>}. The digest is
	 * folded into the genesis hash; empty keeps the historical genesis hash for
	 * chains that never used the carry-over lock list.
	 */
	public static final String L1_BRIDGE_LOCKS_PROPERTY =
			"bigtangle.genesis.l1BridgeLocks";
	public static final String L1_BRIDGE_LOCKS_ENV =
			"BIGT_AI_GENESIS_L1_BRIDGE_LOCKS";
	protected java.util.Map<String, net.bigtai.core.BridgeGenesisLock> bridgeGenesisLocks =
			new java.util.LinkedHashMap<>();

	/**
	 * 2026-12-19 review: material length lead that breaks a fork-choice vote
	 * deadlock. It was a per-node JVM property feeding `decideAdoptBranch`, so
	 * two nodes with different values could adopt different branches. It is a
	 * chain parameter now; the property remains only as the default so existing
	 * test/deployment configuration keeps working.
	 */
	protected long forkOrderLengthLead = 128L;

	public long getForkOrderLengthLead() {
		return forkOrderLengthLead;
	}

	public void setForkOrderLengthLead(long lead) {
		this.forkOrderLengthLead = Math.max(0L, lead);
	}

	public java.util.Map<String, java.util.List<String>> getAnchorChainPubKeys() {
		return anchorChainPubKeys;
	}

	public void setAnchorChainPubKeys(java.util.Map<String, java.util.List<String>> keys) {
		java.util.Map<String, java.util.List<String>> copy = new java.util.LinkedHashMap<>();
		if (keys != null) {
			for (java.util.Map.Entry<String, java.util.List<String>> e : keys.entrySet()) {
				if (e.getKey() == null || e.getValue() == null) {
					continue;
				}
				java.util.List<String> values = new java.util.ArrayList<>();
				for (String v : e.getValue()) {
					if (v != null && !v.trim().isEmpty()) {
						values.add(v.trim());
					}
				}
				if (!values.isEmpty()) {
					copy.put(e.getKey(), values);
				}
			}
		}
		this.anchorChainPubKeys = copy;
	}

	/** Authorized signer keys for {@code chainId}, or an empty list when unset. */
	public java.util.List<String> getAnchorChainPubKeys(String chainId) {
		java.util.List<String> keys = anchorChainPubKeys.get(chainId);
		return keys == null ? java.util.Collections.emptyList() : keys;
	}

	public int getAnchorChainSignersRequired() {
		return anchorChainSignersRequired;
	}

	public void setAnchorChainSignersRequired(int required) {
		this.anchorChainSignersRequired = Math.max(1, required);
	}

	public java.util.Map<String, java.util.List<String>> getIssuanceChainPubKeys() {
		return issuanceChainPubKeys;
	}

	public void setIssuanceChainPubKeys(java.util.Map<String, java.util.List<String>> keys) {
		java.util.Map<String, java.util.List<String>> copy = new java.util.LinkedHashMap<>();
		if (keys != null) {
			for (java.util.Map.Entry<String, java.util.List<String>> e : keys.entrySet()) {
				if (e.getKey() == null || e.getValue() == null) {
					continue;
				}
				java.util.List<String> values = new java.util.ArrayList<>();
				for (String v : e.getValue()) {
					if (v != null && !v.trim().isEmpty()) {
						values.add(v.trim());
					}
				}
				if (!values.isEmpty()) {
					copy.put(e.getKey().trim(), values);
				}
			}
		}
		this.issuanceChainPubKeys = copy;
	}

	/** Genesis-fixed issuance keys for {@code chainId}, or empty when unset. */
	public java.util.List<String> getIssuanceChainPubKeys(String chainId) {
		java.util.List<String> keys = issuanceChainPubKeys.get(chainId);
		return keys == null ? java.util.Collections.emptyList() : keys;
	}

	public int getIssuanceChainSignersRequired() {
		return issuanceChainSignersRequired;
	}

	public void setIssuanceChainSignersRequired(int required) {
		this.issuanceChainSignersRequired = Math.max(1, required);
	}

	public boolean isBridgeLightClientEnabled() {
		return bridgeLightClientEnabled;
	}

	public void setBridgeLightClientEnabled(boolean enabled) {
		this.bridgeLightClientEnabled = enabled;
	}

	public java.util.Map<String, String> getBridgeBootstrapStates() {
		return bridgeBootstrapStates;
	}

	public void setBridgeBootstrapStates(java.util.Map<String, String> states) {
		java.util.Map<String, String> copy = new java.util.HashMap<>();
		if (states != null) {
			for (java.util.Map.Entry<String, String> entry : states.entrySet()) {
				if (entry.getKey() != null && entry.getValue() != null) {
					copy.put(entry.getKey(), entry.getValue());
				}
			}
		}
		this.bridgeBootstrapStates = copy;
	}

	public String getBridgeBootstrapState(String chainId) {
		return chainId == null ? null : bridgeBootstrapStates.get(chainId);
	}

	/** Genesis-committed C1 lock list keyed by canonical outpoint. */
	public java.util.Map<String, net.bigtai.core.BridgeGenesisLock> getBridgeGenesisLocks() {
		return bridgeGenesisLocks;
	}

	/** Replaces the lock list, rejecting duplicate outpoints deterministically. */
	public void setBridgeGenesisLocks(
			java.util.Collection<net.bigtai.core.BridgeGenesisLock> locks) {
		java.util.Map<String, net.bigtai.core.BridgeGenesisLock> copy =
				new java.util.LinkedHashMap<>();
		if (locks != null) {
			for (net.bigtai.core.BridgeGenesisLock lock : locks) {
				if (lock == null) {
					continue;
				}
				String key = lock.outpoint();
				if (copy.put(key, lock) != null) {
					throw new IllegalArgumentException("duplicate bridge genesis lock " + key);
				}
			}
		}
		this.bridgeGenesisLocks = copy;
	}

	public net.bigtai.core.BridgeGenesisLock getBridgeGenesisLock(
			net.bigtai.core.Sha256Hash lockBlockHash, long lockIndex) {
		if (lockBlockHash == null || lockIndex < 0) {
			return null;
		}
		return bridgeGenesisLocks.get(
				net.bigtai.core.BridgeGenesisLock.outpoint(lockBlockHash, lockIndex));
	}

	/**
	 * Canonical digest of the genesis-committed bridge lock list. Empty when no
	 * lock is listed, so a chain without a carry-over keeps its old genesis
	 * hash; changing one row changes the digest and the genesis hash.
	 */
	public String bridgeGenesisLocksDigest() {
		return net.bigtai.core.BridgeGenesisLock.canonicalDigest(
				bridgeGenesisLocks.values());
	}

	/**
	 * V1 (2026-12-17 review): when true the anchor signer set is GENESIS-FIXED
	 * and the node-local {@code anchor.*} configuration must never be consulted.
	 * An empty set then means no anchor is valid. Production L0 turns this on;
	 * test params may keep the legacy fallback for fixtures.
	 */
	public boolean anchorSignersGenesisFixed() {
		return false;
	}

	/**
	 * F4 (2026-12-26 review): true on the layer-0 settlement chain that holds
	 * the genesis-fixed bridge vaults and performs the burn-bound vault release
	 * (Layer0Params / Layer0TestParams). Every L1 chain rejects vault-script
	 * spends outright, because it has no confirmed burn-anchor state to bind a
	 * release to. Genesis-fixed; every node of a chain runs the same value.
	 */
	public boolean isBridgeVaultReleaseChain() {
		return false;
	}

	/**
	 * Bridge vault scripts per L1 chain id, FIXED AT GENESIS (2026-12-19
	 * review, item 2). A CROSSTANGLE block is fee-exempt as a protocol message
	 * only when it pays or spends one of these scripts; the exemption is a pure
	 * function of the block and its referenced UTXOs, never of the node-local
	 * {@code vault} table (which only the node that served the peg-in writes).
	 *
	 * <p>Empty (the default) means NO vault spend is exempt — fail closed.</p>
	 */
	protected java.util.Map<String, String> bridgeVaultScripts = new java.util.LinkedHashMap<>();

	/** Minimum amount a vault-paying output must carry to be exempt. */
	protected long bridgeVaultMinAmount = 0L;

	public java.util.Map<String, String> getBridgeVaultScripts() {
		return bridgeVaultScripts;
	}

	public void setBridgeVaultScripts(java.util.Map<String, String> scripts) {
		java.util.Map<String, String> copy = new java.util.LinkedHashMap<>();
		if (scripts != null) {
			for (java.util.Map.Entry<String, String> e : scripts.entrySet()) {
				if (e.getKey() != null && e.getValue() != null && !e.getValue().trim().isEmpty()) {
					copy.put(e.getKey().trim(), e.getValue().trim().toLowerCase(java.util.Locale.ROOT));
				}
			}
		}
		this.bridgeVaultScripts = copy;
	}

	public long getBridgeVaultMinAmount() {
		return bridgeVaultMinAmount;
	}

	public void setBridgeVaultMinAmount(long min) {
		this.bridgeVaultMinAmount = Math.max(0L, min);
	}

	/**
	 * Canonical digest of the genesis-fixed bridge vault scripts. Empty when
	 * none is configured, so a chain that never used the mechanism keeps its
	 * historical genesis hash. Chain ids and scripts are sorted.
	 */
	public String bridgeVaultDigest() {
		if (bridgeVaultScripts == null || bridgeVaultScripts.isEmpty()) {
			return "";
		}
		StringBuilder canonical = new StringBuilder("bridgevault|min=").append(bridgeVaultMinAmount).append('|');
		java.util.TreeMap<String, String> sorted = new java.util.TreeMap<>(bridgeVaultScripts);
		boolean first = true;
		for (java.util.Map.Entry<String, String> e : sorted.entrySet()) {
			if (!first) {
				canonical.append(';');
			}
			first = false;
			canonical.append(e.getKey()).append('=').append(e.getValue());
		}
		try {
			java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest(canonical.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return HEX.encode(hash);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	/**
	 * Canonical digest of the genesis-fixed anchor signer set. Empty when no
	 * set is configured (so a chain that never used the mechanism keeps its
	 * historical genesis hash). Chain ids and keys are sorted so two nodes with
	 * the same set derive the same digest regardless of map/list order.
	 */
	public String anchorSignersDigest() {
		if (anchorChainPubKeys == null || anchorChainPubKeys.isEmpty()) {
			return "";
		}
		StringBuilder canonical = new StringBuilder("anchors|required=")
				.append(anchorChainSignersRequired).append('|');
		java.util.TreeMap<String, java.util.List<String>> sorted = new java.util.TreeMap<>(anchorChainPubKeys);
		boolean firstChain = true;
		for (java.util.Map.Entry<String, java.util.List<String>> e : sorted.entrySet()) {
			if (!firstChain) {
				canonical.append(';');
			}
			firstChain = false;
			canonical.append(e.getKey()).append('=');
			java.util.TreeSet<String> keys = new java.util.TreeSet<>(e.getValue());
			boolean firstKey = true;
			for (String key : keys) {
				if (!firstKey) {
					canonical.append(',');
				}
				firstKey = false;
				canonical.append(key);
			}
		}
		try {
			java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest(canonical.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return HEX.encode(hash);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	// Token ID for System Coin
	public static final String BIGT_AI_TOKENID_STRING = "bc";
	public static final byte[] BIGT_AI_TOKENID = HEX.decode(BIGT_AI_TOKENID_STRING);
	public static final String BIGT_AI_TOKENNAME = "BIG";
	public static final int BIGT_AI_DECIMAL = 6;

	/**
	 * The version number at the start of the network.
	 */
	public static final long BLOCK_VERSION_GENESIS = 1;

	/**
	 * A constant shared by the entire network: how large in bytes a block is
	 * allowed to be. It can no be smaller than last value, it will break consensus
	 * history.
	 * <p>
	 * Start at: 262144
	 */
	public static int MAX_DEFAULT_BLOCK_SIZE = 20 * 1024 * 1024; // 5MB, adjustable for testing
	/**
	 * 2026-12-21 review item 15: consensus per-transaction size ceiling. Every
	 * type allowed 20 MB, and each executed signature re-hashes the whole tx.
	 * 1 MiB keeps legitimate payloads (token/anchor data) and bounds the cost.
	 */
	public static final int MAX_TX_BYTES = 1024 * 1024;
	/** 2026-12-21 review item 15: executed previous-output sigops per block. */
	public static final long MAX_EXECUTED_SIGOPS = 200_000L;

	/**
	 * A "sigop" is a signature verification operation. Because they're expensive we
	 * also impose a separate limit on the number in a block to prevent somebody
	 * mining a huge block that has way more sigops than normal, so is very
	 * expensive/slow to verify.
	 */
	public static final int MAX_BLOCK_SIGOPS = MAX_DEFAULT_BLOCK_SIZE / 50;

	/**
	 * The maximum allowed time drift of blocks into the future in seconds.
	 */
	public static final long ALLOWED_TIME_DRIFT = 5 * 60;

	public static final int HEADER_SIZE = 72 // version + prevBlockHash + prevBranchHash + merkleRoot + time
			+ 32 // additional branch prev block
			+ 4 // time expanded from int to long
			+ 8 // lastMiningRewardBlock
			+ 4 // blockType
			+ 8 // height
			;
	// max time of an order in seconds
	public static final long ORDER_TIMEOUT_MAX = 8 * 60 * 60;

	// 10^17 BIG total supply (10^(11 + 6 decimals))
	public static BigInteger BigtaiCoinTotal = BigInteger.valueOf(LongMath.pow(10, 11 + BIGT_AI_DECIMAL));

	// PoS epoch configuration. Slots per epoch is CONSENSUS-relevant: every
	// node of a network must derive identical epoch boundaries (attestation
	// sanity verifies `epoch == slot / slotsPerEpoch`), so the value lives in
	// the per-network parameters, NOT in a node-local property. Default 32;
	// networks that rolled out shorter epochs (faster finality) override it.
	private long slotsPerEpoch = 32L;

	public long getSlotsPerEpoch() {
		return slotsPerEpoch;
	}

	public void setSlotsPerEpoch(long slotsPerEpoch) {
		this.slotsPerEpoch = slotsPerEpoch;
	}

	/**
	 * 2026-12-20 review item 13: CONSENSUS minimum fee, in the chain's smallest
	 * unit. The old rule read {@code bigtangle.fee.default} (a JVM property) in
	 * {@code ServiceBaseCheck}, so two nodes with different properties accepted
	 * different blocks. 0 means the chain is fee-free (L1-SOCIAL).
	 */
	private long defaultFee = 1000L;

	public long getDefaultFee() {
		return defaultFee;
	}

	public void setDefaultFee(long defaultFee) {
		this.defaultFee = Math.max(0L, defaultFee);
	}

	/**
	 * Fee-market v1 schedule (plan/fee-market.md). Disabled by default so
	 * legacy/test networks keep the historical flat defaultFee rules and
	 * genesis hash. Production chain parameters opt in with
	 * {@link #setFeeSchedule(FeeSchedule)}. A defaultFee=0 chain is always
	 * fee-free regardless of the schedule field.
	 */
	private FeeSchedule feeSchedule = FeeSchedule.disabled();

	public FeeSchedule getFeeSchedule() {
		return feeSchedule;
	}

	public void setFeeSchedule(@Nullable FeeSchedule feeSchedule) {
		this.feeSchedule = feeSchedule == null ? FeeSchedule.disabled() : feeSchedule;
	}

	/** True only when the chain has both a non-zero fee flag and an enabled schedule. */
	public boolean isFeeScheduleActive() {
		return defaultFee > 0L && feeSchedule != null && feeSchedule.isEnabled();
	}

	/**
	 * M5 — CONSENSUS: the slot interval every node of this chain uses. It must
	 * be identical across the mesh; the node-local {@code pos.slotIntervalMs}
	 * property is only allowed to agree with it (SlotService refuses to start
	 * otherwise). Slot numbers are a function of this value.
	 */
	private long slotIntervalMs = 12_000L;

	public long getSlotIntervalMs() {
		return slotIntervalMs;
	}

	public void setSlotIntervalMs(long slotIntervalMs) {
		this.slotIntervalMs = slotIntervalMs;
	}

	/**
	 * L0-4 (2026-12-02) — CONSENSUS: the slot length the beacon time window
	 * allows per elapsed slot. It is the MAXIMUM slot interval a deployment of
	 * this network may run ({@code pos.slotIntervalMs} must not exceed it;
	 * SlotService refuses to start otherwise), so an honest beacon always fits
	 * and the verdict never depends on a node-local property.
	 */
	public long getMaxSlotIntervalMs() {
		return 12_000L;
	}

	/**
	 * L0-4 — CONSENSUS: the clock-skew tolerance of the beacon time window.
	 * The node-local {@code pos.maxClockSkewMs} still governs duty and gossip
	 * timing, never block validity.
	 */
	public long getBeaconClockSkewMs() {
		return 12_000L;
	}

	/**
	 * Single-proposer election (CONSENSUS): when true EVERY slot is proposed by
	 * the FIRST snapshot validator (index 0, lowest pubkey) and all others
	 * attest only. Used by the L1-SOCIAL chain, which is deployed with one
	 * proposer — leaving the default stake-weighted rotation on assigns ~half
	 * the slots to a validator whose node never proposes (empty slots → a
	 * half-rate chain and periodic stall gaps). Consensus-relevant like
	 * {@link #slotsPerEpoch}: every node of the chain must derive the same
	 * proposer for a slot.
	 */
	private boolean singleProposer = false;

	public boolean isSingleProposer() {
		return singleProposer;
	}

	public void setSingleProposer(boolean singleProposer) {
		this.singleProposer = singleProposer;
	}

	/**
	 * 2026-12-21 review item 16: in single-proposer mode, rotate the proposer
	 * every this many slots so one offline validator cannot halt the chain.
	 * 0 keeps the legacy "always index 0" behaviour. A deterministically
	 * slot-derived rotation is identical on every node and does not let a staker
	 * grind a lower key into the sole slot.
	 */
	private long singleProposerRotationSlots = 0L;

	public long getSingleProposerRotationSlots() {
		return singleProposerRotationSlots;
	}

	public void setSingleProposerRotationSlots(long slots) {
		this.singleProposerRotationSlots = Math.max(0L, slots);
	}

	/** The epoch containing {@code slot} (slot-derived). */
	public long getEpochForSlot(long slot) {
		return slot / slotsPerEpoch;
	}

	/** The slot's position within its epoch (0 = epoch-start slot). */
	public long getSlotInEpoch(long slot) {
		return slot % slotsPerEpoch;
	}

	// Max blocks per reward chainlength
	public static final int TARGET_MAX_BLOCKS_IN_REWARD = 5000;
	public static final int MAX_REWARD_BLOCK_SIZE = MAX_DEFAULT_BLOCK_SIZE + TARGET_MAX_BLOCKS_IN_REWARD * 200;

	// Reward-chain lookback: walk up to this many confirmed reward blocks
	public static final int CHAINLENGTH_CUTOFF = 40;
	// Reward-chain lookahead: max height above the confirmed reward for
	// confirmation/solidification scans
	public static final int FORWARD_BLOCK_HORIZON = TARGET_MAX_BLOCKS_IN_REWARD / 4;

	protected NetworkParameters() {
		this.bridgeBootstrapStates = configuredBridgeBootstrapStates();
		this.bridgeGenesisLocks = configuredBridgeGenesisLocks();
	}

	/**
	 * Cross-chain bootstrap states are deployment facts supplied identically to
	 * every node of a chain: system property {@code bridge.bootstrapStates} or
	 * environment {@code BRIDGE_BOOTSTRAP_STATES}, formatted as
	 * {@code chainId=epoch:checkpointHashHex:validatorSetHex;...}.
	 * They are intentionally not folded into this chain's genesis hash: each
	 * destination's bootstrap names the source chain's genesis checkpoint, so
	 * committing both directions into both genesis blocks would be circular.
	 */
	private static java.util.Map<String, String> configuredBridgeBootstrapStates() {
		String raw = System.getProperty("bridge.bootstrapStates");
		if (raw == null || raw.trim().isEmpty()) {
			raw = System.getenv("BRIDGE_BOOTSTRAP_STATES");
		}
		java.util.Map<String, String> states = new java.util.HashMap<>();
		if (raw == null || raw.trim().isEmpty()) {
			return states;
		}
		for (String entry : raw.split(";")) {
			String trimmed = entry.trim();
			if (trimmed.isEmpty()) {
				continue;
			}
			int eq = trimmed.indexOf('=');
			if (eq <= 0 || eq == trimmed.length() - 1) {
				throw new IllegalArgumentException(
						"malformed bridge bootstrap state entry: " + trimmed);
			}
			String chainId = trimmed.substring(0, eq).trim();
			String spec = trimmed.substring(eq + 1).trim();
			// A recovery advance may keep the historical epoch-0 spec beside
			// the new checkpoint (0:...:...|5:...:...); both segments use the
			// same epoch:checkpoint:validator-set format.
			for (String segment : spec.split("\\|")) {
				String trimmedSegment = segment.trim();
				String[] parts = trimmedSegment.split(":", 3);
				if (parts.length != 3 || parts[0].isEmpty() || parts[1].length() != 64
						|| parts[2].isEmpty()) {
					throw new IllegalArgumentException(
							"malformed bridge bootstrap state for " + chainId);
				}
				try {
					Long.parseLong(parts[0]);
					HEX.decode(parts[1]);
					HEX.decode(parts[2]);
				} catch (RuntimeException invalid) {
					throw new IllegalArgumentException(
							"malformed bridge bootstrap state for " + chainId, invalid);
				}
			}
			if (states.put(chainId, spec) != null) {
				throw new IllegalArgumentException(
						"duplicate bridge bootstrap state for " + chainId);
			}
		}
		return states;
	}

	/**
	 * Loads the C1 pre-reset L1 lock list from
	 * {@value #L1_BRIDGE_LOCKS_PROPERTY} / {@value #L1_BRIDGE_LOCKS_ENV}. The
	 * file is an optional CSV (outpoint,amount,token,status). A configured but
	 * unreadable or malformed file fails startup: the lock list is consensus
	 * input, never a best-effort local replay cache.
	 */
	private static java.util.Map<String, net.bigtai.core.BridgeGenesisLock>
			configuredBridgeGenesisLocks() {
		String path = System.getProperty(L1_BRIDGE_LOCKS_PROPERTY);
		if (path == null || path.trim().isEmpty()) {
			path = System.getenv(L1_BRIDGE_LOCKS_ENV);
		}
		java.util.Map<String, net.bigtai.core.BridgeGenesisLock> locks =
				new java.util.LinkedHashMap<>();
		if (path == null || path.trim().isEmpty()) {
			return locks;
		}
		for (net.bigtai.core.BridgeGenesisLock lock
				: net.bigtai.core.BridgeGenesisLock.readCsv(path.trim())) {
			String key = lock.outpoint();
			if (locks.put(key, lock) != null) {
				throw new IllegalArgumentException("duplicate bridge genesis lock " + key);
			}
		}
		return locks;
	}

	/**
	 * A Java package style string acting as unique ID for these parameters
	 */
	public String getId() {
		return id;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (o == null || getClass() != o.getClass())
			return false;
		NetworkParameters other = (NetworkParameters) o;
		return Objects.equals(getId(), other.getId())
				&& Objects.equals(getChainId(), other.getChainId())
				&& Objects.equals(genesisTag(), other.genesisTag());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getClass(), getId(), getChainId(), genesisTag());
	}

	/**
	 * Returns the network parameters for the given string ID or NULL if not
	 * recognized.
	 */
	@Nullable
	public static NetworkParameters fromID(String id) {
		if (id.equals(ID_MAINNET)) {
			return MainNetParams.get();
		} else if (id.equals(ID_UNITTESTNET)) {
			return MainNetParams.get();
		} else {
			return null;
		}
	}

	public int getSpendableCoinbaseDepth() {
		return spendableCoinbaseDepth;
	}

	/**
	 * Returns DNS names that when resolved, give IP addresses of active peers.
	 */
	public String[] getDnsSeeds() {
		return dnsSeeds;
	}

	/**
	 * First byte of a base58 encoded P2SH address. P2SH addresses are defined as
	 * part of BIP0013.
	 */
	public int getP2SHHeader() {
		return p2shHeader;
	}

	/**
	 * First byte of a base58 encoded dumped (WIF) private key. See
	 * {@link net.bigtai.utils.DumpedPrivateKey}.
	 */
	public int getDumpedPrivateKeyHeader() {
		return dumpedPrivateKeyHeader;
	}

	/** The header bytes that identify the start of a packet on this network. */
	public long getPacketMagic() {
		return packetMagic;
	}

	/** Returns the 4 byte header for BIP32 (HD) wallet - public key part. */
	public int getBip32HeaderPub() {
		return bip32HeaderPub;
	}

	/** Returns the 4 byte header for BIP32 (HD) wallet - private key part. */
	public int getBip32HeaderPriv() {
		return bip32HeaderPriv;
	}

	// public abstract Coin getMaxMoney();

	/**
	 * Return the default serializer for this network. This is a shared serializer.
	 *
	 */
	public final synchronized MessageSerializer getDefaultSerializer() {
		// Construct a default serializer if we don't have one
		if (null == this.defaultSerializer) {
			// Don't grab a lock unless we absolutely need it
			synchronized (this) {
				// Now we have a lock, double check there's still no serializer
				// and create one if so.
				if (null == this.defaultSerializer) {
					// As the serializers are intended to be immutable, creating
					// two due to a race condition should not be a problem,
					// however
					// to be safe we ensure only one exists for each network.
					this.defaultSerializer = getSerializer(false);
				}
			}
		}
		return defaultSerializer;
	}

	public BitcoinSerializer getSerializer(boolean parseRetain) {
		return new BitcoinSerializer(this, parseRetain);
	}

	/**
	 * The flags indicating which script validation tests should be applied to the
	 * given transaction. Enables support for alternative blockchains which enable
	 * tests based on different criteria.
	 *
	 */
	public EnumSet<Script.VerifyFlag> getTransactionVerificationFlags() {
		final EnumSet<Script.VerifyFlag> verifyFlags = EnumSet.noneOf(Script.VerifyFlag.class);
		// if (block.getTimeSeconds() >= NetworkParameters.BIP16_ENFORCE_TIME)
		verifyFlags.add(Script.VerifyFlag.P2SH);

		// Start enforcing CHECKLOCKTIMEVERIFY, (BIP65) for block.nVersion=4
		// blocks, when 75% of the network has upgraded:

		verifyFlags.add(Script.VerifyFlag.CHECKLOCKTIMEVERIFY);

		return verifyFlags;
	}

	// initial server seeds to start, those server can register new servers and
	// return other servers
	public abstract String[] serverSeeds();

	/**
	 * Bootstrap discovery-registry URLs (bigt-ai-seeds {@code /serverinfolist}).
	 * Distinct from {@link #serverSeeds()}: these are registries that map a chain
	 * to live node URLs, not chain API endpoints. Empty means no registry
	 * discovery. Overridable by {@code server.seeds}.
	 */
	public String[] registrySeeds() {
		return new String[0];
	}

	public List<PermissionDomainname> getPermissionDomainnameList() {
		ArrayList<PermissionDomainname> rootPermission = new ArrayList<>();
		for (String s : permissionDomainname) {
			rootPermission.add(new PermissionDomainname(s, ""));
		}
		return rootPermission;
	}

	/*
	 * Order Price is in orderBaseToken and is used as Long, to enable the
	 * representation of value smaller than the unit of orderBaseToken this factor
	 * is used to shift the small price into long value. It can not be changed after
	 * the initial set.
	 */
	public Integer getOrderPriceShift(String orderBaseTokens) {
		if (BIGT_AI_TOKENID_STRING.equals(orderBaseTokens)) {
			return 0;
		} else {
			return 6;
		}
	}

	public int getProtocolVersionNum(final ProtocolVersion version) {
		return version.getBitcoinProtocolVersion();
	}

	public String getGenesisPub() {
		return genesisPub;
	}

	public int getAddressHeader() {
		return addressHeader;
	}

	public int[] getAcceptableAddressCodes() {
		return acceptableAddressCodes;
	}

	public byte[] getAlertSigningKey() {
		return alertSigningKey;
	}

	// ---------------------------------------------------------------------
	// Consensus-parameter identity (P2P handshake binding).
	//
	// The genesis hash alone does not commit every validity/fork-choice rule
	// (a node can share genesis and still run a different slotsPerEpoch, fee,
	// activation height, anchor set, ...). These methods define ONE canonical
	// SHA-256 digest over all consensus-critical parameters, grouped so a
	// handshake mismatch can name the differing parameter group. Operational
	// settings (dnsSeeds/serverSeeds/registrySeeds, alert keys, credentials,
	// thread counts, ports, user agents) are deliberately EXCLUDED.
	// ---------------------------------------------------------------------

	private static String canonicalPart(String name, Object value) {
		if (value == null) {
			return name + "=null;";
		}
		String text = String.valueOf(value);
		return name + "=" + text.length() + ":" + text + ";";
	}

	private static String canonicalList(String name, java.util.Collection<String> values) {
		StringBuilder out = new StringBuilder();
		out.append(name).append("=[");
		if (values != null) {
			boolean first = true;
			for (String value : values) {
				if (!first) {
					out.append(',');
				}
				first = false;
				String text = value == null ? "" : value;
				out.append(text.length()).append(':').append(text);
			}
		}
		out.append("];");
		return out.toString();
	}

	private static byte[] sha256(String canonical) {
		try {
			java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
			return digest.digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	private String canonicalChainIdentity() {
		StringBuilder out = new StringBuilder();
		out.append(canonicalPart("id", getId()));
		out.append(canonicalPart("chainId", getChainId()));
		out.append(canonicalPart("packetMagic", getPacketMagic()));
		out.append(canonicalPart("genesisPub", getGenesisPub()));
		out.append(canonicalList("permissionDomainname",
				permissionDomainname == null ? java.util.List.<String>of() : permissionDomainname));
		java.util.List<String> resolvedDomains = new java.util.ArrayList<>();
		java.util.List<PermissionDomainname> resolved = getPermissionDomainnameList();
		if (resolved != null) {
			for (PermissionDomainname domain : resolved) {
				if (domain != null) {
					resolvedDomains.add(String.valueOf(domain.getPubKeyHex()));
				}
			}
		}
		out.append(canonicalList("permissionDomainnameResolved", resolvedDomains));
		out.append(canonicalPart("genesisTag", genesisTag()));
		out.append(canonicalPart("genesisMintsBIG", genesisMintsBIG()));
		out.append(canonicalPart("genesisCarryoverAllowed", genesisCarryoverAllowed()));
		return out.toString();
	}

	private String canonicalSlotSchedule() {
		StringBuilder out = new StringBuilder();
		out.append(canonicalPart("slotsPerEpoch", getSlotsPerEpoch()));
		out.append(canonicalPart("slotIntervalMs", getSlotIntervalMs()));
		out.append(canonicalPart("maxSlotIntervalMs", getMaxSlotIntervalMs()));
		out.append(canonicalPart("beaconClockSkewMs", getBeaconClockSkewMs()));
		out.append(canonicalPart("singleProposer", isSingleProposer()));
		out.append(canonicalPart("singleProposerRotationSlots", getSingleProposerRotationSlots()));
		return out.toString();
	}

	private String canonicalFeesAndForkChoice() {
		StringBuilder out = new StringBuilder();
		out.append(canonicalPart("defaultFee", getDefaultFee()));
		out.append(canonicalPart("forkOrderLengthLead", getForkOrderLengthLead()));
		// Only an ACTIVE schedule is committed: disabled legacy/test chains keep
		// their historical digest and genesis hash byte-for-byte.
		if (isFeeScheduleActive()) {
			out.append(canonicalPart("feeSchedule", feeSchedule.canonicalString()));
		}
		return out.toString();
	}

	private String canonicalGenesisFixed() {
		StringBuilder out = new StringBuilder();
		out.append("anchorChainPubKeys={");
		java.util.TreeMap<String, java.util.List<String>> anchors = new java.util.TreeMap<>();
		java.util.Map<String, java.util.List<String>> anchorMap = getAnchorChainPubKeys();
		if (anchorMap != null) {
			anchors.putAll(anchorMap);
		}
		for (java.util.Map.Entry<String, java.util.List<String>> entry : anchors.entrySet()) {
			java.util.TreeSet<String> keys = new java.util.TreeSet<>();
			if (entry.getValue() != null) {
				for (String key : entry.getValue()) {
					if (key != null) {
						keys.add(key);
					}
				}
			}
			out.append(canonicalPart(entry.getKey(), canonicalList("keys", keys)));
		}
		out.append("};");
		out.append(canonicalPart("anchorChainSignersRequired", getAnchorChainSignersRequired()));
		out.append(canonicalPart("anchorSignersGenesisFixed", anchorSignersGenesisFixed()));
		out.append(canonicalPart("bridgeVaultReleaseChain", isBridgeVaultReleaseChain()));
		out.append("bridgeVaultScripts={");
		java.util.TreeMap<String, String> vaults = new java.util.TreeMap<>();
		java.util.Map<String, String> vaultMap = getBridgeVaultScripts();
		if (vaultMap != null) {
			vaults.putAll(vaultMap);
		}
		for (java.util.Map.Entry<String, String> entry : vaults.entrySet()) {
			out.append(canonicalPart(entry.getKey(), entry.getValue()));
		}
		out.append("};");
		out.append(canonicalPart("bridgeVaultMinAmount", getBridgeVaultMinAmount()));
		out.append("issuanceChainPubKeys={");
		java.util.TreeMap<String, java.util.List<String>> issuances = new java.util.TreeMap<>();
		java.util.Map<String, java.util.List<String>> issuanceMap = getIssuanceChainPubKeys();
		if (issuanceMap != null) {
			issuances.putAll(issuanceMap);
		}
		for (java.util.Map.Entry<String, java.util.List<String>> entry : issuances.entrySet()) {
			java.util.TreeSet<String> keys = new java.util.TreeSet<>();
			if (entry.getValue() != null) {
				for (String key : entry.getValue()) {
					if (key != null) {
						keys.add(key);
					}
				}
			}
			out.append(canonicalPart(entry.getKey(), canonicalList("keys", keys)));
		}
		out.append("};");
		out.append(canonicalPart("issuanceChainSignersRequired", getIssuanceChainSignersRequired()));
		out.append(canonicalPart("bridgeLightClientEnabled", isBridgeLightClientEnabled()));
		out.append(canonicalPart("bridgeGenesisLocksDigest", bridgeGenesisLocksDigest()));
		return out.toString();
	}

	/**
	 * Handshake-only canonical encoding of the per-source-chain light-client
	 * bootstrap states: sorted by chain id, with both keys and values length
	 * framed so no concatenation can alias another pairing. Deliberately
	 * excluded from the genesis hash; only the P2P consensus digest commits it.
	 */
	private String canonicalBridgeBootstrapStates() {
		StringBuilder out = new StringBuilder();
		java.util.TreeMap<String, String> states = new java.util.TreeMap<>();
		java.util.Map<String, String> map = getBridgeBootstrapStates();
		if (map != null) {
			for (java.util.Map.Entry<String, String> entry : map.entrySet()) {
				if (entry.getKey() != null) {
					states.put(entry.getKey(),
							entry.getValue() == null ? "" : entry.getValue());
				}
			}
		}
		out.append("bridgeBootstrapStates=[");
		boolean first = true;
		for (java.util.Map.Entry<String, String> entry : states.entrySet()) {
			if (!first) {
				out.append(',');
			}
			first = false;
			String key = entry.getKey();
			String value = entry.getValue();
			out.append(key.length()).append(':').append(key);
			out.append(value.length()).append(':').append(value);
		}
		out.append("];");
		return out.toString();
	}

	private String canonicalRuleActivationAndBlockRules() {
		StringBuilder out = new StringBuilder();
		out.append(canonicalPart("hardeningChainlength", getHardeningChainlength()));
		out.append(canonicalPart("moneyFormatChainlength", getMoneyFormatChainlength()));
		out.append(canonicalPart("orderSettlementChain", orderSettlementChain()));
		out.append(canonicalPart("orderPriceShiftBIGT",
				getOrderPriceShift(BIGT_AI_TOKENID_STRING)));
		out.append(canonicalPart("orderPriceShiftOther", getOrderPriceShift("")));
		java.util.TreeSet<String> allowed = new java.util.TreeSet<>();
		for (BlockType type : getAllowedBlockTypes()) {
			if (type != null) {
				allowed.add(type.name());
			}
		}
		out.append(canonicalList("allowedBlockTypes", allowed));
		out.append(canonicalPart("addressHeader", getAddressHeader()));
		out.append(canonicalPart("p2shHeader", getP2SHHeader()));
		out.append(canonicalPart("dumpedPrivateKeyHeader", getDumpedPrivateKeyHeader()));
		out.append(canonicalPart("acceptableAddressCodes",
				java.util.Arrays.toString(getAcceptableAddressCodes())));
		out.append(canonicalPart("bip32HeaderPub", getBip32HeaderPub()));
		out.append(canonicalPart("bip32HeaderPriv", getBip32HeaderPriv()));
		out.append(canonicalPart("spendableCoinbaseDepth", getSpendableCoinbaseDepth()));
		java.util.TreeSet<String> verifyFlags = new java.util.TreeSet<>();
		for (Script.VerifyFlag flag : getTransactionVerificationFlags()) {
			if (flag != null) {
				verifyFlags.add(flag.name());
			}
		}
		out.append(canonicalList("transactionVerificationFlags", verifyFlags));
		// Protocol-wide consensus constants (some are mutable statics in tests).
		out.append(canonicalPart("BLOCK_VERSION_GENESIS", BLOCK_VERSION_GENESIS));
		out.append(canonicalPart("MAX_DEFAULT_BLOCK_SIZE", MAX_DEFAULT_BLOCK_SIZE));
		out.append(canonicalPart("MAX_TX_BYTES", MAX_TX_BYTES));
		out.append(canonicalPart("MAX_EXECUTED_SIGOPS", MAX_EXECUTED_SIGOPS));
		out.append(canonicalPart("MAX_BLOCK_SIGOPS", MAX_BLOCK_SIGOPS));
		out.append(canonicalPart("ALLOWED_TIME_DRIFT", ALLOWED_TIME_DRIFT));
		out.append(canonicalPart("HEADER_SIZE", HEADER_SIZE));
		out.append(canonicalPart("ORDER_TIMEOUT_MAX", ORDER_TIMEOUT_MAX));
		out.append(canonicalPart("BigtaiCoinTotal", BigtaiCoinTotal));
		out.append(canonicalPart("BIGT_AI_TOKENID_STRING", BIGT_AI_TOKENID_STRING));
		out.append(canonicalPart("BIGT_AI_TOKENNAME", BIGT_AI_TOKENNAME));
		out.append(canonicalPart("BIGT_AI_DECIMAL", BIGT_AI_DECIMAL));
		out.append(canonicalPart("TARGET_MAX_BLOCKS_IN_REWARD", TARGET_MAX_BLOCKS_IN_REWARD));
		out.append(canonicalPart("MAX_REWARD_BLOCK_SIZE", MAX_REWARD_BLOCK_SIZE));
		out.append(canonicalPart("CHAINLENGTH_CUTOFF", CHAINLENGTH_CUTOFF));
		out.append(canonicalPart("FORWARD_BLOCK_HORIZON", FORWARD_BLOCK_HORIZON));
		out.append(canonicalPart("snapshotRuleVersion", getSnapshotRuleVersion()));
		out.append(canonicalPart("moduleSetAuthorityPubkey",
				HEX.encode(getModuleSetAuthorityPubkey())));
		return out.toString();
	}

	/**
	 * Per-group canonical SHA-256 digests. Labels literally list the field names
	 * in each group so a handshake failure reason names the parameter group.
	 */
	public java.util.Map<String, byte[]> consensusParameterGroupDigests() {
		java.util.LinkedHashMap<String, String> groups = new java.util.LinkedHashMap<>();
		groups.put("chain-identity(id,chainId,packetMagic,genesisPub,permissionDomainname,genesisTag,"
				+ "genesisMintsBIG,genesisCarryoverAllowed)", canonicalChainIdentity());
		groups.put("slot-schedule(slotsPerEpoch,slotIntervalMs,maxSlotIntervalMs,beaconClockSkewMs,"
				+ "singleProposer,singleProposerRotationSlots)", canonicalSlotSchedule());
		// Keep the group label stable for legacy chains; an active schedule
		// adds its canonical fields inside this group's digest.
		groups.put("fees-and-fork-choice(defaultFee,forkOrderLengthLead)",
				canonicalFeesAndForkChoice());
		groups.put("genesis-fixed(anchorChainPubKeys,anchorChainSignersRequired,"
				+ "anchorSignersGenesisFixed,bridgeVaultReleaseChain,bridgeVaultScripts,"
				+ "bridgeVaultMinAmount,issuanceChainPubKeys,issuanceChainSignersRequired,"
				+ "bridgeLightClientEnabled,bridgeGenesisLocksDigest)",
				canonicalGenesisFixed());
		groups.put("bridge-bootstrap(bridgeBootstrapStates)",
				canonicalBridgeBootstrapStates());
		groups.put("rule-activation-and-block-rules(hardeningChainlength,moneyFormatChainlength,"
				+ "orderSettlementChain,orderPriceShift,allowedBlockTypes,addressHeaders,"
				+ "spendableCoinbaseDepth,verificationFlags,protocolConstants,"
				+ "snapshotRuleVersion,moduleSetAuthorityPubkey)",
				canonicalRuleActivationAndBlockRules());
		java.util.TreeMap<String, String> sorted = new java.util.TreeMap<>(groups);
		java.util.LinkedHashMap<String, byte[]> out = new java.util.LinkedHashMap<>();
		for (java.util.Map.Entry<String, String> entry : sorted.entrySet()) {
			out.put(entry.getKey(), sha256(entry.getValue()));
		}
		return java.util.Collections.unmodifiableMap(out);
	}

	/**
	 * One canonical 32-byte digest over all consensus-critical parameters:
	 * SHA-256 over the sorted group labels and their per-group digests.
	 */
	public byte[] consensusDigest() {
		try {
			java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
			for (java.util.Map.Entry<String, byte[]> entry
					: consensusParameterGroupDigests().entrySet()) {
				byte[] label = entry.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8);
				byte[] length = new byte[4];
				length[0] = (byte) (label.length >>> 24);
				length[1] = (byte) (label.length >>> 16);
				length[2] = (byte) (label.length >>> 8);
				length[3] = (byte) label.length;
				digest.update(length);
				digest.update(label);
				digest.update(entry.getValue());
			}
			return digest.digest();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	public String consensusDigestHex() {
		return HEX.encode(consensusDigest());
	}
}
